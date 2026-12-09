package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchAdapter;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchItem;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchPoll;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult.Outcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAI Batch API. 요청 JSONL 파일을 올리고(purpose=batch) /v1/responses 배치를 만든 뒤, 끝나면 결과·오류 파일을 받는다.
 * 결과 파일은 기본 30일 보관이라 결과 처리만 실패한 배치는 다시 제출하지 않고 id로 다시 받는다.
 */
@Slf4j
@Component
@Profile("batch")
public class OpenAIBatchAdapter implements LlmBatchAdapter {

    static final String ENDPOINT = "/v1/responses";
    private static final String BATCH_ID_PREFIX = "batch_";
    private static final int MAX_SUBMIT_ATTEMPTS = 3;
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);
    /** 결과 파일 받기 시간 제한. 묶음 수천 건의 결과 파일을 받기에 넉넉하다. */
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(10);

    private final OpenAIHttp http;
    private final ObjectMapper objectMapper;

    @Value("${batch.enrich.max-poll-duration:PT24H}")
    private Duration maxPollDuration = Duration.ofHours(24);

    @Value("${llm.batch.poll-interval-ms:10000}")
    private long pollIntervalMs = 10_000;

    /** 재시도 대기의 첫 단위. 시도마다 두 배로 늘린다. */
    private long retryBaseMs = 1_000;

    public OpenAIBatchAdapter(OpenAIHttp http) {
        this.http = http;
        this.objectMapper = http.objectMapper();
    }

    @Override
    public LlmProvider provider() {
        return LlmProvider.OPENAI;
    }

    @Override
    public boolean hasApiKey() {
        return http.hasApiKey();
    }

    @Override
    public boolean owns(String batchId) {
        return batchId != null && batchId.startsWith(BATCH_ID_PREFIX);
    }

    @Override
    public String submit(LlmRoute route, List<LlmBatchItem> items) {
        String jsonl;
        try {
            StringBuilder sb = new StringBuilder();
            for (LlmBatchItem item : items) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("custom_id", item.customId());
                line.put("method", "POST");
                line.put("url", ENDPOINT);
                line.put("body", OpenAIResponses.body(route, item.request()));
                sb.append(objectMapper.writeValueAsString(line)).append('\n');
            }
            jsonl = sb.toString();
        } catch (IOException e) {
            log.error("배치 요청 파일 직렬화 실패: {}", e.getMessage());
            return null;
        }
        String fileId = withRateLimitRetry("요청 파일 올리기", () -> upload(jsonl));
        if (fileId == null) return null;
        Map<String, Object> body = Map.of("input_file_id", fileId, "endpoint", ENDPOINT, "completion_window", "24h",
                "metadata", Map.of("task", route.task().key, "model", route.model()));
        return withRateLimitRetry("배치 만들기 input_file_id=" + fileId, () -> {
            JsonNode created = readTree(http.send(http.jsonPost("/batches", body, CALL_TIMEOUT).build()));
            return created.path("id").asText(null);
        });
    }

    private String upload(String jsonl) {
        String boundary = "shg-" + UUID.randomUUID();
        String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"purpose\"\r\n\r\nbatch\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"batch.jsonl\"\r\n"
                + "Content-Type: application/jsonl\r\n\r\n";
        String tail = "\r\n--" + boundary + "--\r\n";
        HttpRequest request = http.request("/files", CALL_TIMEOUT)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(head + jsonl + tail, StandardCharsets.UTF_8))
                .build();
        return readTree(http.send(request)).path("id").asText(null);
    }

    /**
     * 명시적으로 거절된 429만 다시 보낸다. 응답을 잃은 배치 만들기는 공급자에 배치가 생겼을 수 있어 다시 보내지 않고
     * 대조할 수 있게 남긴다.
     */
    private String withRateLimitRetry(String step, java.util.function.Supplier<String> action) {
        for (int attempt = 0; attempt < MAX_SUBMIT_ATTEMPTS; attempt++) {
            try {
                return action.get();
            } catch (LlmException e) {
                if (e.kind() == LlmException.Kind.RATE_LIMITED && attempt < MAX_SUBMIT_ATTEMPTS - 1) {
                    log.warn("{} 일시 거절(429), 재시도 {}/{}", step, attempt + 1, MAX_SUBMIT_ATTEMPTS);
                    sleep(Math.max(retryBaseMs * (1L << attempt),
                            e.retryAfter() == null ? 0 : e.retryAfter().toMillis()));
                    continue;
                }
                if (e.maybeBilled() || e.kind() == LlmException.Kind.TRANSIENT) {
                    log.error("공급자 사용량 대조 필요: OpenAI {} 결과 모름 ({})", step, e.kind());
                } else {
                    log.error("{} 실패: {}", step, e.getMessage());
                }
                return null;
            }
        }
        return null;
    }

    @Override
    public LlmBatchPoll poll(String batchId, long deadlineMs) {
        long until = Math.min(System.currentTimeMillis() + maxPollDuration.toMillis(), deadlineMs);
        while (System.currentTimeMillis() < until) {
            JsonNode batch;
            try {
                batch = readTree(http.send(http.request("/batches/" + batchId, Duration.ofSeconds(30)).GET().build()));
            } catch (LlmException e) {
                if (e.kind() == LlmException.Kind.CANCELLED) return LlmBatchPoll.failed(batchId);
                if (e.kind() == LlmException.Kind.INVALID_REQUEST || e.kind() == LlmException.Kind.AUTH
                        || e.kind() == LlmException.Kind.NOT_FOUND) {
                    log.error("배치 상태 조회 실패 - batchId={}: {}", batchId, e.getMessage());
                    return LlmBatchPoll.failed(batchId);
                }
                log.warn("배치 상태 조회 일시 실패 - batchId={}: {}", batchId, e.getMessage());
                sleep(Math.max(pollIntervalMs, e.retryAfter() == null ? 0 : e.retryAfter().toMillis()));
                continue;
            }
            String status = batch.path("status").asText("");
            switch (status) {
                case "completed", "expired", "cancelled" -> {
                    List<String> refs = new ArrayList<>();
                    for (String field : List.of("output_file_id", "error_file_id")) {
                        String id = batch.path(field).asText(null);
                        if (id != null && !id.isBlank()) refs.add(id);
                    }
                    log.info("배치 끝남 - batchId={}, status={}, 건수={}", batchId, status, batch.path("request_counts"));
                    return refs.isEmpty() ? LlmBatchPoll.failed(batchId) : new LlmBatchPoll(batchId, refs, false);
                }
                case "failed" -> {
                    log.error("배치 실패 - batchId={}, errors={}", batchId, batch.path("errors").path("data")
                            .findValuesAsText("code"));
                    return LlmBatchPoll.failed(batchId);
                }
                default -> log.debug("배치 진행 중 - batchId={}, status={}", batchId, status);
            }
            sleep(pollIntervalMs);
        }
        log.error("배치 폴링 타임아웃 - batchId={}", batchId);
        return LlmBatchPoll.timedOut(batchId);
    }

    @Override
    public List<LlmBatchResult> download(LlmBatchPoll poll) {
        List<LlmBatchResult> results = new ArrayList<>();
        for (String fileId : poll.resultRefs()) {
            String jsonl;
            try {
                jsonl = http.send(http.request("/files/" + fileId + "/content", DOWNLOAD_TIMEOUT).GET().build());
            } catch (LlmException e) {
                log.error("배치 결과 파일 받기 실패 - batchId={}, fileId={}: {}", poll.batchId(), fileId, e.getMessage());
                return null;
            }
            for (String line : jsonl.split("\n")) {
                if (line.isBlank()) continue;
                try {
                    results.add(readLine(objectMapper.readTree(line)));
                } catch (IOException | RuntimeException e) {
                    log.warn("배치 결과 행 읽기 실패 - batchId={}: {}", poll.batchId(), e.getClass().getSimpleName());
                }
            }
        }
        return results;
    }

    LlmBatchResult readLine(JsonNode line) {
        String customId = line.path("custom_id").asText(null);
        JsonNode error = line.path("error");
        JsonNode response = line.path("response");
        if (!error.isMissingNode() && !error.isNull()) {
            String code = error.path("code").asText("");
            Outcome outcome = code.contains("expired") ? Outcome.EXPIRED
                    : code.contains("cancel") ? Outcome.CANCELED : Outcome.ERROR;
            return new LlmBatchResult(customId, outcome, null, null, code);
        }
        int status = response.path("status_code").asInt(0);
        JsonNode body = response.path("body");
        if (status != 200) {
            String code = body.path("error").path("code").asText(body.path("error").path("type").asText(""));
            // 404는 모델 이름 같은 설정 문제라 장소 탓 실패로 세지 않는다.
            Outcome outcome = status == 400 || status == 422 ? Outcome.REQUEST_ERROR : Outcome.ERROR;
            return new LlmBatchResult(customId, outcome, null, null, "HTTP " + status + " " + code);
        }
        LlmSchema schema = OpenAIResponses.echoedSchema(body);
        try {
            LlmResponse read = OpenAIResponses.read(body, schema, body.path("model").asText(null), objectMapper);
            return new LlmBatchResult(customId, Outcome.SUCCEEDED, read, schema == null ? null : schema.name(), null);
        } catch (LlmException e) {
            Outcome outcome = e.kind() == LlmException.Kind.INVALID_REQUEST ? Outcome.REQUEST_ERROR : Outcome.ERROR;
            return new LlmBatchResult(customId, outcome, null, null, e.getMessage());
        }
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (IOException e) {
            throw new LlmException(LlmException.Kind.UNKNOWN_OUTCOME, "OpenAI 응답 본문을 읽지 못함", null, e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
