package com.shg.trip.shgtrip.domain.place.destination;

import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SuncheonCatalogRehearsalTest {
    @Test
    void pinnedKoreanParquetResolvesSuncheonWhenDatabaseAndDictionaryAreEmpty() throws Exception {
        String folder = System.getenv("PHASE6_PARQUET_FIXTURE");
        String port = System.getenv("PHASE6_PLACE_TEST_PORT");
        assumeTrue(folder != null && port != null && port.matches("[0-9]{1,5}"));
        var digest = MessageDigest.getInstance("SHA-256");
        try (var stream = new java.security.DigestInputStream(Files.newInputStream(Path.of(folder, "kr.parquet")), digest)) {
            stream.transferTo(java.io.OutputStream.nullOutputStream());
        }
        assertThat(HexFormat.of().formatHex(digest.digest()))
                .isEqualTo("8c9d37ba9d7557bf373afdafe1cc9c64b7256152fe7541260bac5ac38c58da98");
        var data = localFixture(port);
        var jdbc = new JdbcTemplate(data);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM places", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM destinations", Integer.class)).isZero();
        var dictionary = new DestinationCatalog(jdbc);
        try (var empty = new PlaceCatalog(""); var korean = new PlaceCatalog(folder)) {
            assertThat(new TownResolver(dictionary, data, empty).resolveRegion("순천", "KR")).isEmpty();
            assertThat(new TownResolver(dictionary, data, korean).resolveRegion("순천", "KR"))
                    .hasValueSatisfying(city -> {
                        assertThat(city.country()).isEqualTo("KR");
                        assertThat(city.lat()).isBetween(34.8, 35.1);
                        assertThat(city.lng()).isBetween(127.3, 127.7);
                    });
        }
    }

    private static DriverManagerDataSource localFixture(String port) {
        return new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + port + "/trip_suncheon_catalog_test", "fixture", "local-test-only");
    }
}
