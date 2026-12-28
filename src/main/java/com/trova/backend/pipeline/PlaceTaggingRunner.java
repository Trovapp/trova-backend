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
import java.util.Map;

/**
 * 추천엔진 후보 장소들에 Gemini로 mood/space 태그를 붙인다(요청당 최대 1회 호출).
 */
@Component
public class PlaceTaggingRunner {

    private static final Logger log = LoggerFactory.getLogger(PlaceTaggingRunner.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TIMEOUT_MINUTES = 2;
    // tag_places.py는 Gemini를 한 번 부르고, 형식이 틀리면 한 번 더 부른다. 시작 전에는 보통 경우인 1번을 잡는다.
    static final int EXPECTED_GEMINI_CALLS = 1;

    public record TagCandidate(
            Integer index, String name, String category, Double rating,
            Integer userRatingCount, String priceLevel
    ) {
    }

    private final String scriptPath;
    private final String workDirBase;
    private final String geminiApiKey;
    private final ApiCallLogService apiCallLogService;
    private final JsonPythonProcessRunner processRunner;
    // 서버 전체 Gemini 하루 몫(ADR 0079). 태깅은 부가 기능이다. null이면 확인하지 않는다(단위 테스트).
    private final GeminiDailyBudget geminiBudget;

    @Autowired
    public PlaceTaggingRunner(
            @Value("${app.pipeline.tag-places-script-path}") String scriptPath,
            @Value("${app.pipeline.work-dir}") String workDirBase,
            @Value("${app.pipeline.gemini-api-key}") String geminiApiKey,
            ApiCallLogService apiCallLogService,
            GeminiDailyBudget geminiBudget
    ) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES), geminiBudget);
    }

    public PlaceTaggingRunner(String scriptPath, String workDirBase, String geminiApiKey,
                              ApiCallLogService apiCallLogService) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES), null);
    }

    PlaceTaggingRunner(String scriptPath, String workDirBase, String geminiApiKey,
                      ApiCallLogService apiCallLogService, Duration timeout) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, timeout, null);
    }

    private PlaceTaggingRunner(String scriptPath, String workDirBase, String geminiApiKey,
                               ApiCallLogService apiCallLogService, Duration timeout, GeminiDailyBudget geminiBudget) {
        this.scriptPath = scriptPath;
        this.workDirBase = workDirBase;
        this.geminiApiKey = geminiApiKey;
        this.apiCallLogService = apiCallLogService;
        this.processRunner = new JsonPythonProcessRunner(timeout);
        this.geminiBudget = geminiBudget;
    }

    public List<PlaceTag> run(List<TagCandidate> candidates, Long requestId) {
        int reserved = geminiBudget == null ? 0 : EXPECTED_GEMINI_CALLS;
        if (geminiBudget != null && !geminiBudget.tryReserveExtra(reserved)) {
            // 시작 전에 예상 호출 수를 부가 몫으로 잡고, 끝난 뒤 실제 시도 수와 차이를 맞춘다. 태그는 보강일 뿐이라 예외 대신
            // 빈 결과로 이어 간다(추천 경로 중에는 태깅 예외를 잡지 않는 곳이 있어 던지면 500이 된다).
            log.warn("Gemini 하루 몫이 남지 않아 장소 태깅을 건너뜀: {}곳", candidates.size());
            return List.of();
        }
        Path workDir = Path.of(workDirBase, "tag-" + requestId);
        Path inputFile = workDir.resolve("candidates.json");

        try {
            List<Map<String, Object>> payload = candidates.stream()
                    .map(c -> {
                        Map<String, Object> m = new java.util.LinkedHashMap<>();
                        m.put("index", c.index());
                        m.put("name", c.name());
                        m.put("category", c.category());
                        m.put("rating", c.rating());
                        m.put("userRatingCount", c.userRatingCount());
                        m.put("priceLevel", c.priceLevel());
                        return m;
                    })
                    .toList();
            String inputJson = MAPPER.writeValueAsString(payload);
            JsonPythonProcessRunner.Output output = processRunner.run(
                    scriptPath, geminiApiKey, inputFile, inputJson, "장소 태깅", requestId);
            apiCallLogService.recordExtraFromStderr(output.stderr(), requestId, reserved);
            if (output.exitCode() != 0) {
                log.error("장소 태깅 {} 실행 실패(exit={}): {}", requestId, output.exitCode(), output.stderr());
                throw new PipelineException("장소 태깅 실행 실패(exit=" + output.exitCode() + "): " + output.stderr());
            }
            return PlaceTagOutputParser.parse(output.stdout());
        } catch (IOException error) {
            throw new PipelineException("장소 태깅 입력 파일 작성 실패: " + error.getMessage(), error);
        }
    }
}
