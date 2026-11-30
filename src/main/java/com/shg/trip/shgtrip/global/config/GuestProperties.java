package com.shg.trip.shgtrip.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param sessionTtl     비회원 refresh 토큰 수명. 활동(갱신)마다 다시 늘어난다
 * @param issuePerIpHour 같은 IP에서 한 시간에 새로 만들 수 있는 비회원 수
 * @param retention      마지막 활동 뒤 비회원 일정·대화를 남겨 두는 기간
 */
@ConfigurationProperties(prefix = "guest")
public record GuestProperties(Duration sessionTtl, Integer issuePerIpHour, Duration retention) {

    public GuestProperties {
        if (sessionTtl == null) sessionTtl = Duration.ofDays(30);
        if (issuePerIpHour == null) issuePerIpHour = 5;
        if (retention == null) retention = Duration.ofDays(30);
    }

    public static GuestProperties defaults() {
        return new GuestProperties(null, null, null);
    }
}
