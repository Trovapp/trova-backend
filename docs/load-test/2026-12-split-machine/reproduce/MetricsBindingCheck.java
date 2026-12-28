import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.support.SpringApplicationJsonEnvironmentPostProcessor;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * T89 앱 컨테이너 환경 변수가 Spring의 메트릭 분포 설정에 어떻게 묶이는지 앱 JAR 안 Spring Boot로 확인한다.
 * 인수: NAME=VALUE(환경 변수). 앱처럼 SPRING_APPLICATION_JSON을 풀고 percentiles-histogram·percentiles를 묶는다.
 * 묶기에 실패하면(앱 기동 실패와 같은 원인) 종료 코드 1. test_reproduce.py가 JAR의 라이브러리로 실행한다.
 */
public class MetricsBindingCheck {
    public static void main(String[] args) {
        Map<String, Object> env = new LinkedHashMap<>();
        for (String arg : args) {
            int eq = arg.indexOf('=');
            env.put(arg.substring(0, eq), arg.substring(eq + 1));
        }
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
        new SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(environment, null);
        String prefix = "management.metrics.distribution.";
        try {
            Binder binder = Binder.get(environment);
            Map<String, Boolean> histogram = binder.bind(prefix + "percentiles-histogram",
                    Bindable.mapOf(String.class, Boolean.class)).orElse(Map.of());
            Map<String, double[]> percentiles = binder.bind(prefix + "percentiles",
                    Bindable.mapOf(String.class, double[].class)).orElse(Map.of());
            System.out.println("histogram=" + histogram);
            System.out.println("percentiles=" + percentiles.keySet());
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            System.out.println("bind-failed: " + e.getMessage() + " / " + cause.getMessage());
            System.exit(1);
        }
    }
}
