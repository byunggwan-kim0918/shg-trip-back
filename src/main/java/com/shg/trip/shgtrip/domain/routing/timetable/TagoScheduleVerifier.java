package com.shg.trip.shgtrip.domain.routing.timetable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.ProviderCallBudget;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import com.shg.trip.shgtrip.domain.routing.RoutingProperties;
import com.shg.trip.shgtrip.domain.routing.ScheduleVerifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 한국 TAGO 공식 시간표로 열차(코레일)·고속버스·시외버스·국내선 항공 구간을 대조한다. SRT는 TAGO에 없어 다루지 않는다.
 * 역·터미널·공항은 이름으로 TAGO id를 찾는다. 이름이 TAGO 목록과 다르면 확인하지 못한 것으로 둔다.
 * 시외버스는 TAGO가 오늘부터 며칠치만 주므로, 그 뒤 날짜는 가장 가까운 날 같은 구간 운임만 쓰고 시각은 확정하지 않는다.
 */
@Component
public class TagoScheduleVerifier implements ScheduleVerifier {

    static final String ID = "tago";
    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    /** 코레일이 TAGO에 내는 열차 등급. SRT는 SR 운행이라 TAGO 열차 정보에 없다. */
    private static final Pattern KORAIL_GRADE = Pattern.compile("KTX|ITX|새마을|무궁화|누리로|통근");
    /** KTDB 고속·시외버스 노선 이름은 판마다 "출발[도시]-도착[도시]_번호" 또는 "출발-도착"이라 노선 종류로 먼저 가린다. */
    private static final Pattern INTERCITY_BUS_LINE = Pattern.compile("\\]-.*\\[");
    /** GTFS 확장 노선 종류 200(시외·고속버스). KTDB 시외버스 종류를 이 값으로 바꿔 싣는다. */
    private static final int COACH_ROUTE_TYPE = 200;
    private static final Pattern CITY_TAG = Pattern.compile("\\[[^\\]]*\\]|<[^>]*>");
    /** 공항 이름은 TAGO가 "김포국제공항", KTDB가 "김포[국제]"·"포항.경주"로 적는다. */
    private static final Pattern AIRPORT_WORDS = Pattern.compile("국제공항|공항|국제|[.·]");
    /** 시외버스 시각표를 오늘부터 이 날수만큼 본다. 그 뒤는 운임만 쓴다. */
    private static final int SUBURB_HORIZON_DAYS = 2;
    private static final Duration CACHE_TTL = Duration.ofHours(6);
    /** 역·터미널 목록을 다 받지 못했을 때 다시 받기까지의 시간. TAGO 장애 중 구간마다 목록을 다시 부르지 않게 한다. */
    private static final Duration LIST_RETRY = Duration.ofMinutes(10);
    /** 시간표 캐시가 이만큼 차면 만료된 항목을 지운다. */
    private static final int TIMETABLE_CACHE_SWEEP = 5_000;
    private static final int LIST_ROWS = 1000;
    private static final String SHIP_API = "/1613000/DmstcShipNvgInfo";

    private record Cached<T>(T value, Instant expiresAt) {}

    private record Names(Map<String, String> ids, boolean complete) {}

    private final RoutingProperties.TagoSettings settings;
    private final TagoTrainTimetable trains;
    private final RoutingHttp http;
    private final ObjectMapper mapper;
    private final ProviderCallBudget budget;
    private final Clock clock;
    private final Map<String, Cached<Map<String, String>>> names = new ConcurrentHashMap<>();
    private final Map<String, Cached<List<String[]>>> timetables = new ConcurrentHashMap<>();
    private final Map<String, Cached<List<String[]>>> suburbTimetables = new ConcurrentHashMap<>();
    private final Map<String, Cached<List<String[]>>> flightTimetables = new ConcurrentHashMap<>();
    private final Map<String, Cached<List<String[]>>> shipTimetables = new ConcurrentHashMap<>();
    private final Map<String, Cached<TagoTrainTimetable.Result>> trainTimetables = new ConcurrentHashMap<>();

    public TagoScheduleVerifier(RoutingProperties properties, TagoTrainTimetable trains, RoutingHttp http,
                                ObjectMapper mapper, ProviderCallBudget budget, Clock clock) {
        this.settings = properties.tago();
        this.trains = trains;
        this.http = http;
        this.mapper = mapper;
        this.budget = budget;
        this.clock = clock;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Verdict verify(RouteLeg leg) {
        return check(leg).verdict();
    }

    @Override
    public Check check(RouteLeg leg) {
        if (settings == null || !settings.enabled() || leg.departure() == null || leg.arrival() == null) {
            return UNKNOWN;
        }
        String line = leg.line() == null ? "" : leg.line();
        if (leg.mode() == LegMode.RAIL && KORAIL_GRADE.matcher(line).find()) return verifyTrain(leg);
        boolean coach = leg.routeType() != null ? leg.routeType() == COACH_ROUTE_TYPE : INTERCITY_BUS_LINE.matcher(line).find();
        if (leg.mode() == LegMode.BUS && coach) {
            // 고속·시외가 함께 서는 터미널 쌍은 고속 시간표에 없는 편이 시외 편일 수 있다.
            Check express = verifyExpressBus(leg);
            if (express.verdict() == Verdict.CONFIRMED) return express;
            Check suburb = verifySuburbBus(leg);
            return suburb.verdict() != Verdict.UNKNOWN || suburb.fare() != null ? suburb : express;
        }
        if (leg.mode() == LegMode.AIR) return verifyFlight(leg);
        if (leg.mode() == LegMode.FERRY && settings.shipEnabled()) return verifyShip(leg);
        return UNKNOWN;
    }

    private static final Check UNKNOWN = new Check(Verdict.UNKNOWN, null);

    private Check verifyTrain(RouteLeg leg) {
        Optional<String> from = id("train", normalize(leg.fromName()));
        Optional<String> to = id("train", normalize(leg.toName()));
        if (from.isEmpty() || to.isEmpty()) return UNKNOWN;
        LocalDate day = leg.departure().atZoneSameInstant(KOREA).toLocalDate();
        TagoTrainTimetable.Result r = trains(from.get(), to.get(), day);
        // 두 역 사이 운행이 아예 없으면 다른 운영사 노선이거나 역 이름이 어긋난 것이라 확인하지 못한 것으로 둔다.
        if (r.status() != RouteStatus.FOUND) return UNKNOWN;
        return r.trains().stream().filter(t -> t.departure().isEqual(leg.departure())
                        && t.arrival().isEqual(leg.arrival()))
                .findFirst()
                .map(t -> new Check(Verdict.CONFIRMED, won(t.adultFare())))
                .orElse(new Check(Verdict.NOT_IN_OFFICIAL, null));
    }

    private static boolean sameSchedule(String[] row, RouteLeg leg) {
        return matches(row[0], leg.departure()) && matches(row[1], leg.arrival());
    }

    private static boolean matches(String stamp, OffsetDateTime time) {
        var local = time.atZoneSameInstant(KOREA);
        String minute = local.format(MINUTE);
        return local.getNano() == 0 && (local.getSecond() == 0 && stamp.equals(minute)
                || stamp.equals(minute + String.format(java.util.Locale.ROOT, "%02d", local.getSecond())));
    }

    private Check verifyExpressBus(RouteLeg leg) {
        Optional<String> from = id("express", normalize(leg.fromName()));
        Optional<String> to = id("express", normalize(leg.toName()));
        if (from.isEmpty() || to.isEmpty()) return UNKNOWN;
        String day = leg.departure().atZoneSameInstant(KOREA).format(DAY);
        Optional<List<String[]>> rows = expressRows(from.get(), to.get(), day);
        if (rows.isEmpty() || rows.get().isEmpty()) return UNKNOWN;
        return rows.get().stream().filter(r -> sameSchedule(r, leg)).findFirst()
                .map(r -> new Check(Verdict.CONFIRMED, won(decimal(r[2]))))
                .orElse(new Check(Verdict.NOT_IN_OFFICIAL, null));
    }

    private static com.shg.trip.shgtrip.domain.routing.Fare won(java.math.BigDecimal amount) {
        return won(amount, com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_OFFICIAL);
    }

    private static com.shg.trip.shgtrip.domain.routing.Fare won(java.math.BigDecimal amount,
                                                                 com.shg.trip.shgtrip.domain.routing.Fare.Kind kind) {
        return amount == null || amount.signum() <= 0 ? null
                : new com.shg.trip.shgtrip.domain.routing.Fare(amount, "KRW", kind, ID);
    }

    /**
     * 시외버스. 시각표가 있는 날이면 같은 출발 시각 편을 찾는다. 그 뒤 날짜는 가장 가까운 날 같은 출발 시각 편의 운임을,
     * 없으면 그 구간 가장 싼 운임을 추정으로 쓴다(등급을 모른다).
     */
    private Check verifySuburbBus(RouteLeg leg) {
        Optional<String> from = id("suburb", normalize(leg.fromName()));
        Optional<String> to = id("suburb", normalize(leg.toName()));
        if (from.isEmpty() || to.isEmpty()) return UNKNOWN;
        LocalDate day = leg.departure().atZoneSameInstant(KOREA).toLocalDate();
        LocalDate today = LocalDate.now(clock.withZone(KOREA));
        String minute = leg.departure().atZoneSameInstant(KOREA).format(DateTimeFormatter.ofPattern("HHmm"));
        boolean inHorizon = !day.isBefore(today) && !day.isAfter(today.plusDays(SUBURB_HORIZON_DAYS));
        LocalDate asked = inHorizon ? day : today.plusDays(1);
        Optional<List<String[]>> rows = suburbRows(from.get(), to.get(), asked.format(DAY));
        if (rows.isEmpty() || rows.get().isEmpty()) return UNKNOWN;
        Optional<String[]> same = rows.get().stream().filter(r -> r[0].length() >= 12 && r[0].substring(8, 12)
                .equals(minute)).findFirst();
        if (inHorizon) {
            return rows.get().stream().filter(r -> sameSchedule(r, leg)).findFirst().map(r -> new Check(Verdict.CONFIRMED, won(decimal(r[2]))))
                    .orElse(new Check(Verdict.NOT_IN_OFFICIAL, null));
        }
        if (same.isPresent()) {
            return new Check(Verdict.UNKNOWN, won(decimal(same.get()[2]),
                    com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_TABLE));
        }
        return rows.get().stream().map(r -> decimal(r[2])).filter(java.util.Objects::nonNull)
                .min(java.math.BigDecimal::compareTo)
                .map(f -> new Check(Verdict.UNKNOWN, won(f, com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_ESTIMATE)))
                .orElse(UNKNOWN);
    }

    /** 국내선 항공. 같은 날 같은 출발 시각 편이 있으면 확정하고 편명·공시 운임(일반석 정상 운임, 할인 전)을 붙인다. */
    private Check verifyFlight(RouteLeg leg) {
        Optional<String> from = id("airport", airport(leg.fromName()));
        Optional<String> to = id("airport", airport(leg.toName()));
        if (from.isEmpty() || to.isEmpty()) return UNKNOWN;
        String day = leg.departure().atZoneSameInstant(KOREA).format(DAY);
        Optional<List<String[]>> rows = flightRows(from.get(), to.get(), day);
        if (rows.isEmpty() || rows.get().isEmpty()) return UNKNOWN;
        return rows.get().stream().filter(r -> sameSchedule(r, leg))
                .findFirst()
                .map(r -> new Check(Verdict.CONFIRMED, won(decimal(r[2]),
                        com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_TABLE), r[3].isBlank() ? null : r[3]))
                .orElse(new Check(Verdict.NOT_IN_OFFICIAL, null));
    }

    private Check verifyShip(RouteLeg leg) {
        String origin = port(leg.fromName());
        String destination = port(leg.toName());
        if (origin.isBlank() || destination.isBlank() || origin.equals(destination)) return UNKNOWN;
        Optional<String> from = id("port", origin);
        Optional<String> to = id("port", destination);
        if (from.isEmpty() || to.isEmpty() || from.equals(to)) return UNKNOWN;

        var departure = leg.departure().atZoneSameInstant(KOREA);
        var arrival = leg.arrival().atZoneSameInstant(KOREA);
        if (!arrival.isAfter(departure)) return UNKNOWN;
        String day = departure.format(DAY);
        String fromTime = departure.format(MINUTE);
        String toTime = arrival.format(MINUTE);
        var rows = rows(shipTimetables, from.get() + ":" + day, SHIP_API + "/GetShipOpratInfoList",
                Map.of("depNodeId", from.get(), "depPlandTime", day),
                r -> new String[]{port(r.path("depPlaceNm").asText()), port(r.path("arrPlaceNm").asText()),
                        r.path("depPlandTime").asText(), r.path("arrPlandTime").asText()});
        // 이 응답은 운항 예정 시각을 제공한다. 탑승·예약·선적 조건과 운임을 채우지 않는다.
        return rows.orElse(List.of()).stream().anyMatch(row -> row[0].equals(origin) && row[1].equals(destination)
                && row[2].equals(fromTime) && row[3].equals(toTime))
                ? new Check(Verdict.CONFIRMED, null) : UNKNOWN;
    }

    private static String port(String name) {
        return name == null ? "" : name.strip();
    }

    private static java.math.BigDecimal decimal(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            java.math.BigDecimal d = new java.math.BigDecimal(s);
            return d.signum() > 0 ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String airport(String name) {
        return AIRPORT_WORDS.matcher(normalize(name)).replaceAll("").trim();
    }

    static String normalize(String stopName) {
        if (stopName == null) return "";
        return CITY_TAG.matcher(stopName).replaceAll("").replaceAll("역$", "").trim();
    }

    /** 동시에 처음 쓰여도 목록은 한 번만 받는다. */
    private synchronized Optional<String> id(String kind, String name) {
        Cached<Map<String, String>> c = names.get(kind);
        Instant now = clock.instant();
        if (c == null || !c.expiresAt().isAfter(now)) {
            Names loaded = switch (kind) {
                case "train" -> loadStations();
                case "suburb" -> loadSuburbTerminals();
                case "airport" -> loadAirports();
                case "port" -> loadPorts();
                default -> loadTerminals();
            };
            c = new Cached<>(loaded.ids(), now.plus(loaded.complete() ? CACHE_TTL : LIST_RETRY));
            names.put(kind, c);
        }
        return Optional.ofNullable(c.value().get(name));
    }

    private Names loadStations() {
        Map<String, String> out = new HashMap<>();
        Optional<JsonNode> cities = call("/1613000/TrainInfo/GetCtyCodeList", Map.of());
        if (cities.isEmpty()) return new Names(out, false);
        boolean complete = true;
        for (JsonNode city : items(cities.get())) {
            Optional<JsonNode> stations = call("/1613000/TrainInfo/GetCtyAcctoTrainSttnList",
                    Map.of("cityCode", city.path("citycode").asText()));
            complete &= stations.isPresent();
            stations.ifPresent(j -> items(j).forEach(s -> out.put(s.path("nodename").asText(), s.path("nodeid").asText())));
        }
        return new Names(out, complete && !out.isEmpty());
    }

    private Names loadTerminals() {
        Map<String, String> out = new HashMap<>();
        for (int page = 1; ; page++) {
            Optional<JsonNode> j = call("/1613000/ExpBusInfo/GetExpBusTrminlList", Map.of("pageNo", String.valueOf(page)));
            if (j.isEmpty()) return new Names(out, false);
            List<JsonNode> rows = items(j.get());
            rows.forEach(t -> out.putIfAbsent(t.path("terminalNm").asText(), t.path("terminalId").asText()));
            if (rows.size() < LIST_ROWS) return new Names(out, !out.isEmpty());
        }
    }

    private Names loadSuburbTerminals() {
        Optional<JsonNode> j = call("/1613000/SuburbsBusInfo/GetSuberbsBusTrminlList", Map.of());
        if (j.isEmpty()) return new Names(new HashMap<>(), false);
        Map<String, String> out = new HashMap<>();
        items(j.get()).forEach(t -> out.putIfAbsent(normalize(t.path("terminalNm").asText()), t.path("terminalId").asText()));
        int total = j.get().path("response").path("body").path("totalCount").asInt(0);
        return new Names(out, !out.isEmpty() && total <= LIST_ROWS);
    }

    private Names loadAirports() {
        Optional<JsonNode> j = call("/1613000/DmstcFlightNvgInfo/GetArprtList", Map.of());
        if (j.isEmpty()) return new Names(new HashMap<>(), false);
        Map<String, String> out = new HashMap<>();
        items(j.get()).forEach(a -> out.putIfAbsent(airport(a.path("airportNm").asText()), a.path("airportId").asText()));
        return new Names(out, !out.isEmpty());
    }

    private Names loadPorts() {
        var response = call(SHIP_API + "/GetPortList", Map.of());
        Map<String, String> out = new HashMap<>();
        if (response.isEmpty()) return new Names(out, false);
        List<JsonNode> ports = items(response.get());
        int total = response.get().path("response").path("body").path("totalCount").asInt(-1);
        if (total < 1 || ports.size() != total) return new Names(out, false);
        var ambiguous = new java.util.HashSet<String>();
        for (var node : ports) {
            String name = port(node.path("nodeNm").asText());
            String id = node.path("nodeId").asText();
            if (name.isBlank() || !id.matches("SEA[0-9]+")) continue;
            String previous = out.putIfAbsent(name, id);
            if (previous != null && !previous.equals(id)) ambiguous.add(name);
        }
        ambiguous.forEach(out::remove);
        return new Names(out, !out.isEmpty());
    }

    private Optional<List<String[]>> suburbRows(String from, String to, String day) {
        return rows(suburbTimetables, from + ":" + to + ":" + day, "/1613000/SuburbsBusInfo/GetStrtpntAlocFndSuberbsBusInfo",
                Map.of("depTerminalId", from, "arrTerminalId", to, "depPlandTime", day),
                r -> new String[]{r.path("depPlandTime").asText(), r.path("arrPlandTime").asText(),
                        r.path("charge").asText("")});
    }

    private Optional<List<String[]>> flightRows(String from, String to, String day) {
        return rows(flightTimetables, from + ":" + to + ":" + day, "/1613000/DmstcFlightNvgInfo/GetFlightOpratInfoList",
                Map.of("depAirportId", from, "arrAirportId", to, "depPlandTime", day),
                r -> new String[]{r.path("depPlandTime").asText(), r.path("arrPlandTime").asText(),
                        r.path("economyCharge").asText(""), r.path("vihicleId").asText("")});
    }

    private Optional<List<String[]>> rows(Map<String, Cached<List<String[]>>> cache, String key, String path,
                                          Map<String, String> params,
                                          java.util.function.Function<JsonNode, String[]> row) {
        Cached<List<String[]>> c = cache.get(key);
        if (c != null && c.expiresAt().isAfter(clock.instant())) return Optional.of(c.value());
        Optional<JsonNode> j = call(path, params);
        if (j.isEmpty()) return Optional.empty();
        List<String[]> rows = items(j.get()).stream().map(row).toList();
        put(cache, key, rows);
        return Optional.of(rows);
    }

    /** 캐시된 경로에도 검증은 매번 돌므로 시간표를 캐시하지 않으면 TAGO 한도를 구간마다 쓴다. */
    private TagoTrainTimetable.Result trains(String from, String to, LocalDate day) {
        String key = from + ":" + to + ":" + day;
        Cached<TagoTrainTimetable.Result> c = trainTimetables.get(key);
        if (c != null && c.expiresAt().isAfter(clock.instant())) return c.value();
        TagoTrainTimetable.Result r = trains.trains(from, to, day);
        if (r.status() != RouteStatus.UNAVAILABLE) put(trainTimetables, key, r);
        return r;
    }

    private Optional<List<String[]>> expressRows(String from, String to, String day) {
        String key = from + ":" + to + ":" + day;
        Cached<List<String[]>> c = timetables.get(key);
        if (c != null && c.expiresAt().isAfter(clock.instant())) return Optional.of(c.value());
        Optional<JsonNode> j = call("/1613000/ExpBusInfo/GetStrtpntAlocFndExpbusInfo",
                Map.of("depTerminalId", from, "arrTerminalId", to, "depPlandTime", day));
        if (j.isEmpty()) return Optional.empty();
        List<String[]> rows = items(j.get()).stream()
                .map(r -> new String[]{r.path("depPlandTime").asText(), r.path("arrPlandTime").asText(),
                        r.path("charge").asText("")}).toList();
        put(timetables, key, rows);
        return Optional.of(rows);
    }

    private <T> void put(Map<String, Cached<T>> cache, String key, T value) {
        Instant now = clock.instant();
        if (cache.size() >= TIMETABLE_CACHE_SWEEP) cache.values().removeIf(x -> !x.expiresAt().isAfter(now));
        cache.put(key, new Cached<>(value, now.plus(CACHE_TTL)));
    }

    private Optional<JsonNode> call(String path, Map<String, String> extra) {
        if (settings.serviceKey() == null || settings.serviceKey().isBlank()) return Optional.empty();
        if (!budget.tryAcquire(TagoTrainTimetable.PROVIDER_ID, settings.dailyLimit(), 0, 0, KOREA)) return Optional.empty();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("serviceKey", settings.serviceKey());
        params.put("_type", "json");
        params.put("numOfRows", String.valueOf(LIST_ROWS));
        params.putAll(extra);
        try {
            RoutingHttp.Response r = http.get(RoutingHttp.uri(settings.baseUrl(), path, params), Map.of(), settings.timeout());
            if (!r.ok()) return Optional.empty();
            JsonNode root = mapper.readTree(r.body());
            return "00".equals(root.path("response").path("header").path("resultCode").asText())
                    ? Optional.of(root) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** TAGO는 한 건이면 객체로, 없으면 빈 문자열로 준다. */
    private static List<JsonNode> items(JsonNode root) {
        JsonNode item = root.path("response").path("body").path("items").path("item");
        if (item.isArray()) {
            List<JsonNode> out = new java.util.ArrayList<>();
            item.forEach(out::add);
            return out;
        }
        return item.isObject() ? List.of(item) : List.of();
    }
}
