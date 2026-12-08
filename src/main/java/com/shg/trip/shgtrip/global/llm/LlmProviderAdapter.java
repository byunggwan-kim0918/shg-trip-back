package com.shg.trip.shgtrip.global.llm;

/** 공급자 API 호출 한 번. 재시도·비용 기록·차단은 {@link LlmGateway}가 맡아 어댑터는 하지 않는다. */
public interface LlmProviderAdapter {

    LlmProvider provider();

    /** @throws LlmException 응답을 받지 못했을 때 */
    LlmResponse call(LlmRoute route, LlmRequest request);
}
