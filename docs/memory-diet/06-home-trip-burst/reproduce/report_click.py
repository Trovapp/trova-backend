"""서버 메모리 아끼기 6단계(T69) 요약 — raw/replica/run-<회차>-<before|after>/cases.json을 모아 summary.md·summary.json과
그림(capture/burst-before-after.svg)을 만든다. 표준 라이브러리만. run_all.sh가 마지막에 부른다(따로 다시 돌려도 된다).
"""
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
RAW = BASE / "raw" / "replica"
CAPTURE = BASE / "capture"
CASES = ["home", "trip"]
USERS = [10, 25, 50, 100]


def first(v, key="value"):
    if isinstance(v, list) and v:
        return v[0].get(key)
    return None


def by_label(v, label):
    if not isinstance(v, list):
        return {}
    return {(r.get("labels") or {}).get(label, "-"): r.get("value") for r in v}


def row_of(run, c):
    b = c.get("burst") or {}
    prom = c.get("prom") or {}
    extra = c.get("prom_extra") or {}
    status = by_label(extra.get("status_count"), "status")
    gc = c.get("gc_log") or {}
    return {
        "run": run["name"], "jar": run["jar"], "rep": run["rep"], "case": c["case"], "users": c["users"],
        "requests": b.get("requests"), "ok": b.get("ok"), "timeout": b.get("timeout"), "c503": b.get("c503"), "c5xx": b.get("c5xx"),
        "p50_s": round((b.get("p50_ms") or 0) / 1000, 1), "p95_s": round((b.get("p95_ms") or 0) / 1000, 1),
        "server_500": round(sum(v for k, v in status.items() if k.startswith("5") and k != "503")),
        "server_503": round(status.get("503", 0)),
        "gc_max_s": gc.get("max_s"), "gc_total_s": gc.get("total_s"), "gc_full": gc.get("full_count"),
        "container_max_mib": round(c.get("container_mem_max_mib") or 0), "java_rss_max_mib": round(c.get("java_rss_max_mib") or 0),
        "hikari_pending_max": first(prom.get("hikari_pending_max")), "hikari_timeouts": first(prom.get("hikari_timeouts")),
        "threads_live_max": first(prom.get("threads_live_max")),
        "admission_rejected": round(sum(v or 0 for v in by_label(extra.get("admission_rejected"), "reason").values())),
        "recovered_after_s": (c.get("recovery") or {}).get("recovered_after_s"),
        "cpu_pct_avg": round(c.get("cpu_pct_avg") or 0, 1), "host_avail_mb": c.get("host_avail_mb"),
    }


def load_runs():
    runs = []
    for d in sorted(RAW.glob("run-*")):
        parts = d.name.split("-")
        if len(parts) != 3 or not (d / "cases.json").exists():
            continue
        meta = json.loads((d / "meta.json").read_text(encoding="utf-8")) if (d / "meta.json").exists() else {}
        runs.append({"name": d.name, "rep": int(parts[1]), "jar": parts[2], "meta": meta,
                     "cases": json.loads((d / "cases.json").read_text(encoding="utf-8"))})
    return runs


def fmt(v):
    if v is None:
        return "-"
    if isinstance(v, float):
        return f"{v:.1f}" if v % 1 else str(int(v))
    return str(v)


def svg(rows):
    """경우·N마다 전(회색)·후(파랑) 회차별 응답 없음 비율 막대. 표준 라이브러리로 그린 SVG가 원본이다."""
    w, h, left, top, bottom = 900, 380, 60, 40, 70
    groups = [(c, n) for c in CASES for n in USERS]
    gw = (w - left - 20) / len(groups)
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" font-family="sans-serif" font-size="12">',
           f'<rect width="{w}" height="{h}" fill="#fff"/>',
           f'<text x="{left}" y="22" font-size="14">응답 없음 비율(회차별) — 회색 전(main) · 파랑 후, 복제 0.125 CPU</text>']
    ph = h - top - bottom
    for pct in (0, 25, 50, 75, 100):
        y = top + ph * (1 - pct / 100)
        out.append(f'<line x1="{left}" x2="{w - 20}" y1="{y:.0f}" y2="{y:.0f}" stroke="#e5e5e5"/>')
        out.append(f'<text x="{left - 6}" y="{y + 4:.0f}" text-anchor="end" fill="#555">{pct}%</text>')
    for i, (c, n) in enumerate(groups):
        x0 = left + i * gw + 6
        bars = [r for r in rows if r["case"] == c and r["users"] == n]
        bars.sort(key=lambda r: (r["jar"] != "before", r["rep"]))
        bw = (gw - 12) / max(1, len(bars))
        for j, r in enumerate(bars):
            ratio = (r["timeout"] or 0) / r["requests"] if r["requests"] else 0
            bh = ph * ratio
            color = "#9e9e9e" if r["jar"] == "before" else "#2f6fde"
            out.append(f'<rect x="{x0 + j * bw:.1f}" y="{top + ph - bh:.1f}" width="{bw - 2:.1f}" height="{bh:.1f}" fill="{color}"/>')
        out.append(f'<text x="{x0 + (gw - 12) / 2:.0f}" y="{h - bottom + 18}" text-anchor="middle">{c} {n}</text>')
    out.append("</svg>")
    return "\n".join(out)


def main():
    runs = load_runs()
    rows = [row_of(r, c) for r in runs for c in r["cases"]]
    cols = ["run", "case", "users", "requests", "ok", "timeout", "c503", "c5xx", "server_500", "server_503", "p50_s", "p95_s",
            "gc_max_s", "gc_total_s", "gc_full", "container_max_mib", "java_rss_max_mib", "hikari_pending_max", "hikari_timeouts",
            "threads_live_max", "admission_rejected", "recovered_after_s", "cpu_pct_avg", "host_avail_mb"]
    lines = ["# 6단계 홈·여행 몰림 요약(자동 생성, report_click.py)", "",
             "응답 없음 = k6 시간 초과(30초)·연결 끊김. server_500·server_503 = 서버 쪽 Prometheus 집계(클라이언트가 먼저 끊은 요청 포함).",
             "GC는 gc.log에서 그 경우 시간 안에 끝난 멈춤만 셌다.", "",
             "| " + " | ".join(cols) + " |", "|" + "---|" * len(cols)]
    for r in sorted(rows, key=lambda r: (r["case"], r["users"], r["jar"] != "before", r["rep"])):
        lines.append("| " + " | ".join(fmt(r[k]) for k in cols) + " |")
    lines += ["", "## 회차", ""]
    for r in runs:
        m = r["meta"]
        lines.append(f"- {r['name']}: JAR {m.get('jar_info')}, 경우 {len(r['cases'])}개, {m.get('stopped', '모두 완료')}"
                     f"{', 오류 ' + m['error'] if m.get('error') else ''}, 호스트 남은 메모리 시작 {m.get('host_avail_mb_start')}MB"
                     f"·쉼 {m.get('host_avail_mb_idle')}MB·끝 {m.get('host_avail_mb_end')}MB")
    RAW.mkdir(parents=True, exist_ok=True)
    (RAW / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    (RAW / "summary.json").write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    CAPTURE.mkdir(parents=True, exist_ok=True)
    (CAPTURE / "burst-before-after.svg").write_text(svg(rows), encoding="utf-8")
    print(f"요약 {len(runs)}회차 {len(rows)}줄 → raw/replica/summary.md, capture/burst-before-after.svg")


if __name__ == "__main__":
    main()
