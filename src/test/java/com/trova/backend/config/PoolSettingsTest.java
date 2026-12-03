package com.trova.backend.config;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DB 연결 풀·요청 처리 스레드 설정(#594, docs/memory-diet/02-pools). 이름을 틀리면 Spring은 조용히 무시하고 기본값(대기 30초, 스레드 200)으로
 * 돌아가므로, 운영 application.yml을 실제 설정 클래스(HikariConfig·TomcatServerProperties)에 묶어 값이 들어가는지 본다.
 */
class PoolSettingsTest {

    private Binder binder;

    @BeforeEach
    void setUp() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("main", new FileSystemResource("src/main/resources/application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        binder = Binder.get(environment);
    }

    @Test
    void DB_연결_대기는_3초에서_끊고_풀_크기는_10개다() {
        HikariConfig hikari = binder.bind("spring.datasource.hikari", HikariConfig.class).get();

        assertThat(Duration.ofMillis(hikari.getConnectionTimeout())).isEqualTo(Duration.ofSeconds(3));
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(10);
    }

    @Test
    void 요청_처리_스레드와_연결_수는_기본값을_그대로_쓴다() {
        TomcatServerProperties tomcat = binder.bind("server.tomcat", TomcatServerProperties.class).get();
        TomcatServerProperties defaults = new TomcatServerProperties();

        // 스레드 40은 메모리만 줄고 응답 없음을 줄인 근거가 없어 상한을 두지 않는다(ADR 0037, docs/memory-diet/02-pools).
        assertThat(tomcat.getThreads().getMax()).isEqualTo(defaults.getThreads().getMax());
        // 연결 수 상한·대기 줄도 바꾸지 않는다(근거 없음) — SSE 연결이 스레드 없이 연결만 차지하므로 넉넉히 둔다.
        assertThat(tomcat.getMaxConnections()).isEqualTo(defaults.getMaxConnections());
        assertThat(tomcat.getAcceptCount()).isEqualTo(defaults.getAcceptCount());
    }

    @Test
    void DB_혼잡_503의_Retry_After는_5초다() {
        assertThat(binder.bind("app.db-pool.busy-retry-after-seconds", Integer.class).get()).isEqualTo(5);
    }
}
