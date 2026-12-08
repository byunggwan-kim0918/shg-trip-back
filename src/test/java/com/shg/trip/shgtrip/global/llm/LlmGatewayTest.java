package com.shg.trip.shgtrip.global.llm;

import com.shg.trip.shgtrip.global.llm.LlmException.Kind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmGatewayTest {

    private final LlmProviderAdapter openai = adapter(LlmProvider.OPENAI);
    private final LlmProviderAdapter anthropic = adapter(LlmProvider.ANTHROPIC);
    private final LlmUsageMeter meter = mock(LlmUsageMeter.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private static LlmProviderAdapter adapter(LlmProvider provider) {
        LlmProviderAdapter a = mock(LlmProviderAdapter.class);
        when(a.provider()).thenReturn(provider);
        return a;
    }

    @SuppressWarnings("unchecked")
    private LlmGateway gateway(LlmRoutes routes) {
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        return new LlmGateway(routes, List.of(openai, anthropic), meter, provider);
    }

    private LlmGateway gateway() {
        return gateway(LlmRoutingFixtures.routes());
    }

    private static LlmRequest story() {
        return LlmRequest.of(LlmTask.TRIP_STORY, "고정 지침", "여행 내용", 1000);
    }

    private static LlmRequest chat() {
        return LlmRequest.of(LlmTask.TRIP_CHAT_TURN, "고정 지침", "답", 500);
    }

    @Test
    @DisplayName("작업 경로의 공급자 어댑터를 부르고 사용량을 한 번 기록한다")
    void callsRouteAdapterAndMeters() {
        when(openai.call(any(), any())).thenReturn(LlmFixtures.text("이야기"));

        LlmResponse response = gateway().call(story());

        assertThat(response.text()).isEqualTo("이야기");
        ArgumentCaptor<LlmRoute> route = ArgumentCaptor.forClass(LlmRoute.class);
        verify(openai).call(route.capture(), any());
        assertThat(route.getValue().task()).isEqualTo(LlmTask.TRIP_STORY);
        verify(meter, times(1)).record(LlmFixtures.usage());
        verify(anthropic, never()).call(any(), any());
        assertThat(registry.get("llm.calls").tags("task", "trip-story", "provider", "openai", "outcome", "completed")
                .counter().count()).isEqualTo(1);
        assertThat(registry.get("llm.tokens").tags("type", "input").counter().count())
                .isEqualTo(LlmFixtures.INPUT_TOKENS);
    }

    @Test
    @DisplayName("공급자가 사용량을 주지 않으면 0이 아니라 상한 쪽 추정으로 기록한다")
    void missingUsageIsEstimated() {
        when(openai.call(any(), any())).thenReturn(LlmFixtures.text("이야기").withUsage(null));

        LlmResponse response = gateway().call(story());

        assertThat(response.usage().reported()).isFalse();
        assertThat(response.usage().inputTokens()).isEqualTo("고정 지침".length() + "여행 내용".length());
        assertThat(response.usage().outputTokens()).isEqualTo(1000);
        verify(meter).record(response.usage());
    }

    @Test
    @DisplayName("요청 제한·일시 오류는 경로의 시도 횟수 안에서 같은 공급자로만 다시 보낸다")
    void retriesTransientOnSameProvider() {
        when(openai.call(any(), any()))
                .thenThrow(new LlmException(Kind.RATE_LIMITED, "429"))
                .thenReturn(LlmFixtures.text("이야기"));

        assertThat(gateway().call(story()).text()).isEqualTo("이야기");

        verify(openai, times(2)).call(any(), any());
        verify(anthropic, never()).call(any(), any());
    }

    @Test
    @DisplayName("시도 횟수를 다 쓰면 마지막 실패를 그대로 던지고 다른 공급자로 넘기지 않는다")
    void exhaustsAttemptsWithoutFallback() {
        LlmRoutes routes = new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of(
                "LLM_ENABLED_PROVIDERS", "openai,anthropic", "llm.routing.tasks.trip-story.max-attempts", "2")));
        when(openai.call(any(), any())).thenThrow(new LlmException(Kind.TRANSIENT, "503"));

        assertThatThrownBy(() -> gateway(routes).call(story())).isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.TRANSIENT);

        verify(openai, times(2)).call(any(), any());
        verify(anthropic, never()).call(any(), any());
    }

    @Test
    @DisplayName("요청 오류·인증·잔액 소진은 다시 보내지 않는다")
    void nonRetryableFailsOnce() {
        for (Kind kind : new Kind[]{Kind.INVALID_REQUEST, Kind.AUTH, Kind.QUOTA_EXCEEDED}) {
            LlmProviderAdapter a = adapter(LlmProvider.OPENAI);
            when(a.call(any(), any())).thenThrow(new LlmException(kind, kind.name()));
            @SuppressWarnings("unchecked")
            ObjectProvider<MeterRegistry> none = mock(ObjectProvider.class);
            LlmGateway gateway = new LlmGateway(LlmRoutingFixtures.routes(), List.of(a), meter, none);

            assertThatThrownBy(() -> gateway.call(story())).isInstanceOf(LlmException.class);
            verify(a, times(1)).call(any(), any());
        }
        verify(meter, never()).record(any());
    }

    @Test
    @DisplayName("시간 초과는 경로가 허용할 때만 다시 묻고, 처리됐을 수 있어 시도마다 추정 비용을 센다")
    void timeoutRetryOnlyWhenRouteAllows() {
        when(openai.call(any(), any())).thenThrow(new LlmException(Kind.TIMEOUT, "timeout"));

        assertThatThrownBy(() -> gateway().call(story())).isInstanceOf(LlmException.class);
        verify(openai, times(1)).call(any(), any());
        verify(meter, times(1)).record(any());

        assertThatThrownBy(() -> gateway().call(chat())).isInstanceOf(LlmException.class);
        int chatAttempts = LlmRoutingFixtures.routes().route(LlmTask.TRIP_CHAT_TURN).maxAttempts();
        verify(openai, times(1 + chatAttempts)).call(any(), any());
        ArgumentCaptor<LlmUsage> usage = ArgumentCaptor.forClass(LlmUsage.class);
        verify(meter, times(1 + chatAttempts)).record(usage.capture());
        assertThat(usage.getAllValues()).allSatisfy(u -> {
            assertThat(u.reported()).isFalse();
            assertThat(u.outputTokens()).isPositive();
        });
    }

    @Test
    @DisplayName("실패 응답에 사용량이 실려 오면 그 사용량을 센다")
    void failedResponseUsageIsMetered() {
        LlmUsage billed = new LlmUsage(LlmProvider.OPENAI, "gpt-6-luna", 300, 0, 0, 0, 7, 0, true);
        when(openai.call(any(), any())).thenThrow(new LlmException(Kind.INVALID_REQUEST, "invalid_prompt", null, null,
                billed));

        assertThatThrownBy(() -> gateway().call(story())).isInstanceOf(LlmException.class);

        verify(meter).record(billed);
    }

    @Test
    @DisplayName("응답 유실은 처리됐을 수 있어 다시 보내지 않고 추정 비용을 센다")
    void unknownOutcomeNotRetried() {
        when(openai.call(any(), any())).thenThrow(new LlmException(Kind.UNKNOWN_OUTCOME, "lost"));

        assertThatThrownBy(() -> gateway().call(chat())).isInstanceOf(LlmException.class);

        verify(openai, times(1)).call(any(), any());
        verify(meter, times(1)).record(any());
    }

    @Test
    @DisplayName("경로 공급자가 꺼졌거나 어댑터가 없으면 보내지 않고 차단 오류를 낸다")
    void blocksDisabledProvider() {
        LlmRoutes routes = mock(LlmRoutes.class);
        LlmRoute anthropicRoute = new LlmRoute(LlmTask.TRIP_STORY, LlmProvider.ANTHROPIC, "claude-haiku-5-5", "none",
                64000, java.time.Duration.ofSeconds(30), 3, false, 0, "30m", true);
        when(routes.route(LlmTask.TRIP_STORY)).thenReturn(anthropicRoute);
        when(routes.enabled(LlmProvider.ANTHROPIC)).thenReturn(false);

        assertThatThrownBy(() -> gateway(routes).call(story())).isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.PROVIDER_DISABLED);

        verify(anthropic, never()).call(any(), any());
        verify(openai, never()).call(any(), any());
        assertThat(registry.get("llm.calls").tags("outcome", "blocked").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("거절·잘림 응답도 사용량은 기록한다")
    void meteredEvenWhenNotCompleted() {
        when(openai.call(any(), any())).thenReturn(LlmFixtures.response(LlmResponse.Status.TRUNCATED, null));

        assertThat(gateway().call(story()).status()).isEqualTo(LlmResponse.Status.TRUNCATED);

        verify(meter).record(LlmFixtures.usage());
    }

    @Test
    @DisplayName("프롬프트 지문은 같은 지침이면 같고, 다르면 달라진다")
    void promptVersion() {
        assertThat(LlmPrompts.version("지침 A")).isEqualTo(LlmPrompts.version("지침 A")).hasSize(12);
        assertThat(LlmPrompts.version("지침 A")).isNotEqualTo(LlmPrompts.version("지침 B"));
        assertThat(LlmPrompts.version(null)).isNull();
    }
}
