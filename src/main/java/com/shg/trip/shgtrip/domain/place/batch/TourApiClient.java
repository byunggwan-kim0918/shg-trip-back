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

/**
 * 관광공사 TourAPI(KorService2) 호출 한 곳. 공급처 한도가 하루 단위라 사용량을 api_call_usage에 날짜별로 남기고, 실행이 나뉘어도
 * 같은 날 합계로 한도를 센다. 증량 기간(batch.tourapi.raised-until)이 지나면 기본 한도로 돌아간다.
 */
@Slf4j
@Component
@Profile("batch")
public class TourApiClient {

    private static final String BASE_URL = "https://apis.data.go.kr/B551011/KorService2/";
    private static final String PROVIDER = "tourapi";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 한도 초과는 JSON이 아니라 이 오류 이름을 담은 XML로 온다. */
    private static final String LIMIT_EXCEEDED = "LIMITED_NUMBER_OF_SERVICE_REQUESTS_EXCEEDS_ERROR";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Clock clock;

    @Value("${batch.tourapi.service-key:}")
    private String serviceKey;

    /** 개발 계정 기본 한도(기능별 하루 1,000건). */
    @Value("${batch.tourapi.daily-limit:1000}")
    private int baseDailyLimit = 1000;

    /** 증량 승인 한도와 기간. 기간 뒤에는 기본 한도로 돌아간다. */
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

    /** 오늘 쓸 수 있는 기능별 한도(남겨 둘 몫을 뺀 값). */
    public int dailyLimit() {
        LocalDate today = LocalDate.now(clock.withZone(KST));
        int limit = !today.isAfter(LocalDate.parse(raisedUntil)) ? raisedDailyLimit : baseDailyLimit;
        return (int) Math.floor(limit * (1 - reserveRatio));
    }

    public int usedToday(String operation) {
        Integer used = jdbc.query("SELECT calls FROM api_call_usage WHERE provider = :p AND day = :d",
                new MapSqlParameterSource("p", PROVIDER + ":" + operation).addValue("d", today()),
                rs -> rs.next() ? rs.getInt(1) : 0);
        return used == null ? 0 : used;
    }

    /** 공급처가 오늘 한도 초과를 알린 기능은 0이다. 내부 한도와 공급처 실제 한도가 다를 수 있어서다. */
    public int remainingToday(String operation) {
        Boolean exhausted = jdbc.query("SELECT exhausted_at IS NOT NULL FROM api_call_usage WHERE provider = :p AND day = :d",
                new MapSqlParameterSource("p", PROVIDER + ":" + operation).addValue("d", today()),
                rs -> rs.next() && rs.getBoolean(1));
        return Boolean.TRUE.equals(exhausted) ? 0 : Math.max(0, dailyLimit() - usedToday(operation));
    }

    /** 한 번 부른다. 호출 전에 오늘 사용량을 하나 올려 한도를 넘기면 부르지 않는다. */
    public JsonNode call(String operation, String query) throws QuotaExhausted, Unavailable {
        if (!configured()) throw new Unavailable("TOUR_API_SERVICE_KEY 없음");
        if (!reserve(operation)) {
            throw new QuotaExhausted(operation + " 오늘 한도를 다 썼다(내부 " + dailyLimit() + "건 또는 공급처 한도 초과 응답)");
        }
        String url = BASE_URL + operation + "?serviceKey=" + serviceKey
                + "&MobileOS=ETC&MobileApp=shgtrip&_type=json&" + query;
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            // 예외 메시지에 서비스키가 든 주소가 실리므로 기능 이름만 남긴다.
            throw new Unavailable(operation + " 주소를 만들 수 없다(서비스키·질의 형식)");
        }
        HttpResponse<String> response = null;
        for (int attempt = 0; ; attempt++) {
            try {
                waitTurn();
                response = httpClient.send(HttpRequest.newBuilder().uri(uri).timeout(Duration.ofSeconds(30))
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Unavailable(operation + " 인터럽트");
            } catch (java.io.IOException e) {
                if (attempt >= MAX_RETRIES) throw new Unavailable(operation + " " + e.getMessage());
                backoff(attempt, null);
                continue;
            }
            if ((response.statusCode() == 429 || response.statusCode() >= 500) && attempt < MAX_RETRIES
                    && !String.valueOf(response.body()).contains(LIMIT_EXCEEDED)) {
                backoff(attempt, response.headers().firstValue("retry-after").orElse(null));
                countRetry(operation);
                continue;
            }
            break;
        }
        String body = response.body() == null ? "" : response.body();
        if (body.contains(LIMIT_EXCEEDED)) {
            markExhausted(operation);
            throw new QuotaExhausted(operation + " 공급처가 한도 초과를 알렸다");
        }
        if (response.statusCode() != 200) {
            countResult(operation, false);
            throw new Unavailable(operation + " HTTP " + response.statusCode());
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new Unavailable(operation + " 응답 판독 실패: " + body.substring(0, Math.min(200, body.length())));
        }
        String code = root.path("response").path("header").path("resultCode").asText("");
        countResult(operation, "0000".equals(code));
        if (!"0000".equals(code)) throw new Unavailable(operation + " resultCode=" + code);
        return root;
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

    private void waitTurn() throws InterruptedException {
        long wait;
        synchronized (pace) {
            long now = System.nanoTime();
            long interval = (long) (1_000_000_000L / Math.max(0.1, maxCallsPerSecond));
            long at = Math.max(now, nextCallAt);
            nextCallAt = at + interval;
            wait = at - now;
        }
        if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
    }

    private void backoff(int attempt, String retryAfter) throws Unavailable {
        long ms = 1000L << attempt;
        if (retryAfter != null && retryAfter.strip().matches("\\d+")) ms = Math.min(60_000, Long.parseLong(retryAfter.strip()) * 1000);
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("재시도 대기 중 인터럽트");
        }
    }

    /** 한도 안이고 공급처가 소진을 알리지 않았으면 요청 하나를 센다. 여러 스레드가 함께 불러도 한도를 넘겨 세지 않는다. */
    private boolean reserve(String operation) {
        Integer calls = jdbc.query("""
                INSERT INTO api_call_usage (provider, day, calls) VALUES (:p, :d, 1)
                ON CONFLICT (provider, day) DO UPDATE SET calls = api_call_usage.calls + 1
                    WHERE api_call_usage.calls < :limit AND api_call_usage.exhausted_at IS NULL
                RETURNING calls
                """, usage(operation).addValue("limit", dailyLimit()), rs -> rs.next() ? rs.getInt(1) : null);
        return calls != null && calls <= dailyLimit();
    }

    private void countRetry(String operation) {
        jdbc.update("UPDATE api_call_usage SET calls = calls + 1 WHERE provider = :p AND day = :d", usage(operation));
    }

    private void countResult(String operation, boolean ok) {
        jdbc.update("UPDATE api_call_usage SET " + (ok ? "ok_calls = ok_calls + 1" : "failed_calls = failed_calls + 1")
                + " WHERE provider = :p AND day = :d", usage(operation));
    }

    private void markExhausted(String operation) {
        jdbc.update("UPDATE api_call_usage SET exhausted_at = coalesce(exhausted_at, now()), failed_calls = failed_calls + 1 "
                + "WHERE provider = :p AND day = :d", usage(operation));
        log.warn("TourAPI {} 공급처 한도 초과 응답(오늘 요청 {}건) - 이 기능의 남은 작업은 다음 실행으로 미룬다",
                operation, usedToday(operation));
    }

    private MapSqlParameterSource usage(String operation) {
        return new MapSqlParameterSource("p", PROVIDER + ":" + operation).addValue("d", today());
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(KST));
    }
}
