package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.entity.GenerationTrace;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.itinerary.repository.GenerationTraceRepository;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.llm.LlmClient;
import com.shg.trip.shgtrip.global.llm.LlmPrompts;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 측정용 기록이라 저장에 실패해도 생성은 그대로 성공시킨다. */
@Slf4j
@Component
public class GenerationTraceRecorder {

    /** 필드 의미가 바뀔 때만 올린다. */
    static final int TRIP_TRACE_VERSION = 3;
    static final String TRIP_PIPELINE = "trip";
    static final String CANDIDATES_ONLY_PIPELINE = "trip-candidates";

    private static final List<LlmTask> TRIP_TASKS =
            List.of(LlmTask.ENRICH_INPUT, LlmTask.DRAFT_ITINERARY, LlmTask.EDIT_ITINERARY, LlmTask.TRIP_STORY);
    private static final List<String> TRIP_PROMPTS =
            List.of("prompts/enrich-input.txt", "prompts/draft-itinerary.txt", "prompts/assemble-itinerary.txt");

    private final GenerationTraceRepository traceRepository;
    private final ObjectMapper objectMapper;
    private final LlmClient llm;
    private final ActiveUserGuard activeUserGuard;
    private final TransactionTemplate transactionTemplate;
    private final Map<String, String> promptVersions;

    public GenerationTraceRecorder(GenerationTraceRepository traceRepository, ObjectMapper objectMapper, LlmClient llm,
                                   ActiveUserGuard activeUserGuard, TransactionTemplate transactionTemplate) {
        this.traceRepository = traceRepository;
        this.objectMapper = objectMapper;
        this.llm = llm;
        this.activeUserGuard = activeUserGuard;
        this.transactionTemplate = transactionTemplate;
        Map<String, String> versions = new LinkedHashMap<>();
        TRIP_PROMPTS.forEach(path -> versions.put(path, LlmPrompts.versionOf(path)));
        this.promptVersions = versions;
    }

    /**
     * @param draft   모델 초안
     * @param planned 짓기까지 끝났으면 편집·검사 결과. 짓기에서 예외가 났으면 null
     */
    public record TripRun(DraftItineraryPlanner.Request request, String prompt, DraftPlan draft,
                          TripPlanner.Planned planned, long totalMs) {
    }

    /**
     * @param saved        저장한 일정. 관문에서 막혀 저장하지 않았으면 null
     * @param quality      저장 관문 판정. 판정 전에 끝났으면 null
     * @param rejectReason 판정 밖의 실패 사유. 판정으로 끝났으면 null
     */
    public void recordTrip(Itinerary saved, Long userId, String jobId, ItineraryGenerateRequest request,
                           VectorEnrichedInput input, TripRun run, ItineraryRules.Verdict quality,
                           String rejectReason) {
        TripPlanner.Planned p = run.planned();
        try {
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("problems", p == null ? List.of() : p.problems());
            outcome.put("edits", p == null ? List.of() : p.edits());
            outcome.put("violations", p == null ? List.of() : p.built().violations());
            outcome.put("tripNotes", p == null ? List.of() : p.built().tripNotes());
            outcome.put("notes", p == null ? List.of() : p.built().result().notes());
            DraftItineraryPlanner.Request r = run.request();
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("cities", r.cities().stream().map(c -> c.name()).toList());
            args.put("arrival", r.arrival());
            args.put("departure", r.departure());
            args.put("mustDo", r.mustDo());
            args.put("prompt", run.prompt());
            Map<String, Object> models = new LinkedHashMap<>();
            models.put("routes", routes());
            models.put("prompts", promptVersions);
            models.put("draftInputTokens", p == null ? null : p.inputTokens());
            models.put("draftOutputTokens", p == null ? null : p.outputTokens());
            GenerationTrace trace = GenerationTrace.builder()
                    .itineraryId(saved == null ? null : saved.getId())
                    .userId(userId)
                    .jobId(jobId)
                    .traceVersion(TRIP_TRACE_VERSION)
                    .request(json(request))
                    .enrichedInput(json(input))
                    // 칼럼 이름은 옛 기록과 같다. selection_raw는 초안, selection_final은 편집·검사, schedule_args는 초안 요청이다.
                    .selectionRaw(json(run.draft()))
                    .selectionFinal(json(outcome))
                    .candidates(json(p == null ? List.of() : p.built().result().candidates()))
                    .searchPoolSize(p == null ? null : p.built().result().candidates().size())
                    .scheduleArgs(json(args))
                    .models(json(models))
                    .totalMs(run.totalMs())
                    .score(scoreJson(quality, rejectReason, jobId))
                    .generatedSteps(saved == null ? null : snapshotJson(saved))
                    .pipeline(TRIP_PIPELINE)
                    .build();
            save(userId, trace);
        } catch (Exception e) {
            log.warn("생성 기록 저장 실패 (jobId={}): {}", jobId, e.getMessage());
            if (p != null) recordCandidatesOnly(userId, jobId, p.built().result().candidates());
        }
    }

    /** 배치할 후보는 끝난 일정이나 품질 판정이 없어도 남긴다. */
    void recordCandidatesOnly(Long userId, String jobId, List<PlaceCandidate> candidates) {
        List<Long> ids = candidates.stream().map(PlaceCandidate::placeId).filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return;
        try {
            var trace = GenerationTrace.builder()
                    .jobId(jobId).traceVersion(TRIP_TRACE_VERSION).pipeline(CANDIDATES_ONLY_PIPELINE)
                    .request("{}").enrichedInput("{}").selectionRaw("{}").selectionFinal("{}").scheduleArgs("{}")
                    .candidates(json(ids.stream().map(id -> Map.of("placeId", id)).toList()))
                    .searchPoolSize(ids.size())
                    .build();
            save(userId, trace);
        } catch (Exception e) {
            log.warn("후보 생성 추적 저장 실패 (jobId={}): {}", jobId, e.getMessage());
        }
    }

    private void save(Long userId, GenerationTrace trace) {
        // 탈퇴와 함께 삭제되는 추적은 탈퇴 처리 뒤에 새로 저장될 수 없다.
        transactionTemplate.executeWithoutResult(status -> {
            trace.assignOwner(activeUserGuard.lockOwner(userId));
            traceRepository.save(trace);
        });
    }

    private Map<String, Object> routes() {
        Map<String, Object> routes = new LinkedHashMap<>();
        for (LlmTask task : TRIP_TASKS) {
            LlmRoute route = llm.route(task);
            routes.put(task.key, Map.of("provider", route.provider().key, "model", route.model(),
                    "effort", route.effort()));
        }
        return routes;
    }

    /** 판정 결과만 실패해도 나머지 기록은 남긴다. */
    private String scoreJson(ItineraryRules.Verdict quality, String rejectReason, String jobId) {
        if (quality == null && rejectReason == null) return null;
        try {
            if (rejectReason == null) return json(quality);
            ObjectNode node = quality == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(quality);
            node.put("rejectReason", rejectReason);
            return json(node);
        } catch (Exception e) {
            log.warn("품질 판정 기록 실패 (jobId={}): {}", jobId, e.getMessage());
            return null;
        }
    }

    /** 스냅샷만 실패해도 나머지 기록은 남긴다. */
    private String snapshotJson(Itinerary saved) {
        try {
            return json(stepSnapshot(saved));
        } catch (Exception e) {
            log.warn("생성 직후 스텝 기록 실패 (itineraryId={}): {}", saved.getId(), e.getMessage());
            return null;
        }
    }

    static List<Map<String, Object>> stepSnapshot(Itinerary itinerary) {
        return itinerary.getSteps().stream()
                .sorted(Comparator.comparingInt(ItineraryStep::getDayNumber)
                        .thenComparingInt(ItineraryStep::getStepOrder))
                .map(s -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("stepId", s.getId());
                    m.put("day", s.getDayNumber());
                    m.put("order", s.getStepOrder());
                    m.put("placeId", s.getPlace() == null ? null : s.getPlace().getId());
                    m.put("start", s.getStartTime());
                    m.put("end", s.getEndTime());
                    m.put("alternatives", s.getAlternatives().stream()
                            .map(a -> a.getPlace() == null ? null : a.getPlace().getId()).toList());
                    return m;
                })
                .toList();
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }
}
