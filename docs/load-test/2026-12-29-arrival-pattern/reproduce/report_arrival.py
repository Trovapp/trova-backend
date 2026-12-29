"""요청 도착 모양 시험(#698) 요약. raw/<이름>/run-*/cases.json을 읽어 summary.md·summary.json을 만든다. 표준 라이브러리만.
사용: python report_arrival.py <raw/<이름> 절대 경로>
"""
import json
import sys
from pathlib import Path


def load(raw):
    runs = []
    for d in sorted(raw.glob("run-*")):
        cases = json.loads((d / "cases.json").read_text(encoding="utf-8")) if (d / "cases.json").exists() else []
        meta = json.loads((d / "meta.json").read_text(encoding="utf-8")) if (d / "meta.json").exists() else {}
        runs.append({"dir": d.name, "cases": cases, "meta": meta})
    return runs


def fmt(v, nd=0):
    if v is None:
        return "-"
    if isinstance(v, float):
        return f"{v:.{nd}f}"
    return str(v)


def mu_estimate(cases):
    """몰림 뒤 줄이 비기 전까지 1초 창별 성공 완료 수의 중앙값(처리량 추정). 줄이 찬 경우만 쓴다."""
    vals = []
    for c in cases:
        if c.get("kind") != "shape" or not c["generator"]["valid"] or c.get("retry_mode") != "none" or c.get("host_ok") is False:
            continue
        if (c["queue"]["max"] or 0) < 50:
            continue
        per = dict((int(k), v) for k, v in c["ok_done_per_s"])
        start = c["window_ms"] // 1000 + 1
        end = start + 3
        vals += [per.get(s, 0) for s in range(start, end) if s in per]
    vals.sort()
    return vals[len(vals) // 2] if vals else None


def main():
    raw = Path(sys.argv[1])
    runs = load(raw)
    lines = ["# 요청 도착 모양 시험 자동 요약(#698)", ""]
    state = json.loads((raw / "state.json").read_text(encoding="utf-8")) if (raw / "state.json").exists() else {}
    lines.append(f"- 버티는 초당 요청 수 R = {state.get('rate')} (회차 {state.get('rate_found_in_rep')}에서 찾음)")
    all_cases = [c for r in runs for c in r["cases"]]
    mu = mu_estimate(all_cases)
    lines.append(f"- 줄이 찬 뒤 1초 창별 성공 완료 수 중앙값(처리량 μ 추정) = {mu}")
    for r in runs:
        p = r["meta"].get("plan") or {}
        lines.append(f"- {r['dir']}: N1 {p.get('n1')}, N2 {p.get('n2')}, 상태 {r['meta'].get('stopped', '모두 완료')} {r['meta'].get('error', '')}")
    lines += ["", "## 초당 요청 수 찾기(고른 도착 30초)", "",
              "| 회차 | 초당 | 보냄 | 성공 | 503 | 응답 없음 | p95 ms | 처음/마지막 10초 p95 | 발생기 | 통과 |", "|---|---|---|---|---|---|---|---|---|---|"]
    for r in runs:
        for c in r["cases"]:
            if c.get("kind") != "rate":
                continue
            f = c["first"]
            lines.append(f"| {r['dir']} | {c['rate']} | {c['generator']['sent']} | {f['ok']} | {f['c503']} | {f['timeout']} | {fmt(c['p95_ms'])} |"
                         f" {fmt(c.get('p95_head_ms'))}/{fmt(c.get('p95_tail_ms'))} | {'정상' if c['generator']['valid'] else ', '.join(c['generator']['reasons'])} | {c['pass']} |")
    lines += ["", "## 도착 모양별(M1·M2·M3)", "",
              "예상은 R을 처리량으로 둔 유체 근사(run_arrival.py predict). 줄 최대는 클라이언트 쪽 추정(보낸 뒤 응답 전 − 8, 100에서 자름).",
              "",
              "| 회차 | 경우 | 상황 | 총수 | 창 ms | 발생기(차이 p99 ms) | 성공 | 503 | qf / wt(서버) | 응답 없음 | p95 ms | 성공 p95 ms | 줄 최대 | 첫 503 보낸 시각 ms | 회복 초 | 예상 거절 / 줄 참 ms / 회복 초 | 외부 호출 |",
              "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    summary = []
    for r in runs:
        for c in r["cases"]:
            if c.get("kind") != "shape":
                continue
            f, g, pr, rec = c["first"], c["generator"], c.get("predict") or {}, c.get("recovery") or {}
            sr = c["server_rejected"]
            gen = f"{'정상' if g['valid'] else '제외: ' + ', '.join(g['reasons'])} ({fmt(g['lag_p99_ms'], 1)})"
            if c.get("host_ok") is False:
                gen += f" · 호스트 조건 벗어남(에뮬레이터 {c.get('host_emulators')}, 남은 {c.get('host_avail_mb')}MB) 제외"
            lines.append(f"| {r['dir']} | {c['name']} | {c['scenario']} | {c['n']} | {c['window_ms']} | {gen} | {f['ok']} | {f['c503']} |"
                         f" {sr.get('queue_full', 0)} / {sr.get('wait_timeout', 0)} | {f['timeout']} | {fmt(c['p95_ms'])} | {fmt(c['p95_ok_ms'])} |"
                         f" {c['queue']['max']} | {fmt(c['first_503_sent_ms'])} | {fmt(rec.get('recovered_s'))} |"
                         f" {fmt(pr.get('reject'))} / {fmt(pr.get('fill_ms'))} / {fmt(pr.get('drain_s'))} | {sum(c['external_calls'].values()) if c['external_calls'] else 0} |")
            summary.append({"run": r["dir"], **{k: c.get(k) for k in ["name", "scenario", "n", "window_ms", "retry_mode", "first", "retry", "retry_sent",
                                                                      "p95_ms", "p95_ok_ms", "p95_retry_ms", "server_rejected", "external_calls",
                                                                      "first_503_sent_ms", "retry_sent_span_ms", "predict"]},
                            "generator": {k: g[k] for k in ["valid", "reasons", "dropped", "sent", "lag_p50_ms", "lag_p99_ms", "lag_max_ms",
                                                            "sent_first_ms", "sent_last_ms"]},
                            "host_ok": c.get("host_ok"), "host_cpu_pct": c.get("host_cpu_pct"), "host_avail_mb": c.get("host_avail_mb"), "host_emulators": c.get("host_emulators"),
                            "queue_max": c["queue"]["max"], "queue_first_full_ms": c["queue"]["first_full_ms"],
                            "recovered_s": rec.get("recovered_s"), "probe_baseline_ms": rec.get("baseline_max_ms"), "probe_limit_ms": rec.get("limit_ms"),
                            "worst_probe": rec.get("worst_probe")})
    lines += ["", "## 뺀 경우(다시 잰 앞 시도)", "", "| 회차 | 경우 | 까닭 | 남은 메모리 MB | 에뮬레이터 | 호스트 CPU % |", "|---|---|---|---|---|---|"]
    for r in runs:
        for c in r["cases"]:
            if c.get("kind") == "excluded":
                why = ", ".join(c["generator"]["reasons"]) or "호스트 조건"
                lines.append(f"| {r['dir']} | {c['name']} | {why} | {c.get('host_avail_mb')} | {c.get('host_emulators')} | {c.get('host_cpu_pct')} |")
    lines += ["", "## 다시 시도(S3)", "", "| 회차 | 경우 | 첫 503 | 다시 보냄 | 다시 보낸 시각 범위 ms | 다시 시도 성공 | 다시 시도 503 | 다시 시도 p95 ms | 회복 초 |",
              "|---|---|---|---|---|---|---|---|---|"]
    for r in runs:
        for c in r["cases"]:
            if c.get("kind") == "shape" and c.get("retry_mode") != "none":
                lines.append(f"| {r['dir']} | {c['name']} | {c['first']['c503']} | {c['retry_sent']} | {c['retry_sent_span_ms']} | {c['retry']['ok']} |"
                             f" {c['retry']['c503']} | {fmt(c['p95_retry_ms'])} | {fmt((c.get('recovery') or {}).get('recovered_s'))} |")
    (raw / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    (raw / "summary.json").write_text(json.dumps({"rate": state.get("rate"), "mu_estimate": mu, "cases": summary}, ensure_ascii=False, indent=1),
                                      encoding="utf-8")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
