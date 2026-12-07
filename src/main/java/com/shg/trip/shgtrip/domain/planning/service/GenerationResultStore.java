package com.shg.trip.shgtrip.domain.planning.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 서버 재시작·멀티 인스턴스에서도 결과를 찾도록 Redis에 둔다.
 * 새로고침 재조회를 위해 TTL 동안 삭제하지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GenerationResultStore {

    private static final String KEY_PREFIX = "gen:result:";
    static final Duration TTL = Duration.ofMinutes(10);

    private final StringRedisTemplate redisTemplate;

    /** 값은 "itineraryId:userId"다. jobId만 아는 다른 사용자를 조회에서 걸러낸다. */
    public void save(String jobId, Long itineraryId, Long userId) {
        redisTemplate.opsForValue().set(key(jobId), value(itineraryId, userId), TTL);
    }

    static String key(String jobId) {
        return KEY_PREFIX + jobId;
    }

    static String value(Long itineraryId, Long userId) {
        return itineraryId + ":" + userId;
    }

    /** 결과를 만든 사용자. 결과가 없으면 null. */
    public Long ownerOf(String jobId) {
        String value = redisTemplate.opsForValue().get(key(jobId));
        if (value == null) return null;
        int sep = value.indexOf(':');
        return sep < 0 ? null : Long.parseLong(value.substring(sep + 1));
    }

    /** 결과가 없거나 owner가 다르면 null. */
    public Long findForOwner(String jobId, Long userId) {
        String value = redisTemplate.opsForValue().get(key(jobId));
        if (value == null) return null;
        int sep = value.indexOf(':');
        if (sep < 0 || !value.substring(sep + 1).equals(String.valueOf(userId))) return null;
        return Long.parseLong(value.substring(0, sep));
    }
}
