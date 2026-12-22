package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Fact;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Item;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftEvent;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.EventOp;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldSource;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 이벤트를 순서대로 접는다. 같은 필드는 나중 값이 이기되, 사용자가 말한 값은 모델 추론이 덮지 못한다.
 * 항목 수정은 그 항목 필드를 지우는 이벤트 뒤에 새 해석을 붙이는 것이라 다른 항목의 답은 그대로 남는다.
 */
public final class DraftFolder {

    private DraftFolder() {}

    public static Draft fold(List<DraftEvent> events) {
        Map<DraftField, Fact> values = new EnumMap<>(DraftField.class);
        Map<DraftField, List<Item>> lists = new EnumMap<>(DraftField.class);
        Map<Slot, FieldStatus> outcomes = new EnumMap<>(Slot.class);

        List<DraftEvent> ordered = new ArrayList<>(events);
        ordered.sort(Comparator.comparingLong(DraftEvent::seq));
        for (DraftEvent e : ordered) {
            if (e.field() == null) {
                if (e.op() == EventOp.CLEAR) outcomes.remove(e.slot());
                else if (e.status() != null) outcomes.put(e.slot(), e.status());
                continue;
            }
            if (e.field() == DraftField.MUST_VISIT && e.source() == FieldSource.USER
                    && outcomes.get(Slot.ANCHORS) == FieldStatus.NEEDS_VISIT_TARGET) outcomes.remove(Slot.ANCHORS);
            if (e.field().isList()) applyList(lists, e);
            else applyValue(values, e);
        }
        lists.values().removeIf(List::isEmpty);
        return new Draft(values, lists, outcomes);
    }

    private static void applyValue(Map<DraftField, Fact> values, DraftEvent e) {
        switch (e.op()) {
            case SET -> {
                Fact current = values.get(e.field());
                if (current != null && current.source().fromUser() && !e.source().fromUser()) return;
                values.put(e.field(), new Fact(e.value(), e.source(), e.raw(), e.seq()));
            }
            case CLEAR -> values.remove(e.field());
            default -> { }
        }
    }

    private static void applyList(Map<DraftField, List<Item>> lists, DraftEvent e) {
        List<Item> items = lists.computeIfAbsent(e.field(), f -> new ArrayList<>());
        if (e.op() == EventOp.CLEAR) {
            if (e.field() == DraftField.MUST_VISIT) {
                for (Item item : items) {
                    if (item.requiredText() != null) removeCopies(lists, e.field(), TextNormalizer.key(item.text()), item.requiredText());
                }
            }
            items.clear();
            return;
        }
        String key = TextNormalizer.key(e.value());
        if (e.op() == EventOp.REMOVE && Draft.WISH_FIELDS.contains(e.field()) && e.source() == FieldSource.USER) {
            withdrawWish(lists, e);
            return;
        }
        Item previous = items.stream().filter(i -> TextNormalizer.key(i.text()).equals(key)).findFirst().orElse(null);
        if (previous == null) {
            if (e.op() == EventOp.ADD) items.add(new Item(e.value(), e.source(), e.raw(), e.date(), e.time(),
                    e.seq(), e.latestTime(), e.durationMinutes()));
            return;
        }
        if (previous.source().fromUser() && !e.source().fromUser()) return;
        if (previous.source() == FieldSource.USER && e.source() == FieldSource.TENTATIVE) return;

        int index = items.indexOf(previous);
        if (e.op() == EventOp.REMOVE) {
            if (e.source() == FieldSource.USER) items.remove(index);
            return;
        }
        String known = Draft.WISH_FIELDS.contains(e.field()) && e.source() == FieldSource.USER
                ? previous.requiredText() : null;
        String raw = e.raw();
        if (e.op() == EventOp.ADD) {
            if (known != null) raw = ExplicitWishScope.mergeScope(known, raw, e.value());
            items.set(index, new Item(e.value(), e.source(), raw,
                    e.date() != null ? e.date() : previous.date(),
                    e.time() != null ? e.time() : previous.time(), e.seq(),
                    e.time() != null ? e.latestTime() : previous.latestTime(),
                    e.durationMinutes() != null ? e.durationMinutes() : previous.durationMinutes()));
        }
        if (known == null || known.equals(raw)) return;
        for (String clause : known.split(" / ")) {
            if (raw == null || !raw.contains(clause)) removeCopies(lists, e.field(), key, clause);
        }
    }

    private static void withdrawWish(Map<DraftField, List<Item>> lists, DraftEvent event) {
        String name = event.value();
        String key = TextNormalizer.key(name);
        var sources = lists.getOrDefault(event.field(), List.of()).stream()
                .filter(i -> key.equals(TextNormalizer.key(i.text()))).map(Item::raw)
                .filter(java.util.Objects::nonNull).toList();
        for (DraftField field : Draft.WISH_FIELDS) {
            List<Item> items = lists.get(field);
            if (items == null) continue;
            var iterator = items.listIterator();
            while (iterator.hasNext()) {
                Item item = iterator.next();
                boolean namedItem = key.equals(TextNormalizer.key(item.text()));
                if (field != event.field() && !sources.contains(item.raw())
                        && (field != DraftField.PRIORITIES || namedItem)) continue;
                String known = item.requiredText();
                String target = namedItem ? known : ExplicitWishScope.requiredText(item.raw(), name);
                if (!namedItem && (known == null || target == null)) continue;
                String kept = ExplicitWishScope.afterRemoval(target, event.raw());
                if (target != null && known != null && !target.equals(known)) {
                    var removed = new ArrayList<>(List.of(target.split(" / ")));
                    if (kept != null) removed.removeAll(List.of(kept.split(" / ")));
                    var remaining = new ArrayList<>(List.of(known.split(" / ")));
                    remaining.removeAll(removed);
                    kept = remaining.isEmpty() ? null : String.join(" / ", remaining);
                }
                if (kept == null) iterator.remove();
                else iterator.set(item.withRaw(kept));
            }
        }
    }

    // 다른 필드에 남은 같은 발화의 복사본만 지운다. 예약·회피는 독립된 조건이다.
    private static void removeCopies(Map<DraftField, List<Item>> lists, DraftField field, String name, String clause) {
        String sentence = TextNormalizer.key(clause);
        for (DraftField other : Draft.WISH_FIELDS) {
            if (field == other || !lists.containsKey(other)) continue;
            lists.get(other).removeIf(copy -> {
                String key = TextNormalizer.key(copy.text());
                return (key.equals(name) || key.equals(sentence) || name.equals(sentence))
                        && clause.equals(copy.requiredText());
            });
        }
    }
}
