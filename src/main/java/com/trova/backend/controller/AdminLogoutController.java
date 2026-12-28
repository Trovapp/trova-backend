package com.trova.backend.controller;

import com.trova.backend.admin.AdminGuard;
import com.trova.backend.admin.action.AdminAuditLog;
import com.trova.backend.entity.AdminActionLog;
import com.trova.backend.entity.User;
import com.trova.backend.security.AdminWebTokenRevocations;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * 관리자 웹 로그아웃(#605, ADR 0068). 이 관리자가 지금까지 받은 관리자 웹 토큰을 모두 끊는다 — 다른 탭·새어 나간 토큰 포함.
 * 다른 관리자와 같은 사람의 앱 로그인(90일 토큰)에는 영향이 없다.
 */
@RestController
public class AdminLogoutController {

    private final AdminGuard adminGuard;
    private final AdminWebTokenRevocations revocations;
    private final AdminAuditLog auditLog;

    public AdminLogoutController(AdminGuard adminGuard, AdminWebTokenRevocations revocations, AdminAuditLog auditLog) {
        this.adminGuard = adminGuard;
        this.revocations = revocations;
        this.auditLog = auditLog;
    }

    @PostMapping("/api/admin/logout")
    public ResponseEntity<Void> logout(Authentication authentication) {
        User admin = adminGuard.requireAdmin(authentication);
        // 끊기를 먼저 한다 — 감사 기록 저장이 실패해도 토큰은 이미 끊겨 있게.
        revocations.revokeAll(admin.getId(), Instant.now());
        auditLog.record(admin.getId(), AdminActionLog.ADMIN_WEB_LOGOUT, null, admin.getId(), null, null);
        return ResponseEntity.noContent().build();
    }
}
