#!/bin/sh
# T83 앱 컨테이너 시작 스크립트. 관문(egress_gate) 인증서를 믿게 한 뒤 운영과 같은 JVM 옵션으로 java를 띄운다.
# - Java: JDK 기본 CA 전부 + 관문 인증서로 새 truststore를 만든다(실제 카카오·블로그 이미지·인스타 등은 기본 CA로 그대로 확인).
# - 파이썬(분석 스크립트): SSL_CERT_FILE을 시스템 CA 묶음 + 관문 인증서로 준다(urllib 기본 문맥이 이 변수를 읽는다).
# - JVM: 운영 gc.conf와 같다 — -Xmx144m -Xss256k -XX:+ExitOnOutOfMemoryError + GC 로그, GC·코드 캐시·C1·아레나는 env_file(c5).
#   ActiveProcessorCount=2는 운영 vCPU 2개, NMT는 복제 전용(측정용).
# 비밀값(키)은 env_file로만 들어오고 여기서 출력하지 않는다.
set -eu
keytool -importkeystore -noprompt -srckeystore "$JAVA_HOME/lib/security/cacerts" -srcstorepass changeit \
  -destkeystore /tmp/t83-trust.p12 -deststoretype PKCS12 -deststorepass changeit >/dev/null 2>&1
keytool -importcert -noprompt -alias t83-egress-gate -file /certs/gate.pem \
  -keystore /tmp/t83-trust.p12 -storetype PKCS12 -storepass changeit >/dev/null
cat /etc/ssl/certs/ca-certificates.crt /certs/gate.pem > /tmp/t83-ca-bundle.pem
echo "app_entry: truststore·CA 묶음 준비(관문 인증서 포함), JAR ${APP_JAR}.jar"
exec python3 /workspace/docs/memory-diet/03-heavy-limits/reproduce/thp_off_exec.py java \
  -Xmx144m \
  -Xss256k \
  -XX:+ExitOnOutOfMemoryError \
  -Xlog:gc*=info,gc+cpu=info,safepoint=info:file=/evidence/gc.log:time,uptime,level,tags:filecount=5,filesize=10m \
  -XX:ActiveProcessorCount=2 \
  -XX:NativeMemoryTracking=summary \
  -Djavax.net.ssl.trustStore=/tmp/t83-trust.p12 \
  -Djavax.net.ssl.trustStorePassword=changeit \
  -Djavax.net.ssl.trustStoreType=PKCS12 \
  -jar "/jars/${APP_JAR}.jar"
