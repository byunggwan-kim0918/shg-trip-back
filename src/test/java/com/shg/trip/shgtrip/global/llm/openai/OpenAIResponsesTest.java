package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmException.Kind;
import com.shg.trip.shgtrip.global.llm.LlmFixtures;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmResponse.Status;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmRoutes;
import com.shg.trip.shgtrip.global.llm.LlmRoutingFixtures;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import com.shg.trip.shgtrip.global.llm.LlmUsage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAIResponsesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LlmRoutes ROUTES = LlmRoutingFixtures.routes();
    private static final Map<String, Object> RELATION = Map.of("type", "object",
            "properties", Map.of("relation", Map.of("type", "string")), "required", List.of("relation"));
    private static final LlmSchema TOOL = LlmSchema.tool("record_place_relation", "관계를 기록한다", RELATION);
    private static final LlmSchema FORMAT = LlmSchema.format("trip_chat_turn", RELATION);

    private static LlmRequest request(LlmTask task, LlmSchema schema) {
        return LlmRequest.of(task, "고정 지침", "동적 입력", 1000).withSchema(schema);
    }

    @Test
    @DisplayName("고정 지침은 첫 developer 메시지에 캐시 지점을 두고, 동적 입력은 캐시하지 않는 user 메시지로 보낸다")
    @SuppressWarnings("unchecked")
    void bodySeparatesFixedInstructions() {
        LlmRoute story = ROUTES.route(LlmTask.TRIP_STORY);
        Map<String, Object> body = OpenAIResponses.body(story, request(LlmTask.TRIP_STORY, null));

        List<Map<String, Object>> input = (List<Map<String, Object>>) body.get("input");
        assertThat(input).hasSize(2);
        assertThat(input.get(0)).containsEntry("role", "developer").containsEntry("content", List.of(Map.of(
                "type", "input_text", "text", "고정 지침", "prompt_cache_breakpoint", Map.of("mode", "explicit"))));
        assertThat(input.get(1)).containsEntry("role", "user").containsEntry("content", "동적 입력");
        assertThat(body).containsEntry("model", "gpt-6-luna").containsEntry("store", false)
                .containsEntry("service_tier", "default").containsEntry("prompt_cache_key", "shg-trip-story")
                .containsEntry("max_output_tokens", 1000L)
                .containsEntry("prompt_cache_options", Map.of("mode", "explicit"))
                .doesNotContainKeys("tools", "text", "previous_response_id", "instructions");
        assertThat(body.get("reasoning")).isEqualTo(Map.of("effort", "none"));
    }

    @Test
    @DisplayName("고정 지침이 없으면 캐시 지점을 두지 않아 캐시 쓰기를 만들지 않는다")
    @SuppressWarnings("unchecked")
    void noFixedInstructionsNoCacheWrite() {
        Map<String, Object> body = OpenAIResponses.body(ROUTES.route(LlmTask.TRIP_STORY),
                LlmRequest.of(LlmTask.TRIP_STORY, null, "동적 입력", 1000));

        List<Map<String, Object>> input = (List<Map<String, Object>>) body.get("input");
        assertThat(input).containsExactly(Map.of("role", "user", "content", "동적 입력"));
        assertThat(body.get("prompt_cache_options")).isEqualTo(Map.of("mode", "explicit"));
    }

    @Test
    @DisplayName("Sol 경로는 설정한 effort와 추론 몫을 더한 출력 상한을 보낸다")
    void solRouteEffortAndHeadroom() {
        LlmRoute draft = ROUTES.route(LlmTask.DRAFT_ITINERARY);
        Map<String, Object> body = OpenAIResponses.body(draft, request(LlmTask.DRAFT_ITINERARY, TOOL));

        assertThat(body.get("model")).isEqualTo("gpt-6.2-sol");
        assertThat(body.get("reasoning")).isEqualTo(Map.of("effort", draft.effort()));
        assertThat(draft.effort()).isNotEqualTo("none");
        assertThat(body.get("max_output_tokens")).isEqualTo(1000L + draft.reasoningHeadroom());
    }

    @Test
    @DisplayName("12시간 캐시는 경로에서 고른 작업만 보관 옵션을 싣는다")
    void longCacheOption() {
        LlmRoutes routes = new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("llm.routing.tasks.draft-itinerary.cache-ttl", "12h")));

        Map<String, Object> body = OpenAIResponses.body(routes.route(LlmTask.DRAFT_ITINERARY),
                request(LlmTask.DRAFT_ITINERARY, TOOL));

        assertThat(body.get("prompt_cache_options")).isEqualTo(Map.of("mode", "explicit", "ttl", "12h"));
    }

    @Test
    @DisplayName("도구 형식은 strict 함수 하나를 강제로 부르게 하고 병렬 호출을 끈다")
    @SuppressWarnings("unchecked")
    void toolBody() {
        Map<String, Object> body = OpenAIResponses.body(ROUTES.route(LlmTask.PLACE_LINK_BATCH),
                request(LlmTask.PLACE_LINK_BATCH, TOOL));

        Map<String, Object> tool = ((List<Map<String, Object>>) body.get("tools")).get(0);
        assertThat(tool).containsEntry("type", "function").containsEntry("name", "record_place_relation")
                .containsEntry("strict", true);
        assertThat(((Map<String, Object>) tool.get("parameters"))).containsEntry("additionalProperties", false);
        assertThat(body.get("tool_choice")).isEqualTo(Map.of("type", "function", "name", "record_place_relation"));
        assertThat(body).containsEntry("parallel_tool_calls", false).doesNotContainKey("text");
    }

    @Test
    @DisplayName("구조화 형식은 strict json_schema로 보낸다")
    @SuppressWarnings("unchecked")
    void formatBody() {
        Map<String, Object> body = OpenAIResponses.body(ROUTES.route(LlmTask.TRIP_CHAT_TURN),
                request(LlmTask.TRIP_CHAT_TURN, FORMAT));

        Map<String, Object> format = (Map<String, Object>) ((Map<String, Object>) body.get("text")).get("format");
        assertThat(format).containsEntry("type", "json_schema").containsEntry("name", "trip_chat_turn")
                .containsEntry("strict", true);
        assertThat(body).doesNotContainKeys("tools", "tool_choice");
    }

    private static LlmResponse read(String json, LlmSchema schema) {
        return OpenAIResponses.read(LlmFixtures.parse(json), schema, "gpt-6-luna", JSON);
    }

    private static final String USAGE = """
            "usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":600,"cache_write_tokens":300,
              "cache_write_tokens_details":{"ttl_12h_tokens":100}},
             "output_tokens":250,"output_tokens_details":{"reasoning_tokens":200}}""";

    @Test
    @DisplayName("도구 인자를 구조화 응답으로 읽고 사용량은 캐시 읽기·쓰기를 뺀 일반 입력으로 나눈다")
    void readsToolCallAndUsage() {
        LlmResponse r = read("""
                {"id":"resp_1","status":"completed","model":"gpt-6-luna-2026",
                 "output":[{"type":"reasoning"},{"type":"function_call","name":"record_place_relation",
                   "arguments":"{\\"relation\\":\\"SAME\\"}"}],%s}""".formatted(USAGE), TOOL);

        assertThat(r.status()).isEqualTo(Status.COMPLETED);
        assertThat(r.structured().path("relation").asText()).isEqualTo("SAME");
        assertThat(r.responseId()).isEqualTo("resp_1");
        LlmUsage u = r.usage();
        assertThat(u.model()).isEqualTo("gpt-6-luna-2026");
        assertThat(u.inputTokens()).isEqualTo(100);
        assertThat(u.cacheReadTokens()).isEqualTo(600);
        assertThat(u.cacheWriteTokens()).isEqualTo(300);
        assertThat(u.longCacheWriteTokens()).isEqualTo(100);
        assertThat(u.totalInputTokens()).isEqualTo(1000);
        assertThat(u.outputTokens()).isEqualTo(250);
        assertThat(u.reasoningTokens()).isEqualTo(200);
        assertThat(u.reported()).isTrue();
    }

    @Test
    @DisplayName("다른 이름의 도구 호출은 받지 않고 형식 오류로 둔다")
    void otherToolIsMalformed() {
        LlmResponse r = read("""
                {"status":"completed","output":[{"type":"function_call","name":"other","arguments":"{}"}],%s}"""
                .formatted(USAGE), TOOL);

        assertThat(r.status()).isEqualTo(Status.MALFORMED);
        assertThat(r.structured()).isNull();
    }

    @Test
    @DisplayName("json_schema 응답은 글을 JSON으로 읽고, 객체가 아니거나 깨졌으면 형식 오류다")
    void readsFormatText() {
        String ok = """
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"{\\"relation\\":\\"SAME\\"}"}]}],%s}"""
                .formatted(USAGE);
        String broken = """
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"{\\"rel"}]}],%s}"""
                .formatted(USAGE);
        String array = """
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"[1]"}]}],%s}"""
                .formatted(USAGE);

        assertThat(read(ok, FORMAT).completedStructured().path("relation").asText()).isEqualTo("SAME");
        assertThat(read(broken, FORMAT).status()).isEqualTo(Status.MALFORMED);
        assertThat(read(array, FORMAT).status()).isEqualTo(Status.MALFORMED);
    }

    @Test
    @DisplayName("글 응답은 여러 조각을 이어 읽는다")
    void readsText() {
        LlmResponse r = read("""
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"첫 줄 "},
                  {"type":"output_text","text":"둘째 줄"}]}],%s}""".formatted(USAGE), null);

        assertThat(r.status()).isEqualTo(Status.COMPLETED);
        assertThat(r.text()).isEqualTo("첫 줄 둘째 줄");
        assertThat(r.structured()).isNull();
    }

    @Test
    @DisplayName("출력 상한에서 끊긴 응답은 잘림, 콘텐츠 필터와 거절 블록은 거절로 읽고 사용량은 남긴다")
    void incompleteAndRefusal() {
        LlmResponse truncated = read("""
                {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},
                 "output":[{"type":"function_call","name":"record_place_relation","arguments":"{\\"rel"}],%s}"""
                .formatted(USAGE), TOOL);
        LlmResponse filtered = read("""
                {"status":"incomplete","incomplete_details":{"reason":"content_filter"},"output":[],%s}"""
                .formatted(USAGE), TOOL);
        LlmResponse refused = read("""
                {"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"no"}]}],%s}"""
                .formatted(USAGE), FORMAT);

        assertThat(truncated.status()).isEqualTo(Status.TRUNCATED);
        assertThat(truncated.completedStructured()).isNull();
        assertThat(filtered.status()).isEqualTo(Status.REFUSED);
        assertThat(refused.status()).isEqualTo(Status.REFUSED);
        assertThat(truncated.usage().outputTokens()).isEqualTo(250);
    }

    @Test
    @DisplayName("사용량이 없는 응답은 0이 아니라 null로 두어 호출부가 추정하게 한다")
    void missingUsageIsNull() {
        LlmResponse r = read("""
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"x"}]}]}""",
                null);

        assertThat(r.usage()).isNull();
    }

    @Test
    @DisplayName("실패 응답은 오류 코드로 종류를 나누고, 끝나지 않은 상태는 결과를 모르는 것으로 둔다")
    void failedAndUnfinished() {
        assertThatThrownBy(() -> read("""
                {"status":"failed","error":{"code":"rate_limit_exceeded","message":"요청 내용"}}""", null))
                .isInstanceOf(LlmException.class).hasMessageNotContaining("요청 내용")
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.RATE_LIMITED);
        assertThatThrownBy(() -> read("""
                {"status":"failed","error":{"code":"invalid_prompt"}}""", null))
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.INVALID_REQUEST);
        assertThatThrownBy(() -> read("""
                {"status":"failed","error":{"code":"server_error"}}""", null))
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.TRANSIENT);
        LlmException billed = org.junit.jupiter.api.Assertions.assertThrows(LlmException.class, () -> read("""
                {"status":"failed","error":{"code":"server_error"},"usage":{"input_tokens":300,"output_tokens":7}}""",
                null));
        assertThat(billed.usage().inputTokens()).isEqualTo(300);
        assertThat(billed.usage().outputTokens()).isEqualTo(7);
        assertThatThrownBy(() -> read("""
                {"status":"in_progress"}""", null))
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.UNKNOWN_OUTCOME);
    }

    @Test
    @DisplayName("배치 결과는 되돌아온 요청 설정에서 형식 이름을 찾는다")
    void echoedSchema() {
        assertThat(OpenAIResponses.echoedSchema(LlmFixtures.parse("""
                {"output":[{"type":"function_call","name":"record_place_relation"}]}""")).name())
                .isEqualTo("record_place_relation");
        assertThat(OpenAIResponses.echoedSchema(LlmFixtures.parse("""
                {"output":[],"text":{"format":{"type":"json_schema","name":"place_enrich"}}}""")).name())
                .isEqualTo("place_enrich");
        assertThat(OpenAIResponses.echoedSchema(LlmFixtures.parse("""
                {"output":[],"text":{"format":{"type":"text"}}}"""))).isNull();
    }
}
