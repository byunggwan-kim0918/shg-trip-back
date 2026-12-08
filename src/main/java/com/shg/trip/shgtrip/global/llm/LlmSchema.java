package com.shg.trip.shgtrip.global.llm;

import java.util.Map;

/**
 * 구조화 응답의 JSON Schema. 공급자 형식으로 바꾸는 일은 어댑터가 한다.
 *
 * @param name   이름. 영문·숫자·_ 만 쓴다
 * @param schema 루트가 object인 JSON Schema. required에 없는 속성은 생략할 수 있다는 뜻이다
 * @param tool   프롬프트가 이 이름의 도구를 부르라고 지시한다. 어댑터는 도구 하나를 부르는 형태로 보낸다
 */
public record LlmSchema(String name, String description, Map<String, Object> schema, boolean tool) {

    public static LlmSchema tool(String name, String description, Map<String, Object> schema) {
        return new LlmSchema(name, description, schema, true);
    }

    public static LlmSchema format(String name, Map<String, Object> schema) {
        return new LlmSchema(name, null, schema, false);
    }
}
