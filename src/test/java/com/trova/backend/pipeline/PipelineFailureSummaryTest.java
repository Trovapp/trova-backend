package com.trova.backend.pipeline;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 실패 문구는 stderr 첫 줄(진행 안내)이 아니라 실제 오류 줄을 가리켜야 한다(앱 실측 95번, #625). */
class PipelineFailureSummaryTest {

    @Test
    void 진행_안내가_아니라_마지막_오류_줄을_쓴다() {
        String stderr = """
                [pipeline] 인스타그램 받는 중(영상 + 게시물 정보): https://www.instagram.com/reel/x/
                [extract_places] Gemini 503 — 5초 대기 후 재시도 (2/5)
                TROVA_API_LOG:{"provider":"gemini","success":false}
                Gemini API 요청이 5번 시도 후 실패: {"error":{"code":503,"status":"UNAVAILABLE"}}
                """;

        assertThat(PipelineRunner.failureSummary(stderr))
                .isEqualTo("Gemini API 요청이 5번 시도 후 실패: {\"error\":{\"code\":503,\"status\":\"UNAVAILABLE\"}}");
    }

    @Test
    void 기계용_표식_줄은_건너뛴다() {
        String stderr = """
                [pipeline] 제목: 순천 호떡
                NOT_PLACE_CONTENT 장소를 소개하는 콘텐츠가 아님 (후보 0개)
                TROVA_PROGRESS:{"title":"순천 호떡"}
                TROVA_EXTRACTION_TRACE:{"stage":"collect"}
                TROVA_API_LOG:{"provider":"gemini"}

                """;

        assertThat(PipelineRunner.failureSummary(stderr))
                .isEqualTo("NOT_PLACE_CONTENT 장소를 소개하는 콘텐츠가 아님 (후보 0개)");
    }

    @Test
    void 서버가_알아보는_표식이_앞줄에만_있으면_그_줄을_쓴다() {
        // 표식으로 실패 종류(하루 한도 등)를 고르므로, 표식 줄이 요약에서 빠지면 안 된다.
        String stderr = """
                GEMINI_DAILY_QUOTA_EXCEEDED Gemini 하루 한도 소진: {...}
                [pipeline] 작업 폴더 정리
                """;

        assertThat(PipelineRunner.failureSummary(stderr))
                .startsWith(PipelineRunner.DAILY_QUOTA_MARKER);
    }

    @Test
    void 파이썬_예외면_마지막_예외_줄을_쓴다() {
        String stderr = """
                [pipeline] Gemini 호출(유튜브 링크 직접)
                Traceback (most recent call last):
                  File "run_pipeline.py", line 10, in <module>
                ValueError: 잘못된 값
                """;

        assertThat(PipelineRunner.failureSummary(stderr)).isEqualTo("ValueError: 잘못된 값");
    }

    @Test
    void 내용이_없으면_빈_문자열이다() {
        assertThat(PipelineRunner.failureSummary("")).isEmpty();
        assertThat(PipelineRunner.failureSummary(null)).isEmpty();
    }
}
