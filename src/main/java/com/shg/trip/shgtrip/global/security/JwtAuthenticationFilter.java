package com.shg.trip.shgtrip.global.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;
    private final LoginSessions sessions;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String bearer = request.getHeader("Authorization");
        if (bearer != null && bearer.startsWith("Bearer ")) {
            try {
                Claims claims = jwtTokenProvider.getClaims(bearer.substring(7));
                String id = claims.get("sid", String.class);
                // 구판 JWT는 갱신 경로에서 기존 refresh 토큰을 확인한 뒤 세션에 연결한다.
                if (id != null) {
                    Authentication auth = jwtTokenProvider.getAuthentication(claims);
                    if (auth.getPrincipal() instanceof UserPrincipal user && sessions.active(user.id(), id)) {
                        request.setAttribute(LoginSessions.REQUEST_SESSION, id);
                        SecurityContextHolder.getContext().setAuthentication(auth);
                    }
                }
            } catch (JwtException | IllegalArgumentException ignored) {
                // 만료·형식 오류는 미인증으로 처리한다. 원문과 파서의 예외 메시지는 보관하지 않는다.
            } catch (DataAccessException unavailable) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
