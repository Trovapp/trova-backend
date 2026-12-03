"""4단계(T59, #599) 저장된 원본만 읽어 경우별 요약 표를 만든다(네트워크 없음, 표준 라이브러리만). 판정은 하지 않는다(숫자만).

입력: raw/replica/<묶음>/run-<묶음>-<회차>/(meta.json, cases.json)
출력: raw/replica/summary.json·summary.md(있는 묶음만)
실행: python3 docs/memory-diet/04-burst/reproduce/report_burst.py
"""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RAW = ROOT / "raw" / "replica"


def f0(v):
    return "—" if v is None else f"{v:.0f}"


def s1(ms):
    return "—" if ms is None else f"{ms / 1000:.1f}"


def prom_val(row, key):
    v = (row.get("prom") or {}).get(key)
    if isinstance(v, list) and v:
        return max(x["value"] for x in v)
    return None


def load(group):
    runs = []
    for d in sorted((RAW / group).glob(f"run-{group}-*")):
        meta = json.loads((d / "meta.json").read_text()) if (d / "meta.json").exists() else {}
        cases = json.loads((d / "cases.json").read_text()) if (d / "cases.json").exists() else []
        runs.append({"dir": d.name, "rep": meta.get("rep"), "meta": meta, "cases": cases})
    return runs


def analysis_rows(runs):
    out = []
    for r in runs:
        waits = (r["meta"].get("log_jobs") or {}).get("waits", {})
        for c in r["cases"]:
            jobs = c.get("jobs", [])
            totals = [j["total_s"] for j in jobs if j.get("total_s") is not None]
            qwaits = [waits[j["id"]]["queue_wait_ms"] / 1000 for j in jobs if j["id"] in waits]
            st = c.get("job_status", {})
            sh = (c.get("share") or {}).get("share_status", {})
            out.append({"rep": r["rep"], "case": c["case"], "shares": c["shares"], "jobs": len(jobs),
                        "done": st.get("DONE", 0), "failed": st.get("FAILED", 0), "left": st.get("PENDING", 0) + st.get("PROCESSING", 0),
                        "share_202": sh.get("s202", 0), "share_200": sh.get("s200", 0), "share_503": sh.get("s503", 0),
                        "share_5xx": sh.get("s5xx", 0), "share_timeout": sh.get("timeout", 0),
                        "share_p95_s": ((c.get("share") or {}).get("p95_ms") or 0) / 1000,
                        "all_done_s": c.get("wait_all_done_s"), "total_max_s": max(totals, default=None),
                        "queue_wait_max_s": max(qwaits, default=None),
                        "container_max_mib": c.get("container_mem_max_mib"), "java_rss_max_mib": c.get("java_rss_max_mib"),
                        "python_max": c.get("python_count_max"), "python_rss_sum_max_mib": c.get("python_rss_sum_max_mib"),
                        "oom": c.get("oom_killed"), "oom_kill_events": (c.get("cgroup") or {}).get("oom_kill"),
                        "gc_max_s": prom_val(c, "gc_pause_max_s"), "hikari_pending_max": prom_val(c, "hikari_pending_max"),
                        "flow": {k: (c.get("flow") or {}).get(k) for k in ["requests", "timeout", "c5xx", "c503", "p95_ms"]} if c.get("flow") else None})
    return out


def click_rows(runs):
    out = []
    for r in runs:
        for c in r["cases"]:
            b = c.get("burst") or {}
            out.append({"rep": r["rep"], "case": c["case"], "users": c["users"], "requests": b.get("requests"), "ok": b.get("ok"),
                        "timeout": b.get("timeout"), "c5xx": b.get("c5xx"), "c503": b.get("c503"), "c409": b.get("c409"),
                        "c4xx": b.get("c4xx"), "p95_s": (b.get("p95_ms") or 0) / 1000, "max_s": (b.get("max_ms") or 0) / 1000,
                        "recovered_after_s": (c.get("recovery") or {}).get("recovered_after_s"),
                        "container_max_mib": c.get("container_mem_max_mib"), "java_rss_max_mib": c.get("java_rss_max_mib"),
                        "python_max": c.get("python_count_max"), "oom": c.get("oom_killed"),
                        "gc_max_s": prom_val(c, "gc_pause_max_s"), "hikari_pending_max": prom_val(c, "hikari_pending_max"),
                        "order_check": c.get("order_check"), "memo_check": c.get("memo_check")})
    return out


def main():
    summary = {}
    md = ["# 4단계 복제 요약(자동 생성, 로컬 복제 — 운영 숫자 아님)", ""]
    a_runs, c_runs = load("analysis"), load("click")
    if a_runs:
        rows = analysis_rows(a_runs)
        summary["analysis"] = {"runs": [{"dir": r["dir"], "stopped": r["meta"].get("stopped"), "error": r["meta"].get("error"),
                                         "log_counts": (r["meta"].get("log_jobs") or {}).get("counts")} for r in a_runs], "rows": rows}
        md += ["## 동시 영상 분석", "",
               "| 회차 | 경우 | 공유 | 작업 | 완료·실패·남음 | 공유 응답 202·200·503·5xx·없음 | 공유 p95(초) | 모두 끝(초) | 작업 최장(초) | 대기 최장(초) |"
               " 컨테이너 최대(MiB) | java RSS 최대 | 파이썬 최대 개수·합(MiB) | OOM | GC 최대(초) | DB 연결 대기 최대 |",
               "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
        for x in rows:
            gc = "—" if x["gc_max_s"] is None else f"{x['gc_max_s']:.1f}"
            md.append(f"| {x['rep']} | {x['case']} | {x['shares']} | {x['jobs']} | {x['done']}·{x['failed']}·{x['left']} |"
                      f" {x['share_202']}·{x['share_200']}·{x['share_503']}·{x['share_5xx']}·{x['share_timeout']} | {x['share_p95_s']:.1f} |"
                      f" {f0(x['all_done_s'])} | {f0(x['total_max_s'])} | {f0(x['queue_wait_max_s'])} | {f0(x['container_max_mib'])} |"
                      f" {f0(x['java_rss_max_mib'])} | {x['python_max']}·{f0(x['python_rss_sum_max_mib'])} | {x['oom']}({x['oom_kill_events']}) |"
                      f" {gc} | {f0(x['hikari_pending_max'])} |")
        for x in rows:
            if x["flow"]:
                fl = x["flow"]
                md.append(f"\n혼합 회차 {x['rep']} 사용자 흐름 10명: 요청 {fl['requests']}, 응답 없음 {fl['timeout']}, 5xx {fl['c5xx']},"
                          f" 503 {fl['c503']}, p95 {s1(fl['p95_ms'])}초")
        for r in summary["analysis"]["runs"]:
            md.append(f"\n- {r['dir']}: 멈춤 {r['stopped'] or '없음'}, 오류 {r['error'] or '없음'}, 로그 {r['log_counts']}")
        md.append("")
    if c_runs:
        rows = click_rows(c_runs)
        summary["click"] = {"runs": [{"dir": r["dir"], "stopped": r["meta"].get("stopped"), "error": r["meta"].get("error"),
                                      "photo_prime": r["meta"].get("photo_prime")} for r in c_runs], "rows": rows}
        md += ["## 동시 클릭(몰림)", "",
               "| 회차 | 경우 | N | 요청 | 성공 | 응답 없음 | 5xx | 503 | 409 | 4xx | p95(초) | 최대(초) | 회복(몰림 뒤 초) |"
               " 컨테이너 최대(MiB) | java RSS 최대 | OOM | GC 최대(초) | DB 연결 대기 최대 |",
               "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
        for x in rows:
            gc = "—" if x["gc_max_s"] is None else f"{x['gc_max_s']:.1f}"
            md.append(f"| {x['rep']} | {x['case']} | {x['users']} | {x['requests']} | {x['ok']} | {x['timeout']} | {x['c5xx']} | {x['c503']} |"
                      f" {x['c409']} | {x['c4xx']} | {x['p95_s']:.1f} | {x['max_s']:.1f} | {x['recovered_after_s'] if x['recovered_after_s'] is not None else '회복 못 봄'} |"
                      f" {f0(x['container_max_mib'])} | {f0(x['java_rss_max_mib'])} | {x['oom']} | {gc} | {f0(x['hikari_pending_max'])} |")
        for x in rows:
            if x["order_check"]:
                md.append(f"\n공동 편집 회차 {x['rep']} N={x['users']}: 날별 (장소 수, 서로 다른 순서 수, 최소, 최대) {x['order_check']}, 메모 장소 1 {x['memo_check']}")
        for r in summary["click"]["runs"]:
            md.append(f"\n- {r['dir']}: 멈춤 {r['stopped'] or '없음'}, 오류 {r['error'] or '없음'}, 사진 캐시 채우기 {r['photo_prime']}")
    (RAW / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=1, default=str))
    (RAW / "summary.md").write_text("\n".join(md) + "\n")
    print("요약:", RAW / "summary.md")


if __name__ == "__main__":
    main()
