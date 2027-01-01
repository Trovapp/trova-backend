# 결과 요약(analyze_cpu.py report가 만듦)

뺀 회차·구간: 없음. 모은 켬 회차의 JFR 간격: 20 ms

## 회차

| 회차 | 도구 | JFR 간격 | 옵션 확인 | 긁기 | 바깥 호출 |
|---|---|---|---|---|---|
| 01-m-on | on | 20 ms | True | 15s | 0 |
| 02-m-off | off | - | True | 15s | 0 |
| 03-m-on | on | 20 ms | True | 15s | 0 |
| 04-m-off | off | - | True | 15s | 0 |
| 05-m-on | on | 20 ms | True | 15s | 0 |
| 06-solo-off | off | - | True | 15s | 0 |
| 07-m-off | off | - | True | 15s | 0 |
| 08-m-on | on | 20 ms | True | 15s | 0 |
| 09-m-on50 | on | 50 ms | True | 15s | 0 |
| 10-m-on50 | on | 50 ms | True | 15s | 0 |

## M1 앱 CPU 나눔(구간 CPU 초에 대한 %)

### 50명

| 묶음 | 01-m-on | 03-m-on | 05-m-on | 08-m-on | 중앙값 |
|---|---|---|---|---|---|
| 요청 스레드 | 44.9 | 43.1 | 42.2 | 43.8 | 43.5 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 19.0 | 16.4 | 17.4 | 18.6 | 18.0 |
| GC(SerialGC, gc,cpu 기록) | 6.9 | 16.1 | 12.2 | 8.4 | 10.3 |
| 컴파일러 | 6.9 | 7.9 | 5.7 | 6.2 | 6.5 |
| Kafka 리스너(spring-kafka) | 5.0 | 3.2 | 5.3 | 5.5 | 5.2 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 4.3 | 2.4 | 3.9 | 4.2 | 4.1 |
| 빈 시간 추천 검색 실행기 | 3.4 | 1.7 | 3.1 | 3.3 | 3.2 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 2.7 | 2.5 | 3.6 | 3.2 | 3.0 |
| Kafka 프로듀서·지표 내보내기 | 1.6 | 1.0 | 1.4 | 1.5 | 1.5 |
| 측정 도구(JFR 스레드) | 1.2 | 0.8 | 1.2 | 1.2 | 1.2 |
| Tomcat 연결(Poller·Acceptor·유틸) | 1.1 | 0.7 | 0.9 | 1.1 | 1.0 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.9 | 1.1 | 0.8 | 0.8 | 0.9 |
| JVM 관리 | 0.8 | 1.6 | 0.9 | 0.8 | 0.8 |
| 스케줄 작업(scheduling) | 0.6 | 0.6 | 0.6 | 0.6 | 0.6 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.4 | 0.7 | 0.5 | 0.6 | 0.5 |
| 그 밖 VM 일(VM Thread - GC) | 0.1 | 0.1 | 0.0 | 0.2 | 0.1 |
| 연결 풀(Hikari)·JDBC 관리 | 0.1 | 0.2 | 0.1 | 0.1 | 0.1 |
| **이름 있는 묶음으로 설명한 몫** | 97.3 | 97.5 | 96.4 | 96.8 | 97.05 |

### 100명

| 묶음 | 01-m-on | 03-m-on | 05-m-on | 08-m-on | 중앙값 |
|---|---|---|---|---|---|
| 요청 스레드 | 46.4 | 44.3 | 46.1 | 46.3 | 46.2 |
| GC(SerialGC, gc,cpu 기록) | 23.7 | 25.1 | 24.1 | 24.1 | 24.1 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 14.0 | 12.9 | 14.1 | 14.2 | 14.0 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 3.0 | 3.2 | 3.1 | 3.0 | 3.1 |
| Kafka 리스너(spring-kafka) | 2.9 | 3.6 | 3.0 | 2.8 | 2.9 |
| 빈 시간 추천 검색 실행기 | 2.5 | 2.5 | 2.4 | 2.4 | 2.4 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 1.1 | 1.4 | 1.2 | 1.1 | 1.2 |
| Kafka 프로듀서·지표 내보내기 | 1.1 | 1.1 | 1.0 | 1.0 | 1.0 |
| Tomcat 연결(Poller·Acceptor·유틸) | 0.9 | 0.8 | 0.9 | 0.9 | 0.9 |
| 컴파일러 | 0.9 | 1.3 | 0.6 | 0.7 | 0.8 |
| JVM 관리 | 0.7 | 0.9 | 0.7 | 0.8 | 0.8 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.8 | 0.7 | 0.7 | 0.7 | 0.7 |
| 측정 도구(JFR 스레드) | 0.7 | 0.8 | 0.7 | 0.7 | 0.7 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.5 | 0.4 | 0.5 | 0.4 | 0.5 |
| 스케줄 작업(scheduling) | 0.4 | 0.4 | 0.5 | 0.4 | 0.4 |
| 연결 풀(Hikari)·JDBC 관리 | 0.4 | 0.3 | 0.4 | 0.4 | 0.4 |
| 그 밖 VM 일(VM Thread - GC) | 0.0 | 0.2 | 0.0 | 0.0 | 0.0 |
| **이름 있는 묶음으로 설명한 몫** | 98.9 | 98.6 | 98.8 | 98.9 | 98.85 |

### 150명

| 묶음 | 01-m-on | 03-m-on | 05-m-on | 08-m-on | 중앙값 |
|---|---|---|---|---|---|
| 요청 스레드 | 44.1 | 43.3 | 44.4 | 44.6 | 44.3 |
| GC(SerialGC, gc,cpu 기록) | 30.9 | 32.4 | 31.4 | 31.0 | 31.2 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 13.0 | 12.8 | 12.7 | 12.9 | 12.9 |
| Kafka 리스너(spring-kafka) | 2.7 | 2.8 | 2.6 | 2.6 | 2.6 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 1.6 | 1.6 | 1.6 | 1.5 | 1.6 |
| Tomcat 연결(Poller·Acceptor·유틸) | 1.0 | 1.0 | 1.0 | 1.0 | 1.0 |
| Kafka 프로듀서·지표 내보내기 | 0.9 | 0.9 | 0.9 | 0.9 | 0.9 |
| 빈 시간 추천 검색 실행기 | 0.9 | 0.9 | 0.9 | 0.9 | 0.9 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.9 | 0.9 | 0.8 | 0.7 | 0.9 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 1.1 | 0.5 | 0.7 | 1.0 | 0.9 |
| JVM 관리 | 0.7 | 0.6 | 0.6 | 0.6 | 0.6 |
| 측정 도구(JFR 스레드) | 0.6 | 0.6 | 0.6 | 0.6 | 0.6 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.5 | 0.5 | 0.5 | 0.5 | 0.5 |
| 스케줄 작업(scheduling) | 0.5 | 0.5 | 0.5 | 0.5 | 0.5 |
| 연결 풀(Hikari)·JDBC 관리 | 0.4 | 0.4 | 0.4 | 0.4 | 0.4 |
| 컴파일러 | 0.4 | 0.4 | 0.3 | 0.3 | 0.3 |
| **이름 있는 묶음으로 설명한 몫** | 98.9 | 99.5 | 99.3 | 99.0 | 99.15 |

### 두 번째 150명

| 묶음 | 01-m-on | 03-m-on | 05-m-on | 08-m-on | 중앙값 |
|---|---|---|---|---|---|
| 요청 스레드 | 44.6 | 43.8 | 43.8 | 44.3 | 44.1 |
| GC(SerialGC, gc,cpu 기록) | 30.9 | 31.0 | 30.7 | 30.2 | 30.8 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 12.5 | 12.5 | 12.5 | 12.7 | 12.5 |
| Kafka 리스너(spring-kafka) | 2.6 | 2.6 | 2.6 | 2.6 | 2.6 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 1.5 | 2.1 | 2.1 | 2.0 | 2.0 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 1.6 | 1.4 | 1.5 | 1.4 | 1.5 |
| Tomcat 연결(Poller·Acceptor·유틸) | 0.9 | 1.0 | 1.0 | 1.0 | 1.0 |
| Kafka 프로듀서·지표 내보내기 | 0.9 | 0.9 | 0.9 | 0.9 | 0.9 |
| 빈 시간 추천 검색 실행기 | 0.9 | 0.8 | 0.9 | 0.8 | 0.8 |
| 컴파일러 | 0.3 | 0.7 | 0.9 | 0.9 | 0.8 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.7 | 0.7 | 0.8 | 0.7 | 0.7 |
| 측정 도구(JFR 스레드) | 0.6 | 0.6 | 0.6 | 0.6 | 0.6 |
| JVM 관리 | 0.6 | 0.6 | 0.6 | 0.6 | 0.6 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.5 | 0.4 | 0.5 | 0.5 | 0.5 |
| 스케줄 작업(scheduling) | 0.5 | 0.5 | 0.5 | 0.4 | 0.5 |
| 연결 풀(Hikari)·JDBC 관리 | 0.3 | 0.3 | 0.3 | 0.3 | 0.3 |
| 그 밖 VM 일(VM Thread - GC) | 0.1 | 0.0 | 0.0 | 0.0 | 0.0 |
| **이름 있는 묶음으로 설명한 몫** | 98.5 | 97.9 | 97.9 | 98.0 | 97.95 |

### 요청당 CPU(ms, 503 아닌 시도 하나에, 도구 켠 회차 중앙값과 폭)

| 구간 | 503 아닌 시도/초 | 앱 전체 | 요청 스레드 | GC | 측정 도구(컨테이너 안 + JFR) | 그 밖 JVM |
|---|---|---|---|---|---|---|
| 50명 | 20.13 (8.52~20.18) | 11.55 (10.33~41.08) | 4.97 (4.64~17.72) | 1.2 (0.71~6.63) | 2.22 (2.10~7.03) | 3.17 (2.89~9.69) |
| 100명 | 34.28 (33.64~36.73) | 9.7 (8.87~9.94) | 4.39 (4.11~4.59) | 2.34 (2.10~2.49) | 1.39 (1.30~1.47) | 1.44 (1.35~1.67) |
| 150명 | 32.89 (31.65~35.31) | 10.56 (9.81~10.96) | 4.68 (4.32~4.79) | 3.29 (3.03~3.55) | 1.42 (1.33~1.48) | 1.15 (1.13~1.20) |
| 두 번째 150명 | 33.1 (32.16~37.01) | 10.49 (9.29~10.80) | 4.62 (4.14~4.73) | 3.21 (2.87~3.32) | 1.39 (1.21~1.42) | 1.27 (1.06~1.33) |

### CPU 빠르기 점검: Full GC 한 번의 CPU ms(중앙값)와 Full GC 뒤 힙 MiB

| 회차 | 50명 | 100명 | 150명 | 두 번째 150명 |
|---|---|---|---|---|
| 01-m-on | 170 / 93.5 | 180 / 101.0 | 190 / 111.0 | 190 / 111.0 |
| 02-m-off | 425 / 94.0 | 470 / 102.0 | 480 / 108 | 470 / 108 |
| 03-m-on | 440 / 97.0 | 200 / 104 | 200 / 112.5 | 200 / 112.0 |
| 04-m-off | 190 / 94 | 200 / 102 | 200 / 110 | 200 / 111 |
| 05-m-on | 190 / 93.0 | 200 / 102.0 | 210 / 111 | 210 / 111 |
| 07-m-off | 180 / 95.0 | 190 / 101 | 190 / 111 | 190 / 111 |
| 08-m-on | 185 / 96.0 | 190 / 102.0 | 200 / 111 | 200 / 111.0 |
| 09-m-on50 | 170 / 95.0 | 170 / 101 | 180 / 112.0 | 180 / 112 |
| 10-m-on50 | 175 / 94.5 | 180 / 101.0 | 190 / 111 | 190 / 112.0 |

### 회차마다 순위(큰 것부터 위 4개)

- 50명 01-m-on: 요청 스레드 > 측정 도구(컨테이너 안 docker exec·jcmd) > 컴파일러 > GC(SerialGC, gc,cpu 기록)
- 50명 03-m-on: 요청 스레드 > 측정 도구(컨테이너 안 docker exec·jcmd) > GC(SerialGC, gc,cpu 기록) > 컴파일러
- 50명 05-m-on: 요청 스레드 > 측정 도구(컨테이너 안 docker exec·jcmd) > GC(SerialGC, gc,cpu 기록) > 컴파일러
- 50명 08-m-on: 요청 스레드 > 측정 도구(컨테이너 안 docker exec·jcmd) > GC(SerialGC, gc,cpu 기록) > 컴파일러
- 100명 01-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > 바깥 HTTP 클라이언트(가짜 외부 API)
- 100명 03-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 100명 05-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > 바깥 HTTP 클라이언트(가짜 외부 API)
- 100명 08-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > 바깥 HTTP 클라이언트(가짜 외부 API)
- 150명 01-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 150명 03-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 150명 05-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 150명 08-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 두 번째 150명 01-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 두 번째 150명 03-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 두 번째 150명 05-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 두 번째 150명 08-m-on: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)

## M2 요청 스레드 표본(JFR)

### 50명: 요청 스레드 표본 796개(회차 01-m-on 126/171, 03-m-on 323/377, 05-m-on 174/263, 08-m-on 173/254)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.5%**, 잘린 스택 204개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 28.9 |
| JDBC 드라이버(Postgres) | 12.4 |
| Tomcat | 10.4 |
| Spring MVC | 6.9 |
| 지표(Micrometer) | 5.5 |
| 지표 긁기(/actuator/prometheus) | 5.5 |
| Spring 그 밖 | 5.4 |
| Spring 데이터·트랜잭션 | 4.8 |
| JSON(Jackson) | 4.5 |
| 보안 필터(Spring Security) | 3.1 |
| 로그 | 2.3 |
| Hibernate HQL 해석(ANTLR) | 1.5 |
| JWT 검증 | 1.1 |
| Spring AOP·빈 | 0.9 |
| 연결 풀(Hikari) | 0.9 |
| 우리 코드: PlacePhotoService | 0.6 |
| 우리 코드: TripController | 0.4 |
| 그 밖 라이브러리: org.apache | 0.4 |
| 우리 코드: DailyQuotaService | 0.4 |
| 캐시(Caffeine) | 0.4 |
| 입장 필터 | 0.4 |
| SSE | 0.4 |
| 우리 코드: FunnelDashboardService | 0.4 |
| 우리 코드: UserListReads | 0.3 |
| 우리 코드: CandidateFactsJdbcRepository | 0.3 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 33.9 |
| GET /api/trips | 11.7 |
| GET /api/trip-places/{id}/details | 7.3 |
| GET /api/trip-places/{id}/photos | 6.3 |
| 지표 긁기(/actuator/prometheus) | 5.5 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 4.5 |
| GET /api/bookmarks/folders | 2.5 |
| GET /api/bookmarks | 2.5 |
| GET /api/admin/dashboard/funnel | 2.5 |
| PATCH /api/trip-places/{id}/details | 2.1 |
| GET /api/trips/{id}/share-link | 2.1 |
| GET /api/places/pending | 2.0 |
| GET /api/trip-drafts/auto | 1.9 |
| GET /api/places | 1.5 |
| GET /api/trip-places/{id}/alternatives | 1.3 |
| GET /api/trips/{id} | 1.1 |
| GET /api/me/analytics-consent | 1.0 |
| GET /api/notifications | 0.9 |
| POST /api/trips/{id}/events/ticket | 0.9 |
| GET /api/admin/dashboard/pipeline | 0.5 |

### 100명: 요청 스레드 표본 1148개(회차 01-m-on 268/344, 03-m-on 290/368, 05-m-on 327/404, 08-m-on 263/346)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.9%**, 잘린 스택 285개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 24.3 |
| JDBC 드라이버(Postgres) | 14.6 |
| Tomcat | 12.3 |
| 지표(Micrometer) | 9.1 |
| Spring 그 밖 | 6.1 |
| 지표 긁기(/actuator/prometheus) | 5.3 |
| Spring MVC | 5.1 |
| JSON(Jackson) | 4.8 |
| Spring 데이터·트랜잭션 | 4.4 |
| JWT 검증 | 2.6 |
| 보안 필터(Spring Security) | 2.4 |
| 로그 | 1.9 |
| Spring AOP·빈 | 1.1 |
| 연결 풀(Hikari) | 0.9 |
| 입장 필터 | 0.4 |
| 우리 코드: CandidateFactsJdbcRepository | 0.3 |
| 우리 코드: FunnelDashboardService | 0.3 |
| 우리 코드: TripController | 0.3 |
| 우리 코드: RequestDbQueryMetrics | 0.3 |
| 우리 코드: TripStreams | 0.3 |
| SSE | 0.2 |
| 우리 코드: AiTextSanitizer | 0.2 |
| 캐시(Caffeine) | 0.2 |
| 우리 코드: TripMembershipService | 0.2 |
| 우리 코드: DailyQuotaService | 0.2 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 38.1 |
| GET /api/trips | 11.6 |
| GET /api/trip-places/{id}/photos | 8.4 |
| GET /api/trip-places/{id}/details | 7.5 |
| 지표 긁기(/actuator/prometheus) | 5.3 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 5.1 |
| GET /api/bookmarks | 1.7 |
| GET /api/places/pending | 1.5 |
| GET /api/notifications | 1.5 |
| GET /api/bookmarks/folders | 1.3 |
| GET /api/trips/{id}/share-link | 1.2 |
| PATCH /api/trip-places/{id}/details | 1.2 |
| GET /api/places | 1.1 |
| GET /api/trips/{id} | 1.0 |
| GET /api/me/analytics-consent | 1.0 |
| GET /api/auth/me | 0.8 |
| POST /api/conversations/{sessionId}/messages | 0.8 |
| GET /api/trip-drafts/auto | 0.7 |
| GET /api/trip-places/{id}/alternatives | 0.7 |
| PATCH /api/trip-places/{id}/order | 0.7 |

### 150명: 요청 스레드 표본 1265개(회차 01-m-on 320/391, 03-m-on 310/378, 05-m-on 315/363, 08-m-on 320/384)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.8%**, 잘린 스택 363개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 24.9 |
| JDBC 드라이버(Postgres) | 13.0 |
| Tomcat | 11.8 |
| 지표(Micrometer) | 9.7 |
| Spring MVC | 6.2 |
| Spring 그 밖 | 6.0 |
| 지표 긁기(/actuator/prometheus) | 5.0 |
| Spring 데이터·트랜잭션 | 4.8 |
| JSON(Jackson) | 4.5 |
| 보안 필터(Spring Security) | 3.7 |
| 로그 | 2.7 |
| JWT 검증 | 2.3 |
| 연결 풀(Hikari) | 1.3 |
| Spring AOP·빈 | 1.2 |
| 우리 코드: DailyQuotaService | 0.3 |
| 입장 필터 | 0.2 |
| 우리 코드: TripStreams | 0.2 |
| 캐시(Caffeine) | 0.2 |
| 우리 코드: CandidateFactsJdbcRepository | 0.2 |
| 우리 코드: RequestDbQueryMetrics | 0.2 |
| 그 밖 라이브러리: org.apache | 0.2 |
| SSE | 0.2 |
| 우리 코드: PlacePhotoService | 0.2 |
| 우리 코드: PlacesController | 0.1 |
| 우리 코드: AlternativeFinderService | 0.1 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 39.9 |
| GET /api/trips | 12.3 |
| GET /api/trip-places/{id}/details | 10.1 |
| GET /api/trip-places/{id}/photos | 8.5 |
| 지표 긁기(/actuator/prometheus) | 5.0 |
| GET /api/bookmarks | 2.2 |
| PATCH /api/trip-places/{id}/details | 1.7 |
| GET /api/trips/{id}/share-link | 1.7 |
| GET /api/places | 1.5 |
| GET /api/notifications | 1.4 |
| GET /api/bookmarks/folders | 1.3 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 1.3 |
| GET /api/trip-drafts/auto | 1.0 |
| PATCH /api/trip-places/{id}/order | 0.9 |
| GET /api/trips/{id} | 0.9 |
| POST /api/conversations/{sessionId}/messages | 0.9 |
| GET /api/trips/{id}/events | 0.9 |
| GET /api/places/pending | 0.9 |
| GET /api/me/analytics-consent | 0.9 |
| GET /api/admin/dashboard/funnel | 0.6 |

### 두 번째 150명: 요청 스레드 표본 1311개(회차 01-m-on 286/342, 03-m-on 340/397, 05-m-on 337/387, 08-m-on 348/406)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.8%**, 잘린 스택 368개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 27.2 |
| JDBC 드라이버(Postgres) | 15.7 |
| Tomcat | 12.4 |
| 지표(Micrometer) | 9.5 |
| Spring 그 밖 | 4.8 |
| 지표 긁기(/actuator/prometheus) | 4.5 |
| Spring MVC | 4.3 |
| Spring 데이터·트랜잭션 | 3.8 |
| 보안 필터(Spring Security) | 3.7 |
| JSON(Jackson) | 3.2 |
| 로그 | 2.7 |
| JWT 검증 | 2.1 |
| 연결 풀(Hikari) | 1.1 |
| 입장 필터 | 0.6 |
| Spring AOP·빈 | 0.6 |
| 우리 코드: DailyQuotaService | 0.5 |
| 우리 코드: TripStreams | 0.2 |
| 그 밖 라이브러리: org.apache | 0.2 |
| 우리 코드: PlacePhotoService | 0.2 |
| 우리 코드: TripService | 0.2 |
| 우리 코드: BookmarkService | 0.2 |
| SSE | 0.2 |
| 우리 코드: AiTextSanitizer | 0.2 |
| 우리 코드: GapRecommendationService | 0.2 |
| 우리 코드: PipelineDashboardService | 0.1 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 37.2 |
| GET /api/trips | 13.2 |
| GET /api/trip-places/{id}/photos | 8.5 |
| GET /api/trip-places/{id}/details | 7.8 |
| 지표 긁기(/actuator/prometheus) | 4.5 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 2.4 |
| GET /api/notifications | 2.1 |
| GET /api/bookmarks/folders | 2.1 |
| GET /api/trips/{id}/share-link | 2.0 |
| PATCH /api/trip-places/{id}/details | 1.9 |
| GET /api/bookmarks | 1.8 |
| GET /api/trip-drafts/auto | 1.3 |
| GET /api/places/pending | 1.1 |
| GET /api/trips/{id} | 1.0 |
| POST /api/shares | 0.9 |
| GET /api/auth/me | 0.9 |
| GET /api/places | 0.9 |
| DELETE /api/trips/{id} | 0.8 |
| GET /api/trips/{id}/events | 0.8 |
| GET /api/me/analytics-consent | 0.8 |

## API별 요청당 CPU(섞은 흐름, 도구 켠 회차 중앙값)

API 몫 = 요청 스레드 CPU × 그 API 표본 몫 ÷ 그 API의 503 아닌 시도. 공통 = (요청 스레드 CPU 가운데 API를 모르는 표본 몫 + 요청 스레드 밖 JVM 전체) ÷ 모든 503 아닌 시도.

| 구간 | API | 503 아닌 시도 | API 몫 ms | 공통 ms | 합 ms |
|---|---|---|---|---|---|
| 50명 | GET /api/bookmarks | 493.5 | 1.26 | 6.51 | 7.78 |
| 50명 | GET /api/trip-places/{id}/details | 415.5 | 4.5 | 6.51 | 10.71 |
| 50명 | GET /api/trip-places/{id}/photos | 415.5 | 4.5 | 6.51 | 11.01 |
| 50명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 253.5 | 6.27 | 6.51 | 12.48 |
| 50명 | GET /api/places/pending | 308.5 | 2.0 | 6.51 | 8.5 |
| 100명 | GET /api/bookmarks | 845.0 | 0.73 | 5.83 | 6.58 |
| 100명 | GET /api/trip-places/{id}/details | 723.0 | 3.83 | 5.83 | 9.66 |
| 100명 | GET /api/trip-places/{id}/photos | 723.0 | 4.26 | 5.83 | 10.1 |
| 100명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 405.5 | 4.17 | 5.83 | 10.01 |
| 100명 | GET /api/places/pending | 535.0 | 0.99 | 5.83 | 6.67 |
| 150명 | GET /api/bookmarks | 807.0 | 0.93 | 6.69 | 7.51 |
| 150명 | GET /api/trip-places/{id}/details | 715.0 | 4.85 | 6.69 | 11.59 |
| 150명 | GET /api/trip-places/{id}/photos | 715.0 | 4.46 | 6.69 | 11.18 |
| 150명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 149.5 | 2.94 | 6.69 | 9.3 |
| 150명 | GET /api/places/pending | 483.0 | 0.67 | 6.69 | 7.29 |
| 두 번째 150명 | GET /api/bookmarks | 837.0 | 0.79 | 6.48 | 7.37 |
| 두 번째 150명 | GET /api/trip-places/{id}/details | 736.0 | 3.68 | 6.48 | 10.38 |
| 두 번째 150명 | GET /api/trip-places/{id}/photos | 735.5 | 4.44 | 6.48 | 10.91 |
| 두 번째 150명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 159.0 | 5.08 | 6.48 | 11.55 |
| 두 번째 150명 | GET /api/places/pending | 491.0 | 0.78 | 6.48 | 7.15 |

## S2 도구 켬·끔

| 구간 | 값 | 켬 중앙값(폭) | 끔 중앙값(폭) |
|---|---|---|---|
| 50명 | 요청당 CPU ms(첫 시도) | 11.55 (10.39~33.69) | 10.95 (10.91~31.18) |
| 50명 | 첫 시도 요청 수 | 4763.0 (2478.00~4803.00) | 4806 (2599.00~4807.00) |
| 50명 | 첫 시도 p95 ms | 1223.4 (1092.70~11793.60) | 1541.3 (1298.20~11331.90) |
| 50명 | Full GC | 26.0 (18.00~34.00) | 30 (23.00~34.00) |
| 100명 | 요청당 CPU ms(첫 시도) | 9.59 (8.74~9.84) | 9.34 (8.83~19.54) |
| 100명 | 첫 시도 요청 수 | 8263.0 (8028.00~8846.00) | 8463 (4242.00~8592.00) |
| 100명 | 첫 시도 p95 ms | 2269.65 (1942.40~2447.40) | 1908.8 (1697.60~11869.60) |
| 100명 | Full GC | 99.0 (96.00~103.00) | 97 (42.00~97.00) |
| 150명 | 요청당 CPU ms(첫 시도) | 9.68 (9.29~9.93) | 9.51 (8.99~12.57) |
| 150명 | 첫 시도 요청 수 | 8495.5 (8271.00~8930.00) | 8656 (6460.00~9082.00) |
| 150명 | 첫 시도 p95 ms | 5150.95 (4828.30~5396.80) | 5040.6 (4532.20~12906.00) |
| 150명 | Full GC | 128.5 (125.00~134.00) | 125 (49.00~131.00) |
| 두 번째 150명 | 요청당 CPU ms(첫 시도) | 9.84 (9.05~10.05) | 9.45 (9.10~11.93) |
| 두 번째 150명 | 첫 시도 요청 수 | 8386.0 (8274.00~9008.00) | 8721 (6985.00~8929.00) |
| 두 번째 150명 | 첫 시도 p95 ms | 5290.3 (4509.90~5541.90) | 4779.7 (4538.50~12267.10) |
| 두 번째 150명 | Full GC | 126.0 (123.00~134.00) | 127 (53.00~131.00) |

## S1 API 따로

| API | 건수 | 성공 % | p95 ms | 앱 코어 | 요청당 CPU ms(쉼 뺌) |
|---|---|---|---|---|---|
| (쉼) | | | | 0.0407 | |
| bookmarks | 1594 | 100.0 | 70.3 | 0.091 | 5.03 |
| trip_place_details | 1585 | 100.0 | 235.3 | 0.118 | 7.74 |
| trip_place_photos | 1587 | 100.0 | 298.5 | 0.115 | 7.5 |
| gap | 320 | 100.0 | 1003.6 | 0.102 | 30.39 |
| pending | 1594 | 100.0 | 68.6 | 0.077 | 3.59 |
