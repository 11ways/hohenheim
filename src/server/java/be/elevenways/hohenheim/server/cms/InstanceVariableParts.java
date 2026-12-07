package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * The read-only variables of one instance, as the child list its Provisioning tab embeds on both panels.
 *
 * AIDEV-NOTE: PLAIN_VALUE is not statically secret, so it is never a field column: the value cell is computed and
 * answers only for a kind {@link VariableKind#of} reads as plain (an unknown kind reads as secret), and SECRET_VALUE
 * is no column at all. Search and sort are on the key alone. No form, inline, write or reveal part: the list is the
 * unchanged read-only view, never an editor.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceVariableParts {

    /** The computed column carrying a plain value, absent for a secret or unknown kind. */
    public static final String VALUE_COLUMN = "value";

    /** Instance-owned values only: an environment's value is never shown as an instance's. */
    public static final RowScope ROWS = RowScope.within(HohenheimIds.id("instance_variable_rows"),
        () -> InstanceVariableModel.INSTANCE_ID.isNotNull());

    /**
     * The Provisioning tab's embedded section over this entry; a linked server's workload's lists the variables that
     * server keeps of it ({@link #HELD}).
     */
    public static final ChildList<Row> PROVISIONING = ChildList.<Row>sections(HohenheimSlugs.Tab.PROVISIONING,
        HohenheimMicrocopy.TEMPLATE_CONTENTS.of("variables"), HohenheimSlugs.INSTANCE_VARIABLES).servingHeld();

    /**
     * The instance-owned variables of every server this one manages ({@link #ROWS}), as each keeps them: a plain one's
     * value its kept value, a secret one's never (StoredDocumentValues.withoutSecrets keeps it home), its key and kind
     * as kept; a held variable opens nothing and offers no action.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("instance_variable"),
            access -> ClusterLists.rows(Models.get(InstanceVariableModel.class), InstanceVariableModel.MODEL_ID)
                .stream().<Row>map(row -> row).filter(row -> row.get(InstanceVariableModel.INSTANCE_ID) != null)
                .toList(),
            "held_band_variables", "list_variable_count")
        .cells((row, column) -> VALUE_COLUMN.equals(column.name()) ? plainValue(row)
            : column.source() == null ? null : row.get(column.source().getName()))
        .build();

    private InstanceVariableParts() {}

    /** The identity, nav placement, parent, reads and list both twins share. */
    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id,
                                                            @Nullable HeldRecords<Row> held) {
        TableSpec<Row> table = tableSpec();
        return PanelResource.builder(Objects.requireNonNull(id, "id cannot be null"), HohenheimSlugs.INSTANCE_VARIABLES,
                SubjectType.record(InstanceVariableModel.REF))
            .label(HohenheimMicrocopy.INSTANCE_VARIABLE.of("plural"))
            .recordLabel(HohenheimMicrocopy.INSTANCE_VARIABLE.of("singular"))
            .icon(Icon.of("sliders"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.INSTANCES, InstanceVariableModel.INSTANCE_ID)
                .tab(HohenheimSlugs.Tab.PROVISIONING))
            .reads(ResourceReads.rows())
            .list(ClusterLists.listing(ResourceList.rows(table).chrome(ListChrome.MINIMAL)
                .search(InstanceVariableModel.KEY)
                .computed(Objects.requireNonNull(table.column(VALUE_COLUMN)),
                    (row, request) -> plainValue(row)), held)
                .build());
    }

    /**
     * The admin panel's entry: every instance-owned value.
     *
     * AIDEV-NOTE: the panel's other entry over the variable model, EnvironmentParts.variables(), reads the
     * environment-owned rows; this one stays the source of the panel's variable pickers, as it was while it was the
     * panel's only resource over the model.
     */
    public static @NonNull PanelResource<Row> admin() {
        return entry(HohenheimIds.id("instance_variable"), HELD).scope(ROWS).pickerSource().build();
    }

    /** The /manage entry: the values of instances the viewer may view. */
    public static @NonNull PanelResource<Row> manage() {
        return ManageTwin.reached(entry(ManageTwin.id("instance_variable"), null), TenantScopes.INSTANCE_VARIABLES,
            ResourceTabs.none()).build();
    }

    static @NonNull TableSpec<Row> tableSpec() {
        return TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(InstanceVariableModel.KEY).sortable().build())
            .column(ColumnSpec.fromField(InstanceVariableModel.KIND).sortable(false).build())
            .column(valueColumn())
            .column(ColumnSpec.fromField(InstanceVariableModel.SYSTEM_OWNED).sortable(false).build())
            .defaultSort(SortSpec.asc(InstanceVariableModel.KEY.getName()))
            .build();
    }

    /**
     * The value column every variable list fills with {@link #plainValue}, an instance's or an environment's; a value it
     * withholds reads "Not shown", never the framework's "None", which would say a secret is empty.
     */
    static @NonNull ColumnSpec valueColumn() {
        return ColumnSpec.virtual(VALUE_COLUMN, HohenheimMicrocopy.INSTANCE_PROVISIONING.of("value"))
            .absent(HohenheimMicrocopy.INSTANCE_PROVISIONING.of("value_withheld"))
            .sortable(false).build();
    }

    /** @return the stored value of a plain variable; null for a secret, a kind nobody recognizes or Hohenheim's own */
    static @Nullable String plainValue(@NonNull Row row) {
        if (VariableKind.of(row.get(InstanceVariableModel.KIND)).isSecret() || SystemVariables.isMarked(row)) {
            return null;
        }
        Object value = row.get(InstanceVariableModel.PLAIN_VALUE);
        return value == null ? null : String.valueOf(value);
    }
}
