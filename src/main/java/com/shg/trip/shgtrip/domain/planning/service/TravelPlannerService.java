package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.planning.dto.GenerateJobResponse;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import com.shg.trip.shgtrip.global.ratelimit.AbuseSignals;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 유저당 동시 생성은 1개다. 새 요청이 오면 기존 작업을 취소한다.
 * <p>
 * 활성 jobId는 Redis 키(active:user:{userId})로 인스턴스 간 공유한다. GenerationStream은 작업을 돌리는 인스턴스 메모리에
 * 있고, 다른 인스턴스로 온 스트림 요청은 Redis에 남긴 이벤트를 이어 보낸다(docs/sse-scaling.md).
 * <p>
 * 새로고침으로 연결이 끊겨도 작업은 계속 돈다. 끝난 작업도 정리 주기 전까지 맵에 남아 재접속 시 결과를 받는다.
 */
@Slf4j
@Service
public class TravelPlannerService {

    private static final long SSE_TIMEOUT_MS = 600_000L;
    private static final long EVICTION_THRESHOLD_MS = 720_000L;
    private static final String ACTIVE_USER_KEY_PREFIX = GenerationAdmission.ACTIVE_USER_KEY;
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    // SSE 타임아웃(10분)보다 약간 길게 두어 진행 중 job이 조기 만료되지 않게 한다.
    private static final Duration ACTIVE_USER_TTL = Duration.ofMinutes(12);

    /**
     * 현재 값이 기대한 jobId일 때만 지운다.
     * A→B 재생성 레이스에서 A의 취소가 B가 방금 등록한 jobId를 지우면 안 된다.
     */
    private static final RedisScript<Long> COMPARE_AND_DELETE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private static final String LEDGER_MARKER = "ledger:";
    private static final Duration RETRY_TTL = Duration.ofDays(1);

    private final TripGenerationExecutor tripGenerationExecutor;
    private final GenerationResultStore resultStore;
    private final CancellationRegistry cancellationRegistry;
    private final StringRedisTemplate redisTemplate;
    private final GenerationPolicyService generationPolicyService;
    private final GenerationEventLog eventLog;
    private final GenerationStreamRelay relay;
    private final GenerationAdmission admission;
    private final ActiveUserGuard activeUserGuard;
    private final AbuseSignals abuseSignals;
    private final GenerationJobs journal;
    private final TransactionOperations transactions;
    static final RedisScript<String> REGISTER_ACTIVE = new DefaultRedisScript<>("""
            local old = redis.call('GET',KEYS[1])
            redis.call('SET',KEYS[1],ARGV[1],'PX',ARGV[2])
            return old
            """, String.class);

    // 외부 상담 트랜잭션이 실패한 사이 다른 작업이 등록됐으면 해당 작업을 건드리지 않는다.
    private static final RedisScript<Long> REPLACE_CURRENT = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
            if ARGV[2] == '' then return redis.call('DEL',KEYS[1]) end
            redis.call('SET',KEYS[1],ARGV[2],'PX',ARGV[3])
            return 1
            """, Long.class);
    private record Claim(String existing, String superseded) {}

    public TravelPlannerService(TripGenerationExecutor tripGenerationExecutor,
                                GenerationResultStore resultStore,
                                CancellationRegistry cancellationRegistry,
                                StringRedisTemplate redisTemplate,
                                GenerationPolicyService generationPolicyService,
                                GenerationEventLog eventLog,
                                GenerationStreamRelay relay,
                                GenerationAdmission admission,
                                ActiveUserGuard activeUserGuard,
                                AbuseSignals abuseSignals, GenerationJobs journal,
                                TransactionOperations transactions) {
        this.transactions = transactions;
        this.journal = journal;
        this.tripGenerationExecutor = tripGenerationExecutor;
        this.resultStore = resultStore;
        this.cancellationRegistry = cancellationRegistry;
        this.redisTemplate = redisTemplate;
        this.generationPolicyService = generationPolicyService;
        this.eventLog = eventLog;
        this.relay = relay;
        this.admission = admission;
        this.activeUserGuard = activeUserGuard;
        this.abuseSignals = abuseSignals;
    }

    private final ConcurrentHashMap<String, JobEntry> jobs = new ConcurrentHashMap<>();

    private record JobEntry(GenerationStream stream, Long userId, Instant createdAt) {}

    public GenerateJobResponse startGeneration(ItineraryGenerateRequest request, GenerationRequester requester) {
        return start(request, requester, null);
    }

    public String newIntent(ItineraryGenerateRequest request, GenerationRequester requester) {
        return journal.issue(requester, request);
    }

    /**
     * 동일 유저의 진행 중 작업은 취소하고 새로 시작한다. 같은 멱등 키로 다시 오면 새 작업 없이 같은 jobId를 돌려준다.
     *
     * @param idempotencyKey 서버가 확인한 신규 요청 키 또는 원장에 남은 이전 키
     */
    public GenerateJobResponse startGeneration(ItineraryGenerateRequest request, GenerationRequester requester,
                                               String idempotencyKey) {
        String key = idempotencyKey(idempotencyKey);
        if (key == null) throw GenerationJobs.keyConflict();
        return start(request, requester, key);
    }

    private GenerateJobResponse start(ItineraryGenerateRequest request, GenerationRequester requester, String key) {
        Long userId = requester.userId();
        String jobId = UUID.randomUUID().toString();
        Claim claim;
        var attemptedAdmission = new AtomicBoolean();
        try {
            // 상담에서는 기존 트랜잭션에 참여한다. 같은 키의 다른 요청은 커밋된 작업만 관측한다.
            claim = transactions.execute(status -> {
                String earlier = journal.reserve(jobId, requester, key, request);
                if (earlier != null) return new Claim(earlier, null);
                journal.authorize(jobId, requester, key != null);
                // 이미 수락한 중복 요청에는 비용이나 재입장 정책을 적용하지 않는다.
                generationPolicyService.checkAllowed(userId);
                if (requester.guest() && abuseSignals.isSuspicious(requester.clientIp())) {
                    throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY,
                            abuseSignals.suspicionSeconds(requester.clientIp()));
                }
                if (key != null) fenceLegacyRetry(userId, key, jobId);
                attemptedAdmission.set(true);
                admission.admit(jobId, userId, requester.guest(), requester.clientIp());
                journal.activate(jobId, userId, requester.guest() ? admission.guestUsage(userId).used() : null);
                String old = redisTemplate.execute(REGISTER_ACTIVE, List.of(ACTIVE_USER_KEY_PREFIX + userId),
                        jobId, Long.toString(ACTIVE_USER_TTL.toMillis()));
                restoreOnRollback(ACTIVE_USER_KEY_PREFIX + userId, jobId, old, ACTIVE_USER_TTL);
                return new Claim(null, old);
            });
        } catch (RuntimeException e) {
            if (attemptedAdmission.get()) admission.abort(jobId, userId);
            if (e instanceof RateLimitedException) abuseSignals.recordRejection(requester.clientIp());
            if (e instanceof org.springframework.dao.DataAccessException) {
                throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY, 30);
            }
            throw e;
        }
        if (claim.existing() != null) return new GenerateJobResponse(claim.existing());
        // 상담의 확정 버전과 작업 연결이 롤백되면 실행기도 시작하지 않는다.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        admission.abort(jobId, userId);
                        return;
                    }
                    try {
                        dispatch(jobId, request, userId, claim.superseded());
                    } catch (RuntimeException e) {
                        log.warn("상담 작업 제출 실패 type={}", e.getClass().getSimpleName());
                    }
                }
            });
            return new GenerateJobResponse(jobId);
        }
        return dispatch(jobId, request, userId, claim.superseded());
    }

    /**
     * 구버전 SET NX와 같은 키에서 경쟁한다. 소유자가 없는 표식은 구버전에서 409가 된다.
     * 신버전은 원장으로 이미 판정한 재사용 요청을 제외하고, 확정된 실패에만 표식을 넘긴다.
     */
    private void fenceLegacyRetry(long user, String key, String job) {
        String slot = "generation:idem:" + user + ":" + key;
        String marker = LEDGER_MARKER + job;
        String previous = null;
        var values = redisTemplate.opsForValue();
        if (!Boolean.TRUE.equals(values.setIfAbsent(slot, marker, RETRY_TTL))) {
            previous = values.get(slot);
            if (previous == null || !previous.startsWith(LEDGER_MARKER)) throw GenerationJobs.keyConflict();
            var prior = journal.find(previous.substring(LEDGER_MARKER.length()));
            if (prior == null || prior.owner() != user || prior.availability() != JobState.FAILED) {
                throw GenerationJobs.keyConflict();
            }
            if (!replaceIfCurrent(slot, previous, marker, RETRY_TTL)) throw GenerationJobs.keyConflict();
        }
        restoreOnRollback(slot, marker, previous, RETRY_TTL);
    }

    private boolean replaceIfCurrent(String slot, String current, String next, Duration ttl) {
        return Long.valueOf(1L).equals(redisTemplate.execute(REPLACE_CURRENT, List.of(slot), current,
                next == null ? "" : next, Long.toString(ttl.toMillis())));
    }

    private void restoreOnRollback(String slot, String value, String previous, Duration ttl) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    replaceIfCurrent(slot, value, previous, ttl);
                } catch (RuntimeException unavailable) {
                    log.warn("생성 키 복원 지연 type={}", unavailable.getClass().getSimpleName());
                }
            }
        });
    }

    private GenerateJobResponse dispatch(String jobId, ItineraryGenerateRequest request, long userId, String old) {
        try {
            return launch(jobId, request, userId, old);
        } catch (RuntimeException failure) {
            journal.fail(jobId);
            admission.abort(jobId, userId);
            JobEntry entry = jobs.remove(jobId);
            if (entry != null) entry.stream().complete();
            if (failure instanceof org.springframework.dao.DataAccessException
                    || failure instanceof java.util.concurrent.RejectedExecutionException) {
                throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY, 30);
            }
            throw failure;
        }
    }

    private GenerateJobResponse launch(String jobId, ItineraryGenerateRequest request, Long userId, String existingJobId) {
        if (existingJobId != null && !existingJobId.equals(jobId)) {
            log.info("Cancelling existing job {} for user {} — new generation requested", existingJobId, userId);
            // 활성 키는 이미 새 jobId로 덮어써 기존 job의 취소·정리만 한다.
            var prior = journal.find(existingJobId);
            if (prior == null || !prior.done()) cancelJobInternal(existingJobId);
        }

        eventLog.register(jobId, userId);
        GenerationStream stream = new GenerationStream(jobId, () -> onJobFinished(jobId), eventLog.mirrorFor(jobId));
        jobs.put(jobId, new JobEntry(stream, userId, Instant.now()));

        tripGenerationExecutor.execute(jobId, request, userId, stream);

        return new GenerateJobResponse(jobId);
    }

    private static String idempotencyKey(String key) {
        if (key == null || key.isBlank()) return null;
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Idempotency-Key 형식이 올바르지 않습니다.");
        }
        return key;
    }

    public enum JobState {
        LIVE, COMPLETED, FAILED, REMOVED, UNKNOWN;

        public boolean reusable() {
            return this == LIVE || this == COMPLETED;
        }
    }

    private record Access(JobState state, Long itinerary, boolean legacy) {
        static final Access UNAVAILABLE = new Access(JobState.UNKNOWN, null, false);
    }

    public JobState availability(String job, Long user) {
        return resolve(job, user).state();
    }

    /** 원장에 행이 있으면 캐시나 과거 프레임이 그 결정을 뒤집지 못한다. */
    private Access resolve(String job, Long user) {
        if (job == null || user == null) return Access.UNAVAILABLE;
        var outcome = journal.find(job);
        if (outcome != null) {
            if (!activeUserGuard.sameOwner(outcome.owner(), user)) return Access.UNAVAILABLE;
            return new Access(outcome.availability(), outcome.itinerary(), false);
        }
        // 전환 전 요청은 원장이 없다. 결과 캐시는 현재 소유자의 살아 있는 일정에 한해 신뢰한다.
        try {
            Long id = cachedResult(job, user);
            if (id != null) {
                return journal.visible(id, user) ? new Access(JobState.COMPLETED, id, true) : Access.UNAVAILABLE;
            }
            Long owner = eventLog.ownerOf(job);
            if (!activeUserGuard.sameOwner(owner, user)) return Access.UNAVAILABLE;
            if (eventLog.failure(job, owner) != null) return new Access(JobState.FAILED, null, true);
            if (job.equals(redisTemplate.opsForValue().get(ACTIVE_USER_KEY_PREFIX + owner))) {
                return new Access(JobState.LIVE, null, true);
            }
        } catch (org.springframework.dao.DataAccessException | NumberFormatException unavailable) {
            log.debug("구버전 생성 상태 조회 지연 type={}", unavailable.getClass().getSimpleName());
        }
        return Access.UNAVAILABLE;
    }

    public GenerationEventLog.Failure failure(String jobId, Long userId) {
        var state = availability(jobId, userId);
        if (state != JobState.FAILED && state != JobState.LIVE) return null;
        var error = failureDetails(jobId, userId);
        return error != null || state == JobState.LIVE ? error : interrupted();
    }

    private GenerationEventLog.Failure failureDetails(String job, Long user) {
        try {
            return eventLog.failure(job, user);
        } catch (RuntimeException unavailable) {
            log.debug("생성 오류 상세 기록을 조회할 수 없음");
            return null;
        }
    }

    private static GenerationEventLog.Failure interrupted() {
        return new GenerationEventLog.Failure(ErrorCode.GENERATION_CANCELLED.getCode(),
                "생성이 중단되어 저장하지 않았어요. 조건을 확인한 뒤 다시 요청해 주세요.", List.of());
    }

    /**
     * 작업이 없고 결과도 없거나 남의 작업이면 error 이벤트 하나를 보내고 닫는다.
     * 예외를 던지면 text/event-stream 응답에 JSON을 쓰지 못해 클라이언트가 응답 없이 매달린다.
     */
    public SseEmitter openStream(String jobId, Long userId) {
        Access access = resolve(jobId, userId);
        JobEntry entry = jobs.get(jobId);
        if (entry != null && !access.legacy() && activeUserGuard.sameOwner(entry.userId(), userId)
                && entry.stream().canReplay(access.state())) {
            SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
            GenerationStream stream = entry.stream();
            emitter.onCompletion(() -> stream.detach(emitter));
            emitter.onTimeout(() -> stream.detach(emitter));
            emitter.onError(e -> stream.detach(emitter));
            stream.attach(emitter);
            return emitter;
        }
        if (access.state() == JobState.COMPLETED) return completedStream(access.itinerary());
        if (access.state() == JobState.LIVE) {
            return access.legacy() ? relay.relay(jobId, SSE_TIMEOUT_MS)
                    : relay.relay(jobId, SSE_TIMEOUT_MS, () -> journal.find(jobId));
        }
        if (access.state() == JobState.FAILED) {
            var failure = failureDetails(jobId, userId);
            if (failure == null) failure = interrupted();
            return GenerationStream.rejected(failure.errorCode(), failure.message());
        }
        ErrorCode code = ErrorCode.GENERATION_JOB_NOT_FOUND;
        return GenerationStream.rejected(code.getCode(), code.getMessage());
    }

    private static SseEmitter completedStream(Long id) {
        SseEmitter emitter = new SseEmitter();
        try {
            emitter.send(SseEmitter.event().name("complete").data(Map.of("status", "DONE", "itineraryId", id, "pipeline", "trip")));
        } catch (java.io.IOException | IllegalStateException e) {
            log.debug("SSE complete 재전송 실패: {}", e.getMessage());
        }
        emitter.complete();
        return emitter;
    }

    /**
     * 남의 jobId는 없는 것과 같게 응답한다.
     */
    public Long getResult(String jobId, Long userId) {
        Access access = resolve(jobId, userId);
        if (access.state() != JobState.COMPLETED) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "완료된 생성 결과를 찾을 수 없습니다.");
        }
        return access.itinerary();
    }

    private Long cachedResult(String jobId, Long userId) {
        Long own = resultStore.findForOwner(jobId, userId);
        if (own != null) return own;
        Long startedBy = resultStore.ownerOf(jobId);
        return startedBy != null && activeUserGuard.sameOwner(startedBy, userId)
                ? resultStore.findForOwner(jobId, startedBy) : null;
    }

    public void cancelActiveJob(Long userId) {
        var cancelled = journal.cancelActive(userId);
        if (cancelled.isEmpty()) {
            // 이전 버전에서 시작한 작업은 Redis에만 등록돼 있다.
            String previous = redisTemplate.opsForValue().get(ACTIVE_USER_KEY_PREFIX + userId);
            if (previous != null && journal.find(previous) == null) {
                clearActiveUserIfMatches(userId, previous);
                cancelJobInternal(previous);
            }
        }
        for (String job : cancelled) cancelJobInternal(job);
    }

    /**
     * 활성 유저 키는 건드리지 않는다.
     */
    private void cancelJobInternal(String jobId) {
        try {
            cancellationRegistry.cancel(jobId);
        } catch (RuntimeException failure) {
            log.warn("취소 신호 복제 지연 type={}", failure.getClass().getSimpleName());
        }
        admission.settle(jobId, false);
        // 맵에서 먼저 빼야 onJobFinished가 취소 플래그를 지우지 않아 executor가 멈춘다.
        JobEntry entry = jobs.remove(jobId);
        if (entry != null) {
            try {
                var error = interrupted();
                entry.stream().send(SseEmitter.event().name("error").data(Map.of("status", "error",
                        "errorCode", error.errorCode(), "message", error.message())));
            } catch (java.io.IOException | IllegalStateException ignored) {
                log.debug("종료된 스트림에 취소 알림 생략");
            } finally {
                entry.stream().complete();
            }
        }
    }

    /** 작업이 끝났을 때(정상·오류). 재접속용으로 맵 항목은 정리 주기까지 남긴다. */
    private void onJobFinished(String jobId) {
        JobEntry entry = jobs.get(jobId);
        // DB와 Redis 양쪽의 정산이 끝났다는 확인이 있어야 종료 시 재시도를 생략한다.
        boolean settled = entry != null && entry.stream().settled();
        try {
            if (!settled) admission.closeUncommitted(jobId);
            if (entry != null) {
                clearActiveUserIfMatches(entry.userId(), jobId);
                cancellationRegistry.remove(jobId);
            }
        } catch (RuntimeException e) {
            log.warn("생성 종료 정리 지연 type={}", e.getClass().getSimpleName());
        } finally {
            if (!settled) admission.settle(jobId, false);
        }
    }

    /**
     * active:user:{userId}의 현재 값이 jobId일 때만 삭제한다(CAS).
     */
    private void clearActiveUserIfMatches(Long userId, String jobId) {
        redisTemplate.execute(COMPARE_AND_DELETE,
                List.of(ACTIVE_USER_KEY_PREFIX + userId), jobId);
    }

    @Scheduled(fixedDelay = 60_000)
    public void evictStaleEmitters() {
        Instant threshold = Instant.now().minusMillis(EVICTION_THRESHOLD_MS);
        Iterator<Map.Entry<String, JobEntry>> it = jobs.entrySet().iterator();
        int evicted = 0;

        while (it.hasNext()) {
            Map.Entry<String, JobEntry> entry = it.next();
            if (entry.getValue().createdAt().isBefore(threshold)) {
                entry.getValue().stream().complete();
                clearActiveUserIfMatches(entry.getValue().userId(), entry.getKey());
                cancellationRegistry.remove(entry.getKey());
                if (!entry.getValue().stream().settled()) admission.settle(entry.getKey(), false);
                it.remove();
                evicted++;
            }
        }

        if (evicted > 0) {
            log.info("Evicted {} stale generation jobs", evicted);
        }
    }
}
