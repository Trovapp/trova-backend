"""요청 도착 모양 시험(#698) 두 대 구성의 분석 도구. 표준 라이브러리만, 맥 기본 python3(3.8 이상)에서도 돈다.

  python3 analyze.py case --points <points.json> --label L --mode rate|shape --n N --window-ms W --out-dir D
      맥: k6 --out json에서 req·probe_req 점과 dropped_iterations만 골라 requests-L.csv.gz로 줄이고(원래 JSON은 지움)
      경우 하나를 D/cases.jsonl에 한 줄 더한다. rate 모드는 버티는지 판정해 통과면 종료 코드 0, 아니면 10.
  python3 analyze.py plan --rate R
      버티는 초당 요청 수 R로 몰림 크기 "N1 N2"를 찍는다(N1 = R + 8 + 80, N2 = 2 × N1).
  python3 analyze.py report --mac <맥 결과 폴더> --server <서버 결과 폴더> --out <summary.md>
      Windows: 맥 cases.jsonl + 서버 접근 기록(evidence/access.log) + 샘플러 기록(server-samples.jsonl)으로 표를 만든다.

판정 기준(결과를 보기 전에 정함, README 조건)
- 부하 발생기(S4): 빠진 반복 0, 보낸 수 = 정한 수, 예정 시각과의 차이 흔들림 p99 10ms 이하.
  k6의 시나리오 시작 시각과 첫 반복 사이에는 몇 ms 일정한 차이가 있어(모든 반복에 같은 값) 가장 작은 차이를 빼고 흔들림만 본다.
- 버티는 초당 요청 수: 503·응답 없음·5xx 0, 발생기 정상, p95 1초 이하, 마지막 10초 p95가 처음 10초의 2배 + 100ms 이하(줄이 자라지 않음).
- 회복(M3): 몰림 전 탐침 걸린 시간 최대를 기준으로, 한계 = max(기준 × 2, 맥 100ms·서버 50ms). 그 초부터 끝까지 모든 탐침이 성공이고
  한계 이하인 첫 초(출발 뒤 초, 1초 단위). 맥 쪽(와이파이 포함)과 서버 접근 기록 쪽(네트워크 빼고)을 둘 다 낸다.
"""
import argparse
import csv
import gzip
import json
import math
import os
import re
import sys
from pathlib import Path

SLOTS = 8
QUEUE = 100
MAX_WAIT_MS = 10000
LAG_P99_MS = 10
RATE_P95_MS = 1000


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, max(0, int(math.ceil(p / 100.0 * len(s))) - 1))]


def cls(st):
    return "timeout" if st == 0 else "ok" if st < 400 else "c503" if st == 503 else "c5xx" if st >= 500 else "c4xx"


def outcome(rows):
    c = {"ok": 0, "c4xx": 0, "c503": 0, "c5xx": 0, "timeout": 0}
    for r in rows:
        c[cls(r["st"])] += 1
    return c


# ---------- 맥: 경우 하나 ----------

def read_points(path):
    reqs, probes, bases, dropped = [], [], [], 0
    with open(path, encoding="utf-8") as f:
        for line in f:
            if '"Point"' not in line:
                continue
            if '"req"' not in line and '"probe_req"' not in line and '"base_req"' not in line and '"dropped_iterations"' not in line:
                continue
            d = json.loads(line)
            m = d.get("metric")
            data = d.get("data") or {}
            if m == "dropped_iterations":
                dropped += int(data.get("value") or 0)
                continue
            if m not in ("req", "probe_req", "base_req"):
                continue
            t = data.get("tags") or {}
            row = {"sent": int(float(t.get("sent", 0))), "st": int(t.get("st", 0)), "dur": int(float(t.get("dur", data.get("value", 0))))}
            if m == "req":
                row["att"] = int(t.get("att", 1))
                row["i"] = int(t.get("i", -1))
                row["lag"] = float(t["lag"]) if t.get("lag") not in (None, "") else None
                row["stg"] = int(t.get("stg", -1))
                reqs.append(row)
            elif m == "probe_req":
                probes.append(row)
            else:
                bases.append(row)
    reqs.sort(key=lambda r: (r["sent"], r["att"]))
    probes.sort(key=lambda r: r["sent"])
    bases.sort(key=lambda r: r["sent"])
    return reqs, probes, bases, dropped


def write_csv(path, reqs, probes, bases):
    """sent_ms: req는 그 시나리오 출발 기준, probe·base는 몰림 출발 기준(음수 = 몰림 전). stage: 스트레스 단계 번호(아니면 -1)."""
    with gzip.open(path, "wt", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["kind", "i", "attempt", "stage", "sent_ms", "lag_ms", "status", "duration_ms"])
        for r in reqs:
            w.writerow(["req", r["i"], r["att"], r["stg"], r["sent"], "" if r["lag"] is None else round(r["lag"], 2), r["st"], r["dur"]])
        for kind, rows in (("probe", probes), ("base", bases)):
            for r in rows:
                w.writerow([kind, "", "", "", r["sent"], "", r["st"], r["dur"]])


def per_second(rows, origin_ms=0):
    """1초 창(보낸 시각 기준)마다 수·성공·503·응답 없음·p95."""
    win = {}
    for r in rows:
        win.setdefault((r["sent"] - origin_ms) // 1000, []).append(r)
    out = []
    for k in sorted(win):
        rs = win[k]
        o = outcome(rs)
        out.append({"s": k, "n": len(rs), "ok": o["ok"], "c503": o["c503"], "timeout": o["timeout"],
                    "bad": len(rs) - o["ok"], "p95_ms": pct([r["dur"] for r in rs], 95)})
    return out


def recovery_windows(wins, limit_ms):
    """창 목록에서, 그 창부터 끝까지 모두 실패 0이고 p95가 한계 이하인 첫 창의 초."""
    for k, w in enumerate(wins):
        if all(x["bad"] == 0 and (x["p95_ms"] or 0) <= limit_ms for x in wins[k:]):
            return w["s"]
    return None


def generator_check(firsts, dropped, n):
    raw = [r["lag"] for r in firsts if r["lag"] is not None]
    lags = [x - min(raw) for x in raw] if raw else []
    reasons = []
    if dropped:
        reasons.append("빠진 반복 %d" % dropped)
    if n and len(firsts) != n:
        reasons.append("보낸 수 %d != %d" % (len(firsts), n))
    p99 = pct(lags, 99)
    if p99 is not None and p99 > LAG_P99_MS:
        reasons.append("예정과의 차이 흔들림 p99 %.1fms > %dms" % (p99, LAG_P99_MS))
    sent = [r["sent"] for r in firsts]
    return {"valid": not reasons, "reasons": reasons, "dropped": dropped, "sent": len(firsts),
            "lag_offset_ms": min(raw) if raw else None, "lag_p50_ms": pct(lags, 50), "lag_p99_ms": p99,
            "lag_max_ms": max(lags) if lags else None,
            "sent_first_ms": min(sent) if sent else None, "sent_last_ms": max(sent) if sent else None}


def recovery(probes, floor_ms):
    pre = [r["dur"] for r in probes if r["sent"] < 0 and r["st"] == 200]
    base = max(pre) if pre else None
    limit = max(2 * base, floor_ms) if base is not None else floor_ms
    after = [r for r in probes if r["sent"] >= 0]
    per_s = [{"s": r["sent"] // 1000, "dur": r["dur"], "st": r["st"]} for r in after]
    rec = None
    for k, r in enumerate(per_s):
        if all(x["st"] == 200 and x["dur"] <= limit for x in per_s[k:]):
            rec = r["s"]
            break
    worst = max(per_s, key=lambda x: x["dur"]) if per_s else None
    return {"baseline_max_ms": base, "limit_ms": limit, "recovered_s": rec, "worst": worst, "per_second": per_s}


def predict(n, window_ms, mu):
    """유체 근사. 도착 λ = n / W, 처리 μ(= R로 둠). 줄(대기 + 처리 중)은 (λ - μ)t로 자라 108(8 + 100)에서 차고, 그 뒤 넘는 몫은 거절된다."""
    w = window_ms / 1000.0
    lam = n / w
    if not mu:
        return {}
    if lam <= mu:
        return {"reject": 0, "reject_ratio": 0.0, "fill_ms": None, "peak_queue": 0, "drain_s": round(w, 1)}
    fill = (SLOTS + QUEUE) / (lam - mu)
    reject = max(0.0, n - mu * w - (SLOTS + QUEUE))
    in_sys = min(SLOTS + QUEUE, n - mu * w)
    return {"reject": int(round(reject)), "reject_ratio": round(reject / n, 3), "fill_ms": int(round(fill * 1000)) if fill < w else None,
            "peak_queue": int(round(max(0, in_sys - SLOTS))), "drain_s": round(w + in_sys / mu, 1), "max_wait_s": round(QUEUE / float(mu), 1)}


def cmd_case(a):
    reqs, probes, bases, dropped = read_points(a.points)
    out = Path(a.out_dir)
    write_csv(out / ("requests-%s.csv.gz" % a.label), reqs, probes, bases)
    os.remove(a.points)
    firsts = [r for r in reqs if r["att"] == 1]
    retries = [r for r in reqs if r["att"] == 2]
    rej = [r for r in firsts if r["st"] == 503]
    row = {"label": a.label, "mode": a.mode, "n": a.n, "window_ms": a.window_ms, "name": a.name, "scenario": a.scenario,
           "retry_mode": a.retry, "rate": a.rate,
           "first": outcome(firsts), "retry": outcome(retries), "retry_sent": len(retries),
           "p50_ms": pct([r["dur"] for r in firsts], 50), "p95_ms": pct([r["dur"] for r in firsts], 95),
           "p95_ok_ms": pct([r["dur"] for r in firsts if r["st"] == 200], 95),
           "p95_retry_ms": pct([r["dur"] for r in retries], 95),
           "client_fast_503": sum(1 for r in rej if r["dur"] < 1000), "client_slow_503": sum(1 for r in rej if r["dur"] >= MAX_WAIT_MS - 500),
           "first_503_sent_ms": min([r["sent"] for r in rej]) if rej else None,
           "retry_sent_span_ms": [min(r["sent"] for r in retries), max(r["sent"] for r in retries)] if retries else None,
           "generator": generator_check(firsts, dropped, a.n)}
    if a.mode == "rate":
        head = [r["dur"] for r in firsts if r["sent"] < 10000]
        tail = [r["dur"] for r in firsts if r["sent"] >= (a.duration_s - 10) * 1000]
        row["p95_head_ms"], row["p95_tail_ms"] = pct(head, 95), pct(tail, 95)
        f = row["first"]
        ok = f["c503"] == 0 and f["timeout"] == 0 and f["c5xx"] == 0 and row["generator"]["valid"] and (row["p95_ms"] or 0) <= RATE_P95_MS
        if ok and row["p95_head_ms"] is not None and row["p95_tail_ms"] is not None and row["p95_tail_ms"] > 2 * row["p95_head_ms"] + 100:
            ok = False
        row["pass"] = ok
    elif a.mode == "stress":
        rates = [int(x) for x in a.stress_rates.split(",")]
        stages = []
        for k, r in enumerate(rates):
            rs = [x for x in firsts if x["stg"] == k]
            o = outcome(rs)
            stages.append({"stage": k, "rate": r, "sent": len(rs), **o, "p50_ms": pct([x["dur"] for x in rs], 50),
                           "p95_ms": pct([x["dur"] for x in rs], 95), "p99_ms": pct([x["dur"] for x in rs], 99),
                           "per_second": per_second(rs, k * (a.hold_s + 1) * 1000)})
        row["stages"] = stages
        row["reached_all_stages"] = all(st["sent"] > 0 for st in stages)
        # 회복: 마지막 단계(R 아래)에서 1초 창마다 실패 0, p95 <= max(기준 × 2, 기준 + 50ms)가 끝까지 이어지는 첫 초.
        # 기준 = R에서 통과한 고른 도착 회차의 p95(--baseline-p95).
        base = a.baseline_p95 or 0
        limit = max(2 * base, base + 50)
        last = stages[-1]["per_second"] if stages else []
        row["recovery"] = {"baseline_p95_ms": base, "limit_ms": limit, "recovered_s": recovery_windows(last, limit)}
    else:
        row["recovery_mac"] = recovery(probes, 100)
        row["probe"] = outcome(probes)
        if bases:
            # 평소 부하의 회복: 몰림 전 1초 창 p95 최대를 기준으로 한계 = max(기준 × 2, 기준 + 50ms).
            wins = per_second(bases)
            pre = [w["p95_ms"] for w in wins if w["s"] < 0 and w["p95_ms"] is not None]
            b = max(pre) if pre else 0
            lim = max(2 * b, b + 50)
            row["base"] = {"rate": a.base_rate, "outcome": outcome(bases), "outcome_after": outcome([x for x in bases if x["sent"] >= 0]),
                           "baseline_p95_ms": b, "limit_ms": lim, "recovered_s": recovery_windows([w for w in wins if w["s"] >= 0], lim),
                           "per_second": wins}
        if a.plan_rate:
            row["predict"] = predict(a.n, a.window_ms, a.plan_rate)
    with open(out / "cases.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps(row, ensure_ascii=False) + "\n")
    g = row["generator"]
    fr = row["first"]
    msg = "%s: 보냄 %d, 성공 %d, 503 %d(빠른 %d·10초 %d), 응답 없음 %d, p95 %sms, 발생기 %s(흔들림 p99 %sms)" % (
        a.label, g["sent"], fr["ok"], fr["c503"], row["client_fast_503"], row["client_slow_503"], fr["timeout"], row["p95_ms"],
        "정상" if g["valid"] else ", ".join(g["reasons"]), g["lag_p99_ms"])
    if a.mode == "rate":
        msg += ", 처음/마지막 10초 p95 %s/%sms, 통과 %s" % (row["p95_head_ms"], row["p95_tail_ms"], row["pass"])
    elif a.mode == "stress":
        msg += ", 단계 " + " | ".join("초당 %d: 보냄 %d 성공 %d 503 %d 응답 없음 %d p95 %sms" % (
            st["rate"], st["sent"], st["ok"], st["c503"], st["timeout"], st["p95_ms"]) for st in row["stages"])
        msg += ", 회복 %s초(한계 %sms)" % (row["recovery"]["recovered_s"], row["recovery"]["limit_ms"])
    else:
        msg += ", 다시 시도 %d(성공 %d·503 %d), 회복(맥) %s초" % (row["retry_sent"], row["retry"]["ok"], row["retry"]["c503"],
                                                          row["recovery_mac"]["recovered_s"])
        if row.get("base"):
            bo = row["base"]["outcome_after"]
            msg += ", 평소 부하(몰림 뒤) 성공 %d·503 %d·응답 없음 %d, 평소 부하 회복 %s초" % (bo["ok"], bo["c503"], bo["timeout"], row["base"]["recovered_s"])
    print(msg)
    if a.mode == "rate" and not row["pass"]:
        sys.exit(10)


def cmd_plan(a):
    n1 = a.rate + SLOTS + 80
    print("%d %d" % (n1, 2 * n1))


# ---------- Windows: 요약 ----------

ACCESS = re.compile(r"^(\d+) (\d+) (\d{3}) (\w+) (\S+)$")


def read_access(server):
    """evidence/access.log: '<시작 ms> <끝 ms> <상태> <메서드> <경로?질의>'. 시작 = Tomcat이 요청을 읽기 시작한 시각(입장 상한 앞)."""
    by_label = {}
    paths = sorted(Path(server, "evidence").glob("access*.log")) + sorted(Path(server, "evidence").glob("access*.log.gz"))
    for p in paths:
        opener = gzip.open if p.suffix == ".gz" else open
        with opener(p, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                m = ACCESS.match(line.strip())
                if not m or "?t=" not in m.group(5):
                    continue
                q = dict(kv.split("=", 1) for kv in m.group(5).split("?", 1)[1].split("&") if "=" in kv)
                row = {"begin": int(m.group(1)), "end": int(m.group(2)), "st": int(m.group(3)), "i": int(q.get("i", -1)),
                       "att": int(q.get("a", 1))}
                by_label.setdefault(q.get("t", "?"), []).append(row)
    return {k: last_run(v) for k, v in by_label.items()}


def last_run(rows, gap_ms=30000):
    """같은 이름표로 앞서 멈춘 실행이 있으면(서버를 내리지 않고 다시 잼) 마지막 실행만 남긴다.
    한 경우의 요청은 70초 안에 이어서 오므로, 시작 시각 사이가 30초 넘게 빈 곳 앞은 앞선 실행으로 본다."""
    rows = sorted(rows, key=lambda r: r["begin"])
    cut = 0
    for k in range(1, len(rows)):
        if rows[k]["begin"] - rows[k - 1]["begin"] > gap_ms:
            cut = k
    return rows[cut:]


def server_arrivals(rows, window_ms):
    firsts = [r for r in rows if r["att"] == 1]
    if not firsts:
        return None
    t0 = min(r["begin"] for r in firsts)
    offs = sorted(r["begin"] - t0 for r in firsts)
    buckets = {}
    step = 10 if window_ms <= 500 else 50
    for o in offs:
        buckets[o // step * step] = buckets.get(o // step * step, 0) + 1
    return {"count": len(offs), "spread_ms": offs[-1], "p50_ms": pct(offs, 50), "p90_ms": pct(offs, 90), "p99_ms": pct(offs, 99),
            "within_window": sum(1 for o in offs if o <= window_ms), "bucket_ms": step, "histogram": sorted(buckets.items()), "t0": t0}


def server_queue(rows, probes):
    """서버 접근 기록으로 본 대기 수: 시작 뒤 끝나기 전인 요청 - 8. 바로 거절된 503(1초 미만)은 줄에 서지 않아 뺀다.
    처리 시간도 들어가 실제 대기 수보다 조금 크게 나올 수 있어 100에서 자른다."""
    spans = [(r["begin"], r["end"]) for r in rows + probes if not (r["st"] == 503 and r["end"] - r["begin"] < 1000)]
    if not spans:
        return {"max": 0, "first_full_ms": None}
    ev = sorted([(s, 1) for s, _ in spans] + [(e, -1) for _, e in spans])
    t0 = min(r["begin"] for r in rows) if rows else ev[0][0]
    inflight, mx, first_full = 0, 0, None
    for t, d in ev:
        inflight += d
        q = min(QUEUE, max(0, inflight - SLOTS))
        if q > mx:
            mx = q
        if q >= QUEUE and first_full is None:
            first_full = t - t0
    return {"max": mx, "first_full_ms": first_full}


def server_probe_recovery(probes, t0):
    rows = [{"sent": r["begin"] - t0, "dur": r["end"] - r["begin"], "st": r["st"]} for r in sorted(probes, key=lambda r: r["begin"])]
    return recovery(rows, 50)


def read_samples(server):
    path = Path(server, "server-samples.jsonl")
    if not path.exists():
        path = Path(server, "server-samples.jsonl.gz")
    if not path.exists():
        return []
    opener = gzip.open if path.suffix == ".gz" else open
    out = []
    with opener(path, "rt", encoding="utf-8") as f:
        for line in f:
            try:
                d = json.loads(line)
            except ValueError:
                continue
            app = d.get("app") if isinstance(d.get("app"), dict) else {}
            rej = {}
            for k, v in app.items():
                if k.startswith("trova_admission_rejected_total"):
                    m = re.search(r'reason="([^"]+)"', k)
                    if m:
                        rej[m.group(1)] = v
            waiting = [v for k, v in app.items() if k.startswith("trova_admission_waiting")]
            heap = sum(v for k, v in app.items() if k.startswith("jvm_memory_used_bytes") and 'area="heap"' in k)
            gc_n = sum(v for k, v in app.items() if k.startswith("jvm_gc_pause_seconds_count"))
            gc_s = sum(v for k, v in app.items() if k.startswith("jvm_gc_pause_seconds_sum"))
            major = sum(v for k, v in app.items() if k.startswith("jvm_gc_pause_seconds_count") and "major" in k)
            out.append({"t": d["t"], "rej": rej, "waiting": max(waiting) if waiting else None, "heap": heap if app else None,
                        "gc_n": gc_n, "gc_s": gc_s, "gc_major": major, "up": bool(app)})
    return out


def counters_between(samples, t_begin, t_end):
    before = [s for s in samples if s["t"] <= t_begin and s["rej"]]
    after = [s for s in samples if s["t"] >= t_end and s["rej"]]
    if not before or not after:
        return None, None
    b, e = before[-1], after[0]
    diff = {k: int(round(e["rej"].get(k, 0) - b["rej"].get(k, 0))) for k in set(b["rej"]) | set(e["rej"])}
    wait = [s["waiting"] for s in samples if b["t"] <= s["t"] <= e["t"] and s["waiting"] is not None]
    return diff, (max(wait) if wait else None)


def jvm_between(samples, t_begin, t_end):
    """샘플러 표본으로 힙 최대(MiB), GC 횟수·멈춘 시간 합·major(Full) 횟수, 앱 지표가 비었던 표본 수(앱이 응답하지 않음)."""
    win = [s for s in samples if t_begin <= s["t"] <= t_end]
    before = [s for s in samples if s["t"] <= t_begin and s["up"]]
    ups = [s for s in win if s["up"]]
    if not ups:
        return {"samples": len(win), "app_down_samples": len(win)}
    b = before[-1] if before else ups[0]
    e = ups[-1]
    return {"samples": len(win), "app_down_samples": len(win) - len(ups), "heap_max_mib": round(max(s["heap"] for s in ups) / 1048576),
            "gc_count": int(round(e["gc_n"] - b["gc_n"])), "gc_pause_s": round(e["gc_s"] - b["gc_s"], 2),
            "gc_major": int(round(e["gc_major"] - b["gc_major"]))}


def read_host(server):
    path = Path(server, "host.jsonl")
    if not path.exists():
        return []
    return [json.loads(l) for l in path.read_text(encoding="utf-8").splitlines() if l.strip()]


def host_bad(hosts, t_begin, t_end):
    """경우 시각(앞뒤 10초 포함) 안 호스트 표본 중 조건을 벗어난 것(에뮬레이터 1개 이상 또는 남은 메모리 4.5GB 밑)."""
    return [h for h in hosts if t_begin - 10 <= h["t"] <= t_end + 10 and not h.get("ok", True)]


def fmt(v):
    return "-" if v is None else str(v)


def cmd_report(a):
    cases = []
    for d in a.mac:
        p = Path(d, "cases.jsonl")
        if p.exists():
            for line in p.read_text(encoding="utf-8").splitlines():
                if line.strip():
                    c = json.loads(line)
                    c["mac_dir"] = Path(d).name
                    cases.append(c)
    access = read_access(a.server)
    samples = read_samples(a.server)
    hosts = read_host(a.server)
    lines = ["# 요청 도착 모양 시험 자동 요약(#698, 두 대)", ""]
    lines += ["## 버티는 초당 요청 수 찾기(고른 도착)", "",
              "| 경우 | 초당 | 보냄 | 성공 | 503 | 응답 없음 | p95 ms | 처음/마지막 10초 p95 | 발생기 | 통과 |", "|---|---|---|---|---|---|---|---|---|---|"]
    for c in cases:
        if c["mode"] != "rate":
            continue
        f, g = c["first"], c["generator"]
        lines.append("| %s | %s | %d | %d | %d | %d | %s | %s/%s | %s | %s |" % (
            c["label"], c["rate"], g["sent"], f["ok"], f["c503"], f["timeout"], fmt(c["p95_ms"]), fmt(c.get("p95_head_ms")),
            fmt(c.get("p95_tail_ms")), "정상" if g["valid"] else ", ".join(g["reasons"]), c["pass"]))
    lines += ["", "## 도착 모양별(M1·M2·M3)", "",
              "서버 도착 = Tomcat 접근 기록의 시작 시각(첫 도착 기준). 줄 최대·줄 참 = 서버 접근 기록으로 셈(시작 뒤 끝나기 전 - 8, 100에서 자름).",
              "qf/wt = 앱 지표 trova_admission_rejected_total 누적 차이(샘플러 2초 표본, 탐침 포함). 예상 = R을 처리량으로 둔 유체 근사.", "",
              "| 경우 | 상황 | 총수 | 창 ms | 서버 도착 퍼짐 ms(p50/p90) | 발생기 | 성공 | 503 | qf / wt | 응답 없음 | p95 ms(맥) | 줄 최대 | 줄 참 ms | 예상 거절 / 줄 참 ms | 회복 초(맥 / 서버) |",
              "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    summary = []
    for c in cases:
        if c["mode"] != "shape":
            continue
        rows = access.get(c["label"], [])
        probes = access.get(c["label"] + "-probe", [])
        arr = server_arrivals(rows, c["window_ms"]) if rows else None
        q = server_queue(rows, probes) if rows else {"max": None, "first_full_ms": None}
        srec = server_probe_recovery(probes, arr["t0"]) if (probes and arr) else {}
        diff, wait_max = (None, None)
        if rows:
            t_begin = min(r["begin"] for r in rows) / 1000.0 - 3
            t_end = max(r["end"] for r in rows + probes) / 1000.0 + 3
            diff, wait_max = counters_between(samples, t_begin, t_end)
        f, g, pr = c["first"], c["generator"], c.get("predict") or {}
        gen = "정상" if g["valid"] else "제외: " + ", ".join(g["reasons"])
        bad = host_bad(hosts, min(r["begin"] for r in rows) / 1000.0, max(r["end"] for r in rows) / 1000.0) if rows else []
        if bad:
            gen += " · 제외: 호스트 조건(남은 %sMB, 에뮬레이터 %s)" % (min(h["avail_mb"] or 0 for h in bad), max(h["emulators"] or 0 for h in bad))
        lines.append("| %s | %s | %d | %d | %s | %s | %d | %d | %s | %d | %s | %s | %s | %s / %s | %s / %s |" % (
            c["label"], c["scenario"], c["n"], c["window_ms"],
            ("%d(%d/%d)" % (arr["spread_ms"], arr["p50_ms"], arr["p90_ms"])) if arr else "-", gen, f["ok"], f["c503"],
            ("%d / %d" % (diff.get("queue_full", 0), diff.get("wait_timeout", 0))) if diff is not None else "-",
            f["timeout"], fmt(c["p95_ms"]), fmt(q["max"]), fmt(q["first_full_ms"]), fmt(pr.get("reject")), fmt(pr.get("fill_ms")),
            fmt((c.get("recovery_mac") or {}).get("recovered_s")), fmt(srec.get("recovered_s"))))
        summary.append({"label": c["label"], "mac_dir": c["mac_dir"], "scenario": c["scenario"], "n": c["n"], "window_ms": c["window_ms"],
                        "retry_mode": c["retry_mode"], "first": f, "retry": c["retry"], "retry_sent": c["retry_sent"],
                        "p95_ms": c["p95_ms"], "p95_ok_ms": c["p95_ok_ms"], "p95_retry_ms": c["p95_retry_ms"],
                        "first_503_sent_ms": c["first_503_sent_ms"], "retry_sent_span_ms": c["retry_sent_span_ms"],
                        "generator": g, "host_bad": bad, "predict": pr, "server_arrival": arr, "server_queue": q, "admission_rejected": diff,
                        "admission_waiting_max_2s": wait_max,
                        "recovery_mac": {k: v for k, v in (c.get("recovery_mac") or {}).items() if k != "per_second"},
                        "recovery_server": {k: v for k, v in srec.items() if k != "per_second"}})
    lines += ["", "## 스트레스(고른 도착을 R 위로 계속)", "",
              "힙·GC = 샘플러 2초 표본(그 단계 서버 접근 기록 시각 안). 앱 지표 빈 표본 = 앱이 지표에 답하지 못한 표본 수.", "",
              "| 경우 | 단계 초당 | 보냄 | 성공 | 503 | 응답 없음 | p95 ms | p99 ms | qf / wt | 힙 최대 MiB | GC 횟수(Full) | GC 멈춤 합 초 | 앱 지표 빈 표본 |",
              "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    stress_out = []
    for c in cases:
        if c["mode"] != "stress":
            continue
        for st in c["stages"]:
            rows = access.get("%s-s%d" % (c["label"], st["stage"]), [])
            jv, diff = {}, None
            if rows:
                tb, te = min(r["begin"] for r in rows) / 1000.0, max(r["end"] for r in rows) / 1000.0
                jv = jvm_between(samples, tb, te)
                diff, _ = counters_between(samples, tb, te)
            lines.append("| %s | %d | %d | %d | %d | %d | %s | %s | %s | %s | %s(%s) | %s | %s |" % (
                c["label"], st["rate"], st["sent"], st["ok"], st["c503"], st["timeout"], fmt(st["p95_ms"]), fmt(st["p99_ms"]),
                ("%d / %d" % (diff.get("queue_full", 0), diff.get("wait_timeout", 0))) if diff is not None else "-",
                fmt(jv.get("heap_max_mib")), fmt(jv.get("gc_count")), fmt(jv.get("gc_major")), fmt(jv.get("gc_pause_s")),
                fmt(jv.get("app_down_samples"))))
            stress_out.append({"label": c["label"], **{k: v for k, v in st.items() if k != "per_second"}, "jvm": jv, "admission_rejected": diff})
        rec = c["recovery"]
        lines.append("")
        lines.append("- %s: 모든 단계 도달 %s. 마지막 단계(초당 %d)에서 회복 %s초(기준 p95 %sms, 한계 %sms)" % (
            c["label"], c["reached_all_stages"], c["stages"][-1]["rate"], fmt(rec["recovered_s"]), fmt(rec["baseline_p95_ms"]), fmt(rec["limit_ms"])))
    lines += ["", "## 스파이크(평소 부하 위 몰림, 비교: 평소 부하 없음)", "",
              "| 경우 | 평소 부하 초당 | 몰림 총수 | 창 ms | 몰림 성공 | 몰림 503 | 평소 부하(몰림 뒤) 성공 / 503 / 응답 없음 | 평소 부하 회복 초 | 탐침 회복 초(맥) |",
              "|---|---|---|---|---|---|---|---|---|"]
    for c in cases:
        if c["mode"] != "shape" or c["window_ms"] not in (100, 500) or c["retry_mode"] != "none" or c["scenario"] == "S4":
            continue
        b = c.get("base") or {}
        bo = b.get("outcome_after") or {}
        lines.append("| %s | %s | %d | %d | %d | %d | %s | %s | %s |" % (
            c["label"], b.get("rate", 0), c["n"], c["window_ms"], c["first"]["ok"], c["first"]["c503"],
            ("%d / %d / %d" % (bo["ok"], bo["c503"], bo["timeout"])) if bo else "-", fmt(b.get("recovered_s")),
            fmt((c.get("recovery_mac") or {}).get("recovered_s"))))
    lines += ["", "## 다시 시도(S3)", "", "| 경우 | 첫 503 | 다시 보냄 | 다시 보낸 시각 범위 ms | 다시 시도 성공 | 다시 시도 503 | 다시 시도 p95 ms |",
              "|---|---|---|---|---|---|---|"]
    for c in cases:
        if c["mode"] == "shape" and c["retry_mode"] != "none":
            lines.append("| %s | %d | %d | %s | %d | %d | %s |" % (c["label"], c["first"]["c503"], c["retry_sent"], c["retry_sent_span_ms"],
                                                                 c["retry"]["ok"], c["retry"]["c503"], fmt(c["p95_retry_ms"])))
    lines += ["", "## 서버에서 본 도착 분포(첫 시도, 첫 도착 기준 ms 칸별 요청 수)", ""]
    for s in summary:
        arr = s["server_arrival"]
        if arr:
            lines.append("- %s(창 %dms, %dms 칸): %s" % (s["label"], s["window_ms"], arr["bucket_ms"],
                                                     " ".join("%d:%d" % (k, v) for k, v in arr["histogram"])))
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    Path(a.out).with_suffix(".json").write_text(json.dumps({"shapes": summary, "stress": stress_out}, ensure_ascii=False, indent=1),
                                                encoding="utf-8")
    print("\n".join(lines))


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd")
    c = sub.add_parser("case")
    c.add_argument("--points", required=True)
    c.add_argument("--label", required=True)
    c.add_argument("--mode", choices=["rate", "shape", "stress"], required=True)
    c.add_argument("--n", type=int, required=True)
    c.add_argument("--window-ms", type=int, default=1000)
    c.add_argument("--duration-s", type=int, default=30)
    c.add_argument("--out-dir", required=True)
    c.add_argument("--name", default="")
    c.add_argument("--scenario", default="")
    c.add_argument("--retry", default="none")
    c.add_argument("--rate", type=int, default=None)
    c.add_argument("--plan-rate", type=int, default=None)
    c.add_argument("--base-rate", type=int, default=0)
    c.add_argument("--stress-rates", default="")
    c.add_argument("--hold-s", type=int, default=60)
    c.add_argument("--baseline-p95", type=float, default=None)
    pl = sub.add_parser("plan")
    pl.add_argument("--rate", type=int, required=True)
    r = sub.add_parser("report")
    r.add_argument("--mac", action="append", required=True)
    r.add_argument("--server", required=True)
    r.add_argument("--out", required=True)
    a = p.parse_args()
    if a.cmd == "case":
        cmd_case(a)
    elif a.cmd == "plan":
        cmd_plan(a)
    elif a.cmd == "report":
        cmd_report(a)
    else:
        p.print_help()
        sys.exit(2)


if __name__ == "__main__":
    main()
