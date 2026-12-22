package com.shg.trip.shgtrip.domain.planning.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichmentResult;
import com.shg.trip.shgtrip.domain.planning.dto.DraftEdit;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.service.ItineraryRules;
import com.shg.trip.shgtrip.domain.planning.service.TripPlanner;
import com.shg.trip.shgtrip.domain.planning.dto.DraftPlan;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.DraftItineraryPlanner;
import com.shg.trip.shgtrip.domain.planning.service.DraftRequestFactory;
import com.shg.trip.shgtrip.domain.planning.service.ai.DraftCallGenerator;
import com.shg.trip.shgtrip.domain.planning.service.ai.EnrichCallGenerator;
import com.shg.trip.shgtrip.global.llm.LlmUsageMeter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 여행 초안을 모델로 받아 기록하고, 기록된 초안과 편집으로 일정을 다시 지어 검사한다.
 * 파일마다 {@code {"id", "request", "plan", "edits"}}이고, 결과는 읽기용 markdown과 검사용 JSON 줄로 남긴다.
 *
 * <p>{@code --eval.mode=trip --eval.drafts=<기록 폴더> --eval.out=<결과 폴더>}로 jar를 한 번 실행한다.
 * {@code --eval.draft-requests}(요청 JSON 줄)와 {@code --eval.draft-ids}를 주면 기록이 없는 id만 먼저 모델로 기록한다(비용 발생).
 */
@Slf4j
@Component
@Profile("eval")
@RequiredArgsConstructor
class DraftEvalRunner implements CommandLineRunner {

    @org.springframework.beans.factory.annotation.Value("${eval.mode:trip}")
    private String mode;

    @org.springframework.beans.factory.annotation.Value("${eval.drafts:}")
    private String drafts;

    @org.springframework.beans.factory.annotation.Value("${eval.draft-requests:}")
    private String draftRequests;

    @org.springframework.beans.factory.annotation.Value("${eval.draft-ids:}")
    private String draftIds;

    @org.springframework.beans.factory.annotation.Value("${eval.out:build/eval}")
    private String outDir;

    @org.springframework.beans.factory.annotation.Value("${eval.draft-threads:6}")
    private int threads;

    /** true면 기록할 때 운영처럼 입력 보강(Haiku)을 불러 결과를 기록에 남긴다. 다시 지을 때는 남긴 결과를 쓴다. */
    @org.springframework.beans.factory.annotation.Value("${eval.enrich:false}")
    private boolean enrich;

    private final ObjectMapper objectMapper;
    private final TripPlanner tripPlanner;
    private final DraftRequestFactory requestFactory;
    private final Destinations destinations;
    private final EnrichCallGenerator enrichService;
    private final LlmUsageMeter llmUsageMeter;
    private final ApplicationContext context;

    @Override
    public void run(String... args) throws IOException {
        if ("chat".equals(mode) || "resolve".equals(mode) || "towns".equals(mode)) return;
        if (!"trip".equals(mode)) throw new IllegalArgumentException("eval.mode는 trip·chat·resolve·towns만 있다: " + mode);
        if (drafts.isBlank()) throw new IllegalArgumentException("--eval.drafts=<기록 폴더>가 필요하다");
        if (!draftRequests.isBlank()) {
            List<String> ids = Arrays.stream(draftIds.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
            recordTrips(draftRequests, ids, drafts);
        }
        runTrips(drafts, outDir);
        System.exit(SpringApplication.exit(context, () -> 0));
    }

    /**
     * 요청마다 초안을 받고, 하루의 취지가 깨졌으면 한 번 고쳐 id마다 기록한다. 이미 있는 파일은 다시 부르지 않는다.
     */
    void recordTrips(String requestsFile, List<String> ids, String outDir) throws IOException {
        Path dir = Path.of(outDir);
        Files.createDirectories(dir);
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(requestsFile), StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode row = objectMapper.readTree(line);
            byId.put(row.get("id").asText(), row);
        }
        List<Path> targets = new ArrayList<>();
        for (String id : ids) {
            JsonNode row = byId.get(id);
            Path file = dir.resolve(id + ".json");
            if (row == null || Files.exists(file) && objectMapper.readTree(file.toFile()).path("finished").asBoolean(true)) {
                continue;
            }
            if ("holdout".equals(row.path("split").asText())) {
                throw new IllegalArgumentException("봉인 세트 요청은 개발 중에 쓰지 않는다: " + id);
            }
            targets.add(file);
        }
        inParallel(targets, file -> {
            llmUsageMeter.requireOpen(false);
            String id = file.getFileName().toString().replace(".json", "");
            JsonNode row = byId.get(id);
            JsonNode req = row.get("request");
            JsonNode enriched = Files.exists(file) ? objectMapper.readTree(file.toFile()).get("enriched")
                    : enrich ? enrichedOf(req) : null;
            DraftItineraryPlanner.Request base = requestOf(req, enriched);
            String prompt = DraftItineraryPlanner.prompt(base);
            long started = System.currentTimeMillis();
            Map<String, Object> saved;
            DraftCallGenerator.Drafted drafted;
            long draftMs;
            if (Files.exists(file)) {
                // 지난 실행이 초안만 남기고 멈춘 기록은 초안을 다시 부르지 않고 짓기와 편집만 한다.
                saved = objectMapper.readValue(file.toFile(), new com.fasterxml.jackson.core.type.TypeReference<>() {
                });
                JsonNode usage = objectMapper.valueToTree(saved.get("usage"));
                drafted = new DraftCallGenerator.Drafted(objectMapper.convertValue(saved.get("plan"), DraftPlan.class),
                        usage.path("in").asLong(), usage.path("out").asLong());
                draftMs = usage.path("ms").asLong();
            } else {
                drafted = tripPlanner.draft(base, prompt);
                draftMs = System.currentTimeMillis() - started;
                saved = new LinkedHashMap<>();
                saved.put("id", id);
                saved.put("request", req);
                if (enriched != null) saved.put("enriched", enriched);
                saved.put("expect", row.get("expect"));
                saved.put("prompt", prompt);
                saved.put("plan", drafted.plan());
                saved.put("usage", Map.of("in", drafted.inputTokens(), "out", drafted.outputTokens(), "ms", draftMs));
                saved.put("finished", false);
                // 짓는 단계에서 실패해도 비용을 낸 초안은 남긴다.
                write(file, saved);
            }
            long finishStarted = System.currentTimeMillis();
            TripPlanner.Planned planned = tripPlanner.finish(base, prompt, drafted);
            saved.put("problems", planned.problems());
            saved.put("edits", planned.edits());
            saved.put("usage", Map.of("in", planned.inputTokens(), "out", planned.outputTokens(),
                    "draftMs", draftMs, "ms", draftMs + System.currentTimeMillis() - finishStarted));
            saved.put("finished", true);
            write(file, saved);
            log.info("여행 기록 {} 편집 {}건 ({}ms)", id, planned.edits().size(), System.currentTimeMillis() - started);
        });
    }

    private void write(Path file, Map<String, Object> saved) throws IOException {
        Files.writeString(file, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(saved),
                StandardCharsets.UTF_8);
    }

    /** 기록된 초안과 편집으로 일정을 다시 짓고 정답 조건으로 검사한다. 근처 검색의 질의 임베딩만 부른다. */
    void runTrips(String recordedDir, String outDir) throws IOException {
        Path out = Path.of(outDir);
        Files.createDirectories(out);
        List<Path> files = draftFiles(recordedDir);
        Map<Path, String[]> built = new java.util.concurrent.ConcurrentHashMap<>();
        inParallel(files, file -> {
            JsonNode root = objectMapper.readTree(file.toFile());
            if (!root.hasNonNull("plan")) return;
            String id = root.get("id").asText();
            JsonNode req = root.get("request");
            try {
                long preparing = System.nanoTime();
                DraftItineraryPlanner.Request base = requestOf(req, root.get("enriched"));
                long prepareMs = (System.nanoTime() - preparing) / 1_000_000;
                DraftPlan plan = objectMapper.treeToValue(root.get("plan"), DraftPlan.class);
                List<DraftEdit> edits = root.hasNonNull("edits")
                        ? List.of(objectMapper.treeToValue(root.get("edits"), DraftEdit[].class)) : List.of();
                long started = System.currentTimeMillis();
                TripPlanner.Built trip = tripPlanner.build(base, plan, edits);
                var budgetOption = tripPlanner.budgetOption(trip);
                long buildMs = System.currentTimeMillis() - started;
                log.info("여행 재구성 {} {}ms", id, buildMs);
                DraftItineraryPlanner.Result result = trip.result();
                int days = result.frames().size();
                ItineraryRules.Context ran = trip.context();
                ItineraryRules.Context expected = new ItineraryRules.Context(ran.pace(), ran.transportPref(),
                        ran.startDate(), days, ran.lastDayHubDeadline(), Map.of(),
                        conditionsOf(root.path("expect"), req),
                        ran.country(), ran.cities(), ran.reservations());
                List<ItineraryRules.Violation> violations = new ItineraryRules().evaluate(result.steps(),
                        result.candidates(), expected, trip.facts()).violations();
                StringBuilder md = new StringBuilder(render(id, req, result));
                if (!root.path("finished").asBoolean(true)) md.append("편집 단계 미완료 기록\n");
                if (!trip.dayNotes().isEmpty() || !trip.tripNotes().isEmpty()) {
                    md.append("여행자에게 남긴 말:\n");
                    trip.dayNotes().forEach((d, lines) -> md.append("- ").append(d).append("일차: ")
                            .append(String.join(" ", lines)).append('\n'));
                    trip.tripNotes().forEach(n -> md.append("- ").append(n).append('\n'));
                }
                md.append('\n');
                built.put(file, new String[]{md.toString(), objectMapper.writeValueAsString(Map.ofEntries(
                        Map.entry("id", id), Map.entry("request", req),
                        Map.entry("expectationStatus", root.path("expect").isObject() && !root.path("expect").isEmpty()
                                ? "AUTHORED" : "UNKNOWN"),
                        Map.entry("storageStatus", "NOT_ATTEMPTED"),
                        Map.entry("steps", stepRows(result, base.input().partySize())),
                        Map.entry("notes", result.notes()), Map.entry("violations", violations),
                        Map.entry("expect", root.path("expect").isMissingNode() ? Map.of() : root.path("expect")),
                        Map.entry("omissions", result.omissions().stream().map(o -> Map.of("day", o.day(),
                                "name", o.place().name(), "reason", o.reason(), "cause", o.cause())).toList()),
                        Map.entry("intent", TripPlanner.intentOf(trip)), Map.entry("problems", root.path("problems")),
                        Map.entry("actualViolations", trip.violations()), Map.entry("conditions", trip.skeleton().conditions()),
                        Map.entry("ruleVersion", ItineraryRules.VERSION), Map.entry("prepareMs", prepareMs),
                        Map.entry("budgetOption", java.util.Optional.ofNullable(budgetOption)),
                        Map.entry("edits", edits.size()), Map.entry("finished", root.path("finished").asBoolean(true)),
                        Map.entry("ms", buildMs), Map.entry("routes", result.routes() == null ? Map.of()
                                : result.routes().stats().summary())))});
            } catch (RuntimeException e) {
                log.warn("여행 재구성 실패 {}: {}", id, e.getClass().getSimpleName());
                built.put(file, new String[]{"## 일정 " + id + "\n실패: " + e.getClass().getSimpleName() + "\n\n", null});
            }
        });
        StringBuilder md = new StringBuilder("각 줄: 시작-끝 장소 | 분류 | 앞 장소에서 이동\n\n");
        List<String> lines = new ArrayList<>();
        for (Path file : files) {
            String[] r = built.get(file);
            if (r == null) continue;
            md.append(r[0]);
            if (r[1] != null) lines.add(r[1]);
        }
        Files.writeString(out.resolve("draft-itineraries.md"), md.toString(), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("draft-itineraries.jsonl"), String.join("\n", lines) + "\n",
                StandardCharsets.UTF_8);
        log.info("여행 재구성 {}건", lines.size());
    }

    @FunctionalInterface
    private interface FileTask {
        void run(Path file) throws IOException;
    }

    /** 기대 조건은 표본의 명시값만 사용한다. 생성기가 제안한 ID·별칭·면제는 정답이 아니다. */
    static TripConditions.Want expectedWant(JsonNode node) {
        if (!node.path("text").isTextual() || node.path("text").asText().isBlank()) {
            throw new IllegalArgumentException("missing expected requirement");
        }
        String text = node.path("text").asText();
        String timing = node.path("timing").asText(null);
        if ("morning".equals(timing) && text.contains("일출")) timing = "sunrise";
        var ids = new java.util.HashSet<Long>();
        JsonNode rawIds = node.path("placeIds");
        if (rawIds.isIntegralNumber()) rawIds = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode().add(rawIds);
        if (!rawIds.isMissingNode() && !rawIds.isArray()) throw new IllegalArgumentException("invalid expected place IDs");
        rawIds.forEach(id -> {
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0) throw new IllegalArgumentException("invalid expected place ID");
            ids.add(id.asLong());
        });
        String dish = node.path("food").asText(null);
        String activity = node.path("activity").asText(null);
        if (dish != null && activity != null) throw new IllegalArgumentException("separate meal and activity expectations");
        var action = dish != null ? TripConditions.Intent.Action.EAT : activity != null
                ? TripConditions.Intent.Action.EXPERIENCE : TripConditions.Intent.Action.VISIT;
        var intent = new TripConditions.Intent(text, TripConditions.Intent.Origin.EXPECTATION, action,
                activity != null ? activity : dish != null ? dish : text, null, List.of(), null, null);
        // 사전 작성한 범위는 실행 엔진의 자연어 해석 결과를 사용하지 않는다.
        if (node.has("day") && (!node.get("day").isIntegralNumber() || !node.get("day").canConvertToInt())) {
            throw new IllegalArgumentException("invalid expected day");
        }
        if (node.has("time") && !node.get("time").asText().matches("[0-2][0-9]:[0-5][0-9]")) {
            throw new IllegalArgumentException("invalid expected time");
        }
        if (node.has("day") || node.has("time")) {
            int day = node.path("day").asInt();
            if (node.hasNonNull("day") && day < 1) throw new IllegalArgumentException("invalid expected day");
            Integer minute = node.hasNonNull("time") ? LocalTime.parse(node.path("time").asText()).toSecondOfDay() / 60 : null;
            intent = intent.withScope(new TripConditions.VisitScope(day == 0 ? java.util.Set.of() : java.util.Set.of(day),
                    false, 1, null, false, minute, null, minute, minute));
        }
        return new TripConditions.Want(text, timing, List.of(), dish, TripConditions.Reach.PLACEABLE, true, false,
                List.of(), List.of(), ids, !ids.isEmpty(), node.path("meal").asText(null), false, intent);
    }

    /** 평가 요청에 적어 둔 정답 조건. */
    static TripConditions conditionsOf(JsonNode expect, JsonNode req) {
        List<TripConditions.Want> wants = new ArrayList<>();
        expect.path("wanted").forEach(w -> wants.add(new TripConditions.Want(w.asText(), null, List.of(), null)));
        JsonNode required = expect.path("required");
        if (required.isArray()) required.forEach(node -> wants.add(expectedWant(node)));
        else if (!required.isMissingNode() && !required.isNull()) wants.add(expectedWant(required));
        Map<String, Integer> cityDays = new LinkedHashMap<>();
        expect.path("cityDays").fields().forEachRemaining(e -> cityDays.put(e.getKey(), e.getValue().asInt()));
        List<PlaceRestriction> avoid = new ArrayList<>();
        req.path("restrictions").forEach(r -> {
            try {
                avoid.add(PlaceRestriction.valueOf(r.asText()));
            } catch (IllegalArgumentException ignored) {
                // 평가 요청의 제약 이름이 열거형에 없으면 검사하지 않는다.
            }
        });
        String mode = expect.path("mode").asText("transit");
        return new TripConditions(wants, cityDays, avoid,
                expect.path("lowWalking").asBoolean(false) || expect.path("elderly").asBoolean(false), mode,
                req.hasNonNull("arrivalTime") ? LocalTime.parse(req.get("arrivalTime").asText()) : null,
                req.hasNonNull("departureTime") ? LocalTime.parse(req.get("departureTime").asText()) : null,
                req.path("pace").asText(null));
    }

    /** 초안 한 건은 대부분 모델 응답과 DB 검색을 기다리는 시간이라 여러 건을 함께 돌린다. */
    private void inParallel(List<Path> files, FileTask task) {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (Path file : files) {
                futures.add(pool.submit(() -> {
                    try {
                        task.run(file);
                    } catch (IOException | RuntimeException e) {
                        log.warn("초안 처리 실패 {}: {}", file.getFileName(), e.toString());
                    }
                }));
            }
            for (java.util.concurrent.Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (java.util.concurrent.ExecutionException e) {
                    log.warn("초안 처리 실패: {}", e.getCause().toString());
                }
            }
        } finally {
            pool.shutdown();
        }
    }

    private static List<Path> draftFiles(String draftsDir) throws IOException {
        try (Stream<Path> s = Files.list(Path.of(draftsDir))) {
            return s.filter(p -> p.toString().endsWith(".json")).sorted().toList();
        }
    }

    /** 운영과 같은 변환으로 초안 요청을 만든다. 보강 기록이 없으면 보강 모델 없이 여행지 이름에서 지역을 찾는다. */
    private DraftItineraryPlanner.Request requestOf(JsonNode req, JsonNode enriched) throws IOException {
        ItineraryGenerateRequest request = objectMapper.treeToValue(req, ItineraryGenerateRequest.class);
        VectorEnrichedInput input = enriched != null && !enriched.isNull()
                ? objectMapper.treeToValue(enriched, VectorEnrichedInput.class) : unenriched(request);
        return requestFactory.prepare(request, input).request();
    }

    private JsonNode enrichedOf(JsonNode req) throws IOException {
        EnrichmentResult result = enrichService.enrichInput(objectMapper.treeToValue(req, ItineraryGenerateRequest.class));
        if (!result.valid()) throw new IllegalStateException("입력 보강 거부 " + result.errorCode() + ": " + result.errorMessage());
        return objectMapper.valueToTree(result.enrichedInput());
    }

    private VectorEnrichedInput unenriched(ItineraryGenerateRequest r) {
        return UnenrichedInput.of(r, destinations);
    }

    /** 이보다 긴 빈 시간은 자유 시간으로 보인다. 빈칸으로 두면 일정이 끊긴 것처럼 읽힌다. */
    private static final int FREE_BLOCK = 90;

    private static String render(String id, JsonNode req, DraftItineraryPlanner.Result result) {
        StringBuilder sb = new StringBuilder("## 일정 ").append(id).append('\n');
        sb.append("요청: ").append(req.get("destination").asText()).append(' ')
                .append(req.get("startDate").asText()).append('~').append(req.get("endDate").asText())
                .append(" / 이동 ").append(req.path("transportPref").asText())
                .append(" / 페이스 ").append(req.path("pace").asText())
                .append(" / 동행 ").append(req.path("companion").asText()).append(' ')
                .append(req.path("partySize").asText()).append("명");
        if (req.hasNonNull("arrivalTime")) sb.append(" / 도착 ").append(req.get("arrivalTime").asText());
        if (req.hasNonNull("departureTime")) sb.append(" / 출발 ").append(req.get("departureTime").asText());
        sb.append("\n요청 문장: ").append(req.path("description").asText("")).append('\n');
        if (req.hasNonNull("requiredExperiences")) sb.append("꼭 할 것: ").append(req.get("requiredExperiences")).append('\n');
        if (req.hasNonNull("restrictions")) sb.append("피할 것: ").append(req.get("restrictions")).append('\n');
        if (req.hasNonNull("avoidPlaceNames")) sb.append("가지 않을 곳: ").append(req.get("avoidPlaceNames")).append('\n');
        int day = 0;
        Integer prevEnd = null;
        for (StepData s : result.steps()) {
            if (s.dayNumber() != day) {
                day = s.dayNumber();
                prevEnd = null;
                sb.append("\n[").append(day).append("일차]\n");
            }
            Integer start = minutesOf(s.startTime());
            int leg = s.transportationDuration() == null ? 0 : s.transportationDuration();
            if (prevEnd != null && start != null && start - leg - prevEnd >= FREE_BLOCK) {
                sb.append(hhmm(prevEnd)).append('-').append(hhmm(start - leg)).append(" 자유 시간\n");
            }
            prevEnd = minutesOf(s.endTime());
            sb.append(s.startTime()).append('-').append(s.endTime()).append(' ').append(s.place().name())
                    .append(" | ").append(leaf(s.place().category()));
            if (s.transportationMode() != null) {
                sb.append(" | ").append(s.transportationMode()).append(' ').append(s.transportationDuration())
                        .append("분 ").append(s.transportationDistance()).append("km");
            }
            sb.append('\n');
        }
        sb.append("\n");
        return sb.toString();
    }

    /** 비용은 저장할 때와 같이 인원을 반영한 값이다. */
    private static List<Map<String, Object>> stepRows(DraftItineraryPlanner.Result result, Integer partySize) {
        Map<Long, PlaceCandidate> byId = result.candidates().stream()
                .filter(c -> c.placeId() != null)
                .collect(Collectors.toMap(PlaceCandidate::placeId, Function.identity(), (a, b) -> a));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (StepData s : com.shg.trip.shgtrip.domain.planning.service.PartyCosts.scale(result.steps(), partySize)) {
            PlaceCandidate c = s.place().placeId() == null ? null : byId.get(s.place().placeId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("day", s.dayNumber());
            row.put("start", s.startTime());
            row.put("end", s.endTime());
            row.put("name", s.place().name());
            row.put("category", s.place().category());
            row.put("placeId", s.place().placeId());
            row.put("role", c == null ? null : c.placeRole());
            row.put("lat", c == null ? null : c.latitude());
            row.put("lon", c == null ? null : c.longitude());
            row.put("openingHours", c == null ? null : c.visit() == null
                    ? c.openingHours() : c.visit().regularHours(c.openingHours()));
            row.put("weeklyHoursStatus", c == null || c.visit() == null ? null
                    : c.visit().weeklyHoursStatus(c.openingHours()));
            row.put("mode", s.transportationMode());
            row.put("minutes", s.transportationDuration());
            row.put("km", s.transportationDistance());
            row.put("cost", s.transportationCost());
            row.put("placeCost", s.estimatedCost());
            row.put("placeCostBasis", s.costBasis());
            row.put("route", s.transportationRoute());
            rows.add(row);
        }
        return rows;
    }

    private static Integer minutesOf(String hhmm) {
        if (hhmm == null) return null;
        LocalTime t = LocalTime.parse(hhmm);
        return t.getHour() * 60 + t.getMinute();
    }

    private static String hhmm(int minutes) {
        return String.format("%02d:%02d", minutes / 60, minutes % 60);
    }

    private static String leaf(String category) {
        if (category == null) return "";
        int i = category.lastIndexOf('>');
        return i < 0 ? category : category.substring(i + 1).trim();
    }
}
