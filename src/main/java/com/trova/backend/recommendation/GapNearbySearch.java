package com.trova.backend.recommendation;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 빈 시간 추천의 Google 근처 검색(T92, ADR 0075).
 *
 * <ul>
 *   <li>같은 검색 묶기: 요청 본문을 정하는 값(좌표·반경·종류)이 모두 같은 검색이 진행 중이면 새로 부르지 않고 그 결과를 함께 받는다.
 *       끝나면 바로 지운다. 결과를 보관하지 않는다(Google 장소 약관이 결과 저장을 제한한다). 리뷰(ADR 0027)·사진과 같은 방식이고 단일 JVM 범위.</li>
 *   <li>동시 검색: 한 요청의 빈 시간 검색들을 공용 실행기에서 동시에 돌린다. 실행기 스레드 수가 서버 전체 Google 근처 검색 동시 수의 상한이다.</li>
 *   <li>상한 있는 대기열(T92 수정 1): 실행기 줄은 max-queue개까지만 받는다. 넘치면 Google을 부르지 않고 실패 결과(빈 후보)로 바로 끝낸다.
 *       기다리는 사람이 모두 떠난(취소한) 검색은 줄에서 빼고 부르지 않는다. 그래서 몰릴 때 쌓이는 작업·결과가 줄 길이를 넘지 않는다.</li>
 * </ul>
 * 하루 한도 차감은 여기서 하지 않는다. 부르는 쪽(GapRecommendationService)이 {@link #start} 직전에 한다.
 */
@Component
public class GapNearbySearch {

    /**
     * Google 결과(성공이면 response, 실패면 failure), 걸린 시간, 이 요청 몫의 Google 호출 기록을 남기지 않는지(shared).
     * shared는 남의 검색에 합류했거나 Google을 부르기 전에 끝난 결과(줄 가득·취소·서버 종료)에서 true다.
     */
    public record Result(GooglePlacesNearbySearchResponse response, RuntimeException failure, long latencyMs, boolean shared) {

        Result asShared() {
            return new Result(response, failure, latencyMs, true);
        }

        /** Google을 부르지 않고 끝난 실패(호출 기록 없음). */
        static Result notCalled(RuntimeException failure) {
            return new Result(null, failure, 0, true);
        }
    }

    /** Google을 부르지 않고 끝난 까닭. 순위에서는 검색 실패와 같이 빈 후보가 된다. */
    public static final class NotSearchedException extends RuntimeException {
        public NotSearchedException(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * 한 요청이 받은 검색 하나. 결과를 기다리지 않게 되면 {@link #cancel()}을 부른다. 기다리는 쪽이 모두 떠나고 아직 줄에 있으면
     * Google을 부르지 않는다.
     */
    public static final class Search {

        private final SearchTask task;
        private final CompletableFuture<Result> future;
        private final boolean shared;
        private final AtomicBoolean released = new AtomicBoolean();

        private Search(SearchTask task, boolean shared) {
            this.task = task;
            this.shared = shared;
            this.future = shared ? task.own.thenApply(Result::asShared) : task.own;
        }

        public CompletableFuture<Result> future() {
            return future;
        }

        /** 남의 검색에 합류했으면 true(이 요청 몫의 Google 호출 기록이 없다). */
        public boolean shared() {
            return shared;
        }

        /**
         * 이 요청은 더는 기다리지 않는다. 남은 사람이 없고 아직 Google을 부르기 전이면 줄에서 빼고 true(Google 호출 없음).
         * 이미 부르는 중이거나 끝났거나 다른 사람이 기다리면 false. 두 번 불러도 한 번만 센다.
         */
        public boolean cancel() {
            if (!released.compareAndSet(false, true)) {
                return false;
            }
            return task.release();
        }
    }

    /** 요청 본문을 정하는 값 전부(나머지 본문 값은 상수). double은 그대로 비교한다. 반올림하지 않는다. */
    private record Key(double latitude, double longitude, double radiusMeters, String includedType) {
    }

    private static final int QUEUED = 0;
    private static final int RUNNING = 1;
    private static final int FINISHED = 2;

    /** 검색 하나. 기다리는 요청 수(waiters)가 0이 되면 줄에서 빠진다. */
    private final class SearchTask implements Runnable {

        private final Key key;
        private final CompletableFuture<Result> own = new CompletableFuture<>();
        private final AtomicInteger waiters = new AtomicInteger(1);
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        private SearchTask(Key key) {
            this.key = key;
        }

        /** 같은 검색에 합류. 이미 모두 떠나 취소되는 중이면 false. */
        private boolean tryJoin() {
            return waiters.getAndUpdate(n -> n > 0 ? n + 1 : n) > 0;
        }

        private boolean release() {
            if (waiters.decrementAndGet() > 0) {
                return false;
            }
            if (!state.compareAndSet(QUEUED, FINISHED)) {
                return false;
            }
            if (executor != null) {
                executor.remove(this);
            }
            cancelled.increment();
            finish(Result.notCalled(new NotSearchedException("기다리는 요청이 없어 검색하지 않았습니다")), null);
            return true;
        }

        /** Google을 부르지 않고 끝낸다(줄 가득·서버 종료). 이미 시작했으면 아무것도 하지 않는다. */
        private void drop(String reason) {
            if (state.compareAndSet(QUEUED, FINISHED)) {
                finish(Result.notCalled(new NotSearchedException(reason)), null);
            }
        }

        @Override
        public void run() {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                return;
            }
            long start = System.currentTimeMillis();
            try {
                GooglePlacesNearbySearchResponse response =
                        client.searchNearby(key.latitude(), key.longitude(), key.radiusMeters(), key.includedType());
                finish(new Result(response, null, System.currentTimeMillis() - start, false), null);
            } catch (RuntimeException e) {
                finish(new Result(null, e, System.currentTimeMillis() - start, false), null);
            } catch (Error e) {
                finish(null, e);
                throw e;
            }
        }

        private void finish(Result result, Throwable fatal) {
            state.set(FINISHED);
            // 결과를 넘기기 전에 지운다. 끝난 뒤 온 같은 검색은 합류하지 않고 새로 부른다(보관 없음).
            if (coalesce) {
                inFlight.remove(key, this);
            }
            if (result != null) {
                own.complete(result);
            } else {
                own.completeExceptionally(fatal);
            }
        }
    }

    private final GooglePlacesApiClient client;
    private final boolean coalesce;
    private final ThreadPoolExecutor executor;
    private final ConcurrentHashMap<Key, SearchTask> inFlight = new ConcurrentHashMap<>();
    private final Counter queueFull;
    private final Counter cancelled;
    private final long waitMs;

    @Autowired
    public GapNearbySearch(
            GooglePlacesApiClient client,
            @Value("${app.gap-recommendations.coalesce.enabled:true}") boolean coalesce,
            @Value("${app.gap-recommendations.parallel.enabled:true}") boolean parallel,
            @Value("${app.gap-recommendations.parallel.max-concurrent:8}") int maxConcurrent,
            @Value("${app.gap-recommendations.parallel.max-queue:16}") int maxQueue,
            @Value("${app.gap-recommendations.parallel.wait-ms:8000}") long waitMs,
            MeterRegistry registry
    ) {
        this.client = client;
        this.coalesce = coalesce;
        this.waitMs = Math.max(1, waitMs);
        this.executor = parallel ? executor(Math.max(1, maxConcurrent), Math.max(1, maxQueue)) : null;
        this.queueFull = Counter.builder("trova.gap.search.dropped").tag("reason", "queue_full")
                .description("빈 시간 근처 검색을 Google에 보내지 않고 빈 후보로 끝낸 수(reason: queue_full·cancelled)")
                .register(registry);
        this.cancelled = Counter.builder("trova.gap.search.dropped").tag("reason", "cancelled")
                .description("빈 시간 근처 검색을 Google에 보내지 않고 빈 후보로 끝낸 수(reason: queue_full·cancelled)")
                .register(registry);
        if (executor != null) {
            Gauge.builder("trova.gap.search.queued", executor, pool -> pool.getQueue().size())
                    .description("빈 시간 근처 검색 실행기 줄에서 기다리는 검색 수").register(registry);
            Gauge.builder("trova.gap.search.active", executor, ThreadPoolExecutor::getActiveCount)
                    .description("빈 시간 근처 검색 실행기에서 지금 도는 검색 수").register(registry);
        }
    }

    /** 테스트용(지표는 버린다). */
    GapNearbySearch(GooglePlacesApiClient client, boolean coalesce, boolean parallel, int maxConcurrent, int maxQueue, long waitMs) {
        this(client, coalesce, parallel, maxConcurrent, maxQueue, waitMs, new SimpleMeterRegistry());
    }

    /** 묶기·동시 검색 모두 끔. 예전처럼 요청 스레드에서 차례로. */
    static GapNearbySearch sequential(GooglePlacesApiClient client) {
        return new GapNearbySearch(client, false, false, 1, 1, 8000);
    }

    /** 요청 하나가 검색 결과를 기다리는 상한(ms). 넘기면 그 빈 시간은 빈 후보가 되고 남은 검색은 취소한다. */
    public long waitMs() {
        return waitMs;
    }

    private static ThreadPoolExecutor executor(int threads, int maxQueue) {
        AtomicInteger seq = new AtomicInteger();
        // 스레드 threads개가 상한이고 넘치는 검색은 줄에서 기다린다. 줄은 maxQueue개까지(넘치면 start가 빈 후보로 끝낸다).
        // 쉬면 30초 뒤 스레드를 없앤다(메모리).
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(maxQueue),
                runnable -> {
                    Thread thread = new Thread(runnable, "gap-search-" + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** 동시 검색이 켜져 있으면 true. false면 {@link #start}가 요청 스레드에서 검색을 끝낸 뒤 돌아온다. */
    public boolean parallel() {
        return executor != null;
    }

    /**
     * 검색을 시작한다(진행 중인 같은 검색이 있으면 합류). 실패도 예외가 아니라 Result.failure로 끝난다.
     * 실행기 줄이 가득이면 Google을 부르지 않고 실패(NotSearchedException) 결과로 바로 끝난다.
     */
    public Search start(double latitude, double longitude, double radiusMeters, String includedType) {
        Key key = new Key(latitude, longitude, radiusMeters, includedType);
        SearchTask fresh = new SearchTask(key);
        if (coalesce) {
            SearchTask current = inFlight.compute(key, (k, existing) -> existing != null && existing.tryJoin() ? existing : fresh);
            if (current != fresh) {
                return new Search(current, true);
            }
        }
        Search search = new Search(fresh, false);
        if (executor == null) {
            fresh.run();
            return search;
        }
        try {
            executor.execute(fresh);
        } catch (RejectedExecutionException e) {
            // 줄 가득 또는 서버가 닫히는 중. 요청 스레드에서 대신 부르지 않는다(몰릴 때 일을 늘리지 않음).
            if (!executor.isShutdown()) {
                queueFull.increment();
            }
            fresh.drop(executor.isShutdown() ? "서버가 닫히는 중이라 검색하지 않았습니다" : "검색 대기열이 가득해 검색하지 않았습니다");
        }
        return search;
    }

    /** 새 검색을 막고 진행 중인 검색을 잠깐 기다린다. 끝내 버린 검색은 기다리는 요청이 멈추지 않게 실패로 끝낸다. */
    @PreDestroy
    public void shutdown() {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                dropAll(executor.shutdownNow());
            }
        } catch (InterruptedException e) {
            dropAll(executor.shutdownNow());
            Thread.currentThread().interrupt();
        }
    }

    private void dropAll(List<Runnable> notRun) {
        for (Runnable runnable : notRun) {
            if (runnable instanceof SearchTask task) {
                task.drop("서버가 닫히는 중이라 검색하지 않았습니다");
            }
        }
    }
}
