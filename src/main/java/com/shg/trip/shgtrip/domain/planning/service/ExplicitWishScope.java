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

/** 구조화 필수 필드가 없던 상담 요약에서 명시적인 포함 목록만 복원한다. 장소·메뉴의 동일성은 판단하지 않는다. */
final class ExplicitWishScope {
    private static final Pattern INCLUDE = Pattern.compile(
            "^(.+?)(?:은|는|을|를)?\\s+(?:꼭|반드시)\\s+(?:넣어|포함해|방문해)\\s*(?:주세요|줘요|줘|주십시오)[.!]?$");
    private static final Pattern NEXT = Pattern.compile("^(?:와|과|하고|,|및|그리고)\\s+");

    private ExplicitWishScope() {}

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
