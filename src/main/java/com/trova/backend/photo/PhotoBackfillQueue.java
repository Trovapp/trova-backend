package com.trova.backend.photo;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/**
 * 붐벼서 거절(503)한 장소 사진 새 검색을 뒤에서 한 번 해 두는 작은 대기열(#593, ADR 0066 — 사용자 결정 2026-12-03).
 * 다음 조회 때 저장된 결과를 바로 줄 수 있게 한다.
 *
 * - 상한(capacity)은 기다리는 것과 처리 중인 것을 합친 수다. 차면 새로 넣지 않고 버린다(거절 응답은 그대로).
 * - 같은 장소는 대기열에 한 번만 들어간다.
 * - 작업자 스레드는 하나다. 작업 자체도 PlacePhotoService가 같은 HeavyWorkLimiter 자리를 잡고 돌려, 동시 처리 상한을 넘지 않는다.
 * - 단일 JVM 범위다. 서버가 꺼지면 대기 중인 것은 사라진다(다음 조회 때 다시 거절·등록된다).
 *
 * 지표: trova.heavy.backfill(outcome=queued|duplicate|full), trova.heavy.backfill.pending — lane=photo.
 */
@Component
public class PhotoBackfillQueue {

    private static final Logger log = LoggerFactory.getLogger(PhotoBackfillQueue.class);
    private static final String LANE = "photo";

    public enum Outcome { QUEUED, DUPLICATE, FULL }

    private final Semaphore slots;
    private final Set<Long> pending = ConcurrentHashMap.newKeySet();
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final Counter queued;
    private final Counter duplicate;
    private final Counter full;

    @Autowired
    public PhotoBackfillQueue(@Value("${app.heavy-limits.photo.backfill-capacity:4}") int capacity, MeterRegistry registry) {
        this(capacity, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "photo-backfill");
            thread.setDaemon(true);
            return thread;
        }), registry);
    }

    /** 테스트용: 실행기를 직접 준다(직접 만든 ExecutorService가 아니면 닫지 않는다). */
    PhotoBackfillQueue(int capacity, Executor executor, MeterRegistry registry) {
        this.slots = new Semaphore(Math.max(0, capacity));
        this.executor = executor;
        this.ownedExecutor = executor instanceof ExecutorService service ? service : null;
        this.queued = counter(registry, "queued");
        this.duplicate = counter(registry, "duplicate");
        this.full = counter(registry, "full");
        Gauge.builder("trova.heavy.backfill.pending", pending, Set::size)
                .description("뒤에서 해 두려고 기다리거나 처리 중인 무거운 작업 수")
                .tag("lane", LANE)
                .register(registry);
    }

    private static Counter counter(MeterRegistry registry, String outcome) {
        return Counter.builder("trova.heavy.backfill")
                .description("거절한 무거운 작업을 뒤에서 해 두려고 넣은 결과")
                .tag("lane", LANE)
                .tag("outcome", outcome)
                .register(registry);
    }

    /** 장소 하나의 작업을 넣는다. 이미 있으면 DUPLICATE, 상한이면 FULL(둘 다 아무것도 하지 않음). 예외를 던지지 않는다. */
    public Outcome offer(Long placeId, Runnable work) {
        if (!pending.add(placeId)) {
            duplicate.increment();
            return Outcome.DUPLICATE;
        }
        if (!slots.tryAcquire()) {
            pending.remove(placeId);
            full.increment();
            return Outcome.FULL;
        }
        try {
            executor.execute(() -> {
                try {
                    work.run();
                } catch (RuntimeException e) {
                    log.warn("사진 뒤에서 찾기 실패(placeId={})", placeId, e);
                } finally {
                    pending.remove(placeId);
                    slots.release();
                }
            });
        } catch (RejectedExecutionException e) {
            pending.remove(placeId);
            slots.release();
            full.increment();
            return Outcome.FULL;
        }
        queued.increment();
        return Outcome.QUEUED;
    }

    /** 기다리거나 처리 중인 수. */
    public int pending() {
        return pending.size();
    }

    @PreDestroy
    void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }
}
