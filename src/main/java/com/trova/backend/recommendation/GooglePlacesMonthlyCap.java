package com.trova.backend.recommendation;

import com.trova.backend.limits.UsageCounter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;

/**
 * Google Places 텍스트 검색·주변 검색·상세 조회의 서버 전체 월 상한(ADR 0079). 사진 파일 상한(GooglePhotoMonthlyCap)과
 * 같은 표·같은 방식으로 DB에 원자적으로 센다. 서버를 다시 띄워도 남고, 동시 요청에서도 상한을 넘지 않는다.
 * 달은 구글 청구 기준인 태평양 시간으로 나눈다.
 */
@Service
public class GooglePlacesMonthlyCap {

    private static final ZoneId BILLING_ZONE = ZoneId.of("America/Los_Angeles");

    private final UsageCounter counter;
    private final int monthlyCap;
    private final Clock clock;

    @Autowired
    public GooglePlacesMonthlyCap(UsageCounter counter, @Value("${app.google.places-monthly-cap:450}") int monthlyCap) {
        this(counter, monthlyCap, Clock.systemUTC());
    }

    GooglePlacesMonthlyCap(UsageCounter counter, int monthlyCap, Clock clock) {
        this.counter = counter;
        this.monthlyCap = monthlyCap;
        this.clock = clock;
    }

    /** HTTP 요청 한 번을 잡는다. 상한에 닿았으면 false. */
    public boolean tryReserve() {
        return counter.tryReserve(currentKey(), 1, monthlyCap);
    }

    public int usedThisMonth() {
        return counter.used(currentKey());
    }

    String currentKey() {
        return "google-places:" + YearMonth.now(clock.withZone(BILLING_ZONE));
    }
}
