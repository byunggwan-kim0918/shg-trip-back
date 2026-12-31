package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.dto.OAuthCallbackRequest;
import com.shg.trip.shgtrip.domain.auth.dto.OAuthLoginResult;
import com.shg.trip.shgtrip.domain.auth.dto.OAuthUserInfo;
import com.shg.trip.shgtrip.domain.auth.entity.OAuthProvider;
import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import com.shg.trip.shgtrip.domain.auth.entity.UserAuthProvider;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.auth.repository.UserAuthProviderRepository;
import com.shg.trip.shgtrip.domain.auth.service.oauth.OAuthProviderStrategy;
import com.shg.trip.shgtrip.domain.auth.service.oauth.OAuthStrategyFactory;
import com.shg.trip.shgtrip.domain.planning.service.GenerationPolicyService;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.security.JwtTokenProvider;
import com.shg.trip.shgtrip.global.security.LoginSessions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @InjectMocks
    private AuthService authService;

    @Mock private OAuthStrategyFactory oAuthStrategyFactory;
    @Mock private UserRepository userRepository;
    @Mock private UserAuthProviderRepository authProviderRepository;
    @Mock private RefreshTokenRepository refreshTokenRepository;
    @Mock private JwtTokenProvider jwtTokenProvider;
    @Mock private LoginSessions sessions;
    @Mock private OAuthProviderStrategy oAuthProviderStrategy;
    @Mock private WithdrawnIdentityHasher identityHasher;
    @Mock private GenerationPolicyService generationPolicyService;
    @Mock private GuestAccountService guestAccountService;

    @Test
    @DisplayName("신규 가입이 탈퇴한 소셜 계정이면 남은 생성 카운터를 이어받는다")
    void processOAuthCallback_newUser_restoresWithdrawnCounters() {
        OAuthCallbackRequest request = new OAuthCallbackRequest("kakao", "auth-code");
        OAuthUserInfo userInfo = new OAuthUserInfo("kakao-123", "test@email.com", "테스터", null);
        User newUser = User.builder().email("test@email.com").nickname("테스터").build();
        org.springframework.test.util.ReflectionTestUtils.setField(newUser, "id", 7L);

        given(oAuthStrategyFactory.getStrategy(OAuthProvider.KAKAO)).willReturn(oAuthProviderStrategy);
        given(oAuthProviderStrategy.getUserInfo("auth-code")).willReturn(userInfo);
        given(authProviderRepository.findByProviderAndProviderId(OAuthProvider.KAKAO, "kakao-123"))
                .willReturn(Optional.empty());
        given(userRepository.save(any(User.class))).willReturn(newUser);
        given(identityHasher.hash(OAuthProvider.KAKAO, "kakao-123")).willReturn(Optional.of("h"));

        authService.processOAuthCallback(request);

        verify(generationPolicyService).restoreCountersOnSignup("h", 7L);
    }

    @Test
    @DisplayName("제공자 닉네임이 투명 문자거나 이미 쓰이면 비워 두고 온보딩으로 보낸다")
    void processOAuthCallback_newUser_rejectsUnusableProviderNickname() {
        given(oAuthStrategyFactory.getStrategy(OAuthProvider.KAKAO)).willReturn(oAuthProviderStrategy);
        given(authProviderRepository.findByProviderAndProviderId(any(), any())).willReturn(Optional.empty());
        given(userRepository.save(any(User.class))).willAnswer(inv -> inv.getArgument(0));

        given(oAuthProviderStrategy.getUserInfo("c1")).willReturn(new OAuthUserInfo("k1", "a@b.c", "\u3164\u3164", null));
        assertThat(authService.processOAuthCallback(new OAuthCallbackRequest("kakao", "c1")).isNewUser()).isTrue();

        given(userRepository.existsByNickname("테스터")).willReturn(true);
        given(oAuthProviderStrategy.getUserInfo("c2")).willReturn(new OAuthUserInfo("k2", "a@b.c", " 테스터 ", null));
        assertThat(authService.processOAuthCallback(new OAuthCallbackRequest("kakao", "c2")).isNewUser()).isTrue();

        given(oAuthProviderStrategy.getUserInfo("c3")).willReturn(new OAuthUserInfo("k3", "a@b.c", "여행자\u3000\u3000김", null));
        assertThat(authService.processOAuthCallback(new OAuthCallbackRequest("kakao", "c3")).isNewUser()).isFalse();
        verify(userRepository).existsByNickname("여행자 김");
    }

    @Test
    @DisplayName("탈퇴한 사용자의 refresh token은 거부하고 남은 세션을 지운다")
    void refreshAccessToken_withdrawnUser_rejected() {
        RefreshToken token = RefreshToken.builder().token("t").userId(1L).expiration(604800000L).build();
        User user = User.builder().email("a@b.c").nickname("닉네임").build();
        org.springframework.test.util.ReflectionTestUtils.setField(user, "id", 1L);
        user.withdraw();
        given(refreshTokenRepository.findByToken("t")).willReturn(Optional.of(token));
        given(userRepository.findByIdForUpdate(1L)).willReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.refreshAccessToken("t"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(ErrorCode.USER_WITHDRAWN.getMessage());
        verify(refreshTokenRepository).deleteByUserId(1L);
        verify(jwtTokenProvider, never()).createAccessToken(any(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("신규 유저 OAuth 로그인 시 유저가 생성되고 토큰이 발급된다")
    void processOAuthCallback_newUser_createsUserAndIssuesTokens() {
        // given
        OAuthCallbackRequest request = new OAuthCallbackRequest("kakao", "auth-code");
        OAuthUserInfo userInfo = new OAuthUserInfo("kakao-123", "test@email.com", "테스터", null);
        User newUser = User.builder().email("test@email.com").nickname("테스터").build();

        given(oAuthStrategyFactory.getStrategy(OAuthProvider.KAKAO)).willReturn(oAuthProviderStrategy);
        given(oAuthProviderStrategy.getUserInfo("auth-code")).willReturn(userInfo);
        given(authProviderRepository.findByProviderAndProviderId(OAuthProvider.KAKAO, "kakao-123"))
                .willReturn(Optional.empty());
        given(userRepository.save(any(User.class))).willReturn(newUser);
        given(authProviderRepository.save(any(UserAuthProvider.class))).willReturn(mock(UserAuthProvider.class));
        given(jwtTokenProvider.createAccessToken(any(), any(), any(), anyLong())).willReturn("access-token");
        given(jwtTokenProvider.createRefreshToken()).willReturn("refresh-token");
        given(jwtTokenProvider.getRefreshExpiration()).willReturn(604800000L);
        given(refreshTokenRepository.save(any(RefreshToken.class))).willReturn(mock(RefreshToken.class));

        // when
        OAuthLoginResult result = authService.processOAuthCallback(request);

        // then
        assertThat(result.accessToken()).isEqualTo("access-token");
        assertThat(result.refreshToken()).isEqualTo("refresh-token");
        verify(userRepository).save(any(User.class));
        verify(authProviderRepository).save(any(UserAuthProvider.class));
    }

    @Test
    @DisplayName("기존 유저 OAuth 로그인 시 유저 생성 없이 토큰만 발급된다")
    void processOAuthCallback_existingUser_issuesTokensWithoutCreatingUser() {
        // given
        OAuthCallbackRequest request = new OAuthCallbackRequest("kakao", "auth-code");
        OAuthUserInfo userInfo = new OAuthUserInfo("kakao-123", "test@email.com", "테스터", null);
        User existingUser = User.builder().email("test@email.com").nickname("테스터").build();
        UserAuthProvider existingAuth = UserAuthProvider.builder()
                .userId(1L).provider(OAuthProvider.KAKAO).providerId("kakao-123").build();

        given(oAuthStrategyFactory.getStrategy(OAuthProvider.KAKAO)).willReturn(oAuthProviderStrategy);
        given(oAuthProviderStrategy.getUserInfo("auth-code")).willReturn(userInfo);
        given(authProviderRepository.findByProviderAndProviderId(OAuthProvider.KAKAO, "kakao-123"))
                .willReturn(Optional.of(existingAuth));
        given(userRepository.findByIdForShare(1L)).willReturn(Optional.of(existingUser));
        given(jwtTokenProvider.createAccessToken(any(), any(), any(), anyLong())).willReturn("access-token");
        given(jwtTokenProvider.createRefreshToken()).willReturn("refresh-token");
        given(jwtTokenProvider.getRefreshExpiration()).willReturn(604800000L);
        given(refreshTokenRepository.save(any(RefreshToken.class))).willReturn(mock(RefreshToken.class));

        // when
        authService.processOAuthCallback(request);

        // then
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("지원하지 않는 OAuth provider면 예외가 발생한다")
    void processOAuthCallback_invalidProvider_throwsException() {
        // given
        OAuthCallbackRequest request = new OAuthCallbackRequest("invalid", "auth-code");

        // when & then
        assertThatThrownBy(() -> authService.processOAuthCallback(request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(ErrorCode.INVALID_PROVIDER.getMessage());
    }

    @Test
    @DisplayName("revoked된 refresh token으로 갱신 시 전체 세션이 무효화된다")
    void refreshAccessToken_revokedToken_invalidatesAllSessions() {
        // given
        RefreshToken revokedToken = RefreshToken.builder()
                .token("revoked-token").userId(1L).revoked(true).expiration(604800000L).build();
        given(userRepository.findByIdForUpdate(1L)).willReturn(Optional.of(User.builder().build()));
        given(refreshTokenRepository.findByToken("revoked-token")).willReturn(Optional.of(revokedToken));

        // when & then
        assertThatThrownBy(() -> authService.refreshAccessToken("revoked-token"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(ErrorCode.REFRESH_TOKEN_REUSE_DETECTED.getMessage());

        verify(refreshTokenRepository).deleteByUserId(1L);
    }

    @Test
    @DisplayName("회전 직후 10초 안의 재사용은 세션을 지우지 않고 이미 발급된 새 토큰을 돌려준다")
    void refreshAccessToken_reuseWithinGrace_returnsReplacement() {
        // given
        RefreshToken old = RefreshToken.builder().token("old").sessionId("sid").userId(1L).expiration(604800000L).build();
        old.revoke("new");
        RefreshToken next = RefreshToken.builder().token("new").sessionId("sid").userId(1L).expiration(604800000L).build();
        User user = User.builder().email("a@b.c").nickname("닉네임").build();
        given(sessions.active(1L, "sid")).willReturn(true);
        given(sessions.remaining("sid", 1L, 604800000L, false)).willReturn(30_000L);
        given(refreshTokenRepository.findByToken("old")).willReturn(Optional.of(old));
        given(refreshTokenRepository.findByToken("new")).willReturn(Optional.of(next));
        given(userRepository.findByIdForUpdate(1L)).willReturn(Optional.of(user));
        given(jwtTokenProvider.createAccessToken(any(), any(), any(), anyLong())).willReturn("access");

        // when
        OAuthLoginResult result = authService.refreshAccessToken("old");

        // then
        assertThat(result.refreshToken()).isEqualTo("new");
        assertThat(result.refreshMaxAge()).isEqualTo(30_000L);
        verify(refreshTokenRepository, never()).deleteByUserId(any());
    }

    @Test
    @DisplayName("존재하지 않는 refresh token으로 갱신 시 예외가 발생한다")
    void refreshAccessToken_notFound_throwsException() {
        // given
        given(refreshTokenRepository.findByToken("unknown-token")).willReturn(Optional.empty());

        // when & then
        assertThatThrownBy(() -> authService.refreshAccessToken("unknown-token"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(ErrorCode.REFRESH_TOKEN_NOT_FOUND.getMessage());
    }

    @Test
    @DisplayName("로그아웃 시 refresh token이 삭제된다")
    void logout_deletesRefreshToken() {
        // given
        RefreshToken token = RefreshToken.builder()
                .token("valid-token").userId(1L).revoked(false).expiration(604800000L).build();
        given(refreshTokenRepository.findByToken("valid-token")).willReturn(Optional.of(token));

        // when
        authService.logout("valid-token");

        // then
        verify(refreshTokenRepository).delete(token);
    }

    @Test
    @DisplayName("비회원 refresh 토큰을 함께 보내면 로그인한 회원으로 비회원 데이터를 옮긴다")
    void processOAuthCallback_withGuestToken_mergesGuest() {
        OAuthCallbackRequest request = new OAuthCallbackRequest("kakao", "auth-code", "guest-refresh");
        OAuthUserInfo userInfo = new OAuthUserInfo("kakao-123", "test@email.com", "테스터", null);
        User member = User.builder().email("test@email.com").nickname("테스터").build();
        org.springframework.test.util.ReflectionTestUtils.setField(member, "id", 9L);
        UserAuthProvider link = UserAuthProvider.builder().userId(9L).provider(OAuthProvider.KAKAO)
                .providerId("kakao-123").build();
        given(oAuthStrategyFactory.getStrategy(OAuthProvider.KAKAO)).willReturn(oAuthProviderStrategy);
        given(oAuthProviderStrategy.getUserInfo("auth-code")).willReturn(userInfo);
        given(authProviderRepository.findByProviderAndProviderId(OAuthProvider.KAKAO, "kakao-123"))
                .willReturn(Optional.of(link));
        given(userRepository.findByIdForShare(9L)).willReturn(Optional.of(member));
        given(jwtTokenProvider.createAccessToken(any(), any(), any(), anyLong())).willReturn("access");
        given(jwtTokenProvider.createRefreshToken()).willReturn("refresh");

        authService.processOAuthCallback(request);

        verify(guestAccountService).mergeInto("guest-refresh", 9L);
    }

    @Test
    void logoutAfterRotationClosesOneSession() {
        RefreshToken old = RefreshToken.builder().token("previous").sessionId("here").userId(1L).build();
        RefreshToken next = RefreshToken.builder().token("current").sessionId("here").userId(1L).build();
        old.revoke("current");
        given(refreshTokenRepository.findByToken("previous")).willReturn(Optional.of(old));
        given(refreshTokenRepository.findByToken("current")).willReturn(Optional.of(next));

        authService.logout("previous");

        verify(userRepository).findByIdForUpdate(1L);
        verify(sessions, atLeastOnce()).close("here");
        verify(refreshTokenRepository).delete(old);
        verify(refreshTokenRepository).delete(next);
        verify(refreshTokenRepository, never()).deleteByUserId(any());
    }

    @Test
    void logoutWhileWaitingForLockDoesNotReopenSession() {
        RefreshToken first = RefreshToken.builder().token("previous").userId(1L).build();
        given(refreshTokenRepository.findByToken("previous")).willReturn(Optional.of(first)).willReturn(Optional.empty());
        given(userRepository.findByIdForUpdate(1L)).willReturn(Optional.of(User.builder().build()));

        assertThatThrownBy(() -> authService.refreshAccessToken("previous"))
                .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        verifyNoInteractions(sessions);
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void legacyMemberKeepsOnlyExistingTtl() {
        User user = User.builder().email("member@invalid").nickname("회원").build();
        org.springframework.test.util.ReflectionTestUtils.setField(user, "id", 7L);
        RefreshToken legacy = RefreshToken.builder().token("old").userId(7L).expiration(23_000).build();
        given(refreshTokenRepository.findByToken("old")).willReturn(Optional.of(legacy));
        given(userRepository.findByIdForUpdate(7L)).willReturn(Optional.of(user));
        given(guestAccountService.refreshLifetimeMs(user)).willReturn(604800000L);
        given(sessions.migrateMember(7L, 23_000)).willReturn("legacy-session");
        given(sessions.remaining("legacy-session", 7L, 604800000L, false)).willReturn(22_000L);
        given(jwtTokenProvider.createRefreshToken()).willReturn("next");

        assertThat(authService.refreshAccessToken("old").refreshMaxAge()).isEqualTo(22_000L);
        verify(jwtTokenProvider).createAccessToken(eq(7L), any(), eq("legacy-session"), eq(22_000L));
        verify(refreshTokenRepository).save(argThat(t -> "next".equals(t.getToken())
                && t.getExpiration() == 22_000 && t.getSessionId().equals("legacy-session")));
        verify(sessions, never()).openMember(any());
    }

    @Test
    void logoutWithBothCredentialsOnlyClosesTheVerifiedLoginOnce() {
        var token = RefreshToken.builder().userId(1L).sessionId("one").token("current").build();
        given(refreshTokenRepository.findByToken("current")).willReturn(Optional.of(token));
        authService.logout("current", "one");
        verify(sessions, times(1)).close("one");
        verify(refreshTokenRepository).delete(token);
        verify(refreshTokenRepository, never()).findByUserId(any());
    }

    @Test
    void mismatchedRefreshCookieCannotCloseAnotherLogin() {
        var other = RefreshToken.builder().userId(1L).sessionId("other").token("later").build();
        given(refreshTokenRepository.findByToken("later")).willReturn(Optional.of(other));
        authService.logout("later", "here");
        verify(sessions).close("here");
        verify(sessions, never()).close("other");
        verify(refreshTokenRepository, never()).delete(any());
    }

    @Test
    void partialWriteFailureStillAttemptsBothCleanupSteps() {
        var issued = RefreshToken.builder().userId(3L).sessionId("issued").token("new").build();
        given(refreshTokenRepository.save(issued)).willThrow(new IllegalStateException());
        doThrow(new IllegalStateException()).when(sessions).close("issued");
        assertThatThrownBy(() -> RefreshTokenWriter.issue(refreshTokenRepository, sessions, issued))
                .extracting("errorCode").isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR);
        verify(sessions).close("issued");
        verify(refreshTokenRepository).delete(issued);
    }

    @Test
    void existingLoginChecksWithdrawalUnderTheMemberLock() {
        var member = User.builder().nickname("회원").build();
        member.withdraw();
        given(oAuthStrategyFactory.getStrategy(OAuthProvider.KAKAO)).willReturn(oAuthProviderStrategy);
        given(oAuthProviderStrategy.getUserInfo("code")).willReturn(new OAuthUserInfo("account", null, null, null));
        given(authProviderRepository.findByProviderAndProviderId(OAuthProvider.KAKAO, "account"))
                .willReturn(Optional.of(UserAuthProvider.builder().userId(9L).build()));
        given(userRepository.findByIdForShare(9L)).willReturn(Optional.of(member));
        assertThatThrownBy(() -> authService.processOAuthCallback(new OAuthCallbackRequest("kakao", "code")))
                .extracting("errorCode").isEqualTo(ErrorCode.USER_WITHDRAWN);
        verifyNoInteractions(sessions);
        verify(refreshTokenRepository, never()).save(any());
    }
}
