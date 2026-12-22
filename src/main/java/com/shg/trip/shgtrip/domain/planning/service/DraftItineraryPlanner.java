package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.SessionWindow;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.name.LocalNameCheck;
import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.planning.dto.AlternativeData;
import com.shg.trip.shgtrip.domain.planning.dto.DraftEdit;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.TripCities;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput.CompanionType;
import com.shg.trip.shgtrip.domain.planning.service.PlaceCategoryConstants.SearchRole;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.shg.trip.shgtrip.domain.planning.service.CandidateGeo.coordsOf;

/**
 * 장소 이름으로 쓴 초안을 일정으로 만든다. 이름은 DB에 잇고, 이름이 아닌 끼니·카페와 숙소는 그날 동선 근처에서 고르고,
 * 하루마다 {@link DayBuilder}로 시각을 정한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DraftItineraryPlanner {

    /** 이름 없는 끼니·카페를 찾는 반경. 도보는 걸어갈 만한 거리, 차는 한 동네를 넘는 거리. */
    private static final double WALK_SEARCH_KM = 1.5;
    /** 식사 가능 시간이 확인된 저녁 대안을 우선할 범위. 직전 방문에서 짧게 걸을 수 있어야 한다. */
    private static final double NEARBY_DINNER_KM = 0.4;
    private static final double TRANSIT_SEARCH_KM = 3.0;
    private static final double CAR_SEARCH_KM = 4.0;
    private static final double LODGING_SEARCH_KM = 6.0;
    private static final double LODGING_ALTERNATIVE_KM = 3.0;
    private static final int LODGING_LIMIT = 20;
    /** 도시 하나를 덮는 반경. 동선 가까운 숙소를 모두 놓쳤을 때 마지막으로 찾는 범위다. */
    private static final double CITY_WIDE_LODGING_KM = 30.0;
    /** 숙소 자리 조건을 넓혀 찾는 끝. 공항에서 가까운 도시(신치토세→삿포로) 거리다. */
    private static final double NEED_WIDEN_KM = 60.0;
    private static final int SEARCH_LIMIT = 40;
    private static final LocalTime DEFAULT_START = LocalTime.of(9, 30);
    private static final LocalTime SLOW_START = LocalTime.of(10, 0);
    private static final LocalTime LODGING_BY = LocalTime.of(22, 0);
    private static final LocalTime SLOW_LODGING_BY = LocalTime.of(21, 30);
    /** 출발 시각을 모르는 마지막 날의 끝. 사람이 짠 일정은 이른 오후에 출발지 근처에서 끝난다. */
    static final LocalTime LAST_DAY_END = LocalTime.of(17, 0);
    private static final int ARRIVAL_LEAD = 30;
    private static final double GATEWAY_LODGING_RADIUS_KM = 30;
    static final String ARRIVAL_STAY_NOTICE = "1일차 밤은 공항 쪽에서 쉬고 다음 날 여행지로 이동해요.";
    /** 점심을 넣을 수 있는 가장 늦은 하루 시작. */
    private static final int LUNCH_LATEST = 13 * 60 + 30;
    /** 음식 이름이 든 식당은 근처 반경의 이 배수까지 찾는다. 요청한 음식이 동선에서 조금 먼 것은 감수한다. */
    private static final double DISH_RADIUS_FACTOR = 2.0;
    /** 끼니를 찾는 반경을 넓히는 최대 배수. */
    private static final int MAX_MEAL_WIDEN = 4;
    /** 요청한 음식을 찾는 거리. 한 도시 안이면 다 닿는다. */
    private static final double WANTED_DISH_KM = 15.0;
    /** 숙소를 옮기는 거리. 하루만 옮기면 짐을 들고 오가는 비용이 이동 절약보다 커서 두 밤 이상 묵을 곳만 옮긴다. */
    private static final double LODGING_SPLIT_KM = 10;
    /** 여행 예산 중 숙소에 쓰는 몫. 국내외 자유여행 지출에서 숙박이 차지하는 대략의 비중이다. */
    private static final double LODGING_BUDGET_SHARE = 0.5;
    /** 한 밤 예산을 이만큼 넘을 때마다 숙소를 1km 먼 것처럼 본다. */
    private static final long WON_PER_LODGING_KM = 10_000;
    private static final double CAR_LODGING_SPLIT_KM = 25;
    private static final int MIN_NIGHTS_TO_MOVE = 2;
    /** 일반 여행자가 묵기 어렵거나 동선에서 외진 숙소. */
    private static final java.util.regex.Pattern REMOTE_LODGING = java.util.regex.Pattern.compile(
            "골프텔|골프장|컨트리클럽|CC|연수원|수련원|기숙사|교육원");
    private static final java.util.regex.Pattern TRAIL_SHELTER = java.util.regex.Pattern.compile(
            "小屋$|대피소$|산악대피소|mountain hut|wilderness hut|alpine shelter",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    /** 숙소 분류로 적재된 구역 이름("보문관광단지"). 예약할 수 있는 숙소가 아니다. */
    private static final java.util.regex.Pattern LODGING_DISTRICT = java.util.regex.Pattern.compile(
            "관광단지$|관광특구$|단지$|휴양지$|지구$");
    private static final java.util.regex.Pattern NIGHT_WORDS = java.util.regex.Pattern.compile(
            "야경|야시장|야간|밤바다|포차|빅오쇼|BIG-O|불꽃|야행");
    /** 어두우면 볼 것이 없는 자연 야외. 케이블카·전망대·다리처럼 밤에 가는 명소는 넣지 않는다. */
    private static final java.util.regex.Pattern NATURE_OUTDOOR = java.util.regex.Pattern.compile(
            "Beach|Park|Mountain|Trail|Island|Waterfall|Garden|Forest|Volcano|Nature Preserve");

    /** 식당으로 적재됐지만 한 끼가 아닌 간식·포장 가게. 요청한 음식이 아니면 끼니 칸에 두지 않는다. */
    private static final java.util.regex.Pattern SNACK_SHOP = java.util.regex.Pattern.compile(
            "꽈배기|떡집|모찌|닭강정|도넛|도나스|호떡|십원빵|고로케|핫도그|마카롱|와플|붕어빵|젤라또|만쥬|어묵|製菓|和菓子|洋菓子");

    private static final java.util.regex.Pattern DELIVERY_ONLY = java.util.regex.Pattern.compile(
            "배달\\s*전문|배달\\s*전용|配食|宅配専門|delivery[ -]only|ghost kitchen", java.util.regex.Pattern.CASE_INSENSITIVE);

    static boolean snackOnly(String name) {
        return name == null || SNACK_SHOP.matcher(name).find() || DELIVERY_ONLY.matcher(name).find();
    }

    /** 현지 식당·카페를 찾는 요청에서 전국 체인은 뒤로 미룬다. */
    private static final java.util.regex.Pattern CHAIN = java.util.regex.Pattern.compile(
            "스타벅스|투썸|엔젤리너스|이디야|메가(MGC)?커피|빽다방|공차|할리스|파스쿠찌|커피빈|탐앤탐스|폴바셋|컴포즈|설빙|배스킨|던킨|"
                    + "롯데리아|맥도날드|버거킹|맘스터치|BHC|BBQ|교촌|bhc|starbucks|twosome");

    private final DraftPlaceResolver resolver;
    private final VectorSearchQueryService vectorSearch;
    private final CandidateSupplement candidateSupplement;
    private final PlaceFactsReader factsReader;
    private final TripHubs hubs;
    private final TripRoutes tripRoutes;

    /**
     * @param cities           여행 도시. 비어 있지 않고, 첫 도시에서 여행을 시작한다
     * @param arrival          첫날 도착 시각. null이면 평소 시작 시각
     * @param departure        마지막 날 출발 시각. null이면 이른 오후에 끝낸다
     * @param arrivalHub       요청이 정한 도착 허브. null이면 첫 도시의 주 허브다
     * @param departureHub     요청이 정한 출발 허브. null이면 마지막 도시의 주 허브다
     * @param mustDo           요청에 따로 적힌 꼭 할 것. 초안 요청 문장에 쓴다
     * @param userWants        요청 구조화 필드의 요구. 초안이 빠뜨려도 지킨다
     * @param pinned           요구 id마다 사용자가 고른 장소. 이름으로 다시 찾지 않는다
     * @param bookedLodging    예약한 숙소. 그 도시의 밤은 모두 여기서 묵는다. 없으면 null
     * @param lodgingNeeds     밤(1부터)마다 숙소가 있어야 하는 곳. 시각이 있는 요구에서 나온다
     * @param eveningTransfers 저녁에 다음 도시로 옮겨 그 도시에서 자는 날(1부터)
     * @param layout           사용자가 말한 방문 지역·숙박 순서·지역별 이동 방법
     */
    public record Request(VectorEnrichedInput input, DraftPlan draft, List<Destination> cities,
                          LocalTime arrival, LocalTime departure, PlaceCandidate arrivalHub,
                          PlaceCandidate departureHub, List<String> mustDo, List<UserWant> userWants,
                          Map<String, PlaceCandidate> pinned, PlaceCandidate bookedLodging, TripExclusions exclusions,
                          Map<Integer, LodgingNeed> lodgingNeeds, Set<Integer> eveningTransfers,
                          List<String> avoidPlaceNames, Layout layout, List<Reservation> reservations, TripConditions conditions,
                          List<String> explicitWishLists, boolean revising,
                          Map<String, VisitChoices> visitChoices, Map<Long, Set<Integer>> keptDays,
                          Map<String, TripConditions.Intent> visitIntents,
                          Map<String, TripConditions.Intent> confirmedIntents) {

        public Request(VectorEnrichedInput input, DraftPlan draft, List<Destination> cities,
                       LocalTime arrival, LocalTime departure, PlaceCandidate arrivalHub,
                       PlaceCandidate departureHub, List<String> mustDo, List<UserWant> userWants,
                       Map<String, PlaceCandidate> pinned, PlaceCandidate bookedLodging, TripExclusions exclusions,
                       Map<Integer, LodgingNeed> lodgingNeeds, Set<Integer> eveningTransfers,
                       List<String> avoidPlaceNames, Layout layout, List<Reservation> reservations, TripConditions conditions,
                       List<String> explicitWishLists, boolean revising) {
            this(input, draft, cities, arrival, departure, arrivalHub, departureHub, mustDo, userWants, pinned,
                    bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames, layout, reservations,
                    conditions, explicitWishLists, revising, Map.of(), Map.of(), Map.of(), Map.of());
        }


        public Request(VectorEnrichedInput input, DraftPlan draft, List<Destination> cities,
                       LocalTime arrival, LocalTime departure, PlaceCandidate arrivalHub,
                       PlaceCandidate departureHub, List<String> mustDo, List<UserWant> userWants,
                       Map<String, PlaceCandidate> pinned, PlaceCandidate bookedLodging, TripExclusions exclusions,
                       Map<Integer, LodgingNeed> lodgingNeeds, Set<Integer> eveningTransfers,
                       List<String> avoidPlaceNames, Layout layout, List<Reservation> reservations, TripConditions conditions,
                       List<String> explicitWishLists) {
            this(input, draft, cities, arrival, departure, arrivalHub, departureHub, mustDo, userWants, pinned,
                    bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames, layout, reservations,
                    conditions, explicitWishLists, false);
        }

        public Request(VectorEnrichedInput input, DraftPlan draft, List<Destination> cities,
                       LocalTime arrival, LocalTime departure, PlaceCandidate arrivalHub, PlaceCandidate departureHub,
                       List<String> mustDo, List<UserWant> userWants, Map<String, PlaceCandidate> pinned,
                       PlaceCandidate bookedLodging, TripExclusions exclusions, Map<Integer, LodgingNeed> lodgingNeeds,
                       Set<Integer> eveningTransfers, List<String> avoidPlaceNames, Layout layout, List<Reservation> reservations) {
            this(input, draft, cities, arrival, departure, arrivalHub, departureHub, mustDo, userWants, pinned,
                    bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames, layout, reservations, null, List.of());
        }

        public Request(VectorEnrichedInput input, DraftPlan draft, List<Destination> cities, LocalTime arrival,
                       LocalTime departure, PlaceCandidate arrivalHub, PlaceCandidate departureHub, List<String> mustDo,
                       List<UserWant> userWants, Map<String, PlaceCandidate> pinned, PlaceCandidate bookedLodging,
                       TripExclusions exclusions, Map<Integer, LodgingNeed> lodgingNeeds,
                       Set<Integer> eveningTransfers, List<String> avoidPlaceNames) {
            this(input, draft, cities, arrival, departure, arrivalHub, departureHub, mustDo, userWants, pinned,
                    bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames, Layout.NONE);
        }

        public Request(VectorEnrichedInput input, DraftPlan draft, List<Destination> cities, LocalTime arrival,
                       LocalTime departure, PlaceCandidate arrivalHub, PlaceCandidate departureHub, List<String> mustDo,
                       List<UserWant> userWants, Map<String, PlaceCandidate> pinned, PlaceCandidate bookedLodging,
                       TripExclusions exclusions, Map<Integer, LodgingNeed> lodgingNeeds, Set<Integer> eveningTransfers,
                       List<String> avoidPlaceNames, Layout layout) {
            this(input, draft, cities, arrival, departure, arrivalHub, departureHub, mustDo, userWants, pinned,
                    bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames, layout, List.of());
        }

        public Request {
            explicitWishLists = explicitWishLists == null ? List.of() : List.copyOf(explicitWishLists);
            visitChoices = visitChoices == null ? Map.of() : Map.copyOf(visitChoices);
            visitIntents = visitIntents == null ? Map.of() : Map.copyOf(visitIntents);
            confirmedIntents = confirmedIntents == null ? Map.of() : Map.copyOf(confirmedIntents);
            keptDays = keptDays == null ? Map.of() : Map.copyOf(keptDays);
            reservations = reservations == null ? List.of() : List.copyOf(reservations);
            layout = layout == null ? Layout.NONE : layout;
            if (cities == null || cities.isEmpty()) throw new IllegalArgumentException("여행 도시가 없다");
            cities = List.copyOf(cities);
            mustDo = mustDo == null ? List.of() : List.copyOf(mustDo);
            userWants = userWants == null ? List.of() : List.copyOf(userWants);
            pinned = pinned == null ? Map.of() : Map.copyOf(pinned);
            exclusions = exclusions == null ? TripExclusions.NONE : exclusions;
            lodgingNeeds = lodgingNeeds == null ? Map.of() : lodgingNeeds;
            eveningTransfers = eveningTransfers == null ? Set.of() : eveningTransfers;
            avoidPlaceNames = avoidPlaceNames == null ? List.of() : List.copyOf(avoidPlaceNames);
        }

        TripConditions.Intent forPlacement(TripConditions.Intent intent, PlaceCandidate place) {
            if (keptDays.isEmpty() || intent == null || intent.scope() == null || place == null
                    || place.placeId() == null) return intent;
            var scope = intent.scope().forPlacement(keptDays.get(place.placeId()));
            return scope == intent.scope() ? intent : intent.withScope(scope);
        }

        public Request withInput(VectorEnrichedInput newInput) {
            return new Request(newInput, draft, cities, arrival, departure, arrivalHub, departureHub, mustDo,
                    userWants, pinned, bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames,
                    layout, reservations, conditions, explicitWishLists, revising, visitChoices, keptDays, visitIntents, confirmedIntents);
        }

        public Request withDraft(DraftPlan newDraft) {
            return new Request(input, newDraft, cities, arrival, departure, arrivalHub, departureHub, mustDo,
                    userWants, pinned, bookedLodging, exclusions, lodgingNeeds, eveningTransfers, avoidPlaceNames,
                    layout, reservations, conditions, explicitWishLists, revising, visitChoices, keptDays, visitIntents, confirmedIntents);
        }

        public Request with(DraftPlan newDraft, Map<String, PlaceCandidate> newPinned,
                            Map<Integer, LodgingNeed> needs, Set<Integer> transfers, TripConditions conditions) {
            return with(newDraft, newPinned, needs, transfers, conditions, visitChoices, visitIntents);
        }

        public Request with(DraftPlan newDraft, Map<String, PlaceCandidate> newPinned,
                            Map<Integer, LodgingNeed> needs, Set<Integer> transfers, TripConditions conditions,
                            Map<String, VisitChoices> visitChoices, Map<String, TripConditions.Intent> visitIntents) {
            return new Request(input, newDraft, cities, arrival, departure, arrivalHub, departureHub, mustDo,
                    userWants, newPinned, bookedLodging, exclusions, needs, transfers, avoidPlaceNames, layout, reservations, conditions, explicitWishLists, revising, visitChoices, keptDays, visitIntents, confirmedIntents);
        }

        /** 도시 한국어 이름. 초안 이름 앞의 도시명을 떼는 데 쓴다. */
        public List<String> cityNames() {
            return cities.stream().map(Destination::nameKo).toList();
        }

        public double[] cityCenter() {
            return new double[]{cities.get(0).lat(), cities.get(0).lng()};
        }

        public String country() {
            return cities.get(0).country();
        }
    }

    record Reservation(VisitReservation spec, PlaceCandidate place) {}

    record VisitChoices(List<PlaceCandidate> candidates, Set<Long> identities) {
        VisitChoices {
            candidates = List.copyOf(candidates);
            identities = Set.copyOf(identities);
        }
    }

    /**
     * 요청 구조화 필드(꼭 할 경험·고른 장소)의 요구.
     *
     * @param place  가야 하는 장소 이름이나 지역 낱말. 없으면 null
     * @param time   sunrise·morning·evening. 시각이 상관없으면 null
     * @param pinned 사용자가 고른 장소. 이름으로 찾을 때는 null
     * @param accepted 넣지 못한다는 것을 대화에서 듣고도 그대로 진행하기로 한 요구
     */
    public record UserWant(String text, String place, String time, PlaceCandidate pinned, boolean accepted,
                           boolean exactPlace, String dish, String meal, TripConditions.Intent intent) {
        public UserWant(String text, String place, String time, PlaceCandidate pinned, boolean accepted,
                        boolean exactPlace, String dish, String meal) {
            this(text, place, time, pinned, accepted, exactPlace, dish, meal, null);
        }

        TripConditions.VisitScope scope(LocalDate start, int days) {
            return intent != null && intent.scope() != null ? intent.scope() : WantMatcher.visitScope(text, start, days);
        }

        UserWant withIntent(TripConditions.Intent value) {
            return new UserWant(text, place, time, pinned, accepted, exactPlace, dish, meal, value);
        }

        public UserWant(String text, String place, String time, PlaceCandidate pinned, boolean accepted) {
            this(text, place, time, pinned, accepted, pinned != null, null, null);
        }

        boolean requiresIdentity() {
            return exactPlace || pinned != null;
        }

        UserWant withPin(PlaceCandidate candidate) {
            return new UserWant(text, place, time, candidate, accepted, exactPlace, dish, meal, intent);
        }

        public UserWant(String text, String place, String time, PlaceCandidate pinned) {
            this(text, place, time, pinned, false);
        }
    }

    /**
     * 사용자가 말한 여행 뼈대를 여행지 목록의 도시로 옮긴 것.
     *
     * @param visitAreas 들를 지역. 모두 활동이 하나 이상 있어야 한다
     * @param nights     밤(1부터)마다 묵을 도시. 계획이 없는 밤은 빠져 있다
     * @param modes      말한 지역마다 이동 방법(walk·car·transit·taxi·any)
     * @param areaModes  modes를 검사와 같은 지역 범위로 옮긴 것
     * @param areas      말한 지역 전부(들를 곳·묵을 곳·이동 방법을 말한 곳)와 그 범위
     */
    public record Layout(List<Destination> visitAreas, Map<Integer, Destination> nights,
                         Map<Destination, String> modes, List<TripConditions.AreaMode> areaModes,
                         Map<Destination, TripConditions.Area> areas, List<TripConditions.Transfer> transfers,
                         TripConditions.Endpoints endpoints) {
        public static final Layout NONE = new Layout(List.of(), Map.of(), Map.of());

        /** 구간마다 부르는 판정이라 지역 범위를 만들 때 한 번 계산해 둔다. */
        public Layout(List<Destination> visitAreas, Map<Integer, Destination> nights, Map<Destination, String> modes) {
            this(visitAreas, nights, modes, List.of());
        }

        public Layout(List<Destination> visitAreas, Map<Integer, Destination> nights, Map<Destination, String> modes,
                      List<TripConditions.Transfer> transfers) {
            this(visitAreas, nights, modes, transfers, TripConditions.Endpoints.NONE);
        }

        public Layout(List<Destination> visitAreas, Map<Integer, Destination> nights, Map<Destination, String> modes,
                      List<TripConditions.Transfer> transfers, TripConditions.Endpoints endpoints) {
            this(visitAreas, nights, modes, null, null, transfers, endpoints);
        }

        public Layout {
            visitAreas = copy(visitAreas);
            nights = sortedNights(nights);
            modes = ordered(modes);
            transfers = transfers == null ? List.of() : List.copyOf(transfers);
            endpoints = endpoints == null ? TripConditions.Endpoints.NONE : endpoints;
            areaModes = modes.entrySet().stream()
                    .map(e -> new TripConditions.AreaMode(areaOf(e.getKey()), e.getValue())).toList();
            Map<Destination, TripConditions.Area> all = new LinkedHashMap<>();
            visitAreas.forEach(d -> all.put(d, areaOf(d)));
            nights.values().forEach(d -> all.putIfAbsent(d, areaOf(d)));
            modes.keySet().forEach(d -> all.putIfAbsent(d, areaOf(d)));
            areas = Collections.unmodifiableMap(all);
        }

        private static List<Destination> copy(List<Destination> list) {
            return list == null ? List.of() : List.copyOf(list);
        }

        private static Map<Integer, Destination> sortedNights(Map<Integer, Destination> nights) {
            return nights == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(nights));
        }

        // 프롬프트에 말한 순서대로 적는다.
        private static Map<Destination, String> ordered(Map<Destination, String> modes) {
            return modes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(modes));
        }

        public String modeAt(double[] at, String fallback) {
            return TripConditions.modeAt(areaModes, at, fallback);
        }

        /** 좌표가 든 말한 지역 가운데 가장 가까운 곳. 어디에도 들지 않으면 null이다. */
        public Destination areaAt(double[] at) {
            if (at == null) return null;
            Destination best = null;
            double bestKm = Double.MAX_VALUE;
            for (Map.Entry<Destination, TripConditions.Area> e : areas.entrySet()) {
                double km = e.getValue().kmTo(at);
                if (km <= e.getValue().rangeKm() && km < bestKm) {
                    best = e.getKey();
                    bestKm = km;
                }
            }
            return best;
        }
    }

    /**
     * 그 밤 숙소가 있어야 하는 범위.
     *
     * @param hard 지키지 못하면 일정이 성립하지 않는다(일출 전 걸어서 도착). 아니면 가까울수록 좋은 정도다
     */
    public record LodgingNeed(double[] center, double maxKm, boolean hard, String reason) {
    }

    /**
     * @param candidates 일정에 쓴 장소. index는 목록 위치(1부터)다
     * @param frames     날마다 지을 때 쓴 조건. 수정을 반영해 다시 지을 때 그대로 쓴다
     * @param placed     날마다 넣은 정류지(숙소·허브 제외)와 시작 시각
     * @param reasons    장소 id별로 그 경험을 넣은 이유. 일정에 남은 장소의 이유만 여행자에게 보인다
     * @param omissions  장소는 찾았지만 어느 날에도 넣지 못한 요청 장소
     * @param routes     이 일정의 경로 조회 묶음. 편집으로 다시 지을 때 같은 구간은 다시 묻지 않는다
     */
    public record Result(List<StepData> steps, List<PlaceCandidate> candidates, List<String> notes,
                         List<DayBuilder.Frame> frames, List<List<Placed>> placed, Map<Long, String> reasons,
                         List<Omission> omissions, TripRoutes.Session routes) {

        public Result(List<StepData> steps, List<PlaceCandidate> candidates, List<String> notes,
                      List<DayBuilder.Frame> frames, List<List<Placed>> placed, Map<Long, String> reasons,
                      List<Omission> omissions) {
            this(steps, candidates, notes, frames, placed, reasons, omissions, null);
        }
    }

    /** 요청 장소를 마지막으로 시도한 날과 그날 넣지 못한 이유. */
    public record Omission(int day, PlaceCandidate place, String reason, MissCause cause, DayBuilder.Stop stop) {
        public Omission(int day, PlaceCandidate place, String reason, MissCause cause) {
            this(day, place, reason, cause, null);
        }
    }

    /** 요청 장소를 넣지 못한 까닭의 갈래. 여행자에게 알릴 말과 평가가 이 갈래로 나눈다. */
    public enum MissCause { DEPARTURE, CLOSED, HOURS, TIME, DAYLIGHT, TRANSIT, ROUTE, OTHER }

    record Placed(DayBuilder.Stop stop, int at) {
    }

    private static final String[] WEEKDAYS = {"월", "화", "수", "목", "금", "토", "일"};
    private static final Map<CompanionType, String> COMPANION_LABELS = Map.of(
            CompanionType.SOLO, "혼자", CompanionType.COUPLE, "커플", CompanionType.FRIENDS, "친구",
            CompanionType.FAMILY, "가족", CompanionType.SENIOR, "부모님", CompanionType.UNKNOWN, "미정");
    private static final Map<String, String> PACE_LABELS = Map.of(
            "tight", "빡빡하게", "normal", "보통", "relaxed", "여유롭게");
    private static final Map<String, String> TRANSPORT_LABELS = Map.of(
            "car", "자동차", "walk", "도보(먼 곳은 대중교통)", "transit", "대중교통만(차 없음)", "taxi", "택시",
            "any", "대중교통 또는 상관없음");

    /** 초안 요청 문장. 날짜마다 요일·공휴일·일몰 시각을 적어, 모델이 휴관일과 해 지는 시각을 보고 순서를 정하게 한다. */
    public static String prompt(Request req) {
        VectorEnrichedInput input = req.input();
        double[] center = req.cityCenter();
        LocalTime arrival = req.arrival();
        LocalTime departure = req.departure();
        StringBuilder sb = new StringBuilder();
        sb.append("여행지: ").append(input.destination()).append('\n');
        if (!TripCalendar.isKorea(req.country())) {
            sb.append("나라: ").append(Destinations.countryNameKo(req.country())).append('\n');
        }
        sb.append("날짜: ");
        for (LocalDate d = input.startDate(); !d.isAfter(input.endDate()); d = d.plusDays(1)) {
            if (!d.equals(input.startDate())) sb.append(" / ");
            String holiday = TripCalendar.holidayName(req.country(), d);
            Integer sunset = SolarClock.sunset(d, center[0], center[1], req.country());
            sb.append(d).append('(').append(WEEKDAYS[d.getDayOfWeek().getValue() - 1])
                    .append(holiday == null ? "" : ", " + holiday).append(") 일몰 ")
                    .append(sunset == null ? "미확인" : ScheduleTimes.formatMinutes(sunset));
        }
        sb.append('\n');
        CompanionType companion = input.companionType() == null ? CompanionType.UNKNOWN : input.companionType();
        sb.append("동행: ").append(COMPANION_LABELS.get(companion));
        if (input.partySize() != null) sb.append(' ').append(input.partySize()).append("명");
        sb.append('\n');
        sb.append("페이스: ").append(PACE_LABELS.getOrDefault(Objects.toString(input.pace(), ""), "보통")).append('\n');
        String mix = FameMix.of(input.themes()).draftLine();
        if (mix != null) sb.append("장소 성향: ").append(mix).append('\n');
        sb.append("이동: ").append(TRANSPORT_LABELS.getOrDefault(Objects.toString(input.transportPref(), ""),
                "대중교통 또는 상관없음")).append('\n');
        layoutLines(req.layout(), sb);
        if (arrival != null) sb.append("첫날 도착: ").append(arrival).append('\n');
        if (departure != null) sb.append("마지막 날 출발: ").append(departure).append('\n');
        if (input.description() != null && !input.description().isBlank()) {
            sb.append("요청: ").append(input.description()).append('\n');
        }
        if (input.restrictions() != null && !input.restrictions().isEmpty()) {
            sb.append("피할 것: ").append(input.restrictions()).append('\n');
        }
        if (!req.avoidPlaceNames().isEmpty()) {
            // 이름 하나가 줄을 바꿔 다른 프롬프트 항목처럼 보이지 않게 한다.
            sb.append("가지 않을 곳: ").append(String.join(", ", req.avoidPlaceNames().stream()
                    .map(n -> n.replaceAll("\\s+", " ").strip()).toList())).append('\n');
        }
        for (Reservation reserved : req.reservations()) {
            VisitReservation spec = reserved.spec();
            sb.append("시간이 정해진 방문: ").append(spec.name().replaceAll("\\s+", " ").strip())
                    .append(" / ").append(spec.displayTime());
            if (spec.durationMinutes() != null) sb.append(" / ").append(spec.durationMinutes()).append("분");
            sb.append('\n');
        }
        for (String m : req.mustDo()) sb.append("꼭 할 것: ").append(m).append('\n');
        return sb.toString();
    }

    /** 사용자가 말한 여행 뼈대. 초안이 이 줄대로 날마다 권역과 숙소를 정한다. */
    static void layoutLines(Layout layout, StringBuilder sb) {
        if (!layout.visitAreas().isEmpty()) {
            sb.append("들를 지역: ").append(String.join(", ", layout.visitAreas().stream().map(Destination::nameKo)
                    .toList())).append('\n');
        }
        if (!layout.nights().isEmpty()) {
            List<String> parts = new ArrayList<>();
            Destination run = null;
            int from = 0;
            int lastNight = layout.nights().keySet().stream().max(Integer::compare).orElse(0);
            for (int n = 1; n <= lastNight + 1; n++) {
                Destination city = layout.nights().get(n);
                if (run != null && city != run) {
                    parts.add(run.nameKo() + " " + (n - from) + "박");
                    run = null;
                }
                if (city != null && run == null) {
                    run = city;
                    from = n;
                }
            }
            sb.append("숙박: ").append(String.join(" → ", parts)).append('\n');
        }
        if (!layout.modes().isEmpty()) {
            List<String> parts = new ArrayList<>();
            layout.modes().forEach((city, mode) -> parts.add(city.nameKo() + " " + MODE_LABELS.getOrDefault(mode, mode)));
            sb.append("지역별 이동: ").append(String.join(", ", parts)).append('\n');
        }
    }

    private static final Map<String, String> MODE_LABELS = Map.of("car", "자동차", "walk", "도보", "transit", "대중교통",
            "taxi", "택시", "any", "대중교통·택시");

    /** 수정 단계가 읽는 시간표. 줄마다 시각, 장소, 분류, 앞 장소에서의 이동이다. */
    public static String timeline(Result result) {
        StringBuilder sb = new StringBuilder();
        int day = 0;
        for (StepData s : result.steps()) {
            if (s.dayNumber() != day) {
                day = s.dayNumber();
                sb.append('[').append(day).append("일차]");
                DayBuilder.Frame f = result.frames() == null || day > result.frames().size() ? null
                        : result.frames().get(day - 1);
                if (f != null && f.hardEnd()) {
                    sb.append(" 활동은 ").append(ScheduleTimes.formatMinutes(f.endMin())).append("까지 끝나야 함");
                }
                sb.append('\n');
            }
            String category = s.place().category() == null ? "" : s.place().category();
            int cut = category.lastIndexOf('>');
            sb.append(s.startTime()).append('-').append(s.endTime()).append(' ').append(s.place().displayName()).append(" | ")
                    .append(cut < 0 ? category : category.substring(cut + 1).trim());
            if (isStayOrHub(s)) sb.append(" | 숙소·역");
            if (s.transportationMode() != null) {
                sb.append(" | ").append(s.transportationMode()).append(' ').append(s.transportationDuration()).append("분");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static boolean isStayOrHub(StepData s) {
        String c = s.place().category() == null ? "" : s.place().category().toLowerCase(Locale.ROOT);
        return c.contains("hotel") || c.contains("lodging") || c.contains("motel") || c.contains("resort")
                || c.contains("hostel") || c.contains("rental") || c.contains("transport hub") || c.contains("airport")
                || c.contains("rail station") || c.contains("bed and breakfast") || c.contains("inn");
    }

    public Result plan(Request req) {
        Registry registry = new Registry(factsReader, req.cityNames(), vectorSearch.nearSearch(req.input()),
                req.cities(), req.conditions());
        List<String> notes = new ArrayList<>();
        Map<Long, String> reasons = new HashMap<>();
        VectorEnrichedInput input = req.input();
        TripExclusions exclusions = req.exclusions();
        List<DraftPlan.Day> days = req.draft().days() == null ? List.of() : req.draft().days();
        Map<String, DraftPlan.Want> wants = wantsById(req.draft());
        Set<String> morningVisits = req.conditions() == null ? Set.of() : req.conditions().wants().stream()
                .filter(w -> "morning".equals(w.timing())).map(TripConditions.Want::text).collect(Collectors.toSet());
        int dayCount = (int) (input.endDate().toEpochDay() - input.startDate().toEpochDay()) + 1;
        boolean slow = slowCompanion(input.companionType());
        String pace = input.pace() == null ? "normal" : input.pace();
        Set<Integer> transfers = req.eveningTransfers();
        List<Destination> cities = req.cities();
        TripRoutes.Session routes = tripRoutes.session(req.country(), input.budget() == null ? null
                : input.budget().divide(java.math.BigDecimal.valueOf(dayCount), java.math.RoundingMode.HALF_UP),
                dayCount, input.partySize());

        List<List<DayBuilder.Stop>> stopsByDay = new ArrayList<>();
        List<List<DayBuilder.Stop>> sparesByDay = new ArrayList<>();
        Set<String> tripSights = new HashSet<>();
        Map<String, DayBuilder.Stop> sightHolders = new HashMap<>();
        List<double[]> anchors = new ArrayList<>();
        MealLedger usedEateries = new MealLedger();
        for (int d = 1; d <= dayCount; d++) {
            usedEateries.on(d, input.startDate().plusDays(d - 1));
            DraftPlan.Day day = dayOf(days, d);
            List<DraftPlan.Item> items = mealSlots(day, wants);
            usedEateries.reserveDinner(items, wants);
            List<DraftPlan.Item> spareItems = day == null || day.spares() == null ? List.of() : day.spares();
            // 같은 이름 장소가 여럿(성심당 본점·지점)이면 그날 권역에 가까운 곳을 고른다.
            Map<DraftPlan.Item, PlaceCandidate> named = resolveNamed(items, wants, input, req, areaAnchor(day, req),
                    registry, notes, d);
            usedEateries.setVisits(d, named.values());
            List<PlaceCandidate> accessible = named.values().stream()
                    .filter(c -> DayTiming.unavailable(c, usedEateries.date, false) == null).toList();
            double[] anchor = centroid(accessible.stream()
                    .filter(c -> CandidatePolicy.roleOf(c) != CandidatePolicy.Role.MEAL).toList());
            if (anchor == null) anchor = centroid(accessible);
            // 장소가 하나도 연결되지 않은 날을 여행지 첫 도시로 두면 여러 도시 여행에서 없던 도시 이동이 생긴다.
            if (anchor == null) anchor = anchors.isEmpty() ? req.cityCenter() : anchors.get(anchors.size() - 1);
            anchors.add(anchor);
            // 이 날의 보완 명소는 항상 찾는다. 먼저 식사나 카페를 찾으면 질의 벡터를 함께 받는다.
            if (anchor != null) registry.near.expect(SearchRole.ATTRACTION);
            List<DayBuilder.Stop> stops = new ArrayList<>();
            Set<DraftPlan.Item> usedSpares = new HashSet<>();
            PlaceCandidate last = null;
            for (int itemIndex = 0; itemIndex < items.size(); itemIndex++) {
                DraftPlan.Item item = items.get(itemIndex);
                DraftPlan.Want want = wants.get(item.want());
                var intent = want == null ? null : req.visitIntents().get(want.id());
                boolean asked = want != null || requested(req, item.name(), null);
                PlaceCandidate place = named.get(item);
                List<PlaceCandidate> alternatives = List.of();
                PlaceCandidate plain = null;
                if (isEatery(item) || isFoodWant(want)) {
                    String excluded = place == null ? null : exclusions.violatedBy(place);
                    var unavailable = place == null ? null : DayTiming.unavailable(place, usedEateries.date, false);
                    if (excluded == null && unavailable != null) excluded = unavailable.reason();
                    if (excluded != null) {
                        notes.add(d + "일차 뺌: " + place.name() + "(" + excluded + ")");
                        place = null;
                    }
                    // 같은 장소 요청에 관람과 한 끼가 함께 연결돼도 시설 본체를 식당으로 쓰지 않는다.
                    if ("meal".equals(item.kind()) && place != null && !place.mealEligible()
                            && CandidatePolicy.roleOf(place) != CandidatePolicy.Role.CAFE) {
                        PlaceCandidate venue = place;
                        boolean visitingVenue = named.entrySet().stream().anyMatch(e -> !isEatery(e.getKey())
                                && Objects.equals(e.getValue().placeId(), venue.placeId()));
                        List<PlaceCandidate> inside = insideMeals(venue, visitingVenue, item, req, usedEateries, registry);
                        if (inside.isEmpty()) {
                            notes.add(INSIDE_MEAL_NOTICE + d + "일차 " + venue.displayName()
                                    + " 안에서 이 끼니에 이용할 식당을 찾지 못했어요. 시설 안의 식사 가능 시간이나 인근 식당을 확인해 주세요.");
                            place = null;
                        } else {
                            place = inside.getFirst();
                            alternatives = inside.subList(1, inside.size());
                        }
                    }
                    if (place == null) {
                        double[] previous = last != null ? coordsOf(last) : anchor;
                        double[] near = mealNear(cities, areaPoint(item.area(), req, previous), previous);
                        Dish dish = dishOf(item, want, req);
                        if (dish.regional() != null) {
                            var area = dish.regional().area();
                            near = new double[]{area.lat(), area.lng()};
                        }
                        String kind = isFoodWant(want) ? "meal" : item.kind();
                        PlaceCandidate next = null;
                        if (!asked && !dish.required() && "meal".equals(kind)) {
                            for (int i = itemIndex + 1; i < items.size(); i++) {
                                var later = items.get(i);
                                if (!isEatery(later) && named.get(later) != null) {
                                    next = named.get(later);
                                    break;
                                }
                            }
                        }
                        List<PlaceCandidate> picks = pickEatery(kind, item.slot(), dish, input, req, near,
                                exclusions, usedEateries, registry, last, next);
                        if (canFillAsRegularMeal(item, want, picks, stops)) {
                            // 다른 끼니에서 이미 먹는 음식이다. 간식집을 더 들르지 않고 withMeals가 동선에 맞는 정규 식당을 고른다.
                            continue;
                        }
                        if (picks.isEmpty() && dish.required()) {
                            notes.add(d + "일차 요청 음식 '" + dish.text() + "'을(를) 내는 식당을 찾지 못함");
                            asked = false;
                            picks = pickEatery(kind, item.slot(), Dish.NONE, input, req, near, exclusions,
                                    usedEateries, registry);
                        }
                        if (!picks.isEmpty()) {
                            place = picks.get(0);
                            alternatives = picks.subList(1, picks.size());
                        }
                        // 요청 음식 식당은 드물어 그 끼니 시각에 모두 닫혀 있을 수 있다. 그러면 요청은 못 지켜도 끼니는 남긴다.
                        if (asked && dish.required() && !picks.isEmpty()) {
                            List<PlaceCandidate> found = picks;
                            plain = pickEatery(kind, item.slot(), Dish.NONE, input, req, near, exclusions, usedEateries,
                                    registry).stream().filter(c -> !found.contains(c)).findFirst().orElse(null);
                        }
                    }
                    if (place == null) {
                        notes.add(d + "일차 " + item.name() + ": 장소를 찾지 못함");
                        continue;
                    }
                    usedEateries.add(place);
                } else {
                    var choices = item.want() == null ? null : req.visitChoices().get(item.want());
                    if (choices != null) {
                        LocalDate date = usedEateries.date;
                        var options = registry.withClosures(choices.candidates()).stream()
                                .filter(c -> whyNotSight(c, true, exclusions, registry, tripSights) == null)
                                .filter(c -> DayTiming.unavailable(c, date, false) == null
                                        && !DayTiming.isClosedOnDay(DayTiming.openingHoursOn(c, date), date.getDayOfWeek()))
                                .map(registry::add).toList();
                        if (options.isEmpty()) continue;
                        place = options.getFirst();
                        alternatives = options.subList(1, options.size());
                    } else if (place == null) {
                        place = resolveOne(item, input, req, anchor, registry, notes, d);
                    }
                    boolean transit = CandidatePolicy.roleOf(place) == CandidatePolicy.Role.TRANSIT;
                    boolean stationVisit = transit && requestedTransitVisit(req, item, place);
                    if (transit && !stationVisit
                            || place == null && !asked && DraftPlaceResolver.hubName(item.name(), item.kind())) continue;
                    asked = stationVisit || asked || place != null && requested(req, null, place.displayName());
                    String why = place == null ? "장소를 찾지 못함"
                            : whyNotSight(place, asked, exclusions, registry, tripSights);
                    if (place != null && !asked && why == null) {
                        var unavailable = DayTiming.unavailable(place, usedEateries.date, false);
                        if (unavailable != null) why = unavailable.reason();
                    }
                    if (asked && Registry.ALREADY_VISITED.equals(why)
                            && requestedReturn(req, place, want, d, stops, stopsByDay)) {
                        why = null;
                    }
                    if (asked && Registry.ALREADY_VISITED.equals(why)) {
                        DayBuilder.Stop holder = sightHolders.get(registry.canonical(place));
                        TripConditions.Want asking = new TripConditions.Want(want != null ? want.text() : item.name(),
                                null, want != null && want.satisfy() != null ? want.satisfy() : List.of(), null);
                        if (!servesRequest(holder, asking, holder == null ? null : registry.fact(holder.place()))
                                && yieldToRequest(holder, place, stopsByDay, stops, notes)) {
                            why = null;
                        }
                    }
                    if (why != null) {
                        notes.add(d + "일차 뺌: " + (place == null ? item.name() : place.name()) + "(" + why + ")");
                        place = asked ? null : sameExperience(item, spareItems, usedSpares, input, req, anchor,
                                exclusions, registry, tripSights, notes, d);
                        if (place == null) continue;
                        notes.add(d + "일차 같은 경험으로 바꿈: " + place.name());
                    }
                    tripSights.add(registry.canonical(place));
                }
                if (item.reason() != null && place.placeId() != null) reasons.putIfAbsent(place.placeId(), item.reason());
                String kind = kindOf(item, place);
                String slot = slotOf(item, place);
                if (want != null && !"meal".equals(kind) && ExplicitWishScope.periodTarget(want.text()) != null
                        && ("lunch".equals(want.time()) || "dinner".equals(want.time()))) {
                    place = place.withIntentTime(want.time());
                    slot = "dinner".equals(want.time()) ? "evening" : "afternoon";
                } else if ("evening".equals(slot) && !isEatery(item) && want != null && WantMatcher.atSunset(want.text())) {
                    slot = "sunset";
                } else if (want != null && !isEatery(item) && "evening".equals(TripSkeletonPlanner.timing(want.time()))) {
                    place = place.withIntentTime("evening");
                    slot = "evening";
                }
                if (want != null && "morning".equals(want.time()) && morningVisits.contains(want.text()) && !isEatery(item)) {
                    place = place.withIntentTime("morning");
                }
                if ("cafe".equals(kind) && "evening".equals(slot) && isFoodWant(want)
                        && TripSkeletonPlanner.timing(want.time()) == null && DayBuilder.closedInEvening(place)) {
                    // 초안이 배정한 저녁은 사용자 조건이 아니다. 닫기 전에 가되 원래 점심·저녁은 건드리지 않는다.
                    slot = "afternoon";
                }
                var sessions = sessionsFor(intent, place, usedEateries.date, input.partySize());
                DayBuilder.Stop stop = new DayBuilder.Stop(place, kind, slot, alternatives, asked, plain,
                        intent == null ? null : intent.maximumMinutes(), null,
                        intent == null ? null : intent.minimumMinutes(),
                        placementWindow(intent, sessions), intent == null ? null : intent.preferredMinutes(), sessions);
                stops.add(stop);
                if (!isEatery(item) && !isFoodWant(want)) {
                    sightHolders.merge(registry.canonical(place), stop,
                            (old, now) -> !old.protect() && now.protect() ? now : old);
                }
                last = place;
            }
            dropDuplicateMeals(stops);
            stopsByDay.add(stops);

            List<DayBuilder.Stop> spares = new ArrayList<>();
            for (DraftPlan.Item spare : spareItems) {
                if (usedSpares.contains(spare)) continue;
                PlaceCandidate place = resolveOne(spare, input, req, anchor, registry, notes, d);
                if (place == null || exclusions.violatedBy(place) != null
                        || DraftPlaceResolver.notAVisit(place.name(), place.category())) continue;
                spares.add(new DayBuilder.Stop(place, kindOf(spare, place), slotOf(spare, place), List.of()));
                String reason = reasonOfExperience(items, spare);
                if (reason != null && place.placeId() != null) reasons.putIfAbsent(place.placeId(), reason);
            }
            spares.addAll(knownSightsNear(req, anchor, registry, exclusions, input.startDate().plusDays(d - 1),
                    req.country(), fillDirection(input, stops)));
            sparesByDay.add(spares);
        }
        // 예비 장소는 일정에 있는 곳의 다른 이름이나 관광지가 아닌 곳을 빼 둔다. 빈 시간을 채우며 같은 곳이 두 번 들어간다.
        for (List<DayBuilder.Stop> spares : sparesByDay) {
            Set<String> seen = new HashSet<>(tripSights);
            spares.removeIf(x -> registry.whyNotVisit(x.place(), seen) != null || !seen.add(registry.canonical(x.place())));
        }

        List<Destination> cityByDay = new ArrayList<>();
        for (int d = 1; d <= dayCount; d++) {
            Destination named = cityNamed(cities, dayOf(days, d));
            Destination near = nearestCity(cities, anchors.get(d - 1));
            // 그날 장소가 다른 도시의 동명 장소로 연결되면 좌표가 도시를 바꾼다. 도시 배분은 초안을 따른다.
            if (named != null && named != near) anchors.set(d - 1, new double[]{named.lat(), named.lng()});
            cityByDay.add(named != null ? named : near);
        }
        moveClosedRequests(stopsByDay, cityByDay, input.startDate(), req, notes);
        coverVisitAreas(req, stopsByDay, sparesByDay, anchors, cityByDay, tripSights, usedEateries, registry, notes);
        PlaceCandidate arrivalHubOf = servesCity(req.arrivalHub(), cityByDay.get(0), cities)
                ? registry.add(req.arrivalHub())
                : req.arrival() == null ? null : hubOf(cityByDay.get(0), input, registry);
        boolean drivesHome = drivesHome(input, cityByDay.get(dayCount - 1))
                && !servesCity(req.departureHub(), cityByDay.get(dayCount - 1), cities);
        PlaceCandidate departureHubOf = servesCity(req.departureHub(), cityByDay.get(dayCount - 1), cities)
                ? registry.add(req.departureHub())
                : req.departure() == null || drivesHome ? null
                : hubOf(cityByDay.get(dayCount - 1), input, registry);
        AirportCarReturn carReturn = TripHubs.isAirport(departureHubOf) && "car".equals(input.transportPref())
                ? AirportCarReturn.fromBooking(input.description(), input.endDate()) : null;
        if (carReturn != null) notes.add(carReturn.notice());
        registry.useHubs(arrivalHubOf, departureHubOf);
        Map<Integer, LodgingNeed> needs = withinPlannedCities(req.lodgingNeeds(), req.layout().nights(), notes);
        registry.useLodgingBudget(input, stopsByDay);
        Map<Integer, PlaceCandidate> lodgingByNight = chooseLodging(dayCount, stopsByDay, anchors, cityByDay,
                transfers, input, registry, needs, req.layout().nights(), exclusions, notes);
        keepPlannedNights(lodgingByNight, req, needs, registry, notes);
        keepBookedLodging(lodgingByNight, req, cityByDay, transfers, registry);
        moveOffShortDepartureDay(stopsByDay, cityByDay, lodgingByNight.get(dayCount - 1), departureHubOf, drivesHome,
                req, input, notes);
        TransportLeg gatewayMorningLeg = stayNearLateArrival(req, arrivalHubOf, lodgingByNight, registry, routes, notes);
        Map<Integer, VisitReservation> checkIns = applyReservations(req, registry, stopsByDay, sparesByDay,
                lodgingByNight, dayCount);
        // 출발일은 출발지 근처에서 마친다. 그날 권역 예비 장소만 두면 출발 허브에서 먼 곳으로 오전을 채운다. 전날 밤을
        // 허브 가까이 묵으면 그날 권역이 멀어 숙소 근처 명소가 아니면 오전에 들를 곳이 없다.
        if (departureHubOf != null && coordsOf(departureHubOf) != null) {
            Set<String> seen = new HashSet<>(tripSights);
            sparesByDay.get(dayCount - 1).forEach(x -> seen.add(registry.canonical(x.place())));
            PlaceCandidate lastNight = dayCount > 1 ? lodgingByNight.get(dayCount - 1) : null;
            for (PlaceCandidate from : lastNight == null ? List.of(departureHubOf) : List.of(departureHubOf, lastNight)) {
                if (coordsOf(from) == null) continue;
                for (DayBuilder.Stop near : knownSightsNear(req, coordsOf(from), registry, exclusions,
                        input.startDate().plusDays(dayCount - 1), req.country(), MIN_THIN_DAY_FILL_VALUE,
                        fillDirection(input, stopsByDay.get(dayCount - 1)))) {
                    if (registry.whyNotVisit(near.place(), seen) == null && seen.add(registry.canonical(near.place()))) {
                        sparesByDay.get(dayCount - 1).add(near);
                    }
                }
            }
        }
        int maxSights = ScheduleTuning.sightsPerDay(pace)[1];
        double stayFactor = STAY_FACTOR.getOrDefault(pace, 1.0);
        List<StepData> steps = new ArrayList<>();
        List<PlaceCandidate> earlier = new ArrayList<>();
        Set<String> completedStays = new HashSet<>();
        List<DayBuilder.Frame> frames = new ArrayList<>();
        List<List<Placed>> placed = new ArrayList<>();
        List<Omission> omissions = new ArrayList<>();
        for (int d = 1; d <= dayCount; d++) {
            LocalDate date = input.startDate().plusDays(d - 1);
            boolean first = d == 1;
            boolean last = d == dayCount;
            String dayMode = cityMode(req, cityByDay.get(d - 1));
            double[] anchor = anchors.get(d - 1);
            Integer sunset = SolarClock.sunset(date, anchor[0], anchor[1], req.country());
            Integer sunrise = SolarClock.sunrise(date, anchor[0], anchor[1], req.country());
            List<DayBuilder.Stop> stops = stopsByDay.get(d - 1);
            int start = minutes(slow ? SLOW_START : DEFAULT_START);
            PlaceCandidate arrivalHub = null;
            if (first && req.arrival() != null) {
                start = minutes(req.arrival());
                arrivalHub = arrivalHubOf;
                if (arrivalHub == null) start += ARRIVAL_LEAD;
            }
            TransportLeg transfer = d == 2 ? gatewayMorningLeg : null;
            if (transfer == null && !first && cityByDay.get(d - 1) != cityByDay.get(d - 2)
                    && !transfers.contains(d - 1)) {
                transfer = intercity(cityByDay.get(d - 2), cityByDay.get(d - 1), input);
                if (transfer != null) {
                    notes.add(d + "일차 도시 이동: " + cityByDay.get(d - 2).nameKo() + " → "
                            + cityByDay.get(d - 1).nameKo() + " " + transfer.mode() + " " + transfer.durationMin() + "분");
                }
            }
            TransportLeg lastLeg = null;
            if (!last && transfers.contains(d) && cityByDay.get(d) != cityByDay.get(d - 1)) {
                lastLeg = intercity(cityByDay.get(d - 1), cityByDay.get(d), input);
                if (lastLeg != null) {
                    notes.add(d + "일차 저녁 도시 이동: " + cityByDay.get(d - 1).nameKo() + " → "
                            + cityByDay.get(d).nameKo() + " " + lastLeg.mode() + " " + lastLeg.durationMin() + "분");
                }
            }
            boolean sunriseDay = stops.stream().anyMatch(DayBuilder.Stop::sunrise);
            if (sunriseDay && sunrise != null && !(first && req.arrival() != null)) start = sunrise - DayBuilder.SUNRISE_LEAD - 30;
            int lodgingBy = minutes(slow ? SLOW_LODGING_BY : LODGING_BY);
            int end = lodgingBy - 30;
            if (lastLeg != null) {
                lodgingBy = minutes(TRANSFER_LODGING_BY);
                end = lodgingBy - lastLeg.durationMin() - 30;
            }
            PlaceCandidate endAt = lodgingByNight.get(d);
            boolean endIsHub = false;
            int hubDeadline = 0;
            if (last) {
                if (req.departure() != null) {
                    hubDeadline = TripHubs.departureDeadline(req.departure(), departureHubOf, drivesHome,
                            req.country());
                    if (carReturn != null) hubDeadline = carReturn.approachDeadline(hubDeadline);
                    PlaceCandidate lastNight = first ? null : lodgingByNight.get(d - 1);
                    TransportLeg toHub = drivesHome ? null : hubLeg(req, lastNight, departureHubOf,
                            cityByDay.get(d - 1), slow);
                    end = drivesHome ? hubDeadline
                            : TripHubs.latestLeave(hubDeadline, toHub == null ? null : toHub.durationMin());
                    endAt = departureHubOf;
                    endIsHub = endAt != null;
                } else {
                    end = minutes(LAST_DAY_END);
                    endAt = null;
                }
                // 아침 출발은 평소 시작 시각에 나서면 출발 허브 기한을 넘겨 저장 관문이 거부한다.
                if (!(first && req.arrival() != null) && end < start + ScheduleTuning.EARLY_DEPARTURE_LEAD_MINUTES) {
                    start = Math.max(ScheduleTuning.EARLIEST_DAY_START_MINUTES,
                            end - ScheduleTuning.EARLY_DEPARTURE_LEAD_MINUTES);
                }
            }
            usedEateries.on(d, input.startDate().plusDays(d - 1));
            // 이전 날짜와 겹쳐 빠질 방문은 끼니 위치를 고르기 전에 거른다.
            List<DayBuilder.Stop> fresh = new ArrayList<>();
            for (DayBuilder.Stop x : stops) {
                if (!x.meal() && !x.protect() && DayBuilder.sameSpotAsAny(x.place(), earlier)) {
                    notes.add(d + "일차 뺌: " + x.place().name() + "(이미 간 곳)");
                } else {
                    fresh.add(x);
                }
            }
            var clauses = ExplicitWishScope.visitClauses(input.description(), input.startDate(), dayCount, d);
            stops = focusedVisits(fresh, clauses, completedStays);
            if (last && req.departure() == null) {
                end = DayBuilder.defaultDayEnd(stops, d, stayFactor, end);
            }
            boolean parkDay = stops.stream().anyMatch(DayBuilder.Stop::parkDay);
            // 긴 관람과 짧은 보행을 함께 원하면 빈 시간에 예비 명소를 계속 덧붙이지 않는다.
            int sightLimit = maxSights;
            if ((slow || prefersShortWalks(req)) && stops.stream().anyMatch(s ->
                    s.requestedMinutes() != null && s.requestedMinutes() >= ScheduleTuning.DEEP_VISIT_MINUTES)) {
                sightLimit = Math.min(sightLimit, ScheduleTuning.SIGHTS_PER_DAY.get("relaxed")[1]);
            }
            var evening = ExplicitWishScope.evening(input.description(), input.startDate(), dayCount, d, clauses);
            boolean rest = !last && endAt != null && lastLeg == null && !checkIns.containsKey(d)
                    && start < ScheduleTuning.AFTERNOON_RETURN - DayBuilder.MEAL_MINUTES
                    && ExplicitWishScope.afternoonReturn(clauses);
            boolean stayIn = evening == ExplicitWishScope.Evening.IN || evening == ExplicitWishScope.Evening.END;
            boolean free = ExplicitWishScope.freeAfternoon(clauses);
            boolean protectedEvening = stops.stream().anyMatch(s -> lateStop(s) && keepVisit(s));
            if (rest || stayIn) {
                stops.removeIf(s -> lateStop(s) && !keepVisit(s)
                        && switch (evening) {
                            case IN -> s.meal();
                            case OUT -> !s.meal();
                            default -> true;
                        });
            }
            if (rest && !stayIn && !protectedEvening && stops.stream().noneMatch(DraftItineraryPlanner::lateStop)) {
                // 휴식만 요청한 날은 멀리 나가지 않고 숙소 인근에 실제 식당이 있을 때만 저녁을 제안한다.
                List<PlaceCandidate> nearby = pickEatery("meal", "dinner", Dish.NONE, input, req,
                        coordsOf(endAt), exclusions, usedEateries, registry);
                double[] hotelPoint = coordsOf(endAt);
                boolean askedOut = evening == ExplicitWishScope.Evening.OUT;
                var nextDay = d < dayCount ? stopsByDay.get(d) : List.<DayBuilder.Stop>of();
                var lunches = java.util.stream.Stream.concat(stops.stream(), nextDay.stream())
                        .filter(DayBuilder::isLunch).map(DayBuilder.Stop::place).toList();
                boolean tour = ExplicitWishScope.foodTour(input.description());
                List<PlaceCandidate> choices = nearby.stream().filter(c -> !closedAtSlot(c, "dinner", date))
                        .filter(c -> askedOut || nearRestDinner(c, hotelPoint, lunches, tour))
                        .toList();
                if (!choices.isEmpty()) {
                    usedEateries.add(choices.getFirst());
                    stops.add(new DayBuilder.Stop(choices.getFirst(), "meal", "dinner",
                            choices.subList(1, choices.size()), askedOut));
                }
            }
            if (rest && stops.stream().anyMatch(DraftItineraryPlanner::lateStop)) {
                stops.add(new DayBuilder.Stop(endAt, "checkIn", "afternoon", List.of(), true, null,
                        null, null, ScheduleTuning.HOTEL_BREAK_MINUTES));
            } else if (rest && !protectedEvening && stops.stream().noneMatch(s -> s.reservation() != null)) {
                lodgingBy = ScheduleTuning.AFTERNOON_RETURN;
                end = lodgingBy - DayBuilder.LODGING_MINUTES;
            }
            // 그날 밤 숙소가 그날 권역에서 멀면(다음 날 일출) 저녁과 저녁 앞 빈 시간을 숙소 쪽에서 보낸다. 먼 길은 저녁 전에 간다.
            double[] lodging = endAt == null || endIsHub ? null : coordsOf(endAt);
            boolean farLodging = lodging != null && lastLeg == null && kmBetween(anchor, lodging) > FAR_LODGING_KM;
            if (farLodging && !rest) {
                double[] at = lodging;
                stops = new ArrayList<>(stops);
                stops.removeIf(x -> !x.protect() && (x.meal() && "dinner".equals(x.slot()) || x.evening())
                        && coordsOf(x.place()) != null && kmBetween(coordsOf(x.place()), at) > FAR_LODGING_KM);
                Set<String> seen = new HashSet<>(tripSights);
                sparesByDay.get(d - 1).forEach(x -> seen.add(registry.canonical(x.place())));
                for (DayBuilder.Stop near : knownSightsNear(req, lodging, registry, exclusions, date, req.country(),
                        fillDirection(input, stops))) {
                    if (registry.whyNotVisit(near.place(), seen) == null && seen.add(registry.canonical(near.place()))) {
                        sparesByDay.get(d - 1).add(near);
                    }
                }
            }
            stops = withMeals(stops, start, end, input, req, anchor,
                    farLodging || prefersShortWalks(req) ? lodging : null, exclusions, usedEateries, registry,
                    !stayIn && !rest);
            boolean shortReturnDay = last && carReturn != null && carReturn.tooShortForExtraVisits(start, end,
                    stops.stream().filter(DayBuilder.Stop::meal).mapToInt(s -> DayBuilder.minutesOf(s, stayFactor)).sum());
            PlaceCandidate startAt = first ? null : lodgingByNight.get(d - 1);
            DayBuilder.Frame planned = new DayBuilder.Frame(d, date, start, end, lodgingBy, sunset, sunrise, startAt,
                    arrivalHub, endAt, endIsHub, last, transfer, slow, dayMode,
                    shortReturnDay || parkDay || rest || free ? List.of() : sparesNotVisited(sparesByDay.get(d - 1), earlier, registry),
                    List.copyOf(earlier), sightLimit, stayFactor, lastLeg, req.country(), hubDeadline, req.layout());
            VisitReservation checkIn = checkIns.get(d);
            if (checkIn != null && checkIn.earliestStart().getHour() >= 18) planned = planned.withCheckIn(checkIn);
            planned = routes.withHubLegs(planned, stops);
            DayBuilder.Built built = DayBuilder.build(planned, stops);
            boolean morningOnly = free && !rest && onlyEateries(built.stops());
            boolean flexibleReturn = rest && !stayIn && !shortReturnDay && !parkDay && ExplicitWishScope.lateReturn(clauses);
            boolean lateReturn = flexibleReturn && "tight".equals(input.pace())
                    && built.stops().stream().anyMatch(DayBuilder.Stop::hotelBreak)
                    && built.stops().stream().filter(s -> CandidatePolicy.roleOf(s.place()).isVisit()).count()
                        < ScheduleTuning.sightsPerDay(input.pace())[0];
            if ((morningOnly || lateReturn) && !shortReturnDay && !parkDay && DayBuilder.hasLunch(built)) {
                var spares = sparesNotVisited(sparesByDay.get(d - 1), earlier, registry);
                var recovered = recoverBeforeBreak(planned, stops, built, spares, morningOnly);
                if (recovered != built) {
                    built = recovered;
                    stops = built.stops();
                }
            }
            if (flexibleReturn || !shortReturnDay && !parkDay && !free && !rest && !stayIn
                    && !ExplicitWishScope.daytimeRest(clauses)) {
                var longer = DayBuilder.restoreCoreStay(planned, stops, built);
                if (longer != built) {
                    built = longer;
                    stops = built.stops();
                }
            }
            if (!shortReturnDay && !free && !rest && onlyEateries(stops) && onlyEateries(built.stops())) {
                List<DayBuilder.Stop> wider = new ArrayList<>(planned.spares());
                knownSightsNear(req, anchor, registry, exclusions, date, req.country(), MIN_THIN_DAY_FILL_VALUE,
                        fillDirection(input, stops)).stream()
                        .filter(x -> registry.whyNotVisit(x.place(), tripSights) == null).forEach(wider::add);
                DayBuilder.Frame widened = planned.withSpares(sparesNotVisited(wider, earlier, registry),
                        planned.earlier());
                DayBuilder.Built retry = DayBuilder.build(widened, stops);
                if (!onlyEateries(retry.stops())) {
                    planned = widened;
                    built = retry;
                }
            }
            built = DayBuilder.recoverMealSlots(planned, stops, built);
            built = recoverDepartureLunch(planned, stops, built, req, usedEateries, registry);
            if (lodging != null && !last && lastLeg == null && !farLodging && !prefersShortWalks(req)
                    && !rest && !stayIn && !free && !parkDay && !checkIns.containsKey(d)
                    && stops.stream().noneMatch(DraftItineraryPlanner::lateStop)) {
                var recovered = recoverDinnerOnReturn(planned, built, req, lodging, exclusions, usedEateries, registry);
                if (recovered != built) {
                    built = recovered;
                    stops = built.stops();
                }
            }
            if (!stayIn && !rest && !parkDay && !shortReturnDay) {
                if (!last && built.stops().stream().filter(DayBuilder.Stop::evening).count() >= 2) {
                    var recovered = recoverEveningDinner(planned, stops, stopsByDay.get(d), built, req, usedEateries, registry);
                    if (recovered != built) {
                        built = recovered;
                        stops = built.stops();
                    }
                }
                var sunsetFirst = DayBuilder.beforeDinnerAtSunset(planned, stops, built);
                if (sunsetFirst != built) {
                    built = sunsetFirst;
                    stops = built.stops();
                }
            }
            DayBuilder.Frame regularFrame = planned;
            DayBuilder.Built regularDay = built;
            boolean needsGatewayRoute = d == 2 && gatewayMorningLeg != null;
            TripRoutes.Day early = null;
            if (!steps.isEmpty()) {
                early = needsGatewayRoute
                        ? earlierGatewayDay(planned, built, stops, steps.getLast(), input, routes)
                        : earlierDriveForLunch(planned, built, stops, steps.getLast(), input);
            }
            if (early != null) {
                planned = early.frame();
                built = early.built();
            }
            TripRoutes.Day routed = routes.route(planned, built, stops);
            if (early != null && (!keepsProtectedStopsAndMeals(built, routed.built())
                    || (needsGatewayRoute && !verifiedFirstHop(routed.built(), planned.date()))
                    || (!needsGatewayRoute && !reachesHub(routed.frame(), routed.built())))) {
                routed = routes.route(regularFrame, regularDay, stops);
            } else if (early != null) {
                notes.add(d + "일차 " + (needsGatewayRoute ? "아침 방문을" : "점심과 귀환 여유를")
                        + " 위해 숙소 출발을 " + ScheduleTimes.formatMinutes(planned.startMin()) + "으로 앞당겼어요.");
            }
            built = routed.built();
            DayBuilder.Frame frame = routed.frame();
            built.dropped().forEach(x -> notes.add(frame.dayNumber() + "일차 뺌: " + x));
            Set<Long> recordedMeals = built.stops().stream().filter(DayBuilder.Stop::meal)
                    .map(stop -> stop.place().placeId()).collect(Collectors.toSet());
            for (DayBuilder.Drop dropped : built.drops()) {
                DayBuilder.Stop stop = dropped.stop();
                if (stop.meal() && stop.protect() && recordedMeals.add(stop.place().placeId())) {
                    omissions.add(new Omission(d, stop.place(), dropped.reason(), dropped.cause(), stop));
                }
            }
            for (DayBuilder.Drop miss : built.missed()) {
                Integer to = miss.stop().reservation() != null || miss.cause() == MissCause.ROUTE ? null
                        : laterDayFor(miss.stop().place(), d, cityByDay, req, dayCount);
                if (to == null) {
                    omissions.add(new Omission(d, miss.stop().place(), miss.reason(), miss.cause(), miss.stop()));
                    continue;
                }
                stopsByDay.get(to - 1).add(relocatedSight(miss.stop(), req));
                notes.add(d + "일차 " + miss.stop().place().name() + ": 넣지 못해(" + miss.reason() + ") " + to
                        + "일차로 옮김");
            }
            for (var stop : built.stops()) {
                if (stop.requestedMinutes() == null) continue;
                for (String clause : clauses) {
                    if (ExplicitWishScope.stayMinutes(List.of(clause), stop) != null
                            && !WantMatcher.visitScope(clause, input.startDate(), dayCount).daily()) {
                        completedStays.add(clause);
                    }
                }
            }
            earlier.addAll(built.placed());
            steps.addAll(built.steps());
            frames.add(frame);
            placed.add(placedOf(built));
        }
        routes.notes().forEach(n -> notes.add("이동: " + n));
        if (input.budget() != null && !registry.pricedMeals.isEmpty()
                && TripBudget.costs(PartyCosts.scale(steps, input.partySize()), registry.list(), input.startDate(),
                        AccessFares.forCandidates(steps, registry.list(), input.partySize()))
                .total().compareTo(input.budget()) > 0) {
            Set<Long> inPlan = steps.stream().filter(s -> s.place() != null).map(s -> s.place().placeId())
                    .collect(Collectors.toSet());
            for (int i = 0; i < placed.size(); i++) {
                LocalDate date = frames.get(i).date();
                placed.set(i, placed.get(i).stream()
                        .map(p -> withPricedMeal(p, registry, inPlan, date, req.country())).toList());
            }
        }
        return new Result(AlternativeBuilder.pruneUsedAndRenumber(withLodgingOptions(steps, frames, req, registry, exclusions)),
                registry.list(), notes, frames, placed,
                reasons, omissions, routes);
    }

    /** 다른 날의 검색에서도 확보한 메뉴 가격을 재사용해 같은 동선·음식 종류의 대안을 비교한다. */
    private static Placed withPricedMeal(Placed placed, Registry registry, Set<Long> inPlan, LocalDate date,
                                         String country) {
        DayBuilder.Stop stop = placed.stop();
        if (!stop.meal() || stop.protect() || stop.reservation() != null || stop.place().userSelected()) return placed;
        Integer cost = stop.place().visit() == null ? null : stop.place().visit().mealWon();
        if (cost == null) return placed;
        var near = coordsOf(stop.place());
        String cuisine = CandidatePolicy.cuisineOf(stop.place());
        if (near == null || cuisine == null || cuisine.isBlank()) return placed;
        var cheaper = registry.pricedMeals.values().stream()
                .filter(p -> !inPlan.contains(p.placeId()) && p.visit().mealWon() < cost
                        && !Boolean.TRUE.equals(p.visit().reservationRequired())
                        && cuisine.equals(CandidatePolicy.cuisineOf(p)) && kmTo(p, near) <= NEARBY_DINNER_KM
                        && !closedOn(p, date, country) && !closedAtSlot(p, stop.slot(), date))
                .min(Comparator.comparingInt((PlaceCandidate p) -> p.visit().mealWon())
                        .thenComparingDouble(p -> kmTo(p, near)).thenComparing(PlaceCandidate::placeId)).orElse(null);
        if (cheaper == null) return placed;
        List<PlaceCandidate> alternatives = new ArrayList<>();
        alternatives.add(registry.add(cheaper));
        stop.alternatives().stream().filter(p -> !Objects.equals(p.placeId(), cheaper.placeId())).forEach(alternatives::add);
        var replacement = new DayBuilder.Stop(stop.place(), stop.kind(), stop.slot(), List.copyOf(alternatives),
                stop.protect(), stop.plain(), stop.durationLimit(), stop.reservation(), stop.requestedMinutes(), stop.window(), stop.preferredMinutes(), stop.sessions());
        return new Placed(replacement, placed.at());
    }

    /** 영향을 받는 날만 다시 짓는다. 나머지 날짜의 시각과 실제 경로는 그대로 재사용한다. */
    Result rebuildWindow(Result prior, Map<Integer, List<DayBuilder.Stop>> changed,
                         Map<Integer, DayBuilder.Frame> anchors, boolean verifyRoutes) {
        List<DayBuilder.Frame> frames = new ArrayList<>(prior.frames());
        List<List<Placed>> placed = new ArrayList<>(prior.placed());
        List<StepData> steps = new ArrayList<>();
        List<Omission> omissions = new ArrayList<>(prior.omissions());
        List<PlaceCandidate> earlier = new ArrayList<>();
        Map<Integer, List<StepData>> old = prior.steps().stream().collect(Collectors.groupingBy(StepData::dayNumber));
        TripRoutes.Session routes = prior.routes();
        for (int i = 0; i < frames.size(); i++) {
            int date = i;
            if (!changed.containsKey(i)) {
                steps.addAll(old.getOrDefault(i + 1, List.of()));
            } else {
                DayBuilder.Frame original = prior.frames().get(i);
                var frame = anchors.getOrDefault(i, original).withSpares(List.of(), List.copyOf(earlier));
                List<DayBuilder.Stop> intended = changed.get(i);
                if (verifyRoutes && routes != null) frame = routes.withHubLegs(frame, intended);
                DayBuilder.Built day = DayBuilder.build(frame, intended);
                if (verifyRoutes && routes != null) {
                    TripRoutes.Day routed = routes.route(frame, day, intended);
                    frame = routed.frame();
                    day = routed.built();
                }
                // 예비 후보는 탐색에 쓰되 이 재조립이 예정에 없던 장소를 추가하지 않게 한다.
                frames.set(i, frame.withSpares(original.spares(), List.copyOf(earlier)));
                placed.set(i, placedOf(day));
                steps.addAll(withExistingLodgingOptions(day.steps(), prior, frame));
                day.missed().forEach(m -> {
                    if (omissions.stream().noneMatch(o -> Objects.equals(o.place().placeId(), m.stop().place().placeId()))) {
                        omissions.add(new Omission(date + 1, m.stop().place(), m.reason(), m.cause(), m.stop()));
                    }
                });
            }
            placed.get(i).forEach(p -> earlier.add(p.stop().place()));
        }
        Set<Long> included = earlier.stream().map(PlaceCandidate::placeId).collect(Collectors.toSet());
        omissions.removeIf(o -> included.contains(o.place().placeId()));
        return new Result(AlternativeBuilder.pruneUsedAndRenumber(steps), prior.candidates(), prior.notes(), frames,
                placed, prior.reasons(), omissions, routes);
    }

    Result recheckConnections(Result prior, Set<LocalDate> dates) {
        Map<Integer, List<DayBuilder.Stop>> changed = new LinkedHashMap<>();
        Map<Integer, DayBuilder.Frame> anchors = new LinkedHashMap<>();
        for (int i = 0; i < prior.frames().size(); i++) {
            var frame = prior.frames().get(i);
            if (!dates.contains(frame.date())) continue;
            var known = new HashMap<>(frame.routes());
            known.values().removeIf(leg -> leg.route() != null && "UNAVAILABLE".equals(leg.route().status()));
            anchors.put(i, frame.withRoutes(known));
            changed.put(i, prior.placed().get(i).stream().map(Placed::stop).toList());
        }
        return rebuildWindow(prior, changed, anchors, true);
    }

    private static List<StepData> withExistingLodgingOptions(List<StepData> steps, Result prior, DayBuilder.Frame frame) {
        if (frame.endIsHub() || frame.endAt() == null || steps.isEmpty()) return steps;
        Long id = frame.endAt().placeId();
        List<AlternativeData> choices = prior.steps().stream().filter(s -> s.dayNumber() == frame.dayNumber()
                        && s.place() != null && Objects.equals(id, s.place().placeId()))
                .map(StepData::alternatives).filter(Objects::nonNull).findFirst().orElse(List.of());
        if (choices.isEmpty()) return steps;
        List<StepData> copy = new ArrayList<>(steps);
        copy.set(copy.size() - 1, copy.getLast().withAlternatives(choices));
        return copy;
    }

    /**
     * 그날 넣지 못한 요청 장소를 다시 놓을 같은 도시의 뒷날. 앞날은 이미 지은 날이라 다시 짓지 않는다. 그 장소가 쉬는 날과
     * 한 곳을 볼 낮도 없는 날은 건너뛴다.
     */
    static Integer laterDayFor(PlaceCandidate place, int day, List<Destination> cityByDay, Request req,
                               int dayCount) {
        LocalDate start = req.input().startDate();
        if (fixedVisitDay(req, place, start, dayCount) != null) return null;
        for (int o = day + 1; o <= dayCount; o++) {
            if (cityByDay.get(o - 1) != cityByDay.get(day - 1)) continue;
            if (closedOn(place, start.plusDays(o - 1), req.country())) continue;
            if (daytimeMinutes(req, o - 1, dayCount) < DayTiming.resolveVisitMinutes(place) + DEPARTURE_DAY_SLACK) {
                continue;
            }
            return o;
        }
        return null;
    }

    /**
     * 짓기의 같은 곳 판정은 가까운 행끼리만 이름을 봐서, 좌표가 떨어진 다른 행("엑스포공원"·"여수엑스포공원")은 저장 검사
     * ({@code TripConditionChecks.duplicates})에서야 중복이 된다. 그래서 그 검사와 같은 이름 키로 미리 거른다.
     */
    static List<DayBuilder.Stop> sparesNotVisited(List<DayBuilder.Stop> spares, List<PlaceCandidate> earlier,
                                                  Registry registry) {
        Set<String> visited = new HashSet<>();
        earlier.forEach(c -> visited.add(registry.canonical(c)));
        return spares.stream().filter(x -> !visited.contains(registry.canonical(x.place()))).toList();
    }

    /** 체류 시간 배수. 여유롭게는 한 곳을 오래 보고, 빡빡하게는 여러 곳을 짧게 본다. */
    private static final Map<String, Double> STAY_FACTOR = Map.of("relaxed", 1.25, "tight", 0.85);
    /** 그날 권역과 숙소가 이보다 멀면 저녁을 숙소 쪽에서 먹는다. 도시 안 권역 이동보다 먼 거리다. */
    private static final double FAR_LODGING_KM = 20;
    /** 저녁에 도시를 옮기는 날 새 도시 숙소에 들어가는 기한. */
    private static final LocalTime TRANSFER_LODGING_BY = LocalTime.of(23, 0);

    private static TransportLeg intercity(Destination from, Destination to, VectorEnrichedInput input) {
        if (from == null || to == null || from == to) return null;
        IntercityLegs.IntercityLeg leg = IntercityLegs.legBetween(city(from), city(to), input.transportPref());
        return new TransportLeg(leg.mode(), leg.minutes(), leg.distanceKm(), leg.costWon());
    }

    private static Map<String, DraftPlan.Want> wantsById(DraftPlan draft) {
        Map<String, DraftPlan.Want> out = new HashMap<>();
        if (draft.wants() != null) for (DraftPlan.Want w : draft.wants()) if (w.id() != null) out.put(w.id(), w);
        return out;
    }

    private static boolean isFoodWant(DraftPlan.Want want) {
        return want != null && "food".equals(want.kind());
    }

    /** 요구에 시각이 있으면 그 시각의 칸에 둔다. 일출은 해 뜨기 전에 도착하는 일정이 된다. */
    private static DraftPlan.Item timed(DraftPlan.Item item, DraftPlan.Want want) {
        if (want == null || want.time() == null) return item;
        boolean eatery = isEatery(item) || isFoodWant(want);
        String slot = item.slot();
        String kind = item.kind();
        switch (want.time()) {
            case "lunch", "dinner" -> {
                if (eatery && "meal".equals(kind)) slot = want.time();
            }
            case "sunrise" -> {
                if (!eatery) {
                    slot = "morning";
                    kind = "sunrise";
                }
            }
            case "morning" -> {
                if (!eatery) slot = "morning";
            }
            case "evening", "night" -> {
                slot = eatery ? "dinner" : "evening";
                if (!eatery) kind = "night";
            }
            default -> {
            }
        }
        return new DraftPlan.Item(slot, kind, item.name(), item.area(), item.placeNamed(), item.want(),
                item.experience(), item.reason(), item.localNames());
    }

    /**
     * 끼니 칸에서 찾을 음식.
     *
     * @param wanted   요청한 음식이라 동선에서 조금 멀어도 찾아간다
     * @param required 이름·메뉴로 그 음식을 내는 것이 확인된 식당만 쓴다
     * @param named    그 음식으로 이름난 식당. 메뉴가 맞을 때만 쓴다
     * @param aliases  같은 음식의 다른 표기(현지어·한국에서 부르는 이름)
     */
    record Dish(String text, boolean wanted, boolean required, List<String> named, List<String> aliases,
                WantMatcher.AreaMeal regional, boolean confirmedRequest) {
        Dish(String text, boolean wanted, boolean required, List<String> named, List<String> aliases,
             WantMatcher.AreaMeal regional) {
            this(text, wanted, required, named, aliases, regional, false);
        }

        Dish(String text, boolean wanted, boolean required, List<String> named, List<String> aliases) {
            this(text, wanted, required, named, aliases, null);
        }

        static final Dish NONE = new Dish("", false, false, List.of(), List.of());
    }

    static DayBuilder.Stop relocatedSight(DayBuilder.Stop stop, Request req) {
        if (!Set.of("sight", "night").contains(stop.kind()) || !stop.evening() || stop.reservation() != null
                || stop.place().intentTime() != null || req.conditions() == null
                || NIGHT_WORDS.matcher(stop.place().displayName()).find()) return stop;
        boolean setTime = req.conditions().wants().stream()
                .filter(w -> WantMatcher.matches(w, stop.place()))
                .anyMatch(w -> w.timing() != null || w.text().matches("(?s).*(?:야경|일몰|석양|저녁|밤에|[0-9]:[0-9]{2}).*"));
        if (setTime) return stop;
        return new DayBuilder.Stop(stop.place(), "sight", "afternoon", stop.alternatives(), stop.protect(),
                stop.plain(), stop.durationLimit(), stop.reservation(), stop.requestedMinutes(), stop.window(), stop.preferredMinutes(), stop.sessions());
    }

    // 이용 가능 시각은 그날의 배치에만 쓴다. 사용자 확정 조건과 지정 시각은 그대로 둔다.
    static TripConditions.VisitScope placementWindow(TripConditions.Intent intent, PlaceCandidate place,
                                                      LocalDate date, Integer partySize) {
        return placementWindow(intent, sessionsFor(intent, place, date, partySize));
    }

    private static List<SessionWindow> sessionsFor(TripConditions.Intent intent, PlaceCandidate place,
                                                    LocalDate date, Integer partySize) {
        if (intent == null || intent.scope() == null || intent.scope().timed()
                || intent.action() != TripConditions.Intent.Action.EXPERIENCE || place.attributes() == null) {
            return List.of();
        }
        return place.attributes().sessionWindows(intent.target(), date, partySize);
    }

    private static TripConditions.VisitScope placementWindow(TripConditions.Intent intent, List<SessionWindow> sessions) {
        if (intent == null) return null;
        var scope = intent.scope();
        if (sessions.isEmpty() || sessions.getFirst().first() == 0) return scope;
        int first = sessions.getFirst().first();
        return new TripConditions.VisitScope(scope.days(), scope.daily(), scope.minimum(), scope.maximum(),
                scope.distinct(), scope.minute(), scope.timeQualifier(), first, null, null, false, null,
                scope.startChoices(), scope.anyDay(), TripConditions.VisitScope.TimeState.RESOLVED, scope.startsByDay());
    }

    static Dish dishOf(DraftPlan.Item item, DraftPlan.Want want, Request req) {
        if (!item.placeNamed() && "meal".equals(item.kind()) && req.conditions() != null) {
            var regional = WantMatcher.areaMeal(want, req.conditions().layout());
            if (regional != null && WantMatcher.genericMeal(item.name(), null) != null) {
                return new Dish("", true, false, List.of(), List.of(), regional);
            }
        }
        if (!item.placeNamed() && "meal".equals(item.kind())
                && WantMatcher.genericMeal(item.name(), want == null ? null : want.food()) != null) {
            return Dish.NONE;
        }
        if (isFoodWant(want)) {
            String food = want.food() != null && !want.food().isBlank() ? want.food() : item.name();
            var confirmed = req == null || req.conditions() == null ? null : req.conditions().wants().stream()
                    .filter(w -> w.intent() != null && w.required() && w.text().equals(want.text())
                            && (food.equals(w.food()) || w.intent().action() == TripConditions.Intent.Action.UNRESOLVED
                            && food.equals(w.intent().target())))
                    .findFirst().orElse(null);
            // 사용자 선택지와 모델이 제안한 검색용 별칭은 같은 근거로 쓸 수 없다.
            return new Dish(food, true, true, want.satisfy() == null ? List.of() : want.satisfy(),
                    confirmed == null ? want.foodAliases() : confirmed.intent().alternatives(), null, confirmed != null);
        }
        if (item.placeNamed()) return new Dish(item.name(), false, false, List.of(), List.of());
        boolean wanted = requested(req, item.name(), null);
        return new Dish(item.name(), wanted, wanted, List.of(), List.of());
    }

    static boolean canFillAsRegularMeal(DraftPlan.Item item, DraftPlan.Want want,
                                        List<PlaceCandidate> picks, List<DayBuilder.Stop> day) {
        if (!isFoodWant(want) || want.time() != null || item.placeNamed() || !"meal".equals(item.kind())
                || picks.stream().anyMatch(PlaceCandidate::mealEligible)) return false;
        return day.stream().filter(s -> s.meal() && s.place().mealEligible() && !s.slot().equals(item.slot()))
                .anyMatch(s -> WantMatcher.serves(want.food(), want.foodAliases(), want.satisfy(), s.place()));
    }

    /** 앞서 넣은 장소가 이미 그 요청을 채우는지. 검사가 요구를 채운 것으로 보는 기준과 같다. */
    static boolean servesRequest(DayBuilder.Stop holder, TripConditions.Want asking, PlaceFactsReader.PlaceFact fact) {
        return holder != null && (WantMatcher.matches(asking, holder.place()) || WantMatcher.partOf(asking, fact));
    }

    /**
     * 요청 장소가 앞서 넣은 모델 추천 장소와 같은 곳으로 묶이면 추천 장소를 뺀다. 날짜 순서대로 넣으면 앞날의 추천이 뒷날의
     * 요청을 이미 간 곳으로 밀어낸다.
     *
     * @return 요청 장소를 넣어도 되면 true. 앞서 넣은 곳도 요청 장소면 같은 요청이 두 번 온 것이라 false다
     */
    static boolean yieldToRequest(DayBuilder.Stop holder, PlaceCandidate asked,
                                  List<List<DayBuilder.Stop>> stopsByDay, List<DayBuilder.Stop> today,
                                  List<String> notes) {
        if (holder == null || holder.protect()) return false;
        for (int i = 0; i < stopsByDay.size(); i++) {
            if (stopsByDay.get(i).remove(holder)) {
                notes.add((i + 1) + "일차 뺌: " + holder.place().name() + "(같은 곳을 요청함: " + asked.name() + ")");
            }
        }
        if (today.remove(holder)) {
            notes.add((stopsByDay.size() + 1) + "일차 뺌: " + holder.place().name() + "(같은 곳을 요청함: "
                    + asked.name() + ")");
        }
        return true;
    }

    /** 같은 장소 ID를 서로 다른 날로 명시한 경우에만 여행 전체 중복 제한을 해제한다. */
    private static boolean requestedReturn(Request request, PlaceCandidate place, DraftPlan.Want want, int day,
                                           List<DayBuilder.Stop> today, List<List<DayBuilder.Stop>> previous) {
        Long id = place.placeId();
        if (id == null || want == null || request.conditions() == null
                || today.stream().anyMatch(stop -> id.equals(stop.place().placeId()))) return false;
        boolean current = false;
        for (var condition : request.conditions().wants()) {
            if (!condition.required() || condition.accepted() || !condition.exactPlace()
                    || !condition.placeIds().contains(id) || condition.intent() == null) continue;
            var scope = condition.intent().scope();
            if (scope == null || scope.anyDay() || !scope.requiresDay(day)) continue;
            if (scope.permitsDay(day) && condition.text().equals(want.text())) current = true;
        }
        if (!current) return false;
        for (int i = 0; i < previous.size(); i++) {
            for (var prior : previous.get(i)) {
                if (id.equals(prior.place().placeId()) && prior.requiredOn(i + 1)) return true;
            }
        }
        return false;
    }

    /** @return 관광지로 넣지 않을 이유. 넣어도 되면 null */
    private static String whyNotSight(PlaceCandidate place, boolean asked, TripExclusions exclusions,
                                      Registry registry, Set<String> tripSights) {
        String excluded = exclusions.violatedBy(place);
        if (excluded != null) return excluded;
        if (DraftPlaceResolver.notAVisit(place.name(), place.category())
                && !(asked && CandidatePolicy.roleOf(place) == CandidatePolicy.Role.TRANSIT)) return "방문할 곳 아님";
        String why = registry.whyNotVisit(place, tripSights);
        // 방문 가치는 모델 추정이라 요청한 장소는 관광지가 아니라는 판정만으로 빼지 않는다.
        return NOT_A_SIGHT.equals(why) && asked ? null : why;
    }

    /** 추천한 장소를 쓸 수 없으면 같은 경험으로 적힌 예비 장소로 바꾼다. 경험이 같아야 그날의 이유 문장이 맞다. */
    private PlaceCandidate sameExperience(DraftPlan.Item item, List<DraftPlan.Item> spares,
                                          Set<DraftPlan.Item> usedSpares, VectorEnrichedInput input, Request req,
                                          double[] anchor, TripExclusions exclusions, Registry registry,
                                          Set<String> tripSights, List<String> notes, int day) {
        String experience = PlaceNames.exactKey(item.experience());
        if (experience.isEmpty()) return null;
        for (DraftPlan.Item spare : spares) {
            if (usedSpares.contains(spare) || !experience.equals(PlaceNames.exactKey(spare.experience()))) continue;
            usedSpares.add(spare);
            PlaceCandidate place = resolveOne(spare, input, req, anchor, registry, notes, day);
            if (place != null && !closedOn(place, input.startDate().plusDays(day - 1L), req.country())
                    && whyNotSight(place, false, exclusions, registry, tripSights) == null) return place;
        }
        return null;
    }

    private static String reasonOfExperience(List<DraftPlan.Item> items, DraftPlan.Item spare) {
        String experience = PlaceNames.exactKey(spare.experience());
        if (experience.isEmpty()) return null;
        return items.stream().filter(i -> i.reason() != null && experience.equals(PlaceNames.exactKey(i.experience())))
                .map(DraftPlan.Item::reason).findFirst().orElse(null);
    }

    /**
     * 날마다 여행자에게 보일 이유 문장. 일정에 남은 장소에 붙은 이유만 쓴다. 코드가 빼거나 바꾼 장소의 이유를 쓰면 일정과
     * 다른 말이 된다.
     */
    public static Map<Integer, List<String>> travelerNotes(Result result) {
        Map<Integer, List<String>> out = new java.util.TreeMap<>();
        for (StepData s : result.steps()) {
            String reason = s.place().placeId() == null ? null : result.reasons().get(s.place().placeId());
            if (reason == null) continue;
            List<String> day = out.computeIfAbsent(s.dayNumber(), k -> new ArrayList<>());
            if (!day.contains(reason) && day.size() < 2) day.add(reason);
        }
        return out;
    }

    private static List<Placed> placedOf(DayBuilder.Built built) {
        Map<Long, Integer> startById = new HashMap<>();
        for (StepData s : built.steps()) {
            Integer m = ScheduleTimes.toMinutesOrNull(s.startTime());
            if (s.place().placeId() != null && m != null) startById.putIfAbsent(s.place().placeId(), m);
        }
        List<Placed> out = new ArrayList<>();
        for (DayBuilder.Stop stop : built.stops()) {
            out.add(new Placed(stop, startById.getOrDefault(stop.place().placeId(), 0)));
        }
        return out;
    }

    /** 시간대별로 새 장소를 놓을 기준 시각. 같은 시각이면 기존 장소 뒤에 놓인다. */
    private static final Map<String, Integer> SLOT_AT = Map.of(
            "morning", 10 * 60, "lunch", 12 * 60, "afternoon", 14 * 60 + 30, "dinner", 18 * 60, "evening", 20 * 60);

    /**
     * 다 지은 일정에 모델의 수정을 반영하고 시각과 이동만 다시 맞춘다. 수정하지 않은 장소의 순서는 그대로 두고 빈 시간도
     * 채우지 않는다. 다시 지으면 코드의 채우기가 모델이 뺀 장소를 되살린다.
     */
    public Result applyEdits(Request req, Result prior, List<DraftEdit> edits) {
        return applyEdits(req, prior, edits, true);
    }

    record BudgetSwap(int day, PlaceCandidate from, PlaceCandidate to, boolean lodging) {}

    Result applyBudgetSwap(Request req, Result prior, BudgetSwap swap) {
        return applyEdits(req, prior, List.of(), false, swap);
    }

    private Result applyEdits(Request req, Result prior, List<DraftEdit> edits, boolean fillOpenTime) {
        return applyEdits(req, prior, edits, fillOpenTime, null);
    }

    private Result applyEdits(Request req, Result prior, List<DraftEdit> edits, boolean fillOpenTime, BudgetSwap swap) {
        Registry registry = new Registry(factsReader, req.cityNames(), vectorSearch.nearSearch(req.input()),
                req.cities(), req.conditions());
        registry.useLodgingBudget(req.input(), prior.placed().stream()
                .map(day -> day.stream().map(Placed::stop).toList()).toList());
        prior.candidates().forEach(registry::add);
        if (!prior.frames().isEmpty()) {
            DayBuilder.Frame lastFrame = prior.frames().get(prior.frames().size() - 1);
            registry.useHubs(prior.frames().get(0).arrivalHub(), lastFrame.endIsHub() ? lastFrame.endAt() : null);
        }
        List<String> notes = new ArrayList<>(prior.notes());
        TripExclusions exclusions = req.exclusions();
        List<List<Placed>> days = new ArrayList<>();
        prior.placed().forEach(day -> days.add(new ArrayList<>(day)));
        List<DayBuilder.Frame> fixedFrames = new ArrayList<>(prior.frames());
        if (swap != null) applyBudgetSwap(days, fixedFrames, swap);
        MealLedger used = new MealLedger();
        for (int d = 0; d < days.size(); d++) {
            used.on(d + 1, null);
            used.setVisits(d + 1, days.get(d).stream().map(p -> p.stop().place()).toList());
            for (Placed p : days.get(d)) {
                if (p.stop().meal() || "cafe".equals(p.stop().kind())) used.add(p.stop().place());
            }
        }
        Set<Long> removed = new HashSet<>();
        TripRoutes.Session routes = prior.routes() != null ? prior.routes() : tripRoutes.session(req.country());
        Set<String> knownNotes = new HashSet<>(routes.notes());
        for (DraftEdit e : edits == null ? List.<DraftEdit>of() : edits) {
            String failed = isLodgingEdit(e, fixedFrames, req)
                    ? applyLodgingEdit(e, fixedFrames, req, registry)
                    : applyEdit(e, days, req, exclusions, used, registry, removed);
            notes.add((failed == null ? "수정함: " : "수정 못 함(" + failed + "): ") + describe(e));
        }
        List<StepData> steps = new ArrayList<>();
        List<PlaceCandidate> earlier = new ArrayList<>();
        List<DayBuilder.Frame> frames = new ArrayList<>();
        List<List<Placed>> placed = new ArrayList<>();
        List<Omission> omissions = new ArrayList<>();
        for (int d = 0; d < days.size(); d++) {
            DayBuilder.Frame f = fixedFrames.get(d);
            List<Placed> day = days.get(d);
            int dayNumber = d + 1;
            day.removeIf(p -> {
                boolean repeat = !p.stop().meal() && !p.stop().protect()
                        && DayBuilder.sameSpotAsAny(p.stop().place(), earlier);
                if (repeat) notes.add(dayNumber + "일차 수정 뒤 뺌: " + p.stop().place().name() + "(이미 간 곳)");
                return repeat;
            });
            // 모델이 끼니를 빼거나 다른 날로 옮긴 날은 그날 동선 근처에서 끼니를 다시 넣는다.
            List<DayBuilder.Stop> current = day.stream().map(Placed::stop).toList();
            double[] anchor = centroid(current.stream().map(DayBuilder.Stop::place).toList());
            used.on(dayNumber, f.date());
            used.setVisits(dayNumber, current.stream().map(DayBuilder.Stop::place).toList());
            List<DayBuilder.Stop> withMeals = withMeals(current, f.startMin(), f.endMin(), req.input(), req,
                    anchor == null ? req.cityCenter() : anchor,
                    prefersShortWalks(req) && !f.endIsHub() && f.endAt() != null ? coordsOf(f.endAt()) : null,
                    exclusions, used, registry, switch (ExplicitWishScope.evening(req.input().description(),
                            req.input().startDate(), prior.frames().size(), dayNumber,
                            ExplicitWishScope.visitClauses(req.input().description(), req.input().startDate(),
                                    prior.frames().size(), dayNumber))) {
                        case NORMAL, OUT -> true;
                        case REST, IN, END -> false;
                    });
            for (DayBuilder.Stop meal : withMeals.subList(current.size(), withMeals.size())) {
                // 저녁은 야경·밤 일정보다 앞에 둔다. 다시 지을 때 정한 순서대로 돌기 때문이다.
                int when = "dinner".equals(meal.slot()) ? DayBuilder.DINNER_EARLIEST - 1 : SLOT_AT.get(meal.slot());
                day.add(new Placed(meal, when));
            }
            // 모델이 뺀 장소를 빼고 남은 예비 장소로 빈 시간을 채운다.
            List<DayBuilder.Stop> spares = fillOpenTime ? f.spares().stream()
                    .filter(x -> !removed.contains(x.place().placeId())).toList() : List.of();
            DayBuilder.Frame frame = f.withSpares(sparesNotVisited(spares, earlier, registry), List.copyOf(earlier));
            List<DayBuilder.Stop> stops = day.stream()
                    .sorted(Comparator.comparingInt(Placed::at)).map(Placed::stop).toList();
            TripRoutes.Day routed = routes.route(frame, DayBuilder.build(frame, stops, true));
            DayBuilder.Built built = routed.built();
            built.dropped().forEach(x -> notes.add(frame.dayNumber() + "일차 수정 뒤 뺌: " + x));
            built.missed().forEach(m -> omissions.add(new Omission(dayNumber, m.stop().place(), m.reason(),
                    m.cause())));
            earlier.addAll(built.placed());
            steps.addAll(built.steps());
            frames.add(routed.frame());
            placed.add(placedOf(built));
        }
        routes.notes().stream().filter(n -> !knownNotes.contains(n)).forEach(n -> notes.add("이동: " + n));
        Set<Long> kept = new HashSet<>();
        placed.forEach(day -> day.forEach(p -> kept.add(p.stop().place().placeId())));
        omissions.removeIf(o -> kept.contains(o.place().placeId()));
        prior.omissions().stream().filter(o -> !kept.contains(o.place().placeId())
                && omissions.stream().noneMatch(x -> Objects.equals(x.place().placeId(), o.place().placeId())))
                .forEach(omissions::add);
        return new Result(AlternativeBuilder.pruneUsedAndRenumber(withLodgingOptions(steps, frames, req, registry, exclusions)),
                registry.list(), notes, frames, placed,
                prior.reasons(), omissions, routes);
    }

    private static void applyBudgetSwap(List<List<Placed>> days, List<DayBuilder.Frame> frames, BudgetSwap swap) {
        if (swap.lodging()) {
            replaceLodging(frames, swap.from(), swap.to());
            return;
        }
        List<Placed> day = days.get(swap.day() - 1);
        day.replaceAll(p -> Objects.equals(p.stop().place().placeId(), swap.from().placeId())
                ? new Placed(new DayBuilder.Stop(swap.to(), p.stop().kind(), p.stop().slot(), List.of()), p.at()) : p);
    }

    /** @return 반영하지 못한 이유. 반영했으면 null */
    private String applyEdit(DraftEdit e, List<List<Placed>> days, Request req, TripExclusions exclusions,
                             MealLedger used, Registry registry, Set<Long> removed) {
        if (e.day() == null || e.day() < 1 || e.day() > days.size()) return "날짜 없음";
        List<Placed> day = days.get(e.day() - 1);
        int at = indexOf(day, e.target(), req);
        if (at >= 0 && !"add".equals(e.op()) && !"move".equals(e.op())) removed.add(day.get(at).stop().place().placeId());
        String op = Objects.toString(e.op(), "");
        switch (op) {
            case "remove" -> {
                if (at < 0) return "일정에 없는 장소";
                day.remove(at);
                return null;
            }
            case "move" -> {
                if (at < 0) return "일정에 없는 장소";
                if (e.toDay() == null || e.toDay() < 1 || e.toDay() > days.size()) return "날짜 없음";
                var stop = day.get(at).stop();
                if (stop.reservation() != null || stop.window() != null && !stop.window().permitsDay(e.toDay())) {
                    return "예약 또는 지정일과 충돌";
                }
                String slot = e.slot() != null ? e.slot() : stop.slot();
                day.remove(at);
                days.get(e.toDay() - 1).add(new Placed(stop.withSlot(slot), SLOT_AT.getOrDefault(slot, SLOT_AT.get("afternoon"))));
                return null;
            }
            case "replace", "add" -> {
                boolean replace = "replace".equals(op);
                if (replace && at < 0) return "일정에 없는 장소";
                DayBuilder.Stop old = at < 0 ? null : day.get(at).stop();
                String kind = e.kind() != null ? e.kind() : old != null && replace ? old.kind() : "sight";
                String slot = e.slot() != null ? e.slot() : old != null ? old.slot() : "afternoon";
                double[] near = old != null ? coordsOf(old.place()) : centroid(day.stream()
                        .map(p -> p.stop().place()).toList());
                if (near == null) near = req.cityCenter();
                used.on(e.day(), req.input().startDate().plusDays(e.day() - 1));
                DraftPlan.Item item = mealSlot(new DraftPlan.Item(slot, kind, e.name(), null, e.placeNamed()));
                DayBuilder.Stop stop = stopFor(item, req, near, exclusions, used, registry);
                if (stop == null) return "장소를 찾지 못함";
                // 끼니를 넣는 편집은 그 칸의 끼니를 바꾸는 것이다. 그대로 더하면 점심을 두 번 먹는다.
                if (stop.meal()) {
                    Placed same = day.stream().filter(p -> p.stop().meal() && p.stop().slot().equals(item.slot())
                            && (old == null || p.stop() != old)).findFirst().orElse(null);
                    if (same != null) {
                        removed.add(same.stop().place().placeId());
                        int sameAt = day.indexOf(same);
                        if (at > sameAt) at--;
                        day.remove(same);
                    }
                }
                if (!isEatery(item)) {
                    Set<String> visited = new HashSet<>();
                    for (List<Placed> other : days) {
                        for (Placed p : other) {
                            if ((!replace || p.stop() != old) && !p.stop().meal()) {
                                visited.add(registry.canonical(p.stop().place()));
                            }
                        }
                    }
                    String why = registry.whyNotVisit(stop.place(), visited);
                    if (why != null) return why;
                }
                if (replace) {
                    day.set(at, new Placed(stop, day.get(at).at()));
                } else {
                    int when = old != null ? day.get(at).at() + 1 : SLOT_AT.getOrDefault(slot, SLOT_AT.get("afternoon"));
                    day.add(new Placed(stop, when));
                }
                return null;
            }
            default -> {
                return "알 수 없는 수정";
            }
        }
    }

    private static final java.util.regex.Pattern LODGING_WORDS = java.util.regex.Pattern.compile(
            "근처|주변|인근|쪽|숙소|호텔|숙박|게스트하우스|리조트|펜션");

    /** 수정 대상이 그날 밤 숙소이거나 전날 밤 숙소인지. */
    private static boolean isLodgingEdit(DraftEdit e, List<DayBuilder.Frame> frames, Request req) {
        if (!"replace".equals(e.op()) || e.day() == null || e.day() < 1 || e.day() > frames.size()) return false;
        return lodgingOf(frames.get(e.day() - 1), e.target(), req) != null;
    }

    private static PlaceCandidate lodgingOf(DayBuilder.Frame f, String target, Request req) {
        if (f.endAt() != null && !f.endIsHub() && sameName(f.endAt().name(), target, req)) return f.endAt();
        if (f.startAt() != null && sameName(f.startAt().name(), target, req)) return f.startAt();
        return null;
    }

    /**
     * 숙소를 바꾼다. 새 이름이 숙소로 연결되면 그곳에, 아니면 그 이름이 가리키는 동네의 숙소에 묵는다. 같은 숙소에 묵던
     * 밤은 모두 바꿔 연박을 유지한다.
     */
    private String applyLodgingEdit(DraftEdit e, List<DayBuilder.Frame> frames, Request req, Registry registry) {
        PlaceCandidate old = lodgingOf(frames.get(e.day() - 1), e.target(), req);
        double[] near = coordsOf(old);
        VectorEnrichedInput input = req.input();
        DraftPlaceResolver.Resolution r = resolver.resolve(e.name(), "lodging", input.regions(), req.cityNames(), near);
        Predicate<PlaceCandidate> openOnStay = c -> canReplaceLodging(frames, old, c);
        PlaceCandidate chosen = r.place() == null ? null : registry.add(r.place());
        // 숙소로 찾지 못하면 연결기가 관광지까지 넓혀 찾는다. 그때는 그 동네의 숙소로 본다.
        if (chosen != null && (CandidatePolicy.roleOf(chosen) != CandidatePolicy.Role.LODGING
                || !openOnStay.test(chosen) || near != null && coordsOf(chosen) != null && kmBetween(near, coordsOf(chosen)) > CITY_KM)) {
            chosen = null;
        }
        if (chosen == null) {
            String area = LODGING_WORDS.matcher(Objects.toString(e.name(), "")).replaceAll(" ").trim();
            DraftPlaceResolver.Resolution a = resolver.resolve(area, "sight", input.regions(), req.cityNames(), near);
            double[] at = a.place() == null ? null : DraftPlaceResolver.coords(a.place());
            if (at != null && near != null && kmBetween(near, at) > CITY_KM) at = null;
            PlaceCandidate pick = at == null ? null
                    : pickLodging(registry, at, LODGING_SEARCH_KM, LODGING_LIMIT, input.companionType(),
                    req.exclusions(), true, openOnStay);
            chosen = pick == null ? null : registry.add(pick);
        }
        if (chosen == null) return "숙소를 찾지 못함";
        replaceLodging(frames, old, chosen);
        return null;
    }

    private static boolean canReplaceLodging(List<DayBuilder.Frame> frames, PlaceCandidate old, PlaceCandidate replacement) {
        return frames.stream().filter(f -> f.endAt() != null && !f.endIsHub()
                        && Objects.equals(f.endAt().placeId(), old.placeId()))
                .allMatch(f -> DayTiming.unavailable(replacement, f.date(), false) == null);
    }

    private static void replaceLodging(List<DayBuilder.Frame> frames, PlaceCandidate old, PlaceCandidate chosen) {
        for (int i = 0; i < frames.size(); i++) {
            DayBuilder.Frame f = frames.get(i);
            boolean end = f.endAt() != null && !f.endIsHub() && Objects.equals(f.endAt().placeId(), old.placeId());
            boolean start = f.startAt() != null && Objects.equals(f.startAt().placeId(), old.placeId());
            if (!end && !start) continue;
            frames.set(i, f.withLodging(start ? chosen : f.startAt(), end ? chosen : f.endAt()));
        }
    }

    private DayBuilder.Stop stopFor(DraftPlan.Item item, Request req, double[] near, TripExclusions exclusions,
                                    MealLedger used, Registry registry) {
        VectorEnrichedInput input = req.input();
        if (isEatery(item) && !item.placeNamed()) {
            boolean wanted = requested(req, item.name(), null);
            Dish dish = new Dish(item.name(), wanted, wanted, List.of(), List.of());
            List<PlaceCandidate> picks = pickEatery(item.kind(), item.slot(), dish, input, req, near, exclusions,
                    used, registry);
            if (picks.isEmpty()) return null;
            used.add(picks.get(0));
            return new DayBuilder.Stop(picks.get(0), item.kind(), item.slot(), picks.subList(1, picks.size()), true);
        }
        DraftPlaceResolver.Resolution r = resolver.resolveNamed(item.name(), item.localNames(), item.kind(),
                input.regions(), req.cityNames(), near);
        if (r.place() == null || namesOnlyArea(r, item, req)) return null;
        PlaceCandidate place = registry.add(r.place());
        if (exclusions.violatedBy(place) != null) return null;
        if (!isEatery(item)) {
            boolean permitted = CandidatePolicy.roleOf(place) == CandidatePolicy.Role.TRANSIT
                    ? requestedTransitVisit(req, item, place) : !DraftPlaceResolver.notAVisit(place.name(), place.category());
            if (!permitted) return null;
        }
        if (isEatery(item)) used.add(place);
        // 모델이 고쳐 넣은 장소는 요청 장소처럼 지킨다. 코드의 판단 규칙은 영업시간·시각 같은 사실만 넘지 못한다.
        return new DayBuilder.Stop(place, kindOf(item, place), slotOf(item, place), List.of(), true);
    }

    /** 수정 대상 이름과 같은 장소. 모델은 일정에 적힌 이름을 옮겨 쓰지만 괄호·도시 이름을 빼기도 한다. */
    private static int indexOf(List<Placed> day, String target, Request req) {
        if (target == null || target.isBlank()) return -1;
        for (int i = 0; i < day.size(); i++) {
            PlaceCandidate p = day.get(i).stop().place();
            if (exactName(p.name(), target, req) || exactName(p.displayName(), target, req)) return i;
        }
        for (int i = 0; i < day.size(); i++) {
            PlaceCandidate p = day.get(i).stop().place();
            if (sameName(p.name(), target, req) || sameName(p.displayName(), target, req)) return i;
        }
        return -1;
    }

    private static boolean exactName(String name, String target, Request req) {
        return DraftPlaceResolver.queryKey(name, req.cityNames()).equals(DraftPlaceResolver.queryKey(target,
                req.cityNames())) || PlaceNames.bareKey(name).equals(PlaceNames.bareKey(target));
    }

    private static boolean sameName(String name, String target, Request req) {
        if (name == null || target == null || target.isBlank()) return false;
        if (exactName(name, target, req)) return true;
        String want = DraftPlaceResolver.queryKey(target, req.cityNames());
        String bare = PlaceNames.bareKey(name);
        return !want.isEmpty() && !bare.isEmpty() && (bare.contains(want) || want.contains(bare));
    }

    private static String describe(DraftEdit e) {
        return e.day() + "일차 " + e.op() + " " + Objects.toString(e.target(), "")
                + (e.name() == null ? "" : " → " + e.name())
                + (e.toDay() == null ? "" : " → " + e.toDay() + "일차");
    }

    static boolean nearRestDinner(PlaceCandidate dinner, double[] hotel, List<PlaceCandidate> lunches, boolean tour) {
        if (hotel == null || kmTo(dinner, hotel) > WALK_SEARCH_KM || snackOnly(dinner.name())) return false;
        return variedDinner(dinner, lunches, tour);
    }

    /** 저녁이 빠졌을 때만 실제로 남은 두 야경 사이에서 기존 식당과 같은 동선의 후보를 비교한다. */
    private DayBuilder.Built recoverEveningDinner(DayBuilder.Frame frame, List<DayBuilder.Stop> stops,
                                                   List<DayBuilder.Stop> tomorrow, DayBuilder.Built built,
                                                   Request req, MealLedger used, Registry registry) {
        if (!built.missed().isEmpty() || frame.checkIn() != null || frame.lastLeg() != null
                || built.stops().stream().anyMatch(s -> s.meal() && "dinner".equals(s.slot())
                        || s.reservation() != null || s.hotelBreak())) return built;
        var dinner = stops.stream().filter(s -> s.meal() && "dinner".equals(s.slot())).findFirst().orElse(null);
        if (dinner == null || keepVisit(dinner) || dinner.fullVisit()) return built;
        var lunches = java.util.stream.Stream.concat(built.stops().stream(), tomorrow.stream())
                .filter(DayBuilder::isLunch).map(DayBuilder.Stop::place).toList();
        boolean tour = ExplicitWishScope.foodTour(req.input().description());
        var views = built.stops().stream().filter(DayBuilder.Stop::evening).limit(2).toList();
        var from = views.getFirst().place();
        var to = views.getLast().place();
        Predicate<PlaceCandidate> eligible = c -> c.mealEligible() && variedDinner(c, lunches, tour)
                && !closedAtSlot(c, "dinner", frame.date()) && !built.placed().contains(c);
        var choice = java.util.stream.Stream.concat(java.util.stream.Stream.of(dinner.place()), dinner.alternatives().stream())
                .filter(eligible).findFirst().orElseGet(() -> pickEatery("meal", "dinner", Dish.NONE, req.input(), req,
                        coordsOf(from), req.exclusions(), used, registry, from, to).stream().filter(eligible).findFirst().orElse(null));
        if (choice == null) return built;
        var after = DayBuilder.dinnerBetweenVisits(frame, built, new DayBuilder.Stop(choice, "meal", "dinner", List.of()));
        if (after != built) used.add(choice);
        return after;
    }

    private static boolean variedDinner(PlaceCandidate dinner, List<PlaceCandidate> lunches, boolean tour) {
        String kind = CandidatePolicy.cuisineOf(dinner);
        return tour || !CandidateLookup.isSpecificKind(kind) || lunches.stream()
                .map(CandidatePolicy::cuisineOf).filter(CandidateLookup::isSpecificKind)
                .noneMatch(other -> PlaceCategoryConstants.mealGroup(kind).equals(PlaceCategoryConstants.mealGroup(other)));
    }

    private static boolean lateStop(DayBuilder.Stop stop) {
        return stop.evening() || "dinner".equals(stop.slot());
    }

    private static boolean keepVisit(DayBuilder.Stop stop) {
        return stop.protect() || stop.place().userSelected() || stop.place().intentProtected()
                || stop.reservation() != null;
    }

    /** 같은 경험을 여러 시설에 중복 적용하지 않는다. 날짜가 지정된 방문과 예약은 원래 조건을 지킨다. */
    static List<DayBuilder.Stop> focusedVisits(List<DayBuilder.Stop> visits, List<String> clauses, Set<String> done) {
        List<DayBuilder.Stop> out = new ArrayList<>(visits);
        for (String clause : clauses) {
            if (done.contains(clause)) continue;
            for (int i = 0; i < out.size(); i++) {
                var stop = out.get(i);
                Integer stay = ExplicitWishScope.stayMinutes(List.of(clause), stop);
                if (stay == null || stop.requestedMinutes() != null) continue;
                out.set(i, stop.forStay(stay));
                break;
            }
        }
        // 시설 안에서 쉬는 시간은 EmbeddedMeals가 실제 방문 구간을 보고 판정한다.
        if (out.stream().anyMatch(DayBuilder.Stop::parkDay)) {
            out.removeIf(s -> !keepVisit(s) && !lateStop(s) && (!s.meal() || DayBuilder.isLunch(s)));
        }
        return out;
    }

    /**
     * 점심·저녁 칸이 비어 있으면 그날 동선 근처 식당으로 채운다. 초안이 끼니를 빠뜨리거나 연결에 실패한 날 끼니 없이
     * 숙소로 들어가는 일정이 된다. 야시장 관람만으로 한 끼 식사를 대체하지 않는다.
     *
     * @param dinnerAt 저녁을 찾을 곳. null이면 저녁 방문, 없으면 오후 방문 근처에서 찾는다
     */
    private List<DayBuilder.Stop> withMeals(List<DayBuilder.Stop> stops, int start, int end,
                                            VectorEnrichedInput input, Request req, double[] anchor,
                                            double[] dinnerAt, TripExclusions exclusions, MealLedger used,
                                            Registry registry, boolean fillDinner) {
        List<DayBuilder.Stop> out = new ArrayList<>(stops);
        boolean hasLunch = stops.stream().anyMatch(s -> DayBuilder.isLunch(s) || s.parkDay());
        boolean hasDinner = stops.stream().anyMatch(s -> s.meal() && "dinner".equals(s.slot()))
                || stops.stream().anyMatch(s -> s.evening() && CandidatePolicy.roleOf(s.place()) == CandidatePolicy.Role.MEAL);
        if (!hasLunch && start <= LUNCH_LATEST && end >= DayBuilder.LUNCH_EARLIEST + DayBuilder.MEAL_MINUTES) {
            double[] near = nearSlot(stops, "morning", anchor);
            List<PlaceCandidate> picks = pickEatery("meal", "lunch", Dish.NONE, input, req, near, exclusions, used,
                    registry);
            if (!picks.isEmpty()) {
                used.add(picks.get(0));
                out.add(new DayBuilder.Stop(picks.get(0), "meal", "lunch", picks.subList(1, picks.size())));
            }
        }
        if (fillDinner && !hasDinner && end >= DayBuilder.DINNER_EARLIEST + DayBuilder.MEAL_MINUTES) {
            double[] near = dinnerAt != null ? dinnerAt : nearSlot(stops, "evening", nearSlot(stops, "afternoon", anchor));
            List<PlaceCandidate> picks = pickEatery("meal", "dinner", Dish.NONE, input, req, near, exclusions, used,
                    registry);
            if (!picks.isEmpty()) {
                used.add(picks.get(0));
                out.add(new DayBuilder.Stop(picks.get(0), "meal", "dinner", picks.subList(1, picks.size())));
            }
        }
        return out;
    }

    /** 관광지 쪽에 저녁 후보가 없는 날만 실제 마지막 방문에서 숙소로 돌아가는 길을 살핀다. */
    private DayBuilder.Built recoverDinnerOnReturn(DayBuilder.Frame frame, DayBuilder.Built built, Request req,
                                                   double[] lodging, TripExclusions exclusions, MealLedger used,
                                                   Registry registry) {
        if (frame.endMin() < DayBuilder.DINNER_EARLIEST + DayBuilder.MEAL_MINUTES || !DayBuilder.hasLunch(built)
                || built.stops().stream().anyMatch(s -> lateStop(s) || s.reservation() != null)
                || !built.missed().isEmpty()) return built;
        var previous = built.stops().getLast().place();
        var lunches = built.stops().stream().filter(DayBuilder::isLunch).map(DayBuilder.Stop::place).toList();
        boolean tour = ExplicitWishScope.foodTour(req.input().description());
        var choices = pickEatery("meal", "dinner", Dish.NONE, req.input(), req, lodging, exclusions,
                used, registry, previous, frame.endAt()).stream()
                .filter(c -> c.mealEligible() && !closedAtSlot(c, "dinner", frame.date())
                        && nearRestDinner(c, lodging, lunches, tour)).toList();
        if (choices.isEmpty()) return built;
        var next = dinnerOnReturn(frame, built, choices, req.input().pace());
        if (next != built) used.add(next.stops().getLast().place());
        return next;
    }

    static DayBuilder.Built dinnerOnReturn(DayBuilder.Frame frame, DayBuilder.Built built,
                                           List<PlaceCandidate> choices, String pace) {
        if (built.steps().isEmpty() || choices.isEmpty()) return built;
        var home = built.steps().getLast();
        if (home.place() == null || !Objects.equals(home.place().placeId(), frame.endAt().placeId())) return built;
        Integer arrival = ScheduleTimes.toMinutesOrNull(home.startTime());
        if (arrival == null) return built;
        var trial = new ArrayList<>(built.stops());
        int spare = DayBuilder.DINNER_EARLIEST - arrival;
        // 식당 앞에서 오래 기다리지 않게 연박 중인 여유 일정에서만 숙소 휴식을 활용한다.
        if (spare > DayBuilder.GAP_TO_FILL) {
            if (!"relaxed".equals(pace) || frame.slowWalk() || frame.startAt() == null
                    || !Objects.equals(frame.startAt().placeId(), frame.endAt().placeId())) return built;
            var out = frame.leg(frame.endAt(), choices.getFirst());
            var back = frame.leg(choices.getFirst(), frame.endAt());
            if (out == null || back == null || out.durationMin() + back.durationMin() >= spare
                    || spare - out.durationMin() < ScheduleTuning.HOTEL_BREAK_MINUTES) return built;
            trial.add(new DayBuilder.Stop(frame.endAt(), "checkIn", "afternoon", List.of(), true, null,
                    null, null, ScheduleTuning.HOTEL_BREAK_MINUTES));
        }
        trial.add(new DayBuilder.Stop(choices.getFirst(), "meal", "dinner", choices.subList(1, choices.size())));
        var next = DayBuilder.build(frame.withSpares(List.of(), frame.earlier()), trial, true);
        if (DayBuilder.needsRecovery(frame, trial, next) || next.steps().size() <= built.steps().size()
                || next.stops().size() != trial.size()
                || !next.stops().subList(0, built.stops().size()).equals(built.stops())) return built;
        // 저녁을 보태려고 앞서 확보한 관람이나 식사 시간을 줄이지 않는다.
        for (int i = 0; i < built.steps().size() - 1; i++) {
            var old = built.steps().get(i);
            var revised = next.steps().get(i);
            if (!old.startTime().equals(revised.startTime()) || !old.endTime().equals(revised.endTime())) return built;
        }
        return new DayBuilder.Built(next.steps(), built.drops(), next.placed(), next.stops(), next.hops());
    }

    private DayBuilder.Built recoverDepartureLunch(DayBuilder.Frame frame, List<DayBuilder.Stop> stops,
                                                    DayBuilder.Built built, Request req, MealLedger used,
                                                    Registry registry) {
        if (built.stops().stream().anyMatch(DayBuilder.Stop::parkDay)) return built;
        if (!frame.endIsHub() || frame.startAt() == null || DayBuilder.hasLunch(built)
                || stops.stream().anyMatch(s -> DayBuilder.isLunch(s) && (s.protect() || s.place().userSelected()))) {
            return built;
        }
        PlaceCandidate before = built.stops().isEmpty() ? frame.startAt() : built.stops().getLast().place();
        if (DayBuilder.endLimit(frame, before) < DayBuilder.LUNCH_EARLIEST + DayBuilder.MEAL_MINUTES) return built;
        // 공항 직전의 마지막 관광지와 점심 무렵 끝나는 방문은 서로 먼 곳일 수 있다.
        List<PlaceCandidate> anchors = new ArrayList<>();
        for (StepData step : built.steps()) {
            Integer end = ScheduleTimes.toMinutesOrNull(step.endTime());
            if (step.place() != null && end != null && end >= DayBuilder.LUNCH_EARLIEST - 30
                    && end <= DayBuilder.LUNCH_LATEST_START) {
                built.stops().stream().map(DayBuilder.Stop::place)
                        .filter(p -> Objects.equals(p.placeId(), step.place().placeId()))
                        .findFirst().ifPresent(anchors::add);
                if (!anchors.isEmpty()) break;
            }
        }
        if (!anchors.contains(before)) anchors.add(before);
        Set<Long> tried = new HashSet<>();
        for (PlaceCandidate anchor : anchors) {
            if (coordsOf(anchor) == null) continue;
            List<PlaceCandidate> near = pickEatery("meal", "lunch", Dish.NONE, req.input(), req,
                    coordsOf(anchor), req.exclusions(), used, registry);
            for (PlaceCandidate restaurant : near) {
                if (!tried.add(restaurant.placeId()) || !restaurant.mealEligible()) continue;
                List<DayBuilder.Stop> retry = new ArrayList<>(built.stops());
                retry.addFirst(new DayBuilder.Stop(restaurant, "meal", "lunch", List.of()));
                DayBuilder.Built revised = DayBuilder.build(frame.withSpares(List.of(), frame.earlier()), retry);
                if (!DayBuilder.hasLunch(revised) || !keepsProtectedStopsAndMeals(built, revised)) continue;
                List<DayBuilder.Drop> drops = new ArrayList<>(built.drops());
                drops.addAll(revised.drops());
                return new DayBuilder.Built(revised.steps(), drops, revised.placed(), revised.stops(), revised.hops());
            }
        }
        return built;
    }

    private static double[] nearSlot(List<DayBuilder.Stop> stops, String slot, double[] anchor) {
        for (int i = stops.size() - 1; i >= 0; i--) {
            if (slot.equals(stops.get(i).slot()) && coordsOf(stops.get(i).place()) != null) {
                return coordsOf(stops.get(i).place());
            }
        }
        return anchor;
    }

    /**
     * 요청 문장이나 꼭 할 것에 나온 장소인지. 같은 지명으로 시작하는 역·식당을 다른 필수 장소로 고정하지 않는다.
     */
    private static boolean requested(Request req, String itemName, String placeName) {
        String wanted = PlaceNames.exactKey(Objects.toString(req.input().description(), "")
                + String.join(" ", req.mustDo() == null ? List.of() : req.mustDo()));
        if (wanted.isEmpty()) return false;
        for (String name : List.of(Objects.toString(itemName, ""), Objects.toString(placeName, ""))) {
            if (TripExclusions.namesAvoided(name, req.avoidPlaceNames())) continue;
            String k = DraftPlaceResolver.queryKey(name, req.cityNames());
            if (k.length() >= 3 && wanted.contains(k)) return true;
        }
        return false;
    }

    /** 넓은 지역을 가고 싶다는 요구는 초안이 고른 그 지역의 역을 별도 관광으로 고정하지 않는다. */
    private static boolean requestedTransitVisit(Request req, DraftPlan.Item item, PlaceCandidate place) {
        String itemName = DraftPlaceResolver.hubName(item.name(), null) ? item.name() : null;
        return place.userSelected() || requested(req, itemName, place.displayName());
    }

    private static Integer fixedVisitDay(Request req, PlaceCandidate place, LocalDate startDate, int days) {
        if (req.conditions() == null || place.placeId() == null) return null;
        for (var want : req.conditions().wants()) {
            if (!want.required() || want.accepted() || !want.placeIds().contains(place.placeId())) continue;
            var scope = WantMatcher.scopeOf(want, startDate, days, true);
            if (!scope.daily() && scope.days().size() == 1) return scope.days().iterator().next();
        }
        return null;
    }

    /**
     * 요청 장소가 그날 쉬면 같은 도시의 연 날로 옮긴다. 날짜를 옮기지 않으면 그 장소가 일정에서 빠진다.
     * 낮 시간이 넉넉한 날 가운데 원래 날에 가까운 날을 고른다. 저녁 도착일로 옮기면 들어갈 시간이 없어 빠진다.
     */
    static void moveClosedRequests(List<List<DayBuilder.Stop>> stopsByDay, List<Destination> cityByDay,
                                           LocalDate startDate, Request req, List<String> notes) {
        int dayCount = stopsByDay.size();
        for (int d = 0; d < dayCount; d++) {
            for (DayBuilder.Stop stop : List.copyOf(stopsByDay.get(d))) {
                if (!stop.protect() || stop.reservation() != null) continue;
                if (stop.requiredOn(d + 1)) continue;
                Integer requested = fixedVisitDay(req, stop.place(), startDate, dayCount);
                if (requested != null) {
                    // 날짜를 바꾸는 복구는 지정일의 영업 근거가 있을 때만 시도한다. 불일치는 기존 검사가 거절한다.
                    int target = requested - 1;
                    if (target == d || target < 0 || target >= dayCount || stop.meal()
                            || cityByDay.get(target) != cityByDay.get(d)) continue;
                    var p = stop.place();
                    var date = startDate.plusDays(target);
                    var stated = DayTiming.statedHoursOn(p.name(), p.category(), p.openingHours(), p.visit(), date);
                    var windows = OpeningHoursText.rangesFor(stated, date.getDayOfWeek());
                    if (windows == null || windows.isEmpty() || unavailableVisit(stop, req, startDate, target) != null
                            || DayTiming.unavailable(p, date, false) != null) continue;
                    stopsByDay.get(d).remove(stop);
                    stopsByDay.get(target).add(stop);
                    continue;
                }
                String reason = unavailableVisit(stop, req, startDate, d);
                if (reason == null) continue;
                int from = d;
                java.util.Optional<Integer> to = java.util.stream.IntStream.range(0, dayCount).boxed()
                        .filter(o -> o != from && cityByDay.get(o) == cityByDay.get(from))
                        .filter(o -> unavailableVisit(stop, req, startDate, o) == null)
                        .min(Comparator.comparing((Integer o) -> daytimeMinutes(req, o, dayCount) < MIN_MOVE_DAYTIME)
                                .thenComparingInt(o -> Math.abs(o - from))
                                .thenComparingInt(o -> -daytimeMinutes(req, o, dayCount)));
                if (to.isEmpty()) continue;
                stopsByDay.get(d).remove(stop);
                stopsByDay.get(to.get()).add("morning".equals(stop.place().intentTime()) || arrivesAfterDaylight(stop, req, d)
                        ? 0 : stopsByDay.get(to.get()).size(), stop);
                notes.add((d + 1) + "일차 " + stop.place().name() + ": " + reason + " " + (to.get() + 1) + "일차로 옮김");
            }
        }
    }

    private static String unavailableVisit(DayBuilder.Stop stop, Request req, LocalDate startDate, int day) {
        LocalDate date = startDate.plusDays(day);
        if (closedOn(stop.place(), date, req.country())) return "휴무라";
        if (arrivesAfterDaylight(stop, req, day)) return "일몰 뒤 도착해";
        int earliest = day == 0 && req.arrival() != null ? minutes(req.arrival()) +
                (req.arrivalHub() == null ? ARRIVAL_LEAD : TripHubs.arrivalMinutes(req.arrivalHub(), req.country())) : 0;
        String hoursText = DayTiming.openingHoursOn(stop.place(), date);
        var hours = OpeningHoursText.rangesFor(hoursText, date.getDayOfWeek());
        if (earliest > 0 && !stop.meal() && hours != null) {
            Integer lastEntry = DayTiming.lastEntryOn(stop.place(), date);
            int dwell = DayBuilder.minutesOf(stop, STAY_FACTOR.getOrDefault(Objects.toString(req.input().pace(), "normal"), 1.0));
            boolean fits = hours.stream().anyMatch(r -> {
                int begin = Math.max(earliest, r[0]);
                return (lastEntry == null || begin <= lastEntry) && begin + dwell <= r[1];
            });
            if (!fits) return "도착 후 관람시간이 부족해";
        }
        if (!"morning".equals(stop.place().intentTime())) return null;
        if (earliest >= ScheduleTuning.LOCAL_NOON || hours != null && hours.stream().noneMatch(r ->
                Math.max(r[0], earliest) < Math.min(r[1], ScheduleTuning.LOCAL_NOON))) return "오전 방문 시간이 없어";
        return null;
    }

    private static boolean arrivesAfterDaylight(DayBuilder.Stop stop, Request req, int day) {
        if (day != 0 || req.arrival() == null || stop.evening() || stop.sunrise()
                || !DayTiming.requiresDaylight(stop.place())) return false;
        double[] at = coordsOf(stop.place());
        if (at == null) return false;
        Integer sunset = SolarClock.sunset(req.input().startDate(), at[0], at[1], req.country());
        int arrival = minutes(req.arrival()) + TripHubs.arrivalMinutes(req.arrivalHub(), req.country());
        return sunset != null && arrival >= sunset;
    }

    /**
     * 출발일 오전이 요구 장소 한 곳을 볼 시간도 안 되면 그 요구를 같은 도시의 낮이 가장 긴 다른 날로 옮긴다. 그대로 두면
     * 짓는 단계가 그날 끝 시각에 걸려 요구를 뺀다.
     *
     * @param lastLodging 출발 전날 밤 숙소. 없으면 허브까지 이동을 기본값으로 본다
     */
    private static void moveOffShortDepartureDay(List<List<DayBuilder.Stop>> stopsByDay, List<Destination> cityByDay,
                                                 PlaceCandidate lastLodging, PlaceCandidate hub, boolean drivesHome,
                                                 Request req, VectorEnrichedInput input, List<String> notes) {
        int dayCount = stopsByDay.size();
        if (dayCount < 2 || req.departure() == null) return;
        int last = dayCount - 1;
        TransportLeg toHub = drivesHome ? null : hubLeg(req, lastLodging, hub, cityByDay.get(dayCount - 1), false);
        int deadline = TripHubs.departureDeadline(req.departure(), hub, drivesHome, req.country());
        int leave = drivesHome ? deadline : TripHubs.latestLeave(deadline, toHub == null ? null : toHub.durationMin());
        int window = leave - minutes(DEFAULT_START);
        for (DayBuilder.Stop stop : List.copyOf(stopsByDay.get(last))) {
            if (!stop.protect() || stop.meal() || stop.reservation() != null) continue;
            if (stop.window() != null && stop.window().requiresDay(dayCount)) continue;
            if (window >= DayTiming.resolveVisitMinutes(stop.place()) + DEPARTURE_DAY_SLACK) continue;
            java.util.Optional<Integer> to = java.util.stream.IntStream.range(0, last).boxed()
                    .filter(o -> cityByDay.get(o) == cityByDay.get(last))
                    .filter(o -> daytimeMinutes(req, o, dayCount) > window)
                    .filter(o -> unavailableVisit(stop, req, input.startDate(), o) == null)
                    .max(Comparator.comparingInt((Integer o) -> daytimeMinutes(req, o, dayCount)).thenComparingInt(o -> o));
            if (to.isEmpty()) continue;
            stopsByDay.get(last).remove(stop);
            stopsByDay.get(to.get()).add(stop);
            notes.add(dayCount + "일차 " + stop.place().name() + ": 출발 전 시간이 모자라 " + (to.get() + 1) + "일차로 옮김");
        }
    }

    /**
     * 초안이 들를 지역에 하루도 두지 않았으면 그 지역과 가까운 도시의 날 하나를 그 지역 관광으로 바꾼다. 프롬프트로만
     * 맡기면 모델이 빠뜨린 지역이 일정에서 조용히 사라진다. 도시 안의 구역(스스키노)은 그날을 바꾸지 않고 한 곳을 더한다.
     */
    private void coverVisitAreas(Request req, List<List<DayBuilder.Stop>> stopsByDay,
                                 List<List<DayBuilder.Stop>> sparesByDay, List<double[]> anchors,
                                 List<Destination> cityByDay, Set<String> tripSights, MealLedger usedEateries,
                                 Registry registry, List<String> notes) {
        Set<Integer> taken = new HashSet<>();
        for (Destination visit : req.layout().visitAreas()) {
            TripConditions.Area area = areaOf(visit);
            if (!daysCovering(stopsByDay, area).isEmpty()) continue;
            double[] center = {area.lat(), area.lng()};
            boolean district = DraftRequestFactory.isDistrict(visit);
            Set<Integer> keep = new HashSet<>(taken);
            if (!district) keep.addAll(onlyDaysOfOtherAreas(stopsByDay, req.layout().visitAreas(), visit));
            Integer day = dayForArea(stopsByDay, cityByDay, nearestCity(req.cities(), center), keep, district);
            if (day == null) {
                notes.add("들를 지역 " + visit.nameKo() + ": 바꿀 수 있는 날이 없음");
                continue;
            }
            Set<String> seen = new HashSet<>(tripSights);
            List<DayBuilder.Stop> near = knownSightsNear(req, center, registry, req.exclusions(),
                    req.input().startDate().plusDays(day), req.country(), MIN_THIN_DAY_FILL_VALUE,
                    fillDirection(req.input(), List.of())).stream()
                    .filter(s -> area.kmTo(coordsOf(s.place())) <= area.radiusKm())
                    .filter(s -> registry.whyNotVisit(s.place(), seen) == null && seen.add(registry.canonical(s.place())))
                    .toList();
            int planned = district ? 1 : ScheduleTuning.sightsPerDay(req.input().pace())[0];
            List<DayBuilder.Stop> stops = stopsByDay.get(day);
            if (district) {
                usedEateries.on(day + 1, req.input().startDate().plusDays(day));
                DayBuilder.Stop stop = near.isEmpty() ? districtDinner(req, center, area, usedEateries, registry)
                        : new DayBuilder.Stop(near.get(0).place(), near.get(0).kind(), near.get(0).slot(), List.of());
                if (stop == null) {
                    notes.add("들를 구역 " + visit.nameKo() + ": 구역 안 관광지·식당을 찾지 못함");
                    continue;
                }
                if (stop.meal()) stops.removeIf(s -> s.meal() && "dinner".equals(s.slot()) && !s.protect());
                stops.add(stop);
                tripSights.add(registry.canonical(stop.place()));
                taken.add(day);
                notes.add((day + 1) + "일차에 들를 구역 " + visit.nameKo() + "의 " + stop.place().name() + " 더함");
                continue;
            }
            if (near.isEmpty()) {
                notes.add("들를 지역 " + visit.nameKo() + ": 근처 관광지를 찾지 못함");
                continue;
            }
            stops.removeIf(s -> !s.protect());
            near.stream().limit(planned).forEach(s -> {
                stops.add(s);
                tripSights.add(registry.canonical(s.place()));
            });
            sparesByDay.set(day, new ArrayList<>(near.stream().skip(planned).toList()));
            anchors.set(day, center);
            taken.add(day);
            notes.add((day + 1) + "일차를 들를 지역 " + visit.nameKo() + " 관광으로 바꿈");
        }
    }

    /** 구역 안에서 저녁을 먹을 식당. 관광지가 없는 번화가는 저녁 식당이 그 구역에 간 것이다. */
    private DayBuilder.Stop districtDinner(Request req, double[] center, TripConditions.Area area, MealLedger used,
                                           Registry registry) {
        PlaceCandidate pick = pickEatery("meal", "dinner", Dish.NONE, req.input(), req, center, req.exclusions(), used,
                        registry)
                .stream().filter(c -> area.kmTo(coordsOf(c)) <= area.radiusKm()).findFirst().orElse(null);
        if (pick == null) return null;
        used.add(pick);
        return new DayBuilder.Stop(pick, "meal", "dinner", List.of());
    }

    private static Set<Integer> daysCovering(List<List<DayBuilder.Stop>> stopsByDay, TripConditions.Area area) {
        return IntStream.range(0, stopsByDay.size()).filter(d -> stopsByDay.get(d).stream()
                .anyMatch(s -> area.kmTo(coordsOf(s.place())) <= area.radiusKm())).boxed().collect(Collectors.toSet());
    }

    /** 다른 들를 지역을 그날만 들르는 날. 그날을 바꾸면 이미 들른 지역이 일정에서 빠진다. */
    static Set<Integer> onlyDaysOfOtherAreas(List<List<DayBuilder.Stop>> stopsByDay, List<Destination> visits,
                                                    Destination except) {
        Set<Integer> out = new HashSet<>();
        for (Destination other : visits) {
            if (other.equals(except)) continue;
            Set<Integer> days = daysCovering(stopsByDay, areaOf(other));
            if (days.size() == 1) out.addAll(days);
        }
        return out;
    }

    /**
     * 그 도시에 배정된 날 가운데 장소가 가장 적은 날. 날을 통째로 바꾸면 여행자가 정한 장소가 있는 날은 고르지 않는다.
     * 첫날·마지막 날은 다른 날이 없을 때만 쓴다.
     */
    static Integer dayForArea(List<List<DayBuilder.Stop>> stopsByDay, List<Destination> cityByDay,
                                      Destination base, Set<Integer> taken, boolean adding) {
        int dayCount = stopsByDay.size();
        Comparator<Integer> order = Comparator.comparing((Integer d) -> d == 0 || d == dayCount - 1)
                .thenComparingInt(d -> stopsByDay.get(d).size());
        return IntStream.range(0, dayCount).boxed()
                .filter(d -> !taken.contains(d) && cityByDay.get(d) == base)
                .filter(d -> adding || stopsByDay.get(d).stream().noneMatch(DayBuilder.Stop::protect))
                .min(order).orElse(null);
    }

    /**
     * 일출·출발 전날 숙소 자리를 여행자가 묵기로 한 도시 안 어디에서도 지킬 수 없으면 그 조건을 버린다. 여행자가 정한
     * 숙박 도시가 코드가 고른 숙소 자리보다 앞선다.
     */
    static Map<Integer, LodgingNeed> withinPlannedCities(Map<Integer, LodgingNeed> needs,
                                                                 Map<Integer, Destination> plannedNights,
                                                                 List<String> notes) {
        if (plannedNights.isEmpty()) return needs;
        Map<Integer, LodgingNeed> out = new HashMap<>(needs);
        needs.forEach((night, need) -> {
            Destination planned = plannedNights.get(night);
            if (planned != null && !TripFeasibility.withinReach(need.center(), areaOf(planned), need.maxKm())) {
                out.remove(night);
                notes.add(night + "일차 밤: 묵기로 한 " + planned.nameKo() + "에 묵어 " + need.reason() + " 숙소 자리를 따르지 않음");
            }
        });
        return out;
    }

    /** 그 도시에 머무는 날의 이동 방법. 지역별로 말하지 않았으면 여행 전체의 방법이다. */
    private static String cityMode(Request req, Destination city) {
        return city == null ? req.input().transportPref() : modeNear(req, new double[]{city.lat(), city.lng()});
    }

    /** 그 좌표 둘레에서 다니는 방법. 차로 다니는 지역은 식당·관광지를 더 넓게 찾는다. */
    private static String modeNear(Request req, double[] at) {
        return req.layout().modeAt(at, req.input().transportPref());
    }

    /** 여행지 목록 도시를 검사·짓기 공용 지역으로. 반경이 없는 국내 도시는 도시 범위를 반경으로, 도시 안 구역은 구역 반경을 범위로 쓴다. */
    static TripConditions.Area areaOf(Destination d) {
        double range = DraftRequestFactory.isDistrict(d) ? d.radiusKm() : cityRangeKm(d, CITY_KM);
        return new TripConditions.Area(d.nameKo(), d.lat(), d.lng(), d.radiusKm() > 0 ? d.radiusKm() : range, range,
                d.name(), d.parent(), d.kind());
    }

    /** 출발일 시간 판단과 그날 짓기가 같은 식으로 허브 구간을 재야 출발 전 쓸 시간이 맞는다. */
    private static TransportLeg hubLeg(Request req, PlaceCandidate lastLodging, PlaceCandidate hub,
                                       Destination lastDayCity, boolean slow) {
        String mode = req.layout().modeAt(coordsOf(lastLodging), cityMode(req, lastDayCity));
        return DayBuilder.layoutLeg(req.layout(), lastLodging, hub, mode, slow);
    }

    /** 숙소에서 첫 장소까지 가는 한 구간만큼의 여유. */
    private static final int DEPARTURE_DAY_SLACK = 30;

    /** 관광 한 곳과 끼니 한 번이 들어가는 낮 시간. */
    private static final int MIN_MOVE_DAYTIME = 4 * 60;

    private static int daytimeMinutes(Request req, int dayIndex, int dayCount) {
        int start = dayIndex == 0 && req.arrival() != null ? minutes(req.arrival()) : minutes(DEFAULT_START);
        int end = dayIndex == dayCount - 1 && req.departure() != null
                ? TripHubs.latestLeave(TripHubs.departureDeadline(req.departure(), null, false, req.country()), null)
                : minutes(LODGING_BY);
        return end - start;
    }

    private static boolean closedOn(PlaceCandidate c, LocalDate date, String country) {
        if (DayTiming.unavailable(c, date, false) != null) return true;
        if (TripCalendar.museumsClosed(country, date) && DayBuilder.isMuseum(c)) return true;
        return OpeningHoursText.isClosedOnDay(DayTiming.openingHoursOn(c, date), date.getDayOfWeek());
    }

    /** 식사 없이 끝나는 출발일에는 숙소에서 기본값보다 조금 먼저 나서는 자가용 일정도 비교한다. */
    private static TripRoutes.Day earlierDriveForLunch(DayBuilder.Frame frame, DayBuilder.Built original,
                                                       List<DayBuilder.Stop> intended, StepData previousNight,
                                                       VectorEnrichedInput input) {
        if (!frame.endIsHub() || frame.startAt() == null || frame.firstLeg() != null
                || frame.startMin() != minutes(frame.slowWalk() ? SLOW_START : DEFAULT_START)
                || !"car".equals(frame.modeFrom(frame.startAt())) || DayBuilder.hasLunch(original)
                || intended.stream().noneMatch(DayBuilder::isLunch)) return null;
        Integer rested = earliestAfterRest(previousNight, input, frame);
        if (rested == null) return null;
        for (int shift : List.of(30, 60)) {
            int start = frame.startMin() - shift;
            if (start < rested) break;
            // 앞당긴 출발에는 기존 시각에 조회한 일반 구간을 쓸 수 없다. 마감 도착편은 그대로 유효하다.
            DayBuilder.Frame early = frame.withStart(start).withRoutes(Map.of(), frame.deadlineRoutes());
            DayBuilder.Built built = DayBuilder.build(early, intended);
            if (DayBuilder.hasLunch(built) && keepsProtectedStopsAndMeals(original, built) && reachesHub(early, built)) {
                return new TripRoutes.Day(early, built);
            }
        }
        return null;
    }

    private static boolean reachesHub(DayBuilder.Frame frame, DayBuilder.Built built) {
        if (built.steps().isEmpty()) return false;
        StepData last = built.steps().getLast();
        Integer at = ScheduleTimes.toMinutesOrNull(last.startTime());
        return at != null && last.place() != null && Objects.equals(frame.endAt().placeId(), last.place().placeId())
                && TripHubs.arrivalDelay(at, frame.hubDeadline(), last.transportationDuration(), last.transportationRoute()) <= 0;
    }

    private static Integer earliestAfterRest(StepData previousNight, VectorEnrichedInput input, DayBuilder.Frame frame) {
        Integer end = ScheduleTimes.toMinutesOrNull(previousNight.endTime());
        if (end == null) return null;
        int rest = input.companionType() == CompanionType.FAMILY || frame.slowWalk() ? 9 * 60 : 8 * 60;
        return Math.max(6 * 60 + 30, end + rest - 24 * 60);
    }

    private static TripRoutes.Day earlierGatewayDay(DayBuilder.Frame frame, DayBuilder.Built original,
                                                        List<DayBuilder.Stop> intended, StepData previousNight,
                                                        VectorEnrichedInput input, TripRoutes.Session routes) {
        Integer leave = earliestAfterRest(previousNight, input, frame);
        if (!routes.enabled() || leave == null) return null;
        if (frame.startMin() - leave < 30) return null;
        for (DayBuilder.Drop drop : original.missed().stream().limit(2).toList()) {
            DayBuilder.Stop stop = drop.stop();
            if (stop.evening() || stop.reservation() != null || drop.cause() == MissCause.CLOSED) continue;
            String key = DayBuilder.hopKey(frame.startAt(), stop.place());
            if (key == null) continue;
            TransportLeg leg = routes.gatewayRoute(frame.dayNumber(), frame.date(), frame.startAt(), stop.place(),
                    leave, frame.firstLeg(), frame.modeFrom(frame.startAt()));
            if (!verifiedGatewayLeg(leg, frame.date())) continue;
            // 출발 시각을 당겼으므로 이전 시각의 경로를 함께 넘기면 환승 시각이 섞일 수 있다.
            DayBuilder.Frame early = frame.withStart(leave).withRoutes(Map.of(key, leg), frame.deadlineRoutes());
            DayBuilder.Built built = DayBuilder.build(early, intended);
            Set<Long> kept = built.placed().stream().map(PlaceCandidate::placeId).collect(Collectors.toSet());
            if (!kept.contains(stop.place().placeId()) || !keepsProtectedStopsAndMeals(original, built)
                    || !verifiedFirstHop(built, frame.date())) continue;
            return new TripRoutes.Day(early, built);
        }
        return null;
    }

    private static boolean keepsProtectedStopsAndMeals(DayBuilder.Built before, DayBuilder.Built after) {
        Set<Long> kept = after.placed().stream().map(PlaceCandidate::placeId).collect(Collectors.toSet());
        return before.stops().stream().filter(s -> s.protect() || s.place().userSelected() || s.meal())
                .allMatch(s -> kept.contains(s.place().placeId()));
    }

    private static boolean verifiedFirstHop(DayBuilder.Built built, LocalDate date) {
        return !built.hops().isEmpty() && verifiedGatewayLeg(built.hops().getFirst().leg(), date);
    }

    private static boolean verifiedGatewayLeg(TransportLeg leg, LocalDate date) {
        if (leg == null || leg.unreachable() || leg.route() == null) return false;
        var route = leg.route();
        if (!"FOUND".equals(route.status()) || route.estimated() || route.departAt() == null
                || !route.departAt().startsWith(date + "T") || route.arriveAt() == null
                || !route.arriveAt().startsWith(date + "T")) return false;
        if (TripRoutes.travelMode(leg.mode()) != TravelMode.TRANSIT) return true;
        return switch (java.util.Objects.toString(route.basis(), "")) {
            case "GTFS_SCHEDULE", "OFFICIAL_SCHEDULE", "REALTIME" -> true;
            default -> false;
        };
    }

    /** 자정을 넘어 도착할 첫날 숙소는 공항 근처에서 쉬고 다음 날 이동할 수 있는지 본다. */
    private TransportLeg stayNearLateArrival(Request req, PlaceCandidate airport, Map<Integer, PlaceCandidate> lodging,
                                             Registry registry, TripRoutes.Session routes, List<String> notes) {
        PlaceCandidate original = lodging.get(1);
        if (req.arrival() == null || airport == null || original == null || !TripHubs.isAirport(airport)
                || req.bookedLodging() != null || original.userSelected() || req.layout().nights().containsKey(1)
                || req.lodgingNeeds().containsKey(1)
                || req.reservations().stream().anyMatch(r -> req.input().startDate().equals(r.spec().date()))) return null;
        double[] at = coordsOf(airport);
        if (at == null) return null;
        String mode = req.input().transportPref();
        TransportLeg direct = DayBuilder.layoutLeg(req.layout(), airport, original, mode, false);
        int ready = minutes(req.arrival()) + TripHubs.arrivalMinutes(airport, req.country());
        if (direct != null && ready + direct.durationMin() + DayBuilder.LODGING_MINUTES
                <= ScheduleTuning.END_OF_DAY_MINUTES) return null;
        TransportLeg confirmed = direct == null ? null
                : routes.gatewayRoute(1, req.input().startDate(), airport, original, ready, direct, mode);
        if (verifiedGatewayLeg(confirmed, req.input().startDate())
                && ready + confirmed.durationMin() + DayBuilder.LODGING_MINUTES <= ScheduleTuning.END_OF_DAY_MINUTES) {
            return null;
        }
        CompanionType companion = req.input().companionType();
        var nearby = candidateSupplement.lodgingNearGateway(req.country(), at, GATEWAY_LODGING_RADIUS_KM);
        for (PlaceCandidate candidate : registry.withClosures(nearby)) {
            if (DayTiming.unavailable(candidate, req.input().startDate(), false) != null) continue;
            if (kmTo(candidate, at) > GATEWAY_LODGING_RADIUS_KM) continue;
            if (!lodgingAllowed(candidate, companion, req.exclusions(), false)) continue;
            TransportLeg local = DayBuilder.layoutLeg(req.layout(), airport, candidate, mode, false);
            TransportLeg onward = DayBuilder.legOf(coordsOf(candidate), coordsOf(original), true, mode, false);
            if (local == null || onward == null
                    || ready + local.durationMin() + DayBuilder.LODGING_MINUTES > ScheduleTuning.END_OF_DAY_MINUTES) continue;
            lodging.put(1, registry.add(candidate));
            notes.add(ARRIVAL_STAY_NOTICE + " 원래 여행지 숙소에 자정 전에 닿는 이동을 확인하지 못했어요. "
                    + candidate.displayName() + "의 늦은 체크인과 공항에서 가는 교통편을 확인해 주세요.");
            return onward;
        }
        return null;
    }

    private static Map<Integer, VisitReservation> applyReservations(Request req, Registry registry,
            List<List<DayBuilder.Stop>> stops, List<List<DayBuilder.Stop>> spares,
            Map<Integer, PlaceCandidate> lodging, int dayCount) {
        Map<Integer, VisitReservation> checkIns = new HashMap<>();
        for (Reservation reservation : req.reservations()) {
            VisitReservation spec = reservation.spec();
            PlaceCandidate place = reservation.place();
            if (place == null || !spec.isValidTimeWindow()) continue;
            long offset = java.time.temporal.ChronoUnit.DAYS.between(req.input().startDate(), spec.date());
            if (offset < 0 || offset >= dayCount) continue;
            int day = (int) offset + 1;
            place = registry.add(place);
            if (DayTiming.unavailable(place, spec.date(), true) != null) continue;
            CandidatePolicy.Role role = CandidatePolicy.roleOf(place);
            if (role == CandidatePolicy.Role.LODGING) {
                if (day < dayCount && !checkIns.containsKey(day)) {
                    PlaceCandidate hotel = registry.add(place);
                    lodging.put(day, hotel);
                    checkIns.put(day, spec);
                    if (spec.earliestStart().getHour() < 18) {
                        stops.get(day - 1).add(new DayBuilder.Stop(hotel, "checkIn", "afternoon",
                                List.of(), true, null, null, spec));
                    }
                }
                continue;
            }
            if (role == CandidatePolicy.Role.TRANSIT || role == CandidatePolicy.Role.NOT_VISITABLE) continue;
            // 예약이 같은 날의 방문을 대체해도 사용자가 정한 체류와 종료 조건은 남긴다.
            var matching = stops.get(day - 1).stream().filter(s -> spec.placeId().equals(s.place().placeId())
                    && s.reservation() == null && s.window() != null && s.window().permitsDay(day)).findFirst();
            for (int index = 0; index < stops.size(); index++) {
                int visitDay = index + 1;
                stops.get(index).removeIf(s -> spec.placeId().equals(s.place().placeId()) && s.reservation() == null
                        && (visitDay == day || s.window() == null || !s.window().requiresDay(visitDay)));
            }
            spares.forEach(list -> list.removeIf(s -> spec.placeId().equals(s.place().placeId())));
            boolean meal = role == CandidatePolicy.Role.MEAL;
            int hour = spec.earliestStart().getHour();
            String slot = meal && hour >= 16 ? "dinner" : meal ? "lunch"
                    : hour < 12 ? "morning" : hour < 17 ? "afternoon" : "evening";
            stops.get(day - 1).add(new DayBuilder.Stop(registry.add(place), meal ? "meal" : "sight", slot,
                    List.of(), true, null, matching.map(DayBuilder.Stop::durationLimit).orElse(null), spec,
                    matching.map(DayBuilder.Stop::requestedMinutes).orElse(null),
                    matching.map(DayBuilder.Stop::window).orElse(null)));
        }
        return checkIns;
    }

    private static void dropDuplicateMeals(List<DayBuilder.Stop> stops) {
        Set<String> asked = new HashSet<>();
        for (DayBuilder.Stop s : stops) if (s.meal() && s.protect()) asked.add(s.slot());
        Set<String> seen = new HashSet<>();
        stops.removeIf(s -> s.meal() && (asked.contains(s.slot()) && !s.protect() || !seen.add(s.slot())));
    }

    static List<DraftPlan.Item> mealSlots(DraftPlan.Day day, Map<String, DraftPlan.Want> wants) {
        if (day == null || day.items() == null) return List.of();
        var timedItems = day.items().stream().map(i -> timed(i, wants.get(i.want()))).toList();
        // 서로 다른 요청 음식을 아침과 점심에 배치한 초안은 두 요청을 하나의 점심으로 접지 않는다.
        var lunchWants = timedItems.stream().filter(i -> "lunch".equals(i.slot()) && isFoodWant(wants.get(i.want())))
                .map(DraftPlan.Item::want).collect(java.util.stream.Collectors.toSet());
        return timedItems.stream().map(i -> "morning".equals(i.slot()) && "meal".equals(i.kind())
                && ("아침".equals(WantMatcher.genericMeal(i.name(), null))
                || isFoodWant(wants.get(i.want())) && ("breakfast".equals(wants.get(i.want()).time())
                || lunchWants.stream().anyMatch(w -> !w.equals(i.want()))))
                ? i : mealSlot(i)).toList();
    }

    /** 끼니는 점심·저녁 칸에만 둔다. 아침 칸 식사는 숙소 아침이 아니라 점심 바로 앞의 두 번째 식사가 된다. */
    private static DraftPlan.Item mealSlot(DraftPlan.Item item) {
        if (!"meal".equals(item.kind()) || "lunch".equals(item.slot()) || "dinner".equals(item.slot())) return item;
        String slot = "evening".equals(item.slot()) ? "dinner" : "lunch";
        return new DraftPlan.Item(slot, item.kind(), item.name(), item.area(), item.placeNamed(), item.want(),
                item.experience(), item.reason(), item.localNames());
    }

    /** 이름이 밤 일정을 가리키면 저녁 칸으로 옮긴다. 야간 공연·야시장·야경을 낮에 넣으면 볼 것이 없다. */
    private static String slotOf(DraftPlan.Item item, PlaceCandidate place) {
        if (isEatery(item)) return item.slot();
        if (eveningWant(item)) return "evening";
        if (NIGHT_WORDS.matcher(Objects.toString(item.name(), "")).find()
                || NIGHT_WORDS.matcher(Objects.toString(place.displayName(), "")).find()) return "evening";
        // 해변·공원 같은 낮 야외를 저녁 칸에 두면 해 진 뒤 어둠 속에 머문다. 해 지기 전 오후로 당긴다.
        if ("evening".equals(item.slot()) && NATURE_OUTDOOR.matcher(Objects.toString(place.category(), "")).find()) {
            return "afternoon";
        }
        // 저녁에 닫는 실내(상점·박물관)를 저녁 칸에 두면 해 진 뒤로 밀려 어느 날에도 들어가지 못한다.
        if ("evening".equals(item.slot()) && !"night".equals(item.kind()) && DayBuilder.closedInEvening(place)) {
            return "afternoon";
        }
        return item.slot();
    }

    private static String kindOf(DraftPlan.Item item, PlaceCandidate place) {
        if (isEatery(item)) {
            return CandidatePolicy.roleOf(place) == CandidatePolicy.Role.CAFE ? "cafe" : item.kind();
        }
        if (eveningWant(item)) return "night";
        if ("sunrise".equals(item.kind()) || isSunrise(item.name())) return "sunrise";
        if ("evening".equals(slotOf(item, place)) && !"market".equals(item.kind())
                && (!NATURE_OUTDOOR.matcher(Objects.toString(place.category(), "")).find()
                || NIGHT_WORDS.matcher(Objects.toString(item.name(), "")).find())) return "night";
        if ("night".equals(item.kind()) && NATURE_OUTDOOR.matcher(Objects.toString(place.category(), "")).find()
                && !NIGHT_WORDS.matcher(Objects.toString(item.name(), "")).find()) return "sight";
        return item.kind();
    }

    /** 사용자가 저녁에 하겠다고 한 요구는 산·공원으로 연결돼도 야경 의도라 오후로 당기지 않는다. */
    private static boolean eveningWant(DraftPlan.Item item) {
        return item.want() != null && "night".equals(item.kind());
    }

    /** "성산일출봉"처럼 이름에 든 '일출'은 일출 일정이 아니다. */
    private static boolean isSunrise(String name) {
        return Objects.toString(name, "").replace("일출봉", "").contains("일출");
    }

    private static boolean isEatery(DraftPlan.Item item) {
        return "meal".equals(item.kind()) || "cafe".equals(item.kind());
    }

    /**
     * 요청에 적힌 허브가 그날 도시의 허브인지. 입력 보강이 문장에서 허브를 추측하기도 해, 다른 도시 공항에서 첫날을 시작하는
     * 일정이 된다.
     */
    static boolean servesCity(PlaceCandidate hub, Destination city, List<Destination> cities) {
        double[] at = hub == null ? null : coordsOf(hub);
        if (at == null || city == null) return false;
        if (nearestCity(cities, at) == city) return true;
        return TripHubs.isAirport(hub) && "KR".equals(city.country())
                && hub.region() != null && com.shg.trip.shgtrip.domain.place.destination.DomesticCities.isIsland(hub.region())
                && cities.stream().anyMatch(d -> d.name().equals(hub.region()) && areaOf(d).covers(new double[]{city.lat(), city.lng()}));
    }

    /** 차로 온 국내 여행은 마지막 장소에서 바로 떠난다. 해외와 섬은 렌터카를 공항에 돌려주고 비행기를 탄다. */
    private boolean drivesHome(VectorEnrichedInput input, Destination lastCity) {
        return "car".equals(input.transportPref()) && lastCity != null && !hubs.flies(lastCity);
    }

    private PlaceCandidate hubOf(Destination city, VectorEnrichedInput input, Registry registry) {
        if (city == null) return null;
        Place hub = hubs.mainHub(city, input.regions());
        return hub == null ? null : registry.add(hub);
    }

    /** 초안이 그날 권역에 적은 도시. 여러 도시 여행에서만 뜻이 있다. */
    private static Destination cityNamed(List<Destination> cities, DraftPlan.Day day) {
        return day == null ? null : cityNamed(cities, day.area());
    }

    private static Destination cityNamed(List<Destination> cities, String area) {
        if (cities.size() < 2 || area == null) return null;
        Destination exact = namedDistrict(cities, area);
        if (exact != null) return exact;
        String words = " " + area.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}\\p{M}]+", " ") + " ";
        return cities.stream().filter(c -> c.nameKo() != null && !c.nameKo().isBlank() && area.contains(c.nameKo())
                || c.name() != null && words.contains(" " + c.name().toLowerCase(Locale.ROOT) + " "))
                .findFirst().orElse(null);
    }

    static Destination namedDistrict(Collection<Destination> areas, String area) {
        String key = PlaceNames.exactKey(area);
        if (key.isEmpty()) return null;
        Destination match = null;
        for (Destination d : areas) {
            if (!key.equals(PlaceNames.exactKey(d.name())) && !key.equals(PlaceNames.exactKey(d.nameKo()))
                    && d.aliases().stream().noneMatch(alias -> key.equals(PlaceNames.exactKey(alias)))) continue;
            if (match != null) return null;
            match = d;
        }
        return match;
    }

    /** 여러 도시 여행에서 초안이 칸에 적은 구역의 좌표. 도시 이름이면 그 도시 중심, 동네 이름이면 그 동네다. */
    private double[] areaPoint(String area, Request req, double[] previous) {
        if (req.cities().size() < 2 || area == null) return null;
        Destination named = cityNamed(req.cities(), area);
        if (named == null && previous != null) {
            // 같은 이름의 동네·시장·구시가지는 여러 도시에 있다. 명시한 이동 목적지나 여행자가 지정한 권역만
            // 식사를 위해 도시를 건너갈 근거가 된다. 일반 장소 검색 결과를 이런 지시로 해석하지 않는다.
            Destination district = namedDistrict(req.layout().areas().keySet(), area);
            return district == null ? previous : new double[]{district.lat(), district.lng()};
        }
        double[] at = areaAnchor(area, req);
        // 도시 이름을 뗀 동네 이름("한옥마을")은 다른 도시의 같은 이름으로 연결될 수 있어 적힌 도시 안일 때만 쓴다.
        if (named == null) return at;
        return at != null && nearestCity(req.cities(), at) == named ? at : new double[]{named.lat(), named.lng()};
    }

    /**
     * 끼니를 찾을 지점. 끼니 칸이 앞 장소와 다른 여행 도시의 구역을 적었으면 그 구역이다. 도시를 옮기는 날 앞 장소 근처에서
     * 찾으면 옛 도시에서 저녁을 먹고 밤에야 새 도시로 옮긴다.
     */
    static double[] mealNear(List<Destination> cities, double[] areaPoint, double[] near) {
        if (near == null) return areaPoint;
        if (areaPoint == null || nearestCity(cities, near) == nearestCity(cities, areaPoint)) {
            return near;
        }
        return areaPoint;
    }

    private static Destination nearestCity(List<Destination> cities, double[] at) {
        return cities.stream().min(Comparator.comparingDouble(c ->
                GeoUtils.haversine(at, new double[]{c.lat(), c.lng()}))).orElse(null);
    }

    static TripCities.City city(Destination d) {
        return new TripCities.City(d.name(), d.nameKo(), d.country(), d.lat(), d.lng());
    }

    /** 이름으로 적은 항목을 잇는다. 요청한 음식은 이름이 아니라 메뉴로 찾으므로 건너뛴다. */
    private Map<DraftPlan.Item, PlaceCandidate> resolveNamed(List<DraftPlan.Item> items,
                                                              Map<String, DraftPlan.Want> wants,
                                                              VectorEnrichedInput input, Request req, double[] anchor,
                                                              Registry registry, List<String> notes, int day) {
        Map<DraftPlan.Item, PlaceCandidate> out = new LinkedHashMap<>();
        for (DraftPlan.Item item : items) {
            if (item.want() != null && req.visitChoices().containsKey(item.want())) continue;
            PlaceCandidate pin = item.want() == null ? null : req.pinned().get(item.want());
            if (pin != null) {
                out.put(item, registry.add(pin));
                continue;
            }
            if (!isPlaceKind(item) && !item.placeNamed() || isFoodWant(wants.get(item.want()))) continue;
            DraftPlan.Want want = wants.get(item.want());
            List<String> locals = new ArrayList<>(item.localNames());
            if (want != null) want.localNames().stream().filter(l -> !locals.contains(l)).forEach(locals::add);
            DraftPlaceResolver.Resolution r = resolver.resolveNamed(item.name(), locals, item.kind(),
                    input.regions(), req.cityNames(), anchor);
            for (String other : want == null ? List.<String>of() : wantNames(want)) {
                if (other.equals(item.name())) continue;
                if (r.place() == null) {
                    r = resolver.resolveNamed(other, locals, item.kind(), input.regions(), req.cityNames(), anchor);
                    continue;
                }
                if (r.match() != PlaceNames.Match.FUZZY || !"sight".equals(item.kind())) break;
                // 동네 이름 일부가 같은 가게보다, 초안이 요청에 명시한 정확한 관광지 이름을 우선한다.
                if (want.satisfy() == null || !want.satisfy().contains(other) || !expandsPlaceName(item.name(), other)) continue;
                var precise = resolver.resolveNamed(other, List.of(), item.kind(), input.regions(), req.cityNames(), anchor);
                if (precise.match() == PlaceNames.Match.EXACT || precise.match() == PlaceNames.Match.ALIAS) {
                    var role = CandidatePolicy.roleOf(SavedItineraryFacts.candidateOf(precise.place()));
                    if (role == CandidatePolicy.Role.SIGHT || role == CandidatePolicy.Role.ACTIVITY) r = precise;
                }
            }
            if (r.place() != null && namesOnlyArea(r, item, req)) {
                notes.add(day + "일차 '" + item.name() + "': 지역 이름뿐인 장소 '" + r.place().getName() + "'에는 잇지 않음");
            } else if (r.place() != null) {
                noteLooseLink(item.name(), DraftPlaceResolver.shownName(r.place()), req, notes, day);
                out.put(item, registry.add(r.place()));
            }
        }
        return out;
    }

    private static List<String> wantNames(DraftPlan.Want want) {
        List<String> out = new ArrayList<>();
        if (want.place() != null) out.add(want.place());
        if (want.satisfy() != null) out.addAll(want.satisfy());
        if (want.text() != null) out.add(want.text());
        return out.stream().filter(n -> n != null && !n.isBlank()).distinct().toList();
    }

    private static boolean expandsPlaceName(String name, String candidate) {
        String key = PlaceNames.exactKey(name);
        String other = PlaceNames.exactKey(candidate);
        return key.length() >= 2 && other.length() > key.length() && other.startsWith(key);
    }

    private PlaceCandidate resolveOne(DraftPlan.Item item, VectorEnrichedInput input, Request req, double[] anchor,
                                      Registry registry, List<String> notes, int day) {
        if (!isPlaceKind(item) && !item.placeNamed()) return null;
        DraftPlaceResolver.Resolution r = resolver.resolveNamed(item.name(), item.localNames(), item.kind(),
                input.regions(), req.cityNames(), anchor);
        if (r.place() == null || namesOnlyArea(r, item, req)) {
            log.debug("초안 이름 미연결 day={} {} ({})", day, item.name(), r.status());
            return null;
        }
        noteLooseLink(item.name(), DraftPlaceResolver.shownName(r.place()), req, notes, day);
        return registry.add(r.place());
    }

    /**
     * 연결된 장소 이름이 여행 도시·말한 지역 이름 그 자체이고 초안 이름은 그보다 구체적인지. "오타루 덴구야마 로프웨이"를
     * "오타루"라는 이름의 지점에 이으면 그 지역 어딘가의 엉뚱한 좌표로 간다.
     */
    private static boolean namesOnlyArea(DraftPlaceResolver.Resolution hit, DraftPlan.Item item, Request req) {
        Place place = hit.place();
        String asked = item.name();
        if (hit.match() == PlaceNames.Match.FUZZY && lacksFacilityName(asked, item.area(), place)) return true;
        Set<String> areas = new HashSet<>();
        req.cityNames().forEach(n -> areas.add(PlaceNames.exactKey(n)));
        if (req.input().regions() != null) req.input().regions().forEach(n -> areas.add(PlaceNames.exactKey(n)));
        req.layout().areas().keySet().forEach(d -> {
            areas.add(PlaceNames.exactKey(d.name()));
            areas.add(PlaceNames.exactKey(d.nameKo()));
        });
        areas.remove("");
        String askedKey = PlaceNames.exactKey(asked);
        return java.util.stream.Stream.of(place.getName(), place.getNameKo()).map(PlaceNames::exactKey)
                .anyMatch(k -> areas.contains(k) && askedKey.length() > k.length());
    }

    /** 명시한 동네와 업종만 같은 이웃 시설. 정확한 원천 별칭으로 찾은 경우에는 호출하지 않는다. */
    static boolean lacksFacilityName(String asked, String area, Place place) {
        String district = PlaceNames.exactKey(area);
        String full = PlaceNames.exactKey(asked);
        if (district.isEmpty() || !full.startsWith(district)) return false;
        String[] words = asked.strip().split("\\s+");
        if (words.length < 3 || !district.equals(PlaceNames.exactKey(words[0]))) return false;
        String type = PlaceNames.exactKey(words[words.length - 1]);
        if (!LocalNameCheck.isGenericWord(type) || full.length() <= district.length() + type.length()) return false;
        return java.util.stream.Stream.of(place.getName(), place.getNameKo()).map(PlaceNames::exactKey)
                .anyMatch(n -> n.equals(district + type));
    }

    /** 초안 이름과 연결된 장소 이름이 다르면 수정 단계가 정식 이름으로 다시 쓰거나 다른 장소로 바꾸게 알린다. */
    private static void noteLooseLink(String asked, String linked, Request req, List<String> notes, int day) {
        String a = DraftPlaceResolver.queryKey(asked, req.cityNames());
        String b = DraftPlaceResolver.queryKey(linked, req.cityNames());
        String bare = PlaceNames.bareKey(linked);
        if (a.equals(b) || a.equals(bare) || bare.startsWith(a) && bare.length() - a.length() <= 2) return;
        notes.add(day + "일차 '" + asked + "'을(를) '" + linked + "'(으)로 연결함");
    }

    /**
     * 음식 종류에 맞는 식당을 근처에서 고른다. 이름에 음식 이름이 든 식당을 먼저 찾고, 없으면 근처 식당 가운데 음식 종류가
     * 맞는 곳, 그다음 이름난 곳이다. 같은 식당은 다시 쓰지 않고, 다른 도시 이름을 단 식당(경주의 "제주흑돼지")은 뺀다.
     * 요청한 음식이면 그 음식을 내는 것이 이름·메뉴로 확인된 식당만 쓴다.
     *
     * @param slot 끼니 칸(lunch·dinner). 그 시간에 닫는다고 적힌 식당은 뒤로 미룬다. 모르면 null
     */
    private List<PlaceCandidate> pickEatery(String kind, String slot, Dish dish, VectorEnrichedInput input,
                                            Request req, double[] near, TripExclusions exclusions, MealLedger used,
                                            Registry registry) {
        return pickEatery(kind, slot, dish, input, req, near, exclusions, used, registry, null, null);
    }

    private List<PlaceCandidate> pickEatery(String kind, String slot, Dish dish, VectorEnrichedInput input,
                                            Request req, double[] near, TripExclusions exclusions, MealLedger used,
                                            Registry registry, PlaceCandidate previous, PlaceCandidate next) {
        if (near == null) return List.of();
        double radius = switch (Objects.toString(modeNear(req, near), "any")) {
            case "walk" -> WALK_SEARCH_KM;
            case "car" -> CAR_SEARCH_KM;
            default -> TRANSIT_SEARCH_KM;
        };
        boolean cafe = "cafe".equals(kind);
        List<String> regions = mealRegions(input.regions(), input.country(), near, radius, used.visits());
        List<PlaceCandidate> dishPool = new ArrayList<>();
        if (!cafe) {
            double maxDishKm = dishRadius(dish, radius, MAX_MEAL_WIDEN);
            String cuisine = dish.required() ? WantMatcher.cuisineCategory(dish.text()) : null;
            if (cuisine != null) {
                resolver.findMealsByCuisine(cuisine, input.country(), regions, near, maxDishKm)
                        .forEach(p -> dishPool.add(PlaceCandidates.of(p, 0)));
            } else {
                for (String token : dishWords(dish.text(), dish.aliases())) {
                    resolver.findMealsByDish(token, regions, near, maxDishKm)
                            .forEach(p -> dishPool.add(PlaceCandidates.of(p, 0)));
                }
            }
        }
        for (String name : dish.named()) {
            DraftPlaceResolver.Resolution r = resolver.resolve(name, "meal", regions, req.cityNames(), near);
            if (r.place() != null) dishPool.add(PlaceCandidates.of(r.place(), 0));
            else if (dish.required()) {
                resolver.findMealsByDish(name, regions, near, dishRadius(dish, radius, MAX_MEAL_WIDEN))
                        .forEach(p -> dishPool.add(PlaceCandidates.of(p, 0)));
            }
        }
        // 산사·호수처럼 식당이 드문 곳에서 끝난 칸은 넓혀 찾는다. 못 찾으면 끼니가 빠진 하루가 된다.
        for (int widen = 1; widen <= MAX_MEAL_WIDEN; widen *= 2) {
            List<PlaceCandidate> picks = pickEateryWithin(cafe, slot, dish, dishPool, regions, input, req, near,
                    radius * widen, widen, exclusions, used, registry, previous, next);
            if (!picks.isEmpty()) return picks;
        }
        return List.of();
    }

    /** 근교의 행정 경계 밖에 숙소가 있어도, 서로 다른 당일 방문지 두 곳이 뒷받침하는 권역에서 식당을 찾는다. */
    static List<String> mealRegions(List<String> regions, String country, double[] near, double radius,
                                    List<PlaceCandidate> visits) {
        if (regions == null || regions.isEmpty() || country == null || visits.isEmpty()) return regions;
        Map<String, Long> firstVisit = new HashMap<>();
        Set<String> extra = new TreeSet<>();
        for (PlaceCandidate place : visits) {
            String region = place.region();
            if (region == null || region.isBlank() || regions.contains(region) || place.placeId() == null
                    || !country.equalsIgnoreCase(place.country()) || kmTo(place, near) > radius) continue;
            Long first = firstVisit.putIfAbsent(region, place.placeId());
            if (first != null && !first.equals(place.placeId())) extra.add(region);
        }
        if (extra.isEmpty()) return regions;
        List<String> result = new ArrayList<>(regions);
        result.addAll(extra);
        return List.copyOf(result);
    }

    static final String INSIDE_MEAL_NOTICE = "시설 내부 식사 확인 필요 · ";

    private List<PlaceCandidate> insideMeals(PlaceCandidate venue, boolean visitingVenue, DraftPlan.Item item,
                                             Request req, MealLedger used, Registry registry) {
        List<PlaceCandidate> children = resolver.diningInside(venue.placeId(), visitingVenue).stream()
                .map(p -> PlaceCandidates.of(p, 0)).toList();
        return registry.withClosures(children).stream().filter(PlaceCandidate::mealEligible)
                .filter(c -> !used.contains(c.placeId()) && req.exclusions().violatedBy(c) == null)
                .filter(c -> coordsOf(c) != null && !closedOn(c, used.date, req.country())
                        && !closedAtSlot(c, item.slot(), used.date))
                .sorted(Comparator.comparingDouble(c -> DayBuilder.distanceKm(venue, c)))
                .limit(3).map(registry::add).toList();
    }

    private static double dishRadius(Dish dish, double radius, int widen) {
        return dish.wanted() ? WANTED_DISH_KM * widen : radius * DISH_RADIUS_FACTOR;
    }

    /** @param dishPool 이름·메뉴로 찾은 그 음식 식당 */
    private List<PlaceCandidate> pickEateryWithin(boolean cafe, String slot, Dish dish, List<PlaceCandidate> dishPool,
                                                  List<String> regions, VectorEnrichedInput input, Request req, double[] near, double radius,
                                                  int widen, TripExclusions exclusions, MealLedger used,
                                                  Registry registry, PlaceCandidate previous, PlaceCandidate next) {
        List<String> tokens = dishWords(dish.text(), dish.aliases());
        // 요청한 음식은 동선에서 조금 멀어도 찾아간다.
        double maxDishKm = dishRadius(dish, radius, widen);
        List<PlaceCandidate> pool = new ArrayList<>(dishPool.stream().filter(c -> kmTo(c, near) <= maxDishKm).toList());
        SearchRole role = cafe ? SearchRole.CAFE : SearchRole.RESTAURANT;
        Predicate<PlaceCandidate> likeDish = cafe ? c -> matchesDish(c, tokens) : dishRanking(dish, tokens, pool, near);
        List<PlaceCandidate> nearby = Objects.equals(regions, input.regions())
                ? registry.around(role, near, radius, SEARCH_LIMIT)
                : registry.near.search(role, near, radius, SEARCH_LIMIT, 1, regions);
        pool.addAll(candidateSupplement.enrichFromDb(nearby, registry.details));
        // 아직 벡터가 없는 정규 식당도 기존 분류로 찾아본다. 반복 메뉴만 남으면 그 후보보다 멀리 가지 않는다.
        boolean foodTour = ExplicitWishScope.foodTour(input.description());
        // 도시 전체에 식당이 충분해도 오전 방문지에서 점심 시간 안에 갈 식당이 없을 수 있다.
        if (widen == 1 && !cafe && "lunch".equals(slot) && !dish.wanted() && !foodTour
                && coordsOf(previous) != null && previous.region() != null && regions != null
                && regions.contains(previous.region()) && input.country() != null && input.country().equals(previous.country())
                && (input.restrictions() == null || input.restrictions().isEmpty())) {
            double[] origin = coordsOf(previous);
            double localKm = Math.min(radius, WALK_SEARCH_KM);
            if (pool.stream().noneMatch(c -> !used.contains(c.placeId()) && kmTo(c, origin) <= localKm
                    && !closedAtSlot(c, slot, used.date)) && used.lookedUpLunch.add(used.day)) {
                resolver.nearbyLunch(input.country(), previous.region(), origin, localKm).stream()
                        .map(p -> PlaceCandidates.of(p, 0)).filter(c -> kmTo(c, origin) <= localKm)
                        .forEach(pool::add);
            }
        }
        boolean onRoute = !foodTour && !cafe && !dish.required() && coordsOf(previous) != null && coordsOf(next) != null;
        if (onRoute && !dish.wanted() && (input.restrictions() == null || input.restrictions().isEmpty())) {
            double within = used.recoveryRadius(pool, near, radius, widen);
            boolean replacingRepeat = !pool.isEmpty();
            if (within > 0) resolver.findMealsByCuisine("restaurant", input.country(), regions, near, within).stream()
                    .map(p -> PlaceCandidates.of(p, 0))
                    .filter(c -> kmTo(c, near) <= within)
                    .filter(c -> !replacingRepeat || CandidatePolicy.cuisineOf(c) != null)
                    .filter(c -> req.conditions() == null || req.conditions().wants().stream()
                            .noneMatch(w -> w.required() && WantMatcher.matches(w, c)))
                    .forEach(pool::add);
        }
        Map<Long, PlaceCandidate> unique = new LinkedHashMap<>();
        pool.forEach(c -> unique.putIfAbsent(c.placeId(), c));
        Map<Long, Integer> travel = new HashMap<>();
        boolean slow = onRoute && prefersShortWalks(req);
        List<PlaceCandidate> ranked = registry.withClosures(unique.values()).stream()
                .filter(c -> dish.regional() == null || dish.regional().eligible(c))
                .filter(c -> c.placeId() != null && !used.contains(c.placeId()))
                // 요청한 음식은 쉬는 날이어도 남겨 두면 다른 날로 옮긴다(moveClosedRequests). 여는 곳이 있으면 그쪽이 먼저다.
                .filter(c -> dish.required() || used.date == null || !closedOn(c, used.date, req.country()))
                .filter(c -> exclusions.violatedBy(c) == null)
                // 요청한 음식이 빵·디저트면 그 가게는 카페로 분류돼 있다. 끼니로만 찾으면 요청이 빠진다.
                .filter(c -> cafe ? CandidatePolicy.roleOf(c) == CandidatePolicy.Role.CAFE
                        : CandidatePolicy.roleOf(c) == CandidatePolicy.Role.MEAL
                        && (c.visit() != null && Boolean.TRUE.equals(c.visit().regularMeal()) ? c.mealEligible()
                        : PlaceCategoryConstants.isMealPlace(c.name(), c.category(), c.tags()))
                        || dish.required() && CandidatePolicy.roleOf(c) == CandidatePolicy.Role.CAFE)
                .filter(c -> !DraftPlaceResolver.notAVisit(c.name(), c.category()))
                .filter(c -> !namesOtherCity(c.name(), req))
                .filter(c -> !GENERIC_NAMES.contains(PlaceNames.exactKey(c.name())))
                .filter(c -> !dish.required() || (dish.confirmedRequest()
                        ? WantMatcher.confirmsMeal(dish.text(), dish.aliases(), slot, c)
                        : WantMatcher.serves(dish.text(), dish.aliases(), dish.named(), c)
                        && WantMatcher.servesAt(dish.text(), dish.aliases(), slot, c)))
                .filter(c -> !DELIVERY_ONLY.matcher(c.displayName() + " " + c.name()).find())
                .filter(c -> cafe || dish.required() || !SNACK_SHOP.matcher(c.displayName() + " " + c.name()).find())
                .sorted(Comparator.comparing((PlaceCandidate c) -> used.date != null
                                && closedOn(c, used.date, req.country()))
                        .thenComparing(c -> closedAtSlot(c, slot, used.date))
                        // 소개 글이 다른 가게 것으로 잘못 붙은 카페가 요청 음식으로 맞아도 끼니 칸에는 식당이 먼저다.
                        .thenComparing(c -> !cafe && CandidatePolicy.roleOf(c) == CandidatePolicy.Role.CAFE)
                        .thenComparing(used::likelySameVenue)
                        .thenComparing(c -> !foodTour && !dish.wanted() && used.repeatsPreviousDay(c)
                                && !requested(req, c.displayName(), null))
                        .thenComparing(c -> !foodTour && !dish.wanted() && used.repeats(c))
                        .thenComparing(c -> !foodTour && !dish.wanted() && "lunch".equals(slot)
                                && used.repeatsDinner(c))
                        .thenComparing(c -> !likeDish.test(c))
                        .thenComparing(c -> !foodTour && dish.wanted() && used.repeats(c))
                        // 저녁에 도보권에서 영업 구간까지 확인된 후보가 있으면 시간이 불명인 후보보다 먼저 견준다.
                        .thenComparing(c -> "dinner".equals(slot) && used.date != null
                                && (kmTo(c, near) > NEARBY_DINNER_KM
                                || OpeningHoursText.rangesFor(c.openingHours(), used.date.getDayOfWeek()) == null))
                        .thenComparingInt(c -> onRoute ? travel.computeIfAbsent(c.placeId(), ignored ->
                                mealTravelBand(previous, c, next, req.layout(), input.transportPref(), slow)) : 0)
                        .thenComparing(c -> CHAIN.matcher(c.name() == null ? "" : c.name()).find())
                        .thenComparing(c -> -PlaceProminence.of(c))
                        .thenComparingDouble(c -> kmTo(c, near)))
                .toList();
        if (!cafe && input.budget() != null) {
            for (PlaceCandidate meal : ranked) {
                if (meal.mealEligible() && meal.visit() != null && meal.visit().mealWon() != null) {
                    registry.pricedMeals.putIfAbsent(meal.placeId(), meal);
                }
            }
        }
        return ranked.stream().limit(3).map(registry::add).map(c -> {
            if (!dish.wanted() || c.visit() == null) return c;
            Integer price = c.visit().dishPrice(slot, dish.text(), dish.aliases());
            return price == null ? c : c.withVisit(c.visit().forMeal(price));
        }).toList();
    }

    /** 비슷한 이동시간은 추천 순서를 유지한다. 실제 편성은 방문일의 경로와 영업시간으로 다시 확인한다. */
    static int mealTravelBand(PlaceCandidate previous, PlaceCandidate meal, PlaceCandidate next,
                              Layout layout, String mode, boolean slow) {
        if (coordsOf(meal) == null) return Integer.MAX_VALUE;
        var in = DayBuilder.layoutLeg(layout, previous, meal, layout.modeAt(coordsOf(previous), mode), slow);
        var out = DayBuilder.layoutLeg(layout, meal, next, layout.modeAt(coordsOf(meal), mode), slow);
        int minutes = (in == null ? 0 : in.durationMin()) + (out == null ? 0 : out.durationMin());
        return minutes / ScheduleTuning.MEAL_TRAVEL_BAND_MINUTES;
    }

    /** 끼니 중간에 닫혀도 이른 저녁이나 늦은 점심이 가능하다. 실제 도착 시각은 하루 배치에서 검사한다. */
    static boolean closedAtSlot(PlaceCandidate c, String slot, LocalDate date) {
        if (date == null || slot == null) return false;
        if ("morning".equals(slot)) return !DayTiming.isOpenDuring(c, date, 8 * 60 + 30, 9 * 60 + 30);
        boolean lunch = "lunch".equals(slot);
        if (!lunch && !"dinner".equals(slot)) return false;
        if (DayTiming.unavailable(c, date, false) != null) return true;
        int first = lunch ? DayBuilder.LUNCH_EARLIEST : DayBuilder.DINNER_EARLIEST;
        int last = lunch ? DayBuilder.LUNCH_LATEST_START : DayBuilder.DINNER_LATEST_START;
        var day = date.getDayOfWeek();
        String hours = DayTiming.openingHoursOn(c, date);
        Integer entry = DayTiming.lastEntryOn(c, date);
        Integer order = c.visit() == null ? null : c.visit().lastOrderOn(slot, day);
        if (entry != null) last = Math.min(last, entry);
        if (order != null) last = Math.min(last, order);
        if (last < first) return true;
        var ranges = OpeningHoursText.rangesFor(hours, day);
        if (ranges == null) return false;
        for (var range : ranges) {
            int at = Math.max(first, range[0]);
            if (at <= last && at + DayBuilder.MIN_MEAL_MINUTES <= range[1]) return false;
        }
        return true;
    }

    private static boolean prefersShortWalks(Request req) {
        if (req.conditions() != null && req.conditions().lowMobility()) return true;
        String description = Objects.toString(req.input().description(), "");
        return Arrays.stream(description.split(" / ")).anyMatch(s -> s.startsWith("걷기: ")
                && (s.contains("긴 도보 피") || s.contains("장거리 보행 피") || s.contains("적게 걷")));
    }

    /** 국내 식당은 다른 도시 이름을 단 가게가 흔하다. 해외 식당 이름에는 한국어 도시 이름이 들어가지 않는다. */
    private static boolean namesOtherCity(String name, Request req) {
        if (name == null || !TripCalendar.isKorea(req.country())) return false;
        List<String> tripCities = req.cityNames();
        return DomesticCities.all().stream().map(Destination::nameKo)
                .filter(c -> !tripCities.contains(c))
                .anyMatch(name::contains);
    }

    private static final String NOT_A_SIGHT = "관광지 아님";
    private static final java.util.regex.Pattern HANGUL = java.util.regex.Pattern.compile("[가-힣]");

    /** 코드가 빈 시간을 채울 때 쓰는 최소 방문 가치. 근처에 있으면 들를 만한 곳(1)으로 채우면 채우기용 장소가 된다. */
    private static final int MIN_FILL_VALUE = 2;
    /**
     * 출발일 오전과, 초안의 관광이 연결되지 않아 명소로 채워도 끼니만 남는 날은 근처에 있으면 들를 만한 곳(1)도 채운다.
     * 채우지 않으면 그날은 끼니만 남는다.
     */
    private static final int MIN_THIN_DAY_FILL_VALUE = 1;
    private static final Set<CandidatePolicy.Role> EATERY_ROLES = EnumSet.of(CandidatePolicy.Role.MEAL,
            CandidatePolicy.Role.CAFE, CandidatePolicy.Role.BAR);

    /** 자유시간은 오전까지 비우지 않는다. 늦은 복귀를 원한 날에는 이른 귀가로 빠진 방문 하나만 복구한다. */
    static DayBuilder.Built recoverBeforeBreak(DayBuilder.Frame frame, List<DayBuilder.Stop> stops,
                                                DayBuilder.Built before, List<DayBuilder.Stop> spares, boolean morning) {
        if (frame.firstLeg() != null || (!morning && frame.endAt() == null)
                || stops.stream().anyMatch(s -> s.reservation() != null)
                || DayBuilder.needsRecovery(frame, stops, before)) return before;
        if (morning ? frame.startMin() >= DayBuilder.LUNCH_EARLIEST : hotelArrival(before, frame) >= 15 * 60) {
            return before;
        }
        String slot = morning ? "morning" : "afternoon";
        DayBuilder.Built fillsWait = before;
        for (var spare : spares) {
            if (!slot.equals(spare.slot()) || spare.place().placeId() == null
                    || !CandidatePolicy.roleOf(spare.place()).isVisit()
                    || CandidateTraits.isLongHike(spare.place()) || CandidateTraits.isThemePark(spare.place())) continue;
            var trial = new ArrayList<>(stops);
            trial.addFirst(spare);
            var after = DayBuilder.build(frame, trial);
            if (!after.placed().containsAll(before.placed()) || !after.placed().contains(spare.place())
                    || !DayBuilder.hasLunch(after) || DayBuilder.needsRecovery(frame, trial, after)) continue;
            if (morning) {
                if (after.steps().stream().anyMatch(step -> spare.place().placeId().equals(step.place().placeId())
                        && step.endTime().compareTo("12:00") <= 0)) return after;
            } else {
                int arrive = hotelArrival(after, frame);
                if (arrive > ScheduleTuning.AFTERNOON_RETURN - ScheduleTuning.HOTEL_BREAK_MINUTES
                        || travelMinutes(after) > travelMinutes(before) + ScheduleTuning.MAX_REST_DETOUR_MINUTES) continue;
                if (arrive >= 15 * 60) return after;
                if (fillsWait == before && !frame.slowWalk() && arrive > hotelArrival(before, frame)
                        && replacesHotelWait(frame, before, after)) fillsWait = after;
            }
        }
        return fillsWait;
    }

    /** 늦은 복귀가 어려우면 앞선 관람과 점심을 그대로 두고 체크인 전 대기만 활용한다. */
    private static boolean replacesHotelWait(DayBuilder.Frame frame, DayBuilder.Built before, DayBuilder.Built after) {
        for (int i = 0; i < before.steps().size() && i < after.steps().size(); i++) {
            var step = before.steps().get(i);
            if (Objects.equals(step.place().placeId(), frame.endAt().placeId())) {
                if (i == 0 || step.transportationDuration() == null) return false;
                int ready = ScheduleTimes.toMinutesOrNull(before.steps().get(i - 1).endTime()) + step.transportationDuration();
                return ScheduleTimes.toMinutesOrNull(step.startTime()) - ready >= DayBuilder.MIN_VISIT;
            }
            var kept = after.steps().get(i);
            if (!Objects.equals(step.place().placeId(), kept.place().placeId())
                    || !step.startTime().equals(kept.startTime()) || !step.endTime().equals(kept.endTime())) return false;
        }
        return false;
    }

    private static int hotelArrival(DayBuilder.Built built, DayBuilder.Frame frame) {
        return built.steps().stream().filter(s -> Objects.equals(s.place().placeId(), frame.endAt().placeId()))
                .mapToInt(s -> ScheduleTimes.toMinutesOrNull(s.startTime())).findFirst().orElse(Integer.MAX_VALUE);
    }

    private static int travelMinutes(DayBuilder.Built built) {
        return built.steps().stream().map(StepData::transportationDuration).filter(Objects::nonNull)
                .mapToInt(Integer::intValue).sum();
    }

    /** 끼니·카페뿐인 정류지. 초안의 관광이 하나도 연결되지 않은 날이나 관광 없이 지어진 날이다. */
    static boolean onlyEateries(List<DayBuilder.Stop> stops) {
        return stops.stream().allMatch(x -> x.meal() || EATERY_ROLES.contains(CandidatePolicy.roleOf(x.place())));
    }
    /** 빈 시간 후보 수. 일정에 이미 든 곳과 겹치는 것을 빼고도 오후를 채울 만큼 둔다. */
    private static final int KNOWN_SIGHTS_LIMIT = 8;

    /**
     * 빈 시간을 채울 근처 명소. 방문 가치 판정이 없으면 언어판이나 알려진 정도가 있는 곳만 쓴다. 장소 정보가 빈약한
     * 곳으로 채우면 관공서·운동장이 관광지로 들어간다.
     */
    private List<DayBuilder.Stop> knownSightsNear(Request req, double[] anchor, Registry registry,
                                                  TripExclusions exclusions, LocalDate date, String country,
                                                  double direction) {
        return knownSightsNear(req, anchor, registry, exclusions, date, country, MIN_FILL_VALUE, direction);
    }

    /** @param direction {@link FameMix#fillDirection} */
    private List<DayBuilder.Stop> knownSightsNear(Request req, double[] anchor, Registry registry,
                                                  TripExclusions exclusions, LocalDate date, String country,
                                                  int minValue, double direction) {
        if (anchor == null) return List.of();
        VectorEnrichedInput input = req.input();
        long seed = FameMix.seedOf(input.destination(), String.valueOf(date),
                input.companionType() == null ? "" : input.companionType().name(),
                input.themes() == null ? "" : String.join(",", input.themes().stream().sorted().toList()));
        double radius = "car".equals(modeNear(req, anchor)) ? CAR_SEARCH_KM : TRANSIT_SEARCH_KM;
        List<PlaceCandidate> eligible = registry.withClosures(candidateSupplement.enrichFromDb(
                registry.around(SearchRole.ATTRACTION, anchor, radius, SEARCH_LIMIT), registry.details)).stream()
                .filter(c -> !TripCalendar.isKorea(c.country()) || HANGUL.matcher(Objects.toString(c.name(), "")).find())
                .filter(c -> !DraftPlaceResolver.notAVisit(c.name(), c.category()))
                .filter(c -> {
                    PlaceFactsReader.PlaceFact f = registry.fact(c);
                    if (f != null && f.value() != null) return f.value() >= minValue;
                    Integer sitelinks = PlaceProminence.effectiveSitelinks(c.wikidataSitelinks(), c.travelerFame());
                    return sitelinks != null && sitelinks >= 1;
                })
                .filter(c -> !CandidatePolicy.isEventOnlySight(c.name(), c.category()))
                .filter(c -> exclusions.violatedBy(c) == null)
                // 쉬는 곳을 자르기 전에 빼야 휴관일에 채울 곳이 남는다.
                .filter(c -> !closedOn(c, date, country))
                .toList();
        return FameMix.pickNearby(eligible, direction, seed, KNOWN_SIGHTS_LIMIT).stream()
                .map(c -> new DayBuilder.Stop(registry.add(c), "sight", "afternoon", List.of()))
                .toList();
    }

    private static double fillDirection(VectorEnrichedInput input, List<DayBuilder.Stop> dayStops) {
        return FameMix.of(input.themes()).fillDirection(
                dayStops == null ? List.of() : dayStops.stream().filter(s -> !s.meal()).map(DayBuilder.Stop::place).toList());
    }

    /**
     * 밤마다 그날 마지막 장소와 다음 날 첫 장소 사이에 숙소를 둔다. 앞 밤 숙소가 그 지점에서 가까우면 연박한다.
     * 도시를 옮기는 날 전날 밤은 떠나는 도시에, 일출을 보는 날 전날 밤은 일출 장소 근처에 둔다.
     */
    private Map<Integer, PlaceCandidate> chooseLodging(int dayCount, List<List<DayBuilder.Stop>> stopsByDay,
                                                       List<double[]> anchors, List<Destination> cityByDay,
                                                       Set<Integer> transfers, VectorEnrichedInput input,
                                                       Registry registry, Map<Integer, LodgingNeed> needs,
                                                       Map<Integer, Destination> plannedNights,
                                                       TripExclusions exclusions, List<String> notes) {
        boolean keepBase = ExplicitWishScope.avoidHotelChange(input.description());
        double splitKm = "car".equals(input.transportPref()) ? CAR_LODGING_SPLIT_KM : LODGING_SPLIT_KM;
        // 저녁에 도시를 옮기는 밤은 다음 도시에서 잔다.
        List<Destination> nightCity = new ArrayList<>();
        for (int d = 1; d < dayCount; d++) {
            Destination planned = plannedNights.get(d);
            nightCity.add(planned != null ? planned : transfers.contains(d) ? cityByDay.get(d) : cityByDay.get(d - 1));
        }
        List<List<Integer>> groups = new ArrayList<>();
        List<double[]> centers = new ArrayList<>();
        for (int d = 1; d < dayCount; d++) {
            double[] c = transfers.contains(d)
                    ? lodgingCenter(List.of(), stopsByDay.get(d), anchors.get(d), true, cityByDay.get(d))
                    : lodgingCenter(stopsByDay.get(d - 1), stopsByDay.get(d), anchors.get(d - 1),
                    cityByDay.get(d - 1) == cityByDay.get(d), cityByDay.get(d - 1));
            LodgingNeed need = needs.get(d);
            if (need != null) c = need.center();
            // 동선 끝 가까이에서만 고르면 계획한 도시가 아닌 곳에 묵는다.
            Destination planned = plannedNights.get(d);
            if (need == null && planned != null && !areaOf(planned).covers(c)) {
                c = new double[]{planned.lat(), planned.lng()};
            }
            centers.add(c);
            List<Integer> group = groups.isEmpty() ? null : groups.get(groups.size() - 1);
            // 조건이 있는 밤은 다른 밤과 묶지 않는다. 묶음 중심으로 옮기면 그 조건을 못 지킨다.
            if (need != null || (group != null && needs.containsKey(group.get(0)))) {
                if (group == null || need == null || !needs.containsKey(group.get(0))
                        || nightCity.get(group.get(0) - 1) != nightCity.get(d - 1)
                        || kmBetween(needs.get(group.get(0)).center(), need.center()) > 1) {
                    groups.add(new ArrayList<>(List.of(d)));
                } else {
                    group.add(d);
                }
                continue;
            }
            boolean sameCity = group != null && nightCity.get(group.get(0) - 1) == nightCity.get(d - 1);
            int nightsLeftHere = 0;
            for (int n = d; n < dayCount && nightCity.get(n - 1) == nightCity.get(d - 1); n++) nightsLeftHere++;
            boolean far = group != null && !keepBase
                    && kmBetween(groupCenter(group, centers), c) > splitKm;
            if (group == null || !sameCity || (far && nightsLeftHere >= MIN_NIGHTS_TO_MOVE)) {
                groups.add(new ArrayList<>(List.of(d)));
            } else {
                group.add(d);
            }
        }
        Map<Integer, PlaceCandidate> byNight = new HashMap<>();
        CompanionType companion = input.companionType();
        for (List<Integer> group : groups) {
            double[] center = groupCenter(group, centers);
            Predicate<PlaceCandidate> openOnStay = c -> group.stream().allMatch(n ->
                    DayTiming.unavailable(c, input.startDate().plusDays(n - 1L), false) == null);
            LodgingNeed need = needs.get(group.get(0));
            PlaceCandidate pick;
            if (need != null) {
                Destination plannedCity = plannedNights.get(group.get(0));
                // 묵기로 한 밤은 숙소 자리 조건과 그 도시 범위를 함께 지키는 숙소만 받는다.
                pick = pickLodging(registry, center, need.maxKm(), 4 * LODGING_LIMIT, companion, exclusions, true,
                        plannedCity == null ? openOnStay : openOnStay.and(areaOf(plannedCity)::coversPlace));
                if (pick != null && kmTo(pick, center) > need.maxKm()) pick = null;
                if (pick == null && need.hard()) {
                    notes.add(group.get(0) + "일차 숙소 조건 불가: " + need.reason() + " 범위(" + need.maxKm()
                            + "km) 안에 숙소가 없음");
                }
            } else {
                pick = null;
            }
            if (pick == null) pick = pickLodging(registry, center, LODGING_SEARCH_KM, LODGING_LIMIT, companion, exclusions, true, openOnStay);
            if (need == null && pick != null && registry.overBudgetKm(pick) > 0) {
                PlaceCandidate cheaper = registry.withClosures(candidateSupplement.budgetLodgingNear(input.country(), center, LODGING_SEARCH_KM))
                        .stream().filter(openOnStay).filter(c -> kmTo(c, center) <= LODGING_SEARCH_KM)
                        .filter(c -> lodgingAllowed(c, companion, exclusions, true))
                        .min(lodgingOrder(registry, center, companion)).orElse(null);
                if (cheaper != null && registry.overBudgetKm(cheaper) < registry.overBudgetKm(pick)) pick = cheaper;
            }
            // 가까운 후보가 모두 동행 조건에 걸리는 동네(한옥마을의 게스트하우스)는 더 넓게 찾는다.
            if (pick == null) {
                pick = pickLodging(registry, center, 2 * LODGING_SEARCH_KM, 4 * LODGING_LIMIT, companion, exclusions, true, openOnStay);
            }
            // 꼭 지켜야 하는 자리(도시에 묵으면 출발편에 못 닿는 공항) 둘레에 숙소가 없으면 그 자리에 가장 가까운 숙소가 낫다.
            // 지키면 좋은 자리까지 넓히면 교토 여행의 마지막 밤이 공항 건너편 고베로 간다.
            if (pick == null && need != null && need.hard()) {
                pick = pickLodging(registry, center, NEED_WIDEN_KM, 4 * LODGING_LIMIT, companion, exclusions, true, openOnStay);
                if (pick != null) {
                    notes.add(group.get(0) + "일차 숙소: " + need.reason() + " 숙소가 없어 가장 가까운 숙소("
                            + Math.round(kmTo(pick, center)) + "km)로 정함");
                }
            }
            Destination city = nightCity.get(group.get(0) - 1);
            if (pick == null && city != null) {
                pick = pickLodging(registry, new double[]{city.lat(), city.lng()}, 2 * LODGING_SEARCH_KM,
                        4 * LODGING_LIMIT, companion, exclusions, true, openOnStay);
            }
            // 밤마다 숙소로 끝나야 하므로 마지막에는 동행·동네 조건을 풀고 도시 전체에서 찾는다.
            if (pick == null && city != null) {
                pick = pickLodging(registry, new double[]{city.lat(), city.lng()}, CITY_WIDE_LODGING_KM,
                        4 * LODGING_LIMIT, null, exclusions, false, openOnStay);
                if (pick != null) notes.add(group.get(0) + "일차 숙소: 조건에 맞는 곳이 없어 도시 안 다른 숙소로 정함");
            }
            PlaceCandidate chosen = pick == null ? null : registry.add(pick);
            if (chosen == null) log.warn("숙소 후보 없음 nights={} center={},{}", group, center[0], center[1]);
            for (int night : group) byNight.put(night, chosen);
        }
        return byNight;
    }

    /**
     * 묵기로 한 밤의 숙소가 그 도시 범위 밖이면(숙소를 넓게 찾다 이웃 도시에서 고른 경우) 그 도시 안에서 다시 찾는다.
     * 범위 안에도 없으면 그대로 두고 검사가 숙박 계획을 지키지 못했다고 알린다.
     */
    private void keepPlannedNights(Map<Integer, PlaceCandidate> byNight, Request req, Map<Integer, LodgingNeed> needs,
                                   Registry registry, List<String> notes) {
        List<Destination> stayCities = req.layout().nights().values().stream().distinct().toList();
        req.layout().nights().forEach((night, city) -> {
            TripConditions.Area area = areaOf(city);
            PlaceCandidate chosen = byNight.get(night);
            // 숙소 자리 조건이 있는 밤은 짓는 쪽이 이미 두 조건을 함께 보고 골랐다. 여기서 바꾸면 그 조건이 깨진다.
            java.util.function.Predicate<PlaceCandidate> inPlannedCity = c -> {
                if (!area.coversNight(c, req.layout().areas().values())) return false;
                if (stayCities.size() == 1) return true;
                if ("KR".equals(city.country()) && c.subRegion() != null && c.subRegion().endsWith("시")) {
                    String municipality = c.subRegion().substring(0, c.subRegion().length() - 1);
                    for (Destination other : stayCities) {
                        if (municipality.equals(other.nameKo())) return city.equals(other);
                    }
                }
                return city.equals(nearestCity(stayCities, coordsOf(c)));
            };
            LocalDate date = req.input().startDate().plusDays(night - 1L);
            inPlannedCity = inPlannedCity.and(c -> DayTiming.unavailable(c, date, false) == null);
            if (chosen != null && inPlannedCity.test(chosen)) return;
            LodgingNeed need = needs.get(night);
            if (need != null && need.hard()) {
                inPlannedCity = inPlannedCity.and(c -> kmTo(c, need.center()) <= need.maxKm());
            }
            PlaceCandidate inCity = pickLodging(registry, new double[]{city.lat(), city.lng()}, area.rangeKm(),
                    4 * LODGING_LIMIT, req.input().companionType(), req.exclusions(), false, inPlannedCity);
            if (inCity != null) {
                byNight.put(night, inCity);
                notes.add(night + "일차 밤: 묵기로 한 " + city.nameKo() + " 안 숙소로 바꿈(" + inCity.name() + ")");
            }
        });
    }

    /** 예약한 숙소가 있는 도시의 밤은 모두 그 숙소다. 동선에 맞춰 고른 숙소보다 사용자의 예약이 먼저다. */
    private static void keepBookedLodging(Map<Integer, PlaceCandidate> byNight, Request req,
                                          List<Destination> cityByDay, Set<Integer> transfers, Registry registry) {
        PlaceCandidate booked = req.bookedLodging();
        double[] at = booked == null ? null : coordsOf(booked);
        if (at == null) return;
        Destination bookedCity = nearestCity(req.cities(), at);
        PlaceCandidate chosen = registry.add(booked);
        for (int night = 1; night < cityByDay.size(); night++) {
            Destination city = transfers.contains(night) ? cityByDay.get(night) : cityByDay.get(night - 1);
            if (city == bookedCity) byNight.put(night, chosen);
        }
    }

    private PlaceCandidate pickLodging(Registry registry, double[] center, double radiusKm, int limit,
                                       CompanionType companion, TripExclusions exclusions, boolean preferredOnly,
                                       Predicate<PlaceCandidate> accept) {
        Comparator<PlaceCandidate> order = lodgingOrder(registry, center, companion);
        var ranked = lodgingCandidates(registry, center, radiusKm, limit, companion, exclusions, preferredOnly)
                .filter(accept).min(order);
        if (ranked.isPresent()) return ranked.get();
        if (center == null || registry.cities.isEmpty()) return null;

        // 카탈로그에서 올린 숙소는 임베딩이 아직 없어도 활성 장소와 위치가 확인된 후보로 쓸 수 있다.
        String country = registry.cities.getFirst().country();
        return registry.withClosures(candidateSupplement.lodgingNearGateway(country, center, radiusKm)).stream()
                .filter(c -> kmTo(c, center) <= radiusKm)
                .filter(c -> !registry.outsideTrip(coordsOf(c)) || registry.nearHub(coordsOf(c)))
                .filter(c -> lodgingAllowed(c, companion, exclusions, preferredOnly))
                .filter(accept).min(order).orElse(null);
    }

    private java.util.stream.Stream<PlaceCandidate> lodgingCandidates(Registry registry, double[] center,
                                                                       double radiusKm, int limit,
                                                                       CompanionType companion,
                                                                       TripExclusions exclusions,
                                                                       boolean preferredOnly) {
        return registry.withClosures(candidateSupplement.enrichFromDb(
                        registry.around(SearchRole.ACCOMMODATION, center, radiusKm, limit), registry.details)).stream()
                .filter(c -> lodgingAllowed(c, companion, exclusions, preferredOnly));
    }

    private static boolean lodgingAllowed(PlaceCandidate c, CompanionType companion, TripExclusions exclusions,
                                          boolean preferredOnly) {
        String name = Objects.toString(c.displayName(), "");
        return !TRAIL_SHELTER.matcher(Objects.toString(c.name(), "")).find()
                && !TRAIL_SHELTER.matcher(Objects.toString(c.category(), "")).find()
                && exclusions.violatedBy(c) == null && (companion == null || !companion.avoidsDormLodging()
                || !PlaceCategoryConstants.isDormLodging(c.name(), c.category(), c.tags()))
                && (!preferredOnly || !REMOTE_LODGING.matcher(name).find() && !LODGING_DISTRICT.matcher(name).find());
    }

    private static Comparator<PlaceCandidate> lodgingOrder(Registry registry, double[] center, CompanionType companion) {
        return Comparator.<PlaceCandidate, Boolean>comparing(c -> !"LODGING".equals(PlaceCategoryConstants.majorCategory(c.category())))
                .thenComparing(c -> registry.overBudgetKm(c) > 0)
                .thenComparingDouble(c -> kmTo(c, center) + lodgingPenaltyKm(c, companion)
                + registry.overBudgetKm(c) - 2 * PlaceProminence.of(c));
    }

    /** 연박은 저녁 외출과 다음 날 첫 이동까지 합산한다. 실제 경로 검증은 다일 탐색에서 한다. */
    static int accessMinutes(PlaceCandidate candidate, long stayId, List<StepData> steps,
                             List<DayBuilder.Frame> frames, java.util.function.Function<Long, PlaceCandidate> byId,
                             int firstNight, int lastNight) {
        int total = 0;
        int longestWalk = 0;
        for (int i = 1; i < steps.size(); i++) {
            var a = steps.get(i - 1);
            var z = steps.get(i);
            if (a.place() == null || z.place() == null) continue;
            boolean from = a.dayNumber() >= firstNight && a.dayNumber() <= lastNight
                    && Objects.equals(a.place().placeId(), stayId);
            boolean to = z.dayNumber() >= firstNight && z.dayNumber() <= lastNight
                    && Objects.equals(z.place().placeId(), stayId);
            if (from == to) continue;
            var frame = frames.get(z.dayNumber() - 1);
            var origin = from ? candidate : byId.apply(a.place().placeId());
            var end = to ? candidate : byId.apply(z.place().placeId());
            if (origin == null || end == null) continue;
            var leg = DayBuilder.layoutLeg(frame.layout(), origin, end, frame.modeFrom(origin), frame.slowWalk());
            if (leg == null) return Integer.MAX_VALUE;
            total += leg.durationMin();
            if (frame.slowWalk() && "WALK".equals(leg.mode())) longestWalk = Math.max(longestWalk, leg.durationMin());
        }
        return total + longestWalk;
    }

    private List<StepData> withLodgingOptions(List<StepData> steps, List<DayBuilder.Frame> frames, Request req,
                                              Registry registry, TripExclusions exclusions) {
        Map<Integer, PlaceCandidate> stays = new HashMap<>();
        frames.stream().filter(f -> f.endAt() != null && !f.endIsHub())
                .forEach(f -> stays.put(f.dayNumber(), f.endAt()));
        Set<Long> used = steps.stream().map(StepData::place).filter(Objects::nonNull)
                .map(p -> p.placeId()).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, List<AlternativeData>> options = new HashMap<>();
        CompanionType companion = req.input().companionType();
        return steps.stream().map(step -> {
            PlaceCandidate stay = stays.get(step.dayNumber());
            if (stay == null || stay.placeId() == null || stay.userSelected() || step.place() == null
                    || !stay.placeId().equals(step.place().placeId()) || coordsOf(stay) == null) return step;
            List<AlternativeData> alternatives = options.computeIfAbsent(stay.placeId(), id -> {
                double[] center = coordsOf(stay);
                var access = new HashMap<Long, Integer>();
                Comparator<PlaceCandidate> order = lodgingOrder(registry, center, companion);
                if (frames.stream().filter(f -> f.endAt() != null && Objects.equals(id, f.endAt().placeId())).count() > 1) {
                    order = Comparator.<PlaceCandidate, Boolean>comparing(c -> !"LODGING".equals(PlaceCategoryConstants.majorCategory(c.category())))
                            .thenComparingDouble(registry::overBudgetKm)
                            .thenComparingDouble(c -> lodgingPenaltyKm(c, companion))
                            .thenComparingInt(c -> access.computeIfAbsent(c.placeId(), key ->
                                    accessMinutes(c, id, steps, frames, registry.byId::get, 1, frames.size())))
                            .thenComparing(order);
                }
                List<PlaceCandidate> near = lodgingCandidates(registry, center, LODGING_ALTERNATIVE_KM, LODGING_LIMIT,
                        companion, exclusions, true)
                        .filter(c -> c.placeId() != null && !used.contains(c.placeId())
                                && Objects.equals(stay.region(), c.region()) && canReplaceLodging(frames, stay, c))
                        .sorted(order).toList();
                if (near.size() < 2) return near.stream().map(registry::add).map(DayBuilder::alternativeOf).toList();
                PlaceCandidate closest = near.getFirst();
                PlaceCandidate second = near.get(1);
                if (req.input().budget() != null && CostEstimator.estimate(stay).won() != null) {
                    PlaceCandidate cheaper = near.stream().skip(1)
                            .filter(c -> CostEstimator.estimate(c).won() != null)
                            .min(Comparator.comparing(c -> CostEstimator.estimate(c).won())).orElse(null);
                    if (cheaper != null && CostEstimator.estimate(cheaper).won()
                            .compareTo(CostEstimator.estimate(stay).won()) < 0) {
                        second = cheaper;
                    }
                }
                return java.util.stream.Stream.of(closest, second)
                        .map(registry::add).map(DayBuilder::alternativeOf).toList();
            });
            return alternatives.isEmpty() ? step : step.withAlternatives(alternatives);
        }).toList();
    }

    /** 초안이 그날 권역에 적은 동네의 좌표. 도시 이름만 적었거나 다른 도시의 같은 이름이면 null이다. */
    private double[] areaAnchor(DraftPlan.Day day, Request req) {
        return day == null ? null : areaAnchor(day.area(), req);
    }

    private double[] areaAnchor(String areaName, Request req) {
        if (areaName == null) return null;
        String area = areaName;
        for (String city : req.cityNames()) area = area.replace(city, " ");
        area = area.replaceAll("근처|주변|인근|일대|권역|시내|도심", " ").trim();
        if (area.length() < 2) return null;
        DraftPlaceResolver.Resolution r = resolver.resolve(area, "sight", req.input().regions(), req.cityNames(), null);
        double[] at = r.place() == null ? null : DraftPlaceResolver.coords(r.place());
        if (at == null) return null;
        for (Destination c : req.cities()) {
            if (kmBetween(at, new double[]{c.lat(), c.lng()}) <= cityRangeKm(c, CITY_KM)) return at;
        }
        return null;
    }

    private static double[] groupCenter(List<Integer> nights, List<double[]> centers) {
        double lat = 0;
        double lon = 0;
        for (int n : nights) {
            lat += centers.get(n - 1)[0];
            lon += centers.get(n - 1)[1];
        }
        return new double[]{lat / nights.size(), lon / nights.size()};
    }

    private static double kmBetween(double[] a, double[] b) {
        return GeoUtils.haversine(a, b);
    }

    /**
     * 숙소 유형 감점(km 환산). 부모님·가족·커플에게 모텔·호스텔은 몇 km 더 가더라도 피할 숙소다.
     */
    private static double lodgingPenaltyKm(PlaceCandidate c, CompanionType companion) {
        String category = c.category() == null ? "" : c.category().toLowerCase(Locale.ROOT);
        String name = Objects.toString(c.displayName(), "");
        boolean low = category.contains("motel") || category.contains("hostel") || name.contains("모텔")
                || name.contains("여관") || name.contains("여인숙")
                || name.contains("게스트하우스") || category.endsWith("> lodging") || category.equals("lodging");
        if (!low) return 0;
        return companion != null && companion.avoidsDormLodging() ? 8 : 3;
    }

    /** 숙소 위치를 정할 때 쓰는 도시 범위. 좌표가 틀린 장소 하나가 숙소를 도시 밖 들판으로 끌고 간다. */
    private static final double CITY_KM = 25;
    /** 공항 둘레로 보는 거리. 공항 가까이 묵는 숙소를 넓혀 찾는 범위(12km)까지 담는다. */
    private static final double HUB_AREA_KM = 15;
    private static final double JEJU_KM = 45;

    private static double[] lodgingCenter(List<DayBuilder.Stop> today, List<DayBuilder.Stop> tomorrow,
                                          double[] anchor, boolean sameCity, Destination city) {
        java.util.function.Predicate<double[]> inCity = c -> c != null && (city == null
                || kmBetween(c, new double[]{city.lat(), city.lng()})
                <= cityRangeKm(city, "제주".equals(city.nameKo()) ? JEJU_KM : CITY_KM));
        double[] end = lastCoords(today, inCity);
        if (end == null) end = inCity.test(anchor) || city == null ? anchor : new double[]{city.lat(), city.lng()};
        if (!sameCity) return end;
        for (DayBuilder.Stop s : tomorrow) {
            if (s.sunrise() && inCity.test(coordsOf(s.place()))) return coordsOf(s.place());
        }
        double[] next = tomorrow.stream().filter(s -> !s.meal()).map(s -> coordsOf(s.place()))
                .filter(inCity).findFirst().orElse(null);
        if (end == null) return next;
        return next == null ? end : GeoUtils.sphericalCenter(List.of(end, next));
    }

    /** 해외 여행지는 목록의 배정 반경이 더 넓으면 그 반경까지 그 도시다. */
    private static double cityRangeKm(Destination city, double domesticKm) {
        return TripCalendar.isKorea(city.country()) ? domesticKm : Math.max(CITY_KM, city.radiusKm());
    }

    private static double[] lastCoords(List<DayBuilder.Stop> stops, java.util.function.Predicate<double[]> keep) {
        for (int i = stops.size() - 1; i >= 0; i--) {
            double[] c = coordsOf(stops.get(i).place());
            if (keep.test(c)) return c;
        }
        return null;
    }

    /** 끼니·카페가 아닌 항목. 모델이 이름 여부를 false로 적어도 장소를 가리키므로 연결을 시도한다. */
    private static boolean isPlaceKind(DraftPlan.Item item) {
        return item.kind() != null && !"meal".equals(item.kind()) && !"cafe".equals(item.kind());
    }

    /** 다른 표기는 통째로만 찾는다. "めんたいこ"의 앞 두 글자 "めん"은 면 요리 전체에 걸린다. */
    static List<String> dishWords(String dish, List<String> aliases) {
        List<String> out = new ArrayList<>(dishTokens(dish));
        String key = PlaceNames.exactKey(dish);
        if (WantMatcher.isSingleLetterDish(key)) out.add(key);
        aliases.forEach(a -> out.add(a.toLowerCase(Locale.ROOT)));
        return out.stream().distinct().toList();
    }

    private static List<String> dishTokens(String dish) {
        if (dish == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String t : dish.split("[\\s,·/]+")) {
            if (t.codePointCount(0, t.length()) >= 2) out.add(t.toLowerCase(Locale.ROOT));
        }
        // "막창구이"를 파는 곳은 이름이 "○○막창"인 경우가 많아 앞 두 글자로도 찾는다.
        for (String t : List.copyOf(out)) {
            if (t.codePointCount(0, t.length()) >= 4) out.add(t.substring(0, t.offsetByCodePoints(0, 2)));
        }
        return out;
    }

    /** 음식 종류를 가르지 못하는 식당 리프. 나라 단위 리프("Chinese Restaurant")는 같은 종류로 본다. */
    private static final Set<String> GENERIC_DINING_LEAVES = Set.of("restaurant", "dining and drinking");

    /**
     * 끼니 순위에서 음식 일치로 앞세울 후보. 초안이 제안한 음식은 걸어갈 거리에 일치하는 곳이 없으면 같은 카테고리 리프의
     * 식당을 앞세워, 태그가 붙은 먼 식당 하나가 동네 식당을 밀어내지 않게 한다.
     */
    static Predicate<PlaceCandidate> dishRanking(Dish dish, List<String> tokens, List<PlaceCandidate> pool,
                                                 double[] near) {
        if (dish.wanted()) return c -> matchesDish(c, tokens);
        if (pool.stream().anyMatch(c -> matchesDish(c, tokens) && kmTo(c, near) <= WALK_SEARCH_KM)) {
            return c -> matchesDish(c, tokens) && kmTo(c, near) <= WALK_SEARCH_KM;
        }
        String leaf = pool.stream().filter(c -> matchesDish(c, tokens))
                .map(c -> PlaceCategoryConstants.leafCategory(c.category()))
                .filter(l -> !l.isBlank() && !GENERIC_DINING_LEAVES.contains(l))
                .collect(Collectors.groupingBy(l -> l, Collectors.counting())).entrySet().stream()
                .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        return c -> leaf != null && leaf.equals(PlaceCategoryConstants.leafCategory(c.category()));
    }

    private static boolean matchesDish(PlaceCandidate c, List<String> tokens) {
        if (tokens.isEmpty()) return false;
        String menu = c.attributes() == null || c.attributes().official() == null ? ""
                : String.join(" ", c.attributes().official().values());
        if (c.visit() != null) menu += " " + String.join(" ", c.visit().dishes());
        String text = String.join(" ", Objects.toString(c.name(), ""), Objects.toString(c.nameKo(), ""),
                Objects.toString(c.cuisine(), ""),
                c.tags() == null ? "" : String.join(" ", c.tags()), menu).toLowerCase(Locale.ROOT);
        return tokens.stream().anyMatch(token -> WantMatcher.isSingleLetterDish(token)
                ? WantMatcher.hasExactDishTag(c, token) : text.contains(token));
    }

    private static double kmTo(PlaceCandidate c, double[] at) {
        double[] x = coordsOf(c);
        return x == null || at == null ? Double.MAX_VALUE : GeoUtils.haversine(x, at);
    }

    private static double[] centroid(java.util.Collection<PlaceCandidate> places) {
        return GeoUtils.sphericalCenter(places.stream().map(CandidateGeo::coordsOf).filter(Objects::nonNull).toList());
    }

    private static DraftPlan.Day dayOf(List<DraftPlan.Day> days, int number) {
        return days.stream().filter(d -> d.day() == number).findFirst().orElse(null);
    }

    private static boolean slowCompanion(CompanionType companion) {
        return companion == CompanionType.FAMILY || companion == CompanionType.SENIOR;
    }

    private static int minutes(LocalTime t) {
        return t.getHour() * 60 + t.getMinute();
    }

    /** 이름표만 있는 식당 행("식사", "맛집"). */
    private static final Set<String> GENERIC_NAMES = Set.of("식사", "맛집", "식당", "카페", "커피", "restaurant", "cafe");

    private static final java.util.regex.Pattern ADDRESS_NUMBERS = java.util.regex.Pattern.compile("\\p{Nd}+");

    /** 표시 이름이 같은 식당 후보끼리만 비교한다. 추천 순위를 조정하는 근거이며 장소를 병합하지 않는다. */
    static boolean sameMealAddress(PlaceCandidate a, PlaceCandidate b) {
        if (a.address() == null || b.address() == null || DayBuilder.distanceKm(a, b) > 0.05) return false;
        var aNumbers = ADDRESS_NUMBERS.matcher(a.address()).results().map(java.util.regex.MatchResult::group).toList();
        return !aNumbers.isEmpty() && aNumbers.equals(ADDRESS_NUMBERS.matcher(b.address()).results()
                .map(java.util.regex.MatchResult::group).toList());
    }

    /**
     * 끼니 장부. 같은 식당을 두 번 쓰지 않고, 같은 날 같은 음식 종류와 여행 전체 세 번째 같은 종류를 뒤로 미룬다.
     * 초안이 쌈밥·구이를 연달아 적어도 근처에 다른 종류가 있으면 그쪽을 고른다.
     */
    static final class MealLedger {
        private static final int TRIP_KIND_LIMIT = 2;
        private final Set<Integer> lookedUpLunch = new HashSet<>();
        private final Set<Long> ids = new HashSet<>();
        private final Map<String, List<PlaceCandidate>> venuesByName = new HashMap<>();
        private final Map<String, Integer> tripKinds = new HashMap<>();
        private final Map<Integer, Set<String>> dayKinds = new HashMap<>();
        private final Map<Integer, String> dinnerKinds = new HashMap<>();

        /** 점심을 먼저 선택할 때도 같은 날 사용자 지정 저녁을 고려한다. */
        void reserveDinner(List<DraftPlan.Item> items, Map<String, DraftPlan.Want> wants) {
            for (var item : items) {
                if (!"dinner".equals(item.slot()) || item.want() == null) continue;
                var want = wants.get(item.want());
                if (!isFoodWant(want) || want.food() == null) continue;
                String kind = PlaceCategoryConstants.dishKind(want.food(), null, want.foodAliases());
                if (kind != null) dinnerKinds.put(day, kind);
            }
        }

        boolean repeatsDinner(PlaceCandidate candidate) {
            String dinner = dinnerKinds.get(day);
            return dinner != null && PlaceCategoryConstants.sameMealKind(dinner, CandidatePolicy.cuisineOf(candidate));
        }

        private final Map<Integer, List<PlaceCandidate>> visitsByDay = new HashMap<>();
        int day;
        /** 끼니를 고르는 날. 그날 쉬는 식당은 고르지 않는다. 모르면 null이다 */
        LocalDate date;

        void on(int day, LocalDate date) {
            this.day = day;
            this.date = date;
        }

        void setVisits(int day, Collection<PlaceCandidate> places) {
            visitsByDay.put(day, places.stream().filter(p -> CandidatePolicy.roleOf(p).isVisit()).toList());
        }

        List<PlaceCandidate> visits() {
            return visitsByDay.getOrDefault(day, List.of());
        }

        boolean contains(Long id) {
            return id != null && ids.contains(id);
        }

        void add(PlaceCandidate c) {
            if (c.placeId() != null && ids.add(c.placeId())) {
                String name = PlaceNames.exactKey(c.displayName());
                if (!name.isEmpty()) venuesByName.computeIfAbsent(name, k -> new ArrayList<>()).add(c);
            }
            String kind = CandidatePolicy.cuisineOf(c);
            if (kind == null) return;
            tripKinds.merge(kind, 1, Integer::sum);
            dayKinds.computeIfAbsent(day, k -> new HashSet<>()).add(kind);
        }

        /** 적합한 후보가 남아 있거나 이미 마지막 반경이면 추가 조회하지 않는다. */
        double recoveryRadius(List<PlaceCandidate> pool, double[] near, double radius, int widen) {
            if (pool.isEmpty()) return widen == 1 ? radius : 0;
            if (widen == 1 || widen == MAX_MEAL_WIDEN) return 0;
            double closest = Double.MAX_VALUE;
            for (PlaceCandidate c : pool) {
                if (contains(c.placeId())) continue;
                if (!repeats(c) && !repeatsPreviousDay(c)) return 0;
                closest = Math.min(closest, kmTo(c, near));
            }
            return closest == Double.MAX_VALUE ? 0 : closest;
        }

        boolean likelySameVenue(PlaceCandidate c) {
            List<PlaceCandidate> matches = venuesByName.get(PlaceNames.exactKey(c.displayName()));
            return matches != null && matches.stream().anyMatch(p -> sameMealAddress(c, p));
        }

        boolean repeatsPreviousDay(PlaceCandidate c) {
            String kind = CandidatePolicy.cuisineOf(c);
            return kind != null && dayKinds.getOrDefault(day - 1, Set.of()).contains(kind);
        }

        boolean repeats(PlaceCandidate c) {
            String kind = CandidatePolicy.cuisineOf(c);
            if (kind == null) return false;
            return tripKinds.getOrDefault(kind, 0) >= TRIP_KIND_LIMIT
                    || dayKinds.getOrDefault(day, Set.of()).contains(kind);
        }
    }

    /** 장소를 한 번만 후보로 만들고 index를 목록 위치와 맞춘다. */
    static final class Registry {
        private static final java.util.regex.Pattern BRACKETS = java.util.regex.Pattern.compile("[(\\[（【].*?[)\\]）】]");
        private final Map<Long, PlaceCandidate> pricedMeals = new LinkedHashMap<>();
        private final Map<Long, PlaceCandidate> byId = new LinkedHashMap<>();
        private final Map<Long, PlaceFactsReader.PlaceFact> facts = new HashMap<>();
        private final Map<Long, CandidateSupplement.Details> details = new HashMap<>();
        private final PlaceFactsReader factsReader;
        private final List<String> cityNames;
        /** 이 계획의 근처 검색. 끼니·숙소·빈 시간 후보를 찾을 때마다 질의를 다시 임베딩하지 않는다. */
        final VectorSearchQueryService.NearSearch near;
        private final List<Destination> cities;

        Registry(PlaceFactsReader factsReader, List<String> cityNames, VectorSearchQueryService.NearSearch near,
                 List<Destination> cities) {
            this(factsReader, cityNames, near, cities, null);
        }

        Registry(PlaceFactsReader factsReader, List<String> cityNames, VectorSearchQueryService.NearSearch near,
                 List<Destination> cities, TripConditions conditions) {
            this.conditions = conditions;
            this.factsReader = factsReader;
            this.cityNames = cityNames == null ? List.of() : cityNames;
            this.near = near;
            this.cities = cities == null ? List.of() : cities;
        }

        private final TripConditions conditions;
        private final List<double[]> hubs = new ArrayList<>();
        /** 숙소 한 밤에 쓸 만한 예산(원). 예산을 모르면 null이고 값으로 숙소를 가리지 않는다. */
        private Long lodgingNightBudget;

        void useLodgingBudget(VectorEnrichedInput input, List<List<DayBuilder.Stop>> planned) {
            if (input.budget() == null || input.startDate() == null || input.endDate() == null) return;
            long nights = Math.max(1, java.time.temporal.ChronoUnit.DAYS.between(input.startDate(), input.endDate()));
            // 이미 고른 관광·식사의 알려진 인원 전체 비용을 먼저 남긴다. 미확인 금액은 예산 충족 근거가 아니다.
            var visits = planned.stream().flatMap(Collection::stream).map(s -> CostEstimator.estimate(s.place()).won())
                    .filter(Objects::nonNull).reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            int party = Math.max(1, Objects.requireNonNullElse(input.partySize(), 1));
            var remaining = input.budget().subtract(visits.multiply(java.math.BigDecimal.valueOf(party)));
            lodgingNightBudget = input.budget().multiply(java.math.BigDecimal.valueOf(LODGING_BUDGET_SHARE))
                    .min(remaining.max(java.math.BigDecimal.ZERO)).divide(java.math.BigDecimal.valueOf(nights), java.math.RoundingMode.HALF_UP).longValue();
        }

        /** 한 밤 예산을 넘는 만큼 숙소를 멀리 있는 것처럼 본다. 가까운 숙소가 모두 비싸면 그대로 고른다. */
        double overBudgetKm(PlaceCandidate lodging) {
            if (lodgingNightBudget == null) return 0;
            java.math.BigDecimal won = CostEstimator.estimate(lodging).won();
            if (won == null) return 0;
            return Math.max(0, won.longValue() - lodgingNightBudget) / (double) WON_PER_LODGING_KM;
        }

        /** 이 여행이 들고 나는 공항·역. 그 둘레는 여행지 지역 밖이어도 찾는다. */
        void useHubs(PlaceCandidate... tripHubs) {
            for (PlaceCandidate h : tripHubs) {
                double[] at = h == null ? null : coordsOf(h);
                if (at != null) hubs.add(at);
            }
        }

        /**
         * 지점 둘레 후보. 여행 도시 범위 밖인 공항·역 둘레(공항 근처 숙소와 그 주변)는 여행지 지역으로 거르면 아무것도
         * 남지 않아 반경으로만 찾는다. 다른 지점은 잘못 연결된 장소가 만든 엉뚱한 중심일 수 있어 지역으로 거른다.
         */
        List<PlaceCandidate> around(SearchRole role, double[] center, double radiusKm, int limit) {
            return outsideTrip(center) && nearHub(center) ? near.searchAround(role, center, radiusKm, limit, 1)
                    : near.search(role, center, radiusKm, limit, 1);
        }

        boolean outsideTrip(double[] at) {
            return at != null && !cities.isEmpty()
                    && cities.stream().noneMatch(c -> kmBetween(at, new double[]{c.lat(), c.lng()})
                    <= cityRangeKm(c, CITY_KM));
        }

        private boolean nearHub(double[] at) {
            return hubs.stream().anyMatch(h -> kmBetween(at, h) <= HUB_AREA_KM);
        }

        PlaceFactsReader.PlaceFact fact(PlaceCandidate c) {
            if (c.placeId() == null) return null;
            if (!facts.containsKey(c.placeId())) {
                facts.put(c.placeId(), factsReader.find(List.of(c.placeId())).get(c.placeId()));
            }
            return facts.get(c.placeId());
        }

        /**
         * 영업시간이 비어 있으면 장소 사실의 휴무 요일을 붙이고, 웹 사실(입장료·마지막 입장·식사 가격)을 후보에 싣는다.
         * 하루 짜기·옮기기·판정이 모두 영업시간으로 휴무를 보고, 비용·마지막 입장은 후보의 사실을 본다.
         */
        PlaceCandidate withClosures(PlaceCandidate c) {
            PlaceFactsReader.PlaceFact f = fact(c);
            if (f == null) return c.visit() == null ? c.withVisit(VisitFacts.NONE) : c;
            String hours = OpeningHoursText.withClosedDays(c.openingHours(), f.closedDays());
            PlaceCandidate withHours = Objects.equals(hours, c.openingHours()) ? c : c.withOpeningHours(hours);
            return withHours.withVisit(conditions == null ? f.visit() : conditions.visitFacts(c.placeId(), f.visit()));
        }

        List<PlaceCandidate> withClosures(Collection<PlaceCandidate> cs) {
            List<Long> missing = cs.stream().map(PlaceCandidate::placeId)
                    .filter(id -> id != null && !facts.containsKey(id)).distinct().toList();
            if (!missing.isEmpty()) {
                Map<Long, PlaceFactsReader.PlaceFact> found = factsReader.find(missing);
                missing.forEach(id -> facts.put(id, found.get(id)));
            }
            return cs.stream().map(this::withClosures).toList();
        }

        static final String ALREADY_VISITED = "이미 간 곳";

        /** 같은 곳을 가리키는 이름을 하나로 모은 키. 대표 장소가 있으면 그 이름이고, 괄호·도시 이름은 뗀다. */
        String canonical(PlaceCandidate c) {
            PlaceFactsReader.PlaceFact f = fact(c);
            String name = f != null && f.partOf() != null && !f.partOf().isBlank() ? f.partOf() : c.displayName();
            return DraftPlaceResolver.queryKey(BRACKETS.matcher(Objects.toString(name, "")).replaceAll(" "), cityNames);
        }

        /** @return 넣지 않을 이유. 넣어도 되면 null */
        String whyNotVisit(PlaceCandidate c, Set<String> visited) {
            PlaceFactsReader.PlaceFact f = fact(c);
            if (f != null && Boolean.FALSE.equals(f.reachable())) return "들어갈 수 없는 곳";
            if (CandidatePolicy.roleOf(c) == CandidatePolicy.Role.TRANSIT) return NOT_A_SIGHT;
            if (f != null && f.notWorthVisiting()) return NOT_A_SIGHT;
            if (visited.contains(canonical(c))) return ALREADY_VISITED;
            return null;
        }

        PlaceCandidate add(Place place) {
            PlaceCandidate existing = byId.get(place.getId());
            if (existing != null) return existing;
            PlaceCandidate c = withClosures(PlaceCandidates.of(place, byId.size() + 1));
            byId.put(place.getId(), c);
            return c;
        }

        PlaceCandidate add(PlaceCandidate c) {
            if (c.placeId() == null) return c;
            PlaceCandidate existing = byId.get(c.placeId());
            // 초안 이름으로 먼저 잡힌 곳도 사용자가 고른 장소면 제외 판정을 건너뛰어야 한다.
            if (existing != null && c.userSelected() && !existing.userSelected()) {
                existing = existing.asUserSelected();
                byId.put(c.placeId(), existing);
            }
            if (existing != null) return existing;
            PlaceCandidate re = withClosures(c.reindexed(byId.size() + 1));
            byId.put(c.placeId(), re);
            return re;
        }

        List<PlaceCandidate> list() {
            return List.copyOf(byId.values());
        }
    }
}
