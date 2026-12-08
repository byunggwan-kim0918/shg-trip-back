package com.shg.trip.shgtrip.global.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** application.yml 기본값과 잘못된 경로 설정이 기동 시점에 걸리는지 고정한다. */
class LlmRoutesTest {

    @Test
    @DisplayName("기본 설정은 모든 작업을 OpenAI로 보내고 Anthropic은 꺼져 있다")
    void defaultsRouteEverythingToOpenAI() {
        LlmRoutes routes = LlmRoutingFixtures.routes();

        assertThat(routes.enabled(LlmProvider.OPENAI)).isTrue();
        assertThat(routes.enabled(LlmProvider.ANTHROPIC)).isFalse();
        assertThat(Arrays.stream(LlmTask.values()).map(routes::route))
                .allSatisfy(r -> assertThat(r.provider()).isEqualTo(LlmProvider.OPENAI));
    }

    @Test
    @DisplayName("일정 초안·편집은 Sol, 나머지는 Luna이고 Sol에는 effort none을 보내지 않는다")
    void defaultModelAssignment() {
        LlmRoutes routes = LlmRoutingFixtures.routes();

        assertThat(routes.route(LlmTask.DRAFT_ITINERARY).model()).isEqualTo("gpt-6.2-sol");
        assertThat(routes.route(LlmTask.EDIT_ITINERARY).model()).isEqualTo("gpt-6.2-sol");
        assertThat(Arrays.stream(LlmTask.values()).map(routes::route)
                .filter(r -> r.model().equals("gpt-6.2-sol"))).allSatisfy(r -> assertThat(r.effort()).isNotEqualTo("none"));
        for (LlmTask task : new LlmTask[]{LlmTask.ENRICH_INPUT, LlmTask.TRIP_STORY, LlmTask.TRIP_CHAT_TURN,
                LlmTask.DESTINATION_RECOMMEND, LlmTask.PLACE_ENRICH, LlmTask.PLACE_ENRICH_BATCH,
                LlmTask.PLACE_LINK_BATCH}) {
            assertThat(routes.route(task).model()).as(task.key).isEqualTo("gpt-6-luna");
        }
    }

    @Test
    @DisplayName("점이 든 모델 id도 모델 목록 키로 그대로 읽는다")
    void dottedModelIdsBind() {
        LlmRoutingProperties properties = LlmRoutingFixtures.applicationYml();

        assertThat(properties.models()).containsKeys("gpt-6-luna", "gpt-6.1-terra", "gpt-6.2-sol");
    }

    @Test
    @DisplayName("Terra로 바꾸는 것은 설정 값만으로 된다")
    void modelSwitchByEnvironment() {
        LlmRoutes routes = new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of("LLM_MODEL_DRAFT", "gpt-6.1-terra")));

        assertThat(routes.route(LlmTask.DRAFT_ITINERARY).model()).isEqualTo("gpt-6.1-terra");
        assertThat(routes.route(LlmTask.EDIT_ITINERARY).model()).isEqualTo("gpt-6.2-sol");
    }

    @Test
    @DisplayName("꺼진 공급자의 모델로 가는 경로가 있으면 기동하지 않는다")
    void disabledProviderRouteFailsStartup() {
        Map<String, Object> overrides = Map.of("LLM_MODEL_CHAT", "claude-haiku-5-5");

        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(overrides)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("비활성 공급자 anthropic");
    }

    @Test
    @DisplayName("Anthropic을 켜면 그 모델로 가는 경로를 받는다")
    void enablingAnthropicAllowsItsRoutes() {
        LlmRoutes routes = new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of(
                "LLM_ENABLED_PROVIDERS", "openai,anthropic", "LLM_MODEL_CHAT", "claude-haiku-5-5")));

        assertThat(routes.route(LlmTask.TRIP_CHAT_TURN).provider()).isEqualTo(LlmProvider.ANTHROPIC);
        assertThat(routes.route(LlmTask.DESTINATION_RECOMMEND).provider()).isEqualTo(LlmProvider.ANTHROPIC);
    }

    @Test
    @DisplayName("공급자를 모두 끄면 기동하지 않는다")
    void noProviderFailsStartup() {
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of("LLM_ENABLED_PROVIDERS", ""))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("모르는 공급자 이름은 기동하지 않는다")
    void unknownProviderFailsStartup() {
        assertThatThrownBy(() -> new LlmRoutes(
                LlmRoutingFixtures.applicationYml(Map.of("LLM_ENABLED_PROVIDERS", "openai,gemini"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("gemini");
    }

    @Test
    @DisplayName("모델 목록에 없는 모델 id는 기동하지 않는다")
    void unknownModelFailsStartup() {
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of("LLM_MODEL_STORY", "gpt-6.2-astra"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("trip-story")
                .hasMessageContaining("gpt-6.2-astra");
    }

    @Test
    @DisplayName("Sol에 effort none을 주면 기동하지 않는다")
    void solWithNoneFailsStartup() {
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.draft-itinerary.effort", "none"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("effort none");
    }

    @Test
    @DisplayName("Luna 경로를 Sol로 바꾸면서 effort none을 그대로 두면 기동하지 않는다")
    void switchingLunaRouteToSolKeepsNoneGuard() {
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of("LLM_MODEL_STORY", "gpt-6.2-sol"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("trip-story");
    }

    @Test
    @DisplayName("캐시 보관 시간은 30m·12h만 받는다")
    void cacheTtl() {
        LlmRoutes routes = new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.draft-itinerary.cache-ttl", "12h")));
        assertThat(routes.route(LlmTask.DRAFT_ITINERARY).cacheTtl()).isEqualTo("12h");
        assertThat(routes.route(LlmTask.EDIT_ITINERARY).cacheTtl()).isEqualTo("30m");

        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.draft-itinerary.cache-ttl", "24h"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("24h");
    }

    @Test
    @DisplayName("시도 횟수는 1~5회, 시간 제한은 양수만 받는다")
    void attemptsAndTimeout() {
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.trip-story.max-attempts", "0")))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.trip-story.max-attempts", "6")))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.trip-story.timeout", "PT0S")))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("시한을 둔 작업은 시도마다의 시간 제한과 재시도 대기를 합쳐 시한을 넘으면 기동하지 않는다")
    void maxTotalBoundsAttemptsAndWaits() {
        assertThat(LlmGateway.longestRetryWait(1)).isZero();
        assertThat(LlmGateway.longestRetryWait(3)).isEqualTo(Duration.ofSeconds(40));
        assertThatThrownBy(() -> new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.trip-chat-turn.timeout", "PT31S"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("시한");
        assertThat(new LlmRoutes(LlmRoutingFixtures.applicationYml(Map.of(
                "llm.routing.tasks.trip-chat-turn.timeout", "PT40S", "llm.routing.tasks.trip-chat-turn.max-total", "PT100S")))
                .route(LlmTask.TRIP_CHAT_TURN).timeout()).isEqualTo(Duration.ofSeconds(40));
    }

    @Test
    @DisplayName("출력 몫은 응답 몫에 추론 몫을 더하고 모델 상한으로 자른다")
    void outputTokensAddHeadroomAndClamp() {
        LlmRoute draft = LlmRoutingFixtures.routes().route(LlmTask.DRAFT_ITINERARY);

        assertThat(draft.outputTokens(10_000)).isEqualTo(10_000 + draft.reasoningHeadroom());
        assertThat(draft.outputTokens(1_000_000)).isEqualTo(draft.maxOutputTokens());
    }

    @Test
    @DisplayName("요청 시간 제한은 경로 제한보다 짧을 때만 쓴다")
    void effectiveTimeout() {
        LlmRoute chat = LlmRoutingFixtures.routes().route(LlmTask.TRIP_CHAT_TURN);
        LlmRequest request = LlmRequest.of(LlmTask.TRIP_CHAT_TURN, "s", "u", 100);

        assertThat(request.effectiveTimeout(chat)).isEqualTo(chat.timeout());
        assertThat(request.withTimeout(Duration.ofSeconds(5)).effectiveTimeout(chat)).isEqualTo(Duration.ofSeconds(5));
        assertThat(request.withTimeout(Duration.ofHours(1)).effectiveTimeout(chat)).isEqualTo(chat.timeout());
    }
}
