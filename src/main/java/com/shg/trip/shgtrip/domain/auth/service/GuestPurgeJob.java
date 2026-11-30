package com.shg.trip.shgtrip.domain.auth.service;

import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.GenerationTraceRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryEditEventRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryStepRepository;
import com.shg.trip.shgtrip.domain.tripchat.repository.TripChatSessionRepository;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.config.GuestProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 보존 기간 동안 활동이 없는 비회원의 일정·대화·생성 기록을 지운다. 로그인으로 회원에 합친 비회원은 대상이 아니다.
 * 여러 서버가 동시에 돌아도 사용자 행 잠금과 탈퇴 표시로 한 번만 지운다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GuestPurgeJob {

    private static final int BATCH = 200;
    private static final int MAX_BATCHES = 50;

    private final UserRepository userRepository;
    private final ItineraryRepository itineraryRepository;
    private final ItineraryStepRepository stepRepository;
    private final ItineraryEditEventRepository editEventRepository;
    private final GenerationTraceRepository traceRepository;
    private final TripChatSessionRepository chatRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TransactionTemplate transactionTemplate;
    private final GuestProperties properties;
    private final Clock clock;

    @Scheduled(cron = "0 50 4 * * *", zone = "Asia/Seoul")
    public void purge() {
        OffsetDateTime before = OffsetDateTime.now(clock).minus(properties.retention());
        int purged = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            List<Long> ids = userRepository.findIdleGuestIds(before, PageRequest.of(0, BATCH));
            if (ids.isEmpty()) break;
            for (Long id : ids) {
                try {
                    if (Boolean.TRUE.equals(transactionTemplate.execute(status -> purgeOne(id, before)))) purged++;
                } catch (RuntimeException e) {
                    log.warn("비회원 정리 실패 user={}: {}", id, e.getMessage());
                }
            }
            if (ids.size() < BATCH) break;
        }
        if (purged > 0) log.info("비회원 정리 {}명", purged);
    }

    /** 잠근 뒤 다시 확인해, 그 사이 로그인으로 합쳐졌거나 다시 활동한 비회원은 지우지 않는다. */
    boolean purgeOne(Long guestId, OffsetDateTime before) {
        User guest = userRepository.findByIdForUpdate(guestId).orElse(null);
        if (guest == null || !guest.isGuest() || guest.isWithdrawn() || guest.getMergedIntoUserId() != null
                || guest.getLastActiveAt() == null || !guest.getLastActiveAt().isBefore(before)) {
            return false;
        }
        stepRepository.deleteAlternativesByUserId(guestId);
        stepRepository.deleteAllByUserId(guestId);
        traceRepository.deleteByUserId(guestId);
        editEventRepository.deleteAllByUserId(guestId);
        chatRepository.deleteByUserId(guestId);
        itineraryRepository.deleteAllByUserId(guestId);
        guest.withdraw();
        refreshTokenRepository.deleteByUserId(guestId);
        return true;
    }
}
