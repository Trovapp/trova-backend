"""부하 때 이어지는 Full GC 줄이기(#730) 분석. 표준 라이브러리만.

  python analyze_gc.py run --dir <회차 폴더>                  회차 하나: k6 점 → requests.csv.gz(점 파일은 지움), GC 로그·RSS를 단계별로 → result.json
  python analyze_gc.py report --root <폴더> [--root ...] --out <summary.md>   조건별 표와 판정(README 3절 기준 그대로)
  python analyze_gc.py prod --gc <gc.log 또는 .gz> [--from <ISO> --to <ISO>]   운영 GC 기록을 같은 방법으로 셈(모양 비교용)

단계: gc_run.py의 STAGES(사용자:초). 단계마다 오르는 10초 뒤의 유지 구간만 센다. 기준 시각은 첫 요청 시각이다.
요청 표는 SSE 연결(api가 [sse]로 끝남)을 빼고 첫 시도만 센다. p50·p95에는 503 같은 거절의 시간도 들어 있다(운영 측정과 같음).
"""
import argparse
import csv
import gzip
import io
import json
import math
import os
import re
import statistics
import sys
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
ALL = HERE.parents[1] / "2026-12-30-all-features" / "tools"
sys.path.insert(0, str(ALL))
from analyze_features import read_points, pct  # noqa: E402  지난 시험 파서(고치지 않음)

GC_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\]\[gc\s*\] GC\((\d+)\) Pause (Young|Full) \(([^)]*)\) (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms")
HEAP_LINE = re.compile(r"^\[([^\]]+)\].*\[gc,heap\s*\] GC\((\d+)\) (DefNew|Tenured): (\d+)K\((\d+)K\)->(\d+)K\((\d+)K\)")


def epoch(ts):
    ts = ts.strip()
    m = re.match(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(\.\d+)?(Z|[+-]\d\d:?\d\d)?", ts)
    base, frac, tz = m.group(1), (m.group(2) or ".0")[:7], m.group(3) or "Z"
    if tz == "Z":
        tz = "+00:00"
    elif ":" not in tz:
        tz = tz[:3] + ":" + tz[3:]
    return datetime.fromisoformat(base + frac + tz).timestamp()


def open_text(p):
    p = Path(p)
    return gzip.open(p, "rt", encoding="utf-8", errors="replace") if p.suffix == ".gz" else open(p, encoding="utf-8", errors="replace")


def parse_gc(paths):
    """GC 번호마다 {t, kind, cause, ms, before_m, after_m, total_m, young_after_k, old_before_k, old_after_k, old_cap_k}."""
    gcs = {}
    for p in paths:
        with open_text(p) as f:
            for line in f:
                m = GC_LINE.match(line)
                if m:
                    g = gcs.setdefault(int(m.group(2)), {})
                    g.update({"t": epoch(m.group(1)), "kind": m.group(3), "cause": m.group(4), "before_m": int(m.group(5)),
                              "after_m": int(m.group(6)), "total_m": int(m.group(7)), "ms": float(m.group(8))})
                    continue
                m = HEAP_LINE.match(line)
                if m:
                    g = gcs.setdefault(int(m.group(2)), {})
                    if m.group(3) == "DefNew":
                        g.update({"young_before_k": int(m.group(4)), "young_after_k": int(m.group(6)), "young_cap_k": int(m.group(7))})
                    else:
                        g.update({"old_before_k": int(m.group(4)), "old_after_k": int(m.group(6)), "old_cap_k": int(m.group(7))})
    return [dict(n=k, **v) for k, v in sorted(gcs.items()) if "t" in v]


def gc_window(gcs, t0, t1):
    sel = [g for g in gcs if t0 <= g["t"] < t1]
    young = [g for g in sel if g["kind"] == "Young"]
    full = [g for g in sel if g["kind"] == "Full"]
    secs = max(1e-9, t1 - t0)
    fa = [g["old_after_k"] for g in full if "old_after_k" in g]
    fcap = [g["old_cap_k"] for g in full if "old_cap_k" in g]
    yleft = [g["young_after_k"] for g in full if "young_after_k" in g]
    ya = [g["old_after_k"] - g["old_before_k"] for g in young if "old_after_k" in g and "old_before_k" in g]
    return {
        "secs": round(secs, 1), "young": len(young), "full": len(full),
        "pause_pct": round(100 * sum(g["ms"] for g in sel) / 1000 / secs, 1),
        "full_pause_pct": round(100 * sum(g["ms"] for g in full) / 1000 / secs, 1),
        "young_ms_p50": round(pct([g["ms"] for g in young], 50), 1) if young else None,
        "full_ms_p50": round(pct([g["ms"] for g in full], 50), 1) if full else None,
        "full_ms_max": round(max(g["ms"] for g in full), 1) if full else None,
        "old_after_full_mib_p50": round(statistics.median(fa) / 1024, 1) if fa else None,
        "old_cap_mib": round(statistics.median(fcap) / 1024, 1) if fcap else (
            round(max(g.get("old_cap_k", 0) for g in sel) / 1024, 1) if sel else None),
        "young_left_after_full_mib_p50": round(statistics.median(yleft) / 1024, 1) if yleft else None,
        "promoted_per_young_kib_p50": round(statistics.median(ya), 0) if ya else None,
        "young_per_min": round(len(young) * 60 / secs, 1),
    }


def stages_of(spec):
    return [tuple(map(int, s.split(":"))) for s in spec.split(",")]


def windows(t0, spec):
    out, cum = [], 0
    for users, secs in stages_of(spec):
        out.append({"users": users, "ramp_start": t0 + cum, "t0": t0 + cum + 10, "t1": t0 + cum + 10 + secs})
        cum += 10 + secs
    return out


def req_stats(rows):
    vals = [r["ms"] for r in rows]
    n = len(rows)
    c503 = sum(1 for r in rows if r["st"] == 503)
    c5xx = sum(1 for r in rows if r["st"] >= 500 and r["st"] != 503)
    to = sum(1 for r in rows if r["st"] == 0)
    return {"n": n, "p50": pct(vals, 50), "p95": pct(vals, 95), "p99": pct(vals, 99), "c503": c503, "c5xx": c5xx, "timeout": to,
            "r503_pct": round(100 * c503 / n, 2) if n else None}


def load_requests(d):
    csvp = d / "requests.csv.gz"
    if not csvp.exists():
        pts = sorted(d.glob("points-*.json"))
        if not pts:
            raise SystemExit(f"점 파일도 requests.csv.gz도 없음: {d}")
        reqs, _lags, dropped, _an = read_points(pts[0])
        with gzip.open(csvp, "wt", encoding="utf-8", newline="") as f:
            w = csv.writer(f)
            w.writerow(["t", "api", "f", "st", "att", "ms"])
            for r in reqs:
                w.writerow([round(epoch(r["ts"]), 3), r["api"], r["f"], r["st"], r["att"], r["ms"]])
        (d / "k6-dropped.txt").write_text(str(dropped), encoding="utf-8")
        for p in pts:
            p.unlink()
    rows = []
    with gzip.open(csvp, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            rows.append({"t": float(r["t"]), "api": r["api"], "f": r["f"], "st": int(r["st"] or 0), "att": r["att"], "ms": float(r["ms"])})
    return rows


def jsonl(p):
    out = []
    if not Path(p).exists():
        return out
    with open_text(p) as f:
        for line in f:
            try:
                out.append(json.loads(line))
            except ValueError:
                pass
    return out


def rss_window(rss, t0, t1):
    sel = [r for r in rss if t0 <= r["t"] < t1 and isinstance(r.get("VmRSS"), int)]
    nmt = [r for r in rss if t0 <= r["t"] < t1 and "nmt_committed_kb" in r]
    if not sel:
        return {}
    v = [r["VmRSS"] / 1024 for r in sel]
    o = {"rss_p50_mib": round(statistics.median(v), 1), "rss_max_mib": round(max(v), 1)}
    if nmt:
        last = nmt[-1]
        rss_at = min(sel, key=lambda r: abs(r["t"] - last["t"]))["VmRSS"]
        o.update({"heap_committed_mib": round(last["heap_committed_kb"] / 1024, 1), "nmt_mib": round(last["nmt_committed_kb"] / 1024, 1),
                  "off_heap_mib": round((rss_at - last["heap_committed_kb"]) / 1024, 1),
                  "outside_nmt_mib": round((rss_at - last["nmt_committed_kb"]) / 1024, 1)})
    return o


def s1_recovery(reqs, gcs, win50, win_drop):
    """S1: 150 → 75로 내린 순간(오르내리는 10초 시작)부터 10초 묶음 p95가 기준 아래로 내려와 끝까지 머무는 첫 시각.
    기준 = max(50명 단계 p95 x 1.5, 50명 단계 p95 + 200ms). 기준과 판정은 README 3절에 재기 전 고정."""
    base = req_stats([r for r in reqs if win50["t0"] <= r["t"] < win50["t1"]])["p95"] or 0
    thr = max(base * 1.5, base + 200)
    start, end = win_drop["ramp_start"], win_drop["t1"]
    buckets = []
    t = start
    while t < end - 1:
        rows = [r for r in reqs if t <= r["t"] < t + 10]
        buckets.append({"from_s": round(t - start), "p95": req_stats(rows)["p95"] if rows else None, "n": len(rows)})
        t += 10
    rec = None
    for i in range(len(buckets)):
        if all(b["p95"] is not None and b["p95"] <= thr for b in buckets[i:]):
            rec = buckets[i]["from_s"]
            break
    last60 = gc_window(gcs, end - 60, end)
    return {"base_p95_50": base, "threshold_ms": thr, "recovered_s": rec, "buckets": buckets, "full_last60": last60["full"],
            "young_last60": last60["young"], "pass": rec is not None and rec <= 60 and last60["full"] <= 2}


def cmd_run(a):
    d = Path(a.dir).resolve()
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    reqs_all = load_requests(d)
    reqs = [r for r in reqs_all if not r["api"].endswith("[sse]") and str(r["att"]) == "1"]
    if not reqs:
        raise SystemExit("요청 없음")
    t0 = min(r["t"] for r in reqs_all)
    spec = meta.get("stages")
    gcs = parse_gc(sorted((d / "server" / "evidence").glob("gc.log*")))
    rss = jsonl(d / "rss.jsonl")
    res = {"cond": meta["cond"], "app_cpus": meta["app_cpus"], "t0": t0, "stages": [], "app_after": meta.get("app_after"),
           "aborted": meta.get("aborted"), "egress_attempts": meta.get("egress_attempts"), "verify": meta.get("verify")}
    wins = windows(t0, spec)
    # 중단(health 5초 간격 3번 잇달아 실패, 지난 시험과 같은 규칙)이 있으면 그 단계는 중단 시각까지만 센다.
    abort_t = None
    if (d / "ABORT.txt").exists():
        abort_t = float((d / "ABORT.txt").read_text(encoding="utf-8").split()[0])
        hit = next((w for w in wins if w["ramp_start"] <= abort_t < w["t1"]), None)
        res["abort"] = {"users": hit["users"] if hit else None, "from_ramp_s": round(abort_t - hit["ramp_start"], 1) if hit else None,
                        "from_t0_s": round(abort_t - t0, 1)}
        for w in wins:
            if w["t1"] > abort_t:
                w["t1"] = max(w["t0"], abort_t)
    # 앱이 꺼진 회차(종료 코드가 0이 아님, 힙 부족이면 3): 꺼진 시각 = 마지막 GC 기록 시각. 그 뒤 요청은 연결 거절(상태 0, 수 ms)이라
    # 빠른 응답처럼 섞이지 않게 모든 구간을 꺼진 시각에서 끊는다(수정 요청 2026-12-31).
    app_after = meta.get("app_after") or {}
    crash_t = None
    if app_after and (not app_after.get("running", True)) and str(app_after.get("exit_code")) != "0":
        crash_t = gcs[-1]["t"] if gcs else None
        if (d / "CRASH.txt").exists():
            ct = float((d / "CRASH.txt").read_text(encoding="utf-8").split()[0])
            crash_t = min(crash_t, ct) if crash_t else ct
    if crash_t:
        hit = next((w for w in windows(t0, spec) if w["ramp_start"] <= crash_t < w["t1"]), None)
        res["crash"] = {"exit_code": app_after.get("exit_code"), "users": hit["users"] if hit else None,
                        "from_ramp_s": round(crash_t - hit["ramp_start"], 1) if hit else None, "from_t0_s": round(crash_t - t0, 1),
                        "after_abort": bool(abort_t and abort_t <= crash_t)}
        for w in wins:
            if w["t1"] > crash_t:
                w["t1"] = max(w["t0"], crash_t)
    for w in wins:
        rows = [r for r in reqs if w["t0"] <= r["t"] < w["t1"]]
        res["stages"].append({"users": w["users"], "t0": w["t0"], "t1": w["t1"], "req": req_stats(rows), "gc": gc_window(gcs, w["t0"], w["t1"]),
                              "mem": rss_window(rss, w["t0"], w["t1"])})
    idle = rss_window(rss, t0 - 60, t0)
    res["idle_mem"] = idle
    res["whole"] = {"req": req_stats(reqs), "gc": gc_window(gcs, t0, wins[-1]["t1"]), "rss_max_mib": max(
        (r["VmRSS"] / 1024 for r in rss if isinstance(r.get("VmRSS"), int)), default=None)}
    by_users = {w["users"]: w for w in wins}
    if 50 in by_users and 75 in by_users:
        orig75 = windows(t0, spec)[[w["users"] for w in wins].index(75)]
        s1 = s1_recovery(reqs, gcs, by_users[50], orig75)
        # 75명 단계가 끝나기 전에 앱이 꺼졌거나 부하가 멈췄으면 회복을 볼 수 없다: 통과로 적지 않는다.
        cut = min([x for x in (crash_t, abort_t) if x] or [None]) if (crash_t or abort_t) else None
        if cut and cut < orig75["t1"]:
            s1["pass"] = False
            s1["not_judged"] = "앱 꺼짐" if crash_t and crash_t <= (abort_t or crash_t) else "부하 멈춤"
        res["s1"] = s1
    (d / "result.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"{d.name} {meta['cond']} cpu {meta['app_cpus']}")
    for s in res["stages"]:
        g, q, m = s["gc"], s["req"], s["mem"]
        print(f"  {s['users']:>3}명 Young {g['young']:>4} Full {g['full']:>4} 멈춤 {g['pause_pct']:>5}% Full중앙 {g['full_ms_p50']}ms "
              f"Full뒤Old {g['old_after_full_mib_p50']}/{g['old_cap_mib']}MiB | p50 {q['p50']} p95 {q['p95']} 503 {q['r503_pct']}% "
              f"5xx {q['c5xx']} 응답없음 {q['timeout']} | RSS {m.get('rss_p50_mib')} 힙밖 {m.get('off_heap_mib')}")
    if "s1" in res:
        print(f"  S1 회복 {res['s1']['recovered_s']}초(기준 {res['s1']['threshold_ms']:.0f}ms) 마지막60초 Full {res['s1']['full_last60']} "
              f"{'통과' if res['s1']['pass'] else '실패'}")


# ---------- 조건별 표 ----------

def fmt(v, nd=0):
    if v is None:
        return "-"
    return f"{v:,.{nd}f}"


def lst(vals, nd=0):
    return ", ".join(fmt(v, nd) for v in vals)


def cmd_report(a):
    runs = []
    for root in a.root:
        for p in sorted(Path(root).glob("*/result.json")):
            r = json.loads(p.read_text(encoding="utf-8"))
            r["name"] = p.parent.name
            runs.append(r)
    conds = []
    for r in runs:
        if r["cond"] not in conds:
            conds.append(r["cond"])
    order = [c for c in ("y48", "y32", "y24", "y16", "x24", "h160") if c in conds]
    by = {c: [r for r in runs if r["cond"] == c] for c in order}
    lines = [f"# 결과 표 ({datetime.now():%Y-%m-%d %H:%M}, analyze_gc.py report)", "",
             "회차 값은 회차 이름 순서(쉼표로 나눔). 단계는 오르는 10초 뒤 유지 구간만 센다.", ""]

    def stage(r, u):
        return next((s for s in r["stages"] if s["users"] == u), None)

    for u in (50, 100, 150, 75, 200):
        lines += [f"## {u}명" + (" (S1: 150명 뒤 내림)" if u == 75 else " (S2)" if u == 200 else ""), "",
                  "| 조건 | 회차 | Young | Full | 멈춘 시간 % | Full 한 번 중앙값 ms | Full 뒤 Old / Old 칸 MiB | Full 뒤 Eden에 남음 MiB | p50 ms | p95 ms | 503 % | 5xx | 응답 없음 | RSS 중앙값 MiB | 힙 밖 MiB |",
                  "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
        for c in order:
            ss = [(r["name"], stage(r, u)) for r in by[c]]
            ss = [(n, s) for n, s in ss if s]
            if not ss:
                continue
            g = [s["gc"] for _, s in ss]
            q = [s["req"] for _, s in ss]
            m = [s["mem"] for _, s in ss]
            lines.append(
                f"| {c} | {len(ss)} | {lst([x['young'] for x in g])} | {lst([x['full'] for x in g])} | {lst([x['pause_pct'] for x in g], 1)} | "
                f"{lst([x['full_ms_p50'] for x in g])} | {lst([x['old_after_full_mib_p50'] for x in g], 1)} / {fmt(g[0]['old_cap_mib'], 1)} | "
                f"{lst([x['young_left_after_full_mib_p50'] for x in g], 1)} | {lst([x['p50'] for x in q])} | {lst([x['p95'] for x in q])} | "
                f"{lst([x['r503_pct'] for x in q], 1)} | {lst([x['c5xx'] for x in q])} | {lst([x['timeout'] for x in q])} | "
                f"{lst([x.get('rss_p50_mib') for x in m])} | {lst([x.get('off_heap_mib') for x in m])} |")
        lines.append("")
    lines += ["## 쉼과 회차 전체", "", "| 조건 | 회차 | 쉼 RSS MiB | 회차 최대 RSS MiB | 힙 밖(150명) MiB | NMT 밖(150명) MiB | 앱 꺼짐 | 중단 | 바깥 호출 |",
              "|---|---|---|---|---|---|---|---|---|"]
    for c in order:
        rs = by[c]
        s150 = [stage(r, 150)["mem"] if stage(r, 150) else {} for r in rs]
        lines.append(f"| {c} | {lst([0] * 0) or ', '.join(r['name'] for r in rs)} | {lst([r['idle_mem'].get('rss_p50_mib') for r in rs])} | "
                     f"{lst([r['whole'].get('rss_max_mib') for r in rs])} | {lst([m.get('off_heap_mib') for m in s150])} | "
                     f"{lst([m.get('outside_nmt_mib') for m in s150])} | "
                     f"{', '.join('예' if not (r.get('app_after') or {}).get('running', True) else '아니오' for r in rs)} | "
                     f"{', '.join('예' if r.get('aborted') else '아니오' for r in rs)} | {lst([r.get('egress_attempts') for r in rs])} |")
    lines += ["", "## 앱이 꺼진 회차 (힙 부족 종료 등)", "", "| 조건 | 꺼진 회차 수 | 꺼진 단계와 단계 시작부터 초 | 중단 규칙이 먼저 걸림 |", "|---|---|---|---|"]
    for c in order:
        rs = by[c]
        cr = [r for r in rs if r.get("crash")]
        lines.append(f"| {c} | {len(cr)} / {len(rs)} | {', '.join(str(r['crash']['users']) + '명 ' + fmt(r['crash']['from_ramp_s']) + '초' for r in cr) or '-'} | "
                     f"{', '.join('예' if r['crash']['after_abort'] else '아니오' for r in cr) or '-'} |")
    lines += ["", "## S2(200명): health가 멈출 때까지", "",
              "지난 시험과 같은 중단 규칙(health 5초 간격 3번 잇달아 실패)으로 k6가 멈췄다. 200명 단계가 오르기 시작한 뒤 멈출 때까지의 초와, 끝난 뒤 앱 상태.", "",
              "| 조건 | 중단된 단계 | 오르기 시작부터 중단까지 초 | 끝난 뒤 앱 실행 중 | OOM | 재시작 |", "|---|---|---|---|---|---|"]
    for c in order:
        rs = by[c]
        lines.append(f"| {c} | {', '.join(str((r.get('abort') or {}).get('users') or '없음') for r in rs)} | "
                     f"{lst([(r.get('abort') or {}).get('from_ramp_s') for r in rs], 0)} | "
                     f"{', '.join('예' if (r.get('app_after') or {}).get('running') else '아니오' for r in rs)} | "
                     f"{', '.join(str((r.get('app_after') or {}).get('oom_killed')) for r in rs)} | "
                     f"{', '.join(str((r.get('app_after') or {}).get('restarts')) for r in rs)} |")
    lines += ["", "## Young을 줄인 대가와 남는 객체", "",
              "Young GC 분당 횟수와 Young GC 한 번에 Old로 넘어간 양(중앙값, KiB). 남는 객체가 Old보다 커지는 사용자 수 = Full 뒤 Old 중앙값이 Old 칸의 98% 이상인 첫 단계(50·100·150·200명 순서).", "",
              "| 조건 | Young/분 50·100·150명 | Old로 넘어간 양 KiB 50·100·150명 | 남는 객체가 Old보다 커지는 사용자 수 |", "|---|---|---|---|"]
    for c in order:
        cells_y, cells_p, cells_f = [], [], []
        for r in by[c]:
            cells_y.append("/".join(fmt(stage(r, u)["gc"]["young_per_min"], 1) if stage(r, u) else "-" for u in (50, 100, 150)))
            cells_p.append("/".join(fmt(stage(r, u)["gc"]["promoted_per_young_kib_p50"]) if stage(r, u) else "-" for u in (50, 100, 150)))
            first = next((u for u in (50, 100, 150, 200) if stage(r, u) and stage(r, u)["gc"]["old_after_full_mib_p50"] is not None
                          and stage(r, u)["gc"]["old_cap_mib"] and stage(r, u)["gc"]["old_after_full_mib_p50"] >= 0.98 * stage(r, u)["gc"]["old_cap_mib"]), None)
            cells_f.append(f"{first}명" if first else "200명까지 없음")
        lines.append(f"| {c} | {', '.join(cells_y)} | {', '.join(cells_p)} | {', '.join(cells_f)} |")
    lines += ["", "## S1 회복(150 → 75명)", "", "| 조건 | 회복까지 초 | 기준 ms | 마지막 60초 Full | 통과 |", "|---|---|---|---|---|"]
    for c in order:
        rs = [r for r in by[c] if "s1" in r]
        lines.append(f"| {c} | {lst([r['s1']['recovered_s'] for r in rs])} | {lst([r['s1']['threshold_ms'] for r in rs])} | "
                     f"{lst([r['s1']['full_last60'] for r in rs])} | "
                     f"{', '.join(('판정 못 함(' + r['s1']['not_judged'] + ')') if r['s1'].get('not_judged') else ('통과' if r['s1']['pass'] else '실패') for r in rs)} |")
    # 판정(README 3절)
    lines += ["", "## 판정 (README 3절 기준, 재기 전에 고정)", ""]
    base = by.get("y48") or []

    def mean_of(rs, u, f):
        v = [f(stage(r, u)) for r in rs if stage(r, u)]
        v = [x for x in v if x is not None]
        return (statistics.mean(v) if v else None), v

    if base:
        b100, _ = mean_of(base, 100, lambda s: s["gc"]["full"])
        for c in order:
            if c == "y48":
                continue
            f100, _ = mean_of(by[c], 100, lambda s: s["gc"]["full"])
            m1 = f100 is not None and b100 and f100 <= 0.2 * b100
            parts = [f"- **{c}**: M1 100명 Full 평균 {fmt(f100, 1)} / 지금 {fmt(b100, 1)} = {fmt(100 * f100 / b100 if f100 is not None and b100 else None, 0)}% "
                     f"→ {'통과' if m1 else '미달'}"]
            for u in (100, 150):
                bp, bv = mean_of(base, u, lambda s: s["req"]["p95"])
                cp, cv = mean_of(by[c], u, lambda s: s["req"]["p95"])
                if bv and cv:
                    sep = max(cv) < min(bv)
                    parts.append(f"  - M2 {u}명 p95 {lst(cv)} 대 지금 {lst(bv)} → {'회차 폭을 넘어 줄어듦' if sep else '회차 폭 안(가르지 못함)'}")
            br, bv = mean_of(base, 150, lambda s: s["mem"].get("rss_p50_mib"))
            cr, cv = mean_of(by[c], 150, lambda s: s["mem"].get("rss_p50_mib"))
            if bv and cv:
                strict = "모든 회차가 지금의 최대보다 큼(늘었음)" if min(cv) > max(bv) else "회차 폭 안"
                parts.append(f"  - RSS(150명 중앙값) {lst(cv, 1)} 대 지금 {lst(bv, 1)} → 처음 기준(지금 최대 + 5MiB 이하) "
                             f"{'안' if max(cv) <= max(bv) + 5 else '넘음'}, 목표(늘지 않음)로 보면 {strict}")
            crashed = [r for r in by[c] if r.get("crash")]
            parts.append(f"  - 앱이 꺼진 회차 {len(crashed)} / {len(by[c])} (이 측정은 health 중단 규칙이 부하를 먼저 끊어 꺼짐을 가렸다. README 11절)")
            lines += parts
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"썼다: {a.out}")


def cmd_prod(a):
    gcs = parse_gc([a.gc])
    t0 = epoch(a.__dict__["from"]) if a.__dict__.get("from") else gcs[0]["t"]
    t1 = epoch(a.to) if a.to else gcs[-1]["t"] + 1
    print(json.dumps(gc_window(gcs, t0, t1), ensure_ascii=False))


def cmd_prior(a):
    """지난 시험(앱 CPU 2, y48) 원본을 같은 방법으로: 맥 요청 기록(requests-*.csv.gz)의 첫 요청을 기준으로 단계를 자르고 그 묶음의 GC 로그를 센다.
    맥과 윈도우 시계 차이는 지난 README 기준 1초 안팎이라 150초 구간 세기에는 영향이 작다."""
    rows = []
    with gzip.open(a.mac_csv, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if r["api"].endswith("[sse]"):
                continue
            rows.append({"t": epoch(r["ts"]), "st": int(r["st"] or 0), "att": r["att"], "ms": float(r["ms"])})
    t0 = min(r["t"] for r in rows)
    reqs = [r for r in rows if str(r["att"]) == "1"]
    gcs = parse_gc(sorted(Path(a.gc_dir).glob("gc.log*")))
    out = []
    for w in windows(t0, a.stages):
        q = req_stats([r for r in reqs if w["t0"] <= r["t"] < w["t1"]])
        g = gc_window(gcs, w["t0"], w["t1"])
        out.append({"users": w["users"], "gc": g, "req": q})
        print(f"{w['users']:>3}명 Young {g['young']} Full {g['full']} 멈춤 {g['pause_pct']}% Full중앙 {g['full_ms_p50']}ms "
              f"Full뒤Old {g['old_after_full_mib_p50']}/{g['old_cap_mib']} Eden남음 {g['young_left_after_full_mib_p50']} | p50 {q['p50']} p95 {q['p95']} 503 {q['r503_pct']}%")
    if a.out:
        Path(a.out).write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--dir", required=True)
    rp = sub.add_parser("report")
    rp.add_argument("--root", action="append", required=True)
    rp.add_argument("--out", required=True)
    pr = sub.add_parser("prod")
    pr.add_argument("--gc", required=True)
    pr.add_argument("--from", default="")
    pr.add_argument("--to", default="")
    pi = sub.add_parser("prior")
    pi.add_argument("--mac-csv", required=True)
    pi.add_argument("--gc-dir", required=True)
    pi.add_argument("--stages", default="50:150,100:150,150:150,200:150")
    pi.add_argument("--out", default="")
    a = p.parse_args()
    {"run": cmd_run, "report": cmd_report, "prod": cmd_prod, "prior": cmd_prior}[a.cmd](a)


if __name__ == "__main__":
    main()
