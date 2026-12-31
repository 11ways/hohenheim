package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.orm.field.StringField;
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

/**
 * A machine's own sshd going on asking for a password and refusing every one, right or wrong, whoever's it is: who
 * tries one is seen (SshAuthLine) and nobody gets in by it, through the privileged helper's ssh-passwords arm.
 *
 * AIDEV-NOTE: ON for every machine unless a person switched it off. By itself it only starts where nobody could still
 * sign in with a password: the arm else names them and writes nothing, which needs attention until a person switches
 * it on or their passwords are gone. The arm proves over a new connection that a key gets in, before and after, and
 * puts back what stood by itself. Only the machine's own sshd: a machine that is a container itself is left alone, and
 * so are the containers and guests on it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshPasswords {

    /** The capabilities key of a machine's answer, on the record it is driven through. */
    static final String KEY = "ssh_passwords";

    /** server_set's argument: {@link MachineSwitch#ON} or {@link MachineSwitch#OFF}. */
    public static final String PASSWORDS = "ssh_passwords";

    /** server_set's entry for {@link #PASSWORDS}. */
    public static final FormEntry PASSWORDS_ENTRY = Plain.of(StringField.builder(PASSWORDS)
        .help(HohenheimMicrocopy.HELP.of("server_ssh_passwords")).build());

    /** The read line this says. */
    public static final String READ_PASSWORDS = "ssh_passwords";

    /** What the arm is told where no person chose: on, unless somebody could still sign in with a password. */
    public static final String AUTO = "auto";

    /** The drop-in, the PAM service and its file the arm writes. */
    public static final String FILE = SshPenalties.DROP_INS + "/05-hohenheim-passwords.conf";
    public static final String SERVICE = "hohenheim-sshd";
    public static final String PAM = "/etc/pam.d/" + SERVICE;

    /** How long a machine that refused, or where somebody still could, waits before it is asked again. */
    public static final Duration RETRY = Duration.ofMinutes(15);
    static final Duration LOOK = Duration.ofHours(1);

    /** How long one ask is waited for: a key tried over new connections before and after, and after a way back. */
    private static final long ASK_SECONDS = 150;

    /** How the helper starts a refusal. */
    private static final String REFUSED = "hohenheim-helper: refused: ";

    private static final PrivilegedHelper.Verb VERB = PrivilegedHelper.Verb.SSH_PASSWORDS;

    /** The choice for a machine. */
    public static final MachineSwitch SWITCH = new MachineSwitch("ssh_passwords_chosen", PASSWORDS, VERB,
        "ssh_passwords_unknown", SshPasswords::settle);

    /** What a machine's sshd does with a password, each by the line the arm says it in. */
    public enum Sshd {

        /** It asks for one and refuses every one. */
        REFUSED("passwords refused"),

        /** It asks for one and may accept it: the line goes on with who has one, if anybody. */
        ASKED("passwords asked"),

        /** It asks for none. */
        UNASKED("passwords unasked"),

        /** Nothing was written, as somebody could still sign in with one: the line goes on with their names. */
        PEOPLE("passwords people"),

        /** The machine is a container itself: its sshd is never touched. */
        CONTAINED("passwords contained"),

        /** An sshd that knows no PAM service of its own choosing (before OpenSSH 9.8): nothing written. */
        OLD("passwords old"),

        /** The machine has no sshd. */
        ABSENT("sshd none");

        private final String line;

        Sshd(@NonNull String line) {
            this.line = line;
        }

        public @NonNull String line() {
            return this.line;
        }

        static @Nullable Sshd ofStored(@Nullable Object stored) {
            return StoredEnum.fromStored(values(), sshd -> sshd.line, Texts.stringOrNull(stored),
                "SSH passwords state", "a server's passwords over SSH");
        }
    }

    /**
     * A machine's sshd as it last answered.
     *
     * @param sshd    what it answered, null for never
     * @param people  who could still sign in with a password when it answered
     * @param refusal why the last ask was refused, in the helper's words, null where it was not
     * @param asked   what the machine was last told: on, off or auto
     * @param at      when
     * @param since   since when it should refuse every password and is not known to, null while it does or need not
     * @param refuses since when it refuses every password without a break as far as its answers tell, null where it is
     *                not known to
     */
    public record State(@Nullable Sshd sshd, @NonNull List<String> people, @Nullable String refusal,
                        @NonNull String asked, @NonNull Instant at, @Nullable Instant since,
                        @Nullable Instant refuses) {

        public State {
            people = List.copyOf(people);
        }
    }

    private SshPasswords() {
    }

    // -- the minute --------------------------------------------------------------------------------------------------

    /**
     * Settles a machine's minute on the record given (not saved), only where its machine is driven through it.
     *
     * AIDEV-NOTE: absence of evidence is no answer: one that is neither the arm's nor a refusal records nothing.
     */
    public static void settle(@NonNull Row server, @NonNull Instant at) {
        if (!MemoryGuard.watches(server)) {
            return;
        }
        State before = stateOf(server);
        MachineSwitch.Chosen chosen = SWITCH.chosenOf(server);
        String asked = !chosen.on() ? MachineSwitch.OFF : chosen.made() ? MachineSwitch.ON : AUTO;
        if (before != null && before.asked().equals(asked) && !HelperRefusals.outgrown(server, VERB, before.refusal())
                && at.isBefore(before.at().plus(before.refusal() == null && before.sshd() != Sshd.PEOPLE ? LOOK
                    : RETRY))) {
            return;
        }
        HostShell shell = HostShell.forHost(server);
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, VERB, "write", asked), ASK_SECONDS);
        String text = result.text();
        HelperRefusals.heard(server, VERB, result.ok() ? null : text);
        Instant since = before != null && before.since() != null ? before.since() : at;
        if (!result.ok()) {
            String said = PrivilegedHelper.saidBy(text);
            Blast.log("SSH PASSWORDS:", server.get(HostModel.NAME), "-", said);
            // An older helper is said where helpers are (HostAttention#helpersBehind) and establishes nothing here.
            boolean old = PrivilegedHelper.lacks(text);
            if (old || text.contains(REFUSED)) {
                keep(server, new State(before == null ? null : before.sshd(), before == null ? List.of()
                    : before.people(), said.isBlank() ? "-" : said.replaceFirst("\\.$", ""), asked, at,
                    old || !chosen.on() ? null : since, null), at);
            }
            return;
        }
        // The arm says "written" where something else stood until now, a hand edit it put right among them.
        boolean written = text.lines().map(String::trim).anyMatch("written"::equals);
        Instant refuses = before != null && before.refuses() != null && !written ? before.refuses() : at;
        for (String line : text.lines().map(String::trim).toList()) {
            for (Sshd sshd : Sshd.values()) {
                if (line.equals(sshd.line()) || line.startsWith(sshd.line() + " ")) {
                    String names = line.substring(sshd.line().length()).trim();
                    List<String> people = names.isEmpty() ? List.of() : List.of(names.split(","));
                    keep(server, new State(sshd, people, null, asked, at, sshd == Sshd.PEOPLE ? since : null,
                        sshd == Sshd.REFUSED ? refuses : null), at);
                }
            }
        }
    }

    // -- what is stored and read -------------------------------------------------------------------------------------

    /** @return the state kept on a record, null where none is (another record of the machine keeps it) */
    public static @Nullable State stateOf(@NonNull Row record) {
        if (!(HostPreflight.storedMap(record, null).get(KEY) instanceof Map<?, ?> stored)) {
            return null;
        }
        Instant at = HeldSetting.instant(stored.get("at"));
        return at == null ? null : new State(Sshd.ofStored(stored.get("sshd")),
            stored.get("people") instanceof List<?> people ? people.stream().map(String::valueOf).toList() : List.of(),
            stored.get("refusal") instanceof String refusal ? refusal : null, Objects.toString(stored.get("asked"), ""),
            at, HeldSetting.instant(stored.get("since")), HeldSetting.instant(stored.get("refuses")));
    }

    private static void keep(@NonNull Row server, @NonNull State state, @NonNull Instant at) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sshd", state.sshd() == null ? null : state.sshd().line());
        map.put("people", state.people());
        map.put("refusal", state.refusal());
        map.put("asked", state.asked());
        map.put("at", state.at().toString());
        map.put("since", state.since() == null ? null : state.since().toString());
        map.put("refuses", state.refuses() == null ? null : state.refuses().toString());
        HostPreflight.recordKeyed(server, Map.of(KEY, map), at);
    }

    /**
     * @return since when the controller's own machine refuses every password over SSH, so one tried there since is
     *         nobody's who may sign in; null where it is switched off or not known to
     */
    public static @Nullable Instant refusedHereSince() {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOfMachine(ServerMachines.LOCAL));
        State state = through == null || !SWITCH.chosenOf(through).on() ? null : stateOf(through);
        return state == null ? null : state.refuses();
    }

    /** @return since when the record's machine should refuse every password and is not known to, null for no trouble */
    public static @Nullable Instant troubleOf(@NonNull Row server) {
        State state = stateOf(server);
        return state == null || !SWITCH.chosenOf(server).on() || !MemoryGuard.watches(server) ? null : state.since();
    }

    /** @return whether it refuses every password or will by itself: not switched off, nor waiting for who has one */
    public static boolean on(@NonNull Row through) {
        State state = stateOf(through);
        return SWITCH.chosenOf(through).on() && (state == null || state.sshd() != Sshd.PEOPLE);
    }

    /** @return who could still sign in with a password as the machine last said, and could not once it is switched on */
    public static @NonNull List<String> people(@NonNull Row through) {
        State state = stateOf(through);
        return state == null ? List.of() : state.people();
    }

    /** What signs a directory's accounts in, by the PAM module the arm names where an account's name stands. */
    private static final Map<String, String> PROGRAMS = Map.of("pam_winbind", "Samba", "pam_sss", "SSSD",
        "pam_ldap", "LDAP", "pam_krb5", "Kerberos");

    /**
     * Who could still sign in with a password, in words: accounts by their names, and a program that lets accounts of
     * its own in as that program with the PAM module it stands in, since no account of this server is what holds the
     * refusal back there.
     *
     * @param people as the machine said them ({@link State#people})
     */
    public static @NonNull Microcopy namesOf(@NonNull Collection<String> people) {
        List<String> accounts = people.stream().filter(name -> !PROGRAMS.containsKey(name)).toList();
        List<Microcopy> said = new ArrayList<>();
        if (!accounts.isEmpty()) {
            said.add(Microcopy.literal(String.join(", ", accounts)));
        }
        for (String name : people) {
            if (PROGRAMS.containsKey(name)) {
                said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_passwords_program")
                    .withArg("program", PROGRAMS.get(name)).withArg("module", name));
            }
        }
        return Microcopy.list(said);
    }

    /** @return whether a person has nothing to switch: a container, an sshd too old for it, or none */
    public static boolean unavailable(@NonNull Row through) {
        State state = stateOf(through);
        return state != null && (state.sshd() == Sshd.CONTAINED || state.sshd() == Sshd.OLD
            || state.sshd() == Sshd.ABSENT);
    }

    /** @return the line of the server's machine, null for one never asked */
    public static @Nullable Microcopy words(@NonNull Row through) {
        State state = stateOf(through);
        if (state == null) {
            return null;
        }
        MachineSwitch.Chosen chosen = SWITCH.chosenOf(through);
        String key = state.refusal() != null || state.sshd() == null ? "refused" : switch (state.sshd()) {
            case REFUSED -> "on";
            case ASKED -> state.people().isEmpty() ? "asked" : "asked_people";
            case UNASKED -> "unasked";
            case PEOPLE -> "people";
            case CONTAINED -> "contained";
            case OLD -> "old";
            case ABSENT -> "absent";
        };
        Microcopy line = HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_passwords_read_" + key)
            .withArg("words", Objects.toString(state.refusal(), "")).withArg("names", namesOf(state.people()));
        return chosen.on() || chosen.at() == null || chosen.by() == null ? line : Microcopy.sentences(List.of(line,
            HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_passwords_off_by")
                .withArg("by", chosen.by()).withArg("since", chosen.at())));
    }

    /** @return what server_set says after it switched this: the line as the machine answered; null where it did not */
    public static @Nullable Microcopy saidAfterSwitch(@NonNull Row server, @NonNull Collection<String> changed) {
        Row through = changed.contains(PASSWORDS) ? ServerMachines.shellRecord(ServerMachines.recordsOf(server)) : null;
        return through == null ? null : words(through);
    }

    /** The read lines of servers' passwords over SSH: one line each, from the record their machine is driven through. */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server, all));
            return ServerMachines.line(READ_PASSWORDS, access, through == null ? null : words(through));
        });
    }
}
