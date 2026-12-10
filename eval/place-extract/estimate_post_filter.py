#!/usr/bin/env python3
"""장소 없는 영상의 오탐을 분석 뒤 코드로 거르는 후보들을 이미 돌린 결과(JSONL)만으로 비교한다(ADR 0074).

Gemini·카카오를 부르지 않는다. compare_runs.py가 남긴 before.jsonl의 output(최종 이름)·collectCandidates(1차 후보)만 쓴다.
제목·설명 원문, 모델 확신도, 카카오 결과는 JSONL에 없어서 각 후보는 아래 대용 규칙으로 추정한다(한계는 ADR 참고).

    python3 eval/place-extract/estimate_post_filter.py <before.jsonl> [--answers answers.csv] [--targets 14,16,25,40,65,92]

채점은 scoring.cjs의 기존(legacy) 포함 문자열 방식 — 영상별 recall/precision의 평균.
--answers를 주면 JSONL의 expected 대신 그 정답(eval/extraction/answers.csv 형식)을 쓴다. JSONL의 expected는
실측 당시 정답이라, PR #633 정정(빈 정답 6개를 장소로, 장소 없음은 9개) 전 세트다. 이름 없이 주소만 적힌 정답 영상은
이름 채점에서 빼고(build_config.py와 같은 기준, 위치 채점은 카카오가 필요해 여기서는 못 함) 그 영상에서 지운 이름을 따로 센다.
"""
from __future__ import annotations

import argparse
import csv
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


def rule_chosen_with_thin_max(limit: int):
    """고른 방법에서 '근거 얇은 영상' 기준(THIN_EVIDENCE_MAX_CANDIDATES)만 바꾼 것 — 민감도 비교용."""
    def rule(record: dict, output: list[str]) -> list[str]:
        original = ep.THIN_EVIDENCE_MAX_CANDIDATES
        ep.THIN_EVIDENCE_MAX_CANDIDATES = limit
        try:
            return rule_chosen(record, output)
        finally:
            ep.THIN_EVIDENCE_MAX_CANDIDATES = original
    return rule


RULES = {
    "후보1 근거 위치(상한)": rule_evidence_position,
    "후보2 지역 이름만(카카오 미사용 대용)": rule_area_name,
    "후보4 1차 후보 대응(모든 영상)": rule_ungrounded,
    "고른 방법(지역 이름만 + 근거 얇은 영상만 4)": rule_chosen,
    "고른 방법, 얇은 기준 1개 이하": rule_chosen_with_thin_max(1),
    "고른 방법, 얇은 기준 3개 이하": rule_chosen_with_thin_max(3),
}


def load_answers(path: Path) -> dict[str, dict]:
    """answers.csv → 영상 번호별 {"names": 이름 정답(경유지 N 제외), "addressOnly": 이름 없이 주소만 있는가}."""
    answers: dict[str, dict] = {}
    with path.open(encoding="utf-8", newline="") as handle:
        for row in csv.DictReader(handle):
            entry = answers.setdefault(row["video_no"].strip(), {"names": [], "addresses": []})
            name = row["place_name"].strip()
            if name and row.get("is_destination", "Y").strip().upper() != "N":
                entry["names"].append(name)
            elif not name and row.get("address_or_kakao_url", "").strip():
                entry["addresses"].append(row["address_or_kakao_url"].strip())
    return {no: {"names": a["names"], "addressOnly": not a["names"] and bool(a["addresses"])}
            for no, a in answers.items()}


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


def evaluate(records: list[dict], rule, targets: set[str], answers: dict[str, dict] | None = None) -> dict:
    fixed, names_caught, lost_true, removed_false, examples = [], 0, [], 0, []
    recalls, precisions, no_place_with_output, cases = [], [], 0, 0
    no_place_cases, address_only_removed = 0, []
    for record in records:
        output = record.get("output")
        if output is None:
            continue
        after = rule(record, output)
        removed = [n for n in output if n not in after]
        if answers is not None:
            answer = answers.get(case_number(record), {"names": [], "addressOnly": False})
            if answer["addressOnly"]:
                # 위치로만 채점하는 영상 — 이름 채점·장소 없음 셈에서 빼고, 지운 이름만 따로 센다.
                address_only_removed += [f"{case_number(record)}:{n}" for n in removed]
                cases += 1
                continue
            expected = answer["names"]
        else:
            expected = json.loads(record["expected"])
        if not expected:
            no_place_cases += 1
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
        "otherFalseRemoved": examples, "noPlaceWithOutput": no_place_with_output, "noPlaceCases": no_place_cases,
        "addressOnlyRemoved": address_only_removed,
        "recall": sum(recalls) / len(recalls), "precision": sum(precisions) / len(precisions), "cases": cases,
    }


def thin_evidence_removals(records: list[dict], answers: dict[str, dict] | None = None) -> dict:
    """고른 방법의 (2) 근거 얇은 영상 규칙이 지운 이름을 정답·오답·주소만 정답으로 나눠 센다(ADR 0074 한계 점검)."""
    thin_cases, removed = 0, []
    for record in records:
        output = record.get("output")
        candidates = collect_names(record)
        if output is None or not candidates:
            continue
        if len(ep.specific_candidates(candidates)) > ep.THIN_EVIDENCE_MAX_CANDIDATES:
            continue
        thin_cases += 1
        number = case_number(record)
        if answers is not None:
            answer = answers.get(number, {"names": [], "addressOnly": False})
            expected, address_only = answer["names"], answer["addressOnly"]
        else:
            expected, address_only = json.loads(record["expected"]), False
        for name in output:
            if ep.is_area_name(name) or ep.grounded_in_candidates(name, candidates):
                continue
            verdict = ("주소만 정답" if address_only
                       else "정답" if any(_same(norm(e), norm(name)) for e in expected) else "오답")
            removed.append(f"{number}:{name}({verdict})")
    return {"thinCases": thin_cases, "removed": removed}


def load_records(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def render_table(records: list[dict], targets: set[str], answers: dict[str, dict] | None = None) -> str:
    target_names = sum(len(r.get("output") or []) for r in records if case_number(r) in targets)
    base = evaluate(records, lambda record, output: output, targets, answers)
    source = "answers.csv(정정된 정답)" if answers is not None else "JSONL expected(실측 당시 정답)"
    lines = [
        f"정답: {source}. 영상 {base['cases']}개, 장소 없음 영상 {base['noPlaceCases']}개, "
        f"대상 오탐 영상 {len(targets)}개(이름 {target_names}개). "
        "recall·precision은 이름 정답이 있는 영상의 평균(legacy 포함 채점), 장소 없음·주소만 정답 영상은 따로 셈.",
        "| 방법 | 대상 영상 해결 | 대상 이름 제거 | 잃는 정답 이름 | 그 밖에 지운 오답 이름 | 주소만 정답 영상에서 지운 이름 "
        "| 장소 없음 영상 오탐 | recall | precision |",
        "|---|---|---|---|---|---|---|---|---|",
        f"| 지금(필터 없음) | 0/{len(targets)} | 0/{target_names} | 0 | 0 | 0 "
        f"| {base['noPlaceWithOutput']}/{base['noPlaceCases']} | {base['recall']:.3f} | {base['precision']:.3f} |",
    ]
    for label, rule in RULES.items():
        result = evaluate(records, rule, targets, answers)
        lost = ", ".join(result["lostTrue"]) or "없음"
        other = ", ".join(result["otherFalseRemoved"]) or "없음"
        address = ", ".join(result["addressOnlyRemoved"]) or "없음"
        lines.append(
            f"| {label} | {len(result['fixed'])}/{len(targets)} ({','.join(result['fixed']) or '-'}) "
            f"| {result['namesCaught']}/{target_names} | {len(result['lostTrue'])} ({lost}) "
            f"| {len(result['otherFalseRemoved'])} ({other}) | {len(result['addressOnlyRemoved'])} ({address}) "
            f"| {result['noPlaceWithOutput']}/{result['noPlaceCases']} "
            f"| {result['recall']:.3f} | {result['precision']:.3f} |")
    thin = thin_evidence_removals(records, answers)
    lines.append(f"\n근거 얇은 영상(구체 후보 {ep.THIN_EVIDENCE_MAX_CANDIDATES}개 이하) {thin['thinCases']}개, "
                 f"그 규칙으로 지운 이름 {len(thin['removed'])}개: {', '.join(thin['removed']) or '없음'}")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("--answers", type=Path, help="eval/extraction/answers.csv 형식의 정답(주면 JSONL expected 대신 씀)")
    parser.add_argument("--targets", default=DEFAULT_TARGETS)
    args = parser.parse_args()
    targets = {t.strip() for t in args.targets.split(",") if t.strip()}
    answers = load_answers(args.answers) if args.answers else None
    print(render_table(load_records(args.jsonl), targets, answers))


if __name__ == "__main__":
    main()
