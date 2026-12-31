package com.shg.trip.shgtrip.global.security;

import com.shg.trip.shgtrip.global.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.*;

class LoginSessionsTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JwtProperties policy = new JwtProperties(Base64.getUrlEncoder().encodeToString(new byte[32]),
            1_800_000L, 604_800_000L, Duration.ofDays(30));
    private final LoginSessions sessions = new LoginSessions(redis, policy);

    @Test
    void memberLimitDefaultsToThirtyDaysAndAcceptsAShorterPolicy() {
        var config = new MapConfigurationPropertySource(Map.of("jwt.secret", "placeholder",
                "jwt.access-expiration", "1800000", "jwt.refresh-expiration", "604800000"));
        assertThat(new Binder(config).bind("jwt", JwtProperties.class).get().memberMaxLifetime())
                .isEqualTo(Duration.ofDays(30));
        config.put("jwt.member-max-lifetime", "3d");
        assertThat(new Binder(config).bind("jwt", JwtProperties.class).get().memberMaxLifetime())
                .isEqualTo(Duration.ofDays(3));
    }

    @Test
    void configurationCannotExtendAnyMemberDeadline() {
        long access = policy.accessExpiration();
        long refresh = policy.refreshExpiration();
        Duration lifetime = policy.memberMaxLifetime();
        assertAll(
                () -> assertThatThrownBy(() -> new JwtProperties("test", access + 1, refresh, lifetime))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("access-expiration"),
                () -> assertThatThrownBy(() -> new JwtProperties("test", access, refresh + 1, lifetime))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("refresh-expiration"),
                () -> assertThatThrownBy(() -> new JwtProperties("test", access, refresh, lifetime.plusMillis(1)))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("member-max-lifetime")
        );
    }

    @Test
    void memberDeadlineNeverSlides() {
        when(redis.opsForValue()).thenReturn(values);
        String id = sessions.openMember(42L);
        String key = "auth:login:" + id;
        verify(values).set(key, "42", Duration.ofDays(30));
        when(values.multiGet(List.of(key, "auth:withdrawn:42"))).thenReturn(Arrays.asList("42", null));
        when(redis.getExpire(key, TimeUnit.MILLISECONDS)).thenReturn(2_000_000_000L, 1000L, 999L, -2L);
        assertThat(sessions.remaining(id, 42L, policy.refreshExpiration(), false)).isEqualTo(policy.refreshExpiration());
        assertThat(sessions.remaining(id, 42L, policy.refreshExpiration(), false)).isEqualTo(1000);
        assertThatThrownBy(() -> sessions.remaining(id, 42L, 7000L, false)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> sessions.remaining(id, 42L, 7000L, false)).isInstanceOf(BusinessException.class);
        verify(redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void guestOnlyExtendsAnExistingSession() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(any())).thenReturn(Arrays.asList("7", null));
        when(redis.expire("auth:login:g", Duration.ofDays(30))).thenReturn(true, false);
        when(redis.getExpire("auth:login:g", TimeUnit.MILLISECONDS)).thenReturn(2_591_999_999L);
        assertThat(sessions.remaining("g", 7L, Duration.ofDays(30).toMillis(), true)).isEqualTo(2_591_999_999L);
        assertThatThrownBy(() -> sessions.remaining("g", 7L, Duration.ofDays(30).toMillis(), true))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void missingWrongOwnerAndWithdrawnAreNotActive() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(any())).thenReturn(Arrays.asList(null, null))
                .thenReturn(Arrays.asList("8", null)).thenReturn(List.of("7", "1"));
        assertThat(sessions.active(7, "id")).isFalse();
        assertThat(sessions.active(7, "id")).isFalse();
        assertThat(sessions.active(7, "id")).isFalse();
    }

    @Test
    void signedAccessCannotOutliveRemainingSession() {
        JwtTokenProvider provider = new JwtTokenProvider(policy);
        ReflectionTestUtils.invokeMethod(provider, "init");
        long until = System.currentTimeMillis() + 32_000;
        var claims = provider.getClaims(provider.createAccessToken(42L, "USER", "session", 30_000));
        assertThat(claims.getExpiration().getTime()).isLessThanOrEqualTo(until);
        assertThat(claims.get("sid", String.class)).isEqualTo("session");
    }

    @Test
    void guestBelowOneSecondCannotRegainThirtyDays() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(any())).thenReturn(Arrays.asList("7", null));
        when(redis.getExpire("auth:login:g", TimeUnit.MILLISECONDS)).thenReturn(999L);
        assertThatThrownBy(() -> sessions.remaining("g", 7L, 2_592_000_000L, true))
                .isInstanceOf(BusinessException.class);
        verify(redis, never()).expire(anyString(), any(Duration.class));
    }
}
