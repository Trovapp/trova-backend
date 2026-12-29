#!/usr/bin/env python3
"""측정 뒤 깊이 보기(#698). 서버 접근 기록·GC 기록·샘플러·호스트 기록과 맥 요청 CSV를 맞춰 본다.
README 5절(원인)의 숫자는 모두 이 스크립트가 낸다.

  python split/deep.py --run raw/20261229-1429 --svg figures/stress-recovery.svg > raw/20261229-1429/deep.md

시각 맞추기: 맥과 서버 시계는 맞추지 않았다. 몰림 요청(req)은 번호 i가 서버 기록에도 있으므로 경우마다
offset = min(서버 도착 ms - 맥 보낸 ms)로 서버 시각선에 올린다(가장 빨리 닿은 요청의 편도 지연이 0이라고 보는 셈).
번호가 없는 탐침·평소 부하는 이 offset으로 1초 칸을 맞춘다. 스트레스는 단계마다 첫 보냄·첫 도착을 0으로 둔다.
"""
import argparse
import csv
import gzip
import io
import json
import re
from collections import defaultdict
from datetime import datetime
from urllib.parse import parse_qs, urlsplit


def pct(v, q):
    v = sorted(v)
    return v[min(len(v) - 1, int(q * len(v)))] if v else None


def load_access(path):
    out = defaultdict(list)
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for line in f:
            p = line.split()
            if len(p) < 5 or "t=" not in p[4]:
                continue
            q = parse_qs(urlsplit(p[4]).query)
            lab = q.get("t", [""])[0]
            out[lab].append({"b": int(p[0]), "e": int(p[1]), "st": int(p[2]),
                             "i": int(q["i"][0]) if "i" in q else None, "a": int(q.get("a", ["1"])[0])})
    for k, v in out.items():
        v.sort(key=lambda r: r["b"])
        # 같은 이름표로 앞서 멈춘 실행이 있으면 마지막 실행만 남긴다(시작 시각 사이가 30초 넘게 빈 곳 앞을 버림, analyze.py와 같은 규칙)
        cut = 0
        for j in range(1, len(v)):
            if v[j]["b"] - v[j - 1]["b"] > 30000:
                cut = j
        out[k] = v[cut:]
    return out


GC_RE = re.compile(r"^\[([^\]]+)\].*\[gc\s*\] GC\(\d+\) Pause (Young|Full).* ([\d.]+)ms$")


def load_gc(path):
    out = []
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for line in f:
            m = GC_RE.match(line.strip())
            if m:
                end = datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp() * 1000
                ms = float(m.group(3))
                out.append((end - ms, end, ms, m.group(2) == "Full"))
    return out


def gc_in(gc, a, b):
    ms = full = 0
    for s, e, p, f in gc:
        ov = min(e, b) - max(s, a)
        if ov > 0:
            ms += ov
            full += f
    return ms, full


def load_samples(path):
    with gzip.open(path, "rt", encoding="utf-8") as f:
        return [json.loads(l) for l in f if l.strip()]


def load_csv(path):
    with gzip.open(path, "rt", encoding="utf-8") as f:
        return list(csv.DictReader(f))


def num(x):
    return None if x in ("", None) else float(x)


def load_cases(run):
    rows = {}
    for d in ("mac", "mac-w100"):
        try:
            for l in open(f"{run}/{d}/cases.jsonl", encoding="utf-8"):
                if l.strip():
                    r = json.loads(l)
                    r["_dir"] = d
                    rows[r["label"]] = r
        except FileNotFoundError:
            pass
    return rows


def per_second(pairs, start, end):
    """pairs = [(t_ms, value)] → {초: [값]}"""
    out = defaultdict(list)
    for t, v in pairs:
        if start <= t < end:
            out[int((t - start) // 1000)].append(v)
    return out


def srv_base(acc, label):
    r = [x["e"] - x["b"] for x in acc.get(label, []) if x["st"] == 200]
    return pct(r, 0.5), pct(r, 0.95), pct(r, 0.05)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run", required=True)
    ap.add_argument("--recovery-min", type=int, default=30, help="3절에서 볼 회복 초 하한(이 값 이상으로 잡힌 경우만)")
    ap.add_argument("--svg", help="스트레스 0.5R 단계 초별 그림(맥 p95·서버 p95·GC 멈춤)을 여기에 쓴다")
    a = ap.parse_args()
    run = a.run
    acc = load_access(f"{run}/server/evidence/access.log.gz")
    gc = load_gc(f"{run}/server/evidence/gc.log.gz")
    smp = load_samples(f"{run}/server/server-samples.jsonl.gz")
    host = [json.loads(l) for l in open(f"{run}/server/host.jsonl", encoding="utf-8") if l.strip()]
    cases = load_cases(run)
    P = print

    P("# 깊이 보기(측정 뒤, 복제 환경 숫자)\n")
    P(f"원본: `{run}/server/evidence/access.log.gz`, `gc.log.gz`, `server-samples.jsonl.gz`, `host.jsonl`, "
      f"`{run}/mac*/requests-*.csv.gz`, `cases.jsonl`. 다시 내기: `python split/deep.py --run {run}`\n")

    if "rate-160" not in acc:
        P("(이 원본에는 R 찾기·스트레스 회차가 없어 0~2절을 건너뛴다.)\n")
    else:
        stress_sections(P, acc, gc, smp, host, cases, run, a)
    late_section(P, acc, gc, cases, run, a.recovery_min)


def stress_sections(P, acc, gc, smp, host, cases, run, a):
    # 서버 쪽 기준 걸린 시간(경합 없음)
    P("## 0. 서버 쪽 걸린 시간 기준(고른 도착, 서버 접근 기록 end-begin, 200만)\n")
    P("| 경우 | p5 ms | p50 ms | p95 ms |\n|---|---|---|---|")
    for lab in ("rate-10", "rate-40", "rate-80", "rate-160", "rate-200", "rate-240", "rate-320"):
        p50, p95, p5 = srv_base(acc, lab)
        P(f"| {lab} | {p5} | {p50} | {p95} |")
    srv160 = srv_base(acc, "rate-160")[1]
    P("")

    # 1. 스트레스
    P("## 1. 스트레스 단계별 서버 쪽(질문 5 처리량과 질문 1 회복)\n")
    st_rows = load_csv(f"{run}/mac/requests-stress.csv.gz")
    sc = cases.get("stress", {})
    P("| 단계 | 초당 | 서버 도착 수 | 서버 200 수/초 | 서버 503 | 앱 CPU % 평균/최대(2코어=200) | process_cpu 평균 | 호스트 CPU % 평균 | "
      "입장 active 평균 | 줄(waiting) 최대 | Hikari active 최대 / pending 최대 / max | GC 멈춤 합 초(비율) | Full GC |")
    P("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    stage_win = {}
    for k, stg in enumerate(sc.get("stages", [])):
        rows = acc.get(f"stress-s{k}", [])
        if not rows:
            continue
        b0, b1 = rows[0]["b"], rows[-1]["b"]
        stage_win[k] = (b0, b1)
        dur = (b1 - b0) / 1000
        ok = sum(r["st"] == 200 for r in rows)
        rej = sum(r["st"] == 503 for r in rows)
        ss = [s for s in smp if b0 / 1000 <= s["t"] <= b1 / 1000]
        cpu = [float(s["containers"]["app-1"]["cpu"].rstrip("%")) for s in ss if "app-1" in s.get("containers", {})]
        app = [s.get("app", {}) for s in ss]
        pc = [x.get('process_cpu_usage{application="trova-backend"}') for x in app]
        pc = [x for x in pc if x is not None]
        act = [x.get('trova_admission_active{application="trova-backend"}') for x in app]
        act = [x for x in act if x is not None]
        wt = [x.get('trova_admission_waiting{application="trova-backend"}') for x in app]
        wt = [x for x in wt if x is not None]
        ha = [x.get('hikaricp_connections_active{pool="HikariPool-1"}') for x in app]
        hp = [x.get('hikaricp_connections_pending{pool="HikariPool-1"}') for x in app]
        hm = [x.get('hikaricp_connections_max{pool="HikariPool-1"}') for x in app]
        ha, hp, hm = [[y for y in z if y is not None] for z in (ha, hp, hm)]
        hc = [h["cpu_pct"] for h in host if b0 / 1000 <= h["t"] <= b1 / 1000]
        gms, gfull = gc_in(gc, b0, b1)
        avg = lambda v: round(sum(v) / len(v), 2) if v else "-"
        P(f"| s{k} | {stg['rate']} | {len(rows)} | {ok / dur:.1f} | {rej} | {avg(cpu)} / {max(cpu) if cpu else '-'} | {avg(pc)} | {avg(hc)} | "
          f"{avg(act)} | {max(wt) if wt else '-'} | {max(ha) if ha else '-'} / {max(hp) if hp else '-'} / {max(hm) if hm else '-'} | "
          f"{gms / 1000:.1f}({gms / (b1 - b0) * 100:.0f}%) | {gfull} |")
    P("")
    p50_80 = srv_base(acc, "rate-80")[0]
    P(f"- 처리량 계산(리틀 법칙): 동시 8개가 늘 차 있으면 처리량 = 8 / 한 요청이 자리를 차지하는 시간. "
      f"경합 없는 rate-80의 서버 쪽 p50은 {p50_80}ms이므로 8 / {p50_80}ms = 초당 {8000 / p50_80:.0f}건. "
      f"DB 지연 31ms만 있고 다른 일이 0이라도 8 / 31ms = 초당 {8000 / 31:.0f}건이 위 끝이다.\n")

    # 1-b. 0.5R 단계 초별
    if 3 in stage_win:
        b0, b1 = stage_win[3]
        rows = acc["stress-s3"]
        lim_srv = max(2 * srv160, srv160 + 50)
        base_mac = sc.get("baseline_p95_ms") or 56
        lim_mac = max(2 * base_mac, base_mac + 50)
        mac_ps = {d["s"]: d for d in sc["stages"][3].get("per_second", [])}
        srv_ps = per_second([(r["b"], r) for r in rows], b0, b1 + 1)
        P(f"## 2. 스트레스 0.5R(초당 80) 단계 초별(질문 1)\n")
        P(f"한계: 맥 = max(2 × {base_mac}, {base_mac} + 50) = {lim_mac}ms(R 회차 맥 p95 기준), "
          f"서버 = max(2 × {srv160}, {srv160} + 50) = {lim_srv}ms(rate-160 서버 p95 기준). "
          "칸 = 단계 첫 보냄(맥)·첫 도착(서버)부터 1초. 줄 = 그 초 안 100ms마다 센 '시작했고 안 끝난 요청 - 8'의 최대(0.5R 단계 요청만).\n")
        P("| 초 | 맥 p95 ms | 맥 503 | 서버 p95 ms | 서버 최대 ms | 서버 503 | 줄 최대 | GC 멈춤 ms(Full) | 판정 |")
        P("|---|---|---|---|---|---|---|---|---|")
        srv_ok_from = None
        bad_kind = defaultdict(int)
        last = int((b1 - b0) // 1000)
        srv_good = {}
        for s in range(0, last + 1):
            rs = srv_ps.get(s, [])
            d = [r["e"] - r["b"] for r in rs if r["st"] == 200]
            r503 = sum(r["st"] == 503 for r in rs)
            p95 = pct(d, 0.95)
            t0 = b0 + s * 1000
            q = 0
            for tt in range(int(t0), int(t0 + 1000), 100):
                inflight = sum(1 for r in rs if r["b"] <= tt < r["e"]) + sum(1 for r in srv_ps.get(s - 1, []) if r["b"] <= tt < r["e"])
                q = max(q, inflight - 8)
            gms, gf = gc_in(gc, t0, t0 + 1000)
            m = mac_ps.get(s, {})
            mp = m.get("p95_ms")
            srv_good[s] = (p95 is not None and p95 <= lim_srv and r503 == 0)
            mac_bad = mp is not None and (mp > lim_mac or m.get("c503", 0) > 0)
            kind = ""
            if mac_bad:
                # Serial GC는 모든 스레드를 멈춘다. 멈춘 동안 닿은 요청은 Tomcat이 멈춤 뒤에 읽기 시작하므로(begin이 멈춤 뒤)
                # 서버 기록의 걸린 시간에는 멈춤이 덜 보이고 맥에는 다 보인다. 그래서 GC를 먼저 본다.
                if gms >= 50:
                    kind = "GC 멈춤"
                elif q > 0 or not srv_good[s]:
                    kind = "서버 줄"
                else:
                    kind = "서버 정상·GC 없음: 네트워크"
                bad_kind[kind] += 1
            P(f"| {s} | {mp} | {m.get('c503', '-')} | {p95} | {max(d) if d else '-'} | {r503} | {max(q, 0)} | {gms:.0f}({gf}) | {kind} |")
        for s in range(0, last + 1):
            if all(srv_good.get(x, False) for x in range(s, last + 1)):
                srv_ok_from = s
                break
        P("")
        if a.svg:
            import os
            import sys
            sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
            import plot
            xs = list(range(0, last + 1))
            macv = [mac_ps.get(x, {}).get("p95_ms") or 0 for x in xs]
            srvv = []
            gcv = []
            for x in xs:
                d = [r["e"] - r["b"] for r in srv_ps.get(x, []) if r["st"] == 200]
                srvv.append(pct(d, 0.95) or 0)
                gcv.append(gc_in(gc, b0 + x * 1000, b0 + x * 1000 + 1000)[0])
            panels = [("p95", "ms", [("맥", "#2B8A3E", macv), ("서버", "#4C6EF5", srvv), ("맥 한계", "#adb5bd", [lim_mac] * len(xs))]),
                      ("GC 멈춤(Serial, 모든 스레드 멈춤)", "ms/초", [("GC", "#E8590C", gcv)])]
            note = f"복제 환경(구성 A) 숫자. 운영 성능이 아니다. 원본: server/evidence/access.log.gz, gc.log.gz, mac/requests-stress.csv.gz"
            open(a.svg, "w", encoding="utf-8").write(plot.svg("스트레스 마지막 단계(초당 80) 초별: 줄은 2초에 비고, 그 뒤 느린 초는 GC", note, panels, xs, []))
        P(f"- 서버 기준 회복(그 초부터 끝까지 서버 p95 ≤ {lim_srv}ms·503 0): {srv_ok_from if srv_ok_from is not None else '잡히지 않음'}초")
        P(f"- 맥이 한계를 넘은 초의 갈래: {dict(bad_kind)}")
        late = [s for s in range(5, last + 1) if not srv_good.get(s, True)]
        P(f"- 5초 뒤 서버도 한계를 넘은 초: {late}")
        mac_bad_late = [s for s in range(5, last + 1) if mac_ps.get(s, {}).get("p95_ms") is not None and mac_ps[s]["p95_ms"] > lim_mac]
        P(f"- 5초 뒤 맥이 한계를 넘은 초: {mac_bad_late}\n")



def late_section(P, acc, gc, cases, run, rmin=30):
    # 3. 스파이크·탐침 회복이 30초 넘게 튄 경우
    P(f"## 3. 회복이 {rmin}초 넘게 잡힌 스파이크 경우(질문 2)\n")
    P("회복 판정이 늦게 잡힌 까닭은 '그 초부터 끝까지 모두 한계 이하'라는 규칙 때문에, 뒤쪽 한 초만 넘어도 회복이 그 뒤로 밀린다는 점이다. "
      "아래는 몰림 5초 뒤에 한계를 넘은 초를 맥과 서버로 나눠 본 것이다.\n")
    P("| 경우 | 무엇 | 맥 한계 ms | 5초 뒤 맥이 넘은 초(맥 p95 ms) | 같은 초 서버 p95 ms | 같은 초 GC 멈춤 ms(Full) | 그 초 요청 맥 최대 / 서버 최대 ms |")
    P("|---|---|---|---|---|---|---|")
    for lab, c in sorted(cases.items()):
        if c.get("mode") != "shape":
            continue
        rb = (c.get("base") or {}).get("recovered_s")
        rp = (c.get("recovery_mac") or {}).get("recovered_s")
        if not ((rb is not None and rb >= rmin) or (rp is not None and rp >= rmin)):
            continue
        rows = load_csv(f"{run}/{c['_dir']}/requests-{lab}.csv.gz")
        srv_req = {r["i"]: r for r in acc.get(lab, []) if r["a"] == 1}
        offs = [srv_req[int(x["i"])]["b"] - num(x["sent_ms"]) for x in rows
                if x["kind"] == "req" and x["attempt"] == "1" and x["i"] != "" and int(x["i"]) in srv_req]
        off = min(offs)
        for kind, suffix in (("base", "-base"), ("probe", "-probe")):
            mrows = [(num(x["sent_ms"]), num(x["duration_ms"]), x["status"]) for x in rows if x["kind"] == kind and x["duration_ms"] != ""]
            if not mrows:
                continue
            if kind == "base":
                lim = c["base"]["limit_ms"]
            else:
                lim = c["recovery_mac"]["limit_ms"]
            mps = per_second([(t, (d, s)) for t, d, s in mrows if t >= 0], 0, 70000)
            srows = acc.get(lab + suffix, [])
            sps = per_second([(r["b"] - off, r) for r in srows], 0, 70000)
            bad = []
            for s in sorted(mps):
                if s < 5:
                    continue
                ds = [d for d, _ in mps[s]]
                v = pct(ds, 0.95) if kind == "base" else max(ds)
                if v > lim or any(st != "200" for _, st in mps[s]):
                    sd = [r["e"] - r["b"] for r in sps.get(s, [])]
                    gms, gf = gc_in(gc, off + s * 1000, off + s * 1000 + 1000)
                    bad.append(f"{s}초({v:.0f}) / {pct(sd, 0.95) if sd else '-'} / {gms:.0f}({gf}) / {max(ds):.0f}·{max(sd) if sd else '-'}")
            if bad:
                for b in bad:
                    parts = b.split(" / ")
                    P(f"| {lab} | {kind} | {lim:.0f} | {parts[0]} | {parts[1]} | {parts[2]} | {parts[3]} |")
            else:
                P(f"| {lab} | {kind} | {lim:.0f} | 없음 | - | - | - |")
    P("")

    # 4. 100ms 몰림의 서버 도착 퍼짐(유효 회차만)
    P("## 4. 맥에서 100ms에 보낸 몰림이 서버에 닿은 폭(질문 4, 발생기 정상 회차만)\n")
    P("첫 시도만. 폭 = 첫 도착부터의 ms. '늦게 닿음' = (서버 도착 - offset - 맥 보낸 시각)이 900ms 넘는 요청 수(맥은 제때 보냄).\n")
    P("| 경우 | 보냄 | 맥 보낸 폭 ms | 서버 폭 p50 / p90 / p95 / p99 / 최대 ms | 늦게 닿음(900ms 넘게) | 그 요청의 추가 지연 ms 범위 | 그 요청 상태 |")
    P("|---|---|---|---|---|---|---|")
    spreads = []
    for lab, c in sorted(cases.items()):
        if c.get("mode") != "shape" or c.get("window_ms") != 100 or not c["generator"]["valid"]:
            continue
        rows = load_csv(f"{run}/{c['_dir']}/requests-{lab}.csv.gz")
        reqs = [x for x in rows if x["kind"] == "req" and x["attempt"] == "1"]
        srv = {r["i"]: r for r in acc.get(lab, []) if r["a"] == 1}
        joined = [(num(x["sent_ms"]), srv[int(x["i"])], x) for x in reqs if int(x["i"]) in srv]
        off = min(s["b"] - t for t, s, _ in joined)
        bs = sorted(s["b"] for _, s, _ in joined)
        rel = [b - bs[0] for b in bs]
        sent = [t for t, _, _ in joined]
        late = [(s["b"] - off - t, s, x) for t, s, x in joined if s["b"] - off - t > 900]
        sts = defaultdict(int)
        for _, s, _ in late:
            sts[s["st"]] += 1
        rng = f"{min(d for d, _, _ in late):.0f}~{max(d for d, _, _ in late):.0f}" if late else "-"
        spreads.append((lab, pct(rel, 0.9), max(rel), len(late)))
        P(f"| {lab} | {len(reqs)} | {max(sent) - min(sent):.0f} | {pct(rel, .5)} / {pct(rel, .9)} / {pct(rel, .95)} / {pct(rel, .99)} / {max(rel)} | "
          f"{len(late)} | {rng} | {dict(sts)} |")
    if spreads:
        p90s = sorted(x[1] for x in spreads)
        P(f"\n- 유효 100ms 회차 {len(spreads)}개: 서버 폭 p90 {p90s[0]}~{p90s[-1]}ms(가운데 {pct(p90s, .5)}ms). "
          f"늦게 닿은 요청이 있는 회차 {sum(1 for x in spreads if x[3])}개.\n")

    # 5. 1초 늦게 닿은 무리가 20건 넘는 경우 깊이(첫 측정에서는 r2-p1-spike-n2-w100)
    for lab, n_late in [(x[0], x[3]) for x in spreads if x[3] >= 20]:
        c = cases[lab]
        rows = load_csv(f"{run}/{c['_dir']}/requests-{lab}.csv.gz")
        reqs = {int(x["i"]): x for x in rows if x["kind"] == "req" and x["attempt"] == "1"}
        srv = {r["i"]: r for r in acc.get(lab, []) if r["a"] == 1}
        off = min(srv[i]["b"] - num(x["sent_ms"]) for i, x in reqs.items() if i in srv)
        P(f"## 5. {lab}(질문 3)\n")
        early = [(i, x) for i, x in reqs.items() if i in srv and srv[i]["b"] - off - num(x["sent_ms"]) <= 900]
        late = [(i, x) for i, x in reqs.items() if i in srv and srv[i]["b"] - off - num(x["sent_ms"]) > 900]
        for name, grp in (("제때 닿음", early), ("1초 넘게 늦게 닿음", late)):
            if not grp:
                continue
            lag = [num(x["lag_ms"]) for _, x in grp if x["lag_ms"] != ""]
            md = [num(x["duration_ms"]) for _, x in grp]
            sd = [srv[i]["e"] - srv[i]["b"] for i, _ in grp]
            st = defaultdict(int)
            for i, _ in grp:
                st[srv[i]["st"]] += 1
            ii = sorted(i for i, _ in grp)
            P(f"- {name}: {len(grp)}건, 번호 {ii[0]}~{ii[-1]}, 맥 예정과의 차이 최대 {max(lag) if lag else '-'}ms, "
              f"맥 걸린 시간 p50 {pct(md, .5):.0f} / 최대 {max(md):.0f}ms, 서버 걸린 시간 p50 {pct(sd, .5)} / 최대 {max(sd)}ms, 서버 상태 {dict(st)}")
        if late:
            first_late = min(srv[i]["b"] for i, _ in late)
            ontime_end = max(srv[i]["e"] for i, _ in early)
            P(f"- 늦은 무리가 닿은 시각은 제때 닿은 요청이 모두 끝난 뒤 {first_late - ontime_end}ms(음수면 아직 처리 중)")
            gms, gf = gc_in(gc, off, off + 2000)
            P(f"- 몰림 뒤 2초 안 서버 GC 멈춤 {gms:.0f}ms(Full {gf})")
        P("")


if __name__ == "__main__":
    main()
