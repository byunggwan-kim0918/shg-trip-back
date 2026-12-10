package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 구조화 필드가 없는 요청에서 명시적인 방문 요구를 찾는다. 장소·메뉴의 동일성은 판단하지 않는다. */
public final class ExplicitWishScope {
    private static final Pattern INCLUDE = Pattern.compile(
            "^(.+?)(?:은|는|을|를)?\\s+(?:꼭|반드시)\\s+(?:넣어|포함해|방문해)\\s*(?:주세요|줘요|줘|주십시오)[.!]?$");
    private static final Pattern NEXT = Pattern.compile("^(?:와|과|하고|,|및|그리고)\\s+");

    private static final Pattern NAMED_VISIT = Pattern.compile(
            "^(?:원하는 여행:\\s*)?(.{2,100}?)(?:을|를|은|는)\\s+(?:꼭|반드시)\\s+(?:방문|들르|들러|찾아가|가(?:야|고|요))");
    private static final Pattern NAMED_MEAL = Pattern.compile(
            "(?:^|\\s)(아침|점심|저녁)(?:으로|은|는|에)?\\s+(.{2,50}?)에서\\s+(.{1,35}?)(?:을|를)\\s+(?:꼭\\s+)?(?:먹고|먹기|먹어|먹을)");
    private static final Pattern AREA_PREFIX = Pattern.compile("^\\S+에서\\s+");

    private static final Pattern VENUE_MEAL = Pattern.compile(
            "^(.{2,50}?)에서\\s+(.{1,35}?)(?:을|를)\\s+(?:꼭\\s+)?(?:먹고 싶|먹을래|먹어야|먹기(?:를)?\\s+(?:희망|원해))");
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
            var meal = NAMED_MEAL.matcher(clause);
            boolean hasMeal = meal.find();
            String visitText = hasMeal ? clause.substring(0, meal.start()) : clause;
            var visit = NAMED_VISIT.matcher(visitText);
            if (visit.find() && !OPTIONAL.matcher(visitText.substring(visit.end()).strip()).find()) {
                String requested = AREA_PREFIX.matcher(visit.group(1).strip()).replaceFirst("");
                String name = WantMatcher.scopedPlaceName(requested);
                if (!name.isBlank() && !NEXT.matcher(name).find() && !WantMatcher.roleBasedCafe(name)
                        && !GENERIC_VISITS.contains(name)) places.add(new NamedPlace(name, null, null, requested));
            }
            if (hasMeal) {
                do {
                    if (!OPTIONAL.matcher(clause.substring(meal.end()).strip()).find()) {
                        places.add(new NamedPlace(meal.group(2).strip(), meal.group(1), meal.group(3).strip()));
                    }
                } while (meal.find());
            } else {
                var venue = VENUE_MEAL.matcher(clause);
                if (venue.find() && !OPTIONAL.matcher(clause.substring(venue.end()).strip()).find()) {
                    places.add(new NamedPlace(venue.group(1).strip(), null, venue.group(2).strip()));
                }
            }
        }
        return places.stream().distinct().toList();
    }

    public static boolean hasNamedPlaceRequirement(String text) {
        return !namedPlaces(text).isEmpty();
    }

    static List<String> joinedNames(String name) {
        return JOINED.splitAsStream(name).map(String::strip).filter(n -> !n.isEmpty()).toList();
    }

    static List<String> confirmedLists(String description) {
        if (description == null) return List.of();
        List<String> lists = new ArrayList<>();
        for (String section : description.split(" / ")) {
            String text = section.strip();
            if (!text.startsWith("원하는 여행:")) continue;
            var clause = INCLUDE.matcher(text.substring("원하는 여행:".length()).strip());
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
