package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmException.Kind;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmRoutingFixtures;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 실제 HTTP 왕복으로 인증 헤더·오류 분류·시간 제한을 고정한다. 유료 API는 부르지 않는다. */
class OpenAIResponsesAdapterTest {

    private static final String COMPLETED = """
            {"id":"resp_1","status":"completed","model":"gpt-6-luna",
             "output":[{"type":"message","content":[{"type":"output_text","text":"이야기"}]}],
             "usage":{"input_tokens":120,"output_tokens":30}}""";

    private MockOpenAIServer server;
    private OpenAIResponsesAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockOpenAIServer();
        adapter = new OpenAIResponsesAdapter(server.http());
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private LlmResponse call(LlmRequest request) {
        return adapter.call(LlmRoutingFixtures.routes().route(request.task()), request);
    }

    private static LlmRequest story() {
        return LlmRequest.of(LlmTask.TRIP_STORY, "고정 지침", "사용자 여행 내용", 500);
    }

    private Kind failureKind(LlmRequest request) {
        try {
            call(request);
        } catch (LlmException e) {
            assertThat(e.getMessage()).doesNotContain(MockOpenAIServer.API_KEY).doesNotContain("사용자 여행 내용")
                    .doesNotContain("요청에 실린 문장");
            return e.kind();
        }
        throw new AssertionError("실패해야 한다");
    }

    @Test
    @DisplayName("키를 Bearer 헤더로 /responses에 보내고 응답을 읽는다")
    void postsAndReads() throws IOException {
        server.on("POST /responses", 200, COMPLETED);

        LlmResponse r = call(story());

        assertThat(r.text()).isEqualTo("이야기");
        assertThat(r.usage().inputTokens()).isEqualTo(120);
        MockOpenAIServer.Received sent = server.received("POST /responses").get(0);
        assertThat(sent.authorization()).isEqualTo("Bearer " + MockOpenAIServer.API_KEY);
        assertThat(sent.contentType()).isEqualTo("application/json");
        JsonNode body = new ObjectMapper().readTree(sent.body());
        assertThat(body.path("model").asText()).isEqualTo("gpt-6-luna");
        assertThat(body.path("store").asBoolean(true)).isFalse();
        assertThat(body.path("input").get(0).path("role").asText()).isEqualTo("developer");
    }

    @Test
    @DisplayName("HTTP 상태와 오류 코드로 실패 종류를 나누고, 오류 문구에 요청 내용과 키를 남기지 않는다")
    void classifiesHttpErrors() {
        Map<Integer, String> bodies = Map.of(
                429, "{\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"요청에 실린 문장\"}}",
                401, "{\"error\":{\"code\":\"invalid_api_key\",\"message\":\"" + MockOpenAIServer.API_KEY + "\"}}",
                400, "{\"error\":{\"code\":\"invalid_value\",\"message\":\"요청에 실린 문장\"}}",
                404, "{\"error\":{\"code\":\"model_not_found\",\"message\":\"요청에 실린 문장\"}}",
                503, "upstream 요청에 실린 문장");
        Map<Integer, Kind> expected = Map.of(429, Kind.RATE_LIMITED, 401, Kind.AUTH, 400, Kind.INVALID_REQUEST,
                404, Kind.NOT_FOUND, 503, Kind.TRANSIENT);
        for (int status : bodies.keySet()) {
            server.close();
            try {
                server = new MockOpenAIServer();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            adapter = new OpenAIResponsesAdapter(server.http());
            server.on("POST /responses", status, bodies.get(status));

            assertThat(failureKind(story())).as("HTTP " + status).isEqualTo(expected.get(status));
        }
    }

    @Test
    @DisplayName("잔액·한도 소진 429는 기다려도 풀리지 않는 실패로 나눈다")
    void insufficientQuota() {
        server.on("POST /responses", 429, "{\"error\":{\"code\":\"insufficient_quota\",\"type\":\"insufficient_quota\"}}");

        assertThat(failureKind(story())).isEqualTo(Kind.QUOTA_EXCEEDED);
    }

    @Test
    @DisplayName("retry-after 헤더를 재시도 대기로 넘긴다")
    void retryAfterHeader() {
        server.on("POST /responses", new MockOpenAIServer.Reply(429, "{\"error\":{\"code\":\"rate_limit_exceeded\"}}",
                Map.of("retry-after", "7"), 0));

        assertThatThrownBy(() -> call(story())).isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).retryAfter()).isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    @DisplayName("요청 시간 제한을 넘기면 처리됐을 수 있는 시간 초과로 나눈다")
    void timeout() {
        server.on("POST /responses", new MockOpenAIServer.Reply(200, COMPLETED, Map.of(), 1500));

        LlmException e = org.junit.jupiter.api.Assertions.assertThrows(LlmException.class,
                () -> call(story().withTimeout(Duration.ofMillis(300))));

        assertThat(e.kind()).isEqualTo(Kind.TIMEOUT);
        assertThat(e.maybeBilled()).isTrue();
    }

    @Test
    @DisplayName("연결하지 못하면 보내지 않은 일시 오류로 나눈다")
    void connectionRefused() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        OpenAIHttp http = new OpenAIHttp(HttpClient.newHttpClient(), new ObjectMapper(),
                "http://127.0.0.1:" + port + "/v1", MockOpenAIServer.API_KEY);

        assertThatThrownBy(() -> new OpenAIResponsesAdapter(http).call(
                LlmRoutingFixtures.routes().route(LlmTask.TRIP_STORY), story()))
                .isInstanceOf(LlmException.class).extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.TRANSIENT);
    }

    @Test
    @DisplayName("2xx인데 본문이 JSON이 아니면 결과를 모르는 것으로 둔다")
    void unreadableBody() {
        server.on("POST /responses", 200, "<html>");

        assertThat(failureKind(story())).isEqualTo(Kind.UNKNOWN_OUTCOME);
    }

    @Test
    @DisplayName("리다이렉트를 따라가지 않아 키가 다른 주소로 가지 않는다")
    void doesNotFollowRedirect() {
        server.on("POST /responses", new MockOpenAIServer.Reply(307, "",
                Map.of("Location", server.baseUrl() + "/elsewhere"), 0));

        assertThat(failureKind(story())).isEqualTo(Kind.INVALID_REQUEST);
        assertThat(server.received("POST /elsewhere")).isEmpty();
    }

    @Test
    @DisplayName("키가 없으면 보내지 않는다")
    void missingKey() {
        OpenAIHttp http = new OpenAIHttp(HttpClient.newHttpClient(), new ObjectMapper(), server.baseUrl(), " ");

        assertThat(http.hasApiKey()).isFalse();
        assertThatThrownBy(() -> new OpenAIResponsesAdapter(http).call(
                LlmRoutingFixtures.routes().route(LlmTask.TRIP_STORY), story()))
                .extracting(e -> ((LlmException) e).kind()).isEqualTo(Kind.AUTH);
        assertThat(server.received).isEmpty();
    }

    @Test
    @DisplayName("키가 실리는 주소는 https만 받고, http는 로컬 모의 서버만 허용한다")
    void baseUrlMustBeHttps() {
        assertThat(OpenAIHttp.checkedBaseUrl("https://api.openai.com/v1/")).isEqualTo("https://api.openai.com/v1");
        assertThat(OpenAIHttp.checkedBaseUrl("http://localhost:8089/v1")).isEqualTo("http://localhost:8089/v1");
        assertThatThrownBy(() -> OpenAIHttp.checkedBaseUrl("http://api.openai.com/v1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> OpenAIHttp.checkedBaseUrl("https://user:pw@api.openai.com/v1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> OpenAIHttp.checkedBaseUrl("ftp://api.openai.com/v1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(OpenAIHttp.checkedBaseUrl("https://eu.api.openai.com/v1")).isEqualTo("https://eu.api.openai.com/v1");
        assertThatThrownBy(() -> OpenAIHttp.checkedBaseUrl("https://evil-api.openai.com.attacker.io/v1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> OpenAIHttp.checkedBaseUrl("https://user:secret@evil.example/v1"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("secret");
    }
}
