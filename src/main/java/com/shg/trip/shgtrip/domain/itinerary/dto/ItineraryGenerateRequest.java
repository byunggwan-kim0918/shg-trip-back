package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shg.trip.shgtrip.global.validation.ValidDateRange;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;

@ValidDateRange(maxDays = 10)
public record ItineraryGenerateRequest(

        @NotNull(message = "모드를 선택해주세요.")
        PlanningMode mode,

        @NotBlank(message = "여행지를 입력해주세요.")
        @Size(max = 50, message = "여행지는 50자 이내로 입력해주세요.")
        String destination,

        @NotEmpty(message = "테마를 1개 이상 선택해주세요.")
        @Size(max = 10, message = "테마는 최대 10개까지 선택할 수 있습니다.")
        List<@NotNull(message = "테마 값이 비어 있습니다.")
             @Pattern(regexp = WizardOptionIds.THEME_PATTERN, message = "지원하지 않는 테마입니다.") String> themes,

        @NotEmpty(message = "카테고리를 1개 이상 선택해주세요.")
        @Size(max = 10, message = "카테고리는 최대 10개까지 선택할 수 있습니다.")
        List<@NotNull(message = "카테고리 값이 비어 있습니다.")
             @Pattern(regexp = WizardOptionIds.CATEGORY_PATTERN, message = "지원하지 않는 카테고리입니다.") String> categories,

        @Pattern(regexp = WizardOptionIds.PACE_PATTERN, message = "지원하지 않는 일정 밀도입니다.")
        String pace,  // null이면 normal

        @Pattern(regexp = WizardOptionIds.TRANSPORT_PATTERN, message = "지원하지 않는 이동 수단입니다.")
        String transportPref,  // null이면 any

        @Positive(message = "예산은 0보다 큰 값이어야 합니다.")
        @DecimalMax(value = "100000000", message = "예산은 최대 1억원까지 입력할 수 있습니다.")
        BigDecimal budget,

        @NotNull(message = "시작일을 입력해주세요.")
        @FutureOrPresent(message = "시작일은 오늘 이후여야 합니다.")
        LocalDate startDate,

        @NotNull(message = "종료일을 입력해주세요.")
        @Future(message = "종료일은 미래 날짜여야 합니다.")
        LocalDate endDate,

        @Size(max = 500, message = "추가 요청은 500자 이내로 입력해주세요.")
        String description,

        List<Long> selectedPlaceIds,  // Manual Mode 전용, nullable

        // Manual Mode 자유입력 장소명은 DB 이름 매칭으로만 실장소화하고, 없는 이름은 "찾지 못함"으로 안내한다.
        @Size(max = 5, message = "직접 입력 장소는 최대 5개까지 가능합니다.")
        List<@Size(max = 100, message = "장소명은 100자 이내여야 합니다.") String> customPlaceNames,

        // 사용자가 고르면 문장에서 추론한 값보다 우선한다
        @Pattern(regexp = "solo|couple|friends|family|parents", message = "지원하지 않는 동행입니다.")
        String companion,

        @Min(value = 1, message = "인원은 1명 이상이어야 합니다.")
        @Max(value = 20, message = "인원은 20명 이하로 입력해주세요.")
        Integer partySize,

        @Pattern(regexp = "([01]\\d|2[0-3]):[0-5]\\d", message = "도착 시각 형식이 올바르지 않습니다.")
        String arrivalTime,

        @Pattern(regexp = "([01]\\d|2[0-3]):[0-5]\\d", message = "출발 시각 형식이 올바르지 않습니다.")
        String departureTime,

        // 이름으로 장소를 맞추지 못한 꼭 가고 싶은 곳. 맞춘 장소는 selectedPlaceIds로 온다
        @Size(max = 10, message = "꼭 하고 싶은 경험은 최대 10개까지 가능합니다.")
        List<@NotNull(message = "경험 값이 비어 있습니다.") @Valid RequiredExperience> requiredExperiences,

        // selectedPlaceIds에도 있는 장소는 빼지 않는다
        @Size(max = 10, message = "피할 장소는 최대 10개까지 가능합니다.")
        List<@NotNull(message = "피할 장소 값이 비어 있습니다.") Long> avoidPlaceIds,

        // 못 먹는 음식·피할 활동. selectedPlaceIds에 있는 장소는 해당해도 빼지 않는다
        @Size(max = 20, message = "피할 조건은 최대 20개까지 가능합니다.")
        List<@NotNull(message = "피할 조건 값이 비어 있습니다.") PlaceRestriction> restrictions,

        // 피하고 싶다는 장소 이름. 요청 문장에 넣으면 이름 언급을 원하는 곳으로 읽는 단계가 있어 따로 받는다
        @Size(max = 10, message = "피할 장소는 최대 10개까지 가능합니다.")
        List<@NotBlank(message = "피할 장소 이름이 비어 있습니다.")
             @Size(max = 50, message = "피할 장소 이름은 50자 이내여야 합니다.") String> avoidPlaceNames,

        // 대화에서 넣지 못한다는 안내를 듣고도 그대로 두기로 한 꼭 갈 곳·바람. 일정에 없어도 동의 없이 뺀 것으로 보지 않는다
        @Size(max = 10, message = "그대로 둘 요청은 최대 10개까지 가능합니다.")
        List<@NotBlank(message = "그대로 둘 요청이 비어 있습니다.")
             @Size(max = 100, message = "그대로 둘 요청은 100자 이내여야 합니다.") String> acceptedUnmet,

        // 대화에서 말한 방문 지역·숙박 순서·지역별 이동 방법. 없으면 null
        @Valid
        TripLayout layout,

        @Size(max = 10, message = "시간이 정해진 방문은 최대 10개까지 입력할 수 있습니다.")
        List<@NotNull @Valid VisitReservation> reservations,
        BudgetPolicy budgetPolicy,
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        SavedTripRevision revision,
        @Valid Endpoints endpoints,
        @JsonIgnore SavedConsultation consultation
) {
    public record Endpoints(@Size(max = 60) String arrival, @Size(max = 60) String departure) {}

    public enum BudgetPolicy { TARGET, CAP }

    @AssertTrue(message = "상한으로 정할 예산 금액을 입력해주세요.")
    @JsonIgnore
    public boolean isBudgetPolicyValid() {
        return budgetPolicy != BudgetPolicy.CAP || budget != null;
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime,
                                    List<RequiredExperience> requiredExperiences, List<Long> avoidPlaceIds,
                                    List<PlaceRestriction> restrictions, List<String> avoidPlaceNames,
                                    List<String> acceptedUnmet, TripLayout layout, List<VisitReservation> reservations,
                                    BudgetPolicy budgetPolicy) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime,
                requiredExperiences, avoidPlaceIds, restrictions, avoidPlaceNames, acceptedUnmet, layout, reservations, budgetPolicy, null, null, null);
    }

    public ItineraryGenerateRequest fromConsultation(SavedTripRevision source, SavedConsultation conditions) {
        var omitted = new LinkedHashSet<Long>();
        if (avoidPlaceIds != null) omitted.addAll(avoidPlaceIds);
        if (source != null) omitted.addAll(source.excluded().keySet());
        var selected = new LinkedHashSet<Long>();
        if (selectedPlaceIds != null) selected.addAll(selectedPlaceIds);
        if (source != null) source.visits().stream().filter(SavedTripRevision.Visit::keep)
                .map(SavedTripRevision.Visit::placeId).forEach(selected::add);
        selected.removeAll(omitted);
        return new ItineraryGenerateRequest(mode, destination, themes, categories, pace, transportPref, budget,
                startDate, endDate, description, source == null ? selectedPlaceIds : List.copyOf(selected), customPlaceNames, companion, partySize,
                arrivalTime, departureTime, requiredExperiences, source == null ? avoidPlaceIds : List.copyOf(omitted), restrictions, avoidPlaceNames,
                acceptedUnmet, layout, reservations, budgetPolicy, source, endpoints, conditions);
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime,
                                    List<RequiredExperience> requiredExperiences, List<Long> avoidPlaceIds,
                                    List<PlaceRestriction> restrictions, List<String> avoidPlaceNames,
                                    List<String> acceptedUnmet, TripLayout layout, List<VisitReservation> reservations) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime,
                requiredExperiences, avoidPlaceIds, restrictions, avoidPlaceNames, acceptedUnmet, layout, reservations, null);
    }

    @AssertTrue(message = "예약 날짜는 여행 기간 안에 있어야 합니다.")
    @JsonIgnore
    public boolean isReservationDatesValid() {
        return reservations == null || startDate == null || endDate == null || reservations.stream()
                .allMatch(r -> r != null && r.date() != null
                        && !r.date().isBefore(startDate) && !r.date().isAfter(endDate));
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime,
                                    List<RequiredExperience> requiredExperiences, List<Long> avoidPlaceIds,
                                    List<PlaceRestriction> restrictions, List<String> avoidPlaceNames,
                                    List<String> acceptedUnmet, TripLayout layout) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime,
                requiredExperiences, avoidPlaceIds, restrictions, avoidPlaceNames, acceptedUnmet, layout, null);
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime,
                                    List<RequiredExperience> requiredExperiences, List<Long> avoidPlaceIds,
                                    List<PlaceRestriction> restrictions, List<String> avoidPlaceNames,
                                    List<String> acceptedUnmet) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime,
                requiredExperiences, avoidPlaceIds, restrictions, avoidPlaceNames, acceptedUnmet, null);
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime,
                                    List<RequiredExperience> requiredExperiences, List<Long> avoidPlaceIds,
                                    List<PlaceRestriction> restrictions, List<String> avoidPlaceNames) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime,
                requiredExperiences, avoidPlaceIds, restrictions, avoidPlaceNames, null);
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime,
                                    List<RequiredExperience> requiredExperiences, List<Long> avoidPlaceIds,
                                    List<PlaceRestriction> restrictions) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime,
                requiredExperiences, avoidPlaceIds, restrictions, null);
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, null, null, null, null);
    }

    public ItineraryGenerateRequest(PlanningMode mode, String destination, List<String> themes, List<String> categories,
                                    String pace, String transportPref, BigDecimal budget, LocalDate startDate,
                                    LocalDate endDate, String description, List<Long> selectedPlaceIds,
                                    List<String> customPlaceNames, String companion, Integer partySize,
                                    String arrivalTime, String departureTime) {
        this(mode, destination, themes, categories, pace, transportPref, budget, startDate, endDate, description,
                selectedPlaceIds, customPlaceNames, companion, partySize, arrivalTime, departureTime, null, null, null);
    }

    /**
     * @param text        사용자가 말한 그대로("광안리 야경"). 안내 문구에 쓴다
     * @param areaKeyword 후보 이름에서 찾을 지역·장소 낱말("광안리"). 후보 이름이 이것을 담아야 맞춘다
     * @param timing      morning·evening, 없으면 null
     */
    public record RequiredExperience(
            @NotBlank(message = "경험 내용을 입력해주세요.")
            @Size(max = 100, message = "경험은 100자 이내여야 합니다.")
            String text,

            @NotBlank(message = "경험의 지역 키워드가 비어 있습니다.")
            @Size(max = 50, message = "지역 키워드는 50자 이내여야 합니다.")
            String areaKeyword,

            @Pattern(regexp = "morning|evening", message = "지원하지 않는 시간대입니다.")
            String timing,

            boolean exactPlace
    ) {
        public RequiredExperience(String text, String areaKeyword, String timing) {
            this(text, areaKeyword, timing, false);
        }
    }

    public enum PlanningMode {
        AUTO, MANUAL
    }

    /**
     * MANUAL 모드는 선택 장소(ID)나 자유입력 장소명이 하나는 있어야 한다.
     * 최적화 경로는 따로 검증하지 않아 빈 선택이 AUTO처럼 동작하므로 SSE 진입 전 400으로 막는다.
     */
    @AssertTrue(message = "MANUAL 모드에서는 장소를 1개 이상 선택하거나 직접 입력해야 합니다.")
    public boolean isManualSelectionPresent() {
        if (mode != PlanningMode.MANUAL) return true;
        boolean hasIds = selectedPlaceIds != null && !selectedPlaceIds.isEmpty();
        // 공백-only 자유입력은 생성 도중 SSE error가 아니라 여기서 동기 400으로 걸러낸다
        boolean hasCustom = customPlaceNames != null
                && customPlaceNames.stream().anyMatch(s -> s != null && !s.isBlank());
        return hasIds || hasCustom;
    }
}
