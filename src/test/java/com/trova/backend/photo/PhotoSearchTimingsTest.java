package com.trova.backend.photo;

import com.trova.backend.photo.PhotoSearchTimings.Stage;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PhotoSearchTimingsTest {

    private static final long MS = 1_000_000L;

    @Test
    void 단계마다_걸린_시간과_횟수를_더한다() {
        AtomicLong clock = new AtomicLong();
        PhotoSearchTimings timings = new PhotoSearchTimings(clock::get);

        timings.time(Stage.FETCH, () -> clock.addAndGet(120 * MS));
        timings.time(Stage.FETCH, () -> clock.addAndGet(80 * MS));
        timings.time(Stage.GEMINI, () -> clock.addAndGet(3_000 * MS));

        assertThat(timings.millis(Stage.FETCH)).isEqualTo(200);
        assertThat(timings.count(Stage.FETCH)).isEqualTo(2);
        assertThat(timings.millis(Stage.GEMINI)).isEqualTo(3_000);
        assertThat(timings.count(Stage.GEMINI)).isEqualTo(1);
        assertThat(timings.count(Stage.DOWNSCALE)).isZero();
        assertThat(timings.totalMillis()).isEqualTo(3_200);
    }

    @Test
    void 작업이_예외로_끝나도_시간은_센다() {
        AtomicLong clock = new AtomicLong();
        PhotoSearchTimings timings = new PhotoSearchTimings(clock::get);

        assertThatThrownBy(() -> timings.time(Stage.IMAGE_SEARCH, () -> {
            clock.addAndGet(5_000 * MS);
            throw new IllegalStateException("카카오 시간 초과");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(timings.millis(Stage.IMAGE_SEARCH)).isEqualTo(5_000);
        assertThat(timings.count(Stage.IMAGE_SEARCH)).isEqualTo(1);
    }

    @Test
    void 시작부터_지금까지를_실행기_대기로_적을_수_있다() {
        AtomicLong clock = new AtomicLong(1_000 * MS);
        PhotoSearchTimings timings = new PhotoSearchTimings(clock::get);
        clock.addAndGet(18_800 * MS);

        timings.markQueued();

        assertThat(timings.millis(Stage.QUEUE)).isEqualTo(18_800);
        assertThat(timings.count(Stage.QUEUE)).isEqualTo(1);
    }

    @Test
    void 요약은_쓴_단계만_순서대로_보이고_여러_번이면_횟수를_붙인다() {
        AtomicLong clock = new AtomicLong();
        PhotoSearchTimings timings = new PhotoSearchTimings(clock::get);
        clock.addAndGet(5 * MS);
        timings.markQueued();
        timings.time(Stage.IMAGE_SEARCH, () -> clock.addAndGet(90 * MS));
        timings.time(Stage.FETCH, () -> clock.addAndGet(400 * MS));
        timings.time(Stage.FETCH, () -> clock.addAndGet(600 * MS));
        timings.time(Stage.GEMINI, () -> clock.addAndGet(2_980 * MS));

        assertThat(timings.summary()).isEqualTo(
                "실행기 대기 5ms · 이미지 검색 90ms · 이미지 받기 1000ms(2회) · Gemini 2980ms · 합계 4075ms");
    }
}
