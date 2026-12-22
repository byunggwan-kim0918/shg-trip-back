package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Context;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Rule;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 여행 조건(요구·도시 일수·피할 것·동행·도착과 출발)이 있어야 판정할 수 있는 규칙. 조건을 기록하기 전에 저장한 일정은
 * 이 규칙을 보지 않는다.
 */
final class TripConditionChecks {

    /** 하루 이동(대중교통·도보)이 이보다 길면 걷기 힘든 동행에게는 하루가 이동으로 끝난다. */
    private static final int LOW_MOBILITY_DAILY_TRANSIT = 200;
    private static final int DAILY_TRANSIT = 270;
    /** 도시 안 한 구간이 이보다 길면 일정이 권역을 벗어났다. */
    private static final int LONG_LEG = 75;
    /** 앞 끼니가 끝나고 이보다 빨리 다음 끼니를 시작하면 연달아 먹는 것이다. */
    static final int MEAL_GAP = 80;
    private static final int SUNRISE_SLACK = 20;
    /** 빡빡하게·보통 여행에서 활동 사이가 이보다 비면 하루의 취지가 깨진 것으로 본다. */
    static final int LONG_GAP = 150;
    private static final int STRENUOUS_MINUTES = 90;
    private static final Pattern STRENUOUS = Pattern.compile("Hiking Trail|Mountain|Trail|산$|봉$|오름$|등산");
    /** 출발 허브로 떠나기 전 이보다 짧게 남으면 그날은 관광 없이 떠나는 날이다. */
    private static final int MIN_DEPARTURE_DAY_MINUTES = 120;
    private static final int DAY_START_MINUTES = 9 * 60 + 30;
    private static final int LATE_ARRIVAL_HOUR = 18;

    private TripConditionChecks() {}

    record Visit(StepData step, PlaceCandidate place, int start, int end) {
        CandidatePolicy.Role role() {
            return CandidatePolicy.roleOf(place);
        }

        boolean stayOrHub() {
            return role() == CandidatePolicy.Role.LODGING || role() == CandidatePolicy.Role.TRANSIT;
        }

        boolean meal() {
            return role() == CandidatePolicy.Role.MEAL;
        }

        boolean eatery() {
            CandidatePolicy.Role r = role();
            return r == CandidatePolicy.Role.MEAL || r == CandidatePolicy.Role.CAFE || r == CandidatePolicy.Role.BAR;
        }

        boolean sight() {
            return !stayOrHub() && !eatery();
        }

        String name() {
            return Objects.toString(place.displayName(), "");
        }
    }

    static void check(List<StepData> steps, CandidateLookup lookup, Context ctx,
                      Map<Long, PlaceFactsReader.PlaceFact> facts, List<Violation> out) {
        TripConditions conditions = ctx.conditions();
        Map<Integer, List<Visit>> days = new TreeMap<>();
        for (StepData s : steps) {
            PlaceCandidate c = lookup.byPlaceId(s);
            Integer start = ScheduleTimes.toMinutesOrNull(s.startTime());
            Integer end = ScheduleTimes.toMinutesOrNull(s.endTime());
            if (c == null || start == null || end == null) continue;
            days.computeIfAbsent(s.dayNumber(), k -> new ArrayList<>()).add(new Visit(s, c, start, end));
        }
        if (conditions.confirmation() != null && !conditions.confirmation().preservedBy(conditions.wants())) {
            out.add(new Violation(Rule.REQUIRED_NOT_FOUND, 1, "확정된 방문 조건이 누락되거나 변경됨",
                    List.of("요청한 장소와 방문 조건을 다시 확인해 주세요.")));
        }
        wants(conditions, days, ctx, facts, out);
        cityDays(conditions, days, ctx.cities(), out);
        layout(conditions.layout(), conditions.chosenPlaceIds(), days, out);
        transfers(conditions.layout(), days, ctx.startDate(), out);
        endpoints(conditions, days, ctx.dayCount(), out);
        for (int d = 1; d <= ctx.dayCount(); d++) {
            List<Visit> day = days.getOrDefault(d, List.of());
            boolean first = d == 1;
            boolean last = d == ctx.dayCount();
            boolean lateArrival = first && conditions.arrival() != null
                    && readyAfterArrival(conditions, day) >= LATE_ARRIVAL_HOUR * 60;
            boolean earlyDeparture = last && conditions.departure() != null
                    && usableBeforeDeparture(conditions, day, ctx.country()) < MIN_DEPARTURE_DAY_MINUTES;
            // 관광 없이 허브로 가는 출발일도 허브에 늦게 닿으면 출발편을 놓친다.
            if (last && conditions.departure() != null && !day.isEmpty()) {
                departure(day, d, conditions, ctx, out);
            }
            if (activities(day).isEmpty()) {
                if (!lateArrival && !earlyDeparture) {
                    out.add(new Violation(Rule.DAY_MISSING, d, d + "일차에 일정이 없음"));
                }
                continue;
            }
            mealsBackToBack(day, d, out);
            rentalHandoffs(day, d, out);
            pace(day, d, first, last, conditions, out);
            movement(day, d, conditions, out);
        }
        duplicates(conditions, days, facts, ctx.cities().stream().map(ItineraryRules.City::nameKo).toList(), out);
        avoid(conditions, days, out);
    }

    /**
     * 출발 허브의 수속 시간을 빼고 그날 쓸 수 있는 시간. 짓는 쪽과 같이 허브를 모르면 공항으로 보고, 차로 다니는데
     * 허브 없이 끝나면 차로 돌아가는 날로 본다.
     */
    private static int usableBeforeDeparture(TripConditions conditions, List<Visit> lastDay, String country) {
        Visit end = lastDay.isEmpty() ? null : lastDay.get(lastDay.size() - 1);
        PlaceCandidate hub = hubOrNull(end == null ? null : end.place());
        boolean drivesHome = drivesHome(hub, conditions);
        Integer leg = hub == null ? null : end.step().transportationDuration();
        int deadline = TripHubs.departureDeadline(conditions.departure(), hub, drivesHome, country);
        return (drivesHome ? deadline : TripHubs.latestLeave(deadline, leg)) - DAY_START_MINUTES;
    }

    /**
     * 도착 허브를 나와 다음 곳에 닿는 시각. 공항이 도시에서 먼 날은 착륙 시각만 보면 쓸 시간이 있는 날로 잘못 본다.
     */
    private static int readyAfterArrival(TripConditions conditions, List<Visit> firstDay) {
        int landed = conditions.arrival().getHour() * 60 + conditions.arrival().getMinute();
        if (firstDay.size() < 2 || hubOrNull(firstDay.get(0).place()) == null) return landed;
        Integer leg = firstDay.get(1).step().transportationDuration();
        return Math.max(landed, firstDay.get(0).end() + (leg == null ? 0 : leg));
    }

    private static PlaceCandidate hubOrNull(PlaceCandidate end) {
        return end != null && CandidatePolicy.roleOf(end) == CandidatePolicy.Role.TRANSIT ? end : null;
    }

    private static boolean drivesHome(PlaceCandidate hub, TripConditions conditions) {
        return hub == null && "car".equals(conditions.transport());
    }

    private static List<Visit> activities(List<Visit> day) {
        return day.stream().filter(v -> !v.stayOrHub()).toList();
    }

    /** 저장된 일정에서 다시 지은 장소는 웹 사실이 없다. 짓는 쪽과 같은 메뉴 근거로 요청 음식을 판정한다. */
    private static PlaceCandidate withFacts(PlaceCandidate c, PlaceFactsReader.PlaceFact fact) {
        if (fact == null || c.visit() != null && c.visit() != VisitFacts.NONE) return c;
        return c.withVisit(fact.visit());
    }

    private static void wants(TripConditions conditions, Map<Integer, List<Visit>> days, Context ctx,
                              Map<Long, PlaceFactsReader.PlaceFact> facts, List<Violation> out) {
        LocalDate startDate = ctx.startDate();
        String country = ctx.country();
        PlaceRestrictions restrictions = PlaceRestrictions.of(conditions.avoid());
        for (TripConditions.Want want : conditions.wants()) {
            // 음식 선호보다 회피 조건이 우선한다. 필수 음식까지 겹치면 여행자의 선택이 필요하다.
            if (want.food() != null && restrictions.violatedByDish(want.food()) != null) {
                if (want.required()) {
                    out.add(new Violation(missingRule(want), 0, "요청 음식과 피할 음식이 겹침", List.of(want.text()),
                            "피할 음식을 유지하면서 허용할 대체 메뉴를 선택해 주세요."));
                }
                continue;
            }
            String meal = WantMatcher.genericMeal(want);
            WantMatcher.AreaMeal areaMeal = WantMatcher.areaMeal(want, conditions.layout());
            Set<Long> selected = want.placeIds().isEmpty() ? Set.of() : want.placeIds().stream()
                    .filter(conditions.chosenPlaceIds()::contains).collect(java.util.stream.Collectors.toSet());
            List<Visit> hits = new ArrayList<>();
            boolean roleBasedCafe = WantMatcher.roleBasedCafe(want.text());
            boolean timeOfVisit = meal == null && areaMeal == null && want.food() == null && want.meal() == null;
            var scope = WantMatcher.scopeOf(want, startDate, ctx.dayCount(), timeOfVisit);
            boolean missingEvidence = false;
            boolean unverifiedAtVenue = false;
            for (List<Visit> day : days.values()) {
                for (Visit v : activities(day)) {
                    PlaceFactsReader.PlaceFact fact = facts.get(v.place().placeId());
                    PlaceCandidate place = withFacts(v.place(), fact);
                    if (meal != null) {
                        if (place.mealEligible() && v.end() - v.start() >= DayBuilder.MIN_MEAL_MINUTES
                                && requestedMeal(meal, v.start()) && requestedMeal(want.meal(), v.start())) {
                            hits.add(v);
                        }
                        continue;
                    }
                    if (want.intent() != null && areaMeal == null) {
                        LocalDate visitDate = startDate == null ? null : startDate.plusDays(v.step().dayNumber() - 1L);
                        var evidence = WantMatcher.evidence(want, place, selected, visitDate,
                                conditions.confirmation() == null ? null : conditions.confirmation().partySize(), v.start(), v.end());
                        if (evidence == WantMatcher.Evidence.UNKNOWN) {
                            missingEvidence = true;
                            // 장소와 일시가 맞아도 체험이 취소될 수 있다. 이후 방문까지 없어진 경우와 구분한다.
                            if (want.intent().action() == TripConditions.Intent.Action.EXPERIENCE
                                    && (want.intent().venue() != null || exactWantPlace(want, place))
                                    && scope.includes(v.step().dayNumber(), v.start(), v.end())
                                    && want.intent().permitsDuration(v.end() - v.start())) {
                                unverifiedAtVenue = true;
                            }
                        }
                        if (evidence != WantMatcher.Evidence.CONFIRMED) continue;
                        if (want.intent().after() != null && !follows(want, v, days, conditions)) continue;
                        if (!want.intent().permitsDuration(v.end() - v.start())) continue;
                        if (want.meal() != null && (!place.mealEligible()
                                || v.end() - v.start() < DayBuilder.MIN_MEAL_MINUTES || !requestedMeal(want.meal(), v.start()))) continue;
                        String dish = want.food() != null ? want.food()
                                : want.intent().action() == TripConditions.Intent.Action.UNRESOLVED && v.eatery()
                                ? want.intent().target() : null;
                        if (dish != null && !WantMatcher.confirmsMeal(dish, want.intent().alternatives(),
                                mealPeriod(place, v, startDate), place)) continue;
                        hits.add(v);
                        continue;
                    }
                    // 선택한 장소 ID가 같아도 일반 카페 활동이나 카페 속성의 근거가 되지는 않는다.
                    boolean satisfied = want.exactPlace() || want.food() != null || roleBasedCafe
                            ? WantMatcher.matches(want, place, selected)
                            : !selected.isEmpty() ? place.placeId() != null && selected.contains(place.placeId())
                            : areaMeal != null ? areaMeal.satisfiedBy(place, v.start(), v.end())
                            : WantMatcher.matches(want, place)
                                    || !roleBasedCafe && WantMatcher.partOf(want, fact);
                    if (want.meal() != null && want.exactPlace() && want.food() == null
                            && (!place.mealEligible() || v.end() - v.start() < DayBuilder.MIN_MEAL_MINUTES)) continue;
                    if (satisfied && requestedMeal(want.meal(), v.start()) && (want.food() == null
                            || WantMatcher.servesAt(want.food(), want.foodAliases(), mealPeriod(place, v, startDate), place))) {
                        hits.add(v);
                    }
                }
            }
            if (meal == null && want.food() == null && areaMeal == null && selected.isEmpty()) {
                List<Visit> exactHits = hits.stream().filter(v -> exactWantPlace(want, v.place())).toList();
                if (!exactHits.isEmpty()) hits = exactHits;
            }
            if (missingEvidence && hits.isEmpty() && scope.minimum() > 0 && want.required()) {
                int day = scope.days().size() == 1 ? scope.days().iterator().next() : 0;
                out.add(new Violation(missingRule(want), day > 0 && day <= ctx.dayCount() ? day : 0,
                        "요청한 장소 또는 제공 항목의 근거 부족",
                        unverifiedAtVenue ? List.of(want.text(), "지정 방문의 체험 제공 미확인") : List.of(want.text()),
                        "제공이 확인된 장소를 선택하거나 다른 조건으로 조정해 주세요."));
                continue;
            }
            boolean beforeDark = WantMatcher.endBeforeDark(want.text());
            boolean sunsetView = WantMatcher.atSunset(want.text());
            if (beforeDark || sunsetView) {
                var requested = hits.stream().filter(v -> scope.days().isEmpty()
                        || scope.days().contains(v.step().dayNumber())).toList();
                var daylight = requested.stream()
                        .filter(v -> fitsSunset(v, startDate, country, beforeDark, sunsetView)).toList();
                if (!requested.isEmpty() && (daylight.isEmpty() || beforeDark && daylight.size() != requested.size())) {
                    var missed = requested.stream().filter(v -> !daylight.contains(v)).findFirst().orElseThrow();
                    out.add(new Violation(want.preference() && !beforeDark ? Rule.WANT_NO_SLOT : Rule.WANT_TIME, missed.step().dayNumber(),
                            "현지 일몰에 맞춘 방문을 확인할 수 없음", List.of(want.text())));
                    continue;
                }
                hits = daylight;
            }
            if (want.preference()) {
                hits = hits.stream().filter(v -> timingMet(want, v, ctx)).toList();
            }
            if (scope.restricted()) {
                hits = judgeVisitScope(want, scope, hits, ctx, out);
                if (hits.isEmpty()) continue;
            }
            // 동일 장소를 여러 번 방문하면 시각 조건을 지킨 방문을 찾는다.
            Visit hit = hits.stream().filter(v -> timingMet(want, v, ctx)).findFirst()
                    .orElse(hits.isEmpty() ? null : hits.get(0));
            if (hit == null) {
                String fix = want.food() == null ? "'" + want.text() + "'을(를) 넣을 날짜와 시간대를 정한다"
                        : "이용할 수 있는 식당과 메뉴를 지정하거나 허용할 대체 음식을 선택해 주세요.";
                out.add(new Violation(missingRule(want), 0, "요청한 '" + want.text() + "'이(가) 없음",
                        List.of(want.text()), fix));
                continue;
            }
            LocalDate date = startDate.plusDays(hit.step().dayNumber() - 1);
            if (DayTiming.hoursUnknown(hit.place(), facts.get(hit.place().placeId()), date)) {
                out.add(new Violation(Rule.HOURS_UNKNOWN, hit.step().dayNumber(), hit.name() + " 영업시간 미확인",
                        List.of(want.text(), hit.name())));
            }
            String timing = want.timing();
            if (timing == null || dinnerTiming(want, ctx)) continue;
            if ("morning".equals(timing) || "afternoon".equals(timing)) {
                if (!timingMet(want, hit, ctx)) {
                    out.add(new Violation(Rule.WANT_TIME, hit.step().dayNumber(), "'" + want.text()
                            + "' 요청 시간대와 다른 " + hit.step().startTime() + "에 시작", List.of(want.text()),
                            "요청한 시간대에 방문한다"));
                }
                continue;
            }
            boolean sunriseWant = "sunrise".equals(timing) || want.text().contains("일출");
            if (!sunriseWant && !"evening".equals(timing)) continue;
            double[] at = CandidateGeo.coordsOf(hit.place());
            Integer solar = at == null ? null : sunriseWant
                    ? SolarClock.sunrise(date, at[0], at[1], country) : SolarClock.sunset(date, at[0], at[1], country);
            if (solar == null) {
                out.add(new Violation(Rule.SOLAR_TIME_UNKNOWN, hit.step().dayNumber(),
                        "'" + want.text() + "'의 현지 일출·일몰 시각을 확인하지 못함", List.of(want.text())));
            } else if (sunriseWant && hit.start() > solar + SUNRISE_SLACK) {
                out.add(new Violation(Rule.WANT_TIME, hit.step().dayNumber(),
                        "'" + want.text() + "'을(를) 일출(" + ScheduleTimes.formatMinutes(solar) + ")이 아닌 "
                                + hit.step().startTime() + "에 감", List.of(want.text()),
                        "전날 밤을 그 근처에서 묵고 일출 전에 도착한다"));
            } else if (!sunriseWant && !eveningMet(want, hit, solar)) {
                out.add(new Violation(Rule.WANT_TIME, hit.step().dayNumber(),
                        "'" + want.text() + "'을(를) 해 지기 전 " + hit.step().startTime() + "에 감",
                        List.of(want.text()), "해 진 뒤로 옮긴다"));
            }
        }
    }

    private static boolean follows(TripConditions.Want want, Visit visit, Map<Integer, List<Visit>> days,
                                   TripConditions conditions) {
        String before = want.intent().after();
        for (var prior : conditions.wants()) {
            if (prior.intent() == null || !before.equals(prior.intent().target())) continue;
            for (List<Visit> day : days.values()) for (Visit v : day) {
                if (v.step().dayNumber() > visit.step().dayNumber()
                        || v.step().dayNumber() == visit.step().dayNumber() && v.end() > visit.start()) continue;
                var scope = prior.intent().scope();
                if (scope != null && !scope.includes(v.step().dayNumber(), v.start(), v.end())) continue;
                if (!prior.intent().permitsDuration(v.end() - v.start())) continue;
                if (WantMatcher.matches(prior, v.place())) return true;
            }
        }
        return false;
    }

    private static List<Visit> judgeVisitScope(TripConditions.Want want, TripConditions.VisitScope scope,
                                               List<Visit> hits, Context ctx, List<Violation> out) {
        if (scope.invalidTime() && want.required()) {
            missingScopedVisit(want, 0, out);
            return List.of();
        }
        var timed = hits.stream().filter(v -> scope.includes(v.step().dayNumber(), v.start(), v.end())
                && timingMet(want, v, ctx)).toList();
        if (!scope.days().isEmpty() && !scope.anyDay() || scope.daily()) {
            var requestedDays = scope.days().isEmpty()
                    ? java.util.stream.IntStream.rangeClosed(1, ctx.dayCount()).boxed().toList()
                    : List.copyOf(scope.days());
            for (int day : requestedDays) {
                if (!scope.countMet(visitCount(timed.stream().filter(v -> v.step().dayNumber() == day).toList(), scope))) {
                    missingScopedVisit(want, day >= 1 && day <= ctx.dayCount() ? day : 0, out);
                }
            }
            return timed.stream().filter(v -> requestedDays.contains(v.step().dayNumber())).toList();
        }
        if (scope.countMet(visitCount(timed, scope))) return timed;
        missingScopedVisit(want, 0, out);
        return List.of();
    }

    private static long visitCount(List<Visit> visits, TripConditions.VisitScope scope) {
        if (!scope.distinct()) return visits.size();
        return visits.stream().map(v -> v.place().placeId() == null
                ? v.name() : v.place().placeId().toString()).distinct().count();
    }

    private static void missingScopedVisit(TripConditions.Want want, int day, List<Violation> out) {
        out.add(new Violation(missingRule(want), day, "요청한 '" + want.text() + "'의 방문 조건을 충족하지 못함",
                List.of(want.text()), "요청한 날짜·시각과 방문 횟수를 지키도록 방문을 배치한다"));
    }

    /**
     * 일정에 없는 요구의 규칙. 넣을 수 있었던 요구는 짓는 쪽의 잘못이다. 넣을 수 없던 요구는 여행자가 대화에서 알고도
     * 두기로 했으면 안내한다. 필수 음식·방문을 확인하지 못하면 선택을 다시 받는다.
     */
    private static Rule missingRule(TripConditions.Want want) {
        if (want.accepted()) return Rule.WANT_ACCEPTED_UNMET;
        if (WantMatcher.genericMeal(want) != null) return want.required() ? Rule.REQUIRED_NO_SLOT : Rule.WANT_NO_SLOT;
        if (!want.required() && !want.exactPlace() && want.food() == null && WantMatcher.genericCafe(want.text())) {
            return Rule.WANT_NO_SLOT;
        }
        if (want.preference()) {
            return want.reach() == TripConditions.Reach.NOT_FOUND ? Rule.WANT_NOT_FOUND : Rule.WANT_NO_SLOT;
        }
        if (want.food() != null) return want.required() ? Rule.REQUIRED_FOOD_MISSING : Rule.WANT_FOOD_MISSING;
        return switch (want.reach()) {
            case PLACEABLE -> Rule.WANT_MISSING;
            case NOT_FOUND -> want.required() ? Rule.REQUIRED_NOT_FOUND : Rule.WANT_NOT_FOUND;
            case NO_SLOT -> want.required() ? Rule.REQUIRED_NO_SLOT : Rule.WANT_NO_SLOT;
        };
    }

    // 일반 저녁 식사는 끼니 창으로 판정하며 야경·일몰 요청과 구분한다.
    private static boolean dinnerTiming(TripConditions.Want want, Context ctx) {
        if (!"evening".equals(want.timing())) return false;
        if ("저녁".equals(WantMatcher.genericMeal(want))) return true;
        var regional = WantMatcher.areaMeal(want, ctx.conditions().layout());
        return regional != null && "저녁".equals(regional.period());
    }

    private static boolean requestedMeal(String meal, int start) {
        return switch (meal == null ? "" : meal) {
            case "아침" -> start < ScheduleTuning.LUNCH_START;
            case "점심" -> InvariantChecker.inMealWindow(start, ScheduleTuning.LUNCH_START, ScheduleTuning.LUNCH_END);
            case "저녁" -> InvariantChecker.inMealWindow(start, ScheduleTuning.DINNER_START, ScheduleTuning.DINNER_END);
            default -> true;
        };
    }

    static String mealPeriod(PlaceCandidate place, Visit visit, LocalDate startDate) {
        LocalDate date = startDate == null ? null : startDate.plusDays(visit.step().dayNumber() - 1L);
        var windows = date == null ? null
                : OpeningHoursText.rangesFor(DayTiming.openingHoursOn(place, date), date.getDayOfWeek());
        return DayTiming.mealPeriod(visit.start(), windows);
    }

    private static boolean exactWantPlace(TripConditions.Want want, PlaceCandidate place) {
        if (place.placeId() != null && want.placeIds().contains(place.placeId())) return true;
        Set<String> keys = new HashSet<>();
        keys.add(PlaceNames.bareKey(WantMatcher.withoutTimeWords(want.text())));
        if (want.satisfy() != null) want.satisfy().stream().map(PlaceNames::bareKey).forEach(keys::add);
        want.localNames().stream().map(PlaceNames::bareKey).forEach(keys::add);
        keys.remove("");
        return keys.contains(PlaceNames.bareKey(Objects.toString(place.name(), "")))
                || keys.contains(PlaceNames.bareKey(Objects.toString(place.displayName(), "")));
    }

    private static boolean fitsSunset(Visit visit, LocalDate startDate, String country, boolean beforeDark,
                                      boolean sunsetView) {
        double[] at = CandidateGeo.coordsOf(visit.place());
        if (at == null) return false;
        var date = startDate.plusDays(visit.step().dayNumber() - 1L);
        Integer sunset = SolarClock.sunset(date, at[0], at[1], country);
        return sunset != null && (!beforeDark || visit.end() <= sunset)
                && (!sunsetView || visit.start() <= sunset + ScheduleTuning.SUNSET_WINDOW_MINUTES && visit.end() >= sunset - ScheduleTuning.SUNSET_WINDOW_MINUTES);
    }

    private static boolean timingMet(TripConditions.Want want, Visit v, Context ctx) {
        LocalDate startDate = ctx.startDate();
        String country = ctx.country();
        if (want.timing() == null || dinnerTiming(want, ctx)) return true;
        if ("morning".equals(want.timing())) return v.start() < ScheduleTuning.LOCAL_NOON;
        if ("afternoon".equals(want.timing())) return v.start() >= ScheduleTuning.LOCAL_NOON && v.start() < 18 * 60;
        boolean sunrise = "sunrise".equals(want.timing()) || want.text().contains("일출");
        if (!sunrise && !"evening".equals(want.timing())) return true;
        double[] at = CandidateGeo.coordsOf(v.place());
        if (at == null) return false;
        LocalDate date = startDate.plusDays(v.step().dayNumber() - 1);
        Integer solar = sunrise ? SolarClock.sunrise(date, at[0], at[1], country)
                : SolarClock.sunset(date, at[0], at[1], country);
        return solar != null && (sunrise ? v.start() <= solar + SUNRISE_SLACK : eveningMet(want, v, solar));
    }

    /** 일몰 무렵 방문은 해지기 전부터 가능하다. 야경은 해가 진 뒤에도 실제로 머물러야 한다. */
    private static boolean eveningMet(TripConditions.Want want, Visit visit, int sunset) {
        if (visit.start() < sunset - ScheduleTuning.SUNSET_WINDOW_MINUTES) return false;
        if (WantMatcher.atSunset(want.text())) return true;
        return visit.end() > sunset;
    }

    private static void cityDays(TripConditions conditions, Map<Integer, List<Visit>> days,
                                 List<ItineraryRules.City> cities, List<Violation> out) {
        if (conditions.cityDays() == null || conditions.cityDays().isEmpty()) return;
        if (cities.size() < 2) return;
        Map<String, Integer> actual = new HashMap<>();
        for (List<Visit> day : days.values()) {
            Map<String, Integer> votes = new HashMap<>();
            for (Visit v : activities(day)) {
                double[] at = CandidateGeo.coordsOf(v.place());
                if (at == null) continue;
                ItineraryRules.City near = cities.stream().min(Comparator.comparingDouble(
                        c -> GeoUtils.haversine(at, new double[]{c.lat(), c.lng()}))).orElse(null);
                if (near != null) votes.merge(near.nameKo(), 1, Integer::sum);
            }
            votes.entrySet().stream().max(Map.Entry.comparingByValue())
                    .ifPresent(e -> actual.merge(e.getKey(), 1, Integer::sum));
        }
        for (Map.Entry<String, Integer> want : conditions.cityDays().entrySet()) {
            int got = actual.getOrDefault(want.getKey(), 0);
            if (got < want.getValue()) {
                out.add(new Violation(Rule.CITY_DAYS, 0, want.getKey() + " " + want.getValue() + "일 요청에 실제 " + got
                        + "일", List.of(want.getKey(), String.valueOf(want.getValue()), String.valueOf(got)),
                        "도시 간 이동 날짜와 귀가 시각을 다시 맞춘다"));
            }
        }
    }

    /**
     * 차와 버스·택시를 오가는 곳이 숙소·역·공항이 아니면 차를 빌리거나 둘 곳이 없다. 걷는 구간은 차를 세워 둔 채로 보고,
     * 기차·비행기 구간은 역·공항을 거친다.
     */
    private static void rentalHandoffs(List<Visit> day, int d, List<Violation> out) {
        Boolean driving = null;
        for (int i = 1; i < day.size(); i++) {
            String mode = Objects.toString(day.get(i).step().transportationMode(), "");
            if (mode.isEmpty() || "WALK".equals(mode)) continue;
            if (List.of("TRAIN", "FLIGHT").contains(mode)) {
                driving = null;
                continue;
            }
            // 도시 간 자동차 구간(DRIVE)은 같은 차로 이어 간다.
            boolean car = "CAR".equals(mode) || "DRIVE".equals(mode);
            Visit at = day.get(i - 1);
            if (driving != null && driving != car && !at.stayOrHub()) {
                out.add(new Violation(Rule.RENTAL_HANDOFF, d, d + "일차 " + at.name() + "에서 "
                        + (car ? "차로" : "차에서 " + mode + "로") + " 바꿈", List.of(at.name())));
            }
            driving = car;
        }
    }

    /** 렌터카 지역에서 떠나는 구간이 있는 날. 그날 운전 시간을 대중교통 이동 시간 상한으로 재지 않는다. */
    private static boolean drivesThatDay(List<Visit> day, TripConditions conditions) {
        for (int i = 1; i < day.size(); i++) {
            String mode = conditions.layout().modeAt(CandidateGeo.coordsOf(day.get(i - 1).place()), conditions.transport());
            if ("car".equals(mode)) return true;
        }
        return false;
    }

    private static void layout(TripConditions.Layout layout, Set<Long> chosen, Map<Integer, List<Visit>> days,
                               List<Violation> out) {
        for (TripConditions.Area area : layout.visitAreas()) {
            boolean visited = days.values().stream().flatMap(day -> activities(day).stream())
                    .anyMatch(v -> area.kmTo(CandidateGeo.coordsOf(v.place())) <= area.radiusKm());
            if (!visited) {
                out.add(new Violation(Rule.AREA_MISSING, 0, "들를 지역 '" + area.name() + "'에 일정이 없음",
                        List.of(area.name()), "'" + area.name() + "'에 들를 날을 정한다"));
            }
        }
        layout.nights().forEach((night, area) -> {
            List<Visit> day = days.getOrDefault(night, List.of());
            Visit last = day.isEmpty() ? null : day.get(day.size() - 1);
            if (last == null || last.role() != CandidatePolicy.Role.LODGING) {
                out.add(new Violation(Rule.STAY_MISMATCH, night, night + "일차 밤 예약 또는 숙박 장소 없음",
                        List.of(area.name())));
                return;
            }
            // 예약한 숙소는 여행자가 고른 것이라 숙박 계획과 달라도 따른다.
            if (chosen.contains(last.place().placeId())) return;
            if (!area.coversNight(last.place(), layout.visitAreas()) || !area.coversNight(last.place(), layout.nights().values())) {
                out.add(new Violation(Rule.STAY_MISMATCH, night, night + "일차 밤 숙소 " + last.name() + "이(가) '"
                        + area.name() + "'이 아님", List.of(area.name(), last.name())));
            }
        });
    }

    private static void endpoints(TripConditions conditions, Map<Integer, List<Visit>> days, int dayCount,
                                  List<Violation> out) {
        var ends = conditions.layout().endpoints();
        var first = days.getOrDefault(1, List.of());
        var last = days.getOrDefault(dayCount, List.of());
        if (ends.arrival() != null && (first.isEmpty() || !atEndpoint(first.getFirst(), ends.arrival())
                || conditions.arrival() != null && first.getFirst().start() != conditions.arrival().toSecondOfDay() / 60)) {
            out.add(new Violation(Rule.WANT_MISSING, 1, "요청한 도착 거점 또는 시각이 일정과 다름",
                    List.of("도착 거점 " + ends.arrival().name())));
        }
        if (ends.departure() != null && (last.isEmpty() || !atEndpoint(last.getLast(), ends.departure()))) {
            out.add(new Violation(Rule.WANT_MISSING, dayCount, "요청한 출발 거점이 일정과 다름",
                    List.of("출발 거점 " + ends.departure().name())));
        }
    }

    private static boolean atEndpoint(Visit visit, TripConditions.Endpoint endpoint) {
        return visit.role() == CandidatePolicy.Role.TRANSIT && Objects.equals(visit.place().placeId(), endpoint.placeId());
    }

    private static void transfers(TripConditions.Layout layout, Map<Integer, List<Visit>> days, LocalDate start,
                                  List<Violation> out) {
        for (var transfer : layout.transfers()) {
            boolean found = days.entrySet().stream().anyMatch(day ->
                    (transfer.day() == 0 || transfer.day() == day.getKey())
                            && transferFound(transfer, days.getOrDefault(day.getKey() - 1, List.of()), day.getValue(),
                                    start.plusDays(day.getKey() - 1L)));
            if (!found) {
                out.add(new Violation(Rule.WANT_MISSING, transfer.day(), "요청한 이동 경로의 운행을 확인하지 못함",
                        List.of(transfer.text()), "출발 지역에서 도착 지역으로 이어지는 실제 교통편을 확인한다"));
            }
        }
    }

    private static boolean transferFound(TripConditions.Transfer transfer, List<Visit> previous, List<Visit> visits,
                                         LocalDate date) {
        for (int i = 0; i < visits.size(); i++) {
            Visit from = i > 0 ? visits.get(i - 1) : previous.isEmpty() ? null : previous.getLast();
            if (from == null || (i == 0 && from.role() != CandidatePolicy.Role.LODGING)) continue;
            Visit to = visits.get(i);
            if (!transfer.from().coversPlace(from.place()) || !transfer.to().coversPlace(to.place())) continue;
            // 반경이 겹치는 구간의 같은 지역 내 이동은 요구한 지역 간 이동이 아니다.
            var start = CandidateGeo.coordsOf(from.place());
            var end = CandidateGeo.coordsOf(to.place());
            if (transfer.from().kmTo(start) >= transfer.to().kmTo(start)
                    || transfer.to().kmTo(end) >= transfer.from().kmTo(end)) continue;
            var route = to.step().transportationRoute();
            if (route == null || route.estimated() || route.unreachable() || !departsOn(route.departAt(), date)
                    || !Objects.equals(from.place().placeId(), route.fromPlaceId())
                    || !Objects.equals(to.place().placeId(), route.toPlaceId())) continue;
            if (route.legs().stream().anyMatch(leg -> transfer.rail()
                    ? Set.of("RAIL", "SUBWAY", "TRAM").contains(leg.mode())
                    : Set.of("RAIL", "SUBWAY", "TRAM", "BUS", "FERRY").contains(leg.mode()))) return true;
        }
        return false;
    }

    private static boolean departsOn(String departAt, LocalDate date) {
        try {
            return departAt != null && OffsetDateTime.parse(departAt).toLocalDate().equals(date);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static void mealsBackToBack(List<Visit> day, int d, List<Violation> out) {
        List<Visit> meals = activities(day).stream().filter(Visit::meal).toList();
        for (int i = 1; i < meals.size(); i++) {
            if (meals.get(i).start() - meals.get(i - 1).end() < MEAL_GAP) {
                out.add(new Violation(Rule.MEALS_BACK_TO_BACK, d,
                        d + "일차 " + meals.get(i - 1).name() + " 뒤 바로 " + meals.get(i).name()));
            }
        }
    }

    /**
     * 페이스가 정한 하루 관광 수에 못 미치거나, 여유롭게가 아닌데 활동 사이가 길게 비면 알린다. 도착일·출발일은 반나절이라
     * 관광 수를 세지 않는다.
     */
    private static void pace(List<Visit> day, int d, boolean first, boolean last, TripConditions conditions,
                             List<Violation> out) {
        if (conditions.pace() == null) return;
        List<Visit> acts = activities(day);
        long sights = acts.stream().filter(Visit::sight).count();
        int[] range = ScheduleTuning.sightsPerDay(conditions.pace());
        if (!first && !last && sights < range[0]) {
            out.add(new Violation(Rule.PACE_SHORT, d, d + "일차 관광 " + sights + "곳(페이스 기준 " + range[0] + "~"
                    + range[1] + "곳)", List.of(), "그날 권역의 장소를 더 넣는다"));
        }
        if ("relaxed".equals(conditions.pace())) return;
        if (acts.size() < 2) return;
        // 첫 방문과 마지막 방문 사이의 숙소 휴식이나 환승도 실제로 사용한 시간이다.
        List<Visit> timed = day.subList(day.indexOf(acts.getFirst()), day.lastIndexOf(acts.getLast()) + 1);
        for (int i = 1; i < timed.size(); i++) {
            Integer leg = timed.get(i).step().transportationDuration();
            int gap = timed.get(i).start() - timed.get(i - 1).end() - (leg == null ? 0 : leg);
            if (gap >= LONG_GAP) {
                out.add(new Violation(Rule.LONG_GAP, d, d + "일차 " + timed.get(i - 1).step().endTime() + "~"
                        + timed.get(i).step().startTime() + " " + gap + "분 빔",
                        leg == null ? List.of() : List.of(timed.get(i - 1).step().endTime(),
                                timed.get(i).step().startTime(), String.valueOf(gap)), "이동과 휴식 시간을 확인한다"));
            }
        }
    }

    private static void movement(List<Visit> day, int d, TripConditions conditions, List<Violation> out) {
        int total = 0;
        for (Visit v : day) {
            Integer leg = v.step().transportationDuration();
            String mode = Objects.toString(v.step().transportationMode(), "");
            if (leg == null || List.of("TRAIN", "FLIGHT").contains(mode)) continue;
            total += leg;
            if (leg > LONG_LEG) {
                out.add(new Violation(Rule.LONG_LEG, d, v.name() + "까지 " + mode + " " + leg + "분"));
            }
        }
        boolean transit = !"car".equals(conditions.transport()) && !drivesThatDay(day, conditions);
        int limit = conditions.lowMobility() ? LOW_MOBILITY_DAILY_TRANSIT : DAILY_TRANSIT;
        if (transit && total > limit) {
            out.add(new Violation(Rule.DAILY_TRANSIT, d, d + "일차 이동만 " + total + "분", List.of(),
                    "숙소를 그날 동선 가까이 두거나 권역을 하나로 줄인다"));
        }
        if (conditions.lowMobility()) {
            for (Visit v : activities(day)) {
                if (STRENUOUS.matcher(Objects.toString(v.place().category(), "") + " " + v.name()).find()
                        && v.end() - v.start() >= STRENUOUS_MINUTES) {
                    out.add(new Violation(Rule.STRENUOUS, d, "걷기 힘든 동행에게 " + v.name() + " "
                            + (v.end() - v.start()) + "분"));
                }
            }
        }
    }

    private static void departure(List<Visit> day, int d, TripConditions conditions, ItineraryRules.Context ctx,
                                  List<Violation> out) {
        Visit end = day.get(day.size() - 1);
        // 관광 없이 허브로만 가는 날이 늦으면 숙소에서 바로 가도 닿지 못한 것이라 장소를 고쳐서는 맞출 수 없다.
        Rule rule = activities(day).isEmpty() ? Rule.DEPARTURE_UNREACHABLE : Rule.DEPARTURE_MISSED;
        PlaceCandidate hub = hubOrNull(end.place());
        int deadline = TripHubs.departureDeadline(conditions.departure(), hub, drivesHome(hub, conditions), ctx.country());
        if (TripHubs.isAirport(hub) && ctx.lastDayHubDeadline() != null) {
            deadline = Math.min(deadline, ctx.lastDayHubDeadline());
        }
        // 추정한 허브 구간은 여유를 더한 도착으로 보아 빠듯한 일정을 확정하지 않는다. 시간표로 확인한 구간은 그 시각이다.
        int slack = hub == null ? 0
                : TripHubs.legSlack(end.step().transportationDuration(), end.step().transportationRoute());
        if (hub == null ? end.start() > deadline : TripHubs.arrivalDelay(end.start(), deadline,
                end.step().transportationDuration(), end.step().transportationRoute()) > 0) {
            out.add(new Violation(rule, d, "출발 " + conditions.departure() + "인데 " + end.name()
                    + " " + end.step().startTime() + " 도착(추정 이동 여유 " + slack + "분)", List.of(end.name())));
        }
    }

    private static void duplicates(TripConditions conditions, Map<Integer, List<Visit>> days,
                                   Map<Long, PlaceFactsReader.PlaceFact> facts,
                                   List<String> cityNames, List<Violation> out) {
        Map<String, List<Integer>> seen = new HashMap<>();
        for (Map.Entry<Integer, List<Visit>> e : days.entrySet()) {
            for (Visit v : activities(e.getValue())) {
                if (v.meal() || v.role() == CandidatePolicy.Role.CAFE) continue;
                PlaceFactsReader.PlaceFact f = facts.get(v.place().placeId());
                String name = f != null && f.partOf() != null && !f.partOf().isBlank() ? f.partOf() : v.name();
                String k = DraftPlaceResolver.queryKey(WantMatcher.BRACKETS.matcher(name).replaceAll(" "), cityNames);
                List<Integer> where = seen.computeIfAbsent(k, x -> new ArrayList<>());
                Long id = v.place().placeId();
                boolean requested = !where.isEmpty() && !where.contains(e.getKey()) && id != null
                        && requiredOn(conditions, id, e.getKey())
                        && where.stream().allMatch(day -> requiredOn(conditions, id, day));
                if (!where.isEmpty() && !requested) {
                    out.add(new Violation(Rule.DUPLICATE, e.getKey(),
                            v.name() + "은(는) " + where.get(0) + "일차에 간 곳과 같음", List.of(v.name())));
                }
                where.add(e.getKey());
            }
        }
    }

    private static boolean requiredOn(TripConditions conditions, Long id, int day) {
        return conditions.wants().stream().anyMatch(w -> w.required() && !w.accepted() && w.placeIds().contains(id)
                && w.intent() != null && w.intent().scope() != null && w.intent().scope().requiresDay(day));
    }

    private static void avoid(TripConditions conditions, Map<Integer, List<Visit>> days, List<Violation> out) {
        if (conditions.avoid() == null || conditions.avoid().isEmpty()) return;
        PlaceRestrictions restrictions = PlaceRestrictions.of(conditions.avoid());
        for (Map.Entry<Integer, List<Visit>> e : days.entrySet()) {
            for (Visit v : activities(e.getValue())) {
                // 사용자가 직접 고른 곳은 피할 조건에 걸려도 짓는 쪽(TripExclusions)이 남긴다.
                if (conditions.chosenPlaceIds().contains(v.place().placeId())) continue;
                var why = restrictions.violatedBy(v.place());
                if (why != null) {
                    out.add(new Violation(Rule.AVOID, e.getKey(), v.name() + ": 피할 " + why, List.of(v.name())));
                }
            }
        }
    }
}
