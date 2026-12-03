package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 경로 공급자가 다루지 않은 시설 왕복권. 교통편 확정과 독립적인 성인 기준 예상 비용이다. */
public final class AccessFares {
    private AccessFares() {}

    public record Charge(int dayNumber, long placeId, String mode, TransportRoute.Fare fare) {}

    static List<Charge> forCandidates(List<StepData> steps, List<PlaceCandidate> candidates, Integer party) {
        Map<Long, VisitFacts> facts = new HashMap<>();
        for (PlaceCandidate candidate : candidates) {
            if (candidate.visit() != null && candidate.visit().accessTicket() != null) {
                facts.put(candidate.placeId(), candidate.visit());
            }
        }
        return forTrip(steps, facts, party);
    }

    public static List<Charge> forTrip(List<StepData> steps, Map<Long, VisitFacts> facts, Integer party) {
        if (facts.isEmpty()) return List.of();
        List<Charge> charges = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            StepData visit = steps.get(i);
            Long id = placeId(visit);
            VisitFacts info = id == null ? null : facts.get(id);
            if (info == null || info.accessTicket() == null) continue;
            var ticket = info.accessTicket();
            int first = i;
            while (first > 0 && sameExcursion(steps.get(first - 1), visit, ticket, facts)) first--;
            int last = i;
            while (last + 1 < steps.size() && sameExcursion(steps.get(last + 1), visit, ticket, facts)) last++;
            i = last;
            boolean pricedSeparately = false;
            for (int index = first; index <= last; index++) {
                StepData stop = steps.get(index);
                if (Objects.equals(placeId(stop), ticket.serviceId()) && stop.estimatedCost() != null
                        && stop.estimatedCost().signum() > 0) pricedSeparately = true;
            }
            if (pricedSeparately) continue;

            // 각 스텝의 이동은 직전 장소에서 오는 구간이다. 귀로까지 확인해야 왕복권을 이중 계산하지 않는다.
            StepData outbound = last + 1 < steps.size() && steps.get(last + 1).dayNumber() == visit.dayNumber()
                    ? steps.get(last + 1) : null;
            StepData inbound = steps.get(first);
            if (directRoad(inbound) && directRoad(outbound)) continue;
            boolean paidIn = paidByRoute(inbound, ticket.mode());
            boolean paidOut = paidByRoute(outbound, ticket.mode());
            if (paidIn && paidOut) continue;
            boolean uncertain = paidIn || paidOut || party == null || party < 1;
            for (int index = first + 1; index <= last; index++) {
                if (paidByRoute(steps.get(index), ticket.mode())) uncertain = true;
            }
            var fare = TransportRoute.Fare.of(uncertain ? null : ticket.adult(), ticket.currency(),
                    TransportRoute.Fare.PERSON, "ESTIMATED", "transport_access", null, null, List.of())
                    .forParty(party, 1);
            charges.add(new Charge(visit.dayNumber(), id, ticket.mode(), fare));
        }
        return List.copyOf(charges);
    }

    private static boolean sameExcursion(StepData stop, StepData visit, VisitFacts.AccessTicket ticket,
                                          Map<Long, VisitFacts> facts) {
        Long id = placeId(stop);
        if (id == null || stop.dayNumber() != visit.dayNumber()) return false;
        var info = facts.get(id);
        return id == ticket.serviceId() || id.equals(ticket.venueId())
                || info != null && info.accessTicket() != null && info.accessTicket().serviceId() == ticket.serviceId();
    }

    private static Long placeId(StepData step) {
        return step.place() == null ? null : step.place().placeId();
    }

    private static boolean directRoad(StepData step) {
        if (step == null || step.transportationRoute() == null) return false;
        var route = step.transportationRoute();
        return "FOUND".equals(route.status()) && "ROAD_NETWORK".equals(route.basis()) && !route.legs().isEmpty()
                && route.legs().stream().allMatch(leg -> "CAR".equals(leg.mode()) || "TAXI".equals(leg.mode())
                        || "WALK".equals(leg.mode()) || "BICYCLE".equals(leg.mode()));
    }

    private static boolean paidByRoute(StepData step, String mode) {
        if (step == null || step.transportationCost() == null || step.transportationCost().signum() <= 0) return false;
        var route = step.transportationRoute();
        if (route == null || route.legs().isEmpty()) return matches(mode, step.transportationMode());
        // 자동차 연료비와 다른 승차권의 부분 합계는 무운임 페리 구간을 포함하지 않는다.
        boolean whole = route.fare() != null && route.fare().known()
                && TransportRoute.Fare.PERSON.equals(route.fare().per())
                && !route.fare().excludes().contains("UNPRICED_RIDE");
        return route.legs().stream().anyMatch(leg -> matches(mode, leg.mode()) && (whole || leg.fare() != null));
    }

    private static boolean matches(String ticket, String mode) {
        return ticket.equals(mode) || cable(ticket) && cable(mode);
    }

    private static boolean cable(String mode) {
        return "GONDOLA".equals(mode) || "CABLE".equals(mode) || "CABLE_CAR".equals(mode) || "FUNICULAR".equals(mode);
    }
}
