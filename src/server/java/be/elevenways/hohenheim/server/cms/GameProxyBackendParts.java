package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.game.GameProxyBackends;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.server.panel.PanelTreeOrderActions;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.TreeOrderOperations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Set;

/**
 * A proxy app's backends: the Backends tab of a proxy, its list in the proxy's order with Move up and Move down, the
 * add and edit form, and the one keyed write the {@code proxy_backend_set} tool runs (a backend named by its proxy and
 * its name).
 *
 * AIDEV-NOTE: an operator surface, as game addresses are: the admin panel alone declares it, so a /manage caller is
 * refused by PanelRecordWrites. Every rule of a backend is the model's (GameProxyBackends), so the form, the keyed
 * write, a move and the address funnel answer to one set. The order is core's tree order (TreeOrderOperations over
 * the model's TreeBehaviour), never a private move; the position setting is the same tree index, clamped by it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GameProxyBackendParts {

    /** The subject of a backend's own operations: one backend. */
    public static final SubjectType<Row> BACKEND = SubjectType.record(GameProxyBackendModel.REF);

    /** A backend one place up or down in its proxy's order; offered dead at either end. */
    public static final TreeOrderOperations ORDER = TreeOrderOperations.declare(HohenheimIds.id("game_proxy_backend"),
        GameProxyBackendModel.REF, HohenheimSources.OPERATOR, null);

    /**
     * A removal's switch taking the operator's forced hosts that name nothing but the leaving backend out of the
     * proxy's file with it; without it such a removal is refused, naming them.
     */
    public static final BooleanField WITH_FORCED_HOSTS = BooleanField.builder("with_forced_hosts").defaultValue(false)
        .help(HohenheimMicrocopy.HELP.of("proxy_backend_with_forced_hosts")).build();

    /**
     * A proxy's backend, named by its proxy and its name: one call adds it (with its app), changes its port, try
     * switch or place, renames it, or removes it, through the Backends tab's own form.
     */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("proxy_backend",
            GameProxyBackendModel.MODEL_ID, BACKEND, GameProxyBackendModel.ID, HohenheimSlugs.GAME_PROXY_BACKENDS)
        .keyedUnder(InstanceOperations.INSTANCE, GameProxyBackendModel.PROXY_INSTANCE_ID,
            List.of(GameProxyBackendModel.NAME))
        .renamedBy("new_name", GameProxyBackendModel.NAME, HohenheimMicrocopy.HELP.of("proxy_backend_new_name"))
        .link("backend_app", HohenheimMicrocopy.HELP.of("proxy_backend_app"),
            GameProxyBackendModel.BACKEND_INSTANCE_ID, InstanceModel.MODEL_ID, true)
        .settings(List.of(GameProxyBackendModel.PORT, GameProxyBackendModel.TRIED, GameProxyBackendModel.POSITION))
        .changing((sent, write) -> {
            GameProxyBackends.changing(sent.contains(GameProxyBackendModel.POSITION.getInputName()), write);
            return Set.of();
        })
        .removable(HohenheimMicrocopy.HELP.of("proxy_backend_remove"), List.of(WITH_FORCED_HOSTS),
            (input, delete) -> GameProxyBackends.removing(Boolean.TRUE.equals(input.get(WITH_FORCED_HOSTS.getName())),
                delete))
        .build();

    private GameProxyBackendParts() {
    }

    /** @return the operator's backends, with the history tab */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick proxy = RelationPick.of(GameProxyBackendModel.PROXY_INSTANCE_ID, InstanceModel.MODEL_ID).build();
        RelationPick backend = RelationPick.of(GameProxyBackendModel.BACKEND_INSTANCE_ID, InstanceModel.MODEL_ID)
            .build();
        FormSpec form = FormSpec.builder()
            .add(proxy)
            .add(GameProxyBackendModel.NAME)
            .add(backend)
            .add(GameProxyBackendModel.PORT)
            .add(GameProxyBackendModel.TRIED)
            .add(GameProxyBackendModel.POSITION)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(GameProxyBackendModel.NAME).copyable().build())
            .column(ColumnSpec.fromField(GameProxyBackendModel.BACKEND_INSTANCE_ID).relation(backend).build())
            .column(ColumnSpec.fromField(GameProxyBackendModel.PORT).build())
            .column(ColumnSpec.fromField(GameProxyBackendModel.TRIED).build())
            .column(ColumnSpec.fromField(GameProxyBackendModel.PROXY_INSTANCE_ID).relation(proxy).build())
            // The order a proxy tries its backends in: offered in the picker, read by the default sort.
            .column(ColumnSpec.fromField(GameProxyBackendModel.POSITION).hidden().build())
            .defaultSort(SortSpec.asc(GameProxyBackendModel.POSITION.getName()))
            .build();
        return PanelResource.builder(HohenheimIds.id("game_proxy_backend"), HohenheimSlugs.GAME_PROXY_BACKENDS,
                BACKEND)
            .label(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("plural"))
            .recordLabel(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("singular"))
            .description(CmsSupport.navHint(HohenheimMicrocopy.GAME_PROXY_BACKEND))
            .icon(Icon.of("server"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(23)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.INSTANCES, GameProxyBackendModel.PROXY_INSTANCE_ID)
                .tab(HohenheimSlugs.Tab.PROXY_BACKENDS).fixed())
            .reads(ResourceReads.rows())
            // A backend is added on its proxy's Backends tab, the proxy fixed there: no chooser elsewhere creates one,
            // and a compact create could fill neither its proxy nor the app it forwards to.
            .form(ResourceForm.<Row>of(form).withoutQuickCreate().build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(GameProxyBackendModel.NAME)
                .emptyDescription(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("empty")).build())
            .writes(ResourceMutations.rows().create().update().delete().build())
            .actions(PanelTreeOrderActions.of(ORDER))
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }

    /**
     * The Backends tab of a proxy app: its backends in its order. An app is a proxy when its game package declares the
     * config file it takes backends in; any other app has no tab.
     */
    public static @NonNull ChildList<Row> tab() {
        return ChildList.<Row>of(admin())
            .icon(Icon.of("server"))
            .secondary()
            .lead(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("lead"))
            .visibleWhen((instance, access) -> GameDomains.isProxy(instance.get(InstanceModel.ID)))
            .hide(HohenheimSlugs.GAME_PROXY_BACKENDS, GameProxyBackendModel.PROXY_INSTANCE_ID.getName());
    }
}
