"""보정 회차 결과로 복제 앱 메모리 상한(MiB)을 정해 출력한다(#587). run_all.sh가 부른다. 표준 라이브러리만 쓴다.

왜: 두 번째 실행(2026-12-02 15:25)에서 복제 java가 기동 직후 RSS 594~602MiB였다. 운영 java는 16시간 돌고도 RSS 525.5MiB다.
같은 JAR·같은 JVM 옵션인데 복제가 더 크면(맥 arm64 Docker·JDK 패치 차이·NMT 자체 부담 등), 659MiB 상한은 운영보다 빡빡한 조건이 된다.
그래서 무거운 일 없는 예열 뒤 쉼 상태(01-warm-idle)의 복제 RSS와 운영 RSS의 차이를 상한에 더한다.

  상한 = 659 + max(0, 복제 RSS(예열 뒤 쉼) - 운영 RSS 525.5)

운영 525.5MiB는 16시간 동안 모든 요청을 받은 뒤 값이라, 가벼운 예열만 한 복제와 비교하면 차이를 작게 잡는다(복제에 불리한 쪽 = 보수적).

단위 바로잡기(PR #588 검수): 세 번째 실행(2026-12-02 17:05)은 운영 RSS를 538(= 538072 kB / 1000)로 잘못 넣어
+93 → 상한 752MiB로 쟀다. 바른 값(538072 / 1024 = 525.5MiB)이면 차이 105.1MiB(630.6 − 525.5) → 상한 약 764MiB(이 스크립트는 올려서 765)다.
즉 저장된 측정(raw/replica/run-calib-default-1/calib-limit.json)은 상한을 약 12MiB 낮게 잡은 조건이다. 다시 재지 않았다.
사용: python3 calib_limit.py <보정 회차 폴더>  → 상한 MiB 한 줄 출력, 같은 폴더에 calib-limit.json 저장
"""
import json
import sys
from pathlib import Path

BASE_LIMIT_MIB = 659
PROD_RSS_KB = 538072  # raw/prod/2026-12-02-prod-readonly.txt, ps RSS 538072 kB(기동 16시간 뒤)
PROD_RSS_MIB = round(PROD_RSS_KB / 1024, 1)  # 525.5 — kB는 1024로 나눈다(1000으로 나누면 538, 세 번째 실행의 오류)


def rss_mib(snap):
    try:
        return int(snap["status"]["VmRSS"].split()[0]) / 1024
    except (KeyError, ValueError, IndexError):
        return None


def main():
    d = Path(sys.argv[1])
    snaps = {}
    p = d / "snapshots.jsonl"
    if p.exists():
        for line in p.read_text().splitlines():
            if line.strip():
                s = json.loads(line)
                snaps[s["name"]] = s
    warm = snaps.get("01-warm-idle") or snaps.get("01a-after-warmup-1cpu") or snaps.get("00-startup")
    rss = rss_mib(warm) if warm else None
    if rss is None:
        result = {"limit_mib": BASE_LIMIT_MIB, "reason": "보정 회차 RSS를 못 읽음 — 보정 없이 659MiB"}
    else:
        nmt = warm.get("nmt", {}).get("Total", {}).get("committed_kb", 0) / 1024
        offset = max(0, int(rss - PROD_RSS_MIB + 0.999))
        result = {"limit_mib": BASE_LIMIT_MIB + offset, "offset_mib": offset, "replica_rss_mib": round(rss, 1),
                  "replica_nmt_mib": round(nmt, 1), "replica_rss_minus_nmt_mib": round(rss - nmt, 1),
                  "snapshot": warm["name"], "prod_rss_mib": PROD_RSS_MIB, "base_limit_mib": BASE_LIMIT_MIB,
                  "reason": f"복제 RSS {rss:.1f}MiB - 운영 RSS {PROD_RSS_MIB}MiB = +{offset}MiB를 659MiB에 더함"}
    (d / "calib-limit.json").write_text(json.dumps(result, ensure_ascii=False, indent=1))
    print(result["limit_mib"])


if __name__ == "__main__":
    main()
