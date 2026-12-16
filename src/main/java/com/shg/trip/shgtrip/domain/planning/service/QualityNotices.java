package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules.Violation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 판정 결과를 일정 화면 안내 문구로 바꾼다. HARD는 경고로 보이고, SOFT는 사용자가 대안으로 고칠 수 있는 것만,
 * UNKNOWN은 여행자가 직접 확인해야 하는 것만 남긴다.
 * 화면은 "N일차 본문. 원인." 형식을 날짜별로 나눠 보여 주므로 문장 앞에 일차를 둔다.
 */
public final class QualityNotices {

    private QualityNotices() {}

    public static List<String> of(ItineraryRules.Verdict verdict, ItineraryRules.Context ctx) {
        if (verdict == null) return List.of();
        Set<String> out = new LinkedHashSet<>();
        verdict.violations().stream()
                // 여행 전체 위반(day 0)은 날짜별 안내 뒤에 둔다
                .sorted(Comparator.comparingInt((Violation v) -> v.day() == 0 ? Integer.MAX_VALUE : v.day())
                        .thenComparing(Violation::rule))
                .map(v -> text(v, ctx))
                .filter(java.util.Objects::nonNull)
                .forEach(out::add);
        return List.copyOf(out);
    }

    // default 없이 모든 규칙을 나열해 새 규칙이 문구 없이 추가되면 컴파일이 깨진다.
    private static String text(Violation v, ItineraryRules.Context ctx) {
        int d = v.day();
        return switch (v.rule()) {
            case DAY_MISSING -> d + "일차 일정이 비어 있어요.";
            case PLACE_UNAVAILABLE -> d + "일차 " + quoted(v, 0) + " 이용 불가(" + quoted(v, 1) + ")";
            case CLOSED_DAY -> d + "일차 " + quoted(v, 0) + " 휴무일이에요. 다른 곳으로 바꿔 주세요.";
            case DEPARTURE_MISSED, DEPARTURE_UNREACHABLE -> d + "일차 출발 시각에 맞추기 어려워요. 출발 시간을 다시 확인해 주세요.";
            case AREA_MISSING -> "들르기로 한 " + quoted(v, 0) + "에 가는 일정이 없어요.";
            case STAY_MISMATCH -> d + "일차 밤 숙소가 묵기로 한 " + quoted(v, 0) + " 지역과 달라요.";
            case LUNCH_MISSING -> lunchNotice(v);
            case RENTAL_HANDOFF -> d + "일차 " + quoted(v, 0) + "에서 렌터카와 다른 교통편을 바꿔 타요. 차를 빌리고 반납할 곳을 확인해 주세요.";
            case DINNER_MISSING -> d + "일차에 저녁 식사가 없어요.";
            // 숙소·출발 허브는 편집으로 자리와 시각이 바뀌지 않아 할 일을 붙이지 않는다.
            case NOT_ENDING_AT_LODGING -> d + "일차 일정이 숙소에서 끝나지 않아요.";
            case DEPARTURE_LATE -> d + "일차 일정이 늦게 끝나 돌아가는 길이 빠듯해요.";
            case OUTSIDE_HOURS -> d + "일차 " + quoted(v, 0) + " 방문 시간이 영업시간을 벗어나요. 순서를 바꾸거나 대안으로 바꿔 주세요.";
            case SAME_DAY_MEAL_KIND -> d + "일차 점심과 저녁이 같은 종류예요(" + String.join("·", v.evidence())
                    + "). 한 곳을 대안으로 바꿔 보세요.";
            case MEAL_KIND_REPEATED -> "같은 종류 식당이 " + v.evidence().size() + "번 나와요(" + quoted(v, 0)
                    + " 등). 대안으로 바꿔 보세요.";
            case CAFE_PER_DAY -> d + "일차에 카페·디저트가 " + v.evidence().size() + "곳이에요. 한 곳을 대안으로 바꿔 보세요.";
            case NO_NON_FOOD_ACTIVITY -> d + "일차에 식사·카페 말고 둘러볼 곳이 없어요.";
            case ADDRESS_REGION_MISMATCH -> d + "일차 " + quoted(v, 0) + "의 주소가 여행지와 달라요. 대안으로 바꾸거나 빼 주세요.";
            case WANT_MISSING -> scoped(d) + requestLabel(v, ctx) + quoted(v, 0) + " 방문을 일정에 넣지 못했어요.";
            case WANT_NOT_FOUND -> scoped(d) + "장소 정보를 확인하지 못해 " + quoted(v, 0) + " 방문을 일정에 넣지 못했어요.";
            case WANT_NO_SLOT -> scoped(d) + "요청하신 활동 " + quoted(v, 0) + "의 방문 조건을 충족하지 못했어요.";
            case WANT_ACCEPTED_UNMET -> scoped(d) + "그대로 두기로 한 요청을 일정에 넣지 못했어요. " + quoted(v, 0);
            case WANT_FOOD_MISSING -> scoped(d) + "요청하신 음식 " + quoted(v, 0) + " 메뉴를 제공하는 식당을 확인하지 못했어요.";
            case REQUIRED_NOT_FOUND, REQUIRED_NO_SLOT ->
                    scoped(d) + "꼭 가고 싶다고 한 " + quoted(v, 0) + " 방문을 일정에 넣지 못했어요.";
            case REQUIRED_FOOD_MISSING -> scoped(d) + "필수 음식 " + quoted(v, 0) + " 메뉴를 제공하는 식당을 확인하지 못했어요.";
            case HOURS_UNKNOWN -> d + "일차 " + quoted(v, 1) + " 영업시간을 확인하지 못했어요. 가기 전에 확인해 주세요.";
            case SOLAR_TIME_UNKNOWN -> d + "일차 " + quoted(v, 0) + "의 현지 일출·일몰 시각을 확인하지 못했어요.";
            case BOOKING_MUST_BE_CONFIRMED -> d + "일차 " + quoted(v, 0)
                    + " 방문에는 사전 예약이 필요해요. 방문 전에 예약 가능 여부를 확인해 주세요.";
            case RESERVATION_MISSED -> quoted(v, 0) + " 예약(" + quoted(v, 1) + ")을 지킬 수 없어요. " + v.message();
            case WANT_TIME -> d + "일차 " + quoted(v, 0) + " 방문이 요청하신 시간대와 달라요. 방문 순서를 확인해 주세요.";
            case CITY_DAYS -> quoted(v, 0) + "에서 " + (v.evidence().size() > 1 ? v.evidence().get(1) : "")
                    + "일을 보내기로 했는데 " + (v.evidence().size() > 2 ? v.evidence().get(2) : "") + "일이에요.";
            case AVOID -> d + "일차 " + quoted(v, 0) + " 방문이 피하고 싶다고 한 조건에 걸려요. 대안으로 바꿔 주세요.";
            case UNREACHABLE -> d + "일차 " + quoted(v, 0) + " 방문에는 별도 출입 자격이 필요해요. 대안으로 바꿔 주세요.";
            case SCHEDULE_OVERLAP -> d + "일차 " + quoted(v, 0) + " 방문 후 " + quoted(v, 1)
                    + "에 제시간에 도착할 수 없어요. " + v.fix();
            case TRAVEL_MISSING -> v.evidence().size() > 2 && !v.evidence().get(2).isEmpty()
                    ? d + "일차 " + quoted(v, 0) + "에서 " + quoted(v, 1) + "까지 약 " + v.evidence().get(2)
                    + "km를 이동 시간 없이 건너뛰어요. 멀리 떨어진 장소를 빼거나 다시 만들어 주세요."
                    : d + "일차 " + quoted(v, 0) + "에서 " + quoted(v, 1) + "까지 이동 시간을 알 수 없어요. "
                    + "한 곳을 대안으로 바꿔 주세요.";
            case EARLY_FINISH -> isLastDayWithoutDeparture(d, ctx)
                    ? d + "일차 일정이 " + first(v) + "에 끝나요. 다음에 만들 때 출발 시간을 알려 주면 마지막 날을 더 채울 수 있어요."
                    : null;
            // 시설 안·환승 대기 식사는 일정 카드가 시각과 장소를 보인다.
            case MEAL_VENUE_UNKNOWN -> null;
            // 거리·시각 배치는 사용자가 대안 하나를 바꿔서는 고칠 수 없다.
            case LEG_OVER_CAP, DAY_DISTANCE_OVER_CAP, MEALS_BACK_TO_BACK, PACE_SHORT, LONG_LEG -> null;
            case LONG_GAP -> v.evidence().size() == 3
                    ? d + "일차 " + v.evidence().get(0) + "~" + v.evidence().get(1) + " 사이 예정 이동을 빼면 약 "
                    + v.evidence().get(2) + "분이 남아요. 다음 방문 시각에 맞춰 휴식 시간을 정해 보세요." : null;
            // 근거가 이름·분류 추정이라 경고로 띄우면 잘못 본 것까지 사용자에게 보인다.
            case CONSECUTIVE_MEAL_KIND, SAME_DAY_MEAL_GROUP, MEAL_GROUP_REPEATED, STRENUOUS, DUPLICATE -> null;
            // 생성 때 이유를 붙인 고정 안내(TripPlanner.tripNotes)로 남는다.
            case DAILY_TRANSIT -> null;
        };
    }

    private static String scoped(int day) {
        return day > 0 ? day + "일차 " : "여행 전체 · ";
    }

    /** 옛 PlanContext에는 요구 ID 대신 완성 문장이 있다. 저장된 요구로 당시 문장을 재구성해 일치할 때만 걷어낸다. */
    static boolean legacyWantNotice(ItineraryRules.Context context, String notice) {
        if (context == null || context.conditions() == null) return false;
        for (var want : context.conditions().wants()) {
            String subject = "'" + want.text() + "'은(는) ";
            String requested = "요청하신 " + subject;
            if (want.accepted() && notice.equals("그대로 두기로 하신 " + subject + "일정에 넣지 못했어요.")) return true;
            if (want.reach() == com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Reach.NOT_FOUND
                    && notice.equals(requested + "아직 업데이트가 되지 않아 일정에 넣지 못했어요.")) return true;
            String missing = requested + "일정에 넣지 못했어요.";
            if (notice.equals(missing)) return true;
            if (want.food() != null && notice.equals(missing
                    + " 여행지에서 그 음식을 낸다고 메뉴로 확인되는 식당을 찾지 못했어요.")) return true;
            for (var cause : DraftItineraryPlanner.MissCause.values()) {
                if (notice.equals(missing + TripPlanner.missedWhy(cause))) return true;
            }
        }
        return false;
    }

    /** 편집·교체 미리보기에서만 실제 방문 시각을 알린다. 연속 식사 판정이나 저장 제한과는 독립이다. */
    static List<String> mealWindows(List<StepData> steps, List<PlaceCandidate> candidates, ItineraryRules.Context ctx) {
        if (ctx.comparisonDish() != null) return List.of();
        CandidateLookup lookup = new CandidateLookup(candidates);
        var windows = new LinkedHashMap<String, List<String>>();
        for (StepData step : steps) {
            Integer start = ScheduleTimes.toMinutesOrNull(step.startTime());
            if (start == null || !lookup.isMeal(step)) continue;
            String meal;
            if (InvariantChecker.inMealWindow(start, ScheduleTuning.LUNCH_START,
                    DayBuilder.LUNCH_LATEST_START + DayBuilder.LUNCH_GRACE)) meal = "점심";
            else if (InvariantChecker.inMealWindow(start, ScheduleTuning.DINNER_START, ScheduleTuning.DINNER_END)) meal = "저녁";
            else continue;
            windows.computeIfAbsent(step.dayNumber() + "일차 " + meal, k -> new ArrayList<>()).add(step.startTime());
        }
        return windows.entrySet().stream().filter(e -> e.getValue().size() > 1)
                .map(e -> e.getKey() + " 시간대에 식당 방문이 여러 번 있어요(" + String.join(", ", e.getValue())
                        + "). 계획한 순서와 식사 시간을 확인해 주세요.").toList();
    }

    private static String lunchNotice(Violation v) {
        String missing = v.day() + "일차에 점심 식사가 없어요.";
        if (v.evidence().isEmpty()) return missing;
        return switch (v.evidence().getFirst()) {
            case "lateMeal" -> v.day() + "일차 점심은 " + v.evidence().get(2) + "에 " + quoted(v, 1)
                    + "에서 늦게 시작해요. 그 시각의 주문 가능 여부를 확인해 주세요.";
            case "park" -> missing + " " + quoted(v, 1) + " 관람 중 점심시간을 따로 잡아 주세요. 식비도 추가로 필요해요.";
            case "transfer" -> missing + " " + quoted(v, 1) + "에서 " + quoted(v, 2)
                    + "까지 이동이 점심시간과 겹쳐요. 출발 전에 식사를 준비하고, 환승·수속에 필요한 시간을 남겨 주세요.";
            default -> missing;
        };
    }

    /**
     * @param cause  저장하지 않은 이유
     * @param action 사용자가 할 일. 같은 입력으로 다시 만들어도 막히는 사유는 입력을 고치라고 한다
     */
    public record Rejection(String cause, String action) {}

    /**
     * 저장하지 않은 일정의 사유. 같은 입력으로 다시 만들어도 막히는 사유(출발 시각)를 먼저 고른다.
     *
     * @param ctx 판정 입력. 모르면 null
     * @return HARD 위반이 없으면 null
     */
    public static Rejection rejection(ItineraryRules.Verdict verdict, ItineraryRules.Context ctx) {
        return rejection(verdict, ctx, null);
    }

    static Rejection rejection(ItineraryRules.Verdict verdict, ItineraryRules.Context ctx,
                               DraftItineraryPlanner.Result result) {
        if (verdict == null) return null;
        List<Violation> hard = verdict.violations().stream()
                .filter(v -> v.severity() == ItineraryRules.Severity.HARD)
                .sorted(Comparator.comparingInt((Violation v) -> causedByDeparture(v, ctx) ? 0 : 1)
                        .thenComparingInt(Violation::day)
                        .thenComparing(v -> v.rule() == ItineraryRules.Rule.REQUIRED_FOOD_MISSING)).toList();
        if (hard.isEmpty()) return null;
        Set<String> causes = new LinkedHashSet<>();
        Set<String> actions = new LinkedHashSet<>();
        for (Violation v : hard) {
            if (!causes.isEmpty() && !TripPlanner.UNMET_WANT_RULES.contains(v.rule())) continue;
            Rejection reason = withMissedReason(rejectionText(v, ctx), v, ctx, result);
            causes.add(reason.cause());
            actions.add(reason.action());
        }
        return new Rejection(String.join(" ", causes), String.join(" ", actions));
    }

    private static String requestLabel(Violation v, ItineraryRules.Context ctx) {
        if (ctx != null && ctx.conditions() != null && !v.evidence().isEmpty()
                && ctx.conditions().wants().stream().anyMatch(w -> !w.required() && w.text().equals(v.evidence().getFirst()))) {
            return "요청하신 ";
        }
        return "꼭 가고 싶다고 한 ";
    }

    private static Rejection withMissedReason(Rejection fallback, Violation violation, ItineraryRules.Context ctx,
                                              DraftItineraryPlanner.Result result) {
        if (ctx == null || ctx.conditions() == null || violation.evidence().isEmpty()) return fallback;
        var conditions = ctx.conditions();
        var want = conditions.wants().stream().filter(w -> violation.evidence().getFirst().equals(w.text()))
                .findFirst().orElse(null);
        if (want == null) return fallback;
        if (violation.rule() == ItineraryRules.Rule.REQUIRED_NO_SLOT && "evening".equals(want.timing())
                && conditions.arrival() != null && conditions.departure() != null) {
            return new Rejection(fallback.cause() + " 첫날 " + conditions.arrival() + " 도착과 마지막 날 "
                    + conditions.departure() + " 출발로는 해가 진 뒤 관람할 시간이 부족해요.", fallback.action());
        }
        if (violation.rule() != ItineraryRules.Rule.WANT_MISSING || result == null) return fallback;
        boolean gatewayStay = result.notes().stream().anyMatch(n -> n.startsWith(DraftItineraryPlanner.ARRIVAL_STAY_NOTICE));
        if (gatewayStay && result.omissions().stream().anyMatch(o -> o.day() == 2
                && WantMatcher.matches(want, o.place()))) {
            return new Rejection("공항 쪽에서 묵은 뒤 '" + want.text() + "'에 제시간에 도착하는 일정을 확인하지 못했어요.",
                    "이른 이동편과 역 주변 숙소의 늦은 체크인을 확인해 주세요. 첫날 도착을 앞당기거나 하루 더 머무는 방법도 있어요.");
        }
        String why = TripPlanner.missedWhy(want, result);
        if (why.isEmpty()) return fallback;
        String flight = ctx.lastDayHubDeadline() == null ? "" : " 마지막 날 공항·역 도착 목표는 "
                + ScheduleTimes.formatMinutes(ctx.lastDayHubDeadline()) + "예요.";
        return new Rejection(fallback.cause() + why + flight, "도착을 앞당기거나 하루 더 머물 수 있어요. "
                + "날짜가 고정이면 꼭 갈 곳의 우선순위를 바꿔 주세요.");
    }

    // 여행 조건이 없는 옛 판정 입력은 출발이 일러 빈 마지막 날도 날짜 누락으로 판정한다. 조건이 있으면 그날은 판정에서 빠진다.
    private static boolean causedByDeparture(Violation v, ItineraryRules.Context ctx) {
        return v.rule() == ItineraryRules.Rule.DEPARTURE_MISSED || v.rule() == ItineraryRules.Rule.DEPARTURE_UNREACHABLE
                || (v.rule() == ItineraryRules.Rule.DAY_MISSING && ctx != null && ctx.conditions() == null
                && ctx.lastDayHubDeadline() != null && ctx.dayCount() > 0 && v.day() == ctx.dayCount());
    }

    // default 없이 모든 규칙을 나열해 HARD로 올린 규칙에 거부 사유를 빠뜨리지 않게 한다.
    private static Rejection rejectionText(Violation v, ItineraryRules.Context ctx) {
        String retry = "다시 만들어 주세요.";
        String changeRequest = "요청을 조금 바꿔 다시 만들어 주세요.";
        String checkDeparture = "출발 시간을 확인한 뒤 다시 만들어 주세요.";
        return switch (v.rule()) {
            case DEPARTURE_MISSED -> new Rejection("마지막 날 출발 시각까지 공항·역에 닿는 일정을 만들 수 없어 저장하지 않았어요.",
                    checkDeparture);
            case DEPARTURE_UNREACHABLE -> new Rejection("숙소에서 바로 가도 마지막 날 출발 시각까지 공항·역에 닿지 못해 "
                    + "저장하지 않았어요.", "출발 시각을 늦춰 다시 만들어 주세요.");
            case STAY_MISMATCH -> new Rejection(v.day() + "일차 밤을 묵기로 한 " + quoted(v, 0) + "에서 묵을 숙소를 찾지 못해 "
                    + "저장하지 않았어요.", "숙박 계획을 바꿔 다시 만들어 주세요.");
            case AREA_MISSING -> new Rejection("들르기로 한 " + quoted(v, 0) + " 요청을 반영하지 못해 저장하지 않았어요.",
                    changeRequest);
            case DAY_MISSING -> causedByDeparture(v, ctx)
                    ? new Rejection("마지막 날 출발 시각이 일러 그날 일정을 넣지 못해 저장하지 않았어요.", checkDeparture)
                    : new Rejection(v.day() + "일차 일정을 채우지 못해 저장하지 않았어요.", retry);
            case PLACE_UNAVAILABLE -> new Rejection(v.day() + "일차 " + quoted(v, 0)
                    + " 이용이 불가능해 저장하지 않았어요. " + quoted(v, 1), retry);
            case CLOSED_DAY -> new Rejection(v.day() + "일차에 휴무일인 " + quoted(v, 0) + " 방문이 포함돼 저장하지 않았어요.", retry);
            case OUTSIDE_HOURS -> new Rejection(v.day() + "일차 " + quoted(v, 0) + " 방문을 영업시간 안에 배치하지 못해 저장하지 않았어요.",
                    retry);
            case WANT_MISSING -> new Rejection(requestLabel(v, ctx) + quoted(v, 0) + " 요청을 반영하지 못해 저장하지 않았어요.",
                    changeRequest);
            case RESERVATION_MISSED -> new Rejection(
                    quoted(v, 0) + " 예약(" + quoted(v, 1) + ")을 지킬 수 없어 저장하지 않았어요. " + v.message(),
                    v.fix());
            case WANT_TIME -> new Rejection(quoted(v, 0) + " 방문이 요청하신 시간대와 맞지 않아 저장하지 않았어요.", changeRequest);
            case CITY_DAYS -> new Rejection(quoted(v, 0) + "에서 보내기로 한 날 수를 맞추지 못해 저장하지 않았어요.",
                    changeRequest);
            case AVOID -> new Rejection(v.day() + "일차에 피하고 싶다고 한 " + quoted(v, 0) + " 방문이 포함돼 저장하지 않았어요.", retry);
            case UNREACHABLE -> new Rejection(v.day() + "일차에 들어갈 수 없는 " + quoted(v, 0) + " 방문이 포함돼 저장하지 않았어요.",
                    retry);
            case SCHEDULE_OVERLAP -> new Rejection(v.day() + "일차 " + quoted(v, 0) + " 방문 후 " + quoted(v, 1)
                    + "에 제시간에 도착할 수 없어 저장하지 않았어요.", v.fix());
            case TRAVEL_MISSING -> new Rejection(v.day() + "일차에 이동 시간을 계산할 수 없는 구간이 있어 저장하지 않았어요.", retry);
            case NOT_ENDING_AT_LODGING -> new Rejection(v.day() + "일차 밤에 묵을 숙소를 찾지 못해 저장하지 않았어요.", retry);
            case REQUIRED_NOT_FOUND -> new Rejection("꼭 가고 싶다고 한 " + quoted(v, 0)
                    + " 위치를 확인하지 못해 저장하지 않았어요.", "다른 곳으로 바꾸거나 빼고 다시 만들어 주세요.");
            case REQUIRED_FOOD_MISSING -> new Rejection("필수 음식 " + quoted(v, 0)
                    + " 메뉴를 제공하는 식당을 확인하지 못해 저장하지 않았어요.",
                    v.fix() == null ? "이용할 식당과 메뉴를 확인해 주세요." : v.fix());
            case REQUIRED_NO_SLOT -> new Rejection("꼭 하고 싶다고 한 " + quoted(v, 0)
                    + " 일정에 필요한 시간과 동선을 확보하지 못해 저장하지 않았어요.",
                    "도착을 앞당기거나 하룻밤 더 묵는 방법이 있어요. 출발편을 바꿀 수 있다면 출발 시각을 늦춰 주세요.");
            case LUNCH_MISSING, DINNER_MISSING, MEALS_BACK_TO_BACK, DEPARTURE_LATE, SAME_DAY_MEAL_KIND,
                 MEAL_KIND_REPEATED, CAFE_PER_DAY, NO_NON_FOOD_ACTIVITY, ADDRESS_REGION_MISMATCH, WANT_FOOD_MISSING,
                 WANT_NOT_FOUND, WANT_NO_SLOT, WANT_ACCEPTED_UNMET, HOURS_UNKNOWN, RENTAL_HANDOFF,
                 PACE_SHORT, LONG_GAP, LONG_LEG, DAILY_TRANSIT, STRENUOUS, DUPLICATE, EARLY_FINISH, LEG_OVER_CAP,
                 DAY_DISTANCE_OVER_CAP, CONSECUTIVE_MEAL_KIND, SAME_DAY_MEAL_GROUP, MEAL_GROUP_REPEATED,
                 MEAL_VENUE_UNKNOWN, SOLAR_TIME_UNKNOWN, BOOKING_MUST_BE_CONFIRMED -> null;
        };
    }

    private static boolean isLastDayWithoutDeparture(int day, ItineraryRules.Context ctx) {
        return ctx != null && ctx.dayCount() > 0 && day == ctx.dayCount() && !ctx.departureKnown();
    }

    private static String quoted(Violation v, int i) {
        return "'" + (v.evidence().size() > i ? v.evidence().get(i) : "") + "'";
    }

    private static String first(Violation v) {
        return v.evidence().isEmpty() ? "" : v.evidence().get(0);
    }
}
