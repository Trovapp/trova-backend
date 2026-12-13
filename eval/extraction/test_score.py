"""score.py(Part A) 주소만 정답 위치 채점 검사(T76). 실행: python3 -m unittest test_score (eval/extraction 폴더에서, 카카오 호출 없음 — 가짜 좌표)."""
import unittest

import score

ADDRESS = {"video_no": "56", "place_name": "", "address_or_kakao_url": "대전 동구 역전시장길 54", "is_destination": "Y"}
NAMED = {"video_no": "1", "place_name": "가야랜드", "address_or_kakao_url": "", "is_destination": "Y"}
ANSWER = (36.3320, 127.4340)


def run(places, answers, coords):
    record = {"video_no": 56, "repeat": 1,
              "places": [{"name": n, "latitude": c[0] if c else None, "longitude": c[1] if c else None} for n, c in places]}
    return score.score_run(record, answers, {}, coords)


class AddressOnlyTest(unittest.TestCase):
    def test_결과_좌표가_정답_주소에서_200m_안이면_맞음(self):
        s = run([("역전시장", (36.3330, 127.4340))], [ADDRESS], {0: ANSWER})  # 약 111m
        self.assertEqual((s["tp"], s["fp"], s["fn"]), (1, 0, 0))
        self.assertEqual(s["rows"][0]["answer_place_name"], "(주소) 대전 동구 역전시장길 54")

    def test_200m_밖이면_오탐이고_정답은_누락(self):
        s = run([("대전역", (36.3350, 127.4340))], [ADDRESS], {0: ANSWER})  # 약 334m
        self.assertEqual((s["tp"], s["fp"], s["fn"]), (0, 1, 1))
        self.assertEqual(s["rows"][-1]["answer_place_name"], "(주소) 대전 동구 역전시장길 54")

    def test_결과_좌표가_없으면_맞음으로_세지_않는다(self):
        s = run([("없는가게", None)], [ADDRESS], {0: ANSWER})
        self.assertEqual((s["tp"], s["fp"], s["fn"]), (0, 1, 1))

    def test_정답_1곳에는_결과_1개만_대응한다(self):
        near = (36.3330, 127.4340)
        s = run([("역전시장", near), ("역전시장 2", near)], [ADDRESS], {0: ANSWER})
        self.assertEqual((s["tp"], s["fp"], s["fn"]), (1, 1, 0))

    def test_이름_정답은_예전과_같다(self):
        s = run([("가야랜드", (35.0, 128.0)), ("다른곳", (35.0, 128.0))], [NAMED], {0: (35.0, 128.0)})
        self.assertEqual((s["tp"], s["fp"], s["fn"]), (1, 1, 0))


class LoadAnswersTest(unittest.TestCase):
    def test_주소만_정답은_남기고_빈_줄은_장소_없음으로_둔다(self):
        answers = score.load_answers()
        self.assertEqual([a["address_or_kakao_url"] for a in answers[56]], ["대전 동구 역전시장길 54"])
        for no in (5, 14, 15, 16, 25, 40, 65, 91, 92):  # '장소 없음' 9개
            self.assertEqual(answers[no], [], no)
        # 71·75·77·84·85·86은 사용자 정답 문서(2026-12-10)의 장소 정답이다('장소 없음'으로 넣은 것은 실수).
        names = {no: [a["place_name"] for a in answers[no]] for no in (71, 75, 77, 84, 85, 86)}
        self.assertEqual(names, {71: ["김종구식맛치킨 전주점"], 75: ["가평화로산장"], 77: ["통영중앙시장"],
                                 84: ["평창 알파인코스터"], 85: ["문발애직화불백"], 86: ["두물머리 연핫도그"]})


if __name__ == "__main__":
    unittest.main()
