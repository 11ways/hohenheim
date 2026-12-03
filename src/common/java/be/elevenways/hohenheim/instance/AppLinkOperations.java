package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * An app's links to other apps: one app may reach another app of its server on named ports of it, declared and removed
 * by tool (app_link).
 *
 * AIDEV-NOTE: the subject is the app that reaches; the app it reaches is a pick of a record, so a tool names it by its
 * code and the pipeline reads the code as the record's id. The gate asks config on the subject alone; the other app,
 * the project rule and every refusal before a change are AppLinks', which the handler runs, so a caller who may not
 * link is refused in words and nothing changes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppLinkOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject(InstanceOperations.KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The app reached, by its code. */
    public static final IntegerField TARGET = IntegerField.builder("reaches").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("app_link_target"))
        .help(HohenheimMicrocopy.HELP.of("app_link_reaches_help")).build();

    /** The reached app's ports, each {@code 53/tcp} or {@code 53/udp} (tcp when no protocol is given). */
    public static final StringField PORTS = StringField.builder("ports")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("app_link_ports"))
        .help(HohenheimMicrocopy.HELP.of("app_link_ports_help")).build();

    private static final FormSpec LINK_INPUT = FormSpec.builder()
        .add(RelationPick.of(TARGET, InstanceModel.MODEL_ID).build())
        .add(PORTS)
        .build();

    private static final FormSpec UNLINK_INPUT = FormSpec.builder()
        .add(RelationPick.of(TARGET, InstanceModel.MODEL_ID).build())
        .build();

    /**
     * What a link asks: the app it reaches and its ports, one component per form entry.
     *
     * @param reaches the reached app's id
     * @param ports   the ports as given, null when none was
     */
    public record LinkInput(@Nullable Integer reaches, @Nullable String ports) {
    }

    /**
     * What a removal asks: the app the link reaches.
     *
     * @param reaches the reached app's id
     */
    public record UnlinkInput(@Nullable Integer reaches) {
    }

    /**
     * What a link answers: the name the app is reached by, its ports, and in effect now or waiting for a deploy.
     *
     * @param waitsFor the codes of the sides not deployed yet, empty when it is in effect
     */
    @HawkeyeClass
    public record Linked(@NonNull String name, @NonNull String ports, boolean inEffect,
                         @NonNull List<String> waitsFor) {

        /** @return the name and ports, as a run records an outcome */
        @Override
        public @NonNull String toString() {
            return this.name + " " + this.ports;
        }
    }

    /** Declares that the subject app may reach another app of its server on named ports of it. */
    public static final Operation<Row, LinkInput, Linked> LINK =
        Operation.declare(HohenheimIds.id("link_app"))
            .happened(OperationSentences.of("link_app"))
            .label(HohenheimMicrocopy.INSTANCE.of("app_link"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("link_app_description"))
            .icon(Icon.of("link"))
            .one(InstanceOperations.INSTANCE)
            .verb(OperationVerb.LINK)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(LINK_INPUT, LinkInput.class,
                values -> new LinkInput(values.get(TARGET), values.get(PORTS))))
            .result(Linked.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Removes the subject app's link to another app; the reach closes at once. */
    public static final Operation<Row, UnlinkInput, Integer> UNLINK =
        Operation.declare(HohenheimIds.id("unlink_app"))
            .happened(OperationSentences.of("unlink_app"))
            .label(HohenheimMicrocopy.INSTANCE.of("app_unlink"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("unlink_app_description"))
            .icon(Icon.of("link-slash"))
            .one(InstanceOperations.INSTANCE)
            .verb(OperationVerb.UNLINK)
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(UNLINK_INPUT, UnlinkInput.class,
                values -> new UnlinkInput(values.get(TARGET))))
            .result(Integer.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    private AppLinkOperations() {
    }
}
