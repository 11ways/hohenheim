package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Deletes the closed outages that ended more than a year ago, once a day: site_outages is the history of outages and
 * keeps a year of it.
 *
 * AIDEV-NOTE: a bare schedule list on purpose: outages are told wherever the outage watch and the checks from outside
 * run, whatever the roles, and an open row (ended_at null) is never touched.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class CleanOldOutages extends ScheduledTask {

    /** How long a closed outage is kept: a year and a day, so the same day last year is still there. */
    static final int RETENTION_DAYS = 366;

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("clean_old_outages");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull CleanOldOutages newTask() {
        return new CleanOldOutages();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return List.of(ScheduleDeclaration.fallback("50 4 * * *"));
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        RetentionSweep.clean("CleanOldOutages", Models.get(SiteOutageModel.class), SiteOutageModel.ENDED_AT,
            RETENTION_DAYS);
    }
}
