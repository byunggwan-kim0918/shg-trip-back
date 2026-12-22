package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ItinerarySaveHelperTest {

    @Mock private ItineraryDataMapper itineraryDataMapper;
    @Mock private ItineraryRepository itineraryRepository;
    @Mock private com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard activeUserGuard;
    @Mock private PlaceRepository placeRepository;
    @Mock private QualityGate qualityGate;
    @Mock private GenerationJobs jobs;
    @InjectMocks private ItinerarySaveHelper saveHelper;

    @Test
    @DisplayName("장소가 하나도 해소되지 않아 스텝이 0개면 저장하지 않고 PLANNING_005로 실패한다")
    void rejectsItineraryWithoutResolvedSteps() {
        when(itineraryDataMapper.toEntity(any(), any(), anyLong(), any()))
                .thenReturn(Itinerary.builder().userId(1L).title("제주 3박 4일").destination("제주").build());

        assertThatThrownBy(() -> saveHelper.save(null, null, 1L, null, null))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INSUFFICIENT_PLACE_DATA);
        verify(itineraryRepository, never()).save(any());
    }

    @Test
    @DisplayName("관문이 거부하면 판정을 실은 예외를 그대로 올리고 저장하지 않는다")
    void gateRejectionSkipsSave() {
        Itinerary itinerary = Itinerary.builder().userId(1L).title("나고야 2박 3일").destination("나고야")
                .steps(new ArrayList<>(List.of(step(1, "Nagoya")))).build();
        when(itineraryDataMapper.toEntity(any(), any(), anyLong(), any())).thenReturn(itinerary);
        QualityGate.PlanContext ctx = new QualityGate.PlanContext(null, List.of());
        QualityGate.Rejected rejected = new QualityGate.Rejected(new ItineraryRules.Verdict(ItineraryRules.VERSION,
                List.of(new ItineraryRules.Violation(ItineraryRules.Rule.DAY_MISSING, 2, "day2 없음")), 0, 0));
        when(qualityGate.admit(itinerary, ctx)).thenThrow(rejected);

        assertThatThrownBy(() -> saveHelper.save(null, null, 1L, null, ctx)).isSameAs(rejected);
        verify(itineraryRepository, never()).save(any());
    }

    @Test
    @DisplayName("사진 있는 스텝이 없으면 스텝이 가장 많은 지역의 대표 관광지 사진을 표지로 쓴다")
    void coverFallsBackToRegionLandmark() {
        Itinerary itinerary = Itinerary.builder().userId(1L).title("나고야 2박 3일").destination("나고야")
                .steps(new ArrayList<>(List.of(step(1, "Nagoya"), step(2, "Nagoya"), step(3, "Gifu")))).build();
        when(itineraryDataMapper.toEntity(any(), any(), anyLong(), any())).thenReturn(itinerary);
        when(placeRepository.findCoverCandidates(eq("Nagoya"), any()))
                .thenReturn(List.of(Place.builder().id(77L).name("Nagoya Castle").imageUrl("https://upload.wikimedia.org/c.jpg")
                        .build()));
        when(itineraryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Itinerary saved = saveHelper.save(null, null, 1L, null, null).itinerary();

        assertThat(saved.getCoverPlaceId()).isEqualTo(77L);
    }

    @Test
    void 이미_취소된_재개는_저장_트랜잭션에서_거부한다() {
        assertThatThrownBy(() -> saveHelper.saveResumed(null, null, 1L, null, null, null,
                "9c0c56cf-aa23-482d-b53e-c4e203f712af", () -> false))
                .isInstanceOf(CancellationException.class);
        verifyNoInteractions(itineraryRepository);
    }

    @Test
    void 재개_저장_뒤_커밋_전에_취소되면_트랜잭션을_중단한다() {
        Itinerary itinerary = Itinerary.builder().userId(1L).title("나고야").destination("나고야")
                .steps(new ArrayList<>(List.of(step(1, "Nagoya")))).build();
        when(itineraryDataMapper.toEntity(any(), any(), anyLong(), any())).thenReturn(itinerary);
        when(itineraryRepository.save(any())).thenReturn(itinerary);
        org.springframework.test.util.ReflectionTestUtils.setField(itinerary, "id", 1L);
        var active = new AtomicBoolean(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            saveHelper.saveResumed(null, null, 1L, null, null, null,
                    "9c0c56cf-aa23-482d-b53e-c4e203f712af", active::get);
            active.set(false);
            var guard = TransactionSynchronizationManager.getSynchronizations().getFirst();
            assertThatThrownBy(() -> guard.beforeCommit(false)).isInstanceOf(CancellationException.class);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static ItineraryStep step(long id, String region) {
        Place place = Place.builder().id(id).name("place " + id).address("addr").region(region)
                .latitude(BigDecimal.ONE).longitude(BigDecimal.ONE).category("Landmarks and Outdoors > Park").build();
        return ItineraryStep.builder().id(id).dayNumber(1).stepOrder((int) id).place(place).build();
    }

    @Test
    void rejectedRevisionNeverReplacesTheOriginalOrReordersUserChoices() {
        var day = java.time.LocalDate.of(2027, 5, 2);
        var original = Itinerary.builder().id(10L).userId(1L).title("기존 일정").version(3).startDate(day)
                .steps(new ArrayList<>(List.of(step(1, "A"), step(2, "A")))).build();
        when(activeUserGuard.lockOwner(1L)).thenReturn(1L);
        when(itineraryRepository.findByIdForUpdate(10L)).thenReturn(java.util.Optional.of(original));
        var revision = new SavedTripRevision(10L, 3,
                List.of(new SavedTripRevision.Visit(day, 1L, "첫 장소", "10:00", true),
                        new SavedTripRevision.Visit(day, 2L, "둘째 장소", "12:00", true)),
                java.util.Map.of());
        var first = step(1, "A");
        var second = step(2, "A");
        first.assignOrder(2);
        second.assignOrder(1);
        var changed = Itinerary.builder().userId(1L).startDate(day).steps(new ArrayList<>(List.of(first, second))).build();
        when(itineraryDataMapper.toEntity(any(), any(), anyLong(), any())).thenReturn(changed);
        assertThatThrownBy(() -> saveHelper.save(null, null, 1L, null, null, revision))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(ErrorCode.QUALITY_GATE_FAILED);
        assertThat(original.getSteps()).extracting(s -> s.getPlace().getId()).containsExactly(1L, 2L);
        assertThat(original.getVersion()).isEqualTo(3);
        verify(itineraryRepository, never()).save(any());
        verifyNoInteractions(qualityGate);
    }
}
