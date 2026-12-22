package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichmentResult;
import com.shg.trip.shgtrip.domain.planning.dto.ItineraryData;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.ai.DraftCallGenerator;
import com.shg.trip.shgtrip.domain.planning.service.ai.EnrichCallGenerator;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripGenerationExecutorTest {

    @Mock private EnrichCallGenerator enrichService;
    @Mock private DraftRequestFactory requestFactory;
    @Mock private TripPlanner tripPlanner;
    @Mock private ItinerarySaveHelper saveHelper;
    @Mock private StoryGenerationService storyGenerationService;
    @Mock private GenerationResultStore resultStore;
    @Mock private CancellationRegistry cancellationRegistry;
    @Mock private GenerationPolicyService generationPolicyService;
    @Mock private GenerationTraceRecorder traceRecorder;
    @Mock private PlanningCountries planningCountries;
    @Mock private TransferReadiness transferReadiness;
    @Mock private GenerationJobs jobs;

    @InjectMocks
    private TripGenerationExecutor executor;

    private final List<String> events = new ArrayList<>();
    private GenerationStream stream;
    private ItineraryGenerateRequest request;
    private VectorEnrichedInput input;
    private DraftItineraryPlanner.Request base;
    private DraftCallGenerator.Drafted drafted;
    private TripPlanner.Planned defaultPlanned;

    @BeforeEach
    void setUp() {
        when(jobs.begin("job", 1L)).thenReturn(true);
        stream = new GenerationStream("job", () -> { }, new GenerationStream.Mirror() {
            @Override
            public void append(Set<ResponseBodyEmitter.DataWithMediaType> items) {
                StringBuilder sb = new StringBuilder();
                for (ResponseBodyEmitter.DataWithMediaType item : items) sb.append(item.getData());
                events.add(sb.toString());
            }

            @Override
            public void end() {
            }
        });
        request = new ItineraryGenerateRequest(ItineraryGenerateRequest.PlanningMode.AUTO, "부산", List.of("food"),
                List.of("restaurant"), "normal", "any", new BigDecimal("500000"), LocalDate.of(2027, 5, 1),
                LocalDate.of(2027, 5, 2), "부산 여행", null, null, "couple", 2, null, "15:00");
        input = new VectorEnrichedInput("부산", List.of("food"), List.of("restaurant"), "normal", "any",
                new BigDecimal("500000"), LocalDate.of(2027, 5, 1), LocalDate.of(2027, 5, 2), "부산 여행", List.of(),
                "부산", "KR", List.of("Busan"), List.of("맛집"), Map.of(), null, null, null, null, Map.of(),
                VectorEnrichedInput.CompanionType.COUPLE, 2, List.of());
        base = new DraftItineraryPlanner.Request(input, null, List.of(DomesticCities.find("부산").orElseThrow()),
                null, LocalTime.of(15, 0), null, null, List.of(), List.of(), Map.of(), null, null, Map.of(),
                Set.of(), List.of());
        drafted = new DraftCallGenerator.Drafted(new DraftPlan("바다 여행", List.of(), List.of()), 100, 50);

        when(planningCountries.isEnabled(any())).thenReturn(true);
        when(enrichService.enrichInput(any())).thenReturn(EnrichmentResult.success(input));
        when(requestFactory.prepare(any(), any())).thenReturn(new DraftRequestFactory.Prepared(base, input,
                List.of("고른 장소 중 1곳은 찾을 수 없어 일정에서 뺐어요.")));
        when(tripPlanner.draft(any(), anyString())).thenReturn(drafted);
        defaultPlanned = planned(defaultSteps());
        when(tripPlanner.finish(any(), anyString(), any())).thenReturn(defaultPlanned);
    }

    @Test
    @DisplayName("성공하면 화면이 아는 단계 이름 순서로 진행을 보내고 저장 뒤 complete를 보낸 채 이야기를 이어 간다")
    void success() {
        Itinerary saved = savedItinerary();
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString()))
                .thenReturn(new ItinerarySaveHelper.Saved(saved, null));

        executor.execute("job", request, 1L, stream);

        assertThat(stages()).containsExactly("ENRICHING", "SEARCHING", "SELECTING", "OPTIMIZING", "VALIDATING",
                "SAVING", "COMPLETE");
        assertThat(String.join("\n", events)).contains("event:step-stream").contains("event:complete")
                .doesNotContain("event:error");
        int stepStream = indexOf("event:step-stream");
        assertThat(stepStream).isGreaterThan(indexOf("stage=OPTIMIZING")).isLessThan(indexOf("event:complete"));
        verify(resultStore).save("job", 7L, 1L);
        verify(generationPolicyService).recordSuccess(eq(1L), anyString());
        verify(storyGenerationService).generateAndAttach(eq("job"), eq(stream), eq(7L), any(), any(), eq("부산 1박 2일"),
                eq(input), eq("바다 여행"));
        verify(traceRecorder).recordTrip(eq(saved), eq(1L), eq("job"), eq(request), eq(input), any(), isNull(),
                isNull());
        verify(traceRecorder, never()).recordCandidatesOnly(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("설명 큐가 작업을 거절해도 저장된 일정은 성공으로 유지한다")
    void fullStoryQueueOnlyFailsTheStory() {
        Itinerary saved = savedItinerary();
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString()))
                .thenReturn(new ItinerarySaveHelper.Saved(saved, null));
        doThrow(new TaskRejectedException("story queue is full"))
                .when(storyGenerationService).generateAndAttach(anyString(), any(), anyLong(), any(),
                        any(), anyString(), any(), anyString());

        executor.execute("job", request, 1L, stream);

        assertThat(String.join("\n", events)).contains("event:complete").doesNotContain("event:error");
        verify(resultStore).save("job", 7L, 1L);
        verify(generationPolicyService).recordSuccess(1L, "job");
        verify(storyGenerationService).failStory(stream, 7L);
    }

    @Test
    @DisplayName("저장할 일정은 인원수만큼 1인 비용을 곱하고, 판정 입력은 짓기 단계가 만든 것을 그대로 쓴다")
    void savedDataUsesPartyCostsAndPlannerContext() {
        Itinerary saved = savedItinerary();
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString()))
                .thenReturn(new ItinerarySaveHelper.Saved(saved, null));

        executor.execute("job", request, 1L, stream);

        ArgumentCaptor<ItineraryData> data = ArgumentCaptor.forClass(ItineraryData.class);
        ArgumentCaptor<QualityGate.PlanContext> context = ArgumentCaptor.forClass(QualityGate.PlanContext.class);
        verify(saveHelper).saveGenerated(data.capture(), any(), eq(1L), any(), context.capture(), isNull(), eq("job"));
        StepData meal = data.getValue().steps().get(0);
        assertThat(meal.estimatedCost()).isEqualByComparingTo("30000");
        assertThat(meal.notes()).isNull();
        assertThat(context.getValue().rules()).isSameAs(defaultPlanned.built().context());
        assertThat(context.getValue().fixedNotices()).contains("고른 장소 중 1곳은 찾을 수 없어 일정에서 뺐어요.",
                "요청하신 '야경'은(는) 일정에 넣지 못했어요.");
    }

    @Test
    @DisplayName("입력 보강이 거부하면 실패 횟수만 세고 초안을 부르지 않는다")
    void enrichRejected() {
        when(enrichService.enrichInput(any())).thenReturn(EnrichmentResult.error("INVALID_DESTINATION", "여행지를 알 수 없어요"));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error").contains("INVALID_DESTINATION");
        verify(generationPolicyService).recordValidationFailure(1L, "INVALID_DESTINATION");
        verifyNoInteractions(tripPlanner, saveHelper);
    }

    @Test
    @DisplayName("열지 않은 나라는 장소 부족 오류로 끝나고 실패 횟수에 세지 않는다")
    void countryNotEnabled() {
        when(planningCountries.isEnabled(any())).thenReturn(false);
        when(planningCountries.notEnabledMessage(any())).thenReturn("아직 준비 중이에요.");

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains(ErrorCode.INSUFFICIENT_PLACE_DATA.getCode()).contains("아직 준비 중이에요.");
        verify(generationPolicyService, never()).recordValidationFailure(anyLong(), any());
        verifyNoInteractions(tripPlanner);
    }

    @Test
    @DisplayName("초안 모델 호출이 SDK 예외로 실패하면 AI 오류로 알리고 생성 횟수를 쓰지 않는다")
    void draftFailure() {
        when(tripPlanner.draft(any(), anyString())).thenThrow(new IllegalStateException("overloaded"));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error").contains(ErrorCode.AI_SERVICE_ERROR.getCode());
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
        verifyNoInteractions(saveHelper);
    }

    @Test
    @DisplayName("짓기에서 예외가 나면 초안을 기록에 남기고 저장하지 않는다")
    void buildFailure() {
        when(tripPlanner.finish(any(), anyString(), any())).thenThrow(new IllegalStateException("bug"));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error").contains("UNEXPECTED_ERROR");
        ArgumentCaptor<GenerationTraceRecorder.TripRun> run = ArgumentCaptor.forClass(GenerationTraceRecorder.TripRun.class);
        verify(traceRecorder).recordTrip(isNull(), eq(1L), eq("job"), eq(request), eq(input), run.capture(), isNull(),
                notNull());
        assertThat(run.getValue().draft()).isEqualTo(drafted.plan());
        verifyNoInteractions(saveHelper);
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
    }

    @Test
    @DisplayName("생성기가 날짜를 누락하면 관문 오류로 알리고 사용자 실패에 합산하지 않는다")
    void qualityGateRejected() {
        ItineraryRules.Verdict hard = new ItineraryRules.Verdict(ItineraryRules.VERSION, List.of(
                new ItineraryRules.Violation(ItineraryRules.Rule.DAY_MISSING, 2, "day2 없음", List.of())), 0, 0);
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString()))
                .thenThrow(new QualityGate.Rejected(hard));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error").contains(ErrorCode.QUALITY_GATE_FAILED.getCode());
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
        verify(traceRecorder).recordTrip(isNull(), eq(1L), eq("job"), eq(request), eq(input), any(), eq(hard),
                isNull());
        verifyNoInteractions(resultStore, storyGenerationService);
    }

    @Test
    void conditionalConnectionIsSentWithTheUnsavedUnbilledOutcome() {
        var verdict = new ItineraryRules.Verdict(ItineraryRules.VERSION, List.of(), 0, 0);
        var review = new CriticalConnectionReview(CriticalConnectionReview.Evidence.NOT_COVERED,
                request.endDate(), "기차역 앞 숙소", "출발 공항", "08:20", "09:00", true);
        var reason = new QualityNotices.Rejection("교통편을 확인하지 못해 저장하지 않았어요.",
                "여행일의 운행을 확인해 주세요.");
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString()))
                .thenThrow(new QualityGate.Rejected(verdict, reason, List.of(review)));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error", "conditionalConnections", "NOT_COVERED", "08:20");
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
        verifyNoInteractions(resultStore, storyGenerationService);
    }

    @Test
    @DisplayName("짓기 결과에 스텝이 없으면 빈 일정을 저장하지 않고 장소 부족으로 끝낸다")
    void emptyResult() {
        when(tripPlanner.finish(any(), anyString(), any())).thenReturn(planned(List.of()));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains(ErrorCode.INSUFFICIENT_PLACE_DATA.getCode());
        verifyNoInteractions(saveHelper);
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
    }

    @Test
    @DisplayName("시각이 겹친 일정은 저장하지 않고 생성 횟수 없이 관문 실패로 끝낸다")
    void brokenStructureRejected() {
        StepData lunch = defaultSteps().get(0);
        StepData overlapping = new StepData(2, 1, "12:30", "13:30", defaultSteps().get(1).place(), List.of(),
                null, null, null, null, null, null);
        when(tripPlanner.finish(any(), anyString(), any())).thenReturn(planned(List.of(lunch, overlapping)));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains(ErrorCode.QUALITY_GATE_FAILED.getCode());
        verifyNoInteractions(saveHelper);
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
    }

    @Test
    @DisplayName("취소된 작업은 다음 단계로 넘어가지 않는다")
    void cancelledAfterEnrich() {
        when(cancellationRegistry.isCancelled("job")).thenReturn(false, true);

        executor.execute("job", request, 1L, stream);

        assertThat(stages()).containsExactly("ENRICHING");
        assertThat(stream.isFinished()).isTrue();
        verifyNoInteractions(tripPlanner, saveHelper);
    }

    @Test
    void cancellationAfterPlanningRecordsOnlyCandidateIds() {
        when(cancellationRegistry.isCancelled("job")).thenReturn(false, false, false, false, true);

        executor.execute("job", request, 1L, stream);

        assertThat(stream.isFinished()).isTrue();
        assertThat(stages()).endsWith("OPTIMIZING");
        verify(traceRecorder).recordCandidatesOnly(1L, "job", defaultPlanned.built().result().candidates());
        verifyNoInteractions(saveHelper, resultStore);
    }

    @Test
    void unexpectedSaveFailureStillRecordsCandidateIds() {
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString()))
                .thenThrow(new IllegalStateException("save failed"));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error", "UNEXPECTED_ERROR");
        verify(traceRecorder).recordCandidatesOnly(1L, "job", defaultPlanned.built().result().candidates());
        verifyNoInteractions(resultStore);
    }

    @Test
    @DisplayName("요청 변환이 업무 오류로 막으면 그 코드로 알린다")
    void prepareRejected() {
        when(requestFactory.prepare(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.PLACE_REGION_MISMATCH, "선택한 장소가 여행지와 다른 지역입니다."));

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains(ErrorCode.PLACE_REGION_MISMATCH.getCode());
        verifyNoInteractions(tripPlanner);
    }

    @Test
    void 공급자_준비_후_같은_작업의_초안과_지정_날짜만_이어가고_중복_실행을_막는다() {
        var review = pendingReview();
        var prior = pendingPlan(review);
        when(transferReadiness.await(eq(List.of(review)), any(), any())).thenAnswer(call -> {
            assertThat(lastEvent()).contains("conditionalConnections", "LOOKUP_INCOMPLETE", "WAITING");
            call.<Runnable>getArgument(2).run();
            assertThat(lastEvent()).contains("DEFERRED", "같은 초안");
            verifyNoInteractions(resultStore);
            return true;
        });
        when(tripPlanner.resumeTransfers(prior, Set.of(review.date()))).thenReturn(defaultPlanned);
        var saved = savedItinerary();
        when(saveHelper.saveResumed(any(), any(), eq(1L), any(), any(), isNull(), eq("job"), any()))
                .thenReturn(new ItinerarySaveHelper.Saved(saved, null));

        executor.execute("job", request, 1L, stream);
        executor.execute("job", request, 1L, stream);

        verify(tripPlanner).draft(eq(base), anyString());
        verify(tripPlanner).finish(eq(base), anyString(), eq(drafted));
        verify(tripPlanner).resumeTransfers(prior, Set.of(review.date()));
        verify(saveHelper).saveResumed(any(), any(), eq(1L), any(), any(), isNull(), eq("job"), any());
        verify(resultStore).save("job", 7L, 1L);
        assertThat(lastEvent()).contains("event:complete");
    }

    @Test
    void 준비를_기다리는_동안_교체된_작업은_재조회와_저장을_하지_않는다() {
        var review = pendingReview();
        pendingPlan(review);
        var active = new AtomicBoolean(true);
        when(cancellationRegistry.isCurrent("job", 1L)).thenAnswer(call -> active.get());
        when(transferReadiness.await(eq(List.of(review)), any(), any())).thenAnswer(call -> {
            active.set(false);
            BooleanSupplier guard = call.getArgument(1);
            return guard.getAsBoolean();
        });

        executor.execute("job", request, 1L, stream);

        assertThat(stream.isFinished()).isTrue();
        verify(tripPlanner, never()).resumeTransfers(any(), any());
        verify(saveHelper, never()).saveResumed(any(), any(), anyLong(), any(), any(), any(), anyString(), any());
        verify(traceRecorder).recordCandidatesOnly(eq(1L), eq("job"), any());
        verifyNoInteractions(resultStore);
    }

    @Test
    void 최신_일정_버전이_달라지면_준비가_끝나도_재개하지_않는다() {
        var review = pendingReview();
        pendingPlan(review);
        var revision = new SavedTripRevision(7L, 2, List.of(), Map.of());
        var revising = mock(ItineraryGenerateRequest.class);
        when(revising.revision()).thenReturn(revision);
        when(saveHelper.saveGenerated(any(), any(), eq(1L), any(), any(), eq(revision), eq("job"))).thenThrow(rejection(review));
        when(transferReadiness.await(eq(List.of(review)), any(), any())).thenReturn(true);
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT))
                .when(saveHelper).requireCurrentRevision(1L, revision);

        executor.execute("job", revising, 1L, stream);

        assertThat(lastEvent()).contains(ErrorCode.TRIP_CHAT_CONFLICT.getCode());
        verify(tripPlanner, never()).resumeTransfers(any(), any());
        verifyNoInteractions(resultStore);
    }

    @Test
    void 기한_안에_준비되지_않으면_검토를_유지하고_완료나_차감을_하지_않는다() {
        var review = pendingReview();
        pendingPlan(review);
        when(transferReadiness.await(eq(List.of(review)), any(), any())).thenReturn(false);

        executor.execute("job", request, 1L, stream);

        assertThat(lastEvent()).contains("event:error", "conditionalConnections", "LOOKUP_INCOMPLETE");
        verify(tripPlanner, never()).resumeTransfers(any(), any());
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
        verifyNoInteractions(resultStore);
    }

    @Test
    void 대기_용량이_없으면_검토로_닫고_재시도를_안내한다() {
        pendingPlan(pendingReview());
        org.mockito.Mockito.doReturn(false).when(transferReadiness).submit(any());
        executor.execute("job", request, 1L, stream);
        assertThat(lastEvent()).contains("LOOKUP_INCOMPLETE", "다시 시도");
        verify(traceRecorder).recordTrip(isNull(), eq(1L), eq("job"), eq(request), eq(input), any(), any(), isNull());
        assertThat(stream.isFinished()).isTrue();
        verify(tripPlanner, never()).resumeTransfers(any(), any());
        verifyNoInteractions(resultStore);
    }

    @Test
    void 작업자_반환_후_취소된_초안은_다시_계산하지_않는다() {
        pendingPlan(pendingReview());
        var task = ArgumentCaptor.forClass(Runnable.class);
        org.mockito.Mockito.doReturn(true).when(transferReadiness).submit(task.capture());
        executor.execute("job", request, 1L, stream);
        assertThat(stream.isFinished()).isFalse();
        when(cancellationRegistry.isCurrent("job", 1L)).thenReturn(false);
        task.getValue().run();
        assertThat(stream.isFinished()).isTrue();
        verify(tripPlanner, never()).resumeTransfers(any(), any());
        verifyNoInteractions(resultStore);
    }

    private CriticalConnectionReview pendingReview() {
        return new CriticalConnectionReview(CriticalConnectionReview.Evidence.LOOKUP_INCOMPLETE,
                request.endDate(), "해운대", "부산역", "14:20", "14:40", true, "otp-kr");
    }

    private TripPlanner.Planned pendingPlan(CriticalConnectionReview review) {
        var b = defaultPlanned.built();
        var r = b.result();
        var routes = mock(TripRoutes.Session.class);
        when(routes.canRecheck()).thenReturn(true);
        var result = new DraftItineraryPlanner.Result(r.steps(), r.candidates(), r.notes(), r.frames(), r.placed(),
                r.reasons(), r.omissions(), routes);
        var planned = new TripPlanner.Planned(drafted.plan(), List.of(), List.of(),
                new TripPlanner.Built(b.skeleton(), result, b.context(), b.facts(), b.violations(), b.dayNotes(),
                        b.tripNotes()), 100, 50);
        when(tripPlanner.finish(any(), anyString(), any())).thenReturn(planned);
        when(saveHelper.saveGenerated(any(), any(), anyLong(), any(), any(), isNull(), anyString())).thenThrow(rejection(review));
        when(transferReadiness.submit(any())).thenAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return true;
        });
        when(transferReadiness.pending(List.of(review))).thenReturn(List.of(review));
        when(cancellationRegistry.isCurrent("job", 1L)).thenReturn(true);
        return planned;
    }

    private static QualityGate.Rejected rejection(CriticalConnectionReview review) {
        return new QualityGate.Rejected(new ItineraryRules.Verdict(ItineraryRules.VERSION, List.of(), 0, 0),
                new QualityNotices.Rejection("교통편을 확인하지 못했어요.", "교통편을 확인해 주세요."), List.of(review));
    }

    private TripPlanner.Planned planned(List<StepData> steps) {
        List<PlaceCandidate> candidates = List.of(candidate(1, 11L, "해운대 횟집", "Dining and Drinking > Restaurant", "MEAL"),
                candidate(2, 12L, "부산역", "Travel and Transportation > Rail Station", "TRANSIT"));
        DraftItineraryPlanner.Result result = new DraftItineraryPlanner.Result(steps, candidates, List.of(), List.of(),
                List.of(), Map.of(11L, "바다를 보며 먹을 수 있어요"), List.of());
        TripSkeletonPlanner.Skeleton skeleton = new TripSkeletonPlanner.Skeleton(base, List.of(), List.of(),
                new TripConditions(List.of(), Map.of(), List.of(), false, "any", null, LocalTime.of(15, 0), "normal"));
        TripPlanner.Built built = new TripPlanner.Built(skeleton, result, TripPlanner.ruleContext(skeleton, result),
                Map.of(), List.of(), Map.of(), List.of("요청하신 '야경'은(는) 일정에 넣지 못했어요."));
        return new TripPlanner.Planned(drafted.plan(), List.of(), List.of(), built, 100, 50);
    }

    private static List<StepData> defaultSteps() {
        return List.of(
                new StepData(1, 1, "12:00", "13:00",
                        new PlaceData("해운대 횟집", "부산", "Dining and Drinking > Restaurant", "Busan", "KR", null,
                                null, 11L, null),
                        List.of(), null, null, null, null, null, new BigDecimal("15000")),
                new StepData(2, 2, "14:20", "14:50",
                        new PlaceData("부산역", "부산", "Travel and Transportation > Rail Station", "Busan", "KR", null,
                                null, 12L, null),
                        List.of(), "TRANSIT", 20, BigDecimal.ONE, null, null, null));
    }

    private static PlaceCandidate candidate(int index, Long id, String name, String category, String role) {
        return new PlaceCandidate(index, id, name, "부산", category, List.of(), "Busan", "KR",
                new BigDecimal("35.1"), new BigDecimal("129.0"), null, null, 1.0, null, null, null, null, false, null,
                null, null, null, role, null, false, null);
    }

    private static Itinerary savedItinerary() {
        Itinerary itinerary = mock(Itinerary.class);
        when(itinerary.getId()).thenReturn(7L);
        return itinerary;
    }

    private List<String> stages() {
        List<String> out = new ArrayList<>();
        for (String e : events) {
            if (!e.contains("event:progress")) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("stage=([A-Z]+)").matcher(e);
            if (m.find()) out.add(m.group(1));
        }
        return out;
    }

    private int indexOf(String text) {
        for (int i = 0; i < events.size(); i++) if (events.get(i).contains(text)) return i;
        return -1;
    }

    private String lastEvent() {
        return events.isEmpty() ? "" : events.get(events.size() - 1);
    }

    private TransferRecovery.Snapshot checkpoint() {
        var city = new com.shg.trip.shgtrip.domain.place.destination.Destination(
                "JP", "Tokyo", "도쿄", 35.68, 139.69, 15, "city", null, List.of(), List.of());
        var layout = new DraftItineraryPlanner.Layout(List.of(city), Map.of(1,city), Map.of(city,"TRANSIT"));
        var frame = new DayBuilder.Frame(1,input.startDate(),480,1200,1260,null,null,null,null,null,
                false,false,null,false,"TRANSIT",List.of(),List.of(),4,1.0,null,"JP",0,layout,Map.of(),Map.of(),null);
        var r = defaultPlanned.built().result();
        var frozen = new TransferRecovery.Frozen(r.steps(),r.candidates(),r.notes(),List.of(frame),List.of(List.of()),
                r.reasons(),r.omissions());
        return new TransferRecovery.Snapshot("job",1L,java.time.Instant.now(),request,
                new com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision(42L, 7, List.of(), Map.of(42L,"제외")),
                null, defaultPlanned.built().skeleton(),frozen,List.of(),drafted,
                List.of(),List.of(),100,50, Map.of("otp-a","a".repeat(64)), Set.of(input.startDate()), 8900);
    }

    @Test void 환승_초안의_원본_버전과_사용자_제약을_복구한다() throws Exception {
        var codec = TransferRecovery.codec(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        var prior = checkpoint();
        var restored = codec.readValue(codec.writeValueAsBytes(prior), TransferRecovery.Snapshot.class);
        assertThat(restored.revision()).isEqualTo(prior.revision());
        assertThat(restored.dates()).isEqualTo(prior.dates());
        assertThat(restored.skeleton().conditions()).isEqualTo(prior.skeleton().conditions());
        assertThat(restored.result().steps()).isEqualTo(prior.result().steps());
        assertThat(restored.result().frames()).isEqualTo(prior.result().frames());
        assertThat(codec.readTree(codec.writeValueAsBytes(restored))).isEqualTo(codec.readTree(codec.writeValueAsBytes(prior)));
        assertThat(restored.draft()).isEqualTo(prior.draft());
    }

    @Test void 재시작한_작업은_원본을_대조한_뒤_모델_호출_없이_한번만_저장한다() {
        var prior = checkpoint();
        when(resultStore.ownerOf("job")).thenReturn(null);
        var routes = org.mockito.Mockito.mock(TripRoutes.class);
        executor.configureRecovery(org.mockito.Mockito.mock(TransferRecovery.class), routes);
        when(transferReadiness.recoveredReady(any(),any())).thenReturn(true);
        when(transferReadiness.version("otp-a")).thenReturn("a".repeat(64));
        when(cancellationRegistry.isCurrent("job",1L)).thenReturn(true);
        when(tripPlanner.recover(prior,routes)).thenReturn(defaultPlanned);
        var saved = savedItinerary();
        when(saveHelper.saveResumed(any(),any(),eq(1L),any(),any(),eq(prior.revision()),eq("job"),any()))
                .thenReturn(new ItinerarySaveHelper.Saved(saved,null));
        executor.recoverTransfer(prior, stream, () -> true);
        verify(saveHelper).requireCurrentRevision(1L,prior.revision());
        verify(resultStore).save("job",7L,1L);
        verify(tripPlanner, never()).draft(any(),any());
        org.mockito.Mockito.verifyNoInteractions(storyGenerationService, enrichService);
    }
    @Test
    void overlappingFixedBookingsFailBeforeEnrichmentWithoutChargingTraveller() {
        var booked = mock(ItineraryGenerateRequest.class);
        var start = LocalTime.of(13, 0);
        var date = LocalDate.of(2027, 5, 1);
        when(booked.reservations()).thenReturn(List.of(
                new VisitReservation(null, "공예 수업", date, start, null, 90),
                new VisitReservation(null, "도보 해설", date, start.plusMinutes(30), null, 45)));
        executor.execute("job", booked, 1L, stream);
        assertThat(lastEvent()).contains(ErrorCode.QUALITY_GATE_FAILED.getCode(), "공예 수업", "도보 해설");
        verifyNoInteractions(enrichService, tripPlanner, saveHelper, generationPolicyService);
    }

    @Test
    void overlappingStartWindowsAllowBackToBackBookings() {
        var booked = mock(ItineraryGenerateRequest.class);
        var start = LocalTime.of(13, 0);
        var date = LocalDate.of(2027, 5, 1);
        when(booked.reservations()).thenReturn(List.of(
                new VisitReservation(null, "전시", date, start, start.plusHours(1), 60),
                new VisitReservation(null, "산책", date, start, start.plusHours(1), 45)));
        when(enrichService.enrichInput(any())).thenReturn(EnrichmentResult.error("TEST_STOP", "확인"));
        executor.execute("job", booked, 1L, stream);
        assertThat(lastEvent()).contains("TEST_STOP");
    }

    @Test
    void committedResultSurvivesBothProjectionFailures() {
        Itinerary saved = savedItinerary();
        when(saveHelper.saveGenerated(any(), any(), eq(1L), any(), any(), isNull(), eq("job")))
                .thenReturn(new ItinerarySaveHelper.Saved(saved, null));
        doThrow(new IllegalStateException()).when(resultStore).save("job", 7L, 1L);
        doThrow(new IllegalStateException()).when(generationPolicyService).recordSuccess(1L, "job");

        executor.execute("job", request, 1L, stream);

        verify(generationPolicyService).recordSuccess(1L, "job");
        assertThat(String.join("\n", events)).contains("event:complete").doesNotContain("event:error");
    }

    @Test
    void duplicateWorkerCannotStartEnrichment() {
        when(jobs.begin("job", 1L)).thenReturn(false);
        executor.execute("job", request, 1L, stream);
        verifyNoInteractions(enrichService, tripPlanner, saveHelper);
    }

    @Test
    void timedOutSaveExplainsInterruptionWithoutSuccess() {
        when(saveHelper.saveGenerated(any(), any(), eq(1L), any(), any(), isNull(), eq("job")))
                .thenThrow(new java.util.concurrent.CancellationException());
        executor.execute("job", request, 1L, stream);
        assertThat(stream.isFinished()).isTrue();
        assertThat(lastEvent()).contains("event:error", ErrorCode.GENERATION_CANCELLED.getCode());
        assertThat(String.join("\n", events)).doesNotContain("event:complete");
        verifyNoInteractions(resultStore, storyGenerationService);
        verify(generationPolicyService, never()).recordSuccess(anyLong(), anyString());
    }
}
