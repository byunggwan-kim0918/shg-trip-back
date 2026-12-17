package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.service.ItineraryService;
import com.shg.trip.shgtrip.domain.planning.dto.EnrichedInput;
import com.shg.trip.shgtrip.domain.planning.dto.ItineraryData;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
@Transactional
class VisitWindowSaveIntegrationTest {
    @MockitoBean S3Client s3;
    @Autowired JdbcTemplate jdbc;
    @jakarta.persistence.PersistenceContext jakarta.persistence.EntityManager entities;
    @Autowired UserRepository users;
    @Autowired ItinerarySaveHelper save;
    @Autowired ItineraryService details;

    @ParameterizedTest
    @CsvSource({
            "14:00 이후 16:00까지 %s을 꼭 방문해 주세요, 17:00",
            "%s 퇴장은 15:45까지, 15:01",
            "'%s 입장 15:00, 퇴장 15:45', 14:59"
    })
    void refusesOutOfWindowVisitAndReloadsTheAcceptedSchedule(String description, String outside) {
        var date = LocalDate.of(2027, 9, 13);
        var user = users.saveAndFlush(User.builder().email("clock-bound-review@invalid").build());
        String name = "메루시 조형관";
        String category = "Arts and Entertainment > Art Museum";
        Long place = jdbc.queryForObject("""
                INSERT INTO places (name,address,latitude,longitude,category,region,country,active,place_role)
                VALUES (?, ?, 35.1589, 129.0796, ?, 'Busan', 'KR', true, 'SIGHT') RETURNING id
                """, Long.class, name, name + " 시험 주소", category);
        String text = description.formatted(name);
        var input = new EnrichedInput("부산", List.of(), List.of(), "normal", "walk", null, date, date,
                text, null, List.of(place));
        var scope = WantMatcher.visitScope(text, date, 1, true);
        var intent = new TripConditions.Intent("db-clock-review", TripConditions.Intent.Origin.USER_TEXT,
                TripConditions.Intent.Action.VISIT, name, name, List.of(), null, null).withScope(scope);
        var want = new TripConditions.Want(text, null, List.of(), null, TripConditions.Reach.PLACEABLE,
                true, false, List.of(), List.of(), Set.of(place), true, null, false, intent);
        var conditions = new TripConditions(List.of(want), Map.of(), List.of(), false, "walk", null, null, "normal");
        var context = new QualityGate.PlanContext(new ItineraryRules.Context("normal", "walk", date, 1, null,
                Map.of(), conditions, "KR", List.of()), List.of());
        var placeData = new PlaceData(name, name + " 시험 주소", category, "Busan", "KR", null, null, place, null);

        var valid = save.save(itinerary(placeData, "15:00"), input, user.getId(), null, context);
        entities.flush();
        entities.clear();
        assertThat(details.getItinerary(valid.itinerary().getId(), user.getId()).steps().getFirst().startTime()).isEqualTo("15:00");

        var countBefore = jdbc.queryForObject("select count(*) from itineraries where user_id = ?", Long.class, user.getId());
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> save.save(itinerary(placeData, outside), input, user.getId(), null, context))
                .isInstanceOf(QualityGate.Rejected.class);

        entities.clear();
        assertThat(jdbc.queryForObject("select count(*) from itineraries where user_id = ?", Long.class, user.getId()))
                .isEqualTo(countBefore);
        assertThat(jdbc.queryForObject("select start_time from itinerary_steps where itinerary_id = ?", String.class,
                valid.itinerary().getId())).isEqualTo("15:00");

    }

    private static ItineraryData itinerary(PlaceData place, String start) {
        String end = java.time.LocalTime.parse(start).plusMinutes(45).toString();
        return new ItineraryData("시간 범위 독립 검증", "부산", null, List.of(), List.of(
                new StepData(0, 1, start, end, place, List.of(), null, null, null, null, null, null)));
    }
}
