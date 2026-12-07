package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.operation.OperationHandlers;

/**
 * The operator's sandbox operations: a sandbox is read through the record tools and destroyed here, as it has no panel
 * page.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxParts {

    private static final SubjectType<Row> SUBJECT = SubjectType.record(SandboxModel.REF);

    /** Destroys an app's sandbox now: its container and working folder on its server, then its row. */
    public static final Operation<Row, Void, Integer> DESTROY = Operation.declare(HohenheimIds.id("destroy_sandbox"))
        .happened(OperationSentences.of("destroy_sandbox"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("destroy_sandbox"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("destroy_sandbox_description"))
        .one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .result(Integer.class)
        .facts(OperationFact.DESTRUCTIVE, OperationFact.REACHES_OUTSIDE)
        // Its container is removed on its server, outside any transaction; the receipt answers a repeated call.
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .register();

    static {
        OperationHandlers.attach(DESTROY).handle(call -> {
            // One its server keeps stays being removed for the sweep, and counts as not destroyed.
            return Sandboxes.destroy(call.subject()) ? 1 : 0;
        });
    }

    private SandboxParts() {
    }
}
