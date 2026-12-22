package com.shg.trip.shgtrip.domain.place.service;

import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.place.dto.PlaceResponse;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.entity.PlaceQualityHold;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PlaceService {

    private final PlaceRepository placeRepository;
    private final PlaceFactsReader placeFactsReader;

    /**
     * Maps 약관 3.2.3(a)가 세부정보·좌표·평점의 로컬 캐싱을 금지해 조회 시 외부 갱신을 하지 않는다.
     * 장소 데이터는 적재 배치(TourAPI·Foursquare·Wikidata)가 책임진다.
     */
    public PlaceResponse getPlace(Long placeId) {
        Place requested = placeRepository.findById(placeId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PLACE_NOT_FOUND));
        Long representative = requested.samePlaceRepresentativeId();
        Place place = representative == null ? requested : placeRepository.findById(representative)
                .orElseThrow(() -> new BusinessException(ErrorCode.PLACE_NOT_FOUND));
        if (Boolean.FALSE.equals(place.getActive())) {
            var hold = placeRepository.findQualityHold(place.getId());
            if (hold.isPresent()) return heldListing(place, hold.get());
        }
        List<PlaceResponse.Image> images = placeRepository.findShownImages(place.getId()).stream()
                .filter(row -> !Objects.equals(row[0], place.getImageUrl()))
                .map(row -> new PlaceResponse.Image((String) row[0], (String) row[1], (String) row[2], (String) row[3]))
                .toList();
        PlaceFactsReader.PlaceFact fact = placeFactsReader.find(List.of(placeId)).get(placeId);
        PlaceResponse response = PlaceResponse.from(place).withImages(images);
        return fact == null ? response : response.withVisitFacts(fact.visit());
    }

    private static PlaceResponse heldListing(Place place, PlaceQualityHold hold) {
        if (!"name_only".equals(hold.getScope()) || !"policy".equals(place.getDeactivatedReason())
                || place.getMergedIntoId() != null) {
            throw new BusinessException(ErrorCode.PLACE_NOT_FOUND);
        }
        return PlaceResponse.nameListing(place, hold.getListingCategory(), hold.getListingNotice());
    }

    private PlaceResponse searchResult(Place place) {
        if (Boolean.TRUE.equals(place.getActive())) return PlaceResponse.from(place);
        return heldListing(place, placeRepository.findQualityHold(place.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PLACE_NOT_FOUND)));
    }

    public Page<PlaceResponse> searchPlaces(String keyword, Pageable pageable) {
        return searchPlaces(keyword, null, pageable);
    }

    public Page<PlaceResponse> searchPlaces(String keyword, String category, Pageable pageable) {
        String lowered = keyword.strip().toLowerCase(Locale.ROOT);
        Pageable unsorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
        var representative = byInactiveId(lowered);
        if (representative.isPresent()) {
            Place place = representative.get();
            if (category != null && !category.isBlank() && !category.equals(place.getCategory())) return Page.empty(unsorted);
            List<PlaceResponse> content = pageable.getOffset() == 0 ? List.of(PlaceResponse.from(place)) : List.of();
            return new PageImpl<>(content, unsorted, 1);
        }
        return placeRepository.searchByKeyword(escapeLike(lowered), lowered, PlaceNames.exactKey(keyword),
                        category == null || category.isBlank() ? null : category, unsorted)
                .map(this::searchResult);
    }

    /** 대화에서 도시명까지 합친 지명을 확인할 때는 해당 지역의 활성 대표 명소만 읽는다. */
    public List<Place> localSights(String key, String country, String region) {
        if (key.isBlank()) return List.of();
        var rows = placeRepository.findActiveByCompactName(key, key.length(), List.of(region), List.of("SIGHT"));
        if (rows.size() >= 200) return List.of();
        return rows.stream().filter(p -> country.equals(p.getCountry()) && region.equals(p.getRegion())
                && p.getMergedIntoId() == null && "SIGHT".equals(p.getPlaceRole())).toList();
    }

    public List<PlaceResponse> searchPlacesInRegions(String keyword, Collection<String> regions, int limit) {
        if (regions == null || regions.isEmpty()) return List.of();
        String lowered = keyword.strip().toLowerCase(Locale.ROOT);
        List<String> keys = regions.stream()
                .map(region -> DomesticCities.find(region).map(city -> city.name()).orElse(region))
                .distinct().toList();
        Pageable page = PageRequest.of(0, limit);
        var representative = byInactiveId(lowered);
        if (representative.isPresent()) {
            Place place = representative.get();
            return keys.contains(place.getRegion()) || placeRepository.hasSearchRegion(place.getId(), keys)
                    ? List.of(PlaceResponse.from(place)) : List.of();
        }
        return placeRepository.searchByKeywordInRegions(escapeLike(lowered), lowered, PlaceNames.exactKey(keyword),
                        keys, page)
                .stream().map(this::searchResult).toList();
    }

    private Optional<Place> byInactiveId(String keyword) {
        if (keyword.isEmpty() || keyword.length() > 19 || !keyword.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return Optional.empty();
        }
        try {
            return placeRepository.findSearchRepresentative(Long.parseLong(keyword));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** 사용자가 친 %, _가 와일드카드로 해석되면 모든 장소가 이름 일치 순위로 올라온다. */
    public static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** 키워드로 찾되 기준 좌표 반경 안의 장소만 돌려준다. */
    public List<PlaceResponse> searchKeywordNear(String keyword, double lat, double lng, double radiusKm, int limit) {
        String lowered = keyword.strip().toLowerCase(Locale.ROOT);
        GeoUtils.RadiusBounds bounds = GeoUtils.radiusBounds(lat, lng, radiusKm);
        return placeRepository.searchByKeywordWithin(escapeLike(lowered), lowered, PlaceNames.exactKey(keyword),
                        lat, lng, bounds.south(), bounds.north(), bounds.west(), bounds.east(), bounds.maxHaversine(),
                        PageRequest.of(0, limit))
                .stream().map(PlaceResponse::from).toList();
    }

    public Page<PlaceResponse> searchNearby(double lat, double lng, double radiusKm, Pageable pageable) {
        return placeRepository.searchByRadius(lat, lng, radiusKm, pageable)
                .map(PlaceResponse::from);
    }

}
