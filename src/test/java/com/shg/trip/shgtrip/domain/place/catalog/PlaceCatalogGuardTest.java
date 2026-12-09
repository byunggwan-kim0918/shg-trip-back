package com.shg.trip.shgtrip.domain.place.catalog;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PlaceCatalogGuardTest {
    @Test
    void changedVersionAndRollbackIsolateOnlyAffectedCountry() {
        var kr = new PlaceCatalogRelease.Pin("KR", 1, "a".repeat(64), "old");
        var changed = new PlaceCatalogRelease.Pin("KR", 1, kr.sha256(), "new");
        var jp = new PlaceCatalogRelease.Pin("JP", 1, "b".repeat(64), "jp");
        assertThat(PlaceCatalogConfig.outdated(List.of(jp, kr), List.of(changed, jp))).containsExactly("KR");
        assertThat(PlaceCatalogConfig.outdated(List.of(kr), List.of())).containsExactly("KR");
        assertThat(PlaceCatalogConfig.outdated(List.of(), List.of(kr))).containsExactly("KR");
        assertThat(PlaceCatalogConfig.outdated(List.of(jp), List.of(jp))).isEmpty();
    }

    @Test
    void lockedCountryOrStaleCatalogCannotPromoteOrEnrich() {
        var jdbc = mock(NamedParameterJdbcTemplate.class);
        var catalog = mock(PlaceCatalog.class);
        var candidate = mock(CatalogPlace.class);
        when(candidate.country()).thenReturn("KR");
        var promoter = new PlaceCatalogPromoter(null, catalog, jdbc, null);
        when(jdbc.queryForObject(anyString(), eq(Map.of("cycle", "place-cycle:KR")), eq(Boolean.class)))
                .thenReturn(false, true);
        assertThat(promoter.promote(candidate)).isEmpty();
        verifyNoInteractions(catalog);
        assertThat(promoter.promote(candidate)).isEmpty();
        verify(catalog).current("KR");
    }
}
