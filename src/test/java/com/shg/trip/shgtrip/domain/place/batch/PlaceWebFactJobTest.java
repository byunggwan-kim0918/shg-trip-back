package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.web.WebFacts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PlaceWebFactJobTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-28T10:00:00+09:00");
    private static final String MON_FRI_9_17 = """
            {"days": {"mon": [[540, 1020]], "tue": [[540, 1020]], "wed": [[540, 1020]], "thu": [[540, 1020]],
                      "fri": [[540, 1020]]}, "seasonal": false}""";
    private static final String OFFICIAL_TEXT = "월요일: 10:00 ~ 18:00, 화요일: 휴무";

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static WebFacts.Claim claim(String field, String value, String kind, String method) {
        return claim(field, value, kind, method, "https://" + kind.toLowerCase() + ".example/" + field);
    }

    private static WebFacts.Claim claim(String field, String value, String kind, String method, String ref) {
        return new WebFacts.Claim(field, json(value), kind, method, NOW, ref);
    }

    /** 서로 다른 안내 사이트 두 곳이 같은 값을 낸 사실. */
    private static List<WebFacts.Claim> twoListings(String field, String value) {
        return List.of(claim(field, value, "LISTING", "text_rule", "https://a.example/x"),
                claim(field, value, "LISTING", "text_rule", "https://www.b.example/y"));
    }

    private static PlaceWebFactJob.Row row(String hours, String source, String country) {
        return new PlaceWebFactJob.Row(1L, country, hours, source, null, null, null, null, null, null, null, null);
    }

    /** 관광공사 원문(영업시간 OFFICIAL_TEXT)이 있는 행. */
    private static PlaceWebFactJob.Row tourApiRow(String hours, String source) {
        return new PlaceWebFactJob.Row(1L, "KR", hours, source, null, null, null, null, OFFICIAL_TEXT, null, null, null);
    }

    @Test
    @DisplayName("요일별 시각과 휴무 요일을 생성기가 읽는 형식으로 쓰고, 모르는 요일은 적지 않는다")
    void formatsHoursAndClosedDays() {
        String text = WebFacts.openingHoursText(json(MON_FRI_9_17), json("{\"days\": [\"tue\"], \"seasonal\": false}"));
        assertThat(text).isEqualTo("월요일: 09:00 ~ 17:00, 화요일: 휴무, 수요일: 09:00 ~ 17:00, 목요일: 09:00 ~ 17:00, "
                + "금요일: 09:00 ~ 17:00");
    }

    @Test
    @DisplayName("자정을 넘기는 영업과 24시간 영업")
    void formatsOvernightAndAllDay() {
        assertThat(WebFacts.openingHoursText(json("{\"days\": {\"fri\": [[1020, 1560]]}}"), null))
                .isEqualTo("금요일: 17:00 ~ 02:00");
        assertThat(WebFacts.openingHoursText(json("{\"days\": {\"sat\": [[0, 1440]]}}"), null))
                .isEqualTo("토요일: 00:00 ~ 24:00");
    }

    @Test
    @DisplayName("한 기간만의 영업시간은 쓰지 않고 휴무 요일만 남긴다")
    void partialHoursAreNotWritten() {
        assertThat(WebFacts.openingHoursText(json("{\"days\": {\"mon\": [[550, 990]]}, \"partial\": true}"), null))
                .isNull();
        assertThat(WebFacts.openingHoursText(json("{\"days\": {\"mon\": [[550, 990]]}, \"partial\": true}"),
                json("{\"days\": [\"wed\"], \"seasonal\": false}"))).isEqualTo("수요일: 휴무");
    }

    @Test
    @DisplayName("계절 예외가 붙은 휴무 요일은 휴무로 쓰지 않는다")
    void seasonalClosureIsNotWritten() {
        assertThat(WebFacts.openingHoursText(null, json("{\"days\": [\"thu\"], \"seasonal\": true}"))).isNull();
    }

    @Test
    @DisplayName("출처 미상 영업시간은 웹 사실로 덮고, 관광공사 원문은 장소 공식 사이트만 덮는다")
    void hoursOverwriteFollowsSourceRank() {
        List<WebFacts.Claim> fromListing = twoListings("opening_hours", MON_FRI_9_17);
        List<WebFacts.Claim> fromSite = List.of(claim("opening_hours", MON_FRI_9_17, "OFFICIAL", "text_rule"));

        assertThat(PlaceWebFactJob.decide(row(null, null, "JP"), fromListing, null).hoursSource()).isEqualTo("listing");
        assertThat(PlaceWebFactJob.decide(tourApiRow(OFFICIAL_TEXT, "official"), fromListing, null).setHours()).isFalse();
        PlaceWebFactJob.Update site = PlaceWebFactJob.decide(tourApiRow(OFFICIAL_TEXT, "official"), fromSite, null);
        assertThat(site.hoursSource()).isEqualTo("site");
        assertThat(site.hours()).startsWith("월요일: 09:00 ~ 17:00");
    }

    @Test
    @DisplayName("같은 웹 출처 값이 그대로면 쓰지 않고, 바뀌면 새 값으로 쓴다")
    void sameRankRefreshesOnlyWhenChanged() {
        List<WebFacts.Claim> claims = List.of(claim("opening_hours", MON_FRI_9_17, "OFFICIAL", "text_rule"));
        String current = WebFacts.openingHoursText(json(MON_FRI_9_17), null);
        assertThat(PlaceWebFactJob.decide(row(current, "site", "JP"), claims, null).empty()).isTrue();
        assertThat(PlaceWebFactJob.decide(row("월요일: 08:00 ~ 17:00", "site", "JP"), claims, null).hours())
                .isEqualTo(current);
    }

    @Test
    @DisplayName("공식 사이트 사실이 거둬지고 안내 사이트 사실만 남으면 그 수준으로 다시 쓴다")
    void webHoursFollowRemainingLowerSource() {
        List<WebFacts.Claim> listing = twoListings("opening_hours", "{\"days\": {\"mon\": [[600, 1080]]}}");
        PlaceWebFactJob.Update u = PlaceWebFactJob.decide(row("월요일: 09:00 ~ 17:00", "site", "JP"), listing, null);
        assertThat(u.hours()).isEqualTo("월요일: 10:00 ~ 18:00");
        assertThat(u.hoursSource()).isEqualTo("listing");
    }

    @Test
    @DisplayName("관광공사 원문을 덮었던 웹 값이 거둬지거나 수준이 내려가면 원문 영업시간으로 되돌린다")
    void withdrawnWebHoursRestoreTourApiText() {
        PlaceWebFactJob.Update none = PlaceWebFactJob.decide(tourApiRow("월요일: 09:00 ~ 17:00", "site"), List.of(), null);
        assertThat(none.hours()).isEqualTo(OFFICIAL_TEXT);
        assertThat(none.hoursSource()).isEqualTo("official");
        List<WebFacts.Claim> listing = List.of(claim("opening_hours", MON_FRI_9_17, "LISTING", "text_rule"));
        assertThat(PlaceWebFactJob.decide(tourApiRow("월요일: 09:00 ~ 17:00", "site"), listing, null).hoursSource())
                .isEqualTo("official");
    }

    @Test
    @DisplayName("원문이 없는 장소의 웹 값이 거둬지면 영업시간·입장료를 지우고, 웹이 쓰지 않은 원문 값은 둔다")
    void withdrawnWebFactsAreCleared() {
        PlaceWebFactJob.Row fromWeb = new PlaceWebFactJob.Row(1L, "JP", "월요일: 09:00 ~ 17:00", "site", null, 500, "JPY",
                "site", null, null, null, null);
        PlaceWebFactJob.Update u = PlaceWebFactJob.decide(fromWeb, List.of(), null);
        assertThat(u.setHours()).isTrue();
        assertThat(u.hours()).isNull();
        assertThat(u.setFee()).isTrue();
        assertThat(u.fee()).isEqualTo(new WebFacts.Fee(null, null, null));
        assertThat(PlaceWebFactJob.decide(tourApiRow(OFFICIAL_TEXT, "official"), List.of(), null).empty()).isTrue();
    }

    @Test
    @DisplayName("낮은 수준 출처의 휴무는 공식 사이트 시간에 합치지 않는다")
    void lowerClosedDaysAreNotMerged() {
        List<WebFacts.Claim> claims = new java.util.ArrayList<>(twoListings("closed_days",
                "{\"days\": [\"tue\"], \"seasonal\": false}"));
        claims.add(claim("opening_hours", MON_FRI_9_17, "OFFICIAL", "text_rule"));
        PlaceWebFactJob.Update u = PlaceWebFactJob.decide(row(null, null, "JP"), claims, null);
        assertThat(u.hoursSource()).isEqualTo("site");
        assertThat(u.hours()).doesNotContain("휴무");
    }

    @Test
    @DisplayName("무효화로 비워진 행은 관광공사 원문으로 되살리고, 공식 사이트 값만 원문보다 앞선다")
    void clearedRowRestoresTourApiText() {
        PlaceWebFactJob.Row cleared = tourApiRow(null, null);
        PlaceWebFactJob.Update none = PlaceWebFactJob.decide(cleared, List.of(), null);
        assertThat(none.hours()).isEqualTo(OFFICIAL_TEXT);
        assertThat(none.hoursSource()).isEqualTo("official");
        assertThat(PlaceWebFactJob.decide(cleared, twoListings("opening_hours", MON_FRI_9_17), null).hoursSource())
                .isEqualTo("official");
        assertThat(PlaceWebFactJob.decide(cleared, List.of(claim("opening_hours", MON_FRI_9_17, "OFFICIAL",
                "text_rule")), null).hoursSource()).isEqualTo("site");
    }

    @Test
    @DisplayName("웹에서 쓴 영업시간의 사실이 한 기간만의 값으로 바뀌면 그 영업시간을 지운다")
    void partialReplacesStoredWebHoursWithNothing() {
        List<WebFacts.Claim> claims = List.of(claim("opening_hours",
                "{\"days\": {\"mon\": [[550, 990]]}, \"partial\": true}", "OFFICIAL", "text_rule"));
        PlaceWebFactJob.Update u = PlaceWebFactJob.decide(row("월요일: 09:10 ~ 16:30", "site", "JP"), claims, null);
        assertThat(u.setHours()).isTrue();
        assertThat(u.hours()).isNull();
        assertThat(PlaceWebFactJob.decide(tourApiRow(OFFICIAL_TEXT, "official"), claims, null).setHours()).isFalse();
    }

    @Test
    @DisplayName("안내 사이트 한 곳의 영업시간·휴무는 생성기에 쓰지 않고, 같은 사이트의 여러 페이지는 한 곳으로 센다")
    void singleListingIsNotApplied() {
        List<WebFacts.Claim> one = List.of(
                claim("opening_hours", MON_FRI_9_17, "LISTING", "text_rule", "https://market.example/a"),
                claim("opening_hours", MON_FRI_9_17, "LISTING", "text_rule", "https://www.market.example/b"),
                claim("closed_days", "{\"days\": [\"sun\"], \"seasonal\": false}", "LISTING", "text_rule",
                        "https://market.example/a"));
        assertThat(PlaceWebFactJob.decide(row(null, null, "KR"), one, null).setHours()).isFalse();
    }

    @Test
    @DisplayName("참고 사이트는 한 곳이어도 쓰고 reference로 표시하며, 낡은 글의 값은 쓰지 않는다")
    void referenceSingleSourceAndStale() {
        List<WebFacts.Claim> ref = List.of(claim("opening_hours", MON_FRI_9_17, "REFERENCE", "text_rule"));
        assertThat(PlaceWebFactJob.decide(row(null, null, "JP"), ref, null).hoursSource()).isEqualTo("reference");
        String stale = "{\"days\": {\"mon\": [[540, 1080]]}, \"stale\": true}";
        assertThat(PlaceWebFactJob.decide(row(null, null, "KR"), List.of(claim("opening_hours", stale, "REFERENCE",
                "text_rule")), null).setHours()).isFalse();
        assertThat(PlaceWebFactJob.decide(row(null, null, "KR"), twoListings("opening_hours", stale), null).setHours())
                .isFalse();
        assertThat(PlaceWebFactJob.decide(row(null, null, "KR"), List.of(claim("opening_hours", stale, "OFFICIAL",
                "text_rule")), null).hoursSource()).as("공식 사이트는 낡아도 쓴다").isEqualTo("site");
    }

    @Test
    @DisplayName("한 기간만의 값이 더 최근이어도 다른 페이지의 온전한 영업시간을 쓴다")
    void partialDoesNotShadowFullHours() {
        List<WebFacts.Claim> claims = List.of(
                claim("opening_hours", "{\"days\": {\"mon\": [[300, 1140]]}}", "OFFICIAL", "text_rule"),
                new WebFacts.Claim("opening_hours", json("{\"days\": {\"mon\": [[300, 840]]}, \"partial\": true}"),
                        "OFFICIAL", "text_rule", NOW.plusMinutes(5)));
        assertThat(PlaceWebFactJob.decide(row(null, null, "JP"), claims, null).hours()).isEqualTo("월요일: 05:00 ~ 19:00");
    }

    @Test
    @DisplayName("같은 수준에서는 여러 페이지가 일치한 값이 입점 가게 페이지 하나의 값보다 먼저다")
    void agreementBeatsSingleTenantPage() {
        String market = "{\"days\": {\"mon\": [[540, 1200]]}}";
        List<WebFacts.Claim> claims = List.of(
                claim("opening_hours", market, "OFFICIAL", "text_rule"),
                claim("opening_hours", market, "OFFICIAL", "text_rule"),
                new WebFacts.Claim("opening_hours", json("{\"days\": {\"mon\": [[660, 960]]}}"), "OFFICIAL", "text_rule",
                        NOW.plusMinutes(5)));
        assertThat(PlaceWebFactJob.decide(row(null, null, "JP"), claims, null).hours()).isEqualTo("월요일: 09:00 ~ 20:00");
    }

    @Test
    @DisplayName("입장료: 일본은 현지 통화로만, 관광공사 요금이 있는 장소는 공식 사이트 값만, 웹 값이 거둬지면 원문 요금으로")
    void feesRespectCurrencyAndTourApi() {
        List<WebFacts.Claim> yen = List.of(claim("admission_fee",
                "{\"amount\": 400, \"currency\": \"JPY\", \"free\": false}", "TOURISM", "text_rule"));
        assertThat(PlaceWebFactJob.decide(row(null, null, "JP"), List.of(claim("admission_fee",
                "{\"amount\": 400, \"currency\": \"JPY\", \"free\": false}", "LISTING", "text_rule")), null).setFee())
                .as("안내 사이트 한 곳의 입장료는 쓰지 않는다").isFalse();
        PlaceWebFactJob.Update jp = PlaceWebFactJob.decide(row(null, null, "JP"), yen, null);
        assertThat(jp.fee()).isEqualTo(new WebFacts.Fee(null, 400, "JPY"));
        assertThat(jp.feeSource()).isEqualTo("tourism");

        List<WebFacts.Claim> won = List.of(claim("admission_fee",
                "{\"amount\": 3000, \"currency\": \"KRW\", \"free\": false}", "TOURISM", "text_rule"));
        PlaceWebFactJob.Row withTourApiFee = new PlaceWebFactJob.Row(1L, "KR", null, null, 2000, null, null, null, null,
                2000, null, null);
        assertThat(PlaceWebFactJob.decide(withTourApiFee, won, null).setFee()).isFalse();
        PlaceWebFactJob.Row modelEstimate = new PlaceWebFactJob.Row(1L, "KR", null, null, 0, null, null, null, null,
                null, null, null);
        assertThat(PlaceWebFactJob.decide(modelEstimate, won, null).fee()).isEqualTo(new WebFacts.Fee(3000, null, null));

        PlaceWebFactJob.Row webOverTourApi = new PlaceWebFactJob.Row(1L, "KR", null, null, 3500, null, null, "site", null,
                2000, null, null);
        PlaceWebFactJob.Update restored = PlaceWebFactJob.decide(webOverTourApi, List.of(), null);
        assertThat(restored.fee()).isEqualTo(new WebFacts.Fee(2000, null, null));
        assertThat(restored.feeSource()).isNull();
    }

    @Test
    @DisplayName("공식 페이지 주소와 전화번호를 쓰고, 출처가 없어지면 지운다")
    void websiteAndPhone() {
        List<WebFacts.Claim> phone = List.of(claim("phone", "{\"number\": \"075-551-1234\"}", "OFFICIAL", "text_rule"));
        PlaceWebFactJob.Update u = PlaceWebFactJob.decide(row(null, null, "JP"), phone, "https://www.kiyomizudera.or.jp/");
        assertThat(u.website()).isEqualTo("https://www.kiyomizudera.or.jp/");
        assertThat(u.phone()).isEqualTo("075-551-1234");
        PlaceWebFactJob.Row same = new PlaceWebFactJob.Row(1L, "JP", null, null, null, null, null, null, null, null,
                "https://www.kiyomizudera.or.jp/", "075-551-1234");
        assertThat(PlaceWebFactJob.decide(same, phone, "https://www.kiyomizudera.or.jp/").empty()).isTrue();
        PlaceWebFactJob.Update gone = PlaceWebFactJob.decide(same, List.of(), null);
        assertThat(gone.setWebsite()).isTrue();
        assertThat(gone.website()).isNull();
        assertThat(gone.setPhone()).isTrue();
    }
}
