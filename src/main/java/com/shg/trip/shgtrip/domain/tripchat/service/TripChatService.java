package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.tripchat.model.SavedConsultation;
import com.shg.trip.shgtrip.domain.place.destination.Destination;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.ItineraryGenerateRequest;
import com.shg.trip.shgtrip.domain.planning.service.GenerationPolicyService;
import com.shg.trip.shgtrip.domain.planning.service.PlanningCountries;
import com.shg.trip.shgtrip.domain.planning.service.GenerationRequester;
import com.shg.trip.shgtrip.domain.planning.service.TravelPlannerService;
import com.shg.trip.shgtrip.domain.tripchat.dto.TripChatAnswerRequest;
import com.shg.trip.shgtrip.domain.tripchat.dto.TripChatResponse;
import com.shg.trip.shgtrip.domain.tripchat.entity.TripChatSession;
import com.shg.trip.shgtrip.domain.tripchat.entity.TripChatStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.ChatState;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftEvent;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;
import com.shg.trip.shgtrip.domain.tripchat.model.EventOp;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldSource;
import com.shg.trip.shgtrip.domain.tripchat.model.FieldStatus;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import com.shg.trip.shgtrip.domain.tripchat.model.OpenQuestion;
import com.shg.trip.shgtrip.domain.tripchat.model.PendingTurn;
import com.shg.trip.shgtrip.domain.tripchat.model.PlaceMatch;
import com.shg.trip.shgtrip.domain.tripchat.model.QuestionKind;
import com.shg.trip.shgtrip.domain.tripchat.model.Slot;
import com.shg.trip.shgtrip.domain.tripchat.model.Turn;
import com.shg.trip.shgtrip.domain.tripchat.repository.TripChatSessionRepository;
import com.shg.trip.shgtrip.domain.user.service.ActiveUserGuard;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 대화형 여행 입력. 답 하나마다 상태를 읽고, 필요하면 Haiku로 해석하고, 코드 정책으로 다음 질문을 정해 저장한다.
 * Haiku 호출과 장소 검색은 트랜잭션 밖에서 하고, 그동안 세션에 처리 중 표시를 남겨 같은 답이 두 번 해석되거나
 * 늦게 끝난 해석이 그 사이 바뀐 상태를 덮어쓰지 않게 한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TripChatService {

    public static final String EXTRA_QUESTION_ID = "extra";
    public static final String FIX_PREFIX = "fix:";
    private static final String CONFIRM_TURN = "__confirm";
    private static final Duration SESSION_TTL = Duration.ofDays(14);
    /** 해석 호출 상한(요청 10초 × 2회 + 대기)보다 길게 둔다. 이보다 오래된 표시는 서버가 죽어 남은 것으로 본다. */
    /** 해석이 가장 오래 걸리는 시간보다 길어야 처리 중인 턴에 같은 답이 겹쳐 들어오지 않는다. */
    static final String UNRESOLVED_NOTE_PREFIX = "확인 못 한 요청: ";
    private static final Duration PENDING_STALE = TripChatInterpreter.LONGEST_CALL.plusSeconds(15);
    static final int MAX_HAIKU_PER_SESSION = 20;
    /** 수정·버튼 답을 반복해도 상태 JSON이 끝없이 커지지 않게 막는다. */
    static final int MAX_TURNS = 80;

    private final TripChatSessionRepository repository;
    private final TripChatInterpreter interpreter;
    private final PlaceMatcher placeMatcher;
    private final GenerationPolicyService generationPolicyService;
    private final TravelPlannerService travelPlannerService;
    private final ActiveUserGuard activeUserGuard;
    private final Validator validator;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final PlanningCountries planningCountries;
    private final DestinationCandidates destinationCandidates;
    private final DestinationRecommender recommender;

    private final SavedTripFollowUp followUps;

    public TripChatResponse continueItinerary(Long userId, Long itineraryId) {
        return inTx(() -> {
            activeUserGuard.lockActive(userId);
            var itinerary = followUps.owned(userId, itineraryId);
            var conditions = followUps.conditions(itinerary);
            var active = repository.findActive(userId);
            String key = "itinerary:" + itineraryId + ":" + itinerary.getVersion();
            if (active.isPresent()) {
                var other = active.get();
                if (other.getStatus() != TripChatStatus.CONFIRMED && other.getExpiresAt().isAfter(now())) {
                    ChatState current = readOrConflict(other);
                    var source = current.getSavedTrip();
                    if (source != null && source.itineraryId() == itineraryId) {
                        if (source.version() == itinerary.getVersion()) return view(other, current);
                        throw new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT,
                                "상담 중 원본 일정이 바뀌었어요. 진행 중인 상담을 종료한 뒤 최신 일정에서 다시 열어 주세요.");
                    }
                    if (!untouchedStart(other, current)) {
                        throw new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT, "진행 중인 다른 상담을 먼저 마쳐 주세요.");
                    }
                }
                other.archive();
                repository.flush();
            }
            ChatState st = conditions == null ? readOrConflict(followUps.originalChat(itinerary)) : conditions.resume();
            st.setMatchSignature(PlaceMatcher.signature(DraftFolder.fold(st.getEvents())));
            st.setSavedTrip(followUps.snapshot(itinerary, st.getSavedTrip()));
            st.setPending(null);
            st.setResume(null);
            st.setOpenQuestion(null);
            st.setConfirmedVersion(null);
            st.setHaikuCalls(0);
            st.getTurns().clear();
            var encoded = write(st);
            var expiry = now().plus(SESSION_TTL);
            var session = TripChatSession.start(userId, key, encoded, expiry);
            session.update(TripChatStatus.REVIEW, encoded, expiry);
            return view(repository.saveAndFlush(session), st);
        });
    }

    public TripChatResponse current(Long userId) {
        return inTx(() -> repository.findActive(userId).map(session -> {
            ChatState st = read(session);
            if (st == null || session.getExpiresAt().isBefore(now())) {
                session.archive();
                return null;
            }
            return view(session, st);
        }).orElse(null));
    }

    public TripChatResponse create(Long userId, String clientRequestId) {
        try {
            return inTx(() -> {
                // 탈퇴와 동시에 만들어진 대화가 탈퇴 계정에 원문을 남기지 않게 사용자 행을 잠근다.
                activeUserGuard.lockActive(userId);
                Optional<TripChatSession> active = repository.findActive(userId);
                if (active.isPresent() && active.get().getClientRequestId().equals(clientRequestId)) {
                    ChatState st = read(active.get());
                    if (st != null) return view(active.get(), st);
                }
                active.ifPresent(a -> {
                    a.archive();
                    repository.flush();
                });
                ChatState st = new ChatState();
                open(st, QuestionBank.base(Slot.CITY, DraftFolder.fold(List.of()), today(), null));
                TripChatSession session = repository.saveAndFlush(
                        TripChatSession.start(userId, clientRequestId, write(st), now().plus(SESSION_TTL)));
                return view(session, st);
            });
        } catch (DataIntegrityViolationException | BusinessException e) {
            if (e instanceof BusinessException be && be.getErrorCode() != ErrorCode.TRIP_CHAT_CONFLICT) throw be;
            // 다른 탭이 같은 순간 새 대화를 만들면 그쪽을 이어 쓴다.
            TripChatResponse existing = current(userId);
            if (existing != null) return existing;
            throw conflict();
        }
    }

    public void archiveCurrent(Long userId) {
        inTx(() -> {
            repository.findActive(userId).ifPresent(TripChatSession::archive);
            return null;
        });
    }

    /** 생성이 끝난 대화만 보관한다. 그 사이 다른 탭에서 시작한 새 대화는 건드리지 않는다. */
    public void archive(Long userId, UUID id) {
        inTx(() -> {
            repository.findByIdAndUserId(id, userId).filter(TripChatSession::isActive)
                    .ifPresent(TripChatSession::archive);
            return null;
        });
    }

    public TripChatResponse answer(Long userId, UUID id, TripChatAnswerRequest req) {
        String text = req.text() == null ? null : req.text().strip();
        boolean free = "text".equals(req.kind());
        if (free && (text == null || text.isEmpty())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "답변을 입력해주세요.");
        }
        int abuseCount = free ? generationPolicyService.checkTripChatAllowed(userId) : 0;

        Prepared prepared = inTx(() -> {
            TripChatSession session = loadActive(userId, id);
            ChatState st = readOrConflict(session);
            if (st.hasTurn(req.clientTurnId())) return Prepared.done(view(session, st));
            ensureNotPending(st);
            if (st.getTurns().size() >= MAX_TURNS) {
                throw new BusinessException(ErrorCode.TRIP_CHAT_RATE_LIMITED,
                        "대화가 길어져 더 받을 수 없어요. 확인 화면에서 마무리하거나 새로 시작해 주세요.");
            }
            OpenQuestion question = resolveQuestion(session, st, req.questionId());
            if (!free) {
                applyButton(session, st, question, req.kind(), req.clientTurnId());
                return Prepared.done(view(session, st));
            }
            Set<String> accepted = TripFeasibilityQuestions.accept(DraftFolder.fold(st.getEvents()), question, text);
            if (!accepted.isEmpty()) {
                st.getAcceptedFeasibilityKeys().addAll(accepted);
                recordTurn(st, question, text, "text", req.clientTurnId());
                advance(session, st, question, null, "text", false, null);
                return Prepared.done(view(session, st));
            }
            // 생성에 꼭 필요한 정보의 보완 답은 상한에서 뺀다. 막히면 대화를 끝낼 수 없다.
            if (st.getHaikuCalls() >= MAX_HAIKU_PER_SESSION && question.kind() != QuestionKind.FIX) {
                addNote(st, text, text);
                recordTurn(st, question, text, "text", req.clientTurnId());
                st.setOpenQuestion(null);
                save(session, TripChatStatus.REVIEW, st);
                return Prepared.done(view(session, st));
            }
            String context = TripChatContext.build(DraftFolder.fold(st.getEvents()), st, question, today(),
                    abuseCount, GenerationPolicyService.MAX_TRIP_CHAT_ABUSE);
            st.setPending(new PendingTurn(req.clientTurnId(), text, now()));
            save(session, session.getStatus(), st);
            var fix = (FIX_PREFIX + "visit_time").equals(question.id())
                    ? TimedVisitFix.pending(DraftFolder.fold(st.getEvents()), st.getMatches()) : null;
            return new Prepared(null, question, context, session.getState(), st.getPending(),
                    fix == null ? null : fix.structuredAnswer(text));
        });
        if (prepared.view() != null) return fillRecommendation(userId, id, prepared.view());

        TripChatInterpreter.Result result;
        try {
            result = prepared.direct() == null ? interpreter.interpret(prepared.context(), text)
                    : new TripChatInterpreter.Result(prepared.direct(), new TripChatInterpreter.Usage(0, 0, 0, 0));
        } catch (RuntimeException e) {
            releasePending(userId, id, prepared.pending(),
                    e instanceof TripChatInterpreter.InterpretException ie && ie.answeredButTruncated());
            log.warn("대화 턴 실패 session={} q={}:{} 원인={}", id, prepared.question().slot(),
                    prepared.question().kind(), e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.TRIP_CHAT_UNAVAILABLE);
        }
        rejectIfNotUsable(userId, id, prepared.pending(), prepared.question(), result.interpretation());
        if ((FIX_PREFIX + "visit_time").equals(prepared.question().id())
                && TimedVisitFix.needsClearerAnswer(result.interpretation(), text)) {
            releasePending(userId, id, prepared.pending(), prepared.direct() == null);
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "방문 장소·시각을 구분하지 못했어요. ‘장소명 | YYYY-MM-DD | HH:mm | 체류시간(분)’으로 알려주세요.");
        }
        Matches matches = previewMatches(prepared, text, result.interpretation());

        TripChatResponse applied;
        try {
            applied = inTx(() -> {
                TripChatSession session = loadActive(userId, id);
                ChatState st = readOrConflict(session);
                PendingTurn pending = st.getPending();
                if (!sameAttempt(pending, prepared.pending())) throw conflict();
                st.setPending(null);
                if (prepared.direct() == null) st.setHaikuCalls(st.getHaikuCalls() + 1);
                List<DraftEvent> events = appendEvents(st, prepared.question(), text, result.interpretation());
                boolean datesTouched = prepared.question().slot() == Slot.DATES
                        || events.stream().anyMatch(e -> e.slot() == Slot.DATES);
                recordTurn(st, prepared.question(), text, "text", req.clientTurnId());
                advance(session, st, prepared.question(), result.interpretation(), "text", datesTouched, matches);
                TripChatInterpreter.Usage u = result.usage();
                log.info("대화 턴 session={} q={}:{} haiku={} in={} out={} cacheRead={} ms={} 결과={}", id,
                        prepared.question().slot(), prepared.question().kind(), prepared.direct() == null ? 1 : 0, u.inputTokens(), u.outputTokens(),
                        u.cacheReadTokens(), u.millis(), result.interpretation().isAnswer() ? events.size() + "건"
                                : result.interpretation().kind());
                return view(session, st);
            });
        } catch (RuntimeException e) {
            // 반영이 실패해도 처리 중 표시는 지워야 같은 답을 다시 보낼 수 있다.
            releasePending(userId, id, prepared.pending(), prepared.direct() == null);
            if (e instanceof BusinessException be) throw be;
            log.warn("대화 턴 반영 실패 session={}: {}", id, e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.TRIP_CHAT_UNAVAILABLE);
        }
        return fillRecommendation(userId, id, applied);
    }

    /** 욕설은 답을 남기지 않고 경고하다 기준 횟수에서 잠근다. 확인 화면의 여행 답 아닌 말은 다시 물을 질문이 없어 모델 문장을 돌려준다. */
    private void rejectIfNotUsable(Long userId, UUID id, PendingTurn pending, OpenQuestion question, Interpretation it) {
        boolean onReview = question.kind() == QuestionKind.EXTRA || question.kind() == QuestionKind.FIX;
        if (!it.isAbusive() && (it.isAnswer() || !onReview)) return;
        releasePending(userId, id, pending, true);
        String reply = NextStepPolicy.reply(it);
        if (!it.isAbusive()) {
            throw reply != null ? new BusinessException(ErrorCode.TRIP_CHAT_NOT_UNDERSTOOD, reply)
                    : new BusinessException(ErrorCode.TRIP_CHAT_NOT_UNDERSTOOD);
        }
        int strikes = generationPolicyService.recordTripChatAbuse(userId, pending.clientTurnId());
        log.info("대화 부적절 표현 session={} user={} 누적={}", id, userId, strikes);
        if (strikes >= GenerationPolicyService.MAX_TRIP_CHAT_ABUSE) throw new BusinessException(ErrorCode.TRIP_CHAT_LOCKED);
        throw reply != null ? new BusinessException(ErrorCode.TRIP_CHAT_INAPPROPRIATE, reply)
                : new BusinessException(ErrorCode.TRIP_CHAT_INAPPROPRIATE);
    }

    public TripChatResponse edit(Long userId, UUID id, long expectedVersion, Slot slot) {
        if (slot == null) throw new BusinessException(ErrorCode.INVALID_INPUT);
        return inTx(() -> {
            TripChatSession session = loadActive(userId, id);
            checkVersion(session, expectedVersion);
            ChatState st = readOrConflict(session);
            ensureNotPending(st);
            Draft draft = DraftFolder.fold(st.getEvents());
            String prefill = draft.latestRaw(slot).orElseGet(() -> lastAnswer(st, slot));
            boolean fromReview = session.getStatus() != TripChatStatus.ASKING;
            OpenQuestion current = st.getOpenQuestion();
            if (current == null || current.kind() != QuestionKind.EDIT) st.setResume(current);
            st.setOpenQuestion(QuestionBank.edit(slot, draft, today(), prefill, fromReview));
            save(session, TripChatStatus.ASKING, st);
            return view(session, st);
        });
    }

    public TripChatResponse cancelEdit(Long userId, UUID id, long expectedVersion) {
        return inTx(() -> {
            TripChatSession session = loadActive(userId, id);
            checkVersion(session, expectedVersion);
            ChatState st = readOrConflict(session);
            ensureNotPending(st);
            OpenQuestion editing = st.getOpenQuestion();
            if (editing == null || editing.kind() != QuestionKind.EDIT) return view(session, st);
            OpenQuestion resume = st.getResume();
            st.setResume(null);
            if (editing.returnToReview()) {
                st.setOpenQuestion(null);
                save(session, TripChatStatus.REVIEW, st);
            } else if (resume != null) {
                st.setOpenQuestion(resume);
                save(session, TripChatStatus.ASKING, st);
            } else {
                advance(session, st, editing, null, "unknown", false, null);
            }
            return view(session, st);
        });
    }

    public record Issue(String id, String code, String slot, String text, String action, boolean blocking) {}
    public record Failure(String jobId, long chatVersion, String errorCode, String message, List<Issue> issues) {}

    public Failure failure(Long userId, UUID id, String jobId, long expectedVersion) {
        return inTx(() -> failure(loadActive(userId, id), userId, jobId, expectedVersion));
    }

    private Failure failure(TripChatSession session, Long userId, String jobId, long expectedVersion) {
        checkVersion(session, expectedVersion);
        if (jobId == null || !jobId.equals(session.getJobId()) || session.getStatus() != TripChatStatus.CONFIRMED) {
            throw conflict();
        }
        var state = readOrConflict(session);
        ensureNotPending(state);
        var error = travelPlannerService.failure(jobId, userId);
        if (error == null) return null;
        Draft draft = DraftFolder.fold(state.getEvents());
        List<Issue> issues = new java.util.ArrayList<>();
        for (var problem : error.issues()) {
            // 교통편의 목적지와 사용자의 방문 요구가 같은 이름이어도 별개의 사유다.
            if (!problem.condition() || problem.text() == null || problem.text().isBlank()) {
                issues.add(new Issue("review-" + issues.size(), problem.code(), null,
                        problem.text() == null ? "" : problem.text(), "REVIEW", problem.blocking()));
                continue;
            }
            List<Issue> exact = new java.util.ArrayList<>();
            for (DraftField field : Draft.WISH_FIELDS) {
                for (var item : draft.items(field)) {
                    if (item.source() != FieldSource.USER
                            || !problem.text().equals(item.text()) && !problem.text().equals(item.requiredText())) continue;
                    String condition = field.name() + "-" + item.seq();
                    boolean single = item.requiredText() == null || !item.requiredText().contains(" / ");
                    exact.add(new Issue(condition, problem.code(), field.slot().name(), item.text(),
                            single ? "REMOVE" : "REVIEW", problem.blocking()));
                }
            }
            issues.add(exact.size() == 1 ? exact.getFirst() : new Issue("review-" + issues.size(),
                    problem.code(), null, problem.text(), "REVIEW", problem.blocking()));
        }
        return new Failure(jobId, expectedVersion, error.errorCode(), error.message(), List.copyOf(issues));
    }

    public TripChatResponse removeCondition(Long userId, UUID id, String jobId, long version, String conditionId) {
        return inTx(() -> {
            TripChatSession session = loadActive(userId, id);
            Failure failure = failure(session, userId, jobId, version);
            if (failure == null) throw conflict();
            var issue = failure.issues().stream().filter(i -> i.id().equals(conditionId) && i.action().equals("REMOVE"))
                    .findFirst().orElseThrow(TripChatService::conflict);
            ChatState st = readOrConflict(session);
            Draft draft = DraftFolder.fold(st.getEvents());
            DraftField field = DraftField.valueOf(issue.id().split("-", 2)[0]);
            st.getEvents().add(new DraftEvent(st.nextSeq(), field.slot(), field, EventOp.REMOVE,
                    issue.text(), FieldStatus.KNOWN, FieldSource.USER, issue.text(), null, null));
            Draft changed = DraftFolder.fold(st.getEvents());
            // 자연어 철회는 다른 항목의 사본도 걷어낼 수 있다. 단건 API에서는 다른 변경이 있으면 저장하지 않는다.
            for (DraftField f : Draft.WISH_FIELDS) {
                var expected = draft.items(f).stream()
                        .filter(it -> !(f.name() + "-" + it.seq()).equals(conditionId)).toList();
                if (!changed.items(f).equals(expected)) throw conflict();
            }
            st.getMatches().remove(PlaceMatcher.key(field, issue.text()));
            st.setConfirmedVersion(null);
            save(session, TripChatStatus.REVIEW, st);
            return view(session, st);
        });
    }

    /**
     * 확인한 조건으로 기존 생성 작업을 시작한다. 같은 버전으로 다시 오면(중복 클릭·다른 탭) 같은 작업을 돌려준다.
     */
    public TripChatResponse confirm(GenerationRequester requester, UUID id, long expectedVersion) {
        Long userId = requester.userId();
        Confirming c = inTx(() -> {
            TripChatSession session = loadActive(userId, id);
            ChatState st = readOrConflict(session);
            if (session.getStatus() == TripChatStatus.CONFIRMED) {
                boolean current = Long.valueOf(expectedVersion).equals(session.getVersion());
                if (!current && !Long.valueOf(expectedVersion).equals(st.getConfirmedVersion())) throw conflict();
                var state = travelPlannerService.availability(session.getJobId(), userId);
                if (state.reusable()) return Confirming.done(view(session, st, state));
                if (state != TravelPlannerService.JobState.FAILED) {
                    // 이전 클릭은 생성을 시작할 권한이 없다. 확인 화면 전환을 먼저 커밋한다.
                    ensureNotPending(st);
                    st.setConfirmedVersion(null);
                    session.update(TripChatStatus.REVIEW, write(st), session.getExpiresAt());
                    return null;
                }
                // 실패를 확인하고 최신 화면에서 다시 누른 경우에만 아래 입장 절차를 밟는다.
            }
            checkVersion(session, expectedVersion);
            ensureNotPending(st);
            if (session.getStatus() == TripChatStatus.ASKING) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "대화를 마친 뒤 확인 화면에서 만들 수 있어요.");
            }
            Draft draft = DraftFolder.fold(st.getEvents());
            Optional<String> closed = closedDestination(draft);
            if (closed.isPresent()) throw new BusinessException(ErrorCode.VALIDATION_FAILED, closed.get());
            TripRequestMapper.Result mapping = TripRequestMapper.map(draft, st.getMatches(), today(), st.getAcceptedFeasibilityKeys());
            if (!mapping.ready()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, mapping.blockers().get(0).description());
            }
            var live = SavedConsultation.from(draft, st);
            if (st.getSavedTrip() != null) {
                live = followUps.reuse(userId, st.getSavedTrip(), live, mapping.request().startDate(), mapping.request().endDate());
            }
            var request = mapping.request().fromConsultation(st.getSavedTrip(), live);
            Set<ConstraintViolation<ItineraryGenerateRequest>> violations = validator.validate(request);
            if (!violations.isEmpty()) {
                ConstraintViolation<ItineraryGenerateRequest> v = violations.iterator().next();
                log.warn("대화 생성 요청 검증 실패 session={} field={} message={}", id, v.getPropertyPath(), v.getMessage());
                throw new BusinessException(ErrorCode.INVALID_INPUT, v.getMessage());
            }
            st.setPending(new PendingTurn(CONFIRM_TURN, null, now()));
            save(session, session.getStatus(), st);
            return new Confirming(null, request, st.getPending());
        });
        if (c == null) throw conflict();
        if (c.view() != null) return c.view();

        try {
            return inTx(() -> {
                activeUserGuard.lockActive(userId);
                TripChatSession session = loadActive(userId, id);
                ChatState st = readOrConflict(session);
                if (!sameAttempt(st.getPending(), c.pending()) || session.getVersion() != expectedVersion + 1) {
                    throw conflict();
                }
                String jobId = travelPlannerService.startGeneration(c.request(), requester).jobId();
                st.setPending(null);
                st.setConfirmedVersion(expectedVersion);
                session.confirm(jobId, write(st), now());
                repository.saveAndFlush(session);
                return view(session, st, TravelPlannerService.JobState.LIVE);
            });
        } catch (RuntimeException e) {
            releasePending(userId, id, c.pending(), false);
            throw e;
        }
    }

    private void applyButton(TripChatSession session, ChatState st, OpenQuestion q, String kind, String clientTurnId) {
        boolean unknown = "unknown".equals(kind) && OpenQuestion.TOOL_UNKNOWN.equals(q.tool());
        boolean none = "none".equals(kind) && OpenQuestion.TOOL_NONE.equals(q.tool());
        if (!unknown && !none) throw new BusinessException(ErrorCode.INVALID_INPUT);
        if (q.kind() == QuestionKind.EDIT) clearSlot(st, q.slot());
        String label = unknown ? "아직 모르겠어요" : "정해둔 건 없어요";
        st.getEvents().add(DraftEvent.slotOutcome(st.nextSeq(), q.slot(),
                unknown ? FieldStatus.UNDECIDED : FieldStatus.NONE, label));
        recordTurn(st, q, label, kind, clientTurnId);
        advance(session, st, q, null, kind, false, null);
        log.info("대화 턴 session={} q={}:{} haiku=0 결과={}", session.getId(), q.slot(), q.kind(), kind);
    }

    /** 첫 질문만 보여 준 일반 상담만 같은 소유자의 일정 상담에 자리를 내준다. */
    private static boolean untouchedStart(TripChatSession session, ChatState state) {
        OpenQuestion q = state.getOpenQuestion();
        return session.getStatus() == TripChatStatus.ASKING && session.getJobId() == null
                && session.getClientRequestId() != null && !session.getClientRequestId().startsWith("itinerary:")
                && q != null && q.kind() == QuestionKind.BASE && q.slot() == Slot.CITY
                && state.getSavedTrip() == null && state.getConfirmedVersion() == null
                && state.getPending() == null && state.getResume() == null && state.getHaikuCalls() == 0
                && state.getSeq() == 0 && state.getTurns().isEmpty() && state.getEvents().isEmpty()
                && state.getMatches().isEmpty() && state.getMatchSuggestions().isEmpty()
                && state.getAcceptedFeasibilityKeys().isEmpty();
    }

    /** 검증한 변경안에만 의존하는 종속 조건을 먼저 정리하고 같은 변경안을 기록한다. */
    private static List<DraftEvent> appendEvents(ChatState st, OpenQuestion q, String text, Interpretation it) {
        if (!it.isAnswer()) return List.of();
        it = TimedVisitFix.preserveFixedVisit(st.getSavedTrip(), text, it);
        AtomicLong probeSeq = new AtomicLong();
        Draft previous = DraftFolder.fold(st.getEvents());
        List<DraftEvent> probe = UpdateSanitizer.toEvents(it, q.slot(), text, probeSeq::incrementAndGet, previous);
        if (changesDestination(previous, probe)) clearLayout(st);
        if (q.kind() == QuestionKind.EDIT && probe.stream().anyMatch(e -> e.slot() == q.slot())) {
            // 취향과 추가 조건은 개별 필드의 추가·삭제·초기화만 반영한다.
            boolean exactDate = probe.stream().anyMatch(e -> e.field() == DraftField.START_DATE || e.field() == DraftField.END_DATE);
            if (q.slot() == Slot.DATES && exactDate) {
                st.getEvents().add(DraftEvent.clearField(st.nextSeq(), DraftField.DATE_APPROX));
                if (probe.stream().anyMatch(e -> e.field() == DraftField.START_DATE)
                        && probe.stream().anyMatch(e -> e.field() == DraftField.END_DATE)) {
                    st.getEvents().add(DraftEvent.clearField(st.nextSeq(), DraftField.NIGHTS));
                }
            } else if (q.slot() == Slot.ANCHORS) {
                // 숙소·필수 장소·예약은 같은 질문에 속한다. 한 항목의 수정이 나머지를 삭제하면 안 된다.
                if (probe.stream().anyMatch(e -> e.field() == DraftField.LODGING_STATE && e.op() == EventOp.SET
                        && "none".equals(e.value()))) {
                    st.getEvents().add(DraftEvent.clearField(st.nextSeq(), DraftField.LODGING));
                }
            }
        }
        List<DraftEvent> events = probe.stream().map(e -> new DraftEvent(st.nextSeq(), e.slot(), e.field(),
                e.op(), e.value(), e.status(), e.source(), e.raw(), e.date(), e.time(), e.latestTime(),
                e.durationMinutes())).toList();
        st.getEvents().addAll(events);
        if (st.getSavedTrip() != null && events.stream().anyMatch(e -> e.field() == DraftField.MUST_VISIT
                && (e.op() == EventOp.REMOVE || e.op() == EventOp.CLEAR))) {
            var released = matchedVisits(previous, st);
            released.removeAll(matchedVisits(DraftFolder.fold(st.getEvents()), st));
            st.setSavedTrip(st.getSavedTrip().release(released));
        }
        return events;
    }

    private static Set<Long> matchedVisits(Draft draft, ChatState st) {
        Set<Long> ids = new java.util.HashSet<>();
        for (var item : draft.items(DraftField.MUST_VISIT)) {
            var match = st.getMatches().get(PlaceMatcher.key(DraftField.MUST_VISIT, item.text()));
            if (match != null && match.placeId() != null) ids.add(match.placeId());
        }
        return ids;
    }

    /**
     * 반영 후 상태의 장소 이름을 트랜잭션 밖에서 DB에 맞춰 둔다. 반영 트랜잭션 안에서 조회하다 실패하면
     * 그 트랜잭션 전체가 롤백 전용이 돼 답이 버려진다.
     */
    private Matches previewMatches(Prepared prepared, String text, Interpretation it) {
        try {
            ChatState preview = objectMapper.readValue(prepared.state(), ChatState.class);
            appendEvents(preview, prepared.question(), text, it);
            Draft draft = DraftFolder.fold(preview.getEvents());
            String signature = PlaceMatcher.signature(draft);
            if (signature.equals(preview.getMatchSignature())) return null;
            Map<String, PlaceMatch> matched = placeMatcher.match(draft);
            return new Matches(signature, matched, placeMatcher.suggestions(draft, matched));
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("대화 장소 매칭 건너뜀: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private void advance(TripChatSession session, ChatState st, OpenQuestion answered, Interpretation it,
                         String answerKind, boolean datesTouched, Matches matches) {
        Draft draft = DraftFolder.fold(st.getEvents());
        Optional<String> closed = closedDestination(draft);
        if (closed.isPresent()) {
            // 나머지 질문을 다 받고 확인 단계에서야 막히지 않게 여행지를 지우고 바로 다시 묻는다.
            clearSlot(st, Slot.CITY);
            clearLayout(st);
            st.setResume(null);
            open(st, QuestionBank.base(Slot.CITY, DraftFolder.fold(st.getEvents()), today(), closed.get()));
            save(session, TripChatStatus.ASKING, st);
            return;
        }
        if (matches != null && matches.signature().equals(PlaceMatcher.signature(draft))) {
            st.setMatches(new LinkedHashMap<>(matches.byKey()));
            st.setMatchSuggestions(new LinkedHashMap<>(matches.suggestions()));
            st.setMatchSignature(matches.signature());
        }
        // 맞춘 결과가 지금 상태의 것이면 이번 턴에 다시 맞추지 않았어도 쓴다. 못 찾은 곳 여럿을 한 턴에 하나씩 묻는다.
        boolean currentMatches = PlaceMatcher.signature(draft).equals(st.getMatchSignature());
        // 모델이 부딪힘을 되묻자고 했으면 그것을 먼저 묻는다(여행지를 바꾸자 앞 도시의 꼭 갈 곳이 남은 경우).
        boolean modelFirst = NextStepPolicy.modelAsksCritical(it);
        String country = planningCountries.countryOf(draft.value(DraftField.DESTINATION),
                TripRequestMapper.visitAreas(draft));
        Destination tripCity = placeMatcher.cityOf(PlaceMatcher.scope(draft)).orElse(null);
        OpenQuestion infeasible = modelFirst ? null : TripFeasibilityQuestions.next(draft,
                currentMatches ? st.getMatches() : null, currentMatches ? st.getMatchSuggestions() : null,
                st.getAskedKeys(), country, tripCity, name -> placeMatcher.areaOf(name, country),
                placeMatcher.gatewayOf(tripCity));
        if (infeasible != null) {
            st.setResume(null);
            open(st, infeasible);
            save(session, TripChatStatus.ASKING, st);
            return;
        }
        OpenQuestion undecided = modelFirst ? null : UndecidedSlots.followUp(st, draft, answered, today());
        if (undecided != null) {
            st.setResume(null);
            open(st, undecided);
            save(session, TripChatStatus.ASKING, st);
            return;
        }
        String picked = UndecidedSlots.pick(st, draft, answered, today(), () -> destinationCandidates.list().stream()
                .map(DestinationCandidates.Candidate::nameKo).toList());
        if (picked != null) draft = DraftFolder.fold(st.getEvents());
        // 대신 정했으면 방금 답이 여행 이야기가 아니었어도 같은 질문을 다시 열지 않는다.
        NextStepPolicy.Decision d = NextStepPolicy.decide(draft, st.getAskedKeys(), answered,
                picked != null ? null : it, answerKind, datesTouched, today());
        if (d.review() && it != null && it.isAnswer() && "text".equals(answerKind)
                && new ChangeEvidence(st.getTurns().getLast().answer()).ambiguousVisitRemoval(draft)) {
            d = new NextStepPolicy.Decision(QuestionBank.followUp(Slot.ANCHORS, "CRITICAL:remove_visit",
                    "기존 방문은 모두 유지했어요.", "어느 장소를 뺄까요?",
                    "제외할 장소의 이름을 알려 주세요.", "장소 이름과 제외 요청", List.of()));
        }
        if (picked != null && d.question() != null) d = new NextStepPolicy.Decision(d.question().withLead(picked));
        st.setResume(null);
        if (NextStepPolicy.conflictUnasked(it, d)) {
            String answer = st.getTurns().getLast().answer();
            addNote(st, unresolvedNote(it, answer), answer);
        }
        OpenQuestion flight = d.review() ? FlightTimesQuestion.next(draft, st.getAskedKeys(), country) : null;
        if (flight != null) {
            open(st, flight);
            save(session, TripChatStatus.ASKING, st);
            return;
        }
        if (d.review()) {
            st.setOpenQuestion(null);
            save(session, TripChatStatus.REVIEW, st);
        } else {
            open(st, d.question());
            save(session, TripChatStatus.ASKING, st);
        }
    }

    private record RecommendTarget(String questionId, Map<String, String> traveler) {}

    /**
     * 반영 뒤 열린 여행지 추천 질문({@link UndecidedSlots#followUp})에 추천지를 채운다. 모델 호출을 반영 트랜잭션 밖에서 해야 호출을 기다리는 동안 DB
     * 연결을 붙잡지 않는다. 그 사이 질문이 바뀌었으면 채우지 않는다.
     */
    private TripChatResponse fillRecommendation(Long userId, UUID id, TripChatResponse current) {
        RecommendTarget target = inTx(() -> {
            ChatState st = readOrConflict(loadActive(userId, id));
            OpenQuestion q = st.getOpenQuestion();
            if (!UndecidedSlots.awaitsRecommendation(q)) return null;
            return new RecommendTarget(q.id(), UndecidedSlots.travelerOf(DraftFolder.fold(st.getEvents())));
        });
        if (target == null) return current;
        DestinationRecommender.Recommendation rec;
        try {
            List<String> names = destinationCandidates.list().stream().map(DestinationCandidates.Candidate::nameKo)
                    .toList();
            rec = recommender.recommend(target.traveler(), names);
        } catch (RuntimeException e) {
            // 답은 이미 반영됐다. 추천을 못 채워도 여행자는 비어 있는 추천 질문에 직접 답할 수 있다.
            log.warn("여행지 추천 채우기 실패 session={}: {}", id, e.getClass().getSimpleName());
            return current;
        }
        return inTx(() -> {
            TripChatSession session = loadActive(userId, id);
            ChatState st = readOrConflict(session);
            OpenQuestion q = st.getOpenQuestion();
            if (q == null || !q.id().equals(target.questionId())) return view(session, st);
            if (rec.asked()) st.setHaikuCalls(st.getHaikuCalls() + 1);
            st.setOpenQuestion(UndecidedSlots.withRecommendation(q, rec));
            save(session, TripChatStatus.ASKING, st);
            return view(session, st);
        });
    }

    /** 같은 답의 다른 조건은 이미 기록됐으므로 메모에는 부딪힌 내용만 남긴다. */
    private static String unresolvedNote(Interpretation it, String answer) {
        String title = it.followUp().title();
        return UNRESOLVED_NOTE_PREFIX + (title == null || title.isBlank() ? answer : title.strip());
    }

    private static void addNote(ChatState st, String value, String raw) {
        st.getEvents().add(new DraftEvent(st.nextSeq(), Slot.EXTRAS, DraftField.NOTES, EventOp.ADD,
                TextNormalizer.cap(value, 60), FieldStatus.KNOWN, FieldSource.USER, raw, null, null));
    }

    private Optional<String> closedDestination(Draft draft) {
        return planningCountries.closedDestinationMessage(draft.value(DraftField.DESTINATION),
                TripRequestMapper.visitAreas(draft));
    }

    private static void clearSlot(ChatState st, Slot slot) {
        st.getEvents().add(DraftEvent.clearSlot(st.nextSeq(), slot));
        for (DraftField f : DraftField.values()) {
            if (f.slot() == slot) st.getEvents().add(DraftEvent.clearField(st.nextSeq(), f));
        }
    }

    /** 여행지 안의 지역 이름을 담는 항목. 여행지가 바뀐 뒤 남기면 앞 여행지의 숙박·이동 계획이 새 여행지에 적용된다. */
    static final Set<DraftField> LAYOUT_FIELDS = EnumSet.of(DraftField.VISIT_AREAS, DraftField.STAYS,
            DraftField.AREA_TRANSPORT);

    /** 새 답이 이미 정한 여행지를 다른 곳으로 바꾸면 true. 같은 여행지에 지역만 더한 답은 계획을 지우지 않는다. */
    static boolean changesDestination(Draft before, List<DraftEvent> incoming) {
        String was = before.value(DraftField.DESTINATION);
        if (was == null) return false;
        return incoming.stream().filter(e -> e.field() == DraftField.DESTINATION && e.op() == EventOp.SET)
                .anyMatch(e -> !TextNormalizer.key(e.value()).equals(TextNormalizer.key(was)));
    }

    private static void clearLayout(ChatState st) {
        LAYOUT_FIELDS.forEach(f -> st.getEvents().add(DraftEvent.clearField(st.nextSeq(), f)));
    }

    private void recordTurn(ChatState st, OpenQuestion q, String answer, String kind, String clientTurnId) {
        st.getTurns().add(new Turn(clientTurnId, q.id(), q.slot(), q.kind(), q.title(), answer, kind, now()));
    }

    private static void open(ChatState st, OpenQuestion q) {
        st.setOpenQuestion(q);
        if ((q.kind() == QuestionKind.BASE || q.kind() == QuestionKind.FOLLOW_UP) && q.askKey() != null) {
            st.getAskedKeys().add(q.askKey());
        }
    }

    /** 확인 화면에서는 "더 알려주고 싶은 게 있어요"와 생성에 필요한 보완 질문에도 답할 수 있다. */
    private OpenQuestion resolveQuestion(TripChatSession session, ChatState st, String questionId) {
        OpenQuestion open = st.getOpenQuestion();
        if (open != null && open.id().equals(questionId)) return open;
        if (session.getStatus() == TripChatStatus.ASKING) throw stale();
        if (EXTRA_QUESTION_ID.equals(questionId)) {
            return new OpenQuestion(EXTRA_QUESTION_ID, Slot.EXTRAS, QuestionKind.EXTRA, null,
                    "더 알려주고 싶은 게 있어요", null, null, List.of(), false, null, null, null, true);
        }
        if (questionId.startsWith(FIX_PREFIX)) {
            String key = questionId.substring(FIX_PREFIX.length());
            TripRequestMapper.Result mapping = TripRequestMapper.map(DraftFolder.fold(st.getEvents()),
                    st.getMatches(), today(), st.getAcceptedFeasibilityKeys());
            return mapping.blockers().stream().filter(b -> b.key().equals(key)).findFirst()
                    .map(b -> new OpenQuestion(questionId, b.slot(), QuestionKind.FIX, null, b.title(),
                            b.description(), b.placeholder(), b.examples(), true, null, FIX_PREFIX + b.key(),
                            null, true))
                    .orElseThrow(TripChatService::stale);
        }
        throw stale();
    }

    TripChatResponse view(TripChatSession session, ChatState st) {
        String job = session.getJobId();
        var state = session.getStatus() == TripChatStatus.CONFIRMED && job != null
                ? travelPlannerService.availability(job, session.getUserId())
                : TravelPlannerService.JobState.UNKNOWN;
        return view(session, st, state);
    }

    private TripChatResponse view(TripChatSession session, ChatState st, TravelPlannerService.JobState state) {
        LocalDate today = today();
        Draft draft = DraftFolder.fold(st.getEvents());
        TripRequestMapper.Result mapping = TripRequestMapper.map(draft, st.getMatches(), today, st.getAcceptedFeasibilityKeys());
        TripChatStatus status = session.getStatus();
        OpenQuestion q = status == TripChatStatus.ASKING ? st.getOpenQuestion() : null;

        List<TripChatResponse.Exchange> history = st.getTurns().stream()
                .map(t -> new TripChatResponse.Exchange(t.question(), t.answer())).toList();
        TripChatResponse.Exchange last = history.isEmpty() ? null : history.get(history.size() - 1);
        PendingTurn pending = freshPending(st);
        var summary = SummaryBuilder.build(draft, mapping, today);
        if (q != null && q.askKey() != null && q.askKey().startsWith("CRITICAL:")) {
            summary = new TripChatResponse.Summary(summary.rows(), summary.fixes(), false);
        }

        return new TripChatResponse(
                session.getId().toString(),
                session.getVersion() == null ? 0 : session.getVersion(),
                status.name(),
                q == null ? null : new TripChatResponse.Question(q.id(), q.slot().name(), q.kind().name(), q.lead(),
                        q.title(), q.description(), q.placeholder(), q.examples(), q.examplesOpen(), q.tool(),
                        q.prefill()),
                last,
                history,
                summary,
                back(st, q),
                pending == null ? null : pending.text(),
                state.reusable() ? session.getJobId() : null,
                state == TravelPlannerService.JobState.FAILED ? session.getJobId() : null,
                mapping.days(), pending != null && CONFIRM_TURN.equals(pending.clientTurnId()));
    }

    /** 기본 질문에서는 직전에 답한 항목을, 되묻기에서는 그 항목의 원래 질문을 다시 연다. */
    private static String back(ChatState st, OpenQuestion q) {
        if (q == null) return null;
        if (q.kind() == QuestionKind.EDIT) return "CANCEL";
        // 기타 항목을 다시 열면 알레르기·예산 같은 다른 조건까지 함께 지워진다.
        if (q.kind() == QuestionKind.FOLLOW_UP) return q.slot() == Slot.EXTRAS ? null : q.slot().name();
        for (int i = st.getTurns().size() - 1; i >= 0; i--) {
            Slot slot = st.getTurns().get(i).slot();
            if (slot != Slot.EXTRAS) return slot.name();
        }
        return null;
    }

    private static String lastAnswer(ChatState st, Slot slot) {
        for (int i = st.getTurns().size() - 1; i >= 0; i--) {
            Turn t = st.getTurns().get(i);
            if (t.slot() == slot && "text".equals(t.answerKind())) return t.answer();
        }
        return null;
    }

    private TripChatSession loadActive(Long userId, UUID id) {
        TripChatSession session = repository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "대화를 찾을 수 없어요."));
        if (!session.isActive() || session.getExpiresAt().isBefore(now())) throw conflict();
        return session;
    }

    /**
     * best-effort. 남은 표시는 PENDING_STALE이 지나면 무시된다.
     *
     * @param haikuAnswered 해석 응답을 받았으면 true. 답을 남기지 않는 턴도 세션당 호출 상한에 넣어야 상한이 듣는다.
     */
    private void releasePending(Long userId, UUID id, PendingTurn pending, boolean haikuAnswered) {
        try {
            inTx(() -> {
                repository.findByIdAndUserId(id, userId).ifPresent(session -> {
                    ChatState st = read(session);
                    if (st == null || !sameAttempt(st.getPending(), pending)) {
                        return;
                    }
                    st.setPending(null);
                    if (haikuAnswered) st.setHaikuCalls(st.getHaikuCalls() + 1);
                    save(session, session.getStatus(), st);
                });
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("대화 처리 중 표시 해제 실패 session={}: {}", id, e.getClass().getSimpleName());
        }
    }

    // 시간 초과 후 같은 clientTurnId를 재사용해도 늦게 온 첫 응답이 새 시도를 끝내지 못하게 한다.
    static boolean sameAttempt(PendingTurn current, PendingTurn expected) {
        return current != null && current.clientTurnId().equals(expected.clientTurnId())
                && current.startedAt().isEqual(expected.startedAt());
    }

    private void ensureNotPending(ChatState st) {
        if (freshPending(st) != null) {
            throw new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT, "앞선 답변을 정리하고 있어요. 잠시만 기다려주세요.");
        }
        st.setPending(null);
    }

    private PendingTurn freshPending(ChatState st) {
        PendingTurn p = st.getPending();
        return p != null && p.startedAt().plus(PENDING_STALE).isAfter(now()) ? p : null;
    }

    private static void checkVersion(TripChatSession session, long expected) {
        if (session.getVersion() == null || session.getVersion() != expected) throw conflict();
    }

    private void save(TripChatSession session, TripChatStatus status, ChatState st) {
        session.update(status, write(st), now().plus(SESSION_TTL));
        repository.saveAndFlush(session);
    }

    /** 읽을 수 없는 상태면 충돌로 돌려보낸다. 다시 불러오면 current()가 보관하고 새로 시작하게 한다. */
    private ChatState readOrConflict(TripChatSession session) {
        ChatState st = read(session);
        if (st == null) throw conflict();
        return st;
    }

    /** 구조가 바뀐 이전 버전 상태는 null. 이어하지 않고 새로 시작하게 한다. */
    private ChatState read(TripChatSession session) {
        try {
            ChatState st = objectMapper.readValue(session.getState(), ChatState.class);
            return st.migrate() ? st : null;
        } catch (JsonProcessingException e) {
            log.warn("대화 상태 읽기 실패 session={}: {}", session.getId(), e.getClass().getSimpleName());
            return null;
        }
    }

    private String write(ChatState st) {
        try {
            return objectMapper.writeValueAsString(st);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("대화 상태 저장 실패", e);
        }
    }

    /** 동시 수정은 일정 편집 오류가 아니라 대화 충돌로 알린다. 프론트는 다시 불러온다. */
    private <T> T inTx(Supplier<T> work) {
        try {
            return transactionTemplate.execute(s -> work.get());
        } catch (ConcurrencyFailureException e) {
            throw conflict();
        }
    }

    private static BusinessException conflict() {
        return new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT);
    }

    private static BusinessException stale() {
        return new BusinessException(ErrorCode.TRIP_CHAT_CONFLICT, "질문이 바뀌었어요. 최신 내용으로 다시 불러올게요.");
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }

    /** @param suggestions 데이터에서 찾지 못한 꼭 갈 곳마다 비슷한 관광지 */
    private record Matches(String signature, Map<String, PlaceMatch> byKey, Map<String, String> suggestions) {}

    private record Prepared(TripChatResponse view, OpenQuestion question, String context, String state,
                            PendingTurn pending, Interpretation direct) {
        static Prepared done(TripChatResponse view) {
            return new Prepared(view, null, null, null, null, null);
        }
    }

    private record Confirming(TripChatResponse view, ItineraryGenerateRequest request, PendingTurn pending) {
        static Confirming done(TripChatResponse view) {
            return new Confirming(view, null, null);
        }
    }
}
