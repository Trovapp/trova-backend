package com.trova.backend.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.entity.ApiCallLog;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.shipandping.RequestIoTime;
import com.trova.backend.repository.ApiCallLogJdbcRepository;
import com.trova.backend.repository.ApiCallLogRepository;
import com.trova.backend.repository.CandidateFactsJdbcRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 유료 전환 가능성이 있는 외부 API(Gemini, 카카오 등) 호출 1건당 지연시간·토큰·성공여부를
 * 기록한다. 무료 티어를 쓰고 있어도 기록해서, 나중에 트래픽당 예상 비용을 계산할 근거로
 * 남긴다. 저장 실패를 다루는 방식은 메서드마다 다르다: recordBatch는 예외를 삼키고 경고 로그만 남기고,
 * record·recordCall은 저장 실패를 호출자에게 던진다 — 기록 실패가 본 동작을 막지 않게 하는 것은 호출자 몫이다
 * (예: 빈 시간 추천·대안 장소의 Google 검색 기록은 호출자가 잡아 검색 실패처럼 처리한다).
 *
 * DB 기록과 별도로 Micrometer 지표(trova.api_call)도 같이 남겨서, Postgres를 직접
 * 조회하지 않아도 Grafana에서 호출 현황을 바로 볼 수 있게 한다.
 */
@Service
public class ApiCallLogService {

    private static final Logger log = LoggerFactory.getLogger(ApiCallLogService.class);
    private static final String MARKER_PREFIX = "TROVA_API_LOG:";
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final ApiCallLogRepository apiCallLogRepository;
    private final ApiCallLogJdbcRepository apiCallLogJdbcRepository;
    private final MeterRegistry meterRegistry;
    private final ApiCallLogSeparateWriter separateWriter;
    // 파이썬이 이미 보낸 Gemini 생성 호출을 서버 전체 하루 몫에 더한다(ADR 0079). null이면 더하지 않는다(단위 테스트).
    private final GeminiDailyBudget geminiBudget;

    public ApiCallLogService(
            ApiCallLogRepository apiCallLogRepository,
            ApiCallLogJdbcRepository apiCallLogJdbcRepository,
            MeterRegistry meterRegistry,
            ApiCallLogSeparateWriter separateWriter
    ) {
        this(apiCallLogRepository, apiCallLogJdbcRepository, meterRegistry, separateWriter, null);
    }

    @Autowired
    public ApiCallLogService(
            ApiCallLogRepository apiCallLogRepository,
            ApiCallLogJdbcRepository apiCallLogJdbcRepository,
            MeterRegistry meterRegistry,
            ApiCallLogSeparateWriter separateWriter,
            GeminiDailyBudget geminiBudget
    ) {
        this.apiCallLogRepository = apiCallLogRepository;
        this.apiCallLogJdbcRepository = apiCallLogJdbcRepository;
        this.meterRegistry = meterRegistry;
        this.separateWriter = separateWriter;
        this.geminiBudget = geminiBudget;
    }

    /**
     * 같은 외부 호출이 여러 건으로 세어질 때(예: 묶음 임베딩은 무료 한도를 문장 수로 셈) 기록을 count줄 남기되,
     * DB에는 묶음 INSERT 한 번으로 보낸다(#79). 기록 실패가 본 동작을 막지 않도록 예외는 삼킨다.
     * 바깥 트랜잭션 안이면 그 트랜잭션과 함께 커밋하고, 롤백되면 롤백이 끝난 뒤 따로 다시 남긴다(T106).
     */
    public void recordBatch(String provider, String operation, long latencyMs, boolean success, String errorMessage, int count) {
        if (count <= 0) {
            return;
        }
        RequestIoTime.recordExternal(provider, latencyMs);
        ApiCallLog row = new ApiCallLog(provider, operation, null, latencyMs, success, errorMessage, null, null, null);
        try {
            apiCallLogJdbcRepository.insertCopies(row, count);
        } catch (Exception e) {
            log.warn("호출 기록 묶음 저장 실패: {} {} {}줄", provider, operation, count, e);
        }
        keepIfRolledBack(row, count);
        Timer timer = Timer.builder("trova.api_call")
                .tag("provider", provider)
                .tag("operation", operation)
                .tag("success", String.valueOf(success))
                .register(meterRegistry);
        for (int i = 0; i < count; i++) {
            timer.record(latencyMs, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 외부 호출은 이미 나갔으므로 바깥 트랜잭션이 롤백돼도 기록은 남아야 무료 한도 사용량이 실제와 맞다(T106). 예를 들어 장소 담기가
     * 임베딩을 만든 뒤 여행 삭제와 겹쳐 404로 끝나면 같은 트랜잭션의 기록 INSERT도 함께 롤백됐다.
     * 롤백이 끝난 뒤(afterCompletion) 새 트랜잭션으로 같은 줄을 다시 넣는다. 커밋되면 아무것도 하지 않아 두 번 세지 않는다.
     * 호출 직후 매번 REQUIRES_NEW로 넣지 않은 이유: 정상 경로까지 요청 하나가 연결을 둘 쥐게 된다. 이 방식은 드문 롤백 경로에서만
     * INSERT 한 번 동안 연결을 하나 더 쓴다(바깥 연결은 afterCompletion 뒤에 반납된다).
     */
    private void keepIfRolledBack(ApiCallLog row, int count) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) {
                    return;
                }
                try {
                    separateWriter.insertCopies(row, count);
                } catch (Exception e) {
                    log.warn("롤백 뒤 호출 기록 저장 실패: {} {} {}줄", row.getProvider(), row.getOperation(), count, e);
                }
            }
        });
    }

    /**
     * 토큰·재시도 정보가 없는 외부 호출 한 건을 남긴다 — record(..., null, null, null)와 같은 줄을 저장하지만, JPA save의
     * 트랜잭션(INSERT 뒤 COMMIT 왕복) 없이 자동 커밋 INSERT 한 번으로 보낸다(T82, 응답을 기다리는 빈 시간 추천·대안 장소의
     * Google 검색 기록). 저장 실패는 record처럼 호출자에게 던진다. 바깥 트랜잭션이 있으면 그 안에서 실행된다.
     */
    public void recordCall(String provider, String operation, long latencyMs, boolean success, String errorMessage) {
        RequestIoTime.recordExternal(provider, latencyMs);
        apiCallLogJdbcRepository.insertCopies(new ApiCallLog(
                provider, operation, null, latencyMs, success, errorMessage, null, null, null), 1);
        Timer.builder("trova.api_call")
                .tag("provider", provider)
                .tag("operation", operation)
                .tag("success", String.valueOf(success))
                .register(meterRegistry)
                .record(latencyMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 성공한 외부 호출 한 건의 기록 줄을 만들되 아직 저장하지 않는다(T84) — 호출자가 다음 SQL(CandidateFactsJdbcRepository.findKnown)에
     * 붙여 보내 DB 왕복을 하나 줄인다. 외부 호출 시간(RequestIoTime)은 recordCall처럼 지금 남긴다. 그 뒤 반드시
     * pendingStored(붙여 저장됨) 또는 storePending(따로 저장) 중 하나를 부른다 — 둘을 합치면 recordCall과 같은 줄·같은 지표다.
     */
    public CandidateFactsJdbcRepository.CallLogRow pendingSuccess(String provider, String operation, long latencyMs) {
        RequestIoTime.recordExternal(provider, latencyMs);
        return new CandidateFactsJdbcRepository.CallLogRow(provider, operation, latencyMs, LocalDateTime.now());
    }

    /** pendingSuccess 줄이 다른 SQL과 함께 저장됐다 — recordCall의 지표 부분. */
    public void pendingStored(CandidateFactsJdbcRepository.CallLogRow row) {
        successTimer(row).record(row.latencyMs(), TimeUnit.MILLISECONDS);
    }

    /** pendingSuccess 줄을 붙여 보내지 못했다 — recordCall처럼 자동 커밋 INSERT 한 번으로 저장한다. 저장 실패는 던진다. */
    public void storePending(CandidateFactsJdbcRepository.CallLogRow row) {
        apiCallLogJdbcRepository.insertCopies(new ApiCallLog(
                row.provider(), row.operation(), null, row.latencyMs(), true, null, null, null, null), 1);
        pendingStored(row);
    }

    private Timer successTimer(CandidateFactsJdbcRepository.CallLogRow row) {
        return Timer.builder("trova.api_call")
                .tag("provider", row.provider())
                .tag("operation", row.operation())
                .tag("success", "true")
                .register(meterRegistry);
    }

    public void record(
            String provider, String operation, Long jobId, long latencyMs, boolean success,
            String errorMessage, Integer promptTokens, Integer responseTokens, Integer totalTokens
    ) {
        record(provider, operation, jobId, latencyMs, success, errorMessage, promptTokens, responseTokens, totalTokens, null, null);
    }

    /** attempts·waitedMs: 파이프라인/Java Gemini 호출의 시도 횟수와 재시도 대기 합(#257). 모르면 null. */
    public void record(
            String provider, String operation, Long jobId, long latencyMs, boolean success,
            String errorMessage, Integer promptTokens, Integer responseTokens, Integer totalTokens,
            Integer attempts, Long waitedMs
    ) {
        record(provider, operation, jobId, latencyMs, success, errorMessage, promptTokens, responseTokens, totalTokens,
                attempts, waitedMs, null);
    }

    /** tokenDetail: Gemini 생각·캐시·영상 토큰(#317). 모르면 null. */
    public void record(
            String provider, String operation, Long jobId, long latencyMs, boolean success,
            String errorMessage, Integer promptTokens, Integer responseTokens, Integer totalTokens,
            Integer attempts, Long waitedMs, ApiCallLog.TokenDetail tokenDetail
    ) {
        RequestIoTime.recordExternal(provider, latencyMs);
        apiCallLogRepository.save(new ApiCallLog(
                provider, operation, jobId, latencyMs, success, errorMessage,
                promptTokens, responseTokens, totalTokens).withRetry(attempts, waitedMs).withTokenDetail(tokenDetail));

        Timer.builder("trova.api_call")
                .tag("provider", provider)
                .tag("operation", operation)
                .tag("success", String.valueOf(success))
                .register(meterRegistry)
                .record(latencyMs, TimeUnit.MILLISECONDS);
        // trova.api_call은 성공·실패만 보여 429·일시 오류 재시도가 안 보였다(분석 품질 지표 T89). 시도 횟수를 아는 호출만 센다.
        if (attempts != null && attempts > 1) {
            Counter.builder("trova.api_call.retries")
                    .description("외부 호출 재시도 횟수(시도 횟수 - 1). 429와 5xx·네트워크 오류는 나누지 않는다")
                    .tag("provider", provider)
                    .tag("operation", operation)
                    .register(meterRegistry)
                    .increment(attempts - 1);
        }
    }

    /**
     * Python 파이프라인 스크립트가 stderr에 {@code TROVA_API_LOG:{...json...}} 형태로 남긴
     * 줄만 골라 파싱해서 저장한다. 마커가 없는 일반 로그 줄은 무시하고, JSON이 깨진 줄은
     * 경고만 남기고 건너뛴다(다른 줄 처리에는 영향 없음).
     */
    public void recordFromStderr(String stderrContent, Long jobId) {
        int geminiAttempts = recordLines(stderrContent, jobId);
        if (geminiBudget != null && geminiAttempts > 0) {
            try {
                geminiBudget.recordAnalysis(geminiAttempts);
            } catch (Exception e) {
                log.warn("Gemini 하루 몫에 파이프라인 호출 {}회를 더하지 못함", geminiAttempts, e);
            }
        }
    }

    /**
     * 부가 기능(태깅·리뷰 요약·일정 생성)의 파이썬 기록을 남기고, 시작 전에 부가 몫으로 잡아 둔 reservedCalls와 실제 Gemini 시도 수의
     * 차이를 맞춘다(ADR 0079). 기록이 없으면(stderr가 비었으면) 부르지 못한 것으로 보고 잡아 둔 몫을 돌려준다.
     */
    public void recordExtraFromStderr(String stderrContent, Long jobId, int reservedCalls) {
        int geminiAttempts = recordLines(stderrContent, jobId);
        if (geminiBudget != null) {
            try {
                geminiBudget.settleExtra(reservedCalls, geminiAttempts);
            } catch (Exception e) {
                log.warn("Gemini 부가 몫 맞추기 실패: 잡음 {}회, 실제 {}회", reservedCalls, geminiAttempts, e);
            }
        }
    }

    private int recordLines(String stderrContent, Long jobId) {
        if (stderrContent == null || stderrContent.isBlank()) {
            return 0;
        }

        int geminiAttempts = 0;
        for (String line : stderrContent.split("\\R")) {
            if (!line.startsWith(MARKER_PREFIX)) {
                continue;
            }

            String json = line.substring(MARKER_PREFIX.length());
            try {
                LogLinePayload payload = MAPPER.readValue(json, LogLinePayload.class);
                if ("gemini".equals(payload.provider())) {
                    geminiAttempts += payload.attempts() == null ? 1 : Math.max(1, payload.attempts());
                }
                record(
                        payload.provider(), payload.operation(), jobId, payload.latencyMs(), payload.success(),
                        payload.errorMessage(), payload.promptTokens(), payload.responseTokens(), payload.totalTokens(),
                        payload.attempts(), payload.waitedMs(), payload.tokenDetail());
            } catch (Exception e) {
                log.warn("API 호출 로그 줄 파싱 실패, 건너뜁니다: {}", json, e);
            }
        }
        return geminiAttempts;
    }

    private record LogLinePayload(
            String provider, String operation, long latencyMs, boolean success, String errorMessage,
            Integer promptTokens, Integer responseTokens, Integer totalTokens, Integer attempts, Long waitedMs,
            Integer thoughtsTokens, Integer cachedTokens, Integer videoTokens
    ) {
        ApiCallLog.TokenDetail tokenDetail() {
            if (thoughtsTokens == null && cachedTokens == null && videoTokens == null) {
                return null;
            }
            return new ApiCallLog.TokenDetail(thoughtsTokens, cachedTokens, videoTokens);
        }
    }
}
