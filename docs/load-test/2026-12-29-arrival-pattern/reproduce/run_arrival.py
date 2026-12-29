"""요청 도착 모양 시험(#698) 한 회차. run_all.sh가 회차마다 부른다(사람 입력 없음). 표준 라이브러리만.

4단계 run_burst.py(안에서 3단계 run_heavy.py)를 import해서 기동·seed·예열·0.125 CPU 전환·docker stats 표본·로그 가리기를 그대로 쓴다.
compose는 3단계 파일 + 이 폴더 compose.override.yml, 프로젝트 trova-arrival-698. JAR는 run_all.sh가 만든 main.jar 하나, JVM 설정은 c5.

한 회차 순서: 깨끗이 내림 → 기동(1 CPU) → seed → 예열(1 CPU) → 0.125 CPU → 60초 쉼 → 길들이기(초당 5건 20초, 결과에 안 씀)
→ [상태 파일에 버티는 초당 요청 수(R)가 없으면] 초당 요청 수 찾기(고른 도착 30초씩) → 경우들(사이 20초 쉼) → 로그 저장 → 내림.
경우마다: 앱 지표 누적값(앞) → 가짜 외부 API 호출 수(앞) → k6(arrival.js, --out json) → 앱 지표 누적값(뒤) → 가짜 외부 API(뒤)
→ k6 점에서 요청마다 보낸 시각·예정과의 차이·상태·걸린 시간을 CSV로 줄이고 원래 JSON은 지운다.
앱 지표는 Prometheus(15초 표본)가 아니라 앱 컨테이너 안에서 /actuator/prometheus를 경우 앞뒤로 직접 읽어 뺀다(경우 사이에만 읽음).
사용: python run_arrival.py --rep 1 --order fwd --out <절대 경로> --state <상태 JSON> --deadline <epoch초>
"""
import argparse
import csv
import gzip
import json
import math
import os
import re
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
MEMDIET = HERE.parents[2] / "memory-diet"
BURST = MEMDIET / "04-burst" / "reproduce"
HEAVY = MEMDIET / "03-heavy-limits" / "reproduce"
sys.path.insert(0, str(BURST))
import run_burst as rb  # noqa: E402

rh = rb.rh
PROJECT = "trova-arrival-698"
FILES = ["-f", str(HEAVY / "compose.yml"), "-f", str(HERE / "compose.override.yml")]
rb.PROJECT = rh.PROJECT = PROJECT
rb.FILES = FILES
log = rb.log

SLOTS = 8          # app.admission.max-concurrent 기본값(바꾸지 않음)
QUEUE = 100        # app.admission.max-queue 기본값
MAX_WAIT_MS = 10000
COOLDOWN = 20
PRE_S = 10
PROBE_S = 60
RATE_S = 30
# 버티는 초당 요청 수 판정: 거절·응답 없음·5xx 0, 부하 발생기 밀림 없음, p95 1초 이하, 마지막 10초 p95가 처음 10초의 2배+100ms 이하(줄이 자라지 않음).
RATE_P95_MS = 1000
# 부하 발생기 판정(S4): 빠진 반복 0, 보낸 수 = 정한 수, 예정 시각과의 차이 p99 10ms 이하.
LAG_P99_MS = 10
# 결과를 보기 전에 정한 기준(코디네이터 2026-12-29): 띄우기 전 8GB 이상은 run_all.sh가 본다. 측정 중에는 에뮬레이터 0개,
# 남은 메모리 4.5GB 이상(복제 컨테이너가 약 3.5~4GB를 쓴다). 벗어나거나 k6가 정한 시각에 못 보낸 경우는 빼고 한 번 다시 잰다(S4는 일부러 만든 것이라 다시 재지 않음).
CASE_MIN_AVAIL_MB = int(os.environ.get("CASE_MIN_AVAIL_MB", "4500"))
# SMOKE=1: 복제 환경이 처음부터 끝까지 도는지만 본다(초당 요청 수 찾기 없이 R=20으로 두고 가장 짧은 경우 하나). 결과로 쓰지 않는다.
SMOKE = os.environ.get("SMOKE") == "1"


def dc(*args, env=None, check=True, timeout=900):
    return rb.dc(*args, env=env, check=check, timeout=timeout)


def k6_run(env, label, extra, limit):
    args = ["docker", "compose", *FILES, "-p", PROJECT, "--profile", "load", "run", "--rm", "-e", f"LABEL={label}"]
    for k, v in extra.items():
        args += ["-e", f"{k}={v}"]
    args += ["k6", "run", "--quiet", "--out", f"json=/out/points-{label}.json", "/arrival/arrival.js"]
    p = subprocess.Popen(args, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    p.limit = limit
    return rb.k6_wait(p)


METRIC = re.compile(r'^(trova_admission_rejected_total|http_server_requests_seconds_count)\{([^}]*)\}\s+([0-9.eE+-]+)$', re.M)
LABEL_RE = re.compile(r'(\w+)="([^"]*)"')


def app_counters(env):
    """앱 컨테이너 안에서 /actuator/prometheus를 읽어 거절 사유별·경로/상태별 누적값. 경우 사이(부하 없을 때)에만 부른다."""
    code = "import urllib.request;print(urllib.request.urlopen('http://localhost:8080/actuator/prometheus',timeout=30).read().decode())"
    r = rh.exec_app(env, "python3", "-c", code, timeout=90)
    out = {"rejected": {}, "requests": {}}
    for m in METRIC.finditer(r.stdout or ""):
        labels = dict(LABEL_RE.findall(m.group(2)))
        value = float(m.group(3))
        if m.group(1) == "trova_admission_rejected_total":
            out["rejected"][labels.get("reason", "?")] = value
        elif labels.get("uri", "").startswith("/api/"):
            key = f"{labels.get('uri')} {labels.get('status')}"
            out["requests"][key] = out["requests"].get(key, 0) + value
    if not out["rejected"]:
        out["error"] = f"지표를 읽지 못함 rc={r.returncode} {(r.stderr or '')[-200:]}"
    return out


def diff(before, after):
    keys = set(before) | set(after)
    return {k: round(after.get(k, 0) - before.get(k, 0)) for k in sorted(keys) if round(after.get(k, 0) - before.get(k, 0))}


def mock_stats():
    try:
        return rh.get_json(rh.MOCK + "/__stats")
    except Exception as e:
        return {"error": type(e).__name__}


def shrink_points(out, label):
    """k6 --out json에서 req·probe_req 점만 골라 CSV(gz)로. 원래 JSON은 지운다(크고, 필요한 값은 모두 CSV에 있다)."""
    src = out / f"points-{label}.json"
    rows = {"req": [], "probe_req": []}
    if not src.exists():
        return rows
    with src.open(encoding="utf-8") as f:
        for line in f:
            if '"Point"' not in line or ('"req"' not in line and '"probe_req"' not in line):
                continue
            d = json.loads(line)
            if d.get("metric") not in rows:
                continue
            t = d["data"].get("tags") or {}
            rows[d["metric"]].append({"sent": int(t.get("sent", 0)), "lag": float(t["lag"]) if t.get("lag") not in (None, "") else None,
                                      "st": int(t.get("st", 0)), "att": int(t.get("att", 1)), "dur": int(t.get("dur", round(d["data"]["value"]))),
                                      "wait": int(t.get("wait", 0))})
    for k in rows:
        rows[k].sort(key=lambda r: (r["sent"], r["att"]))
    with gzip.open(out / f"requests-{label}.csv.gz", "wt", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["kind", "sent_ms", "lag_ms", "status", "attempt", "duration_ms", "waiting_ms"])
        for k in ("req", "probe_req"):
            for r in rows[k]:
                w.writerow([k, r["sent"], "" if r["lag"] is None else round(r["lag"], 2), r["st"], r["att"], r["dur"], r["wait"]])
    src.unlink()
    return rows


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, max(0, math.ceil(p / 100 * len(s)) - 1))]


def classify(st):
    return "timeout" if st == 0 else "ok" if st < 400 else "c503" if st == 503 else "c5xx" if st >= 500 else "c4xx"


def outcome(rows):
    c = {k: 0 for k in ["ok", "c4xx", "c503", "c5xx", "timeout"]}
    for r in rows:
        c[classify(r["st"])] += 1
    return c


def queue_timeline(reqs, probes, step=10):
    """클라이언트 쪽 추정 대기열: 보낸 뒤 응답을 받기 전인 요청 수 − 동시 처리 8. 바로 거절된 503(걸린 시간 1초 미만)은 줄에 서지 않았으므로 뺀다.
    처리 시간도 들어가므로 실제 대기 수보다 조금 크게 나올 수 있다(상한 100을 넘는 값은 100으로 자른다)."""
    spans = [(r["sent"], r["sent"] + r["dur"]) for r in reqs + probes if not (r["st"] == 503 and r["dur"] < 1000)]
    if not spans:
        return {"max": 0, "first_full_ms": None, "series_100ms": []}
    t0 = min(s for s, _ in spans)
    t1 = max(e for _, e in spans)
    events = []
    for s, e in spans:
        events.append((s, 1))
        events.append((e, -1))
    events.sort()
    series, inflight, i, mx, first_full = [], 0, 0, 0, None
    t = t0
    while t <= t1 + step:
        while i < len(events) and events[i][0] <= t:
            inflight += events[i][1]
            i += 1
        q = min(QUEUE, max(0, inflight - SLOTS))
        mx = max(mx, q)
        if q >= QUEUE and first_full is None:
            first_full = t
        if (t - t0) % 100 == 0:
            series.append([t, q])
        t += step
    return {"max": mx, "first_full_ms": first_full, "series_100ms": series}


def recovery(probes):
    """탐침(1초마다, 출발 기준 k+0.5초)이 몰림 전 수준으로 돌아온 첫 초. 기준 = 몰림 전 탐침 걸린 시간 최대, 한계 = max(기준×2, 100ms).
    그 초부터 끝까지 모든 탐침이 성공이고 한계 이하인 첫 k(출발 뒤 초, 1초 단위)."""
    pre = [r["dur"] for r in probes if r["sent"] < 0 and r["st"] == 200]
    base = max(pre) if pre else None
    limit = max(2 * base, 100) if base is not None else 100
    after = sorted((r for r in probes if r["sent"] >= 0), key=lambda r: r["sent"])
    per_s = [{"s": r["sent"] // 1000, "dur": r["dur"], "st": r["st"]} for r in after]
    rec = None
    for i, r in enumerate(per_s):
        if all(x["st"] == 200 and x["dur"] <= limit for x in per_s[i:]):
            rec = r["s"]
            break
    worst = max(per_s, key=lambda x: x["dur"]) if per_s else None
    return {"baseline_max_ms": base, "limit_ms": limit, "recovered_s": rec, "worst_probe": worst, "per_second": per_s}


def generator_check(k6sum, firsts, n, window_ms):
    """S4 판정: 정한 시각에 보냈는가. 어긋나면 valid=False와 까닭."""
    m = k6sum.get("metrics", {})
    dropped = (m.get("dropped_iterations", {}).get("values", {}) or {}).get("count", 0)
    # k6의 시나리오 시작 시각과 첫 반복 사이에 몇 ms 일정한 차이가 있어(빈 스크립트로 확인: 모든 반복에 같은 값) 가장 작은 차이를 빼고 흔들림만 본다.
    raw_lags = [r["lag"] for r in firsts if r["lag"] is not None]
    lags = [x - min(raw_lags) for x in raw_lags] if raw_lags else []
    sent = [r["sent"] for r in firsts]
    reasons = []
    if dropped:
        reasons.append(f"빠진 반복 {dropped:.0f}")
    if len(firsts) != n:
        reasons.append(f"보낸 수 {len(firsts)} ≠ {n}")
    p99 = pct(lags, 99)
    if p99 is not None and p99 > LAG_P99_MS:
        reasons.append(f"예정과의 차이 p99 {p99:.1f}ms > {LAG_P99_MS}ms")
    buckets = {}
    for s in sent:
        buckets[s // 10 * 10] = buckets.get(s // 10 * 10, 0) + 1
    return {"valid": not reasons, "reasons": reasons, "dropped": dropped, "sent": len(firsts),
            "lag_offset_ms": min(raw_lags) if raw_lags else None, "lag_p50_ms": pct(lags, 50), "lag_p99_ms": p99, "lag_max_ms": max(lags) if lags else None,
            "sent_first_ms": min(sent) if sent else None, "sent_last_ms": max(sent) if sent else None,
            "sent_per_10ms": sorted(buckets.items()) if window_ms <= 1000 else None}


def run_case(env, out, label, extra, n, window_ms):
    t0 = time.time()
    before, mock0 = app_counters(env), mock_stats()
    text = k6_run(env, label, extra, (PROBE_S if extra.get("MODE") == "shape" else RATE_S) + 240)
    (out / f"k6-{label}.log").write_text(text, encoding="utf-8")
    after, mock1 = app_counters(env), mock_stats()
    t1 = time.time()
    path = out / f"k6-{label}.json"
    k6sum = json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}
    pts = shrink_points(out, label)
    reqs, probes = pts["req"], pts["probe_req"]
    firsts = [r for r in reqs if r["att"] == 1]
    retries = [r for r in reqs if r["att"] == 2]
    first_ok = [r["dur"] for r in firsts if r["st"] == 200]
    rej = [r for r in firsts if r["st"] == 503]
    row = {"label": label, "extra": extra, "n": n, "window_ms": window_ms, "t0": t0, "t1": t1,
           "first": outcome(firsts), "retry": outcome(retries), "retry_sent": len(retries),
           "p50_ms": pct([r["dur"] for r in firsts], 50), "p95_ms": pct([r["dur"] for r in firsts], 95),
           "p95_ok_ms": pct(first_ok, 95), "max_ok_ms": max(first_ok) if first_ok else None,
           "p95_retry_ms": pct([r["dur"] for r in retries], 95),
           "client_qf": sum(1 for r in rej if r["dur"] < 1000), "client_wt": sum(1 for r in rej if r["dur"] >= MAX_WAIT_MS - 500),
           "first_503_sent_ms": min((r["sent"] for r in rej), default=None),
           "retry_sent_span_ms": [min(r["sent"] for r in retries), max(r["sent"] for r in retries)] if retries else None,
           "server_rejected": diff(before["rejected"], after["rejected"]), "server_requests": diff(before["requests"], after["requests"]),
           "counter_errors": [x.get("error") for x in (before, after) if x.get("error")],
           "external_calls": diff({k: v for k, v in mock0.items() if isinstance(v, (int, float))},
                                  {k: v for k, v in mock1.items() if isinstance(v, (int, float))}),
           "generator": generator_check(k6sum, firsts, n, window_ms),
           "queue": queue_timeline(reqs, probes), "recovery": recovery(probes) if probes else None,
           "probe": outcome(probes), "host_avail_mb": rb_host_avail(), "host_emulators": host_emulators()}
    row["host_cpu_pct"] = host_cpu()
    row["host_ok"] = row["host_emulators"] == 0 and (row["host_avail_mb"] or 0) >= CASE_MIN_AVAIL_MB
    # 1초 창별 처리(성공 응답이 끝난 시각 기준) — 처리량(μ) 추정용.
    done = {}
    for r in reqs:
        if r["st"] == 200:
            s = (r["sent"] + r["dur"]) // 1000
            done[s] = done.get(s, 0) + 1
    row["ok_done_per_s"] = sorted(done.items())
    return row


def host_cpu():
    """호스트 CPU 평균(%, 2초 간격 5번). 경우가 끝난 직후(부하 없는 쉼 동안)에 잰다."""
    try:
        r = subprocess.run(["typeperf", r"\Processor(_Total)\% Processor Time", "-si", "2", "-sc", "5"], capture_output=True, timeout=40)
    except (OSError, subprocess.TimeoutExpired):
        return None
    vals = []
    for line in (r.stdout or b"").decode("utf-8", errors="replace").splitlines():
        parts = line.replace('"', "").split(",")
        if len(parts) == 2:
            try:
                vals.append(float(parts[1]))
            except ValueError:
                pass
    return round(sum(vals) / len(vals), 1) if vals else None


def host_emulators():
    """에뮬레이터 프로세스 수(경우 끝마다). 0이 아니면 그 경우를 결과에서 뺀다."""
    try:
        r = subprocess.run(["tasklist", "/FO", "CSV", "/NH"], capture_output=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    text = (r.stdout or b"").decode("utf-8", errors="replace").lower()
    return sum(1 for line in text.splitlines() if line.startswith('"qemu-system-x86_64.exe"') or line.startswith('"emulator.exe"'))


def rb_host_avail():
    try:
        r = subprocess.run(["typeperf", r"\Memory\Available MBytes", "-sc", "1"], capture_output=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    for line in (r.stdout or b"").decode("utf-8", errors="replace").splitlines():
        parts = line.replace('"', "").split(",")
        if len(parts) == 2:
            try:
                return round(float(parts[1]))
            except ValueError:
                pass
    return None


def rate_pass(row):
    f = row["first"]
    ok = (f["c503"] == 0 and f["timeout"] == 0 and f["c5xx"] == 0 and row["generator"]["valid"]
          and (row["p95_ms"] or 0) <= RATE_P95_MS)
    head, tail = row.get("p95_head_ms"), row.get("p95_tail_ms")
    if ok and head is not None and tail is not None and tail > 2 * head + 100:
        ok = False
    return ok


def find_rate(env, out, a, meta, sampler, cases):
    """고른 도착 30초씩. 5에서 두 배씩 올려 처음 실패한 곳을 찾고, 통과·실패 사이를 두 번 반으로 나눈다."""
    tried = {}

    def trial(rate):
        label = f"r{a.rep}-rate-{rate}"
        sampler.stage = label
        log(f"초당 {rate}건 {RATE_S}초")
        row = run_case(env, out, label, {"MODE": "rate", "RATE": rate, "DURATION_S": RATE_S}, rate * RATE_S, 1000)
        reqs = json_rows(out, label)
        head = [r["dur"] for r in reqs if r["att"] == 1 and r["sent"] < 10000]
        tail = [r["dur"] for r in reqs if r["att"] == 1 and r["sent"] >= (RATE_S - 10) * 1000]
        row["p95_head_ms"], row["p95_tail_ms"] = pct(head, 95), pct(tail, 95)
        row["kind"] = "rate"
        row["rate"] = rate
        row["pass"] = rate_pass(row)
        cases.append(row)
        save(out, cases)
        log(f"  초당 {rate}건: 통과 {row['pass']}, 성공 {row['first']['ok']}, 503 {row['first']['c503']}, p95 {row['p95_ms']}ms,"
            f" 처음/마지막 10초 p95 {row['p95_head_ms']}/{row['p95_tail_ms']}ms, 발생기 {row['generator']['reasons'] or '정상'}")
        tried[rate] = row["pass"]
        sampler.stage = f"cooldown-rate-{rate}"
        time.sleep(COOLDOWN)
        return row["pass"]

    rate, good, bad = 5, None, None
    while rate <= 320 and time.time() + 200 < a.deadline:
        if trial(rate):
            good = rate
            rate *= 2
        else:
            bad = rate
            break
    if good is None:
        meta["rate_note"] = "초당 5건도 통과하지 못함"
        return 5
    if bad is None:
        return good
    for _ in range(2):
        mid = (good + bad) // 2
        if mid in (good, bad) or time.time() + 200 > a.deadline:
            break
        if trial(mid):
            good = mid
        else:
            bad = mid
    meta["rate_search"] = tried
    return good


def json_rows(out, label):
    rows = []
    path = out / f"requests-{label}.csv.gz"
    if not path.exists():
        return rows
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if r["kind"] == "req":
                rows.append({"sent": int(r["sent_ms"]), "att": int(r["attempt"]), "dur": int(r["duration_ms"]), "st": int(r["status"])})
    return rows


def save(out, cases):
    (out / "cases.json").write_text(json.dumps(cases, ensure_ascii=False, indent=1, default=str), encoding="utf-8")


def plan(rate, order):
    """R(버티는 초당 요청 수)로 몰림 크기를 정한다.
    N1 = R + 8 + 80: 1초에 고르게 보내면 계산상 줄이 80까지만 찬다(거절 0, S1 기준). 같은 N1을 500ms·100ms에 몰면 넘친다.
    N2 = 2 × N1: 1초에 고르게 보내도 넘치는 크기. 다시 시도(S3)는 N2를 100ms에 몰 때 잰다(거절이 충분히 나와야 두 번째 몰림이 보인다).
    S4는 N1을 100ms에 보내되 VU를 10개만 줘서 부하 발생기가 정한 시각에 못 보내게 만든다."""
    n1 = rate + SLOTS + 80
    n2 = 2 * n1
    shapes = [1000, 500, 100]
    if order == "rev":
        shapes = shapes[::-1]
    cases = []
    for n, tag in ((n1, "n1"), (n2, "n2")):
        for w in shapes:
            cases.append({"name": f"{tag}-w{w}", "n": n, "window_ms": w, "retry": "none", "scenario": "S1" if (tag == "n1" and w == 1000) else "S2" if w == 100 else "shape"})
    retries = ["sync", "jitter"] if order == "fwd" else ["jitter", "sync"]
    for rt in retries:
        cases.append({"name": f"n2-w100-retry-{rt}", "n": n2, "window_ms": 100, "retry": rt, "scenario": "S3"})
    cases.append({"name": "n1-w100-vus10", "n": n1, "window_ms": 100, "retry": "none", "vus": 10, "scenario": "S4"})
    return {"rate": rate, "n1": n1, "n2": n2, "cases": cases}


def predict(n, window_ms, mu):
    """유체 근사 예상값. 도착 λ = n / W, 처리 μ. 줄(대기+처리 중)은 (λ − μ)t로 자라 108(8+100)에서 차고, 그 뒤 넘는 몫은 거절된다."""
    w = window_ms / 1000
    lam = n / w
    if lam <= mu:
        return {"reject": 0, "fill_ms": None, "peak_queue": 0, "drain_s": round(max(0, n - mu * w) / mu, 1) if mu else None}
    fill = (SLOTS + QUEUE) / (lam - mu)
    reject = max(0.0, n - mu * w - (SLOTS + QUEUE))
    in_sys = min(SLOTS + QUEUE, n - mu * w)
    return {"reject": round(reject), "reject_ratio": round(reject / n, 3), "fill_ms": round(fill * 1000) if fill < w else None,
            "peak_queue": round(max(0, in_sys - SLOTS)), "drain_s": round(w + in_sys / mu, 1) if mu else None,
            "max_wait_s": round((QUEUE) / mu, 1) if mu else None}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--order", choices=["fwd", "rev"], required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--state", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    state_path = Path(a.state)
    state = json.loads(state_path.read_text(encoding="utf-8")) if state_path.exists() else {}
    env = dict(os.environ, EVIDENCE_DIR=str(out), APP_JAR="main", BURST_DIR=str(BURST), SEED4_DIR=str(BURST), ARRIVAL_DIR=str(HERE))
    jar_info = Path(os.environ["JAR_DIR"]) / "main.txt"
    meta = {"rep": a.rep, "order": a.order, "started": time.time(), "jar_info": jar_info.read_text().strip() if jar_info.exists() else None,
            "app_memory": os.environ.get("APP_MEMORY"), "app_extra_env": Path(os.environ["APP_EXTRA_ENV"]).read_text().strip(),
            "host_avail_mb_start": rb_host_avail()}
    sampler = rh.StatsSampler(env, out / "docker-stats.jsonl")
    procs = rb.ProcSampler(env, out / "procs.jsonl")
    cases = []
    try:
        log(f"회차 {a.rep}({a.order}): 깨끗이 내림")
        rb.boot_and_warm(env, out, meta, sampler, procs, f"arrival{a.rep}")
        rb.go_idle(env, out, meta, sampler, procs)
        sampler.stage = procs.stage = "tame"
        k6_run(env, f"r{a.rep}-tame", {"MODE": "rate", "RATE": 5, "DURATION_S": 20}, 260)
        for p in out.glob(f"points-r{a.rep}-tame.json"):
            p.unlink()
        time.sleep(COOLDOWN)
        if SMOKE:
            state.setdefault("rate", 20)
        if "rate" not in state:
            state["rate"] = find_rate(env, out, a, meta, sampler, cases)
            state["rate_found_in_rep"] = a.rep
            state_path.write_text(json.dumps(state, ensure_ascii=False, indent=1), encoding="utf-8")
        p = plan(state["rate"], a.order)
        if SMOKE:
            p["cases"] = [c for c in p["cases"] if c["name"] == "n1-w100"]
        meta["plan"] = p
        log(f"버티는 초당 요청 수 R={p['rate']}, N1={p['n1']}, N2={p['n2']}")
        for c in p["cases"]:
            if time.time() + PROBE_S + 200 > a.deadline:
                meta["stopped"] = f"시간 상한으로 {c['name']} 전에 멈춤"
                break
            label = f"r{a.rep}-{c['name']}"
            sampler.stage = procs.stage = label
            extra = {"MODE": "shape", "N": c["n"], "WINDOW_MS": c["window_ms"], "PRE_S": PRE_S, "PROBE_S": PROBE_S, "RETRY": c["retry"]}
            if c.get("vus"):
                extra["VUS"] = c["vus"]
            log(f"경우 {label}: {c['n']}건을 {c['window_ms']}ms에, 다시 시도 {c['retry']}")
            row = run_case(env, out, label, extra, c["n"], c["window_ms"])
            if c["scenario"] != "S4" and not (row["generator"]["valid"] and row["host_ok"]):
                row.update({"kind": "excluded", "name": c["name"], "scenario": c["scenario"], "retry_mode": c["retry"]})
                cases.append(row)
                save(out, cases)
                log(f"  뺌(발생기 {row['generator']['reasons'] or '정상'}, 호스트 에뮬레이터 {row['host_emulators']}·남은 {row['host_avail_mb']}MB) — 쉬고 한 번 다시 잼")
                time.sleep(COOLDOWN)
                label = label + "-again"
                row = run_case(env, out, label, extra, c["n"], c["window_ms"])
            row.update({"kind": "shape", "name": c["name"], "scenario": c["scenario"], "retry_mode": c["retry"], "vus": c.get("vus")})
            row["predict"] = predict(c["n"], c["window_ms"], p["rate"])
            state_running = rh.app_state(env)
            row["app_running"] = bool(state_running.get("Running"))
            cases.append(row)
            save(out, cases)
            g = row["generator"]
            log(f"  성공 {row['first']['ok']}, 503 {row['first']['c503']}(qf {row['server_rejected'].get('queue_full', 0)}·wt {row['server_rejected'].get('wait_timeout', 0)}),"
                f" 응답 없음 {row['first']['timeout']}, p95 {row['p95_ms']}ms, 줄 최대(추정) {row['queue']['max']}, 회복 {(row['recovery'] or {}).get('recovered_s')}초,"
                f" 다시 시도 {row['retry_sent']}건(성공 {row['retry']['ok']}·503 {row['retry']['c503']}), 외부 호출 {row['external_calls'] or 0},"
                f" 발생기 {'정상' if g['valid'] else g['reasons']} (차이 p99 {g['lag_p99_ms']}ms)")
            if not row["app_running"]:
                meta["stopped"] = f"{c['name']}에서 앱 종료"
                break
            sampler.stage = procs.stage = f"cooldown-{c['name']}"
            time.sleep(COOLDOWN)
    except Exception as e:  # 실패도 기록하고 내린다.
        meta["error"] = f"{type(e).__name__}: {e}"
        log("오류:", meta["error"])
    finally:
        sampler.stop_flag.set()
        procs.stop_flag.set()
        meta["final_state"] = rh.app_state(env)
        try:
            meta["log_counts"] = rh.save_logs(env, out)
            meta["fake_external_calls_total"] = mock_stats()
        except Exception as e:
            meta["collect_error"] = type(e).__name__
        meta["host_avail_mb_end"] = rb_host_avail()
        meta["finished"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
        save(out, cases)
        dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        log(f"회차 {a.rep} 끝: 경우 {len(cases)}개, {meta.get('stopped', '모두 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()
