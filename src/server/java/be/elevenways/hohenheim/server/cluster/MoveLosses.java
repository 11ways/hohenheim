package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.BuildHookModel;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What an app holds that a move between servers does not take along, refused in words before anything of the move
 * starts, each naming the thing and what to do: its environment grouping, its schedules, build hooks and live
 * previews, the devices of its server it holds, its sites' redirects and protected paths, and its being made by
 * another record here.
 * AIDEV-NOTE: what a move does take along is carried (its folders, settings, variables, files, sites, addresses,
 * certificates, databases and Git connections); what depends on the server it goes to (a backup target by name) is
 * judged there, at the ticket, also before anything stops (AppMoveReceiver.receive); a template link, which binds
 * to the catalog of one server, is dropped by design and said in the run's outcome. Nothing is lost in silence.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MoveLosses {

    private MoveLosses() {
    }

    /**
     * @throws Violations in the words of the first thing the app holds that the move would lose, before anything of
     *                    it stops
     */
    static void refuseBeforeStop(@NonNull Row app) {
        Microcopy lost = firstLoss(app);
        if (lost != null) {
            throw Violations.ofForm(lost);
        }
    }

    /** @return the words of the first thing the app holds that a move does not take along, null for none */
    static @Nullable Microcopy firstLoss(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        Integer environmentId = app.get(InstanceModel.ENVIRONMENT_ID);
        if (environmentId != null) {
            Row environment = Models.get(EnvironmentModel.class).findById(environmentId);
            return words("move_server_keeps_environment", name).withArg("environment", environment == null
                ? String.valueOf(environmentId) : String.valueOf((Object) environment.get(EnvironmentModel.NAME)));
        }
        if (app.get(InstanceModel.GENERATED_FOR_ID) != null) {
            return words("move_server_generated_for", name).withArg("owner",
                String.valueOf((Object) app.get(InstanceModel.GENERATED_BY)));
        }
        long schedules = Models.get(RecordScheduleModel.class).findForRecord(InstanceModel.MODEL_ID, appId).size();
        if (schedules > 0) {
            return words("move_server_keeps_schedules", name).withArg("count", schedules);
        }
        long hooks = Models.get(BuildHookModel.class).find().noCache().where(BuildHookModel.INSTANCE_ID.eq(appId))
            .count();
        if (hooks > 0) {
            return words("move_server_keeps_build_hooks", name).withArg("count", hooks);
        }
        long previews = Models.get(PreviewDeploymentModel.class).find().noCache()
            .where(PreviewDeploymentModel.APPLICATION_ID.eq(appId))
            .and(PreviewDeploymentModel.STATUS.in(List.of(PreviewDeploymentModel.STATUS_DEPLOYING,
                PreviewDeploymentModel.STATUS_RUNNING))).count();
        if (previews > 0) {
            return words("move_server_keeps_previews", name).withArg("count", previews);
        }
        // A certificate handed to it is one of this server's: taken back first, one of the other's is handed there.
        long handed = Models.get(CertificateHandOverModel.class).find().noCache()
            .where(CertificateHandOverModel.INSTANCE_ID.eq(appId)).count();
        if (handed > 0) {
            return words("move_server_keeps_certificate_hand_overs", name).withArg("count", handed);
        }
        // A device of its server stays with its server: taken back first, the app is given the other's there.
        Microcopy devices = InstanceDevices.heldDevicesLoss(app);
        if (devices != null) {
            return devices;
        }
        // A shared folder lives on this server: the app's use of it is taken away first, a folder there given after.
        List<String> shared = SharedFolders.usedBy(appId);
        if (!shared.isEmpty()) {
            return words("move_server_keeps_shared_folders", name).withArg("count", shared.size())
                .withArg("folders", String.join(", ", shared));
        }
        List<Integer> sites = new ArrayList<>();
        for (Row site : Models.get(SiteModel.class).find().noCache().where(SiteModel.INSTANCE_ID.eq(appId)).all()) {
            sites.add(site.get(SiteModel.ID));
        }
        if (sites.isEmpty()) {
            return null;
        }
        long redirects = Models.get(SiteRedirectModel.class).find().noCache()
            .where(SiteRedirectModel.SITE_ID.in(sites)).count();
        if (redirects > 0) {
            return words("move_server_keeps_redirects", name).withArg("count", redirects);
        }
        long paths = Models.get(ProtectedPathModel.class).find().noCache()
            .where(ProtectedPathModel.SITE_ID.in(sites)).count();
        if (paths > 0) {
            return words("move_server_keeps_protected_paths", name).withArg("count", paths);
        }
        return null;
    }

    /**
     * The other server's side, at the ticket: every backup target the app and the databases it takes along back up
     * to, by name, must be one this server holds, or the move is refused before anything stops.
     *
     * @param appTarget the name of the app's backup target, null for none
     * @param databases the databases' plan, each with its {@code backup_target} name
     * @throws Violations naming the first target this server does not hold and what to do
     */
    static void requireBackupTargets(@NonNull String name, @Nullable Object appTarget,
                                     @NonNull List<Map<String, Object>> databases) {
        requireTarget(name, appTarget);
        for (Map<String, Object> database : databases) {
            requireTarget(String.valueOf(database.get("name")), database.get("backup_target"));
        }
    }

    private static void requireTarget(@NonNull String what, @Nullable Object target) {
        if (target != null && BackupTargetModel.idNamed(target) == null) {
            throw Violations.ofForm(words("move_server_backup_target_missing", what)
                .withArg("target", String.valueOf(target)).withArg("server", LinkedServers.ownName()));
        }
    }

    /** @return the name of the template the app is linked to, null for none or one gone */
    static @Nullable String templateOf(@NonNull Row app) {
        Integer templateId = app.get(InstanceModel.TEMPLATE_ID);
        Row template = templateId == null ? null : Models.get(InstanceTemplateModel.class).findById(templateId);
        return template == null ? null : template.get(InstanceTemplateModel.NAME);
    }

    private static @NonNull Microcopy words(@NonNull String key, @NonNull String name) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of(key).withArg("name", name);
    }
}
