package com.trova.backend.photo;

/** 후보 이미지를 앱처럼(Referer 없이) 받아 본다 — 받히면 앱에서도 뜨는 주소이고, 받은 바이트는 Gemini에 보낼 축소본이 된다. */
public interface ImageFetcher {

    enum Status {
        /** 200 + image/* + 크기 상한 안. */
        OK,
        /** 주소 자체가 안 되는 경우(404·핫링크 차단·이미지 아님·너무 큼·https 아님·내부 주소) — 다시 해도 같다. */
        REJECTED,
        /** 일시 실패(시간 초과·연결 오류·5xx·429) — 나중에 다시 하면 될 수 있다. */
        FAILED
    }

    record Result(Status status, byte[] bytes) {

        public static Result ok(byte[] bytes) {
            return new Result(Status.OK, bytes);
        }

        public static Result rejected() {
            return new Result(Status.REJECTED, null);
        }

        public static Result failed() {
            return new Result(Status.FAILED, null);
        }

        public boolean isOk() {
            return status == Status.OK;
        }
    }

    Result fetch(String url);
}
