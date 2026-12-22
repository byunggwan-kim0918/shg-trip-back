package com.shg.trip.shgtrip.domain.itinerary.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.BudgetComparison;
import com.shg.trip.shgtrip.domain.itinerary.dto.AlternativePreviewResponse;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryResponse;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryStepResponse;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryEditEvent;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.itinerary.repository.GenerationTraceRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryEditEventRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F3 스텝 재정렬/삭제 로직 단위 테스트.
 * findAndVerifyOwner(레포)와 EntityManager.flush()만 목킹하고, stepOrder 재배정·이동 재계산·검증을 확인한다.
 */
@ExtendWith(MockitoExtension.class)
class ItineraryServiceTest {

    @Mock private ItineraryRepository itineraryRepository;
    @Mock private PlaceRepository placeRepository;
    @Mock private GenerationTraceRepository generationTraceRepository;
    @Mock private ItineraryEditEventRepository editEventRepository;
    @Mock private EntityManager entityManager;
    @Mock private com.shg.trip.shgtrip.domain.planning.service.QualityGate qualityGate;
    @Mock private com.shg.trip.shgtrip.domain.place.enrich.PromotedPlaceEnricher placeEnricher;
    @Mock private com.shg.trip.shgtrip.domain.planning.service.TripRoutes tripRoutes;
    @Mock private com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader placeFactsReader;
    @Mock private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @InjectMocks private ItineraryService itineraryService;

    private static final Long ITINERARY_ID = 1L;
    private static final Long USER_ID = 100L;

    private Itinerary itinerary;

    @BeforeEach
    void setUp() {
        // @RequiredArgsConstructor로 생성자 주입되면 @InjectMocks가 @PersistenceContext 필드를 건드리지 않으므로 직접 주입
        ReflectionTestUtils.setField(itineraryService, "entityManager", entityManager);
        org.mockito.Mockito.lenient().when(tripRoutes.editSession(org.mockito.ArgumentMatchers.any()))
                .thenReturn(com.shg.trip.shgtrip.domain.planning.service.TripRoutes.estimatesOnly("KR"));
        org.mockito.Mockito.lenient().when(transactionTemplate.execute(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.<org.springframework.transaction.support.TransactionCallback<?>>getArgument(0)
                        .doInTransaction(null));

        // Day1: A(0) B(1) C(2), Day2: D(3) E(4), Day3: F(5) 단일
        List<ItineraryStep> steps = new ArrayList<>(List.of(
                step(10L, 1, 0, "제주공항", 33.510, 126.491),
                step(11L, 1, 1, "카페", 33.450, 126.560),
                step(12L, 1, 2, "오름", 33.400, 126.600),
                step(20L, 2, 3, "호텔", 33.480, 126.500),
                step(21L, 2, 4, "해변", 33.240, 126.410),
                step(30L, 3, 5, "박물관", 33.500, 126.530)
        ));
        itinerary = Itinerary.builder()
                .id(ITINERARY_ID)
                .version(1)
                .userId(USER_ID)
                .title("제주 여행")
                .destination("제주")
                .startDate(LocalDate.of(2026, 8, 1))
                .endDate(LocalDate.of(2026, 8, 3))
                .steps(steps)
                .build();
        steps.forEach(s -> s.setItinerary(itinerary));
    }

    private ItineraryStep step(long id, int day, int order, String name, double lat, double lng) {
        Place place = Place.builder()
                .id(id * 10)
                .name(name).address(name + " 주소")
                .latitude(BigDecimal.valueOf(lat)).longitude(BigDecimal.valueOf(lng))
                .category("관광").region("제주").country("Korea")
                .build();
        return ItineraryStep.builder()
                .id(id).dayNumber(day).stepOrder(order)
                // order마다 시각이 달라 다시 잰 시각과 원래 시각이 구분된다.
                .startTime(String.format("%02d:00", 9 + order)).endTime(String.format("%02d:00", 10 + order))
                .place(place)
                .transportationMode("WALK")            // 초기값 있음 → 재계산 후 첫 스텝이 null 되는지 확인
                .transportationDuration(10)
                .build();
    }

    private void mockFind() {
        when(itineraryRepository.findByIdWithDetails(ITINERARY_ID)).thenReturn(Optional.of(itinerary));
        lenient().when(itineraryRepository.findByIdForUpdate(ITINERARY_ID)).thenReturn(Optional.of(itinerary));
    }

    private ItineraryEditEvent onlyEvent() {
        ArgumentCaptor<ItineraryEditEvent> captor = ArgumentCaptor.forClass(ItineraryEditEvent.class);
        verify(editEventRepository).save(captor.capture());
        return captor.getValue();
    }

    private Map<Long, ItineraryStepResponse> byId(ItineraryResponse res) {
        return res.steps().stream().collect(java.util.stream.Collectors.toMap(ItineraryStepResponse::id, s -> s));
    }

    @Test
    @DisplayName("일정을 삭제하면 요청 문장이 담긴 생성 기록도 함께 지운다")
    void deletesGenerationTraceWithItinerary() {
        mockFind();

        itineraryService.deleteItinerary(ITINERARY_ID, USER_ID);

        assertThat(itinerary.isDeleted()).isTrue();
        verify(generationTraceRepository).deleteByItineraryId(ITINERARY_ID);
    }

    // ── reorder ──

    @Test
    @DisplayName("같은 day 내 재정렬: 점유 슬롯을 새 순서로 재배정하고 다른 day는 불변")
    void reordersWithinDay() {
        mockFind();
        // Day1 [A,B,C] → [C,A,B]
        ItineraryResponse res = itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 10L, 11L));

        var m = byId(res);
        assertThat(m.get(12L).stepOrder()).isEqualTo(0); // C
        assertThat(m.get(10L).stepOrder()).isEqualTo(1); // A
        assertThat(m.get(11L).stepOrder()).isEqualTo(2); // B
        // Day2/Day3 불변
        assertThat(m.get(20L).stepOrder()).isEqualTo(3);
        assertThat(m.get(21L).stepOrder()).isEqualTo(4);
        assertThat(m.get(30L).stepOrder()).isEqualTo(5);
    }

    @Test
    @DisplayName("재정렬 후 첫 스텝 교통정보는 비고, 하루 시작은 그대로 두고 스텝마다 제 머무는 시간과 새 이동으로 시각을 다시 잰다")
    void recalculatesTransportationAfterReorder() {
        mockFind();
        Map<Long, Integer> stays = new java.util.HashMap<>();
        itinerary.getSteps().forEach(x -> stays.put(x.getId(), minutes(x.getEndTime()) - minutes(x.getStartTime())));

        ItineraryResponse res = itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 10L, 11L));

        var m = byId(res);
        assertThat(m.get(12L).transportationMode()).isNull();
        assertThat(m.get(12L).transportationDuration()).isNull();
        assertThat(m.get(10L).transportationMode()).isNotNull();
        assertThat(m.get(11L).transportationMode()).isNotNull();
        assertThat(m.get(12L).startTime()).isEqualTo("09:00");
        for (long id : List.of(12L, 10L, 11L)) {
            assertThat(minutes(m.get(id).endTime()) - minutes(m.get(id).startTime())).isEqualTo(stays.get(id));
        }
        assertThat(minutes(m.get(10L).startTime()))
                .isEqualTo(minutes(m.get(12L).endTime()) + m.get(10L).transportationDuration());
        assertThat(minutes(m.get(11L).startTime()))
                .isEqualTo(minutes(m.get(10L).endTime()) + m.get(11L).transportationDuration());
    }

    @Test
    @DisplayName("장소를 넣으면 그날 덜 돌아가는 자리에 끼우고 그날 순서·이동·시각을 다시 맞춘다")
    void addStepInsertsAndRetimesDay() {
        mockFind();
        Place cafe = Place.builder().id(999L).name("해변 카페").address("해변 카페 주소")
                .latitude(BigDecimal.valueOf(33.30)).longitude(BigDecimal.valueOf(126.45))
                .category("Dining and Drinking > Cafe").region("제주").country("Korea").active(true).build();
        when(placeRepository.findById(999L)).thenReturn(Optional.of(cafe));

        ItineraryResponse res = itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 999L);

        List<ItineraryStepResponse> day2 = res.steps().stream().filter(x -> x.dayNumber() == 2).toList();
        assertThat(day2).extracting(x -> x.place().name()).containsExactly("호텔", "해변 카페", "해변");
        assertThat(res.steps()).extracting(ItineraryStepResponse::stepOrder).containsExactly(0, 1, 2, 3, 4, 5, 6);
        assertThat(day2.get(0).startTime()).isEqualTo("12:00");
        assertThat(minutes(day2.get(1).startTime()))
                .isEqualTo(minutes(day2.get(0).endTime()) + day2.get(1).transportationDuration());
        assertThat(minutes(day2.get(2).startTime())).isGreaterThan(minutes(day2.get(1).endTime()));
        assertThat(onlyEvent().getType()).isEqualTo(ItineraryEditEvent.Type.ADD_STEP);
    }

    @Test
    @DisplayName("이미 일정에 있는 장소는 다시 넣지 않는다")
    void addStepRejectsDuplicatePlace() {
        mockFind();
        Place existing = itinerary.getSteps().get(0).getPlace();
        when(placeRepository.findById(existing.getId())).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID, 2, existing.getId()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("다른 날로 옮기면 두 날의 순서·시각을 다시 맞추고 일정 전체 순서를 일차 순으로 다시 매긴다")
    void moveStepToAnotherDay() {
        mockFind();

        ItineraryResponse res = itineraryService.moveStep(ITINERARY_ID, USER_ID, 12L, 3);

        var m = byId(res);
        assertThat(m.get(12L).dayNumber()).isEqualTo(3);
        assertThat(res.steps().stream().filter(x -> x.dayNumber() == 1).map(ItineraryStepResponse::id).toList())
                .containsExactly(10L, 11L);
        assertThat(res.steps().stream().filter(x -> x.dayNumber() == 3).toList()).hasSize(2);
        assertThat(res.steps()).extracting(ItineraryStepResponse::stepOrder).containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(res.steps().stream().filter(x -> x.dayNumber() == 3).findFirst().orElseThrow().startTime())
                .isEqualTo("14:00");
        assertThat(onlyEvent().getType()).isEqualTo(ItineraryEditEvent.Type.MOVE_STEP);
    }

    @Test
    @DisplayName("여행 날짜 밖 일차로는 옮기지 않는다")
    void moveStepRejectsDayOutsideTrip() {
        mockFind();

        assertThatThrownBy(() -> itineraryService.moveStep(ITINERARY_ID, USER_ID, 12L, 4))
                .isInstanceOf(BusinessException.class);
    }

    private Place visit(long id, String name, double lat, double lng, String role) {
        return Place.builder().id(id).name(name).address(name + " 주소")
                .latitude(BigDecimal.valueOf(lat)).longitude(BigDecimal.valueOf(lng))
                .category("Landmarks and Outdoors > Scenic Lookout").placeRole(role).region("제주").country("Korea")
                .active(true).build();
    }

    private ItineraryStep stepWithId(long id) {
        return itinerary.getSteps().stream().filter(x -> x.getId() == id).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("확정한 일정도 소유자만 편집한다")
    void finalizedEditsRequireOwner() {
        mockFind();
        itinerary.complete();
        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID + 1, 2, 999L))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(ErrorCode.ITINERARY_ACCESS_DENIED);
    }

    @Test
    @DisplayName("숙소는 장소로 넣지 않고, 그날 동선에서 하루에 오갈 수 없는 장소도 넣지 않는다")
    void addStepRejectsLodgingAndFarPlace() {
        mockFind();
        when(placeRepository.findById(901L)).thenReturn(Optional.of(visit(901L, "호텔", 33.45, 126.56, "LODGING")));
        when(placeRepository.findById(902L)).thenReturn(Optional.of(visit(902L, "남산", 37.55, 126.99, "SIGHT")));

        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 901L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("숙소");
        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 902L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("너무 먼");
    }

    @Test
    @DisplayName("넣으면 자정을 넘기는 날에는 장소를 넣지 않는다")
    void addStepRejectsOverflowingDay() {
        mockFind();
        when(placeRepository.findById(903L)).thenReturn(Optional.of(visit(903L, "새 전망대", 33.25, 126.42, "SIGHT")));
        stepWithId(20L).retime("21:30", "22:30");
        stepWithId(21L).retime("23:00", "23:50");

        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 903L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("자정");
    }

    @Test
    @DisplayName("편집으로 그 시각에 들어갈 수 없는 장소가 새로 생기면 받지 않고, 편집 전부터 있던 위반은 다른 편집을 막지 않는다")
    void addStepRejectsNewlyClosedVisit() {
        mockFind();
        when(placeRepository.findById(904L)).thenReturn(Optional.of(visit(904L, "월요일 휴관 미술관", 33.25, 126.42, "SIGHT")));
        var old = new com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation(
                com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Rule.CLOSED_DAY, 3, "박물관 휴무",
                List.of("박물관"), null);
        var added = new com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation(
                com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Rule.CLOSED_DAY, 2, "월요일 휴관 미술관 휴무",
                List.of("월요일 휴관 미술관"), null);
        when(qualityGate.editBlocking(itinerary)).thenReturn(List.of(old), List.of(old, added));

        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 904L))
                .isInstanceOf(BusinessException.class)
                .hasMessage("이렇게 바꾸면 2일차에 들어갈 수 없는 곳이 생겨 바꾸지 않았어요(월요일 휴관 미술관 휴무).");
    }

    @Test
    @DisplayName("대안 미리보기는 적용이 거부할 새 위반을 같은 기준으로 알린다")
    void previewTellsBlockedSwap() {
        mockFind();
        Place other = Place.builder().id(778L).name("월요일 휴관관").address("주소").latitude(BigDecimal.valueOf(33.45))
                .longitude(BigDecimal.valueOf(126.56)).category("Arts and Entertainment > Museum").region("제주")
                .country("Korea").build();
        stepById(11L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(other).optionOrder(1).build());
        var closed = new com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation(
                com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Rule.CLOSED_DAY, 1, "월요일 휴관관 휴무일",
                List.of("월요일 휴관관"), null);
        when(qualityGate.previewSwap(eq(itinerary), eq(stepById(11L)), eq(other), any(), eq(stepById(12L)), any()))
                .thenReturn(new com.shg.trip.shgtrip.domain.planning.service.QualityGate.SwapPreview(List.of(),
                        List.of(closed)));

        AlternativePreviewResponse preview = itineraryService.previewAlternative(ITINERARY_ID, 11L, 6L, USER_ID);

        assertThat(preview.blockedReason()).contains("1일차", "월요일 휴관관 휴무일");
        assertThat(preview.nights()).isEqualTo(1);
    }

    @Test
    @DisplayName("편집 전부터 있던 휴무 위반은 그날의 다른 편집을 막지 않는다")
    void existingBlockingDoesNotRejectEdit() {
        mockFind();
        when(placeRepository.findById(904L)).thenReturn(Optional.of(visit(904L, "해안 산책로", 33.25, 126.42, "SIGHT")));
        var old = new com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation(
                com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Rule.CLOSED_DAY, 2, "해변 휴무",
                List.of("해변"), null);
        when(qualityGate.editBlocking(itinerary)).thenReturn(List.of(old));

        assertThat(itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 904L).steps())
                .anyMatch(x -> x.place().name().equals("해안 산책로"));
    }

    @Test
    @DisplayName("하루 상한을 채운 날에는 장소를 넣지 않는다")
    void addStepRejectsFullDay() {
        mockFind();
        when(placeRepository.findById(903L)).thenReturn(Optional.of(visit(903L, "새 전망대", 33.25, 126.42, "SIGHT")));
        for (int i = 0; i < ItineraryService.MAX_STEPS_PER_DAY; i++) {
            ItineraryStep extra = step(400L + i, 2, 10 + i, "추가" + i, 33.24, 126.41);
            extra.setItinerary(itinerary);
            itinerary.getSteps().add(extra);
        }
        assertThatThrownBy(() -> itineraryService.addStep(ITINERARY_ID, USER_ID, 2, 903L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("더 넣을 수 없어요");
    }

    @Test
    @DisplayName("숙소는 다른 날로 옮기지 않고, 옮길 날 동선에서 하루에 오갈 수 없으면 옮기지 않는다")
    void moveStepRejectsAnchorAndFarDay() {
        mockFind();
        ReflectionTestUtils.setField(stepWithId(10L), "place", visit(100L, "호텔", 33.51, 126.49, "LODGING"));
        assertThatThrownBy(() -> itineraryService.moveStep(ITINERARY_ID, USER_ID, 10L, 2))
                .isInstanceOf(BusinessException.class).hasMessageContaining("숙소");

        ReflectionTestUtils.setField(stepWithId(30L), "place", visit(300L, "남산", 37.55, 126.99, "SIGHT"));
        assertThatThrownBy(() -> itineraryService.moveStep(ITINERARY_ID, USER_ID, 12L, 3))
                .isInstanceOf(BusinessException.class).hasMessageContaining("너무 먼");
    }

    private static int minutes(String hhmm) {
        String[] p = hhmm.split(":");
        return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
    }

    private static com.shg.trip.shgtrip.domain.planning.dto.TransportRoute checkedRoute(long fromPlaceId,
                                                                                    long toPlaceId, String departAt) {
        return new com.shg.trip.shgtrip.domain.planning.dto.TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND",
                "otp-kr", "2026-11-27T18:01:47", fromPlaceId, toPlaceId, departAt, null, 4, 0, List.of(),
                null, "2026-11-28T00:00:00Z", null, null);
    }

    @Test
    @DisplayName("스텝을 지워도 앞 장소·도착 장소·떠나는 시각이 그대로인 구간은 확인한 경로를 그대로 둔다")
    void keepsCheckedLegWhenPairAndTimeUnchanged() {
        mockFind();
        ItineraryStep b = itinerary.getSteps().stream().filter(x -> x.getId() == 11L).findFirst().orElseThrow();
        b.updateTransportation("BUS", 33, BigDecimal.valueOf(4.2), BigDecimal.valueOf(1550),
                checkedRoute(100L, 110L, "2026-08-01T10:00+09:00").toJson());

        var m = byId(itineraryService.deleteStep(ITINERARY_ID, USER_ID, 12L));

        assertThat(m.get(11L).transportationMode()).isEqualTo("BUS");
        assertThat(m.get(11L).transportationDuration()).isEqualTo(33);
        assertThat(m.get(11L).transportationRoute().provider()).isEqualTo("otp-kr");
        assertThat(m.get(11L).travelEstimated()).isFalse();
    }

    @Test
    @DisplayName("편집으로 바뀐 구간만 그날 그 출발 시각으로 경로를 묻는다")
    void routesOnlyChangedLegAtItsDeparture() {
        mockFind();
        List<com.shg.trip.shgtrip.domain.routing.RouteQuery> asked = routeWithEngine();

        var m = byId(itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L));

        assertThat(asked).hasSize(1);
        assertThat(asked.get(0).departAt().toLocalDateTime()).isEqualTo(java.time.LocalDateTime.of(2026, 8, 1, 10, 0));
        assertThat(m.get(12L).transportationRoute().status()).isEqualTo("NOT_COVERED");
        assertThat(m.get(12L).travelEstimated()).isTrue();
    }

    @Test
    @DisplayName("재배치로 출발 시각이 바뀐 구간은 저장된 소요시간을 기준으로 새 응답의 유효성을 검사한다")
    void replacesRouteWhenStoredDurationDiffersFromDistanceEstimate() {
        mockFind();
        routeWithEngine();
        stepById(12L).updateTransportation("BUS", 75, BigDecimal.valueOf(8), BigDecimal.valueOf(1550),
                checkedRoute(110L, 120L, "2026-08-01T11:00+09:00").toJson());
        Place alternative = visit(999L, "새 첫 장소", 33.48, 126.51, "SIGHT");
        stepById(10L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(alternative).optionOrder(1).build());

        var result = byId(itineraryService.selectAlternative(ITINERARY_ID, 10L, 6L, USER_ID));

        var rescheduled = result.get(12L).transportationRoute();
        assertThat(rescheduled).isNotNull();
        assertThat(rescheduled.status()).isEqualTo("NOT_COVERED");
        assertThat(rescheduled.departAt()).startsWith("2026-08-01T" + result.get(11L).endTime());
    }

    @Test
    @DisplayName("같은 날 도보 구간은 출발 시각만 바뀌면 보행 경로와 소요시간을 보존한다")
    void keepsRoadPathWhenOnlyWalkingDepartureChanges() {
        mockFind();
        var walk = new com.shg.trip.shgtrip.domain.planning.dto.TransportRoute.Leg(
                "WALK", null, null, "카페", "오름", "2026-08-01T11:00+09:00", "2026-08-01T11:24+09:00", 24);
        var route = new com.shg.trip.shgtrip.domain.planning.dto.TransportRoute(
                "ESTIMATED", "ROAD_NETWORK", "FOUND", "valhalla", null, 110L, 120L,
                walk.departAt(), walk.arriveAt(), null, 0, List.of(walk), null, null, null, null);
        stepById(12L).updateTransportation("WALK", 24, BigDecimal.valueOf(2), BigDecimal.ZERO, route.toJson());
        Place alternative = visit(999L, "새 첫 장소", 33.48, 126.51, "SIGHT");
        stepById(10L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(alternative).optionOrder(1).build());

        var result = byId(itineraryService.selectAlternative(ITINERARY_ID, 10L, 6L, USER_ID));

        var retained = result.get(12L).transportationRoute();
        assertThat(retained.provider()).isEqualTo("valhalla");
        assertThat(retained.departAt()).isNotEqualTo(walk.departAt());
        assertThat(retained.departAt()).startsWith("2026-08-01T" + result.get(11L).endTime());
        assertThat(retained.legs().getFirst().departAt()).isEqualTo(retained.departAt());
        assertThat(result.get(12L).transportationDuration()).isEqualTo(24);
    }

    private List<com.shg.trip.shgtrip.domain.routing.RouteQuery> routeWithEngine() {
        return routeWithEngine(() -> {});
    }

    /** @param duringRouting 경로를 묻는 동안 다른 편집이 바꾸는 것(잠금 밖이라 끼어들 수 있다) */
    private List<com.shg.trip.shgtrip.domain.routing.RouteQuery> routeWithEngine(Runnable duringRouting) {
        var engine = org.mockito.Mockito.mock(com.shg.trip.shgtrip.domain.routing.RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        List<com.shg.trip.shgtrip.domain.routing.RouteQuery> asked = java.util.Collections.synchronizedList(new ArrayList<>());
        when(engine.route(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            asked.add(inv.getArgument(0));
            duringRouting.run();
            return com.shg.trip.shgtrip.domain.routing.RouteResult.of(
                    com.shg.trip.shgtrip.domain.routing.RouteStatus.NOT_COVERED, null, "no provider");
        });
        var routes = new com.shg.trip.shgtrip.domain.planning.service.TripRoutes(engine, java.time.Clock.systemUTC());
        when(tripRoutes.editSession(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> routes.editSession("KR"));
        when(tripRoutes.editRoutingAllowed(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        when(tripRoutes.editRoutingEnabled()).thenReturn(true);
        mockPreviewRollback(() -> {});
        return asked;
    }

    @Test
    @DisplayName("대안 교체의 연속 대중교통은 앞 구간 재검증 뒤 실제 출발 시각으로 뒤 구간을 묻는다")
    void connectedTransitWaitsForTheSecondPassEvenIfTheFirstRouteIsNotCovered() {
        mockFind();
        when(qualityGate.transportPreference(itinerary)).thenReturn("transit");
        var phase = new java.util.concurrent.atomic.AtomicInteger();
        List<Integer> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        var asked = routeWithEngine(() -> calls.add(phase.get()));
        mockPreviewRollback(phase::incrementAndGet);
        Place alternative = step(99L, 1, 1, "다른 방문지", 33.46, 126.55).getPlace();
        stepById(11L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(alternative).optionOrder(1).build());

        var result = byId(itineraryService.selectAlternative(ITINERARY_ID, 11L, 6L, USER_ID));

        assertThat(calls).containsExactly(1, 2);
        assertThat(asked.getLast().departAt().toLocalTime().toString()).isEqualTo(result.get(11L).endTime());
        assertThat(result.get(12L).transportationRoute().status()).isEqualTo("NOT_COVERED");
    }

    private void mockPreviewRollback(Runnable onTransaction) {
        lenient().doAnswer(inv -> {
            onTransaction.run();
            List<Runnable> rollback = new ArrayList<>();
            snapshot(itinerary, rollback);
            itinerary.getSteps().forEach(step -> {
                snapshot(step, rollback);
                step.getAlternatives().forEach(option -> snapshot(option, rollback));
            });
            TransactionStatus status = org.mockito.Mockito.mock(TransactionStatus.class);
            Object response = inv.<TransactionCallback<?>>getArgument(0).doInTransaction(status);
            if (response == null) {
                verify(status).setRollbackOnly();
                rollback.forEach(Runnable::run);
            }
            return response;
        }).when(transactionTemplate).execute(any());
    }

    private static void snapshot(Object row, List<Runnable> rollback) {
        ReflectionUtils.doWithFields(row.getClass(), field -> {
            ReflectionUtils.makeAccessible(field);
            Object value = ReflectionUtils.getField(field, row);
            Object before = value instanceof List<?> list ? new ArrayList<>(list) : value;
            rollback.add(() -> ReflectionUtils.setField(field, row, before));
        }, field -> !Modifier.isStatic(field.getModifiers()) && !Modifier.isFinal(field.getModifiers()));
    }

    @Test
    @DisplayName("사용자별 편집 경로 한도를 넘으면 경로를 묻지 않고 거리 추정으로 둔다")
    void editRoutingOverUserLimitKeepsEstimates() {
        mockFind();
        when(tripRoutes.editRoutingEnabled()).thenReturn(true);
        when(tripRoutes.editRoutingAllowed(USER_ID)).thenReturn(false);
        mockPreviewRollback(() -> {});

        var m = byId(itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L));

        org.mockito.Mockito.verify(tripRoutes, org.mockito.Mockito.never())
                .editSession(org.mockito.ArgumentMatchers.any());
        assertThat(m.get(12L).travelEstimated()).isTrue();
    }

    @Test
    @DisplayName("경로를 잠금 밖에서 묻는 사이 다른 편집이 그 구간을 바꾸면 늦게 온 결과를 적지 않는다")
    void staleRouteIsNotWrittenOverNewerEdit() {
        mockFind();
        routeWithEngine(() -> ReflectionTestUtils.setField(itinerary, "version", 2));

        assertThatThrownBy(() -> itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("다른 곳에서 수정");
        assertThat(stepById(11L)).isNotNull();
    }

    @Test
    @DisplayName("경로를 묻는 사이 일정이 확정되면 편집안을 커밋하지 않는다")
    void editCannotCommitWhenItineraryFinalizedDuringRouting() {
        mockFind();
        routeWithEngine(() -> {
            itinerary.complete();
            ReflectionTestUtils.setField(itinerary, "version", 2);
        });

        assertThatThrownBy(() -> itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(ErrorCode.ITINERARY_VERSION_CONFLICT);
        assertThat(stepById(11L)).isNotNull();
    }

    @Test
    @DisplayName("편집은 잠금을 잡은 트랜잭션에서 끝내고 경로는 그 뒤에 묻는다")
    void routesAfterLockedTransaction() {
        mockFind();
        List<String> order = new ArrayList<>();
        routeWithEngine(() -> order.add("route"));
        mockPreviewRollback(() -> order.add("tx"));

        itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);

        assertThat(order).containsExactly("tx", "route", "tx");
    }

    @Test
    @DisplayName("순서를 바꿔 앞 장소가 달라진 구간은 그 스텝에 있던 수단이 아니라 거리 추정 수단으로 묻는다")
    void changedPairIgnoresOldMode() {
        mockFind();
        List<com.shg.trip.shgtrip.domain.routing.RouteQuery> asked = routeWithEngine();

        itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 10L, 11L));

        assertThat(asked).filteredOn(q -> q.origin().lat() == 33.400)
                .extracting(com.shg.trip.shgtrip.domain.routing.RouteQuery::mode)
                .containsExactly(com.shg.trip.shgtrip.domain.routing.TravelMode.CAR);
    }

    @Test
    @DisplayName("아침 구간이 시간 초과였으면 같은 날 편집에서 개점 대기 전 숙소 출발 시각으로 다시 묻는다")
    void retriesUnchangedMorningFromLodgingAtSavedDeparture() {
        mockFind();
        var asked = routeWithEngine();
        ReflectionTestUtils.setField(stepById(12L).getPlace(), "placeRole", "LODGING");
        ItineraryStep first = stepById(20L);
        first.retime("10:30", "11:30");
        var unavailable = new com.shg.trip.shgtrip.domain.planning.dto.TransportRoute("UNAVAILABLE", null,
                "UNAVAILABLE", "otp-kr", null, 120L, 200L, "2026-08-02T08:50+09:00", null, null, null,
                List.of(), null, null, null, "timeout");
        first.updateTransportation("BUS", 24, BigDecimal.valueOf(5), null, unavailable.toJson());

        var result = byId(itineraryService.deleteStep(ITINERARY_ID, USER_ID, 21L));

        assertThat(asked).anyMatch(q -> q.origin().lat() == 33.400 && q.destination().lat() == 33.480
                && q.departAt().toLocalDateTime().toString().equals("2026-08-02T08:50"));
        assertThat(result.get(20L).transportationRoute().status()).isEqualTo("UNAVAILABLE");
        assertThat(result.get(20L).startTime()).isEqualTo("10:30");
    }

    @Test
    @DisplayName("숙소 교체 뒤 첫 장소의 개점을 기다려도 아침 경로를 저장한다")
    void morningRouteSurvivesWaitForOpening() {
        mockFind();
        routeWithEngine();
        ItineraryStep previousNight = stepById(12L);
        ReflectionTestUtils.setField(previousNight.getPlace(), "placeRole", "LODGING");
        ItineraryStep first = stepById(20L);
        first.retime("09:00", "09:40");
        ReflectionTestUtils.setField(first.getPlace(), "openingHours", "일요일: 10:30 ~ 18:00");
        Place otherLodging = Place.builder().id(1000L).name("두 번째 숙소").category("Travel and Transportation > Lodging")
                .placeRole("LODGING").region("제주").country("Korea").latitude(BigDecimal.valueOf(33.47))
                .longitude(BigDecimal.valueOf(126.51)).build();
        previousNight.addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(otherLodging).optionOrder(1).build());

        var result = byId(itineraryService.selectAlternative(ITINERARY_ID, 12L, 6L, USER_ID));

        assertThat(result.get(20L).startTime()).isEqualTo("10:30");
        assertThat(result.get(20L).transportationRoute()).isNotNull();
        assertThat(result.get(20L).transportationRoute().departAt()).startsWith("2026-08-02T08:50");
    }

    @Test
    @DisplayName("첫 스텝이 바뀌면 도시 간 구간 값은 새 첫 스텝에 두되 예전 도착 장소를 가리키는 근거는 지운다")
    void transferRouteDroppedWhenFirstStepChanges() {
        mockFind();
        ItineraryStep hotel = stepById(20L);
        hotel.updateTransportation("TRAIN", 197, BigDecimal.valueOf(524), BigDecimal.valueOf(117_600),
                checkedRoute(900L, 200L, "2026-08-02T09:00+09:00").toJson());

        var m = byId(itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 2, List.of(21L, 20L)));

        assertThat(m.get(21L).transportationMode()).isEqualTo("TRAIN");
        assertThat(m.get(21L).transportationRoute()).isNull();
        assertThat(m.get(21L).travelEstimated()).isTrue();
    }

    @Test
    @DisplayName("대안 장소의 위치를 몰라 구간을 잴 수 없으면 예전 이동 값은 두고 예전 장소를 가리키는 근거는 지운다")
    void unmeasurableAlternativeDropsRoute() {
        mockFind();
        stepById(11L).updateTransportation("BUS", 33, BigDecimal.valueOf(4.2), BigDecimal.valueOf(1550),
                checkedRoute(100L, 110L, "2026-08-01T10:00+09:00").toJson());
        Place noCoords = Place.builder().id(998L).name("위치 모르는 카페").address("주소")
                .category("관광").region("제주").country("Korea").build();
        stepById(11L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(noCoords).optionOrder(1).estimatedCost(BigDecimal.valueOf(7000)).build());

        var m = byId(itineraryService.selectAlternative(ITINERARY_ID, 11L, 6L, USER_ID));

        assertThat(m.get(11L).transportationMode()).isEqualTo("BUS");
        assertThat(m.get(11L).transportationRoute()).isNull();
    }

    @Test
    @DisplayName("다른 도시에서 넘어온 날은 순서를 바꾸거나 첫 스텝을 지워도 열차 구간이 새 첫 스텝에 남는다")
    void keepsIntercityLegOnNewFirstStep() {
        mockFind();
        itinerary.getSteps().stream().filter(s -> s.getId() == 20L).findFirst().orElseThrow()
                .updateTransportation("TRAIN", 197, BigDecimal.valueOf(524), BigDecimal.valueOf(117_600));

        var reordered = byId(itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 2, List.of(21L, 20L)));
        assertThat(reordered.get(21L).transportationMode()).isEqualTo("TRAIN");
        assertThat(reordered.get(21L).transportationDuration()).isEqualTo(197);
        assertThat(reordered.get(20L).transportationMode()).isNotEqualTo("TRAIN");

        var deleted = byId(itineraryService.deleteStep(ITINERARY_ID, USER_ID, 21L));
        assertThat(deleted.get(20L).transportationMode()).isEqualTo("TRAIN");
    }

    @Test
    @DisplayName("차로 다른 도시에서 넘어온 날도 순서를 바꾸면 자동차 이동 구간이 새 첫 스텝에 남는다")
    void keepsDriveLegOnNewFirstStep() {
        mockFind();
        itinerary.getSteps().stream().filter(s -> s.getId() == 20L).findFirst().orElseThrow()
                .updateTransportation("DRIVE", 206, BigDecimal.valueOf(281), BigDecimal.valueOf(49_800));

        var reordered = byId(itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 2, List.of(21L, 20L)));

        assertThat(reordered.get(21L).transportationMode()).isEqualTo("DRIVE");
        assertThat(reordered.get(21L).transportationDuration()).isEqualTo(206);
        assertThat(reordered.get(20L).transportationMode()).isNotEqualTo("DRIVE");
    }

    @Test
    @DisplayName("이야기 상태는 일정 확정·장소 보강 대기와 따로 내려간다")
    void storyStatusIsIndependentOfItineraryStatusAndEnrichment() {
        itinerary.complete();
        mockFind();
        when(placeEnricher.pendingAmong(anyList())).thenReturn(List.of(100L));

        ItineraryResponse pending = itineraryService.getItinerary(ITINERARY_ID, USER_ID);
        assertThat(pending.status()).isEqualTo("FINALIZED");
        assertThat(pending.storyStatus()).isEqualTo("PENDING");
        assertThat(pending.enrichingPlaceIds()).containsExactly(100L);

        when(placeEnricher.pendingAmong(anyList())).thenReturn(List.of());
        ReflectionTestUtils.setField(itinerary, "storyStatus", Itinerary.StoryStatus.DONE);
        assertThat(itineraryService.getItinerary(ITINERARY_ID, USER_ID).storyStatus()).isEqualTo("DONE");

        ReflectionTestUtils.setField(itinerary, "storyStatus", null);
        assertThat(itineraryService.getItinerary(ITINERARY_ID, USER_ID).storyStatus()).isNull();
    }

    @Test
    @DisplayName("표지 장소가 스텝 밖(여행지 대표 사진)이면 따로 읽어 사진과 출처를 함께 준다")
    void coverOutsideStepsCarriesAttribution() {
        ReflectionTestUtils.setField(itinerary, "coverPlaceId", 999L);
        mockFind();
        when(placeRepository.findById(999L)).thenReturn(Optional.of(Place.builder().id(999L).name("Tokyo Tower")
                .imageUrl("https://upload.wikimedia.org/t.jpg").imageCredit("Kim").imageLicense("CC BY 4.0")
                .imageSourceUrl("https://commons.wikimedia.org/wiki/File:T.jpg").build()));

        ItineraryResponse res = itineraryService.getItinerary(ITINERARY_ID, USER_ID);

        assertThat(res.coverImage()).isEqualTo("https://upload.wikimedia.org/t.jpg");
        assertThat(res.coverImageCredit()).isEqualTo("Kim");
        assertThat(res.coverImageLicense()).isEqualTo("CC BY 4.0");
        assertThat(res.coverImageSourceUrl()).isEqualTo("https://commons.wikimedia.org/wiki/File:T.jpg");
    }

    @Test
    @DisplayName("재정렬 요청이 해당 day 스텝 집합과 불일치하면(누락/타 day 주입) 400")
    void rejectsMismatchedReorder() {
        mockFind();
        // Day1 스텝인데 하나 누락
        assertThatThrownBy(() -> itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(10L, 11L)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT);
    }

    @Test
    @DisplayName("재정렬 요청에 타 day 스텝 id가 섞이면 400")
    void rejectsCrossDayStepInReorder() {
        mockFind();
        // Day1 자리에 Day2 스텝(20L) 주입
        assertThatThrownBy(() -> itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(10L, 11L, 20L)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT);
    }

    @Test
    @DisplayName("중복 stepId가 있으면 400")
    void rejectsDuplicateStepInReorder() {
        mockFind();
        assertThatThrownBy(() -> itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(10L, 10L, 11L)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT);
    }

    // ── delete ──

    @Test
    @DisplayName("중간 스텝 삭제: 제거 후 stepOrder를 0..N-1로 재정렬")
    void deletesMiddleStepAndResequences() {
        mockFind();
        // Day1의 B(11L) 삭제 → 남은 A,C,D,E,F 재정렬
        ItineraryResponse res = itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);

        var m = byId(res);
        assertThat(m).doesNotContainKey(11L);
        assertThat(m.get(10L).stepOrder()).isEqualTo(0); // A
        assertThat(m.get(12L).stepOrder()).isEqualTo(1); // C
        assertThat(m.get(20L).stepOrder()).isEqualTo(2); // D
        assertThat(m.get(21L).stepOrder()).isEqualTo(3); // E
        assertThat(m.get(30L).stepOrder()).isEqualTo(4); // F
    }

    @Test
    @DisplayName("삭제 후 해당 day 첫 스텝 교통정보는 비고 나머지는 재계산")
    void recalculatesTransportationAfterDelete() {
        mockFind();
        // Day1 첫 스텝 A(10L) 삭제 → 남은 [B,C] 중 새 첫 스텝은 B(11L)
        ItineraryResponse res = itineraryService.deleteStep(ITINERARY_ID, USER_ID, 10L);

        var m = byId(res);
        assertThat(m.get(11L).transportationMode()).isNull();   // 새 첫 스텝 B
        assertThat(m.get(12L).transportationMode()).isNotNull(); // C는 B 다음 → 재계산
    }

    @Test
    @DisplayName("day 마지막 1스텝은 삭제 불가 (400)")
    void rejectsDeletingLastStepOfDay() {
        mockFind();
        // Day3은 F(30L) 단일
        assertThatThrownBy(() -> itineraryService.deleteStep(ITINERARY_ID, USER_ID, 30L))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT);
    }

    @Test
    @DisplayName("존재하지 않는 stepId 삭제는 404")
    void rejectsDeletingUnknownStep() {
        mockFind();
        assertThatThrownBy(() -> itineraryService.deleteStep(ITINERARY_ID, USER_ID, 999L))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    }

    @Test
    @DisplayName("소유자가 아니면 재정렬/삭제 모두 접근 거부")
    void rejectsNonOwner() {
        mockFind();
        Long otherUser = 999L;
        assertThatThrownBy(() -> itineraryService.reorderSteps(ITINERARY_ID, otherUser, 1, List.of(12L, 10L, 11L)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.ITINERARY_ACCESS_DENIED);
        assertThatThrownBy(() -> itineraryService.deleteStep(ITINERARY_ID, otherUser, 11L))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.ITINERARY_ACCESS_DENIED);
    }

    @Test
    @DisplayName("삭제 후 남은 스텝은 (day, order) 순서를 유지")
    void keepsDayOrderAfterDelete() {
        mockFind();
        ItineraryResponse res = itineraryService.deleteStep(ITINERARY_ID, USER_ID, 21L); // Day2 해변 삭제
        List<Integer> orders = res.steps().stream()
                .sorted(Comparator.comparingInt(ItineraryStepResponse::stepOrder))
                .map(ItineraryStepResponse::stepOrder)
                .toList();
        assertThat(orders).containsExactly(0, 1, 2, 3, 4); // 연속
    }

    // ── 확정·공유 ──

    @Test
    @DisplayName("소유자가 확정 후 장소와 제목을 바꾸어도 확정 상태를 유지한다")
    void ownerCanEditFinalizedItinerary() {
        mockFind();
        itinerary.complete();

        ItineraryResponse reordered = itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 10L, 11L));
        assertThat(reordered.status()).isEqualTo("FINALIZED");
        ItineraryResponse deleted = itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);
        assertThat(deleted.steps()).extracting(ItineraryStepResponse::id).doesNotContain(11L);

        ItineraryResponse res = itineraryService.updateItinerary(ITINERARY_ID, USER_ID,
                new com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryUpdateRequest("새 제목", List.of("태그"), null));
        assertThat(res.title()).isEqualTo("새 제목");
    }

    @Test
    @DisplayName("이미 확정된 일정을 다시 확정해도 오류 없이 그대로 반환한다")
    void finalizeIsIdempotent() {
        mockFind();
        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);
        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);

        assertThat(itinerary.getStatus()).isEqualTo(Itinerary.ItineraryStatus.FINALIZED);
    }

    @Test
    @DisplayName("스텝이 없는 일정은 확정할 수 없다")
    void rejectsFinalizingEmptyItinerary() {
        itinerary.getSteps().clear();
        mockFind();

        assertThatThrownBy(() -> itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.ITINERARY_EMPTY);
        assertThat(itinerary.getStatus()).isEqualTo(Itinerary.ItineraryStatus.DRAFT);
    }

    @Test
    @DisplayName("유효한 공유 토큰이 있으면 새로 발급하지 않고 그대로 돌려준다")
    void reusesValidShareToken() {
        mockFind();
        var first = itineraryService.generateShareLink(ITINERARY_ID, USER_ID);
        var second = itineraryService.generateShareLink(ITINERARY_ID, USER_ID);

        assertThat(second.shareToken()).isEqualTo(first.shareToken());
        assertThat(second.expiresAt()).isEqualTo(first.expiresAt());
    }

    @Test
    @DisplayName("만료된 공유 토큰은 새로 발급한다")
    void reissuesExpiredShareToken() {
        mockFind();
        itinerary.generateShareToken("expired", java.time.OffsetDateTime.now().minusDays(1));

        var link = itineraryService.generateShareLink(ITINERARY_ID, USER_ID);

        assertThat(link.shareToken()).isNotEqualTo("expired");
        assertThat(link.expiresAt()).isAfter(java.time.OffsetDateTime.now());
    }

    // ── 편집 신호 ──

    @Test
    @DisplayName("일정 삭제는 지운 뒤에도 남는 편집 기록을 쓴다(장소 수·확정 여부)")
    void recordsItineraryDeletion() {
        mockFind();

        itineraryService.deleteItinerary(ITINERARY_ID, USER_ID);

        ItineraryEditEvent e = onlyEvent();
        assertThat(e.getType()).isEqualTo(ItineraryEditEvent.Type.DELETE_ITINERARY);
        assertThat(e.getItineraryId()).isEqualTo(ITINERARY_ID);
        assertThat(e.getUserId()).isEqualTo(USER_ID);
        assertThat(e.getPayload()).containsEntry("stepCount", 6).containsEntry("finalized", false);
    }

    @Test
    @DisplayName("재정렬은 장소 id 순서 전후를 남기고, 순서가 그대로면 남기지 않는다")
    void recordsReorderOnlyWhenChanged() {
        mockFind();

        itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(10L, 11L, 12L));
        verify(editEventRepository, never()).save(any());

        itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 10L, 11L));
        ItineraryEditEvent e = onlyEvent();
        assertThat(e.getType()).isEqualTo(ItineraryEditEvent.Type.REORDER);
        assertThat(e.getDayNumber()).isEqualTo(1);
        assertThat(e.getPayload()).containsEntry("before", List.of(100L, 110L, 120L))
                .containsEntry("after", List.of(120L, 100L, 110L));
    }

    @Test
    @DisplayName("스텝 삭제는 지운 장소 id·순서를 남기고, 거부된 삭제는 남기지 않는다")
    void recordsStepDeletion() {
        mockFind();

        assertThatThrownBy(() -> itineraryService.deleteStep(ITINERARY_ID, USER_ID, 30L))
                .isInstanceOf(BusinessException.class);
        verify(editEventRepository, never()).save(any());

        itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);
        ItineraryEditEvent e = onlyEvent();
        assertThat(e.getType()).isEqualTo(ItineraryEditEvent.Type.DELETE_STEP);
        assertThat(e.getStepId()).isEqualTo(11L);
        assertThat(e.getPayload()).containsEntry("placeId", 110L).containsEntry("stepOrder", 1);
    }

    @Test
    @DisplayName("확정은 처음 한 번만 남긴다")
    void recordsFinalizeOnce() {
        mockFind();

        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);
        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);

        verify(editEventRepository, times(1)).save(any());
        assertThat(onlyEvent().getType()).isEqualTo(ItineraryEditEvent.Type.FINALIZE);
    }

    @Test
    @DisplayName("대안 선택은 바뀌기 전·후 장소 id를 남긴다")
    void recordsAlternativeSelection() {
        mockFind();
        ItineraryStep cafe = itinerary.getSteps().stream().filter(st -> st.getId().equals(11L)).findFirst().orElseThrow();
        Place other = Place.builder().id(999L).name("다른 카페").address("주소")
                .latitude(BigDecimal.valueOf(33.46)).longitude(BigDecimal.valueOf(126.55))
                .category("관광").region("제주").country("Korea").build();
        cafe.addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(5L).place(other).optionOrder(1).build());

        itineraryService.selectAlternative(ITINERARY_ID, 11L, 5L, USER_ID);

        ItineraryEditEvent e = onlyEvent();
        assertThat(e.getType()).isEqualTo(ItineraryEditEvent.Type.SELECT_ALTERNATIVE);
        assertThat(e.getPayload()).containsEntry("fromPlaceId", 110L).containsEntry("toPlaceId", 999L);
        verify(qualityGate).reflectEdit(itinerary);
    }

    @Test
    @DisplayName("교체 미리보기의 이동은 실제로 바꾼 뒤 저장되는 앞뒤 구간과 같고, 판정 안내 변화를 함께 준다")
    void previewMatchesSelection() {
        mockFind();
        Place other = Place.builder().id(999L).name("다른 카페").address("주소")
                .latitude(BigDecimal.valueOf(33.46)).longitude(BigDecimal.valueOf(126.55))
                .category("관광").region("제주").country("Korea").build();
        stepById(11L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(5L).place(other).optionOrder(1).estimatedCost(BigDecimal.valueOf(7000)).build());
        when(qualityGate.previewSwap(eq(itinerary), eq(stepById(11L)), eq(other), any(), eq(stepById(12L)), any()))
                .thenReturn(new com.shg.trip.shgtrip.domain.planning.service.QualityGate.SwapPreview(
                        List.of("1일차에 점심 식사가 없어요."), List.of()));

        AlternativePreviewResponse preview = itineraryService.previewAlternative(ITINERARY_ID, 11L, 5L, USER_ID);
        itineraryService.selectAlternative(ITINERARY_ID, 11L, 5L, USER_ID);

        assertThat(preview.incoming().before().mode()).isEqualTo("WALK");
        assertThat(preview.incoming().after()).isEqualTo(AlternativePreviewResponse.Leg.of(stepById(11L)));
        assertThat(preview.outgoing().after()).isEqualTo(AlternativePreviewResponse.Leg.of(stepById(12L)));
        assertThat(preview.costAfter()).isEqualByComparingTo("7000");
        assertThat(preview.newNotices()).containsExactly("1일차에 점심 식사가 없어요.");
        assertThat(preview.resolvedNotices()).isEmpty();
        assertThat(preview.alreadyOnDay()).isNull();
    }

    @Test
    @DisplayName("대안 설명은 지금 스텝 장소를 기준으로 만들고, 대안을 골라도 스텝 이야기 자리에 들어가지 않는다")
    void alternativeNotesFollowTheCurrentPlace() {
        mockFind();
        ItineraryStep cafe = stepById(11L);
        ReflectionTestUtils.setField(cafe, "notes", "카페 이야기");
        Place other = Place.builder().id(999L).name("다른 카페").address("주소")
                .latitude(BigDecimal.valueOf(33.46)).longitude(BigDecimal.valueOf(126.55))
                .category("관광").region("제주").country("Korea").build();
        cafe.addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(5L).place(other).optionOrder(1).build());

        ItineraryStepResponse before = byId(itineraryService.getItinerary(ITINERARY_ID, USER_ID)).get(11L);
        ItineraryStepResponse after = byId(itineraryService.selectAlternative(ITINERARY_ID, 11L, 5L, USER_ID)).get(11L);

        assertThat(before.alternatives().get(0).notes()).contains("지금 장소에서");
        assertThat(after.notes()).isNull();
        assertThat(after.placeNote()).isNotBlank();
        assertThat(after.alternatives()).filteredOn(a -> a.place().name().equals("카페"))
                .singleElement().satisfies(a -> assertThat(a.notes()).contains("지금 장소에서"));
        // 원래 장소를 다시 고르면 이야기가 돌아온다.
        assertThat(cafe.getAlternatives()).filteredOn(a -> a.getPlace().getName().equals("카페"))
                .singleElement().satisfies(a -> assertThat(a.getNotes()).isEqualTo("카페 이야기"));
    }

    @Test
    @DisplayName("확정 전후 모두 대안 미리보기에 중복 방문 날짜를 표시한다")
    void previewWarnsDuplicateAfterFinalize() {
        mockFind();
        stepById(11L).addAlternative(com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption.builder()
                .id(6L).place(stepById(30L).getPlace()).optionOrder(1).build());

        assertThat(itineraryService.previewAlternative(ITINERARY_ID, 11L, 6L, USER_ID).alreadyOnDay()).isEqualTo(3);

        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);
        assertThat(itineraryService.previewAlternative(ITINERARY_ID, 11L, 6L, USER_ID).alreadyOnDay()).isEqualTo(3);
    }

    @Test
    @DisplayName("대안 선택·재정렬·스텝 삭제는 바뀐 일정으로 품질을 다시 판정한다")
    void editsReflectQuality() {
        mockFind();
        itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 10L, 11L));
        itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);

        verify(qualityGate, times(2)).reflectEdit(itinerary);
    }

    @Test
    @DisplayName("공유 링크 응답에는 소유자용 품질 안내와 예산이 없다")
    void sharedResponseHidesQualityAndBudget() {
        ReflectionTestUtils.setField(itinerary, "totalBudget", BigDecimal.ONE);
        itinerary.getSteps().forEach(st -> ReflectionTestUtils.setField(st, "estimatedCost", BigDecimal.valueOf(10_000)));
        when(qualityGate.budgetComparison(any(), any()))
                .thenReturn(mock(BudgetComparison.class));
        itinerary.applyQuality(List.of("꼭 가고 싶다고 한 '우리 동네 국밥'을(를) 일정에 넣지 못했어요."), "{}");
        itinerary.generateShareToken("token", null);
        when(itineraryRepository.findByShareToken("token")).thenReturn(Optional.of(itinerary));

        ItineraryResponse shared = itineraryService.getSharedItinerary("token");

        assertThat(shared.qualityNotices()).isEmpty();
        assertThat(shared.revision()).isNull();
        assertThat(shared.steps()).hasSize(6);
        assertThat(shared.totalBudget()).isNull();
        assertThat(shared.budgetComparison()).isNull();
        assertThat(shared.costSummary().overBudget()).isNull();
        // 공유 화면의 일자 교통비는 합계에서 읽는다.
        assertThat(shared.costSummary().days()).isNotEmpty();
    }

    @Test
    @DisplayName("숙소·공항은 순서 변경으로 자리를 옮길 수 없고, 다른 스텝이 그 자리로 들어와도 거부한다")
    void rejectsMovingAnchors() {
        mockFind();
        ReflectionTestUtils.setField(stepById(10L).getPlace(), "category", "Travel and Transportation > Transport Hub > Airport");

        assertThatThrownBy(() -> itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(11L, 10L, 12L)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("숙소와 공항·역은 자리를 옮길 수 없어요");
        assertThatThrownBy(() -> itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(12L, 11L, 10L)))
                .isInstanceOf(BusinessException.class);

        ItineraryResponse res = itineraryService.reorderSteps(ITINERARY_ID, USER_ID, 1, List.of(10L, 12L, 11L));
        assertThat(byId(res).get(10L).stepOrder()).isEqualTo(0);
    }

    @Test
    @DisplayName("편집 뒤 일정 금액은 장소 비용과 이동 비용의 합으로 다시 계산한다")
    void recalculatesEstimatedCostAfterEdit() {
        mockFind();
        itinerary.getSteps().forEach(st -> ReflectionTestUtils.setField(st, "estimatedCost", BigDecimal.valueOf(10_000)));

        ItineraryResponse res = itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);

        BigDecimal expected = itinerary.getSteps().stream()
                .map(st -> BigDecimal.valueOf(10_000).add(
                        st.getTransportationCost() != null ? st.getTransportationCost() : BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(res.estimatedCost()).isEqualByComparingTo(expected);
        assertThat(expected).isGreaterThan(BigDecimal.valueOf(50_000));
    }

    @Test
    @DisplayName("편집은 일정 행 잠금을 먼저 잡는다")
    void locksItineraryBeforeEditing() {
        mockFind();

        itineraryService.deleteStep(ITINERARY_ID, USER_ID, 11L);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(itineraryRepository);
        order.verify(itineraryRepository).findByIdForUpdate(ITINERARY_ID);
        order.verify(itineraryRepository).findByIdWithDetails(ITINERARY_ID);
    }

    private ItineraryStep stepById(long id) {
        return itinerary.getSteps().stream().filter(st -> st.getId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void finalizationReadsLockedRevisionBeforeRecordingOneEvent() {
        mockFind();
        var order = org.mockito.Mockito.inOrder(itineraryRepository, editEventRepository);
        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);
        order.verify(itineraryRepository).findByIdForUpdate(ITINERARY_ID);
        order.verify(itineraryRepository).findByIdWithDetails(ITINERARY_ID);
        order.verify(editEventRepository).save(any());
        itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID);
        verify(editEventRepository, times(1)).save(any());
    }

    @Test
    void staleFinalizationPreservesDraft() {
        mockFind();
        assertThatThrownBy(() -> itineraryService.finalizeItinerary(ITINERARY_ID, USER_ID, 9999))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.ITINERARY_VERSION_CONFLICT);
        verify(editEventRepository, never()).save(any());
        assertThat(itinerary.getStatus()).isEqualTo(Itinerary.ItineraryStatus.DRAFT);
    }
}
