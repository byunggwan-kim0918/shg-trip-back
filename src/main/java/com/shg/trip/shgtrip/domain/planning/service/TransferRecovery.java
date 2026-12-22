package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.planning.dto.DraftEdit;
import com.shg.trip.shgtrip.domain.planning.service.ai.DraftCallGenerator;
import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 환승 대기와 커밋된 결과를 이어준다. 실행 세션·인증 정보·외부 호출 객체는 저장하지 않는다. */
@Slf4j
@Component
@ConditionalOnProperty(name = "routing.resume-transfers", havingValue = "true")
final class TransferRecovery {
    private static final String DUE = "gen:transfer:v1:due";
    private static final String PREFIX = "gen:transfer:v1:";
    private static final String CLAIMED = PREFIX + "claimed";
    private static final String RESERVED = PREFIX + "reserved:";
    private static final long CLAIM_TIMEOUT_SECONDS = 120;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final DefaultRedisScript<Long> PARK = new DefaultRedisScript<>("""
            if redis.call('zcard',KEYS[1]) >= 16 then return 0 end
            if not redis.call('set',KEYS[2],ARGV[1],'EX',240,'NX') then return 0 end
            redis.call('zadd',KEYS[1],ARGV[2],ARGV[3])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<String> RESERVE = new DefaultRedisScript<>("""
            local data=redis.call('get',KEYS[2])
            if not data then
                redis.call('zrem',KEYS[1],ARGV[1])
                return false
            end
            if not redis.call('set',KEYS[3],ARGV[2],'EX',20,'NX') then return false end
            return data
            """, String.class);
    // 원래 실행기와 대체 실행기는 실제 경로 계산 전에 같은 일회용 권한을 소비한다.
    private static final DefaultRedisScript<String> TAKE = new DefaultRedisScript<>("""
            if ARGV[3] ~= '' and redis.call('get',KEYS[4]) ~= ARGV[3] then return false end
            local data=redis.call('get',KEYS[2])
            redis.call('zrem',KEYS[1],ARGV[1])
            redis.call('del',KEYS[2],KEYS[4])
            if data then redis.call('zadd',KEYS[3],ARGV[2],ARGV[1]) end
            return data
            """, String.class);
    // 작업 인수 기록과 사용자 상태를 지우면서 결과와 마지막 이벤트를 같은 연산으로 저장한다.
    private static final DefaultRedisScript<Long> EXPIRE_CLAIM = new DefaultRedisScript<>("""
            if not redis.call('zscore',KEYS[1],ARGV[1]) then return 0 end
            if redis.call('get',KEYS[2]) ~= ARGV[1] or redis.call('exists',KEYS[3]) == 1
                    or redis.call('lindex',KEYS[4],-1) == '' then
                redis.call('zrem',KEYS[1],ARGV[1])
                return 0
            end
            if ARGV[2] ~= '' then redis.call('set',KEYS[3],ARGV[2],'EX',ARGV[4]) end
            redis.call('rpush',KEYS[4],ARGV[3],'')
            redis.call('expire',KEYS[4],ARGV[5])
            redis.call('zrem',KEYS[1],ARGV[1])
            redis.call('del',KEYS[2])
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper codec;
    private final TransferReadiness readiness;
    private final ObjectProvider<TripGenerationExecutor> executor;
    private final GenerationEventLog events;
    private final GenerationAdmission admission;
    private final CancellationRegistry cancellation;
    private final GenerationResultStore results;
    private final ItinerarySaveHelper saveHelper;

    record Frozen(List<com.shg.trip.shgtrip.domain.planning.dto.StepData> steps,
                  List<com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate> candidates,
                  List<String> notes, List<DayBuilder.Frame> frames, List<List<DraftItineraryPlanner.Placed>> placed,
                  Map<Long,String> reasons, List<DraftItineraryPlanner.Omission> omissions) {
        Frozen(DraftItineraryPlanner.Result r) {
            this(r.steps(), r.candidates(), r.notes(), r.frames(), r.placed(), r.reasons(), r.omissions());
        }
    }

    record Snapshot(String job, Long user, Instant parked, ItineraryGenerateRequest request,
                    SavedTripRevision revision, SavedConsultation consultation,
                    TripSkeletonPlanner.Skeleton skeleton, Frozen result,
                    List<String> notices, DraftCallGenerator.Drafted draft, List<DraftEdit> edits,
                    List<String> problems, long inputTokens, long outputTokens,
                    Map<String,String> versions, Set<LocalDate> dates, long remainingMs) {}

    TransferRecovery(StringRedisTemplate redis, ObjectMapper mapper, TransferReadiness readiness,
                     ObjectProvider<TripGenerationExecutor> executor, GenerationEventLog events,
                     GenerationAdmission admission, CancellationRegistry cancellation, GenerationResultStore results,
                     ItinerarySaveHelper saveHelper) {
        this.redis = redis;
        this.codec = codec(mapper);
        this.readiness = readiness;
        this.executor = executor;
        this.events = events;
        this.admission = admission;
        this.cancellation = cancellation;
        this.results = results;
        this.saveHelper = saveHelper;
    }

    static ObjectMapper codec(ObjectMapper source) {
        var mapper = source.copy().setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
                .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
                .setVisibility(PropertyAccessor.CREATOR, JsonAutoDetect.Visibility.ANY)
                .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                .enable(SerializationFeature.WRITE_DATES_WITH_ZONE_ID);
        // 외부 입력의 READ_ONLY 계약은 유지하고 내부 복구본에서만 검증된 장소 ID를 읽는다.
        mapper.setAnnotationIntrospector(new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector() {
            @Override public com.fasterxml.jackson.annotation.JsonProperty.Access findPropertyAccess(
                    com.fasterxml.jackson.databind.introspect.Annotated item) {
                return com.fasterxml.jackson.annotation.JsonProperty.Access.AUTO;
            }
        });
        var module = new SimpleModule("transfer-checkpoint");
        module.addKeySerializer(Destination.class, new JsonSerializer<>() {
            public void serialize(Destination value, JsonGenerator gen, SerializerProvider provider) throws IOException {
                gen.writeFieldName(mapper.writeValueAsString(value));
            }
        });
        module.addKeyDeserializer(Destination.class, new KeyDeserializer() {
            public Object deserializeKey(String key, DeserializationContext ctx) throws IOException {
                return mapper.readValue(key, Destination.class);
            }
        });
        return mapper.registerModule(module);
    }

    boolean park(Snapshot s) {
        try {
            String json = codec.writeValueAsString(s);
            if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES) return false;
            var check = codec.readValue(json, Snapshot.class);
            if (!codec.readTree(json).equals(codec.readTree(codec.writeValueAsString(check)))
                    || !check.versions().equals(s.versions()) || !check.dates().equals(s.dates())
                    || !java.util.Objects.equals(s.revision(), check.revision())) return false;
            return Long.valueOf(1).equals(redis.execute(PARK, List.of(DUE, PREFIX+s.job()), json,
                    Long.toString(s.parked().plusSeconds(80).toEpochMilli()), s.job()));
        } catch (Exception e) {
            log.warn("환승 대기 기록 실패 cause={}", e.getClass().getSimpleName());
            return false;
        }
    }

    String take(String job) {
        return take(job, "");
    }

    boolean beginReserved(String job, String token) {
        return take(job, token) != null;
    }

    String reserve(String job, String token) {
        return redis.execute(RESERVE, List.of(DUE, PREFIX + job, RESERVED + job), job, token);
    }

    private String take(String job, String token) {
        return redis.execute(TAKE, List.of(DUE, PREFIX + job, CLAIMED, RESERVED + job), job,
                Long.toString(Instant.now().plusSeconds(CLAIM_TIMEOUT_SECONDS).toEpochMilli()), token);
    }

    @Scheduled(fixedDelay = 5000, initialDelayString = "${routing.recovery-initial-delay-ms:5000}")
    void recover() {
        long now = System.currentTimeMillis();
        var jobs = redis.opsForZSet().rangeByScore(DUE, 0, now, 0, 4);
        if (jobs != null) for (String job : jobs) if (!readiness.submit(() -> recover(job))) break;
        var expired = redis.opsForZSet().rangeByScore(CLAIMED, 0, now, 0, 4);
        if (expired != null) expired.forEach(this::expireClaim);
    }

    private void expireClaim(String job) {
        Long user = events.ownerOf(job);
        if (user == null || !cancellation.isCurrent(job, user) || results.ownerOf(job) != null
                || events.hasEnded(job)) {
            redis.opsForZSet().remove(CLAIMED, job);
            return;
        }
        Long itineraryId = saveHelper.findResumedResult(UUID.fromString(job), user).orElse(null);
        var event = itineraryId != null
                ? SseEmitter.event().name("complete").data(Map.of("status", "DONE", "itineraryId", itineraryId, "pipeline", "trip"))
                : SseEmitter.event().name("error").data(Map.of("status", "error", "errorCode", "QUALITY_GATE_FAILED",
                        "message", "환승 확인 작업이 중단됐어요. 여행함을 확인한 뒤 다시 시도해 주세요."));
        String frame;
        try {
            frame = events.frameOf(event.build());
        } catch (JsonProcessingException e) {
            log.warn("만료된 환승 상태 기록 실패 cause={}", e.getClass().getSimpleName());
            return;
        }
        String resultValue = itineraryId == null ? "" : GenerationResultStore.value(itineraryId, user);
        Long released = redis.execute(EXPIRE_CLAIM, List.of(CLAIMED, GenerationAdmission.ACTIVE_USER_KEY + user,
                        GenerationResultStore.key(job), GenerationEventLog.eventsKey(job)), job, resultValue, frame,
                Long.toString(GenerationResultStore.TTL.toSeconds()), Long.toString(GenerationEventLog.TTL.toSeconds()));
        if (Long.valueOf(1).equals(released)) {
            if (itineraryId == null) admission.closeUncommitted(job);
            admission.settle(job, itineraryId != null);
        }
    }

    void recover(String job) {
        String token = UUID.randomUUID().toString();
        String raw = reserve(job, token);
        if (raw == null) return;
        Long user = events.ownerOf(job);
        if (user == null || !cancellation.isCurrent(job,user) || results.ownerOf(job) != null || events.hasEnded(job)) {
            beginReserved(job, token);
            return;
        }
        var stream = new GenerationStream(job, () -> {
            admission.closeUncommitted(job);
            admission.settle(job, false);
            redis.execute(new DefaultRedisScript<>("if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end", Long.class),
                    List.of(GenerationAdmission.ACTIVE_USER_KEY + user),job);
        }, events.mirrorFor(job));
        try {
            var s = codec.readValue(raw, Snapshot.class);
            if (!job.equals(s.job()) || !user.equals(s.user()) || Instant.now().isAfter(s.parked().plusSeconds(180))) {
                throw new IllegalStateException("expired transfer");
            }
            executor.getObject().recoverTransfer(s, stream, () -> !Thread.currentThread().isInterrupted()
                    && cancellation.isCurrent(job, user) && beginReserved(job, token));
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted() || !cancellation.isCurrent(job, user)
                    || !beginReserved(job, token)) return;
            log.warn("환승 복구 불가 cause={}", e.getClass().getSimpleName());
            try {
                stream.send(SseEmitter.event().name("error")
                        .data(Map.of("status","error","errorCode","QUALITY_GATE_FAILED","message","환승을 확인하지 못해 저장하지 않았어요. 기존 일정을 확인해 주세요.")));
            } catch (IOException ignored) {
                // 재접속은 기존 이벤트 기록을 사용한다.
            } finally {
                stream.complete();
            }
        }
    }
}
