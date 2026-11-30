package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.GenerationQuotaResponse;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.llm.LlmUsageMeter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 생성 정책(rate-limit·쿼터)을 다중 인스턴스 전역에서 Redis 카운터로 관리한다.
 *
 * <p>정책마다 세는 대상이 달라 중복이 아니다. 간격·동시 생성·비회원 누적 횟수는 {@link GenerationAdmission}이 맡는다:
 * <ul>
 *   <li><b>실패 rate-limit</b>: enrich valid:false(비현실 입력)만 세고 5회면 24h 차단한다.
 *       서버 오류·AI 출력 문제는 사용자 책임이 아니라 세지 않는다.</li>
 *   <li><b>미차감 한도</b>: 쿼터를 쓰지 않고 끝난 생성(판정 거부)을 24h 창에서 3회까지만 허용한다.
 *       같은 조건의 재시도가 LLM 비용만 쓰며 끝없이 반복되지 않게 한다.</li>
 * </ul>
 *
 * <p>차단 체크는 진입부(동기)에서, INCR/DEL은 executor 스레드에서 일어난다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GenerationPolicyService {

    private static final String FAIL_KEY_PREFIX = "generation:fail:";
    private static final String UNBILLED_KEY_PREFIX = "generation:unbilled:";
    static final int MAX_FAILURES = 5;
    static final int MAX_UNBILLED = 3;
    private static final Duration FAIL_TTL = Duration.ofHours(24);
    private static final Duration UNBILLED_TTL = Duration.ofHours(24);
    private static final String IDENTITY_SUFFIX = "ident:";

    // 대화 입력은 자유 입력 답마다 Haiku를 부른다. 한 세션은 보통 4~6회다.
    private static final String TRIP_CHAT_MINUTE_KEY_PREFIX = "tripchat:rate:min:";
    private static final String TRIP_CHAT_DAY_KEY_PREFIX = "tripchat:rate:day:";
    static final int MAX_TRIP_CHAT_PER_MINUTE = 20;
    static final int MAX_TRIP_CHAT_PER_DAY = 200;
    private static final Duration TRIP_CHAT_MINUTE_TTL = Duration.ofMinutes(1);
    private static final Duration TRIP_CHAT_DAY_TTL = Duration.ofDays(1);
    /** 대화 답이 욕설·모욕으로 판정된 횟수. 기준에 닿으면 그때부터 하루 동안 대화 입력을 막는다. */
    private static final String TRIP_CHAT_ABUSE_KEY_PREFIX = "tripchat:abuse:";
    private static final String TRIP_CHAT_ABUSE_TURN_KEY_PREFIX = "tripchat:abuse-turn:";
    public static final int MAX_TRIP_CHAT_ABUSE = 3;
    private static final Duration TRIP_CHAT_ABUSE_TTL = Duration.ofHours(24);

    /**
     * 사용자 입력 문제만 실패로 센다. AI 포맷 오류·{@code valid} 키 누락("INVALID_INPUT" 폴백)·미상 코드를
     * 세면 정상 사용자가 AI 변덕으로 24h 차단된다.
     */
    private static final Set<String> COUNTABLE_ERROR_CODES = Set.of(
            "UNREALISTIC_BUDGET", "CONFLICTING_THEMES", "INVALID_DESTINATION", "INVALID_DATE_RANGE");

    private final StringRedisTemplate redisTemplate;
    private final GenerationAdmission admission;
    private final LlmUsageMeter llmUsageMeter;

    /**
     * 차단이면 SSE 시작 전에 BusinessException(TOO_MANY_REQUESTS)을 던진다.
     */
    public void checkAllowed(Long userId) {
        long fails = getCount(FAIL_KEY_PREFIX + userId);
        if (fails >= MAX_FAILURES) {
            throw new BusinessException(ErrorCode.GENERATION_BLOCKED,
                    blockMessage(getTtlSeconds(FAIL_KEY_PREFIX + userId)));
        }
        if (getCount(UNBILLED_KEY_PREFIX + userId) >= MAX_UNBILLED) {
            throw new BusinessException(ErrorCode.GENERATION_UNBILLED_LIMIT,
                    unbilledMessage(getTtlSeconds(UNBILLED_KEY_PREFIX + userId)));
        }
    }

    /**
     * {@link #COUNTABLE_ERROR_CODES}에 해당할 때만 실패를 센다.
     */
    public void recordValidationFailure(Long userId, String errorCode) {
        // AI가 케이싱을 흔들어도 화이트리스트 집계가 새지 않게 정규화한다.
        String normalized = errorCode == null ? null : errorCode.trim().toUpperCase();
        if (normalized == null || !COUNTABLE_ERROR_CODES.contains(normalized)) {
            log.info("enrich valid:false but errorCode '{}' not countable — rate-limit 집계 제외 (user {})",
                    errorCode, userId);
            return;
        }
        // Redis 블립이 생성 critical path(SSE/story)를 깨지 않게 정책 부기 예외는 삼킨다.
        try {
            String key = FAIL_KEY_PREFIX + userId;
            // INCR/EXPIRE만 쓰면 TTL이 빠져 임계 도달 시 영구 차단될 수 있어 TTL과 함께 NX로 먼저 시드한다.
            redisTemplate.opsForValue().setIfAbsent(key, "0", FAIL_TTL);
            Long count = redisTemplate.opsForValue().increment(key);
            redisTemplate.expire(key, FAIL_TTL); // 마지막 실패로부터 24h 슬라이딩
            log.info("Generation validation failure for user {} — code={}, count={}", userId, normalized, count);
        } catch (Exception e) {
            log.warn("recordValidationFailure best-effort 실패 (user {}): {}", userId, e.getMessage());
        }
    }

    /** 일정을 저장한 생성. 비회원 예약을 확정한다. best-effort라 Redis 오류가 critical path를 깨지 않는다. */
    public void recordSuccess(Long userId, String jobId) {
        admission.settle(jobId, true);
        try {
            redisTemplate.delete(FAIL_KEY_PREFIX + userId);
        } catch (Exception e) {
            log.warn("recordSuccess best-effort 실패 (user {}): {}", userId, e.getMessage());
        }
    }

    /**
     * 판정 거부로 끝난 생성. 쿼터 대신 24h 창 카운터를 올린다. best-effort라 Redis 오류가 critical path를 깨지 않는다.
     *
     * @return 이번 생성으로 한도에 닿았으면 true. Redis 오류면 false
     */
    public boolean recordUnbilled(Long userId) {
        try {
            redisTemplate.delete(FAIL_KEY_PREFIX + userId);
            long count = incrementWindow(UNBILLED_KEY_PREFIX + userId, UNBILLED_TTL);
            log.info("Generation unbilled for user {} — unbilled used={}", userId, count);
            return count >= MAX_UNBILLED;
        } catch (Exception e) {
            log.warn("recordUnbilled best-effort 실패 (user {}): {}", userId, e.getMessage());
            return false;
        }
    }

    /** 미차감 한도에 닿은 응답에 붙이는 안내. Redis 오류면 기본 창(24h)으로 쓴다. */
    public String unbilledLimitNotice(Long userId) {
        try {
            return unbilledMessage(getTtlSeconds(UNBILLED_KEY_PREFIX + userId));
        } catch (Exception e) {
            return unbilledMessage(null);
        }
    }

    /**
     * 대화 입력 해석 호출 제한(고정 창). Redis 장애 시에는 통과시킨다. 입력을 막는 쪽 피해가 더 크다.
     *
     * @return 지금까지 센 부적절 표현 횟수. 해석 맥락의 경고 문구에 쓴다
     */
    public int checkTripChatAllowed(Long userId) {
        llmUsageMeter.requireOpen(false);
        int abuse = tripChatAbuseCount(userId);
        if (abuse >= MAX_TRIP_CHAT_ABUSE) throw new BusinessException(ErrorCode.TRIP_CHAT_LOCKED);
        long perMinute;
        long perDay;
        try {
            perMinute = incrementWindow(TRIP_CHAT_MINUTE_KEY_PREFIX + userId, TRIP_CHAT_MINUTE_TTL);
            perDay = perMinute > MAX_TRIP_CHAT_PER_MINUTE ? 0
                    : incrementWindow(TRIP_CHAT_DAY_KEY_PREFIX + userId, TRIP_CHAT_DAY_TTL);
        } catch (Exception e) {
            log.warn("checkTripChatAllowed 조회 실패 — 통과(fail-open, user {}): {}", userId, e.getMessage());
            return abuse;
        }
        if (perMinute > MAX_TRIP_CHAT_PER_MINUTE) {
            throw new BusinessException(ErrorCode.TRIP_CHAT_RATE_LIMITED);
        }
        if (perDay > MAX_TRIP_CHAT_PER_DAY) {
            throw new BusinessException(ErrorCode.TRIP_CHAT_RATE_LIMITED,
                    "오늘 대화 답변 한도(" + MAX_TRIP_CHAT_PER_DAY + "회)를 모두 사용했어요. 내일 다시 이어서 할 수 있어요.");
        }
        return abuse;
    }

    /** Redis 장애 시 0. */
    int tripChatAbuseCount(Long userId) {
        try {
            return (int) getCount(TRIP_CHAT_ABUSE_KEY_PREFIX + userId);
        } catch (Exception e) {
            log.warn("tripChatAbuseCount 조회 실패 (user {}): {}", userId, e.getMessage());
            return 0;
        }
    }

    /**
     * 욕설·모욕 답을 센다. 기준에 닿은 순간부터 다시 하루를 잠가, 첫 경고 뒤 하루가 거의 지나 닿아도 바로 풀리지 않게 한다.
     *
     * 응답을 못 받은 사용자가 같은 턴을 다시 보내도 한 번만 센다.
     *
     * @return 이번까지 센 횟수. Redis 장애 시 0
     */
    public int recordTripChatAbuse(Long userId, String clientTurnId) {
        String key = TRIP_CHAT_ABUSE_KEY_PREFIX + userId;
        try {
            Boolean firstTime = redisTemplate.opsForValue()
                    .setIfAbsent(TRIP_CHAT_ABUSE_TURN_KEY_PREFIX + userId + ":" + clientTurnId, "1", TRIP_CHAT_ABUSE_TTL);
            if (!Boolean.TRUE.equals(firstTime)) return (int) getCount(key);
            long count = incrementWindow(key, TRIP_CHAT_ABUSE_TTL);
            if (count >= MAX_TRIP_CHAT_ABUSE) redisTemplate.expire(key, TRIP_CHAT_ABUSE_TTL);
            return (int) count;
        } catch (Exception e) {
            log.warn("recordTripChatAbuse 실패 (user {}): {}", userId, e.getMessage());
            return 0;
        }
    }

    private long incrementWindow(String key, Duration ttl) {
        redisTemplate.opsForValue().setIfAbsent(key, "0", ttl);
        Long count = redisTemplate.opsForValue().increment(key);
        restoreTtlIfMissing(key, ttl);
        return count != null ? count : 0;
    }

    /**
     * 시드(NX)와 INCR 사이에 키가 만료되면 INCR이 TTL 없는 키를 만들어 사용자가 영구 차단된다.
     * -1(TTL 없음)일 때만 다시 건다.
     */
    private void restoreTtlIfMissing(String key, Duration ttl) {
        Long remaining = redisTemplate.getExpire(key);
        if (remaining != null && remaining == -1) {
            redisTemplate.expire(key, ttl);
        }
    }

    /** 탈퇴 직전 카운터를 소셜 계정 식별 해시로 옮긴다. 재가입으로 차단이 초기화되지 않게 한다. */
    public void parkCountersForWithdrawal(Long userId, List<String> identityHashes) {
        moveCounters(String.valueOf(userId), identityHashes.stream().map(h -> IDENTITY_SUFFIX + h).toList());
    }

    public void restoreCountersOnSignup(String identityHash, Long newUserId) {
        moveCounters(IDENTITY_SUFFIX + identityHash, List.of(String.valueOf(newUserId)));
    }

    /** 비회원이 로그인해도 반복 실패·부적절 표현 차단이 풀리지 않게 회원 쪽으로 옮긴다. 회원 쪽이 더 크면 그대로 둔다. */
    public void carryGuestCounters(Long guestId, Long memberId) {
        for (String prefix : List.of(FAIL_KEY_PREFIX, UNBILLED_KEY_PREFIX, TRIP_CHAT_ABUSE_KEY_PREFIX)) {
            String from = prefix + guestId;
            try {
                long guestCount = getCount(from);
                Long ttl = getTtlSeconds(from);
                if (guestCount == 0 || ttl == null) continue;
                if (getCount(prefix + memberId) < guestCount) {
                    redisTemplate.opsForValue().set(prefix + memberId, String.valueOf(guestCount), Duration.ofSeconds(ttl));
                }
                redisTemplate.delete(from);
            } catch (Exception e) {
                log.warn("비회원 카운터 이전 실패 ({}): {}", from, e.getMessage());
            }
        }
    }

    private void moveCounters(String fromSuffix, List<String> toSuffixes) {
        if (toSuffixes.isEmpty()) return;
        for (String prefix : List.of(FAIL_KEY_PREFIX, UNBILLED_KEY_PREFIX, TRIP_CHAT_ABUSE_KEY_PREFIX)) {
            String from = prefix + fromSuffix;
            try {
                String value = redisTemplate.opsForValue().get(from);
                Long ttl = getTtlSeconds(from);
                if (value == null || ttl == null) continue;
                for (String to : toSuffixes) {
                    redisTemplate.opsForValue().set(prefix + to, value, Duration.ofSeconds(ttl));
                }
                redisTemplate.delete(from);
            } catch (Exception e) {
                log.warn("생성 카운터 이전 실패 ({}): {}", from, e.getMessage());
            }
        }
    }

    /**
     * Redis 장애 시 배지가 UI를 500으로 깨지 않게 기본값을 돌려준다(fail-open).
     * 비회원 남은 횟수는 진행 중 예약을 뺀 값이라 동시에 연 두 탭이 같은 횟수를 보지 않는다.
     */
    public GenerationQuotaResponse getStatus(Long userId, boolean guest) {
        try {
            OffsetDateTime blockedUntil = null;
            if (getCount(FAIL_KEY_PREFIX + userId) >= MAX_FAILURES) {
                blockedUntil = ttlToInstant(getTtlSeconds(FAIL_KEY_PREFIX + userId));
            }
            long unbilled = getCount(UNBILLED_KEY_PREFIX + userId);
            OffsetDateTime unbilledResetAt = ttlToInstant(getTtlSeconds(UNBILLED_KEY_PREFIX + userId));
            long wait = admission.secondsUntilNextAllowed(userId);
            OffsetDateTime nextAllowedAt = wait > 0 ? OffsetDateTime.now().plusSeconds(wait) : null;
            if (!guest) {
                return GenerationQuotaResponse.member(blockedUntil, (int) unbilled, MAX_UNBILLED, unbilledResetAt,
                        nextAllowedAt);
            }
            GenerationAdmission.GuestUsage usage = admission.guestUsage(userId);
            return GenerationQuotaResponse.guest(usage.used(), usage.limit(), usage.remaining(), blockedUntil,
                    (int) unbilled, MAX_UNBILLED, unbilledResetAt, nextAllowedAt);
        } catch (Exception e) {
            log.warn("getStatus 조회 실패 — 기본값 반환(fail-open, user {}): {}", userId, e.getMessage());
            return guest ? GenerationQuotaResponse.guest(0, admission.guestLimit(), admission.guestLimit(), null, 0,
                    MAX_UNBILLED, null, null)
                    : GenerationQuotaResponse.member(null, 0, MAX_UNBILLED, null, null);
        }
    }

    private long getCount(String key) {
        String v = redisTemplate.opsForValue().get(key);
        if (v == null) return 0;
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 남은 TTL(초). 키 없음/만료없음이면 null. */
    private Long getTtlSeconds(String key) {
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        return (ttl != null && ttl > 0) ? ttl : null;
    }

    private OffsetDateTime ttlToInstant(Long ttlSeconds) {
        return ttlSeconds != null ? OffsetDateTime.now().plusSeconds(ttlSeconds) : null;
    }

    private String blockMessage(Long ttlSeconds) {
        long hours = ttlSeconds != null ? (ttlSeconds + 3599) / 3600 : 24;
        return "입력 검증에 " + MAX_FAILURES + "회 실패해 생성이 일시 제한됐어요. 약 " + hours
                + "시간 후 다시 시도할 수 있어요. 여행지·기간·예산을 현실적으로 조정해 주세요.";
    }

    private String unbilledMessage(Long ttlSeconds) {
        long hours = ttlSeconds != null ? (ttlSeconds + 3599) / 3600 : 24;
        return "기준에 못 미친 생성이 24시간 안에 " + MAX_UNBILLED + "번 나와 생성을 잠시 멈췄어요. 약 " + hours
                + "시간 후 다시 만들 수 있어요.";
    }

}
