package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import com.shg.trip.shgtrip.domain.tripchat.model.ChatState;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftEvent;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import com.shg.trip.shgtrip.domain.tripchat.model.PendingTurn;
import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class ChangeEvidenceTest {
    private final AtomicLong seq = new AtomicLong();
    private final List<DraftEvent> events = new ArrayList<>();

    private Draft turn(String answer, String field, String op, String value, String quote) {
        var update = new Interpretation.Update(field, op, value, "known", "user", quote, null, null);
        var parsed = new Interpretation(List.of(update), null, null, "answer", null);
        events.addAll(UpdateSanitizer.toEvents(parsed, Slot.EXTRAS, answer, seq::incrementAndGet, DraftFolder.fold(events)));
        return DraftFolder.fold(events);
    }

    @Test
    void requiredEntryKeepsItsScopeWhenOnlyTheNameIsQuoted() {
        String name = "해솔전시관";
        String answer = "둘째 날 11:27에 해솔전시관에 반드시 입장하고 정확히 48분 동안 관람해 주세요.";
        var draft = turn(answer, "must_visit", "add", name, name);
        assertThat(draft.items(DraftField.MUST_VISIT)).singleElement().satisfies(item ->
                assertThat(item.requiredVisit()).contains("둘째 날", "11:27", "정확히 48분"));
    }

    @Test
    void entryNounsAndNegatedActionsAreNotRequiredVisits() {
        String name = "해솔전시관";
        for (String command : List.of("입장료를 확인해 주세요", "입장권을 문의해 주세요", "입장하지 마세요",
                "입장할 필요 없어요", "입장하지 않아도 됩니다")) {
            var item = turn(name + "에 꼭 " + command, "must_visit", "add", name, name);
            assertThat(item.items(DraftField.MUST_VISIT)).as(command).isEmpty();
        }
    }

    @Test
    void rejectingOneEntryDoesNotOverrideAnotherVisitOrALaterConfirmation() {
        String name = "해솔전시관";
        String answer = "해솔전시관에 입장하지 마세요. 별빛기록원에 꼭 입장해 주세요.";
        turn(answer, "must_visit", "add", name, name);
        var draft = turn(answer, "must_visit", "add", "별빛기록원", "별빛기록원");
        assertThat(draft.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text).containsExactly("별빛기록원");
        var added = turn("해솔전시관에 꼭 방문해 주세요.", "must_visit", "add", name, name);
        assertThat(added.items(DraftField.MUST_VISIT)).hasSize(2);
    }

    @Test
    void movedVisitKeepsDurationAndExitEvenWhenInterpreterOmitsTheUpdate() {
        String name = "새온미술관";
        turn("택시", "transport", "set", "taxi", "택시");
        turn("첫날 새온미술관에 꼭 방문하고 2시간 관람해 주세요.", "must_visit", "add", name, name);
        turn("둘째 날로 변경해 주세요", "must_visit", "add", name, "둘째 날");
        events.addAll(UpdateSanitizer.toEvents(new Interpretation(List.of(), null, null, "answer", null),
                Slot.EXTRAS, "오후 4시까지 퇴장해 주세요.", seq::incrementAndGet, DraftFolder.fold(events)));
        String answer = "택시만 취소하고 새온미술관은 유지해 주세요.";
        turn(answer, "must_visit", "remove", name, "택시만 취소");
        var kept = turn(answer, "transport", "clear", null, "택시만 취소");
        var saved = SavedConsultation.from(kept, new ChatState());
        var restored = DraftFolder.fold(saved.resume().getEvents());
        assertThat(restored.value(DraftField.TRANSPORT)).isNull();
        assertThat(restored.items(DraftField.MUST_VISIT)).singleElement().satisfies(i ->
                assertThat(i.requiredVisit()).contains("둘째 날", "2시간 관람", "오후 4시까지 퇴장")
                        .doesNotContain("첫날", "택시"));
    }

    @Test
    void unrelatedOrAmbiguousCommandsCannotRetargetAnExistingVisit() {
        String name = "소리전시관";
        turn("첫날 10:25에 소리전시관에 꼭 방문하고 정확히 65분 동안 관람해 주세요.", "must_visit", "add", name, name);
        for (String answer : List.of("출발편은 08:30으로 변경해 주세요", "오후 3시까지 퇴장해야 하나요?",
                "거기는 09:20으로 변경하지 마세요", "가능하면 15:00까지 퇴장해 주세요")) {
            int before = events.size();
            turn(answer, "must_visit", "add", name, answer);
            assertThat(events).as(answer).hasSize(before);
        }
        String finish = "15:45까지 퇴장해 주세요";
        turn(finish, "must_visit", "add", name, "15:45");
        String earlier = "14:35까지 퇴장해 주세요";
        var updated = turn(earlier, "must_visit", "add", name, earlier);
        assertThat(updated.items(DraftField.MUST_VISIT).getFirst().requiredVisit())
                .contains("10:25", "정확히 65분", "14:35").doesNotContain("15:45");
        var two = turn("셋째 날 비단공방에 꼭 방문해 주세요.", "must_visit", "add", "비단공방", "비단공방");
        assertThat(turn(finish, "must_visit", "add", name, finish)).isEqualTo(two);
    }

    @Test
    void correctionsOverridePartialQuotesAndSurviveResume() {
        String name = "달빛정원";
        String ask = "첫날 09:27에 달빛정원에 꼭 방문하고 10:22까지 퇴장해 주세요.";
        turn(ask, "must_visit", "add", name, name);
        turn("둘째 날 유리관에 꼭 방문해 주세요.", "must_visit", "add", "유리관", "유리관");
        String cancel = name + " 방문을 취소합니다";
        var kept = turn(cancel + ". 방금 한 말은 취소할게요. 예정대로 갑니다.", "must_visit", "remove", name, cancel);
        var resumed = SavedConsultation.from(kept, new ChatState()).resume();
        events.clear();
        events.addAll(resumed.getEvents());
        var moved = turn("달빛정원은 그대로 두고 이동만 취소해요", "must_visit", "remove", name, name);
        assertThat(moved.items(DraftField.MUST_VISIT)).hasSize(2);
        assertThat(moved.items(DraftField.MUST_VISIT).getFirst().requiredText()).contains("09:27", "10:22");
        var removed = turn(cancel + ". 유리관은 그대로 갈게요.", "must_visit", "remove", name, cancel);
        assertThat(removed.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text).containsExactly("유리관");
        var added = turn("둘째 날 달빛정원에 꼭 방문해 주세요.", "must_visit", "add", name, name);
        assertThat(added.items(DraftField.MUST_VISIT).getLast().requiredText()).contains("둘째 날").doesNotContain("09:27");
    }

    @Test
    void changeMustSupportTheDirectionAndYearOfTheNewValue() {
        turn("부산", "destination", "set", "부산", "부산");
        String change = "도시는 여수 대신 강릉으로 바꿔 주세요";
        assertThat(turn(change, "destination", "set", "여수", "여수").value(DraftField.DESTINATION)).isEqualTo("부산");
        assertThat(turn(change, "destination", "set", "강릉", change).value(DraftField.DESTINATION)).isEqualTo("강릉");
        String start = "출발일은 2030년 6월 5일로 바꿔 주세요";
        assertThat(turn(start, "start_date", "set", "2031-06-05", "6월 5일").value(DraftField.START_DATE)).isNull();
        var draft = turn(start, "start_date", "set", "2030-06-05", start);
        var today = LocalDate.of(2029, 1, 1);
        assertThat(SummaryBuilder.value(Slot.DATES, draft, today)).contains("2030년", "종료일 미정");
        var blocker = TripRequestMapper.dateBlocker(draft, LocalDate.of(2030, 6, 5), null, today);
        assertThat(blocker.examples()).isEmpty();
        assertThat(turn(start, "end_date", "set", "2030-06-05", start).value(DraftField.END_DATE)).isNull();
    }

    @Test
    void rangesKeepTheYearAndTheDirectionAndChangesCanBeRetracted() {
        String date = "2030년 12월 30일부터 1월 2일까지";
        assertThat(turn(date, "start_date", "set", "2031-01-02", date).value(DraftField.START_DATE)).isNull();
        assertThat(turn(date, "end_date", "set", "2030-01-02", date).value(DraftField.END_DATE)).isNull();
        assertThat(turn(date, "end_date", "set", "2031-01-02", date).value(DraftField.END_DATE)).isEqualTo("2031-01-02");
        assertThat(turn("8월 15일부터 19일", "start_date", "set", "2031-08-19", "19일")
                .value(DraftField.START_DATE)).isNull();
        turn("전주", "destination", "set", "전주", "전주");
        String correction = "여행지는 창원으로 바꿔 주세요. 아니요, 그대로 갈게요.";
        assertThat(turn(correction, "destination", "set", "창원", "창원").value(DraftField.DESTINATION)).isEqualTo("전주");
    }

    @Test
    void timedOutAttemptCannotCompleteARetryWithTheSameId() {
        var first = new PendingTurn("turn", "정원", OffsetDateTime.parse("2030-01-01T03:00:00Z"));
        var retry = new PendingTurn(first.clientTurnId(), first.text(), first.startedAt().plusMinutes(15));
        assertThat(TripChatService.sameAttempt(retry, first)).isFalse();
        assertThat(TripChatService.sameAttempt(retry, retry)).isTrue();
    }

    @Test
    void opposingChangesMustHaveBothAMatchingSubjectAndTheRightDirection() {
        var name = "해맞이자료관";
        turn("첫날 12:15에 해맞이자료관에 꼭 방문해 주세요", "must_visit", "add", name, name);
        turn("시민홀에 꼭 방문해 주세요", "must_visit", "add", "시민홀", "시민홀");
        var unchanged = turn("해맞이자료관을 빼고 싶지 않아요", "must_visit", "remove", name, name);
        assertThat(unchanged.items(DraftField.MUST_VISIT)).hasSize(2);
        String answer = "해맞이자료관은 13:52로 변경하고 시민홀은 취소해요";
        var edited = turn(answer, "must_visit", "remove", "시민홀", answer);
        assertThat(edited.items(DraftField.MUST_VISIT)).singleElement().satisfies(item -> {
            assertThat(item.text()).isEqualTo(name);
            assertThat(item.raw()).contains("첫날", "13:52").doesNotContain("12:15");
        });
        var replayed = turn(answer, "must_visit", "remove", "시민홀", answer);
        assertThat(replayed.items(DraftField.MUST_VISIT)).extracting(Draft.Item::raw)
                .containsExactly(edited.items(DraftField.MUST_VISIT).getFirst().raw());
    }

    @Test
    void quotingOnlyTheNameDoesNotMakeAConditionalVisitMandatory() {
        String subject = "바람자료관";
        var draft = turn("기회가 되면 바람자료관에 꼭 방문할게요", "must_visit", "add", subject, subject);
        assertThat(draft.items(DraftField.MUST_VISIT)).isEmpty();
        assertThat(draft.items(DraftField.PRIORITIES)).extracting(Draft.Item::raw)
                .containsExactly("기회가 되면 바람자료관에 꼭 방문할게요");
    }

    @Test
    void aNewRequestAfterRemovalUsesTheNewEvidenceEvenWhenTheNameComesFirst() {
        var name = "서쪽자료관";
        turn("첫날 12:30에 서쪽자료관에 꼭 방문해 주세요", "must_visit", "add", name, name);
        turn("서쪽자료관은 취소해요", "must_visit", "remove", name, name);
        String text = "서쪽자료관은 셋째 날 13:35에 꼭 방문할게요";
        var next = turn(text, "must_visit", "add", name, name);
        assertThat(next.items(DraftField.MUST_VISIT)).singleElement().satisfies(item -> {
            assertThat(item.text()).isEqualTo(name);
            assertThat(item.raw()).isEqualTo(text);
        });
    }

    @Test
    void omissionOrPartialModelOutputCannotSplitAConfirmedReplacement() {
        String old = "바다공방", next = "새별전시실";
        String replace = old + "은 빼고 " + next + "만 꼭 가자";
        var remove = new Interpretation.Update("must_visit", "remove", old, "known", "user", old, null, null);
        var add = new Interpretation.Update("must_visit", "add", next, "known", "user", next, null, null);
        turn("첫날 10:00에 바다공방 꼭 방문", "must_visit", "add", old, old);
        var before = DraftFolder.fold(events);
        for (var updates : List.of(List.of(remove, add), List.of(add, remove), List.of(remove),
                List.of(add), List.<Interpretation.Update>of())) {
            var parsed = new Interpretation(updates, null, null, "answer", null);
            var copy = new ArrayList<>(events);
            copy.addAll(UpdateSanitizer.toEvents(parsed, Slot.EXTRAS, replace, seq::incrementAndGet, before));
            assertThat(DraftFolder.fold(copy).items(DraftField.MUST_VISIT)).extracting(Draft.Item::text)
                    .containsExactly(next);
            assertThat(before.items(DraftField.MUST_VISIT).getFirst().requiredVisit()).contains("10:00");
        }
    }

    @Test
    void aSingleCorrectionPreservesTheOtherCoordinateAndCannotCancelAnUnrelatedVisit() {
        String name = "바다공방";
        turn("첫날 10:00에 바다공방 꼭 방문", "must_visit", "add", name, name);
        var changed = turn("거기 입장 시간만 오후 네 시로 바꿔 줘", "must_visit", "add", name, "거기");
        assertThat(changed.items(DraftField.MUST_VISIT).getFirst().requiredVisit()).contains("첫날", "오후4시");
        var moved = turn("날짜만 둘째 날로 옮겨 줘", "must_visit", "add", name, "날짜만");
        assertThat(moved.items(DraftField.MUST_VISIT).getFirst().requiredVisit()).contains("둘째 날", "오후4시");
        assertThat(turn("첫날 16시 바다공방 방문은 취소해", "must_visit", "remove", name, name)
                .items(DraftField.MUST_VISIT)).hasSize(1);
        assertThat(turn("둘째 날 16시 바다공방 방문은 취소해", "must_visit", "remove", name, name)
                .items(DraftField.MUST_VISIT)).isEmpty();
    }

    @Test
    void unresolvedReplacementKeepsOriginalAndRequiresConfirmation() {
        String old = "나비전시실";
        turn("나비전시실은 꼭 방문해", "must_visit", "add", old, old);
        var result = turn("나비전시실은 빼고 다른 곳만 꼭 가자", "must_visit", "remove", old, old);
        assertThat(result.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text).containsExactly(old);
        assertThat(result.outcomes().get(Slot.ANCHORS)).isEqualTo(
                com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus.NEEDS_VISIT_TARGET);
    }

    @Test
    void additionalVisitKeepsItsTimeWithoutInventingAnotherPlaceFromTheContext() {
        var name = "푸른시장";
        var draft = turn("둘째 날 15:40에 푸른시장도 꼭 들러 줘", "must_visit", "add", name, name);
        assertThat(draft.items(DraftField.MUST_VISIT)).singleElement().satisfies(v -> {
            assertThat(v.text()).isEqualTo(name);
            assertThat(v.requiredVisit()).contains("둘째 날", "15:40");
        });
        assertThat(draft.items(DraftField.PRIORITIES)).isEmpty();
    }

    @Test
    void aQuoteCoveringTheWholeListDoesNotProveThatEveryPlaceWasExtracted() {
        for (String list : List.of("푸른정원과 해솔전시실", "해솔전시실 및 푸른정원", "푸른정원, 해솔전시실")) {
            for (String value : List.of("푸른정원", "해솔전시실", list)) {
                events.clear();
                turn("첫날 14:00에 나무공방 꼭 방문", "must_visit", "add", "나무공방", "나무공방");
                String text = list + "을 꼭 추가해 줘";
                var d = turn(text, "must_visit", "add", value, text);
                assertThat(d.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text)
                        .containsExactlyInAnyOrder("푸른정원", "해솔전시실", "나무공방");
                assertThat(d.items(DraftField.MUST_VISIT).getFirst().requiredVisit()).contains("14:00");
            }
        }
    }

    @Test
    void aTentativeVisitSurvivesAsAPreferenceWithoutPromotingAnInformationRequest() {
        String text = "단풍전시관에 가는 건 어때? 날씨 보고 정할래";
        var d = turn(text, "must_visit", "add", "단풍전시관", text);
        assertThat(d.items(DraftField.MUST_VISIT)).isEmpty();
        assertThat(d.items(DraftField.PRIORITIES)).extracting(Draft.Item::text).containsExactly("단풍전시관");
        assertThat(d.items(DraftField.PRIORITIES).getFirst().raw()).isEqualTo(text);
        var next = turn("푸른정원 입장료는 얼마인가요?", "must_visit", "add", "푸른정원", "푸른정원");
        assertThat(next.items(DraftField.MUST_VISIT)).isEmpty();
        assertThat(next.items(DraftField.PRIORITIES)).extracting(Draft.Item::text).containsExactly("단풍전시관");
    }

    @Test
    void removalNeedsAnUnambiguousTargetAndARepeatedTimeMustAgree() {
        turn("첫날 14:00에 나무공방 꼭 방문", "must_visit", "add", "나무공방", "나무공방");
        var two = turn("해솔정원 필수", "must_visit", "add", "해솔정원", "해솔정원 필수");
        assertThat(two.items(DraftField.MUST_VISIT)).hasSize(2);
        assertThat(new ChangeEvidence("거기를 빼 줘").ambiguousVisitRemoval(two)).isTrue();
        assertThat(new ChangeEvidence("그곳은 유지해 줘").ambiguousVisitRemoval(two)).isFalse();
        var one = turn("해솔정원만 빼 줘", "must_visit", "remove", "해솔정원", "해솔정원만 빼 줘");
        assertThat(one.items(DraftField.MUST_VISIT)).hasSize(1);
        assertThat(new ChangeEvidence("거기를 빼 줘").ambiguousVisitRemoval(one)).isFalse();
        var day = LocalDate.of(2030, 1, 7);
        String known = one.items(DraftField.MUST_VISIT).getFirst().requiredVisit();
        assertThat(ExplicitWishScope.sameFixedVisit(known, "나무공방은 첫날 14시 필수야", day, 2)).isTrue();
        for (String other : List.of("첫날 13:59", "첫날 14:01", "둘째 날 14시", "첫날 14시까지 퇴장")) {
            assertThat(ExplicitWishScope.sameFixedVisit(known, "나무공방은 " + other, day, 2)).isFalse();
        }
    }

    @Test
    void singleTargetRecoveryCannotDuplicateOrSubstituteAnExplicitProposal() {
        turn("산들공원 필수", "must_visit", "add", "산들공원", "산들공원");
        turn("산들공원은 제외해 줘", "must_visit", "remove", "산들공원", "산들공원");
        String again = "다시 산들공원을 꼭 넣어 줘";
        var restored = turn(again, "must_visit", "add", "산들공원", again);
        assertThat(restored.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text).containsExactly("산들공원");
        String unrelated = "다솔정자에 꼭 가요";
        var d = turn(unrelated, "must_visit", "add", "샘터", unrelated);
        assertThat(d.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text).containsExactly("산들공원");
        assertThat(d.items(DraftField.PRIORITIES)).extracting(Draft.Item::raw).contains(unrelated);
        String add = "해솔전시실은 꼭 추가해 줘";
        var next = turn(add, "must_visit", "remove", "산들공원", add);
        assertThat(next.items(DraftField.MUST_VISIT)).extracting(Draft.Item::text)
                .containsExactlyInAnyOrder("산들공원", "해솔전시실");
    }
}
