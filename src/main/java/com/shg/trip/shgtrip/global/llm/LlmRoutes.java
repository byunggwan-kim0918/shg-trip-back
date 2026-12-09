package com.shg.trip.shgtrip.global.llm;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 설정을 기동할 때 한 번 검증해 작업별 경로로 굳힌다. 실행 중에는 바뀌지 않아, 공급자를 바꾸려면 설정을 고쳐 다시 배포한다.
 * 진행 중인 요청과 배치는 시작할 때 고른 경로로 끝난다.
 */
@Component
public class LlmRoutes {

    static final Set<String> CACHE_TTLS = Set.of("30m", "12h");
    private static final int MAX_ATTEMPTS_CEILING = 5;

    private final Set<LlmProvider> enabled;
    private final Map<LlmTask, LlmRoute> routes;

    public LlmRoutes(LlmRoutingProperties properties) {
        if (properties == null || properties.tasks() == null || properties.models() == null) {
            throw new IllegalStateException("llm.routing 설정이 없다");
        }
        this.enabled = EnumSet.noneOf(LlmProvider.class);
        for (String p : properties.enabledProviders() == null ? Set.<String>of() : properties.enabledProviders()) {
            enabled.add(LlmProvider.of(p));
        }
        this.routes = new EnumMap<>(LlmTask.class);
        for (LlmTask task : LlmTask.values()) {
            routes.put(task, resolve(task, properties));
        }
    }

    private LlmRoute resolve(LlmTask task, LlmRoutingProperties properties) {
        LlmRoutingProperties.Task t = properties.tasks().get(task.key);
        if (t == null) throw invalid(task, "경로가 없다");
        LlmRoutingProperties.Model m = t.model() == null ? null : properties.models().get(t.model());
        if (m == null) throw invalid(task, "모델 목록에 없는 모델 " + t.model());
        LlmProvider provider = LlmProvider.of(m.provider());
        if (!enabled.contains(provider)) {
            throw invalid(task, "비활성 공급자 " + provider.key + "로 가는 경로");
        }
        String effort = t.effort() == null ? "none" : t.effort();
        if (m.efforts() == null || !m.efforts().contains(effort)) {
            throw invalid(task, t.model() + "가 받지 않는 reasoning effort " + effort);
        }
        if (m.maxOutputTokens() == null || m.maxOutputTokens() <= 0) {
            throw invalid(task, t.model() + "의 출력 토큰 상한이 없다");
        }
        Duration timeout = t.timeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) throw invalid(task, "시간 제한이 없다");
        int attempts = t.maxAttempts() == null ? 1 : t.maxAttempts();
        if (attempts < 1 || attempts > MAX_ATTEMPTS_CEILING) throw invalid(task, "시도 횟수 " + attempts);
        if (t.maxTotal() != null) {
            Duration longest = timeout.multipliedBy(attempts).plus(LlmGateway.longestRetryWait(attempts));
            if (longest.compareTo(t.maxTotal()) > 0) {
                throw invalid(task, "시도 " + attempts + "회와 재시도 대기를 합친 " + longest + "가 시한 " + t.maxTotal()
                        + "을 넘는다");
            }
        }
        String ttl = t.cacheTtl() == null ? "30m" : t.cacheTtl();
        if (!CACHE_TTLS.contains(ttl)) throw invalid(task, "캐시 보관 시간 " + ttl);
        int headroom = t.reasoningHeadroom() == null ? 0 : t.reasoningHeadroom();
        if (headroom < 0) throw invalid(task, "추론 몫 " + headroom);
        return new LlmRoute(task, provider, t.model(), effort, m.maxOutputTokens(), timeout, attempts,
                Boolean.TRUE.equals(t.retryTimeouts()), headroom, ttl, !Boolean.FALSE.equals(m.forcedToolChoice()));
    }

    private static IllegalStateException invalid(LlmTask task, String reason) {
        return new IllegalStateException("llm.routing.tasks." + task.key + ": " + reason);
    }

    public LlmRoute route(LlmTask task) {
        return routes.get(task);
    }

    public boolean enabled(LlmProvider provider) {
        return enabled.contains(provider);
    }
}
