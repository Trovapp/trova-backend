#!/usr/bin/env python3
"""URL 하나를 받아 끝까지 돌리는 파이프라인.

어떤 영상이 들어올지 모르므로, 구할 수 있는 신호(자막/오디오/화면 프레임)를
전부 모아 한 번에 Gemini로 보낸다. 무료 티어는 토큰 자체를 과금하지 않으므로
자막이 있다고 오디오를 생략할 이유가 없다 — 오히려 유튜브 자체 자막(ASR)도
오인식이 있을 수 있어서, 자막/오디오/화면 텍스트가 서로 교차검증돼야 장소명
정확도가 더 높아진다(예: 자막엔 없지만 화면 캡션에만 적힌 장소, 자막 오인식을
오디오로 바로잡는 경우 등).
"""
from __future__ import annotations

import worker_resources  # 가장 먼저 읽어 작업 시작 시각을 잡는다(#311)

import html
import json
import re
import subprocess
import sys
import time
import unicodedata
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import download
import frames as frames_mod
from extract_places import EXTRACTION_STATS, REQUEST_PREP_STATS, extract_places, log_line
from post_images import download_images, post_image_urls
from stage_timer import StageTimer

MAX_FRAMES = 8


# T87: 소리가 AAC면 다시 인코딩(AAC 풀기 → 16kHz 모노 mp3 만들기)하지 않고 패킷 그대로 ADTS(.aac)로 옮긴다.
# Gemini는 audio/aac를 받고, 소리는 길이로 토큰을 센다(초당 32) — 형식·비트레이트가 바뀌어도 토큰 수는 같다.
# 끄면(0) 예전처럼 늘 mp3 — 정확도 비교(eval)·되돌리기용.
AUDIO_COPY = frames_mod.env_on("PIPELINE_AUDIO_COPY")
# 그대로 옮기면 원본 비트레이트(릴스 보통 128kbps)라 mp3(64kbps)보다 크다. 요청은 inline이라(상한 20MB, base64로 4/3배)
# 긴 영상(유튜브 폴백)은 예전처럼 mp3로 줄인다. 4MiB ≈ 128kbps 4분 22초.
AUDIO_COPY_MAX_BYTES = 4 * 1024 * 1024


def mp3_command(video_path: Path, out_path: Path) -> list[str]:
    return [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-i", str(video_path),
        "-vn", "-acodec", "libmp3lame", "-ar", "16000", "-ac", "1", "-b:a", "64k",
        str(out_path),
    ]


def extract_audio(video_path: Path, out_path: Path) -> Path:
    """늘 mp3로 뽑는다(T87 전 방식). 평가·측정 스크립트가 쓴다."""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    result = subprocess.run(mp3_command(video_path, out_path), capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit(f"ffmpeg 오디오 추출 실패: {result.stderr}")
    return out_path


def _copy_fits(info: dict) -> bool:
    bit_rate, duration = info.get("bit_rate"), info.get("duration")
    return (AUDIO_COPY and info.get("codec") == "aac" and bool(bit_rate) and bool(duration)
            and bit_rate / 8 * duration <= AUDIO_COPY_MAX_BYTES)


def audio_command(video_path: Path, work_dir: Path, info: dict) -> tuple[list[str], Path]:
    """(ffmpeg 명령, 만들 파일). 작은 AAC는 그대로 옮기고, 나머지는 예전 mp3."""
    if _copy_fits(info):
        out = work_dir / "audio.aac"
        return ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(video_path),
                "-map", "0:a:0", "-vn", "-c:a", "copy", "-f", "adts", str(out)], out
    out = work_dir / "audio.mp3"
    return mp3_command(video_path, out), out


def extract_audio_for_gemini(video_path: Path, work_dir: Path, info: dict) -> Path:
    """Gemini에 보낼 소리 파일. 그대로 옮기기가 실패하면 예전 mp3로 다시 뽑는다."""
    work_dir.mkdir(parents=True, exist_ok=True)
    cmd, out = audio_command(video_path, work_dir, info)
    if out.suffix == ".aac":
        result = subprocess.run(cmd, capture_output=True, text=True)
        if result.returncode == 0 and out.exists() and out.stat().st_size > 0:
            return out
        log_line(f"[pipeline] 소리 그대로 옮기기 실패 — mp3로 다시: {result.stderr[:200]}")
        out.unlink(missing_ok=True)  # 일부만 쓰인 audio.aac가 같은 작업 폴더를 다시 쓰는 평가·측정에서 헷갈리지 않게
    return extract_audio(video_path, work_dir / "audio.mp3")


def audio_stream(video_path: Path) -> dict | None:
    """첫 소리 스트림의 코덱·비트레이트(bps)·파일 길이(초). 소리가 없거나 읽지 못하면 None. ffprobe 한 번."""
    result = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=codec_name,bit_rate:format=duration",
         "-of", "json", str(video_path)],
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        return None
    try:
        data = json.loads(result.stdout or "{}")
    except json.JSONDecodeError:
        return None
    streams = data.get("streams") or []
    if not streams:
        return None

    def number(value, kind):
        try:
            return kind(value) if value not in (None, "", "N/A") else None
        except (TypeError, ValueError):
            return None

    return {"codec": streams[0].get("codec_name"), "bit_rate": number(streams[0].get("bit_rate"), int),
            "duration": number((data.get("format") or {}).get("duration"), float)}


def has_audio_stream(video_path: Path) -> bool:
    return audio_stream(video_path) is not None


def emit_progress(**fields) -> None:
    """서버(PipelineRunner)가 실행 중에 읽어 가는 중간 결과 — 앱 분석 화면에 제목·찾은 장소를 먼저 보여준다(#51)."""
    log_line(f"TROVA_PROGRESS:{json.dumps(fields, ensure_ascii=False)}")


INSTAGRAM_URL = re.compile(r"^https?://(?:www\.|m\.)?instagram\.com/", re.IGNORECASE)
YOUTUBE_URL = re.compile(r"^https?://(?:www\.|m\.)?(?:youtube\.com|youtu\.be)/", re.IGNORECASE)
# Gemini가 영상에 접근하지 못할 때(퍼가기 금지 등) 돌려주는 오류 — 이때만 다운로드 방식으로 다시 시도한다.
VIDEO_ACCESS_ERRORS = ("Gemini API error 403", "Gemini API error 400")


def youtube_title(url: str) -> str | None:
    """유튜브 oEmbed(키 불필요)로 실제 제목을 가져온다. 영상을 내려받지 않아 서버 IP 차단과 무관하다(#57)."""
    try:
        with urllib.request.urlopen(
            "https://www.youtube.com/oembed?format=json&url=" + urllib.parse.quote(url, safe=""), timeout=15
        ) as response:
            return json.loads(response.read()).get("title")
    except Exception as exc:  # 제목은 보여주기용이라 실패해도 분석은 계속한다
        log_line(f"[pipeline] 제목 조회 실패: {exc}")
    # oEmbed가 막힌 영상(퍼가기 금지 등)은 공개 페이지의 og:title로 한 번 더 — 키·비용 없음.
    # 안드로이드 사용성 테스트(2026-11-12)에서 한 쇼츠만 다시 분석해도 계속 "제목 없음"이었다(#414).
    try:
        request = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0", "Accept-Language": "ko-KR,ko;q=0.9"})
        with urllib.request.urlopen(request, timeout=15) as response:
            return title_from_stream(response)
    except Exception as exc:
        log_line(f"[pipeline] 페이지 제목 조회 실패: {exc}")
        return None


PAGE_READ_LIMIT = 3_000_000
PAGE_CHUNK = 200_000


def title_from_stream(response) -> str | None:
    """페이지를 조금씩 읽다가 og:title이 나오면 멈춘다. 처음엔 앞 600KB만 읽었는데, 운영에서 받은 쇼츠 페이지는
    2.2MB이고 제목 태그가 786KB 지점에 있어 계속 "제목 없음"이었다(수정 확인 QA 2026-11-12, #416)."""
    data = b""
    while len(data) < PAGE_READ_LIMIT:
        chunk = response.read(PAGE_CHUNK)
        if not chunk:
            break
        data += chunk
        title = title_from_html(data.decode("utf-8", "replace"))
        if title:
            return title
    return None


OG_TITLE = re.compile(r'<meta\s+(?:property|name)="og:title"\s+content="([^"]*)"', re.IGNORECASE)


def title_from_html(page: str) -> str | None:
    """유튜브 페이지 HTML의 og:title. 동의 페이지 등에서 기본 제목("YouTube")만 나오면 없는 것으로 본다."""
    match = OG_TITLE.search(page)
    if not match:
        return None
    title = html.unescape(match.group(1)).strip()
    return None if not title or title in ("YouTube", "- YouTube") else title


# 인스타그램이 캡션만 있고 제목이 없을 때 붙이는 자동 제목("Video by 계정명") — 사용자에게 의미가 없다.
PLACEHOLDER_TITLE = re.compile(r"^(video|reel|post|photo) by\s", re.IGNORECASE)


# 인스타그램이 요청을 막았을 때(429) 남기는 표식 — 서버(PlaceExtractionService)가 이 문자열로 구분한다(#65).
SOURCE_RATE_LIMIT_MARKER = "SOURCE_RATE_LIMITED"
# 게시물에서 영상도 사진도 받지 못함(#196) — 다시 해도 같아 서버가 안내 문구로 바꾼다.
NO_MEDIA_MARKER = "NO_MEDIA"
# 비공개·삭제·로그인 필요처럼 다시 해도 받을 수 없는 게시물·영상(#257 E) — 서버(PipelineRunner)가 같은 문자열로 구분해
# 앱이 "다시 시도" 대신 "볼 수 없는 게시물"로 안내한다. 운영 실패 2건이 429가 아닌데 한 문구로 뭉쳐 있었다.
SOURCE_UNAVAILABLE_MARKER = "SOURCE_UNAVAILABLE"
# 확실한 문구만 — "not available"·"private"처럼 넓은 조각은 형식 선택 실패("Requested format is not available") 같은
# 다시 하면 될 오류까지 "다시 해도 같음"으로 잘못 분류한다(리뷰에서 잡음).
UNAVAILABLE_PATTERNS = (
    ("this post is private", "비공개"),
    ("private video", "비공개"),
    ("private account", "비공개"),
    ("sign in to confirm your age", "로그인 필요"),
    ("video unavailable", "볼 수 없는 영상"),
    ("no longer available", "삭제됨"),
    ("has been removed", "삭제됨"),
    ("http error 404", "없는 게시물"),
    ("does not exist", "없는 게시물"),
    ("unsupported url", "지원하지 않는 주소"),
)
# yt-dlp 인스타 추출기의 범용 실패 문구 — 비공개·삭제·속도 제한·로그인 필요가 모두 이 한 문구라 어느 쪽인지 알 수 없다.
# 속도 제한으로 보면 비공개 게시물을 영원히 다시 시도하고, 볼 수 없음으로 보면 잠깐 막힌 것을 못 본다고 말하게 되므로
# 예전처럼 일반 실패(다시 시도 가능)로 둔다.
AMBIGUOUS_INSTAGRAM_ERROR = "rate-limit reached or login required"


def unavailable_reason(stderr: str) -> str | None:
    """yt-dlp 오류 중 다시 시도해도 같은 것(비공개·삭제·로그인 필요)을 한국어 이유로 돌려준다. 모르면 None."""
    low = (stderr or "").lower()
    if AMBIGUOUS_INSTAGRAM_ERROR in low:
        return None
    for needle, reason in UNAVAILABLE_PATTERNS:
        if needle in low:
            return reason
    return None


def _unavailable_exit(stderr: str, what: str) -> SystemExit | None:
    reason = unavailable_reason(stderr)
    if reason is None:
        return None
    return SystemExit(f"{SOURCE_UNAVAILABLE_MARKER} {what}({reason}): {(stderr or '')[-300:]}")


def instagram_fetch(url: str, out_dir: Path) -> tuple[Path | None, str | None, str | None, list[str]]:
    """yt-dlp를 한 번만 불러 영상과 게시물 정보(제목·설명)를 함께 받는다(#65).

    예전엔 정보 조회와 다운로드로 인스타 페이지를 두 번 요청했다 — 운영 서버(데이터센터 IP)는 요청이 쌓이면 429로 막힌다.
    429면 크롬 쿠키 재시도(서버엔 크롬이 없어 소용없음) 없이 바로 표식을 남기고 멈춘다.
    반환: (영상 경로, 제목, 게시물 설명, 사진 주소들). 제목이 자동 제목("Video by …")이면 설명의 첫 줄을 쓴다(#59).
    사진 게시물(#196)은 영상이 없다 — 영상 없이도 정보를 받게 하고(--ignore-no-formats-error), 영상 대신 사진 주소를 돌려준다.
    """
    out_dir.mkdir(parents=True, exist_ok=True)
    for stale in out_dir.iterdir():
        stale.unlink()
    result = subprocess.run(
        ["yt-dlp", "--no-warnings", "--no-simulate", "--dump-single-json", "-f", "bv*+ba/b", "-S", download.MAX_RESOLUTION_SORT,
         "-o", str(out_dir / "video.%(ext)s"), "--", url],
        capture_output=True, text=True, timeout=240,
    )
    if result.returncode != 0:
        if "429" in result.stderr or "Too Many Requests" in result.stderr:
            raise SystemExit(f"{SOURCE_RATE_LIMIT_MARKER} 인스타그램이 요청을 막음(429): {result.stderr[-300:]}")
        if "No video formats found" in result.stderr:
            # 사진 게시물(#196) — 받기 모드에선 사진 항목 정보가 비어 나온다. 정보만 한 번 더 받는다(사진 게시물만 요청 2번).
            return _photo_post_info(url)
        unavailable = _unavailable_exit(result.stderr, "볼 수 없는 게시물")
        if unavailable is not None:
            raise unavailable
        raise SystemExit(f"yt-dlp 다운로드 실패:\n{result.stderr[-2000:]}")
    info = json.loads(result.stdout)
    videos = sorted(
        (p for p in out_dir.iterdir() if p.suffix.lower() in (".mp4", ".webm", ".mkv", ".mov")),
        key=lambda p: p.stat().st_size, reverse=True,
    )
    if not videos:
        raise SystemExit(f"yt-dlp가 영상 파일을 만들지 못했습니다 (out_dir={out_dir})")
    title, description = _title_and_description(info)
    return videos[0], title, description, []


def _title_and_description(info: dict) -> tuple[str | None, str | None]:
    description = (info.get("description") or "").strip() or None
    title = info.get("title")
    if (not title or PLACEHOLDER_TITLE.match(title)) and description:
        title = next((line.strip() for line in description.splitlines() if is_title_like(line)), None)
        title = title[:100] if title else None
    return title, description


def _photo_post_info(url: str) -> tuple[None, str | None, str | None, list[str]]:
    """사진 게시물 정보만 받는다(내려받지 않음). 영상이 없어도 실패하지 않게 --ignore-no-formats-error."""
    result = subprocess.run(
        ["yt-dlp", "--no-warnings", "--dump-single-json", "--ignore-no-formats-error", "--", url],
        capture_output=True, text=True, timeout=120,
    )
    if result.returncode != 0:
        if "429" in result.stderr or "Too Many Requests" in result.stderr:
            raise SystemExit(f"{SOURCE_RATE_LIMIT_MARKER} 인스타그램이 요청을 막음(429): {result.stderr[-300:]}")
        unavailable = _unavailable_exit(result.stderr, "볼 수 없는 게시물")
        if unavailable is not None:
            raise unavailable
        raise SystemExit(f"{NO_MEDIA_MARKER} 게시물 정보를 받지 못했습니다: {result.stderr[-500:]}")
    info = json.loads(result.stdout)
    title, description = _title_and_description(info)
    return None, title, description, post_image_urls(info)


def is_title_like(line: str) -> bool:
    """해시태그·기호만 있는 줄("#솔내음한정식#", "-", ".")은 제목으로 쓰지 않는다 — 글자가 두 자 이상 남아야 한다."""
    return len(re.sub(r"[^0-9A-Za-z가-힣]", "", re.sub(r"#\S+", "", line))) >= 2


def fetch_youtube_title_and_report(url: str) -> str | None:
    title = youtube_title(url)
    log_line(f"[pipeline] 제목: {title!r}")
    if title:
        emit_progress(title=title)
    return title


# 유튜브 제목·설명을 Gemini 입력에 넣으려고 호출 전에 기다리는 상한(#623). Gemini는 유튜브 링크를 받으면 화면·소리만 보고
# 제목·설명란·해시태그는 읽지 않는다 — 앱 실측(2026-12-08)에서 제목에 가게 이름이 있는 쇼츠 13개가 "장소 영상 아님"으로 끝났다.
# 넘으면 그때까지 받은 것만(없으면 예전처럼 링크만) 보낸다. 데이터센터 IP에서 yt-dlp가 봇 확인으로 막혀도 작업은 계속된다.
YOUTUBE_CONTEXT_TIMEOUT = 5.0
MAX_YOUTUBE_TITLE = 300  # 유튜브 제목 상한은 100자 — 넘는 건 비정상 입력이라 잘라서 넣는다
MAX_YOUTUBE_DESCRIPTION = 3000
MAX_YOUTUBE_TAGS = 20


def youtube_metadata(url: str) -> dict | None:
    """yt-dlp로 영상 정보(제목·설명·태그)만 읽는다(내려받지 않음, 키·비용 없음). 실패하면 None."""
    try:
        result = subprocess.run(
            ["yt-dlp", "--no-warnings", "--skip-download", "--dump-single-json", "--", url],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=YOUTUBE_CONTEXT_TIMEOUT,
        )
        if result.returncode != 0:
            raise RuntimeError(result.stderr.strip()[-200:])
        info = json.loads(result.stdout)
        return info if isinstance(info, dict) else None
    except Exception as exc:  # 설명은 정확도를 올리는 보조 입력이라 어떤 실패도 작업을 멈추지 않는다
        log_line(f"[pipeline] 유튜브 설명 조회 실패 — 제목만 쓴다: {str(exc)[:200]}")
        return None


def youtube_context_text(title: str | None, info: dict | None) -> str | None:
    """Gemini에 넣을 참고 텍스트(제목·설명·해시태그). 인스타 게시물 설명과 같은 자리(post_description)로 보낸다."""
    info = info or {}
    # 실제 쇼츠 제목이 자모가 풀린 한글(NFD)로 온 적이 있다 — 합쳐 둬야 태그 중복 판단과 모델 읽기가 같아진다.
    nfc = lambda text: unicodedata.normalize("NFC", str(text))
    title = info.get("title") or title
    lines = [f"제목: {nfc(title).strip()[:MAX_YOUTUBE_TITLE]}"] if title else []
    description = nfc(info.get("description") or "").strip()[:MAX_YOUTUBE_DESCRIPTION]
    if description:
        lines.append(f"설명:\n{description}")
    seen = " ".join(lines).casefold()
    tags = []
    for tag in info.get("tags") or []:
        tag = "#" + re.sub(r"\s+", "", nfc(tag)).lstrip("#")
        if len(tag) > 1 and tag.casefold() not in seen and tag not in tags:
            tags.append(tag)
    if tags:
        lines.append("해시태그: " + " ".join(tags[:MAX_YOUTUBE_TAGS]))
    return "\n".join(lines) or None


def _result_by(future, deadline: float):
    try:
        return future.result(timeout=max(0.0, deadline - time.monotonic()))
    except Exception:  # 시간 초과나 조회 오류 — 없는 것으로 본다
        return None


def youtube_context(title_future, info_future) -> str | None:
    """제목(표시용 조회)과 yt-dlp 정보를 상한 안에서 기다려 참고 텍스트를 만든다."""
    deadline = time.monotonic() + YOUTUBE_CONTEXT_TIMEOUT
    info = _result_by(info_future, deadline)
    title = None if info and info.get("title") else _result_by(title_future, deadline)
    text = youtube_context_text(title, info)
    detail = f"있음 ({len(text)}자, 설명 {'있음' if info and info.get('description') else '없음'})" if text else "없음 — 링크만 보낸다"
    log_line(f"[pipeline] 유튜브 참고 텍스트 {detail}")
    return text


def run(url: str, work_dir: Path, timer: StageTimer | None = None) -> dict:
    timer = timer or StageTimer()
    # 유튜브는 Gemini가 링크를 직접 본다(#57). 운영 서버(데이터센터 IP)에서는 yt-dlp 다운로드가 봇으로 막혔다.
    if YOUTUBE_URL.match(url):
        # 제목은 앱 표시용이자 모델 입력이다(#623). 제목·설명을 먼저(상한 안에서) 받고 Gemini를 부른다. 폴백에도 같은 것을 넘긴다.
        with ThreadPoolExecutor(max_workers=2) as pool:
            title_future = pool.submit(fetch_youtube_title_and_report, url)
            info_future = pool.submit(youtube_metadata, url)
            with timer.stage("context"):
                context = youtube_context(title_future, info_future)
            log_line("[pipeline] Gemini 호출(유튜브 링크 직접)")
            try:
                with timer.stage("gemini"):
                    places = extract_places(video_uri=url, post_description=context)
            except SystemExit as exc:
                if not str(exc).startswith(VIDEO_ACCESS_ERRORS):
                    raise
                log_line(f"[pipeline] Gemini가 영상에 접근하지 못함 — 다운로드 방식으로 다시 시도: {str(exc)[:120]}")
                return run_download(url, work_dir, title_future.result(), timer, post_description=context)
            emit_progress(placeNames=[p["name"] for p in places if p.get("name")])
            title = title_future.result()
        return {"title": title, "places": places, "timings": timer.as_dict()}
    return run_download(url, work_dir, timer=timer)


def run_download(
    url: str, work_dir: Path, title: str | None = None, timer: StageTimer | None = None,
    post_description: str | None = None,
) -> dict:
    """영상을 내려받아 자막·오디오·프레임으로 추출한다 — 인스타그램, 그리고 유튜브 직접 입력이 안 될 때.
    post_description: 유튜브 폴백이면 미리 받은 제목·설명(#623). 인스타는 받은 게시물 설명으로 채운다."""
    timer = timer or StageTimer()
    if INSTAGRAM_URL.match(url):
        print(f"[pipeline] 인스타그램 받는 중(영상 + 게시물 정보): {url}", file=sys.stderr)
        with timer.stage("download"):
            video_path, info_title, post_description, image_urls = instagram_fetch(url, work_dir / "download")
            image_paths = download_images(image_urls, work_dir / "photos") if video_path is None else []
        caption_path = None
        if title is None and info_title:
            title = info_title
            print(f"[pipeline] 제목: {title!r}", file=sys.stderr)
            emit_progress(title=title)
        print(f"[pipeline] 게시물 설명 {'있음 (' + str(len(post_description)) + '자)' if post_description else '없음'}", file=sys.stderr)
    else:
        print(f"[pipeline] 다운로드 중: {url}", file=sys.stderr)
        with timer.stage("download"):
            try:
                info = download.download(url, work_dir / "download")
            except SystemExit as exc:
                unavailable = _unavailable_exit(str(exc), "볼 수 없는 영상")
                if unavailable is not None:
                    raise unavailable from exc
                raise
        video_path = info["video_path"]
        caption_path = info["caption_path"]

        if title is None:
            title = download.get_title(url)
            print(f"[pipeline] 제목: {title!r}", file=sys.stderr)
            if title:
                emit_progress(title=title)

    if INSTAGRAM_URL.match(url) and video_path is None:
        return run_photo_post(title, post_description, image_paths, timer)

    transcript = None
    if caption_path:
        transcript = download.vtt_to_text(caption_path)
        print(f"[pipeline] 자막 발견 ({len(transcript)}자)", file=sys.stderr)
    else:
        print("[pipeline] 자막 없음", file=sys.stderr)

    # 음악 없이 화면만 있는 릴스도 있다 — 오디오 추출 실패로 분석 전체가 멈추지 않게, 없으면 건너뛴다(#59).
    audio_path = None
    audio_info = audio_stream(video_path)
    if audio_info is not None:
        print("[pipeline] 오디오 추출", file=sys.stderr)
        with timer.stage("audio"):
            audio_path = extract_audio_for_gemini(video_path, work_dir, audio_info)
    else:
        print("[pipeline] 오디오 트랙 없음 — 화면·자막·게시물 설명으로만 찾는다", file=sys.stderr)

    print(f"[pipeline] 프레임 추출 (최대 {MAX_FRAMES}장)", file=sys.stderr)
    with timer.stage("frames"):
        frame_paths = frames_mod.extract_frames(video_path, work_dir / "frames", max_frames=MAX_FRAMES)

    print("[pipeline] Gemini 호출", file=sys.stderr)
    with timer.stage("gemini"):
        places = extract_places(
            transcript=transcript, audio_path=audio_path, frame_paths=frame_paths, post_description=post_description
        )
    emit_progress(placeNames=[p["name"] for p in places if p.get("name")])
    return {"title": title, "places": places, "timings": timer.as_dict()}


def run_photo_post(title: str | None, post_description: str | None, image_paths: list[Path], timer: StageTimer) -> dict:
    """사진 게시물(#196): 영상 프레임 대신 올라온 사진들과 게시물 설명으로 같은 추출을 한다."""
    if not image_paths and not post_description:
        raise SystemExit(f"{NO_MEDIA_MARKER} 게시물에서 영상도 사진도 받지 못했습니다")
    print(f"[pipeline] 사진 게시물 — 사진 {len(image_paths)}장과 게시물 설명으로 찾는다", file=sys.stderr)
    with timer.stage("gemini"):
        places = extract_places(frame_paths=image_paths or None, post_description=post_description, photo_post=True) \
            if image_paths else extract_places(transcript=post_description, photo_post=True)
    emit_progress(placeNames=[p["name"] for p in places if p.get("name")])
    return {"title": title, "places": places, "timings": timer.as_dict()}



def resource_report(timer: StageTimer) -> dict[str, int]:
    """CPU·메모리(#311): 프로세스 전체, 단계별 CPU, 요청 준비(build_parts·요청 JSON) 시간을 한 사전으로."""
    return {**worker_resources.snapshot(), **timer.cpu_dict(), **REQUEST_PREP_STATS}


def quality_fields() -> dict[str, int]:
    """분석 품질 지표(T89): 1차 후보 수. 모르면(1차 전에 끝남) 싣지 않는다."""
    if "candidates" not in EXTRACTION_STATS:
        return {}
    return {"candidateCount": EXTRACTION_STATS["candidates"]}


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: run_pipeline.py <url> [work_dir]", file=sys.stderr)
        raise SystemExit(2)
    url = sys.argv[1]
    work_dir = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("work") / "run"
    stage_timer = StageTimer()
    result = run(url, work_dir, stage_timer)
    result["resources"] = resource_report(stage_timer)
    result.update(quality_fields())

    print(json.dumps(result, ensure_ascii=False, indent=2))
