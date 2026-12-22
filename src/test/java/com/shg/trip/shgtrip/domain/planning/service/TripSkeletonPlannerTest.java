package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class TripSkeletonPlannerTest {

    private static final com.shg.trip.shgtrip.domain.place.destination.Destinations REGISTRY =
            com.shg.trip.shgtrip.domain.place.destination.Destinations.fromClasspath();

    @Test
    void namedMealsKeepSeparatePeriodsAndIgnoreNegatedWishes() {
        assertThat(ExplicitWishScope.namedPlaces("정원을 꼭 방문하지 않아도 돼요. 점심으로 새봄식당에서 국수를 먹고 싶지 않아요."))
                .isEmpty();
        var meals = ExplicitWishScope.namedPlaces("점심으로 새봄식당에서 국수를 먹고 저녁으로 새봄식당에서 국수를 먹고 싶어요.");
        assertThat(meals).extracting(ExplicitWishScope.NamedPlace::meal).containsExactly("점심", "저녁");
        var requested = meals.stream().map(m -> new DraftItineraryPlanner.UserWant(m.name(), m.name(), null,
                null, false, true, m.dish(), m.meal())).toList();
        var plan = TripSkeletonPlanner.withUserWants(new DraftPlan("", List.of(), List.of()), requested,
                new HashMap<>(), new HashMap<>(), new ArrayList<>());
        assertThat(plan.wants()).hasSize(2);
    }

    @Test
    void rawRequestKeepsSpecificVisitsAndDoesNotTurnFoodPreferencesIntoVenues() {
        String request = "우메다에서 그랑프론트 오사카 연못을 꼭 방문하고 점심으로 하나다코에서 타코야키를 먹고 싶어요."
                + " 주변 카페를 추천해 주세요. 점심에 근처에서 라멘을 먹고 싶어요.";
        assertThat(ExplicitWishScope.namedPlaces(request)).startsWith(
                new ExplicitWishScope.NamedPlace("그랑프론트 오사카 연못", null, null),
                new ExplicitWishScope.NamedPlace("하나다코", "점심", "타코야키"));
        assertThat(ExplicitWishScope.namedPlaces("저녁에 국수 먹고 싶어요. 동네 미술관을 추천해 주세요.")).isEmpty();
        assertThat(ExplicitWishScope.namedPlaces("한옥 카페를 꼭 방문하고 싶어요.")).isEmpty();
        assertThat(ExplicitWishScope.namedPlaces("새봄식당에서 칼국수를 먹고 싶어요."))
                .containsExactly(new ExplicitWishScope.NamedPlace("새봄식당", null, "칼국수"));
        assertThat(ExplicitWishScope.namedPlaces("2일차에 오후 3시 이후 서쪽 연못을 꼭 방문하고 싶어요."))
                .containsExactly(new ExplicitWishScope.NamedPlace("서쪽 연못", null, null, "2일차에 오후 3시 이후 서쪽 연못"));
        assertThat(ExplicitWishScope.joinedNames("강변 연못과 미술관 별관"))
                .containsExactly("강변 연못", "미술관 별관");
    }

    @Test
    void authoritativeVisitSurvivesAnOmittedOrSubstitutedModelWant() {
        var pond = new DraftItineraryPlanner.UserWant("연못", "연못", null, null, false, true, null, null);
        var lunch = new DraftItineraryPlanner.UserWant("새봄식당에서 점심으로 칼국수", "새봄식당",
                null, null, false, true, "칼국수", "점심");
        var different = new DraftPlan.Want("food", "food", "칼국수", "다른식당", "칼국수", null, List.of("새봄식당"));
        var broad = new DraftPlan.Want("park", "place", "공원", "공원", null, null, List.of("연못"));
        var draft = new DraftPlan("", List.of(different, broad), List.of());
        Map<String, DraftItineraryPlanner.UserWant> authoritative = new HashMap<>();
        var result = TripSkeletonPlanner.withUserWants(draft, List.of(pond, lunch), new HashMap<>(),
                authoritative, new ArrayList<>());
        assertThat(authoritative.values()).containsExactlyInAnyOrder(pond, lunch);
        assertThat(result.wants()).filteredOn(w -> authoritative.containsKey(w.id()))
                .extracting(DraftPlan.Want::place).containsExactly("연못", "새봄식당");
    }

    @Test
    void plainAliasDoesNotCompeteWithAVisitOnTheRequestedDay() {
        var site = mock(PlaceCandidate.class);
        given(site.placeId()).willReturn(31L);
        var alias = new DraftItineraryPlanner.UserWant("정원", "정원", null, site);
        var next = new DraftItineraryPlanner.UserWant("둘째 날 아침에 정원 걷기", "빛의 정원", "morning", site);
        var first = new DraftItineraryPlanner.UserWant("첫날 저녁에 정원 야경", "빛의 정원", "evening", site);
        var draft = new DraftPlan("", List.of(), List.of());
        for (var pair : List.of(List.of(alias, next), List.of(next, alias), List.of(first, next))) {
            var actual = TripSkeletonPlanner.withUserWants(draft, pair, new HashMap<>(), new HashMap<>(), new ArrayList<>());
            assertThat(actual.wants()).extracting(DraftPlan.Want::text)
                    .containsExactlyElementsOf(pair.contains(alias) ? List.of(next.text()) : List.of(first.text(), next.text()));
        }
    }

    @Test
    void distinctPinsAndApprovedOmissionsKeepTheirOwnIdentity() {
        var garden = mock(PlaceCandidate.class);
        var annex = mock(PlaceCandidate.class);
        given(garden.placeId()).willReturn(31L);
        given(annex.placeId()).willReturn(52L);
        var draft = new DraftPlan("", List.of(new DraftPlan.Want("site", "place", "Garden", "Garden", null, null, List.of()),
                new DraftPlan.Want("meal", "food", "Soup", null, "Soup", null, List.of())), List.of());
        Map<String, PlaceCandidate> pins = new HashMap<>();
        Map<String, DraftItineraryPlanner.UserWant> users = new HashMap<>();
        var result = TripSkeletonPlanner.withUserWants(draft, List.of(
                new DraftItineraryPlanner.UserWant("Garden", "Garden", null, garden),
                new DraftItineraryPlanner.UserWant("Garden Annex", "Garden Annex", null, annex),
                new DraftItineraryPlanner.UserWant("Soup", "Soup", null, null, true),
                new DraftItineraryPlanner.UserWant("Garden View", "Garden View", null, null, true)), pins, users, new ArrayList<>());
        assertThat(pins).hasSize(2).containsEntry("site", garden).containsValue(annex);
        assertThat(result.wants()).hasSize(4);
        assertThat(users.get("meal").accepted()).isTrue();
        assertThat(users.get("site").accepted()).isFalse();
    }

    @Test
    void legacyRequiredListSurvivesAnEmptyDraft() {
        var request = "원하는 여행: Botanic Garden과 수프는 반드시 포함해 주세요. / 동행: 친구";
        var scopes = ExplicitWishScope.confirmedLists(request);
        var draft = new DraftPlan("여행", List.of(), List.of(new DraftPlan.Day(1, "중심", null, List.of(), List.of())));
        var template = planDraft(request, draft).request();
        var base = new DraftItineraryPlanner.Request(template.input(), draft, template.cities(), null,
                null, null, null, scopes, List.of(), Map.of(), null, null, Map.of(), Set.of(),
                List.of(), DraftItineraryPlanner.Layout.NONE, List.of(), null, scopes, false);
        var resolver = mock(DraftPlaceResolver.class);
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any()))
                .willReturn(DraftPlaceResolver.Resolution.miss("none"));
        var result = new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class)).build(base);
        assertThat(result.conditions().wants()).filteredOn(TripConditions.Want::required)
                .extracting(w -> w.intent().target()).containsExactlyInAnyOrder("Botanic Garden", "수프");
        assertThat(ExplicitWishScope.confirmedLists("원하는 여행: 시장에 가고 싶어요. / 피할 음식: 수프는 꼭 넣어 주세요.")).isEmpty();
    }

    @Test
    void explicitVisitAndFoodListStaysMandatoryAfterAnIndependentSentence() {
        var request = "점심은 한식. 원하는 여행: 바닷가 시장과 닭강정은 꼭 넣어 주세요. 시간이 남으면 쉬어요."
                + " / 피할 음식: 수프는 꼭 넣어 주세요.";

        assertThat(ExplicitWishScope.confirmedLists(request)).containsExactly("바닷가 시장과 닭강정");
        assertThat(ExplicitWishScope.confirmedLists("시장과 닭강정은 꼭 넣어 주세요.")).containsExactly("시장과 닭강정");
        assertThat(ExplicitWishScope.confirmedLists("시간이 되면 미술관 또는 시장은 꼭 넣어 주세요.")).isEmpty();
        assertThat(ExplicitWishScope.namedPlaces("둘째 날에는 시립미술관은 꼭 방문하고 싶어요.")).singleElement()
                .satisfies(place -> {
                    assertThat(place.name()).isEqualTo("시립미술관");
                    assertThat(WantMatcher.visitScope(place.visitText(), LocalDate.of(2027, 2, 1), 3).days()).containsExactly(2);
                });
        assertThat(ExplicitWishScope.joinedNames(ExplicitWishScope.confirmedLists(request).getFirst()))
                .containsExactly("바닷가 시장", "닭강정");
    }

    @Test
    void confirmedPlaceListRecoversOmittedAndSubstitutedVisitsUsingStoredIdentity() {
        var city = REGISTRY.findByName("오사카").orElseThrow();
        var resolver = mock(DraftPlaceResolver.class);
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any()))
                .willReturn(DraftPlaceResolver.Resolution.miss("none"));
        var museum = confirmedSight(31L, "시립미술관", city);
        var garden = confirmedSight(52L, "수변정원", city);
        given(resolver.requiredVisit(museum.getName(), "sight", List.of(city.name()), List.of(city.nameKo())))
                .willReturn(museum);
        given(resolver.requiredVisit(garden.getName(), "sight", List.of(city.name()), List.of(city.nameKo())))
                .willReturn(garden);
        var template = departing(city.nameKo(), null, null);
        var substitution = new DraftPlan.Want("different", "place", "시립미술관", "민간전시장",
                null, null, List.of("민간전시장"));
        var draft = new DraftPlan("그림과 정원", List.of(substitution), template.draft().days());
        var listed = new DraftItineraryPlanner.Request(template.input(), draft, template.cities(), null,
                null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), Set.of(),
                List.of(), DraftItineraryPlanner.Layout.NONE, List.of(), null,
                ExplicitWishScope.confirmedLists("원하는 여행: 시립미술관과 수변정원은 꼭 넣어 주세요."));
        var planner = new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class));

        var result = planner.build(listed);

        assertThat(result.conditions().wants()).filteredOn(TripConditions.Want::required)
                .allMatch(TripConditions.Want::exactPlace)
                .extracting(TripConditions.Want::placeIds)
                .containsExactlyInAnyOrder(Set.of(31L), Set.of(52L));
        assertThat(result.request().draft().days()).flatExtracting(DraftPlan.Day::items)
                .extracting(DraftPlan.Item::name).contains(museum.getName(), garden.getName());
    }

    private static Place confirmedSight(long id, String name, Destination city) {
        return Place.builder().id(id).name(name).address(city.name())
                .category("Landmarks and Outdoors > Garden").placeRole("SIGHT").region(city.name()).country(city.country())
                .latitude(BigDecimal.valueOf(city.lat())).longitude(BigDecimal.valueOf(city.lng())).build();
    }

    @Test
    @DisplayName("홋카이도: 묵기로 한 도시를 밤마다 숙소 지역으로 두고, 마지막 날은 숙소를 두지 않는다")
    void plannedStaysOverrideDraftLodging() {
        var sapporo = REGISTRY.findByName("삿포로").orElseThrow();
        var furano = REGISTRY.findByName("후라노").orElseThrow();
        DraftPlan draft = new DraftPlan("홋카이도", List.of(), List.of(
                new DraftPlan.Day(1, "삿포로", "삿포로", List.of(), List.of()),
                new DraftPlan.Day(2, "후라노", "후라노", List.of(), List.of()),
                new DraftPlan.Day(3, "비에이", "후라노", List.of(), List.of()),
                new DraftPlan.Day(4, "오타루", "오타루", List.of(), List.of()),
                new DraftPlan.Day(5, "삿포로", null, List.of(), List.of())));

        DraftPlan out = TripSkeletonPlanner.withPlannedStays(draft,
                Map.of(1, sapporo, 2, sapporo, 3, furano, 4, sapporo), 5);

        assertThat(out.days()).extracting(DraftPlan.Day::lodgingArea)
                .containsExactly("삿포로", "삿포로", "후라노", "삿포로", null);
        assertThat(out.days()).extracting(DraftPlan.Day::area)
                .containsExactly("삿포로", "후라노", "비에이", "오타루", "삿포로");
    }

    @Test
    @DisplayName("빠진 지역을 넣으려고 바꿀 날은 다른 들를 지역을 그날만 들르는 날을 고르지 않는다")
    void areaDayKeepsOtherAreasOnlyDay() {
        var sapporo = REGISTRY.findByName("삿포로").orElseThrow();
        var furano = REGISTRY.findByName("후라노").orElseThrow();
        var biei = REGISTRY.findByName("비에이").orElseThrow();
        PlaceCandidate clock = new PlaceCandidate(1, 1L, "시계탑", null, "Landmarks", List.of(), "Sapporo", "JP",
                java.math.BigDecimal.valueOf(43.0625), java.math.BigDecimal.valueOf(141.3536), null, null, 0.0, null, null,
                null, null, false, null, null, null, null, "SIGHT", null, false, null, null, null, null);
        PlaceCandidate farm = new PlaceCandidate(2, 2L, "팜 도미타", null, "Garden", List.of(), "Furano", "JP",
                java.math.BigDecimal.valueOf(43.4185), java.math.BigDecimal.valueOf(142.4266), null, null, 0.0, null, null,
                null, null, false, null, null, null, null, "SIGHT", null, false, null, null, null, null);
        List<List<DayBuilder.Stop>> stops = List.of(new ArrayList<>(List.of(new DayBuilder.Stop(clock, "sight", null, List.of()))),
                new ArrayList<>(List.of(new DayBuilder.Stop(farm, "sight", null, List.of()))));
        List<com.shg.trip.shgtrip.domain.place.destination.Destination> cityByDay = List.of(sapporo, furano);

        java.util.Set<Integer> keep = DraftItineraryPlanner.onlyDaysOfOtherAreas(stops, List.of(sapporo, furano, biei), biei);

        assertThat(keep).containsExactlyInAnyOrder(0, 1);
        assertThat(DraftItineraryPlanner.dayForArea(stops, cityByDay, furano, keep, false)).isNull();
        assertThat(DraftItineraryPlanner.dayForArea(stops, cityByDay, furano, java.util.Set.of(), false)).isEqualTo(1);
    }

    @Test
    @DisplayName("초안 프롬프트에 들를 지역·숙박 순서·지역별 이동을 적고, 구간 수단은 출발지가 든 지역을 따른다")
    void layoutLinesInPrompt() {
        var sapporo = REGISTRY.findByName("삿포로").orElseThrow();
        var otaru = REGISTRY.findByName("오타루").orElseThrow();
        var furano = REGISTRY.findByName("후라노").orElseThrow();
        Map<Integer, com.shg.trip.shgtrip.domain.place.destination.Destination> nights = new java.util.LinkedHashMap<>();
        nights.put(1, sapporo);
        nights.put(2, sapporo);
        nights.put(3, furano);
        nights.put(4, sapporo);
        Map<com.shg.trip.shgtrip.domain.place.destination.Destination, String> modes = new java.util.LinkedHashMap<>();
        modes.put(sapporo, "transit");
        modes.put(furano, "car");
        StringBuilder sb = new StringBuilder();

        DraftItineraryPlanner.layoutLines(new DraftItineraryPlanner.Layout(List.of(sapporo, otaru, furano), nights,
                modes), sb);

        assertThat(sb.toString()).contains("들를 지역: 삿포로, 오타루, 후라노\n")
                .contains("숙박: 삿포로 2박 → 후라노 1박 → 삿포로 1박\n")
                .contains("지역별 이동: 삿포로 대중교통, 후라노 자동차\n");
        var biei = REGISTRY.findByName("비에이").orElseThrow();
        var layout = new DraftItineraryPlanner.Layout(List.of(), Map.of(), Map.of(sapporo, "any", biei, "car"));
        assertThat(layout.modeAt(new double[]{43.493, 142.614}, "any")).as("아오이이케").isEqualTo("car");
        assertThat(layout.modeAt(new double[]{43.0687, 141.3508}, "car")).as("삿포로역").isEqualTo("any");
        assertThat(layout.modeAt(new double[]{35.68, 139.76}, "walk")).as("말한 지역 밖").isEqualTo("walk");
        StringBuilder none = new StringBuilder();
        DraftItineraryPlanner.layoutLines(DraftItineraryPlanner.Layout.NONE, none);
        assertThat(none).isEmpty();
    }

    @Test
    @DisplayName("초안이 어느 날에도 두지 않은 요구는 그 도시의 온전한 날에 넣는다")
    void missingWantIsPlaced() {
        DraftPlan.Want food = new DraftPlan.Want("w1", "food", "피순대 먹기", null, "피순대", null, List.of());
        DraftPlan.Want place = new DraftPlan.Want("w2", "place", "오목대", "오목대", null, null, List.of());
        DraftPlan.Item placed = new DraftPlan.Item("morning", "sight", "오목대", "한옥마을", true, "w2", null, null);
        DraftPlan draft = new DraftPlan("전주", List.of(food, place), List.of(
                new DraftPlan.Day(1, "전주 한옥마을", "한옥마을", List.of(placed), List.of()),
                new DraftPlan.Day(2, "전주 남부시장", null, List.of(), List.of())));
        List<String> notes = new ArrayList<>();

        DraftPlan out = TripSkeletonPlanner.withAllWants(draft, 2, List.of("전주"), notes);

        List<DraftPlan.Item> all = out.days().stream().flatMap(d -> d.items().stream()).toList();
        assertThat(all).filteredOn(i -> "w1".equals(i.want())).singleElement()
                .satisfies(i -> {
                    assertThat(i.kind()).isEqualTo("meal");
                    assertThat(i.name()).isEqualTo("피순대");
                });
        assertThat(all).filteredOn(i -> "w2".equals(i.want())).hasSize(1);
        assertThat(notes).hasSize(1);
    }

    @Test
    @DisplayName("초안이 빠뜨린 꼭 할 경험은 사용자가 정한 시각의 요구로 넣는다")
    void userWantMissingFromDraftIsAdded() {
        DraftPlan draft = new DraftPlan("부산", List.of(), List.of(new DraftPlan.Day(1, "해운대", null, List.of(), List.of())));
        Map<String, PlaceCandidate> pinned = new HashMap<>();
        List<String> notes = new ArrayList<>();

        Map<String, DraftItineraryPlanner.UserWant> userById = new HashMap<>();
        DraftItineraryPlanner.UserWant asked = new DraftItineraryPlanner.UserWant("광안리 야경", "광안리", "evening", null);

        DraftPlan out = TripSkeletonPlanner.withUserWants(draft, List.of(asked), pinned, userById, notes);

        assertThat(out.wants()).singleElement().satisfies(w -> {
            assertThat(w.id()).isEqualTo("user1");
            assertThat(w.kind()).isEqualTo("activity");
            assertThat(w.time()).isEqualTo("evening");
            assertThat(w.satisfy()).containsExactly("광안리");
        });
        assertThat(pinned).isEmpty();
        assertThat(userById).containsEntry("user1", asked);
        assertThat(notes).hasSize(1);
    }

    @Test
    @DisplayName("초안이 같은 요구를 적었으면 새로 넣지 않고 고른 장소와 사용자가 정한 시각을 붙인다")
    void userWantMatchingDraftIsPinned() {
        DraftPlan.Want w = new DraftPlan.Want("w1", "place", "해동용궁사 가보기", "해동용궁사", null, null, List.of());
        DraftPlan draft = new DraftPlan("부산", List.of(w), List.of());
        PlaceCandidate temple = new PlaceCandidate(0, 5L, "해동용궁사", "부산", "Spiritual Center", List.of(), "Busan",
                "KR", new BigDecimal("35.18"), new BigDecimal("129.22"), null, null, 1.0, null, null, null, null, false,
                null, null, null, null, "SIGHT", null, false, null);
        Map<String, PlaceCandidate> pinned = new HashMap<>();

        Map<String, DraftItineraryPlanner.UserWant> userById = new HashMap<>();

        DraftPlan out = TripSkeletonPlanner.withUserWants(draft,
                List.of(new DraftItineraryPlanner.UserWant("해동용궁사", "해동용궁사", "sunrise", temple)), pinned,
                userById, new ArrayList<>());

        assertThat(out.wants()).singleElement().satisfies(x -> {
            assertThat(x.id()).isEqualTo("w1");
            assertThat(x.time()).isEqualTo("sunrise");
        });
        assertThat(pinned).containsEntry("w1", temple);
        assertThat(userById).containsKey("w1");
    }

    @Test
    void datedNamedMealMovesToItsDayWhenTheTravelerLeavesMealTimeOpen() {
        var user = new DraftItineraryPlanner.UserWant("마지막 날 해안식당에서 수프", "해안식당",
                null, null, false, true, "수프", null);
        var modelWish = new DraftPlan.Want("food", "food", "해안식당 수프", "해안식당",
                "수프", null, List.of("해안식당"));
        var draft = new DraftPlan("", List.of(modelWish), List.of(
                new DraftPlan.Day(1, "도심", null, List.of(new DraftPlan.Item("lunch", "meal", "해안식당",
                        "도심", true, "food", null, null)), List.of()),
                new DraftPlan.Day(2, "도심", null, List.of(), List.of())));
        Map<String, DraftItineraryPlanner.UserWant> users = new HashMap<>();
        var merged = TripSkeletonPlanner.withUserWants(draft, List.of(user), new HashMap<>(), users, new ArrayList<>());

        var result = TripSkeletonPlanner.alignRequestedMeals(merged, users, LocalDate.of(2027, 5, 1), 2);

        assertThat(result.days().getFirst().items()).isEmpty();
        assertThat(result.days().getLast().items()).singleElement()
                .satisfies(item -> assertThat(item.name()).isEqualTo("해안식당"));
    }

    @Test
    void requiredDishKeepsTheOriginalMealAndDayAfterModelParaphrase() {
        var asked = ExplicitWishScope.requiredDishes("둘째 날 저녁에는 순두부를 꼭 먹고 싶어요.").getFirst();
        assertThat(ExplicitWishScope.requiredDishes("순두부를 꼭 먹고 싶지 않아요.")).isEmpty();
        assertThat(ExplicitWishScope.requiredDishes("점심에는 해안식당에서 국수를 먹고 싶어요.")).isEmpty();
        var user = new DraftItineraryPlanner.UserWant(asked.text(), null, null, null, false, false, asked.dish(), asked.meal());
        var fromModel = new DraftPlan.Want("w1", "food", "첫날 순두부 점심", null, "순두부", "morning", List.of());
        var draft = new DraftPlan("짧은 여행", List.of(fromModel), List.of(
                new DraftPlan.Day(1, "도심", null, List.of(new DraftPlan.Item("lunch", "meal", "순두부", "도심", false, "w1",
                        null, null)), List.of()), new DraftPlan.Day(2, "도심", null, List.of(), List.of())));
        Map<String, DraftItineraryPlanner.UserWant> scope = new HashMap<>();
        var merged = TripSkeletonPlanner.withUserWants(draft, List.of(user), new HashMap<>(), scope, new ArrayList<>());
        var result = TripSkeletonPlanner.alignRequestedMeals(merged, scope, java.time.LocalDate.of(2027, 2, 22), 2);

        assertThat(result.wants()).singleElement().satisfies(w -> {
            assertThat(w.id()).isEqualTo("w1");
            assertThat(w.text()).isEqualTo(asked.text());
            assertThat(w.food()).isEqualTo("순두부");
            assertThat(w.time()).isNull();
        });
        assertThat(result.days().getFirst().items()).isEmpty();
        assertThat(result.days().getLast().items()).singleElement().satisfies(i2 -> {
            assertThat(i2.slot()).isEqualTo("dinner");
            assertThat(i2.placeNamed()).isFalse();
        });
    }

    @Test
    void breakfastRemainsInTheMorningWithoutAnExplicitLunchRequest() {
        var user = new DraftItineraryPlanner.UserWant("아침에는 죽을 꼭 먹고 싶어요", null, null, null,
                false, false, "죽", "아침");
        var draft = new DraftPlan("여행", List.of(), List.of(new DraftPlan.Day(1, "도심", null, List.of(), List.of())));
        Map<String, DraftItineraryPlanner.UserWant> scope = new HashMap<>();
        var merged = TripSkeletonPlanner.withUserWants(draft, List.of(user), new HashMap<>(), scope, new ArrayList<>());
        var placed = TripSkeletonPlanner.alignRequestedMeals(merged, scope, java.time.LocalDate.of(2027, 2, 22), 1);
        var want = placed.wants().getFirst();

        assertThat(DraftItineraryPlanner.mealSlots(placed.days().getFirst(), Map.of(want.id(), want)))
                .singleElement().satisfies(item -> assertThat(item.slot()).isEqualTo("morning"));
    }

    @Test
    void recognizesAnIntendedFoodTourRatherThanAnOrdinaryFoodPreference() {
        assertThat(ExplicitWishScope.foodTour("이번 여행은 맛집 투어를 하고 싶어요.")).isTrue();
        assertThat(ExplicitWishScope.foodTour("테마: 먹방 여행")).isTrue();
        assertThat(ExplicitWishScope.foodTour("맛집 투어는 원하지 않아요.")).isFalse();
        assertThat(ExplicitWishScope.foodTour("지역 맛집과 명소를 추천해 주세요.")).isFalse();
    }

    @Test
    void readsOrderedNightsAndExplicitTransferWithoutUsingDraftWording() {
        var places = java.util.Set.of("서울", "춘천");
        assertThat(ExplicitWishScope.namedStays("가족과 서울 1박, 춘천 2박. 다음엔 원주 2박 정도.", places::contains))
                .extracting(com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout.Stay::area)
                .containsExactly("서울", "춘천");
        assertThat(ExplicitWishScope.transfer("2일차 철도로 서울에서 춘천으로 이동해요"))
                .isEqualTo(new ExplicitWishScope.Transfer("서울", "춘천", true, "2일차 철도로 서울에서 춘천으로 이동"));
        assertThat(ExplicitWishScope.transfer("2일차 철도로 춘천으로 이동해 둘러본 뒤 마지막 날 출발해요").text())
                .isEqualTo("2일차 철도로 춘천으로 이동");
        assertThat(ExplicitWishScope.transfer("서울에서 철도박물관을 꼭 방문해요")).isNull();
    }

    @Test
    @DisplayName("도시 배분 요구에서 도시별 날 수를 읽는다")
    void readsCityDays() {
        assertThat(TripSkeletonPlanner.cityDaysOf("서울 1일, 전주 3일", List.of("서울", "전주")))
                .isEqualTo(Map.of("서울", 1, "전주", 3));
        assertThat(TripSkeletonPlanner.cityDaysOf("부산과 경주를 둘러보고 싶어요", List.of("부산", "경주"))).isEmpty();
    }

    @Test
    @DisplayName("출발 시각 없는 마지막 날에 둔 저녁 요구는 저녁이 있는 앞날로 옮긴다")
    void eveningWantLeavesDayWithoutEvening() {
        DraftPlan.Want night = new DraftPlan.Want("w1", "place", "반포한강공원 야경", "반포한강공원", null, "evening",
                List.of("반포한강공원"));
        DraftPlan.Item item = new DraftPlan.Item("evening", "night", "반포한강공원", "반포", true, "w1", null, null);
        DraftPlan draft = new DraftPlan("서울", List.of(night), List.of(
                new DraftPlan.Day(1, "종로", "종로", List.of(), List.of()),
                new DraftPlan.Day(2, "반포", null, List.of(item), List.of())));
        List<String> notes = new ArrayList<>();

        DraftPlan out = TripSkeletonPlanner.withTimedWantsOnFeasibleDays(draft,
                TripPlannerTest.request(java.time.LocalTime.of(13, 0), null), 2, notes, new ArrayList<>(),
                new java.util.HashSet<>());

        assertThat(out.days().get(0).items()).singleElement().satisfies(i -> {
            assertThat(i.want()).isEqualTo("w1");
            assertThat(i.slot()).isEqualTo("evening");
        });
        assertThat(out.days().get(1).items()).isEmpty();
        assertThat(notes).hasSize(1);
    }

    @Test
    @DisplayName("첫날 도착이 일출 뒤면 첫날에 둔 일출 요구를 다음 날로 옮기고, 하루 여행이면 넣을 날이 없다고 알린다")
    void sunriseWantLeavesLateArrivalDay() {
        DraftPlan.Want sunrise = new DraftPlan.Want("w1", "place", "해운대 일출", "해운대해수욕장", null, "sunrise",
                List.of("해운대해수욕장"));
        DraftPlan.Item item = new DraftPlan.Item("morning", "sight", "해운대해수욕장", "해운대", true, "w1", null, null);
        DraftPlan twoDays = new DraftPlan("부산", List.of(sunrise), List.of(
                new DraftPlan.Day(1, "해운대", "해운대", List.of(item), List.of()),
                new DraftPlan.Day(2, "해운대", null, List.of(), List.of())));
        java.util.Set<String> infeasible = new java.util.HashSet<>();

        DraftPlan moved = TripSkeletonPlanner.withTimedWantsOnFeasibleDays(twoDays,
                TripPlannerTest.request(java.time.LocalTime.of(13, 0), null), 2, new ArrayList<>(), new ArrayList<>(),
                infeasible);

        assertThat(moved.days().get(0).items()).isEmpty();
        assertThat(moved.days().get(1).items()).singleElement().satisfies(i -> assertThat(i.slot()).isEqualTo("morning"));
        assertThat(infeasible).isEmpty();

        DraftPlan oneDay = new DraftPlan("부산", List.of(sunrise), List.of(
                new DraftPlan.Day(1, "해운대", null, List.of(item), List.of())));
        List<String> conflicts = new ArrayList<>();
        TripSkeletonPlanner.withTimedWantsOnFeasibleDays(oneDay,
                TripPlannerTest.request(java.time.LocalTime.of(13, 0), null), 1, new ArrayList<>(), conflicts,
                infeasible);

        assertThat(infeasible).containsExactly("w1");
        assertThat(conflicts).singleElement().asString().contains("일출 전에 닿을 수 있는 날이 없어");
    }

    @Test
    @DisplayName("초안이 날에 두지 않은 요구는 문장에 도시 이름이 없어도 장소와 가까운 권역의 날에 넣는다")
    void missingWantGoesToNearestAreaDay() {
        var sapporo = REGISTRY.findByName("삿포로").orElseThrow();
        var furano = REGISTRY.findByName("후라노").orElseThrow();
        var biei = REGISTRY.findByName("비에이").orElseThrow();
        DraftPlan.Want farm = new DraftPlan.Want("w1", "place", "팜 토미타", "팜 토미타", null, null, List.of());
        DraftPlan.Want lake = new DraftPlan.Want("w2", "place", "아오이이케", "아오이이케", null, null, List.of());
        DraftPlan.Item bieiLunch = new DraftPlan.Item("lunch", "meal", "비에이 야채 요리", "비에이", false, null, null, null);
        DraftPlan draft = new DraftPlan("홋카이도", List.of(farm, lake), List.of(
                new DraftPlan.Day(1, "삿포로", null, List.of(), List.of()),
                new DraftPlan.Day(2, "삿포로", null, List.of(), List.of()),
                new DraftPlan.Day(3, "후라노", null, List.of(), List.of()),
                new DraftPlan.Day(4, "삿포로", null, List.of(bieiLunch), List.of()),
                new DraftPlan.Day(5, "삿포로", null, List.of(), List.of())));

        DraftPlan out = TripSkeletonPlanner.withAllWants(draft, 5, List.of("삿포로", "후라노"), new ArrayList<>(),
                Map.of("w1", new double[]{43.4185, 142.4266}, "w2", new double[]{43.493, 142.614}),
                List.of(sapporo, furano, biei), Map.of());

        assertThat(out.days().get(2).items()).extracting(DraftPlan.Item::want).containsExactly("w1");
        assertThat(out.days().get(3).items()).as("권역은 삿포로지만 항목이 비에이인 날").extracting(DraftPlan.Item::want)
                .contains("w2");
    }

    @Test
    void unrecognizedDistrictUsesAllocatedCityBeforeEveningHotelTransfer() {
        var lyon = new Destination("FR", "Lyon", "리옹", 45.76, 4.84, 15, "city", null, List.of(), List.of());
        var dijon = new Destination("FR", "Dijon", "디종", 47.32, 5.04, 15, "city", null, List.of(), List.of());
        var market = new DraftPlan.Want("w1", "place", "시장 산책", "강변 시장", null, null, List.of());
        var draft = new DraftPlan("두 도시", List.of(market), List.of(
                new DraftPlan.Day(1, "리옹", "리옹", List.of(), List.of()),
                new DraftPlan.Day(2, "Presqu’île", "디종", List.of(), List.of()),
                new DraftPlan.Day(3, "디종", "디종", List.of(), List.of()),
                new DraftPlan.Day(4, "디종", null, List.of(), List.of())));
        var result = TripSkeletonPlanner.withAllWants(draft, 4, List.of("리옹", "디종"), new ArrayList<>(),
                Map.of("w1", new double[]{45.77, 4.83}), List.of(lyon, dijon),
                Map.of("1-2", List.of("Lyon"), "3-4", List.of("Dijon"), "unknown", List.of("Dijon")));
        assertThat(result.days().get(1).items()).extracting(DraftPlan.Item::want).containsExactly("w1");
    }

    @Test
    @DisplayName("요구 문장에 여행 도시 이름이 있으면 이름으로 찾은 좌표가 다른 도시를 가리켜도 그 도시의 날에 넣는다")
    void cityNamedWantKeepsCityDay() {
        var busan = com.shg.trip.shgtrip.domain.place.destination.DomesticCities.find("부산").orElseThrow();
        var gyeongju = com.shg.trip.shgtrip.domain.place.destination.DomesticCities.find("경주").orElseThrow();
        DraftPlan.Want want = new DraftPlan.Want("w1", "place", "부산 시장 구경", "시장", null, null, List.of());
        DraftPlan draft = new DraftPlan("부산·경주", List.of(want), List.of(
                new DraftPlan.Day(1, "부산", null, List.of(), List.of()),
                new DraftPlan.Day(2, "부산", null, List.of(), List.of()),
                new DraftPlan.Day(3, "경주", null, List.of(), List.of()),
                new DraftPlan.Day(4, "경주", null, List.of(), List.of())));

        DraftPlan out = TripSkeletonPlanner.withAllWants(draft, 4, List.of("부산", "경주"), new ArrayList<>(),
                Map.of("w1", new double[]{gyeongju.lat(), gyeongju.lng()}), List.of(busan, gyeongju), Map.of());

        assertThat(out.days().get(1).items()).extracting(DraftPlan.Item::want).containsExactly("w1");
    }

    @Test
    @DisplayName("숙소 자리 조건은 묵기로 한 도시 안에서 지킬 수 있으면 남기고, 그 도시 어디에서도 못 지키면 버린다")
    void lodgingNeedKeptWhenCompatibleWithPlannedCity() {
        var biei = REGISTRY.findByName("비에이").orElseThrow();
        var sapporo = REGISTRY.findByName("삿포로").orElseThrow();
        var need = new DraftItineraryPlanner.LodgingNeed(new double[]{43.493, 142.614}, 25, true, "청의 호수 일출");
        List<String> notes = new ArrayList<>();

        assertThat(DraftItineraryPlanner.withinPlannedCities(Map.of(1, need), Map.of(1, biei), notes)).containsKey(1);
        assertThat(DraftItineraryPlanner.withinPlannedCities(Map.of(1, need), Map.of(1, sapporo), notes)).isEmpty();
        assertThat(notes).singleElement().asString().contains("삿포로");
    }

    @Test
    @DisplayName("일출과 숙박 계획이 부딪히면 한쪽을 버리지 않고, 묵기로 한 도시에서 닿는지 보고 못 닿으면 조정을 알린다")
    void sunriseAgainstPlannedStay() {
        var sapporo = REGISTRY.findByName("삿포로").orElseThrow();
        var biei = REGISTRY.findByName("비에이").orElseThrow();
        double[] aoiike = {43.493, 142.614};
        DraftPlan.Want sunrise = new DraftPlan.Want("w1", "place", "청의 호수 일출", "청의 호수", null, "sunrise",
                List.of("청의 호수"));
        DraftPlan.Item item = new DraftPlan.Item("morning", "sight", "청의 호수", "비에이", true, "w1", null, null);
        DraftPlan draft = new DraftPlan("홋카이도", List.of(sunrise), List.of(
                new DraftPlan.Day(1, "삿포로", null, List.of(), List.of()),
                new DraftPlan.Day(2, "비에이", null, List.of(item), List.of())));

        List<String> conflicts = new ArrayList<>();
        java.util.Set<String> infeasible = new java.util.HashSet<>();
        TripSkeletonPlanner.withTimedWantsOnFeasibleDays(draft,
                hokkaido(new DraftItineraryPlanner.Layout(List.of(), Map.of(1, sapporo), Map.of())), 2,
                new ArrayList<>(), conflicts, infeasible, Map.of("w1", aoiike));
        assertThat(infeasible).containsExactly("w1");
        assertThat(conflicts).singleElement().asString().contains("묵기로 한 도시", "숙박 계획을 바꾸거나");

        List<String> none = new ArrayList<>();
        DraftPlan kept = TripSkeletonPlanner.withTimedWantsOnFeasibleDays(draft,
                hokkaido(new DraftItineraryPlanner.Layout(List.of(), Map.of(1, biei), Map.of(biei, "car"))), 2,
                new ArrayList<>(), none, new java.util.HashSet<>(), Map.of("w1", aoiike));
        assertThat(none).as("비에이에 묵고 차로 다니면 일출 전에 닿는다").isEmpty();
        DraftPlan.Item free = new DraftPlan.Item("lunch", "meal", "스프카레", "삿포로", false, null, null, null);
        DraftPlan withFreeItem = new DraftPlan("홋카이도", List.of(sunrise), List.of(
                new DraftPlan.Day(1, "삿포로", null, List.of(free), List.of()),
                new DraftPlan.Day(2, "비에이", null, List.of(item), List.of())));
        assertThat(TripSkeletonPlanner.withTimedWantsOnFeasibleDays(withFreeItem, hokkaido(DraftItineraryPlanner.Layout.NONE),
                2, new ArrayList<>(), new ArrayList<>(), new java.util.HashSet<>(), Map.of()).days())
                .as("요구가 아닌 항목이 있어도 좌표 표를 찾다 멈추지 않는다").hasSize(2);
        assertThat(kept.days().get(1).items()).singleElement().extracting(DraftPlan.Item::want).isEqualTo("w1");
    }

    @Test
    @DisplayName("하룻밤 여행은 떠나는 날이 짧아도 여행지 밖 공항 숙소로 옮기지 않는다")
    void oneNightTripStaysInDestination() {
        PlaceCandidate haneda = airport("Haneda Airport", 35.5494, 139.7798);

        TripSkeletonPlanner.Skeleton out = new TripSkeletonPlanner(mock(DraftPlaceResolver.class),
                mock(TripHubs.class), REGISTRY, mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class)).build(departing("하코네", LocalTime.of(15, 0), haneda));

        assertThat(out.request().lodgingNeeds()).isEmpty();
    }

    @Test
    @DisplayName("여행지에서 묵으면 출발편에 닿지 못하는 날은 하룻밤 여행이어도 공항 가까이 묵는다")
    void departureOutOfReachMovesNightToAirport() {
        PlaceCandidate chitose = airport("New Chitose Airport", 42.7752, 141.6923);

        TripSkeletonPlanner.Skeleton out = new TripSkeletonPlanner(mock(DraftPlaceResolver.class),
                mock(TripHubs.class), REGISTRY, mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class)).build(departing("오타루", LocalTime.of(10, 0), chitose));

        assertThat(out.request().lodgingNeeds()).containsKey(1);
    }

    private static PlaceCandidate airport(String name, double lat, double lng) {
        return new PlaceCandidate(1, 1L, name, name, "Travel and Transportation > Transport Hub > Airport", List.of(),
                null, "JP", BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.0, null, null, null, null,
                false, null, null, null, null, "TRANSIT", null, false, null, null, null, null);
    }

    @Test
    @DisplayName("초안이 이름으로 적은 근교 여행지는 검색 지역에 더하고, 다른 권역의 여행지는 더하지 않는다")
    void namedDayTripAddsRegion() {
        var takayama = REGISTRY.findByName("다카야마").orElseThrow();
        DraftPlan draft = new DraftPlan("다카야마", List.of(), List.of(
                new DraftPlan.Day(1, "다카야마", "다카야마", List.of(
                        new DraftPlan.Item("morning", "sight", "시라카와고", "시라카와고", true, null, null, null),
                        new DraftPlan.Item("afternoon", "sight", "교토", "교토", true, null, null, null)), List.of())));
        VectorEnrichedInput input = new VectorEnrichedInput("다카야마", List.of("culture"), List.of("attraction"),
                "normal", "transit", null, LocalDate.of(2027, 8, 12), LocalDate.of(2027, 8, 13), "다카야마", List.of(),
                "다카야마", "JP", List.of("Takayama"), List.of(), Map.of(), null, null, null, null, Map.of(),
                VectorEnrichedInput.CompanionType.FAMILY, 4, List.of());
        DraftItineraryPlanner.Request base = new DraftItineraryPlanner.Request(input, draft, List.of(takayama), null,
                null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), Set.of(), List.of());

        DraftItineraryPlanner.Request out = new TripSkeletonPlanner(mock(DraftPlaceResolver.class),
                mock(TripHubs.class), REGISTRY, mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class)).withNamedDayTrips(base);

        assertThat(out.input().regions()).containsExactly("Takayama", "Shirakawago");
        assertThat(out.cities()).containsExactly(takayama);
    }

    private static DraftItineraryPlanner.Request departing(String cityName, LocalTime departure, PlaceCandidate hub) {
        var city = REGISTRY.findByName(cityName).orElseThrow();
        DraftPlan draft = new DraftPlan(cityName, List.of(), List.of(
                new DraftPlan.Day(1, cityName, cityName, List.of(), List.of()),
                new DraftPlan.Day(2, cityName, null, List.of(), List.of())));
        VectorEnrichedInput input = new VectorEnrichedInput(cityName, List.of("culture"), List.of("attraction"),
                "normal", "transit", null, LocalDate.of(2027, 7, 3), LocalDate.of(2027, 7, 4), cityName, List.of(),
                cityName, "JP", List.of(city.name()), List.of(), Map.of(), null, null, null, null, Map.of(),
                VectorEnrichedInput.CompanionType.COUPLE, 2, List.of());
        return new DraftItineraryPlanner.Request(input, draft, List.of(city), null, departure, null, hub, List.of(),
                List.of(), Map.of(), null, null, Map.of(), Set.of(), List.of());
    }

    private static DraftItineraryPlanner.Request hokkaido(DraftItineraryPlanner.Layout layout) {
        VectorEnrichedInput input = new VectorEnrichedInput("홋카이도", List.of("nature"), List.of("attraction"), "normal",
                "any", null, java.time.LocalDate.of(2027, 7, 15), java.time.LocalDate.of(2027, 7, 16), "홋카이도",
                List.of(), "홋카이도", "JP", List.of("Sapporo", "Biei"), List.of(), Map.of(), null, null, null, null,
                Map.of(), VectorEnrichedInput.CompanionType.COUPLE, 2, List.of());
        return new DraftItineraryPlanner.Request(input, null, List.of(REGISTRY.findByName("삿포로").orElseThrow()), null,
                null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), java.util.Set.of(), List.of(),
                layout);
    }

    @Test
    @DisplayName("현지어 이름은 일부만 맞는 다른 장소로 요구를 채웠다고 보지 않는다")
    void localNameIsNotLooselyMatchedForWant() {
        DraftPlaceResolver resolver = mock(DraftPlaceResolver.class);
        Place izakaya = Place.builder().id(7L).name("居酒屋白川郷").address("").category("Dining and Drinking > Bar")
                .region("Takayama").latitude(BigDecimal.valueOf(36.14)).longitude(BigDecimal.valueOf(137.25)).build();
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any()))
                .willReturn(new DraftPlaceResolver.Resolution(izakaya, "ok", PlaceNames.Match.FUZZY));
        DraftPlan.Want want = new DraftPlan.Want("w1", "place", "시라카와고", "시라카와고", null, null,
                List.of("시라카와고"), List.of("白川郷"), List.of());
        DraftPlan draft = new DraftPlan("다카야마", List.of(want), List.of(new DraftPlan.Day(1, "다카야마", null,
                List.of(new DraftPlan.Item("morning", "sight", "시라카와고", "시라카와고", true, "w1", null, null)),
                List.of())));
        VectorEnrichedInput input = new VectorEnrichedInput("다카야마", List.of("culture"), List.of("attraction"),
                "normal", "any", new BigDecimal("500000"), LocalDate.of(2027, 5, 1), LocalDate.of(2027, 5, 1),
                "다카야마 여행", List.of(), "다카야마", "JP", List.of("Takayama"), List.of(), Map.of(), null, null, null,
                null, Map.of(), VectorEnrichedInput.CompanionType.COUPLE, 2, List.of());
        DraftItineraryPlanner.Request base = new DraftItineraryPlanner.Request(input, draft,
                List.of(com.shg.trip.shgtrip.domain.place.destination.Destinations.fromClasspath().find("Takayama")
                        .orElseThrow()), null, null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(),
                Set.of(), List.of());

        TripSkeletonPlanner.Skeleton out = new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY, mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class)).build(base);

        assertThat(out.conditions().wants()).singleElement()
                .satisfies(w -> assertThat(w.reach()).isEqualTo(TripConditions.Reach.NOT_FOUND));
    }

    @Test
    void rentalDepartureOnlyReusesTheConfirmedOriginAtTheRequestedTime() {
        var arrival = new TripConditions.Endpoint(12L, "중앙공항 제1터미널");
        var car = new DraftPlan.Want("car", "activity", "첫날 13:00 도착 후 공항에서 렌터카로 출발",
                "중앙공항", null, null, List.of("중앙공항"));
        var time = LocalTime.of(13, 0);
        assertThat(TripSkeletonPlanner.startsAtArrival(car, arrival, "car", time)).isTrue();
        assertThat(TripSkeletonPlanner.startsAtArrival(car, arrival, "transit", time)).isFalse();
        assertThat(TripSkeletonPlanner.startsAtArrival(car, arrival, "car", LocalTime.NOON)).isFalse();
        assertThat(TripSkeletonPlanner.startsAtArrival(car, new TripConditions.Endpoint(14L, "중앙역"),
                "car", time)).isFalse();
        var full = new TripConditions.Endpoint(13L, "중앙국제공항 제1터미널");
        var abbreviated = new DraftPlan.Want("origin", "activity", "중앙공항에서 렌터카로 출발",
                "중앙국제공항", null, null, List.of());
        assertThat(TripSkeletonPlanner.startsAtArrival(abbreviated, full, "car", time)).isTrue();
        assertThat(TripSkeletonPlanner.startsAtArrival(abbreviated, arrival, "car", time)).isFalse();
        var visit = new DraftPlan.Want("visit", "activity", "공항에서 렌터카로 출발해 미술관 방문",
                "미술관", null, null, List.of("미술관"));
        assertThat(TripSkeletonPlanner.startsAtArrival(visit, arrival, "car", time)).isFalse();
    }

    @Test
    void foodPreferencesDoNotCreateFictitiousVenueMenus() {
        String variety = "시장에서 향토 음식을 맛보고 저녁엔 다른 종류를 먹고 싶어요.";
        assertThat(ExplicitWishScope.namedPlaces(variety)).isEmpty();
        assertThat(ExplicitWishScope.requiredDishes(variety)).isEmpty();
        assertThat(ExplicitWishScope.namedPlaces(
                "광장에서 연주를 듣고 저녁으로 새봄식당에서 버섯 국수를 꼭 먹고 싶어요."))
                .containsExactly(new ExplicitWishScope.NamedPlace("새봄식당", "저녁", "버섯 국수"));
        assertThat(ExplicitWishScope.namedPlaces("둘째 날 새봄식당에서 버섯 국수를 꼭 먹고 싶어요."))
                .containsExactly(new ExplicitWishScope.NamedPlace("새봄식당", null, "버섯 국수", "둘째 날 새봄식당"));
    }

    @Test
    void conversationalOriginOnlyReplacesAnEquivalentEndpoint() {
        var hub = new TripConditions.Endpoint(23L, "북부국제공항 제1여객터미널");
        var transfer = new DraftPlan.Want("car", "activity", "첫날 9:00 도착 후 북부공항에서 렌터카로 출발하고 싶어요.",
                "북부국제공항", null, null, List.of("북부국제공항"));
        assertThat(TripSkeletonPlanner.startsAtArrival(transfer, hub, "car", LocalTime.of(9, 0))).isTrue();
        assertThat(TripSkeletonPlanner.startsAtArrival(transfer, hub, "car", LocalTime.of(9, 5))).isFalse();
        assertThat(TripSkeletonPlanner.startsAtArrival(transfer, hub, "walk", LocalTime.of(9, 0))).isFalse();
        var other = new DraftPlan.Want("car", "activity", "북부공항에서 자동차로 출발하기",
                "북부국제공항", null, null, List.of("공항전망대"));
        assertThat(TripSkeletonPlanner.startsAtArrival(other, hub, "car", LocalTime.NOON)).isFalse();
    }

    @Test
    void mealVarietyIsNotASecondDishAndKeepsBothMeals() {
        String text = "점심과 저녁에는 가능한 한 다른 종류로 먹고 싶어요.";
        var want = new DraftPlan.Want("v", "activity", text, null, null, "evening", List.of());
        var output = planMeals(text, want, "만두", "생선구이");
        assertThat(ExplicitWishScope.requiredDishes(text + " 둘째 날 저녁에는 갈비탕을 꼭 먹고 싶어요."))
                .extracting(ExplicitWishScope.RequiredDish::dish).containsExactly("갈비탕");
        assertThat(output.conditions().wants()).isEmpty();
        assertThat(output.request().draft().days().getFirst().items())
                .extracting(DraftPlan.Item::name).containsExactly("만두", "생선구이");
    }

    @Test
    void tastingMenusAreRecoveredOnlyForMatchingUserAndDraftMeals() {
        String raw = "수프 투어를 하고 싶어요. 서로 다른 가게에서 비교할래요.";
        var activity = new DraftPlan.Want("v", "activity", "수프 투어로 가게를 비교", null, null, null, List.of());
        var output = planMeals(raw, activity, "버섯 수프", "수프");
        assertThat(output.conditions().wants()).extracting(TripConditions.Want::food).containsExactly("수프");
        var sight = new DraftPlan.Want("v", "activity", "수프 박물관을 관람", "수프 박물관", null, null, List.of());
        assertThat(planMeals(raw, sight, "수프", "수프").conditions().wants().getFirst().food()).isNull();
        assertThat(planMeals("수프 투어는 원하지 않아요.", activity, "수프", "수프")
                .conditions().wants().getFirst().food()).isNull();
    }

    private static TripSkeletonPlanner.Skeleton planMeals(String description, DraftPlan.Want want,
                                                          String lunch, String dinner) {
        var draft = new DraftPlan("식사", List.of(want), List.of(new DraftPlan.Day(1, "시내", null, List.of(
                new DraftPlan.Item("lunch", "meal", lunch, "시내", false, "v", null, null),
                new DraftPlan.Item("dinner", "meal", dinner, "시내", false, "v", null, null)), List.of())));
        return planDraft(description, draft);
    }

    private static TripSkeletonPlanner.Skeleton planDraft(String description, DraftPlan draft) {
        var resolver = mock(DraftPlaceResolver.class);
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any()))
                .willReturn(DraftPlaceResolver.Resolution.miss("none"));
        return planDraft(description, draft, resolver);
    }

    private static TripSkeletonPlanner.Skeleton planDraft(String description, DraftPlan draft, DraftPlaceResolver resolver) {
        var input = new VectorEnrichedInput("오사카", List.of("food"), List.of("restaurant"),
                "normal", "walk", null, LocalDate.of(2027, 8, 12), LocalDate.of(2027, 8, 12).plusDays(draft.days().size() - 1),
                description, List.of(),
                "오사카", "JP", List.of("Osaka"), List.of(), Map.of(), null, null, null, null, Map.of(),
                VectorEnrichedInput.CompanionType.SOLO, 1, List.of());
        var base = new DraftItineraryPlanner.Request(input, draft, List.of(REGISTRY.findByName("오사카").orElseThrow()),
                null, null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), Set.of(), List.of());
        return new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class)).build(base);
    }
    @Test
    void mealAssignmentDistinguishesAtmosphereAndReturnFromAnActualDish() {
        assertThat(ExplicitWishScope.requiredDishes("저녁은 분위기 좋은 곳으로 부탁해요. 저녁에는 숙소로 돌아갈래요.")).isEmpty();
        assertThat(ExplicitWishScope.requiredDishes("첫날 저녁은 토마토 파스타로 부탁해요."))
                .extracting(ExplicitWishScope.RequiredDish::dish).containsExactly("토마토 파스타");
    }

    @Test
    void conditionalVisitDoesNotTurnIntoTheNameOfAMandatoryPlace() {
        assertThat(ExplicitWishScope.namedPlaces("시간이 되면 유리정원은 꼭 방문하고 싶어요.")).isEmpty();
        assertThat(ExplicitWishScope.namedPlaces("유리정원은 꼭 방문하고 싶어요. 시간이 되면 산책도 해요."))
                .extracting(ExplicitWishScope.NamedPlace::name).containsExactly("유리정원");
    }
    @Test
    void optionalSuggestionStaysSeparateFromTheConfirmedActivity() {
        String text = "유리공방은 꼭 방문하고 싶어요. 계절 행사나 전시가 있다면 가고 싶어요.";
        assertThat(ExplicitWishScope.preference(text, "계절 전시 관람")).isTrue();
        assertThat(ExplicitWishScope.preference(text, "유리공방 방문")).isFalse();
        assertThat(ExplicitWishScope.preference("유리공방 관람", "가능하면 유리공방 관람")).isFalse();
    }
    @Test
    void conditionalWalkDoesNotEraseTheConfirmedMealAfterIt() {
        assertThat(ExplicitWishScope.requiredDishes("시간이 되면 산책하고, 둘째 날 저녁은 파스타로 부탁해요."))
                .extracting(ExplicitWishScope.RequiredDish::dish).containsExactly("파스타");
        assertThat(ExplicitWishScope.namedPlaces("가능하면, 유리공방은 꼭 방문하고 싶어요.")).isEmpty();
    }
    @Test
    void transferKeepsOrdinalAndCalendarDateWhenBothAreSupplied() {
        var t = ExplicitWishScope.transfer("둘째 날인 2027년 10월 11일에 철도로 서부에서 동부까지 이동하고, 택시 없이 다녀요.");
        assertThat(t.from()).isEqualTo("서부");
        assertThat(t.to()).isEqualTo("동부");
        assertThat(t.rail()).isTrue();
        assertThat(t.text()).contains("둘째 날", "10월 11일");
        for (String date : List.of("2027년 1월 20일", "1월 20일", "2027-01-20")) {
            var route = ExplicitWishScope.transfer("둘째 날(" + date + ") 철도로 서부에서 동부까지 이동");
            assertThat(route).isNotNull();
            assertThat(route.text()).contains(date);
            assertThat(route.from()).isEqualTo("서부");
            assertThat(route.to()).isEqualTo("동부");
            assertThat(route.rail()).isTrue();
        }
        assertThat(ExplicitWishScope.transfer("둘째 날인 2027년 10월 11일에 철도로 서부에서 동부까지 이동하지 않아요.")).isNull();
    }

    @Test
    void specificComparisonTourAndHeavyLuggageAreExplicitPreferences() {
        assertThat(ExplicitWishScope.foodTour("국수 투어를 하고 싶어요. 같은 메뉴라도 다른 가게에서 비교하려고요.")).isTrue();
        assertThat(ExplicitWishScope.foodTour("국수 한 번 먹고 미술관 투어를 하고 싶어요.")).isFalse();
        assertThat(ExplicitWishScope.avoidHotelChange("아이랑 짐이 많아서 한 숙소에 연박하고 싶어요.")).isTrue();
        assertThat(ExplicitWishScope.avoidHotelChange("연박 말고 매일 다른 숙소를 체험할래요.")).isFalse();
    }
    @Test
    void inRoomDinnerIsNotAPlaceSearchButANamedHotelVisitStillIs() {
        String request = "첫날 오후에는 호텔로 돌아가서 저녁은 객실에서 먹을게요.";
        var rest = new DraftPlan.Want("r", "activity", "첫날 오후에는 호텔로 돌아가 저녁을 객실에서 먹기",
                null, null, "afternoon", List.of());
        var room = new DraftPlan.Item("afternoon", "experience", "호텔 객실", "호텔", false,
                "r", "객실 식사", null);
        var named = new DraftPlan.Item("afternoon", "experience", "호텔 미술관", "항구", true,
                "r", "전시 관람", null);
        for (var item : List.of(room, named)) {
            var draft = new DraftPlan("휴식", List.of(rest), List.of(
                    new DraftPlan.Day(1, "시내", "시내", List.of(item), List.of()),
                    new DraftPlan.Day(2, "시내", null, List.of(), List.of())));
            var actual = planDraft(request, draft).request().draft();
            if (item == room) {
                assertThat(actual.wants()).isEmpty();
                assertThat(actual.days().getFirst().items()).isEmpty();
            } else {
                assertThat(actual.wants()).extracting(DraftPlan.Want::id).contains("r");
                assertThat(actual.days().getFirst().items()).extracting(DraftPlan.Item::name).contains("호텔 미술관");
            }
        }
    }
    @Test
    void genericEveningOutKeepsTheMealButDoesNotCreateAnUnresolvableAttraction() {
        String request = "첫날 오후에는 숙소로 돌아가 쉬고 저녁에는 외식하고 싶어요.";
        var wish = new DraftPlan.Want("d", "activity", "첫날 오후 숙소 복귀 후 저녁 외식",
                null, null, "evening", List.of());
        var dinner = new DraftPlan.Item("dinner", "meal", "채소 정식", "시내", false, "d", null, null);
        var draft = new DraftPlan("저녁", List.of(wish), List.of(
                new DraftPlan.Day(1, "시내", "시내", List.of(dinner), List.of()),
                new DraftPlan.Day(2, "시내", null, List.of(), List.of())));
        var actual = planDraft(request, draft).request().draft();
        assertThat(actual.wants()).isEmpty();
        assertThat(actual.days().getFirst().items()).singleElement().satisfies(item -> {
            assertThat(item.name()).isEqualTo("채소 정식");
            assertThat(item.want()).isNull();
        });
    }

    @Test
    void aSuggestedVisitDoesNotTurnAnEstimatedSunsetIntoAnAppointment() {
        String request = "첫날 밤에 야경 볼 수 있는 곳도 넣어줘";
        String activity = "12월 20일 첫날 밤 경포호에서 일몰(17:08) 이후 야경 보기";
        assertThat(ExplicitWishScope.preference(request, activity)).isTrue();
        assertThat(ExplicitWishScope.preference("첫날 밤에 야경 명소 한 곳은 반드시 넣어줘", activity)).isFalse();
        assertThat(WantMatcher.withoutSolarEstimate(activity, request)).doesNotContain("17:08").contains("첫날");
        assertThat(WantMatcher.withoutSolarEstimate(activity, request + " / 도착 11:20")).doesNotContain("17:08");
        assertThat(WantMatcher.withoutSolarEstimate(activity, "첫날 17:08부터 꼭 관람")).contains("17:08");
    }

    @Test
    void optionalNamedPlaceKeepsAlternativesAndDoesNotBecomeMandatoryIfResolvable() {
        var wish = new DraftPlan.Want("bonus", "place", "수변공원", "수변공원", null, null, List.of("수변공원"));
        var draft = new DraftPlan("산책", List.of(wish), List.of(
                new DraftPlan.Day(1, "시내", null, List.of(), List.of())));
        var result = planDraft("시간이 되면 수변공원에도 들러 주세요.", draft);
        assertThat(result.conditions().wants()).singleElement().matches(TripConditions.Want::preference);
        assertThat(result.request().draft().days().getFirst().items()).extracting(DraftPlan.Item::want).contains("bonus");
        assertThat(planDraft("예를 들어 수변공원 같은 곳", draft).conditions().wants()).isEmpty();
    }

    @Test
    void revisingSeparatesOrderFromVisitsAndPreservesLinkedItems() {
        var template = departing("오사카", null, null);
        var order = new DraftPlan.Want("route", "activity", "첫날 정원 → 별관 → 갤러리 순서 유지",
                null, null, null, List.of("정원", "별관", "갤러리"));
        var item = new DraftPlan.Item("morning", "sight", "정원", "시내", true, "route", null, null);
        var draft = new DraftPlan("관람", List.of(order), List.of(new DraftPlan.Day(1, "시내", "시내",
                List.of(item), List.of()), template.draft().days().getLast()));
        var revision = new DraftItineraryPlanner.Request(template.input(), null, template.cities(), null,
                null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), Set.of(), List.of(),
                DraftItineraryPlanner.Layout.NONE, List.of(), null, List.of(), true);
        var resolver = mock(DraftPlaceResolver.class);
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any()))
                .willReturn(DraftPlaceResolver.Resolution.miss("none"));
        var planner = new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class));
        var result = planner.build(revision.withDraft(draft));
        assertThat(result.conditions().wants()).isEmpty();
        assertThat(result.request().draft().days().getFirst().items()).singleElement().satisfies(i -> {
            assertThat(i.name()).isEqualTo("정원");
            assertThat(i.want()).isNull();
        });
    }

    @Test
    void triesTheOtherSuggestedSiteForAnOptionalActivity() {
        var view = new DraftPlan.Want("view", "activity", "첫날 밤 전망 감상", null, null, "evening",
                List.of("호수전망대", "강변전망대"));
        var draft = new DraftPlan("산책", List.of(view), List.of(
                new DraftPlan.Day(1, "시내", null, List.of(), List.of())));
        var resolver = mock(DraftPlaceResolver.class);
        var place = confirmedSight(61L, "강변전망대", REGISTRY.findByName("오사카").orElseThrow());
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any())).willAnswer(call ->
                "강변전망대".equals(call.getArgument(0))
                        ? new DraftPlaceResolver.Resolution(place, "ok", PlaceNames.Match.EXACT)
                        : DraftPlaceResolver.Resolution.miss("none"));
        var result = planDraft("가능하면, 첫날 밤 전망 감상도 하고 싶어요", draft, resolver);
        assertThat(result.conflicts()).isEmpty();
        assertThat(result.conditions().wants()).singleElement().satisfies(w -> {
            assertThat(w.preference()).isTrue();
            assertThat(w.placeIds()).contains(61L);
            assertThat(w.timing()).isEqualTo("evening");
        });
    }

    @Test
    void aSavedSelectionIsRequiredButItsNewPreferredTimeDoesNotBecomeAnAppointment() {
        var wish = new DraftPlan.Want("evening", "activity", "첫날 밤 수변정원에서 전망 감상", "수변정원",
                null, "night", List.of("수변정원"));
        var draft = new DraftPlan("산책", List.of(wish), List.of(new DraftPlan.Day(1, "시내", null, List.of(), List.of())));
        var template = planDraft("가능하면 첫날 밤에 전망 감상도 해요", draft).request();
        var sight = confirmedSight(82L, "수변정원", template.cities().getFirst());
        var selected = new DraftItineraryPlanner.UserWant(sight.getName(), sight.getName(), null,
                PlaceCandidates.of(sight, 0).asUserSelected(), false);
        var revision = new DraftItineraryPlanner.Request(template.input(), draft, template.cities(), null,
                null, null, null, List.of(), List.of(selected), Map.of(), null, null, Map.of(), Set.of(), List.of(),
                DraftItineraryPlanner.Layout.NONE, List.of(), null, List.of(), true);
        var planner = new TripSkeletonPlanner(mock(DraftPlaceResolver.class), mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class));
        var result = planner.build(revision);
        assertThat(result.conditions().wants()).filteredOn(TripConditions.Want::required).singleElement().satisfies(w -> {
            assertThat(w.exactPlace()).isTrue();
            assertThat(w.placeIds()).containsExactly(82L);
            assertThat(w.timing()).isNull();
        });
        assertThat(result.conditions().wants()).filteredOn(TripConditions.Want::preference).singleElement()
                .satisfies(w -> assertThat(w.timing()).isEqualTo("evening"));
        assertThat(result.request().draft().days().getFirst().items()).singleElement().satisfies(item -> {
            assertThat(item.name()).isEqualTo(sight.getName());
            assertThat(item.slot()).isNotEqualTo("evening");
        });
        assertThat(result.conflicts()).isEmpty();
    }

    @Test
    void unassignedGenericDinnerUsesMealSlotInsteadOfInventingAnAttraction() {
        var wish = new DraftPlan.Want("d", "activity", "저녁 먹기", null, null, "evening", List.of());
        var draft = new DraftPlan("관광", List.of(wish), List.of(
                new DraftPlan.Day(1, "시내", "시내", List.of(), List.of()),
                new DraftPlan.Day(2, "시내", null, List.of(), List.of())));
        var result = planDraft("저녁 먹기", draft);
        assertThat(result.request().draft().days().getFirst().items()).singleElement().satisfies(item -> {
            assertThat(item.kind()).isEqualTo("meal");
            assertThat(item.slot()).isEqualTo("dinner");
            assertThat(item.placeNamed()).isFalse();
        });
        assertThat(result.conditions().wants()).singleElement().satisfies(w ->
                assertThat(w.reach()).isNotEqualTo(TripConditions.Reach.NOT_FOUND));
    }

    @Test
    void scopedDinnerKeepsNamedMealsAndDoesNotDuplicateAnExistingSlot() {
        var wish = new DraftPlan.Want("d", "activity", "둘째 날 저녁 먹기", null, null, "evening", List.of());
        var restaurant = new DraftPlan.Item("dinner", "meal", "예약한 식당", "시내", true, null, null, null);
        for (var existing : List.of(List.<DraftPlan.Item>of(), List.of(restaurant))) {
            var draft = new DraftPlan("관광", List.of(wish), List.of(
                    new DraftPlan.Day(1, "시내", "시내", List.of(restaurant), List.of()),
                    new DraftPlan.Day(2, "시내", null, existing, List.of())));
            var days = planDraft(wish.text(), draft).request().draft().days();
            assertThat(days.getFirst().items()).containsExactly(restaurant);
            assertThat(days.getLast().items()).singleElement().satisfies(item -> {
                assertThat(item.slot()).isEqualTo("dinner");
                if (existing.isEmpty()) assertThat(item.want()).isEqualTo("d");
                else assertThat(item).isEqualTo(restaurant);
            });
        }
    }

    @Test
    void breakfastAtLodgingDoesNotCreateAMandatoryRestaurant() {
        assertThat(ExplicitWishScope.requiredDishes("다음 날 아침은 호텔 조식으로 해결할게요.")).isEmpty();
        assertThat(ExplicitWishScope.requiredDishes("첫날 아침은 숙소 조식. 둘째 날 점심은 파스타로 부탁해요."))
                .extracting(ExplicitWishScope.RequiredDish::dish).containsExactly("파스타");
        assertThat(ExplicitWishScope.requiredDishes("아침에 죽을 꼭 먹고 싶어요."))
                .extracting(ExplicitWishScope.RequiredDish::dish).containsExactly("죽");
    }

    @Test
    void includeDishPreservesDayAndPeriodWithoutTreatingThemAsPartOfTheName() {
        for (String verb : List.of("넣어 주세요", "포함해 줘", "먹고 싶어요")) {
            String text = "첫날 점심에 순두부를 꼭 " + verb + ".";
            assertThat(ExplicitWishScope.confirmedLists(text)).isEmpty();
            assertThat(ExplicitWishScope.requiredDishes(text)).singleElement().satisfies(w -> {
                assertThat(w.meal()).isEqualTo("점심");
                assertThat(w.dish()).isEqualTo("순두부");
                assertThat(w.text()).contains("첫날");
            });
        }
        assertThat(ExplicitWishScope.requiredDishes("첫날 점심에 가능하면 순두부를 꼭 넣어 주세요.")).isEmpty();
        assertThat(ExplicitWishScope.requiredDishes("첫날 점심에 새봄식당을 꼭 넣어 주세요.")).isEmpty();
        assertThat(ExplicitWishScope.confirmedLists("정원을 꼭 넣어 주세요.")).containsExactly("정원");
    }

    @Test
    void scopedRestaurantRemainsAnExactVisitAndNotADish() {
        String text = "둘째 날 저녁에 새봄식당을 꼭 넣어 주세요.";
        assertThat(ExplicitWishScope.confirmedLists(text)).isEmpty();
        assertThat(ExplicitWishScope.requiredDishes(text)).isEmpty();
        assertThat(ExplicitWishScope.namedPlaces(text)).singleElement().satisfies(w -> {
            assertThat(w.name()).isEqualTo("새봄식당");
            assertThat(w.meal()).isEqualTo("저녁");
            assertThat(w.visitText()).contains("둘째 날");
        });
    }

    @Test
    void hotelBreakfastDoesNotPromoteAnUnboundModelMealToLunch() {
        var wish = new DraftPlan.Want("b", "food", "호텔 조식", null, "조식", "breakfast", List.of());
        var breakfast = new DraftPlan.Item("morning", "meal", "호텔 조식", "시내", false, "b", null, null);
        var lunch = new DraftPlan.Item("lunch", "meal", "정식", "시내", false, null, null, null);
        var draft = new DraftPlan("관광", List.of(wish), List.of(
                new DraftPlan.Day(1, "시내", "시내", List.of(), List.of()),
                new DraftPlan.Day(2, "시내", null, List.of(breakfast, lunch), List.of())));
        for (String text : List.of("다음 날 아침은 호텔 조식으로 해결할게요.",
                "다음 날 아침 호텔 조식 먹기 / 이동: 대중교통", "숙소 조식 먹기/ 이동: 도보")) {
            var result = planDraft(text, draft);
            assertThat(result.request().draft().days().getLast().items()).containsExactly(lunch);
            assertThat(result.conditions().wants()).isEmpty();
        }
        assertThat(ExplicitWishScope.lodgingBreakfast("호텔 조식당에서 먹기 / 이동: 도보")).isFalse();
    }

    @Test
    void regionalDinnerIsRecoveredInTheKnownAreaAndNotAsASight() {
        String text = "둘째 날 저녁 오사카에서 식사";
        var wish = new DraftPlan.Want("d", "activity", text, null, null, "evening", List.of());
        var draft = new DraftPlan("관광", List.of(wish), List.of(
                new DraftPlan.Day(1, "시내", "시내", List.of(), List.of()),
                new DraftPlan.Day(2, "시내", null, List.of(), List.of())));
        var template = planDraft(text, draft).request();
        var layout = new DraftItineraryPlanner.Layout(template.cities(), Map.of(), Map.of());
        var base = new DraftItineraryPlanner.Request(template.input(), draft, template.cities(), null,
                null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), Set.of(), List.of(),
                layout, List.of(), null, List.of(), false);
        var planner = new TripSkeletonPlanner(mock(DraftPlaceResolver.class), mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class));
        var result = planner.build(base);
        assertThat(result.request().draft().days().getFirst().items()).isEmpty();
        assertThat(result.request().draft().days().getLast().items()).singleElement().satisfies(item -> {
            assertThat(item.kind()).isEqualTo("meal");
            assertThat(item.slot()).isEqualTo("dinner");
            assertThat(DraftItineraryPlanner.dishOf(item, wish, result.request()).regional().area().name())
                    .isEqualTo("오사카");
        });
    }

    @Test
    void aTimeOfDayDoesNotTurnVisitsOrActivitiesIntoMenus() {
        for (String target : List.of("미술관", "수족관", "공연", "뮤지컬", "한복 체험", "서점", "타코야키 박물관",
                "도서관 본점", "카페", "카페 한 군데 들르기", "City Gallery", "音楽堂")) {
            for (String prefix : List.of("첫날 저녁에 ", "둘째 날 점심에는 ", "아침에 ")) {
                String subject = prefix + target;
                String request = subject + "을 꼭 넣어 주세요.";
                assertThat(ExplicitWishScope.requiredDishes(request)).as(request).isEmpty();
                assertThat(ExplicitWishScope.namedPlaces(request)).as(request)
                        .noneMatch(p -> p.meal() != null || p.dish() != null);
                assertThat(ExplicitWishScope.confirmedLists(request)).as(request).containsExactly(subject);
                assertThat(ExplicitWishScope.periodTarget(subject).target()).isEqualTo(target);
            }
            assertThat(ExplicitWishScope.requiredDishes("첫날 저녁은 " + target + ".")).as(target).isEmpty();
        }
    }

    @Test
    void mealEvidenceOutweighsNeitherUncertaintyNorAnExplicitVenue() {
        for (String menu : List.of("순두부", "칼국수", "카레", "중국 음식", "うどん", "phở", "dim sum")) {
            assertThat(ExplicitWishScope.requiredDishes("둘째 날 점심에 " + menu + "를 꼭 넣어 주세요."))
                    .as(menu).extracting(ExplicitWishScope.RequiredDish::dish).containsExactly(menu);
        }
        for (String text : List.of("첫날 저녁은 가능하면 카레.", "둘째 날 점심에 카레를 꼭 넣지 마세요.",
                "첫날 저녁은 공연 관람으로 부탁해요.", "첫날 점심은 순두부 박물관.", "첫날 저녁은 공연을 볼래요.",
                "첫날 저녁에 타코야키와 공연을 꼭 넣어 주세요.", "첫날 아침은 호텔 조식으로 해결할게요.",
                "피할 음식: 점심은 카레", "첫날 저녁에 카레를 꼭 먹고 싶지 않아요.")) {
            assertThat(ExplicitWishScope.requiredDishes(text)).as(text).isEmpty();
        }
        assertThat(ExplicitWishScope.requiredDishes("첫날 저녁에 바클라바를 꼭 먹고 싶어요."))
                .extracting(ExplicitWishScope.RequiredDish::dish).containsExactly("바클라바");
    }

    @Test
    void shortenedVisitKeepsIdentityAndCorrectsTheWrongDayWithoutBecomingAMeal() {
        var city = REGISTRY.findByName("오사카").orElseThrow();
        var resolver = mock(DraftPlaceResolver.class);
        var museum = confirmedSight(91L, "유리미술관", city);
        given(resolver.requiredVisit(museum.getName(), "sight", List.of(city.name()), List.of(city.nameKo())))
                .willReturn(museum);
        String request = "둘째 날 저녁에 유리미술관을 꼭 넣어 주세요.";
        var wish = new DraftPlan.Want("a", "place", museum.getName(), museum.getName(), null, "evening", List.of());
        var item = new DraftPlan.Item("morning", "sight", museum.getName(), "시내", true, "a", "유리 공예 감상", null);
        var draft = new DraftPlan("관광", List.of(wish), List.of(
                new DraftPlan.Day(1, "시내", "시내", List.of(item), List.of()),
                new DraftPlan.Day(2, "시내", null, List.of(), List.of())));
        var template = planDraft(request, draft).request();
        var planner = new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class));
        for (boolean revising : List.of(false, true)) {
            var listed = new DraftItineraryPlanner.Request(template.input(), draft, template.cities(), null,
                    null, null, null, List.of(), List.of(), Map.of(), null, null, Map.of(), Set.of(), List.of(),
                    DraftItineraryPlanner.Layout.NONE, List.of(), null, ExplicitWishScope.confirmedLists(request), revising);
            var result = planner.build(listed);
            assertThat(result.request().draft().days().getFirst().items()).isEmpty();
            assertThat(result.request().draft().days().getLast().items()).singleElement()
                    .satisfies(i -> assertThat(i.experience()).isEqualTo("유리 공예 감상"));
            assertThat(result.conditions().wants()).singleElement().satisfies(w -> {
                assertThat(w.text()).isEqualTo("둘째 날 저녁에 유리미술관");
                assertThat(w.placeIds()).containsExactly(91L);
                assertThat(w.required()).isTrue();
                assertThat(w.exactPlace()).isTrue();
                assertThat(w.food()).isNull();
                assertThat(w.meal()).isNull();
                assertThat(w.timing()).isNotEqualTo("evening");
            });
        }
    }

    @Test
    void conditionsFollowingAPeriodAreNotHardRequirements() {
        for (String condition : List.of("가능하다면", "시간이 있으면", "여유가 있으면", "일정이 맞으면")) {
            for (String target : List.of("미술관", "카레", "온기식당")) {
                String text = "첫날 저녁에 " + condition + " " + target + "을 꼭 넣어 주세요.";
                assertThat(ExplicitWishScope.hasExplicitRequirement(text)).as(text).isFalse();
            }
        }
    }

    @Test
    void aClockIsNotAFieldLabelAndIndependentRequestsKeepSeparateScopes() {
        String request = "첫날 18:30에 유리미술관을 꼭 넣어 주세요 그리고 둘째 날 점심에 카레를 꼭 넣어 주세요.";
        assertThat(ExplicitWishScope.requiredDishes(request)).singleElement().satisfies(d -> {
            assertThat(d.dish()).isEqualTo("카레");
            assertThat(d.meal()).isEqualTo("점심");
            assertThat(d.text()).doesNotContain("첫날");
        });
        var visits = ExplicitWishScope.confirmedLists(request);
        assertThat(visits).containsExactly("첫날 18:30에 유리미술관");
        assertThat(ExplicitWishScope.periodTarget(visits.getFirst()).target()).isEqualTo("유리미술관");
        var scope = WantMatcher.visitScope(visits.getFirst(), null, 2, true);
        assertThat(scope.days()).containsExactly(1);
        assertThat(scope.includesTime(18 * 60 + 30)).isTrue();
        assertThat(scope.includesTime(18 * 60 + 29)).isFalse();
        assertThat(ExplicitWishScope.namedPlaces("첫날 18:30에 유리미술관을 꼭 방문해 주세요."))
                .extracting(ExplicitWishScope.NamedPlace::name).containsExactly("유리미술관");
        assertThat(ExplicitWishScope.confirmedLists("공연 그리고 체험을 꼭 넣어 주세요.")).containsExactly("공연 그리고 체험");
    }

    @net.jqwik.api.Property(tries = 70, seed = "25190")
    void unseenSubjectsKeepTheirActionAndClock(
            @net.jqwik.api.ForAll @net.jqwik.api.constraints.IntRange(min = 1000, max = 999999) int suffix) {
        for (String name : List.of("루에" + suffix, "アノ" + suffix, "Zuq" + suffix)) {
            assertThat(PlaceCategoryConstants.isDishTerm(name)).isFalse();
            for (String verb : List.of("먹고 싶어요", "주문할래요", "맛보고 싶어요")) {
                String text = "둘째 날 저녁 18:43에 " + name + "을 꼭 " + verb;
                var meals = ExplicitWishScope.requiredDishes(text);
                assertThat(meals).as(text).containsExactly(new ExplicitWishScope.RequiredDish(text, name, "저녁"));
                var scope = WantMatcher.visitScope(meals.getFirst().text(), null, 3);
                assertThat(scope.days()).containsExactly(2);
                assertThat(scope.minute()).isEqualTo(1123);
                assertThat(ExplicitWishScope.requiredDishes("가능하면 " + text)).isEmpty();
            }
            assertThat(ExplicitWishScope.namedPlaces("첫날 " + name + "를 꼭 방문하고 싶어요."))
                    .extracting(ExplicitWishScope.NamedPlace::name).containsExactly(name);
            assertThat(ExplicitWishScope.experiences("첫날 " + name + "에서 " + name + "을 꼭 체험하고 싶어요."))
                    .extracting(ExplicitWishScope.Experience::target).containsExactly(name);
        }
    }

    @Test
    void userEvidenceSurvivesWrongKindsOmissionsAliasesAndReordering() throws Exception {
        String target = "Nulessa902";
        String request = "둘째 날 저녁에 " + target + "를 꼭 먹고 싶어요.";
        var food = new DraftPlan.Want("f", "food", target, null, target, "morning", List.of("임의식당"),
                List.of("別の店"), List.of("대체요리"));
        var sight = new DraftPlan.Want("p", "place", target, "엉뚱한 별관", null, "morning", List.of());
        var activity = new DraftPlan.Want("a", "activity", target, null, null, null, List.of("임의식당"));
        var invented = new DraftPlan.Want("i", "place", "멋대로 넣은 명소", "엉뚱한 별관", null, null, List.of());
        var city = REGISTRY.findByName("오사카").orElseThrow();
        var resolver = mock(DraftPlaceResolver.class);
        given(resolver.resolveNamed(anyString(), anyList(), anyString(), any(), any(), any()))
                .willReturn(DraftPlaceResolver.Resolution.miss("none"));
        var planner = new TripSkeletonPlanner(resolver, mock(TripHubs.class), REGISTRY,
                mock(com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader.class));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var user = new DraftItineraryPlanner.UserWant(request, null, null, null, false, false, target, "저녁");
        TripConditions.Want original = null;
        for (boolean revision : List.of(false, true)) {
            for (var variants : List.of(List.<DraftPlan.Want>of(), List.of(food), List.of(sight), List.of(activity),
                    List.of(invented), List.of(sight, food, activity), List.of(activity, food, sight))) {
                var draft = new DraftPlan("전시", variants, List.of(
                        new DraftPlan.Day(1, "중심", "중심", List.of(), List.of()),
                        new DraftPlan.Day(2, "중심", null, List.of(), List.of())));
                var template = planDraft(request, draft).request();
                var base = new DraftItineraryPlanner.Request(template.input(), draft, List.of(city), null,
                        null, null, null, List.of(request), List.of(user), Map.of(), null, null, Map.of(), Set.of(),
                        List.of(), DraftItineraryPlanner.Layout.NONE, List.of(), null, List.of(), revision);
                var conditions = planner.build(base).conditions();
                var saved = mapper.readValue(mapper.writeValueAsString(conditions), TripConditions.class);
                var required = saved.wants().stream().filter(TripConditions.Want::required).toList();
                assertThat(required).hasSize(1);
                var actual = required.getFirst();
                if (original == null) original = actual;
                assertThat(actual).as(variants.toString()).isEqualTo(original);
                assertThat(actual.intent().scope().days()).containsExactly(2);
                assertThat(actual.food()).isEqualTo(target);
                assertThat(actual.meal()).isEqualTo("저녁");
                assertThat(actual.foodAliases()).isEmpty();
                assertThat(actual.satisfy()).isEmpty();
                assertThat(saved.wants()).filteredOn(w -> !w.required()).allMatch(TripConditions.Want::preference);
            }
        }
    }

    @Test
    void alternativesAreOneConditionAndBothVisitsAreTwo() {
        var either = ExplicitWishScope.experiences("첫날 Lemo38에 가거나 Zir92에 꼭 가고 싶어요");
        assertThat(either).singleElement().satisfies(e -> {
            assertThat(e.required()).isTrue();
            assertThat(e.alternatives()).containsExactly("Lemo38", "Zir92");
        });
        var both = ExplicitWishScope.experiences("첫날 Lemo38와 Zir92에 모두 가고 싶어요");
        assertThat(both).extracting(ExplicitWishScope.Experience::target).containsExactly("Lemo38", "Zir92");
        assertThat(both).noneMatch(ExplicitWishScope.Experience::required);
        assertThat(ExplicitWishScope.namedPlaces("첫날 아침고요관에 꼭 방문하고 싶어요."))
                .extracting(ExplicitWishScope.NamedPlace::name).containsExactly("아침고요관");
    }

    @Test
    void objectOfAnActivityIsSeparateFromTheVenue() {
        var x = ExplicitWishScope.experiences("둘째 날 산들관에서 Roki89 체험을 하고 싶어요");
        assertThat(x).containsExactly(new ExplicitWishScope.Experience("둘째 날 산들관에서 Roki89 체험을 하고 싶어요",
                "산들관", "Roki89", false, List.of()));
    }

    @Test
    void theSameClauseCanSpecifyTwoDistinctRequiredVisits() {
        String words = "Siru10과 Luma23에 모두 꼭 가고 싶어요";
        var first = new DraftItineraryPlanner.UserWant(words, "Siru10", null, null, false, true, null, null);
        var second = new DraftItineraryPlanner.UserWant(words, "Luma23", null, null, false, true, null, null);
        var draft = new DraftPlan("도보", List.of(), List.of());
        for (var asks : List.of(List.of(first, second), List.of(second, first))) {
            var users = new HashMap<String, DraftItineraryPlanner.UserWant>();
            var result = TripSkeletonPlanner.withUserWants(draft, asks, new HashMap<>(), users, new ArrayList<>());
            assertThat(users.values()).containsExactlyInAnyOrder(first, second);
            assertThat(result.wants()).extracting(DraftPlan.Want::place).containsExactlyInAnyOrder("Siru10", "Luma23");
        }
    }

    @Test
    void repeatedIdsAndDraftAliasesCannotReplaceATimedExperience() {
        var ask = new DraftItineraryPlanner.UserWant("Lumu82 야경", "Lumu82", "evening", null);
        var match = new DraftPlan.Want("v", "place", ask.text(), "Other34", null, "morning",
                List.of("Other34"), List.of("別館"), List.of());
        var duplicate = new DraftPlan.Want("v", "food", "Other", null, "Other", null, List.of());
        var result = TripSkeletonPlanner.withUserWants(new DraftPlan("도보", List.of(match, duplicate), List.of()),
                List.of(ask), new HashMap<>(), new HashMap<>(), new ArrayList<>());
        assertThat(result.wants()).containsExactly(new DraftPlan.Want("v", "activity", ask.text(),
                ask.place(), null, ask.time(), List.of(ask.place())));
    }
}
