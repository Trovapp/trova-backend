package com.trova.backend.geocoding;

import com.trova.backend.config.ExternalConnectionWarmup;
import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.config.WarmupTestSupport;
import com.trova.backend.support.CountingHttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 연결 재사용(T85): 카카오 로컬 클라이언트도 연속 요청과 예열·유지 뒤 요청이 새 TLS 연결을 맺지 않는다.
 * 시간은 {@link WarmupTestSupport#SCALE}분의 1로 줄여 잰다(GooglePlacesConnectionReuseTest와 같은 방식).
 */
class KakaoLocalConnectionReuseTest {

    private static final Duration TWO_MINUTES = WarmupTestSupport.scaled(Duration.ofMinutes(2));

    private CountingHttpsServer server;
    private KakaoLocalApiClientImpl client;

    @BeforeEach
    void setUp() throws Exception {
        server = new CountingHttpsServer(request -> CountingHttpsServer.Response.json("{\"documents\":[]}"),
                WarmupTestSupport.scaledKeepAlive());
        client = new KakaoLocalApiClientImpl("test-key", server.baseUrl(),
                PooledHttpClient.create(Duration.ofSeconds(3), CountingHttpsServer.clientSslContext()));
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    void 연속_요청은_TLS_연결_하나를_다시_쓴다() {
        client.searchKeyword("해운대");
        client.searchAddress("부산 해운대구 우동");
        client.searchKeywordNear("카페", 129.16, 35.15, 500);

        assertThat(server.received()).hasSize(3);
        assertThat(server.newConnections()).isEqualTo(1);
    }

    @Test
    void 유지_주기가_유지_시간보다_짧으면_2분_간격에도_예열한_연결을_다시_쓴다() throws Exception {
        ExternalConnectionWarmup warmup = WarmupTestSupport.warmup(client);
        WarmupTestSupport.warmUpAll(warmup);
        client.searchKeyword("해운대");

        int keepAlives = WarmupTestSupport.idleWithKeepAlive(warmup, TWO_MINUTES);
        client.searchKeyword("해운대");

        assertThat(keepAlives).isGreaterThan(0);
        assertThat(server.newConnections()).isEqualTo(1);
        assertThat(server.received()).hasSize(3 + keepAlives);
        assertThat(server.received().get(0).authorization()).isNull();
        assertThat(server.received().get(2).authorization()).isNull();
        assertThat(server.received().get(1).authorization()).isEqualTo("KakaoAK test-key");
    }

    @Test
    void 예열이_없으면_유지_시간이_지난_요청은_새_연결을_맺는다() throws Exception {
        client.searchKeyword("해운대");

        Thread.sleep(WarmupTestSupport.scaledKeepAlive().plusSeconds(1).toMillis());
        client.searchKeyword("해운대");

        assertThat(server.newConnections()).isEqualTo(2);
    }
}
