package com.shg.trip.shgtrip.global.llm;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 공급자와 무관한 응답. 구조화 응답이 형식에 맞아도 여행 조건까지 맞는다는 뜻은 아니어서 값 검사는 호출부가 한다.
 *
 * @param text       글 응답. 구조화 응답이면 그 JSON 원문이다
 * @param structured 구조화 응답을 읽은 값. 글로 받았거나 읽지 못했으면 null
 * @param responseId 공급자 응답 id. 대화 상태는 서비스 DB에 두고 이 id로 이어 묻지 않는다
 */
public record LlmResponse(Status status, String text, JsonNode structured, LlmUsage usage, String responseId,
                          long millis) {

    public enum Status {
        COMPLETED,
        /** 모델이 답을 거절했거나 공급자 필터가 막았다. */
        REFUSED,
        /** 출력 상한에서 잘렸다. */
        TRUNCATED,
        /** 구조화 응답을 요청했는데 JSON으로 읽지 못했다. */
        MALFORMED
    }

    public boolean completed() {
        return status == Status.COMPLETED;
    }

    /** 끝까지 받은 구조화 응답. 아니면 null. */
    public JsonNode completedStructured() {
        return completed() ? structured : null;
    }

    public LlmResponse withUsage(LlmUsage u) {
        return new LlmResponse(status, text, structured, u, responseId, millis);
    }

    public LlmResponse withMillis(long ms) {
        return new LlmResponse(status, text, structured, usage, responseId, ms);
    }
}
