# T83 본 실험 앱 이미지 — 0단계 이미지(temurin 21 JDK + python3)에 실제 분석 도구(ffmpeg·yt-dlp)를 더했다.
# 운영(/usr/lib/jvm/temurin-21-jdk-amd64, x86_64)과 같은 계열. 분석 파이썬(pipeline-test/*.py)은 표준 라이브러리만 쓴다.
# yt-dlp 버전: YT_DLP_VERSION을 주면 그 버전(운영과 맞출 때), 비우면 빌드 시점 최신. 실제 버전은 실행기가 meta에 남긴다.
FROM eclipse-temurin:21-jdk
ARG YT_DLP_VERSION=
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 python3-pip ffmpeg ca-certificates \
 && if [ -n "$YT_DLP_VERSION" ]; then pip3 install --no-cache-dir --break-system-packages "yt-dlp==$YT_DLP_VERSION"; \
    else pip3 install --no-cache-dir --break-system-packages yt-dlp; fi \
 && rm -rf /var/lib/apt/lists/* \
 && yt-dlp --version && ffmpeg -version | head -1
WORKDIR /workspace
