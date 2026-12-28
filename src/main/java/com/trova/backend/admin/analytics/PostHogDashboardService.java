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
import com.trova.backend.admin.analytics.QueryCache.Fetched;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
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
 * 사용자 지표 묶음(trova-admin server/service.ts를 옮김, ADR 0069): 키 확인 → HogQL 6개 실행(동시 최대 3개) → 화면용 변환.
 * 성공 60초·실패 30초 캐시, 새로 받기도 성공 후 30초 안에는 캐시(PostHog 시간당 한도 보호)·실패 캐시는 새로 받기면 5초 뒤
 * 다시 조회(429·401·403은 30초 유지, #611),
 * 같은 기간 동시 요청은 한 번만 조회,
 * 실패하면 마지막 성공 값을 같이 준다. 단일 JVM 메모리 범위.
 */
@Service
public class PostHogDashboardService {

    /** 성공 결과 보관 시간 */
    static final Duration CACHE_TTL = Duration.ofSeconds(60);
    /** 실패·일부 실패 결과 보관 시간(장애 때 매 요청마다 외부를 부르지 않게) */
    static final Duration FAILURE_TTL = Duration.ofSeconds(30);
    /**
     * refresh=1이어도 마지막 실제 조회가 이보다 최근이면 캐시를 준다. 기간 3개 × 분당 2번 × 6쿼리 + 상태 2번 = 분당 38회로
     * PostHog 쿼리 API 한도(시간당 2400회 = 분당 40회) 안에 든다.
     */
    static final Duration REFRESH_FLOOR = Duration.ofSeconds(30);
    /**
     * 다시 조회해 볼 만한 실패 결과(시간 초과·일시 장애)의 새로 받기 하한(#611). 실패 중 새로 받기를 연타해도 외부 호출은
     * 기간별 5초에 한 번이다(PostHog 묶음 6쿼리면 분당 최대 72회/기간, 실패 중에만).
     */
    static final Duration FAILED_REFRESH_FLOOR = Duration.ofSeconds(5);
    static final DateTimeFormatter ISO_MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Logger LOG = LoggerFactory.getLogger(PostHogDashboardService.class);

    private final Supplier<PostHogConfigResult> config;
    private final PostHogClient client;
    private final Clock clock;
    private final Duration ttl;
    private final Consumer<String> log;
    private final QueryCache<Integer, DashboardResponse> cache;
    private final QueryCache<Boolean, StatusResponse> statusCache;
    private final Map<Integer, LastGood> lastGood = new ConcurrentHashMap<>();

    @Autowired
    public PostHogDashboardService(AnalyticsKeys keys, AnalyticsHttp http, Clock clock,
                                   @Value("${app.admin-analytics.posthog.max-concurrent-queries:3}") int maxConcurrent) {
        this(keys::posthog, http, clock, keys.timeout(), CACHE_TTL, LOG::warn, maxConcurrent);
    }

    PostHogDashboardService(Supplier<PostHogConfigResult> config, AnalyticsHttp http, Clock clock, Duration timeout,
                            Duration ttl, Consumer<String> log) {
        this(config, http, clock, timeout, ttl, log, PostHogClient.DEFAULT_MAX_CONCURRENT);
    }

    PostHogDashboardService(Supplier<PostHogConfigResult> config, AnalyticsHttp http, Clock clock, Duration timeout,
                            Duration ttl, Consumer<String> log, int maxConcurrent) {
        this.config = config;
        // 대시보드·연결 상태 조회가 같은 자리(프로젝트당 동시 실행 한도)를 나눠 쓴다
        this.client = new PostHogClient(http, timeout, maxConcurrent);
        this.clock = clock;
        this.ttl = ttl;
        this.log = log;
        this.cache = new QueryCache<>(clock, REFRESH_FLOOR, FAILED_REFRESH_FLOOR);
        this.statusCache = new QueryCache<>(clock, REFRESH_FLOOR, FAILED_REFRESH_FLOOR);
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

    /**
     * 실패 캐시를 새로 받기(refresh=1)에서 짧은 하한 뒤 다시 조회할지(#611). 묶음 안 오류 중 하나라도 한도 초과(429)나
     * 키·권한 오류(401·403)면 곧바로 다시 불러도 같은 답이고 한도만 더 쓰므로 30초 실패 캐시를 그대로 지킨다(ADR 0069 §3).
     * 나머지(재시작 직후 시간 초과·일시 장애 등)만 다시 조회한다.
     */
    static boolean retryOnRefresh(Collection<ApiError> errors) {
        return errors.stream().noneMatch(PostHogDashboardService::holdOnRefresh);
    }

    static boolean retryOnRefresh(ApiError e) {
        return retryOnRefresh(List.of(e));
    }

    private static boolean holdOnRefresh(ApiError e) {
        Integer s = e.status();
        return "unauthorized".equals(e.kind()) || s != null && (s == 401 || s == 403 || s == 429);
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
        return cache.get(period, refresh, () -> fetchDashboard(period),
                r -> r instanceof DashboardOk ok ? new DashboardOk(ok.data(), ok.fetchedAt(), true) : r);
    }

    private Fetched<DashboardResponse> fetchDashboard(int period) {
        PostHogConfigResult c = config.get();
        if (!(c instanceof PostHogOk ok)) {
            // 외부를 부르지 않았으니 캐시하지 않는다
            return new Fetched<>(new DashboardFailed(configError(c), lastGood.get(period)), null);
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
        // 보여 줄 오류는 하나지만 새로 받기 여부는 묶음 안 오류 전부로 본다(429가 하나라도 있으면 30초 유지)
        boolean retryable = retryOnRefresh(errors.values().stream().map(PostHogDashboardService::toApiError).toList());
        if (fatal != null || errors.size() == queries.size()) {
            ApiError shown = toApiError(fatal != null ? fatal : errors.values().iterator().next());
            // 실패도 짧게 캐시: 키가 틀렸거나 외부 장애일 때 화면을 열 때마다 6회·시간 제한만큼 기다리지 않게
            return new Fetched<>(new DashboardFailed(shown, lastGood.get(period)), FAILURE_TTL, retryable);
        }
        Set<String> failedSet = new LinkedHashSet<>();
        errors.keySet().forEach(name -> failedSet.add(PostHogQueries.QUERY_SECTION.get(name)));
        List<String> failed = new ArrayList<>(failedSet);
        Instant now = clock.instant();
        Dashboard data;
        try {
            data = DashboardTransform.buildDashboard(DashboardTransform.RawResults.from(results), period, now,
                    !cfg.qaIds().isEmpty(), eventsLink(cfg), failed);
        } catch (RuntimeException e) {
            // PostHog가 예상 밖 모양(날짜가 아닌 today 등)을 주면 500 대신 화면 계약대로 upstream
            log.accept("[admin-analytics] 변환 실패: " + e.getClass().getSimpleName());
            return new Fetched<>(new DashboardFailed(ApiError.of("upstream"), lastGood.get(period)), FAILURE_TTL, true);
        }
        String fetchedAt = fmt(now);
        // 일부가 실패한 묶음은 마지막 성공 값으로 남기지 않고, 짧게만 캐시한다
        if (!failed.isEmpty()) {
            return new Fetched<>(new DashboardOk(data, fetchedAt, false), FAILURE_TTL, retryable);
        }
        lastGood.put(period, new LastGood(data, fetchedAt));
        return new Fetched<>(new DashboardOk(data, fetchedAt, false), ttl);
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
        return statusCache.get(Boolean.TRUE, refresh, this::fetchStatus, s -> s);
    }

    private Fetched<StatusResponse> fetchStatus() {
        Instant now = clock.instant();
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
        return new Fetched<>(value, check instanceof CheckFailed ? FAILURE_TTL : ttl,
                check instanceof CheckFailed cf && retryOnRefresh(cf.error()));
    }
}
