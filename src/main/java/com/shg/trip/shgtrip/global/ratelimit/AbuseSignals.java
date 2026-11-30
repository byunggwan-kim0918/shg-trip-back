package com.shg.trip.shgtrip.global.ratelimit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 한도에 계속 부딪히는 IP를 자동화 요청으로 보고 잠시 비회원 발급·비회원 생성을 막는다.
 * 회원 요청과 이미 받은 비회원 세션의 조회는 막지 않아 공용 IP의 정상 사용자 피해를 줄인다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AbuseSignals {

    private static final String REJECT_KEY = "abuse:rejects:";
    private static final String FLAG_KEY = "abuse:flag:";
    private static final Duration REJECT_WINDOW = Duration.ofMinutes(10);
    private static final Duration FLAG_TTL = Duration.ofHours(1);
    // 한 사람이 화면에서 한도 안내를 여러 번 보는 것보다 훨씬 많아야 자동화로 본다.
    static final int REJECTS_TO_FLAG = 60;

    private final StringRedisTemplate redisTemplate;

    public void recordRejection(String ip) {
        if (ip == null) return;
        try {
            String key = REJECT_KEY + ip;
            Long count = redisTemplate.opsForValue().increment(key);
            if (count != null && count == 1) redisTemplate.expire(key, REJECT_WINDOW);
            if (count != null && count == REJECTS_TO_FLAG) {
                redisTemplate.opsForValue().set(FLAG_KEY + ip, "1", FLAG_TTL);
                log.warn("자동화 의심 IP 표시 ip={} rejects={}", mask(ip), count);
            }
        } catch (RuntimeException e) {
            log.debug("거부 기록 실패: {}", e.getMessage());
        }
    }

    public boolean isSuspicious(String ip) {
        if (ip == null) return false;
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(FLAG_KEY + ip));
        } catch (RuntimeException e) {
            return false;
        }
    }

    public long suspicionSeconds(String ip) {
        try {
            Long ttl = redisTemplate.getExpire(FLAG_KEY + ip);
            return ttl == null || ttl < 0 ? FLAG_TTL.toSeconds() : ttl;
        } catch (RuntimeException e) {
            return FLAG_TTL.toSeconds();
        }
    }

    /** 로그에 전체 IP를 남기지 않는다. */
    static String mask(String ip) {
        int cut = Math.max(ip.lastIndexOf('.'), ip.lastIndexOf(':'));
        return cut > 0 ? ip.substring(0, cut) + ".*" : "*";
    }
}
