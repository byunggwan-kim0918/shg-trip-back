package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryStepRepository;
import com.shg.trip.shgtrip.domain.planning.dto.AssemblyItineraryOutput;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @Async 서비스에서 자기 호출 없이 @Transactional을 적용하려고 분리한 빈이다.
 * 스텝별 notes를 한 트랜잭션에 묶어야 중간 예외 때 일부 스텝만 story가 채워진 채 남지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StorySaveHelper {

    /** 사용자 편집 제약({@code ItineraryUpdateRequest} 100자)과 같은 값이다. */
    private static final int MAX_TITLE_LENGTH = 100;

    private final ItineraryStepRepository itineraryStepRepository;
    private final ItineraryRepository itineraryRepository;

    public record StoryStepRef(Long id, Long placeId, int order, int day, String start, String end, String notes) {
        boolean matches(StepData step) {
            return id != null && placeId != null && step.place() != null && placeId.equals(step.place().placeId())
                    && order == step.stepOrder() && day == step.dayNumber()
                    && Objects.equals(start, step.startTime()) && Objects.equals(end, step.endTime());
        }
    }

    public record Snapshot(LocalDate startDate, LocalDate endDate, List<StoryStepRef> steps) {
        public static Snapshot of(Itinerary itinerary) {
            var steps = itinerary.getSteps().stream().map(step -> new StoryStepRef(step.getId(),
                    step.getPlace() == null ? null : step.getPlace().getId(), step.getStepOrder(), step.getDayNumber(),
                    step.getStartTime(), step.getEndTime(), step.getNotes()))
                    .sorted(Comparator.comparingInt(StoryStepRef::order)).toList();
            return new Snapshot(itinerary.getStartDate(), itinerary.getEndDate(), steps);
        }

        boolean matches(List<StepData> fixedSteps) {
            if (steps.isEmpty() || steps.size() != fixedSteps.size()) return false;
            var expected = fixedSteps.stream().sorted(Comparator.comparingInt(StepData::stepOrder)).toList();
            for (int i = 0; i < steps.size(); i++) {
                if (!steps.get(i).matches(expected.get(i))) return false;
            }
            return true;
        }
    }

    /** 전체 구조가 그대로일 때만 설명과 제목을 같은 트랜잭션에 반영한다. */
    @Transactional
    public boolean saveStory(Long itineraryId, Snapshot snapshot, AssemblyItineraryOutput storyOutput,
                             String draftTitle) {
        // 편집과 같은 순서로 일정을 먼저 잠근다. 다른 스텝에 의존하는 문맥도 함께 대조한다.
        Itinerary itinerary = itineraryRepository.findByIdForUpdate(itineraryId).orElse(null);
        if (itinerary == null || itinerary.getStoryStatus() == Itinerary.StoryStatus.DONE) return false;

        Map<Integer, Long> expected = new HashMap<>();
        for (StoryStepRef step : snapshot.steps()) expected.put(step.order(), step.placeId());
        Map<Integer, String> stories = storyOutput.storiesFor(expected);
        if (stories.isEmpty() || expected.size() != snapshot.steps().size() || !snapshot.equals(Snapshot.of(itinerary))) {
            itineraryRepository.updateStoryStatus(itineraryId, Itinerary.StoryStatus.FAILED);
            return false;
        }

        int written = 0;
        for (var step : itinerary.getSteps()) {
            String story = AssemblyItineraryOutput.groundedStory(stories.get(step.getStepOrder()),
                    step.getPlace().getDescription());
            if (story == null) continue;
            if (itineraryStepRepository.updateNotesForPlace(itineraryId, step.getId(), step.getPlace().getId(), story) != 1) {
                throw new IllegalStateException("잠근 일정의 설명 대상 스텝이 바뀌었습니다.");
            }
            written++;
        }
        if (written == 0) {
            itineraryRepository.updateStoryStatus(itineraryId, Itinerary.StoryStatus.FAILED);
            return false;
        }

        int days = snapshot.startDate() == null || snapshot.endDate() == null
                ? snapshot.steps().stream().mapToInt(StoryStepRef::day).max().orElse(0)
                : (int) ChronoUnit.DAYS.between(snapshot.startDate(), snapshot.endDate()) + 1;
        replaceTitleIfUntouched(itineraryId, storyOutput.title(), draftTitle, days);
        itineraryRepository.updateStoryStatus(itineraryId, Itinerary.StoryStatus.DONE);
        return true;
    }

    /**
     * 이야기를 쓰지 못한 일정을 FAILED로 남긴다. {@link #saveStory}가 롤백된 뒤 따로 커밋해야 하므로 호출자에 트랜잭션이 없어야 한다.
     *
     * @return 기록했으면 true. 이미 끝난 상태거나 기록이 실패하면 false이고, 남은 PENDING은 {@link StaleStoryJob}이 맡는다
     */
    public boolean markFailed(Long itineraryId) {
        try {
            return itineraryRepository.transitionStoryStatus(itineraryId, Itinerary.StoryStatus.PENDING,
                    Itinerary.StoryStatus.FAILED) > 0;
        } catch (RuntimeException e) {
            log.warn("story 실패 상태 기록 실패 (itineraryId={}): {}", itineraryId, e.getMessage());
            return false;
        }
    }

    private static final Pattern NIGHTS_AND_DAYS = Pattern.compile("\\d+박\\s*\\d+일");
    private static final Pattern TRAILING_DAYS = Pattern.compile("(?<![\\d월]\\s?)\\d+일$");

    /**
     * 제목의 여행 기간이 실제와 다르면 실제 값으로 바꾼다. 모델이 프롬프트 예시의 일수를 따라 쓴다.
     * "N박 M일"과 끝에 붙은 "N일"만 본다. 날짜("12월 24일")·"1일 1카페"는 기간이 아니다. 하루 일정은 "당일치기"다.
     */
    static String withActualDuration(String title, int days) {
        if (days <= 0) return title;
        Matcher nightsAndDays = NIGHTS_AND_DAYS.matcher(title);
        if (nightsAndDays.find()) return nightsAndDays.replaceAll(days == 1 ? "당일치기" : (days - 1) + "박 " + days + "일");
        return TRAILING_DAYS.matcher(title).replaceAll(days + "일");
    }

    /**
     * 제목이 아직 구조 저장 시점의 임시값일 때만 교체한다.
     * complete와 story 사이에 사용자가 고친 제목을 무조건 덮으면 그 편집이 사라진다.
     */
    private void replaceTitleIfUntouched(Long itineraryId, String storyTitle, String draftTitle, int days) {
        if (storyTitle == null || storyTitle.isBlank() || draftTitle == null) return;

        String next = withActualDuration(storyTitle.strip(), days);
        if (next.length() > MAX_TITLE_LENGTH) next = next.substring(0, MAX_TITLE_LENGTH).strip();
        if (next.equals(draftTitle)) return;

        int affected = itineraryRepository.updateTitleIfUnchanged(itineraryId, next, draftTitle);
        if (affected == 0) {
            log.info("제목 교체 생략 — 그사이 제목이 변경됨(사용자 편집 추정) (itineraryId={})", itineraryId);
        } else {
            log.info("제목 교체: itineraryId={} '{}' → '{}'", itineraryId, draftTitle, next);
        }
    }
}
