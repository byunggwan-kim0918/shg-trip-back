package com.shg.trip.shgtrip.domain.routing;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 경로 공급자 HTTP 호출. 주소는 설정의 base URL에서만 만들고 리다이렉트를 따라가지 않는다.
 * 키가 쿼리에 실리는 공급자가 있어 예외 메시지에 URL을 넣지 않는다.
 */
@Component
public class RoutingHttp {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** 조회 한 번의 기한. 공급자 안에서 여러 번 부르는 요청(끝점 옮기기·넓혀 다시 묻기)도 이 시각을 넘기지 않는다. */
    private static final ThreadLocal<java.time.Instant> CALL_DEADLINE = new ThreadLocal<>();

    // 평문 http에 h2c 업그레이드를 붙이면 OTP(Grizzly)가 응답하지 않는다.
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public record Response(int status, String body, String otpRejection) {
        public Response(int status, String body) {
            this(status, body, null);
        }
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** 통신 자체가 실패했다. 메시지에 URL·키를 담지 않는다. */
    public static class CallFailed extends RuntimeException {
        public CallFailed(String reason) {
            super(reason);
        }
    }

    /** 같은 스레드에서 이 기한 안에 공급자를 부른다. */
    public static <T> T within(java.time.Instant deadline, java.util.function.Supplier<T> call) {
        java.time.Instant outer = CALL_DEADLINE.get();
        CALL_DEADLINE.set(outer != null && outer.isBefore(deadline) ? outer : deadline);
        try {
            return call.get();
        } finally {
            if (outer == null) CALL_DEADLINE.remove();
            else CALL_DEADLINE.set(outer);
        }
    }

    /** 남은 기한으로 줄인 제한시간. 기한이 지났으면 부르지 않는다. */
    public static Duration clamp(Duration timeout) {
        if (Thread.currentThread().isInterrupted()) throw new CallFailed("interrupted");
        java.time.Instant until = CALL_DEADLINE.get();
        if (until == null) return timeout;
        Duration left = Duration.between(java.time.Instant.now(), until);
        if (left.isNegative() || left.isZero()) throw new CallFailed("call deadline exceeded");
        return left.compareTo(timeout) < 0 ? left : timeout;
    }

    public Response get(URI uri, Map<String, String> headers, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(clamp(timeout)).GET();
        headers.forEach(b::header);
        return send(b.build());
    }

    public Response postJson(URI uri, String body, Map<String, String> headers, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(clamp(timeout))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        headers.forEach(b::header);
        return send(b.build());
    }

    private Response send(HttpRequest request) {
        long until = System.nanoTime() + clamp(request.timeout().orElseThrow()).toNanos();
        var exchange = client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            // 응답 헤더만 온 뒤 본문이 멎어도 같은 기한 안에서 소켓을 반납한다.
            HttpResponse<String> r = exchange.get(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);
            String rejection = r.statusCode() == 503 && request.headers().firstValue("X-SHG-Call").isPresent()
                    ? r.headers().firstValue("X-SHG-Guard").orElse(null) : null;
            return new Response(r.statusCode(), r.body(), rejection);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            cancelOtp(request);
            throw new CallFailed("timeout");
        } catch (InterruptedException e) {
            exchange.cancel(true);
            cancelOtp(request);
            Thread.currentThread().interrupt();
            throw new CallFailed("interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HttpTimeoutException) {
                cancelOtp(request);
                throw new CallFailed("timeout");
            }
            throw new CallFailed("io:" + cause.getClass().getSimpleName());
        }
    }

    // Grizzly는 클라이언트가 연결을 닫아도 실행 중인 RAPTOR 계산을 중단하지 않는다.
    private void cancelOtp(HttpRequest request) {
        request.headers().firstValue("X-SHG-Call").ifPresent(id -> {
            try {
                var cancel = HttpRequest.newBuilder(request.uri()).timeout(Duration.ofSeconds(1))
                        .header("X-SHG-Cancel", id).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
                client.sendAsync(cancel, HttpResponse.BodyHandlers.discarding());
            } catch (RuntimeException ignored) {
                // 취소 전달 실패 시에도 OTP가 최초 요청 기한에 계산을 중단한다.
            }
        });
    }

    /** base URL 뒤에 경로와 쿼리를 붙인다. 경로 조각은 호출부 상수만 넣는다. */
    public static URI uri(String baseUrl, String path, Map<String, String> query) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String q = new LinkedHashMap<>(query).entrySet().stream()
                .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
                .collect(Collectors.joining("&"));
        return URI.create(base + path + (q.isEmpty() ? "" : "?" + q));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** 원격 공급자는 https만 받는다. 로컬 OTP처럼 같은 호스트에서 도는 서버만 http를 허용한다. */
    public static void requireSafeBaseUrl(String id, String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) throw new IllegalStateException(id + ": base-url이 비었다");
        URI u = URI.create(baseUrl);
        String host = u.getHost();
        boolean local = "localhost".equals(host) || "127.0.0.1".equals(host);
        boolean https = "https".equals(u.getScheme());
        if (host == null || !(https || (local && "http".equals(u.getScheme())))) {
            throw new IllegalStateException(id + ": https 또는 로컬 http 주소만 쓸 수 있다");
        }
        if (u.getUserInfo() != null || u.getQuery() != null) {
            throw new IllegalStateException(id + ": base-url에 사용자 정보·쿼리를 넣지 않는다");
        }
    }
}
