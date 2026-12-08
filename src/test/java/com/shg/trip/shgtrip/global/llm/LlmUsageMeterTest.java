package com.shg.trip.shgtrip.global.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class LlmUsageMeterTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final LlmUsageMeter meter = new LlmUsageMeter(redis, LlmBudgetProperties.defaults(), Clock.systemUTC());

    private static LlmUsage usage(String model, long in, long out, long cacheRead, long cacheWrite, long longWrite,
                                  long reasoning) {
        return new LlmUsage(LlmProvider.OPENAI, model, in, cacheRead, cacheWrite, longWrite, out, reasoning, true);
    }

    @Test
    @DisplayName("Batch 단가는 표준 단가의 절반이고 날짜 접미사가 붙은 모델 id도 같은 단가를 쓴다")
    void batchPriceIsHalf() {
        LlmBudgetProperties.Price luna = LlmBudgetProperties.defaults().batchPriceOf("gpt-6-luna-2026-11-01");

        assertThat(luna.input()).isEqualByComparingTo("0.05");
        assertThat(luna.output()).isEqualByComparingTo("0.25");
        assertThat(luna.cacheRead()).isEqualByComparingTo("0.005");
        assertThat(luna.cacheWrite()).isEqualByComparingTo("0.0625");
    }

    @Test
    @DisplayName("모델 단가표로 일반 입력·출력·캐시 읽기·캐시 쓰기를 따로 센다")
    void costPerModel() {
        // Sol: 입력 1만($0.02) + 출력 2천($0.02) + 캐시 읽기 10만($0.01) + 캐시 쓰기 4천($0.01)
        assertThat(meter.costMicros(usage("gpt-6.2-sol", 10_000, 2_000, 100_000, 4_000, 0, 0))).isEqualTo(60_000);
        // Luna: 입력 1천($0.0001) + 출력 200($0.0001)
        assertThat(meter.costMicros(usage("gpt-6-luna", 1_000, 200, 0, 0, 0, 0))).isEqualTo(200);
        // Astra는 기본 경로에 없어도 단가표에 있어 기본 단가보다 낮게 세지 않는다
        assertThat(meter.costMicros(usage("gpt-6.2-astra", 1_000_000, 0, 0, 0, 0, 0))).isEqualTo(8_000_000);
        // 표에 없는 모델은 비싼 기본 단가로 센다
        assertThat(meter.costMicros(usage("unknown-model", 1_000_000, 0, 0, 0, 0, 0))).isEqualTo(4_000_000);
    }

    @Test
    @DisplayName("추론 토큰은 출력에 들어 있어 다시 더하지 않는다")
    void reasoningIsNotChargedTwice() {
        long withReasoning = meter.costMicros(usage("gpt-6.2-sol", 0, 5_000, 0, 0, 0, 4_000));
        long withoutReasoning = meter.costMicros(usage("gpt-6.2-sol", 0, 5_000, 0, 0, 0, 0));

        assertThat(withReasoning).isEqualTo(withoutReasoning).isEqualTo(50_000);
    }

    @Test
    @DisplayName("12시간 캐시 쓰기는 30분 쓰기 단가의 두 배(입력의 2.5배)로 센다")
    void longCacheWriteCostsDouble() {
        // Luna 입력 단가 $0.10/M, 30분 쓰기 $0.125/M, 12시간 쓰기 $0.25/M
        assertThat(meter.costMicros(usage("gpt-6-luna", 0, 0, 0, 1_000_000, 0, 0))).isEqualTo(125_000);
        assertThat(meter.costMicros(usage("gpt-6-luna", 0, 0, 0, 1_000_000, 1_000_000, 0))).isEqualTo(250_000);
    }

    @Test
    @DisplayName("사용량을 받지 못한 응답도 추정값으로 비용을 센다")
    void estimatedUsageIsCharged() {
        assertThat(meter.costMicros(LlmUsage.estimated(LlmProvider.OPENAI, "gpt-6-luna", 10_000, 2_000)))
                .isEqualTo(2_000);
    }

    @Test
    @DisplayName("응답마다 오늘 비용 키에 더하고, 첫 기록이면 만료 시간을 건다")
    void recordAddsToDailyKey() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.increment(anyString(), anyLong())).thenReturn(200L);

        meter.record(usage("gpt-6-luna", 1_000, 200, 0, 0, 0, 0));

        verify(values).increment(startsWith("llm:cost:service:"), eq(200L));
        verify(redis).expire(startsWith("llm:cost:service:"), any());
    }

    @Test
    @DisplayName("비용을 세지 못해도 예외를 밖으로 내지 않는다")
    void recordSwallowsStoreFailure() {
        when(redis.opsForValue()).thenThrow(new IllegalStateException("redis down"));

        meter.record(usage("gpt-6-luna", 1_000, 200, 0, 0, 0, 0));
    }
}
