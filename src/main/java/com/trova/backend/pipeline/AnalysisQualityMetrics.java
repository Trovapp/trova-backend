package com.trova.backend.pipeline;

import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.recommendation.PlaceNameMatch;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 분석 품질 지표(T89). 분석이 틀려도 에러가 아니라 p95·5xx·단계 시간으로는 안 잡힌다 — 분석 한 건이 끝날 때마다
 * "놓쳤을 가능성"(장소 0곳의 이유, 빠진 후보 수, 카카오 이름 불일치)을 남긴다. 라벨은 platform(3)·outcome(8)뿐이고
 * 영상 ID·주소·사용자는 라벨에 넣지 않는다. 영상별로 맞춰 볼 수 있게 같은 값을 로그 한 줄로도 남긴다(jobId만, 주소 없음).
 * 기록 실패는 분석 결과를 바꾸지 않게 삼킨다.
 */
@Component
public class AnalysisQualityMetrics {

    private static final Logger log = LoggerFactory.getLogger(AnalysisQualityMetrics.class);

    private static final Pattern YOUTUBE = Pattern.compile("(?:youtube(?:-nocookie)?\\.com|youtu\\.be)/", Pattern.CASE_INSENSITIVE);
    private static final Pattern INSTAGRAM = Pattern.compile("instagram\\.com/", Pattern.CASE_INSENSITIVE);

    public enum Platform {
        YOUTUBE, INSTAGRAM, OTHER;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Outcome {
        /** 장소 1곳 이상 저장. */
        PLACES,
        /** 1차가 "장소 영상 아님"으로 판정(NOT_PLACE_CONTENT). */
        ZERO_NOT_TRAVEL,
        /** 1차 후보 0개로 장소 0곳. */
        ZERO_NO_CANDIDATE,
        /** 1차 후보는 있었으나 2차(거르기)·후처리에서 모두 빠져 장소 0곳. */
        ZERO_ALL_DROPPED,
        /** 파이프라인 실행 시간 제한. */
        TIMEOUT,
        /** Gemini 재시도 끝 실패·하루 한도(429)·재시도 안 하는 4xx·응답 형식 복구 실패. */
        GEMINI_FAILED,
        /** 영상·게시물 받기 실패(yt-dlp 실패, 인스타 429, 비공개·삭제, 미디어 없음). */
        DOWNLOAD_FAILED,
        /** 그 밖. */
        ERROR;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }

        boolean zeroPlaces() {
            return this == ZERO_NOT_TRAVEL || this == ZERO_NO_CANDIDATE || this == ZERO_ALL_DROPPED;
        }
    }

    private final MeterRegistry registry;

    public AnalysisQualityMetrics(MeterRegistry registry) {
        this.registry = registry;
        try {
            // 첫 분석 전에도 rate()가 0으로 보이게 고정된 조합(3 × 8 + 3 × 3)만 미리 등록한다. 히스토그램은 켜지 않는다.
            for (Platform platform : Platform.values()) {
                for (Outcome outcome : Outcome.values()) {
                    resultCounter(platform, outcome);
                }
                placesSummary(platform);
                droppedSummary(platform);
                nameMismatchCounter(platform);
            }
        } catch (RuntimeException e) {
            log.warn("분석 품질 지표 등록 실패", e);
        }
    }

    private Counter resultCounter(Platform platform, Outcome outcome) {
        return Counter.builder("trova.analysis.result")
                .description("분석 한 건의 결과. 장소 0곳의 이유와 실패 종류를 나눈다")
                .tags("platform", platform.tag(), "outcome", outcome.tag()).register(registry);
    }

    private DistributionSummary placesSummary(Platform platform) {
        return DistributionSummary.builder("trova.analysis.places")
                .description("분석 한 건이 저장한 장소 수(장소 0곳 판정 포함, 실패 제외)")
                .tag("platform", platform.tag()).register(registry);
    }

    private DistributionSummary droppedSummary(Platform platform) {
        return DistributionSummary.builder("trova.analysis.candidates.dropped")
                .description("1차 후보 수 - 저장한 장소 수. 1차 후보 수를 알고 0 이상일 때만")
                .tag("platform", platform.tag()).register(registry);
    }

    private Counter nameMismatchCounter(Platform platform) {
        return Counter.builder("trova.geocode.name_mismatch")
                .description("카카오 결과 이름이 모델이 낸 어느 이름과도 맞지 않은 장소 수")
                .tag("platform", platform.tag()).register(registry);
    }

    public static Platform platform(String url) {
        if (url == null) {
            return Platform.OTHER;
        }
        if (YOUTUBE.matcher(url).find()) {
            return Platform.YOUTUBE;
        }
        return INSTAGRAM.matcher(url).find() ? Platform.INSTAGRAM : Platform.OTHER;
    }

    /** 파이프라인이 장소 0곳을 냈을 때. 1차 후보 수를 모르면(예전 스크립트) 나눌 근거가 없어 후보 없음으로 둔다. */
    public static Outcome zeroOutcome(Integer candidateCount) {
        return candidateCount != null && candidateCount > 0 ? Outcome.ZERO_ALL_DROPPED : Outcome.ZERO_NO_CANDIDATE;
    }

    /** 분석이 예외로 끝났을 때. 실패 문구의 표식(PlaceExtractionService가 사용자 문구를 고르는 것과 같은 것)과 실패 위치로 나눈다. */
    public static Outcome failureOutcome(Throwable e) {
        String message = e == null || e.getMessage() == null ? "" : e.getMessage();
        PipelineException.Source source = e instanceof PipelineException pipeline
                ? pipeline.source() : PipelineException.Source.OTHER;
        if (message.contains(PipelineRunner.NOT_PLACE_CONTENT_MARKER)) {
            return Outcome.ZERO_NOT_TRAVEL;
        }
        if (source == PipelineException.Source.TIMEOUT) {
            return Outcome.TIMEOUT;
        }
        if (message.contains(PipelineRunner.DAILY_QUOTA_MARKER)) {
            return Outcome.GEMINI_FAILED;
        }
        if (source == PipelineException.Source.DOWNLOAD
                || message.contains(PipelineRunner.SOURCE_RATE_LIMIT_MARKER)
                || message.contains(PipelineRunner.SOURCE_UNAVAILABLE_MARKER)
                || message.contains(PipelineRunner.NO_MEDIA_MARKER)) {
            return Outcome.DOWNLOAD_FAILED;
        }
        if (source == PipelineException.Source.GEMINI) {
            return Outcome.GEMINI_FAILED;
        }
        return Outcome.ERROR;
    }

    /**
     * 카카오 결과 이름이 모델이 낸 이름 후보 중 어느 것과도 같은 곳으로 보이지 않는가. 기준은 지오코딩이 1등을 고를 때 쓰는
     * {@link PlaceNameMatch#matchesSearchedName}(괄호 안·지점 단어·띄어쓰기·기호를 빼고 한쪽이 다른 쪽을 포함) 그대로다.
     * 카카오 이름이 없으면(지역 중심·주소 좌표) 비교하지 않는다.
     */
    public static boolean nameMismatch(List<String> searchedNames, String kakaoName) {
        if (kakaoName == null || searchedNames == null) {
            return false;
        }
        return searchedNames.stream().noneMatch(name -> PlaceNameMatch.matchesSearchedName(name, kakaoName));
    }

    /** 지오코딩 직후(재검토·검증 전, 카카오 1등 기준) 결과에서 이름 불일치 장소 수. 계산 실패는 0. */
    public static int countNameMismatches(List<ExtractedPlace> extracted, List<GeocodingResult> geocoded) {
        try {
            int count = 0;
            for (int i = 0; i < Math.min(extracted.size(), geocoded.size()); i++) {
                if (nameMismatch(extracted.get(i).nameCandidates(), geocoded.get(i).matchedName())) {
                    count++;
                }
            }
            return count;
        } catch (RuntimeException e) {
            log.warn("이름 불일치 계산 실패", e);
            return 0;
        }
    }

    /**
     * 분석 한 건의 끝. places는 저장한 장소 수(장소 0곳 판정이면 무시하고 0, 실패면 null), candidates는 1차 후보 수(모르면 null).
     */
    public void record(Long jobId, Platform platform, Outcome outcome, Integer places, Integer candidates, int nameMismatches) {
        try {
            Integer saved = outcome.zeroPlaces() ? Integer.valueOf(0) : places;
            Integer dropped = dropped(saved, candidates);
            resultCounter(platform, outcome).increment();
            if (saved != null) {
                placesSummary(platform).record(saved);
            }
            if (dropped != null) {
                droppedSummary(platform).record(dropped);
            }
            if (nameMismatches > 0) {
                nameMismatchCounter(platform).increment(nameMismatches);
            }
            log.info("ProcessingJob {} 품질: {}", jobId, logLine(platform, outcome, saved, candidates, nameMismatches));
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 분석 품질 지표 기록 실패", jobId, e);
        }
    }

    static String logLine(Platform platform, Outcome outcome, Integer places, Integer candidates, int nameMismatches) {
        Integer saved = outcome.zeroPlaces() ? Integer.valueOf(0) : places;
        return "platform=" + platform.tag() + " outcome=" + outcome.tag()
                + " places=" + orDash(saved) + " candidates=" + orDash(candidates)
                + " dropped=" + orDash(dropped(saved, candidates)) + " nameMismatch=" + nameMismatches;
    }

    private static Integer dropped(Integer places, Integer candidates) {
        if (places == null || candidates == null || candidates < places) {
            return null;
        }
        return candidates - places;
    }

    private static String orDash(Integer value) {
        return value == null ? "-" : value.toString();
    }
}
