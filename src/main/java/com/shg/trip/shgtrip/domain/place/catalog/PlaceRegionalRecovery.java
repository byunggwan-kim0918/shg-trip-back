package com.shg.trip.shgtrip.domain.place.catalog;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.entity.Place;

import java.util.List;
import java.util.Map;

/** 부족한 역할만 승격한다. 반환 건수 대신 활성 대표 장소를 다시 조회해 여행 가능 여부를 판정한다. */
public interface PlaceRegionalRecovery {
    // 7일 기준 관광 7곳, 식사 14곳, 숙소 1곳.
    int MAX_NEW_PLACES = 22;

    List<Place> recover(List<Destination> destinations, List<Destination> lodgingDestinations,
                        Map<String, Integer> missingRoles);
}
