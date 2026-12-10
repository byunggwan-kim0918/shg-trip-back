package com.shg.trip.shgtrip.domain.planning.dto;

import com.anthropic.core.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class AssemblyItineraryOutputTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("숫자 표기는 읽고 잘못된 응답 행은 검증에서 찾을 수 있게 남긴다")
    void keepsStepsWithNumberedKeys() throws Exception {
        AssemblyItineraryOutput out = AssemblyItineraryOutput.fromToolInput(mapper.readTree("""
                {"title": "서울 궁궐 여행", "tags": ["궁궐", 3],
                 "steps": [
                   {"stepOrder": 1, "story": "경복궁에서 시작해요."},
                   {"stepOrder 4": "", "story": "점심은 국밥이에요."},
                   {"stepOrder": "6", "story": "저녁은 회예요."},
                   {"stepOrder 123456789012": "", "story": "번호가 너무 길어요."},
                   {"story": "번호가 없어요."},
                   {"stepOrder": 5, "story": "  "}
                 ]}
                """));

        assertThat(out.title()).isEqualTo("서울 궁궐 여행");
        assertThat(out.tags()).containsExactly("궁궐");
        assertThat(out.steps()).extracting(AssemblyItineraryOutput.StoryStep::stepOrder,
                AssemblyItineraryOutput.StoryStep::story)
                .containsExactly(tuple(1, "경복궁에서 시작해요."), tuple(4, "점심은 국밥이에요."), tuple(6, "저녁은 회예요."),
                        tuple(0, "번호가 너무 길어요."), tuple(0, "번호가 없어요."), tuple(5, "  "));
    }

    @Test
    @DisplayName("필드가 빠진 응답은 빈 값으로 읽는다")
    void readsMissingFieldsAsEmpty() throws Exception {
        AssemblyItineraryOutput out = AssemblyItineraryOutput.fromToolInput(mapper.readTree("{}"));

        assertThat(out.title()).isNull();
        assertThat(out.tags()).isEmpty();
        assertThat(out.steps()).isEmpty();
    }

    @Test
    @DisplayName("SDK 도구 입력을 JsonNode로 바꿔 읽는다")
    void readsSdkToolInput() {
        JsonValue input = JsonValue.from(Map.of("title", "부산", "steps",
                List.of(Map.of("stepOrder 2", "x", "story", "해운대를 걸어요."))));

        AssemblyItineraryOutput out = AssemblyItineraryOutput.fromToolInput(input.convert(JsonNode.class));

        assertThat(out.steps()).extracting(AssemblyItineraryOutput.StoryStep::stepOrder).containsExactly(2);
    }
    @Test
    void acceptsOnlyTheFullSetOfOrderAndPlacePairs() throws Exception {
        var expected = Map.of(1, 100L, 2, 200L);
        var first = new AssemblyItineraryOutput.StoryStep(1, 100L, "첫 곳");
        var second = new AssemblyItineraryOutput.StoryStep(2, 200L, "다음 곳");
        assertThat(new AssemblyItineraryOutput(null, null, List.of(second, first)).storiesFor(expected))
                .containsExactlyInAnyOrderEntriesOf(Map.of(1, "첫 곳", 2, "다음 곳"));
        for (var steps : List.of(List.of(first), List.of(first, first),
                List.of(first, new AssemblyItineraryOutput.StoryStep(1, 200L, "다음 날 번호를 다시 시작함")),
                List.of(first, new AssemblyItineraryOutput.StoryStep(2, 100L, "다른 곳")),
                List.of(first, new AssemblyItineraryOutput.StoryStep(2, 200L, null)))) {
            assertThat(new AssemblyItineraryOutput(null, null, steps).storiesFor(expected)).isEmpty();
        }
    }
    @Test
    void storyMustBeAWholeSentenceFromTheCurrentPlace() {
        String source = "산책로가 숲을 따라 이어집니다. 후문으로 나갈 수 있습니다.";
        assertThat(AssemblyItineraryOutput.groundedStory("산책로가   숲을 따라 이어집니다.", source))
                .isEqualTo("산책로가 숲을 따라 이어집니다.");
        assertThat(AssemblyItineraryOutput.groundedStory("산책로가 이어집니다.", source)).isNull();
        assertThat(AssemblyItineraryOutput.groundedStory("다음 장소에서 생선회를 먹어요.", source)).isNull();
        assertThat(AssemblyItineraryOutput.evidenceSentences("다음 날은 강가에서 출발합니다.")).isEmpty();
        assertThat(AssemblyItineraryOutput.groundedStory("예약이 필요해요.", null)).isNull();
    }
}
