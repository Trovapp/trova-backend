package com.trova.backend.limits;

import com.trova.backend.repository.PhotoApiUsageRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 서버 전체·사용자별 외부 호출 횟수를 DB 한 줄(photo_api_usage)에 센다(ADR 0079). 사진 한도(T51)와 같은 표·같은 방식이다.
 * 키는 "종류:날짜" 또는 "종류:날짜:사용자"이고 usage_key는 varchar(40)이다.
 *
 * <p>바꾸기는 언제나 바깥 트랜잭션과 따로 커밋한다. 바깥에 합류하면 서버 전체 공용 줄의 잠금을 바깥이 끝날 때까지(Google·Gemini
 * HTTP와 임베딩 포함) 쥐고, 바깥이 롤백되면 이미 보낸 요청의 몫까지 사라진다. 그렇다고 바깥 트랜잭션 안에서 새 트랜잭션을 열면
 * 연결을 하나 더 빌린다. 풀의 연결이 모두 바깥 트랜잭션에 잡혀 있으면 모두가 서로를 기다리다 연결 대기 시간(30초) 뒤에 실패한다.
 *
 * <p>그래서 두 길로 나눈다.
 * <ul>
 *   <li>바깥 트랜잭션이 없으면: 새 트랜잭션에서 조건부 UPDATE 한 문장으로 잡고 바로 커밋한다.</li>
 *   <li>바깥 트랜잭션 안이면: 바깥 연결로 지금 값을 읽기만 하고(잠그지 않음) 몫은 메모리의 "아직 쓰지 않은 양"에 잡는다. DB에는
 *       바깥이 끝난 뒤(커밋이든 롤백이든) 전용 스레드 하나가 따로 쓴다. 그 스레드는 바깥 연결을 쥐고 있지 않아 서로 기다리지 않는다.</li>
 * </ul>
 * 두 길이 같은 키를 동시에 잡아도 상한을 넘지 않게 키마다 JVM 잠금을 하나 두고, 상한은 "DB 값 + 아직 쓰지 않은 양"으로 본다.
 * 돌려주기는 아직 쓰지 않은 양을 음수로 잡아 바로 보이게 한다.
 * 잠금을 쥔 쪽은 이미 연결을 가진 상태라 잠금을 쥔 채 연결을 기다리는 일이 없다. 그래서 단일 JVM 안에서는 정확하다.
 * 쓰기 전에 서버가 죽으면 그만큼 덜 센다(최대 몇 건).
 */
@Service
public class UsageCounter {

    static final int MAX_KEY_LENGTH = 40;
    private static final Logger log = LoggerFactory.getLogger(UsageCounter.class);

    private final PhotoApiUsageRepository repository;
    private final TransactionTemplate ownTransaction;
    private final Map<String, KeyState> states = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "usage-counter-writer");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    public UsageCounter(PhotoApiUsageRepository repository, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** count만큼 잡는다. 잡으면 상한을 넘게 되면 하나도 잡지 않고 false. */
    public boolean tryReserve(String key, int count, int cap) {
        if (count <= 0) {
            return true;
        }
        requireKey(key);
        if (insideOuterTransaction()) {
            KeyState state = state(key);
            state.lock.lock();
            try {
                if (dbUsed(key) + state.pending + count > cap) {
                    return false;
                }
                state.pending += count;
            } finally {
                state.lock.unlock();
            }
            afterOuter(() -> writePending(key, count));
            return true;
        }
        return Boolean.TRUE.equals(inOwnTransaction(key, state -> {
            int room = cap - state.pending;
            if (repository.reserve(key, count, room) == 1) {
                return true;
            }
            // 그날(그달) 첫 요청이면 줄이 없어서 0이다. 줄을 만들고 한 번만 다시 시도한다.
            repository.insertIfAbsent(key);
            return repository.reserve(key, count, room) == 1;
        }));
    }

    /** 상한 없이 더한다. 이미 일어난 호출을 뒤늦게 셀 때만 쓴다. */
    public void add(String key, int count) {
        if (count <= 0) {
            return;
        }
        requireKey(key);
        if (insideOuterTransaction()) {
            KeyState state = state(key);
            state.lock.lock();
            try {
                state.pending += count;
            } finally {
                state.lock.unlock();
            }
            afterOuter(() -> writePending(key, count));
            return;
        }
        inOwnTransaction(key, state -> {
            addRow(key, count);
            return null;
        });
    }

    /** 적어도 value가 되게 올린다. 바깥 트랜잭션 안이면 바깥이 끝난 뒤에 쓴다. */
    public void raiseTo(String key, int value) {
        requireKey(key);
        Runnable write = () -> inOwnTransaction(key, state -> {
            if (repository.raiseTo(key, value) == 0) {
                repository.insertIfAbsent(key);
                repository.raiseTo(key, value);
            }
            return null;
        });
        if (insideOuterTransaction()) {
            afterOuter(write);
        } else {
            write.run();
        }
    }

    /**
     * 잡아 둔 몫을 돌려준다. 바깥 트랜잭션 안이면 메모리에서 바로 빼서 다른 요청이 곧 쓰게 하고, DB에는 바깥이 끝난 뒤에 쓴다.
     * 같은 스레드가 앞서 미룬 더하기가 먼저 쓰이므로(쓰기 스레드 하나, 넣은 순서) DB 값이 0 아래로 잘리는 일이 없다.
     */
    public void release(String key, int count) {
        if (count <= 0) {
            return;
        }
        if (insideOuterTransaction()) {
            KeyState state = state(key);
            state.lock.lock();
            try {
                state.pending -= count;
            } finally {
                state.lock.unlock();
            }
            afterOuter(() -> inOwnTransaction(key, locked -> repository.release(key, count),
                    locked -> locked.pending += count));
            return;
        }
        inOwnTransaction(key, state -> repository.release(key, count));
    }

    /** prefix로 시작하고 글자 순서로 before보다 앞선 줄을 지운다. 지난 날짜의 사용자별 줄을 정리할 때 쓴다. */
    public int deleteBefore(String prefix, String before) {
        states.entrySet().removeIf(entry -> entry.getKey().startsWith(prefix) && entry.getKey().compareTo(before) < 0
                && entry.getValue().pending == 0 && !entry.getValue().lock.isLocked());
        Integer deleted = ownTransaction.execute(status -> repository.deleteByPrefixBefore(prefix + "%", before));
        return deleted == null ? 0 : deleted;
    }

    /** 지금 값. 아직 DB에 쓰지 않은 양을 더한다. */
    public int used(String key) {
        KeyState state = states.get(key);
        if (state == null) {
            return insideOuterTransaction() ? dbUsed(key) : readOutside(key);
        }
        if (insideOuterTransaction()) {
            state.lock.lock();
            try {
                return dbUsed(key) + state.pending;
            } finally {
                state.lock.unlock();
            }
        }
        Integer used = inOwnTransaction(key, locked -> dbUsed(key) + locked.pending);
        return used == null ? 0 : used;
    }

    /** 바깥 트랜잭션이 끝난 뒤로 미룬 쓰기가 모두 끝날 때까지 기다린다. 시험과 종료 때 쓴다. */
    public boolean awaitPendingWrites(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (writer.getQueue().size() > 0 || writer.getActiveCount() > 0) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    @PreDestroy
    void shutdown() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("[usage] 종료 전에 사용량 {}건을 DB에 쓰지 못했습니다", writer.getQueue().size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 바깥 트랜잭션(또는 SUPPORTS처럼 연결을 같이 쓰는 범위) 안인지. afterCompletion 안에서는 동기화는 꺼졌지만 연결은 아직
     * 돌려주기 전이라 실제 트랜잭션 표시로도 본다.
     */
    private static boolean insideOuterTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive();
    }

    /** 바깥이 끝난 뒤(커밋이든 롤백이든) 전용 스레드에서 한다. 이미 끝나는 중이면 바로 넘긴다. */
    private void afterOuter(Runnable write) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    submit(write);
                }
            });
        } else {
            submit(write);
        }
    }

    private void submit(Runnable write) {
        try {
            writer.execute(() -> {
                try {
                    write.run();
                } catch (RuntimeException e) {
                    log.warn("[usage] 미룬 사용량을 DB에 쓰지 못했습니다(메모리에는 남아 있음): {}", e.toString());
                }
            });
        } catch (RuntimeException e) {
            log.warn("[usage] 종료 중이라 사용량을 DB에 쓰지 못했습니다: {}", e.toString());
        }
    }

    /** 메모리에 잡아 둔 양을 DB로 옮긴다. 커밋한 뒤 잠금을 풀기 전에 메모리에서 빼서, 잠금 밖에서는 늘 "DB + 메모리"가 맞다. */
    private void writePending(String key, int count) {
        inOwnTransaction(key, state -> {
            addRow(key, count);
            return null;
        }, state -> state.pending -= count);
    }

    private void addRow(String key, int count) {
        if (repository.add(key, count) == 0) {
            repository.insertIfAbsent(key);
            repository.add(key, count);
        }
    }

    /**
     * 새 트랜잭션을 연 뒤(연결을 먼저 빌린 뒤) 키 잠금을 잡고, 커밋이 끝난 뒤에 푼다. 잠금을 쥔 채 연결을 기다리지 않으므로
     * 바깥 트랜잭션 쪽이 잠금을 기다려도 서로 막히지 않는다.
     */
    private <T> T inOwnTransaction(String key, Function<KeyState, T> work) {
        return inOwnTransaction(key, work, null);
    }

    /** onCommit은 커밋이 끝난 뒤, 잠금을 풀기 전에 한다. */
    private <T> T inOwnTransaction(String key, Function<KeyState, T> work, Consumer<KeyState> onCommit) {
        KeyState state = state(key);
        return ownTransaction.execute(status -> {
            state.lock.lock();
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int completion) {
                        try {
                            if (completion == STATUS_COMMITTED && onCommit != null) {
                                onCommit.accept(state);
                            }
                        } finally {
                            state.lock.unlock();
                        }
                    }
                });
            } catch (RuntimeException e) {
                state.lock.unlock();
                throw e;
            }
            return work.apply(state);
        });
    }

    private int readOutside(String key) {
        Integer used = ownTransaction.execute(status -> dbUsed(key));
        return used == null ? 0 : used;
    }

    private int dbUsed(String key) {
        return repository.findUsed(key).orElse(0);
    }

    private KeyState state(String key) {
        return states.computeIfAbsent(key, ignored -> new KeyState());
    }

    private static void requireKey(String key) {
        if (key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("사용량 키가 너무 깁니다: " + key);
        }
    }

    /** 키 하나의 JVM 잠금과 아직 DB에 쓰지 않은 양(돌려주기를 아직 쓰지 않았으면 음수일 수 있다). pending은 잠금 안에서만 바꾼다. */
    private static final class KeyState {
        final ReentrantLock lock = new ReentrantLock();
        int pending;
    }
}
