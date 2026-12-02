"""저장된 원본만 읽어 요약 표·차트를 만든다(네트워크 없음, #587).

입력: raw/replica/run-*/(stages.json, meta.json, snapshots.jsonl, docker-stats.jsonl), raw/prod/grafana-7d.json
출력: raw/replica/summary.json·summary.csv·summary.md, img/replica-*.png, img/prod-grafana-7d.png
실행: /private/tmp/trova-534-report-venv/bin/python docs/memory-diet/00-baseline/reproduce/report_memdiet.py
"""
import csv
import json
import os
from datetime import datetime, timezone, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RAW = ROOT / "raw"
IMG = ROOT / "img"
IMG.mkdir(exist_ok=True)

# matplotlib가 없으면 표(summary)만 만든다.
plt = None
if not os.environ.get("NO_CHARTS"):
    try:
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.font_manager as fm
        import matplotlib.pyplot as plt
    except ImportError:
        plt = None
if plt is not None:
    FONT = Path("/System/Library/Fonts/Supplemental/AppleGothic.ttf")
    if FONT.exists():
        fm.fontManager.addfont(str(FONT))
        plt.rcParams["font.family"] = fm.FontProperties(fname=str(FONT)).get_name()
    plt.rcParams["axes.unicode_minus"] = False
    plt.rcParams.update({"font.size": 12})
KST = timezone(timedelta(hours=9))
LIMIT_MIB = 659

GROUPS = [
    ("힙", ["Java Heap"]),
    ("클래스·메타스페이스", ["Class", "Metaspace", "Shared class space"]),
    ("코드 캐시", ["Code"]),
    ("스레드 스택", ["Thread"]),
    ("GC 자료구조", ["GC", "GCCardSet"]),
    ("JIT 컴파일러", ["Compiler", "Arena Chunk"]),
]
COLORS = ["#4C78A8", "#F58518", "#54A24B", "#E45756", "#72B7B2", "#B279A2", "#9D9D9D"]


def mib(kb):
    return round(kb / 1024, 1)


def grouped(nmt):
    out, used = {}, set()
    for name, keys in GROUPS:
        out[name] = sum(nmt.get(k, {}).get("committed_kb", 0) for k in keys) / 1024
        used.update(keys)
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


def summarize(runs):
    rows, reps = [], []
    for r in runs:
        rs = [stage_row(r["rep"], s) for s in r["stages"]]
        rows += rs
        clean = [x["vus"] for x in rs if (x["c5xx"] or 0) == 0 and (x["timeout"] or 0) == 0 and x["app_running"]]
        first = lambda pred: next((x["vus"] for x in rs if pred(x)), None)  # noqa: E731
        snaps = {s["name"]: s for s in r["snaps"]}
        nmt_points = {}
        for name, s in snaps.items():
            g = grouped(s.get("nmt", {}))
            nmt_points[name] = {k: round(v, 1) for k, v in g.items()} | {"rss": s.get("status", {}).get("VmRSS"),
                                                                        "threads": s.get("status", {}).get("Threads"),
                                                                        "python": s.get("python"), "cgroup_mib": round(s.get("cgroup", {}).get("current", 0) / 1048576, 1)}
        reps.append({
            "rep": r["rep"], "fake_image_kib": r["meta"].get("fake_image_kib"), "warmup": r["meta"].get("warmup"),
            "startup_s_1cpu": r["meta"].get("startup_s_1cpu"), "stopped": r["meta"].get("stopped"),
            "error": r["meta"].get("error"), "max_vus_without_5xx_or_timeout": max(clean) if clean else None,
            "first_5xx_vus": first(lambda x: (x["c5xx"] or 0) > 0), "first_timeout_vus": first(lambda x: (x["timeout"] or 0) > 0),
            "first_503_vus": first(lambda x: (x["c503"] or 0) > 0), "first_429_vus": first(lambda x: (x["c429"] or 0) > 0),
            "first_app_dead_vus": first(lambda x: not x["app_running"]), "final_state": r["meta"].get("final_state"),
            "log_counts": r["meta"].get("log_counts"), "fake_external_calls": r["meta"].get("fake_external_calls"),
            "java_version": r["meta"].get("java_version"), "app_limits": r["meta"].get("app_limits"), "nmt": nmt_points,
        })
    out = RAW / "replica"
    (out / "summary.json").write_text(json.dumps({"reps": reps, "stages": rows}, ensure_ascii=False, indent=1))
    if rows:
        with (out / "summary.csv").open("w", newline="") as f:
            w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
            w.writeheader()
            w.writerows(rows)
    lines = ["| 회차 | VU | 요청 | p95 ms | 429 | 503 | 5xx(500) | 응답 없음 | 30초 넘음 | 컨테이너 최대 MiB | NMT 합계 MiB | 스레드 | 힙 최대 MiB | GC 최대 ms | DB 대기 최대 | 앱 |",
             "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|"]
    for x in rows:
        lines.append(f"| {x['rep']} | {x['vus']} | {x['requests']} | {x['p95_ms']} | {x['c429']} | {x['c503']} | {x['c5xx']}({x['status_500']}) | "
                     f"{x['timeout']} | {x['over_30s']} | {x['container_mem_max_mib']} | {x['nmt_total_mib']} | {x['threads_live_max']} | "
                     f"{x['heap_used_max_mib']} | {x['gc_pause_max_ms']} | {x['hikari_pending_max']} | {'살아 있음' if x['app_running'] else '종료'} |")
    (out / "summary.md").write_text("\n".join(lines) + "\n")
    return reps, rows


def chart_stages(runs):
    fig, ax = plt.subplots(1, 3, figsize=(17, 4.8))
    for r, marker in zip(runs, ["o", "s", "^", "D", "v"]):
        st = r["stages"]
        if not st:
            continue
        v = [s["vus"] for s in st]
        ax[0].plot(v, [(s.get("p95_ms") or 0) / 1000 for s in st], marker=marker, label=f"{r['rep']}회차")
        tot = [max(1, s.get("requests") or 0) for s in st]
        ax[1].plot(v, [100 * ((s.get("c5xx") or 0) + (s.get("timeout") or 0)) / t for s, t in zip(st, tot)], marker=marker, color="#E45756",
                   label=f"{r['rep']}회차 5xx+응답 없음")
        ax[1].plot(v, [100 * ((s.get("c429") or 0) + (s.get("c503") or 0)) / t for s, t in zip(st, tot)], marker=marker, color="#54A24B",
                   linestyle="--", label=f"{r['rep']}회차 429+503(정상 거절)")
        ax[2].plot(v, [s.get("container_mem_max_mib") or 0 for s in st], marker=marker, label=f"{r['rep']}회차 컨테이너 최대")
        ax[2].plot(v, [s.get("nmt_total_mib") or 0 for s in st], marker=marker, linestyle=":", label=f"{r['rep']}회차 NMT 합계")
    ax[0].set(title="응답 p95(초)", xlabel="동시 사용자(VU)", yscale="log")
    ax[1].set(title="오류 비율(%)", xlabel="동시 사용자(VU)")
    ax[2].axhline(LIMIT_MIB, color="black", linewidth=1)
    ax[2].text(10, LIMIT_MIB + 5, "상한 659MiB", fontsize=10)
    ax[2].set(title="메모리(MiB)", xlabel="동시 사용자(VU)")
    for a in ax:
        a.set_xscale("log")
        a.grid(alpha=.3)
        a.legend(fontsize=9)
    fig.tight_layout()
    fig.savefig(IMG / "replica-stages.png", dpi=130)
    plt.close(fig)


def chart_nmt(runs):
    if not runs or not runs[0]["snaps"]:
        return
    snaps = runs[0]["snaps"]
    names = [s["name"] for s in snaps]
    groups = [grouped(s.get("nmt", {})) for s in snaps]
    keys = [k for k in groups[0] if k != "_total"]
    fig, ax = plt.subplots(figsize=(13, 0.55 * len(names) + 2))
    left = [0.0] * len(names)
    for k, c in zip(keys, COLORS):
        vals = [g.get(k, 0) for g in groups]
        ax.barh(names, vals, left=left, color=c, label=k)
        left = [a + b for a, b in zip(left, vals)]
    rss = []
    for s in snaps:
        try:
            rss.append(int(s.get("status", {}).get("VmRSS", "0 kB").split()[0]) / 1024)
        except ValueError:
            rss.append(0)
    ax.scatter(rss, names, color="black", zorder=3, label="java RSS")
    ax.invert_yaxis()
    ax.set(title=f"{runs[0]['rep']}회차 JVM 영역별 메모리(NMT committed, MiB)와 RSS", xlabel="MiB")
    ax.grid(axis="x", alpha=.3)
    ax.legend(fontsize=9, ncol=4, loc="lower right")
    fig.tight_layout()
    fig.savefig(IMG / "replica-nmt.png", dpi=130)
    plt.close(fig)


def chart_timeline(runs):
    fig, ax = plt.subplots(figsize=(14, 4.5))
    for r in runs:
        st = [s for s in r["stats"] if s.get("mem_bytes")]
        if not st:
            continue
        t0 = st[0]["t"]
        ax.plot([(s["t"] - t0) / 60 for s in st], [s["mem_bytes"] / 1048576 for s in st], label=f"{r['rep']}회차")
        if r is runs[0]:
            for s in r["stages"]:
                ax.axvline((s["t0"] - t0) / 60, color="gray", alpha=.3)
                ax.text((s["t0"] - t0) / 60, LIMIT_MIB - 40, f"{s['vus']}", fontsize=9, color="gray")
    ax.axhline(LIMIT_MIB, color="black", linewidth=1)
    ax.set(title="복제 앱 컨테이너 메모리(java + 분석 파이썬, docker stats 5초) — 세로선 숫자는 단계 VU", xlabel="분", ylabel="MiB")
    ax.grid(alpha=.3)
    ax.legend()
    fig.tight_layout()
    fig.savefig(IMG / "replica-memory-timeline.png", dpi=130)
    plt.close(fig)


def chart_prod():
    path = RAW / "prod" / "grafana-7d.json"
    if not path.exists():
        return None
    data = json.loads(path.read_text())
    rng = data["range"]

    def series(name):
        v = rng.get(name)
        if not isinstance(v, list) or not v:
            return [], []
        return [datetime.fromtimestamp(t, KST) for t, _ in v], [y for _, y in v]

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
    fig, axes = plt.subplots(4, 2, figsize=(16, 14), sharex=True)
    for a, (title, items) in zip(axes.flat, panels):
        for key, label in items:
            x, y = series(key)
            if x:
                a.plot(x, y, label=label, linewidth=1)
        a.set_title(title)
        a.grid(alpha=.3)
        a.legend(fontsize=9)
    fig.suptitle("운영 서버 최근 7일 (Grafana Cloud, 15분 간격, KST)")
    fig.autofmt_xdate()
    fig.tight_layout()
    fig.savefig(IMG / "prod-grafana-7d.png", dpi=120)
    plt.close(fig)
    return {k: v for k, v in data.get("instant", {}).items()}


def main():
    runs = load_runs()
    reps, rows = summarize(runs) if runs else ([], [])
    if plt is None:
        print("matplotlib 없음 — 차트 생략, 표만 저장")
    else:
        main_runs = [r for r in runs if r["rep"].startswith("main")] or runs
        if main_runs:
            chart_stages(runs)
            chart_nmt(main_runs)
            chart_timeline(runs)
        chart_prod()
    print(json.dumps([{k: r[k] for k in ("rep", "max_vus_without_5xx_or_timeout", "first_5xx_vus", "first_timeout_vus",
                                         "first_503_vus", "first_429_vus", "first_app_dead_vus", "stopped", "error")} for r in reps],
                     ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
