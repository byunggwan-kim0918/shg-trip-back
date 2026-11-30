package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.DestinationCatalog;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 일정을 만들어 주는 국가. 한국은 늘 포함한다. 장소 적재·검증을 마친 나라만 넣는다. 덜 적재된 나라로 만들면
 * 후보가 성겨 같은 장소만 도는 일정이 나온다.
 */
@Component
public class PlanningCountries {

    private static final int DICTIONARY_MATCHES = 8;

    private final List<String> enabled;
    private final Destinations destinations;
    private final DestinationCatalog catalog;

    /** @param catalog 여행지 사전. null이면 목록에 없는 이름을 국내로 본다 */
    public PlanningCountries(@Value("${planning.enabled-countries:KR,JP}") List<String> enabled,
                             Destinations destinations, DestinationCatalog catalog) {
        this.enabled = enabled.stream().map(String::trim).filter(c -> !c.isEmpty()).toList();
        this.destinations = destinations;
        this.catalog = catalog;
    }

    /** 국가를 모르면(enrich 실패로 legacy 경로) 막지 않는다. */
    public boolean isEnabled(String country) {
        if (country == null || country.isBlank() || "KR".equalsIgnoreCase(country.trim())) return true;
        return enabled.stream().anyMatch(c -> c.equalsIgnoreCase(country.trim()));
    }

    public String notEnabledMessage(String country) {
        String names = enabled.stream().map(Destinations::countryNameKo).distinct().collect(Collectors.joining("·"));
        String name = Destinations.countryNameKo(country);
        String subject = name.equals(country) ? "이 여행지는" : name + " 여행지는";
        return subject + " 아직 준비 중이에요. 지금은 " + names + " 여행지로 일정을 만들 수 있어요.";
    }

    /** 여행지 이름의 나라. 해외 목록·여행지 사전에 없으면 국내로 보고, 이름이 없으면 null이다. */
    public String countryOf(String destination) {
        return countryOf(destination, List.of());
    }

    /**
     * 여행지가 묶음 이름("홋카이도")이라 목록에 없으면 들를 지역의 나라로 본다. 묶음 이름만 보면 해외 여행이 국내가 되어
     * 해외 운전·항공편 질문이 꺼진다.
     */
    public String countryOf(String destination, List<String> visitAreas) {
        if (destination == null || destination.isBlank()) return null;
        return destinations.resolve(destination).map(Destination::country)
                .or(() -> visitAreas.stream().map(a -> destinations.resolveArea(a, null)).flatMap(Optional::stream)
                        .map(Destination::country).findFirst())
                .or(() -> DomesticCities.find(destination).map(Destination::country))
                .or(() -> dictionaryCountry(destination))
                .orElse("KR");
    }

    /** 사전에 같은 이름이 나라 여럿에 있으면 국내를 먼저 본다. 국내 마을이 다른 나라로 판정되면 해외 질문이 나온다. */
    private Optional<String> dictionaryCountry(String destination) {
        if (catalog == null) return Optional.empty();
        List<DestinationCatalog.Entry> found = catalog.matches(destination, null, DICTIONARY_MATCHES);
        if (found.stream().anyMatch(e -> "KR".equals(e.country()))) return Optional.of("KR");
        return found.stream().findFirst().map(DestinationCatalog.Entry::country);
    }

    /**
     * 사용자가 말한 여행지가 열지 않은 나라의 목록 여행지면 안내 문구. 목록에 없는 이름은 나라를 알 수 없어
     * 생성 단계의 국가 확인이 막는다.
     */
    public Optional<String> closedDestinationMessage(String destination) {
        return closedDestinationMessage(destination, List.of());
    }

    /** 묶음 여행지("방콕·푸켓")는 들를 지역의 나라로 본다. */
    public Optional<String> closedDestinationMessage(String destination, List<String> visitAreas) {
        return destinations.resolve(destination).map(Destination::country)
                .or(() -> visitAreas.stream().map(a -> destinations.resolveArea(a, null)).flatMap(Optional::stream)
                        .map(Destination::country).findFirst())
                .filter(country -> !isEnabled(country))
                .map(this::notEnabledMessage);
    }
}
