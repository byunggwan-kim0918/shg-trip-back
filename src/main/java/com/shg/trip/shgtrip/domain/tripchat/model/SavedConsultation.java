package com.shg.trip.shgtrip.domain.tripchat.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Intent;
import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 개인 일정에 필요한 확정 조건만 보관한다. 명시적 우선순위의 근거 문구는 유지하고, 이미 폐기한 조건과 전체 대화는 보관하지 않는다. */
public record SavedConsultation(List<DraftEvent> conditions, Map<String, PlaceMatch> matches,
                                Set<String> asked, Set<String> accepted, SavedTripRevision previous,
                                @JsonIgnore Map<String, Intent> confirmedIntents) {
    public SavedConsultation {
        confirmedIntents = confirmedIntents == null ? Map.of() : Map.copyOf(confirmedIntents);
    }

    public SavedConsultation(List<DraftEvent> conditions, Map<String, PlaceMatch> matches,
                             Set<String> asked, Set<String> accepted, SavedTripRevision previous) {
        this(conditions, matches, asked, accepted, previous, Map.of());
    }

    /** 잠근 원본에서 확인한 계약은 현재 생성에만 전달한다. 다음 상담에서 과거 조건을 누적하지 않는다. */
    public SavedConsultation withConfirmed(Map<String, Intent> intents) {
        return new SavedConsultation(conditions, matches, asked, accepted, previous, intents);
    }

    public static SavedConsultation from(Draft draft, ChatState state) {
        List<DraftEvent> kept = new ArrayList<>();
        draft.values().forEach((field, f) -> kept.add(new DraftEvent(f.seq(), field.slot(), field,
                EventOp.SET, f.value(), FieldStatus.KNOWN, f.source(), null, null, null)));
        draft.lists().forEach((field, items) -> items.forEach(i -> kept.add(new DraftEvent(i.seq(), field.slot(),
                field, EventOp.ADD, i.text(), FieldStatus.KNOWN, i.source(), switch (field) {
                    case PRIORITIES -> i.raw();
                    case FOOD_LIKES, NOTES -> i.requiredText();
                    case MUST_VISIT -> ExplicitWishScope.scopedEvidence(i.raw(), i.text());
                    default -> null;
                }, i.date(), i.time(),
                i.latestTime(), i.durationMinutes()))));
        kept.sort(Comparator.comparingLong(DraftEvent::seq));
        long seq = state.getSeq();
        for (var outcome : draft.outcomes().entrySet()) {
            kept.add(DraftEvent.slotOutcome(++seq, outcome.getKey(), outcome.getValue(), null));
        }
        return new SavedConsultation(List.copyOf(kept), Map.copyOf(state.getMatches()),
                Set.copyOf(state.getAskedKeys()), Set.copyOf(state.getAcceptedFeasibilityKeys()), state.getSavedTrip());
    }

    public ChatState resume() {
        ChatState state = new ChatState();
        state.setEvents(new ArrayList<>(conditions));
        state.setSeq(conditions.stream().mapToLong(DraftEvent::seq).max().orElse(0));
        state.setMatches(new LinkedHashMap<>(matches));
        state.setAskedKeys(new LinkedHashSet<>(asked));
        state.setAcceptedFeasibilityKeys(new LinkedHashSet<>(accepted));
        state.setSavedTrip(previous);
        return state;
    }
}
