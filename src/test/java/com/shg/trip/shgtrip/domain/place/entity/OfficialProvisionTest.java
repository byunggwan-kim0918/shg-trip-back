package com.shg.trip.shgtrip.domain.place.entity;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.Provision.*;
import static org.assertj.core.api.Assertions.assertThat;

class OfficialProvisionTest {
    private static PlaceAttributes guide(String text) {
        return new PlaceAttributes(null, "experience", null, null, null, null, Map.of("expguide", text));
    }

    @Test
    void datedSuspensionRequiresBothACompletePeriodAndIndependentEvidenceOfTheOffer() {
        String item = "종이 세공";
        String period = "2030-12-30~2031-01-02 ";
        LocalDate first = LocalDate.of(2030, 12, 30);
        for (String text : List.of("전 프로그램 중단", item + " 운영 중단", "운영 중단")) {
            var facts = guide(item + ";" + period + text);
            assertThat(facts.confirmsExperience(item, first.minusDays(1))).isTrue();
            assertThat(facts.confirmsExperience(item, first)).isFalse();
            assertThat(facts.confirmsExperience(item, first.plusDays(3))).isFalse();
            assertThat(facts.confirmsExperience(item, first.plusDays(4))).isTrue();
            assertThat(facts.confirmsExperience(item)).isFalse();
            assertThat(guide(period + text).confirmsExperience(item, first.plusDays(4))).isFalse();
            assertThat(guide(item + ";" + period + text + ";전 프로그램 중단")
                    .confirmsExperience(item, first.plusDays(4))).isFalse();
        }
        assertThat(guide(item + ";" + period + "보수로 휴관 이후 전 프로그램 운영 중단")
                .confirmsExperience(item, first.plusDays(4))).isFalse();
        for (String invalid : List.of("2031-01-02~2030-12-30", "2030-02-30~2030-03-01")) {
            assertThat(guide(item + ";" + invalid + " 운영 중단").confirmsExperience(item, first)).isFalse();
        }
    }

    @Test
    void noticesAreScopedBySubjectAndDoNotCreatePositiveEvidence() {
        for (String name : List.of("모시 세공", "모빌만들기", "Paper Dye", "木工")) {
            for (String separator : List.of(";", "；", "\n", ". ", " | ")) {
                for (String notice : List.of("안전 보강으로 전 프로그램 운영 중지", "강풍으로 모든 체험 휴업",
                        "장비 이상으로 " + name + "은 운영 중단", "보수로 운영 중단")) {
                    assertThat(guide(name + separator + notice).provision("expguide", name)).as(notice).isEqualTo(CONFLICT);
                }
                for (String notice : List.of("다른 종목만 운영 중단", "다른 반만 강풍 피해로 중단",
                        "현재 별관은 보수로 휴관", name + " 심화반만 중단", "별관의 전 프로그램 운영 중지",
                        "설비 교체로 가죽 수업은 중지", "운영 중단 해제")) {
                    assertThat(guide(name + separator + notice).confirmsExperience(name)).as(notice).isTrue();
                }
            }
            assertThat(guide(name + ";사전 예약 필수").provision("expguide", name)).isEqualTo(CONDITIONAL);
            assertThat(guide(name + " 전시 관람").provision("expguide", name)).isEqualTo(UNKNOWN);
        }
    }

    @Test
    void attendanceRequirementsNeedProofRegardlessOfNoticeOrder() {
        String title = "금속 활자";
        for (String condition : List.of("단체 전용", "개인만 참여", "만 16세 이상", "사전 예약 필수", "가을철에만 운영")) {
            for (String text : List.of(title + ";" + condition, condition + ";" + title)) {
                assertThat(guide(text).confirmsExperience(title, LocalDate.of(2031, 5, 1))).as(text).isFalse();
            }
        }
        assertThat(guide(title + ";직조 수업은 단체 전용").confirmsExperience(title)).isTrue();
    }

    @Test
    void confirmedGroupSizeCanResolveOnlyAnAttendanceRestriction() {
        var date = LocalDate.of(2032, 3, 15);
        var name = "수채 실습";
        var rule = name + ";회차당 3명 이상 6명 미만";
        assertThat(guide(rule).confirmsExperience(name, date)).isFalse();
        for (int n = 1; n <= 8; n++) {
            assertThat(guide(rule).confirmsExperience(name, date, n)).isEqualTo(n >= 3 && n < 6);
        }
        for (var limit : List.of("단체 전용", "회원만", "사전 예약 필수", "전관 임시 휴관", "수업 취소")) {
            assertThat(guide(rule + ";" + limit).confirmsExperience(name, date, 4)).as(limit).isFalse();
        }
        assertThat(guide(rule + ";예약 없이 참여 가능").confirmsExperience(name, date, 5)).isTrue();
        assertThat(guide(rule + ";예약 불필요;시설 운영 중단").confirmsExperience(name, date, 5)).isFalse();
    }

    @Test
    void releaseDoesNotEraseAnIndependentClosureOrCreateAnOffer() {
        String name = "가죽 공예";
        var date = LocalDate.of(2032, 7, 3);
        String notice = ";2032-07-02~2032-07-04 휴관;7월 5일 운영 재개";
        assertThat(guide(name + notice).confirmsExperience(name, date)).isFalse();
        assertThat(guide(name + notice).confirmsExperience(name, date.plusDays(2))).isTrue();
        assertThat(guide(notice).confirmsExperience(name, date.plusDays(2))).isFalse();
        assertThat(guide(name + ";별관만 휴강;전관 운영 중단").confirmsExperience(name, date)).isFalse();
    }

    @net.jqwik.api.Property(tries = 90, seed = "121801")
    void sessionCancellationIsLocalToOneStart(
            @net.jqwik.api.ForAll @net.jqwik.api.constraints.IntRange(min = 61, max = 1379) int minute) {
        var date = LocalDate.of(2031, 6, 3);
        String name = "문양 새기기";
        String closed = date + " " + java.time.LocalTime.of(minute / 60, minute % 60) + " 회차만 취소";
        for (String text : List.of(name + ";" + closed, closed + ";" + name)) {
            var facts = guide(text);
            assertThat(facts.confirmsExperience(name, date, 2, minute - 1)).isTrue();
            assertThat(facts.confirmsExperience(name, date, 2, minute)).isFalse();
            assertThat(facts.confirmsExperience(name, date, 2, minute + 1)).isTrue();
            assertThat(facts.confirmsExperience(name, date.plusDays(1), 2, minute)).isTrue();
        }
    }

    @Test
    void releaseRequiresTheSameSubjectAndCanNeverCreateAnOffer() {
        var date = LocalDate.of(2031, 6, 3);
        String name = "문양 새기기";
        String suspension = "2031-06-01 문양 새기기 중단";
        String restart = "2031-06-03 문양 새기기 운영 재개";
        for (String pair : List.of(suspension + ";" + restart, restart + ";" + suspension)) {
            assertThat(guide(name + ";" + pair).confirmsExperience(name, date.minusDays(1), 2, 850)).isFalse();
            assertThat(guide(name + ";" + pair).confirmsExperience(name, date, 2, 850)).isTrue();
            assertThat(guide(pair).confirmsExperience(name, date, 2, 850)).isFalse();
            assertThat(guide(name + ";" + pair + ";전관 휴관").confirmsExperience(name, date, 2, 850)).isFalse();
        }
        assertThat(guide(name + ";" + suspension + ";2031-06-03 다른 수업 운영 재개")
                .confirmsExperience(name, date, 2, 850)).isFalse();
    }

    @Test
    void groupSizeDoesNotReplaceProofOfEligibility() {
        var date = LocalDate.of(2031, 6, 3);
        String name = "활자 만들기";
        for (String notice : List.of("정원 두 명", "최대 2인", "2명 이하", "한 회당 두 명만 참가 가능")) {
            var facts = guide(name + ";" + notice);
            assertThat(facts.confirmsExperience(name, date, 2, 850)).as(notice).isTrue();
            assertThat(facts.confirmsExperience(name, date, 3, 850)).as(notice).isFalse();
        }
        var group = guide(name + ";4인 1조 필수");
        assertThat(group.confirmsExperience(name, date, 4, 850)).isTrue();
        assertThat(group.confirmsExperience(name, date, 5, 850)).isFalse();
        for (String restriction : List.of("공예 자격증 필수", "영유아 동반 가족만 이용 가능", "건물 전체 출입 금지")) {
            assertThat(guide(name + ";개인 및 단체 모두 참여 가능;" + restriction)
                    .confirmsExperience(name, date, 2, 850)).isFalse();
        }
    }

    @Test
    void flexibleVisitCanWaitForTheNextSessionButCannotBypassCapacityOrClosures() {
        LocalDate date = LocalDate.of(2030, 6, 12);
        String activity = "전통 제본";
        for (String notice : List.of("오전반 취소, 오후 전 회차 정상 운영", "오후반만 운영", "오후 전 회차 정상 운영; 오전반 취소")) {
            var offer = guide(activity + ";" + notice);
            assertThat(offer.firstSessionMinute(activity, date, 2)).isEqualTo(720);
            for (int minute : List.of(719, 720, 721)) {
                assertThat(offer.confirmsExperience(activity, date, 2, minute)).isEqualTo(minute >= 720);
            }
            for (String limit : List.of("전관 휴관", "정원 1명", "오후반 취소")) {
                assertThat(guide(activity + ";" + limit + ";" + notice).firstSessionMinute(activity, date, 2)).isNull();
            }
        }
        assertThat(guide(activity + ";2030-06-13 오전반 취소").firstSessionMinute(activity, date, 2)).isNull();
        assertThat(guide(activity + ";오후반 취소").firstSessionMinute(activity, date, 2)).isNull();
    }

    @Test
    void independentNoticeLists() {
        var day = LocalDate.of(2027, 4, 13);
        assertThat(guide("자개연마 체험; 매주 월요일과 화요일 휴관")
                .confirmsExperience("자개연마", day, 2, 840)).as("A1").isFalse();
        assertThat(guide("자개연마 체험; 매주 화요일과 월요일 휴관")
                .confirmsExperience("자개연마", day, 2, 840)).as("A2").isFalse();
        assertThat(guide("자개연마 체험; 매주 월요일과 수요일 휴관")
                .confirmsExperience("자개연마", day, 2, 840)).as("A3").isTrue();
        assertThat(guide("자개연마 체험; 매주 화요일 휴관")
                .confirmsExperience("자개연마", day, 2, 840)).as("A4").isFalse();
        assertThat(guide("자개연마 체험; 2027-04-13 10:00 회차 및 14:00 회차 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("B1").isFalse();
        assertThat(guide("자개연마 체험; 2027-04-13 14:00 회차 및 10:00 회차 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("B2").isFalse();
        assertThat(guide("자개연마 체험; 2027-04-13 10:00 회차 및 16:00 회차 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("B3").isTrue();
        assertThat(guide("자개연마 체험; 2027-04-13 14:00 회차 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("B4").isFalse();
        assertThat(guide("자개연마 체험; 오전반과 오후반 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("C1").isFalse();
        assertThat(guide("자개연마 체험; 오후반과 오전반 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("C2").isFalse();
        assertThat(guide("자개연마 체험; 오전반 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("C3").isTrue();
        assertThat(guide("자개연마 체험; 오후반 취소")
                .confirmsExperience("자개연마", day, 2, 840)).as("C4").isFalse();
        assertThat(guide("자개연마 체험; 2027-04-13 10:00 회차 및 14:00 회차만 운영")
                .confirmsExperience("자개연마", day, 2, 840)).as("D1").isTrue();
        assertThat(guide("자개연마 체험; 2027-04-13 14:00 회차 및 10:00 회차만 운영")
                .confirmsExperience("자개연마", day, 2, 840)).as("D2").isTrue();
        assertThat(guide("자개연마 체험; 2027-04-13 10:00 회차 및 16:00 회차만 운영")
                .confirmsExperience("자개연마", day, 2, 840)).as("D3").isFalse();
        assertThat(guide("자개연마 체험; 2027-04-13 10:00 회차만 운영")
                .confirmsExperience("자개연마", day, 2, 840)).as("D4").isFalse();
    }

    @Test
    void aQualificationStaysInForceInsideAnAllowedSession() {
        var date = LocalDate.of(2027, 4, 13);
        String notice = "은선 공예; 화요일 10:00 및 14:00 회차만 운영 ";
        var limited = guide(notice + "최대 2명");
        assertThat(limited.confirmsExperience("은선 공예", date, 2, 840)).isTrue();
        assertThat(limited.confirmsExperience("은선 공예", date, 3, 840)).isFalse();
        assertThat(limited.confirmsExperience("은선 공예", date, 2, 839)).isFalse();
        assertThat(guide(notice + "회원 전용").confirmsExperience("은선 공예", date, 2, 840)).isFalse();
        assertThat(guide("은선 공예; 목칠 교실 10:00, 14:00 회차 취소")
                .confirmsExperience("은선 공예", date, 2, 840)).isTrue();
    }

    @Test
    void differentDatesDoNotShareClocksAcrossAList() {
        var tuesday = LocalDate.of(2027, 4, 13);
        for (String text : List.of("월요일 14:00 회차 및 화요일 10:00 회차 취소",
                "2027-04-13 10:00 회차, 2027-04-12 14:00 회차 취소")) {
            var venue = guide("은선 공예; " + text);
            assertThat(venue.confirmsExperience("은선 공예", tuesday, 2, 840)).isTrue();
            assertThat(venue.confirmsExperience("은선 공예", tuesday, 2, 600)).isFalse();
            assertThat(venue.confirmsExperience("은선 공예", tuesday.minusDays(1), 2, 840)).isFalse();
        }
    }

    @Test
    void sessionWindowsContainExactlyTheLegalStarts() {
        var day = LocalDate.of(2027, 4, 13);
        var facts = guide("은선 공예; 10:00 및 14:00 회차만 운영; 오전반 취소");
        assertThat(facts.sessionWindows("은선 공예", day, 2))
                .containsExactly(new PlaceAttributes.SessionWindow(840, 840));
        var cancelled = guide("은선 공예; 09:30 및 14:00 회차 취소");
        assertThat(cancelled.sessionWindows("은선 공예", day, 2)).containsExactly(
                new PlaceAttributes.SessionWindow(0, 569), new PlaceAttributes.SessionWindow(571, 839),
                new PlaceAttributes.SessionWindow(841, 1439));
    }

    @net.jqwik.api.Property(tries = 192, seed = "121804")
    void noticeListsAreSetsWithinOnePredicate(
            @net.jqwik.api.ForAll @net.jqwik.api.constraints.IntRange(min = 0, max = 6) int offset,
            @net.jqwik.api.ForAll @net.jqwik.api.constraints.IntRange(min = 8, max = 18) int hour,
            @net.jqwik.api.ForAll @net.jqwik.api.constraints.IntRange(min = -1, max = 1) int delta) {
        LocalDate day = LocalDate.of(2030, 1, 7).plusDays(offset);
        int start = hour * 60 + delta;
        String item = "은선 공예";
        for (String join : List.of(" 및 ", ", ", "·")) {
            for (String list : List.of("월요일" + join + "수요일", "수요일" + join + "월요일" + join + "수요일")) {
                boolean offered = offset != 0 && offset != 2;
                assertThat(guide(item + ";" + list + " 휴관").confirmsExperience(item, day, 2, start)).isEqualTo(offered);
            }
            for (String list : List.of("09:00 회차" + join + "15:00 회차", "15:00" + join + "09:00" + join + "15:00 회차")) {
                boolean inside = start == 540 || start == 900;
                String dated = item + ";" + day + " " + list;
                assertThat(guide(dated + " 취소").confirmsExperience(item, day, 2, start)).isEqualTo(!inside);
                assertThat(guide(dated + "만 운영").confirmsExperience(item, day, 2, start)).isEqualTo(inside);
                assertThat(guide(dated + "만 운영").confirmsExperience(item, day.plusDays(1), 2, start)).isTrue();
            }
        }
    }

}
