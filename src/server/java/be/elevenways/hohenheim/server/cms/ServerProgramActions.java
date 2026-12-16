package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationRuns;
import org.checkerframework.checker.nullness.qual.NonNull;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;

/**
 * Install what is missing: the one operation that installs the programs a server's page says it lacks
 * (ServerProgramInstall holds the mechanism), offered on the server's record while that line says any.
 *
 * AIDEV-NOTE: it takes no input on purpose: what is installed is what the server's own check found missing among the
 * programs ServerPrograms declares, never a name a caller sends. An operator starts it; nothing installs at boot.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ServerProgramActions {

    /** Installs the programs the server lacks through its privileged helper, then reads the server again. */
    static final Operation<Row, Void, Microcopy> INSTALL = StorageAreaActions.onServer("install_missing_programs")
        .icon(Icon.of("download"))
        .verb(HohenheimVerbs.INSTALL)
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("install",
            HohenheimMicrocopy.HOST_PROGRAM.of("install_step"))))
        .register();

    static {
        OperationHandlers.attach(INSTALL)
            .applies(server -> !ServerProgramCheck.installable(server).isEmpty())
            // A server with nothing to install is one that exists: refused in words saying so, never the bare
            // not-applicable answer an MCP call words as "Nothing here is named" (found 2026-12-07).
            .notApplicable(server -> new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "server "
                + server.get(HostModel.ID) + " lacks nothing Hohenheim installs", HohenheimMicrocopy.HOST_PROGRAM
                .of("nothing_to_install").withArg("server", ServerPrograms.nameOf(server))))
            // Refused before a run starts where the server's helper cannot install (its stored check), in the words
            // that name it and the command that brings it level.
            .availability((server, access) -> PrivilegedHelperCheck.installRefusal(server))
            .handle(call -> {
                Row server = call.subject();
                ServerProgramInstall.Done done = ServerProgramInstall.install(server, HostShell.forHost(server),
                    ServerHeartbeats::askNow);
                Microcopy words = ServerProgramInstall.words(done, ServerPrograms.nameOf(server));
                if (!done.complete()) {
                    // AIDEV-NOTE: an established failure, never a bare exception: the command runs outside a
                    // transaction, where Commands takes any other exception for an end nobody knows (the run ended
                    // ABANDONED, found 2026-12-16), though the helper said per program what it did.
                    call.reportStepUndone(words);
                    throw OperationRuns.failed(words);
                }
                call.reportStepDone(words);
                call.reportOutcome(words);
                return words;
            });
    }

    private ServerProgramActions() {
    }

    /** @return its placement on a server's record, a run to follow */
    static @NonNull PanelAction<Row> placed() {
        return PanelAction.<Row, Microcopy>placesRun(INSTALL, ActionPlacement.ROW).inlineInRow(false).build();
    }
}
