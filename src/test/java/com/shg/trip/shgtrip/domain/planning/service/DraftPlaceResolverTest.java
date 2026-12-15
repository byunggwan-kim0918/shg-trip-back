package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames.Match;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DraftPlaceResolverTest {

    @Test
    void stationUsesLiveTransitIdentityEvenWhenTheFormerStationIsCloser() {
        var repo = mock(PlaceRepository.class);
        var destinations = Destinations.fromClasspath();
        var resolver = new DraftPlaceResolver(repo, destinations, new PlaceCatalog(""), null);
        var regions = List.of("Sapporo");
        var former = Place.builder().id(11L).name("旧札幌駅").nameKo("삿포로역").region("Sapporo")
                .placeRole("TRANSIT").latitude(BigDecimal.valueOf(43.060)).longitude(BigDecimal.valueOf(141.350)).build();
        var station = Place.builder().id(12L).name("札幌駅").nameKo("삿포로역").region("Sapporo")
                .placeRole("TRANSIT").latitude(BigDecimal.valueOf(43.069)).longitude(BigDecimal.valueOf(141.350)).build();
        when(repo.findActiveByCompactName("삿포로역", 4, regions, List.of("TRANSIT")))
                .thenReturn(List.of(former, station)).thenReturn(List.of(former));
        var coordinates = new double[]{43.060, 141.350};

        var city = destinations.find("Sapporo").orElseThrow();
        assertThat(new TripHubs(resolver, repo, destinations).named("삿포로역", List.of(city), regions)).isEqualTo(station);
        assertThat(resolver.resolve("삿포로역", "transit", regions, regions, coordinates).place()).isNull();
        assertThat(DraftPlaceResolver.hubName("옛 삿포로역", "sight")).isFalse();
    }

    @Test
    void railServiceSuffixIsAnAliasButTheBusStopIsASeparatePlace() {
        var repo = mock(PlaceRepository.class);
        var destinations = Destinations.fromClasspath();
        var resolver = new DraftPlaceResolver(repo, destinations, new PlaceCatalog(""), null);
        var regions = List.of("Gyeongju");
        var stop = Place.builder().id(21L).name("신경주역 버스 승강장").region("Gyeongju").placeRole("TRANSIT")
                .category("Travel and Transportation > Transport Hub > Bus Station")
                .latitude(BigDecimal.valueOf(35.7987)).longitude(BigDecimal.valueOf(129.1399)).build();
        var station = Place.builder().id(22L).name("신경주역 KTX/SRT").region("Gyeongju").placeRole("TRANSIT")
                .category("Travel and Transportation > Transport Hub > Rail Station")
                .latitude(BigDecimal.valueOf(35.7983)).longitude(BigDecimal.valueOf(129.1391)).build();
        when(repo.findActiveByCompactName("신경주역", 4, regions, List.of("TRANSIT")))
                .thenReturn(List.of(stop, station));

        var matched = resolver.resolve("신경주역", "transit", regions, List.of("경주"), new double[]{35.799, 129.139});

        assertThat(matched.place()).isEqualTo(station);
        assertThat(matched.match()).isEqualTo(Match.ALIAS);
    }

    @Test
    void stationWithOperatorAliasWinsOverNumberedBusStop() {
        PlaceRepository repo = mock(PlaceRepository.class);
        var resolver = new DraftPlaceResolver(repo, Destinations.fromClasspath(), new PlaceCatalog(""), null);
        var regions = List.of("region");
        Place bus = Place.builder().id(31L).name("중앙역 (12345)").placeRole("TRANSIT").category("Bus Station")
                .latitude(BigDecimal.ONE).longitude(BigDecimal.ONE).build();
        Place rail = Place.builder().id(32L).name("중앙역 TGV/Operator").placeRole("TRANSIT").category("Rail Station")
                .latitude(BigDecimal.ONE).longitude(BigDecimal.ONE).build();
        when(repo.findActiveByCompactName("중앙역", 3, regions, List.of("TRANSIT"))).thenReturn(List.of(bus, rail));
        assertThat(resolver.resolve("중앙역", "transit", regions, List.of(), null).place()).isEqualTo(rail);
        when(repo.findActiveByCompactName("중앙역", 3, regions, List.of("TRANSIT"))).thenReturn(List.of(bus));
        assertThat(resolver.resolve("중앙역", "transit", regions, List.of(), null).place()).isNull();
    }

    @Test
    @DisplayName("목록 밖 광역 지역 값은 앞의 나라 코드로 해외인지 본다. 국내 지역 값·국내 접두어는 해외가 아니다")
    void overseasFromRegionPrefix() {
        DraftPlaceResolver resolver = new DraftPlaceResolver(org.mockito.Mockito.mock(
                com.shg.trip.shgtrip.domain.place.repository.PlaceRepository.class),
                com.shg.trip.shgtrip.domain.place.destination.Destinations.fromClasspath(),
                new com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog(""), null);
        assertThat(resolver.overseas(List.of("JP:adm1:31"))).isTrue();
        assertThat(resolver.overseas(List.of("Gangwon", "Sokcho"))).isFalse();
        assertThat(resolver.overseas(List.of("KR:adm1:11"))).isFalse();
        assertThat(resolver.overseas(List.of("Kyoto"))).isTrue();
    }

    @Test
    @DisplayName("도시 이름을 붙인 채, 뗀 채, 꾸밈말을 뗀 채, 마지막 낱말 순으로 찾는다")
    void queryVariantsOrder() {
        assertThat(DraftPlaceResolver.queryVariants("수원화성 화서문", List.of("수원")))
                .containsExactly("수원화성화서문", "화성화서문", "화서문");
        assertThat(DraftPlaceResolver.queryVariants("수성못 야경 산책", List.of("대구")))
                .containsSequence("수성못야경산책", "수성못야경", "수성못");
        assertThat(DraftPlaceResolver.queryVariants("전주남부시장 야시장", List.of("전주")))
                .contains("전주남부시장", "남부시장");
    }

    @Test
    @DisplayName("첫 낱말만으로는 찾지 않는다")
    void neverFallsBackToFirstWord() {
        assertThat(DraftPlaceResolver.queryVariants("동명동 카페거리", List.of("광주"))).doesNotContain("동명동");
    }

    @Test
    @DisplayName("질의 가운데 꾸밈말을 뺀 이름은 같은 곳으로 본다")
    void dropsInfix() {
        assertThat(DraftPlaceResolver.dropsInfix("대인시장", "대인예술시장")).isTrue();
        assertThat(DraftPlaceResolver.dropsInfix("대인시장", "대인시장")).isFalse();
        assertThat(DraftPlaceResolver.dropsInfix("남부시장", "대인예술시장")).isFalse();
        assertThat(DraftPlaceResolver.dropsInfix("대인장", "대인예술시장")).isFalse();
    }

    @Test
    @DisplayName("같은 이름 > 앞부분·담음 > 질의가 이름을 담음 순이다")
    void tiers() {
        assertThat(DraftPlaceResolver.tier("해운대해수욕장", "해운대해수욕장")).isZero();
        assertThat(DraftPlaceResolver.tier("감천문화마을희망의메시지", "감천문화마을")).isEqualTo(1);
        assertThat(DraftPlaceResolver.tier("부산자갈치시장", "자갈치시장")).isEqualTo(2);
        assertThat(DraftPlaceResolver.tier("남산", "남산서울타워")).isEqualTo(4);
    }

    @Test
    void similarNameCannotSubstituteForRequestedSightAndExactAliasCanRecoverIt() {
        var repo = mock(PlaceRepository.class);
        var resolver = new DraftPlaceResolver(repo, Destinations.fromClasspath(), new PlaceCatalog(""), null);
        var regions = List.of("Kyoto");
        var bath = Place.builder().id(41L).name("静園湯").nameKo("고요정원탕").region("Kyoto")
                .placeRole("ACTIVITY").category("Landmarks and Outdoors > Hot Spring")
                .latitude(BigDecimal.ONE).longitude(BigDecimal.ONE).build();
        var garden = Place.builder().id(42L).name("静園").nameKo("고요정원").region("Kyoto")
                .placeRole("SIGHT").category("Landmarks and Outdoors > Garden")
                .latitude(BigDecimal.TEN).longitude(BigDecimal.TEN).build();
        when(repo.findActiveByCompactName(org.mockito.ArgumentMatchers.eq("고요정원"),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.eq(regions),
                org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of(bath));
        double[] near = {1, 1};
        assertThat(resolver.resolveNamed("고요정원", List.of(), "sight", regions, List.of(), near).place()).isNull();
        when(repo.findActiveByCompactName(org.mockito.ArgumentMatchers.eq("고요정원"),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.eq(regions),
                org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of(bath, garden));
        assertThat(resolver.resolveNamed("고요정원", List.of(), "sight", regions, List.of(), near).place())
                .isEqualTo(garden);
    }

    @Test
    void requiredVisitCanUseAUniqueCityQualifiedNameButNotAnAmbiguousBranch() {
        var repo = mock(PlaceRepository.class);
        var resolver = new DraftPlaceResolver(repo, Destinations.fromClasspath(), new PlaceCatalog(""), null);
        var regions = List.of("Gangneung");
        var market = Place.builder().id(41L).country("KR").name("강릉중앙시장").region("Gangneung")
                .category("Market").placeRole("SIGHT").latitude(BigDecimal.valueOf(37.75)).longitude(BigDecimal.valueOf(128.9)).build();
        var other = Place.builder().id(42L).country("KR").name("강릉중앙시장").region("Gangneung")
                .category("Market").placeRole("SIGHT").latitude(BigDecimal.valueOf(37.76)).longitude(BigDecimal.valueOf(128.9)).build();
        when(repo.findActiveByCompactName(org.mockito.ArgumentMatchers.eq("강릉중앙시장"), org.mockito.ArgumentMatchers.eq(6),
                org.mockito.ArgumentMatchers.eq(regions), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(List.of(market)).thenReturn(List.of(market, other));
        assertThat(resolver.requiredVisit("중앙시장", "sight", regions, List.of("강릉"))).isEqualTo(market);
        assertThat(resolver.requiredVisit("중앙시장", "sight", regions, List.of("강릉"))).isNull();
        assertThat(resolver.requiredVisit("중앙시장", "sight", regions, List.of("강릉", "이웃도시"))).isNull();
    }

    @Test
    void requiredNameNeedsOneRepresentativeInTheRequestedRegionEvenAcrossTheStreet() {
        var repo = mock(PlaceRepository.class);
        var resolver = new DraftPlaceResolver(repo, Destinations.fromClasspath(), new PlaceCatalog(""), null);
        var regions = List.of("Busan");
        var city = List.of("부산");
        var one = garden(71L, "Busan", "KR");
        var two = garden(72L, "Busan", "KR");
        when(repo.findActiveByCompactName(org.mockito.ArgumentMatchers.eq("수변정원"), org.mockito.ArgumentMatchers.eq(4),
                org.mockito.ArgumentMatchers.eq(regions), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(List.of(one, two)).thenReturn(List.of(garden(73L, "Seoul", "KR")))
                .thenReturn(List.of(garden(74L, "Busan", "XX"))).thenReturn(List.of(one, one));
        assertThat(resolver.requiredVisit("수변정원", "sight", regions, city)).isNull();
        assertThat(resolver.requiredVisit("수변정원", "sight", regions, city)).isNull();
        assertThat(resolver.requiredVisit("수변정원", "sight", regions, city)).isNull();
        assertThat(resolver.requiredVisit("수변정원", "sight", regions, city)).isSameAs(one);
    }

    private static Place garden(long id, String region, String country) {
        return Place.builder().id(id).country(country).region(region).name("수변정원").placeRole("SIGHT")
                .category("Landmarks and Outdoors > Garden").latitude(BigDecimal.valueOf(35.1))
                .longitude(BigDecimal.valueOf(129.1)).build();
    }

    @Test
    void cityQualifiedVisitDoesNotLoseTheCityInAMultiCitySearch() {
        var repo = mock(PlaceRepository.class);
        var resolver = new DraftPlaceResolver(repo, Destinations.fromClasspath(), new PlaceCatalog(""), null);
        var regions = List.of("Seoul", "Busan");
        when(repo.findActiveByCompactName(org.mockito.ArgumentMatchers.eq("수변정원"), org.mockito.ArgumentMatchers.eq(4),
                org.mockito.ArgumentMatchers.eq(regions), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(List.of(garden(73L, "Seoul", "KR")));
        assertThat(resolver.requiredVisit("부산 수변정원", "sight", regions, List.of("부산", "서울"))).isNull();
    }
}
