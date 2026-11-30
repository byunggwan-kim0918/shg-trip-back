package com.shg.trip.shgtrip.domain.place.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.shg.trip.shgtrip.domain.place.destination.KrwRates;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts.Status;

import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 한 장소의 웹 사실 행들에서 필드마다 출처 수준이 가장 높은(같으면 최근) 값을 고른다.
 * 값의 모양은 수집기(place-pipeline)가 쓰는 place_fact_claims.value 형식이다.
 */
final class VisitFactsParser {

    static final String ENRICHED = "ENRICHED";

    /**
     * 출처 수준. 표에 없는 종류(MODEL 등)는 쓰지 않는다. ENRICHED는 출처 없이 보강 배치가 places에 적은 입장료다.
     */
    private static final Map<String, Integer> RANK = Map.of(
            "OFFICIAL", 6, "TOURISM", 5, "OPEN_DATA", 4, "REFERENCE", 3, "LISTING", 2, ENRICHED, 1);
    private static final int CONFIRMED_RANK = 4;
    private static final Map<String, DayOfWeek> DAYS = Map.of(
            "mon", DayOfWeek.MONDAY, "tue", DayOfWeek.TUESDAY, "wed", DayOfWeek.WEDNESDAY,
            "thu", DayOfWeek.THURSDAY, "fri", DayOfWeek.FRIDAY, "sat", DayOfWeek.SATURDAY, "sun", DayOfWeek.SUNDAY);
    // 한국 관광지 성인 입장료 최고 수준(테마파크 종일권)을 넉넉히 넘는 값은 연도·전화번호를 잘못 읽은 것이다.
    private static final int MAX_ADMISSION_WON = 300_000;
    // 한 사람 한 끼로 볼 수 있는 메뉴 가격. 이 밖은 단체 코스·재료비·연도를 잘못 읽은 값이다.
    private static final int MIN_MEAL_WON = 2_000;
    private static final int MAX_MEAL_WON = 150_000;
    private static final int MIN_MENU_ITEMS = 2;
    private static final Pattern AMOUNT = Pattern.compile("(\\d{1,3}(?:,\\d{3})+|\\d{3,6})");
    // 개장 직후를 마지막 입장으로 적은 값은 개장 시각을 잘못 읽은 것이다.
    private static final int MIN_ENTRY_AFTER_OPEN = 60;
    // 개장 시각을 모를 때 마지막 입장으로 믿는 가장 이른 시각.
    private static final int EARLIEST_PLAUSIBLE_LAST_ENTRY = 12 * 60;

    record Claim(String field, JsonNode value, String kind, String ref, OffsetDateTime observedAt) {
        int rank() {
            return RANK.getOrDefault(kind, 0);
        }

        Status status() {
            boolean doubtful = value.path("stale").asBoolean(false) || value.path("partial").asBoolean(false)
                    || value.path("seasonal").asBoolean(false);
            return rank() >= CONFIRMED_RANK && !doubtful ? Status.CONFIRMED : Status.ESTIMATED;
        }
    }

    private VisitFactsParser() {
    }

    static VisitFacts parse(List<Claim> claims) {
        List<VisitFacts.Source> sources = new ArrayList<>();
        VisitFacts.Fee admission = null;
        Predicate<Claim> usableFee = c -> admissionWon(c) != null;
        Claim fee = best(claims, "admission_fee", usableFee);
        if (fee != null) {
            admission = new VisitFacts.Fee(admissionWon(fee), statusOf(claims, fee, usableFee));
            sources.add(source(fee));
        }

        Integer lastEntry = null;
        Status lastEntryStatus = null;
        Integer opensAt = earliestOpening(claims);
        Predicate<Claim> usableEntry = c -> plausibleLastEntry(minuteOf(c.value()), opensAt);
        Claim entry = best(claims, "last_entry", usableEntry);
        if (entry != null) {
            lastEntry = minuteOf(entry.value());
            lastEntryStatus = statusOf(claims, entry, usableEntry);
            sources.add(source(entry));
        }

        Set<DayOfWeek> closed = null;
        Status closedStatus = null;
        boolean irregular = false;
        Predicate<Claim> usableDays = c -> c.value().has("days") || c.value().path("none").asBoolean();
        Claim days = best(claims, "closed_days", usableDays);
        if (days != null) {
            irregular = days.value().path("irregular").asBoolean(false);
            closed = closedDaysOf(days.value());
            closedStatus = closed == null ? null : statusOf(claims, days, usableDays);
            sources.add(source(days));
        }

        Integer meal = null;
        Claim menu = best(claims, "menu", c -> menuMedian(c.value()) != null);
        Claim range = best(claims, "price_range", c -> rangeMid(c.value()) != null);
        if (menu != null) {
            meal = menuMedian(menu.value());
            sources.add(source(menu));
        } else if (range != null) {
            meal = rangeMid(range.value());
            sources.add(source(range));
        }

        Boolean reservation = null;
        Claim booking = best(claims, "reservation", c -> c.value().has("required"));
        if (booking != null) {
            reservation = booking.value().path("required").asBoolean();
            sources.add(source(booking));
        }
        if (admission == null && lastEntry == null && closed == null && !irregular && meal == null
                && reservation == null) {
            return VisitFacts.NONE;
        }
        return new VisitFacts(admission, lastEntry, lastEntryStatus, closed, closedStatus, irregular, meal,
                reservation, sources);
    }

    private static Claim best(List<Claim> claims, String field, Predicate<Claim> usable) {
        return claims.stream()
                .filter(c -> field.equals(c.field()) && c.rank() > 0 && usable.test(c))
                .max(Comparator.comparingInt(Claim::rank)
                        .thenComparing(Claim::observedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .orElse(null);
    }

    private static VisitFacts.Source source(Claim c) {
        return new VisitFacts.Source(c.field(), c.kind(), c.ref(), c.observedAt(), c.status());
    }

    /** 출처 없는 보강 값의 0원은 "무료라고 확인됨"이 아니라 모르는 값이라 쓰지 않는다. */
    static Integer admissionWon(Claim c) {
        JsonNode v = c.value();
        if (v.path("free").asBoolean(false)) return ENRICHED.equals(c.kind()) ? null : 0;
        if (!v.path("amount").isNumber()) return null;
        int amount = v.path("amount").asInt();
        if (amount <= 0) return null;
        Integer won = KrwRates.toWon(amount, v.path("currency").asText("KRW"));
        return won == null || won > MAX_ADMISSION_WON ? null : won;
    }

    private static boolean plausibleLastEntry(Integer minute, Integer opensAt) {
        if (minute == null) return false;
        return opensAt != null ? minute > opensAt + MIN_ENTRY_AFTER_OPEN : minute >= EARLIEST_PLAUSIBLE_LAST_ENTRY;
    }

    /** 낡지 않은 영업시간 사실 중 가장 이른 개장 시각. */
    private static Integer earliestOpening(List<Claim> claims) {
        Integer earliest = null;
        for (Claim c : claims) {
            if (!"opening_hours".equals(c.field()) || c.value().path("stale").asBoolean(false)) continue;
            for (JsonNode ranges : (Iterable<JsonNode>) () -> c.value().path("days").elements()) {
                for (JsonNode range : ranges) {
                    int open = range.path(0).asInt(-1);
                    if (open >= 0 && (earliest == null || open < earliest)) earliest = open;
                }
            }
        }
        return earliest;
    }

    /**
     * 같은 수준의 다른 출처가 다른 값을 적었으면 어느 쪽도 확정할 수 없다. 넓은 장소(마을·먹거리 골목·큰 절)에는
     * 안에 있는 가게·시설 페이지의 사실이 함께 붙어 서로 엇갈린다.
     */
    private static Status statusOf(List<Claim> claims, Claim chosen, Predicate<Claim> usable) {
        Object chosenFact = factOf(chosen);
        boolean conflicting = claims.stream().anyMatch(c -> chosen.field().equals(c.field()) && c != chosen
                && c.rank() == chosen.rank() && usable.test(c) && !chosenFact.equals(factOf(c)));
        return conflicting ? Status.ESTIMATED : chosen.status();
    }

    /** 표기(통화·라벨·관측 표시)가 달라도 쓰는 값이 같으면 같은 사실이다. */
    private static Object factOf(Claim c) {
        return switch (c.field()) {
            case "admission_fee" -> java.util.Objects.toString(admissionWon(c));
            case "last_entry" -> java.util.Objects.toString(minuteOf(c.value()));
            case "closed_days" -> java.util.Objects.toString(closedDaysOf(c.value()))
                    + c.value().path("irregular").asBoolean(false);
            default -> c.value();
        };
    }

    private static Integer minuteOf(JsonNode v) {
        if (!v.path("minute").isInt()) return null;
        int m = v.path("minute").asInt();
        return m > 0 && m < 24 * 60 ? m : null;
    }

    /** null이면 정기 휴무를 모른다. 빈 집합은 "정기 휴무 없음"이 적힌 것이다. */
    private static Set<DayOfWeek> closedDaysOf(JsonNode v) {
        Set<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
        v.path("days").forEach(d -> {
            DayOfWeek day = DAYS.get(d.asText().toLowerCase(java.util.Locale.ROOT));
            if (day != null) out.add(day);
        });
        if (!out.isEmpty()) return out;
        return v.path("none").asBoolean(false) ? Set.of() : null;
    }

    static Integer menuMedian(JsonNode v) {
        String currency = v.path("currency").asText("KRW");
        List<Integer> prices = new ArrayList<>();
        v.path("items").forEach(item -> {
            if (!item.path("price").isNumber()) return;
            int price = item.path("price").asInt();
            // 연도(2026)를 가격으로 읽은 줄은 모두 같은 값이라 가격 목록이 아니다.
            if ("KRW".equals(currency) && price >= 1900 && price <= 2100) return;
            Integer won = KrwRates.toWon(price, currency);
            if (won != null && won >= MIN_MEAL_WON && won <= MAX_MEAL_WON) prices.add(won);
        });
        if (prices.size() < MIN_MENU_ITEMS) return null;
        prices.sort(Integer::compare);
        return prices.get(prices.size() / 2);
    }

    static Integer rangeMid(JsonNode v) {
        String currency = v.path("currency").asText("KRW");
        Integer won;
        if (v.path("min").isNumber() && v.path("max").isNumber()) {
            won = KrwRates.toWon((v.path("min").asInt() + v.path("max").asInt()) / 2, currency);
        } else if (v.hasNonNull("text")) {
            String text = v.path("text").asText();
            Matcher m = AMOUNT.matcher(text);
            if (!m.find()) return null;
            String textCurrency = text.contains("¥") || text.contains("円") || text.contains("JPY") ? "JPY" : currency;
            won = KrwRates.toWon(Integer.parseInt(m.group(1).replace(",", "")), textCurrency);
        } else {
            return null;
        }
        return won == null || won < MIN_MEAL_WON || won > MAX_MEAL_WON ? null : won;
    }
}
