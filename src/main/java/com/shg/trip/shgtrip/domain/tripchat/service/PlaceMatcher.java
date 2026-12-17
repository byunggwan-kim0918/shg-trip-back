package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.place.dto.PlaceResponse;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.place.service.PlaceService;
import com.shg.trip.shgtrip.domain.planning.service.PlaceCategoryConstants;
import com.shg.trip.shgtrip.domain.planning.service.PlaceIdentity;
import com.shg.trip.shgtrip.domain.planning.service.WantMatcher;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Item;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.PlaceMatch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;

/**
 * 대화에서 나온 숙소·장소 이름을 DB 장소에 맞춘다. 생성기가 일정에 넣거나 빼기를 보장하는 것은 장소 id로 받은 장소뿐이다.
 * 애매하면 맞추지 않는다. 엉뚱한 장소가 고정되는 것보다 참고로 남는 편이 낫다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlaceMatcher {

    private enum MatchUse { ANCHOR, AVOID, SUGGESTION }

    private static final int SEARCH_SIZE = 5;
    private static final int MIN_CONTAINED_NAME = 3;
    /** 이것만 남는 이름("야시장", "박물관")은 특정 장소가 아니다. "동문시장"·"국립중앙박물관"은 특정 장소다. */
    private static final List<String> GENERIC_SUFFIXES = List.of(
            "야시장", "시장", "박물관", "미술관", "해수욕장", "해변", "바다", "공원", "카페", "맛집", "식당", "호텔",
            "숙소", "전망대", "투어", "체험", "온천", "스파", "사찰", "성당", "거리", "골목", "케이블카");

    private final PlaceService placeService;
    private final Destinations destinations;
    private final PlaceFactsReader factsReader;

    /** 여행자가 말한 지역 이름을 그 나라 여행지로. 생성의 지역 해석과 같은 판정이다. */
    public Optional<Destination> areaOf(String name, String country) {
        return destinations.resolveArea(name, country);
    }

    /** {@link #suggestions}에서 여행지 밖에는 있는 장소의 표시. */
    public static final String ELSEWHERE = "";

    public static String key(DraftField field, String text) {
        return field.name() + "|" + TextNormalizer.key(text);
    }

    /** 다시 맞출지 판단하는 값. 여행지나 정해둔 것이 바뀔 때만 DB를 조회한다. */
    /**
     * 장소를 찾을 여행지. 묶음 여행지("홋카이도")는 목록에 없어 그 이름만으로는 찾을 지역이 없으므로 들를 지역을 함께 쓴다.
     */
    public static String scope(Draft draft) {
        String destination = draft.value(DraftField.DESTINATION);
        List<String> areas = TripRequestMapper.visitAreas(draft);
        if (areas.isEmpty()) return destination;
        return destination == null ? String.join("·", areas) : destination + "·" + String.join("·", areas);
    }

    public static String signature(Draft draft) {
        List<String> parts = new ArrayList<>();
        parts.add(String.valueOf(scope(draft)));
        parts.add(String.valueOf(TripRequestMapper.userValue(draft, DraftField.LODGING_STATE)));
        parts.add(String.valueOf(TripRequestMapper.userValue(draft, DraftField.LODGING)));
        TripRequestMapper.userItems(draft, DraftField.MUST_VISIT).forEach(i -> parts.add("m:" + i.text()));
        TripRequestMapper.userItems(draft, DraftField.BOOKED).forEach(i -> parts.add("b:" + i.text()));
        TripRequestMapper.userItems(draft, DraftField.AVOID_PLACES).forEach(i -> parts.add("a:" + i.text()));
        return String.join("|", parts);
    }

    /** 사용자가 말한 이름만 맞춘다. 모델이 추론한 장소는 일정에 고정하지 않는다. */
    public Map<String, PlaceMatch> match(Draft draft) {
        Map<String, PlaceMatch> out = new LinkedHashMap<>();
        String destination = scope(draft);
        // 여행지가 정해지면 signature가 바뀌어 다시 찾는다. 그 전에는 전국 검색 결과를 고정하지 않는다.
        if (destination == null || destination.isBlank()) return Map.of();
        String lodging = TripRequestMapper.userValue(draft, DraftField.LODGING);
        if (lodging != null && "booked".equals(TripRequestMapper.userValue(draft, DraftField.LODGING_STATE))) {
            find(lodging, destination, MatchUse.ANCHOR).ifPresent(m -> out.put(key(DraftField.LODGING, lodging), m));
        }
        for (DraftField field : List.of(DraftField.MUST_VISIT, DraftField.BOOKED, DraftField.AVOID_PLACES)) {
            MatchUse use = field == DraftField.AVOID_PLACES ? MatchUse.AVOID : MatchUse.ANCHOR;
            for (Item item : TripRequestMapper.userItems(draft, field)) {
                var found = find(item.text(), destination, use);
                if (found.isEmpty() && field == DraftField.MUST_VISIT && destinationRegions(destination).size() == 1) {
                    found = cityOf(destination).flatMap(city -> municipalSight(item.text(), city));
                }
                found.ifPresent(m -> out.put(key(field, item.text()), m));
            }
        }
        Map<Long, PlaceFactsReader.PlaceFact> facts = factsReader.find(out.values().stream()
                .map(PlaceMatch::placeId).filter(java.util.Objects::nonNull).distinct().toList());
        out.replaceAll((k, m) -> new PlaceMatch(m.placeId(), m.name(), m.major(), m.openingHours(),
                facts.containsKey(m.placeId()) ? facts.get(m.placeId()).closedDays() : null,
                facts.containsKey(m.placeId()) ? facts.get(m.placeId()).visit().closures() : List.of()));
        return out;
    }

    /**
     * 꼭 가고 싶다고 했는데 데이터에서 찾지 못한 곳마다 여행지 안에서 이름이 가장 비슷한 관광지. 다른 도시에서는
     * 찾아지는 곳은 데이터에 없는 것이 아니라 여행지와 맞지 않는 것이라 {@link #ELSEWHERE}로 표시한다.
     *
     * @param matched {@link #match} 결과
     */
    public Map<String, String> suggestions(Draft draft, Map<String, PlaceMatch> matched) {
        Map<String, String> out = new LinkedHashMap<>();
        String destination = scope(draft);
        Set<String> regions = destination == null ? Set.of() : destinationRegions(destination);
        if (regions.isEmpty()) return out;
        for (Item item : TripRequestMapper.userItems(draft, DraftField.MUST_VISIT)) {
            String k = key(DraftField.MUST_VISIT, item.text());
            if (matched.containsKey(k)) continue;
            if (find(item.text(), null).isPresent()) {
                out.put(k, ELSEWHERE);
                continue;
            }
            try {
                placeService.searchPlacesInRegions(item.text().strip(), regions, SEARCH_SIZE).stream()
                        .filter(p -> "ATTRACTION".equals(PlaceCategoryConstants.majorCategory(p.category())))
                        .findFirst()
                        .ifPresent(p -> out.put(k, p.nameKo() != null && !p.nameKo().isBlank() ? p.nameKo() : p.name()));
            } catch (Exception e) {
                log.warn("비슷한 장소 찾기 실패: {}", e.getMessage());
            }
        }
        return out;
    }

    java.util.Optional<PlaceMatch> find(String name, String destination) {
        return find(name, destination, false);
    }

    /**
     * 같은 이름이 여러 도시에 있으면 전국 검색 상위에 여행지 행이 들지 않아 여행지 지역 안에서 먼저 찾는다.
     *
     * @param avoiding 지역 이름("해운대")이 같은 이름 가게나 이름 일부가 겹치는 가게에 맞춰지면 안내와 결과가 어긋난다.
     */
    java.util.Optional<PlaceMatch> find(String name, String destination, boolean avoiding) {
        return find(name, destination, avoiding ? MatchUse.AVOID : MatchUse.SUGGESTION);
    }

    private Optional<PlaceMatch> find(String name, String destination, MatchUse use) {
        PlaceMatch nonSight = null;
        Map<String, List<PlaceResponse>> searched = new java.util.HashMap<>();
        String place = WantMatcher.withoutTimeWords(name);
        List<String> names = place.isBlank() || place.equals(name.strip()) ? PlaceNames.variants(name)
                : java.util.stream.Stream.concat(PlaceNames.variants(place).stream(),
                PlaceNames.variants(name).stream()).distinct().toList();
        // 같은 이름을 먼저 본다. 이름을 담기만 한 딸린 시설("경포해변 중앙광장")이 별칭 이름의 본래 장소를 가린다.
        for (String variant : names) {
            var found = findExactly(variant, destination, true, searched);
            if (found.isEmpty()) continue;
            var choice = unique(found, use);
            if (choice.isEmpty()) return Optional.empty();
            var match = choice.get();
            if ("ATTRACTION".equals(match.major())) return Optional.of(match);
            if (nonSight == null) nonSight = match;
        }
        if (nonSight != null || use == MatchUse.AVOID) return Optional.ofNullable(nonSight);
        var city = cityOf(destination);
        if (city.isPresent()) {
            String cityName = city.get().nameKo();
            if (place.startsWith(cityName + " ")) {
                var municipal = findExactly(cityName + "시" + place.substring(cityName.length()), destination, true, searched);
                if (!municipal.isEmpty()) return unique(municipal, use);
            }
            for (String alias : PlaceNames.spellingVariants(place, "JP".equalsIgnoreCase(city.get().country()))) {
                var hit = findExactly(alias, destination, true, searched);
                if (!hit.isEmpty()) return unique(hit, use);
            }
        }
        if (use != MatchUse.SUGGESTION) return Optional.empty();
        for (String variant : names) {
            var found = findExactly(variant, destination, false, searched);
            if (!found.isEmpty()) return Optional.of(found.getFirst());
        }
        return Optional.empty();
    }

    /** 이름이 짧거나 총칭어("카페")면 찾지 않는다. 찾지 않은 이름을 데이터에 없다고 말하면 안 된다. */
    static boolean searchable(String name) {
        String query = TextNormalizer.key(name);
        return query.length() >= 2 && !isGeneric(query);
    }

    /**
     * 조회가 실패하면 예외를 그대로 낸다. 빈 결과로 바꾸면 일시 장애를 데이터에 없다고 판정한다.
     *
     * @param strict   같은 이름이나 이름 뒤에 종류만 붙은 관광지("광안리해수욕장")만 맞춘다
     * @param searched 같은 질의를 다시 조회하지 않게 결과를 담아 둔다
     */
    private List<PlaceMatch> findExactly(String name, String destination, boolean strict,
                                          Map<String, List<PlaceResponse>> searched) {
        String query = TextNormalizer.key(name);
        if (!searchable(name)) return List.of();
        Set<String> regions = destination == null ? Set.of() : destinationRegions(destination);
        if (!regions.isEmpty()) {
            var inRegion = pick(searched.computeIfAbsent("r|" + name,
                    k -> placeService.searchPlacesInRegions(name.strip(), regions, SEARCH_SIZE)), query, destination, regions, strict);
            // 같은 권역에 동명 지점이 여럿이면 전국 검색의 짧은 결과로 하나를 확정하지 않는다.
            if (!inRegion.isEmpty()) return inRegion;
        }
        return pick(searched.computeIfAbsent("n|" + name,
                        k -> placeService.searchPlaces(name.strip(), PageRequest.of(0, SEARCH_SIZE)).getContent()),
                query, destination, regions, strict);
    }

    private List<PlaceMatch> pick(List<PlaceResponse> results, String query, String destination,
                                  Set<String> regions, boolean strict) {
        Map<Long, PlaceMatch> matches = new LinkedHashMap<>();
        for (PlaceResponse p : results) {
            String placeName = TextNormalizer.key(p.name());
            String placeNameKo = TextNormalizer.key(p.nameKo());
            if (!sameName(placeName, query) && !sameName(placeNameKo, query)) continue;
            String major = PlaceCategoryConstants.majorCategory(p.category());
            boolean exact = isExact(p.name(), p.region(), p.address(), query)
                    || isExact(p.nameKo(), p.region(), p.address(), query);
            // 예약 숙소의 이름 뒤에 여행지명만 붙은 표기는 허용하되 별관·지점명은 생략하지 않는다.
            if (!exact && "LODGING".equals(major) && destination != null) {
                exact = cityOf(destination).filter(city -> p.region() == null
                                ? inDestination(p.address(), city.nameKo()) : city.name().equals(p.region()))
                        .map(city -> query + TextNormalizer.key(city.nameKo()))
                        .filter(full -> full.equals(placeName) || full.equals(placeNameKo)).isPresent();
            }
            boolean kindSuffix = "ATTRACTION".equals(major)
                    && (endsWithKind(placeName, query) || endsWithKind(placeNameKo, query));
            if (strict && !exact && !kindSuffix) continue;
            if (p.id() == null) continue;
            if (!regions.isEmpty() && p.region() != null && !p.region().isBlank()) {
                if (!regions.contains(p.region())) continue;
            } else if (destination != null && !matchesDestination(p, destination)) continue;
            String shown = p.nameKo() != null && !p.nameKo().isBlank() ? p.nameKo() : p.name();
            PlaceMatch match = new PlaceMatch(p.id(), shown, major, p.openingHours(), null);
            matches.putIfAbsent(match.placeId(), match);
        }
        return List.copyOf(matches.values());
    }

    private Optional<PlaceMatch> municipalSight(String name, Destination city) {
        String full = PlaceIdentity.qualifiedKey(name, city);
        if (full.isEmpty()) return Optional.empty();
        var matches = placeService.localSights(full, city.country(), city.name()).stream()
                .filter(p -> PlaceIdentity.qualifiedSight(full, city, p.getName(), p.getAddress())
                        || full.equals(PlaceNames.exactKey(p.getName()))).limit(2).toList();
        if (matches.size() != 1) return Optional.empty();
        var place = matches.getFirst();
        return Optional.of(new PlaceMatch(place.getId(), place.getName(), "ATTRACTION", place.getOpeningHours(), null));
    }

    private static Optional<PlaceMatch> unique(List<PlaceMatch> matches, MatchUse use) {
        if (matches.size() == 1) return Optional.of(matches.getFirst());
        if (use == MatchUse.ANCHOR) return Optional.empty();
        var sights = matches.stream().filter(m -> "ATTRACTION".equals(m.major())).toList();
        return sights.size() == 1 ? Optional.of(sights.getFirst()) : Optional.empty();
    }

    /** "용지봉 (634m)"·"강릉 경포대"도 "용지봉"·"경포대"와 같은 이름이다. */
    private boolean isExact(String placeName, String region, String address, String query) {
        if (placeName == null || placeName.isBlank()) return false;
        return TextNormalizer.key(placeName).equals(query)
                || TextNormalizer.key(PlaceIdentity.bareName(placeName, region)).equals(query)
                || startsWithAddressDistrict(placeName, address, query)
                || region != null && destinations.find(region).map(Destination::nameKo)
                .filter(city -> placeName.startsWith(city + " "))
                .map(city -> TextNormalizer.key(placeName.substring(city.length())).equals(query)).orElse(false);
    }

    private static boolean startsWithAddressDistrict(String name, String address, String query) {
        int space = name.indexOf(' ');
        if (space <= 0 || address == null || !TextNormalizer.key(name.substring(space + 1)).equals(query)) return false;
        String district = name.substring(0, space);
        return java.util.Arrays.stream(address.split("\\s+"))
                .anyMatch(part -> part.equals(district + "구") || part.equals(district + "시")
                        || part.equals(district + "군") || part.equals(district + "동"));
    }

    /** "광안리"→"광안리해수욕장", "블루라인파크"→"해운대블루라인파크"는 같은 곳으로 본다. 두 글자 이름은 완전 일치만. */
    static boolean sameName(String placeName, String query) {
        if (placeName.equals(query)) return true;
        return query.length() >= MIN_CONTAINED_NAME && placeName.contains(query);
    }

    private static boolean endsWithKind(String placeName, String query) {
        return placeName.startsWith(query) && GENERIC_SUFFIXES.contains(placeName.substring(query.length()));
    }

    static boolean isGeneric(String query) {
        for (String suffix : GENERIC_SUFFIXES) {
            if (query.endsWith(suffix) && query.length() - suffix.length() < 2) return true;
        }
        return false;
    }

    /** 여러 도시를 적은 여행지("서울, 부산", "강릉 갔다가 경주")는 그중 한 곳에 있으면 된다. */
    boolean matchesDestination(PlaceResponse p, String destination) {
        if (matchesOne(p, destination)) return true;
        return destinationParts(destination).anyMatch(d -> matchesOne(p, d));
    }

    /** 여행지가 가리키는 장소 region. 해외는 묶음 전체(오사카면 교토·나라까지)다. 모르는 이름뿐이면 비어 있다. */
    Set<String> destinationRegions(String destination) {
        Set<String> regions = new java.util.LinkedHashSet<>();
        java.util.stream.Stream.concat(java.util.stream.Stream.of(destination), destinationParts(destination))
                .forEach(d -> {
                    DomesticCities.find(destinationKey(d)).ifPresent(city -> regions.add(city.name()));
                    destinations.resolve(d).ifPresent(overseas -> {
                        String root = destinations.rootOf(overseas.name());
                        destinations.all().stream().map(Destination::name)
                                .filter(n -> destinations.rootOf(n).equals(root))
                                .forEach(regions::add);
                    });
                });
        return regions;
    }

    /** 여행지의 첫 도시. 해 뜨고 지는 시각을 이 도시로 본다. 모르는 이름이면 비어 있다. */
    /** 그 도시가 들고 나는 첫 관문 공항 좌표. 목록에 관문이 없으면(국내 도시) null이다. */
    public double[] gatewayOf(Destination city) {
        if (city == null) return null;
        return destinations.find(destinations.gatewayRegion(city.name()))
                .flatMap(d -> d.gateways().stream().findFirst())
                .map(g -> new double[]{g.lat(), g.lng()})
                .orElse(null);
    }

    public java.util.Optional<Destination> cityOf(String destination) {
        if (destination == null || destination.isBlank()) return java.util.Optional.empty();
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(destination), destinationParts(destination))
                .map(d -> destinations.resolve(d).or(() -> DomesticCities.find(destinationKey(d))))
                .flatMap(java.util.Optional::stream).findFirst();
    }

    private static java.util.stream.Stream<String> destinationParts(String destination) {
        return java.util.stream.Stream.concat(
                        DESTINATION_SEPARATOR.splitAsStream(destination).map(String::strip),
                        DomesticCities.all().stream().map(Destination::nameKo).filter(destination::contains))
                .filter(d -> !d.isEmpty() && !d.equals(destination));
    }

    /** 해외 여행지는 주소가 현지어라 이름 대신 장소 region이 같은 여행지 묶음(교토·나라는 오사카)인지 본다. */
    private boolean matchesOne(PlaceResponse p, String destination) {
        java.util.Optional<Destination> overseas = destinations.resolve(destination);
        if (overseas.isEmpty()) return inDestination(p.address(), destination);
        return p.region() != null
                && destinations.rootOf(p.region()).equals(destinations.rootOf(overseas.get().name()));
    }

    /** 조사는 뒤에 공백이 올 때만 구분자로 본다. 붙여 쓴 이름("과천")을 덜 자르기 위해서다. */
    private static final java.util.regex.Pattern DESTINATION_SEPARATOR =
            java.util.regex.Pattern.compile("[,·/&→~]|(?:이랑|랑|하고|와|과|및|그리고)\\s+");

    /** 주소에 여행지 이름이 있어야 한다. "제주도"·"부산시"처럼 붙은 행정 단위는 떼고 본다. */
    static boolean inDestination(String address, String destination) {
        if (address == null) return false;
        String d = destinationKey(destination);
        if (d.isEmpty()) return false;
        // 행정 단위나 주소 구성요소가 일치해야 한다. 다른 도시명이나 도로명 속 일부 글자는 근거가 아니다.
        return java.util.stream.Stream.concat(java.util.Arrays.stream(address.split(",")),
                        java.util.Arrays.stream(address.split("[,\\s]+")))
                .anyMatch(part -> d.equals(destinationKey(part)) || (d + "구").equals(TextNormalizer.key(part)));
    }

    static String destinationKey(String destination) {
        String d = TextNormalizer.key(destination);
        return d.length() > 2 ? d.replaceAll("(특별자치도|특별자치시|특별시|광역시|도|시|군)$", "") : d;
    }
}
