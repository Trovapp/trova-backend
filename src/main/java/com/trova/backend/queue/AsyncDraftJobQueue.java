package com.trova.backend.queue;

import com.trova.backend.service.TripPlannerService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 지금까지의 방식 그대로 planTaskExecutor(동시 1~2·대기 20)에 넘긴다. 코드 기본값. 줄에 있는 동안은 {@link QueuedJobs}에 남긴다. */
@Component
@ConditionalOnProperty(name = "app.queue.type", havingValue = "async", matchIfMissing = true)
public class AsyncDraftJobQueue implements DraftJobQueue {

    private final TripPlannerService tripPlannerService;
    private final QueuedJobs queuedJobs;

    public AsyncDraftJobQueue(TripPlannerService tripPlannerService, QueuedJobs queuedJobs) {
        this.tripPlannerService = tripPlannerService;
        this.queuedJobs = queuedJobs;
    }

    @Override
    public void enqueue(Long draftId) {
        queuedJobs.submit(QueuedJobs.Kind.DRAFT, draftId, () -> tripPlannerService.process(draftId));
    }
}
