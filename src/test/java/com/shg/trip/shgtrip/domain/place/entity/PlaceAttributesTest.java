package com.shg.trip.shgtrip.domain.place.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PlaceAttributesTest {

    @Test
    @DisplayName("주재료는 JSON에서 읽을 때 허용 목록 밖 값을 버리고, 빈 목록은 물어본 결과로 남긴다")
    void ingredientsFromJson() {
        assertThat(PlaceAttributes.fromJson("{\"venue\":\"MEAL\",\"ingredients\":[\"beef\",\"FISH\",\"BEEF\"]}")
                .ingredients()).containsExactly("BEEF");
        assertThat(PlaceAttributes.fromJson("{\"venue\":\"MEAL\",\"ingredients\":[]}").ingredients()).isEmpty();
        assertThat(PlaceAttributes.fromJson("{\"venue\":\"MEAL\"}").ingredients()).isNull();
    }

    @Test
    @DisplayName("주재료 목록은 고기 종류와 해산물이고, 빈 목록은 재료를 아는 것으로 보지 않는다")
    void ingredientKinds() {
        assertThat(PlaceAttributes.INGREDIENTS).containsAll(PlaceAttributes.MEAT_INGREDIENTS).contains("SEAFOOD")
                .hasSize(PlaceAttributes.MEAT_INGREDIENTS.size() + 1);
        PlaceAttributes beef = new PlaceAttributes(null, null, null, null, null, null, null, List.of("BEEF"));
        PlaceAttributes none = new PlaceAttributes(null, null, null, null, null, null, null, List.of());

        assertThat(beef.hasIngredient("BEEF")).isTrue();
        assertThat(beef.knowsIngredients()).isTrue();
        assertThat(none.knowsIngredients()).isFalse();
        assertThat(new PlaceAttributes("MEAL", null, null, null, null, null, null).hasIngredient("BEEF")).isFalse();
    }

    @Test
    @DisplayName("원문을 바꿔도 주재료는 남고, 속성 보강이 쓰는 분류 JSON에는 원문·주재료가 없다")
    void ingredientsSurviveOfficialAndStayOutOfAttributeWrites() {
        PlaceAttributes withIngredients = new PlaceAttributes("MEAL", null, null, null, null, null,
                Map.of("firstmenu", "설렁탕"), List.of("BEEF"));

        assertThat(withIngredients.withOfficial(null).ingredients()).containsExactly("BEEF");
        assertThat(withIngredients.classificationJson()).isEqualTo("{\"venue\":\"MEAL\"}");
    }

    @ParameterizedTest
    @CsvSource({
            "시설 보수로 모든 체험 운영 중단, CONFLICT",
            "공사로 은박 인쇄 운영 중지, CONFLICT",
            "모든 체험 운영 중단, CONFLICT",
            "현재 운영 안 함, CONFLICT",
            "유리 공예 중단, AVAILABLE",
            "공사로 금은박 인쇄 중단, AVAILABLE",
            "다른 프로그램만 중단;은박 인쇄: 상시 운영, AVAILABLE",
            "전 프로그램 중단;은박 인쇄: 상시 운영, CONFLICT",
            "은박 인쇄 심화반만 운영 중단, AVAILABLE",
            "은박 인쇄, AVAILABLE"
    })
    void suspensionOnlyAppliesToItsSubject(String notice, PlaceAttributes.Provision expected) {
        var attributes = new PlaceAttributes(null, null, null, null, null, null,
                Map.of("expguide", "은박 인쇄;" + notice));
        assertThat(attributes.provision("expguide", "은박 인쇄")).isEqualTo(expected);
    }

    @Test
    void mealSetDoesNotAuthorizeDifferentRecipesOrSuspendedItems() {
        var menu = new PlaceAttributes("MEAL", null, null, null, null, null,
                Map.of("firstmenu", "버섯구이 정식 / 들깨면 백반 / 새우튀김 세트 판매 중단"));
        assertThat(menu.provision("firstmenu", "버섯구이")).isEqualTo(PlaceAttributes.Provision.AVAILABLE);
        assertThat(menu.provision("firstmenu", "들깨면")).isEqualTo(PlaceAttributes.Provision.AVAILABLE);
        assertThat(menu.provision("firstmenu", "버섯")).isEqualTo(PlaceAttributes.Provision.UNKNOWN);
        assertThat(menu.provision("firstmenu", "새우튀김")).isNotEqualTo(PlaceAttributes.Provision.AVAILABLE);
    }
}
