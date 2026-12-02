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
import org.junit.jupiter.api.AfterEach;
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
        if (responses.length == 0) {
            when(http.send(any(), any(HttpResponse.BodyHandler.class)))
                    .thenThrow(new AssertionError("캐시 적중 시 실제 호출 금지"));
        } else {
            when(http.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(
                    responses[0], java.util.Arrays.copyOfRange(responses, 1, responses.length));
        }
        TourApiClient client = new TourApiClient(namedJdbc, new ObjectMapper(), http,
                Clock.fixed(Instant.parse("2027-01-10T03:00:00Z"), ZoneId.of("Asia/Seoul")));
        ReflectionTestUtils.setField(client, "serviceKey", "test-key");
        ReflectionTestUtils.setField(client, "maxCallsPerSecond", 1000.0);
        ReflectionTestUtils.setField(client, "cacheHours", 0);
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

    @AfterEach
    void removeTestUsage() {
        jdbc.update("DELETE FROM api_call_usage WHERE day BETWEEN DATE '2027-01-10' AND DATE '2027-01-11' AND starts_with(provider, 'tourapi:')");
        jdbc.update("DELETE FROM provider_records WHERE provider = 'tourapi-quota' AND fetched_at >= '2027-01-10T00:00:00Z'");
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
    @Test
    @DisplayName("재시도를 포함한 국문 서비스 합계가 상한에 닿으면 다른 기능도 외부 요청을 보내지 않는다")
    void retryCountsAgainstSharedDailyBudget() throws Exception {
        TourApiClient client = client(response(503, "{}"), response(200, OK_BODY));
        ReflectionTestUtils.setField(client, "raisedUntil", "2027-01-10");
        ReflectionTestUtils.setField(client, "raisedDailyLimit", 2);
        ReflectionTestUtils.setField(client, "reserveRatio", 0.0);
        client.call("detailIntro2", "contentId=1");
        assertThat(usage("detailIntro2")).containsEntry("calls", 2).containsEntry("ok_calls", 1)
                .containsEntry("failed_calls", 1);
        assertThat(client.remainingToday("searchKeyword2")).isZero();
        assertThatThrownBy(() -> client.call("searchKeyword2", "keyword=fixture"))
                .isInstanceOf(TourApiClient.QuotaExhausted.class);
    }
    @Test
    @DisplayName("공급처 잔여가 여유분 이하이면 성공 응답을 쓰고 해당 기능의 다음 호출을 막는다")
    void providerHeadroomCanStopBeforeTheLocalBudget() throws Exception {
        HttpResponse<String> limited = response(200, OK_BODY);
        when(limited.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(
                "X-RateLimit-Limit", java.util.List.of("100000"),
                "X-RateLimit-Remaining", java.util.List.of("4999")), (a, b) -> true));
        TourApiClient client = client(limited);
        client.call("detailIntro2", "contentId=1");
        assertThat(usage("detailIntro2")).containsEntry("calls", 1).containsEntry("ok_calls", 1);
        assertThat(client.remainingToday("detailIntro2")).isZero();
        assertThat(client.remainingToday("detailInfo2")).isPositive();
        assertThatThrownBy(() -> client.call("detailIntro2", "contentId=2"))
                .isInstanceOf(TourApiClient.QuotaExhausted.class);
    }

    @Test
    @DisplayName("만료일이 미확인 또는 지났으면 국문 기본 한도만 쓴다")
    void unknownOrExpiredApprovalUsesBaseLimit() throws Exception {
        TourApiClient client = client();
        ReflectionTestUtils.setField(client, "operationLimits", "detailIntro2=100000");
        assertThat(client.dailyLimit()).isEqualTo(950);
        assertThat(client.remainingToday("detailIntro2")).isEqualTo(950);
        ReflectionTestUtils.setField(client, "raisedUntil", "2027-01-09");
        assertThat(client.dailyLimit()).isEqualTo(950);
    }

    @Test
    @DisplayName("낮아진 한도 헤더는 잔여 건수가 없어도 다른 인스턴스의 예산에 적용된다")
    void reducedLimitIsSharedWithoutRemainingHeader() throws Exception {
        HttpResponse<String> lowered = response(200, OK_BODY);
        when(lowered.headers()).thenReturn(java.net.http.HttpHeaders.of(Map.of(
                "X-RateLimit-Limit", java.util.List.of("2")), (a, b) -> true));
        client(lowered).call("detailIntro2", "contentId=41");
        TourApiClient second = client();
        assertThat(second.remainingToday("detailIntro2")).isZero();
        assertThat(second.remainingToday("detailCommon2")).isEqualTo(949);
        assertThatThrownBy(() -> second.call("detailIntro2", "contentId=42"))
                .isInstanceOf(TourApiClient.QuotaExhausted.class);
    }

    @Test
    @DisplayName("공급자 초기화 시각을 모르면 날짜가 바뀌어도 최근 소진 기록을 따른다")
    void recentExhaustionSurvivesLocalMidnight() throws Exception {
        jdbc.update("""
                INSERT INTO api_call_usage(provider,day,calls,exhausted_at)
                VALUES ('tourapi:detailIntro2',DATE '2027-01-10',100,'2027-01-10T14:58:00Z')
                """);
        TourApiClient second = client();
        ReflectionTestUtils.setField(second, "clock",
                Clock.fixed(Instant.parse("2027-01-10T15:02:00Z"), ZoneId.of("Asia/Seoul")));
        assertThatThrownBy(() -> second.call("detailIntro2", "contentId=42"))
                .isInstanceOf(TourApiClient.QuotaExhausted.class);
    }

    @Test
    @DisplayName("초기화 시각을 모르면 국문 합계가 KST 자정에 두 번 열리지 않는다")
    void unknownResetIncludesPreviousLocalDayInSharedBudget() throws Exception {
        jdbc.update("""
                INSERT INTO api_call_usage(provider,day,calls)
                VALUES ('tourapi:detailIntro2',DATE '2027-01-10',949)
                """);
        TourApiClient next = client(response(200, OK_BODY));
        ReflectionTestUtils.setField(next, "clock",
                Clock.fixed(Instant.parse("2027-01-10T15:02:00Z"), ZoneId.of("Asia/Seoul")));
        assertThat(next.remainingToday("detailCommon2")).isEqualTo(1);
        next.call("detailCommon2", "contentId=42");
        assertThatThrownBy(() -> next.call("areaBasedList2", "pageNo=1"))
                .isInstanceOf(TourApiClient.QuotaExhausted.class);
    }

    @Test
    @DisplayName("확인된 초기화 경계에서만 새 국문 예산이 열리고 승인 만료 예정일은 한국 날짜로 평가한다")
    void verifiedResetOpensNewWindowOnlyAtConfiguredBoundary() throws Exception {
        jdbc.update("""
                INSERT INTO api_call_usage(provider,day,calls,exhausted_at)
                VALUES ('tourapi:detailIntro2',DATE '2027-01-10',95000,'2027-01-10T20:58:00Z')
                """);
        TourApiClient next = client(response(200, OK_BODY));
        ReflectionTestUtils.setField(next, "raisedUntil", "2027-01-11");
        ReflectionTestUtils.setField(next, "operationLimits", "detailIntro2=100000");
        ReflectionTestUtils.setField(next, "koreanResetZone", "Asia/Seoul");
        ReflectionTestUtils.setField(next, "clock",
                Clock.fixed(Instant.parse("2027-01-10T20:59:00Z"), ZoneId.of("Asia/Seoul")));
        assertThatThrownBy(() -> next.call("detailIntro2", "contentId=42"))
                .isInstanceOf(IllegalArgumentException.class);
        ReflectionTestUtils.setField(next, "koreanResetTime", "06:00");
        assertThat(next.remainingToday("detailIntro2")).isZero();
        assertThat(next.remainingToday("detailCommon2")).isZero();
        ReflectionTestUtils.setField(next, "clock",
                Clock.fixed(Instant.parse("2027-01-10T21:00:00Z"), ZoneId.of("Asia/Seoul")));
        assertThat(next.remainingToday("detailIntro2")).isEqualTo(95000);
        assertThat(next.remainingToday("detailCommon2")).isEqualTo(950);
        next.call("detailIntro2", "contentId=42");
        assertThat(next.usedToday("detailIntro2")).isEqualTo(1);
        ReflectionTestUtils.setField(next, "raisedUntil", "2027-01-10");
        assertThat(next.remainingToday("detailIntro2")).isEqualTo(949);
    }

    @Test
    @DisplayName("요청 인자 순서가 달라도 다른 배치 인스턴스가 성공 응답을 재사용한다")
    void sharedResponseCacheDoesNotChargeQuota() throws Exception {
        TourApiClient first = client(response(200, OK_BODY));
        TourApiClient second = client();
        ReflectionTestUtils.setField(first, "cacheHours", 1);
        ReflectionTestUtils.setField(second, "cacheHours", 1);
        String key = java.util.UUID.randomUUID().toString();
        try {
            first.call("searchKeyword2", "keyword=" + key + "&numOfRows=10");
            second.call("searchKeyword2", "numOfRows=10&keyword=" + key);
            assertThat(usage("searchKeyword2")).containsEntry("calls", 1);
        } finally {
            String record = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(("test-key\nkeyword=" + key + "&numOfRows=10").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            jdbc.update("DELETE FROM provider_records WHERE provider = 'tourapi-cache:searchKeyword2' AND record_id = ?", record);
        }
    }

    @Test
    @DisplayName("동시에 실행된 서로 다른 기능은 마지막 일일 호출 한 건을 나눠 갖는다")
    void concurrentOperationsShareOneReservation() throws Exception {
        TourApiClient first = client(response(200, OK_BODY));
        TourApiClient second = client(response(200, OK_BODY));
        for (TourApiClient c : java.util.List.of(first, second)) {
            ReflectionTestUtils.setField(c, "raisedUntil", "2027-01-10");
            ReflectionTestUtils.setField(c, "raisedDailyLimit", 1);
            ReflectionTestUtils.setField(c, "reserveRatio", 0.0);
        }
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var tasks = java.util.List.<java.util.concurrent.Callable<Boolean>>of(
                    () -> sendOnce(first, "detailIntro2"), () -> sendOnce(second, "detailCommon2"));
            var outcomes = pool.invokeAll(tasks);
            assertThat(java.util.List.of(outcomes.get(0).get(), outcomes.get(1).get()))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(first.usedToday("detailIntro2") + first.usedToday("detailCommon2")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean sendOnce(TourApiClient client, String operation) throws TourApiClient.Unavailable {
        try {
            client.call(operation, "contentId=1");
            return true;
        } catch (TourApiClient.QuotaExhausted e) {
            return false;
        }
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    @DisplayName("변경 보고는 쓰지 않고 같은 수정 시각을 재생해도 최신 상세 조회 시각을 지우지 않는다")
    void syncReportAndReplay() throws Exception {
        jdbc.update("""
                INSERT INTO places (name,address,latitude,longitude,category,country,region,source,saved_at,
                    tourapi_content_id,tourapi_content_type,tourapi_detail_at)
                VALUES ('TourAPI fixture','주소',33,126,'Landmarks and Outdoors','KR','Jeju','test',now(),
                    '9000017781',12,now())
                """);
        TourApiClient client = mock(TourApiClient.class);
        when(client.configured()).thenReturn(true);
        when(client.today()).thenReturn(java.time.LocalDate.parse("2027-01-10"));
        when(client.call(org.mockito.ArgumentMatchers.eq("areaBasedSyncList2"), any())).thenReturn(
                new ObjectMapper().readTree("""
                        {"response":{"body":{"numOfRows":100,"totalCount":2,"items":{"item":[
                           {"contentid":"9000017781","modifiedtime":"20270110100000","showflag":"1"},
                           {"contentid":"9000017782","modifiedtime":"20270110100000","showflag":"1"}]}}}}
                        """));
        var job = new TourApiSyncJob(client, namedJdbc);
        assertThat(job.run(false)).satisfies(r -> {
            assertThat(r.refreshed()).isEqualTo(1);
            assertThat(r.discovered()).isEqualTo(1);
        });
        String ready = "SELECT tourapi_detail_at IS NOT NULL FROM places WHERE tourapi_content_id = '9000017781'";
        assertThat(jdbc.queryForObject(ready, Boolean.class)).isTrue();
        assertThat(job.run(true).refreshed()).isEqualTo(1);
        assertThat(jdbc.queryForObject(ready, Boolean.class)).isFalse();
        jdbc.update("UPDATE places SET tourapi_detail_at=now() WHERE tourapi_content_id='9000017781'");
        assertThat(job.run(true).refreshed()).isZero();
        assertThat(jdbc.queryForObject(ready, Boolean.class)).isTrue();
    }
}
