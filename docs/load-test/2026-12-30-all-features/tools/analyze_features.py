"""모든 기능 부하 시험(#700) 분석. 표준 라이브러리만, 맥 기본 python3(3.8 이상)에서도 돈다.

  python3 analyze_features.py case --points <points.json> --label L --mode solo|mix|burst|analysis [--rate R --duration-s D | --n N]
                                   --out-dir D [--feature F]
      맥: k6 --out json에서 req·it_lag 점과 dropped_iterations만 골라 requests-L.csv.gz로 줄이고(JSON은 지움)
      경우 하나를 D/cases.jsonl에 한 줄 더한다. 맥 CPU 판정은 report에서 mac-cpu.log로 한다.
  python3 analyze_features.py report --mac <맥 결과 폴더> [--mac ...] --server <서버 결과 폴더> --out <summary.md>
      Windows: 맥 원본 + 서버 기록(접근 기록·샘플러·netstat·DB 스냅숏·가짜 외부 API 호출 수·바깥 연결 감시)으로 표를 만든다.

판정 기준(재기 전에 고정, README 2절과 같다. 결과를 보고 바꾸지 않는다)
- 발생기 정상(solo·burst): 빠진 반복 0, 반복 시작 지연(예정과의 차이) p99 50ms 이하. 모든 모드: 경우 시각의 맥 CPU 80% 넘은 표본 0.
  벗어난 경우는 결과에서 빼고 다시 잰다(뺀 것은 표에 남김).
- 응답 시간 = 연결 맺기 + 막힘 + 보내기·기다리기·받기(k6). SSE 연결은 첫 바이트까지(ttfb). 준비 요청(prep=1)은 기능 표에서 뺀다.
- 오류 분류: 2xx·3xx 성공, 4xx(기능이 정한 거절: 400·404·409·422·429 등), 503(입장 상한·무거운 일 제한), 그 밖의 5xx, 응답 없음(상태 0).
  다시 보낸 요청(att=2)은 따로 센다. 기능 표의 숫자는 첫 시도 기준이다.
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

HERE = Path(__file__).resolve().parent
LAG_P99_MS = 50
MAC_CPU_LIMIT = 80


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, max(0, int(math.ceil(p / 100.0 * len(s))) - 1))]


def cls(st):
    st = int(st)
    return "timeout" if st == 0 else "ok" if st < 400 else "c503" if st == 503 else "c5xx" if st >= 500 else "c4xx"


FIELDS = ["ts", "api", "f", "st", "att", "prep", "ms", "dur", "conn", "blk", "ttfb", "lag", "ra", "err"]


# ---------- 맥: 경우 하나 ----------

def read_points(path):
    reqs, lags, dropped, analysis = [], [], 0, []
    with open(path, encoding="utf-8") as f:
        for line in f:
            if '"Point"' not in line:
                continue
            if not any(k in line for k in ('"req"', '"it_lag"', '"dropped_iterations"', '"analysis_s"')):
                continue
            d = json.loads(line)
            m, data = d.get("metric"), d.get("data", {})
            tags = data.get("tags") or {}
            if m == "dropped_iterations":
                dropped += int(data.get("value", 0))
            elif m == "it_lag":
                lags.append(float(data["value"]))
            elif m == "analysis_s":
                analysis.append(float(data["value"]))
            elif m == "req":
                row = {"ts": data.get("time", ""), "ms": round(float(data["value"]), 1)}
                for k in FIELDS:
                    if k not in row:
                        row[k] = tags.get(k, "")
                reqs.append(row)
    return reqs, lags, dropped, analysis


def stats(rows, use_ttfb=False):
    firsts = [r for r in rows if str(r["att"]) == "1"]
    c = {"ok": 0, "c4xx": 0, "c503": 0, "c5xx": 0, "timeout": 0}
    codes = {}
    for r in firsts:
        c[cls(r["st"])] += 1
        codes[str(r["st"])] = codes.get(str(r["st"]), 0) + 1
    vals = [float(r["ttfb"] if use_ttfb and r.get("ttfb") not in ("", None) else r["ms"]) for r in firsts]
    retries = [r for r in rows if str(r["att"]) == "2"]
    return {"n": len(firsts), **c, "codes": codes, "p50": pct(vals, 50), "p95": pct(vals, 95), "p99": pct(vals, 99),
            "max": max(vals) if vals else None, "retries": len(retries),
            "retry_ok": sum(1 for r in retries if cls(r["st"]) == "ok")}


def is_sse(api):
    return api.endswith("[sse]")


def group(rows, key):
    out = {}
    for r in rows:
        out.setdefault(r[key], []).append(r)
    return out


def cmd_case(a):
    reqs, lags, dropped, analysis = read_points(a.points)
    out = Path(a.out_dir)
    with gzip.open(out / f"requests-{a.label}.csv.gz", "wt", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS)
        w.writeheader()
        for r in reqs:
            w.writerow({k: r.get(k, "") for k in FIELDS})
    os.remove(a.points)
    real = [r for r in reqs if r["prep"] != "1"]
    lag_p99 = pct(lags, 99)
    expected = int(a.rate * a.duration_s) if a.mode == "solo" else a.n if a.mode == "burst" else None
    gen_ok = True
    reasons = []
    if a.mode in ("solo", "burst"):
        if dropped:
            gen_ok = False
            reasons.append(f"빠진 반복 {dropped}")
        if lag_p99 is not None and lag_p99 - (min(lags) if lags else 0) > LAG_P99_MS:
            gen_ok = False
            reasons.append(f"반복 시작 지연 p99 {lag_p99:.0f}ms")
        if expected is not None and len(lags) < expected:
            gen_ok = False
            reasons.append(f"시작한 반복 {len(lags)} < 정한 {expected}")
    times = sorted(r["ts"] for r in reqs if r["ts"])
    case = {"label": a.label, "mode": a.mode, "feature": a.feature, "rate": a.rate, "duration_s": a.duration_s, "n": a.n,
            "first_ts": times[0] if times else None, "last_ts": times[-1] if times else None,
            "requests": len(reqs), "iterations": len(lags), "dropped": dropped, "lag_p99_ms": lag_p99,
            "generator_ok": gen_ok, "generator_reasons": reasons, "all": stats(real),
            "by_api": {k: stats(v, is_sse(k)) for k, v in group(reqs, "api").items()},
            "by_feature": {k: stats(v) for k, v in group(real, "f").items()},
            "analysis_s": analysis}
    with open(out / "cases.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps(case, ensure_ascii=False) + "\n")
    s = case["all"]
    print(f"{a.label}: 요청 {s['n']} 성공 {s['ok']} 4xx {s['c4xx']} 503 {s['c503']} 5xx {s['c5xx']} 응답없음 {s['timeout']} "
          f"p50 {fmt(s['p50'])} p95 {fmt(s['p95'])}ms 발생기 {'정상' if gen_ok else '벗어남 ' + ','.join(reasons)}", flush=True)
    bad = [k for k, v in case["by_api"].items() if v["c5xx"] or v["timeout"] and not is_sse(k)]
    if bad:
        print(f"  5xx·응답 없음이 난 API: {', '.join(bad)}", flush=True)


def fmt(v, nd=0):
    if v is None:
        return "-"
    return f"{v:,.{nd}f}"


# ---------- Windows: 합쳐 표 ----------

ACCESS = re.compile(r"^(\d+) (\d+) (\d+) (\S+) (\S+)$")


def read_access(server):
    """evidence/access.log의 이 시험 요청(t7=이름표)만. {이름표: [{begin,end,st,k}]}"""
    out = {}
    ev = Path(server, "evidence")
    for p in sorted(ev.glob("access*.log")) + sorted(ev.glob("access*.log.gz")):
        opener = gzip.open if p.suffix == ".gz" else open
        with opener(p, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                m = ACCESS.match(line.strip())
                if not m or "t7=" not in m.group(5):
                    continue
                q = dict(kv.split("=", 1) for kv in m.group(5).split("?", 1)[1].split("&") if "=" in kv)
                out.setdefault(q.get("t7", "?"), []).append({"begin": int(m.group(1)), "end": int(m.group(2)), "st": int(m.group(3)),
                                                              "k": int(q.get("k", 0))})
    return out


def jsonl(path):
    p = Path(path)
    if not p.exists() and Path(str(p) + ".gz").exists():
        p = Path(str(p) + ".gz")
    if not p.exists():
        return []
    opener = gzip.open if p.suffix == ".gz" else open
    out = []
    with opener(p, "rt", encoding="utf-8") as f:
        for line in f:
            try:
                out.append(json.loads(line))
            except ValueError:
                pass
    return out


def mac_cpu(mac):
    """mac-cpu.log: '<epoch> CPU usage: x% user, y% sys, z% idle' → [(t, 사용 %)]"""
    out = []
    p = Path(mac, "mac-cpu.log")
    if not p.exists():
        return out
    for line in p.read_text(encoding="utf-8", errors="replace").splitlines():
        m = re.match(r"(\d+) .*?([\d.]+)% idle", line)
        if m:
            out.append((int(m.group(1)), 100 - float(m.group(2))))
    return out


def iso_epoch(ts):
    from datetime import datetime
    try:
        return datetime.fromisoformat(ts.replace("Z", "+00:00")).timestamp()
    except (ValueError, AttributeError):
        return None


def window_of(rows):
    return (min(r["begin"] for r in rows) / 1000.0, max(r["end"] for r in rows) / 1000.0) if rows else (None, None)


def db_delta(snaps, t0, t1):
    before = [s for s in snaps if s.get("rows") and s["t"] <= t0]
    after = [s for s in snaps if s.get("rows") and s["t"] >= t1 + 5]
    if not before or not after:
        return None
    b, e = before[-1], after[0]
    rows = {k: e["rows"].get(k, 0) - b["rows"].get(k, 0) for k in e["rows"] if e["rows"].get(k, 0) != b["rows"].get(k, 0)}
    return {"rows": rows, "checks_before": b["checks"], "checks_after": e["checks"], "order_ok_after": e.get("order_ok")}


def overflow_delta(netstat, t0, t1):
    b = [s for s in netstat if s["t"] <= t0]
    e = [s for s in netstat if s["t"] >= t1]
    if not b or not e:
        return None
    k = "TcpExt.ListenOverflows"
    return (e[0].get(k) or 0) - (b[-1].get(k) or 0)


def cmd_report(a):
    sys.path.insert(0, str(HERE.parents[1] / "2026-12-29-arrival-pattern" / "split"))
    import analyze as t16  # 샘플러·호스트 읽기(T16, 고치지 않음)
    cases = []
    cpu = []
    for m in a.mac:
        for line in Path(m, "cases.jsonl").read_text(encoding="utf-8").splitlines():
            if line.strip():
                c = json.loads(line)
                c["_mac"] = m
                cases.append(c)
        cpu += mac_cpu(m)
    server = a.server
    access = read_access(server)
    samples = t16.read_samples(server)
    hosts = t16.read_host(server)
    netstat = jsonl(Path(server, "netstat.jsonl"))
    snaps = jsonl(Path(server, "db-snapshots.jsonl"))
    catalog = json.loads((HERE / "catalog.json").read_text(encoding="utf-8"))
    keys = [x["key"] for x in catalog["apis"]]
    lines = ["# 자동 요약 (analyze_features.py report)", ""]
    for c in cases:
        e0, e1 = iso_epoch(c["first_ts"] or ""), iso_epoch(c["last_ts"] or "")
        hot = [v for t, v in cpu if e0 and e1 and e0 - 2 <= t <= e1 + 2]
        c["mac_cpu_max"] = max(hot) if hot else None
        c["mac_ok"] = not hot or max(hot) <= MAC_CPU_LIMIT
        c["valid"] = c["generator_ok"] and c["mac_ok"]
        allrows = access.get(c["label"], [])
        t0, t1 = window_of(allrows)
        # SSE 연결은 오래 열려 있는 게 정상이라 서버 쪽 걸린 시간 표에서 뺀다(맥 쪽은 첫 바이트까지로 잰다)
        rows = [r for r in allrows if not (0 < r["k"] <= len(keys) and is_sse(keys[r["k"] - 1]))]
        c["server"] = {"requests": len(rows)}
        if allrows:
            durs = [r["end"] - r["begin"] for r in rows] or [0]
            c["server"].update({"p50": pct(durs, 50), "p95": pct(durs, 95), "window": [t0, t1],
                                "jvm": t16.jvm_between(samples, t0, t1), "host_bad": len(t16.host_bad(hosts, t0, t1)),
                                "overflows": overflow_delta(netstat, t0, t1), "db": db_delta(snaps, t0, t1)})
            rej, waiting = t16.counters_between(samples, t0, t1)
            c["server"]["admission_rejected"] = rej
            c["server"]["admission_waiting_max"] = waiting
            byk = {}
            for r in rows:
                byk.setdefault(r["k"], []).append(r["end"] - r["begin"])
            c["server"]["by_api_p95"] = {keys[k - 1]: pct(v, 95) for k, v in byk.items() if 0 < k <= len(keys)}
    Path(a.out).with_suffix(".json").write_text(json.dumps(cases, ensure_ascii=False, indent=1), encoding="utf-8")

    def feature_table(title, sel):
        lines.extend([f"## {title}", "", "| 경우 | 기능 | 초당 | 요청 | 성공 | 4xx | 503 | 5xx | 응답 없음 | p50 ms | p95 ms | p99 ms | 서버 p95 ms | "
                      "다시 보냄(성공) | 발생기 | 맥 CPU 최대 | 넘침 | 힙 최대 MiB | GC 멈춤 s | Full GC | 순서 값 | 행 수 변화 |",
                      "|" + "---|" * 22])
        for c in sorted(sel, key=lambda c: -(c["all"]["p95"] or 0)):
            s, sv = c["all"], c.get("server", {})
            jv = sv.get("jvm") or {}
            db = sv.get("db") or {}
            order = "-" if not db else ("맞음" if db.get("order_ok_after") else "틀림 " + json.dumps(db.get("checks_after")))
            gen = "정상" if c["valid"] else "뺌 " + ",".join(c["generator_reasons"] + ([] if c["mac_ok"] else ["맥 CPU"]))
            lines.append(f"| {c['label']} | {c.get('feature') or '-'} | {c.get('rate') or '-'} | {s['n']} | {s['ok']} | {s['c4xx']} | {s['c503']} | "
                         f"{s['c5xx']} | {s['timeout']} | {fmt(s['p50'])} | {fmt(s['p95'])} | {fmt(s['p99'])} | {fmt(sv.get('p95'))} | "
                         f"{s['retries']}({s['retry_ok']}) | {gen} | {fmt(c.get('mac_cpu_max'))} | {fmt(sv.get('overflows'))} | "
                         f"{fmt(jv.get('heap_max_mib'))} | {fmt(jv.get('gc_pause_s'), 2)} | {fmt(jv.get('gc_major'))} | {order} | "
                         f"{json.dumps((db or {}).get('rows', {}), ensure_ascii=False) if db else '-'} |")
        lines.append("")

    for mode, title in (("solo", "기능별 경우(S1 낮은 부하·단독 부하, 느린 순서)"), ("burst", "쓰기 순간 몰림(S3)"),
                        ("analysis", "동시 영상 분석"), ("mix", "섞은 흐름(S2·S4)")):
        sel = [c for c in cases if c["mode"] == mode]
        if sel:
            feature_table(title, sel)
    # API 표: 유효한 solo 경우를 모아 API마다 한 줄(느린 순서)
    by_api = {}
    for c in cases:
        if c["mode"] != "solo" or not c["valid"]:
            continue
        for k, v in c["by_api"].items():
            by_api.setdefault(k, []).append((c["label"], v))
    lines.extend(["## API별(유효한 기능별 경우, 느린 순서)", "", "| API | 경우 | 요청 | 성공 | 4xx | 503 | 5xx | 응답 없음 | 상태 코드 | p50 ms | p95 ms |",
                  "|" + "---|" * 11])
    flat = [(k, lab, v) for k, lst in by_api.items() for lab, v in lst]
    for k, lab, v in sorted(flat, key=lambda x: -(x[2]["p95"] or 0)):
        lines.append(f"| `{k}` | {lab} | {v['n']} | {v['ok']} | {v['c4xx']} | {v['c503']} | {v['c5xx']} | {v['timeout']} | "
                     f"{json.dumps(v['codes'])} | {fmt(v['p50'])} | {fmt(v['p95'])} |")
    covered = {k for k, _, _ in flat}
    tested = [x["key"] for x in catalog["apis"] if x.get("tests")]
    lines.extend(["", f"시험 짝이 있는 API {len(tested)}개 중 유효한 경우에서 응답을 받은 API {len(covered & set(tested))}개.", ""])
    missing = [k for k in tested if k not in covered]
    if missing:
        lines.append("응답 기록이 없는 API: " + ", ".join(f"`{k}`" for k in missing))
    ext_b = json.loads(Path(server, "external-before.json").read_text(encoding="utf-8")) if Path(server, "external-before.json").exists() else {}
    ext_a = json.loads(Path(server, "external-after.json").read_text(encoding="utf-8")) if Path(server, "external-after.json").exists() else {}
    eg = json.loads(Path(server, "evidence", "egress-summary.json").read_text(encoding="utf-8")) if Path(server, "evidence", "egress-summary.json").exists() else {}
    lines.extend(["", "## 바깥 호출(M3)", "", f"- 가짜 외부 API 호출 수(띄운 직후 → 내리기 전): `{json.dumps(ext_b.get('mock'), ensure_ascii=False)}` → "
                  f"`{json.dumps(ext_a.get('mock'), ensure_ascii=False)}`",
                  f"- 바깥으로 나가려 한 연결(egress-watch): {eg.get('egress_attempts', '기록 없음')}건 {json.dumps(eg.get('egress_by_dst', {}))}",
                  f"- 앱이 찾은 이름(DNS): {json.dumps(eg.get('dns_names', {}), ensure_ascii=False)}"])
    Path(a.out).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"썼음: {a.out}")


def cmd_knee(a):
    """S2 단계별 p95와 느려지기 시작한 사용자 수(README 3절 기준: 앞 단계의 2배를 넘거나 1초를 넘은 첫 단계).
    s4 --vus로 쓸 값(그 앞 단계 사용자 수, 못 찾으면 가장 큰 단계)을 마지막 줄에 찍는다. 단계 = 오르는 10초 + 머무는 초(features.js와 같음)."""
    stages = [tuple(map(int, x.split(":"))) for x in a.stages.split(",")]
    rows = []
    with gzip.open(Path(a.dir, f"requests-{a.label}.csv.gz"), "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if r["prep"] == "1" or r["att"] != "1" or is_sse(r["api"]) or r["f"] in ("admin_read", "admin_write", "analysis"):
                continue
            t = iso_epoch(r["ts"])
            if t is not None:
                rows.append((t, float(r["ms"])))
    if not rows:
        print(a.default)
        return
    t0 = min(t for t, _ in rows)
    start, prev, knee, out = 0.0, None, None, []
    for users, secs in stages:
        vals = [v for t, v in rows if start + 10 <= t - t0 < start + 10 + secs]
        p95 = pct(vals, 95)
        out.append((users, len(vals), p95))
        if knee is None and p95 is not None and (p95 > 1000 or (prev and p95 > 2 * prev)):
            knee = users
        prev = p95 if p95 is not None else prev
        start += 10 + secs
    for users, n, p95 in out:
        print(f"# 사용자 {users}명: 요청 {n}, p95 {fmt(p95)}ms", file=sys.stderr)
    if knee is None:
        print(f"# 느려지기 시작한 단계 없음: 가장 큰 단계 {stages[-1][0]}명", file=sys.stderr)
        print(stages[-1][0])
        return
    i = [u for u, _ in stages].index(knee)
    print(f"# 느려지기 시작: {knee}명", file=sys.stderr)
    print(stages[i - 1][0] if i > 0 else stages[0][0])


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("case")
    c.add_argument("--points", required=True)
    c.add_argument("--label", required=True)
    c.add_argument("--mode", required=True)
    c.add_argument("--feature", default="")
    c.add_argument("--rate", type=float, default=0)
    c.add_argument("--duration-s", type=float, default=0)
    c.add_argument("--n", type=int, default=0)
    c.add_argument("--out-dir", required=True)
    r = sub.add_parser("report")
    r.add_argument("--mac", action="append", required=True)
    r.add_argument("--server", required=True)
    r.add_argument("--out", required=True)
    k = sub.add_parser("knee")
    k.add_argument("--dir", required=True)
    k.add_argument("--label", default="mix-ramp")
    k.add_argument("--stages", default="10:150,25:150,50:150,100:150,150:150,200:150")
    k.add_argument("--default", type=int, default=50)
    a = p.parse_args()
    {"case": cmd_case, "report": cmd_report, "knee": cmd_knee}[a.cmd](a)


if __name__ == "__main__":
    main()
