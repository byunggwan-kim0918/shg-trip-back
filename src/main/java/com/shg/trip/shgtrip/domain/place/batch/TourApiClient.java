package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** 관광공사 요청은 로컬과 배치에서 같은 PostgreSQL 일일 장부를 사용한다. */
@Slf4j
@Component
@Profile("batch")
public class TourApiClient {

    private static final String BASE_URL = "https://apis.data.go.kr/B551011/KorService2/";
    private static final String ACCESS_OPERATION = "detailWithTour2";
    private static final Set<String> OPERATIONS = Set.of("areaBasedList2", "areaBasedSyncList2", "searchKeyword2",
            "detailIntro2", "detailInfo2", "detailCommon2", "detailImage2", "searchFestival2");
    private static final Set<String> ACCESS_OPERATIONS = Set.of("areaCode2", "categoryCode2", "areaBasedList2",
            "locationBasedList2", "searchKeyword2", "detailCommon2", "detailIntro2", "detailInfo2",
            "detailImage2", ACCESS_OPERATION, "areaBasedSyncList2", "ldongCode2", "lclsSystmCode2");

    public enum Service {
        KOREAN(BASE_URL, "tourapi:", "tourapi-cache:", OPERATIONS),
        ACCESSIBILITY("https://apis.data.go.kr/B551011/KorWithService2/", "tourapi-with:", "tourwith:", ACCESS_OPERATIONS);

        final String url, ledger, cache;
        final Set<String> operations;

        Service(String url, String ledger, String cache, Set<String> operations) {
            this.url = url;
            this.ledger = ledger;
            this.cache = cache;
            this.operations = operations;
        }
    }

    private static final java.util.regex.Pattern XML_CODE = java.util.regex.Pattern.compile(
            "<returnReasonCode>([0-9]{1,4})</returnReasonCode>");
    private static final String RATE_EXCEEDED = "LIMITED_NUMBER_OF_SERVICE_REQUESTS_PER_SECOND_EXCEEDS_ERROR";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 한도 초과는 JSON이 아니라 이 오류 이름을 담은 XML로 온다. */
    private static final String LIMIT_EXCEEDED = "LIMITED_NUMBER_OF_SERVICE_REQUESTS_EXCEEDS_ERROR";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Clock clock;
    private final TransactionTemplate transactions;

    @Value("${batch.tourapi.service-key:}")
    private String serviceKey;

    @Value("${batch.tourapi.operation-limits:}")
    private String operationLimits = "";

    @Value("${batch.tourapi.accessibility.service-key:}")
    private String accessibilityKey = "";

    @Value("${batch.tourapi.accessibility.daily-limit:1000}")
    private int accessibilityDailyLimit = 1000;

    @Value("${batch.tourapi.accessibility.valid-from:2026-12-02}")
    private String accessibilityFrom = "2026-12-02";

    @Value("${batch.tourapi.accessibility.valid-until:2028-12-02}")
    private String accessibilityUntil = "2028-12-02";

    private final Map<String, Integer> cacheHits = new java.util.concurrent.ConcurrentHashMap<>();

    @Value("${batch.tourapi.cache-hours:6}")
    private int cacheHours = 6;

    /** 개발 계정 기본 한도와 확인되지 않은 개별 기능의 내부 상한. */
    @Value("${batch.tourapi.daily-limit:1000}")
    private int baseDailyLimit = 1000;

    /** 국문 서비스 전체에 적용하는 승인 한도와 기간. */
    @Value("${batch.tourapi.raised-daily-limit:100000}")
    private int raisedDailyLimit = 100_000;

    @Value("${batch.tourapi.raised-until:2026-12-31}")
    private String raisedUntil = "2026-12-31";

    /** 한도를 다 쓰지 않고 남겨 둘 몫(같은 날 다른 실행·수동 조회 몫). */
    @Value("${batch.tourapi.reserve-ratio:0.05}")
    private double reserveRatio = 0.05;

    /** 공급처가 초당 처리량을 넘으면 429로 거절한다. 모든 스레드가 이 간격을 나눠 쓴다. */
    @Value("${batch.tourapi.max-calls-per-second:5}")
    private double maxCallsPerSecond = 5;

    private static final int MAX_RETRIES = 4;
    private final Object pace = new Object();
    private long nextCallAt;
    private final Map<String, LocalDate> loggedQuota = new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    public TourApiClient(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this(jdbc, objectMapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build(),
                Clock.system(KST));
    }

    TourApiClient(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper, HttpClient httpClient, Clock clock) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.clock = clock;
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(
                java.util.Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
        this.transactions.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 한도를 다 썼거나 공급처가 한도 초과를 알린 경우. 그날 남은 호출은 다음 실행으로 미룬다. */
    public static final class QuotaExhausted extends Exception {
        QuotaExhausted(String message) {
            super(message);
        }
    }

    /** 응답을 읽지 못한 경우(HTTP 오류·키 오류·판독 실패). */
    public static final class Unavailable extends Exception {
        Unavailable(String message) {
            super(message);
        }
    }

    public boolean configured() {
        return serviceKey != null && !serviceKey.isBlank();
    }

    public boolean accessibilityConfigured() {
        return accessibilityKey != null && !accessibilityKey.isBlank() && accessActive(today());
    }

    public int dailyLimit() {
        return serviceLimit(Service.KOREAN, today());
    }

    private boolean raisedOn(LocalDate day) {
        return raisedUntil != null && !raisedUntil.isBlank() && !day.isAfter(LocalDate.parse(raisedUntil));
    }

    private boolean accessActive(LocalDate day) {
        return !day.isBefore(LocalDate.parse(accessibilityFrom)) && !day.isAfter(LocalDate.parse(accessibilityUntil));
    }

    private int serviceLimit(Service service, LocalDate day) {
        if (service == Service.ACCESSIBILITY) return accessActive(day) ? withReserve(accessibilityDailyLimit) : 0;
        return withReserve(raisedOn(day) ? raisedDailyLimit : baseDailyLimit);
    }

    private int operationLimit(Service service, String operation, LocalDate day) {
        if (service == Service.ACCESSIBILITY) return serviceLimit(service, day);
        return withReserve(raisedOn(day) ? operationCeilings().getOrDefault(operation, baseDailyLimit) : baseDailyLimit);
    }

    private Map<String, Integer> operationCeilings() {
        Map<String, Integer> limits = new HashMap<>();
        if (operationLimits.isBlank()) return limits;
        for (String entry : operationLimits.split(",")) {
            String[] pair = entry.strip().split("=", -1);
            if (pair.length != 2 || !OPERATIONS.contains(pair[0])) {
                throw new IllegalArgumentException("TourAPI 기능별 한도 설정 형식 오류");
            }
            int limit = Integer.parseInt(pair[1]);
            if (limit < 0 || limit > raisedDailyLimit || limits.putIfAbsent(pair[0], limit) != null) {
                throw new IllegalArgumentException("TourAPI 기능별 한도 범위 또는 중복 설정 오류");
            }
        }
        return limits;
    }

    private int withReserve(int limit) {
        if (limit < 0 || reserveRatio < 0 || reserveRatio >= 1 || !Double.isFinite(reserveRatio)) {
            throw new IllegalArgumentException("TourAPI 호출 한도 설정 오류");
        }
        return (int) Math.floor(limit * (1 - reserveRatio));
    }

    public int usedToday(String operation) {
        return usage(serviceFor(operation), operation, today()).calls();
    }

    private static Service serviceFor(String operation) {
        return ACCESS_OPERATION.equals(operation) ? Service.ACCESSIBILITY : Service.KOREAN;
    }

    public int remainingToday(String operation) {
        return remainingToday(serviceFor(operation), operation);
    }

    public int remainingToday(Service service, String operation) {
        LocalDate day = today();
        Usage row = usage(service, operation, day);
        int left = row.exhausted() ? 0 : Math.max(0, operationLimit(service, operation, day) - row.calls());
        return Math.min(left, remainingService(service, day));
    }

    private int remainingService(Service service, LocalDate day) {
        Integer used = jdbc.queryForObject("""
                SELECT COALESCE(SUM(calls), 0) FROM api_call_usage WHERE day = :d
                  AND ((starts_with(provider, :prefix) AND provider <> 'tourapi:detailWithTour2')
                    OR (:access AND provider = 'tourapi:detailWithTour2'))
                """, new MapSqlParameterSource("d", day).addValue("prefix", service.ledger)
                .addValue("access", service == Service.ACCESSIBILITY), Integer.class);
        return Math.max(0, serviceLimit(service, day) - (used == null ? 0 : used));
    }

    public void purgeExpiredCache() {
        jdbc.getJdbcTemplate().update("DELETE FROM provider_records WHERE (starts_with(provider, 'tourapi-cache:') OR starts_with(provider, 'tourwith:')) "
                + "AND fetched_at < now() - interval '24 hours'");
    }

    public void logUsage() {
        LocalDate day = today();
        var rows = jdbc.queryForList("""
                SELECT provider, calls, ok_calls, failed_calls, exhausted_at IS NOT NULL AS exhausted
                FROM api_call_usage WHERE day = :d AND (starts_with(provider, 'tourapi:') OR starts_with(provider, 'tourapi-with:')) ORDER BY provider
                """, new MapSqlParameterSource("d", day));
        log.info("TourAPI {} KST 국문 잔여 {}/{}건, 무장애 잔여 {}/{}건, 기능별 요청 결과 {}, 캐시 적중 {}", day,
                remainingService(Service.KOREAN, day), serviceLimit(Service.KOREAN, day),
                remainingService(Service.ACCESSIBILITY, day), serviceLimit(Service.ACCESSIBILITY, day),
                rows, cacheHits);
    }

    public JsonNode call(String operation, String query) throws QuotaExhausted, Unavailable {
        return call(serviceFor(operation), operation, query);
    }

    public JsonNode call(Service service, String operation, String query) throws QuotaExhausted, Unavailable {
        if (!service.operations.contains(operation)) throw new Unavailable("등록되지 않은 TourAPI 기능");
        if (service == Service.ACCESSIBILITY && !accessActive(today())) throw new Unavailable("무장애 서비스 활용 기간 밖");
        String key = service == Service.ACCESSIBILITY ? accessibilityKey : serviceKey;
        if (key == null || key.isBlank()) throw new Unavailable(operation + " 서비스키 없음");
        String normalized = normalize(query);
        var cacheKey = cacheKey(service, operation, key, normalized);
        int freshness = Math.min(cacheHours, operation.startsWith("areaBased") ? 1 : 24);
        if (freshness > 0) {
            String cached = jdbc.query("""
                    SELECT payload::text FROM provider_records WHERE provider = :p AND record_id = :id
                      AND fetched_at > now() - :hours * interval '1 hour'
                    """, cacheKey.addValue("hours", freshness), rs -> rs.next() ? rs.getString(1) : null);
            if (cached != null) {
                cacheHits.merge(service.ledger + operation, 1, Integer::sum);
                return parse(operation, cached);
            }
        }
        URI uri;
        try {
            uri = URI.create(service.url + operation + "?serviceKey=" + key
                    + "&MobileOS=ETC&MobileApp=shgtrip&_type=json&" + normalized);
        } catch (IllegalArgumentException e) {
            throw new Unavailable(operation + " 주소를 만들 수 없다(서비스키·질의 형식)");
        }
        JsonNode root = send(service, operation, uri);
        if (freshness > 0) {
            jdbc.update("""
                    INSERT INTO provider_records (provider, record_id, payload) VALUES (:p, :id, CAST(:body AS jsonb))
                    ON CONFLICT (provider, record_id) DO UPDATE SET payload = EXCLUDED.payload, fetched_at = now()
                    """, cacheKey.addValue("body", root.toString()));
        }
        return root;
    }

    void evictDetails(String contentId, List<Integer> contentTypes) {
        String id = "contentId=" + contentId;
        evict("detailCommon2", serviceKey, id);
        evict("detailImage2", serviceKey, id + "&imageYN=Y&numOfRows=20");

        for (int type : contentTypes) {
            String typed = id + "&contentTypeId=" + type;
            evict("detailIntro2", serviceKey, typed);
            evict("detailInfo2", serviceKey, typed);
        }
    }

    void evictAccessibilityDetail(String contentId) {
        evict(Service.ACCESSIBILITY, ACCESS_OPERATION, accessibilityKey, "contentId=" + contentId);
    }

    private void evict(String operation, String key, String query) {
        evict(Service.KOREAN, operation, key, query);
    }

    private void evict(Service service, String operation, String key, String query) {
        jdbc.update("DELETE FROM provider_records WHERE provider = :p AND record_id = :id",
                cacheKey(service, operation, key, normalize(query)));
    }

    private static MapSqlParameterSource cacheKey(Service service, String operation, String key, String normalized) {
        return new MapSqlParameterSource("p", service.cache + operation)
                .addValue("id", hash(key + "\n" + normalized));
    }

    private static String normalize(String query) {
        return Arrays.stream(query.split("&")).filter(part -> !part.isBlank()).sorted()
                .collect(Collectors.joining("&"));
    }

    private JsonNode send(Service service, String operation, URI uri) throws QuotaExhausted, Unavailable {
        for (int attempt = 0; ; attempt++) {
            LocalDate day;
            HttpResponse<String> response;
            try {
                waitTurn();
                day = today();
                if (!reserve(service, operation, day)) throw new QuotaExhausted(operation + " 오늘 호출 상한 또는 공급처 소진");
                try {
                    response = httpClient.send(HttpRequest.newBuilder().uri(uri).timeout(Duration.ofSeconds(30))
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
                } catch (java.io.IOException | InterruptedException e) {
                    countResult(service, operation, day, false, false);
                    throw e;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Unavailable(operation + " 인터럽트");
            } catch (java.io.IOException e) {
                if (attempt >= MAX_RETRIES) throw new Unavailable(operation + " 연결 실패");
                backoff(attempt, null);
                continue;
            }
            var reportedLimit = rateHeader(response, "Limit");
            var reportedRemaining = rateHeader(response, "Remaining");
            if (reportedLimit.isPresent() && !day.equals(loggedQuota.put(service.ledger + operation, day))) {
                log.info("TourAPI {} {} 공급처 한도 헤더 limit={} remaining={} reset={}", service, operation, reportedLimit.get(),
                        reportedRemaining.orElse("미제공"), rateHeader(response, "Reset").orElse("미제공"));
            }
            // 외부 작업이 같은 키를 쓰면 공급처 잔여가 로컬 장부보다 먼저 줄어든다.
            boolean reserveReached = reportedLimit.isPresent() && reportedRemaining.isPresent()
                    && Long.parseLong(reportedRemaining.get()) <= Math.floor(Long.parseLong(reportedLimit.get()) * reserveRatio);
            String body = response.body() == null ? "" : response.body();
            String code = responseCode(body);
            boolean exhausted = body.contains(LIMIT_EXCEEDED) || "22".equals(code);
            boolean rateLimited = body.contains(RATE_EXCEEDED) || "23".equals(code) || response.statusCode() == 429;
            boolean ok = response.statusCode() == 200 && ("0000".equals(code) || "00".equals(code));
            countResult(service, operation, day, ok, exhausted || (ok && reserveReached));
            if (exhausted) throw new QuotaExhausted(operation + " 공급처가 한도 초과를 알렸다");
            if (ok) return parse(operation, body);
            if (attempt >= MAX_RETRIES || (!rateLimited && response.statusCode() < 500)) {
                throw new Unavailable(operation + " HTTP " + response.statusCode()
                        + (code.isEmpty() ? "" : " resultCode=" + code));
            }
            backoff(attempt, response.headers().firstValue("retry-after").orElse(null));
        }
    }

    private static java.util.Optional<String> rateHeader(HttpResponse<?> response, String name) {
        return response.headers().firstValue("X-RateLimit-" + name)
                .or(() -> response.headers().firstValue("RateLimit-" + name))
                .filter(value -> value.matches("[0-9]{1,12}"));
    }

    private String responseCode(String body) {
        try {
            String code = objectMapper.readTree(body).path("response").path("header").path("resultCode").asText("");
            return code.matches("[0-9]{1,4}") ? code : "";
        } catch (Exception ignored) {
            var match = XML_CODE.matcher(body);
            return match.find() ? match.group(1) : "";
        }
    }

    private JsonNode parse(String operation, String body) throws Unavailable {
        try {
            return objectMapper.readTree(body);
        } catch (Exception ignored) {
            throw new Unavailable(operation + " 응답 판독 실패");
        }
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 응답의 item 목록. 결과가 없으면 빈 목록, 한 건이면 객체 하나로 온다. */
    public static List<JsonNode> items(JsonNode root) {
        JsonNode node = root.path("response").path("body").path("items");
        if (!node.isObject()) return List.of();
        JsonNode item = node.path("item");
        if (item.isArray()) {
            List<JsonNode> out = new ArrayList<>();
            item.forEach(out::add);
            return out;
        }
        return item.isObject() ? List.of(item) : List.of();
    }

    public static int totalCount(JsonNode root) {
        return root.path("response").path("body").path("totalCount").asInt(0);
    }

    public static boolean hasNextPage(JsonNode root, int requestedRows, int page) {
        JsonNode body = root.path("response").path("body");
        int pageSize = body.path("numOfRows").asInt(requestedRows);
        int total = totalCount(root);
        if (items(root).isEmpty()) return false;
        return total > 0 ? (long) page * Math.max(pageSize, 1) < total : items(root).size() >= requestedRows;
    }

    private void waitTurn() throws InterruptedException {
        long wait;
        synchronized (pace) {
            long now = System.nanoTime();
            if (!Double.isFinite(maxCallsPerSecond) || maxCallsPerSecond <= 0) {
                throw new IllegalArgumentException("TourAPI 초당 상한 설정 오류");
            }
            long interval = (long) (1_000_000_000L / maxCallsPerSecond);
            long at = Math.max(now, nextCallAt);
            nextCallAt = at + interval;
            wait = at - now;
        }
        if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
    }

    private void backoff(int attempt, String retryAfter) throws Unavailable {
        long ms = 1000L << attempt;
        if (retryAfter != null && retryAfter.strip().matches("[0-9]{1,9}")) {
            ms = Math.min(60_000, Long.parseLong(retryAfter.strip()) * 1000);
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("재시도 대기 중 인터럽트");
        }
    }

    /** 잠금 뒤의 같은 트랜잭션에서 전체 한도와 기능별 한도를 검사하고 요청 하나를 선점한다. */
    private boolean reserve(Service service, String operation, LocalDate day) {
        if (operationLimit(service, operation, day) == 0) return false;
        return Boolean.TRUE.equals(transactions.execute(status -> {
            jdbc.getJdbcTemplate().queryForList("SELECT pg_advisory_xact_lock(83402, 2)::text");
            if (remainingService(service, day) == 0) return false;
            Integer calls = jdbc.query("""
                    INSERT INTO api_call_usage (provider, day, calls) VALUES (:p, :d, 1)
                    ON CONFLICT (provider, day) DO UPDATE SET calls = api_call_usage.calls + 1
                        WHERE api_call_usage.calls < :limit AND api_call_usage.exhausted_at IS NULL
                    RETURNING calls
                    """, params(service, operation, day).addValue("limit", operationLimit(service, operation, day)),
                    rs -> rs.next() ? rs.getInt(1) : null);
            return calls != null;
        }));
    }

    private record Usage(int calls, boolean exhausted) {}

    private Usage usage(Service service, String operation, LocalDate day) {
        return jdbc.query("""
                SELECT calls, exhausted_at IS NOT NULL FROM api_call_usage WHERE provider = :p AND day = :d
                """, params(service, operation, day), rs -> rs.next() ? new Usage(rs.getInt(1), rs.getBoolean(2)) : new Usage(0, false));
    }

    private void countResult(Service service, String operation, LocalDate day, boolean ok, boolean exhausted) {
        jdbc.update("""
                UPDATE api_call_usage SET ok_calls = ok_calls + :ok, failed_calls = failed_calls + :failed,
                    exhausted_at = CASE WHEN :exhausted THEN coalesce(exhausted_at, now()) ELSE exhausted_at END
                WHERE provider = :p AND day = :d
                """, params(service, operation, day).addValue("ok", ok ? 1 : 0).addValue("failed", ok ? 0 : 1)
                .addValue("exhausted", exhausted));
    }

    private MapSqlParameterSource params(Service service, String operation, LocalDate day) {
        return new MapSqlParameterSource("p", service.ledger + operation).addValue("d", day);
    }

    LocalDate today() {
        return LocalDate.now(clock.withZone(KST));
    }
}
