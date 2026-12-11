package com.trova.backend.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExternalConnectionWarmupTest {

    @Test
    void 한_연결이_실패해도_나머지를_예열하고_예외를_밖으로_던지지_않는다() {
        WarmableConnection failing = connection("Google Places", () -> {
            throw new IOException("연결 실패");
        });
        WarmableConnection ok = connection("카카오 로컬", () -> 401);
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(failing, ok), true, Duration.ZERO);

        List<ExternalConnectionWarmup.Result> results = warmup.warmUpAll();

        assertThat(results).extracting(ExternalConnectionWarmup.Result::name).containsExactly("Google Places", "카카오 로컬");
        assertThat(results).extracting(ExternalConnectionWarmup.Result::status).containsExactly(-1, 401);
    }

    @Test
    void 꺼져_있으면_시작해도_요청을_보내지_않는다() {
        int[] calls = {0};
        WarmableConnection counting = connection("Google Places", () -> {
            calls[0]++;
            return 404;
        });
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(counting), false, Duration.ofSeconds(45));

        warmup.onReady();
        warmup.stop();

        assertThat(calls[0]).isZero();
    }

    interface Call {
        int run() throws IOException;
    }

    private static WarmableConnection connection(String name, Call call) {
        return new WarmableConnection() {
            @Override
            public String connectionName() {
                return name;
            }

            @Override
            public int warmUpConnection() throws IOException {
                return call.run();
            }
        };
    }
}
