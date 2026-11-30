package com.shg.trip.shgtrip.global.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    // Auth
    INVALID_PROVIDER("AUTH_001", "지원하지 않는 소셜 로그인입니다.", HttpStatus.BAD_REQUEST),
    OAUTH_AUTHENTICATION_FAILED("AUTH_002", "소셜 인증에 실패했습니다.", HttpStatus.UNAUTHORIZED),
    INVALID_TOKEN("AUTH_003", "유효하지 않은 토큰입니다.", HttpStatus.UNAUTHORIZED),
    EXPIRED_TOKEN("AUTH_004", "만료된 토큰입니다.", HttpStatus.UNAUTHORIZED),
    REFRESH_TOKEN_NOT_FOUND("AUTH_005", "리프레시 토큰을 찾을 수 없습니다.", HttpStatus.UNAUTHORIZED),
    EMAIL_NOT_PROVIDED("AUTH_006", "이메일 정보를 제공받지 못했습니다.", HttpStatus.UNAUTHORIZED),
    REFRESH_TOKEN_REUSE_DETECTED("AUTH_007", "비정상적인 토큰 사용이 감지되어 전체 세션이 종료되었습니다.", HttpStatus.UNAUTHORIZED),
    GUEST_ISSUE_LIMITED("AUTH_008", "같은 네트워크에서 새 방문이 너무 많아요. 잠시 후 다시 시도하거나 로그인해 주세요.",
            HttpStatus.TOO_MANY_REQUESTS),
    MEMBER_ONLY("AUTH_009", "로그인하면 쓸 수 있는 기능이에요.", HttpStatus.FORBIDDEN),

    // User
    USER_NOT_FOUND("USER_001", "사용자를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    DUPLICATE_NICKNAME("USER_002", "이미 사용 중인 닉네임입니다.", HttpStatus.CONFLICT),
    USER_WITHDRAWN("USER_003", "탈퇴한 계정입니다.", HttpStatus.UNAUTHORIZED),
    REAUTH_MISMATCH("USER_004", "탈퇴하려는 계정과 다른 계정으로 로그인했습니다.", HttpStatus.FORBIDDEN),
    // 401이면 BFF가 세션 만료로 보고 refresh 후 같은 code로 재시도한다.
    REAUTH_FAILED("USER_005", "본인 확인에 실패했습니다. 다시 시도해주세요.", HttpStatus.BAD_REQUEST),
    WITHDRAWAL_RATE_LIMITED("USER_006", "탈퇴 요청이 너무 잦습니다. 잠시 후 다시 시도해주세요.", HttpStatus.TOO_MANY_REQUESTS),

    // Itinerary
    ITINERARY_NOT_FOUND("ITINERARY_001", "일정을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    ITINERARY_ACCESS_DENIED("ITINERARY_002", "일정에 접근할 권한이 없습니다.", HttpStatus.FORBIDDEN),
    ITINERARY_VERSION_CONFLICT("ITINERARY_003", "일정이 다른 곳에서 수정되었습니다. 다시 시도해주세요.", HttpStatus.CONFLICT),
    ITINERARY_FINALIZED("ITINERARY_004", "확정된 일정은 장소를 바꿀 수 없어요.", HttpStatus.CONFLICT),
    ITINERARY_EMPTY("ITINERARY_005", "장소가 없는 일정은 확정할 수 없어요.", HttpStatus.BAD_REQUEST),

    // Place
    PLACE_NOT_FOUND("PLACE_001", "장소를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    PLACE_REGION_MISMATCH("PLACE_002", "선택한 장소가 여행지와 다른 지역입니다.", HttpStatus.BAD_REQUEST),

    // AI
    AI_SERVICE_ERROR("AI_001", "일정을 만들지 못했습니다. 잠시 후 다시 시도해주세요.", HttpStatus.SERVICE_UNAVAILABLE),
    AI_SERVICE_TIMEOUT("AI_002", "일정 생성이 지연되고 있습니다. 잠시 후 다시 시도해주세요.", HttpStatus.GATEWAY_TIMEOUT),

    // Planning
    GENERATION_ALREADY_IN_PROGRESS("PLANNING_001", "이미 일정 생성이 진행 중입니다.", HttpStatus.CONFLICT),
    GENERATION_CANCELLED("PLANNING_002", "일정 생성이 취소되었습니다.", HttpStatus.BAD_REQUEST),
    GENERATION_BLOCKED("PLANNING_003", "입력 검증에 반복 실패해 일시적으로 생성이 제한됩니다.", HttpStatus.TOO_MANY_REQUESTS),
    GENERATION_QUOTA_EXCEEDED("PLANNING_004", "비회원 무료 생성 횟수를 모두 사용했어요. 로그인하면 계속 만들 수 있어요.",
            HttpStatus.TOO_MANY_REQUESTS),
    INSUFFICIENT_PLACE_DATA("PLANNING_005", "이 여행지는 아직 장소 정보가 부족해요. 다른 여행지로 시도해 주세요.", HttpStatus.UNPROCESSABLE_ENTITY),
    GENERATION_JOB_NOT_FOUND("PLANNING_006", "생성 작업을 찾을 수 없어요. 만료됐거나 이미 끝난 작업이에요.", HttpStatus.NOT_FOUND),
    TRIP_CHAT_RATE_LIMITED("PLANNING_008", "답변을 너무 자주 보냈어요. 잠시 후 다시 보내주세요.", HttpStatus.TOO_MANY_REQUESTS),
    TRIP_CHAT_CONFLICT("PLANNING_009", "다른 화면에서 대화가 바뀌었어요. 최신 내용으로 다시 불러올게요.", HttpStatus.CONFLICT),
    TRIP_CHAT_UNAVAILABLE("PLANNING_010", "답변을 정리하지 못했어요. 잠시 후 다시 보내주세요.", HttpStatus.SERVICE_UNAVAILABLE),
    QUALITY_GATE_FAILED("PLANNING_011",
            "이번에는 조건에 맞는 일정을 완성하지 못해 저장하지 않았어요. 다시 만들어 주세요. 생성 횟수는 차감되지 않았어요.",
            HttpStatus.UNPROCESSABLE_ENTITY),
    GENERATION_UNBILLED_LIMIT("PLANNING_012", "기준에 못 미친 생성이 반복돼 잠시 생성을 멈췄어요.",
            HttpStatus.TOO_MANY_REQUESTS),
    TRIP_CHAT_NOT_UNDERSTOOD("PLANNING_013", "무슨 뜻인지 잘 모르겠어요. 여행 이야기로 다시 말해주세요.",
            HttpStatus.UNPROCESSABLE_ENTITY),
    TRIP_CHAT_INAPPROPRIATE("PLANNING_014", "이런 표현이 이어지면 대화 이용이 제한될 수 있어요.",
            HttpStatus.UNPROCESSABLE_ENTITY),
    TRIP_CHAT_LOCKED("PLANNING_015", "부적절한 표현이 반복돼 24시간 동안 대화 입력이 제한됐어요.", HttpStatus.TOO_MANY_REQUESTS),
    GENERATION_TOO_FREQUENT("PLANNING_016", "일정 생성은 잠시 간격을 두고 다시 요청해 주세요.", HttpStatus.TOO_MANY_REQUESTS),
    GENERATION_SERVER_BUSY("PLANNING_017", "지금 일정을 만드는 요청이 많아요. 잠시 후 다시 시도해 주세요.",
            HttpStatus.TOO_MANY_REQUESTS),
    GENERATION_DAILY_LIMIT("PLANNING_018", "오늘 만들 수 있는 일정 수를 모두 사용했어요. 내일 다시 만들 수 있어요.",
            HttpStatus.TOO_MANY_REQUESTS),

    // External
    EXTERNAL_API_ERROR("EXTERNAL_001", "외부 API 오류가 발생했습니다.", HttpStatus.BAD_GATEWAY),

    // Validation
    VALIDATION_FAILED("VALIDATION_001", "입력 데이터 검증에 실패했습니다.", HttpStatus.UNPROCESSABLE_ENTITY),

    // Common
    RESOURCE_NOT_FOUND("COMMON_002", "요청한 리소스를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    INVALID_INPUT("COMMON_001", "잘못된 입력입니다.", HttpStatus.BAD_REQUEST),
    METHOD_NOT_ALLOWED("COMMON_003", "지원하지 않는 요청 방식입니다.", HttpStatus.METHOD_NOT_ALLOWED),
    UNSUPPORTED_MEDIA_TYPE("COMMON_004", "지원하지 않는 요청 형식입니다.", HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    RATE_LIMITED("COMMON_005", "요청이 너무 많아요. 잠시 후 다시 시도해 주세요.", HttpStatus.TOO_MANY_REQUESTS),
    INTERNAL_SERVER_ERROR("COMMON_999", "서버 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR);

    private final String code;
    private final String message;
    private final HttpStatus httpStatus;

    /** 예외 상세에 모델 응답·외부 API 원인이 담기는 코드라 사용자에게는 기본 문구만 보낸다. */
    public boolean hidesDetail() {
        return this == AI_SERVICE_ERROR || this == AI_SERVICE_TIMEOUT
                || this == EXTERNAL_API_ERROR || this == INTERNAL_SERVER_ERROR;
    }
}
