package com.shg.trip.shgtrip.domain.planning.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichmentResult;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.llm.LlmClient;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmFixtures;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EnrichCallGeneratorTest {

    @Mock private LlmClient llm;

    private EnrichCallGenerator service;

    @BeforeEach
    void setUp() {
        service = new EnrichCallGenerator(llm, new ObjectMapper(),
                com.shg.trip.shgtrip.domain.place.destination.Destinations.fromClasspath());
    }

    private ItineraryGenerateRequest createRequest() {
        return new ItineraryGenerateRequest(
                ItineraryGenerateRequest.PlanningMode.AUTO,
                "도쿄",
                List.of("맛집", "관광"),
                List.of("음식", "관광"),
                "normal",
                "any",
                BigDecimal.valueOf(1000000),
                LocalDate.of(2026, 8, 1),
                LocalDate.of(2026, 8, 3),
                "도쿄 여행",
                null,
        null  // customPlaceNames
        );
    }

    // ── parseEnrichResponse 직접 테스트 (핵심 비즈니스 로직) ──

    @Test
    @DisplayName("유효한 JSON 응답을 성공적으로 파싱한다")
    void parseEnrichResponse_validJson_returnsSuccess() {
        String responseJson = """
                {
                  "valid": true,
                  "normalizedDestination": "도쿄",
                  "country": "일본",
                  "regions": ["시부야", "하라주쿠", "아사쿠사"],
                  "searchTags": ["맛집", "쇼핑", "라멘"],
                  "budgetRange": "MEDIUM",
                  "seasonContext": "8월 여름, 축제 시즌",
                  "regionAllocation": null,
                  "enrichedContext": "도쿄는 일본의 수도로..."
                }
                """;

        EnrichmentResult result = service.readEnrichResponse(responseJson, createRequest());

        assertThat(result.valid()).isTrue();
        assertThat(result.enrichedInput()).isNotNull();
        assertThat(result.enrichedInput().normalizedDestination()).isEqualTo("도쿄");
        assertThat(result.enrichedInput().country()).isEqualTo("일본");
        assertThat(result.enrichedInput().regions()).containsExactly("시부야", "하라주쿠", "아사쿠사");
        assertThat(result.enrichedInput().searchTags()).containsExactly("맛집", "쇼핑", "라멘");
        assertThat(result.enrichedInput().budgetRange()).isEqualTo("MEDIUM");
        assertThat(result.enrichedInput().seasonContext()).isEqualTo("8월 여름, 축제 시즌");
        assertThat(result.enrichedInput().enrichedContext()).isEqualTo("도쿄는 일본의 수도로...");
        assertThat(result.errorCode()).isNull();
        assertThat(result.errorMessage()).isNull();
    }

    @Test
    @DisplayName("확정 동행과 인원을 다시 추론하지 않고, 실제 필요한 지역·검색어는 보강한다")
    void enrichUsesExplicitCompanionAndPartySize() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var request = mapper.readValue("""
                {"mode":"AUTO","destination":"오사카","themes":["관광"],"categories":["cafe"],
                 "startDate":"2027-02-17","endDate":"2027-02-18","companion":"family","partySize":3,
                 "description":"난바에서 조용한 카페에 가고 싶어요."}
                """, ItineraryGenerateRequest.class);
        var response = """
                {"valid":true,"normalizedDestination":"오사카","country":"JP","regions":["Osaka"],
                 "companionType":"SOLO","partySize":1,"categorySearchQueries":{"cafe":"난바 조용한 카페"}}
                """;
        given(llm.call(any())).willReturn(LlmFixtures.text(response));
        var result = service.enrichInput(request).enrichedInput();

        assertThat(result.companionType()).isEqualTo(
                com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput.CompanionType.FAMILY);
        assertThat(result.partySize()).isEqualTo(3);
        assertThat(result.regions()).containsExactly("Osaka");
        assertThat(result.categorySearchQueries()).containsEntry("cafe", "난바 조용한 카페");
        var call = ArgumentCaptor.forClass(LlmRequest.class);
        verify(llm).call(call.capture());
        assertThat(call.getValue().system()).doesNotContain("enrichedContext");
        assertThat(call.getValue().user()).contains("확정 동행: FAMILY", "확정 인원: 3", "난바에서 조용한 카페");
    }

    @Test
    @DisplayName("비현실적 예산 시 에러 코드와 수정 제안을 반환한다")
    void parseEnrichResponse_unrealisticBudget_returnsError() {
        String responseJson = """
                {
                  "valid": false,
                  "errorCode": "UNREALISTIC_BUDGET",
                  "errorMessage": "10,000원으로 22박은 현실적이지 않습니다. 최소 예산 1일 50,000원 이상을 권장합니다."
                }
                """;

        EnrichmentResult result = service.readEnrichResponse(responseJson, createRequest());

        assertThat(result.valid()).isFalse();
        assertThat(result.enrichedInput()).isNull();
        assertThat(result.errorCode()).isEqualTo("UNREALISTIC_BUDGET");
        assertThat(result.errorMessage()).contains("현실적이지 않습니다");
    }

    @Test
    @DisplayName("테마 상충 시 CONFLICTING_THEMES 에러를 반환한다")
    void parseEnrichResponse_conflictingThemes_returnsError() {
        String responseJson = """
                {
                  "valid": false,
                  "errorCode": "CONFLICTING_THEMES",
                  "errorMessage": "'조용한 곳'과 '시끌벅적'은 서로 상충됩니다. 하나를 선택해주세요."
                }
                """;

        EnrichmentResult result = service.readEnrichResponse(responseJson, createRequest());

        assertThat(result.valid()).isFalse();
        assertThat(result.errorCode()).isEqualTo("CONFLICTING_THEMES");
        assertThat(result.errorMessage()).contains("상충");
    }

    @Test
    @DisplayName("5일 이상 여행 시 regionAllocation을 파싱한다")
    void parseEnrichResponse_longTrip_parsesRegionAllocation() {
        String responseJson = """
                {
                  "valid": true,
                  "normalizedDestination": "도쿄",
                  "country": "일본",
                  "regions": ["시부야", "하라주쿠", "아사쿠사", "우에노"],
                  "searchTags": ["맛집", "관광", "쇼핑"],
                  "budgetRange": "HIGH",
                  "seasonContext": "8월 여름 축제",
                  "regionAllocation": {"1-2": ["시부야", "하라주쿠"], "3-4": ["아사쿠사", "우에노"]},
                  "enrichedContext": "도쿄 5일 여행 컨텍스트"
                }
                """;

        EnrichmentResult result = service.readEnrichResponse(responseJson, createRequest());

        assertThat(result.valid()).isTrue();
        assertThat(result.enrichedInput().regionAllocation()).isNotNull();
        assertThat(result.enrichedInput().regionAllocation()).containsKey("1-2");
        assertThat(result.enrichedInput().regionAllocation().get("1-2"))
                .containsExactly("시부야", "하라주쿠");
        assertThat(result.enrichedInput().regionAllocation()).containsKey("3-4");
        assertThat(result.enrichedInput().regionAllocation().get("3-4"))
                .containsExactly("아사쿠사", "우에노");
    }

    @Test
    @DisplayName("해외 regions는 여행지 표준명으로 바꾸고, 일차별 배분은 하위 구역을 남기며 문자열 값도 받는다")
    void parseEnrichResponse_canonicalizesOverseasRegions() {
        String responseJson = """
                {
                  "valid": true,
                  "normalizedDestination": "호찌민",
                  "country": "VN",
                  "regions": ["Saigon", "호찌민", "Cu Chi"],
                  "searchTags": ["관광"],
                  "regionAllocation": {"1-2": ["호찌민", "District 1"], "3": "cu chi"}
                }
                """;

        EnrichmentResult result = service.readEnrichResponse(responseJson, createRequest());

        assertThat(result.valid()).isTrue();
        assertThat(result.enrichedInput().regions()).containsExactly("Ho Chi Minh City", "Cu Chi");
        assertThat(result.enrichedInput().regionAllocation().get("1-2")).containsExactly("Ho Chi Minh City", "District 1");
        assertThat(result.enrichedInput().regionAllocation().get("3")).containsExactly("Cu Chi");
    }

    @Test
    @DisplayName("JSON이 텍스트에 둘러싸여 있어도 파싱한다")
    void parseEnrichResponse_jsonWrappedInText_parses() {
        String wrappedResponse = "다음은 분석 결과입니다:\n" + """
                {
                  "valid": true,
                  "normalizedDestination": "오사카",
                  "country": "일본",
                  "regions": ["도톤보리"],
                  "searchTags": ["맛집"],
                  "budgetRange": "LOW",
                  "seasonContext": "봄",
                  "enrichedContext": "오사카 맛집 여행"
                }
                """ + "\n위 결과를 참고하세요.";

        EnrichmentResult result = service.readEnrichResponse(wrappedResponse, createRequest());

        assertThat(result.valid()).isTrue();
        assertThat(result.enrichedInput().normalizedDestination()).isEqualTo("오사카");
    }

    @Test
    @DisplayName("JSON이 없는 응답은 읽지 못한 것으로 본다")
    void readEnrichResponse_noJson_isUnreadable() {
        assertThat(service.readEnrichResponse("이것은 JSON이 아닙니다 자연어 텍스트입니다", createRequest())).isNull();
    }

    @Test
    @DisplayName("원본 입력 필드가 결과에 보존된다")
    void parseEnrichResponse_preservesOriginalInputFields() {
        String responseJson = """
                {
                  "valid": true,
                  "normalizedDestination": "도쿄",
                  "country": "일본",
                  "regions": ["시부야"],
                  "searchTags": ["관광"],
                  "budgetRange": "MEDIUM",
                  "seasonContext": "여름",
                  "enrichedContext": "컨텍스트"
                }
                """;

        ItineraryGenerateRequest request = createRequest();
        EnrichmentResult result = service.readEnrichResponse(responseJson, request);

        assertThat(result.enrichedInput().destination()).isEqualTo("도쿄");
        assertThat(result.enrichedInput().themes()).isEqualTo(List.of("맛집", "관광"));
        assertThat(result.enrichedInput().categories()).isEqualTo(List.of("음식", "관광"));
        assertThat(result.enrichedInput().pace()).isEqualTo("normal");
        assertThat(result.enrichedInput().budget()).isEqualByComparingTo(BigDecimal.valueOf(1000000));
        assertThat(result.enrichedInput().startDate()).isEqualTo(LocalDate.of(2026, 8, 1));
        assertThat(result.enrichedInput().endDate()).isEqualTo(LocalDate.of(2026, 8, 3));
    }

    @Test
    @DisplayName("API가 계속 실패하면 AI 오류로 끝낸다")
    void enrichInput_apiFailure_fails() {
        given(llm.call(any(LlmRequest.class)))
                .willThrow(new LlmException(LlmException.Kind.TRANSIENT, "API 연결 실패", null, null));

        assertThatThrownBy(() -> service.enrichInput(createRequest()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ErrorCode.AI_SERVICE_ERROR);
        verify(llm, times(1)).call(any(LlmRequest.class));
    }

    @Test
    @DisplayName("고정 지침은 요청마다 같고 입력 칸만 user로 보낸다")
    void enrichInput_separatesFixedInstructions() {
        given(llm.call(any(LlmRequest.class))).willReturn(
                LlmFixtures.text("{\"valid\":true,\"normalizedDestination\":\"도쿄\",\"country\":\"JP\"}"));

        service.enrichInput(createRequest());

        ArgumentCaptor<LlmRequest> sent = ArgumentCaptor.forClass(LlmRequest.class);
        verify(llm).call(sent.capture());
        LlmRequest request = sent.getValue();
        assertThat(request.user()).startsWith("## 입력").contains("- 여행지: 도쿄").contains("- 설명: 도쿄 여행")
                .doesNotContain("## 작업");
        assertThat(request.system()).contains("## 작업").doesNotContain("## 입력").doesNotContain("{destination}")
                .doesNotContain("- 설명: 도쿄 여행");
    }

    @Test
    @DisplayName("읽지 못한 응답은 한 번 더 묻고, 그래도 못 읽으면 AI 오류로 끝낸다")
    void enrichInput_unreadableAsksOnceMore() {
        given(llm.call(any(LlmRequest.class))).willReturn(LlmFixtures.text("JSON 아님"),
                LlmFixtures.text("{\"valid\":true,\"normalizedDestination\":\"도쿄\",\"country\":\"일본\"}"));

        EnrichmentResult result = service.enrichInput(createRequest());

        assertThat(result.valid()).isTrue();
        ArgumentCaptor<LlmRequest> sent = ArgumentCaptor.forClass(LlmRequest.class);
        verify(llm, times(2)).call(sent.capture());
        assertThat(sent.getValue().task()).isEqualTo(LlmTask.ENRICH_INPUT);
        assertThat(sent.getValue().user()).contains("도쿄");

        given(llm.call(any(LlmRequest.class))).willReturn(LlmFixtures.text("JSON 아님"));
        assertThatThrownBy(() -> service.enrichInput(createRequest())).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("errorCode가 null일 때 기본값 INVALID_INPUT을 사용한다")
    void parseEnrichResponse_nullErrorCode_usesDefault() {
        String responseJson = """
                {
                  "valid": false,
                  "errorCode": null,
                  "errorMessage": null
                }
                """;

        EnrichmentResult result = service.readEnrichResponse(responseJson, createRequest());

        assertThat(result.valid()).isFalse();
        assertThat(result.errorCode()).isEqualTo("INVALID_INPUT");
        assertThat(result.errorMessage()).isEqualTo("입력을 수정해주세요.");
    }
}
