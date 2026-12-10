# 묶음 개인화 SQL — 후보 벡터 변환을 후보마다 한 번만 (T79, 2026-12-10)

작성: 2026-12-10, T79. 기준 `origin/main` `73edfa9e`. T78(PR #634, `docs/monitoring/2026-12-10-gap-recommendations-next/`)이 찾은 개선 후보 A를 구현했다.
사용자가 A만 골랐다(2026-12-10). B(빈 시간별 Google 검색 병렬)와 C(빈 시간 사이 DB 단계 묶기)는 하지 않았다.

> **윈도우 도커에서 잼.** Windows 11 노트북, Docker Desktop(WSL2), Testcontainers. 맥 측정·운영 측정과 숫자를 직접 비교하지 않는다.
> 운영 서버·운영 DB·개발 DB·루트 `.env`·실제 외부 API(Google·Gemini)는 쓰지 않았다. 외부 호출은 모두 가짜 응답이다. 배포하지 않았다.

## 결론 (먼저)

| | 전 (`origin/main`) | 후 (이 브랜치) | 변화 |
|---|---:|---:|---:|
| DB 안 시간: 신호 100 · 후보 20 (중앙값) | 282.7ms | 19.5ms | **−93%** |
| DB 안 시간: 신호 1,000 · 후보 20 (중앙값) | 2,571.2ms | 80.2ms | **−97%** |
| 빈 시간 1개 · 후보 20 (API 평균, DB 지연 30ms) | 900.2ms | 653.9ms | **−246ms (−27%)** |
| 빈 시간 3개 · 후보 20씩 (API 평균) | 2,541.1ms | 1,815.0ms | **−726ms (−29%)** |
| 대안 장소 API · 후보 20 (API 평균) | 1,027.1ms | 777.8ms | **−249ms (−24%)** |
| 요청당 SQL 수 | 6 / 16 / 7 | 6 / 16 / 7 | 그대로 |
| 결과 줄(후보 id + 유사도 비트) | — | — | **6설정 모두 같음**(해시 비교), 동일성 테스트 4건 통과 |

숫자는 ABBA 네 번 실행 중 같은 쪽 두 번의 평균이다(아래 표에 실행별 값).

---

## 원인

`UserPreferenceSignalRepository.findCandidateSimilarities`(#482)는 후보마다 사용자 신호 top-5를 `CROSS JOIN LATERAL`로 고른다.
후보 벡터는 이전 후보별 경로와 값을 맞추려고 `CAST(CAST(c.embedding AS text) AS vector)`로 바꿨다가 되돌려 비교했다.
이 식이 바깥 후보 값(`c.embedding`)에 기대면서 LATERAL 안 SELECT·ORDER BY에 있었기 때문에, PostgreSQL이 **안쪽 신호 줄마다**
768개 수를 문자열로 만들었다가 다시 읽었다. 고치기 전 실행 계획(이 작업의 실패 테스트 출력, `failing-before-fix.xml`):

```
->  Hash Join  (actual time=0.179..13.285 rows=104 loops=19)
      Output: ('1'::double precision - (p.embedding <=> ((c.embedding)::text)::vector)), (p.embedding <=> ((c.embedding)::text)::vector)
Execution Time: 253.147 ms
```

그래서 시간이 신호 수 × 후보 수에 비례했고, `user_id` 인덱스로는 줄지 않았다(T78 측정 — 찾기가 아니라 계산이 원인).

## 왜 이 방법인가 (다른 방법과 비교)

| 방법 | 값이 같은가 | 바꿀 것 | 판단 |
|---|---|---|---|
| **`WITH c AS MATERIALIZED (…)`에서 후보마다 한 번 변환 (고름)** | 같다 — 같은 text 왕복 변환을 그대로 쓰고, 계산 위치만 후보 줄로 옮긴다. 4번 실행·6설정 해시 동일, 동일성 테스트 통과 | SQL 한 개 | `MATERIALIZED`는 PostgreSQL 12+에서 "이 CTE를 인라인하지 말라"는 문서화된 지시다. 운영은 PostgreSQL 17(Supabase). 뜻이 SQL에 드러나고, 빼면 테스트가 잡는다(변형 검사 a) |
| LATERAL 안 서브쿼리(`CROSS JOIN LATERAL (SELECT CAST(...) AS ev OFFSET 0)` 등) | 같게 만들 수 있다 | SQL 한 개 | `OFFSET 0`이 끌어올리기(pull-up)를 막는 것은 플래너 동작에 기대는 관용구라 의도가 덜 드러난다. 빼거나 정리하면 조용히 원래 문제로 돌아간다. 재지 않았다 |
| 변환을 빼고 `c.embedding`을 바로 쓰기 | **따로 증명해야 함** — `embedding`은 이미 `vector(768)` 칸이라 text 왕복은 이전 경로와 값을 맞추려는 장치다. 왕복이 항등(float4 최단 표기 → 같은 비트)이면 같지만, 그 증명은 이번 범위 밖 | SQL 한 개 | 가장 단순하고 CTE도 필요 없다. 다음에 할 수 있는 정리 후보로 남긴다 |
| 칸을 vector 타입으로 바꾸기(스키마 변경) | — | 운영 DB 마이그레이션 | 칸은 이미 vector다(`PlaceRepository` 주석, 운영 칸). 바꿀 스키마가 없고, 운영 DB 변경은 이 작업 규칙 밖 |
| 앱에서 계산(신호 벡터를 읽어 Java로 코사인) | **다를 수 있다** — pgvector와 Java의 부동소수 계산 순서가 달라 비트 동일을 보장하기 어렵다 | 서비스·저장소 | 신호 1,000개면 요청마다 768 × 1,000개 수를 전송·파싱한다. 1/8 OCPU 운영 서버 힙·CPU에 불리하다 |
| 후보별 쿼리로 되돌리기 | 같다 | 서비스 | DB 안 시간은 비슷하지만 왕복이 후보 수 × 2번(운영 31.5ms 기준 후보 20개에 약 1.26초)으로 돌아간다 |

## 고친 SQL

`src/main/java/com/trova/backend/repository/UserPreferenceSignalRepository.java` `findCandidateSimilarities`:

```sql
WITH c AS MATERIALIZED (
    SELECT id, CAST(CAST(embedding AS text) AS vector) AS ev
    FROM places
    WHERE id IN (:candidateIds) AND embedding IS NOT NULL
)
SELECT c.id AS candidateId, top_signals.similarity AS similarity
FROM c
CROSS JOIN LATERAL (
    SELECT 1 - (p.embedding <=> c.ev) AS similarity, p.embedding <=> c.ev AS distance
    FROM user_preference_signals s
    JOIN places p ON s.place_id = p.id
    WHERE s.user_id = :userId AND p.embedding IS NOT NULL
    ORDER BY p.embedding <=> c.ev
    LIMIT 5
) top_signals
ORDER BY c.id, top_signals.distance
```

고친 뒤 실행 계획(`passing-after-fix.xml`): 변환은 CTE 안 `Index Scan … rows=19 loops=1`에서 한 번씩만, 안쪽은 `c.ev`를 쓴다. 같은 데이터에서 253ms → 8.2ms.

---

## 테스트로 무엇을 확인했나

### 왜 Testcontainers(PostgreSQL 17 + pgvector)인가

- H2에는 `vector` 형과 `<=>` 연산자가 없어 개인화 SQL이 실패하고 `PersonalizationService`가 0점으로 폴백한다 — **H2에서는 틀린 SQL도 통과한다.**
- 목(mock)은 SQL을 실행하지 않는다. 문제(줄마다 다시 계산)는 PostgreSQL 실행기 동작이라 실제 DB의 실행 계획에서만 보인다.
- 그래서 운영과 같은 주 버전의 `pgvector/pgvector:0.8.1-pg17` 컨테이너를 쓴다. Docker가 없으면 `@Testcontainers(disabledWithoutDocker = true)`로 건너뛰므로, 실행할 때마다 "건너뜀 0"을 따로 확인했다.

### 새 테스트 `PersonalizationCastOnceTest` (2건)

데이터: 사용자 신호 100개 + 경계 신호(0 벡터 → NaN, embedding 없음, 같은 벡터 두 곳 → 거리 동점, 같은 장소 두 번) + 다른 사용자 신호 200개,
후보 20개(신호 근처·무작위·신호와 같은 벡터·0 벡터·embedding 없음).

| 테스트 | 확인하는 것 | 방법 |
|---|---|---|
| `묶음_SQL은_후보_벡터_변환을_신호_줄마다가_아니라_후보마다_한_번만_한다` | 변환 계산 횟수 ≤ 후보 수(그리고 ≥ 1 — 검출 문자열이 계획에 있는지) | 저장소에 **실제로 붙은** `@Query` 문자열을 리플렉션으로 읽어 `EXPLAIN (ANALYZE, VERBOSE, FORMAT JSON)`. 자기 칸(Output·Sort Key·Filter)에 `::text)::vector`가 보이는 노드의 실제 줄 수 × 반복 수를 더한다. 복사본을 재면 고친 SQL을 확인하지 못하므로 저장소에서 읽는다 |
| `고친_SQL은_고치기_전_SQL과_줄_순서_유사도_비트가_같다` | 고치기 전 SQL(테스트 안 상수)과 줄·순서·유사도 비트 동일, 저장소 메서드(Hibernate 바인딩)도 동일 | 신호 있는 사용자·신호 없는 사용자 × 후보 20개·앞 5개·경계 3개(같은 벡터·0 벡터·null). 신호 있는 사용자는 19 × 5줄(0 벡터 후보는 NaN 5줄), 신호 없는 사용자는 0줄. 후보 0개는 서비스가 SQL 없이 빈 결과(`IN ()`은 SQL 오류라 서비스가 막는다) |

### 고치기 전 실패 (현재 `origin/main` SQL)

```
PersonalizationCastOnceTest > 묶음_SQL은_후보_벡터_변환을_신호_줄마다가_아니라_후보마다_한_번만_한다() FAILED
    java.lang.AssertionError at PersonalizationCastOnceTest.java:230
Expecting actual:  2356L
to be between:     [1L, 20L]
2 tests completed, 1 failed
```

2,356 = Hash Join 104줄 × 19번 + 위 노드(Sort·Limit·Nested Loop)가 같은 식을 넘겨 받은 몫. 실행 시간 253ms. 비트 비교 테스트는 고치기 전에도 통과(같은 SQL끼리 비교라 당연 — 고친 뒤를 지키는 테스트).
원문: `failing-before-fix.xml`.

### 고친 뒤

| 테스트 | 결과 |
|---|---|
| `PersonalizationCastOnceTest` | 2 / 실패 0 / 건너뜀 0 — 변환 19번(임베딩 있는 후보 19개), 8.2ms |
| `PersonalizationPgvectorEquivalenceTest`(기존, 이전 후보별 경로와 70쌍 top-5·점수 비트 비교, 추천 순서, 대안 응답, SQL 수 7회) | 4 / 0 / 0 |
| `PersonalizationServiceTest`(H2·목, 평균·폴백) | 14 / 0 / 0 |

경계(신호 0개·embedding NULL·0 벡터 NaN·거리 동점·같은 장소 중복 신호·후보 0개)는 기존 동일성 테스트 픽스처(사용자 A~E)와 새 테스트 픽스처가 함께 덮는다.

### 변형 검사 (커밋하지 않고 되돌림)

| 바꾼 것 | 잡은 테스트 | 결과 |
|---|---|---|
| (a) `MATERIALIZED` 빼기(CTE 인라인) | `PersonalizationCastOnceTest` 변환 횟수 | **1건 실패**(변환 2,356번, 259.6ms). 동일성 테스트 4건·비트 비교 1건은 통과 — 값은 같고 느려지기만 하므로 정상. **이 회귀는 새 테스트만 잡는다** |
| (b) `LIMIT 5` → `LIMIT 6` | 비트 비교(`PersonalizationCastOnceTest:241`), 동일성 `:272`(줄 단위 top-5), `:363`(대안 응답), `:409`(빈 시간 추천 순서) | **6건 중 4건 실패**. 변환 횟수·SQL 수 테스트는 통과(정상) |
| (c) 안쪽 거리 정렬 역순(`ORDER BY p.embedding <=> c.ev DESC`) | 비트 비교 `:241`, 동일성 `:272`, `:330`(대안 API 이유 문구), `:363`, `:409` | **6건 중 5건 실패** |

매번 `git checkout -- <저장소 파일>`로 되돌리고 `git status`가 깨끗한지 확인했다.

---

## 측정 (윈도우 도커, ABBA)

### 방법

측정 테스트 `src/test/java/com/trova/backend/recommendation/PersonalizationCastOnceMeasurementTest.java`(새 파일). 기본 `./gradlew test`에서는 꺼져 있고
빈 파일 `build/cast-once/ENABLE`이 있을 때만 돈다(T78 측정 테스트와 같은 방식, `build/`는 git에 올라가지 않는다).
저장소에 붙은 SQL을 리플렉션으로 읽어 재므로 **같은 테스트**가 "전"·"후"를 잰다.

- 전 = 작업 폴더의 `UserPreferenceSignalRepository.java`만 `git checkout origin/main --`으로 되돌린 상태(`git diff origin/main -- src/main`이 빈 것을 확인). 후 = 이 브랜치.
- 순서: **실행 1 전 → 실행 2 후 → 실행 3 후 → 실행 4 전**(ABBA). 실행마다 새 컨테이너·새 JVM이고 난수 씨앗이 같아 데이터가 같다.
- DB 안 시간: 신호 10·100·1,000(다른 사용자 신호 3,000개 섞음) × 후보 5·20, `EXPLAIN (ANALYZE, FORMAT JSON)` 예열 3회 뒤 20회 → 중앙값·p95. 장소 표 4,130행. 결과 줄 해시를 같이 남겨 전/후 값이 같은지 본다.
- API 전체: T78과 같은 조건 — pgvector 앞 toxiproxy `2.9.0`으로 DB 응답 지연 30ms, Google 근처 검색 가짜 응답 270ms 고정 지연, 사용자 신호 100개, 후보는 카탈로그·임베딩이 이미 있는 경우.
  지연 없이 시나리오마다 예열 10회 → 30ms로 바꿔 예열 3회 → 측정 20회. MockMvc(실제 필터·컨트롤러·서비스, Tomcat 제외). SQL 수는 운영 지표 `trova.db.queries.per.request`.

### DB 안 시간 (실행 시간 ms)

| 신호 | 후보 | 전 중앙값 (실행 1 / 4) | 후 중앙값 (실행 2 / 3) | 전 p95 (1 / 4) | 후 p95 (2 / 3) | 결과 줄 해시 |
|---:|---:|---:|---:|---:|---:|---|
| 10 | 5 | 7.81 / 7.88 | 1.35 / 1.28 | 8.97 / 9.24 | 1.58 / 1.44 | 4번 모두 같음 |
| 10 | 20 | 31.54 / 31.92 | 5.43 / 5.18 | 33.36 / 34.10 | 7.51 / 6.33 | 같음 |
| 100 | 5 | 70.06 / 71.95 | 5.15 / 5.21 | 79.01 / 74.76 | 6.46 / 6.46 | 같음 |
| 100 | 20 | **279.30 / 286.12** | **18.50 / 20.41** | 297.50 / 302.69 | 21.59 / 23.24 | 같음 |
| 1,000 | 5 | 674.63 / 667.13 | 20.60 / 21.26 | 713.35 / 707.12 | 23.83 / 22.45 | 같음 |
| 1,000 | 20 | **2,576.87 / 2,565.51** | **79.48 / 81.01** | 2,655.33 / 2,635.56 | 83.26 / 83.80 | 같음 |

T78의 비교용 변형 측정(22.5ms / 77.5ms)과 크기가 맞는다. 고친 뒤에도 신호 수에 따라 늘어나는 것은 안쪽에서 `places`를 후보마다 다시 훑기 때문이다(아래 "남은 것").

### API 전체 (DB 지연 30ms, n=20씩)

| 시나리오 | 전 평균 (1 / 4) | 후 평균 (2 / 3) | 전 p50 | 후 p50 | 전 p95 | 후 p95 | SQL/요청 전·후 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 빈 시간 1개 · 후보 20 | 898.8 / 901.7 | **653.5 / 654.3** | 899.5 / 902.7 | 654.1 / 654.6 | 910.1 / 909.9 | 657.7 / 660.9 | 6 · 6 |
| 빈 시간 3개 · 후보 20씩 | 2,542.3 / 2,539.8 | **1,818.5 / 1,811.4** | 2,541.9 / 2,537.8 | 1,819.5 / 1,810.2 | 2,562.3 / 2,557.9 | 1,834.9 / 1,826.1 | 16 · 16 |
| 대안 장소 API · 후보 20 | 1,036.3 / 1,018.0 | **777.6 / 778.0** | 1,036.2 / 1,017.7 | 778.3 / 777.9 | 1,048.1 / 1,028.6 | 782.1 / 781.7 | 7 · 7 |

### 기대와 비교

- T78은 빈 시간 1개 891 → **약 630ms**, 3개 2,517 → **약 1,750ms**로 추정했다. 실제는 654ms·1,815ms로 **추정보다 각각 약 25ms·65ms 덜 줄었다.**
  T78 추정은 DB 안 시간 차(279 → 22ms)를 그대로 뺀 값이었고, 이번 API 측정의 장소 표는 측정 1의 데이터까지 들어 있어(약 4,300행) 남은 `places` 재훑기 몫이 조금 더 크다고 본다(나눠 재지는 않음).
- 대안 장소 API도 같은 SQL을 쓰므로 함께 빨라졌다(T78은 따로 재지 않았던 것): −249ms.
- SQL 수·왕복 수는 바뀌지 않았다(바꾸려던 것이 아님).

### 한계

- 윈도우 도커·한 기계 측정이다. 운영(Oracle 1/8 OCPU, Supabase)과 CPU·네트워크가 다르다. 맥·운영 측정과 숫자를 직접 비교하지 않는다.
- 합성 벡터·합성 데이터다. 운영 사용자별 신호 수 분포·카탈로그 크기·운영 DB 인덱스는 모른다(운영 DB 미사용). 그래서 신호 수를 10·100·1,000으로 바꿔 쟀다.
- 외부 호출 지연은 평균값 고정이라 운영의 흔들림은 반영하지 않는다.
- 전/후 각 2회 실행이라 실행 사이 흔들림은 표의 두 값 차이(대부분 1% 안팎, 대안 API 전은 1.8%)로만 본다.

## 운영 전/후 (T81, 2026-12-10)

> **운영 서버에서 잼(사람 속도, 부하 시험 아님).** 위 윈도우 도커 숫자와 같은 조건이 아니므로 방향과 크기만 나란히 본다.

### 결론

빈 시간 추천은 평균 **681 → 457ms(−223ms, −33%)**, 대안 장소는 평균 **714 → 542ms(−172ms, −24%)**로 줄었다. p50·p95도 둘 다 줄었고 요청당 SQL 수는 그대로다(6 · 7, 바꾸려던 것이 아님). 모든 요청이 200이었다.

### 측정 방법

- 기기: 맥 iOS 시뮬레이터(Trova QA 17 Pro), 운영 API를 보는 개발 번들러. 11-19 운영 측정에 쓴 시뮬레이터 측정 계정 하나.
- 여행: 측정용으로 새로 만든 `[측정용] T81` 하나(12-14 당일, 장소 3곳, 빈 시간 1개 240분). 전·후 모두 이 여행만 썼고, 측정이 끝난 뒤 지운다(삭제 확인은 PR 본문에 적는다).
- 한 바퀴(약 47초): 목록에서 여행 열기(빈 시간 추천 `GET …/gap-recommendations` 1회) → 대안 장소 → 첫 장소(롯데마트 부평점) → 대안 찾기(`GET /api/trip-places/{id}/alternatives` 1회, 필터 없음) → 닫기 → 목록. 동시 요청 없음.
- 표본: 경로당 22바퀴. 두 경로가 같은 사용자 일일 장소 한도(하루 100회, ADR 0057)를 함께 차감해, 전·후를 같은 날 맞추려고 목표 30건에서 줄였다.
- 값: `prod/query_window.py`로 같은 길이(1,140초) 구간의 Grafana(Prometheus) `increase`를 조회했다 — 200 응답 수, 평균, p50·p95(히스토그램 버킷 `histogram_quantile`), 요청당 SQL(`trova.db.queries.per.request`). 원본: `prod/prod-before.json`, `prod/prod-after.json`.
- 건수 22.17은 Prometheus `increase`의 구간 끝 보정 때문이며 실제 조작은 22바퀴다.

### 구간과 배포

| | 시각(KST) | 운영 버전 |
|---|---|---|
| 전 | 2026-12-10 19:02:45~19:21:45 (epoch 1796896965~1796898105) | `2d34b994`(PR #635 이전, JAR 해시 `6efe765076262fc4`), 12-10 00:57 재시작 뒤 약 18시간 |
| 배포 | 20:46:37 백업 → 20:48:56 UP(재시작 후 94초), 배포 후 확인 3개 통과 | `ff9ed0b7`(#635), JAR 해시 `6d1db938d4603d3a` |
| 후 | 2026-12-10 21:23:45~21:42:45 (epoch 1796905425~1796906565) | `ff9ed0b7`, UP 뒤 약 35분 |

배포는 devflow 배포 절차로 진행했다(작업자 환경에서는 배포 스크립트가 막혀 매니저가 실행). 백업 파일은 `/opt/trova-backend/app.jar.bak-20261210-204637`.

### 전/후 표 (200만)

| 경로 | 지표 | 전 | 후 | 변화 |
|---|---|---:|---:|---:|
| 빈 시간 추천 | 건수 | 22 | 22 | |
| | 평균 ms | 680.7 | 457.2 | **−223.5 (−33%)** |
| | p50 ms | 675.8 | 454.0 | −221.8 (−33%) |
| | p95 ms | 758.3 | 572.1 | −186.2 (−25%) |
| | 요청당 SQL | 6.0 | 6.0 | 그대로 |
| 대안 장소 | 건수 | 22 | 22 | |
| | 평균 ms | 713.6 | 542.0 | **−171.6 (−24%)** |
| | p50 ms | 689.0 | 521.3 | −167.7 (−24%) |
| | p95 ms | 892.6 | 688.1 | −204.4 (−23%) |
| | 요청당 SQL | 7.0 | 7.0 | 그대로 |

응답 종류별(빈 시간 0·1·여러 개) 값: **못 잼** — 측정용 여행이 하나라 빈 시간 추천 응답은 모두 "빈 시간 1개"였다. 0개·여러 개는 재지 않았다.
최대 응답 시간(`http_server_requests_seconds_max`): **못 잼** — 조회 결과가 비어(null) 있었다.

### 윈도우 도커 결과와 비교

| 경로 | 윈도우 도커(합성 데이터, DB 지연 30ms, 신호 100·후보 20) | 운영(이번) |
|---|---|---|
| 빈 시간 1개 | 900 → 654ms, −246ms(−27%) | 681 → 457ms, −223ms(−33%) |
| 대안 장소 | 1,027 → 778ms, −249ms(−24%) | 714 → 542ms, −172ms(−24%) |
| 요청당 SQL | 6 · 7 그대로 | 6 · 7 그대로 |

- 줄어든 양이 같은 크기(약 170~250ms)이고 SQL 수가 그대로인 것까지 같다. 원인(후보 벡터 text 왕복이 신호 줄마다 돌던 것)을 없앤 효과가 운영에서도 보인다고 본다.
- 운영 절대값이 도커보다 작은 것은 조건이 달라서다(도커는 DB 왕복 30ms 고정·Google 가짜 응답 270ms 고정, 운영은 측정 계정의 실제 신호 수·후보 수·Google 실제 응답). 운영 측정 계정의 신호 수·후보 수는 재지 않았다.
- 대안 장소의 운영 감소(−172ms)가 도커(−249ms)보다 작은 이유는 나눠 재지 않아 모른다. 후보 수나 신호 수가 도커 조건보다 적으면 줄어들 몫도 작아진다.

### 한계

- 표본이 작다: 경로당 22건, 전·후 각 1회 구간. 구간 사이 흔들림은 따로 재지 않았다.
- 사람 속도 조작이고 측정 계정 하나·여행 하나다. 다른 사용자의 신호 수·카탈로그 분포는 반영하지 않는다.
- 응답 시간에 Google 근처 검색 등 외부 응답 시간이 들어 있다. 전·후 구간의 외부 응답 차이는 나눠 보지 않았다.
- 서버 상태가 다르다: 전은 재시작 약 18시간 뒤, 후는 재시작 약 35분 뒤다. 후가 JIT 예열이 덜 된 쪽이라 개선을 작게 보이게 하는 방향이다.
- 개선 전 `sql_max`가 30(빈 시간)·17(대안)으로 평균(6·7)보다 크다. 이 값은 미터의 최근 최댓값이라, 구간 직전 여행을 만들고 장소·시간을 넣던 요청(18:58~19:02)이나 다른 사용자 요청이 섞였을 수 있다. 평균·건수(22.17)는 우리 조작 수와 맞는다.
- 21:18:51~21:22:46의 개선 후 첫 시도 5바퀴는 버렸다. 다른 창이 시뮬레이터를 가려 클릭이 앱에 닿았는지 알 수 없었기 때문이다. 그 뒤 바퀴마다 시뮬레이터를 앞으로 가져와 21:23:45부터 다시 쟀다. 버린 시도는 후 구간 밖이라 표에 들어가지 않는다.
- 설정 중 요청(여행 만들기·장소 추가·시간 지정, 18:58~19:02)은 전 구간 시작(19:02:45) 전이다.

## 전체 테스트

`./gradlew test --console=plain` 결과는 PR 본문 Test Plan에 적는다(이 문서 작성 시점에 실행 중).

## 남은 것 (이번에 하지 않음)

- 안쪽 `places` 전체 재훑기(`Seq Scan on places p … loops=후보 수`): 사용자 신호의 장소 벡터를 먼저 한 번 모아 두면 없앨 수 있다(T78 후보 A의 ③). 카탈로그가 커질수록 의미가 커진다.
- text 왕복 자체를 없애기(`c.embedding` 직접 사용): 왕복이 항등임을 증명하는 테스트가 먼저 필요하다.
- ~~운영 배포 뒤 `trova.db.queries.per.request`와 응답 시간 지표로 실제 효과 확인.~~ → 위 "운영 전/후 (T81)"에서 확인(2026-12-10 배포).
- 운영에서 응답 종류별(빈 시간 0·1·여러 개) 분리 측정, 더 큰 표본.
- B(빈 시간별 Google 검색 병렬)·C(빈 시간 사이 DB 단계 묶기): 사용자 선택에 따라 하지 않았다.

## 다시 재는 법

1. Docker Desktop을 켠다.
2. 빈 파일 `build/cast-once/ENABLE`을 만든다.
3. `./gradlew test --tests com.trova.backend.recommendation.PersonalizationCastOnceMeasurementTest --rerun` (이 노트북에서 전 약 4.5분, 후 약 2.3분).
4. 전을 재려면 저장소 파일만 `git checkout origin/main -- src/main/java/com/trova/backend/repository/UserPreferenceSignalRepository.java`로 바꾸고 재고, 끝나면 `git checkout HEAD -- …`로 되돌린다.
5. 결과: `build/cast-once/<before|after>-<시각>.json`(두 테스트가 각자 쓰므로 나중 파일이 둘 다 담는다). 끝나면 `ENABLE`을 지운다.

## 파일

| 파일 | 내용 |
|---|---|
| `README.md` | 이 문서 |
| `run1-A-before.json`, `run4-A-before.json` | 전(`origin/main` SQL) 실행 1·4 — DB 안 시간·API 전체 |
| `run2-B-after.json`, `run3-B-after.json` | 후(이 브랜치) 실행 2·3 |
| `failing-before-fix.xml` | 고치기 전 `PersonalizationCastOnceTest` 실행 기록(JUnit XML, 실패 메시지와 실행 계획 원문) |
| `passing-after-fix.xml` | 고친 뒤 같은 테스트 실행 기록 |
| `prod/query_window.py` | 운영 측정 구간의 경로별 지표를 Grafana(Prometheus) API로 조회(인증은 레포 밖 파일, 결과에 주소·계정 없음) |
| `prod/prod-before.json`, `prod/prod-after.json` | 운영 전/후 구간 조회 결과(질의식과 값) |
