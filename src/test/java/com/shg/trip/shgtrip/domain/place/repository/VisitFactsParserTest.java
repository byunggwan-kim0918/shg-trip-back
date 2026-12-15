package com.shg.trip.shgtrip.domain.place.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts.Status;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class VisitFactsParserTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static VisitFactsParser.Claim claim(String field, String value, String kind) {
        try {
            return new VisitFactsParser.Claim(field, JSON.readTree(value), kind, "https://example.org/" + kind,
                    OffsetDateTime.parse("2026-11-20T00:00:00Z"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void overnightStayNeedsAnExplicitPropertyLevelRestriction() {
        var date = LocalDate.of(2028, 3, 1);
        var hall = claim("lodging_type", "{\"overnight_stay\":false,\"scope\":\"place\"}", "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(hall)).unavailableOn(date, true))
                .isEqualTo(VisitFacts.Unavailable.NOT_LODGING);
        var room = claim("lodging_type", "{\"overnight_stay\":false,\"scope\":\"meeting_room\"}", "OFFICIAL");
        var label = claim("lodging_type", "{\"type\":\"event_space\"}", "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(room, label)).unavailableOn(date, false)).isNull();
        var lodge = claim("lodging_type", "{\"overnight_stay\":true,\"scope\":\"place\"}", "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(hall, lodge)).unavailableOn(date, false)).isNull();
    }

    @Test
    void datedAndPermanentClosuresNeedPositiveScopedEvidence() {
        var date = LocalDate.of(2027, 2, 24);
        var dated = VisitFactsParser.parse(List.of(claim("listing_status", """
                {"status":"temporarily_closed","from":"2027-02-24","through":"2027-02-25"}
                """, "OFFICIAL")));
        assertThat(dated.unavailableOn(date.minusDays(1), false)).isNull();
        assertThat(dated.unavailableOn(date, true)).isEqualTo(VisitFacts.Unavailable.CLOSED);
        assertThat(dated.unavailableOn(date.plusDays(1), false)).isEqualTo(VisitFacts.Unavailable.CLOSED);
        assertThat(dated.unavailableOn(date.plusDays(2), false)).isNull();

        var closed = claim("listing_status", "{\"status\":\"permanently_closed\"}", "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(closed)).unavailableOn(date, false))
                .isEqualTo(VisitFacts.Unavailable.PERMANENTLY_CLOSED);
        var reopened = new VisitFactsParser.Claim("listing_status", JSON.createObjectNode().put("status", "reopened"),
                "OFFICIAL", closed.ref(), closed.observedAt().plusDays(1));
        assertThat(VisitFactsParser.parse(List.of(closed, reopened)).unavailableOn(date, false)).isNull();
        var scheduledReopening = new VisitFactsParser.Claim("listing_status",
                JSON.createObjectNode().put("status", "reopened").put("from", date.plusDays(1).toString()),
                "OFFICIAL", closed.ref(), closed.observedAt().plusDays(1));
        var untilReopening = VisitFactsParser.parse(List.of(closed, scheduledReopening));
        assertThat(untilReopening.unavailableOn(date, false)).isEqualTo(VisitFacts.Unavailable.PERMANENTLY_CLOSED);
        assertThat(untilReopening.unavailableOn(date.plusDays(1), false)).isNull();

        var separate = claim("listing_status", """
                {"status":"temporarily_closed","from":"2027-03-24","through":"2027-03-25"}
                """, "OFFICIAL");
        var dates = VisitFactsParser.parse(List.of(separate, claim("listing_status", """
                {"status":"temporarily_closed","from":"2027-02-24","through":"2027-02-25"}
                """, "OFFICIAL")));
        assertThat(dates.unavailableOn(date, false)).isEqualTo(VisitFacts.Unavailable.CLOSED);
        assertThat(dates.unavailableOn(date.plusWeeks(2), false)).isNull();
        assertThat(dates.unavailableOn(date.plusMonths(1), false)).isEqualTo(VisitFacts.Unavailable.CLOSED);
        assertThat(VisitFactsParser.parse(List.of(claim("listing_status", """
                {"status":"permanently_closed","stale":true}
                """, "OFFICIAL"), claim("listing_status", "{\"listed\":false}", "TOURISM")))
                .unavailableOn(date, false)).isNull();
    }

    @Test
    void wholePlaceAccessAndSeasonRulesDoNotInventClosureForOtherFacilities() {
        var date = LocalDate.of(2027, 2, 24);
        var restricted = claim("access_requirements", "{\"audience\":\"transit_passengers_only\"}", "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(restricted)).unavailableOn(date, true))
                .isEqualTo(VisitFacts.Unavailable.RESTRICTED_ACCESS);
        assertThat(VisitFactsParser.parse(List.of(claim("access_requirements", """
                {"audience":"guests_only","scope":"restaurant"}
                """, "OFFICIAL"), claim("access_requirements", "{\"audience\":\"private\"}", "LISTING")))
                .unavailableOn(date, false)).isNull();

        var seasonal = VisitFactsParser.parse(List.of(claim("seasonal_hours", """
                {"scope":"regular_visit","seasonal":true,"operating_months":[4,5,6,7,8,9]}
                """, "OFFICIAL")));
        assertThat(seasonal.unavailableOn(date, false)).isEqualTo(VisitFacts.Unavailable.OUT_OF_SEASON);
        assertThat(seasonal.unavailableOn(date.plusMonths(2), false)).isNull();
        var limited = VisitFactsParser.parse(List.of(claim("seasonal_hours", """
                {"scope":"regular_visit","operating_period":{"from":"2027-02-24","through":"2027-02-25"}}
                """, "OFFICIAL")));
        assertThat(limited.unavailableOn(date.minusDays(1), false)).isEqualTo(VisitFacts.Unavailable.OUT_OF_SEASON);
        assertThat(limited.unavailableOn(date, false)).isNull();
        assertThat(limited.unavailableOn(date.plusDays(2), false)).isEqualTo(VisitFacts.Unavailable.OUT_OF_SEASON);
    }

    @Test
    void aReservationRequirementAndAConfirmedSoldOutDateHaveDifferentEffects() {
        var date = LocalDate.of(2027, 2, 24);
        var required = claim("reservation", "{\"required\":true}", "OFFICIAL");
        var bookingRequired = VisitFactsParser.parse(List.of(required));
        assertThat(bookingRequired.confirmedReservationRequired()).isTrue();
        assertThat(bookingRequired.unavailableOn(date, false)).isNull();
        var soldOut = claim("reservation", """
                {"available":false,"from":"2027-02-24","through":"2027-02-24"}
                """, "OFFICIAL");
        var facts = VisitFactsParser.parse(List.of(required, soldOut));
        assertThat(facts.unavailableOn(date, false)).isEqualTo(VisitFacts.Unavailable.BOOKING_UNAVAILABLE);
        assertThat(facts.unavailableOn(date, true)).isNull();
        assertThat(facts.unavailableOn(date.plusDays(1), false)).isNull();
    }

    @Test
    void accessTicketNeedsIndependentPublishedEvidence() {
        var access = claim("transport_access", """
                {"ropeway_place_id":42,"round_trip":{"adult":1800,"currency":"JPY"},"visit_date_verified":false}
                """, "OFFICIAL");
        var venue = claim("venue_membership", """
                {"parent_place_id":16,"relation":"inside"}
                """, "TOURISM");
        var facts = VisitFactsParser.parse(List.of(access, venue));
        assertThat(facts.forMeal(20000).accessTicket()).isEqualTo(
                new VisitFacts.AccessTicket(42, 16L, "GONDOLA", java.math.BigDecimal.valueOf(1800), "JPY"));
        var partial = claim("transport_access", """
                {"transport_place_id":7,"mode":"ferry","round_trip":{"child":150,"currency":"KRW"}}
                """, "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(partial)).accessTicket().adult()).isNull();
        assertThat(VisitFactsParser.parse(List.of(claim("transport_access", access.value().toString(), "LISTING")))
                .accessTicket()).isNull();
        assertThat(VisitFactsParser.parse(List.of(access, partial)).accessTicket().adult()).isNull();
    }

    @Test
    void onlyTheRequestedServiceAndItemSetTheEstimatedMealPrice() {
        var lunch = claim("menu", """
                {"service_period":"lunch","currency":"KRW","items":[{"name":"Linguine","price":21000}],"aliases":["링귀네"]}
                """, "OFFICIAL");
        var dinner = claim("menu", """
                {"service_period":"dinner","currency":"KRW","items":[{"name":"Linguine","price":28500},{"name":"Ravioli"}],
                 "aliases":["이탈리아 요리"]}
                """, "OFFICIAL");
        var facts = VisitFactsParser.parse(List.of(lunch, dinner));
        assertThat(facts.dishPrice("lunch", "링귀네", List.of())).isEqualTo(21000);
        assertThat(facts.dishPrice("dinner", "링귀네", List.of("Linguine"))).isEqualTo(28500);
        assertThat(facts.dishPrice("dinner", "이탈리아 요리", List.of())).isNull();
        assertThat(facts.allowsDishAt("lunch", "이탈리아 요리", List.of())).isFalse();
        assertThat(facts.allowsDishAt("dinner", "이탈리아 요리", List.of())).isTrue();
        assertThat(facts.allowsDishAt("lunch", "Ravioli", List.of())).isFalse();
        assertThat(facts.allowsDishAt("dinner", "Ravioli", List.of())).isTrue();
        assertThat(facts.dishPrice("dinner", "Ravioli", List.of())).isNull();
        var conflicting = claim("menu", """
                {"service_period":"lunch","currency":"KRW","items":[{"name":"Linguine","price":24000}]}
                """, "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(lunch, conflicting))
                .dishPrice("lunch", "Linguine", List.of())).isNull();
    }

    @Test
    void scopedMonthHoursApplyOnlyToTheMainVisit() {
        var facts = VisitFactsParser.parse(List.of(claim("seasonal_hours", """
                {"seasonal":true,"windows":[
                  {"months":[1],"scope":"viewing_area","opens":520,"closes":990},
                  {"months":[1],"scope":"alpaca_ranch","opens":520,"closes":960},
                  {"scope":"winter_facilities","condition":"by facility and date"}]}
                """, "OFFICIAL")));
        assertThat(facts.seasonalHoursOn(LocalDate.of(2027, 1, 16))).isEqualTo(new VisitFacts.HoursWindow(520, 990));
        assertThat(facts.seasonalHoursOn(LocalDate.of(2027, 4, 16))).isNull();
    }

    @Test
    void aRequestedFacilityUsesItsPublishedWindowWithoutChangingParentHours() {
        var facts = VisitFactsParser.parse(List.of(claim("seasonal_hours", """
                {"facility_name":"Winter Garden","windows":[
                  {"scope":"regular_visit","months":[1],"opens":540,"closes":1020},
                  {"scope":"greenhouse","months":[1],"opens":600,"closes":960},
                  {"scope":"greenhouse","months":[4],"opens":600,"closes":960,"condition":"early April only"}]}
                """, "OFFICIAL")));
        var january = LocalDate.of(2027, 1, 12);
        assertThat(facts.seasonalHoursOn(january)).isEqualTo(new VisitFacts.HoursWindow(540, 1020));
        var facility = facts.forExperiences(List.of("겨울 온실에서 꽃 보기"));
        assertThat(facility.seasonalHoursOn(january)).isEqualTo(new VisitFacts.HoursWindow(600, 960));
        assertThat(facility.seasonalHoursOn(january.plusMonths(3))).isNull();
    }

    @Test
    void conflictingMonthHoursDoNotBecomeConfirmedHours() {
        var facts = VisitFactsParser.parse(List.of(
                claim("seasonal_hours", """
                        {"months":[7],"scope":"regular_visit","opens":360,"closes":1110}
                        """, "OFFICIAL"),
                claim("seasonal_hours", """
                        {"months":[7],"scope":"regular_visit","opens":360,"closes":1080}
                        """, "OFFICIAL")));
        assertThat(facts.seasonalHoursOn(LocalDate.of(2027, 7, 20))).isNull();
    }

    @Test
    void eventHoursCannotReplaceOrdinaryHours() throws Exception {
        var temporary = JSON.readTree("{\"days\":{\"mon\":[[1050,1260]]},\"seasonal\":false}");
        var regular = JSON.readTree("{\"days\":{\"mon\":[[360,1080]]}}");
        var entry = JSON.readTree("{\"minute\":840}");
        var facts = VisitFactsParser.parse(List.of(
                new VisitFactsParser.Claim("opening_hours", temporary, "OFFICIAL", "https://example.org/news/exhibition", null),
                new VisitFactsParser.Claim("opening_hours", regular, "REFERENCE", "osm:1", null),
                new VisitFactsParser.Claim("opening_hours", regular, "REFERENCE", "https://guide.example.net/art", null),
                new VisitFactsParser.Claim("last_entry", entry, "OFFICIAL", "https://example.org/event/", null)));
        assertThat(facts.regularHours("월요일: 17:30 ~ 21:00")).isEqualTo("월요일: 06:00 ~ 18:00");
        assertThat(facts.hoursCorrection().status()).isEqualTo(Status.ESTIMATED);
        assertThat(facts.confirmedLastEntry()).isNull();
        assertThat(facts.regularHours("월요일: 09:00 ~ 18:00")).isEqualTo("월요일: 09:00 ~ 18:00");
    }

    @Test
    void seasonalProjectionDoesNotConfirmYearRoundNightOpening() {
        String evening = "월요일: 17:00 ~ 22:00";
        var seasonal = claim("opening_hours", """
                {"days":{"mon":[[1020,1320]]},"seasonal":true}
                """, "OFFICIAL");
        var regular = claim("opening_hours", """
                {"days":{"mon":[[0,1440]]}}
                """, "TOURISM");
        var winter = claim("seasonal_hours", """
                {"scope":"regular_visit","months":[1],"opens":1020,"closes":1320}
                """, "OFFICIAL");
        var facts = VisitFactsParser.parse(List.of(seasonal, regular, winter));
        assertThat(facts.weeklyHoursStatus(evening)).isEqualTo(Status.ESTIMATED);
        assertThat(facts.unresolvedSeasonalHours(evening, LocalDate.of(2027, 8, 2))).isTrue();
        assertThat(facts.unresolvedSeasonalHours(evening, LocalDate.of(2027, 1, 4))).isFalse();
        assertThat(facts.weeklyHoursStatus("월요일: 00:00 ~ 24:00")).isNull();
        var alsoOrdinary = claim("opening_hours", """
                {"days":{"mon":[[1020,1320]]}}
                """, "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(seasonal, alsoOrdinary)).weeklyHoursStatus(evening)).isNull();
    }

    @Test
    void seasonalOpeningRemainsWhenThereIsNoVerifiedReplacement() throws Exception {
        var winter = JSON.readTree("{\"days\":{\"mon\":[[520,990]]},\"seasonal\":true}");
        var facts = VisitFactsParser.parse(List.of(
                new VisitFactsParser.Claim("opening_hours", winter, "OFFICIAL", "https://example.org/winter", null),
                new VisitFactsParser.Claim("opening_hours", winter, "OFFICIAL", "https://example.org/news/winter", null)));

        assertThat(facts.hoursCorrection()).isNull();
        assertThat(facts.regularHours("월요일: 08:40 ~ 16:30")).isEqualTo("월요일: 08:40 ~ 16:30");
    }

    @Test
    void respectsOnlyConfirmedDatedClosures() {
        String period = "{\"from\":\"2027-01-23\",\"through\":\"2027-02-12\"}";
        VisitFacts facts = VisitFactsParser.parse(List.of(claim("closure_period", period, "OFFICIAL")));
        assertThat(facts.closedOn(LocalDate.of(2027, 1, 23))).isTrue();
        assertThat(facts.closedOn(LocalDate.of(2027, 2, 12))).isTrue();
        assertThat(facts.closedOn(LocalDate.of(2027, 2, 13))).isFalse();
        assertThat(facts.closedOn(LocalDate.of(2028, 1, 23))).isFalse();
        assertThat(VisitFactsParser.parse(List.of(claim("closure_period", period, "LISTING"),
                claim("closure_period", "{}", "OFFICIAL"))).closures()).isEmpty();
    }

    @Test
    @DisplayName("입장료는 출처 수준이 가장 높은 값을 쓰고, 공식 출처면 확인값이다")
    void admissionPicksHighestSource() {
        VisitFacts f = VisitFactsParser.parse(List.of(
                claim("admission_fee", "{\"free\":false,\"amount\":12000,\"currency\":\"KRW\"}", "LISTING"),
                claim("admission_fee", "{\"free\":false,\"amount\":10000,\"currency\":\"KRW\"}", "OFFICIAL")));

        assertThat(f.admission().won()).isEqualTo(10000);
        assertThat(f.admission().status()).isEqualTo(Status.CONFIRMED);
        assertThat(f.sources()).extracting(VisitFacts.Source::kind).containsExactly("OFFICIAL");
    }

    @Test
    @DisplayName("출처 없는 보강 값의 0원은 무료가 아니라 미확인이고, 참고 출처·낡은 값은 추정이다")
    void enrichedZeroIsUnknownAndReferenceIsEstimated() {
        assertThat(VisitFactsParser.parse(List.of(
                claim("admission_fee", "{\"free\":true,\"amount\":0,\"currency\":\"KRW\"}", VisitFactsParser.ENRICHED)))
                .admission()).isNull();
        assertThat(VisitFactsParser.parse(List.of(
                claim("admission_fee", "{\"free\":true,\"amount\":0,\"currency\":\"KRW\"}", "REFERENCE")))
                .admission()).isEqualTo(new VisitFacts.Fee(0, Status.ESTIMATED));
        assertThat(VisitFactsParser.parse(List.of(
                claim("admission_fee", "{\"free\":true,\"stale\":true,\"amount\":0}", "OFFICIAL")))
                .admission().status()).isEqualTo(Status.ESTIMATED);
    }

    @Test
    @DisplayName("엔화 입장료는 원화로 바꾸고, 터무니없이 큰 금액은 쓰지 않는다")
    void convertsCurrencyAndRejectsAbsurd() {
        assertThat(VisitFactsParser.parse(List.of(
                claim("admission_fee", "{\"free\":false,\"amount\":1000,\"currency\":\"JPY\"}", "OFFICIAL")))
                .admission().won()).isBetween(8000, 10000);
        assertThat(VisitFactsParser.parse(List.of(
                claim("admission_fee", "{\"free\":false,\"amount\":2026000,\"currency\":\"KRW\"}", "OFFICIAL")))
                .admission()).isNull();
    }

    @Test
    @DisplayName("마지막 입장·휴무 요일·부정기 휴무·예약을 읽고, '정기 휴무 없음'은 빈 집합이다")
    void readsEntryClosuresAndReservation() {
        VisitFacts f = VisitFactsParser.parse(List.of(
                claim("last_entry", "{\"minute\":1020}", "OFFICIAL"),
                claim("closed_days", "{\"days\":[\"mon\"],\"none\":false,\"irregular\":true}", "TOURISM"),
                claim("reservation", "{\"required\":true}", "OFFICIAL")));

        assertThat(f.lastEntryMinute()).isEqualTo(1020);
        assertThat(f.closedDays()).containsExactly(DayOfWeek.MONDAY);
        assertThat(f.confirmedClosedDays()).isTrue();
        assertThat(f.irregularClosure()).isTrue();
        assertThat(f.reservationRequired()).isTrue();

        VisitFacts none = VisitFactsParser.parse(List.of(
                claim("closed_days", "{\"days\":[],\"none\":true}", "OFFICIAL")));
        assertThat(none.closedDays()).isEmpty();
    }

    @Test
    @DisplayName("메뉴 이름과 공식·관광기관 소개는 음식 근거로 싣고 목록 사이트 소개는 싣지 않는다")
    void dishTextsFromMenuAndOfficialDescription() {
        VisitFacts f = VisitFactsParser.parse(List.of(
                claim("menu", "{\"items\":[{\"name\":\"串カツ盛り合わせ\",\"price\":1200}],\"currency\":\"JPY\"}", "LISTING"),
                claim("description", "{\"lang\":\"ja\",\"text\":\"石垣牛のステーキをはじめ\"}", "OFFICIAL"),
                claim("description", "{\"text\":\"SUN,カフェ,富士山,うどん,ほうとう,お土産,レストラン\"}", "OFFICIAL"),
                claim("description", "{\"lang\":\"ja\",\"text\":\"大阪名物のどて焼き\"}", "LISTING"),
                claim("menu", "{\"items\":[{\"name\":\"ほうとう\",\"price\":1300}]}", "MODEL")));

        assertThat(f.dishes()).containsExactly("串カツ盛り合わせ", "石垣牛のステーキをはじめ");
    }

    @Test
    void regularMealsRequireCurrentEvidenceForTheVenue() {
        var takeaway = claim("menu", "{\"regular_meal\":false}", "OFFICIAL");
        var lunch = claim("meal_service", "{\"regular_meal\":true}", "OFFICIAL");
        assertThat(VisitFactsParser.parse(List.of(takeaway)).regularMeal()).isFalse();
        assertThat(VisitFactsParser.parse(List.of(lunch)).regularMeal()).isTrue();
        assertThat(VisitFactsParser.parse(List.of(lunch, takeaway)).regularMeal()).isNull();
        assertThat(VisitFactsParser.parse(List.of(
                claim("meal_service", "{\"regular_meal\":true,\"scope\":\"onsite restaurant\"}", "OFFICIAL"),
                claim("menu", "{\"regular_meal\":true,\"stale\":true}", "OFFICIAL"),
                claim("menu", "{\"regular_meal\":true}", "LISTING"))).regularMeal()).isNull();
    }

    @Test
    @DisplayName("식사 가격은 메뉴 중앙값을 쓰고 연도처럼 읽힌 값·한 끼 범위 밖 값은 버린다")
    void mealFromMenuMedian() {
        VisitFacts f = VisitFactsParser.parse(List.of(claim("menu",
                "{\"items\":[{\"name\":\"라면\",\"price\":13000},{\"name\":\"덮밥\",\"price\":16000},"
                        + "{\"name\":\"회\",\"price\":35000},{\"name\":\"감기\",\"price\":2026},"
                        + "{\"name\":\"단체\",\"price\":500000}],\"currency\":\"KRW\"}", "LISTING")));
        assertThat(f.mealWon()).isEqualTo(16000);

        VisitFacts years = VisitFactsParser.parse(List.of(claim("menu",
                "{\"items\":[{\"name\":\"감기\",\"price\":2026},{\"name\":\"월드컵\",\"price\":2026}],\"currency\":\"KRW\"}",
                "LISTING")));
        assertThat(years.mealWon()).isNull();
        assertThat(years.sources()).isEmpty();

        VisitFacts range = VisitFactsParser.parse(List.of(claim("price_range",
                "{\"min\":10000,\"max\":30000,\"currency\":\"KRW\"}", "LISTING")));
        assertThat(range.mealWon()).isEqualTo(20000);
    }

    @Test
    @DisplayName("확인된 웹 휴무만 보강 배치 휴무보다 앞서고, 추정 웹 휴무는 짓기·검사에 쓰지 않는다")
    void closedDaysMergePolicy() {
        VisitFacts confirmedNone = VisitFactsParser.parse(List.of(claim("closed_days", "{\"days\":[],\"none\":true}", "OFFICIAL")));
        VisitFacts estimatedTue = VisitFactsParser.parse(List.of(claim("closed_days", "{\"days\":[\"tue\"]}", "LISTING")));

        assertThat(PlaceFactsReader.mergedClosedDays(Set.of(DayOfWeek.MONDAY), confirmedNone)).isEmpty();
        assertThat(PlaceFactsReader.mergedClosedDays(Set.of(DayOfWeek.MONDAY), estimatedTue))
                .containsExactly(DayOfWeek.MONDAY);
        assertThat(PlaceFactsReader.mergedClosedDays(Set.of(), estimatedTue)).isEmpty();
    }

    @Test
    @DisplayName("같은 수준 출처끼리 엇갈리면 확정하지 않고, 쓸 수 없는 값(개장 시각을 마지막 입장으로 읽은 값)은 충돌로 보지 않는다")
    void sameRankConflictsAreEstimated() {
        VisitFacts conflicting = VisitFactsParser.parse(List.of(
                claim("closed_days", "{\"days\":[\"mon\"]}", "OFFICIAL"),
                claim("closed_days", "{\"days\":[\"sun\"]}", "OFFICIAL")));
        assertThat(conflicting.closedDaysStatus()).isEqualTo(Status.ESTIMATED);

        VisitFacts entry = VisitFactsParser.parse(List.of(
                claim("opening_hours", "{\"days\":{\"mon\":[[540,1080]]}}", "OFFICIAL"),
                claim("last_entry", "{\"minute\":540}", "OFFICIAL"),
                claim("last_entry", "{\"minute\":1020}", "OFFICIAL")));
        assertThat(entry.lastEntryMinute()).isEqualTo(1020);
        assertThat(entry.confirmedLastEntry()).isEqualTo(1020);

        VisitFacts stale = VisitFactsParser.parse(List.of(claim("last_entry", "{\"minute\":1020,\"stale\":true}", "OFFICIAL")));
        assertThat(stale.confirmedLastEntry()).isNull();
    }

    @Test
    @DisplayName("출처 없이 저장된 입장료가 관광공사 원문을 다시 읽은 값과 같으면 관광기관 값이다")
    void tourApiFeeIsTourism() throws Exception {
        assertThat(PlaceFactsReader.sourceKindOf(VisitFactsParser.ENRICHED,
                JSON.readTree("{\"free\":true,\"amount\":0,\"officialText\":\"무료\"}"))).isEqualTo("TOURISM");
        assertThat(PlaceFactsReader.sourceKindOf(VisitFactsParser.ENRICHED,
                JSON.readTree("{\"free\":false,\"amount\":3000,\"officialText\":\"성인 3,000원\"}"))).isEqualTo("TOURISM");
        assertThat(PlaceFactsReader.sourceKindOf(VisitFactsParser.ENRICHED,
                JSON.readTree("{\"free\":true,\"amount\":0,\"officialText\":\"성인 3,000원\"}"))).isEqualTo(VisitFactsParser.ENRICHED);
        assertThat(PlaceFactsReader.sourceKindOf(VisitFactsParser.ENRICHED,
                JSON.readTree("{\"free\":true,\"amount\":0}"))).isEqualTo(VisitFactsParser.ENRICHED);
    }

    @Test
    void mealCutoffsStaySeparateFromLastAdmission() {
        var facts = VisitFactsParser.parse(List.of(claim("last_order",
                "{\"lunch\":810,\"dinner\":1200,\"dinner_except\":[\"thu\"]}", "OFFICIAL")));
        assertThat(facts.confirmedLastEntry()).isNull();
        assertThat(facts.sources()).extracting(VisitFacts.Source::field).containsExactly("last_order");
        assertThat(facts.forMeal(9000).lastOrderOn("lunch", DayOfWeek.THURSDAY)).isEqualTo(810);
        assertThat(facts.lastOrderOn("dinner", DayOfWeek.THURSDAY)).isNull();
        assertThat(facts.lastOrderOn("dinner", DayOfWeek.FRIDAY)).isEqualTo(1200);
    }

    @Test
    void ambiguousOrUnverifiedOrdersDoNotCloseTheRestaurant() {
        var facts = VisitFactsParser.parse(List.of(
                claim("last_order", "{\"lunch\":810,\"dinner\":1190}", "OFFICIAL"),
                claim("last_order", "{\"lunch\":780,\"dinner\":1190}", "OFFICIAL")));
        assertThat(facts.lastOrderOn("lunch", DayOfWeek.TUESDAY)).isNull();
        assertThat(facts.lastOrderOn("dinner", DayOfWeek.TUESDAY)).isEqualTo(1190);
        for (var bad : List.of(
                claim("last_order", "{\"lunch\":810}", "LISTING"),
                claim("last_order", "{\"lunch\":810,\"stale\":true}", "OFFICIAL"),
                claim("last_order", "{\"lunch\":810,\"lunch_except\":[\"unknown\"]}", "OFFICIAL"))) {
            assertThat(VisitFactsParser.parse(List.of(bad)).lastOrders()).isEmpty();
        }
    }

    @Test
    void lastAdmissionUsesTheClosingTimeOfTheActualDay() {
        var facts = VisitFactsParser.parse(List.of(claim("last_entry", "{\"before_close\":60}", "OFFICIAL")));
        assertThat(facts.lastEntryBeforeClose()).isEqualTo(60);
        assertThat(facts.confirmedLastEntry()).isNull();
        var conflict = VisitFactsParser.parse(List.of(claim("last_entry", "{\"before_close\":60}", "OFFICIAL"),
                claim("last_entry", "{\"before_close\":30}", "OFFICIAL")));
        assertThat(conflict.lastEntryBeforeClose()).isNull();
        assertThat(VisitFactsParser.parse(List.of(claim("last_entry", "{\"before_close\":75}", "LISTING")))
                .lastEntryBeforeClose()).isNull();
    }
}
