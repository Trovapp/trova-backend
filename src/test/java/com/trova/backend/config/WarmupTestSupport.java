package com.trova.backend.config;

import java.time.Duration;
import java.util.List;

/**
 * 다른 패키지의 연결 재사용 테스트가 ExternalConnectionWarmup을 운영과 같은 비율로 돌리게 돕는다(T85).
 *
 * JDK HttpClient의 유지 시간(jdk.httpclient.keepalive.timeout)은 JVM 전체 static이라 테스트마다 줄일 수 없다.
 * 그래서 유지 시간·유지 주기·요청 간격을 같은 비율({@link #SCALE}분의 1)로 줄이고, 유지 시간은 시험 서버가 쉬는 연결을 닫는 시간으로 흉내 낸다.
 */
public final class WarmupTestSupport {

    /** 30초 → 3초, 24초 → 2.4초, 2분 → 12초. */
    public static final long SCALE = 10;

    private WarmupTestSupport() {
    }

    /** 줄인 연결 유지 시간(JDK 기본값 기준). */
    public static Duration scaledKeepAlive() {
        return ExternalConnectionWarmup.JDK_DEFAULT_KEEPALIVE.dividedBy(SCALE);
    }

    /** 줄인 유지 주기(운영 기본값 기준). */
    public static Duration scaledInterval() {
        return ExternalConnectionWarmup.DEFAULT_INTERVAL.dividedBy(SCALE);
    }

    public static Duration scaled(Duration real) {
        return real.dividedBy(SCALE);
    }

    /** 켜진 예열기. 스케줄러는 쓰지 않고 테스트가 {@link #idleWithKeepAlive}로 주기를 직접 돌린다(요청이 겹치지 않게). */
    public static ExternalConnectionWarmup warmup(WarmableConnection connection) {
        return new ExternalConnectionWarmup(List.of(connection), true, scaledInterval());
    }

    public static void warmUpAll(ExternalConnectionWarmup warmup) {
        warmup.warmUpAll();
    }

    /** gap 동안 쉬면서 유지 주기마다 유지 요청을 한 번씩 보낸다. 보낸 수를 돌려준다. */
    public static int idleWithKeepAlive(ExternalConnectionWarmup warmup, Duration gap) throws InterruptedException {
        long interval = scaledInterval().toMillis();
        long deadline = System.nanoTime() + gap.toNanos();
        int sent = 0;
        while (true) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000;
            if (remaining <= 0) {
                return sent;
            }
            Thread.sleep(Math.min(interval, remaining));
            if (System.nanoTime() >= deadline) {
                return sent;
            }
            warmup.keepAliveOnce();
            sent++;
        }
    }
}
