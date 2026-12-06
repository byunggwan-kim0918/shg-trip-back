package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 기존 생성 작업 안에서 미준비 OTP만 기다린다. */
@Component
class TransferReadiness {

    private static final Duration WAIT_LIMIT = Duration.ofSeconds(45);
    private static final Duration POLL = Duration.ofSeconds(2);
    private final RouteEngine routes;
    private final boolean enabled;

    TransferReadiness(RouteEngine routes, @Value("${routing.resume-transfers:false}") boolean enabled) {
        this.routes = routes;
        this.enabled = enabled;
    }

    List<CriticalConnectionReview> pending(List<CriticalConnectionReview> reviews) {
        if (!enabled) return List.of();
        return reviews.stream()
                .filter(r -> r.evidence() == CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE)
                .filter(r -> routes.resumableOtp(r.provider()).isPresent())
                .toList();
    }

    boolean await(List<CriticalConnectionReview> reviews, BooleanSupplier active) {
        var providers = reviews.stream().map(CriticalConnectionReview::provider).distinct().toList();
        Instant until = Instant.now().plus(WAIT_LIMIT);
        try {
            while (Instant.now().isBefore(until) && active.getAsBoolean()) {
                boolean ready = RoutingHttp.within(until, () -> providers.stream()
                        .allMatch(id -> active.getAsBoolean() && routes.transferReady(id)));
                if (ready) return active.getAsBoolean();
                Duration left = Duration.between(Instant.now(), until);
                if (left.isNegative() || !active.getAsBoolean()) break;
                Thread.sleep(left.compareTo(POLL) < 0 ? left : POLL);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }
}
