package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.planning.dto.CostBasis;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;

import java.math.BigDecimal;
import java.util.List;

import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning.*;

/** 스텝 예상 비용과 그 근거. 입장료를 모르면 0원으로 두지 않고 미확인으로 남긴다. */
final class CostEstimator {

    private CostEstimator() {
    }

    /** @param won 한 사람(숙소는 1실) 원화. 근거가 UNKNOWN이면 null */
    record Estimate(BigDecimal won, CostBasis basis) {
        static final Estimate NONE = new Estimate(BigDecimal.ZERO, null);
    }

    static Estimate estimate(PlaceCandidate c) {
        String category = costCategory(c);
        Integer pl = c.priceLevel();
        VisitFacts visit = c.visit();
        return switch (category) {
            case "DINING" -> visit != null && visit.mealWon() != null
                    ? new Estimate(BigDecimal.valueOf(visit.mealWon()), CostBasis.ESTIMATED)
                    : new Estimate(BigDecimal.valueOf(pl != null ? pl * DINING_WON_PER_PRICE_LEVEL : DINING_DEFAULT_WON),
                    CostBasis.ESTIMATED);
            case "CAFE" -> new Estimate(BigDecimal.valueOf(pl != null ? pl * CAFE_WON_PER_PRICE_LEVEL : CAFE_DEFAULT_WON),
                    CostBasis.ESTIMATED);
            case "ATTRACTION" -> admission(c, visit);
            case "LODGING" -> new Estimate(BigDecimal.valueOf(estimateLodgingCost(c, pl)), CostBasis.ESTIMATED);
            default -> Estimate.NONE; // TRANSIT_HUB/OTHER는 스텝 비용 개념 없음
        };
    }

    /** 입장료를 받지 않는 야외·거리·시장. 출처 없는 보강 0원이어도 무료로 보는 것은 이 유형뿐이다. */
    private static boolean freeToEnter(PlaceCandidate c) {
        if (DayTiming.isOpenSpace(c.name(), c.category())) return true;
        String subType = CandidateTraits.subTypeOf(c);
        return "street".equals(subType) || "market".equals(subType);
    }

    /** 카테고리가 총칭(교통·공공기관)이어도 관광 역할로 넣은 곳은 입장료를 따진다. 아니면 비용이 0원으로 숨는다. */
    static String categoryForItinerary(PlaceCandidate c) {
        return "LODGING".equals(c.placeRole()) && !"LODGING".equals(PlaceCategoryConstants.majorCategory(c.category()))
                ? "Travel and Transportation > Lodging" : c.category();
    }

    private static String costCategory(PlaceCandidate c) {
        if ("LODGING".equals(c.placeRole())) return "LODGING";
        String major = PlaceCategoryConstants.majorCategory(c.category());
        if (c.visit() != null && Boolean.TRUE.equals(c.visit().regularMeal()) && c.mealEligible()) return "DINING";
        boolean noCostConcept = !List.of("DINING", "CAFE", "ATTRACTION", "LODGING").contains(major);
        return noCostConcept && CandidatePolicy.roleOf(c).isVisit() ? "ATTRACTION" : major;
    }

    /**
     * 장소 사실의 입장료가 우선이다. 사실을 읽지 않은 후보(저장된 일정 다시 보기)만 places의 보강 값을 추정으로 쓴다.
     * 야외 장소는 입장료가 없는 곳이라 0원 추정이고, 그 밖에 모르는 입장료는 미확인이다.
     */
    private static Estimate admission(PlaceCandidate c, VisitFacts visit) {
        if (visit != null && visit.admission() != null) {
            CostBasis basis = visit.admission().status() == VisitFacts.Status.CONFIRMED
                    ? CostBasis.CONFIRMED : CostBasis.ESTIMATED;
            return new Estimate(BigDecimal.valueOf(visit.admission().won()), basis);
        }
        if (freeToEnter(c)) return new Estimate(BigDecimal.ZERO, CostBasis.ESTIMATED);
        if (visit == null && c.admissionFee() != null && c.admissionFee() > 0) {
            return new Estimate(BigDecimal.valueOf(c.admissionFee()), CostBasis.ESTIMATED);
        }
        if (c.priceLevel() != null) {
            return new Estimate(BigDecimal.valueOf(PAID_ATTRACTION_DEFAULT_WON), CostBasis.ESTIMATED);
        }
        return new Estimate(null, CostBasis.UNKNOWN);
    }

    /** 숙소 1박 추정가: priceLevel 우선, 없으면 유형(hostel/resort/그 외)별 기본값. 유형은 보강 속성 우선. */
    private static long estimateLodgingCost(PlaceCandidate c, Integer priceLevel) {
        if (priceLevel != null) return priceLevel * LODGING_WON_PER_PRICE_LEVEL;
        String type = c.attributes() == null ? null : c.attributes().lodgingType();
        if (type != null && !"OTHER".equals(type)) {
            return switch (type) {
                case "HOSTEL", "GUESTHOUSE" -> LODGING_HOSTEL_DEFAULT_WON;
                case "RESORT" -> LODGING_RESORT_DEFAULT_WON;
                default -> LODGING_HOTEL_DEFAULT_WON;
            };
        }
        String lower = c.category() == null ? "" : c.category().toLowerCase();
        if (PlaceCategoryConstants.isDormLodging(c.name(), c.category(), List.of()) || lower.contains("guest")) return LODGING_HOSTEL_DEFAULT_WON;
        if (lower.contains("resort") || lower.contains("pool villa") || lower.contains("villa")) {
            return LODGING_RESORT_DEFAULT_WON;
        }
        return LODGING_HOTEL_DEFAULT_WON;
    }
}
