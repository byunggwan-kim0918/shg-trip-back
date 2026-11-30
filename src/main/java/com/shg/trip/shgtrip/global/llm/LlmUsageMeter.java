package com.shg.trip.shgtrip.global.llm;

import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.Usage;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * 모든 LLM 응답의 토큰 사용량을 비용(마이크로 USD)으로 바꿔 Valkey 일일 카운터에 더한다. 여러 서버가 같은 합계를 본다.
 * 호출 지점마다 세지 않도록 {@code AnthropicClient} 한 곳에서 응답을 받을 때 센다.
 */
@Slf4j
@Component
public class LlmUsageMeter {

    static final String COST_KEY = "llm:cost:";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final Duration KEY_TTL = Duration.ofDays(3);
    private static final BigDecimal MICROS_PER_USD = BigDecimal.valueOf(1_000_000);
    private static final BigDecimal TOKENS_PER_PRICE_UNIT = BigDecimal.valueOf(1_000_000);

    public enum State { OPEN, GUESTS_CLOSED, CLOSED }

    private final StringRedisTemplate redis;
    private final LlmBudgetProperties properties;
    private final Clock clock;

    public LlmUsageMeter(StringRedisTemplate redis, LlmBudgetProperties properties, Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.clock = clock;
    }

    /** 응답 하나의 비용을 더한다. 세지 못해도 이미 받은 응답은 그대로 쓴다. */
    public void record(Message message) {
        if (message == null) return;
        try {
            long micros = costMicros(message.model().asString(), message.usage());
            if (micros <= 0) return;
            String key = costKey();
            Long total = redis.opsForValue().increment(key, micros);
            if (total != null && total == micros) redis.expire(key, KEY_TTL);
            warnOnCrossing(total == null ? 0 : total, micros);
        } catch (RuntimeException e) {
            log.warn("LLM 사용량 기록 실패: {}", e.getMessage());
        }
    }

    long costMicros(String model, Usage usage) {
        LlmBudgetProperties.Price p = properties.priceOf(model);
        BigDecimal usd = p.input().multiply(BigDecimal.valueOf(usage.inputTokens()))
                .add(p.output().multiply(BigDecimal.valueOf(usage.outputTokens())))
                .add(p.cacheRead().multiply(BigDecimal.valueOf(usage.cacheReadInputTokens().orElse(0L))))
                .add(p.cacheWrite().multiply(BigDecimal.valueOf(usage.cacheCreationInputTokens().orElse(0L))))
                .divide(TOKENS_PER_PRICE_UNIT, 9, RoundingMode.HALF_UP);
        return usd.multiply(MICROS_PER_USD).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    /** 오늘(KST) 쓴 비용(USD). 읽지 못하면 0이다. */
    public BigDecimal spentTodayUsd() {
        try {
            String v = redis.opsForValue().get(costKey());
            return v == null ? BigDecimal.ZERO
                    : new BigDecimal(v).divide(MICROS_PER_USD, 6, RoundingMode.HALF_UP);
        } catch (RuntimeException e) {
            log.warn("LLM 사용량 조회 실패: {}", e.getMessage());
            return BigDecimal.ZERO;
        }
    }

    public State state() {
        BigDecimal limit = properties.dailyUsdLimit();
        if (limit.signum() <= 0) return State.OPEN;
        BigDecimal spent = spentTodayUsd();
        if (spent.compareTo(limit) >= 0) return State.CLOSED;
        if (spent.compareTo(limit.multiply(properties.guestShare())) >= 0) return State.GUESTS_CLOSED;
        return State.OPEN;
    }

    /** 새 LLM 작업을 받기 전에 부른다. 이미 시작한 생성은 끝까지 돈다. */
    public void requireOpen(boolean guest) {
        State state = state();
        if (state == State.CLOSED || (guest && state == State.GUESTS_CLOSED)) {
            throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY, secondsUntilReset());
        }
    }

    private long secondsUntilReset() {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(KST));
        return Math.max(60, Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(KST)).toSeconds());
    }

    private void warnOnCrossing(long totalMicros, long addedMicros) {
        BigDecimal limitMicros = properties.dailyUsdLimit().multiply(MICROS_PER_USD);
        if (limitMicros.signum() <= 0) return;
        for (BigDecimal share : new BigDecimal[]{properties.guestShare(), new BigDecimal("0.8"), BigDecimal.ONE}) {
            long threshold = limitMicros.multiply(share).longValue();
            if (totalMicros >= threshold && totalMicros - addedMicros < threshold) {
                log.warn("LLM 일일 비용 {}% 도달: ${} / ${}", share.movePointRight(2).intValue(),
                        BigDecimal.valueOf(totalMicros).divide(MICROS_PER_USD, 2, RoundingMode.HALF_UP),
                        properties.dailyUsdLimit());
            }
        }
    }

    private String costKey() {
        return COST_KEY + properties.scope() + ":" + today();
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(KST));
    }
}
