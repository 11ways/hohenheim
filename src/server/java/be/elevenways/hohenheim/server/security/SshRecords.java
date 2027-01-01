package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SshCheckModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.SshRecordLink;
import be.elevenways.hohenheim.server.host.SshRecording.Standing;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.security.AuditTrail.Happening;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.registry.Registries;
import be.elevenways.zenit.common.security.ArgumentMask;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.common.time.OfficeZone;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * THE store of who signed in over SSH and what was started after it: this server's own, and the copies other servers
 * send ({@link SshRecordLink}).
 *
 * AIDEV-NOTE: a command reaches {@link #blanked} before anything else sees it: nothing unblanked is stored, sent or
 * logged. Where the secrets this server knows could not be read, no text is kept at all.
 *
 * AIDEV-NOTE: every change of a row of this server raises {@link SshSignInModel#SEQ}, one count over both tables, which
 * is all a keeper needs to get what it lacks. A copy never loses text and its counts never fall, whatever its server
 * says later: that server may by then be somebody else's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshRecords {

    public static final SshRecords INSTANCE = new SshRecords();

    /** What a row of {@link SshProgramModel} says; its text is stored. */
    public enum Kind {
        PROGRAM, WAY_IN, STARTS, SWITCHED;

        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        static @Nullable Kind of(@Nullable Object token) {
            return BlastCollection.first(values(), kind -> kind.token().equals(token));
        }
    }

    /** The most different programs of one sign-in kept with their text a day; more are counted. */
    static final int MOST_A_DAY = 20_000;
    private static final int LONGEST = 4_000;
    /** What fits its column, here and at the keeper: a longer one would be refused there, with all that comes after it. */
    private static final int LONGEST_NAME = 255;
    private static final Duration WAITS = Duration.ofSeconds(1);
    private static final int MOST_LOGGED = 1_000;
    private static final Duration SECRETS_KEPT = Duration.ofMinutes(5);
    private static final Duration SAME = Duration.ofSeconds(10);

    /** How long after sshd's log the recorder may speak of a sign-in before it is said to miss it. */
    private static final Duration SEEN_WITHIN = Duration.ofSeconds(30);
    private static final Pattern PLAIN = Pattern.compile("[\\w@%+=:,./\u2039\u203a\u2026-]+");

    private long seq = -1;
    private @Nullable KnownValueRedactor secrets;
    private Instant secretsAt = Instant.EPOCH;
    private Instant sweptAt = Instant.EPOCH;
    private final Map<Long, UUID> open = new HashMap<>();
    /** The row of each sign-in the log said and the recorder did not yet, by sshd's process. */
    private final Cache<Long, UUID> logged = new Cache<>(MOST_LOGGED, Duration.ofMinutes(10).toMillis());
    /** When somebody signed in, by the log, of whom the recorder said nothing yet though it runs; by sshd's process. */
    private final Map<Long, Instant> unseen = new HashMap<>();
    private @Nullable Instant onSince;

    /**
     * The sign-ins the recorder saw before the log named their key, each with until when they wait for it.
     *
     * AIDEV-NOTE: a key of one command has one row a day, which such a sign-in still goes into while it waits, so it is
     * not handed over meanwhile ({@link #after}): a row the keeper may have is never taken back.
     */
    private final Map<UUID, Instant> young = new HashMap<>();
    private Map<Long, String> accounts = Map.of();
    private Instant accountsAt = Instant.EPOCH;

    private SshRecords() {
    }

    // -- this server's own -------------------------------------------------------------------------------------------

    /**
     * Somebody signed in, as sshd's own log says; the recorder may have said so a moment before.
     *
     * @param again whether the log is read once more, after a start: what is in the rows already is passed over
     * @return the row it is in, null where it was passed over
     */
    synchronized @Nullable UUID signedIn(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at, @NonNull String news,
                               @Nullable String keyName, boolean again) {
        UUID in;
        try {
            in = Models.get(SshSignInModel.class).getResolvedDatasource().inTransaction(() -> {
                Row own = recorder(null);
                UUID kept = null;
                Instant told = own.get(SshRecorderModel.LOGGED_TO);
                if (!again || told == null || at.isAfter(told)) {
                    kept = this.logged(signIn, at, news, keyName);
                    own.set(SshRecorderModel.LOGGED_TO, told == null ? at : later(told, at));
                    Models.get(SshRecorderModel.class).save(own);
                }
                return kept;
            });
        } catch (RuntimeException unkept) {
            this.open.clear();
            throw unkept;
        }
        SshRecordLink.INSTANCE.wake();
        return in;
    }

    private @NonNull UUID logged(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at, @NonNull String news,
                        @Nullable String keyName) {
        Row row = this.saidBefore(signIn, at);
        if (this.onSince != null && at.isAfter(this.onSince) && (row == null || !row.get(SshSignInModel.RECORDED))) {
            this.unseen.putIfAbsent(signIn.process(), at);
        }
        boolean young = row != null && this.young.remove(row.get(SshSignInModel.ID)) != null;
        Row ofDay = (row == null || young) && SshSignIns.limited(signIn) ? this.ofToday(signIn, at) : null;
        if (ofDay != null) {
            if (row != null) {
                this.moveInto(row, ofDay);
            }
            ofDay.set(SshSignInModel.TIMES, ofDay.get(SshSignInModel.TIMES) + 1);
            ofDay.set(SshSignInModel.LAST_AT, at);
            ofDay.set(SshSignInModel.PROCESS, signIn.process());
            row = ofDay;
        } else if (row == null) {
            row = this.fresh(signIn.account(), signIn.connection().ip(), signIn.process(), at);
        }
        row.set(SshSignInModel.WAY, signIn.key());
        row.set(SshSignInModel.KEY_NAME, keyName == null ? null : keyName.substring(0, Math.min(keyName.length(), LONGEST_NAME)));
        row.set(SshSignInModel.NEWS, news);
        this.saveOwn(row);
        this.logged.set(signIn.process(), row.get(SshSignInModel.ID));
        return row.get(SshSignInModel.ID);
    }

    /** The recorder saw a sign-in before the log said it was by a key of one command: it goes into the row of the day. */
    private void moveInto(@NonNull Row row, @NonNull Row ofDay) {
        UUID from = row.get(SshSignInModel.ID);
        UUID to = ofDay.get(SshSignInModel.ID);
        this.open.replaceAll((session, id) -> from.equals(id) ? to : id);
        ofDay.set(SshSignInModel.SESSION, row.get(SshSignInModel.SESSION));
        ofDay.set(SshSignInModel.RECORDED, true);
        ofDay.set(SshSignInModel.ENDED_AT, row.get(SshSignInModel.ENDED_AT));
        ofDay.set(SshSignInModel.STARTED, ofDay.get(SshSignInModel.STARTED) + row.get(SshSignInModel.STARTED));
        ofDay.set(SshSignInModel.FILES, ofDay.get(SshSignInModel.FILES) + row.get(SshSignInModel.FILES));
        ofDay.set(SshSignInModel.NOT_KEPT, ofDay.get(SshSignInModel.NOT_KEPT) + row.get(SshSignInModel.NOT_KEPT));
        ofDay.set(SshSignInModel.UNCHECKED_SINCE, earlier(ofDay.get(SshSignInModel.UNCHECKED_SINCE),
            row.get(SshSignInModel.UNCHECKED_SINCE)));
        SshProgramModel programs = Models.get(SshProgramModel.class);
        for (Row program : programs.find().where(SshProgramModel.SIGN_IN_ID.eq(from)).all()) {
            Row same = programs.find().where(SshProgramModel.SIGN_IN_ID.eq(to))
                .and(SshProgramModel.DIGEST.eq(program.get(SshProgramModel.DIGEST))).first();
            if (same == null) {
                program.set(SshProgramModel.SIGN_IN_ID, to);
                same = program;
            } else {
                same.set(SshProgramModel.TIMES, same.get(SshProgramModel.TIMES) + program.get(SshProgramModel.TIMES));
                same.set(SshProgramModel.LAST_AT, program.get(SshProgramModel.LAST_AT));
                programs.find().where(SshProgramModel.ID.eq(program.get(SshProgramModel.ID))).delete();
            }
            same.set(SshProgramModel.SEQ, this.next());
            programs.save(same);
        }
        Models.get(SshSignInModel.class).find().where(SshSignInModel.ID.eq(from)).delete();
    }

    /**
     * @return the row this very sign-in has already, by the recorder or by an earlier reading of the log
     */
    private @Nullable Row saidBefore(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at) {
        Instant from = at.minus(SAME);
        Instant to = at.plus(SAME);
        return signIn.process() == 0 ? null : Models.get(SshSignInModel.class).find()
            .where(SshSignInModel.SERVER_ID.isNull()).and(SshSignInModel.PROCESS.eq(signIn.process()))
            .and(SshSignInModel.ACCOUNT.eq(signIn.account())).and(SshSignInModel.ADDRESS.eq(signIn.connection().ip()))
            .and(Criteria.or(SshSignInModel.SIGNED_IN_AT.between(from, to), SshSignInModel.LAST_AT.between(from, to)))
            .first();
    }

    private @Nullable Row ofToday(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at) {
        Instant day = LocalDate.ofInstant(at, OfficeZone.office()).atStartOfDay(OfficeZone.office()).toInstant();
        return Models.get(SshSignInModel.class).find().where(SshSignInModel.SERVER_ID.isNull())
            .and(SshSignInModel.SIGNED_IN_AT.gte(day)).and(SshSignInModel.WAY.eq(signIn.key()))
            .and(SshSignInModel.ACCOUNT.eq(signIn.account())).and(SshSignInModel.ADDRESS.eq(signIn.connection().ip()))
            .orderBy(SshSignInModel.SIGNED_IN_AT, SortOrder.ASC).first();
    }

    private @NonNull Row fresh(@NonNull String account, @NonNull String address, long process, @NonNull Instant at) {
        Row row = Models.get(SshSignInModel.class).createEmptyRow();
        row.set(SshSignInModel.ACCOUNT, account);
        row.set(SshSignInModel.ADDRESS, address);
        row.set(SshSignInModel.PROCESS, process);
        row.set(SshSignInModel.WAY, "");
        row.set(SshSignInModel.NEWS, "");
        row.set(SshSignInModel.RECORDED, false);
        row.set(SshSignInModel.TIMES, 1);
        row.set(SshSignInModel.SIGNED_IN_AT, at);
        row.set(SshSignInModel.LAST_AT, at);
        row.set(SshSignInModel.STARTED, 0);
        row.set(SshSignInModel.FILES, 0);
        row.set(SshSignInModel.NOT_KEPT, 0);
        return row;
    }

    private void saveOwn(@NonNull Row row) {
        row.set(SshSignInModel.SEQ, this.next());
        Models.get(SshSignInModel.class).save(row);
    }

    /** @return the next number of a change, from the highest stored on */
    private long next() {
        if (this.seq < 0) {
            Row signIn = Models.get(SshSignInModel.class).find().where(SshSignInModel.SERVER_ID.isNull())
                .orderBy(SshSignInModel.SEQ, SortOrder.DESC).first();
            Row program = Models.get(SshProgramModel.class).find().where(SshProgramModel.SERVER_ID.isNull())
                .orderBy(SshProgramModel.SEQ, SortOrder.DESC).first();
            // What was swept away had numbers too, and a keeper may have them: never one twice.
            this.seq = Math.max(Now.millis(), Math.max(signIn == null ? 0 : signIn.get(SshSignInModel.SEQ),
                program == null ? 0 : program.get(SshProgramModel.SEQ)));
        }
        return ++this.seq;
    }

    /**
     * Keeps what the recorder said, and how far it was read, in one transaction.
     *
     * @param readTo null to leave that as it is
     */
    synchronized void take(@NonNull List<AuditTrail.Happening> happened, @Nullable String readTo) {
        try {
            Models.get(SshSignInModel.class).getResolvedDatasource().inTransaction(() -> {
                Map<UUID, Row> signIns = new LinkedHashMap<>();
                Map<String, Row> programs = new LinkedHashMap<>();
                happened.forEach(each -> this.happened(each, signIns, programs));
                signIns.values().forEach(this::saveOwn);
                programs.values().forEach(row -> {
                    row.set(SshProgramModel.SEQ, this.next());
                    Models.get(SshProgramModel.class).save(row);
                });
                if (readTo != null) {
                    Row own = recorder(null);
                    own.set(SshRecorderModel.READ_TO, readTo);
                    Models.get(SshRecorderModel.class).save(own);
                }
                return null;
            });
        } catch (RuntimeException unkept) {
            this.open.clear();
            throw unkept;
        }
        if (!happened.isEmpty()) {
            SshRecordLink.INSTANCE.wake();
        }
    }

    private void happened(AuditTrail.@NonNull Happening each, @NonNull Map<UUID, Row> signIns,
                          @NonNull Map<String, Row> programs) {
        if (each instanceof AuditTrail.Opened opened) {
            this.opened(opened, signIns);
            return;
        }
        Row signIn = this.ofSession(each.session(), signIns);
        if (signIn == null) {
            return;
        }
        if (each.at().isAfter(signIn.get(SshSignInModel.LAST_AT))) {
            signIn.set(SshSignInModel.LAST_AT, each.at());
        }
        switch (each) {
            case AuditTrail.Closed closed -> signIn.set(SshSignInModel.ENDED_AT, closed.at());
            case AuditTrail.Started started -> {
                signIn.set(SshSignInModel.STARTED, signIn.get(SshSignInModel.STARTED) + 1);
                this.program(signIn, Kind.PROGRAM, this.accountOf(started.user()), this.blanked(started.arguments()),
                    started.at(), programs);
            }
            case AuditTrail.Changed changed -> {
                signIn.set(SshSignInModel.FILES, signIn.get(SshSignInModel.FILES) + 1);
                this.program(signIn, changed.key().equals(AuditTrail.STARTS) ? Kind.STARTS : Kind.WAY_IN,
                    this.accountOf(changed.user()), ArgumentMask.text(this.withoutKnown(changed.path())), changed.at(), programs);
            }
            case AuditTrail.Switched switched -> this.program(signIn, Kind.SWITCHED, "", "", switched.at(), programs);
            case AuditTrail.Entering ignored -> { }
            case AuditTrail.Opened ignored -> { }
        }
    }

    private void opened(AuditTrail.@NonNull Opened opened, @NonNull Map<UUID, Row> signIns) {
        SshSignInModel model = Models.get(SshSignInModel.class);
        String session = sessionKey(opened.session());
        // The row of the day of a key of one command holds the process of its last sign-in alone.
        UUID said = this.logged.remove(opened.process());
        this.unseen.clear();   // it sees again, whoever it missed before
        Row row = said != null ? one(signIns, model.find().where(SshSignInModel.ID.eq(said)).first()) : null;
        row = row != null ? row : one(signIns, opened.process() == 0 ? null : model.find().where(SshSignInModel.SERVER_ID.isNull())
            .and(SshSignInModel.PROCESS.eq(opened.process())).and(SshSignInModel.LAST_AT.gte(opened.at().minus(SAME)))
            .and(SshSignInModel.LAST_AT.lte(opened.at().plus(SAME))).orderBy(SshSignInModel.LAST_AT, SortOrder.DESC).first());
        if (row == null) {
            row = this.fresh(opened.account(), opened.address(), opened.process(), opened.at());
        }
        row.set(SshSignInModel.SESSION, session);
        row.set(SshSignInModel.RECORDED, true);
        row.set(SshSignInModel.ENDED_AT, null);
        this.saveOwn(row);
        if (row.get(SshSignInModel.WAY).isEmpty() && opened.process() != 0) {
            Instant now = Now.instant();
            this.young.values().removeIf(until -> until.isBefore(now.minus(SECRETS_KEPT)));
            this.young.put(row.get(SshSignInModel.ID), now.plus(WAITS));
        }
        signIns.put(row.get(SshSignInModel.ID), row);
        this.open.put(opened.session(), row.get(SshSignInModel.ID));
    }

    private @Nullable Row ofSession(long session, @NonNull Map<UUID, Row> signIns) {
        SshSignInModel model = Models.get(SshSignInModel.class);
        UUID id = this.open.get(session);
        Row row = id == null ? null : signIns.get(id);
        if (row == null) {
            row = model.find().where(id != null ? SshSignInModel.ID.eq(id)
                : SshSignInModel.SESSION.eq(sessionKey(session))).and(SshSignInModel.SERVER_ID.isNull()).first();
        }
        row = one(signIns, row);
        if (row != null) {
            this.open.put(session, row.get(SshSignInModel.ID));
            signIns.put(row.get(SshSignInModel.ID), row);
        }
        return row;
    }

    /** @return the row as it is being changed already, else as it was found */
    private static @Nullable Row one(@NonNull Map<UUID, Row> signIns, @Nullable Row found) {
        return found == null ? null : signIns.getOrDefault(found.get(SshSignInModel.ID), found);
    }

    /** @return whether a session of this start of the machine has its sign-in here */
    synchronized boolean knows(long session) {
        return this.ofSession(session, new HashMap<>()) != null;
    }

    private void program(@NonNull Row signIn, @NonNull Kind kind, @NonNull String ranAs, @NonNull String text,
                         @NonNull Instant at, @NonNull Map<String, Row> programs) {
        UUID id = signIn.get(SshSignInModel.ID);
        String digest = digest(LocalDate.ofInstant(at, OfficeZone.office()) + "\n" + kind.token() + "\n" + ranAs + "\n" + text);
        SshProgramModel model = Models.get(SshProgramModel.class);
        String key = id + digest;
        Row row = programs.get(key);
        if (row == null) {
            row = model.find().where(SshProgramModel.SIGN_IN_ID.eq(id)).and(SshProgramModel.DIGEST.eq(digest)).first();
        }
        if (row != null) {
            row.set(SshProgramModel.TIMES, row.get(SshProgramModel.TIMES) + 1);
            row.set(SshProgramModel.LAST_AT, at);
            programs.put(key, row);
            return;
        }
        Instant day = LocalDate.ofInstant(at, OfficeZone.office()).atStartOfDay(OfficeZone.office()).toInstant();
        // The count is asked only once so many were started that it can be reached.
        if (kind == Kind.PROGRAM && signIn.get(SshSignInModel.STARTED) > MOST_A_DAY
                && model.find().where(SshProgramModel.SIGN_IN_ID.eq(id)).and(SshProgramModel.FIRST_AT.gte(day)).count()
                    + programs.size() >= MOST_A_DAY) {
            signIn.set(SshSignInModel.NOT_KEPT, signIn.get(SshSignInModel.NOT_KEPT) + 1);
            SshChecks.leftUnseen(signIn);
            return;
        }
        row = model.createEmptyRow();
        row.set(SshProgramModel.SIGN_IN_ID, id);
        row.set(SshProgramModel.KIND, kind.token());
        row.set(SshProgramModel.RAN_AS, ranAs);
        row.set(SshProgramModel.COMMAND, text);
        row.set(SshProgramModel.DIGEST, digest);
        row.set(SshProgramModel.TIMES, 1);
        row.set(SshProgramModel.FIRST_AT, at);
        row.set(SshProgramModel.LAST_AT, at);
        programs.put(key, row);
        if (SshChecks.judges(null)) {
            signIn.set(SshSignInModel.UNCHECKED_SINCE, earlier(signIn.get(SshSignInModel.UNCHECKED_SINCE), at));
        } else {
            SshChecks.leftUnseen(signIn);
        }
    }

    // -- secrets -----------------------------------------------------------------------------------------------------

    /** @return the program and its arguments as one line, everything secret in it blanked */
    @NonNull String blanked(@NonNull List<String> arguments) {
        List<String> without = arguments.stream().map(this::withoutKnown).toList();
        StringBuilder line = new StringBuilder();
        for (String argument : ArgumentMask.mask(without)) {
            line.append(line.isEmpty() ? "" : " ").append(PLAIN.matcher(argument).matches() ? argument
                : "\"" + argument.replace("\"", "\\\"") + "\"");
            if (line.length() > LONGEST) {
                return line.substring(0, LONGEST) + "\u2026";
            }
        }
        return line.toString();
    }

    private @NonNull String withoutKnown(@NonNull String text) {
        return Objects.requireNonNullElse(this.secrets().redactUncut(text), "")
            .replace(KnownValueRedactor.PLACEHOLDER, ArgumentMask.MASKED);
    }

    private @NonNull KnownValueRedactor secrets() {
        Instant now = Now.instant();
        if (this.secrets == null || !now.isBefore(this.secretsAt.plus(SECRETS_KEPT))) {
            try {
                this.secrets = KnownValueRedactor.of(this.known());
            } catch (RuntimeException unread) {
                Blast.log("SSH RECORDER: the secrets known here could not be read, so no text is kept for now -", unread);
                this.secrets = KnownValueRedactor.maskingAll();
            }
            this.secretsAt = now;
        }
        return this.secrets;
    }

    /** @return every secret value of a record this server holds, over every model that declares one */
    private @NonNull Set<String> known() {
        Set<String> values = new HashSet<>();
        for (Model model : Registries.MODELS) {
            var secret = model.getSchema().getFields().values().stream().filter(field -> field.isSecret()).toList();
            if (secret.isEmpty() || !model.resolvesDatasource()) {
                continue;
            }
            for (Row row : model.find().all()) {
                secret.forEach(field -> {
                    if (row.get(field) instanceof String value) {
                        value.lines().map(String::strip).filter(KnownValueRedactor::accepts).forEach(values::add);
                    }
                });
            }
        }
        return values;
    }

    private static @NonNull String digest(@NonNull String text) {
        return DigestAlgorithm.SHA_256.hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /** The kernel counts sign-ins from every start of the machine anew. */
    private static @NonNull String sessionKey(long session) {
        return startOfMachine() + ":" + session;
    }

    /** @return the name of this start of the machine, empty where it has none */
    static @NonNull String startOfMachine() {
        try {
            return Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim();
        } catch (IOException unread) {
            Blast.log("SSH RECORDER: the start of the machine has no name -", unread.getMessage());
            return "";
        }
    }

    private @NonNull String accountOf(long user) {
        Instant now = Now.instant();
        if (!now.isBefore(this.accountsAt.plusSeconds(60))) {
            Map<Long, String> read = new HashMap<>();
            try {
                for (String line : Files.readAllLines(Path.of("/etc/passwd"))) {
                    String[] parts = line.split(":");
                    if (parts.length > 2 && parts[2].matches("\\d{1,10}")) {
                        read.putIfAbsent(Long.parseLong(parts[2]), parts[0]);
                    }
                }
                this.accounts = read;
            } catch (IOException unread) {
                Blast.log("SSH RECORDER: the accounts could not be read -", unread.getMessage());
            }
            this.accountsAt = now;
        }
        return this.accounts.getOrDefault(user, String.valueOf(user));
    }

    // -- how the recording stands ------------------------------------------------------------------------------------

    /** @return the row of this server's own recording, or of a linked server's copy; a new one where there is none */
    public static @NonNull Row recorder(@Nullable UUID server) {
        SshRecorderModel model = Models.get(SshRecorderModel.class);
        Row row = model.find().where(server == null ? SshRecorderModel.SERVER_ID.isNull()
            : SshRecorderModel.SERVER_ID.eq(server)).first();
        if (row == null) {
            row = model.createEmptyRow();
            row.set(SshRecorderModel.SERVER_ID, server);
            row.set(SshRecorderModel.STATE, Standing.OFF.token());
            row.set(SshRecorderModel.HAVE, 0L);
            row.set(SshRecorderModel.DROPPED, 0L);
        }
        return row;
    }

    @Nullable String readTo() {
        return recorder(null).get(SshRecorderModel.READ_TO);
    }

    public @Nullable Standing standing() {
        return Standing.of(recorder(null).get(SshRecorderModel.STATE));
    }

    /**
     * Keeps how many records the kernel says it dropped since the machine started.
     *
     * @param tells whether more than was kept is a loss, false where nothing was recorded before
     * @return whether it dropped some since the last time
     */
    public synchronized boolean dropped(long count, boolean tells) {
        Row own = recorder(null);
        long before = own.get(SshRecorderModel.DROPPED);
        if (count != before) {
            own.set(SshRecorderModel.DROPPED, count);
            Models.get(SshRecorderModel.class).save(own);
        }
        return tells && (count > before || count < before && count > 0);
    }

    /** Keeps how this server's own recording stands, and tells people once where it stopped saying all. */
    public synchronized void stands(@NonNull Standing said) {
        Row own = recorder(null);
        Instant at = Now.instant();
        own.set(SshRecorderModel.HEARD_AT, at);
        if (said != Standing.ON) {
            this.onSince = null;
            this.unseen.clear();
        } else if (this.onSince == null) {
            this.onSince = at;
        }
        Standing now = this.unseen.values().stream().anyMatch(each -> each.isBefore(at.minus(SEEN_WITHIN)))
            ? Standing.BLIND : said;
        if (now == Standing.OFF) {
            own.set(SshRecorderModel.READ_TO, null);   // its files go with it
        }
        tell(own, null, now);
        Models.get(SshRecorderModel.class).save(own);
        SshRecordLink.INSTANCE.wake();
    }

    /** Sets how a recording stands and says it to the administrators where that is news. */
    public static void tell(@NonNull Row recorder, @Nullable Row server, @NonNull Standing now) {
        Standing before = Standing.of(recorder.get(SshRecorderModel.STATE));
        String told = recorder.get(SshRecorderModel.TOLD);
        recorder.set(SshRecorderModel.STATE, now.token());
        boolean ended = now == Standing.OFF && before != null && before != Standing.OFF && before != Standing.NONE;
        Standing toldOf = Standing.of(told);
        boolean back = now == Standing.ON && toldOf != null && !toldOf.passed();
        if (now == Standing.ON && !back) {
            recorder.set(SshRecorderModel.TOLD, null);
        }
        if (!back && !(now.trouble() || ended) || now.token().equals(told)) {
            return;
        }
        recorder.set(SshRecorderModel.TOLD, back || ended ? null : now.token());
        Microcopy title = HohenheimMicrocopy.ALERT.of(back ? "ssh_recording_back" : ended ? "ssh_recording_ended"
            : now.passed() ? "ssh_recording_gap" : "ssh_recording_silent");
        Microcopy why = HohenheimMicrocopy.SSH_SIGN_IN.of(back ? "stands_back" : "stands_" + now.token());
        if (server == null) {
            Alerts.trySend(NotificationEvents.SSH_RECORDING_SILENT, "ssh_recording",
                title.withArg("server", LinkedServers.ownName()), why);
        } else {
            Alerts.trySendOf(server, NotificationEvents.LINKED_SERVER_RECORDING_SILENT,
                title.withArg("server", server.get(LinkedServerModel.NAME)), why);
        }
    }

    /** The minute's work: a copy whose server went quiet, and once an hour what is older than is kept. */
    public void settle(@NonNull Instant at) {
        SshRecordLink.INSTANCE.lookForSilence(at);
        SshChecks.INSTANCE.wake(at);
        synchronized (this) {
            if (at.isBefore(this.sweptAt.plus(Duration.ofHours(1)))) {
                return;
            }
            this.sweptAt = at;
            Integer days = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.SSH_RECORDING_DAYS);
            Instant oldest = at.minus(Duration.ofDays(Math.max(1, days == null ? 90 : days)));
            Models.get(SshProgramModel.class).find().where(SshProgramModel.LAST_AT.lt(oldest)).delete();
            Models.get(SshSignInModel.class).find().where(SshSignInModel.LAST_AT.lt(oldest)).delete();
            Models.get(SshCheckModel.class).find().where(SshCheckModel.CHECKED_AT.lt(oldest)).delete();
        }
    }

    // -- copies ------------------------------------------------------------------------------------------------------

    /**
     * Forgets all that was kept of a linked server, which is linked no longer.
     *
     * AIDEV-NOTE: without the lock of the writers: it runs inside the removal's own transaction, while they take the
     * lock first and the database after it.
     */
    public void forget(@NonNull UUID server) {
        Models.get(SshCheckModel.class).find().where(SshCheckModel.SERVER_ID.eq(server)).delete();
        Models.get(SshProgramModel.class).find().where(SshProgramModel.SERVER_ID.eq(server)).delete();
        Models.get(SshSignInModel.class).find().where(SshSignInModel.SERVER_ID.eq(server)).delete();
        Models.get(SshRecorderModel.class).find().where(SshRecorderModel.SERVER_ID.eq(server)).delete();
    }

    /**
     * AIDEV-NOTE: under the lock of the writers: a sign-in read before a change and its programs after it would tell the
     * keeper it has a change it was never given.
     *
     * @return this server's own rows changed after {@code have}, in the order of their changes, at most {@code most}
     */
    public synchronized @NonNull List<Row> after(long have, int most) {
        List<Row> rows = new ArrayList<>(Models.get(SshSignInModel.class).find().where(SshSignInModel.SERVER_ID.isNull())
            .and(SshSignInModel.SEQ.gt(have)).and(SshSignInModel.RECORDED.eq(true))
            .orderBy(SshSignInModel.SEQ, SortOrder.ASC).limit(most).all());
        rows.addAll(Models.get(SshProgramModel.class).find().where(SshProgramModel.SERVER_ID.isNull())
            .and(SshProgramModel.SEQ.gt(have)).orderBy(SshProgramModel.SEQ, SortOrder.ASC).limit(most).all());
        rows.sort(Comparator.comparingLong(SshRecords::seqOf));
        Instant now = Now.instant();
        this.young.values().removeIf(until -> !now.isBefore(until));
        int ready = 0;
        while (ready < Math.min(most, rows.size()) && !this.young.containsKey(signInOf(rows.get(ready)))) {
            ready++;
        }
        return rows.subList(0, ready);
    }

    /** @return whether something waits a moment longer before it is handed over */
    public synchronized boolean holdsBack() {
        return !this.young.isEmpty();
    }

    private static @NonNull UUID signInOf(@NonNull Row row) {
        return row.has(SshSignInModel.ACCOUNT) ? row.get(SshSignInModel.ID) : row.get(SshProgramModel.SIGN_IN_ID);
    }

    /** Keeps on which server the copy of this one's is, null for none. */
    public synchronized void keptOn(@Nullable String name) {
        Row own = recorder(null);
        if (!Objects.equals(name, own.get(SshRecorderModel.KEPT_ON))) {
            own.set(SshRecorderModel.KEPT_ON, name);
            Models.get(SshRecorderModel.class).save(own);
        }
    }

    public static long seqOf(@NonNull Row row) {
        return row.has(SshSignInModel.ACCOUNT) ? row.get(SshSignInModel.SEQ) : row.get(SshProgramModel.SEQ);
    }

    /** Keeps rows a linked server handed over; what is here already only grows. */
    public synchronized void copy(@NonNull Row server, @NonNull List<Row> signIns, @NonNull List<Row> programs,
                                  long have, @NonNull Standing standing, boolean mayBeChecked) {
        UUID id = server.get(LinkedServerModel.ID);
        Models.get(SshSignInModel.class).getResolvedDatasource().inTransaction(() -> {
            if (LinkedServers.byId(id) == null) {
                return null;   // unlinked meanwhile, and forgotten
            }
            SshSignInModel ofSignIns = Models.get(SshSignInModel.class);
            for (Row told : signIns) {
                Row held = ofSignIns.find().where(SshSignInModel.ID.eq(told.get(SshSignInModel.ID))).first();
                if (held != null && !id.equals(held.get(SshSignInModel.SERVER_ID))) {
                    continue;   // another server's: never this one's to say anything of
                }
                if (held != null) {
                    if (held.get(SshSignInModel.WAY).isEmpty()) {
                        held.set(SshSignInModel.WAY, told.get(SshSignInModel.WAY));
                        held.set(SshSignInModel.KEY_NAME, told.get(SshSignInModel.KEY_NAME));
                        held.set(SshSignInModel.NEWS, told.get(SshSignInModel.NEWS));
                    }
                    for (var count : List.of(SshSignInModel.TIMES, SshSignInModel.STARTED, SshSignInModel.FILES,
                            SshSignInModel.NOT_KEPT)) {
                        held.set(count, Math.max(held.get(count), told.get(count)));
                    }
                    held.set(SshSignInModel.LAST_AT, later(held.get(SshSignInModel.LAST_AT), told.get(SshSignInModel.LAST_AT)));
                    held.set(SshSignInModel.ENDED_AT, told.get(SshSignInModel.ENDED_AT));
                }
                Row kept = held == null ? told : held;
                kept.set(SshSignInModel.SERVER_ID, id);
                kept.set(SshSignInModel.SEQ, told.get(SshSignInModel.SEQ));
                ofSignIns.save(kept);
            }
            SshProgramModel ofPrograms = Models.get(SshProgramModel.class);
            Set<UUID> foreign = new HashSet<>();   // sign-ins of this server or of another one
            ofSignIns.find().where(SshSignInModel.ID.in(programs.stream().map(told -> told.get(SshProgramModel.SIGN_IN_ID))
                .distinct().toList())).all().stream().filter(row -> !id.equals(row.get(SshSignInModel.SERVER_ID)))
                .forEach(row -> foreign.add(row.get(SshSignInModel.ID)));
            Map<UUID, Instant> fresh = new HashMap<>();
            for (Row told : programs) {
                if (foreign.contains(told.get(SshProgramModel.SIGN_IN_ID))) {
                    continue;
                }
                Row held = ofPrograms.find().where(SshProgramModel.ID.eq(told.get(SshProgramModel.ID))).first();
                if (held != null && !id.equals(held.get(SshProgramModel.SERVER_ID))) {
                    continue;
                }
                if (held == null) {
                    fresh.merge(told.get(SshProgramModel.SIGN_IN_ID), told.get(SshProgramModel.FIRST_AT), SshRecords::earlier);
                } else {
                    held.set(SshProgramModel.TIMES, Math.max(held.get(SshProgramModel.TIMES), told.get(SshProgramModel.TIMES)));
                    held.set(SshProgramModel.LAST_AT, later(held.get(SshProgramModel.LAST_AT), told.get(SshProgramModel.LAST_AT)));
                }
                Row kept = held == null ? told : held;
                kept.set(SshProgramModel.SERVER_ID, id);
                kept.set(SshProgramModel.SEQ, told.get(SshProgramModel.SEQ));
                ofPrograms.save(kept);
            }
            Row recorder = recorder(id);
            recorder.set(SshRecorderModel.HAVE, Math.max(recorder.get(SshRecorderModel.HAVE), have));
            recorder.set(SshRecorderModel.HEARD_AT, Now.instant());
            recorder.set(SshRecorderModel.MAY_BE_CHECKED, mayBeChecked);
            tell(recorder, server, standing);
            Models.get(SshRecorderModel.class).save(recorder);
            if (!fresh.isEmpty()) {
                boolean judged = SshChecks.judges(server);
                for (Row row : ofSignIns.find().where(SshSignInModel.ID.in(List.copyOf(fresh.keySet()))).all()) {
                    if (judged) {
                        row.set(SshSignInModel.UNCHECKED_SINCE, earlier(row.get(SshSignInModel.UNCHECKED_SINCE),
                            fresh.get(row.get(SshSignInModel.ID))));
                    } else {
                        SshChecks.leftUnseen(row);
                    }
                    ofSignIns.save(row);
                }
            }
            return null;
        });
    }

    /** Keeps whether the server of a copy lets a model of this one look at it while it is kept to chosen people. */
    public synchronized void mayBeChecked(@NonNull UUID server, boolean may) {
        Row copy = recorder(server);
        if (copy.get(SshRecorderModel.HAVE) > 0 && may != Boolean.TRUE.equals(copy.get(SshRecorderModel.MAY_BE_CHECKED))) {
            copy.set(SshRecorderModel.MAY_BE_CHECKED, may);
            Models.get(SshRecorderModel.class).save(copy);
        }
    }

    /** Changes rows under the lock of their writers, in one transaction. */
    synchronized <T> T changing(@NonNull Supplier<T> change) {
        return Models.get(SshSignInModel.class).getResolvedDatasource().inTransaction(change);
    }

    private static @Nullable Instant earlier(@Nullable Instant one, @Nullable Instant other) {
        return one == null || other != null && other.isBefore(one) ? other : one;
    }

    private static @NonNull Instant later(@NonNull Instant one, @NonNull Instant other) {
        return one.isAfter(other) ? one : other;
    }

    /** A test's clean start. */
    synchronized void forgetThisRun() {
        this.open.clear();
        this.logged.clear();
        this.unseen.clear();
        this.young.clear();
        this.onSince = null;
        this.seq = -1;
        this.secretsAt = Instant.EPOCH;
        this.sweptAt = Instant.EPOCH;
    }
}
