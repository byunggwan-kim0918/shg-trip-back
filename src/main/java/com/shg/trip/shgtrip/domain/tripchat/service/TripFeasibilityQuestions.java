package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.PlaceRestriction;
import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.planning.service.TripFeasibility;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Item;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.OpenQuestion;
import com.shg.trip.shgtrip.domain.tripchat.model.PlaceMatch;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 답한 그 턴에 되물을 지킬 수 없는 요청. 확인 화면이나 생성에서야 막히면 여행자는 대화를 다시 해야 한다. 판정 기준은
 * 생성과 같은 {@link TripFeasibility}를 쓴다. 같은 내용은 한 번만 묻는다. 넣을 수 없는 바람은 바꾸거나 빼거나 그대로
 * 둘 수 있고, 그대로 두면 생성이 동의 없이 뺀 것으로 보지 않는다({@link #acknowledged}).
 */
final class TripFeasibilityQuestions {

    static final String PREFIX = "CRITICAL:feasibility:";
    private static final String KEEP = "그대로 둘게";
    private static final String KEEP_NOTE = "그대로 두면 일정에는 넣지 못하고, 넣지 못했다고 알려 드릴게요.";
    /** 바람 하나에 대해 묻는 되묻기 종류. 해당 바람을 그대로 두겠다고 직접 선택한 경우에만 동의가 된다. */
    private static final List<String> WISH_KINDS = List.of("missing", "closed");
    private static final int MAX_ACKNOWLEDGED = 10;

    private TripFeasibilityQuestions() {}

    /**
     * @param matches     이번 상태로 맞춘 장소. 이번 턴에 다시 맞추지 않았으면 null이고 장소 판정을 하지 않는다
     * @param suggestions 데이터에서 찾지 못한 꼭 갈 곳마다 비슷한 관광지
     * @param country     여행지 나라. 모르면 null
     * @param city        해 뜨고 지는 시각을 볼 여행 도시. 모르면 null이고 시각 판정을 하지 않는다
     * @param areaOf      여행자가 말한 지역 이름을 여행지로. 찾지 못하면 비어 있다
     * @param gateway     여행 도시가 들고 나는 공항 좌표. 모르면 null이고 머무는 시간 판정을 하지 않는다
     */
    static OpenQuestion next(Draft draft, Map<String, PlaceMatch> matches, Map<String, String> suggestions,
                             Set<String> asked, String country, Destination city,
                             Function<String, Optional<Destination>> areaOf, double[] gateway) {
        OpenQuestion q = foodConflict(draft, asked);
        if (q == null) q = areaOverload(draft, asked, areaOf);
        if (q == null && matches != null) q = missingPlace(draft, matches, suggestions, asked);
        if (q == null && matches != null) q = closedWholeTrip(draft, matches, asked);
        if (q == null && city != null) q = noTimeOfDay(draft, asked, city);
        if (q == null && city != null) q = shortStay(draft, asked, city, gateway);
        if (q == null) q = drivingAbroad(draft, asked, country);
        return q;
    }

    static Set<String> accept(Draft draft, OpenQuestion question, String answer) {
        if (!KEEP.equals(answer) || question.askKey() == null || !question.askKey().startsWith(PREFIX)
                || !question.examples().contains(KEEP)) return Set.of();
        Set<String> accepted = new LinkedHashSet<>();
        String areaPrefix = areaConsentPrefix(draft);
        if (question.askKey().startsWith(areaPrefix)) {
            for (String name : question.askKey().substring(areaPrefix.length()).split(",")) {
                accepted.add(areaPrefix + name);
            }
        }
        for (Item item : wishes(draft)) {
            if (consentKeys(draft, item).contains(question.askKey())) {
                accepted.add(question.askKey() + "|" + TextNormalizer.key(item.text()));
            }
        }
        return accepted;
    }

    static List<String> acknowledged(Draft draft, Set<String> acceptedKeys) {
        if (acceptedKeys.isEmpty()) return List.of();
        String areaPrefix = areaConsentPrefix(draft);
        var areas = TripRequestMapper.visitAreas(draft).stream()
                .filter(name -> acceptedKeys.contains(areaPrefix + TextNormalizer.key(name)))
                .map(name -> TextNormalizer.cap(name, TripRequestMapper.MAX_ACCEPTED_TEXT));
        var items = wishes(draft).stream().filter(item -> consentKeys(draft, item).stream()
                        .anyMatch(key -> acceptedKeys.contains(key + "|" + TextNormalizer.key(item.text()))))
                .map(item -> TextNormalizer.cap(item.text(), TripRequestMapper.MAX_ACCEPTED_TEXT));
        return java.util.stream.Stream.concat(items, areas).distinct().limit(MAX_ACKNOWLEDGED).toList();
    }

    private static Set<String> consentKeys(Draft draft, Item item) {
        String name = TextNormalizer.key(item.text());
        Set<String> keys = new LinkedHashSet<>();
        for (String kind : WISH_KINDS) keys.add(PREFIX + kind + ":" + name);
        keys.add(stayKey(draft));
        if (sunrise(item.text())) keys.add(timeKey(draft, "sunrise"));
        if ("evening".equals(GeneratorSupport.experienceTiming(item.text()))) keys.add(timeKey(draft, "evening"));
        return keys;
    }

    private static List<Item> wishes(Draft draft) {
        List<Item> out = new ArrayList<>(TripRequestMapper.userItems(draft, DraftField.MUST_VISIT));
        out.addAll(TripRequestMapper.userItems(draft, DraftField.PRIORITIES));
        return out;
    }

    /** 먹고 싶다고 한 음식이 피하겠다고 한 음식에 걸린다. 어느 쪽을 따를지는 여행자만 정할 수 있다. */
    private static OpenQuestion foodConflict(Draft draft, Set<String> asked) {
        List<PlaceRestriction> avoid = avoided(draft);
        if (avoid.isEmpty()) return null;
        List<Item> wants = new ArrayList<>(TripRequestMapper.userItems(draft, DraftField.FOOD_LIKES));
        wants.addAll(TripRequestMapper.userItems(draft, DraftField.PRIORITIES));
        for (Item want : wants) {
            if (TripFeasibility.dishConflict(want.text(), avoid) == null) continue;
            String key = PREFIX + "food:" + TextNormalizer.key(want.text());
            if (asked.contains(key)) continue;
            return QuestionBank.followUp(Slot.EXTRAS, key, "먹고 싶은 것과 피하고 싶은 음식이 겹쳐요.",
                    "'" + want.text() + "'은(는) 어떻게 할까요?", "피하고 싶은 음식에 걸려 그대로는 넣을 수 없어요.",
                    "예: 그건 빼줘", List.of("그건 빼줘", "그 음식은 먹어도 괜찮아"));
        }
        return null;
    }

    private static List<PlaceRestriction> avoided(Draft draft) {
        List<PlaceRestriction> avoid = new ArrayList<>();
        for (Item item : TripRequestMapper.userItems(draft, DraftField.FOOD_AVOID)) {
            avoid.addAll(GeneratorSupport.restrictionsOf(item.text()));
        }
        return avoid;
    }

    /** 꼭 가고 싶은 곳이 장소 데이터에 아직 없다. 비슷한 곳이 있으면 함께 권한다. */
    private static OpenQuestion missingPlace(Draft draft, Map<String, PlaceMatch> matches,
                                             Map<String, String> suggestions, Set<String> asked) {
        for (Item item : TripRequestMapper.userItems(draft, DraftField.MUST_VISIT)) {
            String k = PlaceMatcher.key(DraftField.MUST_VISIT, item.text());
            if (matches.containsKey(k) || !PlaceMatcher.searchable(item.text())) continue;
            String key = PREFIX + "missing:" + TextNormalizer.key(item.text());
            if (asked.contains(key)) continue;
            String other = suggestions == null ? null : suggestions.get(k);
            // 다른 도시에 있는 곳은 데이터에 없는 것이 아니다. 여행지와 맞는지는 대화 해석이 되묻는다.
            if (PlaceMatcher.ELSEWHERE.equals(other)) continue;
            String lead = "'" + item.text() + "'은(는) 아직 업데이트가 되지 않았어요.";
            return other == null
                    ? QuestionBank.followUp(Slot.ANCHORS, key, lead, "다른 곳으로 갈까요?",
                            "가고 싶은 다른 곳을 알려주거나 빼고 갈 수 있어요. " + KEEP_NOTE, "예: 빼고 갈게",
                            List.of("빼고 갈게", KEEP))
                    : QuestionBank.followUp(Slot.ANCHORS, key, lead,
                            "'" + other + "'은(는) 어때요? 혹은 다른 곳으로 갈까요?",
                            "비슷한 곳으로 바꾸거나 빼고 갈 수 있어요. " + KEEP_NOTE, "예: " + other + "로 할게",
                            List.of(other + "로 할게", "빼고 갈게", KEEP));
        }
        return null;
    }

    /** 꼭 가고 싶은 곳이 여행하는 모든 날 쉰다. 날짜를 옮기거나 빼야 한다. */
    private static OpenQuestion closedWholeTrip(Draft draft, Map<String, PlaceMatch> matches, Set<String> asked) {
        TripRequestMapper.DateRange range = TripRequestMapper.dates(draft);
        if (range.start() == null || range.end() == null) return null;
        for (Item item : TripRequestMapper.userItems(draft, DraftField.MUST_VISIT)) {
            PlaceMatch m = matches.get(PlaceMatcher.key(DraftField.MUST_VISIT, item.text()));
            if (m == null || !TripFeasibility.closedEveryDay(m.name(), m.openingHours(), m.closedDays(), range.start(),
                    range.end(), m.closures())) continue;
            String key = PREFIX + "closed:" + TextNormalizer.key(item.text());
            if (asked.contains(key)) continue;
            return QuestionBank.followUp(Slot.ANCHORS, key, "'" + m.name() + "'은(는) 여행하는 날 모두 쉬는 날이에요.",
                    "날짜를 바꿀까요, 빼고 갈까요?", "쉬는 날에는 들어갈 수 없어요. " + KEEP_NOTE, "예: 빼고 갈게",
                    List.of("날짜를 바꿀게", "빼고 갈게", KEEP));
        }
        return null;
    }

    /**
     * 해 진 뒤나 해 뜨기 전에 하는 바람인데 여행 날짜·도착·출발로는 그 시각이 남는 날이 없다. 같은 시간대의 바람은 한 번에
     * 묻고, 권하는 시각은 판정을 실제로 푸는 값만 낸다. 바람마다 따로 물으면 고친 뒤에도 같은 질문을 다시 받는다.
     */
    private static OpenQuestion noTimeOfDay(Draft draft, Set<String> asked, Destination city) {
        TripRequestMapper.DateRange range = TripRequestMapper.dates(draft);
        if (range.start() == null || range.end() == null) return null;
        LocalTime arrival = TripRequestMapper.clock(draft, DraftField.ARRIVAL_TIME);
        LocalTime departure = TripRequestMapper.clock(draft, DraftField.DEPARTURE_TIME);
        List<String> sunrise = wishes(draft).stream().map(Item::text).filter(TripFeasibilityQuestions::sunrise).toList();
        if (!sunrise.isEmpty() && !asked.contains(timeKey(draft, "sunrise"))
                && TripFeasibility.noSunriseDay(range.start(), range.end(), city.lat(), city.lng(), city.country(),
                arrival)) {
            LocalTime by = TripFeasibility.sunriseArrival(range.start(), city.lat(), city.lng(), city.country());
            String arrive = clock(by) + "까지 도착해";
            return QuestionBank.followUp(Slot.DATES, timeKey(draft, "sunrise"),
                    quoted(sunrise) + "은(는) 해 뜨기 전에 닿아야 해서 당일 여행으로는 시간이 맞지 않아요.",
                    "일찍 도착하나요, 하루 더 묵을까요?", KEEP_NOTE, "예: " + arrive,
                    List.of(arrive, "하루 더 묵을게", dropOption(sunrise), KEEP));
        }
        List<String> evening = wishes(draft).stream().map(Item::text)
                .filter(t -> "evening".equals(GeneratorSupport.experienceTiming(t))).toList();
        if (!evening.isEmpty() && !asked.contains(timeKey(draft, "evening"))
                && TripFeasibility.noEveningDay(range.start(), range.end(), city.lat(), city.lng(), city.country(),
                arrival, departure)) {
            LocalTime later = TripFeasibility.eveningDeparture(range.start(), range.end(), city.lat(), city.lng(),
                    city.country(), arrival);
            List<String> options = new ArrayList<>(List.of("하루 더 늘릴게"));
            if (later != null) options.add("출발을 " + clock(later) + " 이후로 늦출게");
            options.add(dropOption(evening));
            options.add(KEEP);
            return QuestionBank.followUp(Slot.DATES, timeKey(draft, "evening"),
                    quoted(evening) + "은(는) 해 진 뒤에 하는 건데 여행하는 날 저녁 시간이 남지 않아요.",
                    later != null ? "하루 더 머물거나 출발을 늦출까요?" : "하루 더 머물까요, 그대로 둘까요?",
                    KEEP_NOTE, "예: 하루 더 늘릴게", options);
        }
        return null;
    }

    /** 날짜·도착·출발이 같은 동안 그 시간대 바람은 한 번만 묻는다. 바꾸면 바뀐 조건으로 다시 판정한다. */
    private static String timeKey(Draft draft, String kind) {
        return PREFIX + kind + ":" + TextNormalizer.key(String.join("|", String.valueOf(TripRequestMapper.dates(draft)),
                String.valueOf(TripRequestMapper.clock(draft, DraftField.ARRIVAL_TIME)),
                String.valueOf(TripRequestMapper.clock(draft, DraftField.DEPARTURE_TIME))));
    }

    /** 되묻기에 바람이 여럿 걸리면 "빼고 갈게"만으로는 무엇을 뺄지 알 수 없어 다시 묻게 된다. */
    private static String dropOption(List<String> all) {
        List<String> texts = all.stream().distinct().toList();
        if (texts.size() == 1) return texts.get(0) + "은(는) 빼고 갈게";
        return texts.size() == 2 ? "둘 다 빼고 갈게" : "모두 빼고 갈게";
    }

    private static String quoted(List<String> texts) {
        return texts.stream().distinct().limit(2).map(t -> "'" + t + "'").reduce((a, b) -> a + "·" + b).orElse("");
    }

    private static String clock(LocalTime t) {
        int hour = t.getHour();
        String h = (hour < 6 ? "새벽 " : hour < 12 ? "오전 " : hour < 18 ? "오후 " : hour < 21 ? "저녁 " : "밤 ")
                + (hour % 12 == 0 ? 12 : hour % 12) + "시";
        return t.getMinute() == 0 ? h : h + " " + t.getMinute() + "분";
    }

    /**
     * 도착·출발 공항과 여행지를 오가는 시간을 빼면 여행지에서 지낼 시간이 최소 체류·꼭 갈 곳을 보는 시간에 못 미친다.
     * 그대로 두면 꼭 갈 곳을 넣지 못해도 동의 없이 뺀 것으로 보지 않는다.
     */
    private static OpenQuestion shortStay(Draft draft, Set<String> asked, Destination city, double[] gateway) {
        if (gateway == null) return null;
        TripRequestMapper.DateRange range = TripRequestMapper.dates(draft);
        LocalTime arrival = TripRequestMapper.clock(draft, DraftField.ARRIVAL_TIME);
        LocalTime departure = TripRequestMapper.clock(draft, DraftField.DEPARTURE_TIME);
        if (range.start() == null || range.end() == null || arrival == null && departure == null) return null;
        String key = stayKey(draft);
        if (asked.contains(key)) return null;
        String transport = GeneratorSupport.transportPref(TripRequestMapper.userValue(draft, DraftField.TRANSPORT), false);
        int stay = TripFeasibility.stayMinutes(new double[]{city.lat(), city.lng()}, gateway, range.start(),
                range.end(), arrival, departure, city.country(), transport);
        int wishes = TripRequestMapper.userItems(draft, DraftField.MUST_VISIT).size();
        if (!TripFeasibility.tooShortStay(stay, wishes)) return null;
        return QuestionBank.followUp(Slot.DATES, key,
                "공항을 오가는 시간을 빼면 " + city.nameKo() + "에서 지낼 시간이 약 " + hours(stay) + "뿐이에요.",
                "날짜를 늘리거나 도착·출발 시각을 바꿀까요?",
                "도착한 날과 떠나는 날 대부분을 공항 이동에 써요. " + KEEP_NOTE, "예: 하루 더 늘릴게",
                List.of("하루 더 늘릴게", "출발을 늦출게", KEEP));
    }

    /** 여행지·날짜·도착·출발이 같은 동안 한 번만 묻는다. 바꾸면 바뀐 조건으로 다시 판정한다. */
    private static String stayKey(Draft draft) {
        return PREFIX + "stay:" + TextNormalizer.key(String.join("|",
                String.valueOf(draft.value(DraftField.DESTINATION)), String.valueOf(TripRequestMapper.dates(draft)),
                String.valueOf(TripRequestMapper.clock(draft, DraftField.ARRIVAL_TIME)),
                String.valueOf(TripRequestMapper.clock(draft, DraftField.DEPARTURE_TIME))));
    }

    private static String areaConsentPrefix(Draft draft) {
        return PREFIX + "areas:" + stayKey(draft) + "|" + TextNormalizer.key(draft.value(DraftField.STAYS))
                + "|" + TextNormalizer.key(draft.value(DraftField.TRANSPORT)) + "|"
                + String.join(",", TripRequestMapper.visitAreas(draft).stream().map(TextNormalizer::key).toList()) + "|";
    }

    private static String hours(int minutes) {
        return minutes < 60 ? minutes + "분" : minutes / 60 + "시간" + (minutes % 60 >= 30 ? " 반" : "");
    }

    private static boolean sunrise(String text) {
        return text != null && (text.contains("일출") || text.contains("해돋이"));
    }

    /**
     * 들를 지역이 기간에 비해 많다. 지역 수가 아니라 묵는 곳에서 오가는 시간과 지역마다 볼 시간으로 판정하고, 막지 않고
     * 빼거나 묵을 곳을 바꾸는 안을 낸다. 그대로 두면 생성이 넣지 못한 지역을 알린다.
     */
    private static OpenQuestion areaOverload(Draft draft, Set<String> asked,
                                             Function<String, Optional<Destination>> areaOf) {
        List<String> names = TripRequestMapper.visitAreas(draft);
        TripRequestMapper.DateRange range = TripRequestMapper.dates(draft);
        if (names.size() < 2 || range.start() == null || range.end() == null) return null;
        List<Destination> areas = names.stream().map(areaOf).flatMap(Optional::stream).distinct().toList();
        String staysValue = TripRequestMapper.userValue(draft, DraftField.STAYS);
        List<Destination> stays = staysValue == null ? List.of() : Arrays.stream(staysValue.split(","))
                .map(s -> s.split("\\|", 2)[0]).map(areaOf).flatMap(Optional::stream).distinct().toList();
        String transport = GeneratorSupport.transportPref(TripRequestMapper.userValue(draft, DraftField.TRANSPORT), false);
        Optional<TripFeasibility.AreaOverload> overload = TripFeasibility.areaOverload(areas, stays, range.start(),
                range.end(), TripRequestMapper.clock(draft, DraftField.ARRIVAL_TIME),
                TripRequestMapper.clock(draft, DraftField.DEPARTURE_TIME), transport);
        if (overload.isEmpty()) return null;
        Destination first = overload.get().unlikely().get(0);
        String key = areaConsentPrefix(draft) + String.join(",", overload.get().unlikely().stream()
                .map(d -> TextNormalizer.key(d.nameKo())).toList());
        if (asked.contains(key)) return null;
        boolean far = overload.get().far().contains(first);
        String why = far
                ? first.nameKo() + "은(는) 묵는 곳에서 편도 3시간이 넘어 당일로 다녀오기 어려워요."
                : "지역마다 3시간쯤 보고 오가려면 약 " + overload.get().needMinutes() / 60 + "시간이 필요한데, 일정에서 쓸 수 있는 "
                + "시간은 약 " + overload.get().haveMinutes() / 60 + "시간이에요.";
        String alternative = far ? first.nameKo() + "에서 1박 할게" : "하루 더 늘릴게";
        return QuestionBank.followUp(Slot.CITY, key, "들를 곳이 일정에 비해 많아요.", "어떻게 조정할까요?",
                why + " 그대로 두면 " + String.join(", ", overload.get().unlikely().stream().map(Destination::nameKo).toList())
                        + " 방문이 빠질 수 있어요.", "예: " + first.nameKo() + "는 빼줘",
                List.of(first.nameKo() + "는 빼줘", alternative, KEEP));
    }

    private static OpenQuestion drivingAbroad(Draft draft, Set<String> asked, String country) {
        if (!"car".equals(TripRequestMapper.userValue(draft, DraftField.TRANSPORT))) return null;
        if (!TripFeasibility.drivingNotAllowed(country)) return null;
        String key = PREFIX + "driving";
        if (asked.contains(key)) return null;
        return QuestionBank.followUp(Slot.TRANSPORT, key, "이 나라는 한국 운전면허로 운전할 수 없어요.",
                "택시나 대중교통으로 다닐까요?", "차를 직접 몰 수 없어 다른 이동 방법이 필요해요.",
                "예: 택시로 다닐게", List.of("택시로 다닐게", "대중교통으로 다닐게"));
    }
}
