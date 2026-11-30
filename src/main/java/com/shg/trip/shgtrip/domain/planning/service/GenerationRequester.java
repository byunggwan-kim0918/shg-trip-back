package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.global.security.UserPrincipal;

/**
 * 생성을 요청한 사람. 입장 제한(비회원 누적 횟수·IP 상한)을 고르는 데 쓴다.
 *
 * @param clientIp BFF가 넘긴 브라우저 IP. 모르면 null
 */
public record GenerationRequester(Long userId, boolean guest, String clientIp) {

    public static GenerationRequester of(UserPrincipal principal, String clientIp) {
        return new GenerationRequester(principal.id(), principal.guest(), clientIp);
    }
}
