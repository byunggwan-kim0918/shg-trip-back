package com.shg.trip.shgtrip.global.llm;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 작업 목적으로 경로를 골라 공급자 어댑터를 부른다. 끈 공급자 차단·일시 오류 재시도·비용 기록·지표를 여기서만 한다.
 * 다른 공급자나 다른 모델로 넘기는 대체 호출은 하지 않는다.
 */
@Slf4j
@Component
public class LlmGateway implements LlmClient {

    private static final long BACKOFF_MS = 500;
    /** 공급자가 알려 준 대기도 이보다 길면 이 값만 기다린다. 사용자가 기다리는 호출이 오래 묶이지 않게 한다. */
    private static final Duration MAX_RETRY_WAIT = Duration.ofSeconds(20);

    private final LlmRoutes routes;
    private final Map<LlmProvider, LlmProviderAdapter> adapters = new EnumMap<>(LlmProvider.class);
    private final LlmUsageMeter meter;
    private final MeterRegistry registry;

    public LlmGateway(LlmRoutes routes, List<LlmProviderAdapter> adapters, LlmUsageMeter meter,
                      ObjectProvider<MeterRegistry> registry) {
        this.routes = routes;
        adapters.forEach(a -> this.adapters.put(a.provider(), a));
        this.meter = meter;
        this.registry = registry.getIfAvailable();
    }

    @Override
    public LlmRoute route(LlmTask task) {
        return routes.route(task);
    }

    @Override
    public LlmResponse call(LlmRequest request) {
        LlmRoute route = routes.route(request.task());
        LlmProviderAdapter adapter = adapters.get(route.provider());
        if (!routes.enabled(route.provider()) || adapter == null) {
            count(route, "blocked");
            throw new LlmException(LlmException.Kind.PROVIDER_DISABLED,
                    "비활성 공급자 호출 차단: " + route.provider().key + " (" + route.task().key + ")");
        }
        for (int attempt = 1; ; attempt++) {
            long started = System.nanoTime();
            try {
                LlmResponse response = adapter.call(route, request);
                long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                LlmUsage usage = response.usage() != null ? response.usage() : estimated(route, request);
                response = response.withUsage(usage).withMillis(millis);
                meter.record(usage);
                observe(route, response, attempt, LlmPrompts.version(request.system()));
                return response;
            } catch (LlmException e) {
                count(route, e.kind().name().toLowerCase(Locale.ROOT));
                // 결과를 모르는 호출도 공급자가 처리했을 수 있어 예산에는 상한 추정으로 센다.
                if (e.usage() != null) meter.record(e.usage());
                else if (e.maybeBilled()) meter.record(estimated(route, request));
                boolean retry = attempt < route.maxAttempts()
                        && (e.retryable() || (route.retryTimeouts() && e.kind() == LlmException.Kind.TIMEOUT));
                log.warn("LLM 호출 실패 task={} provider={} model={} kind={} attempt={}/{}: {}", route.task().key,
                        route.provider().key, route.model(), e.kind(), attempt, route.maxAttempts(), e.getMessage());
                if (!retry) throw e;
                sleep(backoff(e, attempt));
            }
        }
    }

    private static LlmUsage estimated(LlmRoute route, LlmRequest request) {
        return LlmUsage.estimated(route.provider(), route.model(), request.estimatedInputTokens(),
                route.outputTokens(request.maxOutputTokens()));
    }

    /** 시도 횟수만큼 실패했을 때 재시도 사이에 기다릴 수 있는 가장 긴 합. 사용자 대기 상한을 정하는 쪽이 쓴다. */
    public static Duration longestRetryWait(int maxAttempts) {
        long millis = 0;
        for (int attempt = 1; attempt < maxAttempts; attempt++) {
            millis += Math.max(BACKOFF_MS * attempt, MAX_RETRY_WAIT.toMillis());
        }
        return Duration.ofMillis(millis);
    }

    private static long backoff(LlmException e, int attempt) {
        long base = BACKOFF_MS * attempt;
        if (e.retryAfter() == null) return base;
        return Math.max(base, Math.min(e.retryAfter().toMillis(), MAX_RETRY_WAIT.toMillis()));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new LlmException(LlmException.Kind.CANCELLED, "재시도 대기 중 중단", null, ie);
        }
    }

    private void observe(LlmRoute route, LlmResponse response, int attempt, String promptVersion) {
        LlmUsage u = response.usage();
        log.info("LLM 호출 task={} provider={} model={} prompt={} status={} attempt={} {}ms 입력={} 캐시읽음={} 캐시쓰기={} 출력={} 추론={}{}",
                route.task().key, route.provider().key, route.model(), promptVersion, response.status(), attempt,
                response.millis(),
                u.inputTokens(), u.cacheReadTokens(), u.cacheWriteTokens(), u.outputTokens(), u.reasoningTokens(),
                u.reported() ? "" : " (사용량 없음, 상한 추정)");
        if (registry == null) return;
        count(route, response.status().name().toLowerCase(Locale.ROOT));
        Timer.builder("llm.call.duration").tags(tags(route)).register(registry)
                .record(response.millis(), TimeUnit.MILLISECONDS);
        tokens(route, "input", u.inputTokens());
        tokens(route, "cache_read", u.cacheReadTokens());
        tokens(route, "cache_write", u.cacheWriteTokens());
        tokens(route, "output", u.outputTokens());
        tokens(route, "reasoning", u.reasoningTokens());
    }

    private void count(LlmRoute route, String outcome) {
        if (registry == null) return;
        Counter.builder("llm.calls").tags(tags(route)).tag("outcome", outcome).register(registry).increment();
    }

    private void tokens(LlmRoute route, String type, long value) {
        if (value <= 0) return;
        Counter.builder("llm.tokens").tags(tags(route)).tag("type", type).register(registry).increment(value);
    }

    private static String[] tags(LlmRoute route) {
        return new String[]{"task", route.task().key, "provider", route.provider().key, "model", route.model()};
    }
}
