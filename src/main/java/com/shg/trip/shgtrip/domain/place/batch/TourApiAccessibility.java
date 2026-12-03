package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.shg.trip.shgtrip.domain.place.web.AccessibilityFacts;
import com.shg.trip.shgtrip.domain.place.web.AccessibilityFacts.Feature;
import com.shg.trip.shgtrip.domain.place.web.AccessibilityFacts.State;

import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class TourApiAccessibility {

    private TourApiAccessibility() {}

    private record Field(String feature, String scope) {}

    private static final Map<String, Field> FIELDS = Map.ofEntries(
            field("parking", "accessible_parking", "parking"),
            field("publictransport", "public_transport", "route"),
            field("route", "accessible_route", "route"),
            field("ticketoffice", "accessible_ticket_counter", "ticket_counter"),
            field("promotion", "accessible_information", "information"),
            field("wheelchair", "wheelchair_rental", "rental"),
            field("exit", "accessible_entrance", "entrance"),
            field("elevator", "accessible_elevator", "elevator"),
            field("restroom", "accessible_restroom", "restroom"),
            field("auditorium", "accessible_seating", "auditorium"),
            field("room", "accessible_room", "guest_room"),
            field("handicapetc", "mobility_other", "unspecified"),
            field("braileblock", "tactile_paving", "route"),
            field("helpdog", "assistance_dog", "admission"),
            field("guidehuman", "human_guide", "assistance"),
            field("audioguide", "audio_guide", "assistance"),
            field("bigprint", "large_print", "information"),
            field("brailepromotion", "braille", "information"),
            field("guidesystem", "accessible_guidance", "information"),
            field("blindhandicapetc", "vision_other", "unspecified"),
            field("signguide", "sign_language", "assistance"),
            field("videoguide", "accessible_video", "information"),
            field("hearingroom", "hearing_accessible_room", "guest_room"),
            field("hearinghandicapetc", "hearing_other", "unspecified"),
            field("stroller", "stroller_rental", "rental"),
            field("lactationroom", "nursing_room", "family_facility"),
            field("babysparechair", "high_chair", "family_facility"),
            field("infantsfamilyetc", "family_other", "family_facility"));

    private static final Pattern NEGATIVE = Pattern.compile("불가능|불가|없음|없습니다|미설치|제공하지 않");
    private static final Pattern POSITIVE = Pattern.compile("(?<!불)가능|있음|있습니다|설치되어|구비|갖추");
    private static final Pattern LIMITATION = Pattern.compile("일부|한정|예약|사전|동반|도움 필요|시간대|에 한해|만 이용|조건|무료.{0,10}유료|[0-9]+층");
    private static final Pattern UNCERTAIN = Pattern.compile("미확인|정보 없음|확인 필요|별도 문의|현장 문의");

    private static Map.Entry<String, Field> field(String field, String feature, String scope) {
        return Map.entry(field, new Field(feature, scope));
    }

    static AccessibilityFacts parse(JsonNode item) {
        var facts = new ArrayList<Feature>();
        new TreeMap<>(FIELDS).forEach((key, field) -> {
            String raw = item.path(key).asText("").strip();
            if (raw.isBlank()) return;
            String text = OfficialHoursParser.clean(raw);
            if (text != null) facts.add(new Feature(field.feature(), field.scope(), classify(text), key, raw));
        });
        return new AccessibilityFacts(1, facts);
    }

    static State classify(String text) {
        if (UNCERTAIN.matcher(text).find()) return State.UNKNOWN;
        boolean no = NEGATIVE.matcher(text).find();
        boolean yes = POSITIVE.matcher(text).find();
        boolean limited = LIMITATION.matcher(text).find();
        if (yes && no) return limited ? State.CONDITIONAL : State.CONFLICTING;
        if (yes) return limited ? State.CONDITIONAL : State.AVAILABLE;
        if (no) return limited ? State.CONDITIONAL : State.UNAVAILABLE;
        return State.UNKNOWN;
    }
}
