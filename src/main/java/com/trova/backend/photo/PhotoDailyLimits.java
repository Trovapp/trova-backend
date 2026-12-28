package com.trova.backend.photo;

import com.trova.backend.repository.PhotoApiUsageRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 사진 전용 하루 한도(T51). GooglePhotoMonthlyCap과 같은 표(photo_api_usage)에 원자적으로 센다.
 * - 사용자별: 사진 조회 중 외부 호출(국내 새 검색, 해외 사진 파일)이 일어나는 요청 수. 한국 날짜 기준.
 * - 사진용 Gemini 몫: 영상 분석과 같이 쓰는 Gemini 하루 한도 중 사진이 쓸 수 있는 몫. Gemini 리셋(태평양 자정) 기준.
 * 상한에 닿은 뒤에는 다른 한도를 깎지 않도록 hasRoom으로 먼저 보고 마지막에 tryConsume한다.
 */
@Service
public class PhotoDailyLimits {

    private static final ZoneId USER_ZONE = ZoneId.of("Asia/Seoul");
    private static final ZoneId GEMINI_ZONE = ZoneId.of("America/Los_Angeles");

    private final PhotoApiUsageRepository usageRepository;
    private final int userDailyLimit;
    private final int geminiDailyShare;
    private final Clock clock;

    @Autowired
    public PhotoDailyLimits(
            PhotoApiUsageRepository usageRepository,
            @Value("${app.photos.user-daily-limit:20}") int userDailyLimit,
            @Value("${app.photos.gemini-daily-share:200}") int geminiDailyShare
    ) {
        this(usageRepository, userDailyLimit, geminiDailyShare, Clock.systemUTC());
    }

    PhotoDailyLimits(PhotoApiUsageRepository usageRepository, int userDailyLimit, int geminiDailyShare, Clock clock) {
        this.usageRepository = usageRepository;
        this.userDailyLimit = userDailyLimit;
        this.geminiDailyShare = geminiDailyShare;
        this.clock = clock;
    }

    public boolean userHasRoom(Long userId) {
        return used(userKey(userId)) < userDailyLimit;
    }

    public boolean tryConsumeUser(Long userId) {
        return tryReserve(userKey(userId), userDailyLimit);
    }

    public boolean geminiHasRoom() {
        return used(geminiKey()) < geminiDailyShare;
    }

    public boolean tryReserveGemini() {
        return tryReserve(geminiKey(), geminiDailyShare);
    }

    String userKey(Long userId) {
        // usage_key는 varchar(40) — "photo-u:" 8 + 날짜 10 + ":" 1 + long 최대 19자리 = 38.
        return "photo-u:" + LocalDate.now(clock.withZone(USER_ZONE)) + ":" + userId;
    }

    String geminiKey() {
        return "photo-gemini:" + LocalDate.now(clock.withZone(GEMINI_ZONE));
    }

    private int used(String key) {
        return usageRepository.findById(key).map(u -> u.getUsed()).orElse(0);
    }

    private boolean tryReserve(String key, int cap) {
        if (usageRepository.reserve(key, 1, cap) == 1) {
            return true;
        }
        usageRepository.insertIfAbsent(key);
        return usageRepository.reserve(key, 1, cap) == 1;
    }
}
