package com.shg.trip.shgtrip.global.llm.batch;

import com.shg.trip.shgtrip.global.llm.LlmResponse;

/**
 * 배치 결과 한 건.
 *
 * @param response   SUCCEEDED일 때 응답. 잘림·거절은 응답 상태로 남는다
 * @param schemaName 응답이 따른 구조화 형식 이름. 글 응답이면 null이다
 * @param error      실패 사유 코드. 요청 내용은 담지 않는다
 */
public record LlmBatchResult(String customId, Outcome outcome, LlmResponse response, String schemaName,
                             String error) {

    public enum Outcome {
        SUCCEEDED,
        /** 요청 자체가 거절됐다. 같은 요청은 다시 거절된다. */
        REQUEST_ERROR,
        /** 공급자 일시 오류. 요청 탓이 아니다. */
        ERROR,
        EXPIRED,
        CANCELED
    }

    public boolean succeeded() {
        return outcome == Outcome.SUCCEEDED;
    }
}
