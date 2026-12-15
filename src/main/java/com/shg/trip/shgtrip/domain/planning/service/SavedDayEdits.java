package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.planning.dto.CostBasis;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 저장된 일정을 고친 뒤 그날을 다시 맞춘다. 생성 때 하루 짓기와 같은 체류·영업시간·비용 판정을 써야 편집한 날과 생성한 날의
 * 시각이 같은 기준이 된다. 저장 엔티티만 바꾸고 판정(안내)은 저장 관문이 다시 한다.
 */
public final class SavedDayEdits {

    /** 문 열기를 기다리는 한도. 더 기다려야 하면 그 시각에 두고 영업시간 위반으로 알린다. */
    static final int MAX_OPENING_WAIT_MINUTES = 120;

    private SavedDayEdits() {
    }

    /** 새로 넣는 장소 스텝의 머무는 시간·1인 비용. 비용 근거가 UNKNOWN이면 won은 null이다. */
    public record NewVisit(int minutes, BigDecimal won, String costBasis) {
    }

    /** 다시 잰 하루. 하루를 넘기거나 출발 허브에 예전보다 늦게 닿으면 그 편집은 받지 않는다. */
    public enum Retimed { OK, PAST_MIDNIGHT, LATE_FOR_DEPARTURE }

    /**
     * 그날 스텝을 순서대로 다시 잰다. 각 스텝은 제 머무는 시간을 들고 가고, 도착은 앞 스텝 끝 + 이동 시간이며, 아직 열지 않은
     * 곳은 여는 시각까지 기다린다. 하루를 넘기거나 출발 허브에 늦으면 시각을 쓰지 않는다. 23:59로 잘라 쓰면 머무는 시간이 줄어든
     * 채 남아 다음 편집이 그 값을 원래 체류로 읽는다.
     *
     * @param daySteps 그날 스텝(순서대로). 이동 시간은 이미 새 순서로 적혀 있어야 한다
     * @param dayStart 그날 첫 스텝 시작 "HH:mm". 편집 전 첫 시작이라 첫 스텝이 바뀌어도 하루 시작은 그대로다
     */
    public static Retimed retime(List<ItineraryStep> daySteps, LocalDate date, String dayStart) {
        return retime(daySteps, date, dayStart, null);
    }

    /** @param hubDeadline 출발 허브 도착 마감(분). 모르면 null이고 생성 때 허브 도착 시각보다 늦지 않아야 한다 */
    public static Retimed retime(List<ItineraryStep> daySteps, LocalDate date, String dayStart, Integer hubDeadline) {
        return retime(daySteps, date, dayStart, hubDeadline, true, List.of(), Map.of(), Map.of());
    }

    public static Retimed retimeBeforeRoute(List<ItineraryStep> daySteps, LocalDate date, String dayStart) {
        return retimeBeforeRoute(daySteps, date, dayStart, List.of());
    }

    public static Retimed retimeBeforeRoute(List<ItineraryStep> daySteps, LocalDate date, String dayStart,
                                            List<VisitReservation> reservations) {
        return retimeBeforeRoute(daySteps, date, dayStart, reservations, Map.of());
    }

    public static Retimed retimeBeforeRoute(List<ItineraryStep> daySteps, LocalDate date, String dayStart,
                                           List<VisitReservation> reservations, Map<Long, VisitFacts> facts) {
        return retimeBeforeRoute(daySteps, date, dayStart, reservations, facts, Map.of());
    }

    /** 한 번 맞춘 시각이 다음 경로 조회의 기준이 되면 같은 편집에서 지연이 누적된다. 편집 전 시각을 사용한다. */
    public static Retimed retimeBeforeRoute(List<ItineraryStep> steps, LocalDate date, String start,
                                            List<VisitReservation> reservations, Map<Long, VisitFacts> facts,
                                            Map<Long, String> originalStarts) {
        return retime(steps, date, start, null, false, reservations, facts, originalStarts);
    }

    private static Retimed retime(List<ItineraryStep> daySteps, LocalDate date, String dayStart, Integer hubDeadline,
                                  boolean verifyDeparture, List<VisitReservation> reservations, Map<Long, VisitFacts> facts,
                                  Map<Long, String> originalStarts) {
        if (daySteps.isEmpty()) return Retimed.OK;
        Integer start = ScheduleTimes.toMinutesOrNull(dayStart);
        if (start == null) return Retimed.OK;
        int[][] times = new int[daySteps.size()][];
        int t = start;
        for (int i = 0; i < daySteps.size(); i++) {
            ItineraryStep step = daySteps.get(i);
            Integer stay = stayOf(step);
            if (stay == null) return Retimed.OK;
            int at = i == 0 ? t : t + (step.getTransportationDuration() == null ? 0 : step.getTransportationDuration());
            // 구간이 짧아져도 기존 저녁·휴식·관람 시작을 당기지 않는다. 도착이 늦으면 남은 여유만 사용한다.
            Integer original = step.getId() == null ? null : ScheduleTimes.toMinutesOrNull(originalStarts.get(step.getId()));
            if (original != null && original > at) {
                Place place = step.getPlace();
                VisitFacts known = place == null || place.getId() == null ? null : facts.get(place.getId());
                at = preferStart(place, known, date, at, stay, original);
            }
            VisitReservation reserved = reservationForRetime(step, daySteps, date, reservations);
            if (reserved != null) {
                at = Math.max(at, reserved.earliestStart().getHour() * 60 + reserved.earliestStart().getMinute());
            }
            if (!isAnchor(step.getPlace()) && step.getPlace() != null) {
                Long id = step.getPlace().getId();
                at = afterOpening(step.getPlace(), date, at, stay, id == null ? null : facts.get(id));
            }
            if (at + stay > ScheduleTuning.END_OF_DAY_MINUTES) return Retimed.PAST_MIDNIGHT;
            if (verifyDeparture && isDepartureHub(step, i == daySteps.size() - 1)
                    && missesDeparture(step, at, hubDeadline, step.getStartTime())) {
                return Retimed.LATE_FOR_DEPARTURE;
            }
            times[i] = new int[]{at, at + stay};
            t = at + stay;
        }
        for (int i = 0; i < daySteps.size(); i++) {
            daySteps.get(i).retime(ScheduleTimes.formatMinutes(times[i][0]), ScheduleTimes.formatMinutes(times[i][1]));
        }
        return Retimed.OK;
    }

    public static VisitReservation reservationOf(ItineraryStep step, LocalDate date,
                                                  List<VisitReservation> reservations) {
        return reservationsAt(step, date, reservations).stream()
                .filter(r -> step.getStartTime() != null
                        && step.getStartTime().compareTo(r.earliestStart().toString()) >= 0
                        && step.getStartTime().compareTo(r.lastStart().toString()) <= 0)
                .findFirst().orElse(null);
    }

    private static VisitReservation reservationForRetime(ItineraryStep step, List<ItineraryStep> daySteps,
                                                         LocalDate date, List<VisitReservation> reservations) {
        List<VisitReservation> options = reservationsAt(step, date, reservations);
        if (options.isEmpty()) return null;
        long visits = daySteps.stream().filter(s -> s.getPlace() != null
                && java.util.Objects.equals(s.getPlace().getId(), step.getPlace().getId())).count();
        if (options.size() == 1 && visits == 1) return options.getFirst();
        return reservationOf(step, date, options);
    }

    private static List<VisitReservation> reservationsAt(ItineraryStep step, LocalDate date,
                                                          List<VisitReservation> reservations) {
        if (step.getPlace() == null || date == null || reservations.isEmpty()) return List.of();
        return reservations.stream()
                .filter(r -> date.equals(r.date()) && r.placeId() != null && r.placeId().equals(step.getPlace().getId()))
                .toList();
    }

    public static boolean lateDeparture(ItineraryStep step, Integer deadline, String originalArrival) {
        return isDepartureHub(step, true) && missesDeparture(step, ScheduleTimes.toMinutesOrZero(step.getStartTime()),
                deadline, originalArrival);
    }

    private static boolean missesDeparture(ItineraryStep step, int arrival, Integer deadline, String originalArrival) {
        if (deadline == null) return originalArrival != null && arrival > ScheduleTimes.toMinutesOrZero(originalArrival);
        TransportRoute route = TransportRoute.fromJson(step.getTransportationRoute());
        return TripHubs.arrivalDelay(arrival, deadline, step.getTransportationDuration(), route) > 0;
    }

    /** "HH:mm"에 분을 더한 시각. 하루를 넘으면 23:59다. */
    public static String plusMinutes(String hhmm, int minutes) {
        Integer at = ScheduleTimes.toMinutesOrNull(hhmm);
        return at == null ? hhmm : ScheduleTimes.formatMinutes(Math.max(0, at + minutes));
    }

    /** 그날 마지막 스텝인 공항·역. 생성 때 출발편 마감에 맞춘 시각이라 그보다 늦게 닿으면 출발편을 놓친다. */
    static boolean isDepartureHub(ItineraryStep step, boolean last) {
        Place p = step.getPlace();
        if (!last || p == null) return false;
        return p.getPlaceRole() != null ? "TRANSIT".equals(p.getPlaceRole())
                : "TRANSIT_HUB".equals(PlaceCategoryConstants.majorCategory(p.getCategory()));
    }

    /** 그날 장소 가운데 하루 안에 오갈 수 있는 곳이 있는지. 없으면 그날 이동을 잴 수 없어 시각이 이동 0분으로 이어진다. */
    public static boolean reachableFrom(List<ItineraryStep> daySteps, Place place) {
        return daySteps.stream().anyMatch(s -> SavedItineraryFacts.legBetween(s.getPlace(), place) != null);
    }

    /** 숙소·공항·역. 체크인·출발 시각에 묶여 있어 편집이 자리를 옮기지 않는다. */
    public static boolean isAnchor(Place place) {
        if (place == null) return false;
        if (place.getPlaceRole() != null) {
            return "LODGING".equals(place.getPlaceRole()) || "TRANSIT".equals(place.getPlaceRole());
        }
        String major = PlaceCategoryConstants.majorCategory(place.getCategory());
        return "LODGING".equals(major) || "TRANSIT_HUB".equals(major);
    }

    public static boolean isLodging(Place place) {
        if (place == null) return false;
        return place.getPlaceRole() != null ? "LODGING".equals(place.getPlaceRole())
                : "LODGING".equals(PlaceCategoryConstants.majorCategory(place.getCategory()));
    }

    /** 일정에 넣을 수 있는 장소. 숙소·이동 허브·방문할 수 없는 행은 장소 추가로 넣지 않는다. */
    public static boolean isVisitable(Place place) {
        if (place == null || isAnchor(place)) return false;
        CandidatePolicy.Role role = CandidatePolicy.roleOf(SavedItineraryFacts.candidate(place));
        return role != CandidatePolicy.Role.NOT_VISITABLE && role != CandidatePolicy.Role.LODGING
                && role != CandidatePolicy.Role.TRANSIT;
    }

    public static NewVisit newVisit(Place place) {
        return newVisit(place, null);
    }

    public static NewVisit newVisit(Place place, com.shg.trip.shgtrip.domain.place.dto.VisitFacts facts) {
        PlaceCandidate c = SavedItineraryFacts.candidate(place).withVisit(facts);
        CandidatePolicy.Role role = CandidatePolicy.roleOf(c);
        int minutes = switch (role) {
            case MEAL -> DayBuilder.MEAL_MINUTES;
            case CAFE -> DayBuilder.CAFE_MINUTES;
            default -> DayTiming.resolveVisitMinutes(c);
        };
        CostEstimator.Estimate cost = CostEstimator.estimate(c);
        CostBasis basis = cost.basis();
        return new NewVisit(minutes, cost.won(), basis == null ? null : basis.name());
    }

    /** 날짜 이동은 순서를 바꾸지만 점심과 저녁을 구분하던 시각은 가능한 한 유지한다. */
    public static String mealStartForMove(ItineraryStep step, VisitFacts facts) {
        Integer start = ScheduleTimes.toMinutesOrNull(step.getStartTime());
        if (start == null || step.getPlace() == null
                || !SavedItineraryFacts.candidate(step.getPlace()).withVisit(facts).mealEligible()) {
            return null;
        }
        return InvariantChecker.inMealWindow(start, ScheduleTuning.LUNCH_START, ScheduleTuning.LUNCH_END)
                || InvariantChecker.inMealWindow(start, ScheduleTuning.DINNER_START, ScheduleTuning.DINNER_END)
                ? step.getStartTime() : null;
    }

    private static int preferStart(Place place, VisitFacts facts, LocalDate date, int arrival, int stay, Integer original) {
        if (original == null || original <= arrival) return arrival;
        if (place != null && date != null && Boolean.FALSE.equals(OpeningCheck.openDuring(place, facts, date,
                ScheduleTimes.formatMinutes(original), ScheduleTimes.formatMinutes(original + stay)))) return arrival;
        return original;
    }

    /** 이동은 후보 위치별로 외부에 묻지 않고 기존 구간 기록과 같은 수단의 추정을 비교한다. */
    public static int bestInsertIndex(List<ItineraryStep> daySteps, Place place) {
        return bestInsertIndex(daySteps, place, newVisit(place).minutes(), null, null, null, List.of());
    }

    public static int bestInsertIndex(List<ItineraryStep> daySteps, Place place, int minutes, String preference,
                                      LocalDate date, VisitFacts facts, List<VisitReservation> reservations) {
        return bestInsertIndex(daySteps, place, minutes, preference, date, facts, reservations, null);
    }

    public static int bestInsertIndex(List<ItineraryStep> daySteps, Place place, int minutes, String preference,
                                      LocalDate date, VisitFacts facts, List<VisitReservation> reservations,
                                      String preferredStart) {
        Integer original = ScheduleTimes.toMinutesOrNull(preferredStart);
        int first = 0;
        while (first + 1 < daySteps.size() && isAnchor(daySteps.get(first).getPlace())) first++;
        int last = daySteps.size();
        while (last > first && isAnchor(daySteps.get(last - 1).getPlace())) last--;
        if (daySteps.isEmpty()) return 0;
        int best = -1;
        int fallback = -1;
        long bestCost = Long.MAX_VALUE;
        for (int at = first; at <= last; at++) {
            ItineraryStep prev = at == 0 ? null : daySteps.get(at - 1);
            ItineraryStep next = at == daySteps.size() ? null : daySteps.get(at);
            var in = prev == null ? null : SavedItineraryFacts.legBetween(prev.getPlace(), place, preference);
            var out = next == null ? null : SavedItineraryFacts.legBetween(place, next.getPlace(), preference);
            if ((prev != null && in == null) || (next != null && out == null)) continue;
            // 추정만으로 모든 자리를 탈락시키지 않는다. 마지막 판정은 편집과 같은 실제 경로와 관문에 맡긴다.
            fallback = at;
            int start = prev == null ? ScheduleTimes.toMinutesOrZero(daySteps.getFirst().getStartTime())
                    : ScheduleTimes.toMinutesOrZero(prev.getEndTime()) + in.durationMin();
            int preferred = preferStart(place, facts, date, start, minutes, original);
            int open = afterOpening(place, date, preferred, minutes, facts);
            if (open + minutes > ScheduleTuning.END_OF_DAY_MINUTES || date != null &&
                    Boolean.FALSE.equals(OpeningCheck.openDuring(place, facts, date, ScheduleTimes.formatMinutes(open),
                            ScheduleTimes.formatMinutes(open + minutes)))) continue;
            int arriving = open + minutes + (out == null ? 0 : out.durationMin());
            // 실측 한 구간을 추정 두 구간에서 빼면 혼잡한 구간이 공짜 우회처럼 보인다.
            var direct = prev == null || next == null ? null
                    : SavedItineraryFacts.legBetween(prev.getPlace(), next.getPlace(), preference);
            int replaced = direct == null ? 0 : direct.durationMin();
            long cost = Math.max(0, (in == null ? 0 : in.durationMin()) + (out == null ? 0 : out.durationMin()) - replaced);
            // 끼니 전의 기존 자유시간을 새 대기로 세면 저녁 방문을 밤 일정 뒤로 밀게 된다.
            cost += original == null ? open - start : Math.abs(open - original);
            for (int j = at; j < daySteps.size(); j++) {
                var step = daySteps.get(j);
                int shift = arriving - ScheduleTimes.toMinutesOrZero(step.getStartTime());
                if (shift <= 0) break;
                var booking = reservationOf(step, date, reservations);
                if (booking != null && arriving > booking.lastStart().toSecondOfDay() / 60
                        || ScheduleTimes.toMinutesOrZero(step.getEndTime()) + shift > ScheduleTuning.END_OF_DAY_MINUTES) {
                    cost = Long.MAX_VALUE;
                    break;
                }
                // 원래 이동조차 불가능했던 옛 구간의 밀림을 새 방문 탓으로 계산하지 않는다.
                if (j != at || prev == null || next.getTransportationDuration() == null
                        || ScheduleTimes.toMinutesOrZero(prev.getEndTime()) + next.getTransportationDuration()
                        <= ScheduleTimes.toMinutesOrZero(next.getStartTime())) cost += shift;
                arriving = ScheduleTimes.toMinutesOrZero(step.getEndTime()) + shift;
                if (j + 1 < daySteps.size()) {
                    Integer leg = daySteps.get(j + 1).getTransportationDuration();
                    arriving += leg == null ? 0 : leg;
                }
            }
            // 같은 부담이면 하루를 늘리지 않는 빈칸, 그중 기존 앞부분을 더 많이 유지하는 자리를 쓴다.
            if (cost != Long.MAX_VALUE && (cost < bestCost || cost == bestCost && next != null)) {
                bestCost = cost;
                best = at;
            }
        }
        return best < 0 ? fallback : best;
    }

    public static int stayMinutes(ItineraryStep step) {
        Integer minutes = stayOf(step);
        return minutes == null ? newVisit(step.getPlace()).minutes() : minutes;
    }

    private static Integer stayOf(ItineraryStep step) {
        Integer s = ScheduleTimes.toMinutesOrNull(step.getStartTime());
        Integer e = ScheduleTimes.toMinutesOrNull(step.getEndTime());
        if (s == null || e == null) return null;
        return Math.max(0, e - s);
    }

    private static int afterOpening(Place place, LocalDate date, int arrive, int stay, VisitFacts facts) {
        if (place == null || date == null) return arrive;
        String hours = DayTiming.openingHoursOn(place.getName(), place.getCategory(), place.getOpeningHours(), facts, date);
        List<int[]> ranges = OpeningHoursText.rangesFor(hours, date.getDayOfWeek());
        if (ranges == null || ranges.isEmpty()) return arrive;
        for (int[] r : ranges) {
            int close = r[1] > r[0] ? r[1] : r[1] + 24 * 60;
            if (close - Math.max(arrive, r[0]) < Math.min(stay, 30)) continue;
            int open = Math.max(arrive, r[0]);
            return open - arrive <= MAX_OPENING_WAIT_MINUTES ? open : arrive;
        }
        return arrive;
    }
}
