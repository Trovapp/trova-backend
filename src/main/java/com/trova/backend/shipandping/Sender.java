package com.trova.backend.shipandping;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

final class Sender implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(Sender.class);
    private record Pending(RequestRecord record, long queuedAt) {}
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final JsonMapper json = JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final String key;
    private final URI endpoint;
    private final String version;
    private final long interval;
    private final BatchTransport transport;
    private final Thread worker;
    private final Duration shutdownTimeout;
    private int unconfirmedRecords;
    private boolean draining;
    private final ConcurrentHashMap<RequestFilter.Observation, Long> live = new ConcurrentHashMap<>();
    private boolean closed;
    private final ScheduledThreadPoolExecutor clock;
    private final Set<RequestFilter.Observation> active = new HashSet<>();
    private ScheduledFuture<?> alarm;
    private long alarmAt;
    private ProfileUpload profile;
    private Supplier<Map<String, Number>> resources;
    private boolean checkProfile;

    synchronized void connect(Map<String, ?> values, Path receipt, Supplier<Map<String, Number>> sampler,
                              Duration period) {
        if (worker == null || draining || resources != null) return;
        profile = new ProfileUpload(json.writeValueAsBytes(values), key, endpoint, receipt);
        resources = sampler;
        checkProfile = true;
        clock.scheduleAtFixedRate(this::sampleResources, period.toNanos(), period.toNanos(), TimeUnit.NANOSECONDS);
        notifyAll();
    }

    private void sampleResources() {
        Instant sampledAt = Instant.now();
        Map<String, Number> sample = new LinkedHashMap<>(requestLoad());
        try {
            sample.putAll(resources.get());
        } catch (RuntimeException unavailable) {
            // Keep the request counts even if a platform meter is unavailable.
        }
        Map<String, Object> batch = envelope(List.of());
        batch.put("resources", sample);
        batch.put("resources_sampled_at", sampledAt.toString());
        byte[] bytes = json.writeValueAsBytes(batch);
        synchronized (this) {
            if (draining) return;
            transport.submit(bytes, true, () -> {});
            checkProfile = true;
            notifyAll();
        }
    }

    synchronized boolean begin(RequestFilter.Observation observation, long started) {
        if (draining || worker == null) return false;
        live.put(observation, started);
        return true;
    }

    synchronized void ended(RequestFilter.Observation observation) {
        live.remove(observation);
    }

    synchronized Map<String, Number> requestLoad() {
        long now = System.nanoTime();
        long oldest = 0;
        for (long start : live.values()) {
            oldest = Math.max(oldest, now - start);
        }
        return Map.of("in_flight", live.mappingCount(), "oldest_in_flight_ms", TimeUnit.NANOSECONDS.toMillis(oldest));
    }

    synchronized void watch(RequestFilter.Observation observation) {
        if (clock == null || draining) return;
        active.add(observation);
        scheduleAlarm(observation.deadlineNanos());
    }

    synchronized void forget(RequestFilter.Observation observation) {
        active.remove(observation);
    }

    private void scheduleAlarm(long at) {
        if (alarm != null && at - alarmAt >= 0) return;
        if (alarm != null) alarm.cancel(false);
        alarmAt = at;
        alarm = clock.schedule(() -> checkDeadlines(at), at - System.nanoTime(), TimeUnit.NANOSECONDS);
    }

    private void checkDeadlines(long at) {
        List<RequestFilter.Observation> due = new ArrayList<>();
        synchronized (this) {
            if (draining || alarmAt != at) return;
            alarm = null;
            long now = System.nanoTime();
            long next = Long.MAX_VALUE;
            for (RequestFilter.Observation observation : active) {
                long deadline = observation.deadlineNanos();
                if (now - deadline >= 0) due.add(observation);
                else next = Math.min(next, deadline);
            }
            if (next != Long.MAX_VALUE) scheduleAlarm(next);
        }
        // finish() also offers to the sender. Never take an observation lock under the sender lock.
        for (RequestFilter.Observation observation : due) observation.expire(System.nanoTime());
    }

    Sender(String key, URI endpoint, String version, Duration interval) {
        this(key, endpoint, version, interval, Duration.ofSeconds(25));
    }

    Sender(String key, URI endpoint, String version, Duration interval, Duration shutdownTimeout) {
        this(key, endpoint, version, interval, shutdownTimeout, Metrics.globalRegistry);
    }

    Sender(String key, URI endpoint, String version, Duration interval, Duration shutdownTimeout, MeterRegistry meters) {
        this.shutdownTimeout = shutdownTimeout;
        this.key = key;
        this.endpoint = endpoint;
        this.version = version;
        this.interval = interval.toNanos();
        boolean enabled = key != null && !key.isBlank();
        transport = enabled ? new BatchTransport(json, endpoint, key, meters) : null;
        clock = enabled ? new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("ship-and-ping-clock").factory()) : null;
        if (clock != null) clock.setRemoveOnCancelPolicy(true);
        worker = enabled ? Thread.ofPlatform().daemon().name("ship-and-ping").start(this::run) : null;
    }

    synchronized void offer(RequestRecord record) {
        if (worker == null || closed || (!draining && queue.size() >= 1000)) return;
        unconfirmedRecords++;
        queue.addLast(new Pending(record, System.nanoTime()));
        if (queue.size() == 1 || queue.size() == 50) notifyAll();
    }

    private record Batch(List<RequestRecord> records, boolean profile) {}

    private synchronized Batch nextBatch() throws InterruptedException {
        while (!draining && !checkProfile) {
            if (queue.isEmpty()) {
                wait();
            } else {
                long remaining = queue.getFirst().queuedAt() + interval - System.nanoTime();
                if (queue.size() >= 50 || remaining <= 0) break;
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }
        if (draining) return null;
        Batch batch = new Batch(takeRecords(), checkProfile);
        checkProfile = false;
        return batch;
    }

    private synchronized List<RequestRecord> takeRecords() {
        List<RequestRecord> records = new ArrayList<>();
        while (!queue.isEmpty() && records.size() < 100) records.add(queue.removeFirst().record());
        return records;
    }

    private void run() {
        try {
            while (true) {
                Batch batch = nextBatch();
                if (batch == null) return;
                if (batch.profile()) uploadProfile();
                if (!batch.records().isEmpty()) sendRecords(batch.records(), false);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void uploadProfile() throws InterruptedException {
        try {
            if (profile.pending() && transport.uploadProfile(profile.body)) profile.acknowledge();
        } catch (IOException | RuntimeException ignored) {
            // Retry a failed upload on the next minute without delaying request handling.
        }
    }

    private Map<String, Object> envelope(List<RequestRecord> records) {
        return new LinkedHashMap<>(Map.of("spec", "sp-1", "platform", "server",
                "batch_id", UUID.randomUUID().toString(), "sent_at", Instant.now().toString(),
                "app_version", version, "records", records));
    }

    private void sendRecords(List<RequestRecord> records, boolean flush) throws InterruptedException {
        byte[] body = json.writeValueAsBytes(envelope(records));
        if (body.length <= 65536) {
            int count = records.size();
            if (flush) transport.submit(body, false, () -> settled(count));
            else transport.sendRecords(body, () -> settled(count));
        } else if (records.size() > 1) {
            int middle = records.size() / 2;
            sendRecords(records.subList(0, middle), flush);
            sendRecords(records.subList(middle, records.size()), flush);
        } else {
            transport.countFailure(0); // A single oversized record cannot form a valid wire batch.
            settled(1);
        }
    }

    private synchronized void settled(int count) {
        unconfirmedRecords -= count;
    }

    @Override public void close() {
        if (worker == null) return;
        long deadline = System.nanoTime() + shutdownTimeout.toNanos();
        List<RequestFilter.Observation> remaining;
        synchronized (this) {
            if (draining) return;
            draining = true;
            clock.shutdownNow();
            remaining = List.copyOf(live.keySet());
        }
        // The graceful web-server phase has stopped admission and waited for active requests.
        // Complete observations outside the queue lock so servlet callbacks may win the race.
        remaining.forEach(RequestFilter.Observation::abortOnShutdown);
        synchronized (this) {
            closed = true;
            checkProfile = false;
            notifyAll();
        }
        try {
            List<RequestRecord> records = takeRecords();
            while (!records.isEmpty() && System.nanoTime() < deadline) {
                sendRecords(records, true);
                records = takeRecords();
            }
            long left = deadline - System.nanoTime();
            if (left > 0) worker.join(Duration.ofNanos(left));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (worker.isAlive()) worker.interrupt();
            try {
                transport.close(deadline);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            synchronized (this) {
                queue.clear();
                if (unconfirmedRecords > 0) LOG.warn("쉽앤핑 종료 시 전송 미확인 {}건 폐기", unconfirmedRecords);
            }
        }
    }
}
