package com.shg.trip.shgtrip.global.llm;

import java.time.Duration;

/**
 * 공급자와 무관한 호출 한 건. 공급자 캐시가 맞도록 바뀌지 않는 지침은 system에, 요청마다 다른 값은 user에 둔다.
 *
 * @param system          고정 지침. 없으면 null
 * @param schema          구조화 응답 형식. 글로 받으면 null
 * @param maxOutputTokens 응답 몫. 추론 몫과 모델 상한은 경로가 더하고 자른다
 * @param timeout         경로 시간 제한보다 짧게 끊을 때만 준다. 없으면 null
 */
public record LlmRequest(LlmTask task, String system, String user, LlmSchema schema, long maxOutputTokens,
                         Duration timeout) {

    public static LlmRequest of(LlmTask task, String system, String user, long maxOutputTokens) {
        return new LlmRequest(task, system, user, null, maxOutputTokens, null);
    }

    public LlmRequest withSchema(LlmSchema s) {
        return new LlmRequest(task, system, user, s, maxOutputTokens, timeout);
    }

    public LlmRequest withTimeout(Duration t) {
        return new LlmRequest(task, system, user, schema, maxOutputTokens, t);
    }

    public LlmRequest withMaxOutputTokens(long tokens) {
        return new LlmRequest(task, system, user, schema, tokens, timeout);
    }

    /** 경로 시간 제한과 요청 제한 중 짧은 것. */
    public Duration effectiveTimeout(LlmRoute route) {
        return timeout == null || timeout.compareTo(route.timeout()) > 0 ? route.timeout() : timeout;
    }

    /** 사용량을 받지 못한 응답의 입력 토큰 추정. 한국어는 한 글자가 한 토큰 안팎이라 글자 수를 그대로 쓴다. */
    long estimatedInputTokens() {
        return (system == null ? 0 : system.length()) + (user == null ? 0 : user.length());
    }
}
