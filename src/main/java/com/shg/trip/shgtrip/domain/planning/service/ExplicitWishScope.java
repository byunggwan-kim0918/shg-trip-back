package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 구조화 필드가 없는 요청에서 명시적인 방문 요구를 찾는다. 장소·메뉴의 동일성은 판단하지 않는다. */
public final class ExplicitWishScope {
    private static final Pattern INCLUDE = Pattern.compile(
            "^(.+?)(?:은|는|을|를)?\\s+(?:꼭|반드시)\\s+(?:넣어|포함해|방문해)\\s*(?:주세요|줘요|줘|주십시오)[.!]?$");
    private static final Pattern CONDITIONAL_INCLUDE = Pattern.compile(
            "가능하면|시간(?:이)?\\s*(?:되면|남으면)|아니면|또는|중\\s*하나");
    private static final Pattern CONDITIONAL_PREFIX = Pattern.compile(
            "^(?:가능하면|가능하다면|시간(?:이)?\\s*(?:되면|남으면|있으면)|여유(?:가)?\\s*있으면|일정이\\s*맞으면)[,，]?\\s*");
    private static final Pattern NEXT = Pattern.compile("^(?:와|과|하고|,|및|그리고)\\s+");

    private static final Pattern NAMED_VISIT = Pattern.compile(
            "^(?:원하는 여행:\\s*)?(.{2,100}?)(?:을|를|은|는)\\s+(?:꼭|반드시)\\s+(?:방문|들르|들러|찾아가|가(?:야|고|요))");
    private static final String MEAL_DAY = "(?:(?<day>첫\\s*날|둘째\\s*날|셋째\\s*날|마지막\\s*날"
            + "|[0-9]{1,2}\\s*일\\s*차|[0-9]{4}-[0-9]{2}-[0-9]{2}"
            + "|(?:[0-9]{4}\\s*년\\s*)?[0-9]{1,2}\\s*월\\s*[0-9]{1,2}\\s*일|매일)(?:에는|에|은|는)?\\s+)?";
    private static final String MEAL_VENUE_DISH = "(?<venue>(?:(?!에서\\s)[^,;.!?]){2,50}?)에서\\s+"
            + "(?<dish>(?:(?!(?:을|를|에서)\\s)[^,;.!?]){1,35}?)(?:을|를)\\s+(?:꼭\\s+)?";
    private static final Pattern NAMED_MEAL = Pattern.compile(
            "(?:^|\\s)" + MEAL_DAY + "(?<period>아침|점심|저녁)(?:으로는|으로|에는|은|는|에)?\\s+"
                    + MEAL_VENUE_DISH + "(?:먹고|먹기|먹어|먹을)");
    private static final Pattern REQUIRED_DISH = Pattern.compile(
            "^(?:(?:첫\\s*날|둘째\\s*날|셋째\\s*날|마지막\\s*날|[0-9]{1,2}\\s*일차)\\s*(?:에\\s*)?)?"
                    + "(?:(아침|점심|저녁)(?:으로|에는|으로는|은|는|에)?\\s+)?"
                    + "([^,.!?]{1,40}?)(?:을|를)\\s+(?:꼭|반드시)\\s+(?:먹고 싶|먹어야|먹을 거|먹기)");
    private static final Pattern MEAL_ASSIGNMENT = Pattern.compile(
            "(?<![\\p{L}\\p{N}])" + MEAL_DAY + "(?<period>아침|점심|저녁)(?:으로는|에는|으로|은|는)\\s+"
                    + "(?<choice>[^.!?;,，；/\\r\\n]{1,65})(?=$|[.!?;,，；/\\r\\n])");
    private static final Pattern MEAL_CHOICE = Pattern.compile(
            "(?<dish>[\\p{L}][\\p{L}\\p{M}\\p{N}· -]{0,45}?)"
                    + "(?:(?:을|를)?\\s+(?:꼭\\s+|반드시\\s+)?(?:먹고 싶어요|먹을래요|먹을 거예요|먹어야 해요)"
                    + "|(?:으로|로)\\s+(?:주세요|부탁해요))?$");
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
            "^" + MEAL_DAY + MEAL_VENUE_DISH + "(?:먹고 싶|먹을래|먹어야|먹기(?:를)?\\s+(?:희망|원해))");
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

    /** 문장에서 명시된 방문 대상만 가져온다. 추천·경험은 기존 초안 요구 판정을 따른다. */
    static List<NamedPlace> namedPlaces(String description) {
        if (description == null) return List.of();
        List<NamedPlace> places = new ArrayList<>();
        for (String part : description.split("[.!?\\n]| / ")) {
            String clause = part.strip().replaceFirst("^원하는 여행:\\s*", "");
            clause = afterConditional(clause);
            if (clause.isEmpty()) continue;
            var meal = NAMED_MEAL.matcher(clause);
            boolean hasMeal = meal.find();
            String visitText = hasMeal ? clause.substring(0, meal.start()) : clause;
            var visit = NAMED_VISIT.matcher(visitText);
            if (visit.find() && !OPTIONAL.matcher(visitText.substring(visit.end()).strip()).find()) {
                String requested = AREA_PREFIX.matcher(visit.group(1).strip()).replaceFirst("");
                String name = WantMatcher.scopedPlaceName(requested);
                if (!name.isBlank() && !NEXT.matcher(name).find() && !WantMatcher.roleBasedCafe(name)
                        && WantMatcher.genericMeal(name, null) == null
                        && !GENERIC_VISITS.contains(name)) places.add(new NamedPlace(name, null, null, requested));
            }
            if (hasMeal) {
                do {
                    if (!OPTIONAL.matcher(clause.substring(meal.end()).strip()).find()) {
                        places.add(namedMeal(meal, meal.group("period")));
                    }
                } while (meal.find());
            } else {
                var venue = VENUE_MEAL.matcher(clause);
                if (venue.find() && !OPTIONAL.matcher(clause.substring(venue.end()).strip()).find()) {
                    places.add(namedMeal(venue, null));
                }
            }
        }
        return places.stream().distinct().toList();
    }

    private static NamedPlace namedMeal(Matcher match, String period) {
        String venue = match.group("venue").strip();
        String day = match.group("day");
        return new NamedPlace(venue, period, match.group("dish").strip(), day == null ? venue : day + " " + venue);
    }

    record RequiredDish(String text, String dish, String meal) {}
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
            "가능하면|가능하다면|시간(?:이)?\\s*(?:있으면|되면|남으면)|여유(?:가)?\\s*있으면|있다면|있으면|열리면"
                    + "|(?:도|면)\\s*좋(?:아요|겠어요|을 것)|(?:도|면)\\s*괜찮|되도록|가급적");
    private static final Pattern OBLIGATION = Pattern.compile("반드시|필수|무조건|예약|확정|꼭|해야|안\\s*되면");
    private static final Pattern TOPIC = Pattern.compile("[\\p{L}]{2,}");

    /** 모델이 장소명만 인용해도 선택·예시 표현은 같은 절에서 찾는다. 별도의 확정 발언이 우선한다. */
    public static String optionalClause(String description, String wish) {
        if (description == null || wish == null || (!PREFERENCE.matcher(description).find()
                && !EXTRA.matcher(description).find() && !EXAMPLE.matcher(description).find())) return null;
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
            if (OBLIGATION.matcher(clause).find() && !CONDITIONAL_PREFIX.matcher(clause).find()) return null;
            if (PREFERENCE.matcher(clause).find() || EXTRA.matcher(clause).find()) found = clause;
            else if (found == null && EXAMPLE.matcher(clause).find()) found = clause;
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
            "(?<![0-9:])([1-9][0-9]{0,2})\\s*(시간|분)(?:\\s*([0-5]?[0-9])\\s*분)?"
                    + "(?!\\s*(?:이내|이하|미만|전|후|거리|대기|이동|걸리|소요|[0-9]))");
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
            var duration = DURATION.matcher(clause);
            if (duration.find() && !TRAVEL_OR_CLOCK.matcher(clause.substring(0, duration.start())).find()) {
                int minutes = Integer.parseInt(duration.group(1)) * ("시간".equals(duration.group(2)) ? 60 : 1);
                if (duration.group(3) != null && "시간".equals(duration.group(2))) {
                    minutes += Integer.parseInt(duration.group(3));
                }
                if (minutes >= 30 && minutes <= ScheduleTuning.THEME_PARK_MAX_MINUTES) return minutes;
            }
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

    static List<RequiredDish> requiredDishes(String description) {
        if (description == null) return List.of();
        List<RequiredDish> dishes = new ArrayList<>();
        for (String part : description.split("[.!?\\n]| / ")) {
            String clause = part.strip().replaceFirst("^원하는 여행:\\s*", "");
            clause = afterConditional(clause);
            if (clause.isEmpty()) continue;
            var match = REQUIRED_DISH.matcher(clause);
            if (match.find() && !OPTIONAL.matcher(clause.substring(match.end()).strip()).find()) {
                String dish = match.group(2).strip();
                // 식당에서 먹는 메뉴는 이름에 장소 제약을 따로 가진 요구다.
                if (!dish.contains("에서") && !dish.contains(" 또는 ") && !dish.contains(" 아니면 ")) {
                    dishes.add(new RequiredDish(clause, dish, match.group(1)));
                }
                continue;
            }
            var assignment = MEAL_ASSIGNMENT.matcher(clause);
            while (assignment.find()) {
                String choice = assignment.group("choice").strip();
                var value = MEAL_CHOICE.matcher(choice);
                if (!value.matches() || UNSPECIFIED_MEAL.matcher(value.group("dish")).find()
                        || clause.substring(assignment.end()).matches("(?s)^[,，;；]\\s*(?:아니면|또는|가능하면|시간 되면).*")) {
                    continue;
                }
                dishes.add(new RequiredDish(assignment.group().strip(), value.group("dish"), assignment.group("period")));
            }
        }
        return dishes.stream().distinct().toList();
    }

    public static boolean hasExplicitRequirement(String text) {
        return hasNamedPlaceRequirement(text) || hasExplicitMealRequirement(text) || !confirmedLists(text).isEmpty();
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
        if (description == null) return List.of();
        List<String> lists = new ArrayList<>();
        for (String section : description.split(" / |(?<=[.!?])\\s+|\\R")) {
            String text = section.strip();
            boolean labelled = text.startsWith("원하는 여행:");
            if (labelled) text = text.substring("원하는 여행:".length()).strip();
            if (text.contains(":") || CONDITIONAL_INCLUDE.matcher(text).find()) continue;
            var clause = INCLUDE.matcher(text);
            if (clause.matches()) lists.add(clause.group(1));
        }
        return List.copyOf(lists);
    }

    static Set<String> requiredIds(List<String> scopes, Collection<DraftPlan.Want> wants) {
        if (scopes.isEmpty()) return Set.of();
        Map<String, Set<String>> names = new LinkedHashMap<>();
        for (DraftPlan.Want want : wants) {
            if (want.id() == null || "city".equals(want.kind())) continue;
            addName(names, want.place(), want.id());
            addName(names, want.food(), want.id());
            addName(names, want.text(), want.id());
        }
        List<String> ordered = names.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed()).toList();
        Set<String> required = new HashSet<>();
        for (String scope : scopes) {
            String rest = scope;
            while (!rest.isEmpty()) {
                String part = rest;
                String name = ordered.stream().filter(part::startsWith).filter(n -> n.length() == part.length()
                        || NEXT.matcher(part.substring(n.length()).stripLeading()).find()).findFirst().orElse(null);
                if (name == null || names.get(name).size() != 1) {
                    throw new BusinessException(ErrorCode.INVALID_INPUT, "‘" + scope
                            + "’에서 꼭 넣을 항목을 각각 확인해야 해요. 필수 장소와 음식, 선택해도 되는 항목을 나누어 알려 주세요.");
                }
                required.addAll(names.get(name));
                rest = NEXT.matcher(part.substring(name.length()).stripLeading()).replaceFirst("");
            }
        }
        return required;
    }

    private static void addName(Map<String, Set<String>> names, String name, String id) {
        if (name != null && !name.isBlank()) names.computeIfAbsent(name.strip(), k -> new HashSet<>()).add(id);
    }
}
