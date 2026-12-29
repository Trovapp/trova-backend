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
import datetime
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
LATE_MS = 800  # #702: 서버에 이만큼 넘게 늦게 닿으면 "1초 늦은 요청"(SYN·SYN-ACK 첫 재전송 1초. GC 멈춤 150ms 안팎과 가른다)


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

def opt_float(v):
    return None if v in (None, "") else float(v)


def opt_int(v):
    return None if v in (None, "") else int(float(v))


def total_ms(r):
    """연결 맺기·막힘을 더한 걸린 시간(#702). k6 timings.duration은 보내기·기다리기·받기만 더해 새 연결의 SYN 재전송(약 1초)을 빼먹는다.
    연결 시간을 남기지 않은 예전 원본(#698)은 None."""
    if r.get("conn") is None or r.get("blk") is None:
        return None
    return r["dur"] + r["conn"] + r["blk"]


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
            row = {"sent": int(float(t.get("sent", 0))), "st": int(t.get("st", 0)), "dur": int(float(t.get("dur", data.get("value", 0)))),
                   "conn": opt_float(t.get("conn")), "blk": opt_float(t.get("blk")), "ts": opt_int(t.get("ts"))}
            if m == "req":
                row["ra"] = opt_int(t.get("ra"))  # #703: 받은 Retry-After 정수 초(없으면 None)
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
        # connect_ms·blocked_ms·sent_epoch_ms는 #702에서 뒤에 더했다(앞 열 순서는 그대로라 예전 원본을 읽는 도구가 깨지지 않는다).
        # retry_after_s는 #703에서 뒤에 더했다(받은 Retry-After 정수 초, req만).
        w.writerow(["kind", "i", "attempt", "stage", "sent_ms", "lag_ms", "status", "duration_ms", "connect_ms", "blocked_ms", "sent_epoch_ms",
                    "retry_after_s"])

        def extra(r):
            return ["" if r.get(k) is None else (round(r[k], 3) if k != "ts" else r[k]) for k in ("conn", "blk", "ts")]
        for r in reqs:
            w.writerow(["req", r["i"], r["att"], r["stg"], r["sent"], "" if r["lag"] is None else round(r["lag"], 2), r["st"], r["dur"]]
                       + extra(r) + ["" if r.get("ra") is None else r["ra"]])
        for kind, rows in (("probe", probes), ("base", bases)):
            for r in rows:
                w.writerow([kind, "", "", "", r["sent"], "", r["st"], r["dur"]] + extra(r) + [""])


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


def stress_segments(rates, hold_s, ramp_s=1):
    """arrival_mac.js 스트레스 단계와 같은 모양: 단계마다 ramp_s초 동안 앞 속도에서 다음 속도로 곧게 오르고 hold_s초 머문다
    (첫 단계는 startRate = 첫 속도라 평평). (길이 초, 시작 속도, 끝 속도) 목록."""
    segs, prev = [], rates[0] if rates else 0
    for r in rates:
        segs.append((ramp_s, prev, r))
        segs.append((hold_s, r, r))
        prev = r
    return segs


def stress_expected_count(rates, hold_s):
    return sum(d * (a + b) / 2.0 for d, a, b in stress_segments(rates, hold_s))


def stress_scheduled_ms(i, rates, hold_s):
    """k6 ramping-arrival-rate가 i번째(0부터) 반복을 시작할 예정 시각(시나리오 출발 기준 ms). 누적 도착 수가 i + 1이 되는 시각.
    맥 본 측정 스트레스 원본(raw/20261229-1429/mac/requests-stress.csv.gz)으로 골랐다: i + 1이면 단계마다 예정과의 차이 중앙값이
    45.0·45.8·46.5·47.5ms로 고르고, i로 두면 50.2·50.0·49.6·60.0ms로 느린 단계에서 한 칸(1 / 속도)만큼 어긋난다. 끝을 넘으면 None."""
    i = i + 1
    t0, done = 0.0, 0.0
    for d, a, b in stress_segments(rates, hold_s):
        seg = d * (a + b) / 2.0
        if done + seg >= i:
            k = i - done  # 이 구간 안에서 더 세야 하는 수: a t + (b - a) t^2 / (2d) = k
            if abs(b - a) < 1e-9:
                t = k / a if a else 0.0
            else:
                c2 = (b - a) / (2.0 * d)
                t = (-a + math.sqrt(max(0.0, a * a + 4 * c2 * k))) / (2 * c2)
            return (t0 + t) * 1000.0
        t0 += d
        done += seg
    return None


def stress_generator_check(firsts, dropped, rates, hold_s):
    """스트레스도 발생기가 밀렸는지 본다(#702). 예전에는 예정 시각이 없어 빠진 반복만 봤다.
    요청마다 예정과의 차이 = 보낸 시각 - 예정 시각(번호 i로 계산)으로 모양 경우와 같은 기준(흔들림 p99 10ms, 빠진 반복 0)을 쓰고,
    보낸 수는 계산한 수보다 구간 수(단계마다 오르기·머물기 2개)까지만 적거나 1건까지만 많아야 한다. k6가 구간 경계에서 소수점 아래를
    버려 한 구간에 한 건까지 덜 보낼 수 있다(맥 본 측정 스트레스: 8구간 50,808건 계산, 번호 0~50,803이 빈틈없이 50,804건)."""
    rows = []
    for r in firsts:
        sched = stress_scheduled_ms(r["i"], rates, hold_s) if r.get("i", -1) >= 0 else None
        rows.append({**r, "lag": None if sched is None else r["sent"] - sched})
    g = generator_check(rows, dropped, None)
    expected = int(math.floor(stress_expected_count(rates, hold_s)))
    g["expected"] = expected
    short_ok = len(stress_segments(rates, hold_s))
    if len(firsts) < expected - short_ok or len(firsts) > expected + 1:
        g["reasons"].append("보낸 수 %d, 계산한 수 %d" % (len(firsts), expected))
        g["valid"] = False
    return g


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


def retry_shape(rej, retries):
    """#703: 첫 503이 받은 Retry-After 분포, 다시 보낸 것의 재거절 비율, 다시 보낸 시각이 1초·100ms 칸에 가장 많이 몰린 수.
    정수 초 Retry-After면 같은 초 칸에 다시 오는 무리가 생기므로, 한 칸 최대가 동시 8 + 대기 100 = 108을 넘는지 본다."""
    hist = {}
    for r in rej:
        k = "none" if r.get("ra") is None else str(r["ra"])
        hist[k] = hist.get(k, 0) + 1

    def peak(step):
        b = {}
        for r in retries:
            b[r["sent"] // step] = b.get(r["sent"] // step, 0) + 1
        return max(b.values()) if b else 0

    def peak_sliding(width):
        s = sorted(r["sent"] for r in retries)
        best, j = 0, 0
        for k in range(len(s)):
            while s[k] - s[j] >= width:
                j += 1
            best = max(best, k - j + 1)
        return best
    c503 = sum(1 for r in retries if r["st"] == 503)
    return {"first_503_retry_after": dict(sorted(hist.items(), key=lambda kv: (kv[0] == "none", int(kv[0]) if kv[0] != "none" else 0))),
            "retry_rereject_pct": round(100.0 * c503 / len(retries), 1) if retries else None,
            "retry_peak_1s": peak(1000), "retry_peak_slide_1s": peak_sliding(1000), "retry_peak_slide_100ms": peak_sliding(100)}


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
           # #702: 예전 p95_ms는 k6 timings.duration(연결 맺기·막힘 뺌). p95_total_ms는 그 둘을 더한 값(새 방식), 예전 원본이면 None.
           "p95_total_ms": pct([x for x in (total_ms(r) for r in firsts) if x is not None], 95),
           "connect_p95_ms": pct([r["conn"] for r in firsts if r.get("conn") is not None], 95),
           "connect_max_ms": max([r["conn"] for r in firsts if r.get("conn") is not None], default=None),
           "blocked_max_ms": max([r["blk"] for r in firsts if r.get("blk") is not None], default=None),
           "connect_ge_800": sum(1 for r in firsts if (r.get("conn") or 0) >= LATE_MS),
           "p95_retry_ms": pct([r["dur"] for r in retries], 95),
           "client_fast_503": sum(1 for r in rej if r["dur"] < 1000), "client_slow_503": sum(1 for r in rej if r["dur"] >= MAX_WAIT_MS - 500),
           "first_503_sent_ms": min([r["sent"] for r in rej]) if rej else None,
           "retry_sent_span_ms": [min(r["sent"] for r in retries), max(r["sent"] for r in retries)] if retries else None,
           **retry_shape(rej, retries),
           "generator": (stress_generator_check(firsts, dropped, [int(x) for x in a.stress_rates.split(",")], a.hold_s)
                         if a.mode == "stress" else generator_check(firsts, dropped, a.n))}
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
    msg = "%s: 보냄 %d, 성공 %d, 503 %d(빠른 %d·10초 %d), 응답 없음 %d, p95 %sms(연결 포함 %sms), 발생기 %s(흔들림 p99 %sms)" % (
        a.label, g["sent"], fr["ok"], fr["c503"], row["client_fast_503"], row["client_slow_503"], fr["timeout"], row["p95_ms"],
        row["p95_total_ms"], "정상" if g["valid"] else ", ".join(g["reasons"]),
        None if g["lag_p99_ms"] is None else round(g["lag_p99_ms"], 1))
    if a.mode == "rate":
        msg += ", 처음/마지막 10초 p95 %s/%sms, 통과 %s" % (row["p95_head_ms"], row["p95_tail_ms"], row["pass"])
    elif a.mode == "stress":
        msg += ", 단계 " + " | ".join("초당 %d: 보냄 %d 성공 %d 503 %d 응답 없음 %d p95 %sms" % (
            st["rate"], st["sent"], st["ok"], st["c503"], st["timeout"], st["p95_ms"]) for st in row["stages"])
        msg += ", 회복 %s초(한계 %sms)" % (row["recovery"]["recovered_s"], row["recovery"]["limit_ms"])
    else:
        msg += ", 다시 시도 %d(성공 %d·503 %d), 회복(맥) %s초" % (row["retry_sent"], row["retry"]["ok"], row["retry"]["c503"],
                                                          row["recovery_mac"]["recovered_s"])
        if row["retry_sent"]:
            msg += ", 재거절 %s%%, 첫 503 Retry-After %s, 다시 보냄 1초 창 최대 %d·100ms 창 최대 %d" % (
                row["retry_rereject_pct"], row["first_503_retry_after"], row["retry_peak_slide_1s"], row["retry_peak_slide_100ms"])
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
    # #703 열(재거절 %·Retry-After 분포·몰림 최대)은 그 값을 남긴 원본에서만 붙인다. 예전 #698 요약은 다시 내도 그대로다.
    new = any("retry_rereject_pct" in c for c in cases if c["mode"] == "shape" and c["retry_mode"] != "none")
    head = "| 경우 | 첫 503 | 다시 보냄 | 다시 보낸 시각 범위 ms | 다시 시도 성공 | 다시 시도 503 | 다시 시도 p95 ms |"
    lines += ["", "## 다시 시도(S3)", "", head + (" 재거절 % | 첫 503 Retry-After | 다시 보냄 1초 창 최대 | 100ms 창 최대 |" if new else ""),
              "|---|---|---|---|---|---|---|" + ("---|---|---|---|" if new else "")]
    for c in cases:
        if c["mode"] == "shape" and c["retry_mode"] != "none":
            line = "| %s | %d | %d | %s | %d | %d | %s |" % (c["label"], c["first"]["c503"], c["retry_sent"], c["retry_sent_span_ms"],
                                                         c["retry"]["ok"], c["retry"]["c503"], fmt(c["p95_retry_ms"]))
            if new:
                line += " %s | %s | %s | %s |" % (fmt(c.get("retry_rereject_pct")),
                                                 " ".join("%s:%d" % kv for kv in (c.get("first_503_retry_after") or {}).items()) or "-",
                                                 fmt(c.get("retry_peak_slide_1s")), fmt(c.get("retry_peak_slide_100ms")))
            lines.append(line)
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


# ---------- 한 대(#702): 1초 늦은 요청과 연결 대기열 넘침 ----------

def late_requests(client_rows, server_rows, late_ms=LATE_MS):
    """첫 시도만. 서버 늦음 = 접근 기록 시작 시각 - k6가 보낸 벽시계 시각(같은 도커 가상 머신이라 시계가 같다).
    늦음이 late_ms 이상이면 '1초 늦은 요청'. 그중 k6 연결 맺기가 late_ms 이상인 것(SYN이 버려져 다시 감)과
    연결은 제때 맺었는데 서버가 늦게 읽은 것(마지막 ACK나 첫 데이터가 버려져 SYN-ACK를 다시 받음)을 나눠 센다."""
    srv_by_i = {r["i"]: r for r in server_rows if r["att"] == 1}
    delays, late, late_conn, unmatched = [], [], 0, 0
    for r in client_rows:
        if r["att"] != 1 or r.get("ts") is None:
            continue
        s = srv_by_i.get(r["i"])
        if s is None:
            unmatched += 1
            continue
        d = s["begin"] - r["ts"]
        delays.append(d)
        if d >= late_ms:
            late.append(r["i"])
            if (r.get("conn") or 0) >= late_ms:
                late_conn += 1
    return {"matched": len(delays), "unmatched": unmatched, "late": len(late), "late_in_connect": late_conn,
            "late_after_connect": len(late) - late_conn, "late_i": late, "delay_p50_ms": pct(delays, 50), "delay_p99_ms": pct(delays, 99),
            "delay_max_ms": max(delays) if delays else None,
            "late_delay_min_ms": min((d for d in delays if d >= late_ms), default=None),
            "late_delay_max_ms": max((d for d in delays if d >= late_ms), default=None)}


def overflow_relation(rounds):
    """판정(재기 전에 고정, 새 README 3절). rounds: 유효 회차마다 {"accept_count", "scenario", "late", "overflows"}.
    기본 대기열(100)·몰림(S2)에서 늦은 회차와 넘친 회차가 같고, 넘침 수가 늦은 요청 수 이상이며, 큰 대기열(1024)·몰림에서는 둘 다 0이면 맞음.
    늦은 요청이 있는데 넘침이 0인 회차가 하나라도 있거나 큰 대기열에서 늦은 요청이 생기면 틀림.
    기본 대기열 몰림에서 늦은 회차가 하나도 없으면 가리지 못함. 그 밖(넘쳤는데 늦지 않음, 넘침 수 < 늦은 수)은 일부 맞음."""
    small = [r for r in rounds if r["scenario"] == "S2" and r["accept_count"] < 496]
    big = [r for r in rounds if r["scenario"] == "S2" and r["accept_count"] >= 496]
    reasons = []
    late_no_overflow = [r for r in rounds if r["late"] > 0 and r["overflows"] == 0]
    big_late = [r for r in big if r["late"] > 0]
    if late_no_overflow:
        reasons.append("늦은 요청이 있는데 넘침 0인 회차 %d개" % len(late_no_overflow))
    if big_late:
        reasons.append("큰 대기열에서 늦은 요청이 생긴 회차 %d개" % len(big_late))
    if reasons:
        return {"verdict": "틀림", "reasons": reasons}
    if not any(r["late"] > 0 for r in small):
        return {"verdict": "가리지 못함", "reasons": ["기본 대기열 몰림에서 늦은 요청이 생긴 회차가 없다"]}
    partial = []
    overflow_no_late = [r for r in small + big if r["overflows"] > 0 and r["late"] == 0]
    if overflow_no_late:
        partial.append("넘쳤는데 늦은 요청이 없는 회차 %d개" % len(overflow_no_late))
    fewer = [r for r in small if r["late"] > 0 and r["overflows"] < r["late"]]
    if fewer:
        partial.append("넘침 수가 늦은 요청 수보다 적은 회차 %d개" % len(fewer))
    big_overflow = [r for r in big if r["overflows"] > 0]
    if big_overflow:
        partial.append("큰 대기열에서 넘친 회차 %d개" % len(big_overflow))
    if not big:
        partial.append("큰 대기열 회차가 없다")
    return {"verdict": "일부 맞음" if partial else "맞음", "reasons": partial}


def read_client_csv(path):
    rows = []
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if r["kind"] != "req":
                continue
            rows.append({"i": int(r["i"]), "att": int(r["attempt"]), "st": int(r["status"]), "dur": int(r["duration_ms"]),
                         "conn": opt_float(r.get("connect_ms")), "blk": opt_float(r.get("blocked_ms")), "ts": opt_int(r.get("sent_epoch_ms"))})
    return rows


# 측정에 쓰는 것(도커·WSL 가상 머신, 기록 도구). 그 밖의 프로세스가 회차 시각에 한 코어의 50% 넘게 쓰면 겹친 회차로 보고 빼고 다시 잰다.
MEASURE_NAMES = {"vmmem", "vmmemwsl", "wsl", "wslhost", "wslservice", "wslrelay", "com.docker.backend", "com.docker.build",
                 "docker", "docker desktop", "com.docker.dev-envs", "dockerd", "docker-sandbox", "typeperf", "tasklist", "powershell",
                 "conhost", "idle", "system", "registry", "memory compression", "secure system"}


def win_overlap(proc_log, t_begin, t_end, own_pids=(), core_frac=0.5):
    """win-procs.log('HH:MM:SS <표본 초>s 이름:PID:늘어난 CPU초 ...')에서 회차 시각(앞뒤 5초)에 걸친 표본 중,
    측정 밖 프로세스 하나가 한 코어의 core_frac 넘게 쓴 것. 측정 밖 = MEASURE_NAMES와 이 측정의 파이썬(own_pids, '*' 표시) 말고 전부."""
    hits = []
    if not Path(proc_log).exists():
        return hits
    day = datetime.datetime.fromtimestamp(t_begin).date()
    for line in Path(proc_log).read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) < 2:
            continue
        end = datetime.datetime.combine(day, datetime.datetime.strptime(parts[0], "%H:%M:%S").time()).timestamp()
        span = float(parts[1].rstrip("s"))
        if end < t_begin - 5 or end - span > t_end + 5:
            continue
        for item in parts[2:]:
            name, pid, cpu = item.rsplit(":", 2)
            if name.endswith("*") or int(pid) in own_pids or name.lower() in MEASURE_NAMES:
                continue
            if float(cpu) / span > core_frac:
                hits.append("%s %s:%s %.0f%%" % (parts[0], name, pid, float(cpu) / span * 100))
    return hits


def cmd_late(a):
    run = Path(a.run)
    cases = {}
    for line in (run / "cases.jsonl").read_text(encoding="utf-8").splitlines():
        if line.strip():
            c = json.loads(line)
            cases[c["label"]] = c
    nets = [json.loads(l) for l in (run / "net.jsonl").read_text(encoding="utf-8").splitlines() if l.strip()]
    blocks = [json.loads(l) for l in (run / "blocks.jsonl").read_text(encoding="utf-8").splitlines() if l.strip()]
    own = {b.get("run_local_pid") for b in blocks} | set(a.own_pid or [])
    hosts = read_host(run / "server")
    access = {}
    out_rows = []
    for n in nets:
        c = cases.get(n["label"])
        if c is None:
            continue
        ev = n["evidence"]
        if ev not in access:
            access[ev] = read_access_dir(run / "server" / ev)
        srows = access[ev].get(n["label"], [])
        crow = read_client_csv(run / ("requests-%s.csv.gz" % n["label"]))
        lr = late_requests(crow, srows)
        ap, cl = n["app"], n["client"]
        g = c["generator"]
        bad_host = [x for x in hosts if n["k6_start"] - 10 <= x["t"] <= n["k6_end"] + 10 and not x.get("ok", True)]
        overlap = win_overlap(run / "win-procs.log", n["k6_start"], n["k6_end"], own)
        excluded = []
        if a.judge_block and n["block"] not in a.judge_block:
            excluded.append("판정 밖 블록(시험·조정)")
        if not g["valid"]:
            excluded.append("발생기: " + ", ".join(g["reasons"]))
        if bad_host:
            excluded.append("호스트 조건")
        if overlap:
            excluded.append("다른 프로그램: " + "; ".join(overlap))
        f = c["first"]
        out_rows.append({"label": n["label"], "block": n["block"], "accept_count": n["accept_count"], "scenario": n["scenario"],
                         "n": c.get("n"), "window_ms": c.get("window_ms"), "excluded": excluded, "ok": f["ok"], "c503": f["c503"],
                         "timeout": f["timeout"], "late": lr["late"], "late_in_connect": lr["late_in_connect"],
                         "late_after_connect": lr["late_after_connect"], "late_delay_ms": [lr["late_delay_min_ms"], lr["late_delay_max_ms"]],
                         "delay_p50_ms": lr["delay_p50_ms"], "delay_p99_ms": lr["delay_p99_ms"], "matched": lr["matched"],
                         "unmatched": lr["unmatched"], "late_i": lr["late_i"],
                         "overflows": ap.get("TcpExt.ListenOverflows", 0), "listen_drops": ap.get("TcpExt.ListenDrops", 0),
                         "app_syn_retrans": ap.get("TcpExt.TCPSynRetrans", 0), "app_retrans_segs": ap.get("Tcp.RetransSegs", 0),
                         "client_syn_retrans": cl.get("TcpExt.TCPSynRetrans", 0), "client_retrans_segs": cl.get("Tcp.RetransSegs", 0),
                         "p95_old_ms": c.get("p95_ms"), "p95_total_ms": c.get("p95_total_ms"), "connect_max_ms": c.get("connect_max_ms"),
                         "generator_lag_p99_ms": g.get("lag_p99_ms"), "k6_start": n["k6_start"]})
    valid = [r for r in out_rows if not r["excluded"] and r["scenario"] in ("S1", "S2")]
    rel = overflow_relation(valid)
    lines = ["# 몰림 때 1초 늦은 도착: 늦은 요청과 연결 대기열 넘침(#702, 한 대 자동 요약)", "",
             "늦은 요청 = 서버 접근 기록 시작 시각 - k6가 보낸 시각이 %dms 이상인 첫 시도. 넘침 = 앱 컨테이너 TcpExt.ListenOverflows 차이(몰림 앞뒤)." % LATE_MS,
             "연결 중 = 그중 k6 연결 맺기가 %dms 이상(SYN이 버려짐), 연결 뒤 = 연결은 맺었는데 서버가 늦게 읽음(ACK·첫 데이터가 버려짐)." % LATE_MS, "",
             "| 경우 | 대기열 | 상황 | 제외 | 성공 | 503 | 늦은 요청(연결 중 / 연결 뒤) | 늦음 ms | 넘침 | ListenDrops | 앱 SYN 재전송 | k6 SYN 재전송 | p95 예전 / 연결 포함 ms | 서버 늦음 p50 / p99 ms |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in out_rows:
        lines.append("| %s | %d | %s | %s | %d | %d | %d (%d / %d) | %s | %d | %d | %d | %d | %s / %s | %s / %s |" % (
            r["label"], r["accept_count"], r["scenario"], "; ".join(r["excluded"]) or "-", r["ok"], r["c503"], r["late"],
            r["late_in_connect"], r["late_after_connect"],
            "-" if r["late_delay_ms"][0] is None else "%d~%d" % tuple(r["late_delay_ms"]), r["overflows"], r["listen_drops"],
            r["app_syn_retrans"], r["client_syn_retrans"], fmt(r["p95_old_ms"]), fmt(r["p95_total_ms"]), fmt(r["delay_p50_ms"]),
            fmt(r["delay_p99_ms"])))
    lines += ["", "## 판정(유효 S1·S2 회차, 재기 전에 고정한 규칙)", "", "- %s%s" % (rel["verdict"], (": " + "; ".join(rel["reasons"])) if rel["reasons"] else "")]
    for acc in sorted({r["accept_count"] for r in valid}):
        for sc in ("S1", "S2"):
            rs = [r for r in valid if r["accept_count"] == acc and r["scenario"] == sc]
            if rs:
                lines.append("- 대기열 %d · %s: 유효 %d회, 늦은 회차 %d, 넘친 회차 %d, 503 %s, 늦은 요청 %s, 넘침 %s" % (
                    acc, sc, len(rs), sum(1 for r in rs if r["late"]), sum(1 for r in rs if r["overflows"]),
                    "·".join(str(r["c503"]) for r in rs), "·".join(str(r["late"]) for r in rs), "·".join(str(r["overflows"]) for r in rs)))
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    Path(a.out).with_suffix(".json").write_text(json.dumps({"cases": out_rows, "relation": rel}, ensure_ascii=False, indent=1), encoding="utf-8")
    print("\n".join(lines))


def read_access_dir(evidence):
    """read_access와 같지만 폴더를 바로 받는다(한 대 시험은 앱을 다시 만들 때마다 기록 폴더가 다르다)."""
    tmp = Path(evidence)
    by_label = {}
    for p in sorted(tmp.glob("access*.log")) + sorted(tmp.glob("access*.log.gz")):
        opener = gzip.open if p.suffix == ".gz" else open
        with opener(p, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                m = ACCESS.match(line.strip())
                if not m or "?t=" not in m.group(5):
                    continue
                q = dict(kv.split("=", 1) for kv in m.group(5).split("?", 1)[1].split("&") if "=" in kv)
                by_label.setdefault(q.get("t", "?"), []).append({"begin": int(m.group(1)), "end": int(m.group(2)), "st": int(m.group(3)),
                                                                 "i": int(q.get("i", -1)), "att": int(q.get("a", 1))})
    return by_label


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
    lt = sub.add_parser("late")
    lt.add_argument("--run", required=True)
    lt.add_argument("--out", required=True)
    lt.add_argument("--own-pid", type=int, action="append", help="이 측정의 파이썬(server.py sampler 등) PID. 겹침 판정에서 뺀다")
    lt.add_argument("--judge-block", action="append", help="판정에 쓰는 블록(주지 않으면 전부). 다른 블록은 표에 남기고 '판정 밖'으로 뺀다")
    a = p.parse_args()
    if a.cmd == "late":
        cmd_late(a)
    elif a.cmd == "case":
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
