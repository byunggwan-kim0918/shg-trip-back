package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.global.llm.LlmFixtures;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchClient;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchPoll;
import com.shg.trip.shgtrip.global.llm.batch.LlmBatchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 묶음 하나의 제출·대기·결과 반영 분기를 공급자와 무관한 배치 클라이언트 목으로 고정한다. */
class BatchEnrichSchedulerChunkTest {

    private final PlaceRepository repository = mock(PlaceRepository.class);
    private final LlmBatchClient batchClient = mock(LlmBatchClient.class);
    private BatchEnrichScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new BatchEnrichScheduler(repository, new ObjectMapper(), mock(EmbeddingBatchJob.class), batchClient,
                com.shg.trip.shgtrip.global.llm.LlmBudgetProperties.defaults());
        ReflectionTestUtils.setField(scheduler, "chunkSize", 1000);
        when(batchClient.available(LlmTask.PLACE_ENRICH_BATCH)).thenReturn(true);
        when(repository.writeEnrichment(any())).thenReturn(1);
    }

    private Place place(long id) {
        return Place.builder().id(id).name("장소" + id).address("주소")
                .latitude(BigDecimal.ONE).longitude(BigDecimal.ONE).category("Landmarks and Outdoors > Park")
                .region("Jeju").country("KR").savedAt(OffsetDateTime.now()).active(true).build();
    }

    @Test
    @DisplayName("결과 대기는 보강 단계 끝 시각까지만 기다린다")
    void poll_usesRunDeadline() {
        ReflectionTestUtils.setField(scheduler, "runDeadlineMs", 1234L);
        when(batchClient.poll("b1", 1234L)).thenReturn(LlmBatchPoll.timedOut("b1"));

        assertThat(scheduler.pollForCompletion("b1").timedOut()).isTrue();
    }

    @Test
    @DisplayName("제출은 배치 보강 경로로 보낸다")
    void submit_usesEnrichBatchRoute() {
        when(batchClient.submit(eq(LlmTask.PLACE_ENRICH_BATCH), anyList())).thenReturn("batch_1");

        assertThat(scheduler.submitBatch(scheduler.buildBatchRequests(List.of(place(1))))).isEqualTo("batch_1");
    }

    @Test
    @DisplayName("결과 대기 시간 초과는 중단에 세지 않고, 결과 다운로드 실패는 센다")
    void processChunk_mapsWaitAndDownloadFailures() {
        BatchEnrichScheduler spied = spy(scheduler);
        doReturn("b1").when(spied).submitBatch(anyList());
        doReturn(LlmBatchPoll.timedOut("b1")).when(spied).pollForCompletion("b1");
        assertThat(spied.processChunk(List.of(place(1))).countsTowardAbort()).isFalse();

        LlmBatchPoll ready = new LlmBatchPoll("b1", List.of("file-out"), false);
        doReturn(ready).when(spied).pollForCompletion("b1");
        doReturn(null).when(spied).downloadResults(ready);
        assertThat(spied.processChunk(List.of(place(1))).countsTowardAbort()).isTrue();
    }

    @Test
    @DisplayName("성공이 있는 묶음에서도 일시 오류·만료·취소는 실패 횟수에 세지 않고 요청 오류만 센다")
    void transientErrorsNotCounted() {
        List<LlmBatchResult> results = List.of(
                LlmFixtures.succeededText("place_1", "{\"tags\":[\"공원\"]}"),
                LlmFixtures.failed("place_2", LlmBatchResult.Outcome.ERROR),
                LlmFixtures.failed("place_3", LlmBatchResult.Outcome.REQUEST_ERROR),
                LlmFixtures.failed("place_4", LlmBatchResult.Outcome.EXPIRED),
                LlmFixtures.failed("place_5", LlmBatchResult.Outcome.CANCELED));

        scheduler.applyResults(results, List.of(place(1), place(2), place(3), place(4), place(5)));

        verify(repository).incrementEnrichAttempts(java.util.Set.of(3L));
    }

    @Test
    @DisplayName("결과 순서가 요청 순서와 달라도 custom_id로 장소를 짝짓는다")
    void resultsMatchedByCustomId() {
        Place first = place(1);
        Place second = place(2);
        List<LlmBatchResult> results = List.of(
                LlmFixtures.succeededText("place_2", "{\"tags\":[\"숲\"]}"),
                LlmFixtures.succeededText("place_1", "{\"tags\":[\"바다\"]}"));

        assertThat(scheduler.applyResults(results, List.of(first, second)).success()).isEqualTo(2);
        assertThat(first.getTags()).contains("바다");
        assertThat(second.getTags()).contains("숲");
    }

    @Test
    @DisplayName("v1 모드에서 잘린 글 응답은 저장하지 않고 실패로 센다")
    void truncatedTextIsFailure() {
        BatchEnrichScheduler.ChunkResult result = scheduler.applyResults(List.of(
                LlmFixtures.withStatus("place_1", null, LlmResponse.Status.TRUNCATED, null)), List.of(place(1)));

        assertThat(result.failedIds()).containsExactly(1L);
        verify(repository, times(0)).writeEnrichment(any());
    }

    @Test
    @DisplayName("속성 보강(v2) 재반영은 v1 보강이 끝난 행에도 속성이 없으면 반영한다")
    void resume_attributeModeUsesEnrichVersion() {
        ReflectionTestUtils.setField(scheduler, "mode", "v2");
        Place enriched = place(5);
        enriched.enrichWith(List.of("공원"), "설명", List.of("morning"));
        BatchEnrichScheduler spied = spy(scheduler);
        List<LlmBatchResult> results = List.of(LlmFixtures.withStatus("place_5", AttributeEnrichment.TOOL_NAME,
                LlmResponse.Status.MALFORMED, null));
        doReturn(results).when(spied).fetchResults("b1");
        when(repository.findAllById(List.of(5L))).thenReturn(List.of(enriched));

        try {
            spied.resume(List.of("b1"));
        } catch (BatchStageFailed ignored) {
            // 읽지 못한 응답이라 반영은 실패한다. 대상에 들어갔는지만 본다
        }

        verify(spied).applyResults(eq(results), argThat((List<Place> l) -> l.size() == 1), eq(false));
    }

    @Test
    @DisplayName("이번 실행 실패가 상한을 넘으면 대상 조회가 바인드 한도에 걸리기 전에 멈춘다")
    void stopsWhenExcludedIdsExceedCap() {
        BatchEnrichScheduler spied = spy(scheduler);
        List<Long> many = LongStream.rangeClosed(1, BatchEnrichScheduler.MAX_EXCLUDED_IDS + 1).boxed().toList();
        doReturn(new BatchEnrichScheduler.ChunkResult(0, many.size(), many, false)).when(spied).processChunk(anyList());
        when(repository.findEnrichTargets(anyString(), anyCollection(), any(Pageable.class))).thenReturn(List.of(place(1)));

        assertThatThrownBy(spied::enrich).isInstanceOf(BatchStageFailed.class);

        verify(spied, times(1)).processChunk(anyList());
    }

    @Test
    @DisplayName("작업 경로의 공급자가 꺼져 있거나 키가 없으면 대상을 조회하지 않는다")
    void unavailableProviderSkips() {
        when(batchClient.available(LlmTask.PLACE_ENRICH_BATCH)).thenReturn(false);
        when(batchClient.route(LlmTask.PLACE_ENRICH_BATCH)).thenReturn(new LlmRoute(LlmTask.PLACE_ENRICH_BATCH,
                LlmProvider.OPENAI, "gpt-6-luna", "none", 128000, java.time.Duration.ofSeconds(60), 1, false, 0, "30m",
                true));

        scheduler.enrich();

        verify(repository, times(0)).findEnrichTargets(anyString(), anyCollection(), any(Pageable.class));
        verify(batchClient, times(0)).submit(any(), anyList());
    }
}
