package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class VisitConstraintTest {
    private static final LocalDate START = LocalDate.of(2030, 12, 30);

    @Property(tries = 200, seed = "165892")
    void eventOrderAndOneMinuteBoundaries(@ForAll @IntRange(min = 1, max = 1200) int start,
                                           @ForAll @IntRange(min = 1, max = 235) int minutes,
                                           @ForAll @IntRange(min = 1, max = 5) int day) {
        String from = LocalTime.ofSecondOfDay(start * 60L).toString();
        int end = start + minutes;
        String until = LocalTime.ofSecondOfDay(end * 60L).toString();
        String date = START.plusDays(day - 1).toString();
        for (String pair : List.of("입장 " + from + ", 퇴장 " + until,
                from + "에 입장하고 " + until + "에 퇴장", "퇴장 " + until + ", 입장 " + from)) {
            var scope = WantMatcher.visitScope(date + " " + pair, START, 5, true);
            assertThat(scope.days()).containsExactly(day);
            assertThat(scope.includesTime(start, end)).as(pair).isTrue();
            assertThat(scope.includesTime(start - 1, end)).isFalse();
            assertThat(scope.includesTime(start + 1, end)).isFalse();
            assertThat(scope.includesTime(start, end + 1)).isFalse();
            assertThat(scope.includesTime(start, end - 1)).isFalse();
        }
        for (String phrase : List.of(until + "까지 퇴장", "퇴장은 " + until + "까지")) {
            var scope = WantMatcher.visitScope(phrase, START, 5, true);
            assertThat(scope.includesTime(start, end)).isTrue();
            assertThat(scope.includesTime(start, end + 1)).isFalse();
        }
    }

    @Test
    void distinctVisitsDoNotInheritOneAnothersConstraints() {
        var names = ExplicitWishScope.namedPlaces("첫날 11:02에 자수원을 꼭 방문하고 11:52까지 퇴장해 주세요. "
                + "둘째 날에도 자수원에 꼭 방문해 주세요. 단, 이곳에서 16:25까지는 나와야 해요. "
                + "다음 장소에서 17:00에 저녁을 먹을게요.");
        assertThat(names).extracting(ExplicitWishScope.NamedPlace::name).containsExactly("자수원", "자수원");
        var first = WantMatcher.visitScope(names.getFirst().visitText(), START, 3);
        var next = WantMatcher.visitScope(names.getLast().visitText(), START, 3);
        assertThat(first.days()).containsExactly(1);
        assertThat(first.latestEnd()).isEqualTo(712);
        assertThat(next.days()).containsExactly(2);
        assertThat(next.latestEnd()).isEqualTo(985);
        assertThat(next.earliest()).isNull();
        assertThat(next.invalidTime()).isFalse();
    }

    @Test
    void clockBetweenVenueAndDishDoesNotBecomeADishName() {
        var meal = ExplicitWishScope.namedPlaces("첫날 연초당에서 12:37에 솔잎면을 먹을게요.").getFirst();
        assertThat(meal.dish()).isEqualTo("솔잎면");
        assertThat(meal.name()).isEqualTo("연초당");
        assertThat(WantMatcher.visitScope(meal.visitText(), START, 2).earliest()).isEqualTo(757);
    }

    @Test
    void persistedBoundsSurviveEditingWithoutParsingTheDisplayName() throws Exception {
        String text = "첫날 14:00에 자수원을 꼭 방문하고 최소 35분 최대 75분 관람하고 15:15까지 퇴장해 주세요.";
        var visit = ExplicitWishScope.namedPlaces(text).getFirst();
        var intent = ExplicitWishScope.intent(visit.visitText(), TripConditions.Intent.Origin.USER_TEXT,
                TripConditions.Intent.Action.VISIT, visit.name(), visit.name(), List.of())
                .withScope(WantMatcher.visitScope(visit.visitText(), START, 2));
        var want = new TripConditions.Want("자수원", null, List.of(), null, null, true, false,
                List.of(), List.of(), Set.of(17L), true, null, false, intent);
        var mapper = new ObjectMapper();
        var restored = mapper.readValue(mapper.writeValueAsBytes(want), TripConditions.Want.class);
        assertThat(restored).isEqualTo(want);
        assertThat(restored.intent().permitsDuration(34)).isFalse();
        assertThat(restored.intent().permitsDuration(35)).isTrue();
        assertThat(restored.intent().permitsDuration(75)).isTrue();
        assertThat(restored.intent().permitsDuration(76)).isFalse();
        assertThat(WantMatcher.scopeOf(restored, START, 2, true).latestEnd()).isEqualTo(915);
    }

    @Test
    void exitWindowIsIndependentOfEntryAndDoesNotWrapAtMidnight() {
        var window = WantMatcher.visitScope("퇴장은 14:30~15:25 사이", START, 1);
        assertThat(window.includesTime(750, 870)).isTrue();
        assertThat(window.includesTime(750, 925)).isTrue();
        assertThat(window.includesTime(750, 869)).isFalse();
        assertThat(window.includesTime(750, 926)).isFalse();
        assertThat(WantMatcher.visitScope("입장 23:40, 퇴장 00:10", START, 1).invalidTime()).isTrue();
        var entry = WantMatcher.visitScope("14:30에 입장하고 한 시간 내에 퇴장", START, 1);
        assertThat(entry.earliest()).isEqualTo(870);
        assertThat(entry.latestEnd()).isNull();
        assertThat(WantMatcher.visitScope("입장 14:30까지", START, 1).includesTime(870, 940)).isTrue();
    }
}
