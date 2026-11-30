package com.shg.trip.shgtrip.domain.planning.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class LlmReplayGuardTest {

    private static ApplicationContextRunner withProfiles(String... profiles) {
        return new ApplicationContextRunner()
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles(profiles))
                .withUserConfiguration(LlmReplay.ForbiddenInProduction.class);
    }

    @Test
    @DisplayName("llm-replay를 운영·배치 프로필과 함께 켜면 기동하지 않는다")
    void refusesProductionProfiles() {
        withProfiles("prod", "llm-replay").run(ctx -> assertThat(ctx).hasFailed());
        withProfiles("batch", "llm-replay").run(ctx -> assertThat(ctx).hasFailed());
        withProfiles("local", "llm-replay").run(ctx -> assertThat(ctx).hasNotFailed());
        withProfiles("prod").run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
