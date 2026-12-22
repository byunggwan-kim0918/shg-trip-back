package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.TripCities;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Intent;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Intent.Action;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Intent.Origin;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 사용자가 직접 요구한 것에서 먼저 지켜야 할 뼈대를 정한다. 초안이 날짜에 두지 않은 요구를 넣고, 시각이 있는 요구는 전날 밤
 * 숙소 범위를, 도시를 옮기는 날은 옮긴 뒤 그 도시에서 보낼 시간이 남는지를 본다. 모델이 추천한 장소는 다루지 않는다.
 */
@Component
@RequiredArgsConstructor
public class TripSkeletonPlanner {

    /** 첫차 시각 가정. 실제 시각표가 들어오기 전까지 일출 전 이동은 이 시각 이후에만 버스로 본다. */
    static final int FIRST_BUS = 6 * 60;
    /** 일출 전에 걸어서 닿을 거리. 대중교통 여행에서 첫차 전 일출이면 숙소가 이 안에 있어야 한다. */
    static final double SUNRISE_WALK_KM = 1.5;
    static final double SUNRISE_BUS_KM = 10;
    static final double SUNRISE_CAR_KM = 25;
    /** 일출 장소에 미리 닿아 있어야 하는 시간. 입장과 오르막을 걷는 몫이다. */
    static final int SUNRISE_LEAD = 30;
    static final double EVENING_TRANSIT_KM = 6;
    /** 도시 간 이동 뒤 그 도시에서 보낼 시간이 이보다 짧으면 그날을 그 도시의 하루로 볼 수 없다. */
    static final int MIN_CITY_MINUTES = 150;
    private static final int DAY_START = 9 * 60 + 30;
    private static final int DAY_END = 21 * 60;
    /** 출발일에 쓸 시간이 이보다 짧으면 전날 밤을 출발 허브 가까이에 둔다. */
    private static final int SHORT_LAST_DAY = 240;
    private static final double DEPARTURE_LODGING_KM = 8;
    /** 떠나는 날 도시에 묵어 요구 장소 한 곳을 보고 갈 수 있는 최소 시간(관광 한 곳과 그 사이 이동). */
    private static final int MIN_WANT_VISIT_MINUTES = 90;
    /** 숙소 권역 이름으로 찾은 곳이 도시 중심에서 이보다 멀면 다른 곳의 같은 이름이다. */
    private static final double CITY_KM = 30;
    private static final Pattern ALLOCATION_DAYS = Pattern.compile("(\\d{1,4})(?:\\s*-\\s*(\\d{1,4}))?");
    private static final Pattern CITY_DAYS = Pattern.compile("^\\s*(\\d+)\\s*일");
    private static final Pattern LOW_WALKING = Pattern.compile("걷기\\s*(힘들|어려|불편)|다리가\\s*불편|휠체어|거동");

    private final DraftPlaceResolver resolver;
    private final TripHubs hubs;
    private final Destinations destinations;
    private final com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader factsReader;

    /**
     * @param request   요구를 모두 날짜에 둔 초안과 숙소 범위·저녁 도시 이동을 담은 요청
     * @param conflicts 지금 조건으로는 지킬 수 없는 요구와 그 이유. 여행자에게 그대로 보인다
     * @param notes     코드가 고친 내용. 여행자에게 보이지 않는다
     */
    public record Skeleton(DraftItineraryPlanner.Request request, List<String> conflicts, List<String> notes,
                           TripConditions conditions) {
    }

    private DraftItineraryPlanner.UserWant resolveRequiredVisit(DraftItineraryPlanner.UserWant want,
                                                               DraftItineraryPlanner.Request base) {
        if (!want.requiresIdentity() || want.pinned() != null || want.place() == null) return want;
        Place place = resolver.requiredVisit(want.place(), want.dish() == null && want.meal() == null ? "sight" : "meal",
                base.input().regions(), base.cityNames());
        return place == null ? want : want.withPin(PlaceCandidates.of(place, 0));
    }

    /** 초안 분류와 독립된 요구를 먼저 만든다. 모호한 대상은 초안이 임의로 식당이나 명소로 결정할 수 없다. */
    private void recoverConfirmedVisits(DraftItineraryPlanner.Request request,
                                        List<DraftItineraryPlanner.UserWant> authoritative) {
        Map<String, DraftItineraryPlanner.UserWant> resolved = new HashMap<>();
        for (String scope : request.explicitWishLists()) {
            var period = ExplicitWishScope.periodTarget(scope);
            String subject = period == null ? scope : period.target();
            for (String name : ExplicitWishScope.joinedNames(subject)) {
                String text = scope.substring(0, scope.length() - subject.length()) + name;
                if (authoritative.stream().anyMatch(u -> text.equals(u.text()))) continue;
                if (!resolved.containsKey(name)) resolved.put(name, confirmedVisit(name, request, authoritative));
                var visit = resolved.get(name);
                var action = visit == null ? Action.UNRESOLVED : Action.VISIT;
                String venue = visit == null ? null : name;
                var intent = ExplicitWishScope.intent(text, Origin.USER_TEXT, action, name, venue, List.of());
                if (visit != null && visit.text().equals(name)) authoritative.remove(visit);
                authoritative.add(new DraftItineraryPlanner.UserWant(text, name, null,
                        visit == null ? null : visit.pinned(), visit != null && visit.accepted(), visit != null,
                        null, null, intent));
            }
        }
        for (var experience : ExplicitWishScope.experiences(request.input().description())) {
            if (!experience.required()) continue;
            var intent = ExplicitWishScope.experienceIntent(experience);
            var user = new DraftItineraryPlanner.UserWant(experience.text(), experience.venue(), null,
                    null, false, experience.venue() != null, null, null, intent);
            if (user.place() != null) {
                var existing = authoritative.stream().filter(u -> u.pinned() != null && u.dish() == null
                        && PlaceNames.exactKey(user.place()).equals(PlaceNames.exactKey(u.place()))).findFirst();
                if (existing.isPresent()) {
                    authoritative.add(user.withPin(existing.get().pinned()));
                    continue;
                }
            }
            authoritative.add(resolveRequiredVisit(user, request));
        }
    }

    private DraftItineraryPlanner.UserWant confirmedVisit(String name, DraftItineraryPlanner.Request request,
                                                           List<DraftItineraryPlanner.UserWant> authoritative) {
        if (!ExplicitWishScope.canIdentifyVisit(name)) return null;
        String key = PlaceNames.exactKey(name);
        var existing = authoritative.stream().filter(w -> w.dish() == null
                && key.equals(PlaceNames.exactKey(w.place()))).findFirst().orElse(null);
        if (existing != null && existing.pinned() != null) return existing;
        boolean accepted = existing != null && existing.accepted();
        var resolved = resolveRequiredVisit(new DraftItineraryPlanner.UserWant(name, name, null, null,
                accepted, true, null, null), request);
        return resolved.pinned() == null ? null : resolved;
    }

    private static DraftItineraryPlanner.UserWant confirm(DraftItineraryPlanner.UserWant user,
                                                          LocalDate start, int days, Map<String, Intent> saved) {
        Intent intent = user.intent();
        if (intent == null) {
            if (user.dish() == null && !user.requiresIdentity()) return user;
            var source = user.pinned() != null && user.pinned().userSelected() ? Origin.SELECTED_PLACE
                    : user.dish() != null ? Origin.USER_TEXT : Origin.REQUEST_FIELD;
            intent = ExplicitWishScope.intent(user.text(), source, user.dish() != null ? Action.EAT : Action.VISIT,
                    user.dish() != null ? user.dish() : Objects.toString(user.place(), user.text()), user.place(), List.of());
        }
        // 원문·행위·대상·지점이 달라지면 ID도 달라진다. 현재 상담에 없는 요구는 복구하지 않는다.
        var prior = saved.get(intent.id());
        if (prior != null && prior.alternatives().equals(intent.alternatives())) return user.withIntent(prior);
        if (intent.scope() != null) return user;
        return user.withIntent(intent.withScope(WantMatcher.visitScope(user.text(), start, days,
                user.dish() == null && user.meal() == null)));
    }

    public Skeleton build(DraftItineraryPlanner.Request requested) {
        DraftItineraryPlanner.Request base = withNamedDayTrips(requested);
        VectorEnrichedInput input = base.input();
        int dayCount = (int) (input.endDate().toEpochDay() - input.startDate().toEpochDay()) + 1;
        List<String> conflicts = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Map<String, PlaceCandidate> pinned = new HashMap<>(base.pinned());
        Set<String> infeasible = new HashSet<>();
        Map<String, DraftItineraryPlanner.UserWant> userById = new HashMap<>();
        List<DraftItineraryPlanner.UserWant> authoritative = new ArrayList<>();
        for (var want : requested.userWants()) {
            var resolved = resolveRequiredVisit(want, requested);
            List<String> names = resolved.exactPlace() && resolved.pinned() == null && resolved.dish() == null
                    && resolved.time() == null && Objects.equals(resolved.text(), resolved.place())
                    ? ExplicitWishScope.joinedNames(Objects.toString(resolved.place(), "")) : List.of();
            if (names.size() < 2) {
                authoritative.add(resolved);
                continue;
            }
            for (String name : names) {
                authoritative.add(resolveRequiredVisit(new DraftItineraryPlanner.UserWant(name, name, null, null,
                        resolved.accepted(), true, null, null), requested));
            }
        }
        // 식당 메뉴나 활동이 섞인 목록은 기존 판정을 쓰고, 정확히 찾은 장소 목록은 모델의 재진술 없이 복구한다.
        recoverConfirmedVisits(requested, authoritative);
        // 모델의 ID 배정 전에 동일한 단순 방문만 통합하고 각 의도를 한 번 확정한다.
        var distinct = distinctVisits(authoritative);
        distinct.replaceAll(user -> confirm(user, input.startDate(), dayCount, base.confirmedIntents()));
        var confirmation = new TripConditions.Confirmation(input.partySize(), distinct.stream()
                .filter(u -> !u.accepted() && u.intent() != null)
                .map(u -> new TripConditions.Requirement(u.intent(),
                        u.requiresIdentity() && u.pinned() != null ? u.pinned().placeId() : null, u.meal(), u.dish()))
                .distinct().toList());
        DraftPlan visits = mealPreferences(withoutNonVisits(base), input.description());
        DraftPlan withUser = mergeVisits(visits, distinct, pinned, userById, notes);
        Map<String, String> required = new HashMap<>();
        userById.forEach((id, u) -> {
            if (u.dish() == null && u.meal() == null && ExplicitWishScope.periodTarget(u.text()) != null) {
                required.put(id, u.text());
            }
        });
        // 편집한 날짜는 이번 초안의 배치에만 필요하다. 이후 사용자의 재편집까지 막는 조건으로 저장하지 않는다.
        var placement = userById;
        if (!base.keptDays().isEmpty()) {
            placement = new HashMap<>(userById);
            placement.replaceAll((id, user) -> user.withIntent(base.forPlacement(user.intent(), user.pinned())));
        }
        DraftPlan scoped = scopeVisits(withUser, required, placement, input.startDate(), dayCount);
        Map<String, double[]> spots = wantSpots(scoped, pinned, base);
        DraftPlan withMeals = alignRequestedMeals(scoped, placement, input.startDate(), dayCount);
        DraftPlan withWants = withAllWants(withMeals, dayCount, base.cityNames(), notes, spots, dayAreas(base),
                input.regionAllocation(), placement, input.startDate(), layoutConditions(base.layout()));
        DraftPlan directed = alignTransferVisits(withWants, base, pinned, placement, notes);
        Map<String, DraftPlan.Want> preferredTimes = new HashMap<>();
        for (var wish : nz(visits.wants())) {
            var user = userById.get(wish.id());
            if (user != null && user.requiresIdentity() && user.time() == null && user.dish() == null
                    && !user.accepted() && wish.time() != null && ExplicitWishScope.preference(input.description(), wish.text())) {
                preferredTimes.put(wish.id(), wish);
            }
        }
        DraftPlan draft = withTimedWantsOnFeasibleDays(directed, base, dayCount, notes, conflicts, infeasible,
                base.layout().nights().isEmpty() ? Map.of() : spots, preferredTimes);

        Map<Integer, DraftItineraryPlanner.LodgingNeed> needs = new HashMap<>();
        Map<String, DraftPlan.Want> wants = new LinkedHashMap<>();
        for (DraftPlan.Want w : nz(draft.wants())) if (w.id() != null) wants.put(w.id(), w);
        for (DraftPlan.Day day : nz(draft.days())) {
            for (DraftPlan.Item item : nz(day.items())) {
                DraftPlan.Want w = wants.get(item.want());
                if (w != null) timeNeed(base, w, pinned.get(w.id()), day.day(), needs, conflicts, infeasible);
            }
        }
        draft = withPlannedStays(draft, base.layout().nights(), dayCount);
        Set<Integer> transfers = eveningTransfers(base, draft, dayCount, conflicts);
        departureNeed(base, draft, dayCount, needs);
        var choices = visitChoices(base, userById);
        var conditions = conditions(base, wants.values(), base.cityNames(), pinned, userById, infeasible, conflicts,
                required, preferredTimes, choices).withConfirmation(confirmation);
        // 표시 문구가 같은 지점도 초안에서 부여한 방문 ID로 구분한다.
        Map<String, Intent> intents = new HashMap<>();
        placement.forEach((id, user) -> {
            if (!user.accepted() && user.intent() != null) intents.put(id, user.intent());
        });
        return new Skeleton(base.with(draft, pinned, needs, transfers, conditions, choices, intents), conflicts, notes, conditions);
    }

    /**
     * 초안이 장소·요구로 이름을 적은 근교 여행지(다카야마의 시라카와고)를 검색 지역에 더한다. 보강이 도시만 고르면 근교
     * 장소를 찾지 못해 요청이 빠진다. 근교인지는 여행지 목록의 상위 여행지로 판정하고, 묵는 도시는 바꾸지 않는다.
     */
    DraftItineraryPlanner.Request withNamedDayTrips(DraftItineraryPlanner.Request base) {
        if (base.draft() == null) return base;
        Set<String> roots = new HashSet<>();
        base.cities().forEach(c -> roots.add(destinations.rootOf(c.name())));
        List<String> names = new ArrayList<>();
        for (DraftPlan.Want w : nz(base.draft().wants())) names.add(w.place());
        for (DraftPlan.Day day : nz(base.draft().days())) {
            for (DraftPlan.Item item : nz(day.items())) {
                if (!item.placeNamed()) continue;
                names.add(item.name());
                names.add(item.area());
            }
        }
        Set<String> regions = new LinkedHashSet<>(nz(base.input().regions()));
        int before = regions.size();
        for (String name : names) {
            if (name == null || name.isBlank()) continue;
            destinations.resolveArea(name, base.country())
                    .filter(d -> roots.contains(destinations.rootOf(d.name())))
                    .ifPresent(d -> regions.add(d.name()));
        }
        return regions.size() == before ? base : base.withInput(base.input().withRegions(List.copyOf(regions)));
    }

    /**
     * 요청 구조화 필드의 요구를 초안 요구에 맞춘다. 초안이 같은 요구를 적었으면 사용자가 정한 시각과 고른 장소를 붙이고,
     * 적지 않았으면 새 요구로 넣는다. 초안의 요구만 따르면 모델이 빠뜨린 요구는 일정에도 검사에도 없다.
     *
     * @param pinned 요구 id마다 사용자가 고른 장소를 채운다
     * @param userById 요구 id마다 그 요구가 된 사용자 요구를 채운다
     */
    static DraftPlan withUserWants(DraftPlan draft, List<DraftItineraryPlanner.UserWant> userWants,
                                   Map<String, PlaceCandidate> pinned,
                                   Map<String, DraftItineraryPlanner.UserWant> userById, List<String> notes) {
        return mergeVisits(draft, distinctVisits(userWants), pinned, userById, notes);
    }

    private static List<DraftItineraryPlanner.UserWant> distinctVisits(List<DraftItineraryPlanner.UserWant> authoritative) {
        List<DraftItineraryPlanner.UserWant> distinct = new ArrayList<>();
        for (var user : authoritative) {
            if (!coveredByTimedVisit(user, authoritative) && distinct.stream().noneMatch(u -> sameSimpleVisit(u, user))) {
                distinct.add(user);
            }
        }
        return distinct;
    }

    private static DraftPlan mergeVisits(DraftPlan draft, List<DraftItineraryPlanner.UserWant> userWants,
                                         Map<String, PlaceCandidate> pinned,
                                         Map<String, DraftItineraryPlanner.UserWant> userById, List<String> notes) {
        if (userWants.isEmpty()) return draft;
        List<DraftPlan.Want> wants = new ArrayList<>(nz(draft.wants()));
        Set<String> ids = new HashSet<>();
        // 이후 단계도 ID별 한 건만 사용한다. 뒤의 중복 행이 복원한 원문을 덮어쓰지 못하게 한다.
        wants.removeIf(w -> w.id() == null || w.id().isBlank() || !ids.add(w.id()));
        int next = 0;
        for (DraftItineraryPlanner.UserWant u : userWants) {
            int at = sameWant(wants, u, pinned, userById);
            if (at >= 0) {
                DraftPlan.Want w = wants.get(at);
                wants.set(at, userWant(w.id(), u, w));
                if (u.pinned() != null) pinned.put(w.id(), u.pinned());
                userById.put(w.id(), u);
                continue;
            }
            String id;
            do {
                id = "user" + ++next;
            } while (!ids.add(id));
            wants.add(userWant(id, u, null));
            if (u.pinned() != null) pinned.put(id, u.pinned());
            userById.put(id, u);
            notes.add("초안이 빠뜨린 사용자 요청을 복원했습니다.");
        }
        return new DraftPlan(draft.concept(), wants, draft.days());
    }

    private static DraftPlan.Want userWant(String id, DraftItineraryPlanner.UserWant want, DraftPlan.Want draft) {
        if (!want.requiresIdentity() && want.dish() == null) {
            if (want.intent() == null) {
                return new DraftPlan.Want(id, want.time() == null ? "place" : "activity", want.text(),
                        want.place(), null, want.time(), want.place() == null ? List.of() : List.of(want.place()));
            }
            // 분류가 확정되지 않은 대상은 검색에만 초안 힌트를 쓰고, 검증할 대상과 시간은 원문에서 가져온다.
            if (want.intent().action() == Action.UNRESOLVED && draft != null && "food".equals(draft.kind())
                    && PlaceNames.exactKey(want.intent().target()).equals(PlaceNames.exactKey(draft.food()))) {
                return new DraftPlan.Want(id, "food", want.text(), null, want.intent().target(), want.time(),
                        List.of(), List.of(), List.of());
            }
            var targets = want.intent().alternatives().isEmpty() ? List.of(want.intent().target())
                    : want.intent().alternatives();
            return new DraftPlan.Want(id, "activity", want.text(), null, null, want.time(),
                    targets, List.of(), List.of());
        }
        String name = want.requiresIdentity() ? Objects.toString(want.place(), want.text()) : want.place();
        String time = "아침".equals(want.meal()) ? "breakfast" : want.time();
        return new DraftPlan.Want(id, want.dish() == null ? "place" : "food", want.text(), name,
                want.dish(), time, name == null ? List.of() : List.of(name), List.of(),
                want.dish() != null && want.intent() != null ? want.intent().alternatives() : List.of());
    }

    // 같은 대표 장소를 이름만으로 한 번 더 지정해도 날짜가 붙은 방문보다 앞서 채우지 않는다.
    // 다른 날짜, 끼니, 체류, 순서, 체험이 있는 두 요청은 이 경로에서 합쳐지지 않는다.
    private static boolean coveredByTimedVisit(DraftItineraryPlanner.UserWant plain,
                                               List<DraftItineraryPlanner.UserWant> all) {
        if (plain.pinned() == null || plain.pinned().placeId() == null || plain.time() != null
                || plain.dish() != null || plain.meal() != null || !plain.text().equals(plain.place())) return false;
        var intent = plain.intent();
        if (intent != null && (intent.action() != Action.VISIT || intent.scope() != null
                || intent.minimumMinutes() != null || intent.after() != null || !intent.alternatives().isEmpty())) return false;
        return all.stream().anyMatch(other -> other.pinned() != null && other.accepted() == plain.accepted()
                && plain.pinned().placeId().equals(other.pinned().placeId()) && other.time() != null
                && other.meal() == null && other.dish() == null && other.intent() == null);
    }

    /** 조건이 없는 단일 방문에 한해 대표 ID가 같으면 약칭과 정식명을 합친다. */
    private static boolean sameSimpleVisit(DraftItineraryPlanner.UserWant a, DraftItineraryPlanner.UserWant b) {
        if (a.pinned() == null || b.pinned() == null || a.pinned().placeId() == null
                || !a.pinned().placeId().equals(b.pinned().placeId()) || a.accepted() != b.accepted()) return false;
        return List.of(a, b).stream().allMatch(w -> w.dish() == null && w.meal() == null && w.time() == null
                && w.intent() == null && w.place() != null && w.place().equals(w.text()));
    }

    private static int sameWant(List<DraftPlan.Want> wants, DraftItineraryPlanner.UserWant u,
                                Map<String, PlaceCandidate> pinned, Map<String, DraftItineraryPlanner.UserWant> userById) {
        List<String> asked = new ArrayList<>();
        for (String s : List.of(Objects.toString(u.text(), ""), Objects.toString(u.place(), ""),
                u.pinned() == null ? "" : Objects.toString(u.pinned().name(), ""))) {
            String k = PlaceNames.exactKey(s);
            if (k.length() >= 2) asked.add(k);
        }
        int partialMatch = -1;
        int foodMatch = -1;
        for (int i = 0; i < wants.size(); i++) {
            DraftPlan.Want w = wants.get(i);
            if ("city".equals(w.kind())) continue;
            PlaceCandidate existing = pinned.get(w.id());
            if (existing != null && u.pinned() != null && !Objects.equals(existing.placeId(), u.pinned().placeId())) continue;
            var claimed = userById.get(w.id());
            // 한 문장에 함께 지정한 서로 다른 대상도 별도 조건이다.
            if (claimed != null) {
                if (claimed.equals(u)) return i;
                continue;
            }
            if (!u.requiresIdentity() && (u.intent() != null || u.dish() != null)) {
                String key = PlaceNames.exactKey(u.dish() != null ? u.dish() : u.intent().target());
                if (key.equals(PlaceNames.exactKey(w.text())) || key.equals(PlaceNames.exactKey(w.food()))
                        || key.equals(PlaceNames.exactKey(w.place()))) return i;
            }
            if (u.requiresIdentity()) {
                boolean matchesName = asked.contains(PlaceNames.exactKey(w.place()))
                        || asked.contains(PlaceNames.exactKey(w.text()));
                if (!matchesName && u.pinned() != null && "place".equals(w.kind()) && w.place() != null
                        && CandidatePolicy.roleOf(u.pinned()) == CandidatePolicy.Role.SIGHT) {
                    var pin = u.pinned();
                    matchesName = com.shg.trip.shgtrip.domain.place.destination.DomesticCities.find(pin.region())
                            .filter(city -> city.country().equals(pin.country()))
                            .map(city -> PlaceIdentity.qualifiedSight(PlaceIdentity.qualifiedKey(w.place(), city),
                                    city, pin.name(), pin.address())).orElse(false);
                }
                if (matchesName && (u.dish() != null || !"food".equals(w.kind()))) return i;
                continue;
            }
            if (u.dish() != null) continue;
            if ("food".equals(w.kind())) {
                if (u.pinned() == null && u.time() == null && (asked.contains(PlaceNames.exactKey(w.food()))
                        || asked.contains(PlaceNames.exactKey(w.text())))) foodMatch = i;
                continue;
            }
            List<String> named = new ArrayList<>(nz(w.satisfy()));
            named.add(w.text());
            named.add(w.place());
            for (String s : named) {
                String k = PlaceNames.exactKey(s);
                if (asked.contains(k)) return i;
                if (!u.accepted() && partialMatch < 0 && k.length() >= 2
                        && asked.stream().anyMatch(a -> a.contains(k) || k.contains(a))) partialMatch = i;
            }
        }
        return foodMatch >= 0 ? foodMatch : partialMatch;
    }

    /**
     * 사용자가 말한 숙박 순서대로 날마다 숙소 권역을 바꾼다. 초안이 다른 도시에 묵게 적어도 저녁 도시 이동과 숙소 고르기가
     * 이 권역을 따른다.
     */
    static DraftPlan withPlannedStays(DraftPlan draft, Map<Integer, Destination> nights, int dayCount) {
        if (nights.isEmpty()) return draft;
        List<DraftPlan.Day> days = new ArrayList<>();
        for (DraftPlan.Day day : nz(draft.days())) {
            Destination city = day.day() < dayCount ? nights.get(day.day()) : null;
            days.add(city == null ? day
                    : new DraftPlan.Day(day.day(), day.area(), city.nameKo(), day.items(), day.spares()));
        }
        return new DraftPlan(draft.concept(), draft.wants(), days);
    }

    /** 초안이 축약한 필수 방문에 원문을 복원한다. 장소·활동의 종류와 구체적인 체험 정보는 그대로 둔다. */
    private static DraftPlan scopeVisits(DraftPlan draft, Map<String, String> required,
                                         Map<String, DraftItineraryPlanner.UserWant> users, LocalDate start, int days) {
        if (users.isEmpty()) return draft;
        var visits = new ArrayList<DraftPlan.Want>();
        var schedule = new ArrayList<>(nz(draft.days()));
        for (var w : nz(draft.wants())) {
            String text = required.getOrDefault(w.id(), "");
            var scoped = ExplicitWishScope.periodTarget(text);
            var user = users.get(w.id());
            if (scoped == null && (user == null || user.intent() == null || user.dish() != null || user.meal() != null)) {
                visits.add(w);
                continue;
            }
            var scope = user.scope(start, days);
            String time = scoped == null ? w.time() : switch (scoped.period()) {
                case "아침" -> "morning";
                case "점심" -> "lunch";
                case "저녁" -> "dinner";
                case null, default -> null; // 분 단위 시각은 원문과 공통 시각 판정으로 검사한다.
            };
            // 실제 일몰·야경 의도는 저녁 시간대와 별도다.
            if (WantMatcher.atSunset(text) || text.contains("야경") || text.contains("야간")) time = "evening";
            if (text.contains("일출")) time = "sunrise";
            visits.add(scoped == null ? w : new DraftPlan.Want(w.id(), w.kind(), text, w.place(), w.food(), time,
                    w.satisfy(), w.localNames(), w.foodAliases()));
            if (scope.days().size() != 1 || scope.daily()) continue;
            int target = scope.days().iterator().next();
            var linked = schedule.stream().flatMap(day -> nz(day.items()).stream())
                    .filter(item -> w.id().equals(item.want())).toList();
            // 여러 방문이나 날짜 밖의 요구는 임의로 합치지 않고 공통 관문에서 판정한다.
            if (linked.size() != 1 || schedule.stream().noneMatch(d -> d.day() == target)) continue;
            var item = linked.getFirst();
            if (schedule.stream().anyMatch(d -> d.day() == target && nz(d.items()).contains(item))) continue;
            for (int i = 0; i < schedule.size(); i++) {
                var day = schedule.get(i);
                var items = new ArrayList<>(nz(day.items()));
                if (day.day() == target) items.add(item);
                else if (!items.remove(item)) continue;
                schedule.set(i, withItems(day, items));
            }
        }
        return new DraftPlan(draft.concept(), visits, schedule);
    }


    /** 초안이 붙인 음식 ID를 유지하면서 여행자가 정한 끼니와 날짜에서만 배치한다. */
    static DraftPlan alignRequestedMeals(DraftPlan draft, Map<String, DraftItineraryPlanner.UserWant> userById,
                                         LocalDate startDate, int dayCount) {
        List<DraftPlan.Day> days = new ArrayList<>(nz(draft.days()));
        for (DraftPlan.Want want : nz(draft.wants())) {
            var user = userById.get(want.id());
            if (user == null || user.accepted()
                    || user.dish() == null && !(user.requiresIdentity() && user.meal() != null)) continue;
            var scope = user.scope(startDate, dayCount);
            if (user.meal() == null && scope.days().isEmpty() && !scope.daily()) continue;
            List<Integer> assigned = days.stream().filter(d -> nz(d.items()).stream()
                    .anyMatch(i -> want.id().equals(i.want()))).map(DraftPlan.Day::day).toList();
            for (int i = 0; i < days.size(); i++) {
                var day = days.get(i);
                var remaining = new ArrayList<>(nz(day.items()).stream().filter(item -> !want.id().equals(item.want())).toList());
                boolean useDay = scope.daily() || (scope.days().isEmpty()
                        ? day.day() == assigned.stream().findFirst().orElse(1) : scope.days().contains(day.day()));
                if (useDay && user.meal() == null && assigned.contains(day.day())) continue;
                if (useDay) remaining.add(itemFor(want, day.area(), user));
                if (!remaining.equals(day.items())) days.set(i, withItems(day, remaining));
            }
        }
        return new DraftPlan(draft.concept(), draft.wants(), days);
    }

    /** 식사 다양성은 기존 음식 반복 판정에서 다루고, 메뉴 비교는 실제로 해당 메뉴를 찾도록 연결한다. */
    private static DraftPlan mealPreferences(DraftPlan draft, String description) {
        if (description == null || nz(draft.wants()).isEmpty()) return draft;
        String dish = ExplicitWishScope.comparisonDish(description);
        Set<String> variety = new HashSet<>();
        List<DraftPlan.Want> wants = new ArrayList<>();
        for (var w : draft.wants()) {
            if (w.id() != null && w.place() == null && w.food() == null && nz(w.localNames()).isEmpty()
                    && ("activity".equals(w.kind()) || "food".equals(w.kind()))) {
                if (nz(w.satisfy()).isEmpty() && nz(w.foodAliases()).isEmpty()
                        && (ExplicitWishScope.mealVariety(description, w.text())
                            || dinnerAfterRest(draft, description, w))) {
                    variety.add(w.id());
                    continue;
                }
                if (dish != null && w.text() != null && nz(w.satisfy()).isEmpty()
                        && PlaceNames.mentions(w.text(), dish) && w.text().contains("투어")) {
                    var linked = nz(draft.days()).stream().flatMap(day -> nz(day.items()).stream())
                            .filter(item -> w.id().equals(item.want())).toList();
                    if (linked.size() >= 2 && linked.stream().allMatch(i -> "meal".equals(i.kind())
                            && !i.placeNamed() && PlaceNames.mentions(i.name(), dish))) {
                        wants.add(new DraftPlan.Want(w.id(), "food", w.text(), null, dish, w.time(), w.satisfy(),
                                w.localNames(), w.foodAliases()));
                        continue;
                    }
                }
            }
            wants.add(w);
        }
        if (variety.isEmpty()) return new DraftPlan(draft.concept(), wants, draft.days());
        return new DraftPlan(draft.concept(), wants, nz(draft.days()).stream().map(day -> new DraftPlan.Day(
                day.day(), day.area(), day.lodgingArea(), detachMealPreference(day.items(), variety),
                detachMealPreference(day.spares(), variety))).toList());
    }

    /** 숙소에서 쉬었다 나가는 것은 배치 조건이다. 초안의 실제 저녁 메뉴는 유지한다. */
    private static boolean dinnerAfterRest(DraftPlan draft, String description, DraftPlan.Want want) {
        if (want.text() == null || !ExplicitWishScope.afternoonReturn(List.of(want.text()))
                || !ExplicitWishScope.afternoonReturn(List.of(description))
                || !want.text().matches(".*저녁(?:에는|은|에)?\\s*외식(?:하기|하기로|해요)?[.]?$")
                || !ExplicitWishScope.requiredDishes(description).isEmpty()) return false;
        var linked = linkedItems(draft, want);
        return !linked.isEmpty() && linked.stream().allMatch(i -> "meal".equals(i.kind())
                && "dinner".equals(i.slot()) && !i.placeNamed());
    }

    private static List<DraftPlan.Item> linkedItems(DraftPlan draft, DraftPlan.Want want) {
        return nz(draft.days()).stream().flatMap(d -> java.util.stream.Stream.concat(
                        nz(d.items()).stream(), nz(d.spares()).stream()))
                .filter(i -> want.id().equals(i.want())).toList();
    }

    private static List<DraftPlan.Item> detachMealPreference(List<DraftPlan.Item> items, Set<String> variety) {
        return nz(items).stream().map(i -> !variety.contains(i.want()) ? i : new DraftPlan.Item(i.slot(),
                i.kind(), i.name(), i.area(), i.placeNamed(), null, i.experience(), i.reason(), i.localNames())).toList();
    }

    private static final Pattern CAR_FROM_HUB = Pattern.compile(
            "^(?:첫날\\s+)?(?:(\\d{1,2}:\\d{2})\\s+도착\\s*후\\s+)?([^,.]{1,40}?)에서\\s+"
                    + "(?:렌터카|렌트카|자가용|자동차)로\\s+출발(?:하기|해요|하고\\s*싶어요)?[.!]?$");

    /** 지정한 도착 거점에서 차로 출발하는 조건은 도착 지점과 이동수단으로 검증한다. */
    static boolean startsAtArrival(DraftPlan.Want want, TripConditions.Endpoint arrival,
                                   String transport, LocalTime time) {
        if (arrival == null || !"car".equals(transport) || !"activity".equals(want.kind())) return false;
        var match = CAR_FROM_HUB.matcher(want.text());
        if (!match.matches()) return false;
        String at = match.group(1);
        if (at != null && !(at.length() == 4 ? "0" + at : at).equals(Objects.toString(time, ""))) return false;
        String hub = PlaceNames.exactKey(arrival.name());
        String origin = PlaceNames.exactKey(match.group(2));
        if (origin.length() < 2 || !hub.contains(origin)
                && !(origin.endsWith("공항") && hub.replace("국제공항", "공항").startsWith(origin)
                     && want.place() != null && hub.startsWith(PlaceNames.exactKey(want.place())))) return false;
        return java.util.stream.Stream.concat(nz(want.satisfy()).stream(), java.util.stream.Stream.of(want.place()))
                .filter(Objects::nonNull).map(PlaceNames::exactKey).allMatch(hub::contains);
    }

    private static final Pattern PRESERVE_ORDER = Pattern.compile(
            "(?:순서|순번|배치)\\s*(?:를|은|는)?\\s*(?:그대로\\s*)?(?:유지|보존|고정)(?:하기|해|한다|하기로)?[.]?$");

    private static List<DraftPlan.Item> visitItems(List<DraftPlan.Item> items, Set<String> nonVisits,
                                                   Set<String> ordering) {
        return nz(items).stream().filter(i -> !nonVisits.contains(i.want()))
                .map(i -> ordering.contains(i.want())
                        ? new DraftPlan.Item(i.slot(), i.kind(), i.name(), i.area(), i.placeNamed(), null,
                                i.experience(), i.reason(), i.localNames()) : i).toList();
    }

    private static DraftPlan withoutNonVisits(DraftItineraryPlanner.Request base) {
        var draft = base.draft();
        Set<String> ordering = new HashSet<>();
        Set<String> nonVisits = new HashSet<>();
        String description = Objects.toString(base.input().description(), "");
        for (var want : nz(draft.wants())) {
            if (want.id() == null || want.text() == null) continue;
            if (want.place() == null && nz(want.localNames()).isEmpty() && nz(want.satisfy()).isEmpty()
                    && ExplicitWishScope.lodgingBreakfast(description) && ExplicitWishScope.lodgingBreakfast(want.text())
                    && linkedItems(draft, want).stream().allMatch(i -> !i.placeNamed() && "meal".equals(i.kind())
                            && "morning".equals(i.slot()) && i.localNames().isEmpty())) {
                nonVisits.add(want.id());
                continue;
            }
            if (want.food() != null) continue;
            // 날짜와 상대 순서는 SavedTripRevision이 장소 ID로 검사한다. 그 목록에 연결된 방문은 남긴다.
            if (base.revising() && PRESERVE_ORDER.matcher(want.text().strip()).find()
                    && (want.text().contains("→") || want.text().contains("직접") || want.text().contains("기존"))) {
                ordering.add(want.id());
                continue;
            }
            if (ExplicitWishScope.example(ExplicitWishScope.optionalClause(description, want.text()))) {
                nonVisits.add(want.id());
                continue;
            }
            boolean unbound = "activity".equals(want.kind()) && want.place() == null && nz(want.satisfy()).isEmpty();
            boolean breakTime = unbound && nz(want.localNames()).isEmpty()
                    && (ExplicitWishScope.afternoonReturn(List.of(want.text()))
                            && ExplicitWishScope.afternoonReturn(List.of(description))
                        || ExplicitWishScope.freeAfternoon(List.of(want.text()))
                            && ExplicitWishScope.freeAfternoon(List.of(description)))
                    && linkedItems(draft, want).stream().allMatch(i -> !i.placeNamed() && i.localNames().isEmpty()
                            && "experience".equals(i.kind()) && i.name() != null
                            && i.name().matches("(?:숙소|호텔)(?:\\s*(?:객실|복귀|휴식))?|객실|자유\\s*시간"));
            boolean pace = unbound && ExplicitWishScope.paceOnly(want.text())
                    && (want.text().contains("느긋") && "relaxed".equals(base.input().pace())
                        || want.text().contains("오래 걷지") && LOW_WALKING.matcher(description).find());
            var transfer = ExplicitWishScope.transfer(want.text());
            boolean route = transfer != null && base.layout().transfers().stream().anyMatch(checked -> {
                var original = ExplicitWishScope.transfer(checked.text());
                return original != null && (transfer.from() == null || Objects.equals(original.from(), transfer.from())
                        || checked.from().name().equals(transfer.from())) && original.to().equals(transfer.to());
            });
            boolean departure = base.departure() != null && base.departureHub() != null
                    && want.text().matches("^(?:마지막 날\\s+)?[^,.]{1,45}에서\\s+(?:[0-9]{1,2}:[0-9]{2}\\s+)?출발[.]?$")
                    && (WantMatcher.matches(want.text(), base.departureHub())
                        || want.place() != null && WantMatcher.matches(want.place(), base.departureHub()));
            if (breakTime || pace || route || departure || startsAtArrival(want, base.layout().endpoints().arrival(),
                    base.input().transportPref(), base.arrival())) nonVisits.add(want.id());
        }
        if (nonVisits.isEmpty() && ordering.isEmpty()) return draft;
        return new DraftPlan(draft.concept(), nz(draft.wants()).stream()
                .filter(w -> !nonVisits.contains(w.id()) && !ordering.contains(w.id())).toList(),
                nz(draft.days()).stream().map(d -> new DraftPlan.Day(d.day(), d.area(), d.lodgingArea(),
                        visitItems(d.items(), nonVisits, ordering),
                        visitItems(d.spares(), nonVisits, ordering))).toList());
    }

    /** 같은 도시에 속한 구역 사이를 이동하는 날에는 그곳의 이미 고른 방문지를 그날에 먼저 둔다. */
    static DraftPlan alignTransferVisits(DraftPlan draft, DraftItineraryPlanner.Request request,
                                        Map<String, PlaceCandidate> pinned,
                                        Map<String, DraftItineraryPlanner.UserWant> userById, List<String> notes) {
        List<DraftPlan.Day> days = new ArrayList<>(nz(draft.days()));
        for (var transfer : request.layout().transfers()) {
            if (transfer.day() < 1 || transfer.from().parent() == null
                    || !transfer.from().parent().equals(transfer.to().parent())) continue;
            var target = days.stream().filter(day -> day.day() == transfer.day()).findFirst().orElse(null);
            if (target == null || nz(target.items()).stream().anyMatch(i -> transfer.to().coversPlace(pinned.get(i.want())))) continue;
            for (int i = 0; i < days.size(); i++) {
                var source = days.get(i);
                if (source.day() == target.day()) continue;
                var item = nz(source.items()).stream().filter(j -> "sight".equals(j.kind()))
                        .filter(j -> transfer.to().coversPlace(pinned.get(j.want())))
                        .filter(j -> {
                            var user = userById.get(j.want());
                            return user != null && user.time() == null && !user.scope(
                                    request.input().startDate(), days.size()).restricted();
                        }).findFirst().orElse(null);
                if (item == null) continue;
                int to = days.indexOf(target);
                var items = new ArrayList<>(nz(target.items()));
                items.add(new DraftPlan.Item("afternoon", item.kind(), item.name(), transfer.to().name(),
                        item.placeNamed(), item.want(), item.experience(), item.reason(), item.localNames()));
                days.set(to, withItems(target, items));
                days.set(i, withItems(source, nz(source.items()).stream().filter(x -> x != item).toList()));
                notes.add(target.day() + "일차 이동 경로에 고른 방문지를 배치: " + item.name());
                break;
            }
        }
        return new DraftPlan(draft.concept(), draft.wants(), days);
    }

    /** 초안이 어느 날에도 두지 않은 요구를 그 도시의 첫 온전한 날에 넣는다. 빠뜨린 요구는 일정에서 조용히 사라진다. */
    static DraftPlan withAllWants(DraftPlan draft, int dayCount, List<String> cityNames, List<String> notes) {
        return withAllWants(draft, dayCount, cityNames, notes, Map.of(), List.of(), Map.of());
    }

    /**
     * @param spots    요구마다 그 장소 좌표. 있으면 그곳과 가까운 권역의 날에 넣는다
     * @param dayAreas 날 권역 이름으로 알아볼 도시·말한 지역
     */
    static DraftPlan withAllWants(DraftPlan draft, int dayCount, List<String> cityNames, List<String> notes,
                                  Map<String, double[]> spots, List<Destination> dayAreas,
                                  Map<String, List<String>> allocation) {
        return withAllWants(draft, dayCount, cityNames, notes, spots, dayAreas, allocation, Map.of(), null, null);
    }

    private static DraftPlan withAllWants(DraftPlan draft, int dayCount, List<String> cityNames, List<String> notes,
                                          Map<String, double[]> spots, List<Destination> dayAreas,
                                          Map<String, List<String>> allocation,
                                          Map<String, DraftItineraryPlanner.UserWant> userById, LocalDate startDate,
                                          TripConditions.Layout layout) {
        Set<String> placed = new HashSet<>();
        for (DraftPlan.Day day : nz(draft.days())) {
            for (DraftPlan.Item item : nz(day.items())) if (item.want() != null) placed.add(item.want());
        }
        List<DraftPlan.Day> days = new ArrayList<>(nz(draft.days()));
        for (DraftPlan.Want w : nz(draft.wants())) {
            if (w.id() == null || "city".equals(w.kind()) || placed.contains(w.id())) continue;
            Integer near = namesCity(w, cityNames) ? null : nearestDay(spots.get(w.id()), days, dayCount, dayAreas, allocation);
            int at = near != null ? near : dayFor(w, days, dayCount, cityNames);
            var user = userById.get(w.id());
            var regional = user == null ? WantMatcher.areaMeal(w, layout) : null;
            boolean meal = regional != null || (user == null || !user.requiresIdentity() && user.dish() == null)
                    && WantMatcher.genericMeal(w.text(), w.food()) != null;
            var scope = user != null && user.intent() != null ? user.scope(startDate, dayCount)
                    : meal || ExplicitWishScope.periodTarget(w.text()) != null
                    ? WantMatcher.visitScope(w.text(), startDate, dayCount) : null;
            boolean scoped = scope != null && (scope.daily() || !scope.days().isEmpty());
            for (int i = 0; i < days.size(); i++) {
                var day = days.get(i);
                if (scoped ? !scope.daily() && !scope.days().contains(day.day()) : day.day() != at) continue;
                var item = regional == null ? itemFor(w, day.area(), user)
                        : new DraftPlan.Item("점심".equals(regional.period()) ? "lunch" : "dinner", "meal",
                                regional.period() + " 식사", regional.area().name(), false, w.id(), null, null);
                // 특정 메뉴·식당이 이미 들어간 같은 끼니를 일반 식사로 덮어쓰지 않는다.
                if (meal && days.stream().filter(d -> !scoped || d.day() == day.day())
                        .anyMatch(d -> hasMeal(nz(d.items()), item.slot()))) continue;
                List<DraftPlan.Item> items = new ArrayList<>(nz(day.items()));
                items.add(item);
                days.set(i, withItems(day, items));
                notes.add(day.day() + "일차에 초안이 빠뜨린 요구를 넣음: " + w.text());
            }
        }
        return new DraftPlan(draft.concept(), draft.wants(), days);
    }

    /**
     * 해 진 뒤 시간이 없는 날(출발일·저녁 출발)에 둔 저녁 요구와 일출 전에 닿을 수 없는 첫날에 둔 일출 요구는 짓는 단계가
     * 그날 시각에 걸려 뺀다. 그 시각이 되는 가장 가까운 날로, 같은 거리면 앞날로 옮긴다.
     *
     * @param conflicts  그런 날이 하나도 없으면 여행자에게 알릴 말을 더한다
     * @param infeasible 넣을 날이 없는 요구 id를 더한다
     */
    static DraftPlan withTimedWantsOnFeasibleDays(DraftPlan draft, DraftItineraryPlanner.Request base, int dayCount,
                                                  List<String> notes, List<String> conflicts, Set<String> infeasible) {
        return withTimedWantsOnFeasibleDays(draft, base, dayCount, notes, conflicts, infeasible, Map.of());
    }

    /** @param spots 일출 요구마다 그 장소 좌표. 모르면 빠져 있고 숙박 계획과의 충돌을 보지 않는다 */
    static DraftPlan withTimedWantsOnFeasibleDays(DraftPlan draft, DraftItineraryPlanner.Request base, int dayCount,
                                                  List<String> notes, List<String> conflicts, Set<String> infeasible,
                                                  Map<String, double[]> spots) {
        return withTimedWantsOnFeasibleDays(draft, base, dayCount, notes, conflicts, infeasible, spots, Map.of());
    }

    private static DraftPlan withTimedWantsOnFeasibleDays(DraftPlan draft, DraftItineraryPlanner.Request base, int dayCount,
                                                          List<String> notes, List<String> conflicts, Set<String> infeasible,
                                                          Map<String, double[]> spots, Map<String, DraftPlan.Want> preferredTimes) {
        var layout = layoutConditions(base.layout());
        Map<String, DraftPlan.Want> timed = new HashMap<>();
        Map<String, DraftPlan.Want> untimed = new HashMap<>();
        for (DraftPlan.Want w : nz(draft.wants())) {
            String t = timing(w.time());
            if (w.id() != null && !"food".equals(w.kind()) && t != null
                    && WantMatcher.genericMeal(w.text(), w.food()) == null && WantMatcher.areaMeal(w, layout) == null) timed.put(w.id(), w);
        }
        if (timed.isEmpty()) return draft;
        List<DraftPlan.Day> days = new ArrayList<>(nz(draft.days()));
        for (int i = 0; i < days.size(); i++) {
            DraftPlan.Day day = days.get(i);
            for (DraftPlan.Item item : List.copyOf(nz(day.items()))) {
                var requested = timed.get(item.want());
                if (requested == null) continue;
                String t = timing(requested.time());
                double[] spot = spots.get(item.want());
                if (fitsTiming(base, t, day.day(), dayCount, spot)) continue;
                // 선택한 장소의 날짜가 우선이다. 선호 시간대가 불가능해도 방문을 버리거나 다른 날로 옮기지 않는다.
                if (preferredTimes.containsKey(item.want())) {
                    var visit = untimed.computeIfAbsent(item.want(), id -> new DraftPlan.Want(id, requested.kind(),
                            requested.text(), requested.place(), null, null, requested.satisfy(), requested.localNames(), List.of()));
                    var kept = itemFor(visit, day.area(), null);
                    days.set(i, withItems(days.get(i), nz(days.get(i).items()).stream().map(x -> x == item ? kept : x).toList()));
                    continue;
                }
                int from = day.day();
                Integer to = days.stream().map(DraftPlan.Day::day).filter(d -> fitsTiming(base, t, d, dayCount, spot))
                        .min(Comparator.comparingInt((Integer d) -> Math.abs(d - from)).thenComparingInt(d -> d))
                        .orElse(null);
                if (to == null) {
                    infeasible.add(item.want());
                    // 넣을 날이 없는 항목을 날에 두면 짓는 쪽이 그날을 새벽부터 시작한다.
                    days.set(i, withItems(days.get(i), nz(days.get(i).items()).stream().filter(x -> x != item).toList()));
                    // 선택 활동의 누락은 현재 일정에서 재계산한다. 고정 안내로 다시 남기지 않는다.
                    if (ExplicitWishScope.preference(base.input().description(), requested.text())) continue;
                    conflicts.add("evening".equals(t)
                            ? "'" + item.name() + "'은(는) 해 진 뒤 시간이 남는 날이 없어 넣지 못했어요. "
                                    + "출발 시각을 늦추거나 날짜를 늘려 다시 만들어 주세요."
                            : spot != null && !base.layout().nights().isEmpty()
                            ? "'" + item.name() + "'은(는) 묵기로 한 도시에서 일출 전에 닿을 수 있는 날이 없어 넣지 못했어요. "
                                    + "일출 전날 밤을 그 가까이 묵도록 숙박 계획을 바꾸거나 일출을 빼고 다시 만들어 주세요."
                            : "'" + item.name() + "'은(는) 일출 전에 닿을 수 있는 날이 없어 넣지 못했어요. "
                                    + "하루 더 묵거나 도착 시각을 앞당겨 다시 만들어 주세요.");
                    continue;
                }
                int at = indexOfDay(days, to);
                days.set(i, withItems(days.get(i), nz(days.get(i).items()).stream().filter(x -> x != item).toList()));
                List<DraftPlan.Item> moved = new ArrayList<>(nz(days.get(at).items()));
                moved.add(new DraftPlan.Item("evening".equals(t) ? "evening" : "morning", item.kind(), item.name(),
                        days.get(at).area(), item.placeNamed(), item.want(), item.experience(), item.reason(),
                        item.localNames()));
                days.set(at, withItems(days.get(at), moved));
                notes.add(from + "일차에 시각이 맞지 않아 요구를 " + to + "일차로 옮김: " + item.name());
            }
        }
        return new DraftPlan(draft.concept(), draft.wants().stream()
                .map(w -> untimed.getOrDefault(w.id(), w)).toList(), days);
    }

    /**
     * 첫 도시의 해 뜨고 지는 시각으로 본다. 둘째 날부터의 일출은 전날 밤 숙소를 근처에 두면 닿는다. 전날 밤 묵을 도시를
     * 여행자가 정했으면 그 도시 안 숙소에서 닿아야 한다.
     */
    private static boolean fitsTiming(DraftItineraryPlanner.Request base, String timing, int d, int dayCount,
                                      double[] spot) {
        Destination city = base.cities().get(0);
        LocalDate date = base.input().startDate().plusDays(d - 1L);
        if ("sunrise".equals(timing)) {
            if (d == 1) return TripFeasibility.sunriseOnFirstDay(date, city.lat(), city.lng(), base.country(),
                    base.arrival());
            Destination stay = base.layout().nights().get(d - 1);
            return spot == null || stay == null || reachesBeforeSunrise(base, spot, stay, date);
        }
        return TripFeasibility.hasEvening(date, city.lat(), city.lng(), base.country(), d == 1, d == dayCount,
                base.arrival(), base.departure());
    }

    private static int indexOfDay(List<DraftPlan.Day> days, int day) {
        for (int i = 0; i < days.size(); i++) if (days.get(i).day() == day) return i;
        throw new IllegalArgumentException("없는 날: " + day);
    }

    private static DraftPlan.Day withItems(DraftPlan.Day day, List<DraftPlan.Item> items) {
        return new DraftPlan.Day(day.day(), day.area(), day.lodgingArea(), items, day.spares());
    }

    /**
     * 장소와 가장 가까운 권역의 온전한 날. 요구 문장에 도시 이름이 없으면(팜 도미타) 이름으로는 날을 고를 수 없어 다른
     * 도시의 날에 들어가 하루에 먼 곳을 오간다. 권역을 알아볼 수 없는 날은 고르지 않는다.
     */
    private static Integer nearestDay(double[] spot, List<DraftPlan.Day> days, int dayCount, List<Destination> areas,
                                      Map<String, List<String>> allocation) {
        if (spot == null || areas.isEmpty()) return null;
        Integer best = null;
        double bestKm = Double.MAX_VALUE;
        for (DraftPlan.Day day : days) {
            boolean full = day.day() > 1 && day.day() < dayCount || dayCount <= 2;
            if (!full) continue;
            // 날 권역을 도시로만 적고 항목은 근교에 둔 날(권역 삿포로, 항목 비에이)도 그 근교의 날이다.
            List<String> named = new ArrayList<>();
            named.add(day.area());
            nz(day.items()).forEach(i -> named.add(i.area()));
            List<Destination> anchors = named.stream().map(text -> areaNamed(areas, text))
                    .filter(Objects::nonNull).distinct().toList();
            // 동네만 적힌 날에는 상담에서 그 날짜에 배분한 도시를 본다. 저녁에 옮길 숙소는 낮 방문의 근거가 아니다.
            if (anchors.isEmpty()) anchors = allocatedAreas(day.day(), allocation, areas);
            for (Destination area : anchors) {
                double km = GeoUtils.haversine(spot, new double[]{area.lat(), area.lng()});
                if (km < bestKm) {
                    best = day.day();
                    bestKm = km;
                }
            }
        }
        return best;
    }

    private static List<Destination> allocatedAreas(int day, Map<String, List<String>> allocation,
                                                    List<Destination> areas) {
        if (allocation == null || allocation.isEmpty()) return List.of();
        List<Destination> result = new ArrayList<>();
        for (var entry : allocation.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            var range = ALLOCATION_DAYS.matcher(entry.getKey().trim());
            if (!range.matches()) continue;
            int from = Integer.parseInt(range.group(1));
            int to = range.group(2) == null ? from : Integer.parseInt(range.group(2));
            if (from < 1 || day < from || day > to) continue;
            for (Destination area : areas) {
                if (entry.getValue().stream().anyMatch(name -> name != null && (area.name().equalsIgnoreCase(name)
                        || name.equals(area.nameKo()) || area.aliases().contains(name)))) result.add(area);
            }
        }
        return result;
    }

    /** 날 권역 이름에 든 도시·지역 가운데 가장 긴 이름. "비에이 청의 호수"는 비에이다. */
    private static Destination areaNamed(List<Destination> areas, String text) {
        if (text == null) return null;
        return areas.stream().filter(d -> text.contains(d.nameKo()))
                .max(Comparator.comparingInt(d -> d.nameKo().length())).orElse(null);
    }

    private static List<Destination> dayAreas(DraftItineraryPlanner.Request base) {
        List<Destination> out = new ArrayList<>(base.cities());
        base.layout().areas().keySet().stream().filter(d -> !out.contains(d)).forEach(out::add);
        return out;
    }

    private static boolean namesCity(DraftPlan.Want w, List<String> cityNames) {
        String text = Objects.toString(w.text(), "") + " " + Objects.toString(w.place(), "");
        return cityNames.stream().anyMatch(text::contains);
    }

    private static int dayFor(DraftPlan.Want w, List<DraftPlan.Day> days, int dayCount, List<String> cityNames) {
        String text = Objects.toString(w.text(), "") + " " + Objects.toString(w.place(), "");
        String city = cityNames.stream().filter(text::contains).findFirst().orElse(null);
        int fallback = "sunrise".equals(w.time()) ? Math.min(2, dayCount) : dayCount >= 3 ? 2 : 1;
        if (city == null) return fallback;
        for (DraftPlan.Day day : days) {
            boolean full = day.day() > 1 && day.day() < dayCount || dayCount <= 2;
            if (full && Objects.toString(day.area(), "").contains(city)) return day.day();
        }
        return fallback;
    }

    private static boolean hasMeal(List<DraftPlan.Item> items, String slot) {
        return items.stream().anyMatch(i -> "meal".equals(i.kind()) && slot.equals(i.slot()));
    }

    private static DraftPlan.Item itemFor(DraftPlan.Want w, String area, DraftItineraryPlanner.UserWant user) {
        String first = nz(w.satisfy()).stream().findFirst().orElse(null);
        boolean evening = "evening".equals(w.time()) || "night".equals(w.time()) || "dinner".equals(w.time());
        boolean named = user != null && user.requiresIdentity();
        String generic = named ? null : WantMatcher.genericMeal(w.text(), w.food());
        if ("food".equals(w.kind()) || generic != null || named && user.meal() != null) {
            String meal = user != null && user.meal() != null ? user.meal() : Objects.toString(generic, "");
            String slot = switch (meal) {
                case "아침" -> "morning";
                case "점심" -> "lunch";
                case "저녁" -> "dinner";
                default -> evening ? "dinner" : "lunch";
            };
            String name = named ? w.place() : generic != null || w.food() == null ? w.text() : w.food();
            return new DraftPlan.Item(slot, "meal", name, area, named, w.id(), null, null);
        }
        String name = w.place() != null ? w.place() : first != null ? first : w.text();
        String slot = "sunrise".equals(w.time()) || "morning".equals(w.time()) ? "morning"
                : evening ? "evening" : "afternoon";
        return new DraftPlan.Item(slot, "sight", name, area, true, w.id(), null, null, w.localNames());
    }

    /**
     * 장소 요구마다 그 장소 좌표. 이름으로는 초안이 날에 두지 않은 요구와, 숙박 계획이 있을 때 일출 요구만 찾는다.
     */
    private Map<String, double[]> wantSpots(DraftPlan draft, Map<String, PlaceCandidate> pinned,
                                            DraftItineraryPlanner.Request base) {
        Set<String> placed = new HashSet<>();
        for (DraftPlan.Day day : nz(draft.days())) {
            for (DraftPlan.Item item : nz(day.items())) if (item.want() != null) placed.add(item.want());
        }
        Map<String, double[]> out = new HashMap<>();
        for (DraftPlan.Want w : nz(draft.wants())) {
            if (w.id() == null || "food".equals(w.kind()) || "city".equals(w.kind())) continue;
            boolean sunrise = "sunrise".equals(timing(w.time())) && !base.layout().nights().isEmpty();
            if (!sunrise && placed.contains(w.id()) && !pinned.containsKey(w.id())) continue;
            String name = w.place() != null ? w.place() : nz(w.satisfy()).stream().findFirst().orElse(null);
            PlaceCandidate pin = pinned.get(w.id());
            double[] at = pin != null ? CandidateGeo.coordsOf(pin)
                    : name == null ? null : placeCenter(name, w.localNames(), base);
            if (at != null) out.put(w.id(), at);
        }
        return out;
    }

    /** 묵기로 한 도시 안 숙소에서 그 도시의 이동 방법으로 일출 전에 그곳에 닿는지. */
    static boolean reachesBeforeSunrise(DraftItineraryPlanner.Request base, double[] spot, Destination stay,
                                        LocalDate date) {
        Integer sunrise = SolarClock.sunrise(date, spot[0], spot[1], base.country());
        if (sunrise == null) return true;
        String mode = base.layout().modeAt(new double[]{stay.lat(), stay.lng()}, base.input().transportPref());
        return TripFeasibility.withinReach(spot, DraftItineraryPlanner.areaOf(stay), sunriseReachKm(mode, sunrise));
    }

    /** 일출 전에 숙소에서 닿을 거리. 차·택시는 새벽에도 다니고, 대중교통은 첫차가 일출 전이어야 탄다. */
    static double sunriseReachKm(String mode, int sunrise) {
        if ("car".equals(mode) || "taxi".equals(mode)) return SUNRISE_CAR_KM;
        return sunrise - SUNRISE_LEAD >= FIRST_BUS + 30 ? SUNRISE_BUS_KM : SUNRISE_WALK_KM;
    }

    /** 시각이 있는 요구는 그 시각에 닿을 수 있는 곳에 전날 묵어야 한다. */
    private void timeNeed(DraftItineraryPlanner.Request base, DraftPlan.Want w, PlaceCandidate pin, int d,
                          Map<Integer, DraftItineraryPlanner.LodgingNeed> needs, List<String> conflicts,
                          Set<String> infeasible) {
        String time = w.time();
        if (time == null || "lunch".equals(time) || "dinner".equals(time)
                || "food".equals(w.kind()) || infeasible.contains(w.id())
                || WantMatcher.genericMeal(w.text(), w.food()) != null
                || WantMatcher.areaMeal(w, layoutConditions(base.layout())) != null) return;
        String name = w.place() != null ? w.place() : nz(w.satisfy()).stream().findFirst().orElse(null);
        double[] at = pin != null ? CandidateGeo.coordsOf(pin)
                : name == null ? null : placeCenter(name, w.localNames(), base);
        if (at == null) return;
        String transport = Objects.toString(base.input().transportPref(), "any");
        if ("sunrise".equals(time)) {
            LocalDate date = base.input().startDate().plusDays(d - 1);
            Integer sunrise = SolarClock.sunrise(date, at[0], at[1], base.country());
            if (sunrise == null) return;
            if (d == 1) {
                int arrival = base.arrival() == null ? Integer.MAX_VALUE
                        : base.arrival().getHour() * 60 + base.arrival().getMinute();
                if (arrival > sunrise - SUNRISE_LEAD) {
                    infeasible.add(w.id());
                    conflicts.add("'" + w.text() + "'은(는) 첫날 도착이 일출(" + ScheduleTimes.formatMinutes(sunrise)
                            + ") 뒤라 첫날에는 볼 수 없어요. 둘째 날 이후로 옮겨 다시 만들어 주세요.");
                }
                return;
            }
            Destination stay = base.layout().nights().get(d - 1);
            if (stay != null) transport = base.layout().modeAt(new double[]{stay.lat(), stay.lng()}, transport);
            if (stay != null && !reachesBeforeSunrise(base, at, stay, date)) {
                infeasible.add(w.id());
                conflicts.add("'" + w.text() + "'은(는) " + (d - 1) + "일차 밤을 묵기로 한 " + stay.nameKo()
                        + "에서 일출(" + ScheduleTimes.formatMinutes(sunrise) + ") 전에 닿기 어려워요. "
                        + "그 밤을 가까이 묵도록 숙박 계획을 바꾸거나 일출을 빼고 다시 만들어 주세요.");
                return;
            }
            double maxKm = sunriseReachKm(transport, sunrise);
            String reason = maxKm == SUNRISE_CAR_KM ? "일출 전 차로 닿을 거리"
                    : maxKm == SUNRISE_BUS_KM ? "첫차로 일출 전에 닿을 거리"
                    : "일출(" + ScheduleTimes.formatMinutes(sunrise) + ")이 첫차 전이라 걸어서 닿을 거리";
            needs.put(d - 1, new DraftItineraryPlanner.LodgingNeed(at, maxKm, true, "'" + w.text() + "' " + reason));
        } else if (("evening".equals(time) || "night".equals(time)) && !"car".equals(transport)
                && !needs.containsKey(d)) {
            needs.put(d, new DraftItineraryPlanner.LodgingNeed(at, EVENING_TRANSIT_KM, false,
                    "'" + w.text() + "' 뒤 막차 전에 숙소로 돌아올 거리"));
        }
    }

    /**
     * 도시를 옮기는 날 아침에 옮기면 그 도시에서 보낼 시간이 모자라거나, 초안이 전날 밤 숙소를 다음 도시에 두었으면 전날
     * 저녁에 옮긴다.
     */
    private Set<Integer> eveningTransfers(DraftItineraryPlanner.Request base, DraftPlan draft, int dayCount,
                                          List<String> conflicts) {
        Set<Integer> out = new HashSet<>();
        List<Destination> cities = base.cities();
        if (cities.size() < 2) return out;
        Destination prev = null;
        for (int d = 1; d <= dayCount; d++) {
            DraftPlan.Day day = dayOf(draft, d);
            // 권역에 도시 이름이 없는 날("영도·감천")은 앞날과 같은 도시다. 여정은 요청한 도시 순서로 시작한다.
            Destination city = cityOf(cities, day == null ? null : day.area());
            if (city == null) city = prev != null ? prev : cities.get(0);
            if (prev != null && prev != city) {
                IntercityLegs.IntercityLeg leg = IntercityLegs.legBetween(city(prev), city(city),
                        base.input().transportPref());
                int end = DAY_END;
                if (d == dayCount && base.departure() != null) {
                    int buffer = TripHubs.departureBuffer("FLIGHT".equals(leg.mode()) || hubs.flies(city),
                            base.country());
                    end = base.departure().getHour() * 60 + base.departure().getMinute() - buffer;
                }
                int left = end - (DAY_START + leg.minutes());
                DraftPlan.Day before = dayOf(draft, d - 1);
                boolean lodgesAhead = before != null && lodgesIn(before.lodgingArea(), city, base);
                if (left < MIN_CITY_MINUTES || lodgesAhead) {
                    out.add(d - 1);
                    int eveningLeft = end - DAY_START;
                    if (eveningLeft < MIN_CITY_MINUTES) {
                        conflicts.add(d + "일차 " + city.nameKo() + "에서 보낼 시간이 " + Math.max(0, eveningLeft)
                                + "분뿐이라 " + city.nameKo() + " 일정이 어려워요. "
                                + (d == dayCount ? "출발 시각을 늦추거나 " : "") + city.nameKo()
                                + " 날짜를 앞당겨 다시 만들어 주세요.");
                    }
                }
            }
            prev = city;
        }
        return out;
    }

    /**
     * 비행기로 떠나는 날 쓸 시간이 짧으면 전날 밤을 공항 가까이에 묵는다. 그날 권역에 묵으면 출발 전 이동만 하다 끝난다.
     * 역은 시내에 있어 하룻밤 숙소를 옮기는 비용이 더 크다.
     */
    private void departureNeed(DraftItineraryPlanner.Request base, DraftPlan draft, int dayCount,
                               Map<Integer, DraftItineraryPlanner.LodgingNeed> needs) {
        if (base.departure() == null || dayCount < 2 || needs.containsKey(dayCount - 1)) return;
        List<Destination> cities = base.cities();
        DraftPlan.Day last = dayOf(draft, dayCount);
        Destination city = cityOf(cities, last == null ? null : last.area());
        if (city == null) city = cities.get(cities.size() - 1);
        PlaceCandidate given = DraftItineraryPlanner.servesCity(base.departureHub(), city, cities)
                ? base.departureHub() : null;
        if (given != null ? !TripHubs.isAirport(given) : !hubs.flies(city)) return;
        int left = base.departure().getHour() * 60 + base.departure().getMinute()
                - TripHubs.departureBuffer(true, base.country()) - DAY_START;
        if (left >= SHORT_LAST_DAY) return;
        double[] at;
        String hubName;
        if (given != null) {
            at = CandidateGeo.coordsOf(given);
            hubName = given.displayName();
        } else {
            Place hub = hubs.mainHub(city, base.input().regions());
            at = hub == null ? null : DraftPlaceResolver.coords(hub);
            hubName = hub == null ? null : DraftPlaceResolver.shownName(hub);
        }
        if (at == null) return;
        int fromCity = minutesToHub(city, at, base);
        boolean cityReachesHub = left + DAY_START - fromCity >= DAY_START - ScheduleTuning.EARLY_DEPARTURE_LEAD_MINUTES;
        // 하룻밤 여행을 여행지 밖 공항 숙소로 보내면 여행지에 한 번도 묵지 못한다.
        boolean onlyNightLeavesCity = dayCount == 2 && com.shg.trip.shgtrip.global.util.GeoUtils.haversine(at,
                new double[]{city.lat(), city.lng()}) > CITY_KM;
        // 같은 도시의 같은 숙박 권역을 연박하고 평소 출발 시각으로도 공항 목표를 지키면 짐을 옮길 필요가 없다.
        DraftPlan.Day lastNight = dayOf(draft, dayCount - 1);
        DraftPlan.Day previousNight = dayCount > 2 ? dayOf(draft, dayCount - 2) : null;
        boolean consecutiveStay = cities.size() == 1 && lastNight != null && previousNight != null
                && lastNight.lodgingArea() != null && !lastNight.lodgingArea().isBlank()
                && lastNight.lodgingArea().strip().equalsIgnoreCase(Objects.toString(previousNight.lodgingArea(), "").strip());
        if (cityReachesHub && (onlyNightLeavesCity || consecutiveStay && left >= fromCity
                || wantsOn(last) && left - fromCity >= MIN_WANT_VISIT_MINUTES)) {
            return;
        }
        needs.put(dayCount - 1, new DraftItineraryPlanner.LodgingNeed(at, DEPARTURE_LODGING_KM, !cityReachesHub,
                "출발일 시간이 짧아 " + hubName + " 가까이"));
    }

    /**
     * 마지막 날 초안에 사용자 요구가 있으면 도시에 묵어야 떠나기 전 그곳에 들를 수 있다. 공항 가까이 묵으면 요구가 통째로 빠진다.
     */
    private static boolean wantsOn(DraftPlan.Day day) {
        return day != null && nz(day.items()).stream().anyMatch(i -> i.want() != null);
    }

    private static int minutesToHub(Destination city, double[] hub, DraftItineraryPlanner.Request base) {
        TransportLeg leg = DayBuilder.legOf(new double[]{city.lat(), city.lng()}, hub, true,
                base.input().transportPref(), false);
        return leg == null ? Integer.MAX_VALUE / 2 : leg.durationMin();
    }

    private boolean lodgesIn(String lodgingArea, Destination city, DraftItineraryPlanner.Request base) {
        if (lodgingArea == null || lodgingArea.isBlank()) return false;
        if (lodgingArea.contains(city.nameKo())) return true;
        double[] at = placeCenter(lodgingArea.replaceAll("근처|주변|인근|일대|숙소", " ").trim(), base);
        return at != null && com.shg.trip.shgtrip.global.util.GeoUtils.haversine(at,
                new double[]{city.lat(), city.lng()}) <= CITY_KM;
    }

    private Map<String, DraftItineraryPlanner.VisitChoices> visitChoices(DraftItineraryPlanner.Request base,
                                                                        Map<String, DraftItineraryPlanner.UserWant> users) {
        Map<String, Place> resolved = new HashMap<>();
        Map<Long, Set<Long>> identityById = new HashMap<>();
        Map<String, DraftItineraryPlanner.VisitChoices> result = new HashMap<>();
        users.forEach((id, user) -> {
            if (user.intent() == null || user.intent().action() != Action.VISIT
                    || user.intent().alternatives().isEmpty()) return;
            Map<Long, PlaceCandidate> candidates = new LinkedHashMap<>();
            Set<Long> identities = new LinkedHashSet<>();
            for (String name : user.intent().alternatives()) {
                if (!resolved.containsKey(name)) {
                    resolved.put(name, resolver.requiredVisit(name, "sight", base.input().regions(), base.cityNames()));
                }
                Place place = resolved.get(name);
                if (place == null) continue;
                var candidate = PlaceCandidates.of(place, 0);
                if (!CandidatePolicy.roleOf(candidate).isVisit()) continue;
                long representative = Objects.requireNonNullElse(place.samePlaceRepresentativeId(), place.getId());
                candidates.putIfAbsent(representative, candidate);
                identities.add(representative);
                identities.add(place.getId());
                identities.addAll(identityById.computeIfAbsent(place.getId(), idKey -> resolver.sameIdentity(place)));
            }
            result.put(id, new DraftItineraryPlanner.VisitChoices(new ArrayList<>(candidates.values()), identities));
        });
        return result;
    }

    /** 운영의 최종 검사가 쓰는 조건. 사용자가 직접 요구한 것만 담는다. */
    private TripConditions conditions(DraftItineraryPlanner.Request base, java.util.Collection<DraftPlan.Want> wants,
                                      List<String> cityNames, Map<String, PlaceCandidate> pinned,
                                      Map<String, DraftItineraryPlanner.UserWant> userById, Set<String> infeasible,
                                      List<String> conflicts, Map<String, String> required,
                                      Map<String, DraftPlan.Want> preferredTimes,
                                      Map<String, DraftItineraryPlanner.VisitChoices> choices) {
        List<TripConditions.Want> out = new ArrayList<>();
        Map<String, Integer> cityDays = new LinkedHashMap<>();
        var layout = layoutConditions(base.layout());
        Set<String> explicitlyRequired = required.keySet();
        LocalDate firstDay = base.input().startDate();
        int days = Math.toIntExact(java.time.temporal.ChronoUnit.DAYS.between(firstDay, base.input().endDate())) + 1;
        boolean overseas = resolver.overseas(base.input().regions());
        boolean shortStay = shortStay(base, (int) wants.stream()
                .filter(w -> !"city".equals(w.kind()) && !"food".equals(w.kind())).count());
        Set<String> confirmed = new HashSet<>();
        for (var user : userById.values()) {
            confirmed.add(PlaceNames.exactKey(user.text()));
            if (user.place() != null) confirmed.add(PlaceNames.exactKey(user.place()));
            if (user.dish() != null) confirmed.add(PlaceNames.exactKey(user.dish()));
            if (user.intent() != null) confirmed.add(PlaceNames.exactKey(user.intent().target()));
        }
        confirmed.remove("");
        for (DraftPlan.Want w : wants) {
            // 같은 사용자 조건을 초안이 여러 번 제안해도 날짜·끼니별 원래 조건만 검사한다.
            if (!userById.containsKey(w.id()) && (confirmed.contains(PlaceNames.exactKey(w.text()))
                    || confirmed.contains(PlaceNames.exactKey(w.food())) || confirmed.contains(PlaceNames.exactKey(w.place())))) continue;
            if ("city".equals(w.kind())) {
                cityDays.putAll(cityDaysOf(w.text(), cityNames));
                continue;
            }
            List<String> satisfy = new ArrayList<>(nz(w.satisfy()));
            if (w.place() != null) satisfy.add(w.place());
            String food = "food".equals(w.kind()) ? (w.food() != null ? w.food() : w.text()) : null;
            Set<Long> placeIds = new HashSet<>();
            boolean regionalMeal = WantMatcher.areaMeal(w, layout) != null;
            DraftItineraryPlanner.UserWant user = userById.get(w.id());
            var period = ExplicitWishScope.periodTarget(required.get(w.id()));
            String text = user == null || period != null ? w.text() : user.text();
            Intent intent = user == null ? null : user.intent();
            if (intent != null) {
                food = user.dish();
                satisfy.clear();
            }
            if (user == null && ("activity".equals(w.kind()) || "place".equals(w.kind()))) {
                text = WantMatcher.withoutSolarEstimate(text, base.input().description());
            }
            boolean exactPlace = user != null && user.requiresIdentity();
            boolean genericMeal = !exactPlace && WantMatcher.genericMeal(text, w.food()) != null;
            if (genericMeal) food = null;
            boolean genericCafe = !exactPlace && food == null && WantMatcher.roleBasedCafe(text);
            var options = choices.get(w.id());
            if (options != null) {
                exactPlace = true;
                placeIds.addAll(options.identities());
            } else if (exactPlace) {
                PlaceCandidate pin = pinned.get(w.id());
                if (pin != null && pin.placeId() != null) placeIds.add(pin.placeId());
            } else if (intent == null && food == null && !regionalMeal && !genericMeal && (!genericCafe || pinned.containsKey(w.id()))) {
                PlaceCandidate pin = pinned.get(w.id());
                if (pin != null && pin.placeId() != null) {
                    placeIds.add(pin.placeId());
                } else {
                    Place found = placeInData(w.text(), satisfy, w.localNames(), base);
                    if (found != null) {
                        Long rep = found.samePlaceRepresentativeId();
                        placeIds.add(rep != null ? rep : found.getId());
                        placeIds.addAll(resolver.sameIdentity(found));
                    }
                }
            }
            TripConditions.Reach reach = exactPlace && placeIds.isEmpty() ? TripConditions.Reach.NOT_FOUND
                    : infeasible.contains(w.id()) ? TripConditions.Reach.NO_SLOT
                    : !regionalMeal && !genericMeal && !genericCafe && food == null && placeIds.isEmpty() ? TripConditions.Reach.NOT_FOUND
                    : shortStay ? TripConditions.Reach.NO_SLOT
                    : TripConditions.Reach.PLACEABLE;
            String time = user != null && (user.time() != null || intent != null && period == null) ? user.time() : w.time();
            String visitTime = "morning".equals(time) || "afternoon".equals(time) ? time : timing(time);
            // 확정 장소에 모델이 붙인 선택 시간은 같은 방문으로 시도하되, 장소 자체의 필수 조건과 따로 평가한다.
            var preferred = preferredTimes.get(w.id());
            if (preferred != null && !explicitlyRequired.contains(w.id())) {
                String activity = WantMatcher.withoutSolarEstimate(preferred.text(), base.input().description());
                String preferredTime = visitTime != null ? visitTime : timing(preferred.time());
                out.add(new TripConditions.Want(activity, preferredTime, preferred.satisfy(), null, reach, false, false,
                        preferred.localNames(), List.of(), placeIds, false, null, true));
                visitTime = null;
            }
            String meal = user != null ? user.meal() : food != null && period != null ? period.period() : null;
            out.add(new TripConditions.Want(text, visitTime, satisfy, food, reach, user != null || explicitlyRequired.contains(w.id()),
                    user != null && user.accepted(), intent == null && overseas ? w.localNames() : List.of(),
                    food == null || intent != null ? List.of() : w.foodAliases(), placeIds, exactPlace, meal,
                    user == null && !explicitlyRequired.contains(w.id()) && (genericCafe
                            || ExplicitWishScope.preference(base.input().description(), text)
                            || ExplicitWishScope.preference(base.input().description(), w.place())
                            || !ExplicitWishScope.grounded(base.input().description(), w)), intent));
        }
        VectorEnrichedInput input = base.input();
        for (var experience : ExplicitWishScope.experiences(input.description())) {
            if (experience.required()) continue;
            out.add(new TripConditions.Want(experience.text(), null, List.of(), null, TripConditions.Reach.NO_SLOT,
                    false, false, List.of(), List.of(), Set.of(), false, null, true,
                    ExplicitWishScope.experienceIntent(experience).withScope(WantMatcher.visitScope(experience.text(), firstDay, days, true))));
        }
        var facts = factsReader.find(out.stream().flatMap(w -> w.placeIds().stream()).distinct().toList());
        out.replaceAll(w -> {
            if (w.placeIds().isEmpty() || !w.placeIds().stream().map(facts::get).allMatch(f ->
                    f != null && TripFeasibility.closedEveryDay("", null, f.closedDays(), input.startDate(), input.endDate(),
                            f.visit().closures()))) return w;
            if (!w.preference()) {
                conflicts.add("'" + w.text() + "'은(는) 여행 기간 내내 휴무예요. 방문하려면 여행 날짜를 바꿔 주세요.");
            }
            return new TripConditions.Want(w.text(), w.timing(), w.satisfy(), w.food(), TripConditions.Reach.NO_SLOT,
                    w.required(), w.accepted(), w.localNames(), w.foodAliases(), w.placeIds(),
                    w.exactPlace(), w.meal(), w.preference(), w.intent());
        });
        boolean low = input.companionType() == VectorEnrichedInput.CompanionType.SENIOR
                || LOW_WALKING.matcher(Objects.toString(input.description(), "")).find();
        List<PlaceRestriction> avoid = input.restrictions() == null ? List.of() : input.restrictions();
        Set<Long> chosen = new HashSet<>();
        pinned.values().forEach(p -> {
            if (p.placeId() != null) chosen.add(p.placeId());
        });
        if (base.bookedLodging() != null && base.bookedLodging().placeId() != null) {
            chosen.add(base.bookedLodging().placeId());
        }
        return new TripConditions(out, cityDays, avoid, low, transportOf(input), base.arrival(), base.departure(),
                input.pace(), chosen, layout);
    }

    static TripConditions.Layout layoutConditions(DraftItineraryPlanner.Layout layout) {
        Map<Integer, TripConditions.Area> nights = new LinkedHashMap<>();
        layout.nights().forEach((n, city) -> nights.put(n, DraftItineraryPlanner.areaOf(city)));
        return new TripConditions.Layout(layout.visitAreas().stream().map(DraftItineraryPlanner::areaOf).toList(),
                nights, layout.areaModes(), layout.transfers(), layout.endpoints());
    }

    /** "서울 1일, 전주 3일"에서 도시별 날 수. 숫자가 없는 도시는 정하지 않은 것으로 본다. */
    static Map<String, Integer> cityDaysOf(String text, List<String> cityNames) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (text == null) return out;
        for (String city : cityNames) {
            int at = text.indexOf(city);
            if (at < 0) continue;
            Matcher m = CITY_DAYS.matcher(text.substring(at + city.length()));
            if (m.find()) out.put(city, Integer.parseInt(m.group(1)));
        }
        return out;
    }

    static String timing(String time) {
        if (time == null) return null;
        return switch (time) {
            case "sunrise" -> "sunrise";
            case "evening", "night" -> "evening";
            default -> null;
        };
    }

    static String transportOf(VectorEnrichedInput input) {
        String t = Objects.toString(input.transportPref(), "any");
        return "car".equals(t) ? "car" : "walk".equals(t) ? "walk" : "transit";
    }

    /**
     * 요청한 말이나 이를 채울 장소 이름으로 찾은 곳이 그 요구를 채우면 짓는 쪽이 넣을 수 있는 요구다. 이름이 비슷한 다른
     * 곳만 찾았으면 데이터에 없는 것이다.
     */
    /**
     * 공항을 오가는 시간을 빼면 여행지에서 지낼 시간이 없는 한 도시 여행인지. 대화가 되묻는 것과 같은 판정이라, 대화를 거치지 않은
     * 요청도 넣지 못한 요구를 시간이 없어서라고 알린다.
     */
    private boolean shortStay(DraftItineraryPlanner.Request base, int wishes) {
        if (base.cities().size() != 1 || base.arrival() == null && base.departure() == null) return false;
        Destination city = base.cities().get(0);
        PlaceCandidate hub = TripHubs.isAirport(base.departureHub()) ? base.departureHub()
                : TripHubs.isAirport(base.arrivalHub()) ? base.arrivalHub() : null;
        double[] gateway = hub != null ? CandidateGeo.coordsOf(hub) : null;
        if (gateway == null && !TripCalendar.isKorea(city.country())) {
            Place main = hubs.mainHub(city, base.input().regions());
            gateway = main == null ? null : DraftPlaceResolver.coords(main);
        }
        if (gateway == null) return false;
        int stay = TripFeasibility.stayMinutes(new double[]{city.lat(), city.lng()}, gateway, base.input().startDate(),
                base.input().endDate(), base.arrival(), base.departure(), base.country(), base.input().transportPref());
        return TripFeasibility.tooShortStay(stay, wishes);
    }

    /**
     * 요구 이름이 가리키는 장소. 연결기가 별칭·합쳐진 행으로 찾은 곳은 이름이 달라도 그곳이다. 비슷한 이름으로만 찾은 곳은
     * 이름이 요구와 맞거나 볼거리일 때만 받는다. 이름 일부가 같은 식당·술집은 그 장소가 아니다.
     */
    private Place placeInData(String text, List<String> satisfy, List<String> localNames,
                              DraftItineraryPlanner.Request base) {
        TripConditions.Want want = new TripConditions.Want(text, null, satisfy, null, TripConditions.Reach.PLACEABLE,
                false, false, localNames, List.of());
        List<String> names = new ArrayList<>(satisfy);
        names.add(WantMatcher.withoutTimeWords(text));
        names.add(text);
        for (String n : names.stream().distinct().toList()) {
            if (n == null || n.isBlank()) continue;
            DraftPlaceResolver.Resolution r = resolver.resolveNamed(n, localNames, "sight", base.input().regions(),
                    base.cityNames(), null);
            Place p = r.place();
            if (p == null) continue;
            PlaceCandidate c = SavedItineraryFacts.candidateOf(p);
            if (WantMatcher.matches(want, c) || r.match() != PlaceNames.Match.FUZZY
                    || CandidatePolicy.roleOf(c).isVisit()) {
                return p;
            }
        }
        return null;
    }

    private double[] placeCenter(String name, DraftItineraryPlanner.Request base) {
        return placeCenter(name, List.of(), base);
    }

    private double[] placeCenter(String name, List<String> localNames, DraftItineraryPlanner.Request base) {
        DraftPlaceResolver.Resolution r = resolver.resolveNamed(name, localNames, "sight", base.input().regions(),
                base.cityNames(), null);
        Place p = r.place();
        return p == null ? null : DraftPlaceResolver.coords(p);
    }

    private static Destination cityOf(List<Destination> cities, String area) {
        if (area == null) return null;
        return cities.stream().filter(c -> area.contains(c.nameKo())).findFirst().orElse(null);
    }

    private static TripCities.City city(Destination d) {
        return new TripCities.City(d.name(), d.nameKo(), d.country(), d.lat(), d.lng());
    }

    private static DraftPlan.Day dayOf(DraftPlan draft, int d) {
        for (DraftPlan.Day day : nz(draft.days())) if (day.day() == d) return day;
        return null;
    }

    private static <T> List<T> nz(List<T> list) {
        return list == null ? List.of() : list;
    }
}
