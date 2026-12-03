package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MealSlotHoursTest {

    private static final LocalDate TUESDAY = LocalDate.of(2027, 3, 2);

    @Test
    @DisplayName("저녁에만 여는 식당은 점심 칸에서 닫힌 곳으로 보고, 영업시간을 모르는 식당은 연다고 본다")
    void dinnerOnlyRestaurantIsClosedAtLunch() {
        PlaceCandidate sushi = restaurant("저녁 스시", "월요일: 17:00 ~ 24:00, 화요일: 17:00 ~ 24:00, 수요일: 17:00 ~ 24:00");
        PlaceCandidate unknown = restaurant("시간 모르는 식당", null);

        assertThat(DraftItineraryPlanner.closedAtSlot(sushi, "lunch", TUESDAY)).isTrue();
        assertThat(DraftItineraryPlanner.closedAtSlot(sushi, "dinner", TUESDAY)).isFalse();
        assertThat(DraftItineraryPlanner.closedAtSlot(unknown, "lunch", TUESDAY)).isFalse();
        assertThat(DraftItineraryPlanner.closedAtSlot(sushi, null, TUESDAY)).isFalse();
    }

    @Test
    void keepsASeparateMealOnlyWhenTheRequestedDishIsAlreadyCovered() {
        var dinner = new DraftPlan.Item("dinner", "meal", "라멘", null, false);
        var food = new DraftPlan.Want("w", "food", "라멘 먹기", null, "라멘", null, List.of());
        var dinnerOnly = new DraftPlan.Want("w", "food", "저녁 라멘", null, "라멘", "evening", List.of());
        var lunch = new DayBuilder.Stop(restaurant("라멘 전문점", null), "meal", "lunch", List.of());
        var dessert = new DraftPlan.Item("dinner", "cafe", "라멘 과자", null, false);

        assertThat(DraftItineraryPlanner.canFillAsRegularMeal(dinner, food, List.of(), List.of(lunch))).isTrue();
        assertThat(DraftItineraryPlanner.canFillAsRegularMeal(dinner, food, List.of(), List.of())).isFalse();
        assertThat(DraftItineraryPlanner.canFillAsRegularMeal(dinner, dinnerOnly, List.of(), List.of(lunch))).isFalse();
        assertThat(DraftItineraryPlanner.canFillAsRegularMeal(dessert, food, List.of(), List.of(lunch))).isFalse();
        assertThat(DraftItineraryPlanner.canFillAsRegularMeal(dinner, food,
                List.of(restaurant("저녁 라멘 전문점", null)), List.of(lunch))).isFalse();
    }

    private static PlaceCandidate restaurant(String name, String hours) {
        return new PlaceCandidate(1, 1L, name, null, "Dining and Drinking > Restaurant > Sushi Restaurant", List.of(),
                "Kanazawa", "JP", BigDecimal.valueOf(36.56), BigDecimal.valueOf(136.65), null, null, 0.0, null, hours,
                null, null, false, null, null, null, null, "MEAL", null, false, null, null, null, null);
    }
}
