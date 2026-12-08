package com.shg.trip.shgtrip.global.llm.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 경로마다 정해 둔 응답을 차례로 돌려주고 받은 요청을 남기는 로컬 OpenAI 모의 서버. */
final class MockOpenAIServer implements AutoCloseable {

    static final String API_KEY = "sk-test-not-a-real-key";

    record Reply(int status, String body, Map<String, String> headers, long delayMs) {
    }

    record Received(String method, String path, String authorization, String contentType, String body) {
    }

    private final HttpServer server;
    private final Map<String, Deque<Reply>> replies = new HashMap<>();
    final List<Received> received = Collections.synchronizedList(new ArrayList<>());

    MockOpenAIServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    OpenAIHttp http() {
        return new OpenAIHttp(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build(), new ObjectMapper(), baseUrl(), API_KEY);
    }

    MockOpenAIServer on(String methodAndPath, int status, String body) {
        return on(methodAndPath, new Reply(status, body, Map.of(), 0));
    }

    synchronized MockOpenAIServer on(String methodAndPath, Reply reply) {
        replies.computeIfAbsent(methodAndPath, k -> new ArrayDeque<>()).add(reply);
        return this;
    }

    List<Received> received(String methodAndPath) {
        synchronized (received) {
            return received.stream().filter(r -> (r.method() + " " + r.path()).equals(methodAndPath)).toList();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().replaceFirst("^/v1", "");
        String key = exchange.getRequestMethod() + " " + path;
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        received.add(new Received(exchange.getRequestMethod(), path,
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("Content-Type"), body));
        Reply reply;
        synchronized (this) {
            Deque<Reply> queue = replies.get(key);
            reply = queue == null || queue.isEmpty() ? new Reply(404, "{\"error\":{\"code\":\"not_found\"}}",
                    Map.of(), 0) : queue.size() == 1 ? queue.peek() : queue.poll();
        }
        if (reply.delayMs() > 0) {
            try {
                Thread.sleep(reply.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        reply.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        try {
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        } catch (IOException ignored) {
            // 클라이언트가 시간 제한으로 먼저 끊으면 쓰기가 실패한다.
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
