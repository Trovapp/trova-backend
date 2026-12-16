"""T89 재현 도구의 순수 함수 확인(Docker 없이). 실행: python -m unittest test_reproduce (이 폴더에서)."""
import base64
import hashlib
import hmac
import json
import os
import unittest

import egress_gate
import harness
import make_tokens
import sampler


class HarnessTest(unittest.TestCase):
    def test_compose는_구성과_외부_환경_파일_두_개로_띄운다(self):
        cmd = harness.compose_cmd("b", "fake")
        self.assertEqual(cmd[:2], ["docker", "compose"])
        self.assertIn("trova-t89", cmd)
        files = [cmd[i + 1] for i, x in enumerate(cmd) if x == "--env-file"]
        self.assertTrue(files[0].endswith("b.env") and files[1].endswith("external-fake.env"))

    def test_비밀값_파일은_허용된_세_이름만_받는다(self):
        import tempfile
        from pathlib import Path
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "secrets.env"
            p.write_text("GEMINI_API_KEY=x\nKAKAO_REST_API_KEY=y\nGOOGLE_PLACES_API_KEY=z\n", encoding="utf-8")
            harness.check_secrets(p)
            p.write_text("GEMINI_API_KEY=x\nKAKAO_REST_API_KEY=\nGOOGLE_PLACES_API_KEY=z\n", encoding="utf-8")
            with self.assertRaises(SystemExit):
                harness.check_secrets(p)
            p.write_text("GEMINI_API_KEY=x\nKAKAO_REST_API_KEY=y\nGOOGLE_PLACES_API_KEY=z\nOTHER=w\n", encoding="utf-8")
            with self.assertRaises(SystemExit):
                harness.check_secrets(p)

    def test_컨테이너_안_CLI_지연_명령은_옵션을_프록시_이름보다_앞에_둔다(self):
        remove, add = harness.toxic_cli_cmds(31)
        self.assertEqual(remove[:4], ["docker", "exec", "trova-t89-toxiproxy-1", "/toxiproxy-cli"])
        self.assertEqual(remove[4:], ["toxic", "remove", "--toxicName", "latency", "pg"])
        self.assertEqual(add[-1], "pg")
        self.assertIn("latency=31", add)
        self.assertIn("--downstream", add)

    def test_지연을_끄면_지우는_명령만_낸다(self):
        self.assertEqual(len(harness.toxic_cli_cmds(0)), 1)

    @staticmethod
    def fake_runner(results):
        """toxiproxy-cli 하위 명령(remove·add·inspect)마다 정해 둔 결과를 돌려주는 run 대신."""
        import types
        calls = []

        def runner(cmd, check=True, capture=False):
            calls.append(cmd)
            code, out = results.get(cmd[4] if cmd[4] == "inspect" else cmd[5], (0, ""))
            return types.SimpleNamespace(returncode=code, stdout=out, stderr="Error: No such container" if code else "")
        return runner, calls

    def test_지연_0에서도_컨테이너가_없으면_멈춘다(self):
        runner, _ = self.fake_runner({"remove": (1, ""), "inspect": (1, "")})
        with self.assertRaises(SystemExit):
            harness.toxic_via_cli(0, runner=runner)

    def test_지연_0에서_지연이_남아_있으면_멈춘다(self):
        runner, _ = self.fake_runner({"inspect": (0, "latency:\ttype=latency\tstream=downstream\tattributes=[\tlatency=31\t]")})
        with self.assertRaises(SystemExit):
            harness.toxic_via_cli(0, runner=runner)

    def test_지연_0은_inspect가_비어_있음을_보이면_성공한다(self):
        runner, calls = self.fake_runner({"remove": (1, ""), "inspect": (0, "Name: pg\nProxy has no toxics enabled.")})
        result = harness.toxic_via_cli(0, runner=runner)
        self.assertEqual(result["latency_ms"], 0)
        self.assertEqual(len(calls), 2)

    # docker exec는 TTY가 없어서 toxiproxy-cli 2.12.0이 비-TTY 형식으로 찍는다(toxic이 없으면 빈 출력).
    NON_TTY_LATENCY_31 = "latency\ttype=latency\tstream=downstream\ttoxicity=1.00\tattributes=[\tjitter=0\tlatency=31\t]\n"

    def test_비TTY_빈_출력은_지연_0의_정상_상태다(self):
        runner, calls = self.fake_runner({"remove": (1, ""), "inspect": (0, "")})
        result = harness.toxic_via_cli(0, runner=runner)
        self.assertEqual(result["latency_ms"], 0)
        self.assertEqual(result["inspect"], "")
        self.assertEqual(len(calls), 2)

    def test_비TTY_빈_출력이면_지연_31은_멈춘다(self):
        runner, _ = self.fake_runner({"inspect": (0, "")})
        with self.assertRaises(SystemExit):
            harness.toxic_via_cli(31, runner=runner)

    def test_비TTY_형식에서_지연_31이_보이면_성공한다(self):
        runner, _ = self.fake_runner({"inspect": (0, self.NON_TTY_LATENCY_31)})
        self.assertEqual(harness.toxic_via_cli(31, runner=runner)["latency_ms"], 31)

    def test_비TTY_형식에서_지연_0인데_toxic이_남아_있으면_멈춘다(self):
        runner, _ = self.fake_runner({"inspect": (0, self.NON_TTY_LATENCY_31)})
        with self.assertRaises(SystemExit):
            harness.toxic_via_cli(0, runner=runner)

    def test_inspect_exec가_실패하면_출력이_비어도_멈춘다(self):
        for ms in (0, 31):
            runner, _ = self.fake_runner({"inspect": (126, "")})
            with self.assertRaises(SystemExit) as caught:
                harness.toxic_via_cli(ms, runner=runner)
            self.assertIn("inspect 실패(126)", str(caught.exception))

    def test_지연_추가_exec가_실패하면_멈춘다(self):
        runner, calls = self.fake_runner({"add": (1, "")})
        with self.assertRaises(SystemExit):
            harness.toxic_via_cli(31, runner=runner)
        self.assertNotIn("inspect", [c[4] for c in calls])

    def test_지연_31은_inspect에_값이_보여야_성공한다(self):
        runner, _ = self.fake_runner({"inspect": (0, "latency:\ttype=latency\tattributes=[\tjitter=0\tlatency=31\t]")})
        self.assertEqual(harness.toxic_via_cli(31, runner=runner)["latency_ms"], 31)
        runner, _ = self.fake_runner({"inspect": (0, "Proxy has no toxics enabled.")})
        with self.assertRaises(SystemExit):
            harness.toxic_via_cli(31, runner=runner)

    def test_떠_있는_채로_바꾼_지연은_meta에_남는다(self):
        import tempfile
        from pathlib import Path
        with tempfile.TemporaryDirectory() as d:
            out = Path(d) / "run"
            out.mkdir()
            (out / "meta.json").write_text(json.dumps({"db_latency_ms": 0}), encoding="utf-8")
            (Path(d) / "current.json").write_text(json.dumps({"out": str(out)}), encoding="utf-8")
            harness.record_latency(31, {"via": "toxiproxy-cli"}, state_dir=d)
            meta = json.loads((out / "meta.json").read_text(encoding="utf-8"))
        self.assertEqual(meta["db_latency_ms"], 31)
        self.assertEqual(meta["toxics"], {"via": "toxiproxy-cli"})
        self.assertEqual([c["ms"] for c in meta["latency_changes"]], [31])


def compose_services():
    """compose.yml을 표준 라이브러리로 읽는다(이 파일 모양만): 서비스 → (포트를 여는지, 붙은 망), internal 망 이름."""
    import re
    lines = (harness.HERE / "compose.yml").read_text(encoding="utf-8").splitlines()
    services, internal, section, name, in_nets = {}, set(), None, None, False
    for line in lines:
        if re.match(r"^\S", line):
            section, name, in_nets = line.rstrip(":"), None, False
            continue
        top = re.match(r"^  ([a-z0-9-]+):\s*(\{\})?$", line)
        if top:
            name, in_nets = top.group(1), False
            if section == "services":
                services[name] = {"ports": False, "networks": set()}
            continue
        if section == "networks" and name and re.match(r"^    internal: true", line):
            internal.add(name)
        if section != "services" or not name:
            continue
        if re.match(r"^    ports:", line):
            services[name]["ports"] = True
        inline = re.match(r"^    networks: \[(.*)\]", line)
        if inline:
            services[name]["networks"] |= {n.strip() for n in inline.group(1).split(",")}
        in_nets = bool(re.match(r"^    networks:\s*$", line)) or (in_nets and line.startswith("      "))
        block = re.match(r"^      ([a-z0-9-]+):", line)
        if in_nets and block:
            services[name]["networks"].add(block.group(1))
    return services, internal


class ComposeTest(unittest.TestCase):
    def test_호스트에_포트를_여는_서비스는_internal_아닌_망에도_붙는다(self):
        """internal 망에만 붙으면 Docker가 포트를 열지 않는다. T92에서 toxiproxy 19385가 이래서 닫혀 있었다."""
        services, internal = compose_services()
        self.assertEqual(internal, {"backend", "fakeweb"})
        self.assertEqual(services["toxiproxy"]["networks"], {"backend", "pub"})
        closed = [s for s, v in services.items() if v["ports"] and not (v["networks"] - internal)]
        self.assertEqual(closed, [])


def app_environment():
    """compose.yml app 서비스의 environment를 이름→값으로(이 파일의 한 줄 'NAME: 값' 형식만)."""
    import re
    with open(harness.HERE / "compose.yml", encoding="utf-8") as f:
        text = f.read()
    block = text.split("\n  app:\n", 1)[1].split("\n    environment:\n", 1)[1].split("\n  pg-exporter:", 1)[0]
    env = {}
    for line in block.splitlines():
        m = re.match(r"^      ([A-Z][A-Z0-9_]*): (.*)$", line)
        if m:
            value = m.group(2)
            if value.startswith("'") and value.endswith("'"):
                value = value[1:-1].replace("''", "'")
            env[m.group(1)] = value
    return env


class SeedPresetTest(unittest.TestCase):
    # 운영 행 수(pg_stat_user_tables n_live_tup, 2026-12-15).
    PROD = {"trips": 131, "places": 2624, "place_photos": 30, "processing_jobs": 617}

    @staticmethod
    def rows(s):
        """seed.sql이 만드는 행 수(몰림 여행 포함)."""
        return {"users": s["users"], "trips": s["users"] + 1 + s["extra_trips"],
                "places": s["pool"] + s["extra_places"], "place_photos": s["pool"] * 5,
                "processing_jobs": s["users"] + s["extra_jobs"], "saved_places": s["users"] * s["saved_per_user"],
                "trip_places": s["users"] * 12 + 4 + s["extra_trips"] * 8}

    def test_prod10x는_운영_행_수의_10배다(self):
        rows = self.rows(harness.PRESETS["prod10x"])
        for table, prod in self.PROD.items():
            self.assertEqual(rows[table], prod * 10, table)
        self.assertEqual(rows["users"], 750)
        self.assertAlmostEqual(rows["saved_places"] / 31050, 1, delta=0.02)
        self.assertAlmostEqual(rows["trip_places"] / 13410, 1, delta=0.02)

    def test_up은_기본이_prod10x이고_따로_준_값이_이긴다(self):
        import argparse
        a = argparse.Namespace(seed="prod10x", **{k: None for k in harness.SEED_KEYS})
        self.assertEqual(harness.seed_args(a), harness.PRESETS["prod10x"])
        a.users = 300
        self.assertEqual(harness.seed_args(a)["users"], 300)
        self.assertEqual(harness.seed_args(a)["extra_trips"], 559)


class MetricsSettingTest(unittest.TestCase):
    """Hikari 분포 설정이 앱을 못 띄우게 하지 않는지(수정 1회차: 환경 변수 이름이 percentiles로 묶여 기동 실패)."""

    HISTOGRAM = "management.metrics.distribution.percentiles-histogram"

    def test_메트릭_분포는_환경_변수_이름으로_넣지_않는다(self):
        env = app_environment()
        self.assertEqual([n for n in env if n.startswith("MANAGEMENT_METRICS_DISTRIBUTION")], [])
        settings = json.loads(env["SPRING_APPLICATION_JSON"])
        self.assertEqual(settings, {f"{self.HISTOGRAM}[hikaricp.connections.acquire]": True,
                                    f"{self.HISTOGRAM}[hikaricp.connections.usage]": True})

    def run_binding(self, env):
        import shutil
        import subprocess
        import tempfile
        import zipfile
        from pathlib import Path
        java = shutil.which("java")
        if not java or not harness.JAR.exists():
            self.skipTest("java 또는 앱 JAR(harness.py build) 없음")
        with tempfile.TemporaryDirectory() as d:
            jars = []
            with zipfile.ZipFile(harness.JAR) as z:
                for name in z.namelist():
                    base = name.rsplit("/", 1)[-1]
                    if name.startswith("BOOT-INF/lib/") and base.startswith(("spring-boot-4", "spring-core-", "spring-jcl-", "spring-context-4", "spring-context-5",
                                                                               "spring-context-6", "spring-context-7", "spring-beans-",
                                                                               "commons-logging-", "jackson-")):
                        target = Path(d) / base
                        target.write_bytes(z.read(name))
                        jars.append(str(target))
            r = subprocess.run([java, "-cp", os.pathsep.join(jars), str(harness.HERE / "MetricsBindingCheck.java"),
                                *[f"{k}={v}" for k, v in env.items()]],
                               capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
        return r.returncode, r.stdout + r.stderr

    def test_compose_설정은_앱_JAR의_Spring_바인더로_묶인다(self):
        env = {k: v for k, v in app_environment().items() if k == "SPRING_APPLICATION_JSON"}
        code, out = self.run_binding(env)
        self.assertEqual(code, 0, out)
        self.assertIn("hikaricp.connections.acquire=true", out)
        self.assertIn("hikaricp.connections.usage=true", out)

    def test_예전_환경_변수_이름은_묶기에_실패한다(self):
        code, out = self.run_binding({"MANAGEMENT_METRICS_DISTRIBUTION_PERCENTILES_HISTOGRAM_HIKARICP_CONNECTIONS_USAGE": "true"})
        self.assertEqual(code, 1, out)
        self.assertIn("bind-failed", out)


class GateTest(unittest.TestCase):
    def setUp(self):
        egress_gate.LEDGER.update({"gemini": 0, "google": 0, "kakao": 0, "gemini_stopped_at": None})
        self.caps = (egress_gate.GOOGLE_CAP, egress_gate.KAKAO_CAP, egress_gate.GEMINI_CAP)

    def tearDown(self):
        egress_gate.GOOGLE_CAP, egress_gate.KAKAO_CAP, egress_gate.GEMINI_CAP = self.caps

    def test_구글은_상한까지만_보낸다(self):
        egress_gate.GOOGLE_CAP = 2
        self.assertIsNone(egress_gate.decide("google"))
        self.assertIsNone(egress_gate.decide("google"))
        self.assertEqual(egress_gate.decide("google"), "google cap")
        self.assertEqual(egress_gate.LEDGER["google"], 2)

    def test_구글_상한_0이면_한_건도_안_보낸다(self):
        egress_gate.GOOGLE_CAP = 0
        self.assertEqual(egress_gate.decide("google"), "google cap")

    def test_제미나이_429_정지_뒤에는_거절한다(self):
        egress_gate.GEMINI_CAP = 0
        self.assertIsNone(egress_gate.decide("gemini"))
        egress_gate.LEDGER["gemini_stopped_at"] = "2026-12-15T20:00:00+0900"
        self.assertEqual(egress_gate.decide("gemini"), "gemini stopped after 429")

    def test_모르는_이름은_종류가_없다(self):
        self.assertIsNone(egress_gate.kind_of("www.youtube.com"))
        self.assertEqual(egress_gate.kind_of("maps.googleapis.com"), "google")

    def test_chunked_본문을_다_읽고_다음_요청은_남긴다(self):
        import io
        raw = (b'7\r\n{"a":1,\r\n5\r\n"b":2\r\n1\r\n}\r\n0\r\n\r\n'
               b"POST /next HTTP/1.1\r\n")
        rfile = io.BytesIO(raw)
        body = egress_gate.read_body(rfile, {"Transfer-Encoding": "chunked"})
        self.assertEqual(body, b'{"a":1,"b":2}')
        self.assertEqual(rfile.read(), b"POST /next HTTP/1.1\r\n")

    def test_길이가_있으면_그만큼_읽고_없으면_None(self):
        import io
        self.assertEqual(egress_gate.read_body(io.BytesIO(b"abcdef"), {"Content-Length": "3"}), b"abc")
        self.assertIsNone(egress_gate.read_body(io.BytesIO(b""), {}))


class ReportTest(unittest.TestCase):
    def test_단계는_다음_줄_시각에서_쉬는_시간을_뺀_데서_끝난다(self):
        import tempfile
        from pathlib import Path
        import report
        with tempfile.TemporaryDirectory() as d:
            Path(d, "summary.txt").write_text(
                "20:58:30 [run_mac] S1 10명 180s\n"
                "s1-u10: users=10 reqs=699 p95=722ms\n"
                "21:02:15 [run_mac] S1 30명 180s\n"
                "s1-u30: users=30 reqs=2063 p95=110ms\n"
                "21:05:30 [run_mac] 끝\n", encoding="utf-8")
            stages = report.read_stages(Path(d), "2026-12-15", 30)
        self.assertEqual([s["label"] for s in stages], ["s1-u10", "s1-u30"])
        self.assertEqual(stages[0]["end"] - stages[0]["start"], 225 - 30)
        self.assertEqual(report.hms(stages[1]["end"]), "21:05:00")

    def test_GC_로그에서_종류와_뒤_힙과_멈춘_시간을_읽는다(self):
        import report
        line = ("[2026-12-15T21:40:36.897+0900][3813.871s][info][gc             ] GC(1677) Pause Full "
                "(Allocation Failure) 129M->90M(139M) 5.637ms")
        m = report.GC_LINE.match(line)
        self.assertEqual((m.group(2), m.group(5), m.group(7)), ("Full", "90", "5.637"))

    def test_원본이_없으면_gz를_읽는다(self):
        import gzip
        import tempfile
        from pathlib import Path
        import report
        with tempfile.TemporaryDirectory() as d:
            with gzip.open(Path(d, "server-samples.jsonl.gz"), "wt", encoding="utf-8") as f:
                f.write('{"t": 1, "stage": "x"}\n')
            self.assertEqual(report.load_samples(Path(d))[0]["t"], 1)

    def test_입장_제한_지표를_샘플러가_고른다(self):
        self.assertTrue(sampler.WANT.match('trova_admission_rejected_total{reason="queue_full"} 3.0'))
        self.assertTrue(sampler.WANT.match("trova_admission_waiting 0.0"))

    def test_칸_거절과_요청당_SQL_수를_샘플러가_고른다(self):
        self.assertTrue(sampler.WANT.match('trova_heavy_rejected_total{lane="gap"} 3.0'))
        self.assertTrue(sampler.WANT.match('trova_db_queries_per_request_sum{method="GET",uri="/api/trips"} 9.0'))
        self.assertFalse(sampler.WANT.match('trova_db_queries_per_request_bucket{le="1.0"} 1.0'))

    def test_DB_시간_분모는_SSE와_error를_뺀_api만(self):
        import report
        self.assertTrue(report.is_api('x{uri="/api/trips/{tripId}"}'))
        self.assertFalse(report.is_api('x{uri="/api/trips/{tripId}/events"}'))
        self.assertFalse(report.is_api('x{uri="/error"}'))


class ShellScriptTest(unittest.TestCase):
    def test_한글_바로_앞_변수는_중괄호로_감싼다(self):
        """맥 bash는 '$start부터'의 한글까지 변수 이름으로 읽어 set -u에서 멈췄다(T90 a-real S3)."""
        import re
        from pathlib import Path
        bad = re.compile(r"\$[A-Za-z_][A-Za-z0-9_]*[^\x00-\x7f]")
        found = []
        for sh in Path(__file__).resolve().parent.rglob("*.sh"):
            for n, line in enumerate(sh.read_text(encoding="utf-8").splitlines(), 1):
                if bad.search(line):
                    found.append(f"{sh.name}:{n}")
        self.assertEqual(found, [])


class TokenTest(unittest.TestCase):
    def test_토큰은_격리용_비밀값으로_서명된다(self):
        t = make_tokens.token(7, 1000, 1)
        head, body, sig = t.split(".")
        want = base64.urlsafe_b64encode(hmac.new(make_tokens.SECRET, f"{head}.{body}".encode(), hashlib.sha256).digest())
        self.assertEqual(sig, want.rstrip(b"=").decode())
        claims = json.loads(base64.urlsafe_b64decode(body + "=" * (-len(body) % 4)))
        self.assertEqual(claims, {"sub": "7", "iat": 1000, "exp": 4600})

    def test_compose의_JWT_비밀값과_같다(self):
        with open(harness.HERE / "compose.yml", encoding="utf-8") as f:
            self.assertIn("JWT_SECRET: " + make_tokens.SECRET.decode(), f.read())


class SamplerTest(unittest.TestCase):
    def test_queryid는_숫자만_넣는다(self):
        sql = sampler.query_text_sql(["123", "-45", "1; drop table x"])
        self.assertIn("in (123,-45)", sql)
        self.assertNotIn("drop", sql)

    def test_queryid가_없으면_null(self):
        self.assertIn("in (null)", sampler.query_text_sql([]))


ENTITY_DIR = harness.HERE.parents[3] / "src" / "main" / "java" / "com" / "trova" / "backend" / "entity"
PRIMITIVES = {"int", "long", "boolean", "double", "float", "short", "byte", "char"}


def snake(name):
    import re
    return re.sub(r"(?<=[a-z0-9])([A-Z])", r"_\1", name).lower()


def java_fields(path):
    """엔티티 파일의 (필드 위 어노테이션 글, 타입, 이름). 한 줄짜리 필드 선언만 본다."""
    import re
    out, pending = [], []
    for line in path.read_text(encoding="utf-8").splitlines():
        t = line.strip()
        if not t or t.startswith("//") or t.startswith("*") or t.startswith("/*"):
            continue
        m = re.match(r"^(?:private|protected|public)\s+(?!static)([\w<>, ?]+?)\s+(\w+)\s*(=.*)?;$", t)
        if m:
            out.append((" ".join(pending), m.group(1), m.group(2)))
            pending = []
        elif t.endswith(";") or t.endswith("{") or t.endswith("}"):
            pending = []
        else:
            pending.append(t)
    return out


def required_columns(annotations, java_type, field):
    """필드 하나가 DB에서 NOT NULL로 만드는 열."""
    import re
    if "@Id" in annotations and "@GeneratedValue" in annotations:
        return set()
    col = re.search(r'@(?:Join)?Column\(([^)]*)\)', annotations)
    name = None
    if col:
        n = re.search(r'name\s*=\s*"(\w+)"', col.group(1))
        name = n.group(1) if n else None
    name = name or (snake(field) + ("_id" if "@ManyToOne" in annotations else ""))
    if "@Id" in annotations or java_type in PRIMITIVES or (col and re.search(r"nullable\s*=\s*false", col.group(1))):
        return {name}
    return set()


def entity_required():
    """표 이름 → 앱 엔티티가 NOT NULL로 두는 열(@ElementCollection 표 포함)."""
    import re
    tables = {}
    for path in ENTITY_DIR.glob("*.java"):
        text = path.read_text(encoding="utf-8")
        m = re.search(r'@Table\(name\s*=\s*"(\w+)"', text)
        if not m or "@Entity" not in text:
            continue
        req = tables.setdefault(m.group(1), set())
        for ann, typ, field in java_fields(path):
            if "@Transient" in ann or "@OneToMany" in ann:
                continue
            if "@ElementCollection" in ann:
                ct = re.search(r'@CollectionTable\(name\s*=\s*"(\w+)".*?joinColumns\s*=\s*@JoinColumn\(name\s*=\s*"(\w+)"', ann)
                creq = tables.setdefault(ct.group(1), set())
                creq.add(ct.group(2))
                order = re.search(r'@OrderColumn\(name\s*=\s*"(\w+)"', ann)
                if order:
                    creq.add(order.group(1))
                element = re.search(r"<(\w+)>", typ).group(1)
                embeddable = ENTITY_DIR / f"{element}.java"
                if embeddable.exists():
                    for a2, t2, f2 in java_fields(embeddable):
                        creq |= required_columns(a2, t2, f2)
                continue
            req |= required_columns(ann, typ, field)
    return tables


def seed_inserts():
    """seed.sql의 표 이름 → INSERT가 채우는 열(같은 표 INSERT가 여러 번이면 각각)."""
    import re
    text = (harness.HERE / "seed.sql").read_text(encoding="utf-8")
    found = []
    for m in re.finditer(r"INSERT INTO (\w+)\s*\(([^)]*)\)", text):
        found.append((m.group(1), {c.strip() for c in m.group(2).split(",")}))
    return found


class SeedSchemaTest(unittest.TestCase):
    def test_엔티티를_읽어_알려진_NOT_NULL_열을_찾는다(self):
        req = entity_required()
        self.assertIn("snippet_order", req["place_review_snippets"])
        self.assertIn("place_id", req["place_review_snippets"])
        self.assertEqual(req["trip_members"], {"trip_id", "user_id", "role", "joined_at"})
        self.assertIn("version", req["trips"])
        self.assertNotIn("id", req["trips"])
        self.assertIn("place_id", req["place_photo_searches"])

    def test_seed의_모든_INSERT는_엔티티의_NOT_NULL_열을_채운다(self):
        req = entity_required()
        inserts = seed_inserts()
        self.assertGreaterEqual(len({t for t, _ in inserts}), 13)
        for table, cols in inserts:
            with self.subTest(table=table):
                self.assertIn(table, req, f"엔티티에 없는 표: {table}")
                self.assertEqual(req[table] - cols, set(), f"{table} INSERT에 빠진 NOT NULL 열")
                self.assertEqual(cols - req[table] - {"id"} - self.known(table), set(), f"{table} INSERT의 모르는 열")

    @staticmethod
    def known(table):
        """엔티티 어딘가에 있는 열 이름 전체(NOT NULL 아니어도, 표를 가리지 않는 느슨한 검사)."""
        import re
        cols = set()
        for path in ENTITY_DIR.glob("*.java"):
            for ann, typ, field in java_fields(path):
                cols |= set(re.findall(r'@(?:Join|Order)?Column\([^)]*?name\s*=\s*"(\w+)"', ann)) or {snake(field)}
        return cols


if __name__ == "__main__":
    unittest.main()
