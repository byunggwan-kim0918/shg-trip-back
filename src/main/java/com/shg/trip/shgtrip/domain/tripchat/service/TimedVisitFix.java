package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft.Item;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import com.shg.trip.shgtrip.domain.tripchat.model.PlaceMatch;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;

import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** 정확한 방문시각이 참고 문구로만 남은 경우, 기존 방문 조건 계약으로 복구한다. */
record TimedVisitFix(String place, String wish) {
    private static final Pattern CLOCK_IN_WISH = Pattern.compile(
            "(?<![0-9])(?:[01]?[0-9]|2[0-3])(?::[0-5][0-9]|\\s*시(?!간))");
    private static final Pattern DAY_IN_WISH = Pattern.compile(
            "첫\\s*날|마지막\\s*날|(?:둘|셋|넷|다섯|[0-9]+번?)째\\s*날|[0-9]+\\s*(?:일차|일째)|[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private static final Pattern WISH_CLAUSES = Pattern.compile("[.!?。！？;,\n]");
    private static final Pattern FLEXIBLE_TIME = Pattern.compile("쯤|무렵|언제든|아무\\s*때|자유롭게");

    private static final Pattern CONFIRMED = Pattern.compile("(?:확정|고정)(?:했|해\\s*주|합니다|할게|이에요|입니다|\\s*$)");
    private static final Pattern FIXED_VISIT = Pattern.compile("산책|관람|방문|체험|식사|공연|아침|점심|저녁|조식|중식|석식");
    private static final Pattern NONCOMMITTAL = Pattern.compile("취소|제외|빼|말고|않|가능|후보|대안|대신|아니|미정|아직|하면|라면|어때|사이|중에|전후|정도");
    private static final Pattern RANGE = Pattern.compile(
            "(?<![0-9])([01]?[0-9]|2[0-3]):([0-5][0-9])\\s*(?:부터|[~–])\\s*([01]?[0-9]|2[0-3]):([0-5][0-9])(?![0-9])");
    private static final Pattern MONTH_DAY = Pattern.compile("(?<![0-9])([0-9]{1,2})월\\s*([0-9]{1,2})일");
    private static final Pattern YEAR = Pattern.compile("[0-9]{4}년|[0-9]{4}-");

    /** 모델이 한 턴에서 교통 변경만 읽더라도, 원본에 있는 장소의 명시적인 확정 방문 구간은 함께 보존한다. */
    static Interpretation preserveFixedVisit(SavedTripRevision saved, String text, Interpretation interpreted) {
        if (saved == null || !interpreted.isAnswer()) return interpreted;
        var updates = new ArrayList<>(interpreted.safeUpdates());
        for (String clause : WISH_CLAUSES.split(text)) {
            if (!CONFIRMED.matcher(clause.strip()).find()) continue;
            if (!FIXED_VISIT.matcher(clause).find() || NONCOMMITTAL.matcher(clause).find()
                    || FLEXIBLE_TIME.matcher(clause).find()) continue;
            var range = RANGE.matcher(clause);
            if (!range.find()) continue;
            int start = Integer.parseInt(range.group(1)) * 60 + Integer.parseInt(range.group(2));
            int end = Integer.parseInt(range.group(3)) * 60 + Integer.parseInt(range.group(4));
            if (end <= start || end - start > 720 || range.find()) continue;
            var names = saved.visits().stream().map(SavedTripRevision.Visit::name)
                    .filter(n -> n != null && !n.isBlank() && clause.contains(n)).distinct().toList();
            if (names.size() != 1) continue;
            String name = names.getFirst();
            var days = saved.visits().stream().map(SavedTripRevision.Visit::date).distinct().toList();
            var md = MONTH_DAY.matcher(clause);
            var dates = days.stream().filter(d -> clause.contains(d.toString())).toList();
            if (dates.isEmpty() && !YEAR.matcher(clause).find() && md.find()) {
                int month = Integer.parseInt(md.group(1)), day = Integer.parseInt(md.group(2));
                if (md.find()) continue;
                dates = days.stream().filter(d -> d.getMonthValue() == month && d.getDayOfMonth() == day).toList();
            }
            if (dates.size() != 1) continue;
            String date = dates.getFirst().toString();
            String time = LocalTime.of(start / 60, start % 60).toString();
            String duration = Integer.toString(end - start);
            if (updates.stream().anyMatch(u -> "BOOKED".equals(u.field()) && "add".equals(u.op())
                    && name.equals(u.value()) && date.equals(u.date()) && time.equals(u.time())
                    && duration.equals(u.durationMinutes()))) continue;
            // 해석 결과와 원문이 서로 다른 장소를 가리키면 임의로 같은 예약으로 묶지 않는다.
            if (updates.stream().anyMatch(u -> "BOOKED".equals(u.field()) && !name.equals(u.value())
                    && clause.equals(u.raw()))) continue;
            updates.add(new Interpretation.Update("BOOKED", "add", name, "known", "user", clause.strip(),
                    date, time, "", duration));
        }
        return updates.size() == interpreted.safeUpdates().size() ? interpreted
                : new Interpretation(updates, interpreted.slotOutcome(), interpreted.followUp(), interpreted.kind(),
                        interpreted.reply());
    }

    /** 장소와 날짜·시각이 원문에 있는데 취향으로만 해석됐으면, 일정 확정 전에 방문 조건을 확인한다. */
    static TimedVisitFix pending(Draft draft, Map<String, PlaceMatch> matches) {
        List<Item> appointments = TripRequestMapper.userItems(draft, DraftField.BOOKED);
        var wishes = new ArrayList<>(TripRequestMapper.userItems(draft, DraftField.PRIORITIES));
        wishes.addAll(TripRequestMapper.userItems(draft, DraftField.NOTES));
        var dates = TripRequestMapper.dates(draft);
        int days = dates.start() == null || dates.end() == null ? 0
                : (int) ChronoUnit.DAYS.between(dates.start(), dates.end()) + 1;
        for (Item wish : wishes) {
            String raw = Objects.toString(wish.raw(), wish.text());
            if (!CLOCK_IN_WISH.matcher(raw).find()) continue;
            for (Item place : TripRequestMapper.userItems(draft, DraftField.MUST_VISIT)) {
                String name = place.text();
                if (!PlaceNames.mentions(wish.text(), name)) continue;
                boolean timed = WISH_CLAUSES.splitAsStream(raw).anyMatch(clause -> PlaceNames.mentions(clause, name)
                        && DAY_IN_WISH.matcher(clause).find() && CLOCK_IN_WISH.matcher(clause).find()
                        && !FLEXIBLE_TIME.matcher(clause).find());
                if (!timed) continue;
                // 동일 장소의 확정 일차·시각·체류 조건이 메모와 일치할 때만 질문을 생략한다.
                if (ExplicitWishScope.sameFixedVisit(place.requiredVisit(), raw, dates.start(), days)) continue;
                PlaceMatch target = matches.get(PlaceMatcher.key(DraftField.MUST_VISIT, name));
                if (appointments.stream().anyMatch(a -> {
                    if (a.date() == null || a.time() == null) return false;
                    PlaceMatch booked = matches.get(PlaceMatcher.key(DraftField.BOOKED, a.text()));
                    return PlaceNames.mentions(a.text(), name) || target != null && booked != null
                            && Objects.equals(target.placeId(), booked.placeId());
                })) continue;
                return new TimedVisitFix(name, wish.text());
            }
        }
        return null;
    }

    TripRequestMapper.Blocker question() {
        return new TripRequestMapper.Blocker("visit_time", Slot.ANCHORS, place + " 방문 시간을 확인해 주세요.",
                "‘" + wish + "’의 시각이 방문 조건에 빠져 있어요. 일정표의 장소명과 현지 날짜·시각을 입력해 주세요. 체류시간은 생략할 수 있어요.",
                "장소명 | YYYY-MM-DD | HH:mm | 체류시간(분)", List.of());
    }

    static boolean needsClearerAnswer(Interpretation it, String answer) {
        if (!it.isAnswer() || FLEXIBLE_TIME.matcher(answer).find()) return false;
        boolean removedWithoutReplacement = it.safeUpdates().stream().anyMatch(u ->
                "MUST_VISIT".equals(u.field()) && "remove".equalsIgnoreCase(u.op()))
                && it.safeUpdates().stream().noneMatch(u ->
                "MUST_VISIT".equals(u.field()) && "add".equalsIgnoreCase(u.op()));
        if (removedWithoutReplacement) return false;
        return it.safeUpdates().stream().noneMatch(u -> "BOOKED".equals(u.field())
                && "add".equalsIgnoreCase(u.op()) && UpdateSanitizer.isoDate(u.date()) != null
                && UpdateSanitizer.normalizeTime(u.time()) != null);
    }

    Interpretation structuredAnswer(String text) {
        String[] fields = text.split("\\|", -1);
        if (fields.length < 3 || fields.length > 4) return null;
        String name = fields[0].strip();
        String date = UpdateSanitizer.isoDate(fields[1].strip());
        String time = UpdateSanitizer.normalizeTime(fields[2].strip());
        String duration = fields.length == 4 ? fields[3].strip() : "";
        if (name.isEmpty() || name.length() > TripRequestMapper.MAX_DESTINATION || date == null || time == null
                || !duration.isEmpty() && (!duration.matches("[0-9]{1,3}") || Integer.parseInt(duration) < 1
                || Integer.parseInt(duration) > 720)) return null;
        var updates = new ArrayList<Interpretation.Update>();
        if (!name.equals(place)) {
            updates.add(new Interpretation.Update("MUST_VISIT", "remove", place, "known", "user", text, "", ""));
            updates.add(new Interpretation.Update("MUST_VISIT", "add", name, "known", "user", name, "", ""));
        }
        updates.add(new Interpretation.Update("BOOKED", "add", name, "known", "user", text,
                date, time, "", duration));
        return new Interpretation(updates, "answered", null, "answer", null);
    }
}
