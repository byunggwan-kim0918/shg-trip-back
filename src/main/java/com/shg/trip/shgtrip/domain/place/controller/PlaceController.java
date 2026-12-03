package com.shg.trip.shgtrip.domain.place.controller;

import com.shg.trip.shgtrip.domain.place.dto.PlaceResponse;
import com.shg.trip.shgtrip.domain.place.service.PlaceService;
import com.shg.trip.shgtrip.global.response.ApiResponse;
import com.shg.trip.shgtrip.global.response.PageResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.*;

import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;

import java.util.List;

@RestController
@RequestMapping("/api/places")
@RequiredArgsConstructor
public class PlaceController {

    /** 키워드 근처 검색 반경·결과 상한. 일정 하루 동선 둘레만 찾고 큰 결과를 한 번에 내지 않는다. */
    private static final double MAX_KEYWORD_RADIUS_KM = 30;
    private static final int MAX_KEYWORD_RESULTS = 20;
    private static final int MAX_KEYWORD_LENGTH = 50;

    private final PlaceService placeService;

    @GetMapping("/{id}")
    public ApiResponse<PlaceResponse> getPlace(@PathVariable Long id) {
        return ApiResponse.success(placeService.getPlace(id));
    }

    @GetMapping("/search")
    public ApiResponse<PageResponse<PlaceResponse>> searchPlaces(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) Double lat,
            @RequestParam(required = false) Double lng,
            @RequestParam(defaultValue = "5.0") double radius,
            @PageableDefault(size = 20, sort = "rating", direction = Sort.Direction.DESC) Pageable pageable
    ) {
        if (lat != null && lng != null && keyword != null && !keyword.isBlank()) {
            if (!validPoint(lat, lng) || !Double.isFinite(radius) || radius <= 0
                    || keyword.length() > MAX_KEYWORD_LENGTH) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "검색 조건이 올바르지 않습니다.");
            }
            List<PlaceResponse> near = placeService.searchKeywordNear(keyword, lat, lng,
                    Math.min(radius, MAX_KEYWORD_RADIUS_KM), Math.min(pageable.getPageSize(), MAX_KEYWORD_RESULTS));
            return ApiResponse.success(PageResponse.from(new org.springframework.data.domain.PageImpl<>(near)));
        }
        if (lat != null && lng != null) {
            return ApiResponse.success(PageResponse.from(placeService.searchNearby(lat, lng, radius, pageable)));
        }
        if (keyword != null && !keyword.isBlank()) {
            if (category != null && !category.isBlank()) {
                return ApiResponse.success(PageResponse.from(placeService.searchPlaces(keyword, category, pageable)));
            }
            return ApiResponse.success(PageResponse.from(placeService.searchPlaces(keyword, pageable)));
        }
        return ApiResponse.success(PageResponse.from(Page.empty(pageable)));
    }

    private static boolean validPoint(double lat, double lng) {
        return Double.isFinite(lat) && Double.isFinite(lng) && Math.abs(lat) <= 90 && Math.abs(lng) <= 180;
    }
}
