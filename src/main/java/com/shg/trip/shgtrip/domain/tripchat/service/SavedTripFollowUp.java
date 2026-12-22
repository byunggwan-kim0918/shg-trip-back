package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryEditEvent;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.itinerary.repository.GenerationTraceRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryEditEventRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.tripchat.entity.TripChatSession;
import com.shg.trip.shgtrip.domain.tripchat.repository.TripChatSessionRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Intent;
import com.shg.trip.shgtrip.domain.planning.service.QualityGate;
import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
@RequiredArgsConstructor
class SavedTripFollowUp {
    private final ItineraryRepository itineraries;
    private final ItineraryEditEventRepository edits;
    private final GenerationTraceRepository traces;
    private final TripChatSessionRepository sessions;
    private final PlaceRepository places;
    private final QualityGate qualityGate;

    SavedConsultation conditions(Itinerary itinerary) {
        return qualityGate.savedConsultation(itinerary);
    }

    SavedConsultation reuse(long userId, SavedTripRevision revision, SavedConsultation live,
                            LocalDate start, LocalDate end) {
        if (revision == null) return live;
        var original = owned(userId, revision.itineraryId());
        if (original.getVersion() != revision.version()) {
            throw new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT, "원본 일정이 수정됐어요. 최신 일정에서 상담을 다시 열어 주세요.");
        }
        if (!start.equals(original.getStartDate()) || !end.equals(original.getEndDate())) return live;
        var rules = qualityGate.conditionsOf(original);
        if (rules == null || rules.wants() == null) return live;
        var intents = new LinkedHashMap<String, Intent>();
        for (var want : rules.wants()) {
            var intent = want.intent();
            if (intent != null && intent.id() != null && intent.scope() != null && intent.scope().startChoices() != null) {
                intents.put(intent.id(), intent);
            }
        }
        return live.withConfirmed(intents);
    }

    Itinerary owned(long userId, long id) {
        return itineraries.findByIdForUpdate(id).filter(it -> Objects.equals(it.getUserId(), userId))
                .orElseThrow(() -> new BusinessException(ErrorCode.ITINERARY_NOT_FOUND));
    }

    TripChatSession originalChat(Itinerary it) {
        return traces.findByItineraryId(it.getId())
                .flatMap(t -> sessions.findFirstByUserIdAndJobId(it.getUserId(), t.getJobId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT,
                        "원래 상담 조건을 불러올 수 없어요. 저장 일정에서 직접 수정할 수 있어요."));
    }

    SavedTripRevision snapshot(Itinerary it, SavedTripRevision previous) {
        Set<Long> removed = new LinkedHashSet<>();
        Set<Long> selectedSteps = new LinkedHashSet<>();
        Set<Integer> reordered = new LinkedHashSet<>();
        Set<Long> replacements = new LinkedHashSet<>();
        var history = edits.findByItineraryIdAndUserIdOrderById(it.getId(), it.getUserId());
        // 순서를 바꾸지 않은 편집은 이력이 없다. 직전 행을 추측해서 취소하지 않는다.
        Set<Long> undone = new LinkedHashSet<>();
        for (var event : history) {
            if (event.getType() == ItineraryEditEvent.Type.UNDO_STEP && event.getPayload() != null) {
                addId(undone, event.getPayload().get("editId"));
            }
        }
        for (ItineraryEditEvent e : history) {
            if (undone.contains(e.getId())) continue;
            switch (e.getType()) {
                case DELETE_STEP -> addId(removed, e.getPayload().get("placeId"));
                case SELECT_ALTERNATIVE -> {
                    addId(removed, e.getPayload().get("fromPlaceId"));
                    addId(replacements, e.getPayload().get("toPlaceId"));
                    selectedSteps.add(e.getStepId());
                }
                case ADD_STEP, MOVE_STEP -> selectedSteps.add(e.getStepId());
                case REORDER -> reordered.add(e.getDayNumber());
                default -> { }
            }
        }
        if (previous != null) removed.addAll(previous.excluded().keySet());
        var visits = new ArrayList<SavedTripRevision.Visit>();
        var steps = it.getSteps().stream().filter(s -> s.getPlace() != null)
                .sorted(Comparator.comparingInt(ItineraryStep::getDayNumber)
                        .thenComparingInt(ItineraryStep::getStepOrder)).toList();
        for (ItineraryStep step : steps) {
            Place p = step.getPlace();
            long representative = Objects.requireNonNullElse(p.samePlaceRepresentativeId(), p.getId());
            var date = it.getStartDate().plusDays(step.getDayNumber() - 1L);
            boolean chosen = selectedSteps.contains(step.getId()) || reordered.contains(step.getDayNumber())
                    || replacements.contains(p.getId()) || previous != null && previous.visits().stream()
                    .anyMatch(v -> v.keep() && v.date().equals(date) && (representative == v.placeId() || p.getId().equals(v.placeId())));
            visits.add(new SavedTripRevision.Visit(date, representative, display(p), step.getStartTime(), chosen));
            removed.remove(p.getId());
            removed.remove(representative);
        }
        Map<Long, String> excluded = new LinkedHashMap<>();
        if (!removed.isEmpty()) {
            var present = visits.stream().map(SavedTripRevision.Visit::placeId).collect(java.util.stream.Collectors.toSet());
            for (Place p : places.findAllById(removed)) {
                long id = Objects.requireNonNullElse(p.samePlaceRepresentativeId(), p.getId());
                if (present.contains(id)) {
                    removed.remove(p.getId());
                } else {
                    excluded.put(id, display(p));
                    excluded.put(p.getId(), display(p));
                }
            }
            removed.forEach(id -> excluded.putIfAbsent(id, "#" + id));
        }
        return new SavedTripRevision(it.getId(), it.getVersion(), List.copyOf(visits), Map.copyOf(excluded));
    }

    private static void addId(Set<Long> ids, Object value) {
        if (value instanceof Number n) ids.add(n.longValue());
    }

    private static String display(Place p) {
        return p.getNameKo() == null || p.getNameKo().isBlank() ? p.getName() : p.getNameKo();
    }
}
