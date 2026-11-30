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
}
