package com.trova.backend.limits;

/** 무거운 경로의 자리가 없어 바로 거절할 때. 컨트롤러 조언(HeavyWorkRejectedHandler)이 503 + Retry-After로 바꾼다. */
public class HeavyWorkRejectedException extends RuntimeException {

    private final String lane;
    private final int retryAfterSeconds;

    public HeavyWorkRejectedException(String lane, int retryAfterSeconds) {
        super("무거운 요청 동시 처리 상한 도달: " + lane, null, false, false);
        this.lane = lane;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public String lane() {
        return lane;
    }

    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
