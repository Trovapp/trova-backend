"""요청당 앱 CPU 줄이기와 전후 비교(#739) 분석. 표준 라이브러리만.

  python analyze_request.py run --dir <회차 폴더>                  구간별 값 → r739.json
  python analyze_request.py report --root <회차들 위 폴더> --out <summary.md>   README 3절 표와 판정
  python analyze_request.py export --dir <회차 폴더> --to <레포 raw 폴더>       커밋할 것만(경로 가림) 옮김

구간·첫 시도·끝까지·Full GC 정의는 #735 analyze_queue, 스레드 나눔·GC CPU·503 아닌 시도 수는 #737 analyze_cpu의 함수를 그대로 쓴다(import, 고치지 않음).
README 3.1절의 값:
- 요청당 앱 CPU = 구간 앱 cgroup CPU 초 ÷ 구간 503 아닌 시도 수(SSE 뺌, 모든 시도).
- 요청당 앱 CPU(쉼 뺌) = (구간 앱 CPU − 쉼 코어 × 구간 초) ÷ 503 아닌 시도 수. 쉼 코어 = 부하 앞 쉼(idle)의 앱 CPU 속도.
- 1초에 끝낸 요청 = 구간에 첫 시도를 보낸 요청 가운데 끝까지 성공한 수 ÷ 구간 초.
- p95 = 끝까지(다시 시도 포함) p95. 끝내 실패 % = analyze_queue fail_pct.
"""
import argparse
import collections
import csv
import gzip
import json
import re
import shutil
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
LT = HERE.parents[1]
sys.path.insert(0, str(LT / "2027-01-01-cpu-profile" / "tools"))
import analyze_cpu as ac  # noqa: E402  #737 분석(고치지 않음). import하면 #735 analyze_queue, #733 analyze_idle이 따라온다.

aq, ai = ac.aq, ac.ai
jsonl, pct, scrub = ai.jsonl, ai.pct, ai.scrub
SEGS = [("load1", 50), ("load1", 100), ("load1", 150), ("load2", 150)]
SEG_NAME = {("load1", 50): "50명", ("load1", 100): "100명", ("load1", 150): "150명", ("load2", 150): "두 번째 150명"}
REQ_GROUP = "요청 스레드"


def idle_rate(d, meta, cpu):
    """부하 앞 쉼의 앱 CPU 속도(코어). 새 환경은 meta.idle, 지난 환경은 첫 k6 앞 100초."""
    if meta.get("idle") and meta["idle"][1]:
        i0, i1 = meta["idle"]
    else:
        k = (meta.get("k6") or [{}])[0]
        if not k:
            return None
        i1 = k["t0"] - 2
        i0 = i1 - 100
    c = ac.cgroup_between(cpu, i0 + 5, i1 - 2)
    return round(c["cpu_s"] / (c["t1"] - c["t0"]), 4) if c else None


def trips_points(path):
    if not path.exists():
        return []
    return ac.solo_points(path)


def run_trips(d, meta, cpu, idle):
    tr = meta.get("trips")
    if not tr:
        return None
    csvp = d / "solo-trips.csv.gz"
    if not csvp.exists():
        pts = trips_points(d / "points-trips.json")
        with gzip.open(csvp, "wt", encoding="utf-8", newline="") as f:
            w = csv.writer(f)
            w.writerow(["t", "st", "ms"])
            for t, st, ms in pts:
                w.writerow([round(t, 3), st, round(ms, 1)])
        if (d / "points-trips.json").exists():
            (d / "points-trips.json").unlink()
    rows = []
    with gzip.open(csvp, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            rows.append((float(r["t"]), int(r["st"]), float(r["ms"])))
    t0, t1 = tr["t0"] + 20, tr["t0"] + tr["secs"] + 2
    c = ac.cgroup_between(cpu, t0, t1)
    if not c:
        return None
    secs = c["t1"] - c["t0"]
    sel = [r for r in rows if c["t0"] <= r[0] < c["t1"]]
    n = len(sel)
    extra = c["cpu_s"] - (idle or 0) * secs
    out = {"n": n, "secs": round(secs, 1), "ok_pct": round(100 * sum(1 for r in sel if 0 < r[1] < 400) / max(1, n), 2),
           "st": dict(collections.Counter(str(r[1]) for r in sel)), "p50": pct([r[2] for r in sel], 50), "p95": pct([r[2] for r in sel], 95),
           "cores": round(c["cpu_s"] / secs, 3), "cpu_ms_net": round(1000 * extra / max(1, n), 3), "cpu_ms_gross": round(1000 * c["cpu_s"] / max(1, n), 3),
           "users": tr.get("users")}
    # SQL: pg_stat_statements(트립 단독 직전에 비움). 줄: calls, rows, ms, hit, read, 본문
    all_n = len(rows)
    stmts = []
    p = d / "pgss-trips.txt"
    if p.exists():
        for line in p.read_text(encoding="utf-8").splitlines():
            parts = line.split("|", 5)
            if len(parts) == 6 and parts[0].isdigit():
                stmts.append({"calls": int(parts[0]), "rows": int(parts[1]), "ms": float(parts[2]), "hit": int(parts[3]), "read": int(parts[4]),
                              "q": parts[5]})
    lst = [s for s in stmts if "from trips t1_0" in s["q"] and "trip_members" in s["q"] and "exists" in s["q"] and s["q"].lstrip().startswith("select")]
    reg = [s for s in stmts if "from trip_places" in s["q"] and "in (" in s["q"].replace("in(", "in (")]
    usr = [s for s in stmts if "from users u1_0 where u1_0.id" in s["q"]]
    out.update({"k6_all": all_n, "sql_list_calls": sum(s["calls"] for s in lst), "sql_list_rows": sum(s["rows"] for s in lst),
                "sql_list_ms": round(sum(s["ms"] for s in lst), 1), "sql_list_hit": sum(s["hit"] for s in lst),
                "sql_regions_calls": sum(s["calls"] for s in reg), "sql_regions_rows": sum(s["rows"] for s in reg),
                "sql_user_calls": sum(s["calls"] for s in usr), "sql_all_calls": sum(s["calls"] for s in stmts)})
    if all_n:
        out["sql_per_req"] = round((out["sql_list_calls"] + out["sql_regions_calls"] + out["sql_user_calls"]) / all_n, 3)
        out["sql_all_per_req"] = round(out["sql_all_calls"] / all_n, 3)
        out["list_rows_per_call"] = round(out["sql_list_rows"] / max(1, out["sql_list_calls"]), 2)
        out["list_hit_per_call"] = round(out["sql_list_hit"] / max(1, out["sql_list_calls"]), 2)
        out["list_calls_per_req"] = round(out["sql_list_calls"] / all_n, 3)
    ex = d / "explain-trips.txt"
    if ex.exists():
        txt = ex.read_text(encoding="utf-8")
        out["explain_rows"] = [int(x) for x in re.findall(r"actual rows=(\d+)", txt)][:12]
        m = re.search(r"Buffers: shared hit=(\d+)", txt)
        out["explain_top_hit"] = int(m.group(1)) if m else None
    return out


def otlp_summary(d):
    p = d / "otlp" / "pushes.jsonl"
    if not p.exists():
        p = d / "otlp-pushes.jsonl.gz"
    if not p.exists():
        return None
    op = gzip.open if p.suffix == ".gz" else open
    rows = []
    with op(p, "rt", encoding="utf-8") as f:
        for line in f:
            if line.strip():
                rows.append(json.loads(line))
    names = None
    sets = []
    for r in rows:
        if r.get("names"):
            names = r["names"]
            sets.append(names)
    gaps = [round(b["t"] - a["t"], 1) for a, b in zip(rows, rows[1:])]
    return {"pushes": len(rows), "gap_p50": statistics.median(gaps) if gaps else None, "gap_min": min(gaps) if gaps else None,
            "gap_max": max(gaps) if gaps else None, "bytes_p50": statistics.median([r["bytes"] for r in rows]) if rows else None,
            "metrics_p50": statistics.median([r.get("metrics", 0) for r in rows]) if rows else None,
            "names": sorted({tuple(x) for s in sets for x in s}), "parse_errors": sum(1 for r in rows if r.get("parse_error"))}


def cmd_run(a):
    d = Path(a.dir)
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    res = aq.cmd_run(argparse.Namespace(dir=str(d)))  # 첫 시도·끝까지·Full GC·앱 CPU, result.json
    wins = ac.windows(d, meta)
    cpu = jsonl(d / "cpu.jsonl")
    head, trows = ac.load_threads(d)
    gcs = ac.gc_cpu(d)
    pauses = ai.parse_gc(ai.gc_files(d))
    idle = idle_rate(d, meta, cpu)
    segs = []
    for key in SEGS:
        if key not in wins:
            continue
        t0, t1 = wins[key]
        base = next((x for x in res["segments"] if x["seg"] == key[0] and x["users"] == key[1] and not x.get("crashed_before")), None)
        if base is None:
            continue
        s = {"seg": key[0], "users": key[1], "t0": t0, "t1": t1}
        s.update({k: base.get(k) for k in ("n", "app_cpu", "cpu_ms_per_req", "full", "young", "gc_pause_pct", "p95", "r503_pct",
                                          "fin_n", "fin_p50", "fin_p95", "fail_pct", "fail_n", "full_after_mib_p50")})
        allc, first, served = ac.req_counts(d, key[0], t0, t1)
        s["served"] = sum(served.values())
        s["served_by_api"] = dict(served.most_common())
        c = ac.cgroup_between(cpu, t0, t1)
        if c and s["served"]:
            secs = c["t1"] - c["t0"]
            # 요청 수는 정확한 구간으로 세고 CPU는 2초 점 사이로 센다. 구간 길이로 맞춘다(#737 6.3절과 같은 방법).
            scale = (t1 - t0) / secs
            s["cpu_s"] = round(c["cpu_s"] * scale, 2)
            s["cores"] = round(c["cpu_s"] / secs, 4)
            s["cpu_ms_served"] = round(1000 * c["cpu_s"] * scale / s["served"], 3)
            if idle is not None:
                s["cpu_ms_served_net"] = round(1000 * (c["cpu_s"] - idle * secs) * scale / s["served"], 3)
        secs_w = t1 - t0
        if s.get("fin_n"):
            s["done_per_s"] = round((s["fin_n"] - (s.get("fail_n") or 0)) / secs_w, 2)
        g = [x for x in gcs if t0 <= x[0] < t1]
        s["gc_cpu_s"] = round(sum(x[1] for x in g), 2)
        if s["served"]:
            s["gc_ms_served"] = round(1000 * s["gc_cpu_s"] / s["served"], 3)
        fulls = [x for x in pauses if t0 <= x["t"] < t1 and x["kind"] == "Full" and "Heap" not in x["cause"]]
        fcpu = [min(gcs, key=lambda y: abs(y[0] - x["t"]))[1] for x in fulls] if gcs else []
        s["full_gc_cpu_ms"] = round(1000 * statistics.median(fcpu)) if fcpu else None
        ts = ac.thread_split(head, trows, t0, t1) if head else None
        if ts and s["served"]:
            tsecs = ts["t1"] - ts["t0"]
            sc = (t1 - t0) / tsecs
            s["req_thread_ms_served"] = round(1000 * ts["groups"].get(REQ_GROUP, 0) * sc / s["served"], 3)
            s["thread_groups_s"] = ts["groups"]
            s["jvm_s"] = ts["proc_s"]
        segs.append(s)
    out = {"kind": meta.get("kind_739") or meta.get("kind"), "variant": meta.get("variant"), "jar": meta.get("jar"),
           "jar_sha256_16": meta.get("jar_sha256_16"), "jar_sha_ok": meta.get("jar_sha_ok"), "smoke": meta.get("smoke"),
           "idle_cores": idle, "segments": segs, "verify_ok": (meta.get("verify") or {}).get("ok"), "app_env_bad": meta.get("app_env_bad"),
           "prom_scrapes_app": meta.get("prom_scrapes_app"), "prom_app_interval": meta.get("prom_app_interval"),
           "egress_attempts": meta.get("egress_attempts"), "crashed": meta.get("crashed"), "trips": run_trips(d, meta, cpu, idle),
           "otlp": otlp_summary(d), "db_shape": meta.get("db_shape"), "small_shape": meta.get("small_shape")}
    (d / "r739.json").write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
    for s in segs:
        print(f"  {SEG_NAME[(s['seg'], s['users'])]}: 코어 {s.get('cores')} 요청당 {s.get('cpu_ms_served')}ms(쉼 뺌 {s.get('cpu_ms_served_net')})"
              f" 요청 스레드 {s.get('req_thread_ms_served')} GC {s.get('gc_ms_served')} | Full {s.get('full')} Young {s.get('young')}"
              f" | p95 {s.get('fin_p95')} 실패 {s.get('fail_pct')}% 끝냄/초 {s.get('done_per_s')}")
    if out["trips"]:
        t = out["trips"]
        print(f"  여행 목록 단독: {t['n']}건 성공 {t['ok_pct']}% 요청당 {t['cpu_ms_net']}ms(쉼 뺌) SQL/요청 {t.get('sql_per_req')} 목록 줄/호출 {t.get('list_rows_per_call')}")
    return out


# ---------- report ----------
def med(v):
    v = [x for x in v if x is not None]
    return round(statistics.median(v), 3) if v else None


def cell(vals):
    vals = [x for x in vals if x is not None]
    if not vals:
        return ""
    if len(vals) == 1:
        return f"{vals[0]:g}"
    return f"{med(vals):g} ({min(vals):g}~{max(vals):g})"


def judge(base, other, lower_better=True):
    """README 3.2절: 비교 변형의 중앙값이 base 회차 폭 밖이면 나아짐·나빠짐, 안이면 폭 안."""
    base = [x for x in base if x is not None]
    other = [x for x in other if x is not None]
    if not base or not other:
        return "값 없음"
    m = statistics.median(other)
    lo, hi = min(base), max(base)
    if m < lo:
        return "나아짐" if lower_better else "나빠짐"
    if m > hi:
        return "나빠짐" if lower_better else "나아짐"
    return "폭 안"


# (키, 이름, 낮을수록 좋음)
M2 = [("cpu_ms_served", "요청당 앱 CPU ms", True), ("cpu_ms_served_net", "요청당 앱 CPU ms(쉼 뺌)", True),
      ("req_thread_ms_served", "요청 스레드 ms/요청", True), ("gc_ms_served", "GC CPU ms/요청", True),
      ("full", "Full GC 수", True), ("young", "Young GC 수", True), ("full_after_mib_p50", "Full GC 뒤 힙 MiB", True),
      ("fin_p95", "p95 ms(끝까지)", True), ("fail_pct", "끝내 실패 %", True), ("done_per_s", "1초에 끝낸 요청", False),
      ("cores", "앱 CPU 코어", True), ("r503_pct", "첫 시도 503 %", True)]
JUDGED = {"cpu_ms_served", "cpu_ms_served_net", "full", "fin_p95", "fail_pct", "done_per_s"}
TRIPS = [("cpu_ms_net", "요청당 앱 CPU ms(쉼 뺌)", True), ("cpu_ms_gross", "요청당 앱 CPU ms", True), ("p95", "p95 ms", True),
         ("sql_per_req", "SQL 왕복/요청(목록·지역·사용자)", True), ("list_calls_per_req", "목록 쿼리/요청", True),
         ("list_rows_per_call", "목록 쿼리 줄/호출", True), ("list_hit_per_call", "목록 쿼리 공유 버퍼 읽음/호출", True),
         ("ok_pct", "성공 %", False)]


def load_rounds(root, skip=()):
    out = []
    for d in sorted(Path(root).iterdir()):
        p = d / "r739.json"
        if p.exists() and d.name not in skip:
            r = json.loads(p.read_text(encoding="utf-8"))
            if not r.get("smoke"):
                out.append((d.name, r))
    return out


def seg_of(r, key):
    return next((s for s in r["segments"] if (s["seg"], s["users"]) == key), None)


def cmd_report(a):
    skip = set(x for x in (a.skip or "").split(",") if x)
    rounds = load_rounds(a.root, skip)
    lines = ["# 요청당 앱 CPU 줄이기(#739) 결과 표", "", f"회차: {', '.join(n for n, _ in rounds)}", "",
             "값은 중앙값(최솟값~최댓값). 판정은 README 3.2절: 비교 변형의 중앙값이 base 회차 폭 밖이면 나아짐·나빠짐, 안이면 폭 안.", ""]
    lines += ["## 회차 유효", "", "| 회차 | 종류 | 변형 | JAR | 옵션 | 앱 밖 기록·긁기 없음 | OTLP 전송 | 바깥 호출 | 꺼짐 |", "|---|---|---|---|---|---|---|---|---|"]
    for n, r in rounds:
        o = r.get("otlp") or {}
        lines.append(f"| {n} | {r['kind']} | {r['variant']} | {r.get('jar_sha256_16')} {'맞음' if r.get('jar_sha_ok') else '다름'} | "
                     f"{'통과' if r.get('verify_ok') else '실패'} | {'예' if r.get('prom_scrapes_app') is False else ('지난 환경(15초 긁기)' if r['kind'] == 'old' else '아니오')} | "
                     f"{o.get('pushes', '')}번, 간격 {o.get('gap_p50', '')}초 | {r.get('egress_attempts')} | {'예' if r.get('crashed') else ''} |")
    # P 묶음
    p = [(n, r) for n, r in rounds if r["kind"] == "p"]
    if p:
        variants = ["base", "c1", "c1p", "c2", "c3"]
        lines += ["", "## P 묶음: 후보 하나씩(50명 섞은 흐름)", "", "| 값 | " + " | ".join(variants) + " |", "|---|" + "---|" * len(variants)]
        key = ("load1", 50)
        for m, name, _lb in M2:
            row = [cell([(seg_of(r, key) or {}).get(m) for _n, r in p if r["variant"] == v]) for v in variants]
            lines.append(f"| {name} | " + " | ".join(row) + " |")
        lines += ["", "| 판정(base와) | " + " | ".join(variants[1:]) + " |", "|---|" + "---|" * (len(variants) - 1)]
        for m, name, lb in M2:
            if m not in JUDGED:
                continue
            base = [(seg_of(r, key) or {}).get(m) for _n, r in p if r["variant"] == "base"]
            row = [judge(base, [(seg_of(r, key) or {}).get(m) for _n, r in p if r["variant"] == v], lb) for v in variants[1:]]
            lines.append(f"| {name} | " + " | ".join(row) + " |")
        lines += ["", "## M3: 여행 목록 단독(10건/초, 180초 중 뒤 160초)", "", "| 값 | " + " | ".join(variants) + " |", "|---|" + "---|" * len(variants)]
        for m, name, _lb in TRIPS:
            row = [cell([(r.get("trips") or {}).get(m) for _n, r in p if r["variant"] == v]) for v in variants]
            lines.append(f"| {name} | " + " | ".join(row) + " |")
        lines += ["", "| 판정(base와) | " + " | ".join(variants[1:]) + " |", "|---|" + "---|" * (len(variants) - 1)]
        for m, name, lb in TRIPS:
            base = [(r.get("trips") or {}).get(m) for _n, r in p if r["variant"] == "base"]
            row = [judge(base, [(r.get("trips") or {}).get(m) for _n, r in p if r["variant"] == v], lb) for v in variants[1:]]
            lines.append(f"| {name} | " + " | ".join(row) + " |")
    # 덧붙인 측정: 작은 여행 사용자
    t = [(n, r) for n, r in rounds if r["kind"] == "t"]
    if t:
        tv = ["base", "c2"]
        lines += ["", "## 덧붙인 측정: 멤버 1~6명 여행만 가진 사용자의 여행 목록 단독(README 9절)", "",
                  "원래 판정(P·M 묶음)과 따로 적는다. 판정 방법은 3.2절과 같다.", "",
                  "| 값 | base | c2 | 판정(base와) |", "|---|---|---|---|"]
        for m, name, lb in TRIPS:
            b = [(r.get("trips") or {}).get(m) for _n, r in t if r["variant"] == "base"]
            c = [(r.get("trips") or {}).get(m) for _n, r in t if r["variant"] == "c2"]
            lines.append(f"| {name} | {cell(b)} | {cell(c)} | {judge(b, c, lb)} |")
        sh = t[0][1].get("small_shape") or {}
        lines += ["", f"작은 여행 모양(첫 회차): 여행마다 멤버 수|여행 수 `{sh.get('members_per_trip', '').replace(chr(10), ', ')}`, "
                      f"사용자마다 든 여행 수|사용자 수 `{sh.get('trips_per_user', '').replace(chr(10), ', ')}`, 몰림 여행에 든 작은 사용자 {sh.get('in_crowd')}명."]
    # M 묶음
    m_rounds = [(n, r) for n, r in rounds if r["kind"] == "m"]
    old = [(n, r) for n, r in rounds if r["kind"] == "old"]
    if m_rounds:
        lines += ["", "## M 묶음: base와 넣은 후보 모음(set)을 번갈아", ""]
        for key in SEGS:
            lines += [f"### {SEG_NAME[key]}", "", "| 값 | base | set | 판정 |", "|---|---|---|---|"]
            for m, name, lb in M2:
                b = [(seg_of(r, key) or {}).get(m) for _n, r in m_rounds if r["variant"] == "base"]
                s = [(seg_of(r, key) or {}).get(m) for _n, r in m_rounds if r["variant"] == "set"]
                lines.append(f"| {name} | {cell(b)} | {cell(s)} | {judge(b, s, lb) if m in JUDGED else ''} |")
            lines.append("")
    if old and m_rounds:
        lines += ["## 지난 환경(old)과 새 환경(m, base JAR) 차이", "", "같은 base JAR. 지난 환경은 15초 긁기와 앱 컨테이너 안 2초 docker exec 기록 두 개가 있다.", ""]
        for key in SEGS:
            lines += [f"### {SEG_NAME[key]}", "", "| 값 | 지난 환경 | 새 환경 | 새 ÷ 지난 |", "|---|---|---|---|"]
            for m, name, _lb in M2:
                o = [(seg_of(r, key) or {}).get(m) for _n, r in old]
                nn = [(seg_of(r, key) or {}).get(m) for _n, r in m_rounds if r["variant"] == "base"]
                ratio = round(med(nn) / med(o), 3) if med(o) and med(nn) is not None else ""
                lines.append(f"| {name} | {cell(o)} | {cell(nn)} | {ratio} |")
            lines.append("")
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"썼음: {a.out}")


# ---------- 지표 이름(S2) ----------
REMOVED_PREFIX = ("spring.security.", "spring.data.repository.")
PROM_SUFFIX = {"s": "_seconds", "seconds": "_seconds", "By": "_bytes", "bytes": "_bytes", "ms": "_milliseconds", "milliseconds": "_milliseconds"}


def prom_names(name, unit, kind, monotonic):
    """OTLP 지표 하나가 Prometheus 쪽에서 가질 수 있는 이름들. Grafana Cloud OTLP 변환(단위 접미사를 끝에)과
    Micrometer Prometheus 긁기(단위 접미사 뒤에 _max) 두 표기를 모두 낸다. 대시보드 이름이 둘 중 하나와 같으면 있다고 본다."""
    root = re.sub(r"[^a-zA-Z0-9_]", "_", name)
    suf = PROM_SUFFIX.get(unit or "", "")
    roots = {root}
    if suf:
        roots.add(root + suf if not root.endswith(suf) else root)
        if root.endswith("_max"):
            roots.add(root[:-4] + suf + "_max")
    out = set()
    for r in roots:
        out.add(r)
        if kind == "sum" and monotonic:
            out.add(r + "_total")
        if kind in ("histogram", "exp_histogram", "summary"):
            out.update({r + "_bucket", r + "_count", r + "_sum"})
    return out


def dashboard_names(repo):
    """레포의 Grafana 대시보드·알림 식(expr)에 나오는 지표 이름."""
    names = collections.defaultdict(set)
    files = list((repo / "monitoring").rglob("*.json")) + list((repo / "monitoring").rglob("*.yml")) + list((repo / "monitoring").rglob("*.yaml"))
    for f in files:
        text = f.read_text(encoding="utf-8", errors="replace")
        for expr in re.findall(r'"expr"\s*:\s*"((?:[^"\\]|\\.)*)"', text) + re.findall(r"(?m)^\s*expr:\s*[|>]?-?\s*(.*(?:\n\s{6,}.*)*)", text):
            for tok in re.findall(r"\b([a-zA-Z_:][a-zA-Z0-9_:]*)\s*(?:\{|\[|\)|$|\s)", expr):
                if "_" in tok and not tok.startswith(("by", "without")):
                    names[tok].add(str(f.relative_to(repo)).replace("\\", "/"))
    return names


def cmd_names(a):
    rounds = load_rounds(a.root)
    by_var = collections.defaultdict(set)
    for _n, r in rounds:
        if a.kind and r["kind"] != a.kind:
            continue
        for name, unit, kind, mono in (r.get("otlp") or {}).get("names", []):
            by_var[r["variant"]].add((name, unit, kind, mono))
    base, after = by_var.get("base", set()), by_var.get(a.variant, set())
    gone = sorted(base - after)
    added = sorted(after - base)
    pb = set().union(*[prom_names(*x) for x in base]) if base else set()
    pa = set().union(*[prom_names(*x) for x in after]) if after else set()
    used = dashboard_names(LT.parents[1])
    lines = [f"# 지표 이름 비교(S2): base와 {a.variant}", "", f"OTLP로 받은 지표 이름 base {len(base)}개, {a.variant} {len(after)}개.", "",
             "까닭: **후보가 뺌**은 이름이 `spring.security.`·`spring.data.repository.`로 시작하는 것. 그 밖은 처음 쓰일 때 만들어지는 지표라 회차에 따라 있고 없다(같은 JAR 회차끼리도 다름).", "",
             "## 빠진 지표(OTLP 이름 → Prometheus 이름)", "", "| OTLP 이름 | 단위 | 종류 | Prometheus 이름 | 대시보드·알림에서 씀 | 까닭 |", "|---|---|---|---|---|---|"]
    for name, unit, kind, mono in gone:
        pn = sorted(prom_names(name, unit, kind, mono))
        use = sorted({f for x in pn for f in used.get(x, ())})
        why = "후보가 뺌" if name.startswith(REMOVED_PREFIX) else "회차 차이"
        lines.append(f"| `{name}` | {unit} | {kind}{' 누적' if mono else ''} | {', '.join('`' + x + '`' for x in pn)} | {', '.join(use) or '아니오'} | {why} |")
    lines += ["", f"새로 생긴 지표: {', '.join('`' + x[0] + '`' for x in added) or '없음'}", "",
              "## 대시보드·알림이 쓰는 이름", "", "| 이름 | base에 있음 | " + a.variant + "에 있음 | 쓰는 파일 |", "|---|---|---|---|"]
    for tok in sorted(used):
        inb, ina = tok in pb, tok in pa
        if not inb and not ina:
            continue
        lines.append(f"| `{tok}` | {'예' if inb else '아니오'} | {'예' if ina else '**아니오**'} | {', '.join(sorted(used[tok]))} |")
    removed = set().union(*[prom_names(*x) for x in gone if x[0].startswith(REMOVED_PREFIX)]) if gone else set()
    missing = sorted(t for t in used if t in removed)
    missing_other = sorted(t for t in used if t in pb and t not in pa and t not in removed)
    not_in_test = sorted(t for t in used if t not in pb and t not in pa)
    lines += ["", f"**대시보드·알림이 쓰는데 후보가 뺀 이름: {', '.join(missing) or '없음'}**", "",
              f"대시보드·알림이 쓰는데 이번 {a.variant} 회차들에 없던 이름(회차 차이): {', '.join(missing_other) or '없음'}", "",
              "시험 앱이 원래 내지 않는 이름(DB·외부 헬스 체크·계산 식 이름 등)은 표에서 뺐다: " + ", ".join("`" + x + "`" for x in not_in_test[:80]), ""]
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"썼음: {a.out} 빠진 {len(gone)}개, 대시보드에서 빠진 {missing}")


def cmd_export(a):
    src, dst = Path(a.dir), Path(a.to)
    dst.mkdir(parents=True, exist_ok=True)
    meta = json.loads((src / "meta.json").read_text(encoding="utf-8"))
    aq.cmd_export(a)  # meta, result, cpu, rss, health, app-env, vm-flags, requests·fin, gc.log
    if meta.get("kind_739") != "old":
        for name in ("threads.jsonl",):
            p = src / name
            if p.exists():
                with open(p, "rb") as f, gzip.open(dst / (name + ".gz"), "wb") as g:
                    g.write(f.read())
        for p in [src / "otlp" / "pushes.jsonl"]:
            if p.exists():
                with open(p, "rb") as f, gzip.open(dst / "otlp-pushes.jsonl.gz", "wb") as g:
                    g.write(f.read())
    for name in ("r739.json", "db-shape.json", "pgss-trips.txt", "explain-trips.txt", "watch/watch.log"):
        p = src / name
        if p.exists():
            (dst / Path(name).name).write_text(scrub(p.read_text(encoding="utf-8", errors="replace")), encoding="utf-8")
    p = src / "solo-trips.csv.gz"
    if p.exists():
        shutil.copyfile(p, dst / p.name)
    print(f"옮김: {dst}")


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
    rp.add_argument("--skip", default="")
    nm = sub.add_parser("names")
    nm.add_argument("--root", required=True)
    nm.add_argument("--variant", default="set")
    nm.add_argument("--kind", default="m", help="이 종류 회차끼리만 비교(빈 값이면 모두)")
    nm.add_argument("--out", required=True)
    e = sub.add_parser("export")
    e.add_argument("--dir", required=True)
    e.add_argument("--to", required=True)
    a = p.parse_args()
    {"run": cmd_run, "report": cmd_report, "names": cmd_names, "export": cmd_export}[a.cmd](a)


if __name__ == "__main__":
    main()
