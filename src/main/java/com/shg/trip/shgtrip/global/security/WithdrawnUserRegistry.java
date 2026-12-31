package com.shg.trip.shgtrip.global.security;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** 탈퇴·병합된 사용자에게 이미 발급한 접근 토큰의 남은 수명 동안 표시를 유지한다. */
@Component
@RequiredArgsConstructor
public class WithdrawnUserRegistry {

    private static final String KEY_PREFIX = "auth:withdrawn:";

    private final StringRedisTemplate redisTemplate;
    private final JwtProperties jwtProperties;

    static String key(long userId) {
        return KEY_PREFIX + userId;
    }

    public void mark(Long userId) {
        redisTemplate.opsForValue().set(key(userId), "1",
                Duration.ofMillis(jwtProperties.accessExpiration()));
    }

    public boolean isWithdrawn(Long userId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(key(userId)));
    }
}
