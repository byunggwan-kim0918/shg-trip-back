package com.shg.trip.shgtrip.global.exception;

import lombok.Getter;

/** 429 응답에 Retry-After(초)를 싣는다. */
@Getter
public class RateLimitedException extends BusinessException {

    private final long retryAfterSeconds;

    public RateLimitedException(ErrorCode errorCode, long retryAfterSeconds) {
        super(errorCode);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public RateLimitedException(ErrorCode errorCode, String message, long retryAfterSeconds) {
        super(errorCode, message);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }
}
