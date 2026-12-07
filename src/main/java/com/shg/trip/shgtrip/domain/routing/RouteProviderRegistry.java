package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.provider.DirectTimetableProvider;
import com.shg.trip.shgtrip.domain.routing.provider.KakaoCarRouteProvider;
import com.shg.trip.shgtrip.domain.routing.provider.OrsRouteProvider;
import com.shg.trip.shgtrip.domain.routing.provider.OtpRouteProvider;
import com.shg.trip.shgtrip.domain.routing.provider.TflRouteProvider;
import com.shg.trip.shgtrip.domain.routing.provider.ValhallaRouteProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** 설정에 적힌 공급자를 어댑터로 만든다. 새 지역 OTP는 설정 항목만 더하면 된다. */
@lombok.extern.slf4j.Slf4j
@Component
public class RouteProviderRegistry {

    /** 대중교통 요금표. 나라를 더하면 행만 더한다. */
    static final String TRANSIT_FARES = "routing/transit-fares.csv";
    static final String TRANSIT_FARE_BANDS = "routing/transit-fare-bands.csv";
    static final String TRANSIT_FARE_GROUPS = "routing/transit-fare-groups.csv";

    private final List<RouteProvider> providers;
    private final AdminAreas areas;
    private final TransitFareTable transitFares;

    public RouteProviderRegistry(RoutingProperties properties, RoutingHttp http, ObjectMapper mapper, Clock clock) {
        this(properties, http, mapper, clock, "");
    }

    public RouteProviderRegistry(RoutingProperties properties, RoutingHttp http, ObjectMapper mapper, Clock clock,
                                 String tilesDigest) {
        this(properties, http, mapper, clock, tilesDigest, "", "");
    }

    @Autowired
    public RouteProviderRegistry(RoutingProperties properties, RoutingHttp http, ObjectMapper mapper, Clock clock,
            @org.springframework.beans.factory.annotation.Value("${routing.valhalla-tiles-sha256:}") String tilesDigest,
            @org.springframework.beans.factory.annotation.Value("${routing.valhalla-previous-config:}") String previousConfig,
            @org.springframework.beans.factory.annotation.Value("${routing.valhalla-previous-sha256:}") String previousDigest) {
        TaxiFareTable taxiFares = taxiFares(properties);
        this.areas = adminAreas(properties, mapper);
        this.transitFares = transitFares(areas);
        this.providers = properties.providers().entrySet().stream()
                .filter(e -> e.getValue().enabled())
                .filter(e -> properties.enabled() || !"valhalla-cli".equals(e.getValue().type()))
                .filter(e -> e.getValue().commercialUse() || properties.allowNonCommercial())
                .map(e -> create(e.getKey(), e.getValue(), http, mapper, clock, taxiFares, areas,
                        properties.otpCoverageDir(), tilesDigest, previousConfig, previousDigest))
                .sorted(Comparator.comparingInt((RouteProvider p) -> p.settings().priority()).thenComparing(RouteProvider::id))
                .toList();
    }

    private static AdminAreas adminAreas(RoutingProperties properties, ObjectMapper mapper) {
        if (properties.adminAreasFile() == null || properties.adminAreasFile().isBlank()) return AdminAreas.empty();
        try (var in = new ClassPathResource(properties.adminAreasFile()).getInputStream()) {
            return AdminAreas.read(in, mapper, properties.areaBufferKm());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("행정구역 경계를 읽지 못했다: " + properties.adminAreasFile(), e);
        }
    }

    private static TaxiFareTable taxiFares(RoutingProperties properties) {
        if (properties.taxiFaresFile() == null || properties.taxiFaresFile().isBlank()) return TaxiFareTable.empty();
        try (var in = new ClassPathResource(properties.taxiFaresFile()).getInputStream()) {
            return new TaxiFareTable(TaxiFareTable.readCsv(in), properties.taxiAnchorMaxKm());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("택시 요금표를 읽지 못했다: " + properties.taxiFaresFile(), e);
        }
    }

    private static TransitFareTable transitFares(AdminAreas areas) {
        var rules = new ClassPathResource(TRANSIT_FARES);
        if (!rules.exists()) return TransitFareTable.empty();
        try (var r = rules.getInputStream(); var b = new ClassPathResource(TRANSIT_FARE_BANDS).getInputStream();
             var g = new ClassPathResource(TRANSIT_FARE_GROUPS).getInputStream()) {
            return new TransitFareTable(TransitFareTable.readRules(r), TransitFareTable.readBands(b),
                    TransitFareTable.readGroups(g), areas);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("대중교통 요금표를 읽지 못했다: " + TRANSIT_FARES, e);
        }
    }

    RouteProviderRegistry(List<RouteProvider> providers) {
        this(providers, TransitFareTable.empty());
    }

    RouteProviderRegistry(List<RouteProvider> providers, TransitFareTable transitFares) {
        this.transitFares = transitFares;
        this.areas = AdminAreas.empty();
        this.providers = providers.stream()
                .sorted(Comparator.comparingInt((RouteProvider p) -> p.settings().priority()).thenComparing(RouteProvider::id))
                .toList();
    }

    public TransitFareTable transitFares() {
        return transitFares;
    }

    /** 켜진 공급자 전체(우선순위 순). */
    public List<RouteProvider> providers() {
        return providers;
    }

    public List<RouteProvider> providersFor(RouteQuery q) {
        return providers.stream().filter(p -> !q.arriveBy() || p.supportsArriveBy())
                .filter(p -> !(p instanceof DirectTimetableProvider direct) || direct.matchesQuery(q))
                .filter(p -> p.settings().covers(q, areas))
                .toList();
    }

    List<DirectTimetableProvider> directProvidersCovering(RouteQuery q) {
        return providers.stream().filter(DirectTimetableProvider.class::isInstance).map(DirectTimetableProvider.class::cast)
                .filter(p -> p.settings().covers(q, areas)).toList();
    }

    private static RouteProvider create(String id, RoutingProperties.ProviderSettings s, RoutingHttp http,
                                        ObjectMapper mapper, Clock clock, TaxiFareTable taxiFares,
                                        AdminAreas areas, String coverageDir, String tilesDigest,
                                        String previousConfig, String previousDigest) {
        if (!"valhalla-cli".equals(s.type()) && !"direct-gtfs".equals(s.type())) {
            RoutingHttp.requireSafeBaseUrl(id, s.baseUrl());
        }
        if ((s.coverage().isEmpty() && s.coverageAreas().isEmpty()) || s.modes().isEmpty()) {
            throw new IllegalStateException(id + ": coverage 또는 coverage-areas와 modes를 적어야 한다");
        }
        s.coverageAreas().stream().filter(code -> !areas.known(code)).findFirst().ifPresent(code -> {
            throw new IllegalStateException(id + ": 경계 리소스에 없는 구역 코드 " + code);
        });
        if (s.dailyLimit() > 0 && (s.timezone() == null || s.timezone().isBlank())) {
            throw new IllegalStateException(id + ": 일일 한도를 공급자 현지 날짜로 세도록 timezone을 적어야 한다");
        }
        if (s.external() && s.dailyLimit() > 0 && s.monthlyLimit() == 0) {
            log.warn("route budget monthly limit not set provider={} daily={}", id, s.dailyLimit());
        }
        Map<String, java.util.function.Supplier<RouteProvider>> factories = Map.of(
                "direct-gtfs", () -> new DirectTimetableProvider(id, s, mapper, clock),
                "otp", () -> new OtpRouteProvider(id, s, http, mapper, clock, coverageDir),
                "tfl", () -> new TflRouteProvider(id, s, http, mapper, clock),
                "kakao-car", () -> new KakaoCarRouteProvider(id, s, http, mapper, clock),
                "valhalla-cli", () -> new ValhallaRouteProvider(id, s, http, mapper, clock, taxiFares,
                        tilesDigest, previousConfig, previousDigest),
                "valhalla", () -> new ValhallaRouteProvider(id, s, http, mapper, clock, taxiFares, tilesDigest),
                "ors", () -> new OrsRouteProvider(id, s, http, mapper, clock));
        var factory = factories.get(s.type());
        if (factory == null) throw new IllegalStateException(id + ": 모르는 공급자 종류 " + s.type());
        return factory.get();
    }
}
