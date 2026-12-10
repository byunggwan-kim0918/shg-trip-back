package com.shg.trip.shgtrip.domain.planning.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichmentResult;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.dto.TransportationHub;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.llm.LlmClient;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import lombok.extern.slf4j.Slf4j;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
public class EnrichCallGenerator {

    private static final int READ_ATTEMPTS = 2;
    private static final String INPUT_HEADING = "## 입력";
    private static final String TASK_HEADING = "## 작업";
    /** 동행·섬·검색쿼리까지 담은 enrich JSON은 1024 토큰이면 잘린다. */
    private static final int ENRICH_MAX_TOKENS = 2048;

    private final LlmClient llm;
    private final ObjectMapper objectMapper;
    private final Destinations destinations;
    /** 고정 지침. 템플릿에 입력 칸 구획이 없으면 null이고 전체를 user로 보낸다. */
    private final String enrichInstructions;
    private final String enrichInputTemplate;

    public EnrichCallGenerator(LlmClient llm, ObjectMapper objectMapper, Destinations destinations) {
        this.llm = llm;
        this.objectMapper = objectMapper;
        this.destinations = destinations;
        String template = loadPromptTemplateSafe("prompts/enrich-input.txt")
                .replace(EnrichDestinations.PLACEHOLDER, EnrichDestinations.promptLines(destinations));
        // 공급자 캐시는 앞부분이 글자까지 같아야 맞아, 요청마다 다른 입력 칸은 지침에서 떼어 user로 보낸다.
        int input = template.indexOf(INPUT_HEADING);
        int task = template.indexOf(TASK_HEADING);
        if (input < 0 || task < input) {
            this.enrichInstructions = null;
            this.enrichInputTemplate = template;
        } else {
            this.enrichInstructions = template.substring(0, input) + template.substring(task);
            this.enrichInputTemplate = template.substring(input, task).strip();
        }
    }

    /**
     * 비현실적 입력이면 에러 코드와 수정 제안을 반환해 파이프라인을 중단한다.
     * 일시 오류 재시도는 경로 설정을 따르고, 응답을 읽지 못하면 한 번 다시 묻는다. 그래도 안 되면
     * {@link ErrorCode#AI_SERVICE_ERROR}로 끝낸다.
     */
    public EnrichmentResult enrichInput(ItineraryGenerateRequest input) {
        LlmRequest request = LlmRequest.of(LlmTask.ENRICH_INPUT, enrichInstructions, buildEnrichPrompt(input),
                ENRICH_MAX_TOKENS);
        try {
            for (int attempt = 1; attempt <= READ_ATTEMPTS; attempt++) {
                LlmResponse response = llm.call(request);
                if (response.status() == LlmResponse.Status.TRUNCATED) {
                    log.warn("enrichInput 응답이 출력 상한({})에서 잘림", ENRICH_MAX_TOKENS);
                }
                EnrichmentResult result = readEnrichResponse(response.text(), input);
                if (result != null) return result;
            }
        } catch (Exception e) {
            log.warn("enrichInput 실패: {}", e.getMessage());
        }
        throw enrichFailed();
    }

    /** @return 읽은 결과. JSON이 없거나 읽지 못하면 null */
    @SuppressWarnings("unchecked")
    EnrichmentResult readEnrichResponse(String responseText, ItineraryGenerateRequest input) {
        try {
            // AI가 JSON 앞뒤에 설명을 붙이는 경우가 있다.
            int jsonStart = responseText.indexOf('{');
            int jsonEnd = responseText.lastIndexOf('}');
            if (jsonStart < 0 || jsonEnd <= jsonStart) {
                log.warn("enrichInput: JSON not found in response");
                return null;
            }

            String jsonStr = responseText.substring(jsonStart, jsonEnd + 1);
            Map<String, Object> parsed = objectMapper.readValue(jsonStr, Map.class);

            boolean valid = Boolean.TRUE.equals(parsed.get("valid"));

            if (!valid) {
                String errorCode = (String) parsed.get("errorCode");
                String errorMessage = (String) parsed.get("errorMessage");
                log.info("enrichInput: 비현실적 입력 거부 - code={}, message={}", errorCode, errorMessage);
                return EnrichmentResult.error(
                        errorCode != null ? errorCode : "INVALID_INPUT",
                        errorMessage != null ? errorMessage : "입력을 수정해주세요."
                );
            }

            String normalizedDestination = getStringOrDefault(parsed, "normalizedDestination", input.destination());
            String country = getStringOrDefault(parsed, "country", "");
            List<String> regions = EnrichDestinations.canonicalRegions(getListOrDefault(parsed, "regions"), destinations);
            List<String> mentioned = EnrichDestinations.mentionedDestinations(regions,
                    input.destination() + " " + (input.description() != null ? input.description() : ""), destinations,
                    input.avoidPlaceNames());
            if (!mentioned.isEmpty()) {
                log.info("요청 문장에 나온 근교 여행지 추가: {}", mentioned);
                regions = java.util.stream.Stream.concat(regions.stream(), mentioned.stream()).toList();
            }
            List<String> searchTags = getListOrDefault(parsed, "searchTags");
            String budgetRange = getStringOrDefault(parsed, "budgetRange", "MEDIUM");
            String seasonContext = getStringOrDefault(parsed, "seasonContext", "");
            String enrichedContext = getStringOrDefault(parsed, "enrichedContext", "");

            Map<String, List<String>> regionAllocation = null;
            Object regionAllocObj = parsed.get("regionAllocation");
            if (regionAllocObj instanceof Map) {
                regionAllocation = EnrichDestinations.canonicalAllocation((Map<?, ?>) regionAllocObj, destinations);
                regionAllocation = EnrichDestinations.withAllocated(regionAllocation, mentioned, destinations);
            }

            TransportationHub transportationHub = null;
            Object hubObj = parsed.get("transportationHub");
            if (hubObj instanceof Map) {
                Map<String, Object> hubMap = (Map<String, Object>) hubObj;
                transportationHub = new TransportationHub(
                        (String) hubMap.get("arrivalHub"),
                        (String) hubMap.get("departureHub"),
                        (String) hubMap.get("hubType")
                );
            }

            Map<String, String> categorySearchQueries = null;
            Object queriesObj = parsed.get("categorySearchQueries");
            if (queriesObj instanceof Map) {
                categorySearchQueries = (Map<String, String>) queriesObj;
            }

            VectorEnrichedInput.CompanionType companionType = VectorEnrichedInput.companionOf(input.companion());
            if (companionType == null) {
                companionType = VectorEnrichedInput.CompanionType.parse(parsed.get("companionType"));
            }
            Integer partySize = input.partySize();
            if (partySize == null && parsed.get("partySize") instanceof Number n && n.intValue() > 0) {
                partySize = n.intValue();
            }
            List<String> ferryOnlyAreas = getListOrDefault(parsed, "ferryOnlyAreas");

            VectorEnrichedInput vectorEnrichedInput = new VectorEnrichedInput(
                    input.destination(),
                    input.themes(),
                    input.categories(),
                    input.pace() != null ? input.pace() : "normal",
                    input.transportPref() != null ? input.transportPref() : "any",
                    input.budget(),
                    input.startDate(),
                    input.endDate(),
                    input.description(),
                    input.selectedPlaceIds(),
                    normalizedDestination,
                    country,
                    regions,
                    searchTags,
                    regionAllocation,
                    budgetRange,
                    seasonContext,
                    enrichedContext,
                    transportationHub,
                    categorySearchQueries,
                    companionType,
                    partySize,
                    ferryOnlyAreas
            );

            log.info("enrichInput 성공: destination='{}' → normalized='{}', country='{}', regions={}, "
                            + "companion={}, partySize={}, ferryOnlyAreas={}",
                    input.destination(), normalizedDestination, country, regions,
                    companionType, partySize, ferryOnlyAreas);
            return EnrichmentResult.success(vectorEnrichedInput);

        } catch (Exception e) {
            log.warn("enrichInput JSON 파싱 실패: {}", e.getMessage());
            return null;
        }
    }

    /** 나라·지역 없이는 여행지 장소를 찾을 수 없어 보강 실패는 생성 실패다. */
    private static BusinessException enrichFailed() {
        return new BusinessException(ErrorCode.AI_SERVICE_ERROR, "여행 조건을 읽지 못했습니다. 잠시 후 다시 시도해 주세요.");
    }

    private String buildEnrichPrompt(ItineraryGenerateRequest input) {
        // 예산은 선택 입력이라 null이면 "%,.0f"가 "null"을 찍어 프롬프트에 "예산: null"이 들어간다.
        String formattedBudget = input.budget() != null
                ? String.format("%,.0f원", input.budget())
                : "선택 없음";
        String prompt = enrichInputTemplate
                .replace("{destination}", input.destination())
                .replace("{themes}", String.join(", ", input.themes()))
                .replace("{categories}", String.join(", ", input.categories()))
                .replace("{budget}", formattedBudget)
                .replace("{startDate}", input.startDate().toString())
                .replace("{endDate}", input.endDate().toString())
                .replace("{pace}", input.pace() != null ? input.pace() : "normal")
                .replace("{transportPref}", input.transportPref() != null ? input.transportPref() : "any")
                .replace("{description}", input.description() != null ? input.description() : "없음");
        var companion = VectorEnrichedInput.companionOf(input.companion());
        if (companion != null) prompt += "\n- 확정 동행: " + companion;
        if (input.partySize() != null) prompt += "\n- 확정 인원: " + input.partySize();
        return prompt;
    }

    /**
     * 파일이 없으면 인라인 기본 프롬프트를 반환한다.
     */
    private String loadPromptTemplateSafe(String path) {
        try {
            ClassPathResource resource = new ClassPathResource(path);
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("프롬프트 템플릿 파일 미발견, 인라인 프롬프트 사용: {}", path);
            return getInlineEnrichPrompt();
        }
    }

    private String getInlineEnrichPrompt() {
        return """
                당신은 여행 입력 분석 전문가입니다. 사용자 입력을 정규화하고 검증합니다.

                ## 입력
                - 여행지: {destination}
                - 테마: {themes}
                - 카테고리: {categories}
                - 예산: {budget}
                - 기간: {startDate} ~ {endDate}
                - 페이스: {pace}
                - 이동수단 선호: {transportPref} (walk=도보/버스 우선, car=자동차 우선, any=상관없음)
                - 설명: {description}

                ## 작업
                1. 여행지 정규화:
                   - normalizedDestination: 오타/약어/외래어만 교정. 하위 구역은 그대로 유지. ("해운대" → "해운대", "홍대" → "홍대")
                   - country: ISO 3166-1 alpha-2 코드 (KR, JP, US 등)
                   - regions: DB 매칭용 영어 상위 도시명. 하위 구역은 상위 도시로 매핑. (해운대 → Busan, 홍대 → Seoul, 신주쿠 → Tokyo)
                2. 현실성 검증 (명백히 비현실적일 때만 valid=false, 애매하면 통과):
                   - 예산/기간 조합 (1일 최소 비용 기준) → UNREALISTIC_BUDGET
                   - 테마 상충 여부 → CONFLICTING_THEMES
                   - 실존하지 않는 여행지(오타 교정으로도 특정 불가) → INVALID_DESTINATION
                   - 여행 범위 대비 기간이 명백히 비현실적 → INVALID_DATE_RANGE
                   - errorMessage는 "문제 요약 + 권장 조치(구체 수치)" 형식
                3. 검색 힌트 생성:
                   - searchTags: 벡터 검색용 태그 5~10개. 하위 구역 입력 시 해당 구역명과 주변 명소 키워드를 앞쪽에 배치.
                   - budgetRange: LOW(<50만/일), MEDIUM(50~150만/일), HIGH(150~300만/일), LUXURY(300만+/일)
                   - seasonContext: 해당 월 시즌 정보
                4. 지역 배분 (5일+ 여행 또는 서로 먼 여러 도시 여행, 문장의 도시별 일수를 따름):
                   - regionAllocation: {"1-2": ["시부야","하라주쿠"], "3-4": ["아사쿠사","우에노"]}

                ## 응답 (반드시 JSON만 출력하세요)
                {
                  "valid": true/false,
                  "errorCode": "UNREALISTIC_BUDGET" | "CONFLICTING_THEMES" | "INVALID_DESTINATION" | "INVALID_DATE_RANGE" | null,
                  "errorMessage": "문제 요약 + 권장 조치(구체 수치)" | null,
                  "normalizedDestination": "해운대",
                  "country": "KR",
                  "regions": ["Busan"],
                  "searchTags": ["해운대 해수욕장", "마린시티", "동백섬", "해운대 맛집", "센텀시티"],
                  "budgetRange": "MEDIUM",
                  "seasonContext": "7월 여름 성수기",
                  "regionAllocation": null
                }
                """;
    }

    private String getStringOrDefault(Map<String, Object> map, String key, String defaultValue) {
        Object value = map.get(key);
        return value instanceof String s ? s : defaultValue;
    }

    @SuppressWarnings("unchecked")
    private List<String> getListOrDefault(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof List<?> list) {
            return list.stream()
                    .map(Object::toString)
                    .collect(Collectors.toList());
        }
        return List.of();
    }
}
