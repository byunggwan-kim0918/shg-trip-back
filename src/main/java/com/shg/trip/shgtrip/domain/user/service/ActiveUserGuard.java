package com.shg.trip.shgtrip.domain.user.service;

import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 탈퇴 표시(Redis)를 못 남겼거나 탈퇴와 동시에 진행되던 작업이 탈퇴 계정에 데이터를 쓰지 못하게 막는다.
 */
@Component
@RequiredArgsConstructor
public class ActiveUserGuard {

    private final UserRepository userRepository;

    @Transactional(readOnly = true)
    public void requireActive(Long userId) {
        check(userRepository.findById(userId).orElse(null));
    }

    /**
     * 호출한 트랜잭션이 끝날 때까지 사용자 행을 공유 잠금한다.
     * 탈퇴는 같은 행을 배타 잠금하므로, 탈퇴 전에 커밋된 쓰기는 탈퇴가 정리하고 이후 쓰기는 여기서 거부된다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockActive(Long userId) {
        check(userRepository.findByIdForShare(userId).orElse(null));
    }

    /**
     * {@link #lockActive}와 같지만, 로그인으로 회원에 합쳐진 비회원이면 그 회원을 잠그고 회원 id를 돌려준다.
     * 전환 중에 끝난 생성 작업의 일정이 더는 쓰지 않는 비회원 계정에 저장되지 않게 한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Long lockOwner(Long userId) {
        User user = userRepository.findByIdForShare(userId).orElse(null);
        if (user != null && user.getMergedIntoUserId() != null) {
            return lockOwner(user.getMergedIntoUserId());
        }
        check(user);
        return userId;
    }

    /** 생성 작업을 시작한 사람이 지금 이 사용자인지. 시작한 뒤 로그인으로 합쳐진 비회원도 같은 사람으로 본다. */
    @Transactional(readOnly = true)
    public boolean sameOwner(Long startedBy, Long current) {
        if (startedBy == null || current == null) return false;
        if (startedBy.equals(current)) return true;
        return userRepository.findById(startedBy)
                .map(User::getMergedIntoUserId)
                .filter(current::equals)
                .isPresent();
    }

    /** 회원에 합친 비회원은 더 쓰지 않는 계정이라 탈퇴처럼 거부한다. 생성 저장만 {@link #lockOwner}가 회원으로 돌린다. */
    private static void check(User user) {
        if (user == null || user.isWithdrawn() || user.getMergedIntoUserId() != null) {
            throw new BusinessException(ErrorCode.USER_WITHDRAWN);
        }
    }
}
