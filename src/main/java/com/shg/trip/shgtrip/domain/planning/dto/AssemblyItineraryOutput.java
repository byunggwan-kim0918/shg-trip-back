package com.shg.trip.shgtrip.domain.planning.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 구조(day/순서/시간/교통/대안)는 코드가 이미 확정했으므로 Haiku는 story 텍스트만 생성한다.
 */
public record AssemblyItineraryOutput(
    String title,
    List<String> tags,
    List<StoryStep> steps
) {
    public record StoryStep(
        int stepOrder,
        Long placeId,
        String story
    ) {}

    /** 모델이 키를 {@code "stepOrder 4"}처럼 번호까지 붙여 보낸다. 그대로 레코드로 바꾸면 스텝 하나 때문에 이야기 전체가 빠진다. */
    private static final Pattern NUMBERED_STEP_KEY = Pattern.compile("stepOrder\\D*(\\d{1,4})");

    /** 잘못된 스텝도 남겨야 누락된 식별자나 여분의 행을 검증에서 발견한다. */
    public static AssemblyItineraryOutput fromToolInput(JsonNode input) {
        String title = input.path("title").isTextual() ? input.path("title").asText() : null;
        List<String> tags = new ArrayList<>();
        input.path("tags").forEach(t -> {
            if (t.isTextual()) tags.add(t.asText());
        });
        List<StoryStep> steps = new ArrayList<>();
        JsonNode responseSteps = input.path("steps");
        if (!responseSteps.isArray()) return new AssemblyItineraryOutput(title, tags, List.of());
        for (JsonNode node : responseSteps) {
            Integer order = stepOrderOf(node);
            JsonNode story = node.path("story");
            JsonNode placeId = node.path("placeId");
            steps.add(new StoryStep(order == null ? 0 : order,
                    placeId.isIntegralNumber() && placeId.canConvertToLong() ? placeId.asLong() : null,
                    story.isTextual() ? story.asText() : null));
        }
        return new AssemblyItineraryOutput(title, tags, steps);
    }

    /** 순서가 섞여도 식별 쌍의 전체 집합이 같을 때만 문장을 쓴다. */
    public Map<Integer, String> storiesFor(Map<Integer, Long> expected) {
        if (steps == null || expected.isEmpty() || steps.size() != expected.size()) return Map.of();
        Map<Integer, String> stories = new HashMap<>();
        for (StoryStep step : steps) {
            if (step == null || step.placeId() == null || !Objects.equals(expected.get(step.stepOrder()), step.placeId())
                    || step.story() == null
                    || stories.putIfAbsent(step.stepOrder(), step.story()) != null) return Map.of();
        }
        return stories;
    }

    private static final Pattern UNSUITABLE_FACT = Pattern.compile(
            "(?i)https?://|<[^>]*>|첫\\s*날|둘째\\s*날|마지막\\s*날|다음\\s*(?:날|장소)|직전\\s*장소");

    /** 문장을 자르거나 고치면 근거의 뜻이 달라질 수 있어 해당 장소의 완결된 문장만 후보로 쓴다. */
    public static List<String> evidenceSentences(String description) {
        if (description == null || description.isBlank()) return List.of();
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.KOREAN);
        sentences.setText(description);
        List<String> evidence = new ArrayList<>();
        for (int start = sentences.first(), end = sentences.next(); end != BreakIterator.DONE;
             start = end, end = sentences.next()) {
            String sentence = normalize(description.substring(start, end));
            if (sentence.isBlank() || sentence.length() > 120 || UNSUITABLE_FACT.matcher(sentence).find()) continue;
            if (!evidence.contains(sentence)) evidence.add(sentence);
            if (evidence.size() == 2) break;
        }
        return List.copyOf(evidence);
    }

    public static String groundedStory(String proposed, String description) {
        if (proposed == null || proposed.isBlank()) return null;
        String sentence = normalize(proposed);
        return evidenceSentences(description).stream().filter(sentence::equals).findFirst().orElse(null);
    }

    private static String normalize(String text) {
        return text.replaceAll("(?U)\\s+", " ").strip();
    }

    private static Integer stepOrderOf(JsonNode node) {
        JsonNode order = node.path("stepOrder");
        if (order.isIntegralNumber() && order.canConvertToInt()) return order.asInt();
        String text = order.isTextual() ? order.asText().strip() : "";
        if (text.matches("\\d{1,4}")) return Integer.parseInt(text);
        Integer numbered = null;
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            Matcher m = NUMBERED_STEP_KEY.matcher(field.getKey());
            if (!m.matches()) continue;
            if (numbered != null) return null;
            numbered = Integer.parseInt(m.group(1));
        }
        return numbered;
    }
}
