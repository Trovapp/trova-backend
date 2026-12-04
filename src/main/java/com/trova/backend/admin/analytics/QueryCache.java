package com.trova.backend.admin.analytics;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * 외부 조회 결과를 키(기간)별로 잠깐 들고 있는 캐시(ADR 0069 §3). 단일 JVM 메모리 범위.
 * <ul>
 *   <li>값마다 보관 시간이 다르다: 성공은 길게, 실패·일부 실패는 짧게(실패도 캐시해 장애 때 매번 외부를 부르지 않게).</li>
 *   <li>{@code refresh}여도 마지막 실제 조회가 {@code refreshFloor}보다 최근이면 성공 캐시를 준다(외부 무료 한도 보호).</li>
 *   <li>실패·일부 실패 항목은 {@code refresh}면 바로 다시 조회한다(#611). 실패를 30초 붙들면 재시작 직후 첫 조회 실패가
 *       [다시 연결]로도 풀리지 않는다. 연타는 같은 키 동시 요청 합치기와 화면의 누른 동안 비활성으로 막는다.</li>
 *   <li>같은 키의 동시 요청은 한 번만 조회하고 나머지는 그 결과를 기다린다.</li>
 * </ul>
 */
final class QueryCache<K, V> {

    /**
     * 조회 결과와 보관 시간. ttl이 null이면 캐시하지 않는다(외부를 부르지 않은 설정 오류 등).
     * failed면 실패·일부 실패 결과: 보관 중이어도 {@code refresh}면 쓰지 않는다.
     */
    record Fetched<V>(V value, Duration ttl, boolean failed) {

        Fetched(V value, Duration ttl) {
            this(value, ttl, false);
        }
    }

    private record Entry<V>(Instant at, V value, Duration ttl, boolean failed) {
    }

    private final Clock clock;
    private final Duration refreshFloor;
    private final Map<K, Entry<V>> entries = new ConcurrentHashMap<>();
    private final Map<K, CompletableFuture<V>> inflight = new ConcurrentHashMap<>();

    QueryCache(Clock clock, Duration refreshFloor) {
        this.clock = clock;
        this.refreshFloor = refreshFloor;
    }

    /**
     * @param onHit 캐시에서 꺼낸 값을 응답으로 바꾼다(예: {@code cached=true} 표시)
     */
    V get(K key, boolean refresh, Supplier<Fetched<V>> fetch, UnaryOperator<V> onHit) {
        Entry<V> hit = fresh(key, refresh);
        if (hit != null) {
            return onHit.apply(hit.value());
        }
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> running = inflight.putIfAbsent(key, mine);
        if (running != null) {
            return running.join();
        }
        try {
            // 다시 확인: 처음 확인과 등록 사이에 다른 요청이 조회를 끝냈으면 그 결과를 쓴다(같은 키 중복 조회 방지)
            Entry<V> late = fresh(key, refresh);
            if (late != null) {
                mine.complete(late.value());
                return onHit.apply(late.value());
            }
            Instant started = clock.instant();
            Fetched<V> f = fetch.get();
            if (f.ttl() != null) {
                entries.put(key, new Entry<>(started, f.value(), f.ttl(), f.failed()));
            }
            mine.complete(f.value());
            return f.value();
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(key, mine);
        }
    }

    /** 아직 보관 시간 안인 항목, 없으면 null */
    private Entry<V> fresh(K key, boolean refresh) {
        Entry<V> hit = entries.get(key);
        if (hit == null || refresh && hit.failed()) {
            return null;
        }
        Duration age = Duration.between(hit.at(), clock.instant());
        Duration limit = refresh && refreshFloor.compareTo(hit.ttl()) < 0 ? refreshFloor : hit.ttl();
        return age.compareTo(limit) < 0 ? hit : null;
    }
}
