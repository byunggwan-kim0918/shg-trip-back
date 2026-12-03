package com.shg.trip.shgtrip.domain.planning.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.enrich.PromotedPlaceEnricher;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.planning.dto.DraftEdit;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichmentResult;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.CancellationRegistry;
import com.shg.trip.shgtrip.domain.planning.service.GenerationStream;
import com.shg.trip.shgtrip.domain.planning.service.StoryGenerationService;
import com.shg.trip.shgtrip.domain.planning.service.StorySaveHelper;
import com.shg.trip.shgtrip.domain.planning.service.ai.AssemblyCallGenerator;
import com.shg.trip.shgtrip.domain.planning.service.ai.DraftCallGenerator;
import com.shg.trip.shgtrip.domain.planning.service.ai.OptimizedClaudeAIService;
import com.shg.trip.shgtrip.global.config.AnthropicProperties;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.anthropic.client.AnthropicClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * LLM 없이 실제 생성 흐름(입장 예약 → 장소 연결·시각 확정 → 저장 → SSE → 횟수 확정 → 화면)을 돌리는 로컬 검증용 프로필.
 * 입력 보강 기록이 있으면 같은 요청에 재생하고,, 초안·편집은 {@code llm.replay.drafts} 폴더의 기록(DraftEvalRunner 형식)을 프롬프트로 찾아 돌려준다.
 * 이야기는 만들지 않고 실패로 둔다. 기록에 없는 프롬프트는 실패로 끝나 실제 LLM을 부르지 않는다.
 */
@Slf4j
final class LlmReplay {

    private LlmReplay() {
    }

    /** 운영·배치에서 켜지면 기록에 없는 요청이 모두 실패하고 이야기·보강이 꺼지므로 기동을 멈춘다. */
    @Component
    @Profile("llm-replay & (prod | batch)")
    static class ForbiddenInProduction {

        ForbiddenInProduction() {
            throw new IllegalStateException("llm-replay 프로필은 prod·batch 프로필과 함께 켤 수 없다");
        }
    }

    @Component
    @Profile("llm-replay")
    static class RecordedDrafts {

        private final Map<String, JsonNode> byPrompt = new HashMap<>();

        private final Map<ItineraryGenerateRequest, VectorEnrichedInput> enrichedInputs = new HashMap<>();

        RecordedDrafts(@Value("${llm.replay.drafts}") String folder, ObjectMapper objectMapper) throws IOException {
            try (Stream<Path> files = Files.list(Path.of(folder))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                    JsonNode record = objectMapper.readTree(file.toFile());
                    if (record.hasNonNull("prompt") && record.hasNonNull("plan")) {
                        byPrompt.put(record.get("prompt").asText(), record);
                        if (record.hasNonNull("request") && record.hasNonNull("enriched")) {
                            enrichedInputs.put(objectMapper.treeToValue(record.get("request"), ItineraryGenerateRequest.class),
                                    objectMapper.treeToValue(record.get("enriched"), VectorEnrichedInput.class));
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("재생할 초안 기록을 읽지 못했다: " + folder, e);
            }
            log.info("LLM 재생 기록 {}건 ({})", byPrompt.size(), folder);
        }

        JsonNode find(String prompt) {
            JsonNode record = byPrompt.get(prompt);
            if (record == null) {
                log.warn("재생 기록에 없는 초안 프롬프트: {}", prompt.lines().findFirst().orElse(""));
                throw new BusinessException(ErrorCode.AI_SERVICE_ERROR, "재생 기록에 없는 요청");
            }
            return record;
        }
    }

    @Primary
    @Component
    @Profile("llm-replay")
    static class ReplayEnrich extends OptimizedClaudeAIService {

        private final Destinations destinations;

        private final RecordedDrafts recorded;

        ReplayEnrich(AnthropicClient anthropicClient, AnthropicProperties anthropicProperties,
                     ObjectMapper objectMapper, Destinations destinations, RecordedDrafts recorded) {
            super(anthropicClient, anthropicProperties, objectMapper, destinations);
            this.destinations = destinations;
            this.recorded = recorded;
        }

        @Override
        public EnrichmentResult enrichInput(ItineraryGenerateRequest input) {
            VectorEnrichedInput enriched = recorded.enrichedInputs.get(input);
            if (enriched == null) enriched = UnenrichedInput.of(input, destinations);
            return EnrichmentResult.success(enriched);
        }
    }

    @Primary
    @Component
    @Profile("llm-replay")
    static class ReplayDraft extends DraftCallGenerator {

        private final RecordedDrafts recorded;
        private final ObjectMapper objectMapper;

        ReplayDraft(AnthropicClient anthropicClient, AnthropicProperties anthropicProperties,
                    RecordedDrafts recorded, ObjectMapper objectMapper) {
            super(anthropicClient, anthropicProperties);
            this.recorded = recorded;
            this.objectMapper = objectMapper;
        }

        @Override
        public Drafted draft(String userMessage, int days) {
            JsonNode record = recorded.find(userMessage);
            DraftPlan plan = objectMapper.convertValue(record.get("plan"), DraftPlan.class);
            return new Drafted(plan, 0, 0);
        }

        @Override
        public Edited edits(String originalPrompt, String timeline, List<String> problems) {
            JsonNode edits = recorded.find(originalPrompt).path("edits");
            List<DraftEdit> list = edits.isArray()
                    ? objectMapper.convertValue(edits, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, DraftEdit.class))
                    : List.of();
            return new Edited(list, 0, 0);
        }
    }

    @Primary
    @Component
    @Profile("llm-replay")
    static class ReplayStory extends StoryGenerationService {

        private final StorySaveHelper storySaveHelper;

        ReplayStory(AssemblyCallGenerator assemblyCallGenerator, StorySaveHelper storySaveHelper,
                    CancellationRegistry cancellationRegistry, PromotedPlaceEnricher placeEnricher,
                    PlaceRepository placeRepository) {
            super(assemblyCallGenerator, storySaveHelper, cancellationRegistry, placeEnricher, placeRepository,
                    Duration.ZERO);
            this.storySaveHelper = storySaveHelper;
        }

        @Async("planningExecutor")
        @Override
        public void generateAndAttach(String jobId, GenerationStream emitter, Long itineraryId, List<StepData> fixedSteps,
                                      String draftTitle, VectorEnrichedInput enrichedInput, String concept) {
            storySaveHelper.markFailed(itineraryId);
            emitter.complete();
        }
    }
}
