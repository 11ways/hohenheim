package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.app.DashboardStat;
import be.elevenways.hohenheim.host.HostStanding;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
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

/**
 * The admin dashboard's count tiles: Apps, Hosts, Certificates and Backups, each with the line saying what
 * its count holds, read through the panel's own lists for the viewer.
 *
 * AIDEV-NOTE: a tile exists only where the list it counts and links to is registered and admits the viewer, so the
 * node's roles decide which tiles exist without a switch of their own. Every line is a fact the counted list already
 * shows (the app verdict, the host verdict, the certificate's state cell, the newest backup or dump); a tile with no
 * fact behind a line draws none, never an invented one. "Succeeded last night" is not said: a backup
 * records when it ran, not which night's schedule it belonged to.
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
        List<DashboardStat> tiles = new ArrayList<>(4);
        if (AppDirectory.offers(panel, HohenheimSlugs.APPS, access)) {
            tiles.add(apps(panel, apps, words, ClusterLists.shows(access)));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.HOSTS, access)) {
            tiles.add(hosts(panel, access, words));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.CERTIFICATES, access)) {
            tiles.add(certificates(panel, access, words));
        }
        if (AppDirectory.offers(panel, HohenheimSlugs.INSTANCE_BACKUPS, access)
                || AppDirectory.offers(panel, HohenheimSlugs.DATABASES, access)) {
            tiles.add(backups(panel, access, words));
        }
        return tiles;
    }

    /**
     * Every app, and how many of them are live and how many have a problem, by the verdict their pages lead with.
     *
     * @param linked whether the Apps list also shows the linked servers' apps: the tile then says its count is this
     *               server's, the list's own share of the count line it links to
     */
    private static @NonNull DashboardStat apps(@NonNull Panel panel, @NonNull List<AppDirectory.App> apps,
                                               AppDirectory.@NonNull Wording words, boolean linked) {
        int live = 0;
        for (AppDirectory.App app : apps) {
            if (app.count() == AppDirectory.Count.LIVE) {
                live++;
            }
        }
        int problems = AppDirectory.withProblem(apps);
        List<Microcopy> parts = new ArrayList<>(2);
        if (live > 0) {
            parts.add(HohenheimMicrocopy.DASHBOARD.of("stat_apps_live").withArg("count", live));
        }
        if (problems > 0) {
            parts.add(HohenheimMicrocopy.DASHBOARD.of("stat_apps_problem").withArg("count", problems));
        }
        Microcopy label = linked
            ? HohenheimMicrocopy.DASHBOARD.of("apps_on_server").withArg("server", LinkedServers.ownName())
            : HohenheimMicrocopy.DASHBOARD.of("apps");
        return tile("apps", words.say(label), String.valueOf(apps.size()),
            words.join(parts), "cubes",
            panel, HohenheimSlugs.APPS);
    }

    /** Every host, tallied by its verdict's standing (the Hosts list's state cell), the verdicts read for all at once. */
    private static @NonNull DashboardStat hosts(@NonNull Panel panel, @NonNull AccessContext access,
                                                AppDirectory.@NonNull Wording words) {
        List<Row> servers = AppDirectory.listed(panel, HohenheimSlugs.HOSTS, access);
        Map<HostStanding, Integer> tally = new EnumMap<>(HostStanding.class);
        for (HostVerdict verdict : HostVerdict.ofAll(servers).values()) {
            tally.merge(verdict.standing(), 1, Integer::sum);
        }
        List<Microcopy> parts = new ArrayList<>(tally.size());
        tally.forEach((standing, count) -> parts.add(standing.tally(count)));
        return tile("hosts", words.say(HohenheimMicrocopy.SERVER.of("plural")),
            String.valueOf(servers.size()), words.join(parts), "server", panel, HohenheimSlugs.HOSTS);
    }

    /**
     * Every certificate, and how many need a look by the list's own state cell; while none does, how long until the
     * next one expires.
     */
    private static @NonNull DashboardStat certificates(@NonNull Panel panel, @NonNull AccessContext access,
                                                       AppDirectory.@NonNull Wording words) {
        List<Row> certificates = AppDirectory.listed(panel, HohenheimSlugs.CERTIFICATES, access);
        int attention = 0;
        Instant next = null;
        for (Row certificate : certificates) {
            if (!CertificateParts.stateCell(certificate).is(CertificateState.WORKS)) {
                attention++;
                continue;
            }
            Instant expires = certificate.get(CertificateModel.EXPIRES_ON);
            if (expires != null && (next == null || expires.isBefore(next))) {
                next = expires;
            }
        }
        Microcopy detail = attention > 0 ? HohenheimMicrocopy.DASHBOARD.of("stat_certs_attention")
            .withArg("count", attention)
            : next != null ? HohenheimMicrocopy.DASHBOARD.of("stat_certs_next")
                .withArg("expiry", CertificateExpiry.inSentence(next))
            : null;
        return tile("certificates", words.say(HohenheimMicrocopy.CERTIFICATE.of("plural")),
            String.valueOf(certificates.size()), detail == null ? null : words.say(detail), "lock", panel,
            HohenheimSlugs.CERTIFICATES);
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
        // The newest dump of every listed database in one read, never one per database.
        Map<Integer, DatabaseBackups.Stored> newestDumps = DatabaseBackups.newestOf(databaseIds);
        for (Row database : databases) {
            DatabaseParts.BackupReading reading = DatabaseParts.backupOf(database,
                newestDumps.get(database.get(DatabaseModel.ID)));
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
