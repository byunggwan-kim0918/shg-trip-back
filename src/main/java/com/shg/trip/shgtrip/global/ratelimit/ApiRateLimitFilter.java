package com.shg.trip.shgtrip.global.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.response.ApiResponse;
import com.shg.trip.shgtrip.global.security.UserPrincipal;
import com.shg.trip.shgtrip.global.util.ClientIp;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 일반 API 요청 상한. 여러 서버가 같은 창을 보도록 Valkey 카운터를 쓴다.
 * 카운터를 읽지 못하면 통과시킨다. 조회를 막는 피해가 짧은 장애 동안의 초과 요청보다 크다.
 */
@Slf4j
@Component
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private static final String KEY_PREFIX = "rate:";
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration DAY = Duration.ofDays(1);
    private static final Pattern PHOTO = Pattern.compile("^/api/places/[^/]+/photo$");
    private static final Pattern CHAT_ANSWER = Pattern.compile("^/api/trip-chats/[^/]+/answers$");
    private static final Pattern STREAM = Pattern.compile("^/api/itineraries/generate/[^/]+/stream$");

    private static final RedisScript<List> HIT = new DefaultRedisScript<>("""
            local c = redis.call('INCR', KEYS[1])
            if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            return {c, redis.call('PTTL', KEYS[1])}
            """, List.class);

    private final StringRedisTemplate redisTemplate;
    private final ApiRateLimitProperties limits;
    private final AbuseSignals abuseSignals;
    private final ObjectMapper objectMapper;

    public ApiRateLimitFilter(StringRedisTemplate redisTemplate, ApiRateLimitProperties limits,
                              AbuseSignals abuseSignals, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.limits = limits;
        this.abuseSignals = abuseSignals;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/api/") || STREAM.matcher(path).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String ip = ClientIp.resolve(request);
        UserPrincipal principal = principal();
        // BFF는 브라우저 요청마다 IP를 넘긴다. 없으면 내부 호출이라 접속 주소(ALB)로 묶으면 서비스 전체가 한 상한을 나눠 쓴다.
        if (principal == null && ClientIp.forwarded(request) == null) {
            chain.doFilter(request, response);
            return;
        }

        Long retryAfter;
        if (PHOTO.matcher(path).matches()) {
            retryAfter = exceeded("photo:" + ip, limits.photoPerMinute(), MINUTE);
        } else if (principal != null) {
            retryAfter = exceeded("u:" + principal.id(), limits.userPerMinute(), MINUTE);
            if (retryAfter == null && principal.guest() && "POST".equals(request.getMethod())
                    && CHAT_ANSWER.matcher(path).matches()) {
                retryAfter = exceeded("guest-chat:" + ip, limits.guestChatPerIpDaily(), DAY);
            }
        } else {
            retryAfter = exceeded("ip:" + ip, limits.anonymousPerMinute(), MINUTE);
        }

        if (retryAfter == null) {
            chain.doFilter(request, response);
            return;
        }
        abuseSignals.recordRejection(ip);
        reject(response, retryAfter);
    }

    /** @return 상한을 넘었으면 다시 시도할 수 있을 때까지 남은 초, 아니면 null */
    private Long exceeded(String bucket, int limit, Duration window) {
        try {
            List<?> result = redisTemplate.execute(HIT, List.of(KEY_PREFIX + bucket), String.valueOf(window.toMillis()));
            if (result == null || result.size() < 2) return null;
            long count = ((Number) result.get(0)).longValue();
            long pttl = ((Number) result.get(1)).longValue();
            if (count <= limit) return null;
            return Math.max(1, (pttl + 999) / 1000);
        } catch (RuntimeException e) {
            log.debug("요청 상한 확인 실패, 통과: {}", e.getMessage());
            return null;
        }
    }

    private static UserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof UserPrincipal p ? p : null;
    }

    private void reject(HttpServletResponse response, long retryAfterSeconds) throws IOException {
        ErrorCode code = ErrorCode.RATE_LIMITED;
        response.setStatus(code.getHttpStatus().value());
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), ApiResponse.error(code, code.getMessage()));
    }
}
