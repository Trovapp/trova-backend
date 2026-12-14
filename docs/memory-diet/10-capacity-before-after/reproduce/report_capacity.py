"""10단계(T88) 요약: raw/<RAW_NAME>/run-*/meta.json·cases.json → summary.json·summary.md. 표준 라이브러리만.
판정은 run_capacity.py가 단계마다 이미 내렸다(cases.json의 passed·fails). 여기서는 다시 판정하지 않고 모으기만 한다.
사용: RAW_NAME=replica python report_capacity.py
"""
import json
import os
from pathlib import Path

HERE = Path(__file__).resolve().parent
RAW = HERE.parent / "raw" / os.environ.get("RAW_NAME", "replica")
SIDE = {"before": "전", "after": "후"}


def num(v, nd=0):
    if v is None:
        return "-"
    return f"{v:,.{nd}f}"


def sec(ms):
    return "-" if ms is None else f"{ms / 1000:.1f}"


def stage_row(c):
    f, s = c.get("flow") or {}, c.get("share") or {}
    reqs = (f.get("requests") or 0) + (s.get("requests") or 0)
    tmo = (f.get("timeout") or 0) + (s.get("timeout") or 0)
    rej = c.get("prom_extra", {}).get("admission_rejected") or []
    heavy = c.get("prom", {}).get("heavy_rejected") or []
    return {
        "users": c["users"], "analyses": c["analyses"], "passed": c["passed"], "fails": c["fails"],
        "requests": reqs, "ok": (f.get("ok") or 0) + (s.get("ok") or 0),
        "c503": (f.get("c503") or 0) + (s.get("c503") or 0), "c429": (f.get("c429") or 0) + (s.get("c429") or 0),
        "c4xx": (f.get("c4xx") or 0) + (s.get("c4xx") or 0),
        "c5xx": (f.get("c5xx") or 0) + (s.get("c5xx") or 0) + ((f.get("sse_bad") or {}).get("c5xx") or 0),
        "timeout": tmo, "timeout_ratio": tmo / reqs if reqs else None, "p95_ms": f.get("p95_ms"),
        "photo_503": ((f.get("by_step") or {}).get("photo") or {}).get("c503"),
        "photo_timeout": ((f.get("by_step") or {}).get("photo") or {}).get("timeout"),
        "sse_held": f.get("sse_held"), "sse_bad": f.get("sse_bad"),
        "share_status": s.get("share_status"), "job_status": c.get("job_status"), "job_wait_s": c.get("job_wait_s"),
        "container_mem_max_mib": c.get("container_mem_max_mib"), "cgroup_remaining_min_mib": c.get("cgroup_remaining_min_mib"),
        "java_rss_max_mib": c.get("java_rss_max_mib"), "python_count_max": c.get("python_count_max"),
        "gc_max_s": c.get("gc_log", {}).get("max_s"), "gc_total_s": c.get("gc_log", {}).get("total_s"),
        "full_gc": c.get("gc_log", {}).get("full_count"),
        "hikari_pending_max": c.get("prom", {}).get("hikari_pending_max"),
        "admission_rejected": rej, "heavy_rejected": heavy,
        "app_running": c.get("app_running"), "oom_killed": c.get("oom_killed"), "oom_kill_delta": c.get("oom_kill_delta"),
        "cgroup_events": c.get("cgroup"), "host_avail_mb": c.get("host_avail_mb"),
    }


def main():
    runs = []
    for d in sorted(RAW.glob("run-*"), key=lambda p: int(p.name.split("-")[1])):
        meta = json.loads((d / "meta.json").read_text(encoding="utf-8")) if (d / "meta.json").exists() else {}
        cases = json.loads((d / "cases.json").read_text(encoding="utf-8")) if (d / "cases.json").exists() else []
        runs.append({"run": d.name, "rep": meta.get("rep"), "jar": meta.get("jar"), "jar_info": meta.get("jar_info"),
                     "app_extra_env": meta.get("app_extra_env"), "max_users_passed": meta.get("max_users_passed"),
                     "first_fail": meta.get("first_fail"), "stopped": meta.get("stopped"), "error": meta.get("error"),
                     "startup_s_1cpu": meta.get("startup_s_1cpu"), "host_avail_mb_start": meta.get("host_avail_mb_start"),
                     "host_avail_mb_end": meta.get("host_avail_mb_end"), "fake_external_calls": meta.get("fake_external_calls"),
                     "minutes": round((meta.get("finished", 0) - meta.get("started", 0)) / 60, 1),
                     "stages": [stage_row(c) for c in cases]})
    (RAW / "summary.json").write_text(json.dumps(runs, ensure_ascii=False, indent=1, default=str), encoding="utf-8")

    md = [f"# 10단계 요약 — raw/{RAW.name}", "", "자동 생성(report_capacity.py). 판정은 run_capacity.py가 단계마다 내린 값 그대로.", "",
          "## 회차별 버틴 최대 사용자", "", "| 회차 | 쪽 | JAR | 버틴 최대(명) | 첫 실패 단계 | 실패 이유 | 걸린 분 |", "|---|---|---|---|---|---|---|"]
    for r in runs:
        ff = r["first_fail"] or {}
        md.append(f"| {r['run']} | {SIDE.get(r['jar'], r['jar'])} | {r['jar_info']} | **{r['max_users_passed']}** | "
                  f"{ff.get('users', '-')} | {'; '.join(ff.get('fails', [])) or (r['stopped'] or '-')} | {r['minutes']} |")
    md += ["", "## 단계별", "",
           "| 회차 | 사용자 | 분석 | 판정 | 요청 | 성공 | 503 | 응답 없음(비율) | 5xx | p95 초 | 사진 503·응답 없음 | 작업 | 컨테이너 최대 MiB | cgroup 남은 최저 MiB | GC 최대 초 | Full GC | Hikari 대기 최대 | 앱·OOM | 호스트 남은 MB |",
           "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in runs:
        for s in r["stages"]:
            ratio = "-" if s["timeout_ratio"] is None else f"{s['timeout_ratio']:.2%}"
            app = ("살아 있음" if s["app_running"] else "종료") + (" OOM" if s["oom_killed"] or (s["oom_kill_delta"] or 0) > 0 else "")
            md.append(f"| {r['run']} | {s['users']} | {s['analyses']} | {'통과' if s['passed'] else '실패'} | {num(s['requests'])} | {num(s['ok'])} | "
                      f"{num(s['c503'])} | {num(s['timeout'])} ({ratio}) | {num(s['c5xx'])} | {sec(s['p95_ms'])} | {s['photo_503']}·{s['photo_timeout']} | "
                      f"{s['job_status']} | {num(s['container_mem_max_mib'])} | {num(s['cgroup_remaining_min_mib'])} | {s['gc_max_s']} | {s['full_gc']} | "
                      f"{s['hikari_pending_max']} | {app} | {s['host_avail_mb']} |")
    md += ["", "## 실패 단계 이유(원문)", ""]
    for r in runs:
        for s in r["stages"]:
            if not s["passed"]:
                md.append(f"- {r['run']} {s['users']}명: {'; '.join(s['fails'])}")
        if r["error"]:
            md.append(f"- {r['run']} 도구 오류: {r['error']}")
    md += ["", "## 503 거절 사유(앱 지표)", ""]
    for r in runs:
        for s in r["stages"]:
            md.append(f"- {r['run']} {s['users']}명: 입장 {s['admission_rejected']}, 사진 {s['heavy_rejected']}")
    md += ["", "## 가짜 외부 API 호출 수(회차 끝)", ""]
    for r in runs:
        md.append(f"- {r['run']}: {r['fake_external_calls']}")
    (RAW / "summary.md").write_text("\n".join(md) + "\n", encoding="utf-8")
    print(f"요약: {RAW / 'summary.md'}")
    for r in runs:
        print(f"{r['run']}: 버틴 최대 {r['max_users_passed']}명, 첫 실패 {r['first_fail']}")


if __name__ == "__main__":
    main()
