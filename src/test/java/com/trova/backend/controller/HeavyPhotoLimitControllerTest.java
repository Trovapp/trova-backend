package com.trova.backend.controller;

import com.trova.backend.entity.Place;
import com.trova.backend.entity.User;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.limits.DirectExecutorService;
import com.trova.backend.limits.HeavyWorkLimiter;
import com.trova.backend.photo.ImageFetcher;
import com.trova.backend.photo.KakaoImageSearchClient;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.planner.GeminiJsonClient;
import com.trova.backend.repository.PhotoApiUsageRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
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

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 무거운 경로(장소 사진 새 검색)의 동시 처리 상한(#593, ADR 0066) — HTTP 응답 모양과 가벼운 경로에 대한 영향. */
@SpringBootTest(properties = {
        "app.heavy-limits.photo.max-concurrent=1",
        // 남은 메모리를 보고 주는 추가 자리를 끈다. 켜 두면 cgroup을 읽을 수 있는 리눅스 실행기에서 자리가 더 나와 거절이 안 된다.
        "app.heavy-limits.photo.memory-aware.enabled=false",
        "app.heavy-limits.photo.wait-ms=10",
        "app.heavy-limits.retry-after-seconds=7",
        // 뒤에서 찾기 작업자가 테스트 트랜잭션 밖에서 돌지 않게 끈다(대기열 동작은 PlacePhotoServiceTest가 본다).
        "app.heavy-limits.photo.backfill-capacity=0"
})
@AutoConfigureMockMvc
@Transactional
class HeavyPhotoLimitControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlaceRepository placeRepository;
    @Autowired
    private PhotoApiUsageRepository usageRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private HeavyWorkLimiter photoWorkLimiter;
    @Autowired
    private MeterRegistry meterRegistry;

    @MockitoBean
    private KakaoImageSearchClient kakaoImageSearchClient;
    @MockitoBean
    private KakaoLocalApiClient kakaoLocalApiClient;
    @MockitoBean
    private ImageFetcher imageFetcher;
    @MockitoBean
    private GeminiJsonClient geminiJsonClient;
    /** 새 검색을 요청 스레드에서 바로 돌린다 — 테스트 트랜잭션 밖(다른 스레드)에서 저장하지 않게(#603 동작은 PlacePhotoServiceTest). */
    @TestBean(name = "photoSearchExecutor")
    private ExecutorService photoSearchExecutor;

    static ExecutorService photoSearchExecutor() {
        return new DirectExecutorService();
    }

    @BeforeEach
    void setUp() throws IOException {
        // 사용량 줄은 따로 커밋되므로(ADR 0079) 지우기도 시험 트랜잭션 밖에서 커밋해야 다른 시험이 남긴 값이 사라진다.
        TransactionTemplate committed = new TransactionTemplate(transactionManager);
        committed.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        committed.executeWithoutResult(status -> usageRepository.deleteAll());
        when(kakaoLocalApiClient.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));
        List<KakaoImage> images = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            images.add(new KakaoImage("blog", "https://search1.kakaocdn.net/t" + i, "https://img.example.com/heavy" + i + ".jpg",
                    800, 600, "티스토리", "https://blog.example.com/heavy" + i));
        }
        when(kakaoImageSearchClient.search(anyString(), anyInt())).thenReturn(images);
        when(imageFetcher.fetch(anyString())).thenReturn(ImageFetcher.Result.ok(jpeg()));
        when(geminiJsonClient.generateJson(anyString(), anyList(), anyString())).thenReturn(Optional.of("{\"picks\":[0,1]}"));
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
            attrs.put("name", "무거운유저");
            attrs.put("picture", "https://example.com/p.jpg");
        });
    }

    private Place domestic(String googleId) {
        return placeRepository.save(new Place(googleId, "연남토마", "restaurant", 4.5, 10, null,
                37.5627, 126.9236, "대한민국 서울특별시 마포구 동교로46길 25"));
    }

    @Test
    void 사진_새_검색_자리가_없으면_바로_503과_Retry_After를_주고_가벼운_요청은_그대로_200() throws Exception {
        userRepository.save(new User("google", "heavy-1", "무거운유저", null));
        Place place = domestic("heavy-1-place");
        double rejectedBefore = meterRegistry.get("trova.heavy.rejected").tag("lane", "photo").tag("reason", "busy")
                .counter().count();

        HeavyWorkLimiter.Permit held = photoWorkLimiter.tryAcquire();
        assertThat(held).as("상한 1을 테스트가 먼저 잡는다(다른 요청이 처리 중인 상태)").isNotNull();
        try {
            long start = System.nanoTime();
            mockMvc.perform(get("/api/places/" + place.getId() + "/photos").with(loginAs("heavy-1")))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "7"))
                    .andExpect(jsonPath("$.code").value("HEAVY_WORK_BUSY"))
                    .andExpect(jsonPath("$.message").isNotEmpty());
            assertThat(System.nanoTime() - start).as("기다리지 않고 바로 거절").isLessThan(2_000_000_000L);
            verify(kakaoImageSearchClient, never()).search(anyString(), anyInt());

            // 가벼운 경로(홈의 여행·장소 목록)는 사진 자리와 상관없이 응답한다.
            mockMvc.perform(get("/api/trips").with(loginAs("heavy-1"))).andExpect(status().isOk());
            mockMvc.perform(get("/api/places").with(loginAs("heavy-1"))).andExpect(status().isOk());
        } finally {
            held.close();
        }
        assertThat(meterRegistry.get("trova.heavy.rejected").tag("lane", "photo").tag("reason", "busy").counter().count())
                .isEqualTo(rejectedBefore + 1);

        // 상한 안이면 정상: 같은 요청이 200과 사진을 받는다.
        mockMvc.perform(get("/api/places/" + place.getId() + "/photos").with(loginAs("heavy-1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos.length()").value(2));
        assertThat(meterRegistry.get("trova.heavy.active").tag("lane", "photo").gauge().value()).isZero();
    }

    private static byte[] jpeg() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB), "jpg", out);
        return out.toByteArray();
    }
}
