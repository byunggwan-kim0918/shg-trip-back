package com.shg.trip.shgtrip.global.llm;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** application.yml의 llm.routing을 환경변수 기본값 그대로, 또는 일부 값을 바꿔 읽는다. */
public final class LlmRoutingFixtures {

    private LlmRoutingFixtures() {
    }

    public static LlmRoutingProperties applicationYml() {
        return applicationYml(Map.of());
    }

    /** @param overrides 환경변수처럼 덮어쓸 값(예: LLM_ENABLED_PROVIDERS) */
    public static LlmRoutingProperties applicationYml(Map<String, Object> overrides) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        try {
            List<PropertySource<?>> yml = new YamlPropertySourceLoader()
                    .load("application.yml", new ClassPathResource("application.yml"));
            yml.forEach(env.getPropertySources()::addLast);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        env.getPropertySources().addFirst(new MapPropertySource("overrides", new HashMap<>(overrides)));
        return Binder.get(env).bind("llm.routing", LlmRoutingProperties.class)
                .orElseThrow(() -> new IllegalStateException("llm.routing 없음"));
    }

    public static LlmRoutes routes() {
        return new LlmRoutes(applicationYml());
    }
}
