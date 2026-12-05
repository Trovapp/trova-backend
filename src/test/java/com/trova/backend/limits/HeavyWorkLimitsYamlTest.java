package com.trova.backend.limits;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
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
