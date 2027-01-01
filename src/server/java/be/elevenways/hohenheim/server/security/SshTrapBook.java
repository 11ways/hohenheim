package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.SshTrapLineModel;
import be.elevenways.hohenheim.model.SshTrapModel;
import be.elevenways.hohenheim.model.SshTrapTryModel;
import be.elevenways.hohenheim.model.SshTrapVisitModel;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.trap.TrapEvent;
import be.elevenways.hohenheim.server.trap.TrapSpoolReader;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.PasswordService;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.registry.Registries;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What the SSH trap wrote, read from its spool into rows a page can show: who got in, what they did, which names they tried.
 *
 * AIDEV-NOTE: everything read here was typed by an attacker and passes {@link StrangerText} before it is stored. A file
 * sent is a size and a digest; its content never leaves the trap's memory. A password is compared with ours by a keyed
 * digest made anew with every start, and is stored only while the setting keeps it; what is said of a match names the
 * kind of record alone, never the value.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshTrapBook {

    /** How long a visit, its lines and the names tried are kept. */
    public static final Duration KEPT = Duration.ofDays(30);

    private static final String PASSWORD = "password";
    private static final String KEY = "key";
    private static final int LINES_AT_ONCE = 200;
    private static final int PAGES_AT_ONCE = 50;
    private static final int LONGEST_TEXT = 4_000;
    private static final int LONGEST_NAME = 200;
    private static final int SHORTEST_SECRET = 8;
    /** The most visits and names kept, the oldest going first: a flood fills no disk. */
    private static final int MOST_ROWS = 20_000;
    private static final int PIECES_BY_HAND = 4;
    private static final long MILLIS_BY_HAND = 500;
    private static final Duration SECRETS_KEPT = Duration.ofMinutes(5);

    private final byte[] salt = new byte[32];
    private Map<String, String> ours = Map.of();
    private Instant oursAt = Instant.EPOCH;
    private Instant sweptAt = Instant.EPOCH;

    SshTrapBook() {
        new SecureRandom().nextBytes(this.salt);
    }

    /** @return the one row of this server's trap, unsaved while there never was one */
    static @NonNull Row trap() {
        SshTrapModel model = Models.get(SshTrapModel.class);
        Row row = model.find().noCache().first();
        if (row == null) {
            row = model.createEmptyRow();
            row.set(SshTrapModel.STANDING, SshTrap.Standing.OFF.token());
            row.set(SshTrapModel.SINCE, Now.instant());
            row.set(SshTrapModel.READ_OFFSET, 0L);
            row.set(SshTrapModel.UNREADABLE, 0L);
        }
        return row;
    }

    /**
     * Reads what is new in the folder; a page and where it ended are one change.
     *
     * @return the file the reading stands in, null while there is none
     */
    synchronized @Nullable String read(@NonNull Path folder) throws IOException {
        for (int page = 0; page < PAGES_AT_ONCE; page++) {
            Row trap = trap();
            String file = trap.get(SshTrapModel.READ_FILE);
            TrapSpoolReader.Page read = TrapSpoolReader.read(folder,
                file == null ? null : new TrapSpoolReader.Position(file, trap.get(SshTrapModel.READ_OFFSET)), LINES_AT_ONCE);
            TrapSpoolReader.Position next = read.next();
            if (next == null) {
                return null;
            }
            // Before the change below: an account's password is slow to compare, and nobody else writes meanwhile.
            Map<TrapEvent.Password, String> found = this.oursIn(read.entries());
            Models.get(SshTrapModel.class).getResolvedDatasource().inTransaction(() -> {
                Map<String, Row> visits = new HashMap<>();
                read.entries().forEach(entry -> this.keep(entry, visits, found));
                visits.values().forEach(Models.get(SshTrapVisitModel.class)::save);
                trap.set(SshTrapModel.READ_FILE, next.file());
                trap.set(SshTrapModel.READ_OFFSET, next.offset());
                trap.set(SshTrapModel.UNREADABLE, trap.get(SshTrapModel.UNREADABLE) + read.unreadable());
                Models.get(SshTrapModel.class).save(trap);
                return null;
            });
            if (!read.more()) {
                break;
            }
        }
        this.tell();
        return trap().get(SshTrapModel.READ_FILE);
    }

    /** @return the tries with a password of ours, each with the kind of record it belongs to */
    private @NonNull Map<TrapEvent.Password, String> oursIn(@NonNull List<TrapSpoolReader.Entry> entries) {
        Map<TrapEvent.Password, String> found = new HashMap<>();
        List<TrapEvent.Password> tries = entries.stream().map(TrapSpoolReader.Entry::event)
            .filter(TrapEvent.Password.class::isInstance).map(TrapEvent.Password.class::cast)
            .filter(tried -> tried.password().length() >= SHORTEST_SECRET).distinct().toList();
        if (tries.isEmpty()) {
            return found;
        }
        Map<String, String> ours = this.ours();
        List<Row> accounts = Models.get(UserModel.class).find().all();
        for (TrapEvent.Password tried : tries) {
            String whose = this.whose(tried.name(), tried.password(), ours, accounts);
            if (whose != null) {
                found.put(tried, whose);
            }
        }
        return found;
    }

    private void keep(TrapSpoolReader.@NonNull Entry entry, @NonNull Map<String, Row> visits,
                      @NonNull Map<TrapEvent.Password, String> ours) {
        String address = StrangerText.shown(entry.address(), 60);
        switch (entry.event()) {
            case TrapEvent.Password tried -> tried(entry, address, tried.name(), PASSWORD, tried.password(),
                tried.accepted(), ours.get(tried));
            case TrapEvent.Key offered -> tried(entry, address, offered.name(), KEY, offered.fingerprint(), false, null);
            case TrapEvent.TurnedAway away -> { }
            case TrapEvent.SignedIn in -> {
                Row visit = visit(entry, address, visits);
                visit.set(SshTrapVisitModel.NAME, StrangerText.shown(in.name(), LONGEST_NAME));
                visit.set(SshTrapVisitModel.CLIENT, StrangerText.shown(in.client(), LONGEST_NAME));
            }
            case TrapEvent.Line typed -> {
                Row visit = visit(entry, address, visits);
                add(visit, SshTrapVisitModel.TYPED);
                if (typed.pieces() >= PIECES_BY_HAND && typed.typed() >= MILLIS_BY_HAND) {
                    visit.set(SshTrapVisitModel.BY_HAND, true);
                }
                line(entry, visit, typed.text() + (typed.cut() ? "\u2026" : ""), typed.answer(), null, null);
            }
            case TrapEvent.Wanted wanted -> {
                Row visit = visit(entry, address, visits);
                add(visit, wanted.want() == TrapEvent.Want.FETCH ? SshTrapVisitModel.FETCHED : SshTrapVisitModel.PASSED);
                line(entry, visit, wanted.target(), null, BlastString.lower(wanted.want().name()), null);
            }
            case TrapEvent.Planted planted -> {
                Row visit = visit(entry, address, visits);
                add(visit, SshTrapVisitModel.PLANTED);
                line(entry, visit, planted.key(), planted.place(), null, null);
            }
            case TrapEvent.Upload sent -> {
                Row visit = visit(entry, address, visits);
                add(visit, SshTrapVisitModel.UPLOADS);
                visit.set(SshTrapVisitModel.UPLOAD_BYTES, visit.get(SshTrapVisitModel.UPLOAD_BYTES) + sent.bytes());
                line(entry, visit, sent.name(), sent.sha256(), BlastString.lower(sent.way().name()), sent.bytes());
            }
            case TrapEvent.Ended ended -> {
                Row visit = visit(entry, address, visits);
                visit.set(SshTrapVisitModel.ENDED_AT, entry.at());
                visit.set(SshTrapVisitModel.ENDED_WHY, BlastString.lower(ended.why().name()));
            }
        }
    }

    private static void add(@NonNull Row visit, @NonNull IntegerField count) {
        visit.set(count, visit.get(count) + 1);
    }

    private static @NonNull Row visit(TrapSpoolReader.@NonNull Entry entry, @NonNull String address,
                                      @NonNull Map<String, Row> visits) {
        String session = StrangerText.shown(entry.session(), 60);
        Row visit = visits.computeIfAbsent(session, name -> {
            SshTrapVisitModel model = Models.get(SshTrapVisitModel.class);
            Row known = model.find().noCache().where(SshTrapVisitModel.SESSION.eq(name)).first();
            if (known != null) {
                return known;
            }
            Row made = model.createEmptyRow();
            made.set(SshTrapVisitModel.SESSION, name);
            made.set(SshTrapVisitModel.ADDRESS, address);
            made.set(SshTrapVisitModel.NAME, "");
            made.set(SshTrapVisitModel.CLIENT, "");
            made.set(SshTrapVisitModel.BEGAN_AT, entry.at());
            made.set(SshTrapVisitModel.LAST_AT, entry.at());
            made.set(SshTrapVisitModel.TRIES, triedBy(address));
            made.set(SshTrapVisitModel.BANNED_SINCE, blockedSince(address));
            made.set(SshTrapVisitModel.UPLOAD_BYTES, 0L);
            for (var count : List.of(SshTrapVisitModel.TYPED, SshTrapVisitModel.FETCHED, SshTrapVisitModel.PASSED,
                    SshTrapVisitModel.UPLOADS, SshTrapVisitModel.PLANTED)) {
                made.set(count, 0);
            }
            model.save(made);
            return made;
        });
        visit.set(SshTrapVisitModel.LAST_AT, entry.at());
        return visit;
    }

    private static int triedBy(@NonNull String address) {
        return Models.get(SshTrapTryModel.class).find().noCache().where(SshTrapTryModel.ADDRESS.eq(address))
            .where(SshTrapTryModel.WAY.eq(PASSWORD)).all().stream().mapToInt(row -> row.get(SshTrapTryModel.TIMES)).sum();
    }

    private static @Nullable Instant blockedSince(@NonNull String address) {
        return Models.get(BanModel.class).find().where(BanModel.IP.eq(address)).where(BanModel.ACTIVE.eq(true)).all().stream()
            .map(ban -> ban.get(BanModel.CREATED_AT)).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
    }

    private static void line(TrapSpoolReader.@NonNull Entry entry, @NonNull Row visit, @NonNull String text,
                             @Nullable String answer, @Nullable String detail, @Nullable Long bytes) {
        SshTrapLineModel model = Models.get(SshTrapLineModel.class);
        Row line = model.createEmptyRow();
        line.set(SshTrapLineModel.VISIT_ID, visit.get(SshTrapVisitModel.ID));
        line.set(SshTrapLineModel.SEQ, visit.get(SshTrapVisitModel.TYPED) + visit.get(SshTrapVisitModel.FETCHED)
            + visit.get(SshTrapVisitModel.PASSED) + visit.get(SshTrapVisitModel.UPLOADS) + visit.get(SshTrapVisitModel.PLANTED));
        line.set(SshTrapLineModel.AT, entry.at());
        line.set(SshTrapLineModel.KIND, entry.event().kind());
        line.set(SshTrapLineModel.TEXT, StrangerText.shown(text, LONGEST_TEXT));
        line.set(SshTrapLineModel.ANSWER, answer == null ? null : StrangerText.shown(answer, LONGEST_TEXT));
        line.set(SshTrapLineModel.DETAIL, detail);
        line.set(SshTrapLineModel.BYTES, bytes);
        model.save(line);
    }

    /** @param whose the kind of record of ours the password belongs to, null for none known here */
    private static void tried(TrapSpoolReader.@NonNull Entry entry, @NonNull String address, @NonNull String typedName,
                              @NonNull String way, @NonNull String typed, boolean letIn, @Nullable String whose) {
        String name = StrangerText.shown(typedName, LONGEST_NAME);
        // One of ours is never readable here, whatever the setting says.
        String kept = whose == null && (!way.equals(PASSWORD) || keepsPasswords()) ? StrangerText.shown(typed, LONGEST_NAME)
            : null;
        SshTrapTryModel model = Models.get(SshTrapTryModel.class);
        Row row = model.find().noCache().where(SshTrapTryModel.ADDRESS.eq(address)).where(SshTrapTryModel.NAME.eq(name))
            .where(SshTrapTryModel.WAY.eq(way)).all().stream()
            .filter(had -> Objects.equals(had.get(SshTrapTryModel.PASSWORD), kept)
                && Objects.equals(had.get(SshTrapTryModel.OURS), whose)).findFirst().orElse(null);
        if (row == null) {
            row = model.createEmptyRow();
            row.set(SshTrapTryModel.ADDRESS, address);
            row.set(SshTrapTryModel.NAME, name);
            row.set(SshTrapTryModel.WAY, way);
            row.set(SshTrapTryModel.PASSWORD, kept);
            row.set(SshTrapTryModel.OURS, whose);
            row.set(SshTrapTryModel.TIMES, 0);
            row.set(SshTrapTryModel.FIRST_AT, entry.at());
            row.set(SshTrapTryModel.LET_IN, false);
            row.set(SshTrapTryModel.OURS_TOLD, false);
        }
        row.set(SshTrapTryModel.TIMES, row.get(SshTrapTryModel.TIMES) + 1);
        row.set(SshTrapTryModel.LAST_AT, entry.at());
        row.set(SshTrapTryModel.LET_IN, letIn || row.get(SshTrapTryModel.LET_IN));
        model.save(row);
    }

    static boolean keepsPasswords() {
        return HohenheimSettings.isOn(HohenheimSettings.SshTrap.KEEP_PASSWORDS);
    }

    /** @return the kind of record of ours with this password, null for none that is known here */
    private @Nullable String whose(@NonNull String name, @NonNull String password, @NonNull Map<String, String> ours,
                                   @NonNull List<Row> accounts) {
        String secret = ours.get(this.digest(password));
        if (secret != null) {
            return secret;
        }
        // An account's password is stored hashed on purpose slowly: only the accounts of that very name are asked.
        for (Row user : accounts) {
            String email = user.get(UserModel.EMAIL);
            if (email != null && (email.equalsIgnoreCase(name) || BlastString.lower(email).startsWith(BlastString.lower(name) + '@'))
                    && PasswordService.verifyPassword(user.get(UserModel.ID), password)) {
                return UserModel.MODEL_ID.toString();
            }
        }
        return null;
    }

    /** @return the digests of every secret a record here holds, each with the kind of record */
    private @NonNull Map<String, String> ours() {
        Instant now = Now.instant();
        if (now.isBefore(this.oursAt.plus(SECRETS_KEPT)) && !now.isBefore(this.oursAt)) {
            return this.ours;
        }
        Map<String, String> digests = new HashMap<>();
        for (Model model : Registries.MODELS) {
            List<Field<?, ?>> secret = model.getSchema().getFields().values().stream().<Field<?, ?>>map(field -> field)
                .filter(Field::isSecret).toList();
            if (secret.isEmpty() || !model.resolvesDatasource()) {
                continue;
            }
            for (Row row : model.find().all()) {
                for (Field<?, ?> field : secret) {
                    if (row.get(field) instanceof String value && value.length() >= SHORTEST_SECRET) {
                        digests.put(this.digest(value), model.getModelId().toString());
                    }
                }
            }
        }
        this.ours = digests;
        this.oursAt = now;
        return digests;
    }

    private @NonNull String digest(@NonNull String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.salt, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException("every Java has HMAC-SHA-256", missing);
        }
    }

    /** Tells once of each name tried with a password of ours; what could not be told is told the next time. */
    private void tell() {
        for (Row row : Models.get(SshTrapTryModel.class).find().noCache().where(SshTrapTryModel.OURS.isNotNull())
                .where(SshTrapTryModel.OURS_TOLD.eq(false)).all()) {
            int told = Alerts.trySend(NotificationEvents.SSH_TRAP_OURS, Alerts.about(SshTrapTryModel.MODEL_ID, row.get(SshTrapTryModel.ID)),
                HohenheimMicrocopy.ALERT.of("ssh_trap_ours").withArg("address", row.get(SshTrapTryModel.ADDRESS)),
                HohenheimMicrocopy.SSH_TRAP.of("ours_alert").withArg("address", row.get(SshTrapTryModel.ADDRESS)).withArg("name", row.get(SshTrapTryModel.NAME))
                    .withArg("kind", kindOf(row.get(SshTrapTryModel.OURS))),
                CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_TRAP_TRIES).toUrl());
            if (told >= 0) {
                row.set(SshTrapTryModel.OURS_TOLD, true);
                Models.get(SshTrapTryModel.class).save(row);
            }
        }
    }

    /** @return the kind of record a password of ours belongs to, as a message takes it */
    public static @NonNull Noun kindOf(@Nullable String model) {
        for (Model known : Registries.MODELS) {
            if (known.getModelId().toString().equals(model)) {
                return known.noun();
            }
        }
        return Models.get(SshTrapTryModel.class).noun();   // a kind of an earlier release
    }

    /** Forgets what is older than anything is kept, what there is too much of, and passwords nobody keeps any more. */
    synchronized void sweep(@NonNull Instant at) {
        SshTrapTryModel tries = Models.get(SshTrapTryModel.class);
        if (!keepsPasswords()) {
            for (Row row : tries.find().noCache().where(SshTrapTryModel.WAY.eq(PASSWORD))
                    .where(SshTrapTryModel.PASSWORD.isNotNull()).all()) {
                row.set(SshTrapTryModel.PASSWORD, null);
                tries.save(row);
            }
        }
        if (at.isBefore(this.sweptAt.plus(Duration.ofHours(1)))) {
            return;
        }
        this.sweptAt = at;
        Instant oldest = at.minus(KEPT);
        tries.find().where(SshTrapTryModel.LAST_AT.lt(oldest)).delete();
        SshTrapVisitModel visits = Models.get(SshTrapVisitModel.class);
        List<UUID> gone = visits.find().noCache().where(SshTrapVisitModel.LAST_AT.lt(oldest)).all().stream()
            .map(row -> row.get(SshTrapVisitModel.ID)).toList();
        for (UUID visit : gone) {
            forget(visit);
        }
        long over = visits.find().count() - MOST_ROWS;
        if (over > 0) {
            visits.find().noCache().orderBy(SshTrapVisitModel.LAST_AT, SortOrder.ASC)
                .limit((int) over).all().forEach(row -> forget(row.get(SshTrapVisitModel.ID)));
        }
        long tooMany = tries.find().count() - MOST_ROWS;
        if (tooMany > 0) {
            tries.find().noCache().orderBy(SshTrapTryModel.LAST_AT, SortOrder.ASC)
                .limit((int) tooMany).all().forEach(row ->
                    tries.find().where(SshTrapTryModel.ID.eq(row.get(SshTrapTryModel.ID))).delete());
        }
    }

    private static void forget(@NonNull UUID visit) {
        Models.get(SshTrapLineModel.class).find().where(SshTrapLineModel.VISIT_ID.eq(visit)).delete();
        Models.get(SshTrapVisitModel.class).find().where(SshTrapVisitModel.ID.eq(visit)).delete();
    }
}
