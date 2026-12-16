package com.trova.backend.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Tomcat 연결마다 잡는 읽기·쓰기 버퍼를 8KiB에서 4KiB로 줄인다(T95, ADR 0076).
 * 연결 하나가 두 버퍼를 열려 있는 동안 계속 들고 있고(200명 부하에서 연결 1,471개 × 16KiB = 23MiB),
 * 읽기 버퍼 크기는 요청 처리기의 입력 버퍼(헤더 8KiB + 읽기 버퍼)에도 더해진다.
 * 응답 평균이 약 2.3KiB라 대부분 한 번에 쓰고, 큰 응답만 소켓 쓰기 횟수가 늘어난다.
 * Spring Boot 설정 키가 없어 커넥터 속성으로 넣는다. 8192를 주면 Tomcat 기본으로 돌아간다.
 */
@Configuration(proxyBeanMethods = false)
public class TomcatConnectionMemoryConfig {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatSocketBuffers(
            @Value("${app.tomcat.socket-buffer-bytes:4096}") int bytes) {
        return factory -> factory.addConnectorCustomizers(socketBuffers(bytes));
    }

    static TomcatConnectorCustomizer socketBuffers(int bytes) {
        if (bytes < 1024) {
            throw new IllegalArgumentException("app.tomcat.socket-buffer-bytes는 1024 이상이어야 합니다: " + bytes);
        }
        String value = String.valueOf(bytes);
        return connector -> {
            connector.setProperty("socket.appReadBufSize", value);
            connector.setProperty("socket.appWriteBufSize", value);
        };
    }
}
