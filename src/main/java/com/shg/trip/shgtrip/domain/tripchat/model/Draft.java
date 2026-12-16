package com.shg.trip.shgtrip.domain.tripchat.model;

import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 이벤트를 접은 현재 여행 조건. DraftFolder만 만든다. */
public record Draft(
        Map<DraftField, Fact> values,
        Map<DraftField, List<Item>> lists,
        Map<Slot, FieldStatus> outcomes
) {
    public static final List<DraftField> WISH_FIELDS = List.of(DraftField.MUST_VISIT,
            DraftField.FOOD_LIKES, DraftField.PRIORITIES, DraftField.NOTES);

    /** 상담에서 선택한 항목명과 무관하게 사용자가 확정한 요청은 한 번만 전달한다. */
    public record ExtraRequests(List<String> required, List<Item> likes, List<Item> notes) {}

    public ExtraRequests extraRequests() {
        List<String> required = new ArrayList<>();
        List<Item> likes = remaining(DraftField.FOOD_LIKES, required);
        List<Item> notes = remaining(DraftField.NOTES, required);
        return new ExtraRequests(List.copyOf(required), likes, notes);
    }

    private List<Item> remaining(DraftField field, List<String> required) {
        List<Item> rest = new ArrayList<>();
        for (Item item : items(field)) {
            String scope = item.requiredText();
            if (scope == null) rest.add(item);
            else if (!required.contains(scope)) required.add(scope);
        }
        return List.copyOf(rest);
    }

    public record Fact(String value, FieldSource source, String raw, long seq) {}

    public record Item(String text, FieldSource source, String raw, String date, String time, long seq,
                       String latestTime, Integer durationMinutes) {
        public Item(String text, FieldSource source, String raw, String date, String time, long seq) {
            this(text, source, raw, date, time, seq, null, null);
        }

        public Item withRaw(String evidence) {
            return new Item(text, source, evidence, date, time, seq, latestTime, durationMinutes);
        }

        public String requiredText() {
            return source == FieldSource.USER ? ExplicitWishScope.requiredText(raw, text) : null;
        }

        public String requiredMeal() {
            return source == FieldSource.USER ? ExplicitWishScope.requiredMealText(raw, text) : null;
        }

        public String requiredVisit() {
            return source == FieldSource.USER ? ExplicitWishScope.requiredVisitText(raw, text) : null;
        }

        public String timeLabel() {
            return latestTime == null ? time : time + "–" + latestTime;
        }
    }

    public Optional<Fact> fact(DraftField field) {
        return Optional.ofNullable(values.get(field));
    }

    public String value(DraftField field) {
        Fact f = values.get(field);
        return f == null ? null : f.value();
    }

    public List<Item> items(DraftField field) {
        return lists.getOrDefault(field, List.of());
    }

    /** 사용자가 값을 말했으면 KNOWN, 아니면 미정·없음 같은 항목 상태, 둘 다 없으면 null. */
    public FieldStatus slotStatus(Slot slot) {
        boolean userValue = values.entrySet().stream()
                .anyMatch(e -> e.getKey().slot() == slot && e.getValue().source().fromUser())
                || lists.entrySet().stream()
                .anyMatch(e -> e.getKey().slot() == slot
                        && e.getValue().stream().anyMatch(i -> i.source().fromUser()));
        if (userValue) return FieldStatus.KNOWN;
        return outcomes.get(slot);
    }

    public boolean resolved(Slot slot) {
        return slotStatus(slot) != null;
    }

    /** 항목을 채운 사용자 원문 조각 중 가장 최근 것. 수정 화면의 입력창을 채운다. */
    public Optional<String> latestRaw(Slot slot) {
        long best = -1;
        String raw = null;
        for (Map.Entry<DraftField, Fact> e : values.entrySet()) {
            Fact f = e.getValue();
            if (e.getKey().slot() == slot && f.source().fromUser() && f.raw() != null && f.seq() > best) {
                best = f.seq();
                raw = f.raw();
            }
        }
        for (Map.Entry<DraftField, List<Item>> e : lists.entrySet()) {
            if (e.getKey().slot() != slot) continue;
            for (Item i : e.getValue()) {
                if (i.source().fromUser() && i.raw() != null && i.seq() > best) {
                    best = i.seq();
                    raw = i.raw();
                }
            }
        }
        return Optional.ofNullable(raw);
    }
}
