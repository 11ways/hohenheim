package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerRestart;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Restart a server: the one operation that restarts a machine (ServerRestart holds the mechanism), asked on the
 * server's record with the apps that stop and the order they come back in, and by the power tool with the server's
 * code. Operators only; nothing restarts a server by itself or as part of another action. A linked server's is ordered
 * over the link and run by that Hohenheim itself, once per press: its answer leaves before the machine goes, and one
 * that does not arrive is said as not known, never pressed again by itself.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ServerRestartActions {

    /** Restarts the server through its privileged helper; answers what it started. */
    static final Operation<Row, Void, Microcopy> RESTART = StorageAreaActions.onServer("restart_server")
        .icon(Icon.of("power-off"))
        .verb(HohenheimVerbs.RESTART)
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(RESTART)
            .applies(server -> server.get(HostModel.QUARANTINED_AT) == null)
            // Refused before anything runs where the server's helper is missing or older than the restart needs.
            .availability((server, access) -> PrivilegedHelperCheck.verbRefusal(server,
                PrivilegedHelper.Verb.SERVER_RESTART))
            .handle(call -> ServerRestart.restart(call.subject()));
    }

    private ServerRestartActions() {
    }

    /** @return its placement on a server's record: the dialog names the server, the apps and their order */
    static @NonNull PanelAction<Row> placed() {
        ConfirmationSpec asked = ConfirmationSpec.verb(HohenheimMicrocopy.HOHENHEIM.of("restart_server"),
            HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_question_any"), ActionStyle.DESTRUCTIVE);
        return PanelAction.<Row, Microcopy>places(RESTART, ActionPlacement.ROW,
                (request, told) -> CmsActionResult.refreshWithToast(told))
            .dynamicLabel(ServerRestartActions::named)
            .style(ActionStyle.DESTRUCTIVE)
            .inlineInRow(false)
            .confirmation(asked)
            // The apps of a server another Hohenheim keeps are not looked up here: its id names another server's.
            // Its services come with its record.
            .dynamicConfirmation(server -> ConfirmationSpec.of(named(server), named(server),
                server instanceof HeldRow ? MachineServices.added(HohenheimMicrocopy.SERVER_OVERVIEW.of(
                    "restart_question_any"), SystemTab.nameOf(server), server instanceof KeptRow kept
                        && !kept.readable() ? null : MachineServices.of(server))
                    : ServerRestart.question(server), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** @return "Restart Lambik": the button, the dialog's title and its confirm button */
    static @NonNull Microcopy named(@NonNull Row server) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_named").withArg("server", SystemTab.nameOf(server));
    }
}
