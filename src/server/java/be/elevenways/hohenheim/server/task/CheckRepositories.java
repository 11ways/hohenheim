package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.hohenheim.server.backup.borg.BorgUpstream;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The daily care of the Borg repositories (design BG0 module 6): each saved one checked (its structure every day,
 * every backup read back once a month: BorgChecks), Borg's caches on each server kept under their limit and removed
 * for a repository no storage names, and the pinned Borg asked of its source (BorgUpstream).
 *
 * AIDEV-NOTE: at 05:00, after the nightly backups of 02:30 and 03:00 had their turn; a check gives way to any backup
 * that comes to wait for its repository, so a long read-back never holds one (BorgChecks).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public class CheckRepositories extends ScheduledTask {

    /** The task's id, by which its schedules and runs are stored. */
    public static final Identifier ID = HohenheimIds.id("check_repositories");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull CheckRepositories newTask() {
        return new CheckRepositories();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Role-free as BackupControlPlane: a storage is the installation's, whatever its roles.
        return List.of(ScheduleDeclaration.fallback("0 5 * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        List<Row> storages = BorgChecks.saved();
        for (Row storage : storages) {
            if (ctx.stopAtCheckpoint()) {
                return;
            }
            try {
                BorgChecks.checkDue(storage, Now.instant());
            } catch (RuntimeException unchecked) {
                Blast.log("TASK: CheckRepositories could not check storage", storage.get(BackupTargetModel.ID), "-",
                    unchecked.getMessage());
            }
        }
        BorgChecks.sweepCaches(storages);
        BorgUpstream.read();
    }
}
