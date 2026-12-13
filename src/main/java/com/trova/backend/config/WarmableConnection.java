package com.trova.backend.config;

import java.io.IOException;

/** 서버 시작 뒤 과금 없는 요청으로 미리 연결을 맺어 둘 수 있는 외부 API 클라이언트(T85). */
public interface WarmableConnection {

    /** 로그에 남길 이름. */
    String connectionName();

    /** API 키 없이 요청을 보내 연결만 맺어 둔다. 서버가 돌려준 상태 코드를 돌려준다. */
    int warmUpConnection() throws IOException, InterruptedException;
}
