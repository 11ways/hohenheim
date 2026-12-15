package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.bench.Comparison;
import be.elevenways.zenit.bench.Disturbance;
import be.elevenways.zenit.bench.DriveMark;
import be.elevenways.zenit.bench.Fact;
import be.elevenways.zenit.bench.FactValues;
import be.elevenways.zenit.bench.Failure;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.Keyed;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.bench.ProgressListener;
import be.elevenways.zenit.bench.ResultFile;
import be.elevenways.zenit.bench.SystemKind;
import be.elevenways.protoblast.common.value.Percent;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hohenheim's words for the measuring program's vocabularies: the result file holds keys, and each member of the
 * program's {@code Family}, {@code Fact}, {@code Disturbance.Reason}, {@code Disturbance.Judgement.State},
 * {@code LeftOutReason}, {@code Failure}, {@code DriveMark}, {@code ProgressListener.Stage} and the fact value sets
 * reads through one key derived from it here; the program's {@code Outcome} reads through {@link SpeedOutcome#of}.
 *
 * AIDEV-NOTE: the keys are DERIVED from the members, so a member the program adds has no words until both catalogs
 * carry its key, which SpeedJourneyTest's catalog row fails on ({@link #everyKey}); where a fact belongs on the tab
 * is a classification of every {@code Fact} ({@link #lineOf}), so a new fact does not compile until it is placed. A
 * key read back that this build does not know is never printed: it reads "not known", and the first one per
 * vocabulary is logged by its vocabulary alone, never by its value, which another install or a file chose
 * ({@link #member}); a fact's value the program would not take ({@code Fact.known}: another kind, a placeholder the
 * firmware left) reads "not known" too. A value is worded by its fact's declared {@code Fact.Kind} (bytes as bytes,
 * a compared free room as how full); a text the machine said is shown as it said it (a processor's model, a
 * kernel's version), never translated; only these labels and the value sets that are words (real or virtual, a
 * drive's kind) are.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedWords {

    /** The vocabularies an unknown key was already logged for: at most one entry per vocabulary. */
    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();

    /** The lines of "What a server said about itself" (board FO178 screen 1), in the board's order. */
    public enum FactLine {
        PROCESSOR, MEMORY, TESTED_FOLDER, SYSTEM, SPEED_POLICY, PROTECTIONS, BENCHMARK;

        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SPEED.of("speed_line_" + this.name().toLowerCase(Locale.ROOT));
        }
    }

    /** What a figure's first sentence says (board FO178 screen 1), per family. */
    public enum FigureSentence {
        /** "1.4 times the reference", "Just under the reference". */
        AGAINST_REFERENCE,
        /** "12 cores": the threads it ran on. */
        CORES,
        /** What the number stands for: "What a database feels when it saves". */
        ABOUT
    }

    private SpeedWords() {
    }

    /** @return a key as a microcopy key's part: dots and dashes become underscores */
    static @NonNull String token(@NonNull String key) {
        return key.replace('.', '_').replace('-', '_').toLowerCase(Locale.ROOT);
    }

    /** @return the line of "What a server said about itself" a fact is said in */
    public static @NonNull FactLine lineOf(@NonNull Fact fact) {
        return switch (fact) {
            case PROCESSOR_MODEL, PROCESSOR_CORES, PROCESSOR_THREADS, PROCESSOR_AVAILABLE, LIMIT_PROCESSORS ->
                FactLine.PROCESSOR;
            case MEMORY_BYTES, MEMORY_MODULES, MEMORY_SPEED, LIMIT_MEMORY -> FactLine.MEMORY;
            case FOLDER_FILE_SYSTEM, FOLDER_MOUNT_OPTIONS, FOLDER_ENCRYPTED, FOLDER_LAYOUT, FOLDER_DRIVES,
                FOLDER_DRIVE_KINDS, FOLDER_DRIVE_MODELS, FOLDER_IO_SCHEDULERS, FOLDER_TOTAL_BYTES, FOLDER_FREE_BYTES,
                FOLDER_SYNC_PROMISE -> FactLine.TESTED_FOLDER;
            case SYSTEM_KIND, SYSTEM_NAME, SYSTEM_VERSION, KERNEL, ARCHITECTURE, MACHINE_MODEL, MACHINE_KIND,
                MACHINE_HYPERVISOR, MACHINE_CONTAINER -> FactLine.SYSTEM;
            case PROCESSOR_SPEED_POLICY, PROCESSOR_ENERGY_PREFERENCE, POWER_SOURCE, POWER_PROFILE ->
                FactLine.SPEED_POLICY;
            case KERNEL_PROTECTIONS, KERNEL_MITIGATIONS -> FactLine.PROTECTIONS;
            case RUNTIME_VERSION, RUNTIME_VENDOR, RUNTIME_PINNED, RUNTIME_FLAGS, RUNTIME_DOWNLOAD -> FactLine.BENCHMARK;
        };
    }

    /** @return what a family's figure says first */
    public static @NonNull FigureSentence sentenceOf(@NonNull Family family) {
        return switch (family) {
            case ONE_CORE, MEMORY -> FigureSentence.AGAINST_REFERENCE;
            case ALL_CORES -> FigureSentence.CORES;
            case DISK, SAFE_WRITES -> FigureSentence.ABOUT;
        };
    }

    public static @NonNull Microcopy family(@NonNull Family family) {
        return of("speed_family_", family);
    }

    /** @return what a family's number stands for: "Reading and writing large and small blocks" */
    public static @NonNull Microcopy about(@NonNull Family family) {
        return of("speed_about_", family);
    }

    public static @NonNull Microcopy fact(@NonNull Fact fact) {
        return of("speed_fact_", fact);
    }

    public static @NonNull Microcopy reason(Disturbance.@NonNull Reason reason) {
        return of("speed_disturbed_", reason);
    }

    public static @NonNull Microcopy state(Disturbance.Judgement.@NonNull State state) {
        return of("speed_state_", state);
    }

    public static @NonNull Microcopy leftOut(@NonNull LeftOutReason reason) {
        return of("speed_left_out_", reason);
    }

    public static @NonNull Microcopy failure(@NonNull Failure failure) {
        return of("speed_failure_", failure);
    }

    public static @NonNull Microcopy mark(@NonNull DriveMark mark) {
        return of("speed_mark_", mark);
    }

    /** @return "Pass 2 of 5", "Warming up" */
    public static @NonNull Microcopy stage(ProgressListener.@NonNull Stage stage, int step, int steps) {
        return of("speed_stage_", stage).withArg("step", step).withArg("steps", steps);
    }

    /** @return why a file is no result the program reads: "Not a whole file: it was cut off or is no JSON" */
    public static @NonNull Microcopy unreadable(ResultFile.Unreadable.@NonNull Why why) {
        return of("speed_unreadable_", why);
    }

    /** @return why two machines' numbers of a family do not stand side by side (the NOW members name the first) */
    public static @NonNull Microcopy beside(Comparison.@NonNull NotCompared why) {
        return of("speed_beside_", why);
    }

    /** @return "not known", the words of anything not established */
    public static @NonNull Microcopy notKnown() {
        return HohenheimMicrocopy.SPEED.of("speed_not_known");
    }

    /**
     * @return the member a stored key names; for a key this build does not know, {@code fallback}, the key logged once
     *         and never printed
     */
    public static <E extends Enum<E> & Keyed> @Nullable E member(@NonNull Class<E> set, @Nullable String key,
                                                                @Nullable E fallback) {
        if (key == null) {
            return fallback;
        }
        E found = Keyed.ofKey(set, key);
        if (found == null) {
            unknownMember(set, key);
            return fallback;
        }
        return found;
    }

    /** Logs that a stored key names no member this build knows of a vocabulary: once per vocabulary, never its value. */
    static void unknownMember(@NonNull Class<?> set, @Nullable String key) {
        if (LOGGED.add(set.getName())) {
            Blast.log("SPEED: this build knows no member of", set.getSimpleName(), "that it was told - it reads as "
                + "not known; further unknown members of it are not logged");
        }
    }

    /** @return why a run ended without numbers: the program's failure, or Hohenheim's own reason for not knowing */
    public static @Nullable Microcopy failureOf(@Nullable String key) {
        if (key == null) {
            return null;
        }
        for (SpeedRuns.OwnReason own : SpeedRuns.OwnReason.values()) {
            if (own.key().equals(key)) {
                return own.words();
            }
        }
        Failure failure = member(Failure.class, key, null);
        return failure == null ? notKnown() : failure(failure);
    }

    /**
     * @return a fact's value as the machine said it, the value sets that are words worded, every other value by its
     *         fact's kind, and "not known" for a value it could not read
     */
    public static @NonNull Microcopy factValue(@NonNull Fact fact, @Nullable Object value) {
        Object known = fact.known(value);
        if (known == null) {
            return notKnown();
        }
        return switch (fact) {
            case SYSTEM_KIND -> keyed(SystemKind.class, known);
            case MACHINE_KIND -> keyed(FactValues.MachineKind.class, known);
            case MACHINE_CONTAINER -> keyed(FactValues.ContainerKind.class, known);
            case MACHINE_HYPERVISOR -> keyed(FactValues.Hypervisor.class, known);
            case POWER_SOURCE -> keyed(FactValues.PowerSource.class, known);
            case FOLDER_DRIVE_KINDS -> keyed(FactValues.DriveKind.class, known);
            case FOLDER_LAYOUT -> keyed(FactValues.Layout.class, known);
            case FOLDER_FILE_SYSTEM -> keyed(FactValues.FileSystemKind.class, known);
            case SYSTEM_NAME, SYSTEM_VERSION, KERNEL, ARCHITECTURE, PROCESSOR_MODEL, PROCESSOR_CORES,
                PROCESSOR_THREADS, PROCESSOR_AVAILABLE, PROCESSOR_SPEED_POLICY, PROCESSOR_ENERGY_PREFERENCE,
                MEMORY_BYTES, MEMORY_MODULES, MEMORY_SPEED, MACHINE_MODEL, LIMIT_PROCESSORS, LIMIT_MEMORY,
                KERNEL_PROTECTIONS, KERNEL_MITIGATIONS, POWER_PROFILE, FOLDER_MOUNT_OPTIONS, FOLDER_ENCRYPTED,
                FOLDER_DRIVES, FOLDER_DRIVE_MODELS, FOLDER_IO_SCHEDULERS, FOLDER_TOTAL_BYTES, FOLDER_FREE_BYTES,
                FOLDER_SYNC_PROMISE, RUNTIME_VERSION, RUNTIME_VENDOR, RUNTIME_PINNED, RUNTIME_FLAGS,
                RUNTIME_DOWNLOAD -> kindValue(fact.kind(), known);
        };
    }

    /**
     * @return a fact's value as a comparison compares it (Comparison.FactChange): "70% full" for the folder's free
     *         room, else as {@link #factValue} words it
     */
    public static @NonNull Microcopy comparedValue(@NonNull Fact fact, @Nullable Object value) {
        if (fact.comparedKind() == fact.kind()) {
            return factValue(fact, value);
        }
        return value == null || !fact.comparedKind().holds(value) ? notKnown() : kindValue(fact.comparedKind(), value);
    }

    /**
     * @return for a fact of texts by name, which of its names differ between two values ("3 of 19 differ: mds,
     *         retbleed, spectre_v2"), the values themselves one step away; null for a fact whose two values are
     *         put side by side whole
     */
    public static @Nullable Microcopy namesDiffer(@NonNull Fact fact, @NonNull Object from, @NonNull Object to) {
        return switch (fact.comparedKind()) {
            case TEXT_MAP -> {
                List<String> names = Comparison.differing(from, to);
                List<Microcopy> named = new ArrayList<>();
                for (String name : names) {
                    named.add(Microcopy.literal(name));
                }
                yield HohenheimMicrocopy.SPEED.of("speed_names_differ").withArg("count", (long) names.size())
                    .withArg("total", (long) Comparison.names(from, to)).withArg("names", Microcopy.list(named));
            }
            case TEXT, COUNT, BYTES, MEGATRANSFERS, LIMIT, BYTES_LIMIT, PERCENT_FULL, FLAG, TEXTS -> null;
        };
    }

    /**
     * @return a fact's change as the comparison gave it: "Kernel from 6.12.48 to 6.12.57", "Disk use from 61% to 78%
     *         full" (the folder's room compares as whole percent full), "Protections: 3 of 19 differ (mds, ...)"
     */
    public static @NonNull Microcopy factChange(@NonNull Fact fact, @NonNull Object from, @NonNull Object to) {
        Microcopy names = namesDiffer(fact, from, to);
        if (names != null) {
            return HohenheimMicrocopy.SPEED.of("speed_fact_change_names").withArg("fact", fact(fact))
                .withArg("names", names);
        }
        return switch (fact.comparedKind()) {
            case PERCENT_FULL -> from instanceof Number then && to instanceof Number now
                ? HohenheimMicrocopy.SPEED.of("speed_fact_change_full").withArg("from", Percent.of(then.longValue()))
                    .withArg("to", Percent.of(now.longValue()))
                : HohenheimMicrocopy.SPEED.of("speed_fact_change").withArg("fact", fact(fact))
                    .withArg("from", notKnown()).withArg("to", notKnown());
            case TEXT, COUNT, BYTES, MEGATRANSFERS, LIMIT, BYTES_LIMIT, FLAG, TEXTS, TEXT_MAP ->
                HohenheimMicrocopy.SPEED.of("speed_fact_change").withArg("fact", fact(fact))
                    .withArg("from", comparedValue(fact, from)).withArg("to", comparedValue(fact, to));
        };
    }

    /**
     * @return one line of "What a server said about itself": each known fact of the line in its phrase, in the
     *         program's order, then the facts it could not read named as not known; "not known" when none was read
     */
    public static @NonNull Microcopy line(@NonNull FactLine line, @NonNull Map<String, Object> facts) {
        List<Microcopy> said = new ArrayList<>();
        List<Microcopy> unknown = new ArrayList<>();
        for (Fact fact : Fact.values()) {
            if (lineOf(fact) != line) {
                continue;
            }
            Object value = fact.known(facts.get(fact.key()));
            if (value == null) {
                unknown.add(fact(fact));
            } else {
                said.add(said(fact, facts));
            }
        }
        if (said.isEmpty()) {
            return notKnown();
        }
        Microcopy known = HohenheimMicrocopy.SPEED.of("speed_phrases").withArg("phrases", said);
        return unknown.isEmpty() ? known : HohenheimMicrocopy.SPEED.of("speed_phrases_not_known")
            .withArg("known", known).withArg("facts", unknown);
    }

    /**
     * @return the values a line of "What a server said about itself" holds one step below its phrase, each on its
     *         own line: every name of a fact of texts by name with its text ("mds: Not affected"), never one run-on
     *         line
     */
    public static @NonNull List<Microcopy> details(@NonNull FactLine line, @NonNull Map<String, Object> facts) {
        List<Microcopy> details = new ArrayList<>();
        for (Fact fact : Fact.values()) {
            Object value = lineOf(fact) == line ? fact.known(facts.get(fact.key())) : null;
            if (value == null) {
                continue;
            }
            switch (fact.kind()) {
                case TEXT_MAP -> {
                    for (Map.Entry<?, ?> pair : new TreeMap<>((Map<?, ?>) value).entrySet()) {
                        details.add(HohenheimMicrocopy.SPEED.of("speed_value_pair").withArg("name",
                            String.valueOf(pair.getKey())).withArg("value", String.valueOf(pair.getValue())));
                    }
                }
                case TEXT, COUNT, BYTES, MEGATRANSFERS, LIMIT, BYTES_LIMIT, PERCENT_FULL, FLAG, TEXTS -> {
                    // Said whole in the line's phrase.
                }
            }
        }
        return details;
    }

    /**
     * @return how many cores a machine said it has, as its "said about itself" line words it: its cores ("6 cores"),
     *         else its threads ("4 threads"), null when it said neither; never "0 cores"
     */
    public static @Nullable Microcopy cores(@NonNull Map<String, Object> facts) {
        for (Fact fact : List.of(Fact.PROCESSOR_CORES, Fact.PROCESSOR_THREADS)) {
            if (fact.known(facts.get(fact.key())) != null) {
                return said(fact, facts);
            }
        }
        return null;
    }

    /**
     * @return one known fact of a machine in its phrase, as its "said about itself" line says it: "1 core", "78%
     *         full", "no processor limit", "19 protections"
     */
    public static @NonNull Microcopy said(@NonNull Fact fact, @NonNull Map<String, Object> facts) {
        Object value = Objects.requireNonNull(fact.known(facts.get(fact.key())), "a known fact");
        Object full = Comparison.comparable(fact, facts);
        if (fact.comparedKind() == Fact.Kind.PERCENT_FULL && full != null) {
            return HohenheimMicrocopy.SPEED.of("speed_phrase_folder_full").withArg("full",
                Percent.of(((Number) full).longValue()));
        }
        if (fact.kind().limit() && Fact.Kind.UNLIMITED.equals(value)) {
            // "no processor limit", never "processor limit unlimited".
            return of("speed_phrase_none_", fact);
        }
        // A count's phrase agrees with it ("1 core", "4 cores"), a map's with how many names it holds.
        long count = value instanceof Number number ? number.longValue() : value instanceof Map<?, ?> map
            ? map.size() : 0L;
        return of("speed_phrase_", fact).withArg("value", factValue(fact, value)).withArg("count", count);
    }

    /** @return a known value worded by its kind */
    private static @NonNull Microcopy kindValue(Fact.@NonNull Kind kind, @NonNull Object value) {
        if (kind.limit() && Fact.Kind.UNLIMITED.equals(value)) {
            return HohenheimMicrocopy.SPEED.of("speed_unlimited");
        }
        return switch (kind) {
            case TEXT, TEXTS, TEXT_MAP -> asSaid(value);
            case COUNT, LIMIT -> HohenheimMicrocopy.SPEED.of("speed_value_number").withArg("number", (Number) value);
            case BYTES, BYTES_LIMIT -> HohenheimMicrocopy.SPEED.of("speed_value_bytes").withArg("bytes", (Number) value);
            case MEGATRANSFERS -> HohenheimMicrocopy.SPEED.of("speed_value_megatransfers").withArg("rate",
                (Number) value);
            case PERCENT_FULL -> HohenheimMicrocopy.SPEED.of("speed_value_full").withArg("full",
                Percent.of(((Number) value).longValue()));
            case FLAG -> HohenheimMicrocopy.SPEED.of(Boolean.TRUE.equals(value) ? "speed_yes" : "speed_no");
        };
    }

    /** @return a value as the machine said it: a list joined, a map as its pairs, a number in the reader's symbols */
    private static @NonNull Microcopy asSaid(@NonNull Object value) {
        if (value instanceof List<?> items) {
            List<Microcopy> said = new ArrayList<>();
            for (Object item : items) {
                said.add(item == null ? notKnown() : asSaid(item));
            }
            return Microcopy.list(said);
        }
        if (value instanceof Map<?, ?> pairs) {
            List<Microcopy> said = new ArrayList<>();
            for (Map.Entry<?, ?> pair : pairs.entrySet()) {
                said.add(HohenheimMicrocopy.SPEED.of("speed_value_pair").withArg("name", String.valueOf(pair.getKey()))
                    .withArg("value", pair.getValue() == null ? notKnown() : asSaid(pair.getValue())));
            }
            return Microcopy.list(said);
        }
        if (value instanceof Number number) {
            return HohenheimMicrocopy.SPEED.of("speed_value_number").withArg("number", number);
        }
        return Microcopy.literal(String.valueOf(value));
    }

    /** @return a value of a set that is words, worded; one this build does not know reads "not known", logged once */
    private static <E extends Enum<E> & Keyed> @NonNull Microcopy keyed(@NonNull Class<E> set, @NonNull Object value) {
        if (value instanceof List<?> items) {
            List<Microcopy> said = new ArrayList<>();
            for (Object item : items) {
                said.add(item == null ? notKnown() : keyed(set, item));
            }
            return Microcopy.list(said);
        }
        E member = member(set, String.valueOf(value), null);
        return member == null ? notKnown() : valueWords(member);
    }

    private static @NonNull Microcopy valueWords(@NonNull Enum<?> member) {
        return HohenheimMicrocopy.SPEED.of("speed_value_" + member.getDeclaringClass().getSimpleName()
            .toLowerCase(Locale.ROOT) + "_" + token(((Keyed) member).key()));
    }

    private static @NonNull Microcopy of(@NonNull String prefix, @NonNull Keyed member) {
        return HohenheimMicrocopy.SPEED.of(prefix + token(member.key()));
    }

    /** @return every key these words read, by the vocabulary member it words, for the catalog's drift row */
    public static @NonNull Map<String, Microcopy> everyKey() {
        Map<String, Microcopy> words = new LinkedHashMap<>();
        for (Family member : Family.values()) {
            words.put("Family." + member, family(member));
            if (sentenceOf(member) == FigureSentence.ABOUT) {
                words.put("About." + member, about(member));
            }
        }
        for (Fact member : Fact.values()) {
            words.put("Fact." + member, fact(member));
            words.put("Phrase." + member, of("speed_phrase_", member));
            if (member.kind().limit()) {
                words.put("PhraseNone." + member, of("speed_phrase_none_", member));
            }
        }
        for (FactLine member : FactLine.values()) words.put("FactLine." + member, member.words());
        for (Disturbance.Reason member : Disturbance.Reason.values()) words.put("Reason." + member, reason(member));
        for (Disturbance.Judgement.State member : Disturbance.Judgement.State.values()) {
            words.put("State." + member, state(member));
        }
        for (LeftOutReason member : LeftOutReason.values()) words.put("LeftOutReason." + member, leftOut(member));
        for (Failure member : Failure.values()) words.put("Failure." + member, failure(member));
        for (DriveMark member : DriveMark.values()) words.put("DriveMark." + member, mark(member));
        for (ProgressListener.Stage member : ProgressListener.Stage.values()) {
            words.put("Stage." + member, stage(member, 1, 1));
        }
        for (SystemKind member : SystemKind.values()) words.put("SystemKind." + member, valueWords(member));
        for (FactValues.MachineKind member : FactValues.MachineKind.values()) words.put("MachineKind." + member,
            valueWords(member));
        for (FactValues.ContainerKind member : FactValues.ContainerKind.values()) words.put("ContainerKind." + member,
            valueWords(member));
        for (FactValues.Hypervisor member : FactValues.Hypervisor.values()) words.put("Hypervisor." + member,
            valueWords(member));
        for (FactValues.PowerSource member : FactValues.PowerSource.values()) words.put("PowerSource." + member,
            valueWords(member));
        for (FactValues.DriveKind member : FactValues.DriveKind.values()) words.put("DriveKind." + member,
            valueWords(member));
        for (FactValues.Layout member : FactValues.Layout.values()) words.put("Layout." + member,
            valueWords(member));
        for (FactValues.FileSystemKind member : FactValues.FileSystemKind.values()) {
            words.put("FileSystemKind." + member, valueWords(member));
        }
        for (ResultFile.Unreadable.Why member : ResultFile.Unreadable.Why.values()) {
            words.put("Unreadable." + member, unreadable(member));
        }
        for (Comparison.NotCompared member : Comparison.NotCompared.values()) {
            words.put("NotCompared." + member, beside(member));
        }
        for (SpeedOutcome member : SpeedOutcome.values()) words.put("SpeedOutcome." + member, member.words());
        for (SpeedRuns.Skip member : SpeedRuns.Skip.values()) words.put("Skip." + member, member.words());
        for (SpeedRuns.OwnReason member : SpeedRuns.OwnReason.values()) {
            words.put("OwnReason." + member, member.words());
        }
        return words;
    }
}
