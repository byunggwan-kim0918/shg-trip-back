package com.shg.trip.shgtrip.domain.place.catalog;

import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public final class TourApiSourceHolds {
    private TourApiSourceHolds() {}

    public static boolean contains(NamedParameterJdbcTemplate jdbc, String contentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM place_catalog_releases r WHERE r.country='KR'
                  AND to_jsonb(r)->'physical_receipt'->'held_tourapi_keys' @>
                      jsonb_build_array(CAST(:contentId AS text)))
                """, Map.of("contentId", contentId), Boolean.class));
    }

    public static boolean containsRef(NamedParameterJdbcTemplate jdbc, String ref) {
        int separator = ref.indexOf(':');
        if (separator < 0) return false;
        String source = ref.substring(0, separator);
        return (source.equals("tourapi") || source.equals("tourapi-with"))
                && contains(jdbc, ref.substring(separator + 1));
    }
}
