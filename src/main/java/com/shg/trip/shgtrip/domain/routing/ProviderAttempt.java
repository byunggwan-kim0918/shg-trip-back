package com.shg.trip.shgtrip.domain.routing;

/**
 * 엔진이 공급자 하나에 물어본 결과. 왜 그 결과가 나왔는지 추적하는 데 쓴다.
 *
 * @param dataVersion 답을 낸 데이터의 판. 조회하는 동안 판이 바뀌었거나 모르면 null이다
 */
public record ProviderAttempt(String providerId, RouteStatus status, String reason, boolean fromCache,
                              String dataVersion, @com.fasterxml.jackson.annotation.JsonIgnore Origin origin) {

    /** 실행 중에만 알 수 있는 호출 근거. 이전 형식의 결과로는 발송을 증명하지 않는다. */
    public enum Origin { CACHE, NOT_SENT, CALLED, SHARED, ABORTED, UNKNOWN }

    public ProviderAttempt {
        if (fromCache) origin = Origin.CACHE;
        else if (origin == null) origin = Origin.UNKNOWN;
    }

    public ProviderAttempt(String providerId, RouteStatus status, String reason, boolean fromCache, String dataVersion) {
        this(providerId, status, reason, fromCache, dataVersion, Origin.UNKNOWN);
    }

    public boolean completedCall() {
        return origin == Origin.CALLED || origin == Origin.SHARED;
    }

    public ProviderAttempt(String providerId, RouteStatus status, String reason, boolean fromCache) {
        this(providerId, status, reason, fromCache, null);
    }
}
