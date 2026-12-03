package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TourApiDetailJobTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("반복 정보는 이름·내용이 있는 항목만 남기고, 입장료 항목에서 성인 요금을 읽는다")
    void infoItemsAndFee() throws Exception {
        List<JsonNode> items = List.of(
                mapper.readTree("{\"infoname\": \"입장료\", \"infotext\": \"- 개인 대인 3,000원<br>- 단체 대인 2,400원\"}"),
                mapper.readTree("{\"infoname\": \"화장실\", \"infotext\": \"있음\"}"),
                mapper.readTree("{\"infoname\": \"\", \"infotext\": \"이름 없음\"}"));

        List<Map<String, String>> parsed = TourApiDetailJob.infoItems(items);

        assertThat(parsed).extracting(m -> m.get("name")).containsExactly("입장료", "화장실");
        assertThat(TourApiDetailJob.feeOf(parsed)).isEqualTo(3000);
        assertThat(TourApiDetailJob.feeOf(List.of(Map.of("name", "화장실", "text", "있음")))).isNull();
    }
    @Test
    @DisplayName("휴무와 마지막 입장을 별개 사실로 저장하고 주말 예외를 고정 시각으로 만들지 않는다")
    void scheduleFacts() {
        var job = new TourApiDetailJob(null, mapper, null, null);
        var facts = new java.util.ArrayList<String[]>();
        job.addScheduleClaims(facts, "09:00~18:00 / 입장마감 17:30", "매주 월요일", "약 1시간");
        assertThat(facts).extracting(a -> a[0]).containsExactly("closed_days", "last_entry", "visit_duration");
        assertThat(facts.get(0)[1]).contains("mon");
        assertThat(facts.get(1)[1]).contains("1050");

        facts.clear();
        job.addScheduleClaims(facts, "평일 입장마감 17:30 / 주말 입장마감 18:30", null, null);
        assertThat(facts).isEmpty();
    }

    @Test
    @DisplayName("공급처가 요청보다 작은 페이지를 내려줘도 다음 페이지를 계속 본다")
    void providerPageSize() throws Exception {
        JsonNode response = mapper.readTree("""
                {"response":{"body":{"numOfRows":2,"totalCount":5,"items":{"item":[{},{}]}}}}
                """);
        assertThat(TourApiClient.hasNextPage(response, 100, 1)).isTrue();
        assertThat(TourApiClient.hasNextPage(response, 100, 2)).isTrue();
        assertThat(TourApiClient.hasNextPage(response, 100, 3)).isFalse();
    }
}
