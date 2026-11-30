package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 기능별 실제 요청·성공·실패 수와 공급처 한도 초과 표시를 실제 PostgreSQL에서 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
@Transactional
class TourApiClientIntegrationTest {

    private static final String OK_BODY = "{\"response\":{\"header\":{\"resultCode\":\"0000\"},\"body\":{\"items\":\"\"}}}";
    private static final String LIMIT_BODY = "<OpenAPI_ServiceResponse><cmmMsgHeader><returnAuthMsg>"
            + "LIMITED_NUMBER_OF_SERVICE_REQUESTS_EXCEEDS_ERROR</returnAuthMsg><returnReasonCode>22</returnReasonCode>"
            + "</cmmMsgHeader></OpenAPI_ServiceResponse>";

    @MockBean
    S3Client s3Client;

    @Autowired
    NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    JdbcTemplate jdbc;

    @SuppressWarnings("unchecked")
    private TourApiClient client(HttpResponse<String>... responses) throws Exception {
        HttpClient http = mock(HttpClient.class);
        var stub = when(http.send(any(), any(HttpResponse.BodyHandler.class)));
        for (HttpResponse<String> r : responses) stub = stub.thenReturn(r);
        TourApiClient client = new TourApiClient(namedJdbc, new ObjectMapper(), http,
                Clock.fixed(Instant.parse("2027-01-10T03:00:00Z"), ZoneId.of("Asia/Seoul")));
        ReflectionTestUtils.setField(client, "serviceKey", "test-key");
        ReflectionTestUtils.setField(client, "maxCallsPerSecond", 1000.0);
        return client;
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status, String body) {
        HttpResponse<String> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(status);
        when(r.body()).thenReturn(body);
        when(r.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true));
        return r;
    }

    private Map<String, Object> usage(String operation) {
        return jdbc.queryForMap("SELECT calls, ok_calls, failed_calls, exhausted_at FROM api_call_usage "
                + "WHERE provider = ? AND day = DATE '2027-01-10'", "tourapi:" + operation);
    }

    @Test
    @DisplayName("공급처가 한도 초과를 알리면 그 기능만 소진으로 표시하고 요청 수는 실제로 보낸 만큼만 남긴다")
    void providerLimitMarksOnlyThatOperation() throws Exception {
        TourApiClient client = client(response(200, OK_BODY), response(429, LIMIT_BODY), response(200, OK_BODY));

        client.call("detailIntro2", "contentId=1");
        assertThatThrownBy(() -> client.call("detailIntro2", "contentId=2"))
                .isInstanceOf(TourApiClient.QuotaExhausted.class);
        assertThatThrownBy(() -> client.call("detailIntro2", "contentId=3"))
                .as("소진 뒤에는 요청을 보내지 않는다").isInstanceOf(TourApiClient.QuotaExhausted.class);

        Map<String, Object> intro = usage("detailIntro2");
        assertThat(intro.get("calls")).isEqualTo(2);
        assertThat(intro.get("ok_calls")).isEqualTo(1);
        assertThat(intro.get("failed_calls")).isEqualTo(1);
        assertThat(intro.get("exhausted_at")).isNotNull();
        assertThat(client.remainingToday("detailIntro2")).isZero();

        client.call("detailCommon2", "contentId=1");
        assertThat(client.remainingToday("detailCommon2")).as("다른 기능은 계속 쓴다").isPositive();
    }
}
