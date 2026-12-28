package com.trova.backend.admin.user;

/**
 * 관리자 화면의 여행 이름(#605, ADR 0068). 여행 제목은 사용자가 쓴 글이라(사람 이름·사적인 일정이 들어갈 수 있다) 관리자에게
 * 보이지 않고 번호로만 가리킨다. 관리자 웹이 title 필드를 표시·삭제 확인 글자로 쓰므로 필드는 남기고 값만 바꾼다.
 */
public final class TripLabel {

    private TripLabel() {
    }

    public static String of(Long tripId) {
        return "여행 #" + tripId;
    }
}
