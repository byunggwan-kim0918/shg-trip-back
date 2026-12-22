package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import com.shg.trip.shgtrip.global.exception.RateLimitedException;
import com.shg.trip.shgtrip.domain.planning.service.TravelPlannerService.JobState;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;

/** 작업의 저장 권한과 커밋 결과만 보존한다. 원문과 상담 내용은 저장하지 않는다. */
@Component
@RequiredArgsConstructor
class GenerationJobs {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final GenerationLimitProperties limits;

    record Outcome(String job, long owner, String state, Long itinerary, boolean guest, int used, boolean settled) {
        JobState availability() {
            return switch (state) {
                case "PENDING", "RUNNING" -> JobState.LIVE;
                case "DONE" -> itinerary != null ? JobState.COMPLETED : JobState.REMOVED;
                case "FAILED", "EXPIRED", "CANCELLED" -> JobState.FAILED;
                default -> JobState.UNKNOWN;
            };
        }

        boolean done() { return state.equals("DONE"); }
        boolean live() { return availability() == JobState.LIVE; }
    }

    // 같은 사용자에 대해 마지막으로 확인한 미사용 요청 하나만 보존한다.
    @Transactional
    public String issue(GenerationRequester caller, ItineraryGenerateRequest request) {
        lockCaller(caller);
        UUID epoch = window(true);
        requireBalance(caller);
        String key = UUID.randomUUID().toString();
        db.update("""
                insert into generation_permits(user_id,request_key,fingerprint,epoch,expires_at)
                values (?,?,?,?,clock_timestamp()+interval '10 minutes')
                on conflict(user_id) do update set request_key=excluded.request_key,
                    fingerprint=excluded.fingerprint,epoch=excluded.epoch,expires_at=excluded.expires_at
                """, caller.userId(), hash(key.getBytes(StandardCharsets.US_ASCII)), fingerprint(request), epoch);
        return key;
    }

    private void lockCaller(GenerationRequester caller) {
        var matches = db.query("""
                select id from users where id=? and status='ACTIVE' and merged_into_user_id is null
                    and (role='GUEST')=? for share
                """, (rs, n) -> rs.getLong(1), caller.userId(), caller.guest());
        if (matches.isEmpty()) throw keyConflict();
        db.query("select pg_advisory_xact_lock(?)", rs -> { }, -caller.userId());
    }

    private UUID window(boolean direct) {
        var epochs = db.query("""
                select epoch from generation_window where singleton
                  and (mode='OPEN' or (mode='CHAT' and not ?))
                  and exists (select 1 from pg_trigger where tgrelid='public.itineraries'::regclass
                      and tgname='generation_commit_fence' and tgenabled in ('A','O')
                      and tgfoid='public.generation_require_commit()'::regprocedure)
                  and exists (select 1 from pg_trigger where tgrelid='public.itineraries'::regclass
                      and tgname='generation_writer_fence' and tgenabled in ('A','O')
                      and tgfoid='public.generation_require_writer()'::regprocedure)
                  for share
                """, (rs, n) -> rs.getObject(1, UUID.class), direct);
        if (epochs.isEmpty()) throw new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT,
                "일정 생성 전환 중입니다. 기존 조건은 유지됩니다. 잠시 후 다시 확인해 주세요.");
        return epochs.getFirst();
    }

    private void requireBalance(GenerationRequester caller) {
        if (caller.guest() && !Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from generation_guest_usage where user_id=?)", Boolean.class, caller.userId()))) {
            throw new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT, "이전 비회원 사용 내역을 확인해야 합니다.");
        }
    }

    /** 선점 트랜잭션에서만 권한을 소비한다. 커밋 실패 시 권한도 함께 복구된다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void authorize(String job, GenerationRequester caller, boolean direct) {
        UUID epoch = window(direct);
        requireBalance(caller);
        UUID id = UUID.fromString(job);
        if (direct && db.update("""
                delete from generation_permits p using generation_jobs j
                 where j.job_id=? and j.state='PENDING' and j.user_id=? and p.user_id=j.user_id
                   and p.epoch=? and p.expires_at>clock_timestamp()
                   and p.request_key=j.request_key and p.fingerprint=j.fingerprint
                """, id, caller.userId(), epoch) != 1) throw keyConflict();
        requireOne(db.update("""
                update generation_jobs set write_epoch=? where job_id=? and user_id=? and state='PENDING'
                  and write_epoch is null and (request_key is not null)=?
                """, epoch, id, caller.userId(), direct));
    }

    private record Previous(String job, String fingerprint, String state, String key, boolean expired) {}

    @Transactional
    public String reserve(String job, GenerationRequester caller, String key, ItineraryGenerateRequest request) {
        var user = caller.userId();
        if (key == null && request.consultation() == null) throw keyConflict();
        String fingerprint = fingerprint(request);
        // 같은 사람의 입장 경쟁만 직렬화한다. 실행 중인 생성이나 외부 호출을 기다리지 않는다.
        lockCaller(caller);
        String token = key == null ? null : hash(key.getBytes(StandardCharsets.US_ASCII));
        // 회원 전환 시 일정만 이관된다. 동일 키 조회는 합쳐진 비회원까지, 취소와 비용은 원래 계정에 한정한다.
        var previous = db.query("""
                select job_id, fingerprint, state, request_key,
                       state in ('PENDING','RUNNING') and deadline<=statement_timestamp()
                  from generation_jobs j
                 where (user_id=? and (request_key=? or state='PENDING'
                     or (state='RUNNING' and (deadline<=statement_timestamp()
                         or (? and request_key is null and fingerprint=?)))))
                    or (guest and request_key=? and exists (
                        select 1 from users g where g.id=j.user_id and g.merged_into_user_id=?))
                 order by (request_key=?) desc nulls last, (user_id=?) desc, created_at desc, job_id
                 for update
                """, (rs,n) -> new Previous(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)),
                user, token, key == null, fingerprint, token, user, token, user);
        if (token != null && previous.stream().filter(row -> token.equals(row.key())).limit(2).count() > 1) {
            throw keyConflict();
        }
        for (var old : previous) {
            if (old.expired()) {
                db.update("update generation_jobs set state='EXPIRED' where job_id=?", UUID.fromString(old.job()));
                // 만료된 별도 작업의 멱등 키는 그대로 둔다.
                if (token == null || !token.equals(old.key())) continue;
            }
            if ((!old.expired() && old.state().equals("PENDING")) || !old.fingerprint().equals(fingerprint)) throw keyConflict();
            Outcome outcome = find(old.job());
            if (outcome != null && outcome.availability().reusable()) return old.job();
            if (outcome == null || outcome.availability() != JobState.FAILED) throw keyConflict();
            db.update("update generation_jobs set request_key=null where job_id=?", UUID.fromString(old.job()));
        }
        db.update("""
                insert into generation_jobs(job_id,user_id,guest,request_key,fingerprint,state,deadline)
                values (?,?,?,?,?,'PENDING',clock_timestamp()+interval '1 minute')
                """, UUID.fromString(job), user, caller.guest(), token, fingerprint);
        return null;
    }

    static BusinessException keyConflict() {
        return new BusinessException(ErrorCode.GENERATION_ALREADY_IN_PROGRESS,
                "이전 요청을 재실행할 수 없습니다. 결과를 확인하고 새 일정이 필요하면 직접 시작해 주세요.");
    }

    @Transactional
    public void activate(String job, long user, Integer previousUsage) {
        db.update("update generation_jobs set state='CANCELLED' where user_id=? and state='RUNNING'", user);
        if (previousUsage != null) {
            int used = db.queryForObject("""
                    update generation_guest_usage set used=greatest(used,?) where user_id=? returning used
                    """, Integer.class, previousUsage, user);
            if (used >= limits.guestTotal()) throw new RateLimitedException(ErrorCode.GENERATION_QUOTA_EXCEEDED, 86400);
        }
        requireOne(db.update("""
                update generation_jobs set state='RUNNING',deadline=clock_timestamp()+interval '12 minutes'
                 where job_id=? and user_id=? and state='PENDING' and deadline>clock_timestamp()
                """, UUID.fromString(job), user));
    }

    public boolean begin(String job, long owner) {
        int acquired = db.update("""
                update generation_jobs set started_at=clock_timestamp()
                 where job_id=? and user_id=? and state='RUNNING' and started_at is null
                   and deadline>clock_timestamp()
                """, UUID.fromString(job), owner);
        if (acquired == 1) return true;
        // 살아 있는 작업의 두 번째 실행기는 아무 것도 종료하면 안 된다.
        Outcome prior = find(job);
        if (prior != null && prior.owner() == owner && !prior.live() && !prior.done()) {
            throw new CancellationException("generation interrupted before execution");
        }
        return false;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void prepareSave(String job, long user) {
        var allowed = db.query("""
                select set_config('shg.generation_job',job_id::text,true)
                  from generation_jobs j join generation_window w on w.singleton and w.epoch=j.write_epoch
                 where j.job_id=? and j.user_id=? and j.state='RUNNING' and j.started_at is not null
                   and j.deadline>clock_timestamp() and (w.mode='OPEN' or (w.mode='CHAT' and j.request_key is null))
                 for share of w
                """, (r,n) -> r.getString(1), UUID.fromString(job), user);
        requireOne(allowed.size());
    }

    /** 일정과 같은 트랜잭션의 마지막 쓰기다. 다른 작업의 취소·만료가 먼저 커밋되면 일정도 롤백한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void saved(String job, long user, long itinerary) {
        var guests = db.query("""
                update generation_jobs set state='DONE',itinerary_id=?
                 where job_id=? and user_id=? and state='RUNNING' and started_at is not null and deadline>clock_timestamp()
                 returning guest
                """, (rs,n) -> rs.getBoolean(1), itinerary, UUID.fromString(job), user);
        requireOne(guests.size());
        if (guests.getFirst()) {
            requireOne(db.update("update generation_guest_usage set used=used+1 where user_id=? and used<?",
                    user, limits.guestTotal()));
        }
    }

    private static void requireOne(int count) {
        if (count != 1) throw new CancellationException("generation no longer active");
    }

    boolean visible(long itinerary, long user) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from itineraries where id=? and user_id=? and deleted_at is null)
                """, Boolean.class, itinerary, user));
    }

    public Outcome find(String job) {
        UUID id;
        try {
            if (job == null || job.length() != 36) return null;
            id = UUID.fromString(job);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        return db.query("""
                select j.user_id, case when j.state in ('PENDING','RUNNING') and j.deadline<=clock_timestamp()
                     then 'EXPIRED' else j.state end, i.id, j.guest, coalesce(u.used,0), j.settled
                  from generation_jobs j left join itineraries i on i.id=j.itinerary_id and i.deleted_at is null
                       and (i.user_id=j.user_id or (j.guest and exists(
                           select 1 from users g where g.id=j.user_id and g.merged_into_user_id=i.user_id)))
                  left join generation_guest_usage u on j.guest and j.user_id=u.user_id
                 where j.job_id=?
                """, (rs,n) -> new Outcome(job, rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class),
                        rs.getBoolean(4), rs.getInt(5), rs.getBoolean(6)), id).stream().findFirst().orElse(null);
    }

    public List<String> cancelActive(long user) {
        return db.query("""
                update generation_jobs set state='CANCELLED' where user_id=? and state in ('PENDING','RUNNING')
                returning job_id
                """, (rs,n) -> rs.getString(1), user);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(String job) {
        db.update("""
                update generation_jobs set state=case when deadline<=clock_timestamp() then 'EXPIRED' else 'FAILED' end
                 where job_id=? and state in ('PENDING','RUNNING')
                """, UUID.fromString(job));
    }

    public void settled(String job) {
        db.update("update generation_jobs set settled=true where job_id=? and state not in ('PENDING','RUNNING')",
                UUID.fromString(job));
    }

    public GenerationAdmission.GuestUsage usage(long user) {
        return db.query("""
                select used, exists(select 1 from generation_jobs j where j.user_id=u.user_id
                    and j.state='RUNNING' and j.guest and j.deadline>clock_timestamp())
                from generation_guest_usage u where u.user_id=?
                """, (r,n) -> new GenerationAdmission.GuestUsage(r.getInt(1), r.getBoolean(2)?1:0, limits.guestTotal()),
                user).stream().findFirst().orElse(null);
    }

    public List<String> pendingSettlements() {
        db.update("""
                delete from generation_permits where user_id in
                    (select user_id from generation_permits where expires_at<=statement_timestamp()
                     order by expires_at limit 256 for update skip locked)
                """);
        db.update("""
                update generation_jobs set state='EXPIRED' where job_id in (
                  select job_id from generation_jobs where state in ('PENDING','RUNNING') and deadline<=statement_timestamp()
                  order by deadline limit 64 for update skip locked)
                """);
        db.update("""
                delete from generation_jobs where job_id in (
                  select j.job_id from generation_jobs j
                   where j.settled and j.created_at<statement_timestamp()-interval '24 hours'
                     and not exists (
                         select 1 from trip_chat_sessions c where c.job_id=j.job_id::text
                         and c.status='CONFIRMED' and c.expires_at>=statement_timestamp())
                  order by j.created_at limit 256 for update of j skip locked)
                """);
        return db.queryForList("""
                select job_id::text from generation_jobs where not settled and state not in ('PENDING','RUNNING')
                 order by created_at limit 64
                """, String.class);
    }

    private String fingerprint(ItineraryGenerateRequest request) {
        try {
            return hash(mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsBytes(new Object[]{request, request.revision(), request.consultation()}));
        } catch (JsonProcessingException malformed) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
