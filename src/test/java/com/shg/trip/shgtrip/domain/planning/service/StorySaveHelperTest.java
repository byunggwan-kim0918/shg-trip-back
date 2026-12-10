package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryStepRepository;
import com.shg.trip.shgtrip.domain.planning.dto.AssemblyItineraryOutput;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StorySaveHelperTest {

    @Mock
    private ItineraryStepRepository itineraryStepRepository;

    @Mock
    private ItineraryRepository itineraryRepository;

    /** 구조 저장 시점의 임시 제목(= Sonnet concept). 이 값과 같을 때만 제목이 교체된다. */
    private static final String DRAFT_TITLE = "제주의 바다와 오름을 차로 누비며 흑돼지 맛집을 즐기는 힐링 여행";

    private StorySaveHelper helper;
    private Itinerary itinerary;

    @BeforeEach
    void setUp() {
        helper = new StorySaveHelper(itineraryStepRepository, itineraryRepository);
        itinerary = mock(Itinerary.class);
        lenient().when(itineraryRepository.findByIdForUpdate(42L))
                .thenReturn(java.util.Optional.of(itinerary));
    }

    private StepData step(int order) {
        return new StepData(order, 1, "09:00", "11:00",
                new PlaceData("같은 이름", null, "관광", "지역", "국가", null, null, 100L + order, null),
                List.of(), "WALK", 10, BigDecimal.ONE, BigDecimal.ZERO, null, BigDecimal.ZERO);
    }

    private StorySaveHelper.Snapshot snapshot(List<StepData> steps) {
        List<ItineraryStep> saved = steps.stream().map(step -> {
            ItineraryStep row = mock(ItineraryStep.class);
            Place place = mock(Place.class);
            when(row.getId()).thenReturn((long) step.stepOrder());
            when(row.getPlace()).thenReturn(place);
            when(place.getId()).thenReturn(step.place().placeId());
            lenient().when(place.getDescription()).thenReturn(step.stepOrder() == 1 ? "이야기. 이야기1." : "이야기2.");
            when(row.getStepOrder()).thenReturn(step.stepOrder());
            when(row.getDayNumber()).thenReturn(step.dayNumber());
            when(row.getStartTime()).thenReturn(step.startTime());
            when(row.getEndTime()).thenReturn(step.endTime());
            return row;
        }).toList();
        when(itinerary.getSteps()).thenReturn(saved);
        return StorySaveHelper.Snapshot.of(itinerary);
    }

    @Test
    @DisplayName("모든 스텝의 story(notes)를 갱신한다")
    void saveStory_allMatched_updatesNotes() {
        List<StepData> steps = List.of(step(1), step(2));
        AssemblyItineraryOutput output = new AssemblyItineraryOutput(
                "제목", List.of("태그1"),
                List.of(new AssemblyItineraryOutput.StoryStep(2, 102L, "이야기2."),
                        new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기1.")));

        when(itineraryStepRepository.updateNotesForPlace(eq(42L), eq(1L), eq(101L), eq("이야기1.")))
                .thenReturn(1);
        when(itineraryStepRepository.updateNotesForPlace(eq(42L), eq(2L), eq(102L), eq("이야기2.")))
                .thenReturn(1);

        helper.saveStory(42L, snapshot(steps), output, DRAFT_TITLE);

        verify(itineraryStepRepository).updateNotesForPlace(42L, 1L, 101L, "이야기1.");
        verify(itineraryStepRepository).updateNotesForPlace(42L, 2L, 102L, "이야기2.");
        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.DONE);
    }

    @Test
    @DisplayName("이야기 상태는 메모·제목을 쓴 뒤 같은 저장에서 DONE으로 바꾼다")
    void saveStory_marksDoneAfterNotesAndTitle() {
        List<StepData> steps = List.of(step(1));
        when(itineraryStepRepository.updateNotesForPlace(42L, 1L, 101L, "이야기.")).thenReturn(1);

        helper.saveStory(42L, snapshot(steps), new AssemblyItineraryOutput(
                "나고야 장어와 성 산책", List.of(), List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기."))), DRAFT_TITLE);

        var order = inOrder(itineraryStepRepository, itineraryRepository);
        order.verify(itineraryStepRepository).updateNotesForPlace(42L, 1L, 101L, "이야기.");
        order.verify(itineraryRepository).updateTitleIfUnchanged(42L, "나고야 장어와 성 산책", DRAFT_TITLE);
        order.verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.DONE);
    }

    @Test
    @DisplayName("이야기 응답에 스텝 문장이 하나도 없으면 FAILED로 남긴다")
    void saveStory_emptyStoryMarksFailed() {
        helper.saveStory(42L, snapshot(List.of(step(1))), new AssemblyItineraryOutput("제목", List.of(), List.of()), DRAFT_TITLE);

        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.FAILED);
        verify(itineraryRepository, never()).updateStoryStatus(42L, Itinerary.StoryStatus.DONE);
    }

    @Test
    @DisplayName("메모 저장이 실패하면 DONE을 쓰기 전에 예외를 넘겨 트랜잭션이 롤백된다")
    void saveStory_failureBeforeDoneLeavesStatusUntouched() {
        when(itineraryStepRepository.updateNotesForPlace(42L, 1L, 101L, "이야기."))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("timeout"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> helper.saveStory(42L, snapshot(List.of(step(1))),
                new AssemblyItineraryOutput("제목", List.of(),
                        List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기."))), DRAFT_TITLE))
                .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);

        verify(itineraryRepository, never()).updateStoryStatus(anyLong(), any());
    }

    @Test
    @DisplayName("실패 기록은 아직 PENDING인 일정만 바꾸고, 기록 자체가 실패해도 예외를 넘기지 않는다")
    void markFailed_onlyFromPendingAndSoft() {
        when(itineraryRepository.transitionStoryStatus(42L, Itinerary.StoryStatus.PENDING, Itinerary.StoryStatus.FAILED))
                .thenReturn(1);
        when(itineraryRepository.transitionStoryStatus(43L, Itinerary.StoryStatus.PENDING, Itinerary.StoryStatus.FAILED))
                .thenReturn(0);
        when(itineraryRepository.transitionStoryStatus(44L, Itinerary.StoryStatus.PENDING, Itinerary.StoryStatus.FAILED))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));

        assertThat(helper.markFailed(42L)).isTrue();
        assertThat(helper.markFailed(43L)).isFalse();
        assertThat(helper.markFailed(44L)).isFalse();
        verify(itineraryRepository, never()).updateStoryStatus(anyLong(), any());
    }

    @Test
    @DisplayName("제목이 아직 임시값이면 story 단계의 짧은 제목으로 교체한다")
    void saveStory_replacesDraftTitle() {
        List<StepData> steps = List.of(step(1));
        AssemblyItineraryOutput output = new AssemblyItineraryOutput(
                "제주 오름과 흑돼지", List.of("새태그"),
                List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기.")));
        when(itineraryStepRepository.updateNotesForPlace(eq(42L), eq(1L), eq(101L), eq("이야기.")))
                .thenReturn(1);
        when(itineraryRepository.updateTitleIfUnchanged(42L, "제주 오름과 흑돼지", DRAFT_TITLE))
                .thenReturn(1);

        helper.saveStory(42L, snapshot(steps), output, DRAFT_TITLE);

        verify(itineraryRepository).updateTitleIfUnchanged(42L, "제주 오름과 흑돼지", DRAFT_TITLE);
    }

    @Test
    @DisplayName("그사이 사용자가 제목을 바꿨으면(0행) 덮어쓰지 않고 넘어간다 — 편집 유실 방지(회귀 가드)")
    void saveStory_doesNotClobberUserEditedTitle() {
        List<StepData> steps = List.of(step(1));
        AssemblyItineraryOutput output = new AssemblyItineraryOutput(
                "제주 오름과 흑돼지", List.of("새태그"),
                List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기.")));
        when(itineraryStepRepository.updateNotesForPlace(eq(42L), eq(1L), eq(101L), eq("이야기.")))
                .thenReturn(1);
        // WHERE 조건(제목이 아직 임시값)에 걸리지 않아 0행 — 사용자가 이미 고친 상태
        when(itineraryRepository.updateTitleIfUnchanged(anyLong(), anyString(), anyString())).thenReturn(0);

        helper.saveStory(42L, snapshot(steps), output, DRAFT_TITLE);

        // 조건부 UPDATE 한 번만 시도하고, 그 외 제목 관련 추가 조작은 없다
        verify(itineraryRepository, times(1)).updateTitleIfUnchanged(42L, "제주 오름과 흑돼지", DRAFT_TITLE);
        verify(itineraryRepository).findByIdForUpdate(42L);
        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.DONE);
        verifyNoMoreInteractions(itineraryRepository);
    }

    @Test
    @DisplayName("story 제목이 비었거나 임시값과 같으면 제목 UPDATE를 시도하지 않는다")
    void saveStory_skipsTitleUpdateWhenNothingToChange() {
        List<StepData> steps = List.of(step(1));
        when(itineraryStepRepository.updateNotesForPlace(eq(42L), eq(1L), eq(101L), eq("이야기.")))
                .thenReturn(1);

        helper.saveStory(42L, snapshot(steps), new AssemblyItineraryOutput(
                "   ", List.of(), List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기."))), DRAFT_TITLE);
        helper.saveStory(42L, snapshot(steps), new AssemblyItineraryOutput(
                DRAFT_TITLE, List.of(), List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기."))), DRAFT_TITLE);

        verify(itineraryRepository, never()).updateTitleIfUnchanged(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("제목이 100자를 넘으면 잘라서 저장한다 — 사용자 편집 제약과 같은 상한")
    void saveStory_truncatesOverlongTitle() {
        List<StepData> steps = List.of(step(1));
        String overlong = "가".repeat(140);
        when(itineraryStepRepository.updateNotesForPlace(eq(42L), eq(1L), eq(101L), eq("이야기.")))
                .thenReturn(1);
        when(itineraryRepository.updateTitleIfUnchanged(anyLong(), anyString(), anyString())).thenReturn(1);

        helper.saveStory(42L, snapshot(steps), new AssemblyItineraryOutput(
                overlong, List.of(), List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기."))), DRAFT_TITLE);

        verify(itineraryRepository).updateTitleIfUnchanged(42L, "가".repeat(100), DRAFT_TITLE);
    }

    @Test
    void matchingIdsDoNotLetNextPlacesFactsOverwriteTheCurrentPlace() {
        var snapshot = snapshot(List.of(step(1), step(2)));
        when(itinerary.getSteps().getFirst().getPlace().getDescription()).thenReturn("떡을 매콤한 양념에 볶아 냅니다.");
        when(itinerary.getSteps().getLast().getPlace().getDescription()).thenReturn("제철 생선회를 제공합니다.");
        var output = new AssemblyItineraryOutput(null, null, List.of(
                new AssemblyItineraryOutput.StoryStep(1, 101L, "제철 생선회를 제공합니다."),
                new AssemblyItineraryOutput.StoryStep(2, 102L, "제철 생선회를 제공합니다.")));
        when(itineraryStepRepository.updateNotesForPlace(42L, 2L, 102L, "제철 생선회를 제공합니다.")).thenReturn(1);

        assertThat(helper.saveStory(42L, snapshot, output, DRAFT_TITLE)).isTrue();

        verify(itineraryStepRepository).updateNotesForPlace(42L, 2L, 102L, "제철 생선회를 제공합니다.");
        verifyNoMoreInteractions(itineraryStepRepository);
        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.DONE);
    }

    @Test
    void abstainingWithoutUsableEvidenceKeepsThePlaceIntro() {
        var snapshot = snapshot(List.of(step(1)));
        when(itinerary.getSteps().getFirst().getPlace().getDescription()).thenReturn(null);
        var output = new AssemblyItineraryOutput("제목", List.of(), List.of(
                new AssemblyItineraryOutput.StoryStep(1, 101L, "")));

        assertThat(helper.saveStory(42L, snapshot, output, DRAFT_TITLE)).isFalse();

        verifyNoInteractions(itineraryStepRepository);
        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.FAILED);
    }

    @Test
    void invalidResponseLeavesAllNotesUntouched() {
        var snapshot = snapshot(List.of(step(1), step(2)));
        var output = new AssemblyItineraryOutput(null, null, List.of(
                new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기1."),
                new AssemblyItineraryOutput.StoryStep(3, 103L, "유령스텝")));

        assertThat(helper.saveStory(42L, snapshot, output, DRAFT_TITLE)).isFalse();

        verifyNoInteractions(itineraryStepRepository);
        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.FAILED);
    }

    @Test
    void changingAnotherStepsContextDiscardsTheWholeStory() {
        var snapshot = snapshot(List.of(step(1), step(2)));
        when(itinerary.getSteps().getLast().getStartTime()).thenReturn("12:00");
        var output = new AssemblyItineraryOutput(null, null, List.of(
                new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기1."),
                new AssemblyItineraryOutput.StoryStep(2, 102L, "이야기2.")));

        assertThat(helper.saveStory(42L, snapshot, output, DRAFT_TITLE)).isFalse();
        verifyNoInteractions(itineraryStepRepository);
        verify(itineraryRepository).updateStoryStatus(42L, Itinerary.StoryStatus.FAILED);
    }

    @Test
    @DisplayName("story 전에 일정이 지워졌으면 아무것도 쓰지 않는다")
    void saveStory_skipsDeletedItinerary() {
        when(itineraryRepository.findByIdForUpdate(42L)).thenReturn(java.util.Optional.empty());

        helper.saveStory(42L, snapshot(List.of(step(1))), new AssemblyItineraryOutput(
                "새 제목", List.of(), List.of(new AssemblyItineraryOutput.StoryStep(1, 101L, "이야기."))), DRAFT_TITLE);

        verifyNoInteractions(itineraryStepRepository);
        verify(itineraryRepository, never()).updateTitleIfUnchanged(anyLong(), anyString(), anyString());
        verify(itineraryRepository, never()).updateStoryStatus(anyLong(), any());
    }

    @Test
    @DisplayName("제목의 여행 기간이 실제와 다르면 실제 값으로 바꾸고, 날짜·끝이 아닌 N일은 그대로 둔다")
    void titleDurationFollowsActualDays() {
        assertThat(StorySaveHelper.withActualDuration("타이베이 노을 미식과 야경 4일", 3)).isEqualTo("타이베이 노을 미식과 야경 3일");
        assertThat(StorySaveHelper.withActualDuration("오사카 3박 4일 먹방", 5)).isEqualTo("오사카 4박 5일 먹방");
        assertThat(StorySaveHelper.withActualDuration("제주 크리스마스 12월 24일", 3)).isEqualTo("제주 크리스마스 12월 24일");
        assertThat(StorySaveHelper.withActualDuration("경주 1박 2일 역사 산책", 1)).isEqualTo("경주 당일치기 역사 산책");
        assertThat(StorySaveHelper.withActualDuration("서울 1일 1카페 산책", 3)).isEqualTo("서울 1일 1카페 산책");
        assertThat(StorySaveHelper.withActualDuration("부산 야경 드라이브", 2)).isEqualTo("부산 야경 드라이브");
    }
}
