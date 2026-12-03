package com.shg.trip.shgtrip.domain.place.batch;

import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.place.vector.PlaceVectorSearchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Slf4j
@Component
@Profile("batch")
public class EmbeddingBatchJob {

    private final PlaceRepository placeRepository;
    private final PlaceVectorSearchService placeVectorSearchService;
    private final PlaceEmbedder embedder;

    public EmbeddingBatchJob(PlaceRepository placeRepository, PlaceVectorSearchService placeVectorSearchService,
                             PlaceEmbedder embedder) {
        this.placeRepository = placeRepository;
        this.placeVectorSearchService = placeVectorSearchService;
        this.embedder = embedder;
    }

    @Value("${batch.embedding.batch-size:100}")
    private int batchSize;

    /**
     * 임베딩 대상 지역(쉼표 구분, 예: Jeju,Seoul,Busan). 비우면 전 지역.
     * 대량 적재 뒤 확인할 지역만 임베딩해 OpenAI 호출을 줄인다.
     */
    @Value("${batch.embedding.regions:}")
    private List<String> regions;

    @Value("${batch.embedding.country:}")
    private String country = "";

    /** failedIds는 embedding이 여전히 NULL이라 다음 조회에 다시 잡히므로 이번 실행에서 제외할 ID다. */
    record BatchResult(int success, int failed, List<Long> failedIds) {
    }

    private int apiFailures;

    /**
     * 미임베딩이 이만큼 이상이면 근사 검색 인덱스를 내렸다가 끝나고 다시 만든다. 내린 동안 운영 검색이 전수 비교로
     * 느려지므로 나라 하나 적재(수만~십수만 건)는 인덱스를 둔 채 넣고, 전량 재임베딩만 내린다.
     */
    @Value("${batch.embedding.ann-rebuild-min-pending:200000}")
    private long annRebuildMinPending;

    /** 실행당 임베딩할 장소 수 상한(0=무제한). 상시 수집이 하루 비용 상한 안에서 대기를 나눠 처리한다. */
    @Value("${batch.embedding.max-places:0}")
    private long maxPlaces;

    /**
     * 매번 첫 페이지를 다시 조회하며 이번 실행의 실패 ID를 거른다. 성공한 만큼 남은 건수가 줄어
     * 고정 offset을 늘리면 앞서 나가 처리 안 된 레코드를 남긴 채 조기 종료된다.
     */
    public void execute() {
        log.info("EmbeddingBatchJob 시작 - batchSize={}", batchSize);

        int totalProcessed = 0;
        int totalFailed = 0;
        apiFailures = 0;
        Set<Long> excludedIds = new HashSet<>();
        boolean indexDropped = false;

        try {
            while (true) {
                List<String> target = regions == null ? List.of()
                        : regions.stream().map(String::trim).filter(r -> !r.isEmpty()).toList();
                var firstPage = PageRequest.of(0, batchSize);
                Page<Place> page;
                if (!country.isBlank()) {
                    if (!country.matches("[A-Z]{2}") || !target.isEmpty()) {
                        throw new BatchStageFailed("국가 임베딩에 유효한 국가 코드 한 개가 필요합니다");
                    }
                    page = placeRepository.findEmbeddingTargetsByCountry(country, firstPage);
                } else {
                    page = target.isEmpty()
                            ? placeRepository.findByEmbeddingIsNullAndActiveTrue(firstPage)
                            : placeRepository.findByEmbeddingIsNullAndActiveTrueAndRegionIn(target, firstPage);
                }

                if (page.isEmpty()) {
                    break;
                }
                // 행마다 인덱스를 갱신하면 전량 적재가 몇 배 느려져 내렸다가 끝나고 한 번에 만든다.
                if (country.isBlank() && !indexDropped && page.getTotalElements() >= annRebuildMinPending) {
                    placeVectorSearchService.dropAnnIndex();
                    indexDropped = true;
                }

                long left = maxPlaces > 0 ? maxPlaces - totalProcessed - totalFailed : Long.MAX_VALUE;
                if (left <= 0) {
                    log.info("실행당 상한 {}건에 닿아 남은 미임베딩 {}건은 다음 실행으로 넘김", maxPlaces, page.getTotalElements());
                    break;
                }
                List<Place> places = page.getContent().stream()
                        .filter(p -> !excludedIds.contains(p.getId()))
                        .limit(left)
                        .toList();

                if (places.isEmpty()) {
                    // 남은 건 이번 실행에서 실패한 장소뿐이며 다음 실행에서 재시도한다
                    break;
                }

                log.info("배치 처리 중 - {}건 (전체 미임베딩: {}건)", places.size(), page.getTotalElements());

                BatchResult result = processBatch(places);
                totalProcessed += result.success();
                totalFailed += result.failed();
                excludedIds.addAll(result.failedIds());
            }
        } finally {
            if (indexDropped) placeVectorSearchService.createAnnIndex();
        }

        log.info("EmbeddingBatchJob 완료 - 처리: {}건, 실패: {}건", totalProcessed, totalFailed);
        // 이름 없는 행처럼 텍스트를 못 만드는 행은 매번 실패해 단계 실패로 세지 않는다.
        if (apiFailures > 0) throw new BatchStageFailed("임베딩 API·저장 실패 " + apiFailures + "회");
    }

    /** 반환값은 임베딩을 저장하지 못한 장소 ID다. 기존 임베딩은 그대로 남는다. */
    public List<Long> reembed(List<Place> places) {
        int size = Math.max(1, batchSize);
        List<Long> failedIds = new ArrayList<>();
        for (int from = 0; from < places.size(); from += size) {
            failedIds.addAll(processBatch(places.subList(from, Math.min(from + size, places.size()))).failedIds());
        }
        return failedIds;
    }

    BatchResult processBatch(List<Place> places) {
        PlaceEmbedder.Result result = embedder.embed(places);
        if (result.apiFailed()) apiFailures++;
        return new BatchResult(result.success(), result.failed(), result.failedIds());
    }
}
