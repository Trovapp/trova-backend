package com.trova.backend.controller;

import com.trova.backend.entity.Bookmark;
import com.trova.backend.entity.BookmarkFolder;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.Notification;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripDraft;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.repository.BookmarkFolderRepository;
import com.trova.backend.repository.BookmarkRepository;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.NotificationRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.TripDraftRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S1 사용자 흐름(홈 8개 + 여행 화면 읽기·쓰기)의 요청 하나가 DB와 몇 번 오가는지 센다(T94, ADR 0076).
 * 운영 DB는 왕복 한 번이 약 31ms라 쿼리 실행보다 왕복 수가 응답 시간을 정한다.
 *
 * <p>왕복 수 = SQL 수 + 트랜잭션 수. Postgres 드라이버는 트랜잭션의 BEGIN을 첫 SQL과 같이 보내고 COMMIT은 따로 보낸다.
 * 트랜잭션 없이(자동 커밋) 보낸 SQL은 한 번에 끝난다. SQL은 Hibernate가 준비한 문장, 트랜잭션은 Hibernate가 끝낸
 * 트랜잭션(Spring 트랜잭션 포함), 연결은 Hibernate가 풀에서 빌린 횟수다. 운영처럼 요청마다 트랜잭션이 없는 상태를
 * 보려고 테스트 트랜잭션을 쓰지 않는다. 목록 재사용(ADR 0062)은 첫 조회(재사용 없음)에서 잰다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class S1RoundTripCountTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private UserRepository userRepository;
    @Autowired private TripRepository tripRepository;
    @Autowired private ItineraryRepository itineraryRepository;
    @Autowired private TripPlaceRepository tripPlaceRepository;
    @Autowired private PlaceRepository placeRepository;
    @Autowired private BookmarkRepository bookmarkRepository;
    @Autowired private BookmarkFolderRepository bookmarkFolderRepository;
    @Autowired private NotificationRepository notificationRepository;
    @Autowired private ProcessingJobRepository processingJobRepository;
    @Autowired private TripDraftRepository tripDraftRepository;

    record Count(long statements, long transactions, long connections) {
        long roundTrips() {
            return statements + transactions;
        }
    }

    private record Fixture(String bearer, Long tripId, Long tripPlaceId) {
    }

    /** 홈과 여행 화면이 빈 결과로 일찍 끝나지 않도록 각 목록에 한 줄 이상 만든다. */
    private Fixture fixture() {
        String tag = UUID.randomUUID().toString();
        User user = userRepository.save(new User("google", "s1-rt-" + tag, "왕복", null));
        LocalDate start = LocalDate.now().plusDays(30);
        Trip trip = tripRepository.save(new Trip(user, "왕복여행", start, start.plusDays(1)));
        Itinerary day = itineraryRepository.save(new Itinerary(trip, 1, start));
        TripPlace first = tripPlaceRepository.save(new TripPlace(day, "장소1", "서귀포", "cafe",
                33.2, 126.5, null, null, 0, PlaceSource.NORMAL, null));
        tripPlaceRepository.save(new TripPlace(day, "장소2", "서귀포", "cafe",
                33.3, 126.6, null, null, 1, PlaceSource.NORMAL, null));
        notificationRepository.save(new Notification(user, day, "비소식", "우산", 0.7, first.getId()));

        Place place = placeRepository.save(new Place("s1-rt-" + tag, "찜장소", "cafe",
                4.5, 10, null, 33.4, 126.5, "제주시"));
        BookmarkFolder folder = bookmarkFolderRepository.save(new BookmarkFolder(user, "폴더", "#ff0000"));
        Bookmark bookmark = new Bookmark(user, place);
        bookmark.applyFolder(folder);
        bookmarkRepository.save(bookmark);

        ProcessingJob pending = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/" + tag, SourcePlatform.YOUTUBE));
        assertThat(pending.getStatus()).isEqualTo(JobStatus.PENDING);
        ProcessingJob done = new ProcessingJob(user, "https://youtu.be/done-" + tag, SourcePlatform.YOUTUBE);
        done.setTitle("영상");
        done.markDone();
        done = processingJobRepository.save(done);
        tripDraftRepository.save(TripDraft.auto(user, List.of(done.getId()), "당일치기"));
        return new Fixture("Bearer " + jwtService.issue(user), trip.getId(), first.getId());
    }

    private Count count(MockHttpServletRequestBuilder request, String bearer) throws Exception {
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().is2xxSuccessful());
        return new Count(stats.getPrepareStatementCount(), stats.getTransactionCount(), stats.getConnectCount());
    }

    /** 경로별 수. 사용자 존재 확인(ADR 0036)은 앱이 떠 있는 동안 처음 한 번만이라 예열한 뒤 잰다. */
    private Map<String, Count> measure() throws Exception {
        Fixture f = fixture();
        count(get("/api/places/pending"), f.bearer()); // 사용자 존재 확인 예열(목록 재사용은 채우지 않는다)
        Map<String, Count> counts = new LinkedHashMap<>();
        counts.put("auth/me", count(get("/api/auth/me"), f.bearer()));
        counts.put("analytics-consent", count(get("/api/me/analytics-consent"), f.bearer()));
        counts.put("notifications", count(get("/api/notifications"), f.bearer()));
        counts.put("bookmarks", count(get("/api/bookmarks"), f.bearer()));
        counts.put("trips", count(get("/api/trips"), f.bearer()));
        counts.put("trip-drafts/auto", count(get("/api/trip-drafts/auto"), f.bearer()));
        counts.put("places", count(get("/api/places"), f.bearer()));
        counts.put("places/pending", count(get("/api/places/pending"), f.bearer()));
        counts.put("trip", count(get("/api/trips/" + f.tripId()), f.bearer()));
        counts.put("share-link", count(get("/api/trips/" + f.tripId() + "/share-link"), f.bearer()));
        counts.put("bookmarks/folders", count(get("/api/bookmarks/folders"), f.bearer()));
        counts.put("memo", count(patch("/api/trip-places/" + f.tripPlaceId() + "/details")
                .contentType(MediaType.APPLICATION_JSON).content("{\"memo\":\"t94\"}"), f.bearer()));
        counts.put("order", count(patch("/api/trip-places/" + f.tripPlaceId() + "/order")
                .contentType(MediaType.APPLICATION_JSON).content("{\"direction\":\"DOWN\"}"), f.bearer()));
        counts.forEach((path, c) -> System.out.printf("[T94] %-18s SQL %d, 트랜잭션 %d, 연결 %d, 왕복 %d%n",
                path, c.statements(), c.transactions(), c.connections(), c.roundTrips()));
        return counts;
    }

    @Test
    void 홈의_한_줄_조회는_COMMIT_없이_한_번에_끝난다() throws Exception {
        Map<String, Count> counts = measure();
        for (String path : List.of("auth/me", "analytics-consent", "notifications", "bookmarks",
                "places", "places/pending")) {
            assertThat(counts.get(path)).as(path).isEqualTo(new Count(1, 0, 1));
        }
    }

    @Test
    void 여러_SQL을_쓰는_조회는_트랜잭션_없이_연결_하나로_SQL_수만큼만_오간다() throws Exception {
        Map<String, Count> counts = measure();
        assertThat(counts.get("trips")).as("trips").isEqualTo(new Count(2, 0, 1));
        assertThat(counts.get("trip-drafts/auto")).as("trip-drafts/auto").isEqualTo(new Count(3, 0, 1));
        assertThat(counts.get("trip")).as("trip").isEqualTo(new Count(2, 0, 1));
        assertThat(counts.get("bookmarks/folders")).as("bookmarks/folders").isEqualTo(new Count(2, 0, 1));
        // 전에는 사용자·여행·링크를 트랜잭션 3개로 읽어 왕복 6번이었다.
        assertThat(counts.get("share-link")).as("share-link").isEqualTo(new Count(2, 0, 1));
    }

    @Test
    void 여행_장소_쓰기는_사용자_확인과_쓰기를_트랜잭션_하나로_끝낸다() throws Exception {
        Map<String, Count> counts = measure();
        for (String path : List.of("memo", "order")) {
            assertThat(counts.get(path).transactions()).as(path + " 트랜잭션").isEqualTo(1);
        }
    }
}
