package com.shg.trip.shgtrip.domain.planning.eval;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 입력 보강(Haiku) 없이 요청만으로 만든 초안 입력. 기록 재생과 LLM 없는 생성 흐름이 같은 규칙을 쓴다. */
final class UnenrichedInput {

    private UnenrichedInput() {
    }

    static VectorEnrichedInput of(ItineraryGenerateRequest r, Destinations destinations) {
        List<String> regions = new ArrayList<>();
        String country = "KR";
        for (String name : r.destination().split(",")) {
            Destination city = DomesticCities.find(name.trim()).or(() -> destinations.findByName(name.trim()))
                    .orElseThrow(() -> new IllegalArgumentException("모르는 여행지: " + name));
            regions.add(city.name());
            country = city.country();
        }
        List<PlaceRestriction> restrictions = r.restrictions() == null || r.restrictions().isEmpty() ? null
                : r.restrictions();
        return new VectorEnrichedInput(r.destination(), r.themes(), r.categories(),
                r.pace() == null ? "normal" : r.pace(), r.transportPref() == null ? "any" : r.transportPref(),
                r.budget() == null ? BigDecimal.valueOf(1_000_000) : r.budget(), r.startDate(), r.endDate(),
                r.description(), List.of(), r.destination(), country, regions, List.of(), Map.of(), null, null, null,
                null, Map.of(), VectorEnrichedInput.companionOf(r.companion()), r.partySize(), List.of(), restrictions);
    }
}
