package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;

import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.planning.dto.AssemblyItineraryOutput;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.planning.service.EmbeddedMeals;
import com.shg.trip.shgtrip.domain.planning.service.SavedDayEdits;
import com.shg.trip.shgtrip.domain.planning.service.SavedItineraryFacts;

import java.math.BigDecimal;
import java.util.List;

/**
 * @param notes     스텝 이야기. 대안을 고르면 그 대안에 실려 있던 글로 바뀌고, 없으면 null이다
 * @param placeNote 스텝 장소의 한 줄 설명(종류·알려진 정도). 숙소·교통 거점은 null
 * @param travelEstimated 이동 시간이 노선·시간표가 아닌 거리로 추정한 값인지. 경로 근거가 없거나 근거가 추정이면 true,
 *                        이동이 없으면 false
 * @param transportationRoute 이동 구간 근거(수단별 토막·공급자·신뢰도·그래프 판·확인 시각). 거리 추정만 했으면 null
 * @param costBasis 장소 비용 근거(CONFIRMED·ESTIMATED·UNKNOWN). UNKNOWN이면 estimatedCost가 비어 있다. 기록하기 전 일정은 null
 * @param fixed     숙소·공항·역. 편집이 순서를 바꾸거나 다른 날로 옮기지 않는다
 */
public record ItineraryStepResponse(
        Long id,
        Integer stepOrder,
        Integer dayNumber,
        String startTime,
        String endTime,
        PlaceResponse place,
        String transportationMode,
        Integer transportationDuration,
        BigDecimal transportationDistance,
        BigDecimal transportationCost,
        String notes,
        String placeNote,
        String userNotes,
        BigDecimal estimatedCost,
        List<AlternativeOptionResponse> alternatives,
        boolean travelEstimated,
        TransportRoute transportationRoute,
        String costBasis,
        boolean fixed,
        ReservationWindow reservation,
        List<EmbeddedMeals.Break> mealBreaks
) {
    ItineraryStepResponse forSharing() {
        return new ItineraryStepResponse(id, stepOrder, dayNumber, startTime, endTime, place,
                transportationMode, transportationDuration, transportationDistance, transportationCost,
                notes, placeNote, null, estimatedCost, alternatives, travelEstimated, transportationRoute,
                costBasis, fixed, null, mealBreaks);
    }

    public record ReservationWindow(java.time.LocalDate date, java.time.LocalTime earliestStart,
                                    java.time.LocalTime latestStart, Integer durationMinutes) {}

    public static ItineraryStepResponse from(ItineraryStep step) {
        return from(step, java.util.Map.of());
    }

    /** @param facts 장소 id → 웹 사실. 스텝·대안 장소의 사실을 한 번에 읽어 넘긴다 */
    public static ItineraryStepResponse from(ItineraryStep step, java.util.Map<Long, VisitFacts> facts) {
        return from(step, facts, null, List.of());
    }

    public static ItineraryStepResponse from(ItineraryStep step, java.util.Map<Long, VisitFacts> facts,
                                              VisitReservation reservation, List<EmbeddedMeals.Break> mealBreaks) {
        TransportRoute savedRoute = TransportRoute.fromJson(step.getTransportationRoute());
        TransportRoute route = savedRoute == null ? null : savedRoute.forTraveler();
        return new ItineraryStepResponse(
                step.getId(),
                step.getStepOrder(),
                step.getDayNumber(),
                step.getStartTime(),
                step.getEndTime(),
                PlaceResponse.from(step.getPlace(), step.getPlace() == null ? null : facts.get(step.getPlace().getId())),
                step.getTransportationMode(),
                step.getTransportationDuration(),
                step.getTransportationDistance(),
                step.getTransportationCost(),
                // 과거 저장된 설명도 현재 장소의 근거로 확인한다. 사용자 메모는 별도 필드로 보존한다.
                AssemblyItineraryOutput.groundedStory(step.getNotes(),
                        step.getPlace() == null ? null : step.getPlace().getDescription()),
                SavedItineraryFacts.placeNote(step.getPlace()),
                step.getUserNotes(),
                step.getEstimatedCost(),
                reservation != null ? List.of() : step.getAlternatives().stream()
                        .map(alt -> AlternativeOptionResponse.from(alt, step.getPlace(), facts))
                        .toList(),
                step.getTransportationDuration() != null && (route == null || route.estimated()),
                route,
                step.getCostBasis(),
                reservation != null || SavedDayEdits.isAnchor(step.getPlace()),
                reservation == null ? null : new ReservationWindow(reservation.date(), reservation.earliestStart(),
                        reservation.latestStart(), reservation.durationMinutes()),
                mealBreaks
        );
    }
}
