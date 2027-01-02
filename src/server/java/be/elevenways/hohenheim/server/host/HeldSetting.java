package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.revision.PublicationNote;
import be.elevenways.zenit.common.security.Accountability;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * A setting of a machine that Hohenheim holds at an operator's choice through the privileged helper: the one mechanism
 * of the processor's boost (ProcessorBoost) and a graphics card's speed (CardSpeed), each of which says the machine's
 * words for its value, how they are read and written, and how a person reads them.
 *
 * AIDEV-NOTE: left to the machine (no hold) Hohenheim writes nothing, whatever the machine says. Held, the value the
 * machine said when Hohenheim took it is kept and written back ONCE when the choice returns to the machine, then never
 * again. The kernel forgets a held value at every start: a reading that differs from the hold after the helper's own
 * read-back ESTABLISHED it is a change back, set again and counted; a reading Hohenheim never established (the first
 * minute after a hold that wrote nothing, or one after a refused set) is set again uncounted. A switch made in a call
 * always writes and answers the helper's read-back, never the last minute's reading (Gobelijn 2026-12-16, the boost).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HeldSetting {

    /** Why the setting was not set as chosen, in the helper's words, since when. */
    public record Refusal(@NonNull String words, @NonNull Instant since) {
    }

    /**
     * What Hohenheim did with one held thing of a machine, as it was last read or set.
     *
     * @param said        what the machine said last, null for not known
     * @param taken       what it said when Hohenheim took it, null while not taken
     * @param since       when Hohenheim took it
     * @param again       how often the machine said otherwise after the helper's read-back established what is held,
     *                    each time set again
     * @param againAt     the last time it did
     * @param refusal     why it was not set as chosen at the last try, null where it was
     * @param established whether the helper's own read-back last established what is held, and every reading since was
     *                    asked and said the same: only then is a reading that differs a change back
     */
    public record Held(@Nullable String said, @Nullable String taken, @Nullable Instant since, int again,
                       @Nullable Instant againAt, @Nullable Refusal refusal, boolean established) {

        /** @return the same with its count of changes back started again: a new hold counts its own */
        public @NonNull Held anew() {
            return new Held(this.said, this.taken, this.since, 0, null, this.refusal, this.established);
        }

        /**
         * @return the same of a thing that was not asked: what it says now is not known, what is held of it stands. What
         *         it says next may be its own start after a sleep, so a difference then is set again uncounted.
         */
        public @NonNull Held unasked() {
            return new Held(null, this.taken, this.since, this.again, this.againAt, this.refusal, false);
        }
    }

    /** How one held thing of a machine is written through the helper and what its answer says. */
    public interface Writer {

        /** @return the helper's answer to setting {@code value} */
        HostShell.@NonNull Result write(@NonNull String value);

        /** @return the value the helper's answer says the machine holds after it wrote, null where it says none */
        @Nullable String said(@NonNull String text);
    }

    private HeldSetting() {
    }

    /**
     * @param offered   whether the machine offers the thing at all; where not, nothing is written and nothing held
     * @param said      what the machine says now, null for not known
     * @param holds     what the operator chose to hold it at, null for left to the machine
     * @param givable   whether a value the machine says could be written back by the helper: one that is not is never
     *                  taken, so a hold waits while the machine says it
     * @param switching whether a switch made in a call asks it: a hold or a give back is then written whatever
     *                  {@code said} says, and a set the helper refused leaves the value not known
     * @param what      what is set, for the log
     * @return the thing once Hohenheim did what {@code holds} asks of what the machine says, through {@code writer}
     */
    static @NonNull Held settled(@NonNull Writer writer, boolean offered, @Nullable String said, @Nullable String holds,
                                 @NonNull Predicate<String> givable, @Nullable Held before, @NonNull Instant at,
                                 boolean switching, @NonNull String what) {
        String taken = before == null ? null : before.taken();
        Instant since = before == null ? null : before.since();
        int again = before == null ? 0 : before.again();
        Instant againAt = before == null ? null : before.againAt();
        if (!offered) {
            return new Held(said, taken, since, again, againAt, null, false);
        }
        Instant refusedSince = before != null && before.refusal() != null ? before.refusal().since() : at;
        boolean established = before != null && before.established();
        Refusal refusal = null;
        if (holds != null) {
            if (taken == null && said != null && givable.test(said)) {
                taken = said;
                since = at;
                established = false;
            }
            if (taken != null && (switching || !holds.equals(said))) {
                boolean changedBack = !switching && established && said != null;
                HostShell.Result result = writer.write(holds);
                if (result.ok()) {
                    said = writer.said(result.text());
                    established = holds.equals(said);
                    if (changedBack) {
                        again++;
                        againAt = at;
                    }
                } else {
                    refusal = new Refusal(refused(result, what), refusedSince);
                    established = false;
                    said = switching ? null : said;
                }
            } else if (taken == null) {
                established = false;
            }
        } else {
            established = false;
            if (taken != null) {
                boolean given = !switching && Objects.equals(said, taken);
                if (!given) {
                    HostShell.Result result = writer.write(taken);
                    if (result.ok()) {
                        said = writer.said(result.text());
                        given = true;
                    } else {
                        refusal = new Refusal(refused(result, what), refusedSince);
                        said = switching ? null : said;
                    }
                }
                if (given) {
                    taken = null;
                    since = null;
                    again = 0;
                    againAt = null;
                }
            }
        }
        return new Held(said, taken, since, again, againAt, refusal, established);
    }

    private static @NonNull String refused(HostShell.@NonNull Result result, @NonNull String what) {
        String said = PrivilegedHelper.saidBy(result.text());
        Blast.log("HELD SETTING: the helper did not set", what, "-", said);
        return said.isBlank() ? "-" : said;
    }

    // -- what a person reads -----------------------------------------------------------------------------------------

    /** The words of one held thing on a server's page, each in its owner's terms. */
    public interface Words {

        /** @return what the machine says, null for not known */
        @NonNull Microcopy now(@Nullable String said);

        /** @return held since then, set by that person (null for none) */
        @NonNull Microcopy held(@NonNull Instant since, @Nullable String by);

        /** @return held, but not taken yet */
        @NonNull Microcopy heldNext(@NonNull Held held);

        /** @return given back as it was found */
        @NonNull Microcopy givingBack(@NonNull String taken);

        /** @return found changed back that often, the last time then */
        @NonNull Microcopy again(int count, @NonNull Instant at);
    }

    /**
     * @param holds    whether the operator chose to hold it
     * @param chosenAt when the choice was made, null for not known: the hold's own start is said then
     * @return the line of its row on a server's page: what the machine says, then what Hohenheim holds since when and
     *         by whom (or from its next minute, or giving it back as found), how often it was found changed back, a
     *         refusal; one space between each
     */
    static @NonNull Microcopy pageWords(@NonNull Words words, @NonNull Held held, boolean holds,
                                        @Nullable Instant chosenAt, @Nullable String by) {
        List<Microcopy> said = new ArrayList<>();
        said.add(words.now(held.said()));
        if (holds && held.since() != null) {
            said.add(words.held(chosenAt != null ? chosenAt : held.since(), by));
        } else if (holds) {
            said.add(words.heldNext(held));
        } else if (held.taken() != null) {
            said.add(words.givingBack(held.taken()));
        }
        if (holds && held.again() > 0 && held.againAt() != null) {
            said.add(words.again(held.again(), held.againAt()));
        }
        if (held.refusal() != null) {
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_refused")
                .withArg("since", held.refusal().since()).withArg("words", held.refusal().words()));
        }
        List<Microcopy> spaced = new ArrayList<>();
        for (Microcopy one : said) {
            if (!spaced.isEmpty()) {
                spaced.add(Microcopy.literal(" "));
            }
            spaced.add(one);
        }
        return Microcopy.concat(spaced);
    }

    // -- what is stored ----------------------------------------------------------------------------------------------

    /** Writes what is held into {@code map}, beside the value its owner writes in its own words. */
    static void put(@NonNull Map<String, Object> map, @NonNull Held held) {
        map.put("taken", held.taken());
        map.put("since", held.since() == null ? null : held.since().toString());
        map.put("again", held.again());
        map.put("again_at", held.againAt() == null ? null : held.againAt().toString());
        if (held.refusal() != null) {
            Map<String, Object> refusal = new LinkedHashMap<>();
            refusal.put("words", held.refusal().words());
            refusal.put("since", held.refusal().since().toString());
            map.put("refusal", refusal);
        }
        map.put("established", held.established());
    }

    /**
     * @param said  what the machine said, as its owner reads it from its own words
     * @param known whether a taken value is one its owner knows: one that is not was never taken (fail closed)
     * @return what is held, as {@link #put} kept it
     */
    static @NonNull Held held(@NonNull Map<?, ?> stored, @Nullable String said, @NonNull Predicate<String> known) {
        Refusal refusal = null;
        if (stored.get("refusal") instanceof Map<?, ?> one && one.get("words") instanceof String words
                && instant(one.get("since")) != null) {
            refusal = new Refusal(words, Objects.requireNonNull(instant(one.get("since"))));
        }
        String taken = stored.get("taken") instanceof String value && known.test(value) ? value : null;
        Integer again = stored.get("again") instanceof Number number ? number.intValue() : null;
        return new Held(said, taken, taken == null ? null : instant(stored.get("since")), again == null ? 0 : again,
            instant(stored.get("again_at")), refusal, Boolean.TRUE.equals(stored.get("established")));
    }

    /** @return a choice as it is kept: its token, who made it as history names them, when */
    static @NonNull Map<String, Object> chosen(@NonNull String token, @NonNull Instant at) {
        Map<String, Object> chosen = new LinkedHashMap<>();
        chosen.put("choice", token);
        PublicationNote.Contributor who = PublicationNote.Contributor.of(Accountability.current());
        chosen.put("by", who == null ? null : who.label());
        chosen.put("at", at.toString());
        return chosen;
    }

    /** @return who made a kept choice, null where nobody is attributed */
    static @Nullable String by(@NonNull Map<?, ?> chosen) {
        return chosen.get("by") instanceof String by ? by : null;
    }

    /** @return an instant as it is kept, null for none or one unreadable */
    public static @Nullable Instant instant(@Nullable Object stored) {
        if (stored == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(stored));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
