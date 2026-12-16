# 0077 Tomcat 연결 버퍼는 4KiB, 쉬는 연결은 20초에 닫는다

- 날짜 2026-12-16
- 상태 제안(T95, 초안 PR). 매니저 재측정 뒤 확정한다.
- 지킴: [0037](0037-prod-jvm-memory-and-capacity-decisions.md)의 "Tomcat 스레드 수는 그대로", [0040](0040-prod-heap-cap-144m.md)의 힙 144MiB. 둘 다 바꾸지 않는다.
- 관련: [0070](0070-api-admission-limit.md)(입장 제한, SSE 제외), [0057](0057-trip-sse-slots-gap-quota.md)(여행 SSE), 측정 `docs/load-test/2026-12-split-machine/results.md`

## 배경: 증거

매니저 측정(main 71661518, 구성 A CPU 2, 힙 144MiB Serial GC, 가짜 외부 API). `jcmd GC.class_histogram`은 Full GC 뒤 살아 있는 객체만 센다.

| 항목 | 쉬는 상태(기동 60초) | S1 200명(약 3분) |
|---|---|---|
| Tenured | 72.8MiB / 96MiB | 96MiB 가득(Full GC가 이어서 돎, 139M → 96M) |
| `byte[]` | 12.4MB, 18.0만 개 | 49.1MB, 19.8만 개 |
| `char[]` | 0.17MB, 453개 | 10.3MB, 1,750개 |
| `NioSocketWrapper` / `SocketBufferHandler` | 1 / 1 | 1,473 / 1,471 |
| `Http11Processor`, catalina `Request`·`Response` | 0 | 293 |
| `SseEmitter`, `AsyncContextImpl` | 0 | 256, 256 |

Tomcat 11.0.27 소스로 크기를 확인했다.
- 연결마다: `SocketBufferHandler`가 읽기 8KiB + 쓰기 8KiB(`SocketProperties.appReadBufSize`·`appWriteBufSize` 기본 8192).
  힙이 2GiB 이하면 `bufferPoolSize`가 0이라 닫힌 연결의 채널을 쌓아 두지 않는다. 그래서 1,471개는 모두 열려 있는 연결이다.
- 요청 처리기마다: `Http11InputBuffer` 헤더 8KiB + 읽기 버퍼 크기, `Http11OutputBuffer` 헤더 8KiB, catalina `OutputBuffer` 바이트 8KiB,
  그리고 catalina `InputBuffer`·`OutputBuffer`의 문자 버퍼 8K자(16KiB)씩. 문자 버퍼는 생성자에서 바로 잡는다.

계산:
- 연결 1,471 × 16KiB = 24.1MB
- 처리기 293 × 32KiB(바이트) = 9.6MB
- 합 33.7MB. `byte[]` 증가 36.7MB의 92%다. 개수는 1.7만 개만 늘었는데 크기가 크게 는 모양(큰 배열)과도 맞는다.
- 처리기 293 × 32KiB(문자) = 9.6MB. `char[]` 10.3MB의 93%다.
- 처리기 293개 중 256개는 열린 SSE 스트림이 잡고 있다(비동기 요청은 끝날 때까지 처리기와 버퍼를 놓지 않는다).

연결이 사용자 수(200명, k6 VU 최대 320)보다 훨씬 많은 이유: k6가 VU마다 연결을 여러 개 열고(묶음 요청), Tomcat은 요청 사이에 쉬는 연결을 `keepAliveTimeout`까지 둔다.
Spring Boot가 값을 주지 않으면 연결 대기 시간과 같은 60초다.

버린 가설(증거와 안 맞음):
- Hibernate 쿼리 계획 캐시: `BoundedConcurrentHashMap` 항목 배열 128개, 59KB.
- Kafka 클라이언트 버퍼: Kafka 클래스 전체가 1MB 안쪽이고 쉬는 상태와 200명에서 거의 같다. `HeapByteBuffer` 6,239개는 Tomcat 몫(연결 2개씩 + 처리기)으로 거의 설명된다.
- JDK HttpClient: 인스턴스 11개, KB 단위.
- 응답 직렬화: 200명 S1 응답 평균 약 2.3KiB(k6 받은 바이트 33.3MB ÷ 요청 14,289건). Jackson 버퍼 재활용기 41개.
- 스레드: 62 → 126개는 대부분 Tomcat 실행 스레드 10 → 39와 외부 호출 스레드다. 스레드 스택은 힙 밖이다.

쉬는 상태 73MiB는 한 덩어리가 아니라 Spring·Hibernate 메타데이터의 긴 꼬리다. 가장 큰 단일 덩어리는 HQL 파서(ANTLR) DFA 캐시 약 7.6MB(`ATNConfig` 16만 개 5.1MB 포함)이고 200명에서도 5,110,400 → 5,113,280바이트로 그대로라 기동 때 한 번 차는 값이다. `FillerElement` 5MB는 살아 있는 객체가 아니라 TLAB 빈자리다.

## 결정

1. **연결 버퍼 8KiB → 4KiB**: `TomcatConnectionMemoryConfig`가 커넥터 속성 `socket.appReadBufSize`·`socket.appWriteBufSize`를 `app.tomcat.socket-buffer-bytes`(기본 4096, 환경 변수 `APP_TOMCAT_SOCKET_BUFFER_BYTES`)로 둔다. Spring Boot 설정 키가 없어 코드로 넣는다. 1024 밑이면 시작하지 않는다. 8192를 주면 Tomcat 기본으로 돌아간다.
2. **쉬는 연결 60초 → 20초**: `server.tomcat.keep-alive-timeout: 20s`(환경 변수 `SERVER_TOMCAT_KEEP_ALIVE_TIMEOUT`). 연결 대기 시간(`connection-timeout`)은 그대로 둔다.

같은 연결 수에서 1로 줄어드는 양: 연결 1,471 × 8KiB = 12.0MB, 처리기 293 × 4KiB = 1.2MB, 합 약 13MB. 2는 쉬는 연결 수 자체를 줄인다. 얼마나 줄지는 부하 도구가 연결을 얼마나 쉬게 두는지에 달려 계산으로 정하지 않고 재측정으로 본다.

## 처리량·지연 영향

- 읽기 버퍼 4KiB: 요청 헤더 한도는 별도(`max-http-request-header-size` 8KiB 그대로)라 헤더가 큰 요청도 그대로 받는다. 4KiB 넘는 요청 본문은 읽기 횟수가 늘지만 우리 API 요청 본문은 대부분 작은 JSON이다.
- 쓰기 버퍼 4KiB: 응답 평균 약 2.3KiB라 대부분 한 번에 쓴다. 큰 응답(장소 목록 등)은 소켓 쓰기 횟수가 두 배가 된다. 시스템 호출이 늘지만 응답 하나당 수십 번 수준이다.
- 20초: 앱 폴링(5초)보다 길어 폴링 중인 연결은 끊기지 않는다. SSE 하트비트(25초)는 20초보다 길지만, 쉬는 연결 시간은 요청 사이에만 적용되고 열린 SSE 스트림은 비동기 요청 중이라 이 시간과 상관없이 유지된다. 20초 넘게 쉰 클라이언트는 다음 요청에서 연결을 새로 맺는다(같은 기계 Caddy에서 1ms 안쪽, k6는 LAN 왕복 한 번).
- 운영은 Caddy(`reverse_proxy`)가 앞에 있어 Tomcat 연결은 Caddy의 연결 풀이다. Caddy의 쉬는 상류 연결 기본 유지 시간(2분)은 이미 Tomcat 60초보다 길었다. 20초로 줄이면 Tomcat이 먼저 닫는 일이 더 잦아진다. Go 전송은 닫힌 쉬는 연결을 풀에서 빼고, 같은 순간 겹친 요청만 다시 보내거나(멱등) 502가 될 수 있다. 운영 반영 뒤 Caddy 502를 본다.
- 운영의 연결 수는 k6 직결보다 훨씬 적어 2의 효과는 시험보다 작다. 1은 SSE 스트림마다(연결 + 처리기) 12KiB씩 그대로 준다.

## 결과

- 운영 반영 전 조건: 앞단 Caddy `reverse_proxy`의 쉬는 상류 연결 유지 시간(`transport http`의 `keepalive`)을 15초 이하로 맞춘다. Tomcat 20초보다 짧아야 Caddy가 먼저 연결을 정리하고, Tomcat이 닫은 연결에 Caddy가 요청을 보내 502가 나는 일을 막는다. 이 설정 없이 운영에 내보내지 않는다.

## 버린 선택지

- Tomcat 스레드 수 줄이기: 0037이 스레드 수는 그대로 두기로 했다. 200명에서 실행 스레드는 39개뿐이고 스레드 스택은 힙 밖이라 이번 증거와 맞지 않는다.
- `processor-cache` 줄이기: 200명의 처리기 293개는 쉬는 캐시가 아니라 쓰는 중(SSE 256개)이라 줄지 않는다.
- 요청 헤더 한도 8KiB 줄이기: 처리기당 4KiB를 더 줄이지만 쿠키·토큰이 큰 요청이 400이 될 수 있다.
- 연결 버퍼 2KiB 등 더 작게: 2.3KiB 평균 응답도 두 번에 나눠 쓰게 된다. 4KiB에서 먼저 잰다.
- ANTLR DFA 캐시 비우기: Hibernate·Spring Data 파서의 static 캐시를 리플렉션으로 지워야 하고, 다음 해석 때 다시 차며 첫 해석이 느려진다. 7.6MB 한 번뿐이라 이번에 넣지 않는다.
- Hibernate 쿼리 계획 캐시·Kafka `buffer.memory`·fetch 크기: 위 "버린 가설"대로 힙에서 차지하는 몫이 작다.
- 힙·하드웨어 늘리기: 실험 변수라 답이 아니다.

## 남은 일

- SSE 스트림 하나가 처리기 버퍼(바이트 28KiB + 문자 32KiB)와 연결 버퍼(8KiB)를 계속 잡는다. 256개면 약 18MB로, 이번 변경 뒤 200명에서 가장 큰 Tomcat 덩어리다. 사용자당 스트림 수나 SSE 상한(0057) 조정은 따로 검토한다.
