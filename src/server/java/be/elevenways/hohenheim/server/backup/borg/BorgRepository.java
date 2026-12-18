package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.security.SshKeyType;
import be.elevenways.zenit.server.storage.CommonStorageProblem;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageProblem;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What Hohenheim does with one Borg repository before any backup reaches it: the Test (a list of checks, writing
 * nothing), and the Save that creates the repository or attaches the one that is there.
 *
 * AIDEV-NOTE: the Test reads with {@code borg list --bypass-lock}: it takes no lock and writes nothing in the
 * repository, and its exit code (modern codes) says which of the board's cases it is (design BG0 section 5). Borg
 * answers the same for an empty folder and one holding other files ("is not a valid repository"), so the Test cannot
 * tell them apart without writing; the Save's {@code borg init} refuses a folder holding anything ("There is already
 * something at") and changes nothing in it, and that refusal is said then. Attaching runs only {@code list} and
 * {@code key export}: nothing in the repository changes.
 *
 * AIDEV-NOTE: ONE connection per Test once a key is confirmed. OpenSSH 9.8 and later penalise a source for
 * connections that end without signing in (PerSourcePenalties) and then refuse it for a while: a key scan before every
 * sign-in got Hohenheim's own test server to refuse it (run 134). So the key is scanned only while none is confirmed,
 * and then nothing else is tried; with a confirmed key the helper's ssh checks it itself (strict known_hosts holding
 * that one line), and "shows another key" is read from ssh's refusal. "Signed in" is said only on evidence: a Borg
 * exit past the connection, or the server's own words after the login.
 *
 * AIDEV-NOTE: the passphrase of a repository Hohenheim creates is stored (BorgKeys.pendingPassphrase) BEFORE
 * {@code borg init} runs: when the key export or the list right after it fails, the repository exists and that
 * passphrase is the only way in. The next Save of the same address finds it (BorgStorageKind.settingsOf) and attaches.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgRepository {

    /** How long a key scan, and so "did not answer", waits. */
    static final Duration ANSWER_WAIT = Duration.ofSeconds(10);

    /** How long one command of a Test or a Save may run. */
    static final Duration COMMAND_WAIT = Duration.ofMinutes(5);

    /** How many words a passphrase Hohenheim makes holds. */
    static final int PASSPHRASE_WORDS = 8;

    /** The modes in which a repository's backups are not encrypted, which Hohenheim refuses. */
    private static final Set<String> UNENCRYPTED = Set.of("none", "authenticated", "authenticated-blake2");

    private BorgRepository() {
    }

    /**
     * What the repository's own check found it to be.
     *
     * @param there whether a repository answers (false: none yet, Save creates one)
     * @param id    its id when it answers
     * @param mode  its encryption mode when it answers
     */
    public record Found(boolean there, @Nullable String id, @Nullable String mode) {
    }

    /**
     * One check of the repository.
     *
     * @param check     what it found, step by step
     * @param presented the server's key as its scan showed it while none was confirmed; null otherwise
     * @param found     what the repository is, null when the check stopped before asking it
     */
    public record Checked(@NonNull StorageCheck check, @Nullable String presented, @Nullable Found found) {
    }

    /**
     * What the check is given: where, how to sign in and to open it.
     *
     * @param storage     the storage's name, for the diagnostic
     * @param serverName  the server whose Docker runs the helper
     * @param hostKeyLine the confirmed host key, null while none was confirmed
     * @param privateKey  Hohenheim's private key for the repository's server
     * @param passphrase  the passphrase, null when none is held
     * @param keyFile     the repository's exported key, null when none was given
     * @param knownId     the repository id the storage holds, null before it was saved
     */
    public record Settings(@NonNull String storage, @NonNull String serverName, @NonNull BorgAddress address,
                           @Nullable String hostKeyLine, @NonNull String privateKey, @Nullable String passphrase,
                           @Nullable String keyFile, @Nullable String knownId) {

        @Override
        public @NonNull String toString() {
            return "Settings[" + this.storage + ", " + this.address.spelled() + "]";
        }
    }

    /**
     * The Test: reached, its key the confirmed one, signed in, Borg answered, the repository; stopping at the first
     * that fails, writing nothing. Without a confirmed key it scans the key and stops there; with one it makes one
     * connection, the helper's.
     */
    public static @NonNull Checked check(@NonNull Settings settings, @NonNull OutboundUrlGuard guard) {
        BorgAddress address = settings.address();
        List<StorageCheck.Step> steps = new ArrayList<>();
        InetAddress pinned = pinned(address, guard);
        if (pinned == null) {
            return unanswered(settings, steps, "no IPv4 address the storage may reach");
        }
        if (settings.hostKeyLine() == null) {
            HostKeys.Scan scan = HostKeys.scanAddress(pinned.getHostAddress(), address.port());
            if (scan.offer() == null) {
                return unanswered(settings, steps, scan.failure());
            }
            String presented = scan.offer().keyLine();
            steps.add(reached(address));
            steps.add(new StorageCheck.Step(words("borg_step_key_unconfirmed"),
                Microcopy.literal(fingerprintOf(presented)), false));
            return stopped(settings, steps, BorgStorageProblem.HOST_KEY_UNCONFIRMED, "its key is not confirmed yet",
                presented);
        }
        BorgHelper.Outcome listed;
        try {
            listed = BorgRuns.reading(address, () -> BorgHelper.run(settings.serverName(), address, pinned,
                secrets(settings, settings.passphrase()),
                List.of("list", "--json", "--bypass-lock", BorgHelper.REPOSITORY), COMMAND_WAIT));
        } catch (IOException notRun) {
            steps.add(new StorageCheck.Step(words("borg_step_not_run").withArg("server", settings.serverName()),
                Microcopy.literal(String.valueOf(notRun.getMessage())), false));
            return stopped(settings, steps, BorgStorageProblem.NOT_RUN, "Borg did not run: " + notRun.getMessage(),
                null);
        }
        return judged(settings, steps, listed);
    }

    /** Words the list's answer: reached, its key, signed in, Borg answered, then what the repository is. */
    private static @NonNull Checked judged(@NonNull Settings settings, @NonNull List<StorageCheck.Step> steps,
                                           BorgHelper.@NonNull Outcome listed) {
        BorgAddress address = settings.address();
        String errors = listed.errors();
        int exit = listed.exitCode();
        // A key was confirmed and nothing was scanned: nothing is presented for a confirmation.
        String presented = null;
        if (listed.killedForMemory()) {
            steps.add(new StorageCheck.Step(words("borg_step_memory"), words("borg_step_memory_detail")
                .withArg("setting", BorgHelper.memorySetting()), false));
            return stopped(settings, steps, BorgStorageProblem.NOT_RUN, "Borg was killed for memory", presented);
        }
        boolean connectionEnded = exit == 80 || exit == 81;
        if (connectionEnded && sshNeverConnected(errors)) {
            return unanswered(settings, steps, lastLine(errors));
        }
        if (connectionEnded && closedBeforeSignIn(errors)) {
            steps.add(new StorageCheck.Step(words("borg_step_closed_early").withArg("host", address.host()),
                words("borg_step_closed_early_detail").withArg("said", lastLine(errors)), false));
            return stopped(settings, steps, CommonStorageProblem.UNREACHABLE,
                "it closed the connection before the sign-in: " + lastLine(errors), presented);
        }
        steps.add(reached(address));
        if (connectionEnded && hostKeyRefused(errors)) {
            String shown = shownFingerprint(errors);
            steps.add(new StorageCheck.Step(words("borg_step_key_changed"), shown == null
                ? words("borg_step_key_changed_other_kind_detail")
                : words("borg_step_key_changed_detail").withArg("fingerprint", shown), false));
            return stopped(settings, steps, BorgStorageProblem.HOST_KEY_CHANGED,
                "it shows another key than the one confirmed" + (shown == null ? "" : ": " + shown), presented);
        }
        steps.add(new StorageCheck.Step(words("borg_step_key_confirmed"),
            Microcopy.literal(fingerprintOf(Objects.requireNonNull(settings.hostKeyLine()))), true));
        if (connectionEnded && errors.contains("Permission denied (")) {
            steps.add(new StorageCheck.Step(words("borg_step_key_refused"), words("borg_step_key_refused_detail")
                .withArg("key", BorgKeys.publicOf(settings.privateKey()).fileLine()), false));
            return stopped(settings, steps, CommonStorageProblem.CREDENTIALS_REFUSED,
                "the repository's server refused Hohenheim's key; add this public key there: "
                    + BorgKeys.publicOf(settings.privateKey()).fileLine(), presented);
        }
        // The server's own words after the login: a program that is no Borg, or none of that name.
        boolean notBorg = errors.contains("unexpected RPC data format")
            || connectionEnded && errors.contains("not found");
        if (connectionEnded && !notBorg) {
            // The connection ended and nothing says the login passed: never claimed signed in.
            steps.add(new StorageCheck.Step(words("borg_step_refused").withArg("code", String.valueOf(exit)),
                Microcopy.literal(lastLine(errors)), false));
            return stopped(settings, steps, CommonStorageProblem.REFUSED, "Borg exited " + exit + ": "
                + lastLine(errors), presented);
        }
        steps.add(new StorageCheck.Step(words("borg_step_signed_in"), null, true));
        if (notBorg) {
            steps.add(new StorageCheck.Step(words("borg_step_no_borg"), Microcopy.literal(lastLine(errors)), false));
            return stopped(settings, steps, BorgStorageProblem.NO_BORG, "no Borg answered: " + lastLine(errors),
                presented);
        }
        steps.add(new StorageCheck.Step(words("borg_step_borg_answered"), null, true));
        if (exit == 0) {
            Map<String, Object> answer = RawValues.map(new Dry().parse(listed.output()));
            Object idSaid = RawValues.map(answer.get("repository")).get("id");
            Object modeSaid = RawValues.map(answer.get("encryption")).get("mode");
            if (idSaid == null || modeSaid == null) {
                // What Borg did not say is never taken for an encrypted repository.
                steps.add(new StorageCheck.Step(words("borg_step_refused").withArg("code", String.valueOf(exit)),
                    Microcopy.literal("no repository id or mode in Borg's answer"), false));
                return stopped(settings, steps, CommonStorageProblem.REFUSED, "Borg named no id or mode", presented);
            }
            String id = String.valueOf(idSaid);
            String mode = String.valueOf(modeSaid);
            if (UNENCRYPTED.contains(mode)) {
                steps.add(new StorageCheck.Step(words("borg_step_not_encrypted"),
                    words("borg_step_not_encrypted_detail"), false));
                return stopped(settings, steps, BorgStorageProblem.NOT_ENCRYPTED, "its mode is " + mode, presented);
            }
            if (settings.knownId() != null && !settings.knownId().equals(id)) {
                steps.add(new StorageCheck.Step(words("borg_step_another_repository"),
                    words("borg_step_another_repository_detail"), false));
                return stopped(settings, steps, BorgStorageProblem.ANOTHER_REPOSITORY,
                    "another repository answers there", presented);
            }
            steps.add(new StorageCheck.Step(words(settings.knownId() != null ? "borg_step_repository_answers"
                : "borg_step_repository_attaches").withArg("mode", mode), settings.knownId() != null ? null
                : words("borg_step_repository_attaches_detail"), true));
            return new Checked(StorageCheck.usable(settings.storage() + ": a Borg repository answers")
                .withSteps(steps), presented, new Found(true, id, mode));
        }
        if (exit == 13 || exit == 15 || exit == 2 && errors.contains("is not a valid repository")) {
            if (settings.knownId() != null) {
                steps.add(new StorageCheck.Step(words("borg_step_repository_gone"),
                    words("borg_step_another_repository_detail"), false));
                return stopped(settings, steps, CommonStorageProblem.MISSING, "its repository is not there",
                    presented);
            }
            steps.add(new StorageCheck.Step(words("borg_step_no_repository_yet"),
                words("borg_step_no_repository_yet_detail"), true));
            return new Checked(StorageCheck.usable(settings.storage() + ": no repository yet, Save creates one")
                .withSteps(steps), presented, new Found(false, null, null));
        }
        if (exit == 2 && (errors.contains("Is a directory") || errors.contains("IsADirectoryError"))) {
            steps.add(new StorageCheck.Step(words("borg_step_borg_2"), words("borg_step_borg_2_detail"), false));
            return stopped(settings, steps, BorgStorageProblem.BORG_2, "made by Borg 2", presented);
        }
        StorageCheck.Step step = switch (exit) {
            case 83 -> new StorageCheck.Step(words("borg_step_path_refused").withArg("path", address.path()),
                words("borg_step_path_refused_detail"), false);
            case 52 -> settings.passphrase() == null
                ? new StorageCheck.Step(words("borg_step_passphrase_needed"),
                    words("borg_step_passphrase_needed_detail"), false)
                : new StorageCheck.Step(words("borg_step_wrong_passphrase"), null, false);
            case 42, 44 -> new StorageCheck.Step(words("borg_step_key_needed"), words("borg_step_key_needed_detail"),
                false);
            default -> new StorageCheck.Step(words("borg_step_refused").withArg("code", String.valueOf(exit)),
                Microcopy.literal(lastLine(errors)), false);
        };
        StorageProblem problem = switch (exit) {
            case 83 -> BorgStorageProblem.PATH_REFUSED;
            case 52 -> settings.passphrase() == null ? BorgStorageProblem.PASSPHRASE_NEEDED
                : BorgStorageProblem.WRONG_PASSPHRASE;
            case 42, 44 -> BorgStorageProblem.KEY_NEEDED;
            default -> CommonStorageProblem.REFUSED;
        };
        steps.add(step);
        return stopped(settings, steps, problem, "Borg exited " + exit + ": " + lastLine(errors), presented);
    }

    /**
     * The Save of a storage whose Test passed: creates the repository when none is there, with a passphrase made here
     * and stored first unless one was given, or attaches the one there unchanged; then reads its key and id back.
     *
     * @return what the storage keeps: the passphrase and the repository key, and the repository's id and mode
     * @throws BorgRefusal naming the step that refused, in the Test's words
     */
    public static @NonNull Saved save(@NonNull Settings settings, @NonNull OutboundUrlGuard guard) throws BorgRefusal {
        Checked checked = check(settings, guard);
        if (!checked.check().isUsable() || checked.found() == null) {
            throw new BorgRefusal(checked.check());
        }
        BorgAddress address = settings.address();
        InetAddress pinned = Objects.requireNonNull(pinned(address, guard), "the check just resolved it");
        Found found = checked.found();
        // Stored before init runs: once the repository exists, this passphrase is the only way into it. One a person
        // typed for a repository this Save creates is kept likewise, so the next Save of the address attaches with it.
        String passphrase = settings.passphrase() != null ? settings.passphrase()
            : BorgKeys.pendingPassphrase(address);
        if (!found.there() && settings.passphrase() != null) {
            BorgKeys.keepPassphrase(address, settings.passphrase());
        }
        BorgHelper.Secrets secrets = secrets(settings, passphrase);
        try {
            if (!found.there()) {
                BorgHelper.Outcome initialised = BorgRuns.writing(address, () -> BorgHelper.run(settings.serverName(),
                    address, pinned, secrets, List.of("init", "--encryption", "repokey", "--make-parent-dirs",
                        BorgHelper.REPOSITORY), COMMAND_WAIT));
                if (initialised.exitCode() != 0) {
                    boolean occupied = initialised.exitCode() == 19
                        || initialised.errors().contains("There is already something");
                    // Said as the Test's list with the step that refused in place of "no repository yet" (FO144 2b):
                    // an occupied folder refuses before anything is made; any other refusal is not known to have.
                    throw new BorgRefusal(StorageCheck.found(occupied ? BorgStorageProblem.NOT_A_REPOSITORY
                        : CommonStorageProblem.REFUSED, settings.storage() + ": borg init exited "
                        + initialised.exitCode() + ": " + lastLine(initialised.errors())).withSteps(afterCheck(checked,
                        occupied ? new StorageCheck.Step(words("borg_step_not_a_repository")
                            .withArg("path", address.path()), words("borg_step_not_a_repository_detail"), false)
                        : new StorageCheck.Step(words("borg_step_refused")
                            .withArg("code", String.valueOf(initialised.exitCode())),
                            Microcopy.literal(lastLine(initialised.errors())), false))), occupied);
                }
            }
            BorgHelper.Outcome exported = BorgRuns.reading(address, () -> BorgHelper.run(settings.serverName(),
                address, pinned, secrets, List.of("key", "export", BorgHelper.REPOSITORY, BorgHelper.EXPORT_FILE),
                COMMAND_WAIT));
            BorgHelper.Outcome listed = BorgRuns.reading(address, () -> BorgHelper.run(settings.serverName(),
                address, pinned, secrets, List.of("list", "--json", "--bypass-lock", BorgHelper.REPOSITORY),
                COMMAND_WAIT));
            if (exported.exitCode() != 0 || exported.exported() == null || listed.exitCode() != 0) {
                StorageCheck unread = StorageCheck.found(CommonStorageProblem.REFUSED, settings.storage()
                    + ": the key or the id could not be read back (export " + exported.exitCode() + ", list "
                    + listed.exitCode() + ")");
                boolean kept = settings.passphrase() == null && passphrase.equals(BorgKeys.heldPassphrase(address));
                throw found.there() ? new BorgRefusal(unread, true) : new BorgRefusal(unread.withSteps(afterCheck(
                    checked, new StorageCheck.Step(words("borg_step_made_not_read_back"), words(kept
                    ? "borg_step_made_not_read_back_kept_detail" : "borg_step_made_not_read_back_given_detail"),
                    false))), false);
            }
            Map<String, Object> answer = RawValues.map(new Dry().parse(listed.output()));
            Object idSaid = RawValues.map(answer.get("repository")).get("id");
            Object modeSaid = RawValues.map(answer.get("encryption")).get("mode");
            if (idSaid == null || modeSaid == null) {
                throw new BorgRefusal(StorageCheck.found(CommonStorageProblem.REFUSED, settings.storage()
                    + ": Borg named no id or mode after the Save"), found.there());
            }
            String id = String.valueOf(idSaid);
            String mode = String.valueOf(modeSaid);
            if (found.there() && !Objects.equals(found.id(), id)) {
                throw new BorgRefusal(StorageCheck.found(BorgStorageProblem.ANOTHER_REPOSITORY,
                    settings.storage() + ": another repository answered while it was attached"), true);
            }
            Map<String, Object> repository = new LinkedHashMap<>();
            repository.put(ID, id);
            repository.put(MODE, mode);
            repository.put(found.there() ? ATTACHED_AT : CREATED_AT, Now.instant().toString());
            return new Saved(passphrase, exported.exported(), repository);
        } catch (IOException notRun) {
            throw new BorgRefusal(StorageCheck.found(BorgStorageProblem.NOT_RUN, settings.storage()
                + ": Borg did not run: " + notRun.getMessage()), false);
        }
    }

    /** The repository JSON's members ({@code backup_targets.repository}). */
    public static final String ID = "id";
    public static final String MODE = "mode";
    public static final String CREATED_AT = "created_at";
    public static final String ATTACHED_AT = "attached_at";
    public static final String SHOWN_AT = "shown_at";
    /** When the passphrase was last shown, and to whom (a principal's key): each reveal and each sheet. */
    public static final String LAST_SHOWN_AT = "last_shown_at";
    public static final String LAST_SHOWN_BY = "last_shown_by";
    /** What a whole read found: how many archives, what the repository stores, what their data adds up to, when. */
    public static final String ARCHIVES = "archives";
    public static final String STORED_BYTES = "stored_bytes";
    public static final String DATA_BYTES = "data_bytes";
    public static final String READ_AT = "read_at";
    /** Since when the repository does not answer a read; absent while it answers. */
    public static final String SILENT_SINCE = "silent_since";
    /** The newest check of the repository's structure that ran: when, its verdict and what it found (BorgChecks). */
    public static final String CHECKED = "checked";
    /** The newest read-back of every backup that ran, which checks the structure too (BorgChecks). */
    public static final String READ_BACK = "read_back";
    /** The newest check that gave no verdict, while it is newer than the last one that did (BorgChecks). */
    public static final String UNFINISHED = "unfinished";
    /** What Borg's cache of the repository held on each server at the last sweep, in bytes (BorgChecks). */
    public static final String CACHE = "cache";

    /**
     * What a Save keeps.
     *
     * @param passphrase    the passphrase, a secret
     * @param repositoryKey the exported repository key, a secret
     * @param repository    the repository's id and mode, and when it was created or attached
     */
    public record Saved(@NonNull String passphrase, @NonNull String repositoryKey,
                        @NonNull Map<String, Object> repository) {

        @Override
        public @NonNull String toString() {
            return "Saved[" + this.repository + "]";
        }
    }

    /** @return the Test's steps up to the one naming what is there (its last), then the step the Save stopped at */
    private static @NonNull List<StorageCheck.Step> afterCheck(@NonNull Checked checked,
                                                              StorageCheck.@NonNull Step stopped) {
        List<StorageCheck.Step> steps = new ArrayList<>(checked.check().steps());
        if (!steps.isEmpty()) {
            steps.removeLast();
        }
        steps.add(stopped);
        return steps;
    }

    /** A Save refused, with the check that says why. */
    public static final class BorgRefusal extends Exception {

        private final transient StorageCheck check;
        private final boolean wroteNothing;

        /** @param wroteNothing whether the Save is known to have written nothing on the repository's server */
        BorgRefusal(@NonNull StorageCheck check, boolean wroteNothing) {
            super(check.diagnostic());
            this.check = check;
            this.wroteNothing = wroteNothing;
        }

        /** A Save refused by its check, which reads only. */
        BorgRefusal(@NonNull StorageCheck check) {
            this(check, true);
        }

        public @NonNull StorageCheck check() {
            return this.check;
        }

        /** @return whether the Save is known to have written nothing; false where that is not established */
        public boolean wroteNothing() {
            return this.wroteNothing;
        }
    }

    /** @return the first IPv4 address the guard admits the repository's host at, null for none */
    static @Nullable InetAddress pinned(@NonNull BorgAddress address, @NonNull OutboundUrlGuard guard) {
        OutboundUrlGuard.Verdict verdict = guard.forSchemes("ssh").check(address.dialled().toString(), ANSWER_WAIT);
        if (!(verdict instanceof OutboundUrlGuard.Allowed allowed)) {
            return null;
        }
        for (InetAddress candidate : allowed.addresses()) {
            if (candidate instanceof Inet4Address) {
                return candidate;
            }
        }
        return null;
    }

    /** @return "ED25519 SHA256:...", a host key as the board shows it */
    public static @NonNull String fingerprintOf(@NonNull String keyLine) {
        String line = HostKeys.keyLineOf(keyLine);
        SshKeyType type = SshKeyType.ofWireName(line.substring(0, line.indexOf(' ')));
        String typeWords = type == null ? line.substring(0, line.indexOf(' ')) : type.keyscanType()
            .toUpperCase(Locale.ROOT);
        return typeWords + " " + HostKeys.fingerprintOf(line);
    }

    private static BorgHelper.@NonNull Secrets secrets(@NonNull Settings settings, @Nullable String passphrase) {
        return new BorgHelper.Secrets(settings.privateKey(), Objects.requireNonNull(settings.hostKeyLine(),
            "a helper runs only after the key was confirmed"), passphrase, settings.keyFile());
    }

    private static @NonNull Checked stopped(@NonNull Settings settings, @NonNull List<StorageCheck.Step> steps,
                                            @NonNull StorageProblem problem, @NonNull String why,
                                            @Nullable String presented) {
        return new Checked(StorageCheck.found(problem, settings.storage() + ": " + why).withSteps(steps), presented,
            null);
    }

    /** @return the steps' first: the server answered on the address's port */
    private static StorageCheck.@NonNull Step reached(@NonNull BorgAddress address) {
        return new StorageCheck.Step(words("borg_step_reached").withArg("host", address.host())
            .withArg("port", String.valueOf(address.port())), null, true);
    }

    /** @return the check stopped because nothing answered at the address */
    private static @NonNull Checked unanswered(@NonNull Settings settings, @NonNull List<StorageCheck.Step> steps,
                                               @NonNull String why) {
        BorgAddress address = settings.address();
        steps.add(new StorageCheck.Step(words("borg_step_no_answer").withArg("host", address.host())
            .withArg("port", String.valueOf(address.port())), words("borg_step_no_answer_detail")
            .withArg("seconds", ANSWER_WAIT.toSeconds()), false));
        return stopped(settings, steps, CommonStorageProblem.UNREACHABLE, "did not answer on port " + address.port()
            + ": " + why, null);
    }

    /** @return whether ssh never reached the server (no route, refused, timed out), as opposed to a refused login */
    private static boolean sshNeverConnected(@NonNull String errors) {
        return errors.contains("Connection timed out") || errors.contains("Connection refused")
            || errors.contains("No route to host") || errors.contains("Network is unreachable")
            || errors.contains("Could not resolve hostname");
    }

    /** @return whether the server ended the connection before showing its key: no banner, so no sign-in tried */
    private static boolean closedBeforeSignIn(@NonNull String errors) {
        return errors.contains("kex_exchange_identification") || errors.contains("banner exchange")
            || errors.contains("ssh_exchange_identification");
    }

    /** @return whether ssh refused the server's key against the one confirmed (strict known_hosts) */
    private static boolean hostKeyRefused(@NonNull String errors) {
        return errors.contains("Host key verification failed") || errors.contains("no matching host key type found");
    }

    /** @return "ED25519 SHA256:...", the key ssh says the server sent instead, null when it named none */
    private static @Nullable String shownFingerprint(@NonNull String errors) {
        Matcher matcher = SENT_KEY.matcher(errors);
        return matcher.find() ? matcher.group(1).toUpperCase(Locale.ROOT) + " " + matcher.group(2) : null;
    }

    /** ssh's words for a key other than the known one: its type and its fingerprint, the line maybe Borg-prefixed. */
    private static final Pattern SENT_KEY = Pattern.compile(
        "The fingerprint for the (\\S+) key sent by the remote host is\\s+(?:Remote:\\s+)?(SHA256:[A-Za-z0-9+/]+)");

    /** @return the last line Borg or ssh printed that is not blank, empty when none */
    static @NonNull String lastLine(@NonNull String text) {
        String[] lines = text.strip().split("\n");
        return lines.length == 0 ? "" : lines[lines.length - 1].strip();
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(key);
    }
}
