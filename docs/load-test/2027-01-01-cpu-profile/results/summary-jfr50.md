# 결과 요약(analyze_cpu.py report가 만듦)

뺀 회차·구간: 02-m-off:*, 03-m-on:load1-50. 모은 켬 회차의 JFR 간격: 50 ms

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

| 묶음 | 09-m-on50 | 10-m-on50 | 중앙값 |
|---|---|---|---|
| 요청 스레드 | 43.7 | 43.0 | 43.3 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 19.4 | 19.3 | 19.4 |
| GC(SerialGC, gc,cpu 기록) | 7.6 | 8.3 | 8.0 |
| 컴파일러 | 7.0 | 6.2 | 6.6 |
| Kafka 리스너(spring-kafka) | 5.6 | 6.2 | 5.9 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 4.3 | 4.4 | 4.3 |
| 빈 시간 추천 검색 실행기 | 3.2 | 3.2 | 3.2 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 3.2 | 3.2 | 3.2 |
| Kafka 프로듀서·지표 내보내기 | 1.5 | 1.7 | 1.6 |
| Tomcat 연결(Poller·Acceptor·유틸) | 1.0 | 1.0 | 1.0 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.9 | 0.8 | 0.8 |
| JVM 관리 | 0.8 | 0.8 | 0.8 |
| 측정 도구(JFR 스레드) | 0.6 | 0.6 | 0.6 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.6 | 0.5 | 0.6 |
| 스케줄 작업(scheduling) | 0.5 | 0.6 | 0.5 |
| 그 밖 VM 일(VM Thread - GC) | 0.0 | 0.1 | 0.1 |
| **이름 있는 묶음으로 설명한 몫** | 96.8 | 96.8 | 96.8 |

### 100명

| 묶음 | 09-m-on50 | 10-m-on50 | 중앙값 |
|---|---|---|---|
| 요청 스레드 | 46.5 | 46.9 | 46.7 |
| GC(SerialGC, gc,cpu 기록) | 23.5 | 24.0 | 23.8 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 14.8 | 14.0 | 14.4 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 3.1 | 3.2 | 3.2 |
| Kafka 리스너(spring-kafka) | 2.8 | 2.8 | 2.8 |
| 빈 시간 추천 검색 실행기 | 2.6 | 2.6 | 2.6 |
| Kafka 프로듀서·지표 내보내기 | 1.0 | 1.0 | 1.0 |
| Tomcat 연결(Poller·Acceptor·유틸) | 1.0 | 0.9 | 1.0 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 0.7 | 1.0 | 0.9 |
| 컴파일러 | 0.8 | 0.6 | 0.7 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.8 | 0.6 | 0.7 |
| JVM 관리 | 0.6 | 0.7 | 0.6 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.6 | 0.5 | 0.5 |
| 스케줄 작업(scheduling) | 0.4 | 0.4 | 0.4 |
| 측정 도구(JFR 스레드) | 0.4 | 0.4 | 0.4 |
| 연결 풀(Hikari)·JDBC 관리 | 0.3 | 0.4 | 0.3 |
| 그 밖 VM 일(VM Thread - GC) | 0.1 | 0.0 | 0.1 |
| **이름 있는 묶음으로 설명한 몫** | 99.3 | 99.0 | 99.15 |

### 150명

| 묶음 | 09-m-on50 | 10-m-on50 | 중앙값 |
|---|---|---|---|
| 요청 스레드 | 44.1 | 45.1 | 44.6 |
| GC(SerialGC, gc,cpu 기록) | 32.0 | 31.1 | 31.6 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 12.7 | 12.6 | 12.7 |
| Kafka 리스너(spring-kafka) | 2.6 | 2.7 | 2.7 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 1.7 | 1.6 | 1.6 |
| Tomcat 연결(Poller·Acceptor·유틸) | 1.0 | 1.0 | 1.0 |
| 빈 시간 추천 검색 실행기 | 0.9 | 0.9 | 0.9 |
| Kafka 프로듀서·지표 내보내기 | 0.9 | 0.9 | 0.9 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 0.8 | 0.8 | 0.8 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.8 | 0.8 | 0.8 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.6 | 0.5 | 0.5 |
| JVM 관리 | 0.5 | 0.5 | 0.5 |
| 스케줄 작업(scheduling) | 0.4 | 0.4 | 0.4 |
| 연결 풀(Hikari)·JDBC 관리 | 0.4 | 0.4 | 0.4 |
| 측정 도구(JFR 스레드) | 0.3 | 0.3 | 0.3 |
| 컴파일러 | 0.3 | 0.3 | 0.3 |
| **이름 있는 묶음으로 설명한 몫** | 99.2 | 99.2 | 99.2 |

### 두 번째 150명

| 묶음 | 09-m-on50 | 10-m-on50 | 중앙값 |
|---|---|---|---|
| 요청 스레드 | 44.2 | 45.1 | 44.6 |
| GC(SerialGC, gc,cpu 기록) | 31.7 | 31.6 | 31.7 |
| 측정 도구(컨테이너 안 docker exec·jcmd) | 12.6 | 11.8 | 12.2 |
| Kafka 리스너(spring-kafka) | 2.5 | 2.4 | 2.5 |
| 바깥 HTTP 클라이언트(가짜 외부 API) | 1.7 | 1.6 | 1.6 |
| 이름 없음(끝난 스레드의 마지막 몫, 반올림) | 1.4 | 1.6 | 1.5 |
| 빈 시간 추천 검색 실행기 | 1.0 | 1.1 | 1.1 |
| Tomcat 연결(Poller·Acceptor·유틸) | 0.9 | 0.9 | 0.9 |
| Kafka 프로듀서·지표 내보내기 | 0.8 | 0.8 | 0.8 |
| 비동기 실행기(ForkJoin·CompletableFuture·가상 스레드·SimpleAsyncTask) | 0.8 | 0.8 | 0.8 |
| JVM 관리 | 0.5 | 0.6 | 0.6 |
| 앱 작업 실행기(trip-event·trip-push·trip-kafka·pipeline·geocoding·SSE 등) | 0.5 | 0.4 | 0.4 |
| 스케줄 작업(scheduling) | 0.4 | 0.4 | 0.4 |
| 측정 도구(JFR 스레드) | 0.3 | 0.4 | 0.3 |
| 연결 풀(Hikari)·JDBC 관리 | 0.3 | 0.3 | 0.3 |
| 컴파일러 | 0.2 | 0.2 | 0.2 |
| **이름 있는 묶음으로 설명한 몫** | 98.6 | 98.4 | 98.5 |

### 요청당 CPU(ms, 503 아닌 시도 하나에, 도구 켠 회차 중앙값과 폭)

| 구간 | 503 아닌 시도/초 | 앱 전체 | 요청 스레드 | GC | 측정 도구(컨테이너 안 + JFR) | 그 밖 JVM |
|---|---|---|---|---|---|---|
| 50명 | 20.0 (19.94~20.05) | 10.41 (9.92~10.90) | 4.51 (4.33~4.69) | 0.83 (0.76~0.91) | 2.08 (1.98~2.17) | 2.99 (2.85~3.13) |
| 100명 | 36.19 (36.10~36.27) | 8.81 (8.61~9.00) | 4.11 (4.01~4.22) | 2.09 (2.02~2.16) | 1.3 (1.29~1.30) | 1.3 (1.28~1.33) |
| 150명 | 36.35 (35.83~36.87) | 9.47 (9.33~9.62) | 4.23 (4.12~4.34) | 2.99 (2.99~2.99) | 1.23 (1.22~1.24) | 1.03 (1.01~1.04) |
| 두 번째 150명 | 37.25 (37.24~37.27) | 9.19 (9.17~9.21) | 4.1 (4.06~4.15) | 2.91 (2.91~2.91) | 1.15 (1.12~1.19) | 1.03 (1.02~1.03) |

### CPU 빠르기 점검: Full GC 한 번의 CPU ms(중앙값)와 Full GC 뒤 힙 MiB

| 회차 | 50명 | 100명 | 150명 | 두 번째 150명 |
|---|---|---|---|---|
| 01-m-on | 170 / 93.5 | 180 / 101.0 | 190 / 111.0 | 190 / 111.0 |
| 02-m-off | 425 / 94.0 (뺌) | 470 / 102.0 (뺌) | 480 / 108 (뺌) | 470 / 108 (뺌) |
| 03-m-on | 440 / 97.0 (뺌) | 200 / 104 | 200 / 112.5 | 200 / 112.0 |
| 04-m-off | 190 / 94 | 200 / 102 | 200 / 110 | 200 / 111 |
| 05-m-on | 190 / 93.0 | 200 / 102.0 | 210 / 111 | 210 / 111 |
| 07-m-off | 180 / 95.0 | 190 / 101 | 190 / 111 | 190 / 111 |
| 08-m-on | 185 / 96.0 | 190 / 102.0 | 200 / 111 | 200 / 111.0 |
| 09-m-on50 | 170 / 95.0 | 170 / 101 | 180 / 112.0 | 180 / 112 |
| 10-m-on50 | 175 / 94.5 | 180 / 101.0 | 190 / 111 | 190 / 112.0 |

### 회차마다 순위(큰 것부터 위 4개)

- 50명 09-m-on50: 요청 스레드 > 측정 도구(컨테이너 안 docker exec·jcmd) > GC(SerialGC, gc,cpu 기록) > 컴파일러
- 50명 10-m-on50: 요청 스레드 > 측정 도구(컨테이너 안 docker exec·jcmd) > GC(SerialGC, gc,cpu 기록) > Kafka 리스너(spring-kafka)
- 100명 09-m-on50: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > 바깥 HTTP 클라이언트(가짜 외부 API)
- 100명 10-m-on50: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > 바깥 HTTP 클라이언트(가짜 외부 API)
- 150명 09-m-on50: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 150명 10-m-on50: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 두 번째 150명 09-m-on50: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)
- 두 번째 150명 10-m-on50: 요청 스레드 > GC(SerialGC, gc,cpu 기록) > 측정 도구(컨테이너 안 docker exec·jcmd) > Kafka 리스너(spring-kafka)

## M2 요청 스레드 표본(JFR)

### 50명: 요청 스레드 표본 182개(회차 09-m-on50 83/115, 10-m-on50 99/155)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **100.0%**, 잘린 스택 45개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 28.6 |
| JDBC 드라이버(Postgres) | 15.9 |
| Tomcat | 8.2 |
| Spring MVC | 7.7 |
| 지표 긁기(/actuator/prometheus) | 6.0 |
| Spring 데이터·트랜잭션 | 4.4 |
| Spring 그 밖 | 4.4 |
| 지표(Micrometer) | 3.8 |
| 보안 필터(Spring Security) | 3.3 |
| JSON(Jackson) | 3.3 |
| 연결 풀(Hikari) | 2.2 |
| Hibernate HQL 해석(ANTLR) | 2.2 |
| 로그 | 1.6 |
| JWT 검증 | 1.1 |
| Kafka 클라이언트 | 1.1 |
| 우리 코드: CandidateFactsJdbcRepository | 1.1 |
| 우리 코드: GapRecommendationService | 0.5 |
| 캐시(Caffeine) | 0.5 |
| 우리 코드: FunnelDashboardService | 0.5 |
| SSE | 0.5 |
| Spring AOP·빈 | 0.5 |
| 우리 코드: DailyQuotaService | 0.5 |
| 우리 코드: AdminGuard | 0.5 |
| 우리 코드: TripShareLinkService | 0.5 |
| 우리 코드: RequestDbQueryMetrics | 0.5 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 27.5 |
| GET /api/trips | 15.4 |
| GET /api/trip-places/{id}/details | 7.7 |
| 지표 긁기(/actuator/prometheus) | 6.0 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 4.9 |
| GET /api/trip-places/{id}/photos | 3.8 |
| PATCH /api/trip-places/{id}/details | 3.3 |
| GET /api/admin/dashboard/funnel | 3.3 |
| GET /api/notifications | 2.7 |
| GET /api/places | 2.2 |
| GET /api/bookmarks | 2.2 |
| GET /api/admin/dashboard/ai | 2.2 |
| GET /api/trip-drafts/auto | 1.6 |
| GET /api/trips/{id}/share-link | 1.6 |
| GET /api/trips/{id} | 1.6 |
| POST /api/shares | 1.6 |
| GET /api/admin/dashboard/usage | 1.1 |
| GET /api/bookmarks/folders | 1.1 |
| POST /api/conversations/{sessionId}/messages | 1.1 |
| PATCH /api/trip-places/{id}/order | 1.1 |

### 100명: 요청 스레드 표본 268개(회차 09-m-on50 127/173, 10-m-on50 141/191)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.6%**, 잘린 스택 73개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 24.6 |
| Tomcat | 16.4 |
| JDBC 드라이버(Postgres) | 13.8 |
| 지표 긁기(/actuator/prometheus) | 9.0 |
| Spring MVC | 6.0 |
| Spring 데이터·트랜잭션 | 4.9 |
| Spring 그 밖 | 4.5 |
| JSON(Jackson) | 3.7 |
| 지표(Micrometer) | 3.7 |
| 로그 | 3.4 |
| JWT 검증 | 2.6 |
| Spring AOP·빈 | 2.6 |
| 보안 필터(Spring Security) | 1.5 |
| 우리 코드: RequestDbQueryMetrics | 0.7 |
| Hibernate HQL 해석(ANTLR) | 0.4 |
| 연결 풀(Hikari) | 0.4 |
| 우리 코드: TripController | 0.4 |
| JDK만 | 0.4 |
| 우리 코드: AiTextSanitizer | 0.4 |
| 우리 코드: AlternativeReason | 0.4 |
| SSE | 0.4 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 36.2 |
| GET /api/trips | 16.8 |
| 지표 긁기(/actuator/prometheus) | 9.0 |
| GET /api/trip-places/{id}/photos | 8.6 |
| GET /api/trip-places/{id}/details | 6.7 |
| GET /api/notifications | 2.6 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 2.2 |
| GET /api/places/pending | 1.5 |
| PATCH /api/trip-places/{id}/details | 1.1 |
| GET /api/bookmarks | 1.1 |
| PATCH /api/trip-places/{id}/order | 1.1 |
| POST /api/conversations/{sessionId}/messages | 1.1 |
| GET /api/trip-places/{id}/alternatives | 1.1 |
| POST /api/bookmarks | 0.7 |
| GET /api/trip-drafts/auto | 0.7 |
| GET /api/trips/{id} | 0.7 |
| GET /api/me/consents | 0.7 |
| GET /api/places | 0.7 |
| POST /api/trips/{tripId}/days/{day}/places | 0.7 |
| PATCH /api/bookmarks/{id} | 0.7 |

### 150명: 요청 스레드 표본 356개(회차 09-m-on50 174/213, 10-m-on50 182/226)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.7%**, 잘린 스택 98개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 27.0 |
| Tomcat | 13.5 |
| JDBC 드라이버(Postgres) | 12.1 |
| 지표 긁기(/actuator/prometheus) | 10.7 |
| 지표(Micrometer) | 9.6 |
| Spring 그 밖 | 5.1 |
| JSON(Jackson) | 4.8 |
| Spring 데이터·트랜잭션 | 4.5 |
| JWT 검증 | 3.4 |
| Spring MVC | 2.0 |
| 로그 | 1.7 |
| Spring AOP·빈 | 1.4 |
| 보안 필터(Spring Security) | 1.4 |
| 입장 필터 | 0.8 |
| 연결 풀(Hikari) | 0.6 |
| 우리 코드: TripMembershipService | 0.3 |
| SSE | 0.3 |
| 우리 코드: UserListReads | 0.3 |
| 우리 코드: RequestDbQueryMetrics | 0.3 |
| 우리 코드: AutoDraftQueryService | 0.3 |
| 그 밖 라이브러리: jakarta.servlet | 0.3 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 38.8 |
| GET /api/trips | 16.9 |
| 지표 긁기(/actuator/prometheus) | 10.7 |
| GET /api/trip-places/{id}/photos | 6.2 |
| GET /api/trip-places/{id}/details | 4.8 |
| GET /api/trip-drafts/auto | 2.0 |
| PATCH /api/trip-places/{id}/details | 2.0 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 1.7 |
| GET /api/notifications | 1.7 |
| GET /api/places | 1.7 |
| GET /api/bookmarks/folders | 1.7 |
| GET /api/trips/{id}/share-link | 1.4 |
| GET /api/bookmarks | 1.4 |
| GET /api/trips/{id} | 0.8 |
| GET /api/auth/me | 0.8 |
| POST /api/trips/{id}/events/ticket | 0.6 |
| GET /api/admin/dashboard/ai | 0.6 |
| POST /api/conversations/{sessionId}/messages | 0.6 |
| GET /api/trip-places/{id}/alternatives | 0.6 |
| GET /api/trips/{id}/events | 0.6 |

### 두 번째 150명: 요청 스레드 표본 319개(회차 09-m-on50 159/187, 10-m-on50 160/187)

이름 있는 일(JDK만·그 밖 라이브러리를 뺀 것) **99.4%**, 잘린 스택 94개(모든 스레드 표본 기준)

| 일 | 표본 % |
|---|---|
| Hibernate | 28.2 |
| JDBC 드라이버(Postgres) | 13.5 |
| Tomcat | 13.5 |
| 지표 긁기(/actuator/prometheus) | 9.4 |
| 지표(Micrometer) | 6.9 |
| Spring MVC | 6.0 |
| 보안 필터(Spring Security) | 3.8 |
| JSON(Jackson) | 3.1 |
| Spring 데이터·트랜잭션 | 2.8 |
| Spring 그 밖 | 2.8 |
| 로그 | 2.5 |
| JWT 검증 | 2.2 |
| Spring AOP·빈 | 1.3 |
| 그 밖 라이브러리: org.apache | 0.6 |
| 우리 코드: TripService | 0.3 |
| 우리 코드: TripDraftApprovalService | 0.3 |
| 우리 코드: DailyQuotaService | 0.3 |
| 우리 코드: PlacesController | 0.3 |
| 우리 코드: RequestDbQueryMetrics | 0.3 |
| 우리 코드: ApiErrors | 0.3 |
| 입장 필터 | 0.3 |
| 우리 코드: AlternativeFinderService | 0.3 |
| 우리 코드: TripController | 0.3 |
| 우리 코드: ShareUrl | 0.3 |
| 우리 코드: PlaceCatalogService | 0.3 |

| API(컨트롤러) | 표본 % |
|---|---|
| 컨트롤러 밖(필터·응답 쓰기 등) | 38.6 |
| GET /api/trips | 18.2 |
| 지표 긁기(/actuator/prometheus) | 9.4 |
| GET /api/trip-places/{id}/details | 5.3 |
| GET /api/trip-places/{id}/photos | 4.7 |
| GET /api/trips/{id}/share-link | 3.1 |
| GET /api/notifications | 2.2 |
| GET /api/bookmarks | 1.9 |
| PATCH /api/trip-places/{id}/details | 1.9 |
| GET /api/bookmarks/folders | 1.9 |
| POST /api/conversations/{sessionId}/messages | 1.3 |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 1.3 |
| GET /api/places | 1.3 |
| GET /api/trip-drafts/auto | 0.9 |
| GET /api/admin/ai-metrics | 0.9 |
| GET /api/places/pending | 0.9 |
| POST /api/trip-drafts/{id}/approve | 0.6 |
| GET /api/admin/dashboard/ai | 0.6 |
| GET /api/trips/{id} | 0.6 |
| POST /api/trips | 0.3 |

## API별 요청당 CPU(섞은 흐름, 도구 켠 회차 중앙값)

API 몫 = 요청 스레드 CPU × 그 API 표본 몫 ÷ 그 API의 503 아닌 시도. 공통 = (요청 스레드 CPU 가운데 API를 모르는 표본 몫 + 요청 스레드 밖 JVM 전체) ÷ 모든 503 아닌 시도.

| 구간 | API | 503 아닌 시도 | API 몫 ms | 공통 ms | 합 ms |
|---|---|---|---|---|---|
| 50명 | GET /api/bookmarks | 480.5 | 0.99 | 5.43 | 6.43 |
| 50명 | GET /api/trip-places/{id}/details | 425.0 | 3.85 | 5.43 | 9.28 |
| 50명 | GET /api/trip-places/{id}/photos | 425.0 | 1.96 | 5.43 | 7.38 |
| 50명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 254.5 | 4.21 | 5.43 | 9.63 |
| 50명 | GET /api/places/pending | 312.0 | 0.69 | 5.43 | 6.12 |
| 100명 | GET /api/bookmarks | 881.0 | 0.45 | 5.31 | 5.76 |
| 100명 | GET /api/trip-places/{id}/details | 784.0 | 3.08 | 5.31 | 8.39 |
| 100명 | GET /api/trip-places/{id}/photos | 784.0 | 3.94 | 5.31 | 9.25 |
| 100명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 454.0 | 1.74 | 5.31 | 7.05 |
| 100명 | GET /api/places/pending | 571.5 | 0.93 | 5.31 | 6.24 |
| 150명 | GET /api/bookmarks | 890.0 | 0.58 | 6.14 | 6.74 |
| 150명 | GET /api/trip-places/{id}/details | 785.5 | 2.25 | 6.14 | 8.4 |
| 150명 | GET /api/trip-places/{id}/photos | 785.5 | 2.91 | 6.14 | 9.05 |
| 150명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 171.5 | 3.53 | 6.14 | 9.68 |
| 150명 | GET /api/places/pending | 546.5 | 0.18 | 6.14 | 6.33 |
| 두 번째 150명 | GET /api/bookmarks | 947.5 | 0.73 | 5.94 | 6.67 |
| 두 번째 150명 | GET /api/trip-places/{id}/details | 809.5 | 2.42 | 5.94 | 8.35 |
| 두 번째 150명 | GET /api/trip-places/{id}/photos | 809.5 | 2.13 | 5.94 | 8.07 |
| 두 번째 150명 | GET /api/trips/{tripId}/days/{day}/gap-recommendations | 208.0 | 2.2 | 5.94 | 8.13 |
| 두 번째 150명 | GET /api/places/pending | 562.0 | 0.62 | 5.94 | 6.56 |

## S2 도구 켬·끔

| 구간 | 값 | 켬 중앙값(폭) | 끔 중앙값(폭) |
|---|---|---|---|
| 50명 | 요청당 CPU ms(첫 시도) | 10.48 (9.96~11.00) | 10.93 (10.91~10.95) |
| 50명 | 첫 시도 요청 수 | 4743.5 (4722.00~4765.00) | 4806.5 (4806.00~4807.00) |
| 50명 | 첫 시도 p95 ms | 1055.05 (1019.40~1090.70) | 1419.75 (1298.20~1541.30) |
| 50명 | Full GC | 21.0 (20.00~22.00) | 26.5 (23.00~30.00) |
| 100명 | 요청당 CPU ms(첫 시도) | 8.7 (8.50~8.90) | 9.09 (8.83~9.34) |
| 100명 | 첫 시도 요청 수 | 8703.5 (8689.00~8718.00) | 8527.5 (8463.00~8592.00) |
| 100명 | 첫 시도 p95 ms | 1808.9 (1797.50~1820.30) | 1803.2 (1697.60~1908.80) |
| 100명 | Full GC | 100.5 (100.00~101.00) | 97.0 (97.00~97.00) |
| 150명 | 요청당 CPU ms(첫 시도) | 8.96 (8.83~9.08) | 9.25 (8.99~9.51) |
| 150명 | 첫 시도 요청 수 | 9146.5 (9065.00~9228.00) | 8869.0 (8656.00~9082.00) |
| 150명 | 첫 시도 p95 ms | 4674.0 (4617.60~4730.40) | 4786.4 (4532.20~5040.60) |
| 150명 | Full GC | 139.5 (135.00~144.00) | 128.0 (125.00~131.00) |
| 두 번째 150명 | 요청당 CPU ms(첫 시도) | 8.88 (8.87~8.89) | 9.27 (9.10~9.45) |
| 두 번째 150명 | 첫 시도 요청 수 | 9160.0 (9133.00~9187.00) | 8825.0 (8721.00~8929.00) |
| 두 번째 150명 | 첫 시도 p95 ms | 4267.25 (4234.20~4300.30) | 4659.1 (4538.50~4779.70) |
| 두 번째 150명 | Full GC | 139.5 (138.00~141.00) | 129.0 (127.00~131.00) |

## S1 API 따로

| API | 건수 | 성공 % | p95 ms | 앱 코어 | 요청당 CPU ms(쉼 뺌) |
|---|---|---|---|---|---|
| (쉼) | | | | 0.0407 | |
| bookmarks | 1594 | 100.0 | 70.3 | 0.091 | 5.03 |
| trip_place_details | 1585 | 100.0 | 235.3 | 0.118 | 7.74 |
| trip_place_photos | 1587 | 100.0 | 298.5 | 0.115 | 7.5 |
| gap | 320 | 100.0 | 1003.6 | 0.102 | 30.39 |
| pending | 1594 | 100.0 | 68.6 | 0.077 | 3.59 |
