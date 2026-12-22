package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichedInput;
import com.shg.trip.shgtrip.domain.planning.dto.ItineraryData;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.stream.Collectors;

/**
 * @Async 실행기에서 자기 호출 없이 @Transactional을 적용하려고 분리한 빈이다.
 * toEntity()와 save()가 한 트랜잭션에 있어야 cascade가 깨지지 않는다.
 */
@Component
@RequiredArgsConstructor
public class ItinerarySaveHelper {

    private final ItineraryDataMapper itineraryDataMapper;
    private final ItineraryRepository itineraryRepository;
    private final ActiveUserGuard activeUserGuard;
    private final PlaceRepository placeRepository;
    private final QualityGate qualityGate;
    private final GenerationJobs jobs;

    /** @param verdict 저장한 엔티티의 관문 판정. 판정이 실패했으면 null */
    public record Saved(Itinerary itinerary, ItineraryRules.Verdict verdict) {}

    /**
     * 관문이 HARD로 판정하면 {@link QualityGate.Rejected}를 던지고 저장하지 않는다.
     *
     * @param referenceCenters 여행지별 중심점. null이면 일정에 든 장소들의 median을 쓴다.
     */
    @Transactional
    public Saved save(ItineraryData data, EnrichedInput input, Long userId,
                      List<double[]> referenceCenters, QualityGate.PlanContext planContext) {
        return save(data, input, userId, referenceCenters, planContext, null);
    }

    @Transactional
    public Saved save(ItineraryData data, EnrichedInput input, Long userId, List<double[]> referenceCenters,
                      QualityGate.PlanContext planContext, SavedTripRevision revision) {
        return save(data, input, userId, referenceCenters, planContext, revision, null);
    }

    private Saved save(ItineraryData data, EnrichedInput input, Long userId, List<double[]> referenceCenters,
                       QualityGate.PlanContext planContext, SavedTripRevision revision, UUID resumedJob) {
        Long ownerId = activeUserGuard.lockOwner(userId);
        if (revision != null) {
            var source = itineraryRepository.findByIdForUpdate(revision.itineraryId())
                    .filter(it -> ownerId.equals(it.getUserId()) && it.getVersion() == revision.version());
            if (source.isEmpty()) throw revisionChanged();
        }
        Itinerary itinerary = itineraryDataMapper.toEntity(data, input, ownerId, referenceCenters);
        // 매퍼는 DB에서 못 찾은 장소의 스텝을 버린다. 전부 버려지면 제목만 있는 빈 일정이 저장되고
        // 성공으로 집계돼 쿼터까지 깎이므로, 저장 전에 실패로 돌린다.
        if (itinerary.getSteps().isEmpty()) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_PLACE_DATA);
        }
        if (revision != null && !revision.preservesChoices(itinerary)) {
            throw new BusinessException(ErrorCode.QUALITY_GATE_FAILED, "직접 편집한 날짜·순서 또는 제외 장소를 지키는 변경안을 찾지 못했어요. 원래 일정은 그대로 이용할 수 있어요.");
        }
        ItineraryRules.Verdict verdict = qualityGate.admit(itinerary, planContext);
        itinerary.assignCoverFromSteps();
        if (itinerary.getCoverPlaceId() == null) {
            mainRegion(itinerary).flatMap(region -> placeRepository
                            .findCoverCandidates(region, PageRequest.of(0, 1)).stream().findFirst())
                    .ifPresent(place -> itinerary.assignCoverPlaceIfAbsent(place.getId()));
        }
        itinerary.recalculateEstimatedCost();
        if (resumedJob != null) itinerary.linkResumedGeneration(resumedJob);
        return new Saved(itineraryRepository.save(itinerary), verdict);
    }

    @Transactional(readOnly = true)
    public void requireCurrentRevision(Long userId, SavedTripRevision revision) {
        if (revision == null) return;
        var source = itineraryRepository.findById(revision.itineraryId())
                .filter(it -> it.getVersion() == revision.version() && activeUserGuard.sameOwner(userId, it.getUserId()));
        if (source.isEmpty()) throw revisionChanged();
    }

    @Transactional
    public Saved saveGenerated(ItineraryData data, EnrichedInput input, Long userId, List<double[]> referenceCenters,
                               QualityGate.PlanContext context, SavedTripRevision revision, String jobId) {
        jobs.prepareSave(jobId, userId);
        Saved saved = save(data, input, userId, referenceCenters, context, revision);
        jobs.saved(jobId, userId, saved.itinerary().getId());
        return saved;
    }

    @Transactional
    public Saved saveResumed(ItineraryData data, EnrichedInput input, Long userId, List<double[]> referenceCenters,
                             QualityGate.PlanContext planContext, SavedTripRevision revision, String jobId,
                             BooleanSupplier active) {
        requireActiveJob(active);
        jobs.prepareSave(jobId, userId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                requireActiveJob(active);
            }
        });
        Saved saved = save(data, input, userId, referenceCenters, planContext, revision, UUID.fromString(jobId));
        jobs.saved(jobId, userId, saved.itinerary().getId());
        return saved;
    }

    @Transactional(readOnly = true)
    public Optional<Long> findResumedResult(UUID jobId, Long requester) {
        return itineraryRepository.findByResumedGenerationJobIdAndDeletedAtIsNull(jobId)
                .filter(it -> activeUserGuard.sameOwner(requester, it.getUserId()))
                .map(Itinerary::getId);
    }

    private static void requireActiveJob(BooleanSupplier active) {
        if (!active.getAsBoolean()) throw new CancellationException("generation superseded");
    }

    private static BusinessException revisionChanged() {
        return new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT,
                "생성 중 원본 일정이 바뀌었어요. 최신 일정에서 다시 상담해 주세요.");
    }

    /** 스텝 장소가 가장 많이 속한 지역. */
    private static Optional<String> mainRegion(Itinerary itinerary) {
        Map<String, Long> counts = itinerary.getSteps().stream()
                .map(ItineraryStep::getPlace)
                .filter(Objects::nonNull)
                .map(Place::getRegion)
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        return counts.entrySet().stream()
                .max(Map.Entry.<String, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey);
    }
}
