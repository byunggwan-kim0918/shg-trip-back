package com.shg.trip.shgtrip.domain.itinerary.controller;

import com.shg.trip.shgtrip.domain.itinerary.dto.*;
import com.shg.trip.shgtrip.domain.itinerary.service.ItineraryService;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.response.ApiResponse;
import com.shg.trip.shgtrip.global.response.PageResponse;
import com.shg.trip.shgtrip.global.security.UserPrincipal;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/itineraries")
@RequiredArgsConstructor
public class ItineraryController {

    private final ItineraryService itineraryService;

    @GetMapping("/{id}")
    public ApiResponse<ItineraryResponse> getItinerary(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.getItinerary(id, principal.id()));
    }

    @GetMapping
    public ApiResponse<PageResponse<ItinerarySummaryResponse>> getMyItineraries(
            @AuthenticationPrincipal UserPrincipal principal,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        verifyPrincipal(principal);
        return ApiResponse.success(PageResponse.from(itineraryService.getMyItineraries(principal.id(), pageable)));
    }

    @PutMapping("/{id}")
    public ApiResponse<ItineraryResponse> updateItinerary(
            @PathVariable Long id,
            @Valid @RequestBody ItineraryUpdateRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.updateItinerary(id, principal.id(), request));
    }

    @PostMapping("/{id}/finalize")
    public ApiResponse<ItineraryResponse> finalizeItinerary(
            @RequestParam(required = false) Integer expectedVersion,
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.finalizeItinerary(id, principal.id(), expectedVersion));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteItinerary(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        itineraryService.deleteItinerary(id, principal.id());
    }

    @PatchMapping("/{id}/steps/{stepId}/select-alternative")
    public ApiResponse<ItineraryResponse> selectAlternative(
            @PathVariable Long id,
            @PathVariable Long stepId,
            @RequestBody AlternativeSelectionRequest request,
            @RequestParam(required = false) Integer expectedVersion,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.selectAlternative(id, stepId, request.alternativeId(), principal.id(), expectedVersion));
    }

    @GetMapping("/{id}/steps/{stepId}/alternatives/{alternativeId}/preview")
    public ApiResponse<AlternativePreviewResponse> previewAlternative(
            @PathVariable Long id,
            @PathVariable Long stepId,
            @PathVariable Long alternativeId,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.previewAlternative(id, stepId, alternativeId, principal.id()));
    }

    @PatchMapping("/{id}/steps/reorder")
    public ApiResponse<ItineraryResponse> reorderSteps(
            @PathVariable Long id,
            @Valid @RequestBody StepReorderRequest request,
            @RequestParam(required = false) Integer expectedVersion,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(
                itineraryService.reorderSteps(id, principal.id(), request.dayNumber(), request.orderedStepIds(), expectedVersion));
    }

    @PostMapping("/{id}/steps")
    public ApiResponse<ItineraryResponse> addStep(
            @PathVariable Long id,
            @Valid @RequestBody StepAddRequest request,
            @RequestParam(required = false) Integer expectedVersion,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.addStep(id, principal.id(), request.dayNumber(), request.placeId(), expectedVersion));
    }

    @PatchMapping("/{id}/steps/{stepId}/move")
    public ApiResponse<ItineraryResponse> moveStep(
            @PathVariable Long id,
            @PathVariable Long stepId,
            @Valid @RequestBody StepMoveRequest request,
            @RequestParam(required = false) Integer expectedVersion,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.moveStep(id, principal.id(), stepId, request.toDay(), expectedVersion));
    }

    @DeleteMapping("/{id}/steps/{stepId}")
    public ApiResponse<ItineraryResponse> deleteStep(
            @PathVariable Long id,
            @PathVariable Long stepId,
            @RequestParam(required = false) Integer expectedVersion,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.deleteStep(id, principal.id(), stepId, expectedVersion));
    }

    @PostMapping("/{id}/undo")
    public ApiResponse<ItineraryResponse> undo(@PathVariable Long id, @RequestParam Integer expectedVersion,
                                              @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.undo(id, principal.id(), expectedVersion));
    }

    @PostMapping("/{id}/share")
    public ApiResponse<ShareLinkResponse> generateShareLink(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal principal) {
        verifyPrincipal(principal);
        return ApiResponse.success(itineraryService.generateShareLink(id, principal.id()));
    }

    private void verifyPrincipal(UserPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "인증 정보가 없습니다.");
        }
    }
}
