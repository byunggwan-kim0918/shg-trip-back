package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.planning.service.ExplicitWishScope;
import com.shg.trip.shgtrip.domain.tripchat.model.Draft;
import com.shg.trip.shgtrip.domain.tripchat.model.DraftField;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 모델이 인용한 부분은 대상 식별에만 쓴다. 변경 권한은 같은 답 전체에서 확인한다. */
final class ChangeEvidence {
    private final String[] clauses;

    ChangeEvidence(String answer) {
        clauses = CLAUSES.splitAsStream(answer).flatMap(SPLIT_COMMAND::splitAsStream)
                .map(String::strip).filter(s -> !s.isBlank()).toArray(String[]::new);
    }

    Draft.Item visitFollowUp(Draft previous) {
        if (previous == null || clauses.length != 1 || QUESTION.matcher(clauses[0]).find()
                || !previous.items(DraftField.BOOKED).isEmpty()) return null;
        var visits = previous.items(DraftField.MUST_VISIT);
        if (visits.size() != 1 || !ExplicitWishScope.visitFollowUp(clauses[0])) return null;
        var visit = visits.getFirst();
        String known = visit.requiredVisit();
        return known == null || known.contains(" / ") ? null : visit;
    }

    static boolean budgetPolicySupported(String value, String raw) {
        if (raw == null) return false;
        String evidence = TextNormalizer.key(raw);
        boolean flexible = evidence.matches(".*(가능하면|가급적|되도록|될수있으면|넘어도가|초과해도가).*");
        if ("cap".equals(value)) {
            return !flexible && evidence.matches(".*(상한|한도|최대|이하|이내|넘기지|넘기면안|초과하면안|초과금지).*");
        }
        return flexible || evidence.matches(".*(목표|희망|정도|안팎|대략|내외).*");
    }

    // 금액 천 단위 표기는 보존하고 서로 다른 명령의 근거를 합치지 않는다.
    private static final Pattern CLAUSES = Pattern.compile("[.!;；，\\n]+|,(?![0-9]{3})");
    private static final Pattern QUESTION = Pattern.compile("[?？]|(?:나요|까요|는지|된다면|하면|말아|하지\\s*마|않|아니|그대로)");
    private static final Pattern CHANGE = Pattern.compile("바꿔|바꿀|변경|옮겨|수정|정정|대신|말고");
    private static final Pattern WITHDRAWAL = Pattern.compile(
            "^(.+?)(?:빼|제외|삭제|취소|철회|없애|지워|말고|안가|안갈|방문은안할|방문을안할)"
                    + "(?:해|해줘|해주|해줄|할|합니다|했어|하자|하|줘|주|고|게|래|겠다|겠어|세요|요|니다){0,5}$");
    private static final Pattern VISIT_OBJECT = Pattern.compile(
            "(?:에|은|는|을|를|만)?(?:이제|더이상|아예)?(?:일정에서|이번(?:에는|(?:여행|일정)에서)?|가는)?(?:방문|관람|일정)?(?:은|는|을|를|만)?");

    private static final Pattern INFORMATION = Pattern.compile(
            "[?？]|(?:나요|까요|인지|는지|얼마|궁금|문의|알려|확인|입장[료권]|주소|요금|가격|비용|예약\\s*방법)");
    private static final Pattern REQUEST = Pattern.compile(
            "(?:방문|입장(?!료|권)|들르|들러|들를|넣어|가야|갈래|가고|가요|가자|추가|포함)");
    private static final Pattern NEGATIVE = Pattern.compile(
            "하지|할\\s*필요|지\\s*(?:마|말|않)|싫|안\\s*(?:할|가|갈)|취소|철회|제외|삭제|빼|예를\\s*들");
    private static final Pattern SPLIT_COMMAND = Pattern.compile(
            "(?<=지\\s말고|지말고|취소하고|철회하고|제외하고|그대로\\s두고|빼고|변경하고|수정하고)\\s++(?!싶|있|없|말|않)");
    private static final Pattern OMITTED = Pattern.compile("^(?:거기|그곳)(?:은|는|에)?\\s*");

    private static final Pattern DIRECT_ADD = Pattern.compile(
            "^(?:다시\\s+)?(.{2,50}?)(?:을|를|도|만|은|는)\\s*(?:꼭\\s*)?(?:넣어|추가해|포함해)\\s*(?:줘|주세요|줘요|주십시오)$");

    String explicitAddition() {
        if (clauses.length != 1 || NEGATIVE.matcher(clauses[0]).find()) return null;
        var match = DIRECT_ADD.matcher(clauses[0]);
        return match.matches() && ExplicitWishScope.optionalClause(clauses[0], match.group(1)) == null
                ? match.group(1) : null;
    }

    boolean ambiguousVisitRemoval(Draft draft) {
        if (draft.items(DraftField.MUST_VISIT).size() < 2 || clauses.length != 1) return false;
        var removal = WITHDRAWAL.matcher(TextNormalizer.key(clauses[0]));
        if (!removal.matches()) return false;
        var reference = OMITTED.matcher(removal.group(1));
        return reference.find() && VISIT_OBJECT.matcher(removal.group(1).substring(reference.end())).matches();
    }

    private static final Pattern REQUIRED_LABEL = Pattern.compile("(?:은|는|도)?필수(?:야|예요|입니다)?");

    boolean acceptsVisit(String name, boolean anchorAnswer) {
        for (String clause : clauses) {
            if (!TextNormalizer.containsKey(clause, name)) continue;
            if (ExplicitWishScope.conditional(clause) || NEGATIVE.matcher(clause).find() || INFORMATION.matcher(clause).find()) continue;
            String text = TextNormalizer.key(clause);
            String key = TextNormalizer.key(name);
            if (text.startsWith(key) && REQUIRED_LABEL.matcher(text.substring(key.length())).matches()) return true;
            if (REQUEST.matcher(clause).find() || anchorAnswer
                    || TextNormalizer.key(clause).equals(TextNormalizer.key(name))) return true;
        }
        return false;
    }

    boolean rejectsDestination(String value) {
        for (String part : clauses) {
            if (TextNormalizer.containsKey(part, value) && !TextNormalizer.containsKey(replacement(part), value)) return true;
        }
        return false;
    }

    record Replacement(DraftField field, String oldName, String newName, String removal, String addition) {}

    // 교체의 두 목적어를 동일한 발화에서 확인한다. 모델의 ADD/REMOVE 순서나 누락에 의존하지 않는다.
    private static final Pattern SUBSTITUTE = Pattern.compile(
            "^(.+?)(?:을|를|은|는)?\\s*(빼고|제외하고|대신|말고)\\s+(.+)$");
    private static final Pattern NEW_DISH = Pattern.compile("^(.+?)(?:을|를)\\s*(?:꼭\\s*)?(?:먹|맛보|주문)");
    private static final Pattern RESUME = Pattern.compile("취소했다가\\s*다시\\s*(?:넣|추가|방문)");
    private static final Pattern REFERENT = Pattern.compile("^그\\s+([가-힣]{2,}?)(?:은|는|을|를)\\s+");
    private static final Pattern AMBIGUOUS_TARGET = Pattern.compile("^(?:거기|그곳|다른\\s*곳|어딘가|다른\\s*데)$");

    static Replacement replacement(Draft prior, String answer) {
        String request = answer.strip().replaceFirst("[.!]$", "");
        var swap = SUBSTITUTE.matcher(request);
        if (prior == null || !swap.matches() || INFORMATION.matcher(answer).find()) return null;
        String old = TextNormalizer.key(swap.group(1));
        String next = swap.group(3);
        if (NEGATIVE.matcher(next).find() || KEEP.matcher(next).find() || ExplicitWishScope.conditional(next)) return null;
        for (var field : List.of(DraftField.MUST_VISIT, DraftField.FOOD_LIKES)) {
            var item = prior.items(field).stream().filter(i -> old.equals(TextNormalizer.key(i.text())))
                    .filter(i -> i.source().fromUser()).findFirst().orElse(null);
            if (item == null) continue;
            String target;
            if (field == DraftField.MUST_VISIT) {
                if (!REQUEST.matcher(next).find()) continue;
                var names = ExplicitWishScope.confirmedPlaces(next);
                var direct = new ChangeEvidence(next).explicitAddition();
                target = names.size() == 1 ? names.getFirst() : direct;
            } else {
                var dish = NEW_DISH.matcher(next);
                if (!dish.find()) continue;
                target = dish.group(1).strip();
            }
            if (target != null && AMBIGUOUS_TARGET.matcher(target).matches()) target = null;
            return new Replacement(field, item.text(), target, request.substring(0, swap.start(3)).strip(), next);
        }
        return null;
    }

    String correction(String name) {
        String update = null;
        boolean named = false;
        boolean resumed = false;
        for (String part : clauses) {
            if (named && !QUESTION.matcher(part).find() && ExplicitWishScope.visitFollowUp(part)) update = part;
            if (resumed && ExplicitWishScope.visitFollowUp(part + " 변경")) update = part + " 변경";
            named = TextNormalizer.containsKey(part, name) && !INFORMATION.matcher(part).find();
            resumed = named && RESUME.matcher(part).find();
            if (QUESTION.matcher(part).find() || !CHANGE.matcher(part).find()) continue;
            String normalized = ExplicitWishScope.visitCorrection(part.strip(), name);
            if (normalized != null) update = normalized;
        }
        return update;
    }

    boolean supportsValue(DraftField field, String value, String quote, boolean answering) {
        boolean supported = false;
        for (String clause : clauses) {
            String part = clause.strip();
            if (supported && CORRECTION.matcher(part).find()) supported = false;
            if (!TextNormalizer.containsKey(part, quote) && !TextNormalizer.containsKey(quote, part)) continue;
            if (supportsValueInClause(field, value, part, answering)) supported = true;
        }
        return supported;
    }

    private static boolean supportsValueInClause(DraftField field, String value, String answer, boolean answering) {
        if (QUESTION.matcher(answer).find()) return false;
        if (field == DraftField.DESTINATION && answer.matches(".*(?:숙소|호텔|예약|출발지|경유지).*")) return false;
        // “A 대신 B”의 앞쪽 값은 새 값의 근거로 사용할 수 없다.
        String replacement = replacement(answer);
        String key = TextNormalizer.key(replacement);
        String expected = switch (field) {
            case PARTY_SIZE -> value + "명";
            case NIGHTS -> value + "박";
            case PACE -> GeneratorSupport.PACE_LABELS.get(value).split(" ")[0];
            case TRANSPORT -> GeneratorSupport.TRANSPORT_LABELS.get(value).split(" ")[0];
            case COMPANION -> GeneratorSupport.COMPANION_LABELS.get(value).split(" ")[0].replaceFirst("[과와]$", "");
            case BUDGET -> value.endsWith("0000") ? value.substring(0, value.length() - 4) + "만" : value + "원";
            default -> value;
        };
        if (field == DraftField.BUDGET_POLICY) return budgetPolicySupported(value, answer);
        if (field == DraftField.BUDGET_SCOPE) {
            return switch (value) {
                case "total" -> key.matches(".*(?:전체|총액|총예산|합계|모두합).*");
                case "per_person" -> key.matches(".*(?:1인당|한명당|각자).*");
                default -> false;
            };
        }
        if (field == DraftField.LODGING_STATE && "none".equals(value)) {
            return key.matches("(?:숙소|숙박)(?:는|은|가|이)?(?:없어요|없이|취소했어요|없음)");
        }
        if (field == DraftField.START_DATE || field == DraftField.END_DATE) {
            return directionMatches(field, replacement) && dateMentioned(field, value, replacement);
        }
        if (field == DraftField.STAYS) {
            for (String stay : value.split(",")) {
                String[] pair = stay.split("\\|");
                if (!key.contains(TextNormalizer.key(pair[0]) + pair[1] + "박")) return false;
            }
            return true;
        }
        if (field == DraftField.PARTY_SIZE || field == DraftField.NIGHTS || field == DraftField.BUDGET) {
            return mentionsNumber(key, expected) || field == DraftField.BUDGET && mentionsNumber(key, value + "원");
        }
        if (endpoint(field) && !endpointDirectionMatches(field, answer) && !key.equals(TextNormalizer.key(value))) return false;
        return TextNormalizer.containsKey(replacement, expected)
                && (answering && (field == DraftField.COMPANION || field == DraftField.TRANSPORT || field == DraftField.PACE)
                || CHANGE.matcher(answer).find() || key.equals(TextNormalizer.key(expected))
                || key.equals(TextNormalizer.key(value)));
    }

    private static boolean mentionsNumber(String text, String amount) {
        return Pattern.compile("(?<![0-9])" + Pattern.quote(amount) + "(?![0-9])").matcher(text).find();
    }

    private static final Pattern REPLACE = Pattern.compile("말고|대신|아니라");
    private static final Pattern DATE = Pattern.compile(
            "(?<![0-9])(?:(\\d{4})\\s*(?:년\\s*|-))?(\\d{1,2})\\s*(?:월\\s*|-)(\\d{1,2})(?:\\s*일|(?!\\d))");
    private static final Pattern RANGE = Pattern.compile("^\\s*(?:부터|[~～–-])\\s*$");
    private static final Pattern END_DAY = Pattern.compile("^\\s*(?:부터|[~～–-])\\s*([0-9]{1,2})\\s*일");
    private static final Pattern START_DATE = Pattern.compile("출발일|시작일|가는\\s*날");
    private static final Pattern END_DATE = Pattern.compile("종료일|귀국일|돌아오는\\s*날");

    private static String replacement(String clause) {
        var marker = REPLACE.matcher(clause);
        int from = 0;
        while (marker.find()) from = marker.end();
        return clause.substring(from).strip();
    }

    private static boolean directionMatches(DraftField field, String clause) {
        if (field == DraftField.BOOKED) return true;
        boolean start = START_DATE.matcher(clause).find();
        boolean end = END_DATE.matcher(clause).find();
        return start == end || start == (field == DraftField.START_DATE);
    }

    boolean contradictsDate(DraftField field, String value, String quote) {
        boolean explicit = false;
        for (String part : clauses) {
            if (quote != null && !TextNormalizer.containsKey(part, quote)
                    && !TextNormalizer.containsKey(quote, part)) continue;
            String clause = replacement(part);
            if (!DATE.matcher(clause).find()) continue;
            explicit = true;
            if (directionMatches(field, clause) && dateMentioned(field, value, clause)) return false;
        }
        return explicit;
    }

    private static boolean dateMentioned(DraftField field, String value, String clause) {
        var date = LocalDate.parse(value);
        var dates = DATE.matcher(clause).results().toList();
        if (dates.isEmpty()) return false;
        var first = dates.getFirst();
        if (field != DraftField.BOOKED) {
            var last = END_DAY.matcher(clause.substring(first.end()));
            if (last.find()) {
                int day = Integer.parseInt(field == DraftField.END_DATE ? last.group(1) : first.group(3));
                return matchesDate(date, first.group(1), Integer.parseInt(first.group(2)), day);
            }
            if (dates.size() == 2 && RANGE.matcher(clause.substring(first.end(), dates.getLast().start())).matches()) {
                var endpoint = field == DraftField.END_DATE ? dates.getLast() : first;
                String year = endpoint.group(1);
                int month = Integer.parseInt(endpoint.group(2));
                if (year == null && first.group(1) != null) {
                    int rollover = month < Integer.parseInt(first.group(2)) ? 1 : 0;
                    year = String.valueOf(Integer.parseInt(first.group(1)) + rollover);
                }
                return matchesDate(date, year, month, Integer.parseInt(endpoint.group(3)));
            }
        }
        return dates.stream().anyMatch(m -> matchesDate(date, m.group(1),
                Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))));
    }

    private static boolean matchesDate(LocalDate date, String year, int month, int day) {
        return (year == null || Integer.parseInt(year) == date.getYear())
                && month == date.getMonthValue() && day == date.getDayOfMonth();
    }

    boolean bookingChange(int count, Draft.Item item, String date, String time, String latest, Integer duration) {
        for (String clause : clauses) {
            if (QUESTION.matcher(clause).find()) continue;
            String key = TextNormalizer.key(clause);
            String name = TextNormalizer.key(item.text());
            boolean refers = count == 1 && key.startsWith("그예약");
            if (!refers && !key.startsWith(name)) continue;
            String changes = key.substring(refers ? 3 : name.length());
            if (!changes.matches("(?:의|은|는|에)?(?:예약|시간|일시|날짜|시각|을|를|만|은|는)*[0-9].*")) continue;
            if (time != null && !time.equals(item.time()) && !clause.contains(time)) continue;
            if (latest != null && !latest.equals(item.latestTime()) && !clause.contains(latest)) continue;
            if (date != null && !date.equals(item.date()) && !dateMentioned(DraftField.BOOKED, date, clause)) continue;
            if (duration != null && !duration.equals(item.durationMinutes()) && !mentionsNumber(key, duration + "분")) continue;
            return true;
        }
        return false;
    }

    private static final Pattern KEEP = Pattern.compile(
            "유지|그대로|예정대로|원래대로|다시\\s*(?:가|갈|방문|관람)|취소하지|철회하지|(?:(?:방금|앞서).*?(?:말|취소)|그\\s*말).*?(?:취소|철회)");
    private static final Pattern CORRECTION = Pattern.compile("^(?:아니(?:요)?|정정|번복|다시\\s*생각)");
    private static final Pattern IMPLICIT = Pattern.compile(
            "^(?:그곳|거기|그\\s*말|방문|예약|일정|그대로|유지|다시|역시|예정대로|원래대로|방금|앞서|취소|철회)");

    // 일정 배제를 원한다는 부정과 취소 자체를 부정하는 명령은 방향이 반대다.
    private static final Pattern DECLINE = Pattern.compile(
            "(?:일정에넣|방문하|입장하|관람하|가)지않(?:을래요?|을거예요|겠습니다|아요|기로했어(?:요)?)$");

    private static final Pattern NEXT_COMMAND = Pattern.compile(
            "(?<=취소|철회|제외|삭제)하고\\s+(?=[^?？]{1,100}(?:유지|예정대로))");

    private static String transportLabel(Draft previous) {
        if (previous == null || previous.value(DraftField.TRANSPORT) == null) return null;
        String label = GeneratorSupport.TRANSPORT_LABELS.get(previous.value(DraftField.TRANSPORT));
        return label == null ? null : label.split(" ")[0];
    }

    String withdrawal(String quote, String target, DraftField field, Draft previous) {
        String accepted = null;
        boolean correcting = false;
        String subject = field == DraftField.TRANSPORT ? transportLabel(previous) : target;
        List<String> commands = Arrays.stream(clauses)
                .flatMap(s -> QUESTION.matcher(s).find() ? Stream.of(s) : NEXT_COMMAND.splitAsStream(s))
                .toList();
        for (String command : commands) {
            String part = command.strip();
            if (accepted != null && !part.isEmpty()) {
                boolean other = previous != null && previous.items(field).stream()
                        .anyMatch(i -> !i.text().equals(target) && TextNormalizer.containsKey(command, i.text()));
                boolean same = subject == null || TextNormalizer.containsKey(part, subject)
                        || !other && IMPLICIT.matcher(part).find();
                if (same && (KEEP.matcher(part).find() || !QUESTION.matcher(part).find()
                        && REQUEST.matcher(part).find() && !NEGATIVE.matcher(part).find())) accepted = null;
                if (CORRECTION.matcher(part).find()) correcting = true;
                if (other && !same) correcting = false;
            }
            if (field == DraftField.MUST_VISIT && target != null && !part.contains("?") && !part.contains("？")) {
                var decline = DECLINE.matcher(TextNormalizer.key(part));
                if (decline.find() && TextNormalizer.containsKey(part, target)) {
                    String subjectText = TextNormalizer.key(part).substring(0, decline.start());
                    int offset = subjectText.lastIndexOf(TextNormalizer.key(target));
                    if (offset >= 0 && VISIT_OBJECT.matcher(subjectText.substring(offset + TextNormalizer.key(target).length())).matches()) {
                        accepted = TextNormalizer.cap(part, 200);
                        correcting = false;
                        continue;
                    }
                }
            }
            if (QUESTION.matcher(part).find() || !TextNormalizer.containsKey(part, quote)
                    && !TextNormalizer.containsKey(quote, part)) continue;
            if (field == DraftField.MUST_VISIT && target != null && previous != null
                    && previous.items(field).size() == 1 && previous.items(field).getFirst().text().equals(target)) {
                var ref = REFERENT.matcher(part);
                if (ref.find() && target.endsWith(ref.group(1))) part = target + " " + part.substring(ref.end());
                else part = OMITTED.matcher(part).replaceFirst(java.util.regex.Matcher.quoteReplacement(target));
            }
            if (withdraws(part, target, field, previous)) {
                accepted = TextNormalizer.cap(part, 200);
                correcting = false;
            }
        }
        return correcting ? null : accepted;
    }

    private static boolean withdraws(String part, String target, DraftField field, Draft previous) {
        var command = WITHDRAWAL.matcher(TextNormalizer.key(part));
        if (!command.matches()) return false;
        String object = command.group(1);
        if (target == null) {
            if (field == DraftField.MUST_VISIT && previous != null && previous.items(field).size() == 2
                    && object.matches("두곳(?:다|모두)")) return true;
            if (field == DraftField.MUST_VISIT && object.matches("필수방문(?:지|목록)?[을를은는]?(?:모두|전부|전체)")) return true;
            if (endpoint(field) && endpointDirectionMatches(field, object)
                    && object.matches("(?:도착|출발|귀국|출국|입국|복귀)(?:편|시간|시각)?[을를은는]?")) return true;
            if (field.isList()) return false;
            if (previous == null && field == DraftField.DESTINATION && part.endsWith("말고")) return true;
            if (previous == null || previous.value(field) == null) return false;
            if (field == DraftField.TRANSPORT) {
                String label = transportLabel(previous);
                if (label != null && object.matches(Pattern.quote(label) + "(?:이용)?[을를은는만]?")) return true;
            }
            String prior = Pattern.quote(TextNormalizer.key(previous.value(field)));
            return object.matches(prior + "[을를은는만]?");
        }
        String name = TextNormalizer.key(target);
        if (field == DraftField.BOOKED) {
            return object.matches(Pattern.quote(name) + "(?:의)?예약[을를은는만]?");
        }
        if (field == DraftField.MUST_VISIT && object.endsWith("중" + name + "만")) {
            object = name + "만";
        }
        String subject = ExplicitWishScope.removalSubject(object, name);
        if (subject != null && (Draft.WISH_FIELDS.contains(field)
                ? VISIT_OBJECT.matcher(subject).matches() : subject.matches("[을를은는만]?"))) return true;
        if (previous != null && Draft.WISH_FIELDS.contains(field) && object.endsWith("모두")) {
            var group = object.substring(0, object.length() - 2).replaceFirst("[을를]$", "");
            var names = List.of(group.split("와|과"));
            if (names.size() > 1 && names.contains(name) && previous.items(field).stream()
                    .anyMatch(i -> name.equals(TextNormalizer.key(i.text())))) return true;
        }
        return false;
    }

    static boolean endpoint(DraftField field) {
        return switch (field) {
            case ARRIVAL_TIME, ARRIVAL_HUB, ARRIVAL_NOTE, DEPARTURE_TIME, DEPARTURE_HUB, DEPARTURE_NOTE -> true;
            default -> false;
        };
    }

    private static boolean endpointDirectionMatches(DraftField field, String part) {
        return field.name().startsWith("ARRIVAL_") ? part.matches(".*(?:도착|입국).*")
                : part.matches(".*(?:출발|출국|귀국|복귀).*");
    }

}
