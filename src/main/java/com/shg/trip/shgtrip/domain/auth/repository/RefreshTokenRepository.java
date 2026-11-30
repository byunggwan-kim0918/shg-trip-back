package com.shg.trip.shgtrip.domain.auth.repository;

import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface RefreshTokenRepository extends CrudRepository<RefreshToken, String> {

    Optional<RefreshToken> findByToken(String token);

    List<RefreshToken> findByUserId(Long userId);

    /** Redis 저장소는 파생 delete 쿼리를 실행하지 않고 조용히 넘어가므로 찾은 토큰을 직접 지운다. */
    default void deleteByUserId(Long userId) {
        deleteAll(findByUserId(userId));
    }
}
