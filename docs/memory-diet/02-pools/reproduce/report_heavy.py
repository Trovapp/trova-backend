"""2단계(T57, #594) 저장된 원본만 읽어 (JAR, 설정)별 전후 요약 표·차트를 만든다(네트워크 없음, 표준 라이브러리만).
3단계 report_heavy.py를 복사했다. 바꾼 점: before = 3단계 브랜치, after = 이 브랜치(DB 연결 대기 3초 + 503, Tomcat 스레드 40).
'무엇을 기다렸나' 표를 더했다 — 단계 시간 안의 앱 로그 Hikari 줄(연결 대기 시간 초과 줄 수, waiting 최대),
단계 80초 스냅숏의 요청 처리 스레드 상태(스레드 덤프 요약), NMT 스레드 영역, 503 나눔(DB 혼잡·5초 안), 25초 넘어 끝난 5xx.
차트 이름은 pools-*. 실행: python3 docs/memory-diet/02-pools/reproduce/report_heavy.py

아래는 3단계 설명 그대로다.

3단계(T56, #593) 저장된 원본만 읽어 (JAR, 설정)별 전후 요약 표·차트를 만든다(네트워크 없음, 표준 라이브러리만).
1단계 report_jvmflags.py를 복사했다. 바꾼 점: 묶음이 before/after × c1/c5 네 가지, GC 로그에서 Humongous 원인 멈춤·Full GC·
Humongous 영역 수를 단계별로 세고, 503(빠른 거절)·제한 지표·요청 종류별 p95 표를 더했다.

입력: raw/replica/run-<jar>-<설정>-<회차>/(meta.json, stages.json, snapshots.jsonl, docker-stats.jsonl, gc.log*.gz)
출력: raw/replica/summary.json·summary.csv·summary.md, img/*.svg, img/charts.txt(run_all.sh가 Chrome으로 PNG를 만든다)
실행: python3 docs/memory-diet/03-heavy-limits/reproduce/report_heavy.py

판정은 하지 않는다(숫자만). 흔들림 범위는 같은 묶음 2회의 차이로 보여 준다. SVG 그리기는 0단계 report_memdiet.py와 같은 방식이다.
"""
import csv
import gzip
import html
import json
import math
import re
import traceback
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RAW = ROOT / "raw" / "replica"
IMG = ROOT / "img"
IMG.mkdir(exist_ok=True)
FONT = "Apple SD Gothic Neo, AppleGothic, Noto Sans KR, sans-serif"
# 묶음 셋(c5): 전 = 3단계 브랜치, 후A = 대기 3초 + 503만(스레드 200, configs/c5-c1only-t200.env), 후B = 여기에 스레드 40.
ORDER = ["before-c5-c1only", "after-c5-c1only-t200", "after-c5-c1only", "before-c1-base", "after-c1-base"]
NAMES = {"before-c5-c1only": "전(3단계) · 대기 30초·스레드 200", "after-c5-c1only-t200": "후A · 대기 3초+503·스레드 200",
         "after-c5-c1only": "후B · 대기 3초+503·스레드 40",
         "before-c1-base": "전(3단계) · c1(G1)", "after-c1-base": "후B · c1(G1)"}
COLORS = {"before-c5-c1only": "#BAB0AC", "after-c5-c1only-t200": "#4C78A8", "after-c5-c1only": "#F58518",
          "before-c1-base": "#9ECAE9", "after-c1-base": "#FFBF79"}
LOG_TIME = re.compile(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d+[+-]\d\d:\d\d)")
# 대기 초과 줄은 "(total=10, active=9, idle=1, waiting=82)", Hikari 7 풀 상태 줄은 "(total=1/10, idle=1/10, active=0, waiting=0)"라 waiting만 잡는다.
LOG_WAITING = re.compile(r"waiting=(\d+)")
THREAD_KINDS = ["idle", "db_wait", "db_query", "heavy_wait", "list_wait", "sleep", "external_io", "running", "other"]
THREAD_NAMES = {"idle": "쉼", "db_wait": "DB 연결 기다림", "db_query": "DB 쿼리", "heavy_wait": "무거운 경로 자리", "list_wait": "목록 공유 기다림",
                "sleep": "잠자기(재시도)", "external_io": "외부 호출", "running": "실행 중", "other": "그 밖"}
GROUPS = [("힙", ["Java Heap"]), ("클래스·메타", ["Class", "Metaspace", "Shared class space"]), ("코드 캐시", ["Code"]),
          ("스레드", ["Thread"]), ("GC", ["GC", "GCCardSet"]), ("JIT", ["Compiler", "Arena Chunk"])]
GC_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\s*\]\[gc\s*\] GC\(\d+\) Pause (.*?) (\d+(?:\.\d+)?)ms\s*$")
# G1만 남기는 줄: "[시각][uptime][info ][gc,heap ] GC(12) Humongous regions: 6->0"
HUMONGOUS_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\s*\]\[gc,heap\s*\] GC\(\d+\) Humongous regions: (\d+)->(\d+)")
STEPS = ["home", "trip", "place_detail", "photo", "memo", "order", "gap", "alternatives", "share", "pending"]
CHARTS = []


def n_total(d):
    """요청 수 = 결과 종류별 개수의 합. k6 Trend에는 count가 없어서(summaryTrendStats에 없음) 첫 실행의 'requests'는 0으로 남았다."""
    return sum((d or {}).get(c) or 0 for c in ("ok", "c4xx", "c429", "c503", "c5xx", "timeout"))


def kb_mib(v):
    try:
        return int(str(v).split()[0]) / 1024
    except (ValueError, IndexError):
        return None


def grouped(nmt):
    out = {n: sum(nmt.get(k, {}).get("committed_kb", 0) for k in keys) / 1024 for n, keys in GROUPS}
    total = nmt.get("Total", {}).get("committed_kb", 0) / 1024
    out["기타"] = max(0.0, total - sum(out.values()))
    out["_total"] = total
    return out


def stamp(s):
    try:
        return datetime.strptime(s, "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()
    except ValueError:
        return None


def gc_pauses(d):
    """gc.log(회전 포함, gzip)에서 멈춤(STW) 줄 (epoch초, 종류, ms)과 G1 Humongous 영역 줄 (epoch초, GC 전, GC 뒤)."""
    out, hum = [], []
    for p in sorted(d.glob("gc.log*")):
        opener = gzip.open if p.suffix == ".gz" else open
        try:
            with opener(p, "rt", errors="replace") as f:
                for line in f:
                    line = line.strip()
                    m = GC_LINE.match(line)
                    if m:
                        t = stamp(m.group(1))
                        if t is not None:
                            out.append((t, m.group(2), float(m.group(3))))
                        continue
                    m = HUMONGOUS_LINE.match(line)
                    if m:
                        t = stamp(m.group(1))
                        if t is not None:
                            hum.append((t, int(m.group(2)), int(m.group(3))))
        except OSError:
            continue
    return {"pauses": sorted(out), "humongous": sorted(hum)}


def gc_window(gc, t0, t1):
    win = [(k, x) for t, k, x in gc["pauses"] if t0 <= t <= t1]
    ms = [x for _, x in win]
    hum = [before for t, before, _ in gc["humongous"] if t0 <= t <= t1]
    return {"count": len(ms), "max_ms": max(ms) if ms else 0.0, "sum_ms": sum(ms),
            "full_count": sum(1 for k, _ in win if k.startswith("Full")),
            "full_max_ms": max((x for k, x in win if k.startswith("Full")), default=0.0),
            "humongous_cause_count": sum(1 for k, _ in win if "Humongous" in k),
            "humongous_regions_max": max(hum) if hum else 0}


def hikari_events(d):
    """앱 로그에서 시각이 붙은 Hikari 줄: (epoch초, 'timeout'|'stats', waiting). 스택 트레이스 줄(시각 없음)은 세지 않는다."""
    p = d / "app-log-masked.txt.gz"
    out = []
    if not p.exists():
        return out
    with gzip.open(p, "rt", errors="replace") as f:
        for line in f:
            if "HikariPool" not in line:
                continue
            mt, mw = LOG_TIME.search(line), LOG_WAITING.search(line)
            if not mt:
                continue
            t = stamp(mt.group(1))
            if t is None:
                continue
            kind = "timeout" if "Connection is not available" in line else ("stats" if "stats" in line else None)
            if kind:
                out.append((t, kind, int(mw.group(1)) if mw else None))
    return out


def hikari_window(ev, t0, t1):
    win = [(k, w) for t, k, w in ev if t0 <= t <= t1]
    waits = [w for _, w in win if w is not None]
    return {"timeout_lines": sum(1 for k, _ in win if k == "timeout"), "waiting_max": max(waits) if waits else None,
            "stats_lines": sum(1 for k, _ in win if k == "stats")}


def load_runs():
    runs = []
    for d in sorted(RAW.glob("run-*")):
        if not (d / "meta.json").exists():
            continue
        meta = json.loads((d / "meta.json").read_text())
        stages = json.loads((d / "stages.json").read_text()) if (d / "stages.json").exists() else []
        snaps = {}
        if (d / "snapshots.jsonl").exists():
            for line in (d / "snapshots.jsonl").read_text().splitlines():
                if line.strip():
                    s = json.loads(line)
                    snaps[s["name"]] = s
        stats = []
        if (d / "docker-stats.jsonl").exists():
            stats = [json.loads(l) for l in (d / "docker-stats.jsonl").read_text().splitlines() if l.strip()]
        runs.append({"dir": d.name, "config": meta.get("config"), "rep": meta.get("rep"), "meta": meta, "stages": stages,
                     "snaps": snaps, "stats": stats, "gc": gc_pauses(d), "hikari": hikari_events(d)})
    runs.sort(key=lambda r: (ORDER.index(r["config"]) if r["config"] in ORDER else 99, r["rep"] or 0))
    return runs


def snap_row(s):
    if not s:
        return None
    g = grouped(s.get("nmt", {}))
    rss = kb_mib(s.get("status", {}).get("VmRSS"))
    return {"rss_mib": rss, "nmt_mib": g["_total"], "outside_nmt_mib": (rss - g["_total"]) if rss and g["_total"] else None,
            **{k: v for k, v in g.items() if k != "_total"}, "cgroup_mib": s.get("cgroup", {}).get("current", 0) / 1048576,
            "anon_huge_kb": s.get("mem_detail", {}).get("AnonHugePages"), "thp_enabled": s.get("status", {}).get("THP_enabled"),
            "threads": s.get("status", {}).get("Threads"), "metaspace_used_mib": (s.get("metaspace_kb") or {}).get("used", 0) / 1024}


def summarize(runs):
    out = []
    for r in runs:
        warm = snap_row(r["snaps"].get("01-warm-idle"))
        start = snap_row(r["snaps"].get("00-startup"))
        rows = []
        busy_prev = 0.0
        for s in r["stages"]:
            gw = gc_window(r["gc"], s["t0"], s["t1"])
            hw = hikari_window(r["hikari"], s["t0"], s["t1"])
            p = s.get("prom", {})
            busy_now = max((x.get("value", 0) for x in p["db_busy_total_last"]), default=None) \
                if isinstance(p.get("db_busy_total_last"), list) else None
            busy_delta = None if busy_now is None else busy_now - busy_prev
            busy_prev = busy_now if busy_now is not None else busy_prev
            rows.append({"hikari_timeout_lines": hw["timeout_lines"], "hikari_waiting_max": hw["waiting_max"],
                         "hikari_stats_lines": hw["stats_lines"], "db_busy_server": busy_delta,
                         "c503_db": s.get("c503_db"), "c503_fast": s.get("c503_fast"), "c5xx_slow": s.get("c5xx_slow"),
                         "exec_threads": s.get("exec_threads"), "nmt_thread_mib": s.get("nmt_thread_mib"),
                         "users": s["users"], "requests": s.get("requests") or n_total(s), "sessions": s.get("sessions"),
                         "p50_ms": s.get("p50_ms"), "p95_ms": s.get("p95_ms"), "p99_ms": s.get("p99_ms"),
                         "c5xx": s.get("c5xx"), "timeout": s.get("timeout"), "c429": s.get("c429"), "c503": s.get("c503"),
                         "c4xx": s.get("c4xx"), "sse_held": s.get("sse_held"), "sse_bad": s.get("sse_bad"),
                         "rss_mib": kb_mib(s.get("rss")), "nmt_mib": s.get("nmt_total_mib"), "container_max_mib": s.get("container_mem_max_mib"),
                         "cpu_pct_avg": s.get("cpu_pct_avg"), "threads": s.get("threads"), "app_running": s.get("app_running"),
                         "gc_count": gw["count"], "gc_max_ms": gw["max_ms"], "gc_sum_ms": gw["sum_ms"],
                         "full_gc_count": gw["full_count"], "full_gc_max_ms": gw["full_max_ms"],
                         "humongous_gc_count": gw["humongous_cause_count"], "humongous_regions_max": gw["humongous_regions_max"],
                         "server_5xx": (p.get("server_5xx") or [{}])[0].get("value") if isinstance(p.get("server_5xx"), list) else None,
                         "heavy_rejected": sum(x.get("value", 0) for x in p["heavy_rejected"]) if isinstance(p.get("heavy_rejected"), list) else None,
                         "heavy_active_max": max((x.get("value", 0) for x in p["heavy_active_max"]), default=None)
                         if isinstance(p.get("heavy_active_max"), list) else None,
                         "by_step": {k: {"p95_ms": v.get("p95_ms"), "count": v.get("count") or n_total(v), "c5xx": v.get("c5xx"), "timeout": v.get("timeout"),
                                         "c4xx": v.get("c4xx"), "c503": v.get("c503"), "ok": v.get("ok")} for k, v in (s.get("by_step") or {}).items()}})
        load_t0 = r["stages"][0]["t0"] if r["stages"] else None
        load_t1 = r["stages"][-1]["t1"] if r["stages"] else None
        gl = gc_window(r["gc"], load_t0, load_t1) if load_t0 else gc_window({"pauses": [], "humongous": []}, 0, 0)
        clean = [x["users"] for x in rows if x["app_running"] and not (x["c5xx"] or 0) and not (x["timeout"] or 0)]
        out.append({"run": r["dir"], "config": r["config"], "rep": r["rep"], "jar_info": r["meta"].get("jar_info"),
                    "stopped": r["meta"].get("stopped"),
                    "error": r["meta"].get("error"), "app_memory": r["meta"].get("app_memory"), "thp_mode": r["meta"].get("thp_mode"),
                    "app_extra_env": r["meta"].get("app_extra_env"), "vm_flags_check": r["meta"].get("vm_flags_check"),
                    "startup_s_1cpu": r["meta"].get("startup_s_1cpu"), "startup": start, "warm_idle": warm, "stages": rows,
                    "load_gc": gl, "rss_max_load_mib": max((x["rss_mib"] or 0 for x in rows), default=None),
                    "container_max_load_mib": max((x["container_max_mib"] or 0 for x in rows), default=None),
                    "max_clean_users": max(clean) if clean else None,
                    "died_at_users": next((x["users"] for x in rows if not x["app_running"]), None),
                    "log_counts": r["meta"].get("log_counts")})
    return out


def f0(v, d=0):
    return "—" if v is None else f"{v:.{d}f}"


def write_tables(summ):
    (RAW / "summary.json").write_text(json.dumps(summ, ensure_ascii=False, indent=1))
    with (RAW / "summary.csv").open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["run", "config", "rep", "users", "requests", "sessions", "p50_ms", "p95_ms", "p99_ms", "c5xx", "timeout", "c429", "c503",
                    "c503_db", "c503_fast", "c5xx_slow", "hikari_timeout_lines", "hikari_waiting_max", "exec_threads", "exec_db_wait", "threads",
                    "nmt_thread_mib", "rss_mib", "container_max_mib", "cpu_pct_avg", "gc_count", "gc_max_ms", "gc_sum_ms", "app_running"])
        for s in summ:
            for x in s["stages"]:
                et = x.get("exec_threads") or {}
                w.writerow([s["run"], s["config"], s["rep"], x["users"], x["requests"], x["sessions"], x["p50_ms"], x["p95_ms"], x["p99_ms"],
                            x["c5xx"], x["timeout"], x["c429"], x["c503"], x.get("c503_db"), x.get("c503_fast"), x.get("c5xx_slow"),
                            x.get("hikari_timeout_lines"), x.get("hikari_waiting_max"), et.get("exec"), et.get("db_wait"), x["threads"],
                            x.get("nmt_thread_mib"), x["rss_mib"], x["container_max_mib"], x["cpu_pct_avg"],
                            x["gc_count"], x["gc_max_ms"], x["gc_sum_ms"], x["app_running"]])
    L = ["# 2단계(풀 조정) 복제 회차 요약(자동 생성 — report_heavy.py)", "",
         "조건: 앱 0.125 CPU(기동·예열 1 CPU), CPU 2개 노출, 가짜 외부 API, 메모리 상한·THP는 표에 적음. 부하는 사용자 흐름(flow.js), 단위 동시 접속 사용자.",
         "전 = 3단계 브랜치(DB 연결 대기 30초, Tomcat 스레드 200), 후A = 이 브랜치 JAR에 SERVER_TOMCAT_THREADS_MAX=200(대기 3초 + 503만), "
         "후B = 이 브랜치 기본값(대기 3초 + 503 + 스레드 40). 회차 이름의 c5-c1only-t200이 후A, c5-c1only(after)가 후B다. "
         "c1 = G1(운영과 같음), c5 = SerialGC + 코드 캐시·메타 상한 + C1만(1단계 조건부 추천).", "",
         "JAR: " + "; ".join(sorted({s.get("jar_info") or "?" for s in summ})), "",
         "## 무엇을 기다렸나(회차·단계별)", "",
         "Hikari 초과 줄 = 단계 시간 안 앱 로그에서 'Connection is not available'이 든 시각 있는 줄 수(요청 하나에 보통 한 줄). "
         "waiting 최대 = 같은 줄과 30초마다의 풀 상태 줄(DEBUG)의 waiting 최대. "
         "요청 스레드 = 단계 80초 스냅숏의 스레드 덤프에서 http-nio exec 스레드를 상태별로 센 것(한 순간). "
         "503 DB = Retry-After 5(DB 혼잡), 503 빠름 = 5초 안에 끝난 503, 느린 5xx = 25초 넘어 끝난 503 아닌 5xx. "
         "서버 DB 혼잡 = trova_db_pool_busy_total 증가(수집이 비면 —).", "",
         "| 회차 | 사용자 | 응답 없음 | 5xx | 느린 5xx | 503 | 503 DB | 503 빠름 | 서버 DB 혼잡 | Hikari 초과 줄 | waiting 최대 | 요청 스레드 합 | "
         + " | ".join(THREAD_NAMES[k] for k in THREAD_KINDS) + " | 전체 스레드 | NMT 스레드 MiB |",
         "|---|---:|" + "---:|" * (11 + len(THREAD_KINDS) + 1)]
    for s in summ:
        for x in s["stages"]:
            et = x.get("exec_threads") or {}
            L.append(f"| {s['run']} | {x['users']} | {f0(x['timeout'])} | {f0(x['c5xx'])} | {f0(x.get('c5xx_slow'))} | {f0(x['c503'])} | "
                     f"{f0(x.get('c503_db'))} | {f0(x.get('c503_fast'))} | {f0(x.get('db_busy_server'))} | {x.get('hikari_timeout_lines')} | "
                     f"{f0(x.get('hikari_waiting_max'))} | {f0(et.get('exec'))} | " + " | ".join(f0(et.get(k)) for k in THREAD_KINDS)
                     + f" | {x['threads'] or '—'} | {f0(x.get('nmt_thread_mib'), 1)} |")
    L += ["", "## 전후 비교(회차·단계별)", "",
         "응답 없음 = k6 시간 초과(사진 10초, 나머지 30초). 503은 의도한 빠른 거절(사진 새 검색 자리 부족·DB 연결 대기 초과)이다. "
         "Humongous GC = 원인이 'G1 Humongous Allocation'인 멈춤 수, Humongous 영역 = GC 직전 최대 영역 수(G1만).", "",
         "| 회차 | 사용자 | 요청 | 응답 없음 | 5xx | 503 | 제한 거절(서버) | p95 전체 ms | p95 home | p95 trip | p95 photo | 사진 200 | GC 최대 ms | Full GC | Humongous GC | Humongous 영역 | RSS | 앱 |",
         "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"]
    for s in summ:
        for x in s["stages"]:
            b = x["by_step"]
            L.append(f"| {s['run']} | {x['users']} | {f0(x['requests'])} | {f0(x['timeout'])} | {f0(x['c5xx'])} | {f0(x['c503'])} | "
                     f"{f0(x['heavy_rejected'])} | {f0(x['p95_ms'])} | {f0((b.get('home') or {}).get('p95_ms'))} | {f0((b.get('trip') or {}).get('p95_ms'))} | "
                     f"{f0((b.get('photo') or {}).get('p95_ms'))} | {f0((b.get('photo') or {}).get('ok'))} | {f0(x['gc_max_ms'])} | {x['full_gc_count']} | "
                     f"{x['humongous_gc_count']} | {x['humongous_regions_max']} | {f0(x['rss_mib'])} | {'살아 있음' if x['app_running'] else '종료'} |")
    L += ["", "## 예열 뒤 쉼(01-warm-idle) 메모리(MiB)", "",
         "| 회차 | 설정 | 상한 | THP | RSS | NMT | NMT 밖 | 힙 | 클래스·메타 | 코드 | 스레드 | GC | JIT | 기타 | cgroup | AnonHuge kB | 플래그 확인 | 멈춘 이유 |",
         "|---|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|"]
    for s in summ:
        w = s["warm_idle"] or {}
        flags = ",".join(k for k, v in (s["vm_flags_check"] or {}).items() if v)
        L.append(f"| {s['run']} | {s['app_extra_env'] and s['app_extra_env'].replace(chr(10), ' ')} | {s['app_memory']} | {s['thp_mode']} | "
                 f"{f0(w.get('rss_mib'))} | {f0(w.get('nmt_mib'))} | {f0(w.get('outside_nmt_mib'))} | {f0(w.get('힙'))} | {f0(w.get('클래스·메타'))} | "
                 f"{f0(w.get('코드 캐시'))} | {f0(w.get('스레드'))} | {f0(w.get('GC'))} | {f0(w.get('JIT'))} | {f0(w.get('기타'))} | "
                 f"{f0(w.get('cgroup_mib'))} | {w.get('anon_huge_kb')} | {flags} | {s['stopped'] or s['error'] or '모든 단계 완료'} |")
    L += ["", "## 단계별(사용자 흐름 부하)", "",
          "| 회차 | 사용자 | 요청 | 세션 | p50 ms | p95 ms | p99 ms | 5xx | 응답 없음 | 429 | 503 | 4xx | SSE 유지 | RSS | 컨테이너 최대 | CPU 평균 % | GC 횟수 | GC 최대 ms | GC 합 ms | 앱 |",
          "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"]
    for s in summ:
        for x in s["stages"]:
            L.append(f"| {s['run']} | {x['users']} | {f0(x['requests'])} | {f0(x['sessions'])} | {f0(x['p50_ms'])} | {f0(x['p95_ms'])} | {f0(x['p99_ms'])} | "
                     f"{f0(x['c5xx'])} | {f0(x['timeout'])} | {f0(x['c429'])} | {f0(x['c503'])} | {f0(x['c4xx'])} | {f0(x['sse_held'])} | "
                     f"{f0(x['rss_mib'])} | {f0(x['container_max_mib'])} | {f0(x['cpu_pct_avg'], 1)} | {x['gc_count']} | {f0(x['gc_max_ms'])} | "
                     f"{f0(x['gc_sum_ms'])} | {'살아 있음' if x['app_running'] else '종료'} |")
    L += ["", "## 단계별 요청 종류 p95(ms)·(건수, 5xx/응답 없음/503/4xx)", ""]
    L += ["| 회차 | 사용자 | " + " | ".join(STEPS) + " |", "|---|---:|" + "---|" * len(STEPS)]
    for s in summ:
        for x in s["stages"]:
            cells = []
            for k in STEPS:
                b = x["by_step"].get(k) or {}
                cells.append(f"{f0(b.get('p95_ms'))} ({f0(b.get('count'))}건, {f0(b.get('c5xx'))}/{f0(b.get('timeout'))}/{f0(b.get('c503'))}/{f0(b.get('c4xx'))})")
            L.append(f"| {s['run']} | {x['users']} | " + " | ".join(cells) + " |")
    L += ["", "## 회차 전체(부하 단계 합)", "",
          "| 회차 | 멈춘 이유 | 깨끗한 최대 사용자(5xx·응답 없음 0) | 부하 중 GC 최대 ms | Full GC | Full GC 최대 ms | Humongous GC | RSS 최대 |",
          "|---|---|---:|---:|---:|---:|---:|---:|"]
    for s in summ:
        g = s["load_gc"]
        L.append(f"| {s['run']} | {s['stopped'] or s['error'] or '모든 단계 완료'} | {s['max_clean_users'] or '—'} | {f0(g['max_ms'])} | "
                 f"{g['full_count']} | {f0(g['full_max_ms'])} | {g['humongous_cause_count']} | {f0(s['rss_max_load_mib'])} |")
    (RAW / "summary.md").write_text("\n".join(L) + "\n")


def esc(s):
    return html.escape(str(s), quote=True)


class Svg:
    def __init__(self, w, h):
        self.w, self.h, self.p = w, h, []

    def line(self, x1, y1, x2, y2, color="#bbb", width=1, dash=None):
        d = f' stroke-dasharray="{dash}"' if dash else ""
        self.p.append(f'<line x1="{x1:.1f}" y1="{y1:.1f}" x2="{x2:.1f}" y2="{y2:.1f}" stroke="{color}" stroke-width="{width}"{d}/>')

    def poly(self, pts, color, width=2, dash=None):
        if len(pts) < 2:
            return
        d = f' stroke-dasharray="{dash}"' if dash else ""
        self.p.append(f'<polyline points="{" ".join(f"{x:.1f},{y:.1f}" for x, y in pts)}" fill="none" stroke="{color}" stroke-width="{width}"{d}/>')

    def dot(self, x, y, color, r=3.5):
        self.p.append(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="{r}" fill="{color}"/>')

    def rect(self, x, y, w, h, color):
        self.p.append(f'<rect x="{x:.1f}" y="{y:.1f}" width="{max(0, w):.1f}" height="{max(0, h):.1f}" fill="{color}"/>')

    def text(self, x, y, s, size=12, anchor="start", color="#222", weight="normal"):
        self.p.append(f'<text x="{x:.1f}" y="{y:.1f}" font-size="{size}" text-anchor="{anchor}" fill="{color}" font-weight="{weight}">{esc(s)}</text>')

    def save(self, name):
        (IMG / f"{name}.svg").write_text(
            f'<svg xmlns="http://www.w3.org/2000/svg" width="{self.w}" height="{self.h}" viewBox="0 0 {self.w} {self.h}" '
            f'font-family="{FONT}"><rect width="100%" height="100%" fill="white"/>{"".join(self.p)}</svg>\n')
        CHARTS.append((name, self.w, self.h))


def nice_max(v):
    if v <= 0:
        return 1
    mag = 10 ** math.floor(math.log10(v))
    return next(m * mag for m in (1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10) if v <= m * mag)


def axes(svg, x0, y0, w, h, ymax, title, ylabel):
    svg.text(x0, y0 - 34, title, size=15, weight="bold")
    svg.text(x0, y0 - 14, ylabel, size=11, color="#555")
    for i in range(6):
        v = ymax * i / 5
        y = y0 + h - h * i / 5
        svg.line(x0, y, x0 + w, y, "#eee")
        svg.text(x0 - 6, y + 4, f"{v:g}", size=11, anchor="end", color="#555")
    svg.line(x0, y0 + h, x0 + w, y0 + h, "#666")


def chart_memory(summ):
    """설정별 RSS: 예열 뒤 쉼(막대=2회 평균, 점=각 회차)과 부하 중 최대(빈 막대)."""
    cfgs = [c for c in ORDER if any(s["config"] == c for s in summ)]
    if not cfgs:
        return
    svg = Svg(1100, 520)
    x0, y0, w, h = 70, 80, 1000, 360
    vals = [v for s in summ for v in [(s["warm_idle"] or {}).get("rss_mib"), s["rss_max_load_mib"], (s["warm_idle"] or {}).get("cgroup_mib")] if v]
    ymax = nice_max(max(vals) if vals else 1)
    axes(svg, x0, y0, w, h, ymax, "변경 전후·설정별 java RSS(MiB) — 복제, THP는 운영처럼 끔","막대: 예열 뒤 쉼 RSS(2회 평균, 점은 각 회차) · 회색 막대: 부하 중 스냅숏 RSS 최대 · 숫자는 평균")
    slot = w / len(cfgs)
    for i, c in enumerate(cfgs):
        runs = [s for s in summ if s["config"] == c]
        warm = [s["warm_idle"]["rss_mib"] for s in runs if s["warm_idle"] and s["warm_idle"].get("rss_mib")]
        load = [s["rss_max_load_mib"] for s in runs if s["rss_max_load_mib"]]
        bx = x0 + slot * i + slot * 0.15
        bw = slot * 0.32
        fy = lambda v: y0 + h - h * v / ymax  # noqa: E731
        if warm:
            m = sum(warm) / len(warm)
            svg.rect(bx, fy(m), bw, y0 + h - fy(m), COLORS[c])
            svg.text(bx + bw / 2, fy(m) - 6, f"{m:.0f}", size=12, anchor="middle", weight="bold")
            for v in warm:
                svg.dot(bx + bw / 2, fy(v), "#222", 3)
        if load:
            m = sum(load) / len(load)
            svg.rect(bx + bw + 6, fy(m), bw, y0 + h - fy(m), "#c8c8c8")
            svg.text(bx + bw * 1.5 + 6, fy(m) - 6, f"{m:.0f}", size=12, anchor="middle")
            for v in load:
                svg.dot(bx + bw * 1.5 + 6, fy(v), "#555", 3)
        svg.text(x0 + slot * i + slot / 2, y0 + h + 22, NAMES.get(c, c), size=12, anchor="middle")
    svg.save("pools-rss")


def chart_nmt(summ):
    """설정별 예열 뒤 쉼 영역(2회 평균) 누적 막대 + NMT 밖."""
    cfgs = [c for c in ORDER if any(s["config"] == c and s["warm_idle"] for s in summ)]
    if not cfgs:
        return
    parts = [n for n, _ in GROUPS] + ["기타", "NMT 밖(malloc 등)"]
    pal = ["#4C78A8", "#9ECAE9", "#F58518", "#FFBF79", "#54A24B", "#88D27A", "#B79A20", "#E45756"]
    svg = Svg(1100, 560)
    x0, y0, w, h = 70, 100, 1000, 360
    avg = {}
    for c in cfgs:
        ws = [s["warm_idle"] for s in summ if s["config"] == c and s["warm_idle"]]
        avg[c] = {p: sum((x.get(p) if p != "NMT 밖(malloc 등)" else max(0, x.get("outside_nmt_mib") or 0)) or 0 for x in ws) / len(ws) for p in parts}
    ymax = nice_max(max(sum(v.values()) for v in avg.values()))
    axes(svg, x0, y0, w, h, ymax, "예열 뒤 쉼 메모리 내역(MiB, NMT 영역 + NMT 밖, 2회 평균)", "")
    for i, p in enumerate(parts):
        lx = x0 + (i % 4) * 250
        ly = y0 - 8 - (1 - i // 4) * 0  # 범례는 아래쪽
        svg.rect(x0 + (i % 4) * 250, y0 + h + 40 + (i // 4) * 18, 12, 12, pal[i])
        svg.text(lx + 18, y0 + h + 51 + (i // 4) * 18, p, size=11)
    slot = w / len(cfgs)
    for i, c in enumerate(cfgs):
        bx, bw = x0 + slot * i + slot * 0.25, slot * 0.5
        acc = 0.0
        for j, p in enumerate(parts):
            v = avg[c][p]
            y_top = y0 + h - h * (acc + v) / ymax
            svg.rect(bx, y_top, bw, h * v / ymax, pal[j])
            if v >= 12:
                svg.text(bx + bw / 2, y_top + h * v / ymax / 2 + 4, f"{v:.0f}", size=10, anchor="middle", color="#111")
            acc += v
        svg.text(bx + bw / 2, y0 + h - h * acc / ymax - 6, f"{acc:.0f}", size=12, anchor="middle", weight="bold")
        svg.text(bx + bw / 2, y0 + h + 22, NAMES.get(c, c), size=12, anchor="middle")
    svg.save("pools-nmt")


def chart_latency(summ):
    """사용자 수별 p95(초)와 오류(5xx+응답 없음) — 설정별 선, 회차별 점선."""
    runs = [s for s in summ if s["stages"]]
    if not runs:
        return
    svg = Svg(1480, 520)
    users = sorted({x["users"] for s in runs for x in s["stages"]})
    panels = [("응답 p95(초)", "p95"), ("5xx + 응답 없음(건)", "err"), ("503 빠른 거절(건)", "503"), ("GC 최대 멈춤(초)", "gc")]
    for k, (title, key) in enumerate(panels):
        px, py, pw, ph = 60 + k * 360, 110, 300, 330
        def val(x):
            if key == "p95":
                return (x["p95_ms"] or 0) / 1000
            if key == "err":
                return (x["c5xx"] or 0) + (x["timeout"] or 0)
            if key == "503":
                return x["c503"] or 0
            return (x["gc_max_ms"] or 0) / 1000
        ymax = nice_max(max((val(x) for s in runs for x in s["stages"]), default=1) or 1)
        axes(svg, px, py, pw, ph, ymax, title, "")
        fx = lambda u: px + pw * (users.index(u) + 0.5) / len(users)  # noqa: E731
        for u in users:
            svg.text(fx(u), py + ph + 18, f"{u}명", size=11, anchor="middle", color="#555")
        for s in runs:
            pts = [(fx(x["users"]), py + ph - ph * val(x) / ymax) for x in s["stages"]]
            col = COLORS.get(s["config"], "#888")
            svg.poly(pts, col, 2, None if s["rep"] == 1 else "6,4")
            for a, b in pts:
                svg.dot(a, b, col, 3)
    for i, c in enumerate([c for c in ORDER if any(s["config"] == c for s in runs)]):
        svg.line(60 + i * 360, 40, 84 + i * 360, 40, COLORS[c], 3)
        svg.text(90 + i * 360, 44, NAMES[c], size=12)
    svg.text(60, 22, "단계별 응답·오류·거절·GC — 실선 1회차, 점선 2회차(복제 0.125 CPU, 사용자 흐름 부하)", size=15, weight="bold")
    svg.save("pools-latency")


def main():
    runs = load_runs()
    summ = summarize(runs)
    write_tables(summ)
    for fn in (chart_memory, chart_nmt, chart_latency):
        try:
            fn(summ)
        except Exception:  # 차트 하나가 실패해도 나머지는 남긴다
            traceback.print_exc()
    (IMG / "charts.txt").write_text("".join(f"{n} {w} {h}\n" for n, w, h in CHARTS))
    print(f"회차 {len(summ)}개 요약, 차트 {len(CHARTS)}개: {RAW / 'summary.md'}")


if __name__ == "__main__":
    main()
