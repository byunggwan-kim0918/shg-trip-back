package com.shg.trip.shgtrip.global.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "jwt")
public record JwtProperties(
        String secret,
        long accessExpiration,
        long refreshExpiration,
        @DefaultValue("30d") Duration memberMaxLifetime
) {
    public JwtProperties {
        if (accessExpiration < 1000 || accessExpiration > Duration.ofMinutes(30).toMillis()) {
            throw new IllegalArgumentException("jwt.access-expiration must be between 1 second and 30 minutes");
        }
        if (refreshExpiration < 1000 || refreshExpiration > Duration.ofDays(7).toMillis()) {
            throw new IllegalArgumentException("jwt.refresh-expiration must be between 1 second and 7 days");
        }
        if (memberMaxLifetime.compareTo(Duration.ofSeconds(1)) < 0 || memberMaxLifetime.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("jwt.member-max-lifetime must be between 1 second and 30 days");
        }
    }
}
