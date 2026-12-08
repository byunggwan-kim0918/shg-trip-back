package com.shg.trip.shgtrip.global.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * 작업 목적별 공급자·모델 선택. 값의 검증은 {@link LlmRoutes}가 기동할 때 한 번 한다.
 *
 * @param enabledProviders 호출을 허용하는 공급자. 여기 없는 공급자로 가는 경로는 기동을 막고, 호출도 막는다
 * @param models           모델 id → 공급자와 지원 파라미터. 목록에 없는 모델은 쓸 수 없다
 * @param tasks            {@link LlmTask#key} → 경로
 */
@ConfigurationProperties(prefix = "llm.routing")
public record LlmRoutingProperties(Set<String> enabledProviders, Map<String, Model> models, Map<String, Task> tasks) {

    /**
     * @param efforts          받는 reasoning effort. none은 추론을 끈다(Anthropic은 thinking disabled)
     * @param maxOutputTokens  모델의 출력 토큰 상한
     * @param forcedToolChoice 도구 하나를 강제로 고르게 할 수 있는가. false면 auto로 두고 프롬프트로 유도한다
     */
    public record Model(String provider, Set<String> efforts, Integer maxOutputTokens, Boolean forcedToolChoice) {
    }

    /**
     * @param effort            reasoning effort
     * @param timeout           호출 한 번의 시간 제한
     * @param maxAttempts       일시 오류(429·5xx·연결 실패)에 쓰는 총 시도 횟수
     * @param retryTimeouts     시간 초과도 다시 시도한다. 공급자가 이미 처리했을 수 있어 사용자가 기다리는 짧은 호출만 켠다
     * @param reasoningHeadroom 추론 토큰 몫. 출력 상한이 추론 토큰을 함께 세서 호출부가 계산한 응답 몫에 더한다
     * @param cacheTtl          공급자 프롬프트 캐시 보관 시간(30m·12h). 공급자가 따로 정하지 않으면 무시한다
     * @param maxTotal          재시도 대기까지 합친 호출 한 건의 시한. 호출부가 이보다 오래 기다리지 않는 작업에만 둔다
     */
    public record Task(String model, String effort, Duration timeout, Integer maxAttempts, Boolean retryTimeouts,
                       Integer reasoningHeadroom, String cacheTtl, Duration maxTotal) {
    }
}
