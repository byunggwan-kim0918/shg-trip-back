package com.shg.trip.shgtrip.domain.place.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts.Status;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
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
        assertThat(years).isSameAs(VisitFacts.NONE);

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
}
