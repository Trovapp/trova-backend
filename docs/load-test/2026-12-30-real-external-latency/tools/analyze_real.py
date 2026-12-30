"""가짜 외부 API를 운영 기록 분포에 맞춘 시험(#712) 결과 합치기. 표준 라이브러리만. 지난 시험의 dig_server.py를 import해 쓴다(고치지 않음).

  python analyze_real.py --mac <맥 밤 결과 폴더> --server <Windows 밤 결과 폴더> --out ../results/summary.md

폴더 모양: <맥>/<묶음>/requests-<묶음>-ramp.csv.gz(M2) 또는 requests-<묶음>-100.csv.gz(S2·S3), start-signal.txt
           <서버>/<묶음>/server/{server-samples.jsonl.gz, evidence/gc.log.gz, evidence/egress-summary.json, fake-real.json,
           api-call-logs.csv.gz}
판정과 구간(재기 전에 고정, README 3절과 같다. 결과를 보고 바꾸지 않는다)
- 요청 표는 SSE와 준비 요청을 뺀 첫 시도 기준이다. "전체 p95"는 첫 시도 전부, "성공만 p95"는 2xx·3xx만.
- M2 단계: 묶음 첫 요청부터 (오르는 10초 + 150초)씩, 앞 10초는 뺀다. 50, 100, 150, 200명.
- S2·S3 구간: 가짜 서버 시각표의 실제 시각. before = t0+60초 ~ 상황 시작(앞 60초는 오르기와 예열이라 뺌),
  fault = 상황 시작 ~ 끝, after = 끝 ~ 마지막 요청.
- 돌아오는 시간(S3, S2도 같이 적음): 상황이 끝난 뒤 10초 칸마다 전체 p95와 오류 비율(503 + 그 밖의 5xx + 응답 없음)을 보고,
  잇달아 세 칸(30초)이 before의 p95 x 1.2 이하이고 오류 비율이 before + 0.5%p 이하가 된 첫 칸의 시작까지 초. 끝까지 없으면 "돌아오지 않음".
- 다시 시도한 횟수: 가짜 서버가 받은 시도 수(종류·구간별)와 시험 DB api_call_logs의 attempts 합 - 줄 수. 둘 다 적는다.
- M3: 묶음마다 바깥으로 나가려 한 패킷 수(egress-summary.json)와 가짜 서버의 모르는 호스트 수. 0이어야 한다.
"""
import argparse
import csv
import gzip
import json
import math
import re
import sys
from collections import defaultdict
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "2026-12-30-all-features" / "tools"))
import dig_server  # noqa: E402  지난 시험 도구(고치지 않음)

M2_BUNDLES = ["fixed-1", "real-1", "fixed-2", "real-2"]
BA_BEFORE, BA_AFTER = ["before-1", "before-2"], ["real-1", "real-2"]  # 전후(#714): 같은 실제 분포·씨앗·흐름, JAR만 다름
TRIP_FEATURES = {"trip_edit", "trip_place_edit", "mix_memo", "mix_order"}  # 여행 고치기·여행 장소 고치기(섞은 흐름 안)
UNLIMITED = [re.compile(x) for x in (  # ApiAdmissionFilter.UNLIMITED와 같은 경로(입장 칸을 잡지 않음). 카탈로그 키의 {..}를 x로 바꿔 맞춘다
    r"^GET /api/trips/[^/]+/events$", r"^POST /api/conversations/[^/]+/messages/stream$",
    r"^GET /api/(places|trip-places|saved-places)/[^/]+/photos$", r"^POST /api/conversations/[^/]+/messages$",
    r"^GET /api/(places|trip-places|saved-places)/[^/]+/details$", r"^GET /api/places/search$", r"^POST /api/recommendations$",
    r"^GET /api/trip-places/[^/]+/alternatives$", r"^POST /api/trips/[^/]+/days/[^/]+/weather-check$", r"^GET /api/admin/analytics/.+$")]
M2_STAGES = [(50, 150), (100, 150), (150, 150), (200, 150)]
FEATURE_NAMES = {"mix_home": "홈", "mix_trip": "여행 보기", "mix_place": "장소 상세·사진", "mix_memo": "메모", "mix_order": "순서",
                 "mix_gap": "빈 시간 추천", "mix_alt": "대안", "mix_pending": "분석 진행 보기"}
GAP_API = "GET /api/trips/{tripId}/days/{day}/gap-recommendations"


def pct(v, p):
    if not v:
        return None
    s = sorted(v)
    return s[min(len(s) - 1, max(0, int(math.ceil(p * len(s))) - 1))]


def rows(path):
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if r["prep"] == "1" or "[sse]" in r["api"] or "/events" in r["api"]:
                continue
            r["t"] = datetime.fromisoformat(r["ts"]).timestamp()
            r["ms"] = float(r["ms"] or 0)
            r["st"] = int(r["st"] or 0)
            r["att"] = int(r["att"] or 1)
            yield r


def all_rows(path):
    """준비 요청과 다시 보낸 요청까지 모든 요청(입장 칸 처리량 계산용). SSE는 뺀다."""
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if "[sse]" in r["api"] or "/events" in r["api"]:
                continue
            yield datetime.fromisoformat(r["ts"]).timestamp(), r["api"], int(r["st"] or 0)


def admitted(api):
    key = re.sub(r"\{[^}]+\}", "x", api.split("?")[0])
    return key.startswith(("GET /api", "POST /api", "PATCH /api", "PUT /api", "DELETE /api")) and not any(u.match(key) for u in UNLIMITED)


def summ(rs):
    first = [r for r in rs if r["att"] == 1]
    n = len(first)
    if not n:
        return {"n": 0}
    ok = [r["ms"] for r in first if 200 <= r["st"] < 400]
    c = defaultdict(int)
    for r in first:
        c[r["st"]] += 1
    err = sum(v for k, v in c.items() if k == 0 or k >= 500)
    return {"n": n, "p50_ok": pct(ok, .5), "p95_ok": pct(ok, .95), "p95_all": pct([r["ms"] for r in first], .95),
            "c503_pct": round(100.0 * c.get(503, 0) / n, 2),
            "c5xx_pct": round(100.0 * sum(v for k, v in c.items() if k >= 500 and k != 503) / n, 2),
            "timeout_pct": round(100.0 * c.get(0, 0) / n, 2), "err_pct": round(100.0 * err / n, 2),
            "c4xx_pct": round(100.0 * sum(v for k, v in c.items() if 400 <= k < 500) / n, 2),
            "codes": {str(k): v for k, v in sorted(c.items())}, "retried_503": len(rs) - n}


def fmt(v):
    if v is None:
        return "-"
    return f"{v:,.0f}" if isinstance(v, (int, float)) and abs(v) >= 10 else str(v)


def mac_csv(mac, bundle):
    d = Path(mac) / bundle
    got = sorted(d.glob("requests-*.csv.gz"))
    return got[0] if got else None


def server_dir(server, bundle):
    return Path(server) / bundle / "server"


def load_samples(sd):
    p = sd / "server-samples.jsonl.gz"
    return dig_server.load(str(sd)) if p.exists() else []


GC_PAT = re.compile(r"^\[([^\]]+)\].*GC\(\d+\) Pause (Young|Full) \(([^)]*)\) (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms")


def gc_events(sd):
    p = sd / "evidence" / "gc.log.gz"
    out = []
    if not p.exists():
        return out
    for line in gzip.open(p, "rt", encoding="utf-8", errors="replace"):
        m = GC_PAT.search(line)
        if m:
            t = datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()
            out.append((t, m.group(2), int(m.group(5)), float(m.group(7))))
    return out


def gc_window(ev, a, b):
    w = [x for x in ev if a <= x[0] <= b]
    pause = sum(x[3] for x in w) / 1000.0
    full = [x for x in w if x[1] == "Full"]
    return {"full": len(full), "young": len(w) - len(full), "pause_s": round(pause, 1),
            "pause_pct": round(100.0 * pause / (b - a), 1) if b > a else None}


def full_share(samples, a, b):
    """표본 중 DB 연결 10/10, 입장 8/8인 비율(%)."""
    H = 'pool="HikariPool-1"'
    w = [s for s in samples if a <= s["t"] <= b and s.get("app")]
    if not w:
        return None, None
    db = sum(1 for s in w if (s["app"].get(f"hikaricp_connections_active{{{H}}}") or 0) >= (s["app"].get(f"hikaricp_connections_max{{{H}}}") or 10))
    adm = sum(1 for s in w if (s["app"].get('trova_admission_active{application="trova-backend"}') or 0) >= 8)
    return round(100.0 * db / len(w)), round(100.0 * adm / len(w))


def server_window(samples, ev, a, b):
    s = dig_server.summarize(samples, a, b) if samples else {"samples": 0}
    g = gc_window(ev, a, b)
    dbf, admf = full_share(samples, a, b)
    return {"db_active_mean": s.get("hikari_active_mean"), "db_pending_mean": s.get("hikari_pending_mean"),
            "db_acquire_ms": s.get("hikari_acquire_ms_mean"), "db_full_pct": dbf,
            "adm_active_mean": s.get("adm_active_mean"), "adm_waiting_mean": s.get("adm_waiting_mean"), "adm_full_pct": admf,
            "adm_rejected": s.get("adm_rejected"), "app_cpu": s.get("app_cpu_pct_mean"), "heap_max": s.get("heap_max_mib"),
            "full_gc": g["full"], "gc_pause_pct": g["pause_pct"], "samples": s.get("samples")}


def per_api_server(samples, a, z, apis):
    """여행 쓰기 API(메서드 + uri)별 서버 처리 시간 평균과 요청당 DB 문장 수. 앱 지표 두 개 모두 method·uri 꼬리표가 있다.
    uri 이름은 앱 쪽({tripId} 등)이라 자리표시를 x로 바꿔 맞춘다."""
    w = [x for x in samples if a <= x["t"] <= z and x.get("app")]
    if len(w) < 2:
        return {}
    f, l = w[0]["app"], w[-1]["app"]
    norm = lambda u: re.sub(r"\{[^}]+\}", "x", u)
    out = {}
    for api in apis:
        method, path = api.split(" ", 1)
        key = norm(path.split("?")[0])
        def tot(prefix):
            return sum((l.get(k) or 0) - (f.get(k) or 0) for k in l
                       if k.startswith(prefix) and f'method="{method}"' in k
                       and any(norm(u) == key for u in re.findall(r'uri="([^"]+)"', k)))
        hn, hs = tot("http_server_requests_seconds_count"), tot("http_server_requests_seconds_sum")
        cn, cs = tot("trova_db_queries_per_request_count"), tot("trova_db_queries_per_request_sum")
        out[api] = {"n": hn, "server_ms_mean": round(hs / hn * 1000) if hn else None, "db_q_per_req": round(cs / cn, 1) if cn else None}
    return out


def knee(stages):
    """느려지기 시작(지난 시험 3절): 단계 p95(전체)가 앞 단계의 2배를 넘거나 1초를 넘은 첫 사용자 수."""
    prev = None
    for users, v in stages.items():
        p = v["req"].get("p95_all")
        if p is not None and (p > 1000 or (prev and p > 2 * prev)):
            return users
        prev = p
    return None


def m2(mac, server, bundles):
    out = {}
    for b in bundles:
        p = mac_csv(mac, b)
        if not p:
            out[b] = None
            continue
        R = list(rows(p))
        A = list(all_rows(p))
        sd = server_dir(server, b)
        samples, ev = load_samples(sd), gc_events(sd)
        trip_apis = sorted({r["api"] for r in R if r["f"] in TRIP_FEATURES})
        t = min(r["t"] for r in R)
        stages = {}
        for users, secs in M2_STAGES:
            a, z = t + 10, t + 10 + secs
            w = [r for r in R if a <= r["t"] < z]
            srv = server_window(samples, ev, a, z)
            arrived = [x for x in A if a <= x[0] < z and admitted(x[1])]
            adm_rps = sum(1 for x in arrived if x[2] != 503) / secs
            arr_rps = len(arrived) / secs
            srv["adm_hold_ms_est"] = round(1000 * srv["adm_active_mean"] / adm_rps) if adm_rps and srv["adm_active_mean"] is not None else None
            srv["adm_wait_ms_est"] = round(1000 * srv["adm_waiting_mean"] / arr_rps) if arr_rps and srv["adm_waiting_mean"] is not None else None
            stages[users] = {"req": summ(w), "srv": srv,
                             "by_f": {f: summ([r for r in w if r["f"] == f]) for f in sorted({r["f"] for r in w})},
                             "trip_api": {api: summ([r for r in w if r["api"] == api and r["f"] in TRIP_FEATURES]) for api in trip_apis},
                             "trip_uri_server": per_api_server(samples, a, z, trip_apis)}
            t += 10 + secs
        out[b] = {"stages": stages, "knee": knee(stages)}
    return out


def differs(before, after):
    """2회씩이라 회차 사이 흔들림보다 작은 차이는 차이로 보지 않는다(README 3절).
    두 쪽 회차 범위가 겹치지 않고, 평균 차이가 두 쪽 회차 차이 중 큰 것보다 클 때만 차이."""
    b = [x for x in before if x is not None]
    a = [x for x in after if x is not None]
    if len(b) < 2 or len(a) < 2:
        return "판정 못함"
    spread = max(max(b) - min(b), max(a) - min(a))
    gap = sum(a) / len(a) - sum(b) / len(b)
    if (min(a) > max(b) or max(a) < min(b)) and abs(gap) > spread:
        return "줄어듦" if gap < 0 else "늘어남"
    return "차이 아님"


def phases_of(sd):
    p = sd / "fake-real.json"
    if not p.exists():
        return None, None
    fr = json.loads(p.read_text(encoding="utf-8"))
    sc = fr.get("scenario") or {}
    eps = {x["name"]: x["epoch"] for x in sc.get("planned_epochs") or []}
    return eps, fr


def db_shift(sd, t0):
    """api_call_logs.created_at은 앱이 LocalDateTime.now()(서비스 시간대)로 넣는 시간대 없는 값이라 거둘 때 UTC로 읽혀
    시간 단위로 밀린다(밤 측정에서 9시간). 묶음 시작 t0와 첫 줄의 차이를 가장 가까운 시간 단위로 반올림해 뺀다."""
    p = sd / "api-call-logs.csv.gz"
    if not p.exists():
        return 0
    with gzip.open(p, "rt", encoding="utf-8") as f:
        ts = [float(r["t"]) for r in csv.DictReader(f)]
    return round((min(ts) - t0) / 3600) * 3600 if ts else 0


def calls_by_op(sd, a, b, shift=0):
    """시험 DB api_call_logs(지어낸 데이터)에서 구간 안 호출 수, 시도 합, 끝내 실패. shift는 db_shift 값."""
    p = sd / "api-call-logs.csv.gz"
    out = defaultdict(lambda: {"calls": 0, "attempts": 0, "failed": 0})
    if not p.exists():
        return {}
    with gzip.open(p, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            t = float(r["t"]) - shift
            if a <= t < b:
                o = out[r["provider"] + " " + r["operation"]]
                o["calls"] += 1
                o["attempts"] += int(r["attempts"] or 1)
                o["failed"] += 0 if r["success"] in ("t", "true", "True") else 1
    for v in out.values():
        v["retries"] = v["attempts"] - v["calls"]
    return dict(out)


def recovery(R, before, end_fault, last):
    """상황이 끝난 뒤 돌아오기까지 초(3절 정의)."""
    p95_lim = (before.get("p95_all") or 0) * 1.2
    err_lim = (before.get("err_pct") or 0) + 0.5
    buckets = []
    t = end_fault
    while t + 10 <= last:
        buckets.append((t, summ([r for r in R if t <= r["t"] < t + 10])))
        t += 10
    good = [b[1].get("n", 0) > 0 and (b[1]["p95_all"] or 0) <= p95_lim and b[1]["err_pct"] <= err_lim for b in buckets]
    for i in range(len(good) - 2):
        if good[i] and good[i + 1] and good[i + 2]:
            return round(buckets[i][0] - end_fault)
    return None


def scenario(mac, server, b):
    p = mac_csv(mac, b)
    sd = server_dir(server, b)
    eps, fr = phases_of(sd)
    if not p or not eps:
        return None
    R = list(rows(p))
    names = list(eps)
    t0, t_fault, t_after = eps[names[0]], eps[names[1]], eps[names[2]]
    last = max(r["t"] for r in R)
    win = {"before": (t0 + 60, t_fault), "fault": (t_fault, t_after), "after": (t_after, last)}
    samples, ev = load_samples(sd), gc_events(sd)
    shift = db_shift(sd, t0)
    out = {"phases": {k: [round(v[0]), round(v[1])] for k, v in win.items()}, "fault_name": names[1], "by": {}, "db_shift_s": shift}
    for k, (a, z) in win.items():
        w = [r for r in R if a <= r["t"] < z]
        by_f = {f: summ([r for r in w if r["f"] == f]) for f in sorted({r["f"] for r in w})}
        by_f["mix_trip(빈 시간 추천 뺌)"] = summ([r for r in w if r["f"] == "mix_trip" and r["api"] != GAP_API])
        by_api = {api: summ([r for r in w if r["api"] == api]) for api in sorted({r["api"] for r in w})}
        out["by"][k] = {"all": summ(w), "by_f": by_f, "by_api": by_api, "srv": server_window(samples, ev, a, z),
                        "calls": calls_by_op(sd, a, z, shift)}
    out["fake_by_phase"] = {kind: v.get("by_phase") for kind, v in (fr.get("kinds") or {}).items()}
    out["recovery_s"] = recovery(R, out["by"]["before"]["all"], t_after, last)
    rec_f = {}
    for f in sorted({r["f"] for r in R}):
        Rf = [r for r in R if r["f"] == f]
        rec_f[f] = recovery(Rf, summ([r for r in Rf if win["before"][0] <= r["t"] < win["before"][1]]), t_after, last)
    out["recovery_by_f_s"] = rec_f
    sig = Path(mac) / b / "start-signal.txt"
    if sig.exists():
        txt = sig.read_text().split()
        if len(txt) == 2 and txt[0] == "ok":
            out["signal_to_t0_s"] = round(t0 - float(txt[1]), 1)
    return out


def m3(server, bundles):
    out = {}
    for b in bundles:
        sd = server_dir(server, b)
        e = sd / "evidence" / "egress-summary.json"
        s = sd / "fake-stats.json"
        eg = json.loads(e.read_text(encoding="utf-8")).get("egress_attempts") if e.exists() else None
        st = json.loads(s.read_text(encoding="utf-8")) if s.exists() else {}
        unknown = sum(v for k, v in st.items() if k.startswith("unknown") or k == "gemini_unknown")
        out[b] = {"egress_attempts": eg, "fake_unknown": unknown}
    return out


def ba_md(m):
    """전후(#714) 표. before-1·2(되돌린 JAR) 대 real-1·2(지금 main), 같은 실제 분포·씨앗·흐름."""
    L = ["", "## 여행 쓰기 전후(#714): before-1·2 대 real-1·2", ""]
    if not all(m.get(b) for b in BA_BEFORE + BA_AFTER):
        return L + ["결과 없음(네 묶음 중 빠진 것이 있음)."]
    st = lambda b, u: m[b]["stages"][u]
    L += ["판정은 3절 기준: 두 쪽 회차 범위가 겹치지 않고 평균 차이가 회차 차이보다 클 때만 차이로 적는다.", "",
          "### API별 성공만 p50 / p95 ms (before-1, before-2 → real-1, real-2)", "",
          "| 사용자 | API | 성공 수(b1,b2,r1,r2) | p50 | p50 판정 | p95 | p95 판정 | 503 % |", "|---|---|---|---|---|---|---|---|"]
    apis = sorted({a for b in BA_BEFORE + BA_AFTER for u in st(b, 100)["trip_api"] for a in [u]})
    for users, _ in M2_STAGES:
        for api in apis:
            v = [st(b, users)["trip_api"].get(api) or {} for b in BA_BEFORE + BA_AFTER]
            ok_n = [int(x.get("n", 0) * (1 - (x.get("c503_pct") or 0) / 100)) if x.get("n") else 0 for x in v]
            p50 = [x.get("p50_ok") for x in v]
            p95 = [x.get("p95_ok") for x in v]
            L.append(f"| {users} | {api} | {ok_n} | {[fmt(x) for x in p50[:2]]} → {[fmt(x) for x in p50[2:]]} | {differs(p50[:2], p50[2:])} | "
                     f"{[fmt(x) for x in p95[:2]]} → {[fmt(x) for x in p95[2:]]} | {differs(p95[:2], p95[2:])} | "
                     f"{[x.get('c503_pct') for x in v]} |")
    L += ["", "### 서버(단계 평균)", "",
          "| 사용자 | 값 | before-1, before-2 | real-1, real-2 | 판정 |", "|---|---|---|---|---|"]
    keys = [("adm_hold_ms_est", "입장 칸 잡는 시간 추정 ms(평균 칸 ÷ 들어간 요청/초)"), ("adm_wait_ms_est", "입장 대기 추정 ms(평균 대기 ÷ 온 요청/초)"),
            ("adm_active_mean", "입장 칸 평균"), ("adm_full_pct", "입장 8/8 표본 %"), ("adm_waiting_mean", "입장 대기 평균"),
            ("db_active_mean", "DB 연결 평균"), ("db_full_pct", "DB 10/10 표본 %"), ("db_acquire_ms", "연결 얻기 ms")]
    for users, _ in M2_STAGES:
        for k, label in keys:
            b = [st(x, users)["srv"].get(k) for x in BA_BEFORE]
            a = [st(x, users)["srv"].get(k) for x in BA_AFTER]
            L.append(f"| {users} | {label} | {b} | {a} | {differs(b, a)} |")
        b = [st(x, users)["req"].get("c503_pct") for x in BA_BEFORE]
        a = [st(x, users)["req"].get("c503_pct") for x in BA_AFTER]
        L.append(f"| {users} | 503 % (전체 요청) | {b} | {a} | {differs(b, a)} |")
        b = [st(x, users)["req"].get("p95_ok") for x in BA_BEFORE]
        a = [st(x, users)["req"].get("p95_ok") for x in BA_AFTER]
        L.append(f"| {users} | 전체 성공만 p95 ms | {b} | {a} | {differs(b, a)} |")
    L += ["", "### 여행 쓰기 API 서버 처리 시간과 DB 문장 수(사용자 100명, 앱 지표)", "",
          "| API | before-1, before-2 서버 ms | real-1, real-2 서버 ms | before DB 문장/요청 | real DB 문장/요청 |", "|---|---|---|---|---|"]
    uris = sorted({u for b in BA_BEFORE + BA_AFTER for u in st(b, 100)["trip_uri_server"]})
    for u in uris:
        g = lambda b, k: (st(b, 100)["trip_uri_server"].get(u) or {}).get(k)
        L.append(f"| {u} | {[g(b, 'server_ms_mean') for b in BA_BEFORE]} | {[g(b, 'server_ms_mean') for b in BA_AFTER]} | "
                 f"{[g(b, 'db_q_per_req') for b in BA_BEFORE]} | {[g(b, 'db_q_per_req') for b in BA_AFTER]} |")
    L += ["", "느려지기 시작: before " + str([m[b]["knee"] for b in BA_BEFORE]) + ", real " + str([m[b]["knee"] for b in BA_AFTER])
          + ". DB 문장 수는 앱 지표라 변경 기록의 두 문장과 COMMIT을 세지 않는다(ADR 0082)."]
    return L


def write_md(res, out):
    L = ["# #712 결과 요약(analyze_real.py가 만듦)", ""]
    L += ["## M2 섞은 흐름, 고정 지연과 실제 분포", "",
          "| 묶음 | 사용자 | 첫 시도 | 전체 p95 | 성공만 p95 | 503 % | 그 밖의 5xx % | DB 연결 평균 | DB 10/10 표본 % | 연결 얻기 ms | 입장 평균 | 입장 8/8 표본 % | 입장 대기 평균 | Full GC | GC 멈춤 % | 앱 CPU % |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for b, got in res["m2"].items():
        if not got:
            L.append(f"| {b} | 결과 없음 |" + " |" * 15)
            continue
        for users, v in got["stages"].items():
            q, s = v["req"], v["srv"]
            L.append(f"| {b} | {users} | {q.get('n')} | {fmt(q.get('p95_all'))} | {fmt(q.get('p95_ok'))} | {q.get('c503_pct')} | {q.get('c5xx_pct')} | "
                     f"{s['db_active_mean']} | {s['db_full_pct']} | {s['db_acquire_ms']} | {s['adm_active_mean']} | {s['adm_full_pct']} | "
                     f"{s['adm_waiting_mean']} | {s['full_gc']} | {s['gc_pause_pct']} | {s['app_cpu']} |")
    L += ["", "## S1 사용자 100명 단계, 기능별(성공만 p50 / p95 ms, 503 %)", "",
          "| 기능 | " + " | ".join(M2_BUNDLES) + " |", "|---|" + "---|" * len(M2_BUNDLES)]
    feats = sorted({f for got in res["m2"].values() if got for f in got["stages"][100]["by_f"]})
    for f in feats:
        cells = []
        for b in M2_BUNDLES:
            got = res["m2"].get(b)
            v = got["stages"][100]["by_f"].get(f) if got else None
            cells.append(f"{fmt(v.get('p50_ok'))} / {fmt(v.get('p95_ok'))}, {v.get('c503_pct')}" if v and v.get("n") else "-")
        L.append(f"| {FEATURE_NAMES.get(f, f)} | " + " | ".join(cells) + " |")
    L += ["", "느려지기 시작한 사용자 수: " + ", ".join(f"{b} {(g or {}).get('knee') or '없음(200명까지)'}" for b, g in res["m2"].items())]
    L += ba_md(res["m2"])
    for b in ("s2", "s3"):
        v = res.get(b)
        L += ["", f"## {b.upper()} ({v['fault_name'] if v else '결과 없음'})", ""]
        if not v:
            continue
        L += [f"구간(서버 시각): {json.dumps(v['phases'])}. 시작 신호부터 시각표까지 {v.get('signal_to_t0_s', '-')}초. "
              f"돌아오는 시간(전체): {str(v['recovery_s']) + '초' if v['recovery_s'] is not None else '돌아오지 않음'}.", "",
              "| 기능 | before 성공만 p95 / 전체 p95 / 503 % / 오류 % | fault | after | 돌아오는 시간 초 |", "|---|---|---|---|---|"]
        for f in sorted(v["by"]["fault"]["by_f"]):
            cells = []
            for k in ("before", "fault", "after"):
                q = v["by"][k]["by_f"].get(f) or {}
                cells.append(f"{fmt(q.get('p95_ok'))} / {fmt(q.get('p95_all'))} / {q.get('c503_pct')} / {q.get('err_pct')}" if q.get("n") else "-")
            rec = v["recovery_by_f_s"].get(f, "-")
            L.append(f"| {FEATURE_NAMES.get(f, f)} | " + " | ".join(cells) + f" | {rec if rec is not None else '돌아오지 않음'} |")
        L += ["", "| 서버 | before | fault | after |", "|---|---|---|---|"]
        for key in ("db_active_mean", "db_full_pct", "adm_active_mean", "adm_full_pct", "adm_waiting_mean", "full_gc", "gc_pause_pct", "app_cpu"):
            L.append(f"| {key} | " + " | ".join(str(v["by"][k]["srv"].get(key)) for k in ("before", "fault", "after")) + " |")
        L += ["", "응답 상태(첫 시도 수, fault 구간, API별):", ""]
        for api, q in sorted(v["by"]["fault"]["by_api"].items()):
            L.append(f"- {api}: {json.dumps(q.get('codes'))}")
        L += ["", "외부 호출(시험 DB api_call_logs, fault 구간): 호출 / 다시 시도(attempts 합 - 줄 수) / 끝내 실패.",
              "Google 호출은 앱이 시도 수를 남기지 않아(attempts 1) 다시 시도는 아래 가짜 서버 시도 수와 이 줄 수의 차이로 본다.",
              f"시험 DB 시각은 {v.get('db_shift_s', 0)}초 밀려 있어 빼고 잘랐다(db_shift).", ""]
        for op, c in sorted(v["by"]["fault"]["calls"].items()):
            L.append(f"- {op}: {c['calls']} / {c['retries']} / {c['failed']}")
        L += ["", "가짜 서버가 받은 시도(구간별 상태 수):", ""]
        for kind, bp in sorted(v["fake_by_phase"].items()):
            L.append(f"- {kind}: {json.dumps(bp, ensure_ascii=False)}")
    L += ["", "## M3 바깥 호출", "", "| 묶음 | 바깥으로 나가려 한 패킷 | 가짜 서버 모르는 호출 |", "|---|---|---|"]
    for b, v in res["m3"].items():
        L.append(f"| {b} | {v['egress_attempts']} | {v['fake_unknown']} |")
    Path(out).write_text("\n".join(L) + "\n", encoding="utf-8")


KEY_APIS = ["POST /api/conversations/{sessionId}/messages", "GET /api/places/{id}/details", "POST /api/recommendations",
            GAP_API, "GET /api/trip-places/{id}/alternatives"]  # Gemini·Google 응답을 요청 안에서 기다리는 API(P3)


def extra(mac, bundles):
    """결과를 보고 더한 표(판정 기준은 바꾸지 않음). 묶음 전체 첫 시도의 4xx·5xx·응답 없음을 상태와 API별로,
    그리고 M2 묶음의 50·100명 단계(첫 320초)에서 외부 응답을 기다리는 API의 성공만 p50·p95·최대."""
    out = {}
    for b in bundles:
        p = mac_csv(mac, b)
        if not p:
            continue
        R = [r for r in rows(p) if r["att"] == 1]
        bad = defaultdict(int)
        for r in R:
            if r["st"] == 0 or r["st"] >= 400:
                bad[(r["st"], r["api"])] += 1
        t = min(r["t"] for r in R)
        low = [r for r in R if r["t"] < t + 320]
        key = {}
        for api in KEY_APIS:
            ok = [r["ms"] for r in low if r["api"] == api and 200 <= r["st"] < 400]
            key[api] = {"n": len(ok), "p50": pct(ok, .5), "p95": pct(ok, .95), "max": max(ok) if ok else None}
        out[b] = {"bad": {f"{k[0]} {k[1]}": v for k, v in sorted(bad.items())}, "key_low": key}
    return out


def extra_md(ex):
    L = ["", "## 더 본 표(결과를 보고 더함, 판정 기준과 상관없음)", "",
         "### 외부 응답을 기다리는 API, 사용자 50·100명 단계(묶음 첫 320초) 성공만 p50 / p95 / 최대 ms (성공 수)", "",
         "| API | " + " | ".join(b for b in ex if b in M2_BUNDLES) + " |", "|---|" + "---|" * sum(1 for b in ex if b in M2_BUNDLES)]
    for api in KEY_APIS:
        cells = []
        for b in ex:
            if b not in M2_BUNDLES:
                continue
            k = ex[b]["key_low"][api]
            cells.append(f"{fmt(k['p50'])} / {fmt(k['p95'])} / {fmt(k['max'])} ({k['n']})" if k["n"] else "-")
        L.append(f"| {api} | " + " | ".join(cells) + " |")
    L += ["", "### 4xx·5xx·응답 없음(0), 묶음 전체 첫 시도, 상태와 API별 수", ""]
    for b, v in ex.items():
        L.append(f"- {b}: " + ", ".join(f"{k} {n}" for k, n in v["bad"].items() if not k.startswith("503 ")))
        n503 = sum(n for k, n in v["bad"].items() if k.startswith("503 "))
        L.append(f"  - 503 합 {n503}: " + ", ".join(f"{k[4:]} {n}" for k, n in sorted(v["bad"].items(), key=lambda x: -x[1])[:8] if k.startswith("503 ")) + " 외")
    return L


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mac", required=True)
    ap.add_argument("--server", required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    res = {"m2": m2(a.mac, a.server, M2_BUNDLES + BA_BEFORE), "s2": scenario(a.mac, a.server, "s2"), "s3": scenario(a.mac, a.server, "s3"),
           "m3": m3(a.server, M2_BUNDLES + BA_BEFORE + ["s2", "s3"])}
    res["extra"] = extra(a.mac, M2_BUNDLES + BA_BEFORE + ["s2", "s3"])
    Path(a.out).with_suffix(".json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    write_md(res, a.out)
    with open(a.out, "a", encoding="utf-8") as f:
        f.write("\n".join(extra_md(res["extra"])) + "\n")
    print("썼다:", a.out)


if __name__ == "__main__":
    main()
