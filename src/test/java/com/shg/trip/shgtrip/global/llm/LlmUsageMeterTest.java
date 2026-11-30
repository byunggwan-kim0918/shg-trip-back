package com.shg.trip.shgtrip.global.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.Usage;
import com.anthropic.services.blocking.MessageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class LlmUsageMeterTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final LlmUsageMeter meter = new LlmUsageMeter(redis, LlmBudgetProperties.defaults(), Clock.systemUTC());

    private static Usage usage(long in, long out, long cacheRead, long cacheWrite) {
        Usage usage = mock(Usage.class);
        when(usage.inputTokens()).thenReturn(in);
        when(usage.outputTokens()).thenReturn(out);
        when(usage.cacheReadInputTokens()).thenReturn(Optional.of(cacheRead));
        when(usage.cacheCreationInputTokens()).thenReturn(Optional.of(cacheWrite));
        return usage;
    }

    @Test
    @DisplayName("모델 단가표로 입력·출력·캐시 토큰 비용을 마이크로 USD로 센다")
    void costPerModel() {
        // Sonnet 5.5: 입력 1만($0.02) + 출력 2천($0.02) + 캐시 읽기 10만($0.01) + 캐시 쓰기 4천($0.01)
        assertThat(meter.costMicros("claude-sonnet-5-5", usage(10_000, 2_000, 100_000, 4_000))).isEqualTo(60_000);
        // Haiku 5.5: 입력 1천($0.0001) + 출력 200($0.0001)
        assertThat(meter.costMicros("claude-haiku-5-5", usage(1_000, 200, 0, 0))).isEqualTo(200);
        // 표에 없는 모델은 비싼 기본 단가로 센다
        assertThat(meter.costMicros("claude-unknown", usage(1_000_000, 0, 0, 0))).isEqualTo(4_000_000);
    }

    @Test
    @DisplayName("클라이언트 래퍼는 messages().create 응답마다 사용량을 넘기고 나머지는 그대로 맡긴다")
    void meteredClientRecordsEveryCreate() {
        AnthropicClient client = mock(AnthropicClient.class);
        MessageService messages = mock(MessageService.class);
        Message reply = mock(Message.class);
        when(client.messages()).thenReturn(messages);
        when(messages.create(any(MessageCreateParams.class))).thenReturn(reply);
        when(reply.model()).thenReturn(Model.of("claude-haiku-5-5"));
        Usage usage = usage(1_000, 200, 0, 0);
        when(reply.usage()).thenReturn(usage);
        when(redis.opsForValue()).thenReturn(values);
        when(values.increment(anyString(), anyLong())).thenReturn(200L);

        AnthropicClient metered = MeteredAnthropicClient.wrap(client, meter);
        Message result = metered.messages().create(mock(MessageCreateParams.class));

        assertThat(result).isSameAs(reply);
        verify(values).increment(startsWith("llm:cost:service:"), eq(200L));
    }

    private static String startsWith(String prefix) {
        return org.mockito.ArgumentMatchers.startsWith(prefix);
    }

    private static <T> T eq(T value) {
        return org.mockito.ArgumentMatchers.eq(value);
    }
}
