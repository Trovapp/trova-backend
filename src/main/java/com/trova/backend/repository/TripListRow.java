package com.trova.backend.repository;

import com.trova.backend.entity.TripMember;

import java.time.LocalDate;

/**
 * 여행 목록(#739) 한 줄 — 여행 하나의 멤버 한 명. 응답에 쓰는 값만 읽는다(여행 머리, 주인 ID, 멤버의 사용자 ID·이름·사진·역할).
 * 엔터티로 읽으면 여행·사용자·멤버의 모든 열(시각 값 포함)을 읽고 객체를 만들었다.
 */
public record TripListRow(Long tripId, String title, LocalDate startDate, LocalDate endDate, Long ownerId,
                          Long memberUserId, String memberNickname, String memberProfileImageUrl, TripMember.Role memberRole) {
}
