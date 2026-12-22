package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class GenerationJobsIntegrationTest {
    @MockitoBean S3Client s3;
    @Autowired GenerationJobs jobs;
    @Autowired UserRepository users;
    @Autowired ItineraryRepository itineraries;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired TravelPlannerService service;
    @Autowired GenerationAdmission admission;

    private static final LocalDate DATE = LocalDate.of(2027, 4, 13);

    private GenerationRequester guest() {
        var user = users.saveAndFlush(User.guest(UUID.randomUUID().toString().substring(0, 12), OffsetDateTime.now()));
        return new GenerationRequester(user.getId(), true, "192.0.2.3");
    }

    private static ItineraryGenerateRequest input(String destination) {
        return new ItineraryGenerateRequest(ItineraryGenerateRequest.PlanningMode.AUTO, destination, List.of("culture"),
                List.of("museum"), "normal", "walk", null, DATE, DATE.plusDays(1), null, null, null);
    }

    private String start(GenerationRequester caller) {
        String job = UUID.randomUUID().toString();
        assertThat(jobs.reserve(job, caller, "retry-key", input("부산"))).isNull();
        jobs.activate(job, caller.userId(), 0);
        return job;
    }

    private long commit(String job, long owner) {
        var itinerary = Itinerary.builder().userId(owner).title("일정").destination("부산")
                .startDate(DATE).endDate(DATE.plusDays(1)).build();
        long id = itineraries.saveAndFlush(itinerary).getId();
        jobs.saved(job, owner, id);
        return id;
    }

    private int count(long user) {
        return db.queryForObject("select count(*) from itineraries where user_id=?", Integer.class, user);
    }

    @Test
    void onlyOneWorkerAndOneCommit() throws Exception {
        var caller = guest();
        long owner = caller.userId();
        String job = start(caller);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<Boolean> worker = () -> {
                gate.await(5, TimeUnit.SECONDS);
                return jobs.begin(job, owner);
            };
            var a = pool.submit(worker);
            var b = pool.submit(worker);
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(false, true);
        }
        Long id = tx.execute(s -> commit(job, owner));
        assertThatThrownBy(() -> tx.execute(s -> commit(job, owner))).isInstanceOf(CancellationException.class);
        assertThat(count(owner)).isOne();
        assertThat(service.getResult(job, owner)).isEqualTo(id);
        assertThatThrownBy(() -> service.getResult(job, -1L)).isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(jobs.reserve(UUID.randomUUID().toString(), caller, "retry-key", input("부산"))).isEqualTo(job);
        assertThatThrownBy(() -> jobs.reserve(UUID.randomUUID().toString(), caller, "retry-key", input("서울")))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(ErrorCode.GENERATION_ALREADY_IN_PROGRESS);
        admission.settle(job, false);
        admission.settle(job, true);
        assertThat(admission.guestUsage(owner).used()).isOne();
        assertThat(admission.guestUsage(owner).reserved()).isZero();
    }

    @Test
    void rollbackThenCancelCannotConsumeQuotaOrKeepADraft() {
        var caller = guest();
        String job = start(caller);
        assertThat(jobs.begin(job, caller.userId())).isTrue();
        tx.executeWithoutResult(s -> {
            commit(job, caller.userId());
            s.setRollbackOnly();
        });
        assertThat(count(caller.userId())).isZero();
        assertThat(jobs.find(job).state()).isEqualTo("RUNNING");
        assertThat(jobs.usage(caller.userId()).used()).isZero();
        service.cancelActiveJob(caller.userId());
        assertThatThrownBy(() -> tx.execute(s -> commit(job, caller.userId()))).isInstanceOf(CancellationException.class);
        assertThat(count(caller.userId())).isZero();
        assertThat(jobs.usage(caller.userId()).reserved()).isZero();
    }

    @Test
    void expiredWorkerCannotOverwriteRetry() {
        var caller = guest();
        var old = start(caller);
        assertThat(jobs.begin(old, caller.userId())).isTrue();
        db.update("update generation_jobs set deadline=clock_timestamp()-interval '1 second' where job_id=?",
                UUID.fromString(old));
        assertThatThrownBy(() -> tx.execute(s -> commit(old, caller.userId()))).isInstanceOf(CancellationException.class);
        var next = start(caller);
        assertThat(jobs.begin(next, caller.userId())).isTrue();
        tx.executeWithoutResult(s -> commit(next, caller.userId()));
        assertThat(jobs.find(old).state()).isEqualTo("EXPIRED");
        assertThat(count(caller.userId())).isOne();
        assertThat(jobs.usage(caller.userId()).used()).isOne();
    }

    @Test
    void expiredQueueEntryIsNotASecondWorker() {
        var user = guest();
        var job = start(user);
        db.update("update generation_jobs set deadline=clock_timestamp()-interval '1 second' where job_id=?",
                UUID.fromString(job));
        assertThatThrownBy(() -> jobs.begin(job, user.userId())).isInstanceOf(CancellationException.class);
        jobs.fail(job);
        assertThat(jobs.find(job).state()).isEqualTo("EXPIRED");
        assertThat(jobs.usage(user.userId()).reserved()).isZero();
        assertThat(count(user.userId())).isZero();
    }

    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;

    @Test
    void failedConfirmationRestoresPreviousOwnerWithoutExecuting() {
        var caller = guest();
        var previous = start(caller);
        long owner = caller.userId();
        String key = GenerationAdmission.ACTIVE_USER_KEY + owner;
        redis.opsForValue().set(key, previous, java.time.Duration.ofMinutes(2));
        try {
            String rejected = tx.execute(status -> {
                openTestWindow();
                String fresh = service.newIntent(input("서울"), caller);
                var job = service.startGeneration(input("서울"), caller, fresh).jobId();
                status.setRollbackOnly();
                return job;
            });
            assertThat(jobs.find(rejected)).isNull();
            assertThat(jobs.find(previous).state()).isEqualTo("RUNNING");
            assertThat(redis.opsForValue().get(key)).isEqualTo(previous);
            assertThat(count(owner)).isZero();
        } finally {
            service.cancelActiveJob(owner);
        }
    }

    @Test
    void cleanupKeepsOnlyLiveChatLinksAndDeletedJobsCannotBeReplayed() {
        var caller = guest();
        long user = caller.userId();
        String job = start(caller);
        assertThat(jobs.begin(job, user)).isTrue();
        long id = tx.execute(s -> commit(job, user));
        jobs.settled(job);
        var chat = UUID.randomUUID();
        try {
            db.update("""
                    insert into trip_chat_sessions(id,user_id,status,client_request_id,job_id,state,version,expires_at)
                    values (?,?,'CONFIRMED',?,?,'{}',2,now()+interval '1 hour')
                    """, chat, user, chat.toString(), job);
            db.update("update generation_jobs set created_at=now()-interval '25 hours' where job_id=?", UUID.fromString(job));
            jobs.pendingSettlements();
            assertThat(jobs.find(job)).isNotNull();
            assertThat(service.getResult(job, user)).isEqualTo(id);
            db.update("update itineraries set deleted_at=now() where id=?", id);
            assertThatThrownBy(() -> jobs.reserve(UUID.randomUUID().toString(), caller, "retry-key", input("부산")))
                    .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(ErrorCode.GENERATION_ALREADY_IN_PROGRESS);
            assertThatThrownBy(() -> service.getResult(job, user)).isInstanceOf(BusinessException.class);
            db.update("update trip_chat_sessions set expires_at=now()-interval '1 second' where id=?", chat);
            jobs.pendingSettlements();
            assertThat(jobs.find(job)).isNull();
            assertThat(jobs.usage(user).used()).isOne();
        } finally {
            db.update("delete from trip_chat_sessions where id=? and user_id=?", chat, user);
        }
    }

    @Test
    void loginTransfersRetryAccessButNotTheGuestDebit() {
        var caller = guest();
        long user = caller.userId();
        String job = start(caller);
        assertThat(jobs.begin(job, user)).isTrue();
        long id = tx.execute(s -> commit(job, user));
        var member = users.saveAndFlush(User.builder().email(UUID.randomUUID() + "@invalid").build());
        long owner = member.getId();
        tx.executeWithoutResult(s -> {
            db.update("update itineraries set user_id=? where id=?", owner, id);
            db.update("update users set merged_into_user_id=? where id=?", owner, user);
        });
        var login = new GenerationRequester(owner, false, "192.0.2.3");
        assertThat(jobs.reserve(UUID.randomUUID().toString(), login, "retry-key", input("부산"))).isEqualTo(job);
        assertThat(service.getResult(job, owner)).isEqualTo(id);
        assertThat(jobs.usage(user).used()).isOne();
        assertThat(jobs.usage(owner)).isNull();
        assertThat(count(owner)).isOne();
    }

    // 전환 창과 두 트리거는 이 테스트의 롤백 트랜잭션 안에만 존재한다.
    private void openTestWindow() {
        db.execute("""
                create trigger generation_writer_fence before insert on itineraries
                for each row execute function generation_require_writer()
                """);
        db.execute("""
                create constraint trigger generation_commit_fence after insert on itineraries
                deferrable initially deferred for each row execute function generation_require_commit()
                """);
        db.update("update generation_window set mode='OPEN', epoch=gen_random_uuid() where singleton");
    }

    @Test
    void onePermitBindsOwnerContentAndWindow() {
        var user = guest();
        var other = guest();
        var request = input("서울");
        tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            openTestWindow();
            String fresh = service.newIntent(request, user);
            var next = UUID.randomUUID().toString();
            assertThat(jobs.reserve(next, user, fresh, request)).isNull();
            jobs.authorize(next, user, true);
            jobs.activate(next, user.userId(), 0);
            assertThat(jobs.begin(next, user.userId())).isTrue();
            jobs.prepareSave(next, user.userId());
            long original = commit(next, user.userId());
            db.execute("set constraints generation_commit_fence immediate");
            assertThat(jobs.reserve(UUID.randomUUID().toString(), user, fresh, request)).isEqualTo(next);
            assertThat(jobs.find(next).itinerary()).isEqualTo(original);
            assertThat(jobs.usage(user.userId()).used()).isOne();
            assertThat(count(user.userId())).isOne();
            assertThat(db.queryForObject("select count(*) from generation_permits where user_id=?",
                    Integer.class, user.userId())).isZero();
            assertThat(count(other.userId())).isZero();
        });
    }

    @Test
    void unprovenRetriesNeverReachGeneration() {
        var user = guest();
        var other = guest();
        for (String reason : List.of("missing", "wrongOwner", "changed", "rotated", "expired", "chatOnly", "usageLost")) {
            tx.executeWithoutResult(s -> {
                s.setRollbackOnly();
                openTestWindow();
                String fresh = service.newIntent(input("서울"), user);
                switch (reason) {
                    case "rotated" -> db.update("update generation_window set epoch=gen_random_uuid()");
                    case "chatOnly" -> db.update("update generation_window set mode='CHAT'");
                    case "expired" -> db.update("update generation_permits set expires_at=now() where user_id=?",user.userId());
                    case "usageLost" -> db.update("delete from generation_guest_usage where user_id=?",user.userId());
                }
                var caller = reason.equals("wrongOwner") ? other : user;
                String key = reason.equals("missing") ? "old-request" : fresh;
                var request = input(reason.equals("changed") ? "부산" : "서울");
                assertThatThrownBy(() -> service.startGeneration(request, caller, key))
                        .as(reason).isInstanceOf(BusinessException.class);
                assertThat(count(caller.userId())).isZero();
                assertThat(db.queryForObject("select count(*) from generation_jobs where user_id=? and state='RUNNING'",
                        Integer.class, caller.userId())).isZero();
            });
        }
    }
}
