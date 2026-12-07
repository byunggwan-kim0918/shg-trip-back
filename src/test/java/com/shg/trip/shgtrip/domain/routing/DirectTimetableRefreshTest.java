package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.provider.DirectTimetableProvider;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DirectTimetableRefreshTest {
    @Test
    void 손상된_교체판을_거부하고_복구와_중지를_반영한다() throws Exception {
        var now = Instant.parse("2026-12-07T02:00:00Z");
        var mapper = new ObjectMapper().findAndRegisterModules();
        var settings = mock(RoutingProperties.ProviderSettings.class);
        when(settings.baseUrl()).thenReturn("s3://routing-fixture/routing/direct/kr/current.json");
        when(settings.commercialUse()).thenReturn(true);
        when(settings.modes()).thenReturn(Set.of(TravelMode.TRANSIT));
        when(settings.cacheTtl()).thenReturn(Duration.ofHours(1));
        var provider = new DirectTimetableProvider("direct", settings, mapper, Clock.fixed(now, ZoneOffset.UTC));
        assertThat(provider.dataVersion()).isNull();
        var s3 = mock(S3Client.class);
        var objects = new HashMap<String, byte[]>();
        when(s3.getObject(any(GetObjectRequest.class))).thenAnswer(invocation -> {
            byte[] data = objects.get(invocation.<GetObjectRequest>getArgument(0).key());
            if (data == null) throw new IllegalStateException("missing test object");
            return new ResponseInputStream<>(GetObjectResponse.builder().contentLength((long) data.length).build(),
                    new ByteArrayInputStream(data));
        });
        String prefix = "routing/direct/kr/";
        var refresh = new DirectTimetableRefresh(new RouteProviderRegistry(List.of(provider)), s3, mapper, "routing-fixture");
        String sample = """
                [{"feed":"rail","sha256":"%s","attribution":"fixture","serviceDate":"2026-12-07","zone":"Asia/Seoul",
                "stops":{"a":{"lat":37.55,"lng":127.0},"b":{"lat":35.1,"lng":129.0}},"walkStops":["a","b"],
                "services":[{"origin":"a","destination":"b","trip":"%s","route":"L","type":2,"start":%d,"end":%d}]}]
                """;
        var request = new RouteQuery(new GeoPoint(37.55, 127), new GeoPoint(35.1, 129),
                ZonedDateTime.parse("2026-12-07T12:00:00+09:00[Asia/Seoul]"), TravelMode.TRANSIT);
        byte[] firstPointer = null;
        for (String trip : List.of("base", "replacement")) {
            var payload = sample.formatted("a".repeat(64), trip, now.plusSeconds(7_200).getEpochSecond(),
                    now.plusSeconds(10_800).getEpochSecond()).getBytes(StandardCharsets.UTF_8);
            var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
            String objectKey = prefix + "bundles/" + digest + ".json";
            byte[] pointer = mapper.writeValueAsBytes(java.util.Map.of("schema", 1, "digest", digest));
            objects.put(prefix + "current.json", pointer);
            if (trip.equals("base")) firstPointer = pointer;
            if (trip.equals("replacement")) {
                objects.put(objectKey, "{}".getBytes(StandardCharsets.UTF_8));
                refresh.refresh();
                assertThat(provider.route(request).earliestArrival().orElseThrow().legs().getFirst().boarding().tripId())
                        .isEqualTo("rail:base");
            }
            objects.put(objectKey, payload);
            refresh.refresh();
            assertThat(provider.dataVersion()).isEqualTo(digest);
            assertThat(provider.route(request).earliestArrival().orElseThrow().legs().getFirst().boarding().tripId())
                    .isEqualTo("rail:" + trip);
        }
        objects.put(prefix + "current.json", firstPointer);
        refresh.refresh();
        assertThat(provider.route(request).earliestArrival().orElseThrow().legs().getFirst().boarding().tripId())
                .isEqualTo("rail:base");
        objects.put(prefix + "current.json", "{\"schema\":1,\"digest\":null}".getBytes(StandardCharsets.UTF_8));
        refresh.refresh();
        assertThat(provider.route(request).status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(provider.dataVersion()).isEqualTo("disabled");
    }
}
