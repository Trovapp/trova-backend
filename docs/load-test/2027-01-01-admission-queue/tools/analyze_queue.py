"""입장 대기 줄 비교(#735) 분석. 표준 라이브러리만.

  python analyze_queue.py run --dir <회차 폴더>                    k6 점 → requests·fin csv.gz, 구간별 값 → result.json
  python analyze_queue.py report --root <회차들 위 폴더> --out <summary.md>   조건별 표와 README 3절 판정
  python analyze_queue.py export --dir <회차 폴더> --to <레포 raw 폴더>       커밋할 것만(경로 가림) 옮김

README 3절의 정의를 그대로 코드로 옮겼다. 첫 시도 값(p50·p95·503·빠른 0·Full GC·GC 멈춤·앱 CPU)은 #733 analyze_idle.stage_stats 그대로다.
- 끝까지(fin): 요청 하나를 첫 시도 직전부터 마지막 응답까지. 구간은 첫 시도를 보낸 시각으로 정한다. SSE는 뺀다.
  끝내 실패 = 마지막 상태가 0이거나 400 이상. 빠른 0(1초 안에 끝난 응답 없음)도 실패로 센다(빠른 응답으로 세지 않음).
- 대기 수: 시험 Prometheus가 15초마다 찍은 trova_admission_waiting의 구간 최댓값(그 사이 최댓값은 놓칠 수 있음).
  거절 사유: trova_admission_rejected_total의 구간 증가(구간 앞뒤 가장 가까운 점의 차이). queue_full이 0보다 크면 줄이 그 길이까지 찬 것이다.
"""
import argparse
import csv
import gzip
import json
import shutil
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
IDLE_TOOLS = HERE.parents[1] / "2026-12-31-idle-heap" / "tools"
sys.path.insert(0, str(IDLE_TOOLS))
import analyze_idle as ai  # noqa: E402  #733 분석(고치지 않음)

pct, epoch, jsonl, scrub = ai.pct, ai.epoch, ai.jsonl, ai.scrub
COND_ORDER = ["q100", "q50", "q30"]
COND_NAME = {"q100": "대기 100(지금 값)", "q50": "대기 50", "q30": "대기 30"}
SEGS = [("load1", 50, "50명"), ("load1", 100, "100명"), ("load1", 150, "150명"), ("load2", 150, "두 번째 150명"), ("s2", 200, "S2 200명")]


def load_fin(d, name):
    """k6 점 파일에서 fin 점만 fin-<name>.csv.gz로. 점 파일을 지우는 analyze_idle.load_requests보다 먼저 부른다."""
    csvp = d / f"fin-{name}.csv.gz"
    pts = d / f"points-{name}.json"
    if not csvp.exists() and pts.exists():
        with open(pts, encoding="utf-8") as f, gzip.open(csvp, "wt", encoding="utf-8", newline="") as g:
            w = csv.writer(g)
            w.writerow(["t_end", "api", "f", "st", "n", "why", "ms"])
            for line in f:
                if '"Point"' not in line or '"fin"' not in line:
                    continue
                p = json.loads(line)
                if p.get("metric") != "fin":
                    continue
                data = p["data"]
                tg = data.get("tags") or {}
                w.writerow([round(epoch(data["time"]), 3), tg.get("api", ""), tg.get("f", ""), tg.get("st", ""), tg.get("n", ""),
                            tg.get("why", ""), round(float(data["value"]), 1)])
    rows = []
    if csvp.exists():
        with gzip.open(csvp, "rt", encoding="utf-8") as f:
            for r in csv.DictReader(f):
                ms = float(r["ms"])
                rows.append({"t0": float(r["t_end"]) - ms / 1000, "api": r["api"], "st": int(r["st"] or 0), "n": int(r["n"] or 1),
                             "why": r["why"], "ms": ms})
    return rows


def fin_stats(rows, t0, t1):
    sel = [r for r in rows if t0 <= r["t0"] < t1 and not r["api"].endswith("[sse]")]
    n = len(sel)
    if not n:
        return {"fin_n": 0}
    ok = [r for r in sel if 0 < r["st"] < 400]
    vals = [r["ms"] for r in sel]
    why = {}
    for r in sel:
        why[r["why"]] = why.get(r["why"], 0) + 1
    tries = {}
    for r in sel:
        tries[str(r["n"])] = tries.get(str(r["n"]), 0) + 1
    busy_final = sum(1 for r in sel if r["st"] == 503 and r["why"] in ("max", "window"))
    return {"fin_n": n, "fin_p50": pct(vals, 50), "fin_p95": pct(vals, 95), "fin_p99": pct(vals, 99),
            "fail_pct": round(100 * (n - len(ok)) / n, 2), "fail_n": n - len(ok), "busy_final_n": busy_final,
            "retried_pct": round(100 * sum(1 for r in sel if r["n"] > 1) / n, 2), "tries": tries, "why": why,
            "retry_ok_n": sum(1 for r in sel if r["n"] > 1 and 0 < r["st"] < 400)}


def prom_stats(prom, t0, t1):
    if not prom:
        return {}
    s = prom.get("series") or {}
    out = {}
    w = s.get("waiting")
    if isinstance(w, list) and w:
        vals = [float(v) for ser in w for ts, v in ser["values"] if t0 <= float(ts) <= t1]
        out["waiting_max"] = max(vals) if vals else None
        out["waiting_samples"] = len(vals)
    rj = s.get("rejected")
    if isinstance(rj, list):
        inc = {}
        for ser in rj:
            reason = ser["metric"].get("reason", "?")
            pts = [(float(ts), float(v)) for ts, v in ser["values"]]
            before = [v for ts, v in pts if ts <= t0]
            inside = [v for ts, v in pts if ts <= t1]
            if inside:
                inc[reason] = round(inside[-1] - (before[-1] if before else 0.0))
        out["rejected_inc"] = inc
    return out


def cmd_run(a):
    d = Path(a.dir)
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    for k in meta.get("k6", []):
        load_fin(d, k["name"])
    res = ai.cmd_run(argparse.Namespace(dir=str(d)))  # 첫 시도 값과 Full GC·앱 CPU, result.json을 쓴다
    prom = json.loads((d / "prom.json").read_text(encoding="utf-8")) if (d / "prom.json").exists() else None
    crash_t = float((d / "CRASH.txt").read_text(encoding="utf-8").split()[0]) if (d / "CRASH.txt").exists() else None
    reqs_first = {}
    for k in meta.get("k6", []):
        fins = load_fin(d, k["name"])
        rows = [r for r in ai.load_requests(d, k["name"]) if not r["api"].endswith("[sse]") and str(r["att"]) == "1"]
        reqs_first[k["name"]] = rows
        t_first = min(r["t"] - r["ms"] / 1000 for r in rows) if rows else k["t0"]
        cum = 0
        for s in k["stages"].split(","):
            users, secs = map(int, s.split(":"))
            t0, t1 = t_first + cum + 10, t_first + cum + 10 + secs
            cum += 10 + secs
            if crash_t is not None:
                t1 = min(t1, crash_t)
            for seg in res["segments"]:
                if seg["seg"] == k["name"] and seg["users"] == users and not seg.get("crashed_before"):
                    seg.update(fin_stats(fins, t0, t1))
                    seg.update(prom_stats(prom, t0, t1))
                    # 첫 시도 503 가운데 SERVER_BUSY 다시 시도로 이어진 것: 다시 시도 수(att 2·3)
                    allrows = [r for r in ai.load_requests(d, k["name"]) if not r["api"].endswith("[sse]") and t0 <= r["t"] < t1]
                    seg["att2_n"] = sum(1 for r in allrows if str(r["att"]) == "2")
                    seg["att3_n"] = sum(1 for r in allrows if str(r["att"]) == "3")
                    seg["retry503_pct"] = round(100 * sum(1 for r in allrows if str(r["att"]) != "1" and r["st"] == 503)
                                                / max(1, seg["att2_n"] + seg["att3_n"]), 2)
    res.update({"max_queue": meta.get("max_queue"), "queue_env_ok": meta.get("queue_env_ok"), "smoke": meta.get("smoke")})
    (d / "result.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    for s in res["segments"]:
        if s.get("crashed_before"):
            continue
        print(f"  {s['seg']} {s['users']}명: 첫 p95 {s['p95']} 503 {s['r503_pct']}% | 끝까지 p50 {s.get('fin_p50')} p95 {s.get('fin_p95')}"
              f" 실패 {s.get('fail_pct')}% 시도 {s.get('tries')} 까닭 {s.get('why')} | 대기 최대 {s.get('waiting_max')} 거절 {s.get('rejected_inc')}"
              f" | Full {s['full']} 멈춤 {s['gc_pause_pct']}%")
    return res


# ---------- report ----------
def med(v):
    v = [x for x in v if x is not None]
    return round(statistics.median(v), 2) if v else None


def seg(res, name, users):
    for s in res["segments"]:
        if s["seg"] == name and s["users"] == users and not s.get("crashed_before"):
            return s
    return None


def histo(res, label):
    for h in res["histos"]:
        if h["label"] == label:
            return h.get("total_mib")
    return None


# (키, 이름, 낮을수록 좋음)
METRICS = [("p50", "첫 시도 p50 ms"), ("p95", "첫 시도 p95 ms"), ("r503_pct", "첫 시도 503 %"),
           ("fin_p50", "끝까지 p50 ms"), ("fin_p95", "끝까지 p95 ms"), ("fail_pct", "끝내 실패 %"), ("retried_pct", "다시 보낸 요청 %"),
           ("full", "Full GC"), ("gc_pause_pct", "GC 멈춘 시간 %"), ("waiting_max", "대기 최대(15초 점)"), ("queue_full", "queue_full 거절"),
           ("wait_timeout", "wait_timeout 거절")]


def metric(s, m):
    if s is None:
        return None
    if m in ("queue_full", "wait_timeout"):
        return (s.get("rejected_inc") or {}).get(m)
    return s.get(m)


def cell(vals):
    vals = [x for x in vals if x is not None]
    if not vals:
        return ""
    if len(vals) == 1:
        return f"{vals[0]:g}"
    return f"{med(vals):g} ({min(vals):g}~{max(vals):g})"


def judge(base, other):
    """README 3절: 지금 값(q100) 회차 폭과 비교. 낮을수록 좋은 값만 쓴다."""
    base = [x for x in base if x is not None]
    other = [x for x in other if x is not None]
    if not base or not other:
        return "값 없음"
    m = statistics.median(other)
    if m < min(base):
        return "나아짐"
    if m > max(base):
        return "나빠짐"
    return "폭 안"


def cmd_report(a):
    root = Path(a.root)
    runs = []
    for d in sorted(root.iterdir()):
        if d.is_dir() and (d / "result.json").exists():
            r = json.loads((d / "result.json").read_text(encoding="utf-8"))
            if not r.get("smoke"):
                runs.append((d.name, r))
    by = {c: [(n, r) for n, r in runs if r["cond"] == c] for c in COND_ORDER}
    L = ["# 결과 요약 (analyze_queue.py report)", "", "## 회차", "",
         "| 회차 | 조건 | 옵션 확인 | 대기 줄 확인 | 긁기 | 바깥 호출 | 꺼짐 |", "|---|---|---|---|---|---|---|"]
    for n, r in runs:
        L.append(f"| {n} | {r['cond']} | {r['verify_ok']} | {r['queue_env_ok']} | {r['prom_app_interval']} | {r['egress_attempts']} |"
                 f" {r['crash_seg'] or '없음'} |")
    L += ["", "## 남은 힙(히스토그램, Full GC 뒤)", "", "| 회차 | 조건 | idle MiB | 첫 몰림 뒤 3분(rest1) | 두 번째 뒤 3분(rest2) | S2 뒤 30초(after) |",
          "|---|---|---|---|---|---|"]
    for n, r in runs:
        L.append(f"| {n} | {r['cond']} | {histo(r, 'idle')} | {histo(r, 'rest1')} | {histo(r, 'rest2')} | {histo(r, 'after')} |")
    L += ["", "| 조건 | rest1 MiB | rest2 MiB | S2 after MiB |", "|---|---|---|---|"]
    for c in COND_ORDER:
        L.append(f"| {COND_NAME[c]} | {cell([histo(r, 'rest1') for _, r in by[c] if r['kind'] == 'm'])} |"
                 f" {cell([histo(r, 'rest2') for _, r in by[c] if r['kind'] == 'm'])} | {cell([histo(r, 'after') for _, r in by[c] if r['kind'] == 's2'])} |")
    L += ["", "## 구간별 값(회차마다)", ""]
    for name, users, title in SEGS:
        L += [f"### {title}", "", "| 회차 | 조건 | 첫 시도 n | 첫 p50 | 첫 p95 | 첫 503 % | 빠른 0 | 끝까지 n | 끝 p50 | 끝 p95 | 끝내 실패 % | 시도 수(1·2·3) |"
              " 끝난 까닭 | 다시 보낸 것의 503 % | 대기 최대 | 거절(사유) | Full GC | GC 멈춤 % | 꺼짐 |",
              "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
        for n, r in runs:
            if (r["kind"] == "s2") != (name == "s2"):
                continue
            s = seg(r, name, users)
            if s is None:
                L.append(f"| {n} | {r['cond']} | 꺼진 뒤 또는 없음 |" + " |" * 18)
                continue
            t = s.get("tries") or {}
            L.append(f"| {n} | {r['cond']} | {s['n']} | {s['p50']} | {s['p95']} | {s['r503_pct']} | {s['fast_zero']} | {s.get('fin_n')} |"
                     f" {s.get('fin_p50')} | {s.get('fin_p95')} | {s.get('fail_pct')} | {t.get('1', 0)}·{t.get('2', 0)}·{t.get('3', 0)} |"
                     f" {s.get('why')} | {s.get('retry503_pct')} | {s.get('waiting_max')} | {s.get('rejected_inc')} | {s['full']} | {s['gc_pause_pct']} |"
                     f" {'꺼짐' if s.get('crashed_in') else ''} |")
        L.append("")
    L += ["## 조건별 중앙값(회차 폭)과 판정(대기 100 회차 폭과 비교)", "",
          "| 구간 | 값 | " + " | ".join(COND_NAME[c] for c in COND_ORDER) + " | 대기 50 판정 | 대기 30 판정 |", "|---|---|" + "---|" * (len(COND_ORDER) + 2)]
    verdict = {c: {} for c in ("q50", "q30")}
    for name, users, title in SEGS:
        for m, mt in METRICS:
            vals = {c: [metric(seg(r, name, users), m) for _, r in by[c] if (r["kind"] == "s2") == (name == "s2")] for c in COND_ORDER}
            js = {c: judge(vals["q100"], vals[c]) for c in ("q50", "q30")}
            for c in js:
                verdict[c][(title, m)] = js[c]
            L.append(f"| {title} | {mt} | " + " | ".join(cell(vals[c]) for c in COND_ORDER) + f" | {js['q50']} | {js['q30']} |")
    L.append("")
    L += ["## 꺼짐", "", "| 조건 | M 회차 꺼짐 | S2 회차 꺼짐 |", "|---|---|---|"]
    crash = {}
    for c in COND_ORDER:
        m = [r for _, r in by[c] if r["kind"] == "m"]
        s2 = [r for _, r in by[c] if r["kind"] == "s2"]
        crash[c] = sum(1 for r in s2 if r["crashed"])
        L.append(f"| {COND_NAME[c]} | {sum(1 for r in m if r['crashed'])}/{len(m)} | {crash[c]}/{len(s2)} |")
    L += ["", "## 판정 (README 3절)", ""]
    valid = all(r["verify_ok"] and r["queue_env_ok"] and r["prom_app_interval"] == "15s" and r["egress_attempts"] == 0 for _, r in runs)
    counts = {c: (sum(1 for _, r in by[c] if r["kind"] == "m"), sum(1 for _, r in by[c] if r["kind"] == "s2")) for c in COND_ORDER}
    valid = valid and all(m >= 4 and s >= 4 for m, s in counts.values())
    L.append(f"- 유효(옵션·대기 줄·긁기·바깥 호출 0, 조건마다 M·S2 각 4회 이상 {counts}): {valid}")
    for c in ("q50", "q30"):
        v = verdict[c]
        L.append(f"### {COND_NAME[c]}")
        fill = [metric(seg(r, "load1", 150), "queue_full") for _, r in by[c] if r["kind"] == "m"]
        L.append(f"- 줄이 찼나(150명 queue_full 거절 > 0인 회차): {sum(1 for x in fill if x)}/{len(fill)}")
        r1 = [k for k in [("50명", "fin_p95"), ("100명", "fin_p95"), ("150명", "fin_p95"), ("50명", "fail_pct"), ("100명", "fail_pct"),
                          ("150명", "fail_pct"), ("두 번째 150명", "fin_p95"), ("두 번째 150명", "fail_pct"), ("S2 200명", "fail_pct")] if v.get(k) == "나빠짐"]
        r2 = [k for k in [("100명", "full"), ("150명", "full"), ("두 번째 150명", "full"), ("100명", "fin_p95"), ("150명", "fin_p95"),
                          ("두 번째 150명", "fin_p95"), ("S2 200명", "full")] if v.get(k) == "나아짐"]
        r3 = crash[c] <= crash["q100"]
        r4 = [k for k in [("50명", "r503_pct"), ("50명", "fail_pct"), ("50명", "fin_p95")] if v.get(k) == "나빠짐"]
        L.append(f"- R1 끝까지 p95·끝내 실패가 나빠진 곳 없음: {'통과' if not r1 else '못 함 ' + str(r1)}")
        L.append(f"- R2 Full GC나 끝까지 p95가 나아진 곳이 하나 이상: {'통과 ' + str(r2) if r2 else '못 함'}")
        L.append(f"- R3 S2 꺼짐이 대기 100보다 많지 않음: {'통과' if r3 else '못 함'} ({crash[c]} 대 {crash['q100']})")
        L.append(f"- R4 50명(S1) 손해 없음(첫 503·끝내 실패·끝까지 p95): {'통과' if not r4 else '못 함 ' + str(r4)}")
        ok = valid and not r1 and bool(r2) and r3 and not r4
        L.append(f"- **추천 후보 여부: {'후보' if ok else '후보 아님'}**")
        L.append("")
    Path(a.out).write_text("\n".join(L) + "\n", encoding="utf-8")
    print("\n".join(L[-20:]))


def cmd_export(a):
    ai.cmd_export(a)
    src, dst = Path(a.dir), Path(a.to)
    for p in sorted(src.glob("fin-*.csv.gz")):
        shutil.copyfile(p, dst / p.name)
    for name in ("prom.json", "app-env.json"):
        p = src / name
        if p.exists():
            (dst / name).write_text(scrub(p.read_text(encoding="utf-8", errors="replace")), encoding="utf-8")


def main():
    for f in (sys.stdout, sys.stderr):
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--dir", required=True)
    rp = sub.add_parser("report")
    rp.add_argument("--root", required=True)
    rp.add_argument("--out", required=True)
    e = sub.add_parser("export")
    e.add_argument("--dir", required=True)
    e.add_argument("--to", required=True)
    a = p.parse_args()
    {"run": cmd_run, "report": cmd_report, "export": cmd_export}[a.cmd](a)


if __name__ == "__main__":
    main()
