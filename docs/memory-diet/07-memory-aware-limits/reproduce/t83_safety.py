"""T83 안전장치의 판단 부분(도커 없이 시험할 수 있게 따로 뺐다). 표준 라이브러리만.

- kst_window_ok: 한국 시간 01:00~07:00 안에서 시작하고 그 안에 끝나는지(분석·사진 = Gemini 부하 시작 조건).
  환경 변수 T83_WINDOW_OVERRIDE에 사유가 있으면 시간 창만 통과(사용자 승인 예외). 다른 안전장치는 그대로.
- check_secrets_file / write_kakao_only: 비밀값 파일의 이름만 확인하고, 연기 시험용으로 카카오 줄만 옮긴다. 값은 돌려주지도 출력하지도 않는다.
- stage_allowance / budget_check: 단계 Gemini 몫 계산과 남은 전체 몫 비교.
- bypass_suspected: 복제 DB의 api_call_logs(gemini 줄 수)가 관문이 본 요청 수보다 많으면 관문을 거치지 않은 호출이 있다는 뜻.
"""
from __future__ import annotations

import os
from datetime import datetime, timedelta, timezone
from pathlib import Path

KST = timezone(timedelta(hours=9))
WINDOW_START_HOUR = 1
WINDOW_END_HOUR = 7
ALLOWED_SECRET_NAMES = ("GEMINI_API_KEY", "KAKAO_REST_API_KEY")


WINDOW_OVERRIDE_ENV = "T83_WINDOW_OVERRIDE"


def window_override(override: str | None = None) -> str:
    """시간 창 예외 사유. override를 안 주면 환경 변수 T83_WINDOW_OVERRIDE를 읽는다. 공백뿐이면 빈 문자열(예외 없음).
    시간 창만 푼다 — Gemini 상한·Google 차단 등 다른 안전장치는 그대로다."""
    if override is None:
        override = os.environ.get(WINDOW_OVERRIDE_ENV, "")
    return override.strip()


def kst_window_ok(now_epoch: float, needed_s: float, override: str | None = None) -> tuple[bool, str]:
    """now가 한국 시간 01:00 이상 07:00 미만이고, now + needed_s가 07:00을 넘지 않으면 True. 호스트 시간대와 무관(UTC epoch 기준).
    예외 사유(window_override)가 있으면 시간과 상관없이 True, 메시지는 "시간 창 예외: <사유>"."""
    reason = window_override(override)
    if reason:
        return True, f"시간 창 예외: {reason}"
    t = datetime.fromtimestamp(now_epoch, KST)
    start = t.replace(hour=WINDOW_START_HOUR, minute=0, second=0, microsecond=0)
    end = t.replace(hour=WINDOW_END_HOUR, minute=0, second=0, microsecond=0)
    if not (start <= t < end):
        return False, f"지금 한국 시간 {t:%m-%d %H:%M} — 분석 부하는 01:00~07:00에만 시작한다"
    finish = t + timedelta(seconds=max(0.0, needed_s))
    if finish > end:
        return False, f"한국 시간 {t:%H:%M} + 최대 {int(needed_s // 60)}분 = {finish:%H:%M} — 07:00 전에 끝나지 않아 시작하지 않는다"
    return True, f"한국 시간 {t:%H:%M}, 최대 {finish:%H:%M}에 끝남(07:00 전)"


def past_window_end(now_epoch: float, override: str | None = None) -> bool:
    """감시용: 07:00(KST) 이후거나 01:00 전이면 True. 시간 창 예외 사유가 있으면 False."""
    if window_override(override):
        return False
    t = datetime.fromtimestamp(now_epoch, KST)
    return not (WINDOW_START_HOUR <= t.hour < WINDOW_END_HOUR)


def _parse_env_lines(text: str) -> list[tuple[str, str]]:
    rows = []
    for raw in text.splitlines():
        line = raw.strip().lstrip("﻿")
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[len("export "):].strip()
        if "=" not in line:
            rows.append((line, ""))
            continue
        name, value = line.split("=", 1)
        rows.append((name.strip(), value.strip().strip('"').strip("'")))
    return rows


def check_secrets_file(path: Path, required: tuple[str, ...]) -> list[str]:
    """문제 목록(빈 목록이면 통과). 이름만 본다 — 값은 비었는지만 확인하고 어디에도 남기지 않는다."""
    if not path.is_file():
        return [f"비밀값 파일이 없다: {path.name}(secrets.env.example을 복사해 키를 채운다)"]
    problems = []
    rows = _parse_env_lines(path.read_text(encoding="utf-8"))
    names = [name for name, _ in rows]
    for name in names:
        if name not in ALLOWED_SECRET_NAMES:
            problems.append(f"허용하지 않은 이름 {name} — 이 파일에는 {', '.join(ALLOWED_SECRET_NAMES)}만 둔다")
    for name in required:
        values = [value for n, value in rows if n == name]
        if not values or not values[-1]:
            problems.append(f"{name} 값이 비었다")
    return problems


SMOKE_GEMINI_PLACEHOLDER = "t83-smoke-not-a-key"


def write_kakao_only(src: Path, dst: Path) -> None:
    """연기 시험용: 카카오 줄만 옮긴다. Gemini 키는 실제 값 대신 자리값(키 아님)을 준다 — 앞 단계 복제처럼 앱이 키 없이
    기동에 실패하지 않게. 그래도 관문 전체 상한 0이 모든 Gemini 요청을 막는다. 값은 출력하지 않는다."""
    rows = _parse_env_lines(src.read_text(encoding="utf-8"))
    kakao = [value for name, value in rows if name == "KAKAO_REST_API_KEY"]
    dst.write_text(f"KAKAO_REST_API_KEY={kakao[-1] if kakao else ''}\nGEMINI_API_KEY={SMOKE_GEMINI_PLACEHOLDER}\n",
                   encoding="utf-8")
    try:
        os.chmod(dst, 0o600)
    except OSError:
        pass


def stage_allowance(plan: dict, stage: dict) -> int:
    """단계 Gemini 몫 = 분석 수 × 분석당 상한 + 사진 수 × 사진당 상한. Gemini를 쓰지 않는 계획은 0."""
    if not plan.get("uses_gemini"):
        return 0
    return int(stage.get("analyses", 0)) * int(plan["gemini_per_analysis"]) + int(stage.get("photos", 0)) * int(plan["gemini_per_photo"])


PUBLIC_VIDEO_PREFIXES = ("https://www.instagram.com/reel/", "https://www.youtube.com/shorts/")


def plan_urls(plan: dict, file_urls: list[str]) -> list[str]:
    """분석 영상 목록. 계획에 "urls"가 있으면 그것(T87 조용한 단계 — 길이를 보고 고른 영상), 없으면 urls.txt 차례.
    계획 목록은 비어 있으면 안 되고, 공개 릴스·쇼츠 링크만, 중복 없이."""
    urls = plan.get("urls")
    if urls is None:
        return list(file_urls)
    if not isinstance(urls, list) or not urls:
        raise ValueError("계획 urls는 비어 있지 않은 목록이어야 한다")
    if len(set(urls)) != len(urls):
        raise ValueError("계획 urls에 같은 영상이 두 번 있다")
    for url in urls:
        if not isinstance(url, str) or not url.startswith(PUBLIC_VIDEO_PREFIXES):
            raise ValueError(f"계획 urls에 공개 릴스·쇼츠가 아닌 값: {url!r}")
    return list(urls)


def plan_allowance(plan: dict) -> int:
    return sum(stage_allowance(plan, s) for s in plan["stages"])


def budget_check(remaining_global: int, allowance: int) -> tuple[bool, str]:
    if allowance <= remaining_global:
        return True, f"단계 몫 {allowance} ≤ 남은 전체 몫 {remaining_global}"
    return False, f"단계 몫 {allowance} > 남은 전체 몫 {remaining_global} — 이 단계를 시작하지 않는다"


def bypass_suspected(db_gemini_rows: int, gate_seen: int) -> bool:
    """DB의 gemini 호출 기록(호출 1건 = 1줄, 재시도는 한 줄)이 관문이 본 요청(보냄+거절)보다 많으면 우회가 있다."""
    return db_gemini_rows > gate_seen
