package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A machine's sshd and the addresses Hohenheim never bans: its per-source penalties exempt exactly
 * {@link ProtectedVisitors#ranges}, written through the privileged helper's ssh-penalties arm and read back as sshd
 * itself answers.
 *
 * AIDEV-NOTE: ON for every machine whose helper answers the arm: this is safety of access, not a new outside write.
 * Every minute, whatever roles the Hohenheim has: the minute reading settles it (UsageTrouble#settle) where that runs,
 * KeepSshPenalties everywhere else, never both. The helper is asked where the ranges changed since it last was, every
 * {@link #RETRY} while it refused, and every {@link #LOOK} to find a hand edit; the arm writes and reloads only where its file differs, checks
 * the whole configuration with sshd before it takes effect and puts back what stood where that check fails. One state
 * per MACHINE, on the record it is driven through (ServerMachines#shellRecord), as ProcessorBoost's.
 *
 * AIDEV-NOTE: absence of evidence is no answer. An unprivileged controller asks a machine only where its stored helper
 * check names a helper (a machine never checked is never claimed); a root shell probes the helper first. An answer that
 * is neither the arm's nor a refusal in the helper's words (the machine did not answer) records nothing, and the next
 * minute asks again. Nothing else of Hohenheim counts on sshd penalising an address of the set: the sshd journal
 * watcher (SshAuthWatcher) reads authentication failures, which sshd still logs for an exempt address.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshPenalties {

    /** The capabilities key of a machine's state, on the record it is driven through. */
    static final String KEY = "ssh_penalties";

    /** The read line this says. */
    public static final String READ_SSH = "ssh_penalties";

    /** sshd's own configuration, which the arm reads for the keyword and never writes (the helper's SSH_CONFIG). */
    public static final String CONFIG = "/etc/ssh/sshd_config";

    /** sshd's folder of drop-ins, which Debian includes first, in name order (the helper's SSH_DROP_INS). */
    public static final String DROP_INS = "/etc/ssh/sshd_config.d";

    /** The one file the arm writes; named before the others, as sshd keeps the first value it reads of a keyword. */
    public static final String FILE = DROP_INS + "/10-hohenheim-never-penalised.conf";

    /** The interim file written by hand on Gobelijn on 2026-12-16 before this existed, which the arm removes. */
    public static final String INTERIM = DROP_INS + "/50-own-addresses-never-penalised.conf";

    /** How long a refused machine waits before it is asked again with the same ranges. */
    public static final Duration RETRY = Duration.ofMinutes(15);

    /** How long a machine whose ranges did not change waits before it is asked again, which finds a hand edit. */
    public static final Duration LOOK = Duration.ofHours(1);

    /** The arm's line for a machine without sshd. */
    public static final String ABSENT_LINE = "sshd none";

    /** The arm's line for an sshd without per-source penalties. */
    public static final String NO_PENALTIES_LINE = "penalties none";

    /** How the arm starts the line of what sshd exempts, followed by the list or {@link #NONE}. */
    public static final String EXEMPT = "exempt ";

    /** How the arm starts the line of another file setting the keyword, followed by its path. */
    public static final String FOREIGN = "foreign ";

    /** What sshd -T answers for an empty list. */
    public static final String NONE = "none";

    /** How long one ask is waited for: two sshd reads, its check and its reload. */
    private static final long ASK_SECONDS = 60;

    private static final PrivilegedHelper.Verb VERB = PrivilegedHelper.Verb.SSH_PENALTIES;

    /** How the helper starts a refusal. */
    private static final String REFUSED = "hohenheim-helper: refused: ";

    /** What a machine's sshd answered. */
    public enum Sshd {

        /** It penalises per source and exempts what {@link State#exempt} says. */
        PENALISES("penalises"),

        /** It knows no per-source penalties (before OpenSSH 9.8): nothing to exempt, nothing written. */
        NO_PENALTIES("no_penalties"),

        /** The machine has no sshd: nothing written. */
        ABSENT("absent"),

        /** The machine has no privileged helper Hohenheim may run: nothing can be asked. */
        NO_HELPER("no_helper");

        private final String token;

        Sshd(@NonNull String token) {
            this.token = token;
        }

        public @NonNull String token() {
            return this.token;
        }

        /** @return the member a stored token names, null for one this build does not know */
        static @Nullable Sshd ofToken(@Nullable Object token) {
            return StoredEnum.fromStored(values(), sshd -> sshd.token, Texts.stringOrNull(token),
                "SSH penalties state", "a server's penalties");
        }
    }

    /** Why the last ask was refused, in the helper's words, since when. */
    public record Refusal(@NonNull String words, @NonNull Instant since) {
    }

    /**
     * A machine's sshd as it last answered.
     *
     * @param wanted       the ranges Hohenheim never bans, as last asked of the machine
     * @param sshd         what the machine answered, null for never
     * @param exempt       what sshd exempts from its penalties as {@code sshd -T} answered, empty for nothing
     * @param foreign      the other files setting the keyword, which Hohenheim never edits
     * @param answeredAt   when the machine answered that, null for never
     * @param refusal      why the last ask was refused, null where it was not
     * @param troubleSince since when the machine's sshd may penalise an address of the set, null while it may not
     * @param at           when the helper was last asked
     */
    public record State(@NonNull List<String> wanted, @Nullable Sshd sshd, @NonNull List<String> exempt,
                        @NonNull List<String> foreign, @Nullable Instant answeredAt, @Nullable Refusal refusal,
                        @Nullable Instant troubleSince, @NonNull Instant at) {

        public State {
            wanted = List.copyOf(wanted);
            exempt = List.copyOf(exempt);
            foreign = List.copyOf(foreign);
        }

        /** @return whether sshd answered that it exempts exactly the ranges asked */
        public boolean inForce() {
            return this.sshd == Sshd.PENALISES && Set.copyOf(this.exempt).equals(Set.copyOf(this.wanted));
        }

        /** @return whether sshd may penalise an address of the set: the last ask refused, or it exempts another list */
        public boolean troubled() {
            return this.refusal != null || this.sshd == Sshd.PENALISES && !this.inForce();
        }
    }

    private SshPenalties() {
    }

    // -- the minute --------------------------------------------------------------------------------------------------

    /**
     * Settles a machine's minute: its helper asked where {@link #due}, what it answered recorded on the record given
     * (not saved), only where that record is the one the machine is driven through.
     */
    public static void settle(@NonNull Row server, @NonNull Instant at) {
        State told = told(server, at);
        if (told != null) {
            keep(server, told, at);
        }
    }

    /**
     * Tells a machine's sshd where {@link #due}, through the record it is driven through alone; records nothing
     * ({@link #keep}).
     *
     * @return what the machine answered, null where it was not asked or gave no answer
     */
    private static @Nullable State told(@NonNull Row server, @NonNull Instant at) {
        if (!drives(server)) {
            return null;
        }
        List<String> wanted = ProtectedVisitors.ranges();
        State before = stateOf(server);
        return due(before, wanted, at) || before != null && HelperRefusals.outgrown(server, VERB,
            before.sshd() == Sshd.NO_HELPER ? PrivilegedHelper.MISSING
                : before.refusal() == null ? null : before.refusal().words()) ? asked(server, wanted, before, at) : null;
    }

    /** Records what a machine answered on the record given, without saving it. */
    private static void keep(@NonNull Row server, @NonNull State told, @NonNull Instant at) {
        HostPreflight.recordKeyed(server, Map.of(KEY, toMap(told)), at);
    }

    /** @return whether the record is the one its machine is driven through, which alone keeps its state */
    public static boolean drives(@NonNull Row server) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        return through != null && Objects.equals(through.get(HostModel.ID), server.get(HostModel.ID));
    }

    /** @return whether the machine is asked now: never asked, other ranges, a refusal past its wait, or a look due */
    static boolean due(@Nullable State before, @NonNull List<String> wanted, @NonNull Instant at) {
        return before == null || !before.wanted().equals(wanted)
            || before.refusal() != null && !at.isBefore(before.at().plus(RETRY))
            || !at.isBefore(before.at().plus(LOOK));
    }

    /** @return what the machine answered now, null where it gave no answer (nothing is claimed then) */
    private static @Nullable State asked(@NonNull Row server, @NonNull List<String> wanted, @Nullable State before,
                                         @NonNull Instant at) {
        HostShell shell = HostShell.forHost(server);
        if (shell.elevated()) {
            HostShell.Result probed = shell.run(PrivilegedHelper.probe(VERB), 30);
            PrivilegedHelper.Probed helper = probed.ok() ? PrivilegedHelper.Probed.of(probed.text()) : null;
            if (helper == null) {
                return null;
            }
            switch (helper) {
                case MISSING -> {
                    return answered(before, wanted, Sshd.NO_HELPER, List.of(), List.of(), at);
                }
                case OLDER -> {
                    return refused(before, wanted, PrivilegedHelper.TOO_OLD, at);
                }
                case ANSWERS -> {
                }
            }
        } else {
            if (HostPreflight.storedFindingOf(server, PrivilegedHelperCheck.NAME) == null) {
                return null;
            }
            if (PrivilegedHelperCheck.runsNone(server)) {
                return answered(before, wanted, Sshd.NO_HELPER, List.of(), List.of(), at);
            }
        }
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, VERB, "write",
            String.join(",", wanted)), ASK_SECONDS);
        String text = result.text();
        HelperRefusals.heard(server, VERB, result.ok() ? null : text);
        if (!result.ok()) {
            if (text.contains(PrivilegedHelper.MISSING)) {
                return answered(before, wanted, Sshd.NO_HELPER, List.of(), List.of(), at);
            }
            if (text.contains(PrivilegedHelper.TOO_OLD) || text.contains(REFUSED)) {
                String said = PrivilegedHelper.saidBy(text);
                Blast.log("SSH PENALTIES:", server.get(HostModel.NAME), "- the helper refused:", said);
                return refused(before, wanted, said.isBlank() ? "-" : said, at);
            }
            Blast.log("SSH PENALTIES:", server.get(HostModel.NAME), "gave no answer -", PrivilegedHelper.saidBy(text));
            return null;
        }
        return parsed(before, wanted, text, at);
    }

    /** @return the state the arm's printout says, null for a printout that says none of its answers */
    private static @Nullable State parsed(@Nullable State before, @NonNull List<String> wanted, @NonNull String text,
                                          @NonNull Instant at) {
        Sshd sshd = null;
        List<String> exempt = new ArrayList<>();
        List<String> foreign = new ArrayList<>();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.equals(ABSENT_LINE)) {
                sshd = Sshd.ABSENT;
            } else if (line.equals(NO_PENALTIES_LINE)) {
                sshd = Sshd.NO_PENALTIES;
            } else if (line.startsWith(FOREIGN)) {
                foreign.add(line.substring(FOREIGN.length()).trim());
            } else if (line.startsWith(EXEMPT)) {
                sshd = Sshd.PENALISES;
                String list = line.substring(EXEMPT.length()).trim();
                if (!list.equals(NONE)) {
                    for (String range : list.split(",")) {
                        if (!range.isBlank()) {
                            exempt.add(range.trim());
                        }
                    }
                }
            }
        }
        return sshd == null ? null : answered(before, wanted, sshd, exempt, foreign, at);
    }

    private static @NonNull State answered(@Nullable State before, @NonNull List<String> wanted, @NonNull Sshd sshd,
                                           @NonNull List<String> exempt, @NonNull List<String> foreign,
                                           @NonNull Instant at) {
        State now = new State(wanted, sshd, exempt, foreign, at, null, null, at);
        return now.troubled() ? new State(wanted, sshd, exempt, foreign, at, null, troubleSince(before, at), at) : now;
    }

    private static @NonNull State refused(@Nullable State before, @NonNull List<String> wanted, @NonNull String words,
                                          @NonNull Instant at) {
        Instant since = before != null && before.refusal() != null ? before.refusal().since() : at;
        return new State(wanted, before == null ? null : before.sshd(), before == null ? List.of() : before.exempt(),
            before == null ? List.of() : before.foreign(), before == null ? null : before.answeredAt(),
            new Refusal(words.replaceFirst("\\.$", ""), since), troubleSince(before, at), at);
    }

    /** @return when the trouble started: the one before while it lasts, else now */
    private static @NonNull Instant troubleSince(@Nullable State before, @NonNull Instant at) {
        return before != null && before.troubleSince() != null ? before.troubleSince() : at;
    }

    // -- what is stored ----------------------------------------------------------------------------------------------

    /** @return the machine state kept on a record, null where none is (another record of the machine keeps it) */
    public static @Nullable State stateOf(@NonNull Row record) {
        if (!(record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> stored)) {
            return null;
        }
        Instant at = instant(stored.get("at"));
        if (at == null) {
            return null;
        }
        Refusal refusal = null;
        if (stored.get("refusal") instanceof Map<?, ?> one && one.get("words") instanceof String words
                && instant(one.get("since")) != null) {
            refusal = new Refusal(words, Objects.requireNonNull(instant(one.get("since"))));
        }
        return new State(texts(stored.get("wanted")), Sshd.ofToken(stored.get("sshd")), texts(stored.get("exempt")),
            texts(stored.get("foreign")), instant(stored.get("answered_at")), refusal,
            instant(stored.get("trouble_since")), at);
    }

    private static @NonNull Map<String, Object> toMap(@NonNull State state) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("wanted", state.wanted());
        map.put("sshd", state.sshd() == null ? null : state.sshd().token());
        map.put("exempt", state.exempt());
        map.put("foreign", state.foreign());
        map.put("answered_at", state.answeredAt() == null ? null : state.answeredAt().toString());
        if (state.refusal() != null) {
            Map<String, Object> refusal = new LinkedHashMap<>();
            refusal.put("words", state.refusal().words());
            refusal.put("since", state.refusal().since().toString());
            map.put("refusal", refusal);
        }
        map.put("trouble_since", state.troubleSince() == null ? null : state.troubleSince().toString());
        map.put("at", state.at().toString());
        return map;
    }

    private static @NonNull List<String> texts(@Nullable Object stored) {
        List<String> texts = new ArrayList<>();
        if (stored instanceof List<?> list) {
            for (Object each : list) {
                if (each instanceof String text) {
                    texts.add(text);
                }
            }
        }
        return texts;
    }

    private static @Nullable Instant instant(@Nullable Object stored) {
        if (stored == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(stored));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    // -- what a person reads -----------------------------------------------------------------------------------------

    /**
     * @return the one line of a machine's sshd: what it exempts as it answered and when, or why there is nothing to
     *         exempt, then the other files setting the keyword and a refusal; null for a machine never asked
     */
    public static @Nullable Microcopy words(@NonNull State state) {
        if (state.sshd() == null && state.refusal() == null) {
            return null;
        }
        Microcopy line;
        if (state.sshd() == null) {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_not_told");
        } else {
            line = switch (state.sshd()) {
                case PENALISES -> state.inForce()
                    ? HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_exempt").withArg("count", state.exempt().size())
                        .withArg("at", Objects.requireNonNullElse(state.answeredAt(), state.at()))
                        .withArg("ranges", String.join(", ", state.exempt()))
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_other")
                        .withArg("at", Objects.requireNonNullElse(state.answeredAt(), state.at()))
                        .withArg("exempt", exemptWords(state.exempt())).withArg("count", state.wanted().size())
                        .withArg("ranges", String.join(", ", state.wanted()));
                case NO_PENALTIES -> HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_no_penalties");
                case ABSENT -> HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_absent");
                case NO_HELPER -> HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_no_helper");
            };
        }
        List<Microcopy> said = new ArrayList<>(List.of(line));
        if (!state.foreign().isEmpty()) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_foreign")
                .withArg("files", String.join(", ", state.foreign())));
        }
        if (state.refusal() != null) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_read_refused")
                .withArg("since", state.refusal().since()).withArg("words", state.refusal().words()));
        }
        return Microcopy.concat(said);
    }

    /** @return what sshd exempts, as a sentence names it: its ranges, or nothing */
    public static @NonNull Microcopy exemptWords(@NonNull List<String> exempt) {
        return exempt.isEmpty() ? HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_exempt_nothing")
            : Microcopy.literal(String.join(", ", exempt));
    }

    /** The read lines of servers' sshd: one line each, from the record their machine is driven through. */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server, all));
            State state = through == null ? null : stateOf(through);
            return ServerMachines.line(READ_SSH, access, state == null ? null : words(state));
        });
    }
}
