#!/usr/bin/env python3
"""장소 없는 영상의 오탐을 분석 뒤 코드로 거르는 후보들을 이미 돌린 결과(JSONL)만으로 비교한다(ADR 0074).

Gemini·카카오를 부르지 않는다. compare_runs.py가 남긴 before.jsonl의 output(최종 이름)·collectCandidates(1차 후보)만 쓴다.
제목·설명 원문, 모델 확신도, 카카오 결과는 JSONL에 없어서 각 후보는 아래 대용 규칙으로 추정한다(한계는 ADR 참고).

    python3 eval/place-extract/estimate_post_filter.py <before.jsonl> [--targets 14,16,25,40,65,92]

채점은 scoring.cjs의 기존(legacy) 포함 문자열 방식 — 영상별 recall/precision의 평균.
"""
from __future__ import annotations

import argparse
import json
import sys
import unicodedata
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "pipeline-test"))

import extract_places as ep  # noqa: E402

DEFAULT_TARGETS = "14,16,25,40,65,92"


def norm(name: str) -> str:
    return "".join(unicodedata.normalize("NFKC", name).split())


def collect_names(record: dict) -> list[str]:
    """1차 후보. 예전 기록 중 응답 객체가 통째로 들어간 경우(45번)도 펼친다."""
    names = []
    for item in record.get("collectCandidates") or []:
        if isinstance(item, str):
            names.append(item)
        elif isinstance(item, dict) and isinstance(item.get("candidates"), list):
            names.extend(n for n in item["candidates"] if isinstance(n, str))
    return names


# ---- 비교 후보(대용 규칙) ----

def rule_evidence_position(record: dict, output: list[str]) -> list[str]:
    """후보 1(근거 위치) 상한 추정: 지역·분류를 뺀 1차 후보가 하나뿐인 영상(=다른 후보 없음)의 이름을 모두 버린다.
    실제 규칙은 '그 이름이 제목·해시태그에만 있고 화면·음성 근거가 없을 때'인데, 화면·음성 근거 여부는 JSONL에도
    운영 파이프라인에도 없다(모델이 적는 audit 근거는 검증되지 않은 자기 보고). 그래서 잡는 수·잃는 수 모두 상한이다."""
    return [] if len(ep.specific_candidates(collect_names(record))) == 1 else output


def rule_area_name(record: dict, output: list[str]) -> list[str]:
    """후보 2(카카오 결과) 대용: 카카오가 행정구역·동네로 잡을 이름 = 지역·동네 이름만으로 된 이름(광안리, 해운대)."""
    return [n for n in output if not ep.is_area_name(n)]


def rule_ungrounded(record: dict, output: list[str]) -> list[str]:
    """후보 4(1차 후보 대응), 모든 영상에 적용: 지역·분류를 뺀 1차 후보 어느 것과도 이어지지 않는 이름을 버린다."""
    candidates = collect_names(record)
    if not candidates:
        return output
    return [n for n in output if ep.grounded_in_candidates(n, candidates)]


def rule_chosen(record: dict, output: list[str]) -> list[str]:
    """고른 방법 — pipeline-test/extract_places.py의 실제 구현(drop_ungrounded_places)을 이름만으로 돌린다."""
    places = [{"name": n, "category": "attraction", "address": None} for n in output]
    kept = ep.drop_ungrounded_places(places, collect_names(record))
    return [p["name"] for p in kept]


RULES = {
    "후보1 근거 위치(상한)": rule_evidence_position,
    "후보2 지역 이름(카카오 대용)": rule_area_name,
    "후보4 1차 후보 대응(모든 영상)": rule_ungrounded,
    "고른 방법(2 + 근거 얇은 영상만 4)": rule_chosen,
}


# ---- 채점(scoring.cjs legacy와 같음) ----

def _same(a: str, b: str) -> bool:
    return a == b or a in b or b in a


def legacy_scores(output: list[str], expected: list[str]) -> tuple[float, float]:
    got = [norm(n) for n in output]
    want = [norm(n) for n in expected]
    recall = (sum(any(_same(e, g) for g in got) for e in want) / len(want)) if want else (0.0 if got else 1.0)
    precision = (sum(any(_same(e, g) for e in want) for g in got) / len(got)) if got else 1.0
    return recall, precision


def case_number(record: dict) -> str:
    return record["case"].split("-", 1)[0]


def evaluate(records: list[dict], rule, targets: set[str]) -> dict:
    fixed, names_caught, lost_true, removed_false, examples = [], 0, [], 0, []
    recalls, precisions, no_place_with_output, cases = [], [], 0, 0
    for record in records:
        output = record.get("output")
        if output is None:
            continue
        expected = json.loads(record["expected"])
        after = rule(record, output)
        removed = [n for n in output if n not in after]
        for name in removed:
            if any(_same(norm(e), norm(name)) for e in expected):
                lost_true.append(f"{case_number(record)}:{name}")
            else:
                removed_false += 1
                if case_number(record) not in targets:
                    examples.append(f"{case_number(record)}:{name}")
        if case_number(record) in targets:
            names_caught += len(removed)
            if output and not after:
                fixed.append(case_number(record))
        r, p = legacy_scores(after, expected)
        if expected:
            recalls.append(r)
            if after:
                precisions.append(p)
        if not expected and after:
            no_place_with_output += 1
        cases += 1
    return {
        "fixed": fixed, "namesCaught": names_caught, "lostTrue": lost_true, "removedFalse": removed_false,
        "otherFalseRemoved": examples, "noPlaceWithOutput": no_place_with_output,
        "recall": sum(recalls) / len(recalls), "precision": sum(precisions) / len(precisions), "cases": cases,
    }


def load_records(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def render_table(records: list[dict], targets: set[str]) -> str:
    target_names = sum(len(r.get("output") or []) for r in records if case_number(r) in targets)
    base = evaluate(records, lambda record, output: output, targets)
    lines = [
        f"영상 {base['cases']}개, 대상 오탐 영상 {len(targets)}개(이름 {target_names}개). "
        "recall·precision은 정답이 있는 영상의 평균(legacy 포함 채점), 장소 없음 영상은 따로 셈.",
        "| 방법 | 대상 영상 해결 | 대상 이름 제거 | 잃는 정답 이름 | 그 밖에 지운 오답 이름 | 장소 없음 영상 오탐 | recall | precision |",
        "|---|---|---|---|---|---|---|---|",
        f"| 지금(필터 없음) | 0/{len(targets)} | 0/{target_names} | 0 | 0 | {base['noPlaceWithOutput']} "
        f"| {base['recall']:.3f} | {base['precision']:.3f} |",
    ]
    for label, rule in RULES.items():
        result = evaluate(records, rule, targets)
        lost = ", ".join(result["lostTrue"]) or "없음"
        other = ", ".join(result["otherFalseRemoved"]) or "없음"
        lines.append(
            f"| {label} | {len(result['fixed'])}/{len(targets)} ({','.join(result['fixed']) or '-'}) "
            f"| {result['namesCaught']}/{target_names} | {len(result['lostTrue'])} ({lost}) "
            f"| {len(result['otherFalseRemoved'])} ({other}) | {result['noPlaceWithOutput']} "
            f"| {result['recall']:.3f} | {result['precision']:.3f} |")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("--targets", default=DEFAULT_TARGETS)
    args = parser.parse_args()
    targets = {t.strip() for t in args.targets.split(",") if t.strip()}
    print(render_table(load_records(args.jsonl), targets))


if __name__ == "__main__":
    main()
