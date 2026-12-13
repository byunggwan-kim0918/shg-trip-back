package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.config.OpenAIProperties;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmException.Kind;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Set;

/** OpenAI API 한 번 보내기와 오류 분류. 생성·배치 어댑터가 함께 쓴다. 재시도는 하지 않는다. */
@Component
public class OpenAIHttp {

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final String API_HOST = "api.openai.com";
    private static final long MAX_RETRY_AFTER_SEC = 120;

    private final HttpClient http;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String apiKey;

    @Autowired
    public OpenAIHttp(OpenAIProperties properties, ObjectMapper objectMapper) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build(), objectMapper, properties.baseUrl(),
                properties.apiKey());
    }

    OpenAIHttp(HttpClient http, ObjectMapper objectMapper, String baseUrl, String apiKey) {
        this.http = http;
        this.objectMapper = objectMapper;
        this.baseUrl = checkedBaseUrl(baseUrl);
        this.apiKey = apiKey;
    }

    /** 키가 실리는 주소라 OpenAI API 호스트의 https만 받는다. 모의 서버를 쓰는 로컬 주소만 http를 허용한다. */
    public static String checkedBaseUrl(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String host = uri.getHost();
        boolean local = host != null && LOCAL_HOSTS.contains(host);
        boolean openai = host != null && (host.equals(API_HOST) || host.endsWith("." + API_HOST));
        boolean allowed = local ? "http".equals(uri.getScheme()) || "https".equals(uri.getScheme())
                : openai && "https".equals(uri.getScheme());
        if (uri.getUserInfo() != null || !allowed) {
            // 주소 전체에는 자격 증명이 섞일 수 있어 호스트만 남긴다.
            throw new IllegalStateException("openai.base-url은 " + API_HOST + "의 https 주소여야 한다(받은 호스트: "
                    + host + ")");
        }
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    public ObjectMapper objectMapper() {
        return objectMapper;
    }

    public HttpRequest.Builder request(String path, Duration timeout) {
        if (!hasApiKey()) throw new LlmException(Kind.AUTH, "OPENAI_API_KEY가 없다");
        return HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + apiKey)
                .timeout(timeout);
    }

    public HttpRequest.Builder jsonPost(String path, Object body, Duration timeout) {
        try {
            return request(path, timeout).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        } catch (IOException e) {
            throw new LlmException(Kind.INVALID_REQUEST, "요청 본문 직렬화 실패", null, e);
        }
    }

    /** 2xx 본문. 그 밖의 상태와 전송 실패는 종류를 나눈 예외다. */
    public String send(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new LlmException(Kind.TRANSIENT, "OpenAI 연결 실패", null, e);
        } catch (HttpTimeoutException e) {
            throw new LlmException(Kind.TIMEOUT, "OpenAI 응답 시간 초과", null, e);
        } catch (IOException e) {
            throw new LlmException(Kind.UNKNOWN_OUTCOME, "OpenAI 응답 유실: " + e.getClass().getSimpleName(), null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(Kind.CANCELLED, "OpenAI 호출 중 중단", null, e);
        }
        int status = response.statusCode();
        if (status >= 200 && status < 300) return response.body();
        throw error(status, response.body(), retryAfter(response));
    }

    LlmException error(int status, String body, Duration retryAfter) {
        JsonNode error = readError(body);
        String code = error.path("code").asText("");
        String type = error.path("type").asText("");
        // 오류 문구에 요청 내용이 섞일 수 있어 상태와 코드만 남긴다.
        String message = "OpenAI HTTP " + status + (code.isEmpty() ? "" : " " + code) + (type.isEmpty() ? "" : " " + type);
        Kind kind;
        if (status == 429) {
            kind = "insufficient_quota".equals(code) || "insufficient_quota".equals(type) ? Kind.QUOTA_EXCEEDED
                    : Kind.RATE_LIMITED;
        } else if (status == 404) {
            kind = Kind.NOT_FOUND;
        } else if (status == 401 || status == 403) {
            kind = Kind.AUTH;
        } else if (status == 408) {
            kind = Kind.TIMEOUT;
        } else if (status >= 500) {
            kind = Kind.TRANSIENT;
        } else {
            kind = Kind.INVALID_REQUEST;
        }
        return new LlmException(kind, message, retryAfter, null);
    }

    private JsonNode readError(String body) {
        try {
            return body == null ? objectMapper.missingNode() : objectMapper.readTree(body).path("error");
        } catch (IOException e) {
            return objectMapper.missingNode();
        }
    }

    private static Duration retryAfter(HttpResponse<String> response) {
        return response.headers().firstValue("retry-after").map(v -> {
            try {
                return Duration.ofSeconds(Math.min(Long.parseLong(v.trim()), MAX_RETRY_AFTER_SEC));
            } catch (NumberFormatException e) {
                return null;
            }
        }).orElse(null);
    }
}
