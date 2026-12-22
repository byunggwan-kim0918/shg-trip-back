package com.shg.trip.shgtrip.domain.planning.dto;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.time.LocalTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 일정이 지켜야 하는 여행 조건. 최종 검사가 이것으로 일정을 받아들일지 정한다.
 *
 * @param wants      사용자가 넣어 달라고 한 장소·음식·경험
 * @param cityDays   도시별 머무는 날 수. 정하지 않았으면 비어 있다
 * @param avoid      피할 음식·활동
 * @param lowMobility 오래 걷기 힘든 동행(부모님, 걷기 힘들다고 한 경우)
 * @param transport  car·transit·walk
 * @param arrival    첫날 도착 시각. 없으면 null
 * @param departure  마지막 날 출발 시각. 없으면 null
 * @param pace       relaxed·normal·tight. 모르면 null
 * @param chosenPlaceIds 사용자가 직접 고른 장소. 피할 조건에 걸려도 사용자가 고른 것이라 짓는 쪽이 남긴다
 * @param layout     사용자가 말한 들를 지역과 밤마다 묵을 도시
 */
public record TripConditions(List<Want> wants, Map<String, Integer> cityDays, List<PlaceRestriction> avoid,
                             boolean lowMobility, String transport, LocalTime arrival, LocalTime departure,
                             String pace, Set<Long> chosenPlaceIds, Layout layout, Confirmation confirmation) {

    public TripConditions(List<Want> wants, Map<String, Integer> cityDays, List<PlaceRestriction> avoid,
                          boolean lowMobility, String transport, LocalTime arrival, LocalTime departure,
                          String pace, Set<Long> chosenPlaceIds, Layout layout) {
        this(wants, cityDays, avoid, lowMobility, transport, arrival, departure, pace, chosenPlaceIds, layout, null);
    }

    /** 모델 초안과 합치기 전 확정한 요구. 구버전에는 없으며 결과 일정으로 역산하지 않는다. */
    public record Confirmation(Integer partySize, List<Requirement> required) {
        public Confirmation {
            required = List.copyOf(required);
        }

        public boolean preservedBy(List<Want> wants) {
            return required.stream().allMatch(r -> wants.stream().anyMatch(r::matches));
        }
    }

    public record Requirement(Intent intent, Long placeId, String meal, String food) {
        private boolean matches(Want want) {
            return want.required() && !want.accepted() && !want.preference() && intent.equals(want.intent())
                    && (placeId == null || want.exactPlace() && want.placeIds().contains(placeId))
                    && java.util.Objects.equals(meal, want.meal()) && java.util.Objects.equals(food, want.food());
        }
    }

    public TripConditions withConfirmation(Confirmation value) {
        return new TripConditions(wants, cityDays, avoid, lowMobility, transport, arrival, departure, pace,
                chosenPlaceIds, layout, value);
    }

    public TripConditions {
        chosenPlaceIds = chosenPlaceIds == null ? Set.of() : Set.copyOf(chosenPlaceIds);
        layout = layout == null ? Layout.NONE : layout;
    }

    public TripConditions(List<Want> wants, Map<String, Integer> cityDays, List<PlaceRestriction> avoid,
                          boolean lowMobility, String transport, LocalTime arrival, LocalTime departure,
                          String pace, Set<Long> chosenPlaceIds) {
        this(wants, cityDays, avoid, lowMobility, transport, arrival, departure, pace, chosenPlaceIds, Layout.NONE);
    }

    /**
     * @param radiusKm 이 거리 안의 활동을 그 지역에 간 것으로 본다
     * @param rangeKm  이 거리 안의 숙소와 구간 출발지를 그 도시 것으로 본다. 도시 둘레 숙소를 넣으려고 radiusKm보다 넓다
     */
    public record Area(String name, double lat, double lng, double radiusKm, double rangeKm,
                       String region, String parent, String kind) {
        public Area(String name, double lat, double lng, double radiusKm, double rangeKm, String region, String parent) {
            this(name, lat, lng, radiusKm, rangeKm, region, parent, null);
        }

        public Area(String name, double lat, double lng, double radiusKm, double rangeKm) {
            this(name, lat, lng, radiusKm, rangeKm, null, null);
        }

        /** 상위 여행지는 함께 다니는 권역이다. 두 도시의 반경이 겹쳐도 숙박 도시를 바꿀 수 없다. */
        public boolean coversNight(PlaceCandidate place, java.util.Collection<Area> tripAreas) {
            if (!coversPlace(place)) return false;
            if (region == null || place.region() == null || region.equals(place.region())) return true;
            return tripAreas.stream().noneMatch(other -> place.region().equals(other.region())
                    && (java.util.Objects.equals(parent, other.parent())
                    || ("city".equals(kind) && "city".equals(other.kind()))));
        }

        /** 좌표를 모르면 아주 먼 곳으로 본다. */
        public double kmTo(double[] at) {
            return at == null ? Double.MAX_VALUE : GeoUtils.haversine(at, new double[]{lat, lng});
        }

        /** 그 도시의 숙소·구간 출발지로 볼 만큼 가까운지. */
        public boolean covers(double[] at) {
            return kmTo(at) <= rangeKm;
        }

        public boolean coversPlace(PlaceCandidate place) {
            return place != null && place.latitude() != null && place.longitude() != null
                    && covers(new double[]{place.latitude().doubleValue(), place.longitude().doubleValue()});
        }
    }

    /** @param mode 그 지역에서 다니는 방법(walk·car·transit·taxi·any) */
    public record AreaMode(Area area, String mode) {}

    public record Endpoint(long placeId, String name) {}

    public record Endpoints(Endpoint arrival, Endpoint departure) {
        public static final Endpoints NONE = new Endpoints(null, null);
    }

    /** 운행 경로와 날짜를 검증할 도시·구역 사이의 이동 요구. */
    public record Transfer(String text, int day, Area from, Area to, boolean rail) {}

    /**
     * @param visitAreas 활동이 하나 이상 있어야 하는 지역
     * @param nights     밤(1부터)마다 묵어야 하는 도시
     * @param modes      지역별 이동 방법. 말한 순서다
     */
    public record Layout(List<Area> visitAreas, Map<Integer, Area> nights, List<AreaMode> modes,
                         List<Transfer> transfers, Endpoints endpoints) {
        public Layout(List<Area> visitAreas, Map<Integer, Area> nights, List<AreaMode> modes) {
            this(visitAreas, nights, modes, List.of());
        }

        public Layout(List<Area> visitAreas, Map<Integer, Area> nights, List<AreaMode> modes, List<Transfer> transfers) {
            this(visitAreas, nights, modes, transfers, Endpoints.NONE);
        }

        public static final Layout NONE = new Layout(List.of(), Map.of(), List.of());

        public Layout {
            visitAreas = visitAreas == null ? List.of() : List.copyOf(visitAreas);
            nights = nights == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(nights));
            modes = modes == null ? List.of() : List.copyOf(modes);
            transfers = transfers == null ? List.of() : List.copyOf(transfers);
            endpoints = endpoints == null ? Endpoints.NONE : endpoints;
        }

        public String modeAt(double[] at, String fallback) {
            return TripConditions.modeAt(modes, at, fallback);
        }
    }

    /**
     * 좌표가 든 지역 가운데 가장 가까운 지역의 이동 방법. 말한 지역 밖이면 fallback이다. 짓기와 검사가 이 판정 하나를
     * 같이 써야 같은 구간을 두고 수단과 거리 상한이 갈리지 않는다.
     */
    public static String modeAt(List<AreaMode> modes, double[] at, String fallback) {
        if (at == null) return fallback;
        AreaMode best = null;
        double bestKm = Double.MAX_VALUE;
        for (AreaMode m : modes) {
            double km = m.area().kmTo(at);
            if (km <= m.area().rangeKm() && km < bestKm) {
                best = m;
                bestKm = km;
            }
        }
        return best == null ? fallback : best.mode();
    }

    public TripConditions(List<Want> wants, Map<String, Integer> cityDays, List<PlaceRestriction> avoid,
                          boolean lowMobility, String transport, LocalTime arrival, LocalTime departure,
                          String pace) {
        this(wants, cityDays, avoid, lowMobility, transport, arrival, departure, pace, Set.of());
    }

    /** 요구를 일정에 넣을 수 있는지. 사용자가 그 요구를 원하는지와 따로 본다. */
    public enum Reach {
        /** 채울 장소를 데이터에서 찾았고 넣을 날도 있다. */
        PLACEABLE,
        /** 채울 장소를 데이터에서 찾지 못했다. 그런 곳이 없다는 뜻이 아니다. */
        NOT_FOUND,
        /** 날짜·도착·출발·해 뜨고 지는 시각으로 넣을 날이 없다. */
        NO_SLOT
    }

    public VisitFacts visitFacts(Long placeId, VisitFacts facts) {
        if (placeId == null || facts == null || facts.seasonalHours().isEmpty()) return facts;
        var experiences = wants.stream().filter(w -> w.placeIds().contains(placeId))
                .map(Want::text).filter(java.util.Objects::nonNull).toList();
        return facts.forExperiences(experiences);
    }

    /** 일차는 여행 시작일 기준이며 시간은 현지 자정부터의 분이다. 편집 중 원문을 다시 해석하지 않는다. */
    public record VisitScope(Set<Integer> days, boolean daily, int minimum, Integer maximum, boolean distinct,
                             Integer minute, String timeQualifier, Integer earliest, Integer latest,
                             Integer latestEnd, boolean invalidTime, Integer earliestEnd,
                             Set<Integer> startChoices, boolean anyDay, TimeState timeState,
                             Map<Integer, Set<Integer>> startsByDay) {
        public VisitScope(Set<Integer> days, boolean daily, int minimum, Integer maximum, boolean distinct,
                          Integer minute, String timeQualifier, Integer earliest, Integer latest,
                          Integer latestEnd, boolean invalidTime, Integer earliestEnd, Set<Integer> startChoices,
                          boolean anyDay, TimeState timeState) {
            this(days, daily, minimum, maximum, distinct, minute, timeQualifier, earliest, latest, latestEnd,
                    invalidTime, earliestEnd, startChoices, anyDay, timeState, Map.of());
        }

        public enum TimeState { UNSPECIFIED, RESOLVED, AMBIGUOUS, CONFLICT, UNPARSED }

        public VisitScope(Set<Integer> days, boolean daily, int minimum, Integer maximum, boolean distinct,
                          Integer minute, String timeQualifier, Integer earliest, Integer latest,
                          Integer latestEnd, boolean invalidTime, Integer earliestEnd, Set<Integer> startChoices,
                          boolean anyDay) {
            this(days, daily, minimum, maximum, distinct, minute, timeQualifier, earliest, latest,
                    latestEnd, invalidTime, earliestEnd, startChoices, anyDay, null);
        }

        public VisitScope(Set<Integer> days, boolean daily, int minimum, Integer maximum, boolean distinct,
                          Integer minute, String timeQualifier, Integer earliest, Integer latest) {
            this(days, daily, minimum, maximum, distinct, minute, timeQualifier, earliest, latest, null, false, null, null, false);
        }

        public VisitScope {
            if (timeState == null) {
                timeState = invalidTime ? TimeState.UNPARSED
                        : earliest != null || latest != null || earliestEnd != null || latestEnd != null
                        ? TimeState.RESOLVED : TimeState.UNSPECIFIED;
            }
            invalidTime |= timeState != TimeState.UNSPECIFIED && timeState != TimeState.RESOLVED;
            days = days == null ? Set.of() : Set.copyOf(days);
            startsByDay = startsByDay == null ? Map.of() : startsByDay.entrySet().stream()
                    .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> Set.copyOf(e.getValue())));
            if (!startsByDay.isEmpty()) {
                var union = startsByDay.values().stream().flatMap(Set::stream).collect(java.util.stream.Collectors.toSet());
                if (!days.equals(startsByDay.keySet()) || !union.equals(startChoices)
                        || startsByDay.values().stream().anyMatch(Set::isEmpty)
                        || union.stream().anyMatch(m -> m < 0 || m >= 1440)) {
                    throw new IllegalArgumentException("일차별 입장 시각 불일치");
                }
            }
            // 구형 단일 시각과 확정된 선택지 없음은 구분한다.
            if (startChoices != null) {
                startChoices = Set.copyOf(startChoices);
                if (!startChoices.isEmpty() && latest == null) throw new IllegalArgumentException("방문 선택 시각 상한 누락");
            }
        }

        /** 직접 옮긴 일차는 재배치에만 적용한다. 명시한 일차·매일 조건과 시각 범위를 덮어쓰지 않는다. */
        public VisitScope forPlacement(Set<Integer> keptDays) {
            if (keptDays == null || keptDays.isEmpty() || !days.isEmpty() || daily || anyDay) return this;
            return new VisitScope(keptDays, false, minimum, maximum, distinct, minute, timeQualifier,
                    earliest, latest, latestEnd, invalidTime, earliestEnd, startChoices, false, timeState);
        }

        public boolean permitsDay(int day) {
            return days.isEmpty() || days.contains(day);
        }

        public boolean requiresDay(int day) {
            return daily || !anyDay && days.contains(day);
        }

        public boolean timed() {
            return earliest != null || latest != null || earliestEnd != null || latestEnd != null
                    || invalidTime || startChoices != null && !startChoices.isEmpty();
        }

        public boolean countMet(long visits) {
            return visits >= minimum && (maximum == null || visits <= maximum);
        }

        public boolean restricted() {
            return !days.isEmpty() || daily || minimum > 1 || maximum != null || timed();
        }

        /** 일차와 시각을 묶어 검사한다. 날짜 없는 호출은 결합 선택을 증명할 수 없다. */
        public boolean includes(int day, int start, int end) {
            return permitsDay(day) && inWindow(start, end)
                    && (startsByDay.isEmpty() || startsByDay.getOrDefault(day, Set.of()).contains(start));
        }

        public Set<Integer> choicesOn(int day) {
            return startsByDay.isEmpty() ? (startChoices == null ? Set.of() : startChoices)
                    : startsByDay.getOrDefault(day, Set.of());
        }

        public boolean includesTime(int start) {
            return includesTime(start, start);
        }

        public boolean includesTime(int start, int end) {
            return startsByDay.isEmpty() && inWindow(start, end);
        }

        private boolean inWindow(int start, int end) {
            return !invalidTime && end >= start && (earliest == null || start >= earliest)
                    && (latest == null || start <= latest)
                    && (startChoices == null || startChoices.isEmpty() || startChoices.contains(start))
                    && (earliestEnd == null || end >= earliestEnd) && (latestEnd == null || end <= latestEnd);
        }
    }

    /** 원문에서 확인한 의미만 저장한다. 장소 ID·메뉴·끼니·수락 여부는 Want의 기존 필드가 소유한다. */
    public record Intent(String id, Origin origin, Action action, String target, String venue,
                         List<String> alternatives, Integer minimumMinutes, String after, VisitScope scope,
                         Integer maximumMinutes, Integer preferredMinutes) {
        public Intent(String id, Origin origin, Action action, String target, String venue,
                      List<String> alternatives, Integer minimumMinutes, String after, VisitScope scope,
                      Integer maximumMinutes) {
            this(id, origin, action, target, venue, alternatives, minimumMinutes, after, scope, maximumMinutes, null);
        }

        public Intent(String id, Origin origin, Action action, String target, String venue,
                      List<String> alternatives, Integer minimumMinutes, String after, VisitScope scope) {
            this(id, origin, action, target, venue, alternatives, minimumMinutes, after, scope, null);
        }

        public boolean permitsDuration(int minutes) {
            return (minimumMinutes == null || minutes >= minimumMinutes)
                    && (maximumMinutes == null || minutes <= maximumMinutes);
        }

        public Intent(String id, Origin origin, Action action, String target, String venue,
                      List<String> alternatives, Integer minimumMinutes, String after) {
            this(id, origin, action, target, venue, alternatives, minimumMinutes, after, null);
        }

        public Intent withScope(VisitScope value) {
            return new Intent(id, origin, action, target, venue, alternatives, minimumMinutes, after, value, maximumMinutes, preferredMinutes);
        }

        public enum Action { VISIT, EAT, EXPERIENCE, UNRESOLVED }
        public enum Origin { USER_TEXT, SELECTED_PLACE, REQUEST_FIELD, EXPECTATION }

        public Intent {
            alternatives = alternatives == null ? List.of() : List.copyOf(alternatives);
        }
    }

    /**
     * @param text     요청에 쓴 말("성산일출봉 일출", "고등어회")
     * @param timing   sunrise·evening. 시각이 없는 요청이면 null
     * @param satisfy  기존 일정에 저장된 추천 이름. 사용자 근거가 있는 요구의 판정에는 사용하지 않는다
     * @param food     먹어야 하는 음식. 확정 조건은 같은 방문의 메뉴 근거를 확인한다
     * @param reach    넣을 수 있는지. null이면 {@link Reach#PLACEABLE}
     * @param required 사용자가 꼭 갈 곳·꼭 할 경험으로 직접 정한 요구인지. 초안이 요청 문장에서 읽은 요구는 false다
     * @param accepted 넣지 못한다는 것을 대화에서 듣고도 그대로 진행하기로 했는지
     * @param localNames 채우는 장소의 현지어 표기. 장소 원래 이름과 정확히 같을 때만 채운 것으로 본다
     * @param foodAliases 기존 일정에 저장된 음식 표기. 새 확정 조건은 모델이 제안한 별칭을 사용하지 않는다
     * @param placeIds 연결기가 이 요구로 찾은 장소. 이름이 다르게 적힌 대표 행(긴린코 → Lake Kinrin)도 이 id로 채운다
     */
    public record Want(String text, String timing, List<String> satisfy, String food, Reach reach,
                       boolean required, boolean accepted, List<String> localNames, List<String> foodAliases,
                       Set<Long> placeIds, boolean exactPlace, String meal, boolean preference, Intent intent) {

        // 이전 PlanContext와 기존 생성자에는 명시적 근거가 없다. 읽을 때 추론으로 채우지 않는다.
        public Want(String text, String timing, List<String> satisfy, String food, Reach reach,
                    boolean required, boolean accepted, List<String> localNames, List<String> foodAliases,
                    Set<Long> placeIds, boolean exactPlace, String meal, boolean preference) {
            this(text, timing, satisfy, food, reach, required, accepted, localNames, foodAliases,
                    placeIds, exactPlace, meal, preference, null);
        }

        /** 이전 저장본은 선택이라는 근거가 없으므로 원래 판정을 유지한다. */
        public Want(String text, String timing, List<String> satisfy, String food, Reach reach,
                    boolean required, boolean accepted, List<String> localNames, List<String> foodAliases,
                    Set<Long> placeIds, boolean exactPlace, String meal) {
            this(text, timing, satisfy, food, reach, required, accepted, localNames, foodAliases,
                    placeIds, exactPlace, meal, false);
        }

        public Want {
            preference = preference && !required && !exactPlace && !accepted;
            reach = reach == null ? Reach.PLACEABLE : reach;
            localNames = localNames == null ? List.of() : List.copyOf(localNames);
            foodAliases = foodAliases == null ? List.of() : List.copyOf(foodAliases);
            placeIds = placeIds == null ? Set.of() : Set.copyOf(placeIds);
        }

        public Want(String text, String timing, List<String> satisfy, String food, Reach reach,
                    boolean required, boolean accepted, List<String> localNames, List<String> foodAliases,
                    Set<Long> placeIds) {
            this(text, timing, satisfy, food, reach, required, accepted, localNames, foodAliases, placeIds, false, null);
        }

        public Want(String text, String timing, List<String> satisfy, String food, Reach reach,
                    boolean required, boolean accepted, List<String> localNames, List<String> foodAliases) {
            this(text, timing, satisfy, food, reach, required, accepted, localNames, foodAliases, Set.of());
        }

        public Want(String text, String timing, List<String> satisfy, String food, Reach reach,
                    boolean required, boolean accepted) {
            this(text, timing, satisfy, food, reach, required, accepted, List.of(), List.of());
        }

        public Want(String text, String timing, List<String> satisfy, String food) {
            this(text, timing, satisfy, food, Reach.PLACEABLE, false, false);
        }
    }
}
