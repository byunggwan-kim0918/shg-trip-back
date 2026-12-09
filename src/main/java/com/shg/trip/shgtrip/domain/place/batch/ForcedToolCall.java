package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmTask;

/** 도구 하나를 불러 분류를 받는 배치 요청과 그 응답 해석. */
final class ForcedToolCall {

    private ForcedToolCall() {}

    static LlmRequest request(LlmTask task, int maxTokens, String systemPrompt, LlmSchema tool, String userMessage) {
        return LlmRequest.of(task, systemPrompt, userMessage, maxTokens).withSchema(tool);
    }

    /** 도구 입력. 응답이 잘렸거나 거절됐거나 도구 호출이 없으면 null이다. */
    static JsonNode input(LlmResponse response) {
        return response == null ? null : response.completedStructured();
    }
}
