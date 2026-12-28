package com.trova.backend.queue;

import com.trova.backend.service.TripReplanJobService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 지금까지의 방식 그대로 replanTaskExecutor에 넘긴다. 코드 기본값. 줄에 있는 동안은 {@link QueuedJobs}에 남긴다. */
@Component
@ConditionalOnProperty(name = "app.queue.type", havingValue = "async", matchIfMissing = true)
public class AsyncReplanJobQueue implements ReplanJobQueue {

    private final TripReplanJobService tripReplanJobService;
    private final QueuedJobs queuedJobs;

    public AsyncReplanJobQueue(TripReplanJobService tripReplanJobService, QueuedJobs queuedJobs) {
        this.tripReplanJobService = tripReplanJobService;
        this.queuedJobs = queuedJobs;
    }

    @Override
    public void enqueue(Long jobId) {
        queuedJobs.submit(QueuedJobs.Kind.REPLAN, jobId, () -> tripReplanJobService.process(jobId));
    }
}
