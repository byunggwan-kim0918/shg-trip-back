package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.provider.OtpRouteProvider;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TransferReadinessTest {

    private final RouteEngine routes = mock(RouteEngine.class);

    @Test
    void 준비_전에는_기다리고_같은_권역의_확인을_재사용한다() {
        var review = review(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE, "otp-a");
        var readiness = new TransferReadiness(routes, true);
        when(routes.resumableOtp("otp-a")).thenReturn(Optional.of(mock(OtpRouteProvider.class)));
        when(routes.transferReady("otp-a")).thenReturn(false, true);

        var pending = readiness.pending(List.of(review, review,
                review(CriticalConnectionReview.Evidence.CONFIRMED_NO_CONNECTION, "otp-b")));

        assertThat(readiness.await(pending, () -> true, () -> { })).isTrue();
        verify(routes, times(2)).transferReady("otp-a");
    }

    @Test
    void 기본_비활성은_준비_조회도_하지_않는다() {
        assertThat(new TransferReadiness(routes, false).pending(
                List.of(review(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE, "otp-a")))).isEmpty();
        verifyNoInteractions(routes);
    }

    @Test
    void 기다리는_중_취소하면_다음_권역을_확인하지_않는다() {
        AtomicBoolean active = new AtomicBoolean(true);
        when(routes.transferReady("otp-a")).thenAnswer(call -> {
            active.set(false);
            return true;
        });
        var pending = List.of(review(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE, "otp-a"),
                review(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE, "otp-b"));

        assertThat(new TransferReadiness(routes, true).await(pending, active::get, () -> { })).isFalse();
        verify(routes, times(0)).transferReady("otp-b");
    }

    @Test
    void 첫_기한_이후_같은_판만_한번_이어간다() {
        var provider = mock(OtpRouteProvider.class);
        when(routes.resumableOtp("otp-a")).thenReturn(Optional.of(provider));
        String v1 = "a".repeat(64);
        when(provider.dataVersion()).thenReturn(v1, v1, v1, v1, v1, "b".repeat(64));
        when(routes.transferReady("otp-a")).thenReturn(true);
        var pending = List.of(review(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE, "otp-a"));
        var readiness = new TransferReadiness(routes, true);
        Runnable deferred = mock(Runnable.class);
        assertThat(readiness.await(pending, () -> true, deferred, Duration.ZERO, Duration.ofSeconds(1))).isTrue();
        assertThat(readiness.await(pending, () -> true, deferred, Duration.ZERO, Duration.ofSeconds(1))).isFalse();
        verify(deferred, times(2)).run();
    }

    @Test
    void 대기_작업은_생성_스레드를_돌려주고_포화되면_거절한다() throws Exception {
        var readiness = new TransferReadiness(routes, true);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            for (int i = 0; i < 4; i++) {
                assertThat(readiness.submit(() -> {
                    try {
                        release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                })).isTrue();
            }
            assertThat(readiness.submit(() -> { })).isFalse();
        } finally {
            release.countDown();
            readiness.shutdown();
        }
    }

    @Test
    void 빌드_시각만_있는_판은_추가_대기를_하지_않는다() {
        var provider = mock(OtpRouteProvider.class);
        when(routes.resumableOtp("otp-a")).thenReturn(Optional.of(provider));
        when(provider.dataVersion()).thenReturn("2026-12-01T00:00:00Z");
        var pending = List.of(review(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE, "otp-a"));
        var readiness = new TransferReadiness(routes, true);
        Runnable deferred = mock(Runnable.class);
        assertThat(readiness.await(pending, () -> true, deferred, Duration.ZERO, Duration.ofSeconds(1))).isFalse();
        verifyNoInteractions(deferred);
        verify(routes, times(0)).transferReady("otp-a");
    }

    private static CriticalConnectionReview review(CriticalConnectionReview.Evidence evidence, String provider) {
        return new CriticalConnectionReview(evidence, LocalDate.of(2027, 5, 1),
                "a", "b", "10:00", "11:00", true, provider);
    }
}
