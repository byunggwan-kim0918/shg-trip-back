package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse.Status;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmRoutingFixtures;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchItem;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchPoll;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult.Outcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 로컬 모의 서버로 파일 올리기·배치 만들기·상태 대기·결과 파일 읽기를 고정한다. 유료 API는 부르지 않는다. */
class OpenAIBatchAdapterTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LlmSchema TOOL = LlmSchema.tool("record_place_relation", "관계", Map.of("type", "object",
            "properties", Map.of("relation", Map.of("type", "string")), "required", List.of("relation")));
    private static final LlmRoute ROUTE = LlmRoutingFixtures.routes().route(LlmTask.PLACE_LINK_BATCH);

    private MockOpenAIServer server;
    private OpenAIBatchAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockOpenAIServer();
        adapter = new OpenAIBatchAdapter(server.http());
        ReflectionTestUtils.setField(adapter, "retryBaseMs", 1L);
        ReflectionTestUtils.setField(adapter, "pollIntervalMs", 1L);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private static List<LlmBatchItem> items() {
        return List.of(
                new LlmBatchItem("pair_1_2", LlmRequest.of(LlmTask.PLACE_LINK_BATCH, "고정 지침", "A와 B", 60).withSchema(TOOL)),
                new LlmBatchItem("pair_3_4", LlmRequest.of(LlmTask.PLACE_LINK_BATCH, "고정 지침", "C와 D", 60).withSchema(TOOL)));
    }

    private static long later() {
        return System.currentTimeMillis() + 5_000;
    }

    @Test
    @DisplayName("요청 JSONL을 purpose=batch로 올리고 /v1/responses 24h 배치를 만든다")
    void submitUploadsAndCreates() throws IOException {
        server.on("POST /files", 200, "{\"id\":\"file-in\"}").on("POST /batches", 200, "{\"id\":\"batch_abc\"}");

        assertThat(adapter.submit(ROUTE, items())).isEqualTo("batch_abc");

        MockOpenAIServer.Received upload = server.received("POST /files").get(0);
        assertThat(upload.authorization()).isEqualTo("Bearer " + MockOpenAIServer.API_KEY);
        assertThat(upload.contentType()).startsWith("multipart/form-data; boundary=");
        assertThat(upload.body()).contains("name=\"purpose\"\r\n\r\nbatch");
        List<JsonNode> lines = upload.body().lines().filter(l -> l.startsWith("{")).map(OpenAIBatchAdapterTest::parse)
                .toList();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).path("custom_id").asText()).isEqualTo("pair_1_2");
        assertThat(lines.get(0).path("url").asText()).isEqualTo("/v1/responses");
        assertThat(lines.get(0).path("body").path("model").asText()).isEqualTo(ROUTE.model());
        assertThat(lines.get(0).path("body").path("store").asBoolean(true)).isFalse();
        assertThat(lines.get(0).path("body").path("tools").get(0).path("strict").asBoolean()).isTrue();

        JsonNode created = parse(server.received("POST /batches").get(0).body());
        assertThat(created.path("input_file_id").asText()).isEqualTo("file-in");
        assertThat(created.path("endpoint").asText()).isEqualTo("/v1/responses");
        assertThat(created.path("completion_window").asText()).isEqualTo("24h");
        assertThat(created.path("metadata").path("task").asText()).isEqualTo("place-link-batch");
    }

    @Test
    @DisplayName("429는 다시 보내고 세 번 다 거절되면 제출하지 않는다")
    void submitRetriesRateLimit() {
        String limited = "{\"error\":{\"code\":\"rate_limit_exceeded\"}}";
        server.on("POST /files", 429, limited).on("POST /files", 200, "{\"id\":\"file-in\"}")
                .on("POST /batches", 200, "{\"id\":\"batch_abc\"}");
        assertThat(adapter.submit(ROUTE, items())).isEqualTo("batch_abc");
        assertThat(server.received("POST /files")).hasSize(2);

        server.close();
        try {
            server = new MockOpenAIServer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        adapter = new OpenAIBatchAdapter(server.http());
        ReflectionTestUtils.setField(adapter, "retryBaseMs", 1L);
        server.on("POST /files", 429, limited);
        assertThat(adapter.submit(ROUTE, items())).isNull();
        assertThat(server.received("POST /files")).hasSize(3);
        assertThat(server.received("POST /batches")).isEmpty();
    }

    @Test
    @DisplayName("배치 만들기의 5xx는 배치가 생겼을 수 있어 다시 보내지 않는다")
    void submitDoesNotResendAfterServerError() {
        server.on("POST /files", 200, "{\"id\":\"file-in\"}").on("POST /batches", 503, "{}");

        assertThat(adapter.submit(ROUTE, items())).isNull();

        assertThat(server.received("POST /batches")).hasSize(1);
    }

    @Test
    @DisplayName("진행 중이면 기다렸다가 끝나면 결과·오류 파일 id를 돌려준다")
    void pollUntilCompleted() {
        server.on("GET /batches/batch_abc", 200, "{\"status\":\"validating\"}")
                .on("GET /batches/batch_abc", 200, "{\"status\":\"in_progress\"}")
                .on("GET /batches/batch_abc", 200,
                        "{\"status\":\"completed\",\"output_file_id\":\"file-out\",\"error_file_id\":\"file-err\"}");

        LlmBatchPoll poll = adapter.poll("batch_abc", later());

        assertThat(poll.resultRefs()).containsExactly("file-out", "file-err");
        assertThat(poll.timedOut()).isFalse();
    }

    @Test
    @DisplayName("만료·취소된 배치도 받은 결과 파일은 돌려주고, 파일이 없거나 실패면 실패다")
    void pollTerminalStates() {
        server.on("GET /batches/batch_exp", 200, "{\"status\":\"expired\",\"output_file_id\":\"file-out\"}")
                .on("GET /batches/batch_can", 200, "{\"status\":\"cancelled\",\"error_file_id\":\"file-err\"}")
                .on("GET /batches/batch_empty", 200, "{\"status\":\"completed\"}")
                .on("GET /batches/batch_fail", 200, "{\"status\":\"failed\",\"errors\":{\"data\":[{\"code\":\"x\"}]}}");

        assertThat(adapter.poll("batch_exp", later()).resultRefs()).containsExactly("file-out");
        assertThat(adapter.poll("batch_can", later()).resultRefs()).containsExactly("file-err");
        assertThat(adapter.poll("batch_empty", later()).ready()).isFalse();
        LlmBatchPoll failed = adapter.poll("batch_fail", later());
        assertThat(failed.ready()).isFalse();
        assertThat(failed.timedOut()).isFalse();
    }

    @Test
    @DisplayName("상태 조회의 일시 오류는 다시 묻고, 인증·요청 오류는 바로 실패한다")
    void pollErrors() {
        server.on("GET /batches/batch_abc", 503, "{}").on("GET /batches/batch_abc", 429, "{}")
                .on("GET /batches/batch_abc", 200, "{\"status\":\"completed\",\"output_file_id\":\"file-out\"}")
                .on("GET /batches/batch_auth", 401, "{}");

        assertThat(adapter.poll("batch_abc", later()).ready()).isTrue();
        assertThat(server.received("GET /batches/batch_abc")).hasSize(3);
        assertThat(adapter.poll("batch_auth", later()).ready()).isFalse();
        assertThat(server.received("GET /batches/batch_auth")).hasSize(1);
    }

    @Test
    @DisplayName("기다리는 시한이 지나면 배치를 두고 시간 초과로 돌아온다")
    void pollDeadline() {
        server.on("GET /batches/batch_abc", 200, "{\"status\":\"in_progress\"}");

        LlmBatchPoll poll = adapter.poll("batch_abc", System.currentTimeMillis() + 50);

        assertThat(poll.timedOut()).isTrue();
        assertThat(poll.batchId()).isEqualTo("batch_abc");
    }

    @Test
    @DisplayName("결과·오류 파일을 모두 읽어 custom_id로 부분 성공·만료·취소·요청 오류를 나누고, 깨진 행은 건너뛴다")
    void downloadPartialResults() {
        String tool = "{\"custom_id\":\"pair_3_4\",\"response\":{\"status_code\":200,\"body\":{\"status\":\"completed\","
                + "\"model\":\"gpt-6-luna\",\"output\":[{\"type\":\"function_call\",\"name\":\"record_place_relation\","
                + "\"arguments\":\"{\\\"relation\\\":\\\"SAME\\\"}\"}],\"usage\":{\"input_tokens\":50,\"output_tokens\":5}}},"
                + "\"error\":null}";
        String truncated = "{\"custom_id\":\"pair_1_2\",\"response\":{\"status_code\":200,\"body\":{\"status\":\"incomplete\","
                + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"},\"output\":[],"
                + "\"usage\":{\"input_tokens\":50,\"output_tokens\":60}}},\"error\":null}";
        String badRequest = "{\"custom_id\":\"pair_5_6\",\"response\":{\"status_code\":400,\"body\":{\"error\":"
                + "{\"code\":\"invalid_value\",\"message\":\"요청 내용\"}}},\"error\":null}";
        String serverError = "{\"custom_id\":\"pair_7_8\",\"response\":{\"status_code\":500,\"body\":{}},\"error\":null}";
        String notFound = "{\"custom_id\":\"pair_13_14\",\"response\":{\"status_code\":404,\"body\":{\"error\":"
                + "{\"code\":\"model_not_found\"}}},\"error\":null}";
        String expired = "{\"custom_id\":\"pair_9_10\",\"response\":null,\"error\":{\"code\":\"batch_expired\"}}";
        String cancelled = "{\"custom_id\":\"pair_11_12\",\"response\":null,\"error\":{\"code\":\"batch_cancelled\"}}";
        server.on("GET /files/file-out/content", 200, tool + "\n{깨진 행\n" + truncated + "\n")
                .on("GET /files/file-err/content", 200,
                        String.join("\n", badRequest, serverError, expired, cancelled, notFound));

        List<LlmBatchResult> results = adapter.download(
                new LlmBatchPoll("batch_abc", List.of("file-out", "file-err"), false));

        Map<String, LlmBatchResult> byId = results.stream()
                .collect(Collectors.toMap(LlmBatchResult::customId, Function.identity()));
        assertThat(byId).hasSize(7);
        assertThat(byId.get("pair_13_14").outcome()).isEqualTo(Outcome.ERROR);
        LlmBatchResult ok = byId.get("pair_3_4");
        assertThat(ok.succeeded()).isTrue();
        assertThat(ok.schemaName()).isEqualTo("record_place_relation");
        assertThat(ok.response().completedStructured().path("relation").asText()).isEqualTo("SAME");
        assertThat(ok.response().usage().inputTokens()).isEqualTo(50);
        assertThat(byId.get("pair_1_2").succeeded()).isTrue();
        assertThat(byId.get("pair_1_2").response().status()).isEqualTo(Status.TRUNCATED);
        assertThat(byId.get("pair_5_6").outcome()).isEqualTo(Outcome.REQUEST_ERROR);
        assertThat(byId.get("pair_5_6").error()).doesNotContain("요청 내용");
        assertThat(byId.get("pair_7_8").outcome()).isEqualTo(Outcome.ERROR);
        assertThat(byId.get("pair_9_10").outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(byId.get("pair_11_12").outcome()).isEqualTo(Outcome.CANCELED);
    }

    @Test
    @DisplayName("json_schema 형식 결과는 되돌아온 형식 이름을 남기고, 글 응답은 형식 이름이 없다")
    void readLineFormats() {
        LlmBatchResult format = adapter.readLine(parse("""
                {"custom_id":"place_1","response":{"status_code":200,"body":{"status":"completed",
                 "text":{"format":{"type":"json_schema","name":"place_attributes"}},
                 "output":[{"type":"message","content":[{"type":"output_text","text":"{\\"venue\\":\\"CAFE\\"}"}]}]}}}"""));
        LlmBatchResult text = adapter.readLine(parse("""
                {"custom_id":"place_2","response":{"status_code":200,"body":{"status":"completed",
                 "text":{"format":{"type":"text"}},
                 "output":[{"type":"message","content":[{"type":"output_text","text":"{\\"tags\\":[]}"}]}]}}}"""));

        assertThat(format.schemaName()).isEqualTo("place_attributes");
        assertThat(format.response().completedStructured().path("venue").asText()).isEqualTo("CAFE");
        assertThat(text.schemaName()).isNull();
        assertThat(text.response().text()).isEqualTo("{\"tags\":[]}");
        assertThat(text.response().usage()).isNull();
    }

    @Test
    @DisplayName("결과 파일을 받지 못하면 null로 알려 다음에 다시 받게 한다")
    void downloadFailure() {
        server.on("GET /files/file-out/content", 500, "{}");

        assertThat(adapter.download(new LlmBatchPoll("batch_abc", List.of("file-out"), false))).isNull();
    }

    @Test
    @DisplayName("배치 id 접두어로 OpenAI 배치를 알아본다")
    void owns() {
        assertThat(adapter.owns("batch_abc")).isTrue();
        assertThat(adapter.owns("msgbatch_abc")).isFalse();
        assertThat(adapter.owns(null)).isFalse();
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
