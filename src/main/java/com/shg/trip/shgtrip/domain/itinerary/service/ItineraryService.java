package com.shg.trip.shgtrip.domain.itinerary.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.*;
import com.shg.trip.shgtrip.domain.itinerary.entity.AlternativeOption;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryEditEvent;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.itinerary.repository.GenerationTraceRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryEditEventRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.place.enrich.PromotedPlaceEnricher;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.service.AccessFares;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules;
import com.shg.trip.shgtrip.domain.planning.service.OpeningCheck;
import com.shg.trip.shgtrip.domain.planning.service.PartyCosts;
import com.shg.trip.shgtrip.domain.planning.service.QualityGate;
import com.shg.trip.shgtrip.domain.planning.service.SavedDayEdits;
import com.shg.trip.shgtrip.domain.planning.service.SavedItineraryFacts;
import com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning;
import com.shg.trip.shgtrip.domain.planning.service.CriticalConnectionReview;
import com.shg.trip.shgtrip.domain.planning.service.TransportLeg;
import com.shg.trip.shgtrip.domain.planning.service.TripRoutes;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ItineraryService {

    private static final int SHARE_EXPIRE_DAYS = 7;
    /** 하루 스텝 상한. 장소 추가로 한 날에 끝없이 쌓이지 않게 한다(생성 일정 하루 최대보다 넉넉하다). */
    static final int MAX_STEPS_PER_DAY = 14;

    private final ItineraryRepository itineraryRepository;
    private final PlaceRepository placeRepository;
    private final PlaceFactsReader placeFactsReader;
    private final PromotedPlaceEnricher placeEnricher;
    private final GenerationTraceRepository generationTraceRepository;
    private final ItineraryEditEventRepository editEventRepository;
    private final QualityGate qualityGate;
    private final TripRoutes tripRoutes;
    private final TransactionTemplate transactionTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional(readOnly = true)
    public ItineraryResponse getItinerary(Long itineraryId, Long userId) {
        Itinerary itinerary = findAndVerifyOwner(itineraryId, userId);
        return toResponse(itinerary);
    }

    @Transactional(readOnly = true)
    public Page<ItinerarySummaryResponse> getMyItineraries(Long userId, Pageable pageable) {
        Page<Itinerary> page = itineraryRepository
                .findByUserIdAndDeletedAtIsNullOrderByCreatedAtDesc(userId, pageable);

        // 사진은 적재 배치(TourAPI·위키미디어 공용)가 채운 주소뿐이라 조회 시점에 채울 경로가 없다.
        // Google 사진은 Maps 약관 3.2.3(a)가 캐싱을 금지해 쓰지 않는다.
        List<Long> coverPlaceIds = page.getContent().stream()
                .map(Itinerary::getCoverPlaceId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        List<Place> coverPlaces = coverPlaceIds.isEmpty()
                ? List.of()
                : placeRepository.findAllById(coverPlaceIds);

        Map<Long, Place> coverById = coverPlaces.stream()
                .collect(Collectors.toMap(Place::getId, p -> p));

        return page.map(i -> ItinerarySummaryResponse.from(
                i, i.getCoverPlaceId() != null ? coverById.get(i.getCoverPlaceId()) : null));
    }

    private ItineraryResponse toResponse(Itinerary itinerary) {
        List<Long> placeIds = itinerary.getSteps().stream().map(ItineraryStep::getPlace).filter(Objects::nonNull)
                .map(Place::getId).distinct().toList();
        return toResponse(itinerary, placeEnricher.pendingAmong(placeIds));
    }

    /** 스텝과 대안 장소의 웹 사실을 한 번에 읽는다. */
    private Map<Long, VisitFacts> visitFacts(Itinerary itinerary) {
        List<Long> ids = itinerary.getSteps().stream()
                .flatMap(s -> java.util.stream.Stream.concat(java.util.stream.Stream.of(s.getPlace()),
                        s.getAlternatives().stream().map(AlternativeOption::getPlace)))
                .filter(Objects::nonNull).map(Place::getId).distinct().toList();
        Map<Long, VisitFacts> out = new java.util.HashMap<>();
        var conditions = qualityGate.conditionsOf(itinerary);
        placeFactsReader.find(ids).forEach((id, fact) -> out.put(id,
                conditions == null ? fact.visit() : conditions.visitFacts(id, fact.visit())));
        return out;
    }

    /** 표지 장소가 스텝 밖(여행지 대표 사진)이면 따로 읽는다. */
    private ItineraryResponse toResponse(Itinerary itinerary, List<Long> enrichingPlaceIds) {
        Long coverId = itinerary.getCoverPlaceId();
        Place cover = coverId == null ? null : itinerary.getSteps().stream()
                .map(ItineraryStep::getPlace)
                .filter(p -> p != null && coverId.equals(p.getId()))
                .findFirst()
                .orElseGet(() -> placeRepository.findById(coverId).orElse(null));
        var facts = visitFacts(itinerary);
        var access = AccessFares.forTrip(SavedItineraryFacts.steps(itinerary), facts, qualityGate.partySize(itinerary));
        return ItineraryResponse.from(itinerary, cover, enrichingPlaceIds, facts,
                qualityGate.reservations(itinerary), qualityGate.budgetComparison(itinerary, access), access);
    }

    @Transactional
    public ItineraryResponse updateItinerary(Long itineraryId, Long userId, ItineraryUpdateRequest request) {
        Itinerary itinerary = findEditableForUpdate(itineraryId, userId);
        itinerary.updateInfo(request.title(), request.tags(), request.totalBudget());
        if (request.totalBudget() != null) qualityGate.enforceBudgetAfterEdit(itinerary);
        entityManager.flush();
        return toResponse(itinerary);
    }

    @Transactional
    public ItineraryResponse finalizeItinerary(Long itineraryId, Long userId) {
        return finalizeItinerary(itineraryId, userId, null);
    }

    @Transactional
    public ItineraryResponse finalizeItinerary(Long itineraryId, Long userId, Integer expectedVersion) {
        Itinerary itinerary = findEditableForUpdate(itineraryId, userId);
        if (itinerary.getStatus() == Itinerary.ItineraryStatus.FINALIZED) {
            return toResponse(itinerary);
        }
        if (expectedVersion != null && !expectedVersion.equals(itinerary.getVersion())) {
            throw new BusinessException(ErrorCode.ITINERARY_VERSION_CONFLICT);
        }
        if (itinerary.getSteps().isEmpty()) {
            throw new BusinessException(ErrorCode.ITINERARY_EMPTY);
        }
        itinerary.complete();
        recordEdit(itinerary, userId, ItineraryEditEvent.Type.FINALIZE, null, null,
                payload("stepCount", itinerary.getSteps().size()));
        entityManager.flush();
        return toResponse(itinerary);
    }

    @Transactional
    public void deleteItinerary(Long itineraryId, Long userId) {
        Itinerary itinerary = findEditableForUpdate(itineraryId, userId);
        recordEdit(itinerary, userId, ItineraryEditEvent.Type.DELETE_ITINERARY, null, null,
                payload("stepCount", itinerary.getSteps().size(),
                        "finalized", itinerary.getStatus() == Itinerary.ItineraryStatus.FINALIZED));
        itinerary.softDelete();
        itineraryRepository.clearUndo(itineraryId);
        // 요청 문장이 들어 있어 개인정보처리방침상 같이 지운다
        generationTraceRepository.deleteByItineraryId(itineraryId);
    }

    @Transactional
    public ShareLinkResponse generateShareLink(Long itineraryId, Long userId) {
        Itinerary itinerary = findEditableForUpdate(itineraryId, userId);
        // 다시 누를 때마다 새로 발급하면 이미 보낸 링크가 죽으므로 유효한 토큰은 그대로 돌려준다.
        if (itinerary.getShareToken() != null
                && (itinerary.getShareExpiresAt() == null || itinerary.getShareExpiresAt().isAfter(OffsetDateTime.now()))) {
            return new ShareLinkResponse(itinerary.getShareToken(), itinerary.getShareExpiresAt());
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        OffsetDateTime expiresAt = OffsetDateTime.now().plusDays(SHARE_EXPIRE_DAYS);
        itinerary.generateShareToken(token, expiresAt);
        return new ShareLinkResponse(token, expiresAt);
    }

    @Transactional(readOnly = true)
    public ItineraryResponse getSharedItinerary(String shareToken) {
        Itinerary itinerary = itineraryRepository.findByShareToken(shareToken)
                .orElseThrow(() -> new BusinessException(ErrorCode.ITINERARY_NOT_FOUND, "공유 링크를 찾을 수 없습니다."));

        if (itinerary.getShareExpiresAt() != null
                && itinerary.getShareExpiresAt().isBefore(OffsetDateTime.now())) {
            throw new BusinessException(ErrorCode.ITINERARY_NOT_FOUND, "만료된 공유 링크입니다.");
        }
        return toResponse(itinerary, List.of()).forSharing();
    }

    /**
     * 선택 후 해당 step과 다음 step의 교통 거리를 좌표 기반으로 재계산한다.
     */
    public ItineraryResponse selectAlternative(Long itineraryId, Long stepId, Long alternativeId, Long userId) {
        return selectAlternative(itineraryId, stepId, alternativeId, userId, null);
    }

    public ItineraryResponse selectAlternative(Long itineraryId, Long stepId, Long alternativeId, Long userId,
                                               Integer expectedVersion) {
        return edit(itineraryId, userId, expectedVersion, routes -> {
            Itinerary itinerary = routes.lock();
            selectAlternative(itinerary, stepId, alternativeId, userId, routes);
        });
    }

    private static AlternativeOption availableAlternative(ItineraryStep step, Long alternativeId) {
        AlternativeOption option = step.getAlternatives().stream()
                .filter(a -> a.getId().equals(alternativeId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "대안 장소를 찾을 수 없습니다."));
        if (!SavedItineraryFacts.available(option.getPlace())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "더 이상 이용할 수 없는 대안이에요. 다른 장소를 골라 주세요.");
        }
        return option;
    }

    private void selectAlternative(Itinerary itinerary, Long stepId, Long alternativeId, Long userId, EditRoutes routes) {

        ItineraryStep step = itinerary.getSteps().stream()
                .filter(s -> s.getId().equals(stepId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "일정 단계를 찾을 수 없습니다."));

        AlternativeOption selected = availableAlternative(step, alternativeId);
        Long fromPlaceId = placeIdOf(step);
        boolean lodging = SavedDayEdits.isLodging(step.getPlace());
        List<ItineraryStep> nights = lodging ? sameStay(itinerary, step) : List.of(step);
        Map<Integer, String> starts = new java.util.TreeMap<>();
        nights.forEach(night -> starts.put(night.getDayNumber(), dayStartOf(itinerary, night.getDayNumber())));
        routes.keepStarts.putAll(routes.originalStarts);
        step.selectAlternative(selected);
        // 연박 숙소는 밤마다 다른 숙소가 되면 짐을 매일 옮기는 일정이 된다.
        for (ItineraryStep night : nights) {
            if (night != step) night.stayAt(step.getPlace(), step.getNotes(), step.getEstimatedCost(), step.getCostBasis());
        }
        routes.editId = recordEdit(itinerary, userId, ItineraryEditEvent.Type.SELECT_ALTERNATIVE, step.getDayNumber(), stepId,
                payload("fromPlaceId", fromPlaceId, "toPlaceId", placeIdOf(step), "stepOrder", step.getStepOrder(),
                        "days", nights.stream().map(ItineraryStep::getDayNumber).toList()));

        // DELETE가 INSERT보다 먼저 나가야 Hibernate orphanRemoval flush가 충돌하지 않는다.
        entityManager.flush();

        for (ItineraryStep night : nights) {
            recalculateTransportation(routes, night);
            if (lodging) leaveLodging(routes, night, starts);
        }
        starts.forEach((day, start) -> {
            if (start != null) retimeDay(routes, day, start);
        });
    }

    /**
     * 대안으로 바꿨을 때의 변화. 일정은 바꾸지 않는다. 이동은 {@link #recalculateTransportation}처럼 같은 날 앞뒤 구간만
     * 다시 재고, 잴 수 없으면 저장된 값을 둔다. 안내는 편집 재판정과 같은 판정으로 만든다.
     */
    public AlternativePreviewResponse previewAlternative(Long itineraryId, Long stepId, Long alternativeId,
                                                         Long userId) {
        EditRoutes routes = new EditRoutes(null);
        AlternativePreviewResponse estimated = transactionTemplate.execute(s ->
                previewAlternative(itineraryId, stepId, alternativeId, userId, routes, Map.of()));
        if (routes.pending.isEmpty() || !tripRoutes.editRoutingAllowed(userId)) return estimated;
        Map<Long, TransportLeg> routed = routes.routeOutsideLock(false);
        return transactionTemplate.execute(s ->
                previewAlternative(itineraryId, stepId, alternativeId, userId,
                        new EditRoutes(itineraryId, userId, routes.originalVersion), routed));
    }

    /**
     * @param routed 잠금 밖에서 물어 본 구간(도착 스텝 id별). 비어 있으면 거리 추정이고, 이웃이 바뀐 구간도 추정으로 둔다
     */
    private AlternativePreviewResponse previewAlternative(Long itineraryId, Long stepId, Long alternativeId,
                                                          Long userId, EditRoutes routes,
                                                          Map<Long, TransportLeg> routed) {
        Itinerary itinerary = findAndVerifyOwner(itineraryId, userId);
        routes.itinerary = itinerary;
        routes.checkVersion();
        routes.preference = qualityGate.transportPreference(itinerary);
        ItineraryStep step = itinerary.getSteps().stream()
                .filter(s -> s.getId().equals(stepId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "일정 단계를 찾을 수 없습니다."));
        AlternativeOption selected = availableAlternative(step, alternativeId);
        Place to = selected.getPlace();

        List<ItineraryStep> sorted = byStepOrder(itinerary.getSteps());
        ItineraryStep prev = sameDayNeighbor(sorted, step, -1);
        ItineraryStep next = sameDayNeighbor(sorted, step, 1);
        GeoUtils.TransportLeg incoming = prev == null ? null
                : routes.preview(prev, prev.getPlace(), to, step, routed.get(step.getId()));
        GeoUtils.TransportLeg outgoing = next == null ? null
                : routes.preview(step, to, next.getPlace(), next, routed.get(next.getId()));

        QualityGate.SwapPreview quality = qualityGate.previewSwap(itinerary, step, to, incoming, next, outgoing);
        List<String> now = itinerary.getQualityNotices() == null ? List.of() : itinerary.getQualityNotices();
        List<String> after = quality == null ? now : quality.notices();
        LocalDate date = itinerary.getStartDate() == null ? null
                : itinerary.getStartDate().plusDays(step.getDayNumber() - 1L);
        Integer alreadyOnDay = sorted.stream()
                .filter(s -> s != step && s.getPlace() != null && s.getPlace().getId().equals(to.getId()))
                .map(ItineraryStep::getDayNumber)
                .findFirst().orElse(null);

        Set<String> before = qualityGate.editBlocking(itinerary).stream().map(ItineraryService::blockingKey)
                .collect(Collectors.toSet());
        String blocked = quality == null ? null : quality.blocking().stream()
                .filter(v -> !before.contains(blockingKey(v))).findFirst().map(ItineraryService::blockedReason)
                .orElse(null);
        int nights = SavedDayEdits.isLodging(step.getPlace()) ? sameStay(itinerary, step).size() : 1;
        VisitFacts replacementFacts = quality == null ? null : quality.replacementFacts();
        if (routed.values().stream().anyMatch(TransportLeg::unreachable)) {
            blocked = "변경한 구간에 해당 시각에 이용할 수 있는 교통편이 없어요.";
        }
        if (quality != null && quality.overflow()) blocked = "변경하면 그날 일정이 자정을 넘겨요.";
        String start = quality == null || quality.start() == null ? step.getStartTime() : quality.start();
        String end = quality == null || quality.end() == null ? step.getEndTime() : quality.end();

        return new AlternativePreviewResponse(
                prev == null ? null : legChange(step, incoming),
                next == null ? null : legChange(next, outgoing),
                step.getEstimatedCost(), selected.getEstimatedCost(),
                OpeningCheck.openDuring(to, replacementFacts, date, start, end),
                OpeningCheck.closedOn(to, replacementFacts, date),
                alreadyOnDay,
                now.stream().filter(n -> !after.contains(n)).toList(),
                after.stream().filter(n -> !now.contains(n)).toList(),
                blocked, nights);
    }

    private static AlternativePreviewResponse.LegChange legChange(ItineraryStep arriving,
                                                                  GeoUtils.TransportLeg recalculated) {
        AlternativePreviewResponse.Leg before = AlternativePreviewResponse.Leg.of(arriving);
        return new AlternativePreviewResponse.LegChange(before,
                recalculated == null ? before : AlternativePreviewResponse.Leg.of(recalculated));
    }

    /**
     * 새 순서로 이동을 다시 재고, 스텝마다 제 머무는 시간을 들고 그날 시각을 다시 맞춘다. 하루 시작 시각은 그대로다.
     * orderedStepIds가 해당 day의 전체 스텝 집합과 정확히 일치하지 않으면 거부한다.
     */
    public ItineraryResponse reorderSteps(Long itineraryId, Long userId, Integer dayNumber, List<Long> orderedStepIds) {
        return reorderSteps(itineraryId, userId, dayNumber, orderedStepIds, null);
    }

    public ItineraryResponse reorderSteps(Long itineraryId, Long userId, Integer dayNumber, List<Long> orderedStepIds,
                                          Integer expectedVersion) {
        return edit(itineraryId, userId, expectedVersion, routes -> reorderSteps(routes.lock(), userId, dayNumber, orderedStepIds, routes));
    }

    private void reorderSteps(Itinerary itinerary, Long userId, Integer dayNumber, List<Long> orderedStepIds,
                              EditRoutes routes) {

        List<ItineraryStep> daySteps = itinerary.getSteps().stream()
                .filter(s -> dayNumber.equals(s.getDayNumber()))
                .toList();
        if (daySteps.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "해당 날짜의 일정 단계를 찾을 수 없습니다.");
        }

        Set<Long> dayStepIds = daySteps.stream().map(ItineraryStep::getId).collect(Collectors.toSet());
        Set<Long> requestedIds = new LinkedHashSet<>(orderedStepIds);
        if (requestedIds.size() != orderedStepIds.size() || !requestedIds.equals(dayStepIds)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "재정렬 요청이 해당 날짜의 단계 목록과 일치하지 않습니다.");
        }

        verifyAnchorsKept(daySteps, orderedStepIds);
        TransferLeg transfer = transferLegOf(daySteps);
        String dayStart = dayStartOf(itinerary, dayNumber);
        List<Integer> slots = daySteps.stream()
                .map(ItineraryStep::getStepOrder)
                .sorted()
                .toList();
        Map<Long, ItineraryStep> byId = daySteps.stream()
                .collect(Collectors.toMap(ItineraryStep::getId, s -> s));
        List<Long> placesBefore = daySteps.stream()
                .sorted(Comparator.comparingInt(ItineraryStep::getStepOrder))
                .map(ItineraryService::placeIdOf)
                .toList();
        List<Long> placesAfter = orderedStepIds.stream().map(id -> placeIdOf(byId.get(id))).toList();
        if (!placesBefore.equals(placesAfter)) {
            routes.editId = recordEdit(itinerary, userId, ItineraryEditEvent.Type.REORDER, dayNumber, null,
                    payload("before", placesBefore, "after", placesAfter));
        }
        for (int i = 0; i < orderedStepIds.size(); i++) {
            ItineraryStep step = byId.get(orderedStepIds.get(i));
            if (!Objects.equals(step.getStepOrder(), slots.get(i))) routes.keepStarts.remove(step.getId());
            step.assignOrder(slots.get(i));
        }
        entityManager.flush();

        recalculateDayTransportation(routes, dayNumber, transfer);
        retimeDay(routes, dayNumber, dayStart);
    }

    /**
     * day의 마지막 1스텝은 삭제할 수 없다. 남은 스텝 순서와 해당 day의 이동 정보는 재계산한다.
     */
    public ItineraryResponse deleteStep(Long itineraryId, Long userId, Long stepId) {
        return deleteStep(itineraryId, userId, stepId, null);
    }

    public ItineraryResponse deleteStep(Long itineraryId, Long userId, Long stepId,
                                        Integer expectedVersion) {
        return edit(itineraryId, userId, expectedVersion, routes -> deleteStep(routes.lock(), userId, stepId, routes));
    }

    private void deleteStep(Itinerary itinerary, Long userId, Long stepId, EditRoutes routes) {

        ItineraryStep target = itinerary.getSteps().stream()
                .filter(s -> s.getId().equals(stepId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "일정 단계를 찾을 수 없습니다."));

        Integer dayNumber = target.getDayNumber();
        long dayStepCount = itinerary.getSteps().stream()
                .filter(s -> dayNumber.equals(s.getDayNumber()))
                .count();
        if (dayStepCount <= 1) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "해당 날짜의 마지막 일정은 삭제할 수 없습니다.");
        }
        routes.editId = recordEdit(itinerary, userId, ItineraryEditEvent.Type.DELETE_STEP, dayNumber, stepId,
                payload("placeId", placeIdOf(target), "stepOrder", target.getStepOrder()));
        TransferLeg transfer = transferLegOf(itinerary.getSteps().stream()
                .filter(s -> dayNumber.equals(s.getDayNumber())).toList());
        String dayStart = dayStartOf(itinerary, dayNumber);

        itinerary.removeStep(target);
        entityManager.flush(); // orphanRemoval DELETE가 재정렬 UPDATE보다 먼저 나가야 한다

        List<ItineraryStep> remaining = itinerary.getSteps().stream()
                .sorted(Comparator.comparingInt(ItineraryStep::getDayNumber)
                        .thenComparingInt(ItineraryStep::getStepOrder))
                .toList();
        for (int i = 0; i < remaining.size(); i++) {
            remaining.get(i).assignOrder(i);
        }
        entityManager.flush();

        recalculateDayTransportation(routes, dayNumber, transfer);
        retimeDay(routes, dayNumber, dayStart);
    }

    /**
     * 그날 동선에서 덜 돌아가는 자리에 장소를 넣고 그날 이동·시각을 다시 맞춘다. 숙소·공항·역은 넣지 않는다.
     */
    public ItineraryResponse addStep(Long itineraryId, Long userId, Integer dayNumber, Long placeId) {
        return addStep(itineraryId, userId, dayNumber, placeId, null);
    }

    public ItineraryResponse addStep(Long itineraryId, Long userId, Integer dayNumber, Long placeId,
                                     Integer expectedVersion) {
        return edit(itineraryId, userId, expectedVersion, routes -> addStep(routes.lock(), userId, dayNumber, placeId, routes));
    }

    private void addStep(Itinerary itinerary, Long userId, Integer dayNumber, Long placeId, EditRoutes routes) {
        verifyDay(itinerary, dayNumber);
        Place place = placeRepository.findById(placeId)
                .filter(p -> Boolean.TRUE.equals(p.getActive()) && p.getMergedIntoId() == null)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "장소를 찾을 수 없습니다."));
        if (!SavedDayEdits.isVisitable(place)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "숙소와 공항·역은 일정에 장소로 넣을 수 없어요.");
        }
        if (itinerary.getSteps().stream().anyMatch(s -> Objects.equals(placeIdOf(s), place.getId()))) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "이미 일정에 있는 장소예요.");
        }
        List<ItineraryStep> daySteps = daySteps(itinerary, dayNumber);
        if (daySteps.size() >= MAX_STEPS_PER_DAY) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "이 날에는 장소를 더 넣을 수 없어요.");
        }
        if (!SavedDayEdits.reachableFrom(daySteps, place)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "이 날 동선에서 너무 먼 장소예요.");
        }
        TransferLeg transfer = transferLegOf(daySteps);
        String dayStart = dayStartOf(itinerary, dayNumber);
        var fact = placeFactsReader.find(List.of(place.getId())).get(place.getId());
        SavedDayEdits.NewVisit visit = SavedDayEdits.newVisit(place, fact == null ? VisitFacts.NONE : fact.visit());
        int at = routes.insertion(daySteps, place, visit.minutes(), dayNumber,
                fact == null ? null : fact.visit(), null);
        String from = at == 0 ? dayStart : daySteps.get(at - 1).getEndTime();
        ItineraryStep added = ItineraryStep.builder()
                .dayNumber(dayNumber)
                .stepOrder(0)
                .startTime(from)
                .endTime(SavedDayEdits.plusMinutes(from, visit.minutes()))
                .place(place)
                .notes(SavedItineraryFacts.placeNote(place))
                .estimatedCost(forParty(visit.won(), itinerary))
                .costBasis(visit.costBasis())
                .build();
        itinerary.addStep(added);
        List<ItineraryStep> ordered = new ArrayList<>(daySteps);
        ordered.add(at, added);
        renumber(itinerary, Map.of(dayNumber, ordered));
        entityManager.flush();
        routes.editId = recordEdit(itinerary, userId, ItineraryEditEvent.Type.ADD_STEP, dayNumber, added.getId(),
                payload("placeId", place.getId(), "position", at));

        recalculateDayTransportation(routes, dayNumber, transfer);
        retimeDay(routes, dayNumber, dayStart);
    }

    /**
     * 장소를 다른 날로 옮긴다. 옮긴 날에서 덜 돌아가는 자리에 넣고, 두 날의 이동·시각을 다시 맞춘다.
     */
    public ItineraryResponse moveStep(Long itineraryId, Long userId, Long stepId, Integer toDay) {
        return moveStep(itineraryId, userId, stepId, toDay, null);
    }

    public ItineraryResponse moveStep(Long itineraryId, Long userId, Long stepId, Integer toDay,
                                      Integer expectedVersion) {
        return edit(itineraryId, userId, expectedVersion, routes -> moveStep(routes.lock(), userId, stepId, toDay, routes));
    }

    private void moveStep(Itinerary itinerary, Long userId, Long stepId, Integer toDay, EditRoutes routes) {
        verifyDay(itinerary, toDay);
        ItineraryStep step = itinerary.getSteps().stream()
                .filter(s -> s.getId().equals(stepId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "일정 단계를 찾을 수 없습니다."));
        Integer fromDay = step.getDayNumber();
        if (fromDay.equals(toDay)) return;
        if (!SavedItineraryFacts.available(step.getPlace())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "더 이상 이용할 수 없는 장소예요. 다른 장소로 교체해 주세요.");
        }
        if (SavedDayEdits.isAnchor(step.getPlace())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "숙소와 공항·역은 다른 날로 옮길 수 없어요.");
        }
        List<ItineraryStep> source = new ArrayList<>(daySteps(itinerary, fromDay));
        List<ItineraryStep> target = new ArrayList<>(daySteps(itinerary, toDay));
        if (source.size() <= 1) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "해당 날짜의 마지막 일정은 옮길 수 없습니다.");
        }
        if (target.size() >= MAX_STEPS_PER_DAY) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "옮길 날에는 장소를 더 넣을 수 없어요.");
        }
        if (!SavedDayEdits.reachableFrom(target, step.getPlace())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "옮길 날 동선에서 너무 먼 장소예요.");
        }
        TransferLeg sourceTransfer = transferLegOf(source);
        TransferLeg targetTransfer = transferLegOf(target);
        String sourceStart = dayStartOf(itinerary, fromDay);
        String targetStart = dayStartOf(itinerary, toDay);
        source.remove(step);
        routes.loadTimingFacts(itinerary, List.of(step));
        VisitFacts facts = routes.timingFacts.get(placeIdOf(step));
        String mealStart = SavedDayEdits.mealStartForMove(step, facts);
        int at = routes.insertion(target, step.getPlace(), SavedDayEdits.stayMinutes(step), toDay, facts, mealStart);
        if (mealStart == null) routes.keepStarts.remove(step.getId());
        else routes.keepStarts.put(step.getId(), mealStart);
        target.add(at, step);
        routes.editId = recordEdit(itinerary, userId, ItineraryEditEvent.Type.MOVE_STEP, fromDay, stepId,
                payload("placeId", placeIdOf(step), "toDay", toDay, "position", at));
        step.moveTo(toDay, step.getStepOrder());
        renumber(itinerary, Map.of(fromDay, source, toDay, target));
        entityManager.flush();

        recalculateDayTransportation(routes, fromDay, sourceTransfer);
        recalculateDayTransportation(routes, toDay, targetTransfer);
        retimeDay(routes, fromDay, sourceStart);
        retimeDay(routes, toDay, targetStart);
    }

    /** 고른 숙소에 이어서 묵는 밤들의 숙소 스텝(그날 마지막 스텝). 일차 순이다. */
    private static List<ItineraryStep> sameStay(Itinerary itinerary, ItineraryStep step) {
        Long lodging = placeIdOf(step);
        java.util.function.IntFunction<ItineraryStep> nightOf = day -> {
            List<ItineraryStep> steps = daySteps(itinerary, day);
            ItineraryStep last = steps.isEmpty() ? null : steps.get(steps.size() - 1);
            return last != null && Objects.equals(placeIdOf(last), lodging) ? last : null;
        };
        int from = step.getDayNumber();
        while (from > 1 && nightOf.apply(from - 1) != null) from--;
        List<ItineraryStep> out = new ArrayList<>();
        for (int day = from; nightOf.apply(day) != null; day++) out.add(nightOf.apply(day));
        return out.contains(step) ? out : List.of(step);
    }

    /**
     * 숙소 교체 전 아침 출발 시각을 보존해 다음 날 첫 구간과 방문 시각을 다시 잰다.
     */
    private static void leaveLodging(EditRoutes routes, ItineraryStep lodgingStep, Map<Integer, String> starts) {
        List<ItineraryStep> next = daySteps(lodgingStep.getItinerary(), lodgingStep.getDayNumber() + 1);
        if (next.isEmpty()) return;
        ItineraryStep first = next.get(0);

        Integer prior = first.getTransportationDuration();
        if (first.getStartTime() == null) return;
        if (prior == null) {
            GeoUtils.TransportLeg estimate = SavedItineraryFacts.legBetween(lodgingStep.getPlace(), first.getPlace(),
                    routes.preference);
            if (estimate == null) return;
            prior = estimate.durationMin();
        }
        String depart = SavedDayEdits.plusMinutes(first.getStartTime(), -prior);
        GeoUtils.TransportLeg leg = routes.remember(lodgingStep, lodgingStep.getPlace(), first.getPlace(), first, depart);
        if (leg == null) {
            first.updateTransportation(null, null, null, null);
        } else {
            first.updateTransportation(leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost());
            starts.put(first.getDayNumber(), SavedDayEdits.plusMinutes(depart, leg.durationMin()));
        }
    }

    /**
     * 편집으로 새로 생긴, 그 시각에 들어갈 수 없거나 갈 수 없는 장소가 있으면 편집을 받지 않는다. 편집 전부터 있던 위반
     * (데이터가 서로 맞지 않는 휴무 등)은 그날의 다른 편집을 막지 않는다.
     */
    private void rejectNewBlocking(EditRoutes routes) {
        ItineraryRules.Violation added = qualityGate.editBlocking(routes.itinerary).stream()
                .filter(v -> !routes.blockingBefore.contains(blockingKey(v))).findFirst().orElse(null);
        if (added != null) throw new BusinessException(ErrorCode.INVALID_INPUT, blockedReason(added));
        qualityGate.criticalConnections(routes.itinerary).stream()
                .filter(current -> routes.connectionsBefore.stream().noneMatch(current::wasAlreadyUnconfirmed))
                .findFirst().ifPresent(connection -> {
                    String issue = connection.confirmedConflict() ? "이어지는 교통편이 없어요. "
                            : "여행일의 교통편을 확인하지 못했어요. ";
                    throw new BusinessException(ErrorCode.INVALID_INPUT, connection.to() + "까지 " + issue
                            + "출발편이나 예약에 필요한 이동이어서 일정을 바꾸지 않았어요.");
                });
    }

    private static String blockedReason(ItineraryRules.Violation v) {
        if (v.rule() == ItineraryRules.Rule.RESERVATION_MISSED) {
            return v.evidence().getFirst() + " 예약(" + v.evidence().get(1)
                    + ")을 지킬 수 없어 일정을 바꾸지 않았어요. " + v.message();
        }
        if (v.rule() == ItineraryRules.Rule.SCHEDULE_OVERLAP) {
            return v.day() + "일차에 이전 방문을 끝낸 뒤 " + v.evidence().get(1)
                    + "에 제때 도착할 수 없어 일정을 바꾸지 않았어요.";
        }
        if (v.rule() == ItineraryRules.Rule.DEPARTURE_MISSED || v.rule() == ItineraryRules.Rule.DEPARTURE_UNREACHABLE) {
            return "출발편에 맞춰 도착할 수 없어요. 앞 일정을 줄이거나 다른 날을 골라 주세요.";
        }
        if (switch (v.rule()) {
            case WANT_MISSING, WANT_TIME, REQUIRED_FOOD_MISSING, REQUIRED_NO_SLOT, REQUIRED_NOT_FOUND,
                 STAY_MISMATCH, CITY_DAYS, AREA_MISSING, AVOID -> true;
            default -> false;
        }) {
            String reason = v.evidence().isEmpty() ? "" : " '" + v.evidence().getFirst() + "'";
            return "이렇게 바꾸면 필수 조건을 지킬 수 없어요." + reason + " 관련 장소나 날짜를 확인해 주세요.";
        }
        return "이렇게 바꾸면 " + v.day() + "일차에 들어갈 수 없는 곳이 생겨 바꾸지 않았어요(" + v.message() + ").";
    }

    private static String blockingKey(ItineraryRules.Violation v) {
        return v.rule() + "|" + v.day() + "|" + String.join(",", v.evidence());
    }

    private static void verifyDay(Itinerary itinerary, Integer dayNumber) {
        int days = itinerary.getStartDate() == null || itinerary.getEndDate() == null ? 0
                : (int) java.time.temporal.ChronoUnit.DAYS.between(itinerary.getStartDate(), itinerary.getEndDate()) + 1;
        if (dayNumber == null || dayNumber < 1 || dayNumber > days) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "여행 날짜 밖의 일차입니다.");
        }
    }

    private static List<ItineraryStep> daySteps(Itinerary itinerary, Integer dayNumber) {
        return itinerary.getSteps().stream()
                .filter(s -> dayNumber.equals(s.getDayNumber()))
                .sorted(Comparator.comparingInt(ItineraryStep::getStepOrder))
                .toList();
    }

    /** 편집 전 그날 첫 시작. 스텝이 없거나 시각을 모르면 null이고 그날은 다시 재지 않는다. */
    private static String dayStartOf(Itinerary itinerary, Integer dayNumber) {
        List<ItineraryStep> steps = daySteps(itinerary, dayNumber);
        return steps.isEmpty() ? null : steps.get(0).getStartTime();
    }

    /** 일정 전체 스텝 순서를 일차·그날 순서대로 다시 매긴다. {@code days}에 없는 날은 지금 순서를 쓴다. */
    private static void renumber(Itinerary itinerary, Map<Integer, List<ItineraryStep>> days) {
        List<Integer> dayNumbers = itinerary.getSteps().stream().map(ItineraryStep::getDayNumber).distinct()
                .collect(Collectors.toCollection(ArrayList::new));
        days.keySet().stream().filter(d -> !dayNumbers.contains(d)).forEach(dayNumbers::add);
        dayNumbers.sort(Comparator.naturalOrder());
        int order = 0;
        for (Integer d : dayNumbers) {
            List<ItineraryStep> steps = days.containsKey(d) ? days.get(d) : daySteps(itinerary, d);
            for (ItineraryStep s : steps) s.moveTo(d, order++);
        }
    }

    /** 잠금 밖에서 물을 시각을 계산한다. 출발 마감은 최종 경로 또는 남은 추정으로 판정한다. */
    private void retimeDay(EditRoutes routes, Integer dayNumber, String dayStart) {
        Itinerary itinerary = routes.itinerary;
        LocalDate date = itinerary.getStartDate() == null ? null
                : itinerary.getStartDate().plusDays(dayNumber - 1L);
        String arrival = routes.changedFirstArrivals.remove(dayNumber);
        if (arrival != null) dayStart = arrival;
        List<ItineraryStep> steps = daySteps(itinerary, dayNumber);
        routes.loadTimingFacts(itinerary, steps);
        // 순서 변경·앞 방문 삭제로 여유가 생겨도 점심을 아침으로 당기지 않는다.
        // 최초 편집 전의 시각만 후보로 쓰며 실제 도착·영업·예약 조건은 공통 재배치에서 다시 확인한다.
        for (ItineraryStep step : steps) {
            Long id = step.getId();
            if (routes.keepStarts.containsKey(id) || step.getStartTime() == null
                    || !step.getStartTime().equals(routes.originalStarts.get(id))) continue;
            String meal = SavedDayEdits.mealStartForMove(step, routes.timingFacts.get(placeIdOf(step)));
            if (meal != null) routes.keepStarts.put(id, meal);
        }
        if (SavedDayEdits.retimeBeforeRoute(steps, date, dayStart,
                qualityGate.reservations(itinerary), routes.timingFacts, routes.keepStarts) != SavedDayEdits.Retimed.OK) {
            throw new BusinessException(ErrorCode.INVALID_INPUT,
                    dayNumber + "일차가 자정을 넘겨요. 다른 장소를 빼거나 다른 날에 넣어 주세요.");
        }
        routes.retimedDays.add(dayNumber);
        routes.syncDepartures(dayNumber);
    }

    private BigDecimal forParty(BigDecimal perPerson, Itinerary itinerary) {
        Integer party = qualityGate.partySize(itinerary);
        return perPerson == null || party == null || party <= 1 ? perPerson
                : perPerson.multiply(BigDecimal.valueOf(party));
    }


    /** 조회가 필요하면 편집안을 롤백하고 잠금 밖에서 묻는다. 같은 버전의 일정에 검증된 편집안만 커밋한다. */
    private ItineraryResponse edit(Long itineraryId, Long userId, Integer expectedVersion,
                                   java.util.function.Consumer<EditRoutes> change) {
        // 화면이 읽은 버전은 최초 잠금에서, 이후 외부 조회 재시도는 최초 잠금에서 읽은 버전으로 비교한다.
        EditRoutes draft = new EditRoutes(itineraryId, userId, expectedVersion);
        draft.captureUndo = expectedVersion != null;
        ItineraryResponse saved = editAttempt(draft, change, Map.of(), tripRoutes.editRoutingEnabled());
        if (saved != null) return saved;

        Map<RouteKey, TransportLeg> evidence = new LinkedHashMap<>();
        if (tripRoutes.editRoutingAllowed(userId)) {
            evidence.putAll(draft.queryEvidence(draft.pending.size() > 1));
            if (!evidence.isEmpty()) {
                EditRoutes retimed = new EditRoutes(itineraryId, userId, draft.originalVersion);
                retimed.captureUndo = expectedVersion != null;
                retimed.timingFacts.putAll(draft.timingFacts);
                saved = editAttempt(retimed, change, evidence, true);
                if (saved != null) return saved;
                retimed.session = draft.session;
                evidence.putAll(retimed.queryEvidence(false));
            }
        }
        EditRoutes finalAttempt = new EditRoutes(itineraryId, userId, draft.originalVersion);
        finalAttempt.captureUndo = expectedVersion != null;
        finalAttempt.timingFacts.putAll(draft.timingFacts);
        return editAttempt(finalAttempt, change, evidence, false);
    }

    private ItineraryResponse editAttempt(EditRoutes routes, java.util.function.Consumer<EditRoutes> change,
                                          Map<RouteKey, TransportLeg> evidence, boolean queryPending) {
        return transactionTemplate.execute(transaction -> {
            change.accept(routes);
            routes.queueUnconfirmedRetry();
            if (applyEvidence(routes, evidence)) {
                applyEvidence(routes, evidence);
            }
            if (queryPending && routes.pending.stream().anyMatch(p -> !evidence.containsKey(p.key()))) {
                transaction.setRollbackOnly();
                return null;
            }
            routes.verifyDepartureConnections();
            rejectNewBlocking(routes);
            routes.itinerary.recalculateEstimatedCost();
            qualityGate.enforceBudgetAfterEdit(routes.itinerary);
            qualityGate.reflectEdit(routes.itinerary);
            advanceEditVersion(routes.itinerary);
            if (routes.snapshot != null) StepUndo.remember(entityManager, routes.itinerary, routes.snapshot, routes.editId);
            return toResponse(routes.itinerary);
        });
    }

    private boolean applyEvidence(EditRoutes routes, Map<RouteKey, TransportLeg> evidence) {
        Map<Long, TransportLeg> matching = new LinkedHashMap<>();
        for (EditRoutes.Pending p : routes.pending) {
            TransportLeg answer = evidence.get(p.key());
            if (answer != null) matching.put(p.stepId(), answer);
        }
        if (matching.isEmpty()) return false;
        Itinerary itinerary = routes.itinerary;
        int applied = routes.applyStillValid(itinerary, matching);
        routes.pending.removeIf(p -> matching.containsKey(p.stepId()));
        if (applied == 0) return false;
        for (Integer day : routes.routedDays(itinerary, matching.keySet())) {
            retimeDay(routes, day, routes.morningStarts.getOrDefault(day, dayStartOf(itinerary, day)));
        }
        routes.morningStarts.clear();
        return true;
    }

    @Transactional
    public ItineraryResponse undo(Long itineraryId, Long userId, Integer expectedVersion) {
        if (expectedVersion == null) throw StepUndo.conflict();
        EditRoutes routes = new EditRoutes(itineraryId, userId, expectedVersion);
        Long undoneEdit = StepUndo.restore(entityManager, routes.lock());
        Itinerary restored = findEditableForUpdate(itineraryId, userId);
        routes.itinerary = restored;
        routes.checkVersion();
        if (restored.getSteps().stream().anyMatch(step -> !SavedItineraryFacts.available(step.getPlace()))) {
            throw StepUndo.conflict();
        }
        rejectNewBlocking(routes);
        qualityGate.enforceBudgetAfterEdit(restored);
        recordEdit(restored, userId, ItineraryEditEvent.Type.UNDO_STEP, null, null,
                payload("revision", expectedVersion, "editId", undoneEdit));
        advanceEditVersion(restored);
        return toResponse(restored);
    }

    private void advanceEditVersion(Itinerary itinerary) {
        entityManager.flush();
        entityManager.lock(itinerary, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
    }

    /** 다른 도시에서 넘어온 날 첫 스텝의 도시 간 이동 구간. 그날 순서를 바꿔도 이동 자체는 그대로다. */
    private record TransferLeg(String mode, Integer duration, BigDecimal distance, BigDecimal cost, String route) {}

    /** 그날 첫 스텝이 도시 간 이동 구간이면 그 값, 아니면 null. */
    private static TransferLeg transferLegOf(List<ItineraryStep> daySteps) {
        return daySteps.stream()
                .min(Comparator.comparingInt(ItineraryStep::getStepOrder))
                .filter(s -> s.getTransportationMode() != null
                        && ScheduleTuning.INTERCITY_LEG_MODES.contains(s.getTransportationMode()))
                .map(s -> new TransferLeg(s.getTransportationMode(), s.getTransportationDuration(),
                        s.getTransportationDistance(), s.getTransportationCost(), s.getTransportationRoute()))
                .orElse(null);
    }

    /**
     * day 첫 스텝은 인바운드 leg가 없어 교통정보를 비운다. 생성 파이프라인과 같은 시맨틱이다.
     * 좌표가 없어 계산할 수 없는 구간도 낡은 leg가 남지 않게 비운다.
     *
     * @param transfer 편집 전 첫 스텝의 도시 간 이동 구간. 있으면 새 첫 스텝에 둔다
     */
    private void recalculateDayTransportation(EditRoutes routes, Integer dayNumber, TransferLeg transfer) {
        List<ItineraryStep> daySteps = routes.itinerary.getSteps().stream()
                .filter(s -> dayNumber.equals(s.getDayNumber()))
                .sorted(Comparator.comparingInt(ItineraryStep::getStepOrder))
                .toList();
        for (int i = 0; i < daySteps.size(); i++) {
            ItineraryStep step = daySteps.get(i);
            if (i == 0) {
                if (routes.refreshMorning(step)) continue;
                if (transfer != null) {
                    step.updateTransportation(transfer.mode(), transfer.duration(), transfer.distance(), transfer.cost(),
                            EditRoutes.arrivesAt(transfer.route(), step.getPlace()) ? transfer.route() : null);
                } else {
                    step.updateTransportation(null, null, null, null);
                }
                continue;
            }
            ItineraryStep prev = daySteps.get(i - 1);
            if (routes.unchanged(prev, step)) continue;
            if (!routes.update(prev, step)) step.updateTransportation(null, null, null, null);
        }
    }

    /**
     * 일차 경계를 넘는 구간은 재계산하지 않는다.
     */
    private void recalculateTransportation(EditRoutes routes, ItineraryStep changedStep) {
        List<ItineraryStep> sorted = byStepOrder(routes.itinerary.getSteps());
        ItineraryStep prev = sameDayNeighbor(sorted, changedStep, -1);
        ItineraryStep next = sameDayNeighbor(sorted, changedStep, 1);
        if (prev == null) routes.refreshMorning(changedStep);
        if (prev != null && !routes.update(prev, changedStep)) EditRoutes.dropRoute(changedStep);
        if (next != null && !routes.update(changedStep, next)) EditRoutes.dropRoute(next);
    }

    private record RouteKey(Long from, Long to, LocalDate date, String departTime, String mode, boolean overnight) {}

    /**
     * 편집 한 번에서 바뀐 구간. 잠금 안에서는 거리 추정을 적고 그 구간을 기억한다. 잠금 밖에서 경로를 물은 뒤 앞 장소·도착
     * 장소·떠나는 시각·적어 둔 추정이 그대로인 구간에만 결과를 적는다. 교통 데이터가 바뀌어도 고치지 않은 구간은 건드리지 않는다.
     */
    private final class EditRoutes {
        private final Map<Long, VisitFacts> timingFacts = new LinkedHashMap<>();

        private int insertion(List<ItineraryStep> day, Place place, int minutes, int number, VisitFacts facts,
                              String preferredStart) {
            LocalDate date = itinerary.getStartDate().plusDays(number - 1L);
            int index = SavedDayEdits.bestInsertIndex(day, place, minutes, preference, date, facts,
                    qualityGate.reservations(itinerary), preferredStart);
            if (index < 0) throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "이동 시간과 방문 가능한 시간을 함께 맞출 수 없어요. 다른 날짜나 장소를 골라 주세요.");
            day.forEach(s -> keepStarts.put(s.getId(), originalStarts.get(s.getId())));
            return index;
        }

        private void loadTimingFacts(Itinerary itinerary, List<ItineraryStep> steps) {
            List<Long> missing = steps.stream().map(ItineraryStep::getPlace).filter(Objects::nonNull)
                    .map(Place::getId).filter(Objects::nonNull).filter(id -> !timingFacts.containsKey(id)).distinct().toList();
            if (missing.isEmpty()) return;
            missing.forEach(id -> timingFacts.put(id, VisitFacts.NONE));
            var conditions = qualityGate.conditionsOf(itinerary);
            placeFactsReader.find(missing).forEach((id, fact) -> timingFacts.put(id,
                    conditions == null ? fact.visit() : conditions.visitFacts(id, fact.visit())));
        }

        private Itinerary itinerary;
        private String preference;
        private Long itineraryId;
        private Long userId;
        private Integer expectedVersion;
        private Integer originalVersion;
        private final Map<Integer, String> morningStarts = new LinkedHashMap<>();
        private record Morning(Long firstPlace, Long lodging, String departure) {}
        private final Map<Integer, Morning> mornings = new LinkedHashMap<>();
        private final Map<Integer, String> changedFirstArrivals = new LinkedHashMap<>();
        private final Map<Long, String> originalStarts = new LinkedHashMap<>();
        private final Map<Long, String> keepStarts = new LinkedHashMap<>();

        private final Set<Integer> retimedDays = new LinkedHashSet<>();
        private final Map<Long, Pending> unreachable = new LinkedHashMap<>();
        private record ScheduledLeg(String start, String mode, Integer duration) {
            static ScheduledLeg of(ItineraryStep step) {
                return new ScheduledLeg(step.getStartTime(), step.getTransportationMode(), step.getTransportationDuration());
            }
        }
        private final Map<Long, ScheduledLeg> scheduledLegs = new LinkedHashMap<>();
        private TripRoutes.Session session;
        private final List<Pending> pending = new ArrayList<>();
        private Long retryStepId;

        EditRoutes(Itinerary itinerary) {
            this.itinerary = itinerary;
        }

        EditRoutes(Long itineraryId, Long userId, Integer expectedVersion) {
            this.itineraryId = itineraryId;
            this.userId = userId;
            this.expectedVersion = expectedVersion;
        }

        /**
         * 잠금 밖에서 물을 구간. 장소는 잠금 안에서 후보로 옮겨 두어 트랜잭션이 끝난 뒤에도 쓴다.
         *
         * @param stepId 이 구간으로 도착하는 스텝. 결과는 이 스텝에 적는다
         */
        private record Pending(Long stepId, Long prevStepId, Long fromPlaceId, Long toPlaceId, String departTime,
                               LocalDate date, String country, PlaceCandidate from, PlaceCandidate to,
                               GeoUtils.TransportLeg estimate, String modeHint, boolean overnight) {
            RouteKey key() {
                return new RouteKey(fromPlaceId, toPlaceId, date, departTime, modeHint, overnight);
            }
        }

        /** 편집 전에 이미 있던 막는 위반. 편집이 새로 만든 위반만 거부한다. */
        private Set<String> blockingBefore = Set.of();
        private List<CriticalConnectionReview> connectionsBefore = List.of();

        private boolean captureUndo;
        private String snapshot;
        private Long editId;

        void checkVersion() {
            originalVersion = itinerary.getVersion();
            if (expectedVersion != null && !expectedVersion.equals(originalVersion)) {
                throw new BusinessException(ErrorCode.ITINERARY_VERSION_CONFLICT);
            }
        }

        Itinerary lock() {
            itinerary = findEditableForUpdate(itineraryId, userId);
            checkVersion();
            if (captureUndo) snapshot = StepUndo.capture(entityManager, itineraryId);
            preference = qualityGate.transportPreference(itinerary);
            ItineraryStep previous = null;
            for (ItineraryStep step : byStepOrder(itinerary.getSteps())) {
                originalStarts.put(step.getId(), step.getStartTime());
                if (previous != null && previous.getDayNumber().equals(step.getDayNumber())
                        && step.getStartTime() != null && previous.getEndTime() != null
                        && step.getStartTime().compareTo(SavedDayEdits.plusMinutes(previous.getEndTime(),
                        step.getTransportationDuration() == null ? 0 : step.getTransportationDuration())) > 0) {
                    keepStarts.put(step.getId(), step.getStartTime());
                }
                if (previous != null && previous.getDayNumber() + 1 == step.getDayNumber()
                        && SavedDayEdits.isLodging(previous.getPlace()) && step.getStartTime() != null) {
                    String departure = morningDeparture(previous, step);
                    mornings.put(step.getDayNumber(), new Morning(placeIdOf(step), placeIdOf(previous), departure));
                }
                previous = step;
            }
            blockingBefore = qualityGate.editBlocking(itinerary).stream().map(ItineraryService::blockingKey)
                    .collect(Collectors.toSet());
            connectionsBefore = qualityGate.criticalConnections(itinerary);
            return itinerary;
        }

        void verifyDepartureConnections() {
            for (Integer day : retimedDays) {
                List<ItineraryStep> steps = daySteps(itinerary, day);
                if (steps.isEmpty()) continue;
                ItineraryStep last = steps.getLast();
                boolean lastDay = itinerary.getStartDate() != null
                        && itinerary.getStartDate().plusDays(day - 1L).equals(itinerary.getEndDate());
                Integer deadline = lastDay ? qualityGate.departureDeadline(itinerary) : null;
                if (SavedDayEdits.lateDeparture(last, deadline, originalStarts.get(last.getId()))) {
                    throw new BusinessException(ErrorCode.INVALID_INPUT,
                            day + "일차 출발 시각에 맞출 수 없어요. 다른 장소를 빼거나 다른 날에 넣어 주세요.");
                }
                for (ItineraryStep step : steps) {
                    Pending asked = unreachable.get(step.getId());
                    TransportRoute route = TransportRoute.fromJson(step.getTransportationRoute());
                    if (asked == null || route == null || !route.unreachable()) continue;
                    throw new BusinessException(ErrorCode.INVALID_INPUT, "선택한 교통수단으로 " + asked.departTime()
                            + "에 " + asked.from().displayName() + "에서 " + asked.to().displayName()
                            + "까지 이어지는 편을 찾지 못했어요. 순서나 방문 날짜를 바꿔 주세요.");
                }
            }
        }

        /** 첫 방문이 개점을 기다렸더라도 숙소 출발은 경로를 조회한 현지 시각으로 보존한다. */
        private String morningDeparture(ItineraryStep lodging, ItineraryStep first) {
            TransportRoute route = TransportRoute.fromJson(first.getTransportationRoute());
            if (sameEnds(route, lodging.getPlace(), first.getPlace()) && route.departAt() != null
                    && itinerary.getStartDate() != null) {
                try {
                    OffsetDateTime departure = OffsetDateTime.parse(route.departAt());
                    if (departure.toLocalDate().equals(itinerary.getStartDate().plusDays(first.getDayNumber() - 1L))) {
                        return departure.toLocalTime().withSecond(0).withNano(0).toString();
                    }
                } catch (java.time.format.DateTimeParseException ignored) {
                    // 이전 저장본에 출발 시각이 불완전하면 방문 시각에서 이동분을 뺀다.
                }
            }
            return SavedDayEdits.plusMinutes(first.getStartTime(),
                    -Objects.requireNonNullElse(first.getTransportationDuration(), 0));
        }

        /** 첫 장소를 옮겨도 전날 숙소에서 아침에 출발하는 구간은 남는다. */
        boolean refreshMorning(ItineraryStep first) {
            Morning morning = mornings.get(first.getDayNumber());
            if (morning == null) return false;
            List<ItineraryStep> yesterday = daySteps(itinerary, first.getDayNumber() - 1);
            if (yesterday.isEmpty()) return false;
            ItineraryStep lodging = yesterday.getLast();
            if (!SavedDayEdits.isLodging(lodging.getPlace())) return false;
            TransportRoute route = TransportRoute.fromJson(first.getTransportationRoute());
            if (Objects.equals(placeIdOf(first), morning.firstPlace())
                    && Objects.equals(placeIdOf(lodging), morning.lodging()) && first.getTransportationDuration() != null
                    && !tripRoutes.isRouteEvidenceOutdated(route)) {
                return true;
            }
            int beforeLookup = pending.size();
            GeoUtils.TransportLeg leg = remember(lodging, lodging.getPlace(), first.getPlace(), first, morning.departure());
            if (leg == null) {
                if (pending.size() == beforeLookup) return false;
                first.updateTransportation(null, null, null, null);
                return true;
            }
            first.updateTransportation(leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost());
            changedFirstArrivals.put(first.getDayNumber(), SavedDayEdits.plusMinutes(morning.departure(), leg.durationMin()));
            return true;
        }

        /** 앞 장소·도착 장소·떠나는 시각이 저장된 경로 근거와 같은 구간. 다시 묻지 않는다. */
        boolean unchanged(ItineraryStep from, ItineraryStep to) {
            return unchanged(from, to, from.getEndTime());
        }

        private boolean unchanged(ItineraryStep from, ItineraryStep to, String departure) {
            TransportRoute r = TransportRoute.fromJson(to.getTransportationRoute());
            return sameEnds(r, from.getPlace(), to.getPlace())
                    && !tripRoutes.isRouteEvidenceOutdated(r)
                    && r.departAt() != null && r.departAt().length() >= 16
                    && itinerary.getStartDate() != null && r.departAt().startsWith(
                            itinerary.getStartDate().plusDays(to.getDayNumber() - 1L) + "T" + departure);
        }

        private static boolean sameEnds(TransportRoute r, Place from, Place to) {
            return r != null && from != null && to != null && Objects.equals(r.fromPlaceId(), from.getId())
                    && Objects.equals(r.toPlaceId(), to.getId());
        }

        /** 도시 간 구간 근거가 이 장소에 닿는 경로인지. 첫 스텝이 바뀌면 근거는 다른 장소를 가리킨다. */
        static boolean arrivesAt(String routeJson, Place place) {
            TransportRoute r = TransportRoute.fromJson(routeJson);
            return r != null && place != null && Objects.equals(r.toPlaceId(), place.getId());
        }

        /** 잴 수 없는 구간은 예전 값을 두되, 다른 장소를 가리키는 근거는 지운다. */
        static void dropRoute(ItineraryStep s) {
            s.updateTransportation(s.getTransportationMode(), s.getTransportationDuration(),
                    s.getTransportationDistance(), s.getTransportationCost(), null);
        }

        /**
         * 이 구간을 물을 수단. 앞 장소·도착 장소가 그대로일 때만 저장된 수단을 쓴다. 바뀐 구간에 이웃 구간 수단(짧은 도보 등)을
         * 쓰면 먼 구간을 걸어서 묻는다. 그 밖에는 추정 수단이다.
         */
        private static String modeHint(ItineraryStep arriving, Place from, Place to) {
            TransportRoute r = TransportRoute.fromJson(arriving.getTransportationRoute());
            return sameEnds(r, from, to) ? arriving.getTransportationMode() : null;
        }

        /**
         * 시간·비용·수단을 함께 바꿔야 화면 예산 합산(장소비+이동비)이 맞는다. 저장된 여행 조건이 없어 추정은 혼합 단가다.
         *
         * @return 좌표가 없거나 하루 안에 오갈 거리가 아니어서 잴 수 없으면 false. 저장된 값은 그대로다
         */
        boolean update(ItineraryStep from, ItineraryStep to) {
            GeoUtils.TransportLeg estimate = remember(from, from.getPlace(), to.getPlace(), to);
            if (estimate == null) return false;
            to.updateTransportation(estimate.mode(), estimate.durationMin(), estimate.distanceKm(), estimate.cost());
            return true;
        }

        /** 추정을 내거나, 공식 직통 조회가 가능한 구간을 잠금 밖에서 물을 대상으로 남긴다. */
        private GeoUtils.TransportLeg remember(ItineraryStep departing, Place from, Place to, ItineraryStep arriving) {
            return remember(departing, from, to, arriving, departing.getEndTime());
        }

        private GeoUtils.TransportLeg remember(ItineraryStep departing, Place from, Place to, ItineraryStep arriving,
                                                String departTime) {
            GeoUtils.TransportLeg estimate = SavedItineraryFacts.legBetween(from, to, preference);
            if (from == null || to == null) return null;
            LocalDate date = itinerary.getStartDate() == null ? null
                    : itinerary.getStartDate().plusDays(arriving.getDayNumber() - 1L);
            PlaceCandidate origin = SavedItineraryFacts.candidate(from);
            PlaceCandidate destination = SavedItineraryFacts.candidate(to);
            String hint = modeHint(arriving, from, to);
            if (estimate == null && !tripRoutes.canQueryOfficialRailOrBus(date, origin, destination, preference, hint)) {
                return null;
            }
            pending.add(new Pending(arriving.getId(), departing.getId(), from.getId(), to.getId(),
                    departTime, date, to.getCountry(), origin, destination, estimate, hint,
                    !departing.getDayNumber().equals(arriving.getDayNumber())));
            if (estimate == null) return null;
            return new GeoUtils.TransportLeg(estimate.mode(), estimate.durationMin(), estimate.distanceKm(),
                    PartyCosts.estimatedTotal(estimate.mode(), estimate.cost(), qualityGate.partySize(itinerary)));
        }

        /**
         * @param routed 트랜잭션 밖에서 물어 본 이 구간. 없거나 그 사이 이웃이 바뀌었으면 거리 추정이다
         */
        GeoUtils.TransportLeg preview(ItineraryStep departing, Place from, Place to, ItineraryStep arriving,
                                      TransportLeg routed) {
            GeoUtils.TransportLeg estimate = remember(departing, from, to, arriving);
            if (routed == null || !sameEnds(routed.route(), from, to)
                    || routed.unreachable() || tripRoutes.isRouteEvidenceOutdated(routed.route())) return estimate;
            TransportLeg priced = priced(routed);
            return new GeoUtils.TransportLeg(priced.mode(), priced.durationMin(), priced.distanceKm(), priced.cost());
        }

        /** 요금을 생성 때와 같은 인원으로 곱한다. 요금을 모르면 이동 비용을 비운다. */
        private TransportLeg priced(TransportLeg leg) {
            TransportRoute r = leg.route();
            if (r == null || r.fare() == null) return leg;
            TransportRoute.Fare fare = r.fare().forParty(qualityGate.partySize(itinerary),
                    PartyCosts.seatsPerVehicle(leg.mode()));
            return new TransportLeg(leg.mode(), leg.durationMin(), leg.distanceKm(), fare.totalWon(), r.withFare(fare));
        }

        /** 이어지는 두 지역 교통 구간은 앞 구간을 반영한 뒤에야 뒤 출발 시각을 안다. */
        private boolean linkedTransit(List<Pending> ordered) {
            if (ordered.size() != 2 || retryStepId != null) return false;
            Pending first = ordered.getFirst();
            Pending next = ordered.getLast();
            return first.stepId() != null && first.stepId().equals(next.prevStepId())
                    && first.date() != null && first.date().equals(next.date())
                    && ordered.stream().allMatch(p -> !p.overnight() && p.modeHint() == null
                            && p.estimate() != null && "BUS".equals(p.estimate().mode())
                            && !"TRANSIT".equals(p.to().placeRole()));
        }

        /** 잠금 밖에서 바뀐 구간을 묻고, 시간표가 없는 구간에도 조회 상태를 남긴다. */
        Map<Long, TransportLeg> routeOutsideLock(boolean reserveForRetime) {
            if (pending.isEmpty()) return Map.of();
            if (session == null) session = tripRoutes.editSession(pending.getFirst().country());
            var reservations = qualityGate.reservations(itinerary);
            List<Pending> ordered = pending.stream().sorted(Comparator.comparingInt(p -> {
                if (Objects.equals(retryStepId, p.stepId())) return 2;
                boolean timed = reservations.stream().anyMatch(r -> Objects.equals(r.date(), p.date())
                        && (r.placeId() != null ? r.placeId().equals(p.toPlaceId()) : r.name().equals(p.to().displayName())));
                return timed || "TRANSIT".equals(p.to().placeRole()) ? 0 : 1;
            })).toList();
            // 첫 회차에는 뒤 구간을 미조회로 남긴다. 시각이 유지돼도 두 번째 회차에서 반드시 묻는다.
            if (reserveForRetime && reservations.isEmpty() && linkedTransit(ordered)) {
                ordered = List.of(ordered.getFirst());
            }
            List<TripRoutes.Session.EditLeg> edits = ordered.stream()
                    .map(p -> new TripRoutes.Session.EditLeg(p.date(), p.departTime(), p.from(), p.to(), p.estimate(),
                            p.modeHint(), Objects.equals(retryStepId, p.stepId())))
                    .toList();
            List<TransportLeg> answers = session.betweenAll(edits, reserveForRetime);
            Map<Long, TransportLeg> out = new LinkedHashMap<>();
            for (int i = 0; i < ordered.size(); i++) {
                TransportLeg leg = answers.get(i);
                if (leg != null && leg.route() != null) out.put(ordered.get(i).stepId(), leg);
            }
            return out;
        }

        Map<RouteKey, TransportLeg> queryEvidence(boolean reserveForRetime) {
            Map<Long, TransportLeg> answers = routeOutsideLock(reserveForRetime);
            Map<RouteKey, TransportLeg> evidence = new LinkedHashMap<>();
            for (Pending p : pending) {
                TransportLeg leg = answers.get(p.stepId());
                if (leg != null) evidence.put(p.key(), leg);
            }
            return evidence;
        }

        /** 변경된 구간을 먼저 묻고, 영향을 받은 날의 이전 조회 실패도 편집당 한 건만 다시 묻는다. */
        void queueUnconfirmedRetry() {
            List<ItineraryStep> steps = byStepOrder(itinerary.getSteps());
            for (int i = 1; i < steps.size(); i++) {
                ItineraryStep from = steps.get(i - 1);
                ItineraryStep to = steps.get(i);
                if (!retimedDays.contains(to.getDayNumber()) || !retryable(to)
                        || pending.stream().anyMatch(p -> p.stepId().equals(to.getId()))) continue;
                String departure = from.getEndTime();
                if (!from.getDayNumber().equals(to.getDayNumber())) {
                    Morning morning = mornings.get(to.getDayNumber());
                    if (morning == null || from.getDayNumber() + 1 != to.getDayNumber()
                            || !Objects.equals(placeIdOf(from), morning.lodging())
                            || !Objects.equals(placeIdOf(to), morning.firstPlace())) continue;
                    departure = morning.departure();
                }
                if (!unchanged(from, to, departure)
                        || remember(from, from.getPlace(), to.getPlace(), to, departure) == null) continue;
                retryStepId = to.getId();
                scheduledLegs.put(to.getId(), ScheduledLeg.of(to));
                return;
            }
        }

        private static boolean retryable(ItineraryStep step) {
            TransportRoute route = TransportRoute.fromJson(step.getTransportationRoute());
            return route != null && "UNAVAILABLE".equals(route.status()) && !route.unreachable();
        }

        /** 다시 잰 시각으로 기억한 구간의 떠나는 시각을 고친다. 잠금 밖 조회는 실제로 떠나는 시각으로 묻는다. */
        void syncDepartures(Integer dayNumber) {
            List<ItineraryStep> steps = daySteps(itinerary, dayNumber);
            LocalDate date = itinerary.getStartDate() == null ? null : itinerary.getStartDate().plusDays(dayNumber - 1L);
            for (int i = 1; i < steps.size(); i++) {
                ItineraryStep to = steps.get(i);
                ItineraryStep from = steps.get(i - 1);
                if (to.getTransportationRoute() == null || unchanged(from, to)) continue;
                TransportRoute route = TransportRoute.fromJson(to.getTransportationRoute());
                if ("WALK".equals(to.getTransportationMode()) && sameEnds(route, from.getPlace(), to.getPlace())
                        && !tripRoutes.isRouteEvidenceOutdated(route)) {
                    TransportRoute shifted = TripRoutes.reuseWalkingRoute(route, date, from.getEndTime(), from.getPlace().getCountry());
                    if (shifted != null) {
                        to.updateTransportation(to.getTransportationMode(), to.getTransportationDuration(),
                                to.getTransportationDistance(), to.getTransportationCost(), shifted.toJson());
                        continue;
                    }
                }
                // 출발이 바뀐 편의 승차시각을 보여주지 않는다. 다시 묻는 동안에는 직전 소요시간만 사용한다.
                if (to.getTransportationDuration() != null && from.getPlace() != null && to.getPlace() != null) {
                    int beforeLookup = pending.size();
                    GeoUtils.TransportLeg estimate = remember(from, from.getPlace(), to.getPlace(), to);
                    if (estimate == null && pending.size() != beforeLookup) {
                        to.updateTransportation(null, null, null, null);
                        continue;
                    }
                }
                dropRoute(to);
            }
            Map<Long, String> ends = itinerary.getSteps().stream().filter(s -> s.getId() != null)
                    .collect(Collectors.toMap(ItineraryStep::getId, s -> Objects.toString(s.getEndTime(), "")));
            // 경로 시간으로 다시 잰 구간에는 거리 추정과 다른 시간·수단이 이미 저장돼 있다.
            for (ItineraryStep step : steps) {
                if (pending.stream().anyMatch(p -> Objects.equals(p.stepId(), step.getId()))) {
                    scheduledLegs.put(step.getId(), ScheduledLeg.of(step));
                }
            }
            pending.replaceAll(p -> !p.overnight() && ends.containsKey(p.prevStepId()) && !ends.get(p.prevStepId()).isEmpty()
                    ? new Pending(p.stepId(), p.prevStepId(), p.fromPlaceId(), p.toPlaceId(), ends.get(p.prevStepId()),
                    p.date(), p.country(), p.from(), p.to(), p.estimate(), p.modeHint(), false)
                    : p);
        }

        /** 경로를 받은 구간이 있는 날. 이동 시간이 바뀌어 그날 시각을 다시 잰다. */
        List<Integer> routedDays(Itinerary current, Set<Long> routedStepIds) {
            return current.getSteps().stream().filter(s -> routedStepIds.contains(s.getId()))
                    .map(ItineraryStep::getDayNumber).distinct().sorted().toList();
        }

        /** 다시 잠근 일정에서 그 사이 바뀌지 않은 구간에만 경로를 적는다. @return 적은 구간 수 */
        int applyStillValid(Itinerary current, Map<Long, TransportLeg> routed) {
            itinerary = current;
            List<ItineraryStep> sorted = byStepOrder(current.getSteps());
            int applied = 0;
            for (Pending p : pending) {
                TransportLeg leg = routed.get(p.stepId());
                ItineraryStep step = sorted.stream().filter(x -> x.getId().equals(p.stepId())).findFirst().orElse(null);
                if (leg == null || step == null) continue;
                ItineraryStep prev = sameDayNeighbor(sorted, step, -1);
                if (p.overnight() && prev == null) {
                    List<ItineraryStep> yesterday = daySteps(current, step.getDayNumber() - 1);
                    if (!yesterday.isEmpty()) prev = yesterday.getLast();
                }
                String departure = p.overnight() ? p.departTime() : prev == null ? null : prev.getEndTime();
                boolean recovering = step.getId().equals(retryStepId) && retryable(step);
                // 개점 대기로 방문 시작이 밀려도 아침 경로를 조회한 출발 시각은 그대로다.
                boolean same = prev != null && prev.getId().equals(p.prevStepId())
                        && Objects.equals(placeIdOf(prev), p.fromPlaceId()) && Objects.equals(placeIdOf(step), p.toPlaceId())
                        && Objects.equals(departure, p.departTime())
                        && current.getStartDate() != null && current.getStartDate().plusDays(step.getDayNumber() - 1L).equals(p.date())
                        && ScheduledLeg.of(step).equals(scheduledLegs.get(step.getId()))
                        && (recovering ? "FOUND".equals(leg.route().status()) && !leg.unreachable()
                                : step.getTransportationRoute() == null);
                if (!same || tripRoutes.isRouteEvidenceOutdated(leg.route())) continue;
                if (leg.unreachable()) unreachable.put(step.getId(), p);
                TransportLeg priced = priced(leg);
                step.updateTransportation(priced.mode(), priced.durationMin(), priced.distanceKm(), priced.cost(),
                        priced.route().toJson());
                if (p.overnight()) morningStarts.put(step.getDayNumber(), SavedDayEdits.plusMinutes(departure, priced.durationMin()));
                applied++;
            }
            return applied;
        }
    }

    private static List<ItineraryStep> byStepOrder(List<ItineraryStep> steps) {
        return steps.stream().sorted(Comparator.comparingInt(ItineraryStep::getStepOrder)).toList();
    }

    /** 같은 날 바로 앞({@code offset} -1)·뒤(+1) 스텝. 날이 바뀌거나 없으면 null. */
    private static ItineraryStep sameDayNeighbor(List<ItineraryStep> sorted, ItineraryStep step, int offset) {
        int idx = -1;
        for (int i = 0; i < sorted.size(); i++) {
            if (sorted.get(i).getId().equals(step.getId())) {
                idx = i;
                break;
            }
        }
        int at = idx + offset;
        if (idx < 0 || at < 0 || at >= sorted.size()) return null;
        ItineraryStep neighbor = sorted.get(at);
        return neighbor.getDayNumber().equals(step.getDayNumber()) ? neighbor : null;
    }

    /** 좌표가 없거나(0,0 포함) 비현실 구간이면 null. */
    /**
     * 숙소·공항·역은 체크인·출발 시각에 묶여 있어 슬롯 시간만 받는 재정렬로 옮기면 09:30 체크인 같은 일정이 된다.
     */
    private static void verifyAnchorsKept(List<ItineraryStep> daySteps, List<Long> orderedStepIds) {
        List<ItineraryStep> current = daySteps.stream()
                .sorted(Comparator.comparingInt(ItineraryStep::getStepOrder))
                .toList();
        for (int i = 0; i < current.size(); i++) {
            ItineraryStep step = current.get(i);
            if (SavedDayEdits.isAnchor(step.getPlace()) && !step.getId().equals(orderedStepIds.get(i))) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "숙소와 공항·역은 자리를 옮길 수 없어요.");
            }
        }
    }

    /** 행 잠금을 먼저 잡아야 동시에 들어온 두 번째 편집이 앞 편집이 지운 대안·스텝을 다시 지우려다 500이 나지 않는다. */
    private Itinerary findEditableForUpdate(Long itineraryId, Long userId) {
        itineraryRepository.findByIdForUpdate(itineraryId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ITINERARY_NOT_FOUND, "일정을 찾을 수 없습니다."));
        return findAndVerifyOwner(itineraryId, userId);
    }

    private Itinerary findAndVerifyOwner(Long itineraryId, Long userId) {
        Itinerary itinerary = itineraryRepository.findByIdWithDetails(itineraryId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ITINERARY_NOT_FOUND, "일정을 찾을 수 없습니다."));

        if (!itinerary.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ITINERARY_ACCESS_DENIED, "일정에 접근할 권한이 없습니다.");
        }
        return itinerary;
    }

    private Long recordEdit(Itinerary itinerary, Long userId, ItineraryEditEvent.Type type, Integer dayNumber,
                            Long stepId, Map<String, Object> payload) {
        var event = ItineraryEditEvent.of(itinerary.getId(), userId, type, dayNumber, stepId, payload);
        editEventRepository.save(event);
        return event.getId();
    }

    /** 키·값 쌍 → payload. 값에 null이 올 수 있어 Map.of를 쓰지 않는다. */
    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) map.put((String) keyValues[i], keyValues[i + 1]);
        return map;
    }

    private static Long placeIdOf(ItineraryStep step) {
        return step.getPlace() == null ? null : step.getPlace().getId();
    }
}
