package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DraftDishRankingTest {

    private static final String CHINESE = "Dining and Drinking > Restaurant > Asian Restaurant > Chinese Restaurant";
    private static final String KOREAN = "Dining and Drinking > Restaurant > Asian Restaurant > Korean Restaurant";
    private static final double[] CHINATOWN = {37.4756, 126.6179};

    private static PlaceCandidate restaurant(long id, String name, String category, List<String> tags, double lat,
                                             double lng) {
        return new PlaceCandidate((int) id, id, name, "인천", category, tags, "Incheon", "KR",
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.5, null, null, null, null,
                false, null, null, null, 0, "MEAL", null, false, null, null, null, null);
    }

    private static DraftItineraryPlanner.Dish suggested(String text) {
        return new DraftItineraryPlanner.Dish(text, false, false, List.of(), List.of());
    }

    private static DraftItineraryPlanner.Dish wanted(String text) {
        return new DraftItineraryPlanner.Dish(text, true, true, List.of(), List.of());
    }

    @Test
    @DisplayName("초안이 제안한 음식의 태그가 먼 식당에만 있으면 같은 종류의 동네 식당이 앞선다")
    void farTaggedPlaceDoesNotBeatNeighbourhoodOfSameCuisine() {
        var farTagged = restaurant(1, "형제원 짜장박사", CHINESE, List.of("식당", "중식", "짜장면"), 37.4768, 126.6442);
        var near = restaurant(2, "신승반점", CHINESE, List.of("식당", "중식"), 37.4757, 126.6180);
        var korean = restaurant(3, "청년국밥", KOREAN, List.of("식당", "한식"), 37.4757, 126.6181);
        List<String> tokens = DraftItineraryPlanner.dishWords("짜장면", List.of());

        var like = DraftItineraryPlanner.dishRanking(suggested("짜장면"), tokens, List.of(farTagged, near, korean),
                CHINATOWN);

        assertThat(like.test(farTagged)).isTrue();
        assertThat(like.test(near)).isTrue();
        assertThat(like.test(korean)).isFalse();
    }

    @Test
    @DisplayName("걸어갈 거리에 그 음식 태그가 있는 식당이 있으면 그 식당만 앞선다")
    void nearTaggedPlaceWins() {
        var tagged = restaurant(1, "차이나 짜장", CHINESE, List.of("식당", "중식", "짜장면"), 37.4758, 126.6182);
        var other = restaurant(2, "신승반점", CHINESE, List.of("식당", "중식"), 37.4757, 126.6180);
        List<String> tokens = DraftItineraryPlanner.dishWords("짜장면", List.of());

        var like = DraftItineraryPlanner.dishRanking(suggested("짜장면"), tokens, List.of(tagged, other), CHINATOWN);

        assertThat(like.test(tagged)).isTrue();
        assertThat(like.test(other)).isFalse();
    }

    @Test
    @DisplayName("사용자가 요청한 음식은 거리와 상관없이 태그가 맞는 식당이 앞선다")
    void wantedDishKeepsTagMatchAtAnyDistance() {
        var farTagged = restaurant(1, "형제원 짜장박사", CHINESE, List.of("식당", "중식", "짜장면"), 37.4768, 126.6442);
        var near = restaurant(2, "신승반점", CHINESE, List.of("식당", "중식"), 37.4757, 126.6180);
        List<String> tokens = DraftItineraryPlanner.dishWords("짜장면", List.of());

        var like = DraftItineraryPlanner.dishRanking(wanted("짜장면"), tokens, List.of(farTagged, near), CHINATOWN);

        assertThat(like.test(farTagged)).isTrue();
        assertThat(like.test(near)).isFalse();
    }

    @Test
    @DisplayName("그 음식을 내는 식당을 하나도 모르면 아무 식당도 앞세우지 않는다")
    void unknownDishRanksNothing() {
        var near = restaurant(2, "신승반점", CHINESE, List.of("식당", "중식"), 37.4757, 126.6180);

        var like = DraftItineraryPlanner.dishRanking(suggested("짜장면"), DraftItineraryPlanner.dishWords("짜장면", List.of()),
                List.of(near), CHINATOWN);

        assertThat(like.test(near)).isFalse();
    }
    @Test
    void searchOnlyForCloserVarietyWhenTheOnlyAlternativeRepeatsYesterday() {
        var used = new DraftItineraryPlanner.MealLedger();
        var date = java.time.LocalDate.of(2027, 4, 1);
        used.on(1, date);
        used.add(restaurant(10L, "첫 식당", CHINESE, List.of(), 37.47, 126.62));
        used.on(2, date.plusDays(1));
        var same = restaurant(11L, "다른 식당", CHINESE, List.of(), 37.49, 126.62);
        var different = restaurant(12L, "골목 한식당", KOREAN, List.of(), 37.48, 126.62);
        assertThat(used.recoveryRadius(List.of(), CHINATOWN, 3, 1)).isEqualTo(3);
        assertThat(used.recoveryRadius(List.of(), CHINATOWN, 6, 2)).isZero();
        assertThat(used.recoveryRadius(List.of(same), CHINATOWN, 6, 2)).isBetween(1.5, 1.8);
        assertThat(used.recoveryRadius(List.of(same, different), CHINATOWN, 6, 2)).isZero();
    }
    @Test
    void laterRequestedDinnerIsConsideredWhenChoosingAnOptionalLunchOnTheSameDay() {
        var ledger = new DraftItineraryPlanner.MealLedger();
        ledger.on(1, null);
        var dinner = new DraftPlan.Want("d", "food", "저녁 국밥", null, "돼지국밥", "evening", List.of());
        var item = new DraftPlan.Item("dinner", "meal", "국밥", "중심가", false, "d", null, null);
        ledger.reserveDinner(List.of(item), java.util.Map.of("d", dinner));
        var soup = new PlaceCandidate(1, 1L, "콩나물해장국", null, KOREAN, List.of(), "City", "KR",
                BigDecimal.valueOf(35), BigDecimal.valueOf(128), null, null, 0.5, null, null, null, null,
                false, null, null, null, 0, "MEAL", "SOUP", false, null, null, null, null);
        assertThat(ledger.repeatsDinner(soup)).isTrue();
        assertThat(ledger.repeatsDinner(restaurant(2, "돌솥비빔밥", KOREAN, List.of(), 35, 128))).isFalse();
        ledger.on(2, null);
        assertThat(ledger.repeatsDinner(soup)).isFalse();
    }
}
