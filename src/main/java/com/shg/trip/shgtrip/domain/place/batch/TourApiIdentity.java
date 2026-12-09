package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.shg.trip.shgtrip.domain.place.catalog.TourApiSourceHolds;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class TourApiIdentity {

    static final String WITH_SOURCE = "tourapi-with";

    enum Status { LINKED, NEW_CANDIDATE, DUPLICATE_REVIEW, PART_OR_BRANCH, HOLD, SOURCE_HIDDEN }

    record Decision(Status status, Long placeId, List<Long> candidates, String reason) {}

    record Source(String id, String name, String address, String phone, String website,
                  double lat, double lon, int type, String modified, boolean listed) {
        static Source from(JsonNode list, JsonNode common) {
            return new Source(pick(common, list, "contentid"), pick(common, list, "title"),
                    pick(common, list, "addr1"), pick(common, list, "tel"), pick(common, list, "homepage"),
                    number(common, list, "mapy"), number(common, list, "mapx"),
                    (int) number(common, list, "contenttypeid"), list.path("modifiedtime").asText(common.path("modifiedtime").asText("")),
                    !"0".equals(list.path("showflag").asText()));
        }

        boolean geocoded() {
            return Double.isFinite(lat) && Double.isFinite(lon) && lat >= 32.5 && lat <= 40 && lon >= 123 && lon <= 133;
        }

        private static String pick(JsonNode first, JsonNode second, String name) {
            String primary = first.path(name).asText("").strip();
            return primary.isEmpty() ? second.path(name).asText("").strip() : primary;
        }

        private static double number(JsonNode first, JsonNode second, String key) {
            return first.path(key).asDouble(second.path(key).asDouble(0));
        }
    }

    private record Candidate(long id, String name, String nameKo, String address, String phone,
                             String website, double lat, double lon, boolean active, boolean idLink,
                             boolean alias) {}

    private final NamedParameterJdbcTemplate jdbc;

    TourApiIdentity(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static boolean sameAcrossServices(Source korean, Source access) {
        return korean.id().equals(access.id()) && korean.type() > 0 && korean.type() == access.type()
                && !PlaceNames.exactKey(korean.name()).isBlank()
                && PlaceNames.exactKey(korean.name()).equals(PlaceNames.exactKey(access.name()))
                && korean.geocoded() && access.geocoded() && distance(korean, access.lat(), access.lon()) <= 150
                && (sameAddress(korean.address(), access.address()) || samePhone(korean.phone(), access.phone()));
    }

    Decision resolve(Source source, boolean accessible, boolean sharedIdVerified) {
        if (!source.listed()) return new Decision(Status.SOURCE_HIDDEN, null, List.of(), "provider_showflag_0");
        if (!source.id().matches("[0-9]{1,20}") || !source.geocoded() || PlaceNames.exactKey(source.name()).length() < 2) {
            return new Decision(Status.HOLD, null, List.of(), "insufficient_identity");
        }
        if (TourApiSourceHolds.contains(jdbc, source.id())) {
            return new Decision(Status.HOLD, null, List.of(), "catalog_source_hold");
        }
        var strong = new ArrayList<Candidate>();
        var seen = new ArrayList<Long>();
        boolean suspicious = false;
        boolean partial = false;
        String key = PlaceNames.exactKey(source.name());

        for (Candidate row : candidates(source, accessible, sharedIdVerified)) {
            seen.add(row.id());
            String candidateKey = PlaceNames.exactKey(row.name());
            boolean sameName = candidateKey.equals(key) || PlaceNames.exactKey(row.nameKo()).equals(key) || row.alias();
            double meters = distance(source, row.lat(), row.lon());
            boolean address = sameAddress(row.address(), source.address());
            boolean phone = samePhone(row.phone(), source.phone());
            boolean company = sameHost(row.website(), source.website());
            boolean knownGeometry = row.lat() >= 32.5 && row.lat() <= 40 && row.lon() >= 123 && row.lon() <= 133;
            if (row.idLink()) {
                // 기존 식별자라도 장소가 이동했거나 연결이 틀렸을 수 있다.
                if (row.active() && sameName && knownGeometry && meters <= 500
                        && (address || phone || meters <= 70)) strong.add(row);
                else suspicious = true;
            } else if (row.active() && sameName && meters <= 250 && (address || phone || (company && meters <= 60))) {
                strong.add(row);
            } else if (sameName || address || phone) {
                suspicious = true;
            } else if (meters <= 200 && (candidateKey.length() >= 3 && candidateKey.contains(key)
                    || candidateKey.length() >= 3 && key.contains(candidateKey))) {
                partial = true;
            }
        }
        if (strong.size() > 1) return new Decision(Status.DUPLICATE_REVIEW, null, strong.stream().map(Candidate::id).toList(), "multiple_canonical_matches");
        if (strong.size() == 1 && !suspicious) {
            Candidate found = strong.getFirst();
            return new Decision(Status.LINKED, found.id(), List.copyOf(seen), found.idLink() ? "source_id_with_identity" : "name_and_location_with_independent_evidence");
        }
        if (suspicious || !strong.isEmpty()) return new Decision(Status.HOLD, null, List.copyOf(seen), "conflicting_or_incomplete_identity");
        if (partial) return new Decision(Status.PART_OR_BRANCH, null, List.copyOf(seen), "nearby_parent_or_branch_review");
        return source.address().isBlank() || source.type() == 15 || source.type() == 25
                ? new Decision(Status.HOLD, null, List.copyOf(seen), "missing_street_address_or_non_place_type")
                : new Decision(Status.NEW_CANDIDATE, null, List.of(), "new_catalog_review_candidate");
    }

    private List<Candidate> candidates(Source source, boolean access, boolean sharedIdVerified) {
        var args = new MapSqlParameterSource("id", source.id()).addValue("lat", source.lat()).addValue("lon", source.lon())
                .addValue("key", PlaceNames.exactKey(source.name())).addValue("source", access ? WITH_SOURCE : "tourapi")
                .addValue("koreanId", !access || sharedIdVerified);
        return jdbc.query("""
                WITH candidates AS (
                    SELECT p.id, true AS linked FROM places p WHERE :koreanId AND p.tourapi_content_id = :id
                    UNION ALL
                    SELECT r.place_id, true FROM place_source_refs r
                     WHERE r.source = :source AND r.source_record_id = :id
                    UNION ALL
                    SELECT p.id, false FROM places p
                     WHERE p.country = 'KR' AND p.latitude BETWEEN :lat - 0.011 AND :lat + 0.011
                       AND p.longitude BETWEEN :lon - 0.014 AND :lon + 0.014
                       AND (place_name_key(p.name) = :key OR place_name_key(p.name_ko) = :key
                            OR (abs(p.latitude - :lat) < 0.002 AND abs(p.longitude - :lon) < 0.002
                                AND (position(:key in place_name_key(p.name)) > 0 OR position(place_name_key(p.name) in :key) > 0)))
                    UNION ALL
                    SELECT a.place_id, false FROM place_search_aliases a JOIN places p ON p.id = a.place_id
                     WHERE a.name_key = :key AND p.latitude BETWEEN :lat - 0.011 AND :lat + 0.011
                       AND p.longitude BETWEEN :lon - 0.014 AND :lon + 0.014
                ), representatives AS (
                    SELECT CASE WHEN p.merge_relation = 'SAME' THEN p.merged_into_id ELSE p.id END AS id,
                           bool_or(c.linked) AS linked
                      FROM candidates c JOIN places p ON p.id = c.id GROUP BY 1
                )
                SELECT p.id, p.name, p.name_ko, p.address, p.phone, p.website_url,
                       p.latitude, p.longitude, p.active, r.linked,
                       EXISTS (SELECT 1 FROM place_search_aliases a WHERE a.place_id = p.id AND a.name_key = :key)
                  FROM representatives r JOIN places p ON p.id = r.id
                 WHERE p.country = 'KR' AND p.merged_into_id IS NULL ORDER BY p.id
                """, args, (rs, row) -> new Candidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getDouble(7), rs.getDouble(8), rs.getBoolean(9),
                rs.getBoolean(10), rs.getBoolean(11)));
    }

    private static double distance(Source source, double lat, double lon) {
        return GeoUtils.haversine(source.lat(), source.lon(), lat, lon) * 1000;
    }

    private static boolean sameAddress(String a, String b) {
        String ka = PlaceNames.exactKey(a);
        String kb = PlaceNames.exactKey(b);
        return Math.min(ka.length(), kb.length()) >= 8
                && (ka.equals(kb) || ka.endsWith(kb) || kb.endsWith(ka));
    }

    private static boolean samePhone(String a, String b) {
        String ka = a == null ? "" : a.replaceAll("[^0-9]", "");
        String kb = b == null ? "" : b.replaceAll("[^0-9]", "");
        return Math.min(ka.length(), kb.length()) >= 9 && (ka.equals(kb) || ka.endsWith(kb) || kb.endsWith(ka));
    }

    private static boolean sameHost(String a, String b) {
        String left = host(a);
        return left != null && left.equals(host(b));
    }

    private static String host(String value) {
        if (value == null) return null;
        var match = java.util.regex.Pattern.compile("https?://[^\"'<>\\s]+").matcher(value);
        if (!match.find()) return null;
        try {
            String host = URI.create(match.group()).getHost();
            if (host == null) return null;
            host = host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
            return host.endsWith("visitkorea.or.kr") || host.endsWith("naver.com") || host.endsWith("kakao.com") ? null : host;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
