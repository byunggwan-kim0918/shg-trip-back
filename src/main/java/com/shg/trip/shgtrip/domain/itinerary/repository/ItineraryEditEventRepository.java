package com.shg.trip.shgtrip.domain.itinerary.repository;

import java.util.List;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryEditEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ItineraryEditEventRepository extends JpaRepository<ItineraryEditEvent, Long> {

    List<ItineraryEditEvent> findByItineraryIdAndUserIdOrderById(Long itineraryId, Long userId);

    @Modifying
    @Query("DELETE FROM ItineraryEditEvent e WHERE e.userId = :userId")
    int deleteAllByUserId(@Param("userId") Long userId);

    @Modifying
    @Query("UPDATE ItineraryEditEvent e SET e.userId = :to WHERE e.userId = :from")
    int reassignOwner(@Param("from") Long from, @Param("to") Long to);
}
