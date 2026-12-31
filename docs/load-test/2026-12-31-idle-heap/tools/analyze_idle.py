"""부하 뒤 남는 처리기와 문장 캐시(#733) 분석. 표준 라이브러리만.

  python analyze_idle.py run --dir <회차 폴더>                 k6 점 → requests.csv.gz, 구간별 값 → result.json
  python analyze_idle.py report --root <회차들 위 폴더> --out <summary.md>   조건별 표와 README 3절 판정
  python analyze_idle.py export --dir <회차 폴더> --to <레포 raw 폴더>       커밋할 것만(경로 가림) 옮김

README 3절의 정의를 그대로 코드로 옮겼다.
- 응답 시간은 SSE를 빼고 첫 시도(att=1)만. 상태 0(응답 없음) 가운데 1초 안에 끝난 것은 거절·끊긴 연결로 보고 응답 시간에 넣지 않고 따로 센다.
  1초 넘게 걸린 상태 0은 시간 초과로 응답 시간에 넣는다.
- Full GC 횟수는 히스토그램이 부른 GC(원인에 Heap이 든 것)를 뺀다. 구간은 k6 단계의 유지 구간(오르는 10초 뒤)이다.
- 앱이 꺼진 회차는 꺼진 시각(CRASH.txt)에서 구간을 자른다. 꺼진 뒤의 요청은 넣지 않는다.
"""
import argparse
import csv
import gzip
import json
import re
import shutil
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
HEAP_TOOLS = HERE.parents[1] / "2026-12-31-heap-retained" / "tools"
ALL = HERE.parents[1] / "2026-12-30-all-features" / "tools"
sys.path.insert(0, str(HEAP_TOOLS))
sys.path.insert(0, str(ALL))
from analyze_features import read_points, pct  # noqa: E402  지난 시험 파서(고치지 않음)
from analyze_heap import parse_gc, epoch, jsonl, scrub  # noqa: E402  #710 도구(고치지 않음)
from analyze_heap import gc_files as server_gc_files  # noqa: E402


def gc_files(d):
    """레포 밖 회차 폴더는 server/evidence의 gc.log*, 레포 raw/ 폴더는 export가 옮긴 gc.log*.gz."""
    found = server_gc_files(d)
    return found if found else sorted(Path(d).glob("gc.log*.gz"), key=lambda p: (p.name != "gc.log.gz", p.name), reverse=True)

FAST_ZERO_MS = 1000
COND_ORDER = ["base", "both", "pc", "ps"]
COND_NAME = {"base": "지금 값(200·256)", "both": "둘 다 줄임(32·64)", "pc": "처리기 캐시만(32·256)", "ps": "문장 캐시만(200·64)"}


def load_requests(d, name):
    csvp = d / f"requests-{name}.csv.gz"
    if not csvp.exists():
        pts = d / f"points-{name}.json"
        if not pts.exists():
            return []
        reqs, _lags, dropped, _an = read_points(pts)
        with gzip.open(csvp, "wt", encoding="utf-8", newline="") as f:
            w = csv.writer(f)
            w.writerow(["t", "api", "st", "att", "ms"])
            for r in reqs:
                w.writerow([round(epoch(r["ts"]), 3), r["api"], r["st"], r["att"], r["ms"]])
        (d / f"k6-dropped-{name}.txt").write_text(str(dropped), encoding="utf-8")
        pts.unlink()
    rows = []
    with gzip.open(csvp, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            rows.append({"t": float(r["t"]), "api": r["api"], "st": int(r["st"] or 0), "att": r["att"], "ms": float(r["ms"])})
    return rows


def cpu_between(cpu, t0, t1):
    a = [x for x in cpu if t0 <= x["t"] <= t1 and "usage_usec" in x]
    if len(a) < 2:
        return None, None
    du = a[-1]["usage_usec"] - a[0]["usage_usec"]
    dt = a[-1]["t"] - a[0]["t"]
    thr = (a[-1].get("throttled_usec", 0) - a[0].get("throttled_usec", 0)) / 1e6
    return {"cores": round(du / 1e6 / dt, 3), "cpu_s": round(du / 1e6, 1), "throttled_s": round(thr, 1)}, du


def stage_stats(rows, gcs, cpu, t0, t1):
    sel = [r for r in rows if t0 <= r["t"] < t1]
    fast0 = [r for r in sel if r["st"] == 0 and r["ms"] < FAST_ZERO_MS]
    timed = [r for r in sel if not (r["st"] == 0 and r["ms"] < FAST_ZERO_MS)]
    vals = [r["ms"] for r in timed]
    n = len(timed)
    c503 = sum(1 for r in timed if r["st"] == 503)
    g = [x for x in gcs if t0 <= x["t"] < t1]
    full = [x for x in g if x["kind"] == "Full" and "Heap" not in x["cause"]]
    c, du = cpu_between(cpu, t0, t1)
    return {"secs": round(t1 - t0, 1), "n": n, "p50": pct(vals, 50), "p95": pct(vals, 95), "p99": pct(vals, 99),
            "r503_pct": round(100 * c503 / n, 2) if n else None, "ok_pct": round(100 * sum(1 for r in timed if 0 < r["st"] < 400) / n, 2) if n else None,
            "timeout": sum(1 for r in timed if r["st"] == 0), "fast_zero": len(fast0),
            "full": len(full), "young": sum(1 for x in g if x["kind"] == "Young"),
            "gc_pause_pct": round(100 * sum(x["ms"] for x in g) / 1000 / max(1e-9, t1 - t0), 1),
            "full_after_mib_p50": statistics.median([x["after_m"] for x in full]) if full else None,
            "app_cpu": c, "cpu_ms_per_req": round(du / 1000 / n, 2) if (du and n) else None}


def cmd_run(a):
    d = Path(a.dir)
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    gcs = parse_gc(gc_files(d))
    cpu = jsonl(d / "cpu.jsonl")
    crash_t = None
    if (d / "CRASH.txt").exists():
        crash_t = float((d / "CRASH.txt").read_text(encoding="utf-8").split()[0])
    segs = []
    for k in meta.get("k6", []):
        rows = [r for r in load_requests(d, k["name"]) if not r["api"].endswith("[sse]") and str(r["att"]) == "1"]
        t_first = min(r["t"] - r["ms"] / 1000 for r in rows) if rows else k["t0"]
        cum = 0
        for s in k["stages"].split(","):
            users, secs = map(int, s.split(":"))
            t0, t1 = t_first + cum + 10, t_first + cum + 10 + secs
            cum += 10 + secs
            cut = crash_t is not None and crash_t < t1
            if crash_t is not None and crash_t <= t0:
                segs.append({"seg": k["name"], "users": users, "crashed_before": True})
                continue
            st = stage_stats(rows, gcs, cpu, t0, min(t1, crash_t) if cut else t1)
            segs.append({"seg": k["name"], "users": users, "crashed_in": bool(cut), **st})
    crash_seg = None
    if crash_t is not None:
        for k in meta.get("k6", []):
            if k["t0"] <= crash_t <= k["t1"] + 5:
                crash_seg = k["name"]
        crash_seg = crash_seg or "쉼 중"
    res = {"cond": meta["cond"], "kind": meta["kind"], "histos": jsonl(d / "histos.jsonl"), "segments": segs,
           "crashed": crash_t is not None, "crash_seg": crash_seg, "verify_ok": meta.get("verify", {}).get("ok"),
           "app_env_ok": meta.get("app_env_ok"), "prom_app_interval": meta.get("prom_app_interval"), "egress_attempts": meta.get("egress_attempts")}
    (d / "result.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    for h in res["histos"]:
        print(f"  {h['label']}: {h.get('total_mib')}MiB 처리기 {h.get('http11_processor', 0)} CachedQuery {h.get('cached_query', 0)}")
    for s in segs:
        if s.get("crashed_before"):
            print(f"  {s['seg']} {s['users']}명: 꺼진 뒤")
            continue
        print(f"  {s['seg']} {s['users']}명: p50 {s['p50']} p95 {s['p95']} 503 {s['r503_pct']}% Full {s['full']} CPU {s['app_cpu']}"
              f" 빠른0 {s['fast_zero']}{' (꺼짐)' if s['crashed_in'] else ''}")
    return res


# ---------- report ----------
def med(v):
    v = [x for x in v if x is not None]
    return round(statistics.median(v), 2) if v else None


def rng(v):
    v = [x for x in v if x is not None]
    return (round(min(v), 2), round(max(v), 2)) if v else (None, None)


def histo(res, label, key="total_mib"):
    for h in res["histos"]:
        if h["label"] == label:
            return h.get(key, 0) if key != "total_mib" else h.get(key)
    return None


def seg(res, name, users):
    for s in res["segments"]:
        if s["seg"] == name and s["users"] == users and not s.get("crashed_before"):
            return s
    return None


SEGS = [("load1", 50, "50명"), ("load1", 100, "100명"), ("load1", 150, "150명"), ("load2", 150, "두 번째 150명")]
METRICS = [("p50", "p50 ms"), ("p95", "p95 ms"), ("r503_pct", "503 %"), ("full", "Full GC"), ("cpu", "앱 CPU 코어"), ("cpu_ms_per_req", "요청당 CPU ms")]


def metric(s, m):
    if s is None:
        return None
    if m == "cpu":
        return (s.get("app_cpu") or {}).get("cores")
    return s.get(m)


def cmd_report(a):
    root = Path(a.root)
    runs = []
    for d in sorted(root.iterdir()):
        if d.is_dir() and (d / "result.json").exists():
            runs.append((d.name, json.loads((d / "result.json").read_text(encoding="utf-8"))))
    by = {c: [(n, r) for n, r in runs if r["cond"] == c] for c in COND_ORDER}
    L = ["# 결과 요약 (analyze_idle.py report)", "", "## 회차", "",
         "| 회차 | 조건 | 옵션 확인 | 조건 확인 | 긁기 | 바깥 호출 | 꺼짐 |", "|---|---|---|---|---|---|---|"]
    for n, r in runs:
        L.append(f"| {n} | {r['cond']} | {r['verify_ok']} | {r['app_env_ok']} | {r['prom_app_interval']} | {r['egress_attempts']} |"
                 f" {r['crash_seg'] or '없음'} |")
    L += ["", "## M1 Full GC 뒤 남은 힙과 개수(히스토그램)", "",
          "| 회차 | 조건 | idle MiB | rest1 MiB | rest2 MiB | 처리기 rest1·rest2 | CachedQuery rest1·rest2 | PgConnection | S2 after MiB·처리기 |", "|---|---|---|---|---|---|---|---|---|"]
    for n, r in runs:
        if r["kind"] == "s2":
            L.append(f"| {n} | {r['cond']} | {histo(r, 'idle')} | | | | | | {histo(r, 'after')}·{histo(r, 'after', 'http11_processor')} |")
            continue
        L.append(f"| {n} | {r['cond']} | {histo(r, 'idle')} | {histo(r, 'rest1')} | {histo(r, 'rest2')} |"
                 f" {histo(r, 'rest1', 'http11_processor')}·{histo(r, 'rest2', 'http11_processor')} |"
                 f" {histo(r, 'rest1', 'cached_query')}·{histo(r, 'rest2', 'cached_query')} | {histo(r, 'rest1', 'pg_connection')} | |")
    L += ["", "| 조건 | 회차 수 | rest1 중앙값 MiB | rest1 폭 | rest2 중앙값 | rest2 폭 | idle 중앙값 |", "|---|---|---|---|---|---|---|"]
    for c in COND_ORDER:
        rs = [r for _, r in by[c] if r["kind"] == "m"]
        if not rs:
            continue
        r1 = [histo(r, "rest1") for r in rs]
        r2 = [histo(r, "rest2") for r in rs]
        L.append(f"| {COND_NAME[c]} | {len(rs)} | {med(r1)} | {rng(r1)} | {med(r2)} | {rng(r2)} | {med([histo(r, 'idle') for r in rs])} |")
    L += ["", "## M2·S1 구간별 값(회차마다)", ""]
    for name, users, title in SEGS + [("s2", 200, "S2 200명")]:
        L += [f"### {title}", "", "| 회차 | 조건 | 요청 | p50 | p95 | 503 % | 시간 초과 | 빠른 0 | Full GC | Young | GC 멈춤 % | 앱 CPU | 요청당 CPU ms | 꺼짐 |",
              "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
        for n, r in runs:
            if (r["kind"] == "s2") != (name == "s2"):
                continue
            s = seg(r, name, users)
            if s is None:
                L.append(f"| {n} | {r['cond']} | 꺼진 뒤 또는 없음 | | | | | | | | | | | |")
                continue
            L.append(f"| {n} | {r['cond']} | {s['n']} | {s['p50']} | {s['p95']} | {s['r503_pct']} | {s['timeout']} | {s['fast_zero']} | {s['full']} |"
                     f" {s['young']} | {s['gc_pause_pct']} | {metric(s, 'cpu')} | {s['cpu_ms_per_req']} | {'꺼짐' if s['crashed_in'] else ''} |")
        L.append("")
    L += ["## 조건별 중앙값(회차 폭)", "", "| 구간 | 값 | " + " | ".join(COND_NAME[c] for c in COND_ORDER) + " |", "|---|---|" + "---|" * len(COND_ORDER)]
    for name, users, title in SEGS + [("s2", 200, "S2 200명")]:
        for m, mt in METRICS:
            cells = []
            for c in COND_ORDER:
                vals = [metric(seg(r, name, users), m) for _, r in by[c] if (r["kind"] == "s2") == (name == "s2")]
                vals = [x for x in vals if x is not None]
                if not vals:
                    cells.append("")
                elif len(vals) == 1:
                    cells.append(f"{vals[0]:g}")
                else:
                    lo, hi = rng(vals)
                    cells.append(f"{med(vals):g} ({lo:g}~{hi:g})")
            L.append(f"| {title} | {mt} | " + " | ".join(cells) + " |")
    L.append("")
    # 판정(README 3절)
    base = [r for _, r in by["base"] if r["kind"] == "m"]
    both = [r for _, r in by["both"] if r["kind"] == "m"]
    s2b = [r for _, r in by["base"] if r["kind"] == "s2"]
    s2a = [r for _, r in by["both"] if r["kind"] == "s2"]
    L += ["## 판정 (README 3절)", ""]
    v = {}
    b1 = [histo(r, "rest1") for r in base if histo(r, "rest1") is not None]
    a1 = [histo(r, "rest1") for r in both if histo(r, "rest1") is not None]
    if b1 and a1:
        drop = statistics.median(b1) - statistics.median(a1)
        v["A"] = drop >= 8 and max(a1) < min(b1)
        procs = [histo(r, lb, "http11_processor") for r in both for lb in ("rest1", "rest2") if histo(r, lb) is not None]
        v["A2"] = all(p is not None and p <= 32 for p in procs)
        L.append(f"- A 남은 힙(rest1): 지금 값 중앙값 {statistics.median(b1):.1f}, 줄임 {statistics.median(a1):.1f}, 차이 {drop:.1f}MiB,"
                 f" 줄임 최대 {max(a1):.1f} < 지금 값 최소 {min(b1):.1f}: {'통과' if v['A'] else '못 함'}")
        L.append(f"- A2 줄임 쪽 처리기 개수 32 이하(rest1·rest2): {procs} {'통과' if v['A2'] else '못 함'}")
    worse = []
    for name, users, title in SEGS:
        for m, mt in METRICS:
            bv = [metric(seg(r, name, users), m) for r in base]
            av = [metric(seg(r, name, users), m) for r in both]
            bv = [x for x in bv if x is not None]
            av = [x for x in av if x is not None]
            if not bv or not av:
                continue
            if statistics.median(av) > max(bv):
                worse.append(f"{title} {mt}: 줄임 중앙값 {statistics.median(av):.2f} > 지금 값 최대 {max(bv):.2f}")
    v["B"] = not worse
    L.append(f"- B 회차 폭을 넘어 나빠진 값: {'없음(통과)' if not worse else '; '.join(worse)}")
    cb = sum(1 for r in s2b if r["crashed"])
    ca = sum(1 for r in s2a if r["crashed"])
    v["C"] = ca <= cb
    L.append(f"- C S2 꺼진 회차: 지금 값 {cb}/{len(s2b)}, 줄임 {ca}/{len(s2a)}: {'통과' if v['C'] else '못 함'}"
             f" (M 회차 꺼짐: 지금 값 {sum(1 for r in base if r['crashed'])}/{len(base)}, 줄임 {sum(1 for r in both if r['crashed'])}/{len(both)})")
    valid = all(r["verify_ok"] and r["app_env_ok"] and r["prom_app_interval"] == "15s" and r["egress_attempts"] == 0 for _, r in runs)
    v["valid"] = valid and min(len(base), len(both), len(s2b), len(s2a)) >= 4
    L.append(f"- 유효(옵션·조건·긁기·바깥 호출 0, 전후 각 4회 이상): {v['valid']}")
    adopt = all(v.get(k) for k in ("A", "A2", "B", "C", "valid"))
    L.append(f"- **넣음 여부: {'넣는다' if adopt else '넣지 않는다(지금 값 유지)'}**")
    Path(a.out).write_text("\n".join(L) + "\n", encoding="utf-8")
    print("\n".join(L[-8:]))


def cmd_export(a):
    src, dst = Path(a.dir), Path(a.to)
    dst.mkdir(parents=True, exist_ok=True)
    for name in ["meta.json", "result.json", "histos.jsonl", "cpu.jsonl", "health.jsonl", "rss.jsonl", "app-env.json", "vm-flags.txt", "CRASH.txt"]:
        p = src / name
        if p.exists():
            (dst / name).write_text(scrub(p.read_text(encoding="utf-8", errors="replace")), encoding="utf-8")
    for p in sorted(src.glob("requests-*.csv.gz")) + sorted(src.glob("k6-dropped-*.txt")):
        shutil.copyfile(p, dst / p.name)
    (dst / "histo").mkdir(exist_ok=True)
    for p in sorted((src / "histo").glob("histo-*.txt")):
        with gzip.open(dst / "histo" / (p.name + ".gz"), "wt", encoding="utf-8") as f:
            f.write(p.read_text(encoding="utf-8"))
    for p in gc_files(src):
        with open(p, "rb") as f, gzip.open(dst / (re.sub(r"\.gz$", "", p.name) + ".gz"), "wb") as g:
            data = f.read()
            g.write(gzip.decompress(data) if p.suffix == ".gz" else data)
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
    e = sub.add_parser("export")
    e.add_argument("--dir", required=True)
    e.add_argument("--to", required=True)
    a = p.parse_args()
    {"run": cmd_run, "report": cmd_report, "export": cmd_export}[a.cmd](a)


if __name__ == "__main__":
    main()
