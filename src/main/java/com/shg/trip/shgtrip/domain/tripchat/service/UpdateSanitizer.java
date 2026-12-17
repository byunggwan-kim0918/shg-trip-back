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

    private static boolean budgetPolicySupported(String value, String raw) {
        if (raw == null) return false;
        String evidence = TextNormalizer.key(raw);
        boolean flexible = evidence.matches(".*(가능하면|가급적|되도록|될수있으면|넘어도가|초과해도가).*");
        if ("cap".equals(value)) {
            return !flexible && evidence.matches(".*(상한|한도|최대|이하|이내|넘기지|넘기면안|초과하면안|초과금지).*");
        }
        return flexible || evidence.matches(".*(목표|희망|정도|안팎|대략|내외).*");
    }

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
        Matcher outOfRange = OUT_OF_RANGE_DATE_EXPRESSION.matcher(answer);
        String outOfRangePhrase = outOfRange.find() ? outOfRange.group() : null;
        Map<DraftField, Integer> perField = new EnumMap<>(DraftField.class);

        for (Interpretation.Update u : interpretation.safeUpdates()) {
            DraftField field = enumOrNull(DraftField.class, u.field());
            EventOp op = enumOrNull(EventOp.class, u.op());
            if (field == null || op == null) continue;
            String raw = rawOrNull(u.raw(), answer);
            if (outOfRangePhrase != null && isDateField(field)
                    && (raw == null || TextNormalizer.containsKey(raw, outOfRangePhrase))) continue;

            // 미정·맡김은 항목 상태라 연산 종류와 상관없이 받는다.
            FieldStatus status = parseStatus(u.status());
            if (field == DraftField.BUDGET_POLICY && (op != EventOp.SET || status != FieldStatus.KNOWN)) continue;
            // 출발편 취소는 해석기가 SET/NONE으로 보내던 형식도 지원한다.
            if (status == FieldStatus.NONE && op == EventOp.SET && endpoint(field)) op = EventOp.CLEAR;
            if (op == EventOp.CLEAR || op == EventOp.REMOVE) {
                if (!"user".equals(lower(u.source())) || raw == null) continue;
                String target = op == EventOp.REMOVE ? normalizeValue(field, u.value()) : null;
                if (op == EventOp.REMOVE && (!field.isList() || target == null)) continue;
                String evidence = withdrawal(answer, raw, target, field, previous);
                if (evidence == null) continue;
                events.add(op == EventOp.CLEAR ? DraftEvent.clearField(seq.getAsLong(), field)
                        : new DraftEvent(seq.getAsLong(), field.slot(), field, op, target,
                        FieldStatus.KNOWN, FieldSource.USER, evidence, null, null));
                if (status == FieldStatus.NONE) {
                    events.add(DraftEvent.slotOutcome(seq.getAsLong(), field.slot(), status, evidence));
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
                boolean existing = previous != null && previous.items(field).size() == 1
                        && CHANGE.matcher(answer).find() && !QUESTION.matcher(answer).find()
                        && previous.items(field).stream()
                        .anyMatch(i -> i.source() == FieldSource.USER && TextNormalizer.key(i.text()).equals(TextNormalizer.key(value)));
                if (!existing) continue;
            }
            if (raw != null && op == EventOp.ADD && (field == DraftField.MUST_VISIT || field == DraftField.PRIORITIES)) {
                String clause = ExplicitWishScope.optionalClause(answer, value);
                if (ExplicitWishScope.example(clause)) continue;
                if (clause != null) {
                    field = DraftField.PRIORITIES;
                    raw = TextNormalizer.cap(clause, MAX_RAW);
                }
            }
            // 모델이 음식명만 인용해도 같은 답의 날짜·끼니를 잃지 않는다. 추론이나 삭제를 승격하지 않는다.
            if (op == EventOp.ADD && raw != null && "user".equals(lower(u.source()))
                    && Draft.WISH_FIELDS.contains(field)) {
                String scoped = ExplicitWishScope.requiredText(answer, value);
                if (scoped != null && scoped.length() <= MAX_RAW) raw = scoped;
            }
            if (field.isList() && perField.merge(field, 1, Integer::sum) > MAX_ITEMS_PER_ANSWER) continue;

            FieldSource source = source(u.source(), raw, field);
            if (op == EventOp.SET && contradictsAnswer(field, value, answer)) continue;
            if (op == EventOp.SET && previous != null && (previous.fact(field)
                    .filter(f -> f.source().fromUser() && !f.value().equals(value)).isPresent()
                    || field == DraftField.LODGING_STATE && "none".equals(value) && previous.value(DraftField.LODGING) != null)) {
                if (source != FieldSource.USER || !supportsValue(field, value, answer, raw, field.slot() == currentSlot)) continue;
            }
            if (field == DraftField.BUDGET_POLICY && (source != FieldSource.USER || !budgetPolicySupported(value, raw))) continue;
            String date = field == DraftField.BOOKED ? isoDate(u.date()) : null;
            String time = field == DraftField.BOOKED ? normalizeTime(u.time()) : null;
            String latestTime = time == null ? null : normalizeTime(u.latestTime());
            Integer duration = field == DraftField.BOOKED ? reservationDuration(u.durationMinutes()) : null;
            if (previous != null && field == DraftField.BOOKED) {
                var booked = previous.items(field);
                var prior = booked.stream().filter(i -> TextNormalizer.key(i.text()).equals(TextNormalizer.key(value)))
                        .findFirst().orElse(null);
                if (prior != null && prior.source().fromUser()) {
                    if (source != FieldSource.USER || !bookingChange(answer, booked.size(), prior,
                            date, time, latestTime, duration)) continue;
                    if (time != null && time.equals(prior.time()) && latestTime == null) time = null;
                }
            }
            events.add(new DraftEvent(seq.getAsLong(), field.slot(), field, op, value, FieldStatus.KNOWN, source,
                    source.fromUser() ? raw : null, date, time, latestTime, duration));
        }

        recoverExplicitClauses(answer, events, seq);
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

    // 금액 천 단위 표기는 보존하고 서로 다른 명령의 근거를 합치지 않는다.
    private static final Pattern CLAUSES = Pattern.compile("[.!;；，\\n]+|,(?![0-9]{3})");
    private static final Pattern QUESTION = Pattern.compile("[?？]|(?:나요|까요|는지|된다면|하면|말아|하지\\s*마|않|아니|그대로)");
    private static final Pattern CHANGE = Pattern.compile("바꿔|바꿀|변경|옮겨|수정|정정|대신|말고");
    private static final Pattern WITHDRAWAL = Pattern.compile(
            "^(.+?)(?:빼|제외|삭제|취소|철회|없애|지워|말고|안가|안갈)"
                    + "(?:해|해줘|해주|해줄|할|합니다|했어|하|줘|주|고|게|래|겠다|겠어|세요|요|니다){0,5}$");
    private static final Pattern VISIT_OBJECT = Pattern.compile(
            "(?:에|은|는|을|를|만)?(?:이번(?:에는|(?:여행|일정)에서)?|가는)?(?:방문|관람|일정)?(?:은|는|을|를|만)?");

    private static final Pattern REPLACEMENT = Pattern.compile("말고|대신");
    private static final Pattern CALENDAR_DAY = Pattern.compile(
            "(?<![0-9])(?:([0-9]{4})\\s*년\\s*)?([0-9]{1,2})\\s*월\\s*([0-9]{1,2})\\s*일");
    private static final Pattern KEEP = Pattern.compile("^(?:아니(?:요)?|그냥)?(?:그대로|예정대로|유지|다시가|방금한말.*취소)");

    /** 첫 답변도 원문에서 배제한 목적지나 명시 연도와 충돌하는 날짜를 확정하지 않는다. */
    private static boolean contradictsAnswer(DraftField field, String value, String answer) {
        if (field == DraftField.DESTINATION) {
            for (String clause : CLAUSES.split(answer)) {
                var replacement = REPLACEMENT.matcher(clause);
                while (replacement.find()) {
                    String before = TextNormalizer.key(clause.substring(0, replacement.start()));
                    String key = TextNormalizer.key(value);
                    if ((before.endsWith(key) || before.replaceFirst("[은는을를]$", "").endsWith(key))
                            && !TextNormalizer.containsKey(clause.substring(replacement.end()), value)) return true;
                }
            }
            return false;
        }
        if (field != DraftField.START_DATE && field != DraftField.END_DATE) return false;
        var date = LocalDate.parse(value);
        var day = CALENDAR_DAY.matcher(answer);
        boolean mismatch = false;
        while (day.find()) {
            if (day.group(1) == null || Integer.parseInt(day.group(2)) != date.getMonthValue()
                    || Integer.parseInt(day.group(3)) != date.getDayOfMonth()) continue;
            if (Integer.parseInt(day.group(1)) == date.getYear()) return false;
            mismatch = true;
        }
        return mismatch;
    }

    private static boolean supportsValue(DraftField field, String value, String answer, String quote, boolean answering) {
        for (String clause : CLAUSES.split(answer)) {
            if (!TextNormalizer.containsKey(clause, quote) && !TextNormalizer.containsKey(quote, clause)) continue;
            if (supportsValueInClause(field, value, clause.strip(), answering)) return true;
        }
        return false;
    }

    private static boolean supportsValueInClause(DraftField field, String value, String answer, boolean answering) {
        if (QUESTION.matcher(answer).find()) return false;
        String key = TextNormalizer.key(answer);
        String expected = switch (field) {
            case PARTY_SIZE -> value + "명";
            case NIGHTS -> value + "박";
            case PACE -> GeneratorSupport.PACE_LABELS.get(value).split(" ")[0];
            case TRANSPORT -> GeneratorSupport.TRANSPORT_LABELS.get(value).split(" ")[0];
            case COMPANION -> GeneratorSupport.COMPANION_LABELS.get(value).split(" ")[0].replaceFirst("[과와]$", "");
            case BUDGET -> value.endsWith("0000") ? value.substring(0, value.length() - 4) + "만" : value + "원";
            default -> value;
        };
        if (field == DraftField.BUDGET_POLICY) return budgetPolicySupported(value, answer);
        if (field == DraftField.BUDGET_SCOPE) {
            return switch (value) {
                case "total" -> key.matches(".*(?:전체|총액|총예산|합계|모두합).*");
                case "per_person" -> key.matches(".*(?:1인당|한명당|각자).*");
                default -> false;
            };
        }
        if (field == DraftField.LODGING_STATE && "none".equals(value)) {
            return key.matches("(?:숙소|숙박)(?:는|은|가|이)?(?:없어요|없이|취소했어요|없음)");
        }
        if (field == DraftField.START_DATE || field == DraftField.END_DATE) return dateMentioned(value, answer);
        if (field == DraftField.PARTY_SIZE || field == DraftField.NIGHTS || field == DraftField.BUDGET) {
            return mentionsNumber(key, expected) || field == DraftField.BUDGET && mentionsNumber(key, value + "원");
        }
        if (endpoint(field) && !endpointDirectionMatches(field, answer) && !key.equals(TextNormalizer.key(value))) return false;
        return TextNormalizer.containsKey(answer, expected)
                && (answering && (field == DraftField.COMPANION || field == DraftField.TRANSPORT || field == DraftField.PACE)
                || CHANGE.matcher(answer).find() || key.equals(TextNormalizer.key(expected))
                || key.equals(TextNormalizer.key(value)));
    }

    private static boolean mentionsNumber(String text, String amount) {
        return Pattern.compile("(?<![0-9])" + Pattern.quote(amount) + "(?![0-9])").matcher(text).find();
    }

    private static boolean dateMentioned(String value, String clause) {
        var date = LocalDate.parse(value);
        if (mentionsNumber(clause, value)) return true;
        var day = CALENDAR_DAY.matcher(clause);
        while (day.find()) {
            if ((day.group(1) == null || Integer.parseInt(day.group(1)) == date.getYear())
                    && Integer.parseInt(day.group(2)) == date.getMonthValue()
                    && Integer.parseInt(day.group(3)) == date.getDayOfMonth()) return true;
        }
        return false;
    }

    private static boolean bookingChange(String answer, int count, Draft.Item item, String date,
                                         String time, String latest, Integer duration) {
        for (String clause : CLAUSES.split(answer)) {
            if (QUESTION.matcher(clause).find()) continue;
            String key = TextNormalizer.key(clause);
            String name = TextNormalizer.key(item.text());
            boolean refers = count == 1 && key.startsWith("그예약");
            if (!refers && !key.startsWith(name)) continue;
            String changes = key.substring(refers ? 3 : name.length());
            if (!changes.matches("(?:의|은|는|에)?(?:예약|시간|일시|날짜|시각|을|를|만|은|는)*[0-9].*")) continue;
            if (time != null && !time.equals(item.time()) && !clause.contains(time)) continue;
            if (latest != null && !latest.equals(item.latestTime()) && !clause.contains(latest)) continue;
            if (date != null && !date.equals(item.date()) && !dateMentioned(date, clause)) continue;
            if (duration != null && !duration.equals(item.durationMinutes()) && !mentionsNumber(key, duration + "분")) continue;
            return true;
        }
        return false;
    }

    /** 한 절의 목적어와 종결된 철회 동작을 묶는다. 모델의 일부 인용이 부정이나 질문을 가릴 수 없다. */
    private static String withdrawal(String answer, String quote, String target, DraftField field, Draft previous) {
        String[] parts = CLAUSES.split(answer);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (QUESTION.matcher(part).find() || !TextNormalizer.containsKey(part, quote)
                    && !TextNormalizer.containsKey(quote, part)) continue;
            var command = WITHDRAWAL.matcher(TextNormalizer.key(part));
            if (!command.matches() || keptAfterWithdrawal(parts, i, target)) continue;
            String object = command.group(1);
            if (target == null) {
                if (field == DraftField.MUST_VISIT && object.matches("필수방문(?:지|목록)?[을를은는]?(?:모두|전부|전체)")) return part;
                if (endpoint(field) && endpointDirectionMatches(field, object)
                        && object.matches("(?:도착|출발|귀국|출국|입국|복귀)(?:편|시간|시각)?[을를은는]?")) return part;
                if (field.isList()) continue;
                if (previous == null && field == DraftField.DESTINATION && part.endsWith("말고")) return part;
                if (previous == null || previous.value(field) == null) continue;
                String prior = Pattern.quote(TextNormalizer.key(previous.value(field)));
                if (object.matches(prior + "[을를은는만]?")) return part;
                continue;
            }
            String name = TextNormalizer.key(target);
            if (field == DraftField.BOOKED) {
                if (object.matches(Pattern.quote(name) + "(?:의)?예약[을를은는만]?")) return part;
                continue;
            }
            String subject = ExplicitWishScope.removalSubject(object, name);
            if (subject != null && (Draft.WISH_FIELDS.contains(field)
                    ? VISIT_OBJECT.matcher(subject).matches() : subject.matches("[을를은는만]?"))) return TextNormalizer.cap(part, MAX_RAW);
            if (previous != null && Draft.WISH_FIELDS.contains(field) && object.endsWith("모두")) {
                var group = object.substring(0, object.length() - 2).replaceFirst("[을를]$", "");
                var names = List.of(group.split("와|과"));
                if (names.size() > 1 && names.contains(name) && previous.items(field).stream()
                        .anyMatch(item -> name.equals(TextNormalizer.key(item.text())))) return part;
            }
        }
        return null;
    }

    // 모델이 첫 절만 인용해도 바로 뒤의 번복을 확인한다. 다른 목적어의 유지는 철회에 영향을 주지 않는다.
    private static boolean keptAfterWithdrawal(String[] parts, int index, String target) {
        for (int i = index + 1; i < parts.length; i++) {
            String next = TextNormalizer.key(parts[i]);
            if (next.isEmpty() || next.equals("아니") || next.equals("아니요")) continue;
            if (target != null && next.startsWith(TextNormalizer.key(target))) {
                next = next.substring(TextNormalizer.key(target).length()).replaceFirst("^(?:방문)?[은는을를에]?", "");
            }
            return KEEP.matcher(next).find();
        }
        return false;
    }

    private static boolean endpoint(DraftField field) {
        return switch (field) {
            case ARRIVAL_TIME, ARRIVAL_HUB, ARRIVAL_NOTE, DEPARTURE_TIME, DEPARTURE_HUB, DEPARTURE_NOTE -> true;
            default -> false;
        };
    }

    private static boolean endpointDirectionMatches(DraftField field, String part) {
        return field.name().startsWith("ARRIVAL_") ? part.matches(".*(?:도착|입국).*")
                : part.matches(".*(?:출발|출국|귀국|복귀).*");
    }

    private static void recoverExplicitClauses(String answer, List<DraftEvent> events, LongSupplier seq) {
        long count = events.stream().filter(e -> e.field() == DraftField.PRIORITIES).count();
        for (String clause : ExplicitWishScope.explicitClauses(answer)) {
            if (count >= MAX_ITEMS_PER_ANSWER) break;
            String value = normalizeValue(DraftField.PRIORITIES, clause);
            if (!clause.equals(value)) continue;
            if (events.stream().anyMatch(e -> e.op() == EventOp.ADD && e.source() == FieldSource.USER
                    && Draft.WISH_FIELDS.contains(e.field()) && TextNormalizer.containsKey(e.raw(), clause))) continue;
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
