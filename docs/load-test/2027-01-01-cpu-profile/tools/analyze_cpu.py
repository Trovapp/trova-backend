"""몰릴 때 앱 CPU를 쓰는 곳 찾기(#737) 분석. 표준 라이브러리와 JDK jfr 도구만.

  python analyze_cpu.py run --dir <회차 폴더>                       구간별 스레드 묶음·GC·JFR 표본 → cpu.json (M 회차는 #735 result.json도)
  python analyze_cpu.py report --root <회차들 위 폴더> --out <summary.md>   README 3절 값과 판정
  python analyze_cpu.py export --dir <회차 폴더> --to <레포 raw 폴더>      커밋할 것만(경로 가림) 옮김. JFR 파일은 옮기지 않는다

README 3절의 정의를 코드로 옮겼다.
- 구간: #735 analyze_queue와 같다(첫 요청 시각 + 단계마다 오르는 10초 뒤 유지 240초). 50·100·150명과 두 번째 150명.
- 앱 CPU: 컨테이너 cgroup usage_usec(2초마다)의 구간 차이. 그 안에서
  앱 JVM 프로세스(/proc/<pid>/stat, 끝난 스레드 포함)와 그 밖(컨테이너 안에서 도는 docker exec·jcmd 같은 도구 프로세스)을 나눈다.
  JVM은 스레드별(/proc/<pid>/task/*/stat, 10초마다)로 이름 묶음에 넣는다. 끝난 스레드의 마지막 10초 몫은 JVM 전체 - 스레드 합(남은 몫)으로 남는다.
- GC: SerialGC는 VM Thread에서 돈다. GC 기록의 gc,cpu(GC마다 User+Sys)를 구간 합으로 따로 센다. VM Thread - GC = 그 밖 VM 일.
- 요청 스레드 표본: JFR jdk.ExecutionSample(자바 코드를 도는 스레드만 찍힘). 요청 스레드(http-nio-8080-exec-*) 표본을
  (1) 일의 이름: 잎에서 뿌리 쪽으로 처음 만나는 JDK 밖 프레임의 묶음(Hibernate, JDBC 드라이버, Jackson, 보안 필터 등),
  (2) API: 스택 안 컨트롤러 메서드(src/main 컨트롤러의 매핑 주석에서 읽음). 지표 긁기·SSE는 스택으로 먼저 가른다.
"""
import argparse
import collections
import csv
import gzip
import json
import re
import shutil
import statistics
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
QUEUE_TOOLS = HERE.parents[1] / "2027-01-01-admission-queue" / "tools"
sys.path.insert(0, str(QUEUE_TOOLS))
import analyze_queue as aq  # noqa: E402  #735 분석(고치지 않음)

ai = aq.ai
scrub, jsonl, pct = ai.scrub, ai.jsonl, ai.pct
SEGS = [("load1", 50), ("load1", 100), ("load1", 150), ("load2", 150)]
SEG_NAME = {("load1", 50): "50명", ("load1", 100): "100명", ("load1", 150): "150명", ("load2", 150): "두 번째 150명"}

# ---------- 스레드 묶음(/proc 이름, 15자에서 잘림) ----------
THREAD_GROUPS = [
    ("요청 스레드", r"^http-nio-\d+-e"),
    ("VM Thread(GC와 그 밖 VM 일)", r"^VM Thread$"),
    ("컴파일러", r"^C[12] CompilerThre"),
    ("측정 도구(JFR)", r"^JFR "),
    ("측정 도구(jcmd 연결)", r"^Attach Listene"),
    ("Tomcat 연결(Poller·Acceptor·유틸)", r"^(http-nio-\d+-[PAC]|Catalina-utilit|container-\d)"),
    ("스케줄 작업(scheduling)", r"^(scheduling-|ThreadPoolTaskS)"),
    ("빈 시간 추천 검색 실행기", r"^gap-search-"),
    ("앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등)",
     r"^(trip-event|trip-push|trip-kafka|trip-sse|conversation-ss|push-|pipeline-|replan-|plan-|weather-check|geocoding-|usage-counter)"),
    ("바깥 HTTP 클라이언트(가짜 외부 API)", r"^(HttpClient-|OkHttp|Okio|Keep-Alive-Time|Read-Poller|Read-Updater|Write-Poller|Write-Updater)"),
    ("Kafka 리스너(spring-kafka)", r"^org\.springframe"),
    ("비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask)",
     r"^(ForkJoinPool|CompletableFutu|VirtualThread|task-|SimpleAsyncTask)"),
    ("연결 풀(Hikari)·JDBC 관리", r"^(Hikari|PostgreSQL-JDBC)"),
    ("Kafka 프로듀서·지표 내보내기", r"^(kafka|micrometer)"),
    ("JVM 관리", r"^(VM Periodic|Service Thread|Monitor Deflat|Common-Cleaner|Cleaner-\d|Signal Dispatch|Finalizer|Reference Hand|Notification Th|GC Thread|Sweeper|process reaper|java$)"),
    ("이름 없는 Thread-N", r"^Thread-\d+$"),
]


def thread_group(name):
    for g, rx in THREAD_GROUPS:
        if re.search(rx, name):
            return g
    return "그 밖: " + re.sub(r"[-_ ]?\d+$", "", name)


# ---------- 일의 이름(요청 스레드 표본) ----------
JDK_PREFIX = ("java.", "javax.", "jdk.", "sun.", "com.sun.", "jakarta.servlet.http.HttpServlet", "kotlin.")
WORK_RULES = [  # (이름, 프레임 접두) 잎 쪽에서 처음 만나는 JDK 밖 프레임에 맞춘다
    ("JDBC 드라이버(Postgres)", ("org.postgresql.",)),
    ("연결 풀(Hikari)", ("com.zaxxer.hikari.",)),
    ("Hibernate", ("org.hibernate.",)),
    ("Hibernate HQL 해석(ANTLR)", ("org.antlr.",)),
    ("캐시(Caffeine)", ("com.github.benmanes.caffeine.",)),
    ("Kafka 클라이언트", ("org.apache.kafka.",)),
    ("JSON(Jackson)", ("com.fasterxml.jackson.", "tools.jackson.")),
    ("JWT 검증", ("io.jsonwebtoken.", "com.nimbusds.", "org.springframework.security.oauth2.")),
    ("보안 필터(Spring Security)", ("org.springframework.security.",)),
    ("로그", ("ch.qos.logback.", "org.slf4j.", "org.apache.logging.", "org.jboss.logging.")),
    ("지표(Micrometer)", ("io.micrometer.", "io.prometheus.")),
    ("Tomcat", ("org.apache.catalina.", "org.apache.coyote.", "org.apache.tomcat.")),
    ("Spring 데이터·트랜잭션", ("org.springframework.data.", "org.springframework.orm.", "org.springframework.transaction.",
                             "org.springframework.jdbc.", "org.springframework.dao.")),
    ("Spring MVC", ("org.springframework.web.", "org.springframework.http.")),
    ("Spring AOP·빈", ("org.springframework.aop.", "org.springframework.cglib.", "org.springframework.beans.", "org.springframework.context.")),
    ("Spring 그 밖", ("org.springframework.",)),
    ("바이트 코드 생성 프록시", ("net.bytebuddy.",)),
]
OWN = "com.trova."


def frame_method(fr):
    """'pkg.Class.method(Args) line: N' → 'pkg.Class.method'."""
    return fr.split("(", 1)[0].strip()


def work_of(frames):
    """frames: 잎 → 뿌리. 잎 쪽 JDK 프레임은 그것을 부른 라이브러리 몫으로 센다."""
    for fr in frames:
        if fr.startswith(JDK_PREFIX):
            continue
        for name, prefixes in WORK_RULES:
            if fr.startswith(prefixes):
                return name
        if fr.startswith(OWN):
            cls = fr.rsplit(".", 1)[0]
            simple = cls.rsplit(".", 1)[-1].split("$")[0]
            if simple == "ApiAdmissionFilter":
                return "입장 필터"
            if simple.endswith("Filter"):
                return "우리 필터: " + simple
            return "우리 코드: " + simple
        return "그 밖 라이브러리: " + ".".join(fr.split(".")[:2])
    return "JDK만"


def context_of(frames):
    """스택 전체로 먼저 가르는 일: 지표 긁기, SSE 보내기, 입장 필터 대기 처리."""
    joined = "\n".join(frames)
    if "PrometheusScrapeEndpoint" in joined or "PrometheusMeterRegistry.scrape" in joined:
        return "지표 긁기(/actuator/prometheus)"
    if "SseEmitter" in joined or "ResponseBodyEmitter" in joined:
        return "SSE"
    return None


# ---------- 컨트롤러 메서드 → API ----------
def controller_map():
    out = {}
    ann = re.compile(r"@(Get|Post|Put|Patch|Delete|Request)Mapping\s*(\(([^)]*)\))?")
    for p in (REPO / "src/main/java").rglob("*Controller.java"):
        src = p.read_text(encoding="utf-8")
        pkg = re.search(r"^package\s+([\w.]+);", src, re.M).group(1)
        cls_m = re.search(r"\bclass\s+(\w+)", src)
        if not cls_m:
            continue
        cls = cls_m.group(1)
        head = src[:cls_m.start()]
        base = ""
        for m in ann.finditer(head):
            if m.group(1) == "Request":
                v = re.search(r'"([^"]*)"', m.group(3) or "")
                base = v.group(1) if v else ""
        body = src[cls_m.end():]
        for m in ann.finditer(body):
            if m.group(1) == "Request":
                continue
            args = m.group(3) or ""
            v = re.search(r'"([^"]*)"', args)
            path = base + (v.group(1) if v else "")
            sig = re.search(r"\s(\w+)\s*\(", body[m.end():m.end() + 400])
            if sig:
                out[f"{pkg}.{cls}.{sig.group(1)}"] = f"{m.group(1).upper()} {path}"
    return out


CTRL = None


def api_of(frames):
    global CTRL
    if CTRL is None:
        CTRL = controller_map()
    for fr in reversed(frames):  # 뿌리 쪽에서 처음 만나는 컨트롤러 메서드
        if fr in CTRL:
            return CTRL[fr]
    return None


# ---------- 읽기 ----------
def windows(d, meta):
    """#735 analyze_queue와 같은 구간(첫 시도 요청 시각 기준)."""
    out = {}
    for k in meta.get("k6", []):
        rows = [r for r in ai.load_requests(d, k["name"]) if not r["api"].endswith("[sse]") and str(r["att"]) == "1"]
        t_first = min(r["t"] - r["ms"] / 1000 for r in rows) if rows else k["t0"]
        cum = 0
        for s in k["stages"].split(","):
            users, secs = map(int, s.split(":"))
            out[(k["name"], users)] = (t_first + cum + 10, t_first + cum + 10 + secs)
            cum += 10 + secs
    return out


def gc_cpu(d):
    """gc,cpu 줄: (시각, User+Sys 초, Real 초)."""
    rx = re.compile(r"^\[([^\]]+)\].*gc,cpu.*User=([\d.]+)s Sys=([\d.]+)s Real=([\d.]+)s")
    out = []
    for p in ai.gc_files(d):
        op = gzip.open if str(p).endswith(".gz") else open
        with op(p, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                m = rx.search(line)
                if m:
                    out.append((datetime.fromisoformat(m.group(1).replace("+0900", "+09:00")).timestamp(),
                                float(m.group(2)) + float(m.group(3)), float(m.group(4))))
    return out


def load_threads(d):
    p = d / "threads.jsonl"
    if not p.exists():
        p = d / "threads.jsonl.gz"
    if not p.exists():
        return None, []
    op = gzip.open if p.suffix == ".gz" else open
    head, rows = None, []
    with op(p, "rt", encoding="utf-8") as f:
        for line in f:
            x = json.loads(line)
            if "clk_tck" in x:
                head = x
            else:
                rows.append(x)
    return head, rows


def thread_split(head, rows, t0, t1):
    """구간 [t0, t1] 안 표본들로 스레드 묶음별 CPU 초. 이웃 표본 사이 차이를 스레드마다 더한다(새 스레드는 처음 값 전체)."""
    sel = [r for r in rows if t0 - 6 <= r["t"] <= t1 + 6]
    if len(sel) < 2:
        return None
    tck = head["clk_tck"]
    groups, names = collections.Counter(), collections.Counter()
    for a, b in zip(sel, sel[1:]):
        prev = {x[0]: x for x in a["th"]}
        for tid, name, ut, st in b["th"]:
            p = prev.get(tid)
            dv = (ut + st) - ((p[2] + p[3]) if p and p[1] == name else 0)
            if dv <= 0:
                continue
            groups[thread_group(name)] += dv / tck
            names[re.sub(r"\d+$", "#", name)] += dv / tck
    proc = ((sel[-1]["p"][0] + sel[-1]["p"][1]) - (sel[0]["p"][0] + sel[0]["p"][1])) / tck
    return {"t0": sel[0]["t"], "t1": sel[-1]["t"], "proc_s": round(proc, 2), "groups": {k: round(v, 2) for k, v in groups.most_common()},
            "names": {k: round(v, 2) for k, v in names.most_common(40)}, "rest_s": round(proc - sum(groups.values()), 2)}


def cgroup_at(cpu, t):
    """t 시각의 누적 cgroup CPU(초)를 2초 점 사이 직선으로."""
    a = [x for x in cpu if "usage_usec" in x]
    for x, y in zip(a, a[1:]):
        if x["t"] <= t <= y["t"]:
            return (x["usage_usec"] + (y["usage_usec"] - x["usage_usec"]) * (t - x["t"]) / max(1e-9, y["t"] - x["t"])) / 1e6
    return None


def cgroup_between(cpu, t0, t1):
    a = [x for x in cpu if t0 <= x["t"] <= t1 and "usage_usec" in x]
    if len(a) < 2:
        return None
    return {"t0": a[0]["t"], "t1": a[-1]["t"], "cpu_s": (a[-1]["usage_usec"] - a[0]["usage_usec"]) / 1e6,
            "throttled_s": (a[-1].get("throttled_usec", 0) - a[0].get("throttled_usec", 0)) / 1e6}


JFR_TIME = re.compile(r"startTime = (\d\d):(\d\d):(\d\d)\.(\d+) \((\d{4})-(\d\d)-(\d\d)\)")


def jfr_samples(path):
    """jfr print 출력을 줄마다 읽어 (시각, 스레드 이름, 프레임들[잎 → 뿌리])를 낸다. 파일을 메모리에 다 올리지 않는다."""
    p = subprocess.Popen(["jfr", "print", "--events", "jdk.ExecutionSample", "--stack-depth", "512", str(path)],
                         stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace")
    t, thread, frames, in_stack, cut = None, None, [], False, False
    for line in p.stdout:
        s = line.strip()
        if s.startswith("jdk.ExecutionSample"):
            t, thread, frames, in_stack, cut = None, None, [], False, False
        elif s.startswith("startTime"):
            m = JFR_TIME.search(s)
            if m:
                hh, mm, ss, frac, y, mo, dd = m.groups()
                t = time.mktime((int(y), int(mo), int(dd), int(hh), int(mm), int(ss), 0, 0, -1)) + float("0." + frac)
        elif s.startswith("sampledThread"):
            m = re.search(r'"([^"]*)"', s)
            thread = m.group(1) if m else "?"
        elif s.startswith("stackTrace = ["):
            in_stack = True
        elif in_stack and s == "]":
            in_stack = False
        elif in_stack and s == "...":
            cut = True
        elif in_stack and s:
            frames.append(frame_method(s))
        elif s == "}" and t is not None:
            yield t, thread, frames, cut
            t = None
    p.wait()


def jfr_summary(path):
    r = subprocess.run(["jfr", "summary", str(path)], capture_output=True, text=True, encoding="utf-8", errors="replace")
    ev = {}
    for line in (r.stdout or "").splitlines():
        m = re.match(r"\s+(jdk\.\w+)\s+(\d+)\s+(\d+)", line)
        if m and int(m.group(2)):
            ev[m.group(1)] = int(m.group(2))
    return ev


def jfr_windows(d, wins):
    """구간마다 표본 수: 스레드 묶음별, 요청 스레드의 일·API·잎 프레임, 접은 스택(커밋용)."""
    res = {k: {"samples": 0, "truncated": 0, "thread_groups": collections.Counter(), "work": collections.Counter(), "api": collections.Counter(),
               "api_work": collections.Counter(), "leaf": collections.Counter(), "own_incl": collections.Counter(),
               "folded": collections.Counter()} for k in wins}
    summaries = {}
    for jf in sorted(d.glob("cpu-*.jfr")):
        summaries[jf.name] = jfr_summary(jf)
        for t, thread, frames, cut in jfr_samples(jf):
            for k, (t0, t1) in wins.items():
                if t0 <= t < t1:
                    break
            else:
                continue
            r = res[k]
            r["samples"] += 1
            g = thread_group(thread[:15])
            r["thread_groups"][g] += 1
            if g != "요청 스레드":
                continue
            r["truncated"] += 1 if cut else 0
            ctx = context_of(frames)
            work = ctx or work_of(frames)
            api = ctx or api_of(frames) or ("스택이 잘려 API 모름" if cut else "컨트롤러 밖(필터·응답 쓰기 등)")
            r["work"][work] += 1
            r["api"][api] += 1
            r["api_work"][f"{api} | {work}"] += 1
            leaf = next((f for f in frames if not f.startswith(JDK_PREFIX)), frames[0] if frames else "?")
            r["leaf"][leaf] += 1
            for f in set(frames):
                if f.startswith(OWN):
                    r["own_incl"][f] += 1
            # 접은 스택: 뿌리 → 잎, JDK 프레임은 빼서 줄인다(커밋 크기)
            kept = [f for f in reversed(frames) if not f.startswith(JDK_PREFIX)][-40:]
            # 잎 쪽 40개만 남기면 컨트롤러 프레임이 잘려 API를 다시 셀 수 없다(검증 지적). 전체 스택으로 정한 API를 뿌리 자리에 붙인다
            r["folded"][";".join([f"[API {api}]"] + kept)] += 1
    out = {}
    for k, r in res.items():
        out[k] = {"samples": r["samples"], "truncated": r["truncated"], "thread_groups": dict(r["thread_groups"].most_common()), "work": dict(r["work"].most_common()),
                  "api": dict(r["api"].most_common()), "api_work": dict(r["api_work"].most_common(200)),
                  "leaf": dict(r["leaf"].most_common(60)), "own_incl": dict(r["own_incl"].most_common(60))}
        out[k]["_folded"] = r["folded"]
    return out, summaries


def req_counts(d, name, t0, t1):
    """구간 안 요청 수: API별 모든 시도(SSE 뺌)와 첫 시도."""
    allc, first, served = collections.Counter(), collections.Counter(), collections.Counter()
    for r in ai.load_requests(d, name):
        if t0 <= r["t"] < t1 and not r["api"].endswith("[sse]"):
            allc[r["api"]] += 1
            if str(r["att"]) == "1":
                first[r["api"]] += 1
            if r["st"] != 503:
                served[r["api"]] += 1
    return allc, first, served


def solo_points(path):
    """solo_api.js의 req 점: (시각, 상태)."""
    out = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            if '"Point"' not in line or '"req"' not in line:
                continue
            p = json.loads(line)
            if p.get("metric") != "req":
                continue
            out.append((ai.epoch(p["data"]["time"]), int((p["data"].get("tags") or {}).get("st") or 0), float(p["data"]["value"])))
    return out


def cmd_run_solo(d, meta):
    solo = json.loads((d / "solo.json").read_text(encoding="utf-8"))
    cpu = jsonl(d / "cpu.jsonl")
    i0, i1 = solo["idle"]
    idle = cgroup_between(cpu, i0 + 5, i1 - 2)
    idle_rate = idle["cpu_s"] / (idle["t1"] - idle["t0"])
    apis = []
    for a in solo["apis"]:
        csvp = d / f"solo-{a['api']}.csv.gz"
        if not csvp.exists():
            pts = solo_points(d / f"points-{a['label']}.json")
            with gzip.open(csvp, "wt", encoding="utf-8", newline="") as f:
                w = csv.writer(f)
                w.writerow(["t", "st", "ms"])
                for t, st, ms in pts:
                    w.writerow([round(t, 3), st, round(ms, 1)])
            (d / f"points-{a['label']}.json").unlink()
        rows = []
        with gzip.open(csvp, "rt", encoding="utf-8") as f:
            for r in csv.DictReader(f):
                rows.append((float(r["t"]), int(r["st"]), float(r["ms"])))
        # 유지 구간: 처음 20초(예열)를 빼고 k6가 끝나기 전까지
        t0, t1 = a["t0"] + 20, a["t0"] + solo["secs"] + 2
        sel = [r for r in rows if t0 <= r[0] < t1]
        c = cgroup_between(cpu, t0, t1)
        secs = c["t1"] - c["t0"]
        n = len([r for r in rows if c["t0"] <= r[0] < c["t1"]])
        extra = c["cpu_s"] - idle_rate * secs
        apis.append({"api": a["api"], "n": n, "secs": round(secs, 1), "ok_pct": round(100 * sum(1 for r in sel if 0 < r[1] < 400) / max(1, len(sel)), 2),
                     "st": dict(collections.Counter(str(r[1]) for r in sel)), "p50": pct([r[2] for r in sel], 50), "p95": pct([r[2] for r in sel], 95),
                     "cores": round(c["cpu_s"] / secs, 3), "cpu_ms_per_req": round(1000 * extra / max(1, n), 2),
                     "cpu_ms_per_req_gross": round(1000 * c["cpu_s"] / max(1, n), 2), "throttled_s": round(c["throttled_s"], 1)})
        print(f"  S1 {a['api']}: {n}건, 성공 {apis[-1]['ok_pct']}%, 앱 {apis[-1]['cores']}코어, 요청당 {apis[-1]['cpu_ms_per_req']}ms(쉼 뺌)")
    out = {"kind": "solo", "idle_cores": round(idle_rate, 4), "apis": apis, "verify_ok": meta.get("verify", {}).get("ok"),
           "prom_app_interval": meta.get("prom_app_interval"), "egress_attempts": meta.get("egress_attempts")}
    (d / "cpu.json").write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
    return out


def cmd_run(a):
    d = Path(a.dir)
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    prof = meta.get("cpu_profile_737") or {}
    if prof.get("kind") == "solo":
        return cmd_run_solo(d, meta)
    res = aq.cmd_run(argparse.Namespace(dir=str(d)))
    wins = windows(d, meta)
    cpu = jsonl(d / "cpu.jsonl")
    head, trows = load_threads(d)
    gcs = gc_cpu(d)
    pauses = ai.parse_gc(ai.gc_files(d))
    jfr, summaries = jfr_windows(d, wins) if list(d.glob("cpu-*.jfr")) else ({}, {})
    folded_all = []
    segs = []
    for key in SEGS:
        if key not in wins:
            continue
        t0, t1 = wins[key]
        s = {"seg": key[0], "users": key[1], "t0": t0, "t1": t1}
        base = next((x for x in res["segments"] if x["seg"] == key[0] and x["users"] == key[1]), {})
        s.update({k: base.get(k) for k in ("n", "app_cpu", "cpu_ms_per_req", "full", "young", "gc_pause_pct", "p95", "r503_pct", "fin_p95", "fail_pct")})
        # CPU 빠르기 점검: Full GC 한 번의 CPU ms(같은 크기 힙을 훑는 같은 일). 호스트 쪽에서 CPU가 느려지면 커진다(7절).
        fulls = [g for g in pauses if t0 <= g["t"] < t1 and g["kind"] == "Full" and "Heap" not in g["cause"]]
        fcpu = [min(gcs, key=lambda x: abs(x[0] - g["t"]))[1] for g in fulls] if gcs else []
        s["full_gc_cpu_ms"] = round(1000 * statistics.median(fcpu)) if fcpu else None
        s["full_gc_after_mib"] = statistics.median([g["after_m"] for g in fulls]) if fulls else None
        allc, first, served = req_counts(d, key[0], t0, t1)
        s["req_all"] = sum(allc.values())
        s["req_served"] = sum(served.values())
        s["req_all_by_api"] = dict(allc.most_common())
        s["req_served_by_api"] = dict(served.most_common())
        s["ok_first"] = None
        ts = thread_split(head, trows, t0, t1) if head else None
        if ts:
            c0, c1 = cgroup_at(cpu, ts["t0"]), cgroup_at(cpu, ts["t1"])
            cg = c1 - c0
            g = [x for x in gcs if ts["t0"] <= x[0] < ts["t1"]]
            ts.update({"cgroup_s": round(cg, 2), "other_proc_s": round(cg - ts["proc_s"], 2),
                       "gc_cpu_s": round(sum(x[1] for x in g), 2), "gc_real_s": round(sum(x[2] for x in g), 2), "secs": round(ts["t1"] - ts["t0"], 1),
                       # 요청 수는 정확한 구간 [t0, t1]로 센다. 스레드 표본은 10초마다라 구간이 235~249초가 되므로, 요청당 값은 win_secs / secs로 맞춘다(검증 지적)
                       "win_secs": round(t1 - t0, 1)})
            s["threads"] = ts
        if key in jfr:
            j = dict(jfr[key])
            folded = j.pop("_folded")
            for st, n in folded.items():
                folded_all.append(f"{key[0]}-{key[1]};{st} {n}")
            s["jfr"] = j
        segs.append(s)
    out = {"kind": "m", "tools": prof.get("tools"), "jfr_period": prof.get("jfr_period"), "segments": segs, "jfr_events": summaries,
           "verify_ok": res.get("verify_ok"), "prom_app_interval": res.get("prom_app_interval"), "egress_attempts": res.get("egress_attempts"),
           "jar_sha256_16": meta.get("jar_sha256_16")}
    (d / "cpu.json").write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
    if folded_all:
        with gzip.open(d / "folded.txt.gz", "wt", encoding="utf-8") as f:
            f.write("\n".join(folded_all) + "\n")
    for s in segs:
        t = s.get("threads") or {}
        print(f"  {SEG_NAME[(s['seg'], s['users'])]}: 앱 {s['app_cpu']} 요청당 {s['cpu_ms_per_req']}ms | cgroup {t.get('cgroup_s')}s JVM {t.get('proc_s')}s"
              f" GC {t.get('gc_cpu_s')}s 묶음 {list((t.get('groups') or {}).items())[:5]} | 표본 {(s.get('jfr') or {}).get('samples')}")
    return out


# ---------- report ----------
def med(v):
    v = [x for x in v if x is not None]
    return round(statistics.median(v), 2) if v else None


def rng(v):
    v = [x for x in v if x is not None]
    return f"{min(v):.2f}~{max(v):.2f}" if v else "-"


def shares(s):
    """구간 하나의 앱 CPU 나눔(초와 %). M1의 묶음."""
    t = s.get("threads")
    if not t:
        return None
    g = t["groups"]
    total = t["cgroup_s"]
    vm = g.get("VM Thread(GC와 그 밖 VM 일)", 0.0)
    gc = min(t["gc_cpu_s"], vm) if vm else t["gc_cpu_s"]
    parts = collections.OrderedDict()
    parts["GC(SerialGC, gc,cpu 기록)"] = gc
    parts["그 밖 VM 일(VM Thread - GC)"] = max(0.0, vm - gc)
    parts["요청 스레드"] = g.get("요청 스레드", 0.0)
    parts["컴파일러"] = g.get("컴파일러", 0.0)
    parts["측정 도구(JFR 스레드)"] = g.get("측정 도구(JFR)", 0.0)
    parts["측정 도구(컨테이너 안 docker exec·jcmd)"] = max(0.0, t["other_proc_s"])
    named_rest = 0.0
    for k, v in g.items():
        if k in ("VM Thread(GC와 그 밖 VM 일)", "요청 스레드", "컴파일러", "측정 도구(JFR)"):
            continue
        parts[k] = v
        named_rest += v
    parts["이름 없음(끝난 스레드의 마지막 몫, 반올림)"] = max(0.0, t["rest_s"])
    unexplained = max(0.0, t["rest_s"]) + sum(v for k, v in g.items() if k.startswith("그 밖: "))
    # scale: 스레드 표본 구간의 CPU 초를 요청 수를 센 정확한 구간 길이로 맞추는 비(구간 안 CPU 속도가 고르다고 봄). 몫(%)에는 쓰지 않는다
    win = t.get("win_secs") or t["secs"]
    return {"total": total, "secs": t["secs"], "win_secs": win, "scale": win / t["secs"] if t["secs"] else 1.0,
            "parts": parts, "explained_pct": round(100 * (1 - unexplained / total), 1) if total else None}


SOLO_KEYS = ["GET /api/bookmarks", "GET /api/trip-places/{id}/details", "GET /api/trip-places/{id}/photos",
             "GET /api/trips/{tripId}/days/{day}/gap-recommendations", "GET /api/places/pending"]
SOLO_NAME = dict(zip(["bookmarks", "trip_place_details", "trip_place_photos", "gap", "pending"], SOLO_KEYS))


def api_estimates(s):
    """구간 하나에서 API별 요청당 CPU(ms). 3.1절 정의."""
    t, j = s["threads"], s["jfr"]
    scale = (t.get("win_secs") or t["secs"]) / t["secs"] if t.get("secs") else 1.0
    req_cpu = t["groups"].get("요청 스레드", 0.0) * scale
    total_req_samples = sum(j["api"].values())
    known = {k: v for k, v in j["api"].items() if k.startswith(("GET ", "POST ", "PUT ", "PATCH ", "DELETE "))}
    unknown_share = 1 - sum(known.values()) / total_req_samples if total_req_samples else 1
    served_all = s.get("req_served") or 0
    jvm_other = t["proc_s"] * scale - req_cpu
    common_ms = 1000 * (req_cpu * unknown_share + jvm_other) / served_all if served_all else None
    out = {}
    for api, n in (s.get("req_served_by_api") or {}).items():
        own = 1000 * req_cpu * known.get(api, 0) / total_req_samples / n if (n and total_req_samples) else None
        out[api] = {"served": n, "own_ms": round(own, 2) if own is not None else None, "common_ms": round(common_ms, 2) if common_ms else None,
                    "total_ms": round(own + common_ms, 2) if (own is not None and common_ms) else None}
    return out


SKIP = set()


def skip_run(n, key):
    """7절: CPU 빠르기 점검으로 뺀 회차·구간(--skip 회차:load1-50 처럼)."""
    return f"{n}:{key[0]}-{key[1]}" in SKIP or f"{n}:*" in SKIP


def cmd_report(a):
    SKIP.update(x for x in (a.skip or "").split(",") if x)
    root = Path(a.root)
    runs = []
    for d in sorted(root.iterdir()):
        p = d / "cpu.json"
        if p.exists():
            runs.append((d.name, json.loads(p.read_text(encoding="utf-8"))))
    lines = ["# 결과 요약(analyze_cpu.py report가 만듦)", "", f"뺀 회차·구간: {', '.join(sorted(SKIP)) or '없음'}. 모은 켬 회차의 JFR 간격: {a.period}", ""]
    mruns = [(n, r) for n, r in runs if r["kind"] == "m"]
    # 켬 회차는 JFR 간격 하나만 모은다(기본 20ms). 3.3절의 50ms 회차는 --period "50 ms"로 따로 낸다
    on = [(n, r) for n, r in mruns if r.get("tools") == "on" and (r.get("jfr_period") or "20 ms") == a.period]
    off = [(n, r) for n, r in mruns if r.get("tools") == "off"]
    lines += ["## 회차", "", "| 회차 | 도구 | JFR 간격 | 옵션 확인 | 긁기 | 바깥 호출 |", "|---|---|---|---|---|---|"]
    for n, r in runs:
        lines.append(f"| {n} | {r.get('tools', 'off')} | {r.get('jfr_period') or '-'} | {r.get('verify_ok')} | {r.get('prom_app_interval')} | {r.get('egress_attempts')} |")
    # M1
    lines += ["", "## M1 앱 CPU 나눔(구간 CPU 초에 대한 %)", ""]
    for key in SEGS:
        rows = {}
        expl = []
        for n, r in on:
            s = (None if skip_run(n, key) else next((x for x in r["segments"] if (x["seg"], x["users"]) == key), None))
            sh = shares(s) if s else None
            if not sh:
                continue
            expl.append(sh["explained_pct"])
            for k, v in sh["parts"].items():
                rows.setdefault(k, {})[n] = 100 * v / sh["total"]
        if not rows:
            continue
        names = [n for n, _ in on if not skip_run(n, key)]
        lines += [f"### {SEG_NAME[key]}", "", "| 묶음 | " + " | ".join(names) + " | 중앙값 |", "|---" * (len(names) + 2) + "|"]
        for k, per in sorted(rows.items(), key=lambda kv: -statistics.median(kv[1].values())):
            if max(per.values()) < 0.05:
                continue
            lines.append(f"| {k} | " + " | ".join(f"{per.get(n, 0):.1f}" for n in names) + f" | {statistics.median(per.values()):.1f} |")
        lines.append(f"| **이름 있는 묶음으로 설명한 몫** | " + " | ".join(f"{e}" for e in expl) + f" | {med(expl)} |")
        lines.append("")
    # 요청당
    lines += ["### 요청당 CPU(ms, 503 아닌 시도 하나에, 도구 켠 회차 중앙값과 폭)", "",
              "| 구간 | 503 아닌 시도/초 | 앱 전체 | 요청 스레드 | GC | 측정 도구(컨테이너 안 + JFR) | 그 밖 JVM |", "|---|---|---|---|---|---|---|"]
    for key in SEGS:
        vals = collections.defaultdict(list)
        for n, r in on:
            if skip_run(n, key):
                continue
            s = (None if skip_run(n, key) else next((x for x in r["segments"] if (x["seg"], x["users"]) == key), None))
            sh = shares(s) if s else None
            if not sh or not s.get("req_served"):
                continue
            q = s["req_served"]
            p = sh["parts"]
            tools = p["측정 도구(JFR 스레드)"] + p["측정 도구(컨테이너 안 docker exec·jcmd)"] + p.get("측정 도구(jcmd 연결)", 0.0)
            gc = p["GC(SerialGC, gc,cpu 기록)"]
            req = p["요청 스레드"]
            k = sh["scale"]
            vals["rate"].append(q / sh["win_secs"])
            vals["all"].append(1000 * sh["total"] * k / q)
            vals["req"].append(1000 * req * k / q)
            vals["gc"].append(1000 * gc * k / q)
            vals["tools"].append(1000 * tools * k / q)
            vals["other"].append(1000 * (sh["total"] - tools - gc - req) * k / q)
        if vals:
            lines.append(f"| {SEG_NAME[key]} | " + " | ".join(f"{med(vals[k])} ({rng(vals[k])})" for k in ("rate", "all", "req", "gc", "tools", "other")) + " |")
    lines += ["", "### CPU 빠르기 점검: Full GC 한 번의 CPU ms(중앙값)와 Full GC 뒤 힙 MiB", "", "| 회차 | 50명 | 100명 | 150명 | 두 번째 150명 |", "|---|---|---|---|---|"]
    for n, r in mruns:
        cells = []
        for key in SEGS:
            s = next((x for x in r["segments"] if (x["seg"], x["users"]) == key), None)
            cells.append(f"{s.get('full_gc_cpu_ms')} / {s.get('full_gc_after_mib')}" + (" (뺌)" if skip_run(n, key) else "") if s else "-")
        lines.append(f"| {n} | " + " | ".join(cells) + " |")
    lines.append("")
    # 순위
    lines += ["### 회차마다 순위(큰 것부터 위 4개)", ""]
    for key in SEGS:
        for n, r in on:
            s = (None if skip_run(n, key) else next((x for x in r["segments"] if (x["seg"], x["users"]) == key), None))
            sh = shares(s) if s else None
            if sh:
                top = sorted(sh["parts"].items(), key=lambda kv: -kv[1])[:4]
                lines.append(f"- {SEG_NAME[key]} {n}: " + " > ".join(k for k, _ in top))
    # M2
    lines += ["", "## M2 요청 스레드 표본(JFR)", ""]
    for key in SEGS:
        agg_w, agg_a, tot, cut = collections.Counter(), collections.Counter(), 0, 0
        per_run = []
        for n, r in on:
            s = (None if skip_run(n, key) else next((x for x in r["segments"] if (x["seg"], x["users"]) == key), None))
            j = (s or {}).get("jfr")
            if not j:
                continue
            req_n = sum(j["work"].values())
            per_run.append((n, req_n, j["samples"]))
            for k, v in j["work"].items():
                agg_w[k] += v
            for k, v in j["api"].items():
                agg_a[k] += v
            tot += req_n
            cut += j.get("truncated", 0)
        if not tot:
            continue
        unnamed = sum(v for k, v in agg_w.items() if k == "JDK만" or k.startswith("그 밖 라이브러리"))
        lines += [f"### {SEG_NAME[key]}: 요청 스레드 표본 {tot}개(회차 {', '.join(f'{n} {q}/{s}' for n, q, s in per_run)})", "",
                  f"이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **{100 * (tot - unnamed) / tot:.1f}%**, 잘린 스택 {cut}개(모든 스레드 표본 기준)", "",
                  "| 일 | 표본 % |", "|---|---|"]
        for k, v in agg_w.most_common(25):
            lines.append(f"| {k} | {100 * v / tot:.1f} |")
        lines += ["", "| API(컨트롤러) | 표본 % |", "|---|---|"]
        for k, v in agg_a.most_common(20):
            lines.append(f"| {k} | {100 * v / tot:.1f} |")
        lines.append("")
    # API별 요청당 CPU(섞은 흐름, 3.1절)
    lines += ["## API별 요청당 CPU(섞은 흐름, 도구 켠 회차 중앙값)", "",
              "API 몫 = 요청 스레드 CPU × 그 API 표본 몫 ÷ 그 API의 503 아닌 시도. 공통 = (요청 스레드 CPU 가운데 API를 모르는 표본 몫 + 요청 스레드 밖 JVM 전체) ÷ 모든 503 아닌 시도.", "",
              "| 구간 | API | 503 아닌 시도 | API 몫 ms | 공통 ms | 합 ms |", "|---|---|---|---|---|---|"]
    for key in SEGS:
        per = collections.defaultdict(list)
        for n, r in on:
            s = (None if skip_run(n, key) else next((x for x in r["segments"] if (x["seg"], x["users"]) == key), None))
            if not s or not s.get("jfr") or not s.get("threads"):
                continue
            est = api_estimates(s)
            for api, v in est.items():
                per[api].append(v)
        for api in SOLO_KEYS:
            v = per.get(api)
            if not v:
                continue
            lines.append(f"| {SEG_NAME[key]} | {api} | {med([x['served'] for x in v])} | {med([x['own_ms'] for x in v])} | {med([x['common_ms'] for x in v])} | {med([x['total_ms'] for x in v])} |")
    lines.append("")
    # S2 켬·끔
    lines += ["## S2 도구 켬·끔", "", "| 구간 | 값 | 켬 중앙값(폭) | 끔 중앙값(폭) |", "|---|---|---|---|"]
    for key in SEGS:
        for m, label in (("cpu_ms_per_req", "요청당 CPU ms(첫 시도)"), ("n", "첫 시도 요청 수"), ("p95", "첫 시도 p95 ms"), ("full", "Full GC")):
            v_on = [None if skip_run(n, key) else next((x.get(m) for x in r["segments"] if (x["seg"], x["users"]) == key), None) for n, r in on]
            v_off = [None if skip_run(n, key) else next((x.get(m) for x in r["segments"] if (x["seg"], x["users"]) == key), None) for n, r in off]
            lines.append(f"| {SEG_NAME[key]} | {label} | {med(v_on)} ({rng(v_on)}) | {med(v_off)} ({rng(v_off)}) |")
    # S1
    solo = [(n, r) for n, r in runs if r["kind"] == "solo"]
    if solo:
        lines += ["", "## S1 API 따로", "", "| API | 건수 | 성공 % | p95 ms | 앱 코어 | 요청당 CPU ms(쉼 뺌) |", "|---|---|---|---|---|---|"]
        for n, r in solo:
            lines.append(f"| (쉼) | | | | {r['idle_cores']} | |")
            for x in r["apis"]:
                lines.append(f"| {x['api']} | {x['n']} | {x['ok_pct']} | {x['p95']} | {x['cores']} | {x['cpu_ms_per_req']} |")
    Path(a.out).write_bytes(("\n".join(lines) + "\n").encode("utf-8"))  # 윈도우에서도 LF
    print(f"썼음: {a.out}")


def read_folded(root, seg=None, period=None):
    """raw/<회차>/folded.txt.gz: '<구간>;[API <전체 스택으로 정한 API>];<뿌리 … 잎, JDK 프레임 뺌, 잎 쪽 40개> <수>'.
    [API …] 자리는 #737 검증 뒤 더했다. 프레임에서는 빼고 api로 따로 낸다(없던 파일은 None)."""
    for run, w, frames, n, _ in read_folded_api(root, seg, period):
        yield run, w, frames, n


def run_period(d):
    """회차 폴더의 JFR 간격(cpu.json의 jfr_period, 없으면 20 ms)."""
    try:
        return json.loads((d / "cpu.json").read_text(encoding="utf-8")).get("jfr_period") or "20 ms"
    except (OSError, ValueError):
        return "20 ms"


def read_folded_api(root, seg=None, period=None):
    for p in sorted(Path(root).glob("*/folded.txt.gz")):
        if period and run_period(p.parent) != period:
            continue
        with gzip.open(p, "rt", encoding="utf-8") as f:
            for line in f:
                st, _, n = line.rstrip("\n").rpartition(" ")
                w, _, rest = st.partition(";")
                if seg and w != seg:
                    continue
                frames = rest.split(";") if rest else []
                api = None
                if frames and frames[0].startswith("[API ") and frames[0].endswith("]"):
                    api = frames.pop(0)[5:-1]
                yield p.parent.name, w, frames, int(n), api


def cmd_apis(a):
    """레포 raw의 접은 스택만으로 요청 스레드 표본의 API 몫(M2)을 다시 센다."""
    skip = set(x for x in (a.skip or "").split(",") if x)
    tot, c, missing = 0, collections.Counter(), 0
    for run, w, frames, n, api in read_folded_api(a.root, a.seg, a.period):
        if f"{run}:{w}" in skip:
            continue
        if api is None:
            missing += n
            continue
        tot += n
        c[api] += n
    if missing:
        print(f"[API …] 자리가 없는 표본 {missing}개는 뺐다(예전 파일)")
    print(f"요청 스레드 표본 {tot}개")
    for k, v in c.most_common(a.top):
        print(f"  {100 * v / tot:5.1f}%  {k}")


def cmd_drill(a):
    """일 하나(잎 쪽 첫 JDK 밖 프레임 묶음)를 그것을 부른 쪽 프레임으로 나눈다. 접은 스택만 쓰므로 레포 raw로 다시 낼 수 있다."""
    prefixes = dict(WORK_RULES).get(a.work)
    tot, c, callers = 0, collections.Counter(), collections.Counter()
    for run, w, frames, n in read_folded(a.root, a.seg, a.period):
        if a.skip and f"{run}:{w}" in a.skip.split(","):
            continue
        tot += n
        leaf_first = list(reversed(frames))
        if prefixes:
            # 접은 스택은 JDK 프레임을 뺐으므로 work_of가 본 일과 같다(지표 긁기·SSE 같은 스택 전체 가름은 하지 않음)
            if not leaf_first or work_of(leaf_first) != a.work:
                continue
            c[leaf_first[0].rsplit(".", 1)[0]] += n
            caller = next((f for f in leaf_first if work_of([f]) != a.work), "?")
            callers[caller] += n
        else:
            hit = next((f for f in leaf_first if a.work in f), None)
            if hit:
                c[hit] += n
                callers[next((f for f in leaf_first[leaf_first.index(hit) + 1:] if not f.startswith(("org.springframework.aop", "org.springframework.cglib"))), "?")] += n
    got = sum(c.values())
    print(f"요청 스레드 표본 {tot}개 가운데 '{a.work}' {got}개({100 * got / max(1, tot):.1f}%)")
    print("잎 쪽 클래스:")
    for k, v in c.most_common(a.top):
        print(f"  {100 * v / max(1, tot):5.1f}%  {k}")
    print("부른 쪽(그 묶음 밖 첫 프레임):")
    for k, v in callers.most_common(a.top):
        print(f"  {100 * v / max(1, tot):5.1f}%  {k}")


def cmd_export(a):
    src, dst = Path(a.dir), Path(a.to)
    meta = json.loads((src / "meta.json").read_text(encoding="utf-8"))
    if (meta.get("cpu_profile_737") or {}).get("kind") == "solo":
        dst.mkdir(parents=True, exist_ok=True)
        for p in list(src.glob("solo-*.csv.gz")) + list(src.glob("gc.log*.gz")):
            shutil.copyfile(p, dst / p.name)
        for name in ("meta.json", "solo.json", "cpu.jsonl", "cpu.json", "vm-flags.txt", "app-env.json", "histos.jsonl", "health.jsonl"):
            p = src / name
            if p.exists():
                (dst / name).write_text(scrub(p.read_text(encoding="utf-8", errors="replace")), encoding="utf-8")
        for p in ai.gc_files(src):
            if not str(p).endswith(".gz"):
                with open(p, "rb") as f, gzip.open(dst / (p.name + ".gz"), "wb") as g:
                    shutil.copyfileobj(f, g)
        return
    aq.cmd_export(a)
    for name in ("cpu.json", "jfr.jsonl", "cpu-profile.jfc"):
        p = src / name
        if p.exists():
            (dst / name).write_text(scrub(p.read_text(encoding="utf-8", errors="replace")), encoding="utf-8")
    for name in ("threads.jsonl",):
        p = src / name
        if p.exists():
            with open(p, "rb") as f, gzip.open(dst / (name + ".gz"), "wb") as g:
                shutil.copyfileobj(f, g)
    if (src / "folded.txt.gz").exists():
        shutil.copyfile(src / "folded.txt.gz", dst / "folded.txt.gz")


def main():
    for f in (sys.stdout, sys.stderr):
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--dir", required=True)
    rp = sub.add_parser("report")
    rp.add_argument("--root", required=True)
    rp.add_argument("--out", required=True)
    rp.add_argument("--skip", default="", help="뺄 회차:구간(쉼표로). 예: 03-m-on:load1-50,02-m-off:*")
    rp.add_argument("--period", default="20 ms", help="모을 켬 회차의 JFR 간격(20 ms 또는 50 ms)")
    e = sub.add_parser("export")
    e.add_argument("--dir", required=True)
    e.add_argument("--to", required=True)
    dr = sub.add_parser("drill")
    dr.add_argument("--root", required=True)
    dr.add_argument("--work", required=True, help="WORK_RULES의 이름, 또는 프레임에 든 글자(예: ObservationFilterChainDecorator)")
    dr.add_argument("--seg", default=None, help="load1-50, load1-100, load1-150, load2-150")
    dr.add_argument("--skip", default="", help="뺄 회차:구간(쉼표로), 예: 03-m-on:load1-50")
    dr.add_argument("--top", type=int, default=15)
    dr.add_argument("--period", default="20 ms", help="셀 켬 회차의 JFR 간격(20 ms 또는 50 ms)")
    ap = sub.add_parser("apis", help="레포 raw의 접은 스택만으로 API 몫 다시 세기")
    ap.add_argument("--root", required=True)
    ap.add_argument("--seg", default=None, help="load1-50, load1-100, load1-150, load2-150")
    ap.add_argument("--skip", default="", help="뺄 회차:구간(쉼표로), 예: 03-m-on:load1-50")
    ap.add_argument("--top", type=int, default=15)
    ap.add_argument("--period", default="20 ms", help="셀 켬 회차의 JFR 간격(20 ms 또는 50 ms)")
    a = p.parse_args()
    {"run": cmd_run, "report": cmd_report, "export": cmd_export, "drill": cmd_drill, "apis": cmd_apis}[a.cmd](a)


if __name__ == "__main__":
    main()
