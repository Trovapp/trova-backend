package com.trova.backend.pipeline;

import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.service.ApiCallLogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 부가 몫을 잡지 못하면 태깅·리뷰 요약이 파이썬을 띄우지 않고 건너뛰는지(ADR 0079). */
class AuxiliaryRunnerQuotaTest {

    @TempDir
    Path work;

    private final ApiCallLogService logs = mock(ApiCallLogService.class);
    private final GeminiDailyBudget budget = mock(GeminiDailyBudget.class);

    @Test
    void 태깅은_몫이_없으면_파이썬을_띄우지_않고_빈_결과로_이어_간다() throws Exception {
        when(budget.tryReserveExtra(PlaceTaggingRunner.EXPECTED_GEMINI_CALLS)).thenReturn(false);
        PlaceTaggingRunner runner = new PlaceTaggingRunner("missing.py", work.toString(), "test-key", logs, budget);

        List<PlaceTag> tags = runner.run(List.of(new PlaceTaggingRunner.TagCandidate(0, "카페", "cafe", 4.5, 10, null)), 1L);

        assertThat(tags).isEmpty();
        verify(budget).tryReserveExtra(1);
        verifyNoInteractions(logs);
        try (Stream<Path> entries = Files.list(work)) {
            assertThat(entries).isEmpty();
        }
    }

    @Test
    void 리뷰_요약은_몫이_없으면_파이썬을_띄우지_않고_요약_실패와_같은_길로_끝난다() throws Exception {
        when(budget.tryReserveExtra(ReviewSummaryRunner.EXPECTED_GEMINI_CALLS)).thenReturn(false);
        ReviewSummaryRunner runner = new ReviewSummaryRunner("missing.py", work.toString(), "test-key", logs, budget);

        assertThatThrownBy(() -> runner.run(List.of("좋아요"), 2L))
                .isInstanceOf(PipelineException.class)
                .hasMessageContaining("Gemini 하루 몫");
        verifyNoInteractions(logs);
        try (Stream<Path> entries = Files.list(work)) {
            assertThat(entries).isEmpty();
        }
    }
}
