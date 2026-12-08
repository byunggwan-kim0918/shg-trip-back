package com.shg.trip.shgtrip.global.llm;

import java.time.Duration;

/** 검증을 마친 작업 하나의 호출 설정. */
public record LlmRoute(LlmTask task, LlmProvider provider, String model, String effort, int maxOutputTokens,
                       Duration timeout, int maxAttempts, boolean retryTimeouts, int reasoningHeadroom,
                       String cacheTtl, boolean forcedToolChoice) {

    /** 호출부가 계산한 응답 몫에 추론 몫을 더하고 모델 상한으로 자른다. */
    public long outputTokens(long replyTokens) {
        return Math.min(replyTokens + reasoningHeadroom, maxOutputTokens);
    }

    public boolean reasoningOff() {
        return "none".equals(effort);
    }
}
