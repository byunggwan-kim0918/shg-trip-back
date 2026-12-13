package com.shg.trip.shgtrip.domain.place.catalog;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.place.destination.TownResolver;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.service.CandidatePolicy;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
class CatalogRegionalRecovery implements PlaceRegionalRecovery {
    private static final int MAX_ATTEMPTS = 60;
    private static final int CANDIDATES_PER_DESTINATION = 30;
    private static final double COLOCATED_KM = 0.025;
    private static final double LARGE_VISIT_SITE_KM = 0.350;
    private static final List<String> GROUPS = List.of("SIGHT", "MEAL", "LODGING");

    private final PlaceCatalog catalog;
    private final PlaceCatalogPromoter promoter;
    private final PlaceFactsReader facts;
    private final Destinations knownDestinations;

    @Override
    public List<Place> recover(List<Destination> destinations, List<Destination> lodgingDestinations,
                               Map<String, Integer> missingRoles) {
        if (!catalog.enabled()) return List.of();
        Map<Long, Place> promoted = new LinkedHashMap<>();
        List<CatalogPlace> accepted = new ArrayList<>();
        int attempts = 0;
        for (String group : GROUPS) {
            int remaining = missingRoles.getOrDefault(group, 0);
            if (remaining <= 0) continue;
            List<String> roles = group.equals("SIGHT") ? List.of("SIGHT", "ACTIVITY") : List.of(group);
            List<Destination> areas = group.equals("LODGING") ? lodgingDestinations : destinations;
            for (Destination area : areas) {
                for (CatalogPlace row : catalog.regionalCandidates(area, roles, CANDIDATES_PER_DESTINATION)) {
                    if (!belongsToArea(area, row.region(), row.address(), group)
                            || !eligibleCategory(row.name(), row.category(), row.tags(), group)
                            || accepted.stream().anyMatch(other -> sameCandidate(row, other, group))) continue;
                    attempts++;
                    var place = promoter.promoteMissing(row, existing -> usable(existing, area, roles, group));
                    if (place.isPresent() && promoted.putIfAbsent(place.get().getId(), place.get()) == null) {
                        accepted.add(row);
                        remaining--;
                    }
                    if (promoted.size() >= MAX_NEW_PLACES || attempts >= MAX_ATTEMPTS) {
                        return List.copyOf(promoted.values());
                    }
                    if (remaining == 0) break;
                }
                if (remaining == 0) break;
            }
        }
        return List.copyOf(promoted.values());
    }

    private boolean usable(Place existing, Destination area, List<String> roles, String group) {
        if (!area.country().equals(existing.getCountry()) || existing.getPlaceRole() == null
                || !roles.contains(existing.getPlaceRole())
                || !belongsToArea(area, existing.getRegion(), existing.getAddress(), group)
                || existing.getLatitude() == null || existing.getLongitude() == null
                || (area.radiusKm() == 0 ? !area.name().equals(existing.getRegion())
                        : GeoUtils.haversine(area.lat(), area.lng(), existing.getLatitude().doubleValue(),
                                existing.getLongitude().doubleValue()) > area.radiusKm())
                || !eligibleCategory(existing.getName(), existing.getCategory(), existing.getTags(), group)) return false;
        var fact = facts.find(List.of(existing.getId())).get(existing.getId());
        if (fact == null) return true;
        VisitFacts visit = fact.visit();
        return !fact.notWorthVisiting() && visit.unavailableOn(null, false) == null
                && (!group.equals("MEAL") || !Boolean.FALSE.equals(visit.regularMeal()));
    }

    /** 같은 이름의 근접 행을 한 요청에서 두 곳으로 세지 않는다. 저장된 장소나 원천 연결은 병합하지 않는다. */
    static boolean sameCandidate(CatalogPlace one, CatalogPlace other, String group) {
        if (!one.country().equals(other.country())) return false;
        String a = PlaceNames.exactKey(one.name());
        String b = PlaceNames.exactKey(other.name());
        if (a.isEmpty() || b.isEmpty()) return false;
        double distance = GeoUtils.haversine(one.latitude(), one.longitude(), other.latitude(), other.longitude());
        if (a.equals(b)) {
            return distance <= ("SIGHT".equals(group) ? LARGE_VISIT_SITE_KM : COLOCATED_KM);
        }
        String shorter = a.length() < b.length() ? a : b;
        String longer = a.length() < b.length() ? b : a;
        return distance <= COLOCATED_KM && shorter.length() >= 4
                && shorter.codePoints().anyMatch(ch -> ch > 127)
                && longer.startsWith(shorter) && longer.substring(shorter.length()).matches("[a-z]{3,}");
    }

    private static boolean eligibleCategory(String name, String category, List<String> tags, String group) {
        if (CandidatePolicy.isCertainlyNotVisitable(name, category)) return false;
        if (!group.equals("SIGHT")) return true;
        var role = CandidatePolicy.estimateRole(name, category, tags);
        return role != CandidatePolicy.Role.BAR && role != CandidatePolicy.Role.CAFE
                && role != CandidatePolicy.Role.MEAL && role != CandidatePolicy.Role.TRANSIT
                && role != CandidatePolicy.Role.LODGING;
    }

    private boolean belongsToArea(Destination area, String region, String address, String group) {
        if (area.name().equals(region)) return true;
        if (TownResolver.isTown(area)) return TownResolver.matchesTownAddress(area, address);
        if (!group.equals("LODGING") || region == null) return true;
        return knownDestinations.find(region).or(() -> DomesticCities.find(region))
                .filter(Destination::isCity)
                .map(city -> city.name().equals(area.parent())).orElse(true);
    }
}
