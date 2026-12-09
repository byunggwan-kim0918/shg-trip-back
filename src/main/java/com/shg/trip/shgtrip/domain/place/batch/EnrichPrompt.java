package com.shg.trip.shgtrip.domain.place.batch;

import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmTask;

/**
 * 태그·설명 보강(v1) 요청 한 건. 규칙은 장소와 무관해 system에 두고 캐시한다. 장소 정보만 user로 보낸다.
 *
 * @param system 응답 형식·규칙. 같은 프롬프트 갈래(국내·해외, 업종, 물을 항목)끼리 글자까지 같아야 캐시가 맞는다
 * @param user   장소 정보
 */
public record EnrichPrompt(String system, String user) {

    public static final int MAX_TOKENS = 1024;

    /** 실시간 보강과 배치가 같은 요청을 쓴다. 응답은 글로 받아 {@link PlaceEnrichment#apply}가 JSON을 읽는다. */
    public LlmRequest request(LlmTask task) {
        return LlmRequest.of(task, system, user, MAX_TOKENS);
    }
}
