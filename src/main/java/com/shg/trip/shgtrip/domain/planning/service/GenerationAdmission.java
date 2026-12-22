package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.global.config.GuestProperties;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import com.shg.trip.shgtrip.global.llm.LlmUsageMeter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * AI 생성 입장 관문. 간격·전체 동시 생성·비회원 누적 횟수·IP·일일 상한을 Lua 한 번으로 판정하고 예약한다.
 * <p>
 * 비회원 횟수는 시작할 때 예약하고({@link #admit}) 성공하면 확정, 그 밖의 끝(실패·취소·만료)은 반환한다({@link #settle}).
 * 예약은 만료 시각을 점수로 둔 ZSET이라 서버가 죽어 반환을 못 해도 {@code reservationTtl} 뒤에는 스스로 풀린다.
 * 시도 수(IP·일일)는 반환하지 않아 실패 요청을 되풀이해 LLM 비용을 쓰는 것도 막는다.
 */
@Slf4j
@Component
public class GenerationAdmission {

    static final String INTERVAL_KEY = "generation:interval:";
    static final String ACTIVE_KEY = "generation:active";
    static final String GUEST_USED_KEY = "generation:guest:used:";
    static final String GUEST_RESERVED_KEY = "generation:guest:reserved:";
    static final String GUEST_IP_KEY = "generation:guest:ip:";
    static final String MEMBER_DAY_KEY = "generation:member:day:";
    static final String GUEST_GLOBAL_DAY_KEY = "generation:guest:global";
    static final String ADMISSION_KEY = "generation:admission:";
    static final String COUNTED_KEY = "generation:counted:";
    /** {@link TravelPlannerService}가 사용자의 진행 중 작업을 적어 두는 키. */
    static final String ACTIVE_USER_KEY = "active:user:";
    private static final Duration DAY = Duration.ofDays(1);

    private static final RedisScript<List> ADMIT = new DefaultRedisScript<>("""
            local now = tonumber(ARGV[1])
            local job = ARGV[2]
            local resTtl = tonumber(ARGV[6])
            local pttl = redis.call('PTTL', KEYS[1])
            if pttl > 0 then return {'INTERVAL', pttl} end
            -- 새 요청은 같은 사용자의 진행 중 작업을 취소하므로 그 작업의 몫은 세지 않는다.
            local previous = redis.call('GET', KEYS[9])
            local function own(k)
              if previous and redis.call('ZSCORE', k, previous) then return 1 end
              return 0
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            if redis.call('ZCARD', KEYS[2]) - own(KEYS[2]) >= tonumber(ARGV[5]) then return {'BUSY', 30000} end
            local function count(k) return tonumber(redis.call('GET', k) or '0') end
            if ARGV[3] == '1' then
              redis.call('ZREMRANGEBYSCORE', KEYS[4], '-inf', now)
              if count(KEYS[3]) + redis.call('ZCARD', KEYS[4]) - own(KEYS[4]) >= tonumber(ARGV[7]) then
                return {'GUEST_TOTAL', 0}
              end
              if count(KEYS[5]) >= tonumber(ARGV[8]) then return {'GUEST_IP', redis.call('PTTL', KEYS[5])} end
              if count(KEYS[7]) >= tonumber(ARGV[10]) then return {'GUEST_GLOBAL', redis.call('PTTL', KEYS[7])} end
            elseif tonumber(ARGV[9]) > 0 and count(KEYS[6]) >= tonumber(ARGV[9]) then
              return {'MEMBER_DAY', redis.call('PTTL', KEYS[6])}
            end
            local function bump(k)
              if redis.call('INCR', k) == 1 then redis.call('PEXPIRE', k, ARGV[11]) end
            end
            redis.call('SET', KEYS[1], job, 'PX', ARGV[4])
            redis.call('ZADD', KEYS[2], now + resTtl, job)
            redis.call('PEXPIRE', KEYS[2], resTtl)
            if ARGV[3] == '1' then
              redis.call('ZADD', KEYS[4], now + resTtl, job)
              redis.call('PEXPIRE', KEYS[4], resTtl)
              bump(KEYS[5])
              bump(KEYS[7])
            else
              bump(KEYS[6])
            end
            redis.call('SET', KEYS[8], ARGV[12], 'PX', resTtl)
            return {'OK', 0}
            """, List.class);

    /**
     * 일정을 저장한 작업은 예약이 이미 반환됐어도(저장 직전 취소) 한 번 센다. 확정 표시(NX)로 같은 작업을 두 번 세지 않는다.
     */
    private static final RedisScript<Long> SETTLE = new DefaultRedisScript<>("""
            redis.call('ZREM', KEYS[1], ARGV[1])
            local removed = redis.call('ZREM', KEYS[2], ARGV[1])
            if ARGV[2] == '1' and redis.call('SET', KEYS[4], '1', 'NX', 'PX', ARGV[4]) then
              redis.call('INCR', KEYS[3])
              redis.call('PEXPIRE', KEYS[3], ARGV[3])
            end
            return removed
            """, Long.class);

    private final StringRedisTemplate redis;
    private final GenerationLimitProperties limits;
    private final LlmUsageMeter llmUsageMeter;
    private final Duration guestUsedTtl;
    private final Clock clock;
    private final GenerationJobs jobs;

    // 확정 횟수는 DB의 누적값을 복제한다. 재시도 순서가 바뀌어도 두 번 더하지 않는다.
    private static final RedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            redis.call('ZREM',KEYS[1],ARGV[1])
            redis.call('ZREM',KEYS[2],ARGV[1])
            if ARGV[2]=='1' then
                local used=tonumber(redis.call('GET',KEYS[3]) or '0')
                if not used or used<=tonumber(ARGV[3]) then
                    redis.call('SET',KEYS[3],ARGV[3],'PX',ARGV[4])
                end
            end
            if redis.call('GET',KEYS[4])==ARGV[1] then redis.call('DEL',KEYS[4]) end
            return 1
            """, Long.class);
    private static final RedisScript<Long> CLEAR_INTERVAL = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end
            return 0
            """, Long.class);

    public GenerationAdmission(StringRedisTemplate redis, GenerationLimitProperties limits,
                               GuestProperties guestProperties, LlmUsageMeter llmUsageMeter, Clock clock, GenerationJobs jobs) {
        this.jobs = jobs;
        this.redis = redis;
        this.limits = limits;
        this.llmUsageMeter = llmUsageMeter;
        // 누적 횟수는 비회원 세션보다 먼저 사라지면 안 된다.
        this.guestUsedTtl = guestProperties.sessionTtl();
        this.clock = clock;
    }

    /**
     * @param clientIp 비회원 IP 상한에만 쓴다. 모르면 null
     * @throws RateLimitedException 한도에 닿았을 때. Redis가 응답하지 않으면 비용 보호를 위해 비회원은 막고 회원은 통과시킨다
     */
    public void admit(String jobId, long userId, boolean guest, String clientIp) {
        llmUsageMeter.requireOpen(guest);
        String ip = clientIp == null || clientIp.isBlank() ? "unknown" : clientIp;
        List<String> keys = List.of(
                INTERVAL_KEY + userId,
                ACTIVE_KEY,
                GUEST_USED_KEY + userId,
                GUEST_RESERVED_KEY + userId,
                GUEST_IP_KEY + ip,
                MEMBER_DAY_KEY + userId,
                GUEST_GLOBAL_DAY_KEY,
                ADMISSION_KEY + jobId,
                ACTIVE_USER_KEY + userId);
        List<?> result;
        try {
            result = redis.execute(ADMIT, keys,
                    String.valueOf(clock.millis()), jobId, guest ? "1" : "0",
                    String.valueOf(limits.minInterval().toMillis()),
                    String.valueOf(limits.globalConcurrent()),
                    String.valueOf(limits.reservationTtl().toMillis()),
                    String.valueOf(limits.guestTotal()),
                    String.valueOf(limits.guestPerIpDaily()),
                    String.valueOf(limits.memberDaily()),
                    String.valueOf(limits.globalGuestDaily()),
                    String.valueOf(DAY.toMillis()),
                    userId + ":" + (guest ? "1" : "0"));
        } catch (RuntimeException e) {
            if (guest) {
                log.warn("생성 입장 판정 실패, 비회원 거부 (user {}): {}", userId, e.getMessage());
                throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY, 30);
            }
            log.warn("생성 입장 판정 실패, 회원 통과 (user {}): {}", userId, e.getMessage());
            return;
        }
        String verdict = result == null || result.isEmpty() ? "OK" : String.valueOf(result.get(0));
        long waitMs = result != null && result.size() > 1 ? Long.parseLong(String.valueOf(result.get(1))) : 0;
        long waitSec = Math.max(1, (waitMs + 999) / 1000);
        switch (verdict) {
            case "OK" -> { }
            case "INTERVAL" -> throw new RateLimitedException(ErrorCode.GENERATION_TOO_FREQUENT,
                    "일정 생성은 " + waitSec + "초 뒤에 다시 요청할 수 있어요.", waitSec);
            case "BUSY", "GUEST_GLOBAL" -> throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY, waitSec);
            case "GUEST_TOTAL" -> throw new RateLimitedException(ErrorCode.GENERATION_QUOTA_EXCEEDED,
                    "비회원 무료 생성 " + limits.guestTotal() + "회를 모두 사용했어요. 로그인하면 계속 만들 수 있어요.",
                    DAY.toSeconds());
            case "GUEST_IP" -> throw new RateLimitedException(ErrorCode.GENERATION_DAILY_LIMIT,
                    "같은 네트워크에서 오늘 만들 수 있는 비회원 일정 수를 모두 사용했어요. 로그인하면 계속 만들 수 있어요.",
                    waitSec);
            case "MEMBER_DAY" -> throw new RateLimitedException(ErrorCode.GENERATION_DAILY_LIMIT, waitSec);
            default -> throw new IllegalStateException("알 수 없는 입장 판정: " + verdict);
        }
    }

    /**
     * 생성이 끝났을 때 부른다. 같은 작업을 여러 번 불러도 비회원 횟수는 한 번만 확정된다.
     *
     * @param success 일정을 저장했을 때만 true
     * @return 원장 정산까지 확인된 경우에만 true. 나머지는 종료 시 다시 확인한다.
     */
    public boolean settle(String jobId, boolean success) {
        try {
            var outcome = jobs.find(jobId);
            if (outcome != null) {
                if (outcome.live() || outcome.settled()) return outcome.settled();
                Long done = redis.execute(RELEASE, List.of(ACTIVE_KEY, GUEST_RESERVED_KEY + outcome.owner(),
                                GUEST_USED_KEY + outcome.owner(), ACTIVE_USER_KEY + outcome.owner()),
                        jobId, outcome.guest() ? "1" : "0", Integer.toString(outcome.used()),
                        Long.toString(guestUsedTtl.toMillis()));
                if (!Long.valueOf(1L).equals(done)) return false;
                jobs.settled(jobId);
                return true;
            }
            // 배포 전에 시작된 환승 작업은 Redis 예약만 존재한다.
            String owner = redis.opsForValue().get(ADMISSION_KEY + jobId);
            if (owner == null) {
                redis.opsForZSet().remove(ACTIVE_KEY, jobId);
                return false;
            }
            String userId = owner.substring(0, owner.indexOf(':'));
            if (success && !owner.endsWith(":1")) {
                redis.opsForZSet().remove(ACTIVE_KEY, jobId);
                return false;
            }
            redis.execute(SETTLE, List.of(ACTIVE_KEY, GUEST_RESERVED_KEY + userId, GUEST_USED_KEY + userId,
                            COUNTED_KEY + jobId),
                    jobId, success ? "1" : "0", String.valueOf(guestUsedTtl.toMillis()),
                    String.valueOf(limits.reservationTtl().toMillis()));
        } catch (RuntimeException e) {
            log.warn("생성 예약 정리 지연 type={}", e.getClass().getSimpleName());
        }
        return false;
    }

    void closeUncommitted(String jobId) {
        try {
            jobs.fail(jobId);
        } catch (RuntimeException failed) {
            log.warn("미완료 작업 종료 지연 type={}", failed.getClass().getSimpleName());
        }
    }

    /** 실패로 끝난 입장(작업을 띄우지 못함)은 간격 제한도 풀어 바로 다시 요청할 수 있게 한다. */
    public void abort(String jobId, long userId) {
        settle(jobId, false);
        try {
            redis.execute(CLEAR_INTERVAL, List.of(INTERVAL_KEY + userId), jobId);
        } catch (RuntimeException e) {
            log.warn("생성 간격 해제 실패 (user {}): {}", userId, e.getMessage());
        }
    }

    public record GuestUsage(int used, int reserved, int limit) {
        public int remaining() {
            return Math.max(0, limit - used - reserved);
        }
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    void recoverReservations() {
        for (String job : jobs.pendingSettlements()) settle(job, false);
    }

    public GuestUsage guestUsage(long userId) {
        var recorded = jobs.usage(userId);
        if (recorded != null) return recorded;
        String used = redis.opsForValue().get(GUEST_USED_KEY + userId);
        Long reserved = redis.opsForZSet().count(GUEST_RESERVED_KEY + userId, clock.millis(), Double.POSITIVE_INFINITY);
        return new GuestUsage(used == null ? 0 : Integer.parseInt(used), reserved == null ? 0 : reserved.intValue(),
                limits.guestTotal());
    }

    /** 비회원이 세션을 이어 쓰는 동안 누적 횟수가 먼저 사라지지 않게 한다. */
    public void extendGuestUsage(long userId) {
        try {
            redis.expire(GUEST_USED_KEY + userId, guestUsedTtl);
        } catch (RuntimeException e) {
            log.warn("비회원 누적 횟수 연장 실패 (user {}): {}", userId, e.getMessage());
        }
    }

    public int guestLimit() {
        return limits.guestTotal();
    }

    /** 다음 생성을 요청할 수 있을 때까지 남은 초. 바로 가능하면 0. */
    public long secondsUntilNextAllowed(long userId) {
        Long ttl = redis.getExpire(INTERVAL_KEY + userId);
        return ttl == null || ttl < 0 ? 0 : ttl;
    }
}
