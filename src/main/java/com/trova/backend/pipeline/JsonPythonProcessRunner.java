package com.trova.backend.pipeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** 보조 Python의 JSON 입력/출력과 소유 프로세스 수명주기. API 재시도나 결과 파싱은 하지 않는다. */
class JsonPythonProcessRunner {
    private static final Logger log = LoggerFactory.getLogger(JsonPythonProcessRunner.class);
    // 윈도우는 프로세스 종료를 확인한 직후에도 파일 잠금이 몇 밀리초 남을 수 있다(#706). 첫 시도에 지워지면 기다리지 않는다.
    static final long DELETE_RETRY_BUDGET_MILLIS = 1000;
    static final long DELETE_RETRY_INTERVAL_MILLIS = 10;
    private final Duration timeout;
    private final OwnedProcessTerminator terminator;
    private final PathDeleter deleter;

    record Output(String stdout, String stderr, int exitCode) { }

    @FunctionalInterface
    interface PathDeleter {
        void delete(Path path) throws IOException;
    }

    private record DeleteFailure(Path path, Exception error, boolean walk) { }

    JsonPythonProcessRunner(Duration timeout) {
        this(timeout, new OwnedProcessTerminator());
    }

    JsonPythonProcessRunner(Duration timeout, OwnedProcessTerminator terminator) {
        this(timeout, terminator, Files::deleteIfExists);
    }

    JsonPythonProcessRunner(Duration timeout, OwnedProcessTerminator terminator, PathDeleter deleter) {
        if (timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("process timeout must be positive");
        this.timeout = timeout;
        this.terminator = terminator;
        this.deleter = deleter;
    }

    Output run(String script, String key, Path inputFile, String inputJson, String operation, Long requestId) {
        Path workDir = inputFile.getParent();
        Path stdout = null;
        Path stderr = null;
        Process process = null;
        Map<Long, ProcessHandle> descendants = new LinkedHashMap<>();
        boolean ownedWorkDir = false;
        boolean attempted = false;
        boolean confirmed = false;
        try {
            Files.createDirectories(workDir.getParent());
            Files.createDirectory(workDir);
            ownedWorkDir = true;
            Files.writeString(inputFile, inputJson, StandardCharsets.UTF_8);
            stdout = Files.createTempFile(workDir, "stdout-", ".json");
            stderr = Files.createTempFile(workDir, "stderr-", ".log");
            ProcessBuilder builder = new ProcessBuilder("python3", script, inputFile.toString());
            builder.environment().put("GEMINI_API_KEY", key);
            builder.redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
            process = builder.start();
            long deadline = System.nanoTime() + timeout.toNanos();
            boolean finished = false;
            while (!finished && System.nanoTime() < deadline) {
                OwnedProcessTerminator.capture(process, descendants);
                finished = process.waitFor(100, TimeUnit.MILLISECONDS);
            }
            if (!finished) throw new PipelineException(operation + " 실행 시간 초과: requestId=" + requestId);
            attempted = true;
            confirmed = terminator.terminate(process, descendants, requestId);
            if (!confirmed) throw new PipelineException(operation + " 프로세스 종료를 확인하지 못했습니다: " + requestId);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("프로세스 정리 중 인터럽트");
            return new Output(Files.readString(stdout, StandardCharsets.UTF_8),
                    Files.readString(stderr, StandardCharsets.UTF_8), process.exitValue());
        } catch (IOException error) {
            throw new PipelineException(operation + " 실행/파일 처리 실패: " + error.getMessage(), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new PipelineException(operation + " 실행 중 인터럽트: " + error.getMessage(), error);
        } finally {
            if (!attempted) confirmed = terminator.terminate(process, descendants, requestId);
            if (confirmed && ownedWorkDir) {
                deleteWorkDir(workDir, operation, requestId);
            } else if (!confirmed) {
                log.error("{} {} 종료 미확인 — 파일 보존: workDir={}, stdout={}, stderr={}",
                        operation, requestId, workDir, stdout, stderr);
            }
        }
    }

    /** 실패한 파일만 짧게 다시 지운다. 인터럽트 상태에서도 정한 시간 안에서 다시 시도하고 표시는 되돌린다. 예외를 던지지 않는다. */
    void deleteWorkDir(Path workDir, String operation, Long requestId) {
        List<DeleteFailure> failures = deleteOnce(workDir);
        if (failures.isEmpty()) return;
        boolean interrupted = Thread.interrupted();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DELETE_RETRY_BUDGET_MILLIS);
            long remaining = deadline - System.nanoTime();
            while (!failures.isEmpty() && remaining > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(DELETE_RETRY_INTERVAL_MILLIS)));
                } catch (InterruptedException error) {
                    interrupted = true;
                }
                failures = deleteOnce(workDir);
                remaining = deadline - System.nanoTime();
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        for (DeleteFailure failure : failures) {
            if (failure.walk()) {
                log.warn("{} {} 작업 폴더 정리 실패: {}", operation, requestId, workDir, failure.error());
            } else {
                log.warn("{} {} 작업 파일 삭제 실패: {}", operation, requestId, failure.path(), failure.error());
            }
        }
    }

    private List<DeleteFailure> deleteOnce(Path workDir) {
        List<DeleteFailure> failures = new ArrayList<>();
        if (!Files.exists(workDir)) return failures;
        try (Stream<Path> paths = Files.walk(workDir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try { deleter.delete(path); }
                catch (NoSuchFileException gone) { /* 이미 없는 파일은 성공으로 본다. */ }
                catch (IOException error) { failures.add(new DeleteFailure(path, error, false)); }
            }
        } catch (IOException | UncheckedIOException error) {
            failures.add(new DeleteFailure(workDir, error, true));
        }
        return failures;
    }
}
