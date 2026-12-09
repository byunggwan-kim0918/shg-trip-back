package com.shg.trip.shgtrip.global.llm.batch;

import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRoute;

import java.util.List;

/** 공급자 Batch API의 제출·대기·결과 받기. */
public interface LlmBatchAdapter {

    LlmProvider provider();

    boolean hasApiKey();

    /** 이 공급자가 만든 배치 id인가. 결과를 다시 받을 때 id로 공급자를 고른다. */
    boolean owns(String batchId);

    /** @return 배치 id. 실패면 null. 응답을 잃었으면 배치가 만들어졌을 수 있어 로그로 대조를 남긴다 */
    String submit(LlmRoute route, List<LlmBatchItem> items);

    /** @param deadlineMs 이 시각(epoch ms)이 지나면 기다리지 않는다 */
    LlmBatchPoll poll(String batchId, long deadlineMs);

    /** @return 결과. 받지 못했으면 null. 결과는 공급자가 보관하는 동안 다시 받을 수 있다 */
    List<LlmBatchResult> download(LlmBatchPoll poll);
}
