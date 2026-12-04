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
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 서버·AI 묶음(trova-admin server/serverAi.ts를 옮김, ADR 0069): Grafana 키 확인 → PromQL 동시 실행 → 화면용 변환. 30초 캐시.
 * 키·권한·네트워크 문제면 화면 전체를 연결 실패로, 그 밖의 실패는 그 카드 묶음만 실패로 보낸다. 단일 JVM 메모리 범위.
 */
@Service
public class ServerAiService {

    private static final Logger LOG = LoggerFactory.getLogger(ServerAiService.class);

    private record Cached(Instant at, ServerAiOk value) {
    }

    private record CachedStatus(Instant at, GrafanaStatus value) {
    }

    private final Supplier<GrafanaConfigResult> config;
    private final PromClient client;
    private final Clock clock;
    private final Duration ttl;
    private final Consumer<String> log;
    private final Map<Integer, Cached> cache = new ConcurrentHashMap<>();
    private final Map<Integer, CompletableFuture<ServerAiResponse>> inflight = new ConcurrentHashMap<>();
    private volatile CachedStatus statusCache;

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
        Cached hit = cache.get(period);
        if (!refresh && hit != null && Duration.between(hit.at(), clock.instant()).compareTo(ttl) < 0) {
            return new ServerAiOk(hit.value().data(), hit.value().fetchedAt(), true);
        }
        CompletableFuture<ServerAiResponse> mine = new CompletableFuture<>();
        CompletableFuture<ServerAiResponse> running = inflight.putIfAbsent(period, mine);
        if (running != null) {
            return running.join();
        }
        try {
            ServerAiResponse r = fetch(period);
            mine.complete(r);
            return r;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(period, mine);
        }
    }

    private ServerAiResponse fetch(int period) {
        GrafanaConfigResult c = config.get();
        if (c instanceof GrafanaIncomplete inc) {
            return new ServerAiFailed(ApiError.incomplete(inc.missing()));
        }
        if (!(c instanceof GrafanaOk ok)) {
            return new ServerAiFailed(ApiError.of("missing"));
        }
        Instant now = clock.instant();
        Map<String, Planned> plan = PromQueries.serverQueries(period, now);
        Map<String, CompletableFuture<List<Series>>> futures = new LinkedHashMap<>();
        plan.forEach((name, p) -> futures.put(name, client.run(ok.config(), p.query())));

        Map<String, List<Series>> raw = new HashMap<>();
        Set<String> failed = new LinkedHashSet<>();
        Throwable fatal = null;
        Throwable firstError = null;
        for (Map.Entry<String, CompletableFuture<List<Series>>> e : futures.entrySet()) {
            try {
                raw.put(e.getKey(), e.getValue().join());
            } catch (CompletionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                log.accept(failureLine(e.getKey(), cause));
                failed.add(plan.get(e.getKey()).section());
                if (firstError == null) {
                    firstError = cause;
                }
                if (fatal == null && cause instanceof GrafanaException g && !"upstream".equals(g.kind())) {
                    fatal = cause;
                }
            }
        }
        if (fatal != null || raw.isEmpty()) {
            return new ServerAiFailed(toApiError(fatal != null ? fatal : firstError));
        }
        ServerAi data = ServerTransform.buildServerAi(raw, period, now, new ArrayList<>(failed));
        ServerAiOk value = new ServerAiOk(data, PostHogDashboardService.fmt(now), false);
        // 일부가 실패한 묶음은 캐시하지 않는다(다음 요청에서 바로 다시 시도)
        if (failed.isEmpty()) {
            cache.put(period, new Cached(now, value));
        }
        return value;
    }

    public GrafanaStatus getStatus(boolean refresh) {
        Instant now = clock.instant();
        CachedStatus cached = statusCache;
        if (!refresh && cached != null && Duration.between(cached.at(), now).compareTo(ttl) < 0) {
            return cached.value();
        }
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
        statusCache = new CachedStatus(now, value);
        return value;
    }
}
