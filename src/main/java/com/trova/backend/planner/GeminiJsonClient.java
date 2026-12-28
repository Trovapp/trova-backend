package com.trova.backend.planner;

import java.util.List;
import java.util.Optional;

/**
 * 일정 에이전트용 Gemini 호출 — JSON으로만 답하게 하고(responseMimeType), 429·5xx는 짧게 다시 시도한다.
 * 호출마다 api_call_logs에 operation 이름으로 시간·토큰을 남긴다(eval에서 요청당 호출 수·토큰을 센다).
 */
public interface GeminiJsonClient {

    /** 실패하거나(재시도 후에도) 응답이 비면 빈 값 — 호출하는 쪽이 코드 규칙으로 대신한다. */
    Optional<String> generateJson(String prompt, String operation);

    /**
     * 이미지(JPEG 바이트)를 함께 보낸다(장소 사진 고르기, T51). 재시도·기록은 위와 같다(ADR 0020 — 재시도는 한 곳에서만).
     * 테스트용 람다 구현이 깨지지 않게 기본 구현을 둔다.
     */
    default Optional<String> generateJson(String prompt, List<byte[]> jpegImages, String operation) {
        throw new UnsupportedOperationException("이미지 입력을 지원하지 않는 구현");
    }
}
