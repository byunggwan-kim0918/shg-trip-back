package com.shg.trip.shgtrip.global.llm;

/** LLM을 부르는 작업 목적. 공급자·모델은 작업마다 설정({@code llm.routing.tasks.<key>})에서 고른다. */
public enum LlmTask {
    ENRICH_INPUT("enrich-input"),
    DRAFT_ITINERARY("draft-itinerary"),
    EDIT_ITINERARY("edit-itinerary"),
    TRIP_STORY("trip-story"),
    TRIP_CHAT_TURN("trip-chat-turn"),
    DESTINATION_RECOMMEND("destination-recommend"),
    PLACE_ENRICH("place-enrich"),
    PLACE_ENRICH_BATCH("place-enrich-batch"),
    PLACE_LINK_BATCH("place-link-batch");

    public final String key;

    LlmTask(String key) {
        this.key = key;
    }
}
