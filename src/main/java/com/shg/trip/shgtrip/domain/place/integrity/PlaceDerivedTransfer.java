package com.shg.trip.shgtrip.domain.place.integrity;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.embedding.EmbeddingTextBuilder;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Offline transfer between local snapshots. Source rows never authorize their own model provenance. */
public final class PlaceDerivedTransfer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DIMENSIONS = 768;
    private static final String EMBEDDING_MODEL = "text-embedding-3-small";

    private PlaceDerivedTransfer() {}

    record Proof(String enrichInputFp, String enrichModel, String embeddingTextFp, String embeddingModel) {}
    record Evidence(String sourceDatabase, Map<Long, Proof> places) {}

    record Row(long id, Place place, double latitude, double longitude, Set<String> refs, JsonNode facts, OffsetDateTime enrichedAt,
               boolean embedded, String vector, String enrichFp, String textFp) {
        String inputFp() {
            return PlaceFingerprints.enrichInput(place.getName(), place.getCategory(), place.getRegion(), place.getCountry());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || (args.length == 2 && !"--apply-isolated".equals(args[1]))) {
            throw new IllegalArgumentException("usage: placeDerivedTransfer <ISO country[,country...]> [--apply-isolated]");
        }
        boolean apply = args.length == 2;
        String[] countries = args[0].split(",", -1);
        if (Arrays.stream(countries).anyMatch(country -> !country.matches("[A-Z]{2}"))) {
            throw new IllegalArgumentException("invalid ISO country");
        }
        String sourceUrl = localUrl("PLACE_TRANSFER_SOURCE_JDBC", false);
        String targetUrl = localUrl("PLACE_TRANSFER_TARGET_JDBC", true);
        String sourceDb = sourceUrl.substring(sourceUrl.lastIndexOf('/') + 1);
        if (sourceDb.equals(targetUrl.substring(targetUrl.lastIndexOf('/') + 1))) {
            throw new IllegalArgumentException("source and target databases must differ");
        }
        Evidence evidence = evidence(sourceDb, apply);
        String enrichModel = System.getenv().getOrDefault("PLACE_TRANSFER_ENRICH_MODEL", "claude-haiku-5-5");
        for (String country : countries) {
            try (Connection source = open(sourceUrl, true); Connection target = open(targetUrl, !apply)) {
                if (apply) {
                    try (var statement = target.createStatement()) {
                        statement.execute("LOCK TABLE places IN SHARE ROW EXCLUSIVE MODE");
                    }
                }
                Map<String, Integer> result = transfer(source, target, country, evidence.places(), enrichModel, apply);
                target.commit();
                System.out.println(JSON.writeValueAsString(Map.of("country", country, "mode", apply ? "isolated" : "report",
                        "source", sourceDb, "counts", result, "providerCalls", 0)));
            }
        }
    }

    private static String localUrl(String key, boolean isolated) {
        String url = System.getenv(key);
        String db = isolated ? "trip_core_rebuild_[a-z0-9_]+" : "[a-zA-Z0-9_]+";
        if (url == null || !url.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/" + db)) {
            throw new IllegalArgumentException(key + " requires a local database URL");
        }
        return url;
    }

    private static Connection open(String url, boolean readOnly) throws SQLException {
        Connection connection = DriverManager.getConnection(url, System.getenv("PLACE_TRANSFER_DB_USER"),
                System.getenv("PLACE_TRANSFER_DB_PASSWORD"));
        try {
            connection.setReadOnly(readOnly);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute("SET LOCAL max_parallel_workers_per_gather=0");
                statement.execute("SET LOCAL lock_timeout='5s'");
                statement.execute("SET LOCAL statement_timeout='60s'");
            }
            return connection;
        } catch (SQLException error) {
            connection.close();
            throw error;
        }
    }

    private static Evidence evidence(String sourceDb, boolean apply) throws Exception {
        String path = System.getenv("PLACE_TRANSFER_PROOF_FILE");
        if (path == null && !apply) return new Evidence(sourceDb, Map.of());
        if (path == null) throw new IllegalArgumentException("apply requires pinned per-row model evidence");
        byte[] bytes = Files.readAllBytes(Path.of(path));
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!sha.equals(System.getenv("PLACE_TRANSFER_PROOF_SHA256"))) throw new IllegalArgumentException("evidence digest mismatch");
        Evidence evidence = JSON.readValue(bytes, Evidence.class);
        if (!sourceDb.equals(evidence.sourceDatabase()) || evidence.places() == null) {
            throw new IllegalArgumentException("evidence belongs to a different source snapshot");
        }
        return evidence;
    }

    static Map<String, Integer> transfer(Connection source, Connection target, String country, Map<Long, Proof> proofs,
                                         String enrichModel, boolean apply) throws Exception {
        List<Row> sources = rows(source, country, true);
        Map<String, Set<Row>> index = new HashMap<>();
        for (Row row : rows(target, country, false)) {
            for (String ref : row.refs()) index.computeIfAbsent(ref, ignored -> new HashSet<>()).add(row);
        }
        Map<Long, List<Row>> donors = new HashMap<>();
        Map<Long, Row> matched = new HashMap<>();
        Map<String, Integer> counts = new TreeMap<>();
        counts.put("sourceCanonicalWithDerivations", sources.size());
        for (Row row : sources) {
            Set<Row> hits = new HashSet<>();
            for (String ref : row.refs()) hits.addAll(index.getOrDefault(ref, Set.of()));
            if (hits.size() != 1) {
                count(counts, hits.isEmpty() ? "unmatchedRepresentative" : "conflictingIdentity");
                continue;
            }
            Row destination = hits.iterator().next();
            if (GeoUtils.haversine(row.latitude(), row.longitude(), destination.latitude(), destination.longitude()) > 1) {
                count(counts, "coordinateConflict");
                continue;
            }
            matched.put(destination.id(), destination);
            donors.computeIfAbsent(destination.id(), ignored -> new ArrayList<>()).add(row);
        }
        var writer = new NamedParameterJdbcTemplate(new SingleConnectionDataSource(target, true));
        for (var entry : donors.entrySet()) {
            if (entry.getValue().size() != 1) {
                count(counts, "conflictingDonors");
                continue;
            }
            Row from = entry.getValue().get(0);
            Row to = matched.get(entry.getKey());
            count(counts, "matchedRepresentative");
            Proof proof = proofs.get(from.id());
            boolean sameInput = compatible(from.inputFp(), to.inputFp(), from.enrichFp());
            String originalText = textFp(from.place());
            boolean certifiedEnrich = sameInput && proof != null && from.inputFp().equals(proof.enrichInputFp())
                    && enrichModel.equals(proof.enrichModel());
            boolean copyEnrich = from.enrichedAt() != null && to.enrichedAt() == null && certifiedEnrich;
            Place projected = copyEnrich ? projection(from.place(), to.place()) : to.place();
            if (copyEnrich && to.embedded() && !textFp(to.place()).equals(textFp(projected))) {
                count(counts, "wouldInvalidateDestinationVector");
                copyEnrich = false;
                projected = to.place();
            }
            if (from.enrichedAt() != null && to.enrichedAt() == null && !copyEnrich) {
                count(counts, sameInput ? "enrichmentNeedsProvenance" : "enrichmentInputChanged");
            }
            boolean sameText = compatible(originalText, textFp(projected), from.textFp());
            boolean copyVector = from.vector() != null && !to.embedded() && sameText && proof != null
                    && originalText.equals(proof.embeddingTextFp()) && EMBEDDING_MODEL.equals(proof.embeddingModel());
            if (from.embedded() && !to.embedded() && !copyVector) {
                if (from.vector() == null) {
                    count(counts, "invalidSourceVector");
                } else if (sameText) {
                    count(counts, "embeddingNeedsProvenance");
                } else if (!copyEnrich && sameInput && from.enrichedAt() != null && to.enrichedAt() == null
                        && compatible(originalText, textFp(projection(from.place(), to.place())), from.textFp())) {
                    count(counts, "embeddingNeedsVerifiedEnrichmentFirst");
                } else {
                    count(counts, "embeddingTextChanged");
                }
            }
            if (copyEnrich) {
                count(counts, "reusableEnrichment");
                if (apply) requireOne(writer.update(PlaceRepository.WRITE_ENRICHMENT_COLUMNS, enrichment(from, to)));
            }
            if (copyVector) {
                count(counts, "reusableEmbedding");
                if (apply) requireOne(writer.update("""
                    UPDATE places SET embedding=CAST(:vector AS halfvec(768)), embedding_text_fp=:fp
                    WHERE id=:id AND embedding IS NULL
                    """, new MapSqlParameterSource().addValue("id", to.id()).addValue("fp", originalText)
                        .addValue("vector", from.vector())));
            }
        }
        return counts;
    }

    private static boolean compatible(String original, String destination, String stored) {
        return original.equals(destination) && (stored == null || original.equals(stored));
    }

    private static String textFp(Place place) {
        return PlaceFingerprints.embeddingText(EmbeddingTextBuilder.buildText(place));
    }

    private static Place projection(Place from, Place to) {
        return Place.builder().name(to.getName()).nameKo(Objects.requireNonNullElse(to.getNameKo(),
                    Objects.toString(from.getNameKo(), ""))).category(to.getCategory()).country(to.getCountry())
                .region(to.getRegion()).tags(from.getTags()).description(from.getDescription()).build();
    }

    private static List<Row> rows(Connection connection, String country, boolean donor) throws Exception {
        Set<String> columns = new HashSet<>();
        boolean refs;
        boolean holds;
        try (var statement = connection.createStatement(); var result = statement.executeQuery("""
                SELECT to_regclass('public.place_source_refs') IS NOT NULL,
                       to_regclass('public.place_quality_holds') IS NOT NULL,
                       ARRAY(SELECT column_name::text FROM information_schema.columns
                             WHERE table_schema='public' AND table_name='places')
                """)) {
            result.next();
            refs = result.getBoolean(1);
            holds = result.getBoolean(2);
            columns.addAll(Arrays.asList((String[]) result.getArray(3).getArray()));
        }
        String external = refs ? "ARRAY(SELECT s.source||':'||s.source_record_id FROM place_source_refs s WHERE s.place_id=p.id)"
                : "ARRAY[]::text[]";
        String vector = donor ? "CASE WHEN vector_dims(p.embedding)=" + DIMENSIONS
                + " AND l2_norm(p.embedding)>0 THEN p.embedding::text END" : "NULL::text";
        String projection = donor ? "to_jsonb(p) - 'embedding'" : "jsonb_build_object('admission_fee',p.admission_fee,"
                + "'admission_fee_local',p.admission_fee_local,'admission_currency',p.admission_currency)";
        String eligibility = donor ? " AND (p.enriched_at IS NOT NULL OR p.embedding IS NOT NULL)" : "";
        if (holds) eligibility += " AND NOT EXISTS (SELECT 1 FROM place_quality_holds h WHERE h.place_id=p.id"
                + " AND coalesce(to_jsonb(h)->>'scope','place') IN ('place','vector'))";
        List<Row> result = new ArrayList<>();
        try (var query = connection.prepareStatement("""
                SELECT p.id,p.name,p.name_ko,p.category,p.region,p.country,p.tags,p.description,p.enriched_at,
                       p.embedding IS NOT NULL,%s,%s,%s,%s,%s,p.fsq_place_id,%s,p.latitude,p.longitude
                FROM places p WHERE p.country=? AND p.active AND p.merged_into_id IS NULL AND nullif(trim(p.name),'') IS NOT NULL
                  AND p.place_role IS DISTINCT FROM 'NOT_VISITABLE'
                  AND p.latitude BETWEEN -90 AND 90 AND p.longitude BETWEEN -180 AND 180
                  AND (p.latitude<>0 OR p.longitude<>0)
                %s ORDER BY p.id
                """.formatted(vector, field(columns, "enrich_input_fp"), field(columns, "embedding_text_fp"), projection,
                external, field(columns, "tourapi_content_id"), eligibility))) {
            query.setString(1, country);
            query.setFetchSize(256);
            try (var rs = query.executeQuery()) {
                while (rs.next()) result.add(row(rs));
            }
        }
        return result;
    }

    private static String field(Set<String> columns, String name) {
        return columns.contains(name) ? "p." + name : "NULL::text";
    }

    private static Row row(ResultSet rs) throws Exception {
        var tags = rs.getArray(7);
        Place place = Place.builder().name(rs.getString(2)).nameKo(rs.getString(3)).category(rs.getString(4))
                .region(rs.getString(5)).country(rs.getString(6)).description(rs.getString(8))
                .tags(tags == null ? List.of() : Arrays.asList((String[]) tags.getArray())).build();
        Set<String> refs = new HashSet<>(Arrays.asList((String[]) rs.getArray(15).getArray()));
        if (rs.getString(16) != null) refs.add("fsq:" + rs.getString(16));
        if (rs.getString(17) != null) refs.add("tourapi:" + rs.getString(17));
        return new Row(rs.getLong(1), place, rs.getDouble(18), rs.getDouble(19), refs, JSON.readTree(rs.getString(14)),
                rs.getObject(9, OffsetDateTime.class),
                rs.getBoolean(10), rs.getString(11), rs.getString(12), rs.getString(13));
    }

    private static MapSqlParameterSource enrichment(Row from, Row to) {
        JsonNode fields = from.facts();
        List<String> slots = fields.path("recommended_time_slots").isArray()
                ? JSON.convertValue(fields.path("recommended_time_slots"), new TypeReference<List<String>>() {}) : List.of();
        return new MapSqlParameterSource().addValue("id", to.id())
                .addValue("tags", PlaceRepository.joinArray(from.place().getTags()))
                .addValue("description", from.place().getDescription()).addValue("slots", PlaceRepository.joinArray(slots))
                .addValue("duration", JSON.convertValue(fields.get("recommended_duration_minutes"), Integer.class))
                .addValue("fee", JSON.convertValue(to.facts().get("admission_fee"), Integer.class))
                .addValue("feeLocal", JSON.convertValue(to.facts().get("admission_fee_local"), Integer.class))
                .addValue("currency", to.facts().path("admission_currency").asText(null))
                .addValue("role", fields.path("place_role").asText(null)).addValue("cuisine", fields.path("cuisine").asText(null))
                .addValue("nameKo", from.place().getNameKo()).addValue("fame", JSON.convertValue(fields.get("traveler_fame"), Short.class))
                .addValue("enrichedAt", from.enrichedAt()).addValue("inputFp", from.inputFp())
                .addValue("name", to.place().getName()).addValue("category", to.place().getCategory())
                .addValue("region", to.place().getRegion()).addValue("country", to.place().getCountry());
    }

    private static void count(Map<String, Integer> counts, String reason) {
        counts.merge(reason, 1, Integer::sum);
    }

    private static void requireOne(int changed) {
        if (changed != 1) throw new IllegalStateException("verified destination changed during transfer");
    }
}
