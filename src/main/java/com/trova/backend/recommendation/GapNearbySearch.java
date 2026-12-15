package com.trova.backend.recommendation;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 빈 시간 추천의 Google 근처 검색(T92, ADR 0075).
 *
 * <ul>
 *   <li>같은 검색 묶기: 요청 본문을 정하는 값(좌표·반경·종류)이 모두 같은 검색이 진행 중이면 새로 부르지 않고 그 결과를 함께 받는다.
 *       끝나면 바로 지운다 — 결과를 보관하지 않는다(Google 장소 약관이 결과 저장을 제한한다). 리뷰(ADR 0027)·사진과 같은 방식이고 단일 JVM 범위.</li>
 *   <li>동시 검색: 한 요청의 빈 시간 검색들을 공용 실행기에서 동시에 돌린다. 실행기 스레드 수가 서버 전체 Google 근처 검색 동시 수의 상한이다.</li>
 * </ul>
 * 하루 한도 차감은 여기서 하지 않는다 — 부르는 쪽(GapRecommendationService)이 {@link #start} 직전에 한다.
 */
@Component
public class GapNearbySearch {

    /** Google 결과(성공이면 response, 실패면 failure), 걸린 시간, 남의 검색에 합류했는지(그러면 Google을 부르지 않았다). */
    public record Result(GooglePlacesNearbySearchResponse response, RuntimeException failure, long latencyMs, boolean shared) {

        Result asShared() {
            return new Result(response, failure, latencyMs, true);
        }
    }

    /** 요청 본문을 정하는 값 전부(나머지 본문 값은 상수). double은 그대로 비교한다 — 반올림하지 않는다. */
    private record Key(double latitude, double longitude, double radiusMeters, String includedType) {
    }

    private final GooglePlacesApiClient client;
    private final boolean coalesce;
    private final ThreadPoolExecutor executor;
    private final ConcurrentHashMap<Key, CompletableFuture<Result>> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public GapNearbySearch(
            GooglePlacesApiClient client,
            @Value("${app.gap-recommendations.coalesce.enabled:true}") boolean coalesce,
            @Value("${app.gap-recommendations.parallel.enabled:true}") boolean parallel,
            @Value("${app.gap-recommendations.parallel.max-concurrent:8}") int maxConcurrent
    ) {
        this.client = client;
        this.coalesce = coalesce;
        this.executor = parallel ? executor(Math.max(1, maxConcurrent)) : null;
    }

    /** 묶기·동시 검색 모두 끔 — 예전처럼 요청 스레드에서 차례로. */
    static GapNearbySearch sequential(GooglePlacesApiClient client) {
        return new GapNearbySearch(client, false, false, 1);
    }

    private static ThreadPoolExecutor executor(int threads) {
        AtomicInteger seq = new AtomicInteger();
        // 스레드 threads개가 상한이고 넘치는 검색은 줄에서 기다린다. 쉬면 30초 뒤 스레드를 없앤다(메모리).
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "gap-search-" + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** 동시 검색이 켜져 있으면 true — false면 {@link #start}가 요청 스레드에서 검색을 끝낸 뒤 돌아온다. */
    public boolean parallel() {
        return executor != null;
    }

    /** 검색을 시작한다(진행 중인 같은 검색이 있으면 합류). 실패도 예외가 아니라 Result.failure로 끝난다. */
    public CompletableFuture<Result> start(double latitude, double longitude, double radiusMeters, String includedType) {
        Key key = new Key(latitude, longitude, radiusMeters, includedType);
        CompletableFuture<Result> own = new CompletableFuture<>();
        if (coalesce) {
            CompletableFuture<Result> existing = inFlight.putIfAbsent(key, own);
            if (existing != null) {
                return existing.thenApply(Result::asShared);
            }
        }
        Runnable task = () -> run(key, own);
        if (executor == null) {
            task.run();
            return own;
        }
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            // 서버가 닫히는 중 — 요청 스레드에서 끝낸다.
            task.run();
        }
        return own;
    }

    private void run(Key key, CompletableFuture<Result> own) {
        long start = System.currentTimeMillis();
        Result result = null;
        Throwable fatal = null;
        try {
            result = new Result(client.searchNearby(key.latitude(), key.longitude(), key.radiusMeters(), key.includedType()),
                    null, System.currentTimeMillis() - start, false);
        } catch (RuntimeException e) {
            result = new Result(null, e, System.currentTimeMillis() - start, false);
        } catch (Error e) {
            fatal = e;
            throw e;
        } finally {
            // 결과를 넘기기 전에 지운다 — 끝난 뒤 온 같은 검색은 합류하지 않고 새로 부른다(보관 없음).
            if (coalesce) {
                inFlight.remove(key, own);
            }
            if (result != null) {
                own.complete(result);
            } else {
                own.completeExceptionally(fatal);
            }
        }
    }

    /** 새 검색을 막고 진행 중인 검색을 잠깐 기다린다. */
    @PreDestroy
    public void shutdown() {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
