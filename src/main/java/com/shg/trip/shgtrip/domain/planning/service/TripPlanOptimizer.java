package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.CostBasis;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.shg.trip.shgtrip.domain.planning.service.CandidateGeo.coordsOf;

/** 인접 날짜의 배치안을 견준다. 실제 경로 검증을 통과한 안만 현재 일정에 반영한다. */
@Slf4j
final class TripPlanOptimizer {
    private static final int MIN_TRAVEL_GAIN = 10;
    private static final BigDecimal MIN_BUDGET_GAIN = BigDecimal.valueOf(1_000);

    private record Proposal(String reason, double priority, Map<Integer, List<DayBuilder.Stop>> days,
                            Map<Integer, DayBuilder.Frame> frames, Map<Long, Long> replacements) {}

    private TripPlanOptimizer() {}

    static TripPlanner.Built improve(TripPlanner.Built initial, DraftItineraryPlanner planner, TripSearchLimits limits,
                                     Function<DraftItineraryPlanner.Result, TripPlanner.Built> evaluate) {
        if (initial.result().frames().isEmpty()) return initial;
        long started = System.nanoTime();
        long deadline = started + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(limits.screenMillis());
        TripPlanner.Built best = initial;
        int screened = 0;
        int routed = 0;
        int accepted = 0;
        String end = "round-limit";
        for (int round = 0; round < limits.rounds(); round++) {
            TripPlanner.Built anchor = best;
            Quality before = quality(anchor);
            var candidates = new ArrayList<>(proposals(anchor, before.excess().signum() > 0));
            candidates.sort(Comparator.comparingDouble(Proposal::priority).reversed());
            for (Proposal proposal : candidates) {
                if (Thread.currentThread().isInterrupted() || screened >= limits.screened()
                        || System.nanoTime() >= deadline || routed >= limits.routed()) break;
                screened++;
                var screen = evaluate.apply(planner.rebuildWindow(anchor.result(), proposal.days(), proposal.frames(), false));
                String rejected = rejectionReason(anchor, before, screen, quality(screen), proposal, false);
                if (rejected != null) {
                    log.debug("다일 탐색 추정 탈락 {} ({})", proposal.reason(), rejected);
                    continue;
                }
                TripPlanner.Built verified = screen;
                if (anchor.result().routes() != null && anchor.result().routes().enabled()) {
                    routed++;
                    long routingStart = System.nanoTime();
                    verified = evaluate.apply(planner.rebuildWindow(anchor.result(), proposal.days(), proposal.frames(), true));
                    deadline += System.nanoTime() - routingStart;
                }
                Quality after = quality(verified);
                rejected = rejectionReason(anchor, before, verified, after, proposal, true);
                if (rejected != null) {
                    log.debug("다일 탐색 검증 탈락 {} ({})", proposal.reason(), rejected);
                    continue;
                }
                best = annotate(verified, proposal, before, after);
                accepted++;
                break;
            }
            if (best == anchor) {
                end = Thread.currentThread().isInterrupted() ? "interrupted"
                        : routed >= limits.routed() ? "route-limit"
                        : screened >= limits.screened() || System.nanoTime() >= deadline ? "screen-limit" : "no-improvement";
                break;
            }
        }
        log.info("다일 탐색 후보 {}건, 경로 검증 {}건, 채택 {}건, 종료 {}, {}ms", screened, routed, accepted,
                end, (System.nanoTime() - started) / 1_000_000);
        return best;
    }

    private static List<Proposal> proposals(TripPlanner.Built plan, boolean overBudget) {
        var result = plan.result();
        List<List<DayBuilder.Stop>> days = result.placed().stream()
                .map(day -> day.stream().map(DraftItineraryPlanner.Placed::stop).toList()).toList();
        List<Proposal> out = new ArrayList<>();
        Set<Long> used = visitIds(result);
        for (int day = 0; day < days.size(); day++) {
            List<DayBuilder.Stop> stops = days.get(day);
            if (day + 1 < days.size()) adjacent(out, days, result.frames(), day);
            if (stops.size() > 2) {
                out.add(new Proposal((day + 1) + "일차 순서 조정", 0.5, Map.of(day, stops), Map.of(), Map.of()));
            }
            exchangeMeals(out, plan, day, stops);
            replacements(out, plan, day, stops, used, overBudget);
            addTransitAlternative(out, plan, day, stops, overBudget);
        }
        for (var missing : result.omissions()) {
            if (missing.stop() == null || missing.stop().reservation() != null
                    || used.contains(missing.place().placeId())) continue;
            if (missing.stop().meal()) {
                recoverRequestedMeal(out, plan, days, missing);
                continue;
            }
            int source = missing.day() - 1;
            for (int target = Math.max(0, source - 1); target <= Math.min(days.size() - 1, source + 1); target++) {
                List<DayBuilder.Stop> restored = append(days.get(target), missing.stop());
                out.add(new Proposal(missing.place().displayName() + " 방문 복구 (" + (target + 1) + "일차)",
                        80, Map.of(target, restored), Map.of(), Map.of()));
                List<DayBuilder.Stop> compact = compactVisit(restored, result.frames().get(target));
                if (!compact.equals(restored)) {
                    out.add(new Proposal(missing.place().displayName() + " 방문 복구와 체류 조정 (" + (target + 1) + "일차)",
                            78, Map.of(target, compact), Map.of(), Map.of()));
                }
            }
        }
        lodging(out, plan, days, overBudget);
        mergeNeighborStays(out, plan, days);
        return out;
    }

    /** 같은 날 두 끼와 방문지는 유지하되, 요청 메뉴를 다른 끼니에도 주문할 수 있으면 왕복 동선을 비교한다. */
    private static void exchangeMeals(List<Proposal> out, TripPlanner.Built plan, int day, List<DayBuilder.Stop> stops) {
        var meals = stops.stream().filter(DayBuilder.Stop::meal).toList();
        if (ExplicitWishScope.foodTour(plan.skeleton().request().input().description())) return;
        if (meals.size() != 2 || meals.stream().anyMatch(m -> m.reservation() != null || m.durationLimit() != null
                || m.requestedMinutes() != null || m.window() != null && m.window().restricted()
                || m.place().userSelected()
                || !m.place().mealEligible() || m.place().intentTime() != null)) return;
        var lunch = meals.getFirst();
        var dinner = meals.getLast();
        if (!"lunch".equals(lunch.slot()) || !"dinner".equals(dinner.slot()) || lunch.protect() == dinner.protect()) return;
        var requested = lunch.protect() ? lunch : dinner;
        var ordinary = lunch.protect() ? dinner : lunch;
        var facts = requested.place().visit();
        if (facts == null || facts.serviceDishes().isEmpty()) return;
        var req = plan.skeleton().request();
        if (req.draft() == null || req.draft().wants() == null
                || plan.skeleton().conditions().wants().stream().anyMatch(w -> WantMatcher.matches(w, ordinary.place()))) return;
        var matching = req.draft().wants().stream().filter(w -> w.food() != null
                && WantMatcher.menuEvidence(w.food(), requested.place()) == WantMatcher.Evidence.CONFIRMED).toList();
        if (matching.size() != 1 || matching.getFirst().time() != null) return;
        var want = matching.getFirst();
        Integer price = facts.dishPrice(ordinary.slot(), want.food(), want.foodAliases());
        if (price == null || facts.dishPrice(requested.slot(), want.food(), want.foodAliases()) == null) return;
        var frame = plan.result().frames().get(day);
        if (DraftItineraryPlanner.closedAtSlot(ordinary.place(), requested.slot(), frame.date())
                || DraftItineraryPlanner.closedAtSlot(requested.place(), ordinary.slot(), frame.date())) return;
        var revised = new ArrayList<>(stops);
        revised.set(stops.indexOf(requested), new DayBuilder.Stop(ordinary.place(), "meal", requested.slot(), List.of()));
        revised.set(stops.indexOf(ordinary), new DayBuilder.Stop(requested.place().withVisit(facts.forMeal(price)),
                "meal", ordinary.slot(), List.of(), true));
        out.add(new Proposal((day + 1) + "일차 요청 메뉴를 제공하는 점심·저녁 동선 교환", 75,
                Map.of(day, revised), Map.of(), Map.of()));
    }

    private static void recoverRequestedMeal(List<Proposal> out, TripPlanner.Built plan,
                                             List<List<DayBuilder.Stop>> days, DraftItineraryPlanner.Omission missing) {
        var request = plan.skeleton().conditions().wants();
        boolean actuallyMissing = plan.violations().stream()
                .filter(v -> (v.rule() == ItineraryRules.Rule.WANT_FOOD_MISSING
                        || v.rule() == ItineraryRules.Rule.REQUIRED_FOOD_MISSING) && !v.evidence().isEmpty())
                .anyMatch(v -> request.stream().anyMatch(w -> w.food() != null && w.text().equals(v.evidence().getFirst())
                        && WantMatcher.matches(w, missing.place())));
        if (!actuallyMissing || missing.place().placeId() == null) return;
        int source = missing.day() - 1;
        for (int target = Math.max(0, source - 1); target <= Math.min(days.size() - 1, source + 1); target++) {
            var frame = plan.result().frames().get(target);
            List<DayBuilder.Stop> stops = days.get(target);
            for (int index = 0; index < stops.size(); index++) {
                DayBuilder.Stop current = stops.get(index);
                if (!current.meal() || current.protect() || current.place().userSelected() || current.place().placeId() == null
                        || !Objects.equals(current.slot(), missing.stop().slot())
                        || request.stream().anyMatch(w -> WantMatcher.matches(w, current.place()))) continue;
                var replacement = new DayBuilder.Stop(missing.place(), "meal", current.slot(), List.of(current.place()), true);
                PlaceCandidate before = index > 0 ? stops.get(index - 1).place()
                        : frame.startAt() != null ? frame.startAt() : frame.arrivalHub();
                PlaceCandidate after = index + 1 < stops.size() ? stops.get(index + 1).place() : frame.endAt();
                double detour = pathKm(before, missing.place(), after) - pathKm(before, current.place(), after);
                double priority = 85 - Math.max(-5, Math.min(5, detour));
                out.add(new Proposal((target + 1) + "일차 요청 음식 복구 " + missing.place().displayName(), priority,
                        Map.of(target, replace(stops, current, replacement)), Map.of(),
                        Map.of(current.place().placeId(), missing.place().placeId())));
            }
        }
    }

    private static double pathKm(PlaceCandidate before, PlaceCandidate via, PlaceCandidate after) {
        double[] middle = coordsOf(via);
        if (middle == null) return 0;
        double[] from = coordsOf(before);
        double[] to = coordsOf(after);
        return (from == null ? 0 : GeoUtils.haversine(from, middle))
                + (to == null ? 0 : GeoUtils.haversine(middle, to));
    }

    private static List<DayBuilder.Stop> compactVisit(List<DayBuilder.Stop> stops, DayBuilder.Frame frame) {
        DayBuilder.Stop longest = null;
        int longestMinutes = 74;
        for (DayBuilder.Stop stop : stops) {
            if (!movable(stop) || stop.protect() || stop.meal() || stop.fullVisit()) continue;
            int minutes = DayBuilder.minutesOf(stop, frame.stayFactor());
            if (minutes > longestMinutes) {
                longest = stop;
                longestMinutes = minutes;
            }
        }
        if (longest == null) return stops;
        var compact = new DayBuilder.Stop(longest.place(), longest.kind(), longest.slot(), longest.alternatives(),
                false, longest.plain(), longestMinutes - 15);
        return replace(stops, longest, compact);
    }

    private static void addTransitAlternative(List<Proposal> proposals, TripPlanner.Built plan, int day,
                                              List<DayBuilder.Stop> stops, boolean overBudget) {
        var frame = plan.result().frames().get(day);
        if (!overBudget || !"any".equals(frame.transportPref()) || frame.firstLeg() != null || frame.lastLeg() != null
                || frame.endIsHub() || frame.arrivalHub() != null) return;
        long taxis = plan.result().steps().stream()
                .filter(s -> s.dayNumber() == day + 1 && "TAXI".equals(s.transportationMode())).count();
        if (taxis == 0) return;
        proposals.add(new Proposal((day + 1) + "일차 택시 대신 대중교통", 2 + taxis, Map.of(day, stops),
                Map.of(day, frame.withTransportPreference("transit")), Map.of()));
    }

    private static void adjacent(List<Proposal> out, List<List<DayBuilder.Stop>> days, List<DayBuilder.Frame> frames,
                                 int day) {
        List<DayBuilder.Stop> left = days.get(day);
        List<DayBuilder.Stop> right = days.get(day + 1);
        List<Proposal> choices = new ArrayList<>();
        for (DayBuilder.Stop a : left) {
            if (!movable(a)) continue;
            move(choices, day, day + 1, a, left, right, frames);
            for (DayBuilder.Stop b : right) {
                if (!movable(b)) continue;
                double gain = affinity(a, left, frames.get(day), a) + affinity(b, right, frames.get(day + 1), b)
                        - affinity(a, right, frames.get(day + 1), b) - affinity(b, left, frames.get(day), a);
                if (gain < 1) continue;
                choices.add(new Proposal((day + 1) + "·" + (day + 2) + "일차 방문 교환", gain,
                        Map.of(day, replace(left, a, b), day + 1, replace(right, b, a)), Map.of(), Map.of()));
            }
        }
        for (DayBuilder.Stop b : right) {
            if (movable(b)) move(choices, day + 1, day, b, right, left, frames);
        }
        choices.stream().sorted(Comparator.comparingDouble(Proposal::priority).reversed()).limit(3).forEach(out::add);
    }

    private static void move(List<Proposal> out, int source, int target, DayBuilder.Stop stop,
                             List<DayBuilder.Stop> from, List<DayBuilder.Stop> to, List<DayBuilder.Frame> frames) {
        if (from.stream().filter(TripPlanOptimizer::visit).count() <= 1) return;
        double gain = affinity(stop, from, frames.get(source), stop) - affinity(stop, to, frames.get(target), null);
        if (gain < 1) return;
        out.add(new Proposal(stop.place().displayName() + " " + (target + 1) + "일차 이동", gain,
                Map.of(source, from.stream().filter(s -> s != stop).toList(), target, append(to, stop)),
                Map.of(), Map.of()));
    }

    /** 후보 우선순위용 직선거리. 채택 판정에서는 재조립한 이동시간을 쓴다. */
    private static double affinity(DayBuilder.Stop stop, List<DayBuilder.Stop> day, DayBuilder.Frame frame,
                                   DayBuilder.Stop ignored) {
        double[] from = coordsOf(stop.place());
        if (from == null) return 10_000;
        return java.util.stream.Stream.concat(day.stream().filter(s -> s != ignored && visit(s)).map(DayBuilder.Stop::place),
                        java.util.stream.Stream.of(frame.arrivalHub(), frame.startAt(), frame.endAt()))
                .filter(Objects::nonNull).map(CandidateGeo::coordsOf).filter(Objects::nonNull)
                .mapToDouble(to -> GeoUtils.haversine(from, to)).min().orElse(10_000);
    }

    private static boolean visit(DayBuilder.Stop stop) {
        return CandidatePolicy.roleOf(stop.place()).isVisit();
    }

    private static boolean movable(DayBuilder.Stop stop) {
        if (stop.reservation() != null || stop.requestedMinutes() != null) return false;
        return visit(stop) && !stop.protect() && !stop.place().userSelected() && !stop.place().intentProtected()
                && !stop.sunrise() && !stop.evening();
    }

    private static void replacements(List<Proposal> out, TripPlanner.Built plan, int day, List<DayBuilder.Stop> stops,
                                     Set<Long> used, boolean overBudget) {
        var frame = plan.result().frames().get(day);
        for (DayBuilder.Stop stop : stops) {
            if (stop.place().placeId() == null || stop.protect() || stop.place().userSelected()
                    || stop.reservation() != null || stop.place().intentProtected()
                    || stop.meal() && ExplicitWishScope.foodTour(plan.skeleton().request().input().description())
                    || plan.skeleton().conditions().wants().stream().anyMatch(w -> WantMatcher.matches(w, stop.place()))) continue;
            var choices = new ArrayList<>(stop.alternatives());
            if (visit(stop)) frame.spares().stream().map(DayBuilder.Stop::place).forEach(choices::add);
            choices.stream().filter(p -> p.placeId() != null && !used.contains(p.placeId()))
                    .filter(p -> comparable(stop, p)).distinct().limit(2).forEach(place -> {
                        DayBuilder.Stop replacement = new DayBuilder.Stop(place, stop.kind(), stop.slot(), List.of(stop.place()));
                        double gain;
                        if (stop.meal()) {
                            if (DraftItineraryPlanner.closedAtSlot(place, stop.slot(), frame.date())) return;
                            int i = stops.indexOf(stop);
                            var from = i == 0 ? (frame.startAt() != null ? frame.startAt() : frame.arrivalHub())
                                    : stops.get(i - 1).place();
                            var to = i + 1 < stops.size() ? stops.get(i + 1).place() : frame.endAt();
                            int saved = mealTravel(frame, from, stop.place(), to) - mealTravel(frame, from, place, to);
                            if (!overBudget && saved < MIN_TRAVEL_GAIN) return;
                            gain = Math.min(60, saved);
                        } else {
                            gain = affinity(stop, stops, frame, stop) - affinity(replacement, stops, frame, stop);
                        }
                        if (gain < 1 && !overBudget) return;
                        out.add(new Proposal(stop.place().displayName() + " → " + place.displayName(), gain,
                                Map.of(day, replace(stops, stop, replacement)), Map.of(), Map.of(stop.place().placeId(), place.placeId())));
                    });
        }
    }

    private static int mealTravel(DayBuilder.Frame frame, PlaceCandidate from, PlaceCandidate meal, PlaceCandidate to) {
        var inbound = from == null ? null : frame.leg(from, meal);
        var outbound = to == null ? null : frame.leg(meal, to);
        return (inbound == null ? 0 : inbound.durationMin()) + (outbound == null ? 0 : outbound.durationMin());
    }

    private static boolean comparable(DayBuilder.Stop stop, PlaceCandidate alternative) {
        PlaceCandidate before = stop.place();
        if (stop.meal()) {
            String cuisine = CandidatePolicy.cuisineOf(before);
            return alternative.mealEligible() && cuisine != null
                    && cuisine.equals(CandidatePolicy.cuisineOf(alternative));
        }
        if (stop.sunrise() || stop.evening()) return false;
        String subtype = CandidateTraits.subTypeOf(before);
        return subtype != null && subtype.equals(CandidateTraits.subTypeOf(alternative))
                && CandidatePolicy.roleOf(before) == CandidatePolicy.roleOf(alternative)
                && PlaceProminence.of(alternative) + 0.03 >= PlaceProminence.of(before);
    }

    private static void lodging(List<Proposal> out, TripPlanner.Built plan, List<List<DayBuilder.Stop>> days,
                                boolean overBudget) {
        var result = plan.result();
        var req = plan.skeleton().request();
        CandidateLookup lookup = new CandidateLookup(result.candidates());
        for (int i = 0; i + 1 < result.frames().size(); i++) {
            var frame = result.frames().get(i);
            PlaceCandidate stay = frame.endAt();
            if (frame.endIsHub() || stay == null || stay.placeId() == null || stay.userSelected()
                    || req.bookedLodging() != null && Objects.equals(stay.placeId(), req.bookedLodging().placeId())) continue;
            int from = i;
            while (i + 2 < result.frames().size() && sameStay(stay, result.frames().get(i + 1))) i++;
            int to = i;
            if (java.util.stream.IntStream.rangeClosed(from + 1, to + 1)
                    .anyMatch(n -> result.frames().get(n - 1).checkIn() != null
                            || req.lodgingNeeds().containsKey(n) && req.lodgingNeeds().get(n).hard())) continue;
            int access = DraftItineraryPlanner.accessMinutes(stay, stay.placeId(), result.steps(), result.frames(),
                    lookup::byId, from + 1, to + 1);
            result.steps().stream().filter(s -> s.dayNumber() == from + 1 && s.place() != null
                            && Objects.equals(s.place().placeId(), stay.placeId()) && s.alternatives() != null)
                    .flatMap(s -> s.alternatives().stream()).map(a -> lookup.byId(a.placeId())).filter(Objects::nonNull)
                    .filter(p -> Objects.equals(stay.region(), p.region()) && CandidatePolicy.roleOf(p) == CandidatePolicy.Role.LODGING)
                    .distinct().limit(2).forEach(p -> {
                        int alternative = DraftItineraryPlanner.accessMinutes(p, stay.placeId(), result.steps(),
                                result.frames(), lookup::byId, from + 1, to + 1);
                        if (alternative == Integer.MAX_VALUE || !overBudget && alternative >= access) return;
                        Map<Integer, DayBuilder.Frame> anchors = new HashMap<>();
                        Map<Integer, List<DayBuilder.Stop>> changed = new HashMap<>();
                        for (int d = from; d <= to + 1; d++) {
                            var old = result.frames().get(d);
                            PlaceCandidate start = d > from ? p : old.startAt();
                            PlaceCandidate end = d <= to ? p : old.endAt();
                            anchors.put(d, old.withLodging(start, end));
                            changed.put(d, days.get(d));
                        }
                        out.add(new Proposal("연박 숙소 " + stay.displayName() + " → " + p.displayName(),
                                access - alternative, changed, anchors, breakReplacement(days, from, to, stay, p)));
                    });
        }
    }

    private static Map<Long, Long> breakReplacement(List<List<DayBuilder.Stop>> days, int from, int to,
                                                     PlaceCandidate stay, PlaceCandidate next) {
        return days.subList(from, to + 1).stream().flatMap(List::stream).anyMatch(DayBuilder.Stop::hotelBreak)
                ? Map.of(stay.placeId(), next.placeId()) : Map.of();
    }

    private static boolean sameStay(PlaceCandidate stay, DayBuilder.Frame frame) {
        return !frame.endIsHub() && frame.endAt() != null && Objects.equals(stay.placeId(), frame.endAt().placeId());
    }

    private static List<DayBuilder.Stop> append(List<DayBuilder.Stop> stops, DayBuilder.Stop stop) {
        List<DayBuilder.Stop> copy = new ArrayList<>(stops);
        copy.add(stop);
        return copy;
    }

    private static List<DayBuilder.Stop> replace(List<DayBuilder.Stop> stops, DayBuilder.Stop old, DayBuilder.Stop next) {
        return stops.stream().map(s -> s == old ? next : s).toList();
    }

    private static void mergeNeighborStays(List<Proposal> out, TripPlanner.Built plan,
                                           List<List<DayBuilder.Stop>> days) {
        var frames = plan.result().frames();
        var request = plan.skeleton().request();
        for (int i = 0; i + 2 < frames.size(); i++) {
            var night = frames.get(i);
            var following = frames.get(i + 1);
            PlaceCandidate stay = night.endAt();
            PlaceCandidate next = following.endAt();
            if (stay == null || next == null || night.endIsHub() || following.endIsHub()
                    || stay.region() == null || !Objects.equals(stay.region(), next.region())
                    || !Objects.equals(stay.country(), next.country()) || sameStay(stay, following)
                    || night.lastLeg() != null || following.firstLeg() != null) continue;
            // 연박 중 마지막 밤만 옮기면 짐을 싸는 날짜만 달라진다. 양쪽 묶음 전체를 각각 비교한다.
            int from = i;
            int to = i + 1;
            while (from > 0 && sameStay(stay, frames.get(from - 1))) from--;
            while (to + 2 < frames.size() && sameStay(next, frames.get(to + 1))) to++;
            mergeStay(out, request, days, frames, from, i, next, i + 2);
            mergeStay(out, request, days, frames, i + 1, to, stay, i + 1);
        }
    }

    private static void mergeStay(List<Proposal> out, DraftItineraryPlanner.Request request,
                                  List<List<DayBuilder.Stop>> days, List<DayBuilder.Frame> frames,
                                  int first, int last, PlaceCandidate next, int adjacentNight) {
        var stay = frames.get(first).endAt();
        if (stay.userSelected() || next.userSelected() || stay.placeId() == null || next.placeId() == null
                || request.bookedLodging() != null) return;
        var anchors = new HashMap<Integer, DayBuilder.Frame>();
        var changed = new HashMap<Integer, List<DayBuilder.Stop>>();
        for (int i = first; i <= last + 1; i++) {
            var f = frames.get(i);
            if (i <= last && (f.checkIn() != null || request.lodgingNeeds().containsKey(i + 1)
                    || !Objects.equals(request.layout().nights().get(i + 1), request.layout().nights().get(adjacentNight))
                    || DayTiming.unavailable(next, f.date(), false) != null)) return;
            anchors.put(i, f.withLodging(i == first ? f.startAt() : next, i > last ? f.endAt() : next));
            changed.put(i, days.get(i));
        }
        out.add(new Proposal((first + 1) + "일차부터 인접 숙소와 연박", 2.0, changed, anchors,
                breakReplacement(days, first, last, stay, next)));
    }

    private record Quality(Set<ItineraryRules.Violation> hard, Set<String> missedMeals, int minutes,
                           BigDecimal excess, int unknownCosts, int checked, int unreachable,
                           Set<Integer> verifiedAnchors, long severeGaps, long duplicates, int hotelChanges,
                           Integer firstCheckIn) {}

    private static Quality quality(TripPlanner.Built plan) {
        var req = plan.skeleton().request();
        List<StepData> steps = PartyCosts.scale(plan.result().steps(), req.input().partySize());
        BigDecimal known = BigDecimal.ZERO;
        int minutes = 0;
        var first = plan.result().frames().getFirst();
        boolean gentleArrival = req.arrival() != null && ("relaxed".equals(req.input().pace()) || first.slowWalk());
        Integer firstCheckIn = null;
        int unknown = (int) plan.violations().stream()
                .filter(v -> v.rule() == ItineraryRules.Rule.MEAL_VENUE_UNKNOWN).count();
        int checked = 0;
        int unreachable = 0;
        Set<Integer> anchors = new HashSet<>();
        for (var step : steps) {
            known = known.add(Objects.requireNonNullElse(step.estimatedCost(), BigDecimal.ZERO))
                    .add(Objects.requireNonNullElse(step.transportationCost(), BigDecimal.ZERO));
            if (step.costBasis() == CostBasis.UNKNOWN) unknown++;
            if (step.transportationMode() != null && step.transportationCost() == null) unknown++;
            minutes += Objects.requireNonNullElse(step.transportationDuration(), 0);
            if (firstCheckIn == null && gentleArrival && step.dayNumber() == 1 && !first.endIsHub() && first.endAt() != null
                    && step.place() != null && Objects.equals(step.place().placeId(), first.endAt().placeId())) {
                firstCheckIn = ScheduleTimes.toMinutesOrNull(step.startTime());
            }
            TransportRoute route = step.transportationRoute();
            if (route != null && "FOUND".equals(route.status()) && !route.estimated()) {
                checked++;
                if (step.place() != null && Objects.equals(route.toPlaceId(), step.place().placeId())
                        && step.dayNumber() <= plan.result().frames().size()) {
                    var frame = plan.result().frames().get(step.dayNumber() - 1);
                    if (frame.endIsHub() && frame.endAt() != null
                            && Objects.equals(frame.endAt().placeId(), step.place().placeId())) anchors.add(step.dayNumber());
                }
            }
            if (route != null && route.unreachable()) unreachable++;
        }
        for (var charge : AccessFares.forCandidates(steps, plan.result().candidates(), req.input().partySize())) {
            if (charge.fare().totalWon() == null) unknown++;
            else known = known.add(charge.fare().totalWon());
        }
        BigDecimal budget = req.input().budget();
        return new Quality(plan.violations().stream().filter(v -> v.severity() == ItineraryRules.Severity.HARD)
                        .collect(Collectors.toSet()), missedMeals(plan), minutes,
                budget == null ? BigDecimal.ZERO : known.subtract(budget).max(BigDecimal.ZERO), unknown, checked, unreachable,
                anchors, occurrences(plan, ItineraryRules.Rule.LONG_GAP), occurrences(plan, ItineraryRules.Rule.DUPLICATE),
                hotelChanges(plan.result().frames()), firstCheckIn);
    }

    private static int hotelChanges(List<DayBuilder.Frame> frames) {
        int count = 0;
        for (int i = 1; i < frames.size(); i++) {
            var from = frames.get(i - 1);
            var to = frames.get(i);
            if (!from.endIsHub() && from.endAt() != null && !to.endIsHub() && to.endAt() != null
                    && !sameStay(from.endAt(), to)) count++;
        }
        return count;
    }

    private static long occurrences(TripPlanner.Built plan, ItineraryRules.Rule rule) {
        return plan.violations().stream().filter(v -> v.rule() == rule).count();
    }

    /** 조기 종료 때문에 식사가 지표에서 빠져도 원래 배치한 끼니는 보호한다. */
    private static Set<String> missedMeals(TripPlanner.Built plan) {
        return plan.violations().stream()
                .filter(v -> v.rule() == ItineraryRules.Rule.LUNCH_MISSING || v.rule() == ItineraryRules.Rule.DINNER_MISSING)
                .map(v -> v.day() + ":" + v.rule()).collect(Collectors.toSet());
    }

    private static Set<String> mealSlots(DraftItineraryPlanner.Result result) {
        Set<String> meals = new HashSet<>();
        for (int i = 0; i < result.placed().size(); i++) {
            for (var placed : result.placed().get(i)) {
                if (placed.stop().meal()) meals.add(i + ":" + placed.stop().slot());
            }
        }
        return meals;
    }

    private static Set<Long> visitIds(DraftItineraryPlanner.Result result) {
        return result.placed().stream().flatMap(List::stream).map(p -> p.stop().place().placeId()).collect(Collectors.toSet());
    }

    /** 채택할 수 있으면 null, 아니면 첫 탈락 이유를 남긴다. */
    private static String rejectionReason(TripPlanner.Built old, Quality before, TripPlanner.Built candidate,
                                          Quality after, Proposal proposal, boolean verified) {
        Set<Long> keep = visitIds(old.result());
        keep.removeAll(proposal.replacements().keySet());
        Set<Long> actual = visitIds(candidate.result());
        if (!actual.containsAll(keep) || !actual.containsAll(proposal.replacements().values())) return "방문 누락";
        int previousWants = TripPlanner.intentOf(old).wantsMet();
        int actualWants = TripPlanner.intentOf(candidate).wantsMet();
        if (!before.hard().containsAll(after.hard()) || actualWants < previousWants
                || !TripPlanner.preservesExperiences(old, candidate)) return "기존 요청 또는 필수 조건 위반";
        if (!mealSlots(candidate.result()).containsAll(mealSlots(old.result()))
                || !before.missedMeals().containsAll(after.missedMeals())) return "끼니 누락";
        if (after.unreachable() > before.unreachable()) return "갈 수 없는 구간 발생";
        if (after.unknownCosts() > before.unknownCosts() || after.excess().compareTo(before.excess()) > 0) {
            return "미확인 비용 또는 예산 초과 증가";
        }
        if (after.severeGaps() > before.severeGaps() || after.duplicates() > before.duplicates()
                || !keepsDwell(old.result(), candidate.result(), proposal.replacements())) return "큰 공백·반복 또는 체류 부족";
        if (verified && (after.checked() < before.checked()
                || !after.verifiedAnchors().containsAll(before.verifiedAnchors()))) return "실제 경로 확인 감소";

        int gain = before.minutes() - after.minutes();
        if (after.hotelChanges() < before.hotelChanges() && gain < 0
                && !ExplicitWishScope.avoidHotelChange(old.skeleton().request().input().description())) {
            return "연박으로 이동 증가";
        }
        if (after.hotelChanges() > before.hotelChanges() && (gain < 60
                || ExplicitWishScope.avoidHotelChange(old.skeleton().request().input().description()))) {
            return "숙소 이동 부담 증가";
        }
        // 느린 도착일에 선택 관광을 보태면 같은 이동 절약도 늦어진 체크인만큼 가치가 줄어든다.
        int checkInDelay = before.firstCheckIn() == null || after.firstCheckIn() == null ? 0
                : Math.max(0, after.firstCheckIn() - before.firstCheckIn());
        boolean improved = after.hard().size() < before.hard().size() || actualWants > previousWants
                || after.missedMeals().size() < before.missedMeals().size()
                || after.hotelChanges() < before.hotelChanges() && gain >= -15
                || after.severeGaps() < before.severeGaps() && gain >= -15
                || keep.size() < actual.size() && proposal.replacements().isEmpty() && gain >= -15
                || before.excess().subtract(after.excess()).compareTo(MIN_BUDGET_GAIN) >= 0 && gain >= -15
                || gain - checkInDelay >= MIN_TRAVEL_GAIN;
        return improved ? null : "채택할 만큼 개선되지 않음";
    }

    private static boolean keepsDwell(DraftItineraryPlanner.Result before, DraftItineraryPlanner.Result after,
                                      Map<Long, Long> replacements) {
        Map<Long, Integer> byPlace = new HashMap<>();
        after.steps().forEach(s -> {
            if (s.place() != null) byPlace.merge(s.place().placeId(), dwell(s), Integer::sum);
        });
        Map<Long, DayBuilder.Stop> visits = new HashMap<>();
        before.placed().forEach(day -> day.forEach(p -> visits.put(p.stop().place().placeId(), p.stop())));
        for (StepData step : before.steps()) {
            if (step.place() == null) continue;
            Long id = step.place().placeId();
            DayBuilder.Stop visit = visits.get(id);
            if (visit == null) continue;
            int planned = dwell(step);
            int minimum = visit.fullVisit() || visit.meal() ? planned
                    : Math.min(planned, Math.max(45, (int) Math.ceil(planned * 0.8)));
            if (byPlace.getOrDefault(replacements.getOrDefault(id, id), 0) < minimum) return false;
        }
        return true;
    }

    private static int dwell(StepData step) {
        return ScheduleTimes.toMinutesOrZero(step.endTime()) - ScheduleTimes.toMinutesOrZero(step.startTime());
    }

    private static TripPlanner.Built annotate(TripPlanner.Built plan, Proposal proposal, Quality before, Quality after) {
        var old = plan.result();
        List<String> notes = new ArrayList<>(old.notes());
        notes.add("다일 탐색: " + proposal.reason() + ", 이동 " + before.minutes() + "→" + after.minutes()
                + "분, 예산 초과 " + before.excess() + "→" + after.excess() + "원");
        var result = new DraftItineraryPlanner.Result(old.steps(), old.candidates(), List.copyOf(notes), old.frames(),
                old.placed(), old.reasons(), old.omissions(), old.routes());
        return new TripPlanner.Built(plan.skeleton(), result, plan.context(), plan.facts(), plan.violations(),
                plan.dayNotes(), plan.tripNotes());
    }
}
