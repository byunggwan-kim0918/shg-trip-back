package com.shg.trip.shgtrip.global.llm;

/**
 * 공급자 원본 사용량을 정산 단위로 맞춘 값. 세 입력 칸은 겹치지 않는다.
 *
 * @param inputTokens     캐시와 무관하게 낸 입력
 * @param cacheReadTokens 캐시에서 읽은 입력
 * @param cacheWriteTokens 캐시에 쓴 입력
 * @param longCacheWriteTokens cacheWriteTokens 중 긴 보관(12h)으로 쓴 몫. 쓰기 단가가 기본 보관의 두 배다
 * @param outputTokens    출력. 추론 토큰을 포함한다
 * @param reasoningTokens 출력 중 추론 토큰. 비용은 outputTokens로만 센다
 * @param reported        공급자가 사용량을 돌려줬는가. false면 값은 상한 쪽 추정이다
 */
public record LlmUsage(LlmProvider provider, String model, long inputTokens, long cacheReadTokens,
                       long cacheWriteTokens, long longCacheWriteTokens, long outputTokens, long reasoningTokens,
                       boolean reported) {

    public static LlmUsage estimated(LlmProvider provider, String model, long inputTokens, long outputTokens) {
        return new LlmUsage(provider, model, inputTokens, 0, 0, 0, outputTokens, 0, false);
    }

    /** 공급자가 센 입력 전체. */
    public long totalInputTokens() {
        return inputTokens + cacheReadTokens + cacheWriteTokens;
    }
}
