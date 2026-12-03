package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.destination.KrwRates;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** 검색 결과 후보를 DB의 현재 값으로 채운다. 검색 결과에는 영업시간·입장료·보강 속성이 없다. */
@Component
@RequiredArgsConstructor
@Slf4j
public class CandidateSupplement {

    private final PlaceRepository placeRepository;

    List<PlaceCandidate> budgetLodgingNear(String country, double[] center, double km) {
        double dy = km / 110.5;
        double dx = dy / Math.max(0.01, Math.cos(Math.toRadians(center[0])));
        return placeRepository.findBudgetLodgingNear(country, center[0], center[1], dy, dx).stream()
                .map(p -> PlaceCandidates.of(p, 0)).toList();
    }

    List<PlaceCandidate> lodgingNearGateway(String country, double[] center, double km) {
        double dy = km / 110.5;
        double dx = dy / Math.max(0.01, Math.cos(Math.toRadians(center[0])));
        return placeRepository.findLodgingNearGateway(country, center[0], center[1], dy, dx).stream()
                .map(p -> PlaceCandidates.of(p, 0)).toList();
    }

    List<PlaceCandidate> enrichFromDb(List<PlaceCandidate> candidates, Map<Long, Details> known) {
        List<Long> placeIds = candidates.stream()
                .map(PlaceCandidate::placeId)
                .filter(Objects::nonNull)
                .filter(id -> !known.containsKey(id))
                .distinct()
                .toList();

        if (!placeIds.isEmpty()) {
            long started = System.nanoTime();
            placeIds.forEach(id -> known.put(id, null));
            placeRepository.findAllById(placeIds).forEach(place -> known.put(place.getId(), new Details(place)));
            log.debug("planner candidate details ids={} elapsedMs={}", placeIds.size(),
                    (System.nanoTime() - started) / 1_000_000);
        }

        return candidates.stream().map(c -> {
            Details place = c.placeId() != null ? known.get(c.placeId()) : null;
            if (place == null) return c;
            // 저장 단계가 id로 못 찾으면 (name,address)로 조회하므로 프롬프트·스텝·저장이 같은 DB 값을 봐야 한다.
            return new PlaceCandidate(
                    c.index(), c.placeId(),
                    place.getName() != null ? place.getName() : c.name(),
                    place.getAddress() != null ? place.getAddress() : c.address(),
                    c.category(),
                    c.tags(), c.region(), c.country(), c.latitude(), c.longitude(),
                    place.getDescription() != null ? place.getDescription() : c.description(),
                    place.getRating() != null ? place.getRating() : c.rating(),
                    c.similarityScore(),
                    place.getPriceLevel(),
                    place.getOpeningHours(),
                    place.getRecommendedTimeSlots(),
                    place.getRecommendedDurationMinutes(),
                    c.userSelected(),
                    place.admissionWon,
                    subRegionOrKeep(place.getAddress(), c.region(), c.subRegion()),
                    place.getUserRatingCount() != null ? place.getUserRatingCount() : c.userRatingCount(),
                    place.getWikidataSitelinks() != null
                            ? place.getWikidataSitelinks() : c.wikidataSitelinks(),
                    place.getPlaceRole() != null ? place.getPlaceRole() : c.placeRole(),
                    place.getCuisine() != null ? place.getCuisine() : c.cuisine(),
                    false, null,
                    place.getAttributes() != null ? place.getAttributes() : c.attributes(),
                    place.getNameKo() != null ? place.getNameKo() : c.nameKo(),
                    place.getTravelerFame() != null ? place.getTravelerFame() : c.travelerFame()
            );
        }).collect(Collectors.toList());
    }

    /** 계획 안에서 다시 읽는 값만 보관한다. 장소 엔티티의 벡터나 다른 컬럼을 붙잡아 두지 않는다. */
    @lombok.Getter
    static final class Details {
        private final String name;
        private final String address;
        private final String description;
        private final java.math.BigDecimal rating;
        private final Integer priceLevel;
        private final String openingHours;
        private final List<String> recommendedTimeSlots;
        private final Integer recommendedDurationMinutes;
        private final Integer admissionWon;
        private final Integer userRatingCount;
        private final Integer wikidataSitelinks;
        private final String placeRole;
        private final String cuisine;
        private final com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes attributes;
        private final String nameKo;
        private final Short travelerFame;

        Details(Place place) {
            name = place.getName();
            address = place.getAddress();
            description = place.getDescription();
            rating = place.getRating();
            priceLevel = place.getPriceLevel();
            openingHours = place.getOpeningHours();
            recommendedTimeSlots = place.getRecommendedTimeSlots();
            recommendedDurationMinutes = place.getRecommendedDurationMinutes();
            admissionWon = KrwRates.admissionWon(place);
            userRatingCount = place.getUserRatingCount();
            wikidataSitelinks = place.getWikidataSitelinks();
            placeRole = place.getPlaceRole();
            cuisine = place.getCuisine();
            attributes = place.getAttributes();
            nameKo = place.getNameKo();
            travelerFame = place.getTravelerFame();
        }
    }

    private static String subRegionOrKeep(String address, String region, String current) {
        if (KoreanAddressRegion.contradicts(address, region)) return null;
        String extracted = PlaceCategoryConstants.subRegionOf(address, region);
        return extracted != null ? extracted : current;
    }
}
