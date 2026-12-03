package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MealNearTest {

    private static final Destination SEOUL = DomesticCities.find("서울").orElseThrow();
    private static final Destination BUSAN = DomesticCities.find("부산").orElseThrow();
    private static final double[] SEOUL_STATION = {37.5547, 126.9707};
    private static final double[] HAEUNDAE = {35.1587, 129.1604};
    private static final double[] MYEONGDONG = {37.5636, 126.9850};

    @Test
    @DisplayName("끼니 칸이 앞 장소와 다른 여행 도시의 구역을 적었으면 그 구역에서 식당을 찾는다")
    void mealInNamedAreaOfOtherCity() {
        assertThat(DraftItineraryPlanner.mealNear(List.of(SEOUL, BUSAN), HAEUNDAE, SEOUL_STATION)).isSameAs(HAEUNDAE);
    }

    @Test
    @DisplayName("같은 도시의 구역이거나 구역을 모르면 앞 장소 근처에서 찾는다")
    void sameCityKeepsPreviousPlace() {
        assertThat(DraftItineraryPlanner.mealNear(List.of(SEOUL, BUSAN), MYEONGDONG, SEOUL_STATION))
                .isSameAs(SEOUL_STATION);
        assertThat(DraftItineraryPlanner.mealNear(List.of(SEOUL, BUSAN), null, SEOUL_STATION)).isSameAs(SEOUL_STATION);
    }

    @Test
    void sharedDistrictNamesKeepTheMealLocalAndUniqueAliasesCanAnchorAnArrival() {
        var a = new Destination("CH", "Lausanne", "로잔", 46.52, 6.63, 10, "city", null,
                List.of("Old Town", "Ouchy"), List.of());
        var b = new Destination("CH", "Geneva", "제네바", 46.20, 6.14, 10, "city", null,
                List.of("Old Town", "Genève"), List.of());
        var cities = List.of(a, b);
        assertThat(DraftItineraryPlanner.namedDistrict(cities, "Old Town")).isNull();
        assertThat(DraftItineraryPlanner.namedDistrict(cities, "GENÈVE")).isEqualTo(b);
        double[] waterfront = {46.506, 6.626};
        assertThat(DraftItineraryPlanner.mealNear(cities, waterfront, null)).isSameAs(waterfront);
    }

    @Test
    void searchesLocalStopsAcrossTheLodgingRegionBoundary() {
        var home = List.of("Base");
        double[] near = {45, 8};
        var gallery = visit(1L, "IT", 45.002);
        var park = visit(2L, "IT", 45.004);
        assertThat(DraftItineraryPlanner.mealRegions(home, "IT", near, 3, List.of(gallery, park)))
                .containsExactly("Base", "Excursion");
        assertThat(DraftItineraryPlanner.mealRegions(home, "IT", near, 3,
                List.of(gallery, gallery, visit(3L, "CH", 45.001), visit(4L, "IT", 45.5)))).isEqualTo(home);
    }

    private static PlaceCandidate visit(long id, String country, double latitude) {
        return new PlaceCandidate(0, id, "Park", null, "Landmark", List.of(), "Excursion", country,
                BigDecimal.valueOf(latitude), BigDecimal.valueOf(8), null, null, 0);
    }

    @Test
    void distinguishesNeighboringBranchesWhenTwoSourcesUseDifferentAddressScripts() {
        PlaceCandidate first = restaurant("Rue du Parc 48-2", 46.2010);
        assertThat(DraftItineraryPlanner.sameMealAddress(first, restaurant("48-2 Park Street", 46.2012))).isTrue();
        assertThat(DraftItineraryPlanner.sameMealAddress(first, restaurant("Rue du Parc 48-3", 46.2012))).isFalse();
        assertThat(DraftItineraryPlanner.sameMealAddress(first, restaurant("48-2 Park Street", 46.2060))).isFalse();
        assertThat(DraftItineraryPlanner.sameMealAddress(first, restaurant(null, 46.2012))).isFalse();
    }

    private static PlaceCandidate restaurant(String address, double latitude) {
        return new PlaceCandidate(0, null, "Orangerie", address, "Restaurant", List.of(), null, "CH",
                BigDecimal.valueOf(latitude), BigDecimal.valueOf(6), null, null, 0);
    }
}
