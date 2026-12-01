package com.trova.backend.controller;

import com.trova.backend.entity.User;
import com.trova.backend.repository.AnalyticsConsentRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtAuthenticationToken;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 분석 동의 v2(#585): 동의별 버전 기록, 오래된 동의 무효화, 기존 앱(v1) PUT 호환. */
@SpringBootTest(properties = "app.analytics.notice-ready=true")
@AutoConfigureMockMvc
@Transactional
class AnalyticsConsentVersionTest {
    private static final String PATH = "/api/me/analytics-consent";
    private static final String V1 = "analytics-2026-11-26-v1";
    private static final String V2 = "analytics-2026-12-01-v2";
    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AnalyticsConsentRepository consents;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void v2로_저장하면_v2로_기록하고_조회에서_동의와_ID를_돌려준다() throws Exception {
        User user = user();
        JsonNode saved = putConsent(user, V2, 0, true, true);
        assertThat(saved.get("consentVersion").asText()).isEqualTo(V2);
        String id = saved.get("analyticsId").asText();
        mvc.perform(get(PATH).with(as(user))).andExpect(status().isOk())
                .andExpect(jsonPath("$.consentVersion").value(V2))
                .andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.usageConsent").value(true))
                .andExpect(jsonPath("$.transferConsent").value(true))
                .andExpect(jsonPath("$.analyticsId").value(id));
        assertThat(storedVersion(user)).isEqualTo(V2);
    }

    @Test
    void v1_동의는_조회에서_false로_돌려주고_이전_ID를_삭제_대기에_등록한다() throws Exception {
        User user = user();
        UUID oldId = UUID.randomUUID();
        legacyRow(user, oldId);
        mvc.perform(get(PATH).with(as(user))).andExpect(status().isOk())
                .andExpect(jsonPath("$.consentVersion").value(V2))
                .andExpect(jsonPath("$.usageConsent").value(false))
                .andExpect(jsonPath("$.transferConsent").value(false))
                .andExpect(jsonPath("$.analyticsId").isEmpty())
                .andExpect(jsonPath("$.revision").value(4));
        assertThat(pending(oldId)).isEqualTo(1);
        mvc.perform(get(PATH).with(as(user))).andExpect(jsonPath("$.revision").value(4));
        assertThat(pending(oldId)).isEqualTo(1);
        mvc.perform(get(PATH).param("expectedRevision", "3").with(as(user))).andExpect(status().isConflict());
        mvc.perform(get(PATH).param("expectedRevision", "4").with(as(user))).andExpect(status().isConflict());
    }

    @Test
    void v1_동의자가_v2로_다시_동의하면_새_ID를_발급한다() throws Exception {
        User user = user();
        UUID oldId = UUID.randomUUID();
        legacyRow(user, oldId);
        long revision = mapper.readTree(mvc.perform(get(PATH).with(as(user))).andReturn().getResponse()
                .getContentAsString()).get("revision").asLong();
        JsonNode again = putConsent(user, V2, revision, true, true);
        assertThat(again.get("usageConsent").asBoolean()).isTrue();
        assertThat(UUID.fromString(again.get("analyticsId").asText())).isNotEqualTo(oldId);
        mvc.perform(get(PATH).param("expectedRevision", String.valueOf(revision + 1)).with(as(user)))
                .andExpect(status().isOk());
        assertThat(storedVersion(user)).isEqualTo(V2);
    }

    @Test
    void 조회_전에_v2_PUT이_와도_v1_ID를_삭제_대기에_넣고_새_ID를_발급한다() throws Exception {
        User user = user();
        UUID oldId = UUID.randomUUID();
        legacyRow(user, oldId);
        JsonNode again = putConsent(user, V2, 3, true, true);
        assertThat(UUID.fromString(again.get("analyticsId").asText())).isNotEqualTo(oldId);
        assertThat(pending(oldId)).isEqualTo(1);
    }

    @Test
    void 기존_앱의_v1_PUT은_오류_없이_받아_v1로_기록하고_수집은_허용하지_않는다() throws Exception {
        User user = user();
        JsonNode saved = putConsent(user, V1, 0, true, true);
        assertThat(saved.get("consentVersion").asText()).isEqualTo(V2);
        assertThat(saved.get("revision").asLong()).isEqualTo(1);
        assertThat(saved.get("usageConsent").asBoolean()).isFalse();
        assertThat(saved.get("transferConsent").asBoolean()).isFalse();
        assertThat(saved.get("analyticsId").isNull()).isTrue();
        assertThat(storedVersion(user)).isEqualTo(V1);
        assertThat(jdbc.queryForObject("select count(*) from analytics_consents where user_id = ? and analytics_id is null",
                Long.class, user.getId())).isEqualTo(1);
        assertThat(putConsent(user, V1, 0, true, true)).isEqualTo(saved);
        mvc.perform(get(PATH).param("expectedRevision", "1").with(as(user))).andExpect(status().isConflict());
        mvc.perform(get(PATH).with(as(user))).andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.usageConsent").value(false));

        JsonNode upgraded = putConsent(user, V2, 1, true, true);
        assertThat(upgraded.get("usageConsent").asBoolean()).isTrue();
        assertThat(upgraded.get("analyticsId").isNull()).isFalse();
        assertThat(storedVersion(user)).isEqualTo(V2);
    }

    @Test
    void 기존_앱의_v1_철회_선택과_DELETE도_받는다() throws Exception {
        User user = user();
        UUID id = UUID.fromString(putConsent(user, V2, 0, true, true).get("analyticsId").asText());
        JsonNode off = putConsent(user, V1, 1, false, false);
        assertThat(off.get("usageConsent").asBoolean()).isFalse();
        assertThat(pending(id)).isEqualTo(1);
        mvc.perform(delete(PATH).with(as(user))).andExpect(status().isNoContent());
        mvc.perform(delete(PATH).with(as(user))).andExpect(status().isNoContent());
        mvc.perform(get(PATH).with(as(user))).andExpect(jsonPath("$.revision").value(2));
        assertThat(pending(id)).isEqualTo(1);
    }

    @Test
    void 철회는_v1_동의에도_멱등이다() throws Exception {
        User user = user();
        UUID oldId = UUID.randomUUID();
        legacyRow(user, oldId);
        mvc.perform(delete(PATH).with(as(user))).andExpect(status().isNoContent());
        mvc.perform(delete(PATH).with(as(user))).andExpect(status().isNoContent());
        mvc.perform(get(PATH).with(as(user))).andExpect(jsonPath("$.revision").value(4))
                .andExpect(jsonPath("$.analyticsId").isEmpty());
        assertThat(pending(oldId)).isEqualTo(1);
    }

    @Test
    void 알_수_없는_버전은_여전히_400이다() throws Exception {
        User user = user();
        mvc.perform(put(PATH).with(as(user)).contentType(MediaType.APPLICATION_JSON)
                        .content(body("analytics-2025-01-01-v0", 0, true, true)))
                .andExpect(status().isBadRequest());
    }

    /** 배포 전 v1 앱이 저장한 행: 참고 DDL의 기본값으로 v1이 채워진 상태. */
    private void legacyRow(User user, UUID id) {
        jdbc.update("insert into analytics_consents (user_id, revision, usage_consent, transfer_consent, analytics_id,"
                        + " updated_at, last_put_revision, consent_version) values (?, 3, true, true, ?, ?, 2, ?)",
                user.getId(), id, LocalDateTime.now(), V1);
    }

    private String storedVersion(User user) {
        consents.flush();
        return jdbc.queryForObject("select consent_version from analytics_consents where user_id = ?",
                String.class, user.getId());
    }

    private long pending(UUID id) {
        return jdbc.queryForObject("select count(*) from analytics_deletion_jobs where analytics_id = ? and status = 'PENDING'",
                Long.class, id);
    }

    private User user() {
        return users.save(new User("google", UUID.randomUUID().toString(), "테스트", null));
    }

    private RequestPostProcessor as(User user) {
        return authentication(new JwtAuthenticationToken(user.getId()));
    }

    private String body(String version, long revision, boolean usage, boolean transfer) {
        return "{\"consentVersion\":\"" + version + "\",\"expectedRevision\":"
                + revision + ",\"usageConsent\":" + usage + ",\"transferConsent\":" + transfer + "}";
    }

    private JsonNode putConsent(User user, String version, long revision, boolean usage, boolean transfer) throws Exception {
        return mapper.readTree(mvc.perform(put(PATH).with(as(user)).contentType(MediaType.APPLICATION_JSON)
                        .content(body(version, revision, usage, transfer)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
}
