package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning.DINNER_END;
import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning.DINNER_START;
import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning.LUNCH_END;
import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning.LUNCH_START;

/** Reserves time inside an existing stay or a verified connection. It does not add travel or a visit. */
public final class EmbeddedMeals {
    private static final int MIN_MEAL_MINUTES = 40;
    private static final int MIN_PARK_ACTIVITY_MINUTES = 150;
    private static final int TRANSFER_BUFFER_MINUTES = 20;
    private static final Set<String> STATION_MODES = Set.of(
            "RAIL", "TRAIN", "HIGH_SPEED_RAIL", "EXPRESS_RAIL", "INTERCITY_RAIL", "SUBWAY",
            "COACH", "INTERCITY_BUS", "EXPRESS_BUS");
    private static final Set<String> SCHEDULE_BASES = Set.of("REALTIME", "OFFICIAL_SCHEDULE", "GTFS_SCHEDULE");

    public enum Setting { INSIDE_FACILITY, STATION_TRANSFER }
    public enum Meal { LUNCH, DINNER }

    public record Break(int stepOrder, Meal meal, Setting setting, String startTime, String endTime,
                        String location, String costBasis) {}

    private EmbeddedMeals() {}

    public static List<Break> forTrip(List<StepData> steps, List<PlaceCandidate> candidates, LocalDate firstDate) {
        if (firstDate == null || steps == null || steps.isEmpty()) return List.of();
        CandidateLookup lookup = new CandidateLookup(candidates);
        Map<Integer, List<StepData>> days = steps.stream().sorted(Comparator.comparingInt(StepData::stepOrder))
                .collect(Collectors.groupingBy(StepData::dayNumber, java.util.TreeMap::new, Collectors.toList()));
        return days.entrySet().stream()
                .flatMap(day -> forDay(day.getValue(), lookup, firstDate.plusDays(day.getKey() - 1L)).stream())
                .toList();
    }

    static List<Break> forDay(List<StepData> steps, CandidateLookup lookup, LocalDate date) {
        List<Break> out = new ArrayList<>(2);
        reserve(steps, lookup, date, Meal.LUNCH, LUNCH_START, LUNCH_END, out);
        reserve(steps, lookup, date, Meal.DINNER, DINNER_START, DINNER_END, out);
        return out;
    }

    private static void reserve(List<StepData> steps, CandidateLookup lookup, LocalDate date, Meal meal,
                                int windowStart, int windowEnd, List<Break> out) {
        if (InvariantChecker.hasMealInWindow(steps, windowStart, windowEnd, lookup::isMeal)) return;
        for (StepData step : steps) {
            PlaceCandidate place = lookup.of(step);
            Integer start = ScheduleTimes.toMinutesOrNull(step.startTime());
            Integer end = ScheduleTimes.toMinutesOrNull(step.endTime());
            if (place != null && start != null && end != null && CandidateTraits.isThemePark(place)) {
                long allocated = out.stream().filter(b -> b.stepOrder() == step.stepOrder()).count() * MIN_MEAL_MINUTES;
                if (end - start - allocated >= MIN_PARK_ACTIVITY_MINUTES + MIN_MEAL_MINUTES) {
                    Break inside = fit(step, meal, Setting.INSIDE_FACILITY, place.displayName(),
                            start + 30, end - 30, windowStart, windowEnd);
                    if (inside != null) {
                        out.add(inside);
                        return;
                    }
                }
            }
            Break transfer = transfer(step, date, meal, windowStart, windowEnd);
            if (transfer != null) {
                out.add(transfer);
                return;
            }
        }
    }

    private static Break transfer(StepData step, LocalDate date, Meal meal, int windowStart, int windowEnd) {
        TransportRoute route = step.transportationRoute();
        if (date == null || route == null || route.estimated() || route.unreachable()
                || !"FOUND".equals(route.status()) || route.basis() == null || !SCHEDULE_BASES.contains(route.basis())) return null;
        for (int i = 1; i < route.legs().size(); i++) {
            TransportRoute.Leg inbound = route.legs().get(i - 1);
            TransportRoute.Leg outbound = route.legs().get(i);
            if (!stationLeg(inbound) || !stationLeg(outbound) || inbound.toStopId() == null
                    || !inbound.toStopId().equals(outbound.fromStopId())) continue;
            Integer arrive = minuteOn(inbound.arriveAt(), date);
            Integer depart = minuteOn(outbound.departAt(), date);
            if (arrive == null || depart == null || inbound.to() == null || inbound.to().isBlank()) continue;
            Break mealBreak = fit(step, meal, Setting.STATION_TRANSFER, inbound.to(), arrive + 5,
                    depart - TRANSFER_BUFFER_MINUTES, windowStart, windowEnd);
            if (mealBreak != null) return mealBreak;
        }
        return null;
    }

    private static boolean stationLeg(TransportRoute.Leg leg) {
        return leg.mode() != null && (STATION_MODES.contains(leg.mode())
                || "BUS".equals(leg.mode()) && leg.routeType() != null && leg.routeType() == 200);
    }

    private static Integer minuteOn(String value, LocalDate date) {
        if (value == null) return null;
        try {
            OffsetDateTime time = OffsetDateTime.parse(value);
            if (date.equals(time.toLocalDate())) return time.getHour() * 60 + time.getMinute();
        } catch (java.time.format.DateTimeParseException ignored) {
            // Unusable timetable evidence never creates a meal slot.
        }
        return null;
    }

    private static Break fit(StepData step, Meal meal, Setting setting, String location,
                             int availableFrom, int availableUntil, int windowStart, int windowEnd) {
        int start = Math.max(availableFrom, windowStart);
        if (start + MIN_MEAL_MINUTES > Math.min(availableUntil, windowEnd)) return null;
        return new Break(step.stepOrder(), meal, setting, ScheduleTimes.formatMinutes(start),
                ScheduleTimes.formatMinutes(start + MIN_MEAL_MINUTES), location, "UNKNOWN");
    }
}
