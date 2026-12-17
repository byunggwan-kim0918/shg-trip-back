package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.itinerary.dto.TripLayout;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalogPromoter;
import com.shg.trip.shgtrip.domain.place.catalog.PlaceRegionalRecovery;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.destination.DestinationCatalog;
import com.shg.trip.shgtrip.domain.place.destination.Destinations;
import com.shg.trip.shgtrip.domain.place.destination.TownResolver;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.VectorEnrichedInput;
import com.shg.trip.shgtrip.domain.planning.service.validation.PlaceRegionValidator;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DraftRequestFactoryTest {

    private final PlaceRepository placeRepository = mock(PlaceRepository.class);
    private final DestinationCatalog catalog = mock(DestinationCatalog.class);
    private final TownResolver towns = mock(TownResolver.class);
    private final PlaceRegionalRecovery recovery = mock(PlaceRegionalRecovery.class);
    private final DraftRequestFactory factory = new DraftRequestFactory(Destinations.fromClasspath(), placeRepository,
            mock(PlaceRegionValidator.class), mock(TripHubs.class), catalog, towns,
            mock(PlaceCatalog.class), mock(PlaceCatalogPromoter.class), java.util.Optional.of(recovery));

    @BeforeEach
    void enoughPlaces() {
        when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(List.of(
                new Object[]{"SIGHT", 100L}, new Object[]{"MEAL", 100L}, new Object[]{"LODGING", 10L}));
    }

    @Test
    void unmappedStayOrTransportAreaNeedsAChoice() {
        var input = enriched("KR", "any", "Busan");
        for (TripLayout layout : List.of(new TripLayout(List.of(), List.of(new TripLayout.Stay("미확인 권역", 1)), List.of()),
                new TripLayout(List.of(), List.of(), List.of(new TripLayout.AreaTransport("미확인 권역", "walk"))))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> factory.prepare(withLayout("부산", layout), input))
                    .hasMessageContaining("미확인 권역");
        }
    }

    @Test
    @DisplayName("함께 고른 상위 여행지가 있으면 근교 여행지는 따로 도시로 두지 않는다")
    void nearbyRegionJoinsRequestedParent() {
        assertThat(cities("JP", "Osaka", "Kyoto")).containsExactly("Osaka");
        assertThat(cities("JP", "Kyoto", "Nara")).containsExactly("Kyoto", "Nara");
        assertThat(cities("KR", "Busan", "Gyeongju")).containsExactly("Busan", "Gyeongju");
        assertThat(cities("KR", "Busan", "Osaka")).containsExactly("Busan");
    }

    @Test
    @DisplayName("꼭 할 경험은 시각이 있을 때만 시각을 붙이고, 아침 일출은 일출 요구가 된다")
    void requiredExperiencesBecomeWants() {
        ItineraryGenerateRequest request = request("car", List.of(
                new ItineraryGenerateRequest.RequiredExperience("해운대 일출", "해운대", "morning"),
                new ItineraryGenerateRequest.RequiredExperience("광안리 야경", "광안리", "evening"),
                new ItineraryGenerateRequest.RequiredExperience("감천문화마을 산책", "감천문화마을", null)));

        DraftRequestFactory.Prepared prepared = factory.prepare(request, enriched("KR", "car", "Busan"));

        assertThat(prepared.request().mustDo()).containsExactly("해운대 일출 (아침)", "광안리 야경 (저녁)", "감천문화마을 산책");
        assertThat(prepared.request().userWants()).extracting(DraftItineraryPlanner.UserWant::time)
                .containsExactly("sunrise", "evening", null);
        assertThat(prepared.request().departure()).isEqualTo(LocalTime.of(15, 0));
        assertThat(prepared.input().restrictions()).containsExactly(PlaceRestriction.PORK);
        assertThat(prepared.input().partySize()).isEqualTo(2);
    }

    @Test
    void namedMenuKeepsTheRequestedDayWithoutChangingRestaurantIdentity() {
        var base = request("walk", List.of());
        var request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                "둘째 날 점심으로 테라스식당에서 국수를 꼭 먹고 싶어요. 마지막 날 해안식당에서 수프를 꼭 먹고 싶어요.",
                null, null, base.companion(), base.partySize(), null, null, List.of(), null, base.restrictions());

        var wants = factory.prepare(request, enriched("KR", "walk", "Busan")).request().userWants();
        assertThat(wants).extracting(DraftItineraryPlanner.UserWant::place, DraftItineraryPlanner.UserWant::dish,
                DraftItineraryPlanner.UserWant::meal).containsExactly(
                        tuple("테라스식당", "국수", "점심"), tuple("해안식당", "수프", null));
        assertThat(wants).extracting(w -> WantMatcher.visitScope(w.text(), LocalDate.of(2027, 5, 1), 3).days())
                .containsExactly(java.util.Set.of(2), java.util.Set.of(3));
    }

    @Test
    void aCuisineAssignedToLunchRemainsMandatoryWithoutEmphasisOrModelOutput() {
        var base = request("walk", List.of());
        var request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                "건축을 보고 점심은 중국 음식, 걷다가 잠깐 쉬고 싶어요. 둘째 날 저녁에는 비빔밥을 먹을래요.",
                null, null, base.companion(), base.partySize(), null, null, List.of(), null, base.restrictions());

        var prepared = factory.prepare(request, enriched("KR", "walk", "Busan")).request();

        assertThat(prepared.userWants()).extracting(DraftItineraryPlanner.UserWant::text,
                DraftItineraryPlanner.UserWant::dish, DraftItineraryPlanner.UserWant::meal)
                .containsExactly(tuple("점심은 중국 음식", "중국 음식", "점심"),
                        tuple("둘째 날 저녁에는 비빔밥을 먹을래요", "비빔밥", "저녁"));
        assertThat(prepared.mustDo()).contains("점심은 중국 음식");
        assertThat(ExplicitWishScope.requiredDishes("점심은 한식, 아니면 다른 음식도 괜찮아요. 저녁은 자유. 아침은 가능하면 죽."))
                .isEmpty();
    }

    @Test
    @DisplayName("대화에서 그대로 두기로 한 요구는 꼭 할 경험에 표시하고, 꼭 할 경험이 아니면 따로 요구로 넣는다")
    void acceptedUnmetBecomesAcceptedWants() {
        ItineraryGenerateRequest base = request("car", List.of(
                new ItineraryGenerateRequest.RequiredExperience("나카스 야타이", "나카스", "evening"),
                new ItineraryGenerateRequest.RequiredExperience("광안리 야경", "광안리", "evening")));
        ItineraryGenerateRequest request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(),
                base.categories(), base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                base.description(), null, null, base.companion(), base.partySize(), base.arrivalTime(),
                base.departureTime(), base.requiredExperiences(), null, base.restrictions(), null,
                List.of("나카스 야타이", "캐널시티 하카타"));

        DraftRequestFactory.Prepared prepared = factory.prepare(request, enriched("KR", "car", "Busan"));

        assertThat(prepared.request().userWants()).extracting(DraftItineraryPlanner.UserWant::text,
                        DraftItineraryPlanner.UserWant::accepted)
                .containsExactly(tuple("나카스 야타이", true), tuple("광안리 야경", false), tuple("캐널시티 하카타", true));
        assertThat(prepared.request().mustDo()).doesNotContain("캐널시티 하카타");
    }

    @Test
    @DisplayName("한국 면허로 운전할 수 없는 나라의 자동차 요청은 대중교통 기준으로 바꾸고 알린다")
    void noKoreanLicense() {
        DraftRequestFactory.Prepared prepared = factory.prepare(request("car", List.of()),
                enriched("VN", "car", "Da Nang"));

        assertThat(prepared.input().transportPref()).isEqualTo("any");
        assertThat(prepared.notices()).singleElement().asString().contains("베트남은 한국 운전면허로 운전할 수 없어");
        assertThat(prepared.request().country()).isEqualTo("VN");
    }

    @Test
    @DisplayName("장소가 부족한 근교 여행지만 고르면 상위 도시를 함께 고르라고 알린다")
    void sparseNearbyRegion() {
        when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(List.<Object[]>of(new Object[]{"SIGHT", 3L}));

        assertThatThrownBy(() -> factory.prepare(request("any", List.of()), enriched("JP", "any", "Kyoto")))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(((BusinessException) e).getErrorCode()).isEqualTo(ErrorCode.INSUFFICIENT_PLACE_DATA);
                    assertThat(e.getMessage()).contains("'오사카'까지 함께 넣어");
                });
    }

    @Test
    @DisplayName("여행 도시를 알 수 없으면 장소 부족으로 끝낸다")
    void unknownRegion() {
        assertThatThrownBy(() -> factory.prepare(request("any", List.of()), enriched("KR", "any", "Atlantis")))
                .isInstanceOf(BusinessException.class)
                .hasMessage(ErrorCode.INSUFFICIENT_PLACE_DATA.getMessage());
    }

    @Test
    @DisplayName("목록 도시 일정은 목록 밖 여행지 조회를 하지 않는다")
    void listedCitiesNeverResolveTowns() {
        factory.prepare(request("any", List.of()), enriched("KR", "any", "Busan"));
        factory.prepare(request("any", List.of()), enriched("JP", "any", "Osaka", "Kyoto"));

        org.mockito.Mockito.verifyNoInteractions(towns, recovery);
    }

    @Test
    @DisplayName("목록 밖 마을은 둘레 장소 수로 판정하고, 둘레 지역 값을 검색 지역에 더한다")
    void townOutsideListUsesPlacesAround() {
        Destination sokcho = new Destination("KR", "Sokcho", "속초", 38.2, 128.59, 8, TownResolver.KIND, null,
                List.of(), List.of());
        when(towns.resolveRegion("Sokcho", "KR")).thenReturn(java.util.Optional.of(sokcho));
        when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(List.of());
        when(towns.rolesInTrip("KR", List.of("Sokcho"), List.of(sokcho))).thenReturn(Map.of("SIGHT", 30L, "MEAL", 40L, "LODGING", 5L));
        when(towns.regionsAround(sokcho)).thenReturn(List.of("Gangwon"));

        DraftRequestFactory.Prepared prepared = factory.prepare(request("any", List.of()),
                enriched("KR", "any", "Sokcho"));

        assertThat(prepared.request().cities()).extracting(Destination::nameKo).containsExactly("속초");
        assertThat(prepared.input().regions()).containsExactly("Sokcho", "Gangwon");
    }

    @Test
    @DisplayName("목록 밖 마을 둘레에 쓸 장소가 모자라면 준비 전 여행지로 알리고 요청을 남긴다")
    void sparseTownExplainsStatus() {
        Destination yangyang = new Destination("KR", "Yangyang", "양양", 38.07, 128.62, 10, TownResolver.KIND, null,
                List.of(), List.of());
        when(towns.resolveRegion("Yangyang", "KR")).thenReturn(java.util.Optional.of(yangyang));
        when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(List.of());
        when(towns.rolesInTrip("KR", List.of("Yangyang"), List.of(yangyang))).thenReturn(Map.of("SIGHT", 2L));
        when(catalog.lookup("Yangyang", "KR")).thenReturn(java.util.Optional.of(new DestinationCatalog.Entry(
                "KR:gn:1", "KR", "town", "Yangyang", "양양", DestinationCatalog.Status.CANDIDATE)));

        assertThatThrownBy(() -> factory.prepare(request("any", List.of()), enriched("KR", "any", "Yangyang")))
                .hasMessageContaining("'양양'은(는) 아직 일정을 만들 수 없는 여행지예요");
        org.mockito.Mockito.verify(catalog).recordRequest("KR:gn:1");
    }

    @Test
    @DisplayName("사전에 있는 준비 전 여행지는 상태대로 알리고 요청을 남긴다")
    void catalogedDestinationExplainsStatus() {
        when(catalog.lookup("Moab", "US")).thenReturn(java.util.Optional.of(new DestinationCatalog.Entry(
                "US:gn:5543307", "US", "town", "Moab", "모압", DestinationCatalog.Status.CANDIDATE)));
        when(catalog.lookup("Otaru2", "JP")).thenReturn(java.util.Optional.of(new DestinationCatalog.Entry(
                "JP:gn:1", "JP", "town", "Otaru2", null, DestinationCatalog.Status.PREPARING)));

        assertThatThrownBy(() -> factory.prepare(request("any", List.of()), enriched("US", "any", "Moab")))
                .hasMessageContaining("'모압'은(는) 아직 일정을 만들 수 없는 여행지예요");
        assertThatThrownBy(() -> factory.prepare(request("any", List.of()), enriched("JP", "any", "Otaru2")))
                .hasMessageContaining("모으는 중");
        org.mockito.Mockito.verify(catalog).recordRequest("US:gn:5543307");
        org.mockito.Mockito.verify(catalog).recordRequest("JP:gn:1");
    }

    @Test
    @DisplayName("날짜 구분 없이 서로 다른 숙소를 고르면 첫 숙소를 임의 확정하지 않는다")
    void conflictingSelectedLodgingsNeedAChoice() {
        Place hotelA = lodging(1L, "광안 호텔", 35.153, 129.118);
        Place hotelB = lodging(2L, "해운대 호텔", 35.159, 129.160);
        when(placeRepository.findAllById(any())).thenReturn(List.of(hotelA, hotelB));
        ItineraryGenerateRequest base = request("car", List.of());
        ItineraryGenerateRequest withHotels = new ItineraryGenerateRequest(base.mode(), base.destination(),
                base.themes(), base.categories(), base.pace(), base.transportPref(), base.budget(), base.startDate(),
                base.endDate(), base.description(), List.of(1L, 2L), null, base.companion(), base.partySize(),
                base.arrivalTime(), base.departureTime(), base.requiredExperiences(), null, base.restrictions());

        assertThatThrownBy(() -> factory.prepare(withHotels, enriched("KR", "car", "Busan")))
                .isInstanceOf(BusinessException.class).hasMessageContaining("해운대 호텔").hasMessageContaining("광안 호텔");
    }

    @Test
    void missingSelectedIdCannotDisappearAlongsideValidHotel() {
        when(placeRepository.findAllById(any())).thenReturn(List.of(lodging(1L, "Central", 35.15, 129.12)));
        var base = request("walk", List.of());
        var partial = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(),
                base.categories(), base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                base.description(), List.of(1L, 2L), null, base.companion(), base.partySize(),
                base.arrivalTime(), base.departureTime(), base.requiredExperiences(), null, base.restrictions());
        assertThatThrownBy(() -> factory.prepare(partial, enriched("KR", "walk", "Busan")))
                .isInstanceOf(BusinessException.class).hasMessageContaining("[2]");
    }

    @Test
    @DisplayName("피할 장소 이름은 요청 문장이 아니라 초안 프롬프트의 가지 않을 곳 줄로 간다")
    void avoidPlaceNamesReachDraftPrompt() {
        ItineraryGenerateRequest base = request("car", List.of());
        ItineraryGenerateRequest avoiding = new ItineraryGenerateRequest(base.mode(), base.destination(),
                base.themes(), base.categories(), base.pace(), base.transportPref(), base.budget(), base.startDate(),
                base.endDate(), base.description(), null, null, base.companion(), base.partySize(),
                base.arrivalTime(), base.departureTime(), base.requiredExperiences(), null, base.restrictions(),
                List.of("감천문화마을", "해운대"));

        DraftRequestFactory.Prepared prepared = factory.prepare(avoiding, enriched("KR", "car", "Busan"));

        assertThat(DraftItineraryPlanner.prompt(prepared.request())).contains("가지 않을 곳: 감천문화마을, 해운대");
        assertThat(DraftItineraryPlanner.prompt(factory.prepare(base, enriched("KR", "car", "Busan")).request()))
                .doesNotContain("가지 않을 곳");
    }

    @Test
    @DisplayName("한적한 곳 취향은 초안 요청에 장소 성향으로 적고, 성향이 없으면 적지 않는다")
    void fameMixReachesDraftPrompt() {
        ItineraryGenerateRequest base = request("car", List.of());
        VectorEnrichedInput plain = enriched("KR", "car", "Jeju");
        VectorEnrichedInput quiet = new VectorEnrichedInput("여행", List.of("nature", "quiet"), List.of("restaurant"),
                "relaxed", "car", new BigDecimal("500000"), LocalDate.of(2027, 5, 1), LocalDate.of(2027, 5, 3), "여행",
                List.of(), "여행", "KR", List.of("Jeju"), List.of(), Map.of(), null, null, null, null, Map.of(),
                VectorEnrichedInput.CompanionType.UNKNOWN, 3, List.of());

        assertThat(DraftItineraryPlanner.prompt(factory.prepare(base, quiet).request())).contains("장소 성향: 한적한 곳 위주");
        assertThat(DraftItineraryPlanner.prompt(factory.prepare(base, plain).request())).doesNotContain("장소 성향");
    }

    private static Place lodging(long id, String name, double lat, double lng) {
        return Place.builder().id(id).name(name).address("부산").category("Travel and Transportation > Lodging > Hotel")
                .region("Busan").country("KR").placeRole("LODGING").latitude(BigDecimal.valueOf(lat))
                .longitude(BigDecimal.valueOf(lng)).build();
    }

    @Test
    @DisplayName("홋카이도: 묵는 도시가 기준 도시가 되고, 들를 근교는 검색 지역에 들어가며, 지역별 이동 방법을 말한 순서대로 둔다")
    void hokkaidoLayoutDrivesCitiesNightsAndModes() {
        ItineraryGenerateRequest base = request("any", List.of());
        ItineraryGenerateRequest request = new ItineraryGenerateRequest(base.mode(), "홋카이도", base.themes(),
                base.categories(), base.pace(), base.transportPref(), base.budget(), base.startDate(),
                LocalDate.of(2027, 5, 5), base.description(), null, null, base.companion(), base.partySize(), null,
                null, List.of(), null, List.of(), null, null,
                new TripLayout(List.of("삿포로", "오타루", "후라노", "비에이"),
                        List.of(new TripLayout.Stay("삿포로", 2), new TripLayout.Stay("후라노", 1),
                                new TripLayout.Stay("삿포로", 1)),
                        List.of(new TripLayout.AreaTransport("삿포로", "any"),
                                new TripLayout.AreaTransport("오타루", "any"),
                                new TripLayout.AreaTransport("비에이", "car"))));

        DraftRequestFactory.Prepared prepared = factory.prepare(request,
                enriched("JP", "any", LocalDate.of(2027, 5, 5), "Sapporo", "Furano"));

        DraftItineraryPlanner.Layout layout = prepared.request().layout();
        assertThat(prepared.request().cities()).extracting(Destination::name).containsExactly("Sapporo", "Furano");
        assertThat(prepared.input().regions()).contains("Otaru", "Biei");
        assertThat(layout.visitAreas()).extracting(Destination::name)
                .containsExactly("Sapporo", "Otaru", "Furano", "Biei");
        assertThat(layout.nights()).extractingFromEntries(e -> e.getKey() + ":" + e.getValue().name())
                .containsExactly("1:Sapporo", "2:Sapporo", "3:Furano", "4:Sapporo");
        assertThat(layout.modes()).extractingFromEntries(e -> e.getKey().name() + ":" + e.getValue())
                .containsExactly("Sapporo:any", "Otaru:any", "Biei:car");
        assertThat(prepared.request().mustDo()).isEmpty();
    }

    @Test
    @DisplayName("숙박 계획이 일부 밤만 정했으면 보강이 고른 도시도 기준 도시로 남긴다")
    void partialStaysKeepEnrichedCities() {
        ItineraryGenerateRequest base = request("any", List.of());
        ItineraryGenerateRequest request = new ItineraryGenerateRequest(base.mode(), "간사이", base.themes(),
                base.categories(), base.pace(), base.transportPref(), base.budget(), base.startDate(),
                base.endDate(), base.description(), null, null, base.companion(), base.partySize(), null, null,
                List.of(), null, List.of(), null, null,
                new TripLayout(List.of(), List.of(new TripLayout.Stay("교토", 1)), List.of()));

        DraftRequestFactory.Prepared prepared = factory.prepare(request, enriched("JP", "any", "Osaka", "Kyoto"));

        assertThat(prepared.request().cities()).extracting(Destination::name).containsExactly("Kyoto", "Osaka");
        assertThat(prepared.request().layout().nights()).extractingFromEntries(e -> e.getKey() + ":" + e.getValue().name())
                .containsExactly("1:Kyoto");
    }

    @Test
    @DisplayName("목록에 없는 지역도 동의한 누락으로 처리하지 않고, 행정 단위를 붙인 도시는 찾는다")
    void unknownVisitAreaRequiresConsent() {
        DraftRequestFactory.Prepared prepared = factory.prepare(withLayout("부산",
                new TripLayout(List.of("부산", "경주시", "기장 연화리"), List.of(), List.of())),
                enriched("KR", "any", "Busan"));

        assertThat(prepared.request().mustDo()).contains("기장 연화리");
        assertThat(prepared.request().userWants()).filteredOn(w -> w.text().equals("기장 연화리")).singleElement()
                .extracting(DraftItineraryPlanner.UserWant::accepted).isEqualTo(false);
        assertThat(prepared.request().layout().visitAreas()).extracting(Destination::nameKo)
                .containsExactly("부산", "경주");
        assertThat(prepared.notices()).anyMatch(n -> n.contains("'기장 연화리'"));
    }

    @Test
    @DisplayName("장소 데이터가 없는 들를 지역은 조건에서 빼고 알린다")
    void visitAreaWithoutPlacesIsNoticed() {
        when(placeRepository.countRolesByCountryAndRegions("KR", List.of("Gyeongju"))).thenReturn(List.of());

        DraftRequestFactory.Prepared prepared = factory.prepare(withLayout("부산",
                new TripLayout(List.of("부산", "경주"), List.of(), List.of())), enriched("KR", "any", "Busan"));

        assertThat(prepared.request().layout().visitAreas()).extracting(Destination::nameKo).containsExactly("부산");
        assertThat(prepared.notices()).anyMatch(n -> n.contains("'경주'") && n.contains("장소 정보가 없어"));
    }

    @Test
    @DisplayName("한국 면허로 운전할 수 없는 나라는 지역별 렌터카도 택시·대중교통으로 바꾸고 알린다")
    void areaCarInNoDrivingCountry() {
        DraftRequestFactory.Prepared prepared = factory.prepare(withLayout("상하이",
                new TripLayout(List.of(), List.of(), List.of(new TripLayout.AreaTransport("쑤저우", "car")))),
                enriched("CN", "any", "Shanghai"));

        assertThat(prepared.request().layout().modes()).extractingFromEntries(e -> e.getKey().name() + ":" + e.getValue())
                .containsExactly("Suzhou:any");
        assertThat(prepared.notices()).anyMatch(n -> n.contains("운전할 수 없어"));
    }

    @Test
    @DisplayName("여행 기간을 넘는 박은 세지 않고, 마지막 밤 도시를 출발 도시로 본다")
    void nightsBeyondTripAreDropped() {
        DraftRequestFactory.Prepared prepared = factory.prepare(withLayout("홋카이도",
                new TripLayout(List.of(), List.of(new TripLayout.Stay("후라노", 1), new TripLayout.Stay("삿포로", 3)),
                        List.of())), enriched("JP", "any", "Sapporo"));

        assertThat(prepared.request().layout().nights()).extractingFromEntries(e -> e.getKey() + ":" + e.getValue().name())
                .containsExactly("1:Furano", "2:Sapporo");
        assertThat(prepared.request().cities()).extracting(Destination::name).containsExactly("Furano", "Sapporo");

        DraftRequestFactory.Prepared outside = factory.prepare(withLayout("홋카이도",
                new TripLayout(List.of(), List.of(new TripLayout.Stay("후라노", 1), new TripLayout.Stay("삿포로", 1),
                        new TripLayout.Stay("하코다테", 1)), List.of())), enriched("JP", "any", "Sapporo"));
        assertThat(outside.request().cities()).as("기간 밖에만 묵는 도시").extracting(Destination::name)
                .containsExactly("Furano", "Sapporo");
    }

    @Test
    @DisplayName("지역별 이동은 같은 도시를 다른 이름으로 다시 말해도 나중 값을 쓴다")
    void areaTransportLaterWins() {
        DraftRequestFactory.Prepared prepared = factory.prepare(withLayout("부산",
                new TripLayout(List.of(), List.of(), List.of(new TripLayout.AreaTransport("부산", "any"),
                        new TripLayout.AreaTransport("부산시", "car")))),
                enriched("KR", "any", "Busan"));

        assertThat(prepared.request().layout().modes()).extractingFromEntries(e -> e.getKey().nameKo() + ":" + e.getValue())
                .containsExactly("부산:car");
    }

    @Test
    @DisplayName("목록 밖 동네는 이름에 그 지명이 든 장소가 한곳에 모였을 때만 구역으로 잇는다")
    void districtFromClusteredPlaces() {
        List<double[]> susukino = List.of(new double[]{43.0556, 141.3530}, new double[]{43.0549, 141.3545},
                new double[]{43.0561, 141.3522}, new double[]{43.0570, 141.3551}, new double[]{43.0640, 141.3469});
        List<double[]> chain = List.of(new double[]{43.06, 141.35}, new double[]{43.19, 140.99},
                new double[]{43.34, 142.38}, new double[]{42.77, 141.69});

        assertThat(DraftRequestFactory.district(susukino)).hasValueSatisfying(d -> {
            assertThat(d[0]).isBetween(43.05, 43.06);
            assertThat(d[2]).isBetween(1.0, 5.0);
        });
        assertThat(DraftRequestFactory.district(chain)).as("도시 곳곳의 같은 이름 상호").isEmpty();
        assertThat(DraftRequestFactory.district(susukino.subList(0, 2))).as("장소가 너무 적음").isEmpty();
    }

    private static ItineraryGenerateRequest withLayout(String destination, TripLayout layout) {
        ItineraryGenerateRequest base = request("any", List.of());
        return new ItineraryGenerateRequest(base.mode(), destination, base.themes(), base.categories(), base.pace(),
                base.transportPref(), base.budget(), base.startDate(), base.endDate(), base.description(), null, null,
                base.companion(), base.partySize(), null, null, List.of(), null, List.of(), null, null, layout);
    }

    private List<String> cities(String country, String... regions) {
        return factory.citiesOf(enriched(country, "any", regions)).stream().map(Destination::name).toList();
    }

    private static ItineraryGenerateRequest request(String transport,
                                                    List<ItineraryGenerateRequest.RequiredExperience> required) {
        return new ItineraryGenerateRequest(ItineraryGenerateRequest.PlanningMode.AUTO, "여행", List.of("food"),
                List.of("restaurant"), "normal", transport, new BigDecimal("500000"), LocalDate.of(2027, 5, 1),
                LocalDate.of(2027, 5, 3), "여행", null, null, "couple", null, null, "15:00", required, null,
                List.of(PlaceRestriction.PORK));
    }

    private static VectorEnrichedInput enriched(String country, String transport, String... regions) {
        return enriched(country, transport, LocalDate.of(2027, 5, 3), regions);
    }

    private static VectorEnrichedInput enriched(String country, String transport, LocalDate end, String... regions) {
        return new VectorEnrichedInput("여행", List.of("food"), List.of("restaurant"), "normal", transport,
                new BigDecimal("500000"), LocalDate.of(2027, 5, 1), end, "여행", List.of(),
                "여행", country, List.of(regions), List.of(), Map.of(), null, null, null, null, Map.of(),
                VectorEnrichedInput.CompanionType.UNKNOWN, 3, List.of());
    }

    @Test
    void requiredStepFreeAccessCannotBeReplacedByShortWalksOrAnUnverifiedNotice() {
        var input = enriched("KR", "walk", "Busan");
        for (String text : List.of("계단 없는 이동과 승강기가 꼭 필요해요.", "엘리베이터가 필수예요.",
                "환승할 때는 반드시 계단 없이 이동해야 해요.", "휠체어 접근이 가능한 경로만 부탁해요.")) {
            assertThatThrownBy(() -> factory.prepare(walkingTrip(text), input))
                    .as(text).isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INSUFFICIENT_PLACE_DATA);
                        assertThat(e.userMessage()).contains("계단", "확인");
                    });
        }
        for (String text : List.of("부모님과 산책하고 싶어요.", "가급적 승강기가 있는 곳이면 좋아요.",
                "승강기가 꼭 필요하지는 않아요.", "계단 없는 길을 선호해요. 호수공원은 꼭 방문하고 싶어요.",
                "휠체어를 대여할 수 있는지 궁금해요.")) {
            assertThat(factory.prepare(walkingTrip(text), input).request()).as(text).isNotNull();
        }
    }

    private ItineraryGenerateRequest walkingTrip(String description) {
        var base = request("walk", List.of());
        return new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                description, null, null, base.companion(), base.partySize(), null, null, List.of(), null, base.restrictions());
    }
    @Test
    void onlyActivePlacesAfterPromotionCanMakeASparseTripPossible() {
        var input = enriched("KR", "car", "Busan");
        var sparse = List.of(new Object[]{"SIGHT", 1L}, new Object[]{"ACTIVITY", 1L}, new Object[]{"MEAL", 5L});
        var enough = List.of(new Object[]{"ACTIVITY", 3L}, new Object[]{"MEAL", 6L}, new Object[]{"LODGING", 1L});
        when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(sparse);
        when(recovery.recover(any(), any(), org.mockito.ArgumentMatchers.eq(
                Map.of("SIGHT", 1, "MEAL", 1, "LODGING", 1)))).thenAnswer(invocation -> {
                    when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(enough);
                    return List.of();
                });
        assertThat(factory.prepare(request("car", List.of()), input).request().cities()).isNotEmpty();
    }

    @Test
    void catalogMatchesThatDidNotBecomeActiveCannotPassTheGate() {
        when(placeRepository.countRolesByCountryAndRegions(any(), any())).thenReturn(List.of(
                new Object[]{"SIGHT", 3L}, new Object[]{"MEAL", 5L}, new Object[]{"LODGING", 1L}));
        when(recovery.recover(any(), any(), any())).thenReturn(List.of(mock(Place.class)));
        assertThatThrownBy(() -> factory.prepare(request("car", List.of()), enriched("KR", "car", "Busan")))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void includedMenuIsRequiredOnceAndLodgingBreakfastIsNotARestaurant() {
        var base = request("walk", List.of());
        var request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                "첫날 점심에 순두부를 꼭 넣어 주세요. 다음 날 아침은 호텔 조식으로 해결할게요.",
                null, null, base.companion(), base.partySize(), null, null, List.of(), null, base.restrictions());
        var prepared = factory.prepare(request, enriched("KR", "walk", "Busan")).request();
        assertThat(prepared.userWants()).singleElement().satisfies(w -> {
            assertThat(w.requiresIdentity()).isFalse();
            assertThat(w.dish()).isEqualTo("순두부");
            assertThat(w.meal()).isEqualTo("점심");
            assertThat(WantMatcher.visitScope(w.text(), base.startDate(), 2).days()).containsExactly(1);
        });
    }

    @Test
    void aNamedVisitIsNotReinterpretedAsASecondUnresolvedList() {
        var base = request("walk", List.of());
        String name = "Vela 공방";
        var exact = new ItineraryGenerateRequest.RequiredExperience(name, name, null, true);
        for (String particle : List.of("에", "에는", "을")) {
            var request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                    base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                    "첫날 " + name + particle + " 꼭 방문해 주세요. 숲길과 호수를 꼭 넣어 주세요.",
                    null, null, base.companion(), base.partySize(), null, null, List.of(exact), null, base.restrictions());
            var prepared = factory.prepare(request, enriched("KR", "walk", "Busan")).request();
            assertThat(prepared.userWants()).singleElement().satisfies(w -> {
                assertThat(w.place()).isEqualTo(name);
                assertThat(w.text()).contains("첫날");
            });
            assertThat(prepared.explicitWishLists()).containsExactly("숲길과 호수");
        }
    }

    @Test
    void restaurantScopeExtendsTheExistingIdentityInsteadOfAddingASecondVisit() {
        var base = request("walk", List.of());
        var exact = new ItineraryGenerateRequest.RequiredExperience("온기식당", "온기식당", null, true);
        var request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(),
                "둘째 날 저녁에 온기식당을 꼭 넣어 주세요.",
                null, null, base.companion(), base.partySize(), null, null, List.of(exact), null, base.restrictions());
        var prepared = factory.prepare(request, enriched("KR", "walk", "Busan")).request();
        assertThat(prepared.userWants()).singleElement().satisfies(w -> {
            assertThat(w.requiresIdentity()).isTrue();
            assertThat(w.place()).isEqualTo("온기식당");
            assertThat(w.meal()).isEqualTo("저녁");
            assertThat(w.dish()).isNull();
            assertThat(w.text()).contains("둘째 날");
        });
    }

    @ParameterizedTest
    @CsvSource({
            "true, 16:00까지 퇴장해 주세요, 960,",
            "true, 16:30까지 퇴장해 주세요, 990,",
            "false, 16:00까지 퇴장해 주세요, 960,",
            "false, 16:30까지 퇴장해 주세요, 990,",
            "true, 1시간 동안 관람해 주세요,, 60",
            "true, 45분 동안 관람해 주세요,, 45"
    })
    void namedVisitRetainsItsOwnBounds(boolean confirmed, String tail, Integer latestEnd, Integer minimum) {
        String name = "리노 공방";
        var exact = new ItineraryGenerateRequest.RequiredExperience(name, name, null, true);
        var base = request("walk", List.of());
        String text = "첫날 15:45에 " + name + "을 꼭 방문하고 " + tail;
        var request = new ItineraryGenerateRequest(base.mode(), base.destination(), base.themes(), base.categories(),
                base.pace(), base.transportPref(), base.budget(), base.startDate(), base.endDate(), text,
                null, null, base.companion(), base.partySize(), null, null, confirmed ? List.of(exact) : List.of(),
                null, base.restrictions());
        var prepared = factory.prepare(request, enriched("KR", "walk", "Busan")).request();
        assertThat(prepared.userWants()).singleElement().satisfies(want -> {
            assertThat(want.place()).isEqualTo(name);
            var scope = WantMatcher.visitScope(want.text(), base.startDate(), 3, true);
            assertThat(scope.days()).containsExactly(1);
            assertThat(scope.earliest()).isEqualTo(945);
            assertThat(scope.latestEnd()).isEqualTo(latestEnd);
            var intent = ExplicitWishScope.intent(want.text(), TripConditions.Intent.Origin.USER_TEXT,
                    TripConditions.Intent.Action.VISIT, name, name, List.of());
            assertThat(intent.minimumMinutes()).isEqualTo(minimum);
        });
    }

    @Test
    void onlyAdjacentVisitBoundsFollowThePlace() {
        String visit = "첫날 리노 공방에 꼭 방문해 주세요.";
        var start = LocalDate.of(2027, 5, 1);
        String text = visit + " 퇴장은 16:00까지입니다.";
        var label = ExplicitWishScope.requiredText(text, "리노 공방");
        assertThat(WantMatcher.visitScope(label, start, 2, true).latestEnd()).isEqualTo(960);
        for (String tail : List.of("다음 날 16:00까지 퇴장해 주세요.", "숙소 입장은 18:00입니다.",
                "16:00까지 퇴장하지 않아도 됩니다.",
                "둘째 날 돌담 전시장을 꼭 방문하고 1시간 동안 관람해 주세요.")) {
            var first = ExplicitWishScope.namedPlaces(visit + " " + tail).getFirst();
            assertThat(first.visitText()).doesNotContain("16:00", "18:00", "1시간", "둘째");
        }
    }

    @Test
    void clockLabelsCanPrecedeTheClock() {
        var date = LocalDate.of(2027, 5, 1);
        var exit = WantMatcher.visitScope("리노 공방 퇴장은 16:00까지", date, 1, true);
        assertThat(exit.includesTime(945, 990)).isFalse();
        assertThat(exit.includesTime(945, 960)).isTrue();
        assertThat(WantMatcher.visitScope("리노 공방 입장은 16:00까지", date, 1, true)
                .includesTime(945, 990)).isTrue();
        var both = WantMatcher.visitScope("리노 공방 입장 15:45, 퇴장 16:30", date, 1, true);
        assertThat(both.includesTime(945, 990)).isTrue();
        assertThat(both.includesTime(946, 990)).isFalse();
        assertThat(both.includesTime(945, 989)).isFalse();
    }
}
