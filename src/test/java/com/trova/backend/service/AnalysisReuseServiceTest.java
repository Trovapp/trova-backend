package com.trova.backend.service;

import com.trova.backend.queue.ShareJobQueue;
import com.trova.backend.repository.VideoAnalysisResultRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 같은 영상의 대표·대기 목록 동작(#601) — DB·대기열은 모의. */
class AnalysisReuseServiceTest {

    private final ShareJobQueue queue = mock(ShareJobQueue.class);
    private final ProcessingJobLifecycleService lifecycle = mock(ProcessingJobLifecycleService.class);
    private AnalysisReuseService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectProvider<ShareJobQueue> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(queue);
        service = new AnalysisReuseService(mock(VideoAnalysisResultRepository.class), lifecycle, provider,
                new SimpleMeterRegistry(), true, Duration.ofDays(7), Clock.systemDefaultZone());
    }

    @Test
    void 첫_작업은_대표가_되고_같은_영상의_다음_작업은_대기하며_다른_영상은_따로_대표가_된다() {
        assertThat(service.claim("yt:a", 1L)).isEqualTo(AnalysisReuseService.Claim.LEADER);
        assertThat(service.claim("yt:a", 2L)).isEqualTo(AnalysisReuseService.Claim.PARKED);
        assertThat(service.claim("yt:b", 3L)).isEqualTo(AnalysisReuseService.Claim.LEADER);
    }

    @Test
    void 대표가_끝나면_대기_작업을_한_번씩만_다시_넣고_다음_작업은_새_대표가_된다() {
        service.claim("yt:a", 1L);
        service.claim("yt:a", 2L);
        service.claim("yt:a", 2L); // 멈춘 작업 다시 보내기로 같은 작업이 또 와도 한 번만 올라간다.

        service.release("yt:a", 1L);

        verify(queue).enqueue(2L);
        assertThat(service.claim("yt:a", 4L)).isEqualTo(AnalysisReuseService.Claim.LEADER);
        assertThat(service.consumeJoined(2L)).isTrue();
        assertThat(service.consumeJoined(2L)).isFalse();
    }

    @Test
    void 대표가_아닌_작업의_해제는_무시한다() {
        service.claim("yt:a", 1L);
        service.claim("yt:a", 2L);

        service.release("yt:a", 2L);

        verify(queue, never()).enqueue(anyLong());
        assertThat(service.claim("yt:a", 3L)).isEqualTo(AnalysisReuseService.Claim.PARKED);
    }

    @Test
    void 결정적_실패로_끝나면_대기_작업을_다시_넣지_않고_같은_문구로_끝낸다() {
        service.claim("yt:a", 1L);
        service.claim("yt:a", 2L);

        service.release("yt:a", 1L, "볼 수 없는 게시물");

        verify(lifecycle).failAnalysisIfInProgress(2L, "볼 수 없는 게시물");
        verifyNoInteractions(queue);
        assertThat(service.consumeJoined(2L)).isFalse();
    }

    @SuppressWarnings("unchecked")
    private AnalysisReuseService withClaims(AnalysisClaimService claims) {
        ObjectProvider<ShareJobQueue> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(queue);
        return new AnalysisReuseService(mock(VideoAnalysisResultRepository.class), lifecycle, provider,
                new SimpleMeterRegistry(), true, Duration.ofDays(7), Clock.systemDefaultZone(), claims);
    }

    @Test
    void DB_대표를_끄면_예전처럼_서버_메모리에서만_합류한다() {
        AnalysisClaimService claims = mock(AnalysisClaimService.class);
        when(claims.isEnabled()).thenReturn(false);
        AnalysisReuseService local = withClaims(claims);

        AnalysisReuseService.Ticket first = local.acquire("yt:a", 1L);
        AnalysisReuseService.Ticket second = local.acquire("yt:a", 2L);
        local.release(first, null);

        assertThat(first.claim()).isEqualTo(AnalysisReuseService.Claim.LEADER);
        assertThat(first.token()).isNull();
        assertThat(second.claim()).isEqualTo(AnalysisReuseService.Claim.PARKED);
        verify(claims, never()).claim(anyString(), anyLong());
        verify(queue).enqueue(2L);
    }

    @Test
    void DB_맡기가_실패하면_서버_메모리_합류로_넘겨_분석을_이어간다() {
        AnalysisClaimService claims = mock(AnalysisClaimService.class);
        when(claims.isEnabled()).thenReturn(true);
        doThrow(new IllegalStateException("DB 끊김")).when(claims).claim(anyString(), anyLong());
        AnalysisReuseService fallback = withClaims(claims);

        AnalysisReuseService.Ticket ticket = fallback.acquire("yt:a", 1L);

        assertThat(ticket.claim()).isEqualTo(AnalysisReuseService.Claim.LEADER);
        assertThat(ticket.token()).isNull();
        // 토큰이 없으면 울타리 없이 바로 기록한다.
        assertThat(fallback.guarded(ticket, () -> true)).isTrue();
        fallback.release(ticket, null);
        verify(claims, never()).release(anyString(), anyLong(), anyString(), isNull());
    }

    @Test
    void DB_대표를_빼앗기면_울타리가_기록을_막는다() {
        AnalysisClaimService claims = mock(AnalysisClaimService.class);
        when(claims.isEnabled()).thenReturn(true);
        when(claims.claim("yt:a", 1L)).thenReturn(
                new AnalysisClaimService.Result(AnalysisClaimStore.Kind.LEADER, "tok", 1L, false));
        when(claims.fenced(eq("yt:a"), eq("tok"), any()))
                .thenReturn(Optional.empty());
        AnalysisReuseService db = withClaims(claims);

        AnalysisReuseService.Ticket ticket = db.acquire("yt:a", 1L);
        boolean[] ran = {false};

        assertThat(db.guarded(ticket, () -> { ran[0] = true; return true; })).isFalse();
        assertThat(ran[0]).isFalse();
    }
}
