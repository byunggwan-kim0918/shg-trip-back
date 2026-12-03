package com.shg.trip.shgtrip.domain.planning.dto;

/**
 * 장소 비용(입장료·식사·숙박)의 근거. 화면은 CONFIRMED만 확정 금액으로 보이고, UNKNOWN은 합계에 넣지 않고 "미확인"으로 센다.
 */
public enum CostBasis {
    /** 공식·관광기관·공개 데이터가 준 금액(무료 포함). */
    CONFIRMED,
    /** 참고 출처·메뉴 가격·유형 기본값으로 만든 추정. */
    ESTIMATED,
    /** 금액을 모른다. 0원으로 두지 않는다. */
    UNKNOWN
}
