package com.trova.backend.config;

import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제로 뜬 Tomcat 커넥터에 연결 버퍼 크기와 쉬는 연결 시간이 들어가는지 본다(T95, ADR 0076).
 * 단위 테스트는 커스터마이저만 불러 빈이 서버에 붙지 않아도 통과하므로 서버를 띄운다.
 * 테스트 application.yml에는 keep-alive 키가 없어 운영 값을 속성으로 준다(값 자체는 TomcatConnectionMemoryConfigTest가 고정).
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.tomcat.keep-alive-timeout=20s")
class TomcatConnectionMemoryServerTest {

    @Autowired private WebServerApplicationContext context;

    @Test
    void 뜬_서버의_커넥터는_4KiB_버퍼와_20초_연결_유지를_쓴다() {
        Connector connector = ((TomcatWebServer) context.getWebServer()).getTomcat().getConnector();

        assertThat(connector.getProperty("socket.appReadBufSize")).isEqualTo("4096");
        assertThat(connector.getProperty("socket.appWriteBufSize")).isEqualTo("4096");
        assertThat(connector.getProperty("keepAliveTimeout")).isEqualTo(20000);
    }
}
