package com.shg.trip.shgtrip.domain.routing;

/**
 * 경로 공급자 어댑터. 공급자 응답을 공통 모델로 바꾸고 상태를 구분하는 일만 한다.
 * 캐시·호출 한도·공급자 순서는 {@link RouteEngine}이 맡는다.
 */
public interface RouteProvider {

    String id();

    RoutingProperties.ProviderSettings settings();

    /**
     * 예외를 던지지 않는다. 통신 실패는 UNAVAILABLE로 돌려준다.
     */
    RouteResult route(RouteQuery query);

    /** 실제 출발지부터 목적지까지 도착 마감으로 역방향 탐색할 수 있는지. */
    default boolean supportsArriveBy() {
        return false;
    }

    /** 실시간 갱신을 그래프 판으로 확인할 수 없는 공급자는 요청 간 캐시를 건너뛴다. */
    default boolean bypassRouteCache() {
        return false;
    }

    /** 응답을 낸 데이터의 판(그래프 빌드 시각 등). 판이 바뀌면 캐시를 새로 채운다. 모르면 null이다. */
    default String dataVersion() {
        return null;
    }
}
