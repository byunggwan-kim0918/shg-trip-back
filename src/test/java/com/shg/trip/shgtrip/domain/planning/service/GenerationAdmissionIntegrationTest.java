package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.global.config.GuestProperties;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import com.shg.trip.shgtrip.global.llm.LlmBudgetProperties;
import com.shg.trip.shgtrip.global.llm.LlmUsageMeter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 여러 서버·동시 요청에서도 비회원 한도를 넘지 않는지 실제 Valkey Lua로 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
class GenerationAdmissionIntegrationTest {

    @MockBean
    S3Client s3Client;

    @Autowired
    StringRedisTemplate redis;

    private final List<String> jobs = new ArrayList<>();
    private final List<Long> users = new ArrayList<>();
    private final List<String> ips = new ArrayList<>();
    private final List<String> scopes = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String job : jobs) {
            redis.opsForZSet().remove(GenerationAdmission.ACTIVE_KEY, job);
            redis.delete(GenerationAdmission.ADMISSION_KEY + job);
        }
        for (Long user : users) {
            redis.delete(List.of(GenerationAdmission.INTERVAL_KEY + user, GenerationAdmission.GUEST_USED_KEY + user,
                    GenerationAdmission.GUEST_RESERVED_KEY + user, GenerationAdmission.MEMBER_DAY_KEY + user));
        }
        for (String ip : ips) redis.delete(GenerationAdmission.GUEST_IP_KEY + ip);
        for (String job : jobs) redis.delete(GenerationAdmission.COUNTED_KEY + job);
        for (Long user : users) redis.delete(GenerationAdmission.ACTIVE_USER_KEY + user);
        for (String scope : scopes) {
            redis.delete(redis.keys("llm:cost:" + scope + ":*"));
        }
    }

    private GenerationAdmission admission(Duration interval, int ipDaily, Duration reservationTtl) {
        return admission(interval, ipDaily, reservationTtl, 0, openMeter());
    }

    private GenerationAdmission admission(Duration interval, int ipDaily, Duration reservationTtl, int memberDaily,
                                          LlmUsageMeter meter) {
        return new GenerationAdmission(redis,
                new GenerationLimitProperties(interval, 5, ipDaily, memberDaily, 1000, 1_000_000, reservationTtl),
                GuestProperties.defaults(), meter, Clock.systemUTC(), org.mockito.Mockito.mock(GenerationJobs.class));
    }

    /** 테스트마다 다른 묶음이라 다른 테스트·로컬 실행의 사용량과 섞이지 않는다. */
    private LlmUsageMeter meterWithScope(String scope, String dailyUsd) {
        scopes.add(scope);
        return new LlmUsageMeter(redis, new LlmBudgetProperties(new java.math.BigDecimal(dailyUsd),
                new java.math.BigDecimal("0.5"), null, null, scope), Clock.systemUTC());
    }

    private LlmUsageMeter openMeter() {
        return meterWithScope("it-" + UUID.randomUUID(), "0");
    }

    private long newUser() {
        long id = 9_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
        users.add(id);
        return id;
    }

    private String newIp() {
        String ip = "198.18." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256);
        ips.add(ip);
        return ip;
    }

    private String newJob() {
        String job = UUID.randomUUID().toString();
        jobs.add(job);
        return job;
    }

    @Test
    @DisplayName("한 비회원이 동시에 20번 요청해도 진행 중 예약과 확정 횟수의 합은 5를 넘지 않는다")
    void concurrentGuestRequestsNeverExceedTotal() throws Exception {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMinutes(5));
        long guest = newUser();
        String ip = newIp();
        List<String> candidates = new ArrayList<>();
        for (int i = 0; i < 20; i++) candidates.add(newJob());
        ConcurrentLinkedQueue<String> admitted = new ConcurrentLinkedQueue<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(20);
        for (String job : candidates) {
            pool.submit(() -> {
                start.await();
                try {
                    admission.admit(job, guest, true, ip);
                    admitted.add(job);
                } catch (RateLimitedException ignored) {
                    // 간격·한도 거부
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        assertThat(admitted.size()).isBetween(1, 5);
        assertThat(admission.guestUsage(guest).reserved()).isEqualTo(admitted.size());
        admitted.forEach(job -> admission.settle(job, true));

        // 남은 횟수를 하나씩 채우면 정확히 5번째에서 멈춘다.
        int successes = admitted.size();
        while (true) {
            Thread.sleep(5);
            String job = newJob();
            try {
                admission.admit(job, guest, true, ip);
            } catch (RateLimitedException e) {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GENERATION_QUOTA_EXCEEDED);
                break;
            }
            admission.settle(job, true);
            successes++;
            assertThat(successes).isLessThanOrEqualTo(5);
        }
        assertThat(successes).isEqualTo(5);
        assertThat(admission.guestUsage(guest).remaining()).isZero();
    }

    @Test
    @DisplayName("실패·취소로 끝난 생성은 횟수를 돌려주고, 같은 작업을 두 번 확정해도 한 번만 센다")
    void failureReturnsReservationAndSuccessCountsOnce() {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMinutes(5));
        long guest = newUser();
        String ip = newIp();

        String failed = newJob();
        admission.admit(failed, guest, true, ip);
        admission.settle(failed, false);
        assertThat(admission.guestUsage(guest).used()).isZero();
        assertThat(admission.guestUsage(guest).reserved()).isZero();

        String ok = newJob();
        sleep(5);
        admission.admit(ok, guest, true, ip);
        admission.settle(ok, true);
        admission.settle(ok, true);
        admission.settle(ok, false);
        assertThat(admission.guestUsage(guest).used()).isEqualTo(1);
        assertThat(redis.opsForZSet().score(GenerationAdmission.ACTIVE_KEY, ok)).isNull();
    }

    @Test
    @DisplayName("서버가 반환하지 못한 예약은 만료 시각이 지나면 스스로 풀린다")
    void orphanReservationExpires() {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMillis(200));
        long guest = newUser();
        for (int i = 0; i < 5; i++) {
            admission.admit(newJob(), guest, true, newIp());
            sleep(5);
        }
        assertThatThrownBy(() -> admission.admit(newJob(), guest, true, newIp()))
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_QUOTA_EXCEEDED);

        sleep(300);
        admission.admit(newJob(), guest, true, newIp());
    }

    @Test
    @DisplayName("회원은 총횟수 없이 연속 요청 간격만 지키고, 실패로 되돌린 입장은 간격도 푼다")
    void memberIntervalOnly() {
        GenerationAdmission admission = admission(Duration.ofSeconds(30), 1000, Duration.ofMinutes(5));
        long member = newUser();
        String first = newJob();
        admission.admit(first, member, false, null);

        assertThatThrownBy(() -> admission.admit(newJob(), member, false, null))
                .isInstanceOf(RateLimitedException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_TOO_FREQUENT);
        assertThat(admission.secondsUntilNextAllowed(member)).isBetween(1L, 30L);

        admission.abort(first, member);
        admission.admit(newJob(), member, false, null);
    }

    @Test
    @DisplayName("같은 IP의 비회원 생성 시도는 사람을 바꿔도 하루 상한에서 멈춘다")
    void guestIpDailyCap() {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 2, Duration.ofMinutes(5));
        String ip = newIp();
        admission.admit(newJob(), newUser(), true, ip);
        admission.admit(newJob(), newUser(), true, ip);

        assertThatThrownBy(() -> admission.admit(newJob(), newUser(), true, ip))
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_DAILY_LIMIT);
        admission.admit(newJob(), newUser(), true, newIp());
        admission.admit(newJob(), newUser(), false, ip);
    }

    @Test
    @DisplayName("회원은 기본 설정에서 일일 상한 없이 간격만 지키면 계속 만들 수 있다")
    void memberHasNoDailyCapByDefault() {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMinutes(5));
        long member = newUser();
        for (int i = 0; i < 40; i++) {
            String job = newJob();
            admission.admit(job, member, false, null);
            admission.settle(job, true);
            sleep(3);
        }
    }

    @Test
    @DisplayName("조건을 바꿔 다시 만들면 곧 취소될 진행 중 작업의 예약은 세지 않는다")
    void restartDoesNotCountOwnRunningReservation() {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMinutes(5));
        long guest = newUser();
        String ip = newIp();
        for (int i = 0; i < 4; i++) {
            String job = newJob();
            admission.admit(job, guest, true, ip);
            admission.settle(job, true);
            sleep(3);
        }
        String running = newJob();
        admission.admit(running, guest, true, ip);
        redis.opsForValue().set(GenerationAdmission.ACTIVE_USER_KEY + guest, running);
        sleep(3);

        String restarted = newJob();
        admission.admit(restarted, guest, true, ip);
        redis.opsForValue().set(GenerationAdmission.ACTIVE_USER_KEY + guest, restarted);
        admission.settle(running, false);
        sleep(3);

        admission.settle(restarted, true);
        assertThat(admission.guestUsage(guest).used()).isEqualTo(5);
        assertThatThrownBy(() -> admission.admit(newJob(), guest, true, ip))
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_QUOTA_EXCEEDED);
    }

    @Test
    @DisplayName("취소로 예약을 먼저 돌려준 뒤 저장까지 끝난 작업도 정확히 한 번 센다")
    void successAfterReleaseCountsOnce() {
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMinutes(5));
        long guest = newUser();
        String job = newJob();
        admission.admit(job, guest, true, newIp());

        admission.settle(job, false);
        admission.settle(job, true);
        admission.settle(job, true);

        assertThat(admission.guestUsage(guest).used()).isEqualTo(1);
        assertThat(admission.guestUsage(guest).reserved()).isZero();
    }

    @Test
    @DisplayName("오늘 LLM 비용이 비회원 몫을 넘으면 비회원만, 상한을 넘으면 모두 새 생성을 막는다")
    void llmBudgetGatesNewGenerations() {
        String scope = "it-" + UUID.randomUUID();
        LlmUsageMeter meter = meterWithScope(scope, "1");
        GenerationAdmission admission = admission(Duration.ofMillis(1), 1000, Duration.ofMinutes(5), 0, meter);
        String key = "llm:cost:" + scope + ":" + java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));

        redis.opsForValue().set(key, "600000");
        assertThatThrownBy(() -> admission.admit(newJob(), newUser(), true, newIp()))
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_SERVER_BUSY);
        admission.admit(newJob(), newUser(), false, null);

        redis.opsForValue().set(key, "1000000");
        assertThatThrownBy(() -> admission.admit(newJob(), newUser(), false, null))
                .isInstanceOf(RateLimitedException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.GENERATION_SERVER_BUSY);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
