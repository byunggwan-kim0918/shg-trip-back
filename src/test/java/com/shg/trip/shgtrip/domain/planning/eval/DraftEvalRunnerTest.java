package com.shg.trip.shgtrip.domain.planning.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DraftEvalRunnerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void expectedVisitUsesOnlyAuthoredIdentityAndScope() throws Exception {
        var node = mapper.readTree("""
                {"text":"meal","food":"Zev93","day":2,"time":"18:45","placeIds":[12],
                 "satisfy":["추천 지점"],"foodAliases":["대체 메뉴"],"localNames":["추천 별칭"]}
                """);
        var expected = DraftEvalRunner.expectedWant(node);
        assertThat(expected.placeIds()).containsExactly(12L);
        assertThat(expected.intent().origin()).isEqualTo(TripConditions.Intent.Origin.EXPECTATION);
        assertThat(expected.intent().scope().days()).containsExactly(2);
        assertThat(expected.intent().scope().includesTime(1125)).isTrue();
        assertThat(expected.intent().scope().includesTime(1124)).isFalse();
        assertThat(expected.satisfy()).isEmpty();
        assertThat(expected.foodAliases()).isEmpty();
        assertThat(expected.localNames()).isEmpty();
        var bad = mapper.readTree("""
                {"text":"meal","placeIds":[-1]}
                """);
        assertThatThrownBy(() -> DraftEvalRunner.expectedWant(bad)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void singletonAndArrayRequireTheSameEvidence() throws Exception {
        var request = mapper.createObjectNode();
        for (String required : java.util.List.of("{}", "{\"placeIds\":42}", "[{\"placeIds\":42}]", "false")) {
            var expect = mapper.readTree("{\"required\":" + required + "}");
            assertThatThrownBy(() -> DraftEvalRunner.conditionsOf(expect, request))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("missing expected requirement");
        }
        for (String expect : java.util.List.of("{}", "{\"required\":null}", "{\"required\":[]}")) {
            assertThat(DraftEvalRunner.conditionsOf(mapper.readTree(expect), request).wants()).isEmpty();
        }
    }

    @Test
    void scalarIdIsNotSilentlyDropped() throws Exception {
        for (String ids : java.util.List.of("51", "[51]")) {
            var node = mapper.readTree("{\"text\":\"museum\",\"placeIds\":" + ids + "}");
            assertThat(DraftEvalRunner.expectedWant(node).placeIds()).containsExactly(51L);
        }
    }
}
