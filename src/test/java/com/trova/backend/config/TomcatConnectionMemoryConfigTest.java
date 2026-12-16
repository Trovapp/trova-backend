package com.trova.backend.config;

import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tomcat 연결 메모리 설정(T95, ADR 0077). 테스트 클래스패스에서는 test application.yml이 main 것을 가리므로
 * 운영 설정은 파일을 직접 읽는다.
 */
class TomcatConnectionMemoryConfigTest {

    @Test
    void 운영_설정은_쉬는_연결을_20초에_닫고_연결_버퍼를_4KiB로_둔다() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/application.yml"));
        Properties props = yaml.getObject();

        assertThat(props).isNotNull();
        assertThat(props.getProperty("server.tomcat.keep-alive-timeout"))
                .isEqualTo("${SERVER_TOMCAT_KEEP_ALIVE_TIMEOUT:20s}");
        assertThat(props.getProperty("app.tomcat.socket-buffer-bytes"))
                .isEqualTo("${APP_TOMCAT_SOCKET_BUFFER_BYTES:4096}");
    }

    @Test
    void 코드_기본값도_운영_설정과_같은_4KiB다() throws NoSuchMethodException {
        Method method = TomcatConnectionMemoryConfig.class.getDeclaredMethod("tomcatSocketBuffers", int.class);
        Parameter parameter = method.getParameters()[0];

        assertThat(parameter.getAnnotation(Value.class).value()).isEqualTo("${app.tomcat.socket-buffer-bytes:4096}");
    }

    @Test
    void 커넥터의_읽기_쓰기_버퍼를_준_크기로_바꾼다() {
        Connector connector = new Connector("HTTP/1.1");
        assertThat(connector.getProperty("socket.appReadBufSize")).isEqualTo("8192");

        TomcatConnectionMemoryConfig.socketBuffers(4096).customize(connector);

        assertThat(connector.getProperty("socket.appReadBufSize")).isEqualTo("4096");
        assertThat(connector.getProperty("socket.appWriteBufSize")).isEqualTo("4096");
    }

    @Test
    void 버퍼가_1KiB보다_작으면_시작하지_않는다() {
        assertThatThrownBy(() -> TomcatConnectionMemoryConfig.socketBuffers(0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
