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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final String IDEMPOTENCY_KEY_PREFIX = "generation:idem:";
    // 한 번 누른 생성 버튼의 재전송(네트워크 재시도·이중 클릭)이 도착할 수 있는 시간.
    private static final Duration IDEMPOTENCY_TTL = Duration.ofMinutes(10);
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

    public TravelPlannerService(TripGenerationExecutor tripGenerationExecutor,
                                GenerationResultStore resultStore,
                                CancellationRegistry cancellationRegistry,
                                StringRedisTemplate redisTemplate,
                                GenerationPolicyService generationPolicyService,
                                GenerationEventLog eventLog,
                                GenerationStreamRelay relay,
                                GenerationAdmission admission,
                                ActiveUserGuard activeUserGuard,
                                AbuseSignals abuseSignals) {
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
        return startGeneration(request, requester, null);
    }

    /**
     * 동일 유저의 진행 중 작업은 취소하고 새로 시작한다. 같은 멱등 키로 다시 오면 새 작업 없이 같은 jobId를 돌려준다.
     *
     * @param idempotencyKey 클라이언트가 생성 버튼 한 번마다 만든 키. 없으면 null
     */
    public GenerateJobResponse startGeneration(ItineraryGenerateRequest request, GenerationRequester requester,
                                               String idempotencyKey) {
        Long userId = requester.userId();
        // 차단이면 기존 job을 건드리기 전에 거부해야 한다.
        generationPolicyService.checkAllowed(userId);
        if (requester.guest() && abuseSignals.isSuspicious(requester.clientIp())) {
            throw new RateLimitedException(ErrorCode.GENERATION_SERVER_BUSY,
                    abuseSignals.suspicionSeconds(requester.clientIp()));
        }

        String jobId = UUID.randomUUID().toString();
        String idemKey = idempotencyKey(userId, idempotencyKey);
        if (idemKey != null) {
            String earlier = claimIdempotency(idemKey, jobId);
            if (earlier != null) {
                // 먼저 온 요청이 아직 입장 판정 중이거나 거부됐으면 없는 작업을 돌려주지 않는다.
                if (eventLog.ownerOf(earlier) == null) {
                    throw new BusinessException(ErrorCode.GENERATION_ALREADY_IN_PROGRESS,
                            "같은 요청을 처리하고 있어요. 잠시 후 다시 확인해 주세요.");
                }
                log.info("같은 생성 요청 재전송 user={} job={}", userId, earlier);
                return new GenerateJobResponse(earlier);
            }
        }
        try {
            admission.admit(jobId, userId, requester.guest(), requester.clientIp());
        } catch (RuntimeException e) {
            releaseIdempotency(idemKey, jobId);
            if (e instanceof RateLimitedException) abuseSignals.recordRejection(requester.clientIp());
            throw e;
        }
        try {
            return launch(jobId, request, userId);
        } catch (RuntimeException e) {
            admission.abort(jobId, userId);
            releaseIdempotency(idemKey, jobId);
            throw e;
        }
    }

    private GenerateJobResponse launch(String jobId, ItineraryGenerateRequest request, Long userId) {
        // 원자적 교체로 직전 jobId를 얻어야 다른 인스턴스에서 시작한 기존 job도 감지된다.
        String existingJobId = redisTemplate.opsForValue()
                .getAndSet(ACTIVE_USER_KEY_PREFIX + userId, jobId);
        redisTemplate.expire(ACTIVE_USER_KEY_PREFIX + userId, ACTIVE_USER_TTL);
        if (existingJobId != null && !existingJobId.equals(jobId)) {
            log.info("Cancelling existing job {} for user {} — new generation requested", existingJobId, userId);
            // 활성 키는 이미 새 jobId로 덮어써 기존 job의 취소·정리만 한다.
            cancelJobInternal(existingJobId);
        }

        eventLog.register(jobId, userId);
        GenerationStream stream = new GenerationStream(jobId, () -> onJobFinished(jobId), eventLog.mirrorFor(jobId));
        jobs.put(jobId, new JobEntry(stream, userId, Instant.now()));

        tripGenerationExecutor.execute(jobId, request, userId, stream);

        return new GenerateJobResponse(jobId);
    }

    private static String idempotencyKey(Long userId, String key) {
        if (key == null || key.isBlank()) return null;
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Idempotency-Key 형식이 올바르지 않습니다.");
        }
        return IDEMPOTENCY_KEY_PREFIX + userId + ":" + key;
    }

    /** @return 같은 키로 먼저 시작한 jobId. 이번이 처음이면 null. Redis 오류면 키 없이 진행한다 */
    private String claimIdempotency(String key, String jobId) {
        try {
            Boolean first = redisTemplate.opsForValue().setIfAbsent(key, jobId, IDEMPOTENCY_TTL);
            if (Boolean.TRUE.equals(first)) return null;
            return redisTemplate.opsForValue().get(key);
        } catch (RuntimeException e) {
            log.warn("멱등 키 확인 실패, 키 없이 진행: {}", e.getMessage());
            return null;
        }
    }

    private void releaseIdempotency(String key, String jobId) {
        if (key == null) return;
        try {
            redisTemplate.execute(COMPARE_AND_DELETE, List.of(key), jobId);
        } catch (RuntimeException e) {
            log.warn("멱등 키 해제 실패: {}", e.getMessage());
        }
    }

    public GenerationEventLog.Failure failure(String jobId, Long userId) {
        return eventLog.failure(jobId, userId);
    }

    /**
     * 작업이 없고 결과도 없거나 남의 작업이면 error 이벤트 하나를 보내고 닫는다.
     * 예외를 던지면 text/event-stream 응답에 JSON을 쓰지 못해 클라이언트가 응답 없이 매달린다.
     */
    public SseEmitter openStream(String jobId, Long userId) {
        JobEntry entry = jobs.get(jobId);
        if (entry != null && activeUserGuard.sameOwner(entry.userId(), userId)) {
            SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
            GenerationStream stream = entry.stream();
            emitter.onCompletion(() -> stream.detach(emitter));
            emitter.onTimeout(() -> stream.detach(emitter));
            emitter.onError(e -> stream.detach(emitter));
            stream.attach(emitter);
            return emitter;
        }
        if (entry == null && findResult(jobId, userId) != null) {
            return completedStream();
        }
        // 작업을 다른 인스턴스가 돌리고 있으면 그 기록을 이어 보낸다.
        if (entry == null && activeUserGuard.sameOwner(eventLog.ownerOf(jobId), userId)) {
            return relay.relay(jobId, SSE_TIMEOUT_MS);
        }
        ErrorCode code = ErrorCode.GENERATION_JOB_NOT_FOUND;
        return GenerationStream.rejected(code.getCode(), code.getMessage());
    }

    private static SseEmitter completedStream() {
        SseEmitter emitter = new SseEmitter();
        try {
            emitter.send(SseEmitter.event().name("complete").data(Map.of("status", "DONE")));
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
        Long itineraryId = findResult(jobId, userId);
        if (itineraryId == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "완료된 생성 결과를 찾을 수 없습니다.");
        }
        return itineraryId;
    }

    /** 생성 중에 로그인한 비회원도 자기 결과를 받는다. 저장은 회원 소유로 됐고 결과 기록만 비회원 id로 남는다. */
    private Long findResult(String jobId, Long userId) {
        Long own = resultStore.findForOwner(jobId, userId);
        if (own != null) return own;
        Long startedBy = resultStore.ownerOf(jobId);
        return startedBy != null && activeUserGuard.sameOwner(startedBy, userId)
                ? resultStore.findForOwner(jobId, startedBy) : null;
    }

    public void cancelActiveJob(Long userId) {
        String jobId = redisTemplate.opsForValue().getAndDelete(ACTIVE_USER_KEY_PREFIX + userId);
        if (jobId != null) {
            cancelJobInternal(jobId);
        }
    }

    /**
     * 활성 유저 키는 건드리지 않는다.
     */
    private void cancelJobInternal(String jobId) {
        cancellationRegistry.cancel(jobId);
        admission.settle(jobId, false);
        // 맵에서 먼저 빼야 onJobFinished가 취소 플래그를 지우지 않아 executor가 멈춘다.
        JobEntry entry = jobs.remove(jobId);
        if (entry != null) {
            entry.stream().complete();
        }
    }

    /** 작업이 끝났을 때(정상·오류). 재접속용으로 맵 항목은 정리 주기까지 남긴다. */
    private void onJobFinished(String jobId) {
        JobEntry entry = jobs.get(jobId);
        if (entry != null) {
            clearActiveUserIfMatches(entry.userId(), jobId);
            cancellationRegistry.remove(jobId);
        }
        // 성공이면 이미 확정됐고, 그 밖의 끝은 비회원 횟수를 돌려준다.
        admission.settle(jobId, false);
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
        Instant now = Instant.now();
        cancellationRegistry.evictExpired(now);
        Instant threshold = now.minusMillis(EVICTION_THRESHOLD_MS);
        Iterator<Map.Entry<String, JobEntry>> it = jobs.entrySet().iterator();
        int evicted = 0;

        while (it.hasNext()) {
            Map.Entry<String, JobEntry> entry = it.next();
            if (entry.getValue().createdAt().isBefore(threshold)) {
                entry.getValue().stream().complete();
                clearActiveUserIfMatches(entry.getValue().userId(), entry.getKey());
                cancellationRegistry.remove(entry.getKey());
                admission.settle(entry.getKey(), false);
                it.remove();
                evicted++;
            }
        }

        if (evicted > 0) {
            log.info("Evicted {} stale generation jobs", evicted);
        }
    }
}
