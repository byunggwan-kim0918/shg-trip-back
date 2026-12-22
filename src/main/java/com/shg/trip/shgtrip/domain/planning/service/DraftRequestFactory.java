package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalogPromoter;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceRegionalRecovery;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.DestinationCatalog;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.place.destination.TownResolver;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.place.service.PlaceService;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.TransportationHub;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.validation.PlaceRegionValidator;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 생성 요청과 입력 보강 결과로 초안 요청을 만든다. 사용자가 화면에서 고른 값(동행·인원·피할 조건·고른 장소·꼭 할 경험)이
 * 문장에서 추론한 값보다 먼저다. 생성과 평가가 같은 변환을 써야 평가한 일정이 운영 일정과 같다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DraftRequestFactory {

    /** 직접 적은 장소 이름이 여행 도시에서 이보다 멀면 다른 지역의 같은 이름이다. */
    private static final double CUSTOM_PLACE_MAX_KM = 100.0;
    private static final int CUSTOM_PLACE_SEARCH_LIMIT = 10;

    private final Destinations destinations;
    private final PlaceRepository placeRepository;
    private final PlaceRegionValidator placeRegionValidator;
    private final TripHubs hubs;
    private final DestinationCatalog destinationCatalog;
    private final TownResolver towns;
    private final PlaceCatalog placeCatalog;
    private final PlaceCatalogPromoter catalogPromoter;
    private final Optional<PlaceRegionalRecovery> recovery;

    /**
     * @param input   사용자가 고른 값을 반영한 입력
     * @param notices 여행자에게 그대로 보일 안내(운전 불가, 찾지 못한 장소). 편집 뒤에도 남는다
     */
    public record Prepared(DraftItineraryPlanner.Request request, VectorEnrichedInput input, List<String> notices) {
    }

    /**
     * @throws BusinessException 여행 도시를 알 수 없거나 장소가 부족한 여행지, 고른 장소가 여행지 밖이거나 직접 적은
     *                           장소를 하나도 찾지 못한 직접 선택 요청
     */
    public Prepared prepare(ItineraryGenerateRequest request, VectorEnrichedInput enriched) {
        List<String> notices = new ArrayList<>();
        // 현재 생성 경로에는 출입구·승강기·환승 전 구간의 접근성 근거가 없다.
        if (ExplicitWishScope.requiresStepFreeAccess(request.description()) || nz(request.requiredExperiences()).stream()
                .anyMatch(x -> ExplicitWishScope.requiresStepFreeAccess(x.text()))) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_PLACE_DATA,
                    "방문지 입구와 환승 구간에서 계단 없이 이동할 수 있는지, 승강기를 이용할 수 있는지 확인할 수 없어 일정을 만들지 않았어요.");
        }
        VectorEnrichedInput chosen = withUserChoices(request, enriched, notices);
        List<String> unlistedAreas = new ArrayList<>();
        TripLayout layout = layoutWithNamedStays(request, chosen);
        LayoutAreas areas = withoutUnlikelyAreas(layoutAreas(layout, chosen, unlistedAreas, notices), request,
                chosen, unlistedAreas, notices);
        VectorEnrichedInput listed = withLayoutRegions(chosen, areas);
        List<Destination> cities = baseCities(areas, chosen);
        if (cities.isEmpty()) {
            log.info("여행 도시를 알 수 없음: country={}, regions={}", listed.country(), listed.regions());
            throw new BusinessException(ErrorCode.INSUFFICIENT_PLACE_DATA, unsupportedMessage(listed));
        }
        requirePlaceData(listed, cities, areas);
        VectorEnrichedInput input = withTownRegions(listed, cities, areas);

        List<Place> selected = selectedPlaces(request, input);
        List<String> unresolved = new ArrayList<>();
        selected.addAll(customPlaces(request, cities, unresolved));
        selected = representativePlaces(selected);
        placeRegionValidator.validate(selected, input);
        selected = collapseSamePlaces(selected);

        List<String> mustDo = new ArrayList<>();
        List<DraftItineraryPlanner.UserWant> wants = new ArrayList<>();
        PlaceCandidate booked = null;
        List<String> extraLodgings = new ArrayList<>();
        for (Place p : selected) {
            PlaceCandidate c = PlaceCandidates.of(p, 0).asUserSelected();
            // 예약 숙소는 하나만 고정한다. 둘째 숙소를 요구로 두면 낮 일정의 방문지가 된다.
            if (CandidatePolicy.roleOf(c) == CandidatePolicy.Role.LODGING) {
                if (booked == null) booked = c;
                else extraLodgings.add(c.displayName());
                continue;
            }
            mustDo.add(c.displayName());
            wants.add(new DraftItineraryPlanner.UserWant(c.displayName(), c.name(), null, c));
        }
        if (!extraLodgings.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "'" + booked.displayName() + "'와 "
                    + quoted(extraLodgings) + "이(가) 함께 선택됐어요. 고정할 숙소 한 곳을 선택하거나 날짜별 숙박 조건을 확인해 주세요.");
        }
        Map<String, String> accepted = new LinkedHashMap<>();
        for (String name : nz(request.acceptedUnmet())) accepted.putIfAbsent(PlaceNames.exactKey(name), name);
        for (String name : unresolved) {
            mustDo.add(name);
            wants.add(new DraftItineraryPlanner.UserWant(name, name, null, null,
                    accepted.containsKey(PlaceNames.exactKey(name)), true, null, null));
        }
        for (ItineraryGenerateRequest.RequiredExperience x : nz(request.requiredExperiences())) {
            String time = timeOf(x.timing(), x.text());
            mustDo.add(x.text() + ("morning".equals(x.timing()) ? " (아침)" : "evening".equals(x.timing()) ? " (저녁)" : ""));
            // 상담에서 이미 선택한 대표 장소와 그 방문의 시각을 따로 배치하지 않는다.
            String area = PlaceNames.exactKey(x.areaKeyword());
            var selectedVisits = wants.stream().filter(w -> w.pinned() != null && w.pinned().userSelected()
                    && w.dish() == null && w.meal() == null && !area.isEmpty()
                    && (area.equals(PlaceNames.exactKey(w.pinned().displayName()))
                    || area.equals(PlaceNames.exactKey(w.pinned().name())))).toList();
            if (time != null && selectedVisits.size() == 1) {
                var previous = selectedVisits.getFirst();
                var timed = new DraftItineraryPlanner.UserWant(x.text(), previous.place(), time, previous.pinned(),
                        previous.accepted(), true, null, null);
                if (previous.time() == null && previous.intent() == null) wants.set(wants.indexOf(previous), timed);
                else if (!previous.equals(timed)) wants.add(timed);
                continue;
            }
            wants.add(new DraftItineraryPlanner.UserWant(x.text(), x.areaKeyword(), time, null,
                    accepted.containsKey(PlaceNames.exactKey(x.text())), x.exactPlace(), null, null));
        }
        var visits = ExplicitWishScope.visits(request.description());
        for (var named : visits.places()) {
            if (destinations.resolveArea(named.name(), input.country()).isPresent()) continue;
            if (named.dish() != null && (named.name().matches(".*(?:근처|주변|일대|시내)")
                    || Set.of("숙소", "맛집", "식당", "카페", "호텔").contains(named.name()))) continue;
            String nameKey = PlaceNames.exactKey(named.name());
            if (named.dish() == null && named.visitText().equals(named.name())
                    && wants.stream().anyMatch(w -> w.requiresIdentity()
                            && nameKey.equals(PlaceNames.exactKey(w.place())))) continue;
            String label = named.visitText();
            if (named.dish() != null) {
                label += "에서 " + (named.meal() == null ? "" : named.meal() + "으로 ") + named.dish();
            }
            // 사용자가 고른 지점과 날짜·메뉴를 같은 방문에 연결한다. 다른 날의 같은 장소는 합치지 않는다.
            var same = wants.stream().filter(w -> w.requiresIdentity() && w.dish() == null && w.meal() == null
                    && w.time() == null && (nameKey.equals(PlaceNames.exactKey(w.place()))
                    || nameKey.equals(PlaceNames.exactKey(w.text()))))
                    .filter(w -> w.text().equals(w.place()) || w.pinned() != null && w.text().equals(w.pinned().displayName()))
                    .toList();
            if (same.size() > 1) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "같은 이름의 장소가 여러 곳이에요. 지점을 확인해 주세요.");
            }
            var intent = ExplicitWishScope.intent(named.visitText(), TripConditions.Intent.Origin.USER_TEXT,
                    named.dish() == null ? TripConditions.Intent.Action.VISIT : TripConditions.Intent.Action.EAT,
                    named.dish() == null ? named.name() : named.dish(), named.name(), List.of());
            if (same.size() == 1) {
                var existing = same.getFirst();
                wants.set(wants.indexOf(existing), new DraftItineraryPlanner.UserWant(label, existing.place(), null,
                        existing.pinned(), existing.accepted(), true, named.dish(), named.meal(), intent));
                mustDo.remove(existing.text());
                mustDo.add(label);
                continue;
            }
            mustDo.add(label);
            wants.add(new DraftItineraryPlanner.UserWant(label, named.name(), null, null,
                    accepted.containsKey(nameKey), true, named.dish(), named.meal(), intent));
        }
        for (var food : ExplicitWishScope.requiredDishes(request.description())) {
            if (wants.stream().anyMatch(w -> !w.requiresIdentity() && PlaceNames.exactKey(w.text())
                    .equals(PlaceNames.exactKey(food.text())) && food.dish().equals(w.dish()))) continue;
            var intent = ExplicitWishScope.intent(food.text(),
                    TripConditions.Intent.Origin.USER_TEXT,
                    TripConditions.Intent.Action.EAT, food.dish(), null, food.options());
            mustDo.add(food.text());
            wants.add(new DraftItineraryPlanner.UserWant(food.text(), null, null, null,
                    accepted.containsKey(PlaceNames.exactKey(food.text())), false, food.dish(), food.meal(), intent));
        }
        List<String> explicitWishLists = visits.lists();
        for (String scope : explicitWishLists) if (!mustDo.contains(scope)) mustDo.add(scope);
        // 지역을 찾지 못했거나 멀다는 판단은 사용자가 누락에 동의했다는 뜻이 아니다.
        for (String area : unlistedAreas) {
            mustDo.add(area);
            wants.add(new DraftItineraryPlanner.UserWant(area, area, null, null, accepted.containsKey(PlaceNames.exactKey(area))));
        }
        // 그대로 두기로 한 요구도 조건에 남겨야 일정에 없는 것이 동의 없이 뺀 것과 구별된다.
        Set<String> recorded = wants.stream().map(w -> PlaceNames.exactKey(w.text())).collect(Collectors.toSet());
        for (String name : accepted.values()) {
            if (recorded.contains(PlaceNames.exactKey(name))) continue;
            wants.add(new DraftItineraryPlanner.UserWant(name, name, timeOf(null, name), null, true));
        }

        TransportationHub hub = input.transportationHub();
        var endpoints = request.endpoints();
        String arrivalName = endpoints == null ? null : endpoints.arrival();
        String departureName = endpoints == null ? null : endpoints.departure();
        Place arrivalHub = hubs.named(arrivalName != null ? arrivalName : hub == null ? null : hub.arrivalHub(), cities, input.regions());
        Place departureHub = hubs.named(departureName != null ? departureName : hub == null ? null : hub.departureHub(), cities, input.regions());
        // 짓는 쪽은 도착 시각이 있어야 도착 허브를, 출발 시각이 있고 차로 돌아가지 않아야 출발 허브를 쓴다.
        Destination lastCity = areas.lastNight(tripNights(input)).orElse(cities.get(cities.size() - 1));
        requireNamedHub(arrivalName, arrivalHub, cities.get(0), cities);
        requireNamedHub(departureName, departureHub, lastCity, cities);
        boolean drivesHome = "car".equals(input.transportPref()) && !hubs.flies(lastCity);
        if (request.arrivalTime() != null) {
            noticeUnusedHub(hub == null ? null : hub.arrivalHub(), arrivalHub, cities.get(0), cities, "도착", notices);
        }
        if (request.departureTime() != null && !drivesHome) {
            noticeUnusedHub(hub == null ? null : hub.departureHub(), departureHub, lastCity, cities, "출발", notices);
        }
        TripExclusions exclusions = new TripExclusions(PlaceRestrictions.of(input.restrictions()),
                AvoidedPlaces.load(placeRepository, request.avoidPlaceIds()),
                FerryAreaFilter.activeTokens(input.ferryOnlyAreas(), input.description(), request.customPlaceNames(),
                        request.avoidPlaceNames(),
                        token -> addressShare(input.regions(), token)),
                displacedBySelection(selected));
        List<DraftItineraryPlanner.Reservation> reservations = reservations(request, input);
        DraftItineraryPlanner.Request draftRequest = new DraftItineraryPlanner.Request(input, null, cities,
                time(request.arrivalTime()), time(request.departureTime()),
                arrivalHub == null ? null : PlaceCandidates.of(arrivalHub, 0),
                departureHub == null ? null : PlaceCandidates.of(departureHub, 0), mustDo, wants, Map.of(), booked,
                exclusions, Map.of(), Set.of(), request.avoidPlaceNames(),
                new DraftItineraryPlanner.Layout(areas.visitAreas(), areas.nights(), areas.transports(),
                        requiredTransfers(request.description(), input, areas.nights(), tripNights(input) + 1),
                        new TripConditions.Endpoints(
                                explicitEndpoint(arrivalName, request.arrivalTime(), arrivalHub),
                                explicitEndpoint(departureName, request.departureTime(), departureHub))),
                reservations, null, explicitWishLists, request.revision() != null, Map.of(), keptDays(request), Map.of(),
                request.consultation() == null ? Map.of() : request.consultation().confirmedIntents());
        return new Prepared(draftRequest, input, notices);
    }

    /** 이전에 직접 선택한 날짜를 새 여행의 일차로 환산한다. 기간 밖의 선택은 저장 관문에서 거부한다. */
    static Map<Long, Set<Integer>> keptDays(ItineraryGenerateRequest request) {
        if (request.revision() == null) return Map.of();
        return request.revision().visits().stream()
                .filter(SavedTripRevision.Visit::keep)
                .filter(v -> !v.date().isBefore(request.startDate()) && !v.date().isAfter(request.endDate()))
                .collect(Collectors.groupingBy(SavedTripRevision.Visit::placeId, Collectors.mapping(
                        v -> Math.toIntExact(ChronoUnit.DAYS.between(request.startDate(), v.date()) + 1),
                        Collectors.toUnmodifiableSet())));
    }

    /**
     * 여행 구성의 지역을 여행지 목록에서 찾은 것.
     *
     * @param visitAreas 들를 지역 가운데 목록에 있는 곳
     * @param nights     밤(1부터)마다 묵을 도시
     * @param stayCities 숙박 계획에 나온 도시. 처음 묵는 순서다. 계획이 없으면 비어 있다
     * @param transports 지역(목록에서 찾은 곳)과 그 이동 방법
     */
    record LayoutAreas(List<Destination> visitAreas, Map<Integer, Destination> nights, List<Destination> stayCities,
                       Map<Destination, String> transports) {

        /** 여행 마지막 밤을 정했으면 그 도시. 출발 허브는 마지막 밤 도시에서 찾는다. */
        Optional<Destination> lastNight(int tripNights) {
            return Optional.ofNullable(nights.get(tripNights));
        }
    }

    /**
     * 여행 구성의 지역을 여행지 목록에서 찾는다. 찾지 못했거나 장소 데이터가 없는 지역과 기간을 넘는 밤은 일정에 반영하지
     * 못하므로 notices에 알린다.
     *
     * @param unlisted 목록에 없는 들를 지역을 채운다
     */
    private static TripConditions.Endpoint explicitEndpoint(String name, String time, Place resolved) {
        return name == null || name.isBlank() || time == null || resolved == null || resolved.getId() == null
                ? null : new TripConditions.Endpoint(resolved.getId(), name);
    }

    List<TripConditions.Transfer> requiredTransfers(String description, VectorEnrichedInput input,
                                                  Map<Integer, Destination> nights, int days) {
        if (description == null) return List.of();
        List<TripConditions.Transfer> transfers = new ArrayList<>();
        for (String part : description.split("[,.!?\\n]| / ")) {
            var transfer = ExplicitWishScope.transfer(part);
            if (transfer == null) continue;
            var scope = WantMatcher.visitScope(transfer.text(), input.startDate(), days);
            var from = transfer.from() == null
                    ? scope.days().size() == 1 ? Optional.ofNullable(nights.get(scope.days().iterator().next() - 1)) : Optional.<Destination>empty()
                    : destinations.resolveArea(transfer.from(), input.country());
            var to = destinations.resolveArea(transfer.to(), input.country());
            if (transfer.from() != null && (from.isEmpty() || to.isEmpty() || from.equals(to))) {
                from = districtNamed(transfer.from(), input).or(() -> destinations.findByName(transfer.from())
                        .filter(d -> d.country().equalsIgnoreCase(input.country())));
                to = districtNamed(transfer.to(), input).or(() -> destinations.findByName(transfer.to())
                        .filter(d -> d.country().equalsIgnoreCase(input.country())));
            }
            if (from.isEmpty() || to.isEmpty() || from.equals(to)) continue;
            var first = DraftItineraryPlanner.areaOf(from.get());
            var second = DraftItineraryPlanner.areaOf(to.get());
            if (scope.days().isEmpty()) transfers.add(new TripConditions.Transfer(transfer.text(), 0, first, second, transfer.rail()));
            else scope.days().forEach(day -> transfers.add(new TripConditions.Transfer(transfer.text(), day, first, second, transfer.rail())));
        }
        return transfers.stream().distinct().toList();
    }

    TripLayout layoutWithNamedStays(ItineraryGenerateRequest request, VectorEnrichedInput input) {
        TripLayout layout = request.layout();
        if ((layout != null && !layout.stays().isEmpty()) || request.revision() != null) return layout;
        var stays = ExplicitWishScope.namedStays(request.description(), name ->
                destinations.resolveArea(name, input.country()).isPresent());
        if (stays.isEmpty()) return layout;
        int requestedNights = stays.stream().mapToInt(TripLayout.Stay::nights).sum();
        if (requestedNights > tripNights(input)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "말한 숙박 일수의 합이 여행 기간보다 길어요. 날짜나 도시별 숙박 일수를 확인해 주세요.");
        }
        if (requestedNights != tripNights(input)) return layout;
        return new TripLayout(layout == null ? List.of() : layout.visitAreas(), stays,
                layout == null ? List.of() : layout.transports());
    }

    LayoutAreas layoutAreas(TripLayout layout, VectorEnrichedInput input, List<String> unlisted, List<String> notices) {
        if (layout == null) return new LayoutAreas(List.of(), Map.of(), List.of(), Map.of());
        String country = input.country();
        List<Destination> visits = new ArrayList<>();
        for (String name : layout.visitAreas()) {
            Optional<Destination> d = destinations.resolveArea(name, country).or(() -> districtNamed(name, input))
                    .or(() -> towns.resolve(name, country));
            if (d.isEmpty()) {
                if (!unlisted.contains(name)) unlisted.add(name);
                notices.add("'" + name + "'은(는) 지역 정보가 없어 장소 이름으로만 찾아 넣어요.");
            } else if (!isDistrict(d.get()) && !hasSights(d.get())) {
                if (!unlisted.contains(name)) unlisted.add(name);
                notices.add("'" + name + "'은(는) 아직 장소 정보가 없어 일정에 넣지 못했어요.");
            } else if (!visits.contains(d.get())) {
                visits.add(d.get());
            }
        }
        int tripNights = tripNights(input);
        Map<Integer, Destination> nights = new LinkedHashMap<>();
        List<Destination> stayCities = new ArrayList<>();
        int night = 1;
        for (TripLayout.Stay stay : layout.stays()) {
            Optional<Destination> d = destinations.resolveArea(stay.area(), country)
                    .or(() -> towns.resolveRegion(stay.area(), country))
                    .or(() -> visits.stream().filter(v -> v.nameKo().equals(stay.area())).findFirst());
            if (night <= tripNights && d.isEmpty()) throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "'" + stay.area() + "' 숙박 지역을 찾지 못했어요. 예약한 숙소나 정확한 지역 이름을 확인해 주세요.");
            int firstNight = night;
            for (int i = 0; i < stay.nights() && night <= tripNights; i++, night++) {
                if (d.isPresent()) nights.put(night, d.get());
            }
            boolean stays = night > firstNight;
            d.filter(city -> stays && !stayCities.contains(city)).ifPresent(stayCities::add);
        }
        boolean noDriving = TripFeasibility.drivingNotAllowed(country);
        Map<Destination, String> transports = new LinkedHashMap<>();
        for (TripLayout.AreaTransport t : layout.transports()) {
            Optional<Destination> d = destinations.resolveArea(t.area(), country)
                    .or(() -> towns.resolve(t.area(), country));
            if (d.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "'" + t.area()
                        + "'에서 지정한 이동수단을 적용할 권역을 찾지 못했어요. 지역 이름을 확인해 주세요.");
            }
            boolean drives = "car".equals(t.mode());
            if (drives && noDriving) {
                notices.add("'" + t.area() + "'은(는) 한국 운전면허로 운전할 수 없어 택시·대중교통으로 다니는 기준으로 짰어요.");
            }
            transports.put(d.get(), drives && noDriving ? "any" : t.mode());
        }
        return new LayoutAreas(visits, nights, stayCities, transports);
    }

    /** 구역으로 볼 장소 수. 이름에 그 지명이 든 장소가 이보다 적으면 우연히 같은 낱말이 든 상호일 수 있다. */
    private static final int DISTRICT_MIN_PLACES = 3;
    /** 구역 반경 상한(km). 도심 번화가·온천 마을 크기다. 이보다 넓게 흩어지면 체인 상호나 흔한 낱말이다. */
    private static final double DISTRICT_MAX_KM = 5;
    /** 중심 가까이 모여야 하는 몫. 같은 이름 체인이 도시 곳곳에 있으면 구역이 아니다. */
    private static final double DISTRICT_CORE_SHARE = 0.6;
    private static final int DISTRICT_SEARCH_LIMIT = 40;

    /**
     * 여행지 목록에 없는 동네("스스키노")를 이름에 그 지명이 든 장소들이 모인 곳으로 잇는다. 구역의 상위 도시는 가장 가까운
     * 여행지다. 이름 낱말만 초안에 넘기면 모델이 빠뜨려도 검사가 알지 못한다.
     */
    private Optional<Destination> districtNamed(String name, VectorEnrichedInput input) {
        String key = PlaceNames.exactKey(name);
        if (key.length() < 2 || input.country() == null || nz(input.regions()).isEmpty()) return Optional.empty();
        String lowered = name.strip().toLowerCase(Locale.ROOT);
        List<double[]> points = placeRepository.searchByKeywordInRegions(PlaceService.escapeLike(lowered), lowered, key,
                        input.regions(), PageRequest.of(0, DISTRICT_SEARCH_LIMIT)).stream()
                .filter(p -> Boolean.TRUE.equals(p.getActive()))
                .filter(p -> PlaceNames.exactKey(p.getName()).contains(key) || PlaceNames.exactKey(p.getNameKo()).contains(key))
                .filter(p -> p.getLatitude() != null && p.getLongitude() != null)
                .map(p -> new double[]{p.getLatitude().doubleValue(), p.getLongitude().doubleValue()})
                .toList();
        Optional<double[]> district = district(points);
        if (district.isEmpty()) return Optional.empty();
        double[] at = district.get();
        String parent = destinations.placement(input.country().trim().toUpperCase(Locale.ROOT), at[0], at[1])
                .map(pl -> pl.destination().name()).orElse(null);
        return Optional.of(new Destination(input.country().trim().toUpperCase(Locale.ROOT), name, name, at[0], at[1],
                at[2], "district", parent, List.of(), List.of()));
    }

    /** 점들이 한 구역에 모였으면 [위도, 경도, 반경 km]. 중심은 중앙값이라 멀리 떨어진 같은 이름 지점에 끌리지 않는다. */
    static Optional<double[]> district(List<double[]> points) {
        if (points.size() < DISTRICT_MIN_PLACES) return Optional.empty();
        double lat = GeoUtils.median(points.stream().map(p -> p[0]).toList());
        double lng = GeoUtils.medianLongitude(points.stream().map(p -> p[1]).toList());
        double[] center = {lat, lng};
        double[] near = points.stream().mapToDouble(p -> GeoUtils.haversine(center, p))
                .filter(km -> km <= DISTRICT_MAX_KM).sorted().toArray();
        if (near.length < DISTRICT_MIN_PLACES || near.length < points.size() * DISTRICT_CORE_SHARE) return Optional.empty();
        return Optional.of(new double[]{lat, lng, Math.max(1.0, near[near.length - 1])});
    }

    static boolean isDistrict(Destination d) {
        return "district".equals(d.kind());
    }

    /**
     * 기간에 비해 넣기 어려운 들를 지역은 지킬 조건에서 빼고 초안에 넣어 볼 것으로만 둔다. 조건으로 두면 편집 한 번을 쓰고도
     * 저장이 거절된다. 대화가 같은 판정({@link TripFeasibility#areaOverload})으로 먼저 되묻는다.
     */
    private static LayoutAreas withoutUnlikelyAreas(LayoutAreas areas, ItineraryGenerateRequest request,
                                                    VectorEnrichedInput input, List<String> hints, List<String> notices) {
        Optional<TripFeasibility.AreaOverload> overload = TripFeasibility.areaOverload(areas.visitAreas(),
                areas.stayCities(), input.startDate(), input.endDate(), time(request.arrivalTime()),
                time(request.departureTime()), input.transportPref());
        if (overload.isEmpty()) return areas;
        for (Destination d : overload.get().unlikely()) {
            hints.add(d.nameKo());
            notices.add(overload.get().far().contains(d)
                    ? "'" + d.nameKo() + "'은(는) 묵는 곳에서 멀어 당일로 다녀오기 어려워요. 일정에 넣지 못하면 알려 드릴게요."
                    : "들를 곳이 기간에 비해 많아 '" + d.nameKo() + "'은(는) 일정에 넣지 못할 수 있어요.");
        }
        List<Destination> kept = areas.visitAreas().stream().filter(d -> !overload.get().unlikely().contains(d)).toList();
        return new LayoutAreas(kept, areas.nights(), areas.stayCities(), areas.transports());
    }

    private boolean hasSights(Destination d) {
        if (TownResolver.isTown(d)) return towns.rolesWithin(d).getOrDefault("SIGHT", 0L) > 0;
        for (Object[] row : placeRepository.countRolesByCountryAndRegions(d.country(), List.of(d.name()))) {
            if ("SIGHT".equals(String.valueOf(row[0])) && ((Number) row[1]).longValue() > 0) return true;
        }
        return false;
    }

    private static int tripNights(VectorEnrichedInput input) {
        return (int) ChronoUnit.DAYS.between(input.startDate(), input.endDate());
    }

    /**
     * 숙박 계획이 모든 밤을 정했으면 묵는 도시만 기준 도시다. 들르는 근교(비에이)를 따로 도시로 두면 묵지 않는 도시에 날이
     * 배정된다. 일부 밤만 정했으면 보강이 고른 도시도 남긴다.
     *
     * @param enriched 말한 지역을 더하기 전의 입력. 더한 뒤로 고르면 들르기만 하는 근교도 도시가 된다
     */
    private List<Destination> baseCities(LayoutAreas areas, VectorEnrichedInput enriched) {
        if (areas.stayCities().isEmpty()) return citiesOf(enriched);
        if (areas.nights().size() >= tripNights(enriched)) return areas.stayCities();
        List<Destination> out = new ArrayList<>(areas.stayCities());
        citiesOf(enriched).stream().filter(c -> !out.contains(c)).forEach(out::add);
        return out;
    }


    /** 말한 지역을 검색 지역에 더한다. 보강이 고른 지역만 쓰면 말한 지역의 장소를 찾지 못한다. */
    private static VectorEnrichedInput withLayoutRegions(VectorEnrichedInput input, LayoutAreas areas) {
        Set<String> regions = new LinkedHashSet<>(nz(input.regions()));
        areas.visitAreas().forEach(d -> regions.add(isDistrict(d) ? d.parent() : d.name()));
        regions.remove(null);
        areas.stayCities().forEach(d -> regions.add(d.name()));
        areas.transports().keySet().forEach(d -> regions.add(d.name()));
        return regions.size() == nz(input.regions()).size() ? input : input.withRegions(List.copyOf(regions));
    }

    /**
     * 말한 공항·역을 찾지 못했거나 그 도시의 허브가 아니면 짓는 단계가 대표 허브로 바꾼다. 바꾼 사실을 알리지 않으면 여행자는
     * 말한 곳에서 출발하는 일정으로 안다.
     */
    private static void requireNamedHub(String name, Place found, Destination city, List<Destination> cities) {
        if (name == null) return;
        if (found == null || !DraftItineraryPlanner.servesCity(PlaceCandidates.of(found, 0), city, cities)) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_PLACE_DATA,
                    "지정한 교통 거점 '" + name + "'의 위치를 해당 여행 권역에서 확인할 수 없어요. 현지 정식 이름이나 승하차 지점을 확인해 주세요.");
        }
    }

    private static void noticeUnusedHub(String named, Place found, Destination city, List<Destination> cities,
                                        String which, List<String> notices) {
        if (named == null || named.isBlank()) return;
        if (found != null && DraftItineraryPlanner.servesCity(PlaceCandidates.of(found, 0), city, cities)) return;
        notices.add("말씀하신 " + which + " '" + named + "'을(를) " + city.nameKo()
                + "에서 찾지 못해 여행지 대표 공항·역 기준으로 짰어요.");
    }

    /** 동행·인원·피할 조건은 화면에서 고른 값을 쓴다. 인원을 안 줬으면 동행에서 정해지는 인원만 쓴다. */
    private static VectorEnrichedInput withUserChoices(ItineraryGenerateRequest request, VectorEnrichedInput enriched,
                                                       List<String> notices) {
        VectorEnrichedInput.CompanionType chosen = VectorEnrichedInput.companionOf(request.companion());
        VectorEnrichedInput input = enriched.withRestrictions(request.restrictions()).withCompanion(chosen,
                request.partySize() != null ? request.partySize() : VectorEnrichedInput.defaultPartySize(chosen));
        if (request.transportPref() != null && !"any".equals(request.transportPref())) {
            input = input.withTransportPref(request.transportPref());
        }
        // 이전 대화 기록은 확정한 대중교통 선택을 설명에만 보존한 경우가 있다.
        if ("any".equals(input.transportPref()) && request.description() != null
                && Arrays.stream(request.description().split(" / ")).map(String::trim)
                .anyMatch("이동: 대중교통(차 없음)"::equals)) input = input.withTransportPref("transit");
        if (!"car".equals(input.transportPref()) || input.country() == null) return input;
        String country = input.country().trim().toUpperCase(Locale.ROOT);
        if (!TripFeasibility.drivingNotAllowed(country)) return input;
        notices.add(Destinations.countryNameKo(country) + "은 한국 운전면허로 운전할 수 없어 택시·차량 호출로 다니는 기준으로 짰어요.");
        return input.withTransportPref("any");
    }

    /**
     * 보강이 정한 지역의 도시. 해외는 함께 고른 상위 여행지가 있으면 근교 여행지(오사카와 교토의 교토)를 그 도시의 권역으로
     * 본다. 근교마다 도시로 두면 당일치기한 날마다 숙소를 옮긴다.
     */
    List<Destination> citiesOf(VectorEnrichedInput input) {
        String country = input.country() == null || input.country().isBlank() ? null : input.country().trim();
        List<Destination> found = new ArrayList<>();
        for (String region : nz(input.regions())) {
            Optional<Destination> d = destinations.find(region)
                    .filter(direct -> country == null || country.equalsIgnoreCase(direct.country()))
                    .or(() -> destinations.resolveArea(region, country))
                    .or(() -> towns.resolveRegion(region, country));
            if (d.isEmpty() || country != null && !country.equalsIgnoreCase(d.get().country())) continue;
            if (found.stream().noneMatch(f -> f.name().equals(d.get().name()))) found.add(d.get());
        }
        Set<String> names = found.stream().map(Destination::name).collect(Collectors.toSet());
        return found.stream().filter(d -> !hasAncestorIn(d, names)).toList();
    }

    private boolean hasAncestorIn(Destination d, Set<String> names) {
        Set<String> seen = new HashSet<>();
        String parent = d.parent();
        while (parent != null && seen.add(parent)) {
            if (names.contains(parent)) return true;
            parent = destinations.find(parent).map(Destination::parent).orElse(null);
        }
        return false;
    }

    /**
     * 장소가 거의 없는 여행지는 모델이 쓴 이름을 이을 곳이 없어 빈 날이 생긴다. 근교 여행지만 고른 해외 요청은 상위 도시를
     * 함께 고르라고 안내한다.
     */
    private void requirePlaceData(VectorEnrichedInput input, List<Destination> cities, LayoutAreas areas) {
        List<Destination> townsInTrip = cities.stream().filter(TownResolver::isTown).toList();
        long days = ChronoUnit.DAYS.between(input.startDate(), input.endDate()) + 1;
        var roles = activeRoles(input, townsInTrip);
        var missing = TripFeasibility.missingRoles(roles, days);
        if (missing.isEmpty()) return;
        // 승격 상한보다 많이 부족하면 일부만 쓰고도 필연적으로 거부된다.
        if (recovery.isPresent() && input.country() != null && !input.country().isBlank()
                && missing.values().stream().mapToInt(Integer::intValue).sum() <= PlaceRegionalRecovery.MAX_NEW_PLACES) {
            List<Destination> targets = java.util.stream.Stream.concat(cities.stream(), areas.visitAreas().stream())
                    .filter(d -> input.country().equalsIgnoreCase(d.country())).distinct().toList();
            List<Destination> stays = (areas.stayCities().isEmpty() ? cities : areas.stayCities()).stream()
                    .filter(d -> input.country().equalsIgnoreCase(d.country())).distinct().toList();
            if (!targets.isEmpty()) {
                recovery.get().recover(targets, stays, Map.copyOf(missing));
                roles = activeRoles(input, townsInTrip);
                if (TripFeasibility.enoughPlaceData(roles, days)) return;
            }
        }
        log.info("여행지 장소 부족: regions={}, 목록 밖 여행지={}, 역할별={}", input.regions(),
                townsInTrip.stream().map(Destination::name).toList(), roles);
        throw new BusinessException(ErrorCode.INSUFFICIENT_PLACE_DATA,
                townsInTrip.isEmpty() ? sparseMessage(input) : unsupportedMessage(input));
    }

    private Map<String, Long> activeRoles(VectorEnrichedInput input, List<Destination> townCities) {
        String country = Objects.toString(input.country(), "").strip().toUpperCase(Locale.ROOT);
        List<String> regions = nz(input.regions());
        if (!townCities.isEmpty()) {
            return towns.rolesInTrip(country, regions, townCities);
        }
        Map<String, Long> roles = new LinkedHashMap<>();
        for (Object[] row : placeRepository.countRolesByCountryAndRegions(country, regions)) {
            roles.put(String.valueOf(row[0]), ((Number) row[1]).longValue());
        }
        return roles;
    }

    /**
     * 목록 밖 여행지 둘레 장소의 지역 값을 검색 지역에 더한다. 그 장소는 시도·광역 지역 값으로 적재돼 있어 여행지 이름으로는
     * 찾지 못한다. 검색은 여행지 중심과 반경으로 다시 좁힌다.
     */
    private VectorEnrichedInput withTownRegions(VectorEnrichedInput input, List<Destination> cities, LayoutAreas areas) {
        Set<Destination> all = new LinkedHashSet<>(cities);
        all.addAll(areas.visitAreas());
        all.addAll(areas.stayCities());
        all.addAll(areas.transports().keySet());
        Set<String> regions = new LinkedHashSet<>(nz(input.regions()));
        all.stream().filter(TownResolver::isTown).forEach(t -> regions.addAll(towns.regionsAround(t)));
        return regions.size() == nz(input.regions()).size() ? input : input.withRegions(List.copyOf(regions));
    }

    /**
     * 일정을 만들 수 없는 여행지가 사전에 있으면 준비 중인지, 이름만 아는 곳인지 알리고 요청을 남긴다.
     * 사전에도 없으면 기본 안내다.
     */
    String unsupportedMessage(VectorEnrichedInput input) {
        for (String region : nz(input.regions())) {
            Optional<DestinationCatalog.Entry> entry = destinationCatalog.lookup(region, input.country())
                    .filter(e -> e.status() != DestinationCatalog.Status.ACTIVE);
            if (entry.isEmpty()) continue;
            destinationCatalog.recordRequest(entry.get().key());
            String name = entry.get().shownName();
            return entry.get().status() == DestinationCatalog.Status.PREPARING
                    ? "'" + name + "'은(는) 아직 장소 정보를 모으는 중이라 일정을 만들 수 없어요."
                    : "'" + name + "'은(는) 아직 일정을 만들 수 없는 여행지예요. 가까운 큰 도시와 함께 넣어 보세요.";
        }
        return ErrorCode.INSUFFICIENT_PLACE_DATA.getMessage();
    }

    String sparseMessage(VectorEnrichedInput input) {
        for (String region : nz(input.regions())) {
            Optional<Destination> parent = destinations.find(region).map(Destination::parent).flatMap(destinations::find);
            if (parent.isPresent() && !input.regions().contains(parent.get().name())) {
                String child = destinations.find(region).map(Destination::nameKo).orElse(region);
                return "'" + child + "'만으로는 장소가 적어 일정을 만들기 어려워요. '" + parent.get().nameKo()
                        + "'까지 함께 넣어 다시 요청해 주세요.";
            }
        }
        return ErrorCode.INSUFFICIENT_PLACE_DATA.getMessage();
    }

    private double addressShare(List<String> regions, String token) {
        long all = placeRepository.countActiveByRegions(nz(regions));
        return all == 0 ? 0 : (double) placeRepository.countActiveByRegionsAndAddressContaining(regions, token) / all;
    }

    private List<DraftItineraryPlanner.Reservation> reservations(ItineraryGenerateRequest request,
                                                                   VectorEnrichedInput input) {
        var specs = nz(request.reservations());
        List<Long> ids = specs.stream().map(r -> r.placeId()).filter(Objects::nonNull).distinct().toList();
        Map<Long, Place> places = placesByRequestedId(ids, input);
        placeRegionValidator.validate(List.copyOf(places.values()), input);
        return specs.stream().map(spec -> {
            Place place = places.get(spec.placeId());
            PlaceCandidate candidate = place == null ? null : PlaceCandidates.of(place, 0).asUserSelected();
            return new DraftItineraryPlanner.Reservation(spec, candidate);
        }).toList();
    }

    /** 검색 뒤 삭제된 장소는 이름을 알 수 없어 개수로 알린다. 화면의 임시 장소(음수 id)는 고른 장소가 아니다. */
    private List<Place> selectedPlaces(ItineraryGenerateRequest request, VectorEnrichedInput input) {
        List<Long> ids = nz(request.selectedPlaceIds()).stream().filter(id -> id != null && id > 0).distinct().toList();
        Map<Long, Place> found = placesByRequestedId(ids, input);
        if (found.size() < ids.size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "선택한 장소 " + ids.stream()
                    .filter(id -> !found.containsKey(id)).toList() + "을(를) 찾을 수 없어요. 장소를 확인하고 다시 선택해 주세요.");
        }
        return new ArrayList<>(found.values());
    }

    private Map<Long, Place> placesByRequestedId(List<Long> ids, VectorEnrichedInput input) {
        Map<Long, Place> found = new LinkedHashMap<>();
        if (ids.isEmpty()) return found;
        placeRepository.findAllById(ids).forEach(p -> found.put(p.getId(), p));
        for (long id : ids) {
            Place current = found.get(id);
            if (current != null && !"catalog".equals(current.getDeactivatedReason())) continue;
            placeCatalog.findArchived(id, input.country()).flatMap(candidate -> {
                placeRegionValidator.validate(List.of(Place.builder().name(candidate.name()).region(candidate.region()).build()), input);
                return catalogPromoter.promote(candidate);
            }).ifPresent(place -> found.put(id, place));
        }
        return found;
    }

    /**
     * 직접 적은 장소 이름을 DB에서만 찾는다. 외부 검색 결과는 Maps 약관 3.2.3(a)상 보관할 수 없다. 같은 이름의 다른 지역
     * 가게를 막으려고 여행 도시에 가장 가까운 하나를 쓴다.
     */
    private List<Place> customPlaces(ItineraryGenerateRequest request, List<Destination> cities, List<String> unresolved) {
        List<Place> out = new ArrayList<>();
        for (String raw : nz(request.customPlaceNames())) {
            if (raw == null || raw.isBlank()) continue;
            String name = raw.trim();
            String key = PlaceNames.exactKey(name);
            Place best = null;
            double bestKm = CUSTOM_PLACE_MAX_KM;
            for (Destination city : cities) {
                for (Place p : placeRepository.findActiveByNameLikeNearest(name, key,
                        city.lat(), city.lng(),
                        PageRequest.of(0, CUSTOM_PLACE_SEARCH_LIMIT))) {
                    if (!key.equals(PlaceNames.exactKey(p.getName())) && !key.equals(PlaceNames.exactKey(p.getNameKo()))) {
                        continue;
                    }
                    double km = GeoUtils.haversine(city.lat(), city.lng(), p.getLatitude().doubleValue(),
                            p.getLongitude().doubleValue());
                    if (km < bestKm) {
                        bestKm = km;
                        best = p;
                    }
                }
            }
            if (best == null) unresolved.add(name);
            else out.add(best);
        }
        boolean manual = request.mode() == ItineraryGenerateRequest.PlanningMode.MANUAL;
        if (manual && nz(request.selectedPlaceIds()).isEmpty() && out.isEmpty() && !unresolved.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "직접 입력한 장소를 하나도 찾지 못했습니다. 장소명을 확인하거나 검색으로 선택해주세요.");
        }
        return out;
    }

    /** 기존 선택이 가리키는 SAME 별칭도 대표 장소의 영업·가격 사실을 사용한다. PART 시설은 독립 방문이다. */
    private List<Place> representativePlaces(List<Place> selected) {
        Set<Long> ids = selected.stream().map(Place::samePlaceRepresentativeId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) return selected;
        Map<Long, Place> representatives = placeRepository.findAllById(ids).stream()
                .filter(p -> Boolean.TRUE.equals(p.getActive()) && p.getMergedIntoId() == null)
                .collect(Collectors.toMap(Place::getId, p -> p));
        return selected.stream().map(p -> representatives.getOrDefault(p.samePlaceRepresentativeId(), p)).toList();
    }

    /** 같은 곳(SAME)의 여러 행을 함께 골랐으면 한 행만 남긴다. 대표 행을 골랐으면 그 행, 아니면 먼저 고른 행이다. */
    static List<Place> collapseSamePlaces(List<Place> selected) {
        Map<Long, Place> byPlace = new LinkedHashMap<>();
        for (Place p : selected) {
            Long key = Objects.requireNonNullElse(p.samePlaceRepresentativeId(), p.getId());
            Place kept = byPlace.get(key);
            if (kept == null || (key.equals(p.getId()) && !key.equals(kept.getId()))) byPlace.put(key, p);
        }
        if (byPlace.size() == selected.size()) return selected;
        return selected.stream().filter(byPlace::containsValue).toList();
    }

    /** 고른 행이 합쳐져 있는 큰 장소. 함께 넣으면 같은 곳을 두 번 간다. 큰 장소도 함께 골랐으면 빼지 않는다. */
    static Set<Long> displacedBySelection(List<Place> selected) {
        Set<Long> selectedIds = selected.stream().map(Place::getId).collect(Collectors.toSet());
        return selected.stream().map(Place::getMergedIntoId)
                .filter(id -> id != null && !selectedIds.contains(id))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** 일출을 말한 아침 경험은 해 뜨기 전에 닿아야 한다. */
    static String timeOf(String timing, String text) {
        if ("morning".equals(timing)) return Objects.toString(text, "").contains("일출") ? "sunrise" : "morning";
        return "evening".equals(timing) ? "evening" : null;
    }

    private static LocalTime time(String hhmm) {
        return hhmm == null || hhmm.isBlank() ? null : LocalTime.parse(hhmm.trim());
    }

    private static String quoted(List<String> names) {
        return names.stream().map(n -> "'" + n + "'").collect(Collectors.joining(", "));
    }

    private static <T> List<T> nz(List<T> list) {
        return list == null ? List.of() : list;
    }
}
