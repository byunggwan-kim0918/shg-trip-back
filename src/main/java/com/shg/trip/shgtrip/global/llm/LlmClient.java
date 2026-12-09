package com.shg.trip.shgtrip.global.llm;

/** 비즈니스 코드가 LLM을 부르는 유일한 입구. 공급자·모델은 작업 목적으로 설정에서 정해진다. */
public interface LlmClient {

    /**
     * @return 응답. 거절·잘림·형식 오류는 상태로 돌려준다
     * @throws LlmException 응답을 받지 못했을 때
     */
    LlmResponse call(LlmRequest request);

    /** 이 작업이 쓰는 경로. 기록·로그용이다. */
    LlmRoute route(LlmTask task);
}
