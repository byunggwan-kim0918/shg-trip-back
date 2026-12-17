package com.shg.trip.shgtrip.domain.itinerary.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryResponse;
import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryStepResponse;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichedInput;
import com.shg.trip.shgtrip.domain.planning.dto.ItineraryData;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.service.ItinerarySaveHelper;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.planning.service.QualityGate;
import com.shg.trip.shgtrip.domain.planning.service.TripRoutes;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteQuery;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteSource;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

/** 편집(장소 추가·다른 날로 옮기기·순서 변경)이 저장된 일정에 남기는 순서·시각·이벤트를 실제 DB로 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
class ItineraryEditIntegrationTest {

    @MockBean S3Client s3Client;
    @MockitoSpyBean TripRoutes tripRoutes;

    @Autowired private ItinerarySaveHelper saveHelper;
    @Autowired private ItineraryService itineraryService;
    @Autowired private ItineraryRepository itineraryRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private Long userId;
    private Long itineraryId;

    @BeforeEach
    void setUp() {
        userId = userRepository.save(User.builder().email("edit-it@invalid").nickname(null).build()).getId();
        LocalDate start = LocalDate.of(2027, 3, 2);
        itineraryId = itineraryRepository.save(Itinerary.builder().userId(userId).title("부산 2일").destination("부산")
                .startDate(start).endDate(start.plusDays(1)).build()).getId();
        step(1, 0, "edit-it-a", 35.1009, 129.0323, "10:00", "11:00");
        step(1, 1, "edit-it-b", 35.1050, 129.0350, "11:30", "12:30");
        step(1, 2, "edit-it-c", 35.1100, 129.0400, "13:00", "14:30");
        step(2, 3, "edit-it-d", 35.1580, 129.1600, "10:00", "11:00");
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM itinerary_edit_events WHERE itinerary_id = ?", itineraryId);
        jdbc.update("DELETE FROM alternative_options WHERE step_id IN (SELECT id FROM itinerary_steps WHERE itinerary_id = ?)",
                itineraryId);
        jdbc.update("DELETE FROM itinerary_steps WHERE itinerary_id = ?", itineraryId);
        tx.executeWithoutResult(s -> itineraryRepository.deleteAllByUserId(userId));
        jdbc.update("DELETE FROM places WHERE name LIKE 'edit-it-%'");
        userRepository.deleteById(userId);
    }

    @Test
    @DisplayName("장소를 넣으면 그날 순서·시각을 다시 맞추고 저장된 순서가 일차 순으로 이어진다")
    void addStepPersistsRetimedDay() {
        Long cafe = place("edit-it-cafe", 35.1030, 129.0340, "Dining and Drinking > Cafe");

        ItineraryResponse res = itineraryService.addStep(itineraryId, userId, 1, cafe);

        List<ItineraryStepResponse> day1 = res.steps().stream().filter(s -> s.dayNumber() == 1).toList();
        assertThat(day1).hasSize(4);
        assertThat(day1.get(0).startTime()).isEqualTo("10:00");
        for (int i = 1; i < day1.size(); i++) {
            assertThat(day1.get(i).startTime()).isGreaterThanOrEqualTo(day1.get(i - 1).endTime());
        }
        assertThat(stored()).extracting(r -> r.get("step_order")).containsExactly(0, 1, 2, 3, 4);
        assertThat(events()).containsExactly("ADD_STEP");
    }

    @Test
    @DisplayName("다른 날로 옮기면 두 날이 모두 다시 맞춰지고, 날짜 밖 일차는 거부된다")
    void moveStepPersistsBothDays() {
        Long moving = stepIdOf("edit-it-b");

        ItineraryResponse res = itineraryService.moveStep(itineraryId, userId, moving, 2);

        assertThat(res.steps().stream().filter(s -> s.dayNumber() == 2).toList()).hasSize(2);
        assertThat(stored()).extracting(r -> r.get("day_number")).containsExactly(1, 1, 2, 2);
        assertThat(events()).containsExactly("MOVE_STEP");
        assertThatThrownBy(() -> itineraryService.moveStep(itineraryId, userId, moving, 3))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void undoRestoresDinnerAndOvernightTimesAfterInsertingAnAfternoonStop() {
        long first = stepIdOf("edit-it-a");
        long dinner = stepIdOf("edit-it-b");
        long hotel = stepIdOf("edit-it-c");
        jdbc.update("UPDATE places SET category=?, place_role=? WHERE name='edit-it-b'",
                "Dining and Drinking > Restaurant", "MEAL");
        jdbc.update("UPDATE places SET category=?, place_role=? WHERE name='edit-it-c'",
                "Travel and Transportation > Lodging > Hotel", "LODGING");
        jdbc.update("UPDATE itinerary_steps SET start_time='15:30', end_time='17:20' WHERE id=?", first);
        jdbc.update("UPDATE itinerary_steps SET start_time='17:30', end_time='18:40' WHERE id=?", dinner);
        jdbc.update("UPDATE itinerary_steps SET start_time='18:59', end_time='19:59' WHERE id=?", hotel);
        Long added = place("edit-it-afternoon", 35.1028, 129.0341, "Arts and Entertainment > Art Museum");
        var original = itineraryService.getItinerary(itineraryId, userId);
        var inserted = itineraryService.addStep(itineraryId, userId, 1, added, original.revision());
        assertThat(inserted.steps()).hasSize(original.steps().size() + 1);
        assertThat(inserted.steps()).filteredOn(s -> s.id().equals(dinner))
                .allMatch(s -> s.startTime().compareTo("17:30") > 0).hasSize(1);
        var restored = itineraryService.undo(itineraryId, userId, inserted.revision());
        assertThat(restored.steps()).isEqualTo(original.steps());
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps()).isEqualTo(original.steps());
        assertThat(jdbc.queryForList("SELECT start_time FROM itinerary_steps WHERE id IN (?, ?) ORDER BY step_order",
                String.class, dinner, hotel)).containsExactly("17:30", "18:59");
    }

    @Test
    void undoDeletedStepRestoresIdentityAndPrivateStateOnlyAtTheCommittedRevision() {
        Long step = stepIdOf("edit-it-a");
        jdbc.update("UPDATE itinerary_steps SET user_notes = '개인 메모' WHERE id=?", step);
        var alt = place("edit-it-view", 35.1030, 129.0340, "Landmarks and Outdoors > Scenic Lookout");
        var optionId = jdbc.queryForObject("""
                INSERT INTO alternative_options (step_id, place_id, option_order)
                VALUES (?, ?, 0) RETURNING id
                """, Long.class, step, alt);
        var original = itineraryService.getItinerary(itineraryId, userId);
        var rows = stored();
        var changed = itineraryService.deleteStep(itineraryId, userId, step, original.revision());
        var changedRows = stored();
        assertThatThrownBy(() -> itineraryService.undo(itineraryId, userId, original.revision()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ITINERARY_VERSION_CONFLICT));
        assertThat(stored()).isEqualTo(changedRows);
        var restored = itineraryService.undo(itineraryId, userId, changed.revision());
        assertThat(restored.revision()).isGreaterThan(changed.revision());
        assertThat(stored()).isEqualTo(rows);
        assertThat(jdbc.queryForObject("SELECT id FROM alternative_options WHERE step_id=? AND place_id=?",
                Long.class, step, alt)).isEqualTo(optionId);
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps()).isEqualTo(original.steps());
        assertThat(restored.forSharing().steps()).allMatch(s -> s.userNotes() == null && s.reservation() == null);
        assertThatThrownBy(() -> itineraryService.undo(itineraryId, userId, restored.revision()))
                .isInstanceOf(BusinessException.class);
        assertThat(events()).containsExactly("DELETE_STEP", "UNDO_STEP");
    }

    @Test
    void staleTabCannotChangeStepsEvenBeforeTheFirstRouteLookup() {
        var seen = itineraryService.getItinerary(itineraryId, userId).revision();
        Long a = stepIdOf("edit-it-a"), b = stepIdOf("edit-it-b"), c = stepIdOf("edit-it-c");
        var current = itineraryService.reorderSteps(itineraryId, userId, 1, List.of(c, a, b), seen);
        assertThat(current.revision()).isGreaterThan(seen);
        assertThat(itineraryService.getItinerary(itineraryId, userId).revision()).isEqualTo(current.revision());
        var rows = stored();
        var history = events();
        List<Runnable> stale = List.of(
                () -> itineraryService.deleteStep(itineraryId, userId, a, seen),
                () -> itineraryService.moveStep(itineraryId, userId, b, 2, seen),
                () -> itineraryService.reorderSteps(itineraryId, userId, 1, List.of(a, b, c), seen),
                () -> itineraryService.selectAlternative(itineraryId, a, 1L, userId, seen),
                () -> itineraryService.addStep(itineraryId, userId, 1, 1L, seen));
        for (var attempt : stale) {
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ITINERARY_VERSION_CONFLICT));
            assertThat(stored()).isEqualTo(rows);
            assertThat(events()).isEqualTo(history);
            assertThat(itineraryRepository.findById(itineraryId).orElseThrow().getVersion()).isEqualTo(current.revision());
        }
        var deleted = itineraryService.deleteStep(itineraryId, userId, a, current.revision());
        assertThat(deleted.revision()).isGreaterThan(current.revision());
        assertThat(itineraryService.getItinerary(itineraryId, userId).revision()).isEqualTo(deleted.revision());
    }

    @Test
    @DisplayName("순서를 바꾸면 하루 시작은 그대로 두고 스텝마다 제 머무는 시간으로 다시 잰다")
    void reorderRetimesKeepingStays() {
        Long a = stepIdOf("edit-it-a");
        Long b = stepIdOf("edit-it-b");
        Long c = stepIdOf("edit-it-c");
        Integer version = itineraryRepository.findById(itineraryId).orElseThrow().getVersion();

        ItineraryResponse res = itineraryService.reorderSteps(itineraryId, userId, 1, List.of(c, a, b));

        List<ItineraryStepResponse> day1 = res.steps().stream().filter(s -> s.dayNumber() == 1).toList();
        assertThat(day1).extracting(ItineraryStepResponse::id).containsExactly(c, a, b);
        assertThat(day1.get(0).startTime()).isEqualTo("10:00");
        assertThat(day1.get(0).endTime()).isEqualTo("11:30");
        assertThat(itineraryRepository.findById(itineraryId).orElseThrow().getVersion()).isGreaterThan(version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RAIL", "BUS"})
    void 검증된_서울_부산_철도와_버스는_200km를_넘어도_편집_후_원본_시간표_근거를_저장한다(String rideMode) {
        Long busan = stepIdOf("edit-it-a");
        Long seoul = stepIdOf("edit-it-b");
        jdbc.update("DELETE FROM itinerary_steps WHERE id = ?", stepIdOf("edit-it-c"));
        jdbc.update("UPDATE places SET latitude = ?, longitude = ? WHERE name = 'edit-it-b'", 37.5559, 126.9716);
        RouteEngine engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.officialRailOrBus(any(), any())).thenAnswer(call -> {
            RouteQuery query = call.getArgument(0);
            var depart = query.departAt().toOffsetDateTime();
            var board = depart.plusMinutes(12);
            var arrive = depart.plusMinutes(160);
            var leg = new RouteLeg(LegMode.valueOf(rideMode), "서울", "부산", query.origin(), query.destination(),
                    board, arrive, 148 * 60, null, null, null, false);
            var source = new RouteSource("direct-gtfs", RouteBasis.OFFICIAL_SCHEDULE, true, "operator fixture", null, null);
            return RouteResult.found("direct-gtfs", List.of(new RouteItinerary(depart, arrive, 160 * 60, 0,
                    List.of(leg), List.of(), source))).withAttempts(List.of(
                    new com.shg.trip.shgtrip.domain.routing.ProviderAttempt("direct-gtfs",
                            com.shg.trip.shgtrip.domain.routing.RouteStatus.FOUND, null, false, "schedule-edition")));
        });
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doReturn(true).when(tripRoutes).editRoutingAllowed(userId);
        doReturn(true).when(tripRoutes).canQueryOfficialRailOrBus(any(), any(), any(), any(), any());
        var routes = new TripRoutes(engine, Clock.systemUTC());
        try {
            doReturn(routes.editSession("KR")).when(tripRoutes).editSession("KR");
            var edited = itineraryService.reorderSteps(itineraryId, userId, 1, List.of(seoul, busan));
            var saved = itineraryService.getItinerary(itineraryId, userId).steps().stream()
                    .filter(step -> busan.equals(step.id())).findFirst().orElseThrow();
            assertThat(edited.steps().stream().filter(step -> busan.equals(step.id())).findFirst().orElseThrow())
                    .isEqualTo(saved);
            assertThat(saved.transportationRoute().basis()).isEqualTo("OFFICIAL_SCHEDULE");
            assertThat(saved.transportationRoute().dataVersion()).isEqualTo("schedule-edition");
            assertThat(saved.transportationRoute().legs()).extracting(TransportRoute.Leg::mode).containsExactly(rideMode);
            assertThat(saved.transportationDuration()).isEqualTo(160);
            assertThat(saved.transportationDistance()).isNull();
            assertThat(saved.travelEstimated()).isFalse();
            verify(engine).officialRailOrBus(any(), any());
            verify(engine, org.mockito.Mockito.never()).route(any(), any());
            assertThat(events()).containsExactly("REORDER");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(routes, "close");
        }
    }

    @Test
    void legacyScheduleRejectsMoveToClosedDay() {
        Long moving = stepIdOf("edit-it-b");
        jdbc.update("UPDATE places SET opening_hours = ? WHERE name = 'edit-it-b'", "수요일: 휴무");

        assertThatThrownBy(() -> itineraryService.moveStep(itineraryId, userId, moving, 2))
                .isInstanceOf(BusinessException.class).hasMessageContaining("휴무일");

        assertThat(stored()).extracting(row -> row.get("day_number")).containsExactly(1, 1, 1, 2);
        assertThat(events()).isEmpty();
    }

    @Test
    void 예약_삭제는_롤백하고_앞_장소를_삭제해도_예약_시각을_보존한다() throws Exception {
        Long bookingStep = stepIdOf("edit-it-b");
        Long placeId = jdbc.queryForObject("SELECT place_id FROM itinerary_steps WHERE id = ?", Long.class,
                bookingStep);
        LocalDate date = LocalDate.of(2027, 3, 2);
        var booking = new VisitReservation(placeId, "테스트 예약", date, LocalTime.of(11, 30), null, 60);
        var rules = new ItineraryRules.Context("normal", "walk", date, 2, null, Map.of(), null,
                "KR", List.of(), List.of(booking));
        var context = new QualityGate.PlanContext(rules, List.of());
        jdbc.update("UPDATE itineraries SET plan_context = CAST(? AS jsonb) WHERE id = ?",
                objectMapper.writeValueAsString(context), itineraryId);

        assertThatThrownBy(() -> itineraryService.deleteStep(itineraryId, userId, bookingStep))
                .isInstanceOf(BusinessException.class).hasMessageContaining("예약");
        assertThat(stored()).hasSize(4);
        assertThat(events()).isEmpty();

        ItineraryResponse changed = itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-a"));
        assertThat(changed.steps()).filteredOn(step -> bookingStep.equals(step.id())).singleElement().satisfies(step -> {
            assertThat(step.startTime()).isEqualTo("11:30");
            assertThat(step.reservation().earliestStart()).isEqualTo(LocalTime.of(11, 30));
            assertThat(step.fixed()).isTrue();
        });
        assertThat(events()).containsExactly("DELETE_STEP");
    }

    @Test
    void realRouteConflictRollsBackEntireEditAndEvent() {
        Long deleting = stepIdOf("edit-it-b");
        jdbc.update("UPDATE places SET category = ?, opening_hours = ? WHERE name = 'edit-it-c'",
                "Arts and Entertainment > Museum", "화요일: 09:00 ~ 13:00");
        jdbc.update("UPDATE itinerary_steps SET start_time = '11:30', end_time = '13:00' WHERE id = ?",
                stepIdOf("edit-it-c"));
        RouteEngine engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.route(any(), any())).thenAnswer(call -> {
            RouteQuery query = call.getArgument(0);
            var depart = query.departAt().toOffsetDateTime();
            var arrive = depart.plusMinutes(90);
            var leg = new RouteLeg(LegMode.WALK, "A", "C", query.origin(), query.destination(), depart, arrive,
                    5_400, 1_500, null, null, false);
            var source = new RouteSource("test-road", RouteBasis.ROAD_NETWORK, false, null, null, null);
            return RouteResult.found("test-road", List.of(new RouteItinerary(depart, arrive, 5_400, 0,
                    List.of(leg), List.of(), source)));
        });
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doReturn(true).when(tripRoutes).editRoutingAllowed(userId);
        doReturn(new TripRoutes(engine, Clock.systemUTC()).editSession("KR")).when(tripRoutes).editSession("KR");

        assertThatThrownBy(() -> itineraryService.deleteStep(itineraryId, userId, deleting))
                .isInstanceOf(BusinessException.class).hasMessageContaining("영업시간");
        assertThat(stored()).hasSize(4);
        assertThat(events()).isEmpty();
        assertThat(stepIdOf("edit-it-b")).isEqualTo(deleting);
    }

    @Test
    void laterEditRecoversAnUnchangedTimedOutLeg() {
        Long destination = stepIdOf("edit-it-b");
        Long from = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-a'", Long.class);
        Long to = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-b'", Long.class);
        var failed = new TransportRoute("ESTIMATED", "DISTANCE_ESTIMATE", "UNAVAILABLE", "otp-kr", null,
                from, to, "2027-03-02T11:00+09:00", null, null, null, List.of(), null, null, null, "timeout");
        jdbc.update("UPDATE itinerary_steps SET transportation_mode = 'WALK', transportation_duration = 15,"
                + " transportation_route = CAST(? AS jsonb) WHERE id = ?", failed.toJson(), destination);
        RouteEngine engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.route(any(), any())).thenAnswer(call -> {
            RouteQuery query = call.getArgument(0);
            var depart = query.departAt().toOffsetDateTime();
            var arrive = depart.plusMinutes(15);
            var leg = new RouteLeg(LegMode.WALK, "A", "B", query.origin(), query.destination(), depart, arrive,
                    900, 650, null, null, false);
            var source = new RouteSource("test-road", RouteBasis.ROAD_NETWORK, false, null, null, null);
            return RouteResult.found("test-road", List.of(new RouteItinerary(depart, arrive, 900, 0,
                    List.of(leg), List.of(), source)));
        });
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doReturn(true).when(tripRoutes).editRoutingAllowed(userId);
        doReturn(new TripRoutes(engine, Clock.systemUTC()).editSession("KR")).when(tripRoutes).editSession("KR");

        var result = itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-c"));

        assertThat(result.steps()).filteredOn(step -> destination.equals(step.id())).singleElement().satisfies(step -> {
            assertThat(step.transportationRoute().status()).isEqualTo("FOUND");
            assertThat(step.transportationRoute().departAt()).startsWith("2027-03-02T11:00");
        });
        verify(engine).route(any(), any());
        assertThat(events()).containsExactly("DELETE_STEP");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CAR", "WALK"})
    void 편집_후_도로_형상과_거리와_소요시간을_다시_읽는다(String mode) {
        // 부산 고정 좌표의 Valhalla 3.9.3 응답 재생
        boolean car = mode.equals("CAR");
        String shape = car ? "{zj}aAcjmbuFh@fOyEb@iq@rFyq@pCmd@H~@_t@J}Ht@uk@p@ch@`@uZGiC[gP[qNc@uTsQY}M[{\\cBwAGqBc@eO}Cu]_B_M{@YmF"
                : "irk}aA}robuFsCrA}ByLMeBzC}EbMoIdEeCfA}HqE}OoDsS_CgT_Ei\\uDwSio@bM_V`Cmc@`CsQY}M[{\\cBwAGqBc@eO}Cu]_B_M{@YmF";
        int seconds = car ? 210 : 513;
        int meters = car ? 871 : 713;
        Long destination = stepIdOf("edit-it-b");
        Long from = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-a'", Long.class);
        Long to = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-b'", Long.class);
        var failed = new TransportRoute("ESTIMATED", "DISTANCE_ESTIMATE", "UNAVAILABLE", "otp-kr", null,
                from, to, "2027-03-02T11:00+09:00", null, null, null, List.of(), null, null, null, "timeout");
        jdbc.update("UPDATE itinerary_steps SET transportation_mode = ?, transportation_duration = 15,"
                + " transportation_route = CAST(? AS jsonb) WHERE id = ?", mode, failed.toJson(), destination);
        RouteEngine engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.route(any(), any())).thenAnswer(call -> {
            RouteQuery query = call.getArgument(0);
            var depart = query.departAt().toOffsetDateTime();
            var arrive = depart.plusSeconds(seconds);
            var leg = new RouteLeg(LegMode.valueOf(mode), "A", "B", query.origin(), query.destination(), depart, arrive,
                    seconds, meters, null, null, false, false, null, null, null, shape);
            var source = new RouteSource("test-road", RouteBasis.ROAD_NETWORK, false, null, null, null);
            return RouteResult.found("test-road", List.of(new RouteItinerary(depart, arrive, seconds, 0,
                    List.of(leg), List.of(), source)));
        });
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doReturn(true).when(tripRoutes).editRoutingAllowed(userId);
        doReturn(new TripRoutes(engine, Clock.systemUTC()).editSession("KR")).when(tripRoutes).editSession("KR");

        var result = itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-c"));

        assertThat(result.steps()).filteredOn(step -> destination.equals(step.id())).singleElement().satisfies(step -> {
            assertThat(step.transportationRoute().status()).isEqualTo("FOUND");
            assertThat(step.transportationRoute().departAt()).startsWith("2027-03-02T11:00");
        });
        var reloaded = itineraryService.getItinerary(itineraryId, userId).steps().stream()
                .filter(step -> destination.equals(step.id())).findFirst().orElseThrow();
        var stored = reloaded.transportationRoute().legs().getFirst();
        assertThat(stored.polyline6()).isEqualTo(shape);
        assertThat(stored.distanceMeters()).isEqualTo(meters);
        assertThat(stored.durationSeconds()).isEqualTo(seconds);
        assertThat(reloaded.transportationDuration()).isEqualTo((seconds + 59) / 60);
        assertThat(reloaded.transportationDistance()).isEqualByComparingTo(car ? "0.87" : "0.71");
        verify(engine).route(any(), any());
        assertThat(events()).containsExactly("DELETE_STEP");
    }

    @Test
    void 환승_편집_후_도보와_전철_형상이_같은_순서로_저장된다() {
        Long destination = stepIdOf("edit-it-b");
        Long from = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-a'", Long.class);
        Long to = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-b'", Long.class);
        var failed = new TransportRoute("ESTIMATED", null, "UNAVAILABLE", "otp-kr", null,
                from, to, "2027-03-02T11:00+09:00", null, null, null, List.of(), null, null, null, "timeout");
        jdbc.update("UPDATE itinerary_steps SET transportation_mode = 'SUBWAY', transportation_duration = 15,"
                + " transportation_route = CAST(? AS jsonb) WHERE id = ?", failed.toJson(), destination);
        RouteEngine engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.route(any(), any())).thenAnswer(call -> {
            RouteQuery query = call.getArgument(0);
            var depart = query.departAt().toOffsetDateTime();
            var arrive = depart.plusMinutes(7);
            var p = new com.shg.trip.shgtrip.domain.routing.GeoPoint(35.102, 129.033);
            var q = new com.shg.trip.shgtrip.domain.routing.GeoPoint(35.104, 129.034);
            var shape = "??gEgE";
            var access = new RouteLeg(LegMode.WALK, "출발", "역 A", query.origin(), p, depart, depart.plusMinutes(1),
                    60, 120, null, null, false, false, null, null, null, shape);
            var line = new RouteLeg(LegMode.SUBWAY, "역 A", "역 B", p, q, depart.plusMinutes(2), depart.plusMinutes(6),
                    240, 450, "1호선", "운영기관", false, false, null, null, null, shape);
            var egress = new RouteLeg(LegMode.WALK, "역 B", "도착", q, query.destination(), depart.plusMinutes(6), arrive,
                    60, 80, null, null, false, false, null, null, null, shape);
            var source = new RouteSource("otp-kr", RouteBasis.GTFS_SCHEDULE, true, "fixture", null, null);
            return RouteResult.found("otp-kr", List.of(new RouteItinerary(depart, arrive, 420, 0,
                    List.of(access, line, egress), List.of(), source)));
        });
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doReturn(true).when(tripRoutes).editRoutingAllowed(userId);
        doReturn(new TripRoutes(engine, Clock.systemUTC()).editSession("KR")).when(tripRoutes).editSession("KR");
        itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-c"));
        var reloaded = itineraryService.getItinerary(itineraryId, userId).steps().stream()
                .filter(step -> destination.equals(step.id())).findFirst().orElseThrow();
        assertThat(reloaded.transportationRoute().basis()).isEqualTo("GTFS_SCHEDULE");
        assertThat(reloaded.transportationRoute().legs()).extracting(TransportRoute.Leg::mode)
                .containsExactly("WALK", "SUBWAY", "WALK");
        assertThat(reloaded.transportationRoute().legs()).extracting(TransportRoute.Leg::polyline6)
                .containsOnly("??gEgE");
        assertThat(reloaded.transportationDuration()).isEqualTo(7);
        assertThat(reloaded.transportationDistance()).isEqualByComparingTo("0.65");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 앞_구간을_유지하는_편집은_만료된_근거만_다시_조회한다(boolean expired) {
        Long destination = stepIdOf("edit-it-b");
        Long from = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-a'", Long.class);
        Long to = jdbc.queryForObject("SELECT id FROM places WHERE name = 'edit-it-b'", Long.class);
        var saved = new TransportRoute("ESTIMATED", "ROAD_NETWORK", "FOUND", "test-road", null,
                from, to, "2027-03-02T11:00+09:00", "2027-03-02T11:15+09:00", null, 0, List.of(), null,
                null, Instant.now().plusSeconds(expired ? -60 : 600).toString(), "saved road");
        jdbc.update("UPDATE itinerary_steps SET transportation_mode = 'WALK', transportation_duration = 15,"
                + " transportation_route = CAST(? AS jsonb) WHERE id = ?", saved.toJson(), destination);
        Long nextDay = stepIdOf("edit-it-d");
        var engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.route(any(), any())).thenAnswer(call -> {
            RouteQuery query = call.getArgument(0);
            var depart = query.departAt().toOffsetDateTime();
            var arrive = depart.plusMinutes(15);
            var leg = new RouteLeg(LegMode.WALK, null, null, query.origin(), query.destination(), depart, arrive,
                    900, 650, null, null, false);
            var source = new RouteSource("test-road", RouteBasis.ROAD_NETWORK, false, null, null, null);
            return RouteResult.found("test-road", List.of(new RouteItinerary(depart, arrive, 900, 0,
                    List.of(leg), List.of(), source)));
        });
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doReturn(true).when(tripRoutes).editRoutingAllowed(userId);
        var router = new TripRoutes(engine, Clock.systemUTC());
        try {
            doReturn(router.editSession("KR")).when(tripRoutes).editSession("KR");

            var result = itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-c"));

            assertThat(result.steps()).filteredOn(step -> destination.equals(step.id())).singleElement()
                    .satisfies(step -> assertThat(step.transportationRoute().status()).isEqualTo("FOUND"));
            verify(engine, times(expired ? 1 : 0)).route(any(), any());
            assertThat(jdbc.queryForMap("SELECT day_number, start_time FROM itinerary_steps WHERE id = ?", nextDay))
                    .containsEntry("day_number", 2).containsEntry("start_time", "10:00");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(router, "close");
        }
    }

    @Test
    @DisplayName("연박 숙소를 대안으로 바꾸면 이어진 밤이 모두 그 숙소가 되고 다음 날 첫 구간은 새 숙소에서 잰다")
    void lodgingChangeCoversWholeStay() {
        jdbc.update("UPDATE itineraries SET end_date = start_date + 2 WHERE id = ?", itineraryId);
        Long hotel = place("edit-it-hotel", 35.1000, 129.0300, "Travel and Transportation > Lodging > Hotel");
        Long other = place("edit-it-hotel-far", 35.1600, 129.1600, "Travel and Transportation > Lodging > Hotel");
        jdbc.update("UPDATE places SET place_role = 'LODGING' WHERE id IN (?, ?)", hotel, other);
        jdbc.update("UPDATE itinerary_steps SET step_order = step_order + 1 WHERE itinerary_id = ? AND day_number = 2",
                itineraryId);
        Long night1 = stepAt(1, 3, hotel, "15:00", "15:30");
        Long night2 = stepAt(2, 5, hotel, "12:00", "12:30");
        stepAt(3, 6, place("edit-it-e", 35.1050, 129.0350, "Landmarks and Outdoors > Scenic Lookout"), "10:00", "11:00");
        Long alt = jdbc.queryForObject("""
                INSERT INTO alternative_options (step_id, place_id, option_order, generated_at, created_at, updated_at)
                VALUES (?, ?, 1, now(), now(), now()) RETURNING id
                """, Long.class, night1, other);

        ItineraryResponse res = itineraryService.selectAlternative(itineraryId, night1, alt, userId);

        assertThat(res.steps().stream().filter(x -> x.id().equals(night1) || x.id().equals(night2)))
                .extracting(x -> x.place().name()).containsExactly("edit-it-hotel-far", "edit-it-hotel-far");
        ItineraryStepResponse day3First = res.steps().stream().filter(x -> x.dayNumber() == 3).findFirst().orElseThrow();
        Integer fromFar = jdbc.queryForObject("SELECT transportation_duration FROM itinerary_steps WHERE id = ?",
                Integer.class, day3First.id());
        assertThat(fromFar).as("먼 숙소에서 나서는 구간").isGreaterThan(10);
        assertThat(day3First.startTime()).as("원래 출발 09:55에 새 숙소에서 출발")
                .isEqualTo(java.time.LocalTime.of(9, 55).plusMinutes(fromFar).toString());
    }

    @Test
    @DisplayName("대안 선택 후 필수 방문을 빠뜨린 재생성이 거부돼도 저장된 장소·시각·버전과 편집 기록이 유지된다")
    void failedRegenerationKeepsTheEditedTrip() {
        Long step = stepIdOf("edit-it-b");
        Long old = jdbc.queryForObject("SELECT place_id FROM itinerary_steps WHERE id = ?", Long.class, step);
        String category = "Landmarks and Outdoors > Scenic Lookout";
        Long replacement = place("edit-it-replacement", 35.1052, 129.0352, category);
        Long mustVisit = place("edit-it-required", 35.1091, 129.0342, category);
        Long alternative = jdbc.queryForObject("""
                INSERT INTO alternative_options (step_id, place_id, option_order, generated_at, created_at, updated_at)
                VALUES (?, ?, 1, now(), now(), now()) RETURNING id
                """, Long.class, step, replacement);
        itineraryService.selectAlternative(itineraryId, step, alternative, userId);
        var original = itineraryRepository.findById(itineraryId).orElseThrow();
        var before = itineraryService.getItinerary(itineraryId, userId).steps();
        assertThat(stepIdOf("edit-it-replacement")).isEqualTo(step);

        LocalDate start = original.getStartDate();
        var revision = new SavedTripRevision(itineraryId, original.getVersion(), List.of(
                new SavedTripRevision.Visit(start, replacement, "edit-it-replacement", "11:30", true)),
                Map.of(old, "edit-it-b"));
        var input = new EnrichedInput("부산", List.of(), List.of(), "normal", "walk", null, start,
                start.plusDays(1), null, null, List.of(replacement, mustVisit));
        var place = new PlaceData("edit-it-replacement", "주소", category, "Busan", "KR", null, null, replacement, null);
        var proposal = new ItineraryData("변경안", "부산", null, List.of(),
                List.of(new StepData(0, 1, "11:30", "12:30", place, List.of(), null, null, null, null, null, null)));
        var rules = new ItineraryRules.Context("normal", "walk", start, 2, null, Map.of(mustVisit, "edit-it-required"));
        var context = new QualityGate.PlanContext(rules, List.of());
        assertThatThrownBy(() -> saveHelper.save(proposal, input, userId, null, context, revision))
                .isInstanceOfSatisfying(QualityGate.Rejected.class, failure ->
                        assertThat(failure.verdict().violations()).extracting(ItineraryRules.Violation::rule)
                                .contains(ItineraryRules.Rule.WANT_MISSING));

        assertThat(itineraryRepository.findById(itineraryId).orElseThrow().getVersion()).isEqualTo(original.getVersion());
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps()).isEqualTo(before);
        assertThat(events()).containsExactly("SELECT_ALTERNATIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM itineraries WHERE user_id = ?", Long.class, userId)).isOne();
    }

    private Long stepAt(int day, int order, Long placeId, String start, String end) {
        return jdbc.queryForObject("""
                INSERT INTO itinerary_steps (itinerary_id, step_order, day_number, start_time, end_time, place_id,
                                             transportation_mode, transportation_duration)
                VALUES (?, ?, ?, ?, ?, ?, 'WALK', 5) RETURNING id
                """, Long.class, itineraryId, order, day, start, end, placeId);
    }

    private Long place(String name, double lat, double lng, String category) {
        return jdbc.queryForObject("""
                INSERT INTO places (name, address, latitude, longitude, category, region, country, active)
                VALUES (?, ?, ?, ?, ?, 'Busan', 'KR', true) RETURNING id
                """, Long.class, name, name + " 주소", lat, lng, category);
    }

    private void step(int day, int order, String name, double lat, double lng, String start, String end) {
        Long placeId = place(name, lat, lng, "Landmarks and Outdoors > Scenic Lookout");
        jdbc.update("""
                INSERT INTO itinerary_steps (itinerary_id, step_order, day_number, start_time, end_time, place_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, itineraryId, order, day, start, end, placeId);
    }

    private Long stepIdOf(String placeName) {
        return jdbc.queryForObject("SELECT s.id FROM itinerary_steps s JOIN places p ON p.id = s.place_id "
                + "WHERE s.itinerary_id = ? AND p.name = ?", Long.class, itineraryId, placeName);
    }

    private List<Map<String, Object>> stored() {
        return jdbc.queryForList("SELECT step_order, day_number FROM itinerary_steps WHERE itinerary_id = ? "
                + "ORDER BY step_order", itineraryId);
    }

    private List<String> events() {
        return jdbc.queryForList("SELECT type FROM itinerary_edit_events WHERE itinerary_id = ? ORDER BY id",
                String.class, itineraryId);
    }

    @Test
    void lunchSwapKeepsAnUnchangedEveningVisitAndItsConnection() throws Exception {
        String dining = "Dining and Drinking > Restaurant";
        long lunch = stepIdOf("edit-it-b");
        jdbc.update("UPDATE places SET category=? WHERE id=(SELECT place_id FROM itinerary_steps WHERE id=?)", dining, lunch);
        jdbc.update("UPDATE itinerary_steps SET start_time='12:35', end_time='14:05' WHERE id=?", stepIdOf("edit-it-c"));
        jdbc.update("UPDATE itinerary_steps SET step_order=4 WHERE id=?", stepIdOf("edit-it-d"));
        Long view = place("edit-it-night", 35.112, 129.042, "Landmarks and Outdoors > Beach");
        long night = stepAt(1, 3, view, "17:07", "18:07");
        jdbc.update("UPDATE itinerary_steps SET transportation_duration=13 WHERE id=?", night);
        Long restaurant = place("edit-it-other", 35.1049, 129.0352, dining);
        Long option = alternative(lunch, restaurant);
        var preview = itineraryService.previewAlternative(itineraryId, lunch, option, userId);
        assertThat(preview.blockedReason()).isNull();
        assertThat(events()).isEmpty();
        var next = itineraryService.selectAlternative(itineraryId, lunch, option, userId);
        assertThat(next.steps()).filteredOn(s -> night == s.id()).singleElement().satisfies(v -> {
            assertThat(v.startTime()).isEqualTo("17:07");
            assertThat(v.endTime()).isEqualTo("18:07");
            assertThat(v.transportationDuration()).isEqualTo(13);
        });
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps())
                .usingRecursiveComparison()
                .withComparatorForType(java.math.BigDecimal::compareTo, java.math.BigDecimal.class)
                .isEqualTo(next.steps());
    }

    @Test
    void previewChecksOpeningAtProjectedTimeAndDoesNotWriteToTheOriginal() {
        Long lunch = stepIdOf("edit-it-b");
        Long other = place("edit-it-late", 35.1051, 129.0351, "Dining and Drinking > Restaurant");
        jdbc.update("UPDATE places SET opening_hours = ? WHERE id = ?", "화요일: 12:00~14:00", other);
        Long option = alternative(lunch, other);
        var before = stored();
        var preview = itineraryService.previewAlternative(itineraryId, lunch, option, userId);
        assertThat(preview.openAtTime()).isTrue();
        assertThat(preview.blockedReason()).isNull();
        assertThat(stored()).isEqualTo(before);
        assertThat(events()).isEmpty();
        var result = itineraryService.selectAlternative(itineraryId, lunch, option, userId);
        assertThat(result.steps().get(1).startTime()).isEqualTo("12:00");
        assertThat(result.steps().get(1).endTime()).isEqualTo("13:00");
    }

    @Test
    void reorderingEarlierVisitsKeepsTheEveningWaitOnTheUnchangedVisit() {
        Long last = stepIdOf("edit-it-c");
        jdbc.update("UPDATE itinerary_steps SET start_time='18:30', end_time='20:00' WHERE id=?", last);
        var result = itineraryService.reorderSteps(itineraryId, userId, 1,
                List.of(stepIdOf("edit-it-b"), stepIdOf("edit-it-a"), last));
        assertThat(result.steps().get(2).startTime()).isEqualTo("18:30");
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps().get(2).endTime()).isEqualTo("20:00");
    }

    @Test
    void missingRequiredVisitRollsBackTheEditAndEvent() throws Exception {
        Long step = stepIdOf("edit-it-b");
        Long id = jdbc.queryForObject("SELECT place_id FROM itinerary_steps WHERE id = ?", Long.class, step);
        var rules = new ItineraryRules.Context("normal", "walk", LocalDate.of(2027, 3, 2), 2,
                null, Map.of(id, "전시"), null, "KR", List.of(), List.of());
        jdbc.update("UPDATE itineraries SET plan_context = CAST(? AS jsonb) WHERE id = ?",
                objectMapper.writeValueAsString(new QualityGate.PlanContext(rules, List.of())), itineraryId);
        var before = stored();
        assertThatThrownBy(() -> itineraryService.deleteStep(itineraryId, userId, step))
                .isInstanceOf(BusinessException.class).hasMessageContaining("필수 조건");
        assertThat(stored()).isEqualTo(before);
        assertThat(events()).isEmpty();
    }

    private long alternative(long step, long place) {
        return jdbc.queryForObject("""
                INSERT INTO alternative_options (step_id, place_id, option_order, generated_at, created_at, updated_at)
                VALUES (?, ?, 1, now(), now(), now()) RETURNING id
                """, Long.class, step, place);
    }

    @Test
    void anOldAlternativeCannotIntroduceAMergedOrInactivePlace() {
        long step = stepIdOf("edit-it-b");
        long target = place("edit-it-replaced", 35.1051, 129.0351, "Museum");
        long option = alternative(step, target);
        jdbc.update("UPDATE places SET merged_into_id=(SELECT place_id FROM itinerary_steps WHERE id=?), "
                + "merge_relation='SAME' WHERE id=?", step, target);
        assertThatThrownBy(() -> itineraryService.previewAlternative(itineraryId, step, option, userId))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> itineraryService.selectAlternative(itineraryId, step, option, userId))
                .isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE places SET merged_into_id=NULL, merge_relation=NULL, active=false WHERE id=?", target);
        assertThatThrownBy(() -> itineraryService.selectAlternative(itineraryId, step, option, userId))
                .isInstanceOf(BusinessException.class);
        assertThat(stepIdOf("edit-it-b")).isEqualTo(step);
        assertThat(events()).isEmpty();
    }

    @Test
    void previewAndWriteRejectAnotherOwnerAndAnOptionBelongingToAnotherStep() {
        long step = stepIdOf("edit-it-b");
        long other = stepIdOf("edit-it-c");
        long option = alternative(step, place("edit-it-other", 35.1051, 129.0351, "Museum"));
        assertThatThrownBy(() -> itineraryService.previewAlternative(itineraryId, step, option, userId + 1))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> itineraryService.selectAlternative(itineraryId, step, option, userId + 1))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> itineraryService.selectAlternative(itineraryId, other, option, userId))
                .isInstanceOf(BusinessException.class);
        assertThat(events()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"edit", "finalize", "delete", "preview"})
    void aDelayedRouteCannotOverwriteANewerDecision(String action) throws Exception {
        long step = stepIdOf("edit-it-b");
        long option = alternative(step, place("edit-it-delayed", 35.1051, 129.0351, "Museum"));
        var released = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doReturn(new TripRoutes(mock(RouteEngine.class), Clock.systemUTC()).editSession("KR"))
                .when(tripRoutes).editSession("KR");
        doReturn(true).when(tripRoutes).editRoutingEnabled();
        doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive()).isFalse();
            released.countDown();
            assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            return action.equals("preview");
        }).when(tripRoutes).editRoutingAllowed(userId);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var slow = executor.submit(() -> {
                try {
                    if (action.equals("preview")) itineraryService.previewAlternative(itineraryId, step, option, userId);
                    else itineraryService.selectAlternative(itineraryId, step, option, userId);
                    return null;
                } catch (BusinessException e) {
                    return e.getErrorCode();
                }
            });
            try {
                assertThat(released.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(events()).isEmpty();
                tx.executeWithoutResult(s -> jdbc.queryForObject(
                        "SELECT id FROM itineraries WHERE id=? FOR UPDATE NOWAIT", Long.class, itineraryId));
                switch (action) {
                    case "delete" -> itineraryService.deleteItinerary(itineraryId, userId);
                    case "edit" -> {
                        doReturn(false).when(tripRoutes).editRoutingEnabled();
                        itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-c"));
                    }
                    default -> itineraryService.finalizeItinerary(itineraryId, userId);
                }
            } finally {
                resume.countDown();
            }
            assertThat(slow.get(10, TimeUnit.SECONDS)).isEqualTo(action.equals("delete")
                    ? ErrorCode.ITINERARY_NOT_FOUND : ErrorCode.ITINERARY_VERSION_CONFLICT);
            assertThat(events()).containsExactly(switch (action) {
                case "delete" -> "DELETE_ITINERARY";
                case "edit" -> "DELETE_STEP";
                default -> "FINALIZE";
            });
            assertThat(stepIdOf("edit-it-b")).isEqualTo(step);
        }
    }

    @Test
    void movingDinnerUsesTheEveningAndNeverReturnsStaleStoryOrLosesPersonalNotes() {
        Long restaurant = place("edit-it-dinner", 35.1584, 129.1604,
                "Dining and Drinking > Restaurant > Korean Restaurant");
        Long moving = stepAt(1, 4, restaurant, "18:14", "19:24");
        Long evening = place("edit-it-evening", 35.1586, 129.1607, "Landmarks and Outdoors > Scenic Lookout");
        Long view = stepAt(2, 5, evening, "20:00", "21:00");
        String story = "전망대에서 항구를 볼 수 있습니다.";
        jdbc.update("UPDATE places SET description = ? WHERE id = ?", story, evening);
        jdbc.update("UPDATE itinerary_steps SET notes = ? WHERE id = ?", story, view);
        jdbc.update("UPDATE itinerary_steps SET notes = ?, user_notes = ? WHERE id = ?",
                "첫날 저녁에는 다음 장소의 메뉴를 맛보세요.", "예약 번호 메모", moving);
        jdbc.update("UPDATE places SET description = ? WHERE id = ?", "직접 만든 두부를 파는 곳입니다.", restaurant);

        var saved = itineraryService.moveStep(itineraryId, userId, moving, 2);
        var read = itineraryService.getItinerary(itineraryId, userId);
        assertThat(read.steps()).usingRecursiveComparison()
                .withComparatorForType(java.math.BigDecimal::compareTo, java.math.BigDecimal.class)
                .isEqualTo(saved.steps());
        assertThat(read.qualityNotices()).isEqualTo(saved.qualityNotices());
        assertThat(read.steps()).filteredOn(s -> s.id().equals(view)).singleElement().satisfies(s -> {
            assertThat(s.startTime()).isEqualTo("20:00");
            assertThat(s.notes()).isEqualTo(story);
        });
        assertThat(read.steps()).filteredOn(s -> s.id().equals(moving)).singleElement().satisfies(s -> {
            assertThat(s.dayNumber()).isEqualTo(2);
            assertThat(s.startTime()).isEqualTo("18:14");
            assertThat(s.endTime()).isEqualTo("19:24");
            assertThat(s.notes()).isNull();
            assertThat(s.userNotes()).isEqualTo("예약 번호 메모");
            assertThat(s.place().description()).contains("두부");
        });
    }

    @Test
    void draggingLunchToTheFrontDoesNotTurnItIntoBreakfast() {
        Long lunch = stepIdOf("edit-it-b");
        jdbc.update("UPDATE places SET category=? WHERE name='edit-it-b'",
                "Dining and Drinking > Restaurant > Korean Restaurant");
        var result = itineraryService.reorderSteps(itineraryId, userId, 1,
                List.of(lunch, stepIdOf("edit-it-a"), stepIdOf("edit-it-c")));
        assertThat(result.steps().getFirst().startTime()).isEqualTo("11:30");
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps().getFirst().startTime()).isEqualTo("11:30");
    }

    @Test
    void movingLunchReportsBothDaysAndRecomputesNoticesOnRemoval() throws Exception {
        var rules = new ItineraryRules.Context("normal", "walk", LocalDate.of(2027, 3, 2), 2,
                null, Map.of(), null, "KR", List.of(), List.of());
        jdbc.update("UPDATE itineraries SET plan_context = CAST(? AS jsonb) WHERE id = ?",
                objectMapper.writeValueAsString(new QualityGate.PlanContext(rules, List.of("고정 안내"))), itineraryId);
        step(2, 4, "edit-it-e", 35.1581, 129.1601, "11:30", "12:30");
        jdbc.update("UPDATE places SET category=? WHERE name IN ('edit-it-b','edit-it-e')",
                "Dining and Drinking > Restaurant > Korean Restaurant");
        jdbc.update("UPDATE places SET latitude=35.1579, longitude=129.1601 WHERE name='edit-it-b'");
        Long lunch = stepIdOf("edit-it-b");
        var moved = itineraryService.moveStep(itineraryId, userId, lunch, 2);
        assertThat(moved.qualityNotices()).contains("고정 안내")
                .anyMatch(n -> n.startsWith("1일차에 점심 식사가 없어요"))
                .anyMatch(n -> n.startsWith("2일차 점심 시간대에 식당 방문이 여러 번"));
        assertThat(itineraryService.getItinerary(itineraryId, userId).qualityNotices()).isEqualTo(moved.qualityNotices());
        var removed = itineraryService.deleteStep(itineraryId, userId, lunch);
        assertThat(removed.qualityNotices()).contains("고정 안내").noneMatch(n -> n.contains("여러 번"));
        assertThat(itineraryService.getItinerary(itineraryId, userId).qualityNotices()).isEqualTo(removed.qualityNotices());
    }

    @Test
    void removingPrecedingStopProtectsLunchEvenWhenThereWasNoSlack() {
        jdbc.update("UPDATE places SET category=? WHERE name='edit-it-b'",
                "Dining and Drinking > Restaurant > Korean Restaurant");
        jdbc.update("UPDATE itinerary_steps SET transportation_duration=30 WHERE id=?", stepIdOf("edit-it-b"));
        var saved = itineraryService.deleteStep(itineraryId, userId, stepIdOf("edit-it-a"));
        assertThat(saved.steps().getFirst().startTime()).isEqualTo("11:30");
        assertThat(itineraryService.getItinerary(itineraryId, userId).steps().getFirst().startTime()).isEqualTo("11:30");
    }

    @Test
    void movingRequiredMiddayVisitRollsBackBothDaysWithOriginalIdentityAndHistory() throws Exception {
        Long stepId = stepIdOf("edit-it-b");
        Long id = jdbc.queryForObject("SELECT place_id FROM itinerary_steps WHERE id = ?", Long.class, stepId);
        var want = new TripConditions.Want("첫날 점심에 전시관", null, List.of("전시관"), null,
                TripConditions.Reach.PLACEABLE, true, false, List.of(), List.of(), java.util.Set.of(id), true, null,
                false, new TripConditions.Intent("visit-1", TripConditions.Intent.Origin.SELECTED_PLACE,
                TripConditions.Intent.Action.VISIT, "전시관", "전시관", List.of(), null, null,
                new TripConditions.VisitScope(java.util.Set.of(1), false, 1, null, false, null, null, 660, 900)));
        var conditions = new TripConditions(List.of(want), Map.of(), List.of(), false, "walk", null, null,
                "normal", java.util.Set.of(id));
        var rules = new ItineraryRules.Context("normal", "walk", LocalDate.of(2027, 3, 2), 2,
                null, Map.of(), conditions, "KR", List.of(), List.of());
        jdbc.update("UPDATE itineraries SET plan_context = CAST(? AS jsonb) WHERE id = ?",
                objectMapper.writeValueAsString(new QualityGate.PlanContext(rules, List.of())), itineraryId);
        var before = stored();
        var read = itineraryService.getItinerary(itineraryId, userId);
        assertThatThrownBy(() -> itineraryService.moveStep(itineraryId, userId, stepId, 2))
                .isInstanceOf(BusinessException.class).hasMessageContaining("필수");
        assertThat(stored()).isEqualTo(before);
        assertThat(events()).isEmpty();
        var after = itineraryService.getItinerary(itineraryId, userId);
        assertThat(after.steps()).isEqualTo(read.steps());
        assertThat(after.qualityNotices()).isEqualTo(read.qualityNotices());
    }
}
