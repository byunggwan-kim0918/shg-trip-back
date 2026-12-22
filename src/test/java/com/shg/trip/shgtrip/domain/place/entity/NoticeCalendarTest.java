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

class NoticeCalendarTest {
    private static final String TARGET = "자개연마";
    private static final LocalDate TUE = LocalDate.of(2027, 4, 13);

    private static PlaceAttributes guide(String text) {
        return new PlaceAttributes(null, null, null, null, null, null, Map.of("expguide", TARGET + " 체험; " + text));
    }

    @ParameterizedTest(name = "scope {0} {2} {3}")
    @CsvFileSource(resources = "/notice/scopes.psv", delimiter = '|')
    void scopedNotices(String id, String decision, LocalDate date, LocalTime time, String notice) {
        int start = time.toSecondOfDay() / 60;
        var facts = guide(notice);
        boolean expected = decision.equals("S");
        assertThat(facts.confirmsExperience(TARGET, date, 2, start)).as(id).isEqualTo(expected);
        var windows = facts.sessionWindows(TARGET, date, 2);
        if (!windows.isEmpty()) assertThat(windows.stream().anyMatch(w -> w.contains(start))).isEqualTo(expected);
    }

    @Test
    void repeatedDateAndPointControls() {
        String points = "2027-04-13 13:00, 15:00 회차 취소";
        for (String text : List.of("2027년 4월 13일 13시부터 15시까지 전관 휴관",
                "2027년 4월 13일 13시부터 2027년 4월 13일 15시까지 전관 휴관",
                "2027-04-13 13:00~15:00 전관 휴관", "2027-04-13 13:00~2027-04-13 15:00 전관 휴관", points)) {
            var facts = guide(text);
            var windows = facts.sessionWindows(TARGET, TUE, 2);
            for (int m = 690; m <= 901; m++) {
                int start = m, end = m + 90;
                boolean open = points.equals(text) ? start != 780 && start != 900 : start < 780 || start >= 900;
                boolean fits = points.equals(text) ? open : end <= 780 || start >= 900;
                assertThat(facts.confirmsExperience(TARGET, TUE, 2, start)).as("%s %d", text, m).isEqualTo(open);
                assertThat(facts.confirmsExperience(TARGET, TUE, 2, start, end)).as("%s %d", text, m).isEqualTo(fits);
                assertThat(windows.stream().anyMatch(w -> w.fits(start, end))).as("%s %d", text, m).isEqualTo(fits);
            }
        }
    }

    @Property(tries = 90, seed = "121821")
    void intervalOrSessions(@ForAll @IntRange(min = 8, max = 17) int hour,
                            @ForAll @IntRange(min = 1, max = 120) int stay,
                            @ForAll @IntRange(min = -1, max = 1) int offset) {
        int a = hour * 60, b = a + 120;
        String left = TUE + " " + hour + "시", right = (hour + 2) + "시";
        for (int start : List.of(a - stay + offset, a + offset, b + offset)) {
            boolean outside = start + stay <= a || start >= b;
            for (String separator : List.of(" ~ ", "부터 " + TUE + " ", "—" + TUE + " ")) {
                var facts = guide(left + separator + right + " 전관 휴관");
                assertThat(facts.confirmsExperience(TARGET, TUE, 2, start, start + stay)).isEqualTo(outside);
                assertThat(facts.sessionWindows(TARGET, TUE, 2).stream()
                        .anyMatch(w -> w.fits(start, start + stay))).isEqualTo(outside);
            }
            assertThat(guide(left + " 및 " + right + " 회차 취소")
                    .confirmsExperience(TARGET, TUE, 2, start, start + stay)).isEqualTo(start != a && start != b);
        }
    }

    @Property(tries = 70, seed = "121822")
    void boundedAlternatives(@ForAll @IntRange(min = 8, max = 17) int hour,
                             @ForAll @IntRange(min = -2, max = 2) int week,
                             @ForAll boolean reverse) {
        String first = "화요일 " + hour + "시", second = "수요일 " + (hour + 1) + "시";
        String list = TUE + " ~ " + TUE.plusDays(1) + " " + (reverse ? second + " 및 " + first : first + ", " + second);
        for (int day : List.of(0, 1)) {
            var date = TUE.plusWeeks(week).plusDays(day);
            int session = (hour + day) * 60;
            assertThat(guide(list + " 취소").confirmsExperience(TARGET, date, 2, session)).isEqualTo(week != 0);
            assertThat(guide(list + "만 운영").confirmsExperience(TARGET, date, 2, session + 1)).isEqualTo(week != 0);
            assertThat(guide(list + "만 운영").confirmsExperience(TARGET, date, 2, session)).isTrue();
        }
    }

    @Property(tries = 60, seed = "121823")
    void separateSubjects(@ForAll @IntRange(min = 7, max = 17) int hour, @ForAll boolean cancel,
                          @ForAll boolean reverse) {
        String other = "목칠 교실 " + hour + "시 회차";
        String target = TARGET + " 체험 " + (hour + 2) + "시 회차";
        var facts = guide("화요일 " + (reverse ? target + " 및 " + other : other + ", " + target)
                + (cancel ? " 취소" : "만 운영"));
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, hour * 60)).isEqualTo(cancel);
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, (hour + 2) * 60)).isEqualTo(!cancel);
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(1), 2, (hour + (cancel ? 2 : 0)) * 60)).isTrue();
    }

    @Test
    void daySlicesAndWeekWrap() {
        var facts = guide("2027-04-13 21:00 ~ 2027-04-15 08:00 전관 휴관");
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, 1210, 1260)).isTrue();
        assertThat(facts.confirmsExperience(TARGET, TUE, 2, 1210, 1261)).isFalse();
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(1), 2, 760)).isFalse();
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(2), 2, 479)).isFalse();
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(2), 2, 480)).isTrue();
        var weekend = guide("금~월요일 전관 휴관");
        var list = guide("금·월요일 전관 휴관");
        for (int d = 0; d < 7; d++) {
            assertThat(weekend.confirmsExperience(TARGET, TUE.plusDays(d), 2, 750)).isEqualTo(d < 3);
            assertThat(list.confirmsExperience(TARGET, TUE.plusDays(d), 2, 750)).isEqualTo(d != 3 && d != 6);
        }
    }

    @Test
    void ambiguousSubjectIsNotAnAdditionalOpening() {
        for (String pair : List.of("자개연마 체험 10시 및 초급실습 14시", "초급실습 14시 및 자개연마 체험 10시")) {
            var facts = guide(pair + "만 운영");
            assertThat(facts.confirmsExperience(TARGET, TUE, 2, 840)).isFalse();
            assertThat(facts.confirmsExperience(TARGET, TUE, 2, 600)).isTrue();
        }
    }

    @Test
    void calendarDoesNotLeakAcrossClauses() {
        String period = "2027-04-13~2027-04-14 ";
        var facts = guide(period + "2027-04-13 10시 및 2027-04-14 14시 회차 취소; 목요일 11시 회차 취소");
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(1), 2, 600)).isTrue();
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(1), 2, 840)).isFalse();
        assertThat(facts.confirmsExperience(TARGET, TUE.plusDays(2), 2, 660)).isFalse();
        assertThat(guide("2027-04-13 14시~2027-04-13 12시 전관 휴관")
                .confirmsExperience(TARGET, TUE, 2, 780)).isFalse();
        assertThat(guide("2027-04-13 14시~2027-04-13 12시 전관 휴관")
                .confirmsExperience(TARGET, TUE.plusDays(1), 2, 780)).isTrue();
        assertThat(guide("2027-04-13 23시~2027-04-14 00시 전관 휴관")
                .confirmsExperience(TARGET, TUE.plusDays(1), 2, 0)).isTrue();
    }

    @Property(tries = 49, seed = "121824")
    void weekdaySetAndSpan(@ForAll @IntRange(min = 0, max = 6) int first,
                           @ForAll @IntRange(min = 0, max = 6) int width) {
        String days = "월화수목금토일";
        int last = (first + width) % 7;
        var range = guide(days.charAt(first) + "요일부터 " + days.charAt(last) + "요일까지 전관 휴관");
        var list = guide(days.charAt(first) + "·" + days.charAt(last) + "요일 전관 휴관");
        for (int i = 0; i < 7; i++) {
            var date = TUE.minusDays(1).plusDays(i);
            boolean included = first <= last ? first <= i && i <= last : first <= i || i <= last;
            assertThat(range.confirmsExperience(TARGET, date, 2, 840)).isEqualTo(!included);
            assertThat(list.confirmsExperience(TARGET, date, 2, 840)).isEqualTo(i != first && i != last);
        }
    }
}
