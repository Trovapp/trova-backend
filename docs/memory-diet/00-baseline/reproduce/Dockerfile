# 운영(/usr/lib/jvm/temurin-21-jdk-amd64)처럼 JDK — 복제 앱 안에서 jcmd로 NMT를 읽기 위해서다.
# python3는 가짜 영상 분석 스크립트(fake_pipeline.py)를 운영과 같은 방식(자식 프로세스)으로 돌리기 위해 넣는다.
FROM eclipse-temurin:21-jdk
RUN apt-get update && apt-get install -y --no-install-recommends python3 && rm -rf /var/lib/apt/lists/*
WORKDIR /workspace
