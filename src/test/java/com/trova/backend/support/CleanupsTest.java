package com.trova.backend.support;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CleanupsTest {

    @Test
    void 하나가_실패해도_나머지를_반대_순서로_끝까지_돌리고_실패를_알린다() {
        List<String> ran = new ArrayList<>();
        Cleanups cleanups = new Cleanups();
        cleanups.add(() -> ran.add("사용자"));
        cleanups.add(() -> {
            throw new IllegalStateException("여행 삭제 실패");
        });
        cleanups.add(() -> ran.add("장소"));

        assertThatThrownBy(cleanups::runAll)
                .isInstanceOf(IllegalStateException.class)
                .satisfies(failure -> assertThat(failure.getSuppressed()).extracting(Throwable::getMessage)
                        .containsExactly("여행 삭제 실패"));
        assertThat(ran).containsExactly("장소", "사용자");

        // 한 번 돌린 정리는 다시 돌지 않는다.
        cleanups.runAll();
        assertThat(ran).hasSize(2);
    }
}
