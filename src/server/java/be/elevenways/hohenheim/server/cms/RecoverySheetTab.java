package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.recovery.RecoverySheet;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A server's recovery sheet ({@link RecoverySheet}) on the page of its own machine, to an administrator who may see that
 * server: this server's own with its storage's keys behind a press, a linked server's from what is remembered of it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class RecoverySheetTab implements RecordTab.Rendered<Row> {

    /** A person says that they keep this server's sheet outside it, which ends the dashboard's reminder. */
    public static final Operation<Row, Void, Integer> KEPT = Operation.declare(HohenheimIds.id("keep_recovery_sheet"))
        .happened(OperationSentences.of("keep_recovery_sheet"))
        .label(words("keep"))
        .description(words("keep_hint"))
        .icon(Icon.of("check"))
        .one(SubjectType.record(HostModel.REF))
        .verb(HohenheimVerbs.KEEP_SHEET)
        .gate(HohenheimSources.OPERATOR)
        .result(Integer.class)
        .command(CmsCommands.TRANSACTIONAL)
        .notForAssistants("only a person can say where they keep a sheet of paper")
        .register();

    private static final PanelAction<Row> KEEP = PanelAction.<Row, Integer>places(KEPT, ActionPlacement.ROW,
            (request, done) -> CmsActionResult.refreshWithToast(words("keep_done")))
        .style(ActionStyle.PRIMARY)
        .build();

    static {
        OperationHandlers.attach(KEPT)
            // A remembered server's own machine is its own, not this one's.
            .applies(server -> !(server instanceof HeldRow) && ownMachine(server) && RecoverySheet.owed())
            .handle(call -> {
                Row storage = Objects.requireNonNull(RecoverySheet.ownStorage(), "a sheet owed has its storage");
                RecoverySheet.kept(storage, Objects.requireNonNull(call.access(), "a person says it"));
                return storage.get(BackupTargetModel.ID);
            });
    }

    private static boolean ownMachine(@NonNull Row server) {
        return ServerMachines.LOCAL.equals(ServerMachines.keyOf(server));
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.RECOVERY_SHEET.of(key);
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("server_recovery_sheet"); }
    @Override public @NonNull Microcopy label() { return words("tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.RECOVERY_SHEET; }
    @Override public @NonNull Icon icon() { return Icon.of("file-lines"); }
    @Override public boolean servesHeld() { return true; }
    @Override public @NonNull List<PanelAction<Row>> actions() { return List.of(KEEP); }

    /** One sheet per Hohenheim: on its own machine's page, never on that of another machine it drives. */
    @Override
    public boolean visibleFor(@NonNull Row server, @NonNull AccessContext access) {
        return ownMachine(server) && HohenheimAccess.isAdmin(access);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        String page = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, SystemTab.keyOf(server),
            this.slug()).toUrl();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.RECOVERY_SHEET,
            SystemTab.nameOf(server)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("sheet", RecoverySheet.view(server, SystemTab.nameOf(server), request.access()));
        vars.put("keep", CmsSupport.tabAction(request, KEEP, HohenheimSlugs.HOSTS, server, this.slug(), page));
        return new RenderTemplateResult(HohenheimTemplateIds.RECOVERY_SHEET, vars);
    }
}
