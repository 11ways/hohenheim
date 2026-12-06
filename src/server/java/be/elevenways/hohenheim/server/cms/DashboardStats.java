package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.app.DashboardStat;
import be.elevenways.hohenheim.host.HostStanding;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The admin dashboard's count tiles as board FO137 draws them: Apps, Addresses, Databases, Servers and Backups, each
 * with the line saying what its count holds, read through the panel's own lists for the viewer.
 *
 * AIDEV-NOTE: a tile exists only where the list it counts and links to is registered and admits the viewer, so the
 * node's roles decide which tiles exist without a switch of their own. Every line is a fact the counted list already
 * shows (the app verdict, an address's HTTPS cell, the database servers list, the server verdict, the newest backup
 * or dump); a tile with no fact behind a line draws none, never an invented one. "Succeeded last night" is not said:
 * a backup records when it ran, not which night's schedule it belonged to. The Certificates tile is gone (board
 * FO137): a certificate that needs a look is an item of Needs attention (ProxyAttention), and the Certificates list
 * stays a tab of the addresses' cluster.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class DashboardStats {

    private DashboardStats() {
    }

    /**
     * @param apps the apps this panel lists for this viewer, read once for the dashboard
     * @return the tiles this viewer is offered, in display order
     */
    static @NonNull List<DashboardStat> read(@NonNull Panel panel, @NonNull List<AppDirectory.App> apps,
                                             @NonNull AccessContext access) {
        AppDirectory.Wording words = AppDirectory.Wording.of(access);
        List<DashboardStat> tiles = new ArrayList<>(5);
        if (AppDirectory.offers(panel, HohenheimSlugs.APPS, access)) {
            tiles.add(apps(panel, apps, words, ClusterLists.shows(access)));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.DOMAINS, access)) {
            tiles.add(addresses(panel, access, words));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.DATABASES, access)) {
            tiles.add(databases(panel, access, words));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.HOSTS, access)) {
            tiles.add(servers(panel, access, words));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.INSTANCE_BACKUPS, access)
                || AppDirectory.offers(panel, HohenheimSlugs.DATABASES, access)) {
            tiles.add(backups(panel, access, words));
        }
        return tiles;
    }

    /**
     * Every app, and how many of them run, are switched off and have a problem, by the verdict their pages lead with:
     * the Apps list's rows and its sidebar badge's problems, one reading ({@link AppDirectory#read}).
     *
     * @param linked whether the Apps list also shows the linked servers' apps: the tile then says its count is this
     *               server's, the list's own share of the count line it links to
     */
    private static @NonNull DashboardStat apps(@NonNull Panel panel, @NonNull List<AppDirectory.App> apps,
                                               AppDirectory.@NonNull Wording words, boolean linked) {
        Map<AppDirectory.Count, Integer> counted = new EnumMap<>(AppDirectory.Count.class);
        for (AppDirectory.App app : apps) {
            counted.merge(app.count(), 1, Integer::sum);
        }
        List<Microcopy> parts = new ArrayList<>(3);
        part(parts, "stat_apps_live", counted.getOrDefault(AppDirectory.Count.LIVE, 0));
        part(parts, "stat_apps_off", counted.getOrDefault(AppDirectory.Count.SWITCHED_OFF, 0));
        part(parts, "stat_apps_problem", AppDirectory.withProblem(apps));
        Microcopy label = linked
            ? HohenheimMicrocopy.DASHBOARD.of("apps_on_server").withArg("server", LinkedServers.ownName())
            : HohenheimMicrocopy.DASHBOARD.of("apps");
        return tile("apps", words.say(label), String.valueOf(apps.size()),
            words.join(parts), "cubes",
            panel, HohenheimSlugs.APPS);
    }

    /**
     * Every address the Addresses list holds, and how many of them HTTPS does not work for, by that list's own HTTPS
     * cell ({@link DomainParts#certificateCells}): "Not working", the words its row says.
     */
    private static @NonNull DashboardStat addresses(@NonNull Panel panel, @NonNull AccessContext access,
                                                    AppDirectory.@NonNull Wording words) {
        List<Row> addresses = AppDirectory.listed(panel, HohenheimSlugs.DOMAINS, access);
        Function<Row, @Nullable StateLineCell> https = DomainParts.certificateCells(addresses, access, panel.slug());
        int failing = 0;
        for (Row address : addresses) {
            StateLineCell cell = https.apply(address);
            if (cell != null && cell.is(CertCoverage.ERROR)) {
                failing++;
            }
        }
        List<Microcopy> parts = new ArrayList<>(1);
        part(parts, "stat_addresses_https", failing);
        return tile("addresses", words.say(HohenheimMicrocopy.SITE_DOMAIN.of("plural")),
            String.valueOf(addresses.size()), words.join(parts), "globe", panel, HohenheimSlugs.DOMAINS);
    }

    /** Every database the Databases list holds, on how many database servers the Database servers list holds. */
    private static @NonNull DashboardStat databases(@NonNull Panel panel, @NonNull AccessContext access,
                                                    AppDirectory.@NonNull Wording words) {
        int databases = AppDirectory.listed(panel, HohenheimSlugs.DATABASES, access).size();
        int engines = AppDirectory.listed(panel, HohenheimSlugs.DATABASE_ENGINES, access).size();
        List<Microcopy> parts = new ArrayList<>(1);
        part(parts, "stat_databases_servers", engines);
        return tile("databases", words.say(HohenheimMicrocopy.DASHBOARD.of("stat_databases")),
            String.valueOf(databases), words.join(parts), "database", panel, HohenheimSlugs.DATABASES);
    }

    /**
     * Every server, then what is wrong with them (board FO158 screen 6): how many are busy, nearly full or do not
     * answer, from the judgement stored on each (UsageTrouble) and its heartbeat, then how many stand otherwise than
     * taking new apps by their verdict's standing; nothing when all is well. With one server the tile opens it.
     */
    private static @NonNull DashboardStat servers(@NonNull Panel panel, @NonNull AccessContext access,
                                                  AppDirectory.@NonNull Wording words) {
        List<Row> servers = AppDirectory.listed(panel, HohenheimSlugs.HOSTS, access);
        int busy = 0;
        int full = 0;
        int silent = 0;
        for (Row server : servers) {
            busy += UsageTrouble.of(server, UsageTrouble.Rule.PROCESSOR).isEmpty() ? 0 : 1;
            full += HostAttention.nearlyFull(server) ? 1 : 0;
            silent += HostParts.statusCellOf(server).state().unanswering() ? 1 : 0;
        }
        Map<HostStanding, Integer> tally = new EnumMap<>(HostStanding.class);
        for (HostVerdict verdict : HostVerdict.ofAll(servers).values()) {
            tally.merge(verdict.standing(), 1, Integer::sum);
        }
        tally.remove(HostStanding.TAKING);
        List<Microcopy> parts = new ArrayList<>(tally.size() + 3);
        part(parts, "stat_servers_busy", busy);
        part(parts, "stat_servers_full", full);
        part(parts, "stat_servers_silent", silent);
        tally.forEach((standing, count) -> parts.add(standing.tally(count)));
        String opens = servers.size() == 1
            ? CmsRoutes.open(panel.slug(), HohenheimSlugs.HOSTS, (int) servers.getFirst().get(HostModel.ID)).toUrl()
            : CmsRoutes.list(panel.slug(), HohenheimSlugs.HOSTS).toUrl();
        return new DashboardStat("servers", words.say(HohenheimMicrocopy.DASHBOARD.of("stat_servers")),
            String.valueOf(servers.size()), words.join(parts), "server", opens);
    }

    /** Adds the count in its words to a tile's line, nothing for none. */
    private static void part(@NonNull List<Microcopy> parts, @NonNull String key, int count) {
        if (count > 0) {
            parts.add(HohenheimMicrocopy.DASHBOARD.of(key).withArg("count", count));
        }
    }

    /**
     * What is backed up: of the workloads an operator expects backups of (a storage of their own, or the installation's
     * default they follow: {@link InstanceParts#expectsBackups}) and the persistent managed databases, how many have a
     * good newest copy, and when the newest copy of either was made and how big it is.
     *
     * AIDEV-NOTE: a database counts by the Databases list's own Last backup verdict ({@link DatabaseParts#backupOf}:
     * a dump newer than the nightly allows), a workload by its newest instance backup having completed, read for every
     * workload in one grouped read. Starfleet read "0, No app has a backup target" while skeleton-mongo's nightly dump
     * was 16 hours old: the tile counted instance backups only.
     */
    static @NonNull DashboardStat backups(@NonNull Panel panel, @NonNull AccessContext access,
                                          AppDirectory.@NonNull Wording words) {
        int total = 0;
        int complete = 0;
        Instant newestAt = null;
        Long newestSize = null;
        List<Integer> backedUp = new ArrayList<>();
        for (Row instance : AppDirectory.listed(panel, HohenheimSlugs.INSTANCES, access)) {
            if (InstanceParts.expectsBackups(instance)) {
                backedUp.add(instance.get(InstanceModel.ID));
            }
        }
        Map<Integer, Row> newestBackups = Models.get(InstanceBackupModel.class).newestOfEach(backedUp);
        for (Integer instanceId : backedUp) {
            total++;
            Row latest = newestBackups.get(instanceId);
            if (latest == null || !InstanceBackupModel.STATUS_COMPLETE.equals(latest.get(InstanceBackupModel.STATUS))) {
                continue;
            }
            complete++;
            Instant at = latest.get(InstanceBackupModel.CREATED_AT);
            if (at != null && (newestAt == null || at.isAfter(newestAt))) {
                newestAt = at;
                newestSize = latest.get(InstanceBackupModel.SIZE_BYTES);
            }
        }
        List<Row> databases = AppDirectory.listed(panel, HohenheimSlugs.DATABASES, access);
        List<Integer> databaseIds = new ArrayList<>(databases.size());
        for (Row database : databases) {
            databaseIds.add(database.get(DatabaseModel.ID));
        }
        // The newest dump of every listed database in one read, never one per database, and its newest attempt of any
        // outcome in one more: a database whose last backup failed is not backed up, however recent an older good dump
        // is (the Last backup cell's FAILED; Feeny 2026-12-05 counted such a database backed up).
        Map<Integer, DatabaseBackups.Stored> newestDumps = DatabaseBackups.newestOf(databaseIds);
        Map<Integer, Row> attempts = DatabaseBackups.latestAttemptOf(databaseIds);
        for (Row database : databases) {
            DatabaseParts.BackupReading reading = DatabaseParts.backupOf(database,
                newestDumps.get(database.get(DatabaseModel.ID)), attempts.get(database.get(DatabaseModel.ID)));
            if (!reading.state().expectsBackups()) {
                continue;
            }
            total++;
            if (reading.state() == DatabaseParts.BackupState.DONE) {
                complete++;
            }
            DatabaseBackups.Stored dump = reading.newest();
            if (dump != null && (newestAt == null || dump.at().isAfter(newestAt))) {
                newestAt = dump.at();
                newestSize = dump.bytes();
            }
        }
        String slug = AppDirectory.offers(panel, HohenheimSlugs.INSTANCE_BACKUPS, access)
            ? HohenheimSlugs.INSTANCE_BACKUPS
            : HohenheimSlugs.DATABASES;
        String label = words.say(HohenheimMicrocopy.DASHBOARD.of("stat_backups"));
        if (total == 0) {
            return tile("backups", label, "0", words.say(HohenheimMicrocopy.DASHBOARD.of("stat_backups_none")),
                "box-archive", panel, slug);
        }
        // "0 of 2" said what is not backed up and never why: with no copy at all the line says none was made yet.
        String detail = newestAt == null ? words.say(HohenheimMicrocopy.DASHBOARD.of("stat_backups_never"))
            : words.say(HohenheimMicrocopy.DASHBOARD.of("stat_backups_newest")
            .withArg("ago", Wording.relative(Reader.of(words.locales(), words.resolver()), newestAt, words.resolver()))
            .withArg("size", newestSize));
        return tile("backups", label,
            words.say(HohenheimMicrocopy.DASHBOARD.of("stat_backups_value").withArg("ok", complete)
                .withArg("total", total)), detail,
            "box-archive", panel, slug);
    }

    private static @NonNull DashboardStat tile(@NonNull String key, @NonNull String label, @NonNull String value,
                                               @Nullable String detail, @NonNull String icon, @NonNull Panel panel,
                                               @NonNull String slug) {
        return new DashboardStat(key, label, value, detail, icon, CmsRoutes.list(panel.slug(), slug).toUrl());
    }
}
