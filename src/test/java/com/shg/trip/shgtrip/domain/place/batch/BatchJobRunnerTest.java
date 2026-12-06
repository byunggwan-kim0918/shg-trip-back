package com.shg.trip.shgtrip.domain.place.batch;

import com.shg.trip.shgtrip.domain.place.integrity.PlaceReferenceGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BatchJobRunnerTest {

    @Mock
    private TourApiDetailJob tourApiDetailJob;

    @Mock
    private TourApiClient tourApiClient;

    @Mock
    private FoursquareSeeder foursquareSeeder;

    @Mock
    private EmbeddingBatchJob embeddingBatchJob;

    @Mock
    private BatchEnrichScheduler batchEnrichScheduler;

    @Mock
    private WikidataSitelinksJob wikidataSitelinksJob;

    @Mock
    private PlaceLinkJob placeLinkJob;

    @Mock
    private PlaceInvalidationJob placeInvalidationJob;

    @Mock
    private DestinationCatalogSync destinationCatalogSync;

    @Mock
    private PlaceReferenceGuard placeReferenceGuard;

    @Mock
    private BatchRunLock batchRunLock;

    @Mock
    private BatchRunLog batchRunLog;

    @InjectMocks
    private BatchJobRunner batchJobRunner;

    @BeforeEach
    void enableFoursquareStage() throws Exception {
        // 별도 승인된 레거시 배치가 주입된 상황에서 기존 단계 순서를 검증한다.
        ReflectionTestUtils.setField(batchJobRunner, "foursquareEnabled", true);
        ReflectionTestUtils.setField(batchJobRunner, "legacyPlaceWritesEnabled", true);
        org.mockito.Mockito.lenient().when(batchRunLock.tryAcquire()).thenReturn(true);
        org.mockito.Mockito.lenient().when(placeReferenceGuard.compare(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new PlaceReferenceGuard.Report(0, java.util.List.of(), java.util.List.of(),
                        java.util.List.of(), java.util.List.of()));
    }

    @Test
    void run_legacyFoursquareFlagAloneCannotStartAnyStage() throws Exception {
        ReflectionTestUtils.setField(batchJobRunner, "legacyPlaceWritesEnabled", false);

        batchJobRunner.run();

        verify(batchRunLock, org.mockito.Mockito.never()).tryAcquire();
        verify(foursquareSeeder, org.mockito.Mockito.never()).seed();
        verify(embeddingBatchJob, org.mockito.Mockito.never()).execute();
        assertThat(batchJobRunner.getExitCode()).isEqualTo(1);
    }

    @Test
    void run_legacyTourApiApplyFlagCannotStartProviderOrWriteStages() throws Exception {
        ReflectionTestUtils.setField(batchJobRunner, "legacyPlaceWritesEnabled", false);
        ReflectionTestUtils.setField(batchJobRunner, "foursquareEnabled", false);
        ReflectionTestUtils.setField(batchJobRunner, "tourApiEnabled", true);
        ReflectionTestUtils.setField(batchJobRunner, "tourApiMode", "apply");

        batchJobRunner.run();

        verify(batchRunLock, org.mockito.Mockito.never()).tryAcquire();
        org.mockito.Mockito.verifyNoInteractions(tourApiClient, tourApiDetailJob, placeInvalidationJob);
        assertThat(batchJobRunner.getExitCode()).isEqualTo(1);
    }

    @Test
    @DisplayName("다른 배치가 잠금을 쥐고 있으면 아무 단계도 돌지 않고 종료 코드 1이다")
    void run_lockedSkipsEverything() throws Exception {
        when(batchRunLock.tryAcquire()).thenReturn(false);

        batchJobRunner.run();

        verify(foursquareSeeder, org.mockito.Mockito.never()).seed();
        verify(embeddingBatchJob, org.mockito.Mockito.never()).execute();
        assertThat(batchJobRunner.getExitCode()).isEqualTo(1);
    }

    @Test
    @DisplayName("적재 전에 지문을 채우고, 적재 뒤 임베딩 전에 바뀐 장소를 비우고, 끝나면 잠금을 푼다")
    void run_invalidationWrapsLoaders() throws Exception {
        batchJobRunner.run();

        InOrder inOrder = inOrder(placeInvalidationJob, foursquareSeeder, embeddingBatchJob, batchRunLock);
        inOrder.verify(placeInvalidationJob).adopt();
        inOrder.verify(foursquareSeeder).seed();
        inOrder.verify(placeInvalidationJob).run();
        inOrder.verify(embeddingBatchJob).execute();
        inOrder.verify(batchRunLock).close();
    }

    @Test
    @DisplayName("임베딩을 끄면 보강 전 단계만 돌고 임베딩은 만들지 않는다")
    void run_embeddingOffSkipsEmbedding() throws Exception {
        ReflectionTestUtils.setField(batchJobRunner, "embeddingEnabled", false);

        batchJobRunner.run();

        verify(foursquareSeeder).seed();
        verify(embeddingBatchJob, org.mockito.Mockito.never()).execute();
    }

    @Test
    @DisplayName("일정이 참조하는 장소가 사라지면 그 확인 단계가 실패한다")
    void run_lostReferencedPlaceFails() throws Exception {
        when(placeReferenceGuard.compare(org.mockito.ArgumentMatchers.any())).thenReturn(
                new PlaceReferenceGuard.Report(1, java.util.List.of(7L), java.util.List.of(), java.util.List.of(),
                        java.util.List.of()));

        batchJobRunner.run();

        assertThat(batchJobRunner.getExitCode()).isEqualTo(1);
    }

    @Test
    @DisplayName("배치 파이프라인은 시딩 → 임베딩 순서로 실행된다 (enrich 비활성화 시)")
    void run_executesInCorrectOrder() throws Exception {
        batchJobRunner.run();

        InOrder inOrder = inOrder(foursquareSeeder, embeddingBatchJob);
        inOrder.verify(foursquareSeeder).seed();
        inOrder.verify(embeddingBatchJob).execute();
    }

    @Test
    @DisplayName("FoursquareSeeder.seed()가 호출된다")
    void run_callsFoursquareSeeder() throws Exception {
        batchJobRunner.run();

        verify(foursquareSeeder).seed();
    }

    @Test
    @DisplayName("EmbeddingBatchJob.execute()가 호출된다")
    void run_callsEmbeddingBatchJob() throws Exception {
        batchJobRunner.run();

        verify(embeddingBatchJob).execute();
    }

    @Test
    @DisplayName("enrichEnabled=false이면 BatchEnrichScheduler.enrich()가 호출되지 않는다")
    void run_enrichDisabled_doesNotCallBatchEnrichScheduler() throws Exception {
        batchJobRunner.run();

        verify(batchEnrichScheduler, org.mockito.Mockito.never()).enrich();
    }

    @Test
    @DisplayName("인기도(Wikidata)는 보강보다 먼저 채운다 — 보강이 유명한 장소부터 처리하려면 인기도가 있어야 한다")
    void run_wikidataRunsBeforeEnrich() throws Exception {
        ReflectionTestUtils.setField(batchJobRunner, "wikidataEnabled", true);
        ReflectionTestUtils.setField(batchJobRunner, "enrichEnabled", true);
        when(batchEnrichScheduler.mode()).thenReturn(BatchEnrichScheduler.Mode.V1);

        batchJobRunner.run();

        InOrder inOrder = inOrder(foursquareSeeder, wikidataSitelinksJob, batchEnrichScheduler, embeddingBatchJob);
        inOrder.verify(foursquareSeeder).seed();
        inOrder.verify(wikidataSitelinksJob).run();
        inOrder.verify(batchEnrichScheduler).enrich();
        inOrder.verify(embeddingBatchJob).execute();
    }

    @Test
    @DisplayName("한 단계가 실패해도 다음 단계는 돌고, 종료 코드는 1이다")
    void failedStageKeepsGoingAndExitsNonZero() throws Exception {
        doThrow(new BatchStageFailed("CSV 읽기 실패")).when(foursquareSeeder).seed();

        batchJobRunner.run();

        verify(embeddingBatchJob).execute();
        assertThat(batchJobRunner.getExitCode()).isEqualTo(1);
    }

    @Test
    @DisplayName("보강 모드 값을 알 수 없으면 보강 단계가 실패로 남고 임베딩은 돈다")
    void unknownEnrichModeFailsOnlyThatStage() throws Exception {
        ReflectionTestUtils.setField(batchJobRunner, "enrichEnabled", true);
        doThrow(new BatchStageFailed("알 수 없는 batch.enrich.mode")).when(batchEnrichScheduler).enrich();

        batchJobRunner.run();

        verify(embeddingBatchJob).execute();
        assertThat(batchJobRunner.getExitCode()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 장소 판정은 켰을 때만 돌고, 보강·임베딩 뒤에 돈다")
    void placeLinksRunAfterEnrichAndEmbedding() throws Exception {
        batchJobRunner.run();
        verify(placeLinkJob, org.mockito.Mockito.never()).run();
        org.mockito.Mockito.clearInvocations(embeddingBatchJob);

        ReflectionTestUtils.setField(batchJobRunner, "enrichEnabled", true);
        ReflectionTestUtils.setField(batchJobRunner, "placeLinksEnabled", true);
        when(batchEnrichScheduler.mode()).thenReturn(BatchEnrichScheduler.Mode.V1);
        batchJobRunner.run();

        InOrder inOrder = inOrder(batchEnrichScheduler, embeddingBatchJob, placeLinkJob);
        inOrder.verify(batchEnrichScheduler).enrich();
        inOrder.verify(embeddingBatchJob).execute();
        inOrder.verify(placeLinkJob).run();
    }

    @Test
    @DisplayName("모든 단계가 성공하면 종료 코드는 0이다")
    void allStagesSucceedExitsZero() throws Exception {
        batchJobRunner.run();

        assertThat(batchJobRunner.getExitCode()).isZero();
    }

    @Test
    @DisplayName("관광공사 상세 조회를 꺼도 저장된 공식 요금 다시 읽기는 돈다(외부 호출 없음)")
    void storedOfficialFeesAreReparsedBeforeEnrichment() throws Exception {
        batchJobRunner.run();

        verify(tourApiDetailJob, org.mockito.Mockito.never()).run(
                org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyList());
        verify(tourApiDetailJob).reparseStoredFees();
    }
    @Test
    @DisplayName("TourAPI report-only 실행은 장소 반영과 다른 공급자의 호출 경로로 넘어가지 않는다")
    void tourApiReportOnly() throws Exception {
        ReflectionTestUtils.setField(batchJobRunner, "tourApiReportOnly", true);
        ReflectionTestUtils.setField(batchJobRunner, "tourApiDetailEnabled", true);
        batchJobRunner.run();
        verify(tourApiDetailJob).run(false, java.util.List.of());
        verify(tourApiClient).logUsage();
        verify(foursquareSeeder, org.mockito.Mockito.never()).seed();
        verify(embeddingBatchJob, org.mockito.Mockito.never()).execute();
        verify(tourApiDetailJob, org.mockito.Mockito.never()).reparseStoredFees();
    }
}
