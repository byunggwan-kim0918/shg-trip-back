package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout;
import com.shg.trip.shgtrip.domain.tripchat.model.ChatState;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftEvent;
import com.shg.trip.shgtrip.domain.tripchat.model.EventOp;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldSource;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import com.shg.trip.shgtrip.domain.tripchat.model.PlaceMatch;
import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class TripRequestMapperTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 10);
    private static final Validator VALIDATOR = Validation.byDefaultProvider().configure()
            .clockProvider(() -> Clock.fixed(Instant.parse("2026-11-10T01:00:00Z"), ZoneId.of("Asia/Seoul")))
            .buildValidatorFactory().getValidator();

    @Test
    void explicitVisitReplyUsesTheSelectedNameAndLocalAppointment() {
        var fix = new TimedVisitFix("호수 산책", "마지막 날 호수 산책");
        var answer = fix.structuredAnswer("호수 | 2027-03-18 | 16:00 | 60");
        assertThat(answer.safeUpdates()).last().satisfies(u -> {
            assertThat(u.field()).isEqualTo("BOOKED");
            assertThat(u.value()).isEqualTo("호수");
            assertThat(u.date()).isEqualTo("2027-03-18");
            assertThat(u.time()).isEqualTo("16:00");
            assertThat(u.durationMinutes()).isEqualTo("60");
        });
        assertThat(TimedVisitFix.needsClearerAnswer(answer, "")).isFalse();
        assertThat(fix.structuredAnswer("호수 | 2027-02-30 | 16:00 | 60")).isNull();
    }

    @Test
    void 명시한_방문_시각이_취향에만_남으면_확인한다() {
        String place = "시립미술관";
        String timed = "마지막 날은 16시 시립미술관 관람으로 마칠게요";
        Events e = Events.busanTrip().user(DraftField.MUST_VISIT, place)
                .user(DraftField.PRIORITIES, "마지막 날 시립미술관 관람", timed);
        assertThat(map(e).blockers()).extracting(TripRequestMapper.Blocker::key).contains("visit_time");

        Events note = Events.busanTrip().user(DraftField.MUST_VISIT, place)
                .user(DraftField.NOTES, "마지막 날 16시 시립미술관 관람", timed);
        assertThat(map(note).blockers()).extracting(TripRequestMapper.Blocker::key).contains("visit_time");

        Events flexible = Events.busanTrip().user(DraftField.MUST_VISIT, place)
                .user(DraftField.PRIORITIES, place + " 관람", "첫날은 16시쯤 시립미술관에서 자유롭게 볼게요");
        assertThat(map(flexible).blockers()).extracting(TripRequestMapper.Blocker::key).doesNotContain("visit_time");
    }

    @Test
    void clientGenerationJsonCannotSupplyPrivateConsultationOrAnOwnedRevision() throws Exception {
        var json = com.fasterxml.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
        var request = json.readValue("""
                {"revision":{"itineraryId":7,"version":3,"visits":[],"excluded":{}},
                 "consultation":{"conditions":[],"asked":[],"matches":{},"accepted":[]}}
                """, ItineraryGenerateRequest.class);
        assertThat(request.revision()).isNull();
        assertThat(request.consultation()).isNull();
    }

    @Test
    void savedConditionsMapToTheSameRequestAfterARoundTripWithoutChatHistory() throws Exception {
        var draft = Events.busanTrip().draft();
        var state = new com.shg.trip.shgtrip.domain.tripchat.model.ChatState();
        var seed = com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation.from(draft, state);
        var json = com.fasterxml.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
        var restored = json.readValue(json.writeValueAsBytes(seed), seed.getClass()).resume();
        assertThat(restored.getTurns()).isEmpty();
        assertThat(TripRequestMapper.map(DraftFolder.fold(restored.getEvents()), restored.getMatches(), TODAY,
                restored.getAcceptedFeasibilityKeys()).request()).isEqualTo(
                TripRequestMapper.map(draft, Map.of(), TODAY, Set.of()).request());
    }

    private static TripRequestMapper.Result map(Events e) {
        return TripRequestMapper.map(e.draft(), Map.of(), TODAY, Set.of());
    }

    @Test
    @DisplayName("대화 조건을 기존 생성 요청으로 옮기고 요청 검증을 통과한다")
    void mapsToValidRequest() {
        TripRequestMapper.Result r = map(Events.busanTrip());

        ItineraryGenerateRequest req = r.request();
        assertThat(r.ready()).isTrue();
        assertThat(req.destination()).isEqualTo("부산");
        assertThat(req.startDate()).isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(req.endDate()).isEqualTo(LocalDate.of(2026, 11, 25));
        assertThat(req.companion()).isEqualTo("couple");
        assertThat(req.transportPref()).isEqualTo("car");
        assertThat(req.pace()).isEqualTo("relaxed");
        assertThat(req.themes()).containsExactly("ocean", "healing");
        assertThat(req.categories()).isNotEmpty();
        assertThat(req.mode()).isEqualTo(ItineraryGenerateRequest.PlanningMode.AUTO);
        assertThat(req.customPlaceNames()).isEmpty();
        assertThat(req.description()).isEqualTo("원하는 여행: 바다 보면서 느긋하게 쉬기");
        assertThat(r.days()).isEqualTo(6);
        assertThat(VALIDATOR.validate(req)).isEmpty();
        assertThat(r.notes().get(Slot.MOOD)).containsExactly("느긋한 일정 · 바다/해변·힐링 위주로 찾아요 (제안)");
    }

    @Test
    void 대화의_예약_시작_범위와_체류시간이_구조화_조건으로_전달된다() {
        String name = "시립미술관";
        var events = Events.busanTrip();
        var event = new com.shg.trip.shgtrip.domain.tripchat.model.Interpretation.Update("BOOKED", "add",
                name, "known", "user", "11월 22일 14시부터 15시 사이 시작, 75분 걸려", "2026-11-22",
                "14:00", "15:00", "75");
        var normalized = new com.shg.trip.shgtrip.domain.tripchat.model.Interpretation(
                List.of(event), null, null, null, null);
        var all = new java.util.ArrayList<>(events.list());
        var seq = new java.util.concurrent.atomic.AtomicLong(all.size());
        all.addAll(UpdateSanitizer.toEvents(normalized, Slot.ANCHORS, event.raw(), seq::incrementAndGet));
        var result = TripRequestMapper.map(DraftFolder.fold(all),
                Map.of(PlaceMatcher.key(DraftField.BOOKED, name), new PlaceMatch(8L, name, "ATTRACTION")),
                TODAY, Set.of());

        assertThat(result.ready()).isTrue();
        assertThat(result.request().reservations()).singleElement().satisfies(booking -> {
            assertThat(booking.placeId()).isEqualTo(8L);
            assertThat(booking.earliestStart()).isEqualTo(java.time.LocalTime.of(14, 0));
            assertThat(booking.latestStart()).isEqualTo(java.time.LocalTime.of(15, 0));
            assertThat(booking.durationMinutes()).isEqualTo(75);
        });
        assertThat(VALIDATOR.validate(result.request())).isEmpty();
    }

    /** 홋카이도 4박: 삿포로 2박 → 후라노 1박 → 삿포로 1박, 삿포로·오타루는 대중교통, 후라노·비에이는 렌터카. */
    private static Events hokkaidoTrip() {
        return Events.of().user(DraftField.DESTINATION, "홋카이도")
                .user(DraftField.START_DATE, "2026-12-03", "12월 3일부터 7일까지")
                .user(DraftField.END_DATE, "2026-12-07", "12월 3일부터 7일까지")
                .user(DraftField.VISIT_AREAS, "삿포로").user(DraftField.VISIT_AREAS, "오타루")
                .user(DraftField.VISIT_AREAS, "후라노").user(DraftField.VISIT_AREAS, "비에이")
                .user(DraftField.COMPANION, "couple", "둘이")
                .user(DraftField.TRANSPORT, "mixed", "삿포로·오타루는 대중교통, 후라노·비에이는 렌터카")
                .user(DraftField.AREA_TRANSPORT, "삿포로|transit").user(DraftField.AREA_TRANSPORT, "오타루|transit")
                .user(DraftField.AREA_TRANSPORT, "후라노|car").user(DraftField.AREA_TRANSPORT, "비에이|car")
                .user(DraftField.STAYS, "삿포로|2,후라노|1,삿포로|1", "삿포로 2박, 후라노 1박, 마지막 날 삿포로 1박")
                .outcome(Slot.ANCHORS, FieldStatus.NONE);
    }

    @Test
    @DisplayName("여러 지역 여행의 들를 지역·숙박 순서·지역별 이동을 잃지 않고 생성 요청에 담는다")
    void multiAreaTripKeepsLayout() {
        TripRequestMapper.Result r = map(hokkaidoTrip());

        ItineraryGenerateRequest req = r.request();
        assertThat(req.destination()).isEqualTo("홋카이도");
        assertThat(req.layout().visitAreas()).containsExactly("삿포로", "오타루", "후라노", "비에이");
        assertThat(req.layout().stays()).containsExactly(new TripLayout.Stay("삿포로", 2),
                new TripLayout.Stay("후라노", 1), new TripLayout.Stay("삿포로", 1));
        assertThat(req.layout().transports()).containsExactly(new TripLayout.AreaTransport("삿포로", "transit"),
                new TripLayout.AreaTransport("오타루", "transit"), new TripLayout.AreaTransport("후라노", "car"),
                new TripLayout.AreaTransport("비에이", "car"));
        assertThat(map(hokkaidoTrip().user(DraftField.AREA_TRANSPORT, "오타루|taxi")).request().layout().transports())
                .as("택시로 다니는 지역은 대중교통과 따로 남는다").contains(new TripLayout.AreaTransport("오타루", "taxi"));
        assertThat(VALIDATOR.validate(req)).isEmpty();
        assertThat(r.notes().get(Slot.ANCHORS)).noneMatch(n -> n.equals(GeneratorSupport.STAYS_MISMATCH));
    }

    @Test
    @DisplayName("확인 화면 요약에 들를 지역·지역별 이동·숙박 순서를 보인다")
    void summaryShowsLayout() {
        com.shg.trip.shgtrip.domain.tripchat.model.Draft draft = hokkaidoTrip().draft();

        assertThat(SummaryBuilder.value(Slot.CITY, draft, TODAY)).isEqualTo("홋카이도 (삿포로·오타루·후라노·비에이)");
        assertThat(SummaryBuilder.value(Slot.TRANSPORT, draft, TODAY)).contains("삿포로 대중교통", "후라노 자동차");
        assertThat(SummaryBuilder.value(Slot.ANCHORS, draft, TODAY)).contains("숙박: 삿포로 2박 → 후라노 1박 → 삿포로 1박");
    }

    @Test
    @DisplayName("숙박 박 수 합이 여행 박 수와 다르면 알리고, 지역을 말하지 않은 여행은 뼈대를 보내지 않는다")
    void staysMismatchAndNoLayout() {
        TripRequestMapper.Result r = map(hokkaidoTrip().user(DraftField.STAYS, "삿포로|2,후라노|1,삿포로|1,오타루|1"));

        assertThat(r.notes().get(Slot.ANCHORS)).contains(GeneratorSupport.STAYS_MISMATCH);
        assertThat(map(Events.busanTrip()).request().layout()).isNull();
    }

    @Test
    @DisplayName("찾지 못한 꼭 갈 곳이 여섯 곳이어도 모두 꼭 할 경험으로 넘긴다")
    void sixUnmatchedMustVisitsAreKept() {
        Events trip = hokkaidoTrip();
        for (String place : List.of("오타루 운하", "기타이치 글라스 3호관", "오타루 덴구야마 로프웨이", "팜 도미타",
                "비에이 청의 호수", "흰수염 폭포")) {
            trip.user(DraftField.MUST_VISIT, place);
        }

        TripRequestMapper.Result r = map(trip);

        assertThat(r.request().requiredExperiences()).extracting(ItineraryGenerateRequest.RequiredExperience::text)
                .contains("흰수염 폭포").hasSize(6);
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
        assertThat(r.notes().get(Slot.ANCHORS)).noneMatch(n -> n.equals(GeneratorSupport.MUST_VISIT_TRIMMED));
    }

    @Test
    @DisplayName("같은 도시로 돌아오는 숙박은 순서대로 남고, 숙박을 고쳐 말하면 전체가 바뀐다")
    void returningStayKeepsOrder() {
        Events trip = Events.of().user(DraftField.DESTINATION, "서울·부산")
                .user(DraftField.START_DATE, "2026-12-03").user(DraftField.END_DATE, "2026-12-06")
                .user(DraftField.STAYS, "서울|1,부산|1,서울|1", "서울 1박, 부산 1박, 다시 서울 1박")
                .outcome(Slot.ANCHORS, FieldStatus.NONE);

        TripRequestMapper.Result r = map(trip);
        assertThat(r.request().layout().stays()).containsExactly(new TripLayout.Stay("서울", 1),
                new TripLayout.Stay("부산", 1), new TripLayout.Stay("서울", 1));
        assertThat(r.notes().get(Slot.ANCHORS)).noneMatch(n -> n.equals(GeneratorSupport.STAYS_MISMATCH));
        assertThat(map(trip.user(DraftField.STAYS, "서울|1,부산|2", "부산은 2박으로")).request().layout().stays())
                .containsExactly(new TripLayout.Stay("서울", 1), new TripLayout.Stay("부산", 2));
    }

    @Test
    @DisplayName("지역별 이동을 고쳐 말하면 나중 값을 쓰고, 여행지 자체는 들를 지역으로 세지 않는다")
    void areaTransportCorrectionAndDestinationArea() {
        TripRequestMapper.Result r = map(hokkaidoTrip().user(DraftField.AREA_TRANSPORT, "삿포로|car")
                .user(DraftField.VISIT_AREAS, "홋카이도"));

        assertThat(r.request().layout().transports()).first()
                .isEqualTo(new TripLayout.AreaTransport("삿포로", "car"));
        assertThat(r.request().layout().visitAreas()).doesNotContain("홋카이도");
    }

    @Test
    @DisplayName("대중교통만 다닌다는 조건은 walk·any로 바꾸지 않고 transit으로 보내며 조회 결과에 따른 추정 구분을 알린다")
    void transitIsKeptAsConstraint() {
        TripRequestMapper.Result r = map(Events.busanTrip().user(DraftField.TRANSPORT, "transit", "대중교통"));

        assertThat(r.request().transportPref()).isEqualTo("transit");
        assertThat(r.request().description()).contains("이동: 대중교통(차 없음)");
        assertThat(r.notes().get(Slot.TRANSPORT)).singleElement().asString().contains("확인하지 못한 구간은 추정");
    }

    @Test
    @DisplayName("망설이는 도보 의도는 확정하지 않는다")
    void tentativeWalkIsAny() {
        TripRequestMapper.Result r = map(Events.busanTrip().clearSlot(Slot.TRANSPORT)
                .tentative(DraftField.TRANSPORT, "walk", "흠 걸어서?"));

        assertThat(r.request().transportPref()).isEqualTo("any");
    }

    @Test
    @DisplayName("예약한 숙소가 DB 숙소와 맞으면 전 일정 숙소로 고정한다")
    void bookedLodgingIsFixed() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .user(DraftField.LODGING_STATE, "booked", "파라다이스 호텔 예약했어")
                .user(DraftField.LODGING, "파라다이스 호텔", "파라다이스 호텔 예약했어");
        Map<String, PlaceMatch> matches = Map.of(PlaceMatcher.key(DraftField.LODGING, "파라다이스 호텔"),
                new PlaceMatch(77L, "파라다이스 호텔 부산", "LODGING"));

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request().selectedPlaceIds()).containsExactly(77L);
        assertThat(r.request().mode()).isEqualTo(ItineraryGenerateRequest.PlanningMode.MANUAL);
        assertThat(r.notes().get(Slot.ANCHORS)).contains("파라다이스 호텔 부산 · 모든 날 이 숙소 기준으로 짜요.");
    }

    @Test
    @DisplayName("숙소 희망 지역은 예약이 아니라 참고 문구로만 보낸다")
    void lodgingWishIsReference() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .user(DraftField.LODGING_STATE, "wish", "해운대에서 자고 싶고")
                .user(DraftField.LODGING, "해운대", "해운대에서 자고 싶고")
                .user(DraftField.MUST_VISIT, "블루라인파크");

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().selectedPlaceIds()).isEmpty();
        assertThat(r.request().description()).contains("숙소: 해운대 쪽 희망").contains("가고 싶은 곳: 블루라인파크");
        assertThat(r.notes().get(Slot.ANCHORS)).contains(GeneratorSupport.LODGING_REFERENCE,
                "블루라인파크 · " + GeneratorSupport.PLACE_BY_AREA);
    }

    @Test
    @DisplayName("피할 장소는 이름 목록으로 따로 보내고 요청 문장은 사용자 말 그대로 둔다")
    void avoidPlaceNamesTravelSeparately() {
        Events e = Events.busanTrip()
                .user(DraftField.AVOID_PLACES, "감천문화마을")
                .user(DraftField.NOTES, "감천문화마을은 빼줘")
                .user(DraftField.FOOD_AVOID, "해산물");

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().description()).contains("못 먹거나 피할 음식: 해산물", "기타: 감천문화마을은 빼줘");
        assertThat(r.request().avoidPlaceNames()).containsExactly("감천문화마을");
        assertThat(r.request().avoidPlaceIds()).isNull();
        assertThat(r.notes().get(Slot.EXTRAS)).contains("감천문화마을 · " + GeneratorSupport.AVOID_PLACE_NOT_FOUND);
    }

    @Test
    @DisplayName("못 먹는 음식·피할 활동은 정해진 종류면 추론한 항목까지 조건으로 보내고, 그 밖은 참고만 한다고 안내한다")
    void restrictionsFromChatItems() {
        Events e = Events.busanTrip()
                .user(DraftField.FOOD_AVOID, "해산물").user(DraftField.FOOD_AVOID, "술")
                .user(DraftField.FOOD_AVOID, "매운 음식").inferred(DraftField.FOOD_AVOID, "돼지고기")
                .user(DraftField.AVOID_ACTIVITIES, "등산").user(DraftField.AVOID_ACTIVITIES, "종교 시설")
                .user(DraftField.AVOID_ACTIVITIES, "술집");

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().restrictions()).containsExactly(PlaceRestriction.SEAFOOD, PlaceRestriction.NIGHTLIFE,
                PlaceRestriction.PORK, PlaceRestriction.HIKING, PlaceRestriction.RELIGIOUS);
        assertThat(r.notes().get(Slot.EXTRAS)).contains(
                "해산물 · " + GeneratorSupport.FOOD_EXCLUDED, "술 · " + GeneratorSupport.BAR_EXCLUDED,
                "매운 음식 · " + GeneratorSupport.RESTRICTION_REFERENCE,
                "돼지고기 · " + GeneratorSupport.FOOD_EXCLUDED,
                "등산 · " + GeneratorSupport.HIKING_EXCLUDED, "종교 시설 · " + GeneratorSupport.ACTIVITY_EXCLUDED,
                "술집 · " + GeneratorSupport.BAR_EXCLUDED);
        assertThat(r.request().description()).contains("못 먹거나 피할 음식: 해산물, 술, 매운 음식, 돼지고기",
                "피하고 싶은 활동: 등산, 종교 시설, 술집");
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
    }

    @Test
    @DisplayName("모델이 종류 이름 뒤에 말을 덧붙이거나 여러 개를 적어도 알아보고, 먹을 수 있다는 말과 다른 낱말 속 이름은 맞추지 않는다")
    void restrictionNamesWithExtraWords() {
        assertThat(GeneratorSupport.restrictionsOf("해산물 알레르기")).containsExactly(PlaceRestriction.SEAFOOD);
        assertThat(GeneratorSupport.restrictionsOf("종교 시설")).containsExactly(PlaceRestriction.RELIGIOUS);
        assertThat(GeneratorSupport.restrictionsOf("트레킹")).containsExactly(PlaceRestriction.TREKKING);
        assertThat(GeneratorSupport.restrictionNote(PlaceRestriction.TREKKING)).isEqualTo(GeneratorSupport.TREKKING_EXCLUDED);
        assertThat(GeneratorSupport.restrictionsOf("술")).containsExactly(PlaceRestriction.NIGHTLIFE);
        assertThat(GeneratorSupport.restrictionsOf("돼지고기, 소고기"))
                .containsExactly(PlaceRestriction.PORK, PlaceRestriction.BEEF);
        assertThat(GeneratorSupport.restrictionsOf("해산물은 괜찮고 매운 거")).isEmpty();
        assertThat(GeneratorSupport.restrictionsOf("해산물은 괜찮은데 매운 건 못 먹어요")).isEmpty();
        assertThat(GeneratorSupport.restrictionsOf("해산물 안 좋아함")).containsExactly(PlaceRestriction.SEAFOOD);
        assertThat(GeneratorSupport.restrictionsOf("등산은 싫어")).containsExactly(PlaceRestriction.HIKING);
        assertThat(GeneratorSupport.restrictionsOf("놀이공원 말고")).containsExactly(PlaceRestriction.THEME_PARK);
        assertThat(GeneratorSupport.restrictionsOf("쇼핑센터")).containsExactly(PlaceRestriction.SHOPPING);
        assertThat(GeneratorSupport.restrictionsOf("트레킹 코스")).containsExactly(PlaceRestriction.TREKKING);
        assertThat(GeneratorSupport.restrictionsOf("돼지고기 요리")).containsExactly(PlaceRestriction.PORK);
        assertThat(GeneratorSupport.restrictionsOf("놀이공원 같은 곳")).containsExactly(PlaceRestriction.THEME_PARK);
        assertThat(GeneratorSupport.restrictionsOf("날것(회)")).containsExactly(PlaceRestriction.RAW);
        assertThat(GeneratorSupport.restrictionsOf("술집 같은 곳")).containsExactly(PlaceRestriction.NIGHTLIFE);
        assertThat(GeneratorSupport.restrictionsOf("등산이나 트레킹"))
                .containsExactly(PlaceRestriction.HIKING, PlaceRestriction.TREKKING);
        assertThat(GeneratorSupport.restrictionsOf("박물관 근처 카페")).isEmpty();
        assertThat(GeneratorSupport.restrictionsOf("고기국수")).isEmpty();
        assertThat(GeneratorSupport.restrictionsOf("미술관 관람")).isEmpty();
        assertThat(GeneratorSupport.restrictionsOf("물고기")).isEmpty();
        assertThat(GeneratorSupport.restrictionsOf("매운 음식")).isEmpty();
    }

    @Test
    @DisplayName("모든 조건 종류는 대화에서 고를 이름이 있다")
    void everyRestrictionHasChatName() {
        for (PlaceRestriction r : PlaceRestriction.values()) {
            String label = GeneratorSupport.restrictionLabel(r);
            assertThat(label).as(r.name()).isNotEqualTo(r.name());
            assertThat(GeneratorSupport.restrictionsOf(label)).as(label).containsExactly(r);
        }
    }

    @Test
    @DisplayName("대화 프롬프트가 적게 하는 이름은 모두 조건 종류로 알아보고, 모든 종류가 프롬프트에 나온다")
    void promptNamesMatchRestrictions() throws IOException {
        String prompt = new ClassPathResource("prompts/trip-chat-turn.txt")
                .getContentAsString(StandardCharsets.UTF_8);
        Matcher rows = Pattern
                .compile("\\| (?:FOOD_AVOID|AVOID_ACTIVITIES) \\(목록\\) \\| (.+?) 중 맞는 이름").matcher(prompt);
        Set<PlaceRestriction> named = EnumSet.noneOf(PlaceRestriction.class);
        int rowCount = 0;
        while (rows.find()) {
            rowCount++;
            for (String name : rows.group(1).split("·")) {
                List<PlaceRestriction> found = GeneratorSupport.restrictionsOf(name);
                assertThat(found).as(name).hasSize(1);
                named.addAll(found);
            }
        }
        assertThat(rowCount).isEqualTo(2);
        assertThat(named).containsExactlyInAnyOrder(PlaceRestriction.values());
    }

    @Test
    @DisplayName("한 항목에 종류가 여럿이면 종류마다 이름을 붙여 따로 안내한다")
    void multipleRestrictionsInOneItem() {
        Events e = Events.busanTrip().user(DraftField.AVOID_ACTIVITIES, "술집, 등산");

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().restrictions()).containsExactly(PlaceRestriction.NIGHTLIFE, PlaceRestriction.HIKING);
        assertThat(r.notes().get(Slot.EXTRAS)).contains("술집 · " + GeneratorSupport.BAR_EXCLUDED,
                "등산 · " + GeneratorSupport.HIKING_EXCLUDED);
    }

    @Test
    @DisplayName("좋아하는 음식 안내는 참고만 한다고 하고, 못 먹는 음식은 뺀다고 따로 안내한다")
    void likesAndAvoidsGetSeparateNotes() {
        Events e = Events.busanTrip().user(DraftField.FOOD_LIKES, "국밥").user(DraftField.FOOD_AVOID, "해산물");

        TripRequestMapper.Result r = map(e);

        assertThat(r.notes().get(Slot.EXTRAS)).contains(GeneratorSupport.CONDITIONS_REFERENCE,
                "해산물 · " + GeneratorSupport.FOOD_EXCLUDED);
        assertThat(GeneratorSupport.CONDITIONS_REFERENCE).doesNotContain("활동");
    }

    @Test
    @DisplayName("이름이 맞은 피할 장소는 id와 맞춘 장소 이름으로 보내고, 꼭 넣을 장소와 겹치면 빼지 않는다")
    void matchedAvoidPlacesAreSentById() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .user(DraftField.MUST_VISIT, "해운대해수욕장")
                .user(DraftField.MUST_VISIT, "개미집")
                .user(DraftField.AVOID_PLACES, "감천문화마을")
                .user(DraftField.AVOID_PLACES, "해운대")
                .user(DraftField.AVOID_PLACES, "부산역")
                .user(DraftField.AVOID_PLACES, "할매국밥");
        Map<String, PlaceMatch> matches = Map.of(
                PlaceMatcher.key(DraftField.MUST_VISIT, "해운대해수욕장"), new PlaceMatch(5L, "해운대해수욕장", "ATTRACTION"),
                PlaceMatcher.key(DraftField.MUST_VISIT, "개미집"), new PlaceMatch(6L, "개미집", "DINING"),
                PlaceMatcher.key(DraftField.AVOID_PLACES, "감천문화마을"), new PlaceMatch(9L, "감천문화마을", "ATTRACTION"),
                PlaceMatcher.key(DraftField.AVOID_PLACES, "해운대"), new PlaceMatch(5L, "해운대해수욕장", "ATTRACTION"),
                PlaceMatcher.key(DraftField.AVOID_PLACES, "부산역"), new PlaceMatch(3L, "부산역", "TRANSIT_HUB"),
                PlaceMatcher.key(DraftField.AVOID_PLACES, "할매국밥"), new PlaceMatch(8L, "할매국밥", "DINING"));

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request().avoidPlaceIds()).containsExactly(9L, 8L);
        assertThat(r.request().selectedPlaceIds()).containsExactly(5L, 6L);
        assertThat(r.request().avoidPlaceNames()).containsExactly("감천문화마을", "할매국밥");
        assertThat(r.notes().get(Slot.ANCHORS)).contains("해운대해수욕장 · " + GeneratorSupport.PLACE_INCLUDED,
                "개미집(식당) · " + GeneratorSupport.PLACE_INCLUDED);
        assertThat(r.notes().get(Slot.EXTRAS)).contains("감천문화마을 · " + GeneratorSupport.AVOID_PLACE_EXCLUDED,
                "해운대해수욕장 · " + GeneratorSupport.AVOID_PLACE_KEPT, "부산역 · " + GeneratorSupport.AVOID_PLACE_HUB,
                "할매국밥(식당) · " + GeneratorSupport.AVOID_PLACE_EXCLUDED);
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
    }

    @Test
    @DisplayName("피할 장소는 10곳까지 보내고, 이미 넣은 장소를 다시 말한 것은 상한 안내 없이 넘긴다")
    void avoidPlacesAreCappedAtTen() {
        Events e = Events.busanTrip();
        java.util.Map<String, PlaceMatch> matches = new java.util.HashMap<>();
        for (int i = 1; i <= 10; i++) {
            e.user(DraftField.AVOID_PLACES, "장소" + i);
            matches.put(PlaceMatcher.key(DraftField.AVOID_PLACES, "장소" + i), new PlaceMatch((long) i, "장소" + i, "ATTRACTION"));
        }
        e.user(DraftField.AVOID_PLACES, "장소1 다시").user(DraftField.AVOID_PLACES, "열한번째");
        matches.put(PlaceMatcher.key(DraftField.AVOID_PLACES, "장소1 다시"), new PlaceMatch(1L, "장소1", "ATTRACTION"));
        matches.put(PlaceMatcher.key(DraftField.AVOID_PLACES, "열한번째"), new PlaceMatch(11L, "열한번째", "ATTRACTION"));

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request().avoidPlaceIds()).hasSize(10).doesNotContain(11L);
        assertThat(r.notes().get(Slot.EXTRAS)).contains("열한번째 · " + GeneratorSupport.AVOID_PLACES_FULL)
                .doesNotContain("장소1 · " + GeneratorSupport.AVOID_PLACES_FULL);
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
    }

    @Test
    @DisplayName("1인 예산은 인원을 곱하고, 인원을 모르거나 숙박 제외면 금액을 보내지 않는다")
    void budgetScopes() {
        Events perPerson = Events.busanTrip().user(DraftField.BUDGET, "300000").user(DraftField.BUDGET_SCOPE, "per_person");
        assertThat(map(perPerson).request().budget()).isEqualByComparingTo(new BigDecimal("600000"));

        Events unknownParty = Events.busanTrip().clearSlot(Slot.COMPANY)
                .user(DraftField.BUDGET, "300000").user(DraftField.BUDGET_SCOPE, "per_person");
        TripRequestMapper.Result r = map(unknownParty);
        assertThat(r.request().budget()).isNull();
        assertThat(r.notes().get(Slot.EXTRAS)).contains(GeneratorSupport.BUDGET_NEEDS_PARTY);

        Events noLodging = Events.busanTrip().user(DraftField.BUDGET, "500000")
                .user(DraftField.BUDGET_SCOPE, "excluding_lodging");
        assertThat(map(noLodging).request().budget()).isNull();
    }

    @Test
    @DisplayName("하루 5만원 미만 예산은 생성 전에 보완을 요청한다")
    void budgetFloorBlocks() {
        TripRequestMapper.Result r = map(Events.busanTrip().user(DraftField.BUDGET, "200000"));

        assertThat(r.ready()).isFalse();
        assertThat(r.blockers()).extracting(TripRequestMapper.Blocker::key).containsExactly("budget_floor");
    }

    @Test
    void budgetScopeCorrectionKeepsTheCapAndAmount() {
        Events trip = Events.busanTrip().user(DraftField.BUDGET, "500000")
                .user(DraftField.BUDGET_POLICY, "cap").user(DraftField.BUDGET_SCOPE, "excluding_lodging");
        assertThat(map(trip).blockers()).extracting(TripRequestMapper.Blocker::key).containsExactly("budget_cap_scope");

        var corrected = map(trip.user(DraftField.BUDGET_SCOPE, "total")).request();
        assertThat(corrected.budget()).isEqualByComparingTo("500000");
        assertThat(corrected.budgetPolicy()).isEqualTo(ItineraryGenerateRequest.BudgetPolicy.CAP);
    }

    @Test
    @DisplayName("날짜가 없거나 생성할 수 없는 날짜면 보완을 요청한다")
    void dateBlockers() {
        assertThat(map(Events.busanTrip().clearSlot(Slot.DATES)).blockers())
                .extracting(TripRequestMapper.Blocker::key).containsExactly("dates_missing");
        assertThat(map(Events.busanTrip().user(DraftField.END_DATE, "2026-11-20")).blockers())
                .extracting(TripRequestMapper.Blocker::key).containsExactly("dates_day_trip");
        assertThat(map(Events.busanTrip().user(DraftField.END_DATE, "2026-12-05")).blockers())
                .extracting(TripRequestMapper.Blocker::key).containsExactly("dates_too_long");
        assertThat(map(Events.busanTrip().user(DraftField.START_DATE, "2026-11-01")).blockers())
                .extracting(TripRequestMapper.Blocker::key).containsExactly("dates_past");
    }

    @Test
    @DisplayName("대략 날짜만 있으면 그 시기의 실제 날짜를 보완 예시로 준다")
    void approxDateBlockerSuggestsRanges() {
        TripRequestMapper.Result r = map(Events.busanTrip().clearSlot(Slot.DATES)
                .user(DraftField.DATE_APPROX, "11|mid", "11월 중순쯤"));

        TripRequestMapper.Blocker b = r.blockers().get(0);
        assertThat(b.description()).startsWith("11월 중순쯤이라고 했어요.");
        assertThat(b.examples()).contains("11월 20일(금)부터 22일(일)까지");
    }

    @Test
    @DisplayName("추가 요청이 500자를 넘으면 자르지 않고 보완을 요청한다")
    void longDescriptionBlocksWithoutTruncation() {
        Events e = Events.busanTrip();
        for (int i = 0; i < 12; i++) e.user(DraftField.NOTES, "부탁 " + i + " " + "가".repeat(50));

        TripRequestMapper.Result r = map(e);

        assertThat(r.ready()).isFalse();
        assertThat(r.description().length()).isGreaterThan(TripRequestMapper.MAX_DESCRIPTION);
        assertThat(r.blockers()).extracting(TripRequestMapper.Blocker::key).containsExactly("description_too_long");
    }

    @Test
    @DisplayName("취향을 말했지만 분류가 없으면 기본 취향을 쓴다고 알린다")
    void unclassifiedTasteIsDisclosed() {
        Events e = Events.busanTrip().clearSlot(Slot.MOOD).user(DraftField.PRIORITIES, "맛집 위주로 다니기");

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().themes()).isEqualTo(GeneratorSupport.DEFAULT_THEMES);
        assertThat(r.notes().get(Slot.MOOD)).containsExactly(GeneratorSupport.UNCLASSIFIED_TASTE);
    }

    @Test
    @DisplayName("한적한 곳 테마만 있으면 검색할 주제가 없어 기본 취향을 더하고 성향은 남긴다")
    void quietThemeAloneGetsDefaultTopics() {
        Events e = Events.busanTrip().clearSlot(Slot.MOOD).inferred(DraftField.THEMES, "quiet");

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().themes()).contains("quiet").containsAll(GeneratorSupport.DEFAULT_THEMES);
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
    }

    @Test
    @DisplayName("취향을 맡기면 기본 취향으로 채우고 제안이라고 표시한다")
    void delegatedTasteUsesDefaults() {
        Events e = Events.busanTrip().clearSlot(Slot.MOOD).outcome(Slot.MOOD, FieldStatus.DELEGATED);

        TripRequestMapper.Result r = map(e);

        assertThat(r.request().themes()).isEqualTo(GeneratorSupport.DEFAULT_THEMES);
        assertThat(r.request().categories()).isNotEmpty();
        assertThat(r.notes().get(Slot.MOOD)).containsExactly(GeneratorSupport.DEFAULT_TASTE);
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
    }

    @Test
    @DisplayName("시작일과 박 수만 있으면 종료일을 계산한다")
    void endDateFromNights() {
        TripRequestMapper.Result r = map(Events.busanTrip().clearSlot(Slot.DATES)
                .user(DraftField.START_DATE, "2026-11-20", "20일부터")
                .user(DraftField.NIGHTS, "2", "2박 3일"));

        assertThat(r.ready()).isTrue();
        assertThat(r.request().endDate()).isEqualTo(LocalDate.of(2026, 11, 22));
        assertThat(r.days()).isEqualTo(3);
    }

    @Test
    @DisplayName("모델이 추론한 숙소·장소는 고정하지 않는다")
    void inferredAnchorsAreIgnored() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .inferred(DraftField.LODGING_STATE, "booked")
                .inferred(DraftField.LODGING, "파라다이스 호텔")
                .inferred(DraftField.MUST_VISIT, "해운대");
        Map<String, PlaceMatch> matches = Map.of(
                PlaceMatcher.key(DraftField.LODGING, "파라다이스 호텔"), new PlaceMatch(77L, "파라다이스 호텔 부산", "LODGING"),
                PlaceMatcher.key(DraftField.MUST_VISIT, "해운대"), new PlaceMatch(5L, "해운대해수욕장", "SIGHT"));

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request().selectedPlaceIds()).isEmpty();
        assertThat(r.request().mode()).isEqualTo(ItineraryGenerateRequest.PlanningMode.AUTO);
    }

    @Test
    @DisplayName("고정 장소를 처리 한도에 맞춰 낮추지 않고 사용자에게 우선순위를 확인한다")
    void placesOverLimitNeedAnExplicitChoice() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS);
        Map<String, PlaceMatch> matches = new java.util.HashMap<>();
        for (int i = 1; i <= 11; i++) {
            e.user(DraftField.MUST_VISIT, "장소" + i);
            matches.put(PlaceMatcher.key(DraftField.MUST_VISIT, "장소" + i), new PlaceMatch((long) i, "장소" + i, "SIGHT"));
        }

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request()).isNull();
        assertThat(r.blockers()).extracting(TripRequestMapper.Blocker::key).containsExactly("required_visits_limit");
    }

    @Test
    void keepsTheVenueFromTheOriginalMealRequest() {
        String requested = "점심으로 새봄식당에서 칼국수를 먹고 싶어요.";
        var trip = Events.busanTrip().user(DraftField.PRIORITIES, "칼국수", requested);
        assertThat(map(trip).request().description()).contains("칼국수", requested);
    }

    @Test
    void keepsRequiredEveningWhenTheExtractorOnlyRecordedAPriority() {
        Events trip = Events.busanTrip()
                .user(DraftField.PRIORITIES, "광안리 야경 보기", "광안리 야경은 필수고")
                .user(DraftField.PRIORITIES, "해운대 일출 보기", "해운대 일출은 필수가 아니야");
        assertThat(map(trip).request().requiredExperiences()).containsExactly(
                new ItineraryGenerateRequest.RequiredExperience("광안리 야경", "광안리", "evening"));
    }

    @Test
    @DisplayName("이름으로 찾지 못한 꼭 갈 곳은 지역 낱말과 시간대를 필수 경험으로 넘긴다")
    void unmatchedMustVisitBecomesRequiredExperience() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .user(DraftField.MUST_VISIT, "광안리 야경")
                .user(DraftField.MUST_VISIT, "해운대 일출")
                .user(DraftField.MUST_VISIT, "부산 야경")
                .user(DraftField.MUST_VISIT, "야시장")
                .user(DraftField.MUST_VISIT, "블루라인파크");
        Map<String, PlaceMatch> matches = Map.of(PlaceMatcher.key(DraftField.MUST_VISIT, "블루라인파크"),
                new PlaceMatch(9L, "해운대블루라인파크", "SIGHT"));

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request().requiredExperiences()).containsExactly(
                new ItineraryGenerateRequest.RequiredExperience("광안리 야경", "광안리", "evening"),
                new ItineraryGenerateRequest.RequiredExperience("해운대 일출", "해운대", "morning"));
        assertThat(r.request().selectedPlaceIds()).containsExactly(9L);
        assertThat(r.request().description()).contains("가고 싶은 곳: 광안리 야경, 해운대 일출, 부산 야경, 야시장");
        assertThat(r.notes().get(Slot.ANCHORS)).contains("광안리 야경 · " + GeneratorSupport.PLACE_BY_AREA,
                "부산 야경 · " + GeneratorSupport.PLACE_REFERENCE, "야시장 · " + GeneratorSupport.PLACE_REFERENCE);
        assertThat(VALIDATOR.validate(r.request())).isEmpty();
        assertThat(map(Events.busanTrip()).request().requiredExperiences()).isNull();
    }

    @Test
    @DisplayName("지역 낱말은 시간대 낱말·조사·여행지 이름·종류만 있는 낱말을 뺀 나머지다")
    void areaKeywordSkipsTimingDestinationAndGenericWords() {
        assertThat(TripRequestMapper.areaKeyword("광안리야경", "부산")).isEqualTo("광안리");
        assertThat(TripRequestMapper.areaKeyword("광안리에서 야경", "부산")).isEqualTo("광안리");
        assertThat(TripRequestMapper.areaKeyword("부산 감천문화마을", "부산광역시")).isEqualTo("감천문화마을");
        assertThat(TripRequestMapper.areaKeyword("해운대 블루라인파크 야경 꼭", "부산")).isEqualTo("해운대 블루라인파크");
        assertThat(TripRequestMapper.areaKeyword("부산 야경", "부산, 경주")).isNull();
        assertThat(TripRequestMapper.areaKeyword("제주도 노을", "제주")).isNull();
        assertThat(TripRequestMapper.areaKeyword("밤바다", "여수")).isNull();
    }

    @Test
    @DisplayName("시간대 낱말은 낱말 끝에 올 때만 본다. 이름 앞의 낱말(아침고요수목원)은 시간대가 아니다")
    void timingOnlyFromWordEnd() {
        assertThat(GeneratorSupport.experienceTiming("광안리야경")).isEqualTo("evening");
        assertThat(GeneratorSupport.experienceTiming("해운대 일출")).isEqualTo("morning");
        assertThat(GeneratorSupport.experienceTiming("일출 야경")).isNull();
        assertThat(GeneratorSupport.experienceTiming("아침고요수목원")).isNull();
        assertThat(GeneratorSupport.experienceTiming("둘째 날 아침은 언덕 공원 산책")).isEqualTo("morning");
        assertThat(GeneratorSupport.experienceTiming("둘째 날 아침고요수목원은 산책")).isNull();
        assertThat(TripRequestMapper.areaKeyword("아침고요수목원", "가평")).isEqualTo("아침고요수목원");
    }

    @Test
    void mealAssignmentRetainsTheUserScopeAndDoesNotPromoteASuggestion() {
        var events = Events.busanTrip()
                .user(DraftField.PRIORITIES, "매일 점심은 중국 음식", "점심은 중국 음식")
                .user(DraftField.PRIORITIES, "저녁은 국수", "저녁은 가능하면 국수가 좋아요")
                .inferred(DraftField.PRIORITIES, "아침은 죽");

        assertThat(map(events).request().description()).contains("점심은 중국 음식", "저녁은 가능하면 국수가 좋아요")
                .doesNotContain("매일 점심", "저녁은 국수", "아침은 죽");
    }

    @Test
    @DisplayName("하고 싶은 것이 많으면 최근 바람부터 상한까지 말한 순서대로 싣고, 줄였다고 알린다")
    void prioritiesTextIsCapped() {
        Events e = Events.busanTrip();
        for (int i = 0; i < 20; i++) e.user(DraftField.PRIORITIES, "바다 앞 카페에서 오래 쉬기 " + i);

        TripRequestMapper.Result r = map(e);
        String wishes = r.request().description().split(" / ")[0];

        assertThat(wishes).doesNotContain("바다 보면서 느긋하게 쉬기").endsWith("오래 쉬기 19");
        assertThat(wishes.indexOf("쉬기 18")).isLessThan(wishes.indexOf("쉬기 19"));
        assertThat(wishes.length() - "원하는 여행: ".length()).isLessThanOrEqualTo(TripRequestMapper.MAX_PRIORITIES_TEXT);
        assertThat(r.notes().get(Slot.MOOD)).contains(GeneratorSupport.PRIORITIES_TRIMMED);
    }

    @Test
    @DisplayName("꼭 넣기로 해 빼지 않는 피할 장소는 이름 목록에 넣지 않는다")
    void keptAvoidPlaceIsNotListed() {
        Events e = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .user(DraftField.MUST_VISIT, "해운대해수욕장")
                .user(DraftField.AVOID_PLACES, "해운대");
        Map<String, PlaceMatch> matches = Map.of(
                PlaceMatcher.key(DraftField.MUST_VISIT, "해운대해수욕장"), new PlaceMatch(5L, "해운대해수욕장", "ATTRACTION"),
                PlaceMatcher.key(DraftField.AVOID_PLACES, "해운대"), new PlaceMatch(5L, "해운대해수욕장", "ATTRACTION"));

        TripRequestMapper.Result r = TripRequestMapper.map(e.draft(), matches, TODAY, Set.of());

        assertThat(r.request().avoidPlaceNames()).isNull();
        assertThat(r.request().selectedPlaceIds()).containsExactly(5L);
    }

    @Test
    void restoredConsultationDoesNotPinIllustrationsAndOptionalVisits() {
        var trip = Events.busanTrip().clearSlot(Slot.ANCHORS)
                .user(DraftField.MUST_VISIT, "수변공원", "예를 들어 수변공원 같은 곳")
                .user(DraftField.MUST_VISIT, "하늘정원", "시간 되면 하늘정원도 들러 주세요")
                .user(DraftField.MUST_VISIT, "시립전시장", "시립전시장은 반드시 방문할래요");
        var request = map(trip).request();
        assertThat(request.requiredExperiences()).extracting(ItineraryGenerateRequest.RequiredExperience::text)
                .containsExactly("시립전시장");
        assertThat(request.description()).contains("하늘정원").doesNotContain("수변공원");
    }

    @Test
    void submittedTextKeepsTheSameRequiredVisitWhenStartingAndReplanning() {
        var initial = Events.busanTrip().clearSlot(Slot.ANCHORS).draft();
        var saved = SavedConsultation.from(initial, new ChatState());
        var revision = new SavedTripRevision(42L, 3, List.of(new SavedTripRevision.Visit(
                LocalDate.of(2026, 11, 20), 91L, "기존 정원", "10:00", true)), Map.of(92L, "교체 전 정원"));
        String text = "해안미술관은 꼭 방문하고 싶어요. 가능하면 전망대도 들러 주세요.";
        var parsed = new Interpretation(List.of(
                new Interpretation.Update("MUST_VISIT", "add", "해안미술관", "known", "user", "해안미술관", "", ""),
                new Interpretation.Update("MUST_VISIT", "add", "전망대", "known", "user", "전망대", "", "")),
                "answered", null, "answer", null);
        for (boolean revising : List.of(false, true)) {
            var state = saved.resume();
            if (revising) state.setSavedTrip(revision);
            state.getEvents().addAll(UpdateSanitizer.toEvents(parsed, Slot.ANCHORS, text, state::nextSeq));
            var draft = DraftFolder.fold(state.getEvents());
            var matches = Map.of(PlaceMatcher.key(DraftField.MUST_VISIT, "해안미술관"),
                    new PlaceMatch(41L, "해안미술관", "ATTRACTION"));
            var mapped = TripRequestMapper.map(draft, matches, TODAY, Set.of());
            assertThat(mapped.ready()).isTrue();
            var request = mapped.request().fromConsultation(state.getSavedTrip(), SavedConsultation.from(draft, state));
            assertThat(request.selectedPlaceIds()).containsExactlyElementsOf(revising ? List.of(41L, 91L) : List.of(41L));
            assertThat(request.description()).contains("가능하면 전망대도");
            assertThat(request.requiredExperiences()).isNullOrEmpty();
            if (revising) assertThat(request.avoidPlaceIds()).contains(92L);
        }
    }

    @Test
    void requiredDishSurvivesFoodLikeAndSavedConsultation() {
        String request = "첫날 점심에 순두부를 꼭 넣어 주세요.";
        var trip = Events.busanTrip().user(DraftField.FOOD_LIKES, "순두부", request);
        var mapped = map(trip);
        assertThat(mapped.request().description()).contains("첫날 점심에 순두부").doesNotContain("좋아하는 음식: 순두부");
        assertThat(SummaryBuilder.value(Slot.EXTRAS, trip.draft(), TODAY)).contains("필수", "첫날 점심에 순두부");
        var saved = SavedConsultation.from(trip.draft(), new ChatState());
        var resumed = DraftFolder.fold(saved.resume().getEvents());
        assertThat(TripRequestMapper.map(resumed, Map.of(), TODAY, Set.of()).request()).isEqualTo(mapped.request());
    }

    @Test
    void inconsistentVenueAndMealAskForClarificationBeforeGeneration() {
        var ambiguous = Events.busanTrip().user(DraftField.MUST_VISIT, "카레", "첫날 점심에 카레를 꼭 넣어 주세요.");
        var result = map(ambiguous);
        assertThat(result.blockers()).extracting(TripRequestMapper.Blocker::key).contains("dish_or_venue");
        assertThat(result.request()).isNull();
        var restaurant = Events.busanTrip().user(DraftField.MUST_VISIT, "온기식당", "첫날 점심에 온기식당을 꼭 넣어 주세요.");
        var mapped = map(restaurant);
        assertThat(mapped.blockers()).extracting(TripRequestMapper.Blocker::key).doesNotContain("dish_or_venue");
        assertThat(mapped.request().description()).contains("첫날 점심에 온기식당");
        var saved = SavedConsultation.from(restaurant.draft(), new ChatState());
        var resumed = DraftFolder.fold(saved.resume().getEvents());
        assertThat(TripRequestMapper.map(resumed, Map.of(), TODAY, Set.of()).request()).isEqualTo(mapped.request());
    }

    @Test
    void timeScopedVisitIsNotADishConflictAndKeepsItsScopeOnResume() {
        var events = Events.busanTrip().user(DraftField.MUST_VISIT, "유리미술관", "둘째 날 저녁에 유리미술관을 꼭 넣어 주세요.");
        var mapped = map(events);
        assertThat(mapped.blockers()).isEmpty();
        assertThat(mapped.request().description()).contains("둘째 날 저녁에 유리미술관");
        var saved = SavedConsultation.from(events.draft(), new ChatState());
        var resumed = DraftFolder.fold(saved.resume().getEvents());
        assertThat(TripRequestMapper.map(resumed, Map.of(), TODAY, Set.of()).request()).isEqualTo(mapped.request());
    }

    @Test
    void aFoodPreferenceFieldCannotDemoteAnExplicitRequestOrDetermineItsType() {
        for (String target : List.of("바클라바", "유리미술관")) {
            String request = "둘째 날 저녁에 " + target + "를 꼭 넣어 주세요.";
            var events = Events.busanTrip().user(DraftField.FOOD_LIKES, target, request);
            var mapped = map(events);
            assertThat(mapped.request().description()).contains("둘째 날 저녁에 " + target)
                    .doesNotContain("좋아하는 음식: " + target);
            assertThat(SummaryBuilder.value(Slot.EXTRAS, events.draft(), TODAY)).doesNotContain("필수 음식");
            var resumed = DraftFolder.fold(SavedConsultation.from(events.draft(), new ChatState()).resume().getEvents());
            assertThat(TripRequestMapper.map(resumed, Map.of(), TODAY, Set.of()).request()).isEqualTo(mapped.request());
        }
    }

    @Test
    void aConfirmedNoteKeepsItsScopeOnceAndDoesNotPromoteOtherNotes() {
        String meal = "첫날 점심에 카레를 꼭 넣어 주세요.";
        String visit = "둘째 날 저녁에 미술관을 꼭 넣어 주세요.";
        var events = Events.busanTrip().user(DraftField.FOOD_LIKES, "카레", meal)
                .user(DraftField.NOTES, "카레", meal).user(DraftField.NOTES, visit, visit)
                .user(DraftField.NOTES, "휴식", "가능하면 오후에 휴식하고 싶어요.");
        var mapped = map(events);
        assertThat(mapped.request().description()).containsOnlyOnce("첫날 점심에 카레를 꼭 넣어 주세요")
                .containsOnlyOnce("둘째 날 저녁에 미술관을 꼭 넣어 주세요")
                .contains("기타: 휴식").doesNotContain("기타: 카레", "기타: 둘째 날");
        var resumed = DraftFolder.fold(SavedConsultation.from(events.draft(), new ChatState()).resume().getEvents());
        assertThat(TripRequestMapper.map(resumed, Map.of(), TODAY, Set.of()).request()).isEqualTo(mapped.request());
    }

    @Test
    void anExplicitActionCannotBecomeAFixedVenueFromTheExtractedField() {
        for (String request : List.of("첫날 저녁에 Roki89를 꼭 주문하고 싶어요", "첫날 산들관에서 Roki89 체험을 꼭 하고 싶어요")) {
            var trip = Events.busanTrip().user(DraftField.MUST_VISIT, "Roki89", request + ".");
            var result = map(trip);
            assertThat(result.blockers()).isEmpty();
            assertThat(result.request().description()).containsOnlyOnce(request);
            var saved = SavedConsultation.from(trip.draft(), new ChatState());
            var resumed = DraftFolder.fold(saved.resume().getEvents());
            assertThat(TripRequestMapper.map(resumed, Map.of(), TODAY, Set.of()).request()).isEqualTo(result.request());
            assertThat(result.request().requiredExperiences()).isNullOrEmpty();
            assertThat(result.request().selectedPlaceIds()).isNullOrEmpty();
        }
    }

    @Test
    void theSameVisitReportedByTwoFieldsContributesOnlyOneCondition() {
        String raw = "둘째 날 저녁에 Loma05를 꼭 방문하고 싶어요";
        var trip = Events.busanTrip().user(DraftField.PRIORITIES, "Loma05", raw + ".")
                .user(DraftField.MUST_VISIT, "Loma05", raw);
        assertThat(map(trip).request().description()).containsOnlyOnce(raw);
    }

    @Test
    void removingOneMealAlsoWithdrawsItsDuplicateButNotAnotherDayOrABooking() {
        String meal = "첫날 저녁에 Reza49를 꼭 먹고 싶어요";
        String other = "둘째 날 점심에 Reza49를 꼭 먹고 싶어요";
        var trip = Events.busanTrip().user(DraftField.FOOD_LIKES, "Reza49", meal)
                .user(DraftField.PRIORITIES, meal, meal + ".").user(DraftField.NOTES, "Reza49", other)
                .booked("Reza49", "2026-12-19", "18:00");
        trip.list().add(new DraftEvent(100, Slot.EXTRAS, DraftField.FOOD_LIKES, EventOp.REMOVE, "Reza49",
                FieldStatus.KNOWN, FieldSource.USER, "첫날 메뉴는 취소", null, null));
        var draft = trip.draft();
        assertThat(draft.items(DraftField.PRIORITIES)).extracting(i -> i.text())
                .containsExactly("바다 보면서 느긋하게 쉬기");
        assertThat(draft.items(DraftField.BOOKED)).hasSize(1);
        assertThat(draft.extraRequests().required()).containsExactly(other);
        var resumed = DraftFolder.fold(SavedConsultation.from(draft, new ChatState()).resume().getEvents());
        assertThat(resumed.items(DraftField.PRIORITIES)).extracting(i -> i.text())
                .containsExactly("바다 보면서 느긋하게 쉬기");
        assertThat(resumed.extraRequests().required()).containsExactly(other);
    }

    @Test
    void correctingTimeCannotLeaveAnEarlierCopyOfTheSameRequest() {
        String meal = "첫날 저녁에 18:30에 Reza49를 꼭 먹고 싶어요";
        var trip = Events.busanTrip().user(DraftField.FOOD_LIKES, "Reza49", meal)
                .user(DraftField.PRIORITIES, meal, meal)
                .user(DraftField.FOOD_LIKES, "Reza49", "거기는 19:40으로 바꿔 주세요");
        assertThat(map(trip).request().description()).containsOnlyOnce("19:40").doesNotContain("18:30");
    }

    @Test
    void conflictingTargetsNeedClarificationOnlyWhenTheActionIsUnresolved() {
        String raw = "첫날 저녁에 Uveri71을 꼭 넣어 주세요";
        var trip = Events.busanTrip().user(DraftField.FOOD_LIKES, "Uveri71", raw)
                .user(DraftField.MUST_VISIT, "Uveri71", raw);
        assertThat(map(trip).blockers()).extracting("key").containsExactly("dish_or_venue");
        for (String verb : List.of("먹고", "방문하고")) {
            String direct = "첫날 저녁에 Uveri71을 꼭 " + verb + " 싶어요";
            var specific = Events.busanTrip().user(DraftField.FOOD_LIKES, "Uveri71", direct)
                    .user(DraftField.MUST_VISIT, "Uveri71", direct);
            assertThat(map(specific).blockers()).isEmpty();
        }
    }

    @Test
    void laterPreferencesCannotCrowdOutConfirmedRequestsOrPinTentativePlaces() {
        String meal = "첫날 점심에 Nira37을 반드시 먹고 싶어요";
        var trip = Events.busanTrip().user(DraftField.PRIORITIES, "Nira37", meal);
        for (int i = 0; i < 20; i++) trip.user(DraftField.PRIORITIES, "시간 되면 구경하기 " + i);
        trip.tentative(DraftField.MUST_VISIT, "Ora11", "Ora11도 좋을까");
        var result = map(trip);
        assertThat(result.blockers()).isEmpty();
        assertThat(result.request().description()).containsOnlyOnce(meal).contains("Ora11");
        assertThat(result.request().requiredExperiences()).isNullOrEmpty();
        assertThat(result.request().selectedPlaceIds()).isNullOrEmpty();
    }
}
