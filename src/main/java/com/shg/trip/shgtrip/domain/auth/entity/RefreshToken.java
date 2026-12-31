package com.shg.trip.shgtrip.domain.auth.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.redis.core.RedisHash;
import org.springframework.data.redis.core.TimeToLive;
import org.springframework.data.redis.core.index.Indexed;

import java.util.concurrent.TimeUnit;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@RedisHash("refresh_token")
public class RefreshToken {

    @Id
    private String token;

    @Indexed
    private Long userId;

    // 회전 전후에 공유한다. 기존 저장본에는 없다.
    private String sessionId;

    private boolean revoked;

    /** 회전으로 이 토큰을 대체한 새 토큰. 동시 요청 유예 판정에 쓴다. */
    private String replacedBy;

    // 새 토큰으로 로그아웃할 때 다른 기기의 토큰까지 전부 읽지 않는다.
    private String previousToken;

    private long revokedAt;

    @TimeToLive(unit = TimeUnit.MILLISECONDS)
    private long expiration;

    public void bindSession(String id) {
        if (sessionId != null) throw new IllegalStateException("session already assigned");
        sessionId = id;
    }

    public void revoke(String replacedBy) {
        this.revoked = true;
        this.replacedBy = replacedBy;
        this.revokedAt = System.currentTimeMillis();
    }
}
