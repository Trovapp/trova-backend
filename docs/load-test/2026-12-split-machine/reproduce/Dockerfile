# T89 앱 이미지. 운영(Ubuntu 22.04, temurin 21, Python 3.10, ffmpeg 4.4, x86_64)과 같은 계열로 jammy를 쓴다.
# 분석 파이썬(pipeline-test/*.py)은 표준 라이브러리만 쓰고 yt-dlp·ffmpeg 실행 파일을 부른다.
# yt-dlp: YT_DLP_VERSION을 주면 그 버전, 비우면 빌드 시점 최신. 실제 버전은 harness.py가 meta.json에 남긴다.
# openssl은 harness.py가 시험용 인증서를 이 이미지 안에서 만들 때 쓴다(Windows에 따로 설치하지 않으려고).
FROM eclipse-temurin:21-jdk-jammy
ARG YT_DLP_VERSION=
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 python3-pip ffmpeg ca-certificates openssl \
 && if [ -n "$YT_DLP_VERSION" ]; then pip3 install --no-cache-dir "yt-dlp==$YT_DLP_VERSION"; \
    else pip3 install --no-cache-dir yt-dlp; fi \
 && rm -rf /var/lib/apt/lists/* \
 && yt-dlp --version && ffmpeg -version | head -1
WORKDIR /workspace
