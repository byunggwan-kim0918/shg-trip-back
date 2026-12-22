package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.planning.dto.GenerateJobResponse;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import com.shg.trip.shgtrip.global.ratelimit.AbuseSignals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * TravelPlannerService 단위 테스트.
 * 일정 생성 시 TripGenerationExecutor가 호출되는지, 그리고 유저의 활성 jobId를
 * Redis(active:user:{userId})로 관리하며 기존 작업을 취소하는지 검증.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TravelPlannerServiceTest {

    @Mock
    private TripGenerationExecutor tripGenerationExecutor;

    @Mock
    private GenerationResultStore resultStore;

    @Mock
    private CancellationRegistry cancellationRegistry;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private GenerationPolicyService generationPolicyService;

    @Mock
    private GenerationEventLog eventLog;

    @Mock
    private GenerationStreamRelay relay;

    @Mock
    private GenerationAdmission admission;

    @Mock
    private ActiveUserGuard activeUserGuard;

    @Mock
    private AbuseSignals abuseSignals;

    @Mock private GenerationJobs journal;
    private TravelPlannerService service;

    @BeforeEach
    void setUp() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        service = new TravelPlannerService(
                tripGenerationExecutor, resultStore, cancellationRegistry, redisTemplate,
                generationPolicyService, eventLog, relay, admission, activeUserGuard, abuseSignals, journal,
                org.springframework.transaction.support.TransactionOperations.withoutTransaction());
        when(admission.guestUsage(anyLong())).thenReturn(new GenerationAdmission.GuestUsage(0, 0, 2));
        when(activeUserGuard.sameOwner(any(), any()))
                .thenAnswer(inv -> inv.getArgument(0) != null && inv.getArgument(0).equals(inv.getArgument(1)));
        when(eventLog.mirrorFor(anyString())).thenReturn(GenerationStream.Mirror.NONE);
    }

    @Test
    @DisplayName("일정 생성 시 TripGenerationExecutor를 호출한다")
    void startGeneration_callsOptimizedExecutor() {
        // given — 기존 활성 job 없음 (REGISTER_ACTIVE이 null 반환)
        when(redisTemplate.execute(eq(TravelPlannerService.REGISTER_ACTIVE), eq(List.of("active:user:1")),
                anyString(), eq("720000"))).thenReturn(null);

        ItineraryGenerateRequest request = createRequest();
        Long userId = 1L;

        // when
        GenerateJobResponse response = service.startGeneration(request, member(userId));

        // then
        assertThat(response.jobId()).isNotNull();
        verify(tripGenerationExecutor).execute(eq(response.jobId()), eq(request), eq(userId), any(GenerationStream.class));
        // 활성 jobId를 Redis에 등록하고 TTL을 건다
        verify(redisTemplate).execute(TravelPlannerService.REGISTER_ACTIVE, List.of("active:user:1"),
                response.jobId(), "720000");
        // 기존 작업이 없으므로 취소는 호출되지 않는다
        verify(cancellationRegistry, never()).cancel(anyString());
    }

    @Test
    @DisplayName("동일 유저의 기존 활성 job이 있으면(Redis에 잔존) 취소 후 새 작업을 시작한다")
    void startGeneration_cancelsExistingJob() {
        // given — Redis 활성 키에 기존 jobId가 남아있는 상태
        String existingJobId = "existing-job-id";
        when(redisTemplate.execute(eq(TravelPlannerService.REGISTER_ACTIVE), eq(List.of("active:user:1")),
                anyString(), eq("720000"))).thenReturn(existingJobId);

        ItineraryGenerateRequest request = createRequest();
        Long userId = 1L;

        // when
        GenerateJobResponse response = service.startGeneration(request, member(userId));

        // then
        assertThat(response.jobId()).isNotEqualTo(existingJobId);
        // 기존 job을 취소한다 (다른 인스턴스에서 시작됐을 수 있음)
        verify(cancellationRegistry).cancel(existingJobId);
        verify(tripGenerationExecutor).execute(eq(response.jobId()), eq(request), eq(userId), any(GenerationStream.class));
    }

    @Test
    @DisplayName("REGISTER_ACTIVE이 새 jobId와 같은 값을 반환해도(재시도 등) 취소하지 않는다")
    void startGeneration_doesNotCancelWhenSameJobId() {
        // given — REGISTER_ACTIVE이 새로 쓴 jobId를 그대로 되돌려주는 비정상/경합 케이스 방어
        when(redisTemplate.execute(eq(TravelPlannerService.REGISTER_ACTIVE), eq(List.of("active:user:1")),
                anyString(), eq("720000")))
                .thenAnswer(inv -> inv.getArgument(2)); // 방금 쓴 값과 동일

        // when
        GenerateJobResponse response = service.startGeneration(createRequest(), member(1L));

        // then — 자기 자신을 취소하지 않는다
        verify(cancellationRegistry, never()).cancel(response.jobId());
    }

    @Test
    @DisplayName("진행 중 작업에 다시 연결하면 매번 새 emitter를 붙이고, 작업 출력은 같은 스트림으로 유지된다")
    void openStream_reattachesFreshEmitter() {
        GenerateJobResponse response = service.startGeneration(createRequest(), member(1L));
        ArgumentCaptor<GenerationStream> captor = ArgumentCaptor.forClass(GenerationStream.class);
        verify(tripGenerationExecutor).execute(eq(response.jobId()), any(), eq(1L), captor.capture());

        when(journal.find(response.jobId())).thenReturn(new GenerationJobs.Outcome(
                response.jobId(), 1L, "RUNNING", null, false, 0, false));
        SseEmitter first = service.openStream(response.jobId(), 1L);
        SseEmitter second = service.openStream(response.jobId(), 1L);

        assertThat(second).isNotSameAs(first);
        assertThat(captor.getValue().isFinished()).isFalse();
    }

    @Test
    @DisplayName("없는 jobId·남의 jobId 스트림은 예외 없이 error 이벤트 스트림을 돌려주고 작업에 붙지 않는다")
    void openStream_unknownOrForeignJob_returnsRejectedStream() {
        GenerateJobResponse response = service.startGeneration(createRequest(), member(1L));
        when(resultStore.findForOwner(anyString(), anyLong())).thenReturn(null);

        assertThat(service.openStream("no-such-job", 1L)).isNotNull();
        assertThat(service.openStream(response.jobId(), 2L)).isNotNull();
    }

    @Test
    @DisplayName("다른 인스턴스가 돌리는 작업은 소유자에게만 Redis 기록을 이어 보낸다")
    void openStream_relaysJobRunningElsewhere() {
        SseEmitter relayed = new SseEmitter();
        when(resultStore.findForOwner(anyString(), anyLong())).thenReturn(null);
        when(valueOperations.get("active:user:1")).thenReturn("remote-job");
        when(eventLog.ownerOf("remote-job")).thenReturn(1L);
        when(relay.relay(eq("remote-job"), anyLong())).thenReturn(relayed);

        assertThat(service.openStream("remote-job", 1L)).isSameAs(relayed);
        assertThat(service.openStream("remote-job", 2L)).isNotSameAs(relayed);
        verify(relay, times(1)).relay(eq("remote-job"), anyLong());
    }

    @Test
    @DisplayName("작업을 시작하면 소유자를 기록하고 이벤트를 Redis에도 남긴다")
    void startGeneration_registersOwnerAndMirror() {
        GenerateJobResponse response = service.startGeneration(createRequest(), member(1L));

        verify(eventLog).register(response.jobId(), 1L);
        verify(eventLog).mirrorFor(response.jobId());
    }

    @Test
    @DisplayName("결과 조회는 owner가 아니면 404로 응답한다")
    void getResult_rejectsNonOwner() {
        when(journal.visible(42L, 1L)).thenReturn(true);
        when(resultStore.findForOwner("job", 1L)).thenReturn(42L);
        when(resultStore.findForOwner("job", 2L)).thenReturn(null);

        assertThat(service.getResult("job", 1L)).isEqualTo(42L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.getResult("job", 2L))
                .isInstanceOf(com.shg.trip.shgtrip.global.exception.BusinessException.class);
    }

    private static GenerationRequester member(Long userId) {
        return new GenerationRequester(userId, false, "203.0.113.7");
    }

    @Test
    @DisplayName("입장 관문이 거부하면 작업을 띄우지 않고 멱등 키도 풀어 같은 키로 다시 요청할 수 있다")
    void startGeneration_admissionRejected_doesNotLaunch() {
        when(valueOperations.setIfAbsent(eq("generation:idem:1:click-0001"), anyString(),
                eq(java.time.Duration.ofDays(1)))).thenReturn(true);
        doThrow(new RateLimitedException(ErrorCode.GENERATION_TOO_FREQUENT, 20))
                .when(admission).admit(anyString(), eq(1L), eq(false), anyString());

        assertThatThrownBy(() -> service.startGeneration(createRequest(), member(1L), "click-0001"))
                .isInstanceOf(RateLimitedException.class);

        verify(tripGenerationExecutor, never()).execute(any(), any(), any(), any());
        verify(admission).abort(anyString(), eq(1L));
        verify(abuseSignals).recordRejection("203.0.113.7");
    }

    @Test
    @DisplayName("같은 멱등 키로 다시 오면 입장 판정 없이 처음 작업의 jobId를 돌려준다")
    void startGeneration_sameIdempotencyKey_returnsEarlierJob() {
        when(journal.reserve(anyString(), eq(member(1L)), eq("click-0002"), any())).thenReturn("earlier-job");

        GenerateJobResponse response = service.startGeneration(createRequest(), member(1L), "click-0002");

        assertThat(response.jobId()).isEqualTo("earlier-job");
        verify(admission, never()).admit(anyString(), anyLong(), anyBoolean(), any());
        verify(generationPolicyService, never()).checkAllowed(anyLong());
        verify(tripGenerationExecutor, never()).execute(any(), any(), any(), any());
    }

    @Test
    @DisplayName("작업을 띄우다 실패하면 예약과 간격 제한을 되돌린다")
    void startGeneration_launchFails_abortsAdmission() {
        doThrow(new IllegalStateException("pool full"))
                .when(tripGenerationExecutor).execute(anyString(), any(), anyLong(), any());

        assertThatThrownBy(() -> service.startGeneration(createRequest(), member(1L)))
                .isInstanceOf(IllegalStateException.class);

        verify(admission).abort(anyString(), eq(1L));
    }

    @Test
    @DisplayName("자동화로 표시된 IP의 비회원은 입장 판정 전에 막고, 회원은 막지 않는다")
    void startGeneration_suspiciousGuestIp_rejected() {
        when(abuseSignals.isSuspicious("198.51.100.9")).thenReturn(true);
        when(abuseSignals.suspicionSeconds("198.51.100.9")).thenReturn(600L);

        assertThatThrownBy(() -> service.startGeneration(createRequest(),
                new GenerationRequester(5L, true, "198.51.100.9")))
                .isInstanceOf(RateLimitedException.class);
        verify(admission, never()).admit(anyString(), eq(5L), anyBoolean(), any());

        service.startGeneration(createRequest(), new GenerationRequester(6L, false, "198.51.100.9"));
        verify(admission).admit(anyString(), eq(6L), eq(false), eq("198.51.100.9"));
    }

    @Test
    @DisplayName("생성 중 로그인으로 회원에 합쳐진 비회원 작업은 회원이 이어 받는다")
    void openStream_mergedGuestJob_attachesForMember() {
        GenerateJobResponse response = service.startGeneration(createRequest(),
                new GenerationRequester(7L, true, "203.0.113.7"));
        when(activeUserGuard.sameOwner(7L, 8L)).thenReturn(true);
        when(resultStore.findForOwner(anyString(), anyLong())).thenReturn(null);
        when(journal.visible(99L, 8L)).thenReturn(true);
        when(resultStore.ownerOf("done-job")).thenReturn(7L);
        when(resultStore.findForOwner("done-job", 7L)).thenReturn(99L);

        assertThat(service.openStream(response.jobId(), 8L)).isNotNull();
        assertThat(service.getResult("done-job", 8L)).isEqualTo(99L);
        assertThatThrownBy(() -> service.getResult("done-job", 9L)).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("작업이 끝나거나 취소되면 비회원 예약을 반환한다")
    void cancelActiveJob_settlesReservation() {
        when(journal.cancelActive(1L)).thenReturn(List.of("job-x"));

        service.cancelActiveJob(1L);

        verify(admission).settle("job-x", false);
    }

    private ItineraryGenerateRequest createRequest() {
        return new ItineraryGenerateRequest(
                ItineraryGenerateRequest.PlanningMode.AUTO,
                "도쿄",
                List.of("맛집", "관광"),
                List.of("RESTAURANT", "TOURIST_ATTRACTION"),
                "MEDIUM",
                "any",
                new BigDecimal("1000000"),
                LocalDate.of(2025, 7, 1),
                LocalDate.of(2025, 7, 3),
                null,
                null,
        null  // customPlaceNames
        );
    }

    @Test
    void legacyKeyCannotLaunchAnUnverifiedSecondGeneration() {
        when(valueOperations.setIfAbsent(eq("generation:idem:1:older-key"), anyString(),
                eq(java.time.Duration.ofDays(1)))).thenReturn(false);
        when(valueOperations.get("generation:idem:1:older-key")).thenReturn("legacy", "ledger:missing");
        assertThatThrownBy(() -> service.startGeneration(createRequest(), member(1L), "older-key"))
                .isInstanceOf(BusinessException.class).extracting("errorCode")
                .isEqualTo(ErrorCode.GENERATION_ALREADY_IN_PROGRESS);
        assertThatThrownBy(() -> service.startGeneration(createRequest(), member(1L), "older-key"))
                .isInstanceOf(BusinessException.class).extracting("errorCode")
                .isEqualTo(ErrorCode.GENERATION_ALREADY_IN_PROGRESS);
        verify(admission, never()).admit(anyString(), anyLong(), anyBoolean(), anyString());
        verifyNoInteractions(tripGenerationExecutor);
    }

    @Test
    void aStaleCacheCannotReviveDeletedOrUnprovenResults() {
        when(resultStore.findForOwner("job", 1L)).thenReturn(77L);
        when(eventLog.ownerOf("job")).thenReturn(1L);
        assertThatThrownBy(() -> service.getResult("job", 1L)).isInstanceOf(BusinessException.class);
        assertThat(service.availability("job", 1L)).isEqualTo(TravelPlannerService.JobState.UNKNOWN);
        when(journal.find("job")).thenReturn(new GenerationJobs.Outcome("job", 1L, "DONE", null, false, 0, true));
        when(journal.visible(77, 1)).thenReturn(true);
        assertThat(service.availability("job", 1L)).isEqualTo(TravelPlannerService.JobState.REMOVED);
        service.openStream("job", 1L);
        verifyNoInteractions(relay);
    }
}
