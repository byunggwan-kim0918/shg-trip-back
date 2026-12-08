package com.shg.trip.shgtrip.global.llm.openai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StrictJsonSchemaTest {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "relation", Map.of("type", "string", "enum", List.of("SAME", "DIFFERENT")),
                    "note", Map.of("type", "string", "maxLength", 40),
                    "venue", Map.of("type", "string", "enum", List.of("MEAL", "CAFE")),
                    "tags", Map.of("type", "array", "items", Map.of(
                            "type", "object",
                            "properties", Map.of("name", Map.of("type", "string"), "weight", Map.of("type", "number")),
                            "required", List.of("name")))),
            "required", List.of("relation", "tags"));

    @Test
    @DisplayName("모든 속성을 required에 두고 additionalProperties를 막는다. 생략할 수 있던 속성은 null을 받는다")
    @SuppressWarnings("unchecked")
    void optionalPropertiesBecomeNullable() {
        Map<String, Object> strict = StrictJsonSchema.of(SCHEMA);
        Map<String, Map<String, Object>> props = (Map<String, Map<String, Object>>) strict.get("properties");

        assertThat((List<Object>) strict.get("required")).containsExactlyInAnyOrder("relation", "note", "venue", "tags");
        assertThat(strict.get("additionalProperties")).isEqualTo(false);
        assertThat(props.get("relation").get("type")).isEqualTo("string");
        assertThat((List<Object>) props.get("relation").get("enum")).containsExactly("SAME", "DIFFERENT");
        assertThat(props.get("note").get("type")).isEqualTo(List.of("string", "null"));
        assertThat((List<Object>) props.get("venue").get("enum")).containsExactly("MEAL", "CAFE", null);
    }

    @Test
    @DisplayName("배열 항목의 객체도 같은 규칙으로 바꾸고 strict가 받지 않는 키워드는 뺀다")
    @SuppressWarnings("unchecked")
    void nestedItemsConvertedAndUnsupportedDropped() {
        Map<String, Object> strict = StrictJsonSchema.of(SCHEMA);
        Map<String, Map<String, Object>> props = (Map<String, Map<String, Object>>) strict.get("properties");
        Map<String, Object> item = (Map<String, Object>) props.get("tags").get("items");

        assertThat(props.get("note")).doesNotContainKey("maxLength");
        assertThat((List<Object>) item.get("required")).containsExactlyInAnyOrder("name", "weight");
        assertThat(item.get("additionalProperties")).isEqualTo(false);
        assertThat(((Map<String, Map<String, Object>>) item.get("properties")).get("weight").get("type"))
                .isEqualTo(List.of("number", "null"));
    }

    @Test
    @DisplayName("anyOf 속성은 null 갈래를 한 번만 더하고, 이미 null을 받는 타입은 그대로 둔다")
    @SuppressWarnings("unchecked")
    void anyOfAndExistingNull() {
        Map<String, Object> enumWithNull = new HashMap<>();
        enumWithNull.put("type", List.of("string", "null"));
        enumWithNull.put("enum", Arrays.asList("A", null));
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(
                "x", Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "integer"))),
                "y", Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "null"))),
                "z", enumWithNull));

        Map<String, Map<String, Object>> props =
                (Map<String, Map<String, Object>>) StrictJsonSchema.of(schema).get("properties");

        assertThat((List<Object>) props.get("x").get("anyOf")).hasSize(3);
        assertThat((List<Object>) props.get("y").get("anyOf")).hasSize(2);
        assertThat(props.get("z").get("type")).isEqualTo(List.of("string", "null"));
        assertThat((List<Object>) props.get("z").get("enum")).containsExactly("A", null);
    }

    @Test
    @DisplayName("원래 스키마는 바꾸지 않는다")
    void doesNotMutateInput() {
        Map<String, Object> before = Map.copyOf(SCHEMA);

        StrictJsonSchema.of(SCHEMA);

        assertThat(SCHEMA).isEqualTo(before);
    }
}
