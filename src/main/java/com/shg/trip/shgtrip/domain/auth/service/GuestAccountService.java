package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.dto.OAuthLoginResult;
import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.GenerationTraceRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryEditEventRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.planning.service.GenerationAdmission;
import com.shg.trip.shgtrip.domain.planning.service.GenerationPolicyService;
import com.shg.trip.shgtrip.domain.tripchat.entity.TripChatSession;
import com.shg.trip.shgtrip.domain.tripchat.repository.TripChatSessionRepository;
import com.shg.trip.shgtrip.domain.user.dto.ProfileResponse;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.config.GuestProperties;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import com.shg.trip.shgtrip.global.ratelimit.AbuseSignals;
import com.shg.trip.shgtrip.global.security.JwtTokenProvider;
import com.shg.trip.shgtrip.global.security.LoginSessions;
import com.shg.trip.shgtrip.global.security.WithdrawnUserRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * 비회원 계정. 비회원은 GUEST 역할의 사용자 행이라 일정·대화 소유권 검사를 회원과 같은 코드로 한다.
 * <p>
 * 로그인하면 비회원의 일정·대화·생성 기록을 회원으로 옮기고, 비회원 토큰은 더 쓰지 않는다.
 * 같은 비회원으로 다시 합치기를 요청해도(재시도·다른 탭) 이미 옮긴 것은 그대로 둔다.
 */
@Slf4j
@Service
public class GuestAccountService {

    private static final String ISSUE_KEY_PREFIX = "guest:issue:";
    private static final Duration ISSUE_WINDOW = Duration.ofHours(1);

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final ItineraryRepository itineraryRepository;
    private final ItineraryEditEventRepository editEventRepository;
    private final GenerationTraceRepository traceRepository;
    private final TripChatSessionRepository chatRepository;
    private final JwtTokenProvider jwtTokenProvider;
    private final LoginSessions sessions;
    private final WithdrawnUserRegistry withdrawnUserRegistry;
    private final GenerationPolicyService generationPolicyService;
    private final AbuseSignals abuseSignals;
    private final ActiveUserGuard activeUserGuard;
    private final GenerationAdmission generationAdmission;
    private final StringRedisTemplate redisTemplate;
    private final GuestProperties properties;
    private final Clock clock;

    public GuestAccountService(UserRepository userRepository, RefreshTokenRepository refreshTokenRepository,
                               ItineraryRepository itineraryRepository,
                               ItineraryEditEventRepository editEventRepository,
                               GenerationTraceRepository traceRepository, TripChatSessionRepository chatRepository,
                               JwtTokenProvider jwtTokenProvider, LoginSessions sessions,
                               WithdrawnUserRegistry withdrawnUserRegistry,
                               GenerationPolicyService generationPolicyService, AbuseSignals abuseSignals,
                               ActiveUserGuard activeUserGuard, GenerationAdmission generationAdmission,
                               StringRedisTemplate redisTemplate, GuestProperties properties, Clock clock) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.itineraryRepository = itineraryRepository;
        this.editEventRepository = editEventRepository;
        this.traceRepository = traceRepository;
        this.chatRepository = chatRepository;
        this.jwtTokenProvider = jwtTokenProvider;
        this.sessions = sessions;
        this.withdrawnUserRegistry = withdrawnUserRegistry;
        this.generationPolicyService = generationPolicyService;
        this.abuseSignals = abuseSignals;
        this.activeUserGuard = activeUserGuard;
        this.generationAdmission = generationAdmission;
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 새 비회원을 만든다. 같은 IP의 발급 수를 한 시간 창으로 막아 쿠키 삭제·시크릿 창으로 무료 횟수를 되풀이하는 것을 줄인다.
     * 공용 와이파이에서도 한 시간에 몇 명은 새로 들어올 수 있게 IP만으로 사람을 가르지 않는다.
     */
    @Transactional
    public OAuthLoginResult issue(String clientIp) {
        if (abuseSignals.isSuspicious(clientIp)) {
            throw new RateLimitedException(ErrorCode.GUEST_ISSUE_LIMITED, abuseSignals.suspicionSeconds(clientIp));
        }
        checkIssueLimit(clientIp);
        User guest = userRepository.save(User.guest(UUID.randomUUID().toString(), now()));
        log.info("비회원 발급 user={}", guest.getId());
        return tokensFor(guest);
    }

    /** 비회원 refresh 토큰 수명은 회원보다 길고, 갱신할 때마다 마지막 활동 시각을 남긴다. */
    public long refreshLifetimeMs(User user) {
        return user.isGuest() ? properties.sessionTtl().toMillis() : jwtTokenProvider.getRefreshExpiration();
    }

    /** 세션을 이어 쓰는 동안 누적 생성 횟수도 같이 남겨, 세션보다 먼저 사라져 무료 횟수가 다시 생기지 않게 한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordActivity(User user) {
        if (!user.isGuest()) return;
        user.touch(now());
        generationAdmission.extendGuestUsage(user.getId());
    }

    /** 회전된 토큰은 동시 갱신 유예 안에서만 소유 증명으로 받는다. 유출된 옛 토큰으로 남의 일정을 옮기지 못하게 한다. */
    private boolean currentOrJustRotated(RefreshToken token) {
        if (token.getSessionId() != null && !sessions.active(token.getUserId(), token.getSessionId())) return false;
        return !token.isRevoked() || clock.millis() - token.getRevokedAt() <= AuthService.REUSE_GRACE_MS;
    }

    /**
     * 로그인한 회원에게 비회원의 일정·대화·생성 기록을 옮긴다. 호출한 로그인 트랜잭션 안에서 돌아 둘 중 하나만 반영되지 않는다.
     *
     * @param guestRefreshToken 브라우저가 가진 비회원 refresh 토큰. 이 토큰을 가진 사람만 그 비회원의 데이터를 옮길 수 있다
     * @return 옮긴 비회원 id. 옮길 것이 없거나 비회원 토큰이 아니면 비어 있다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Long> mergeInto(String guestRefreshToken, Long memberId) {
        if (guestRefreshToken == null || guestRefreshToken.isBlank()) return Optional.empty();
        Long guestId = refreshTokenRepository.findByToken(guestRefreshToken)
                .filter(this::currentOrJustRotated)
                .map(RefreshToken::getUserId)
                .orElse(null);
        if (guestId == null || guestId.equals(memberId)) return Optional.empty();
        // 탈퇴와 겹치면 탈퇴가 회원 행을 배타 잠금하므로, 탈퇴한 회원에게 옮기지 않는다.
        activeUserGuard.lockActive(memberId);
        User guest = userRepository.findByIdForUpdate(guestId).orElse(null);
        if (guest == null || !guest.isGuest() || guest.isWithdrawn()) return Optional.empty();
        if (refreshTokenRepository.findByToken(guestRefreshToken)
                .filter(t -> guestId.equals(t.getUserId())).filter(this::currentOrJustRotated).isEmpty()) {
            return Optional.empty();
        }
        if (guest.getMergedIntoUserId() != null) {
            if (!guest.getMergedIntoUserId().equals(memberId)) {
                log.warn("이미 다른 회원에 합친 비회원 토큰 guest={} member={}", guestId, memberId);
            }
            return Optional.empty();
        }

        // 진행 중 대화는 한 사람에 하나라서, 방금까지 쓰던 비회원 대화를 남기고 회원의 이전 대화는 보관한다.
        Optional<TripChatSession> guestChat = chatRepository.findActive(guestId);
        if (guestChat.isPresent()) {
            chatRepository.findActive(memberId).ifPresent(chat -> {
                chat.archive();
                chatRepository.flush();
            });
        }
        int chats = chatRepository.reassignOwner(guestId, memberId);
        int itineraries = itineraryRepository.reassignOwner(guestId, memberId);
        editEventRepository.reassignOwner(guestId, memberId);
        traceRepository.reassignOwner(guestId, memberId);
        guest.markMergedInto(memberId);

        afterCommit("비회원 토큰 삭제", () -> refreshTokenRepository.deleteByUserId(guestId));
        afterCommit("비회원 access 토큰 차단", () -> withdrawnUserRegistry.mark(guestId));
        afterCommit("비회원 차단 카운터 이전", () -> generationPolicyService.carryGuestCounters(guestId, memberId));
        log.info("비회원 합치기 guest={} member={} itineraries={} chats={}", guestId, memberId, itineraries, chats);
        return Optional.of(guestId);
    }

    private void checkIssueLimit(String clientIp) {
        String key = ISSUE_KEY_PREFIX + (clientIp == null ? "unknown" : clientIp);
        long count;
        try {
            redisTemplate.opsForValue().setIfAbsent(key, "0", ISSUE_WINDOW);
            Long incremented = redisTemplate.opsForValue().increment(key);
            count = incremented == null ? 0 : incremented;
            Long ttl = redisTemplate.getExpire(key);
            if (ttl != null && ttl == -1) redisTemplate.expire(key, ISSUE_WINDOW);
        } catch (RuntimeException e) {
            // 한도를 셀 수 없으면 비회원 발급만 막고 기존 사용자는 그대로 쓴다.
            log.warn("비회원 발급 한도 확인 실패: {}", e.getMessage());
            throw new RateLimitedException(ErrorCode.GUEST_ISSUE_LIMITED, 60);
        }
        if (count > properties.issuePerIpHour()) {
            Long ttl = redisTemplate.getExpire(key);
            abuseSignals.recordRejection(clientIp);
            throw new RateLimitedException(ErrorCode.GUEST_ISSUE_LIMITED, ttl == null || ttl < 0 ? 3600 : ttl);
        }
    }

    private OAuthLoginResult tokensFor(User guest) {
        String refreshToken = jwtTokenProvider.createRefreshToken();
        long lifetime = refreshLifetimeMs(guest);
        String id = sessions.open(guest.getId(), lifetime);
        String accessToken = jwtTokenProvider.createAccessToken(guest.getId(), guest.getRole().name(), id, lifetime);
        RefreshTokenWriter.issue(refreshTokenRepository, sessions, RefreshToken.builder()
                .token(refreshToken).userId(guest.getId()).sessionId(id).expiration(lifetime).build());
        return new OAuthLoginResult(accessToken, refreshToken, false, lifetime, ProfileResponse.from(guest));
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    /** 단계마다 따로 돌려 한 단계가 실패해도 나머지 정리는 한다. 토큰 삭제가 실패해도 refresh는 합친 상태를 보고 거부한다. */
    private static void afterCommit(String step, Runnable action) {
        Runnable quiet = () -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log.warn("비회원 합치기 뒤 {} 실패", step);
            }
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            quiet.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                quiet.run();
            }
        });
    }
}
