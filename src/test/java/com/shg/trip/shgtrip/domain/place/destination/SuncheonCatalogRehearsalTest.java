package com.shg.trip.shgtrip.domain.place.destination;

import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog;
import com.shg.trip.shgtrip.domain.place.catalog.CatalogPlace;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalogPromoter;
import com.shg.trip.shgtrip.domain.place.enrich.PromotedPlaceEnricher;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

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

    @Test
    void reviewedTourApiIdWinsAgainstAnActiveSameAddressCandidate() throws Exception {
        String port = System.getenv("PHASE6_PLACE_TEST_PORT");
        assumeTrue(port != null && port.matches("[0-9]{1,5}"));
        try (var conn = localFixture(port).getConnection(); var catalog = new PlaceCatalog("")) {
            var data = new SingleConnectionDataSource(conn, true);
            var jdbc = new JdbcTemplate(data);
            jdbc.execute("""
                CREATE TEMP TABLE places(id bigint,country text,active boolean,merged_into_id bigint,
                    name text,address text,source text,latitude numeric,longitude numeric,
                    deactivated_reason text,fsq_place_id text,tourapi_content_id text);
                CREATE TEMP TABLE place_source_refs(source text,source_record_id text,place_id bigint,
                    PRIMARY KEY(source,source_record_id));
                CREATE TEMP TABLE place_catalog_releases(country text,physical_receipt jsonb);
                INSERT INTO places(id,country,active,name,address,source,latitude,longitude,tourapi_content_id)
                VALUES (100,'KR',true,'Name','Address','wikidata',37,127,NULL),
                       (102,'KR',true,'Name','Address','wikidata',37,127,'41');
                INSERT INTO place_catalog_releases VALUES
                    ('KR','{"mapping_resolved_refs":{"tourapi:41":102},"mapping_held_ids":[100]}');
                """);
            var candidate = mock(CatalogPlace.class);
            when(candidate.country()).thenReturn("KR");
            when(candidate.name()).thenReturn("Name");
            when(candidate.address()).thenReturn("Address");
            when(candidate.source()).thenReturn("wikidata");
            when(candidate.latitude()).thenReturn(37d);
            when(candidate.longitude()).thenReturn(127d);
            when(candidate.sourceRefs()).thenReturn(List.of("tourapi:41"));
            var repository = mock(PlaceRepository.class);
            when(repository.findById(102L)).thenReturn(Optional.empty());
            var enricher = mock(PromotedPlaceEnricher.class);
            new PlaceCatalogPromoter(repository, catalog, new NamedParameterJdbcTemplate(data), enricher).promote(candidate);
            verify(repository).findById(102L);
            verify(enricher).request(102L);
            assertThat(jdbc.queryForObject("SELECT place_id FROM place_source_refs WHERE source_record_id='41'",
                    Long.class)).isEqualTo(102L);
        }
    }

    private static DriverManagerDataSource localFixture(String port) {
        return new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + port + "/trip_suncheon_catalog_test", "fixture", "local-test-only");
    }
}
