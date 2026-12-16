package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.dns.DynamicDnsWay;
import be.elevenways.hohenheim.model.DynamicDnsNameModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.dns.DynamicDnsClient;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The names a server keeps pointing at its own changing address: the generated list and record pages (opened from the
 * Servers list's related pages and from an attention item), the server's read, and the writes the
 * {@code server_dyndns_set} tool runs.
 *
 * AIDEV-NOTE: an operator surface, the generated floor until a board draws it on the server's page: every rule is the
 * model's write hook (DynamicDnsClient), so the form, the tool and a direct save answer to one set; the reports are
 * the client's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DynamicDnsNameParts {

    /** The subject of a name's own operations. */
    public static final SubjectType<Row> NAME = SubjectType.record(DynamicDnsNameModel.REF);

    /** The server a name is set under. */
    private static final SubjectType<Row> SERVER = SubjectType.record(HostModel.REF);

    /** The list's column saying where the name stands: confirmed, not confirmed since when, stopped, not yet. */
    private static final String STATE_COLUMN = "state";

    /** A name a server keeps current, named by its server and the name with its record type: set or removed. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("dynamic_dns_name",
            DynamicDnsNameModel.MODEL_ID, NAME, DynamicDnsNameModel.ID, HohenheimSlugs.DYNAMIC_DNS_NAMES)
        .keyedUnder(SERVER, DynamicDnsNameModel.SERVER_ID, List.of(DynamicDnsNameModel.HOSTNAME,
            DynamicDnsNameModel.RECORD_TYPE))
        .byWord(DynamicDnsNameModel.WAY)
        .settings(List.of(DynamicDnsNameModel.UPDATE_URL, DynamicDnsNameModel.USERNAME, DynamicDnsNameModel.TOKEN))
        .removable(HohenheimMicrocopy.HELP.of("ddns_remove"))
        .build();

    private DynamicDnsNameParts() {
    }

    /** @return the names servers keep current, each under its server, its state read from its last report */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick server = RelationPick.of(DynamicDnsNameModel.SERVER_ID, HostModel.MODEL_ID).build();
        FormSpec.Builder spec = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.SERVER.of("ddns_create_title"))
            .add(server)
            .add(DynamicDnsNameModel.HOSTNAME)
            .add(DynamicDnsNameModel.RECORD_TYPE)
            .add(DynamicDnsNameModel.WAY)
            .add(DynamicDnsNameModel.UPDATE_URL)
            .add(DynamicDnsNameModel.USERNAME)
            .add(DynamicDnsNameModel.TOKEN)
            .add(DynamicDnsNameModel.LAST_ANSWER)
            .add(DynamicDnsNameModel.ANSWERED_AT)
            .add(DynamicDnsNameModel.ADDRESS)
            .add(DynamicDnsNameModel.CONFIRMED_AT)
            .add(DynamicDnsNameModel.UNCONFIRMED_SINCE)
            .add(DynamicDnsNameModel.FAILURE)
            .add(DynamicDnsNameModel.NEXT_AT);
        // A way's own fields show only while a way using them is chosen; one every way uses always shows.
        Map<Field<?, ?>, List<String>> usedBy = new LinkedHashMap<>();
        int ways = 0;
        for (DynamicDnsWay way : DynamicDnsWay.REGISTRY) {
            ways++;
            for (Field<?, ?> field : way.settings()) {
                usedBy.computeIfAbsent(field, key -> new ArrayList<>()).add(way.token());
            }
        }
        for (Map.Entry<Field<?, ?>, List<String>> use : usedBy.entrySet()) {
            if (use.getValue().size() < ways) {
                spec.showWhen(use.getKey().getName(), DynamicDnsNameModel.WAY.getName(),
                    use.getValue().toArray(String[]::new));
            }
        }
        FormSpec form = spec.build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(DynamicDnsNameModel.HOSTNAME).copyable().build())
            .column(ColumnSpec.fromField(DynamicDnsNameModel.RECORD_TYPE).build())
            .column(ColumnSpec.fromField(DynamicDnsNameModel.WAY).build())
            .column(ColumnSpec.virtual(STATE_COLUMN, HohenheimMicrocopy.SERVER.of("ddns_state_column")).build())
            .column(ColumnSpec.fromField(DynamicDnsNameModel.ADDRESS).copyable().build())
            .column(ColumnSpec.fromField(DynamicDnsNameModel.LAST_ANSWER).build())
            .column(ColumnSpec.fromField(DynamicDnsNameModel.ANSWERED_AT).build())
            .column(ColumnSpec.fromField(DynamicDnsNameModel.SERVER_ID).relation(server).hidden().build())
            .build();
        return PanelResource.builder(HohenheimIds.id("dynamic_dns_name"), HohenheimSlugs.DYNAMIC_DNS_NAMES, NAME)
            .label(HohenheimMicrocopy.SERVER.of("ddns_plural"))
            .recordLabel(HohenheimMicrocopy.SERVER.of("ddns_singular"))
            .description(HohenheimMicrocopy.SERVER.of("ddns_nav_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(NavGroup.DEFAULT)
            .navOrder(41)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.HOSTS, DynamicDnsNameModel.SERVER_ID).tab(RecordOverview.SLUG)
                .fixed())
            .reads(ResourceReads.rows())
            .form(ResourceForm.<Row>of(form).build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(DynamicDnsNameModel.HOSTNAME)
                .computed(Objects.requireNonNull(table.column(STATE_COLUMN)),
                    (row, request) -> DynamicDnsClient.stateOf(row))
                .build())
            .writes(ResourceMutations.rows().create().update().delete().build())
            .tabs(ResourceTabs.<Row>none().withHistory())
            .build();
    }

    /**
     * The server's read of the names it keeps current: per name, its code, name and record type, where it stands and
     * where it reports, as its list draws it (an address holding its token shortened).
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                      @NonNull AccessContext access) {
        List<Integer> ids = keys.stream().map(Integer::valueOf).toList();
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) return lines;
        List<Row> names = Models.get(DynamicDnsNameModel.class).find().where(DynamicDnsNameModel.SERVER_ID.in(ids))
            .orderBy(DynamicDnsNameModel.ID, SortOrder.ASC).all();
        // The codes in one read, so the read stays flat as names grow.
        Map<String, String> codes = RecordCodes.codesUnjudged(DynamicDnsNameModel.MODEL_ID,
            names.stream().map(name -> String.valueOf((Object) name.get(DynamicDnsNameModel.ID))).toList());
        for (Row name : names) {
            String code = codes.get(String.valueOf((Object) name.get(DynamicDnsNameModel.ID)));
            String label = access.text(HohenheimMicrocopy.SERVER.of("ddns_read_label")
                .withArg("name", String.valueOf((Object) name.get(DynamicDnsNameModel.HOSTNAME)))
                .withArg("type", String.valueOf((Object) name.get(DynamicDnsNameModel.RECORD_TYPE)))
                .withArg("code", Objects.requireNonNullElse(code, "")));
            String value = access.text(HohenheimMicrocopy.SERVER.of("ddns_read_value")
                .withArg("state", DynamicDnsClient.stateOf(name))
                .withArg("url", DynamicDnsClient.shownAddress(name)));
            lines.computeIfAbsent(String.valueOf((Object) name.get(DynamicDnsNameModel.SERVER_ID)),
                key -> new ArrayList<>()).add(new RecordReadLines.Line(label, value));
        }
        return lines;
    }
}
