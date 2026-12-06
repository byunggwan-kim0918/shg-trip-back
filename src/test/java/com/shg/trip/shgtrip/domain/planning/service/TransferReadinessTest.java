package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.provider.OtpRouteProvider;
import org.junit.jupiter.api.Test;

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

        assertThat(readiness.await(pending, () -> true)).isTrue();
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

        assertThat(new TransferReadiness(routes, true).await(pending, active::get)).isFalse();
        verify(routes, times(0)).transferReady("otp-b");
    }

    private static CriticalConnectionReview review(CriticalConnectionReview.Evidence evidence, String provider) {
        return new CriticalConnectionReview(evidence, LocalDate.of(2027, 5, 1),
                "a", "b", "10:00", "11:00", true, provider);
    }
}
