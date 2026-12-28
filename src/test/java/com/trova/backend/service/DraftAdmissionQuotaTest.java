package com.trova.backend.service;

import com.trova.backend.entity.TripDraft;
import com.trova.backend.entity.TripDraftStatus;
import com.trova.backend.entity.User;
import com.trova.backend.repository.DeferredDraftRequestRepository;
import com.trova.backend.repository.TripDraftRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 일정 초안 접수가 사용자 하루 횟수를 새로 만들 때만 쓰고, 넘으면 아무것도 바꾸지 않는지(ADR 0079). */
class DraftAdmissionQuotaTest {

    private static final Long USER_ID = 7L;
    private static final List<Long> JOBS = List.of(1L);
    private static final String MESSAGE = "부산 2일";

    private final UserRepository users = mock(UserRepository.class);
    private final TripDraftRepository drafts = mock(TripDraftRepository.class);
    private final TripPlannerService planner = mock(TripPlannerService.class);
    private final DeferredDraftRequestRepository deferred = mock(DeferredDraftRequestRepository.class);
    private final AiUsageLimits limits = mock(AiUsageLimits.class);
    private final User user = mock(User.class);
    private DraftAdmissionService service;

    @BeforeEach
    void setUp() {
        service = new DraftAdmissionService(users, drafts, planner, deferred, limits);
        when(users.lockById(USER_ID)).thenReturn(Optional.of(user));
        when(drafts.findReplayableContent(eq(USER_ID), anyString(), any(), anyList())).thenReturn(Optional.empty());
    }

    private TripDraft newDraft() {
        TripDraft draft = mock(TripDraft.class);
        when(planner.prepareDraft(eq(user), eq(JOBS), eq(MESSAGE), any())).thenReturn(Optional.of(draft));
        when(drafts.save(draft)).thenReturn(draft);
        when(draft.getId()).thenReturn(50L);
        return draft;
    }

    @Test
    void 새로_만들면_하루_횟수를_한_번_쓴다() {
        newDraft();

        DraftAdmissionService.Admission admission = service.admit(USER_ID, JOBS, MESSAGE, null, null);

        assertThat(admission.outcome()).isEqualTo(DraftAdmissionService.Outcome.CREATED);
        verify(limits).consumeDraft(USER_ID);
    }

    @Test
    void 같은_입력의_재생은_하루_횟수를_쓰지_않는다() {
        when(drafts.findReplayableContent(eq(USER_ID), anyString(), any(), anyList())).thenReturn(Optional.of(9L));

        DraftAdmissionService.Admission admission = service.admit(USER_ID, JOBS, MESSAGE, null, null);

        assertThat(admission).isEqualTo(new DraftAdmissionService.Admission(DraftAdmissionService.Outcome.REPLAY, 9L));
        verify(limits, never()).consumeDraft(anyLong());
        verify(planner, never()).prepareDraft(any(), anyList(), anyString(), any());
    }

    @Test
    void 진행_중인_대체가_있어_충돌하면_하루_횟수를_쓰지_않는다() {
        TripDraft running = mock(TripDraft.class);
        when(running.getStatus()).thenReturn(TripDraftStatus.PROCESSING);
        when(running.getId()).thenReturn(3L);
        when(drafts.lockOpenReplacements(USER_ID, 20L)).thenReturn(List.of(running));

        DraftAdmissionService.Admission admission = service.admit(USER_ID, JOBS, MESSAGE, 20L, null);

        assertThat(admission).isEqualTo(new DraftAdmissionService.Admission(DraftAdmissionService.Outcome.CONFLICT, 3L));
        verify(limits, never()).consumeDraft(anyLong());
    }

    @Test
    void 하루_횟수를_넘으면_429로_끝나고_기존_질문도_새_초안도_바꾸지_않는다() {
        TripDraft waiting = mock(TripDraft.class);
        when(waiting.getStatus()).thenReturn(TripDraftStatus.NEEDS_INPUT);
        when(drafts.lockOpenReplacements(USER_ID, 20L)).thenReturn(List.of(waiting));
        TripDraft draft = newDraft();
        doThrow(new QuotaExceededException("오늘 일정 만들기를 5번 모두 사용했어요. 내일 다시 시도해주세요."))
                .when(limits).consumeDraft(USER_ID);

        assertThatThrownBy(() -> service.admit(USER_ID, JOBS, MESSAGE, 20L, null))
                .isInstanceOf(QuotaExceededException.class);

        verify(waiting, never()).markFailed(anyString());
        verify(draft, never()).recordRequest(any(), any());
        verify(drafts, never()).save(any());
        verify(deferred, never()).linkWaitingKeys(anyLong(), any(), any(), any());
        verify(deferred, never()).clearKey(anyLong(), isNull());
    }
}
