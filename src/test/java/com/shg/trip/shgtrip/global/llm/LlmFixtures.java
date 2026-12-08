package com.shg.trip.shgtrip.global.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult;

/** 공급자 형식과 무관한 응답·배치 결과 픽스처. */
public final class LlmFixtures {

    private static final ObjectMapper JSON = new ObjectMapper();
    public static final long INPUT_TOKENS = 900;
    public static final long OUTPUT_TOKENS = 40;

    private LlmFixtures() {
    }

    public static LlmUsage usage() {
        return new LlmUsage(LlmProvider.OPENAI, "gpt-6-luna", INPUT_TOKENS, 0, 0, 0, OUTPUT_TOKENS, 0, true);
    }

    /** 끝까지 받은 구조화 응답. */
    public static LlmResponse structured(String json) {
        return response(LlmResponse.Status.COMPLETED, json);
    }

    public static LlmResponse text(String text) {
        return new LlmResponse(LlmResponse.Status.COMPLETED, text, null, usage(), "resp_test", 10);
    }

    /** 상태를 정한 구조화 응답. 잘림·거절도 받은 데까지의 JSON을 담을 수 있다. */
    public static LlmResponse response(LlmResponse.Status status, String json) {
        return new LlmResponse(status, json, json == null ? null : parse(json), usage(), "resp_test", 10);
    }

    public static LlmBatchResult succeeded(String customId, String schemaName, String json) {
        return new LlmBatchResult(customId, LlmBatchResult.Outcome.SUCCEEDED, structured(json), schemaName, null);
    }

    public static LlmBatchResult succeededText(String customId, String text) {
        return new LlmBatchResult(customId, LlmBatchResult.Outcome.SUCCEEDED, text(text), null, null);
    }

    public static LlmBatchResult withStatus(String customId, String schemaName, LlmResponse.Status status,
                                            String json) {
        return new LlmBatchResult(customId, LlmBatchResult.Outcome.SUCCEEDED, response(status, json), schemaName,
                null);
    }

    public static LlmBatchResult failed(String customId, LlmBatchResult.Outcome outcome) {
        return new LlmBatchResult(customId, outcome, null, null, outcome.name().toLowerCase());
    }

    public static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
