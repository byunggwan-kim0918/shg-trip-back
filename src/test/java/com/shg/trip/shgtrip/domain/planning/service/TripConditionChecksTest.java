package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Rule;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Severity;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 여행 조건이 있는 판정 입력에서만 보는 규칙을 {@link ItineraryRules}로 확인한다. */
class TripConditionChecksTest {

    @Test
    void lateLunchStillBelongsToTheRestaurantsLunchService() {
        LocalDate monday = LocalDate.of(2027, 6, 7);
        var restaurant = LUNCH.withOpeningHours("MONDAY: 11:30 ~ 15:00 / 16:00 ~ 20:30");
        var step = step(1, 1, "14:00", "14:55", restaurant);
        var visit = new TripConditionChecks.Visit(step, restaurant, 14 * 60, 14 * 60 + 55);
        assertThat(TripConditionChecks.mealPeriod(restaurant, visit, monday)).isEqualTo("lunch");
    }

    @Test
    void anotherPlaceWithTheSameNameCannotFulfillAnExplicitPin() {
        var wish = new TripConditions.Want("해운대해수욕장", null, List.of(), null, TripConditions.Reach.PLACEABLE, true, false,
                List.of(), List.of(), java.util.Set.of(33L));
        var conditions = new TripConditions(List.of(wish), Map.of(), List.of(), false, "any", null, null, "normal", java.util.Set.of(33L));
        assertThat(evaluate(List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT)), 1, conditions))
                .extracting(Violation::rule).contains(Rule.WANT_MISSING);
    }

    @Test
    void unverifiedRequiredDishNeedsAnExplicitDecision() {
        var required = new TripConditions.Want("수프", null, List.of(), "수프", TripConditions.Reach.PLACEABLE, true, false);
        var approved = new TripConditions.Want("굴 요리", null, List.of(), "굴 요리", TripConditions.Reach.PLACEABLE, true, true);
        var day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT));
        assertThat(evaluate(day, 1, conditions(List.of(required, approved), null, null, List.of())))
                .extracting(Violation::rule).contains(Rule.REQUIRED_FOOD_MISSING, Rule.WANT_ACCEPTED_UNMET);
    }

    @Test
    void morningRequestUsesLocalVisitStartAndChecksEveryOccurrence() {
        var want = new TripConditions.Want("해운대해수욕장", "morning", List.of(), null);
        var conditions = conditions(List.of(want), null, null, List.of());
        var noon = step(1, 1, "12:00", "13:30", BEACH_SPOT);
        assertThat(evaluate(List.of(noon), 1, conditions)).extracting(Violation::rule).contains(Rule.WANT_TIME);
        var earlier = step(1, 2, "10:00", "11:30", BEACH_SPOT);
        assertThat(evaluate(List.of(noon, earlier), 2, conditions)).extracting(Violation::rule).doesNotContain(Rule.WANT_TIME);
    }

    @Test
    void requestedViewNeedsPositiveEvidenceAndOptionalityNeverOverridesARequiredVisit() {
        var seen = viewCafe("창문으로 호수가 보이는 좌석이 있습니다.");
        var hidden = viewCafe("호수 근처지만 호수가 보이지 않습니다.");
        var wish = new TripConditions.Want("호수 카페", null, List.of(), null, TripConditions.Reach.PLACEABLE,
                false, false, List.of(), List.of(), java.util.Set.of(), false, null, true);
        var required = new TripConditions.Want("호수 카페", null, List.of(), null, TripConditions.Reach.PLACEABLE,
                true, false, List.of(), List.of(), java.util.Set.of(), false, null, false);
        assertThat(WantMatcher.matches(wish, seen)).isTrue();
        assertThat(WantMatcher.matches(wish, hidden)).isFalse();
        assertThat(WantMatcher.matches(wish, viewCafe(null))).isFalse();
        var result = evaluate(List.of(step(1, 1, "14:00", "15:00", hidden)), 1,
                conditions(List.of(wish, required), null, null, List.of()), List.of(hidden));
        assertThat(result).extracting(Violation::rule).contains(Rule.WANT_NO_SLOT, Rule.WANT_MISSING);
    }

    private static PlaceCandidate viewCafe(String description) {
        return new PlaceCandidate(71, 71L, "호수 카페", null, "Dining and Drinking > Cafe", List.of(), "Busan", "KR",
                BigDecimal.valueOf(35.16), BigDecimal.valueOf(129.16), description, null, 0.0, null, null, null, null,
                false, null, null, null, null, "CAFE", null, false, null, null, null, null);
    }

    @Test
    void genericCafeUsesRoleButSpecificCafeKeepsTheRequestedIdentityOrTrait() {
        var cafe = candidate(71, "모퉁이 쉼터", "Dining and Drinking > Cafe", "CAFE", null);
        var sight = candidate(72, "카페 거리", "Landmarks and Outdoors > Plaza", "SIGHT", null);
        var generic = new TripConditions.Want("카페 가기", null, List.of(), null);
        var hanok = new TripConditions.Want("한옥 카페", null, List.of(cafe.name()), null);
        var specific = new TripConditions.Want("다른 카페", null, List.of(), null);
        var conditions = conditions(List.of(generic, hanok, specific), null, null, List.of());

        assertThat(evaluate(List.of(step(1, 1, "10:00", "11:00", cafe)), 1, conditions, List.of(cafe, sight)))
                .filteredOn(v -> v.rule() == Rule.WANT_MISSING).extracting(Violation::evidence)
                .containsExactly(List.of("한옥 카페"), List.of("다른 카페"));
        assertThat(evaluate(List.of(step(1, 1, "10:00", "11:00", sight)), 1, conditions, List.of(cafe, sight)))
                .anyMatch(v -> v.rule() == Rule.WANT_NO_SLOT && v.evidence().contains("카페 가기"));
        var bakery = candidate(73, "빵집", "Dining and Drinking > Bakery", "CAFE", null);
        assertThat(evaluate(List.of(step(1, 1, "10:00", "11:00", bakery)), 1, conditions, List.of(bakery)))
                .anyMatch(v -> v.rule() == Rule.WANT_NO_SLOT && v.evidence().contains("카페 가기"));
    }

    @Test
    void dateTimeAndDistinctCafeCountHaveToMatchOnTheSameDay() {
        var firstCafe = candidate(71, "첫 카페", "Dining and Drinking > Cafe", "CAFE", null);
        var secondCafe = candidate(72, "둘째 카페", "Dining and Drinking > Cafe", "CAFE", null);
        String text = "5월 2일 오후 3시 이후 카페 두 곳 가기";
        var wish = new TripConditions.Want(text, null, List.of(), null);
        var conditions = conditions(List.of(wish), null, null, List.of());
        var candidates = List.of(firstCafe, secondCafe);
        List<StepData> steps = new ArrayList<>(List.of(
                step(1, 1, "15:00", "16:00", secondCafe),
                step(2, 2, "14:00", "15:00", secondCafe),
                step(3, 2, "15:00", "16:00", firstCafe),
                step(4, 2, "17:00", "18:00", firstCafe)));

        assertThat(evaluate(steps, 2, conditions, candidates)).filteredOn(v -> v.rule() == Rule.WANT_NO_SLOT && v.evidence().contains(text))
                .extracting(Violation::day).containsExactly(2);
        steps.add(step(5, 2, "18:30", "19:30", secondCafe));
        assertThat(evaluate(steps, 2, conditions, candidates)).noneMatch(v -> v.evidence().contains(text)
                && v.rule() == Rule.WANT_NO_SLOT);
    }

    @Test
    void recurringCafeRequirementOnlyWarnsOnDaysThatAreMissingOne() {
        var cafe = candidate(71, "찻집", "Dining and Drinking > Tea Room", "CAFE", null);
        String text = "하루에 카페 한 곳 가기";
        var conditions = conditions(List.of(new TripConditions.Want(text, null, List.of(), null)), null, null, List.of());
        var visits = List.of(step(1, 1, "10:00", "11:00", cafe), step(2, 3, "10:00", "11:00", cafe));
        var filtered = evaluate(visits, 3, conditions, List.of(cafe)).stream()
                .filter(v -> v.rule() == Rule.WANT_NO_SLOT).toList();

        assertThat(filtered).extracting(Violation::day).containsExactly(2);
        var verdict = new ItineraryRules.Verdict(ItineraryRules.VERSION, filtered, 0, 0);
        assertThat(QualityNotices.of(verdict, null)).singleElement().asString().startsWith("2일차 ");
    }

    @Test
    void exactVisitCountRejectsOneExtraCafeVisit() {
        var cafe = candidate(71, "작은 카페", "Dining and Drinking > Cafe", "CAFE", null);
        String text = "카페 정확히 한 번 가기";
        var conditions = conditions(List.of(new TripConditions.Want(text, null, List.of(), null)), null, null, List.of());
        var first = step(1, 1, "10:00", "11:00", cafe);
        var other = step(2, 2, "10:00", "11:00", cafe);

        assertThat(evaluate(List.of(first), 2, conditions, List.of(cafe)))
                .noneMatch(v -> v.rule() == Rule.WANT_NO_SLOT);
        assertThat(evaluate(List.of(first, other), 2, conditions, List.of(cafe)))
                .anyMatch(v -> v.rule() == Rule.WANT_NO_SLOT && v.day() == 0);
    }

    private static final LocalDate START = LocalDate.of(2027, 5, 1);
    private static final String BEACH = "Landmarks and Outdoors > Beach";
    private static final String KOREAN = "Dining and Drinking > Restaurant > Asian Restaurant > Korean Restaurant";
    private static final String SEAFOOD = "Dining and Drinking > Restaurant > Seafood Restaurant";
    private static final String HOTEL = "Travel and Transportation > Lodging > Hotel";
    private static final String STATION = "Travel and Transportation > Transport Hub > Rail Station";

    private static final PlaceCandidate BEACH_SPOT = candidate(1, "해운대해수욕장", BEACH, "SIGHT", null);
    private static final PlaceCandidate LUNCH = candidate(2, "할매국밥", KOREAN, "MEAL", null);
    private static final PlaceCandidate SASHIMI = candidate(3, "바다횟집", SEAFOOD, "MEAL", "seafood");
    private static final PlaceCandidate HOTEL_SPOT = candidate(4, "해운대호텔", HOTEL, "LODGING", null);
    private static final PlaceCandidate BUSAN_STATION = candidate(5, "부산역", STATION, "TRANSIT", null);
    private static final List<PlaceCandidate> ALL = List.of(BEACH_SPOT, LUNCH, SASHIMI, HOTEL_SPOT, BUSAN_STATION);

    private final ItineraryRules rules = new ItineraryRules();

    @Test
    @DisplayName("요구한 장소가 없으면 지킬 수 없는 위반이고, 요구한 음식이 없으면 저장을 막지 않는다")
    void placeWantIsHardFoodWantIsSoft() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        TripConditions conditions = conditions(List.of(
                new TripConditions.Want("감천문화마을", null, List.of(), null),
                new TripConditions.Want("돼지국밥", null, List.of(), "돼지국밥")), null, null, List.of());

        List<Violation> out = evaluate(day, 1, conditions);

        assertThat(out).filteredOn(v -> v.rule() == Rule.WANT_MISSING).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.HARD))
                .extracting(Violation::evidence).asList().containsExactly("감천문화마을");
        assertThat(out).filteredOn(v -> v.rule() == Rule.WANT_FOOD_MISSING).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.SOFT));
    }

    @Test
    @DisplayName("이름으로만 맞는 스텝은 요구를 채운 것으로 보지 않는다")
    void wantNeedsPlaceId() {
        StepData unnamed = new StepData(1, 1, "10:00", "11:30",
                new PlaceData("해운대해수욕장", null, BEACH, "Busan", "KR"), List.of(), null, null, null, null, null, null);
        TripConditions conditions = conditions(List.of(new TripConditions.Want("해운대해수욕장", null, List.of(), null)),
                null, null, List.of());

        assertThat(evaluate(List.of(unnamed), 1, conditions)).extracting(Violation::rule).contains(Rule.WANT_MISSING);
    }

    @Test
    @DisplayName("조건이 있으면 늦게 도착한 첫날의 빈 날은 위반이 아니고, 빈 날은 조건 규칙 하나로만 센다")
    void emptyDayUsesConditions() {
        List<StepData> secondDayOnly = List.of(step(1, 2, "10:00", "11:30", BEACH_SPOT));

        List<Violation> lateArrival = evaluate(secondDayOnly, 2,
                conditions(List.of(), LocalTime.of(19, 0), null, List.of()));
        List<Violation> morningArrival = evaluate(secondDayOnly, 2,
                conditions(List.of(), LocalTime.of(9, 0), null, List.of()));

        assertThat(lateArrival).extracting(Violation::rule).doesNotContain(Rule.DAY_MISSING);
        assertThat(morningArrival).filteredOn(v -> v.rule() == Rule.DAY_MISSING)
                .extracting(Violation::message).containsExactly("1일차에 일정이 없음");
    }

    @Test
    @DisplayName("역으로 떠나는 날은 짓는 쪽과 같은 수속 여유를 두고 출발 시각을 판정한다")
    void departureUsesHubBuffer() {
        TripConditions conditions = conditions(List.of(), null, LocalTime.of(15, 0), List.of());

        assertThat(evaluate(lastDayAt("14:30"), 1, conditions)).extracting(Violation::rule)
                .doesNotContain(Rule.DEPARTURE_MISSED);
        assertThat(evaluate(lastDayAt("14:50"), 1, conditions)).extracting(Violation::rule)
                .contains(Rule.DEPARTURE_MISSED);
    }

    @Test
    @DisplayName("관광 없이 허브로 가는 출발일이 늦으면 편집으로 고칠 수 없는 출발 초과다")
    void hubOnlyDepartureDayIsChecked() {
        TripConditions conditions = conditions(List.of(), null, LocalTime.of(10, 0), List.of());
        StepData station = new StepData(1, 2, "09:29", "09:59",
                new PlaceData(BUSAN_STATION.name(), null, STATION, "Busan", "KR", null, null, 5L, null), List.of(),
                "BUS", 189, null, null, null, null);
        List<StepData> steps = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), station);

        assertThat(evaluate(steps, 2, conditions)).extracting(Violation::rule)
                .contains(Rule.DEPARTURE_UNREACHABLE).doesNotContain(Rule.DEPARTURE_MISSED);
        assertThat(Rule.DEPARTURE_UNREACHABLE.fromRequest).isTrue();
    }

    @Test
    @DisplayName("도착 허브에서 숙소까지 저녁 늦게 닿는 첫날은 착륙이 이르더라도 빈 날로 세지 않는다")
    void longTransferArrivalDayIsNotMissing() {
        StepData station = step(1, 1, "15:00", "16:00", BUSAN_STATION);
        StepData hotel = new StepData(2, 1, "21:57", "22:27",
                new PlaceData(HOTEL_SPOT.name(), null, HOTEL, "Busan", "KR", null, null, 4L, null), List.of(),
                "BUS", 357, null, null, null, null);
        StepData nearHotel = new StepData(2, 1, "16:40", "17:10",
                new PlaceData(HOTEL_SPOT.name(), null, HOTEL, "Busan", "KR", null, null, 4L, null), List.of(),
                "BUS", 40, null, null, null, null);
        List<StepData> secondDay = List.of(step(3, 2, "10:00", "11:30", BEACH_SPOT));
        TripConditions conditions = conditions(List.of(), LocalTime.of(15, 0), null, List.of());

        List<StepData> far = new ArrayList<>(List.of(station, hotel));
        far.addAll(secondDay);
        List<StepData> near = new ArrayList<>(List.of(station, nearHotel));
        near.addAll(secondDay);
        assertThat(evaluate(far, 2, conditions)).extracting(Violation::rule).doesNotContain(Rule.DAY_MISSING);
        assertThat(evaluate(near, 2, conditions)).extracting(Violation::rule).contains(Rule.DAY_MISSING);
    }

    @Test
    @DisplayName("피할 조건에 걸린 장소는 지킬 수 없는 위반이고, 읽지 못한 제약 이름은 건너뛴다")
    void avoidIgnoresUnknownRestriction() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", SASHIMI));
        List<PlaceRestriction> avoid = new ArrayList<>(Arrays.asList(PlaceRestriction.SEAFOOD, null));

        assertThat(evaluate(day, 1, conditions(List.of(), null, null, avoid)))
                .filteredOn(v -> v.rule() == Rule.AVOID).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.HARD));
    }

    @Test
    @DisplayName("출발 허브까지 추정한 이동에는 여유를 더해, 여유 없이는 빠듯한 도착을 지킬 수 있다고 보지 않는다")
    void departureAddsSlackToEstimatedLeg() {
        TripConditions conditions = conditions(List.of(), null, LocalTime.of(15, 0), List.of());
        StepData station = new StepData(3, 1, "14:35", "14:35",
                new PlaceData(BUSAN_STATION.name(), null, STATION, "Busan", "KR", null, null, 5L, null), List.of(),
                "TAXI", 40, null, null, null, null);
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH),
                station);

        assertThat(evaluate(day, 1, conditions)).filteredOn(v -> v.rule() == Rule.DEPARTURE_MISSED).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("추정 이동 여유 10분"));
    }

    @Test
    @DisplayName("일정에 없는 요구는 넣을 수 있었는지·사용자가 직접 정했는지·알고 두기로 했는지로 판정한다")
    void unmetWantRuleFollowsReachAndConsent() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        TripConditions conditions = conditions(List.of(
                new TripConditions.Want("나카스 야타이", null, List.of(), null, TripConditions.Reach.NOT_FOUND, true,
                        false),
                new TripConditions.Want("캐널시티 하카타", null, List.of(), null, TripConditions.Reach.NOT_FOUND, true,
                        true),
                new TripConditions.Want("광안리 야경", "evening", List.of(), null, TripConditions.Reach.NO_SLOT, true,
                        false)), null, null, List.of());

        List<Violation> out = evaluate(day, 1, conditions);

        assertThat(out).filteredOn(v -> v.rule() == Rule.REQUIRED_NOT_FOUND).singleElement().satisfies(v -> {
            assertThat(v.severity()).isEqualTo(Severity.HARD);
            assertThat(v.rule().fromRequest).isTrue();
            assertThat(v.evidence()).containsExactly("나카스 야타이");
        });
        assertThat(out).filteredOn(v -> v.rule() == Rule.WANT_ACCEPTED_UNMET).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.SOFT))
                .extracting(Violation::evidence).asList().containsExactly("캐널시티 하카타");
        assertThat(out).filteredOn(v -> v.rule() == Rule.REQUIRED_NO_SLOT).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.HARD));
        assertThat(out).extracting(Violation::rule).doesNotContain(Rule.WANT_MISSING);
    }

    @Test
    @DisplayName("요구로 넣은 곳의 영업시간을 모르면 지켰다고 보지 않고 미확인으로 남긴다. 문을 여닫지 않는 야외는 빼고 본다")
    void unknownHoursOfWantedPlaceAreUnknown() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        TripConditions conditions = conditions(List.of(
                new TripConditions.Want("해운대해수욕장", null, List.of(), null),
                new TripConditions.Want("할매국밥", null, List.of(), null)), null, null, List.of());

        assertThat(evaluate(day, 1, conditions)).filteredOn(v -> v.rule() == Rule.HOURS_UNKNOWN).singleElement()
                .satisfies(v -> {
                    assertThat(v.severity()).isEqualTo(Severity.UNKNOWN);
                    assertThat(v.evidence()).containsExactly("할매국밥", "할매국밥");
                });
    }

    private static final TripConditions.Area BUSAN_AREA = new TripConditions.Area("부산", 35.18, 129.08, 20, 25);
    private static final TripConditions.Area GYEONGJU_AREA = new TripConditions.Area("경주", 35.84, 129.21, 15, 25);

    @Test
    @DisplayName("들르기로 한 지역에 활동이 하나도 없으면 지킬 수 없는 위반이고 편집 대상이다")
    void visitAreaWithoutActivityIsHard() {
        PlaceCandidate bulguksa = candidateAt(6, "불국사", BEACH, "SIGHT", 35.79, 129.33);
        List<StepData> busanOnly = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        List<StepData> both = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH),
                step(3, 1, "15:00", "16:30", bulguksa));
        TripConditions conditions = layoutConditions(
                new TripConditions.Layout(List.of(BUSAN_AREA, GYEONGJU_AREA), Map.of(), List.of()));
        List<PlaceCandidate> candidates = withAll(bulguksa);

        assertThat(evaluate(busanOnly, 1, conditions, candidates)).filteredOn(v -> v.rule() == Rule.AREA_MISSING)
                .singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.HARD))
                .extracting(Violation::evidence).asList().containsExactly("경주");
        assertThat(Rule.AREA_MISSING.fromRequest).isFalse();
        assertThat(evaluate(both, 1, conditions, candidates)).extracting(Violation::rule)
                .doesNotContain(Rule.AREA_MISSING);
    }

    @Test
    @DisplayName("밤 숙소가 묵기로 한 도시 범위 밖이면 편집으로 고칠 수 없는 지킬 수 없는 위반이다")
    void lodgingOutsidePlannedCityIsHard() {
        PlaceCandidate gyeongjuHotel = candidateAt(7, "경주호텔", HOTEL, "LODGING", 35.83, 129.22);
        TripConditions conditions = layoutConditions(new TripConditions.Layout(List.of(),
                Map.of(1, GYEONGJU_AREA, 2, BUSAN_AREA), List.of()));
        List<PlaceCandidate> candidates = withAll(gyeongjuHotel);
        List<StepData> busanNight = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "21:00", "21:00",
                HOTEL_SPOT));
        List<StepData> gyeongjuNight = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "21:00", "21:00",
                gyeongjuHotel));

        assertThat(evaluate(busanNight, 3, conditions, candidates)).filteredOn(v -> v.rule() == Rule.STAY_MISMATCH && v.day() == 1)
                .singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.HARD))
                .extracting(Violation::evidence).asList().containsExactly("경주", "해운대호텔");
        assertThat(Rule.STAY_MISMATCH.fromRequest).isTrue();
        assertThat(evaluate(gyeongjuNight, 3, conditions, candidates)).filteredOn(v -> v.rule() == Rule.STAY_MISMATCH)
                .extracting(Violation::day).containsExactly(2);
        TripConditions booked = new TripConditions(List.of(), Map.of(), List.of(), false, "transit", null, null, "normal",
                java.util.Set.of(HOTEL_SPOT.placeId()), conditions.layout());
        assertThat(evaluate(busanNight, 3, booked, candidates)).as("예약한 숙소는 저장 관문에서도 id로 따른다")
                .filteredOn(v -> v.rule() == Rule.STAY_MISMATCH).extracting(Violation::day).containsExactly(2);
    }

    @Test
    void aTravelGroupDoesNotMakeTwoCitiesInterchangeableForLodging() {
        var hub = DraftItineraryPlanner.areaOf(new Destination("XX", "East", "East", 35.15, 129.15,
                12, "city", null, List.of(), List.of()));
        var neighbor = DraftItineraryPlanner.areaOf(new Destination("XX", HOTEL_SPOT.region(), "West", 35.16, 129.16,
                12, "city", hub.region(), List.of(), List.of()));
        var cities = List.of(hub, neighbor);
        var day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "20:00", "20:00", HOTEL_SPOT));
        var stay = layoutConditions(new TripConditions.Layout(cities, Map.of(1, hub), List.of()));
        assertThat(hub.coversPlace(HOTEL_SPOT)).isTrue();
        assertThat(evaluate(day, 2, stay)).filteredOn(v -> v.rule() == Rule.STAY_MISMATCH)
                .extracting(Violation::severity).containsExactly(Severity.HARD);
        var otherStay = layoutConditions(new TripConditions.Layout(cities, Map.of(1, neighbor), List.of()));
        assertThat(evaluate(day, 2, otherStay)).extracting(Violation::rule).doesNotContain(Rule.STAY_MISMATCH);
        assertThat(hub.coversNight(HOTEL_SPOT, List.of(hub))).isTrue();
    }

    @Test
    void cityVisitsAllowDistrictLodgingButNotAnotherExplicitCityInTheSameRadius() {
        var hub = DraftItineraryPlanner.areaOf(new Destination("XX", HOTEL_SPOT.region(), "West", 35.16, 129.16,
                12, "city", null, List.of(), List.of()));
        var neighbor = DraftItineraryPlanner.areaOf(new Destination("XX", "East", "East", 35.15, 129.15,
                12, "city", hub.region(), List.of(), List.of()));
        var district = DraftItineraryPlanner.areaOf(new Destination("XX", "Port", "Port", 35.16, 129.16,
                2, "district", hub.region(), List.of(), List.of()));
        assertThat(neighbor.coversNight(HOTEL_SPOT, List.of(hub, neighbor))).isFalse();
        assertThat(district.coversNight(HOTEL_SPOT, List.of(hub, district))).isTrue();
    }

    @Test
    void aWalkThatMustEndBeforeDarkCannotFinishAfterLocalSunset() {
        var want = new TripConditions.Want("해지기 전에 산책을 마치고 싶어요", null, List.of(BEACH_SPOT.name()), null);
        var conditions = conditions(List.of(want), null, null, List.of());
        var walk = step(1, 1, "14:30", "16:00", BEACH_SPOT);
        var late = step(1, 1, "18:00", "20:30", BEACH_SPOT);
        assertThat(evaluate(List.of(walk), 1, conditions)).extracting(Violation::rule)
                .doesNotContain(Rule.WANT_MISSING, Rule.WANT_TIME);
        assertThat(evaluate(List.of(late), 1, conditions)).extracting(Violation::rule)
                .contains(Rule.WANT_TIME);
    }

    @Test
    void daylightDeadlineOnlyAppliesToRequestedDays() {
        var want = new TripConditions.Want("둘째 날 해지기 전에 산책을 마치기", null, List.of(BEACH_SPOT.name()), null);
        var visits = List.of(step(1, 1, "20:00", "20:45", BEACH_SPOT), step(2, 2, "13:00", "14:30", BEACH_SPOT));
        assertThat(evaluate(visits, 2, conditions(List.of(want), null, null, List.of())))
                .extracting(Violation::rule).doesNotContain(Rule.WANT_MISSING, Rule.WANT_TIME);
    }

    @Test
    void aLateEveningVisitDoesNotCoverSunset() {
        var want = new TripConditions.Want("해질 무렵 바다를 보고 싶어요", "evening", List.of(BEACH_SPOT.name()), null);
        var conditions = conditions(List.of(want), null, null, List.of());
        assertThat(evaluate(List.of(step(1, 1, "18:55", "19:40", BEACH_SPOT)), 1, conditions))
                .extracting(Violation::rule).doesNotContain(Rule.WANT_MISSING, Rule.WANT_TIME);
        assertThat(evaluate(List.of(step(1, 1, "22:05", "23:05", BEACH_SPOT)), 1, conditions))
                .extracting(Violation::rule).contains(Rule.WANT_TIME);
    }

    @Test
    void generatedSolarTimesCannotCreateAppointmentsOrEraseActualDates() {
        String request = "해질 무렵 전망대 방문";
        String draft = request + "(5월 1일 19:11, 2일 19:12 일몰)";
        var text = WantMatcher.withoutSolarEstimate(draft, request);
        var want = new TripConditions.Want(text, "evening", List.of(BEACH_SPOT.name()), null);
        var visits = List.of(step(1, 2, "19:00", "19:50", BEACH_SPOT));
        assertThat(evaluate(visits, 2, conditions(List.of(want), null, null, List.of())))
                .extracting(Violation::rule).doesNotContain(Rule.WANT_MISSING, Rule.WANT_TIME);
        assertThat(WantMatcher.withoutSolarEstimate(draft, "저녁 7시에 " + request)).isEqualTo(draft);
        assertThat(WantMatcher.withoutSolarEstimate(draft, "5월 1일 19:11에 " + request)).isEqualTo(draft);
        assertThat(WantMatcher.withoutSolarEstimate(request + "(18:30 입장, 19:11 일몰)", request))
                .contains("18:30 입장");
    }

    @Test
    void oldAreasWithoutKindStillUseRegionAndDistance() throws Exception {
        var old = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
                {"name":"East","lat":35.15,"lng":129.15,"radiusKm":12,"rangeKm":14,"region":"East","parent":"Coast"}
                """, TripConditions.Area.class);
        var neighbor = new TripConditions.Area("West", 35.16, 129.16, 12, 14, HOTEL_SPOT.region(), "Coast");
        assertThat(old.coversNight(HOTEL_SPOT, List.of(old, neighbor))).isFalse();
        assertThat(old.coversNight(HOTEL_SPOT, List.of(old))).isTrue();
    }

    @Test
    void namedEndpointsNeedTheSameHubIdentityAndArrivalTime() {
        var other = candidateAt(99, BUSAN_STATION.name(), BUSAN_STATION.category(), "TRANSIT", 35.12, 129.04);
        var endpoint = new TripConditions.Endpoint(BUSAN_STATION.placeId(), BUSAN_STATION.name());
        var layout = new TripConditions.Layout(List.of(), Map.of(), List.of(), List.of(),
                new TripConditions.Endpoints(endpoint, endpoint));
        var conditions = new TripConditions(List.of(), Map.of(), List.of(), false, "transit",
                LocalTime.of(9, 30), LocalTime.of(17, 30), "normal", java.util.Set.of(), layout);
        var valid = List.of(step(1, 1, "09:30", "10:00", BUSAN_STATION),
                step(2, 1, "10:30", "11:00", BEACH_SPOT), step(3, 1, "15:00", "15:30", BUSAN_STATION));
        var substituted = List.of(step(1, 1, "09:30", "10:00", other),
                valid.get(1), step(3, 1, "15:00", "15:30", other));
        var retimed = List.of(step(1, 1, "10:00", "10:15", BUSAN_STATION), valid.get(1), valid.get(2));
        assertThat(evaluate(valid, 1, conditions, withAll(other))).extracting(Violation::rule)
                .doesNotContain(Rule.WANT_MISSING);
        assertThat(evaluate(substituted, 1, conditions, withAll(other))).filteredOn(v -> v.rule() == Rule.WANT_MISSING)
                .hasSize(2);
        assertThat(evaluate(retimed, 1, conditions, withAll(other))).filteredOn(v -> v.rule() == Rule.WANT_MISSING)
                .hasSize(1);
    }

    @Test
    @DisplayName("렌터카와 버스·택시를 숙소·역이 아닌 곳에서 바꾸면 안내하고, 숙소에서 바꾸거나 걸어서 잇는 것은 그대로 둔다")
    void rentalHandoffAtOrdinaryPlace() {
        PlaceCandidate lake = candidateAt(8, "아오이이케", BEACH, "SIGHT", 35.30, 129.20);
        List<PlaceCandidate> candidates = withAll(lake);
        TripConditions conditions = conditions(List.of(), null, null, List.of());
        List<StepData> handoff = List.of(step(1, 1, "09:00", "09:00", HOTEL_SPOT),
                legStep(2, "10:00", "11:00", lake, "CAR", 50, 30), legStep(3, "12:00", "13:00", LUNCH, "BUS", 50, 30),
                legStep(4, "14:00", "15:00", BEACH_SPOT, "TAXI", 10, 3));
        List<StepData> fromHotel = List.of(step(1, 1, "09:00", "09:00", HOTEL_SPOT),
                legStep(2, "10:00", "11:00", lake, "CAR", 50, 30), legStep(3, "11:10", "12:00", BEACH_SPOT, "WALK", 5, 0.3),
                legStep(4, "12:30", "13:30", LUNCH, "CAR", 40, 30));

        assertThat(evaluate(handoff, 1, conditions, candidates)).filteredOn(v -> v.rule() == Rule.RENTAL_HANDOFF)
                .singleElement().extracting(Violation::evidence).asList().containsExactly("아오이이케");
        assertThat(evaluate(fromHotel, 1, conditions, candidates)).extracting(Violation::rule)
                .doesNotContain(Rule.RENTAL_HANDOFF);
        List<StepData> driveOn = List.of(step(1, 1, "09:00", "09:00", HOTEL_SPOT),
                legStep(2, "10:00", "11:00", lake, "CAR", 50, 30), legStep(3, "13:00", "14:00", LUNCH, "DRIVE", 90, 100));
        assertThat(evaluate(driveOn, 1, conditions, candidates)).as("도시 간 자동차 구간").extracting(Violation::rule)
                .doesNotContain(Rule.RENTAL_HANDOFF);
    }

    @Test
    @DisplayName("렌터카 지역에서 떠나는 구간은 여행 전체의 대중교통 상한이 아니라 차 상한으로 잰다")
    void carAreaLegUsesCarCap() {
        PlaceCandidate farm = candidateAt(9, "팜도미타", BEACH, "SIGHT", 35.84, 129.21);
        PlaceCandidate lake = candidateAt(10, "아오이이케", BEACH, "SIGHT", 35.84, 129.56);
        List<PlaceCandidate> candidates = new ArrayList<>(withAll(farm));
        candidates.add(lake);
        List<StepData> day = List.of(step(1, 1, "10:00", "11:00", farm),
                legStep(2, "12:00", "13:00", lake, "CAR", 40, 32 * 1.3));
        TripConditions.Layout carInGyeongju = new TripConditions.Layout(List.of(), Map.of(),
                List.of(new TripConditions.AreaMode(GYEONGJU_AREA, "car")));

        assertThat(evaluate(day, 1, conditions(List.of(), null, null, List.of()), candidates))
                .extracting(Violation::rule).contains(Rule.LEG_OVER_CAP);
        assertThat(evaluate(day, 1, layoutConditions(carInGyeongju), candidates))
                .extracting(Violation::rule).doesNotContain(Rule.LEG_OVER_CAP);
    }

    private static StepData legStep(int order, String start, String end, PlaceCandidate c, String mode, int minutes,
                                    double roadKm) {
        return new StepData(order, 1, start, end,
                new PlaceData(c.name(), null, c.category(), c.region(), "KR", null, null, c.placeId(), null),
                List.of(), mode, minutes, BigDecimal.valueOf(roadKm), null, null, null);
    }

    private static TripConditions layoutConditions(TripConditions.Layout layout) {
        return new TripConditions(List.of(), Map.of(), List.of(), false, "transit", null, null, "normal",
                java.util.Set.of(), layout);
    }

    private static List<PlaceCandidate> withAll(PlaceCandidate extra) {
        List<PlaceCandidate> out = new ArrayList<>(ALL);
        out.add(extra);
        return out;
    }

    private static PlaceCandidate candidateAt(long id, String name, String category, String role, double lat,
                                              double lng) {
        return new PlaceCandidate((int) id, id, name, null, category, List.of(), "Gyeongju", "KR",
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, role, null, false, null, null, null, null);
    }

    private List<StepData> lastDayAt(String stationStart) {
        return List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH),
                step(3, 1, stationStart, stationStart, BUSAN_STATION));
    }

    private List<Violation> evaluate(List<StepData> steps, int days, TripConditions conditions) {
        return evaluate(steps, days, conditions, ALL);
    }

    private List<Violation> evaluate(List<StepData> steps, int days, TripConditions conditions,
                                     List<PlaceCandidate> candidates) {
        ItineraryRules.Context ctx = new ItineraryRules.Context("normal", "any", START, days, null, Map.of(),
                conditions, "KR", List.of(new ItineraryRules.City("부산", 35.18, 129.08)));
        return rules.evaluate(steps, candidates, ctx, Map.of()).violations();
    }

    private static TripConditions conditions(List<TripConditions.Want> wants, LocalTime arrival, LocalTime departure,
                                             List<PlaceRestriction> avoid) {
        return new TripConditions(wants, Map.of(), avoid, false, "transit", arrival, departure, "normal");
    }

    private static StepData step(int order, int day, String start, String end, PlaceCandidate c) {
        return new StepData(order, day, start, end,
                new PlaceData(c.name(), null, c.category(), "Busan", "KR", null, null, c.placeId(), null),
                List.of(), null, null, null, null, null, null);
    }

    private static PlaceCandidate candidate(long id, String name, String category, String role, String cuisine) {
        return new PlaceCandidate((int) id, id, name, null, category, List.of(), "Busan", "KR",
                BigDecimal.valueOf(35.16), BigDecimal.valueOf(129.16), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, role, cuisine, false, null, null, null, null);
    }

    @Test
    @DisplayName("조건이 있는 새 일정은 첫 스텝 뒤 이동 시간이 없는 구간을 지킬 수 없는 위반으로 본다")
    void missingLegIsHardForNewItinerary() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        ItineraryRules.Context old = new ItineraryRules.Context("normal", "any", START, 1, null);

        assertThat(evaluate(day, 1, conditions(List.of(), null, null, List.of())))
                .filteredOn(v -> v.rule() == Rule.TRAVEL_MISSING).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.HARD))
                .extracting(Violation::evidence).asList().containsExactly("해운대해수욕장", "할매국밥", "");
        assertThat(rules.evaluate(day, ALL, old, Map.of()).violations()).extracting(Violation::rule)
                .doesNotContain(Rule.TRAVEL_MISSING);
    }

    @Test
    @DisplayName("데이터에 없는 요구는 안내만 하고, 피할 조건과 부딪치는 요구는 짓는 쪽의 위반으로 세지 않는다")
    void wantsOutsideGeneratorReach() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        TripConditions conditions = conditions(List.of(
                new TripConditions.Want("오타루 운하", null, List.of(), null, TripConditions.Reach.NOT_FOUND, false,
                        false),
                new TripConditions.Want("흑돼지", null, List.of(), "흑돼지")), null, null,
                List.of(PlaceRestriction.PORK));

        List<Violation> out = evaluate(day, 1, conditions);

        assertThat(out).filteredOn(v -> v.rule() == Rule.WANT_NOT_FOUND).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.SOFT));
        assertThat(out).extracting(Violation::rule).doesNotContain(Rule.WANT_MISSING, Rule.WANT_FOOD_MISSING);
    }

    @Test
    @DisplayName("해수욕장의 공식 이용시간은 입수 시간이라 일출 방문을 영업시간 밖으로 보지 않는다")
    void beachHoursDoNotBlockSunrise() {
        PlaceCandidate beach = new PlaceCandidate(9, 9L, "해운대해수욕장", null,
                "Landmarks and Outdoors > Tourist Attraction", List.of(), "Busan", "KR", BigDecimal.valueOf(35.16),
                BigDecimal.valueOf(129.16), null, null, 0.0, null, "월요일: 09:00 ~ 18:00, 토요일: 09:00 ~ 18:00",
                null, null, false, null, null, null, null, "SIGHT", null, false, null, null, null, null);
        List<StepData> day = List.of(new StepData(1, 1, "06:59", "07:59",
                new PlaceData(beach.name(), null, beach.category(), "Busan", "KR", null, null, 9L, null), List.of(),
                null, null, null, null, null, null));
        ItineraryRules.Context ctx = new ItineraryRules.Context("normal", "any", START, 1, null, Map.of(),
                conditions(List.of(), null, null, List.of()), "KR", List.of());

        assertThat(rules.evaluate(day, List.of(beach), ctx, Map.of()).violations()).extracting(Violation::rule)
                .doesNotContain(Rule.OUTSIDE_HOURS);
    }

    @Test
    @DisplayName("사용자가 직접 고른 곳은 피할 조건에 걸려도, 넣을 날이 없다고 알린 요구는 빠져도 저장을 막지 않는다")
    void chosenPlaceAndInfeasibleWantAreNotHard() {
        List<StepData> day = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", SASHIMI));
        TripConditions conditions = new TripConditions(
                List.of(new TripConditions.Want("반포 야경", "evening", List.of(), null, TripConditions.Reach.NO_SLOT,
                        false, false)), Map.of(),
                List.of(PlaceRestriction.SEAFOOD), false, "transit", null, null, "normal", java.util.Set.of(3L));

        assertThat(evaluate(day, 1, conditions)).extracting(Violation::rule)
                .contains(Rule.WANT_NO_SLOT).doesNotContain(Rule.AVOID, Rule.WANT_MISSING, Rule.WANT_TIME);
    }
    @Test
    void conditionalEventIsStillReportedAndAnExplicitBookingRemainsMandatory() {
        var steps = List.of(step(1, 1, "10:00", "11:30", BEACH_SPOT), step(2, 1, "12:00", "13:00", LUNCH));
        String text = "계절 전시가 있으면 구경";
        for (boolean required : List.of(false, true)) {
            var want = new TripConditions.Want(text, null, List.of("정원 전시장"), null,
                    TripConditions.Reach.PLACEABLE, required, false, List.of(), List.of(),
                    java.util.Set.of(777L), false, null, true);
            var out = evaluate(steps, 1, conditions(List.of(want), null, null, List.of()));
            assertThat(out).extracting(Violation::rule).contains(required ? Rule.WANT_MISSING : Rule.WANT_NO_SLOT);
        }
    }
    @Test
    void hotelRestCountsAsOccupiedTimeButAnEmptyAfternoonIsStillAGap() {
        var c = conditions(List.of(), null, null, List.of());
        var lunch = step(1, 1, "11:30", "12:40", LUNCH);
        var rest = step(2, 1, "13:00", "17:00", HOTEL_SPOT);
        var dinner = step(3, 1, "17:30", "18:30", SASHIMI);
        assertThat(evaluate(List.of(lunch, rest, dinner), 1, c))
                .extracting(Violation::rule).doesNotContain(Rule.LONG_GAP);
        assertThat(evaluate(List.of(lunch, dinner), 1, c))
                .extracting(Violation::rule).contains(Rule.LONG_GAP);
    }

    @Test
    void unmetEveningPreferenceIsScopedAndClearsAfterAValidEveningVisit() {
        var morning = step(1, 1, "10:00", "11:00", BEACH_SPOT);
        var evening = step(1, 1, "20:00", "21:00", BEACH_SPOT);
        var wish = new TripConditions.Want("첫날 밤 전망 감상", "evening", List.of(), null,
                TripConditions.Reach.PLACEABLE, false, false, List.of(), List.of(),
                java.util.Set.of(1L), false, null, true);
        var c = new TripConditions(List.of(wish), Map.of(), List.of(), false, "transit", null, null, "normal",
                java.util.Set.of(1L));
        var misses = evaluate(List.of(morning), 1, c);
        assertThat(misses).extracting(Violation::rule).doesNotContain(Rule.WANT_TIME, Rule.WANT_MISSING);
        assertThat(misses).filteredOn(v -> v.rule() == Rule.WANT_NO_SLOT).singleElement()
                .satisfies(v -> assertThat(v.day()).isOne());
        assertThat(evaluate(List.of(evening), 1, c)).extracting(Violation::rule)
                .doesNotContain(Rule.WANT_NO_SLOT, Rule.WANT_MISSING, Rule.WANT_TIME);
    }

    @Test
    void anUnknownOptionalSiteAndAnUnavailableTimeHaveDifferentNotices() {
        var wish = new TripConditions.Want("근처 독립 서점", null, List.of(), null,
                TripConditions.Reach.NOT_FOUND, false, false, List.of(), List.of(),
                java.util.Set.of(), false, null, true);
        var out = evaluate(List.of(step(1, 1, "09:00", "10:00", BEACH_SPOT)), 1,
                conditions(List.of(wish), null, null, List.of()));
        assertThat(out).filteredOn(v -> v.rule() == Rule.WANT_NOT_FOUND).singleElement()
                .satisfies(v -> assertThat(v.severity()).isEqualTo(Severity.SOFT));
        assertThat(out).extracting(Violation::rule).doesNotContain(Rule.WANT_NO_SLOT, Rule.WANT_MISSING);
    }

    @Test
    void aNightViewNeedsTimeAfterLocalSunset() {
        int set = SolarClock.sunset(START, 35.16, 129.16, "KR");
        var want = new TripConditions.Want("야경 감상", "evening", List.of(), null,
                TripConditions.Reach.PLACEABLE, false, false, List.of(), List.of(),
                java.util.Set.of(1L), false, null, true);
        var c = new TripConditions(List.of(want), Map.of(), List.of(), false, "walk", null, null, "normal",
                java.util.Set.of(1L));
        var tooEarly = step(1, 1, ScheduleTimes.formatMinutes(set - 25), ScheduleTimes.formatMinutes(set - 1), BEACH_SPOT);
        var after = step(1, 1, ScheduleTimes.formatMinutes(set), ScheduleTimes.formatMinutes(set + 50), BEACH_SPOT);
        assertThat(evaluate(List.of(tooEarly), 1, c)).extracting(Violation::rule).contains(Rule.WANT_NO_SLOT);
        assertThat(evaluate(List.of(after), 1, c)).extracting(Violation::rule).doesNotContain(Rule.WANT_NO_SLOT);
    }

    @Test
    void genericDinnerNeedsAMealOnTheRequestedDayAndNotAPlaceName() {
        var dinner = new TripConditions.Want("둘째 날 저녁 먹기", null, List.of(), null,
                TripConditions.Reach.NOT_FOUND, false, false);
        var c = conditions(List.of(dinner), null, null, List.of());
        var wrong = List.of(step(1, 1, "18:00", "19:10", LUNCH),
                step(2, 2, "12:00", "13:10", SASHIMI), step(3, 2, "18:00", "19:10", BEACH_SPOT));
        assertThat(evaluate(wrong, 2, c)).filteredOn(v -> v.evidence().contains(dinner.text()))
                .singleElement().satisfies(v -> {
                    assertThat(v.day()).isEqualTo(2);
                    assertThat(v.rule()).isEqualTo(Rule.WANT_NO_SLOT);
                });
        var fulfilled = List.of(step(1, 1, "12:00", "13:10", LUNCH),
                step(2, 2, "18:00", "19:10", SASHIMI));
        assertThat(evaluate(fulfilled, 2, c)).filteredOn(v -> v.evidence().contains(dinner.text()))
                .extracting(Violation::rule).containsExactly(Rule.HOURS_UNKNOWN);
    }

    @Test
    void dinnerActivityIsNotASunsetAndCannotReplaceARequiredDishOrRestaurant() {
        var generic = new TripConditions.Want("저녁 먹기", "evening", List.of(), null,
                TripConditions.Reach.PLACEABLE, true, false);
        var restaurant = new TripConditions.Want("저녁 먹기", null, List.of(), null,
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(),
                java.util.Set.of(LUNCH.placeId()), true, "저녁");
        var dish = new TripConditions.Want("저녁에 국밥 먹기", null, List.of(), "국밥",
                TripConditions.Reach.PLACEABLE, true, false);
        var meal = List.of(step(1, 1, "17:50", "19:00", SASHIMI));
        assertThat(evaluate(meal, 1, conditions(List.of(generic), null, null, List.of())))
                .noneMatch(v -> v.severity() == ItineraryRules.Severity.HARD);
        for (var required : List.of(generic, restaurant, dish)) {
            var steps = required == generic ? List.of(step(1, 1, "12:00", "13:00", SASHIMI)) : meal;
            assertThat(evaluate(steps, 1, conditions(List.of(required), null, null, List.of())))
                    .anyMatch(v -> v.severity() == ItineraryRules.Severity.HARD
                            && v.evidence().contains(required.text()));
        }
    }

    @Test
    void aSelectedSightDoesNotFulfilALegacyCafePreference() {
        var cafe = new TripConditions.Want("카페 가기", null, List.of(), null,
                TripConditions.Reach.NOT_FOUND, false, false, List.of(), List.of(),
                java.util.Set.of(BEACH_SPOT.placeId()), false, null, true);
        var conditions = new TripConditions(List.of(cafe), Map.of(), List.of(), false, "walk", null, null,
                "normal", java.util.Set.of(BEACH_SPOT.placeId()));
        var visits = List.of(step(1, 1, "14:00", "15:10", BEACH_SPOT));
        assertThat(evaluate(visits, 1, conditions)).extracting(Violation::rule)
                .contains(Rule.WANT_NO_SLOT).doesNotContain(Rule.WANT_NOT_FOUND);
        var actual = candidate(71, "모퉁이 쉼터", "Dining and Drinking > Cafe", "CAFE", null);
        var fulfilled = List.of(visits.getFirst(), step(2, 1, "15:30", "16:30", actual));
        assertThat(evaluate(fulfilled, 1, conditions, List.of(BEACH_SPOT, actual))).extracting(Violation::rule)
                .doesNotContain(Rule.WANT_NO_SLOT, Rule.WANT_NOT_FOUND);
    }

    @Test
    void cafeCounterRequiresDistinctRealCafes() {
        var cafe = candidate(71, "마당", "Dining and Drinking > Cafe", "CAFE", null);
        var other = candidate(72, "책방", "Dining and Drinking > Cafe", "CAFE", null);
        var want = new TripConditions.Want("카페 두 군데 들르기", null, List.of(), null);
        var c = conditions(List.of(want), null, null, List.of());
        var first = step(1, 1, "10:00", "11:00", cafe);
        for (var second : List.of(cafe, BEACH_SPOT, other)) {
            var result = evaluate(List.of(first, step(2, 1, "15:00", "16:00", second)), 1, c,
                    List.of(cafe, BEACH_SPOT, other));
            assertThat(result.stream().anyMatch(v -> v.rule() == Rule.WANT_NO_SLOT)).isEqualTo(second != other);
        }
    }

    @Test
    void regionalDinnerAcceptsEitherWordOrderButKeepsAreaDayAndTime() {
        var area = new TripConditions.Area("예술 골목", 35.16, 129.16, 1, 2, LUNCH.region(), null);
        var layout = new TripConditions.Layout(List.of(area), Map.of(), List.of());
        for (String text : List.of("첫날 저녁 예술 골목에서 식사", "첫날 예술 골목에서 저녁 식사",
                "첫날 예술 골목에 가서 저녁 먹기", "첫날 저녁에 예술 골목을 방문해 그곳에서 식사하기")) {
            var want = new TripConditions.Want(text, "evening", List.of(), null,
                    TripConditions.Reach.PLACEABLE, true, false);
            var c = new TripConditions(List.of(want), Map.of(), List.of(), false, "walk", null, null,
                    "normal", java.util.Set.of(), layout);
            var valid = step(1, 1, "17:50", "19:00", LUNCH);
            assertThat(evaluate(List.of(valid), 1, c)).noneMatch(v -> v.severity() == ItineraryRules.Severity.HARD);
            for (var wrong : List.of(step(1, 1, "12:00", "13:10", LUNCH), step(1, 2, "18:00", "19:10", LUNCH),
                    step(1, 1, "18:00", "19:10", BEACH_SPOT))) {
                assertThat(evaluate(List.of(wrong), 2, c)).anyMatch(v -> v.severity() == ItineraryRules.Severity.HARD
                        && v.evidence().contains(text));
            }
        }
        assertThat(WantMatcher.areaMeal("첫날(7월 2일) 저녁에 예술 골목에서 식사하기", layout)).isNotNull();
        assertThat(WantMatcher.areaMeal("첫날 저녁 식당에서 식사", layout)).isNull();
        assertThat(WantMatcher.areaMeal("첫날 예술 골목에 가서 저녁으로 국수 먹기", layout)).isNull();
        assertThat(WantMatcher.areaMeal("첫날 저녁에 예술 골목을 방문해 다른 식당에서 식사하기", layout)).isNull();
        assertThat(WantMatcher.areaMeal("첫날 예술 골목에 가서 저녁 먹기",
                new TripConditions.Layout(List.of(area, area), Map.of(), List.of()))).isNull();
    }

    @Test
    void nonMealHasADayAndTimeButNoRestaurantOrSunsetRequirement() {
        for (String period : List.of("점심", "저녁")) {
            String text = "둘째 날 " + period + "에 유리미술관";
            var want = new TripConditions.Want(text, null, List.of("유리미술관"), null,
                    TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(),
                    java.util.Set.of(BEACH_SPOT.placeId()), true, null);
            var conditions = conditions(List.of(want), null, null, List.of());
            int hour = "점심".equals(period) ? 12 : 18;
            for (int day : List.of(1, 2)) for (int h : List.of(10, 12, 18)) {
                var steps = List.of(step(1, day, h + ":00", (h + 1) + ":00", BEACH_SPOT));
                var errors = evaluate(steps, 2, conditions).stream().filter(v -> v.evidence().contains(text)
                        && v.severity() == ItineraryRules.Severity.HARD).toList();
                assertThat(errors.isEmpty()).as("%s / day %d at %d", text, day, h).isEqualTo(day == 2 && h == hour);
            }
        }
    }

    @Test
    void selectedIdCannotSubstituteForMenuEvidenceAndAvoidanceCannotHideARequiredSight() {
        var menu = new TripConditions.Want("첫날 점심에 카레", null, List.of(), "카레",
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(),
                java.util.Set.of(LUNCH.placeId()), false, "점심");
        var sight = new TripConditions.Want("첫날 저녁에 해산물 박물관", null, List.of(), null,
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(),
                java.util.Set.of(BEACH_SPOT.placeId()), true, null);
        var c = new TripConditions(List.of(menu, sight), Map.of(), List.of(PlaceRestriction.SEAFOOD), false,
                "walk", null, null, "normal", java.util.Set.of(LUNCH.placeId()));
        var errors = evaluate(List.of(step(1, 1, "12:00", "13:00", LUNCH)), 1, c);
        for (var missed : List.of(menu, sight)) {
            assertThat(errors).anyMatch(v -> v.severity() == ItineraryRules.Severity.HARD
                    && v.evidence().contains(missed.text()));
        }
    }

    @Test
    void chosenRestaurantAndMenuMustHoldOnTheSameVisit() {
        var menu = new TripConditions.Want("첫날 점심에 카레", null, List.of(LUNCH.name()), "카레",
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(),
                java.util.Set.of(LUNCH.placeId()), false, "점심");
        var conditions = new TripConditions(List.of(menu), Map.of(), List.of(), false,
                "walk", null, null, "normal", java.util.Set.of(LUNCH.placeId()));
        var another = candidate(87, "카레 전문점", KOREAN, "MEAL", null);
        var confirmed = candidate(LUNCH.placeId(), "카레 전문점", KOREAN, "MEAL", null);
        for (var place : List.of(another, LUNCH, confirmed)) {
            var errors = evaluate(List.of(step(1, 1, "12:00", "13:00", place)), 1, conditions, List.of(place));
            assertThat(errors.stream().anyMatch(v -> v.severity() == ItineraryRules.Severity.HARD
                    && v.evidence().contains(menu.text()))).as(place.name() + place.placeId()).isEqualTo(place != confirmed);
        }
    }

    @Test
    void restaurantBranchMenuAndPeriodMustBeProvenByTheSameStep() {
        String dish = "Varq82";
        String text = "둘째 날 저녁에 바람정에서 Varq82를 꼭 먹고 싶어요";
        var visit = ExplicitWishScope.intent(text, TripConditions.Intent.Origin.USER_TEXT,
                TripConditions.Intent.Action.EAT, dish, "바람정", List.of())
                .withScope(WantMatcher.visitScope(text, START, 2));
        var want = new TripConditions.Want(text, null, List.of("바람정"), dish,
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(), java.util.Set.of(71L),
                true, "저녁", false, visit);
        var c = conditions(List.of(want), null, null, List.of());
        var venue = candidate(71, "바람정", KOREAN, "MEAL", null);
        var other = candidate(72, "바람정 별관", KOREAN, "MEAL", null);
        var nameOnly = candidate(71, "Varq82", KOREAN, "MEAL", null);
        var facts = new com.shg.trip.shgtrip.domain.place.dto.VisitFacts(null, null, null, java.util.Set.of(),
                null, false, null, null, List.of(), List.of(dish), List.of(), null);
        var verified = venue.withVisit(facts);
        for (var p : List.of(venue, nameOnly, other.withVisit(facts), verified)) {
            for (int day : List.of(1, 2)) for (int hour : List.of(12, 19)) {
                var steps = List.of(step(1, day, hour + ":00", (hour + 1) + ":00", p));
                var errors = evaluate(steps, 2, c, List.of(p));
                assertThat(errors.stream().anyMatch(v -> v.severity() == ItineraryRules.Severity.HARD
                        && v.evidence().contains(text))).as(p.name() + day + hour)
                        .isEqualTo(p != verified || day != 2 || hour != 19);
            }
        }
        assertThat(WantMatcher.evidence(want, venue, java.util.Set.of())).isEqualTo(WantMatcher.Evidence.UNKNOWN);
    }

    @Test
    void anUnavailableWorkshopCannotHideTheLossOfItsRequiredVisit() {
        String text = "첫날 14:00에 산들관에서 자개연마 체험을 꼭 하고 싶어";
        var intent = ExplicitWishScope.experienceIntent(ExplicitWishScope.experiences(text).getFirst())
                .withScope(WantMatcher.visitScope(text, START, 2, true));
        var want = new TripConditions.Want(text, null, List.of(), null, TripConditions.Reach.PLACEABLE,
                true, false, List.of(), List.of(), java.util.Set.of(72L), true, null, false, intent);
        var conditions = conditions(List.of(want), null, null, List.of());
        var venue = candidate(72, "산들관", "Arts and Entertainment > Art Museum", "SIGHT", null);
        var steps = List.of(step(1, 1, "14:00", "15:30", venue), step(2, 1, "16:00", "17:00", BEACH_SPOT));
        var candidates = withAll(venue);
        var before = evaluate(steps, 2, conditions, candidates).stream()
                .filter(v -> v.rule() == Rule.WANT_MISSING).findFirst().orElseThrow();
        assertThat(before.day()).isEqualTo(1);
        assertThat(before.evidence().getFirst()).isEqualTo(text);
        assertThat(evaluate(List.of(steps.getFirst()), 2, conditions, candidates))
                .filteredOn(v -> v.rule() == Rule.WANT_MISSING).extracting(Violation::evidence)
                .containsExactly(before.evidence());
        for (var edited : List.of(List.of(steps.getLast()),
                List.of(step(1, 1, "14:01", "15:31", venue)),
                List.of(step(1, 2, "14:00", "15:30", venue)))) {
            assertThat(evaluate(edited, 2, conditions, candidates)).filteredOn(v -> v.rule() == Rule.WANT_MISSING)
                    .singleElement().satisfies(v -> assertThat(v.evidence()).isNotEqualTo(before.evidence()));
        }
    }

    @Test
    void visitingAFacilityIsNotEvidenceForItsWorkshop() {
        String text = "둘째 날에 산들관에서 Noma92를 꼭 체험하고 싶어요";
        var intent = ExplicitWishScope.experienceIntent(ExplicitWishScope.experiences(text).getFirst());
        var want = new TripConditions.Want(text, null, List.of(), null, TripConditions.Reach.PLACEABLE,
                true, false, List.of(), List.of(), java.util.Set.of(72L), true, null, false, intent);
        var venue = candidate(72, "산들관", "Arts and Entertainment > Art Museum", "SIGHT", null);
        var other = candidate(72, "Noma92 체험 식당", KOREAN, "MEAL", null);
        var data = new com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes(null, null, null, null,
                null, null, Map.of("expguide", "Noma92"), List.of());
        var verified = new PlaceCandidate(72, 72L, venue.name(), null, venue.category(), List.of(), "Busan", "KR",
                venue.latitude(), venue.longitude(), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, "SIGHT", null, false, null, data);
        assertThat(WantMatcher.matches(want, venue)).isFalse();
        assertThat(WantMatcher.matches(want, other)).isFalse();
        assertThat(WantMatcher.matches(want, verified)).isTrue();
    }

    @Test
    void entryAndExitDeadlinesApplyToDifferentEvents() {
        LocalDate date = LocalDate.of(2027, 4, 19);
        for (int hour = 10; hour <= 19; hour++) {
            String upper = hour + ":15";
            var entry = WantMatcher.visitScope("09:10~" + upper + " 사이에 입장", date, 1);
            var finish = WantMatcher.visitScope("09:10~" + upper + " 사이에 관람을 마쳐야 해요", date, 1);
            int deadline = hour * 60 + 15;
            for (int delta = -1; delta <= 1; delta++) {
                assertThat(entry.includesTime(deadline + delta, deadline + 50)).isEqualTo(delta <= 0);
                assertThat(finish.includesTime(deadline - 30, deadline + delta)).isEqualTo(delta <= 0);
            }
        }
        var pair = WantMatcher.visitScope("10:15 입장 후 12:30 퇴장", date, 1);
        assertThat(pair.includesTime(615, 750)).isTrue();
        assertThat(pair.includesTime(615, 749)).isFalse();
        assertThat(pair.includesTime(616, 750)).isFalse();
        var alternatives = WantMatcher.visitScope("10:15 또는 12:30 입장", date, 1);
        assertThat(alternatives.includesTime(650, 730)).isFalse();
        assertThat(alternatives.includesTime(750, 800)).isTrue();
    }

    @Test
    void authoredScopeSurvivesContradictoryDescriptionAndRoundTrip() throws Exception {
        var clock = WantMatcher.visitScope("둘째 날 13:10 입장", LocalDate.of(2027, 3, 1), 2);
        var intent = new TripConditions.Intent("fixture", TripConditions.Intent.Origin.USER_TEXT,
                TripConditions.Intent.Action.VISIT, BEACH_SPOT.name(), null, List.of(), null, null, clock);
        var wish = new TripConditions.Want("첫날 15:00부터 17:00까지 관람", null, List.of(), null,
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(),
                java.util.Set.of(BEACH_SPOT.placeId()), true, null, false, intent);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var copy = json.readValue(json.writeValueAsBytes(wish), TripConditions.Want.class);
        var c = conditions(List.of(copy), null, null, List.of());
        for (int day : List.of(1, 2)) {
            for (String start : List.of("13:10", "15:15")) {
                var errors = evaluate(List.of(step(1, day, start, "16:10", BEACH_SPOT)), 2, c);
                assertThat(errors.stream().anyMatch(v -> v.severity() == ItineraryRules.Severity.HARD
                        && v.evidence().contains(wish.text()))).isEqualTo(day != 2 || !start.equals("13:10"));
            }
        }
    }

    @Test
    void officialProgramsDoNotShareClosuresAndRestrictions() {
        for (String name : List.of("Zerano", "바늘세공", "染め絵")) {
            for (String notice : List.of("현재 운영 안 함", "신청자에 한함", "休止中", "성인만 참여 가능",
                    "우천 시에만 운영", "겨울철 한정", "사전 예약 필수")) {
                var data = new com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes(null, null, null,
                        null, null, null, Map.of("expguide", name + ";" + notice));
                assertThat(data.confirmsExperience(name)).as(notice).isFalse();
            }
            var guide = new com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes(null, null, null,
                    null, null, null, Map.of("expguide", "다른공예 종료;" + name + " 체험 (30분);다른수업 예약 필수",
                    "firstmenu", name + ";현재 운영 안 함"));
            assertThat(guide.confirmsExperience(name)).isTrue();
            assertThat(guide.provision("firstmenu", name)).isNotEqualTo(
                    com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.Provision.AVAILABLE);
        }
    }
}
