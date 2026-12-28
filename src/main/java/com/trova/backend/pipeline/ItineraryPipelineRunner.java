package com.trova.backend.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.entity.SavedPlace;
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

@Component
public class ItineraryPipelineRunner {

    private static final Logger log = LoggerFactory.getLogger(ItineraryPipelineRunner.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TIMEOUT_MINUTES = 2;
    // generate_itinerary.py는 Gemini를 한 번 부르고, 형식이 틀리면 한 번 더 부른다. 시작 전에는 보통 경우인 1번을 잡는다.
    public static final int EXPECTED_GEMINI_CALLS = 1;

    private final String scriptPath;
    private final String workDirBase;
    private final String geminiApiKey;
    private final ApiCallLogService apiCallLogService;
    private final JsonPythonProcessRunner processRunner;

    @Autowired
    public ItineraryPipelineRunner(
            @Value("${app.pipeline.itinerary-script-path}") String scriptPath,
            @Value("${app.pipeline.work-dir}") String workDirBase,
            @Value("${app.pipeline.gemini-api-key}") String geminiApiKey,
            ApiCallLogService apiCallLogService
    ) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES));
    }

    ItineraryPipelineRunner(String scriptPath, String workDirBase, String geminiApiKey,
                      ApiCallLogService apiCallLogService, Duration timeout) {
        this.scriptPath = scriptPath;
        this.workDirBase = workDirBase;
        this.geminiApiKey = geminiApiKey;
        this.apiCallLogService = apiCallLogService;
        this.processRunner = new JsonPythonProcessRunner(timeout);
    }

    /** 부가 몫을 잡지 않은 실행(단위 테스트). 실제 시도 수를 상한 없이 더한다. */
    public List<ItineraryAssignment> run(List<SavedPlace> places, Long jobId) {
        return run(places, jobId, 0);
    }

    /**
     * reservedCalls: 부른 쪽이 시작 전에 부가 몫으로 잡아 둔 Gemini 호출 수(ADR 0079). 끝난 뒤 실제 시도 수와 차이를 맞춘다.
     * 일정 생성은 부가 기능이라 분석 몫으로 세지 않는다.
     */
    public List<ItineraryAssignment> run(List<SavedPlace> places, Long jobId, int reservedCalls) {
        Path workDir = Path.of(workDirBase, "itinerary-" + jobId);
        Path inputFile = workDir.resolve("places.json");

        try {
            List<Map<String, Object>> payload = places.stream()
                    .map(place -> Map.<String, Object>of(
                            "id", place.getId(),
                            "name", place.getPlaceName(),
                            "region", place.getRegion() == null ? "" : place.getRegion(),
                            "category", place.getCategory() == null ? "" : place.getCategory()
                    ))
                    .toList();
            String inputJson = MAPPER.writeValueAsString(payload);
            JsonPythonProcessRunner.Output output = processRunner.run(
                    scriptPath, geminiApiKey, inputFile, inputJson, "일정 생성", jobId);
            apiCallLogService.recordExtraFromStderr(output.stderr(), jobId, reservedCalls);
            if (output.exitCode() != 0) {
                log.error("일정 생성 {} 실행 실패(exit={}): {}", jobId, output.exitCode(), output.stderr());
                throw new PipelineException("일정 생성 실행 실패(exit=" + output.exitCode() + "): " + output.stderr());
            }
            return ItineraryPipelineOutputParser.parse(output.stdout());
        } catch (IOException error) {
            throw new PipelineException("일정 생성 입력 파일 작성 실패: " + error.getMessage(), error);
        }
    }
}
