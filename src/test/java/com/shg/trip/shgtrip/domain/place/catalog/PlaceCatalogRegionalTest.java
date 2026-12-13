package com.shg.trip.shgtrip.domain.place.catalog;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PlaceCatalogRegionalTest {
    @TempDir
    Path temporary;

    @Test
    void regionalLookupUsesCountryRoleEligibilityAndCoordinatesEvenAcrossDateLine() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:duckdb:");
             var statement = connection.createStatement()) {
            statement.execute("""
                    COPY (
                        SELECT name, name AS name_key, NULL::VARCHAR AS name_ko, NULL::VARCHAR AS name_ko_key,
                               name AS address, lat AS latitude, lng AS longitude, 'Food > Restaurant' AS category,
                               region, country, 'overture' AS source, NULL::VARCHAR AS fsq_place_id,
                               NULL::VARCHAR AS wikidata_id, NULL::INTEGER AS wikidata_sitelinks,
                               role AS place_role, NULL::VARCHAR AS cuisine, NULL::VARCHAR AS description,
                               []::VARCHAR[] AS tags, NULL::VARCHAR AS embedding, state AS listing_state
                        FROM (VALUES
                            ('Exact', 'Example', 'FJ', 'MEAL', 'eligible', -17.0, 179.92),
                            ('Alias', 'Province', 'FJ', 'MEAL', 'eligible', -17.0, -179.99),
                            ('Other country', 'Example', 'TO', 'MEAL', 'eligible', -17.0, 179.90),
                            ('Not eligible', 'Example', 'FJ', 'policy', 'review', -17.0, 179.91),
                            ('Wrong role', 'Example', 'FJ', 'LODGING', 'eligible', -17.0, 179.91),
                            ('Outside radius', 'Example', 'FJ', 'MEAL', 'eligible', -17.7, 179.92)
                        ) AS sample(name, region, country, role, state, lat, lng)
                    ) TO '%s' (FORMAT parquet)
                    """.formatted(temporary.resolve("sample.parquet")));
        }
        var area = area("FJ", "Example", -17.0, 179.9, 30);
        try (var catalog = new PlaceCatalog(temporary.toString())) {
            assertThat(catalog.regionalCandidates(area, List.of("MEAL"), 30))
                    .extracting(CatalogPlace::name).containsExactly("Exact", "Alias");
            assertThat(catalog.regionalCandidates(area, List.of("MEAL"), 1))
                    .extracting(CatalogPlace::name).containsExactly("Exact");
        }
        try (var catalog = new PlaceCatalog(temporary.toString())) {
            assertThat(catalog.regionalCandidates(area("FJ", "Example", -17.0, 179.9, 0), List.of("MEAL"), 30))
                    .extracting(CatalogPlace::name).containsExactly("Exact", "Outside radius");
        }
        try (var outdated = new PlaceCatalog(temporary.toString(), () -> Set.of("FJ"))) {
            assertThat(outdated.regionalCandidates(area, List.of("MEAL"), 30)).isEmpty();
        }
    }

    @Test
    void recoveryUsesOnlyMissingRolesAndTheLodgingDestination() {
        var catalog = mock(PlaceCatalog.class);
        var promoter = mock(PlaceCatalogPromoter.class);
        var main = area("JP", "Main", 35.0, 135.0, 15);
        var stay = area("JP", "Stay", 35.1, 135.0, 15);
        var lodging = mock(CatalogPlace.class);
        when(catalog.enabled()).thenReturn(true);
        when(catalog.regionalCandidates(stay, List.of("LODGING"), 30)).thenReturn(List.of(lodging));
        when(lodging.region()).thenReturn("Stay");
        when(promoter.promoteMissing(eq(lodging), any())).thenReturn(Optional.of(Place.builder().id(42L).build()));
        var recovery = new CatalogRegionalRecovery(catalog, promoter, mock(PlaceFactsReader.class),
                new Destinations(List.of(main, stay)));
        assertThat(recovery.recover(List.of(main), List.of(stay), Map.of("LODGING", 1)))
                .extracting(Place::getId).containsExactly(42L);
        verify(catalog, never()).regionalCandidates(eq(main), anyList(), anyInt());
    }

    @Test
    void sameVenueIsNotCountedTwiceButDistinctBranchesStaySeparate() {
        var burger = row("프랭크버거 강릉역점", 128.9002938);
        assertThat(CatalogRegionalRecovery.sameCandidate(
                burger, row("프랭크버거 강릉역점 Frank Burger", 128.90036884), "MEAL")).isTrue();
        assertThat(CatalogRegionalRecovery.sameCandidate(
                burger, row("프랭크버거 강릉역점 Frank Burger", 128.904), "MEAL")).isFalse();
        assertThat(CatalogRegionalRecovery.sameCandidate(
                row("강릉올림픽파크", 128.89707865), row("강릉 올림픽파크", 128.89902592), "SIGHT")).isTrue();
    }

    private static CatalogPlace row(String name, double lng) {
        return new CatalogPlace(name, null, "", 37.7639, lng, null, "Gangneung", "KR",
                "overture", null, null, null, null, null, null, List.of(), null);
    }

    private static Destination area(String country, String region, double lat, double lng, double radius) {
        return new Destination(country, region, region, lat, lng, radius, "city", null, List.of(), List.of());
    }
}
