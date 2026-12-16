"""T90 분석 도구(표준 라이브러리만). 서버 기록을 맥 summary.txt의 단계 시각에 맞춰 단계별로 묶어 마크다운 표를 만든다.

사용(레포 루트에서):
  python docs/load-test/2026-12-split-machine/reproduce/report.py \
      --server docs/load-test/2026-12-split-machine/raw/20261215-2036-a-real \
      --mac docs/load-test/2026-12-split-machine/raw/mac/a-real-s3 ... [--out <파일.md>]

단계 시각
- 맥 summary.txt의 "HH:MM:SS [run_mac] S1 10명 180s"처럼 단계를 여는 줄이 시작이다. 끝은 다음 [run_mac] 줄 시각에서
  쉬는 시간(--cooldown, 기본 30초)을 뺀 값이다. run_mac.sh가 단계마다 k6가 끝난 뒤 30초를 쉬고 다음 줄을 쓰기 때문이다.
- 날짜는 --date(기본 2026-12-15), 시간대는 KST. 맥과 Windows 시계가 맞다고 가정한다(두 기계 모두 자동 시간 맞춤).

단계마다 내는 값
- 앱 CPU: docker stats app 컨테이너 CPU %(100% = 코어 1개, 구성 A 상한 200%). 평균·최대.
- 힙: jvm_memory_used_bytes(heap) 합의 최대 / 최대 힙. GC는 evidence/gc.log(Serial)에서 단계 안 Young·Full 횟수, 멈춘 시간 합,
  단계 시간 중 멈춘 비율, Full GC 뒤 힙(살아 있는 양) 중앙값.
- Hikari: 사용 중(active)·대기 중(pending) 최대, 획득 시간 평균 = Δacquire_sum / Δacquire_count, 획득 최대(acquire_max의 최대).
- DB: db 컨테이너 CPU %, Postgres 연결 수(pg_stat_activity 합) 최대, 잠금 대기 최대.
- 쿼리: pg_stat_statements 상위 15개 누적을 단계 시작 직전 표본과 마지막 표본으로 빼서 호출·총 시간·평균을 낸다. 감시용 쿼리
  (exporter·샘플러가 pg_ 카탈로그를 읽는 것)는 뺀다. 시작 표본에서 상위 15개 밖이던 쿼리는 시작 값을 0으로 두어 많게 나오므로 *로 표시.
- 응답 시간 중 DB 시간 비율(추정)
  - 하한 = Δ(감시용 뺀 상위 15개 쿼리 total_exec_time 합) / Δ(앱 /api 요청 시간 합). 상위 15개 밖 쿼리와 DB 왕복·드라이버 시간이
    빠져 작게 나온다.
  - 상한 = Δ(Hikari usage_sum, 연결을 빌린 시간 합) / Δ(앱 /api 요청 시간 합). 연결을 빌린 동안의 앱 일(트랜잭션 안 자바 코드)과
    분석 파이프라인 같은 뒤 작업도 들어가 크게 나온다.
  - 요청 시간 합은 http_server_requests_seconds_sum에서 /api만, SSE(/events)·스트림·/error를 뺀다(SSE는 연결을 오래 잡아 합을 부풀림).
  - 서버가 잰 시간이라 맥까지의 네트워크 시간은 들어 있지 않다.
"""
from __future__ import annotations

import argparse
import gzip
import json
import re
import statistics
from datetime import datetime, timedelta, timezone
from pathlib import Path

KST = timezone(timedelta(hours=9))
STAGE_LINE = re.compile(r"^(\d\d:\d\d:\d\d) \[run_mac\] (S[1-4] .+)$")
ANY_LINE = re.compile(r"^(\d\d:\d\d:\d\d) \[run_mac\] ")
RESULT_LINE = re.compile(r"^(s[1-4]-[a-z]\d+): (.+)$")
GC_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\]\[gc\s*\] GC\(\d+\) Pause (Young|Full) \(([^)]*)\) "
                     r"(\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms")
MONITOR_SQL = re.compile(r"pg_(database|stat_replication|stat_activity|locks|replication_slots|stat_statements|"
                         r"stat_database|stat_bgwriter|settings|stat_user|statio|stat_archiver|is_in_recovery)", re.I)


def kst(date: str, hms: str) -> float:
    return datetime.fromisoformat(f"{date}T{hms}").replace(tzinfo=KST).timestamp()


def hms(t: float) -> str:
    return datetime.fromtimestamp(t, KST).strftime("%H:%M:%S")


def read_stages(mac_dir: Path, date: str, cooldown: int) -> list[dict]:
    lines = (mac_dir / "summary.txt").read_text(encoding="utf-8").splitlines()
    stamps = [(i, kst(date, m.group(1))) for i, line in enumerate(lines) if (m := ANY_LINE.match(line))]
    stages = []
    for i, line in enumerate(lines):
        m = STAGE_LINE.match(line)
        if not m:
            continue
        start = kst(date, m.group(1))
        nxt = next((t for j, t in stamps if j > i), None)
        result = next((RESULT_LINE.match(x) for x in lines[i + 1:] if RESULT_LINE.match(x)), None)
        stages.append({"name": m.group(2), "start": start, "end": (nxt - cooldown) if nxt else start + 60,
                       "label": result.group(1) if result else "", "k6": result.group(2) if result else ""})
    return stages


def open_text(path: Path):
    """원본이 있으면 원본, 없으면 레포에 넣은 압축본(<이름>.gz)을 연다. 큰 기록(표본·GC 로그)은 .gz로만 커밋한다."""
    if path.exists():
        return open(path, encoding="utf-8", errors="replace")
    return gzip.open(path.with_name(path.name + ".gz"), "rt", encoding="utf-8", errors="replace")


def load_samples(server: Path) -> list[dict]:
    rows = []
    with open_text(server / "server-samples.jsonl") as f:
        for line in f:
            try:
                rows.append(json.loads(line))
            except ValueError:
                pass
    return rows


def load_queries(server: Path) -> dict[str, str]:
    out = {}
    path = server / "pg-queries.jsonl"
    if path.exists():
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                d = json.loads(line)
                out[d["id"]] = d["query"]
            except (ValueError, KeyError):
                pass
    return out


def load_gc(server: Path) -> list[tuple]:
    out = []
    path = server / "evidence" / "gc.log"
    if not path.exists() and not path.with_name("gc.log.gz").exists():
        return out
    with open_text(path) as fh:
        lines = fh.read().splitlines()
    for line in lines:
        m = GC_LINE.match(line)
        if m:
            t = datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()
            out.append((t, m.group(2), int(m.group(5)), float(m.group(7))))
    return out


def pct(v: str | None) -> float | None:
    try:
        return float(str(v).rstrip("%"))
    except (TypeError, ValueError):
        return None


def app_sum(app: dict, prefix: str, pred=lambda k: True) -> float:
    return sum(v for k, v in app.items() if k.startswith(prefix) and pred(k))


def is_api(key: str) -> bool:
    m = re.search(r'uri="([^"]*)"', key)
    uri = m.group(1) if m else ""
    return uri.startswith("/api") and not uri.endswith("/events") and "stream" not in uri


def app_of(row: dict) -> dict:
    a = row.get("app")
    return a if isinstance(a, dict) and "error" not in a else {}


def hikari(app: dict, name: str) -> float | None:
    return next((v for k, v in app.items() if k.startswith(name + "{")), None)


def summarize(stage: dict, samples: list[dict], gc: list[tuple], queries: dict[str, str]) -> dict:
    s, e = stage["start"], stage["end"]
    inside = [r for r in samples if s <= r["t"] <= e]
    before = [r for r in samples if r["t"] < s]
    base = before[-1] if before else (inside[0] if inside else None)
    last = inside[-1] if inside else None
    out = {"samples": len(inside), "secs": e - s}
    if not inside or base is None:
        return out
    cont = lambda r, name: ((r.get("containers") or {}).get(name) or {}) if isinstance(r.get("containers"), dict) else {}
    app_cpu = [c for r in inside if (c := pct(cont(r, "app-1").get("cpu"))) is not None]
    db_cpu = [c for r in inside if (c := pct(cont(r, "db-1").get("cpu"))) is not None]
    out["app_cpu"] = (statistics.mean(app_cpu), max(app_cpu)) if app_cpu else None
    out["db_cpu"] = (statistics.mean(db_cpu), max(db_cpu)) if db_cpu else None
    heaps = [app_sum(app_of(r), 'jvm_memory_used_bytes{area="heap"') for r in inside if app_of(r)]
    out["heap_max_mb"] = max(heaps) / 2**20 if heaps else None
    hmax = app_sum(app_of(last), 'jvm_memory_max_bytes{area="heap"')
    out["heap_cap_mb"] = hmax / 2**20 if hmax else None
    act = [v for r in inside if (v := hikari(app_of(r), "hikaricp_connections_active")) is not None]
    pend = [v for r in inside if (v := hikari(app_of(r), "hikaricp_connections_pending")) is not None]
    amax = [v for r in inside if (v := hikari(app_of(r), "hikaricp_connections_acquire_seconds_max")) is not None]
    out["hikari_active_max"] = max(act) if act else None
    out["hikari_pending_max"] = max(pend) if pend else None
    out["acquire_max_ms"] = max(amax) * 1000 if amax else None
    a0, a1 = app_of(base), app_of(last)
    d = lambda name: (hikari(a1, name) or 0) - (hikari(a0, name) or 0)
    dc = d("hikaricp_connections_acquire_seconds_count")
    out["acquire_mean_ms"] = d("hikaricp_connections_acquire_seconds_sum") / dc * 1000 if dc > 0 else None
    out["timeouts"] = d("hikaricp_connections_timeout_total")
    usage = d("hikaricp_connections_usage_seconds_sum")
    http_sum = app_sum(a1, "http_server_requests_seconds_sum", is_api) - app_sum(a0, "http_server_requests_seconds_sum", is_api)
    http_cnt = app_sum(a1, "http_server_requests_seconds_count", is_api) - app_sum(a0, "http_server_requests_seconds_count", is_api)
    out["http_count"] = http_cnt
    out["http_mean_ms"] = http_sum / http_cnt * 1000 if http_cnt > 0 else None
    conns = [sum((r["pg"].get("conn") or {}).values()) for r in inside if isinstance(r.get("pg"), dict) and "conn" in r["pg"]]
    locks = [r["pg"].get("lock_waits") or 0 for r in inside if isinstance(r.get("pg"), dict) and "conn" in r["pg"]]
    out["pg_conn_max"] = max(conns) if conns else None
    out["lock_waits_max"] = max(locks) if locks else None
    top0 = {t["id"]: t for t in ((base.get("pg") or {}).get("top") or [])} if isinstance(base.get("pg"), dict) else {}
    top1 = (last.get("pg") or {}).get("top") or [] if isinstance(last.get("pg"), dict) else []
    rows, db_ms = [], 0.0
    for t in top1:
        if MONITOR_SQL.search(queries.get(t["id"], "")):
            continue
        prev = top0.get(t["id"])
        calls = t["calls"] - (prev["calls"] if prev else 0)
        total = float(t["total_ms"]) - (float(prev["total_ms"]) if prev else 0.0)
        if calls <= 0:
            continue
        db_ms += total
        rows.append({"id": t["id"], "calls": calls, "total_ms": total, "mean_ms": total / calls, "new": prev is None,
                     "query": queries.get(t["id"], "")})
    rows.sort(key=lambda x: -x["total_ms"])
    out["top"] = rows[:5]
    out["db_ratio_low"] = db_ms / (http_sum * 1000) if http_sum > 0 else None
    out["db_ratio_high"] = usage / http_sum if http_sum > 0 else None
    out["db_ms_top15"] = db_ms
    g = [x for x in gc if s <= x[0] <= e]
    full = [x for x in g if x[1] == "Full"]
    out["gc_young"] = sum(1 for x in g if x[1] == "Young")
    out["gc_full"] = len(full)
    out["gc_pause_ms"] = sum(x[3] for x in g)
    out["gc_pause_pct"] = out["gc_pause_ms"] / ((e - s) * 1000) * 100 if e > s else None
    out["gc_full_after_mb"] = statistics.median(x[2] for x in full) if full else None
    out["gc_max_ms"] = max((x[3] for x in g), default=0.0)
    g0 = (base.get("gate") or {}) if isinstance(base.get("gate"), dict) else {}
    g1 = (last.get("gate") or {}) if isinstance(last.get("gate"), dict) else {}
    out["gate"] = {k: (g1.get(k) or 0) - (g0.get(k) or 0) for k in ("gemini", "google", "kakao", "refused")}
    return out


def f(v, fmt="{:.0f}") -> str:
    return "-" if v is None else fmt.format(v)


def short_sql(q: str) -> str:
    q = re.sub(r"\s+", " ", q).strip()
    m = re.search(r"\bfrom\s+([a-z_]+)", q, re.I)
    verb = q.split(" ", 1)[0].lower() if q else "?"
    return f"{verb} {m.group(1) if m else ''}".strip()


def render(server: Path, stages: list[dict], results: list[dict]) -> str:
    out = [f"# 단계별 서버 지표: {server.name}", "",
           "report.py가 만든 표. 계산 방법은 report.py 맨 위 설명. 시각은 KST, 맥 summary.txt 기준.", "",
           "## 1. 앱·커넥션 풀·DB", "",
           "| 단계 | 시각 | 표본 | k6 결과 | 앱 /api 요청 수 · 평균 ms | 앱 CPU % 평균/최대 | 힙 최대/상한 MB | GC Young/Full · 멈춤 합 ms(단계 중 %) · 최대 ms | "
           "Full 뒤 힙 MB(중앙) | Hikari 사용 중·대기 중 최대 | 획득 평균/최대 ms | DB CPU % 평균/최대 | PG 연결 최대 · 잠금 대기 | "
           "DB 시간 비율 하한~상한 |",
           "|---|---|---:|---|---|---|---|---|---|---|---|---|---|---|"]
    for st, r in zip(stages, results):
        if not r.get("samples"):
            out.append(f"| {st['name']} | {hms(st['start'])}~{hms(st['end'])} | 0 | {st['k6']} | 서버 표본 없음 |||||||||| ")
            continue
        out.append(
            f"| {st['name']} | {hms(st['start'])}~{hms(st['end'])} | {r['samples']} | {st['k6']} | "
            f"{f(r['http_count'])} · {f(r['http_mean_ms'], '{:.1f}')} | "
            f"{f(r['app_cpu'] and r['app_cpu'][0])}/{f(r['app_cpu'] and r['app_cpu'][1])} | "
            f"{f(r['heap_max_mb'])}/{f(r['heap_cap_mb'])} | "
            f"{r['gc_young']}/{r['gc_full']} · {f(r['gc_pause_ms'])}({f(r['gc_pause_pct'], '{:.1f}')}%) · {f(r['gc_max_ms'])} | "
            f"{f(r['gc_full_after_mb'])} | {f(r['hikari_active_max'])}·{f(r['hikari_pending_max'])} | "
            f"{f(r['acquire_mean_ms'], '{:.2f}')}/{f(r['acquire_max_ms'], '{:.1f}')} | "
            f"{f(r['db_cpu'] and r['db_cpu'][0], '{:.1f}')}/{f(r['db_cpu'] and r['db_cpu'][1], '{:.1f}')} | "
            f"{f(r['pg_conn_max'])} · {f(r['lock_waits_max'])} | "
            f"{f(r['db_ratio_low'] and r['db_ratio_low'] * 100, '{:.1f}')}%~{f(r['db_ratio_high'] and r['db_ratio_high'] * 100, '{:.1f}')}% |")
    out += ["", "## 2. 단계별 상위 5개 쿼리(pg_stat_statements 기간 차이, 총 시간 순)", "",
            "| 단계 | 순위 | 쿼리(첫 낱말·FROM 표) | queryid | 호출 | 총 ms | 평균 ms |", "|---|---:|---|---|---:|---:|---:|"]
    for st, r in zip(stages, results):
        for i, q in enumerate(r.get("top") or [], 1):
            out.append(f"| {st['name']} | {i} | {short_sql(q['query'])} | {q['id']}{'*' if q['new'] else ''} | {q['calls']} | "
                       f"{q['total_ms']:.1f} | {q['mean_ms']:.3f} |")
    out += ["", "## 3. 외부 호출(관문 누적 차이)", "", "| 단계 | Gemini | Google | 카카오 | 관문 거절 |", "|---|---:|---:|---:|---:|"]
    for st, r in zip(stages, results):
        g = r.get("gate") or {}
        out.append(f"| {st['name']} | {g.get('gemini', '-')} | {g.get('google', '-')} | {g.get('kakao', '-')} | {g.get('refused', '-')} |")
    return "\n".join(out) + "\n"


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--server", required=True, type=Path)
    p.add_argument("--mac", required=True, nargs="+", type=Path)
    p.add_argument("--date", default="2026-12-15")
    p.add_argument("--cooldown", type=int, default=30)
    p.add_argument("--out", type=Path)
    a = p.parse_args()
    stages = [st for m in a.mac for st in read_stages(m, a.date, a.cooldown)]
    samples, gc, queries = load_samples(a.server), load_gc(a.server), load_queries(a.server)
    text = render(a.server, stages, [summarize(st, samples, gc, queries) for st in stages])
    if a.out:
        a.out.write_text(text, encoding="utf-8")
    else:
        print(text)


if __name__ == "__main__":
    main()
