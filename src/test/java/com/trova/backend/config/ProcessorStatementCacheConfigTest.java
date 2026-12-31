package com.trova.backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0085: 처리기 캐시와 문장 캐시는 기본이 지금 값(200 / 256)이고 환경 변수로만 바꾼다. */
class ProcessorStatementCacheConfigTest {

    private static final String STATEMENT_CACHE = "spring.datasource.hikari.data-source-properties.preparedStatementCacheQueries";

    private static StandardEnvironment environment(Map<String, Object> env) throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.addFirst(new MapPropertySource("testEnv", env));
        new YamlPropertySourceLoader()
                .load("main", new FileSystemResource("src/main/resources/application.yml"))
                .forEach(sources::addLast);
        return environment;
    }

    @Test
    void 환경_변수가_없으면_지금_값_200과_256이다() throws Exception {
        StandardEnvironment environment = environment(Map.of());

        assertThat(Binder.get(environment).bind("server.tomcat.processor-cache", Integer.class).get()).isEqualTo(200);
        assertThat(environment.getProperty(STATEMENT_CACHE)).isEqualTo("256");
    }

    @Test
    void 환경_변수로_두_값을_바꿀_수_있다() throws Exception {
        StandardEnvironment environment = environment(Map.of(
                "SERVER_TOMCAT_PROCESSOR_CACHE", "32",
                "APP_PG_STATEMENT_CACHE_QUERIES", "64"));

        assertThat(Binder.get(environment).bind("server.tomcat.processor-cache", Integer.class).get()).isEqualTo(32);
        assertThat(environment.getProperty(STATEMENT_CACHE)).isEqualTo("64");
    }
}
