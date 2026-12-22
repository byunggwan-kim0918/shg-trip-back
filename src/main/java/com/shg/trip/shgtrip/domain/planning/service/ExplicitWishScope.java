package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.Intent;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 구조화 필드가 없는 요청에서 명시적인 방문 요구를 찾는다. 장소·메뉴의 동일성은 판단하지 않는다. */
public final class ExplicitWishScope {
    private static final Pattern INCLUDE = Pattern.compile(
            "^(.+?)(?:은|는|을|를)?\\s+(?:꼭|반드시)\\s+(?:넣어|포함해|방문해|추가해)\\s*(?:주세요|줘요|줘|주십시오)[.!]?$");
    private static final Pattern CONDITIONAL_INCLUDE = Pattern.compile(
            "가능하면|시간(?:이)?\\s*(?:되면|남으면)|아니면|또는|중\\s*하나");
    private static final Pattern NEXT = Pattern.compile("^(?:와|과|하고|,|및|그리고)\\s+");

    private static final String REQUIRED = "(?:꼭|반드시|무조건)";
    // 입장료·입장권 같은 명사와 구별하고, 동사 뒤의 부정·선택 표현은 방문과 함께 판정한다.
    private static final String ENTRY = "입장(?=하|해|할|합)";
    private static final String VISIT = "(?:방문|" + ENTRY + "|들르|들러|찾아가|가(?:야|고|요|자)|갈래)";
    private static final String SUBJECT = "(?<name>.{2,100}?)(?:에는|을|를|은|는|에|만)\\s*";
    private static final Pattern JAPANESE_VISIT = Pattern.compile(
            "^(?:(?:[一二三四五六七八九十]|[0-9]{1,2})日目(?:に|は)\\s*)?(?<name>[^。！？、]{2,65}?)"
                    + "(?:を|に(?:は)?)\\s*(?:必ず|絶対に)\\s*(?:訪(?:ね|れ)|行き|行っ|立ち寄り)(?:たい(?:です)?|ます|てください)。?$");
    private static final Pattern ENGLISH_VISIT = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:make sure (?:we|I|you)|(?:we|I|you) must) visit (?<name>[^.,!?]{2,80}?)"
                    + "(?: on day (?:[1-9]|one|two|three|four|five|six|seven))?$");
    private static final String MEAL_DAY = "(?:(?<day>첫\\s*날|둘째\\s*날|셋째\\s*날|넷째\\s*날|다섯째\\s*날|여섯째\\s*날|일곱째\\s*날|마지막\\s*날|내일"
            + "|[0-9]{1,2}\\s*일\\s*차|[0-9]{4}-[0-9]{2}-[0-9]{2}"
            + "|(?:[0-9]{4}\\s*년\\s*)?[0-9]{1,2}\\s*월\\s*[0-9]{1,2}\\s*일|매일)(?:에는|에도|에|은|는)?\\s+)?";
    private static final Pattern CONDITIONAL_PREFIX = Pattern.compile(
            "^(?:" + MEAL_DAY + "(?:아침|점심|저녁)(?:으로는|에는|으로|은|는|에)?\\s+)?"
                    + "(?:가능하면|가능하다면|시간(?:이)?\\s*(?:되면|남으면|있으면)|여유(?:가)?\\s*있으면|일정이\\s*맞으면)[,，]?\\s*");
    // 날짜·끼니·시각을 먼저 분리한다. 숫자와 조사는 장소명이나 메뉴의 일부가 아니다.
    private static final String PERIOD = "(?<period>아침|점심|저녁)(?:(?:으로는|에는|으로|은|는|에)\\s*|\\s+)";
    private static final String SINGLE_CLOCK = "(?:" + WantMatcher.CLOCK.pattern() + ")(?:에는|에)?(?:\\s*(?:이후|이전|부터|까지))?\\s*";
    private static final String CLOCK = SINGLE_CLOCK + "(?:(?:[~～–—-]\\s*)?" + SINGLE_CLOCK + ")?";
    private static final String WHEN = MEAL_DAY + "(?:" + PERIOD + ")?(?:" + CLOCK + ")?";
    private static final Pattern NAMED_VISIT = Pattern.compile(
            "^" + SUBJECT + WHEN + REQUIRED + "\\s*" + VISIT);
    // 조사 없는 이름은 시각을 먼저 분리한다. 앞선 활동 설명 전체를 장소로 만들지 않는다.
    private static final Pattern BARE_VISIT = Pattern.compile(
            "^" + WHEN + "(?<name>[^\\s,;.!?]{2,50}(?:\\s+[^\\s,;.!?]{1,24}){0,2})\\s+" + REQUIRED + "\\s*" + VISIT);
    private static final Pattern LEADING_REQUIRED_VISIT = Pattern.compile(
            REQUIRED + "\\s*" + SUBJECT + WHEN + VISIT);
    private static final String CONSUME = "(?:먹|맛보|맛봐|주문|시식|식사)";
    private static final String MEAL_VENUE_DISH = "(?<venue>(?:(?!에서\\s)[^,;.!?]){2,50}?)에서\\s+"
            + "(?<at>" + CLOCK + ")?(?<dish>(?:(?!(?:을|를|에서)\\s)[^,;.!?]){1,35}?)(?:을|를)\\s*(?:(?:꼭|반드시)\\s*)?";
    private static final Pattern NAMED_MEAL = Pattern.compile(
            "(?:^|\\s)" + MEAL_DAY + PERIOD + "(?:" + CLOCK + ")?" + MEAL_VENUE_DISH + CONSUME);
    private static final Pattern REQUIRED_DISH = Pattern.compile(
            "^" + WHEN + "(?:메뉴로\\s+)?(?<dish>[^,;.!?]{1,60}?)(?:을|를|은|는)\\s*" + REQUIRED + "\\s*" + CONSUME);
    private static final Pattern MENU_SELECTION = Pattern.compile(
            "^" + MEAL_DAY + "(?<dish>[^,;.!?]{1,60}?)(?:을|를)\\s*필수\\s*(?<period>아침|점심|저녁)?\\s*메뉴로\\s*(?:정|선택|지정)");
    private static final Pattern PERIOD_TARGET = Pattern.compile(
            "^" + MEAL_DAY + "(?:" + PERIOD + "(?:" + CLOCK + ")?|" + CLOCK + ")(?<target>[^,.!?;:/]{1,100})$");
    private static final Pattern NEGATIVE_ACTION = Pattern.compile(
            "(?:먹|맛보|주문|시식|방문|" + ENTRY + "|체험|참여|관람|포함|추가|넣)[^,;.!?]{0,12}(?:않|말아|마세요|싫|필요\\s*없|빼|제외)");
    private static final Pattern ACTIVITY_OBJECT = Pattern.compile(
            "^" + WHEN + "(?:(?<venue>[^,;.!?]{1,55}?)에서\\s*)?(?<activity>[^,;.!?]{1,60}?)\\s+"
                    + "(?:체험|관람|수강|참여)(?:을|를)\\s*(?<must>꼭|반드시|무조건)?\\s*하");
    private static final Pattern EXPERIENCE = Pattern.compile(
            "^" + WHEN + "(?:(?<venue>[^,;.!?]{1,55}?)에서\\s*)?(?<activity>[^,;.!?]{1,60}?)(?:을|를)\\s*"
                    + "(?<must>꼭|반드시|무조건)?\\s*(?:체험|참여|관람|수강|배우|해\\s*보|즐기)");
    private static final Pattern CHOICE = Pattern.compile("(?:에\\s*(?:가거나|들르거나|방문하거나)|이나|또는|아니면)\\s+");
    private static final Pattern JOINT_VISIT = Pattern.compile(
            "^" + WHEN + "(?<targets>.+?)(?:에|을|를|\\s+두\\s*(?:군데|곳))(?:\\s*모두)?\\s*(?<must>꼭|반드시)?\\s*(?:가고|갈래|방문[하할](?!거나)|들르(?!거나))");
    private static final Pattern RESTAURANT_NAME = Pattern.compile(".+(?:식당|레스토랑|음식점)(?:\\s*\\S*점)?$");
    private static final Set<String> MENU_NOUNS = Set.of("카레", "파스타", "피자", "수프", "비빔밥", "볶음밥", "죽", "떡볶이", "쌀국수");
    private static final String AT_LODGING = "(?:호텔|숙소|객실)(?:에서|의)?\\s*조식";
    private static final Pattern LODGING_BREAKFAST = Pattern.compile(
            "^" + AT_LODGING + "(?:으로|을|은)?(?:\\s*(?:해결|먹|이용|할|포함).*)?$");
    private static final Pattern BREAKFAST_CLAUSE = Pattern.compile(
            "(?:^|[\\s:])" + AT_LODGING + "(?:으로|을|은)?(?:\\s*(?:해결|먹|이용|할|포함)[가-힣]*)?(?=\\s*(?:$|[.,!?;/\\n]))");

    static boolean lodgingBreakfast(String text) {
        return text != null && BREAKFAST_CLAUSE.matcher(text.strip()).find();
    }

    private static final Pattern MEAL_ASSIGNMENT = Pattern.compile(
            "(?<![\\p{L}\\p{N}])" + MEAL_DAY + "(?<period>아침|점심|저녁)(?:으로는|에는|으로|은|는)\\s+"
                    + "(?<choice>[^.!?;,，；/\\r\\n]{1,65})(?=$|[.!?;,，；/\\r\\n])");
    private static final Pattern MEAL_CHOICE = Pattern.compile(
            "(?<dish>[\\p{L}][\\p{L}\\p{M}\\p{N}· -]{0,45}?)"
                    + "(?:(?:을|를)?\\s+(?:꼭\\s+|반드시\\s+)?(?<eat>먹고 싶어요|먹을래요|먹을 거예요|먹어야 해요)"
                    + "|(?:으로|로)\\s+(?<order>주세요|부탁해요))?$");
    private static final Pattern UNSPECIFIED_MEAL = Pattern.compile(
            "아무|상관|괜찮|가급적|가능하면|가능한\\s*한|다른\\s*종류|있으면|선호|추천|중에서|또는|아니면|말고|따로|제외"
                    + "|안\\s*먹|못\\s*먹|먹지|먹으면|않|정도|쯤|시에|시간|늦|만큼|현지 음식"
                    + "|분위기|전망\\s*좋은|좋은\\s*곳|숙소로|호텔로|룸서비스|외식|외출|복귀|돌아가|돌아오|자유\\s*시간|휴식|쉬고|산책|야경|쇼핑"
                    + "|싶어요|원해요|먹|에서(?:\\s|$)|자유|미정|알아서|간단히|가볍게|좋아요|가까운|예산|가격|비용|생략|건너뛰|스킵|출발|도착|피크닉|중심|위주|일단|아마");
    private static final Pattern STAY = Pattern.compile("([^,·;.!?\\n/]{1,65}?)\\s+([1-9][0-9]?)\\s*박(?=\\s|[,·;.!?\\n/]|$)");
    private static final Pattern DATED_ORDINAL = Pattern.compile(
            "^(첫\\s*날|둘째\\s*날|셋째\\s*날|마지막\\s*날|[0-9]{1,2}\\s*일차)인\\s+"
                    + "(?:[0-9]{4}년\\s*)?[0-9]{1,2}월\\s*[0-9]{1,2}일(?:에)?\\s+");
    private static final Pattern TRANSFER = Pattern.compile(
            "^(?:(?:첫\\s*날|둘째\\s*날|셋째\\s*날|마지막\\s*날|[0-9]{1,2}\\s*일차)"
                    + "(?:\\s*\\((?:[0-9-]+|(?:[0-9]{4}년\\s*)?[0-9]{1,2}월\\s*[0-9]{1,2}일)\\))?\\s*에?\\s*)?"
                    + "(?:(대중교통|철도|기차|열차|지하철)(?:으)?로\\s+)?"
                    + "([^,!?]{1,26}?)에서\\s+([^,!?]{1,26}?)(?:까지|으로|로)\\s+"
                    + "(?:(대중교통|철도|기차|열차|지하철)(?:으)?로\\s+)?이동");
    private static final Pattern TRANSFER_TO = Pattern.compile(
            "^(?:[0-9]{1,2}\\s*일차|둘째\\s*날|셋째\\s*날)\\s*에?\\s*"
                    + "(대중교통|철도|기차|열차|지하철)(?:으)?로\\s+([^,!?]{1,26}?)(?:까지|으로|로)\\s+이동");
    private static final Pattern FOOD_TOUR = Pattern.compile(
            "(?:^|[\\s,:])(?:음식|미식|맛집|먹방|디저트|카페)\\s*(?:투어|여행)"
                    + "(?=\\s*(?:[.!?,/]|$|(?:를|을)?\\s*(?:하고 싶어요|할래요|원해요)|(?:위주|중심)으로))");
    private static final Pattern TRAVEL_PACE = Pattern.compile(
            "^(?:혼자\\s+[^.]{1,28}에\\s*가요[.]\\s*)?(?:(?:느긋하게|여유롭게)\\s+먹고\\s+걷고\\s+싶어요|"
                    + "(?:부모님과\\s+함께\\s*)?오래\\s+걷지\\s+않는\\s+동선)[.]?$");
    // 보행 거리 선호와 출입·환승에 반드시 필요한 조건은 별개다. 다음 문장의 "필수"를 끌어오지 않는다.
    private static final String STEP_FREE = "(?:계단\\s*없(?:는|이)(?:\\s*(?:이동|경로|동선|길))?|승강기|엘리베이터"
            + "|휠체어\\s*(?:접근|이동|통행)(?:이\\s*가능한\\s*(?:길|곳|경로|동선))?)";
    private static final Pattern REQUIRED_ACCESS = Pattern.compile(
            STEP_FREE + "(?:은|는|이|가)?\\s*(?:(?:꼭|반드시)\\s*)?"
                    + "(?:필수(?:예요|입니다|고|인|야)?|필요(?:해요|합니다|한|하고|해)?|만)(?!\\s*(?:없|아니|아님|하지|한 건 아니))(?=$|[\\s.!?/])"
                    + "|(?:꼭|반드시)\\s*" + STEP_FREE + "\\s*(?:이동)?해야");

    static boolean requiresStepFreeAccess(String description) {
        return description != null && REQUIRED_ACCESS.matcher(description).find();
    }

    private static final Pattern AREA_PREFIX = Pattern.compile("^\\S+에서\\s+");

    private static final Pattern VENUE_MEAL = Pattern.compile(
            "^" + MEAL_DAY + "(?:" + CLOCK + ")?" + MEAL_VENUE_DISH + CONSUME);
    private static final Pattern JOINED = Pattern.compile("(?:와|과|하고|,)\\s+|\\s+(?:및|그리고)\\s+");
    private static final Set<String> GENERIC_VISITS = Set.of("공원", "박물관", "미술관", "시장", "쇼핑몰", "식당", "맛집", "명소");

    private static final Pattern OPTIONAL = Pattern.compile(
            "^(?:하지|할 필요|지 않아도|지 않|지 말|지 마|기 싫|도 되고|도 돼|싶지|싶진|싫|필요 없)");

    record NamedPlace(String name, String meal, String dish, String visitText) {
        NamedPlace(String name, String meal, String dish) {
            this(name, meal, dish, name);
        }
    }

    private ExplicitWishScope() {}

    record Visits(List<NamedPlace> places, List<String> lists) {}

    static List<NamedPlace> namedPlaces(String description) {
        return visits(description).places();
    }

    /** 한 절은 명시된 대상 또는 아직 분해할 목록 중 한 경로로만 보낸다. */
    static Visits visits(String description) {
        List<NamedPlace> places = new ArrayList<>();
        List<String> lists = new ArrayList<>();
        for (String clause : clauses(description)) {
            int before = places.size();
            var localized = JAPANESE_VISIT.matcher(clause);
            if (!localized.matches()) localized = ENGLISH_VISIT.matcher(clause);
            if (localized.matches()) {
                places.add(new NamedPlace(localized.group("name"), null, null, clause));
                continue;
            }
            var included = includedTarget(clause);
            if (included != null && included.kind() == TargetKind.RESTAURANT) {
                places.add(new NamedPlace(included.target(), included.period(), null, clause));
                continue;
            }
            var ordered = ORDER.matcher(clause);
            if (ordered.find()) {
                String prefix = clause.substring(0, ordered.start("before"));
                places.add(new NamedPlace(ordered.group("before"), null, null, prefix + ordered.group("before")));
                places.add(new NamedPlace(ordered.group("next"), null, null, clause));
                continue;
            }
            var meal = NAMED_MEAL.matcher(clause);
            boolean hasMeal = meal.find();
            String visitText = hasMeal ? clause.substring(0, meal.start()) : clause;
            var visit = NAMED_VISIT.matcher(visitText);
            boolean found = visit.find();
            if (!found) {
                visit = BARE_VISIT.matcher(visitText);
                found = visit.find();
            }
            String prefix = "";
            if (!found) {
                var when = LEADING_WHEN.matcher(visitText);
                if (when.find()) prefix = when.group();
                visit = LEADING_REQUIRED_VISIT.matcher(visitText.substring(prefix.length()));
                found = visit.lookingAt();
                if (found) visitText = visitText.substring(prefix.length());
            }
            if (found && (!CHOICE.matcher(visitText).find() || VisitTime.hasClockChoice(visitText)) && !JOINED.matcher(visit.group("name")).find()
                    && !OPTIONAL.matcher(visitText.substring(visit.end()).strip()).find()) {
                String requested = AREA_PREFIX.matcher((prefix + visit.group("name")).strip()).replaceFirst("");
                var target = periodTarget(requested);
                String name = target == null ? WantMatcher.scopedPlaceName(requested) : target.target();
                name = VISIT_MODIFIER.matcher(name).replaceFirst("");
                String tail = visitText.substring(visit.end());
                // 장소명은 검색에만 쓴다. 동작 뒤의 시간·체류 근거도 같은 방문에 귀속한다.
                boolean scoped = visit.pattern() == BARE_VISIT && visit.start("name") > 0
                        || visit.group("day") != null || visit.group("period") != null
                        || VisitTime.hasTime(visitText.substring(visit.end("name"))) || DURATION.matcher(tail).find();
                String evidence = scoped ? (prefix + visitText).strip() : requested;
                if (!name.isBlank() && !NEXT.matcher(name).find() && !WantMatcher.roleBasedCafe(name)
                        && WantMatcher.genericMeal(name, null) == null
                        && !GENERIC_VISITS.contains(name)) places.add(new NamedPlace(name, null, null, evidence));
            }
            if (hasMeal) {
                do {
                    if (specificDish(meal) && !OPTIONAL.matcher(clause.substring(meal.end()).strip()).find()) {
                        places.add(namedMeal(meal, meal.group("period")));
                    }
                } while (meal.find());
            } else {
                var venue = VENUE_MEAL.matcher(clause);
                if (venue.find() && specificDish(venue) && !GENERIC_VISITS.contains(venue.group("venue").strip())
                        && !OPTIONAL.matcher(clause.substring(venue.end()).strip()).find()) {
                    places.add(namedMeal(venue, null));
                }
            }
            if (places.size() != before || included != null && included.kind() != TargetKind.OTHER) continue;
            var list = INCLUDE.matcher(clause);
            if (list.matches() && !CONDITIONAL_INCLUDE.matcher(clause).find()) lists.add(list.group(1));
        }
        return new Visits(places.stream().distinct().toList(), List.copyOf(lists));
    }

    private static boolean specificDish(Matcher match) {
        String dish = match.group("dish").strip();
        return !dish.matches("아침|점심|저녁|식사") && !WantMatcher.CLOCK.matcher(dish).find();
    }

    private static NamedPlace namedMeal(Matcher match, String period) {
        String venue = match.group("venue").strip();
        String day = match.group("day");
        String prefix = match.group().substring(0, match.start("venue") - match.start());
        if (WantMatcher.CLOCK.matcher(prefix).find()) day = prefix.strip();
        if (match.group("at") != null) day = (day == null ? "" : day + " ") + match.group("at").strip();
        return new NamedPlace(venue, period, match.group("dish").strip(), day == null ? venue : day + " " + venue);
    }

    record RequiredDish(String text, String dish, String meal, List<String> options) {
        RequiredDish(String text, String dish, String meal) {
            this(text, dish, meal, List.of());
        }
    }

    private static final Pattern MENU_CHOICE = Pattern.compile(
            "^" + WHEN + "(?<options>[^;.!?]{2,80}?)\\s+중\\s*하나(?:는|를)?\\s*" + REQUIRED + "\\s*" + CONSUME);
    record Transfer(String from, String to, boolean rail, String text) {}

    static Transfer transfer(String text) {
        if (text == null) return null;
        String normalized = DATED_ORDINAL.matcher(text.strip()).replaceFirst("$1 ");
        var match = TRANSFER.matcher(normalized);
        if (!match.find()) {
            var arrival = TRANSFER_TO.matcher(text.strip());
            return arrival.find() && !OPTIONAL.matcher(text.strip().substring(arrival.end()).strip()).find()
                    ? new Transfer(null, arrival.group(2).strip(), !"대중교통".equals(arrival.group(1)), arrival.group()) : null;
        }
        if (OPTIONAL.matcher(normalized.substring(match.end()).strip()).find()) return null;
        String mode = match.group(1) == null ? match.group(4) : match.group(1);
        return mode == null ? null : new Transfer(match.group(2).strip(), match.group(3).strip(),
                !"대중교통".equals(mode), text.strip().substring(0, match.end() + text.strip().length() - normalized.length()));
    }

    private static final Pattern VARIETY = Pattern.compile(
            "(?:점심|저녁)(?:과|하고|이랑)\\s*(?:점심|저녁)(?:에는|을|은|는|에)?\\s*"
                    + "(?:가능한\\s*한|가급적|가능하면)\\s*(?:서로\\s*)?다른\\s*종류(?:로|를)\\s*먹");
    private static final Pattern VARIETY_ONLY = Pattern.compile(
            "(?:[0-9]+월\\s*[0-9]+일과\\s*[0-9]+일\\s+)?" + VARIETY.pattern()
                    + "(?:고\\s*싶(?:어요|다)|을래요|고,?\\s*(?:특히\\s*)?(?:두\\s*날\\s*)?"
                    + "(?:저녁|점심)\\s*메뉴도\\s*서로\\s*다르게\\s*고르기)[.!]?");

    static boolean mealVariety(String description, String text) {
        return text != null && VARIETY_ONLY.matcher(text.strip()).matches() && VARIETY.matcher(description).find();
    }

    private static final Pattern DISH_TOUR = Pattern.compile(
            "(?:^|[\\s,:])([\\p{L}\\p{M}]{2,18})\\s+투어(?:를)?\\s*(?:하고 싶|할래|하며|로 |중 |위주|원해)");

    /** 식사 다양화를 원한 여행과 특정 음식을 가게별로 비교하려는 여행을 구분한다. */
    static String comparisonDish(String text) {
        if (text == null) return null;
        var tour = DISH_TOUR.matcher(text);
        if (!tour.find()) return null;
        String dish = tour.group(1);
        if (Set.of("음식", "맛집", "미식", "먹방", "카페", "디저트").contains(dish)) return null;
        String rest = text.substring(tour.end());
        return rest.matches("(?s)^(?!지\\s*않|진\\s*않).{0,70}비교(?:하|할|해)(?!지\\s*않).*") ? dish : null;
    }

    static boolean foodTour(String text) {
        return text != null && (FOOD_TOUR.matcher(text).find() || comparisonDish(text) != null);
    }

    /** '가능하면, …'의 쉼표는 건너뛰되 뒤에 따로 확정한 끼니나 약속은 남긴다. */
    private static String afterConditional(String clause) {
        var prefix = CONDITIONAL_PREFIX.matcher(clause);
        if (!prefix.find()) return clause;
        var separator = CLAUSE_END.matcher(clause);
        return separator.find(prefix.end()) ? clause.substring(separator.end()).strip() : "";
    }

    private static final Pattern CLAUSE_END = Pattern.compile("[,，;；]|\\s+그리고\\s+");
    private static final Pattern EXAMPLE = Pattern.compile(
            "예를\\s*들(?:어|면)|예시(?:로|는|인|일|\\s*[:：])|(?:^|\\s)예\\s*[:：]|(?:은|는)?\\s*예시일\\s*뿐");
    private static final Pattern EXTRA = Pattern.compile(
            "(?:곳|데|장소|명소|활동|체험|코스)도\\s*(?:넣어|추가해)|도\\s*(?:들르려|들러|구경하|가\\s*보)"
                    + "|추천해|추천도|선호해|희망해");
    private static final Pattern INTRO_COMMA = Pattern.compile(
            "(예를\\s*들(?:어|면)|예시로|가능하면|가능하다면|시간(?:이)?\\s*(?:되면|남으면|있으면)|여유(?:가)?\\s*있으면)[,，]");
    private static final Pattern SECTIONS = Pattern.compile("[.!?;；,，\\n]| / |\\s+그리고\\s+");
    private static final Set<String> COMMON = Set.of("여행", "일정", "하루", "싶어요", "하고", "보고", "가는",
            "시간", "주변", "방문", "초등학생", "아이", "직접", "부모님", "가능한", "정도", "첫날", "마지막",
            "이후", "장소", "넣어줘", "주세요", "가기", "들러", "보기", "저녁", "아침", "점심");

    private static final Pattern PREFERENCE = Pattern.compile(
            "(?:가(?:\\s*보)?는|방문하는|들르는)\\s*(?:건|게|것은)\\s*어(?:때|떨)"
                    + "|가능하면|가능하다면|시간(?:이)?\\s*(?:있으면|되면|남으면)|여유(?:가)?\\s*있으면|있다면|있으면|열리면"
                    + "|(?:도|면)\\s*좋(?:아요|겠어요|을 것)|(?:도|면)\\s*괜찮|되도록|가급적");
    private static final Pattern DEFERRED_DECISION = Pattern.compile(
            "[?？]\\s*(?:(?:[\\p{L}]{1,12}(?:을|를)?\\s+){0,2}(?:보고|봐서|확인하고|따라)\\s+|나중에\\s+)"
                    + "(?:정할|결정할|고를)(?:래|게|거야|거예요)(?:요)?(?=[.!?。！？]|$)");
    private static final Pattern OBLIGATION = Pattern.compile("반드시|필수|무조건|예약|확정|꼭|해야|안\\s*되면");
    private static final Pattern TOPIC = Pattern.compile("[\\p{L}]{2,}");

    /** 모델이 장소명만 인용해도 선택·예시 표현은 같은 절에서 찾는다. 별도의 확정 발언이 우선한다. */
    public static String optionalClause(String description, String wish) {
        if (description == null || wish == null || (!PREFERENCE.matcher(description).find()
                && !EXTRA.matcher(description).find() && !EXAMPLE.matcher(description).find() && !conditional(description))) return null;
        String target = PlaceNames.exactKey(wish.replaceAll("해\\s*(?:보는|볼)", "체험"));
        if (target.length() < 2) return null;
        String found = null;
        for (String part : SECTIONS.split(INTRO_COMMA.matcher(description).replaceAll("$1 "))) {
            String clause = part.strip().replaceFirst("^원하는 여행:\\s*", "");
            String subject = PREFERENCE.matcher(clause).replaceAll(" ").replaceAll("해\\s*(?:보는|볼)", "체험");
            boolean match = PlaceNames.exactKey(subject).contains(target);
            var words = TOPIC.matcher(subject);
            while (!match && words.find()) {
                String word = words.group().replaceFirst("(?:에서|으로|에는|에도|은|는|을|를|에|도|이|가)$", "");
                match = word.length() >= 2 && !COMMON.contains(word) && target.contains(PlaceNames.exactKey(word));
            }
            if (!match) continue;
            if (conditional(clause)) {
                found = clause;
                continue;
            }
            if (OBLIGATION.matcher(clause).find() && !CONDITIONAL_PREFIX.matcher(clause).find()) return null;
            if (PREFERENCE.matcher(clause).find() || EXTRA.matcher(clause).find()) found = clause;
            else if (found == null && EXAMPLE.matcher(clause).find()) found = clause;
        }
        if (found != null) {
            // 선택 질문 바로 뒤에 이어진 결정 유보 조건까지만 같은 근거로 보존한다.
            int position = description.lastIndexOf(found);
            if (position >= 0) {
                int end = position + found.length();
                var decision = DEFERRED_DECISION.matcher(description).region(end, description.length());
                if (decision.lookingAt()) return description.substring(position, decision.end());
            }
        }
        return found;
    }

    public static boolean example(String clause) {
        return clause != null && EXAMPLE.matcher(clause).find();
    }

    public static boolean preference(String description, String wish) {
        String clause = optionalClause(description, wish);
        return clause != null && !example(clause);
    }

    private static final Pattern NEGATED = Pattern.compile(
            "말고|말아|않|아니|필요\\s*없|싫|잠깐|짧게|안\\s*(?:갈|가|돌아|들어|볼|보고|할)");
    private static final Pattern RETURN = Pattern.compile(
            "(?:오후|저녁\\s*전).{0,24}(?:돌아|복귀|들어가|들어갈|쉬고|쉬었다|휴식)"
                    + "|(?:숙소|호텔)에서\\s*쉬(?:고|었다).{0,8}저녁");
    private static final Pattern HOTEL = Pattern.compile(
            "(?:숙소|호텔)(?:에(?:서)?|로|으로|에서)?(?:\\s|$)(?!주변|근처|옆|인근)");
    private static final Pattern DINNER_OUT = Pattern.compile(
            "저녁.{0,18}(?:외식|외출|나가|나와|밖에서|식당|레스토랑)|(?:다시\\s*나가|외출).{0,12}저녁");
    private static final Pattern DINNER_IN = Pattern.compile(
            "저녁.{0,12}(?:(?:숙소|호텔|객실|방)에서|룸서비스|배달|포장)|(?:숙소|호텔|객실)에서.{0,6}저녁|석식\\s*포함");
    private static final Pattern DAY_END = Pattern.compile(
            "(?:저녁|외식|외출).{0,8}(?:생략|없이|안\\s*할|건너|하지\\s*않|안\\s*먹|안\\s*나가|나가지\\s*않)|(?:더|다시)\\s*(?:안\\s*나|나가지\\s*않)");
    private static final Pattern AFTERNOON_FREE = Pattern.compile(
            "오후.{0,14}(?:자유\\s*시간|일정\\s*없이|비워|비워줘|비울)");
    private static final Pattern DAYTIME_REST = Pattern.compile(
            "(?:낮|오후)(?:에|에는|은|는)?\\s*(?:숙소에서\\s*)?(?:쉬다가|푹\\s*쉬고|쉬고\\s*(?:저녁|밤)\\s*에)");
    enum Evening { NORMAL, REST, OUT, IN, END }

    static Evening evening(String text, LocalDate start, int days, int day, List<String> clauses) {
        boolean rest = afternoonReturn(clauses);
        if (text == null) return Evening.NORMAL;
        boolean out = false, in = false, end = false;
        for (String clause : text.split("[.!?;,，\\n]| / ")) {
            if (CONDITIONAL_PREFIX.matcher(clause.strip()).find()) continue;
            var scope = WantMatcher.visitScope(clause, start, days);
            if (!scope.days().isEmpty() && !scope.days().contains(day)) continue;
            if (DAY_END.matcher(clause).find() || rest && !NEGATED.matcher(clause).find()
                    && clause.matches(".*(?:일정|하루).{0,6}(?:끝|종료|마무리)(?!.*(?:말고|않)).*")) {
                end = true;
            } else if (!NEGATED.matcher(clause).find()) {
                out |= DINNER_OUT.matcher(clause).find();
                in |= DINNER_IN.matcher(clause).find();
            }
        }
        if (out) return Evening.OUT;
        if (in) return Evening.IN;
        if (end) return Evening.END;
        return rest ? Evening.REST : Evening.NORMAL;
    }

    static boolean daytimeRest(List<String> clauses) {
        return clauses.stream().anyMatch(s -> DAYTIME_REST.matcher(s).find());
    }

    static boolean freeAfternoon(List<String> clauses) {
        return clauses.stream().anyMatch(s -> AFTERNOON_FREE.matcher(s).find());
    }
    private static final Pattern PARK = Pattern.compile("놀이\\s*(?:공원|동산)|테마\\s*파크|유원지");
    private static final Pattern ALL_DAY = Pattern.compile("하루\\s*(?:종일|전체|내내)|온종일|종일");
    private static final Pattern DEEP = Pattern.compile("깊(?:게|이)|오래|찬찬히|꼼꼼히|충분히|차근차근");
    private static final Pattern DURATION = Pattern.compile(
            "(?<![0-9:])(?:(최소|적어도|최대|정확히|딱)\\s*)?([1-9][0-9]{0,2}|한|두|세|네)\\s*(시간|분)"
                    + "(?:\\s*([0-5]?[0-9])\\s*분)?(?!\\s*(?:미만|전|후|거리|대기|이동|걸리|소요|[0-9]))");

    private record Stay(Integer minimum, Integer maximum, Integer preferred) {}

    private static Stay duration(String text, boolean explicit) {
        text = WantMatcher.CLOCK.matcher(text).replaceAll(" ");
        var m = DURATION.matcher(text);
        Integer preferred = null;
        Integer minimum = null;
        Integer maximum = null;
        while (m.find()) {
            if (TRAVEL_OR_CLOCK.matcher(text.substring(0, m.start())).find()) continue;
            String suffix = text.substring(m.end()).stripLeading();
            boolean upper = "최대".equals(m.group(1)) || suffix.startsWith("이내") || suffix.startsWith("이하");
            boolean exact = "정확히".equals(m.group(1)) || "딱".equals(m.group(1));
            boolean approximate = suffix.startsWith("정도") || suffix.startsWith("가량");
            if (explicit && m.group(1) == null && !upper && !approximate
                    && !suffix.matches("(?s)^(?:이상|간|동안|체류|관람|머물).*")) continue;
            int number = switch (m.group(2)) {
                case "한" -> 1;
                case "두" -> 2;
                case "세" -> 3;
                case "네" -> 4;
                default -> Integer.parseInt(m.group(2));
            };
            int minutes = "시간".equals(m.group(3))
                    ? number * 60 + (m.group(4) == null ? 0 : Integer.parseInt(m.group(4))) : number;
            if (approximate && m.group(1) == null && !upper) {
                preferred = minutes;
                continue;
            }
            if (upper || exact) maximum = maximum == null ? minutes : Math.min(maximum, minutes);
            if (!upper) minimum = minimum == null ? minutes : Math.max(minimum, minutes);
        }
        return new Stay(minimum, maximum, preferred);
    }

    private static final Pattern TRAVEL_OR_CLOCK = Pattern.compile(
            "(?:이동|걸어서|도보|대기|운전|환승|[0-9]\\s*시)\\s*$");

    static List<String> visitClauses(String description, LocalDate start, int days, int day) {
        if (description == null) return List.of();
        List<String> result = new ArrayList<>();
        for (String clause : description.split("[.!?;,，\\n]| / ")) {
            if (NEGATED.matcher(clause).find() || CONDITIONAL_PREFIX.matcher(clause.strip()).find()) continue;
            var scope = WantMatcher.visitScope(clause, start, days);
            if (scope.days().isEmpty() || scope.days().contains(day)) result.add(clause);
        }
        return result;
    }

    private static final Pattern MINIMIZE_MOVES = Pattern.compile(
            "연박|(?:한|같은)\\s*숙소|짐(?:이|을|\\s*이동)|숙소.{0,12}(?:옮기|바꾸|변경).{0,8}(?:싫|피하|최소|줄이|않)");

    static boolean avoidHotelChange(String description) {
        return description != null && MINIMIZE_MOVES.matcher(description).find()
                && !description.matches("(?s).*(?:연박.{0,6}(?:싫|말고|않)|매일.{0,6}다른\\s*숙소).*");
    }

    private static final Pattern LATE_RETURN = Pattern.compile("늦은\\s*오후|오후\\s*늦게");

    static boolean lateReturn(List<String> clauses) {
        return !freeAfternoon(clauses) && clauses.stream().anyMatch(s -> HOTEL.matcher(s).find()
                && RETURN.matcher(s).find() && LATE_RETURN.matcher(s).find());
    }

    static boolean afternoonReturn(List<String> clauses) {
        return clauses.stream().anyMatch(s -> HOTEL.matcher(s).find() && RETURN.matcher(s).find());
    }

    /** 체류 의도는 해당 방문에만 적용한다. 시설의 실제 개방 시간은 배치 시 다시 검사한다. */
    static Integer stayMinutes(List<String> clauses, DayBuilder.Stop stop) {
        if (stop.meal() || stop.reservation() != null || stop.evening() || stop.sunrise()
                || !CandidatePolicy.roleOf(stop.place()).isVisit()) return null;
        var place = stop.place();
        boolean park = CandidateTraits.isThemePark(place);
        boolean museum = DayBuilder.isMuseum(place);
        String name = PlaceNames.exactKey(place.displayName());
        String category = java.util.Objects.toString(place.category(), "").toLowerCase(java.util.Locale.ROOT);
        for (String clause : clauses) {
            boolean named = name.length() >= 2 && PlaceNames.exactKey(clause).contains(name);
            boolean art = clause.contains("미술") || clause.contains("갤러리");
            boolean gallery = name.contains("미술") || name.contains("갤러리") || category.contains("gallery")
                    || category.contains("art museum");
            boolean matching = named || park && PARK.matcher(clause).find()
                    || museum && (art ? gallery : clause.contains("박물관"));
            if (!matching) continue;
            Integer minutes = duration(clause, false).minimum();
            if (minutes != null && minutes >= 30 && minutes <= ScheduleTuning.THEME_PARK_MAX_MINUTES) return minutes;
            if (park && ALL_DAY.matcher(clause).find()) {
                return Math.max(ScheduleTuning.FULL_PARK_MINUTES, DayTiming.resolveVisitMinutes(place));
            }
            if (museum && DEEP.matcher(clause).find()) {
                return Math.max(ScheduleTuning.DEEP_VISIT_MINUTES, DayTiming.resolveVisitMinutes(place));
            }
        }
        return null;
    }

    static boolean paceOnly(String text) {
        return text != null && TRAVEL_PACE.matcher(text.strip()).matches();
    }

    /** 시각은 대상의 종류와 독립적이다. 근거가 없는 대상은 방문·활동 원문으로 남겨 별도 대조한다. */
    enum TargetKind { DISH, RESTAURANT, OTHER }

    record PeriodTarget(String period, String target) {
        TargetKind kind() {
            if (RESTAURANT_NAME.matcher(target).matches()) return TargetKind.RESTAURANT;
            return menuTerm(target) ? TargetKind.DISH : TargetKind.OTHER;
        }
    }

    static PeriodTarget periodTarget(String subject) {
        if (subject == null) return null;
        var scoped = PERIOD_TARGET.matcher(subject.strip());
        return scoped.matches() ? new PeriodTarget(scoped.group("period"), scoped.group("target").strip()) : null;
    }

    private static boolean menuTerm(String target) {
        if (UNSPECIFIED_MEAL.matcher(target).find() || LODGING_BREAKFAST.matcher(target).matches()
                || joinedNames(target).size() != 1) return false;
        // 식당 분류용 부분 일치는 '음식명 + 시설명'까지 음식으로 만든다.
        return PlaceCategoryConstants.isDishTerm(target) || WantMatcher.cuisineCategory(target) != null
                || MENU_NOUNS.contains(target.substring(target.lastIndexOf(' ') + 1));
    }

    private static PeriodTarget includedTarget(String clause) {
        var include = INCLUDE.matcher(clause);
        if (!include.matches() || clause.contains("방문해") || CONDITIONAL_INCLUDE.matcher(clause).find()
                || EXAMPLE.matcher(clause).find()) return null;
        return periodTarget(include.group(1));
    }

    /** 식사 시간에 포함하라는 요청만 있고 식당 방문과 음식 주문 중 어느 쪽인지 알 수 없는 경우. */
    public static boolean unresolvedInclusion(String raw, String name) {
        for (String clause : clauses(raw)) {
            var target = includedTarget(clause);
            if (target != null && target.kind() == TargetKind.OTHER
                    && PlaceNames.exactKey(target.target()).equals(PlaceNames.exactKey(name))) return true;
        }
        return false;
    }

    /** 필수 방문으로 확인한 이름의 시간대만 복원한다. 다른 장소와 대화 전체는 저장하지 않는다. */
    public static String requiredVisitText(String raw, String name) {
        if (raw == null || name == null) return null;
        String key = PlaceNames.exactKey(name);
        List<String> matches = new ArrayList<>();
        for (String clause : clauses(raw)) {
            var included = includedTarget(clause);
            if (included != null && included.kind() != TargetKind.DISH
                    && (key.equals(PlaceNames.exactKey(included.target()))
                    || key.equals(PlaceNames.exactKey(clause)))) matches.add(clause);
        }
        for (NamedPlace place : namedPlaces(raw)) {
            for (String clause : clauses(raw)) {
                String placeKey = PlaceNames.exactKey(place.name());
                // 실제 상호가 '도'로 끝날 수 있다. 이미 식별한 이름과 일치할 때만 보조사로 본다.
                if ((key.equals(PlaceNames.exactKey(clause)) || key.equals(placeKey) || (key + "도").equals(placeKey)
                        || key.equals(PlaceNames.exactKey(place.dish()))) && namedPlaces(clause).contains(place)) {
                    matches.add(clause);
                }
            }
        }
        for (Experience activity : experiences(raw)) {
            if (key.equals(PlaceNames.exactKey(activity.target())) || key.equals(PlaceNames.exactKey(activity.venue()))
                    || key.equals(PlaceNames.exactKey(activity.target() + " 체험"))
                    || activity.alternatives().stream().anyMatch(s -> key.equals(PlaceNames.exactKey(s)))
                    || key.equals(PlaceNames.exactKey(activity.text()))) matches.add(activity.text());
        }
        return matches.isEmpty() ? null : String.join(" / ", matches.stream().distinct().toList());
    }

    // 'A 그리고 B를 꼭 …'는 한 목록이다. 앞 문장이 끝난 경우에만 이어지는 요청을 분리한다.
    private static final Pattern CONDITIONAL_CLAUSE = Pattern.compile(
            "(?:^|\\s)(?:[가-힣]*(?:다면|으면|되면|오면|하면)|[가-힣]+(?:이|가)\\s+[가-힣]+면|[가-힣]+\\s+때(?:에)?만)(?=\\s|[,，;；]|$)");
    public static boolean conditional(String text) {
        return text != null && CONDITIONAL_CLAUSE.matcher(text).find();
    }

    private static final Pattern REQUEST_END = Pattern.compile(
            "[.!?\\n]| / |(?<=먹고|제외하고|취소하고|방문하고|들르고)\\s+(?=[^/,.!?]{1,70}?(?:꼭|반드시|무조건))|(?<=주세요|줘요|줘|주십시오|싶어요|할게요)\\s*(?:[,，;；]\\s*(?:그리고\\s+)?|그리고\\s+)");
    private static final Pattern RETRACTED = Pattern.compile(
            "(?:해야|가야|먹어야)\\s*하는\\s*(?:건|것은)\\s*아니|(?:싶었|했)지만\\s*(?:취소|철회)");
    private static final Pattern CONCESSION = Pattern.compile("^[^,;.!?]{1,24}?(?:이|가|을|를)\\s+[가-힣]{1,12}(?:어도|아도|여도|려도|더라도)\\s+");
    private static final Pattern FIELD_LABEL = Pattern.compile("^[^:：\\d]{1,24}[:：]");

    private static final Pattern VISIT_MODIFIER = Pattern.compile(
            "^(?:퇴장|입장|방문|도착|관람을?\\s*(?:마쳐|끝내))(?:해야\\s*(?:하는|할)|할)\\s+");
    private static final Pattern CONTINUED_VISIT = Pattern.compile(
            "^(?:(?:단|그리고)\\s*[,，]?\\s*)?(?:(?:이곳|그곳|여기|거기)(?:에서|은|는)?\\s*|"
                    + "(?:입장|퇴장|관람|체류|종료)(?:은|는|을|를|\\s*시간)|"
                    + "(?:늦어도\\s*)?" + SINGLE_CLOCK + "(?:는\\s*)?(?:퇴장|나와|나오|관람|마치|끝내))");

    private static List<String> clauses(String description) {
        if (description == null) return List.of();
        List<String> clauses = new ArrayList<>();
        boolean followsVisit = false;
        for (String part : REQUEST_END.split(description)) {
            boolean adjacent = followsVisit;
            followsVisit = false;
            String clause = part.strip().replaceFirst("^원하는 여행:\\s*", "");
            if (FIELD_LABEL.matcher(clause).find() || EXAMPLE.matcher(clause).find()) continue;
            if (RETRACTED.matcher(clause).find()) continue;
            clause = CONCESSION.matcher(afterConditional(clause)).replaceFirst("");
            if (clause.isEmpty() || conditional(clause)
                    || NEGATIVE_ACTION.matcher(clause).find()) continue;
            if (adjacent && CONTINUED_VISIT.matcher(clause).find()
                    && !clause.matches(".*(?:하지\\s*않|할\\s*필요\\s*없|지\\s*마).*")
                    && (WantMatcher.CLOCK.matcher(clause).find() || DURATION.matcher(clause).find())
                    && !MANDATORY.matcher(clause).find()) {
                clauses.set(clauses.size() - 1, clauses.getLast() + ". " + clause);
                followsVisit = true;
            } else {
                clauses.add(clause);
                followsVisit = NAMED_VISIT.matcher(clause).find() || BARE_VISIT.matcher(clause).find()
                        || LEADING_REQUIRED_VISIT.matcher(clause).find();
            }
        }
        return clauses;
    }

    public static boolean sameFixedVisit(String required, String note, LocalDate start, int days) {
        if (required == null || start == null || days < 1) return false;
        var known = WantMatcher.visitScope(required, start, days, true);
        if (known.invalidTime() || known.minute() == null || known.days().size() != 1) return false;
        return known.equals(WantMatcher.visitScope(note, start, days, true))
                && duration(required, true).equals(duration(note, true));
    }

    public static boolean needsTimeClarification(String raw) {
        if (raw == null) return false;
        return namedPlaces(raw).stream().anyMatch(place -> {
            var time = VisitTime.parse(place.visitText(), true);
            var stay = duration(place.visitText(), true);
            return time.invalid() || stay.minimum() != null && (stay.maximum() != null && stay.minimum() > stay.maximum()
                    || time.earliest() != null && time.latestEnd() != null
                    && time.earliest() + stay.minimum() > time.latestEnd());
        });
    }

    public static String requiredText(String raw, String name) {
        String meal = requiredMealText(raw, name);
        return meal != null ? meal : requiredVisitText(raw, name);
    }

    /** 상담의 필드 분류보다 사용자가 말한 동사와 목적어를 우선한다. 장소와 메뉴의 구별이 불명확하면 확인을 유지한다. */
    public static boolean actionInsteadOfPlace(String raw, String name) {
        if (raw == null || name == null) return false;
        String key = PlaceNames.exactKey(name);
        if (requiredDishes(raw).stream().anyMatch(d -> includedTarget(d.text()) == null
                && (key.equals(PlaceNames.exactKey(d.dish())) || d.options().stream().map(PlaceNames::exactKey).anyMatch(key::equals)))) return true;
        if (namedPlaces(raw).stream().anyMatch(p -> p.dish() != null && key.equals(PlaceNames.exactKey(p.dish()))
                && !key.equals(PlaceNames.exactKey(p.name())))) return true;
        for (var e : experiences(raw)) {
            if (e.alternatives().stream().anyMatch(s -> key.equals(PlaceNames.exactKey(s)))) return true;
            if (!key.equals(PlaceNames.exactKey(e.venue())) && (key.equals(PlaceNames.exactKey(e.target()))
                    || key.equals(PlaceNames.exactKey(e.target() + " 체험")))) return true;
        }
        return false;
    }

    /** 현재 대상의 근거 외에 다른 문장이 섞인 경우에만 원문을 해당 절로 제한한다. */
    public static String scopedEvidence(String raw, String name) {
        String scope = requiredText(raw, name);
        if (scope == null) return optionalClause(raw, name);
        return PlaceNames.exactKey(scope).equals(PlaceNames.exactKey(raw)) ? raw : scope;
    }

    private static final Pattern LEADING_DAY = Pattern.compile("^" + MEAL_DAY + "(?=\\S)");
    private static final Pattern LEADING_WHEN = Pattern.compile("^" + WHEN + "(?=\\S)");
    private static final Pattern REPLACE_TIME = Pattern.compile(
            "^(?:그때|거기|그곳|그거|그\\s*일정)?\\s*(?:을|를|은|는)?\\s*" + WHEN
                    + "(?:으로|로)?\\s*(?:만\\s*)?(?:바꿔|바꿀|변경|옮겨|수정).*");
    private static final Pattern CHANGE_DAY = Pattern.compile("(?<=날|일차)(?:으로|로)(?=\\s*(?:변경|옮겨|바꿔|수정))");
    private static final Pattern EXIT_UPDATE = Pattern.compile(
            "(?:늦어도\\s*)?" + SINGLE_CLOCK + "(?:는\\s*)?(?:퇴장(?:해|해야|하자|할|합니다)?|나와|나오|관람을?\\s*(?:마쳐|끝내))"
                    + "\\s*(?:주세요|줘요?|야\\s*해요|게요|합니다)?[.!]?");
    private static final Pattern STRONG_CHANGE = Pattern.compile("(?:대신|말고|바꿔|변경|옮겨|수정|취소|빼고)");
    private static final Pattern ORDER = Pattern.compile("^" + WHEN
            + "(?<before>[^,;.!?]{1,45}?)(?:에|을|를)\\s*(?:방문한|들른|다녀온|간)\\s*(?:뒤|다음|후)에?\\s+"
            + "(?<next>[^,;.!?]{1,45}?)(?:을|를)\\s*(?:꼭|반드시)\\s*(?:방문|들르|찾아가)");

    private static final Pattern REMOVAL_SCOPE = Pattern.compile(
            "(?:첫날|둘째날|셋째날|넷째날|다섯째날|여섯째날|일곱째날|마지막날|[0-9]{1,2}일차)?"
                    + "(?:(?:아침|점심|저녁)(?:에|에는)?)?(?:(?:오전|오후)?(?:[0-9]{4}|[0-9]{1,2}시(?:[0-9]{1,2}분)?)에?)?");

    public static String removalSubject(String object, String name) {
        int at = object.indexOf(name);
        if (at < 0 || !REMOVAL_SCOPE.matcher(object.substring(0, at)).matches()) return null;
        String rest = object.substring(at + name.length());
        return REMOVAL_SCOPE.matcher(rest).replaceFirst("");
    }

    /** 장소명은 그대로 두고 명시적으로 지정한 일차·끼니·시각에 해당하는 근거만 철회한다. */
    public static String afterRemoval(String known, String correction) {
        if (known == null || correction == null) return null;
        var when = LEADING_WHEN.matcher(correction.strip());
        var dates = WantMatcher.wantedDays(correction, null, -1);
        if (!when.find() || when.end() == 0 && dates.isEmpty()) return null;
        var requested = WantMatcher.visitScope(when.group(), null, 0);
        List<String> kept = new ArrayList<>();
        for (String clause : known.split(" / ")) {
            var previous = LEADING_WHEN.matcher(clause);
            if (!previous.find()) {
                kept.add(clause);
                continue;
            }
            boolean day = dates.isEmpty() ? when.group("day") == null || sameDay(when.group("day"), previous.group("day"))
                    : dates.equals(WantMatcher.wantedDays(clause, null, -1));
            boolean meal = when.group("period") == null || when.group("period").equals(previous.group("period"));
            boolean time = requested.minute() == null || requested.minute().equals(
                    WantMatcher.visitScope(previous.group(), null, 0).minute());
            if (!day || !meal || !time) kept.add(clause);
        }
        return kept.isEmpty() ? null : String.join(" / ", kept);
    }

    private static boolean sameDay(String a, String b) {
        if (PlaceNames.exactKey(a).equals(PlaceNames.exactKey(b))) return true;
        var days = WantMatcher.wantedDays(a, null, -1);
        return !days.isEmpty() && days.equals(WantMatcher.wantedDays(java.util.Objects.toString(b, ""), null, -1));
    }

    /** 대상이 생략된 답은 단일 방문의 시각·일차 자체를 수정하는 문장만 허용한다. */
    private static final Pattern CHANGE_FIELD = Pattern.compile(
            "^(?:의|은|는|을|를)?\\s*(?:(?:방문|입장|시작|도착)(?:\\s*(?:시각|시간))?|시각|시간|날짜|일차)?(?:만|은|는|을|를)?\\s*");

    private static final Pattern REPLACE_CLOCK = Pattern.compile(
            "^" + SINGLE_CLOCK + "(?:말고|대신|아니라)\\s*(?<newClock>" + WantMatcher.CLOCK.pattern()
                    + ")(?:에|로|으로)?\\s*(?:입장|방문|도착|변경|수정|바꿔).*");

    public static String visitCorrection(String text, String name) {
        if (!text.startsWith(name)) return null;
        String update = CHANGE_FIELD.matcher(text.substring(name.length())).replaceFirst("");
        var swap = REPLACE_CLOCK.matcher(update);
        if (swap.matches()) return swap.group("newClock") + "로 변경";
        return visitFollowUp(update) ? update : null;
    }

    private static String correctionFields(String answer) {
        String value = VisitTime.normalize(answer.strip()).replaceFirst("^(?:거기|그곳)(?:은|는|에)?\\s*", "");
        return CHANGE_FIELD.matcher(value).replaceFirst("");
    }

    public static boolean visitFollowUp(String answer) {
        String text = correctionFields(answer);
        if (EXIT_UPDATE.matcher(text).matches()) return true;
        if (REPLACE_CLOCK.matcher(text).matches()) return true;
        var change = REPLACE_TIME.matcher(CHANGE_DAY.matcher(text).replaceAll(" "));
        return change.matches() && (change.group("day") != null || change.group("period") != null
                || WantMatcher.CLOCK.matcher(text).find());
    }

    /** 같은 사용자가 같은 항목을 갱신할 때만 사용한다. 삭제 이벤트를 넘어서 이전 요구를 찾지 않는다. */
    public static String mergeScope(String known, String current, String name) {
        if (current == null || current.equals(known)) return known;
        if (PlaceNames.exactKey(current).equals(PlaceNames.exactKey(name))) return known;
        if (EXIT_UPDATE.matcher(current.strip()).matches()) {
            if (known.contains(" / ")) return known;
            // 같은 시각을 중복해서 붙이거나 새 퇴장 시각으로 입장 시각을 덮어쓰지 않는다.
            var earlier = EXIT_UPDATE.matcher(known);
            if (earlier.find() && earlier.end() == known.length()) {
                known = known.substring(0, earlier.start()).strip();
            }
            return known + " " + current.strip();
        }
        String correction = java.util.Arrays.stream(CLAUSE_END.split(current)).map(String::strip)
                .filter(part -> REPLACE_TIME.matcher(part).matches()).findFirst().orElse(current.strip());
        correction = correctionFields(correction);
        var swap = REPLACE_CLOCK.matcher(correction);
        if (swap.matches()) correction = swap.group("newClock") + "로 변경";
        var change = REPLACE_TIME.matcher(CHANGE_DAY.matcher(correction).replaceAll(" "));
        if (change.matches()) {
            if (known.contains(" / ")) return known;
            var clock = WantMatcher.CLOCK.matcher(correction);
            String period = change.group("period");
            String day = change.group("day");
            String updated = known;
            var existing = LEADING_DAY.matcher(known);
            if (day != null && existing.find()) updated = day + " " + known.substring(existing.end());
            if (period != null) {
                var header = LEADING_WHEN.matcher(updated);
                if (header.find() && header.group("period") != null) {
                    updated = updated.substring(0, header.start("period")) + period + updated.substring(header.end("period"));
                }
            }
            if (clock.find()) {
                var replaced = VisitTime.replaceStart(updated, clock.group());
                if (replaced != null) {
                    updated = replaced;
                } else {
                    var header = LEADING_WHEN.matcher(updated);
                    if (header.find()) updated = updated.substring(0, header.end()) + clock.group() + "에 " + updated.substring(header.end());
                }
            }
            return updated;
        }
        if (requiredText(current, name) == null) return known;
        if (STRONG_CHANGE.matcher(current).find()) return current;
        var previousDay = LEADING_DAY.matcher(known);
        var nextDay = LEADING_DAY.matcher(current);
        if (!previousDay.find() || !nextDay.find() || nextDay.group("day") == null || previousDay.group("day") == null) return current;
        List<String> scopes = new ArrayList<>(List.of(known.split(" / ")));
        scopes.removeIf(s -> {
            var prefix = LEADING_WHEN.matcher(s);
            var next = LEADING_WHEN.matcher(current);
            return prefix.find() && next.find() && java.util.Objects.equals(prefix.group("day"), next.group("day"))
                    && java.util.Objects.equals(prefix.group("period"), next.group("period"));
        });
        scopes.add(current);
        return String.join(" / ", scopes);
    }

    static Intent intent(String text, Intent.Origin source, Intent.Action action, String target, String venue,
                         List<String> alternatives) {
        Stay stay = duration(text, true);
        String identity = String.join("|", source.name(), action.name(), text.strip(), target,
                venue == null ? "" : venue);
        String id = java.util.UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        var ordered = ORDER.matcher(text);
        String after = ordered.find() && target.equals(ordered.group("next")) ? ordered.group("before") : null;
        return new Intent(id, source, action, target, venue, alternatives, stay.minimum(), after, null, stay.maximum(), stay.preferred());
    }

    static Intent experienceIntent(Experience experience) {
        boolean visit = !experience.alternatives().isEmpty() || experience.target().equals(experience.venue());
        return intent(experience.text(), Intent.Origin.USER_TEXT, visit ? Intent.Action.VISIT : Intent.Action.EXPERIENCE,
                experience.target(), experience.venue(), experience.alternatives());
    }

    static boolean grounded(String text, DraftPlan.Want want) {
        if (text == null) return false;
        String source = PlaceNames.exactKey(text);
        for (String target : new String[]{want.text(), want.place(), want.food()}) {
            String key = PlaceNames.exactKey(target);
            if (key.length() >= 2 && source.contains(key)) return true;
        }
        return false;
    }

    record Experience(String text, String venue, String target, boolean required, List<String> alternatives) {}

    /** 한 방문 안의 장소와 행위를 결합한다. 추천 장소를 사용자 지정 장소로 바꾸지 않는다. */
    static List<Experience> experiences(String description) {
        List<Experience> found = new ArrayList<>();
        for (String clause : clauses(description)) {
            var activity = EXPERIENCE.matcher(clause);
            boolean matched = activity.find();
            if (!matched) {
                activity = ACTIVITY_OBJECT.matcher(clause);
                matched = activity.find();
            }
            if (matched && !CONDITIONAL_INCLUDE.matcher(clause).find()
                    && !OPTIONAL.matcher(clause.substring(activity.end()).strip()).find()) {
                found.add(new Experience(clause, activity.group("venue"), LEADING_WHEN.matcher(activity.group("activity").strip()).replaceFirst("").strip(),
                        activity.group("must") != null, List.of()));
                continue;
            }
            var joint = JOINT_VISIT.matcher(clause);
            if (!joint.find() || CONDITIONAL_PREFIX.matcher(clause).find()) continue;
            String targets = joint.group("targets").replaceFirst("\\s+(?:둘\\s*)?중\\s*한\\s*(?:곳|군데)$", "").strip();
            List<String> choices = CHOICE.splitAsStream(targets).map(String::strip).filter(t -> !t.isBlank()).distinct().toList();
            boolean required = joint.group("must") != null;
            if (choices.size() > 1) {
                found.add(new Experience(clause, null, choices.getFirst(), required, choices));
            } else if (joinedNames(targets).size() > 1) {
                for (String target : joinedNames(targets)) {
                    found.add(new Experience(clause, target, target, required, List.of()));
                }
            }
        }
        return found.stream().distinct().toList();
    }

    /** 음식 목록으로 분류된 답변에서도 해당 메뉴의 확정 문구만 보존한다. */
    public static String requiredMealText(String raw, String name) {
        if (raw == null || name == null) return null;
        String key = PlaceNames.exactKey(name);
        var matches = requiredDishes(raw).stream()
                .filter(d -> key.equals(PlaceNames.exactKey(d.dish())) || d.options().stream().map(PlaceNames::exactKey).anyMatch(key::equals)
                        || PlaceNames.exactKey(d.text()).equals(key))
                .map(d -> CLAUSE_END.split(d.text(), 2)[0].strip()).distinct().toList();
        return matches.isEmpty() ? null : String.join(" / ", matches);
    }

    static List<RequiredDish> requiredDishes(String description) {
        if (description == null) return List.of();
        List<RequiredDish> dishes = new ArrayList<>();
        for (String clause : clauses(description)) {
            var included = includedTarget(clause);
            if (included != null) {
                if (included.kind() == TargetKind.DISH) dishes.add(new RequiredDish(clause, included.target(), included.period()));
                continue;
            }
            var menu = MENU_CHOICE.matcher(clause);
            if (menu.find()) {
                var options = CHOICE.splitAsStream(menu.group("options")).map(String::strip)
                        .filter(s -> !s.isEmpty()).distinct().toList();
                if (options.size() > 1) dishes.add(new RequiredDish(clause, options.getFirst(), menu.group("period"), options));
                continue;
            }
            var match = REQUIRED_DISH.matcher(clause);
            if (!match.lookingAt()) match = MENU_SELECTION.matcher(clause);
            if (match.lookingAt() && !CONDITIONAL_INCLUDE.matcher(match.group("dish")).find()
                    && !OPTIONAL.matcher(clause.substring(match.end()).strip()).find()) {
                String dish = match.group("dish").strip();
                // 식당에서 먹는 메뉴는 이름에 장소 제약을 따로 가진 요구다.
                if (!LODGING_BREAKFAST.matcher(dish).matches() && !dish.contains("에서") && !dish.contains(" 또는 ") && !dish.contains(" 아니면 ")) {
                    dishes.add(new RequiredDish(clause, dish, match.group("period")));
                }
                continue;
            }
            var assignment = MEAL_ASSIGNMENT.matcher(clause);
            while (assignment.find()) {
                String choice = assignment.group("choice").strip();
                if (LODGING_BREAKFAST.matcher(choice).matches() || INCLUDE.matcher(choice).matches()) continue;
                var value = MEAL_CHOICE.matcher(choice);
                if (!value.matches() || UNSPECIFIED_MEAL.matcher(value.group("dish")).find()
                        || clause.substring(assignment.end()).matches("(?s)^[,，;；]\\s*(?:아니면|또는|가능하면|시간 되면).*")) {
                    continue;
                }
                String target = value.group("dish");
                if (value.group("eat") != null || menuTerm(target)
                        || value.group("order") != null && !target.matches(".*(?:관람|이용|방문|복귀|체험|산책|참여)$")
                        && !RESTAURANT_NAME.matcher(target).matches()) {
                    dishes.add(new RequiredDish(assignment.group().strip(), target, assignment.group("period")));
                }
            }
        }
        return dishes.stream().distinct().toList();
    }

    private static final Pattern MANDATORY = Pattern.compile(REQUIRED + "|必ず|絶対に");

    /** 추출 필드가 누락된 경우에도 직접 명시한 한 문장만 복구한다. 추론한 대상은 추가하지 않는다. */
    public static List<String> explicitClauses(String answer) {
        return clauses(answer).stream().filter(c -> MANDATORY.matcher(c).find() && !STRONG_CHANGE.matcher(c).find())
                .filter(ExplicitWishScope::hasExplicitRequirement).distinct().toList();
    }

    /** 모델의 인용 범위와 무관하게 같은 추가 동사의 목적어를 각각 확인한다. */
    public static List<String> requestedAdditions(String clause) {
        var lists = confirmedLists(clause);
        if (lists.size() != 1 || periodTarget(lists.getFirst()) != null || !experiences(clause).isEmpty()) {
            return List.of();
        }
        var names = joinedNames(lists.getFirst()).stream().distinct().toList();
        if (names.stream().anyMatch(n -> n.length() < 2 || GENERIC_VISITS.contains(n)
                || menuTerm(n) || WantMatcher.roleBasedCafe(n) || VisitTime.hasTime(n))) return List.of();
        return names;
    }

    public static List<String> confirmedPlaces(String clause) {
        return namedPlaces(clause).stream().filter(p -> p.dish() == null && p.meal() == null)
                .map(NamedPlace::name).distinct().toList();
    }

    public static boolean hasExplicitRequirement(String text) {
        var visits = visits(text);
        return !visits.places().isEmpty() || !visits.lists().isEmpty() || hasExplicitMealRequirement(text)
                || experiences(text).stream().anyMatch(Experience::required);
    }

    public static boolean hasExplicitMealRequirement(String text) {
        return !requiredDishes(text).isEmpty();
    }

    static List<TripLayout.Stay> namedStays(
            String description, java.util.function.Predicate<String> knownArea) {
        if (description == null) return List.of();
        List<TripLayout.Stay> stays = new ArrayList<>();
        var match = STAY.matcher(description);
        while (match.find()) {
            String suffix = match.group(1).strip();
            String follow = description.substring(match.end()).stripLeading();
            if (follow.matches("(?s)^(?:정도|쯤|또는|아니면|미만|이상|이하|안\\s*묵|말고).*")) continue;
            while (!suffix.isEmpty()) {
                if (knownArea.test(suffix)) {
                    stays.add(new TripLayout.Stay(suffix,
                            Integer.parseInt(match.group(2))));
                    break;
                }
                int space = suffix.indexOf(' ');
                suffix = space < 0 ? "" : suffix.substring(space + 1).stripLeading();
            }
        }
        return List.copyOf(stays);
    }

    public static boolean hasNamedPlaceRequirement(String text) {
        return !namedPlaces(text).isEmpty();
    }

    static boolean canIdentifyVisit(String name) {
        return name.equals(WantMatcher.scopedPlaceName(name)) && !WantMatcher.roleBasedCafe(name)
                && WantMatcher.genericMeal(name, null) == null
                && !GENERIC_VISITS.contains(name);
    }

    static List<String> joinedNames(String name) {
        return JOINED.splitAsStream(name).map(String::strip).filter(n -> !n.isEmpty()).toList();
    }

    static List<String> confirmedLists(String description) {
        return visits(description).lists();
    }
}
