package com.trova.backend.controller;

import com.trova.backend.admin.AdminGuard;
import com.trova.backend.admin.analytics.AnalyticsKeys;
import com.trova.backend.admin.analytics.PostHogDashboardService;
import com.trova.backend.admin.analytics.ServerAiService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 관리자 웹 지표 API(#609, ADR 0069) — 로컬 관리자(trova-admin)의 /api/dashboard·/api/server·/api/server/status·/api/status와
 * 같은 응답 JSON을 서버가 대신 조회해 준다. 키는 서버 환경 변수에만 있고, 응답 본문에 섞이면 [숨김]으로 지운다(이중 안전장치).
 * 외부 조회 실패도 200으로 오류 내용을 주고(화면이 그 카드만 실패로 보임), 기간이 잘못되면 400.
 */
@RestController
public class AdminAnalyticsController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MediaType JSON_UTF8 = new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final Map<String, String> BAD_PERIOD = Map.of("error", "period는 7·30·90 중 하나");

    private final AdminGuard adminGuard;
    private final AnalyticsKeys keys;
    private final PostHogDashboardService dashboardService;
    private final ServerAiService serverAiService;

    public AdminAnalyticsController(AdminGuard adminGuard, AnalyticsKeys keys, PostHogDashboardService dashboardService,
                                    ServerAiService serverAiService) {
        this.adminGuard = adminGuard;
        this.keys = keys;
        this.dashboardService = dashboardService;
        this.serverAiService = serverAiService;
    }

    @GetMapping("/api/admin/analytics/dashboard")
    public ResponseEntity<String> dashboard(Authentication authentication,
                                            @RequestParam(required = false) String period,
                                            @RequestParam(required = false) String refresh) {
        adminGuard.requireAdmin(authentication);
        Integer p = parsePeriod(period);
        if (p == null) {
            return send(400, BAD_PERIOD);
        }
        return send(200, dashboardService.getDashboard(p, "1".equals(refresh)));
    }

    @GetMapping("/api/admin/analytics/server")
    public ResponseEntity<String> server(Authentication authentication,
                                         @RequestParam(required = false) String period,
                                         @RequestParam(required = false) String refresh) {
        adminGuard.requireAdmin(authentication);
        Integer p = parsePeriod(period);
        if (p == null) {
            return send(400, BAD_PERIOD);
        }
        return send(200, serverAiService.get(p, "1".equals(refresh)));
    }

    @GetMapping("/api/admin/analytics/server/status")
    public ResponseEntity<String> serverStatus(Authentication authentication,
                                               @RequestParam(required = false) String refresh) {
        adminGuard.requireAdmin(authentication);
        return send(200, serverAiService.getStatus("1".equals(refresh)));
    }

    @GetMapping("/api/admin/analytics/status")
    public ResponseEntity<String> status(Authentication authentication,
                                         @RequestParam(required = false) String refresh) {
        adminGuard.requireAdmin(authentication);
        return send(200, dashboardService.getStatus("1".equals(refresh)));
    }

    /** 7·30·90만. 값이 없으면 30(trova-admin과 같게) */
    static Integer parsePeriod(String v) {
        if (v == null) {
            return 30;
        }
        // Double.parseDouble은 "30d"·"30f"도 받으므로 숫자 글자만 허용한다
        if (!v.trim().matches("[0-9.eE+-]+")) {
            return null;
        }
        try {
            double n = Double.parseDouble(v.trim());
            return n == 7 || n == 30 || n == 90 ? (int) n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private ResponseEntity<String> send(int status, Object body) {
        String text = AnalyticsKeys.redact(JSON.writeValueAsString(body), keys.secrets());
        return ResponseEntity.status(status)
                .contentType(JSON_UTF8)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(text);
    }
}
