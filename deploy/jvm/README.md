# 운영 java 실행 옵션 (systemd drop-in)

운영 java 옵션은 서버의 `/etc/systemd/system/trova-backend.service.d/gc.conf` 한 파일이 정한다(ADR 0040, `docs/memory-diet/01-jvm-flags/README.md`).
그 파일의 레포 사본이 [`gc.conf`](gc.conf)다. 지금 레포 사본은 운영과 같다. 레포를 고쳐도 서버에는 저절로 반영되지 않는다.

## 이 사본에 대한 결정

| 옵션 | 값 | 근거 |
|---|---|---|
| `-Xmx` | `144m` | ADR 0040 |
| `-XX:+UseSerialGC`, 코드 캐시 80m, 메타스페이스 256m, C1만, `MALLOC_ARENA_MAX=2` | 그대로 | 2026-12-03 반영(`docs/memory-diet/01-jvm-flags/README.md`) |
| `-XX:MaxNewSize` | 정하지 않음(JVM이 48MiB로 정함) | ADR 0084: 24MiB는 부하에서 힙 부족 종료가 나 채택하지 않음 |

## 옵션을 바꿀 때 (사용자 결정 뒤에만)

1. 이 파일과 근거 ADR을 먼저 고쳐 PR로 남긴다.
2. 서버의 원본을 drop-in 폴더 **밖**에 백업한다(폴더 안의 `.conf`는 systemd가 같이 읽는다).
   `sudo cp /etc/systemd/system/trova-backend.service.d/gc.conf /opt/trova-backend/gc.conf.bak-<날짜>`
3. 레포 `deploy/jvm/gc.conf`의 내용을 `sudo tee /etc/systemd/system/trova-backend.service.d/gc.conf`로 쓰고 `sudo systemctl daemon-reload && sudo systemctl restart trova-backend`.
4. 확인: `grep -l ExecStart /etc/systemd/system/trova-backend.service.d/*.conf`가 `gc.conf`만 내고, `sudo -u trova jcmd <PID> VM.flags`에 바꾼 옵션이 있고, `/actuator/health`가 UP이다.
5. 되돌리기: 백업을 같은 자리로 복사하고 `daemon-reload`, `restart` 뒤 4를 다시 본다.
