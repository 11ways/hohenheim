package be.elevenways.hohenheim.server.outside;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The shapes of the {@code ask} call on the wire: the targets a master has a server ask, what that server saw, and the
 * verdicts of its own targets the master hands it.
 *
 * AIDEV-NOTE: a target travels without its header's value and its last report (both stay on the server that holds
 * the thing, which asks it alone); an answer names a reason by its token and never a path or a secret. Whatever this
 * build cannot read (an unknown kind, family or reason, a value of the wrong type) is dropped, never guessed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckWire {

    private CheckWire() {
    }

    /** @return the targets as the body's {@code ask} list */
    public static @NonNull List<Map<String, Object>> targets(@NonNull List<CheckTarget> targets) {
        List<Map<String, Object>> sent = new ArrayList<>(targets.size());
        for (CheckTarget target : targets) {
            sent.add(target(target));
        }
        return sent;
    }

    /**
     * @return the asks as the body's {@code ask} list: each target with its {@code turn} (the one family it is asked
     *         over first and alone) or its {@code families} (the only ones it is asked over); neither asks every family
     */
    static @NonNull List<Map<String, Object>> asks(@NonNull List<CheckRounds.Ask> asks) {
        List<Map<String, Object>> sent = new ArrayList<>(asks.size());
        for (CheckRounds.Ask ask : asks) {
            Map<String, Object> one = target(ask.target());
            if (ask.turn() != null) {
                one.put("turn", ask.turn().token());
            }
            if (ask.families() != null) {
                List<String> families = new ArrayList<>();
                for (CheckFamily family : ask.families()) {
                    families.add(family.token());
                }
                one.put("families", families);
            }
            sent.add(one);
        }
        return sent;
    }

    private static @NonNull Map<String, Object> target(@NonNull CheckTarget target) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("key", target.key());
        one.put("kind", target.kind());
        one.put("name", target.name());
        one.put("address", target.address());
        one.put("port", target.port());
        one.put("expected_status", target.expectedStatus());
        one.put("word", target.word());
        one.put("method", target.method());
        one.put("expected_address", target.expectedAddress());
        one.put("slow_millis", target.slowMillis());
        one.put("owner", target.owner());
        one.put("owner_addresses", target.ownerAddresses());
        return one;
    }

    /** @return the targets a body's {@code ask} list names; an unreadable one is left out */
    public static @NonNull List<CheckTarget> targetsOf(@Nullable Object list) {
        List<CheckTarget> targets = new ArrayList<>();
        for (CheckRounds.Ask ask : asksOf(list)) {
            targets.add(ask.target());
        }
        return targets;
    }

    /**
     * @return the asks a body's {@code ask} list names, each with its turn or families; an unreadable one is left out,
     *         and an unknown family token is dropped, so a target naming only unknown families is asked over none
     */
    static @NonNull List<CheckRounds.Ask> asksOf(@Nullable Object list) {
        List<CheckRounds.Ask> asks = new ArrayList<>();
        if (!(list instanceof List<?> items)) {
            return asks;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> one) || !(one.get("key") instanceof String key)
                    || !(one.get("kind") instanceof String kind) || CheckKinds.get(kind) == null
                    || !(one.get("name") instanceof String name) || !(one.get("owner") instanceof String owner)) {
                continue;
            }
            List<String> ownerAddresses = new ArrayList<>();
            if (one.get("owner_addresses") instanceof List<?> addresses) {
                for (Object address : addresses) {
                    if (address instanceof String text) {
                        ownerAddresses.add(text);
                    }
                }
            }
            Set<CheckFamily> families = null;
            if (one.get("families") instanceof List<?> tokens) {
                families = EnumSet.noneOf(CheckFamily.class);
                for (Object token : tokens) {
                    CheckFamily family = CheckFamily.forToken(text(token));
                    if (family != null) {
                        families.add(family);
                    }
                }
            }
            asks.add(new CheckRounds.Ask(new CheckTarget(key, kind, name, text(one.get("address")),
                number(one.get("port")), number(one.get("expected_status")), text(one.get("word")),
                text(one.get("method")), null, null, text(one.get("expected_address")), null,
                number(one.get("slow_millis")), owner, ownerAddresses, null, null, null),
                CheckFamily.forToken(text(one.get("turn"))), families));
        }
        return asks;
    }

    /** @return what an asker saw, as the answer's body: {@code name}, {@code self} and {@code seen} */
    public static @NonNull Map<String, Object> sighting(CheckRule.@NonNull Sighting sighting) {
        Map<String, Object> seen = new LinkedHashMap<>();
        sighting.answers().forEach((key, families) -> {
            Map<String, Object> answers = new LinkedHashMap<>();
            families.forEach((family, answer) -> answers.put(family, answer(answer)));
            seen.put(key, answers);
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", sighting.asker());
        body.put("self", new ArrayList<>(sighting.selfAsked()));
        body.put("seen", seen);
        return body;
    }

    /** @return the sighting an answer's body carries; null for a body this build cannot read */
    public static CheckRule.@Nullable Sighting sightingOf(@NonNull Map<String, Object> body) {
        if (!(body.get("name") instanceof String name) || !(body.get("seen") instanceof Map<?, ?> seen)) {
            return null;
        }
        Set<String> self = new LinkedHashSet<>();
        if (body.get("self") instanceof List<?> keys) {
            for (Object key : keys) {
                if (key instanceof String text) {
                    self.add(text);
                }
            }
        }
        Map<String, Map<String, CheckAnswer>> answers = new LinkedHashMap<>();
        for (Map.Entry<?, ?> target : seen.entrySet()) {
            if (!(target.getKey() instanceof String key) || !(target.getValue() instanceof Map<?, ?> families)) {
                continue;
            }
            Map<String, CheckAnswer> read = new LinkedHashMap<>();
            for (Map.Entry<?, ?> family : families.entrySet()) {
                CheckAnswer answer = answerOf(family.getValue());
                if (family.getKey() instanceof String token && answer != null
                        && (CheckRule.ANY.equals(token) || CheckFamily.forToken(token) != null)) {
                    read.put(token, answer);
                }
            }
            answers.put(key, read);
        }
        return new CheckRule.Sighting(name, self, answers);
    }

    /** @return the verdicts as the body's {@code verdicts} list */
    public static @NonNull List<Map<String, Object>> verdicts(@NonNull List<CheckRule.Verdict> verdicts) {
        List<Map<String, Object>> sent = new ArrayList<>(verdicts.size());
        for (CheckRule.Verdict verdict : verdicts) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("key", verdict.key());
            one.put("state", verdict.state().name().toLowerCase(Locale.ROOT));
            one.put("family", verdict.family() == null ? null : verdict.family().token());
            one.put("reason", verdict.reason() == null ? null : verdict.reason().token());
            one.put("detail", verdict.detail());
            one.put("askers", verdict.askers());
            one.put("itself", verdict.itself());
            sent.add(one);
        }
        return sent;
    }

    /** @return the verdicts a body's {@code verdicts} list carries; an unreadable one is left out */
    public static @NonNull List<CheckRule.Verdict> verdictsOf(@Nullable Object list) {
        List<CheckRule.Verdict> verdicts = new ArrayList<>();
        if (!(list instanceof List<?> items)) {
            return verdicts;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> one) || !(one.get("key") instanceof String key)
                    || !(one.get("state") instanceof String token)) {
                continue;
            }
            CheckRule.State state = null;
            for (CheckRule.State each : CheckRule.State.values()) {
                if (each.name().equalsIgnoreCase(token)) {
                    state = each;
                }
            }
            CheckFailure reason = CheckFailure.forToken(text(one.get("reason")));
            if (state == null || (state.fails() && reason == null)) {
                continue;
            }
            List<String> askers = new ArrayList<>();
            if (one.get("askers") instanceof List<?> names) {
                for (Object asker : names) {
                    if (asker instanceof String text) {
                        askers.add(text);
                    }
                }
            }
            verdicts.add(new CheckRule.Verdict(key, state, CheckFamily.forToken(text(one.get("family"))), reason,
                text(one.get("detail")), askers, null, Boolean.TRUE.equals(one.get("itself")), Map.of()));
        }
        return verdicts;
    }

    private static @NonNull Map<String, Object> answer(@NonNull CheckAnswer answer) {
        Map<String, Object> sent = new LinkedHashMap<>();
        switch (answer) {
            case CheckAnswer.Answered answered -> {
                sent.put("status", answered.status());
                sent.put("micros", answered.micros());
                if (answered.certificateEnds() != null) {
                    sent.put("certificate_ends", answered.certificateEnds().toEpochMilli());
                }
            }
            case CheckAnswer.Failed failed -> {
                sent.put("reason", failed.reason().token());
                sent.put("detail", failed.detail());
            }
            case CheckAnswer.NotAsked notAsked ->
                sent.put("not_asked", notAsked.why() == null ? (Object) true : notAsked.why().token());
        }
        return sent;
    }

    private static @Nullable CheckAnswer answerOf(@Nullable Object value) {
        if (!(value instanceof Map<?, ?> sent)) {
            return null;
        }
        if (sent.get("not_asked") != null) {
            CheckUnasked why = CheckUnasked.forToken(sent.get("not_asked"));
            return why == null ? CheckAnswer.NOT_ASKED : new CheckAnswer.NotAsked(why);
        }
        Integer status = number(sent.get("status"));
        if (status != null) {
            return new CheckAnswer.Answered(status, sent.get("micros") instanceof Number micros ? micros.longValue()
                : 0L, sent.get("certificate_ends") instanceof Number ends ? Instant.ofEpochMilli(ends.longValue())
                : null);
        }
        CheckFailure reason = CheckFailure.forToken(text(sent.get("reason")));
        return reason == null ? null : new CheckAnswer.Failed(reason, text(sent.get("detail")));
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text ? text : null;
    }

    private static @Nullable Integer number(@Nullable Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    /** @return a thing's id from its target key, null for an own address */
    static @Nullable UUID thingOf(@NonNull String key) {
        if (!key.startsWith("thing:")) {
            return null;
        }
        try {
            return UUID.fromString(key.substring("thing:".length()));
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }
}
