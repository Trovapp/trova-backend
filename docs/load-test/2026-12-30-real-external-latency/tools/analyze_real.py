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


def m2(mac, server):
    out = {}
    for b in M2_BUNDLES:
        p = mac_csv(mac, b)
        if not p:
            out[b] = None
            continue
        R = list(rows(p))
        sd = server_dir(server, b)
        samples, ev = load_samples(sd), gc_events(sd)
        t = min(r["t"] for r in R)
        stages = {}
        for users, secs in M2_STAGES:
            a, z = t + 10, t + 10 + secs
            w = [r for r in R if a <= r["t"] < z]
            stages[users] = {"req": summ(w), "srv": server_window(samples, ev, a, z),
                             "by_f": {f: summ([r for r in w if r["f"] == f]) for f in sorted({r["f"] for r in w})}}
            t += 10 + secs
        out[b] = stages
    return out


def phases_of(sd):
    p = sd / "fake-real.json"
    if not p.exists():
        return None, None
    fr = json.loads(p.read_text(encoding="utf-8"))
    sc = fr.get("scenario") or {}
    eps = {x["name"]: x["epoch"] for x in sc.get("planned_epochs") or []}
    return eps, fr


def calls_by_op(sd, a, b):
    """시험 DB api_call_logs(지어낸 데이터)에서 구간 안 호출 수, 시도 합, 끝내 실패."""
    p = sd / "api-call-logs.csv.gz"
    out = defaultdict(lambda: {"calls": 0, "attempts": 0, "failed": 0})
    if not p.exists():
        return {}
    with gzip.open(p, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            t = float(r["t"])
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
    out = {"phases": {k: [round(v[0]), round(v[1])] for k, v in win.items()}, "fault_name": names[1], "by": {}}
    for k, (a, z) in win.items():
        w = [r for r in R if a <= r["t"] < z]
        by_f = {f: summ([r for r in w if r["f"] == f]) for f in sorted({r["f"] for r in w})}
        by_f["mix_trip(빈 시간 추천 뺌)"] = summ([r for r in w if r["f"] == "mix_trip" and r["api"] != GAP_API])
        by_api = {api: summ([r for r in w if r["api"] == api]) for api in sorted({r["api"] for r in w})}
        out["by"][k] = {"all": summ(w), "by_f": by_f, "by_api": by_api, "srv": server_window(samples, ev, a, z),
                        "calls": calls_by_op(sd, a, z)}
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


def write_md(res, out):
    L = ["# #712 결과 요약(analyze_real.py가 만듦)", ""]
    L += ["## M2 섞은 흐름, 고정 지연과 실제 분포", "",
          "| 묶음 | 사용자 | 첫 시도 | 전체 p95 | 성공만 p95 | 503 % | 그 밖의 5xx % | DB 연결 평균 | DB 10/10 표본 % | 연결 얻기 ms | 입장 평균 | 입장 8/8 표본 % | 입장 대기 평균 | Full GC | GC 멈춤 % | 앱 CPU % |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for b, st in res["m2"].items():
        if not st:
            L.append(f"| {b} | 결과 없음 |" + " |" * 15)
            continue
        for users, v in st.items():
            q, s = v["req"], v["srv"]
            L.append(f"| {b} | {users} | {q.get('n')} | {fmt(q.get('p95_all'))} | {fmt(q.get('p95_ok'))} | {q.get('c503_pct')} | {q.get('c5xx_pct')} | "
                     f"{s['db_active_mean']} | {s['db_full_pct']} | {s['db_acquire_ms']} | {s['adm_active_mean']} | {s['adm_full_pct']} | "
                     f"{s['adm_waiting_mean']} | {s['full_gc']} | {s['gc_pause_pct']} | {s['app_cpu']} |")
    L += ["", "## S1 사용자 100명 단계, 기능별(성공만 p50 / p95 ms, 503 %)", "",
          "| 기능 | " + " | ".join(M2_BUNDLES) + " |", "|---|" + "---|" * len(M2_BUNDLES)]
    feats = sorted({f for st in res["m2"].values() if st for f in st[100]["by_f"]})
    for f in feats:
        cells = []
        for b in M2_BUNDLES:
            st = res["m2"].get(b)
            v = st[100]["by_f"].get(f) if st else None
            cells.append(f"{fmt(v.get('p50_ok'))} / {fmt(v.get('p95_ok'))}, {v.get('c503_pct')}" if v and v.get("n") else "-")
        L.append(f"| {FEATURE_NAMES.get(f, f)} | " + " | ".join(cells) + " |")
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
              "Google 호출은 앱이 시도 수를 남기지 않아(attempts 1) 다시 시도는 아래 가짜 서버 시도 수와 이 줄 수의 차이로 본다.", ""]
        for op, c in sorted(v["by"]["fault"]["calls"].items()):
            L.append(f"- {op}: {c['calls']} / {c['retries']} / {c['failed']}")
        L += ["", "가짜 서버가 받은 시도(구간별 상태 수):", ""]
        for kind, bp in sorted(v["fake_by_phase"].items()):
            L.append(f"- {kind}: {json.dumps(bp, ensure_ascii=False)}")
    L += ["", "## M3 바깥 호출", "", "| 묶음 | 바깥으로 나가려 한 패킷 | 가짜 서버 모르는 호출 |", "|---|---|---|"]
    for b, v in res["m3"].items():
        L.append(f"| {b} | {v['egress_attempts']} | {v['fake_unknown']} |")
    Path(out).write_text("\n".join(L) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mac", required=True)
    ap.add_argument("--server", required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    res = {"m2": m2(a.mac, a.server), "s2": scenario(a.mac, a.server, "s2"), "s3": scenario(a.mac, a.server, "s3"),
           "m3": m3(a.server, M2_BUNDLES + ["s2", "s3"])}
    Path(a.out).with_suffix(".json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    write_md(res, a.out)
    print("썼다:", a.out)


if __name__ == "__main__":
    main()
