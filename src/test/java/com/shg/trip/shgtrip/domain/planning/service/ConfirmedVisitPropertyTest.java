package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.*;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ConfirmedVisitPropertyTest {
    private static final LocalDate START = LocalDate.of(2031, 5, 8);

    private static String clock(int minute) {
        return LocalTime.of(minute / 60, minute % 60).toString();
    }

    private static VisitScope scope(String text) {
        return WantMatcher.visitScope(text, START, 3, true);
    }

    @Property(tries = 140, seed = "121710")
    void dateAndTimeAreOneAlternative(@ForAll @IntRange(min = 1, max = 710) int first,
                                      @ForAll @IntRange(min = 720, max = 1400) int second) {
        String a = "둘째 날 " + clock(first), b = "셋째 날 " + clock(second);
        var both = scope(a + "와 " + b + " 입장");
        assertThat(both.requiresDay(2) && both.requiresDay(3)).isTrue();
        assertThat(both.includes(2, first, first + 3)).isTrue();
        assertThat(both.includes(3, first, first + 3)).isFalse();
        for (String text : List.of(a + " 또는 " + b, b + " 혹은 " + a)) {
            var value = scope(text + " 입장");
            assertThat(value.anyDay()).isTrue();
            assertThat(value.includes(2, first, first + 3)).isTrue();
            assertThat(value.includes(3, second, second + 3)).isTrue();
            assertThat(value.includes(2, second, second + 3)).isFalse();
            assertThat(value.includes(3, first, first + 3)).isFalse();
            assertThat(value.includes(2, first - 1, first + 3)).isFalse();
            assertThat(value.includes(3, second + 1, second + 3)).isFalse();
        }
    }

    @Property(tries = 120, seed = "121711")
    void contextAndOrderDoNotChangeChoices(@ForAll @IntRange(min = 1, max = 11) int a,
                                           @ForAll @IntRange(min = 1, max = 11) int b) {
        var expected = scope((b + 12) + "시 혹은 " + (a + 12) + "시 입장");
        assertThat(scope("사진도 찍어요. 오후 " + a + "시 또는 " + b + "시 입장")).isEqualTo(expected);
        assertThat(scope("오후 " + b + "시 또는 오전 " + a + "시 입장").includesTime(a * 60)).isTrue();
    }

    @Property(tries = 120, seed = "121712")
    void endDeadlineUsesMinutePrecision(@ForAll @IntRange(min = 2, max = 1438) int end) {
        var inclusive = scope(clock(end) + "까지 퇴장");
        var exclusive = scope(clock(end) + " 전에 퇴장");
        assertThat(inclusive.includesTime(0, end)).isTrue();
        assertThat(inclusive.includesTime(0, end + 1)).isFalse();
        assertThat(exclusive.includesTime(0, end)).isFalse();
        assertThat(exclusive.includesTime(0, end - 1)).isTrue();
    }

    @Test
    void losingAnEntireWantIsDetectedEvenWhenTheDraftChecksAreEmpty() throws Exception {
        String text = "둘째 날 13시 또는 셋째 날 14시 입장";
        var intent = ExplicitWishScope.intent(text, Intent.Origin.USER_TEXT, Intent.Action.VISIT,
                "전시관", null, List.of()).withScope(scope(text));
        var expected = new Confirmation(2, List.of(new Requirement(intent, 42L, null, null)));
        var known = new Want(text, null, List.of(), null, Reach.PLACEABLE, true, false,
                List.of(), List.of(), Set.of(42L), true, null, false, intent);
        assertThat(expected.preservedBy(List.of(known))).isTrue();
        var weaker = new Want(text, null, List.of(), null, Reach.PLACEABLE, true, false,
                List.of(), List.of(), Set.of(42L), true, null, false, intent.withScope(scope("둘째 날 방문")));
        assertThat(expected.preservedBy(List.of(weaker))).isFalse();
        var mapper = new ObjectMapper();
        assertThat(mapper.readValue(mapper.writeValueAsBytes(expected), Confirmation.class)).isEqualTo(expected);
        var legacy = new TripConditions(List.of(), Map.of(), List.of(), false, "walk", null, null, "normal");
        for (var conditions : List.of(legacy, legacy.withConfirmation(expected))) {
            var ctx = new ItineraryRules.Context("normal", "walk", START, 3, null, Map.of(), conditions, "KR", List.of());
            var issues = new ArrayList<ItineraryRules.Violation>();
            TripConditionChecks.check(List.of(), new CandidateLookup(List.of()), ctx, Map.of(), issues);
            assertThat(issues.stream().anyMatch(v -> v.rule() == ItineraryRules.Rule.REQUIRED_NOT_FOUND
                    && v.severity() == ItineraryRules.Severity.HARD)).isEqualTo(conditions != legacy);
        }
    }

    @Property(tries = 80, seed = "121802")
    void optionalParticlesAndTimePositionPreserveTheSameWindow(
            @ForAll @IntRange(min = 540, max = 1080) int minute) {
        String name = "새별전시장";
        for (String text : List.of("둘째 날 " + clock(minute) + "에 " + name + " 꼭 방문",
                name + "은 둘째 날 " + clock(minute) + "에 반드시 방문해 줘. 근처에서 사진도 찍고 싶어")) {
            var visit = ExplicitWishScope.requiredVisitText(text, name);
            assertThat(visit).as(text).isNotNull();
            var window = scope(visit);
            assertThat(window.includes(2, minute, minute + 20)).isTrue();
            assertThat(window.includes(1, minute, minute + 20)).isFalse();
            assertThat(window.includes(2, minute - 1, minute + 20)).isFalse();
            assertThat(window.includes(2, minute + 1, minute + 20)).isFalse();
        }
    }

    @Test
    void eachDatedOptionKeepsItsStartAndLastAdmissionDoesNotLimitExit() {
        var window = scope("5월 8일 10:00 입장 또는 5월 9일 14:00 시작 아니면 마지막 날 16:00 입장");
        for (int day = 1; day <= 3; day++) {
            for (int time : List.of(600, 840, 960)) {
                assertThat(window.includes(day, time, time + 20)).isEqualTo(time == List.of(600, 840, 960).get(day - 1));
            }
        }
        var entry = scope("입장 마감 15:00");
        assertThat(entry.includes(1, 899, 929)).isTrue();
        assertThat(entry.includes(1, 900, 930)).isTrue();
        assertThat(entry.includes(1, 901, 931)).isFalse();
    }

    @Test
    void explicitEmphasisCannotOverrideACondition() {
        for (String prerequisite : List.of("입장권을 구할 때만", "예약이 될 때에만", "날씨가 좋으면")) {
            String qualified = "한빛공방은 " + prerequisite + " 꼭 들러 줘";
            assertThat(ExplicitWishScope.confirmedPlaces(qualified)).isEmpty();
            assertThat(ExplicitWishScope.requiredVisitText(qualified, "한빛공방")).isNull();
        }
    }
}
