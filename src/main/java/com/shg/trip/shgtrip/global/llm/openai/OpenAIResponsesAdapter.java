package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmProviderAdapter;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import org.springframework.stereotype.Component;

import java.io.IOException;

/** OpenAI Responses API 호출 한 번. */
@Component
public class OpenAIResponsesAdapter implements LlmProviderAdapter {

    private final OpenAIHttp http;

    public OpenAIResponsesAdapter(OpenAIHttp http) {
        this.http = http;
    }

    @Override
    public LlmProvider provider() {
        return LlmProvider.OPENAI;
    }

    @Override
    public LlmResponse call(LlmRoute route, LlmRequest request) {
        String body = http.send(http.jsonPost(OpenAIResponses.PATH, OpenAIResponses.body(route, request),
                request.effectiveTimeout(route)).build());
        JsonNode root;
        try {
            root = http.objectMapper().readTree(body);
        } catch (IOException e) {
            throw new LlmException(LlmException.Kind.UNKNOWN_OUTCOME, "OpenAI 응답 본문을 읽지 못함", null, e);
        }
        return OpenAIResponses.read(root, request.schema(), route.model(), http.objectMapper());
    }
}
