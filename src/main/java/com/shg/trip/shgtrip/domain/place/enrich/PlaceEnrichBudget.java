package com.shg.trip.shgtrip.domain.place.enrich;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.ZoneId;
import java.util.List;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** 승격 장소 즉시 보강의 시간당·일일 Haiku 호출 상한. 인스턴스가 여럿이어도 Valkey 한 카운터로 센다. */
@Slf4j
@Component
public class PlaceEnrichBudget {

    private static final String KEY_PREFIX = "place-enrich:calls:";
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            for i = 1, #KEYS do
              local n = tonumber(redis.call('GET', KEYS[i]) or '0')
              local amount = tonumber(ARGV[i])
              local cap = tonumber(ARGV[i + #KEYS])
              if n < 0 or amount <= 0 or n + amount > cap then return 0 end
            end
            for i = 1, #KEYS do
              local n = redis.call('INCRBY', KEYS[i], ARGV[i])
              if n == tonumber(ARGV[i]) then redis.call('EXPIRE', KEYS[i], ARGV[i + 2 * #KEYS]) end
            end
            return 1
            """, Long.class);

    @Value("${place.promote-enrich.shared-cost-ledger:false}")
    private boolean sharedLedger;
    @Value("${place.promote-enrich.enrich-reservation-micro:0}")
    private long enrichReservation;
    @Value("${place.promote-enrich.embed-reservation-micro:0}")
    private long embedReservation;

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final long maxPerHour;
    private final long maxPerDay;

    @Autowired
    public PlaceEnrichBudget(StringRedisTemplate redis,
                             @Value("${place.promote-enrich.max-per-hour:60}") long maxPerHour,
                             @Value("${place.promote-enrich.max-per-day:300}") long maxPerDay) {
        this(redis, Clock.systemUTC(), maxPerHour, maxPerDay);
    }

    PlaceEnrichBudget(StringRedisTemplate redis, Clock clock, long maxPerHour, long maxPerDay) {
        this.redis = redis;
        this.clock = clock;
        this.maxPerHour = maxPerHour;
        this.maxPerDay = maxPerDay;
    }

    /** 호출 한 번을 쓴다. 상한을 넘었거나 카운터를 읽지 못하면 쓰지 않고 false다. */
    public boolean tryAcquire() {
        String hourKey = KEY_PREFIX + "h:" + HOUR.format(clock.instant());
        String dayKey = KEY_PREFIX + "d:" + DAY.format(clock.instant());
        try {
            if (sharedLedger) return reserve(hourKey, dayKey);
            long hour = increment(hourKey, Duration.ofHours(2));
            long day = increment(dayKey, Duration.ofDays(2));
            if (hour <= maxPerHour && day <= maxPerDay) return true;
            redis.opsForValue().decrement(hourKey);
            redis.opsForValue().decrement(dayKey);
            log.warn("승격 장소 보강 호출 상한 도달 - 이번 시간 {}/{}, 오늘 {}/{}", hour - 1, maxPerHour, day - 1, maxPerDay);
            return false;
        } catch (RuntimeException e) {
            // 카운터 없이 부르면 상한이 꺼진 채 호출이 나간다.
            log.warn("승격 장소 보강 호출 상한 확인 실패, 이번 차례를 미룸: {}", e.getMessage());
            return false;
        }
    }

    private boolean reserve(String hour, String day) {
        var date = clock.instant().atZone(KST);
        String e = "route:budget:{llm-enrich}:usd:";
        String v = "route:budget:{llm-embedding}:usd:";
        String dateKey = "d:" + date.toLocalDate();
        String monthKey = "mo:" + MONTH.format(date);
        // Python cycle 장부와 같은 마이크로 달러 및 기간. 호출 결과가 불명확할 때도 예약을 유지한다.
        var keys = List.of(hour, day, e + dateKey, e + monthKey, v + dateKey, v + monthKey);
        Long reservation = redis.execute(RESERVE, keys,
                "1", "1", Long.toString(enrichReservation), Long.toString(enrichReservation),
                Long.toString(embedReservation), Long.toString(embedReservation),
                Long.toString(maxPerHour), Long.toString(maxPerDay), "500000", "5000000", "100000", "1000000",
                "7200", "172800", "172800", "3456000", "172800", "3456000");
        return Long.valueOf(1).equals(reservation);
    }

    private long increment(String key, Duration ttl) {
        Long value = redis.opsForValue().increment(key);
        if (value == null) throw new IllegalStateException("카운터 응답 없음: " + key);
        if (value == 1L) redis.expire(key, ttl);
        return value;
    }
}
