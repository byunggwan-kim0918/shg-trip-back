package com.shg.trip.shgtrip.global.llm;

import java.util.Arrays;
import java.util.Locale;

public enum LlmProvider {
    OPENAI("openai"), ANTHROPIC("anthropic");

    /** 설정에 쓰는 이름. */
    public final String key;

    LlmProvider(String key) {
        this.key = key;
    }

    public static LlmProvider of(String key) {
        String k = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        return Arrays.stream(values()).filter(p -> p.key.equals(k)).findFirst()
                .orElseThrow(() -> new IllegalStateException("알 수 없는 LLM 공급자: " + key));
    }
}
