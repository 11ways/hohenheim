package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * How a workload is asked to stop: its stop command on the console, then the daemon's stop (the image's stop signal,
 * a kill once the grace ran out).
 *
 * AIDEV-NOTE: THE read of both facts, for every stop, restart, console and page: the app's own settings
 * ({@link InstanceKindFields#STOP_COMMAND}, {@link InstanceKindFields#STOP_GRACE}) win, then its template's columns,
 * then the default grace. An app made from no template used to get neither, so it was killed after ten seconds and
 * its console "stop" restarted as a crash.
 *
 * @param command      the console line that stops it, null for none (the stop signal alone)
 * @param graceSeconds how long it may take to exit, within {@link #MOST_GRACE_SECONDS}
 * @param templates    whether the command is its template's, the app setting none of its own
 * @param graceSet     whether the app or its template sets the grace; false where the default applies, which is no
 *                     fact of this app and so is never said as one
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record WorkloadStop(@Nullable String command, int graceSeconds, boolean templates, boolean graceSet) {

    /** The longest grace a stop waits; a stop asked of the daemon must still answer within its request's time. */
    public static final int MOST_GRACE_SECONDS = 300;

    /** The least a database engine is given to stop before its files are copied: a store killed mid-write is torn. */
    public static final int ENGINE_CARRY_GRACE_SECONDS = 60;

    /**
     * How long a workload is given to stop before what its container holds is copied (a remake's carry): its own
     * grace, at least {@link #ENGINE_CARRY_GRACE_SECONDS} for a database server's or a database's engine.
     *
     * @param instanceId the app the workload runs, null for one no app row names (the default grace)
     */
    public static int carryGraceSeconds(@Nullable Integer instanceId) {
        Row instance = instanceId == null ? null : Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null) {
            return InstanceKindFields.STOP_GRACE_SECONDS;
        }
        int grace = of(instance).graceSeconds();
        Identifier owner = OwnedInstances.knownAs(instance).model();
        boolean engine = DatabaseEngineModel.MODEL_ID.equals(owner) || DatabaseModel.MODEL_ID.equals(owner);
        return engine ? Math.max(grace, ENGINE_CARRY_GRACE_SECONDS) : grace;
    }

    /** @return how this workload stops */
    public static @NonNull WorkloadStop of(@NonNull Row instance) {
        Object templateId = instance.get(InstanceModel.TEMPLATE_ID);
        return of(instance, templateId instanceof Integer id ? Models.get(InstanceTemplateModel.class).findById(id)
            : null);
    }

    /** @return how this workload stops, its template already read (null for an app made from none) */
    public static @NonNull WorkloadStop of(@NonNull Row instance, @Nullable Row template) {
        Map<String, Object> settings = InstanceModel.settingsOf(instance);
        String command = settings.get(InstanceKindFields.STOP_COMMAND) instanceof String own
            ? Texts.trimmedOrNull(own) : null;
        boolean templates = false;
        if (command == null && template != null) {
            command = Texts.trimmedOrNull(template.get(InstanceTemplateModel.STOP_COMMAND));
            templates = command != null;
        }
        Integer grace = settings.get(InstanceKindFields.STOP_GRACE) instanceof Number own ? own.intValue() : null;
        if (grace == null && template != null) {
            grace = template.get(InstanceTemplateModel.STOP_GRACE_SECONDS);
        }
        int seconds = grace == null ? InstanceKindFields.STOP_GRACE_SECONDS : grace;
        return new WorkloadStop(command, Math.max(1, Math.min(seconds, MOST_GRACE_SECONDS)), templates, grace != null);
    }
}
