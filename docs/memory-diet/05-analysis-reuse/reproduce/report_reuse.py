"""5단계(T67, #613) 저장된 원본만 읽어 전/후 요약 표와 그림을 만든다(네트워크 없음, 표준 라이브러리만). 판정은 하지 않는다(숫자만).

입력: raw/replica/run-<회차>-<before|after>/(meta.json, cases.json, docker-stats.jsonl, procs.jsonl)
출력: raw/replica/summary.json·summary.md, capture/mem-python-dup.png(같은 영상 두 경우의 컨테이너 메모리·파이썬 개수, 회차별 선)
실행: python docs/memory-diet/05-analysis-reuse/reproduce/report_reuse.py
"""
import json
import struct
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RAW = ROOT / "raw" / "replica"
CAPTURE = ROOT / "capture"
CASE_ORDER = ["dup_many_users", "dup_many_users_late", "dup_same_user", "a5", "mixed_a5_flow10"]


def f0(v):
    return "—" if v is None else f"{v:.0f}"


def prom_val(row, key):
    v = (row.get("prom") or {}).get(key)
    if isinstance(v, list) and v:
        return max(x["value"] for x in v)
    return None


def read_jsonl(path):
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def load():
    runs = []
    for d in sorted(RAW.glob("run-*-*"), key=lambda p: int(p.name.split("-")[1])):
        meta = json.loads((d / "meta.json").read_text(encoding="utf-8")) if (d / "meta.json").exists() else {}
        cases = json.loads((d / "cases.json").read_text(encoding="utf-8")) if (d / "cases.json").exists() else []
        # meta.json이 없는 회차(도중에 멈춤)는 폴더 이름 run-<회차>-<before|after>에서 회차·쪽을 읽는다.
        _, rep, jar = d.name.split("-", 2)
        runs.append({"dir": d, "rep": meta.get("rep", int(rep)), "jar": meta.get("jar", jar), "meta": meta, "cases": cases,
                     "partial": not meta})
    return runs


def rows_of(run):
    lj = run["meta"].get("log_jobs") or {}
    starts = lj.get("pipeline_starts") or {}
    parked = {p[0] for p in lj.get("parked") or []}
    reused = {p[0] for p in lj.get("reused") or []}
    waits = lj.get("waits") or {}
    out = []
    for c in run["cases"]:
        jobs = c.get("jobs", [])
        ids = [j["id"] for j in jobs]
        totals = [j["total_s"] for j in jobs if j.get("total_s") is not None]
        sh = (c.get("share") or {}).get("share_status", {})
        b = c.get("share") or {}
        db = c.get("db") or {}
        fl = c.get("flow") or {}
        out.append({"rep": run["rep"], "jar": run["jar"], "case": c["case"], "shares": c["shares"], "jobs": len(jobs),
                    "status": c.get("job_status"), "python_runs": sum(len(starts.get(i, [])) for i in ids),
                    "parked": sum(1 for i in ids if i in parked), "reused": sum(1 for i in ids if i in reused),
                    "share_202": sh.get("s202", 0), "share_200": sh.get("s200", 0), "share_5xx": sh.get("s5xx", 0) + sh.get("s503", 0),
                    "share_timeout": sh.get("timeout", 0), "share_p95_s": (b.get("p95_ms") or 0) / 1000,
                    "all_done_s": c.get("wait_all_done_s"), "total_max_s": max(totals, default=None),
                    "queue_wait_max_s": max((waits[i]["queue_wait_ms"] / 1000 for i in ids if i in waits), default=None),
                    "python_max": c.get("python_count_max"), "python_rss_sum_max_mib": c.get("python_rss_sum_max_mib"),
                    "container_max_mib": c.get("container_mem_max_mib"), "java_rss_max_mib": c.get("java_rss_max_mib"),
                    "oom": c.get("oom_killed"), "oom_kill_events": (c.get("cgroup") or {}).get("oom_kill"),
                    "app_running": c.get("app_running"), "gc_max_s": prom_val(c, "gc_pause_max_s"),
                    "server_5xx": prom_val(c, "server_5xx"), "quota_used": db.get("quota_used_by_user"),
                    "places_by_job": db.get("places_by_job"), "reused_from_by_job": db.get("reused_from_by_job"),
                    "results_rows": db.get("video_analysis_results_rows"),
                    "flow": {k: fl.get(k) for k in ["requests", "timeout", "c5xx", "c503", "p95_ms"]} if fl else None,
                    "t0": c.get("t0"), "t1": c.get("t1")})
    return out


def share_cell(r):
    return f"{r['share_202']}·{r['share_200']}·{r['share_5xx']}·{r['share_timeout']}"


def pair(rows, case, jar, key, fmt=f0):
    vals = [r[key] for r in rows if r["case"] == case and r["jar"] == jar]
    return " / ".join(fmt(v) if not isinstance(v, (str, bool)) else str(v) for v in vals) or "—"


# ---------- PNG(표준 라이브러리) ----------
FONT = {  # 5x7, 위에서 아래로 한 줄 5비트
    "0": "01110 10001 10011 10101 11001 10001 01110", "1": "00100 01100 00100 00100 00100 00100 01110",
    "2": "01110 10001 00001 00010 00100 01000 11111", "3": "11110 00001 00001 01110 00001 00001 11110",
    "4": "00010 00110 01010 10010 11111 00010 00010", "5": "11111 10000 11110 00001 00001 10001 01110",
    "6": "00110 01000 10000 11110 10001 10001 01110", "7": "11111 00001 00010 00100 01000 01000 01000",
    "8": "01110 10001 10001 01110 10001 10001 01110", "9": "01110 10001 10001 01111 00001 00010 01100",
    "A": "01110 10001 10001 11111 10001 10001 10001", "B": "11110 10001 10001 11110 10001 10001 11110",
    "C": "01110 10001 10000 10000 10000 10001 01110", "D": "11110 10001 10001 10001 10001 10001 11110",
    "E": "11111 10000 10000 11110 10000 10000 11111", "F": "11111 10000 10000 11110 10000 10000 10000",
    "G": "01110 10001 10000 10111 10001 10001 01111", "H": "10001 10001 10001 11111 10001 10001 10001",
    "I": "01110 00100 00100 00100 00100 00100 01110", "K": "10001 10010 10100 11000 10100 10010 10001",
    "L": "10000 10000 10000 10000 10000 10000 11111", "M": "10001 11011 10101 10101 10001 10001 10001",
    "N": "10001 11001 10101 10011 10001 10001 10001", "O": "01110 10001 10001 10001 10001 10001 01110",
    "P": "11110 10001 10001 11110 10000 10000 10000", "R": "11110 10001 10001 11110 10100 10010 10001",
    "S": "01111 10000 10000 01110 00001 00001 11110", "T": "11111 00100 00100 00100 00100 00100 00100",
    "U": "10001 10001 10001 10001 10001 10001 01110", "Y": "10001 10001 01010 00100 00100 00100 00100",
    "W": "10001 10001 10001 10101 10101 10101 01010", "X": "10001 10001 01010 00100 01010 10001 10001",
    "-": "00000 00000 00000 11111 00000 00000 00000", "(": "00010 00100 01000 01000 01000 00100 00010",
    ")": "01000 00100 00010 00010 00010 00100 01000", " ": "00000 00000 00000 00000 00000 00000 00000",
    "_": "00000 00000 00000 00000 00000 00000 11111", "/": "00001 00010 00010 00100 01000 01000 10000",
    ".": "00000 00000 00000 00000 00000 01100 01100", ",": "00000 00000 00000 00000 01100 00100 01000",
    "=": "00000 00000 11111 00000 11111 00000 00000", "V": "10001 10001 10001 10001 10001 01010 00100",
}


class Canvas:
    def __init__(self, w, h):
        self.w, self.h = w, h
        self.px = bytearray([255] * (w * h * 3))

    def dot(self, x, y, c):
        if 0 <= x < self.w and 0 <= y < self.h:
            i = (y * self.w + x) * 3
            self.px[i:i + 3] = bytes(c)

    def line(self, x0, y0, x1, y1, c, width=1):
        n = max(abs(x1 - x0), abs(y1 - y0), 1)
        for k in range(n + 1):
            x = round(x0 + (x1 - x0) * k / n)
            y = round(y0 + (y1 - y0) * k / n)
            for dx in range(width):
                for dy in range(width):
                    self.dot(x + dx, y + dy, c)

    def text(self, x, y, s, c=(40, 40, 40), scale=2):
        for ch in s.upper():
            rows = FONT.get(ch, FONT[" "]).split()
            for ry, bits in enumerate(rows):
                for rx, b in enumerate(bits):
                    if b == "1":
                        for sx in range(scale):
                            for sy in range(scale):
                                self.dot(x + rx * scale + sx, y + ry * scale + sy, c)
            x += 6 * scale

    def save(self, path):
        raw = b"".join(b"\x00" + bytes(self.px[y * self.w * 3:(y + 1) * self.w * 3]) for y in range(self.h))
        def chunk(tag, data):
            return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
        png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", self.w, self.h, 8, 2, 0, 0, 0))
        png += chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")
        path.write_bytes(png)


COLORS = {("before", 0): (200, 60, 40), ("before", 1): (240, 150, 120), ("after", 0): (30, 90, 200), ("after", 1): (120, 170, 240)}


def chart(runs, path):
    """같은 영상 두 경우(dup_many_users 시작 ~ dup_many_users_late 끝): 위 컨테이너 메모리(MiB), 아래 파이썬 개수. x = dup_many_users 시작부터 초."""
    series = []
    seen = {"before": 0, "after": 0}
    for run in runs:
        cs = {c["case"]: c for c in run["cases"]}
        if "dup_many_users" not in cs:
            continue
        t0 = cs["dup_many_users"]["t0"]
        t1 = (cs.get("dup_many_users_late") or cs["dup_many_users"])["t1"]
        mem = [((m["t"] - t0), m["mem_bytes"] / 1048576) for m in read_jsonl(run["dir"] / "docker-stats.jsonl")
               if t0 <= m["t"] <= t1 and m.get("mem_bytes")]
        py = [((m["t"] - t0), m["python_count"]) for m in read_jsonl(run["dir"] / "procs.jsonl") if t0 <= m["t"] <= t1]
        late = cs.get("dup_many_users_late", {}).get("t0")
        color = COLORS[(run["jar"], min(seen[run["jar"]], 1))]
        seen[run["jar"]] += 1
        series.append({"name": f"R{run['rep']} {run['jar']}", "mem": mem, "py": py, "late": (late - t0) if late else None, "color": color})
    if not series:
        return False
    W, H, L, R = 1100, 760, 90, 30
    top = (60, 420)   # 메모리 칸 y 범위
    bot = (500, 700)  # 파이썬 칸 y 범위
    xmax = max((p[0] for s in series for p in s["mem"] + s["py"]), default=1)
    xmax = max(60, (int(xmax) // 30 + 1) * 30)
    mlo, mhi = 400, 800
    pmax = 3
    cv = Canvas(W, H)
    X = lambda t: round(L + (W - L - R) * t / xmax)  # noqa: E731
    YM = lambda v: round(top[1] - (top[1] - top[0]) * (min(max(v, mlo), mhi) - mlo) / (mhi - mlo))  # noqa: E731
    YP = lambda v: round(bot[1] - (bot[1] - bot[0]) * min(v, pmax) / pmax)  # noqa: E731
    cv.text(L, 15, "DUP_MANY_USERS THEN DUP_MANY_USERS_LATE (5 USERS, SAME VIDEO) - WINDOWS DOCKER REPLICA", scale=2)
    for v in range(mlo, mhi + 1, 50):
        cv.line(L, YM(v), W - R, YM(v), (225, 225, 225))
        cv.text(10, YM(v) - 7, str(v), scale=2)
    cv.line(L, YM(764), W - R, YM(764), (120, 120, 120))
    cv.text(W - R - 160, YM(764) - 18, "LIMIT 764", scale=2)
    cv.text(10, top[0] - 30, "CONTAINER MIB", scale=2)
    for v in range(0, pmax + 1):
        cv.line(L, YP(v), W - R, YP(v), (225, 225, 225))
        cv.text(60, YP(v) - 7, str(v), scale=2)
    cv.text(10, bot[0] - 30, "PYTHON PROCESSES", scale=2)
    for t in range(0, xmax + 1, 30):
        cv.line(X(t), top[1], X(t), top[1] + 5, (120, 120, 120))
        cv.line(X(t), bot[1], X(t), bot[1] + 5, (120, 120, 120))
        cv.text(X(t) - 10, bot[1] + 12, str(t), scale=2)
    cv.text(W - R - 300, bot[1] + 38, "SECONDS FROM FIRST SHARE", scale=2)
    for s in series:
        if s["late"]:
            for y in range(top[0], bot[1], 6):
                cv.line(X(s["late"]), y, X(s["late"]), y + 2, s["color"])
        for pts, Y in ((s["mem"], YM), (s["py"], YP)):
            for (ta, va), (tb, vb) in zip(pts, pts[1:]):
                cv.line(X(ta), Y(va), X(tb), Y(vb), s["color"], width=2)
    for i, s in enumerate(series):
        y = top[0] + 10 + i * 22
        cv.line(W - R - 230, y + 7, W - R - 200, y + 7, s["color"], width=3)
        cv.text(W - R - 190, y, s["name"], scale=2)
    cv.text(L, H - 22, "DASHED = LATE SHARES START", scale=2)
    CAPTURE.mkdir(exist_ok=True)
    cv.save(path)
    return True


def main():
    runs = load()
    rows = [r for run in runs for r in rows_of(run)]
    summary = {"runs": [{"dir": run["dir"].name, "rep": run["rep"], "jar": run["jar"], "jar_info": run["meta"].get("jar_info"),
                         "stopped": run["meta"].get("stopped"), "error": run["meta"].get("error"),
                         "log_counts": (run["meta"].get("log_jobs") or {}).get("counts"),
                         "app_log_counts": run["meta"].get("log_counts"),
                         "startup_s_1cpu": run["meta"].get("startup_s_1cpu"),
                         "minutes": round((run["meta"].get("finished", 0) - run["meta"].get("started", 0)) / 60, 1)} for run in runs],
               "rows": [{k: v for k, v in r.items() if k not in ("t0", "t1")} for r in rows]}
    md = ["# 5단계 복제 요약(자동 생성, 윈도우 Docker Desktop 로컬 복제 — 운영 숫자 아님, 맥 4단계와 직접 비교하지 않음)", "",
          "각 칸 before는 회차 1 / 4, after는 회차 2 / 3(ABBA).", "",
          "| 경우 | 쪽 | 작업 | 상태 | 파이썬 실행 | 합류 | 재사용 | 공유 202·200·5xx·없음 | 모두 끝(초) | 작업 최장(초) |"
          " 파이썬 동시 최대 | 파이썬 RSS 합 최대(MiB) | 컨테이너 최대(MiB) | java RSS 최대(MiB) | OOM | 한도 차감(사용자별) |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for case in CASE_ORDER:
        for jar in ("before", "after"):
            rs = [r for r in rows if r["case"] == case and r["jar"] == jar]
            if not rs:
                continue
            md.append(f"| {case} | {jar} | {' / '.join(str(r['jobs']) for r in rs)} | {' / '.join(json.dumps(r['status'], ensure_ascii=False) for r in rs)} |"
                      f" {' / '.join(str(r['python_runs']) for r in rs)} | {' / '.join(str(r['parked']) for r in rs)} |"
                      f" {' / '.join(str(r['reused']) for r in rs)} |"
                      f" {' / '.join(share_cell(r) for r in rs)} |"
                      f" {pair(rows, case, jar, 'all_done_s')} | {pair(rows, case, jar, 'total_max_s')} | {pair(rows, case, jar, 'python_max')} |"
                      f" {pair(rows, case, jar, 'python_rss_sum_max_mib')} | {pair(rows, case, jar, 'container_max_mib')} |"
                      f" {pair(rows, case, jar, 'java_rss_max_mib')} | {' / '.join(str(bool(r['oom'])) + '(' + str(r['oom_kill_events']) + ')' for r in rs)} |"
                      f" {' / '.join(json.dumps(r['quota_used']) for r in rs)} |")
    md.append("")
    for r in rows:
        if r["flow"]:
            fl = r["flow"]
            md.append(f"- 혼합 회차 {r['rep']}({r['jar']}) 사용자 흐름 10명: 요청 {fl['requests']}, 응답 없음 {fl['timeout']}, 5xx {fl['c5xx']},"
                      f" 503 {fl['c503']}, p95 {f0((fl['p95_ms'] or 0))}ms")
    md.append("")
    for r in rows:
        if r["case"].startswith("dup_many"):
            md.append(f"- 회차 {r['rep']}({r['jar']}) {r['case']}: 작업별 장소 수 {r['places_by_job']}, 재사용 원본 {r['reused_from_by_job']},"
                      f" video_analysis_results {r['results_rows']}행, 서버 5xx {r['server_5xx']}")
    md.append("")
    for s in summary["runs"]:
        md.append(f"- {s['dir']}: {s['minutes']}분, 멈춤 {s['stopped'] or '없음'}, 오류 {s['error'] or '없음'}, JAR {s['jar_info']},"
                  f" 로그 {s['log_counts']}, 앱 로그 {s['app_log_counts']}")
    # 호스트 CPU·에뮬레이터(run_all.sh host_sample, 회차 시작·끝). 전체 중앙값과 20%p 넘게 다르면 그 회차를 표시한다.
    host = read_jsonl(RAW / "host.jsonl")
    cpus = sorted(h["host_cpu_pct_avg10s"] for h in host if h.get("host_cpu_pct_avg10s") is not None)
    median = cpus[len(cpus) // 2] if cpus else None
    summary["host"] = {"samples": host, "median_cpu_pct": median, "flag_threshold_pctp": 20}
    if host:
        md += ["", "호스트(윈도우 전체) CPU 10초 평균·에뮬레이터 프로세스 수, 회차 시작·끝:", ""]
        for h in host:
            c = h.get("host_cpu_pct_avg10s")
            flag = " **← 중앙값과 20%p 넘게 다름**" if c is not None and median is not None and abs(c - median) > 20 else ""
            md.append(f"- {h['label']}: CPU {c}%, 에뮬레이터 {h.get('emulator_procs')}개{flag}")
    (RAW / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
    (RAW / "summary.md").write_text("\n".join(md) + "\n", encoding="utf-8")
    drew = chart(runs, CAPTURE / "mem-python-dup.png")
    print("요약:", RAW / "summary.md", "그림:", (CAPTURE / "mem-python-dup.png") if drew else "없음")


if __name__ == "__main__":
    main()
