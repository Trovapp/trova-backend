package com.trova.backend.pipeline;

public class PipelineException extends RuntimeException {

    /**
     * 실패가 어디서 났는지(분석 품질 지표 T89). 실패 문구는 stderr 한 줄이라 여러 줄 Gemini 오류나 yt-dlp 오류를 나눌 수 없어,
     * PipelineRunner가 stderr 전체로 정해 둔다. 지표에만 쓰고 실패 문구·처리는 바꾸지 않는다.
     */
    public enum Source { TIMEOUT, DOWNLOAD, GEMINI, OTHER }

    private final Source source;

    public PipelineException(String message) {
        this(message, Source.OTHER);
    }

    public PipelineException(String message, Source source) {
        super(message);
        this.source = source == null ? Source.OTHER : source;
    }

    public PipelineException(String message, Throwable cause) {
        super(message, cause);
        this.source = Source.OTHER;
    }

    public Source source() {
        return source;
    }
}
