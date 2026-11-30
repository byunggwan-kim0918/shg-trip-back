package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.GenerationQuotaResponse;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 생성 정책(R1 rate-limit / R2 쿼터) 단위 테스트.
 * Redis 상호작용은 목킹하고 임계값 판정·성공 리셋·쿼터 창 로직을 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class GenerationPolicyServiceTest {

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;
    @Mock private GenerationAdmission admission;
    @Mock private com.shg.trip.shgtrip.global.llm.LlmUsageMeter llmUsageMeter;

    private GenerationPolicyService service;

    private static final Long USER = 100L;
    private static final String FAIL_KEY = "generation:fail:100";
    private static final String UNBILLED_KEY = "generation:unbilled:100";

    @BeforeEach
    void setUp() {
        service = new GenerationPolicyService(redisTemplate, admission, llmUsageMeter);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
    }

    @Test
    @DisplayName("한도 미만이면 통과")
    void allowsUnderLimits() {
        when(valueOps.get(FAIL_KEY)).thenReturn("2");
        assertThatCode(() -> service.checkAllowed(USER)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("키가 없으면(=0) 통과")
    void allowsWhenNoKeys() {
        when(valueOps.get(FAIL_KEY)).thenReturn(null);
        assertThatCode(() -> service.checkAllowed(USER)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("실패 5회 도달 시 GENERATION_BLOCKED")
    void blocksAtFiveFailures() {
        when(valueOps.get(FAIL_KEY)).thenReturn("5");
        when(redisTemplate.getExpire(FAIL_KEY, TimeUnit.SECONDS)).thenReturn(3600L);
        assertThatThrownBy(() -> service.checkAllowed(USER))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_BLOCKED);
    }

    @Test
    @DisplayName("회원은 성공 생성이 몇 번이어도 총횟수로 막지 않는다")
    void memberHasNoTotalQuota() {
        lenient().when(valueOps.get("generation:quota:100")).thenReturn("50");
        assertThatCode(() -> service.checkAllowed(USER)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("미차감 생성이 3번째면 한도에 닿았다고 알리고, 안내에는 풀리는 시각을 시간 단위로 넣는다")
    void reportsReachingUnbilledLimit() {
        when(valueOps.increment(UNBILLED_KEY)).thenReturn(3L);
        lenient().when(redisTemplate.getExpire(UNBILLED_KEY, TimeUnit.SECONDS)).thenReturn(5 * 3600L - 10);

        assertThat(service.recordUnbilled(USER)).isTrue();
        assertThat(service.unbilledLimitNotice(USER))
                .isEqualTo("기준에 못 미친 생성이 24시간 안에 3번 나와 생성을 잠시 멈췄어요. 약 5시간 후 다시 만들 수 있어요.");
    }

    @Test
    @DisplayName("쿼터를 쓰지 않은 생성이 24시간에 3번 쌓이면 GENERATION_UNBILLED_LIMIT로 막는다")
    void blocksAtUnbilledLimit() {
        when(valueOps.get(FAIL_KEY)).thenReturn(null);
        when(valueOps.get(UNBILLED_KEY)).thenReturn("3");
        when(redisTemplate.getExpire(UNBILLED_KEY, TimeUnit.SECONDS)).thenReturn(7200L);
        assertThatThrownBy(() -> service.checkAllowed(USER))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_UNBILLED_LIMIT);
        when(valueOps.get(UNBILLED_KEY)).thenReturn("2");
        assertThatCode(() -> service.checkAllowed(USER)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("판정 거부로 끝난 생성은 쿼터를 올리지 않고 24시간 미차감 창을 시드한 뒤 INCR, 실패 횟수는 지운다")
    void recordsUnbilledWithoutQuota() {
        when(valueOps.increment(UNBILLED_KEY)).thenReturn(1L);
        assertThat(service.recordUnbilled(USER)).isFalse();
        verify(redisTemplate).delete(FAIL_KEY);
        verify(valueOps).setIfAbsent(UNBILLED_KEY, "0", Duration.ofHours(24));
        verify(valueOps).increment(UNBILLED_KEY);
    }

    @Test
    @DisplayName("쿼터 조회에 미차감 사용 수·한도·리셋 시각이 들어간다")
    void statusIncludesUnbilled() {
        when(valueOps.get(FAIL_KEY)).thenReturn(null);
        when(valueOps.get(UNBILLED_KEY)).thenReturn("1");
        lenient().when(redisTemplate.getExpire(UNBILLED_KEY, TimeUnit.SECONDS)).thenReturn(600L);
        var status = service.getStatus(USER, false);
        assertThat(status.unbilledUsed()).isEqualTo(1);
        assertThat(status.unbilledLimit()).isEqualTo(3);
        assertThat(status.unbilledResetAt()).isNotNull();
    }

    @Test
    @DisplayName("실패 차단이 쿼터보다 우선 (둘 다 초과여도 BLOCKED)")
    void failBlockTakesPrecedence() {
        when(valueOps.get(FAIL_KEY)).thenReturn("6");
        when(redisTemplate.getExpire(FAIL_KEY, TimeUnit.SECONDS)).thenReturn(3600L);
        assertThatThrownBy(() -> service.checkAllowed(USER))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_BLOCKED);
    }

    @Test
    @DisplayName("검증 실패 기록: 화이트리스트 코드면 INCR + 24h TTL 갱신")
    void recordsValidationFailureForCountableCode() {
        when(valueOps.increment(FAIL_KEY)).thenReturn(3L);
        service.recordValidationFailure(USER, "UNREALISTIC_BUDGET");
        verify(valueOps).increment(FAIL_KEY);
        verify(redisTemplate).expire(FAIL_KEY, Duration.ofHours(24));
    }

    @Test
    @DisplayName("검증 실패 기록: 화이트리스트 밖 코드(INVALID_INPUT)·null은 집계하지 않음")
    void skipsNonCountableValidationFailure() {
        service.recordValidationFailure(USER, "INVALID_INPUT"); // AI 포맷/미상 폴백
        service.recordValidationFailure(USER, null);            // valid 키 누락 등
        service.recordValidationFailure(USER, "SOMETHING_ELSE");
        verify(valueOps, never()).increment(FAIL_KEY);
        verify(redisTemplate, never()).expire(eq(FAIL_KEY), org.mockito.ArgumentMatchers.any(Duration.class));
    }

    @Test
    @DisplayName("성공하면 실패 횟수를 지우고 그 작업의 비회원 예약을 확정한다")
    void recordsSuccessSettlesReservation() {
        service.recordSuccess(USER, "job-1");
        verify(redisTemplate).delete(FAIL_KEY);
        verify(admission).settle("job-1", true);
    }


    @Test
    @DisplayName("회원 상태: 총횟수 한도 없음(null), 차단 아니면 blockedUntil=null")
    void memberStatusHasNoLimit() {
        when(valueOps.get(FAIL_KEY)).thenReturn("2");

        GenerationQuotaResponse status = service.getStatus(USER, false);
        assertThat(status.guest()).isFalse();
        assertThat(status.limit()).isNull();
        assertThat(status.remaining()).isNull();
        assertThat(status.blockedUntil()).isNull();
    }

    @Test
    @DisplayName("비회원 상태: 누적 사용·한도·진행 중 예약을 뺀 남은 횟수")
    void guestStatusShowsRemaining() {
        when(admission.guestUsage(USER)).thenReturn(new GenerationAdmission.GuestUsage(3, 1, 5));
        when(admission.secondsUntilNextAllowed(USER)).thenReturn(12L);

        GenerationQuotaResponse status = service.getStatus(USER, true);
        assertThat(status.guest()).isTrue();
        assertThat(status.used()).isEqualTo(3);
        assertThat(status.limit()).isEqualTo(5);
        assertThat(status.remaining()).isEqualTo(1);
        assertThat(status.nextAllowedAt()).isNotNull();
    }

    @Test
    @DisplayName("잔여 조회: 실패 5회면 blockedUntil 채워짐")
    void statusBlocked() {
        when(valueOps.get(FAIL_KEY)).thenReturn("5");
        when(redisTemplate.getExpire(FAIL_KEY, TimeUnit.SECONDS)).thenReturn(3600L);

        GenerationQuotaResponse status = service.getStatus(USER, false);
        assertThat(status.blockedUntil()).isNotNull();
    }

    @Test
    @DisplayName("대화 입력: 분당 한도 초과는 PLANNING_008")
    void tripChatRateLimitPerMinute() {
        when(valueOps.increment("tripchat:rate:min:100")).thenReturn((long) GenerationPolicyService.MAX_TRIP_CHAT_PER_MINUTE + 1);
        assertThatThrownBy(() -> service.checkTripChatAllowed(USER))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.TRIP_CHAT_RATE_LIMITED);
    }

    @Test
    @DisplayName("대화 입력: 일일 한도 초과는 PLANNING_008, Redis 장애 시 통과")
    void tripChatRateLimitPerDayAndFailOpen() {
        when(valueOps.increment("tripchat:rate:min:100")).thenReturn(1L);
        when(valueOps.increment("tripchat:rate:day:100")).thenReturn((long) GenerationPolicyService.MAX_TRIP_CHAT_PER_DAY + 1);
        assertThatThrownBy(() -> service.checkTripChatAllowed(USER))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.TRIP_CHAT_RATE_LIMITED);

        when(valueOps.increment("tripchat:rate:min:100")).thenThrow(new RuntimeException("redis down"));
        assertThatCode(() -> service.checkTripChatAllowed(USER)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("탈퇴 시 남은 TTL 그대로 카운터를 식별 해시로 옮기고 원래 키는 지운다")
    void parksCountersWithRemainingTtl() {
        when(valueOps.get(UNBILLED_KEY)).thenReturn("2");
        when(redisTemplate.getExpire(UNBILLED_KEY, TimeUnit.SECONDS)).thenReturn(1000L);

        service.parkCountersForWithdrawal(USER, java.util.List.of("h1", "h2"));

        verify(valueOps).set("generation:unbilled:ident:h1", "2", Duration.ofSeconds(1000));
        verify(valueOps).set("generation:unbilled:ident:h2", "2", Duration.ofSeconds(1000));
        verify(redisTemplate).delete(UNBILLED_KEY);
        verify(redisTemplate, never()).delete(FAIL_KEY);
    }

    @Test
    @DisplayName("재가입 시 식별 해시의 카운터를 새 사용자로 되돌린다")
    void restoresCountersOnSignup() {
        when(valueOps.get("generation:unbilled:ident:h1")).thenReturn("3");
        when(redisTemplate.getExpire("generation:unbilled:ident:h1", TimeUnit.SECONDS)).thenReturn(600L);

        service.restoreCountersOnSignup("h1", 200L);

        verify(valueOps).set("generation:unbilled:200", "3", Duration.ofSeconds(600));
        verify(redisTemplate).delete("generation:unbilled:ident:h1");
    }

    @Test
    @DisplayName("대화 입력: 부적절 표현 횟수를 세고 기준에 닿으면 하루 동안 잠근다")
    void tripChatAbuseLocksAtLimit() {
        when(valueOps.setIfAbsent(startsWith("tripchat:abuse-turn:100:"), eq("1"), eq(Duration.ofHours(24))))
                .thenReturn(true);
        when(valueOps.increment("tripchat:abuse:100")).thenReturn(1L, 3L);
        assertThat(service.recordTripChatAbuse(USER, "t1")).isEqualTo(1);
        verify(redisTemplate, never()).expire("tripchat:abuse:100", Duration.ofHours(24));

        assertThat(service.recordTripChatAbuse(USER, "t2")).isEqualTo(3);
        verify(redisTemplate).expire("tripchat:abuse:100", Duration.ofHours(24));

        when(valueOps.get("tripchat:abuse:100")).thenReturn("3");
        assertThatThrownBy(() -> service.checkTripChatAllowed(USER))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.TRIP_CHAT_LOCKED);
    }

    @Test
    @DisplayName("대화 입력: 같은 턴을 다시 보내면 부적절 표현을 다시 세지 않는다")
    void tripChatAbuseCountsTurnOnce() {
        when(valueOps.setIfAbsent("tripchat:abuse-turn:100:t1", "1", Duration.ofHours(24))).thenReturn(false);
        when(valueOps.get("tripchat:abuse:100")).thenReturn("1");

        assertThat(service.recordTripChatAbuse(USER, "t1")).isEqualTo(1);
        verify(valueOps, never()).increment("tripchat:abuse:100");
    }

    @Test
    @DisplayName("대화 입력: 통과하면 지금까지 센 부적절 표현 횟수를 돌려준다")
    void tripChatAllowedReturnsAbuseCount() {
        when(valueOps.get("tripchat:abuse:100")).thenReturn("2");
        when(valueOps.increment(startsWith("tripchat:rate:"))).thenReturn(1L);

        assertThat(service.checkTripChatAllowed(USER)).isEqualTo(2);
    }

    @Test
    @DisplayName("대화 입력: 부적절 표현 카운터는 Redis 장애 시 0으로 보고 막지 않는다")
    void tripChatAbuseFailsOpen() {
        when(valueOps.get("tripchat:abuse:100")).thenThrow(new RuntimeException("redis down"));
        when(valueOps.setIfAbsent(startsWith("tripchat:abuse-turn:"), eq("1"), eq(Duration.ofHours(24))))
                .thenThrow(new RuntimeException("redis down"));

        assertThat(service.tripChatAbuseCount(USER)).isZero();
        assertThat(service.recordTripChatAbuse(USER, "t1")).isZero();
    }

    @Test
    @DisplayName("비회원이 로그인하면 반복 실패 차단을 회원 쪽으로 옮기고, 회원 쪽이 더 크면 그대로 둔다")
    void carriesGuestCountersToMember() {
        when(valueOps.get("generation:fail:7")).thenReturn("5");
        when(redisTemplate.getExpire("generation:fail:7", TimeUnit.SECONDS)).thenReturn(900L);
        when(valueOps.get("generation:fail:8")).thenReturn("1");
        when(valueOps.get("generation:unbilled:7")).thenReturn("1");
        when(redisTemplate.getExpire("generation:unbilled:7", TimeUnit.SECONDS)).thenReturn(900L);
        when(valueOps.get("generation:unbilled:8")).thenReturn("3");

        service.carryGuestCounters(7L, 8L);

        verify(valueOps).set("generation:fail:8", "5", Duration.ofSeconds(900));
        verify(valueOps, never()).set(eq("generation:unbilled:8"), anyString(), any(Duration.class));
        verify(redisTemplate).delete("generation:fail:7");
        verify(redisTemplate).delete("generation:unbilled:7");
    }
}
