package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.dto.OAuthLoginResult;
import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 실제 Valkey 저장소로 회원 refresh 회전·재사용 탐지·로그아웃·탈퇴 거부를 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
class RefreshTokenFlowIntegrationTest {

    @MockBean S3Client s3Client;

    @Autowired AuthService authService;
    @Autowired RefreshTokenRepository tokens;
    @Autowired UserRepository users;
    @Autowired TransactionTemplate tx;

    private final List<Long> created = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        created.forEach(id -> {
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
}
