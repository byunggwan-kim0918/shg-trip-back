package com.shg.trip.shgtrip.global.security;

import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 한 번 로그인한 기기에서 발급된 모든 토큰이 같은 서버 세션을 공유한다. */
@Component
@RequiredArgsConstructor
public class LoginSessions {

    public static final String REQUEST_SESSION = "shg.auth.verified-session";
    private static final String PREFIX = "auth:login:";

    private final StringRedisTemplate redis;
    private final JwtProperties properties;

    public String openMember(Long userId) {
        return open(userId, properties.memberMaxLifetime().toMillis());
    }

    public String migrateMember(long userId, long remainingMs) {
        return open(userId, Math.min(remainingMs, properties.memberMaxLifetime().toMillis()));
    }

    public String open(long userId, long lifetimeMs) {
        requireTime(lifetimeMs);
        String id = UUID.randomUUID().toString();
        redis.opsForValue().set(PREFIX + id, Long.toString(userId), Duration.ofMillis(lifetimeMs));
        return id;
    }

    // 탈퇴 표시와 로그인 유효성을 한 번에 확인한다. 조회 실패를 유효한 세션으로 간주하지 않는다.
    public boolean active(long userId, String id) {
        if (id == null || id.isBlank()) return false;
        List<String> values = redis.opsForValue().multiGet(List.of(PREFIX + id, WithdrawnUserRegistry.key(userId)));
        return values != null && Long.toString(userId).equals(values.get(0)) && values.get(1) == null;
    }

    /** 회원의 만료 시각은 최초 발급 시에만 설정한다. 비회원은 정상 회전 시 기존 활동 기간을 연장한다. */
    public long remaining(String id, Long userId, long tokenTtlMs, boolean renewGuest) {
        if (!active(userId, id)) throw expired();
        requireTime(tokenTtlMs);
        String key = PREFIX + id;
        long ttl = remainingMillis(key);
        if (renewGuest) {
            if (!Boolean.TRUE.equals(redis.expire(key, Duration.ofMillis(tokenTtlMs)))) throw expired();
            ttl = remainingMillis(key);
        }
        return Math.min(ttl, tokenTtlMs);
    }

    private long remainingMillis(String key) {
        Long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
        if (ttl == null) throw expired();
        return requireTime(ttl);
    }

    public void close(String id) {
        if (id != null) redis.delete(PREFIX + id);
    }

    private static long requireTime(long millis) {
        // JWT와 브라우저 쿠키의 만료 시각은 초 단위다.
        if (millis < 1000) throw expired();
        return millis;
    }

    private static BusinessException expired() {
        return new BusinessException(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
    }
}
