package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout;
import com.shg.trip.shgtrip.domain.itinerary.dto.WizardOptionIds;
import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Fact;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Item;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldSource;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.PlaceMatch;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 대화로 모은 조건을 기존 생성 요청으로 옮긴다. 옮길 수 없거나 생성기가 강제하지 않는 조건은 확인 화면 안내로 남긴다.
 * 생성기 계약은 이 클래스에만 있어 프론트는 요청 형식을 모른다.
 */
public final class TripRequestMapper {

    static final int MAX_TRIP_DAYS = 10;            // ItineraryGenerateRequest @ValidDateRange(maxDays = 10)
    /** 하고 싶은 것은 목록이라 끝없이 늘 수 있다. 넘치면 보완 질문으로도 줄일 수 없어 요청 문장에는 최근 것부터 이만큼만 싣는다. */
    static final int MAX_PRIORITIES_TEXT = 200;
    static final int MAX_DESCRIPTION = 500;         // ItineraryGenerateRequest description @Size
    static final int MAX_DESTINATION = 50;
    static final int MAX_AREA = 30;                 // TripLayout 지역 @Size
    static final int MAX_LAYOUT_ITEMS = 10;         // TripLayout 목록 @Size
    static final int MAX_ACCEPTED_TEXT = 100;       // ItineraryGenerateRequest acceptedUnmet 항목 @Size
    static final long MAX_BUDGET = 100_000_000L;
    private static final int MAX_SELECTED_PLACES = 10;
    private static final int MAX_REQUIRED_EXPERIENCES = 10; // ItineraryGenerateRequest requiredExperiences @Size
    private static final int MAX_AVOID_PLACES = 10;         // ItineraryGenerateRequest avoidPlaceIds @Size
    private static final String SEPARATOR = " / ";

    private TripRequestMapper() {}

    public record Blocker(String key, Slot slot, String title, String description, String placeholder,
                          List<String> examples) {}

    public record DateRange(LocalDate start, LocalDate end) {}

    /** "20일부터 2박 3일"처럼 시작일과 박 수만 말해도 종료일을 계산한다. 반대도 같다. */
    public static DateRange dates(Draft draft) {
        LocalDate start = parseDate(draft.value(DraftField.START_DATE));
        LocalDate end = parseDate(draft.value(DraftField.END_DATE));
        Integer nights = parseInt(draft.value(DraftField.NIGHTS), 1, 30);
        if (nights != null && start != null && end == null) end = start.plusDays(nights);
        if (nights != null && end != null && start == null) start = end.minusDays(nights);
        return new DateRange(start, end);
    }

    public record Result(ItineraryGenerateRequest request, List<Blocker> blockers, Map<Slot, List<String>> notes,
                         String description, Integer days) {

        public boolean ready() {
            return blockers.isEmpty() && request != null;
        }
    }

    /** @param acceptedKeys 여행자가 누락을 명시적으로 수락한 질문과 요구의 키 */
    public static Result map(Draft draft, Map<String, PlaceMatch> matches, LocalDate today, Set<String> acceptedKeys) {
        Map<Slot, List<String>> notes = new EnumMap<>(Slot.class);
        List<Blocker> blockers = new ArrayList<>();
        List<String> fragments = new ArrayList<>();

        String destination = TextNormalizer.cap(draft.value(DraftField.DESTINATION), MAX_DESTINATION);
        if (destination == null) blockers.add(destinationBlocker());

        DateRange range = dates(draft);
        LocalDate start = range.start();
        LocalDate end = range.end();
        Integer days = null;
        Blocker dateBlocker = dateBlocker(draft, start, end, today);
        if (dateBlocker != null) blockers.add(dateBlocker);
        else days = (int) ChronoUnit.DAYS.between(start, end) + 1;

        String companion = inSet(draft.value(DraftField.COMPANION), GeneratorSupport.COMPANION_LABELS.keySet());
        Integer partySize = parseInt(draft.value(DraftField.PARTY_SIZE), 1, 20);
        companionFragment(draft, companion).ifPresent(fragments::add);

        List<String> themes = new ArrayList<>(whitelisted(draft.items(DraftField.THEMES), WizardOptionIds.THEMES));
        List<String> categories = new ArrayList<>(whitelisted(draft.items(DraftField.CATEGORIES), WizardOptionIds.CATEGORIES));
        String pace = inSet(draft.value(DraftField.PACE), WizardOptionIds.PACES);
        tasteNotes(draft, themes, pace, notes);
        if (themes.stream().allMatch(WizardOptionIds.QUIET_THEME::equals)) themes.addAll(GeneratorSupport.DEFAULT_THEMES);
        if (categories.isEmpty()) categories.addAll(deriveCategories(themes));
        // 이전 상담의 필수 장소 목록에도 선택·예시 표현이 섞여 있을 수 있다.
        List<Item> wishes = new ArrayList<>(draft.items(DraftField.PRIORITIES));
        draft.items(DraftField.MUST_VISIT).stream().filter(i -> i.source().fromUser())
                .filter(i -> i.source() == FieldSource.TENTATIVE || ExplicitWishScope.preference(i.raw(), i.text())
                        || ExplicitWishScope.actionInsteadOfPlace(i.raw(), i.text())).forEach(wishes::add);
        List<String> priorities = wishes.stream().filter(i -> i.source().fromUser())
                .filter(i -> !ExplicitWishScope.example(ExplicitWishScope.optionalClause(i.raw(), i.text())))
                .map(TripRequestMapper::priorityText).filter(Objects::nonNull).distinct().toList();
        Set<String> mandatory = new LinkedHashSet<>();
        priorities.stream().filter(ExplicitWishScope::hasExplicitRequirement).forEach(mandatory::add);
        String separator = mandatory.isEmpty() ? ", " : SEPARATOR;
        List<String> priorityTexts = latestWithin(priorities, mandatory, separator);
        if (!priorityTexts.isEmpty()) fragments.add(0, "원하는 여행: " + String.join(separator, priorityTexts));
        if (priorityTexts.size() < priorities.size()) addNote(notes, Slot.MOOD, GeneratorSupport.PRIORITIES_TRIMMED);

        Fact transport = draft.fact(DraftField.TRANSPORT).orElse(null);
        boolean tentative = transport != null && transport.source() == FieldSource.TENTATIVE;
        String mode = transport == null ? null : transport.value();
        String transportPref = GeneratorSupport.transportPref(mode, tentative);
        addNote(notes, Slot.TRANSPORT, GeneratorSupport.transportNote(mode, tentative));
        transportFragment(mode, tentative).ifPresent(fragments::add);
        if (draft.value(DraftField.WALKING) != null) fragments.add("걷기: " + draft.value(DraftField.WALKING));

        Set<Long> placeIds = new LinkedHashSet<>();
        List<ItineraryGenerateRequest.RequiredExperience> required = requiredExperiences(draft, matches, destination);
        anchors(draft, matches, required, placeIds, notes, fragments, priorityTexts);
        if (draft.outcomes().get(Slot.ANCHORS) == FieldStatus.NEEDS_VISIT_TARGET) {
            blockers.add(new Blocker("visit_target", Slot.ANCHORS, "어느 장소로 바꿀까요?",
                    "기존 방문을 유지했어요. 뺄 장소와 새로 넣을 장소를 함께 알려 주세요.",
                    "기존 장소와 새 장소", List.of()));
        }
        if (userItems(draft, DraftField.MUST_VISIT).stream()
                .anyMatch(item -> ExplicitWishScope.needsTimeClarification(item.raw()))
                || mandatory.stream().anyMatch(ExplicitWishScope::needsTimeClarification)) {
            blockers.add(new Blocker("visit_bounds", Slot.ANCHORS, "방문 시각을 다시 확인해 주세요.",
                    "입장과 퇴장 시각, 체류시간을 함께 지킬 수 있는지 확인해 주세요.",
                    "장소명과 입장·퇴장 시각", List.of()));
        }
        // 같은 발화를 필수 상호와 메뉴로 동시에 해석할 때 임의의 동명 식당을 확정하지 않는다.
        userItems(draft, DraftField.MUST_VISIT).stream().filter(i -> needsMealClarification(draft, matches, i))
                .findFirst().ifPresent(i -> blockers.add(new Blocker("dish_or_venue", Slot.ANCHORS,
                        "‘" + i.text() + "’은 음식인가요, 꼭 갈 식당인가요?",
                        "음식이면 필수 장소에서 빼고 원하는 끼니를, 식당이면 정확한 상호와 지역을 알려 주세요.",
                        "예: 필수 장소에서 빼고 첫날 점심 메뉴로 넣어 주세요", List.of())));
        if (required.size() > MAX_REQUIRED_EXPERIENCES || placeIds.size() > MAX_SELECTED_PLACES) {
            blockers.add(new Blocker("required_visits_limit", Slot.ANCHORS, "꼭 지킬 방문 조건을 정리해 주세요.",
                    "한 일정에 고정할 장소와 별도로 지정할 경험은 각각 최대 10건이에요. 꼭 갈 곳과 조정해도 되는 곳을 나눠 주세요.",
                    "예: 미술관은 꼭 가고, 전망대는 시간 되면 갈게요", List.of()));
        }

        String arrival = time(draft.value(DraftField.ARRIVAL_TIME));
        String departure = time(draft.value(DraftField.DEPARTURE_TIME));
        if (draft.value(DraftField.ARRIVAL_NOTE) != null) {
            fragments.add("도착: " + draft.value(DraftField.ARRIVAL_NOTE));
            if (arrival == null) addNote(notes, Slot.EXTRAS, GeneratorSupport.APPROX_TIME);
        }
        if (draft.value(DraftField.DEPARTURE_NOTE) != null) {
            fragments.add("출발: " + draft.value(DraftField.DEPARTURE_NOTE));
            if (departure == null) addNote(notes, Slot.EXTRAS, GeneratorSupport.APPROX_TIME);
        }

        BigDecimal budget = budget(draft, companion, partySize, days, notes, fragments, blockers);

        var extras = draft.extraRequests();
        for (String scope : extras.required()) {
            if (!fragments.contains(scope) && !priorityTexts.contains(scope)) fragments.add(scope);
        }
        listFragment("좋아하는 음식", extras.likes(), fragments, notes);
        List<PlaceRestriction> restrictions = new ArrayList<>();
        restrictionFragment("못 먹거나 피할 음식", draft.items(DraftField.FOOD_AVOID), restrictions, fragments, notes);
        restrictionFragment("피하고 싶은 활동", draft.items(DraftField.AVOID_ACTIVITIES), restrictions, fragments, notes);
        listFragment("기타", extras.notes(), fragments, notes);
        List<String> avoidPlaceNames = new ArrayList<>();
        List<Long> avoidPlaceIds = avoidPlaces(draft, matches, placeIds, notes, avoidPlaceNames);

        TripLayout layout = layout(draft, start, end, notes);

        List<String> acceptedUnmet = TripFeasibilityQuestions.acknowledged(draft, acceptedKeys);
        acceptedUnmet.forEach(text -> addNote(notes, Slot.ANCHORS, text + " · " + GeneratorSupport.KEPT_UNMET));

        String description = fragments.isEmpty() ? null : String.join(SEPARATOR, fragments);
        if (description != null && description.length() > MAX_DESCRIPTION) {
            blockers.add(new Blocker("description_too_long", Slot.EXTRAS, "더 알려준 내용을 조금 줄여줄래요?",
                    "추가 조건은 " + MAX_DESCRIPTION + "자까지 전달할 수 있어요. 꼭 필요한 것만 다시 알려주세요.",
                    "예: 해산물은 못 먹어", List.of()));
        }

        List<VisitReservation> reservations = reservations(draft, matches);
        if (start != null && end != null && reservations.stream().anyMatch(r -> !r.isValidTimeWindow()
                || r.date().isBefore(start) || r.date().isAfter(end))) {
            blockers.add(new Blocker("reservation_window", Slot.ANCHORS, "예약 시간을 확인해 주세요.",
                    "예약 날짜는 여행 기간 안이어야 하고 가장 늦은 시작이 가장 이른 시작보다 빨라서는 안 돼요.",
                    "예: 둘째 날 14시 예약이에요", List.of()));
        }
        TimedVisitFix timedWish = TimedVisitFix.pending(draft, matches);
        if (timedWish != null) blockers.add(timedWish.question());
        Blocker reservationConflict = reservationConflict(reservations);
        if (reservationConflict != null) blockers.add(reservationConflict);
        if (reservations.size() > 10) {
            blockers.add(new Blocker("reservations_limit", Slot.ANCHORS, "시간이 정해진 예약을 줄여 주세요.",
                    "한 일정에 최대 10건을 넣을 수 있어요.", "예: 첫날 공연 예약은 빼줘", List.of()));
        }
        String budgetIntent = userValue(draft, DraftField.BUDGET_POLICY);
        if ("cap".equals(budgetIntent) && budget == null) {
            blockers.add(new Blocker("budget_cap_scope", Slot.EXTRAS, "예산 상한을 확인해 주세요.",
                    "상한을 판단할 수 있도록 숙박을 포함한 일행 전체 예산을 알려주세요.",
                    "예: 숙박까지 일행 전체 최대 30만원", List.of()));
        }
        if (!blockers.isEmpty()) return new Result(null, blockers, notes, description, days);

        List<Long> selected = List.copyOf(placeIds);
        // 선택 장소는 모드와 관계없이 일정에 들어가지만, MANUAL은 선택 장소가 있어야 요청 검증을 통과한다.
        ItineraryGenerateRequest.PlanningMode planningMode = selected.isEmpty()
                ? ItineraryGenerateRequest.PlanningMode.AUTO : ItineraryGenerateRequest.PlanningMode.MANUAL;
        String arrivalHub = userValue(draft, DraftField.ARRIVAL_HUB);
        String departureHub = userValue(draft, DraftField.DEPARTURE_HUB);
        var endpoints = arrivalHub == null && departureHub == null ? null
                : new ItineraryGenerateRequest.Endpoints(arrivalHub, departureHub);
        ItineraryGenerateRequest request = new ItineraryGenerateRequest(planningMode, destination,
                themes.stream().limit(10).toList(), categories.stream().limit(10).toList(), pace, transportPref,
                budget, start, end, description, selected, List.of(), companion, partySize, arrival, departure,
                required.isEmpty() ? null : required, avoidPlaceIds.isEmpty() ? null : avoidPlaceIds,
                restrictions.isEmpty() ? null : List.copyOf(restrictions), avoidPlaceNames.isEmpty() ? null : avoidPlaceNames,
                acceptedUnmet.isEmpty() ? null : acceptedUnmet, layout,
                reservations.isEmpty() ? null : reservations,
                budget == null || budgetIntent == null ? null : "cap".equals(budgetIntent)
                        ? ItineraryGenerateRequest.BudgetPolicy.CAP : ItineraryGenerateRequest.BudgetPolicy.TARGET, null, endpoints, null);
        return new Result(request, blockers, notes, description, days);
    }

    /**
     * 방문 지역·숙박 순서·지역별 이동 방법. 여행지 문장 하나로는 담기지 않아 따로 넘긴다. 사용자가 말한 것만 넘기고, 셋 다
     * 없으면 null이다.
     */
    static TripLayout layout(Draft draft, LocalDate start, LocalDate end, Map<Slot, List<String>> notes) {
        List<String> areas = visitAreas(draft);
        if (!areas.isEmpty()) {
            addNote(notes, Slot.CITY, String.join("·", areas) + " · " + GeneratorSupport.VISIT_AREAS_INCLUDED);
        }

        List<TripLayout.Stay> stays = new ArrayList<>();
        String staysValue = userValue(draft, DraftField.STAYS);
        for (String stay : staysValue == null ? new String[0] : staysValue.split(",")) {
            String[] pair = stay.split("\\|", 2);
            Integer nights = pair.length == 2 ? parseInt(pair[1], 1, 30) : null;
            if (nights != null && stays.size() < MAX_LAYOUT_ITEMS) stays.add(new TripLayout.Stay(pair[0], nights));
        }
        if (!stays.isEmpty()) {
            addNote(notes, Slot.ANCHORS, String.join(" → ", stays.stream().map(x -> x.area() + " " + x.nights() + "박")
                    .toList()) + " · " + GeneratorSupport.STAYS_FOLLOWED);
            long tripNights = start == null || end == null ? -1 : ChronoUnit.DAYS.between(start, end);
            if (tripNights >= 0 && stays.stream().mapToInt(TripLayout.Stay::nights).sum() != tripNights) {
                addNote(notes, Slot.ANCHORS, GeneratorSupport.STAYS_MISMATCH);
            }
        }

        // 같은 지역을 다시 말하면 정정이라 나중 값이 이긴다.
        Map<String, String> modeByArea = new LinkedHashMap<>();
        for (Item item : userItems(draft, DraftField.AREA_TRANSPORT)) {
            String[] pair = item.text().split("\\|", 2);
            if (pair.length == 2) modeByArea.put(pair[0], pair[1]);
        }
        List<TripLayout.AreaTransport> transports = new ArrayList<>();
        modeByArea.forEach((area, mode) -> {
            if (transports.size() >= MAX_LAYOUT_ITEMS) return;
            transports.add(new TripLayout.AreaTransport(area, GeneratorSupport.areaTransport(mode)));
            addNote(notes, Slot.TRANSPORT, area + " " + GeneratorSupport.TRANSPORT_LABELS.getOrDefault(mode, mode)
                    + " · " + GeneratorSupport.AREA_TRANSPORT_FOLLOWED);
        });
        TripLayout layout = new TripLayout(areas, stays, transports);
        return layout.isEmpty() ? null : layout;
    }

    /** 여행자가 들르겠다고 한 지역. 여행지 자체를 받으면 목록에 없는 넓은 지역("홋카이도")이 들를 곳이 되어 빼고 센다. */
    static List<String> visitAreas(Draft draft) {
        String destinationKey = TextNormalizer.key(draft.value(DraftField.DESTINATION));
        return userItems(draft, DraftField.VISIT_AREAS).stream().map(Item::text)
                .filter(a -> !TextNormalizer.key(a).equals(destinationKey)).distinct().limit(MAX_LAYOUT_ITEMS).toList();
    }

    /** 숙박 계획의 박 수. 1~30박이 아니면 null이다. */
    static String nightsOf(String value) {
        Integer n = parseInt(value, 1, 30);
        return n == null ? null : String.valueOf(n);
    }

    public static Blocker dateBlocker(Draft draft, LocalDate start, LocalDate end, LocalDate today) {
        Integer nights = parseInt(draft.value(DraftField.NIGHTS), 1, 30);
        if ((start == null) != (end == null)) {
            String missing = start == null ? "출발" : "귀가";
            return new Blocker("dates_missing", Slot.DATES, missing + "일은 언제인가요?",
                    "남은 날짜를 알려 주시면 여행 기간을 확인할게요.", missing + "일 입력", List.of());
        }
        if (start == null) {
            DateCandidates.Approx approx = DateCandidates.parseApprox(draft.value(DraftField.DATE_APPROX));
            List<DateCandidates.Range> ranges = approx != null
                    ? DateCandidates.forApprox(approx, nights, today) : DateCandidates.upcoming(nights, today);
            if (ranges.isEmpty()) ranges = DateCandidates.upcoming(nights, today);
            String said = approx != null ? DateCandidates.approxLabel(approx, today) + "쯤이라고 했어요. " : "";
            return new Blocker("dates_missing", Slot.DATES, "언제 떠날지 알려줄래요?",
                    said + "날짜를 알아야 일정을 만들 수 있어요.", "예: " + QuestionBank.sampleRange(today),
                    phrases(ranges, today));
        }
        if (start.isBefore(today)) {
            return new Blocker("dates_past", Slot.DATES, "이번 여행은 언제 떠나나요?",
                    "이미 지난 날짜로는 일정을 만들 수 없어요.", "예: " + QuestionBank.sampleRange(today),
                    phrases(DateCandidates.upcoming(nights, today), today));
        }
        if (!end.isAfter(start)) {
            DateCandidates.Range oneNight = new DateCandidates.Range(start, start.plusDays(1));
            return new Blocker("dates_day_trip", Slot.DATES, "하룻밤 묵어 가는 일정으로 바꿔볼까요?",
                    "아직은 1박 이상 일정만 만들 수 있어요.", "예: " + DateCandidates.phrase(oneNight, today),
                    List.of(DateCandidates.phrase(oneNight, today), "날짜를 다시 정할게"));
        }
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days > MAX_TRIP_DAYS) {
            DateCandidates.Range max = new DateCandidates.Range(start, start.plusDays(MAX_TRIP_DAYS - 1));
            return new Blocker("dates_too_long", Slot.DATES, "10일 안으로 줄여볼까요?",
                    days + "일 일정은 한 번에 만들 수 없어요. 최대 9박 10일까지 만들 수 있어요.",
                    "예: " + DateCandidates.phrase(max, today),
                    List.of(DateCandidates.phrase(max, today), "날짜를 다시 정할게"));
        }
        return null;
    }

    private static boolean needsMealClarification(Draft draft, Map<String, PlaceMatch> matches, Item visit) {
        if (visit.requiredMeal() != null) return true;
        if (!ExplicitWishScope.unresolvedInclusion(visit.raw(), visit.text())) return false;
        var match = matches.get(PlaceMatcher.key(DraftField.MUST_VISIT, visit.text()));
        if (match != null && ("DINING".equals(match.major()) || "restaurant".equalsIgnoreCase(match.major()))) return true;
        String clause = visit.requiredText();
        return clause != null && draft.items(DraftField.FOOD_LIKES).stream()
                .anyMatch(food -> TextNormalizer.key(food.text()).equals(TextNormalizer.key(visit.text()))
                        && clause.equals(food.requiredText()));
    }

    private static String priorityText(Item item) {
        if (item.source() == FieldSource.TENTATIVE && !ExplicitWishScope.hasExplicitRequirement(item.raw())) {
            return ExplicitWishScope.hasExplicitRequirement(item.text()) ? null : item.text();
        }
        String raw = item.raw() != null && !item.raw().isBlank()
                ? item.raw().strip() : null;
        // 전체 발화를 다시 넣으면 다른 항목에서 취소한 조건이 돌아온다.
        String clause = ExplicitWishScope.scopedEvidence(raw, item.text());
        if (clause != null) return clause;
        if (ExplicitWishScope.hasExplicitRequirement(item.text())
                || ExplicitWishScope.hasExplicitRequirement(raw)) return raw;
        return item.text();
    }

    private static Blocker destinationBlocker() {
        return new Blocker("destination_missing", Slot.CITY, "어디로 떠날지 알려줄래요?",
                "여행지를 알아야 일정을 만들 수 있어요.", "예: 부산", List.of("부산", "제주", "강릉"));
    }

    private static void tasteNotes(Draft draft, List<String> themes, String pace, Map<Slot, List<String>> notes) {
        boolean inferredThemes = !themes.isEmpty() && draft.items(DraftField.THEMES).stream()
                .noneMatch(i -> i.source().fromUser());
        boolean inferredPace = pace != null && draft.fact(DraftField.PACE)
                .map(f -> !f.source().fromUser()).orElse(false);
        if (themes.isEmpty()) {
            addNote(notes, Slot.MOOD, draft.slotStatus(Slot.MOOD) == FieldStatus.KNOWN
                    ? GeneratorSupport.UNCLASSIFIED_TASTE : GeneratorSupport.DEFAULT_TASTE);
            return;
        }
        if (!inferredThemes && !inferredPace) return;
        List<String> parts = new ArrayList<>();
        if (pace != null) parts.add(GeneratorSupport.PACE_LABELS.get(pace));
        parts.add(String.join("·", themes.stream().limit(3)
                .map(t -> GeneratorSupport.THEME_LABELS.getOrDefault(t, t)).toList()) + " 위주로 찾아요");
        addNote(notes, Slot.MOOD, String.join(" · ", parts) + GeneratorSupport.SUGGESTED_SUFFIX);
    }

    /** 모델이 추론한 숙소·장소는 고정하지 않는다. 사용자가 말한 것만 일정에 강제로 넣는다. */
    private static void anchors(Draft draft, Map<String, PlaceMatch> matches,
                                List<ItineraryGenerateRequest.RequiredExperience> required, Set<Long> placeIds,
                                Map<Slot, List<String>> notes, List<String> fragments, List<String> priorities) {
        Set<String> requiredTexts = new java.util.HashSet<>();
        required.forEach(r -> requiredTexts.add(r.text()));
        String lodgingState = userValue(draft, DraftField.LODGING_STATE);
        String lodging = userValue(draft, DraftField.LODGING);
        if (lodging != null && "booked".equals(lodgingState)) {
            PlaceMatch m = matches.get(PlaceMatcher.key(DraftField.LODGING, lodging));
            if (m != null && "LODGING".equals(m.major())) {
                placeIds.add(m.placeId());
                addNote(notes, Slot.ANCHORS, m.name() + " · " + GeneratorSupport.LODGING_FIXED);
            } else {
                fragments.add("숙소 예약: " + lodging);
                addNote(notes, Slot.ANCHORS, lodging + " · "
                        + (m == null ? GeneratorSupport.LODGING_NOT_FOUND : GeneratorSupport.LODGING_NOT_LODGING));
            }
        } else if (lodging != null && "wish".equals(lodgingState)) {
            fragments.add("숙소: " + lodging + " 쪽 희망");
            addNote(notes, Slot.ANCHORS, GeneratorSupport.LODGING_REFERENCE);
        }

        List<String> unmatched = new ArrayList<>();
        for (Item item : userItems(draft, DraftField.MUST_VISIT)) {
            String visit = item.requiredVisit();
            if (visit != null && priorities.stream().noneMatch(s -> TextNormalizer.key(s).equals(TextNormalizer.key(visit)))
                    && !fragments.contains(visit)) {
                fragments.add(visit);
            }
            PlaceMatch m = matches.get(PlaceMatcher.key(DraftField.MUST_VISIT, item.text()));
            if (m != null && !"LODGING".equals(m.major())) {
                placeIds.add(m.placeId());
                addNote(notes, Slot.ANCHORS, GeneratorSupport.placeLabel(m) + " · " + GeneratorSupport.PLACE_INCLUDED);
            } else {
                unmatched.add(item.text());
                String unmatchedNote = requiredTexts.contains(TextNormalizer.cap(item.text(), 100))
                        ? GeneratorSupport.PLACE_BY_AREA : GeneratorSupport.PLACE_REFERENCE;
                addNote(notes, Slot.ANCHORS, item.text() + " · "
                        + (m == null ? unmatchedNote : GeneratorSupport.PLACE_IS_LODGING));
            }
        }
        if (!unmatched.isEmpty()) fragments.add("가고 싶은 곳: " + String.join(", ", unmatched));

        for (Item item : userItems(draft, DraftField.BOOKED)) {
            PlaceMatch m = matches.get(PlaceMatcher.key(DraftField.BOOKED, item.text()));
            String when = String.join(" ", nonBlank(item.date(), item.timeLabel()));
            fragments.add("예약: " + item.text() + (when.isBlank() ? "" : " " + when));
            if (item.date() != null && item.time() != null) {
                String state = m == null ? "예약 장소를 확인해야 해요." : "지정한 날짜와 시각 조건을 지켜요.";
                addNote(notes, Slot.ANCHORS, item.text() + " · " + state);
            } else if (m != null && !"LODGING".equals(m.major())) {
                placeIds.add(m.placeId());
                addNote(notes, Slot.ANCHORS, GeneratorSupport.placeLabel(m) + " · " + GeneratorSupport.BOOKED_INCLUDED);
            } else {
                addNote(notes, Slot.ANCHORS, item.text() + " · "
                        + (m == null ? GeneratorSupport.PLACE_REFERENCE : GeneratorSupport.PLACE_IS_LODGING));
            }
            if (item.date() == null || item.time() == null) {
                addNote(notes, Slot.ANCHORS, item.text() + " · " + GeneratorSupport.BOOKED_TIME_MISSING);
            }
        }
    }

    static List<VisitReservation> reservations(Draft draft, Map<String, PlaceMatch> matches) {
        return userItems(draft, DraftField.BOOKED).stream()
                .filter(item -> item.date() != null && item.time() != null).map(item -> {
                    PlaceMatch match = matches.get(PlaceMatcher.key(DraftField.BOOKED, item.text()));
                    return new VisitReservation(match == null ? null : match.placeId(), item.text(),
                            LocalDate.parse(item.date()), java.time.LocalTime.parse(item.time()),
                            item.latestTime() == null ? null : java.time.LocalTime.parse(item.latestTime()),
                            item.durationMinutes());
                }).toList();
    }

    static Blocker reservationConflict(List<VisitReservation> reservations) {
        for (int i = 0; i < reservations.size(); i++) {
            VisitReservation first = reservations.get(i);
            for (int j = i + 1; j < reservations.size(); j++) {
                VisitReservation second = reservations.get(j);
                if (!first.overlaps(second)) continue;
                return new Blocker("reservation_overlap", Slot.ANCHORS, "예약 시간이 겹쳐요.",
                        first.name() + " (" + first.displayTime() + ")와 " + second.name() + " ("
                                + second.displayTime() + ")을 함께 지키기 어려워요.",
                        "어떤 예약을 조정할지 알려주세요.",
                        List.of(first.name() + " 예약 시간을 바꿀게", second.name() + " 예약은 빼줘"));
            }
        }
        return null;
    }

    // names에는 빼지 않기로 한 공항·역·꼭 넣을 곳을 담지 않는다. 맞춘 곳은 지역 낱말("해운대") 대신 장소 이름으로 담아 지역 전체를 피하지 않게 한다.
    private static List<Long> avoidPlaces(Draft draft, Map<String, PlaceMatch> matches, Set<Long> placeIds,
                                          Map<Slot, List<String>> notes, List<String> names) {
        Set<Long> out = new LinkedHashSet<>();
        for (Item item : userItems(draft, DraftField.AVOID_PLACES)) {
            PlaceMatch m = matches.get(PlaceMatcher.key(DraftField.AVOID_PLACES, item.text()));
            if (m == null) {
                addName(names, item.text());
                addNote(notes, Slot.EXTRAS, item.text() + " · " + GeneratorSupport.AVOID_PLACE_NOT_FOUND);
            } else if ("TRANSIT_HUB".equals(m.major())) {
                addNote(notes, Slot.EXTRAS, m.name() + " · " + GeneratorSupport.AVOID_PLACE_HUB);
            } else if (placeIds.contains(m.placeId())) {
                addNote(notes, Slot.EXTRAS, GeneratorSupport.placeLabel(m) + " · " + GeneratorSupport.AVOID_PLACE_KEPT);
            } else if (out.size() >= MAX_AVOID_PLACES && !out.contains(m.placeId())) {
                addNote(notes, Slot.EXTRAS, GeneratorSupport.placeLabel(m) + " · " + GeneratorSupport.AVOID_PLACES_FULL);
            } else {
                out.add(m.placeId());
                addName(names, m.name());
                addNote(notes, Slot.EXTRAS, GeneratorSupport.placeLabel(m) + " · " + GeneratorSupport.AVOID_PLACE_EXCLUDED);
            }
        }
        return List.copyOf(out);
    }

    private static void addName(List<String> names, String name) {
        String n = TextNormalizer.cap(name, MAX_DESTINATION);
        if (names.size() < MAX_AVOID_PLACES && !names.contains(n)) names.add(n);
    }

    /**
     * 이름으로 장소를 찾지 못한 꼭 가고 싶은 곳("광안리 야경")을 지역 낱말과 시간대로 넘긴다.
     * 요청 문장에만 남기면 선택 단계가 그 장소를 우연히 고를 때만 일정에 들어간다.
     */
    static List<ItineraryGenerateRequest.RequiredExperience> requiredExperiences(
            Draft draft, Map<String, PlaceMatch> matches, String destination) {
        List<ItineraryGenerateRequest.RequiredExperience> out = new ArrayList<>();
        for (Item item : userItems(draft, DraftField.MUST_VISIT)) {
            PlaceMatch matched = matches.get(PlaceMatcher.key(DraftField.MUST_VISIT, item.text()));
            String timing = GeneratorSupport.experienceTiming(item.text());
            String wish = item.text();
            if (matched != null && timing == null) {
                // 장소와 "그곳 야경 보기"가 서로 다른 답변 필드로 해석돼도 여행자가 지정한 시간대를 남긴다.
                for (Item priority : userItems(draft, DraftField.PRIORITIES)) {
                    if (ExplicitWishScope.optionalClause(priority.raw(), priority.text()) != null) continue;
                    if (PlaceNames.mentions(priority.text(), item.text()) && GeneratorSupport.experienceTiming(priority.text()) != null) {
                        wish = priority.text();
                        timing = GeneratorSupport.experienceTiming(wish);
                        break;
                    }
                }
                if (timing == null) continue;
            }
            String area = matched != null ? TextNormalizer.cap(matched.name(), 50) : areaKeyword(item.text(), destination);
            if (area == null) continue;
            boolean exactPlace = matched == null && timing == null && PlaceMatcher.searchable(item.text())
                    && item.text().length() <= 50;
            if (exactPlace) area = item.text();
            out.add(new ItineraryGenerateRequest.RequiredExperience(TextNormalizer.cap(wish, 100), area, timing,
                    exactPlace));
        }
        // 해석기가 장소를 바람에만 담더라도, 사용자가 그 경험을 필수라고 명시한 원문은 보존한다.
        for (Item priority : userItems(draft, DraftField.PRIORITIES)) {
            var explicit = REQUIRED_ACTIVITY.matcher(Objects.toString(priority.raw(), "").strip());
            if (!explicit.matches()) continue;
            String text = explicit.group(1).strip();
            String timing = GeneratorSupport.experienceTiming(text);
            String area = areaKeyword(text, destination);
            if (timing == null || area == null || out.stream().anyMatch(e ->
                    timing.equals(e.timing()) && PlaceNames.mentions(text, e.areaKeyword()))) continue;
            out.add(new ItineraryGenerateRequest.RequiredExperience(TextNormalizer.cap(text, 100), area, timing));
        }
        return out;
    }

    private static final java.util.regex.Pattern REQUIRED_ACTIVITY =
            java.util.regex.Pattern.compile("(.+?)(?:은|는|이|가)\\s*필수(?:고|예요|에요|야|입니다)?[.!]?");

    /** 시간대 낱말과 여행지 이름·종류("야시장")만 있는 낱말을 뺀 나머지. 남는 것이 없으면 후보 이름에서 찾을 것이 없다. */
    static String areaKeyword(String text, String destination) {
        if (text == null) return null;
        Set<String> destinations = new java.util.HashSet<>();
        if (destination != null) {
            for (String d : destination.split("[,，/·&+]|\\s+")) destinations.add(PlaceMatcher.destinationKey(d));
        }
        List<String> kept = new ArrayList<>();
        for (String token : text.strip().split("\\s+")) {
            String key = withoutParticle(TextNormalizer.key(GeneratorSupport.splitTiming(token).word()));
            if (key.length() < 2 || PlaceMatcher.isGeneric(key) || destinations.contains(PlaceMatcher.destinationKey(key))) {
                continue;
            }
            kept.add(key);
        }
        return kept.isEmpty() ? null : TextNormalizer.cap(String.join(" ", kept), 50);
    }

    private static final List<String> TRAILING_PARTICLES = List.of("에서", "까지", "에", "의");

    // "광안리에서"의 조사를 떼야 후보 이름 "광안리해수욕장"에 걸린다.
    private static String withoutParticle(String key) {
        for (String particle : TRAILING_PARTICLES) {
            if (key.endsWith(particle) && key.length() - particle.length() >= 2) {
                return key.substring(0, key.length() - particle.length());
            }
        }
        return key;
    }

    private static BigDecimal budget(Draft draft, String companion, Integer partySize, Integer days,
                                     Map<Slot, List<String>> notes, List<String> fragments, List<Blocker> blockers) {
        Long amount = parseLong(draft.value(DraftField.BUDGET));
        if (amount == null || amount <= 0) return null;
        String scope = draft.value(DraftField.BUDGET_SCOPE);
        long total;
        if ("excluding_lodging".equals(scope)) {
            fragments.add("예산: 숙박 제외 " + won(amount));
            addNote(notes, Slot.EXTRAS, GeneratorSupport.BUDGET_EXCLUDING_LODGING);
            return null;
        }
        if ("per_person".equals(scope)) {
            Integer people = partySize != null ? partySize
                    : "solo".equals(companion) ? Integer.valueOf(1) : "couple".equals(companion) ? Integer.valueOf(2) : null;
            if (people == null) {
                fragments.add("예산: 1인 " + won(amount));
                addNote(notes, Slot.EXTRAS, GeneratorSupport.BUDGET_NEEDS_PARTY);
                return null;
            }
            total = amount * people;
        } else {
            total = amount;
        }
        if (total > MAX_BUDGET) return null;
        addNote(notes, Slot.EXTRAS, "cap".equals(userValue(draft, DraftField.BUDGET_POLICY))
                ? "일행 전체 예산 상한을 적용해요." : GeneratorSupport.BUDGET_REFERENCE);
        if (days != null && total / days < GeneratorSupport.MIN_BUDGET_PER_DAY) {
            blockers.add(new Blocker("budget_floor", Slot.EXTRAS, "예산을 다시 알려줄래요?",
                    "하루 5만원보다 적은 예산으로는 일정을 만들기 어려워요.", "예: 예산은 일행 전체 50만원",
                    List.of("예산은 상관없어", "예산은 일행 전체 " + won(days * 100_000L))));
        }
        return BigDecimal.valueOf(total);
    }

    private static java.util.Optional<String> companionFragment(Draft draft, String companion) {
        // 아이 나이·부모님 동반처럼 동행 값 하나로 담기지 않는 사정은 원문으로 넘긴다.
        if (!"family".equals(companion) && !"parents".equals(companion)) return java.util.Optional.empty();
        return draft.fact(DraftField.COMPANION).map(Fact::raw).filter(r -> r != null && !r.isBlank())
                .map(r -> "동행: " + r);
    }

    private static java.util.Optional<String> transportFragment(String mode, boolean tentative) {
        if (tentative) return java.util.Optional.of("이동: 걷는 쪽을 생각 중");
        if (mode == null) return java.util.Optional.empty();
        return java.util.Optional.ofNullable(switch (mode) {
            case "transit" -> "이동: 대중교통(차 없음)";
            case "walk_transit" -> "이동: 주로 걸어서, 먼 곳은 택시나 버스";
            case "taxi" -> "이동: 택시";
            case "mixed" -> "이동: 여러 교통편";
            default -> null;
        });
    }

    private static void listFragment(String label, List<Item> items, List<String> fragments,
                                     Map<Slot, List<String>> notes) {
        if (items.isEmpty()) return;
        fragments.add(label + ": " + String.join(", ", items.stream().map(Item::text).toList()));
        addNote(notes, Slot.EXTRAS, GeneratorSupport.CONDITIONS_REFERENCE);
    }

    /**
     * 모델이 추론한 항목도 조건으로 보낸다. 확인 화면에 빼는 안내로 보여 사용자가 고칠 수 있다.
     */
    private static void restrictionFragment(String label, List<Item> items, List<PlaceRestriction> restrictions,
                                            List<String> fragments, Map<Slot, List<String>> notes) {
        if (items.isEmpty()) return;
        fragments.add(label + ": " + String.join(", ", items.stream().map(Item::text).toList()));
        for (Item item : items) {
            List<PlaceRestriction> found = GeneratorSupport.restrictionsOf(item.text());
            found.stream().filter(r -> !restrictions.contains(r)).forEach(restrictions::add);
            if (found.isEmpty()) {
                addNote(notes, Slot.EXTRAS, item.text() + " · " + GeneratorSupport.RESTRICTION_REFERENCE);
            } else if (found.size() == 1) {
                addNote(notes, Slot.EXTRAS, item.text() + " · " + GeneratorSupport.restrictionNote(found.get(0)));
            } else {
                found.forEach(r -> addNote(notes, Slot.EXTRAS,
                        GeneratorSupport.restrictionLabel(r) + " · " + GeneratorSupport.restrictionNote(r)));
            }
        }
    }

    /** 확정 조건은 모두 전달하고 선호만 최근 순으로 줄인다. 전체 상한 초과는 기존 확인 절차로 돌린다. */
    private static List<String> latestWithin(List<String> texts, Set<String> mandatory, String separator) {
        int remaining = MAX_PRIORITIES_TEXT - String.join(separator, mandatory).length();
        List<String> kept = new ArrayList<>();
        for (String text : texts.reversed()) {
            if (!mandatory.contains(text)) {
                int size = text.length() + (kept.isEmpty() && mandatory.isEmpty() ? 0 : separator.length());
                if (size > remaining) continue;
                remaining -= size;
            }
            kept.add(text);
        }
        return kept.reversed();
    }

    private static List<String> deriveCategories(List<String> themes) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : themes) out.addAll(GeneratorSupport.THEME_DEFAULT_CATEGORIES.getOrDefault(t, List.of()));
        List<String> derived = out.stream().limit(4).toList();
        return derived.isEmpty() ? GeneratorSupport.DEFAULT_CATEGORIES : derived;
    }

    static String userValue(Draft draft, DraftField field) {
        return draft.fact(field).filter(f -> f.source().fromUser()).map(Draft.Fact::value).orElse(null);
    }

    static List<Item> userItems(Draft draft, DraftField field) {
        return draft.items(field).stream().filter(i -> i.source().fromUser())
                .filter(i -> field != DraftField.MUST_VISIT || i.source() == FieldSource.USER
                        && ExplicitWishScope.optionalClause(i.raw(), i.text()) == null
                        && !ExplicitWishScope.actionInsteadOfPlace(i.raw(), i.text()))
                .toList();
    }

    private static List<String> whitelisted(List<Item> items, Set<String> allowed) {
        return items.stream().map(Item::text).filter(allowed::contains).distinct().toList();
    }

    private static List<String> phrases(List<DateCandidates.Range> ranges, LocalDate today) {
        return ranges.stream().map(r -> DateCandidates.phrase(r, today)).toList();
    }

    private static void addNote(Map<Slot, List<String>> notes, Slot slot, String note) {
        if (note == null) return;
        List<String> list = notes.computeIfAbsent(slot, s -> new ArrayList<>());
        if (!list.contains(note)) list.add(note);
    }

    private static List<String> nonBlank(String... values) {
        List<String> out = new ArrayList<>();
        for (String v : values) if (v != null && !v.isBlank()) out.add(v);
        return out;
    }

    static String won(long amount) {
        if (amount % 10_000 == 0) return (amount / 10_000) + "만원";
        return String.format("%,d원", amount);
    }

    static LocalDate parseDate(String value) {
        if (value == null) return null;
        try {
            return LocalDate.parse(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static String inSet(String value, Set<String> allowed) {
        return value != null && allowed.contains(value) ? value : null;
    }

    private static String time(String value) {
        return value != null && value.matches("([01]\\d|2[0-3]):[0-5]\\d") ? value : null;
    }

    /** 생성 요청에 넘기는 도착·출발 시각. 형식이 맞지 않으면 null이다. */
    static java.time.LocalTime clock(Draft draft, DraftField field) {
        String t = time(draft.value(field));
        return t == null ? null : java.time.LocalTime.parse(t);
    }

    static Integer parseInt(String value, int min, int max) {
        Long v = parseLong(value);
        return v == null || v < min || v > max ? null : v.intValue();
    }

    static Long parseLong(String value) {
        if (value == null) return null;
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
