package com.shg.trip.shgtrip.domain.place.enrich;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

/** 배치 대상 조회에서도 즉시 보강의 미정산 호출을 확인한다. 큐 변경은 PlaceEnrichRequests가 맡는다. */
@Entity
@Immutable
@Table(name = "place_enrich_requests")
public class PlaceEnrichDispatch {
    @Id
    private Long placeId;
    private String providerStage;
}
