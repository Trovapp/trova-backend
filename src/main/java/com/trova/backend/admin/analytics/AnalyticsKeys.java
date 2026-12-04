package com.trova.backend.admin.analytics;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 관리자 웹 지표용 읽기 전용 키(ADR 0069). 이 클래스만 키 값을 들고 있고, 응답·로그·예외로 내보내지 않는다.
 * 값이 비어 있으면 그 부분만 "연결 안 됨"으로 답하고 서버는 그대로 뜬다.
 */
@Component
public class AnalyticsKeys {

    public static final String POSTHOG_KEY = "POSTHOG_QUERY_API_KEY";
    public static final String POSTHOG_PROJECT = "POSTHOG_PROJECT_ID";
    public static final String POSTHOG_HOST = "POSTHOG_HOST";
    public static final String GRAFANA_URL = "GRAFANA_PROM_URL";
    public static final String GRAFANA_USER = "GRAFANA_PROM_USER";
    public static final String GRAFANA_TOKEN = "GRAFANA_PROM_TOKEN";

    /** 상태 화면의 keyFile 자리에 보이는 설명(서버는 키 파일이 아니라 환경 변수를 읽는다) */
    public static final String POSTHOG_SOURCE = "운영 서버 환경 변수(" + POSTHOG_KEY + "·" + POSTHOG_PROJECT + "·" + POSTHOG_HOST + ")";
    public static final String GRAFANA_SOURCE = "운영 서버 환경 변수(" + GRAFANA_URL + "·" + GRAFANA_USER + "·" + GRAFANA_TOKEN + ")";

    public static final String DEFAULT_POSTHOG_HOST = "https://eu.posthog.com";
    private static final Pattern DIGITS = Pattern.compile("^\\d+$");
    private static final Pattern QA_ID = Pattern.compile("^[A-Za-z0-9_.@:+-]{1,200}$");

    private final PostHogConfigResult posthog;
    private final GrafanaConfigResult grafana;
    private final List<String> secrets;
    private final Duration timeout;

    public AnalyticsKeys(
            @Value("${app.admin-analytics.posthog.api-key:}") String posthogKey,
            @Value("${app.admin-analytics.posthog.project-id:}") String posthogProjectId,
            @Value("${app.admin-analytics.posthog.host:}") String posthogHost,
            @Value("${app.admin-analytics.posthog.qa-distinct-ids:}") String qaDistinctIds,
            @Value("${app.admin-analytics.grafana.prom-url:}") String grafanaUrl,
            @Value("${app.admin-analytics.grafana.prom-user:}") String grafanaUser,
            @Value("${app.admin-analytics.grafana.prom-token:}") String grafanaToken,
            @Value("${app.admin-analytics.timeout-ms:10000}") long timeoutMs
    ) {
        this.posthog = posthogConfig(posthogKey, posthogProjectId, posthogHost, qaDistinctIds);
        this.grafana = grafanaConfig(grafanaUrl, grafanaUser, grafanaToken);
        List<String> s = new ArrayList<>();
        s.add(trim(posthogKey));
        s.add(trim(grafanaToken));
        if (!trim(grafanaToken).isEmpty()) {
            s.add(basicAuth(trim(grafanaUser), trim(grafanaToken)));
        }
        this.secrets = s.stream().filter(v -> v.length() >= 4).toList();
        this.timeout = Duration.ofMillis(timeoutMs);
    }

    public PostHogConfigResult posthog() {
        return posthog;
    }

    public GrafanaConfigResult grafana() {
        return grafana;
    }

    /** 응답에서 지울 값: PostHog 키, Grafana 토큰, 토큰이 든 Basic 머리 값 */
    public List<String> secrets() {
        return secrets;
    }

    public Duration timeout() {
        return timeout;
    }

    /** 비밀 값이 섞였으면 [숨김]으로 바꾼다(응답·로그의 이중 안전장치). 4자 미만 값은 지우지 않는다(trova-admin과 같게). */
    public static String redact(String text, List<String> secrets) {
        String out = text;
        for (String s : secrets) {
            if (s != null && s.length() >= 4) {
                out = out.replace(s, "[숨김]");
            }
        }
        return out;
    }

    /* ---------- PostHog ---------- */

    public record PostHogConfig(String apiKey, String projectId, String host, List<String> qaIds) {

        @Override
        public String toString() {
            return "PostHogConfig[host=" + host + ", projectId=" + projectId + "]";
        }
    }

    public sealed interface PostHogConfigResult {
    }

    public record PostHogOk(PostHogConfig config) implements PostHogConfigResult {
    }

    public record PostHogMissing() implements PostHogConfigResult {
    }

    public record PostHogIncomplete(List<String> missing, String host, String projectId) implements PostHogConfigResult {
    }

    /** 키·프로젝트·호스트가 모두 비면 missing, 일부만 있으면 incomplete(빠진 이름). 호스트는 비우면 EU 기본값, https만. */
    static PostHogConfigResult posthogConfig(String key, String projectId, String host, String qaIds) {
        String apiKey = trim(key);
        String project = trim(projectId);
        if (apiKey.isEmpty() && project.isEmpty() && trim(host).isEmpty()) {
            return new PostHogMissing();
        }
        String normalizedHost = normalizeHost(host);
        List<String> missing = new ArrayList<>();
        boolean projectOk = DIGITS.matcher(project).matches();
        if (apiKey.isEmpty()) {
            missing.add(POSTHOG_KEY);
        }
        if (!projectOk) {
            missing.add(POSTHOG_PROJECT);
        }
        if (normalizedHost == null) {
            missing.add(POSTHOG_HOST);
        }
        if (!missing.isEmpty()) {
            return new PostHogIncomplete(List.copyOf(missing), normalizedHost, projectOk ? project : null);
        }
        List<String> qa = Arrays.stream(trim(qaIds).split(","))
                .map(String::trim)
                .filter(s -> QA_ID.matcher(s).matches())
                .toList();
        return new PostHogOk(new PostHogConfig(apiKey, project, normalizedHost, qa));
    }

    static String normalizeHost(String v) {
        String s = trim(v).isEmpty() ? DEFAULT_POSTHOG_HOST : stripTrailingSlashes(trim(v));
        try {
            URI u = new URI(s);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null) {
                return null;
            }
            return "https://" + u.getHost().toLowerCase() + (u.getPort() == -1 || u.getPort() == 443 ? "" : ":" + u.getPort());
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------- Grafana Cloud Prometheus ---------- */

    /** url: Prometheus API 주소(…/api/prom), 끝의 / 없음 */
    public record GrafanaConfig(String url, String user, String token) {

        @Override
        public String toString() {
            return "GrafanaConfig[url=" + url + "]";
        }
    }

    public sealed interface GrafanaConfigResult {
    }

    public record GrafanaOk(GrafanaConfig config) implements GrafanaConfigResult {
    }

    public record GrafanaMissing() implements GrafanaConfigResult {
    }

    public record GrafanaIncomplete(List<String> missing, String url) implements GrafanaConfigResult {
    }

    static GrafanaConfigResult grafanaConfig(String urlValue, String userValue, String tokenValue) {
        String user = trim(userValue);
        String token = trim(tokenValue);
        if (trim(urlValue).isEmpty() && user.isEmpty() && token.isEmpty()) {
            return new GrafanaMissing();
        }
        String url = normalizePromUrl(urlValue);
        List<String> missing = new ArrayList<>();
        if (url == null) {
            missing.add(GRAFANA_URL);
        }
        if (!DIGITS.matcher(user).matches()) {
            missing.add(GRAFANA_USER);
        }
        if (token.isEmpty()) {
            missing.add(GRAFANA_TOKEN);
        }
        if (!missing.isEmpty()) {
            return new GrafanaIncomplete(List.copyOf(missing), url);
        }
        return new GrafanaOk(new GrafanaConfig(url, user, token));
    }

    /** https만, 사용자 정보·쿼리·조각 없이. 끝의 / 는 지운다. */
    static String normalizePromUrl(String v) {
        String s = stripTrailingSlashes(trim(v));
        if (s.isEmpty()) {
            return null;
        }
        try {
            URI u = new URI(s);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null || u.getRawUserInfo() != null
                    || u.getRawQuery() != null || u.getRawFragment() != null) {
                return null;
            }
            String path = stripTrailingSlashes(u.getRawPath() == null ? "" : u.getRawPath());
            String port = u.getPort() == -1 || u.getPort() == 443 ? "" : ":" + u.getPort();
            return "https://" + u.getHost().toLowerCase() + port + path;
        } catch (Exception e) {
            return null;
        }
    }

    public static String basicAuth(String user, String token) {
        return Base64.getEncoder().encodeToString((user + ":" + token).getBytes(StandardCharsets.UTF_8));
    }

    private static String trim(String v) {
        return v == null ? "" : v.trim();
    }

    private static String stripTrailingSlashes(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
