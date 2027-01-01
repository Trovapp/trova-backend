package com.trova.backend.config;

import com.trova.backend.repository.UserRepository;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.data.autoconfigure.metrics.DataRepositoryMetricsAutoConfiguration;
import org.springframework.boot.data.metrics.MetricsRepositoryMethodInvocationListener;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 운영 설정(src/main/resources/application.yml)이 Spring Data 저장소 지표 자동 설정을 빼는지 본다(#739).
 * 시험용 application.yml이 운영 파일을 가리므로 운영 파일의 값을 직접 읽어 앱 컨텍스트에 넣는다.
 * 그 값을 지우면(빼지 않으면) 저장소 메서드마다 시간을 재는 리스너가 생겨 이 시험이 실패한다.
 */
@SpringBootTest
class RepositoryMetricsOffTest {

    @Autowired private ApplicationContext context;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private UserRepository users;

    static String mainExclude() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource(Path.of("src/main/resources/application.yml")));
        Properties properties = yaml.getObject();
        return properties == null ? "" : properties.getProperty("spring.autoconfigure.exclude", "");
    }

    @DynamicPropertySource
    static void mainSetting(DynamicPropertyRegistry registry) {
        registry.add("spring.autoconfigure.exclude", RepositoryMetricsOffTest::mainExclude);
    }

    @Test
    void 운영_설정으로_띄우면_저장소_지표가_없다() {
        assertThat(mainExclude()).isEqualTo(DataRepositoryMetricsAutoConfiguration.class.getName());
        assertThat(context.getBeansOfType(MetricsRepositoryMethodInvocationListener.class)).isEmpty();

        users.count();
        users.findById(-1L);

        assertThat(meterRegistry.getMeters()).extracting(Meter::getId).extracting(Meter.Id::getName)
                .noneMatch(name -> name.startsWith("spring.data.repository"));
        // HTTP 요청 지표(p95 계산에 씀) 같은 다른 지표 설정은 그대로다.
        assertThat(context.getBeansOfType(MeterRegistry.class)).isNotEmpty();
    }
}
