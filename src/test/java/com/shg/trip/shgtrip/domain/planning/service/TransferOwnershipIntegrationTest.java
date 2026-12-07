package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.*;
import software.amazon.awssdk.services.s3.S3Client;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@Tag("integration")
@SpringBootTest(properties = {"routing.resume-transfers=true", "routing.recovery-initial-delay-ms=600000"})
@ActiveProfiles("test")
class TransferOwnershipIntegrationTest {
    @MockitoBean S3Client s3;
    @Autowired StringRedisTemplate redis;
    @Autowired ObjectMapper mapper;
    @Autowired ItinerarySaveHelper saveHelper;
    @Autowired ItineraryRepository itineraries;
    @Autowired UserRepository users;

    @Test void 두_인스턴스가_권역과_그래프_기동을_공유하고_취소와_다른_판을_거부한다() throws Exception {
        String pin = UUID.randomUUID().toString().replace("-","").repeat(2);
        var target = new OtpTaskStartup.Target(pin,"test-otp:1");
        var config = new OtpTaskStartup.Config("test","private","sg",Map.of("otp-a",target,"otp-b",target));
        var ecs = mock(EcsClient.class);
        when(ecs.listTasks(org.mockito.ArgumentMatchers.<Consumer<ListTasksRequest.Builder>>any()))
                .thenReturn(ListTasksResponse.builder().build());
        when(ecs.runTask(org.mockito.ArgumentMatchers.<Consumer<RunTaskRequest.Builder>>any()))
                .thenReturn(RunTaskResponse.builder().tasks(Task.builder().build()).build());
        var one = new OtpTaskStartup(config,redis,ecs);
        var two = new OtpTaskStartup(config,redis,ecs);
        one.ensure("otp-a",pin,()->false);
        one.ensure("otp-a","b".repeat(64),()->true);
        verifyNoInteractions(ecs);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(()->one.ensure("otp-a",pin,()->true));
            var b = pool.submit(()->two.ensure("otp-b",pin,()->true));
            a.get(); b.get();
        }
        verify(ecs,times(1)).runTask(org.mockito.ArgumentMatchers.<Consumer<RunTaskRequest.Builder>>any());
    }

    @Test void 대기중_인스턴스가_사라져도_한_작업자만_같은_내용을_이어받는다() throws Exception {
        String job=UUID.randomUUID().toString();
        var old = new TransferRecovery(redis,mapper,null,null,null,null,null,null,saveHelper);
        var next = new TransferRecovery(redis,mapper,null,null,null,null,null,null,saveHelper);
        var s=new TransferRecovery.Snapshot(job,1L,java.time.Instant.now(),null,null,null,null,null,List.of(),
                null,List.of(),List.of(),1,2,Map.of("otp","a".repeat(64)),Set.of(java.time.LocalDate.now()), 8500);
        assertThat(old.park(s)).isTrue();
        assertThat(next.park(s)).isFalse();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->next.take(job));
            var b=pool.submit(()->old.take(job));
            assertThat(java.util.stream.Stream.of(a.get(),b.get()).filter(Objects::nonNull).count()).isEqualTo(1);
        }
        assertThat(next.take(job)).isNull();
    }

    @Test void 다른_인스턴스가_기록을_인수해_유효한_작업만_재개한다() {
        var exec = mock(TripGenerationExecutor.class);
        doAnswer(call -> {
            assertThat(call.<java.util.function.BooleanSupplier>getArgument(2).getAsBoolean()).isTrue();
            return null;
        }).when(exec).recoverTransfer(any(), any(), any());
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("testExecutor", exec);
        var events = new GenerationEventLog(redis, mapper);
        var cancelled = new CancellationRegistry(redis);
        var results = new GenerationResultStore(redis);
        var admission = mock(GenerationAdmission.class);
        var first = new TransferRecovery(redis, mapper, null, null, events, admission, cancelled, results, saveHelper);
        var second = new TransferRecovery(redis, mapper, null, beans.getBeanProvider(TripGenerationExecutor.class),
                events, admission, cancelled, results, saveHelper);
        for (String state : List.of("active","cancelled","changed","saved","expired")) {
            String job = UUID.randomUUID().toString();
            long user = 90001L;
            String key = GenerationAdmission.ACTIVE_USER_KEY + user;
            events.register(job, user);
            redis.opsForValue().set(key, state.equals("changed") ? "replacement" : job, java.time.Duration.ofMinutes(2));
            if (state.equals("cancelled")) cancelled.cancel(job);
            if (state.equals("saved")) results.save(job, 10L, user);
            var s = new TransferRecovery.Snapshot(job,user,java.time.Instant.now().minusSeconds(state.equals("expired") ? 190 : 81),
                    null,null,null,null,null,List.of(),null,List.of(),List.of(),1,2,Map.of("otp","a".repeat(64)),
                    Set.of(java.time.LocalDate.now()), 8500);
            assertThat(first.park(s)).isTrue();
            second.recover(job);
            second.recover(job);
            if (state.equals("active")) verify(exec).recoverTransfer(eq(s), any(), any());
            if (state.equals("expired")) assertThat(events.readFrom(job,0)).anyMatch(e -> e.contains("QUALITY_GATE_FAILED"));
            if (state.equals("changed")) assertThat(redis.opsForValue().get(key)).isEqualTo("replacement");
            redis.delete(key);
        }
        verifyNoMoreInteractions(exec);
    }

    @Test void 인수_후_준비_확인_중_종료되면_같은_기록을_다른_작업자만_실행한다() {
        String job = UUID.randomUUID().toString();
        var first = new TransferRecovery(redis, mapper, null, null, null, null, null, null, saveHelper);
        var next = new TransferRecovery(redis, mapper, null, null, null, null, null, null, saveHelper);
        var snapshot = new TransferRecovery.Snapshot(job, 1L, java.time.Instant.now(), null, null, null, null,
                null, List.of(), null, List.of(), List.of(), 1, 2, Map.of("otp", "a".repeat(64)),
                Set.of(java.time.LocalDate.now()), 8500);

        assertThat(first.park(snapshot)).isTrue();
        String raw = first.reserve(job, "first");
        assertThat(raw).isNotNull();
        assertThat(next.reserve(job, "next")).isNull();

        // 기다리는 동안 인수 키만 만료된다. 대기 목록과 초안은 남아 있다.
        redis.delete("gen:transfer:v1:reserved:" + job);
        assertThat(next.reserve(job, "next")).isEqualTo(raw);
        assertThat(first.beginReserved(job, "first")).isFalse();
        assertThat(next.beginReserved(job, "next")).isTrue();
        assertThat(first.take(job)).isNull();
        assertThat(next.reserve(job, "third")).isNull();
    }

    @Test void 인수한_작업자가_종료되면_다시_처리하지_않고_만료_안내를_한_번_기록한다() {
        String job = UUID.randomUUID().toString();
        long user = 90002L;
        var events = new GenerationEventLog(redis, mapper);
        var admission = mock(GenerationAdmission.class);
        var cancelled = new CancellationRegistry(redis);
        var results = new GenerationResultStore(redis);
        var readiness = mock(TransferReadiness.class);
        var worker = new TransferRecovery(redis, mapper, readiness, null, events, admission, cancelled, results, saveHelper);
        var replacement = new TransferRecovery(redis, mapper, readiness, null, events, admission, cancelled, results, saveHelper);
        events.register(job, user);
        String activeKey = GenerationAdmission.ACTIVE_USER_KEY + user;
        redis.opsForValue().set(activeKey, job, java.time.Duration.ofMinutes(4));
        var snapshot = new TransferRecovery.Snapshot(job, user, java.time.Instant.now(), null, null, null, null,
                null, List.of(), null, List.of(), List.of(), 0, 0, Map.of("otp", "a".repeat(64)),
                Set.of(java.time.LocalDate.now()), 8500);

        assertThat(worker.park(snapshot)).isTrue();
        assertThat(worker.take(job)).isNotNull();
        redis.opsForZSet().add("gen:transfer:v1:claimed", job, System.currentTimeMillis() - 1);
        replacement.recover();
        replacement.recover();

        assertThat(replacement.take(job)).isNull();
        assertThat(redis.opsForValue().get(activeKey)).isNull();
        assertThat(events.readFrom(job, 0)).filteredOn(e -> e.contains("환승 확인 작업이 중단")).hasSize(1);
        assertThat(events.hasEnded(job)).isTrue();
        verify(admission).settle(job, false);
    }

    @Test void 일정_커밋_직후_중단되면_두_작업자가_확인해도_결과와_완료_기록을_한번만_저장한다() throws Exception {
        UUID id = UUID.randomUUID();
        String job = id.toString();
        var owner = users.saveAndFlush(User.builder().email(job + "@invalid").build());
        LocalDate date = LocalDate.of(2026, 12, 7);
        var itinerary = Itinerary.builder().userId(owner.getId()).title("환승 시험 일정").destination("도쿄")
                .startDate(date).endDate(date).build();
        itinerary.linkResumedGeneration(id);
        Long savedId = itineraries.saveAndFlush(itinerary).getId();

        var events = new GenerationEventLog(redis, mapper);
        var admission = mock(GenerationAdmission.class);
        var cancellation = new CancellationRegistry(redis);
        var results = new GenerationResultStore(redis);
        var replacement = new TransferRecovery(redis, mapper, mock(TransferReadiness.class), null, events, admission,
                cancellation, results, saveHelper);
        var other = new TransferRecovery(redis, mapper, mock(TransferReadiness.class), null, events, admission,
                cancellation, results, saveHelper);
        events.register(job, owner.getId());
        redis.opsForValue().set(GenerationAdmission.ACTIVE_USER_KEY + owner.getId(), job, Duration.ofMinutes(4));
        redis.opsForZSet().add("gen:transfer:v1:claimed", job, System.currentTimeMillis() - 1);

        assertThat(results.findForOwner(job, owner.getId())).isNull();
        assertThat(saveHelper.findResumedResult(id, Long.MAX_VALUE)).isEmpty();
        doAnswer(invocation -> {
            assertThat(results.findForOwner(job, owner.getId())).isEqualTo(savedId);
            assertThat(events.hasEnded(job)).isTrue();
            assertThat(redis.opsForValue().get(GenerationAdmission.ACTIVE_USER_KEY + owner.getId())).isNull();
            return null;
        }).when(admission).settle(job, true);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> replacement.recover());
            var second = pool.submit(() -> other.recover());
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        replacement.recover();

        assertThat(results.findForOwner(job, owner.getId())).isEqualTo(savedId);
        assertThat(events.readFrom(job, 0)).filteredOn(e -> e.contains("\"status\":\"DONE\"")).hasSize(1);
        assertThat(events.hasEnded(job)).isTrue();
        verify(admission).settle(job, true);
        verify(admission, never()).settle(job, false);
    }

    @Test void 기동_전_취소는_잠금을_돌려주고_응답_유실은_다시_기동하지_않는다() {
        String pin = UUID.randomUUID().toString().replace("-", "").repeat(2);
        var target = new OtpTaskStartup.Target(pin, "test-otp:1");
        var config = new OtpTaskStartup.Config("test", "private", "sg", Map.of("otp", target));
        var ecs = mock(EcsClient.class);
        var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(ecs.listTasks(org.mockito.ArgumentMatchers.<Consumer<ListTasksRequest.Builder>>any()))
                .thenAnswer(inv -> {
                    active.set(false);
                    return ListTasksResponse.builder().build();
                }).thenReturn(ListTasksResponse.builder().build());
        when(ecs.runTask(org.mockito.ArgumentMatchers.<Consumer<RunTaskRequest.Builder>>any()))
                .thenThrow(new IllegalStateException("response lost"));
        var first = new OtpTaskStartup(config, redis, ecs);
        first.ensure("otp", pin, active::get);
        verify(ecs, never()).runTask(org.mockito.ArgumentMatchers.<Consumer<RunTaskRequest.Builder>>any());
        var second = new OtpTaskStartup(config, redis, ecs);
        second.ensure("otp", pin, () -> true);
        first.ensure("otp", pin, () -> true);
        verify(ecs).runTask(org.mockito.ArgumentMatchers.<Consumer<RunTaskRequest.Builder>>any());
    }
}
