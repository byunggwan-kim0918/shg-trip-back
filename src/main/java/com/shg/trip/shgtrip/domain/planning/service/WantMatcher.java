package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.name.LocalNameCheck;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.VisitScope;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 일정의 장소가 사용자 요구(장소·경험·음식)를 채우는지. 짓는 쪽과 검사가 같은 기준을 써야 넣은 요구가 빠졌다고 판정되지 않는다. */
public final class WantMatcher {

    private static final Pattern GENERIC_MEAL = Pattern.compile(
            "^(?:에(?:는)?\\s*)?(아침|점심|저녁)(?:을|를)?\\s*(?:먹기|식사(?:하기)?)$");
    // 두 어순 모두 같은 장소격을 쓰고 식당명·메뉴가 따로 주어진 경우에는 권역 식사로 추정하지 않는다.
    private static final String MEAL_LOCATION =
            "(.+?)(?:에서|에\\s*가서|[을를]\\s*방문해(?:서)?\\s*그곳에서)\\s*";
    private static final Pattern MEAL_IN_AREA = Pattern.compile(
            "^" + MEAL_LOCATION + "(점심|저녁)(?:을|를)?(?:\\s*따로)?(?:\\s*(?:먹기|식사하기|식사))?$");

    private static final Pattern PERIOD_THEN_AREA = Pattern.compile(
            "^(점심|저녁)(?:에는|에|은|는)?\\s+" + MEAL_LOCATION + "(?:먹기|식사하기|식사)$");

    private record RegionalRequest(String area, String period) {}

    private static RegionalRequest regionalRequest(String text) {
        String scoped = withoutVisitScope(text).replaceFirst("^(?:\\(\\s*\\)\\s*)?(?:에(?:는)?\\s+)?", "");
        var area = MEAL_IN_AREA.matcher(scoped);
        if (area.matches()) return new RegionalRequest(area.group(1), area.group(2));
        var period = PERIOD_THEN_AREA.matcher(scoped);
        return period.matches() ? new RegionalRequest(period.group(2), period.group(1)) : null;
    }

    static AreaMeal areaMeal(DraftPlan.Want want, TripConditions.Layout layout) {
        if (want == null || !"activity".equals(want.kind()) || want.place() != null || want.food() != null
                || want.satisfy() != null && !want.satisfy().isEmpty() || !want.localNames().isEmpty()) return null;
        return areaMeal(want.text(), layout);
    }

    record AreaMeal(TripConditions.Area area, int windowStart, int windowEnd) {
        String period() {
            return windowStart == ScheduleTuning.LUNCH_START ? "점심" : "저녁";
        }

        boolean eligible(PlaceCandidate restaurant) {
            return restaurant.mealEligible() && area.region() != null && area.region().equals(restaurant.region())
                    && area.kmTo(CandidateGeo.coordsOf(restaurant)) <= area.radiusKm();
        }

        boolean satisfiedBy(PlaceCandidate restaurant, int start, int end) {
            return eligible(restaurant) && InvariantChecker.inMealWindow(start, windowStart, windowEnd)
                    && end - start >= DayBuilder.MEAL_MINUTES;
        }
    }

    /** 특정 메뉴 없이 한 권역에서 별도 한 끼를 요청한 경우만 지명, 장소 역할, 체류시간으로 검증한다. */
    static AreaMeal areaMeal(TripConditions.Want want, TripConditions.Layout layout) {
        if (want.exactPlace() || want.food() != null || !want.placeIds().isEmpty() || !want.foodAliases().isEmpty()
                || !want.localNames().isEmpty() || want.satisfy() != null && !want.satisfy().isEmpty()) return null;
        return areaMeal(want.text(), layout);
    }

    static AreaMeal areaMeal(String text, TripConditions.Layout layout) {
        if (text == null || layout == null || layout.visitAreas().isEmpty()) return null;
        var request = regionalRequest(text);
        if (request == null) return null;
        String regionName = PlaceNames.exactKey(request.area());
        var areas = layout.visitAreas().stream().filter(a -> PlaceNames.exactKey(a.name()).equals(regionName))
                .limit(2).toList();
        if (areas.size() != 1) return null;
        return "점심".equals(request.period())
                ? new AreaMeal(areas.getFirst(), ScheduleTuning.LUNCH_START, ScheduleTuning.LUNCH_END)
                : new AreaMeal(areas.getFirst(), ScheduleTuning.DINNER_START, ScheduleTuning.DINNER_END);
    }

    private static final Set<String> TIME_WORDS = Set.of("일출", "일몰", "야경", "야간", "산책", "구경", "투어", "밤바다");
    static final Pattern LOCALITY = Pattern.compile(".+[동읍면리]");
    static final Pattern BRACKETS = Pattern.compile("[(\\[（【].*?[)\\]）】]");
    /** 같은 식당으로 보는 이름 뒤 덧붙은 글자 수("진로집본점"). */
    private static final int BRANCH_SUFFIX_CHARS = 3;
    /** 음식 종류가 아니라 조리법·끼니·업종을 가리키는 말. 이 말만 맞는 식당은 요청한 음식을 낸다고 볼 수 없다. */
    private static final Set<String> GENERIC_DISH = Set.of("구이", "찌개", "요리", "식사", "정식", "맛집",
            "料理", "定食", "食堂", "食事", "居酒屋", "レストラン", "餐厅", "饭店", "小吃");
    /** 음식 종류 전체를 가리키는 말. 다른 음식의 다른 표기로 오면 그 종류 식당이 모두 요청 음식을 내는 것이 된다. */
    private static final Set<String> DISH_CATEGORY = Set.of("해산물", "海鮮");

    // 저장된 장소 분류의 음식 계통을 식당 이름이나 개별 메뉴의 근거와 구분한다.
    private static final Map<String, String> CUISINE_LABELS = Map.ofEntries(
            Map.entry("한식", "korean"), Map.entry("한국", "korean"),
            Map.entry("중식", "chinese"), Map.entry("중국", "chinese"),
            Map.entry("일식", "japanese"), Map.entry("일본", "japanese"),
            Map.entry("대만", "taiwanese"), Map.entry("베트남", "vietnamese"),
            Map.entry("태국", "thai"), Map.entry("인도", "indian"),
            Map.entry("이탈리아", "italian"), Map.entry("프랑스", "french"),
            Map.entry("독일", "german"), Map.entry("멕시코", "mexican"),
            Map.entry("튀르키예", "turkish"), Map.entry("터키", "turkish"));
    private static final Pattern CUISINE_SUFFIX = Pattern.compile("\\s*(음식|요리|\\s+(?:food|cuisine))$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CUISINE_NAME = Pattern.compile("[a-z]+(?:[ -][a-z]+)*");

    private static final Set<String> GENERIC_CAFE = Set.of("카페", "카페가기", "카페방문", "카페방문하기", "카페들르기",
            "카페에가기", "카페에들르기", "카페에서쉬기", "카페투어", "카페를방문", "카페를방문하기");
    private static final Pattern QUALIFIED_CAFE = Pattern.compile("^(.+?)\\s+카페(?:에|를)?(?:\\s+(?:방문|방문하기|가기|들르기))?$");
    private static final Pattern DAY = Pattern.compile("(?<![0-9])([0-9]{1,2})\\s*일\\s*차");
    private static final Pattern ISO_DATE = Pattern.compile("(?<![0-9])([0-9]{4}-[0-9]{2}-[0-9]{2})(?![0-9])");
    private static final Pattern MONTH_DAY = Pattern.compile("(?<![0-9])(?:([0-9]{4})\\s*년\\s*)?([0-9]{1,2})\\s*월\\s*([0-9]{1,2})\\s*일(?!\\s*차)");
    private static final Pattern COUNT = Pattern.compile(
            "(?<![0-9가-힣])(?:(딱|정확히|최소|최대)\\s*)?([0-9]{1,2}|한|두|세|네)\\s*(번|회|곳|군데)(?![0-9])(?:\\s*(이상|이하))?");
    private static final Pattern DAILY = Pattern.compile("(?<![가-힣])(?:매일|하루에)(?=\\s|$)|(?<![가-힣])하루\\s*(?=[0-9한두세네])");
    static final Pattern CLOCK = Pattern.compile(
            "(?<![0-9])(?:(오전|오후)\\s*([0-9]{1,2})\\s*시(?!간)(?:\\s*([0-9]{1,2})\\s*분)?|([0-9]{1,2}):([0-9]{2}))(?![0-9])");
    private static final Pattern ENGLISH_DAY = Pattern.compile("(?i)\\bon day ([1-9]|one|two|three|four|five|six|seven)\\b");
    private static final Pattern JAPANESE_DAY = Pattern.compile("^([一二三四五六七八九十]|[0-9]{1,2})日目(?:に|は)");
    private static final Pattern ORDINAL_DAY = Pattern.compile("첫\\s*날|둘째\\s*날|셋째\\s*날|넷째\\s*날|다섯째\\s*날|여섯째\\s*날|일곱째\\s*날|마지막\\s*날|最終日");
    private static final Pattern PERIOD = Pattern.compile("(?:^|\\s)(오전|오후|아침)(?:에)?(?:\\s|$)");
    private static final Pattern SCOPE_PARTICLE = Pattern.compile(
            "(?:^|\\s)(?:에|에도|에는|와|과|및|또는|오전에?|오후에?|(?:아침|점심|저녁)(?:에는|에|은|는)?|밤에?|최소|이상|씩|이후|이전|부터|까지)(?=\\s|$)");


    private static final Pattern HOUR_MENTION = Pattern.compile("(?:[0-9]|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열)\\s*시(?!간)");
    private static final Pattern SUNSET_CLOCK = Pattern.compile("(일몰)\\s*\\(([0-9]{1,2}:[0-9]{2})\\)");
    private static final Pattern SOLAR_ESTIMATE = Pattern.compile(
            "\\((?=[^()]{0,100}일몰)(?=[^()]{0,100}[0-9]:[0-9]{2})[0-9년월일몰,·~: .-]{5,110}\\)");
    private static final Pattern END_BEFORE_DARK = Pattern.compile(
            "(?:해\\s*지기|일몰)\\s*전(?:에|까지)?\\s*(?:[가-힣]+(?:을|를)\\s*)?(?:내려|하산|마치|끝내|돌아|복귀)");
    private static final Pattern AT_SUNSET = Pattern.compile("(?:해\\s*질|일몰)\\s*(?:무렵|즈음)");

    static boolean endBeforeDark(String text) {
        return text != null && END_BEFORE_DARK.matcher(text).find();
    }

    static boolean atSunset(String text) {
        return text != null && AT_SUNSET.matcher(text).find();
    }

    /** 초안이 덧붙인 날짜별 일몰표는 예약 시각이 아니다. 실제 일몰은 방문 장소와 날짜로 검증한다. */
    static String withoutSolarEstimate(String text, String original) {
        if (text == null || original == null || !text.contains("일몰")) return text;
        if (!HOUR_MENTION.matcher(original).find()) {
            // 도착·출발 시각 등 다른 숫자가 섞인 요청에서도 원문에 없는 일몰 추정치만 걷어 낸다.
            text = SUNSET_CLOCK.matcher(text).replaceAll(m -> original.contains(m.group(2)) ? m.group() : m.group(1));
        }
        if (CLOCK.matcher(original).find() || HOUR_MENTION.matcher(original).find()
                || ISO_DATE.matcher(original).find() || MONTH_DAY.matcher(original).find()
                || ORDINAL_DAY.matcher(original).find() || DAY.matcher(original).find()) return text;
        String cleaned = SOLAR_ESTIMATE.matcher(text).replaceAll("");
        if ((endBeforeDark(cleaned) && endBeforeDark(original)) || (atSunset(cleaned) && atSunset(original))) return cleaned;
        return text;
    }

    static VisitScope visitScope(String text, LocalDate startDate, int dayCount) {
        return visitScope(text, startDate, dayCount, false);
    }

    static VisitScope visitScope(String text, LocalDate startDate, int dayCount, boolean timeOfVisit) {
        String value = Objects.toString(text, "");
        var count = COUNT.matcher(value);
        int minimum = 1;
        Integer maximum = null;
        boolean distinct = false;
        if (count.find()) {
            int requested = switch (count.group(2)) {
                case "한" -> 1;
                case "두" -> 2;
                case "세" -> 3;
                case "네" -> 4;
                default -> Integer.parseInt(count.group(2));
            };
            String modifier = Objects.toString(count.group(1), "");
            boolean upperOnly = "최대".equals(modifier) || "이하".equals(count.group(4));
            boolean exact = "딱".equals(modifier) || "정확히".equals(modifier) || requested == 0;
            minimum = upperOnly ? 0 : requested;
            maximum = upperOnly || exact ? requested : null;
            distinct = "곳".equals(count.group(3)) || "군데".equals(count.group(3));
        }
        var clocks = CLOCK.matcher(value).results().toList();
        Integer minute = clocks.isEmpty() ? null : clock(clocks.getFirst());
        boolean invalid = clocks.stream().anyMatch(c -> clock(c) == null) || clocks.size() > 2;
        String bound = clocks.isEmpty() ? "" : clockBound(value.substring(clocks.getFirst().end()));
        Integer earliest = minute;
        Integer latest = minute;
        Integer earliestEnd = null;
        Integer latestEnd = null;
        Set<Integer> choices = Set.of();
        if (!invalid && clocks.size() == 2) {
            String between = value.substring(clocks.getFirst().end(), clocks.getLast().start()).strip();
            String suffix = value.substring(clocks.getLast().end()).stripLeading();
            int second = clock(clocks.getLast());
            if (CHOICE.matcher(between).matches()) {
                choices = Set.copyOf(List.of(minute, second));
                earliest = Math.min(minute, second);
                latest = Math.max(minute, second);
            } else if (END_LABEL.matcher(between).find()
                    || (START_EVENT.matcher(between).find() || START_LABEL.matcher(value.substring(0, clocks.getFirst().start())).find())
                    && END_EVENT.matcher(suffix).find()) {
                String endBound = clockBound(suffix);
                if (lowerBound(bound)) latest = null;
                if (upperBound(bound)) earliest = null;
                if (!upperBound(endBound)) earliestEnd = second;
                if (!lowerBound(endBound)) latestEnd = second;
                invalid = earliest != null && latestEnd != null && earliest >= latestEnd;
            } else {
                invalid = minute > second || !(RANGE_CONNECTOR.matcher(between).matches()
                        || between.isEmpty() && suffix.startsWith("사이"));
                latest = second;
                boolean finish = END_EVENT.matcher(suffix).find();
                boolean entry = START_EVENT.matcher(suffix).find();
                if (finish || !entry && between.startsWith("부터")) latestEnd = second;
                if (finish && !entry && !between.startsWith("부터")) {
                    earliestEnd = earliest;
                    earliest = null;
                }
            }
            minute = null;
        } else if (minute != null) {
            if (lowerBound(bound)) latest = null;
            if (upperBound(bound)) earliest = null;
            if (END_LABEL.matcher(value.substring(0, clocks.getFirst().start())).find()
                    || END_EVENT.matcher(value.substring(clocks.getFirst().end())).find()) {
                earliestEnd = earliest;
                latestEnd = latest;
                earliest = latest = minute = null;
            }
        } else if (!invalid) {
            if (value.contains("午後")) bound = "오후";
            if (value.contains("午前")) bound = "오전";
            var period = PERIOD.matcher(value);
            if (period.find()) bound = period.group(1);
            if (timeOfVisit) {
                var scoped = ExplicitWishScope.periodTarget(value);
                if (scoped != null && scoped.period() != null) bound = scoped.period();
            }
            switch (bound) {
                case "오전", "아침" -> latest = ScheduleTuning.LOCAL_NOON - 1;
                case "오후" -> {
                    earliest = ScheduleTuning.LOCAL_NOON;
                    latest = 18 * 60 - 1;
                }
                case "점심" -> {
                    earliest = InvariantChecker.earliestMeal(ScheduleTuning.LUNCH_START);
                    latest = ScheduleTuning.LUNCH_END;
                }
                case "저녁" -> earliest = ScheduleTuning.DINNER_START;
            }
        }
        var days = wantedDays(value, startDate, dayCount);
        boolean anyDay = days.size() > 1 && DAY_CHOICE.matcher(value).find();
        if (anyDay && value.contains("하루만")) maximum = 1;
        return new VisitScope(days, DAILY.matcher(value).find(), minimum, maximum, distinct, minute, bound,
                earliest, latest, latestEnd, invalid, earliestEnd, choices, anyDay);
    }

    static VisitScope scopeOf(TripConditions.Want want, LocalDate start, int days, boolean visit) {
        var intent = want.intent();
        var scope = intent == null ? null : intent.scope();
        if (scope == null) return visitScope(want.text(), start, days, visit);
        if (scope.startChoices() != null || intent.origin() == TripConditions.Intent.Origin.EXPECTATION) return scope;
        // 구형 단일 시각은 두 번째 시각을 버렸다. 저장 일차와 횟수는 유지한다.
        if (scope.latestEnd() != null || scope.invalidTime() || !CLOCK.matcher(want.text()).find()) return scope;
        var time = visitScope(want.text(), start, days, visit);
        return new VisitScope(scope.days(), scope.daily(), scope.minimum(), scope.maximum(), scope.distinct(),
                time.minute(), time.timeQualifier(), time.earliest(), time.latest(), time.latestEnd(),
                time.invalidTime(), time.earliestEnd(), time.startChoices(), scope.anyDay());
    }

    static Set<Integer> wantedDays(String text, LocalDate startDate, int dayCount) {
        Set<Integer> out = new LinkedHashSet<>();
        DAY.matcher(text).results().mapToInt(m -> Integer.parseInt(m.group(1))).forEach(out::add);
        ORDINAL_DAY.matcher(text).results().map(m -> switch (m.group().replace(" ", "")) {
            case "첫날" -> 1;
            case "둘째날" -> 2;
            case "셋째날" -> 3;
            case "넷째날" -> 4;
            case "다섯째날" -> 5;
            case "여섯째날" -> 6;
            case "일곱째날" -> 7;
            default -> dayCount;
        }).forEach(out::add);
        var english = ENGLISH_DAY.matcher(text);
        if (english.find()) {
            String day = english.group(1).toLowerCase(Locale.ROOT);
            int ordinal = List.of("one", "two", "three", "four", "five", "six", "seven").indexOf(day);
            out.add(ordinal < 0 ? Integer.parseInt(day) : ordinal + 1);
        }
        var japanese = JAPANESE_DAY.matcher(text);
        if (japanese.find()) {
            String label = japanese.group(1);
            int kanji = "一二三四五六七八九十".indexOf(label);
            out.add(kanji < 0 ? Integer.parseInt(label) : kanji + 1);
        }
        if (startDate == null) return out;
        var iso = ISO_DATE.matcher(text);
        while (iso.find()) {
            try {
                out.add(Math.toIntExact(ChronoUnit.DAYS.between(startDate, LocalDate.parse(iso.group(1))) + 1));
            } catch (DateTimeException ignored) {
                out.add(0);
            }
        }
        var calendar = MONTH_DAY.matcher(text);
        while (calendar.find()) {
            try {
                String year = calendar.group(1);
                int month = Integer.parseInt(calendar.group(2));
                int visitYear = year != null ? Integer.parseInt(year)
                        : startDate.getYear() + (startDate.getMonthValue() == 12 && month == 1 ? 1 : 0);
                LocalDate date = LocalDate.of(visitYear, month, Integer.parseInt(calendar.group(3)));
                out.add(Math.toIntExact(ChronoUnit.DAYS.between(startDate, date) + 1));
            } catch (DateTimeException ignored) {
                out.add(0);
            }
        }
        return out;
    }

    private static final Pattern RANGE_CONNECTOR = Pattern.compile("(?:에\\s*)?(?:이후|에서|부터|[~～–—-])");
    private static final Pattern CHOICE = Pattern.compile("또는|아니면|혹은");
    private static final Pattern DAY_CHOICE = Pattern.compile("(?:날|일차)\\s*(?:또는|아니면|혹은)");
    private static final Pattern END_EVENT = Pattern.compile("종료|마치|마쳐|끝내|퇴장|나와(?:야|\\s*주[가-힣]*)|관람\\s*완료");
    private static final Pattern START_EVENT = Pattern.compile("입장|도착|시작|방문");
    private static final Pattern START_LABEL = eventLabel(START_EVENT);
    private static final Pattern END_LABEL = eventLabel(END_EVENT);

    private static Pattern eventLabel(Pattern event) {
        return Pattern.compile("(?:^|[\\s,，])(?:" + event + ")(?:\\s*시각|\\s*시간)?[은는이을]?\\s*[:：]?\\s*$");
    }

    // 종료 표지가 시각 앞에 오거나 뒤에 올 수 있다. 다른 장소를 목적어로 둔 문장은 연결하지 않는다.
    private static final Pattern EXIT_MODIFIER = Pattern.compile(
            "^(?:(?:단|그리고)[,，]?\\s*)?(?:(?:이곳|그곳|여기|거기)에서\\s*)?(?:늦어도\\s*)?"
                    + "(?:(?:" + END_EVENT + ")(?:은|는)?\\s*" + CLOCK + "(?:까지|이전|이후|부터)?"
                    + "|" + CLOCK + "\\s*(?:에는|에|까지는?|이전|이후|부터)?\\s*(?:관람을?\\s*)?(?:" + END_EVENT + "))");

    static String exitCondition(String text) {
        var match = EXIT_MODIFIER.matcher(text);
        if (!match.find()) return null;
        String rest = text.substring(match.end());
        if (rest.matches("(?s)^\\s*(?:하지|할\\s*필요|지\\s*않|안\\s*해도|도\\s*돼).*")) return null;
        return match.group() + rest.replaceFirst("(?s)^([가-힣]*).*", "$1");
    }

    private static boolean lowerBound(String bound) {
        return "이후".equals(bound) || "부터".equals(bound);
    }

    private static boolean upperBound(String bound) {
        return "이전".equals(bound) || "까지".equals(bound);
    }

    private static final Pattern CLOCK_BOUND = Pattern.compile("^\\s*(?:에\\s*)?(이후|이전|부터|까지)");

    private static String clockBound(String suffix) {
        var match = CLOCK_BOUND.matcher(suffix);
        return match.find() ? match.group(1) : "";
    }

    private static Integer clock(java.util.regex.MatchResult time) {
        if (time.group(1) == null) {
            int h = Integer.parseInt(time.group(4));
            int m = Integer.parseInt(time.group(5));
            return h < 24 && m < 60 ? 60 * h + m : null;
        }
        int h = Integer.parseInt(time.group(2));
        int m = time.group(3) == null ? 0 : Integer.parseInt(time.group(3));
        return h >= 1 && h <= 12 && m < 60 ? 60 * (h % 12 + ("오후".equals(time.group(1)) ? 12 : 0)) + m : null;
    }

    private static String withoutVisitScope(String text) {
        String result = Objects.toString(text, "");
        for (Pattern scope : List.of(DAY, ORDINAL_DAY, ISO_DATE, MONTH_DAY, DAILY, COUNT, CLOCK)) {
            result = scope.matcher(result).replaceAll(" ");
        }
        return result.strip();
    }

    static String scopedPlaceName(String text) {
        String name = withoutVisitScope(text);
        return name.equals(text) ? text : SCOPE_PARTICLE.matcher(withoutTimeWords(name)).replaceAll(" ")
                .strip().replaceAll("\\s+", " ");
    }

    private static String activityText(String text) {
        return SCOPE_PARTICLE.matcher(withoutTimeWords(withoutVisitScope(text))).replaceAll(" ").strip();
    }

    static boolean roleBasedCafe(String text) {
        return text != null && text.contains("카페") && (genericCafe(text) || QUALIFIED_CAFE.matcher(activityText(text)).matches());
    }

    /** 날짜·횟수·시각은 visitScope에서 검사한다. 상호나 메뉴가 붙은 요청은 일반 끼니로 바꾸지 않는다. */
    static String genericMeal(String text, String food) {
        if (text == null || !(text.contains("먹기") || text.contains("식사"))) return null;
        var match = GENERIC_MEAL.matcher(withoutVisitScope(text));
        if (!match.matches()) return null;
        String meal = match.group(1);
        return food == null || food.isBlank() || food.equals(text) || food.equals(meal) ? meal : null;
    }

    static String genericMeal(TripConditions.Want want) {
        return want.exactPlace() ? null : genericMeal(want.text(), want.food());
    }

    static boolean genericCafe(String text) {
        return text != null && text.contains("카페") && GENERIC_CAFE.contains(PlaceNames.exactKey(activityText(text)));
    }

    /** 쉬어 가는 역할에는 빵집과 디저트 매장도 들어오므로 카페 업종 근거를 함께 본다. */
    private static boolean cafeVisit(PlaceCandidate place, CandidatePolicy.Role role) {
        if (role != CandidatePolicy.Role.CAFE) return false;
        String category = place.category();
        String subtype = CandidateTraits.subTypeOf(place);
        return "CAFE".equals(PlaceCategoryConstants.majorCategory(category))
                || Set.of("cafe", "café", "tea room", "cafe_drink").contains(subtype);
    }

    private static boolean menuLabel(String key, String label) {
        return com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.menuLabel(key, label);
    }

    private static boolean cafeFits(String requested, PlaceCandidate place) {
        String target = requested.replaceFirst("\\s*(?:전망|뷰|조망)$", "").strip();
        if (!target.equals(requested) || target.matches("바다|해변|호수|강|산|숲|야경|오션")) {
            if (target.isBlank()) return false;
            String view = target.matches("바다|오션") ? "(?:바다|오션)" : Pattern.quote(target);
            Pattern sight = Pattern.compile(view + "(?:가|를|이|을)?(?:한눈에|멀리|바로|한눈으로)?(?:전망|뷰|조망|보이|보는|볼수있|내려다보|보여)");
            return Arrays.stream(Objects.toString(place.description(), "").split("[.!?。\\n]"))
                    .map(PlaceNames::exactKey)
                    .anyMatch(sentence -> sight.matcher(sentence).find()
                            && !sentence.matches(".*(?:없|않|아니|막혀|불가|안보|가려).*"));
        }
        String facts = PlaceNames.exactKey(String.join(" ",
                Objects.toString(place.displayName(), ""), Objects.toString(place.category(), ""),
                Objects.toString(place.description(), ""), place.tags() == null ? "" : String.join(" ", place.tags())));
        return Arrays.stream(requested.split("\\s+")).map(PlaceNames::exactKey)
                .filter(word -> !word.isEmpty()).allMatch(facts::contains);
    }

    private WantMatcher() {}

    static boolean matches(TripConditions.Want want, PlaceCandidate place) {
        return matches(want, place, Set.of());
    }

    enum Evidence { CONFIRMED, MISMATCH, UNKNOWN }

    /** 추천명·검색어·설명은 후보를 찾는 단서일 뿐 제공 근거로 사용하지 않는다. */
    static Evidence menuEvidence(String dish, PlaceCandidate place) {
        if (dish == null || dish.isBlank()) return Evidence.UNKNOWN;
        var role = CandidatePolicy.roleOf(place);
        if (role != CandidatePolicy.Role.MEAL && role != CandidatePolicy.Role.CAFE && role != CandidatePolicy.Role.BAR) {
            return Evidence.MISMATCH;
        }
        if (cuisineCategory(dish) != null && serves(dish, place)) return Evidence.CONFIRMED;
        if (place.attributes() != null) {
            boolean confirmed = false;
            for (var field : List.of("firstmenu", "treatmenu")) {
                switch (place.attributes().provision(field, dish)) {
                    case UNAVAILABLE, CONDITIONAL, CONFLICT -> { return Evidence.UNKNOWN; }
                    case AVAILABLE -> confirmed = true;
                    case UNKNOWN -> { }
                }
            }
            if (confirmed) return Evidence.CONFIRMED;
        }
        var visit = place.visit();
        String key = key(dish);
        if (key.isBlank()) return Evidence.UNKNOWN;
        if (visit != null && (visit.dishes().stream().map(WantMatcher::key).anyMatch(label -> menuLabel(key, label))
                || visit.serviceDishes().stream().anyMatch(d -> d.names().stream().anyMatch(n -> menuLabel(key, n))))) return Evidence.CONFIRMED;
        return Evidence.UNKNOWN;
    }

    static boolean confirmsMeal(String food, List<String> options, String period, PlaceCandidate place) {
        if (options == null || options.isEmpty()) {
            return menuEvidence(food, place) == Evidence.CONFIRMED && servesAt(food, List.of(), period, place);
        }
        return options.stream().anyMatch(option -> menuEvidence(option, place) == Evidence.CONFIRMED
                && servesAt(option, List.of(), period, place));
    }

    static Evidence evidence(TripConditions.Want want, PlaceCandidate place, Set<Long> selected) {
        var intent = want.intent();
        boolean identified = place.placeId() != null && want.placeIds().contains(place.placeId());
        if (want.exactPlace() && !identified) return want.placeIds().isEmpty() ? Evidence.UNKNOWN : Evidence.MISMATCH;
        if (!selected.isEmpty() && (place.placeId() == null || !selected.contains(place.placeId()))) return Evidence.MISMATCH;
        if (want.food() != null) {
            if (intent.action() == TripConditions.Intent.Action.EAT && !intent.alternatives().isEmpty()) {
                return intent.alternatives().stream().anyMatch(o -> menuEvidence(o, place) == Evidence.CONFIRMED)
                        ? Evidence.CONFIRMED : Evidence.UNKNOWN;
            }
            return menuEvidence(want.food(), place);
        }
        if (intent.action() == TripConditions.Intent.Action.VISIT && identified) return Evidence.CONFIRMED;
        if (roleBasedCafe(want.text())) return matchesLegacy(want, place, selected) ? Evidence.CONFIRMED : Evidence.MISMATCH;
        var role = CandidatePolicy.roleOf(place);
        if (intent.action() == TripConditions.Intent.Action.UNRESOLVED
                && menuEvidence(intent.target(), place) == Evidence.CONFIRMED) return Evidence.CONFIRMED;
        if (!role.isVisit()) return Evidence.MISMATCH;
        if (intent.action() == TripConditions.Intent.Action.UNRESOLVED && place.attributes() != null && place.attributes().confirmsExperience(intent.target())) {
            return Evidence.CONFIRMED;
        }
        if (intent.action() == TripConditions.Intent.Action.EXPERIENCE) {
            if (intent.venue() != null && !identified && !exactName(intent.venue(), place)) return Evidence.MISMATCH;
            return place.attributes() != null && place.attributes().confirmsExperience(intent.target()) ? Evidence.CONFIRMED : Evidence.UNKNOWN;
        }
        if (!intent.alternatives().isEmpty()) {
            return intent.alternatives().stream().anyMatch(name -> exactName(name, place))
                    ? Evidence.CONFIRMED : Evidence.MISMATCH;
        }
        if (intent.action() == TripConditions.Intent.Action.VISIT && exactName(intent.target(), place)) {
            return Evidence.CONFIRMED;
        }
        return Evidence.UNKNOWN;
    }

    private static boolean exactName(String name, PlaceCandidate place) {
        String target = key(name);
        return !target.isEmpty() && (target.equals(key(place.name())) || target.equals(key(place.nameKo())));
    }

    static boolean matches(TripConditions.Want want, PlaceCandidate place, Set<Long> selected) {
        return want.intent() == null ? matchesLegacy(want, place, selected)
                : evidence(want, place, selected) == Evidence.CONFIRMED;
    }

    private static boolean matchesLegacy(TripConditions.Want want, PlaceCandidate place, Set<Long> selected) {
        if (want.exactPlace() && (place.placeId() == null || !want.placeIds().contains(place.placeId()))) return false;
        CandidatePolicy.Role role = CandidatePolicy.roleOf(place);
        if (want.food() != null) {
            // 사용자가 고른 식당은 메뉴의 증거가 아니다. 한 방문에서 장소와 메뉴가 함께 맞아야 한다.
            if (!selected.isEmpty() && (place.placeId() == null || !selected.contains(place.placeId()))) return false;
            boolean eatery = role == CandidatePolicy.Role.MEAL || role == CandidatePolicy.Role.CAFE
                    || role == CandidatePolicy.Role.BAR;
            return eatery && serves(want.food(), want.foodAliases(),
                    want.exactPlace() || !selected.isEmpty() ? List.of() : want.satisfy(), place);
        }
        if (want.exactPlace()) return true;
        if (want.text() != null && want.text().contains("카페")) {
            String activity = activityText(want.text());
            if (GENERIC_CAFE.contains(PlaceNames.exactKey(activity))) return cafeVisit(place, role);
            var cafe = QUALIFIED_CAFE.matcher(activity);
            if (cafe.matches()) return cafeVisit(place, role) && cafeFits(cafe.group(1), place);
        }
        if (place.placeId() != null && want.placeIds().contains(place.placeId())) return true;
        if (matches(withoutVisitScope(want.text()), place)) return true;
        for (String s : want.satisfy() == null ? List.<String>of() : want.satisfy()) {
            if (matches(s, place)) return true;
        }
        // 현지어 이름은 모델이 추측한 표기라 일부만 맞으면 이름을 딴 근처 가게("清水寺前 湯豆腐")도 요구를 채운다.
        String bare = PlaceNames.bareKey(Objects.toString(place.name(), ""));
        return want.localNames().stream().map(PlaceNames::bareKey).anyMatch(l -> l.length() >= 2 && l.equals(bare));
    }

    /**
     * 바람 문장에서 시각을 뜻하는 낱말(야경·일출·산책)을 뗀 장소 이름. 대화의 장소 맞추기와 생성이 같은 이름으로 찾아야
     * "하코다테산 야경"이 이름에 '야경'이 든 다른 공원으로 가지 않는다. "성산일출봉 일출"의 뒤쪽 '일출'만 떼고 이름 속
     * '일출'은 남긴다.
     */
    public static String withoutTimeWords(String wantText) {
        return Arrays.stream(Objects.toString(wantText, "").trim().split("\\s+"))
                .filter(w -> !TIME_WORDS.contains(w)).collect(Collectors.joining(" "));
    }

    /** 요청한 곳 안의 장소(엑스포과학공원의 한빛탑)에 갔으면 그곳에 간 것이다. */
    static boolean partOf(TripConditions.Want want, PlaceFactsReader.PlaceFact fact) {
        if (want.exactPlace() || want.food() != null || fact == null || fact.partOf() == null || fact.partOf().isBlank()) return false;
        String parent = key(fact.partOf());
        return parent.length() >= 2 && (key(want.text()).contains(parent) || parent.contains(key(want.text())));
    }

    /**
     * 요청 장소가 후보의 이름과 일치하는지. 일출·야경 같은 시간 말은 떼고 본다. 해외 장소는 요청과 이름 규칙이
     * 한국어라 한국어 이름으로 본다.
     */
    static boolean matches(String wantText, PlaceCandidate place) {
        String cleaned = withoutTimeWords(wantText);
        for (String alias : PlaceNames.variants(cleaned)) {
            if (matchesName(alias, place)) return true;
        }
        return false;
    }

    private static boolean matchesName(String cleaned, PlaceCandidate place) {
        String want = key(cleaned);
        if (want.isEmpty()) return false;
        String name = key(BRACKETS.matcher(Objects.toString(place.displayName(), "")).replaceAll(""));
        if (CandidatePolicy.roleOf(place).isVisit()
                && DraftPlaceResolver.nameExtension(want, name, place.displayName())) return false;
        if (name.contains(want)) return true;
        if (LocalNameCheck.isGenericWord(name)) return false;
        if (want.length() >= 3 && want.contains(name) && name.length() >= 3) return true;
        if (DraftPlaceResolver.dropsInfix(name, want)) return true;
        // "고소동 벽화마을"과 "고소동 천사벽화마을"처럼 낱말이 모두 이름에 들어 있으면 같은 곳이다.
        List<String> words = Arrays.stream(cleaned.trim().split("\\s+")).map(WantMatcher::key)
                .filter(w -> w.length() >= 2).toList();
        if (words.size() >= 2 && words.stream().allMatch(name::contains)) return true;
        // 앞에 붙은 동네 이름은 장소 이름에 없을 수 있다("고소동 벽화마을"과 "여수천사벽화마을").
        List<String> named = words.stream().filter(w -> !LOCALITY.matcher(w).matches()).toList();
        return words.size() >= 2 && named.size() < words.size() && !named.isEmpty()
                && String.join("", named).length() >= 3 && named.stream().allMatch(name::contains);
    }

    /**
     * 메뉴로 확인되거나, 메뉴 정보가 없는 식당이 그 음식으로 이름난 곳(모델이 적은 식당)과 이름이 같으면 요청 음식을 낸다고
     * 본다. 메뉴가 있는데 그 음식이 없으면 이름이 같아도 아니다.
     *
     * @param aliases 같은 음식의 다른 표기. 해외 식당은 이름이 현지어이고 태그는 한국에서 부르는 이름이라 요청한 말과 다르다
     */
    static boolean serves(String food, List<String> aliases, List<String> named, PlaceCandidate c) {
        if (cuisineCategory(food) != null) return serves(food, c);
        if (serves(food, c)) return true;
        if (aliases != null && aliases.stream().map(WantMatcher::key)
                .anyMatch(a -> !DISH_CATEGORY.contains(a) && servesDish(a, c))) return true;
        if (named != null && c.visit() != null
                && named.stream().map(WantMatcher::key).filter(n -> n.codePointCount(0, n.length()) >= 2)
                .anyMatch(n -> c.visit().dishes().stream().map(WantMatcher::key).anyMatch(n::equals))) return true;
        if (named == null || c.attributes() != null && c.attributes().official() != null
                && !c.attributes().official().isEmpty()) return false;
        String bare = PlaceNames.bareKey(c.name());
        return named.stream().map(PlaceNames::bareKey).anyMatch(n -> n.length() >= 2
                && (bare.equals(n) || bare.startsWith(n) && bare.length() - n.length() <= BRANCH_SUFFIX_CHARS));
    }

    /**
     * 식당 이름·메뉴·음식 종류·공식 소개에 그 음식이 있는지. 일정에 붙은 이름표나 모델이 적은 식당 이름은 보지 않는다. 피순대를
     * 찾아 넣은 칸에 통닭집이 들어가도 이름표는 피순대다.
     */
    static String cuisineCategory(String food) {
        String text = Objects.toString(food, "").strip().toLowerCase(Locale.ROOT);
        String label = CUISINE_LABELS.get(text);
        if (label != null) return label + " restaurant";
        var suffix = CUISINE_SUFFIX.matcher(text);
        if (!suffix.find()) return null;
        String name = text.substring(0, suffix.start()).strip();
        label = CUISINE_LABELS.get(name);
        return label != null ? label + " restaurant"
                : CUISINE_NAME.matcher(name).matches() ? name + " restaurant" : null;
    }

    static boolean servesAt(String food, List<String> aliases, String mealPeriod, PlaceCandidate place) {
        return cuisineCategory(food) != null || place.visit() == null
                || place.visit().allowsDishAt(mealPeriod, food, aliases);
    }

    static boolean serves(String food, PlaceCandidate c) {
        String cuisine = cuisineCategory(food);
        if (cuisine != null) {
            return Arrays.stream(Objects.toString(c.category(), "").split(">"))
                    .map(String::strip).anyMatch(cuisine::equalsIgnoreCase);
        }
        String[] words = Objects.toString(food, "").trim().split("\\s+");
        // "모슬포 고등어회"처럼 앞에 붙은 지명은 식당 이름에 없어도 된다. 음식 이름은 마지막 낱말이다.
        return servesDish(key(food), c) || words.length > 1 && servesDish(key(words[words.length - 1]), c);
    }

    private static boolean servesDish(String dish, PlaceCandidate c) {
        if (dish.codePointCount(0, dish.length()) < 2) {
            return isSingleLetterDish(dish) && hasExactDishTag(c, dish);
        }
        if (GENERIC_DISH.contains(dish)) return false;
        List<String> texts = new java.util.ArrayList<>(List.of(Objects.toString(c.name(), ""),
                Objects.toString(c.nameKo(), ""), Objects.toString(c.cuisine(), "")));
        if (c.tags() != null) texts.addAll(c.tags());
        if (c.attributes() != null && c.attributes().official() != null) texts.addAll(c.attributes().official().values());
        if (c.visit() != null) texts.addAll(c.visit().dishes());
        return texts.stream().anyMatch(t -> PlaceNames.mentions(t, dish));
    }

    static boolean isSingleLetterDish(String key) {
        return key.codePointCount(0, key.length()) == 1 && Character.isLetter(key.codePointAt(0));
    }

    static boolean hasExactDishTag(PlaceCandidate candidate, String key) {
        return candidate.tags() != null && candidate.tags().stream()
                .anyMatch(tag -> key.equals(PlaceNames.exactKey(tag)));
    }

    private static String key(String s) {
        return PlaceNames.exactKey(s);
    }
}
