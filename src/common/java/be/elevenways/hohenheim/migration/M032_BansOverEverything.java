package be.elevenways.hohenheim.migration;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The schema changes after M031_UploadRefusals.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it. Each lane adds its own block to up() and down(), kept separable.
 *
 * Bans over everything (lane hh-bans, 2026-12-28): every automatic ban in force over what only a program does refuses
 * everything from now on, and an address with two of them keeps the one that ends last. A ban by hand and one a person
 * may have earned keep what they refuse. What a ban was decided from is stored from now on (bans.suspect and
 * bans.seen_at), for a widened one the place it refused before, so it can be decided again; down() gives it back.
 *
 * AIDEV-NOTE: who was behind a ban is stored nowhere, so it is read off what is: a ban over the shared reputation of
 * step 2 or higher was a program's, always. One over this server's own events is taken for a program's where the event
 * that tipped it is one only a program sets off and its step is not one of the first two, which are a person's alone;
 * an address on its third ban in a year over such an event is one too. Any other keeps what it refuses.
 *
 * The operating system's updates (lane hh-system, 2026-12-28): what each machine last said of them (server_systems),
 * every install (system_update_runs), and on a server its nightly switch, its hour and what its last reading found.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M032_BansOverEverything extends HohenheimMigration {

    private static final String EVERYTHING = "everything";
    private static final String REPUTATION = "reputation";

    /** The lowest step of a ban over what only a program does, as BanLadder had it. */
    private static final int PROGRAMS_FIRST_STEP = 2;

    /** The events only a program sets off, as ThreatScorer had them. */
    private static final Set<String> ONLY_A_PROGRAM = Set.of("proxy.domain_miss", "proxy.probe", "site.login_attempt",
        "ssh.invalid_user", "ssh.preauth_abort", "ssh.max_attempts", "ssh.protocol_abuse");

    public M032_BansOverEverything() {
        super("2026_12_28_000001", "bans_over_everything");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Bans over everything (lane hh-bans, 2026-12-28).
        builder.alterTable("bans", table -> {
            table.addColumn("suspect", ColumnType.STRING, column -> column.nullable(true).maxLength(16));
            table.addColumn("seen_at", ColumnType.STRING, column -> column.nullable(true).maxLength(16));
        });
        builder.data("make every program's ban in force one over everything, one for each address", "1",
            M032_BansOverEverything::widen);
        // Who comes through a banned address (lane hh-bans, 2026-12-29); null, so each ban in force is looked at once.
        builder.alterTable("bans", table ->
            table.addColumn("used_by", ColumnType.STRING, column -> column.nullable(true).maxLength(16)));
        // The operating system's updates (lane hh-system, 2026-12-28).
        builder.createTable("server_systems", table -> {
            table.id();
            table.addColumn("machine", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("read_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("tried_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("said", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("trouble", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.unique("server_systems_machine_unique", List.of("machine"));
        });
        builder.createTable("system_update_runs", table -> {
            table.id();
            table.addColumn("machine", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("token", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("trigger", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("choice", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("packages", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("asked_by", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("started_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("outcome", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("reason", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("story", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.unique("system_update_runs_token_unique", List.of("token"));
            table.addIndex("system_update_runs_machine_started", List.of("machine", "started_at"));
            table.addIndex("system_update_runs_outcome", List.of("outcome"));
        });
        builder.alterTable("servers", table -> {
            table.addColumn("security_updates", ColumnType.BOOLEAN, column -> column.nullable(true));
            table.addColumn("security_updates_at", ColumnType.STRING, column -> column.nullable(true).maxLength(5));
            table.addColumn("security_updates_set_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("system", ColumnType.TEXT, column -> column.nullable(true));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Who comes through a banned address (lane hh-bans, 2026-12-29).
        builder.alterTable("bans", table -> table.dropColumn("used_by"));
        // The operating system's updates (lane hh-system, 2026-12-28).
        builder.alterTable("servers", table -> {
            table.dropColumn("system");
            table.dropColumn("security_updates_set_at");
            table.dropColumn("security_updates_at");
            table.dropColumn("security_updates");
        });
        builder.dropTable("system_update_runs");
        builder.dropTable("server_systems");
        // Bans over everything (lane hh-bans, 2026-12-28).
        builder.data("give every ban over everything the place it was seen at", "1", M032_BansOverEverything::narrow);
        builder.alterTable("bans", table -> {
            table.dropColumn("seen_at");
            table.dropColumn("suspect");
        });
    }

    private static void widen(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Bans bans = new Bans();
            Instant now = Now.instant();
            Map<String, Row> kept = new HashMap<>();
            for (Row ban : bans.table.find().where(bans.active.eq(true)).where(bans.liftedAt.isNull())
                    .where(bans.source.eq("auto")).all()) {
                Instant ends = ban.get(bans.expiresAt);
                String ip = ban.get(bans.ip);
                if (ip == null || ends != null && !ends.isAfter(now) || EVERYTHING.equals(ban.get(bans.scope))
                        || !bans.isAProgram(ban)) {
                    continue;
                }
                Row other = kept.get(ip);
                boolean outlasts = other == null || endsAfter(ends, other.get(bans.expiresAt));
                Row ended = outlasts ? other : ban;
                if (outlasts) {
                    kept.put(ip, ban);
                }
                if (ended != null) {
                    // Run out, not lifted: only a person lifts, and that would hold the next ban off.
                    Row written = bans.table.createEmptyRow();
                    written.set(bans.id, ended.get(bans.id));
                    written.set(bans.active, false);
                    written.set(bans.expiresAt, now);
                    bans.table.updateExisting(written);
                }
            }
            for (Row ban : kept.values()) {
                Row written = bans.table.createEmptyRow();
                written.set(bans.id, ban.get(bans.id));
                written.set(bans.scope, EVERYTHING);
                written.set(bans.suspect, "program");
                written.set(bans.seenAt, ban.get(bans.scope) == null ? "web" : ban.get(bans.scope));
                bans.table.updateExisting(written);
            }
        });
    }

    private static void narrow(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Bans bans = new Bans();
            for (Row ban : bans.table.find().where(bans.scope.eq(EVERYTHING)).all()) {
                Row written = bans.table.createEmptyRow();
                written.set(bans.id, ban.get(bans.id));
                // One by hand was seen nowhere: the version before made those of the sites.
                written.set(bans.scope, ban.get(bans.seenAt) == null ? "web" : ban.get(bans.seenAt));
                bans.table.updateExisting(written);
            }
        });
    }

    /** @return whether one end is after another; null is for good */
    private static boolean endsAfter(@Nullable Instant end, @Nullable Instant other) {
        return other != null && (end == null || end.isAfter(other));
    }

    /** The columns of the bans as they are at this version. */
    private static final class Bans {

        private final IntegerField id = IntegerField.builder().name("id").build();
        private final StringField ip = StringField.builder().name("ip").build();
        private final StringField source = StringField.builder().name("source").build();
        private final StringField eventType = StringField.builder().name("event_type").build();
        private final StringField scope = StringField.builder().name("scope").build();
        private final IntegerField step = IntegerField.builder().name("step").nullable(true).build();
        private final BooleanField active = BooleanField.builder("active").build();
        private final DateTimeField expiresAt = DateTimeField.builder().name("expires_at").build();
        private final DateTimeField liftedAt = DateTimeField.builder().name("lifted_at").build();
        private final StringField suspect = StringField.builder().name("suspect").build();
        private final StringField seenAt = StringField.builder().name("seen_at").build();
        private final FrozenModel table = new FrozenModel("bans", this.id, this.ip, this.source, this.eventType,
            this.scope, this.suspect, this.seenAt, this.step, this.active, this.expiresAt, this.liftedAt);

        private boolean isAProgram(@NonNull Row ban) {
            Integer climbed = ban.get(this.step);
            String event = ban.get(this.eventType);
            if (REPUTATION.equals(event)) {
                return climbed != null && climbed >= PROGRAMS_FIRST_STEP;
            }
            // A ban from before the ladder has no step: the event that tipped it is all that was kept.
            return event != null && ONLY_A_PROGRAM.contains(event)
                && (climbed == null || climbed >= PROGRAMS_FIRST_STEP);
        }
    }
}
