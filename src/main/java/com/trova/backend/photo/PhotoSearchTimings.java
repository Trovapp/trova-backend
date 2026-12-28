package com.trova.backend.photo;

import java.util.EnumMap;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 장소 사진 새 검색 한 번이 어느 단계에서 시간을 썼는지(T83 원인 분석). 검색이 끝나면 PlacePhotoService가 한 줄로 남긴다.
 * 복제 측정에서 카카오·Gemini 시간은 외부 호출 관문 기록으로 보이지만 이미지 받기·줄이기와 실행기 대기는 보이지 않아,
 * 0.125 CPU에서 검색이 20~75초 걸린 까닭(CPU 대기인지 네트워크인지)을 나눌 수 없었다
 * (docs/memory-diet/07-memory-aware-limits/README.md "ABBA 1차 결과와 원인"). 검색 스레드 하나에서만 쓴다.
 */
public final class PhotoSearchTimings {

    /** 단계 — 요약에 이 순서로 나온다. */
    public enum Stage {
        QUEUE("실행기 대기"), LIMITS("한도 확인"), NAME("이름 보정"), IMAGE_SEARCH("이미지 검색"), FETCH("이미지 받기"),
        DOWNSCALE("줄이기"), GEMINI("Gemini"), SAVE("저장");

        private final String label;

        Stage(String label) {
            this.label = label;
        }
    }

    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final LongSupplier nanoClock;
    private final long startNanos;
    private final Map<Stage, Long> nanos = new EnumMap<>(Stage.class);
    private final Map<Stage, Integer> counts = new EnumMap<>(Stage.class);

    public PhotoSearchTimings() {
        this(System::nanoTime);
    }

    PhotoSearchTimings(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.startNanos = nanoClock.getAsLong();
    }

    /** 작업을 돌리고 걸린 시간을 그 단계에 더한다(예외로 끝나도 센다). */
    public <T> T time(Stage stage, Supplier<T> work) {
        long start = nanoClock.getAsLong();
        try {
            return work.get();
        } finally {
            add(stage, nanoClock.getAsLong() - start);
        }
    }

    /** 만든 때부터 지금까지를 실행기 대기로 적는다 — 검색 스레드가 일을 시작할 때 한 번 부른다. */
    public void markQueued() {
        add(Stage.QUEUE, nanoClock.getAsLong() - startNanos);
    }

    public void add(Stage stage, long elapsedNanos) {
        nanos.merge(stage, Math.max(0, elapsedNanos), Long::sum);
        counts.merge(stage, 1, Integer::sum);
    }

    public long now() {
        return nanoClock.getAsLong();
    }

    public long millis(Stage stage) {
        return nanos.getOrDefault(stage, 0L) / NANOS_PER_MILLI;
    }

    public int count(Stage stage) {
        return counts.getOrDefault(stage, 0);
    }

    public long totalMillis() {
        return (nanoClock.getAsLong() - startNanos) / NANOS_PER_MILLI;
    }

    /** 예: "실행기 대기 5ms · 이미지 검색 90ms · 이미지 받기 1000ms(2회) · Gemini 2980ms · 합계 4075ms". 안 쓴 단계는 뺀다. */
    public String summary() {
        StringJoiner line = new StringJoiner(" · ");
        for (Stage stage : Stage.values()) {
            int count = count(stage);
            if (count == 0) {
                continue;
            }
            line.add(stage.label + " " + millis(stage) + "ms" + (count > 1 ? "(" + count + "회)" : ""));
        }
        line.add("합계 " + totalMillis() + "ms");
        return line.toString();
    }
}
