package com.trova.backend.geocoding;

import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.support.CountingHttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** 연결 재사용(T85): 카카오 로컬 클라이언트도 연속 요청과 예열 뒤 요청이 새 TLS 연결을 맺지 않는다. */
class KakaoLocalConnectionReuseTest {

    private static final long GAP_LONGER_THAN_OLD_KEEPALIVE_MILLIS = 6_000;

    private CountingHttpsServer server;
    private KakaoLocalApiClientImpl client;

    @BeforeEach
    void setUp() throws Exception {
        server = new CountingHttpsServer("{\"documents\":[]}");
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
    void 예열은_인증_없이_연결을_맺고_6초_뒤_첫_요청도_새_연결을_맺지_않는다() throws Exception {
        client.warmUpConnection();
        assertThat(server.newConnections()).isEqualTo(1);

        Thread.sleep(GAP_LONGER_THAN_OLD_KEEPALIVE_MILLIS);
        client.searchKeyword("해운대");

        assertThat(server.newConnections()).isEqualTo(1);
        assertThat(server.received()).hasSize(2);
        assertThat(server.received().get(0).authorization()).isNull();
        assertThat(server.received().get(1).authorization()).isEqualTo("KakaoAK test-key");
    }
}
