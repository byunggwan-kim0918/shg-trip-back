package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.security.LoginSessions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Redis는 사용자 DB의 롤백에 참여하지 않으므로 발급에 실패한 로그인만 폐기한다. */
@Slf4j
final class RefreshTokenWriter {
    private RefreshTokenWriter() {}

    static void issue(RefreshTokenRepository tokens, LoginSessions sessions, RefreshToken issued) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) discard(tokens, sessions, issued);
                }
            });
        }
        try {
            tokens.save(issued);
        } catch (RuntimeException failure) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) discard(tokens, sessions, issued);
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
    }

    private static void discard(RefreshTokenRepository tokens, LoginSessions sessions, RefreshToken issued) {
        try {
            sessions.close(issued.getSessionId());
        } catch (RuntimeException failure) {
            log.error("발급 실패 후 로그인 세션 종료 실패");
        }
        try {
            tokens.delete(issued);
        } catch (RuntimeException failure) {
            log.error("발급 실패 후 갱신 토큰 정리 실패");
        }
    }
}
