# 운영 java 실행 옵션 (systemd drop-in)

운영 java 옵션은 서버의 `/etc/systemd/system/trova-backend.service.d/gc.conf` 한 파일이 정한다(ADR 0040, `docs/memory-diet/01-jvm-flags/README.md`).
그 파일의 레포 사본이 [`gc.conf`](gc.conf)다. 레포를 고쳐도 서버에는 저절로 반영되지 않는다. 서버에 반영할 때는 사용자 결정 뒤 아래 순서로 한다.

## 지금 레포 값과 운영 값의 차이

| 옵션 | 레포(`gc.conf`) | 운영(2026-12-31) | 근거 |
|---|---|---|---|
| `-XX:MaxNewSize` | `24m` | 없음(JVM이 힙의 1/3인 48MiB로 정함) | ADR 0084, `docs/load-test/2026-12-31-gc-young-old/` |
| 나머지 | 같음 | 같음 | ADR 0040, 2026-12-03 SerialGC 반영 |

## 반영 (사용자 결정 뒤에만)

1. 원본을 drop-in 폴더 **밖**에 백업한다(폴더 안의 `.conf`는 systemd가 같이 읽는다).
   `sudo cp /etc/systemd/system/trova-backend.service.d/gc.conf /opt/trova-backend/gc.conf.bak-before-maxnew24`
2. 레포 `deploy/jvm/gc.conf`의 내용을 `sudo tee /etc/systemd/system/trova-backend.service.d/gc.conf`로 쓴다.
3. `sudo systemctl daemon-reload && sudo systemctl restart trova-backend`

## 반영 뒤 확인 (하나라도 다르면 되돌린다)

1. `grep -l ExecStart /etc/systemd/system/trova-backend.service.d/*.conf` → `gc.conf`만 나온다.
2. PID(`systemctl show -p MainPID --value trova-backend`)로 `sudo -u trova jcmd <PID> VM.flags`에 `-XX:MaxNewSize=25165824`, `-XX:MaxHeapSize=150994944`, `+UseSerialGC`가 있다.
3. `/actuator/health`가 UP이다.
4. 하루 동안 Grafana의 GC 멈춤과 p95를 반영 전 같은 시간대와 비교한다. GC 로그에서 Full GC 뒤 Old(`Tenured: ...->...K(122880K)`)가 칸의 98% 이상으로
   이어지면(남는 객체가 120MiB를 넘음) 되돌리지 말고 기록한 뒤 남는 객체 줄이기(#710)·힙 상한(ADR 0040의 다시 검토할 때)을 본다.

## 되돌리기

1. `sudo cp /opt/trova-backend/gc.conf.bak-before-maxnew24 /etc/systemd/system/trova-backend.service.d/gc.conf`
2. `sudo systemctl daemon-reload && sudo systemctl restart trova-backend`
3. `VM.flags`의 `MaxNewSize`가 `50331648`(48MiB)로 돌아왔는지, health UP인지 본다.
