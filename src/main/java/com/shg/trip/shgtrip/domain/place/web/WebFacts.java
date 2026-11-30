package com.shg.trip.shgtrip.domain.place.web;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 출처마다 따로 남긴 장소 사실(place_fact_claims)에서 places에 쓸 값을 고른다. 값 형식은 place-pipeline
 * {@code pipeline/web/facts.py}가 정한다.
 *
 * <p>확인 수준은 장소 공식 사이트 > 관광기관(관광공사 원문 포함) > 안내 사이트다. 같은 수준이면 여러 페이지가 일치한 값,
 * 코드 규칙으로 읽은 값(모델 인용 값보다 먼저), 최근 관측 순이다.
 */
public final class WebFacts {

    private WebFacts() {}

    public static final String SOURCE_SITE = "site";
    public static final String SOURCE_TOURISM = "tourism";
    public static final String SOURCE_LISTING = "listing";
    /** 가게·명소마다 영업 정보를 싣는 여행 정보 사이트. 확인되지 않은 참고 정보로 보인다. */
    public static final String SOURCE_REFERENCE = "reference";
    /** 관광공사 detailIntro2 원문. 관광기관 수준이라 장소 공식 사이트만 덮는다. */
    public static final String SOURCE_TOURAPI = "official";
    public static final Set<String> WEB_SOURCES = Set.of(SOURCE_SITE, SOURCE_TOURISM, SOURCE_REFERENCE, SOURCE_LISTING);
    /** 화면에 확인된 영업시간으로 보이는 출처. 안내 사이트 값은 미확인으로 보인다. */
    public static final Set<String> CONFIRMED_HOURS_SOURCES = Set.of(SOURCE_TOURAPI, SOURCE_SITE, SOURCE_TOURISM);

    private static final List<String> DAY_KEYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
    private static final List<String> KO_DAYS = List.of("월요일", "화요일", "수요일", "목요일", "금요일", "토요일", "일요일");
    private static final int DAY_MINUTES = 24 * 60;

    public record Claim(String field, JsonNode value, String sourceKind, String method, OffsetDateTime observedAt,
                        String sourceRef) {
        public Claim(String field, JsonNode value, String sourceKind, String method, OffsetDateTime observedAt) {
            this(field, value, sourceKind, method, observedAt, null);
        }
    }

    /** 안내 사이트 값은 서로 다른 사이트 이만큼이 같은 값을 낼 때만 생성기에 쓴다. 한 곳의 낡은 글·일부 구역 시간이 흔하다. */
    public static final int LISTING_MIN_AGREEING_HOSTS = 2;

    /** 출처 수준. 높을수록 믿는다. 모르는 출처·모델 추정은 0이다. */
    public static int rank(String sourceKind) {
        return switch (sourceKind == null ? "" : sourceKind) {
            case "OFFICIAL" -> 3;
            case "TOURISM", "OPEN_DATA" -> 2;
            case "REFERENCE", "LISTING" -> 1;
            default -> 0;
        };
    }

    /**
     * 수준 1 값의 반영 조건. 참고 사이트(REFERENCE)는 한 곳이어도 낡지 않았으면 쓰고, 일반 안내 사이트는 같은 값을 낸 서로 다른 호스트가
     * {@link #LISTING_MIN_AGREEING_HOSTS} 이상일 때만 쓴다. 낡은 글(stale)의 값은 둘 다 쓰지 않는다.
     */
    public static Optional<Claim> usable(Optional<Claim> chosen, List<Claim> claims) {
        if (chosen.isEmpty() || rank(chosen.get().sourceKind()) > 1) return chosen;
        Claim c = chosen.get();
        if (c.value().path("stale").asBoolean(false)) return Optional.empty();
        if ("REFERENCE".equals(c.sourceKind())) return chosen;
        long hosts = claims.stream()
                .filter(o -> c.field().equals(o.field()) && rank(o.sourceKind()) == 1
                        && !o.value().path("stale").asBoolean(false)
                        && String.valueOf(o.value()).equals(String.valueOf(c.value())))
                .map(o -> host(o.sourceRef())).distinct().count();
        return hosts >= LISTING_MIN_AGREEING_HOSTS ? chosen : Optional.empty();
    }

    private static String host(String ref) {
        if (ref == null) return "";
        try {
            String h = java.net.URI.create(ref).getHost();
            return h == null ? ref : h.toLowerCase(java.util.Locale.ROOT).replaceFirst("^www\\.", "");
        } catch (IllegalArgumentException e) {
            return ref;
        }
    }

    /** places.opening_hours_source 값의 수준. 출처 미상인 기존 값은 어떤 웹 출처로도 덮는다. */
    public static int rankOfStored(String storedSource) {
        if (storedSource == null) return 0;
        return switch (storedSource) {
            case SOURCE_SITE -> 3;
            case SOURCE_TOURISM, SOURCE_TOURAPI -> 2;
            case SOURCE_LISTING, SOURCE_REFERENCE -> 1;
            default -> 0;
        };
    }

    public static String storedSource(String sourceKind) {
        return "REFERENCE".equals(sourceKind) ? SOURCE_REFERENCE : storedSource(rank(sourceKind));
    }

    public static String storedSource(int rank) {
        return switch (rank) {
            case 3 -> SOURCE_SITE;
            case 2 -> SOURCE_TOURISM;
            default -> SOURCE_LISTING;
        };
    }

    /**
     * 가장 높은 확인 수준 안에서 여러 페이지가 같은 값을 낸 것을 먼저 고른다. 한 사이트의 입점 가게·부속 시설 페이지가 본체와 다른
     * 시간을 적는 경우가 흔해서, 최근 관측 하나보다 일치하는 값이 본체 값일 가능성이 높다.
     */
    public static Optional<Claim> best(List<Claim> claims, String field) {
        List<Claim> ranked = claims.stream().filter(c -> field.equals(c.field()) && rank(c.sourceKind()) > 0).toList();
        if (ranked.isEmpty()) return Optional.empty();
        int top = ranked.stream().mapToInt(c -> rank(c.sourceKind())).max().orElse(0);
        List<Claim> leading = ranked.stream().filter(c -> rank(c.sourceKind()) == top).toList();
        Map<String, Long> agreement = leading.stream()
                .collect(java.util.stream.Collectors.groupingBy(c -> String.valueOf(c.value()),
                        java.util.stream.Collectors.counting()));
        return leading.stream().max(Comparator.comparingLong((Claim c) -> agreement.get(String.valueOf(c.value())))
                .thenComparing(Claim::observedAt, Comparator.nullsFirst(Comparator.naturalOrder())));
    }

    /**
     * OpeningHoursText가 읽는 "월요일: 09:00 ~ 18:00, 화요일: 휴무" 형식. 값이 없는 요일은 쓰지 않아 판독 불가(열림 가정)로 남는다.
     * 휴무 요일은 계절 예외가 없을 때만, 시각은 한 기간만의 값(partial)이 아닐 때만 쓴다. 멀쩡한 장소를 휴무로 빼는 것이
     * 모르는 것보다 나쁘다.
     *
     * @param hours  opening_hours 값(null 허용)
     * @param closed closed_days 값(null 허용)
     * @return 쓸 것이 없으면 null
     */
    public static String openingHoursText(JsonNode hours, JsonNode closed) {
        Set<String> closedDays = new HashSet<>();
        if (closed != null && !closed.path("seasonal").asBoolean(false)) {
            for (JsonNode d : closed.path("days")) closedDays.add(d.asText());
        }
        // 한 기간(달)의 시간만 적힌 값은 다른 날짜에 틀린 시간이라 쓰지 않는다.
        JsonNode days = hours == null || hours.path("partial").asBoolean(false) ? null : hours.path("days");
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < DAY_KEYS.size(); i++) {
            String key = DAY_KEYS.get(i);
            if (closedDays.contains(key)) {
                parts.add(KO_DAYS.get(i) + ": 휴무");
                continue;
            }
            JsonNode windows = days == null ? null : days.get(key);
            if (windows == null || !windows.isArray()) continue;
            if (windows.isEmpty()) {
                parts.add(KO_DAYS.get(i) + ": 휴무");
                continue;
            }
            int start = Integer.MAX_VALUE, end = Integer.MIN_VALUE;
            for (JsonNode w : windows) {
                if (!w.isArray() || w.size() < 2) continue;
                start = Math.min(start, w.get(0).asInt());
                end = Math.max(end, w.get(1).asInt());
            }
            if (start == Integer.MAX_VALUE || start < 0 || end <= start || end - start > DAY_MINUTES) continue;
            parts.add(KO_DAYS.get(i) + ": " + (end - start == DAY_MINUTES ? "00:00 ~ 24:00"
                    : clock(start) + " ~ " + clock(end % DAY_MINUTES == 0 && end > start ? 24 * 60 : end % DAY_MINUTES)));
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static String clock(int minutes) {
        return "%02d:%02d".formatted(minutes / 60, minutes % 60);
    }

    /** 입장료. 해외는 현지 통화 금액만 쓰고 원화 금액은 비운다(OverseasEnrichment와 같다). */
    public record Fee(Integer krw, Integer local, String currency) {}

    private static final Map<String, Integer> MAX_FEE = Map.of("KRW", 200_000, "JPY", 30_000);

    public static Optional<Fee> fee(JsonNode value, String country) {
        if (value == null) return Optional.empty();
        String currency = value.path("currency").asText("");
        int amount = value.path("free").asBoolean(false) ? 0 : value.path("amount").asInt(-1);
        Integer max = MAX_FEE.get(currency);
        if (amount < 0 || max == null || amount > max) return Optional.empty();
        if ("KR".equals(country)) {
            return "KRW".equals(currency) ? Optional.of(new Fee(amount, null, null)) : Optional.empty();
        }
        return "KRW".equals(currency) ? Optional.empty() : Optional.of(new Fee(null, amount, currency));
    }

    public static Optional<String> phone(JsonNode value) {
        String number = value == null ? "" : value.path("number").asText("").strip();
        String digits = number.replaceAll("\\D", "");
        return digits.length() >= 9 && digits.length() <= 13 && number.length() <= 40
                ? Optional.of(number) : Optional.empty();
    }
}
