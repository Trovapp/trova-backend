package com.trova.backend.recommendation;

import com.trova.backend.repository.CandidateFactsJdbcRepository;
import com.trova.backend.repository.GapPlaceRow;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.DailyQuotaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 빈 시간 추천의 동시 검색·같은 검색 묶기와 하루 한도 차감(T92, ADR 0075). 실제 GapNearbySearch를 쓰고 Google만 목으로 늦춘다.
 * 몰림 여행(1일차 장소 4곳, 09~10·11~12·13~14·15~16시)처럼 빈 시간 4개(장소 사이 3 + 16시~21시 1).
 */
class GapRecommendationConcurrencyTest {

    private static final long GOOGLE_MS = 300;
    private static final Long TRIP_ID = 1L;

    private final SavedPlaceRepository savedPlaceRepository = mock(SavedPlaceRepository.class);
    private final TripPlaceRepository tripPlaceRepository = mock(TripPlaceRepository.class);
    private final GooglePlacesApiClient google = mock(GooglePlacesApiClient.class);
    private final ApiCallLogService apiCallLogService = mock(ApiCallLogService.class);
    private final DailyQuotaService quota = mock(DailyQuotaService.class);
    private final PlaceEmbeddingService placeEmbeddingService = mock(PlaceEmbeddingService.class);
    private final CountDownLatch googleHeld = new CountDownLatch(1);
    private final ExecutorService callers = Executors.newCachedThreadPool();
    private final List<GapNearbySearch> searches = new ArrayList<>();
    private final AtomicInteger googleCalls = new AtomicInteger();

    @AfterEach
    void tearDown() {
        googleHeld.countDown();
        callers.shutdownNow();
        searches.forEach(GapNearbySearch::shutdown);
    }

    private static GapPlaceRow row(Long placeId, String start, String end, double lat, double lng) {
        return new GapPlaceRow(50L, placeId, LocalTime.parse(start), LocalTime.parse(end), lat, lng, null);
    }

    private GapRecommendationService service(boolean coalesce, boolean parallel) {
        return service(new GapNearbySearch(google, coalesce, parallel, 8, 16, 8000));
    }

    private GapRecommendationService service(GapNearbySearch search) {
        searches.add(search);
        return new GapRecommendationService(savedPlaceRepository, tripPlaceRepository, google,
                mock(PlaceCatalogService.class), apiCallLogService, placeEmbeddingService,
                mock(PersonalizationService.class), quota, mock(CandidateFactsJdbcRepository.class), search);
    }

    private void fourGaps(Long userId) {
        when(tripPlaceRepository.findGapPlaceRows(TRIP_ID, userId, 1)).thenReturn(List.of(
                row(10L, "09:00", "10:00", 37.50, 127.00),
                row(11L, "11:00", "12:00", 37.51, 127.01),
                row(12L, "13:00", "14:00", 37.52, 127.02),
                row(13L, "15:00", "16:00", 37.53, 127.03)));
    }

    /** Google 근처 검색이 GOOGLE_MS 걸린다. 검색마다 그 순간까지 차감한 수가 검색 수 이상인지 본다(검색 직전 차감). */
    private AtomicBoolean slowGoogle(AtomicInteger consumed) {
        AtomicBoolean searchedBeforeCharge = new AtomicBoolean();
        when(google.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            if (consumed.get() < googleCalls.incrementAndGet()) {
                searchedBeforeCharge.set(true);
            }
            Thread.sleep(GOOGLE_MS);
            return new GooglePlacesNearbySearchResponse(List.of());
        });
        return searchedBeforeCharge;
    }

    /** 남은 한도 remaining개. 넘으면 QuotaExceededException(실제 DailyQuotaService와 같이 넘은 시도는 세지 않음). */
    private AtomicInteger quotaWithRemaining(int remaining) {
        AtomicInteger consumed = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (attempts.incrementAndGet() > remaining) {
                throw new DailyQuotaService.QuotaExceededException("오늘 장소 검색·추천을 모두 사용했어요. 내일 다시 시도해주세요.");
            }
            consumed.incrementAndGet();
            return null;
        }).when(quota).consumePlaceCall(anyLong());
        return consumed;
    }

    @Test
    void 빈_시간_4개_검색이_동시에_나가_걸린_시간이_가장_느린_1개_근처다() {
        fourGaps(1L);
        slowGoogle(quotaWithRemaining(100));
        GapRecommendationService service = service(false, true);

        long start = System.nanoTime();
        List<GapRecommendationService.Gap> gaps = service.findGaps(1L, TRIP_ID, 1).orElseThrow();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(gaps).extracting(GapRecommendationService.Gap::beforePlaceId).containsExactly(10L, 11L, 12L, 13L);
        assertThat(googleCalls.get()).isEqualTo(4);
        // 차례로면 4 × 300ms = 1,200ms 이상. 동시면 300ms 근처(테스트 기계 여유로 2배까지).
        assertThat(elapsedMs).isGreaterThanOrEqualTo(GOOGLE_MS).isLessThan(2 * GOOGLE_MS);
    }

    @Test
    void 동시_검색을_끄면_예전처럼_차례로_검색한다() {
        fourGaps(1L);
        slowGoogle(quotaWithRemaining(100));
        GapRecommendationService service = service(true, false);

        long start = System.nanoTime();
        service.findGaps(1L, TRIP_ID, 1).orElseThrow();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs).isGreaterThanOrEqualTo(4 * GOOGLE_MS);
    }

    @ParameterizedTest(name = "동시 검색 {0}")
    @ValueSource(booleans = {true, false})
    void 하루_한도_경계에서도_차감은_검색_직전에_하고_넘으면_그_앞까지만_검색하고_429로_끝난다(boolean parallel) {
        fourGaps(1L);
        AtomicInteger consumed = quotaWithRemaining(2);
        AtomicBoolean searchedBeforeCharge = slowGoogle(consumed);
        GapRecommendationService service = service(true, parallel);

        assertThatThrownBy(() -> service.findGaps(1L, TRIP_ID, 1))
                .isInstanceOf(DailyQuotaService.QuotaExceededException.class);

        // 남은 한도 2 = 검색 2번 = 차감 2번. 세 번째 차감 시도에서 멈추고 부분 응답은 없다(ADR 0057).
        assertThat(consumed.get()).isEqualTo(2);
        assertThat(googleCalls.get()).isEqualTo(2);
        assertThat(searchedBeforeCharge.get()).isFalse();
        verify(quota, times(3)).consumePlaceCall(1L);
    }

    @Test
    void 동시_검색에서도_한도를_한_번도_못_쓰면_Google을_부르지_않는다() {
        fourGaps(1L);
        slowGoogle(quotaWithRemaining(0));
        GapRecommendationService service = service(true, true);

        assertThatThrownBy(() -> service.findGaps(1L, TRIP_ID, 1))
                .isInstanceOf(DailyQuotaService.QuotaExceededException.class);
        assertThat(googleCalls.get()).isZero();
    }

    @Test
    void 같은_여행을_두_사용자가_동시에_열면_Google은_빈_시간마다_한_번이고_차감은_사용자마다_한다() throws Exception {
        fourGaps(1L);
        fourGaps(2L);
        AtomicInteger consumed = quotaWithRemaining(100);
        slowGoogle(consumed);
        GapRecommendationService service = service(true, true);
        CyclicBarrier together = new CyclicBarrier(2);

        Future<Optional<List<GapRecommendationService.Gap>>> first = callers.submit(() -> {
            together.await();
            return service.findGaps(1L, TRIP_ID, 1);
        });
        Future<Optional<List<GapRecommendationService.Gap>>> second = callers.submit(() -> {
            together.await();
            return service.findGaps(2L, TRIP_ID, 1);
        });

        assertThat(first.get(5, TimeUnit.SECONDS).orElseThrow()).hasSize(4);
        assertThat(second.get(5, TimeUnit.SECONDS).orElseThrow()).hasSize(4);
        assertThat(googleCalls.get()).isEqualTo(4);
        // 하루 한도는 Google 호출 수가 아니라 사용자 요청의 검색마다 센다(ADR 0057 의미 유지).
        assertThat(consumed.get()).isEqualTo(8);
    }

    @Test
    void 남의_검색에_합류한_결과는_Google_호출_기록을_남기지_않는다() throws Exception {
        fourGaps(1L);
        fourGaps(2L);
        slowGoogle(quotaWithRemaining(100));
        GapRecommendationService service = service(true, true);
        CyclicBarrier together = new CyclicBarrier(2);

        Future<?> first = callers.submit(() -> {
            together.await();
            return service.findGaps(1L, TRIP_ID, 1);
        });
        Future<?> second = callers.submit(() -> {
            together.await();
            return service.findGaps(2L, TRIP_ID, 1);
        });
        first.get(5, TimeUnit.SECONDS);
        second.get(5, TimeUnit.SECONDS);

        // 두 사용자 × 빈 시간 4 = 8건 중 Google은 4번. 기록도 실제 호출 수(4)만큼이다.
        assertThat(googleCalls.get()).isEqualTo(4);
        verify(apiCallLogService, times(4)).pendingSuccess(anyString(), anyString(), anyLong());
        verify(apiCallLogService, never()).recordCall(anyString(), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void 기다림_상한을_넘기면_빈_후보로_답하고_줄에_남은_검색은_취소한다() {
        fourGaps(1L);
        quotaWithRemaining(100);
        // Google 하나가 멈춰 있다(실행기 스레드 1개). 나머지 셋은 줄에서 기다린다.
        when(google.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            googleCalls.incrementAndGet();
            googleHeld.await(10, TimeUnit.SECONDS);
            return new GooglePlacesNearbySearchResponse(List.of());
        });
        GapRecommendationService service = service(new GapNearbySearch(google, true, true, 1, 16, 300));

        long start = System.nanoTime();
        List<GapRecommendationService.Gap> gaps = service.findGaps(1L, TRIP_ID, 1).orElseThrow();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        // 응답은 기다림 상한(300ms) 근처에 오고, 빈 시간마다 빈 후보다(부분 실패를 500으로 흘리지 않음).
        assertThat(elapsedMs).isLessThan(2_000);
        assertThat(gaps).hasSize(4).allSatisfy(gap -> assertThat(gap.recommendations()).isEmpty());
        // 줄에 있던 셋은 취소돼 Google을 부르지 않았다. 부르는 중이던 하나만 실패 기록을 남긴다.
        assertThat(googleCalls.get()).isEqualTo(1);
        verify(apiCallLogService, times(1)).recordCall(anyString(), anyString(), anyLong(), eq(false), any());
    }

    @Test
    void 대기열이_가득이면_넘친_빈_시간은_Google_없이_빈_후보다() {
        fourGaps(1L);
        quotaWithRemaining(100);
        when(google.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
            googleCalls.incrementAndGet();
            googleHeld.await(10, TimeUnit.SECONDS);
            return new GooglePlacesNearbySearchResponse(List.of());
        });
        // 스레드 1 + 줄 1: 빈 시간 4개 중 2개는 바로 넘친다.
        GapRecommendationService service = service(new GapNearbySearch(google, false, true, 1, 1, 300));

        List<GapRecommendationService.Gap> gaps = service.findGaps(1L, TRIP_ID, 1).orElseThrow();

        assertThat(gaps).hasSize(4).allSatisfy(gap -> assertThat(gap.recommendations()).isEmpty());
        assertThat(googleCalls.get()).isEqualTo(1);
        // 하루 한도는 검색 시도마다 그대로 차감한다(ADR 0057).
        verify(quota, times(4)).consumePlaceCall(1L);
    }

    @Test
    void 순위_중_예외가_나도_받지_않은_검색의_Google_호출_기록은_남긴다() {
        fourGaps(1L);
        slowGoogle(quotaWithRemaining(100));
        doAnswer(invocation -> {
            throw new IllegalStateException("embedding down");
        }).when(placeEmbeddingService).ensureEmbeddings(any());
        GapRecommendationService service = service(true, true);

        assertThatThrownBy(() -> service.findGaps(1L, TRIP_ID, 1)).hasMessage("embedding down");

        // 첫 빈 시간은 순위 안에서 기록했고, 나머지 셋은 정리에서 기록한다(끝났으면 결과대로, 아니면 실패로). 4번 호출에 기록 4줄.
        assertThat(googleCalls.get()).isEqualTo(4);
        verify(apiCallLogService, times(1)).storePending(any());
        verify(apiCallLogService, times(3)).recordCall(anyString(), anyString(), anyLong(), anyBoolean(), any());
    }
}
