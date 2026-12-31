"""힙에 남는 것 찾기(#710) 분석. 표준 라이브러리(덤프 분석만 hprof_dom.py, numpy).

  python analyze_heap.py heap --dir <회차 폴더>          덤프마다 hprof_dom.py → dumps/summary-<시점>.json
  python analyze_heap.py run --dir <회차 폴더>           k6 점 → requests.csv.gz, 단계별 응답 시간(덤프 구간 뺀 것과 뺀 전), GC → result.json
  python analyze_heap.py report --dir <r1> --dir <r2> --out <summary.md>   M1·M2·S1·S2 표
  python analyze_heap.py export --dir <회차 폴더> --to <레포 raw 폴더>      커밋할 것만(경로·비밀값 가림) 옮김. 덤프는 옮기지 않는다

GC 로그 파서는 #730 브랜치의 analyze_gc.py에서 옮겼다(그 PR은 병합 전). k6 점 파서는 지난 시험의 analyze_features.py를 import한다.
k6의 req 점 시각은 응답이 끝난 시각이다. 요청 시작 = 끝 - 걸린 시간.
"""
import argparse
import csv
import gzip
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
ALL = HERE.parents[1] / "2026-12-30-all-features" / "tools"
sys.path.insert(0, str(ALL))
from analyze_features import read_points, pct  # noqa: E402  지난 시험 파서(고치지 않음)

MIB = 1048576
LABELS = ["idle", "u50", "u100", "u150", "stop30", "stop180"]
GC_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\]\[gc\s*\] GC\((\d+)\) Pause (Young|Full) \(([^)]*)\) (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms")
HEAP_LINE = re.compile(r"^\[([^\]]+)\].*\[gc,heap\s*\] GC\((\d+)\) (DefNew|Tenured): (\d+)K\((\d+)K\)->(\d+)K\((\d+)K\)")


def epoch(ts):
    ts = ts.strip()
    m = re.match(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(\.\d+)?(Z|[+-]\d\d:?\d\d)?", ts)
    base, frac, tz = m.group(1), (m.group(2) or ".0")[:7], m.group(3) or "Z"
    if tz == "Z":
        tz = "+00:00"
    elif ":" not in tz:
        tz = tz[:3] + ":" + tz[3:]
    return datetime.fromisoformat(base + frac + tz).timestamp()


def open_text(p):
    p = Path(p)
    return gzip.open(p, "rt", encoding="utf-8", errors="replace") if p.suffix == ".gz" else open(p, encoding="utf-8", errors="replace")


def parse_gc(paths):
    gcs = {}
    for p in paths:
        with open_text(p) as f:
            for line in f:
                m = GC_LINE.match(line)
                if m:
                    g = gcs.setdefault(int(m.group(2)), {})
                    g.update({"t": epoch(m.group(1)), "kind": m.group(3), "cause": m.group(4), "before_m": int(m.group(5)),
                              "after_m": int(m.group(6)), "total_m": int(m.group(7)), "ms": float(m.group(8))})
                    continue
                m = HEAP_LINE.match(line)
                if m:
                    g = gcs.setdefault(int(m.group(2)), {})
                    if m.group(3) == "DefNew":
                        g.update({"young_before_k": int(m.group(4)), "young_after_k": int(m.group(6)), "young_cap_k": int(m.group(7))})
                    else:
                        g.update({"old_before_k": int(m.group(4)), "old_after_k": int(m.group(6)), "old_cap_k": int(m.group(7))})
    return [dict(n=k, **v) for k, v in sorted(gcs.items()) if "t" in v]


def gc_files(d):
    ev = d / "server" / "evidence"
    return sorted(ev.glob("gc.log*"), key=lambda p: (p.name != "gc.log", p.name), reverse=True)


def jsonl(p):
    out = []
    if Path(p).exists():
        for line in Path(p).read_text(encoding="utf-8").splitlines():
            if line.strip():
                out.append(json.loads(line))
    return out


# ---------- heap ----------
def cmd_heap(a):
    d = Path(a.dir)
    for row in jsonl(d / "dumps.jsonl"):
        lb = row["label"]
        hp = d / "dumps" / f"heap-{lb}.hprof"
        out = d / "dumps" / f"summary-{lb}.json"
        if out.exists() and not a.force:
            continue
        if not hp.exists():
            print(f"{lb}: 덤프 없음")
            continue
        r = subprocess.run([sys.executable, str(HERE / "hprof_dom.py"), "--hprof", str(hp), "--histo", str(d / "dumps" / f"histo-{lb}.txt"),
                            "--out", str(out)], capture_output=True, text=True, encoding="utf-8", errors="replace",
                           env=dict(os.environ, PYTHONIOENCODING="utf-8"))  # 자식 출력도 UTF-8로(윈도우 기본 cp949면 깨진 글자가 섞여 print가 죽는다)
        print(f"== {lb}\n{r.stdout}{r.stderr[-1500:]}")


# ---------- run ----------
def load_requests(d):
    csvp = d / "requests.csv.gz"
    if not csvp.exists():
        pts = sorted(d.glob("points-*.json"))
        if not pts:
            raise SystemExit(f"점 파일도 requests.csv.gz도 없음: {d}")
        reqs, _lags, dropped, _an = read_points(pts[0])
        with gzip.open(csvp, "wt", encoding="utf-8", newline="") as f:
            w = csv.writer(f)
            w.writerow(["t", "api", "f", "st", "att", "ms"])
            for r in reqs:
                w.writerow([round(epoch(r["ts"]), 3), r["api"], r["f"], r["st"], r["att"], r["ms"]])
        (d / "k6-dropped.txt").write_text(str(dropped), encoding="utf-8")
        for p in pts:
            p.unlink()
    rows = []
    with gzip.open(csvp, "rt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            rows.append({"t": float(r["t"]), "api": r["api"], "f": r["f"], "st": int(r["st"] or 0), "att": r["att"], "ms": float(r["ms"])})
    return rows


def req_stats(rows):
    vals = [r["ms"] for r in rows]
    n = len(rows)
    c503 = sum(1 for r in rows if r["st"] == 503)
    return {"n": n, "p50": pct(vals, 50), "p95": pct(vals, 95), "p99": pct(vals, 99), "c503": c503,
            "c5xx": sum(1 for r in rows if r["st"] >= 500 and r["st"] != 503), "timeout": sum(1 for r in rows if r["st"] == 0),
            "r503_pct": round(100 * c503 / n, 2) if n else None}


def cmd_run(a):
    d = Path(a.dir)
    meta = json.loads((d / "meta.json").read_text(encoding="utf-8"))
    rows = [r for r in load_requests(d) if not r["api"].endswith("[sse]") and str(r["att"]) == "1"]
    gcs = parse_gc(gc_files(d))
    dumps = jsonl(d / "dumps.jsonl")
    crash_t = None
    if (d / "CRASH.txt").exists():
        crash_t = max(g["t"] for g in gcs) if gcs else None
    t_first = min(r["t"] - r["ms"] / 1000 for r in rows) if rows else meta["k6_t0"]
    # 단계 유지 구간: k6 단계 정의(오르는 10초 뒤). 기준은 첫 요청 시작 시각.
    wins, cum = [], 0
    for s in meta["stages"].split(","):
        users, secs = map(int, s.split(":"))
        wins.append({"users": users, "t0": t_first + cum + 10, "t1": t_first + cum + 10 + secs})
        cum += 10 + secs
    dump_win = [(x["histo_t0"], x["dump_t1"], x["label"]) for x in dumps]

    def in_dump(r):
        s, e = r["t"] - r["ms"] / 1000, r["t"]
        return any(s < b and e > a0 for a0, b, _ in dump_win)

    stages = []
    for w in wins:
        t1 = min(w["t1"], crash_t) if crash_t else w["t1"]
        sel = [r for r in rows if w["t0"] <= r["t"] < t1]
        keep = [r for r in sel if not in_dump(r)]
        g = [x for x in gcs if w["t0"] <= x["t"] < t1]
        full = [x for x in g if x["kind"] == "Full" and "Heap" not in x["cause"]]
        fa = [x["old_after_k"] for x in full if "old_after_k" in x]
        ya = [x["young_after_k"] for x in full if "young_after_k" in x]
        stages.append({"users": w["users"], "secs": round(t1 - w["t0"], 1), "all": req_stats(sel), "no_dump": req_stats(keep),
                       "excluded": len(sel) - len(keep), "young": sum(1 for x in g if x["kind"] == "Young"), "full": len(full),
                       "pause_pct": round(100 * sum(x["ms"] for x in g) / 1000 / max(1e-9, t1 - w["t0"]), 1),
                       "full_ms_p50": round(statistics.median([x["ms"] for x in full]), 1) if full else None,
                       "old_after_full_mib_p50": round(statistics.median(fa) / 1024, 1) if fa else None,
                       "young_left_after_full_mib_p50": round(statistics.median(ya) / 1024, 1) if ya else None})
    # 덤프마다: 덤프·히스토그램이 부른 GC(원인 Heap Dump / Heap Inspection), 멈춘 시간
    dinfo = []
    for x in dumps:
        g = [y for y in gcs if x["histo_t0"] - 1 <= y["t"] <= x["dump_t1"] + 1 and "Heap" in y["cause"]]
        dg = [y for y in g if "Dump" in y["cause"]]
        dinfo.append({"label": x["label"], "histo_s": round(x["histo_t1"] - x["histo_t0"], 2), "dump_s": round(x["dump_t1"] - x["histo_t1"], 2),
                      "window_s": round(x["dump_t1"] - x["histo_t0"], 2), "gc_causes": [y["cause"] for y in g],
                      "gc_pause_ms": round(sum(y["ms"] for y in g), 1), "dump_gc_ok": bool(dg),
                      "heap_after_dump_gc_mib": dg[-1]["after_m"] if dg else None,
                      "old_after_dump_gc_mib": round(dg[-1]["old_after_k"] / 1024, 1) if dg and "old_after_k" in dg[-1] else None})
    res = {"stages": stages, "dumps": dinfo, "crashed": crash_t is not None, "crash_t": crash_t,
           "verify_ok": meta.get("verify", {}).get("ok"), "egress_attempts": meta.get("egress_attempts")}
    (d / "result.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    for s in stages:
        print(f"{s['users']:>4}명 p95 {s['all']['p95']} → 덤프 뺌 {s['no_dump']['p95']}ms (뺀 요청 {s['excluded']}), 503 {s['no_dump']['r503_pct']}%,"
              f" Full {s['full']}, Young {s['young']}, Full 뒤 Old {s['old_after_full_mib_p50']}")
    for x in dinfo:
        print(f"  덤프 {x['label']}: 구간 {x['window_s']}초, GC {x['gc_causes']} {x['gc_pause_ms']}ms, 덤프 GC 뒤 힙 {x['heap_after_dump_gc_mib']}MiB")


# ---------- report ----------
def load_summaries(d):
    out = {}
    for lb in LABELS:
        p = Path(d) / "dumps" / f"summary-{lb}.json"
        if not p.exists():
            p = Path(d) / "heap" / f"summary-{lb}.json"
        if p.exists():
            out[lb] = json.loads(p.read_text(encoding="utf-8"))
    return out


def coverage(s, top_classes=20, min_group=262144):
    """M1: 이름 있는 묶음(0.25MiB 이상, '이름 없음' 아님) + 나머지 가운데 상위 종류 20개 / 전체."""
    total = s["total_bytes"]
    unnamed = ("이름 없음", "그 밖 작은 묶음")
    named = sum(g["bytes"] for g in s["groups"] if g["bytes"] >= min_group and not g["group"].startswith(unnamed))
    rest = {}
    for g in s["groups"]:
        if g["bytes"] >= min_group and not g["group"].startswith(unnamed):
            continue
        for c, b in g["top_classes"]:
            rest[c] = rest.get(c, 0) + b
    by_cls = sorted(rest.values(), reverse=True)[:top_classes]
    return named, sum(by_cls), total


def family(group):
    """비교용 묶음 이름: 스레드 번호는 이미 #. 같은 묶음 이름을 그대로 쓴다."""
    return group


def group_map(s, keep=65536):
    """묶음 → 바이트. 64KiB 밑 묶음은 원본에서도 '그 밖 작은 묶음' 하나로 합친다(커밋한 요약과 같은 기준)."""
    out, small = {}, 0
    for g in s["groups"]:
        if g["bytes"] < keep or g["group"].startswith("그 밖 작은 묶음"):
            small += g["bytes"]
        else:
            out[family(g["group"])] = g["bytes"]
    out["그 밖 작은 묶음(각 64KiB 밑)"] = small
    return out


def ranked(gm):
    """순위 비교에서는 합친 줄(그 밖 작은 묶음)을 뺀다. 묶음이 아니라 수만 개 작은 묶음의 합이라서."""
    return sorted(((k, v) for k, v in gm.items() if not k.startswith("그 밖 작은 묶음")), key=lambda kv: -kv[1])


def rank_same(r1, r2, k=5, tol=MIB):
    """상위 k개 순위가 같은가. 이웃 두 묶음 차이가 tol 안이면 순서 바뀜을 허용(같은 순위)."""
    a, b = [x[0] for x in r1[:k]], [x[0] for x in r2[:k]]
    if set(a) != set(b):
        return False
    v1 = dict(r1)
    for i in range(k):
        if a[i] != b[i]:
            j = b.index(a[i])
            lo, hi = min(i, j), max(i, j)
            vals = [v1[a[x]] for x in range(lo, hi + 1)]
            if max(vals) - min(vals) > tol:
                return False
    return True


def cmd_report(a):
    runs = [Path(x) for x in a.dir]
    L = []
    L.append("# 결과 요약 (analyze_heap.py report)\n")
    allsum = {r.name: load_summaries(r) for r in runs}
    # M1
    L.append("## M1 단계마다 설명한 몫\n")
    L.append("| 회차 | 시점 | 살아 있는 힙 MiB(덤프) | 히스토그램 MiB | 이름 있는 묶음 MiB | 나머지 상위 종류 20개 MiB | 설명한 몫 | 판정 |")
    L.append("|---|---|---|---|---|---|---|---|")
    for rn, ss in allsum.items():
        for lb, s in ss.items():
            named, cls_, total = coverage(s)
            share = (named + cls_) / total if total else 0
            L.append(f"| {rn} | {lb} | {total / MIB:.1f} | {s['histo_total_bytes'] / MIB:.1f} | {named / MIB:.1f} | {cls_ / MIB:.1f} | {share * 100:.1f}% |"
                     f" {'통과' if share >= 0.8 else '실패'} |")
    # 묶음 표
    L.append("\n## 묶음별 크기 MiB (회차마다)\n")
    for rn, ss in allsum.items():
        if not ss:
            continue
        keys = {}
        for lb, s in ss.items():
            for g, b in group_map(s).items():
                keys[g] = max(keys.get(g, 0), b)
        top = [k for k, v in sorted(keys.items(), key=lambda kv: -kv[1]) if v >= 262144][:40]
        L.append(f"### {rn}\n")
        L.append("| 묶음 | " + " | ".join(ss.keys()) + " | 150명 - 부하 없음 |")
        L.append("|---|" + "---|" * (len(ss) + 1))
        for k in top:
            vals = [group_map(ss[lb]).get(k, 0) for lb in ss]
            grow = (group_map(ss["u150"]).get(k, 0) - group_map(ss["idle"]).get(k, 0)) if "u150" in ss and "idle" in ss else 0
            L.append(f"| {k} | " + " | ".join(f"{v / MIB:.2f}" for v in vals) + f" | {grow / MIB:+.2f} |")
        L.append("")
    # M2: 두 회차에 다 있는 단계마다 상위 5와 늘어난 상위 5
    L.append("## M2 두 회차 순위\n")
    names = [r.name for r in runs if allsum.get(r.name)]
    if len(names) >= 2:
        r1n, r2n = names[:2]
        L.append(f"| 시점 | 무엇 | {r1n} | {r2n} | 순위 같음 |")
        L.append("|---|---|---|---|---|")
        for lb in ("u50", "u100", "u150"):
            s1, s2 = allsum[r1n], allsum[r2n]
            if lb not in s1 or lb not in s2 or "idle" not in s1 or "idle" not in s2:
                L.append(f"| {lb} | - | {'있음' if lb in s1 else '없음'} | {'있음' if lb in s2 else '없음'} | 판정 못 함 |")
                continue
            def tops(ss):
                g = ranked(group_map(ss[lb]))
                gi = group_map(ss["idle"])
                grow = ranked({k: v - gi.get(k, 0) for k, v in group_map(ss[lb]).items()})
                return g, grow
            (a1, a2), (b1, b2) = tops(s1), tops(s2)
            fmt = lambda xs: "<br>".join(f"{k} {v / MIB:.1f}" for k, v in xs[:5])
            L.append(f"| {lb} | 상위 5 | {fmt(a1)} | {fmt(b1)} | {rank_same(a1, b1)} |")
            L.append(f"| {lb} | 늘어난 상위 5 | {fmt(a2)} | {fmt(b2)} | {rank_same(a2, b2)} |")
    # S1
    L.append("\n## S1 멈춘 뒤 돌아옴과 계속 남음 (150명 대비)\n")
    ref150 = next(((rn, ss["u150"]) for rn, ss in allsum.items() if "u150" in ss), None)
    if ref150:
        L.append(f"150명 값이 없는 회차(부하 중 덤프 없이 돌린 S1 회차)는 {ref150[0]}의 150명 덤프를 150명 열에 쓴다.\n")
    L.append("| 회차 | 묶음 | 부하 없음 | 150명 | 멈춘 뒤 30초 | 멈춘 뒤 180초 | 판정 |")
    L.append("|---|---|---|---|---|---|---|")
    for rn, ss in allsum.items():
        if not all(k in ss for k in ("idle", "stop180")) or ("u150" not in ss and not ref150):
            continue
        gi, g30, g180 = (group_map(ss[k]) if k in ss else {} for k in ("idle", "stop30", "stop180"))
        g150 = group_map(ss["u150"]) if "u150" in ss else group_map(ref150[1])
        keys = set(g150) | set(g180)
        cand = sorted(((k, max(g150.get(k, 0), g180.get(k, 0)) - gi.get(k, 0)) for k in keys), key=lambda kv: -kv[1])
        t = ss
        L.append(f"| {rn} | **살아 있는 힙 합** | {t['idle']['total_bytes'] / MIB:.1f} | {(ss['u150'] if 'u150' in ss else ref150[1])['total_bytes'] / MIB:.1f} |"
                 f" {t['stop30']['total_bytes'] / MIB if 'stop30' in t else 0:.1f} | {t['stop180']['total_bytes'] / MIB:.1f} | - |")
        for k, grow in cand:
            if grow < 0.5 * MIB:
                continue
            grow = max(grow, 1)
            left = g180.get(k, 0) - gi.get(k, 0)
            back = left <= 0.5 * MIB or left <= 0.2 * grow
            L.append(f"| {rn} | {k} | {gi.get(k, 0) / MIB:.2f} | {g150.get(k, 0) / MIB:.2f} | {g30.get(k, 0) / MIB:.2f} | {g180.get(k, 0) / MIB:.2f} |"
                     f" {'돌아옴' if back else '계속 남음'} |")
    # S2
    L.append("\n## S2 덤프 구간을 뺀 응답 시간\n")
    L.append("| 회차 | 사용자 | 요청 | 뺀 요청 | p50 ms(뺀 전 → 뺌) | p95 ms(뺀 전 → 뺌) | 503 %(뺌) | Full | Full 뒤 Old MiB |")
    L.append("|---|---|---|---|---|---|---|---|---|")
    for r in runs:
        rp = r / "result.json"
        if not rp.exists():
            continue
        res = json.loads(rp.read_text(encoding="utf-8"))
        for s in res["stages"]:
            L.append(f"| {r.name} | {s['users']} | {s['all']['n']} | {s['excluded']} | {s['all']['p50']} → {s['no_dump']['p50']} |"
                     f" {s['all']['p95']} → {s['no_dump']['p95']} | {s['no_dump']['r503_pct']} | {s['full']} | {s['old_after_full_mib_p50']} |")
    L.append("\n| 회차 | 시점 | 덤프 구간 초 | 그 안 GC | GC 멈춘 ms | 덤프 GC 뒤 힙 MiB |")
    L.append("|---|---|---|---|---|---|")
    for r in runs:
        rp = r / "result.json"
        if rp.exists():
            for x in json.loads(rp.read_text(encoding="utf-8"))["dumps"]:
                L.append(f"| {r.name} | {x['label']} | {x['window_s']} | {', '.join(x['gc_causes'])} | {x['gc_pause_ms']} | {x['heap_after_dump_gc_mib']} |")
    Path(a.out).write_text("\n".join(L) + "\n", encoding="utf-8")
    print("\n".join(L))


# ---------- export ----------
def trim_summary(s, keep=65536):
    """64KiB 밑 묶음은 '그 밖 작은 묶음' 한 줄로 합친다(종류별 합 상위 30개는 남김). 커밋 크기를 줄이려고."""
    big = [g for g in s["groups"] if g["bytes"] >= keep]
    small = [g for g in s["groups"] if g["bytes"] < keep]
    if small:
        cls = {}
        for g in small:
            for c, b in g["top_classes"]:
                cls[c] = cls.get(c, 0) + b
        big.append({"group": "그 밖 작은 묶음(각 64KiB 밑)", "groups_merged": len(small), "bytes": sum(g["bytes"] for g in small),
                    "objects": sum(g["objects"] for g in small), "top_classes": sorted(([c, b] for c, b in cls.items()), key=lambda x: -x[1])[:30]})
    return {**s, "groups": big}


def scrub(text):
    home = str(Path.home())
    # 전체 경로만 가린다(사용자 이름만 따로 바꾸면 'users' 같은 낱말까지 바뀐다). 긴 경로부터.
    paths = {str(HERE.parents[3]): "<레포>", str(Path(os.environ.get("LOCALAPPDATA", home))): "<로컬앱데이터>", home: "<집>"}
    for v, tag in sorted(paths.items(), key=lambda kv: -len(kv[0])):
        for form in {v, v.replace("\\", "/"), v.replace("\\", "\\\\")}:
            text = text.replace(form, tag)
    return text


def cmd_export(a):
    src, dst = Path(a.dir), Path(a.to)
    dst.mkdir(parents=True, exist_ok=True)
    (dst / "heap").mkdir(exist_ok=True)
    for name in ("meta.json", "result.json", "dumps.jsonl", "health.jsonl", "rss.jsonl", "vm-flags.txt", "k6-dropped.txt", "CRASH.txt"):
        p = src / name
        if p.exists():
            (dst / name).write_text(scrub(p.read_text(encoding="utf-8", errors="replace")), encoding="utf-8")
    if (src / "requests.csv.gz").exists():
        shutil.copyfile(src / "requests.csv.gz", dst / "requests.csv.gz")
    for p in sorted((src / "dumps").glob("summary-*.json")):
        t = trim_summary(json.loads(p.read_text(encoding="utf-8")))
        (dst / "heap" / p.name).write_text(json.dumps(t, ensure_ascii=False, indent=1), encoding="utf-8")
    for p in sorted((src / "dumps").glob("histo-*.txt")):
        with gzip.open(dst / "heap" / (p.name + ".gz"), "wt", encoding="utf-8") as f:
            f.write(p.read_text(encoding="utf-8"))
    for p in gc_files(src):
        with open_text(p) as f, gzip.open(dst / (p.name.replace(".gz", "") + ".gz"), "wt", encoding="utf-8") as g:
            g.write(scrub(f.read()))
    print(f"옮김: {dst}")


def utf8_console():
    """윈도우 기본 인코딩(cp949)에서 cp949에 없는 글자를 print하다 죽지 않게 표준 출력을 UTF-8로 바꾼다."""
    for f in (sys.stdout, sys.stderr):
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")


def main():
    utf8_console()
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    h = sub.add_parser("heap")
    h.add_argument("--dir", required=True)
    h.add_argument("--force", action="store_true")
    r = sub.add_parser("run")
    r.add_argument("--dir", required=True)
    rp = sub.add_parser("report")
    rp.add_argument("--dir", action="append", required=True)
    rp.add_argument("--out", required=True)
    e = sub.add_parser("export")
    e.add_argument("--dir", required=True)
    e.add_argument("--to", required=True)
    a = p.parse_args()
    {"heap": cmd_heap, "run": cmd_run, "report": cmd_report, "export": cmd_export}[a.cmd](a)


if __name__ == "__main__":
    main()
