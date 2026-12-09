package com.shg.trip.shgtrip.domain.place.enrich;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.batch.PlaceEmbedder;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.global.llm.LlmClient;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmFixtures;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PromotedPlaceEnricherTest {

    private static final long ID = 3050028L;
    private static final String OSU_RESPONSE = """
            {"tags":["상점가","전자상가","먹거리"],"description":"나고야 중구의 아케이드 상점가로 전자상가와 노포 먹거리가 섞여 있다.",
             "place_role":"SHOPPING","recommended_time_slots":["afternoon"],"recommended_duration_minutes":90,
             "traveler_fame":2,"name_ko":"오스 상점가","admission_fee_local":0}
            """;

    private final PlaceEnrichRequests requests = mock(PlaceEnrichRequests.class);
    private final PlaceEnrichBudget budget = mock(PlaceEnrichBudget.class);
    private final PlaceRepository placeRepository = mock(PlaceRepository.class);
    private final PlaceEmbedder embedder = mock(PlaceEmbedder.class);
    private final LlmClient client = mock(LlmClient.class);
    private final List<Runnable> queued = new ArrayList<>();
    private final Executor manualExecutor = queued::add;

    private PromotedPlaceEnricher enricher;

    @BeforeEach
    void setUp() {
        enricher = enricher(true, manualExecutor);
        when(requests.add(ID)).thenReturn(true);
        when(requests.dispatch(eq(ID), anyInt())).thenReturn(true);
        when(budget.tryAcquire()).thenReturn(true);
        when(requests.writeAndBeginEmbedding(any(), anyInt())).thenReturn(1);
        when(embedder.embed(anyList())).thenReturn(new PlaceEmbedder.Result(1, 0, List.of(), false));
    }

    private PromotedPlaceEnricher enricher(boolean enabled, Executor executor) {
        return enricher(enabled, true, executor);
    }

    private PromotedPlaceEnricher enricher(boolean enabled, boolean sweepEnabled, Executor executor) {
        return new PromotedPlaceEnricher(requests, budget, placeRepository, embedder, client, new ObjectMapper(),
                executor, enabled, sweepEnabled);
    }

    private static Place osu() {
        return Place.builder().id(ID).name("大須商店街").address("愛知県名古屋市中区大須")
                .latitude(BigDecimal.valueOf(35.1595)).longitude(BigDecimal.valueOf(136.9030))
                .category("Retail > Shopping Mall").region("Nagoya").country("JP").source("overture").active(true)
                .build();
    }

    private void haikuReturns(String text) {
        haikuReturns(text, 0);
    }

    private void haikuReturns(String text, long delayMs) {
        LlmResponse response = LlmFixtures.text(text);
        when(client.call(any(LlmRequest.class))).thenAnswer(inv -> {
            if (delayMs > 0) Thread.sleep(delayMs);
            return response;
        });
    }

    private void callFails(LlmException.Kind kind) {
        when(client.call(any(LlmRequest.class))).thenThrow(new LlmException(kind, kind.name(), null, null));
    }

    private void claimed(int attempt, Place place) {
        when(requests.claim(eq(ID), any(), any())).thenReturn(Optional.of(attempt));
        when(placeRepository.findById(ID)).thenReturn(Optional.ofNullable(place));
    }

    @Test
    @DisplayName("한국어 이름이 없는 승격 장소를 배치 규칙대로 보강하고 다시 임베딩한 뒤 요청을 지운다")
    void enrichesWithBatchRules() {
        Place place = osu();
        claimed(1, place);
        haikuReturns(OSU_RESPONSE);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.ENRICHED);

        assertThat(place.getNameKo()).isEqualTo("오스 상점가");
        assertThat(place.getDescription()).startsWith("나고야 중구의 아케이드 상점가");
        assertThat(place.getTags()).contains("상점가");
        assertThat(place.getPlaceRole()).isEqualTo("SHOPPING");
        assertThat(place.getEnrichedAt()).isNotNull();
        verify(requests).writeAndBeginEmbedding(place, 1);
        verify(embedder).embed(List.of(place));
        verify(requests).remove(ID, 1);
        ArgumentCaptor<LlmRequest> sent = ArgumentCaptor.forClass(LlmRequest.class);
        verify(client).call(sent.capture());
        assertThat(sent.getValue().task()).isEqualTo(LlmTask.PLACE_ENRICH);
        assertThat(sent.getValue().maxOutputTokens()).isEqualTo(1024);
    }

    @Test
    @DisplayName("다른 작업자가 맡았거나 때가 아닌 요청은 Haiku를 부르지 않는다")
    void notClaimedSkipsCall() {
        when(requests.claim(eq(ID), any(), any())).thenReturn(Optional.empty());

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.NOT_CLAIMED);

        verify(client, never()).call(any());
        verify(placeRepository, never()).findById(anyLong());
    }

    @Test
    @DisplayName("이미 보강된 행은 부르지 않고 요청만 지운다")
    void alreadyEnrichedRemovesRequest() {
        Place place = osu();
        place.enrichWith(List.of("상점가"), "소개", List.of());
        claimed(1, place);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.NOT_NEEDED);

        verify(requests).remove(ID, 1);
        verify(client, never()).call(any());
    }

    @Test
    @DisplayName("호출 상한을 넘으면 부르지 않고 시도 횟수 없이 미룬다")
    void budgetExhaustedPostpones() {
        claimed(1, osu());
        when(budget.tryAcquire()).thenReturn(false);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.BUDGET_EXHAUSTED);

        verify(requests).postpone(ID, 1, PromotedPlaceEnricher.BUDGET_RETRY);
        verify(client, never()).call(any());
        verify(requests, never()).remove(anyLong(), anyInt());
    }

    @Test
    @DisplayName("호출이 실패하면 장소 실패로 세지 않고 1분 뒤 다시 맡는다")
    void callFailureRetriesWithoutCountingPlaceFault() {
        claimed(1, osu());
        callFails(LlmException.Kind.RATE_LIMITED);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.CALL_FAILED);

        verify(requests).release(eq(ID), anyInt(), any());
        verify(requests, never()).remove(anyLong(), anyInt());
        verify(placeRepository, never()).incrementEnrichAttempts(any());
        verify(requests, never()).writeAndBeginEmbedding(any(), anyInt());
    }

    @Test
    @DisplayName("응답 타임아웃은 자동 재시도 대신 공급자 대조 대기로 남긴다")
    void timeoutIsHeldForReconciliation() {
        claimed(10, osu());
        callFails(LlmException.Kind.TIMEOUT);

        enricher.process(ID);

        verify(requests).claim(ID, PromotedPlaceEnricher.LEASE, PromotedPlaceEnricher.BACKOFF);
        verify(requests).reconcile(eq(ID), any());
        verify(requests, never()).remove(anyLong(), anyInt());
    }

    @Test
    @DisplayName("규칙에 맞지 않는 응답은 배치와 같이 장소 실패로 세고 저장하지 않는다")
    void unreadableResponseCountsPlaceFault() {
        claimed(2, osu());
        haikuReturns("{\"tags\": [], \"description\": null}");

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.UNREADABLE);

        verify(placeRepository).incrementEnrichAttempts(List.of(ID));
        verify(requests).release(eq(ID), anyInt(), any());
        verify(requests, never()).writeAndBeginEmbedding(any(), anyInt());
    }

    @Test
    @DisplayName("기다리는 사이 다른 경로가 먼저 보강하면 덮어쓰지 않고 임베딩도 하지 않는다")
    void concurrentWriteIsNotOverwritten() {
        claimed(1, osu());
        haikuReturns(OSU_RESPONSE);
        when(requests.writeAndBeginEmbedding(any(), anyInt())).thenReturn(0);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.NOT_NEEDED);

        verify(embedder, never()).embed(anyList());
        verify(requests).remove(ID, 1);
    }

    @Test
    @DisplayName("임베딩 실패는 오래된 벡터를 비우고 공급자와 대조한다")
    void reembedFailureResetsEmbedding() {
        claimed(1, osu());
        haikuReturns(OSU_RESPONSE);
        when(embedder.embed(anyList())).thenReturn(new PlaceEmbedder.Result(0, 1, List.of(ID), true));

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.RECONCILE);

        verify(placeRepository).resetEmbeddings(List.of(ID));
    }

    @Test
    @DisplayName("같은 장소를 진행 중에 다시 요청하면 한 번만 실행기에 넣는다")
    void duplicateStartRunsOnce() {
        enricher.start(ID);
        enricher.start(ID);

        assertThat(queued).hasSize(1);
    }

    @Test
    @DisplayName("꺼져 있으면 요청을 남기지도 보강을 시작하지도 않는다")
    void disabledDoesNothing() {
        PromotedPlaceEnricher off = enricher(false, manualExecutor);

        off.request(ID);

        verify(requests, never()).add(anyLong());
        assertThat(queued).isEmpty();
        assertThat(off.pendingAmong(List.of(ID))).isEmpty();
    }

    @Test
    @DisplayName("트랜잭션 밖 요청은 바로 시작하고, 이야기 단계는 보강을 마친 장소만 받는다")
    void awaitReturnsEnrichedOnly() {
        claimed(1, osu());
        // 대기를 시작하기 전에 작업이 끝나 inFlight에서 빠지지 않게 호출을 늦춘다.
        haikuReturns(OSU_RESPONSE, 300);
        enricher.request(ID);
        assertThat(queued).hasSize(1);

        Thread worker = new Thread(queued.get(0));
        worker.start();
        Set<Long> enriched = enricher.awaitEnriched(List.of(ID, 99L), Duration.ofSeconds(5));

        assertThat(enriched).containsExactly(ID);
        verify(client, times(1)).call(any());
    }

    @Test
    @DisplayName("보강이 대기 시간 안에 끝나지 않으면 기다리지 않은 것으로 돌려준다")
    void awaitTimesOut() {
        enricher.start(ID);

        long started = System.nanoTime();
        Set<Long> enriched = enricher.awaitEnriched(List.of(ID), Duration.ofMillis(200));

        assertThat(enriched).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("주기 작업은 맡을 수 있는 요청을 모두 시작한다")
    void sweepStartsDueRequests() {
        when(requests.due(any(Integer.class))).thenReturn(List.of(1L, 2L, 3L));

        enricher.sweep();

        assertThat(queued).hasSize(3);
    }

    @Test
    void pausedBackgroundSweepLeavesUserTriggeredEnrichmentAvailable() {
        PromotedPlaceEnricher paused = enricher(true, false, manualExecutor);

        paused.sweep();
        assertThat(queued).isEmpty();
        verify(requests, never()).due(anyInt());

        paused.request(ID);
        assertThat(queued).hasSize(1);
    }

    @Test
    @DisplayName("보강 응답이 상한만큼 실패한 행은 다시 묻지 않는다")
    void exhaustedPlaceIsNotRetried() {
        Place place = osu();
        org.springframework.test.util.ReflectionTestUtils.setField(place, "enrichAttempts",
                (short) com.shg.trip.shgtrip.domain.place.repository.PlaceRepository.MAX_ENRICH_ATTEMPTS);
        claimed(1, place);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.NOT_NEEDED);
        verify(client, never()).call(any());
    }

    @Test
    @DisplayName("보강 시각이 있는 행은 다시 묻지 않는다")
    void enrichedAtIsRespected() {
        Place place = osu();
        org.springframework.test.util.ReflectionTestUtils.setField(place, "enrichedAt", OffsetDateTime.now());
        claimed(1, place);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.NOT_NEEDED);
    }

    @Test
    @DisplayName("이미 요청이 있거나 보강이 필요 없는 장소는 다시 시작하지 않는다")
    void existingRequestIsNotStartedAgain() {
        when(requests.add(ID)).thenReturn(false);

        enricher.request(ID);

        assertThat(queued).isEmpty();
    }

    @Test
    @DisplayName("응답을 받은 뒤 DB 저장 실패는 장소 오류로 세지 않고 대조한다")
    void databaseFailureAfterReplyIsHeld() {
        claimed(1, osu());
        haikuReturns(OSU_RESPONSE);
        when(requests.writeAndBeginEmbedding(any(), anyInt())).thenThrow(new IllegalStateException("db down"));

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.FAILED);

        verify(placeRepository, never()).incrementEnrichAttempts(any());
        verify(requests).remember(eq(ID), eq(1), any(), any());
        verify(requests, never()).remove(anyLong(), anyInt());
    }

    @Test
    @DisplayName("400 거절은 배치와 같이 장소 탓 실패로 센다")
    void badRequestCountsPlaceFault() {
        claimed(1, osu());
        callFails(LlmException.Kind.INVALID_REQUEST);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.REJECTED);

        verify(placeRepository).incrementEnrichAttempts(List.of(ID));
        verify(requests).release(eq(ID), anyInt(), any());
    }

    @Test
    @DisplayName("백오프는 1분에서 시작해 마지막 값(6시간)으로 끝없이 이어진다")
    void backoffStartsWithinFiveMinutesAndNeverEnds() {
        assertThat(PromotedPlaceEnricher.BACKOFF.get(0)).isLessThanOrEqualTo(Duration.ofMinutes(1));
        assertThat(PromotedPlaceEnricher.BACKOFF.get(PromotedPlaceEnricher.BACKOFF.size() - 1))
                .isEqualTo(Duration.ofHours(6));
    }

    @Test
    @DisplayName("경로 시한이 한 차례가 맡은 시한보다 짧아, 시도를 늘려 시한을 넘기면 기동하지 않는다")
    void routeFitsInLease() {
        var yml = com.shg.trip.shgtrip.global.llm.LlmRoutingFixtures.applicationYml();

        assertThat(yml.tasks().get(LlmTask.PLACE_ENRICH.key).maxTotal()).isLessThan(PromotedPlaceEnricher.LEASE);
        assertThatThrownBy(() -> new com.shg.trip.shgtrip.global.llm.LlmRoutes(com.shg.trip.shgtrip.global.llm
                .LlmRoutingFixtures.applicationYml(java.util.Map.of("llm.routing.tasks.place-enrich.max-attempts", "3"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("place-enrich");
    }

    @Test
    @DisplayName("모델·주소를 찾지 못한 404는 장소 탓으로 세지 않고 다음 차례로 넘긴다")
    void notFoundIsNotPlaceFault() {
        claimed(1, osu());
        callFails(LlmException.Kind.NOT_FOUND);

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.CALL_FAILED);

        verify(placeRepository, never()).incrementEnrichAttempts(any());
        verify(requests).release(eq(ID), anyInt(), eq("NOT_FOUND"));
    }

    @Test
    @DisplayName("거절·잘린 응답은 글로 쓰지 않고 장소 실패로 센다")
    void refusedOrTruncatedIsUnreadable() {
        claimed(1, osu());
        when(client.call(any(LlmRequest.class))).thenReturn(
                LlmFixtures.response(LlmResponse.Status.TRUNCATED, null));

        assertThat(enricher.process(ID)).isEqualTo(PromotedPlaceEnricher.Outcome.UNREADABLE);

        verify(placeRepository).incrementEnrichAttempts(List.of(ID));
        verify(requests, never()).writeAndBeginEmbedding(any(), anyInt());
    }
}
