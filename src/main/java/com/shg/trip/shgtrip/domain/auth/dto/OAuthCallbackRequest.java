package com.shg.trip.shgtrip.domain.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record OAuthCallbackRequest(
        @NotBlank String provider,
        @NotBlank String code,
        // 로그인 전 쓰던 비회원의 refresh 토큰. 있으면 그 비회원의 일정·대화를 이 회원으로 옮긴다.
        @Size(max = 512) String guestRefreshToken
) {
    public OAuthCallbackRequest(String provider, String code) {
        this(provider, code, null);
    }
}
