package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Which keys open which account of a machine over SSH, as its accounts' own files say, read through the privileged
 * helper's ssh-keys arm every {@link #LOOK} and kept on the record the machine is driven through; and the names people
 * gave them. When one was used is SshSignIns'.
 *
 * AIDEV-NOTE: a file never says when a key was put in it, only when it last changed. So a key has a moment it was added
 * at only where an earlier reading of the same account did not have it; else it is said to be not known. An answer cut
 * off, and an account that could not be read, change nothing that was known.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshKeys {

    /** The capabilities keys: what the machine said, and the names by fingerprint. */
    static final String KEY = "ssh_keys";
    static final String NAMES = "ssh_key_names";

    /** How long an answer holds, and how long a machine that gave none waits. */
    static final Duration LOOK = Duration.ofHours(1);
    static final Duration RETRY = Duration.ofMinutes(15);

    private static final int MOST_KEYS = 500;
    private static final int LONGEST_NAME = 60;
    private static final long ASK_SECONDS = 60;
    private static final PrivilegedHelper.Verb VERB = PrivilegedHelper.Verb.SSH_KEYS;

    /**
     * One key that opens one account.
     *
     * @param limited     whether its line has options of its own, such as one command it may run
     * @param fileChanged when the file it stands in last changed, which says nothing of this key alone
     * @param comment     what whoever made it wrote behind it, empty for nothing; no proof of whose it is
     * @param seen        when a reading first had it
     * @param added       when it was put there, null where no earlier reading of the account was without it
     */
    public record Key(@NonNull String account, @NonNull String fingerprint, @NonNull String type, boolean limited,
                      @NonNull Instant fileChanged, @NonNull String comment, @NonNull Instant seen,
                      @Nullable Instant added) {
    }

    /**
     * What a machine last said.
     *
     * @param askedAt when it was last asked
     * @param readAt  when it last answered whole, null for never
     * @param trouble why the last ask came to nothing, null where it was answered
     * @param also    by what else its sshd lets in: "command", "certificates"
     * @param unread  the accounts it could not read
     * @param proofs  the keys Hohenheim itself proved with since the machine started (SshPasswords)
     */
    public record State(@NonNull Instant askedAt, @Nullable Instant readAt, @Nullable String trouble,
                        @NonNull List<Key> keys, @NonNull List<String> also, @NonNull List<String> unread,
                        @NonNull List<String> proofs) {

        /** @return the key as it opens this account, null for one no file of the account held */
        public @Nullable Key of(@NonNull String account, @NonNull String fingerprint) {
            return this.keys.stream().filter(key -> key.account().equals(account)
                && key.fingerprint().equals(fingerprint)).findFirst().orElse(null);
        }
    }

    private SshKeys() {
    }

    /** Reads a machine's keys on the record given (not saved), where due and only where it is driven through it. */
    public static void settle(@NonNull Row server, @NonNull Instant at) {
        State before = stateOf(server);
        if (MemoryGuard.watches(server) && (before == null || !at.isBefore(before.askedAt().plus(
                before.trouble() == null ? LOOK : RETRY)))) {
            State said = asked(server, before, at);
            // Cut off as this process stops: the machine said nothing, and the next start asks it.
            if (!Thread.currentThread().isInterrupted()) {
                keep(server, said, at);
            }
        }
    }

    /**
     * Reads a machine's keys now and keeps what it said.
     *
     * @return null where it did not answer whole, so nothing is known of now
     */
    public static @Nullable State readNow(@NonNull Row server) {
        Instant at = Now.instant();
        State said = asked(server, stateOf(server), at);
        ServerRecords.change(server.get(HostModel.ID), stored -> keep(stored, said, at));
        return said.trouble() == null ? said : null;
    }

    private static @NonNull State asked(@NonNull Row server, @Nullable State before, @NonNull Instant at) {
        HostShell shell = HostShell.forHost(server);
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, VERB), ASK_SECONDS);
        String text = result.text();
        List<String> lines = text.lines().map(String::trim).toList();
        HelperRefusals.heard(server, VERB, result.ok() ? null : text);
        if (!result.ok() || !lines.contains("read") && !lines.contains("sshd none")) {
            String said = PrivilegedHelper.saidBy(text);
            Blast.log("SSH KEYS:", server.get(HostModel.NAME), "-", said);
            return new State(at, before == null ? null : before.readAt(), said.isBlank() ? "-" : said,
                before == null ? List.of() : before.keys(), before == null ? List.of() : before.also(),
                before == null ? List.of() : before.unread(), before == null ? List.of() : before.proofs());
        }
        List<Key> keys = new ArrayList<>();
        List<String> also = new ArrayList<>();
        List<String> unread = new ArrayList<>();
        List<String> proofs = new ArrayList<>();
        for (String line : lines) {
            String[] parts = line.split(" ", 7);
            switch (parts[0]) {
                case "key" -> {
                    if (parts.length >= 6 && RawValues.parsedLong(parts[5]) != null && keys.size() < MOST_KEYS
                            && keys.stream().noneMatch(key -> key.account().equals(parts[1])
                                && key.fingerprint().equals(parts[2]))) {
                        keys.add(found(parts, before, at));
                    }
                }
                case "also" -> also.add(line.substring("also ".length()));
                case "unread" -> unread.add(line.substring("unread ".length()));
                case "proof" -> proofs.add(line.substring("proof ".length()));
                default -> {
                }
            }
        }
        if (before != null) {
            before.keys().stream().filter(key -> unread.contains(key.account()) && keys.stream().noneMatch(found ->
                found.account().equals(key.account()) && found.fingerprint().equals(key.fingerprint())))
                .forEach(keys::add);
        }
        return new State(at, at, null, keys, also, unread, proofs);
    }

    private static @NonNull Key found(@NonNull String[] parts, @Nullable State before, @NonNull Instant at) {
        Instant changed = Instant.ofEpochSecond(Objects.requireNonNull(RawValues.parsedLong(parts[5])));
        Key known = before == null ? null : before.of(parts[1], parts[2]);
        Instant earlier = before == null || before.unread().contains(parts[1]) ? null : before.readAt();
        Instant added = known != null ? known.added() : earlier == null ? null
            : changed.isAfter(earlier) && !changed.isAfter(at) ? changed : at;
        return new Key(parts[1], parts[2], parts[3], "limited".equals(parts[4]), changed,
            parts.length > 6 ? parts[6] : "", known == null ? at : known.seen(), added);
    }

    // -- what is stored ----------------------------------------------------------------------------------------------

    /** @return what the record's machine last said, null for one never asked */
    public static @Nullable State stateOf(@NonNull Row record) {
        Map<String, Object> stored = RawValues.map(HostPreflight.storedMap(record, null).get(KEY));
        Instant asked = HeldSetting.instant(stored.get("asked"));
        if (asked == null) {
            return null;
        }
        List<Key> keys = new ArrayList<>();
        for (Object each : RawValues.list(stored.get("keys"))) {
            Map<String, Object> key = RawValues.map(each);
            Instant changed = HeldSetting.instant(key.get("changed"));
            Instant seen = HeldSetting.instant(key.get("seen"));
            if (changed != null && seen != null) {
                keys.add(new Key(RawValues.trimmed(key.get("account")), RawValues.trimmed(key.get("key")),
                    RawValues.trimmed(key.get("type")), Boolean.TRUE.equals(key.get("limited")), changed,
                    RawValues.trimmed(key.get("comment")), seen, HeldSetting.instant(key.get("added"))));
            }
        }
        return new State(asked, HeldSetting.instant(stored.get("read")),
            stored.get("trouble") instanceof String trouble ? trouble : null, keys, texts(stored.get("also")),
            texts(stored.get("unread")), texts(stored.get("proofs")));
    }

    private static @NonNull List<String> texts(@Nullable Object stored) {
        return RawValues.list(stored).stream().map(String::valueOf).toList();
    }

    private static void keep(@NonNull Row server, @NonNull State state, @NonNull Instant at) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("asked", state.askedAt().toString());
        map.put("read", state.readAt() == null ? null : state.readAt().toString());
        map.put("trouble", state.trouble());
        List<Map<String, Object>> keys = new ArrayList<>();
        for (Key key : state.keys()) {
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("account", key.account());
            each.put("key", key.fingerprint());
            each.put("type", key.type());
            each.put("limited", key.limited());
            each.put("changed", key.fileChanged().toString());
            each.put("comment", key.comment());
            each.put("seen", key.seen().toString());
            each.put("added", key.added() == null ? null : key.added().toString());
            keys.add(each);
        }
        map.put("keys", keys);
        map.put("also", state.also());
        map.put("unread", state.unread());
        map.put("proofs", state.proofs());
        HostPreflight.recordKeyed(server, Map.of(KEY, map), at);
    }

    // -- the names people gave ---------------------------------------------------------------------------------------

    /** @return the start of a key's fingerprint, by which people tell keys apart; what is no longer is whole */
    public static @NonNull String shortOf(@NonNull String fingerprint) {
        return fingerprint.length() > 15 ? fingerprint.substring(0, 15) : fingerprint;
    }

    /** @return the name a person gave a key on this machine, null for none */
    public static @Nullable String nameOf(@NonNull Row through, @NonNull String fingerprint) {
        return RawValues.map(HostPreflight.storedMap(through, null).get(NAMES)).get(fingerprint)
            instanceof String name ? name : null;
    }

    /**
     * Gives a key of a server's machine a name, or takes it off again.
     *
     * @param field what a refusal names
     * @param name  null or blank for none
     * @throws Violations when no account of the machine has such a key, or the name is too long
     */
    public static void name(@NonNull Row server, @NonNull String field, @NonNull String fingerprint,
                            @Nullable String name) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        State state = through == null ? null : stateOf(through);
        if (state == null || state.keys().stream().noneMatch(key -> key.fingerprint().equals(fingerprint))) {
            throw Violations.ofField(field, fingerprint, HohenheimMicrocopy.VIOLATIONS.of("ssh_key_unknown"));
        }
        String given = name == null ? "" : name.strip();
        if (given.length() > LONGEST_NAME) {
            throw Violations.ofField(field, name, HohenheimMicrocopy.VIOLATIONS.of("ssh_key_name_long")
                .withArg("most", LONGEST_NAME));
        }
        ServerRecords.change(through.get(HostModel.ID), stored -> {
            Map<String, Object> names = new LinkedHashMap<>(RawValues.map(HostPreflight.storedMap(stored, null)
                .get(NAMES)));
            if (given.isEmpty()) {
                names.remove(fingerprint);
            } else {
                names.put(fingerprint, given);
            }
            HostPreflight.recordKeyed(stored, Map.of(NAMES, names), Now.instant());
        });
    }
}
