package com.shg.trip.shgtrip.global.llm.openai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JSON Schema를 OpenAI strict 구조화 출력 형식으로 바꾼다. strict는 모든 속성을 required에 두고 additionalProperties를 false로
 * 요구해, 생략할 수 있던 속성은 null을 받는 타입으로 바꾼다. 원래 스키마는 고치지 않고 새 맵을 만든다.
 */
public final class StrictJsonSchema {

    /** strict가 받지 않는 키워드. 값 검사는 호출부가 다시 한다. */
    private static final Set<String> UNSUPPORTED = Set.of("minLength", "maxLength", "allOf", "not", "if", "then",
            "else", "dependentRequired", "dependentSchemas", "patternProperties");

    private StrictJsonSchema() {
    }

    public static Map<String, Object> of(Map<String, Object> schema) {
        return convert(schema);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> convert(Map<String, Object> schema) {
        Map<String, Object> out = new LinkedHashMap<>();
        schema.forEach((k, v) -> {
            if (!UNSUPPORTED.contains(k)) out.put(k, v);
        });
        if (out.get("properties") instanceof Map<?, ?> props) {
            Set<Object> required = out.get("required") instanceof List<?> r ? Set.copyOf(r) : Set.of();
            Map<String, Object> converted = new LinkedHashMap<>();
            ((Map<String, Object>) props).forEach((name, prop) -> {
                Map<String, Object> p = convert((Map<String, Object>) prop);
                converted.put(name, required.contains(name) ? p : nullable(p));
            });
            out.put("properties", converted);
            out.put("required", List.copyOf(converted.keySet()));
            out.put("additionalProperties", false);
        }
        if (out.get("items") instanceof Map<?, ?> items) out.put("items", convert((Map<String, Object>) items));
        if (out.get("anyOf") instanceof List<?> anyOf) {
            out.put("anyOf", anyOf.stream().map(s -> (Object) convert((Map<String, Object>) s)).toList());
        }
        return out;
    }

    private static Map<String, Object> nullable(Map<String, Object> schema) {
        Map<String, Object> out = new LinkedHashMap<>(schema);
        if (out.get("anyOf") instanceof List<?> anyOf) {
            boolean hasNull = anyOf.stream().anyMatch(s -> s instanceof Map<?, ?> m && "null".equals(m.get("type")));
            if (!hasNull) {
                List<Object> withNull = new ArrayList<>(anyOf);
                withNull.add(Map.of("type", "null"));
                out.put("anyOf", withNull);
            }
            return out;
        }
        Object type = out.get("type");
        if (type instanceof String t && !"null".equals(t)) {
            out.put("type", List.of(t, "null"));
        } else if (type instanceof List<?> types && !types.contains("null")) {
            List<Object> withNull = new ArrayList<>(types);
            withNull.add("null");
            out.put("type", withNull);
        }
        // 불변 목록은 contains(null)에서 예외를 던진다.
        if (out.get("enum") instanceof List<?> values && values.stream().noneMatch(java.util.Objects::isNull)) {
            List<Object> withNull = new ArrayList<>(values);
            withNull.add(null);
            out.put("enum", withNull);
        }
        return out;
    }
}
