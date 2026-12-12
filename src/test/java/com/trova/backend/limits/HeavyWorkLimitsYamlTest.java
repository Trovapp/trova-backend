package com.trova.backend.limits;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 운영 설정(main application.yml)의 무거운 경로 키·환경 변수 이름·기본값(#593, ADR 0066).
 * 테스트 클래스패스에서는 test application.yml이 main 것을 가리므로 파일을 직접 읽는다.
 * 기본값은 코드의 @Value 기본값(HeavyWorkLimitsConfig·PhotoBackfillQueue·PlacePhotoService)과 같아야 한다.
 */
class HeavyWorkLimitsYamlTest {

    @Test
    void 운영_설정의_키와_환경_변수_이름과_기본값이_코드와_같다() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/application.yml"));
        Properties props = yaml.getObject();

        assertThat(props).isNotNull();
        assertThat(props.getProperty("app.heavy-limits.retry-after-seconds"))
                .isEqualTo("${APP_HEAVY_RETRY_AFTER_SECONDS:30}");
        assertThat(props.getProperty("app.heavy-limits.photo.max-concurrent"))
                .isEqualTo("${APP_HEAVY_PHOTO_MAX_CONCURRENT:2}");
        assertThat(props.getProperty("app.heavy-limits.photo.wait-ms"))
                .isEqualTo("${APP_HEAVY_PHOTO_WAIT_MS:50}");
        assertThat(props.getProperty("app.heavy-limits.photo.backfill-capacity"))
                .isEqualTo("${APP_HEAVY_PHOTO_BACKFILL_CAPACITY:4}");
        assertThat(props.getProperty("app.heavy-limits.photo.request-wait-ms"))
                .isEqualTo("${APP_HEAVY_PHOTO_REQUEST_WAIT_MS:2000}");
        assertThat(props.getProperty("app.heavy-limits.photo.wait-retry-after-seconds"))
                .isEqualTo("${APP_HEAVY_PHOTO_WAIT_RETRY_AFTER_SECONDS:8}");
    }

    /** 남은 메모리 기준(T83) — 키·환경 변수·기본값이 HeavyWorkLimitsConfig의 @Value 기본값과 같다. */
    @Test
    void 사진_남은_메모리_기준의_키와_기본값이_코드와_같다() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/application.yml"));
        Properties props = yaml.getObject();

        assertThat(props).isNotNull();
        String prefix = "app.heavy-limits.photo.memory-aware.";
        assertThat(props.getProperty(prefix + "enabled")).isEqualTo("${APP_HEAVY_PHOTO_MEMORY_AWARE:true}");
        assertThat(props.getProperty(prefix + "hard-max")).isEqualTo("${APP_HEAVY_PHOTO_HARD_MAX:4}");
        assertThat(props.getProperty(prefix + "min-free-mib")).isEqualTo("${APP_HEAVY_PHOTO_MIN_FREE_MIB:200}");
        assertThat(props.getProperty(prefix + "min-heap-free-mib")).isEqualTo("${APP_HEAVY_PHOTO_MIN_HEAP_FREE_MIB:16}");
        assertThat(props.getProperty(prefix + "max-memory-pressure")).isEqualTo("${APP_HEAVY_PHOTO_MAX_MEMORY_PRESSURE:1.0}");
        assertThat(props.getProperty(prefix + "max-cpu-pressure")).isEqualTo("${APP_HEAVY_PHOTO_MAX_CPU_PRESSURE:50.0}");

        Method method = photoWorkLimiterMethod();
        List<String> defaults = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            Value value = parameter.getAnnotation(Value.class);
            if (value != null && value.value().startsWith("${" + prefix)) {
                defaults.add(value.value());
            }
        }
        assertThat(defaults).containsExactly(
                "${" + prefix + "enabled:true}",
                "${" + prefix + "hard-max:4}",
                "${" + prefix + "min-free-mib:200}",
                "${" + prefix + "min-heap-free-mib:16}",
                "${" + prefix + "max-memory-pressure:1.0}",
                "${" + prefix + "max-cpu-pressure:50.0}");
    }

    private static Method photoWorkLimiterMethod() {
        for (Method method : HeavyWorkLimitsConfig.class.getMethods()) {
            if (method.getName().equals("photoWorkLimiter")) {
                return method;
            }
        }
        throw new AssertionError("photoWorkLimiter 없음");
    }

    /** API 동시 처리 상한(#619, ADR 0070) — 기본값은 ApiAdmissionFilter의 @Value 기본값과 같아야 한다. */
    @Test
    void API_입장_제한의_키와_환경_변수_이름과_기본값이_코드와_같다() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/application.yml"));
        Properties props = yaml.getObject();

        assertThat(props).isNotNull();
        assertThat(props.getProperty("app.admission.enabled")).isEqualTo("${APP_ADMISSION_ENABLED:true}");
        assertThat(props.getProperty("app.admission.max-concurrent")).isEqualTo("${APP_ADMISSION_MAX_CONCURRENT:8}");
        assertThat(props.getProperty("app.admission.max-wait-ms")).isEqualTo("${APP_ADMISSION_MAX_WAIT_MS:10000}");
        assertThat(props.getProperty("app.admission.max-queue")).isEqualTo("${APP_ADMISSION_MAX_QUEUE:100}");
        assertThat(props.getProperty("app.admission.retry-after-seconds"))
                .isEqualTo("${APP_ADMISSION_RETRY_AFTER_SECONDS:5}");
    }

    /** 대기 줄 기본값 100(#619 T69 수정 2, 400은 비교 측정 뒤 되돌림) — 코드의 @Value 기본값도 운영 설정과 같아야 한다. */
    @Test
    void API_입장_제한_대기_줄_기본값은_코드에서도_100이다() {
        Constructor<?> constructor = ApiAdmissionFilter.class.getConstructors()[0];
        String maxQueueDefault = null;
        for (Parameter parameter : constructor.getParameters()) {
            Value value = parameter.getAnnotation(Value.class);
            if (value != null && value.value().startsWith("${app.admission.max-queue:")) {
                maxQueueDefault = value.value();
            }
        }

        assertThat(maxQueueDefault).isEqualTo("${app.admission.max-queue:100}");
    }
}
