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

    // 분석 품질 지표(T89): 실패 문구 한 줄로는 Gemini 오류(여러 줄 JSON의 마지막 줄 "}")와 받기 실패를 나눌 수 없어 stderr 전체로 본다.
    @Test
    void 마지막_Gemini_호출이_실패했으면_Gemini_실패다() {
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":false,"attempts":5}
                Gemini API 요청이 5번 시도 후 실패: {
                  "error": {"code": 429}
                }
                """;

        assertThat(PipelineRunner.failureSource(stderr)).isEqualTo(PipelineException.Source.GEMINI);
    }

    @Test
    void Gemini가_한_번_실패했어도_나중_호출이_성공했으면_Gemini_실패가_아니다() {
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":false}
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":true}
                Traceback (most recent call last):
                KeyError: 'x'
                """;

        assertThat(PipelineRunner.failureSource(stderr)).isEqualTo(PipelineException.Source.OTHER);
    }

    @Test
    void 응답_형식_복구까지_실패해도_Gemini_실패다() {
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.filter","success":true}
                self-repair 재질의 이후에도 실패: 장소 이름은 비어 있지 않은 문자열이어야 합니다
                """;

        assertThat(PipelineRunner.failureSource(stderr)).isEqualTo(PipelineException.Source.GEMINI);
    }

    @Test
    void 영상_받기_실패는_앞선_Gemini_실패보다_먼저_본다() {
        // 유튜브 링크를 Gemini가 못 봐서(403) 내려받기로 바꿨는데 내려받기도 실패한 경우.
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":false}
                [pipeline] Gemini가 영상에 접근하지 못함 — 다운로드 방식으로 다시 시도: Gemini API error 403
                yt-dlp 다운로드 실패:
                ERROR: [youtube] x: Sign in to confirm you're not a bot
                """;

        assertThat(PipelineRunner.failureSource(stderr)).isEqualTo(PipelineException.Source.DOWNLOAD);
    }

    @Test
    void 유튜브_직접_입력_403으로_내려받기로_넘어간_뒤_ffmpeg가_실패하면_그_밖의_실패다() {
        // 앞의 403은 내려받기로 넘어가며 처리됐다. 그 뒤 Gemini가 아닌 단계에서 실패했으니 Gemini 실패가 아니다.
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":false}
                [pipeline] Gemini가 영상에 접근하지 못함 — 다운로드 방식으로 다시 시도: Gemini API error 403
                ffmpeg 오디오 추출 실패: exit 1
                """;

        assertThat(PipelineRunner.failureSource(stderr)).isEqualTo(PipelineException.Source.OTHER);
    }

    @Test
    void 내려받기로_넘어간_뒤_Gemini_호출이_실패하면_Gemini_실패다() {
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":false}
                [pipeline] Gemini가 영상에 접근하지 못함 — 다운로드 방식으로 다시 시도: Gemini API error 400
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","success":false,"attempts":5}
                Gemini API 요청이 5번 시도 후 실패: {
                }
                """;

        assertThat(PipelineRunner.failureSource(stderr)).isEqualTo(PipelineException.Source.GEMINI);
    }

    @Test
    void 근거가_없으면_그_밖의_실패다() {
        assertThat(PipelineRunner.failureSource("TROVA_API_LOG:{깨진 줄\nffmpeg 오디오 추출 실패: x")).isEqualTo(PipelineException.Source.OTHER);
        assertThat(PipelineRunner.failureSource(null)).isEqualTo(PipelineException.Source.OTHER);
        assertThat(new PipelineException("x").source()).isEqualTo(PipelineException.Source.OTHER);
    }
}
