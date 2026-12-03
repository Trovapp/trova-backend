package com.trova.backend.controller;

import com.trova.backend.entity.AdminActionLog;
import com.trova.backend.entity.User;
import com.trova.backend.repository.AdminActionLogRepository;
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

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 관리자 웹 로그아웃(#605) — 그 관리자가 지금까지 받은 관리자 웹 토큰을 바로 끊는다. 다른 관리자·앱 로그인은 그대로. */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@TestPropertySource(properties = "app.admin.users=google:logout-admin-a,google:logout-admin-b,google:logout-admin-c,"
        + "google:logout-admin-d,google:logout-admin-e")
class AdminLogoutControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AdminActionLogRepository logRepository;

    private RequestPostProcessor issuedAt(String sub, Instant at) {
        return AdminWebAuth.adminWebTokenIssuedAt(jwtService, userRepository, sub, at);
    }

    @Test
    void 로그아웃하면_그_토큰으로는_더_이상_관리자_API를_쓸_수_없다() throws Exception {
        RequestPostProcessor token = issuedAt("logout-admin-a", Instant.now().minusSeconds(5));
        mockMvc.perform(get("/api/admin/users").with(token)).andExpect(status().isOk());

        mockMvc.perform(post("/api/admin/logout").with(token)).andExpect(status().isNoContent());

        mockMvc.perform(get("/api/admin/users").with(token)).andExpect(status().isUnauthorized());
        // 이미 끊긴 토큰으로 다시 로그아웃해도 401 — 재실행 조치 경로도 같은 필터를 지난다.
        mockMvc.perform(post("/api/admin/logout").with(token)).andExpect(status().isUnauthorized());
    }

    @Test
    void 로그아웃_전에_받은_다른_토큰도_끊기고_로그아웃_뒤에_받은_토큰은_쓸_수_있다() throws Exception {
        RequestPostProcessor otherTab = issuedAt("logout-admin-b", Instant.now().minusSeconds(600));
        RequestPostProcessor current = issuedAt("logout-admin-b", Instant.now().minusSeconds(3));

        mockMvc.perform(post("/api/admin/logout").with(current)).andExpect(status().isNoContent());

        mockMvc.perform(get("/api/admin/users").with(otherTab)).andExpect(status().isUnauthorized());
        // JWT iat는 초 단위라 로그아웃한 그 초에 받은 토큰도 끊긴다 — 다음 초부터 새 로그인이 통과한다.
        RequestPostProcessor relogin = issuedAt("logout-admin-b", Instant.now().plusSeconds(2));
        mockMvc.perform(get("/api/admin/users").with(relogin)).andExpect(status().isOk());
    }

    @Test
    void 한_관리자의_로그아웃은_다른_관리자의_토큰에_영향이_없다() throws Exception {
        RequestPostProcessor adminC = issuedAt("logout-admin-c", Instant.now().minusSeconds(5));
        RequestPostProcessor adminD = issuedAt("logout-admin-d", Instant.now().minusSeconds(5));

        mockMvc.perform(post("/api/admin/logout").with(adminC)).andExpect(status().isNoContent());

        mockMvc.perform(get("/api/admin/users").with(adminD)).andExpect(status().isOk());
    }

    @Test
    void 로그아웃을_감사_기록에_남긴다() throws Exception {
        RequestPostProcessor token = issuedAt("logout-admin-e", Instant.now().minusSeconds(5));
        mockMvc.perform(post("/api/admin/logout").with(token)).andExpect(status().isNoContent());

        Long adminId = userRepository.findByProviderAndProviderUserId("google", "logout-admin-e").orElseThrow().getId();
        List<AdminActionLog> logs = logRepository.findTop50ByOrderByIdDesc().stream()
                .filter(l -> adminId.equals(l.getActorUserId()))
                .toList();
        assertThat(logs).extracting(AdminActionLog::getAction).containsExactly(AdminActionLog.ADMIN_WEB_LOGOUT);
    }

    @Test
    void 앱_토큰이나_관리자가_아닌_사용자는_로그아웃할_수_없다() throws Exception {
        String normalSub = "logout-normal-" + UUID.randomUUID();
        userRepository.save(new User("google", normalSub, "일반", null));

        mockMvc.perform(post("/api/admin/logout")
                        .with(AdminWebAuth.appToken(jwtService, userRepository, "logout-admin-a")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/logout")
                        .with(AdminWebAuth.adminWebToken(jwtService, userRepository, normalSub)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/logout")).andExpect(status().isUnauthorized());
    }
}
