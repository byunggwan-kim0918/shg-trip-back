package com.shg.trip.shgtrip.domain.place.batch;

import com.shg.trip.shgtrip.domain.place.integrity.PlaceReferenceGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** SPRING_PROFILES_ACTIVE=batch에서만 실행된다. 실패한 단계가 있으면 종료 코드 1로 끝나 Step Functions가 실패로 받는다. */
@Slf4j
@Component
@Profile("batch")
@RequiredArgsConstructor
public class BatchJobRunner implements CommandLineRunner, ExitCodeGenerator {

    private final FoursquareSeeder foursquareSeeder;
    private final TourApiSeeder tourApiSeeder;
    private final TourApiClient tourApiClient;
    private final EmbeddingBatchJob embeddingBatchJob;
    private final BatchEnrichScheduler batchEnrichScheduler;
    private final WikidataSitelinksJob wikidataSitelinksJob;
    private final WikidataLandmarkSeeder wikidataLandmarkSeeder;
    private final GatewaySeeder gatewaySeeder;
    private final NameKoOverrideJob nameKoOverrideJob;
    private final PlaceRoleBackfillJob placeRoleBackfillJob;
    private final TourApiDetailJob tourApiDetailJob;
    private final TourApiSyncJob tourApiSyncJob;
    private final TourApiReviewJob tourApiReviewJob;
    private final TourApiEventJob tourApiEventJob;
    private final CommonsImageJob commonsImageJob;
    private final PlaceWebFactJob placeWebFactJob;
    private final PlaceLinkJob placeLinkJob;
    private final PlaceInvalidationJob placeInvalidationJob;
    private final DestinationCatalogSync destinationCatalogSync;
    private final PlaceReferenceGuard placeReferenceGuard;
    private final BatchRunLock batchRunLock;
    private final BatchRunLog batchRunLog;
    private final ApplicationContext context;

    private final UUID runId = UUID.randomUUID();

    private final List<String> failedStages = new ArrayList<>();

    /** 스케줄러 스레드가 남아 있으면 작업이 끝나도 JVM이 내려가지 않아 직접 종료한다. */
    @Value("${batch.exit-on-finish:true}")
    private boolean exitOnFinish;

    @Value("${batch.enrich.enabled:false}")
    private boolean enrichEnabled;

    /** 켜면 Wikidata 외부 호출이 나간다. */
    @Value("${batch.wikidata.enabled:false}")
    private boolean wikidataEnabled;

    @Value("${batch.tourapi.mode:report}")
    private String tourApiMode = "report";

    @Value("${batch.tourapi.report-only:false}")
    private boolean tourApiReportOnly;

    @Value("${batch.tourapi.enabled:false}")
    private boolean tourApiEnabled;

    /** 켜면 관광공사 변경 목록을 받아 바뀐 콘텐츠만 다시 받게 한다(무료, 일일 한도 안). */
    @Value("${batch.tourapi.sync.enabled:false}")
    private boolean tourApiSyncEnabled;

    @Value("${batch.tourapi.accessibility.enabled:false}")
    private boolean tourApiAccessEnabled;

    /** 켜면 관광공사 축제·행사를 place_events에 받는다. */
    @Value("${batch.tourapi.events.enabled:false}")
    private boolean tourApiEventsEnabled;

    /** 켜면 TourAPI 하루 호출 한도(개발 계정 1,000건)를 쓴다. */
    @Value("${batch.tourapi.detail.enabled:false}")
    private boolean tourApiDetailEnabled;

    /** 켜면 Wikidata SPARQL 호출이 나간다. */
    @Value("${batch.wikidata.landmarks.enabled:false}")
    private boolean wikidataLandmarksEnabled;

    /** 레거시 직접 적재는 기존 운영 스케줄에서 사용하지 않는다. */
    @Value("${batch.foursquare.enabled:false}")
    private boolean foursquareEnabled;

    @Value("${batch.legacy-place-writes-enabled:false}")
    private boolean legacyPlaceWritesEnabled;

    /** Wikidata 매칭 앞에 돌아야 새 관문도 같은 실행에서 보강 대상이 된다. 외부 호출이 없다. */
    @Value("${batch.gateways.enabled:true}")
    private boolean gatewaysEnabled;

    /** 보강·Wikidata 매칭 뒤, 임베딩 전에 돌아야 보정한 이름이 같은 실행의 임베딩에 들어간다. */
    @Value("${batch.name-ko-overrides.enabled:true}")
    private boolean nameKoOverridesEnabled;

    /** 보강 전에 돌아야 비방문 장소가 보강 대상에서 빠진다. */
    @Value("${batch.role-backfill.enabled:true}")
    private boolean roleBackfillEnabled;

    /** 켜면 Wikidata SPARQL·위키미디어 공용 API 호출이 나간다. */
    @Value("${batch.commons-images.enabled:true}")
    private boolean commonsImagesEnabled;

    /** 외부 호출이 없다. 웹 수집(place-pipeline pipeline/web)이 돌지 않았으면 할 일이 없다. */
    @Value("${batch.web-facts.enabled:true}")
    private boolean webFactsEnabled;

    /** 외부 호출이 없다. 후보 파일(batch.destinations.candidates-file)을 주면 GeoNames 후보도 넣는다. */
    @Value("${batch.destinations.enabled:true}")
    private boolean destinationsEnabled;

    /** 수집 주기의 원천 단계처럼 보강 전에 도는 실행은 끈다. 보강이 바꿀 행을 먼저 임베딩하면 다시 만들어야 한다. */
    @Value("${batch.embedding.enabled:true}")
    private boolean embeddingEnabled = true;

    /** 켜면 근처 장소 쌍마다 Haiku Batch 호출이 나간다. 판정이 남은 쌍은 다시 묻지 않는다. */
    @Value("${batch.place-links.enabled:false}")
    private boolean placeLinksEnabled;

    @Override
    public void run(String... args) {
        log.info("=== 배치 파이프라인 시작 (enrich.enabled={}, run={}) ===", enrichEnabled, runId);
        if (!legacyPlaceWritesEnabled && ((!tourApiReportOnly && foursquareEnabled)
                || ((tourApiReportOnly || tourApiStagesEnabled()) && "apply".equals(tourApiMode)))) {
            failedStages.add("레거시 장소 쓰기 비활성");
            log.error("레거시 Foursquare 적재와 TourAPI apply는 별도 승인 설정이 필요합니다");
            finish();
            return;
        }
        try {
            if (!batchRunLock.tryAcquire()) {
                failedStages.add("배치 잠금");
                log.error("다른 배치가 실행 중이라 이번 실행을 멈춘다");
                finish();
                return;
            }
        } catch (java.sql.SQLException e) {
            failedStages.add("배치 잠금");
            log.error("배치 잠금을 얻지 못해 이번 실행을 멈춘다: {}", e.getMessage(), e);
            finish();
            return;
        }
        try {
            if (tourApiReportOnly) {
                stage("[TourAPI report]", () -> {
                    if (!"report".equals(tourApiMode)) throw new BatchStageFailed("TourAPI report-only는 report 모드가 필요합니다");
                    runTourApi();
                });
            } else {
                if ((enrichEnabled || embeddingEnabled) && batchRunLock.hasPendingProviderCalls()) {
                    failedStages.add("승격 보강·임베딩 처리 중");
                } else {
                    runStages();
                }
            }
        } catch (java.sql.SQLException e) {
            failedStages.add("보강 실행 소유권 확인");
        } finally {
            batchRunLock.close();
        }
        finish();
    }

    private void runStages() {
        Map<Long, PlaceReferenceGuard.Ref> referenced = null;
        try {
            referenced = placeReferenceGuard.snapshot();
        } catch (RuntimeException e) {
            failedStages.add("[0] 일정 참조 장소 기록");
            log.error("[0] 일정 참조 장소 기록 실패, 끝의 확인을 건너뛴다: {}", e.getMessage(), e);
        }

        if (destinationsEnabled) stage("[0] 여행지 사전 맞춤", destinationCatalogSync::run);

        // 적재 전에 비어 있는 지문을 채워야 첫 실행에서도 이번 적재로 바뀐 행을 알아본다.
        stage("[0] 장소 입력 지문 채우기", placeInvalidationJob::adopt);

        if (foursquareEnabled) {
            log.info("[1/4] Foursquare 장소 시딩 시작");
            stage("[1/4] Foursquare 장소 시딩", foursquareSeeder::seed);
        } else {
            log.info("[1/4] Foursquare 장소 시딩 건너뜀 (batch.foursquare.enabled=false)");
        }

        if (tourApiStagesEnabled()) {
            stage("[1/4-TourAPI] 수집·조회", this::runTourApi);
        }

        if (gatewaysEnabled) {
            log.info("[1/4-관문] 해외 관문 적재 시작");
            stage("[1/4-관문] 해외 관문 적재", gatewaySeeder::seed);
        }

        // 인기도 매칭보다 먼저 돌아야 새로 넣은 명소도 같은 실행에서 인기도·보강 대상이 된다.
        if (wikidataLandmarksEnabled) {
            log.info("[1/4-명소] Wikidata 대표 명소 적재 시작");
            stage("[1/4-명소] Wikidata 대표 명소 적재", wikidataLandmarkSeeder::seed);
        } else {
            log.info("[1/4-명소] Wikidata 대표 명소 적재 건너뜀 (batch.wikidata.landmarks.enabled=false)");
        }

        // 모든 적재 뒤, 역할 기록·보강·임베딩 전에 돌아야 바뀐 행이 같은 실행에서 다시 만들어진다.
        stage("[1/4-무효화] 바뀐 장소 파생 데이터 비우기", placeInvalidationJob::run);
        // 무효화가 비운 입장료도 다시 채우도록 무효화 뒤에 돈다. 외부 호출이 없어 상세 조회를 끈 실행에서도 돈다.
        if ("apply".equals(tourApiMode) || !tourApiStagesEnabled()) {
            stage("[1/4-공식 요금] 저장된 관광공사 요금 다시 읽기", tourApiDetailJob::reparseStoredFees);
        }

        // 보강은 하루 가까이 걸릴 수 있어 인기도를 먼저 채워야 중간에 끊겨도 유명한 장소부터 끝나 있다.
        // Maps 약관 3.2.3(a)가 세부정보·좌표·평점 캐싱을 금지해 인기도는 Wikidata로 채운다.
        if (wikidataEnabled) {
            log.info("[2/4] Wikidata 인기도 매칭 시작");
            stage("[2/4] Wikidata 인기도 매칭", wikidataSitelinksJob::run);
        } else {
            log.info("[2/4] Wikidata 인기도 매칭 건너뜀 (batch.wikidata.enabled=false)");
        }

        if (roleBackfillEnabled) {
            log.info("[2/4-역할] 비방문 장소 역할 기록 시작");
            stage("[2/4-역할] 비방문 장소 역할 기록", placeRoleBackfillJob::run);
        }

        // 역할 기록 뒤에 돌아야 비방문 장소에 사진을 붙이지 않고, 인기도 매칭 뒤라 새로 매칭된 항목도 대상이 된다.
        if (commonsImagesEnabled) {
            log.info("[2/4-사진] 위키미디어 공용 사진 연결 시작");
            stage("[2/4-사진] 위키미디어 공용 사진 연결", commonsImageJob::run);
        }

        // 공용 사진(P18) 뒤라 Wikidata 대표 사진이 있는 장소에 좌표로 찾은 사진을 붙이지 않는다.
        if (webFactsEnabled) {
            log.info("[2/4-웹 사실] 웹 수집 사실·사진 반영 시작");
            stage("[2/4-웹 사실] 웹 수집 사실·사진 반영", placeWebFactJob::run);
        }

        // 보강이 tags/description을 채우고 임베딩을 초기화하므로 임베딩보다 먼저 돌아야 같은 실행에 반영된다.
        if (enrichEnabled) {
            BatchEnrichScheduler.Mode mode = batchEnrichScheduler.mode();
            log.info("[3/4] {} 배치 보강 시작", mode == null ? "알 수 없는 모드의" : switch (mode) {
                case ATTRIBUTES -> "속성(v2)";
                case INGREDIENTS -> "식당 주재료";
                case DESCRIPTIONS -> "장소 소개 고쳐 쓰기";
                case V1 -> "태그/설명";
            });
            stage("[3/4] 배치 보강", batchEnrichScheduler::enrich);
        } else {
            log.info("[3/4] 태그/설명 배치 보강 건너뜀 (batch.enrich.enabled=false)");
        }

        if (nameKoOverridesEnabled) {
            log.info("[3/4-이름] 한국어 이름 보정표 적용 시작");
            stage("[3/4-이름] 한국어 이름 보정표 적용", nameKoOverrideJob::run);
        }

        if (embeddingEnabled) {
            log.info("[4/4] 임베딩 배치 생성 시작");
            stage("[4/4] 임베딩 배치 생성", embeddingBatchJob::execute);
        } else {
            log.info("[4/4] 임베딩 배치 생성 건너뜀 (batch.embedding.enabled=false)");
        }

        // 임베딩 뒤에 돌아야 같은 실행에서 다시 임베딩된 행도 검색에 나오는 행으로 보고 대표를 고른다.
        if (placeLinksEnabled) {
            log.info("[4/4-같은 장소] 같은 장소·딸린 장소 판정 시작");
            stage("[4/4-같은 장소] 같은 장소·딸린 장소 판정", placeLinkJob::run);
        }

        if (referenced == null) return;
        Map<Long, PlaceReferenceGuard.Ref> before = referenced;
        stage("[5] 일정 참조 장소 확인", () -> {
            PlaceReferenceGuard.Report report = placeReferenceGuard.compare(before);
            log.info("[5] 일정 참조 장소: {}", report.summary());
            if (report.lostPlaces()) throw new BatchStageFailed("일정이 참조하는 장소가 사라졌다: " + report.summary());
        });
    }

    private void finish() {
        if (failedStages.isEmpty()) {
            log.info("=== 배치 파이프라인 완료 ===");
        } else {
            log.error("=== 배치 파이프라인 실패 단계 {}개: {} ===", failedStages.size(), failedStages);
        }
        if (exitOnFinish) System.exit(SpringApplication.exit(context));
    }

    private boolean tourApiStagesEnabled() {
        return tourApiEnabled || tourApiSyncEnabled || tourApiDetailEnabled || tourApiEventsEnabled || tourApiAccessEnabled;
    }

    private void runTourApi() {
        boolean apply = "apply".equals(tourApiMode);
        if (!apply && !"report".equals(tourApiMode)) throw new BatchStageFailed("TourAPI mode 설정 오류");
        tourApiClient.purgeExpiredCache();
        try {
            Map<String, Long> approved = new java.util.LinkedHashMap<>();
            if (tourApiSyncEnabled) {
                var change = tourApiSyncJob.run(false);
                var reviews = tourApiReviewJob.reviewKorean(change.listings());
                reviews.stream().filter(r -> "LINKED".equals(r.status()))
                        .filter(r -> !apply || tourApiReviewJob.applyKoreanLink(r))
                        .forEach(r -> approved.put(r.contentId(), r.placeId()));
                log.info("TourAPI 변경 목록 동일성 검토 {}", reviews);
                if (apply) {
                    boolean reviewed = reviews.stream().noneMatch(r ->
                            r.reason().equals("review_per_run_limit") || r.reason().equals("source_query_deferred"));
                    tourApiSyncJob.run(true, approved, reviewed);
                }
            }
            // 신규 장소는 후보로만 보고하고 기존 카탈로그 승격 절차에서 승인한다.
            if (tourApiEnabled) tourApiSeeder.seed(false);
            if (tourApiDetailEnabled) tourApiDetailJob.run(apply, apply ? List.of() : List.copyOf(approved.keySet()));
            if (tourApiAccessEnabled) tourApiReviewJob.runAccessibility(apply);
            if (tourApiEventsEnabled && apply) tourApiEventJob.run();
        } finally {
            tourApiClient.logUsage();
        }
    }

    private void stage(String label, Runnable job) {
        Long historyId = batchRunLog.start(runId, label);
        try {
            job.run();
            batchRunLog.finish(historyId, true, null);
            log.info("{} 완료", label);
        } catch (Exception e) {
            failedStages.add(label);
            batchRunLog.finish(historyId, false, e.getMessage());
            log.error("{} 실패, 이후 단계 계속 진행: {}", label, e.getMessage(), e);
        }
    }

    @Override
    public int getExitCode() {
        return failedStages.isEmpty() ? 0 : 1;
    }
}
