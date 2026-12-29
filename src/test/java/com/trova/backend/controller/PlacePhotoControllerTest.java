package com.trova.backend.controller;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.limits.DirectExecutorService;
import com.trova.backend.photo.GooglePlacePhotoClient;
import com.trova.backend.photo.GooglePlacePhotoClient.Author;
import com.trova.backend.photo.GooglePlacePhotoClient.GooglePhotoRef;
import com.trova.backend.photo.ImageFetcher;
import com.trova.backend.photo.KakaoImageSearchClient;
import com.trova.backend.recommendation.GooglePlacesApiClient;
import com.trova.backend.recommendation.GooglePlacesDetailsResponse;
import com.trova.backend.recommendation.PlaceSearchService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PhotoApiUsageRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.service.DailyQuotaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class PlacePhotoControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlaceRepository placeRepository;
    @Autowired
    private TripRepository tripRepository;
    @Autowired
    private ItineraryRepository itineraryRepository;
    @Autowired
    private TripPlaceRepository tripPlaceRepository;
    @Autowired
    private ProcessingJobRepository processingJobRepository;
    @Autowired
    private SavedPlaceRepository savedPlaceRepository;
    @Autowired
    private PhotoApiUsageRepository usageRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private GooglePlacesApiClient googlePlacesApiClient;
    @MockitoBean
    private GooglePlacePhotoClient googlePlacePhotoClient;
    @MockitoBean
    private KakaoImageSearchClient kakaoImageSearchClient;
    @MockitoBean
    private KakaoLocalApiClient kakaoLocalApiClient;
    @MockitoBean
    private ImageFetcher imageFetcher;
    @MockitoBean
    private PlaceSearchService placeSearchService;
    @Autowired
    private DailyQuotaService dailyQuotaService;
    /** 새 검색을 요청 스레드에서 바로 돌린다 — 테스트 트랜잭션 밖(다른 스레드)에서 저장하지 않게(#603). */
    @TestBean(name = "photoSearchExecutor")
    private ExecutorService photoSearchExecutor;

    static ExecutorService photoSearchExecutor() {
        return new DirectExecutorService();
    }

    @BeforeEach
    void setUp() {
        // 사용량 줄은 따로 커밋되므로(ADR 0079) 지우기도 시험 트랜잭션 밖에서 커밋해야 다른 시험이 남긴 값이 사라진다.
        TransactionTemplate committed = new TransactionTemplate(transactionManager);
        committed.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        committed.executeWithoutResult(status -> usageRepository.deleteAll());
    }

    private RequestPostProcessor loginAs(String sub) {
        ClientRegistration google = ClientRegistration.withRegistrationId("google")
                .clientId("test-client-id")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .tokenUri("https://oauth2.googleapis.com/token")
                .userInfoUri("https://openidconnect.googleapis.com/v1/userinfo")
                .userNameAttributeName("sub")
                .build();
        return oauth2Login().clientRegistration(google).attributes(attrs -> {
            attrs.put("sub", sub);
            attrs.put("name", "사진유저");
            attrs.put("picture", "https://example.com/p.jpg");
        });
    }

    private Place overseas(String googleId) {
        return placeRepository.save(new Place(googleId, "이치란 텐진", "restaurant", 4.4, 100, null,
                33.5911, 130.3990, "일본 후쿠오카현 후쿠오카시 주오구 텐진 2-1"));
    }

    private void googleHasTwoPhotos(String googleId) {
        when(googlePlacePhotoClient.listPhotos(googleId)).thenReturn(List.of(
                new GooglePhotoRef("places/" + googleId + "/photos/a", 800, 600, List.of(new Author("Kim", "https://maps/k"))),
                new GooglePhotoRef("places/" + googleId + "/photos/b", 800, 600, List.of(new Author("Lee", null)))));
        when(googlePlacePhotoClient.photoUri(anyString(), anyInt())).thenReturn("https://lh3.googleusercontent.com/x");
    }

    @Test
    void 장소_사진은_정해진_응답_모양으로_온다() throws Exception {
        userRepository.save(new User("google", "photo-c1", "사진유저", null));
        Place place = overseas("photo-c1-place");
        googleHasTwoPhotos("photo-c1-place");

        mockMvc.perform(get("/api/places/" + place.getId() + "/photos").with(loginAs("photo-c1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(2))
                .andExpect(jsonPath("$.photos[0].url").value("https://lh3.googleusercontent.com/x"))
                .andExpect(jsonPath("$.photos[0].width").value(800))
                .andExpect(jsonPath("$.photos[0].height").value(600))
                .andExpect(jsonPath("$.photos[0].source").value("GOOGLE"))
                .andExpect(jsonPath("$.photos[0].attribution.name").value("Kim"))
                .andExpect(jsonPath("$.photos[0].attribution.uri").value("https://maps/k"))
                .andExpect(jsonPath("$.photos[0].linkUrl").isEmpty())
                .andExpect(jsonPath("$.photos[0].siteName").isEmpty());
    }

    @Test
    void 사진_외부_호출이_모두_실패해도_사진은_빈_배열이고_상세는_그대로_동작한다() throws Exception {
        userRepository.save(new User("google", "photo-c2", "사진유저", null));
        Place domestic = placeRepository.save(new Place("photo-c2-place", "연남토마", "restaurant", 4.5, 10, null,
                37.5627, 126.9236, "대한민국 서울특별시 마포구 동교로46길 25"));
        when(kakaoLocalApiClient.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenThrow(new IllegalStateException("kakao local down"));
        when(kakaoImageSearchClient.search(anyString(), anyInt())).thenThrow(new IllegalStateException("kakao down"));
        when(googlePlacesApiClient.getDetails("photo-c2-place"))
                .thenReturn(new GooglePlacesDetailsResponse("photo-c2-place", List.of(), "02-123"));

        mockMvc.perform(get("/api/places/" + domestic.getId() + "/photos").with(loginAs("photo-c2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(0));
        mockMvc.perform(get("/api/places/" + domestic.getId() + "/details").with(loginAs("photo-c2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("연남토마"))
                .andExpect(jsonPath("$.phone").value("02-123"));
    }

    @Test
    void 없는_장소의_사진은_404() throws Exception {
        userRepository.save(new User("google", "photo-c3", "사진유저", null));

        mockMvc.perform(get("/api/places/987654321/photos").with(loginAs("photo-c3")))
                .andExpect(status().isNotFound());
    }

    @Test
    void 여행_장소_사진은_멤버만_보고_연결된_구글_장소로_찾는다() throws Exception {
        User owner = userRepository.save(new User("google", "photo-c4", "주인", null));
        userRepository.save(new User("google", "photo-c4-other", "남", null));
        Place place = overseas("photo-c4-place");
        googleHasTwoPhotos("photo-c4-place");
        LocalDate day = LocalDate.of(2026, 12, 1);
        Trip trip = tripRepository.save(new Trip(owner, "후쿠오카", day, day));
        Itinerary itinerary = itineraryRepository.save(new Itinerary(trip, 1, day));
        TripPlace tripPlace = new TripPlace(itinerary, "이치란 텐진", "후쿠오카", "restaurant", 33.5911, 130.3990,
                null, null, 1, PlaceSource.VIDEO, null);
        tripPlace.applyGooglePlaceId("photo-c4-place");
        tripPlace = tripPlaceRepository.save(tripPlace);

        mockMvc.perform(get("/api/trip-places/" + tripPlace.getId() + "/photos").with(loginAs("photo-c4")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(2));
        mockMvc.perform(get("/api/trip-places/" + tripPlace.getId() + "/photos").with(loginAs("photo-c4-other")))
                .andExpect(status().isForbidden());
    }

    @Test
    void 영상_장소_사진은_본인_것만_보고_남의_것은_404() throws Exception {
        User me = userRepository.save(new User("google", "photo-c5", "나", null));
        userRepository.save(new User("google", "photo-c5-other", "남", null));
        overseas("photo-c5-place");
        googleHasTwoPhotos("photo-c5-place");
        ProcessingJob job = processingJobRepository.save(new ProcessingJob(me, "https://youtu.be/x", SourcePlatform.YOUTUBE));
        SavedPlace saved = new SavedPlace(job, me, "이치란 텐진", "후쿠오카", "restaurant", 33.5911, 130.3990, 1, 1);
        saved.applyOpeningHours("photo-c5-place", null);
        saved = savedPlaceRepository.save(saved);

        mockMvc.perform(get("/api/saved-places/" + saved.getId() + "/photos").with(loginAs("photo-c5")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(2))
                .andExpect(jsonPath("$.photos[1].attribution.name").value("Lee"));
        mockMvc.perform(get("/api/saved-places/" + saved.getId() + "/photos").with(loginAs("photo-c5-other")))
                .andExpect(status().isNotFound());
    }

    private SavedPlace unlinkedSavedPlace(User owner) {
        ProcessingJob job = processingJobRepository.save(new ProcessingJob(owner, "https://youtu.be/y", SourcePlatform.YOUTUBE));
        return savedPlaceRepository.save(new SavedPlace(job, owner, "이치란 텐진", "후쿠오카", "restaurant",
                33.5911, 130.3990, 1, 1));
    }

    @Test
    void 연결_전_영상_장소는_검색으로_연결한_뒤_사진을_준다() throws Exception {
        User me = userRepository.save(new User("google", "photo-c6", "나", null));
        Place place = overseas("photo-c6-place");
        googleHasTwoPhotos("photo-c6-place");
        SavedPlace saved = unlinkedSavedPlace(me);
        when(placeSearchService.search(anyString())).thenReturn(List.of(place));

        mockMvc.perform(get("/api/saved-places/" + saved.getId() + "/photos").with(loginAs("photo-c6")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(2));
        verify(placeSearchService, times(1)).search(anyString());
    }

    @Test
    void 연결_전_영상_장소는_장소_호출_한도를_넘으면_검색하지_않고_빈_배열() throws Exception {
        User me = userRepository.save(new User("google", "photo-c7", "나", null));
        SavedPlace saved = unlinkedSavedPlace(me);
        exhaustPlaceCalls(me);

        mockMvc.perform(get("/api/saved-places/" + saved.getId() + "/photos").with(loginAs("photo-c7")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(0));
        verify(placeSearchService, never()).search(anyString());
    }

    @Test
    void 연결_전_영상_장소의_검색이_실패하면_사진만_빈_배열() throws Exception {
        User me = userRepository.save(new User("google", "photo-c8", "나", null));
        SavedPlace saved = unlinkedSavedPlace(me);
        when(placeSearchService.search(anyString())).thenThrow(new IllegalStateException("google down"));

        mockMvc.perform(get("/api/saved-places/" + saved.getId() + "/photos").with(loginAs("photo-c8")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(0));
    }

    @Test
    void 구글_장소와_연결_전인_여행_장소는_검색하지_않고_빈_배열() throws Exception {
        User owner = userRepository.save(new User("google", "photo-c9", "주인", null));
        LocalDate day = LocalDate.of(2026, 12, 1);
        Trip trip = tripRepository.save(new Trip(owner, "후쿠오카", day, day));
        Itinerary itinerary = itineraryRepository.save(new Itinerary(trip, 1, day));
        TripPlace tripPlace = tripPlaceRepository.save(new TripPlace(itinerary, "이치란 텐진", "후쿠오카", "restaurant",
                33.5911, 130.3990, null, null, 1, PlaceSource.VIDEO, null));

        mockMvc.perform(get("/api/trip-places/" + tripPlace.getId() + "/photos").with(loginAs("photo-c9")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(0));
        verify(placeSearchService, never()).search(anyString());
        verify(googlePlacePhotoClient, never()).listPhotos(anyString());
    }

    @Test
    void 없는_여행_장소의_사진은_404() throws Exception {
        userRepository.save(new User("google", "photo-c10", "나", null));

        mockMvc.perform(get("/api/trip-places/987654321/photos").with(loginAs("photo-c10")))
                .andExpect(status().isNotFound());
    }

    private void exhaustPlaceCalls(User user) {
        for (int i = 0; i < 10_000; i++) {
            try {
                dailyQuotaService.consumePlaceCall(user);
            } catch (DailyQuotaService.QuotaExceededException e) {
                return;
            }
        }
        throw new AssertionError("장소 호출 한도에 닿지 않음");
    }
}
