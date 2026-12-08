package com.shg.trip.shgtrip.global.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 서비스 전체 LLM 비용 상한(하루, KST). 상한에 닿으면 새 생성·대화 해석을 받지 않는다.
 *
 * @param dailyUsdLimit 하루 비용 상한(USD). 0이면 끈다
 * @param guestShare    비회원 생성을 멈추는 비율. 상한의 이 비율을 쓰면 남은 몫은 회원에게 남긴다
 * @param prices        모델 id → 백만 토큰당 USD. 표에 없는 모델은 {@link #fallback}으로 센다
 * @param fallback      가격표에 없는 모델의 단가. 비싼 쪽으로 잡아 비용을 적게 세지 않는다
 * @param scope         사용량을 모으는 묶음. 배치 보강 비용이 사용자 생성 상한을 닫지 않게 배치는 따로 센다
 */
@ConfigurationProperties(prefix = "llm.budget")
public record LlmBudgetProperties(BigDecimal dailyUsdLimit, BigDecimal guestShare, Map<String, Price> prices,
                                  Price fallback, String scope) {

    /** 백만 토큰당 USD. cacheWrite는 기본 보관 시간(Anthropic 5분, OpenAI 30분) 캐시 쓰기 단가다. */
    public record Price(BigDecimal input, BigDecimal output, BigDecimal cacheRead, BigDecimal cacheWrite) {
    }

    public LlmBudgetProperties {
        if (dailyUsdLimit == null) dailyUsdLimit = new BigDecimal("10");
        if (guestShare == null) guestShare = new BigDecimal("0.5");
        // 공급자 공시 표준 단가(OpenAI는 입력 27만 2천 토큰 이하). 캐시 쓰기는 입력의 1.25배다.
        if (prices == null || prices.isEmpty()) prices = Map.of(
                "gpt-6-luna", new Price(new BigDecimal("0.10"), new BigDecimal("0.50"),
                        new BigDecimal("0.01"), new BigDecimal("0.125")),
                "gpt-6.1-terra", new Price(new BigDecimal("1.00"), new BigDecimal("5.00"),
                        new BigDecimal("0.05"), new BigDecimal("1.25")),
                "gpt-6.2-sol", new Price(new BigDecimal("2.00"), new BigDecimal("10.00"),
                        new BigDecimal("0.10"), new BigDecimal("2.50")),
                "gpt-6.2-astra", new Price(new BigDecimal("8.00"), new BigDecimal("40.00"),
                        new BigDecimal("0.40"), new BigDecimal("10.00")),
                "claude-haiku-5-5", new Price(new BigDecimal("0.10"), new BigDecimal("0.50"),
                        new BigDecimal("0.01"), new BigDecimal("0.125")),
                "claude-sonnet-5-5", new Price(new BigDecimal("2.00"), new BigDecimal("10.00"),
                        new BigDecimal("0.10"), new BigDecimal("2.50")));
        if (scope == null || scope.isBlank()) scope = "service";
        if (fallback == null) fallback = new Price(new BigDecimal("4.00"), new BigDecimal("20.00"),
                new BigDecimal("0.20"), new BigDecimal("5.00"));
    }

    public static LlmBudgetProperties defaults() {
        return new LlmBudgetProperties(null, null, null, null, null);
    }

    /** Batch API 단가. 두 공급자 모두 표준 단가의 절반이다. */
    public Price batchPriceOf(String model) {
        Price p = priceOf(model);
        return new Price(half(p.input()), half(p.output()), half(p.cacheRead()), half(p.cacheWrite()));
    }

    private static BigDecimal half(BigDecimal value) {
        return value.divide(BigDecimal.valueOf(2));
    }

    public Price priceOf(String model) {
        if (model == null) return fallback;
        Price exact = prices.get(model);
        if (exact != null) return exact;
        // 응답 모델 id에 날짜 접미사가 붙어도 같은 단가를 쓴다.
        return prices.entrySet().stream().filter(e -> model.startsWith(e.getKey())).map(Map.Entry::getValue)
                .findFirst().orElse(fallback);
    }
}
