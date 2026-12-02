"""저장된 원본만 읽어 요약 표·차트를 만든다(네트워크 없음, 표준 라이브러리만, #587).

입력: raw/replica/run-*/(stages.json, meta.json, snapshots.jsonl, docker-stats.jsonl), raw/prod/grafana-7d.json.gz
출력: raw/replica/summary.json·summary.csv·summary.md, img/*.svg와 img/charts.txt(PNG 변환 목록 — run_all.sh가 Chrome으로 PNG를 만든다)
실행: python3 docs/memory-diet/00-baseline/reproduce/report_memdiet.py

차트는 SVG로 직접 그린다. 처음엔 matplotlib를 썼지만 /private/tmp의 venv가 정리돼(__init__.py 없음) import가 깨졌고,
설치 없이 돌려야 해서 바꿨다. 차트 하나가 실패해도 표와 다른 차트는 남긴다.
"""
import csv
import gzip
import html
import json
import math
import traceback
from datetime import datetime, timezone, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RAW = ROOT / "raw"
IMG = ROOT / "img"
IMG.mkdir(exist_ok=True)
KST = timezone(timedelta(hours=9))
BASE_LIMIT_MIB = 659
FONT = "Apple SD Gothic Neo, AppleGothic, Noto Sans KR, sans-serif"
COLORS = ["#4C78A8", "#F58518", "#54A24B", "#E45756", "#72B7B2", "#B279A2", "#9D755D", "#9D9D9D"]

GROUPS = [
    ("힙", ["Java Heap"]),
    ("클래스·메타스페이스", ["Class", "Metaspace", "Shared class space"]),
    ("코드 캐시", ["Code"]),
    ("스레드 스택", ["Thread"]),
    ("GC 자료구조", ["GC", "GCCardSet"]),
    ("JIT 컴파일러", ["Compiler", "Arena Chunk"]),
]


def mib(kb):
    return round(kb / 1024, 1)


def rss_mib(snap):
    try:
        return int(snap.get("status", {}).get("VmRSS", "0 kB").split()[0]) / 1024
    except (ValueError, IndexError):
        return 0.0


def limit_mib(meta):
    v = str(meta.get("app_memory") or f"{BASE_LIMIT_MIB}m").lower().rstrip("m")
    return int(v) if v.isdigit() else BASE_LIMIT_MIB


def grouped(nmt):
    out = {}
    for name, keys in GROUPS:
        out[name] = sum(nmt.get(k, {}).get("committed_kb", 0) for k in keys) / 1024
    total = nmt.get("Total", {}).get("committed_kb", 0) / 1024
    out["기타(심볼·내부·NMT 등)"] = max(0.0, total - sum(out.values()))
    out["_total"] = total
    return out


def first_value(x):
    if isinstance(x, list) and x:
        return x[0]["value"]
    return None


def load_runs():
    runs = []
    for d in sorted((RAW / "replica").glob("run-*")):
        if not (d / "meta.json").exists():
            continue
        meta = json.loads((d / "meta.json").read_text())
        stages = json.loads((d / "stages.json").read_text()) if (d / "stages.json").exists() else []
        snaps = [json.loads(l) for l in (d / "snapshots.jsonl").read_text().splitlines() if l.strip()] if (d / "snapshots.jsonl").exists() else []
        stats = [json.loads(l) for l in (d / "docker-stats.jsonl").read_text().splitlines() if l.strip()] if (d / "docker-stats.jsonl").exists() else []
        label = f"{meta.get('scenario', 'main')}-{meta.get('rep')}"
        runs.append({"rep": label, "dir": d.name, "meta": meta, "stages": stages, "snaps": snaps, "stats": stats})
    order = {"calib-default": 0, "calib-arena2": 1, "main": 2, "bigphoto": 3, "light": 4}
    runs.sort(key=lambda r: (order.get(r["meta"].get("scenario"), 9), r["meta"].get("rep", 0)))
    return runs


def stage_row(rep, s):
    p = s.get("prom", {})
    return {
        "rep": rep, "vus": s["vus"], "requests": s.get("requests"), "rps": round(s.get("rps") or 0, 2),
        "p50_ms": round(s.get("p50_ms") or 0), "p95_ms": round(s.get("p95_ms") or 0), "p99_ms": round(s.get("p99_ms") or 0),
        "ok": s.get("ok"), "c4xx": s.get("c4xx"), "c429": s.get("c429"), "c503": s.get("c503"), "c5xx": s.get("c5xx"),
        "status_500": s.get("status_500"), "timeout": s.get("timeout"), "over_30s": s.get("over_30s"),
        "retry_after_on_429_503": s.get("retry_after"),
        "app_running": s.get("app_running"), "oom_killed": s.get("oom_killed"),
        "container_mem_max_mib": round(s.get("container_mem_max_mib") or 0), "nmt_total_mib": round(s.get("nmt_total_mib") or 0),
        "rss": s.get("rss"), "threads": s.get("threads"), "python_procs": (s.get("python") or {}).get("count"),
        "heap_used_max_mib": round(first_value(p.get("heap_used_max_mib")) or 0),
        "heap_committed_max_mib": round(first_value(p.get("heap_committed_max_mib")) or 0),
        "threads_live_max": first_value(p.get("threads_live_max")),
        "gc_pause_max_ms": round((first_value(p.get("gc_pause_max_s")) or 0) * 1000),
        "gc_pause_total_s": round(first_value(p.get("gc_pause_total_s")) or 0, 2),
        "hikari_pending_max": first_value(p.get("hikari_pending_max")),
        "hikari_timeouts": first_value(p.get("hikari_timeouts")),
        "hikari_acquire_max_ms": round((first_value(p.get("hikari_acquire_max_s")) or 0) * 1000),
        "server_5xx": first_value(p.get("server_5xx")),
        "server_5xx_detail": json.dumps([{**x["labels"], "n": round(x["value"])} for x in p.get("server_5xx_by_uri_exception", []) if isinstance(x, dict)], ensure_ascii=False)
        if isinstance(p.get("server_5xx_by_uri_exception"), list) else "",
        "executor_queued_max": json.dumps({x["labels"].get("name"): x["value"] for x in p.get("executor_queued_max_by_name", [])}, ensure_ascii=False)
        if isinstance(p.get("executor_queued_max_by_name"), list) else "",
    }


def snap_point(s):
    g = grouped(s.get("nmt", {}))
    md = s.get("mem_detail", {})
    rss = rss_mib(s)
    return {k: round(v, 1) for k, v in g.items()} | {
        "rss_mib": round(rss, 1), "rss_minus_nmt_mib": round(rss - g["_total"], 1),
        "threads": s.get("status", {}).get("Threads"), "python": s.get("python"),
        "cgroup_mib": round(s.get("cgroup", {}).get("current", 0) / 1048576, 1), "cgroup_max_events": s.get("cgroup", {}).get("max"),
        "anon_huge_kb": md.get("AnonHugePages"), "maps_lines": md.get("maps_lines"), "cpus_online": md.get("cpus_online"),
        "nproc": md.get("nproc"), "arch": md.get("arch"), "notes": md.get("notes"),
    }


def summarize(runs):
    rows, reps = [], []
    for r in runs:
        rs = [stage_row(r["rep"], s) for s in r["stages"]]
        rows += rs
        clean = [x["vus"] for x in rs if (x["c5xx"] or 0) == 0 and (x["timeout"] or 0) == 0 and x["app_running"]]
        first = lambda pred: next((x["vus"] for x in rs if pred(x)), None)  # noqa: E731
        warm = [s for s in r["stats"] if str(s.get("stage", "")).startswith("warmup") and s.get("mem_bytes")]
        reps.append({
            "rep": r["rep"], "fake_image_kib": r["meta"].get("fake_image_kib"), "app_memory": r["meta"].get("app_memory"),
            "app_extra_env": r["meta"].get("app_extra_env"), "warmup_mix": r["meta"].get("warmup_mix"),
            "stage_mix": r["meta"].get("stage_mix"), "warmup": r["meta"].get("warmup"),
            "warmup_container_mem_max_mib": round(max((s["mem_bytes"] for s in warm), default=0) / 1048576),
            "startup_s_1cpu": r["meta"].get("startup_s_1cpu"), "stopped": r["meta"].get("stopped"),
            "error": r["meta"].get("error"), "max_vus_without_5xx_or_timeout": max(clean) if clean else None,
            "first_5xx_vus": first(lambda x: (x["c5xx"] or 0) > 0), "first_timeout_vus": first(lambda x: (x["timeout"] or 0) > 0),
            "first_503_vus": first(lambda x: (x["c503"] or 0) > 0), "first_429_vus": first(lambda x: (x["c429"] or 0) > 0),
            "first_app_dead_vus": first(lambda x: not x["app_running"]), "final_state": r["meta"].get("final_state"),
            "log_counts": r["meta"].get("log_counts"), "fake_external_calls": r["meta"].get("fake_external_calls"),
            "java_version": r["meta"].get("java_version"), "app_limits": r["meta"].get("app_limits"),
            "nmt": {s["name"]: snap_point(s) for s in r["snaps"]},
        })
    out = RAW / "replica"
    calib = RAW / "replica" / "run-calib-default-1" / "calib-limit.json"
    (out / "summary.json").write_text(json.dumps({"calib_limit": json.loads(calib.read_text()) if calib.exists() else None,
                                                  "reps": reps, "stages": rows}, ensure_ascii=False, indent=1))
    if rows:
        with (out / "summary.csv").open("w", newline="") as f:
            w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
            w.writeheader()
            w.writerows(rows)
    lines = ["## 회차", "", "| 회차 | 상한 | 추가 환경 | 예열 | 단계 | 오류 없이 버틴 최대 VU | 첫 5xx | 첫 응답 없음 | 첫 503 | 첫 429 | 앱 종료 VU | 멈춘 이유 |",
             "|---|---|---|---|---|---:|---:|---:|---:|---:|---:|---|"]
    for x in reps:
        lines.append(f"| {x['rep']} | {x['app_memory']} | {x['app_extra_env'] or '-'} | {x['warmup_mix']} | {x['stage_mix'] or '-'} | "
                     f"{x['max_vus_without_5xx_or_timeout']} | {x['first_5xx_vus']} | {x['first_timeout_vus']} | {x['first_503_vus']} | "
                     f"{x['first_429_vus']} | {x['first_app_dead_vus']} | {x['stopped'] or x['error'] or '모든 단계 완료'} |")
    lines += ["", "## 스냅숏(RSS와 NMT, MiB)", "",
              "| 회차 | 시점 | RSS | NMT 합계 | RSS−NMT(추적 밖) | 힙 | 클래스·메타 | 코드 | 스레드 | GC | JIT | 기타 | cgroup | 상한 닿음 | 스레드 수 | 파이썬 | AnonHuge kB |",
              "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    for x in reps:
        for name, p in x["nmt"].items():
            lines.append(f"| {x['rep']} | {name} | {p['rss_mib']:.0f} | {p['_total']:.0f} | {p['rss_minus_nmt_mib']:.0f} | {p['힙']:.0f} | "
                         f"{p['클래스·메타스페이스']:.0f} | {p['코드 캐시']:.0f} | {p['스레드 스택']:.0f} | {p['GC 자료구조']:.0f} | {p['JIT 컴파일러']:.0f} | "
                         f"{p['기타(심볼·내부·NMT 등)']:.0f} | {p['cgroup_mib']:.0f} | {p['cgroup_max_events']} | {p['threads']} | "
                         f"{(p['python'] or {}).get('count')} | {p['anon_huge_kb']} |")
    lines += ["", "## 단계", "",
              "| 회차 | VU | 요청 | p95 ms | 429 | 503 | 5xx(500) | 응답 없음 | 30초 넘음 | 컨테이너 최대 MiB | NMT 합계 MiB | 스레드 | 힙 최대 MiB | GC 최대 ms | DB 대기 최대 | 앱 |",
              "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"]
    for x in rows:
        lines.append(f"| {x['rep']} | {x['vus']} | {x['requests']} | {x['p95_ms']} | {x['c429']} | {x['c503']} | {x['c5xx']}({x['status_500']}) | "
                     f"{x['timeout']} | {x['over_30s']} | {x['container_mem_max_mib']} | {x['nmt_total_mib']} | {x['threads_live_max']} | "
                     f"{x['heap_used_max_mib']} | {x['gc_pause_max_ms']} | {x['hikari_pending_max']} | {'살아 있음' if x['app_running'] else '종료'} |")
    (out / "summary.md").write_text("\n".join(lines) + "\n")
    return reps, rows


# ---------- SVG 차트(표준 라이브러리) ----------

CHARTS = []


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
        s = " ".join(f"{x:.1f},{y:.1f}" for x, y in pts)
        self.p.append(f'<polyline points="{s}" fill="none" stroke="{color}" stroke-width="{width}"{d}/>')

    def dot(self, x, y, color, r=3.5):
        self.p.append(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="{r}" fill="{color}"/>')

    def rect(self, x, y, w, h, color):
        self.p.append(f'<rect x="{x:.1f}" y="{y:.1f}" width="{max(0, w):.1f}" height="{h:.1f}" fill="{color}"/>')

    def text(self, x, y, s, size=12, anchor="start", color="#222", weight="normal"):
        self.p.append(f'<text x="{x:.1f}" y="{y:.1f}" font-size="{size}" text-anchor="{anchor}" fill="{color}" font-weight="{weight}">{esc(s)}</text>')

    def save(self, name):
        body = "".join(self.p)
        (IMG / f"{name}.svg").write_text(
            f'<svg xmlns="http://www.w3.org/2000/svg" width="{self.w}" height="{self.h}" viewBox="0 0 {self.w} {self.h}" '
            f'font-family="{FONT}"><rect width="100%" height="100%" fill="white"/>{body}</svg>\n')
        CHARTS.append((name, self.w, self.h))


def lin_ticks(lo, hi, n=5):
    span = hi - lo
    if span <= 0:
        return [lo]
    raw = span / n
    mag = 10 ** math.floor(math.log10(raw))
    step = next(m * mag for m in (1, 2, 2.5, 5, 10) if raw <= m * mag)
    t = math.ceil(lo / step) * step
    out = []
    while t <= hi + 1e-9:
        out.append(round(t, 10))
        t += step
    return out


def log_ticks(lo, hi):
    out = []
    for e in range(math.floor(math.log10(lo)), math.ceil(math.log10(hi)) + 1):
        for m in (1, 2, 5):
            v = m * 10 ** e
            if lo <= v <= hi:
                out.append(v)
    return out


def fmt_num(v):
    return f"{v:g}" if abs(v) < 10000 else f"{v:.0f}"


def panel(svg, x, y, w, h, title, series, xlog=False, ylog=False, xlabel="", hlines=(), xfmt=fmt_num, ymin=None, vmarks=()):
    """series: [{label, color, xs, ys, dash, dots}], hlines: [(y, 글, 색)], vmarks: [(x, 글)]"""
    L, R, T, B = 62, 14, 30, 40
    svg.text(x + 4, y + 16, title, size=14, weight="bold")
    pts_all = [(a, b) for s in series for a, b in zip(s["xs"], s["ys"]) if a is not None and b is not None
               and (not xlog or a > 0) and (not ylog or b > 0)]
    legend_rows = max(1, math.ceil(len(series) / 3))
    T += 16 * legend_rows
    px0, py0, pw, ph = x + L, y + T, w - L - R, h - T - B
    svg.line(px0, py0 + ph, px0 + pw, py0 + ph, "#666")
    svg.line(px0, py0, px0, py0 + ph, "#666")
    for i, s in enumerate(series):
        lx, ly = x + 10 + (i % 3) * (w - 20) / 3, y + 34 + (i // 3) * 16
        svg.line(lx, ly - 4, lx + 18, ly - 4, s["color"], 3, s.get("dash"))
        svg.text(lx + 22, ly, s["label"], size=11)
    if not pts_all:
        svg.text(px0 + pw / 2, py0 + ph / 2, "자료 없음", size=13, anchor="middle", color="#888")
        return
    xs = [a for a, _ in pts_all]
    ys = [b for _, b in pts_all] + [v for v, _, _ in hlines]
    x0, x1 = min(xs), max(xs)
    if x0 == x1:
        x0, x1 = (x0 / 2, x1 * 2) if xlog else (x0 - 1, x1 + 1)
    y0 = min(ys) if ymin is None else ymin
    y1 = max(ys)
    if ylog:
        y0 = max(min(b for b in ys if b > 0) / 1.5, 1e-3)
        y1 *= 1.5
    else:
        y1 = y1 + (y1 - y0) * 0.08 + (1 if y1 == y0 else 0)

    def fx(v):
        if xlog:
            return px0 + pw * (math.log10(v) - math.log10(x0)) / (math.log10(x1) - math.log10(x0))
        return px0 + pw * (v - x0) / (x1 - x0)

    def fy(v):
        if ylog:
            v = max(v, y0)
            return py0 + ph - ph * (math.log10(v) - math.log10(y0)) / (math.log10(y1) - math.log10(y0))
        return py0 + ph - ph * (v - y0) / (y1 - y0)

    for t in (log_ticks(y0, y1) if ylog else lin_ticks(y0, y1)):
        svg.line(px0, fy(t), px0 + pw, fy(t), "#eee")
        svg.text(px0 - 6, fy(t) + 4, fmt_num(t), size=11, anchor="end", color="#555")
    for t in (log_ticks(x0, x1) if xlog else lin_ticks(x0, x1, 6)):
        svg.line(fx(t), py0 + ph, fx(t), py0 + ph + 4, "#666")
        svg.text(fx(t), py0 + ph + 17, xfmt(t), size=11, anchor="middle", color="#555")
    if xlabel:
        svg.text(px0 + pw / 2, y + h - 4, xlabel, size=12, anchor="middle", color="#333")
    for v, label, color in hlines:
        svg.line(px0, fy(v), px0 + pw, fy(v), color, 1.5, "6,3")
        svg.text(px0 + pw - 4, fy(v) - 4, label, size=11, anchor="end", color=color)
    for v, label in vmarks:
        if x0 <= v <= x1:
            svg.line(fx(v), py0, fx(v), py0 + ph, "#ccc", 1, "2,3")
            svg.text(fx(v) + 2, py0 + 12, label, size=10, color="#777")
    for s in series:
        pts = [(fx(a), fy(b)) for a, b in zip(s["xs"], s["ys"]) if a is not None and b is not None
               and (not xlog or a > 0) and (not ylog or b > 0)]
        svg.poly(pts, s["color"], 2, s.get("dash"))
        if s.get("dots", True):
            for px, py in pts:
                svg.dot(px, py, s["color"])


def chart_stages(runs):
    runs = [r for r in runs if r["stages"]]
    if not runs:
        return
    svg = Svg(1800, 520)
    p95, err, mem, hl = [], [], [], []
    for i, r in enumerate(runs):
        c = COLORS[i % len(COLORS)]
        st = r["stages"]
        v = [s["vus"] for s in st]
        tot = [max(1, s.get("requests") or 0) for s in st]
        p95.append({"label": r["rep"], "color": c, "xs": v, "ys": [(s.get("p95_ms") or 0) / 1000 for s in st]})
        err.append({"label": f"{r['rep']} 5xx+응답 없음", "color": c, "xs": v,
                    "ys": [100 * ((s.get("c5xx") or 0) + (s.get("timeout") or 0)) / t for s, t in zip(st, tot)]})
        err.append({"label": f"{r['rep']} 429+503", "color": c, "dash": "6,4", "xs": v,
                    "ys": [100 * ((s.get("c429") or 0) + (s.get("c503") or 0)) / t for s, t in zip(st, tot)]})
        mem.append({"label": f"{r['rep']} 컨테이너 최대", "color": c, "xs": v, "ys": [s.get("container_mem_max_mib") or None for s in st]})
        mem.append({"label": f"{r['rep']} NMT", "color": c, "dash": "2,3", "xs": v, "ys": [s.get("nmt_total_mib") or None for s in st]})
        lim = limit_mib(r["meta"])
        if all(lim != x for x, _, _ in hl):
            hl.append((lim, f"상한 {lim}MiB", "#000"))
    panel(svg, 0, 0, 600, 520, "응답 p95(초, 로그)", p95, xlog=True, ylog=True, xlabel="동시 사용자(VU)")
    panel(svg, 600, 0, 600, 520, "오류 비율(%) — 실선 5xx·응답 없음, 점선 정상 거절", err, xlog=True, xlabel="동시 사용자(VU)", ymin=0)
    panel(svg, 1200, 0, 600, 520, "메모리(MiB)", mem, xlog=True, xlabel="동시 사용자(VU)", hlines=hl)
    svg.save("replica-stages")


def chart_nmt(runs):
    rows = []
    for r in runs:
        names = ["00-startup", "01-warm-idle"] if r["meta"].get("calibrate") else None
        for s in r["snaps"]:
            if names is None or s["name"] in names:
                rows.append((f"{r['rep']} · {s['name']}", s))
        if not r["meta"].get("calibrate") and r["snaps"]:
            break_after_main = r["meta"].get("scenario") == "main"
            if break_after_main:
                break
    if not rows:
        return
    keys = [g for g, _ in GROUPS] + ["기타(심볼·내부·NMT 등)", "NMT 밖(RSS−NMT: malloc 아레나 등)"]
    data = []
    for label, s in rows:
        g = grouped(s.get("nmt", {}))
        vals = [g[k] for k in keys[:-1]] + [max(0.0, rss_mib(s) - g["_total"])]
        data.append((label, vals, rss_mib(s), s.get("cgroup", {}).get("current", 0) / 1048576))
    W, LW, top, rh = 1500, 330, 70, 30
    H = top + rh * len(data) + 60
    svg = Svg(W, H)
    svg.text(10, 22, "JVM 영역별 메모리(NMT committed)와 RSS(MiB) — 막대 끝 = RSS, ◆ = 컨테이너 cgroup", size=15, weight="bold")
    for i, k in enumerate(keys):
        lx = 10 + (i % 4) * 300
        ly = 42 + (i // 4) * 16
        svg.rect(lx, ly - 9, 14, 10, COLORS[i % len(COLORS)])
        svg.text(lx + 18, ly, k, size=11)
    top += 6
    xmax = max(max(sum(v), cg) for _, v, _, cg in data) * 1.08
    pw = W - LW - 30

    def fx(v):
        return LW + pw * v / xmax

    for t in lin_ticks(0, xmax, 8):
        svg.line(fx(t), top, fx(t), top + rh * len(data), "#eee")
        svg.text(fx(t), top + rh * len(data) + 16, fmt_num(t), size=11, anchor="middle", color="#555")
    for j, (label, vals, rss, cg) in enumerate(data):
        y = top + j * rh + 4
        svg.text(LW - 8, y + 16, label, size=12, anchor="end")
        acc = 0.0
        for i, v in enumerate(vals):
            svg.rect(fx(acc), y, fx(acc + v) - fx(acc), rh - 8, COLORS[i % len(COLORS)])
            acc += v
        svg.text(fx(acc) + 6, y + 16, f"{rss:.0f}", size=11)
        if cg:
            svg.text(fx(cg), y + 17, "◆", size=12, anchor="middle", color="#000")
    svg.save("replica-nmt")


def chart_timeline(runs):
    runs = [r for r in runs if any(s.get("mem_bytes") for s in r["stats"])]
    if not runs:
        return
    svg = Svg(1600, 560)
    series, hl, marks = [], [], []
    for i, r in enumerate(runs):
        st = [s for s in r["stats"] if s.get("mem_bytes")]
        t0 = st[0]["t"]
        series.append({"label": r["rep"], "color": COLORS[i % len(COLORS)], "dots": False,
                       "xs": [(s["t"] - t0) / 60 for s in st], "ys": [s["mem_bytes"] / 1048576 for s in st]})
        lim = limit_mib(r["meta"])
        if all(lim != x for x, _, _ in hl):
            hl.append((lim, f"상한 {lim}MiB", "#000"))
        if r["meta"].get("scenario") == "main" and not marks:
            prev = None
            for s in st:
                stage = str(s.get("stage"))
                if stage != prev and not stage.startswith("cooldown"):
                    marks.append(((s["t"] - t0) / 60, stage.replace(f"main-rep{r['meta'].get('rep')}-", "")))
                prev = stage
    panel(svg, 0, 0, 1600, 560, "복제 앱 컨테이너 메모리(java + 분석 파이썬, docker stats 5초) — 세로선은 main 첫 회차의 구간",
          series, xlabel="회차 시작 뒤 분", hlines=hl, ymin=0, vmarks=marks)
    svg.save("replica-memory-timeline")


def chart_prod():
    path = RAW / "prod" / "grafana-7d.json.gz"
    if not path.exists():
        return
    with gzip.open(path, "rt", encoding="utf-8") as f:
        rng = json.load(f)["range"]

    def series(name, label, color):
        v = rng.get(name)
        if not isinstance(v, list) or not v:
            return {"label": label, "color": color, "xs": [], "ys": [], "dots": False}
        xs, ys = [], []
        for t, y in v:
            try:
                xs.append(float(t))
                ys.append(float(y))
            except (TypeError, ValueError):
                continue
        return {"label": label, "color": color, "xs": xs, "ys": ys, "dots": False}

    def day(t):
        return datetime.fromtimestamp(t, KST).strftime("%m-%d %H시")

    panels = [
        ("힙 사용률(%)", [("heap_used_pct", "힙 사용 %")]),
        ("메모리(MiB)", [("rss_mib", "java RSS"), ("mem_available_mib", "서버 여유"), ("swap_used_mib", "스왑 사용"), ("metaspace_committed_mib", "메타스페이스")]),
        ("GC 멈춤 최대(초, 15분 창)", [("gc_pause_max_s", "GC 최대")]),
        ("응답 p95(초, SSE 제외)", [("p95_s", "p95")]),
        ("15분당 응답 수", [("5xx_15m", "5xx"), ("429_15m", "429")]),
        ("스레드·DB 연결", [("threads_live", "live 스레드"), ("hikari_active_max", "DB 사용 중"), ("hikari_pending_max", "DB 대기")]),
        ("외부 헬스 체크(probe_success)", [("probe_success", "최소")]),
        ("CPU steal(%)", [("cpu_steal_pct", "steal")]),
    ]
    W, PH = 1700, 330
    svg = Svg(W, 40 + PH * 4)
    svg.text(10, 26, "운영 서버 최근 7일 (Grafana Cloud, 15분 간격, KST)", size=17, weight="bold")
    for i, (title, items) in enumerate(panels):
        ss = [series(k, label, COLORS[j]) for j, (k, label) in enumerate(items)]
        panel(svg, (i % 2) * W / 2, 40 + (i // 2) * PH, W / 2, PH, title, ss, xfmt=day, ymin=0)
    svg.save("prod-grafana-7d")


def main():
    runs = load_runs()
    reps, rows = summarize(runs) if runs else ([], [])
    for fn in (chart_stages, chart_nmt, chart_timeline):
        try:
            fn(runs)
        except Exception:  # 차트 하나가 실패해도 표와 다른 차트는 남긴다.
            print(f"차트 실패: {fn.__name__}\n{traceback.format_exc()}")
    try:
        chart_prod()
    except Exception:
        print(f"차트 실패: chart_prod\n{traceback.format_exc()}")
    (IMG / "charts.txt").write_text("".join(f"{n} {w} {h}\n" for n, w, h in CHARTS))
    print(json.dumps([{k: r[k] for k in ("rep", "max_vus_without_5xx_or_timeout", "first_5xx_vus", "first_timeout_vus",
                                         "first_503_vus", "first_429_vus", "first_app_dead_vus", "stopped", "error")} for r in reps],
                     ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
