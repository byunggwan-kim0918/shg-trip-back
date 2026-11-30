package com.shg.trip.shgtrip.domain.place.destination;

import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 여행지 사전(destinations) 조회. 일정 생성은 여전히 {@link Destinations}·{@link DomesticCities}로 도시를 정하고,
 * 이 사전은 그 목록 밖 이름이 준비 중인 곳인지, 이름만 아는 곳인지를 알리고 요청 수를 남기는 데 쓴다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DestinationCatalog {

    public enum Status { ACTIVE, PREPARING, CANDIDATE }

    /**
     * @param aliasKeys 이름·한국어 이름·별칭의 정확 키. 현지어 행정 이름(倉敷市·가평군)이 들어 있다
     */
    public record Entry(String key, String country, String kind, String name, String nameKo, Status status,
                        double lat, double lng, Double radiusKm, int population, List<String> aliasKeys) {
        public Entry {
            aliasKeys = aliasKeys == null ? List.of() : List.copyOf(aliasKeys);
        }

        public Entry(String key, String country, String kind, String name, String nameKo, Status status) {
            this(key, country, kind, name, nameKo, status, 0, 0, null, 0, List.of());
        }

        public String shownName() {
            return nameKo != null && !nameKo.isBlank() ? nameKo : name;
        }
    }

    private final JdbcTemplate jdbcTemplate;

    /**
     * 이름(한국어 이름·별칭 포함)이 정확 키로 같은 여행지. 같은 이름이 여럿이면 준비된 곳, 사람이 사는 곳, 인구가 많은 곳 순이다.
     * 조회가 실패하면 비어 있다(안내 문구만 기본값이 된다).
     *
     * @param country 비어 있지 않으면 그 나라 안에서만 찾는다
     */
    public Optional<Entry> lookup(String text, String country) {
        return matches(text, country, 1).stream().findFirst();
    }

    /**
     * {@link #lookup}과 같은 순서로 이름이 같은 여행지 여럿. 같은 이름의 마을이 나라 안에 여럿이라 좌표를 장소 주소로 확인할 때 쓴다.
     * 조회가 실패하면 비어 있다.
     */
    public List<Entry> matches(String text, String country, int limit) {
        String key = PlaceNames.exactKey(text);
        if (key.length() < 2) return List.of();
        boolean anyCountry = country == null || country.isBlank();
        try {
            return query(key, anyCountry, country, limit);
        } catch (RuntimeException e) {
            log.warn("여행지 사전 조회 실패({}): {}", text, e.getMessage());
            return List.of();
        }
    }

    private List<Entry> query(String key, boolean anyCountry, String country, int limit) {
        return jdbcTemplate.query("""
                SELECT destination_key, country, kind, name, name_ko, status, latitude, longitude, radius_km, population,
                       alias_keys
                FROM destinations
                WHERE alias_keys @> ARRAY[CAST(? AS text)] AND (? OR country = ?)
                ORDER BY CASE status WHEN 'ACTIVE' THEN 0 WHEN 'PREPARING' THEN 1 ELSE 2 END,
                         kind = 'town' DESC, population DESC, destination_key
                LIMIT ?
                """, (rs, i) -> new Entry(rs.getString("destination_key"), rs.getString("country"),
                rs.getString("kind"), rs.getString("name"), rs.getString("name_ko"),
                Status.valueOf(rs.getString("status")), rs.getDouble("latitude"), rs.getDouble("longitude"),
                rs.getObject("radius_km") == null ? null : rs.getDouble("radius_km"), rs.getInt("population"),
                aliasKeysOf(rs.getArray("alias_keys"))), key, anyCountry, anyCountry ? "" : country.trim(), limit);
    }

    private static List<String> aliasKeysOf(java.sql.Array array) throws java.sql.SQLException {
        if (array == null) return List.of();
        return java.util.Arrays.stream((String[]) array.getArray()).filter(java.util.Objects::nonNull).toList();
    }

    /** 생성 요청이 들어온 준비 전 여행지. 어느 후보부터 데이터를 모을지 정하는 근거다. */
    public void recordRequest(String destinationKey) {
        try {
            jdbcTemplate.update("""
                    UPDATE destinations SET requested_count = requested_count + 1, last_requested_at = now()
                    WHERE destination_key = ? AND status <> 'ACTIVE'""", destinationKey);
        } catch (RuntimeException e) {
            log.warn("여행지 요청 기록 실패({}): {}", destinationKey, e.getMessage());
        }
    }

    /** 사전에 넣을 이름 키. 이름·한국어 이름·별칭을 같은 규칙으로 만든다. */
    public static List<String> aliasKeys(String name, String nameKo, List<String> aliases) {
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        for (String n : new String[]{name, nameKo}) keys.add(PlaceNames.exactKey(n));
        if (aliases != null) aliases.forEach(a -> keys.add(PlaceNames.exactKey(a)));
        keys.removeIf(k -> k.length() < 2);
        return List.copyOf(keys);
    }
}
