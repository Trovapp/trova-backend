package com.trova.backend.support;

import java.util.ArrayList;
import java.util.List;

/**
 * 시험 정리 작업 목록(T104). 등록한 반대 순서로 돌리고, 하나가 실패해도 나머지를 끝까지 돌린 뒤 실패를 모아 알린다.
 * 하나가 실패했을 때 나머지를 건너뛰면 사용자·여행이 남아 다음 시험이 엉뚱하게 실패했다.
 */
public final class Cleanups {
    private final List<Runnable> tasks = new ArrayList<>();

    public void add(Runnable task) {
        tasks.add(task);
    }

    public void runAll() {
        List<Runnable> pending = new ArrayList<>(tasks.reversed());
        tasks.clear();
        IllegalStateException failures = null;
        for (Runnable task : pending) {
            try {
                task.run();
            } catch (RuntimeException failure) {
                if (failures == null) failures = new IllegalStateException("시험 정리 중 실패가 있었다");
                failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }
}
