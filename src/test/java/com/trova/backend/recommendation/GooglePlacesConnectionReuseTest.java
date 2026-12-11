package com.trova.backend.recommendation;

import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.support.CountingHttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 연결 재사용(T85): 예전 HttpURLConnection은 쉬는 연결을 5초만 둬 간격이 그보다 길면 요청마다 TCP+TLS를 새로 맺었다.
 * 로컬 HTTPS 시험 서버가 센 새 TLS 연결 수로 재사용과 예열을 고정한다.
 */
class GooglePlacesConnectionReuseTest {

    // 예전 클라이언트의 연결 유지 시간(5초)보다 길게 쉰다.
    private static final long GAP_LONGER_THAN_OLD_KEEPALIVE_MILLIS = 6_000;

    private CountingHttpsServer server;
    private GooglePlacesApiClientImpl client;

    @BeforeEach
    void setUp() throws Exception {
        server = new CountingHttpsServer("{\"places\":[]}");
        client = new GooglePlacesApiClientImpl("test-key", server.baseUrl(),
                PooledHttpClient.create(Duration.ofSeconds(3), CountingHttpsServer.clientSslContext()));
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    void 연속_요청은_TLS_연결_하나를_다시_쓴다() {
        client.searchNearby(37.5, 127.0, 500);
        client.searchNearby(37.5, 127.0, 500);
        client.searchNearby(37.5, 127.0, 500, "cafe");

        assertThat(server.received()).hasSize(3);
        assertThat(server.newConnections()).isEqualTo(1);
    }

    @Test
    void 예열은_키_없이_연결을_맺고_6초_뒤_첫_요청도_새_연결을_맺지_않는다() throws Exception {
        client.warmUpConnection();
        assertThat(server.newConnections()).isEqualTo(1);

        Thread.sleep(GAP_LONGER_THAN_OLD_KEEPALIVE_MILLIS);
        client.searchNearby(37.5, 127.0, 500);

        assertThat(server.newConnections()).isEqualTo(1);
        assertThat(server.received()).hasSize(2);
        // 예열 요청에는 키가 없어 과금되지 않는다. 실제 검색에는 키가 붙는다.
        assertThat(server.received().get(0).googApiKey()).isNull();
        assertThat(server.received().get(0).method()).isEqualTo("GET");
        assertThat(server.received().get(1).googApiKey()).isEqualTo("test-key");
        assertThat(server.received().get(1).path()).isEqualTo("/v1/places:searchNearby");
    }
}
