package com.shg.trip.shgtrip.domain.place.web;

import java.util.List;

/** 공급자에 관계없이 읽는 시설 단위 접근성 사실. 출처와 관측 시각은 place_fact_claims 행이 보유한다. */
public record AccessibilityFacts(int schema, List<Feature> features) {
    public AccessibilityFacts {
        features = List.copyOf(features);
    }

    public record Feature(String feature, String scope, State state, String sourceField, String text) {}

    public enum State {
        AVAILABLE, UNAVAILABLE, CONDITIONAL, UNKNOWN, CONFLICTING
    }
}
