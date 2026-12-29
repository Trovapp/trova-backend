package com.trova.backend.queue;

import org.springframework.core.task.TaskDecorator;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 이 서버가 대기열에 넣었고 아직 처리가 끝나지 않은 작업 id(ADR 0081).
 * 멈춘 작업 다시 보내기와 15분 정리는 PENDING이 오래된 것만 보고 "줄을 서서 기다리는 작업"과 "재시작으로 잃은 작업"을
 * 구분하지 못했다. 대기열이 길면 정상 대기 작업을 다시 넣어 자리를 뺏거나 FAILED로 바꿨다.
 * 여기 있는 작업은 실제로 줄에 있으니 건드리지 않고, 없는 작업(재시작으로 기록이 사라졌거나 넣기에 실패한 작업)만 다시 보낸다.
 *
 * 서버 안 대기열은 처리가 끝날 때, Kafka는 리스너가 처리를 마칠 때 지운다. 다른 서버가 Kafka 메시지를 가져가 이 서버가 끝을 못 보는
 * 경우처럼 기록이 남아도 {@link #TRUST_FOR}가 지나면 믿지 않으므로 작업이 영원히 PENDING에 남지 않는다. 단일 JVM 범위다.
 */
@Component
public class QueuedJobs {

    public enum Kind { SHARE, DRAFT, REPLAN }

    // 가장 긴 정상 대기보다 길게. 영상 대기 50개가 한 건에 2분씩 걸려도 동시 2개면 50분이다(중앙값 26초면 11분).
    public static final Duration TRUST_FOR = Duration.ofMinutes(60);

    private record Key(Kind kind, long id) {
    }

    private final Map<Key, Instant> queued = new ConcurrentHashMap<>();
    private final Clock clock;

    public QueuedJobs(Clock clock) {
        this.clock = clock;
    }

    public void add(Kind kind, Long id) {
        put(new Key(kind, id));
    }

    // 넣을 때 믿는 시간이 지난 기록을 함께 지워 맵이 끝없이 자라지 않게 한다. 기록은 많아야 대기열 크기 정도다.
    private Instant put(Key key) {
        Instant now = clock.instant();
        Instant expired = now.minus(TRUST_FOR);
        queued.values().removeIf(at -> at.isBefore(expired));
        queued.put(key, now);
        return now;
    }

    public void remove(Kind kind, Long id) {
        queued.remove(new Key(kind, id));
    }

    /** 이 서버의 대기열에 있다고 믿을 수 있는지. 오래된 기록은 지우고 false. */
    public boolean isQueued(Kind kind, Long id) {
        Key key = new Key(kind, id);
        Instant at = queued.get(key);
        if (at == null) {
            return false;
        }
        if (at.isBefore(clock.instant().minus(TRUST_FOR))) {
            queued.remove(key, at);
            return false;
        }
        return true;
    }

    /** 지금 믿을 수 있는 기록의 id. 일괄 UPDATE에서 뺄 목록으로 쓴다. */
    public List<Long> ids(Kind kind) {
        List<Long> ids = new ArrayList<>();
        for (Key key : queued.keySet()) {
            if (key.kind() == kind && isQueued(kind, key.id())) {
                ids.add(key.id());
            }
        }
        return ids;
    }

    /**
     * 서버 안 대기열(@Async 메서드)에 넣고, 처리가 끝나면(실패해도) 기록을 지운다. submit은 서비스의 @Async process(id)를 부른다.
     * 실행기가 가득 차면 기록을 지우고 TaskRejectedException을 그대로 던진다(부르는 쪽이 503으로 알린다, #31).
     *
     * 끝난 시점은 {@link #TRACK_COMPLETION}이 안다. @Async는 부른 스레드에서 실행기에 작업을 넣고 그때 실행기의 TaskDecorator를
     * 거치므로, 넣는 동안만 이 스레드에 "끝나면 지울 일"을 걸어 두면 그 작업에만 붙는다.
     */
    public void submit(Kind kind, Long id, Runnable submit) {
        Key key = new Key(kind, id);
        // 같은 작업을 다시 넣으면 새 시각으로 바뀐다. 앞 작업이 끝나도 뒤 작업의 기록은 지우지 않는다(remove(key, at)).
        Instant at = put(key);
        ON_DONE.set(() -> queued.remove(key, at));
        try {
            submit.run();
        } catch (RuntimeException e) {
            queued.remove(key, at);
            throw e;
        } finally {
            ON_DONE.remove();
        }
    }

    private static final ThreadLocal<Runnable> ON_DONE = new ThreadLocal<>();

    /** 영상·초안·재구성 실행기에 건다(AsyncConfig). {@link #submit} 밖에서 넣은 작업은 그대로 둔다. */
    public static final TaskDecorator TRACK_COMPLETION = task -> {
        Runnable onDone = ON_DONE.get();
        if (onDone == null) {
            return task;
        }
        return () -> {
            try {
                task.run();
            } finally {
                onDone.run();
            }
        };
    };
}
