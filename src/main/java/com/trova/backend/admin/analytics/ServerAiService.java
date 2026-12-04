package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaConfigResult;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaIncomplete;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaMissing;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.ApiError;
import com.trova.backend.admin.analytics.AnalyticsResponses.CheckFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.GrafanaCheck;
import com.trova.backend.admin.analytics.AnalyticsResponses.GrafanaCheckOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.GrafanaStatus;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAi;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAiFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAiOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAiResponse;
import com.trova.backend.admin.analytics.PromClient.Series;
import com.trova.backend.admin.analytics.PromQueries.Planned;
import com.trova.backend.admin.analytics.QueryCache.Fetched;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 서버·AI 묶음(trova-admin server/serverAi.ts를 옮김, ADR 0069): Grafana 키 확인 → PromQL 동시 실행 → 화면용 변환.
 * 캐시·새로 받기 하한·실패 캐시(새로 받기면 5초 뒤 다시 조회, 429·401·403은 30초 유지, #611)는 사용자 지표({@link PostHogDashboardService})와 같은 규칙.
 * 키·권한·네트워크 문제면 화면 전체를 연결 실패로, 그 밖의 실패는 그 카드 묶음만 실패로 보낸다. 단일 JVM 메모리 범위.
 */
@Service
public class ServerAiService {

    private static final Logger LOG = LoggerFactory.getLogger(ServerAiService.class);

    private final Supplier<GrafanaConfigResult> config;
    private final PromClient client;
    private final Clock clock;
    private final Duration ttl;
    private final Consumer<String> log;
    private final QueryCache<Integer, ServerAiResponse> cache;
    private final QueryCache<Boolean, GrafanaStatus> statusCache;

    @Autowired
    public ServerAiService(AnalyticsKeys keys, AnalyticsHttp http, Clock clock) {
        this(keys::grafana, http, clock, keys.timeout(), PostHogDashboardService.CACHE_TTL, LOG::warn);
    }

    ServerAiService(Supplier<GrafanaConfigResult> config, AnalyticsHttp http, Clock clock, Duration timeout, Duration ttl,
                    Consumer<String> log) {
        this.config = config;
        this.client = new PromClient(http, timeout);
        this.clock = clock;
        this.ttl = ttl;
        this.log = log;
        this.cache = new QueryCache<>(clock, PostHogDashboardService.REFRESH_FLOOR,
                PostHogDashboardService.FAILED_REFRESH_FLOOR);
        this.statusCache = new QueryCache<>(clock, PostHogDashboardService.REFRESH_FLOOR,
                PostHogDashboardService.FAILED_REFRESH_FLOOR);
    }

    static ApiError toApiError(Throwable e) {
        if (e instanceof GrafanaException g) {
            return new ApiError(g.kind(), g.status(), null);
        }
        return ApiError.of("upstream");
    }

    /** 서버 로그 한 줄: 조회 이름 + 상태 + Prometheus 오류 설명. 토큰·결과 값은 넣지 않는다. */
    static String failureLine(String name, Throwable e) {
        if (!(e instanceof GrafanaException g)) {
            return "[admin-analytics] Grafana 조회 실패 " + name + ": 알 수 없는 오류";
        }
        String parts = Stream.of(g.kind(), g.status() == null ? null : String.valueOf(g.status()), g.detail())
                .filter(Objects::nonNull)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" · "));
        return "[admin-analytics] Grafana 조회 실패 " + name + ": " + parts;
    }

    public ServerAiResponse get(int period, boolean refresh) {
        PostHogQueries.assertPeriod(period);
        return cache.get(period, refresh, () -> fetch(period),
                r -> r instanceof ServerAiOk ok ? new ServerAiOk(ok.data(), ok.fetchedAt(), true) : r);
    }

    private Fetched<ServerAiResponse> fetch(int period) {
        GrafanaConfigResult c = config.get();
        // 설정 오류는 외부를 부르지 않았으니 캐시하지 않는다
        if (c instanceof GrafanaIncomplete inc) {
            return new Fetched<>(new ServerAiFailed(ApiError.incomplete(inc.missing())), null);
        }
        if (!(c instanceof GrafanaOk ok)) {
            return new Fetched<>(new ServerAiFailed(ApiError.of("missing")), null);
        }
        Instant now = clock.instant();
        Map<String, Planned> plan = PromQueries.serverQueries(period, now);
        Map<String, CompletableFuture<List<Series>>> futures = new LinkedHashMap<>();
        plan.forEach((name, p) -> futures.put(name, client.run(ok.config(), p.query())));

        Map<String, List<Series>> raw = new HashMap<>();
        Set<String> failed = new LinkedHashSet<>();
        Throwable fatal = null;
        Throwable firstError = null;
        List<ApiError> errors = new ArrayList<>();
        for (Map.Entry<String, CompletableFuture<List<Series>>> e : futures.entrySet()) {
            try {
                raw.put(e.getKey(), e.getValue().join());
            } catch (CompletionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                log.accept(failureLine(e.getKey(), cause));
                failed.add(plan.get(e.getKey()).section());
                errors.add(toApiError(cause));
                if (firstError == null) {
                    firstError = cause;
                }
                if (fatal == null && cause instanceof GrafanaException g && !"upstream".equals(g.kind())) {
                    fatal = cause;
                }
            }
        }
        // 새로 받기 여부는 보여 줄 오류 하나가 아니라 묶음 안 오류 전부로 본다(429가 하나라도 있으면 30초 유지)
        boolean retryable = PostHogDashboardService.retryOnRefresh(errors);
        if (fatal != null || raw.isEmpty()) {
            // 실패도 짧게 캐시: 장애 때 화면을 열 때마다 18회·시간 제한만큼 기다리지 않게
            ApiError shown = toApiError(fatal != null ? fatal : firstError);
            return new Fetched<>(new ServerAiFailed(shown), PostHogDashboardService.FAILURE_TTL, retryable);
        }
        ServerAi data;
        try {
            data = ServerTransform.buildServerAi(raw, period, now, new ArrayList<>(failed));
        } catch (RuntimeException e) {
            log.accept("[admin-analytics] Grafana 변환 실패: " + e.getClass().getSimpleName());
            return new Fetched<>(new ServerAiFailed(ApiError.of("upstream")), PostHogDashboardService.FAILURE_TTL, true);
        }
        ServerAiOk value = new ServerAiOk(data, PostHogDashboardService.fmt(now), false);
        // 일부가 실패한 묶음은 짧게만 캐시한다
        return new Fetched<>(value, failed.isEmpty() ? ttl : PostHogDashboardService.FAILURE_TTL,
                !failed.isEmpty() && retryable);
    }

    public GrafanaStatus getStatus(boolean refresh) {
        return statusCache.get(Boolean.TRUE, refresh, this::fetchStatus, s -> s);
    }

    private Fetched<GrafanaStatus> fetchStatus() {
        Instant now = clock.instant();
        GrafanaConfigResult c = config.get();
        GrafanaCheck check = null;
        String at = PostHogDashboardService.fmt(now);
        if (c instanceof GrafanaOk ok) {
            try {
                client.run(ok.config(), new PromQueries.Instant(PromQueries.PING_EXPR, Math.floorDiv(now.toEpochMilli(), 1000))).join();
                check = new GrafanaCheckOk(at);
            } catch (CompletionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                log.accept(failureLine("ping", cause));
                check = new CheckFailed(at, toApiError(cause));
            }
        }
        String url = c instanceof GrafanaOk ok ? ok.config().url() : c instanceof GrafanaIncomplete inc ? inc.url() : null;
        GrafanaStatus value = new GrafanaStatus(
                AnalyticsKeys.GRAFANA_SOURCE,
                !(c instanceof GrafanaMissing),
                c instanceof GrafanaOk,
                url,
                c instanceof GrafanaIncomplete inc ? inc.missing() : List.of(),
                check);
        return new Fetched<>(value, check instanceof CheckFailed ? PostHogDashboardService.FAILURE_TTL : ttl,
                check instanceof CheckFailed cf && PostHogDashboardService.retryOnRefresh(cf.error()));
    }
}
