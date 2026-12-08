package com.shg.trip.shgtrip.global.llm.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmResponse.Status;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmUsage;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchAdapter;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchItem;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchPoll;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult.Outcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Anthropic Message Batches API의 제출·상태 조회·결과 받기. 운영에서는 공급자를 꺼 두어 쓰지 않는다. */
@Slf4j
@Component
@Profile("batch")
public class AnthropicBatchAdapter implements LlmBatchAdapter {

    private static final String BATCH_API_URL = "https://api.anthropic.com/v1/messages/batches";
    private static final String BATCH_ID_PREFIX = "msgbatch_";
    private static final int MAX_RETRIES = 3;
    /** 결과 JSONL 다운로드 타임아웃(분). 묶음 2000건 기준 여유 있게 잡는다. */
    private static final int RESULTS_DOWNLOAD_TIMEOUT_MINUTES = 10;
    /** 429의 Retry-After 상한(초). */
    private static final long MAX_RETRY_AFTER_SEC = 120;

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${ANTHROPIC_API_KEY:}")
    private String apiKey;

    /** 묶음 하나의 결과를 기다리는 상한. Batch API는 최대 24시간 걸리고 결과는 29일 보관된다. */
    @Value("${batch.enrich.max-poll-duration:PT24H}")
    private Duration maxPollDuration = Duration.ofHours(24);

    @Value("${llm.batch.poll-interval-ms:10000}")
    private long pollIntervalMs = 10_000;

    /** 재시도 대기의 첫 단위. 시도마다 두 배로 늘린다. */
    private long retryBaseMs = 1_000;

    @Autowired
    public AnthropicBatchAdapter(ObjectMapper objectMapper) {
        this(objectMapper, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    AnthropicBatchAdapter(ObjectMapper objectMapper, HttpClient httpClient) {
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public LlmProvider provider() {
        return LlmProvider.ANTHROPIC;
    }

    @Override
    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    @Override
    public boolean owns(String batchId) {
        return batchId != null && batchId.startsWith(BATCH_ID_PREFIX);
    }

    /** 고정 지침은 system에 두고 캐시 표시를 단다. 추론을 끈 경로는 thinking을 끈다. */
    static Map<String, Object> params(LlmRoute route, LlmRequest request) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", route.model());
        params.put("max_tokens", route.outputTokens(request.maxOutputTokens()));
        Map<String, Object> outputConfig = new LinkedHashMap<>();
        if (route.reasoningOff()) params.put("thinking", Map.of("type", "disabled"));
        else outputConfig.put("effort", route.effort());
        if (request.system() != null) {
            params.put("system", List.of(Map.of("type", "text", "text", request.system(),
                    "cache_control", Map.of("type", "ephemeral"))));
        }
        LlmSchema schema = request.schema();
        if (schema != null && schema.tool()) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", schema.name());
            if (schema.description() != null) tool.put("description", schema.description());
            tool.put("input_schema", schema.schema());
            params.put("tools", List.of(tool));
            params.put("tool_choice", route.forcedToolChoice() ? Map.of("type", "tool", "name", schema.name())
                    : Map.of("type", "auto"));
        } else if (schema != null) {
            outputConfig.put("format", Map.of("type", "json_schema", "schema", schema.schema()));
        }
        if (!outputConfig.isEmpty()) params.put("output_config", outputConfig);
        params.put("messages", List.of(Map.of("role", "user", "content", request.user())));
        return params;
    }

    /** 명시적으로 요청이 거절된 429만 재시도한다. 응답이 유실되면 배치가 이미 만들어졌을 수 있다. */
    @Override
    public String submit(LlmRoute route, List<LlmBatchItem> items) {
        String requestBody;
        try {
            List<Map<String, Object>> requests = items.stream()
                    .map(i -> Map.<String, Object>of("custom_id", i.customId(), "params", params(route, i.request())))
                    .toList();
            requestBody = objectMapper.writeValueAsString(Map.of("requests", requests));
        } catch (Exception e) {
            log.error("배치 요청 본문 직렬화 실패: {}", e.getMessage(), e);
            return null;
        }

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(BATCH_API_URL))
                .header("Content-Type", "application/json")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            try {
                HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200 || response.statusCode() == 201) {
                    return objectMapper.readTree(response.body()).get("id").asText();
                }
                if (response.statusCode() >= 500) {
                    log.error("공급자 사용량 대조 필요: Anthropic 제출 HTTP {}", response.statusCode());
                    return null;
                }
                if (response.statusCode() == 429) {
                    log.warn("배치 제출 일시 오류 (HTTP {}), 재시도 {}/{}", response.statusCode(), attempt + 1, MAX_RETRIES);
                    if (attempt < MAX_RETRIES - 1) sleepBeforeRetry(attempt, response);
                    continue;
                }
                log.error("배치 제출 실패 - HTTP {}", response.statusCode());
                return null;
            } catch (IOException e) {
                log.error("공급자 사용량 대조 필요: Anthropic 제출 응답 유실");
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.error("공급자 사용량 대조 필요: Anthropic 제출 중 인터럽트");
                return null;
            }
        }
        log.error("배치 제출 실패: {}회 재시도 후에도 실패", MAX_RETRIES);
        return null;
    }

    /** Retry-After보다 일찍 보내면 다시 429다. */
    private void sleepBeforeRetry(int attempt, HttpResponse<String> response) {
        sleep(Math.max(retryBaseMs * (1L << attempt), retryAfterMs(response)));
    }

    static long retryAfterMs(HttpResponse<String> response) {
        java.net.http.HttpHeaders headers = response.headers();
        if (response.statusCode() != 429 || headers == null) return 0;
        return headers.firstValue("retry-after").map(v -> {
            try {
                return Math.min(Long.parseLong(v.trim()), MAX_RETRY_AFTER_SEC) * 1000;
            } catch (NumberFormatException e) {
                return 0L;
            }
        }).orElse(0L);
    }

    @Override
    public LlmBatchPoll poll(String batchId, long deadlineMs) {
        long until = Math.min(System.currentTimeMillis() + maxPollDuration.toMillis(), deadlineMs);

        while (System.currentTimeMillis() < until) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(BATCH_API_URL + "/" + batchId))
                        .header("x-api-key", apiKey)
                        .header("anthropic-version", "2023-06-01")
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                int code = response.statusCode();
                if (code >= 400 && code < 500 && code != 429) {
                    // 없는 batchId(오타·보관 기간 지남)·키 오류는 기다려도 같다
                    log.error("배치 상태 조회 실패 - batchId={}, HTTP {}", batchId, code);
                    return LlmBatchPoll.failed(batchId);
                }
                if (code != 200) {
                    log.warn("배치 상태 조회 실패 - HTTP {}", code);
                    sleep(Math.max(pollIntervalMs, retryAfterMs(response)));
                    continue;
                }

                JsonNode root = objectMapper.readTree(response.body());
                String status = root.get("processing_status").asText();
                if ("ended".equals(status)) {
                    log.info("배치 완료 - batchId={}", batchId);
                    return new LlmBatchPoll(batchId, List.of(root.get("results_url").asText()), false);
                }
                if ("canceling".equals(status)) {
                    log.error("배치 취소 중 - batchId={}", batchId);
                    return LlmBatchPoll.failed(batchId);
                }
                log.debug("배치 진행 중 - batchId={}, status={}", batchId, status);
                sleep(pollIntervalMs);
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return LlmBatchPoll.failed(batchId);
                }
                log.warn("배치 상태 폴링 중 예외: {}", e.getMessage());
                sleep(pollIntervalMs);
            }
        }
        log.error("배치 폴링 타임아웃 - batchId={}", batchId);
        return LlmBatchPoll.timedOut(batchId);
    }

    @Override
    public List<LlmBatchResult> download(LlmBatchPoll poll) {
        String jsonl = download(poll.resultRefs().get(0));
        if (jsonl == null) return null;
        List<LlmBatchResult> results = new ArrayList<>();
        for (String line : jsonl.split("\n")) {
            if (line.isBlank()) continue;
            try {
                results.add(readLine(objectMapper.readTree(line)));
            } catch (IOException | RuntimeException e) {
                log.warn("배치 결과 행 읽기 실패 - batchId={}: {}", poll.batchId(), e.getClass().getSimpleName());
            }
        }
        return results;
    }

    /** 결과 JSONL. 실패면 null. 결과는 29일 보관이라 비용을 낸 뒤 실패해도 다시 받을 수 있다. */
    String download(String resultsUrl) {
        try {
            URI uri = URI.create(resultsUrl);
            for (int redirect = 0; redirect <= 3; redirect++) {
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                        || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
                HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofMinutes(RESULTS_DOWNLOAD_TIMEOUT_MINUTES));
                // 서명된 파일 주소는 자체 인증되므로 원 공급자의 키를 보내지 않는다.
                if ("api.anthropic.com".equalsIgnoreCase(uri.getHost())) {
                    request.header("x-api-key", apiKey).header("anthropic-version", "2023-06-01");
                }
                HttpResponse<String> response = httpClient.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return response.body();
                var location = response.headers().firstValue("location");
                if (response.statusCode() < 300 || response.statusCode() >= 400 || location.isEmpty()) {
                    log.error("배치 결과 조회 실패 - HTTP {}", response.statusCode());
                    return null;
                }
                uri = uri.resolve(location.get());
            }
            return null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("배치 결과 다운로드 실패: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    /** 결과 행 하나. 오류 형식이 error.error.type이라 한 단계 안쪽을 먼저 본다. */
    LlmBatchResult readLine(JsonNode line) {
        String customId = line.path("custom_id").asText(null);
        JsonNode result = line.path("result");
        String type = result.path("type").asText("");
        return switch (type) {
            case "succeeded" -> succeeded(customId, result.path("message"));
            case "expired" -> new LlmBatchResult(customId, Outcome.EXPIRED, null, null, type);
            case "canceled" -> new LlmBatchResult(customId, Outcome.CANCELED, null, null, type);
            default -> {
                JsonNode error = result.path("error");
                String errorType = error.path("error").path("type").asText(error.path("type").asText(""));
                yield new LlmBatchResult(customId, "invalid_request_error".equals(errorType) ? Outcome.REQUEST_ERROR
                        : Outcome.ERROR, null, null, errorType);
            }
        };
    }

    private LlmBatchResult succeeded(String customId, JsonNode message) {
        JsonNode u = message.path("usage");
        LlmUsage usage = u.isMissingNode() ? null : new LlmUsage(LlmProvider.ANTHROPIC, message.path("model").asText(null),
                u.path("input_tokens").asLong(0), u.path("cache_read_input_tokens").asLong(0),
                u.path("cache_creation_input_tokens").asLong(0), 0, u.path("output_tokens").asLong(0), 0, true);
        StringBuilder text = new StringBuilder();
        JsonNode toolInput = null;
        String toolName = null;
        for (JsonNode block : message.path("content")) {
            String type = block.path("type").asText();
            if ("text".equals(type)) text.append(block.path("text").asText(""));
            else if ("tool_use".equals(type) && toolInput == null) {
                toolInput = block.get("input");
                toolName = block.path("name").asText(null);
            }
        }
        String id = message.path("id").asText(null);
        String stop = message.path("stop_reason").asText("");
        Status status = "max_tokens".equals(stop) ? Status.TRUNCATED : "refusal".equals(stop) ? Status.REFUSED
                : toolInput != null && !toolInput.isObject() ? Status.MALFORMED : Status.COMPLETED;
        JsonNode structured = status == Status.COMPLETED ? toolInput : null;
        String body = toolInput != null ? toolInput.toString() : text.toString();
        return new LlmBatchResult(customId, Outcome.SUCCEEDED, new LlmResponse(status, body, structured, usage, id, 0),
                toolName, null);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
