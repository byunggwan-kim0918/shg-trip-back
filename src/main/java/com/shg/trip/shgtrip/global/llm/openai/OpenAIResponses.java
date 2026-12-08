package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmException.Kind;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmResponse.Status;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmUsage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Responses API 요청 본문 만들기와 응답 읽기. 실시간 호출과 Batch 결과가 같은 형식을 쓴다. */
public final class OpenAIResponses {

    static final String PATH = "/responses";
    /** 공급자 캐시 계정을 작업별로 나눈다. 사용자 정보는 넣지 않는다. */
    static final String CACHE_KEY_PREFIX = "shg-";
    private static final String DEFAULT_CACHE_TTL = "30m";
    private static final String CACHE_MODE = "explicit";

    private OpenAIResponses() {
    }

    /**
     * GPT-6.2 계열은 상단 instructions를 입력 뒤에 붙여 캐시하지 않아, 고정 지침을 첫 developer 메시지로 둔다. 대화 상태는
     * 서비스 DB가 갖고 있어 공급자에 응답을 남기지 않는다(store=false).
     * 기본 캐시 모드는 user 메시지 끝까지 써서 요청마다 다른 입력에 쓰기 단가(1.25배)를 물리므로, 고정 지침 끝에만 캐시 지점을 둔다.
     */
    public static Map<String, Object> body(LlmRoute route, LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", route.model());
        List<Map<String, Object>> input = new ArrayList<>();
        if (request.system() != null) {
            input.add(Map.of("role", "developer", "content", List.of(Map.of("type", "input_text",
                    "text", request.system(), "prompt_cache_breakpoint", Map.of("mode", CACHE_MODE)))));
        }
        input.add(Map.of("role", "user", "content", request.user()));
        body.put("input", input);
        body.put("max_output_tokens", route.outputTokens(request.maxOutputTokens()));
        body.put("reasoning", Map.of("effort", route.effort()));
        body.put("store", false);
        body.put("service_tier", "default");
        body.put("prompt_cache_key", CACHE_KEY_PREFIX + route.task().key);
        body.put("prompt_cache_options", DEFAULT_CACHE_TTL.equals(route.cacheTtl()) ? Map.of("mode", CACHE_MODE)
                : Map.of("mode", CACHE_MODE, "ttl", route.cacheTtl()));
        LlmSchema schema = request.schema();
        if (schema != null && schema.tool()) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("type", "function");
            tool.put("name", schema.name());
            if (schema.description() != null) tool.put("description", schema.description());
            tool.put("parameters", StrictJsonSchema.of(schema.schema()));
            tool.put("strict", true);
            body.put("tools", List.of(tool));
            body.put("tool_choice", route.forcedToolChoice() ? Map.of("type", "function", "name", schema.name()) : "auto");
            body.put("parallel_tool_calls", false);
        } else if (schema != null) {
            body.put("text", Map.of("format", Map.of("type", "json_schema", "name", schema.name(),
                    "schema", StrictJsonSchema.of(schema.schema()), "strict", true)));
        }
        return body;
    }

    /**
     * 응답 본문을 읽는다. 구조화 응답은 JSON으로 읽어 두고 값 검사는 호출부에 맡긴다.
     *
     * @param schema 요청한 구조화 형식. 글로 받았으면 null
     */
    public static LlmResponse read(JsonNode root, LlmSchema schema, String model, ObjectMapper objectMapper) {
        String status = root.path("status").asText("");
        if ("failed".equals(status)) throw failed(root.path("error"), usage(root.path("usage"), root.path("model").asText(model)));
        if (!"completed".equals(status) && !"incomplete".equals(status)) {
            throw new LlmException(Kind.UNKNOWN_OUTCOME, "끝나지 않은 응답 상태: " + status);
        }
        LlmUsage usage = usage(root.path("usage"), root.path("model").asText(model));
        StringBuilder text = new StringBuilder();
        String toolArguments = null;
        boolean refused = false;
        for (JsonNode item : root.path("output")) {
            String type = item.path("type").asText();
            if ("message".equals(type)) {
                for (JsonNode content : item.path("content")) {
                    String contentType = content.path("type").asText();
                    if ("output_text".equals(contentType)) text.append(content.path("text").asText(""));
                    else if ("refusal".equals(contentType)) refused = true;
                }
            } else if ("function_call".equals(type) && schema != null && schema.name().equals(item.path("name").asText())) {
                toolArguments = item.path("arguments").asText(null);
            }
        }
        String id = root.path("id").asText(null);
        if ("incomplete".equals(status)) {
            String reason = root.path("incomplete_details").path("reason").asText("");
            Status s = "content_filter".equals(reason) ? Status.REFUSED : Status.TRUNCATED;
            return new LlmResponse(s, text.toString(), null, usage, id, 0);
        }
        if (refused) return new LlmResponse(Status.REFUSED, text.toString(), null, usage, id, 0);
        if (schema == null) return new LlmResponse(Status.COMPLETED, text.toString(), null, usage, id, 0);
        String json = schema.tool() ? toolArguments : text.toString();
        if (json == null || json.isBlank()) return new LlmResponse(Status.MALFORMED, text.toString(), null, usage, id, 0);
        try {
            JsonNode structured = objectMapper.readTree(json);
            Status s = structured != null && structured.isObject() ? Status.COMPLETED : Status.MALFORMED;
            return new LlmResponse(s, json, s == Status.COMPLETED ? structured : null, usage, id, 0);
        } catch (IOException e) {
            return new LlmResponse(Status.MALFORMED, json, null, usage, id, 0);
        }
    }

    /**
     * Batch 결과처럼 요청 형식을 따로 모를 때, 응답 본문에 되돌아온 요청 설정에서 구조화 형식을 찾는다.
     *
     * @return 도구 호출이 있으면 그 도구, json_schema 형식이면 그 형식, 글 응답이면 null
     */
    public static LlmSchema echoedSchema(JsonNode root) {
        for (JsonNode item : root.path("output")) {
            if ("function_call".equals(item.path("type").asText())) {
                return LlmSchema.tool(item.path("name").asText(), null, Map.of());
            }
        }
        JsonNode format = root.path("text").path("format");
        return "json_schema".equals(format.path("type").asText())
                ? LlmSchema.format(format.path("name").asText(), Map.of()) : null;
    }

    /** input_tokens는 캐시 읽기·쓰기를 포함한 전체라 둘을 빼야 일반 입력이다. 추론 토큰은 출력에 포함된다. */
    static LlmUsage usage(JsonNode u, String model) {
        if (u.isMissingNode() || u.isNull() || !u.has("input_tokens")) return null;
        long total = u.path("input_tokens").asLong(0);
        JsonNode details = u.path("input_tokens_details");
        long read = details.path("cached_tokens").asLong(0);
        long write = details.path("cache_write_tokens").asLong(0);
        long longWrite = details.path("cache_write_tokens_details").path("ttl_12h_tokens").asLong(0);
        return new LlmUsage(LlmProvider.OPENAI, model, Math.max(0, total - read - write), read, write, longWrite,
                u.path("output_tokens").asLong(0), u.path("output_tokens_details").path("reasoning_tokens").asLong(0),
                true);
    }

    private static LlmException failed(JsonNode error, LlmUsage usage) {
        String code = error.path("code").asText("");
        Kind kind = switch (code) {
            case "rate_limit_exceeded" -> Kind.RATE_LIMITED;
            case "invalid_prompt" -> Kind.INVALID_REQUEST;
            default -> Kind.TRANSIENT;
        };
        return new LlmException(kind, "OpenAI 응답 실패: " + code, null, null, usage);
    }
}
