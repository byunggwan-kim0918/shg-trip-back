package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 한 구간에서 실제로 갈 수 있는 수단 후보 중 여행자에게 맞는 것을 고른다. 시간·기다림·갈아타기·걷기와 일행 전체 요금을
 * 한 사람이 느끼는 분으로 바꿔 더한 값(일반화 비용)이 가장 작은 후보다. 요금은 하루 예산에서 잡은 시간 가치로 분으로 바꾼다.
 * 갈 수 없는 후보·예산 몫을 넘는 후보·예산이 있는데 요금을 모르는 차 후보는 고르지 않는다.
 */
final class ModeChooser {

    /** 예산을 모를 때 한 사람 1분의 값(원). 국내 여가 통행 시간 가치 수준이다. */
    static final double DEFAULT_WON_PER_MINUTE = 250;
    /** 한 사람 하루 예산을 이 활동 시간(분)으로 나눈 값이 1분의 값이다. 하루 예산 10만 원이면 1분 약 170원이다. */
    static final double ACTIVE_MINUTES_PER_DAY = 600;
    /** 시간 가치 하한·상한(원/분). 예산이 아주 적거나 많아도 한쪽 수단만 고르지 않게 한다. */
    static final double MIN_WON_PER_MINUTE = 60;
    static final double MAX_WON_PER_MINUTE = 600;
    /** 갈아타기 한 번의 부담(분). 짐·느린 동행이면 더 크다. */
    static final int TRANSFER_MINUTES = 10;
    static final int TRANSFER_MINUTES_BURDENED = 18;
    /** 이만큼 넘는 걷기부터 부담으로 센다(분)와 그 배수. */
    static final int WALK_COMFORT_MINUTES = 15;
    static final int WALK_COMFORT_MINUTES_BURDENED = 8;
    static final double WALK_WEIGHT = 1.0;
    static final double WALK_WEIGHT_BURDENED = 2.0;
    /** 기다림은 타고 가는 시간보다 길게 느낀다. */
    static final double WAIT_WEIGHT = 1.5;
    /** 출발 허브로 가는 구간처럼 늦으면 안 되는 구간은 시간을 이만큼 무겁게 본다. */
    static final double TIME_CRITICAL_WEIGHT = 1.5;
    /** 일반화 비용이 이만큼(분) 안으로 비슷하면 돈이 덜 드는 후보를 고른다. 추정 오차 안의 차이로 차를 타지 않게 한다. */
    static final double MIN_ADVANTAGE_MINUTES = 5;
    /** 택시를 부르거나 잡아 타기까지 드는 시간(분). 경로 시간에는 들어 있지 않다. */
    static final int TAXI_PICKUP_MINUTES = 5;

    /**
     * 구간을 가는 여행자 조건.
     *
     * @param partySize     여행 인원. 모르면 1명으로 본다
     * @param dayBudgetWon  하루 예산(원, 일행 전체). 없으면 null
     * @param extraCapWon   대중교통보다 일행 전체로 더 내도 되는 상한(원). 상한이 없으면 Long.MAX_VALUE
     * @param burdened      짐을 들었거나 느린 동행(가족·고령)이라 걷기·갈아타기가 무겁다
     * @param timeCritical  늦으면 안 되는 구간(출발 허브로 가는 구간)
     * @param prefersTaxi   여행 이동 방법이 택시다. 택시 구간을 대중교통과 견주지 않고 가까운 도보와만 견준다
     */
    record Traveler(Integer partySize, BigDecimal dayBudgetWon, long extraCapWon, boolean burdened,
                    boolean timeCritical, boolean prefersTaxi) {

        int party() {
            return partySize == null || partySize < 1 ? 1 : partySize;
        }

        double wonPerMinute() {
            if (dayBudgetWon == null || dayBudgetWon.signum() <= 0) return DEFAULT_WON_PER_MINUTE;
            double perPerson = dayBudgetWon.doubleValue() / party();
            return Math.max(MIN_WON_PER_MINUTE, Math.min(MAX_WON_PER_MINUTE, perPerson / ACTIVE_MINUTES_PER_DAY));
        }
    }

    /**
     * 후보 하나.
     *
     * @param mode       TRANSIT·TAXI·WALK
     * @param seats      차 한 대에 타는 인원. 사람마다 내는 요금이면 1
     * @param fallbackWon 요금을 모를 때 견주기에만 쓰는 거리 추정 요금(한 단위). 없으면 null
     */
    record Candidate(String mode, TransportLeg leg, int seats, BigDecimal fallbackWon) {}

    record Decision(Candidate chosen, List<String> reasons, List<TransportRoute.Option> alternatives) {}

    private record Scored(Candidate c, double cost, BigDecimal partyWon, boolean fareKnown, String excluded) {}

    private ModeChooser() {
    }

    /** @param candidates 첫 후보가 원래 물은 수단이다. 고를 수 있는 후보가 없으면 그것을 고른다 */
    static Decision choose(List<Candidate> candidates, Traveler t) {
        Candidate base = candidates.getFirst();
        BigDecimal baseWon = partyWon(base, t).won();
        List<Scored> scored = new ArrayList<>();
        for (Candidate c : candidates) scored.add(score(c, t, baseWon, false));
        Scored first = scored.getFirst();
        Scored lowest = scored.stream().filter(s -> s.excluded() == null)
                .min(Comparator.comparingDouble(Scored::cost)).orElse(first);
        Scored best = lowest.excluded() != null ? lowest : scored.stream()
                .filter(s -> s.excluded() == null && s.cost() - lowest.cost() < MIN_ADVANTAGE_MINUTES)
                .min(Comparator.comparing((Scored s) -> s.partyWon() == null ? BigDecimal.valueOf(Long.MAX_VALUE)
                        : s.partyWon()).thenComparingDouble(Scored::cost)).orElse(lowest);
        List<TransportRoute.Option> others = new ArrayList<>();
        for (Scored s : scored) {
            if (s == best) continue;
            others.add(new TransportRoute.Option(s.c().mode(), s.c().leg().durationMin(), transfers(s.c().leg()),
                    walkMinutes(s.c().leg()), s.fareKnown() ? s.partyWon() : null, fareBasis(s.c().leg()),
                    s.excluded() != null ? s.excluded() : whyNot(s, best)));
        }
        return new Decision(best.c(), reasons(best, scored, t), others);
    }

    /** @param screening 거리 추정 후보를 미리 보는 중. 요금을 모른다는 이유로 빼지 않는다 */
    private static Scored score(Candidate c, Traveler t, BigDecimal baseWon, boolean screening) {
        TransportLeg leg = c.leg();
        int transfers = transfers(leg);
        int walk = walkMinutes(leg);
        int wait = leg.route() == null || leg.route().waitMinutes() == null ? 0 : leg.route().waitMinutes();
        double minutes = (leg.durationMin() - wait) + wait * WAIT_WEIGHT
                + ("TAXI".equals(c.mode()) ? TAXI_PICKUP_MINUTES * WAIT_WEIGHT : 0);
        if (t.timeCritical()) minutes *= TIME_CRITICAL_WEIGHT;
        minutes += transfers * (t.burdened() ? TRANSFER_MINUTES_BURDENED : TRANSFER_MINUTES);
        int comfort = t.burdened() ? WALK_COMFORT_MINUTES_BURDENED : WALK_COMFORT_MINUTES;
        minutes += Math.max(0, walk - comfort) * (t.burdened() ? WALK_WEIGHT_BURDENED : WALK_WEIGHT);
        Won won = partyWon(c, t);
        String excluded = null;
        if (leg.unreachable()) excluded = "NO_SERVICE";
        boolean vehicle = c.seats() > 1;
        if (vehicle && !won.known() && !screening && t.extraCapWon() != Long.MAX_VALUE) excluded = "FARE_UNKNOWN";
        BigDecimal priced = won.won() != null ? won.won() : c.fallbackWon() == null ? null
                : c.fallbackWon().multiply(BigDecimal.valueOf(units(t.party(), c.seats())));
        if (vehicle && priced != null && t.extraCapWon() != Long.MAX_VALUE) {
            BigDecimal extra = priced.subtract(baseWon == null ? BigDecimal.ZERO : baseWon);
            if (extra.compareTo(BigDecimal.valueOf(t.extraCapWon())) > 0) excluded = "OVER_BUDGET";
        }
        if (priced != null) minutes += priced.doubleValue() / t.party() / t.wonPerMinute();
        return new Scored(c, minutes, priced, won.known(), excluded);
    }

    private record Won(BigDecimal won, boolean known) {}

    /**
     * 일행 전체 원화 요금. 일부 탈 것만 요금을 알면 아는 금액을 하한으로 비용에 쓰되 요금을 안다고 하지 않는다. 시간 요금처럼
     * 금액에 넣지 못한 항목만 있는 요금은 안다고 본다.
     */
    private static Won partyWon(Candidate c, Traveler t) {
        TransportRoute.Fare f = c.leg().route() == null ? null : c.leg().route().fare();
        if (f == null || !f.known()) return new Won(null, false);
        BigDecimal won = f.forParty(t.party(), Math.max(1, c.seats())).totalWon();
        return new Won(won, won != null && !f.excludes().contains(PARTIAL));
    }

    /** 일부 탈 것만 요금을 아는 대중교통 요금의 빠진 항목. */
    static final String PARTIAL = "UNPRICED_RIDE";

    private static int units(int party, int seats) {
        return seats <= 1 ? party : (party + seats - 1) / seats;
    }

    static int transfers(TransportLeg leg) {
        return leg.route() == null || leg.route().transfers() == null ? 0 : leg.route().transfers();
    }

    static int walkMinutes(TransportLeg leg) {
        if (leg.route() == null) return "WALK".equals(leg.mode()) ? leg.durationMin() : 0;
        if ("WALK".equals(leg.mode()) && leg.route().legs().isEmpty()) return leg.durationMin();
        return leg.route().legs().stream().filter(l -> "WALK".equals(l.mode()))
                .mapToInt(TransportRoute.Leg::minutes).sum();
    }

    private static String fareBasis(TransportLeg leg) {
        TransportRoute.Fare f = leg.route() == null ? null : leg.route().fare();
        return f == null ? TransportRoute.Fare.UNKNOWN : f.basis();
    }

    private static String whyNot(Scored s, Scored best) {
        TransportLeg a = s.c().leg();
        TransportLeg b = best.c().leg();
        if (a.durationMin() > b.durationMin() + MIN_ADVANTAGE_MINUTES) return "SLOWER";
        if (s.partyWon() != null && best.partyWon() != null && s.partyWon().compareTo(best.partyWon()) > 0) {
            return "COSTLIER";
        }
        if (walkMinutes(a) > walkMinutes(b)) return "MORE_WALKING";
        if (transfers(a) > transfers(b)) return "MORE_TRANSFERS";
        return "HIGHER_BURDEN";
    }

    private static List<String> reasons(Scored best, List<Scored> all, Traveler t) {
        List<String> out = new ArrayList<>();
        List<Scored> rivals = all.stream().filter(s -> s != best && s.excluded() == null).toList();
        if (rivals.isEmpty()) {
            out.add(all.size() > 1 ? "ONLY_FEASIBLE" : "ONLY_OPTION");
            return out;
        }
        TransportLeg b = best.c().leg();
        boolean fastest = rivals.stream().allMatch(s -> s.c().leg().durationMin() >= b.durationMin());
        boolean cheapest = best.partyWon() != null && rivals.stream()
                .allMatch(s -> s.partyWon() == null || s.partyWon().compareTo(best.partyWon()) >= 0);
        if ("WALK".equals(best.c().mode())) out.add("SHORT_WALK");
        if (fastest) out.add("FASTEST");
        if (cheapest) out.add("CHEAPEST");
        if (rivals.stream().allMatch(s -> walkMinutes(s.c().leg()) > walkMinutes(b))) out.add("LESS_WALKING");
        if (rivals.stream().allMatch(s -> transfers(s.c().leg()) > transfers(b))) out.add("FEWER_TRANSFERS");
        if (t.burdened() && best.c().seats() > 1) out.add("LUGGAGE_OR_COMPANION");
        if (t.party() >= 3 && best.c().seats() > 1) out.add("PARTY_SHARES_VEHICLE");
        if (t.timeCritical() && fastest) out.add("TIME_CRITICAL");
        if (out.isEmpty()) out.add("BEST_BALANCE");
        return out;
    }

    /**
     * 견주기 전에 다른 수단이 이길 여지가 있는지 거리 추정만으로 본다. 여지가 없으면 그 경로를 묻지 않는다. 처음 물은 수단을
     * 고를 수 없으면(그 시각 운행 없음·예산 몫 초과·예산이 있는데 차 요금을 모름) 늘 묻는다.
     */
    static boolean worthAsking(Candidate base, Candidate guess, Traveler t) {
        BigDecimal baseWon = partyWon(base, t).won();
        Scored b = score(base, t, baseWon, false);
        Scored g = score(guess, t, baseWon, true);
        if (g.excluded() != null) return false;
        return b.excluded() != null || g.cost() + MIN_ADVANTAGE_MINUTES < b.cost();
    }
}
