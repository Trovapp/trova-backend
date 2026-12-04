package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogConfig;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogConfigResult;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogIncomplete;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.ApiError;
import com.trova.backend.admin.analytics.AnalyticsResponses.CheckFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.Dashboard;
import com.trova.backend.admin.analytics.AnalyticsResponses.DashboardFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.DashboardOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.DashboardResponse;
import com.trova.backend.admin.analytics.AnalyticsResponses.EventSeen;
import com.trova.backend.admin.analytics.AnalyticsResponses.ExpectedEvent;
import com.trova.backend.admin.analytics.AnalyticsResponses.LastGood;
import com.trova.backend.admin.analytics.AnalyticsResponses.PostHogCheck;
import com.trova.backend.admin.analytics.AnalyticsResponses.PostHogCheckOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.StatusResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
 * 사용자 지표 묶음(trova-admin server/service.ts를 옮김, ADR 0069): 키 확인 → HogQL 6개 동시 실행 → 화면용 변환.
 * 30초 캐시, 같은 기간 동시 요청은 한 번만 조회, 실패하면 마지막 성공 값을 같이 준다. 단일 JVM 메모리 범위.
 */
@Service
public class PostHogDashboardService {

    static final Duration CACHE_TTL = Duration.ofSeconds(30);
    static final DateTimeFormatter ISO_MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Logger LOG = LoggerFactory.getLogger(PostHogDashboardService.class);

    private record Cached(Instant at, String fetchedAt, Dashboard data) {
    }

    private record CachedStatus(Instant at, StatusResponse value) {
    }

    private final Supplier<PostHogConfigResult> config;
    private final PostHogClient client;
    private final Clock clock;
    private final Duration ttl;
    private final Consumer<String> log;
    private final Map<Integer, Cached> cache = new ConcurrentHashMap<>();
    private final Map<Integer, LastGood> lastGood = new ConcurrentHashMap<>();
    private final Map<Integer, CompletableFuture<DashboardResponse>> inflight = new ConcurrentHashMap<>();
    private volatile CachedStatus statusCache;

    @Autowired
    public PostHogDashboardService(AnalyticsKeys keys, AnalyticsHttp http, Clock clock) {
        this(keys::posthog, http, clock, keys.timeout(), CACHE_TTL, LOG::warn);
    }

    PostHogDashboardService(Supplier<PostHogConfigResult> config, AnalyticsHttp http, Clock clock, Duration timeout,
                            Duration ttl, Consumer<String> log) {
        this.config = config;
        this.client = new PostHogClient(http, timeout);
        this.clock = clock;
        this.ttl = ttl;
        this.log = log;
    }

    static String fmt(Instant t) {
        return ISO_MILLIS.format(t);
    }

    static ApiError toApiError(Throwable e) {
        if (e instanceof PostHogException p) {
            return new ApiError(p.kind(), p.status(), null);
        }
        return ApiError.of("upstream");
    }

    /** 서버 로그 한 줄: 조회 이름 + 상태 + PostHog code·detail. 키·쿼리 결과 값은 넣지 않는다. */
    static String failureLine(String name, Throwable e) {
        if (!(e instanceof PostHogException p)) {
            return "[admin-analytics] 조회 실패 " + name + ": 알 수 없는 오류";
        }
        String parts = Stream.of(p.kind(), p.status() == null ? null : String.valueOf(p.status()), p.code(), p.detail())
                .filter(Objects::nonNull)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.joining(" · "));
        return "[admin-analytics] 조회 실패 " + name + ": " + parts;
    }

    static String eventsLink(PostHogConfig cfg) {
        return cfg.host() + "/project/" + URLEncoder.encode(cfg.projectId(), StandardCharsets.UTF_8) + "/activity/explore";
    }

    public DashboardResponse getDashboard(int period, boolean refresh) {
        PostHogQueries.assertPeriod(period);
        Cached hit = cache.get(period);
        if (!refresh && hit != null && Duration.between(hit.at(), clock.instant()).compareTo(ttl) < 0) {
            return new DashboardOk(hit.data(), hit.fetchedAt(), true);
        }
        CompletableFuture<DashboardResponse> mine = new CompletableFuture<>();
        CompletableFuture<DashboardResponse> running = inflight.putIfAbsent(period, mine);
        if (running != null) {
            return running.join();
        }
        try {
            DashboardResponse r = fetchDashboard(period);
            mine.complete(r);
            return r;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(period, mine);
        }
    }

    private DashboardResponse fetchDashboard(int period) {
        PostHogConfigResult c = config.get();
        if (!(c instanceof PostHogOk ok)) {
            return new DashboardFailed(configError(c), lastGood.get(period));
        }
        PostHogConfig cfg = ok.config();
        Map<String, String> queries = PostHogQueries.dashboardQueries(period, cfg.qaIds());
        Map<String, CompletableFuture<List<Map<String, Object>>>> futures = new LinkedHashMap<>();
        queries.forEach((name, sql) -> futures.put(name, client.run(cfg, sql, name)));

        Map<String, List<Map<String, Object>>> results = new LinkedHashMap<>();
        Map<String, Throwable> errors = new LinkedHashMap<>();
        futures.forEach((name, f) -> {
            try {
                results.put(name, f.join());
            } catch (CompletionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                errors.put(name, cause);
                log.accept(failureLine(name, cause));
            }
        });
        // 키·권한·네트워크 문제거나 모두 실패했으면 화면 전체가 안 된다 → 연결 실패 화면
        Throwable fatal = errors.values().stream()
                .filter(e -> e instanceof PostHogException p && !"upstream".equals(p.kind()))
                .findFirst().orElse(null);
        if (fatal != null || errors.size() == queries.size()) {
            Throwable shown = fatal != null ? fatal : errors.values().iterator().next();
            return new DashboardFailed(toApiError(shown), lastGood.get(period));
        }
        Set<String> failedSet = new LinkedHashSet<>();
        errors.keySet().forEach(name -> failedSet.add(PostHogQueries.QUERY_SECTION.get(name)));
        List<String> failed = new ArrayList<>(failedSet);
        Instant now = clock.instant();
        Dashboard data = DashboardTransform.buildDashboard(DashboardTransform.RawResults.from(results), period, now,
                !cfg.qaIds().isEmpty(), eventsLink(cfg), failed);
        String fetchedAt = fmt(now);
        // 일부가 실패한 묶음은 캐시·마지막 성공 값으로 남기지 않는다(다음 요청에서 바로 다시 시도)
        if (failed.isEmpty()) {
            cache.put(period, new Cached(now, fetchedAt, data));
            lastGood.put(period, new LastGood(data, fetchedAt));
        }
        return new DashboardOk(data, fetchedAt, false);
    }

    private static ApiError configError(PostHogConfigResult c) {
        if (c instanceof PostHogIncomplete inc) {
            return ApiError.incomplete(inc.missing());
        }
        return ApiError.of("missing");
    }

    static List<ExpectedEvent> expectedEvents() {
        List<ExpectedEvent> out = new ArrayList<>();
        PostHogQueries.FEATURES.forEach(f -> out.add(new ExpectedEvent(f.name(), f.event())));
        PostHogQueries.FUNNEL.stream()
                .filter(s -> PostHogQueries.FEATURES.stream().noneMatch(f -> s.event().equals(f.event())))
                .forEach(s -> out.add(new ExpectedEvent(s.label(), s.event())));
        out.add(new ExpectedEvent("세션 길이", PostHogQueries.SESSION_EVENT));
        return out;
    }

    public StatusResponse getStatus(boolean refresh) {
        Instant now = clock.instant();
        CachedStatus cached = statusCache;
        if (!refresh && cached != null && Duration.between(cached.at(), now).compareTo(ttl) < 0) {
            return cached.value();
        }
        PostHogConfigResult c = config.get();
        PostHogCheck check = null;
        String at = fmt(now);
        if (c instanceof PostHogOk ok) {
            try {
                List<Map<String, Object>> rows = client.run(ok.config(), PostHogQueries.eventListQuery(), "events").join();
                List<EventSeen> events = rows.stream()
                        .map(r -> new EventSeen(String.valueOf(r.get("event")), Math.round(DashboardTransform.num(r.get("cnt"))),
                                r.get("last_seen") == null ? "" : String.valueOf(r.get("last_seen"))))
                        .toList();
                check = new PostHogCheckOk(at, events);
            } catch (CompletionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                log.accept(failureLine("events", cause));
                check = new CheckFailed(at, toApiError(cause));
            }
        }
        StatusResponse value = new StatusResponse(
                AnalyticsKeys.POSTHOG_SOURCE,
                !(c instanceof AnalyticsKeys.PostHogMissing),
                c instanceof PostHogOk,
                c instanceof PostHogOk ok ? ok.config().host() : c instanceof PostHogIncomplete inc ? inc.host() : null,
                c instanceof PostHogOk ok ? ok.config().projectId() : c instanceof PostHogIncomplete inc ? inc.projectId() : null,
                c instanceof PostHogIncomplete inc ? inc.missing() : List.of(),
                c instanceof PostHogOk ok && !ok.config().qaIds().isEmpty(),
                check,
                expectedEvents());
        statusCache = new CachedStatus(now, value);
        return value;
    }
}
