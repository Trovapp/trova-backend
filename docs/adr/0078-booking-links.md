# 0078 예약 연결: 링크 틀은 서버 설정으로 내려 주고, 예약 표시는 여행 장소 칸에 둔다

- 날짜 2026-12-21
- 상태 제안(T98, 초안 PR). 앱(trova-app T74)과 같은 계약으로 진행한다.
- 근거: trova-app 기획서 `docs/specs/2026-12-21-booking-links.md`(브랜치 `docs/booking-links-spec`, PR #321) 5·6·9·12절. 정책 P1~P10은 사용자가 2026-12-21 확정했다.
- 관련: [0055](0055-space-tag-reuse.md)(nullable 칸은 ddl-auto와 참고 DDL), [0062](0062-user-list-cache.md)(목록 캐시)

## 결정

1. `GET /api/booking-links`가 업체 목록과 링크 틀을 내려 준다. 로그인 없이 읽고 `Cache-Control: max-age=86400, public`이다.
   - 업체와 순서는 기획서 5.2 확정 조합을 코드(`BookingLinksController`)에 둔다. 앱은 종류(`LODGING`, `TOUR`, `RESTAURANT`)와 국내외(`DOMESTIC`, `OVERSEAS`)로 거른 뒤 첫 업체를 대표 버튼에 쓴다(P3, P4).
   - 제휴 번호는 환경 변수(`APP_BOOKING_AGODA_CID`, `APP_BOOKING_BOOKING_AID`, `APP_BOOKING_KLOOK_AID`)에서 읽는다. 기본은 빈 값이고 비면 `affiliateId: null`이다. 제휴 번호는 주소에 보이는 값이라 비밀값이 아니다.
   - 제휴 칸 이름을 모르는 업체(마이리얼트립)와 제휴가 없는 업체는 `affiliateParam`과 `affiliateId`를 모두 null로 둔다.
2. 장소 응답(영상 장소, 여행 장소)에 `domestic`을 더한다. `photo/KoreaRegion`의 주소 우선, 좌표 다각형 판정을 쓰되 주소도 좌표도 없으면 null이다(`domesticOrNull`). 사진 쪽 `isDomestic`은 모르면 false라 그대로 두었다.
3. 초안 JSON에 `lodgingHints`를 더하고 `lodging` 문자열은 그대로 둔다(예전 앱 호환). 같은 규칙(그날 마지막 장소에서 가장 가까운 영상 숙소, 없으면 미정)으로 함께 만든다. 체크인 날짜는 앱이 `startDate`와 `day`로 계산한다.
4. 여행 장소에 `booked_at`, `booked_by_user_id`(FK 없음)를 더하고 `PATCH /api/trip-places/{id}/details`의 `booked`로 바꾼다.
   - `booked`가 없으면 예약 표시를 건드리지 않는다(예전 앱). 이미 같은 상태면 처음 체크한 사람과 시각을 남긴다.
   - 푸는 것은 체크한 사람과 여행 주인만(P6). 다른 사람이면 403 `BOOKING_UNMARK_FORBIDDEN`과 앱에 그대로 띄울 문구.
   - 여행 버전(`If-Match`) 충돌 검사와 장소 `@Version`은 다른 수정과 같다.
   - 실시간 알림은 `PLACE_BOOKED`, `PLACE_UNBOOKED` 종류에 `booking`(장소 번호, 시각 문자열, 체크한 사람 번호와 표시 이름)을 싣는다. 다른 알림에는 이 칸이 없다. 이벤트는 모르는 칸을 무시하게 해 배포 사이 Kafka 메시지를 버리지 않는다.
   - 공유 링크 읽기 화면 응답에는 예약 표시를 넣지 않는다(기획서 9.3).

## 고른 이유

- 링크 틀: 서버 설정(A), 앱 코드(B), 서버 경유 주소(C) 중 A. 제휴 번호를 넣거나 업체를 빼는 데 앱 업데이트가 필요 없고, C처럼 서버 장애가 예약 버튼을 막지 않는다(기획서 6.1).
- 제휴 번호 저장: 환경 변수와 DB 표 중 환경 변수. 업체가 몇 곳뿐이고 바꾸는 일이 드물다. 관리 화면이 필요해지면 DB로 옮긴다.
- 예약 표시 저장: 서버 칸과 기기 저장 중 서버 칸. 함께 편집하는 사람이 같은 숙소를 두 번 예약하는 일을 막고, 웹과 앱이 같은 값을 본다(기획서 9.1).
- 체크한 사람 이름: 상세 조회는 같은 쿼리에서 사용자 이름만 left join으로 읽는다(쿼리 수 그대로). 정보 수정 응답은 본인이면 로그인한 사용자 이름, 남이면 이름 한 칸만 읽는다.
- 스키마: 이 레포는 Flyway가 없어 0055와 같이 `ddl-auto: update`에 맡기고 참고 DDL을 `db/supabase/trip_place_booking.sql`에 둔다. 기존 행은 null(미예약)이다.

## 확인하지 못한 것

- 공개 주소 확인(2026-12-21, 읽기만): 마이리얼트립 `search?q=`는 검색어가 쓰인다(`keyword=`는 결과 없음). 아고다(빈 본문), 클룩(403), 부킹닷컴(빈 본문), 네이버 지도(가져오기 거부), 구글 지도(앱 껍데기만)는 확인하지 못했다. 응답에서 빼지 않고 PR에 적어 매니저가 정한다.
- 클룩 `aid`, 아고다 지역 검색 주소는 기획서에서도 가정이다.
