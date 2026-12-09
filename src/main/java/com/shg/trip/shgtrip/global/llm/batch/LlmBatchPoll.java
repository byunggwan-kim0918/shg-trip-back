package com.shg.trip.shgtrip.global.llm.batch;

import java.util.List;

/**
 * 배치 상태 대기 결과.
 *
 * @param resultRefs 결과를 받을 공급자 참조(파일 id·주소). 끝나지 않았거나 실패면 비어 있다
 * @param timedOut   기다리는 시한을 넘겼다. 배치는 공급자에서 계속 돌 수 있어 나중에 id로 결과를 다시 받는다
 */
public record LlmBatchPoll(String batchId, List<String> resultRefs, boolean timedOut) {

    public boolean ready() {
        return !resultRefs.isEmpty();
    }

    public static LlmBatchPoll failed(String batchId) {
        return new LlmBatchPoll(batchId, List.of(), false);
    }

    public static LlmBatchPoll timedOut(String batchId) {
        return new LlmBatchPoll(batchId, List.of(), true);
    }
}
