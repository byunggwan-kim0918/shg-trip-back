package com.shg.trip.shgtrip.global.llm.anthropic;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.Message;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmResponse.Status;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** 운영에서 꺼 둔 공급자지만 다시 켤 때 같은 요청 형태와 응답 해석을 쓰도록 고정한다. 실제 호출은 하지 않는다. */
class AnthropicMessagesAdapterTest {

    private static final LlmRoute HAIKU = new LlmRoute(LlmTask.PLACE_ENRICH, LlmProvider.ANTHROPIC, "claude-haiku-5-5",
            "none", 64000, Duration.ofSeconds(30), 1, false, 0, "30m", true);
    private static final LlmRoute SONNET = new LlmRoute(LlmTask.DRAFT_ITINERARY, LlmProvider.ANTHROPIC,
            "claude-sonnet-5-5", "low", 64000, Duration.ofMinutes(5), 3, false, 4000, "30m", false);
    private static final LlmSchema TOOL = LlmSchema.tool("record_place_relation", "관계", Map.of("type", "object",
            "properties", Map.of("relation", Map.of("type", "string")), "required", List.of("relation")));
    private static final LlmSchema FORMAT = LlmSchema.format("trip_chat_turn", Map.of("type", "object",
            "properties", Map.of("reply", Map.of("type", "string"))));

    private final AnthropicMessagesAdapter adapter =
            new AnthropicMessagesAdapter(mock(AnthropicClient.class, RETURNS_DEEP_STUBS), new ObjectMapper());

    private JsonNode body(LlmRoute route, LlmRequest request) throws IOException {
        return ObjectMappers.jsonMapper().readTree(
                ObjectMappers.jsonMapper().writeValueAsString(adapter.params(route, request)._body()));
    }

    private static LlmRequest request(LlmSchema schema) {
        return LlmRequest.of(LlmTask.PLACE_ENRICH, "고정 지침", "동적 입력", 300).withSchema(schema);
    }

    @Test
    @DisplayName("Anthropic 키가 없어도 클라이언트 빈이 만들어져, 공급자를 끈 환경은 키 없이 기동한다")
    void bootsWithoutAnthropicKey() {
        AnthropicClient client = new com.shg.trip.shgtrip.global.config.AnthropicClientConfig().anthropicClient("");

        assertThat(new AnthropicMessagesAdapter(client, new ObjectMapper()).provider()).isEqualTo(LlmProvider.ANTHROPIC);
    }

    @Test
    @DisplayName("추론을 끈 경로는 thinking disabled, 고정 지침은 캐시 표시를 단 system 블록, 도구는 강제로 고른다")
    void haikuParams() throws IOException {
        JsonNode body = body(HAIKU, request(TOOL));

        assertThat(body.path("model").asText()).isEqualTo("claude-haiku-5-5");
        assertThat(body.path("max_tokens").asLong()).isEqualTo(300);
        assertThat(body.path("thinking").path("type").asText()).isEqualTo("disabled");
        assertThat(body.path("system").get(0).path("text").asText()).isEqualTo("고정 지침");
        assertThat(body.path("system").get(0).path("cache_control").path("type").asText()).isEqualTo("ephemeral");
        assertThat(body.path("messages").get(0).path("content").asText()).isEqualTo("동적 입력");
        assertThat(body.path("tools").get(0).path("name").asText()).isEqualTo("record_place_relation");
        assertThat(body.path("tool_choice").path("type").asText()).isEqualTo("tool");
        assertThat(body.path("tool_choice").path("name").asText()).isEqualTo("record_place_relation");
    }

    @Test
    @DisplayName("강제 도구를 받지 않는 모델은 auto로 두고, effort와 추론 몫을 싣는다")
    void sonnetParams() throws IOException {
        JsonNode body = body(SONNET, request(TOOL));

        assertThat(body.path("tool_choice").path("type").asText()).isEqualTo("auto");
        assertThat(body.path("output_config").path("effort").asText()).isEqualTo("low");
        assertThat(body.has("thinking")).isFalse();
        assertThat(body.path("max_tokens").asLong()).isEqualTo(300 + 4000);
    }

    @Test
    @DisplayName("구조화 형식은 output_config.format에 싣고 effort와 함께 둔다")
    void formatParams() throws IOException {
        JsonNode body = body(SONNET, request(FORMAT));

        assertThat(body.path("output_config").path("effort").asText()).isEqualTo("low");
        assertThat(body.path("output_config").path("format").path("type").asText()).isEqualTo("json_schema");
        assertThat(body.has("tools")).isFalse();
    }

    private static Message message(String content, String stopReason) throws IOException {
        return ObjectMappers.jsonMapper().readValue("""
                {"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5","content":%s,
                 "stop_reason":"%s","stop_sequence":null,
                 "usage":{"input_tokens":100,"output_tokens":20,"cache_read_input_tokens":700,
                          "cache_creation_input_tokens":50}}""".formatted(content, stopReason), Message.class);
    }

    @Test
    @DisplayName("도구 입력을 구조화 응답으로 읽고 사용량은 캐시 읽기·쓰기를 따로 둔다")
    void readsToolUse() throws IOException {
        LlmResponse r = adapter.read(message("""
                [{"type":"tool_use","id":"t1","name":"record_place_relation","input":{"relation":"SAME"}}]""",
                "tool_use"), TOOL, "claude-haiku-5-5");

        assertThat(r.status()).isEqualTo(Status.COMPLETED);
        assertThat(r.structured().path("relation").asText()).isEqualTo("SAME");
        assertThat(r.usage().provider()).isEqualTo(LlmProvider.ANTHROPIC);
        assertThat(r.usage().inputTokens()).isEqualTo(100);
        assertThat(r.usage().cacheReadTokens()).isEqualTo(700);
        assertThat(r.usage().cacheWriteTokens()).isEqualTo(50);
    }

    @Test
    @DisplayName("출력 상한은 잘림, refusal은 거절, 도구를 안 부른 응답은 형식 오류다")
    void readsStopReasons() throws IOException {
        String text = "[{\"type\":\"text\",\"text\":\"글\"}]";

        assertThat(adapter.read(message(text, "max_tokens"), TOOL, "m").status()).isEqualTo(Status.TRUNCATED);
        assertThat(adapter.read(message(text, "refusal"), TOOL, "m").status()).isEqualTo(Status.REFUSED);
        assertThat(adapter.read(message(text, "end_turn"), TOOL, "m").status()).isEqualTo(Status.MALFORMED);
        assertThat(adapter.read(message(text, "end_turn"), null, "m").text()).isEqualTo("글");
    }

    @Test
    @DisplayName("형식 응답은 글을 JSON으로 읽는다")
    void readsFormatText() throws IOException {
        LlmResponse r = adapter.read(message("[{\"type\":\"text\",\"text\":\"{\\\"reply\\\":\\\"네\\\"}\"}]", "end_turn"),
                FORMAT, "m");

        assertThat(r.completedStructured().path("reply").asText()).isEqualTo("네");
    }
}
