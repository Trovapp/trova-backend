#!/usr/bin/env python3
"""장소 추출 오답 전수 분류(T82). 이미 있는 실행 결과(jsonl)만 읽는다 — Gemini·카카오 호출 없음.

    python eval/place-extract/error_taxonomy.py RUN1.jsonl [RUN2.jsonl ...] \
        [--answers eval/extraction/answers.csv] [--videos eval/extraction/videos.csv] [--dump]

- 정답은 build_config.py와 같은 기준으로 만든다: is_destination=N 정답은 빼고, 이름 없이 주소만 있는 영상은 이름 채점에서 뺀다.
- 채점은 scoring.cjs와 같다: 기존(legacy) = 공백 제거 후 한쪽이 다른 쪽을 포함하면 맞음, strict = NFKC·공백 제거 후 완전히 같음.
  평균은 compare_summary.cjs처럼 처리 실패·장소 없음 영상을 빼고 낸다.
- 오답 하나의 종류(kind): miss(놓친 정답), fp(정답 아닌 출력), loose(기존 채점은 맞지만 strict는 틀린 짝),
  near(이름이 비슷하지만 기존 채점도 틀린 짝 — 고치면 miss·fp가 같이 풀린다), dup(이미 맞은 정답과 기존 채점으로 겹치는
  추가 출력), fail(처리 실패), noplace_fp(장소 없음 영상의 출력).
- 유형(type)은 규칙으로 붙이고, 규칙이 틀리는 몇 개는 사람이 영상·정답을 보고 정한 LABELS·MANUAL_PAIRS를 쓴다.
- 안정/흔들림: 같은 영상·같은 쪽(정답/출력)·같은 유형에서 이름이 비슷한 오답이 모든 실행에 있으면 안정(일대일로 짝지음).
- 상한: 그 유형의 오답을 모두 맞혔다고 보고 출력을 고친 뒤 다시 채점한 평균 - 지금 평균.
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import sys
import unicodedata
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ANSWERS = ROOT / "eval" / "extraction" / "answers.csv"
VIDEOS = ROOT / "eval" / "extraction" / "videos.csv"

SPELL = "철자·호칭 표기 차이"
BRANCH = "지역 접두·지점·접미 차이"
SCOPE = "범위 차이·이름 일부(합치기·쪼개기)"
TRANSIT = "역·공항 정답 누락"
MISS_CAND = "놓침(1차 후보엔 있었음)"
MISS_NOCAND = "놓침(1차 후보부터 없음)"
NEARBY = "주변·상위 장소 출력"
REGION = "지역·역·장면 이름 출력"
AMBIG = "정답 문서 판단 애매"
DUP = "정답과 겹치는 추가 출력"
NOPLACE = "장소 없음 오탐"
FAIL = "처리 실패"
TYPES = [BRANCH, NEARBY, SPELL, SCOPE, TRANSIT, MISS_CAND, MISS_NOCAND, REGION, AMBIG, DUP, NOPLACE, FAIL]

NEAR = 0.65         # near 짝: 글자 겹침(Dice) 하한. 0.6이면 해운대역↔해운대바다뷰가 짝이 된다
SAME_ACROSS = 0.5   # 실행 사이 같은 오답으로 볼 하한(니모마을↔니모지 0.57)
BRANCH_SUFFIX = re.compile(r"(본점|\d*호점|[가-힣]{1,4}점)$")
TRANSIT_NAME = re.compile(r"(역|공항|터미널)$")

# 규칙이 틀리는 것만 사람이 정한다(2026-12-11, t75·t80 수정 전 결과를 영상별로 보고). 키는 (영상 번호, strict_norm 이름).
_LABELS = {
    ("6", "광안리"): SCOPE,                     # 출력 '광안리어방축제' — 해변이 아니라 해변의 행사
    ("10", "테라로사커피공장 강릉점"): BRANCH,     # 출력 '…강릉본점' — 지점 표기
    ("71", "김종구식맛치킨 전주점"): BRANCH,       # 출력 '…중화산점' — 정답도 메모로 정한 지점
    ("76", "아라마린 요트투어"): BRANCH,          # 출력 '통영아라마린요트'
    ("37", "속초관광수산시장 찐빵"): AMBIG,        # 정답은 시장+메뉴, 출력 '강원도막걸리술빵'은 시장 안 가게 이름일 수 있음
    ("37", "강원도막걸리술빵"): AMBIG,
    ("62", "라망휘낭시에"): AMBIG,               # 정답은 울산역, 출력은 역에서 산 가게
    ("6", "해운대바다뷰"): REGION,               # 장면 설명
    ("60", "오시리아"): REGION,
    ("60", "송정"): REGION,
    ("89", "해운대"): REGION,
}
# 글자 겹침이 낮지만 같은 곳을 잘못 읽은 짝: (영상, 정답) → 출력들.
_MANUAL_PAIRS = {
    ("47", "여든여덟밤"): {"여든어딜밤", "아든"},
    ("47", "오브레멘"): {"카페오브레펜"},
}


def strict_norm(s: str) -> str:
    return re.sub(r"\s+", "", unicodedata.normalize("NFKC", s))


LABELS = {(v, strict_norm(n)): t for (v, n), t in _LABELS.items()}
MANUAL_PAIRS = {(v, strict_norm(e)): {strict_norm(g) for g in gs} for (v, e), gs in _MANUAL_PAIRS.items()}


def legacy_norm(s: str) -> str:
    return re.sub(r"\s+", "", str(s))


def legacy_same(a: str, b: str) -> bool:
    a, b = legacy_norm(a), legacy_norm(b)
    return a == b or a in b or b in a


def legacy_scores(output: list[str], expected: list[str]) -> tuple[float, float]:
    recall_hits = sum(1 for e in expected if any(legacy_same(e, g) for g in output))
    precision_hits = sum(1 for g in output if any(legacy_same(e, g) for e in expected))
    recall = recall_hits / len(expected) if expected else (0.0 if output else 1.0)
    precision = precision_hits / len(output) if output else 1.0
    return recall, precision


def strict_scores(output: list[str], expected: list[str]) -> tuple[float, float]:
    remaining = [strict_norm(e) for e in expected]
    hits = 0
    for name in (strict_norm(g) for g in output):
        if name in remaining:
            hits += 1
            remaining.remove(name)
    recall = hits / len(expected) if expected else (0.0 if output else 1.0)
    precision = hits / len(output) if output else 1.0
    return recall, precision


def char_similarity(a: str, b: str) -> float:
    """글자 다중집합 겹침(Dice). 어순만 바뀐 이름(명월카페↔카페명월)은 1."""
    ca, cb = Counter(strict_norm(a)), Counter(strict_norm(b))
    total = sum(ca.values()) + sum(cb.values())
    return 2 * sum((ca & cb).values()) / total if total else 0.0


def similar(a: str, b: str) -> float:
    return 1.0 if legacy_same(strict_norm(a), strict_norm(b)) else char_similarity(a, b)


def load_expected(answers: Path, videos: Path) -> dict[str, list[str]]:
    """영상 번호 → 이름 정답(build_config.py와 같은 기준). 주소만 정답인 영상은 넣지 않는다."""
    rows: dict[str, list[dict]] = defaultdict(list)
    with answers.open(encoding="utf-8") as f:
        for row in csv.DictReader(f):
            rows[row["video_no"]].append(row)
    expected: dict[str, list[str]] = {}
    with videos.open(encoding="utf-8") as f:
        for video in csv.DictReader(f):
            no = video["video_no"]
            if video["selected"] != "Y" or no not in rows:
                continue
            names = [r["place_name"].strip() for r in rows[no]
                     if r["place_name"].strip() and r.get("is_destination", "Y").strip().upper() != "N"]
            if not names and any(r.get("address_or_kakao_url", "").strip() for r in rows[no]):
                continue  # 위치 채점 영상 — 이름 채점 대상이 아니다
            expected[no] = names
    return expected


def load_run(path: Path) -> dict[str, dict]:
    records = {}
    with path.open(encoding="utf-8") as f:
        for line in f:
            if line.strip():
                r = json.loads(line)
                records[r["case"].split("-")[0]] = r
    return records


def candidates_of(record: dict) -> list[str]:
    """collectCandidates는 이름 배열이거나 {"candidates": [...]}가 섞여 있다."""
    names = []
    for c in record.get("collectCandidates") or []:
        if isinstance(c, str):
            names.append(c)
        elif isinstance(c, dict):
            names += [x for x in c.get("candidates") or [] if isinstance(x, str)]
    return names


@dataclass
class Error:
    video: str
    kind: str          # miss / fp / loose / near / dup / fail / noplace_fp
    name: str          # 정답 이름(miss·loose·near·fail) 또는 출력 이름(fp·dup·noplace_fp)
    output: str = ""   # loose·near의 출력 쪽 이름
    type: str = ""

    @property
    def side(self) -> str:
        return "output" if self.kind in ("fp", "dup", "noplace_fp") else "expected"


def find_errors(no: str, record: dict | None, expected: list[str]) -> list[Error]:
    output = record.get("output") if record else None
    if not isinstance(output, list):
        return [Error(no, "fail", e) for e in expected] or [Error(no, "fail", "(장소 없음 영상)")]
    if not expected:
        return [Error(no, "noplace_fp", g) for g in output]
    left_e = list(expected)
    left_g = []
    for g in output:  # strict로 맞은 것을 먼저 지운다(scoring.cjs와 같은 순서)
        i = next((i for i, e in enumerate(left_e) if strict_norm(e) == strict_norm(g)), None)
        if i is None:
            left_g.append(g)
        else:
            left_e.pop(i)
    errors = []
    matchers = (
        ("near", lambda e, g: strict_norm(g) in MANUAL_PAIRS.get((no, strict_norm(e)), ())),
        ("loose", legacy_same),
        ("near", lambda e, g: char_similarity(e, g) >= NEAR),
    )
    for kind, same in matchers:
        for e in list(left_e):
            found = [g for g in left_g if same(e, g)]
            if found:
                g = max(found, key=lambda g: char_similarity(e, g))
                errors.append(Error(no, kind, e, g))
                left_e.remove(e)
                left_g.remove(g)
    errors += [Error(no, "miss", e) for e in left_e]
    for g in left_g:
        errors.append(Error(no, "dup" if any(legacy_same(e, g) for e in expected) else "fp", g))
    return errors


def auto_type(err: Error, record: dict) -> str:
    label = LABELS.get((err.video, strict_norm(err.name)))
    if label:
        return label
    if err.kind == "fail":
        return FAIL
    if err.kind == "noplace_fp":
        return NOPLACE
    if err.kind == "dup":
        return DUP
    if err.kind == "near":
        return SPELL
    if err.kind == "loose":
        e, g = strict_norm(err.name), strict_norm(err.output)
        if len(g) > len(e):
            return BRANCH  # 지역 접두(대구서문시장)·지점(수원만두영통매탄점)·설명(카페호텔샌드)을 붙임
        if e.startswith(g) and BRANCH_SUFFIX.fullmatch(e[len(g):]):
            return BRANCH  # 지점을 뺌(풍년제과 ← 풍년제과 본점)
        return SCOPE       # 정답 일부·더 넓은 곳(아트나인 ← 아트나인&잇나인, 호미곶 ← 호미곶해맞이광장)
    if err.kind == "fp":
        return REGION if TRANSIT_NAME.search(strict_norm(err.name)) else NEARBY
    # miss
    if TRANSIT_NAME.search(strict_norm(err.name)):
        return TRANSIT
    e = strict_norm(err.name)
    for c in map(strict_norm, candidates_of(record)):
        if c == e or e in c or char_similarity(e, c) >= NEAR:
            return MISS_CAND  # 후보 쪽이 더 짧은 경우(강릉 ⊂ 강릉사임당…)는 근거로 치지 않는다
    return MISS_NOCAND


def classify(runs: dict[str, dict[str, dict]], expected: dict[str, list[str]]) -> dict[str, list[Error]]:
    result = {}
    for label, records in runs.items():
        errors = []
        for no, names in expected.items():
            record = records.get(no)
            if record is None:
                continue
            for err in find_errors(no, record, names):
                err.type = auto_type(err, record)
                errors.append(err)
        result[label] = errors
    return result


def matched_pairs(a: list[Error], b: list[Error]) -> set[int]:
    """a의 오답 중 b에 같은 오답이 있는 것(id). 같은 영상·쪽·유형 안에서 비슷한 이름끼리 일대일로 짝짓는다."""
    pairs = []
    for i, x in enumerate(a):
        for j, y in enumerate(b):
            if (x.video, x.side, x.type) == (y.video, y.side, y.type):
                score = similar(x.name, y.name)
                if score >= SAME_ACROSS:
                    pairs.append((score, i, j))
    used_a, used_b = set(), set()
    for _, i, j in sorted(pairs, reverse=True):
        if i not in used_a and j not in used_b:
            used_a.add(i)
            used_b.add(j)
    return used_a


def stability(errors_by_run: dict[str, list[Error]]) -> dict[str, list[bool]]:
    """실행별로 오답마다 '모든 다른 실행에도 있음(안정)' 여부."""
    result = {}
    for label, errs in errors_by_run.items():
        stable = set(range(len(errs)))
        for other, other_errs in errors_by_run.items():
            if other != label:
                stable &= matched_pairs(errs, other_errs)
        result[label] = [i in stable for i in range(len(errs))]
    return result


def corrected_output(record: dict, expected: list[str], fixed: list[Error]) -> list[str] | None:
    """fixed 오답을 다 맞혔다고 볼 때의 출력. 처리 실패를 고치면 정답 그대로 낸 것으로 본다."""
    if any(e.kind == "fail" for e in fixed):
        return list(expected)
    output = record.get("output")
    if not isinstance(output, list):
        return None
    output = list(output)
    for e in fixed:
        if e.kind in ("fp", "dup", "noplace_fp"):
            output.remove(e.name)
        elif e.kind in ("loose", "near"):
            output[output.index(e.output)] = e.name
        elif e.kind == "miss":
            output.append(e.name)
    return output


def means(records: dict[str, dict], expected: dict[str, list[str]], errors: list[Error],
          fix_types: frozenset[str] | set[str] = frozenset()) -> dict[str, float]:
    by_video: dict[str, list[Error]] = defaultdict(list)
    for e in errors:
        if e.type in fix_types:
            by_video[e.video].append(e)
    sums: Counter = Counter()
    count = noplace = noplace_fp = 0
    for no, names in expected.items():
        record = records.get(no)
        if record is None:
            continue
        output = corrected_output(record, names, by_video.get(no, []))
        if output is None:
            continue  # 처리 실패는 평균에서 뺀다(compare_summary.cjs)
        if not names:
            noplace += 1
            noplace_fp += bool(output)
            continue
        count += 1
        r, p = legacy_scores(output, names)
        sr, sp = strict_scores(output, names)
        sums.update({"recall": r, "precision": p, "strict_recall": sr, "strict_precision": sp})
    result = {k: (sums[k] / count if count else 0.0)
              for k in ("recall", "precision", "strict_recall", "strict_precision")}
    result.update(videos=count, noplace=noplace, noplace_fp=noplace_fp)
    return result


METRICS = ("recall", "precision", "strict_recall", "strict_precision")


def report(runs: dict[str, dict[str, dict]], expected: dict[str, list[str]],
           errors: dict[str, list[Error]], stable: dict[str, list[bool]]) -> str:
    labels = list(runs)
    lines = ["## 실행별 지금 값", "",
             "| 실행 | 이름 채점 영상 | recall | precision | strict recall | strict precision | 장소 없음 오탐 |",
             "|---|---|---|---|---|---|---|"]
    base = {}
    for label in labels:
        m = base[label] = means(runs[label], expected, errors[label])
        lines.append(f"| {label} | {m['videos']} | " + " | ".join(f"{m[k]:.3f}" for k in METRICS)
                     + f" | {m['noplace_fp']}/{m['noplace']} |")
    lines += ["", "## 유형별 개수와 상한(그 유형을 모두 맞혔다고 볼 때 오르는 값, 실행별 `/`로 구분)", "",
              "| 유형 | 개수(" + "/".join(labels) + ") | 모든 실행에 있음(안정) | 한쪽만(흔들림) | "
              "recall +| precision + | strict recall + | strict precision + | 장소 없음 오탐 |",
              "|---|---|---|---|---|---|---|---|---|"]
    present = [t for t in TYPES if any(e.type == t for errs in errors.values() for e in errs)]
    for t in present + ["(전부)"]:
        fix = set(present) if t == "(전부)" else {t}
        counts = [sum(1 for e in errors[l] if e.type in fix) for l in labels]
        stable_n = [sum(1 for e, s in zip(errors[l], stable[l]) if s and e.type in fix) for l in labels]
        deltas = {label: means(runs[label], expected, errors[label], fix) for label in labels}
        cells = [" / ".join(f"{deltas[l][k] - base[l][k]:+.3f}" for l in labels) for k in METRICS]
        noplace = " / ".join(f"{deltas[l]['noplace_fp']}/{deltas[l]['noplace']}" for l in labels)
        lines.append(f"| {t} | {'/'.join(map(str, counts))} | {min(stable_n)} | "
                     f"{'/'.join(str(c - s) for c, s in zip(counts, stable_n))} | " + " | ".join(cells)
                     + f" | {noplace} |")
    lines += ["", "## 오답 목록", "", "| 영상 | 유형 | 종류 | 정답/출력 이름 | 짝 출력 | 있는 실행 |", "|---|---|---|---|---|---|"]
    rows = []
    for label in labels:
        for e, s in zip(errors[label], stable[label]):
            where = "모두" if s else label
            row = (int(e.video), e.type, e.kind, e.name, e.output, where)
            if not (s and row in rows):
                rows.append(row)
    for video, t, kind, name, output, where in sorted(rows, key=lambda r: (r[0], TYPES.index(r[1]), r[3], r[5])):
        lines.append(f"| {video} | {t} | {kind} | {name} | {output} | {where} |")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("runs", nargs="+", type=Path)
    parser.add_argument("--answers", type=Path, default=ANSWERS)
    parser.add_argument("--videos", type=Path, default=VIDEOS)
    parser.add_argument("--dump", action="store_true", help="오답을 탭으로 한 줄씩 출력")
    args = parser.parse_args(argv)

    expected = load_expected(args.answers, args.videos)
    runs = {f"{p.parent.name}/{p.stem}": load_run(p) for p in args.runs}
    errors = classify(runs, expected)
    stable = stability(errors)
    if args.dump:
        for label, errs in errors.items():
            for e, s in zip(errs, stable[label]):
                print("\t".join([label, e.video, e.kind, e.name, e.output, e.type, "안정" if s else "흔들림"]))
        return 0
    print(report(runs, expected, errors, stable))
    return 0


if __name__ == "__main__":
    sys.exit(main())
