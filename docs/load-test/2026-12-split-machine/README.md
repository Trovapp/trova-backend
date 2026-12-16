# 분리 부하 시험 (T89): 서버는 Windows 노트북, 부하는 맥

계획과 기준은 [PRD.md](PRD.md)(2026-12-15 확정). 이 폴더는 1단계(시험 환경 세우기)까지다. 측정과 해결책 비교는 다음 작업이다.
실행 방법은 [reproduce/README.md](reproduce/README.md). 2단계 구성 A 측정 분석(초안)은 [results.md](results.md).

## 시험 서버 기계 (2026-12-15 기록)

| 항목 | 값 |
|---|---|
| 기계 | SAMSUNG ELECTRONICS 960XGL, Windows 11 Pro 10.0.26300 |
| CPU | Intel Core Ultra 9 185H, 16코어 22스레드, 기본 2.5GHz |
| 메모리 | 31.5GiB(33,827,123,200바이트) |
| WSL2 자원 | `.wslconfig` 없음 → WSL2 기본값: 스레드 22개 전부, 메모리 절반(약 15.7GiB), 스왑은 메모리의 1/4 |
| Docker Desktop | WSL2 엔진, 자동 시작 꺼짐. 기록 시점에 꺼져 있었다(`docker-desktop` 배포판 Stopped) |
| 같은 노트북의 다른 일 | 기록 시점에 Android 에뮬레이터 2개(qemu 약 2.9GiB·2.8GiB)와 adb가 돌고 있었다. 측정 전에 멈춘다(PRD 3절). 이 작업은 건드리지 않았다 |
| 내부 주소 | 공유기 대역 172.30.1.43(맥 접속용). 100.104.x는 Tailscale, 172.21.x는 WSL·Hyper-V 가상 어댑터 |

## 정한 구성 크기

| 구성 | 앱 컨테이너(java + 분석 파이썬) | 힙 | DB 컨테이너 | 근거 |
|---|---|---|---|---|
| A 운영 크기 | CPU 2, 메모리 956MiB | 144m | CPU 2, 2GiB | 운영 E2.1.Micro(2코어, 956MiB)와 운영 JVM 옵션(01-jvm-flags 추천 줄, T91 GC 로그 Serial·최대 힙 144M) |
| B 넉넉한 크기 | CPU 8, 메모리 8GiB | 1g | CPU 2, 2GiB | PRD 기본값. WSL2 기본 자원(22스레드, 약 15.7GiB) 안에 B + DB + 나머지(Kafka·Prometheus 등 약 3.25 CPU, 2.2GiB)가 들어가 줄이지 않았다 |

- A의 956MiB는 운영 VM 전체 크기다. 운영에서는 같은 956MiB를 OS·Caddy 등이 나눠 쓰므로(T88은 앱 몫을 659MiB로 계산) A는 운영보다 앱 메모리가 조금 넉넉하다. 결과를 읽을 때 이 차이를 적는다.
- 에뮬레이터 2개가 돌면 WSL2 메모리(약 15.7GiB) 밖에서 약 5.7GiB를 더 쓴다. 측정 전에 멈춘다.
- 노트북에는 운영 같은 CPU steal이 없다. A가 운영보다 좋게 나오면 그 차이를 steal 몫으로 적는다(PRD 4절).

## 상태 (1단계)

- 레포에 넣은 것: PRD, 시험 서버 compose(구성 A·B, 실제·가짜 외부 API, DB 지연 스위치), seed, 관문, 샘플러, 맥 k6 도구(S1~S4).
- 아직 못 한 것과 이유는 PR 본문 Test Plan에 적는다(Docker 실행 확인, 운영 행 수, 키, 방화벽).
