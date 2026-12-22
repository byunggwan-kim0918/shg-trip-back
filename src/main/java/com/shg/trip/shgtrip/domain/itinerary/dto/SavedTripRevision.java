package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** 소유자가 상담을 시작한 시점의 일정과 직접 편집한 선택. 실제 예약의 생명주기와 독립적이다. */
public record SavedTripRevision(long itineraryId, int version, List<Visit> visits, Map<Long, String> excluded) {
    public record Visit(LocalDate date, long placeId, String name, String start, boolean keep) {}

    /** 상담에서 철회한 필수 방문을 과거의 직접 편집으로 다시 강제하지 않는다. */
    public SavedTripRevision release(java.util.Set<Long> ids) {
        if (ids.isEmpty()) return this;
        var remaining = visits.stream().map(v -> v.keep() && ids.contains(v.placeId())
                ? new Visit(v.date(), v.placeId(), v.name(), v.start(), false) : v).toList();
        return new SavedTripRevision(itineraryId, version, remaining, excluded);
    }

    public String summary() {
        StringBuilder text = new StringBuilder();
        visits.forEach(v -> text.append(v.date()).append(' ').append(v.start()).append(' ').append(v.name())
                .append(v.keep() ? " (직접 선택)" : "").append('\n'));
        if (!excluded.isEmpty()) text.append("직접 제외한 장소: ").append(String.join(", ", excluded.values()));
        return text.toString();
    }

    /** 직접 배치한 방문은 같은 날짜 안에서 사용자가 정한 상대 순서를 유지한다. */
    public boolean preservesChoices(Itinerary proposal) {
        var byDate = proposal.getSteps().stream().filter(s -> s.getPlace() != null)
                .sorted(Comparator.comparingInt(ItineraryStep::getStepOrder))
                .collect(Collectors.groupingBy(s -> proposal.getStartDate().plusDays(s.getDayNumber() - 1L),
                        Collectors.mapping(s -> Objects.requireNonNullElse(s.getPlace().samePlaceRepresentativeId(),
                                s.getPlace().getId()), Collectors.toList())));
        if (byDate.values().stream().flatMap(List::stream).anyMatch(excluded::containsKey)) return false;
        var required = visits.stream().filter(Visit::keep).collect(Collectors.groupingBy(Visit::date,
                Collectors.mapping(Visit::placeId, Collectors.toList())));
        return required.entrySet().stream().allMatch(entry -> containsInOrder(
                byDate.getOrDefault(entry.getKey(), List.of()), entry.getValue()));
    }

    private static boolean containsInOrder(List<Long> actual, List<Long> required) {
        int next = 0;
        for (Long id : actual) {
            if (next < required.size() && id.equals(required.get(next))) next++;
        }
        return next == required.size();
    }
}
