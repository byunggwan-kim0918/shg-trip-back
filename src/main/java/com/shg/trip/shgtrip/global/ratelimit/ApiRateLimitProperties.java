package com.shg.trip.shgtrip.global.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 일반 API 요청 상한(1분 고정 창). 생성 요청 제한은 {@code planning.limits}가 따로 맡는다.
 *
 * @param userPerMinute       로그인·비회원 세션 하나의 요청 수. 결과 화면 폴링(2.5초)과 편집을 넉넉히 넘는다
 * @param anonymousPerMinute  세션 없는 요청(공유 화면·발급)의 IP당 수
 * @param photoPerMinute      장소 사진(img 태그)의 IP당 수
 * @param guestChatPerIpDaily 같은 IP 비회원들의 대화 답 수(답마다 LLM을 부른다)
 */
@ConfigurationProperties(prefix = "rate-limit")
public record ApiRateLimitProperties(Integer userPerMinute, Integer anonymousPerMinute, Integer photoPerMinute,
                                     Integer guestChatPerIpDaily) {

    public ApiRateLimitProperties {
        if (userPerMinute == null) userPerMinute = 240;
        if (anonymousPerMinute == null) anonymousPerMinute = 120;
        if (photoPerMinute == null) photoPerMinute = 600;
        if (guestChatPerIpDaily == null) guestChatPerIpDaily = 300;
    }

    public static ApiRateLimitProperties defaults() {
        return new ApiRateLimitProperties(null, null, null, null);
    }
}
