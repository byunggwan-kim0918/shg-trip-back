package com.shg.trip.shgtrip.domain.place.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "place_search_aliases")
public class PlaceSearchAlias {
    @Id
    private Long id;
    private Long placeId;
    private String nameKey;
}
