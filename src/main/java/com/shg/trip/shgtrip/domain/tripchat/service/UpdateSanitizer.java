package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.itinerary.dto.WizardOptionIds;
import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import com.shg.trip.shgtrip.domain.planning.service.TripFeasibility;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftEvent;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.EventOp;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldSource;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 모델이 낸 갱신을 서버 규칙으로 걸러 이벤트로 바꾼다. 모델 JSON은 스키마를 지켜도 값은 믿지 않는다. */
public final class UpdateSanitizer {

    private static final Pattern TIME = Pattern.compile("([01]?\\d|2[0-3]):[0-5]\\d");
    private static final Set<String> TRANSPORTS = Set.of("car", "walk", "walk_transit", "transit", "taxi", "mixed", "any");
    private static final Set<String> LODGING_STATES = Set.of("booked", "wish", "none");
    private static final Set<String> BUDGET_SCOPES = Set.of("total", "per_person", "excluding_lodging");
    private static final int MAX_ITEMS_PER_ANSWER = 8;
    private static final int MAX_RAW = 200;

    /**
     * 과거("작년 1월")나 10일을 크게 넘는 기간("한 달 살기") 표현에서 나온 날짜는 버린다.
     * 모델이 "작년 1월"을 내년으로 옮기면 사용자가 말하지 않은 날짜가 된다.
     */
    private static final Pattern OUT_OF_RANGE_DATE_EXPRESSION = Pattern.compile(
            "작년|지난\\s?해|재작년|지난\\s?달|지난\\s?주|어제|그저께"
                    + "|([한두세네]\\s?달|\\d+\\s?개월|보름|(?<!\\d)([2-9]|\\d{2,})\\s?주일?)\\s?(살기|동안|간|짜리|여행|일정|체류|머물)");

    private UpdateSanitizer() {}

    private static Integer reservationDuration(String value) {
        if (value == null || !value.matches("[0-9]{1,3}")) return null;
        int minutes = Integer.parseInt(value);
        return minutes >= 1 && minutes <= 720 ? minutes : null;
    }

    public static List<DraftEvent> toEvents(Interpretation interpretation, Slot currentSlot, String answer,
                                            LongSupplier seq) {
        return toEvents(interpretation, currentSlot, answer, seq, null);
    }

    static List<DraftEvent> toEvents(Interpretation interpretation, Slot currentSlot, String answer,
                                     LongSupplier seq, Draft previous) {
        List<DraftEvent> events = new ArrayList<>();
        var evidence = new ChangeEvidence(answer);
        Draft.Item followUp = interpretation.isAnswer() && answer.length() <= MAX_RAW
                && (currentSlot == Slot.EXTRAS || currentSlot == Slot.ANCHORS)
                ? evidence.visitFollowUp(previous) : null;
        Matcher outOfRange = OUT_OF_RANGE_DATE_EXPRESSION.matcher(answer);
        String outOfRangePhrase = outOfRange.find() ? outOfRange.group() : null;
        Map<DraftField, Integer> perField = new EnumMap<>(DraftField.class);

        for (Interpretation.Update u : interpretation.safeUpdates()) {
            DraftField field = enumOrNull(DraftField.class, u.field());
            EventOp op = enumOrNull(EventOp.class, u.op());
            if (field == null || op == null) continue;
            String raw = rawOrNull(u.raw(), answer);
            // 인용을 검증하지 못해도 사용자 명령 자체의 목적어와 연산이 독립적으로 일치할 수 있다.
            if (raw == null && field == DraftField.MUST_VISIT && op == EventOp.ADD && u.value() != null
                    && u.value().equals(evidence.explicitAddition())) raw = answer.strip();
            if (outOfRangePhrase != null && isDateField(field)
                    && (raw == null || TextNormalizer.containsKey(raw, outOfRangePhrase))) continue;

            // 미정·맡김은 항목 상태라 연산 종류와 상관없이 받는다.
            FieldStatus status = parseStatus(u.status());
            if (field == DraftField.BUDGET_POLICY && (op != EventOp.SET || status != FieldStatus.KNOWN)) continue;
            // 출발편 취소는 해석기가 SET/NONE으로 보내던 형식도 지원한다.
            if (status == FieldStatus.NONE && op == EventOp.SET && ChangeEvidence.endpoint(field)) op = EventOp.CLEAR;
            if (op == EventOp.CLEAR || op == EventOp.REMOVE) {
                if (!"user".equals(lower(u.source())) || raw == null) continue;
                String target = op == EventOp.REMOVE ? normalizeValue(field, u.value()) : null;
                if (op == EventOp.REMOVE && (!field.isList() || target == null)) continue;
                String removal = evidence.withdrawal(raw, target, field, previous);
                if (removal == null) continue;
                events.add(op == EventOp.CLEAR ? DraftEvent.clearField(seq.getAsLong(), field)
                        : new DraftEvent(seq.getAsLong(), field.slot(), field, op, target,
                        FieldStatus.KNOWN, FieldSource.USER, removal, null, null));
                if (status == FieldStatus.NONE) {
                    events.add(DraftEvent.slotOutcome(seq.getAsLong(), field.slot(), status, removal));
                }
                continue;
            }
            if (status != FieldStatus.KNOWN) {
                events.add(DraftEvent.slotOutcome(seq.getAsLong(), field.slot(), status, raw));
                continue;
            }
            if (field.isList() ? op == EventOp.SET : op == EventOp.ADD) continue;
            String value = normalizeValue(field, u.value());
            if (value == null) continue;
            // 원문 일부를 인용한 것만으로 다른 지점을 고정하지 않는다. 지시어로 시각만 바꾸는 경우는 기존 대상만 허용한다.
            if (op == EventOp.ADD && field == DraftField.MUST_VISIT && raw != null
                    && !TextNormalizer.containsKey(answer, value)) {
                if (followUp == null || !TextNormalizer.key(followUp.text()).equals(TextNormalizer.key(value))) continue;
                raw = answer.strip();
            }
            if (raw != null && op == EventOp.ADD && (field == DraftField.MUST_VISIT || field == DraftField.PRIORITIES)) {
                String clause = ExplicitWishScope.optionalClause(answer, value);
                if (ExplicitWishScope.example(clause)) continue;
                if (clause != null) {
                    field = DraftField.PRIORITIES;
                    raw = TextNormalizer.cap(clause, MAX_RAW);
                }
            }
            String scoped = null;
            // 모델이 음식명만 인용해도 같은 답의 날짜·끼니를 잃지 않는다. 추론이나 삭제를 승격하지 않는다.
            if (op == EventOp.ADD && raw != null && "user".equals(lower(u.source()))
                    && Draft.WISH_FIELDS.contains(field)) {
                scoped = ExplicitWishScope.requiredText(answer, value);
                if (scoped != null && scoped.length() <= MAX_RAW) raw = scoped;
            }
            if (op == EventOp.ADD && field == DraftField.MUST_VISIT && raw != null
                    && evidence.withdrawal(raw, value, field, previous) != null) continue;
            if (field == DraftField.MUST_VISIT && op == EventOp.ADD && raw != null) {
                String correction = evidence.correction(value);
                if (correction != null) {
                    if (previous == null || previous.items(field).stream().noneMatch(i -> i.text().equals(value))) continue;
                    raw = correction;
                } else if (followUp == null && scoped == null
                        && !evidence.acceptsVisit(value, currentSlot == Slot.ANCHORS)) continue;
            }
            if (field.isList() && perField.merge(field, 1, Integer::sum) > MAX_ITEMS_PER_ANSWER) continue;

            FieldSource source = source(u.source(), raw, field);
            if (field == DraftField.DESTINATION && evidence.rejectsDestination(value)) continue;
            if (op == EventOp.SET && previous != null && (previous.fact(field)
                    .filter(f -> f.source().fromUser() && !f.value().equals(value)).isPresent()
                    || field == DraftField.LODGING_STATE && "none".equals(value) && previous.value(DraftField.LODGING) != null)) {
                if (source != FieldSource.USER || !evidence.supportsValue(field, value, raw, field.slot() == currentSlot)) continue;
            }
            if (field == DraftField.BUDGET_POLICY && (source != FieldSource.USER || !ChangeEvidence.budgetPolicySupported(value, raw))) continue;
            String date = field == DraftField.BOOKED ? isoDate(u.date()) : null;
            String time = field == DraftField.BOOKED ? normalizeTime(u.time()) : null;
            String latestTime = time == null ? null : normalizeTime(u.latestTime());
            Integer duration = field == DraftField.BOOKED ? reservationDuration(u.durationMinutes()) : null;
            if ((field == DraftField.START_DATE || field == DraftField.END_DATE)
                    && evidence.contradictsDate(field, value, raw)) continue;
            if (date != null && evidence.contradictsDate(field, date, raw)) continue;
            if (previous != null && field == DraftField.BOOKED) {
                var booked = previous.items(field);
                var prior = booked.stream().filter(i -> TextNormalizer.key(i.text()).equals(TextNormalizer.key(value)))
                        .findFirst().orElse(null);
                if (prior != null && prior.source().fromUser()) {
                    if (source != FieldSource.USER || !evidence.bookingChange(booked.size(), prior,
                            date, time, latestTime, duration)) continue;
                    if (time != null && time.equals(prior.time()) && latestTime == null) time = null;
                }
            }
            events.add(new DraftEvent(seq.getAsLong(), field.slot(), field, op, value, FieldStatus.KNOWN, source,
                    source.fromUser() ? raw : null, date, time, latestTime, duration));
        }

        // 모델이 후속 조건을 누락해도 명시적인 단일 방문 수정은 사용자 발화로 복구한다.
        if (followUp != null && events.stream().noneMatch(e -> e.field() == DraftField.MUST_VISIT)) {
            events.add(new DraftEvent(seq.getAsLong(), DraftField.MUST_VISIT.slot(), DraftField.MUST_VISIT,
                    EventOp.ADD, followUp.text(), FieldStatus.KNOWN, FieldSource.USER, answer.strip(), null, null));
        }
        if (interpretation.isAnswer() && previous != null) {
            recoverVisitChanges(previous, answer, evidence, events, seq);
        }
        // 단일 장소의 모델 추가 제안은 위에서 이미 채택하거나 기각했다. 원문 인용만으로 재승격하지 않는다.
        boolean proposedVisit = interpretation.safeUpdates().stream().anyMatch(u ->
                "MUST_VISIT".equalsIgnoreCase(u.field()) && "ADD".equalsIgnoreCase(u.op()));
        recoverExplicitClauses(answer, events, seq, previous, proposedVisit);
        FieldStatus outcome = switch (lower(interpretation.slotOutcome())) {
            case "undecided" -> FieldStatus.UNDECIDED;
            case "any" -> FieldStatus.ANY;
            case "delegated" -> FieldStatus.DELEGATED;
            case "none" -> FieldStatus.NONE;
            default -> null;
        };
        if (outcome != null && currentSlot != Slot.EXTRAS) {
            events.add(DraftEvent.slotOutcome(seq.getAsLong(), currentSlot, outcome, TextNormalizer.cap(answer, MAX_RAW)));
        }
        if (interpretation.isAnswer() && previous != null) {
            var swap = ChangeEvidence.replacement(previous, answer);
            if (swap != null) applyReplacement(swap, events, seq, answer);
        }
        return keepConflictedWishes(events);
    }

    /**
     * 같은 답에서 피할 음식을 새로 더하며 그와 부딪히는 바람을 지운 모델 출력은 지우기를 받지 않는다. 어느 쪽을
     * 따를지는 여행자가 고르기 전이라 {@link TripFeasibilityQuestions}가 되묻는다. 되묻기에 답해 바람만 지우는 것은 그대로 받는다.
     */
    private static List<DraftEvent> keepConflictedWishes(List<DraftEvent> events) {
        List<PlaceRestriction> avoid = new ArrayList<>();
        for (DraftEvent e : events) {
            if (e.field() == DraftField.FOOD_AVOID && e.op() != EventOp.REMOVE && e.op() != EventOp.CLEAR) {
                avoid.addAll(GeneratorSupport.restrictionsOf(e.value()));
            }
        }
        if (avoid.isEmpty()) return events;
        return events.stream().filter(e -> !(e.op() == EventOp.REMOVE
                && (e.field() == DraftField.FOOD_LIKES || e.field() == DraftField.PRIORITIES)
                && TripFeasibility.dishConflict(e.value(), avoid) != null)).toList();
    }

    private static void applyReplacement(ChangeEvidence.Replacement swap, List<DraftEvent> events,
                                         LongSupplier seq, String answer) {
        var field = swap.field();
        events.removeIf(e -> e.field() == field && (e.op() == EventOp.CLEAR || swap.oldName().equals(e.value())
                || swap.newName() == null || swap.newName().equals(e.value()))
                || e.field() == DraftField.PRIORITIES && e.op() == EventOp.ADD && swap.addition().equals(e.raw()));
        String target = normalizeValue(field, swap.newName());
        if (target == null || !target.equals(swap.newName()) || swap.addition().length() > MAX_RAW) {
            events.add(DraftEvent.slotOutcome(seq.getAsLong(), Slot.ANCHORS, FieldStatus.NEEDS_VISIT_TARGET,
                    TextNormalizer.cap(answer, MAX_RAW)));
            return;
        }
        if (!TextNormalizer.key(target).equals(TextNormalizer.key(swap.oldName()))) {
            events.add(new DraftEvent(seq.getAsLong(), field.slot(), field, EventOp.REMOVE, swap.oldName(),
                    FieldStatus.KNOWN, FieldSource.USER, swap.removal(), null, null));
        }
        events.add(new DraftEvent(seq.getAsLong(), field.slot(), field, EventOp.ADD, target,
                FieldStatus.KNOWN, FieldSource.USER, swap.addition(), null, null));
    }

    private static void recoverVisitChanges(Draft previous, String answer, ChangeEvidence evidence,
                                            List<DraftEvent> events, LongSupplier seq) {
        DraftField field = DraftField.MUST_VISIT;
        for (Draft.Item item : previous.items(field)) {
            if (item.source() != FieldSource.USER || events.stream().anyMatch(e -> e.field() == field
                    && (e.op() == EventOp.CLEAR || item.text().equals(e.value()) && e.source() == FieldSource.USER))) continue;
            String removal = evidence.withdrawal(answer, item.text(), field, previous);
            String change = removal == null ? evidence.correction(item.text()) : removal;
            if (change == null || change.length() > MAX_RAW) continue;
            events.add(new DraftEvent(seq.getAsLong(), field.slot(), field, removal == null ? EventOp.ADD : EventOp.REMOVE,
                    item.text(), FieldStatus.KNOWN, FieldSource.USER, change, null, null));
        }
    }

    private static boolean recoverAdditions(String clause, List<DraftEvent> events, LongSupplier seq,
                                             boolean proposedVisit) {
        List<String> names = ExplicitWishScope.requestedAdditions(clause);
        if (names.isEmpty() || proposedVisit && names.size() == 1) return false;
        DraftField field = DraftField.MUST_VISIT;
        // 결합한 명칭 하나로 검색하거나 목록과 개별 항목을 동시에 필수화하지 않는다.
        if (names.size() > 1) {
            events.removeIf(e -> e.op() == EventOp.ADD && e.source() == FieldSource.USER
                    && (e.field() == field || e.field() == DraftField.PRIORITIES)
                    && clause.equals(e.raw()) && names.stream().allMatch(n -> TextNormalizer.containsKey(e.value(), n)));
        }
        var present = events.stream().filter(e -> e.field() == field && e.op() == EventOp.ADD
                && e.source() == FieldSource.USER).map(e -> TextNormalizer.key(e.value())).toList();
        var missing = names.stream().filter(n -> !present.contains(TextNormalizer.key(n))).toList();
        if (present.size() + missing.size() > MAX_ITEMS_PER_ANSWER || clause.length() > MAX_RAW
                || missing.stream().anyMatch(n -> !n.equals(normalizeValue(field, n)))) {
            events.add(DraftEvent.slotOutcome(seq.getAsLong(), Slot.ANCHORS, FieldStatus.NEEDS_VISIT_TARGET,
                    TextNormalizer.cap(clause, MAX_RAW)));
            return true;
        }
        for (String name : missing) {
            events.add(new DraftEvent(seq.getAsLong(), field.slot(), field, EventOp.ADD, name,
                    FieldStatus.KNOWN, FieldSource.USER, clause, null, null));
        }
        return true;
    }

    private static void recoverExplicitClauses(String answer, List<DraftEvent> events, LongSupplier seq,
                                               Draft previous, boolean proposedVisit) {
        long count = events.stream().filter(e -> e.field() == DraftField.PRIORITIES).count();
        for (String clause : ExplicitWishScope.explicitClauses(answer)) {
            if (previous != null && recoverAdditions(clause, events, seq, proposedVisit)) continue;
            if (count >= MAX_ITEMS_PER_ANSWER) break;
            String value = normalizeValue(DraftField.PRIORITIES, clause);
            if (!clause.equals(value)) continue;
            if (events.stream().anyMatch(e -> e.op() == EventOp.ADD && e.source() == FieldSource.USER
                    && Draft.WISH_FIELDS.contains(e.field()) && TextNormalizer.containsKey(e.raw(), clause))) continue;
            List<String> names = ExplicitWishScope.confirmedPlaces(clause);
            if (previous != null && !proposedVisit && names.size() == 1
                    && names.getFirst().equals(normalizeValue(DraftField.MUST_VISIT, names.getFirst()))
                    && events.stream().noneMatch(e -> e.field() == DraftField.MUST_VISIT && names.contains(e.value()))) {
                events.add(new DraftEvent(seq.getAsLong(), Slot.ANCHORS, DraftField.MUST_VISIT, EventOp.ADD,
                        names.getFirst(), FieldStatus.KNOWN, FieldSource.USER, clause, null, null));
                count++;
                continue;
            }
            events.add(new DraftEvent(seq.getAsLong(), Slot.MOOD, DraftField.PRIORITIES, EventOp.ADD, value,
                    FieldStatus.KNOWN, FieldSource.USER, clause, null, null));
            count++;
        }
    }

    /** 원문 조각이 실제 답에 없으면 사용자 발언이 아니라 모델 추론으로 본다. 테마·카테고리는 분류어라 늘 추론이다. */
    private static FieldSource source(String declared, String raw, DraftField field) {
        if (field == DraftField.THEMES || field == DraftField.CATEGORIES) return FieldSource.INFERRED;
        String s = lower(declared);
        if (!s.equals("user") && !s.equals("tentative")) return FieldSource.INFERRED;
        if (raw == null) return FieldSource.INFERRED;
        return s.equals("tentative") ? FieldSource.TENTATIVE : FieldSource.USER;
    }

    private static String rawOrNull(String raw, String answer) {
        // 답은 JSON 문자열로 보내므로 모델이 줄바꿈을 \n 글자 그대로 옮겨 적을 수 있다.
        String r = TextNormalizer.cap(raw == null ? null : raw.replace("\\n", " "), MAX_RAW);
        if (r == null) return null;
        return TextNormalizer.containsKey(answer, r) ? r : null;
    }

    static String normalizeValue(DraftField field, String value) {
        String v = value == null ? null : value.strip();
        if (v == null || v.isEmpty()) return null;
        return switch (field) {
            case DESTINATION, LODGING -> TextNormalizer.cap(v, TripRequestMapper.MAX_DESTINATION);
            case VISIT_AREAS -> TextNormalizer.cap(v, TripRequestMapper.MAX_AREA);
            case STAYS -> stays(v);
            case AREA_TRANSPORT -> pair(v, mode -> inSet(mode, TRANSPORTS));
            case START_DATE, END_DATE -> isoDate(v);
            case DATE_APPROX -> DateCandidates.parseApprox(v) != null ? v : null;
            case NIGHTS -> intIn(v, 1, 30);
            case COMPANION -> inSet(v, GeneratorSupport.COMPANION_LABELS.keySet());
            case PARTY_SIZE -> intIn(v, 1, 20);
            case PRIORITIES -> TextNormalizer.cap(v, 80);
            case THEMES -> inSet(v, WizardOptionIds.THEMES);
            case CATEGORIES -> inSet(v, WizardOptionIds.CATEGORIES);
            case PACE -> inSet(v, WizardOptionIds.PACES);
            case TRANSPORT -> inSet(v, TRANSPORTS);
            case LODGING_STATE -> inSet(v, LODGING_STATES);
            case BUDGET_SCOPE -> inSet(v, BUDGET_SCOPES);
            case BUDGET_POLICY -> inSet(v, Set.of("cap", "target"));
            case BUDGET -> {
                String digits = v.replaceAll("[,\\s원]", "");
                Long amount = TripRequestMapper.parseLong(digits);
                yield amount != null && amount > 0 && amount <= TripRequestMapper.MAX_BUDGET ? String.valueOf(amount) : null;
            }
            case ARRIVAL_TIME, DEPARTURE_TIME -> normalizeTime(v);
            case WALKING, ARRIVAL_HUB, DEPARTURE_HUB, ARRIVAL_NOTE, DEPARTURE_NOTE -> TextNormalizer.cap(v, 60);
            case MUST_VISIT, BOOKED -> TextNormalizer.cap(v, TripRequestMapper.MAX_DESTINATION);
            case FOOD_LIKES, FOOD_AVOID, AVOID_PLACES, AVOID_ACTIVITIES, NOTES -> TextNormalizer.cap(v, 60);
        };
    }

    private static String stays(String v) {
        List<String> out = new ArrayList<>();
        for (String part : v.split(",")) {
            String stay = pair(part, TripRequestMapper::nightsOf);
            if (stay != null && out.size() < TripRequestMapper.MAX_LAYOUT_ITEMS) out.add(stay);
        }
        return out.isEmpty() ? null : String.join(",", out);
    }

    /** "지역|값" 꼴. 지역이 비었거나 값이 형식에 맞지 않으면 null이다. */
    private static String pair(String v, Function<String, String> second) {
        int bar = v.indexOf('|');
        if (bar <= 0) return null;
        String area = TextNormalizer.cap(v.substring(0, bar).strip(), TripRequestMapper.MAX_AREA);
        String value = second.apply(v.substring(bar + 1).strip());
        return area == null || value == null ? null : area + "|" + value;
    }

    private static boolean isDateField(DraftField f) {
        return f == DraftField.START_DATE || f == DraftField.END_DATE || f == DraftField.DATE_APPROX;
    }

    private static FieldStatus parseStatus(String status) {
        return switch (lower(status)) {
            case "undecided" -> FieldStatus.UNDECIDED;
            case "any" -> FieldStatus.ANY;
            case "delegated" -> FieldStatus.DELEGATED;
            case "none" -> FieldStatus.NONE;
            default -> FieldStatus.KNOWN;
        };
    }

    static String isoDate(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return LocalDate.parse(v.strip()).toString();
        } catch (Exception e) {
            return null;
        }
    }

    static String normalizeTime(String v) {
        if (v == null) return null;
        String t = v.strip();
        if (!TIME.matcher(t).matches()) return null;
        return t.length() == 4 ? "0" + t : t;
    }

    private static String intIn(String v, int min, int max) {
        Integer n = TripRequestMapper.parseInt(v.replaceAll("[^0-9]", ""), min, max);
        return n == null ? null : String.valueOf(n);
    }

    private static String inSet(String v, Set<String> allowed) {
        String l = v.toLowerCase(Locale.ROOT);
        return allowed.contains(l) ? l : null;
    }

    private static String lower(String v) {
        return v == null ? "" : v.strip().toLowerCase(Locale.ROOT);
    }

    private static <E extends Enum<E>> E enumOrNull(Class<E> type, String name) {
        if (name == null) return null;
        try {
            return Enum.valueOf(type, name.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
