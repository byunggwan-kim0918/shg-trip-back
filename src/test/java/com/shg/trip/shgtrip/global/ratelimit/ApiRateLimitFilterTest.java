package com.shg.trip.shgtrip.global.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.security.UserPrincipal;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ApiRateLimitFilterTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AbuseSignals abuse = mock(AbuseSignals.class);
    private final ApiRateLimitFilter filter =
            new ApiRateLimitFilter(redis, ApiRateLimitProperties.defaults(), abuse, new ObjectMapper());
    private final FilterChain chain = mock(FilterChain.class);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setRequestURI(path);
        req.addHeader("X-Client-Ip", "203.0.113.5");
        return req;
    }

    private void count(String key, long count, long pttl) {
        when(redis.execute(any(RedisScript.class), eq(List.of(key)), anyString())).thenReturn(List.of(count, pttl));
    }

    private static void login(long id, String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new UserPrincipal(id, role), null, List.of()));
    }

    @Test
    @DisplayName("세션별 분당 상한을 넘으면 429 + Retry-After로 막고 자동화 신호를 남긴다")
    void rejectsOverUserLimit() throws Exception {
        login(3L, "USER");
        count("rate:u:3", 241, 12_000);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(request("GET", "/api/itineraries"), res, chain);

        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isEqualTo("12");
        assertThat(res.getContentAsString()).contains("COMMON_005");
        verify(chain, never()).doFilter(any(), any());
        verify(abuse).recordRejection("203.0.113.5");
    }

    @Test
    @DisplayName("비회원 대화 답은 세션 상한 안이어도 같은 IP의 하루 상한을 따로 센다")
    void guestChatAnswersCountedPerIp() throws Exception {
        login(4L, "GUEST");
        count("rate:u:4", 1, 60_000);
        count("rate:guest-chat:203.0.113.5", 301, 3_600_000);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(request("POST", "/api/trip-chats/abc/answers"), res, chain);

        assertThat(res.getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("Valkey가 응답하지 않으면 통과시키고, 생성 스트림은 세지 않는다")
    void failsOpenAndSkipsStream() throws Exception {
        when(redis.execute(any(RedisScript.class), any(List.class), anyString())).thenThrow(new RuntimeException("down"));
        filter.doFilter(request("GET", "/api/shared/token"), new MockHttpServletResponse(), chain);
        filter.doFilter(request("GET", "/api/itineraries/generate/job/stream"), new MockHttpServletResponse(), chain);

        verify(chain, times(2)).doFilter(any(), any());
        verify(redis, times(1)).execute(any(RedisScript.class), any(List.class), anyString());
    }

    @Test
    @DisplayName("세션도 IP 헤더도 없는 내부 호출은 접속 주소(ALB) 하나로 묶지 않고 통과시킨다")
    void internalCallWithoutClientIpSkipped() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/refresh");
        req.setRequestURI("/api/auth/refresh");

        filter.doFilter(req, new MockHttpServletResponse(), chain);

        verify(chain).doFilter(any(), any());
        verify(redis, never()).execute(any(RedisScript.class), any(List.class), anyString());
    }
}
