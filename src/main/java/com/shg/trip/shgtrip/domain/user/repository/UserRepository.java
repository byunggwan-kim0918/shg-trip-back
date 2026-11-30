package com.shg.trip.shgtrip.domain.user.repository;

import java.util.List;
import java.time.OffsetDateTime;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import com.shg.trip.shgtrip.domain.user.entity.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {

    boolean existsByNickname(String nickname);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForShare(@Param("id") Long id);

    @Query("SELECT u.id FROM User u WHERE u.role = com.shg.trip.shgtrip.domain.user.entity.UserRole.GUEST"
            + " AND u.mergedIntoUserId IS NULL AND u.status = com.shg.trip.shgtrip.domain.user.entity.UserStatus.ACTIVE"
            + " AND u.lastActiveAt < :before ORDER BY u.id")
    List<Long> findIdleGuestIds(@Param("before") OffsetDateTime before, Pageable page);

    @Modifying
    @Query("UPDATE User u SET u.lastActiveAt = :now WHERE u.id = :id")
    int touch(@Param("id") Long id, @Param("now") OffsetDateTime now);
}
