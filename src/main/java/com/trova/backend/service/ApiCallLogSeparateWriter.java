package com.trova.backend.service;

import com.trova.backend.entity.ApiCallLog;
import com.trova.backend.repository.ApiCallLogJdbcRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 바깥 트랜잭션과 따로 커밋하는 호출 기록 쓰기. 바깥 트랜잭션이 롤백된 뒤에만 부른다(ApiCallLogService.recordBatch).
 * 새 연결은 INSERT 한 번 동안만 쥔다. 프록시를 거쳐야 REQUIRES_NEW가 적용되므로 별도 빈으로 둔다.
 */
@Component
public class ApiCallLogSeparateWriter {

    private final ApiCallLogJdbcRepository apiCallLogJdbcRepository;

    public ApiCallLogSeparateWriter(ApiCallLogJdbcRepository apiCallLogJdbcRepository) {
        this.apiCallLogJdbcRepository = apiCallLogJdbcRepository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void insertCopies(ApiCallLog row, int count) {
        apiCallLogJdbcRepository.insertCopies(row, count);
    }
}
