package com.shg.trip.shgtrip.global.llm.batch;

import com.shg.trip.shgtrip.global.llm.LlmRequest;

/** @param customId 결과를 요청에 잇는 id. 결과 순서는 요청 순서와 같지 않다 */
public record LlmBatchItem(String customId, LlmRequest request) {
}
