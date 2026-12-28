package com.trova.backend.recommendation;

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
 * 연결 재사용(T85): 예전 HttpURLConnection은 쉬는 연결을 5초만 둬 간격이 그보다 길면 요청마다 TCP+TLS를 새로 맺었다.
 * 로컬 HTTPS 시험 서버가 센 새 TLS 연결 수로 재사용과 예열·유지를 고정한다.
 *
 * 연결 유지 시간(JDK 기본 30초)·유지 주기(24초)·요청 간격(2분)은 {@link WarmupTestSupport#SCALE}분의 1로 줄이고,
 * 유지 시간은 시험 서버가 그만큼 쉰 연결을 닫는 것으로 흉내 낸다.
 */
class GooglePlacesConnectionReuseTest {

    private static final Duration TWO_MINUTES = WarmupTestSupport.scaled(Duration.ofMinutes(2));

    private CountingHttpsServer server;
    private GooglePlacesApiClientImpl client;

    @BeforeEach
    void setUp() throws Exception {
        server = new CountingHttpsServer(request -> CountingHttpsServer.Response.json("{\"places\":[]}"),
                WarmupTestSupport.scaledKeepAlive());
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
    void 유지_주기가_유지_시간보다_짧으면_2분_간격에도_예열한_연결을_다시_쓴다() throws Exception {
        ExternalConnectionWarmup warmup = WarmupTestSupport.warmup(client);
        WarmupTestSupport.warmUpAll(warmup);
        client.searchNearby(37.5, 127.0, 500);

        int keepAlives = WarmupTestSupport.idleWithKeepAlive(warmup, TWO_MINUTES);
        client.searchNearby(37.5, 127.0, 500);

        assertThat(keepAlives).isGreaterThan(0);
        assertThat(server.newConnections()).isEqualTo(1);
        assertThat(server.received()).hasSize(3 + keepAlives);
        // 예열·유지 요청에는 키가 없어 과금되지 않는다. 실제 검색에만 키가 붙는다.
        CountingHttpsServer.Received warm = server.received().get(0);
        assertThat(warm.method()).isEqualTo("GET");
        assertThat(warm.path()).isEqualTo("/");
        assertThat(warm.googApiKey()).isNull();
        assertThat(server.received().get(2).googApiKey()).isNull();
        assertThat(server.received().get(1).googApiKey()).isEqualTo("test-key");
        assertThat(server.received().get(1).path()).isEqualTo("/v1/places:searchNearby");
    }

    @Test
    void 예열이_없으면_유지_시간이_지난_요청은_새_연결을_맺는다() throws Exception {
        client.searchNearby(37.5, 127.0, 500);

        Thread.sleep(WarmupTestSupport.scaledKeepAlive().plusSeconds(1).toMillis());
        client.searchNearby(37.5, 127.0, 500);

        assertThat(server.newConnections()).isEqualTo(2);
    }
}
