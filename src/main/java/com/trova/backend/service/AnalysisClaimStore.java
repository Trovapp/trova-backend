package com.trova.backend.service;

import com.trova.backend.entity.VideoAnalysisClaim;
import com.trova.backend.entity.VideoAnalysisWaiter;
import com.trova.backend.repository.VideoAnalysisClaimRepository;
import com.trova.backend.repository.VideoAnalysisWaiterRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * 같은 영상 분석의 대표·대기 줄을 DB에서 다루는 짧은 트랜잭션들(#718, ADR 0083). 모두 대표 행 잠금(FOR UPDATE)만 쓰고
 * 세션에 묶이는 잠금은 쓰지 않는다. 분석(외부 호출) 동안에는 어떤 트랜잭션도 열어 두지 않는다 — 호출자가 메서드마다 끝낸다.
 */
@Service
public class AnalysisClaimStore {

    public enum Kind {
        /** 이 작업이 대표가 됐다. */
        LEADER,
        /** 다른 작업이 맡고 있어 대기 줄에 올렸다. */
        PARKED,
        /** 같은 작업이 이미 대표다(다시 받은 메시지) — 아무것도 하지 않는다. */
        BUSY
    }

    /** joinedBefore: 대표가 되기 전 대기 줄에 있었다(대기열 대기 지표에서 뺀다). */
    public record Attempt(Kind kind, Long leaderJobId, boolean joinedBefore) { }

    /** 깨울 대기 줄 하나. */
    public record Parked(Long jobId, String parkToken) { }

    private final VideoAnalysisClaimRepository claims;
    private final VideoAnalysisWaiterRepository waiters;

    @PersistenceContext
    private EntityManager entityManager;

    public AnalysisClaimStore(VideoAnalysisClaimRepository claims, VideoAnalysisWaiterRepository waiters) {
        this.claims = claims;
        this.waiters = waiters;
    }

    /**
     * 대표 행을 잠그고 맡거나 대기 줄에 오른다. 대표 행이 없을 때 둘이 동시에 만들면 기본 키 충돌로 한쪽이 예외를 받는다 —
     * 호출자가 처음부터 다시 부른다.
     */
    @Transactional
    public Attempt tryClaim(String videoKey, Long jobId, String token, String serverId, LocalDateTime now,
                            LocalDateTime leaseUntil) {
        Optional<VideoAnalysisClaim> found = claims.findForUpdate(videoKey);
        if (found.isEmpty()) {
            entityManager.persist(new VideoAnalysisClaim(videoKey, jobId, token, serverId, leaseUntil, now));
            entityManager.flush();
            return new Attempt(Kind.LEADER, jobId, removeOwnWaiter(jobId));
        }
        VideoAnalysisClaim claim = found.get();
        if (claim.isExpired(now)) {
            Long previous = claim.getLeaderJobId();
            claim.takeOver(jobId, token, serverId, leaseUntil, now);
            boolean joined = removeOwnWaiter(jobId);
            if (!previous.equals(jobId)) {
                // 죽은 대표의 작업도 끝나야 한다 — 이 분석이 끝나면 결과를 재사용하게 대기 줄에 올린다.
                park(previous, videoKey, now);
            }
            return new Attempt(Kind.LEADER, previous, joined);
        }
        if (claim.getLeaderJobId().equals(jobId)) {
            return new Attempt(Kind.BUSY, jobId, false);
        }
        park(jobId, videoKey, now);
        return new Attempt(Kind.PARKED, claim.getLeaderJobId(), false);
    }

    /** 자기 토큰의 임대를 늘린다. 빼앗겼으면 false. */
    @Transactional
    public boolean renew(String videoKey, String token, LocalDateTime leaseUntil) {
        return claims.renew(videoKey, token, leaseUntil) == 1;
    }

    /** 토큰이 맞을 때만 대표 행을 지운다. 지웠으면 true(이 작업이 아직 대표였다). */
    @Transactional
    public boolean releaseClaim(String videoKey, String token) {
        Optional<VideoAnalysisClaim> found = claims.findForUpdate(videoKey);
        if (found.isEmpty() || !found.get().getOwnerToken().equals(token)) {
            return false;
        }
        claims.delete(found.get());
        return true;
    }

    /** 임대가 아직 끝나 있고 토큰이 같을 때만 지우고 그 대표 작업 id를 돌려준다. 서버 둘이 겹쳐도 한쪽만 받는다. */
    @Transactional
    public Optional<Long> expire(String videoKey, String token, LocalDateTime now) {
        Optional<VideoAnalysisClaim> found = claims.findForUpdate(videoKey);
        if (found.isEmpty() || !found.get().getOwnerToken().equals(token) || !found.get().isExpired(now)) {
            return Optional.empty();
        }
        Long leader = found.get().getLeaderJobId();
        claims.delete(found.get());
        // 지운 순간부터 대기 줄 기준 시간을 다시 센다. 그러지 않으면 오래 기다린 줄이 바로 "대표 없는 줄"이 되어,
        // 끊긴 대표 작업이 다시 맡기 전에 기다리던 작업이 먼저 분석을 시작했다(#718 M2 첫 측정 회차 6).
        waiters.touchByVideoKey(videoKey, now);
        return Optional.of(leader);
    }

    /**
     * 대표 행을 토큰으로 잠근 채 work를 같은 트랜잭션에서 돌린다(결과 저장·완료·실패 기록의 울타리).
     * 토큰이 다르면(다른 서버가 이어받음) work를 부르지 않고 empty. work가 부르는 @Transactional 메서드는 이 트랜잭션에 합류한다.
     */
    @Transactional
    public Optional<Boolean> fenced(String videoKey, String token, BooleanSupplier work) {
        Optional<VideoAnalysisClaim> found = claims.findForUpdate(videoKey);
        if (found.isEmpty() || !found.get().getOwnerToken().equals(token)) {
            return Optional.empty();
        }
        return Optional.of(work.getAsBoolean());
    }

    @Transactional(readOnly = true)
    public List<Parked> waitersOf(String videoKey) {
        return waiters.findByVideoKeyOrderByParkedAtAscJobIdAsc(videoKey).stream()
                .map(w -> new Parked(w.getJobId(), w.getParkToken()))
                .toList();
    }

    @Transactional
    public boolean removeWaiter(Parked parked) {
        return waiters.deleteParked(parked.jobId(), parked.parkToken()) == 1;
    }

    @Transactional(readOnly = true)
    public List<VideoAnalysisClaim> expiredClaims(LocalDateTime now) {
        return claims.findExpired(now);
    }

    @Transactional(readOnly = true)
    public List<Parked> orphanWaiters(LocalDateTime before) {
        return waiters.findOrphans(before).stream()
                .map(w -> new Parked(w.getJobId(), w.getParkToken()))
                .toList();
    }

    private void park(Long jobId, String videoKey, LocalDateTime now) {
        String parkToken = UUID.randomUUID().toString();
        Optional<VideoAnalysisWaiter> existing = waiters.findById(jobId);
        if (existing.isPresent()) {
            existing.get().repark(videoKey, parkToken, now);
        } else {
            entityManager.persist(new VideoAnalysisWaiter(jobId, videoKey, parkToken, now));
        }
        entityManager.flush();
    }

    private boolean removeOwnWaiter(Long jobId) {
        Optional<VideoAnalysisWaiter> existing = waiters.findById(jobId);
        if (existing.isEmpty()) {
            return false;
        }
        waiters.delete(existing.get());
        return true;
    }
}
