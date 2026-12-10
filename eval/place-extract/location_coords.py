#!/usr/bin/env python3
"""위치 채점(정답이 주소뿐인 영상, T76)에 쓸 좌표를 카카오 로컬 API(무료)에서 받아 캐시에 넣는다. compare_summary.cjs 전에 한 번 돌린다.

    KAKAO_REST_API_KEY=<키> python3 eval/place-extract/location_coords.py <compare_runs 결과 폴더>

- 정답 주소 → eval/extraction/answer_coords.json — Part A(score.py)의 answer_coord를 그대로 쓴다(주소 검색, 없으면 키워드 검색).
- 분석이 낸 장소 이름 → eval/extraction/name_coords.json({정답 주소: {이름: 좌표|null}}) — 정답 주소 좌표에서 반경
  NAME_SEARCH_RADIUS_M 안의 카카오 키워드 검색 1위(정확도순). 전국 1위를 쓰면 체인점·흔한 이름이 다른 지역 지점으로 굳는다(ADR 0073).
  반경 안 결과가 없으면 null — 채점에서 '위치 못 찾음'(틀림)이다. 정답 주소 좌표를 못 받은 영상은 이름을 찾지 않는다.
- 캐시에 있는 값은 다시 부르지 않는다(재현성). 위치 채점 영상(promptfooconfig.yaml의 answer_address)의 출력만 찾는다.
- 키는 환경 변수로만 읽고 출력·캐시에 남기지 않는다. 채점(거리 계산)은 compare_summary.cjs가 캐시만 읽어 한다(API 호출 없음).
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
EXTRACTION = HERE.parent / "extraction"
sys.path.insert(0, str(EXTRACTION))

import compare_runs  # noqa: E402
import score  # noqa: E402

ANSWER_CACHE = score.COORD_CACHE
NAME_CACHE = EXTRACTION / "name_coords.json"
NAME_SEARCH_RADIUS_M = 20000  # 정답 좌표 중심 20km(카카오 radius 최대) — 시·군 단위 '그 지역 안 1위'


def kakao_keyword_near(name: str, center: tuple) -> list[dict]:
    """정답 좌표(center = 위도, 경도) 반경 안에서 정확도순 1위."""
    params = {"query": name, "size": 1, "y": center[0], "x": center[1], "radius": NAME_SEARCH_RADIUS_M}
    return score.kakao("/v2/local/search/keyword.json", params).get("documents", [])


def name_coord(name: str, center: tuple, cache: dict, search=kakao_keyword_near):
    if name not in cache:
        docs = search(name, center)
        cache[name] = [float(docs[0]["y"]), float(docs[0]["x"])] if docs else None
    return cache[name]


def fill(tests: list[dict], records: list[dict], answer_cache: dict, name_cache: dict,
         answer_lookup=score.answer_coord, search=kakao_keyword_near) -> dict:
    """위치 채점 영상의 정답 주소와 출력 이름을 캐시에 채운다. 처리 실패(출력 없음) 기록은 건너뛴다."""
    addresses = {t["case"].split("-", 1)[0]: t["answer_address"] for t in tests if t.get("answer_address")}
    centers = {address: answer_lookup({"place_name": "", "address_or_kakao_url": address}, answer_cache)
               for address in addresses.values()}
    names = 0
    for record in records:
        address = addresses.get(record["case"].split("-", 1)[0])
        if address and centers[address] and isinstance(record.get("output"), list):
            for name in record["output"]:
                name_coord(name, tuple(centers[address]), name_cache.setdefault(address, {}), search)
                names += 1
    return {"addresses": len(addresses), "names": names}


def read_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("사용: location_coords.py <결과 폴더>")
    out = Path(sys.argv[1])
    records = []
    for label in compare_runs.LABELS:
        path = out / f"{label}.jsonl"
        if path.exists():
            records += [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    answer_cache, name_cache = read_json(ANSWER_CACHE), read_json(NAME_CACHE)
    counts = fill(compare_runs.load_tests(), records, answer_cache, name_cache)
    ANSWER_CACHE.write_text(json.dumps(answer_cache, ensure_ascii=False, indent=2), encoding="utf-8")
    NAME_CACHE.write_text(json.dumps(name_cache, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"정답 주소 {counts['addresses']}곳, 출력 이름 {counts['names']}개 확인 → "
          f"{ANSWER_CACHE.relative_to(HERE.parents[1])}, {NAME_CACHE.relative_to(HERE.parents[1])}")


if __name__ == "__main__":
    main()
