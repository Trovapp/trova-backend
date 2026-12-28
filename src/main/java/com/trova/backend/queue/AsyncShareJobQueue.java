package com.trova.backend.queue;

import com.trova.backend.service.PlaceExtractionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 지금까지의 방식 그대로 pipelineTaskExecutor(동시 2·대기 50)에 넘긴다. 운영 기본값.
 * 줄에 있는 동안은 {@link QueuedJobs}에 남겨 멈춘 작업으로 오인되지 않게 한다(ADR 0081).
 */
@Component
@ConditionalOnProperty(name = "app.queue.type", havingValue = "async", matchIfMissing = true)
public class AsyncShareJobQueue implements ShareJobQueue {

    private final PlaceExtractionService placeExtractionService;
    private final QueuedJobs queuedJobs;

    public AsyncShareJobQueue(PlaceExtractionService placeExtractionService, QueuedJobs queuedJobs) {
        this.placeExtractionService = placeExtractionService;
        this.queuedJobs = queuedJobs;
    }

    @Override
    public void enqueue(Long jobId) {
        queuedJobs.submit(QueuedJobs.Kind.SHARE, jobId, () -> placeExtractionService.process(jobId));
    }
}
