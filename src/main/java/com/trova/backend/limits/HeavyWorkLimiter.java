package com.trova.backend.limits;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.util.EnumMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 무거운 요청 경로 하나(lane)의 동시 처리 수 제한(#593, ADR 0066). 자리가 없으면 짧게(밀리초) 기다린 뒤 null을 돌려주고,
 * 부르는 쪽은 가진 결과로 답하거나 {@link #rejection()}을 던져 503 + Retry-After로 바로 거절한다.
 * 요청 스레드(Tomcat)를 오래 붙잡지 않아 가벼운 요청(홈·여행 상세)이 무거운 요청 뒤에 줄 서지 않게 한다.
 * 단일 JVM 범위다.
 *
 * 지표(Micrometer): trova.heavy.active(지금 처리 수), trova.heavy.max(상한) — lane 라벨, trova.heavy.rejected(503으로 거절한 수)
 * — lane·reason 라벨. reason은 busy(자리 없음), wait_timeout(진행 중인 검색을 기다리다 마감, #603), backfill_running(뒤 작업이
 * 같은 장소를 찾는 중), executor_closed(실행기가 닫힘 — 서버 종료 중).
 */
public class HeavyWorkLimiter {

    /** 뒤 작업이 자리를 다시 보는 간격. */
    static final Duration BACKGROUND_POLL = Duration.ofMillis(100);

    /** 503 거절의 까닭(지표 reason 라벨). */
    public enum Reason {
        BUSY("busy"), WAIT_TIMEOUT("wait_timeout"), BACKFILL_RUNNING("backfill_running"), EXECUTOR_CLOSED("executor_closed");

        private final String tag;

        Reason(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    private final String lane;
    private final int maxConcurrent;
    private final int hardMax;
    private final Semaphore semaphore;
    private final Semaphore extra;
    private final MemoryHeadroomGate gate;
    private final long waitNanos;
    private final int retryAfterSeconds;
    private final int waitRetryAfterSeconds;
    private final AtomicInteger active = new AtomicInteger();
    private final EnumMap<Reason, Counter> rejected = new EnumMap<>(Reason.class);
    private final EnumMap<MemoryHeadroomGate.Decision, Counter> extraDecisions = new EnumMap<>(MemoryHeadroomGate.Decision.class);
    private final Counter extraHardMax;

    public HeavyWorkLimiter(String lane, int maxConcurrent, Duration wait, int retryAfterSeconds, MeterRegistry registry) {
        this(lane, maxConcurrent, wait, retryAfterSeconds, retryAfterSeconds, registry);
    }

    /**
     * 고정 개수만(남은 메모리를 보지 않음, T83 전과 같음).
     *
     * @param retryAfterSeconds     자리 없음·뒤 작업 진행 중 거절의 Retry-After(뒤에서 찾기가 끝날 만큼)
     * @param waitRetryAfterSeconds 진행 중인 검색을 기다리다 마감한 거절의 Retry-After(그 검색은 곧 끝나 저장된다, #603)
     */
    public HeavyWorkLimiter(String lane, int maxConcurrent, Duration wait, int retryAfterSeconds, int waitRetryAfterSeconds,
                            MeterRegistry registry) {
        this(lane, maxConcurrent, maxConcurrent, null, wait, retryAfterSeconds, waitRetryAfterSeconds, registry);
    }

    /**
     * 남은 메모리 기준(T83): maxConcurrent(기본 자리)까지는 늘 주고, 그 위 hardMax까지는 gate가 ALLOW일 때만 준다.
     * hardMax == maxConcurrent면 gate를 보지 않는다(고정 개수와 같음).
     */
    public HeavyWorkLimiter(String lane, int maxConcurrent, int hardMax, MemoryHeadroomGate gate, Duration wait,
                            int retryAfterSeconds, int waitRetryAfterSeconds, MeterRegistry registry) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("동시 처리 상한은 1 이상이어야 합니다: " + lane + "=" + maxConcurrent);
        }
        if (hardMax < maxConcurrent) {
            throw new IllegalArgumentException("하드 상한은 기본 상한 이상이어야 합니다: " + lane + "=" + hardMax);
        }
        if (hardMax > maxConcurrent && gate == null) {
            throw new IllegalArgumentException("기본 상한 위로 주려면 남은 메모리 판단기가 있어야 합니다: " + lane);
        }
        this.lane = lane;
        this.maxConcurrent = maxConcurrent;
        this.hardMax = hardMax;
        this.semaphore = new Semaphore(maxConcurrent);
        this.extra = new Semaphore(hardMax - maxConcurrent);
        this.gate = hardMax > maxConcurrent ? gate : null;
        this.waitNanos = Math.max(0, wait.toNanos());
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        this.waitRetryAfterSeconds = Math.max(1, waitRetryAfterSeconds);
        Gauge.builder("trova.heavy.active", active, AtomicInteger::get)
                .description("무거운 경로에서 지금 처리 중인 요청 수")
                .tag("lane", lane)
                .register(registry);
        Gauge.builder("trova.heavy.max", this, limiter -> limiter.maxConcurrent)
                .description("무거운 경로의 동시 처리 상한")
                .tag("lane", lane)
                .register(registry);
        Gauge.builder("trova.heavy.max.hard", this, limiter -> limiter.hardMax)
                .description("무거운 경로의 하드 상한(남은 메모리가 넉넉할 때 기본 상한 위로 줄 수 있는 최대)")
                .tag("lane", lane)
                .register(registry);
        for (MemoryHeadroomGate.Decision decision : MemoryHeadroomGate.Decision.values()) {
            extraDecisions.put(decision, extraCounter(registry, lane, decision.tag()));
        }
        this.extraHardMax = extraCounter(registry, lane, "hard_max");
        for (Reason reason : Reason.values()) {
            rejected.put(reason, Counter.builder("trova.heavy.rejected")
                    .description("503으로 거절한 무거운 요청 수(reason: 거절 까닭)")
                    .tag("lane", lane)
                    .tag("reason", reason.tag())
                    .register(registry));
        }
    }

    private static Counter extraCounter(MeterRegistry registry, String lane, String outcome) {
        return Counter.builder("trova.heavy.extra")
                .description("기본 자리가 차서 남은 메모리로 더 줄지 본 결과(outcome: allow·low_memory·low_heap·"
                        + "memory_pressure·cpu_pressure·unreadable·hard_max)")
                .tag("lane", lane)
                .tag("outcome", outcome)
                .register(registry);
    }

    /**
     * 자리를 얻으면 Permit(닫으면 돌려줌), 기다린 뒤에도 없으면 null(reason=busy 거절 수를 센다).
     * 기본 자리가 차 있으면 남은 메모리를 보고 하드 상한까지 더 준다(T83). 그래도 없으면 기본 자리를 wait만큼 기다린다.
     */
    public Permit tryAcquire() {
        Permit permit = semaphore.tryAcquire() ? granted(semaphore) : tryExtra(true);
        if (permit == null) {
            permit = acquireWithin(waitNanos);
        }
        if (permit == null) {
            rejected.get(Reason.BUSY).increment();
        }
        return permit;
    }

    /**
     * 기본 자리 위의 자리: 하드 상한 안이고 남은 메모리 판단이 ALLOW일 때만. 기다리지 않는다.
     *
     * @param count 판단 결과를 trova.heavy.extra에 셀지 — 뒤 작업이 같은 기다림에서 다시 볼 때는 세지 않는다(한 번 기다림 = 한 번)
     */
    private Permit tryExtra(boolean count) {
        if (gate == null) {
            return null;
        }
        if (extra.availablePermits() == 0) {
            countHardMax(count);
            return null;
        }
        MemoryHeadroomGate.Decision decision = gate.decide();
        if (count) {
            extraDecisions.get(decision).increment();
        }
        if (decision != MemoryHeadroomGate.Decision.ALLOW) {
            return null;
        }
        if (!extra.tryAcquire()) {
            countHardMax(count);
            return null;
        }
        return granted(extra);
    }

    private void countHardMax(boolean count) {
        if (count) {
            extraHardMax.increment();
        }
    }

    private Permit granted(Semaphore source) {
        active.incrementAndGet();
        return new Permit(source);
    }

    /**
     * 뒤에서 도는 작업용(요청 스레드에서 쓰지 않는다): 자리가 남고 기다리는 요청이 없을 때만 잡는다. 아니면 짧게 쉬었다 다시 보고,
     * maxWait가 지나면 null이다(거절 수로 세지 않는다). 세마포어 대기 줄에 서지 않으므로, 자리가 나면 기다리던 요청이 먼저
     * 받는다 — 뒤 작업이 지금 화면을 보는 사용자 요청보다 앞서지 않는다(ADR 0066). 같은 세마포어라 합쳐도 상한을 넘지 않는다.
     */
    public Permit acquire(Duration maxWait) {
        long deadline = System.nanoTime() + Math.max(0, maxWait.toNanos());
        boolean firstExtraLook = true;
        while (true) {
            if (!semaphore.hasQueuedThreads()) {
                Permit permit = semaphore.tryAcquire() ? granted(semaphore) : tryExtra(firstExtraLook);
                if (permit != null) {
                    return permit;
                }
                firstExtraLook = false;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return null;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, BACKGROUND_POLL.toNanos()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private Permit acquireWithin(long nanos) {
        boolean acquired;
        try {
            acquired = semaphore.tryAcquire(nanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            return null;
        }
        return granted(semaphore);
    }

    /** tryAcquire가 null을 준 뒤 던질 거절(이미 busy로 셌으므로 다시 세지 않는다). */
    public HeavyWorkRejectedException rejection() {
        return new HeavyWorkRejectedException(lane, retryAfterSeconds);
    }

    /** tryAcquire 밖의 까닭으로 거절한다 — 까닭별로 세고, 기다리다 마감이면 짧은 Retry-After를 담는다. */
    public HeavyWorkRejectedException rejection(Reason reason) {
        rejected.get(reason).increment();
        int retryAfter = reason == Reason.WAIT_TIMEOUT ? waitRetryAfterSeconds : retryAfterSeconds;
        return new HeavyWorkRejectedException(lane, retryAfter);
    }

    public String lane() {
        return lane;
    }

    /** 동시에 줄 수 있는 최대 자리(남은 메모리 기준을 끄면 기본 상한과 같다) — 실행기 스레드 수. */
    public int hardMax() {
        return hardMax;
    }

    /** 한 번만 돌려준다(두 번 닫아도 안전). 받은 곳(기본 자리·더 준 자리)으로 돌려준다. */
    public final class Permit implements AutoCloseable {

        private final AtomicBoolean released = new AtomicBoolean();
        private final Semaphore source;

        private Permit(Semaphore source) {
            this.source = source;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                active.decrementAndGet();
                source.release();
            }
        }
    }
}
