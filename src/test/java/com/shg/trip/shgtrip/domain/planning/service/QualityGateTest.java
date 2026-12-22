package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.shg.trip.shgtrip.domain.itinerary.dto.BudgetComparison;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest.BudgetPolicy;
import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import com.shg.trip.shgtrip.global.exception.BusinessException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QualityGateTest {

    private static final String BEACH = "Landmarks and Outdoors > Beach";
    private static final String TEMPLE = "Landmarks and Outdoors > Temple";
    private static final String KOREAN = "Dining and Drinking > Restaurant > Asian Restaurant > Korean Restaurant";
    private static final String CHINESE = "Dining and Drinking > Restaurant > Asian Restaurant > Chinese Restaurant";
    private static final String LICENSE_NOTICE = "운전면허 안내";

    // 운영 ObjectMapper(Spring Boot 기본값)와 같은 설정이다.
    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json()
            .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private final QualityGate gate = new QualityGate(objectMapper, mock(PlaceFactsReader.class));

    @Test
    void brokenContextCannotBecomeAnUnconstrainedEditOrSave() throws Exception {
        var trip = itinerary(fullDay(), null);
        var broken = mock(ObjectMapper.class);
        when(broken.writeValueAsString(org.mockito.ArgumentMatchers.any(QualityGate.PlanContext.class)))
                .thenThrow(new IllegalStateException("write failed"));
        var rules = new ItineraryRules.Context("normal", "any", trip.getStartDate(), 1, null);
        var guarded = new QualityGate(broken, mock(PlaceFactsReader.class));
        assertThatThrownBy(() -> guarded.admit(trip, new QualityGate.PlanContext(rules, List.of())))
                .isInstanceOf(BusinessException.class).hasMessageContaining("기록");
        assertThat(trip.getPlanContext()).isNull();
        trip.applyQuality(List.of(), "{");
        assertThatThrownBy(() -> gate.editBlocking(trip)).isInstanceOf(BusinessException.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = VisitFacts.Unavailable.class,
            names = {"RESTRICTED_ACCESS", "NOT_LODGING", "PERMANENTLY_CLOSED"})
    void anActiveLodgingWithConfirmedRestrictionsCannotBeSavedOrSwappedIn(VisitFacts.Unavailable reason) {
        var reader = mock(PlaceFactsReader.class);
        var guarded = new QualityGate(objectMapper, reader);
        var hotel = place(44, "숙박 후보", "Travel and Transportation > Lodging > Hotel", "LODGING");
        var steps = fullDay();
        steps.add(step(5, "19:30", "20:00", hotel));
        var trip = itinerary(steps, null);
        var unavailable = new VisitFacts(null, null, null, null, null, false,
                null, null, List.of(), null, null, null, null, null, null, null, null,
                List.of(new VisitFacts.AvailabilityBlock(
                        reason, null, null, null)));
        when(reader.find(anyCollection()))
                .thenReturn(Map.of(44L, new PlaceFactsReader.PlaceFact(null, null, null, null, unavailable)));

        assertThatThrownBy(() -> guarded.admit(trip, context(1))).isInstanceOfSatisfying(QualityGate.Rejected.class,
                err -> assertThat(err.reason().cause()).contains("숙박 후보", reason.reason()));
        assertThat(guarded.editBlocking(trip)).anyMatch(v -> v.rule() == ItineraryRules.Rule.PLACE_UNAVAILABLE);
    }

    @Test
    void selectingLodgingDoesNotConfirmBookingOnASoldOutDate() {
        var reader = mock(PlaceFactsReader.class);
        var guarded = new QualityGate(objectMapper, reader);
        var hotel = place(44, "예약 마감 숙소", "Travel and Transportation > Lodging > Hotel", "LODGING");
        var date = LocalDate.of(2026, 11, 20);
        var steps = fullDay();
        steps.add(step(5, "19:30", "20:00", hotel));
        var soldOut = new VisitFacts(null, null, null, null, null, false,
                null, null, List.of(), null, null, null, null, null, null, null, null,
                List.of(new VisitFacts.AvailabilityBlock(VisitFacts.Unavailable.BOOKING_UNAVAILABLE, date, date, null)));
        when(reader.find(anyCollection()))
                .thenReturn(Map.of(44L, new PlaceFactsReader.PlaceFact(null, null, null, null, soldOut)));
        var conditions = new TripConditions(List.of(), Map.of(), List.of(), false, "car", null, null,
                "normal", Set.of(44L));
        var rules = new ItineraryRules.Context("normal", "car", date, 1, null, Map.of(), conditions, "KR", List.of());

        assertThatThrownBy(() -> guarded.admit(itinerary(legged(steps), null), new QualityGate.PlanContext(rules, List.of())))
                .isInstanceOfSatisfying(QualityGate.Rejected.class,
                        err -> assertThat(err.reason().cause()).contains("예약 마감 숙소", "날짜 예약·입장 불가"));
    }

    @Test
    void missingMandatoryMealPreventsSavingUntilTheTravelerAcceptsIt() {
        for (boolean accepted : List.of(false, true)) {
            var wish = new TripConditions.Want("채소 수프", null, List.of(), "채소 수프", TripConditions.Reach.PLACEABLE, true, accepted);
            var trip = itinerary(legged(fullDay()), null);
            var context = conditionsContext(wish);
            if (accepted) gate.admit(trip, context);
            else assertThatThrownBy(() -> gate.admit(trip, context)).isInstanceOfSatisfying(QualityGate.Rejected.class,
                    err -> assertThat(err.reason().cause()).contains("채소 수프"));
        }
    }

    @Test
    void requiredLunchCuisineUsesTheVenueCategoryAndTheRequestedMeal() {
        var ctx = conditionsContext(new TripConditions.Want("점심은 중국 음식", null, List.of("독일식 식당"), "중국 음식",
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(), Set.of(), false, "점심"));
        var chinese = place(90, "분류로 확인한 식당", CHINESE, "MEAL");
        var wrong = place(91, "독일식 식당", "Dining and Drinking > Restaurant > German Restaurant", "MEAL");
        var steps = fullDay();
        steps.set(1, step(2, "12:00", "13:00", wrong));
        steps.set(3, step(4, "17:30", "18:30", chinese));

        assertThatThrownBy(() -> gate.admit(itinerary(legged(steps), null), ctx))
                .isInstanceOfSatisfying(QualityGate.Rejected.class,
                        rejected -> assertThat(rejected.reason().cause()).contains("점심은 중국 음식"));

        steps.set(1, step(2, "12:00", "13:00", chinese));
        steps.set(3, step(4, "17:30", "18:30", wrong));
        gate.admit(itinerary(legged(steps), null), ctx);
    }

    @Test
    @DisplayName("기준을 채운 일정은 판정 입력과 고정 안내를 남긴다")
    void admitsGoodItinerary() throws Exception {
        Itinerary itinerary = itinerary(fullDay(), null);

        gate.admit(itinerary, context(1));

        assertThat(itinerary.getQualityNotices()).containsExactly(LICENSE_NOTICE);
        QualityGate.PlanContext stored = objectMapper.readValue(itinerary.getPlanContext(), QualityGate.PlanContext.class);
        assertThat(stored.rules().dayCount()).isEqualTo(1);
        assertThat(stored.rules().requiredExperiences()).containsExactly(Map.entry(1L, "해운대해수욕장"));
        assertThat(stored.fixedNotices()).containsExactly(LICENSE_NOTICE);
    }

    @Test
    void strictBudgetRejectsTheCostedSubtotalAndTargetKeepsTheTrip() {
        var steps = fullDay();
        var fee = ItineraryStep.builder().id(1L).dayNumber(1).stepOrder(1).startTime(steps.getFirst().getStartTime())
                .endTime(steps.getFirst().getEndTime()).place(steps.getFirst().getPlace())
                .estimatedCost(BigDecimal.valueOf(36_000)).costBasis("CONFIRMED").build();
        var priced = new ArrayList<>(steps);
        priced.set(0, fee);
        Itinerary itinerary = itinerary(priced, null);
        itinerary.updateInfo(null, null, BigDecimal.valueOf(30_000));
        var base = context(1);

        assertThatThrownBy(() -> gate.admit(itinerary,
                new QualityGate.PlanContext(base.rules(), base.fixedNotices(), 2, BudgetPolicy.CAP, null)))
                .isInstanceOfSatisfying(QualityGate.Rejected.class,
                        rejection -> {
                            assertThat(rejection.reason().cause()).contains("6000원", "36000원", "30000원");
                        });

        gate.admit(itinerary, new QualityGate.PlanContext(base.rules(), base.fixedNotices(), 2, BudgetPolicy.TARGET, null));
        var budget = gate.budgetComparison(itinerary);
        assertThat(budget.policy()).isEqualTo(BudgetPolicy.TARGET);
        assertThat(budget.current().confirmed()).isEqualByComparingTo("36000");
        assertThat(budget.current().visits()).isEqualByComparingTo("36000");
        assertThat(budget.assessment()).isEqualTo(BudgetComparison.Assessment.CONFIRMED_OVER);
    }

    @Test
    void budgetAssessmentDependsOnPriceEvidence() {
        var budget = BigDecimal.valueOf(100);
        assertThat(costs(101, 30, 2).assess(budget)).isEqualTo(BudgetComparison.Assessment.CONFIRMED_OVER);
        assertThat(costs(80, 30, 2).assess(budget)).isEqualTo(BudgetComparison.Assessment.ESTIMATED_OVER);
        assertThat(costs(70, 30, 1).assess(budget)).isEqualTo(BudgetComparison.Assessment.UNKNOWN_REMAINS);
        assertThat(costs(70, 30, 0).assess(budget)).isEqualTo(BudgetComparison.Assessment.ESTIMATED_WITHIN);
        assertThat(costs(100, 0, 0).assess(budget)).isEqualTo(BudgetComparison.Assessment.CONFIRMED_WITHIN);
        var freeEstimate = new BudgetComparison.Costs(null, null, null, null,
                BigDecimal.valueOf(100), BigDecimal.ZERO, 0, true);
        assertThat(freeEstimate.assess(budget)).isEqualTo(BudgetComparison.Assessment.ESTIMATED_WITHIN);
    }

    private static BudgetComparison.Costs costs(long confirmed, long estimated, int unknown) {
        return new BudgetComparison.Costs(null, null, null, null, BigDecimal.valueOf(confirmed),
                BigDecimal.valueOf(estimated), unknown, estimated > 0);
    }

    @Test
    @DisplayName("저장한 판정 입력은 들를 지역·밤마다 묵을 도시·지역별 이동을 그대로 되읽어 편집 재판정이 같은 조건을 본다")
    void planContextKeepsLayout() throws Exception {
        TripConditions.Area sapporo = new TripConditions.Area("삿포로", 43.06, 141.35, 20, 25);
        TripConditions.Area furano = new TripConditions.Area("후라노", 43.34, 142.38, 12, 25);
        TripConditions.Layout layout = new TripConditions.Layout(List.of(sapporo, furano), Map.of(1, sapporo, 3, furano),
                List.of(new TripConditions.AreaMode(furano, "car"), new TripConditions.AreaMode(sapporo, "transit")),
                List.of(new TripConditions.Transfer("2일차 철도 이동", 2, sapporo, furano, true)),
                new TripConditions.Endpoints(new TripConditions.Endpoint(17L, "도착역"), null));
        TripConditions conditions = new TripConditions(List.of(), Map.of(), List.of(), false, "any", null, null,
                "normal", java.util.Set.of(7L), layout);
        QualityGate.PlanContext ctx = new QualityGate.PlanContext(new ItineraryRules.Context("normal", "any",
                LocalDate.of(2027, 7, 15), 5, null, Map.of(), conditions, "JP", List.of()), List.of());

        QualityGate.PlanContext back = objectMapper.readValue(objectMapper.writeValueAsString(ctx),
                QualityGate.PlanContext.class);

        assertThat(back.rules().conditions().layout()).isEqualTo(layout);
        var legacy = objectMapper.valueToTree(ctx);
        com.fasterxml.jackson.databind.node.ObjectNode storedLayout = (com.fasterxml.jackson.databind.node.ObjectNode)
                legacy.path("rules").path("conditions").path("layout");
        storedLayout.remove("transfers");
        storedLayout.remove("endpoints");
        assertThat(objectMapper.treeToValue(legacy, QualityGate.PlanContext.class)
                .rules().conditions().layout()).satisfies(old -> {
                    assertThat(old.transfers()).isEmpty();
                    assertThat(old.endpoints()).isEqualTo(TripConditions.Endpoints.NONE);
                });
        assertThat(back.rules().conditions().chosenPlaceIds()).containsExactly(7L);
        assertThat(back.rules().conditions().layout().modeAt(new double[]{43.35, 142.39}, "any")).isEqualTo("car");
    }

    @Test
    void 예약을_저장하고_시간을_잃는_편집과_성립하지_않는_일정을_거부한다() {
        Itinerary itinerary = itinerary(fullDay(), null);
        ItineraryStep first = itinerary.getSteps().getFirst();
        LocalTime start = LocalTime.parse(first.getStartTime());
        var reservation = new VisitReservation(first.getPlace().getId(), first.getPlace().getName(),
                itinerary.getStartDate(), start, null, 30);
        var rules = new ItineraryRules.Context("normal", "any", itinerary.getStartDate(), 1, null,
                Map.of(), null, "KR", List.of(), List.of(reservation));
        var context = new QualityGate.PlanContext(rules, List.of());

        gate.admit(itinerary, context);
        assertThat(gate.reservations(itinerary)).containsExactly(reservation);
        first.retime(start.plusMinutes(1).toString(), first.getEndTime());
        assertThat(gate.editBlocking(itinerary)).extracting(ItineraryRules.Violation::rule)
                .contains(ItineraryRules.Rule.RESERVATION_MISSED);
        assertThatThrownBy(() -> gate.admit(itinerary, context))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, rejection -> {
                    assertThat(rejection.userMessage()).contains("예약", "저장하지 않았어요");
                    assertThat(rejection.verdict().hardViolations()).extracting(ItineraryRules.Violation::rule)
                            .contains(ItineraryRules.Rule.RESERVATION_MISSED);
                });
    }

    @Test
    void reservedVisitUsesAnUnsavedReviewUntilItsScheduledConnectionIsVerified() {
        Itinerary itinerary = itinerary(legged(fullDay()), null);
        ItineraryStep meal = itinerary.getSteps().get(1);
        var date = itinerary.getStartDate();
        var reservation = new VisitReservation(meal.getPlace().getId(), meal.getPlace().getName(), date,
                LocalTime.NOON, null, 30);
        var rules = new ItineraryRules.Context("normal", "transit", date, 1, null,
                Map.of(), null, "KR", List.of(), List.of(reservation));
        var context = new QualityGate.PlanContext(rules, List.of());
        meal.updateTransportation("BUS", 15, BigDecimal.ONE, null, route("ESTIMATED", "UNVERIFIED_SCHEDULE", "FOUND").toJson());

        assertThatThrownBy(() -> gate.admit(itinerary, context))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, rejection -> {
                    assertThat(rejection.verdict().hard()).isFalse();
                    assertThat(rejection.review()).singleElement().satisfies(review -> {
                        assertThat(review.evidence()).isEqualTo(CriticalConnectionReview.Evidence.TIMETABLE_UNVERIFIED);
                        assertThat(review.date()).isEqualTo(date);
                        assertThat(review.to()).isEqualTo(meal.getPlace().getName());
                        assertThat(review.latestArrival()).isEqualTo("12:00");
                    });
                });
        assertThat(itinerary.getPlanContext()).isNull();

        for (var pending : List.of("NOT_COVERED", "UNAVAILABLE")) {
            meal.updateTransportation("BUS", 15, BigDecimal.ONE, null,
                    route("UNAVAILABLE", null, pending).toJson());
            assertThatThrownBy(() -> gate.admit(itinerary, context))
                    .isInstanceOfSatisfying(QualityGate.Rejected.class, rejection ->
                            assertThat(rejection.review()).singleElement().satisfies(review -> {
                                assertThat(review.evidence()).isEqualTo(pending.equals("UNAVAILABLE")
                                        ? CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE
                                        : CriticalConnectionReview.Evidence.NOT_COVERED);
                                assertThat(review.confirmedConflict()).isFalse();
                            }));
            assertThat(itinerary.getPlanContext()).isNull();
        }

        meal.updateTransportation("BUS", 15, BigDecimal.ONE, null,
                route("UNAVAILABLE", null, "NO_CONNECTION").markedUnreachable().toJson());
        assertThatThrownBy(() -> gate.admit(itinerary, context))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, rejection -> {
                    assertThat(rejection.review()).isEmpty();
                    assertThat(rejection.userMessage()).contains("이어지는 교통편이 없어");
                });

        meal.updateTransportation("BUS", 15, BigDecimal.ONE, null, route("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND").toJson());
        gate.admit(itinerary, context);
        assertThat(gate.criticalConnections(itinerary)).isEmpty();
    }

    @Test
    void 도로망에_포함된_배와_시간표만_있는_항공은_확정_저장을_막는다() {
        for (String mode : List.of("FERRY", "AIR")) {
            var trip = itinerary(legged(fullDay()), null);
            var leg = new TransportRoute.Leg(mode, null, null, "a", "b", null, null, 15);
            var route = route("OFFICIAL_SCHEDULE", "OFFICIAL_SCHEDULE", "FOUND").movedTo(null, null, List.of(leg));
            trip.getSteps().get(1).updateTransportation("CAR", 15, BigDecimal.ONE, null, route.toJson());
            assertThatThrownBy(() -> gate.admit(trip, context(1))).isInstanceOfSatisfying(QualityGate.Rejected.class,
                    error -> assertThat(error.review()).hasSize(1));
        }
    }

    private static TransportRoute route(String confidence, String basis, String status) {
        return new TransportRoute(confidence, basis, status, "test", null, 1L, 2L,
                "2026-11-20T10:30:00+09:00", "2026-11-20T10:45:00+09:00", null, null,
                List.of(), null, null, null, null);
    }

    @Test
    @DisplayName("덜 좋은 일정은 저장하고 고칠 수 있는 일차 안내를 고정 안내 앞에 둔다")
    void savesSoftViolationWithNotice() {
        Itinerary itinerary = itinerary(withoutLunch(), null);

        gate.admit(itinerary, context(1));

        assertThat(itinerary.getQualityNotices()).containsExactly(
                "1일차에 점심 식사가 없어요.", LICENSE_NOTICE);
    }

    @Test
    void anInactivePlaceInTheFinalPlanCannotBeSaved() {
        Itinerary itinerary = itinerary(fullDay(), null);
        itinerary.getSteps().getFirst().getPlace().deactivate();

        assertThatThrownBy(() -> gate.admit(itinerary, context(1)))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, rejection -> {
                    assertThat(rejection.userMessage()).contains("해운대해수욕장", "저장하지 않았어요");
                    assertThat(rejection.review()).isEmpty();
                });
    }

    @Test
    @DisplayName("쓸 수 없는 일정(날짜 누락)은 판정을 실어 거부한다")
    void rejectsHardViolation() {
        Itinerary itinerary = itinerary(fullDay(), null);

        assertThatThrownBy(() -> gate.admit(itinerary, context(2)))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.QUALITY_GATE_FAILED);
                    assertThat(e.userMessage()).isEqualTo(
                            "2일차 일정을 채우지 못해 저장하지 않았어요. 다시 만들어 주세요. 생성 횟수는 차감되지 않았어요.");
                    assertThat(e.verdict().violations()).extracting(ItineraryRules.Violation::rule)
                            .contains(ItineraryRules.Rule.DAY_MISSING);
                });
    }

    @Test
    @DisplayName("출발 시각을 준 여행의 마지막 날이 비어 거부되면 출발 시각을 확인하라고 안내한다")
    void rejectionUsesDepartureContext() {
        QualityGate.PlanContext ctx = new QualityGate.PlanContext(new ItineraryRules.Context("normal", "car",
                LocalDate.of(2026, 11, 20), 2, 6 * 60), List.of());

        assertThatThrownBy(() -> gate.admit(itinerary(fullDay(), null), ctx))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, e -> assertThat(e.userMessage()).isEqualTo(
                        "마지막 날 출발 시각이 일러 그날 일정을 넣지 못해 저장하지 않았어요. 출발 시간을 확인한 뒤 다시 만들어 주세요."
                                + " 생성 횟수는 차감되지 않았어요."));
    }

    @Test
    @DisplayName("편집하면 안내를 지금 일정 기준으로 다시 만든다")
    void editRebuildsNotices() throws Exception {
        String ctx = objectMapper.writeValueAsString(context(1));
        Itinerary fixed = itinerary(fullDay(), ctx);
        Itinerary broken = itinerary(withoutLunch(), ctx);

        gate.reflectEdit(fixed);
        gate.reflectEdit(broken);

        assertThat(fixed.getQualityNotices()).containsExactly(LICENSE_NOTICE);
        assertThat(broken.getQualityNotices()).contains("1일차에 점심 식사가 없어요.");
    }

    @Test
    void legacyCafeNoticeIsReplacedByTheCurrentResultAfterAddingAndRemovingACafe() throws Exception {
        String old = "요청하신 '카페 가기'은(는) 아직 업데이트가 되지 않아 일정에 넣지 못했어요.";
        String retained = "요청하신 '별도 장소'은(는) 일정에 넣지 못했어요.";
        var want = new TripConditions.Want("카페 가기", null, List.of(), null, TripConditions.Reach.NOT_FOUND, false, false);
        var base = conditionsContext(want);
        var json = objectMapper.valueToTree(new QualityGate.PlanContext(base.rules(), List.of(old, LICENSE_NOTICE, retained)));
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("separateWantNotices");
        var trip = itinerary(legged(fullDay()), json.toString());

        gate.reflectEdit(trip);
        assertThat(trip.getQualityNotices()).doesNotContain(old)
                .anyMatch(n -> n.contains("카페 가기"));
        var cafe = step(5, "19:10", "19:40", place(71, "작은 쉼터", "Dining and Drinking > Cafe", "CAFE"));
        trip.getSteps().add(cafe);
        gate.reflectEdit(trip);
        assertThat(trip.getQualityNotices()).contains(LICENSE_NOTICE, retained)
                .noneMatch(n -> n.contains("카페 가기") && n.contains("충족하지 못했어요"));
        trip.getSteps().remove(cafe);
        gate.reflectEdit(trip);
        assertThat(trip.getQualityNotices()).anyMatch(n -> n.contains("카페 가기") && n.contains("충족하지 못했어요"));
    }

    @Test
    @DisplayName("판정 입력이 없는 기존 일정은 편집 뒤에도 생성 때 안내를 그대로 둔다")
    void legacyItineraryIsNotRejudged() {
        Itinerary itinerary = itinerary(withoutLunch(), null);

        gate.reflectEdit(itinerary);

        assertThat(itinerary.getQualityNotices()).containsExactly("생성 때 안내");
    }

    @Test
    void savedDepartureKeepsVerifiedTimetableEvidence() {
        Place airport = place(99, "공항", "Travel and Transportation > Transport Hub > Airport", "TRANSIT");
        ItineraryStep last = step(2, "11:57", "12:27", airport);
        TransportRoute route = new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND", "otp-kr", null,
                1L, 99L, "2026-11-20T11:17+09:00", "2026-11-20T11:57+09:00", null, 0, List.of(), null,
                null, null, null);
        last.updateTransportation("BUS", 40, BigDecimal.TEN, null, route.toJson());
        ItineraryStep first = step(1, "10:00", "11:17", place(1, "해변", BEACH, "SIGHT"));
        Itinerary itinerary = itinerary(List.of(first, last), null);
        TripConditions conditions = new TripConditions(List.of(), Map.of(), List.of(), false, "transit", null,
                LocalTime.of(13, 30), "normal");
        ItineraryRules.Context context = new ItineraryRules.Context("normal", "transit", itinerary.getStartDate(), 1,
                12 * 60, Map.of(), conditions, "KR", List.of());

        assertThat(SavedItineraryFacts.steps(itinerary).getLast().transportationRoute()).isEqualTo(route);
        assertThat(SavedDayEdits.lateDeparture(last, 12 * 60, null)).isFalse();
        assertThat(SavedItineraryFacts.evaluate(itinerary, context, Map.of()).violations())
                .noneMatch(v -> v.rule() == ItineraryRules.Rule.DEPARTURE_MISSED);
        Place replacement = place(2, "다른 해변", BEACH, "SIGHT");
        assertThat(SavedItineraryFacts.evaluateSwap(itinerary, first, replacement, null, last, null, context, Map.of())
                .violations()).anyMatch(v -> v.rule() == ItineraryRules.Rule.DEPARTURE_MISSED);
    }

    @Test
    @DisplayName("저장 거부는 횟수를 차감하지 않고 사유와 가능한 조치를 안내한다")
    void rejectionMessageMatchesDefault() {
        assertThat(QualityGate.rejectionMessage(null)).isEqualTo(ErrorCode.QUALITY_GATE_FAILED.getMessage());
        assertThat(QualityGate.rejectionMessage(new QualityNotices.Rejection("원인.", "할 일.")))
                .isEqualTo("원인. 할 일. 생성 횟수는 차감되지 않았어요.");
    }

    @Test
    @DisplayName("판정이 예외로 실패하면 새 일정 저장을 거부하고 기존 일정은 유지한다")
    void evaluationFailureKeepsGeneratedNotices() throws Exception {
        QualityGate.PlanContext broken = new QualityGate.PlanContext(null, List.of(LICENSE_NOTICE));
        Itinerary itinerary = itinerary(withoutLunch(), null);

        assertThatThrownBy(() -> gate.admit(itinerary, broken)).hasMessageContaining("검증하지 못해");
        assertThat(itinerary.getQualityNotices()).containsExactly("생성 때 안내");
        assertThat(itinerary.getPlanContext()).isNull();

        Itinerary edited = itinerary(withoutLunch(), objectMapper.writeValueAsString(broken));
        gate.reflectEdit(edited);
        assertThat(edited.getQualityNotices()).containsExactly("생성 때 안내");
    }

    @Test
    @DisplayName("이미 저장된 판정 입력 JSON은 없어진 후보 풀 한계를 건너뛰고 지금 형식으로 읽는다")
    void storedPlanContextStaysReadable() throws Exception {
        String stored = """
                {"rules":{"pace":"normal","transportPref":"car","startDate":"2026-11-20","dayCount":1,
                "lastDayHubDeadline":null,"requiredExperiences":{"1":"해운대해수욕장"}},"fixedNotices":["운전면허 안내"],
                "poolLimits":[{"rule":"REQUIRED_EXPERIENCE_MISSING","day":1,"evidence":[]}]}""";

        var actual = objectMapper.readValue(stored, QualityGate.PlanContext.class);
        assertThat(actual).usingRecursiveComparison().ignoringFields("separateWantNotices").isEqualTo(context(1));
        assertThat(actual.separateWantNotices()).isFalse();
    }

    @Test
    @DisplayName("여행 조건을 담은 판정 입력은 저장 뒤 같은 값으로 읽힌다")
    void conditionsRoundTrip() throws Exception {
        TripConditions conditions = new TripConditions(
                List.of(new TripConditions.Want("광안리 야경", "evening", List.of("광안리해수욕장"), null)),
                Map.of("부산", 2), List.of(PlaceRestriction.SEAFOOD), true, "transit", LocalTime.of(10, 30),
                LocalTime.of(18, 0), "normal");
        QualityGate.PlanContext ctx = new QualityGate.PlanContext(new ItineraryRules.Context("normal", "any",
                LocalDate.of(2026, 11, 20), 2, 17 * 60 + 40, Map.of(), conditions, "KR",
                List.of(new ItineraryRules.City("부산", 35.18, 129.08))), List.of(LICENSE_NOTICE));

        assertThat(objectMapper.readValue(objectMapper.writeValueAsString(ctx), QualityGate.PlanContext.class))
                .isEqualTo(ctx);
    }

    @Test
    @DisplayName("대화에서 그대로 두기로 한 요구는 저장하고 편집 뒤에도 같은 상태로 다시 판정하며, 동의 없이 못 넣은 꼭 갈 곳은 저장하지 않는다")
    void requirementStateSurvivesSaveAndEdit() throws Exception {
        TripConditions.Want kept = new TripConditions.Want("캐널시티 하카타", null, List.of(), null,
                TripConditions.Reach.NOT_FOUND, true, true);
        QualityGate.PlanContext accepted = conditionsContext(kept);
        Itinerary saved = itinerary(legged(fullDay()), null);

        gate.admit(saved, accepted);

        QualityGate.PlanContext stored = objectMapper.readValue(saved.getPlanContext(), QualityGate.PlanContext.class);
        assertThat(stored.rules().conditions().wants()).containsExactly(kept);
        Itinerary edited = itinerary(legged(withoutLunch()), saved.getPlanContext());
        gate.reflectEdit(edited);
        assertThat(edited.getQualityNotices()).contains(LICENSE_NOTICE)
                .anyMatch(n -> n.startsWith("여행 전체") && n.contains("캐널시티 하카타"));

        TripConditions.Want unasked = new TripConditions.Want("나카스 야타이", null, List.of(), null,
                TripConditions.Reach.NOT_FOUND, true, false);
        assertThatThrownBy(() -> gate.admit(itinerary(legged(fullDay()), null), conditionsContext(unasked)))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, e -> assertThat(e.userMessage()).startsWith(
                        "꼭 가고 싶다고 한 '나카스 야타이' 위치를 확인하지 못해 저장하지 않았어요."));
    }

    @Test
    void namedMealCannotBeSavedAtAnotherBranchOrAnotherTime() throws Exception {
        var wish = new TripConditions.Want("토속순두부에서 점심으로 순두부", null, List.of("토속순두부"), "순두부",
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(), java.util.Set.of(91L), true, "점심");
        var ctx = conditionsContext(wish);
        Itinerary wrongBranch = itinerary(legged(fullDay()), null);
        assertThatThrownBy(() -> gate.admit(wrongBranch, ctx))
                .isInstanceOfSatisfying(QualityGate.Rejected.class,
                        e -> assertThat(e.userMessage()).contains("토속순두부"));

        var named = place(91, "토속순두부", KOREAN, "MEAL");
        var correct = fullDay();
        correct.set(1, step(2, "12:00", "13:00", named));
        Itinerary saved = itinerary(legged(correct), null);
        gate.admit(saved, ctx);
        assertThat(objectMapper.readValue(saved.getPlanContext(), QualityGate.PlanContext.class)
                .rules().conditions().wants()).containsExactly(wish);

        correct.set(1, step(2, "12:00", "13:00", place(2, "토속순두부", KOREAN, "MEAL")));
        Itinerary edited = itinerary(legged(correct), saved.getPlanContext());
        gate.reflectEdit(edited);
        assertThat(edited.getQualityNotices()).anyMatch(n -> n.contains("토속순두부"));

        correct.set(3, step(4, "18:00", "19:00", named));
        assertThatThrownBy(() -> gate.admit(itinerary(legged(correct), null), ctx))
                .isInstanceOfSatisfying(QualityGate.Rejected.class,
                        e -> assertThat(e.userMessage()).contains("토속순두부"));
    }

    @Test
    @DisplayName("판정 입력의 제약 이름을 모르면 그 제약만 빼고 편집 뒤에도 다시 판정한다")
    void unknownRestrictionKeepsRejudging() throws Exception {
        String stored = """
                {"rules":{"pace":"normal","transportPref":"car","startDate":"2026-11-20","dayCount":1,
                "lastDayHubDeadline":null,"requiredExperiences":{},"conditions":{"wants":[],"cityDays":{},
                "avoid":["NO_SUCH_RESTRICTION"],"lowMobility":false,"transport":"car","arrival":null,"departure":null,
                "pace":"normal"},"country":"KR","cities":[]},"fixedNotices":["운전면허 안내"]}""";
        Itinerary itinerary = itinerary(withoutLunch(), stored);

        gate.reflectEdit(itinerary);

        assertThat(itinerary.getQualityNotices()).contains("1일차에 점심 식사가 없어요.", LICENSE_NOTICE);
    }

    @Test
    @DisplayName("옛 판정 입력의 필수 경험 장소가 편집으로 빠지면 판정 입력의 이름으로 안내한다")
    void missingRequiredPlaceKeepsItsName() throws Exception {
        QualityGate.PlanContext ctx = new QualityGate.PlanContext(new ItineraryRules.Context("normal", "car",
                LocalDate.of(2026, 11, 20), 1, null, Map.of(1L, "해운대해수욕장", 99L, "광안리해수욕장")), List.of());
        Itinerary itinerary = itinerary(fullDay(), objectMapper.writeValueAsString(ctx));

        gate.reflectEdit(itinerary);

        assertThat(itinerary.getQualityNotices())
                .containsExactly("여행 전체 · 꼭 가고 싶다고 한 '광안리해수욕장' 방문을 일정에 넣지 못했어요.");
    }

    @Test
    @DisplayName("교체 미리보기의 안내는 실제로 바꾼 뒤 편집 재판정과 같다")
    void swapPreviewMatchesEdit() throws Exception {
        String ctx = objectMapper.writeValueAsString(context(1));
        List<ItineraryStep> steps = fullDay();
        steps.set(3, step(4, "18:00", "19:00", place(4, "초당순두부", KOREAN, "MEAL")));
        Itinerary itinerary = itinerary(steps, ctx);
        ItineraryStep dinner = steps.get(3);
        Place noodle = place(9, "짬뽕지존", CHINESE, "MEAL");

        QualityGate.SwapPreview preview = gate.previewSwap(itinerary, dinner, noodle, null, null, null);
        dinner.addAlternative(AlternativeOption.builder().id(5L).place(noodle).optionOrder(1).build());
        dinner.selectAlternative(dinner.getAlternatives().get(0));
        gate.reflectEdit(itinerary);

        assertThat(preview.notices()).isEqualTo(itinerary.getQualityNotices());
    }

    @Test
    @DisplayName("교체 판정은 바뀐 스텝으로 오는 구간과 다음 스텝으로 가는 구간을 넘긴 값으로 본다")
    void swapVerdictUsesGivenLegs() {
        List<ItineraryStep> steps = fullDay();
        Itinerary itinerary = itinerary(steps, null);
        ItineraryRules.Context ctx = context(1).rules();
        Place other = place(9, "범어사", TEMPLE, "SIGHT");
        GeoUtils.TransportLeg near = new GeoUtils.TransportLeg("CAR", 10, BigDecimal.valueOf(5), BigDecimal.valueOf(1500));
        GeoUtils.TransportLeg far = new GeoUtils.TransportLeg("CAR", 90, BigDecimal.valueOf(80), BigDecimal.valueOf(24000));

        assertThat(legOverCap(SavedItineraryFacts.evaluateSwap(itinerary, steps.get(2), other, far, steps.get(3), near,
                ctx, Map.of()))).isTrue();
        assertThat(legOverCap(SavedItineraryFacts.evaluateSwap(itinerary, steps.get(2), other, near, steps.get(3), far,
                ctx, Map.of()))).isTrue();
        assertThat(legOverCap(SavedItineraryFacts.evaluateSwap(itinerary, steps.get(2), other, near, steps.get(3), near,
                ctx, Map.of()))).isFalse();
    }

    private static boolean legOverCap(ItineraryRules.Verdict verdict) {
        return verdict.violations().stream().anyMatch(v -> v.rule() == ItineraryRules.Rule.LEG_OVER_CAP);
    }

    @Test
    @DisplayName("옛 일정의 교체 미리보기는 생성 안내를 유지하고 확인 가능한 방문 시각만 계산한다")
    void previewRespectsLegacyNotices() {
        Itinerary itinerary = itinerary(fullDay(), null);
        var first = itinerary.getSteps().getFirst();
        var preview = gate.previewSwap(itinerary, first, place(9, "다른 해변", BEACH, "SIGHT"), null, null, null);
        assertThat(preview.notices()).containsExactly("생성 때 안내");
        assertThat(preview.start()).isEqualTo(first.getStartTime());
        assertThat(preview.end()).isEqualTo(first.getEndTime());
    }

    private static QualityGate.PlanContext context(int days) {
        return new QualityGate.PlanContext(new ItineraryRules.Context("normal", "car", LocalDate.of(2026, 11, 20),
                days, null, Map.of(1L, "해운대해수욕장")), List.of(LICENSE_NOTICE));
    }

    private static QualityGate.PlanContext conditionsContext(TripConditions.Want want) {
        TripConditions conditions = new TripConditions(List.of(want), Map.of(), List.of(), false, "car", null, null,
                "normal");
        return new QualityGate.PlanContext(new ItineraryRules.Context("normal", "car", LocalDate.of(2026, 11, 20), 1,
                null, Map.of(), conditions, "KR", List.of()), List.of(LICENSE_NOTICE));
    }

    /** 여행 조건이 있는 판정은 첫 스텝 뒤 모든 구간에 이동 시간을 요구한다. */
    private static List<ItineraryStep> legged(List<ItineraryStep> steps) {
        List<ItineraryStep> out = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            ItineraryStep s = steps.get(i);
            out.add(ItineraryStep.builder().id(s.getId()).dayNumber(1).stepOrder(s.getStepOrder())
                    .startTime(s.getStartTime()).endTime(s.getEndTime()).place(s.getPlace())
                    .transportationMode(i == 0 ? null : "CAR").transportationDuration(i == 0 ? null : 15).build());
        }
        return out;
    }

    private static List<ItineraryStep> fullDay() {
        return new ArrayList<>(List.of(
                step(1, "09:00", "10:30", place(1, "해운대해수욕장", BEACH, "SIGHT")),
                step(2, "12:00", "13:00", place(2, "토속순두부", KOREAN, "MEAL")),
                step(3, "14:00", "16:00", place(3, "해동용궁사", TEMPLE, "SIGHT")),
                step(4, "18:00", "19:00", place(4, "짬뽕지존", CHINESE, "MEAL"))));
    }

    private static List<ItineraryStep> withoutLunch() {
        List<ItineraryStep> steps = fullDay();
        steps.remove(1);
        return steps;
    }

    private static Itinerary itinerary(List<ItineraryStep> steps, String planContext) {
        return Itinerary.builder().id(10L).userId(1L).title("부산 당일").destination("부산")
                .startDate(LocalDate.of(2026, 11, 20)).endDate(LocalDate.of(2026, 11, 20))
                .planContext(planContext).qualityNotices(List.of("생성 때 안내"))
                .steps(steps).build();
    }

    private static ItineraryStep step(int order, String start, String end, Place place) {
        return ItineraryStep.builder().id((long) order).dayNumber(1).stepOrder(order)
                .startTime(start).endTime(end).place(place).build();
    }

    private static Place place(long id, String name, String category, String role) {
        return Place.builder().id(id).name(name).address("부산 해운대구 테스트로 " + id).category(category)
                .region("Busan").country("KR").placeRole(role)
                .latitude(BigDecimal.valueOf(35.16)).longitude(BigDecimal.valueOf(129.16)).build();
    }
}
