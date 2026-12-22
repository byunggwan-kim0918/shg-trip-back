package com.shg.trip.shgtrip.domain.place.entity;

import com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.Provision;
import com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.SessionWindow;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 공식 안내에서 개별 제공 항목과 그 항목에 적용되는 공지를 구분한다. */
final class OfficialProvision {
    private OfficialProvision() {}

    private static final Pattern STOPPED = Pattern.compile(
            "(?:출입|입장)\\s*금지|폐쇄|문을?\\s*닫|휴강|취소|마감|품절|매진|중단|중지|종료|폐지|휴업|휴무|휴관|휴장|쉽니다|쉬는|휴식기|폐관|운영\\s*정지|미운영|불가|(?:제공|운영|진행)\\s*(?:안|하지|없)|과거|예전|休止|中止|終了|closed|discontinued|suspended|休館|休業",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RESTRICTED = Pattern.compile(
            "예정|단체(?:만|\\s*전용|\\s*한정)|(?:[가-힣]{1,40}\\s+)?(?:자격증|증명서)\\s*(?:소지|필수)|(?:동반\\s*)?가족만|개인(?:만|\\s*전용)|회원|연령|(?<![가-힣])[가-힣]+생\\s*(?:이상|이하|만)|[0-9]+\\s*세|성인만|어린이만|한정|에만|한함|필수|예약|신청|전용|만\\s*참여|(?:봄|여름|가을|겨울)철|[0-9]+월|限定|only", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROGRAM = Pattern.compile(
            "(?:\\s+(?:만들기|체험|교실|프로그램|수업|워크숍))++(?:\\s*\\([0-9]+\\s*분(?:[,，]\\s*매일\\s*진행)?\\))?");
    private static final Pattern ACTIVE = Pattern.compile(
            "(?:매일|상시|평일과\\s*주말\\s*모두)\\s*(?:현장\\s*)?(?:참여\\s*가능|운영|진행|제공)(?:합니다)?[.]?");
    private static final Pattern UNIVERSAL = Pattern.compile(
            "(?:^|[\\s:：])(?:모든|전체|모두|전면|전\\s+|全|all\\b)|전면|일괄", Pattern.CASE_INSENSITIVE);
    private static final Pattern FACILITY = Pattern.compile(
            "(?:시설|전관|전시장|기관|사업장|매장|박물관|공방|전시관|당사|당관|건물|센터)(?:은|는|이|가)?\\s*");
    private static final Pattern OTHER = Pattern.compile(
            "(?:(?:다른|기타|타)\\s+\\S+|(?<![가-힣\\w])[가-힣\\w]+(?:반|코스|과정|종목)만|별관|본관|부대시설|식당|전시실|일부)(?:의|에서|만|은|는)?(?=\\s|$)");
    private static final Pattern SUBJECT_LABEL = Pattern.compile(
            "(?:체험|수업|워크숍|교실|강좌|공예|프로그램|코스|반|메뉴|요리|(?<=[\\p{L}])[은는만])(?:만|이|가|은|는|을|를)?(?:\\s|$)");
    private static final Pattern ITEM_END = Pattern.compile("^[\\p{L}]{2,}(?:\\s+[\\p{L}]+){0,3}\\s+(?:종료|폐지|중단)$");
    private static final Pattern SUBJECT = Pattern.compile(
            "^[\\p{L}\\p{N}]+(?:\\s+[\\p{L}\\p{N}]+){0,5}$");
    private static final Pattern BACKGROUND = Pattern.compile("^.*(?:으로|로|인해|때문에|동안|기간(?:에는)?|달리|하나|지만)\\s+");
    private static final Pattern MODIFIERS = Pattern.compile(
            "(?:접수\\s*조건|문의|후|현재|당분간|금일|오늘|임시|일시|무기한|운영|판매|제공|진행|프로그램|체험|활동|시설|정비|공사|접수|점검|사전|준비|예약|단체|개인|참여|참가|이용|성인|아동|고객|신청|우천|시|기간|수업|정원|강좌|교육|관람|실습|한시적|휴관|휴무|전체|전면)(?:을|를|은|는|이|가|만)?\\s*");
    private static final Pattern ACTIVITIES = Pattern.compile("[\\n;；|。]+|[.]\\s+");
    private static final Pattern SEPARATORS = Pattern.compile("[,，]|\\s+(?:및|그리고)\\s+");
    private static final Pattern OPERATING = Pattern.compile("(?:정상\\s*)?(?:운영|진행|개방|제공|재개)");
    private static final Pattern JOINER = Pattern.compile("(?<![\\p{L}\\d])(?:및|와|과|하고|그리고)(?![\\p{L}\\d])|[·、，,/]");
    private static final Pattern MENUS = Pattern.compile("[\\n,;/；|·、，]+");
    private static final Pattern RELEASED = Pattern.compile(
            "(?:중단|중지|휴업|휴관|휴무|휴강)\\s*(?:조치|공지)?\\s*(?:해제|철회|취소)");
    private static final Pattern WAIVER = Pattern.compile(
            "(?:사전\\s*)?(?:예약|신청)(?:은|이)?\\s*(?:없이|불필요|필요\\s*없|하지\\s*않아도)");
    private static final Pattern REOPEN = Pattern.compile(
            "(?:(?:\\d{4}년\\s*)?\\d{1,2}월\\s*\\d{1,2}일(?:부터)?\\s*)?(?:정상\\s*)?(?:운영|수업|체험|접수)\\s*재개");

    private static String clock(String side) {
        return "(?<![\\d:])(?:(?<" + side + "Period>오전|오후)\\s*)?(?<" + side + "Hour>\\d{1,2})"
                + "(?::(?<" + side + "Minute>\\d{2})(?!\\d)|시(?!간)(?:\\s*(?<" + side + "Part>\\d{1,2})분)?)";
    }

    private static final String HALF_DAY = "(?<half>오전|오후)\\s*(?:반|(?:전\\s*)?회차)";
    private static final String DATE = "\\d{4}(?:-\\d{2}-\\d{2}|년\\s*\\d{1,2}월\\s*\\d{1,2}일)";
    // 날짜·요일·시각은 같은 연결 문법을 쓴다. 목록과 달리 범위의 오른쪽은 새 선택지가 아니다.
    private static final String RANGE = "\\s*(?:[~～∼–—−-]|부터)\\s*";
    private static final String DATE_NOTE = "(?:\\s*\\([월화수목금토일](?:요일)?\\))?";
    private static final String END_DATE = "(?<finishDate>" + DATE + ")" + DATE_NOTE + "\\s*";
    private static final Pattern SESSION = Pattern.compile("(?:" + clock("begin")
            + "(?:" + RANGE + "(?:" + END_DATE + ")?" + clock("finish") + "(?:\\s*까지)?)?|"
            + HALF_DAY + ")(?:\\s*회차)?(?:에)?(?<timeOnly>만)?");
    private static final String WEEK = "월화수목금토일";
    private static final String DAY_LETTER = "[" + WEEK + "]";
    private static final String WEEK_LIST = "(?<listed>(?:" + DAY_LETTER + "\\s*[·、，,/]\\s*)*+" + DAY_LETTER + ")요일";
    private static final String WEEK_RANGE = "(?<firstDay>" + DAY_LETTER + ")(?:요일)?" + RANGE
            + "(?<lastDay>" + DAY_LETTER + ")(?:요일|(?=까지|\\s|$))(?:\\s*까지)?";
    private static final Pattern WEEKDAY = Pattern.compile("(?:매주\\s*)?(?<weekday>" + WEEK_RANGE + "|"
            + WEEK_LIST + ")(?:에)?(?<dayOnly>만)?");
    private static final List<String> NUMBERS = List.of("", "한", "두", "세", "네", "다섯", "여섯", "일곱", "여덟", "아홉", "열");
    private static final Pattern HEADCOUNT = Pattern.compile(
            "(?:(최소|최대|정원|수용\\s*인원)\\s*)?(\\d{1,5}|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열)\\s*(?:명|인)\\s*"
                    + "(이상|이하|초과|미만|만|1\\s*조)?");
    private static final Pattern SUBGROUP = Pattern.compile("^(?:[가-힣]+(?:반|강좌|코스)|본관|별관|식당)(?:만|은|는|에서|의)");
    private static final Pattern QUALIFIER = Pattern.compile(
            "^(?:체험|프로그램)?(?:은|는|이|가|만|와|과|하고)?(?:현재|일시|임시|무기한|당분간|운영|진행|제공|접수|시설|설비|공사|점검|$)");
    private static final Pattern SEPARATOR = Pattern.compile("[\\s:：()]+");

    private static final Pattern LOCAL_DATE = Pattern.compile("(\\d{4})년\\s*(\\d{1,2})월\\s*(\\d{1,2})일");
    private static final Pattern DATE_WINDOW = Pattern.compile(
            "(?<date>" + DATE + ")" + DATE_NOTE + "(?:" + RANGE + "(?<last>" + DATE
                    + ")" + DATE_NOTE + "(?:\\s*까지)?|(?<bound>부터|까지)?)?(?:에)?(?<dateOnly>만)?");
    private static final Pattern DAY = Pattern.compile(DATE_WINDOW + "|" + WEEKDAY);
    private static final Pattern TEMPORAL = Pattern.compile(DAY + "|" + SESSION);
    private static final Pattern LIST_END = Pattern.compile("(?:" + TEMPORAL + ")$");
    private static final Pattern YEAR = Pattern.compile("^(\\d{4})년\\s+");

    private enum Scope { ALL, TARGET, OTHER, AMBIGUOUS, UNSPECIFIED }

    private record Attendance(int min, int max, int team) {
        boolean admits(Integer size) {
            return size != null && size > 0 && size >= min && size <= max && size % team == 0;
        }

        static Attendance parse(String text) {
            var count = HEADCOUNT.matcher(text);
            int min = 1, max = Integer.MAX_VALUE, team = 1;
            boolean found = false;
            while (count.find()) {
                String value = count.group(2);
                int n = NUMBERS.contains(value) ? NUMBERS.indexOf(value) : Integer.parseInt(value);
                String bound = count.group(3) != null ? count.group(3) : count.group(1);
                if (bound == null) continue;
                found = true;
                switch (bound.replaceAll("\\s", "")) {
                    case "최소", "이상" -> min = Math.max(min, n);
                    case "1조" -> {
                        if (n == 0 || team != 1 && team != n) max = 0;
                        else team = n;
                    }
                    case "최대", "정원", "수용인원", "만", "이하" -> max = Math.min(max, n);
                    case "초과" -> min = Math.max(min, n + 1);
                    case "미만" -> max = Math.min(max, n - 1);
                }
            }
            return found ? new Attendance(min, max, team) : null;
        }
    }

    private record Period(LocalDate from, LocalDate until) {
        boolean applies(LocalDate date) {
            return !date.isBefore(from) && !date.isAfter(until);
        }

        static Period parse(Matcher match, boolean ongoing, boolean until) {
            LocalDate first = date(match.group("date"));
            String last = match.group("last");
            if (last != null) {
                var end = date(last);
                if (end.isBefore(first)) throw new DateTimeException("역순 기간");
                return new Period(first, end);
            }
            if ("까지".equals(match.group("bound")) || until) return new Period(LocalDate.MIN, first);
            return new Period(first, ongoing || "부터".equals(match.group("bound")) ? LocalDate.MAX : first);
        }

        private static LocalDate date(String token) {
            var local = LOCAL_DATE.matcher(token);
            if (!local.matches()) return LocalDate.parse(token);
            return LocalDate.of(Integer.parseInt(local.group(1)), Integer.parseInt(local.group(2)),
                    Integer.parseInt(local.group(3)));
        }
    }

    /** 취소된 회차는 시작만 검사한다. 연속 휴관만 방문 도중에 걸쳐도 막는다. */
    private record Session(int first, int until, boolean interval) {
        boolean intersects(int start, Integer end) {
            return start < until && (start >= first || interval && end != null && end > first);
        }

        static Session parse(Matcher token) {
            String half = token.group("half");
            if (half != null) return "오전".equals(half) ? new Session(0, 720, true) : new Session(720, 1440, true);
            int first = minute(token, "begin", false);
            boolean interval = token.group("finishHour") != null;
            int until = interval ? minute(token, "finish", true) : first + 1;
            if (first < 0 || until <= first) return null;
            return new Session(first, until, interval);
        }

        private static int minute(Matcher m, String side, boolean inheritPeriod) {
            String meridiem = m.group(side + "Period");
            int hour = Integer.parseInt(m.group(side + "Hour"));
            String part = m.group(side + "Minute");
            if (part == null) part = m.group(side + "Part");
            int minute = part == null ? 0 : Integer.parseInt(part);
            if (minute > 59) return -1;
            // "오후 1시~3시"처럼 하나의 구간에서 생략된 오후만 보충한다.
            if (meridiem == null && inheritPeriod && hour >= 1 && hour < 12
                    && "오후".equals(m.group("beginPeriod"))) meridiem = "오후";
            if (meridiem != null) {
                if (hour < 1 || hour > 12) return -1;
                hour = hour % 12 + ("오후".equals(meridiem) ? 12 : 0);
            }
            if (hour == 24 && minute == 0 && side.equals("finish")) return 1440;
            return hour < 24 ? hour * 60 + minute : -1;
        }
    }

    /** 한 날짜 묶음에 직접 붙은 회차만 해당 날짜의 선택지가 된다. */
    private record Occurrence(Scope subject, Period within, Set<Period> dates, Set<Integer> weekdays,
                              Set<Session> sessions, boolean invalid, boolean pointsOnly) {
        Occurrence(Scope subject, Period within, Set<Period> dates, Set<Integer> weekdays,
                   Set<Session> sessions, boolean invalid) {
            this(subject, within, dates, weekdays, sessions, invalid,
                    sessions.size() > 1 && sessions.stream().noneMatch(Session::interval));
        }

        boolean onDate(LocalDate date) {
            return date != null && dates.stream().anyMatch(p -> p.applies(date));
        }

        boolean onWeekday(LocalDate date) {
            return date != null && weekdays.contains(date.getDayOfWeek().getValue());
        }

        boolean matches(Integer start, Integer end) {
            if (start == null) return false;
            if (pointsOnly) return sessions.contains(new Session(start, start + 1, false));
            for (Session session : sessions) if (session.intersects(start, end)) return true;
            return false;
        }
    }

    /** 한 서술어에 묶인 대안은 합집합이다. 서로 다른 공지는 각각 검사한다. */
    private record Schedule(List<Occurrence> choices, boolean datesOnly, boolean weekdaysOnly, boolean sessionsOnly) {
        boolean appliesOn(Occurrence choice, LocalDate date) {
            return date == null || (choice.within() == null || choice.within().applies(date))
                    && (datesOnly || choice.dates().isEmpty() || choice.onDate(date))
                    && (weekdaysOnly || choice.weekdays().isEmpty() || choice.onWeekday(date));
        }

        private enum Match { OUTSIDE, EXCLUDED, INVALID, MATCHED }

        Match check(LocalDate date, Integer start, Integer end) {
            Match result = Match.OUTSIDE;
            for (Occurrence choice : choices) {
                if (!appliesOn(choice, date)) continue;
                if (choice.invalid()) return Match.INVALID;
                boolean inside = choice.matches(start, end);
                if (!inside && !sessionsOnly && start != null && !choice.sessions().isEmpty()) continue;
                if ((datesOnly && !choice.onDate(date)) || (weekdaysOnly && !choice.onWeekday(date))
                        || (sessionsOnly && !inside)) {
                    if (result == Match.OUTSIDE) result = Match.EXCLUDED;
                } else {
                    result = Match.MATCHED;
                }
            }
            return result;
        }

        boolean limited() {
            return datesOnly || weekdaysOnly || sessionsOnly || choices.stream().anyMatch(Occurrence::invalid);
        }

        Period singlePeriod() {
            if (choices.size() != 1) return null;
            var only = choices.getFirst();
            return !only.invalid() && only.within() == null && only.dates().size() == 1 && only.sessions().isEmpty() && only.weekdays().isEmpty()
                    ? only.dates().iterator().next() : null;
        }
    }

    private record Notice(Scope scope, Schedule schedule, boolean closed, boolean facilityClosure,
                          boolean reopening, boolean needsProof, Attendance attendance) {
        boolean ends(Notice suspension, LocalDate date) {
            if (!reopening || date == null || scope != Scope.TARGET || scope != suspension.scope()) return false;
            var resumed = schedule.singlePeriod();
            var stopped = suspension.schedule.singlePeriod();
            return resumed != null && resumed.applies(date) && stopped != null
                    && stopped.until().equals(LocalDate.MAX) && resumed.from().isAfter(stopped.from());
        }
    }

    /** 한 대상·날짜의 국소 조건만 모은다. 공통 기간은 선택지가 완성될 때 결합한다. */
    private static final class Group {
        final Set<Period> dates = new LinkedHashSet<>();
        final Set<Integer> days = new LinkedHashSet<>();
        final Set<Session> sessions = new LinkedHashSet<>();
        boolean invalidDate;
        boolean invalidTime;

        Period period() {
            return !invalidDate && dates.size() == 1 ? dates.iterator().next() : null;
        }

        boolean timed() {
            return !sessions.isEmpty() || invalidTime;
        }

        void weekdays(Matcher token) {
            if (token.group("firstDay") == null) {
                for (char c : token.group("listed").toCharArray()) {
                    int index = WEEK.indexOf(c);
                    if (index >= 0) days.add(index + 1);
                }
                return;
            }
            int first = WEEK.indexOf(token.group("firstDay"));
            int last = WEEK.indexOf(token.group("lastDay"));
            int distance = Math.floorMod(last - first, 7);
            for (int i = 0; i <= distance; i++) days.add((first + i) % 7 + 1);
        }

        void date(Matcher token, boolean ongoing, boolean until) {
            try {
                dates.add(Period.parse(token, ongoing, until));
            } catch (DateTimeException badDate) {
                invalidDate = true;
            }
        }
    }

    /** 한 서술어 안에서만 공통 조건을 상속한다. 다음 명시적 날짜나 대상은 앞 조건을 덮어쓰지 않는다. */
    private static final class Alternatives {
        private final Set<Occurrence> choices = new LinkedHashSet<>();
        private Group group = new Group();
        private Scope subject = Scope.UNSPECIFIED;
        private Period sharedPeriod;
        private Set<Integer> sharedDays = Set.of();
        private final Matcher connector = JOINER.matcher("");

        boolean readPrefix(String prefix, String key) {
            if (prefix.isEmpty()) return false;
            connector.reset(prefix);
            boolean listed = connector.find();
            if (listed && connector.start() == 0 && connector.end() == prefix.length()) return true;
            String name = listed ? connector.replaceAll(" ").strip() : prefix;
            if (!name.isEmpty()) {
                Scope next = scope(name, name, key, true);
                // 명시적 대상과 함께 열거된 미확인 명칭은 운영 가능 시각의 증거가 아니다.
                if (next == Scope.UNSPECIFIED && SUBJECT.matcher(name).matches()
                        && !MODIFIERS.matcher(name).matches() && !RESTRICTED.matcher(name).find()) {
                    next = Scope.AMBIGUOUS;
                }
                subject(next);
            }
            return listed;
        }

        private void subject(Scope next) {
            if (next == Scope.UNSPECIFIED) return;
            if (group.timed()) {
                finish();
            } else if (subject == Scope.UNSPECIFIED && choices.isEmpty()) {
                if (group.period() != null) sharedPeriod = group.period();
                sharedDays = Set.copyOf(group.days);
            }
            subject = next;
        }

        void calendar(Matcher token, boolean ongoing, boolean until, boolean listed) {
            if (group.timed()) finish();
            Period previous = group.period();
            boolean date = token.group("date") != null;
            // '기간 + 요일별/날짜별 회차'는 교집합이고 '날짜 및 날짜'는 합집합이다.
            if (previous != null && !previous.from().equals(previous.until()) && (!date || !listed)) {
                sharedPeriod = previous;
                group.dates.clear();
            }
            if (date) {
                if (token.group("last") != null || sharedPeriod != null && sharedPeriod.from().equals(sharedPeriod.until())) {
                    sharedPeriod = null;
                }
                group.date(token, ongoing, until);
            } else {
                group.weekdays(token);
            }
        }

        void time(Matcher token) {
            try {
                String end = token.group("finishDate");
                if (end != null) {
                    Period start = group.period();
                    LocalDate last = Period.date(end);
                    if (start == null || !start.from().equals(start.until()) || last.isBefore(start.from())) {
                        group.invalidDate = true;
                        return;
                    }
                    if (last.isAfter(start.from())) {
                        int firstMinute = Session.minute(token, "begin", false);
                        span(start.from(), last, firstMinute, Session.minute(token, "finish", false));
                        return;
                    }
                }
                var session = Session.parse(token);
                if (session == null) group.invalidTime = true;
                else group.sessions.add(session);
            } catch (DateTimeException invalid) {
                group.invalidDate = true;
            }
        }

        // 여러 날에 걸친 반열린 구간은 기간 길이와 관계없이 최대 세 조각이다.
        private void span(LocalDate first, LocalDate last, int start, int end) {
            if (start < 0 || end < 0) {
                group.dates.add(new Period(first, last));
                group.invalidTime = true;
                return;
            }
            group.sessions.add(new Session(start, 1440, true));
            if (first.plusDays(1).isBefore(last)) {
                slice(new Period(first.plusDays(1), last.minusDays(1)), 1440);
            }
            if (end > 0) slice(new Period(last, last), end);
        }

        private void slice(Period period, int end) {
            add(Set.of(period), Set.of(new Session(0, end, true)), false);
        }

        private void add(Set<Period> dates, Set<Session> sessions, boolean invalid) {
            // 대상이 명확히 다른 선택지만 합집합에서 제외한다. 주어가 없는 제한은 그대로 검사한다.
            if (subject == Scope.OTHER) return;
            Set<Integer> days = group.days.isEmpty() ? sharedDays : Set.copyOf(group.days);
            choices.add(new Occurrence(subject, sharedPeriod, Set.copyOf(dates), days, Set.copyOf(sessions), invalid));
        }

        Schedule build(String text, boolean datesOnly, boolean daysOnly, boolean timesOnly) {
            if (choices.isEmpty() && group.dates.isEmpty() && sharedPeriod == null && !group.invalidDate) {
                var year = YEAR.matcher(text);
                if (year.find()) {
                    int y = Integer.parseInt(year.group(1));
                    group.dates.add(new Period(LocalDate.of(y, 1, 1), LocalDate.of(y, 12, 31)));
                }
            }
            finish();
            if (timesOnly && choices.stream().anyMatch(c -> c.subject() == Scope.TARGET)) {
                choices.removeIf(c -> c.subject() == Scope.AMBIGUOUS);
            }
            return new Schedule(List.copyOf(choices), datesOnly, daysOnly, timesOnly);
        }

        private void finish() {
            add(group.invalidDate ? Set.of() : group.dates, group.sessions, group.invalidDate || group.invalidTime);
            group = new Group();
        }
    }

    private record ParsedSchedule(String remaining, Schedule schedule) {
        static ParsedSchedule parse(String text, String key, boolean activity, boolean reopening) {
            boolean operating = activity && OPERATING.matcher(text).find() && !STOPPED.matcher(text).find();
            boolean ongoing = reopening || text.contains("무기한")
                    || ((text.contains("중단") || text.contains("중지")) && !(activity && SESSION.matcher(text).find()));
            boolean until = text.toLowerCase(java.util.Locale.ROOT).contains("until");
            boolean datesOnly = false, daysOnly = false, timesOnly = false;
            var alternatives = new Alternatives();
            var token = (activity ? TEMPORAL : DAY).matcher(text);
            var rest = new StringBuilder(text.length());
            int previous = 0;
            while (token.find()) {
                boolean listed = false;
                if (activity && token.start() > previous) {
                    listed = alternatives.readPrefix(text.substring(previous, token.start()).strip(), key);
                }
                rest.append(text, previous, token.start()).append(' ');
                previous = token.end();
                if (token.group("date") != null || token.group("weekday") != null) {
                    alternatives.calendar(token, ongoing, until, listed);
                    datesOnly |= operating && token.group("dateOnly") != null;
                    daysOnly |= operating && token.group("dayOnly") != null;
                } else {
                    alternatives.time(token);
                    timesOnly |= operating && token.group("timeOnly") != null;
                }
            }
            var schedule = alternatives.build(text, datesOnly, daysOnly, timesOnly);
            String remaining = rest.append(text, previous, text.length()).toString();
            if (activity) remaining = JOINER.matcher(remaining).replaceAll(" ");
            return new ParsedSchedule(remaining.strip(), schedule);
        }
    }

    private record Evidence(boolean offered, List<Notice> notices) {
        Provision at(LocalDate date, Integer partySize, Integer start, Integer end) {
            boolean conditional = false;
            for (Notice notice : notices) {
                if (notice.scope() == Scope.OTHER) continue;
                var match = notice.schedule().check(date, start, notice.facilityClosure() ? end : null);
                if (match == Schedule.Match.OUTSIDE) continue;
                if (match == Schedule.Match.INVALID && !notice.closed()) {
                    conditional = true;
                    continue;
                }
                if (notice.closed() && notice.scope() == Scope.TARGET && notice.schedule().singlePeriod() != null
                        && notices.stream().anyMatch(n -> n.ends(notice, date))) continue;
                if (match == Schedule.Match.EXCLUDED) return offered ? Provision.CONFLICT : Provision.UNAVAILABLE;
                if (notice.closed()) return offered ? Provision.CONFLICT : Provision.UNAVAILABLE;
                if (notice.needsProof() || notice.attendance() != null && !notice.attendance().admits(partySize)) {
                    conditional = true;
                }
            }
            if (conditional) return Provision.CONDITIONAL;
            return offered ? Provision.AVAILABLE : Provision.UNKNOWN;
        }
    }

    static Provision evaluate(String guide, String target, boolean activity, LocalDate visitDate) {
        return evaluate(guide, target, activity, visitDate, null);
    }

    static Provision evaluate(String guide, String target, boolean activity, LocalDate date, Integer partySize) {
        return evaluate(guide, target, activity, date, partySize, null);
    }

    static Provision evaluate(String guide, String target, boolean activity, LocalDate date, Integer partySize,
                              Integer start) {
        return evaluate(guide, target, activity, date, partySize, start, null);
    }

    static Provision evaluate(String guide, String target, boolean activity, LocalDate date, Integer partySize,
                              Integer start, Integer end) {
        String key = PlaceNames.exactKey(target);
        if (key.isEmpty() || guide == null || guide.isBlank()) return Provision.UNKNOWN;
        return extract(guide, key, activity).at(date, partySize, start, end);
    }

    /** 같은 판정을 각 변경 경계에 한 번씩 적용해 연속된 시작 구간만 배치에 넘긴다. */
    static List<SessionWindow> sessionWindows(String guide, String target, LocalDate date, Integer partySize) {
        String key = PlaceNames.exactKey(target);
        if (guide == null || guide.isBlank() || key.isEmpty() || date == null) return List.of();
        var evidence = extract(guide, key, true);
        var boundaries = new TreeSet<Integer>();
        var closures = new TreeSet<Integer>();
        for (var notice : evidence.notices()) {
            if (notice.scope() == Scope.OTHER) continue;
            var schedule = notice.schedule();
            for (var choice : schedule.choices()) {
                if (!schedule.appliesOn(choice, date)) continue;
                for (var session : choice.sessions()) {
                    boundaries.add(session.first());
                    boundaries.add(session.until());
                    if (notice.facilityClosure() && session.interval()) closures.add(session.first());
                }
            }
        }
        if (boundaries.isEmpty()) return List.of();
        boundaries.add(1440);
        int start = 0;
        var allowed = new ArrayList<SessionWindow>();
        for (int next : boundaries) {
            if (next > start && evidence.at(date, partySize, start, null) == Provision.AVAILABLE) {
                int first = !allowed.isEmpty() && allowed.getLast().last() + 1 == start
                        ? allowed.removeLast().first() : start;
                allowed.add(new SessionWindow(first, next - 1, closures.higher(start)));
            }
            start = next;
        }
        return List.copyOf(allowed);
    }

    /** 쉼표와 '및'은 목록에도 쓰인다. 독립 서술어가 끝난 지점에서만 공지를 나눈다. */
    private static List<String> entries(String guide, boolean activity) {
        if (!activity) return List.of(MENUS.split(guide));
        var entries = new ArrayList<String>();
        var listEnd = LIST_END.matcher("");
        // 동일한 절은 같은 제한이다. 회차의 순서와 다른 절의 경계는 유지한다.
        var lines = ACTIVITIES.split(guide);
        Iterable<String> distinct = lines.length < 2 ? List.of(lines) : new LinkedHashSet<>(List.of(lines));
        for (String line : distinct) {
            // 축약 요일 목록 안의 쉼표는 공지 사이의 구분 기호가 아니다.
            if (line.indexOf(',') >= 0 || line.indexOf('，') >= 0) {
                line = WEEKDAY.matcher(line).replaceAll(m -> m.group().replace(',', '·').replace('，', '·'));
            }
            var separator = SEPARATORS.matcher(line);
            int from = 0, previous = 0, depth = 0;
            String lastTemporal = null;
            while (separator.find()) {
                for (int i = previous; i < separator.start(); i++) {
                    if (line.charAt(i) == '(') depth++;
                    if (line.charAt(i) == ')' && depth > 0) depth--;
                }
                String fragment = line.substring(previous, separator.start()).strip();
                previous = separator.end();
                if (depth > 0 || fragment.equals(lastTemporal)) continue;
                if (listEnd.reset(fragment).find()) {
                    lastTemporal = fragment;
                    continue;
                }
                if (separator.group().length() == 1 || STOPPED.matcher(fragment).find()
                        || OPERATING.matcher(fragment).find() || RESTRICTED.matcher(fragment).find()
                        || HEADCOUNT.matcher(fragment).find()) {
                    entries.add(line.substring(from, separator.start()));
                    from = previous;
                }
            }
            entries.add(line.substring(from));
        }
        return entries;
    }

    private static Evidence extract(String guide, String key, boolean activity) {
        boolean found = false;
        var notices = new ArrayList<Notice>();
        for (String line : entries(guide, activity)) {
            String entry = WAIVER.matcher(line.strip()).replaceAll(" ");
            entry = RELEASED.matcher(entry).replaceAll(" ").strip();
            if (entry.isEmpty()) continue;
            // 공지에서 날짜·회차·제한을 떼고 남은 이름을 제공 근거로 승격하지 않는다.
            found |= offered(entry, PlaceNames.exactKey(entry), key, activity);
            boolean reopening = REOPEN.matcher(entry).find();
            var parsed = ParsedSchedule.parse(entry, key, activity, reopening);
            var schedule = parsed.schedule();
            entry = parsed.remaining();
            if (reopening) entry = REOPEN.matcher(entry).replaceAll(" ").strip();
            Attendance attendance = activity ? Attendance.parse(entry) : null;
            if (attendance != null) {
                entry = HEADCOUNT.matcher(entry).replaceAll(" ").strip();
                if (attendance.team() > 1) entry = entry.replaceFirst("^(?:접수\\s*조건은\\s*)?필수", "");
            }
            var stop = STOPPED.matcher(entry);
            var limit = RESTRICTED.matcher(entry);
            boolean closed = stop.find();
            boolean needsProof = limit.find();
            boolean exclusive = schedule.limited();
            if (!closed && !reopening && !exclusive && !needsProof && attendance == null) continue;
            int at = closed ? stop.start() : needsProof ? limit.start() : entry.length();
            String prefix = entry.substring(0, at).strip();
            Scope scope = scope(entry, prefix, key, activity);
            if (closed && stop.find()) {
                // 여러 중단 사유 중 한 날짜만 만료된 경우를 별도 해제 근거로 쓰지 않는다.
                schedule = new Schedule(List.of(new Occurrence(scope, null, Set.of(), Set.of(), Set.of(), true)), false, false, false);
            }
            boolean facilityClosure = closed && (FACILITY.matcher(prefix).find()
                    || entry.contains("휴관") || entry.contains("휴장") || entry.contains("폐관"));
            notices.add(new Notice(scope, schedule, closed, facilityClosure, reopening && !closed, needsProof, attendance));
        }
        return new Evidence(found, List.copyOf(notices));
    }

    private static Scope scope(String entry, String prefix, String key, boolean activity) {
        boolean target = mentions(entry, key);
        if (!target && OTHER.matcher(prefix).find()) return Scope.OTHER;
        if (UNIVERSAL.matcher(entry).find()) return Scope.ALL;
        if (target) return Scope.TARGET;
        String subject = BACKGROUND.matcher(prefix).replaceFirst("");
        if (FACILITY.matcher(subject).find()) return Scope.ALL;
        // 명시된 다른 종목만 제외한다. 주어가 없는 제한은 앞뒤 제공 문구의 순서와 관계없이 유효하다.
        String name = MODIFIERS.matcher(subject).replaceAll(" ").strip();
        if (!name.isEmpty() && SUBJECT.matcher(name).matches() && (!activity || SUBJECT_LABEL.matcher(subject).find()
                || ITEM_END.matcher(BACKGROUND.matcher(entry).replaceFirst("")).matches())
                && !RESTRICTED.matcher(prefix).find()) {
            return Scope.OTHER;
        }
        return Scope.UNSPECIFIED;
    }

    // 공지의 사유가 항목 앞에 올 수 있다. 다른 종목의 일부인 문자열은 대상이 아니다.
    private static boolean mentions(String entry, String key) {
        var words = SEPARATOR.split(entry);
        for (int i = 0; i < words.length; i++) {
            StringBuilder subject = new StringBuilder();
            for (int j = i; j < words.length; j++) {
                subject.append(PlaceNames.exactKey(words[j]));
                String value = subject.toString();
                if (value.length() < key.length() && key.startsWith(value)) continue;
                if (!value.startsWith(key)) break;
                String suffix = value.substring(key.length());
                if (!QUALIFIER.matcher(suffix).find() && !STOPPED.matcher(suffix).lookingAt()
                        && !RESTRICTED.matcher(suffix).lookingAt()) break;
                if (j + 1 == words.length || !SUBGROUP.matcher(words[j + 1]).find()) return true;
                break;
            }
        }
        return false;
    }

    private static boolean offered(String entry, String normalized, String key, boolean activity) {
        if (key.equals(normalized) || !activity && PlaceAttributes.menuLabel(key, normalized)) return true;
        if (!activity || !normalized.startsWith(key)) return false;
        var label = PROGRAM.matcher(entry);
        if (label.find() && label.end() == entry.length()
                && key.equals(PlaceNames.exactKey(entry.substring(0, label.start())))) return true;
        var parts = entry.split("[:：]", 2);
        return parts.length == 2 && key.equals(PlaceNames.exactKey(parts[0]))
                && ACTIVE.matcher(parts[1].strip()).matches();
    }
}
