package com.shg.trip.shgtrip.domain.place.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Getter
@Table(name = "place_quality_holds")
public class PlaceQualityHold {
    @Id
    private Long placeId;
    private String scope;
    private String listingCategory;
    private String listingNotice;
}
