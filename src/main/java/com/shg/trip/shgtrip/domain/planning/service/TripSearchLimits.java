package com.shg.trip.shgtrip.domain.planning.service;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("planning.trip-search")
record TripSearchLimits(
        @DefaultValue("3") @Min(1) @Max(5) int rounds,
        @DefaultValue("24") @Min(1) @Max(48) int screened,
        @DefaultValue("3") @Min(1) @Max(6) int routed,
        @DefaultValue("350") @Min(50) @Max(1000) int screenMillis) {
}
