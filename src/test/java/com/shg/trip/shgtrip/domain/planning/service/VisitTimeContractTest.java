package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.VisitScope.TimeState;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VisitTimeContractTest {
    @Test
    void allLocalMinutesHaveTheSameInclusiveCutoffAndExactEntry() {
        LocalDate day = LocalDate.of(2030, 2, 4);
        for (int m = 0; m < 1440; m++) {
            int hour = m / 60;
            String digits = Integer.toString(m % 60 + 100).substring(1);
            for (String token : List.of(LocalTime.of(hour, m % 60).toString(),
                    hour + "시 " + digits + "분", (hour < 12 ? "오전 " : "오후 ") + ((hour + 11) % 12 + 1) + "시" + digits + "분",
                    hour + "時" + digits + "分")) {
                var end = WantMatcher.visitScope(token + "까지 퇴장", day, 1, true);
                assertThat(end.latestEnd()).as(token).isEqualTo(m);
                assertThat(end.includesTime(0, m)).isTrue();
                if (m > 0) assertThat(end.includesTime(0, m - 1)).isTrue();
                assertThat(end.includesTime(0, m + 1)).isFalse();
                var start = WantMatcher.visitScope("입장 " + token, day, 1, true);
                assertThat(start.includesTime(m)).as(token).isTrue();
                assertThat(start.includesTime(m - 1) || start.includesTime(m + 1)).isFalse();
            }
        }
    }

    @Test
    void rolesSurviveReorderingAndCorrection() {
        var expected = VisitTime.parse("13:30에 입장하고 16:45까지 퇴장", true);
        for (String pair : List.of("퇴장은 16시45분까지, 입장은 오후 1시 반", "입장 13 : 30, 퇴장 16:45까지",
                "입장 13:30, exit by 4:45 pm")) {
            assertThat(VisitTime.parse(pair, true)).as(pair).isEqualTo(expected);
        }
        assertThat(VisitTime.parse("Leave City Gallery by 4:45 PM", true).latestEnd()).isEqualTo(1005);
        assertThat(VisitTime.replaceStart("퇴장 14:12까지, 입장은 13:50", "12:10"))
                .isEqualTo("퇴장 14:12까지, 입장은 12:10");
    }

    @Test
    void failedAndContradictoryEvidenceCannotBecomeAnUnrestrictedVisit() {
        assertThat(VisitTime.parse("2시간 체류", true).state()).isEqualTo(TimeState.UNSPECIFIED);
        for (String token : List.of("26:00", "15시 901분", "오후 14시", "세 시", "11:60")) {
            assertThat(VisitTime.parse(token, true).state()).as(token).isEqualTo(TimeState.UNPARSED);
        }
        assertThat(VisitTime.parse("13시 입장, 13시 퇴장", true).state()).isEqualTo(TimeState.CONFLICT);
        assertThat(VisitTime.parse("14:00, 15:00", true).state()).isEqualTo(TimeState.AMBIGUOUS);
    }
}
