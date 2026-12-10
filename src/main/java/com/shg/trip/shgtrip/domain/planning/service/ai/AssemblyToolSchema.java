package com.shg.trip.shgtrip.domain.planning.service.ai;

import com.shg.trip.shgtrip.global.llm.LlmSchema;

import java.util.List;
import java.util.Map;

/**
 * day·순서·시간·교통·대안은 백엔드가 이미 확정했으므로 이 스키마에는 구조 필드가 없다.
 */
public final class AssemblyToolSchema {

    private AssemblyToolSchema() {}

    public static LlmSchema buildAssemblyTool() {
        Map<String, Object> stepSchema = Map.ofEntries(
                Map.entry("type", "object"),
                Map.entry("additionalProperties", false),
                Map.entry("properties", Map.ofEntries(
                        Map.entry("stepOrder", Map.of("type", "integer",
                                "description", "확정된 stepOrder (입력에 주어진 값과 정확히 일치해야 함)")),
                        Map.entry("placeId", Map.of("type", "integer",
                                "description", "같은 입력 행의 placeId")),
                        Map.entry("story", Map.of("type", "string",
                                "description", "같은 행의 장소 소개 후보에서 그대로 복사한 문장 하나. 근거가 없으면 빈 문자열"))
                )),
                Map.entry("required", List.of("stepOrder", "placeId", "story"))
        );

        Map<String, Object> properties = new java.util.LinkedHashMap<>();
        properties.put("title", Map.of(
                "type", "string",
                "description", "일정 목록에서 이 여행을 알아볼 이름. 12~30자, 명사로 끝남. "
                        + "여행지 + 이 여행만의 특징. '~하는 여행' 같은 설명문과 부제 금지. "
                        + "일수는 여행 기간과 같게. 예: '제주 오름과 흑돼지'"));
        properties.put("tags", Map.of(
                "type", "array",
                "items", Map.of("type", "string"),
                "description", "여행 테마 태그"));
        properties.put("steps", Map.of(
                "type", "array",
                "items", stepSchema,
                "description", "stepOrder별 story 텍스트 목록"));
        return LlmSchema.tool("assemble_itinerary", "확정된 일정 위에 concept을 반영한 story 텍스트만 생성 (구조 변경 불가)",
                Map.of("type", "object", "properties", properties, "required", List.of("title", "tags", "steps")));
    }
}
