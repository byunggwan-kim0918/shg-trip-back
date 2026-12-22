package com.shg.trip.shgtrip.domain.place.entity;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NoticeScheduleTest {
    private static final String TARGET = "자개연마";
    private static final LocalDate TUE = LocalDate.of(2027, 4, 13);

    private static PlaceAttributes guide(String notice) {
        return new PlaceAttributes(null, null, null, null, null, null, Map.of("expguide", TARGET + " 체험; " + notice));
    }

    @ParameterizedTest(name = "{0} {2} {3}")
    @CsvFileSource(resources = {"/notice/cases.psv", "/notice/holdout.psv"}, delimiter = '|')
    void noticeContracts(String id, String expected, LocalDate date, LocalTime time, String text) {
        var facts = guide(text);
        int minute = time.toSecondOfDay() / 60;
        boolean available = expected.equals("S");
        assertThat(facts.confirmsExperience(TARGET, date, 2, minute)).as(id).isEqualTo(available);
        var windows = facts.sessionWindows(TARGET, date, 2);
        if (!windows.isEmpty()) {
            assertThat(windows.stream().anyMatch(w -> w.contains(minute))).as(id).isEqualTo(available);
        }
    }

    @Test
    void rangeAndTwoPointsDisagreeInTheInterior() {
        var closure = guide(TUE + " 13:00~15:00 전관 휴관");
        var cancelled = guide(TUE + " 13:00, 15:00 회차 취소");
        var open = closure.sessionWindows(TARGET, TUE, 2);
        var available = cancelled.sessionWindows(TARGET, TUE, 2);
        for (int m = 779; m <= 901; m++) {
            int at = m;
            boolean outside = at < 780 || at >= 900;
            boolean notCancelled = at != 780 && at != 900;
            assertThat(closure.confirmsExperience(TARGET, TUE, 2, at)).as("closure %d", at).isEqualTo(outside);
            assertThat(open.stream().anyMatch(w -> w.contains(at))).isEqualTo(outside);
            assertThat(cancelled.confirmsExperience(TARGET, TUE, 2, at)).isEqualTo(notCancelled);
            assertThat(available.stream().anyMatch(w -> w.contains(at))).isEqualTo(notCancelled);
        }
    }

    @Test
    void visitMustFitBeforeTheBuildingCloses() {
        var facts = guide("화요일 10시, 12시, 15시만 운영; 13시~15시 전관 휴관");
        var windows = facts.sessionWindows(TARGET, TUE, 2);
        assertThat(windows).hasSize(3);
        for (int end : List.of(779, 780, 781)) {
            assertThat(facts.confirmsExperience(TARGET, TUE, 2, 720, end)).isEqualTo(end <= 780);
            assertThat(windows.get(1).fits(720, end)).isEqualTo(end <= 780);
        }
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, 900, 990)).isTrue();
        assertThat(guide("13시 회차 취소").confirmsExperience(TARGET, TUE, 2, 720, 810)).isTrue();
        assertThat(guide("13시~15시 전관 휴관").confirmsExperience(TARGET, TUE, 2, 600, 960)).isFalse();
        assertThat(guide("13시~15시 전관 휴관").confirmsExperience(TARGET, TUE, 2, 779, 780)).isTrue();
    }

    @Test
    void localClocksAndAttendanceKeepTheirMeaning() {
        var facts = guide("화·수요일 오후 1시부터 3시까지 체험 중단");
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, 779)).isTrue();
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, 840)).isFalse();
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, 900)).isTrue();
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(2), 2, 840)).isTrue();
        assertThat(guide("오후 12시~14시 전관 휴관").confirmsExperience(TARGET, TUE, 2, 719, 721)).isFalse();
        assertThat(guide("시설 23:00~24:00 휴관").confirmsExperience(TARGET, TUE, 2, 1439)).isFalse();
        assertThat(guide("화요일 10시 및 수요일 14시만 운영 최소 3인")
                .confirmsExperience(TARGET, TUE, 3, 600)).isTrue();
        assertThat(guide("14:00 회차 취소; 목칠 교실 14:00 회차만 운영")
                .confirmsExperience(TARGET, TUE, 2, 840)).isFalse();
    }

    @Property(tries = 112, seed = "121819")
    void commonPredicateKeepsPairs(@ForAll @IntRange(min = 8, max = 16) int hour,
                                  @ForAll @IntRange(min = -1, max = 1) int offset,
                                  @ForAll @IntRange(min = 0, max = 2) int day) {
        String first = TUE + " " + hour + "시";
        String second = TUE.plusDays(1) + " " + (hour + 1) + ":00";
        String third = TUE.plusDays(2) + " " + (hour + 2) + "시";
        for (var group : List.of(List.of(first, second, third), List.of(third, first, second, first))) {
            var facts = guide(String.join(" 및 ", group) + " 회차만 운영");
            var date = TUE.plusDays(day);
            int exact = (hour + day) * 60;
            assertThat(facts.confirmsExperience(TARGET, date, 2, exact + offset)).isEqualTo(offset == 0);
            assertThat(facts.confirmsExperience(TARGET, date, 2, exact + 60)).isFalse();
            assertThat(facts.sessionWindows(TARGET, date, 2))
                    .containsExactly(new PlaceAttributes.SessionWindow(exact, exact));
        }
    }
}
