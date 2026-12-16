#!/bin/sh
# T89 앱 컨테이너 시작. 외부 API 인증서(gate·mock이 같은 것을 씀)를 믿게 한 뒤 운영 JVM 옵션으로 java를 띄운다.
# - Java: JDK 기본 CA 전부 + 시험용 인증서로 새 truststore. 실제 카카오·이미지 CDN·유튜브 등은 기본 CA로 그대로 확인한다.
# - 파이썬(분석 스크립트): SSL_CERT_FILE = 시스템 CA 묶음 + 시험용 인증서(urllib 기본 문맥이 이 변수를 읽는다).
# - JVM: 운영 gc.conf와 같다. -Xmx는 구성마다(APP_HEAP: A 144m, B 1g), 나머지(SerialGC·코드 캐시 80m·메타 256m·C1만)는
#   compose의 JDK_JAVA_OPTIONS, MALLOC_ARENA_MAX=2는 환경 변수. GC 로그는 운영과 같은 형식으로 /evidence/gc.log에 쓴다.
# - THP: WSL2 커널 기본(always)이 운영(madvise)과 달라 RSS가 부풀 수 있어 T55 래퍼로 이 프로세스만 끈다(THP_MODE=always면 안 끔).
# 비밀값(키)은 env_file로만 들어오고 여기서 출력하지 않는다.
set -eu
keytool -importkeystore -noprompt -srckeystore "$JAVA_HOME/lib/security/cacerts" -srcstorepass changeit \
  -destkeystore /tmp/t89-trust.p12 -deststoretype PKCS12 -deststorepass changeit >/dev/null 2>&1
keytool -importcert -noprompt -alias t89-external -file /certs/ext.pem \
  -keystore /tmp/t89-trust.p12 -storetype PKCS12 -storepass changeit >/dev/null
cat /etc/ssl/certs/ca-certificates.crt /certs/ext.pem > /tmp/t89-ca-bundle.pem
echo "app_entry: heap ${APP_HEAP}, jar ${APP_JAR_PATH}, JDK_JAVA_OPTIONS ${JDK_JAVA_OPTIONS}"
exec python3 /workspace/docs/memory-diet/03-heavy-limits/reproduce/thp_off_exec.py java \
  "-Xmx${APP_HEAP}" \
  -Xss256k \
  -XX:+ExitOnOutOfMemoryError \
  -Xlog:gc*=info,gc+cpu=info,safepoint=info:file=/evidence/gc.log:time,uptime,level,tags:filecount=5,filesize=10m \
  -Djavax.net.ssl.trustStore=/tmp/t89-trust.p12 \
  -Djavax.net.ssl.trustStorePassword=changeit \
  -Djavax.net.ssl.trustStoreType=PKCS12 \
  -jar "${APP_JAR_PATH}"
