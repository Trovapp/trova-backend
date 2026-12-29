package com.trova.backend.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.service.ApiCallLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Component
public class PipelineRunner {

    private static final Logger log = LoggerFactory.getLogger(PipelineRunner.class);

    private static final long TIMEOUT_MINUTES = 5;
    /** 파이프라인(extract_places.py)이 Gemini 하루 한도 소진 때 남기는 표식(#63) — 두 곳의 문자열이 같아야 한다. */
    public static final String DAILY_QUOTA_MARKER = "GEMINI_DAILY_QUOTA_EXCEEDED";
    /** 파이프라인(run_pipeline.py)이 인스타그램 속도 제한(429) 때 남기는 표식(#65). */
    public static final String SOURCE_RATE_LIMIT_MARKER = "SOURCE_RATE_LIMITED";
    // 인스타 게시물에서 영상도 사진도 받지 못함(#196) — run_pipeline.py NO_MEDIA_MARKER와 같아야 한다.
    public static final String NO_MEDIA_MARKER = "NO_MEDIA";
    // 장소를 소개하지 않는 콘텐츠(#206) — extract_places.py NOT_PLACE_CONTENT_MARKER와 같아야 한다.
    public static final String NOT_PLACE_CONTENT_MARKER = "NOT_PLACE_CONTENT";
    // 비공개·삭제·로그인 필요라 다시 해도 받을 수 없는 게시물·영상(#257) — run_pipeline.py SOURCE_UNAVAILABLE_MARKER와 같아야 한다.
    public static final String SOURCE_UNAVAILABLE_MARKER = "SOURCE_UNAVAILABLE";
    private static final long PROGRESS_POLL_MILLIS = 500;
    /** run_pipeline.py YOUTUBE_URL과 같은 기준 — 유튜브는 Gemini가 링크를 직접 보고, 나머지(인스타그램)는 서버가 내려받는다. */
    private static final Pattern YOUTUBE_URL = Pattern.compile("^https?://(?:www\\.|m\\.)?(?:youtube\\.com|youtu\\.be)/",
            Pattern.CASE_INSENSITIVE);

    private final String scriptPath;
    private final String workDirBase;
    private final String geminiApiKey;
    private final ApiCallLogService apiCallLogService;
    private final Duration processTimeout;
    // 분석 파이썬의 CPU 우선순위(#345). 기본 0(끔) — 운영 측정에서 효과가 없었다(#347). yt-dlp·ffmpeg는 우선순위를 물려받는다.
    private final int niceLevel;
    // 서버가 영상을 내려받아 프레임을 뽑는 분석(인스타그램)의 동시 실행 수(#345). null이면 제한 없음.
    private final Semaphore downloadSlots;

    @Autowired
    public PipelineRunner(
            @Value("${app.pipeline.script-path}") String scriptPath,
            @Value("${app.pipeline.work-dir}") String workDirBase,
            @Value("${app.pipeline.gemini-api-key}") String geminiApiKey,
            ApiCallLogService apiCallLogService,
            @Value("${app.pipeline.nice:0}") int niceLevel,
            @Value("${app.pipeline.download-concurrency:1}") int downloadConcurrency
    ) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES),
                niceLevel, downloadConcurrency);
    }

    public PipelineRunner(String scriptPath, String workDirBase, String geminiApiKey, ApiCallLogService apiCallLogService) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, Duration.ofMinutes(TIMEOUT_MINUTES));
    }

    PipelineRunner(String scriptPath, String workDirBase, String geminiApiKey,
                   ApiCallLogService apiCallLogService, Duration processTimeout) {
        this(scriptPath, workDirBase, geminiApiKey, apiCallLogService, processTimeout, 0, 0);
    }

    PipelineRunner(String scriptPath, String workDirBase, String geminiApiKey,
                   ApiCallLogService apiCallLogService, Duration processTimeout,
                   int niceLevel, int downloadConcurrency) {
        if (processTimeout.isNegative() || processTimeout.isZero()) {
            throw new IllegalArgumentException("process timeout must be positive");
        }
        if (niceLevel < 0 || niceLevel > 19) {
            throw new IllegalArgumentException("nice level must be 0..19");
        }
        this.scriptPath = scriptPath;
        this.workDirBase = workDirBase;
        this.geminiApiKey = geminiApiKey;
        this.apiCallLogService = apiCallLogService;
        this.processTimeout = processTimeout;
        this.niceLevel = niceLevel;
        this.downloadSlots = downloadConcurrency > 0 ? new Semaphore(downloadConcurrency, true) : null;
    }

    /** 파이썬 실행 명령. niceLevel이 0보다 크면 nice로 감싼다(리눅스·macOS 모두 /usr/bin/nice). */
    static List<String> command(int niceLevel, String scriptPath, String url, String workDir) {
        List<String> command = new ArrayList<>();
        if (niceLevel > 0) {
            command.add("nice");
            command.add("-n");
            command.add(String.valueOf(niceLevel));
        }
        command.add("python3");
        command.add(scriptPath);
        command.add(url);
        command.add(workDir);
        return command;
    }

    static boolean needsDownload(String url) {
        return !YOUTUBE_URL.matcher(url).find();
    }

    public PipelineOutput run(String url, Long jobId) {
        return run(url, jobId, progress -> { });
    }

    /** onProgress: 실행 중 파이프라인이 알려준 제목·찾은 장소 이름(#51). 이 메서드를 부른 스레드에서 호출된다. */
    public PipelineOutput run(String url, Long jobId, Consumer<PipelineProgress> onProgress) {
        Semaphore slots = downloadSlots != null && needsDownload(url) ? downloadSlots : null;
        if (slots == null) {
            return runProcess(url, jobId, onProgress);
        }
        long waitStartedAt = System.nanoTime();
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PipelineException("내려받기 분석 차례를 기다리다 인터럽트: " + jobId, e);
        }
        try {
            long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStartedAt);
            if (waitedMs >= 1000) {
                log.info("ProcessingJob {} 내려받기 분석 차례 대기 {}ms", jobId, waitedMs);
            }
            // 실행 시간 제한은 차례를 받은 뒤부터 센다.
            return runProcess(url, jobId, onProgress);
        } finally {
            slots.release();
        }
    }

    private PipelineOutput runProcess(String url, Long jobId, Consumer<PipelineProgress> onProgress) {
        Path workDir = Path.of(workDirBase, "job-" + jobId);
        ProcessBuilder builder = new ProcessBuilder(command(niceLevel, scriptPath, url, workDir.toString()));
        builder.environment().put("GEMINI_API_KEY", geminiApiKey);

        File stderrFile = null;
        File stdoutFile = null;
        Process process = null;
        Map<Long, ProcessHandle> descendants = new LinkedHashMap<>();
        boolean terminationAttempted = false;
        boolean terminationConfirmed = false;
        boolean callsRecorded = false;
        try {
            stderrFile = Files.createTempFile("trova-pipeline-", ".stderr").toFile();
            // stderr는 파이프 대신 임시 파일로 보낸다.
            // (redirectErrorStream(true)를 쓰면 stdout의 JSON이 오염되므로 사용하지 않는다)
            builder.redirectError(stderrFile);

            // 최종 JSON은 파일로 받는다. 자식이 stdout을 상속해도 reader 스레드가 남지 않는다.
            stdoutFile = Files.createTempFile("trova-pipeline-stdout-", ".json").toFile();
            builder.redirectOutput(stdoutFile);
            long processStartedAt = System.nanoTime();
            process = builder.start();

            // 끝날 때까지 기다리면서 0.5초마다 stderr에 새로 찍힌 진행 표식을 읽는다.
            StderrProgressTail tail = new StderrProgressTail(stderrFile.toPath(), onProgress);
            long deadline = System.nanoTime() + processTimeout.toNanos();
            boolean finished = false;
            while (!finished && System.nanoTime() < deadline) {
                captureDescendants(process, descendants);
                finished = process.waitFor(PROGRESS_POLL_MILLIS, TimeUnit.MILLISECONDS);
                tail.poll();
            }
            if (!finished) {
                log.error("ProcessingJob {} 파이프라인 실행 시간 초과({}ms): {}", jobId, processTimeout.toMillis(), url);
                throw new PipelineException("파이프라인 실행 시간 초과: " + url, PipelineException.Source.TIMEOUT);
            }
            // 프로세스 시작~끝난 것을 확인한 때까지(#311). waitFor는 끝나면 바로 돌아오고, 그 뒤 진행 표식 읽기만 조금 더해진다.
            // Python이 잰 workerWallMs와의 차이가 인터프리터 시작·모듈 읽기·종료 비용이다.
            long processWallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - processStartedAt);

            terminationAttempted = true;
            terminationConfirmed = terminateOwnedProcesses(process, descendants, jobId);
            if (!terminationConfirmed) {
                throw new PipelineException("파이프라인 프로세스 종료를 확인하지 못했습니다: " + jobId);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("프로세스 정리 중 인터럽트");
            }
            String stderrContent = readStderr(stderrFile);
            callsRecorded = true;
            apiCallLogService.recordFromStderr(stderrContent, jobId);

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                log.error("ProcessingJob {} 파이프라인 실행 실패(exit={}): {}", jobId, exitCode, stderrContent);
                throw new PipelineException("파이프라인 실행 실패(exit=" + exitCode + "): " + failureSummary(stderrContent),
                        failureSource(stderrContent));
            }

            return PipelineOutputParser.parse(Files.readString(stdoutFile.toPath(), StandardCharsets.UTF_8))
                    .withProcessWallMs(processWallMs);
        } catch (IOException e) {
            throw new PipelineException("파이프라인 실행/출력 처리 실패: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PipelineException("파이프라인 실행 중 인터럽트: " + e.getMessage(), e);
        } finally {
            // 인터럽트/콜백 오류/시간 초과에도 프로세스 종료를 먼저 확인한 뒤 파일을 지운다.
            if (!terminationAttempted) {
                terminationConfirmed = terminateOwnedProcesses(process, descendants, jobId);
            }
            if (terminationConfirmed) {
                if (!callsRecorded && stderrFile != null) {
                    // 시간 초과·인터럽트로 끝나도 이미 보낸 Gemini 시도는 구글 하루 한도를 썼다. 지우기 전에 기록과 하루 몫에 더한다(ADR 0079).
                    recordCallsQuietly(stderrFile, jobId);
                }
                deleteTemporaryFile(stderrFile);
                deleteTemporaryFile(stdoutFile);
                deleteWorkDir(workDir, jobId);
            } else {
                log.error("ProcessingJob {} 프로세스 종료 미확인 — 파일 보존: workDir={}, stdout={}, stderr={}",
                        jobId, workDir, stdoutFile, stderrFile);
            }
        }
    }

    // 진행·호출 기록처럼 기계가 읽는 stderr 줄 — 실패 이유가 아니다.
    private static final List<String> MACHINE_LINE_PREFIXES =
            List.of("TROVA_API_LOG:", "TROVA_PROGRESS:", "TROVA_EXTRACTION_TRACE:");
    private static final List<String> FAILURE_MARKERS = List.of(DAILY_QUOTA_MARKER, SOURCE_RATE_LIMIT_MARKER,
            NO_MEDIA_MARKER, NOT_PLACE_CONTENT_MARKER, SOURCE_UNAVAILABLE_MARKER);

    /**
     * 실패 문구로 쓸 stderr 한 줄(#625). 예전에는 stderr 전체를 붙여 로그·화면에 첫 줄("인스타그램 받는 중…")이 보였다(앱 실측 95번).
     * 서버가 실패 종류를 고르는 표식 줄이 있으면 그 줄을, 없으면 기계용 줄을 뺀 마지막 줄(파이썬이 끝나며 남긴 오류)을 쓴다.
     * stderr 전체는 실패 로그에 그대로 남는다.
     */
    static String failureSummary(String stderr) {
        if (stderr == null) {
            return "";
        }
        String lastLine = "";
        String[] lines = stderr.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (line.isEmpty() || MACHINE_LINE_PREFIXES.stream().anyMatch(line::startsWith)) {
                continue;
            }
            if (FAILURE_MARKERS.stream().anyMatch(line::contains)) {
                return line;
            }
            if (lastLine.isEmpty()) {
                lastLine = line;
            }
        }
        return lastLine;
    }

    // run_pipeline.py·download.py가 영상을 받지 못하고 끝낼 때의 문구 — 오류 줄이 여러 줄이라 실패 문구에는 마지막 줄만 남는다.
    private static final List<String> DOWNLOAD_FAILURE_LINES =
            List.of("yt-dlp 다운로드 실패", "yt-dlp가 영상 파일을 만들지 못했습니다");
    // extract_places.py가 Gemini 응답을 끝내 쓰지 못하고 끝낼 때의 문구(호출 자체는 성공으로 기록된다).
    private static final List<String> GEMINI_FAILURE_LINES =
            List.of("self-repair 재질의 이후에도 실패", "Unexpected Gemini response shape");
    // run_pipeline.py가 유튜브 직접 입력 403/400을 받고 내려받기로 넘어갈 때 남기는 줄. 그 앞의 Gemini 실패는 처리된 것이다.
    private static final String VIDEO_ACCESS_FALLBACK_LINE = "[pipeline] Gemini가 영상에 접근하지 못함";
    private static final ObjectMapper API_LOG_READER = new ObjectMapper();

    /**
     * 실패한 실행의 stderr 전체로 실패가 어디서 났는지 정한다(분석 품질 지표 T89). 받기 실패 문구가 있으면 받기 —
     * 유튜브 링크를 Gemini가 못 봐서(403) 받기로 바꾼 뒤 받기도 실패하면 Gemini 실패 기록이 앞에 남아 있어서 먼저 본다.
     * 그다음 마지막 Gemini 호출 기록(TROVA_API_LOG)이 실패거나 응답 형식 복구까지 실패했으면 Gemini.
     * 403/400으로 내려받기로 넘어간 줄이 있으면 그 앞의 호출 기록은 보지 않는다(뒤에서 ffmpeg 등이 실패하면 그 밖의 실패).
     */
    static PipelineException.Source failureSource(String stderr) {
        if (stderr == null) {
            return PipelineException.Source.OTHER;
        }
        Boolean lastGeminiSucceeded = null;
        boolean geminiUnusable = false;
        for (String line : stderr.split("\\R")) {
            if (DOWNLOAD_FAILURE_LINES.stream().anyMatch(line::contains)) {
                return PipelineException.Source.DOWNLOAD;
            }
            if (GEMINI_FAILURE_LINES.stream().anyMatch(line::contains)) {
                geminiUnusable = true;
            }
            if (line.contains(VIDEO_ACCESS_FALLBACK_LINE)) {
                // 403/400으로 내려받기로 넘어갔다. 그 뒤 Gemini 호출 기록만 근거로 본다.
                lastGeminiSucceeded = null;
            }
            if (line.startsWith("TROVA_API_LOG:")) {
                try {
                    JsonNode entry = API_LOG_READER.readTree(line.substring("TROVA_API_LOG:".length()));
                    if ("gemini".equals(entry.path("provider").asText())) {
                        lastGeminiSucceeded = entry.path("success").asBoolean(false);
                    }
                } catch (Exception e) {
                    // 깨진 기록 줄은 근거로 쓰지 않는다.
                }
            }
        }
        if (geminiUnusable || Boolean.FALSE.equals(lastGeminiSucceeded)) {
            return PipelineException.Source.GEMINI;
        }
        return PipelineException.Source.OTHER;
    }

    private void captureDescendants(Process process, Map<Long, ProcessHandle> descendants) {
        OwnedProcessTerminator.capture(process, descendants);
    }

    boolean terminateOwnedProcesses(Process process, Map<Long, ProcessHandle> descendants, Long jobId) {
        return new OwnedProcessTerminator().terminate(process, descendants, jobId);
    }

    private void deleteTemporaryFile(File file) {
        if (file != null && !file.delete()) {
            log.warn("파이프라인 임시 파일 삭제 실패: {}", file.getAbsolutePath());
        }
    }

    private void deleteWorkDir(Path workDir, Long jobId) {
        if (!Files.exists(workDir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(workDir)) {
            // 안쪽 파일부터 지워야 폴더를 지울 수 있다.
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.warn("ProcessingJob {} 작업 파일 삭제 실패: {}", jobId, path, e);
                }
            });
        } catch (IOException e) {
            log.warn("ProcessingJob {} 작업 폴더 정리 실패: {}", jobId, workDir, e);
        }
    }

    private void recordCallsQuietly(File stderrFile, Long jobId) {
        try {
            apiCallLogService.recordFromStderr(readStderr(stderrFile), jobId);
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 끝나지 못한 파이프라인의 호출 기록 저장 실패", jobId, e);
        }
    }

    private String readStderr(File stderrFile) {
        try {
            return Files.readString(stderrFile.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("파이프라인 stderr 파일 읽기 실패: {}", stderrFile.getAbsolutePath(), e);
            return "(stderr 읽기 실패: " + e.getMessage() + ")";
        }
    }
}
