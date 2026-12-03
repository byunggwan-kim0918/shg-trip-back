package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SavedTripRevisionTest {
    @Test
    void checksKeptAndExcludedVisitsAgainstTheSameRepresentative() {
        LocalDate arrival = LocalDate.of(2027, 5, 17);
        Place alias = mock(Place.class);
        when(alias.getId()).thenReturn(43L);
        when(alias.samePlaceRepresentativeId()).thenReturn(31L);
        ItineraryStep step = mock(ItineraryStep.class);
        when(step.getPlace()).thenReturn(alias);
        when(step.getDayNumber()).thenReturn(1);
        Itinerary proposal = mock(Itinerary.class);
        when(proposal.getStartDate()).thenReturn(arrival);
        when(proposal.getSteps()).thenReturn(List.of(step));

        var chosen = new SavedTripRevision.Visit(arrival, 31L, "Lake", "14:00", true);
        assertThat(new SavedTripRevision(1, 2, List.of(chosen), Map.of()).preservesChoices(proposal)).isTrue();
        assertThat(new SavedTripRevision(1, 2, List.of(), Map.of(31L, "Lake")).preservesChoices(proposal)).isFalse();
    }
}
