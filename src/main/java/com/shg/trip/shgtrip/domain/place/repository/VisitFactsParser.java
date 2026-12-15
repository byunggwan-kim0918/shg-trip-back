package com.shg.trip.shgtrip.domain.place.repository;

import java.time.format.DateTimeParseException;
import java.time.LocalDate;
import com.fasterxml.jackson.databind.JsonNode;
import com.shg.trip.shgtrip.domain.place.destination.KrwRates;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts.Status;
import com.shg.trip.shgtrip.domain.place.web.WebFacts;

import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 한 장소의 웹 사실 행들에서 필드마다 출처 수준이 가장 높은(같으면 최근) 값을 고른다.
 * 값의 모양은 수집기(place-pipeline)가 쓰는 place_fact_claims.value 형식이다.
 */
final class VisitFactsParser {

    static final String ENRICHED = "ENRICHED";

    /**
     * 출처 수준. 표에 없는 종류(MODEL 등)는 쓰지 않는다. ENRICHED는 출처 없이 보강 배치가 places에 적은 입장료다.
     */
    private static final Map<String, Integer> RANK = Map.of(
            "OFFICIAL", 6, "TOURISM", 5, "OPEN_DATA", 4, "REFERENCE", 3, "LISTING", 2, ENRICHED, 1);
    private static final int CONFIRMED_RANK = 4;
    private static final Set<String> PRIMARY_VISIT_SCOPES = Set.of("regular_visit", "viewing_area");
    private static final Map<String, DayOfWeek> DAYS = Map.of(
            "mon", DayOfWeek.MONDAY, "tue", DayOfWeek.TUESDAY, "wed", DayOfWeek.WEDNESDAY,
            "thu", DayOfWeek.THURSDAY, "fri", DayOfWeek.FRIDAY, "sat", DayOfWeek.SATURDAY, "sun", DayOfWeek.SUNDAY);
    // 한국 관광지 성인 입장료 최고 수준(테마파크 종일권)을 넉넉히 넘는 값은 연도·전화번호를 잘못 읽은 것이다.
    private static final int MAX_ADMISSION_WON = 300_000;
    // 한 사람 한 끼로 볼 수 있는 메뉴 가격. 이 밖은 단체 코스·재료비·연도를 잘못 읽은 값이다.
    private static final int MIN_MEAL_WON = 2_000;
    private static final int MAX_MEAL_WON = 150_000;
    private static final int MIN_MENU_ITEMS = 2;
    /** 소개 글이 음식 근거가 되는 출처. 목록·참고 사이트 소개는 그 지역·업종 이야기를 섞어 적는다. */
    private static final Set<String> DISH_DESCRIPTION_KINDS = Set.of("OFFICIAL", "TOURISM", "OPEN_DATA");
    /** 한 장소에서 음식 판정에 싣는 글 수. 메뉴 판독이 전단·안내문을 통째로 읽은 행은 이보다 길다. */
    private static final int MAX_DISH_TEXTS = 80;
    private static final Pattern AMOUNT = Pattern.compile("(\\d{1,3}(?:,\\d{3})+|\\d{3,6})");
    // 개장 직후를 마지막 입장으로 적은 값은 개장 시각을 잘못 읽은 것이다.
    private static final int MIN_ENTRY_AFTER_OPEN = 60;
    // 개장 시각을 모를 때 마지막 입장으로 믿는 가장 이른 시각.
    private static final int EARLIEST_PLAUSIBLE_LAST_ENTRY = 12 * 60;
    private static final Pattern EVENT_PAGE = Pattern.compile(
            "(?i)^https?://[^/]+/(?:[^/?#]+/)*(?:events?|news|announcements?)(?:[/?.#]|$)");

    record Claim(String field, JsonNode value, String kind, String ref, OffsetDateTime observedAt) {
        int rank() {
            return RANK.getOrDefault(kind, 0);
        }

        Status status() {
            boolean doubtful = value.path("stale").asBoolean(false) || value.path("partial").asBoolean(false)
                    || value.path("seasonal").asBoolean(false);
            return rank() >= CONFIRMED_RANK && !doubtful ? Status.CONFIRMED : Status.ESTIMATED;
        }
    }

    private VisitFactsParser() {
    }

    static VisitFacts parse(List<Claim> claims) {
        List<VisitFacts.Source> sources = new ArrayList<>();
        VisitFacts.HoursCorrection hours = regularHours(claims, sources);
        Set<String> disputedHours = disputedWeeklyHours(claims);
        List<VisitFacts.SeasonalHours> seasonalHours = seasonalHours(claims, sources);
        VisitFacts.Fee admission = null;
        Predicate<Claim> usableFee = c -> admissionWon(c) != null;
        Claim fee = best(claims, "admission_fee", usableFee);
        if (fee != null) {
            admission = new VisitFacts.Fee(admissionWon(fee), statusOf(claims, fee, usableFee));
            sources.add(source(fee));
        }

        Integer lastEntry = null;
        Status lastEntryStatus = null;
        Integer opensAt = earliestOpening(claims);
        Integer beforeClose = null;
        Predicate<Claim> usableEntry = c -> !eventPage(c) && !scoped(c)
                && (plausibleLastEntry(minuteOf(c.value()), opensAt) || beforeClose(c.value()) != null);
        Claim entry = best(claims, "last_entry", usableEntry);
        if (entry != null) {
            lastEntry = minuteOf(entry.value());
            Status status = statusOf(claims, entry, usableEntry);
            if (lastEntry != null) lastEntryStatus = status;
            else if (status == Status.CONFIRMED) beforeClose = beforeClose(entry.value());
            sources.add(source(entry));
        }

        List<VisitFacts.LastOrder> orders = lastOrders(claims, sources);
        Set<DayOfWeek> closed = null;
        Status closedStatus = null;
        boolean irregular = false;
        Predicate<Claim> usableDays = c -> c.value().has("days") || c.value().path("none").asBoolean();
        Claim days = best(claims, "closed_days", usableDays);
        if (days != null) {
            irregular = days.value().path("irregular").asBoolean(false);
            closed = closedDaysOf(days.value());
            closedStatus = closed == null ? null : statusOf(claims, days, usableDays);
            sources.add(source(days));
        }

        Integer meal = null;
        Claim menu = best(claims, "menu", c -> menuMedian(c.value()) != null);
        Claim range = best(claims, "price_range", c -> rangeMid(c.value()) != null);
        if (menu != null) {
            meal = menuMedian(menu.value());
            sources.add(source(menu));
        } else if (range != null) {
            meal = rangeMid(range.value());
            sources.add(source(range));
        }

        Boolean reservation = null;
        Predicate<Claim> usableBooking = c -> c.value().path("required").isBoolean() && placeScope(c.value())
                && !c.value().hasNonNull("from") && !c.value().hasNonNull("through");
        Claim booking = best(claims, "reservation", usableBooking);
        if (booking != null) {
            reservation = booking.value().path("required").asBoolean();
            sources.add(new VisitFacts.Source(booking.field(), booking.kind(), booking.ref(), booking.observedAt(),
                    statusOf(claims, booking, usableBooking)));
        }
        Boolean regularMeal = regularMeal(claims, sources);
        List<String> dishes = dishTexts(claims);
        List<VisitFacts.Closure> periods = new ArrayList<>();
        for (Claim claim : claims) {
            if (!"closure_period".equals(claim.field()) || !"OFFICIAL".equals(claim.kind())
                    || claim.status() != Status.CONFIRMED) continue;
            try {
                var from = LocalDate.parse(claim.value().path("from").asText());
                var through = LocalDate.parse(claim.value().path("through").asText());
                if (!through.isBefore(from)) {
                    periods.add(new VisitFacts.Closure(from, through));
                    sources.add(source(claim));
                }
            } catch (DateTimeParseException ignored) {
                // 연도나 종료일이 없는 공지는 반복 휴무로 해석하지 않는다.
            }
        }
        var access = accessTicket(claims, sources);
        var availability = availabilityBlocks(claims, sources);
        if (access == null && admission == null && orders.isEmpty() && lastEntry == null && beforeClose == null && closed == null && !irregular && meal == null
                && reservation == null && regularMeal == null && dishes.isEmpty() && periods.isEmpty() && hours == null
                && seasonalHours.isEmpty() && disputedHours.isEmpty() && availability.isEmpty()) {
            return VisitFacts.NONE;
        }
        return new VisitFacts(admission, lastEntry, lastEntryStatus, closed, closedStatus, irregular, meal,
                reservation, sources, dishes, periods, hours, seasonalHours, regularMeal, disputedHours, serviceDishes(claims, sources), access,
                availability, orders, beforeClose);
    }

    private static final Set<String> LISTING_STATES = Set.of(
            "open", "reopened", "closed", "permanently_closed", "temporarily_closed");
    private static final Set<String> RESTRICTED_AUDIENCES = Set.of(
            "airside", "transit_passengers_only", "private", "members_only", "staff_only", "guests_only");

    private static List<VisitFacts.AvailabilityBlock> availabilityBlocks(List<Claim> claims,
                                                                           List<VisitFacts.Source> sources) {
        List<VisitFacts.AvailabilityBlock> blocks = new ArrayList<>();
        var listings = confirmedAvailabilityClaims(claims, "listing_status", c ->
                LISTING_STATES.contains(c.value().path("status").asText()) && placeScope(c.value()) && validBounds(c.value())
                        && (!Set.of("closed", "temporarily_closed").contains(c.value().path("status").asText())
                            || c.value().hasNonNull("from") && c.value().hasNonNull("through")));
        var openings = listings.stream()
                .filter(c -> Set.of("open", "reopened").contains(c.value().path("status").asText())).toList();
        for (Claim listing : listings) {
            var cause = switch (listing.value().path("status").asText()) {
                case "permanently_closed" -> VisitFacts.Unavailable.PERMANENTLY_CLOSED;
                case "closed", "temporarily_closed" -> VisitFacts.Unavailable.CLOSED;
                default -> null;
            };
            if (cause != null) addConfirmedPeriods(blocks, sources, listing, cause, openings);
        }

        // 호텔 안 연회장과 같은 별도 POI에는 모호텔의 숙박 가능 여부를 적용하지 않는다.
        var lodging = confirmedAvailabilityClaims(claims, "lodging_type", c ->
                "place".equals(c.value().path("scope").asText()) && placeScope(c.value())
                        && c.value().path("overnight_stay").isBoolean() && validBounds(c.value()));
        var overnight = lodging.stream().filter(c -> c.value().path("overnight_stay").booleanValue()).toList();
        for (Claim claim : lodging) {
            if (!claim.value().path("overnight_stay").booleanValue()) {
                addConfirmedPeriods(blocks, sources, claim, VisitFacts.Unavailable.NOT_LODGING, overnight);
            }
        }

        var access = confirmedAvailabilityClaims(claims, "access_requirements", c ->
                placeScope(c.value()) && validBounds(c.value()));
        var publicAccess = access.stream().filter(c -> "public".equals(c.value().path("audience").asText())).toList();
        for (Claim claim : access) {
            if (RESTRICTED_AUDIENCES.contains(claim.value().path("audience").asText())) {
                addConfirmedPeriods(blocks, sources, claim, VisitFacts.Unavailable.RESTRICTED_ACCESS, publicAccess);
            }
        }
        var operating = unambiguousAvailability(claims, "seasonal_hours", c ->
                PRIMARY_VISIT_SCOPES.contains(c.value().path("scope").asText())
                        && c.value().path("condition").asText().isBlank()
                        && validBounds(c.value()) && !operatingMonths(c.value()).isEmpty(), c -> operatingMonths(c.value()));
        if (operating != null) {
            addBlock(blocks, sources, operating, VisitFacts.Unavailable.OUT_OF_SEASON, operatingMonths(operating.value()));
        }
        var period = unambiguousAvailability(claims, "seasonal_hours", c -> {
            JsonNode periodValue = c.value().path("operating_period");
            return PRIMARY_VISIT_SCOPES.contains(c.value().path("scope").asText())
                    && c.value().path("condition").asText().isBlank() && periodValue.isObject() && validBounds(c.value()) && validBounds(periodValue)
                    && (periodValue.hasNonNull("from") || periodValue.hasNonNull("through"));
        }, c -> c.value().path("operating_period"));
        if (period != null) {
            var dates = period.value().path("operating_period");
            var first = bound(dates, "from");
            var last = bound(dates, "through");
            if (first != null && !LocalDate.MIN.equals(first)) {
                blocks.add(new VisitFacts.AvailabilityBlock(VisitFacts.Unavailable.OUT_OF_SEASON, null,
                        first.minusDays(1), Set.of()));
            }
            if (last != null && !LocalDate.MAX.equals(last)) {
                blocks.add(new VisitFacts.AvailabilityBlock(VisitFacts.Unavailable.OUT_OF_SEASON, last.plusDays(1),
                        null, Set.of()));
            }
            sources.add(source(period));
        }
        // 예약 필요 여부만으로 자리가 없다고 볼 수 없다. 마감은 날짜가 특정된 공식 행만 적용한다.
        var reservations = confirmedAvailabilityClaims(claims, "reservation", c ->
                placeScope(c.value()) && c.value().path("available").isBoolean() && validBounds(c.value()));
        var bookable = reservations.stream().filter(c -> c.value().path("available").booleanValue()).toList();
        for (Claim claim : reservations) {
            if (!claim.value().path("available").booleanValue()
                    && claim.value().hasNonNull("from") && claim.value().hasNonNull("through")) {
                addConfirmedPeriods(blocks, sources, claim, VisitFacts.Unavailable.BOOKING_UNAVAILABLE, bookable);
            }
        }
        return blocks;
    }

    private static List<Claim> confirmedAvailabilityClaims(List<Claim> claims, String field, Predicate<Claim> usable) {
        return claims.stream().filter(c -> field.equals(c.field()) && c.status() == Status.CONFIRMED)
                .filter(usable).toList();
    }

    private static void addConfirmedPeriods(List<VisitFacts.AvailabilityBlock> blocks, List<VisitFacts.Source> sources,
                                            Claim claim, VisitFacts.Unavailable cause, List<Claim> overrides) {
        List<VisitFacts.AvailabilityBlock> remaining = List.of(new VisitFacts.AvailabilityBlock(cause,
                bound(claim.value(), "from"), bound(claim.value(), "through"), Set.of()));
        for (Claim other : overrides) {
            if (!supersedesOrDisputes(other, claim)) continue;
            var from = bound(other.value(), "from");
            var through = bound(other.value(), "through");
            List<VisitFacts.AvailabilityBlock> revised = new ArrayList<>();
            for (var block : remaining) {
                if ((from != null && block.through() != null && from.isAfter(block.through()))
                        || (through != null && block.from() != null && through.isBefore(block.from()))) {
                    revised.add(block);
                    continue;
                }
                if (from != null && !LocalDate.MIN.equals(from) && (block.from() == null || block.from().isBefore(from))) {
                    revised.add(new VisitFacts.AvailabilityBlock(cause, block.from(), from.minusDays(1), Set.of()));
                }
                if (through != null && !LocalDate.MAX.equals(through)
                        && (block.through() == null || block.through().isAfter(through))) {
                    revised.add(new VisitFacts.AvailabilityBlock(cause, through.plusDays(1), block.through(), Set.of()));
                }
            }
            remaining = revised;
        }
        if (!remaining.isEmpty()) {
            blocks.addAll(remaining);
            sources.add(source(claim));
        }
    }

    private static boolean supersedesOrDisputes(Claim other, Claim claim) {
        if (other.rank() != claim.rank()) return other.rank() > claim.rank();
        return other.observedAt() == null || claim.observedAt() == null
                || !java.util.Objects.equals(other.ref(), claim.ref()) || !other.observedAt().isBefore(claim.observedAt());
    }

    private static Claim unambiguousAvailability(List<Claim> claims, String field, Predicate<Claim> usable,
                                                 java.util.function.Function<Claim, ?> key) {
        Predicate<Claim> confirmed = c -> usable.test(c) && (c.status() == Status.CONFIRMED
                || "seasonal_hours".equals(field) && c.rank() >= CONFIRMED_RANK
                && !c.value().path("partial").asBoolean() && !c.value().path("stale").asBoolean());
        Claim chosen = best(claims, field, confirmed);
        if (chosen == null) return null;
        boolean conflict = claims.stream().filter(c -> field.equals(c.field()) && confirmed.test(c))
                .anyMatch(c -> c.rank() == chosen.rank() && overlap(c.value(), chosen.value())
                        && !key.apply(c).equals(key.apply(chosen))
                        && (c.observedAt() == null || chosen.observedAt() == null
                            || !java.util.Objects.equals(c.ref(), chosen.ref()) || c.observedAt().isEqual(chosen.observedAt())));
        return conflict ? null : chosen;
    }

    private static Set<Integer> operatingMonths(JsonNode node) {
        var months = node.path("operating_months");
        if (!months.isArray() || months.isEmpty()) return Set.of();
        Set<Integer> selected = new HashSet<>();
        for (JsonNode month : months) {
            if (!month.isIntegralNumber() || month.intValue() < 1 || month.intValue() > 12) return Set.of();
            selected.add(month.intValue());
        }
        return selected;
    }

    private static boolean placeScope(JsonNode value) {
        return Set.of("", "place", "regular_visit").contains(value.path("scope").asText())
                && value.path("condition").asText().isBlank();
    }

    private static boolean validBounds(JsonNode value) {
        try {
            LocalDate from = bound(value, "from");
            LocalDate through = bound(value, "through");
            return from == null || through == null || !from.isAfter(through);
        } catch (DateTimeParseException ignored) {
            return false;
        }
    }

    private static boolean overlap(JsonNode a, JsonNode b) {
        LocalDate from = bound(a, "from");
        LocalDate through = bound(a, "through");
        LocalDate bFrom = bound(b, "from");
        LocalDate bThrough = bound(b, "through");
        return (from == null || bThrough == null || !from.isAfter(bThrough))
                && (bFrom == null || through == null || !bFrom.isAfter(through));
    }

    private static LocalDate bound(JsonNode value, String key) {
        return value.hasNonNull(key) ? LocalDate.parse(value.path(key).asText()) : null;
    }

    private static void addBlock(List<VisitFacts.AvailabilityBlock> blocks, List<VisitFacts.Source> sources, Claim claim,
                                 VisitFacts.Unavailable cause, Set<Integer> months) {
        blocks.add(new VisitFacts.AvailabilityBlock(cause, bound(claim.value(), "from"), bound(claim.value(), "through"), months));
        sources.add(new VisitFacts.Source(claim.field(), claim.kind(), claim.ref(), claim.observedAt(), Status.CONFIRMED));
    }

    private static VisitFacts.AccessTicket accessTicket(List<Claim> claims, List<VisitFacts.Source> sources) {
        Claim access = best(claims, "transport_access", c -> c.status() == Status.CONFIRMED
                && c.value().path("round_trip").isObject());
        if (access == null) return null;
        JsonNode value = access.value();
        boolean ropeway = value.has("ropeway_place_id");
        long serviceId = value.path(ropeway ? "ropeway_place_id" : "transport_place_id").asLong();
        String mode = ropeway ? "GONDOLA" : value.path("mode").asText("").toUpperCase(java.util.Locale.ROOT);
        if (serviceId <= 0 || mode.isBlank()) return null;
        Claim membership = best(claims, "venue_membership", c -> c.status() == Status.CONFIRMED
                && "inside".equals(c.value().path("relation").asText()));
        long venue = membership == null ? 0 : membership.value().path("parent_place_id").asLong();
        JsonNode ticket = value.path("round_trip");
        String currency = ticket.path("currency").asText("");
        JsonNode adult = ticket.path("adult");
        boolean conflict = claims.stream().anyMatch(c -> "transport_access".equals(c.field())
                && c.status() == Status.CONFIRMED && c.rank() == access.rank()
                && !c.value().path("round_trip").equals(ticket));
        boolean priced = !conflict && adult.isNumber() && adult.decimalValue().signum() >= 0
                && currency.matches("[A-Z]{3}");
        sources.add(source(access));
        return new VisitFacts.AccessTicket(serviceId, venue > 0 ? venue : null, mode,
                priced ? adult.decimalValue() : null, priced ? currency : null);
    }


    /** 계절표만 저장된 시각과 일치하고 공식 일반 관람표는 다르면, 해당 주간 시각을 연중 확정할 수 없다. */
    private static Set<String> disputedWeeklyHours(List<Claim> claims) {
        List<Claim> seasonal = claims.stream().filter(c -> c.field().equals("opening_hours")
                && c.value().path("seasonal").asBoolean() && c.value().path("days").isObject()).toList();
        if (seasonal.isEmpty()) return Set.of();
        Set<String> ordinary = new java.util.HashSet<>();
        for (Claim c : claims) {
            if (!c.field().equals("opening_hours") || c.status() != Status.CONFIRMED || scoped(c) || eventPage(c)
                    || c.value().hasNonNull("scope")) continue;
            String text = WebFacts.openingHoursText(c.value(), null);
            if (text != null) ordinary.add(text);
        }
        if (ordinary.isEmpty()) return Set.of();
        Set<String> disputed = new java.util.HashSet<>();
        for (Claim c : seasonal) {
            String text = WebFacts.openingHoursText(c.value(), null);
            if (text != null && !ordinary.contains(text)) disputed.add(text);
        }
        return disputed;
    }

    private static List<VisitFacts.SeasonalHours> seasonalHours(List<Claim> claims, List<VisitFacts.Source> sources) {
        List<VisitFacts.SeasonalHours> out = new ArrayList<>();
        for (Claim claim : claims) {
            if (!"seasonal_hours".equals(claim.field()) || !"OFFICIAL".equals(claim.kind())
                    || claim.value().path("stale").asBoolean() || claim.value().path("partial").asBoolean()) continue;
            var value = claim.value();
            Iterable<JsonNode> windows = value.path("windows").isArray() ? value.path("windows") : List.of(value);
            boolean hasWindow = false;
            for (JsonNode window : windows) {
                var months = window.path("months");
                int opens = window.path("opens").asInt(-1);
                int closes = window.path("closes").asInt(-1);
                String scope = window.path("scope").asText();
                boolean primary = PRIMARY_VISIT_SCOPES.contains(scope);
                if (scope.isBlank() || !window.path("condition").asText().isBlank() || window.has("days")
                        || !months.isArray() || months.isEmpty() || opens < 0 || closes <= opens || closes > 24 * 60) continue;
                Set<Integer> monthSet = new java.util.HashSet<>();
                months.forEach(month -> monthSet.add(month.asInt(-1)));
                if (monthSet.stream().anyMatch(month -> month < 1 || month > 12)) continue;
                var period = new VisitFacts.HoursWindow(opens, closes);
                if (primary) {
                    out.add(new VisitFacts.SeasonalHours(monthSet, period));
                } else {
                    Set<String> terms = new java.util.LinkedHashSet<>();
                    terms.add(scope.replace('_', ' '));
                    String local = value.path("facility_name").asText();
                    if (!local.isBlank()) terms.add(local);
                    if (scope.equals("greenhouse")) terms.addAll(List.of("온실", "温室"));
                    out.add(new VisitFacts.SeasonalHours(monthSet, period, scope, terms, false));
                }
                hasWindow = true;
            }
            if (hasWindow) {
                sources.add(new VisitFacts.Source(claim.field(), claim.kind(), claim.ref(), claim.observedAt(), Status.CONFIRMED));
            }
        }
        return List.copyOf(out);
    }

    /**
     * 행사 페이지의 한시 운영 시간이 주간 개장시간으로 재사용된 경우만 고친다.
     * 정규 계절 영업과 범위가 확인되지 않은 행은 이 보정에서 건드리지 않는다.
     */
    private static VisitFacts.HoursCorrection regularHours(List<Claim> claims, List<VisitFacts.Source> sources) {
        List<Claim> hours = claims.stream().filter(c -> "opening_hours".equals(c.field()) && c.rank() > 0)
                .filter(c -> c.value().path("days").isObject()).toList();
        if (hours.stream().noneMatch(VisitFactsParser::eventPage)) return null;
        Predicate<Claim> regular = c -> !eventPage(c) && !scoped(c) && !c.value().path("stale").asBoolean()
                // 기존 텍스트 출력은 중간 휴식 구간을 합치므로 이 대체 경로에서는 단일 영업 구간만 사용한다.
                && java.util.stream.StreamSupport.stream(c.value().path("days").spliterator(), false)
                .allMatch(windows -> windows.isArray() && windows.size() <= 1)
                && WebFacts.openingHoursText(c.value(), null) != null;
        List<Claim> ordinary = hours.stream().filter(regular).toList();
        Claim selected = best(ordinary, "opening_hours", c -> c.rank() >= CONFIRMED_RANK
                && statusOf(ordinary, c, regular) == Status.CONFIRMED || hasMatchingHours(ordinary, c));
        if (selected == null) return null;
        String replacement = WebFacts.openingHoursText(selected.value(), null);
        Set<String> temporary = new java.util.HashSet<>();
        for (Claim c : hours) {
            if (!eventPage(c) || scoped(c)) continue;
            String text = WebFacts.openingHoursText(c.value(), null);
            if (text != null && !text.equals(replacement)) temporary.add(text);
        }
        if (temporary.isEmpty()) return null;
        Status status = statusOf(ordinary, selected, regular);
        sources.add(source(selected));
        return new VisitFacts.HoursCorrection(temporary, replacement, status);
    }

    private static boolean hasMatchingHours(List<Claim> claims, Claim chosen) {
        return claims.stream().anyMatch(c -> !java.util.Objects.equals(c.ref(), chosen.ref())
                && c.value().path("days").equals(chosen.value().path("days")));
    }

    private static boolean eventPage(Claim c) {
        return c.ref() != null && EVENT_PAGE.matcher(c.ref()).find();
    }

    private static boolean scoped(Claim c) {
        return c.value().path("seasonal").asBoolean() || c.value().path("partial").asBoolean()
                || c.value().hasNonNull("from") || c.value().hasNonNull("through");
    }

    private static Boolean regularMeal(List<Claim> claims, List<VisitFacts.Source> sources) {
        List<Claim> evidence = claims.stream()
                .filter(c -> c.field().equals("menu") || c.field().equals("meal_service"))
                .filter(c -> c.status() == Status.CONFIRMED && !scoped(c) && !eventPage(c) && !c.value().hasNonNull("scope"))
                .filter(c -> c.value().path("regular_meal").isBoolean()).toList();
        Claim strongest = evidence.stream().max(Comparator.comparingInt(Claim::rank)).orElse(null);
        if (strongest == null) return null;
        boolean regular = strongest.value().get("regular_meal").booleanValue();
        if (evidence.stream().anyMatch(c -> c.rank() == strongest.rank()
                && c.value().get("regular_meal").booleanValue() != regular)) return null;
        var source = source(strongest);
        if (!sources.contains(source)) sources.add(source);
        return regular;
    }

    /** 메뉴 이름과 공식·관광기관 소개. 낡은 메뉴도 그 음식을 내는 집이라는 근거는 된다. */
    static List<String> dishTexts(List<Claim> claims) {
        List<String> out = new ArrayList<>();
        for (Claim c : claims) {
            if (c.rank() == 0 || out.size() >= MAX_DISH_TEXTS) continue;
            if ("menu".equals(c.field())) {
                JsonNode aliases = c.value().path("aliases");
                if (c.status() == Status.CONFIRMED && aliases.isArray()) aliases.forEach(alias -> {
                    if (alias.isTextual() && !alias.asText().isBlank() && out.size() < MAX_DISH_TEXTS) {
                        out.add(alias.asText());
                    }
                });
                c.value().path("items").forEach(item -> {
                    String name = item.path("name").asText("");
                    if (!name.isBlank() && out.size() < MAX_DISH_TEXTS) out.add(name);
                });
            } else if ("description".equals(c.field()) && DISH_DESCRIPTION_KINDS.contains(c.kind())) {
                String text = c.value().path("text").asText("");
                if (!text.isBlank() && !keywordList(text)) out.add(text);
            }
        }
        return out;
    }

    private static List<VisitFacts.ServiceDish> serviceDishes(List<Claim> claims, List<VisitFacts.Source> sources) {
        List<VisitFacts.ServiceDish> out = new ArrayList<>();
        for (Claim claim : claims) {
            if (!"menu".equals(claim.field()) || claim.status() != Status.CONFIRMED
                    || scoped(claim) || eventPage(claim) || claim.value().hasNonNull("scope")) continue;
            var value = claim.value();
            String period = value.path("service_period").asText("");
            if (!period.equals("lunch") && !period.equals("dinner")) continue;
            var items = value.path("items");
            if (!items.isArray()) continue;
            int before = out.size();
            Set<String> aliases = new HashSet<>();
            for (var alias : value.path("aliases")) {
                String key = alias.isTextual() ? PlaceNames.exactKey(alias.asText()) : "";
                if (!key.isEmpty()) aliases.add(key);
            }
            for (var item : items) {
                String name = PlaceNames.exactKey(item.path("name").asText(""));
                var price = item.path("price");
                if (name.isEmpty()) continue;
                Integer won = price.isIntegralNumber() && price.canConvertToInt() && price.intValue() > 0
                        ? KrwRates.toWon(price.intValue(), value.path("currency").asText(null)) : null;
                if (won != null && (won < MIN_MEAL_WON || won > MAX_MEAL_WON)) won = null;
                var names = new HashSet<>(Set.of(name));
                if (items.size() == 1) names.addAll(aliases);
                else aliases.remove(name);
                out.add(new VisitFacts.ServiceDish(period, names, won));
            }
            if (out.size() == before) continue;
            // 여러 품목을 묶는 별칭은 제공 끼니만 식별한다. 특정 품목의 가격으로 연결할 수 없다.
            if (items.size() > 1 && !aliases.isEmpty()) out.add(new VisitFacts.ServiceDish(period, aliases, null));
            if (!sources.contains(source(claim))) sources.add(source(claim));
        }
        return out;
    }

    private static boolean keywordList(String text) {
        return text.split("[,，、]", 7).length == 7 && !text.matches("(?s).*[。！？.!?].*");
    }

    private static Claim best(List<Claim> claims, String field, Predicate<Claim> usable) {
        return claims.stream()
                .filter(c -> field.equals(c.field()) && c.rank() > 0 && usable.test(c))
                .max(Comparator.comparingInt(Claim::rank)
                        .thenComparing(Claim::observedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .orElse(null);
    }

    private static VisitFacts.Source source(Claim c) {
        return new VisitFacts.Source(c.field(), c.kind(), c.ref(), c.observedAt(), c.status());
    }

    /** 출처 없는 보강 값의 0원은 "무료라고 확인됨"이 아니라 모르는 값이라 쓰지 않는다. */
    static Integer admissionWon(Claim c) {
        JsonNode v = c.value();
        if (v.path("free").asBoolean(false)) return ENRICHED.equals(c.kind()) ? null : 0;
        if (!v.path("amount").isNumber()) return null;
        int amount = v.path("amount").asInt();
        if (amount <= 0) return null;
        Integer won = KrwRates.toWon(amount, v.path("currency").asText("KRW"));
        return won == null || won > MAX_ADMISSION_WON ? null : won;
    }

    private static boolean plausibleLastEntry(Integer minute, Integer opensAt) {
        if (minute == null) return false;
        return opensAt != null ? minute > opensAt + MIN_ENTRY_AFTER_OPEN : minute >= EARLIEST_PLAUSIBLE_LAST_ENTRY;
    }

    /** 낡지 않은 영업시간 사실 중 가장 이른 개장 시각. */
    private static Integer earliestOpening(List<Claim> claims) {
        Integer earliest = null;
        for (Claim c : claims) {
            if (!"opening_hours".equals(c.field()) || c.value().path("stale").asBoolean(false)
                    || eventPage(c) || scoped(c)) continue;
            for (JsonNode ranges : (Iterable<JsonNode>) () -> c.value().path("days").elements()) {
                for (JsonNode range : ranges) {
                    int open = range.path(0).asInt(-1);
                    if (open >= 0 && (earliest == null || open < earliest)) earliest = open;
                }
            }
        }
        return earliest;
    }

    /**
     * 같은 수준의 다른 출처가 다른 값을 적었으면 어느 쪽도 확정할 수 없다. 넓은 장소(마을·먹거리 골목·큰 절)에는
     * 안에 있는 가게·시설 페이지의 사실이 함께 붙어 서로 엇갈린다.
     */
    private static Status statusOf(List<Claim> claims, Claim chosen, Predicate<Claim> usable) {
        Object chosenFact = factOf(chosen);
        boolean conflicting = claims.stream().anyMatch(c -> chosen.field().equals(c.field()) && c != chosen
                && c.rank() == chosen.rank() && usable.test(c) && !chosenFact.equals(factOf(c)));
        return conflicting ? Status.ESTIMATED : chosen.status();
    }

    /** 표기(통화·라벨·관측 표시)가 달라도 쓰는 값이 같으면 같은 사실이다. */
    private static Object factOf(Claim c) {
        return switch (c.field()) {
            case "admission_fee" -> java.util.Objects.toString(admissionWon(c));
            case "last_entry" -> minuteOf(c.value()) == null ? "before:" + beforeClose(c.value()) : minuteOf(c.value());
            case "closed_days" -> java.util.Objects.toString(closedDaysOf(c.value()))
                    + c.value().path("irregular").asBoolean(false);
            case "opening_hours" -> c.value().path("days");
            default -> c.value();
        };
    }

    private static List<VisitFacts.LastOrder> lastOrders(List<Claim> claims, List<VisitFacts.Source> sources) {
        if (claims.stream().noneMatch(c -> "last_order".equals(c.field()))) return List.of();
        List<VisitFacts.LastOrder> result = new ArrayList<>();
        for (String period : List.of("lunch", "dinner")) {
            Claim chosen = best(claims, "last_order", c -> orderOf(c, period) != null);
            if (chosen == null) continue;
            var order = orderOf(chosen, period);
            boolean conflict = claims.stream()
                    .filter(c -> "last_order".equals(c.field()) && c.rank() == chosen.rank())
                    .map(c -> orderOf(c, period)).anyMatch(other -> other != null && !other.equals(order));
            if (!conflict) {
                result.add(order);
                if (!sources.contains(source(chosen))) sources.add(source(chosen));
            }
        }
        return result;
    }

    private static VisitFacts.LastOrder orderOf(Claim c, String period) {
        if (c.status() != Status.CONFIRMED || eventPage(c) || scoped(c) || c.value().hasNonNull("scope")) return null;
        JsonNode minute = c.value().path(period);
        if (!minute.isInt() || minute.intValue() <= 0 || minute.intValue() >= 24 * 60) return null;
        JsonNode exceptions = c.value().path(period + "_except");
        if (!exceptions.isMissingNode() && !exceptions.isArray()) return null;
        Set<DayOfWeek> except = EnumSet.noneOf(DayOfWeek.class);
        for (JsonNode item : exceptions) {
            var day = DAYS.get(item.asText().toLowerCase(java.util.Locale.ROOT));
            if (day == null) return null;
            except.add(day);
        }
        return new VisitFacts.LastOrder(period, minute.intValue(), except);
    }

    private static Integer beforeClose(JsonNode value) {
        JsonNode lead = value.path("before_close");
        // 수집기가 폐점 기준으로 구분한 1~180분만 허용한다.
        return !value.hasNonNull("minute") && lead.isInt() && lead.intValue() > 0 && lead.intValue() <= 180
                ? lead.intValue() : null;
    }

    private static Integer minuteOf(JsonNode v) {
        if (!v.path("minute").isInt()) return null;
        int m = v.path("minute").asInt();
        return m > 0 && m < 24 * 60 ? m : null;
    }

    /** null이면 정기 휴무를 모른다. 빈 집합은 "정기 휴무 없음"이 적힌 것이다. */
    private static Set<DayOfWeek> closedDaysOf(JsonNode v) {
        Set<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
        v.path("days").forEach(d -> {
            DayOfWeek day = DAYS.get(d.asText().toLowerCase(java.util.Locale.ROOT));
            if (day != null) out.add(day);
        });
        if (!out.isEmpty()) return out;
        return v.path("none").asBoolean(false) ? Set.of() : null;
    }

    static Integer menuMedian(JsonNode v) {
        String currency = v.path("currency").asText("KRW");
        List<Integer> prices = new ArrayList<>();
        v.path("items").forEach(item -> {
            if (!item.path("price").isNumber()) return;
            int price = item.path("price").asInt();
            // 연도(2026)를 가격으로 읽은 줄은 모두 같은 값이라 가격 목록이 아니다.
            if ("KRW".equals(currency) && price >= 1900 && price <= 2100) return;
            Integer won = KrwRates.toWon(price, currency);
            if (won != null && won >= MIN_MEAL_WON && won <= MAX_MEAL_WON) prices.add(won);
        });
        if (prices.size() < MIN_MENU_ITEMS) return null;
        prices.sort(Integer::compare);
        return prices.get(prices.size() / 2);
    }

    static Integer rangeMid(JsonNode v) {
        String currency = v.path("currency").asText("KRW");
        Integer won;
        if (v.path("min").isNumber() && v.path("max").isNumber()) {
            won = KrwRates.toWon((v.path("min").asInt() + v.path("max").asInt()) / 2, currency);
        } else if (v.hasNonNull("text")) {
            String text = v.path("text").asText();
            Matcher m = AMOUNT.matcher(text);
            if (!m.find()) return null;
            String textCurrency = text.contains("¥") || text.contains("円") || text.contains("JPY") ? "JPY" : currency;
            won = KrwRates.toWon(Integer.parseInt(m.group(1).replace(",", "")), textCurrency);
        } else {
            return null;
        }
        return won == null || won < MIN_MEAL_WON || won > MAX_MEAL_WON ? null : won;
    }
}
