package com.trova.backend.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.service.ApiCallLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** 장소 리뷰 텍스트 목록을 Gemini로 2~3문장 요약한다(요청당 1회 호출, 리뷰당 별도 호출 아님). */
@Component
public class ReviewSummaryRunner {

    private static final Logger log = LoggerFactory.getLogger(ReviewSummaryRunner.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TIMEOUT_MINUTES = 2;
    // summarize_reviews.py는 Gemini를 한 번 부르고, 형식이 틀리면 한 번 더 부른다. 시작 전에는 보통 경우인 1번을 잡는다.
    static final int EXPECTED_GEMINI_CALLS = 1;

    private final String scriptPath;
    private final String workDirBase;
    private final String geminiApiKey;
    private final ApiCallLogService apiCallLogService;
    private final JsonPythonProcessRunner processRunner;

    // 서버 전체 Gemini 하루 몫(ADR 0079). 리뷰 요약은 부가 기능이다. null이면 확인하지 않는다(단위 테스트).
    private final GeminiDailyBudget geminiBudget;

    @Autowired
    public ReviewSummaryRunner(
            @Value("${app.pipeline.summarize-reviews-script-path}") String scriptPath,
            @Value("${app.pipeline.work-dir}") String workDirBase,
            @Value("${app.pipeline.gemini-api-key}") String geminiApiKey,
            ApiCallLogService apiCallLogService,
            GeminiDailyBudget geminiBudget
    ) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES), geminiBudget);
    }

    public ReviewSummaryRunner(String scriptPath, String workDirBase, String geminiApiKey,
                               ApiCallLogService apiCallLogService) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES), null);
    }

    ReviewSummaryRunner(String scriptPath, String workDirBase, String geminiApiKey,
                      ApiCallLogService apiCallLogService, Duration timeout) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, timeout, null);
    }

    private ReviewSummaryRunner(String scriptPath, String workDirBase, String geminiApiKey,
                                ApiCallLogService apiCallLogService, Duration timeout, GeminiDailyBudget geminiBudget) {
        this.scriptPath = scriptPath;
        this.workDirBase = workDirBase;
        this.geminiApiKey = geminiApiKey;
        this.apiCallLogService = apiCallLogService;
        this.processRunner = new JsonPythonProcessRunner(timeout);
        this.geminiBudget = geminiBudget;
    }

    public ReviewSummary run(List<String> reviewTexts, Long requestId) {
        int reserved = geminiBudget == null ? 0 : EXPECTED_GEMINI_CALLS;
        if (geminiBudget != null && !geminiBudget.tryReserveExtra(reserved)) {
            // 요약 실패와 같은 길로 끝난다. 시작 전에 예상 호출 수를 잡고 끝난 뒤 실제 시도 수와 차이를 맞춘다.
            throw new PipelineException("리뷰 요약 건너뜀: Gemini 하루 몫 소진");
        }
        Path workDir = Path.of(workDirBase, "review-summary-" + requestId);
        Path inputFile = workDir.resolve("reviews.json");

        try {
            String inputJson = MAPPER.writeValueAsString(reviewTexts);
            JsonPythonProcessRunner.Output output = processRunner.run(
                    scriptPath, geminiApiKey, inputFile, inputJson, "리뷰 요약", requestId);
            apiCallLogService.recordExtraFromStderr(output.stderr(), requestId, reserved);
            if (output.exitCode() != 0) {
                log.error("리뷰 요약 {} 실행 실패(exit={}): {}", requestId, output.exitCode(), output.stderr());
                throw new PipelineException("리뷰 요약 실행 실패(exit=" + output.exitCode() + "): " + output.stderr());
            }
            return ReviewSummaryOutputParser.parse(output.stdout());
        } catch (IOException error) {
            throw new PipelineException("리뷰 요약 입력 파일 작성 실패: " + error.getMessage(), error);
        }
    }
}
