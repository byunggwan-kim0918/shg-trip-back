package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.provider.DirectTimetableProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.io.IOException;
import java.time.Duration;

/** 데이터 조회는 스케줄에서만 실행한다. 검증된 판은 다음 정상 판을 받기 전까지 유효기간대로 사용한다. */
@Component
@ConditionalOnProperty(name = "routing.direct-refresh.enabled", havingValue = "true")
final class DirectTimetableRefresh {
    private static final Logger log = LoggerFactory.getLogger(DirectTimetableRefresh.class);
    private static final Duration REQUEST_LIMIT = Duration.ofSeconds(5);
    private static final int POINTER_LIMIT_BYTES = 1024;

    private final RouteProviderRegistry registry;
    private final S3Client s3;
    private final ObjectMapper mapper;
    private final String bucket;

    DirectTimetableRefresh(RouteProviderRegistry registry, S3Client s3, ObjectMapper mapper,
                           @Value("${routing.direct-refresh.bucket:}") String bucket) {
        this.registry = registry;
        this.s3 = s3;
        this.mapper = mapper;
        this.bucket = bucket;
    }

    @Scheduled(fixedDelayString = "${routing.direct-refresh.interval-ms:300000}")
    void refresh() {
        registry.providers().stream()
                .filter(DirectTimetableProvider.class::isInstance).map(DirectTimetableProvider.class::cast)
                .filter(provider -> provider.objectPointer() != null)
                .forEach(provider -> {
                    try {
                        refresh(provider);
                    } catch (IOException | RuntimeException failure) {
                        log.warn("direct timetable refresh failed provider={} error={}", provider.id(),
                                failure.getClass().getSimpleName());
                    }
                });
    }

    private void refresh(DirectTimetableProvider provider) throws IOException {
        var pointer = provider.objectPointer();
        if (!bucket.equals(pointer.getHost())) throw new IllegalArgumentException("unapproved data bucket");
        String key = pointer.getPath().substring(1);
        var document = mapper.readTree(read(key, POINTER_LIMIT_BYTES));
        var digestField = document.get("digest");
        if (document.path("schema").asInt() != 1 || digestField == null) {
            throw new IllegalArgumentException("invalid direct timetable pointer");
        }
        if (digestField.isNull()) {
            provider.suspendPublication();
            return;
        }
        String digest = digestField.asText();
        if (!digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("invalid direct timetable digest");
        if (digest.equals(provider.dataVersion())) return;
        String object = key.substring(0, key.lastIndexOf('/') + 1) + "bundles/" + digest + ".json";
        provider.install(digest, read(object, DirectTimetableProvider.INDEX_LIMIT_BYTES));
        log.info("direct timetable refreshed provider={} version={}", provider.id(), digest);
    }

    private byte[] read(String key, int limit) throws IOException {
        var request = GetObjectRequest.builder().bucket(bucket).key(key)
                .overrideConfiguration(b -> b.apiCallTimeout(REQUEST_LIMIT)).build();
        try (var stream = s3.getObject(request)) {
            Long length = stream.response().contentLength();
            if (length != null && length > limit) {
                stream.abort();
                throw new IOException("oversized direct timetable object");
            }
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length > limit) {
                stream.abort();
                throw new IOException("oversized direct timetable object");
            }
            return data;
        }
    }
}
