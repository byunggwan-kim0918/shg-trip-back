package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.planning.dto.CostBasis;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CostEstimatorTest {

    private static PlaceCandidate place(String name, String category, Integer admissionFee, VisitFacts visit) {
        PlaceCandidate c = new PlaceCandidate(1, 10L, name, "주소", category, List.of(), "서울", "KR",
                BigDecimal.ONE, BigDecimal.ONE, null, null, 0.0, null, null, null, null, false, admissionFee, null,
                null, null);
        return visit == null ? c : c.withVisit(visit);
    }

    private static VisitFacts fee(int won, VisitFacts.Status status) {
        return new VisitFacts(new VisitFacts.Fee(won, status), null, null, null, null, false, null, null, List.of());
    }

    @Test
    void usesMealMenuPricesAtACafeThatServesLunch() {
        var menu = new VisitFacts(null, null, null, null, null, false, 21500, null, List.of(),
                List.of(), List.of(), null, List.of(), true, null);
        var cafe = place("Garden Cafe", "Dining and Drinking > Cafe", null, menu);
        assertThat(CostEstimator.estimate(cafe)).isEqualTo(
                new CostEstimator.Estimate(BigDecimal.valueOf(21500), CostBasis.ESTIMATED));
    }

    @Test
    @DisplayName("확인된 입장료는 확정, 참고 출처 입장료는 추정이다")
    void admissionFromFacts() {
        CostEstimator.Estimate confirmed = CostEstimator.estimate(
                place("국립중앙박물관", "Arts and Entertainment > Museum", null, fee(0, VisitFacts.Status.CONFIRMED)));
        CostEstimator.Estimate estimated = CostEstimator.estimate(
                place("테마파크", "Arts and Entertainment > Amusement Park", null, fee(30000, VisitFacts.Status.ESTIMATED)));

        assertThat(confirmed).isEqualTo(new CostEstimator.Estimate(BigDecimal.ZERO, CostBasis.CONFIRMED));
        assertThat(estimated.won()).isEqualByComparingTo("30000");
        assertThat(estimated.basis()).isEqualTo(CostBasis.ESTIMATED);
    }

    @Test
    @DisplayName("입장료를 모르는 박물관은 0원으로 두지 않고 미확인, 야외 장소는 0원 추정이다")
    void unknownAdmissionIsNotFree() {
        CostEstimator.Estimate museum = CostEstimator.estimate(
                place("어느 박물관", "Arts and Entertainment > Museum", 0, VisitFacts.NONE));
        CostEstimator.Estimate park = CostEstimator.estimate(
                place("올림픽공원", "Landmarks and Outdoors > Park", null, VisitFacts.NONE));

        assertThat(museum.won()).isNull();
        assertThat(museum.basis()).isEqualTo(CostBasis.UNKNOWN);
        assertThat(park).isEqualTo(new CostEstimator.Estimate(BigDecimal.ZERO, CostBasis.ESTIMATED));
        assertThat(CostEstimator.estimate(place("경주 금리단길", "Landmarks and Outdoors > Tourist Attraction", 0,
                VisitFacts.NONE))).as("거리·골목은 입장료가 없다").isEqualTo(new CostEstimator.Estimate(BigDecimal.ZERO,
                CostBasis.ESTIMATED));
    }

    @Test
    @DisplayName("식당은 메뉴 가격 추정이 있으면 그것을, 없으면 기본값을 추정으로 쓴다")
    void mealUsesMenuEstimate() {
        VisitFacts menu = new VisitFacts(null, null, null, null, null, false, 16000, null, List.of());
        CostEstimator.Estimate withMenu = CostEstimator.estimate(place("식당", "Dining and Drinking > Restaurant", null, menu));
        CostEstimator.Estimate noMenu = CostEstimator.estimate(place("식당", "Dining and Drinking > Restaurant", null, null));

        assertThat(withMenu.won()).isEqualByComparingTo("16000");
        assertThat(withMenu.basis()).isEqualTo(CostBasis.ESTIMATED);
        assertThat(noMenu.won()).isEqualByComparingTo(String.valueOf(ScheduleTuning.DINING_DEFAULT_WON));
    }
}
