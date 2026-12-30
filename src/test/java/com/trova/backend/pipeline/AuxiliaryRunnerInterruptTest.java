package com.trova.backend.pipeline;

import com.trova.backend.service.ApiCallLogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

@Timeout(20)
class AuxiliaryRunnerInterruptTest {
    @TempDir Path root;

    private Runnable invocation(String kind, Path script, Path base) {
        ApiCallLogService logs = mock(ApiCallLogService.class);
        String path = script.toString();
        String work = base.toString();
        return switch (kind) {
            case "review-summary" -> () -> new ReviewSummaryRunner(path, work, "test-key", logs).run(List.of("리뷰"), 1L);
            case "tag" -> () -> new PlaceTaggingRunner(path, work, "test-key", logs).run(List.of(), 1L);
            case "select" -> () -> new PlaceSelectionRunner(path, work, "test-key", logs, 60L).run(List.of(), 1L);
            case "verify" -> () -> new PlaceVerificationRunner(path, work, "test-key", logs).run(List.of(), 1L);
            case "itinerary" -> () -> new ItineraryPipelineRunner(path, work, "test-key", logs).run(List.of(), 1L);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private List<ProcessHandle> handles() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        List<String> ids = List.of();
        while (System.nanoTime() < deadline) {
            if (Files.exists(root.resolve("pids"))) ids = Files.readAllLines(root.resolve("pids"));
            if (ids.size() == 2) break;
            Thread.sleep(10);
        }
        assertThat(ids).hasSize(2);
        return ids.stream().map(Long::parseLong).map(id -> ProcessHandle.of(id).orElseThrow()).toList();
    }

    @Test
    void 인터럽트시_리뷰요약_실행기는_부모와_자식을_정리한뒤_파일을_삭제한다() throws Exception {
        assertInterruptedRunnerCleanup("review-summary");
    }

    // 운영은 리눅스, 프로세스 그룹/nice 전제
    @DisabledOnOs(OS.WINDOWS)
    @Test
    void 인터럽트시_태깅_실행기는_부모와_자식을_정리한뒤_파일을_삭제한다() throws Exception {
        assertInterruptedRunnerCleanup("tag");
    }

    // 운영은 리눅스, 프로세스 그룹/nice 전제
    @DisabledOnOs(OS.WINDOWS)
    @Test
    void 인터럽트시_장소선택_실행기는_부모와_자식을_정리한뒤_파일을_삭제한다() throws Exception {
        assertInterruptedRunnerCleanup("select");
    }

    // 운영은 리눅스, 프로세스 그룹/nice 전제
    @DisabledOnOs(OS.WINDOWS)
    @Test
    void 인터럽트시_장소검증_실행기는_부모와_자식을_정리한뒤_파일을_삭제한다() throws Exception {
        assertInterruptedRunnerCleanup("verify");
    }

    // 운영은 리눅스, 프로세스 그룹/nice 전제
    @DisabledOnOs(OS.WINDOWS)
    @Test
    void 인터럽트시_일정_실행기는_부모와_자식을_정리한뒤_파일을_삭제한다() throws Exception {
        assertInterruptedRunnerCleanup("itinerary");
    }

    @Test
    void 첫_시도에_지워지면_다시_시도하지_않는다() throws Exception {
        Path workDir = workDirWithFiles();
        AtomicInteger calls = new AtomicInteger();
        JsonPythonProcessRunner runner = runnerWith(path -> { calls.incrementAndGet(); Files.deleteIfExists(path); });

        runner.deleteWorkDir(workDir, "리뷰 요약", 1L);

        assertThat(workDir).doesNotExist();
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void 첫_삭제가_잠금으로_실패해도_인터럽트_상태에서_다시_지우고_표시를_되돌린다() throws Exception {
        Path workDir = workDirWithFiles();
        Path locked = workDir.resolve("stdout-1.json");
        AtomicInteger lockedCalls = new AtomicInteger();
        JsonPythonProcessRunner runner = runnerWith(path -> {
            if (path.equals(locked) && lockedCalls.incrementAndGet() == 1) throw new FileSystemException(path.toString(), null, "사용 중");
            Files.deleteIfExists(path);
        });

        Thread.currentThread().interrupt();
        try {
            runner.deleteWorkDir(workDir, "리뷰 요약", 1L);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(workDir).doesNotExist();
        assertThat(lockedCalls.get()).isEqualTo(2);
    }

    @Test
    void 끝내_못_지우면_정한_시간만_다시_시도하고_예외없이_파일을_남긴다() throws Exception {
        Path workDir = workDirWithFiles();
        Path locked = workDir.resolve("stdout-1.json");
        AtomicInteger lockedCalls = new AtomicInteger();
        JsonPythonProcessRunner runner = runnerWith(path -> {
            if (path.equals(locked)) {
                lockedCalls.incrementAndGet();
                throw new FileSystemException(path.toString(), null, "사용 중");
            }
            Files.deleteIfExists(path);
        });

        long started = System.nanoTime();
        Thread.currentThread().interrupt();
        try {
            assertThatCode(() -> runner.deleteWorkDir(workDir, "리뷰 요약", 1L)).doesNotThrowAnyException();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(locked).exists();
        assertThat(workDir.resolve("stderr-1.log")).doesNotExist();
        // 인터럽트 표시가 켜진 채 sleep이 바로 끝나 헛돌았다면 시도 수가 간격 기준 최대치를 넘는다.
        long maxAttempts = JsonPythonProcessRunner.DELETE_RETRY_BUDGET_MILLIS / JsonPythonProcessRunner.DELETE_RETRY_INTERVAL_MILLIS + 1;
        assertThat(lockedCalls.get()).isBetween(2, (int) maxAttempts);
        assertThat(elapsedMillis).isGreaterThanOrEqualTo(JsonPythonProcessRunner.DELETE_RETRY_BUDGET_MILLIS);
    }

    private Path workDirWithFiles() throws Exception {
        Path workDir = Files.createDirectories(root.resolve("work").resolve("review-summary-1"));
        Files.writeString(workDir.resolve("stdout-1.json"), "{}");
        Files.writeString(workDir.resolve("stderr-1.log"), "");
        return workDir;
    }

    private JsonPythonProcessRunner runnerWith(JsonPythonProcessRunner.PathDeleter deleter) {
        return new JsonPythonProcessRunner(Duration.ofSeconds(5), new OwnedProcessTerminator(), deleter);
    }

    private void assertInterruptedRunnerCleanup(String kind) throws Exception {
        Path script = root.resolve("fixture.py");
        Files.writeString(script, """
                import os, pathlib, subprocess, sys, time
                root = pathlib.Path(__file__).resolve().parent
                child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(90)'])
                (root / 'pids').write_text(str(os.getpid()) + '\\n' + str(child.pid))
                time.sleep(90)
                """);
        Path base = root.resolve("work");
        Runnable invoke = invocation(kind, script, base);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread worker = new Thread(() -> {
            try { invoke.run(); }
            catch (Throwable failure) { error.set(failure); }
            finally { interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        List<ProcessHandle> owned = List.of();
        worker.start();
        try {
            owned = handles();
            worker.interrupt(); worker.join(8000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(error.get()).isInstanceOf(PipelineException.class).hasMessageContaining("인터럽트");
            assertThat(interrupted.get()).isTrue();
            assertThat(owned).allMatch(handle -> !handle.isAlive());
            assertThat(base.resolve(kind + "-1")).doesNotExist();
        } finally {
            for (ProcessHandle handle : owned) if (handle.isAlive()) handle.destroyForcibly();
            for (ProcessHandle handle : owned) {
                try { handle.onExit().get(3, TimeUnit.SECONDS); }
                catch (Exception ignored) { /* 테스트 소유 핸들만 정리한다. */ }
            }
            worker.interrupt(); worker.join(8000);
        }
    }
}
