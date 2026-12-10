## Summary

<!-- 이 PR이 하는 일을 1~3문장으로 -->

## 변경 사항

- <!-- 바꾼 파일·기능 -->

## Test Plan

- [ ] `./gradlew build` — <!-- 결과(통과 수·실패 수) -->
- [ ] 파이썬 테스트(그 폴더를 바꾼 경우만, CI가 돌리지 않음) — <!-- 결과, 해당 없으면 "해당 없음" -->
  - `pipeline-test/`를 바꾸면: `python3 -m unittest discover -s pipeline-test -p 'test_*.py'`
  - `monitoring/`을 바꾸면: `python3 -m unittest discover -s monitoring -p 'test_*.py'` (`monitoring/grafana-cloud/`는 `-s monitoring/grafana-cloud`로 따로)
  - `docs/bench/scripts/`를 바꾸면: `python3 -m unittest discover -s docs/bench/scripts -p 'test_*.py'` (`psycopg` 패키지 필요)
- [ ] <!-- 손으로 확인한 것(화면·API 등), 없으면 "없음" -->

<!-- 위험 점수(risk:* 라벨)는 Actions가 붙인다. 스스로 매기지 않는다. 머지는 매니저가 판정과 함께 정한다. -->
