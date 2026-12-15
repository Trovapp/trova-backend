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

/** 빈 시간 근처 검색의 같은 검색 묶기(진행 중 공유, 보관 없음)와 동시 검색(T92). */
class GapNearbySearchTest {

    private final GooglePlacesApiClient client = mock(GooglePlacesApiClient.class);
    private final ExecutorService callers = Executors.newCachedThreadPool();
    private final List<GapNearbySearch> searches = new ArrayList<>();

    @AfterEach
    void tearDown() {
        callers.shutdownNow();
        searches.forEach(GapNearbySearch::shutdown);
    }

    private GapNearbySearch search(boolean coalesce, boolean parallel) {
        GapNearbySearch search = new GapNearbySearch(client, coalesce, parallel, 8);
        searches.add(search);
        return search;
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

        Future<GapNearbySearch.Result> leader = callers.submit(() -> search.start(37.5, 127.0, 1500, null).get());
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        List<CompletableFuture<GapNearbySearch.Result>> joined = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            joined.add(search.start(37.5, 127.0, 1500, null));
        }
        release.countDown();

        assertThat(leader.get(5, TimeUnit.SECONDS).response()).isSameAs(response);
        assertThat(leader.get().shared()).isFalse();
        for (CompletableFuture<GapNearbySearch.Result> future : joined) {
            GapNearbySearch.Result result = future.get(5, TimeUnit.SECONDS);
            assertThat(result.response()).isSameAs(response);
            // 합류한 쪽은 Google을 부르지 않았다 — 호출 기록을 남기지 않게 표시한다.
            assertThat(result.shared()).isTrue();
        }
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void 끝난_검색은_보관하지_않아_다음_같은_검색은_다시_부른다() throws Exception {
        when(client.searchNearby(anyDouble(), anyDouble(), anyDouble(), any()))
                .thenReturn(new GooglePlacesNearbySearchResponse(List.of()));
        GapNearbySearch search = search(true, true);

        search.start(37.5, 127.0, 1500, null).get(5, TimeUnit.SECONDS);
        GapNearbySearch.Result second = search.start(37.5, 127.0, 1500, null).get(5, TimeUnit.SECONDS);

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
                search.start(37.5, 127.0, 1500, null),
                search.start(37.5, 127.0, 1500, "restaurant"),
                search.start(37.5000001, 127.0, 1500, null));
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
            futures.add(search.start(37.5, 127.0, 1500, null));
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

        CompletableFuture<GapNearbySearch.Result> leader = search.start(37.5, 127.0, 1500, null);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<GapNearbySearch.Result> joined = search.start(37.5, 127.0, 1500, null);
        release.countDown();

        assertThat(leader.get(5, TimeUnit.SECONDS).failure()).hasMessage("google down");
        assertThat(joined.get(5, TimeUnit.SECONDS).failure()).hasMessage("google down");
        assertThat(joined.get().shared()).isTrue();
        assertThat(search.start(37.5, 127.0, 1500, null).get(5, TimeUnit.SECONDS).failure()).isNull();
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
        GapNearbySearch search = new GapNearbySearch(client, false, true, 2);
        searches.add(search);

        List<CompletableFuture<GapNearbySearch.Result>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            futures.add(search.start(37.5 + i, 127.0, 1500, null));
        }
        for (CompletableFuture<GapNearbySearch.Result> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }
        assertThat(peak.get()).isEqualTo(2);
    }
}
