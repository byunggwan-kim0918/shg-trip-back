package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DayBuilderTest {

    private static final LocalDate WEDNESDAY = LocalDate.of(2027, 5, 19);
    private static final LocalDate WINTER_WEDNESDAY = LocalDate.of(2027, 1, 13);
    private static long nextId = 1;

    private static PlaceCandidate place(String name, String category, String role, double lat, double lng,
                                        String hours) {
        return new PlaceCandidate(1, nextId++, name, null, category, List.of(), "Busan", "KR",
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.0, null, hours, null, null, false,
                null, null, null, null, role, null, false, null, null, null, null);
    }

    private static PlaceCandidate sight(String name, double lat, double lng) {
        return place(name, "Arts and Entertainment > Museum", "SIGHT", lat, lng, null);
    }

    private static PlaceCandidate restaurant(String name, double lat, double lng) {
        return place(name, "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL", lat, lng, null);
    }

    private static DayBuilder.Frame frame(LocalDate date, int start, int end, boolean hardEnd,
                                          List<DayBuilder.Stop> spares, List<PlaceCandidate> earlier) {
        return new DayBuilder.Frame(1, date, start, end, 22 * 60, 19 * 60 + 30, 5 * 60 + 15, null, null, null,
                false, hardEnd, null, false, "walk", spares, earlier, Integer.MAX_VALUE, 1.0, null, "KR", 0);
    }

    @Test
    void requiredMorningVisitCanUseTheNextOpenMorningAfterLateArrival() {
        var market = place("Covered market", "Market", "SIGHT", 35.11, 129.04,
                "수요일: 09:00 ~ 18:00 / 목요일: 13:00 ~ 18:00 / 금요일: 09:00 ~ 18:00").withIntentTime("morning");
        var visit = new DayBuilder.Stop(market, "sight", "morning", List.of(), true);
        var request = TripPlannerTest.request(java.time.LocalTime.of(15, 0), null);
        var city = request.cities().getFirst();
        List<List<DayBuilder.Stop>> days = List.of(new java.util.ArrayList<>(List.of(visit)),
                new java.util.ArrayList<>(), new java.util.ArrayList<>());
        DraftItineraryPlanner.moveClosedRequests(days, List.of(city, city, city), WEDNESDAY, request, new java.util.ArrayList<>());
        assertThat(days.get(0)).isEmpty();
        assertThat(days.get(1)).isEmpty();
        assertThat(days.get(2)).containsExactly(visit);
        var friday = WEDNESDAY.plusDays(2);
        var morning = DayBuilder.build(frame(friday, 9 * 60, 18 * 60, false, List.of(), List.of()), days.get(2));
        assertThat(morning.steps()).singleElement().satisfies(s -> assertThat(s.startTime()).isEqualTo("09:00"));
        var afternoon = DayBuilder.build(frame(friday, 12 * 60, 18 * 60, false, List.of(), List.of()), days.get(2));
        assertThat(afternoon.steps()).isEmpty();
    }

    @Test
    void 예약_시각과_명시된_체류시간을_지킨다() {
        PlaceCandidate museum = place("시립미술관", "Arts and Entertainment > Museum", "SIGHT",
                35.11, 129.04, "수요일: 10:00 ~ 18:00");
        var reserved = new com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation(museum.placeId(),
                museum.name(), WEDNESDAY, java.time.LocalTime.of(14, 10), null, 75);
        var stop = new DayBuilder.Stop(museum, "sight", "afternoon", List.of(), true, null, null, reserved);
        var built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 20 * 60, false, List.of(), List.of()), List.of(stop));
        assertThat(built.steps()).singleElement().satisfies(step -> {
            assertThat(step.startTime()).isEqualTo("14:10");
            assertThat(step.endTime()).isEqualTo("15:25");
        });
    }

    @Test
    void 예약_체류시간이_영업_종료와_충돌하면_단축해서_성공으로_처리하지_않는다() {
        PlaceCandidate museum = place("시립미술관", "Arts and Entertainment > Museum", "SIGHT",
                35.11, 129.04, "수요일: 10:00 ~ 18:00");
        var reserved = new com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation(museum.placeId(),
                museum.name(), WEDNESDAY, java.time.LocalTime.of(17, 0), java.time.LocalTime.of(17, 10), 75);
        var stop = new DayBuilder.Stop(museum, "sight", "afternoon", List.of(), true, null, null, reserved);
        var built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 20 * 60, false, List.of(), List.of()), List.of(stop));
        assertThat(built.steps()).isEmpty();
        assertThat(built.missed()).singleElement().satisfies(drop -> assertThat(drop.stop()).isEqualTo(stop));
    }

    @org.junit.jupiter.api.Test
    @DisplayName("대중교통으로만 다니는 지역은 가까운 구간도 버스, 택시로 다니는 지역은 먼 구간도 택시다")
    void areaTransitAndTaxiLegs() {
        PlaceCandidate a = sight("부산역", 35.1151, 129.0415);
        PlaceCandidate twoKm = sight("남포동", 35.0980, 129.0300);
        PlaceCandidate fifteenKm = sight("해운대", 35.1587, 129.1604);

        assertThat(DayBuilder.legOf(a, twoKm, "any", false).mode()).isEqualTo("TAXI");
        assertThat(DayBuilder.legOf(a, twoKm, "transit", false).mode()).isEqualTo("BUS");
        assertThat(DayBuilder.legOf(a, fifteenKm, "any", false).mode()).isEqualTo("BUS");
        assertThat(DayBuilder.legOf(a, fifteenKm, "taxi", false).mode()).isEqualTo("TAXI");
    }

    @org.junit.jupiter.api.Test
    @DisplayName("말한 지역 둘 사이를 차 없이 오가는 구간은 도시 간 이동으로 재고, 같은 지역 안과 렌터카 구간은 그대로 둔다")
    void legBetweenStatedAreasUsesIntercityEstimate() {
        var registry = com.shg.trip.shgtrip.domain.place.destination.Destinations.fromClasspath();
        var sapporo = registry.findByName("삿포로").orElseThrow();
        var otaru = registry.findByName("오타루").orElseThrow();
        var layout = new DraftItineraryPlanner.Layout(List.of(sapporo, otaru), java.util.Map.of(),
                java.util.Map.of(sapporo, "transit", otaru, "car"));
        DayBuilder.Frame f = new DayBuilder.Frame(1, WEDNESDAY, 540, 1260, 22 * 60, 19 * 60, 5 * 60, null, null, null,
                false, false, null, false, "any", List.of(), List.of(), Integer.MAX_VALUE, 1.0, null, "JP", 0, layout);
        PlaceCandidate hotel = sight("Sapporo Grand Hotel", 43.0628, 141.3497);
        PlaceCandidate canal = sight("小樽運河", 43.1990, 140.9944);
        PlaceCandidate clock = sight("時計台", 43.0625, 141.3536);

        TransportLeg toOtaru = f.leg(hotel, canal);
        assertThat(toOtaru.mode()).isEqualTo("TRAIN");
        assertThat(toOtaru.durationMin()).isLessThan(DayBuilder.legOf(hotel, canal, "transit", false).durationMin());
        assertThat(f.leg(hotel, clock).mode()).isEqualTo("WALK");
        assertThat(f.leg(canal, hotel).mode()).as("렌터카 지역에서 떠나는 구간").isEqualTo("CAR");
    }

    @Test
    void twoRequestedMealsHaveTimeToEatAndAGapWhenBreakfastHoursAreKnown() {
        var early = place("Soup", "Dining and Drinking > Restaurant", "MEAL", 35.1, 129.0, "Wednesday: 07:00 ~ 14:00");
        var midday = place("Rice", "Dining and Drinking > Restaurant", "MEAL", 35.101, 129.001, "Wednesday: 10:00 ~ 16:00");
        var frame = frame(WEDNESDAY, 9 * 60, 18 * 60, false, List.of(), List.of());
        var built = DayBuilder.build(frame, List.of(new DayBuilder.Stop(early, "meal", "morning", List.of(), true),
                new DayBuilder.Stop(midday, "meal", "lunch", List.of(), true)));
        assertThat(built.steps()).hasSize(2);
        var breakfastEnd = java.time.LocalTime.parse(built.steps().getFirst().endTime());
        var lunchStart = java.time.LocalTime.parse(built.steps().getLast().startTime());
        assertThat(java.time.Duration.between(breakfastEnd, lunchStart).toMinutes()).isGreaterThanOrEqualTo(120);
        var unknown = restaurant("Unknown", 35.1, 129.0);
        assertThat(DayBuilder.build(frame, List.of(new DayBuilder.Stop(unknown, "meal", "morning", List.of(), true)))
                .steps()).isEmpty();
    }

    @Test
    void overlappingTravelAreasDoNotOverrideAChosenOvernightTown() {
        var town = new com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Area("East", 35.1, 129.0, 10, 25, "East", "Coast");
        var neighbor = new com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Area("West", 35.12, 129.0, 10, 25, "Busan", "Coast");
        var hotel = place("Harbor Inn", "Hotel", "LODGING", 35.11, 129.0, null);
        assertThat(town.coversNight(hotel, List.of(town, neighbor))).isFalse();
        assertThat(neighbor.coversNight(hotel, List.of(town, neighbor))).isTrue();
        assertThat(town.coversNight(hotel, List.of(town))).isTrue();
    }

    @Test
    void restoresAnIntendedMealWithAnAvailableAlternativeWithoutAddingAnOmittedMeal() {
        var day = frame(WEDNESDAY, 9 * 60, 20 * 60, false, List.of(), List.of());
        var museum = new DayBuilder.Stop(sight("City Museum", 35.1, 129.0), "sight", "morning", List.of(), true);
        var original = restaurant("Museum Dining Room", 35.1, 129.0);
        var alternate = restaurant("Neighbourhood Kitchen", 35.101, 129.0);
        var lunch = new DayBuilder.Stop(original, "meal", "lunch", List.of(alternate));
        var missing = DayBuilder.build(day, List.of(museum));

        var repaired = DayBuilder.recoverMealSlots(day, List.of(museum, lunch), missing);
        assertThat(repaired.placed()).contains(museum.place(), alternate);
        assertThat(DayBuilder.hasLunch(repaired)).isTrue();
        assertThat(DayBuilder.recoverMealSlots(day, List.of(museum), missing)).isSameAs(missing);
        var fixed = new DayBuilder.Stop(original, "meal", "lunch", List.of(alternate), true);
        assertThat(DayBuilder.recoverMealSlots(day, List.of(museum, fixed), missing)).isSameAs(missing);
    }

    @Test
    void coLocatedFacilitiesKeepDistinctRouteEndpoints() {
        var station = sight("Station", 35.1, 129.0);
        var gallery = sight("Gallery", 35.2, 129.1);
        var cafe = restaurant("Gallery cafe", 35.2, 129.1);
        assertThat(DayBuilder.hopKey(station, gallery)).isNotEqualTo(DayBuilder.hopKey(station, cafe));
        assertThat(DayBuilder.hopKey(gallery, cafe)).isNotEqualTo(DayBuilder.hopKey(cafe, gallery));
    }

    private static DayBuilder.Stop stop(PlaceCandidate p, String kind, String slot) {
        return new DayBuilder.Stop(p, kind, slot, List.of());
    }

    private static List<String> names(DayBuilder.Built built) {
        return built.steps().stream().map(s -> s.place().name()).toList();
    }

    @Test
    @DisplayName("저녁에 도시를 옮기는 날 저녁을 새 도시에서 먹으면 숙소까지는 도시 간 이동을 다시 붙이지 않는다")
    void eveningTransferDoesNotRepeatIntercityLeg() {
        PlaceCandidate oldHotel = kyoto("전주 호텔", "Travel and Transportation > Lodging > Hotel", "LODGING", 35.8150,
                127.1530);
        PlaceCandidate newHotel = kyoto("여수 호텔", "Travel and Transportation > Lodging > Hotel", "LODGING", 34.7299,
                127.7235);
        PlaceCandidate park = kyotoSight("덕진공원", 35.8475, 127.1219);
        PlaceCandidate dinner = kyoto("여수 식당", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                34.7398, 127.7352);
        TransportLeg intercity = new TransportLeg("DRIVE", 133, BigDecimal.valueOf(170), BigDecimal.valueOf(40000));
        DayBuilder.Frame day = new DayBuilder.Frame(3, LocalDate.of(2027, 10, 10), 9 * 60 + 30, 22 * 60 - 133, 22 * 60,
                18 * 60, 6 * 60 + 30, oldHotel, null, newHotel, false, false, null, false, "car", List.of(), List.of(), 3,
                1.0, intercity, "KR", 0);

        DayBuilder.Built built = DayBuilder.build(day, List.of(stop(park, "sight", "afternoon"),
                stop(dinner, "meal", "dinner")));

        StepData last = built.steps().get(built.steps().size() - 1);
        assertThat(last.place().name()).isEqualTo("여수 호텔");
        assertThat(last.transportationMode()).isNotEqualTo("DRIVE");
        assertThat(last.transportationDuration()).isLessThan(30);
    }

    @Test
    void flexibleCafeCanMoveBeforeDinnerToReachAnIntercityHotelEarlier() {
        var lunch = stop(restaurant("Lunch", 46.200, 6.15), "meal", "lunch");
        var dinner = stop(restaurant("Dinner", 46.201, 6.15), "meal", "dinner");
        var cafe = place("Coffee House", "Dining and Drinking > Cafe", "CAFE", 46.201, 6.151, null);
        var hotel = place("Lake Hotel", "Travel and Transportation > Lodging > Hotel", "LODGING", 46.8, 7.6, null);
        var rail = new TransportLeg("TRAIN", 90, BigDecimal.valueOf(120), BigDecimal.valueOf(18000));
        var day = new DayBuilder.Frame(1, WEDNESDAY, 10 * 60, 21 * 60, 23 * 60, 18 * 60, 6 * 60,
                null, null, hotel, false, false, null, false, "transit", List.of(), List.of(), 3, 1, rail, "CH", 0);
        var flexible = DayBuilder.build(day, List.of(lunch, dinner, stop(cafe, "cafe", "evening")));
        var reserved = new com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation(cafe.placeId(), cafe.name(),
                WEDNESDAY, java.time.LocalTime.of(19, 0), java.time.LocalTime.of(19, 0), 50);
        var fixed = DayBuilder.build(day, List.of(lunch, dinner,
                new DayBuilder.Stop(cafe, "cafe", "evening", List.of(), true, null, null, reserved)));
        assertThat(names(flexible)).containsSubsequence("Lunch", "Coffee House", "Dinner", "Lake Hotel");
        assertThat(names(fixed)).containsSubsequence("Lunch", "Dinner", "Coffee House", "Lake Hotel");
        assertThat(flexible.steps().getLast().startTime()).isLessThan(fixed.steps().getLast().startTime());
    }

    @Test
    void lodgingDayKeepsLunchBeforeALateOutdoorVisit() {
        String times = "수요일: 16:00 ~ 22:00";
        PlaceCandidate hotel = place("Central Hotel", "Travel and Transportation > Lodging > Hotel",
                "LODGING", 46.2, 6.15, null);
        var facts = new VisitFacts(null, null, null, null, null, false, null, null,
                List.of(), List.of(), List.of(), null, List.of(), null, java.util.Set.of(times));
        PlaceCandidate park = place("Terraced Garden", "Landmarks and Outdoors > Park", "SIGHT",
                46.201, 6.15, times).withVisit(facts);
        var lunch = restaurant("Bistro", 46.202, 6.15);
        var dinner = restaurant("Trattoria", 46.203, 6.15);
        var day = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60 + 30, 22 * 60,
                18 * 60, 6 * 60, hotel, null, hotel, false, false, null, false,
                "walk", List.of(), List.of(), 4, 1.0, null, "CH", 0);
        var built = DayBuilder.build(day, List.of(new DayBuilder.Stop(park, "sight", "morning", List.of(), true),
                stop(lunch, "meal", "lunch"), stop(dinner, "meal", "dinner")));
        assertThat(names(built)).containsSubsequence("Bistro", "Terraced Garden", "Trattoria");
        assertThat(built.steps().stream().filter(s -> s.place().name().equals("Terraced Garden")).findFirst()
                .orElseThrow().endTime()).isLessThanOrEqualTo("18:00");
    }

    @Test
    @DisplayName("저녁에야 여는 요청 장소는 아침 칸에 적혀 있어도 낮 일정을 먼저 돌고 그날 끝에 간다")
    void lateOpeningRequestGoesLast() {
        String night = "월요일: 17:30 ~ 21:00, 화요일: 17:30 ~ 21:00, 수요일: 17:30 ~ 21:00, 목요일: 17:30 ~ 21:00, "
                + "금요일: 17:30 ~ 21:00, 토요일: 17:30 ~ 21:00, 일요일: 17:30 ~ 21:00";
        PlaceCandidate temple = kyotoSight("清水寺", 34.9949, 135.7850).withOpeningHours(night);
        PlaceCandidate lane = kyotoSight("三年坂", 34.9965, 135.7810);
        PlaceCandidate shrine = kyotoSight("八坂神社", 35.0037, 135.7785);
        PlaceCandidate tofu = kyoto("奥丹清水", "Dining and Drinking > Restaurant > Tofu Restaurant", "MEAL",
                34.9975, 135.7815);
        DayBuilder.Frame day = new DayBuilder.Frame(2, LocalDate.of(2027, 1, 7), 9 * 60, 21 * 60, 22 * 60, 17 * 60,
                7 * 60, KYOTO_HOTEL, null, KYOTO_HOTEL, false, false, null, false, "walk", List.of(), List.of(), 4,
                1.0, null, "JP", 0);

        DayBuilder.Built built = DayBuilder.build(day, List.of(
                new DayBuilder.Stop(temple, "sight", "morning", List.of(), true),
                stop(lane, "sight", "afternoon"),
                stop(tofu, "meal", "lunch"),
                stop(shrine, "sight", "afternoon")));

        assertThat(names(built)).contains("清水寺", "三年坂", "奥丹清水", "八坂神社");
        assertThat(built.steps().get(0).startTime()).isLessThan("12:00");
        assertThat(names(built).indexOf("清水寺")).isEqualTo(names(built).size() - 2);
    }

    @Test
    @DisplayName("점심은 11시 전에 시작하지 않고 저녁은 17시 30분 전에 시작하지 않는다")
    void mealsWaitForMealtime() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate lunch = restaurant("쌍둥이돼지국밥", 35.1295, 129.0935);
        PlaceCandidate dinner = restaurant("할매재첩국", 35.1300, 129.0940);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of()),
                List.of(stop(museum, "sight", "morning"), stop(lunch, "meal", "lunch"), stop(dinner, "meal", "dinner")));

        StepData lunchStep = built.steps().get(1);
        StepData dinnerStep = built.steps().get(2);
        assertThat(lunchStep.startTime()).isGreaterThanOrEqualTo("11:00");
        assertThat(dinnerStep.startTime()).isGreaterThanOrEqualTo("17:30");
    }

    @Test
    @DisplayName("그날 쉬는 곳은 빼고 예비 장소로 바꾼다")
    void closedPlaceIsReplacedBySpare() {
        PlaceCandidate closed = place("수요휴관관", "Arts and Entertainment > Museum", "SIGHT", 35.13, 129.09,
                "수요일: 휴무일");
        PlaceCandidate spare = sight("국립해양박물관", 35.0785, 129.0800);

        DayBuilder.Built built = DayBuilder.build(
                frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(stop(spare, "sight", "morning")), List.of()),
                List.of(stop(closed, "sight", "morning")));

        assertThat(names(built)).containsExactly("국립해양박물관");
        assertThat(built.dropped()).anyMatch(d -> d.contains("수요휴관관"));
    }

    @Test
    @DisplayName("출발일에는 끼니도 마감 시각을 넘기지 않는다")
    void hardEndDropsLateMeal() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate lunch = restaurant("쌍둥이돼지국밥", 35.1295, 129.0935);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60 + 30, 11 * 60 + 30, true, List.of(),
                List.of()), List.of(stop(museum, "sight", "morning"), stop(lunch, "meal", "lunch")));

        assertThat(names(built)).doesNotContain("쌍둥이돼지국밥");
    }

    @Test
    @DisplayName("끼니 칸 순서로 돌면 그날 끝을 넘기는 요청 장소는 끼니보다 먼저 돌아 살린다")
    void protectedStopGoesBeforeMealWhenDayIsShort() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate lunch = restaurant("쌍둥이돼지국밥", 35.1295, 129.0935);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60 + 30, 13 * 60, true, List.of(), List.of()),
                List.of(stop(lunch, "meal", "lunch"),
                        new DayBuilder.Stop(museum, "sight", "afternoon", List.of(), true)));

        assertThat(names(built)).containsExactly("부산박물관", "쌍둥이돼지국밥");
    }

    @Test
    @DisplayName("해 진 뒤에는 낮 야외 장소를 시작하지 않는다")
    void daytimeOutdoorNotAfterDark() {
        PlaceCandidate beach = place("송정해수욕장", "Landmarks and Outdoors > Beach", "SIGHT", 35.1786, 129.1999,
                null);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 20 * 60, 22 * 60, false, List.of(), List.of()),
                List.of(stop(beach, "sight", "afternoon")));

        assertThat(names(built)).doesNotContain("송정해수욕장");
    }

    @Test
    @DisplayName("앞선 날에 간 곳과 이름만 다른 같은 장소는 다시 넣지 않는다")
    void sameSpotUnderAnotherNameIsSkipped() {
        PlaceCandidate first = place("첨성대", "Landmarks and Outdoors > Historic and Protected Site", "SIGHT",
                35.8347, 129.2190, null);
        PlaceCandidate again = place("경주 첨성대", "Landmarks and Outdoors > Historic and Protected Site", "SIGHT",
                35.8348, 129.2191, null);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 10 * 60, 21 * 60, false, List.of(),
                List.of(first)), List.of(stop(again, "sight", "morning")));

        assertThat(names(built)).isEmpty();
    }

    @Test
    @DisplayName("영업시간을 모르는 박물관은 겨울에 16시 이후 입장하지 않는다")
    void museumWithoutHoursClosesEarlyInWinter() {
        PlaceCandidate museum = sight("국립경주박물관", 35.8292, 129.2280);

        DayBuilder.Built built = DayBuilder.build(frame(WINTER_WEDNESDAY, 16 * 60 + 10, 21 * 60, false, List.of(),
                List.of()), List.of(stop(museum, "sight", "afternoon")));

        assertThat(names(built)).isEmpty();
    }

    @Test
    @DisplayName("일출 장소는 해 뜨기 30분 전에 시작한다")
    void sunriseStartsBeforeSunrise() {
        PlaceCandidate peak = place("성산일출봉", "Landmarks and Outdoors > Mountain", "SIGHT", 33.4581, 126.9425,
                null);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 4 * 60 + 15, 21 * 60, false, List.of(), List.of()),
                List.of(stop(peak, "sunrise", "morning")));

        assertThat(built.steps().get(0).startTime()).isEqualTo("04:45");
    }

    @Test
    @DisplayName("도보 여행은 도보 한도를 넘으면 대중교통을 사용한다")
    void walkLegSwitchesToTransit() {
        PlaceCandidate a = sight("A", 35.1000, 129.0000);
        PlaceCandidate near = sight("B", 35.1100, 129.0000);
        PlaceCandidate far = sight("C", 35.1300, 129.0000);

        assertThat(DayBuilder.legOf(a, near, "walk", false).mode()).isEqualTo("WALK");
        assertThat(DayBuilder.legOf(a, far, "walk", false).mode()).isEqualTo("BUS");
        assertThat(DayBuilder.legOf(a, near, "walk", true).mode()).isEqualTo("BUS");
    }

    @Test
    @DisplayName("빈 시간은 페이스가 정한 하루 관광 수까지만 예비 장소로 채운다")
    void gapFillStopsAtPaceLimit() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate lunch = restaurant("쌍둥이돼지국밥", 35.1295, 129.0935);
        PlaceCandidate dinner = restaurant("할매재첩국", 35.1300, 129.0940);
        List<DayBuilder.Stop> spares = List.of(stop(sight("유엔기념공원", 35.1330, 129.0970), "sight", "afternoon"),
                stop(sight("용호만", 35.1250, 129.0990), "sight", "afternoon"),
                stop(sight("이기대", 35.1210, 129.0930), "sight", "afternoon"));
        DayBuilder.Frame open = frame(WEDNESDAY, 9 * 60, 21 * 60, false, spares, List.of());
        DayBuilder.Frame capped = new DayBuilder.Frame(open.dayNumber(), open.date(), open.startMin(), open.endMin(),
                open.lodgingBy(), open.sunset(), open.sunrise(), null, null, null, false, false, null, false, "walk",
                spares, List.of(), 2, 1.0, null, "KR", 0);
        List<DayBuilder.Stop> stops = List.of(stop(museum, "sight", "morning"), stop(lunch, "meal", "lunch"),
                stop(dinner, "meal", "dinner"));

        long cappedSights = DayBuilder.build(capped, stops).stops().stream().filter(x -> !x.meal()).count();
        long openSights = DayBuilder.build(open, stops).stops().stream().filter(x -> !x.meal()).count();

        assertThat(cappedSights).isEqualTo(2);
        assertThat(openSights).isGreaterThan(2);
    }

    @Test
    @DisplayName("끼니 식당이 그날 쉬면 함께 골라 둔 대안 식당으로 바꾼다")
    void closedMealUsesAlternative() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate closed = place("수요휴무식당", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                35.1295, 129.0935, "수요일: 휴무일");
        PlaceCandidate open = restaurant("쌍둥이돼지국밥", 35.1298, 129.0938);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of()),
                List.of(stop(museum, "sight", "morning"),
                        new DayBuilder.Stop(closed, "meal", "lunch", List.of(open), true)));

        assertThat(names(built)).containsExactly("부산박물관", "쌍둥이돼지국밥");
    }

    @Test
    void shortMealWindowDoesNotReplaceEnoughTimeForDinner() {
        PlaceCandidate shortService = place("일찍 닫는 식당", "Dining and Drinking > Restaurant", "MEAL",
                35.1295, 129.0935, "수요일: 17:00~17:52");
        PlaceCandidate open = restaurant("영업 중인 식당", 35.1298, 129.0938);
        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of()),
                List.of(new DayBuilder.Stop(shortService, "meal", "dinner", List.of(open), true)));
        assertThat(names(built)).containsExactly("영업 중인 식당");
    }

    @Test
    void lunchCannotWaitUntilAnAfternoonOpening() {
        PlaceCandidate opensLate = place("오후 영업 식당", "Dining and Drinking > Restaurant", "MEAL",
                35.1295, 129.0935, "수요일: 16:00~22:00");
        PlaceCandidate open = restaurant("점심 영업 식당", 35.1298, 129.0938);
        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of()),
                List.of(new DayBuilder.Stop(opensLate, "meal", "lunch", List.of(open), true)));
        assertThat(names(built)).containsExactly("점심 영업 식당");
    }

    @Test
    @DisplayName("앞날에 쓴 식당이 다시 끼니로 오면 대안 식당으로 바꾼다")
    void reusedMealUsesAlternative() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate yesterday = restaurant("할매재첩국", 35.1295, 129.0935);
        PlaceCandidate other = restaurant("쌍둥이돼지국밥", 35.1298, 129.0938);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of(yesterday)),
                List.of(stop(museum, "sight", "morning"),
                        new DayBuilder.Stop(yesterday, "meal", "lunch", List.of(other), false)));

        assertThat(names(built)).containsExactly("부산박물관", "쌍둥이돼지국밥");
    }

    @Test
    @DisplayName("위치를 모르는 곳은 오가는 시간을 알 수 없어 넣지 않고 뺀 이유를 남긴다")
    void placeWithoutCoordsIsDropped() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate unknown = sight("어딘지 모를 전시관", 0, 0);
        PlaceCandidate lunch = restaurant("쌍둥이돼지국밥", 35.1295, 129.0935);

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of()),
                List.of(stop(museum, "sight", "morning"), stop(unknown, "sight", "morning"),
                        stop(lunch, "meal", "lunch")));

        assertThat(names(built)).containsExactly("부산박물관", "쌍둥이돼지국밥");
        assertThat(built.dropped()).contains("어딘지 모를 전시관(위치 모름)");
        assertThat(built.steps().get(1).transportationDuration()).isNotNull();
    }

    @Test
    @DisplayName("하루 안에 오갈 거리가 아니면 이동을 만들지 않고, 위치를 모르는 곳은 같은 자리로 보지 않는다")
    void unreachableLegIsNotZeroMinutes() {
        PlaceCandidate seoul = sight("경복궁", 37.5796, 126.9770);
        PlaceCandidate busan = sight("해운대해수욕장", 35.1587, 129.1604);
        PlaceCandidate unknown = sight("어딘지 모를 전시관", 0, 0);

        assertThat(DayBuilder.legOf(seoul, busan, "car", false)).isNull();
        assertThat(DayBuilder.legOf(seoul, unknown, "car", false)).isNull();
        assertThat(DayBuilder.sameSpotAsAny(unknown, List.of(seoul))).isFalse();
    }

    @Test
    @DisplayName("배치안 감점은 끼니를 거른 안을 관광지 하나를 뺀 안보다 나쁘게 본다")
    void scorePrefersKeepingMeals() {
        PlaceCandidate museum = sight("부산박물관", 35.1290, 129.0930);
        PlaceCandidate lunch = restaurant("쌍둥이돼지국밥", 35.1295, 129.0935);
        DayBuilder.Frame f = frame(WEDNESDAY, 9 * 60, 15 * 60, true, List.of(), List.of());
        DayBuilder.Stop museumStop = stop(museum, "sight", "morning");
        DayBuilder.Stop lunchStop = stop(lunch, "meal", "lunch");
        StepData museumStep = new StepData(1, 1, "10:00", "11:30", new com.shg.trip.shgtrip.domain.planning.dto.PlaceData(
                museum.name(), null, museum.category(), "Busan", "KR", null, null, museum.placeId(), null), List.of(),
                null, null, null, null, null, null);
        StepData lunchStep = new StepData(2, 1, "12:00", "13:00", new com.shg.trip.shgtrip.domain.planning.dto.PlaceData(
                lunch.name(), null, lunch.category(), "Busan", "KR", null, null, lunch.placeId(), null), List.of(),
                "WALK", 5, null, null, null, null);
        List<DayBuilder.Stop> planned = List.of(museumStop, lunchStop);

        double withoutLunch = DayScore.penalty(f, planned,
                new DayBuilder.Built(List.of(museumStep), List.of(), List.of(museum), List.of(museumStop)));
        double withoutMuseum = DayScore.penalty(f, planned,
                new DayBuilder.Built(List.of(lunchStep), List.of(), List.of(lunch), List.of(lunchStop)));

        assertThat(withoutLunch).isGreaterThan(withoutMuseum);
    }

    private static final LocalDate KYOTO_DEPARTURE = LocalDate.of(2027, 1, 8);
    private static final PlaceCandidate KYOTO_HOTEL = kyoto("교토 호텔", "Travel and Transportation > Lodging > Hotel",
            "LODGING", 35.0037, 135.7728);
    private static final PlaceCandidate KANSAI_AIRPORT = kyoto("Kansai International Airport",
            "Travel and Transportation > Transport Hub > Airport", "TRANSIT", 34.432, 135.2304);
    /** 17:00 국제선 출발에서 수속 120분을 뺀 허브 기한. */
    private static final int KIX_DEADLINE = 15 * 60;

    private static PlaceCandidate kyoto(String name, String category, String role, double lat, double lng) {
        return new PlaceCandidate(1, nextId++, name, null, category, List.of(), "Kyoto", "JP",
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, role, null, false, null, null, null, null);
    }

    private static PlaceCandidate kyotoSight(String name, double lat, double lng) {
        return kyoto(name, "Landmarks and Outdoors > Garden", "SIGHT", lat, lng);
    }

    /** 교토 숙소에서 나서 간사이공항으로 끝나는 출발일. endMin은 허브까지 기본 몫으로 잡던 그날 끝이다. */
    private static DayBuilder.Frame kyotoDepartureDay(int start, List<DayBuilder.Stop> spares) {
        return new DayBuilder.Frame(3, KYOTO_DEPARTURE, start, TripHubs.latestLeave(KIX_DEADLINE, null), 22 * 60,
                17 * 60 + 10, 7 * 60 + 5, KYOTO_HOTEL, null, KANSAI_AIRPORT, true, true, null, false, "car", spares,
                List.of(), 3, 1.25, null, "JP", KIX_DEADLINE);
    }

    private static void assertReachesHub(DayBuilder.Built built) {
        StepData hub = built.steps().get(built.steps().size() - 1);
        assertThat(hub.place().name()).isEqualTo(KANSAI_AIRPORT.name());
        int arrive = ScheduleTimes.toMinutesOrNull(hub.startTime());
        assertThat(arrive + TripHubs.estimatedLegSlack(hub.transportationDuration())).isLessThanOrEqualTo(KIX_DEADLINE);
    }

    @Test
    @DisplayName("출발일 마지막 장소는 그곳에서 공항까지 실제 구간으로 끝을 잡아, 먼 공항으로 가는 날 출발편을 놓치지 않는다")
    void departureDayUsesLegToHubFromEachPlace() {
        PlaceCandidate bamboo = kyotoSight("竹林の小径", 35.0176, 135.6765);
        PlaceCandidate soba = kyoto("そばしき 嵐山", "Dining and Drinking > Restaurant > Soba Restaurant", "MEAL",
                35.0144, 135.6775);
        List<DayBuilder.Stop> spares = List.of(
                stop(kyotoSight("天龍寺", 35.0158, 135.6738), "sight", "afternoon"),
                stop(kyotoSight("渡月橋", 35.0129, 135.6777), "sight", "afternoon"),
                stop(kyotoSight("野宮神社", 35.0177, 135.6744), "sight", "afternoon"),
                stop(kyotoSight("常寂光寺", 35.0214, 135.6698), "sight", "afternoon"),
                stop(kyotoSight("大船鉾", 35.0031, 135.7567), "sight", "afternoon"));

        DayBuilder.Built built = DayBuilder.build(kyotoDepartureDay(9 * 60 + 30, spares),
                List.of(stop(bamboo, "sight", "morning"), stop(soba, "meal", "lunch")));

        assertReachesHub(built);
        assertThat(names(built)).as("공항으로 떠나기 전 점심").contains("そばしき 嵐山");
        assertThat(built.dropped()).noneMatch(d -> d.contains("숙소 도착 늦음"));
    }

    @Test
    @DisplayName("넣지 못한 요청 장소는 이유와 그 갈래를 남기고, 요청하지 않은 장소는 남기지 않는다")
    void missedRequestKeepsCause() {
        PlaceCandidate farTemple = kyotoSight("鞍馬寺", 35.1180, 135.7710);
        PlaceCandidate farGarden = kyotoSight("貴船神社", 35.1215, 135.7629);
        DayBuilder.Frame f = kyotoDepartureDay(11 * 60, List.of());

        DayBuilder.Built built = DayBuilder.build(f, List.of(
                new DayBuilder.Stop(farTemple, "sight", "morning", List.of(), true),
                stop(farGarden, "sight", "morning")));

        assertReachesHub(built);
        assertThat(built.missed()).singleElement().satisfies(m -> {
            assertThat(m.stop().place().name()).isEqualTo("鞍馬寺");
            assertThat(m.reason()).isEqualTo(DayBuilder.DEPARTURE_TOO_SOON);
            assertThat(m.cause()).isEqualTo(DraftItineraryPlanner.MissCause.DEPARTURE);
        });
    }

    @Test
    @DisplayName("요청 장소를 살리려고 다른 곳을 뺐는데 요청 장소마저 늦어서 빠지면 뺐던 곳을 되살린다")
    void yieldIsUndoneWhenRequestIsLostAnyway() {
        PlaceCandidate haneda = kyoto("Haneda Airport", "Travel and Transportation > Transport Hub > Airport",
                "TRANSIT", 35.5494, 139.7798);
        PlaceCandidate airportHotel = kyoto("羽田エクセルホテル東急", "Travel and Transportation > Lodging > Hotel",
                "LODGING", 35.5490, 139.7865);
        PlaceCandidate oshino = kyoto("忍野八海", "Landmarks and Outdoors > Historic and Protected Site", "SIGHT",
                35.4608, 138.8495);
        PlaceCandidate lookout = kyoto("天上山公園", "Landmarks and Outdoors > Scenic Lookout", "SIGHT", 35.5040,
                138.7721);
        PlaceCandidate fujiQ = kyoto("Fuji-Q Highland", "Arts and Entertainment > Amusement Park", "SIGHT", 35.4869,
                138.7805);
        PlaceCandidate udon = kyoto("村松うどん店", "Dining and Drinking > Restaurant > Japanese Restaurant", "MEAL",
                35.5557, 138.9091);
        PlaceCandidate museum = kyoto("JAL Sky Museum", "Arts and Entertainment > Museum", "SIGHT", 35.5412,
                139.7891);
        DayBuilder.Frame arrivalDay = new DayBuilder.Frame(1, LocalDate.of(2027, 3, 7), 15 * 60, 21 * 60 + 30,
                22 * 60, 17 * 60 + 40, 6 * 60, null, haneda, airportHotel, false, false, null, false, "any",
                List.of(stop(museum, "sight", "afternoon")), List.of(), 3, 1.0, null, "JP", 0);

        DayBuilder.Built built = DayBuilder.build(arrivalDay, List.of(
                stop(lookout, "sight", "afternoon"),
                new DayBuilder.Stop(udon, "meal", "dinner", List.of(), true),
                stop(fujiQ, "sight", "afternoon"),
                new DayBuilder.Stop(oshino, "sight", "afternoon", List.of(), true)));

        assertThat(names(built)).contains("JAL Sky Museum").doesNotContain("忍野八海");
        assertThat(built.missed()).extracting(m -> m.stop().place().name()).containsExactly("忍野八海");
    }

    @Test
    @DisplayName("늦어서 요청 장소까지 빼면 그 요청 때문에 먼저 빠진 가까운 장소를 되살린다")
    void lateVictimsComeBackWhenRequestIsDropped() {
        PlaceCandidate haneda = kyoto("Haneda Airport", "Travel and Transportation > Transport Hub > Airport",
                "TRANSIT", 35.5494, 139.7798);
        PlaceCandidate airportHotel = kyoto("羽田エクセルホテル東急", "Travel and Transportation > Lodging > Hotel",
                "LODGING", 35.5490, 139.7865);
        PlaceCandidate oshino = kyoto("忍野八海", "Landmarks and Outdoors > Historic and Protected Site", "SIGHT",
                35.4732, 138.9797);
        PlaceCandidate lookout = kyoto("天上山公園", "Landmarks and Outdoors > Scenic Lookout", "SIGHT", 35.5040,
                138.7721);
        PlaceCandidate fujiQ = kyoto("Fuji-Q Highland", "Arts and Entertainment > Amusement Park", "SIGHT", 35.4869,
                138.7805);
        PlaceCandidate udon = kyoto("村松うどん店", "Dining and Drinking > Restaurant > Japanese Restaurant", "MEAL",
                35.5548, 139.0310);
        PlaceCandidate museum = kyoto("JAL Sky Museum", "Arts and Entertainment > Museum", "SIGHT", 35.5412,
                139.7891);
        DayBuilder.Frame arrivalDay = new DayBuilder.Frame(1, LocalDate.of(2027, 3, 7), 15 * 60, 21 * 60 + 30,
                22 * 60, 17 * 60 + 40, 6 * 60, null, haneda, airportHotel, false, false, null, false, "any",
                List.of(stop(museum, "sight", "afternoon")), List.of(), 3, 1.0, null, "JP", 0);

        DayBuilder.Built built = DayBuilder.build(arrivalDay, List.of(
                stop(lookout, "sight", "afternoon"),
                new DayBuilder.Stop(udon, "meal", "dinner", List.of(), true),
                stop(fujiQ, "sight", "afternoon"),
                new DayBuilder.Stop(oshino, "sight", "afternoon", List.of(), true)));

        assertThat(names(built)).contains("JAL Sky Museum").doesNotContain("忍野八海");
    }

    @Test
    @DisplayName("공항 가까운 장소는 숙소에서 공항까지로 잡은 그날 끝보다 늦게 끝나도 넣는다")
    void placeNearHubMayEndAfterLodgingBasedEnd() {
        PlaceCandidate nearAirport = kyotoSight("りんくう公園", 34.4096, 135.2969);
        DayBuilder.Frame f = kyotoDepartureDay(10 * 60 + 30, List.of(stop(nearAirport, "sight", "afternoon")));
        int lodgingBasedEnd = TripHubs.latestLeave(KIX_DEADLINE,
                DayBuilder.legOf(KYOTO_HOTEL, KANSAI_AIRPORT, "car", false).durationMin());

        DayBuilder.Built built = DayBuilder.build(f, List.of());

        assertReachesHub(built);
        StepData park = built.steps().stream().filter(s -> s.place().name().equals("りんくう公園")).findFirst()
                .orElseThrow();
        assertThat(ScheduleTimes.toMinutesOrNull(park.endTime())).isGreaterThan(lodgingBasedEnd);
    }

    @Test
    @DisplayName("아침에 도시를 옮기는 날은 옛 도시 쪽 장소를 먼저 들르고, 새 도시 쪽으로 넘어가는 구간에 도시 간 이동을 붙인다")
    void transferLegAppliesWhenCrossingToNewCity() {
        PlaceCandidate furanoPension = kyoto("ペンションジェイくらぶ", "Travel and Transportation > Lodging > Hotel",
                "LODGING", 43.3426, 142.3834);
        PlaceCandidate sapporoHotel = kyoto("グランドメルキュール札幌大通公園", "Travel and Transportation > Lodging > Hotel",
                "LODGING", 43.0590, 141.3480);
        PlaceCandidate aoiIke = kyoto("青い池", "Landmarks and Outdoors > Lake", "SIGHT", 43.4935, 142.6144);
        PlaceCandidate tvTower = kyoto("さっぽろテレビ塔", "Landmarks and Outdoors > Tower", "SIGHT", 43.0611, 141.3564);
        TransportLeg train = new TransportLeg("TRAIN", 79, BigDecimal.valueOf(150), BigDecimal.ZERO);
        DayBuilder.Frame transferDay = new DayBuilder.Frame(4, LocalDate.of(2027, 7, 18), 9 * 60 + 30, 21 * 60 + 30,
                22 * 60, 19 * 60 + 11, 4 * 60, furanoPension, null, sapporoHotel, false, false, train, false, "car",
                List.of(), List.of(), 3, 1.25, null, "JP", 0);

        DayBuilder.Built built = DayBuilder.build(transferDay,
                List.of(stop(aoiIke, "sight", "morning"), stop(tvTower, "sight", "afternoon")));

        assertThat(names(built)).containsSubsequence("青い池", "さっぽろテレビ塔");
        StepData lake = built.steps().stream().filter(x -> x.place().name().equals("青い池")).findFirst().orElseThrow();
        StepData tower = built.steps().stream().filter(x -> x.place().name().equals("さっぽろテレビ塔")).findFirst()
                .orElseThrow();
        assertThat(lake.transportationMode()).isNotEqualTo("TRAIN");
        assertThat(tower.transportationMode()).isEqualTo("TRAIN");
    }

    private static String daily(String range) {
        return String.join(", ", List.of("월요일", "화요일", "수요일", "목요일", "금요일", "토요일", "일요일").stream()
                .map(d -> d + ": " + range).toList());
    }

    @Test
    @DisplayName("저녁 전에 닫는 곳과 영업시간을 모르는 박물관은 저녁에 갈 수 없고, 밤까지 여는 곳과 모르는 상점은 갈 수 있다")
    void closedInEvening() {
        assertThat(DayBuilder.closedInEvening(place("オルゴール堂", "Retail > Antique Store", "SHOPPING", 43.19, 141.0,
                daily("09:00 ~ 18:00")))).isTrue();
        assertThat(DayBuilder.closedInEvening(sight("Music Box Museum", 43.19, 141.0))).isTrue();
        assertThat(DayBuilder.closedInEvening(place("出抜小路", "Retail", "SHOPPING", 43.19, 141.0,
                daily("10:00 ~ 22:00")))).isFalse();
        assertThat(DayBuilder.closedInEvening(place("硝子店", "Retail > Gift Store", "SHOPPING", 43.19, 141.0, null)))
                .isFalse();
    }

    @Test
    @DisplayName("출발일에 늦게 여는 시장이 먼저 적혀 먼 요청 장소가 빠지면, 먼 곳을 먼저 도는 순서로 둘 다 넣는다")
    void protectedOrderPermutedWhenOneIsLost() {
        PlaceCandidate market = kyoto("錦市場", "Retail > Food and Beverage Retail > Market", "MARKET", 35.0050, 135.7649)
                .withOpeningHours(daily("10:00 ~ 18:00"));
        PlaceCandidate kurama = kyotoSight("鞍馬寺", 35.1180, 135.7710);
        List<DayBuilder.Stop> wanted = List.of(
                new DayBuilder.Stop(market, "market", "morning", List.of(), true),
                new DayBuilder.Stop(kurama, "sight", "morning", List.of(), true));
        int deadline = 14 * 60 + 30;
        DayBuilder.Frame f = new DayBuilder.Frame(3, KYOTO_DEPARTURE, 8 * 60, TripHubs.latestLeave(deadline, null),
                22 * 60, 17 * 60 + 10, 7 * 60 + 5, KYOTO_HOTEL, null, KANSAI_AIRPORT, true, true, null, false, "car",
                List.of(), List.of(), 3, 1.0, null, "JP", deadline);

        DayBuilder.Built built = DayBuilder.build(f, wanted);

        assertThat(names(built)).contains("鞍馬寺", "錦市場");
        assertThat(names(built).indexOf("鞍馬寺")).isLessThan(names(built).indexOf("錦市場"));
    }

    @Test
    @DisplayName("점심 무렵 도착해 긴 관광을 먼저 하면 점심 시각이 지나는 날은 점심을 먼저 한다")
    void lunchBeforeLongVisitAtNoon() {
        PlaceCandidate village = withStay("合掌集落", "Landmarks and Outdoors > Historic Site", "SIGHT", 150);
        PlaceCandidate soba = place("そば処", "Dining and Drinking > Restaurant > Soba Restaurant", "MEAL", 35.631,
                139.881, null);
        List<DayBuilder.Stop> stops = List.of(stop(village, "sight", "morning"), stop(soba, "meal", "lunch"));

        DayBuilder.Built built = DayBuilder.build(frame(WEDNESDAY, 11 * 60 + 40, 21 * 60, false, List.of(),
                List.of()), stops, true);

        assertThat(names(built)).containsExactly("そば処", "合掌集落");
    }

    private static PlaceCandidate withStay(String name, String category, String role, int minutes) {
        return new PlaceCandidate(1, nextId++, name, null, category, List.of(), "Tokyo", "JP",
                BigDecimal.valueOf(35.63), BigDecimal.valueOf(139.88), null, null, 0.0, null, null, null, minutes,
                false, null, null, null, null, role, null, false, null, null, null, null);
    }

    @Test
    void longTrailNeedsItsWholeRouteAndIsNeverAnIdleTimeFiller() {
        PlaceCandidate trail = withStay("Coastal Hiking Trail", "Landmarks and Outdoors > Hiking Trail", "ACTIVITY", 330);
        var visit = new DayBuilder.Stop(trail, "sight", "morning", List.of(), true, null, 90);
        var morning = frame(WEDNESDAY, 9 * 60, 21 * 60, false, List.of(), List.of());
        assertThat(DayBuilder.minutesOf(visit, 0.85)).isEqualTo(330);
        assertThat(DayBuilder.build(morning, List.of(visit)).steps()).singleElement().satisfies(s -> {
            assertThat(s.startTime()).isEqualTo("09:00");
            assertThat(s.endTime()).isEqualTo("14:30");
        });
        var late = frame(WEDNESDAY, 16 * 60, 22 * 60, false, List.of(), List.of());
        assertThat(DayBuilder.build(late, List.of(visit)).missed()).isNotEmpty();
        var gap = frame(WEDNESDAY, 9 * 60, 21 * 60, false,
                List.of(stop(trail, "sight", "afternoon")), List.of());
        assertThat(DayBuilder.build(gap, List.of()).steps()).isEmpty();
    }

    @Test
    void shoppingNearAParkDoesNotInheritParkVisitTime() {
        var mall = place("테마파크 광장", "Retail > Shopping Mall", "SHOPPING", 45, 8, null);
        assertThat(CandidateTraits.isThemePark(mall)).isFalse();
        assertThat(DayBuilder.minutesOf(stop(mall, "shop", "afternoon"), 1)).isEqualTo(60);
    }

    @Test
    void mealServiceCorrectsDiningRolesWithoutPromotingTheParentAttraction() {
        VisitFacts lunch = new VisitFacts(null, null, null, null, null, false, null, null, List.of(),
                List.of(), List.of(), null, List.of(), true, null);
        VisitFacts snack = new VisitFacts(null, null, null, null, null, false, null, null, List.of(),
                List.of(), List.of(), null, List.of(), false, null);
        var cafe = place("Gallery Cafe", "Dining and Drinking > Cafe", "CAFE", 45, 8, null);
        var gallery = sight("City Gallery", 45, 8);
        assertThat(cafe.withVisit(lunch).mealEligible()).isTrue();
        assertThat(restaurant("Corner Bakery", 45, 8).withVisit(snack).mealEligible()).isFalse();
        assertThat(gallery.withVisit(lunch).mealEligible()).isFalse();
    }

    @Test
    void requiredDaytimeGardenDoesNotBecomeANightView() {
        var garden = withStay("Botanic Garden", "Landmarks and Outdoors > Garden", "SIGHT", 90);
        var day = frame(WEDNESDAY, 20 * 60, 22 * 60, false, List.of(), List.of());
        var visit = new DayBuilder.Stop(garden, "sight", "afternoon", List.of(), true);
        assertThat(DayBuilder.build(day, List.of(visit)).missed()).isNotEmpty();
    }

    @Test
    @DisplayName("테마파크는 일반 관광 상한과 페이스 배수 없이 장소 데이터의 권장 체류를 따르고, 작은 테마 시설은 짧게 머문다")
    void themeParkFollowsRecommendedStay() {
        PlaceCandidate disneySea = withStay("東京ディズニーシー", "Arts and Entertainment > Amusement Park", "ACTIVITY",
                480);
        PlaceCandidate floralVillage = withStay("湯布院フローラルビレッジ", "Arts and Entertainment > Amusement Park",
                "SIGHT", 90);
        PlaceCandidate garden = withStay("浜離宮恩賜庭園", "Landmarks and Outdoors > Garden", "SIGHT", 240);

        assertThat(DayBuilder.minutesOf(stop(disneySea, "experience", "morning"), 1.25)).isEqualTo(480);
        assertThat(DayBuilder.minutesOf(stop(floralVillage, "sight", "afternoon"), 1.25)).isEqualTo(90);
        assertThat(DayBuilder.minutesOf(stop(garden, "sight", "morning"), 1.25)).isEqualTo(DayBuilder.MAX_STAY);
    }

    @Test
    @DisplayName("점심 앞 장소는 식당까지 가는 시간까지 넣어 점심 시작이 13:30을 넘기면 빼고 점심을 지킨다")
    void travelToLunchCountsForMealWindow() {
        PlaceCandidate park = new PlaceCandidate(1, nextId++, "오래 보는 공원", null, "Landmarks and Outdoors > Park",
                List.of(), "Busan", "KR", BigDecimal.valueOf(35.1000), BigDecimal.valueOf(129.0300), null, null, 0.0,
                null, null, null, 150, false, null, null, null, null, "SIGHT", null, false, null, null, null, null);
        PlaceCandidate farLunch = restaurant("먼 식당", 35.2300, 129.1500);
        DayBuilder.Frame f = new DayBuilder.Frame(1, WEDNESDAY, 10 * 60 + 40, 21 * 60, 22 * 60, 19 * 60 + 30,
                5 * 60 + 15, null, null, null, false, false, null, false, "any", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, null, "KR", 0);

        DayBuilder.Built built = DayBuilder.build(f, List.of(stop(park, "sight", "morning"),
                stop(farLunch, "meal", "lunch")));

        StepData lunch = built.steps().stream().filter(x -> x.place().name().equals("먼 식당")).findFirst().orElseThrow();
        assertThat(lunch.startTime()).isLessThanOrEqualTo("13:30");
    }

    private static TransportLeg routedBus(int minutes) {
        var route = new com.shg.trip.shgtrip.domain.planning.dto.TransportRoute("ESTIMATED", "UNVERIFIED_SCHEDULE",
                "FOUND", "otp-kr", null, null, null, null, null, 20, 0, List.of(), null, null, null, null);
        return new TransportLeg("BUS", minutes, BigDecimal.TEN, null, route);
    }

    private static DayBuilder.Frame eveningFrame(PlaceCandidate lodging) {
        return new DayBuilder.Frame(1, WEDNESDAY, 18 * 60 + 30, 21 * 60 + 30, 22 * 60, 19 * 60 + 30, 5 * 60 + 15, null,
                null, lodging, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE, 1.0,
                null, "KR", 0);
    }

    @Test
    @DisplayName("덜 장소가 요청 식당뿐이면 숙소 도착을 한 시간까지 늦춰 지키고, 더 늦으면 뺀다")
    void keepsRequestedDinnerWhenLodgingIsSlightlyLate() {
        PlaceCandidate lodging = place("중산간 펜션", "Travel and Transportation > Lodging > Hotel", "LODGING",
                33.40, 126.30, null);
        PlaceCandidate dinner = restaurant("고등어회 식당", 33.51, 126.52);
        List<DayBuilder.Stop> stops = List.of(new DayBuilder.Stop(dinner, "meal", "dinner", List.of(), true));
        DayBuilder.Frame base = eveningFrame(lodging);

        DayBuilder.Built slightlyLate = DayBuilder.build(
                base.withRoutes(java.util.Map.of(DayBuilder.hopKey(dinner, lodging), routedBus(160))), stops);
        DayBuilder.Built veryLate = DayBuilder.build(
                base.withRoutes(java.util.Map.of(DayBuilder.hopKey(dinner, lodging), routedBus(300))), stops);

        assertThat(slightlyLate.placed()).contains(dinner);
        assertThat(veryLate.placed()).doesNotContain(dinner);
        assertThat(veryLate.drops()).extracting(DayBuilder.Drop::reason).contains(DayBuilder.LATE_FOR_LODGING);
    }

    @Test
    @DisplayName("저녁에 도시를 옮기는 날은 늦추면 탈 편을 놓쳐 요청 장소라도 숙소 도착을 늦추지 않는다")
    void eveningTransferDayDoesNotDelayForRequest() {
        PlaceCandidate lodging = place("다음 도시 호텔", "Travel and Transportation > Lodging > Hotel", "LODGING",
                35.18, 129.08, null);
        PlaceCandidate dinner = restaurant("요청 식당", 37.57, 126.98);
        TransportLeg intercity = new TransportLeg("TRAIN", 180, BigDecimal.valueOf(400), BigDecimal.valueOf(59800));
        DayBuilder.Frame f = new DayBuilder.Frame(1, WEDNESDAY, 18 * 60 + 30, 23 * 60 - 180 - 30 + 120, 23 * 60,
                19 * 60 + 30, 5 * 60 + 15, null, null, lodging, false, false, null, false, "transit", List.of(),
                List.of(), Integer.MAX_VALUE, 1.0, intercity, "KR", 0);
        DayBuilder.Frame routed = f.withRoutes(java.util.Map.of(DayBuilder.hopKey(dinner, lodging), routedBus(250)));

        DayBuilder.Built built = DayBuilder.build(routed,
                List.of(new DayBuilder.Stop(dinner, "meal", "dinner", List.of(), true)));

        assertThat(built.placed()).doesNotContain(dinner);
    }

    @Test
    @DisplayName("저녁에 도시를 옮기는 날은 실제 도시 간 경로 시간으로 하루 끝을 다시 잡는다")
    void eveningTransferDayEndFollowsRoutedLeg() {
        PlaceCandidate lodging = place("다음 도시 호텔", "Travel and Transportation > Lodging > Hotel", "LODGING",
                35.18, 129.08, null);
        PlaceCandidate museum = sight("박물관", 37.57, 126.98);
        TransportLeg intercity = new TransportLeg("TRAIN", 180, BigDecimal.valueOf(400), BigDecimal.valueOf(59800));
        DayBuilder.Frame f = new DayBuilder.Frame(1, WEDNESDAY, 9 * 60, 23 * 60 - 180 - 30, 23 * 60, 19 * 60 + 30,
                5 * 60 + 15, null, null, lodging, false, false, null, false, "transit", List.of(), List.of(),
                Integer.MAX_VALUE, 1.0, intercity, "KR", 0);
        var route = new com.shg.trip.shgtrip.domain.planning.dto.TransportRoute("ESTIMATED", "UNVERIFIED_SCHEDULE",
                "FOUND", "otp-kr", null, null, null, null, null, 10, 1, List.of(), null, null, null, null);
        DayBuilder.Frame routed = f.withRoutes(java.util.Map.of(DayBuilder.hopKey(museum, lodging),
                new TransportLeg("TRAIN", 140, BigDecimal.valueOf(400), null, route)));

        assertThat(DayBuilder.endLimit(f, museum)).isEqualTo(23 * 60 - 180 - 30);
        assertThat(DayBuilder.endLimit(routed, museum)).isEqualTo(23 * 60 - 140 - 30);
    }
    @Test
    void mealBetweenTwoVisitsShouldNotSendWalkersBackAcrossTown() {
        var before = sight("공예관", 36, 128);
        var after = sight("작은 정원", 36, 128.006);
        var nearby = restaurant("골목 식당", 36, 128.003);
        var remote = restaurant("반대편 식당", 36.03, 128);
        var layout = DraftItineraryPlanner.Layout.NONE;
        assertThat(DraftItineraryPlanner.mealTravelBand(before, nearby, after, layout, "walk", true))
                .isLessThan(DraftItineraryPlanner.mealTravelBand(before, remote, after, layout, "walk", true));
    }
    @Test
    void afternoonHotelReturnAccountsForTheLastRide() {
        var gallery = sight("Gallery", 35, 128);
        var hotel = place("Hotel", "Hotel", "LODGING", 35.2, 128, null);
        var day = new DayBuilder.Frame(1, WEDNESDAY, 600, 1020, 1050, 1170, 315,
                null, null, hotel, false, false, null, false, "car", List.of(), List.of(),
                Integer.MAX_VALUE, 1, null, "KR", 0);
        var route = new TransportLeg("CAR", 64, BigDecimal.valueOf(20), null);
        var routed = day.withRoutes(java.util.Map.of(DayBuilder.hopKey(gallery, hotel), route));
        assertThat(DayBuilder.endLimit(routed, gallery)).isLessThanOrEqualTo(1050 - 64);
    }
    @Test
    void longVisitOnlyAppliesToOneMatchingExhibitionAndTheRequestedDay() {
        var museum = stop(sight("현대미술관", 35, 128), "sight", "morning");
        var other = stop(sight("자연사박물관", 35, 128.01), "sight", "morning");
        var gallery = stop(sight("갤러리", 35, 128.02), "sight", "afternoon");
        String text = "둘째 날 현대미술 한 곳을 깊게 보고 싶어요.";
        var visits = List.of(other, museum, gallery);
        var second = ExplicitWishScope.visitClauses(text, WEDNESDAY, 3, 2);
        var focused = DraftItineraryPlanner.focusedVisits(visits, second, java.util.Set.of());
        assertThat(focused).extracting(DayBuilder.Stop::requestedMinutes).containsExactly(null, 150, null);
        assertThat(DayBuilder.minutesOf(focused.get(1), 0.85)).isEqualTo(150);
        assertThat(DraftItineraryPlanner.focusedVisits(visits,
                ExplicitWishScope.visitClauses(text, WEDNESDAY, 3, 1), java.util.Set.of())).isEqualTo(visits);
        assertThat(DraftItineraryPlanner.focusedVisits(visits, second, java.util.Set.copyOf(second))).isEqualTo(visits);
        assertThat(ExplicitWishScope.stayMinutes(List.of("현대미술관에서 2시간 관람하고 싶어요"), museum)).isEqualTo(120);
        assertThat(ExplicitWishScope.stayMinutes(List.of("현대미술관에서 2시간 30분 관람"), museum)).isEqualTo(150);
        assertThat(ExplicitWishScope.stayMinutes(List.of("현대미술관은 오후 2시 30분에 입장"), museum)).isNull();
        assertThat(ExplicitWishScope.stayMinutes(List.of("현대미술관까지 이동 45분 거리"), museum)).isNull();
    }

    @Test
    void allDayParkKeepsAnInsideMealBreakWithoutLosingARequestedLunch() {
        var park = stop(withStay("Adventure Park", "Arts and Entertainment > Amusement Park", "ACTIVITY", 240),
                "experience", "morning");
        var lunch = stop(restaurant("가까운 식당", 35, 128), "meal", "lunch");
        var visits = List.of(park, lunch);
        var wishes = List.of("놀이공원에서 하루 종일 놀고 싶어요");
        var day = frame(WEDNESDAY, 9 * 60, 20 * 60, false, List.of(), List.of());
        var focused = DraftItineraryPlanner.focusedVisits(visits, wishes, java.util.Set.of());
        var result = DayBuilder.build(day, focused);
        assertThat(result.steps()).singleElement().satisfies(s -> assertThat(s.endTime()).isEqualTo("16:00"));
        assertThat(EmbeddedMeals.forTrip(result.steps(), result.placed(), WEDNESDAY))
                .extracting(EmbeddedMeals.Break::meal).containsExactly(EmbeddedMeals.Meal.LUNCH);
        var fixed = new DayBuilder.Stop(lunch.place(), "meal", "lunch", List.of(), true);
        assertThat(DraftItineraryPlanner.focusedVisits(List.of(park, fixed), wishes, java.util.Set.of())).contains(fixed);
        assertThat(DraftItineraryPlanner.focusedVisits(visits, ExplicitWishScope.visitClauses(
                "놀이공원은 종일 말고 잠깐 들러요. 쇼핑은 하루 종일.", WEDNESDAY, 1, 1), java.util.Set.of()))
                .isEqualTo(visits);
    }

    @Test
    void earlyReturnRequiresPositiveHotelIntentForThatDay() {
        String text = "첫날에는 늦은 오후에 호텔로 돌아갈래요. 둘째 날에는 오후 늦게 호텔로 돌아가지 않아요.";
        assertThat(ExplicitWishScope.afternoonReturn(ExplicitWishScope.visitClauses(text, WEDNESDAY, 3, 1))).isTrue();
        assertThat(ExplicitWishScope.afternoonReturn(ExplicitWishScope.visitClauses(text, WEDNESDAY, 3, 2))).isFalse();
    }
    @Test
    void afternoonRestComesBeforeDinnerEvenWhenReturningToTheSameHotel() {
        var hotel = place("Hotel", "Hotel", "LODGING", 35, 128, null);
        var lunch = stop(restaurant("Lakeside", 35.001, 128), "meal", "lunch");
        var dinner = stop(restaurant("Kitchen", 35.002, 128), "meal", "dinner");
        var rest = new DayBuilder.Stop(hotel, "checkIn", "afternoon", List.of(), true, null, null, null, 60);
        var day = frame(WEDNESDAY, 11 * 60, 21 * 60, false, List.of(), List.of(hotel)).withLodging(hotel, hotel);
        var built = DayBuilder.build(day, List.of(lunch, dinner, rest));
        assertThat(built.placed()).containsSubsequence(hotel, dinner.place());
        assertThat(built.steps()).hasSize(4);
        assertThat(built.steps().get(1).startTime()).isBetween("14:00", "17:30");
        assertThat(built.steps().get(2).startTime()).isGreaterThanOrEqualTo("17:30");
    }

    @Test
    void returningToHotelDoesNotMeanSkippingDinnerOrBookingAHotelRestaurant() {
        assertThat(ExplicitWishScope.afternoonReturn(List.of("오후에 숙소로 돌아가서 쉬고 저녁은 나가서 먹어요"))).isTrue();
        assertThat(ExplicitWishScope.afternoonReturn(List.of("늦은 오후에 숙소 주변 공원으로 돌아갈래요"))).isFalse();
    }
    @Test
    void eveningPlansAreScopedToEachDayAndRespectStayingIn() {
        String input = "첫날은 늦은 오후에 숙소로 복귀하고 저녁은 밖에서 먹어요. "
                + "둘째 날 저녁은 호텔에서 먹을게요. 마지막 날은 저녁 없이 일정을 끝내요.";
        var choices = java.util.stream.IntStream.rangeClosed(1, 3)
                .mapToObj(day -> ExplicitWishScope.evening(input, WEDNESDAY, 3, day,
                        ExplicitWishScope.visitClauses(input, WEDNESDAY, 3, day))).toList();
        assertThat(choices).containsExactly(ExplicitWishScope.Evening.OUT, ExplicitWishScope.Evening.IN,
                ExplicitWishScope.Evening.END);
        assertThat(ExplicitWishScope.evening("숙소에 늦은 오후에 돌아갈래요", WEDNESDAY, 3, 1,
                List.of("숙소에 늦은 오후에 돌아갈래요"))).isEqualTo(ExplicitWishScope.Evening.REST);
        String dinner = "숙소에서 쉬고 저녁에는 나가서 먹어요";
        assertThat(ExplicitWishScope.afternoonReturn(List.of(dinner))).isTrue();
        assertThat(ExplicitWishScope.evening(dinner, WEDNESDAY, 3, 1, List.of(dinner)))
                .isEqualTo(ExplicitWishScope.Evening.OUT);
        String end = "오후에 숙소로 복귀하면 하루 일정은 거기서 끝내 주세요";
        assertThat(ExplicitWishScope.evening(end, WEDNESDAY, 3, 1, List.of(end)))
                .isEqualTo(ExplicitWishScope.Evening.END);
    }
    @Test
    void automaticDinnerProtectsAdjacentMealsButAllowsAFoodTour() {
        var dinner = restaurant("야시장 칼국수", 35.001, 128);
        var lunch = restaurant("손칼국수", 35.002, 128);
        double[] hotel = {35, 128};
        assertThat(DraftItineraryPlanner.nearRestDinner(dinner, hotel, List.of(lunch), false)).isFalse();
        assertThat(DraftItineraryPlanner.nearRestDinner(dinner, hotel, List.of(lunch), true)).isTrue();
        assertThat(DraftItineraryPlanner.nearRestDinner(restaurant("Delivery only", 35.002, 128),
                hotel, List.of(), false)).isFalse();
        assertThat(DraftItineraryPlanner.nearRestDinner(dinner, new double[]{35.1, 128}, List.of(), false)).isFalse();
    }
    @Test
    void freeAfternoonAllowsAnAvailableMorningVisitWithoutMovingLunchIntoTheAfternoon() {
        var meal = new DayBuilder.Stop(restaurant("Lunch", 35, 128), "meal", "lunch", List.of(), true);
        var day = frame(WEDNESDAY, 9 * 60, 16 * 60, true, List.of(), List.of());
        var original = DayBuilder.build(day, List.of(meal));
        var morning = stop(sight("Gallery", 35.002, 128), "sight", "morning");
        var afternoon = stop(sight("Garden", 35.002, 128), "sight", "afternoon");
        var built = DraftItineraryPlanner.recoverBeforeBreak(day, List.of(meal), original, List.of(afternoon, morning), true);
        assertThat(built.placed()).containsExactly(morning.place(), meal.place());
        assertThat(DraftItineraryPlanner.recoverBeforeBreak(day, List.of(meal), original, List.of(afternoon), true))
                .isSameAs(original);
    }

    @Test
    void mealCanFinishAfterOrderingClosesButCannotStartAfterIt() {
        var diner = place("Kitchen", "Dining and Drinking > Restaurant", "MEAL", 35, 128,
                "수요일: 11:00~15:00, 17:00~21:00").withVisit(MealSlotHoursTest.lunchCutoff(12 * 60));
        var fallback = place("Grill", "Dining and Drinking > Restaurant", "MEAL", 35.001, 128, "수요일: 11:00~15:00");
        var lunch = new DayBuilder.Stop(diner, "meal", "lunch", List.of(fallback), true);
        var atNoon = frame(WEDNESDAY, 12 * 60, 16 * 60, true, List.of(), List.of());
        var afterNoon = frame(WEDNESDAY, 12 * 60 + 1, 16 * 60, true, List.of(), List.of());
        assertThat(DayBuilder.build(atNoon, List.of(lunch)).placed()).containsExactly(diner);
        assertThat(DayBuilder.build(afterNoon, List.of(lunch)).placed()).containsExactly(fallback);
        assertThat(DraftItineraryPlanner.closedAtSlot(diner, "dinner", WEDNESDAY)).isFalse();
    }

    @Test
    void nearbyAfternoonExperienceCanReplaceEarlyHotelWaitingWithoutShorteningTheMainVisit() {
        var hotel = place("Hotel", "Hotel", "LODGING", 35, 128, null);
        var rest = new DayBuilder.Stop(hotel, "checkIn", "afternoon", List.of(), true, null, null, null, 60);
        var day = frame(WEDNESDAY, 10 * 60, 21 * 60, false, List.of(), List.of(hotel)).withLodging(hotel, hotel);
        var main = stop(sight("Museum", 35.001, 128), "sight", "morning").forStay(100);
        var lunch = new DayBuilder.Stop(restaurant("Lunch", 35.002, 128), "meal", "lunch", List.of(), true);
        var dinner = new DayBuilder.Stop(restaurant("Dinner", 35.001, 128), "meal", "dinner", List.of(), true);
        var stops = List.of(main, lunch, rest, dinner);
        var before = DayBuilder.build(day, stops);
        var closed = stop(place("Closed", "Museum", "SIGHT", 35.001, 128, "수요일: 휴무"), "sight", "afternoon");
        var distant = stop(sight("Distant", 35.04, 128), "sight", "afternoon");
        var gallery = place("Gallery", "Arts and Entertainment > Art Gallery", "SIGHT", 35.002, 128.001,
                "수요일: 13:00~16:00");
        var visit = stop(gallery, "sight", "afternoon");
        assertThat(DraftItineraryPlanner.recoverBeforeBreak(day, stops, before, List.of(closed, distant), false))
                .isSameAs(before);
        var after = DraftItineraryPlanner.recoverBeforeBreak(day, stops, before, List.of(closed, distant, visit), false);
        assertThat(after.placed()).containsSubsequence(main.place(), lunch.place(), gallery, hotel, dinner.place());
        assertThat(after.steps().getFirst().endTime()).isEqualTo(before.steps().getFirst().endTime());
        assertThat(after.steps().get(3).startTime()).isBetween("14:01", "14:59");
        assertThat(after.steps().get(3).endTime()).isEqualTo("17:15");
    }

    @Test
    void lodgingChangeMovesAfternoonBreakAndOvernightTogether() {
        var old = place("Old", "Hotel", "LODGING", 35, 128, null);
        var current = place("Current", "Hotel", "LODGING", 35.002, 128, null);
        var frame = frame(WEDNESDAY, 11 * 60, 21 * 60, false, List.of(), List.of()).withLodging(null, current);
        var lunch = stop(restaurant("Lunch", 35.001, 128), "meal", "lunch");
        var dinner = stop(restaurant("Dinner", 35.003, 128), "meal", "dinner");
        var rest = new DayBuilder.Stop(old, "checkIn", "afternoon", List.of(), true, null, null, null, 60);
        var built = DayBuilder.build(frame, List.of(lunch, rest, dinner));
        assertThat(built.steps()).extracting(s -> s.place().placeId()).containsExactly(
                lunch.place().placeId(), current.placeId(), dinner.place().placeId(), current.placeId());
    }

    @Test
    void recoverOnlyOnTheRequestedOpenDayAndKeepDateWhenEvidenceIsMissing() {
        var base = TripPlannerTest.request(null, null);
        var city = base.cities().getFirst();
        var cities = List.of(city, city);
        for (String hours : List.of("목요일: 09:00~18:00", "목요일: 휴무", "")) {
            var gallery = place("Gallery", "Art Museum", "SIGHT", 35, 128, hours);
            var wish = new TripConditions.Want("둘째 날 Gallery", null, List.of("Gallery"), null, null,
                    true, false, List.of(), List.of(), java.util.Set.of(gallery.placeId()), true, null);
            var conditions = new TripConditions(List.of(wish), java.util.Map.of(), List.of(), false,
                    "walk", null, null, "normal", java.util.Set.of(gallery.placeId()));
            var req = base.with(null, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), conditions);
            var visit = new DayBuilder.Stop(gallery, "sight", "afternoon", List.of(), true);
            var days = List.<List<DayBuilder.Stop>>of(new java.util.ArrayList<>(List.of(visit)), new java.util.ArrayList<>());
            DraftItineraryPlanner.moveClosedRequests(days, cities, WEDNESDAY, req, new java.util.ArrayList<>());
            int expected = hours.contains("09:00") ? 1 : 0;
            assertThat(days.get(expected)).containsExactly(visit);
            assertThat(days.get(1 - expected)).isEmpty();
            assertThat(DraftItineraryPlanner.laterDayFor(gallery, 1, cities, req, 2)).isNull();
        }
    }

    @Test
    void lateReturnBelongsToTheHotelRequestAndNeverOverridesFreeTime() {
        assertThat(ExplicitWishScope.lateReturn(List.of("늦은 오후에 숙소로 돌아갈래요"))).isTrue();
        assertThat(ExplicitWishScope.lateReturn(List.of("오후에 호텔로 바로 복귀", "늦은 오후 공연"))).isFalse();
        assertThat(ExplicitWishScope.lateReturn(List.of("늦은 오후에 호텔로 복귀", "오후 자유시간"))).isFalse();
        assertThat(ExplicitWishScope.avoidHotelChange("짐이 많아서 같은 숙소에 연박할래요")).isTrue();
        assertThat(ExplicitWishScope.avoidHotelChange("연박 말고 매일 다른 숙소")).isFalse();
    }

    @Test
    void restoreMuseumTimeOnlyIfTheMealAndEveningBreakStillFit() {
        var hotel = place("Hotel", "Hotel", "LODGING", 35, 128, null);
        var day = new DayBuilder.Frame(1, WEDNESDAY, 10 * 60, 21 * 60, 22 * 60, 19 * 60, 6 * 60,
                null, null, hotel, false, false, null, false, "walk", List.of(), List.of(), 3, 0.85, null, "KR", 0);
        var lunch = new DayBuilder.Stop(restaurant("Booked lunch", 35.001, 128), "meal", "lunch", List.of(), true);
        var rest = new DayBuilder.Stop(hotel, "checkIn", "afternoon", List.of(), true, null, null, null, 60);
        var dinner = new DayBuilder.Stop(restaurant("Dinner", 35.002, 128), "meal", "dinner", List.of(), true);
        for (String hours : List.of("수요일: 10:00~17:00", "수요일: 10:00~11:20")) {
            var museum = place("Museum", "Art Museum", "SIGHT", 35, 128, hours);
            var stops = List.of(stop(museum, "sight", "morning"), lunch, rest, dinner);
            var before = DayBuilder.build(day, stops);
            var after = DayBuilder.restoreCoreStay(day, stops, before);
            assertThat(after.placed()).containsExactly(museum, lunch.place(), hotel, dinner.place());
            if (hours.endsWith("11:20")) assertThat(after).isSameAs(before);
            else assertThat(after.steps().getFirst().endTime()).isGreaterThan(before.steps().getFirst().endTime());
            assertThat(after.steps().get(2).endTime()).isEqualTo(before.steps().get(2).endTime());
        }
    }

    @Test
    void lodgingAccessIncludesTheDinnerRoundTripAndNextMorning() {
        var hotel = place("Original", "Hotel", "LODGING", 35, 128, null);
        var other = place("Other", "Hotel", "LODGING", 35.009, 128, null);
        var lunch = stop(restaurant("Lunch", 35.001, 128), "meal", "lunch");
        var dinner = stop(restaurant("Dinner", 35.009, 128), "meal", "dinner");
        var rest = new DayBuilder.Stop(hotel, "checkIn", "afternoon", List.of(), true, null, null, null, 60);
        var first = frame(WEDNESDAY, 11 * 60, 21 * 60, false, List.of(), List.of()).withLodging(null, hotel);
        var steps = DayBuilder.build(first, List.of(lunch, rest, dinner)).steps();
        var places = java.util.Map.of(lunch.place().placeId(), lunch.place(), dinner.place().placeId(), dinner.place());
        int here = DraftItineraryPlanner.accessMinutes(hotel, hotel.placeId(), steps, List.of(first), places::get, 1, 1);
        int there = DraftItineraryPlanner.accessMinutes(other, hotel.placeId(), steps, List.of(first), places::get, 1, 1);
        assertThat(there).isLessThan(here);
        var next = new DayBuilder.Frame(2, WEDNESDAY.plusDays(1), 10 * 60, 16 * 60, 17 * 60, 18 * 60, 5 * 60,
                hotel, null, null, false, true, null, false, "walk", List.of(), List.of(), 3, 1, null, "KR", 0);
        var extended = new java.util.ArrayList<>(steps);
        extended.addAll(DayBuilder.build(next, List.of(lunch)).steps());
        assertThat(DraftItineraryPlanner.accessMinutes(hotel, hotel.placeId(), extended, List.of(first, next),
                places::get, 1, 1)).isEqualTo(here + next.leg(hotel, lunch.place()).durationMin());
    }

    @Test
    void missingDinnerCanFollowRestAtTheSameHotelWithoutReplacingDaytimeVisits() {
        var hotel = place("Base", "Hotel", "LODGING", 35, 128, null);
        var day = frame(WEDNESDAY, 11 * 60, 21 * 60, false, List.of(), List.of()).withLodging(hotel, hotel);
        var lunch = new DayBuilder.Stop(restaurant("Chosen lunch", 35.001, 128), "meal", "lunch", List.of(), true);
        var museum = stop(sight("Gallery", 35.002, 128), "sight", "afternoon");
        var before = DayBuilder.build(day, List.of(lunch, museum), true);
        var nearby = restaurant("Nearby", 35.001, 128);
        var after = DraftItineraryPlanner.dinnerOnReturn(day, before, List.of(nearby), "relaxed");
        assertThat(after.placed()).containsExactly(lunch.place(), museum.place(), hotel, nearby);
        assertThat(after.stops().get(2).hotelBreak()).isTrue();
        assertThat(after.steps().get(1).endTime()).isEqualTo(before.steps().get(1).endTime());
        var remote = restaurant("Distant", 36, 128);
        assertThat(DraftItineraryPlanner.dinnerOnReturn(day, before, List.of(remote), "relaxed")).isSameAs(before);
        var move = day.withLodging(place("Other", "Hotel", "LODGING", 35, 128, null), hotel);
        assertThat(DraftItineraryPlanner.dinnerOnReturn(move, before, List.of(nearby), "relaxed")).isSameAs(before);
    }

    @Test
    void dinnerBetweenTwoViewsPreservesTheFirstStartAndExplicitStays() {
        var hotel = place("Hotel", "Hotel", "LODGING", 35, 128, null);
        var day = new DayBuilder.Frame(1, WINTER_WEDNESDAY, 17 * 60 + 30, 21 * 60, 22 * 60, 17 * 60 + 40, 6 * 60,
                null, null, hotel, false, false, null, false, "walk", List.of(), List.of(), 5, 1, null, "KR", 0);
        var first = new DayBuilder.Stop(place("Pier", "Park", "SIGHT", 35.002, 128, null),
                "night", "evening", List.of(), true);
        var second = new DayBuilder.Stop(place("Tower", "Viewpoint", "SIGHT", 35.005, 128, null),
                "night", "evening", List.of(), true);
        var dinner = stop(restaurant("Dinner", 35.003, 128), "meal", "dinner");
        var before = DayBuilder.build(day, List.of(first, second));
        var after = DayBuilder.dinnerBetweenVisits(day, before, dinner);
        assertThat(after.stops()).extracting(s -> s.place().placeId())
                .containsExactly(first.place().placeId(), dinner.place().placeId(), second.place().placeId());
        assertThat(after.steps().getFirst().startTime()).isEqualTo(before.steps().getFirst().startTime());
        var longViews = DayBuilder.build(day, List.of(first.forStay(90), second.forStay(90)));
        assertThat(longViews.stops()).hasSize(2);
        assertThat(DayBuilder.dinnerBetweenVisits(day, longViews, dinner)).isSameAs(longViews);
        var fixed = new DayBuilder.Stop(dinner.place(), "meal", "dinner", List.of(), true);
        assertThat(DayBuilder.dinnerBetweenVisits(day, before, fixed)).isSameAs(before);
    }

    @Test
    void waitingAtHotelIsNotAllRequiredRest() {
        var hotel = place("Hotel", "Hotel", "LODGING", 35, 128, null);
        var day = new DayBuilder.Frame(1, WEDNESDAY, 12 * 60, 21 * 60, 22 * 60, 19 * 60, 6 * 60,
                null, null, hotel, false, false, null, false, "walk", List.of(), List.of(), 5, 0.85, null, "KR", 0);
        var rest = new DayBuilder.Stop(hotel, "checkIn", "afternoon", List.of(), true, null, null, null, 60);
        var stops = List.of(stop(restaurant("Lunch", 35.001, 128), "meal", "lunch"),
                stop(sight("Art Museum", 35, 128), "sight", "afternoon"), rest,
                stop(restaurant("Dinner", 35.002, 128), "meal", "dinner"));
        var before = DayBuilder.build(day, stops);
        var after = DayBuilder.restoreCoreStay(day, stops, before);
        assertThat(after.steps().get(1).endTime()).isGreaterThan(before.steps().get(1).endTime());
        var pause = after.steps().get(2);
        assertThat(ScheduleTimes.toMinutesOrZero(pause.endTime()) - ScheduleTimes.toMinutesOrZero(pause.startTime()))
                .isGreaterThanOrEqualTo(60);
        assertThat(after.steps().get(3).startTime()).isEqualTo(before.steps().get(3).startTime());
    }

    @Test
    void anEveningStrollDoesNotInheritTheWaitForANightView() {
        var date = WEDNESDAY;
        var place = place("Promenade", "Landmarks and Outdoors > Park", "SIGHT", 35, 128, null);
        int sunset = SolarClock.sunset(date, 35, 128, "KR");
        var day = new DayBuilder.Frame(1, date, 15 * 60, 22 * 60, 22 * 60, sunset, 5 * 60,
                null, null, null, false, false, null, false, "walk", List.of(), List.of(), 3, 1, null, "KR", 0);
        var ordinary = stop(place, "night", "evening");
        var view = stop(place.withIntentTime("evening"), "night", "evening");
        var stroll = DayBuilder.build(day, List.of(ordinary)).steps().getFirst();
        var night = DayBuilder.build(day, List.of(view)).steps().getFirst();
        assertThat(ScheduleTimes.toMinutesOrZero(stroll.startTime())).isLessThan(sunset);
        assertThat(ScheduleTimes.toMinutesOrZero(night.startTime())).isEqualTo(sunset);
    }

    @Test
    void sunsetViewMovesAheadOfDinnerOnlyWhenBothFitAndTheMealIsFlexible() {
        var view = place("Viewpoint", "Landmarks and Outdoors > Viewpoint", "SIGHT", 35, 128, null);
        var dusk = new DayBuilder.Stop(view, "night", "sunset", List.of(), true);
        var date = WINTER_WEDNESDAY;
        int sunset = SolarClock.sunset(date, 35, 128, "KR");
        var day = frame(date, 15 * 60, 21 * 60, false, List.of(), List.of());
        for (boolean fixed : List.of(false, true)) {
            var dinner = new DayBuilder.Stop(restaurant("Dinner", 35.001, 128), "meal", "dinner", List.of(), fixed);
            var stops = List.of(dinner, dusk);
            var before = DayBuilder.build(day, stops, true);
            var after = DayBuilder.beforeDinnerAtSunset(day, stops, before);
            if (fixed) assertThat(after).isSameAs(before);
            else {
                assertThat(after.stops()).containsExactly(dusk, dinner);
                assertThat(ScheduleTimes.toMinutesOrZero(after.steps().getFirst().startTime())).isLessThanOrEqualTo(sunset);
                assertThat(ScheduleTimes.toMinutesOrZero(after.steps().getFirst().endTime())).isGreaterThanOrEqualTo(sunset);
            }
        }
    }

    @Test
    void scheduledMuseumAndParkAreDistinctButAnotherNameForTheMuseumIsNot() {
        var museum = sight("Harbor Museum", 35, 128);
        var park = place("Harbor Park", "Landmarks and Outdoors > Park", "SIGHT", 35.0004, 128, null);
        var alias = sight("Harbor Museum Annex", 35.0002, 128);
        var day = frame(WEDNESDAY, 10 * 60, 19 * 60, false, List.of(), List.of());
        var built = DayBuilder.build(day, List.of(stop(museum, "sight", "morning"),
                stop(park, "sight", "afternoon"), stop(alias, "sight", "afternoon")), true);
        assertThat(built.placed()).containsExactly(museum, park);
        assertThat(DayBuilder.sameSpotAsAny(park, List.of(museum))).isTrue();
    }

    @Test
    void longWaitRestoresShortMuseumVisitWithoutDelayingDinnerOrCuttingLunch() {
        var day = new DayBuilder.Frame(1, WEDNESDAY, 10 * 60, 21 * 60, 22 * 60, 19 * 60, 6 * 60,
                null, null, null, false, false, null, true, "walk", List.of(), List.of(), 5, 0.85, null, "JP", 0);
        var lunch = new DayBuilder.Stop(restaurant("Lunch", 35.001, 128), "meal", "lunch", List.of(), true);
        var dinner = new DayBuilder.Stop(restaurant("Dinner", 35.002, 128), "meal", "dinner", List.of(), true);
        var stops = List.of(stop(sight("Maritime Museum", 35, 128), "sight", "morning"), lunch, dinner);
        var before = DayBuilder.build(day, stops);
        var after = DayBuilder.restoreCoreStay(day, stops, before);
        assertThat(after.placed()).isEqualTo(before.placed());
        assertThat(after.steps().getFirst().endTime()).isGreaterThan(before.steps().getFirst().endTime());
        assertThat(after.steps().getLast().startTime()).isEqualTo(before.steps().getLast().startTime());
        assertThat(after.steps().get(1).transportationDuration()).isEqualTo(before.steps().get(1).transportationDuration());
        assertThat(ExplicitWishScope.daytimeRest(List.of("낮에는 쉬다가 저녁에 나가요"))).isTrue();
        assertThat(ExplicitWishScope.daytimeRest(List.of("오후에 잠깐 쉬고 박물관 관람"))).isFalse();
    }

    @Test
    void dinnerPeriodForAnIndoorVisitDoesNotWaitForSunsetButNightViewDoes() {
        var venue = place("공연장", "Arts and Entertainment > Theater", "SIGHT", 35.1, 129.03, null);
        int sunset = SolarClock.sunset(WEDNESDAY, 35.1, 129.03, "KR");
        var f = new DayBuilder.Frame(1, WEDNESDAY, 15 * 60, 22 * 60, 22 * 60, sunset,
                5 * 60, null, null, null, false, false, null, false, "any", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, null, "KR", 0);
        var visit = new DayBuilder.Stop(venue.withIntentTime("dinner"), "sight", "evening", List.of(), true);
        var steps = DayBuilder.build(f, List.of(visit)).steps();
        assertThat(steps).singleElement().satisfies(s ->
                assertThat(ScheduleTimes.toMinutesOrZero(s.startTime())).isBetween(DayBuilder.DINNER_EARLIEST, sunset - 1));
        var night = new DayBuilder.Stop(venue.withIntentTime("evening"), "night", "evening", List.of(), true);
        assertThat(DayBuilder.build(f, List.of(night)).steps()).singleElement().satisfies(s ->
                assertThat(ScheduleTimes.toMinutesOrZero(s.startTime())).isGreaterThanOrEqualTo(sunset));
    }

    @Test
    void returnOnSpecifiedDayDoesNotAllowDuplicatesWithinThatDayOrUnrequestedReturns() {
        var venue = sight("공예 자료관", 35.1, 129.03);
        var day = new DayBuilder.Frame(2, WEDNESDAY.plusDays(1), 9 * 60, 18 * 60, 18 * 60, null,
                5 * 60, null, null, null, false, false, null, false, "any", List.of(), List.of(),
                Integer.MAX_VALUE, 1.0, null, "KR", 0).withSpares(List.of(), List.of(venue));
        var repeat = new DayBuilder.Stop(venue, "sight", "morning", List.of(), true, null, null, null, 60,
                WantMatcher.visitScope("둘째 날 관람", WEDNESDAY, 2, true));
        assertThat(DayBuilder.build(day, List.of(repeat, repeat)).steps()).hasSize(1);
        var flexible = new DayBuilder.Stop(venue, "sight", "morning", List.of(), true);
        assertThat(DayBuilder.build(day, List.of(flexible)).steps()).isEmpty();
    }

    @Test
    void requiredWindowConstrainsActualStartAndCompletionWhenTryingAlternatives() {
        var closed = place("기록관 A", "Arts and Entertainment > Museum", "SIGHT", 35.1, 129.03, "수요일 휴무");
        var open = sight("기록관 B", 35.1, 129.03);
        var window = WantMatcher.visitScope("14:00부터 16:00까지 관람", WEDNESDAY, 1, true);
        var f = new DayBuilder.Frame(1, WEDNESDAY, 13 * 60, 18 * 60, 18 * 60, null,
                5 * 60, null, null, null, false, false, null, false, "any", List.of(), List.of(),
                Integer.MAX_VALUE, 1.0, null, "KR", 0);

        for (var pair : List.of(List.of(closed, open), List.of(open, closed))) {
            var stop = new DayBuilder.Stop(pair.getFirst(), "sight", "afternoon", List.of(pair.getLast()), true,
                    null, null, null, 90, window);
            assertThat(DayBuilder.build(f, List.of(stop)).steps()).singleElement().satisfies(v -> {
                assertThat(v.startTime()).isEqualTo("14:00");
                assertThat(v.endTime()).isEqualTo("15:30");
            });
        }
        var nextDay = new DayBuilder.Stop(open, "sight", "afternoon", List.of(), true, null, null, null, 90,
                WantMatcher.visitScope("둘째 날 관람", WEDNESDAY, 2, true));
        assertThat(DayBuilder.build(f, List.of(nextDay)).drops()).extracting(DayBuilder.Drop::reason)
                .containsExactly("지정한 방문일과 다름");
        assertThat(window.includesTime(839, 900)).isFalse();
        assertThat(window.includesTime(840, 960)).isTrue();
        assertThat(window.includesTime(840, 961)).isFalse();
        assertThat(WantMatcher.visitScope("16:00 이후 14:00까지 관람", WEDNESDAY, 1).includesTime(900))
                .isFalse();
    }

    @Test
    void lastAdmissionLimitsStartWhileClosingLimitsEnd() {
        var museum = sight("한빛미술관", 35.16, 129.06);
        for (int start : List.of(959, 960, 961)) {
            var frame = frame(WINTER_WEDNESDAY, start, 21 * 60, false, List.of(), List.of());
            var built = DayBuilder.build(frame, List.of(stop(museum, "sight", "afternoon")));
            assertThat(built.steps().isEmpty()).as("start=%d", start).isEqualTo(start > 960);
            if (start <= 960) assertThat(built.steps().getFirst().endTime()).isLessThanOrEqualTo("17:00");
        }
        var early = place("작은미술관", "Arts and Entertainment > Museum", "SIGHT",
                35.16, 129.06, "수요일: 09:00 ~ 16:00");
        var frame = frame(WEDNESDAY, 990, 21 * 60, false, List.of(), List.of());
        assertThat(DayBuilder.build(frame, List.of(stop(early, "sight", "afternoon"))).steps()).isEmpty();
    }

    @Test
    void lastDayDefaultYieldsOnlyToRequiredVisitsOnThatDay() {
        var gallery = sight("빛공방", 35.16, 129.06);
        for (String start : List.of("15:29", "15:30", "15:31", "16:30")) {
            var window = WantMatcher.visitScope("둘째 날 " + start + "에 방문", WEDNESDAY, 2, true);
            var visit = new DayBuilder.Stop(gallery, "sight", "afternoon", List.of(), true,
                    null, null, null, null, window, 90);
            int end = java.time.LocalTime.parse(start).toSecondOfDay() / 60 + 90;
            assertThat(DayBuilder.defaultDayEnd(List.of(visit), 2, 1, 1020)).isEqualTo(Math.max(end, 1020));
            assertThat(DayBuilder.defaultDayEnd(List.of(visit), 1, 1, 1020)).isEqualTo(1020);
            var optional = new DayBuilder.Stop(gallery, "sight", "afternoon", List.of(), false,
                    null, null, null, null, window, 90);
            assertThat(DayBuilder.defaultDayEnd(List.of(optional), 2, 1, 1020)).isEqualTo(1020);
        }
    }

    @Test
    void sessionHoursAffectPlacementOnlyWhenTheVisitorLeftTimeOpen() {
        var facts = new com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes(null, "experience", null,
                null, null, null, java.util.Map.of("expguide", "초목염색; 오전반 취소; 오후 전 회차 정상 운영"));
        var studio = new PlaceCandidate(1, nextId++, "빛공방", null, "Museum", List.of(), "Busan", "KR",
                BigDecimal.valueOf(35.16), BigDecimal.valueOf(129.06), null, null, 0.0, null, null, null, null,
                false, null, null, null, null, "SIGHT", null, true, null, facts, null, null);
        var intent = ExplicitWishScope.intent("첫날 초목염색 체험", TripConditions.Intent.Origin.USER_TEXT,
                TripConditions.Intent.Action.EXPERIENCE, "초목염색", "빛공방", List.of());
        var flexible = intent.withScope(WantMatcher.visitScope("첫날 관람", WEDNESDAY, 2, true));
        var hours = DraftItineraryPlanner.placementWindow(flexible, studio, WEDNESDAY, 2);
        assertThat(hours.includes(1, 719, 809)).isFalse();
        assertThat(hours.includes(1, 720, 810)).isTrue();
        assertThat(hours.includes(2, 720, 810)).isFalse();
        assertThat(flexible.scope().timed()).isFalse();
        for (String time : List.of("11:59", "12:00", "12:01")) {
            var fixed = intent.withScope(WantMatcher.visitScope("첫날 " + time + "에 입장", WEDNESDAY, 2, true));
            assertThat(DraftItineraryPlanner.placementWindow(fixed, studio, WEDNESDAY, 2)).isSameAs(fixed.scope());
        }
    }
}
