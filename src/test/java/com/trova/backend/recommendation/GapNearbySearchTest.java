package com.trova.backend.recommendation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 빈 시간 근처 검색의 같은 검색 묶기(진행 중 공유, 보관 없음)와 동시 검색, 상한 있는 대기열·취소(T92). */
class GapNearbySearchTest {

    private final GooglePlacesApiClient client = mock(GooglePlacesApiClient.class);
    private final ExecutorService callers = Executors.newCachedThreadPool();
    private final List<GapNearbySearch> searches = new ArrayList<>();
    private final CountDownLatch teardownRelease = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        teardownRelease.countDown();
        callers.shutdownNow();
        searches.forEach(GapNearbySearch::shutdown);
    }

    private GapNearbySearch search(boolean coalesce, boolean parallel) {
        return search(coalesce, parallel, 8, 16);
    }

    private GapNearbySearch search(boolean coalesce, boolean parallel, int maxConcurrent, int maxQueue) {
        GapNearbySearch search = new GapNearbySearch(client, coalesce, parallel, maxConcurrent, maxQueue, 8000);
        searches.add(search);
        return search;
    }

    private CompletableFuture<GapNearbySearch.Result> start(GapNearbySearch search, double latitude, String type) {
        return search.start(latitude, 127.0, 1500, type).future();
    }

    /** Google 응답을 release가 풀릴 때까지 붙잡는다. 부른 수를 센다. */
    private AtomicInteger blockingGoogle(CountDownLatch entered, CountDownLatch release,
                                         GooglePlacesNearbySearchResponse response) {
        AtomicInteger calls = new AtomicInteger();
        when(client.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            calls.incrementAndGet();
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return response;
        });
        return calls;
    }

    @Test
    void 같은_검색이_진행_중이면_동시_N건이_구글을_한_번만_부르고_같은_결과를_받는다() throws Exception {
        GooglePlacesNearbySearchResponse response = new GooglePlacesNearbySearchResponse(List.of());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = blockingGoogle(entered, release, response);
        GapNearbySearch search = search(true, false);

        Future<GapNearbySearch.Result> leader = callers.submit(() -> start(search, 37.5, null).get());
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        List<CompletableFuture<GapNearbySearch.Result>> joined = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            joined.add(start(search, 37.5, null));
        }
        release.countDown();

        assertThat(leader.get(5, TimeUnit.SECONDS).response()).isSameAs(response);
        assertThat(leader.get().shared()).isFalse();
        for (CompletableFuture<GapNearbySearch.Result> future : joined) {
            GapNearbySearch.Result result = future.get(5, TimeUnit.SECONDS);
            assertThat(result.response()).isSameAs(response);
            // 합류한 쪽은 Google을 부르지 않았다. 호출 기록을 남기지 않게 표시한다.
            assertThat(result.shared()).isTrue();
        }
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void 끝난_검색은_보관하지_않아_다음_같은_검색은_다시_부른다() throws Exception {
        when(client.searchNearby(anyDouble(), anyDouble(), anyDouble(), any()))
                .thenReturn(new GooglePlacesNearbySearchResponse(List.of()));
        GapNearbySearch search = search(true, true);

        start(search, 37.5, null).get(5, TimeUnit.SECONDS);
        GapNearbySearch.Result second = start(search, 37.5, null).get(5, TimeUnit.SECONDS);

        assertThat(second.shared()).isFalse();
        verify(client, times(2)).searchNearby(37.5, 127.0, 1500, null);
    }

    @Test
    void 좌표나_종류가_다르면_묶지_않는다() throws Exception {
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = blockingGoogle(entered, release, new GooglePlacesNearbySearchResponse(List.of()));
        GapNearbySearch search = search(true, true);

        List<CompletableFuture<GapNearbySearch.Result>> futures = List.of(
                start(search, 37.5, null),
                start(search, 37.5, "restaurant"),
                start(search, 37.5000001, null));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        release.countDown();

        for (CompletableFuture<GapNearbySearch.Result> future : futures) {
            assertThat(future.get(5, TimeUnit.SECONDS).shared()).isFalse();
        }
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void 묶기를_끄면_같은_검색도_각자_부른다() throws Exception {
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = blockingGoogle(entered, release, new GooglePlacesNearbySearchResponse(List.of()));
        GapNearbySearch search = search(false, true);

        List<CompletableFuture<GapNearbySearch.Result>> futures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            futures.add(start(search, 37.5, null));
        }
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        release.countDown();
        for (CompletableFuture<GapNearbySearch.Result> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void 진행_중인_검색이_실패하면_합류한_쪽도_같은_실패를_받고_다음은_새로_부른다() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(client.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                throw new IllegalStateException("google down");
            }
            return new GooglePlacesNearbySearchResponse(List.of());
        });
        GapNearbySearch search = search(true, true);

        CompletableFuture<GapNearbySearch.Result> leader = start(search, 37.5, null);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<GapNearbySearch.Result> joined = start(search, 37.5, null);
        release.countDown();

        assertThat(leader.get(5, TimeUnit.SECONDS).failure()).hasMessage("google down");
        assertThat(joined.get(5, TimeUnit.SECONDS).failure()).hasMessage("google down");
        assertThat(joined.get().shared()).isTrue();
        assertThat(start(search, 37.5, null).get(5, TimeUnit.SECONDS).failure()).isNull();
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void 동시_검색의_동시_수는_상한을_넘지_않는다() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        when(client.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(50);
            running.decrementAndGet();
            return new GooglePlacesNearbySearchResponse(List.of());
        });
        GapNearbySearch search = search(false, true, 2, 16);

        List<CompletableFuture<GapNearbySearch.Result>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            futures.add(start(search, 37.5 + i, null));
        }
        for (CompletableFuture<GapNearbySearch.Result> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }
        assertThat(peak.get()).isEqualTo(2);
    }

    @Test
    void 대기열이_가득_차면_Google을_부르지_않고_바로_빈_후보용_실패로_끝난다() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger calls = blockingGoogle(entered, teardownRelease, new GooglePlacesNearbySearchResponse(List.of()));
        // 스레드 1개가 붙잡혀 있고 줄은 2개까지.
        GapNearbySearch search = search(false, true, 1, 2);
        start(search, 37.0, null);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        start(search, 37.1, null);
        start(search, 37.2, null);

        GapNearbySearch.Result overflow = start(search, 37.3, null).get(1, TimeUnit.SECONDS);

        assertThat(overflow.failure()).isInstanceOf(GapNearbySearch.NotSearchedException.class);
        assertThat(overflow.response()).isNull();
        // Google을 부르지 않았으므로 호출 기록 대상이 아니다.
        assertThat(overflow.shared()).isTrue();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void 기다리는_요청이_모두_취소하면_줄에_있던_검색은_Google을_부르지_않는다() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = blockingGoogle(entered, release, new GooglePlacesNearbySearchResponse(List.of()));
        GapNearbySearch search = search(true, true, 1, 16);
        GapNearbySearch.Search running = search.start(37.0, 127.0, 1500, null);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        GapNearbySearch.Search queued = search.start(37.1, 127.0, 1500, null);
        GapNearbySearch.Search joined = search.start(37.1, 127.0, 1500, null);
        // 한 명이 떠나도 합류한 사람이 남아 있으면 취소하지 않는다.
        assertThat(queued.cancel()).isFalse();
        assertThat(joined.cancel()).isTrue();
        // 이미 부르는 중인 검색은 멈추지 않는다(false). 끝까지 돌고 결과를 낸다.
        assertThat(running.cancel()).isFalse();
        release.countDown();

        assertThat(running.future().get(5, TimeUnit.SECONDS).failure()).isNull();
        GapNearbySearch.Result cancelled = queued.future().get(5, TimeUnit.SECONDS);
        assertThat(cancelled.failure()).isInstanceOf(GapNearbySearch.NotSearchedException.class);
        assertThat(cancelled.shared()).isTrue();
        // 줄에서 빠졌다. 다음 검색이 기다리지 않고 바로 돈다.
        assertThat(start(search, 37.2, null).get(5, TimeUnit.SECONDS).failure()).isNull();
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void 취소된_검색에는_새로_합류하지_않고_새로_부른다() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = blockingGoogle(entered, release, new GooglePlacesNearbySearchResponse(List.of()));
        GapNearbySearch search = search(true, true, 1, 16);
        search.start(37.0, 127.0, 1500, null);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(search.start(37.1, 127.0, 1500, null).cancel()).isTrue();
        GapNearbySearch.Search again = search.start(37.1, 127.0, 1500, null);
        release.countDown();

        assertThat(again.shared()).isFalse();
        assertThat(again.future().get(5, TimeUnit.SECONDS).failure()).isNull();
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void 서버가_닫히며_버린_검색도_기다리는_쪽이_멈추지_않게_끝난다() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch never = new CountDownLatch(1);
        when(client.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            entered.countDown();
            // 종료 대기(5초)를 넘겨 shutdownNow가 줄의 검색을 버리게 한다. 끊기면 빠져나온다.
            try {
                never.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new GooglePlacesNearbySearchResponse(List.of());
        });
        GapNearbySearch search = new GapNearbySearch(client, false, true, 1, 16, 8000);
        start(search, 37.0, null);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<GapNearbySearch.Result> queued = start(search, 37.1, null);

        search.shutdown();

        GapNearbySearch.Result dropped = queued.get(1, TimeUnit.SECONDS);
        assertThat(dropped.failure()).isInstanceOf(GapNearbySearch.NotSearchedException.class);
        // 닫힌 뒤 새 검색도 요청 스레드에서 대신 부르지 않고 바로 끝난다.
        assertThat(start(search, 37.2, null).get(1, TimeUnit.SECONDS).failure())
                .isInstanceOf(GapNearbySearch.NotSearchedException.class);
    }
}
