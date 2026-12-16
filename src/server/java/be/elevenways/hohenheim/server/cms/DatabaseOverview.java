package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetBadge;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * A managed database's front door (the right-hand column of the Databases page, and the Databases list's selected
 * record beside it): how it is reached, which apps use it and the dumps it has on disk. Everything here is a stored
 * fact; nothing dials the engine per render.
 *
 * AIDEV-NOTE: the password is no fact here: a reader the Restore tab's own gate admits
 * ({@link DatabaseConnectionCard#passwordReadableBy}) gets a link to that tab, whose connection card reveals it per
 * press ({@link HohenheimSecrets#DATABASE_PASSWORD}); anyone else sees no row.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
final class DatabaseOverview {

    private DatabaseOverview() {
    }

    /** The database's landing tab. */
    static @NonNull RecordOverview<Row> tab() {
        return RecordOverview.<Row>fields(RecordOverview.SLUG, HohenheimMicrocopy.INSTANCE.of("overview"))
            .withoutFields()
            .widgets(DatabaseOverview::widgets);
    }

    private static @NonNull WidgetTree widgets(@NonNull Row database, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();
        String panelSlug = CmsSupport.panelSlug(conduit);
        Integer id = database.get(DatabaseModel.ID);

        List<WidgetInstance> main = new ArrayList<>();
        main.add(CardWidget.ofFacts(HohenheimMicrocopy.DATABASE_TAB.of("connection"),
            HohenheimMicrocopy.DATABASE_OVERVIEW.of("how_apps_connect_value"),
            connectionFacts(database, access, panelSlug, locales, resolver)));
        main.add(CardWidget.ofFacts(HohenheimMicrocopy.DATABASE_TAB.of("used_by"),
            usedByFacts(id, panelSlug, locales, resolver)));
        // Networks are an operator's: a project's own reader is told nothing of them.
        if (id != null && HohenheimAccess.isAdmin(access)) {
            main.add(CardWidget.ofFacts(HohenheimMicrocopy.DATABASE_OVERVIEW.of("on_networks"),
                HohenheimMicrocopy.DATABASE_OVERVIEW.of("on_networks_lead"),
                networkFacts(database, panelSlug, locales, resolver)));
        }

        List<WidgetInstance> side = new ArrayList<>();
        side.add(CardWidget.ofFacts(HohenheimMicrocopy.DATABASE_OVERVIEW.of("backups"),
            backupFacts(database, HohenheimAccess.isAdmin(access), locales, resolver)));
        if (id != null) {
            side.add(AppOverview.recent(Models.get(DatabaseModel.class), id, access));
        }
        return AppOverview.compose(List.of(), main, side);
    }

    /** Engine, where it runs, the address and names an app connects with, and the password for a reader it admits. */
    private static @NonNull List<WidgetFact> connectionFacts(@NonNull Row database, @NonNull AccessContext access,
                                                             @NonNull String panelSlug, @NonNull LocaleChain locales,
                                                             @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        // The project it is made for, a fact of its own beside the name its project gave it.
        Integer recordId = database.get(DatabaseModel.ID);
        Row project = recordId == null ? null : Projects.projectOf(DatabaseModel.MODEL_ID, recordId);
        if (project != null && DatabaseParts.projectsSaid(access).test(project)) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project").resolve(locales, resolver),
                String.valueOf((Object) project.get(ProjectModel.NAME))));
        }
        Object engine = database.get(DatabaseModel.ENGINE);
        if (engine != null) {
            facts.add(WidgetFact.badge(HohenheimMicrocopy.DATABASE_TAB.of("engine").resolve(locales, resolver),
                WidgetBadge.of(DatabaseModel.ENGINE, engine, locales, resolver)));
        }
        Integer engineId = database.get(DatabaseModel.ENGINE_ID);
        String runsOn = runsOn(database).resolve(locales, resolver);
        facts.add(DatabaseModel.isShared(database) && engineId != null
            ? WidgetFact.link(text("runs_on", locales, resolver), runsOn,
                CmsRoutes.detail(panelSlug, HohenheimSlugs.DATABASE_ENGINES, engineId).toUrl())
            : WidgetFact.of(text("runs_on", locales, resolver), runsOn));
        // The name an attached app dials over its link network, at the engine's own port; nothing while none serves.
        Integer id = database.get(DatabaseModel.ID);
        String handle = id == null ? null : DatabaseInstances.handleOf(id);
        ManagedDatabase.Engine kind = ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
        facts.add(WidgetFact.of(text("connect_with", locales, resolver),
            handle == null || kind == null ? null : handle + ":" + kind.port()));
        facts.add(WidgetFact.of(HohenheimMicrocopy.DATABASE_TAB.of("database")
            .resolve(locales, resolver), database.get(DatabaseModel.DB_NAME)));
        facts.add(WidgetFact.of(HohenheimMicrocopy.DATABASE_TAB.of("user")
            .resolve(locales, resolver), database.get(DatabaseModel.DB_USER)));
        // A Mongo user signs in at a database of its own choosing, which an address built by hand must name.
        Microcopy signsIn = DatabaseEnvInjection.signsInAt(database);
        if (signsIn != null) {
            facts.add(WidgetFact.of(text("signs_in", locales, resolver), signsIn.resolve(locales, resolver)));
        }
        if (id != null && DatabaseConnectionCard.passwordReadableBy(database, access)) {
            facts.add(WidgetFact.link(HohenheimMicrocopy.DATABASE_TAB.of("password").resolve(locales, resolver),
                HohenheimMicrocopy.DATABASE_OVERVIEW.of("password_where")
                    .withArg("tab", HohenheimMicrocopy.DATABASE.of("restore")).resolve(locales, resolver),
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.DATABASES, id, HohenheimSlugs.Tab.RESTORE).toUrl()));
        }
        return facts;
    }

    /** The live workloads holding this database's credentials, each linking to its own front door. */
    private static @NonNull List<WidgetFact> usedByFacts(@Nullable Integer id, @NonNull String panelSlug,
                                                         @NonNull LocaleChain locales,
                                                         @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        List<Row> instances = id == null ? List.of() : InstanceDatabaseLinks.liveInstances(id);
        for (Row instance : instances) {
            Object kind = instance.get(InstanceModel.KIND);
            facts.add(WidgetFact.link(
                kind == null ? "" : WidgetBadge.of(InstanceModel.KIND, kind, locales, resolver).label(),
                String.valueOf((Object) instance.get(InstanceModel.NAME)),
                InstanceParts.recordRoute(panelSlug, instance, null).toUrl()));
        }
        if (facts.isEmpty()) {
            facts.add(WidgetFact.of(text("used_by_none", locales, resolver),
                text("used_by_none_detail", locales, resolver)));
        }
        return facts;
    }

    /**
     * Each network of one's own the engine serving it is on, by name, linking to the network's page, with the name,
     * address and port an app there connects to.
     */
    private static @NonNull List<WidgetFact> networkFacts(@NonNull Row database, @NonNull String panelSlug,
                                                          @NonNull LocaleChain locales,
                                                          @Nullable MessageResolver resolver) {
        Row engine = DatabaseInstances.owned(database.get(DatabaseModel.ID));
        List<OwnNetworks.Place> places = engine == null ? List.of()
            : OwnNetworks.placesOf(List.of(engine.get(InstanceModel.ID))).getOrDefault(
                (Integer) engine.get(InstanceModel.ID), List.of());
        List<WidgetFact> facts = new ArrayList<>();
        for (OwnNetworks.Place place : places) {
            facts.add(WidgetFact.link(place.network(), reachedOn(database, place).resolve(locales, resolver),
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.NETWORKS, place.networkId(), HohenheimSlugs.Tab.SUMMARY)
                    .toUrl()));
        }
        Microcopy left = leftWords(database);
        if (facts.isEmpty() && left != null) {
            facts.add(WidgetFact.of(text("on_networks_left", locales, resolver), left.resolve(locales, resolver)));
        } else if (facts.isEmpty()) {
            facts.add(WidgetFact.of(text("on_networks_none", locales, resolver),
                text("on_networks_none_detail", locales, resolver)));
        }
        return facts;
    }

    /**
     * @return that its engine left networks of one's own when it went to the trash and must be added to them again,
     *         naming them; null when it left none, or joined one since
     */
    static @Nullable Microcopy leftWords(@NonNull Row database) {
        String left = database.get(DatabaseModel.LEFT_NETWORKS);
        if (left == null || left.isBlank()) {
            return null;
        }
        List<Microcopy> names = left.lines().filter(name -> !name.isBlank()).map(Microcopy::literal).toList();
        return HohenheimMicrocopy.DATABASE_OVERVIEW.of("on_networks_left_detail").withArg("count", names.size())
            .withArg("networks", Microcopy.list(names, ListStyle.CONJUNCTION));
    }

    /** @return where an app on that network connects to the database: its name there, its address and its port */
    static @NonNull Microcopy reachedOn(@NonNull Row database, OwnNetworks.@NonNull Place place) {
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
        return engine == null
            ? HohenheimMicrocopy.OWN_NETWORK.of("net_member_name").withArg("name", place.name())
                .withArg("address", place.address())
            : HohenheimMicrocopy.OWN_NETWORK.of("net_database_reached").withArg("name", place.name())
                .withArg("address", place.address()).withArg("port", String.valueOf(engine.port()));
    }

    /**
     * The complete dumps on the backup target, newest first, under the retention they are kept to, when the nightly
     * dump runs next and the last one was taken, and to an operator whether they share drives with its data.
     */
    private static @NonNull List<WidgetFact> backupFacts(@NonNull Row database, boolean operator,
                                                         @NonNull LocaleChain locales,
                                                         @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        if (Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
            facts.add(WidgetFact.of(text("backup_temporary", locales, resolver),
                text("backup_temporary_detail", locales, resolver)));
            return facts;
        }
        String target = DatabaseBackups.targetNameFor(database);
        Integer ownKept = database.get(DatabaseModel.DUMPS_KEPT);
        facts.add(WidgetFact.of(text("kept", locales, resolver), HohenheimMicrocopy.DATABASE_OVERVIEW.of("kept_value")
            .withArg("count", ownKept != null ? ownKept
                : Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION))
            .withArg("target", target != null ? target : "-")
            .resolve(locales, resolver)));
        List<DatabaseBackups.Stored> dumps = DatabaseBackups.stored(database.get(DatabaseModel.ID));
        facts.add(WidgetFact.of(text("nightly_dump", locales, resolver), DatabaseParts.nightlyDumpWords(
            BackupDatabases.nextRuns().apply(Now.instant()), dumps.isEmpty() ? null : dumps.getFirst())
            .resolve(locales, resolver)));
        for (DatabaseBackups.Stored dump : dumps) {
            facts.add(WidgetFact.instant(Wording.bytes(Reader.of(locales, resolver), dump.bytes(), resolver),
                dump.at().toString()));
        }
        if (dumps.isEmpty()) {
            facts.add(WidgetFact.of(text("backup_never", locales, resolver),
                DatabaseParts.neverBackedUpDetail(database).resolve(locales, resolver)));
        }
        // Whether those dumps share drives with its data, to an operator (AreaStorages, as an app's read says it).
        Microcopy beside = operator ? AreaStorages.besideDumps(database) : null;
        if (beside != null) {
            facts.add(WidgetFact.of(text("dumps_drives", locales, resolver), beside.resolve(locales, resolver)));
        }
        return facts;
    }

    /**
     * Where a database runs, in words: its shared engine and host (an engine row that is gone reads as its id), or
     * its own container's host.
     */
    static @NonNull Microcopy runsOn(@NonNull Row database) {
        Integer engineId = database.get(DatabaseModel.ENGINE_ID);
        Row engine = DatabaseModel.isShared(database) ? Models.get(DatabaseEngineModel.class).findById(engineId) : null;
        return runsOn(database, HostModel.canonicalNameOf(database.get(DatabaseModel.HOST_ID)),
            engine != null ? String.valueOf((Object) engine.get(DatabaseEngineModel.NAME)) : "#" + engineId);
    }

    /**
     * @param host   the name of the host it runs on
     * @param engine the name of the shared engine it lives on, read only for a shared database
     * @return where a database runs, in words, from names its caller read
     */
    static @NonNull Microcopy runsOn(@NonNull Row database, @NonNull String host, @NonNull String engine) {
        if (!DatabaseModel.isShared(database)) {
            return HohenheimMicrocopy.DATABASE_OVERVIEW.of("runs_on_dedicated").withArg("host", host);
        }
        return HohenheimMicrocopy.DATABASE_OVERVIEW.of("runs_on_shared").withArg("host", host)
            .withArg("engine", engine);
    }

    /**
     * Where a database runs as a list's line under its name says it: its shared server alone, or a server of its own,
     * the host being the list's own column (S1.19: the whole sentence was cut there).
     *
     * @param engine the name of the shared engine it lives on, read only for a shared database
     */
    static @NonNull Microcopy listedOn(@NonNull Row database, @NonNull String engine) {
        return DatabaseModel.isShared(database)
            ? HohenheimMicrocopy.DATABASE_OVERVIEW.of("listed_on_shared").withArg("engine", engine)
            : HohenheimMicrocopy.DATABASE_OVERVIEW.of("listed_on_dedicated");
    }

    private static @NonNull String text(@NonNull String key, @NonNull LocaleChain locales,
                                        @Nullable MessageResolver resolver) {
        return HohenheimMicrocopy.DATABASE_OVERVIEW.of(key).resolve(locales, resolver);
    }
}
