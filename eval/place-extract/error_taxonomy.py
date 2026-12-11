#!/usr/bin/env python3
"""장소 추출 오답 전수 분류(T82). 이미 있는 실행 결과(jsonl)만 읽는다 — Gemini·카카오 호출 없음.

    python eval/place-extract/error_taxonomy.py RUN.jsonl [RUN2.jsonl ...] \
        [--answers eval/extraction/answers.csv] [--videos eval/extraction/videos.csv] [--dump]

- 정답은 build_config.py와 같은 기준으로 만든다: is_destination=N 정답은 빼고, 이름 없이 주소만 있는 영상은 이름 채점에서 뺀다.
- 채점은 scoring.cjs와 같다: 기존(legacy) = 공백 제거 후 한쪽이 다른 쪽을 포함하면 맞음, strict = NFKC·공백 제거 후 완전히 같음.
  평균은 compare_summary.cjs처럼 처리 실패·장소 없음 영상을 빼고 낸다.
- 오답 하나 = (영상, 종류, 이름). 종류: miss(놓친 정답), fp(정답 아닌 출력), loose(기존 채점은 맞지만 strict는 틀림),
  near(이름이 비슷하지만 기존 채점도 틀림 — 고치면 miss·fp 하나씩이 같이 풀린다), dup(이미 맞은 정답과 기존 채점으로 겹치는
  추가 출력 — strict 정밀도만 깎는다), fail(처리 실패), noplace_fp(장소 없음 영상 출력).
- 유형은 규칙으로 먼저 붙이고, 사람이 영상·정답을 보고 정한 유형(LABELS)이 있으면 그것을 쓴다.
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
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ANSWERS = ROOT / "eval" / "extraction" / "answers.csv"
VIDEOS = ROOT / "eval" / "extraction" / "videos.csv"

# 사람이 정한 유형: (영상 번호, 이름) → 유형. 이름은 출력(fp) 또는 정답(miss·near·loose의 정답 쪽) 이름 그대로.
LABELS: dict[tuple[str, str], str] = {}


def strict_norm(s: str) -> str:
    return re.sub(r"\s+", "", unicodedata.normalize("NFKC", s))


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


def load_expected(answers: Path, videos: Path) -> dict[str, list[str]]:
    """영상 번호 → 이름 정답(build_config.py와 같은 기준). 이름 채점에서 빠지는 영상은 없다."""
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
            address_only = [r for r in rows[no]
                            if not r["place_name"].strip() and r.get("address_or_kakao_url", "").strip()]
            if address_only:
                continue  # 위치 채점 영상 — 이름 채점 대상이 아니다
            expected[no] = names
    return expected


def load_side_places(answers: Path) -> dict[str, set[str]]:
    """정답 문서가 경유지(is_destination=N)로 적은 이름 — 출력되면 오탐이지만 영상에 실제로 나온 곳."""
    side: dict[str, set[str]] = defaultdict(set)
    with answers.open(encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if row["place_name"].strip() and row.get("is_destination", "Y").strip().upper() == "N":
                side[row["video_no"]].add(strict_norm(row["place_name"]))
    return side


def load_notes(answers: Path) -> dict[str, str]:
    notes: dict[str, list[str]] = defaultdict(list)
    with answers.open(encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if row.get("note", "").strip():
                notes[row["video_no"]].append(row["note"].strip())
    return {k: " / ".join(v) for k, v in notes.items()}


def load_run(path: Path) -> dict[str, dict]:
    records = {}
    with path.open(encoding="utf-8") as f:
        for line in f:
            if line.strip():
                r = json.loads(line)
                records[r["case"].split("-")[0]] = r
    return records


@dataclass
class Error:
    video: str
    kind: str          # miss / fp / loose / near / fail / noplace_fp
    name: str          # 정답 이름(miss·loose·near·fail) 또는 출력 이름(fp·noplace_fp)
    output: str = ""   # loose·near의 출력 쪽 이름
    type: str = ""

    @property
    def key(self) -> tuple[str, str, str]:
        return (self.video, self.kind, strict_norm(self.name))


def find_errors(no: str, record: dict | None, expected: list[str]) -> list[Error]:
    output = record.get("output") if record else None
    if not isinstance(output, list):
        return [Error(no, "fail", e) for e in expected] or [Error(no, "fail", "(장소 없음 영상)")]
    if not expected:
        return [Error(no, "noplace_fp", g) for g in output]
    left_e = [e for e in expected]
    left_g = []
    for g in output:  # strict로 맞은 것을 먼저 지운다(scoring.cjs와 같은 순서)
        i = next((i for i, e in enumerate(left_e) if strict_norm(e) == strict_norm(g)), None)
        if i is None:
            left_g.append(g)
        else:
            left_e.pop(i)
    errors = []
    for kind, same in (("loose", legacy_same), ("near", lambda a, b: char_similarity(a, b) >= 0.6)):
        for e in list(left_e):
            candidates = [g for g in left_g if same(e, g)]
            if candidates:
                g = max(candidates, key=lambda g: char_similarity(e, g))
                errors.append(Error(no, kind, e, g))
                left_e.remove(e)
                left_g.remove(g)
    errors += [Error(no, "miss", e) for e in left_e]
    # 기존 채점에서는 정답 하나에 출력 여럿이 맞을 수 있다(예: '해운대'·'해운대시장') — 그런 출력은 fp가 아니라 중복이다.
    for g in left_g:
        kind = "dup" if any(legacy_same(e, g) for e in expected) else "fp"
        errors.append(Error(no, kind, g))
    return errors


def auto_type(err: Error, record: dict | None, side: set[str], note: str) -> str:
    if err.kind == "fail":
        return "처리 실패"
    if err.kind == "noplace_fp":
        return "장소 없음 오탐"
    if err.kind == "loose":
        a, b = strict_norm(err.name), strict_norm(err.output)
        return "정답 일부만 냄(이름 짧게)" if len(b) < len(a) else "이름에 군더더기(지점·지역·설명 붙임)"
    if err.kind == "near":
        return "철자·표기 차이"
    if err.kind == "dup":
        return "정답과 겹치는 추가 출력(합치기·쪼개기)"
    if err.kind == "fp":
        if strict_norm(err.name) in side:
            return "경유지 출력(정답 문서가 N으로 뺀 곳)"
        return "미분류 오탐"
    # miss
    output = record.get("output") or []
    if record.get("notPlace") or not output:
        return "통째 놓침(장소 아님·출력 없음)"
    if "이름 없음" in note:
        return "영상에 이름 없음(정답 문서 판단)"
    candidates = [strict_norm(c) for c in record.get("collectCandidates") or []]
    if any(legacy_same(strict_norm(err.name), c) or char_similarity(err.name, c) >= 0.6 for c in candidates):
        return "정답 일부만 냄(1차 후보엔 있었음)"
    return "정답 일부만 냄(1차 후보부터 없음)"


def classify(runs: dict[str, dict[str, dict]], expected: dict[str, list[str]],
             side: dict[str, set[str]], notes: dict[str, str]) -> dict[str, list[Error]]:
    result = {}
    for label, records in runs.items():
        errors = []
        for no, names in expected.items():
            record = records.get(no)
            if record is None:
                continue
            for err in find_errors(no, record, names):
                err.type = LABELS.get((no, err.name)) or auto_type(err, record, side.get(no, set()), notes.get(no, ""))
                errors.append(err)
        result[label] = errors
    return result


def corrected_output(no: str, record: dict, expected: list[str], fixed: list[Error]) -> list[str] | None:
    """fixed 오답을 다 맞혔다고 볼 때의 출력."""
    output = record.get("output")
    if any(e.kind == "fail" for e in fixed):
        return list(expected)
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
          fix_types: set[str] = frozenset()) -> dict[str, float]:
    by_video: dict[str, list[Error]] = defaultdict(list)
    for e in errors:
        if e.type in fix_types:
            by_video[e.video].append(e)
    sums = Counter()
    count = 0
    noplace_fp = 0
    for no, names in expected.items():
        record = records.get(no)
        if record is None:
            continue
        output = corrected_output(no, record, names, by_video.get(no, []))
        if output is None:
            continue  # 처리 실패는 평균에서 뺀다(compare_summary.cjs)
        if not names:
            noplace_fp += bool(output)
            continue
        count += 1
        r, p = legacy_scores(output, names)
        sr, sp = strict_scores(output, names)
        sums.update({"recall": r, "precision": p, "strict_recall": sr, "strict_precision": sp})
    result = {k: sums[k] / count for k in ("recall", "precision", "strict_recall", "strict_precision")}
    result["videos"] = count
    result["noplace_fp"] = noplace_fp
    return result


def stability(errors_by_run: dict[str, list[Error]]) -> dict[tuple, str]:
    """오답 key → '안정'(모든 실행에 있음) / '흔들림'(일부 실행만)."""
    sets = [{e.key for e in errs} for errs in errors_by_run.values()]
    every = set.intersection(*sets) if sets else set()
    return {key: ("안정" if key in every else "흔들림") for s in sets for key in s}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("runs", nargs="+", type=Path)
    parser.add_argument("--answers", type=Path, default=ANSWERS)
    parser.add_argument("--videos", type=Path, default=VIDEOS)
    parser.add_argument("--dump", action="store_true", help="오답을 한 줄씩 출력(유형 정하기용)")
    args = parser.parse_args(argv)

    expected = load_expected(args.answers, args.videos)
    side, notes = load_side_places(args.answers), load_notes(args.answers)
    runs = {f"{p.parent.name}/{p.stem}": load_run(p) for p in args.runs}
    errors = classify(runs, expected, side, notes)
    stable = stability(errors)

    if args.dump:
        for label, errs in errors.items():
            for e in errs:
                rec = runs[label][e.video]
                print("\t".join([label, e.video, e.kind, e.name, e.output, e.type, stable[e.key],
                                 json.dumps(expected[e.video], ensure_ascii=False),
                                 json.dumps(rec.get("output"), ensure_ascii=False),
                                 json.dumps(rec.get("collectCandidates"), ensure_ascii=False),
                                 notes.get(e.video, "")]))
        return 0
    print(report(runs, expected, errors, stable))
    return 0


def report(runs, expected, errors, stable) -> str:
    return ""


if __name__ == "__main__":
    sys.exit(main())
