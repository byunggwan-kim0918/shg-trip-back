package com.shg.trip.shgtrip.domain.place.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.TownResolver;
import com.shg.trip.shgtrip.domain.place.enrich.PromotedPlaceEnricher;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import com.shg.trip.shgtrip.domain.planning.dto.TransportationHub;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.DraftRequestFactory;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
@EnabledIfEnvironmentVariable(named = "PLACE_GATE_REPLAY_INPUTS", matches = ".+")
class RecordedRegionalGateReplayTest {
    @MockitoBean S3Client s3;
    @MockitoBean PromotedPlaceEnricher enricher;
    @Autowired DraftRequestFactory factory;
    @Autowired Destinations destinations;
    @Autowired TownResolver towns;
    @Autowired PlaceCatalog catalog;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    @Test
    void replaysEveryRecordedPreflightWithoutPersistingPromotions() throws Exception {
        assertThat(jdbc.queryForObject("select current_database()", String.class))
                .isEqualTo("trip_place_shortage_1213");
        JsonNode input = json.readTree(Path.of(System.getenv("PLACE_GATE_REPLAY_INPUTS")).toFile());
        assertThat(input.isArray()).isTrue();
        var firstCount = jdbc.queryForObject("select count(*) from places", Long.class);
        long baseline = jdbc.queryForObject("select coalesce(max(id), 0) from places", Long.class);
        for (JsonNode item : input) {
            var request = json.treeToValue(item.get("request"), ItineraryGenerateRequest.class);
            var recorded = item.get("recorded");
            var enriched = new VectorEnrichedInput(request.destination(), request.themes(), request.categories(),
                    request.pace(), request.transportPref(), request.budget(), request.startDate(), request.endDate(),
                    request.description(), request.selectedPlaceIds(), str(recorded, "normalizedDestination"),
                    str(recorded, "country"), json.convertValue(recorded.get("regions"), new TypeReference<>() {}),
                    json.convertValue(recorded.get("searchTags"), new TypeReference<>() {}),
                    json.convertValue(recorded.get("regionAllocation"), new TypeReference<>() {}),
                    str(recorded, "budgetRange"), str(recorded, "seasonContext"), null,
                    json.treeToValue(recorded.get("transportationHub"), TransportationHub.class),
                    json.convertValue(recorded.get("categorySearchQueries"), new TypeReference<>() {}),
                    VectorEnrichedInput.CompanionType.UNKNOWN, request.partySize(),
                    json.convertValue(recorded.get("ferryOnlyAreas"), new TypeReference<>() {}), request.restrictions());
            String result = tx.execute(status -> {
                status.setRollbackOnly();
                String outcome;
                try {
                    var prepared = factory.prepare(request, enriched);
                    outcome = "PASSED\t" + prepared.request().cities().stream().map(d -> d.country() + ":" + d.name()).toList();
                } catch (BusinessException denied) {
                    outcome = "REJECTED\t" + denied.getErrorCode() + "\t" + reason(denied.getMessage());
                }
                if ("eligible_roles_in_radius".equals(item.path("regional_diagnostic").asText())) {
                    auditNearby(item.get("batch").asText(), enriched, baseline);
                }
                return outcome;
            });
            System.out.println("REGIONAL-GATE\t" + item.get("batch").asText() + "\t" + result);
        }
        assertThat(jdbc.queryForObject("select count(*) from places", Long.class)).isEqualTo(firstCount);
    }

    private void auditNearby(String batch, VectorEnrichedInput input, long baseline) {
        var promoted = jdbc.queryForList("""
                select p.id,p.country,p.region,p.address,p.latitude,p.longitude,p.place_role,
                       (select count(*) from place_source_refs r where r.place_id=p.id) as refs
                from places p where p.id > ? and p.active and p.merged_into_id is null order by p.id
                """, baseline);
        assertThat(promoted).allSatisfy(row -> assertThat(row.get("country")).isEqualTo(input.country()));
        for (String key : input.regions()) {
            var area = towns.resolveRegion(key, input.country())
                    .or(() -> destinations.resolveArea(key, input.country())).orElse(null);
            if (area == null) {
                System.out.printf("REGIONAL-ADMIN\t%s\t%s\tUNRESOLVED\t%d%n", batch, key, promoted.size());
                continue;
            }
            long scoped = promoted.stream().filter(row -> area.name().equals(row.get("region"))
                    || TownResolver.isTown(area) && TownResolver.matchesTownAddress(area, (String) row.get("address"))
                    && GeoUtils.haversine(area.lat(), area.lng(), ((Number) row.get("latitude")).doubleValue(),
                       ((Number) row.get("longitude")).doubleValue()) <= area.radiusKm()).count();
            long linked = promoted.stream().filter(row -> ((Number) row.get("refs")).longValue() != 0).count();
            String candidates = List.of("SIGHT", "MEAL", "LODGING").stream().map(role -> role + "="
                    + catalog.regionalCandidates(area, "SIGHT".equals(role) ? List.of("SIGHT", "ACTIVITY") : List.of(role), 30)
                    .stream().filter(row -> area.name().equals(row.region()) || TownResolver.isTown(area)
                            && TownResolver.matchesTownAddress(area, row.address())).count())
                    .collect(java.util.stream.Collectors.joining(","));
            if (promoted.stream().anyMatch(row -> ((Number) row.get("refs")).longValue() == 0)) {
                throw new AssertionError("Promotion without provenance in " + batch);
            }
            System.out.printf("REGIONAL-ADMIN\t%s\t%s\t%s\t%d\t%d\t%d\t%s%n", batch, key,
                    area.name(), promoted.size(), scoped, linked, candidates);
        }
    }

    private static String reason(String message) {
        if (message == null) return "UNSPECIFIED";
        if (message.contains("교통 거점")) return "NAMED_HUB";
        if (message.contains("계단") || message.contains("승강기")) return "ACCESS";
        if (message.contains("장소 정보") || message.contains("일정을 만들 수 없는")) return "PLACE_COVERAGE";
        return "OTHER";
    }

    private static String str(JsonNode object, String field) {
        return object.path(field).asText(null);
    }
}
