package com.shg.trip.shgtrip.domain.planning.controller;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.planning.dto.GenerateJobResponse;
import com.shg.trip.shgtrip.domain.planning.dto.GenerationQuotaResponse;
import com.shg.trip.shgtrip.domain.planning.service.GenerationPolicyService;
import com.shg.trip.shgtrip.domain.planning.service.GenerationRequester;
import com.shg.trip.shgtrip.domain.planning.service.GenerationStream;
import com.shg.trip.shgtrip.domain.planning.service.TravelPlannerService;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.response.ApiResponse;
import com.shg.trip.shgtrip.global.security.UserPrincipal;
import com.shg.trip.shgtrip.global.util.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/itineraries")
@RequiredArgsConstructor
public class PlanningController {

    private final TravelPlannerService travelPlannerService;
    private final GenerationPolicyService generationPolicyService;
    private final ActiveUserGuard activeUserGuard;

    public record GenerationIntent(String requestKey) {}

    @PostMapping("/generation-intents")
    public ApiResponse<GenerationIntent> newIntent(@Valid @RequestBody ItineraryGenerateRequest request,
                                                   @AuthenticationPrincipal UserPrincipal principal,
                                                   HttpServletRequest httpRequest, HttpServletResponse response) {
        if (principal == null) throw new BusinessException(ErrorCode.INVALID_TOKEN);
        activeUserGuard.requireActive(principal.id());
        response.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(new GenerationIntent(travelPlannerService.newIntent(request,
                GenerationRequester.of(principal, ClientIp.resolve(httpRequest)))));
    }

    @PostMapping("/generate")
    public ApiResponse<GenerateJobResponse> generateItinerary(
            @Valid @RequestBody ItineraryGenerateRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest httpRequest) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "인증 정보가 없습니다.");
        }
        activeUserGuard.requireActive(principal.id());
        return ApiResponse.success(travelPlannerService.startGeneration(request,
                GenerationRequester.of(principal, ClientIp.resolve(httpRequest)), idempotencyKey));
    }

    @GetMapping(value = "/generate/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamGeneration(
            @PathVariable String jobId,
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletResponse response) {

        response.setBufferSize(0);
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Expires", "0");
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("Transfer-Encoding", "chunked");
        response.setContentType("text/event-stream;charset=UTF-8");

        if (principal == null) {
            ErrorCode code = ErrorCode.INVALID_TOKEN;
            return GenerationStream.rejected(code.getCode(), code.getMessage());
        }
        return travelPlannerService.openStream(jobId, principal.id());
    }

    @GetMapping("/generation-quota")
    public ApiResponse<GenerationQuotaResponse> getGenerationQuota(
            @AuthenticationPrincipal UserPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "인증 정보가 없습니다.");
        }
        return ApiResponse.success(generationPolicyService.getStatus(principal.id(), principal.guest()));
    }

    @GetMapping("/generate/{jobId}/result")
    public ApiResponse<Long> getGenerationResult(
            @PathVariable String jobId,
            @AuthenticationPrincipal UserPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN, "인증 정보가 없습니다.");
        }
        return ApiResponse.success(travelPlannerService.getResult(jobId, principal.id()));
    }
}
