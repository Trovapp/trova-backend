package com.trova.backend.photo;

import com.trova.backend.repository.PhotoApiUsageRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;

/**
 * 구글 사진 파일 요청(Place Details Photos, 월 1,000회 무료)의 월 상한(T51). 기본 500은 장소 검색·상세 상한 450과 합쳐
 * 1,000회 안에 들게 정했다(ADR 0079, 예전 900).
 * DB에 원자적으로 세므로 서버를 다시 띄워도 유지되고, 동시 요청에서도 상한을 넘지 않는다.
 * 달은 구글 청구 기준인 태평양 시간으로 나눈다 — 한국 1일 0시는 태평양에서는 아직 지난달이다.
 */
@Service
public class GooglePhotoMonthlyCap {

    static final ZoneId BILLING_ZONE = ZoneId.of("America/Los_Angeles");
    private static final String PREFIX = "google-photo:";

    private final PhotoApiUsageRepository usageRepository;
    private final int monthlyCap;
    private final Clock clock;

    @Autowired
    public GooglePhotoMonthlyCap(
            PhotoApiUsageRepository usageRepository,
            @Value("${app.photos.google-monthly-cap:500}") int monthlyCap
    ) {
        this(usageRepository, monthlyCap, Clock.systemUTC());
    }

    GooglePhotoMonthlyCap(PhotoApiUsageRepository usageRepository, int monthlyCap, Clock clock) {
        this.usageRepository = usageRepository;
        this.monthlyCap = monthlyCap;
        this.clock = clock;
    }

    /** 사진 파일 요청 count회를 미리 잡는다. 상한을 넘게 되면 하나도 잡지 않고 false. */
    public boolean tryReserve(int count) {
        if (count <= 0) {
            return true;
        }
        String key = currentKey();
        if (usageRepository.reserve(key, count, monthlyCap) == 1) {
            return true;
        }
        // 이번 달 첫 요청이면 행이 없어서 0이다 — 행을 만들고 한 번만 다시 시도한다.
        usageRepository.insertIfAbsent(key);
        return usageRepository.reserve(key, count, monthlyCap) == 1;
    }

    /** 잡지 않고 남은 양만 본다 — 상한에 닿았으면 사용자 한도를 깎기 전에 멈추려고. */
    public boolean hasRoom(int count) {
        return usedThisMonth() + count <= monthlyCap;
    }

    public int usedThisMonth() {
        return usageRepository.findById(currentKey()).map(u -> u.getUsed()).orElse(0);
    }

    String currentKey() {
        return PREFIX + YearMonth.now(clock.withZone(BILLING_ZONE));
    }
}
