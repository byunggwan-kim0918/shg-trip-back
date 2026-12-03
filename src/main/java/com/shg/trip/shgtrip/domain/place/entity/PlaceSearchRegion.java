package com.shg.trip.shgtrip.domain.place.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "place_search_regions")
public class PlaceSearchRegion {
    @Id
    private Long id;
    private Long placeId;
    private String region;
}
