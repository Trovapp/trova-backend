package com.trova.backend.controller;

import com.trova.backend.entity.User;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.support.AdminWebAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 관리자 웹 지표 API(#609) — 키가 없는 서버(로컬·테스트 기본)에서도 정상으로 뜨고, 그 부분만 "연결 안 됨"으로 답한다. */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@TestPropertySource(properties = "app.admin.users=google:analytics-admin")
class AdminAnalyticsControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtService jwtService;

    private RequestPostProcessor admin() {
        return AdminWebAuth.adminWebToken(jwtService, userRepository, "analytics-admin");
    }

    @Test
    void 키가_없으면_대시보드는_200으로_missing과_빈_마지막_성공_값을_준다() throws Exception {
        mockMvc.perform(get("/api/admin/analytics/dashboard").param("period", "7").with(admin()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().json("{\"ok\":false,\"error\":{\"kind\":\"missing\"},\"lastGood\":null}", true));
    }

    @Test
    void 키가_없으면_서버_AI도_missing이고_마지막_성공_값_필드는_없다() throws Exception {
        mockMvc.perform(get("/api/admin/analytics/server").with(admin()))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"ok\":false,\"error\":{\"kind\":\"missing\"}}", true));
    }

    @Test
    void 키가_없으면_연결_상태는_키_없음이고_확인하지_않는다() throws Exception {
        mockMvc.perform(get("/api/admin/analytics/status").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyFileFound").value(false))
                .andExpect(jsonPath("$.configured").value(false))
                .andExpect(jsonPath("$.host").isEmpty())
                .andExpect(jsonPath("$.check").isEmpty())
                .andExpect(jsonPath("$.missing").isArray())
                .andExpect(jsonPath("$.qaConfigured").value(false))
                .andExpect(jsonPath("$.expectedEvents[0].event").value("video_analysis_requested"));
        mockMvc.perform(get("/api/admin/analytics/server/status").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyFileFound").value(false))
                .andExpect(jsonPath("$.url").isEmpty())
                .andExpect(jsonPath("$.check").isEmpty());
    }

    @Test
    void 기간이_7_30_90이_아니면_400() throws Exception {
        mockMvc.perform(get("/api/admin/analytics/dashboard").param("period", "5").with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(content().json("{\"error\":\"period는 7·30·90 중 하나\"}", true));
        mockMvc.perform(get("/api/admin/analytics/server").param("period", "abc").with(admin()))
                .andExpect(status().isBadRequest());
        // Java 숫자 접미사(30d·30f)는 받지 않는다(JS Number()와 같게)
        mockMvc.perform(get("/api/admin/analytics/dashboard").param("period", "30d").with(admin()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 비로그인은_401_관리자가_아니면_403() throws Exception {
        userRepository.save(new User("google", "analytics-normal", "일반", null));
        for (String path : new String[]{"/api/admin/analytics/dashboard", "/api/admin/analytics/server",
                "/api/admin/analytics/server/status", "/api/admin/analytics/status"}) {
            mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
            mockMvc.perform(get(path).with(AdminWebAuth.adminWebToken(jwtService, userRepository, "analytics-normal")))
                    .andExpect(status().isForbidden());
        }
    }
}
