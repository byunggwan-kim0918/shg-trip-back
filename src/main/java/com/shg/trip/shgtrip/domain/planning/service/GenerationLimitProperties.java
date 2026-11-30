package com.shg.trip.shgtrip.domain.planning.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * AI 생성 입장 제한. 값은 초기 검증용이라 운영 이용 패턴을 보고 환경변수로 바꾼다.
 *
 * @param minInterval      한 사용자가 생성을 다시 요청할 수 있는 최소 간격
 * @param guestTotal       비회원 한 명이 성공할 수 있는 누적 생성 수
 * @param guestPerIpDaily  같은 IP의 비회원 생성 시도 수(24시간 창, 실패도 센다)
 * @param memberDaily      회원 한 명의 생성 시도 수(24시간 창). 0이면 끈다. 회원은 기본으로 일일 상한이 없다
 * @param globalConcurrent 서버 전체에서 동시에 도는 생성 수
 * @param globalGuestDaily 서버 전체 비회원 생성 시도 수(24시간 창). LLM 비용 상한이다
 * @param reservationTtl   예약이 확정·반환 없이 남을 수 있는 최대 시간. SSE 수명(10분)보다 길어야 한다
 */
@ConfigurationProperties(prefix = "planning.limits")
public record GenerationLimitProperties(
        Duration minInterval,
        Integer guestTotal,
        Integer guestPerIpDaily,
        Integer memberDaily,
        Integer globalConcurrent,
        Integer globalGuestDaily,
        Duration reservationTtl
) {
    public GenerationLimitProperties {
        if (minInterval == null) minInterval = Duration.ofSeconds(30);
        if (guestTotal == null) guestTotal = 5;
        if (guestPerIpDaily == null) guestPerIpDaily = 15;
        if (memberDaily == null) memberDaily = 0;
        if (globalConcurrent == null) globalConcurrent = 12;
        if (globalGuestDaily == null) globalGuestDaily = 500;
        if (reservationTtl == null) reservationTtl = Duration.ofMinutes(15);
    }

    public static GenerationLimitProperties defaults() {
        return new GenerationLimitProperties(null, null, null, null, null, null, null);
    }
}
