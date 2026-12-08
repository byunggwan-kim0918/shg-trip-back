package com.shg.trip.shgtrip.domain.place.batch;

import com.shg.trip.shgtrip.global.llm.LlmBudgetProperties;

import java.util.List;
import java.util.Locale;

/**
 * v1 보강 실행 전 견적. 요청당 토큰은 프롬프트 갈래별 실측 평균이고 단가는 보강 배치 경로 모델의 Batch 단가다.
 * 같은 요청 묶기로 줄어드는 몫은 빼지 않아 상한 쪽 값이다.
 */
final class EnrichEstimate {

    private EnrichEstimate() {}

    /** 프롬프트 갈래별 요청당 토큰. 규칙은 system 캐시로 읽힌다. */
    record Profile(int placeTokens, int ruleTokens, int outputTokens) {}

    static final Profile KOREAN_DINING = new Profile(110, 840, 42);
    static final Profile KOREAN_SIGHT = new Profile(110, 840, 240);
    // 해외 프롬프트는 한국어 이름·알려진 정도 규칙이 붙어 규칙이 두 배 넘게 길다.
    static final Profile OVERSEAS_DINING = new Profile(160, 2_100, 70);
    static final Profile OVERSEAS_SIGHT = new Profile(150, 1_850, 280);

    /** 국가·식당 여부별 대상 수. */
    record Line(String country, boolean dining, long targets) {
        Profile profile() {
            boolean overseas = OverseasEnrichment.isOverseas(country);
            if (dining) return overseas ? OVERSEAS_DINING : KOREAN_DINING;
            return overseas ? OVERSEAS_SIGHT : KOREAN_SIGHT;
        }
    }

    /**
     * @param cachedUsd    규칙이 캐시로 읽힐 때
     * @param uncachedUsd  캐시가 하나도 맞지 않을 때(Batch 캐시는 보장되지 않는다)
     */
    record Total(long requests, long inputTokens, long outputTokens, double cachedUsd, double uncachedUsd) {
        String summary() {
            return String.format(Locale.ROOT, "요청 %,d건, 입력 약 %,d토큰(규칙 포함), 출력 약 %,d토큰, 예상 $%.2f(캐시 미적중 시 $%.2f)",
                    requests, inputTokens, outputTokens, cachedUsd, uncachedUsd);
        }
    }

    /** @param price 백만 토큰당 USD */
    static Total of(List<Line> lines, long maxRequests, LlmBudgetProperties.Price price) {
        long budget = maxRequests > 0 ? maxRequests : Long.MAX_VALUE;
        long requests = 0, placeTokens = 0, ruleTokens = 0, outputTokens = 0;
        for (Line line : lines) {
            long n = Math.min(line.targets(), budget - requests);
            if (n <= 0) break;
            Profile p = line.profile();
            requests += n;
            placeTokens += n * p.placeTokens();
            ruleTokens += n * p.ruleTokens();
            outputTokens += n * p.outputTokens();
        }
        double inputUsd = price.input().doubleValue();
        double output = outputTokens * price.output().doubleValue() / 1e6;
        double cached = placeTokens * inputUsd / 1e6 + ruleTokens * price.cacheRead().doubleValue() / 1e6 + output;
        double uncached = (placeTokens + ruleTokens) * inputUsd / 1e6 + output;
        return new Total(requests, placeTokens + ruleTokens, outputTokens, cached, uncached);
    }
}
