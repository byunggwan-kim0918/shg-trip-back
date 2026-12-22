package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.shg.trip.shgtrip.domain.itinerary.dto.BudgetComparison;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest.BudgetPolicy;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Verdict;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 저장 관문. 저장할 일정 엔티티를 판정해 HARD면 막는다. 편집 뒤에도 같은 기준으로 다시 판정해 안내를 바꾼다.
 * 판정 대상은 매퍼가 장소를 찾지 못한 스텝을 버린 뒤의 실제 저장 객체다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QualityGate {

    /**
     * @param rules        판정 입력
     * @param fixedNotices 판정으로 다시 만들 수 없는 안내(운전면허·못 찾은 장소). 편집 뒤에도 그대로 둔다
     * @param partySize    여행 인원. 편집한 구간 요금을 생성 때와 같은 인원으로 곱한다. 모르면 null
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PlanContext(ItineraryRules.Context rules, List<String> fixedNotices, Integer partySize,
                              BudgetPolicy budgetPolicy, BudgetComparison.Option budgetOption, SavedConsultation consultation,
                              boolean separateWantNotices) {
        public PlanContext(ItineraryRules.Context rules, List<String> fixedNotices, Integer partySize,
                           BudgetPolicy budgetPolicy, BudgetComparison.Option budgetOption, SavedConsultation consultation) {
            this(rules, fixedNotices, partySize, budgetPolicy, budgetOption, consultation, true);
        }
        public PlanContext(ItineraryRules.Context rules, List<String> fixedNotices, Integer partySize,
                           BudgetPolicy budgetPolicy, BudgetComparison.Option budgetOption) {
            this(rules, fixedNotices, partySize, budgetPolicy, budgetOption, null);
        }
        public PlanContext(ItineraryRules.Context rules, List<String> fixedNotices, Integer partySize) {
            this(rules, fixedNotices, partySize, null, null);
        }
        public PlanContext {
            fixedNotices = fixedNotices == null ? List.of() : List.copyOf(fixedNotices);
        }

        public PlanContext(ItineraryRules.Context rules, List<String> fixedNotices) {
            this(rules, fixedNotices, null);
        }
    }

    public SavedConsultation savedConsultation(Itinerary itinerary) {
        PlanContext context = read(itinerary);
        return context == null ? null : context.consultation();
    }

    public BudgetComparison budgetComparison(Itinerary itinerary) {
        if (itinerary.getTotalBudget() == null) return null;
        return budgetComparison(itinerary, accessCharges(itinerary, read(itinerary)));
    }

    public BudgetComparison budgetComparison(Itinerary itinerary, List<AccessFares.Charge> access) {
        if (itinerary.getTotalBudget() == null) return null;
        PlanContext ctx = read(itinerary);
        var costs = budgetCosts(itinerary, access);
        var option = ctx == null ? null : ctx.budgetOption();
        var budget = itinerary.getTotalBudget();
        return new BudgetComparison(ctx == null ? null : ctx.budgetPolicy(), costs, option, costs.assess(budget),
                option == null ? null : option.projected().assess(budget));
    }

    private List<AccessFares.Charge> accessCharges(Itinerary itinerary, PlanContext ctx) {
        return accessCharges(itinerary, ctx, factsReader.find(placeIds(itinerary)));
    }

    private static List<AccessFares.Charge> accessCharges(Itinerary itinerary, PlanContext ctx,
                                                          Map<Long, PlaceFactsReader.PlaceFact> facts) {
        var visits = new java.util.HashMap<Long, VisitFacts>();
        facts.forEach((id, fact) -> visits.put(id, fact.visit()));
        return AccessFares.forTrip(SavedItineraryFacts.steps(itinerary), visits, ctx == null ? null : ctx.partySize());
    }

    private static BudgetComparison.Costs budgetCosts(Itinerary itinerary, List<AccessFares.Charge> access) {
        return TripBudget.costs(SavedItineraryFacts.steps(itinerary), SavedItineraryFacts.candidates(itinerary),
                itinerary.getStartDate(), access);
    }

    public void enforceBudgetAfterEdit(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        String message = budgetViolation(itinerary, ctx, null);
        if (message != null) throw new BusinessException(ErrorCode.INVALID_INPUT, message);
    }

    private String budgetViolation(Itinerary itinerary, PlanContext ctx, Map<Long, PlaceFactsReader.PlaceFact> facts) {
        if (ctx == null || ctx.budgetPolicy() != BudgetPolicy.CAP || itinerary.getTotalBudget() == null) return null;
        var costs = budgetCosts(itinerary, facts == null ? accessCharges(itinerary, ctx) : accessCharges(itinerary, ctx, facts));
        var excess = costs.total().subtract(itinerary.getTotalBudget());
        if (excess.signum() <= 0) return null;
        var confirmedExcess = costs.confirmed().subtract(itinerary.getTotalBudget());
        String cause = confirmedExcess.signum() > 0
                ? "확인된 비용만으로 예산 상한을 " + confirmedExcess.toPlainString() + "원 넘어요."
                : "추정 비용을 포함한 합계가 예산 상한을 " + excess.toPlainString() + "원 넘어요.";
        return cause
                + " (합계 " + costs.total().toPlainString() + "원, 상한 " + itinerary.getTotalBudget().toPlainString() + "원)"
                + unknownCostsNotice(costs);
    }

    private static String unknownCostsNotice(BudgetComparison.Costs costs) {
        return costs.unknown() == 0 ? "" : " 미확인 비용 " + costs.unknown() + "건은 합계에서 빠져 있어요.";
    }

    /** 생성 때 반영한 여행 인원. 기록이 없는 옛 일정이면 null이다. */
    public Integer partySize(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        return ctx == null ? null : ctx.partySize();
    }

    public List<com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation> reservations(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        return ctx == null || ctx.rules() == null ? List.of() : ctx.rules().reservations();
    }

    public String transportPreference(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        return ctx == null || ctx.rules() == null ? null : ctx.rules().transportPref();
    }

    /** 마지막 날 출발 허브 도착 마감(자정부터 분). 출발 시각이 없거나 기록이 없는 옛 일정이면 null이다. */
    public Integer departureDeadline(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        return ctx == null || ctx.rules() == null ? null : ctx.rules().lastDayHubDeadline();
    }

    public List<CriticalConnectionReview> criticalConnections(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        return ctx == null ? List.of() : CriticalConnectionReview.find(itinerary, ctx.rules());
    }

    /** HARD 판정. 저장 트랜잭션이 롤백되고 생성은 쿼터를 쓰지 않은 실패로 끝난다. */
    public static final class Rejected extends BusinessException {
        private final transient Verdict verdict;
        private final transient QualityNotices.Rejection reason;
        private final transient List<CriticalConnectionReview> review;

        Rejected(Verdict verdict) {
            this(verdict, QualityNotices.rejection(verdict, null));
        }

        Rejected(Verdict verdict, ItineraryRules.Context ctx) {
            this(verdict, QualityNotices.rejection(verdict, ctx));
        }

        private Rejected(Verdict verdict, QualityNotices.Rejection reason) {
            this(verdict, reason, List.of());
        }

        Rejected(Verdict verdict, QualityNotices.Rejection reason, List<CriticalConnectionReview> review) {
            super(ErrorCode.QUALITY_GATE_FAILED, rejectionMessage(reason));
            this.verdict = verdict;
            this.reason = reason;
            this.review = review;
        }

        public Verdict verdict() {
            return verdict;
        }

        public QualityNotices.Rejection reason() {
            return reason;
        }

        public List<CriticalConnectionReview> review() {
            return review;
        }
    }

    /**
     * 저장하지 않은 생성의 사용자 문구. {@link ErrorCode#QUALITY_GATE_FAILED} 기본 문구와 같은 순서로 쓴다.
     *
     * @param reason 판정 사유. 판정 밖의 거부(구조 검증)는 null
     */
    public static String rejectionMessage(QualityNotices.Rejection reason) {
        String cause = reason == null ? "이번에는 조건에 맞는 일정을 완성하지 못해 저장하지 않았어요." : reason.cause();
        String next = reason == null ? "다시 만들어 주세요." : reason.action();
        return cause + " " + next + " 생성 횟수는 차감되지 않았어요.";
    }

    private final ObjectMapper objectMapper;
    private final PlaceFactsReader factsReader;

    /** 여행 조건을 확인할 수 있는 일정만 저장한다. */
    public Verdict admit(Itinerary itinerary, PlanContext ctx) {
        Verdict verdict;
        List<String> notices;
        Map<Long, PlaceFactsReader.PlaceFact> currentFacts;
        try {
            currentFacts = facts(itinerary, ctx.rules());
            verdict = SavedItineraryFacts.evaluate(itinerary, ctx.rules(), currentFacts);
            notices = mergedNotices(verdict, ctx);
        } catch (RuntimeException e) {
            log.error("저장 전 여행 조건 검증 실패 type={}", e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR,
                    "여행 조건을 검증하지 못해 일정을 저장하지 않았어요. 잠시 뒤 다시 시도해 주세요.");
        }
        var rules = verdict.violations().stream().map(ItineraryRules.Violation::rule).toList();
        if (verdict.hard()) {
            log.warn("저장 관문 v{} 거부: {}", verdict.version(), rules);
            throw new Rejected(verdict, ctx.rules());
        }
        var withdrawn = itinerary.getSteps().stream().map(step -> step.getPlace()).filter(Objects::nonNull)
                .filter(place -> !SavedItineraryFacts.available(place)).findFirst();
        if (withdrawn.isPresent()) {
            throw new Rejected(verdict, new QualityNotices.Rejection("'" + withdrawn.get().getName()
                    + "' 방문이 불가능해 일정을 저장하지 않았어요.", "다른 장소를 골라 주세요."));
        }
        String budgetIssue = budgetViolation(itinerary, ctx, currentFacts);
        if (budgetIssue != null) {
            String action = ctx.budgetOption() == null ? "예산이나 원하는 선택 방문을 조정해 주세요."
                    : ctx.budgetOption().removed().stream().map(BudgetComparison.RemovedVisit::name)
                    .collect(java.util.stream.Collectors.joining(", ")) + " 제외 시 비용 부분 합계는 "
                    + ctx.budgetOption().projected().total().toPlainString() + "원이에요."
                    + unknownCostsNotice(ctx.budgetOption().projected()) + " 방문 또는 상한을 조정해 주세요.";
            throw new Rejected(verdict, new QualityNotices.Rejection(budgetIssue, action));
        }
        var review = CriticalConnectionReview.find(itinerary, ctx.rules());
        var conflict = review.stream().filter(CriticalConnectionReview::confirmedConflict).findFirst();
        if (conflict.isPresent()) {
            throw new Rejected(verdict, new QualityNotices.Rejection(
                    conflict.get().to() + "까지 해당 시각에 이어지는 교통편이 없어 저장하지 않았어요.",
                    "숙소나 방문 순서, 이용 가능한 이동수단을 조정해 주세요."));
        }
        if (!review.isEmpty()) {
            throw new Rejected(verdict, new QualityNotices.Rejection(
                    "운행이나 탑승 조건을 확인하지 못한 구간이 있어 일정을 저장하지 않았어요.",
                    "여행일 운행과 탑승 조건을 확인하거나 숙소·출발 시각·이동수단을 조정해 주세요."), review);
        }
        itinerary.applyQuality(notices, write(ctx));
        log.info("저장 관문 v{}: {}", verdict.version(), rules);
        return verdict;
    }

    /**
     * 판정 입력이 없는 일정(관문 이전에 만든 일정)은 생성 때 안내를 그대로 둔다.
     * 판정 입력을 읽지 못하거나 판정이 실패해도 편집은 막지 않고 상태·안내만 그대로 둔다.
     */
    public void reflectEdit(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        if (ctx == null) return;
        try {
            var steps = SavedItineraryFacts.steps(itinerary);
            var candidates = SavedItineraryFacts.candidates(itinerary);
            Verdict verdict = new ItineraryRules().evaluate(steps, candidates, ctx.rules(), facts(itinerary, ctx.rules()));
            List<String> notices = new ArrayList<>(mergedNotices(verdict, ctx));
            notices.addAll(QualityNotices.mealWindows(steps, candidates, ctx.rules()));
            unreachableNotices(itinerary).stream().filter(n -> !notices.contains(n)).forEach(notices::add);
            if (ctx.budgetOption() == null) itinerary.reflectEdit(notices);
            else itinerary.applyQuality(notices, write(new PlanContext(ctx.rules(), ctx.fixedNotices(), ctx.partySize(),
                    ctx.budgetPolicy(), null, ctx.consultation(), ctx.separateWantNotices())));
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("편집 뒤 판정 실패 itineraryId={} type={}", itinerary.getId(), e.getClass().getSimpleName());
        }
    }

    /**
     * 편집으로 새로 생긴 이용 불가·필수 조건 위반만 거절한다. 선호와 수락한 미충족 조건은 안내로 남긴다.
     */
    private static final java.util.Set<ItineraryRules.Rule> EDIT_BLOCKING = java.util.EnumSet.of(
            ItineraryRules.Rule.CLOSED_DAY, ItineraryRules.Rule.PLACE_UNAVAILABLE, ItineraryRules.Rule.OUTSIDE_HOURS, ItineraryRules.Rule.UNREACHABLE,
            ItineraryRules.Rule.RESERVATION_MISSED, ItineraryRules.Rule.SCHEDULE_OVERLAP,
            ItineraryRules.Rule.WANT_TIME, ItineraryRules.Rule.WANT_MISSING, ItineraryRules.Rule.REQUIRED_FOOD_MISSING,
            ItineraryRules.Rule.REQUIRED_NO_SLOT, ItineraryRules.Rule.REQUIRED_NOT_FOUND,
            ItineraryRules.Rule.STAY_MISMATCH, ItineraryRules.Rule.AREA_MISSING, ItineraryRules.Rule.CITY_DAYS,
            ItineraryRules.Rule.DEPARTURE_MISSED, ItineraryRules.Rule.DEPARTURE_UNREACHABLE,
            ItineraryRules.Rule.AVOID);

    /** 예전 일정도 날짜와 장소 사실만으로 확인할 수 있는 제약은 검사한다. */
    public List<ItineraryRules.Violation> editBlocking(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        if (itinerary.getPlanContext() != null && (ctx == null || ctx.rules() == null)) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "저장된 여행 조건을 확인할 수 없어 변경하지 않았어요.");
        }
        ItineraryRules.Context rules = ctx == null
                ? new ItineraryRules.Context(null, null, itinerary.getStartDate(), 0, null) : ctx.rules();
        try {
            return blocking(SavedItineraryFacts.evaluate(itinerary, rules, facts(itinerary, rules)));
        } catch (RuntimeException e) {
            log.warn("편집 전후 판정 실패 itineraryId={} type={}", itinerary.getId(), e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR,
                    "방문 가능 시간을 확인하지 못해 일정을 바꾸지 않았어요. 잠시 뒤 다시 시도해 주세요.");
        }
    }

    private static List<ItineraryRules.Violation> blocking(Verdict verdict) {
        return verdict.violations().stream().filter(v -> EDIT_BLOCKING.contains(v.rule())).toList();
    }

    /** 편집한 구간에 고르신 수단으로 그 시각 편이 없으면 숨기지 않고 안내한다. */
    private static List<String> unreachableNotices(Itinerary itinerary) {
        List<com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep> steps = itinerary.getSteps().stream()
                .sorted(java.util.Comparator.comparingInt(
                        com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep::getStepOrder)).toList();
        List<String> out = new ArrayList<>();
        for (int i = 1; i < steps.size(); i++) {
            var s = steps.get(i);
            var prev = steps.get(i - 1);
            var r = com.shg.trip.shgtrip.domain.planning.dto.TransportRoute.fromJson(s.getTransportationRoute());
            if (r == null || !r.unreachable() || !prev.getDayNumber().equals(s.getDayNumber())
                    || prev.getPlace() == null || s.getPlace() == null) continue;
            out.add(TripPlanner.unreachableNotice(s.getDayNumber(), prev.getEndTime(), prev.getPlace().getName(),
                    s.getPlace().getName()));
        }
        return out;
    }

    /**
     * @param notices  교체 뒤 편집 재판정이 남길 안내(고정 안내 포함)
     * @param blocking 교체 뒤 편집이 받지 않는 위반({@link #editBlocking}과 같은 기준)
     */
    public record SwapPreview(List<String> notices, List<ItineraryRules.Violation> blocking,
                              VisitFacts replacementFacts, String start, String end, boolean overflow) {
        public SwapPreview(List<String> notices, List<ItineraryRules.Violation> blocking, VisitFacts facts) {
            this(notices, blocking, facts, null, null, false);
        }

        public SwapPreview(List<String> notices, List<ItineraryRules.Violation> blocking) {
            this(notices, blocking, null);
        }
    }

    /**
     * 교체 뒤 편집 재판정이 남길 안내를 미리 만든다. 일정 엔티티는 바꾸지 않는다.
     *
     * @return 판정이 실패하면 null. 판정 입력이 없으면 기존 안내를 유지하고 방문 가능성만 확인한다
     */
    public SwapPreview previewSwap(Itinerary itinerary, ItineraryStep target, Place replacement,
                                   GeoUtils.TransportLeg incoming, ItineraryStep next,
                                   GeoUtils.TransportLeg outgoing) {
        PlanContext ctx = read(itinerary);
        try {
            List<Long> ids = new ArrayList<>(placeIds(itinerary));
            if (replacement != null && replacement.getId() != null) ids.add(replacement.getId());
            var rules = ctx == null ? new ItineraryRules.Context(null, null, itinerary.getStartDate(), 0, null) : ctx.rules();
            var facts = facts(ids, rules);
            var projection = SavedItineraryFacts.projectSwap(itinerary, target, replacement, incoming, next,
                    outgoing, rules, facts);
            Verdict verdict = projection.verdict();
            var replacementFact = replacement == null ? null : facts.get(replacement.getId());
            List<String> notices = ctx == null ? itinerary.getQualityNotices() : new ArrayList<>(mergedNotices(verdict, ctx));
            if (ctx != null) notices.addAll(projection.mealNotices());
            return new SwapPreview(notices == null ? List.of() : notices, blocking(verdict),
                    replacementFact == null ? null : replacementFact.visit(), projection.start(), projection.end(),
                    projection.overflow());
        } catch (RuntimeException e) {
            log.error("교체 미리보기 판정 실패 itineraryId={} type={}", itinerary.getId(), e.getClass().getSimpleName());
            return null;
        }
    }

    /** 판정 안내 뒤에 고정 안내를 붙인다. 생성 중 미리보기도 같은 순서를 써야 화면 안내가 저장 뒤와 같다. */
    static List<String> mergedNotices(Verdict verdict, PlanContext ctx) {
        List<String> out = new ArrayList<>(QualityNotices.of(verdict, ctx.rules()));
        for (String n : ctx.fixedNotices()) {
            if (!ctx.separateWantNotices() && QualityNotices.legacyWantNotice(ctx.rules(), n)) continue;
            if (!out.contains(n)) out.add(n);
        }
        return out;
    }

    public TripConditions conditionsOf(Itinerary itinerary) {
        PlanContext ctx = read(itinerary);
        return ctx == null || ctx.rules() == null ? null : ctx.rules().conditions();
    }

    private Map<Long, PlaceFactsReader.PlaceFact> facts(Itinerary itinerary, ItineraryRules.Context rules) {
        return facts(placeIds(itinerary), rules);
    }

    private Map<Long, PlaceFactsReader.PlaceFact> facts(List<Long> ids, ItineraryRules.Context rules) {
        var facts = factsReader.find(ids);
        if (rules == null || rules.conditions() == null) return facts;
        var result = new java.util.HashMap<>(facts);
        result.replaceAll((id, f) -> new PlaceFactsReader.PlaceFact(f.value(), f.partOf(), f.reachable(),
                f.closedDays(), rules.conditions().visitFacts(id, f.visit())));
        return result;
    }

    private static List<Long> placeIds(Itinerary itinerary) {
        return itinerary.getSteps().stream().map(ItineraryStep::getPlace).filter(Objects::nonNull)
                .map(Place::getId).filter(Objects::nonNull).distinct().toList();
    }

    private String write(PlanContext ctx) {
        try {
            return objectMapper.writeValueAsString(ctx);
        } catch (Exception e) {
            log.warn("판정 입력 기록 실패 type={}", e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "여행 조건을 기록할 수 없어 저장하지 않았어요.");
        }
    }

    private PlanContext read(Itinerary itinerary) {
        if (itinerary.getPlanContext() == null) return null;
        try {
            // 여행 조건의 제약 이름이 바뀌어도 저장된 일정의 편집 재판정이 꺼지지 않게 한다.
            return objectMapper.readerFor(PlanContext.class)
                    .with(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
                    .readValue(itinerary.getPlanContext());
        } catch (Exception e) {
            log.warn("판정 입력 읽기 실패 itineraryId={}: {}", itinerary.getId(), e.getClass().getSimpleName());
            return null;
        }
    }
}
