package com.shg.trip.shgtrip.domain.routing;

import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 공급자가 요금을 주지 않은 탈 것에 공시 요금표(`routing/transit-fares.csv`) 요금을 붙인다. 나라·지역마다 다른 요금은
 * 표의 행으로만 두고 코드에는 계산 방식(FLAT·DISTANCE·BANDS)과 환승 묶음 규칙만 둔다.
 * 규칙이 없는 탈 것은 비워 두어 요금을 모르는 것으로 남긴다.
 */
public class TransitFareTable {

    /** 거리를 이만큼 늘이고 줄여도 금액이 같으면 거리 오차와 상관없는 요금이다. 경로 모양 거리와 영업 거리의 차이다. */
    static final double DISTANCE_TOLERANCE = 0.10;
    /** 거리가 없는 구간은 직선거리에 이 배수를 곱한다. */
    static final double STRAIGHT_LINE_FACTOR = 1.25;
    /** 묶음 규칙이 없을 때 이어 탄 것으로 보는 갈아타기 간격. 수도권 통합환승 기준이다. */
    static final int DEFAULT_GROUP_WINDOW_MINUTES = 30;

    enum Pricing { FLAT, DISTANCE, BANDS }

    /** 묶음 요금. DISTANCE_SUM은 가장 비싼 규칙으로 합친 거리를 한 번 매기고, MAX_FARE는 탈 것별 요금 중 큰 것만 낸다. */
    enum GroupRule { DISTANCE_SUM, MAX_FARE }

    record Rule(String country, String area, LegMode mode, Pattern operator, Pattern line, Integer routeType,
                boolean surcharge, String currency, Pricing pricing, BigDecimal amount, Integer baseMeters,
                Integer stepMeters, BigDecimal stepAmount, String bands, String group, String medium, String basis,
                LocalDate validFrom, String source) {

        int specificity() {
            return (area.contains("-") ? 8 : 0) + (operator != null ? 4 : 0) + (line != null ? 2 : 0)
                    + (routeType != null ? 1 : 0);
        }

        boolean matches(RouteLeg leg, String legArea, LocalDate day) {
            if (mode != leg.mode()) return false;
            if (area.contains("-") ? !area.equals(legArea) : legArea == null || !legArea.startsWith(country + "-")) {
                return false;
            }
            if (operator != null && (leg.operator() == null || !operator.matcher(leg.operator()).find())) return false;
            if (line != null && (leg.line() == null || !line.matcher(leg.line()).find())) return false;
            if (routeType != null && !routeType.equals(leg.routeType())) return false;
            return validFrom == null || day == null || !validFrom.isAfter(day);
        }
    }

    record Band(double maxKm, BigDecimal amount) {}

    record Group(int windowMinutes, GroupRule rule) {}

    private final List<Rule> rules;
    private final Map<String, List<Band>> bands;
    private final Map<String, Group> groups;
    private final AdminAreas areas;
    private final List<String> areaCodes;

    public TransitFareTable(List<Rule> rules, Map<String, List<Band>> bands, Map<String, Group> groups,
                            AdminAreas areas) {
        this.rules = List.copyOf(rules);
        this.bands = Map.copyOf(bands);
        this.groups = Map.copyOf(groups);
        this.areas = areas;
        Set<String> codes = new LinkedHashSet<>();
        rules.forEach(r -> codes.add(r.area()));
        this.areaCodes = List.copyOf(codes);
    }

    public static TransitFareTable empty() {
        return new TransitFareTable(List.of(), Map.of(), Map.of(), AdminAreas.empty());
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /** 요금이 비어 있는 대중교통 구간을 채운다. 공급자·공식 대조가 준 요금은 그대로 둔다. */
    public List<RouteLeg> priced(List<RouteLeg> legs) {
        if (rules.isEmpty() || legs.stream().noneMatch(l -> l.mode().isTransit() && l.fare() == null)) return legs;
        List<RouteLeg> out = new ArrayList<>(legs);
        Map<Integer, Rule> fareRules = new HashMap<>();
        Map<Integer, List<Rule>> surcharges = new HashMap<>();
        for (int n = 0; n < legs.size(); n++) {
            int i = n;
            RouteLeg leg = legs.get(i);
            if (!leg.mode().isTransit() || leg.fare() != null) continue;
            String area = areaOf(leg.from());
            LocalDate day = leg.departure() == null ? null : leg.departure().toLocalDate();
            fareRule(leg, area, day).ifPresent(r -> fareRules.put(i, r));
            // 특급 요금은 가장 구체적인 행 하나만 더한다. 나라 행과 노선 행이 함께 맞으면 노선 행이다.
            rules.stream().filter(r -> r.surcharge() && r.matches(leg, area, day))
                    .max(Comparator.comparingInt(Rule::specificity))
                    .ifPresent(r -> surcharges.put(i, List.of(r)));
        }
        for (List<Integer> group : groups(legs, fareRules)) {
            Optional<Priced> fare = groupFare(group, legs, fareRules);
            if (fare.isEmpty()) continue;
            for (int k = 0; k < group.size(); k++) {
                int i = group.get(k);
                BigDecimal amount = k == 0 ? fare.get().amount() : BigDecimal.ZERO;
                Fare.Kind kind = fare.get().kind();
                boolean whole = true;
                for (Rule s : surcharges.getOrDefault(i, List.of())) {
                    Optional<Priced> add = price(s, metersOf(legs.get(i)));
                    // 특급 요금을 못 매기면 운임만 남긴 금액이 그 탈 것 요금이 아니라 모르는 것으로 둔다.
                    if (add.isEmpty() || !s.currency().equals(fare.get().currency())) {
                        whole = false;
                        break;
                    }
                    amount = amount.add(add.get().amount());
                    kind = weaker(kind, add.get().kind());
                }
                if (!whole) continue;
                out.set(i, legs.get(i).withFare(new Fare(amount, fare.get().currency(), kind, fare.get().source())));
            }
        }
        return out;
    }

    private record Priced(BigDecimal amount, String currency, Fare.Kind kind, String source) {}

    private Optional<Rule> fareRule(RouteLeg leg, String area, LocalDate day) {
        return rules.stream().filter(r -> !r.surcharge() && r.matches(leg, area, day))
                .max(Comparator.comparingInt(Rule::specificity)
                        .thenComparing(r -> r.validFrom() == null ? LocalDate.MIN : r.validFrom()));
    }

    /**
     * 같은 묶음 규칙으로 이어 탄 구간끼리 묶는다. 사이의 도보 구간은 건너뛴다. 공급자가 요금을 준 탈 것은 다른 요금 체계라
     * 묶음을 끊는다.
     */
    private List<List<Integer>> groups(List<RouteLeg> legs, Map<Integer, Rule> fareRules) {
        List<List<Integer>> out = new ArrayList<>();
        List<Integer> current = null;
        Rule last = null;
        for (int i = 0; i < legs.size(); i++) {
            Rule r = fareRules.get(i);
            if (r == null) {
                if (legs.get(i).mode().isTransit()) {
                    current = null;
                    last = null;
                }
                continue;
            }
            boolean joins = current != null && r.group() != null && r.group().equals(last.group())
                    && r.currency().equals(last.currency())
                    && gapMinutes(legs.get(current.getLast()), legs.get(i)) <= windowOf(r.group());
            if (!joins) {
                current = new ArrayList<>();
                out.add(current);
            }
            current.add(i);
            last = r;
        }
        return out;
    }

    private int windowOf(String group) {
        Group g = groups.get(group);
        return g == null ? DEFAULT_GROUP_WINDOW_MINUTES : g.windowMinutes();
    }

    private static long gapMinutes(RouteLeg before, RouteLeg after) {
        if (before.arrival() == null || after.departure() == null) return Long.MAX_VALUE;
        return Duration.between(before.arrival(), after.departure()).toMinutes();
    }

    private Optional<Priced> groupFare(List<Integer> group, List<RouteLeg> legs, Map<Integer, Rule> fareRules) {
        Rule first = fareRules.get(group.getFirst());
        Group g = first.group() == null ? null : groups.get(first.group());
        if (g != null && g.rule() == GroupRule.MAX_FARE) {
            Priced max = null;
            for (int i : group) {
                Optional<Priced> p = price(fareRules.get(i), metersOf(legs.get(i)));
                if (p.isEmpty()) return Optional.empty();
                if (max == null || p.get().amount().compareTo(max.amount()) > 0) {
                    max = new Priced(p.get().amount(), p.get().currency(), weaker(max == null ? p.get().kind()
                            : max.kind(), p.get().kind()), p.get().source());
                }
            }
            return Optional.ofNullable(max);
        }
        int meters = group.stream().mapToInt(i -> metersOf(legs.get(i))).sum();
        Rule dominant = group.stream().map(fareRules::get)
                .max(Comparator.comparing(r -> price(r, 0).map(Priced::amount).orElse(BigDecimal.ZERO))).orElseThrow();
        return price(dominant, meters);
    }

    Optional<Priced> price(Rule r, int meters) {
        Optional<BigDecimal> at = amountAt(r, meters);
        if (at.isEmpty()) return Optional.empty();
        boolean distanceFree = amountAt(r, (int) Math.round(meters * (1 - DISTANCE_TOLERANCE))).equals(at)
                && amountAt(r, (int) Math.round(meters * (1 + DISTANCE_TOLERANCE))).equals(at);
        Fare.Kind kind = "OFFICIAL_TABLE".equals(r.basis()) && distanceFree ? Fare.Kind.TICKET_TABLE
                : Fare.Kind.TICKET_ESTIMATE;
        return Optional.of(new Priced(at.get(), r.currency(), kind, r.source()));
    }

    private Optional<BigDecimal> amountAt(Rule r, int meters) {
        return switch (r.pricing()) {
            case FLAT -> Optional.of(r.amount());
            case DISTANCE -> {
                int over = Math.max(0, meters - r.baseMeters());
                long steps = r.stepMeters() == null || r.stepMeters() <= 0 ? 0 : (over + r.stepMeters() - 1L) / r.stepMeters();
                yield Optional.of(r.amount().add(r.stepAmount().multiply(BigDecimal.valueOf(steps))));
            }
            case BANDS -> {
                double km = meters / 1000.0;
                yield bands.getOrDefault(r.bands(), List.of()).stream().filter(b -> km <= b.maxKm())
                        .min(Comparator.comparingDouble(Band::maxKm)).map(Band::amount);
            }
        };
    }

    private static Fare.Kind weaker(Fare.Kind a, Fare.Kind b) {
        return a == Fare.Kind.TICKET_ESTIMATE || b == Fare.Kind.TICKET_ESTIMATE ? Fare.Kind.TICKET_ESTIMATE : a;
    }

    static int metersOf(RouteLeg leg) {
        if (leg.distanceMeters() != null) return leg.distanceMeters();
        if (leg.from() == null || leg.to() == null) return 0;
        return (int) Math.round(GeoUtils.haversine(leg.from().lat(), leg.from().lng(), leg.to().lat(), leg.to().lng())
                * 1000 * STRAIGHT_LINE_FACTOR);
    }

    /** 표에 적힌 구역 중 이 좌표가 드는 곳. 나라 행만 있는 나라는 그 나라 코드를 앞에 붙인 구역 코드로 판정한다. */
    private String areaOf(GeoPoint p) {
        if (p == null) return null;
        for (String code : areaCodes) {
            if (code.contains("-") && areas.contains(code, p)) return code;
        }
        for (String code : areaCodes) {
            if (!code.contains("-") && areas.contains(code, p)) return code + "-";
        }
        return null;
    }

    /**
     * 열: country,area,mode,operator,line,route_type,component,currency,pricing,amount,base_meters,step_meters,
     * step_amount,bands,group,medium,basis,valid_from,source.
     */
    public static List<Rule> readRules(InputStream in) {
        List<Rule> out = new ArrayList<>();
        for (List<String> c : rows(in)) {
            out.add(new Rule(c.get(0), c.get(1), LegMode.valueOf(c.get(2)), pattern(c.get(3)), pattern(c.get(4)),
                    c.get(5).isBlank() ? null : Integer.valueOf(c.get(5)), "SURCHARGE".equals(c.get(6)), c.get(7),
                    Pricing.valueOf(c.get(8)), decimal(c.get(9)), integer(c.get(10)), integer(c.get(11)),
                    decimal(c.get(12)), blank(c.get(13)), blank(c.get(14)), blank(c.get(15)), c.get(16),
                    c.get(17).isBlank() ? null : LocalDate.parse(c.get(17)), c.get(18)));
        }
        return out;
    }

    /** 열: table,max_km,amount,currency,source. */
    public static Map<String, List<Band>> readBands(InputStream in) {
        Map<String, List<Band>> out = new HashMap<>();
        for (List<String> c : rows(in)) {
            out.computeIfAbsent(c.get(0), k -> new ArrayList<>())
                    .add(new Band(Double.parseDouble(c.get(1)), new BigDecimal(c.get(2))));
        }
        return out;
    }

    /** 열: group,window_minutes,rule. */
    public static Map<String, Group> readGroups(InputStream in) {
        Map<String, Group> out = new HashMap<>();
        for (List<String> c : rows(in)) {
            out.put(c.get(0), new Group(Integer.parseInt(c.get(1)), GroupRule.valueOf(c.get(2))));
        }
        return out;
    }

    private static Pattern pattern(String s) {
        return s == null || s.isBlank() ? null : Pattern.compile(s);
    }

    private static BigDecimal decimal(String s) {
        return s == null || s.isBlank() ? null : new BigDecimal(s);
    }

    private static Integer integer(String s) {
        return s == null || s.isBlank() ? null : Integer.valueOf(s);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static List<List<String>> rows(InputStream in) {
        List<List<String>> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            r.readLine();
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.isBlank() && !line.startsWith("#")) out.add(TaxiFareTable.split(line));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }
}
