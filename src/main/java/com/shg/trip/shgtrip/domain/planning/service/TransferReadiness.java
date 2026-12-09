package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 기존 생성 작업 안에서 미준비 OTP만 기다린다. */
@Component
class TransferReadiness {

    private static final Duration WAIT_LIMIT = Duration.ofSeconds(45);
    private static final Duration POLL = Duration.ofSeconds(2);
    // 초안과 경로 세션을 보유하므로 대기열에 쌓지 않는다.
    private final ThreadPoolExecutor continuations = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("transfer-review-", 0).factory());
    private final RouteEngine routes;
    private final boolean enabled;
    private OtpTaskStartup startup;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureStartup(OtpTaskStartup startup) {
        this.startup = startup;
        routes.configureManagedOtp(startup::managed, startup::privateAddress);
    }

    TransferReadiness(RouteEngine routes, @Value("${routing.resume-transfers:false}") boolean enabled) {
        this.routes = routes;
        this.enabled = enabled;
    }

    boolean submit(Runnable continuation) {
        if (!enabled) return false;
        try {
            continuations.execute(new DelegatingSecurityContextRunnable(continuation));
            return true;
        } catch (RejectedExecutionException full) {
            return false;
        }
    }

    @PreDestroy
    void shutdown() {
        continuations.shutdownNow();
    }

    List<CriticalConnectionReview> pending(List<CriticalConnectionReview> reviews) {
        if (!enabled) return List.of();
        return reviews.stream()
                .filter(r -> r.evidence() == CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE)
                .filter(r -> routes.resumableOtp(r.provider()).isPresent())
                .toList();
    }

    boolean await(List<CriticalConnectionReview> reviews, BooleanSupplier active, Runnable deferred) {
        return await(reviews, active, deferred, WAIT_LIMIT, Duration.ofSeconds(30));
    }

    boolean await(List<CriticalConnectionReview> reviews, BooleanSupplier active, Runnable deferred,
                  Duration initial, Duration grace) {
        if (reviews.isEmpty() || !active.getAsBoolean()) return false;
        var providers = reviews.stream().map(CriticalConnectionReview::provider).distinct().toList();
        var versions = providers.stream().map(this::version).toList();
        Instant first = Instant.now().plus(initial);
        if (startup != null) {
            for (int i = 0; i < providers.size() && active.getAsBoolean() && Instant.now().isBefore(first); i++) {
                String id = providers.get(i);
                String pin = versions.get(i);
                if (!RoutingHttp.within(first, () -> routes.transferReady(id))) startup.ensure(id, pin, () -> active.getAsBoolean()
                        && !Thread.currentThread().isInterrupted() && Instant.now().isBefore(first) && pin.equals(version(id)));
            }
        }
        if (poll(providers, active, first)) return active.getAsBoolean() && unchanged(providers, versions);
        if (Thread.currentThread().isInterrupted() || !active.getAsBoolean()
                || versions.stream().anyMatch(v -> !v.matches("[a-fA-F0-9]{64}")) || !unchanged(providers, versions)) return false;
        // 최초 대기 뒤에도 같은 판을 확인할 수 있을 때만 기존 초안의 검토를 한 번 이어간다.
        deferred.run();
        return poll(providers, active, first.plus(grace)) && active.getAsBoolean() && unchanged(providers, versions);
    }

    boolean recoveredReady(java.util.Map<String,String> pins, BooleanSupplier active) {
        return enabled && !pins.isEmpty() && pins.entrySet().stream().allMatch(e ->
                active.getAsBoolean() && e.getValue().matches("[a-fA-F0-9]{64}")
                        && e.getValue().equals(version(e.getKey())) && routes.transferReady(e.getKey())
                        && e.getValue().equals(version(e.getKey())));
    }

    String version(String id) {
        return routes.resumableOtp(id).map(provider -> provider.dataVersion()).orElse("");
    }

    private boolean unchanged(List<String> providers, List<String> versions) {
        return providers.stream().map(this::version).toList().equals(versions);
    }

    private boolean poll(List<String> providers, BooleanSupplier active, Instant until) {
        try {
            while (Instant.now().isBefore(until) && active.getAsBoolean()) {
                boolean ready = RoutingHttp.within(until, () -> providers.stream()
                        .allMatch(id -> active.getAsBoolean() && routes.transferReady(id)));
                if (ready) return Instant.now().isBefore(until) && active.getAsBoolean();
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
