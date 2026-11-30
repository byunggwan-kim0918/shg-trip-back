package com.shg.trip.shgtrip.domain.planning.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.place.destination.TownResolver;
import com.shg.trip.shgtrip.domain.planning.service.TripFeasibility;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 입력 보강이 고른 목록 밖 여행 도시 이름을 여행지로 잇는 규칙({@link TownResolver#resolveRegion})만 다시 돌린다
 * (LLM·임베딩 호출 없음).
 * 입력은 {@code [{"name","country","lat","lng"}]} JSON 배열(lat·lng는 정답 중심, 없으면 거리를 재지 않는다)이고 결과는 TSV다.
 *
 * <p>{@code --eval.mode=towns --eval.towns=<JSON> --eval.out=<결과 폴더>}로 jar를 한 번 실행한다.
 */
@Slf4j
@Component
@Profile("eval")
@RequiredArgsConstructor
class TownEvalRunner implements CommandLineRunner {

    /** 이 거리 안이면 정답 마을이다. 군 하나의 반지름 안이다. */
    private static final double CORRECT_KM = 15;
    private static final int TRIP_DAYS = 2;

    @Value("${eval.mode:trip}")
    private String mode;

    @Value("${eval.towns:}")
    private String towns;

    @Value("${eval.out:build/eval}")
    private String outDir;

    private final ObjectMapper objectMapper;
    private final TownResolver resolver;
    private final Destinations destinations;
    private final ApplicationContext context;

    @Override
    public void run(String... args) throws IOException {
        if (!"towns".equals(mode)) return;
        if (towns.isBlank()) throw new IllegalArgumentException("--eval.towns=<여행지 JSON>이 필요하다");
        Path out = Path.of(outDir);
        Files.createDirectories(out);
        Map<String, Integer> counts = new TreeMap<>();
        try (Writer w = Files.newBufferedWriter(out.resolve("towns.tsv"), StandardCharsets.UTF_8)) {
            w.write("name\tcountry\tstatus\tname_ko\tlat\tlng\tradius_km\tkm_to_expected\tregions\tsight\tmeal\tlodging"
                    + "\tenough_2d\n");
            for (JsonNode row : objectMapper.readTree(Path.of(towns).toFile())) {
                String name = row.path("name").asText();
                String country = row.path("country").asText();
                if (destinations.resolveArea(name, country).or(() -> DomesticCities.find(name)).isPresent()) {
                    counts.merge("listed", 1, Integer::sum);
                    w.write(name + "\t" + country + "\tlisted\n");
                    continue;
                }
                Optional<Destination> town = resolver.resolveRegion(name, country);
                if (town.isEmpty()) {
                    counts.merge("missing", 1, Integer::sum);
                    w.write(name + "\t" + country + "\tmissing\n");
                    continue;
                }
                Destination d = town.get();
                Double km = row.has("lat") ? GeoUtils.haversine(d.lat(), d.lng(), row.path("lat").asDouble(),
                        row.path("lng").asDouble()) : null;
                Map<String, Long> roles = resolver.rolesWithin(d);
                boolean enough = TripFeasibility.enoughPlaceData(roles, TRIP_DAYS);
                String status = km == null ? "found" : km <= CORRECT_KM ? "correct" : "wrong";
                counts.merge(status, 1, Integer::sum);
                if (enough) counts.merge("enough_2d", 1, Integer::sum);
                w.write(String.join("\t", name, country, status, d.nameKo(), fmt(d.lat()), fmt(d.lng()),
                        fmt(d.radiusKm()), km == null ? "" : fmt(km), String.join(",", resolver.regionsAround(d)),
                        String.valueOf(roles.getOrDefault("SIGHT", 0L)), String.valueOf(roles.getOrDefault("MEAL", 0L)),
                        String.valueOf(roles.getOrDefault("LODGING", 0L)), String.valueOf(enough)) + "\n");
            }
        }
        log.info("목록 밖 여행지 연결 결과 {}", counts);
        System.exit(SpringApplication.exit(context, () -> 0));
    }

    private static String fmt(double v) {
        return String.format("%.3f", v);
    }
}
