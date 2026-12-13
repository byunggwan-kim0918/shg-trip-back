package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WantMatcherTest {

    private static PlaceCandidate restaurant(String name, String cuisine) {
        return restaurant(name, cuisine, List.of());
    }

    private static PlaceCandidate restaurant(String name, String cuisine, List<String> tags) {
        return new PlaceCandidate(1, 1L, name, null, "Dining and Drinking > Restaurant", tags, "Jeonju", "KR",
                BigDecimal.valueOf(35.81), BigDecimal.valueOf(127.15), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, "MEAL", cuisine, false, null, null, null, null);
    }

    @Test
    void regionalMealRequiresTheRequestedAreaAFullMealAndTheRightTime() {
        var place = restaurant("비스트로", null);
        var area = new TripConditions.Area("전주", 35.81, 127.15, 5, 15, "Jeonju", "Province");
        var layout = new TripConditions.Layout(List.of(area), java.util.Map.of(), List.of());
        var meal = WantMatcher.areaMeal("전주에서 점심 따로 먹기", layout);
        assertThat(meal).isNotNull();
        assertThat(meal.satisfiedBy(place, 720, 790)).isTrue();
        assertThat(meal.satisfiedBy(place, 720, 730)).isFalse();
        assertThat(meal.satisfiedBy(place, 1080, 1150)).isFalse();
        assertThat(WantMatcher.areaMeal("전주에서 점심으로 비빔밥 먹기", layout)).isNull();
        assertThat(WantMatcher.areaMeal("다른 도시에서 점심 먹기", layout)).isNull();
    }

    @Test
    void restaurantLocationOrMenuCannotFulfillAnAttractionVisit() {
        var bistro = restaurant("Bistro du Port", null, List.of("Lyon", "Tarte"));
        var museum = new TripConditions.Want("Aquarium Lyon", null, List.of(), null);
        var dish = new TripConditions.Want("Tarte", null, List.of(), "Tarte");
        assertThat(WantMatcher.matches(museum, bistro)).isFalse();
        assertThat(WantMatcher.matches(dish, bistro)).isTrue();
    }

    @Test
    @DisplayName("요청한 음식은 식당 이름·음식 종류로만 확인한다")
    void servesChecksTheRestaurantItself() {
        assertThat(WantMatcher.serves("피순대", restaurant("한국닭집(전주남부시장)", null))).isFalse();
        assertThat(WantMatcher.serves("피순대", restaurant("조점례남문피순대", null))).isTrue();
        assertThat(WantMatcher.serves("모슬포 고등어회", restaurant("미영이네 고등어회", null))).isTrue();
        assertThat(WantMatcher.serves("회", restaurant("바다횟집", null))).isFalse();
    }

    @Test
    void singleLetterDishNeedsAnExactTagAcrossScripts() {
        assertThat(WantMatcher.serves("굴", restaurant("향토 별미", null, List.of("굴")))).isTrue();
        assertThat(WantMatcher.serves("굴", restaurant("굴다리 식당", null, List.of("굴다리", "해산물")))).isFalse();
        assertThat(WantMatcher.serves("콩", restaurant("향토 별미", null, List.of("콩")))).isTrue();
        assertThat(WantMatcher.serves("茶", restaurant("湖畔", null, List.of("茶")))).isTrue();
        assertThat(WantMatcher.serves("茶", restaurant("茶房", null, List.of("茶室")))).isFalse();
        assertThat(WantMatcher.serves("𫚉", restaurant("Seaside", null, List.of("𫚉")))).isTrue();
        assertThat(WantMatcher.serves("é", restaurant("Auberge", null, List.of("É")))).isTrue();
    }

    @Test
    @DisplayName("바람 문장 뒤의 시간 낱말만 떼고 이름 속 같은 글자는 남긴다")
    void withoutTimeWords() {
        assertThat(WantMatcher.withoutTimeWords("하코다테산 야경")).isEqualTo("하코다테산");
        assertThat(WantMatcher.withoutTimeWords("성산일출봉 일출")).isEqualTo("성산일출봉");
        assertThat(WantMatcher.withoutTimeWords("야경")).isEmpty();
    }

    @Test
    @DisplayName("웹에서 모은 메뉴·공식 소개에 요청 음식의 현지어 표기가 있으면 그 음식을 낸다")
    void servesFromWebMenu() {
        PlaceCandidate tomikatsu = new PlaceCandidate(1, 9L, "富かつ", null, "Dining and Drinking > Restaurant",
                List.of(), "Osaka", "JP", BigDecimal.valueOf(34.65), BigDecimal.valueOf(135.50), null, null, 0.0, null,
                null, null, null, false, null, null, null, null, "MEAL", "JAPANESE", false, null, null, null, null);
        var menu = new com.shg.trip.shgtrip.domain.place.dto.VisitFacts(null, null, null, null, null, false, null,
                null, List.of(), List.of("串カツ盛り合わせ 10本"), List.of());

        assertThat(WantMatcher.serves("쿠시카츠", List.of("串カツ"), List.of(), tomikatsu)).isFalse();
        assertThat(WantMatcher.serves("쿠시카츠", List.of("串カツ"), List.of(), tomikatsu.withVisit(menu))).isTrue();
    }

    @Test
    @DisplayName("메뉴 정보가 없는 식당은 그 음식으로 이름난 곳과 이름이 같을 때만 요청 음식으로 본다")
    void namedRestaurantWithoutMenu() {
        assertThat(WantMatcher.serves("두부두루치기", List.of(), List.of("진로집"), restaurant("진로집 본점", null))).isTrue();
        assertThat(WantMatcher.serves("두부두루치기", List.of(), List.of("진로집"), restaurant("광천식당", null))).isFalse();
        assertThat(WantMatcher.serves("칼국수", List.of(), List.of(), restaurant("원조교동장칼국수", null))).isTrue();
    }

    @Test
    void aNamedProductRequiresExactMenuEvidenceWhenItIsNotTheShopName() {
        var menu = new com.shg.trip.shgtrip.domain.place.dto.VisitFacts(null, null, null, null, null, false, null,
                null, List.of(), List.of("K-Roll"), List.of());
        var shop = restaurant("Bakery", null);

        assertThat(WantMatcher.serves("pumpkin pastry", List.of(), List.of("K Roll"), shop.withVisit(menu))).isTrue();
        assertThat(WantMatcher.serves("pumpkin pastry", List.of(), List.of("Roll"), shop.withVisit(menu))).isFalse();
        assertThat(WantMatcher.serves("pumpkin pastry", List.of(), List.of("K Roll"), shop)).isFalse();
    }

    @Test
    @DisplayName("요청한 음식의 현지어 표기나 한국에서 부르는 다른 이름이 식당 이름·태그에 있으면 그 음식을 낸다고 본다")
    void foodAliasesMatchLocalNameAndTags() {
        List<String> aliases = List.of("明太子", "명란");
        PlaceCandidate localName = restaurant("博多明太子 ふくや", null);
        PlaceCandidate koreanTag = restaurant("やまや", null, List.of("명란", "정식"));

        assertThat(WantMatcher.serves("멘타이코", List.of(), List.of(), localName)).isFalse();
        assertThat(WantMatcher.serves("멘타이코", aliases, List.of(), localName)).isTrue();
        assertThat(WantMatcher.serves("멘타이코", aliases, List.of(), koreanTag)).isTrue();
        assertThat(WantMatcher.serves("멘타이코", aliases, List.of(), restaurant("一蘭", null, List.of("라멘")))).isFalse();
    }

    @Test
    @DisplayName("조리법·업종을 가리키는 표기만 맞는 식당은 요청 음식을 낸다고 보지 않는다")
    void genericAliasDoesNotServe() {
        PlaceCandidate seafood = restaurant("海鮮料理 魚市場", null, List.of("해산물", "정식"));

        assertThat(WantMatcher.serves("카이센동", List.of("海鮮", "料理", "해산물"), List.of(), seafood)).isFalse();
        assertThat(WantMatcher.serves("카이센동", List.of("海鮮丼"), List.of(), restaurant("海鮮丼 つじ半", null)))
                .isTrue();
    }

    @Test
    @DisplayName("요청한 음식이 음식 종류 이름이면 그 종류 식당이 요청을 채운다")
    void dishCategoryRequestedItselfServes() {
        PlaceCandidate seafood = restaurant("海鮮料理 魚市場", null, List.of("해산물", "정식"));

        assertThat(WantMatcher.serves("해산물", seafood)).isTrue();
        assertThat(WantMatcher.serves("해산물", List.of("海鮮"), List.of(), seafood)).isTrue();
    }

    @Test
    @DisplayName("요구 검사도 짓기와 같은 다른 표기로 음식 요구를 채운 것으로 본다")
    void wantCheckUsesFoodAliases() {
        TripConditions.Want want = new TripConditions.Want("멘타이코", null, List.of(), "멘타이코",
                TripConditions.Reach.PLACEABLE, false, false, List.of(), List.of("明太子"));

        assertThat(WantMatcher.matches(want, restaurant("博多明太子 ふくや", null))).isTrue();
    }

    @Test
    @DisplayName("연결기가 요구로 찾은 장소는 이름이 다르게 적혀 있어도 요구를 채운다")
    void resolvedPlaceIdSatisfiesWant() {
        PlaceCandidate lake = sight("Lake Kinrin", "긴린호");
        TripConditions.Want want = new TripConditions.Want("긴린코 호수", null, List.of("긴린코 호수"), null,
                TripConditions.Reach.PLACEABLE, false, false, List.of(), List.of(), java.util.Set.of(2L));
        TripConditions.Want unresolved = new TripConditions.Want("긴린코 호수", null, List.of("긴린코 호수"), null);

        assertThat(WantMatcher.matches(want, lake)).isTrue();
        assertThat(WantMatcher.matches(unresolved, lake)).isFalse();
    }

    private static PlaceCandidate sight(String name, String nameKo) {
        return new PlaceCandidate(1, 2L, name, null, "Landmarks and Outdoors > Beach", List.of(), "Ishigaki", "JP",
                BigDecimal.valueOf(24.45), BigDecimal.valueOf(124.19), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, "SIGHT", null, false, null, null, nameKo, null);
    }

    @Test
    @DisplayName("요구의 현지어 이름은 원래 이름과 정확히 같을 때만 맞히고 이름을 딴 근처 가게는 맞히지 않는다")
    void localNameMatchesOriginalNameExactly() {
        assertThat(WantMatcher.matches(local("요네하라 해변", "米原海岸"), sight("米原海岸", "마이바라 해안"))).isTrue();
        assertThat(WantMatcher.matches(local("요네하라 해변", "米原海岸"), sight("東茶屋街", null))).isFalse();
        assertThat(WantMatcher.matches(local("히가시차야가이", "東茶屋街"), sight("東茶屋街", null))).isTrue();
        assertThat(WantMatcher.matches(local("기요미즈데라", "清水寺"), sight("清水寺前 湯豆腐", null))).isFalse();
        assertThat(WantMatcher.matches(local("기요미즈데라", "清水寺"), sight("清水寺（音羽山）", null))).isTrue();
    }

    private static TripConditions.Want local(String text, String localName) {
        return new TripConditions.Want(text, null, List.of(), null, TripConditions.Reach.PLACEABLE, false, false,
                List.of(localName), List.of());
    }

    @Test
    void longerFacilityNamesDoNotSatisfyTheOriginalVisit() {
        var want = new TripConditions.Want("푸른정원에 가고 싶어요", null, List.of("푸른정원"), null);
        assertThat(WantMatcher.matches(want, sight("푸른정원장", null))).isFalse();
        assertThat(WantMatcher.matches(want, sight("緑庭湯", "푸른정원탕"))).isFalse();
        assertThat(WantMatcher.matches(want, sight("푸른정원 (Green Garden)", null))).isTrue();
        assertThat(WantMatcher.matches(want, sight("푸른정원 Green Garden", null))).isTrue();
        assertThat(WantMatcher.matches(want, sight("마을 푸른정원", null))).isTrue();
    }
}
