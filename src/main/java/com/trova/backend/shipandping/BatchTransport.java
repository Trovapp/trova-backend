package com.trova.backend.shipandping;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The request worker makes the first record attempt. Waiting for a retry never occupies it. */
final class BatchTransport {
    private static final int MAX_ATTEMPTS = 4;
    private static final int MAX_RECEIPT_BYTES = 8192;
    private static final Set<String> RESOURCE_FIELDS = Set.of("process_cpu_pct", "system_cpu_pct", "mem_used_pct",
            "steal_pct", "gc_pause_ms", "busy_threads", "db_pool_in_use", "db_pool_max", "in_flight", "oldest_in_flight_ms");
    private final Semaphore recordRetries = new Semaphore(100);
    private final Semaphore sampleRetries = new Semaphore(60);
    private final ExecutorService background = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final JsonMapper json;
    private final URI endpoint;
    private final String key;
    private final MeterRegistry meters;

    BatchTransport(JsonMapper json, URI endpoint, String key, MeterRegistry meters) {
        this.json = json;
        this.endpoint = endpoint;
        this.key = key;
        this.meters = meters;
    }

    void submit(byte[] body, boolean sample, Runnable settled) {
        background.execute(() -> {
            try {
                deliver(body, sample, settled, true);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
    }

    void sendRecords(byte[] body, Runnable settled) throws InterruptedException {
        deliver(body, false, settled, false);
    }

    private void deliver(byte[] body, boolean sample, Runnable settled, boolean backgroundTask) throws InterruptedException {
        Result result = post(endpoint, body, sample);
        Semaphore slots = sample ? sampleRetries : recordRetries;
        if (!result.retryable() || !slots.tryAcquire()) {
            settled.run();
            return;
        }
        // A worker handing off its first failed POST can continue draining the queue immediately.
        Runnable retry = () -> {
            try {
                Result previous = result;
                for (int attempt = 1; attempt < MAX_ATTEMPTS && previous.retryable(); attempt++) {
                    Thread.sleep(previous.delay(attempt));
                    previous = post(endpoint, body, sample);
                }
                settled.run();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                slots.release();
            }
        };
        if (backgroundTask) {
            retry.run();
        } else {
            try {
                background.execute(retry);
            } catch (RejectedExecutionException shutdownDeadline) {
                slots.release();
                // Keep the record in the count of unconfirmed deliveries at shutdown.
            }
        }
    }

    boolean uploadProfile(byte[] body) throws InterruptedException {
        return post(endpoint.resolve("/v1/profile"), body, false).accepted();
    }

    private record Result(int status, HttpHeaders headers) {
        boolean accepted() { return status >= 200 && status < 300; }

        boolean retryable() { return status == 0 || status == 408 || status == 429 || status >= 500; }

        Duration delay(int failedAttempt) {
            if (status == 429) {
                String value = headers.firstValue("Retry-After").orElse("").trim();
                if (value.matches("[0-9]{1,18}")) return Duration.ofSeconds(Long.parseLong(value));
                try {
                    Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                    Duration remaining = Duration.between(Instant.now(), at);
                    return remaining.isNegative() ? Duration.ZERO : remaining;
                } catch (DateTimeParseException ignored) {
                    // A missing or malformed hint uses the normal retry schedule.
                }
            }
            return Duration.ofSeconds(1L << (failedAttempt - 1));
        }
    }

    private Result post(URI target, byte[] body, boolean sample) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(2))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        ByteArrayOutputStream receipt = new ByteArrayOutputStream();
        Result result;
        try {
            HttpResponse<Void> response = client.send(request, info -> {
                if (!sample || info.statusCode() / 100 != 2) return HttpResponse.BodySubscribers.discarding();
                return HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
                    int room = MAX_RECEIPT_BYTES + 1 - receipt.size();
                    receipt.write(bytes, 0, Math.min(room, bytes.length));
                }));
            });
            result = new Result(response.statusCode(), response.headers());
        } catch (InterruptedException interrupted) {
            countFailure(0);
            throw interrupted;
        } catch (IOException | RuntimeException unavailable) {
            result = new Result(0, null);
        }
        if (!result.accepted()) {
            countFailure(result.status());
        } else if (receipt.size() > 0 && receipt.size() <= MAX_RECEIPT_BYTES) {
            countDroppedFields(receipt.toByteArray());
        }
        return result;
    }

    void countFailure(int status) {
        meters.counter("shipandping.send.failures", "status", Integer.toString(status)).increment();
    }

    private void countDroppedFields(byte[] receipt) {
        try {
            JsonNode fields = json.readTree(receipt).path("dropped_resource_fields");
            if (!fields.isArray()) return;
            Set<String> seen = new HashSet<>();
            for (JsonNode field : fields) {
                if (field.isString() && RESOURCE_FIELDS.contains(field.asString()) && seen.add(field.asString())) {
                    meters.counter("shipandping.resources.dropped", "field", field.asString()).increment();
                }
            }
        } catch (tools.jackson.core.JacksonException ignored) {
            // A 2xx acknowledges the batch even if its optional receipt is unreadable.
        }
    }

    void close(long deadline) throws InterruptedException {
        background.shutdown();
        try {
            background.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } finally {
            background.shutdownNow();
            client.shutdownNow();
        }
    }
}
