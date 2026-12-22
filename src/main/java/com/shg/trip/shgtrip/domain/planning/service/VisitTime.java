package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TripConditions.VisitScope.TimeState;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/** 한 방문에 귀속된 현지 시각을 시작과 종료의 닫힌 구간으로 바꾼다. */
record VisitTime(Integer minute, String qualifier, Integer earliest, Integer latest,
                 Integer earliestEnd, Integer latestEnd, Set<Integer> choices, TimeState state) {
    static final Pattern CLOCK = Pattern.compile(
            "(?i)(?<![0-9])(?:(오전|오후|午前|午後)\\s*)?([0-9]{1,2})"
                    + "(?:\\s*[:：]\\s*([0-9]{2})(?![0-9])|\\s*[시時](?!간|間|\\s*\\d{3,}\\s*[분分])(?:\\s*(?:([0-9]{1,2})\\s*[분分]|(반|半)))?)"
                    + "(?:\\s*(am|pm)\\b)?");
    private static final Pattern UNREAD = Pattern.compile(
            "\\d\\s*[:：]\\s*\\d|(?:\\d|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열)\\s*[시時](?!간|間)|정오|자정");
    private static final Pattern CLOSING = Pattern.compile("(?i)(?:마감|마지막\\s*입장|\\bby)(?:은|는)?\\s*[:：]?\\s*$");
    private static final Pattern LEAVE = Pattern.compile("(?i)(?:\\b(?:leave|exit|finish)\\b(?:\\s+[^,.;!?]{1,80}?)?(?:\\s+(?:by|at))?|退場|退館)\\s*$");

    static boolean hasTime(String text) {
        return CLOCK.matcher(text).find() || UNREAD.matcher(text).find() || NOON.matcher(text).find()
                || SPOKEN.matcher(text).find();
    }

    private static VisitTime rejected(TimeState state) {
        return new VisitTime(null, "", null, null, null, null, Set.of(), state);
    }

    boolean invalid() {
        return state != TimeState.RESOLVED && state != TimeState.UNSPECIFIED;
    }

    private static final Pattern LAST_ADMISSION = Pattern.compile("(?:입장|입실|접수)\\s*마감(?:은|는)?\\s*[:：]?\\s*$");
    private static final Pattern END_LABEL = Pattern.compile(
            "(?:퇴장|종료|마감|나오는)(?:\\s*(?:시각|시간|기한))?(?:은|는|이|가)?\\s*[:：]?\\s*$");
    private static final Pattern START_LABEL = Pattern.compile(
            "(?:입장|방문|도착|시작)(?:\\s*(?:시각|시간|기한))?(?:은|는|이|가)?\\s*[:：]?\\s*$");
    private static final Pattern PERIOD = Pattern.compile("(?:^|\\s)(오전|오후|아침)(?:에)?(?:\\s|$)");
    private static final Pattern RANGE_CONNECTOR = Pattern.compile("(?:에\\s*)?(?:이후|에서|부터|[~～–—-])");
    private static final Pattern CHOICE = Pattern.compile("또는|아니면|혹은");
    private static final Pattern DAY_PREFIX = Pattern.compile(
            "(?:(?:첫|둘째|셋째|넷째|다섯째|여섯째|일곱째|마지막)\\s*날|\\d{1,2}\\s*일\\s*차|\\d{4}-\\d{2}-\\d{2}"
                    + "|(?:\\d{4}년\\s*)?\\d{1,2}월\\s*\\d{1,2}일)(?:에|에는|은|는)?");
    private static final List<String> HOURS = List.of("열두", "한", "두", "세", "네", "다섯", "여섯", "일곱", "여덟", "아홉", "열", "열한");
    private static final List<String> KANJI = List.of("", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "十一", "十二");
    private static final Pattern SPOKEN = Pattern.compile(
            "(오전|오후|午前|午後)?\\s*(열\\s*[한두]|다섯|여섯|일곱|여덟|아홉|[한두세네열]|十[一二]?|[一二三四五六七八九])\\s*([시時])(?!간|間)");
    private static final Pattern NOON = Pattern.compile("(?i)정오|자정|\\bnoon\\b|\\bmidnight\\b");

    static String normalize(String raw) {
        String value = NOON.matcher(raw).replaceAll(m -> "자정".equals(m.group()) || "midnight".equalsIgnoreCase(m.group())
                ? "00:00" : "12:00");
        return SPOKEN.matcher(value).replaceAll(m -> {
            String word = m.group(2).replaceAll("\\s", "");
            int hour = HOURS.indexOf(word);
            if (hour < 0) hour = KANJI.indexOf(word);
            if (hour < 0 || m.group(1) == null && !CHOICE.matcher(value).find()) return m.group();
            return (m.group(1) == null ? " " : m.group(1)) + (hour == 0 ? 12 : hour) + m.group(3);
        });
    }

    /** 접속사 양쪽이 시각일 때에만 장소 선택과 분리한다. */
    static boolean hasClockChoice(String text) {
        return splitChoice(normalize(text)) != null;
    }

    private record ClockPair(String left, String right, boolean alternative) {}

    private static final Pattern JOIN = Pattern.compile(CHOICE.pattern() + "|그리고|[,，]|와|과");

    private static ClockPair splitChoice(String text) {
        var join = JOIN.matcher(text);
        while (join.find()) {
            String left = text.substring(0, join.start()).strip();
            String right = text.substring(join.end()).strip();
            var first = CLOCK.matcher(left);
            var second = CLOCK.matcher(right);
            if (!first.find() || !second.find()) continue;
            String trailing = left.substring(first.end()).strip();
            String leading = right.substring(0, second.start()).strip();
            boolean alternative = CHOICE.matcher(join.group()).matches();
            if (!trailing.matches("(?:에\\s*)?(?:입장|방문|시작|도착)?")) continue;
            if (leading.isEmpty() ? alternative : DAY_PREFIX.matcher(leading).matches()
                    && (alternative || DAY_PREFIX.matcher(left).find())) {
                return new ClockPair(left, right, alternative);
            }
        }
        return null;
    }

    record DayTimes(Map<Integer, Set<Integer>> starts, boolean alternative) {
        private static final DayTimes NONE = new DayTimes(Map.of(), false);
    }

    DayTimes bindings(String value, LocalDate start, int days) {
        if (choices.isEmpty()) return DayTimes.NONE;
        String rest = normalize(value);
        var sides = splitChoice(rest);
        if (sides == null) return DayTimes.NONE;
        Map<Integer, Set<Integer>> byDay = new LinkedHashMap<>();
        while (true) {
            var pair = splitChoice(rest);
            String part = pair == null ? rest : pair.left();
            var day = WantMatcher.wantedDays(part, start, days);
            var time = CLOCK.matcher(part);
            if (day.size() != 1 || !time.find() || clock(time) == null) return DayTimes.NONE;
            byDay.computeIfAbsent(day.iterator().next(), k -> new LinkedHashSet<>()).add(clock(time));
            if (pair == null) break;
            rest = pair.right();
        }
        return byDay.size() == 1 ? DayTimes.NONE : new DayTimes(byDay, sides.alternative());
    }

    // 여러 선택지는 모든 조각이 단일 시작 시각일 때만 허용한다. 혼합 범위는 확인 대상으로 남긴다.
    private static VisitTime alternatives(String value) {
        Set<Integer> choices = new LinkedHashSet<>();
        String rest = value;
        while (true) {
            var pair = splitChoice(rest);
            if (pair != null && !pair.alternative()) return rejected(TimeState.AMBIGUOUS);
            String part = pair == null ? rest : pair.left();
            var time = CLOCK.matcher(part);
            if (!time.find() || clock(time) == null || END_EVENT.matcher(part).find()
                    || END_LABEL.matcher(part.substring(0, time.start())).find()
                    || !clockBound(part.substring(time.end())).isEmpty()) return rejected(TimeState.AMBIGUOUS);
            choices.add(clock(time));
            if (time.find()) return rejected(TimeState.AMBIGUOUS);
            if (pair == null) break;
            rest = pair.right();
        }
        return new VisitTime(null, "", java.util.Collections.min(choices), java.util.Collections.max(choices),
                null, null, Set.copyOf(choices), TimeState.RESOLVED);
    }

    private static final Pattern END_EVENT = Pattern.compile("종료|마치|마쳐|끝내|퇴장|나와|나오|나가|퇴실|退場|退館|관람\\s*완료");
    private static final Pattern START_EVENT = Pattern.compile("입장(?!료|권)|도착|시작|방문|入場|入館");

    private static boolean lowerBound(String bound) {
        return "이후".equals(bound) || "부터".equals(bound);
    }

    private static boolean upperBound(String bound) {
        return "전".equals(bound) || "이전".equals(bound) || "까지".equals(bound);
    }

    private static final Pattern CLOCK_BOUND = Pattern.compile("^\\s*(?:에\\s*)?(이후|이전|부터|까지|전(?=에|까지|\\s|$))");

    private static String clockBound(String suffix) {
        var match = CLOCK_BOUND.matcher(suffix);
        return match.find() ? match.group(1) : "";
    }

    private static Integer clock(MatchResult time) {
        int hour = Integer.parseInt(time.group(2));
        String digits = time.group(3) != null ? time.group(3) : time.group(4);
        int minute = digits != null ? Integer.parseInt(digits) : time.group(5) != null ? 30 : 0;
        if (minute >= 60 || hour >= 24) return null;
        if (time.group(1) != null && time.group(6) != null) return null;
        String period = time.group(1) != null ? time.group(1) : time.group(6);
        if (period != null) {
            if (hour < 1 || hour > 12) return null;
            boolean pm = period.equals("오후") || period.equals("午後") || period.equalsIgnoreCase("PM");
            hour = hour % 12 + (pm ? 12 : 0);
        }
        return hour * 60 + minute;
    }

    static String replaceStart(String known, String replacement) {
        known = normalize(known);
        var start = parse(known, true).minute();
        if (start == null) return null;
        var matches = CLOCK.matcher(known);
        while (matches.find()) {
            if (start.equals(clock(matches))) {
                return known.substring(0, matches.start()) + replacement + known.substring(matches.end());
            }
        }
        return null;
    }

    private enum Role { START, END, NONE }

    private static Role label(String text) {
        if (LAST_ADMISSION.matcher(text).find()) return Role.START;
        if (END_LABEL.matcher(text).find() || LEAVE.matcher(text).find()) return Role.END;
        return START_LABEL.matcher(text).find() ? Role.START : Role.NONE;
    }

    private static Role predicate(String text) {
        var start = START_EVENT.matcher(text);
        var end = END_EVENT.matcher(text);
        if (!end.find()) return start.find() ? Role.START : Role.NONE;
        return start.find() && start.start() < end.start() ? Role.START : Role.END;
    }

    static VisitTime parse(String value, boolean timeOfVisit) {
        value = normalize(value);
        var clocks = CLOCK.matcher(value).results().limit(3).toList();
        if (UNREAD.matcher(CLOCK.matcher(value).replaceAll(" ")).find()) return rejected(TimeState.UNPARSED);
        if (clocks.size() > 2) return alternatives(value);
        if (clocks.isEmpty()) return period(value, timeOfVisit);
        var first = clocks.getFirst();
        Integer a = clock(first);
        if (a == null) return rejected(TimeState.UNPARSED);
        String prefix = value.substring(0, first.start());
        String tail = value.substring(first.end());
        String bound = clockBound(tail);
        Role before = label(prefix);
        if (CLOSING.matcher(prefix).find()) bound = "까지";
        if (prefix.stripTrailing().toLowerCase(java.util.Locale.ROOT).endsWith("before")) bound = "전";
        if (clocks.size() == 1) {
            Role event = before == Role.NONE ? predicate(tail) : before;
            return event == Role.END ? pair(null, "", a, bound) : pair(a, bound, null, "");
        }

        var last = clocks.getLast();
        Integer b = clock(last);
        if (b == null) return rejected(TimeState.UNPARSED);
        String between = value.substring(first.end(), last.start()).strip();
        String suffix = value.substring(last.end()).stripLeading();
        if (splitChoice(value) != null) {
            // 같은 날 병렬 시각에서만 첫 표기를 상속한다. 날짜나 명시적 표기가 바뀌면 전파하지 않는다.
            if (CHOICE.matcher(between).matches() && first.group(1) != null
                    && last.group(1) == null && last.group(6) == null && Integer.parseInt(last.group(2)) <= 12) {
                var inherited = CLOCK.matcher(first.group(1) + last.group());
                if (!inherited.matches() || (b = clock(inherited)) == null) return rejected(TimeState.UNPARSED);
            }
            // 종료 시각의 이산 선택은 시작 선택지로 대체할 수 없다.
            if (END_LABEL.matcher(prefix).find() || END_EVENT.matcher(suffix).find()) return rejected(TimeState.AMBIGUOUS);
            return new VisitTime(null, "", Math.min(a, b), Math.max(a, b), null, null, Set.copyOf(List.of(a, b)), TimeState.RESOLVED);
        }
        if (RANGE_CONNECTOR.matcher(between).matches() || between.isEmpty() && suffix.startsWith("사이")) {
            if (a > b) return rejected(TimeState.CONFLICT);
            if (suffix.contains("내내")) return pair(a, "", b, "");
            boolean finish = END_LABEL.matcher(prefix).find() || END_EVENT.matcher(suffix).find();
            boolean entry = START_LABEL.matcher(prefix).find() || START_EVENT.matcher(suffix).find();
            if (finish && !entry && (!between.startsWith("부터") || END_LABEL.matcher(prefix).find())) {
                return new VisitTime(null, bound, null, null, a, b, Set.of(), TimeState.RESOLVED);
            }
            boolean wholeVisit = finish || !entry && (between.startsWith("부터") || suffix.startsWith("사이") || suffix.startsWith("안"));
            return new VisitTime(null, bound, a, b, null, wholeVisit ? b : null, Set.of(), TimeState.RESOLVED);
        }

        // 시각 사이의 동작은 한 번만 쓴다. 바깥쪽 표제와 서술어가 중간 동작의 귀속을 결정한다.
        Role after = predicate(suffix);
        Role left = before;
        Role right = after;
        if (left == Role.NONE && (right != Role.NONE || label(between) == Role.NONE)) {
            left = predicate(between);
        }
        if (right == Role.NONE) right = label(between);
        String secondBound = CLOSING.matcher(between).find() ? "까지" : clockBound(suffix);
        if (left == Role.END && right == Role.START) return pair(b, secondBound, a, bound);
        if (left != Role.END && right == Role.END) return pair(a, bound, b, secondBound);
        return rejected(TimeState.AMBIGUOUS);
    }

    private static VisitTime pair(Integer start, String startBound, Integer end, String endBound) {
        if ("전".equals(startBound) && start != null) start--;
        if ("전".equals(endBound) && end != null) end--;
        if (start != null && start < 0 || end != null && end < 0) return rejected(TimeState.CONFLICT);
        Integer earliest = upperBound(startBound) ? null : start;
        Integer latest = lowerBound(startBound) ? null : start;
        Integer earliestEnd = upperBound(endBound) ? null : end;
        Integer latestEnd = lowerBound(endBound) ? null : end;
        if (earliest != null && latestEnd != null && earliest >= latestEnd) return rejected(TimeState.CONFLICT);
        return new VisitTime(start, start == null ? endBound : startBound, earliest, latest,
                earliestEnd, latestEnd, Set.of(), TimeState.RESOLVED);
    }

    private static VisitTime period(String value, boolean timeOfVisit) {
        String bound = "";
        Integer earliest = null;
        Integer latest = null;
        if (value.contains("午後")) bound = "오후";
        if (value.contains("午前")) bound = "오전";
        var period = PERIOD.matcher(value);
        if (period.find()) bound = period.group(1);
        if (timeOfVisit) {
            var scoped = ExplicitWishScope.periodTarget(value);
            if (scoped != null && scoped.period() != null) bound = scoped.period();
        }
        switch (bound) {
            case "오전", "아침" -> latest = ScheduleTuning.LOCAL_NOON - 1;
            case "오후" -> {
                earliest = ScheduleTuning.LOCAL_NOON;
                latest = 18 * 60 - 1;
            }
            case "점심" -> {
                earliest = InvariantChecker.earliestMeal(ScheduleTuning.LUNCH_START);
                latest = ScheduleTuning.LUNCH_END;
            }
            case "저녁" -> earliest = ScheduleTuning.DINNER_START;
        }
        return new VisitTime(null, bound, earliest, latest, null, null, Set.of(),
                bound.isEmpty() ? TimeState.UNSPECIFIED : TimeState.RESOLVED);
    }
}
