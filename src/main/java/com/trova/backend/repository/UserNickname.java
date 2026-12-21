package com.trova.backend.repository;

/** 사용자 번호와 표시 이름 한 쌍(예약 표시를 한 사람의 이름을 여러 장소에 한 번에 채울 때). */
public record UserNickname(Long id, String nickname) {
}
