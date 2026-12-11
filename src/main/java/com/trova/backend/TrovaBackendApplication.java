package com.trova.backend;

import org.springframework.ai.model.google.genai.autoconfigure.chat.GoogleGenAiChatAutoConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.otlp.OtlpMetricsExportAutoConfiguration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

// Gemini ChatModel은 SpringAiConfig에서 직접 만든다(#243) — 자동 설정은 키가 비면 서버가 뜨지 않고 읽기 제한을 줄 수 없다.
// OTLP 지표 전송도 OtlpMetricsConfig에서 직접 만든다(#358) — 자동 설정은 OpenTelemetry SDK 모듈(추적 포함)을 요구한다.
@SpringBootApplication(exclude = {GoogleGenAiChatAutoConfiguration.class, OtlpMetricsExportAutoConfiguration.class})
@EnableAsync
@EnableScheduling
public class TrovaBackendApplication {

	// 외부 API 연결 풀(PooledHttpClient, T85)이 쉬는 연결을 두는 시간(JDK 21 기본 30초). Google은 120초, 카카오는 60초 넘게 쉬는 연결을
	// 살려 두고, ExternalConnectionWarmup이 45초마다 연결을 쓰므로 그보다 넉넉히 둔다. JDK HttpClient가 처음 쓰이기 전에 정해야 해서 여기서 둔다.
	static final String KEEPALIVE_PROPERTY = "jdk.httpclient.keepalive.timeout";
	static final String KEEPALIVE_SECONDS = "90";

	public static void main(String[] args) {
		// 실행 옵션(-D)으로 이미 정했으면 그 값을 쓴다.
		if (System.getProperty(KEEPALIVE_PROPERTY) == null) {
			System.setProperty(KEEPALIVE_PROPERTY, KEEPALIVE_SECONDS);
		}
		SpringApplication.run(TrovaBackendApplication.class, args);
	}

}
