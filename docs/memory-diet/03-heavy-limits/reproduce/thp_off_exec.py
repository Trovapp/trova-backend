"""복제 앱 컨테이너에서 java를 운영과 같은 THP 조건으로 띄우는 래퍼(T55).

운영: /sys/kernel/mm/transparent_hugepage/enabled = madvise, java AnonHugePages 0kB(2026-12-02 10:18 UTC 읽기).
복제(맥 Docker VM): always — 0단계에서 java AnonHugePages 약 370MiB, glibc malloc 아레나 몫이 부풀려졌다.
Docker VM 전체 설정은 다른 프로젝트도 쓰므로 바꾸지 않고, 이 프로세스에만 prctl(PR_SET_THP_DISABLE)을 건 뒤 java로 exec한다.
이 설정은 exec와 자식 프로세스(분석 파이썬)에 이어진다. 운영 java는 madvise 아래에서 madvise를 부르지 않으므로(UseTransparentHugePages 꺼짐,
glibc 2.35 기본 hugetlb 0) 큰 페이지를 쓰지 않는다 — 결과(AnonHugePages 0)가 같다.

사용: python3 thp_off_exec.py java <옵션...>   (THP_MODE=always면 prctl 없이 바로 exec — 0단계와 같은 조건 비교용)
"""
import ctypes
import os
import sys

PR_SET_THP_DISABLE = 41
PR_GET_THP_DISABLE = 42

if os.environ.get("THP_MODE", "off") != "always":
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(PR_SET_THP_DISABLE, 1, 0, 0, 0) != 0:
        print("thp_off_exec: prctl 실패 errno", ctypes.get_errno(), file=sys.stderr, flush=True)
        sys.exit(70)
    print("thp_off_exec: PR_GET_THP_DISABLE =", libc.prctl(PR_GET_THP_DISABLE, 0, 0, 0, 0), file=sys.stderr, flush=True)
else:
    print("thp_off_exec: THP_MODE=always — prctl 없이 실행", file=sys.stderr, flush=True)
os.execvp(sys.argv[1], sys.argv[1:])
