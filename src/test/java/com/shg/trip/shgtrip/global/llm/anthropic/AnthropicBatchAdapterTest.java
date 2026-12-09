package com.shg.trip.shgtrip.global.llm.anthropic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchItem;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchPoll;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Message Batches API 응답 분기(상태 조회·제출·결과 종류)를 HttpClient 목으로 고정한다. */
@SuppressWarnings("unchecked")
class AnthropicBatchAdapterTest {

    private static final LlmRoute HAIKU = new LlmRoute(LlmTask.PLACE_ENRICH_BATCH, LlmProvider.ANTHROPIC,
            "claude-haiku-5-5", "none", 64000, Duration.ofSeconds(60), 1, false, 0, "30m", true);
    private static final LlmSchema TOOL = LlmSchema.tool("record_x", "기록", Map.of("type", "object"));

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private AnthropicBatchAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = adapter(http);
    }

    private AnthropicBatchAdapter adapter(HttpClient client) {
        AnthropicBatchAdapter a = new AnthropicBatchAdapter(objectMapper, client);
        ReflectionTestUtils.setField(a, "apiKey", "test-key");
        ReflectionTestUtils.setField(a, "pollIntervalMs", 1L);
        ReflectionTestUtils.setField(a, "retryBaseMs", 1L);
        ReflectionTestUtils.setField(a, "maxPollDuration", Duration.ofSeconds(5));
        return a;
    }

    private static HttpResponse<String> response(int status, String body, Map<String, List<String>> headers) {
        HttpResponse<String> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(status);
        when(r.body()).thenReturn(body);
        when(r.headers()).thenReturn(HttpHeaders.of(headers, (a, b) -> true));
        return r;
    }

    private void respond(HttpResponse<String> first, HttpResponse<String>... rest) throws Exception {
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(first, rest);
    }

    private static long later() {
        return System.currentTimeMillis() + 60_000;
    }

    private static List<LlmBatchItem> oneItem() {
        return List.of(new LlmBatchItem("place_1", LlmRequest.of(LlmTask.PLACE_ENRICH_BATCH, "지침", "장소", 100)
                .withSchema(TOOL)));
    }

    @Test
    @DisplayName("요청은 도구 강제 호출 + thinking 끔 + system 캐시 표시이고, 출력 몫은 경로가 정한다")
    void params_forcesToolWithoutThinking() {
        Map<String, Object> params = AnthropicBatchAdapter.params(HAIKU, oneItem().get(0).request());

        assertThat(params).containsEntry("model", "claude-haiku-5-5").containsEntry("max_tokens", 100L);
        assertThat(params.get("tool_choice")).isEqualTo(Map.of("type", "tool", "name", "record_x"));
        assertThat(params.get("thinking")).isEqualTo(Map.of("type", "disabled"));
        assertThat(params).doesNotContainKey("output_config");
        assertThat(((List<Map<String, Object>>) params.get("system")).get(0))
                .containsEntry("text", "지침").containsEntry("cache_control", Map.of("type", "ephemeral"));
    }

    @Test
    @DisplayName("추론을 켠 경로의 형식 지정은 effort와 형식을 함께 싣는다")
    void params_formatKeepsEffort() {
        LlmRoute sonnet = new LlmRoute(LlmTask.PLACE_ENRICH_BATCH, LlmProvider.ANTHROPIC, "claude-sonnet-5-5", "low",
                64000, Duration.ofSeconds(60), 1, false, 0, "30m", false);
        LlmRequest request = LlmRequest.of(LlmTask.PLACE_ENRICH_BATCH, "지침", "장소", 100)
                .withSchema(LlmSchema.format("picks", Map.of("type", "object")));

        Map<String, Object> config = (Map<String, Object>) AnthropicBatchAdapter.params(sonnet, request)
                .get("output_config");

        assertThat(config).containsEntry("effort", "low").containsKey("format");
    }

    @Test
    @DisplayName("상태 조회가 429 아닌 4xx(없는 batchId·키 오류)면 기다리지 않고 바로 실패한다")
    void poll_clientErrorFailsImmediately() throws Exception {
        respond(response(404, "{\"error\":\"not_found\"}", Map.of()));

        LlmBatchPoll result = adapter.poll("msgbatch_typo", later());

        assertThat(result.ready()).isFalse();
        assertThat(result.timedOut()).isFalse();
        verify(http, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("상태 조회 429·5xx는 기다렸다가 다시 묻고, 끝나면 결과 URL을 준다")
    void poll_retriesTransientThenEnds() throws Exception {
        respond(response(429, "", Map.of("retry-after", List.of("0"))),
                response(503, "", Map.of()),
                response(200, "{\"processing_status\":\"ended\",\"results_url\":\"https://r\"}", Map.of()));

        assertThat(adapter.poll("msgbatch_1", later()).resultRefs()).containsExactly("https://r");
    }

    @Test
    @DisplayName("취소 중인 배치는 시간 초과가 아닌 실패다")
    void poll_canceling() throws Exception {
        respond(response(200, "{\"processing_status\":\"canceling\"}", Map.of()));

        LlmBatchPoll result = adapter.poll("msgbatch_1", later());

        assertThat(result.ready()).isFalse();
        assertThat(result.timedOut()).isFalse();
    }

    @Test
    @DisplayName("기다리는 시한이 지나 있으면 묻지 않고 시간 초과로 끝낸다")
    void poll_stopsAtDeadline() throws Exception {
        LlmBatchPoll result = adapter.poll("msgbatch_1", System.currentTimeMillis() - 1);

        assertThat(result.timedOut()).isTrue();
        verify(http, never()).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("제출 429는 다시 보내고, 세 번 모두 실패하면 null이다")
    void submit_retriesOn429() throws Exception {
        respond(response(429, "", Map.of("retry-after", List.of("0"))),
                response(200, "{\"id\":\"msgbatch_1\"}", Map.of()));
        assertThat(adapter.submit(HAIKU, oneItem())).isEqualTo("msgbatch_1");

        HttpClient always429 = mock(HttpClient.class);
        HttpResponse<String> limited = response(429, "", Map.of("retry-after", List.of("0")));
        when(always429.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(limited);

        assertThat(adapter(always429).submit(HAIKU, oneItem())).isNull();
        verify(always429, times(3)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("제출 응답이 유실되면 배치가 이미 만들어졌을 수 있어 다시 보내지 않는다")
    void lostSubmissionResponseIsNotPostedAgain() throws Exception {
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new java.net.http.HttpTimeoutException("fixture"));

        assertThat(adapter.submit(HAIKU, oneItem())).isNull();
        verify(http).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("서명된 결과 주소로 넘어가면 공급자 키를 보내지 않는다")
    void signedResultRedirectDoesNotReceiveProviderKey() throws Exception {
        respond(response(302, "", Map.of("location", List.of("https://storage.example/results"))),
                response(200, "result", Map.of()));

        assertThat(adapter.download("https://api.anthropic.com/v1/messages/batches/test/results")).isEqualTo("result");
        ArgumentCaptor<HttpRequest> sent = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(2)).send(sent.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(sent.getAllValues().getFirst().headers().firstValue("x-api-key")).isPresent();
        assertThat(sent.getAllValues().getLast().headers().firstValue("x-api-key")).isEmpty();
    }

    @Test
    @DisplayName("결과 행: 요청 오류(invalid_request_error)만 REQUEST_ERROR이고 일시 오류·만료·취소·잘림·사용량을 가른다")
    void readLine_classifiesOutcomes() throws Exception {
        String jsonl = String.join("\n",
                "{\"custom_id\":\"a\",\"result\":{\"type\":\"errored\",\"error\":{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\"}}}}",
                "{\"custom_id\":\"b\",\"result\":{\"type\":\"errored\",\"error\":{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}}}",
                "{\"custom_id\":\"c\",\"result\":{\"type\":\"errored\",\"error\":{\"type\":\"api_error\"}}}",
                "{\"custom_id\":\"d\",\"result\":{\"type\":\"expired\"}}",
                "{\"custom_id\":\"e\",\"result\":{\"type\":\"canceled\"}}",
                "{\"custom_id\":\"f\",\"result\":{\"type\":\"succeeded\",\"message\":{\"stop_reason\":\"max_tokens\",\"content\":[]}}}",
                "{\"custom_id\":\"g\",\"result\":{\"type\":\"succeeded\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"name\":\"record_x\",\"input\":{\"v\":1}}],"
                        + "\"usage\":{\"input_tokens\":10,\"cache_read_input_tokens\":900,\"cache_creation_input_tokens\":5,\"output_tokens\":7}}}}",
                "{\"custom_id\":\"h\",\"result\":{\"type\":\"succeeded\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"{}\"}]}}}",
                "{깨진 행", "");
        respond(response(200, jsonl, Map.of()));

        List<LlmBatchResult> results = adapter.download(new LlmBatchPoll("msgbatch_1",
                List.of("https://api.anthropic.com/v1/messages/batches/msgbatch_1/results"), false));

        assertThat(results).extracting(LlmBatchResult::outcome).containsExactly(Outcome.REQUEST_ERROR, Outcome.ERROR,
                Outcome.ERROR, Outcome.EXPIRED, Outcome.CANCELED, Outcome.SUCCEEDED, Outcome.SUCCEEDED,
                Outcome.SUCCEEDED);
        assertThat(results.get(5).response().status()).isEqualTo(LlmResponse.Status.TRUNCATED);
        LlmBatchResult tool = results.get(6);
        assertThat(tool.schemaName()).isEqualTo("record_x");
        assertThat(tool.response().completedStructured().path("v").asInt()).isEqualTo(1);
        assertThat(tool.response().usage().inputTokens()).isEqualTo(10);
        assertThat(tool.response().usage().cacheReadTokens()).isEqualTo(900);
        assertThat(tool.response().usage().cacheWriteTokens()).isEqualTo(5);
        assertThat(tool.response().usage().outputTokens()).isEqualTo(7);
        assertThat(results.get(7).schemaName()).isNull();
        assertThat(results.get(7).response().text()).isEqualTo("{}");
    }

    @Test
    @DisplayName("429는 Retry-After(초)만큼 기다리되 2분을 넘기지 않는다. 다른 상태는 0이다")
    void retryAfter() {
        HttpResponse<String> limited = mock(HttpResponse.class);
        when(limited.statusCode()).thenReturn(429);
        when(limited.headers()).thenReturn(
                HttpHeaders.of(Map.of("retry-after", List.of("30")), (a, b) -> true),
                HttpHeaders.of(Map.of("retry-after", List.of("900")), (a, b) -> true));
        HttpResponse<String> server = mock(HttpResponse.class);
        when(server.statusCode()).thenReturn(503);

        assertThat(AnthropicBatchAdapter.retryAfterMs(limited)).isEqualTo(30_000);
        assertThat(AnthropicBatchAdapter.retryAfterMs(limited)).isEqualTo(120_000);
        assertThat(AnthropicBatchAdapter.retryAfterMs(server)).isZero();
    }

    @Test
    @DisplayName("msgbatch_ 접두어 배치만 맡는다")
    void ownsOnlyAnthropicBatches() {
        assertThat(adapter.owns("msgbatch_1")).isTrue();
        assertThat(adapter.owns("batch_1")).isFalse();
    }
}
