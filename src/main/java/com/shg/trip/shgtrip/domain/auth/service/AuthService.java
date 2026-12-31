package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.dto.*;
import com.shg.trip.shgtrip.domain.auth.entity.OAuthProvider;
import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import com.shg.trip.shgtrip.domain.auth.entity.UserAuthProvider;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.auth.repository.UserAuthProviderRepository;
import com.shg.trip.shgtrip.domain.auth.service.oauth.OAuthProviderStrategy;
import com.shg.trip.shgtrip.domain.auth.service.oauth.OAuthStrategyFactory;
import com.shg.trip.shgtrip.domain.planning.service.GenerationPolicyService;
import com.shg.trip.shgtrip.domain.user.NicknamePolicy;
import com.shg.trip.shgtrip.domain.user.dto.ProfileResponse;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.security.JwtTokenProvider;
import com.shg.trip.shgtrip.global.security.LoginSessions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AuthService {

    private final OAuthStrategyFactory oAuthStrategyFactory;
    private final UserRepository userRepository;
    private final UserAuthProviderRepository authProviderRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final JwtTokenProvider jwtTokenProvider;
    private final LoginSessions sessions;
    private final WithdrawnIdentityHasher identityHasher;
    private final GenerationPolicyService generationPolicyService;
    private final GuestAccountService guestAccountService;

    static final long REUSE_GRACE_MS = 10_000;

    @Transactional
    public OAuthLoginResult processOAuthCallback(OAuthCallbackRequest request) {
        OAuthProvider provider;
        try {
            provider = OAuthProvider.valueOf(request.provider().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.INVALID_PROVIDER);
        }

        OAuthProviderStrategy strategy = oAuthStrategyFactory.getStrategy(provider);
        OAuthUserInfo userInfo = strategy.getUserInfo(request.code());

        Optional<UserAuthProvider> existingAuth = authProviderRepository
                .findByProviderAndProviderId(provider, userInfo.providerId());

        User user;
        boolean isNewUser;

        if (existingAuth.isPresent()) {
            user = userRepository.findByIdForShare(existingAuth.get().getUserId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.USER_NOT_FOUND));
            if (user.isWithdrawn()) {
                throw new BusinessException(ErrorCode.USER_WITHDRAWN);
            }
            isNewUser = user.isNewUser();
        } else {
            user = User.builder()
                    .email(userInfo.email())
                    .nickname(signupNickname(userInfo.nickname()))
                    .profileImage(userInfo.profileImage())
                    .build();
            user = userRepository.save(user);
            isNewUser = user.isNewUser();

            UserAuthProvider authProvider = UserAuthProvider.builder()
                    .userId(user.getId())
                    .provider(provider)
                    .providerId(userInfo.providerId())
                    .build();
            authProviderRepository.save(authProvider);
            Long newUserId = user.getId();
            identityHasher.hash(provider, userInfo.providerId()).ifPresent(hash -> restoreCountersAfterCommit(hash, newUserId));
        }
        guestAccountService.mergeInto(request.guestRefreshToken(), user.getId());

        String id = sessions.openMember(user.getId());
        long lifetime = sessions.remaining(id, user.getId(), jwtTokenProvider.getRefreshExpiration(), false);
        String access = accessToken(user, id, lifetime);
        String token = saveToken(user, id, lifetime, null);
        return new OAuthLoginResult(access, token, isNewUser, lifetime, ProfileResponse.from(user, provider));
    }

    private String accessToken(User user, String id, long lifetime) {
        return jwtTokenProvider.createAccessToken(user.getId(), user.getRole().name(), id, lifetime);
    }

    private String saveToken(User user, String id, long lifetime, String previous) {
        String token = jwtTokenProvider.createRefreshToken();
        RefreshTokenWriter.issue(refreshTokenRepository, sessions, RefreshToken.builder()
                .token(token).userId(user.getId()).sessionId(id).previousToken(previous).expiration(lifetime).build());
        return token;
    }

    private RefreshToken token(String value) {
        return refreshTokenRepository.findByToken(value)
                .orElseThrow(() -> new BusinessException(ErrorCode.REFRESH_TOKEN_NOT_FOUND));
    }

    @Transactional
    public OAuthLoginResult refreshAccessToken(String value) {
        Long owner = token(value).getUserId();
        // Redis 토큰 회전과 로그아웃은 같은 사용자 행을 잠근 뒤 최신 상태로 판단한다.
        User user = userRepository.findByIdForUpdate(owner)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_NOT_FOUND));
        RefreshToken current = token(value);
        if (!owner.equals(current.getUserId())) throw new BusinessException(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        if (user.isWithdrawn() || user.getMergedIntoUserId() != null) {
            invalidateAll(owner);
            throw new BusinessException(user.isWithdrawn() ? ErrorCode.USER_WITHDRAWN : ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        }

        if (current.isRevoked()) return reuseWithinGrace(user, current);

        long ttl = guestAccountService.refreshLifetimeMs(user);
        String id = bindLegacy(user, current, ttl);
        long lifetime = sessions.remaining(id, owner, ttl, user.isGuest());
        guestAccountService.recordActivity(user);
        String access = accessToken(user, id, lifetime);
        String replacement = saveToken(user, id, lifetime, current.getToken());
        current.revoke(replacement);
        try {
            refreshTokenRepository.save(current);
        } catch (RuntimeException failure) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
        return new OAuthLoginResult(access, replacement, false, lifetime, ProfileResponse.from(user));
    }

    /** 최초 로그인 시각이 없는 구판 회원은 기존 토큰의 남은 기간만 인정한다. */
    private String bindLegacy(User user, RefreshToken token, long ttl) {
        if (token.getSessionId() == null) {
            token.bindSession(user.isGuest() ? sessions.open(token.getUserId(), ttl)
                    : sessions.migrateMember(token.getUserId(), Math.min(ttl, token.getExpiration())));
        }
        return token.getSessionId();
    }

    private OAuthLoginResult reuseWithinGrace(User user, RefreshToken old) {
        Long owner = old.getUserId();
        if (old.getSessionId() != null && !sessions.active(owner, old.getSessionId())) {
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        }
        if (old.getReplacedBy() == null || System.currentTimeMillis() - old.getRevokedAt() > REUSE_GRACE_MS) {
            invalidateAll(owner);
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_REUSE_DETECTED);
        }
        RefreshToken next = token(old.getReplacedBy());
        if (next.isRevoked() || !owner.equals(next.getUserId())
                || (old.getSessionId() != null && !old.getSessionId().equals(next.getSessionId()))) {
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        }
        if (next.getSessionId() == null) {
            bindLegacy(user, next, guestAccountService.refreshLifetimeMs(user));
            refreshTokenRepository.save(next);
        }
        String id = next.getSessionId();
        long lifetime = sessions.remaining(id, owner, next.getExpiration(), false);
        return new OAuthLoginResult(accessToken(user, id, lifetime), next.getToken(), false,
                lifetime, ProfileResponse.from(user));
    }

    private void invalidateAll(Long userId) {
        refreshTokenRepository.findByUserId(userId).stream()
                .map(RefreshToken::getSessionId).distinct().forEach(sessions::close);
        refreshTokenRepository.deleteByUserId(userId);
    }

    /** 제공자 닉네임이 기준에 안 맞거나 이미 쓰이면 비워 두고 온보딩에서 정하게 한다. */
    private String signupNickname(String providerNickname) {
        String nickname = NicknamePolicy.normalize(providerNickname);
        if (!NicknamePolicy.isAcceptable(nickname) || userRepository.existsByNickname(nickname)) {
            return null;
        }
        return nickname;
    }

    /** 가입이 롤백되면 카운터가 존재하지 않는 사용자로 옮겨져 사라진다. */
    private void restoreCountersAfterCommit(String identityHash, Long newUserId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            generationPolicyService.restoreCountersOnSignup(identityHash, newUserId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                generationPolicyService.restoreCountersOnSignup(identityHash, newUserId);
            }
        });
    }

    @Transactional
    public void logout(String value) {
        logout(value, null);
    }

    @Transactional
    public void logout(String value, String verifiedSession) {
        if (verifiedSession != null) sessions.close(verifiedSession);
        if (value == null || value.isBlank()) return;
        RefreshToken initial = refreshTokenRepository.findByToken(value).orElse(null);
        if (initial == null) return;
        Long owner = initial.getUserId();
        userRepository.findByIdForUpdate(owner);
        RefreshToken current = refreshTokenRepository.findByToken(value).orElse(null);
        if (current == null || !owner.equals(current.getUserId())) return;

        String sid = current.getSessionId();
        // 다른 탭에서 교체된 쿠키로 별도 로그인까지 종료하지 않는다.
        if (verifiedSession != null && sid != null && !verifiedSession.equals(sid)) return;
        if (sid != null && verifiedSession == null) sessions.close(sid);
        if (current.getReplacedBy() != null) {
            refreshTokenRepository.findByToken(current.getReplacedBy())
                    .filter(next -> owner.equals(next.getUserId()))
                    .filter(next -> sid == null || sid.equals(next.getSessionId()))
                    .filter(next -> verifiedSession == null || verifiedSession.equals(next.getSessionId()))
                    .ifPresent(next -> {
                        if (sid == null && verifiedSession == null) sessions.close(next.getSessionId());
                        refreshTokenRepository.delete(next);
                    });
        }
        if (current.getPreviousToken() != null) {
            refreshTokenRepository.findByToken(current.getPreviousToken())
                    .filter(previous -> owner.equals(previous.getUserId()) && value.equals(previous.getReplacedBy()))
                    .filter(previous -> sid != null && sid.equals(previous.getSessionId()))
                    .ifPresent(refreshTokenRepository::delete);
        }
        refreshTokenRepository.delete(current);
    }
}
