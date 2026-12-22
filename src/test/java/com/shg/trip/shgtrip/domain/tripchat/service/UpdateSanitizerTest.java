package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.tripchat.model.DraftEvent;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.EventOp;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldSource;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class UpdateSanitizerTest {

    private static Interpretation.Update u(String field, String op, String value, String source, String raw) {
        return new Interpretation.Update(field, op, value, "known", source, raw, "", "");
    }

    private static List<DraftEvent> run(String answer, String outcome, Interpretation.Update... updates) {
        Interpretation it = new Interpretation(List.of(updates), outcome, null, "answer", null);
        AtomicLong seq = new AtomicLong();
        return UpdateSanitizer.toEvents(it, Slot.CITY, answer, seq::incrementAndGet);
    }

    @Test
    void 취소된_출발편은_이전_시각을_지운다() {
        var update = new Interpretation.Update("DEPARTURE_TIME", "clear", "", "none", "user",
                "귀국편을 취소했어요", "", "");
        assertThat(run(update.raw(), "answered", update))
                .anyMatch(e -> e.field() == DraftField.DEPARTURE_TIME && e.op() == EventOp.CLEAR);
    }

    @Test
    @DisplayName("원문 조각이 답에 없으면 사용자 발언이 아니라 추론으로 낮춘다")
    void downgradesUnsupportedUserSource() {
        List<DraftEvent> events = run("부산 가고 싶어",
                "answered",
                u("DESTINATION", "set", "부산", "user", "부산"),
                u("PACE", "set", "relaxed", "user", "느긋하게"));

        assertThat(events.get(0).source()).isEqualTo(FieldSource.USER);
        assertThat(events.get(1).source()).isEqualTo(FieldSource.INFERRED);
        assertThat(events.get(1).raw()).isNull();
    }

    @Test
    @DisplayName("지역별 이동·숙박은 '지역|값' 형식만 받고 값이 어휘·범위를 벗어난 쌍은 버린다")
    void layoutPairsAreValidated() {
        String answer = "삿포로 2박 하고 후라노는 렌터카";
        List<DraftEvent> events = run(answer, "answered",
                u("STAYS", "set", " 삿포로 | 2 ,후라노|40, 오타루", "user", "삿포로 2박"),
                u("AREA_TRANSPORT", "add", "후라노|car", "user", "후라노는 렌터카"),
                u("AREA_TRANSPORT", "add", "후라노|helicopter", "user", "후라노는 렌터카"),
                u("AREA_TRANSPORT", "add", "렌터카", "user", "렌터카"),
                u("VISIT_AREAS", "add", "후라노", "user", "후라노"));

        assertThat(events).extracting(DraftEvent::field, DraftEvent::value).containsExactly(
                org.assertj.core.groups.Tuple.tuple(DraftField.STAYS, "삿포로|2"),
                org.assertj.core.groups.Tuple.tuple(DraftField.AREA_TRANSPORT, "후라노|car"),
                org.assertj.core.groups.Tuple.tuple(DraftField.VISIT_AREAS, "후라노"));
    }

    @Test
    @DisplayName("원문 비교는 띄어쓰기·문장부호를 무시한다")
    void evidenceIgnoresSpacing() {
        List<DraftEvent> events = run("블루라인 파크 가고 싶어!", "answered",
                u("MUST_VISIT", "add", "블루라인파크", "user", "블루라인파크 가고 싶어"));

        assertThat(events.get(0).source()).isEqualTo(FieldSource.USER);
    }

    @Test
    @DisplayName("테마·카테고리는 분류어라 늘 추론이다")
    void themesAlwaysInferred() {
        List<DraftEvent> events = run("바다 보고 싶어", "answered", u("THEMES", "add", "ocean", "user", "바다"));

        assertThat(events.get(0).source()).isEqualTo(FieldSource.INFERRED);
    }

    @Test
    @DisplayName("한적한 곳 취향은 테마로 받고, 성향으로 쓰지 않는 landmark는 버린다")
    void quietThemeOnly() {
        List<DraftEvent> events = run("사람 많은 데는 싫어요", "answered", u("THEMES", "add", "quiet", "inferred", ""),
                u("THEMES", "add", "landmark", "inferred", ""));

        assertThat(events).extracting(DraftEvent::value).containsExactly("quiet");
    }

    @Test
    @DisplayName("허용되지 않은 값·형식이 틀린 값은 버린다")
    void dropsInvalidValues() {
        List<DraftEvent> events = run("x", "answered",
                u("THEMES", "add", "spa_meditation", "inferred", ""),
                u("START_DATE", "set", "11월 20일", "user", "x"),
                u("UNKNOWN_FIELD", "set", "a", "user", "x"),
                u("DESTINATION", "add", "부산", "user", "x"),
                u("PARTY_SIZE", "set", "40", "user", "x"));

        assertThat(events).isEmpty();
    }

    @Test
    @DisplayName("시각·예산 형식을 맞춘다")
    void normalizesTimeAndBudget() {
        List<DraftEvent> events = run("9:30 도착, 50만원", "answered",
                u("ARRIVAL_TIME", "set", "9:30", "user", "9:30 도착"),
                u("BUDGET", "set", "500,000", "user", "50만원"));

        assertThat(events).extracting(DraftEvent::value).containsExactly("09:30", "500000");
    }

    @Test
    void changesBudgetPolicyOnlyWithExplicitEvidence() {
        assertThat(run("둘이 쓰는 예산은 30만원을 넘기면 안 돼요", "answered",
                u("BUDGET_POLICY", "set", "cap", "user", "30만원을 넘기면 안 돼요")))
                .extracting(DraftEvent::value).containsExactly("cap");
        assertThat(run("30만원 안팎을 생각해요", "answered",
                u("BUDGET_POLICY", "set", "target", "user", "30만원 안팎")))
                .extracting(DraftEvent::value).containsExactly("target");
        assertThat(run("30만원", "answered",
                u("BUDGET_POLICY", "set", "cap", "user", "30만원"),
                u("BUDGET_POLICY", "clear", null, "user", "30만원"))).isEmpty();
        assertThat(run("30만원 상한일까요?", "answered",
                u("BUDGET_POLICY", "set", "cap", "tentative", "30만원 상한"))).isEmpty();
        assertThat(run("가능하면 30만원 이내요", "answered",
                u("BUDGET_POLICY", "set", "cap", "user", "가능하면 30만원 이내"),
                u("BUDGET_POLICY", "set", "target", "user", "가능하면 30만원 이내")))
                .extracting(DraftEvent::value).containsExactly("target");
    }

    @Test
    @DisplayName("미정·맡김 답은 항목 상태 이벤트가 된다")
    void outcomeBecomesSlotEvent() {
        List<DraftEvent> events = run("아직 몰라", "undecided");

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.field()).isNull();
            assertThat(e.slot()).isEqualTo(Slot.CITY);
            assertThat(e.status()).isEqualTo(FieldStatus.UNDECIDED);
        });
    }

    @Test
    @DisplayName("작년·한 달 살기처럼 범위를 벗어난 표현이면 모델 날짜를 버린다")
    void dropsDatesForOutOfRangeExpressions() {
        List<DraftEvent> events = run("작년 1월처럼 가고 싶어", "answered",
                u("START_DATE", "set", "2027-01-10", "user", "작년 1월"),
                u("DESTINATION", "set", "부산", "inferred", ""));

        assertThat(events).extracting(DraftEvent::field).containsExactly(DraftField.DESTINATION);
    }

    @Test
    @DisplayName("모델 추론으로는 값을 지우지 못한다")
    void inferredClearIsDropped() {
        List<DraftEvent> events = run("부산 말고", "answered",
                u("LODGING", "clear", "", "inferred", ""),
                u("DESTINATION", "clear", "", "user", "부산 말고"));

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.field()).isEqualTo(DraftField.DESTINATION);
            assertThat(e.op()).isEqualTo(com.shg.trip.shgtrip.domain.tripchat.model.EventOp.CLEAR);
        });
    }

    @Test
    void rejectsAnUnrelatedOrUnquotedRemoval() {
        String answer = "이번엔 사람 없는 데서 쉬고 싶어요";
        assertThat(run(answer, "answered",
                u("PRIORITIES", "remove", "사람 많은 핫플 가기", "user", "사람 많은 핫플 좋아해요"),
                u("PRIORITIES", "remove", "성수 둘러보기", "user", answer))).isEmpty();

        String withdrawal = "성수 둘러보기는 이번 일정에서 빼 주세요";
        assertThat(run(withdrawal, "answered",
                u("PRIORITIES", "remove", "성수 둘러보기", "user", "성수 둘러보기")))
                .singleElement().satisfies(e -> {
                    assertThat(e.op()).isEqualTo(EventOp.REMOVE);
                    assertThat(e.raw()).isEqualTo(withdrawal);
                });
    }

    @Test
    @DisplayName("범위를 벗어난 표현과 무관한 날짜는 남긴다")
    void outOfRangeKeepsUnrelatedDates() {
        List<DraftEvent> events = run("작년엔 1월에 갔고 이번엔 11월 20일부터", "answered",
                u("START_DATE", "set", "2026-11-20", "user", "11월 20일부터"),
                u("END_DATE", "set", "2027-01-05", "user", "작년엔 1월"));

        assertThat(events).extracting(DraftEvent::field).containsExactly(DraftField.START_DATE);
    }

    @Test
    @DisplayName("목록 항목에 set으로 온 미정·맡김도 항목 상태로 받는다")
    void listFieldOutcomeIgnoresOp() {
        Interpretation.Update delegated = new Interpretation.Update("PRIORITIES", "set", "", "delegated", "user",
                "맡길게", "", "");
        List<DraftEvent> events = run("맡길게", "answered", delegated);

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.field()).isNull();
            assertThat(e.slot()).isEqualTo(Slot.MOOD);
            assertThat(e.status()).isEqualTo(FieldStatus.DELEGATED);
        });
    }

    @Test
    @DisplayName("목록 항목을 set으로 보내면 값을 받지 않는다")
    void listFieldRejectsSet() {
        assertThat(run("흑돼지 먹고 싶어", "answered", u("PRIORITIES", "set", "흑돼지 먹기", "user", "흑돼지 먹고 싶어")))
                .isEmpty();
    }


    @Test
    void shortModelEvidenceCannotDiscardTheScopeOfTheAnswer() {
        var answer = "시립미술관은 꼭 방문할래요. 가능하면 수변공원도 들러 주세요. 예를 들어 산책로 같은 곳이요.";
        var events = run(answer, "answered",
                u("MUST_VISIT", "add", "시립미술관", "user", "시립미술관"),
                u("MUST_VISIT", "add", "수변공원", "user", "수변공원"),
                u("MUST_VISIT", "add", "산책로", "user", "산책로"));
        assertThat(events).filteredOn(e -> e.field() == DraftField.MUST_VISIT)
                .extracting(DraftEvent::value).containsExactly("시립미술관");
        assertThat(events).filteredOn(e -> e.field() == DraftField.PRIORITIES)
                .extracting(DraftEvent::value).containsExactly("수변공원");
    }

    @Test
    void submittedAnswersAreClassifiedByWording() {
        var market = u("MUST_VISIT", "add", "중앙시장", "user", "중앙시장");
        assertThat(run("강릉 안목해변 쪽에서 커피 마시고 돌아오는 길에 중앙시장도 들르려고요.", "answered", market))
                .extracting(DraftEvent::field).contains(DraftField.PRIORITIES).doesNotContain(DraftField.MUST_VISIT);
        assertThat(run("강릉 안목해변 쪽에서 커피 마시고 돌아오는 길에 중앙시장도 꼭 들르려고요.", "answered", market))
                .extracting(DraftEvent::field).containsExactly(DraftField.MUST_VISIT);
        assertThat(run("첫날 중앙시장도 꼭 넣어줘", "answered", market))
                .extracting(DraftEvent::field).contains(DraftField.MUST_VISIT);
    }

    @Test
    void keepsTheScopeOfEachClauseWithoutInventingEvidence() {
        var events = run("예를 들어, 별관 같은 곳. 정원은 반드시 가고, 가능하면, 미술관도 들러 주세요.", "answered",
                u("MUST_VISIT", "add", "별관", "user", "별관"),
                u("MUST_VISIT", "add", "정원", "user", "정원"),
                u("MUST_VISIT", "add", "미술관", "user", "미술관"),
                u("PRIORITIES", "add", "미술관 기획전", "user", "기획전"));
        assertThat(events).extracting(DraftEvent::value).containsExactly("정원", "미술관", "미술관 기획전");
        assertThat(events.get(0).field()).isEqualTo(DraftField.MUST_VISIT);
        assertThat(events.get(1).field()).isEqualTo(DraftField.PRIORITIES);
        assertThat(events.get(2).source()).isEqualTo(FieldSource.INFERRED);
    }

    @Test
    void quoteOfOnlyTheMenuRetainsTheMealButNotUnrelatedText() {
        String answer = "첫날 점심에 카레를 꼭 넣어 주세요. 오후에는 공원에 가요.";
        var events = run(answer, "answered", u("FOOD_LIKES", "add", "카레", "user", "카레"));
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.raw()).isEqualTo("첫날 점심에 카레를 꼭 넣어 주세요");
            assertThat(e.field()).isEqualTo(DraftField.FOOD_LIKES);
        });
        var inferred = run(answer, "answered", u("FOOD_LIKES", "add", "카레", "inferred", "카레"));
        assertThat(inferred).filteredOn(e -> e.field() == DraftField.FOOD_LIKES).singleElement().satisfies(e -> {
            assertThat(e.source()).isEqualTo(FieldSource.INFERRED);
            assertThat(e.raw()).isNull();
        });
        assertThat(inferred).filteredOn(e -> e.field() == DraftField.PRIORITIES).singleElement()
                .satisfies(e -> assertThat(e.raw()).isEqualTo("첫날 점심에 카레를 꼭 넣어 주세요"));
        assertThat(run("가능하면 카레를 넣어 주세요", "answered", u("FOOD_LIKES", "add", "카레", "inferred", "카레")))
                .singleElement().satisfies(e -> assertThat(e.raw()).isNull());
    }

    @Test
    void aChangeMustReferToTheSameClauseAndTheWholeValue() {
        var seq = new AtomicLong();
        for (var pair : List.of(
                List.of("DESTINATION", "마을A", "마을B", "마을B 근처 카페, 예약만 바꿔 줘", "마을B로 변경"),
                List.of("START_DATE", "2027-03-03", "2027-01-20", "11월 20일로 수정", "2027-01-20로 수정"),
                List.of("BUDGET", "220000", "30000", "3만 5천원으로 변경", "3만원으로 변경"))) {
            var field = DraftField.valueOf(pair.get(0));
            var prior = DraftFolder.fold(List.of(new DraftEvent(seq.incrementAndGet(), field.slot(), field,
                    EventOp.SET, pair.get(1), FieldStatus.KNOWN, FieldSource.USER, pair.get(1), null, null)));
            for (String answer : pair.subList(3, 5)) {
                var update = u(field.name(), "set", pair.get(2), "user", answer);
                var parsed = new Interpretation(List.of(update), null, null, "answer", null);
                var events = UpdateSanitizer.toEvents(parsed, Slot.EXTRAS, answer, seq::incrementAndGet, prior);
                assertThat(events).as(answer).filteredOn(e -> e.field() == field)
                        .hasSize(answer.equals(pair.get(4)) ? 1 : 0);
            }
        }
    }

    @Test
    void aRealQuoteCannotBeUsedToPinAnInventedBusiness() {
        var answer = "첫날에는 공원에서 쉬고 싶어요.";
        var parsed = new Interpretation(List.of(u("MUST_VISIT", "add", "상상지점", "user", "공원")),
                "answered", null, "answer", null);
        assertThat(UpdateSanitizer.toEvents(parsed, Slot.ANCHORS, answer, new AtomicLong()::incrementAndGet))
                .noneMatch(e -> e.field() == DraftField.MUST_VISIT);
    }

    @Test
    void aTentativeOrInvalidSourceCannotWithdrawConfirmedRequests() {
        for (String source : List.of("tentative", "unknown", "inferred")) {
            assertThat(run("아직 고민 중이에요", "known",
                    u("PRIORITIES", "remove", "Q921", source, "고민"),
                    u("MUST_VISIT", "clear", "", source, "고민"))).isEmpty();
        }
    }

    @Test
    void anOmittedPositiveClauseIsRecoveredWithoutCopyingTheNegativeClause() {
        String positive = "첫날 저녁에 Vuni24를 꼭 먹고 싶어요";
        var events = run(positive + ", Nali64는 먹지 않아요", "known",
                u("FOOD_AVOID", "add", "Nali64", "user", "Nali64"));
        assertThat(events).filteredOn(e -> e.field() == DraftField.PRIORITIES).singleElement()
                .satisfies(e -> assertThat(e.raw()).isEqualTo(positive));
        assertThat(events).filteredOn(e -> e.field() == DraftField.FOOD_AVOID).hasSize(1);
    }

    @Test
    void removalRequiresTheRightObjectAndAnAffirmativeInstruction() {
        for (String place : List.of("Roven 9", "유리마루")) {
            var command = u("MUST_VISIT", "remove", place, "user", place);
            for (String suffix : List.of(" 별관만 삭제해 줘", " 앞 택시만 취소해요", " 방문을 취소하지 마세요",
                    " 방문을 취소할까요?", " 예약을 취소해 주세요", " 방문을 취소하면 환불되나요?")) {
                assertThat(run(place + suffix, "answered", command)).as(suffix).isEmpty();
            }
            assertThat(run(place + " 방문 철회합니다", "answered", command))
                    .extracting(DraftEvent::op).containsExactly(EventOp.REMOVE);
        }
    }

    @Test
    void changingAnotherBookingOrAskingTheAddressDoesNotReschedule() {
        var sequence = new AtomicLong();
        var existing = Events.of().user(DraftField.DESTINATION, "하늘섬").list();
        var booking = new DraftEvent(12, Slot.ANCHORS, DraftField.BOOKED, EventOp.ADD, "북쪽별",
                FieldStatus.KNOWN, FieldSource.USER, "북쪽별 예약", "2027-05-07", "14:30");
        existing.add(booking);
        var prior = DraftFolder.fold(existing);
        for (String text : List.of("북쪽별 주소 알려줘", "다른관 16:20 예약", "북쪽별 16:20로 옮길까요?")) {
            var proposed = new Interpretation.Update("booked", "add", "북쪽별", "known", "user", text, null, "16:20");
            var answer = new Interpretation(List.of(proposed), null, null, "answer", null);
            assertThat(UpdateSanitizer.toEvents(answer, Slot.ANCHORS, text, sequence::incrementAndGet, prior)).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "MUST_VISIT, remove, 리노 공방, '리노 공방 방문을 취소합니다. 아니, 그대로 유지할게요.', false",
            "MUST_VISIT, remove, 리노 공방, 리노 공방 방문을 취소합니다., true",
            "MUST_VISIT, remove, 리노 공방, 리노 공방 방문을 취소합니다. 숙소는 그대로 유지할게요., true",
            "DESTINATION, set, 서울, 서울 말고 대전으로 바꿔 주세요, false",
            "DESTINATION, set, 대전, 서울 말고 대전으로 바꿔 주세요, true",
            "START_DATE, set, 2028-10-21, 출발일은 2027년 10월 21일로 바꿔 주세요, false",
            "START_DATE, set, 2027-10-21, 출발일은 2027년 10월 21일로 바꿔 주세요, true"
    })
    void changesRequireTheFinalAffirmedValue(DraftField field, String operation, String value,
                                            String answer, boolean supported) {
        var previous = Events.of().user(DraftField.DESTINATION, "부산")
                .user(DraftField.START_DATE, "2027-10-14").user(DraftField.MUST_VISIT, "리노 공방").draft();
        var change = u(field.name(), operation, value, "user", answer);
        var proposal = new Interpretation(List.of(change), null, null, "answer", null);
        var events = UpdateSanitizer.toEvents(proposal, Slot.EXTRAS, answer, new AtomicLong()::incrementAndGet, previous);
        assertThat(events.stream().anyMatch(e -> e.field() == field)).isEqualTo(supported);
        if (field == DraftField.DESTINATION || field == DraftField.START_DATE) {
            var first = UpdateSanitizer.toEvents(proposal, field.slot(), answer, new AtomicLong()::incrementAndGet, Events.of().draft());
            assertThat(first.stream().anyMatch(e -> e.field() == field)).isEqualTo(supported);
        }
    }
}
