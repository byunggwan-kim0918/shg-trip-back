package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.controller.AuthController;
import com.shg.trip.shgtrip.domain.auth.dto.OAuthLoginResult;
import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.security.JwtAuthenticationFilter;
import com.shg.trip.shgtrip.global.security.JwtTokenProvider;
import com.shg.trip.shgtrip.global.security.LoginSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 실제 Valkey 저장소로 회원 refresh 회전·재사용 탐지·로그아웃·탈퇴 거부를 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
class RefreshTokenFlowIntegrationTest {

    @MockBean S3Client s3Client;

    @Autowired AuthController controller;
    @Autowired JwtAuthenticationFilter filter;
    @Autowired AuthService authService;
    @Autowired GuestAccountService guest;
    @Autowired LoginSessions sessions;
    @Autowired JwtTokenProvider jwt;
    @Autowired RefreshTokenRepository tokens;
    @Autowired UserRepository users;
    @Autowired TransactionTemplate tx;

    private final List<Long> created = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        created.forEach(id -> {
            tokens.findByUserId(id).forEach(token -> sessions.close(token.getSessionId()));
            tokens.deleteByUserId(id);
            users.deleteById(id);
        });
    }

    private Long member() {
        Long id = users.save(User.builder().email("refresh-it@invalid").nickname("회원" + System.nanoTime() % 100000)
                .build()).getId();
        created.add(id);
        return id;
    }

    private String tokenOf(Long userId) {
        String token = "it-" + UUID.randomUUID();
        tokens.save(RefreshToken.builder().token(token).userId(userId).revoked(false).expiration(600_000).build());
        return token;
    }

    @Test
    @DisplayName("갱신하면 새 토큰으로 회전하고, 10초 안에 옛 토큰이 다시 오면 같은 새 토큰을 준다")
    void rotatesAndToleratesConcurrentReuse() {
        Long id = member();
        String first = tokenOf(id);

        OAuthLoginResult rotated = authService.refreshAccessToken(first);
        OAuthLoginResult again = authService.refreshAccessToken(first);

        assertThat(rotated.refreshToken()).isNotEqualTo(first);
        assertThat(again.refreshToken()).isEqualTo(rotated.refreshToken());
        assertThat(tokens.findByToken(first).orElseThrow().isRevoked()).isTrue();
        assertThat(tokens.findByToken(rotated.refreshToken()).orElseThrow().isRevoked()).isFalse();
    }

    @Test
    @DisplayName("유예가 지난 옛 토큰 재사용은 탈취로 보고 그 사용자의 모든 세션을 실제로 지운다")
    void reuseOutsideGraceRevokesAllSessions() {
        Long id = member();
        String stolen = tokenOf(id);
        OAuthLoginResult rotated = authService.refreshAccessToken(stolen);
        String otherDevice = tokenOf(id);
        RefreshToken old = tokens.findByToken(stolen).orElseThrow();
        ReflectionTestUtils.setField(old, "revokedAt", System.currentTimeMillis() - 60_000);
        tokens.save(old);

        assertThatThrownBy(() -> authService.refreshAccessToken(stolen))
                .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_REUSE_DETECTED);

        assertThat(tokens.findByUserId(id)).isEmpty();
        assertThat(tokens.findByToken(rotated.refreshToken())).isEmpty();
        assertThat(tokens.findByToken(otherDevice)).isEmpty();
    }

    @Test
    @DisplayName("로그아웃한 토큰은 지워져 다시 갱신할 수 없다")
    void logoutRemovesToken() {
        Long id = member();
        String token = tokenOf(id);

        authService.logout(token);

        assertThat(tokens.findByToken(token)).isEmpty();
        assertThatThrownBy(() -> authService.refreshAccessToken(token))
                .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
    }

    @Test
    @DisplayName("탈퇴한 회원의 토큰은 거부하고 남은 토큰을 모두 지운다")
    void withdrawnUserRejected() {
        Long id = member();
        String token = tokenOf(id);
        String another = tokenOf(id);
        tx.executeWithoutResult(s -> users.findById(id).orElseThrow().withdraw());

        assertThatThrownBy(() -> authService.refreshAccessToken(token))
                .extracting("errorCode").isEqualTo(ErrorCode.USER_WITHDRAWN);
        assertThat(tokens.findByToken(another)).isEmpty();
    }

    @Test
    void memberDeadlineSurvivesRotationGraceAndLogout() {
        Long id = member();
        String sid = sessions.open(id, 60_000);
        String anotherDevice = sessions.openMember(id);
        try {
            String first = UUID.randomUUID().toString();
            tokens.save(RefreshToken.builder().token(first).sessionId(sid).userId(id).expiration(600_000).build());
            OAuthLoginResult fresh = authService.refreshAccessToken(first);
            OAuthLoginResult grace = authService.refreshAccessToken(first);

            assertThat(fresh.refreshMaxAge()).isBetween(1_000L, 60_000L);
            assertThat(grace.refreshMaxAge()).isBetween(1_000L, fresh.refreshMaxAge());
            assertThat(jwt.getClaims(fresh.accessToken()).get("sid", String.class)).isEqualTo(sid);
            assertThat(grace.refreshToken()).isEqualTo(fresh.refreshToken());
            authService.logout(first);
            assertThat(sessions.active(id, sid)).isFalse();
            assertThat(sessions.active(id, anotherDevice)).isTrue();
            assertThatThrownBy(() -> authService.refreshAccessToken(fresh.refreshToken()))
                    .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        } finally {
            sessions.close(sid);
            sessions.close(anotherDevice);
        }
    }

    @Test
    void expiredSessionCannotRegainTimeThroughGrace() {
        Long id = member();
        String first = tokenOf(id);
        OAuthLoginResult rotated = authService.refreshAccessToken(first);
        assertThat(rotated.refreshMaxAge()).isBetween(1_000L, 600_000L);
        String sid = jwt.getClaims(rotated.accessToken()).get("sid", String.class);
        sessions.close(sid);
        for (String value : List.of(first, rotated.refreshToken())) {
            assertThatThrownBy(() -> authService.refreshAccessToken(value))
                    .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        }
    }

    @Test
    void parallelRefreshSharesOneReplacement() throws Exception {
        Long id = member();
        String first = tokenOf(id);
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<OAuthLoginResult> refresh = () -> {
                start.await(5, TimeUnit.SECONDS);
                return authService.refreshAccessToken(first);
            };
            var a = pool.submit(refresh);
            var b = pool.submit(refresh);
            assertThat(a.get(10, TimeUnit.SECONDS).refreshToken()).isEqualTo(b.get(10, TimeUnit.SECONDS).refreshToken());
        }
        assertThat(tokens.findByUserId(id)).filteredOn(t -> !t.isRevoked()).hasSize(1);
    }

    @Test
    void logoutAndRefreshCannotLeaveAnActiveSession() throws Exception {
        Long id = member();
        String sid = sessions.openMember(id);
        String first = UUID.randomUUID().toString();
        tokens.save(RefreshToken.builder().token(first).sessionId(sid).userId(id).expiration(600_000).build());
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var refreshing = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    return authService.refreshAccessToken(first);
                } catch (BusinessException e) {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
                    return null;
                }
            });
            var closing = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                authService.logout(first);
                return null;
            });
            closing.get(10, TimeUnit.SECONDS);
            OAuthLoginResult result = refreshing.get(10, TimeUnit.SECONDS);
            assertThat(sessions.active(id, sid)).isFalse();
            if (result != null) {
                assertThatThrownBy(() -> authService.refreshAccessToken(result.refreshToken()))
                        .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
            }
        } finally {
            sessions.close(sid);
        }
    }

    @Test
    void verifiedAccessAloneCanEndTheSessionWhenRefreshCookieIsGone() throws Exception {
        Long id = member();
        String sid = sessions.openMember(id);
        String access = jwt.createAccessToken(id, "USER", sid, 60_000);
        try {
            var api = MockMvcBuilders.standaloneSetup(controller).addFilters(filter).build();
            api.perform(post("/api/auth/logout").header("Authorization", "Bearer " + access))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(cookie().maxAge("refresh_token", 0));
            assertThat(sessions.active(id, sid)).isFalse();
        } finally {
            SecurityContextHolder.clearContext();
            sessions.close(sid);
        }
    }

    @Test
    void logoutWithCurrentTokenAlsoRemovesPreviousToken() {
        Long id = member();
        String first = tokenOf(id);
        String next = authService.refreshAccessToken(first).refreshToken();
        authService.logout(next);
        assertThat(tokens.findByToken(first)).isEmpty();
        assertThat(tokens.findByToken(next)).isEmpty();
    }

    @Test
    void rolledBackGuestIssueLeavesNoUsableSessionOrToken() {
        OAuthLoginResult issued = tx.execute(status -> {
            OAuthLoginResult result = guest.issue(UUID.randomUUID().toString());
            status.setRollbackOnly();
            return result;
        });
        Long id = issued.profile().id();
        String sid = jwt.getClaims(issued.accessToken()).get("sid", String.class);
        assertThat(users.findById(id)).isEmpty();
        assertThat(sessions.active(id, sid)).isFalse();
        assertThat(tokens.findByToken(issued.refreshToken())).isEmpty();
    }

    @Test
    void rolledBackRotationCannotLeaveAUsableReplacement() {
        Long id = member();
        String first = tokenOf(id);
        OAuthLoginResult replacement = tx.execute(status -> {
            OAuthLoginResult result = authService.refreshAccessToken(first);
            status.setRollbackOnly();
            return result;
        });
        assertThat(tokens.findByToken(replacement.refreshToken())).isEmpty();
        assertThat(sessions.active(id, jwt.getClaims(replacement.accessToken()).get("sid", String.class))).isFalse();
    }

    @Test
    void concurrentGuestMergeAndRotationCannotReactivateGuest() throws Exception {
        Long memberId = member();
        OAuthLoginResult issued = guest.issue(UUID.randomUUID().toString());
        Long id = issued.profile().id();
        created.add(id);
        String sid = jwt.getClaims(issued.accessToken()).get("sid", String.class);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var merge = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return tx.execute(s -> guest.mergeInto(issued.refreshToken(), memberId));
            });
            var refresh = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    return authService.refreshAccessToken(issued.refreshToken());
                } catch (BusinessException ex) {
                    assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
                    return null;
                }
            });
            assertThat(merge.get(10, TimeUnit.SECONDS)).contains(id);
            refresh.get(10, TimeUnit.SECONDS);
        }
        assertThat(users.findById(id).orElseThrow().getMergedIntoUserId()).isEqualTo(memberId);
        assertThat(tokens.findByUserId(id)).isEmpty();
        assertThat(sessions.active(id, sid)).isFalse();
    }

    @Test
    void refreshWaitsForWithdrawalTransactionAndSeesCommittedState() throws Exception {
        Long id = member();
        String first = tokenOf(id);
        var entered = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var request = tx.execute(status -> {
                users.findByIdForUpdate(id).orElseThrow().withdraw();
                var pending = pool.submit(() -> {
                    entered.countDown();
                    return authService.refreshAccessToken(first);
                });
                try {
                    assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                assertThatThrownBy(() -> pending.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                return pending;
            });
            assertThatThrownBy(() -> request.get(5, TimeUnit.SECONDS))
                    .cause().isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(ErrorCode.USER_WITHDRAWN);
        }
        assertThat(tokens.findByUserId(id)).isEmpty();
    }

    @Test
    void guestCookieRotationAndLogoutRevokeBothCredentials() throws Exception {
        var api = MockMvcBuilders.standaloneSetup(controller).addFilters(filter).build();
        var issued = api.perform(post("/api/auth/guest").header("X-Client-Ip",
                        "192.0.2." + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 254)))
                .andExpect(status().isOk())
                .andExpect(cookie().httpOnly("refresh_token", true))
                .andExpect(cookie().path("refresh_token", "/"))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andReturn().getResponse().getCookie("refresh_token");
        assertThat(issued).isNotNull();
        var token = tokens.findByToken(issued.getValue()).orElseThrow();
        created.add(token.getUserId());
        assertThat(users.findById(token.getUserId()).orElseThrow().isGuest()).isTrue();
        var rotated = api.perform(post("/api/auth/refresh").cookie(issued))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("refresh_token");
        assertThat(rotated).isNotNull();
        assertThat(rotated.getValue()).isNotEqualTo(issued.getValue());
        assertThat(rotated.getMaxAge()).isBetween(1, 2_592_000);
        api.perform(post("/api/auth/logout").cookie(rotated)).andExpect(status().isOk());
        assertThat(sessions.active(token.getUserId(), token.getSessionId())).isFalse();
        assertThat(tokens.findByUserId(token.getUserId())).isEmpty();
    }
}
