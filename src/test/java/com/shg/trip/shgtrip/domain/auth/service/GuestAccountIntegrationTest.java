package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.dto.OAuthLoginResult;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.tripchat.entity.TripChatSession;
import com.shg.trip.shgtrip.domain.tripchat.entity.TripChatStatus;
import com.shg.trip.shgtrip.domain.tripchat.repository.TripChatSessionRepository;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.entity.UserRole;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.security.WithdrawnUserRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
class GuestAccountIntegrationTest {

    @MockBean S3Client s3Client;

    @Autowired GuestAccountService guestAccountService;
    @Autowired AuthService authService;
    @Autowired GuestPurgeJob guestPurgeJob;
    @Autowired UserRepository userRepository;
    @Autowired ItineraryRepository itineraryRepository;
    @Autowired TripChatSessionRepository chatRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired WithdrawnUserRegistry withdrawnUserRegistry;
    @Autowired ActiveUserGuard activeUserGuard;
    @Autowired StringRedisTemplate redis;
    @Autowired TransactionTemplate tx;

    private final List<Long> users = new ArrayList<>();
    private final List<String> ips = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        tx.executeWithoutResult(s -> users.forEach(id -> {
            chatRepository.deleteByUserId(id);
            itineraryRepository.deleteAllByUserId(id);
        }));
        users.forEach(id -> {
            refreshTokenRepository.deleteByUserId(id);
            userRepository.deleteById(id);
        });
        ips.forEach(ip -> redis.delete("guest:issue:" + ip));
    }

    private String newIp() {
        String ip = "198.19." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256);
        ips.add(ip);
        return ip;
    }

    private OAuthLoginResult issueGuest(String ip) {
        OAuthLoginResult result = guestAccountService.issue(ip);
        users.add(result.profile().id());
        return result;
    }

    private Long member() {
        Long id = userRepository.save(User.builder().email("member-it@invalid").nickname("회원" + System.nanoTime() % 100000)
                .build()).getId();
        users.add(id);
        return id;
    }

    private Long itineraryOf(Long userId, String title) {
        return itineraryRepository.save(Itinerary.builder().userId(userId).title(title).destination("부산")
                .startDate(java.time.LocalDate.of(2027, 3, 1)).endDate(java.time.LocalDate.of(2027, 3, 2)).build()).getId();
    }

    private Optional<Long> merge(String token, Long memberId) {
        Optional<Long> result = tx.execute(s -> guestAccountService.mergeInto(token, memberId));
        return result;
    }

    private TripChatSession chatOf(Long userId, String requestId) {
        return chatRepository.saveAndFlush(TripChatSession.start(userId, requestId, "{\"schemaVersion\":1}",
                OffsetDateTime.now().plusDays(14)));
    }

    @Test
    @DisplayName("비회원 발급은 GUEST 역할 사용자와 30일 refresh 토큰을 만들고, 같은 IP는 시간당 5명까지다")
    void issuesGuestWithIpLimit() {
        String ip = newIp();
        OAuthLoginResult first = issueGuest(ip);

        User guest = userRepository.findById(first.profile().id()).orElseThrow();
        assertThat(guest.getRole()).isEqualTo(UserRole.GUEST);
        assertThat(first.profile().guest()).isTrue();
        assertThat(first.refreshMaxAge()).isEqualTo(java.time.Duration.ofDays(30).toMillis());
        assertThat(refreshTokenRepository.findByToken(first.refreshToken())).isPresent();

        for (int i = 0; i < 4; i++) issueGuest(ip);
        assertThatThrownBy(() -> issueGuest(ip))
                .extracting("errorCode").isEqualTo(ErrorCode.GUEST_ISSUE_LIMITED);
        issueGuest(newIp());
    }

    @Test
    @DisplayName("로그인하면 비회원 일정·진행 중 대화를 회원으로 옮기고, 같은 요청을 다시 보내도 중복·손실이 없다")
    void mergesGuestIntoMemberIdempotently() {
        OAuthLoginResult guestLogin = issueGuest(newIp());
        Long guestId = guestLogin.profile().id();
        Long memberId = member();
        Long guestTrip = itineraryOf(guestId, "비회원 일정");
        Long memberTrip = itineraryOf(memberId, "회원 일정");
        TripChatSession memberChat = chatOf(memberId, "member-chat");
        TripChatSession guestChat = chatOf(guestId, "guest-chat");

        Optional<Long> merged = merge(guestLogin.refreshToken(), memberId);
        Optional<Long> again = merge(guestLogin.refreshToken(), memberId);

        assertThat(merged).contains(guestId);
        assertThat(again).isEmpty();
        assertThat(itineraryRepository.findById(guestTrip).orElseThrow().getUserId()).isEqualTo(memberId);
        assertThat(itineraryRepository.findById(memberTrip).orElseThrow().getUserId()).isEqualTo(memberId);
        assertThat(chatRepository.findActive(memberId).map(TripChatSession::getId)).contains(guestChat.getId());
        assertThat(chatRepository.findById(memberChat.getId()).orElseThrow().getStatus()).isEqualTo(TripChatStatus.ARCHIVED);
        assertThat(userRepository.findById(guestId).orElseThrow().getMergedIntoUserId()).isEqualTo(memberId);
        // 비회원 토큰은 더 쓰지 않는다.
        assertThat(refreshTokenRepository.findByUserId(guestId)).isEmpty();
        assertThat(withdrawnUserRegistry.isWithdrawn(guestId)).isTrue();
        // 전환 중에 끝난 생성은 회원 소유로 저장된다.
        Long owner = tx.execute(s -> activeUserGuard.lockOwner(guestId));
        assertThat(owner).isEqualTo(memberId);
        assertThat(activeUserGuard.sameOwner(guestId, memberId)).isTrue();
        assertThat(activeUserGuard.sameOwner(guestId, memberId + 1)).isFalse();
    }

    @Test
    @DisplayName("다른 사람의 토큰·회원 토큰·모르는 토큰으로는 아무것도 옮기지 않는다")
    void ignoresNonGuestTokens() {
        Long memberId = member();
        Long otherMember = member();
        Long otherTrip = itineraryOf(otherMember, "다른 회원 일정");
        refreshTokenRepository.save(com.shg.trip.shgtrip.domain.auth.entity.RefreshToken.builder()
                .token("member-token-" + otherMember).userId(otherMember).expiration(60_000).build());

        assertThat(merge("member-token-" + otherMember, memberId)).isEmpty();
        assertThat(merge("no-such-token", memberId)).isEmpty();
        assertThat(merge(null, memberId)).isEmpty();
        assertThat(itineraryRepository.findById(otherTrip).orElseThrow().getUserId()).isEqualTo(otherMember);
    }

    @Test
    @DisplayName("보존 기간이 지난 비회원만 일정과 함께 지우고, 회원에 합친 비회원은 남긴다")
    void purgesIdleGuestsOnly() {
        Long idle = issueGuest(newIp()).profile().id();
        Long active = issueGuest(newIp()).profile().id();
        Long idleTrip = itineraryOf(idle, "오래된 일정");
        Long activeTrip = itineraryOf(active, "최근 일정");
        tx.executeWithoutResult(s -> userRepository.touch(idle, OffsetDateTime.now().minusDays(40)));

        guestPurgeJob.purge();

        assertThat(itineraryRepository.findById(idleTrip)).isEmpty();
        assertThat(userRepository.findById(idle).orElseThrow().isWithdrawn()).isTrue();
        assertThat(itineraryRepository.findById(activeTrip)).isPresent();
        assertThat(userRepository.findById(active).orElseThrow().isWithdrawn()).isFalse();
    }

    @Test
    @DisplayName("합친 비회원의 남은 토큰은 갱신을 거부하고, 합친 비회원으로는 새 대화를 만들 수 없다")
    void mergedGuestTokensRejected() {
        OAuthLoginResult guestLogin = issueGuest(newIp());
        Long guestId = guestLogin.profile().id();
        Long memberId = member();
        merge(guestLogin.refreshToken(), memberId);
        String leftover = "leftover-" + guestId;
        refreshTokenRepository.save(com.shg.trip.shgtrip.domain.auth.entity.RefreshToken.builder()
                .token(leftover).userId(guestId).expiration(60_000).build());

        assertThatThrownBy(() -> authService.refreshAccessToken(leftover))
                .extracting("errorCode").isEqualTo(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        assertThatThrownBy(() -> activeUserGuard.requireActive(guestId))
                .extracting("errorCode").isEqualTo(ErrorCode.USER_WITHDRAWN);
    }

    @Test
    @DisplayName("갱신 유예가 지난 회전된 비회원 토큰으로는 데이터를 옮기지 않는다")
    void rotatedGuestTokenOutsideGraceRejected() {
        OAuthLoginResult guestLogin = issueGuest(newIp());
        Long guestId = guestLogin.profile().id();
        Long trip = itineraryOf(guestId, "비회원 일정");
        var token = refreshTokenRepository.findByToken(guestLogin.refreshToken()).orElseThrow();
        token.revoke("next-" + guestId);
        org.springframework.test.util.ReflectionTestUtils.setField(token, "revokedAt",
                System.currentTimeMillis() - 60_000);
        refreshTokenRepository.save(token);

        assertThat(merge(guestLogin.refreshToken(), member())).isEmpty();
        assertThat(itineraryRepository.findById(trip).orElseThrow().getUserId()).isEqualTo(guestId);
    }

    @Test
    @DisplayName("탈퇴한 회원에게는 비회원 데이터를 옮기지 않는다")
    void doesNotMergeIntoWithdrawnMember() {
        OAuthLoginResult guestLogin = issueGuest(newIp());
        Long memberId = member();
        tx.executeWithoutResult(s -> userRepository.findById(memberId).orElseThrow().withdraw());

        assertThatThrownBy(() -> merge(guestLogin.refreshToken(), memberId))
                .extracting("errorCode").isEqualTo(ErrorCode.USER_WITHDRAWN);
        assertThat(userRepository.findById(guestLogin.profile().id()).orElseThrow().getMergedIntoUserId()).isNull();
    }

    @Test
    @DisplayName("같은 비회원으로 두 로그인이 동시에 합치기를 해도 한 번만 옮겨지고 일정이 중복·손실되지 않는다")
    void concurrentMergesMoveOnce() throws Exception {
        OAuthLoginResult guestLogin = issueGuest(newIp());
        Long guestId = guestLogin.profile().id();
        Long memberId = member();
        List<Long> trips = List.of(itineraryOf(guestId, "a"), itineraryOf(guestId, "b"), itineraryOf(guestId, "c"));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        var results = new java.util.concurrent.ConcurrentLinkedQueue<Optional<Long>>();
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                start.await();
                results.add(merge(guestLogin.refreshToken(), memberId));
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        assertThat(results).hasSize(2);
        assertThat(results.stream().filter(Optional::isPresent).count()).isEqualTo(1);
        assertThat(trips).allSatisfy(id ->
                assertThat(itineraryRepository.findById(id).orElseThrow().getUserId()).isEqualTo(memberId));
    }
}
