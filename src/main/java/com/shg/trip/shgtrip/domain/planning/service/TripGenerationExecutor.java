package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichedInput;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichmentResult;
import com.shg.trip.shgtrip.domain.planning.dto.ItineraryData;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.ai.DraftCallGenerator;
import com.shg.trip.shgtrip.domain.planning.service.ai.EnrichCallGenerator;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 일정 생성 실행기. 입력 보강(Haiku) → 초안(Sonnet) → 짓기·검사와 필요할 때 편집(Sonnet) → 저장 → 이야기(Haiku) 순서다.
 * 생성 화면은 progress의 stage 이름과 percentage로 단계를 그리므로 바꾸려면 LoadingScreen도 같이 바꾼다.
 * 실패는 error 이벤트로만 끝나고 빈 일정을 저장하지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TripGenerationExecutor {

    private static final ItineraryRules RULES = new ItineraryRules();
    private static final int HEARTBEAT_SECONDS = 30;

    private final EnrichCallGenerator enrichService;
    private final DraftRequestFactory requestFactory;
    private final TripPlanner tripPlanner;
    private final ItinerarySaveHelper saveHelper;
    private final StoryGenerationService storyGenerationService;
    private final GenerationResultStore resultStore;
    private final CancellationRegistry cancellationRegistry;
    private final GenerationPolicyService generationPolicyService;
    private final GenerationTraceRecorder traceRecorder;
    private final PlanningCountries planningCountries;
    private final TransferReadiness transferReadiness;
    private final GenerationJobs jobs;

    private TransferRecovery recovery;
    private TripRoutes recoveryRoutes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureRecovery(TransferRecovery recovery, TripRoutes routes) {
        this.recovery = recovery;
        this.recoveryRoutes = routes;
    }

    @Async("planningExecutor")
    public void execute(String jobId, ItineraryGenerateRequest request, Long userId, GenerationStream emitter) {
        if (!emitter.beginExecution(jobId)) return;
        guarded(jobId, emitter, () -> {
            if (jobs.begin(jobId, userId)) run(jobId, request, userId, emitter, System.nanoTime());
        });
    }

    private void guarded(String jobId, GenerationStream emitter, Runnable action) {
        MDC.put("jobId", jobId);
        try {
            action.run();
        } catch (CancellationException e) {
            // 기한 초과나 원격 취소에는 로컬 취소 알림이 없다. 이미 닫힌 스트림은 send를 무시한다.
            sendError(emitter, ErrorCode.GENERATION_CANCELLED.getCode(),
                    "생성이 중단되어 저장하지 않았어요. 조건을 확인한 뒤 다시 요청해 주세요.");
        } catch (BusinessException e) {
            log.error("일정 생성 실패 (jobId={}): {}", jobId, e.getMessage());
            sendError(emitter, e.getErrorCode().getCode(), e.userMessage());
        } catch (Exception e) {
            log.error("일정 생성 예기치 않은 오류 (jobId={})", jobId, e);
            sendError(emitter, "UNEXPECTED_ERROR", "일정 생성 중 오류가 발생했습니다.");
        } finally {
            MDC.remove("jobId");
        }
    }

    private void run(String jobId, ItineraryGenerateRequest request, Long userId, GenerationStream emitter,
                     long started) {
        if (cancellationRegistry.isCancelled(jobId)) throw new CancellationException();
        var conflict = ItineraryRules.bookingConflict(request.startDate(), request.reservations());
        if (conflict != null) {
            throw new QualityGate.Rejected(new ItineraryRules.Verdict(
                    ItineraryRules.VERSION, List.of(conflict), 0, 0));
        }
        sendProgress(emitter, "ENRICHING", 10, "입력을 분석하고 있습니다...");
        EnrichmentResult enriched = withHeartbeat(emitter, () -> enrichService.enrichInput(request));
        if (!enriched.valid()) {
            // 보강 거부만 사용자 입력 탓이라 반복 실패 차단에 센다. AI 오탐·형식 오류는 정책 서비스가 errorCode로 뺀다.
            generationPolicyService.recordValidationFailure(userId, enriched.errorCode());
            sendError(emitter, enriched.errorCode(), enriched.errorMessage());
            return;
        }
        String country = enriched.enrichedInput().country();
        if (!planningCountries.isEnabled(country)) {
            log.info("일정 생성 중단 (jobId={}, reason=country_not_enabled, country={})", jobId, country);
            sendError(emitter, ErrorCode.INSUFFICIENT_PLACE_DATA.getCode(), planningCountries.notEnabledMessage(country));
            return;
        }

        if (cancellationRegistry.isCancelled(jobId)) throw new CancellationException();
        sendProgress(emitter, "SEARCHING", 20, "장소를 검색하고 있습니다...");
        DraftRequestFactory.Prepared prepared = withHeartbeat(emitter,
                () -> requestFactory.prepare(request, enriched.enrichedInput()));
        DraftItineraryPlanner.Request base = prepared.request();
        VectorEnrichedInput input = prepared.input();
        String prompt = DraftItineraryPlanner.prompt(base) + (request.revision() == null ? ""
                : "\n[이전 일정] 요청한 변경을 반영하고 직접 선택한 날짜·순서와 제외 장소를 지켜 주세요.\n"
                + "순서 유지는 방문 경험이 아니므로 wants에 넣지 마세요. 추가 선호는 별도 항목으로 다루세요.\n"
                + request.revision().summary());

        if (cancellationRegistry.isCancelled(jobId)) throw new CancellationException();
        sendProgress(emitter, "SELECTING", 50, "날짜별 장소를 선택하고 있습니다...");
        DraftCallGenerator.Drafted drafted = withHeartbeat(emitter, () -> modelCall(() -> tripPlanner.draft(base, prompt)));

        if (cancellationRegistry.isCancelled(jobId)) throw new CancellationException();
        sendProgress(emitter, "OPTIMIZING", 65, "동선과 시간을 확정하고 있습니다...");
        TripPlanner.Planned planned;
        try {
            planned = withHeartbeat(emitter, () -> TripRoutes.whileActive(
                    () -> !emitter.isFinished() && !cancellationRegistry.isCancelled(jobId),
                    () -> tripPlanner.finish(base, prompt, drafted)));
        } catch (CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            // 비용을 낸 초안은 남겨 두어야 같은 초안으로 다시 지어 원인을 찾는다.
            traceRecorder.recordTrip(null, userId, jobId, request, input,
                    new GenerationTraceRecorder.TripRun(base, prompt, drafted.plan(), null, elapsedMs(started)), null,
                    "짓기 예외: " + e);
            throw e;
        }
        BooleanSupplier active = () -> !emitter.isFinished() && cancellationRegistry.isCurrent(jobId, userId);
        boolean hasOutcomeTrace = false;
        try {
            confirm(jobId, request, userId, emitter, started, prepared, prompt, drafted, planned, null);
            hasOutcomeTrace = true;
        } catch (QualityGate.Rejected rejected) {
            var session = planned.built().result().routes();
            var pending = session == null || !session.canRecheck()
                    ? List.<CriticalConnectionReview>of() : transferReadiness.pending(rejected.review());
            if (pending.isEmpty()) {
                reject(jobId, request, userId, emitter, started, prepared, prompt, drafted, planned, rejected, false);
                hasOutcomeTrace = true;
                return;
            }
            if (!active.getAsBoolean()) throw new CancellationException();
            sendTransferReview(emitter, rejected.review(), false);
            Runnable incomplete = () -> reject(jobId, request, userId, emitter, started, prepared, prompt, drafted,
                    planned, rejected, true);
            boolean parked = park(jobId, userId, request, prepared, drafted, planned, pending);
            boolean accepted = transferReadiness.submit(() -> guarded(jobId, emitter, () -> {
                long waiting = System.nanoTime();
                boolean ready = withHeartbeat(emitter, () -> transferReadiness.await(pending, active,
                        () -> sendTransferReview(emitter, rejected.review(), true)));
                if (parked && (Thread.currentThread().isInterrupted() || recovery.take(jobId) == null)) return;
                log.info("환승 준비 대기 jobId={} ready={} ms={}", jobId, ready, elapsedMs(waiting));
                if (!active.getAsBoolean()) throw new CancellationException();
                if (!ready || !session.canRecheck()) {
                    incomplete.run();
                    return;
                }
                saveHelper.requireCurrentRevision(userId, request.revision());
                if (!active.getAsBoolean()) throw new CancellationException();
                var dates = pending.stream().map(CriticalConnectionReview::date).collect(Collectors.toSet());
                var resumed = withHeartbeat(emitter,
                        () -> TripRoutes.whileActive(active, () -> tripPlanner.resumeTransfers(planned, dates)));
                try {
                    confirm(jobId, request, userId, emitter, started, prepared, prompt, drafted, resumed, active);
                } catch (QualityGate.Rejected stillRejected) {
                    reject(jobId, request, userId, emitter, started, prepared, prompt, drafted, resumed, stillRejected, false);
                }
            }));
            if (!accepted) {
                if (parked && recovery.take(jobId) == null) return;
                if (!active.getAsBoolean()) throw new CancellationException();
                incomplete.run();
                hasOutcomeTrace = true;
            }
        } finally {
            if (!hasOutcomeTrace) {
                traceRecorder.recordCandidatesOnly(userId, jobId, planned.built().result().candidates());
            }
        }
    }

    private boolean park(String job, Long user, ItineraryGenerateRequest request, DraftRequestFactory.Prepared prepared,
                         DraftCallGenerator.Drafted draft, TripPlanner.Planned plan, List<CriticalConnectionReview> pending) {
        if (recovery == null) return false;
        var pins = pending.stream().map(CriticalConnectionReview::provider).distinct()
                .collect(Collectors.toMap(id -> id, transferReadiness::version));
        if (pins.values().stream().anyMatch(v -> !v.matches("[a-fA-F0-9]{64}"))) return false;
        var r = plan.built().result();
        var frozen = new TransferRecovery.Frozen(r);
        return recovery.park(new TransferRecovery.Snapshot(job, user, java.time.Instant.now(), request,
                request.revision(), request.consultation(), plan.built().skeleton(), frozen, prepared.notices(),
                draft, plan.edits(), plan.problems(), plan.inputTokens(), plan.outputTokens(), pins,
                pending.stream().map(CriticalConnectionReview::date).collect(Collectors.toSet()), r.routes().remainingMillis()));
    }

    void recoverTransfer(TransferRecovery.Snapshot s, GenerationStream stream, BooleanSupplier begin) {
        long started = System.nanoTime();
        BooleanSupplier active = () -> !stream.isFinished() && cancellationRegistry.isCurrent(s.job(), s.user())
                && resultStore.ownerOf(s.job()) == null && s.versions().entrySet().stream()
                .allMatch(e -> e.getValue().equals(transferReadiness.version(e.getKey())));
        boolean ready = transferReadiness.recoveredReady(s.versions(), active);
        if (!begin.getAsBoolean()) return;
        guarded(s.job(), stream, () -> {
            if (!ready) {
                sendError(stream, ErrorCode.QUALITY_GATE_FAILED.getCode(), "환승 검토가 끝나지 않아 일정을 저장하지 않았어요.");
                return;
            }
            saveHelper.requireCurrentRevision(s.user(), s.revision());
            if (!active.getAsBoolean()) throw new CancellationException();
            var req = s.request().fromConsultation(s.revision(), s.consultation());
            var base = s.skeleton().request();
            var prepared = new DraftRequestFactory.Prepared(base, base.input(), s.notices());
            var checked = TripRoutes.whileActive(active, () -> tripPlanner.recover(s, recoveryRoutes));
            try {
                confirm(s.job(), req, s.user(), stream, started, prepared, "", s.draft(), checked, active, true);
            } catch (QualityGate.Rejected rejected) {
                reject(s.job(), req, s.user(), stream, started, prepared, "", s.draft(), checked, rejected, true);
            }
        });
    }

    private void reject(String jobId, ItineraryGenerateRequest request, Long userId, GenerationStream emitter,
                        long started, DraftRequestFactory.Prepared prepared, String prompt,
                        DraftCallGenerator.Drafted drafted, TripPlanner.Planned planned, QualityGate.Rejected rejected,
                        boolean incomplete) {
        var trace = new GenerationTraceRecorder.TripRun(prepared.request(), prompt, drafted.plan(), planned, elapsedMs(started));
        traceRecorder.recordTrip(null, userId, jobId, request, prepared.input(), trace, rejected.verdict(), null);
        sendError(emitter, rejected.getErrorCode().getCode(),
                rejectionMessage(rejected, planned.built().context(), planned.built().result(), incomplete),
                rejected.review(), problems(rejected));
    }

    private static List<GenerationEventLog.Problem> problems(QualityGate.Rejected rejected) {
        var issues = new ArrayList<GenerationEventLog.Problem>();
        for (var v : rejected.verdict().violations()) {
            boolean blocking = v.severity() == ItineraryRules.Severity.HARD;
            boolean condition = isCondition(v.rule());
            if (blocking || condition) {
                issues.add(new GenerationEventLog.Problem(v.rule().name(),
                        condition && !v.evidence().isEmpty() ? v.evidence().getFirst() : "", blocking, condition));
            }
        }
        for (var leg : rejected.review()) {
            issues.add(new GenerationEventLog.Problem(leg.evidence().name(), leg.to(), true, false));
        }
        return issues.stream().distinct().toList();
    }

    private void confirm(String jobId, ItineraryGenerateRequest request, Long userId, GenerationStream emitter,
                         long started, DraftRequestFactory.Prepared prepared, String prompt, DraftCallGenerator.Drafted drafted,
                         TripPlanner.Planned planned, BooleanSupplier resumeActive) {
        confirm(jobId, request, userId, emitter, started, prepared, prompt, drafted, planned, resumeActive, false);
    }

    private void confirm(String jobId, ItineraryGenerateRequest request, Long userId, GenerationStream emitter,
                         long started, DraftRequestFactory.Prepared prepared, String prompt, DraftCallGenerator.Drafted drafted,
                         TripPlanner.Planned planned, BooleanSupplier resumeActive, boolean recovered) {
        var base = prepared.request();
        var input = prepared.input();
        if (resumeActive != null && !resumeActive.getAsBoolean()) throw new CancellationException();
        DraftItineraryPlanner.Result result = planned.built().result();
        int days = (int) ChronoUnit.DAYS.between(input.startDate(), input.endDate()) + 1;
        GenerationTraceRecorder.TripRun traceRun = new GenerationTraceRecorder.TripRun(base, prompt, drafted.plan(),
                planned, 0);

        List<StepData> steps = PartyCosts.scale(result.steps(), input.partySize());
        ItineraryRules.Context rules = planned.built().context();
        List<String> fixed = new ArrayList<>(prepared.notices());
        planned.built().tripNotes().forEach(n -> {
            if (!fixed.contains(n)) fixed.add(n);
        });
        QualityGate.PlanContext context = new QualityGate.PlanContext(rules, fixed, input.partySize(),
                request.budgetPolicy(), tripPlanner.budgetOption(planned.built()), request.consultation());
        ItineraryRules.Verdict preview = previewQuality(steps, result.candidates(), rules, planned.built().facts());
        if (cancellationRegistry.isCancelled(jobId)) throw new CancellationException();
        sendProgress(emitter, "VALIDATING", 80, "일정을 검증하고 있습니다...");
        if (steps.isEmpty()) {
            log.error("짓기 결과에 스텝이 없음 (jobId={}), 메모={}", jobId, result.notes());
            traceRecorder.recordTrip(null, userId, jobId, request, input, timed(traceRun, started), preview,
                    "스텝 없음");
            ErrorCode code = ErrorCode.INSUFFICIENT_PLACE_DATA;
            sendError(emitter, code.getCode(), code.getMessage());
            return;
        }
        String broken = StepStructure.problemOf(steps, result.candidates());
        if (broken != null) {
            log.error("짓기 결과 형태 오류 (jobId={}): {}", jobId, broken);
            traceRecorder.recordTrip(null, userId, jobId, request, input, timed(traceRun, started), preview,
                    "구조 검증: " + broken);
            sendError(emitter, ErrorCode.QUALITY_GATE_FAILED.getCode(), QualityGate.rejectionMessage(null));
            return;
        }

        if (cancellationRegistry.isCancelled(jobId)) throw new CancellationException();
        sendProgress(emitter, "SAVING", 90, "일정을 저장하고 있습니다...");
        String destination = input.normalizedDestination() != null ? input.normalizedDestination() : input.destination();
        String draftTitle = draftTitle(destination, input);
        List<String> tagSeed = input.searchTags() != null && !input.searchTags().isEmpty()
                ? input.searchTags() : input.themes();
        ItineraryData data = new ItineraryData(draftTitle, destination, totalCost(steps), tags(tagSeed), steps,
                preview == null ? fixed : QualityGate.mergedNotices(preview, context));
        List<double[]> centers = base.cities().stream().map(c -> new double[]{c.lat(), c.lng()}).toList();
        ItinerarySaveHelper.Saved saved;
        if (resumeActive != null) {
            saved = saveHelper.saveResumed(data, legacyInput(input), userId, centers, context, request.revision(),
                    jobId, resumeActive);
        } else {
            saved = saveHelper.saveGenerated(data, legacyInput(input), userId, centers, context, request.revision(), jobId);
        }
        Itinerary itinerary = saved.itinerary();
        // 완료 전송보다 먼저 남긴다. 뒤에 남기면 그 사이 지운 일정의 기록(요청 문장 포함)이 삭제를 피해 남는다.
        afterSave("trace", () -> traceRecorder.recordTrip(itinerary, userId, jobId, request, input,
                timed(traceRun, started), saved.verdict(), null));
        afterSave("result", () -> resultStore.save(jobId, itinerary.getId(), userId));
        afterSave("quota", () -> {
            if (generationPolicyService.recordSuccess(userId, jobId)) emitter.markSettled();
        });
        // 저장 관문을 통과한 일정만 완성 화면에 넘긴다. 거부된 안은 사유와 조건 수정만 안내한다.
        sendStepStream(emitter, steps);
        sendQualityNotices(emitter, itinerary.getQualityNotices());
        sendProgress(emitter, "COMPLETE", 100, "일정 생성이 완료되었습니다.");
        sendCompleteKeepOpen(emitter, itinerary.getId());
        log.info("일정 생성 완료: jobId={}, itineraryId={}, days={}, 편집={}건, 초안 in/out={}/{}, {}ms",
                jobId, itinerary.getId(), days, planned.edits().size(),
                planned.inputTokens(), planned.outputTokens(), elapsedMs(started));

        // expectedTitle은 실제로 저장한 임시 제목이어야 한다. 다르면 0행 업데이트가 되어 제목이 임시값으로 남는다.
        if (recovered) {
            emitter.complete();
            return;
        }
        try {
            storyGenerationService.generateAndAttach(jobId, emitter, itinerary.getId(), steps,
                    StorySaveHelper.Snapshot.of(itinerary), draftTitle, input, planned.draft().concept());
        } catch (RuntimeException e) {
            log.warn("설명 작업 제출 거부 (jobId={}, itineraryId={})", jobId, itinerary.getId());
            afterSave("story", () -> storyGenerationService.failStory(emitter, itinerary.getId()));
            emitter.complete();
        }
    }

    /** 모델 호출의 SDK 예외(과부하·시간 초과)는 재시도할 수 있는 실패로 알린다. */
    private static <T> T modelCall(Callable<T> call) throws Exception {
        try {
            return call.call();
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("모델 호출 실패: {}", e.toString());
            throw new BusinessException(ErrorCode.AI_SERVICE_ERROR, e.getMessage());
        }
    }

    /** 저장 전 안내용 판정. 저장 여부는 저장 관문이 실제 엔티티로 다시 정하므로, 실패해도 생성은 진행한다. */
    private static ItineraryRules.Verdict previewQuality(List<StepData> steps, List<PlaceCandidate> candidates,
                                                         ItineraryRules.Context ctx,
                                                         Map<Long, PlaceFactsReader.PlaceFact> facts) {
        try {
            ItineraryRules.Verdict quality = RULES.evaluate(steps, candidates, ctx, facts);
            log.info("품질 판정 v{}: hard={} {}", quality.version(), quality.hard(),
                    quality.violations().stream().map(ItineraryRules.Violation::message).toList());
            return quality;
        } catch (RuntimeException e) {
            log.warn("품질 판정 실패: {}", e.getMessage(), e);
            return null;
        }
    }

    private static String rejectionMessage(QualityGate.Rejected e, ItineraryRules.Context rules,
                                           DraftItineraryPlanner.Result result, boolean incomplete) {
        var reason = incomplete ? new QualityNotices.Rejection("환승 확인이 끝나지 않아 일정을 저장하지 않았습니다.",
                "잠시 후 내 일정을 확인하고 다시 시도해 주세요.")
                : e.verdict().hard() ? QualityNotices.rejection(e.verdict(), rules, result) : e.reason();
        return QualityGate.rejectionMessage(reason);
    }

    /**
     * 구조 저장 시점의 임시 제목("제주 3박 4일"). 이야기 단계가 제목을 바꾸고, 그 단계가 실패하면 이 값이 남는다.
     */
    static String draftTitle(String destination, VectorEnrichedInput input) {
        String place = destination != null && !destination.isBlank() ? destination.trim() : "여행";
        long days = ChronoUnit.DAYS.between(input.startDate(), input.endDate()) + 1;
        if (days <= 1) return place + " 당일치기";
        return place + " " + (days - 1) + "박 " + days + "일";
    }

    private static BigDecimal totalCost(List<StepData> steps) {
        return steps.stream().map(StepData::estimatedCost).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 최대 8개는 프론트 MAX_TAGS와 맞춘다. 이야기 단계가 태그를 덮지 않아 여기서 정한 값이 최종이다. */
    private static List<String> tags(List<String> raw) {
        if (raw == null) return List.of();
        return raw.stream().filter(t -> t != null && !t.isBlank()).map(String::trim).distinct().limit(8).toList();
    }

    private static EnrichedInput legacyInput(VectorEnrichedInput input) {
        return new EnrichedInput(
                input.normalizedDestination() != null ? input.normalizedDestination() : input.destination(),
                input.themes(), input.categories(), input.pace(), input.transportPref(), input.budget(),
                input.startDate(), input.endDate(), input.description(), input.enrichedContext(),
                input.selectedPlaceIds());
    }

    private static GenerationTraceRecorder.TripRun timed(GenerationTraceRecorder.TripRun run, long started) {
        return new GenerationTraceRecorder.TripRun(run.request(), run.prompt(), run.draft(), run.planned(),
                elapsedMs(started));
    }

    private static long elapsedMs(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    // 커밋한 일정을 후속 기록 실패로 다시 생성하지 않는다.
    private static void afterSave(String stage, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            log.warn("저장 후 처리 실패 stage={} type={}", stage, failure.getClass().getSimpleName());
        }
    }

    private void sendProgress(GenerationStream emitter, String stage, int percentage, String message) {
        try {
            emitter.send(SseEmitter.event().name("progress")
                    .data(Map.of("stage", stage, "percentage", percentage, "message", message)));
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 이벤트 전송 실패 (stage={}): {}", stage, e.getMessage());
        }
    }

    private void sendTransferReview(GenerationStream emitter, List<CriticalConnectionReview> review, boolean deferred) {
        try {
            emitter.send(SseEmitter.event().name("progress").data(Map.of("stage", "VALIDATING", "percentage", 90,
                    "transferState", deferred ? "DEFERRED" : "WAITING",
                    "message", deferred ? "교통편 준비가 늦어져 같은 초안으로 계속 확인하고 있습니다."
                            : "환승 교통편을 확인하고 있습니다. 연결이 끊기면 먼저 내 일정에서 저장 여부를 확인해 주세요.",
                    "conditionalConnections", review)));
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 환승 검토 전송 실패", e);
        }
    }

    private void sendQualityNotices(GenerationStream emitter, List<String> notices) {
        if (notices == null || notices.isEmpty()) return;
        try {
            emitter.send(SseEmitter.event().name("quality-notice").data(Map.of("notices", notices)));
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE quality-notice 전송 실패: {}", e.getMessage());
        }
    }

    private void sendStepStream(GenerationStream emitter, List<StepData> steps) {
        Map<Integer, List<Map<String, String>>> byDay = new LinkedHashMap<>();
        steps.stream()
                .filter(s -> s.place() != null && s.place().name() != null)
                .sorted(Comparator.comparingInt(StepData::dayNumber).thenComparingInt(StepData::stepOrder))
                .forEach(s -> {
                    Map<String, String> info = new HashMap<>();
                    info.put("name", s.place().name());
                    info.put("nameKo", s.place().nameKo());
                    info.put("startTime", s.startTime());
                    info.put("category", s.place().category());
                    byDay.computeIfAbsent(s.dayNumber(), k -> new ArrayList<>()).add(info);
                });
        for (Map.Entry<Integer, List<Map<String, String>>> entry : byDay.entrySet()) {
            try {
                emitter.send(SseEmitter.event().name("step-stream")
                        .data(Map.of("dayNumber", entry.getKey(), "steps", entry.getValue())));
            } catch (IOException | IllegalStateException e) {
                log.debug("step-stream 전송 실패 (day={}): {}", entry.getKey(), e.getMessage());
            }
        }
    }

    private static boolean isCondition(ItineraryRules.Rule rule) {
        return switch (rule) {
            case REQUIRED_NOT_FOUND, REQUIRED_FOOD_MISSING, REQUIRED_NO_SLOT, WANT_MISSING,
                    WANT_NOT_FOUND, WANT_FOOD_MISSING, WANT_NO_SLOT, WANT_TIME -> true;
            default -> false;
        };
    }

    private void sendError(GenerationStream emitter, String errorCode, String message) {
        sendError(emitter, errorCode, message, List.of(), List.of());
    }

    private void sendError(GenerationStream emitter, String errorCode, String message,
                           List<CriticalConnectionReview> review, List<GenerationEventLog.Problem> issues) {
        try {
            Map<String, Object> payload = new HashMap<>(Map.of("status", "error", "errorCode", errorCode, "message", message));
            if (!issues.isEmpty()) payload.put("issues", issues);
            if (!review.isEmpty()) payload.put("conditionalConnections", review);
            emitter.send(SseEmitter.event().name("error")
                    .data(payload));
            emitter.complete();
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 에러 이벤트 전송 실패: {}", e.getMessage());
        }
    }

    /** 완료를 알리되 닫지 않는다. 이야기가 끝날 때까지 같은 연결로 story-ready를 보낸다. */
    private void sendCompleteKeepOpen(GenerationStream emitter, Long itineraryId) {
        try {
            emitter.send(SseEmitter.event().name("complete")
                    .data(Map.of("status", "DONE", "itineraryId", itineraryId, "pipeline", "trip")));
        } catch (IOException | IllegalStateException e) {
            log.debug("SSE 완료 이벤트 전송 실패: {}", e.getMessage());
        }
    }

    /** 모델 호출이 길어도 프록시가 연결을 끊지 않게 주석 이벤트를 보낸다. */
    private <T> T withHeartbeat(GenerationStream emitter, Callable<T> task) {
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();
        ScheduledFuture<?> beat = heartbeat.scheduleAtFixedRate(() -> {
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException e) {
                log.debug("heartbeat 전송 실패: {}", e.getMessage());
            }
        }, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        try {
            return task.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            beat.cancel(false);
            heartbeat.shutdownNow();
        }
    }
}
