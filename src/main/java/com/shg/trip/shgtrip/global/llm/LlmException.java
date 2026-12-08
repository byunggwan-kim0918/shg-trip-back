package com.shg.trip.shgtrip.global.llm;

import java.time.Duration;

/** 공급자 호출 실패를 공급자와 무관한 종류로 나눈다. 원래 예외는 cause에 남긴다. */
public class LlmException extends RuntimeException {

    public enum Kind {
        /** 요청 거절(429). 다시 보내도 된다. */
        RATE_LIMITED(true, false),
        /** 사용 한도·잔액 소진. 기다려도 풀리지 않는다. */
        QUOTA_EXCEEDED(false, false),
        /** 공급자 5xx·과부하·보내기 전 연결 실패. */
        TRANSIENT(true, false),
        /** 응답 시간 초과. 공급자가 처리해 비용이 났을 수 있다. */
        TIMEOUT(false, true),
        /** 요청 형식·모델·파라미터 오류(400·404·422). 같은 요청은 다시 거절된다. */
        INVALID_REQUEST(false, false),
        /** 모델·주소를 찾지 못했다(404). 설정 문제라 요청 내용과 무관하게 같은 실패가 이어진다. */
        NOT_FOUND(false, false),
        /** 키·권한 오류. */
        AUTH(false, false),
        /** 설정에서 끈 공급자로 가는 호출. 보내지 않았다. */
        PROVIDER_DISABLED(false, false),
        /** 기다리는 중 스레드가 중단됐다. */
        CANCELLED(false, true),
        /** 보낸 뒤 응답을 잃었다. 공급자가 처리했는지 모른다. */
        UNKNOWN_OUTCOME(false, true);

        final boolean retryable;
        final boolean maybeBilled;

        Kind(boolean retryable, boolean maybeBilled) {
            this.retryable = retryable;
            this.maybeBilled = maybeBilled;
        }
    }

    private final Kind kind;
    private final Duration retryAfter;
    private final LlmUsage usage;

    public LlmException(Kind kind, String message) {
        this(kind, message, null, null);
    }

    public LlmException(Kind kind, String message, Duration retryAfter, Throwable cause) {
        this(kind, message, retryAfter, cause, null);
    }

    public LlmException(Kind kind, String message, Duration retryAfter, Throwable cause, LlmUsage usage) {
        super(message, cause);
        this.kind = kind;
        this.retryAfter = retryAfter;
        this.usage = usage;
    }

    public Kind kind() {
        return kind;
    }

    /** 공급자가 알려 준 재시도 대기. 없으면 null. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** 공급자가 실패 응답과 함께 돌려준 사용량. 없으면 null. */
    public LlmUsage usage() {
        return usage;
    }

    public boolean retryable() {
        return kind.retryable;
    }

    /** 공급자가 요청을 처리해 비용이 났을 수 있다. 같은 요청을 바로 다시 보내면 두 번 낼 수 있다. */
    public boolean maybeBilled() {
        return kind.maybeBilled;
    }
}
