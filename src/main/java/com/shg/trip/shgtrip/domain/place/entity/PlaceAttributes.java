package com.shg.trip.shgtrip.domain.place.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import java.util.stream.Stream;

/**
 * 보강 배치가 정한 장소 속성. 모든 필드는 null 허용이며 null은 "모름"이다. 읽는 쪽은 기존 추정으로 돌아간다.
 *
 * <p>{@code official}은 TourAPI detailIntro2 원문(필드명 → 텍스트, HTML 제거)이다. 영업시간·휴무·요금은
 * 모델이 아니라 이 원문에서만 가져온다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record PlaceAttributes(
        String venue,
        String subType,
        String visitStyle,
        String hikeLevel,
        String lodgingType,
        Boolean breakfast,
        Map<String, String> official,
        // 식당 대표 요리의 주재료. null은 아직 묻지 않음, 빈 목록은 고기·해산물이 주재료가 아니거나 근거가 없음
        List<String> ingredients
) {
    public static final Set<String> VENUES = Set.of("MEAL", "CAFE", "BAKERY", "DESSERT", "BAR", "SNACK");
    public static final Set<String> SUB_TYPES = Set.of(
            "viewpoint", "beach", "trail", "hill", "mountain", "waterfall", "cave", "island", "garden", "park",
            "museum", "gallery", "palace", "temple", "historic_site", "village", "street", "market",
            "theme_park", "zoo_aquarium", "experience", "shopping", "spa", "landmark", "other");
    public static final Set<String> VISIT_STYLES = Set.of("STOP", "PASS_THROUGH");
    public static final Set<String> HIKE_LEVELS = Set.of("NONE", "EASY", "LONG");
    public static final Set<String> LODGING_TYPES =
            Set.of("HOTEL", "RESORT", "PENSION", "GUESTHOUSE", "HOSTEL", "MOTEL", "CAMPING");
    public static final Set<String> MEAT_INGREDIENTS = Set.of("PORK", "BEEF", "CHICKEN", "DUCK", "LAMB", "OTHER_MEAT");
    public static final Set<String> INGREDIENTS = Stream.concat(MEAT_INGREDIENTS.stream(), Stream.of("SEAFOOD"))
            .collect(Collectors.toUnmodifiableSet());

    public PlaceAttributes(String venue, String subType, String visitStyle, String hikeLevel, String lodgingType,
                           Boolean breakfast, Map<String, String> official) {
        this(venue, subType, visitStyle, hikeLevel, lodgingType, breakfast, official, null);
    }

    /** 메뉴 자체가 아니라 상차림 단위를 붙인 공식 표기. 재료·조리법의 부분 일치는 제외한다. */
    public static boolean menuLabel(String key, String item) {
        return key.equals(item) || key.length() >= 2 && item.startsWith(key)
                && Set.of("정식", "백반", "한상", "세트").contains(item.substring(key.length()));
    }

    public enum Provision { AVAILABLE, UNAVAILABLE, CONDITIONAL, UNKNOWN, CONFLICT }

    private static final Pattern STOPPED = Pattern.compile(
            "중단|중지|종료|폐지|휴업|휴무|미운영|불가|(?:제공|운영|진행)\\s*(?:안|하지|없)|과거|예전|休止|中止|終了|closed|discontinued",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RESTRICTED = Pattern.compile(
            "예정|한정|에만|한함|필수|예약|신청|전용|만\\s*참여|(?:봄|여름|가을|겨울)철|[0-9]+월|限定|only", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROGRAM = Pattern.compile(
            "(?:\\s+(?:만들기|체험|교실|프로그램|수업|워크숍))+(?:\\s*\\([0-9]+\\s*분(?:[,，]\\s*매일\\s*진행)?\\))?");
    private static final Pattern ACTIVE = Pattern.compile(
            "(?:매일|상시|평일과\\s*주말\\s*모두)\\s*(?:현장\\s*)?(?:참여\\s*가능|운영|진행|제공)(?:합니다)?[.]?");
    private static final Pattern GENERAL_NOTICE = Pattern.compile("^(?:전체|모든|전 프로그램|전 시설)");
    private static final Pattern ALL_ACTIVITIES = Pattern.compile("(?:^|\\s)(?:전체|모든|전)\\s*(?:프로그램|시설|체험|활동)");
    private static final Pattern SUBJECT_BOUNDARY = Pattern.compile("\\s+");
    private static final Pattern SUBGROUP_ONLY = Pattern.compile("^[가-힣a-z0-9]+(?:반|과정|코스)만");
    private static final Pattern SUBJECT_END = Pattern.compile("^(?:[은는이가을를만])?(?:운영|진행|제공|중단|중지|종료|미운영|불가|폐지|휴무)");
    private static final Pattern CONTINUATION = Pattern.compile("^(?:현재|당분간|운영|일시|성인만|우천|문의|사전)");
    private static final Pattern ACTIVITIES = Pattern.compile("[\\n;；|]+|[,，]\\s*(?![^()]*\\))");
    private static final Pattern MENUS = Pattern.compile("[\\n,;/；|·、，]+");

    /** 근거의 단위는 동일 장소의 개별 제공 항목이다. 전역 공지와 항목 간 충돌은 확정하지 않는다. */
    public Provision provision(String field, String target) {
        String key = PlaceNames.exactKey(target);
        String guide = official == null ? null : official.get(field);
        if (key.isEmpty() || guide == null) return Provision.UNKNOWN;
        boolean activity = "expguide".equals(field);
        boolean found = false;
        boolean selected = false;
        Provision limitation = null;
        for (String line : (activity ? ACTIVITIES : MENUS).split(guide)) {
            String entry = line.strip();
            if (entry.isEmpty()) continue;
            String normalized = PlaceNames.exactKey(entry);
            boolean named = normalized.startsWith(key);
            var stopped = STOPPED.matcher(entry);
            var restricted = RESTRICTED.matcher(entry);
            boolean general = GENERAL_NOTICE.matcher(entry).find() || activity && ALL_ACTIVITIES.matcher(entry).find();
            // 중단 사유가 먼저 나올 수 있다. 다른 활동이나 별도 과정 이름을 본 프로그램과 혼동하지 않는다.
            if (activity && stopped.find()) {
                String subject = normalized;
                var boundaries = SUBJECT_BOUNDARY.matcher(entry);
                while (!subject.startsWith(key) && subject.contains(key) && boundaries.find()) {
                    subject = PlaceNames.exactKey(entry.substring(boundaries.end()));
                }
                if (subject.startsWith(key)) {
                    String suffix = subject.substring(key.length());
                    if (!general && SUBGROUP_ONLY.matcher(suffix).find()) {
                        selected = false;
                        continue;
                    }
                    if (SUBJECT_END.matcher(suffix).find()) named = true;
                }
            }
            boolean continuation = CONTINUATION.matcher(entry).find() || stopped.reset().lookingAt() || restricted.lookingAt();
            if (named || !continuation) selected = named;
            if (!selected && !general) continue;
            if (stopped.reset().find()) {
                limitation = Provision.UNAVAILABLE;
                continue;
            }
            if (restricted.reset().find()) {
                if (limitation == null) limitation = Provision.CONDITIONAL;
                continue;
            }
            if (!named) continue;
            if (key.equals(normalized) || !activity && menuLabel(key, normalized)) found = true;
            if (!activity) continue;
            var label = PROGRAM.matcher(entry);
            if (label.find() && label.end() == entry.length()
                    && key.equals(PlaceNames.exactKey(entry.substring(0, label.start())))) found = true;
            var parts = entry.split("[:：]", 2);
            if (parts.length == 2 && key.equals(PlaceNames.exactKey(parts[0]))
                    && ACTIVE.matcher(parts[1].strip()).matches()) found = true;
        }
        if (limitation != null) return found && limitation == Provision.UNAVAILABLE ? Provision.CONFLICT : limitation;
        return found ? Provision.AVAILABLE : Provision.UNKNOWN;
    }

    public boolean confirmsExperience(String activity) {
        return provision("expguide", activity) == Provision.AVAILABLE;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 허용 목록 밖의 값은 null로 바꾼 사본. 모델 출력과 DB 값을 같은 규칙으로 거른다. */
    public PlaceAttributes normalized() {
        return new PlaceAttributes(
                pick(venue, VENUES, true), pick(subType, SUB_TYPES, false), pick(visitStyle, VISIT_STYLES, true),
                pick(hikeLevel, HIKE_LEVELS, true), pick(lodgingType, LODGING_TYPES, true), breakfast,
                official == null || official.isEmpty() ? null : Map.copyOf(official), pickIngredients(ingredients));
    }

    /** 모델이 정하는 필드가 하나도 없는지. official만 있는 행도 비어 있는 것으로 본다. */
    public boolean hasNoClassification() {
        return venue == null && subType == null && visitStyle == null && hikeLevel == null
                && lodgingType == null && breakfast == null;
    }

    public boolean hasIngredient(String kind) {
        return ingredients != null && ingredients.contains(kind);
    }

    /** 주재료를 물어 하나 이상 받았는지. 빈 목록은 근거가 없다는 답이라 모르는 것으로 본다. */
    public boolean knowsIngredients() {
        return ingredients != null && !ingredients.isEmpty();
    }

    public PlaceAttributes withOfficial(Map<String, String> newOfficial) {
        return new PlaceAttributes(venue, subType, visitStyle, hikeLevel, lodgingType, breakfast,
                newOfficial == null || newOfficial.isEmpty() ? null : Map.copyOf(newOfficial), ingredients);
    }

    /** official·주재료를 뺀 분류 JSON. 엔티티 매핑과 같은 키(필드명)를 쓴다. */
    public String classificationJson() {
        try {
            return JSON.writeValueAsString(
                    new PlaceAttributes(venue, subType, visitStyle, hikeLevel, lodgingType, breakfast, null, null));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** JSONB 문자열 → 레코드. 비었거나 읽을 수 없으면 null(속성 없음으로 취급). */
    public static PlaceAttributes fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, PlaceAttributes.class).normalized();
        } catch (Exception e) {
            return null;
        }
    }

    /** null(아직 묻지 않음)은 빈 목록으로 바꾸지 않는다. */
    public static List<String> pickIngredients(List<String> values) {
        if (values == null) return null;
        return values.stream().map(v -> pick(v, INGREDIENTS, true)).filter(Objects::nonNull).distinct().toList();
    }

    private static String pick(String value, Set<String> allowed, boolean upper) {
        if (value == null) return null;
        String v = value.strip();
        v = upper ? v.toUpperCase(Locale.ROOT) : v.toLowerCase(Locale.ROOT);
        return allowed.contains(v) ? v : null;
    }
}
