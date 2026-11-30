package com.shg.trip.shgtrip.domain.planning.dto;

import java.time.OffsetDateTime;

/**
 * @param guest           비회원이면 true. 회원은 생성 총횟수 제한이 없다
 * @param used            비회원이 성공한 누적 생성 수. 회원은 0
 * @param limit           비회원 누적 한도. 회원은 null
 * @param remaining       비회원이 더 만들 수 있는 수(진행 중 예약 제외). 회원은 null
 * @param blockedUntil    입력 검증 반복 실패로 차단된 경우 해제 시각. 차단 아니면 null
 * @param unbilledUsed    24시간 창에서 횟수를 쓰지 않고 끝난 생성 수(판정 거부)
 * @param unbilledLimit   24시간 미차감 한도. 닿으면 창이 끝날 때까지 생성을 막는다
 * @param unbilledResetAt 미차감 창 리셋 시각. 사용 이력 없으면 null
 * @param nextAllowedAt   연속 요청 간격 때문에 다음 생성을 요청할 수 있는 시각. 바로 가능하면 null
 */
public record GenerationQuotaResponse(
        boolean guest,
        int used,
        Integer limit,
        Integer remaining,
        OffsetDateTime blockedUntil,
        int unbilledUsed,
        int unbilledLimit,
        OffsetDateTime unbilledResetAt,
        OffsetDateTime nextAllowedAt
) {
    public static GenerationQuotaResponse member(OffsetDateTime blockedUntil, int unbilledUsed, int unbilledLimit,
                                                 OffsetDateTime unbilledResetAt, OffsetDateTime nextAllowedAt) {
        return new GenerationQuotaResponse(false, 0, null, null, blockedUntil, unbilledUsed, unbilledLimit,
                unbilledResetAt, nextAllowedAt);
    }

    public static GenerationQuotaResponse guest(int used, int limit, int remaining, OffsetDateTime blockedUntil,
                                                int unbilledUsed, int unbilledLimit, OffsetDateTime unbilledResetAt,
                                                OffsetDateTime nextAllowedAt) {
        return new GenerationQuotaResponse(true, used, limit, remaining, blockedUntil, unbilledUsed, unbilledLimit,
                unbilledResetAt, nextAllowedAt);
    }
}
