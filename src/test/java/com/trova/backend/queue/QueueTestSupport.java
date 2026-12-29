package com.trova.backend.queue;

import java.time.Clock;

/** Kafka 대기열 시험에서 함께 쓰는 부품. */
final class QueueTestSupport {

    private QueueTestSupport() {
    }

    static QueuedJobs queuedJobs() {
        return new QueuedJobs(Clock.systemUTC());
    }
}
