package com.shg.trip.shgtrip.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param baseUrl 생성·배치·임베딩 API 주소. 테스트 모의 서버 말고는 바꾸지 않는다
 */
@ConfigurationProperties(prefix = "openai")
public record OpenAIProperties(
        String apiKey,
        String embeddingModel,
        int embeddingDimensions,
        String baseUrl
) {
    public OpenAIProperties {
        if (embeddingModel == null || embeddingModel.isBlank()) {
            embeddingModel = "text-embedding-3-small";
        }
        if (embeddingDimensions <= 0) {
            embeddingDimensions = 768;
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api.openai.com/v1";
        }
    }
}
