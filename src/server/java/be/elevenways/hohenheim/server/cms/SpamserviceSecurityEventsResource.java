package be.elevenways.hohenheim.server.cms;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimRecordSources;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.spamservice.client.SecurityEventEntry;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.RangeFilterValue;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.field.DateField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Remotely paged, filterable, read-only Spamservice security events, a store entry over the management API.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class SpamserviceSecurityEventsResource {

    static final Identifier ID = HohenheimIds.id("spamservice_security_event");
    static final SubjectType<SecurityEventEntry> EVENT = SubjectType.of(ID, SecurityEventEntry.class,
        SecurityEventEntry::id);

    private static final UuidField CLIENT_ID = UuidField.builder("client_id")
        .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("client")).build();
    private static final StringField TYPE = StringField.builder("type")
        .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("type")).build();
    private static final StringField IP = StringField.builder("ip").label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("ip"))
        .build();
    private static final DateField DAY = DateField.builder("day").label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("day"))
        .build();
    private static final LongField COUNT = LongField.builder("count")
        .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("count")).build();
    private static final DateTimeField FIRST_AT = DateTimeField.builder("first_at")
        .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("first_at")).build();
    private static final DateTimeField LAST_AT = DateTimeField.builder("last_at")
        .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("last_at")).build();
    private static final TextField DETAIL = TextField.builder("last_detail")
        .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("detail")).build();

    /** The fields the management API answers for one security event. */
    private static final List<Field<?, ?>> FIELDS = List.of(CLIENT_ID, TYPE, IP, DAY, COUNT, FIRST_AT, LAST_AT,
        DETAIL);

    private SpamserviceSecurityEventsResource() {
    }

    /** @return the entry over the managed runtime's client */
    public static @NonNull PanelResource<SecurityEventEntry> create() {
        return create(SpamserviceRemoteStore.MANAGED);
    }

    static @NonNull PanelResource<SecurityEventEntry> create(@NonNull Supplier<SpamserviceClient> clients) {
        SpamserviceRemoteStore.requireNonNull(clients);
        TableSpec<SecurityEventEntry> table = TableSpec.<SecurityEventEntry>builder()
            // AIDEV-NOTE: last_detail was in the cell switch and in the form, but was not a column -- so the one
            // sentence saying WHAT was seen was invisible on the surface operators actually watch.
            .column(ColumnSpec.fromField(TYPE).filterable().subtext("last_detail").build())
            .column(ColumnSpec.fromField(DETAIL).hidden().build())
            .column(ColumnSpec.fromField(IP).filterable().copyable().build())
            .column(ColumnSpec.fromField(DAY).build())
            .column(ColumnSpec.fromField(COUNT).build())
            .column(ColumnSpec.fromField(CLIENT_ID).filterable().build())
            .column(ColumnSpec.fromField(LAST_AT).build())
            .filter(FilterSpec.leaf(TYPE, CoreTypes.CONTAINS).build())
            .filter(FilterSpec.leaf(IP, CoreTypes.CONTAINS).build())
            .filter(FilterSpec.leaf(CLIENT_ID, CoreTypes.EQUALS).build())
            // One temporal leaf over the day the API's from/to bounds compare (BETWEEN, or a lone GTE/LTE bound).
            .filter(FilterSpec.leaf(DAY, CoreTypes.BETWEEN, CoreTypes.GTE, CoreTypes.LTE).build())
            .defaultSort(SortSpec.desc("last_at")).build();
        return PanelResource.builder(ID, HohenheimSlugs.SPAMSERVICE_SECURITY_EVENTS, EVENT)
            .label(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("plural"))
            .recordLabel(HohenheimMicrocopy.SPAMSERVICE_EVENT.of("singular"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .navOrder(50)
            .showInNav(false)
            .standsUnder(HohenheimSlugs.SPAMSERVICE)
            .opensInstead(SpamserviceRemoteStore::opensInstead)
            .icon(Icon.of("shield-halved"))
            .reads(ResourceReads.<SecurityEventEntry>typed(SecurityEventEntry::id)
                .load((key, access) -> {
                    UUID id = Uuids.canonicalIgnoringCase(key);
                    return id == null ? null : SpamserviceRemoteStore.require(clients).securityEvent(id.toString());
                })
                .values(SpamserviceSecurityEventsResource::values)
                .build()
                // Type plus origin: the two facts that tell one aggregated event row from the next.
                .title(row -> Microcopy.literal(row.type() + " " + row.ip())))
            .list(ResourceList.store(table, SpamserviceRemoteStore.pages(ID, clients, FIELDS, List.of(),
                    (client, applied, access) -> {
                        RangeFilterValue days = applied.filter().get("day") instanceof RangeFilterValue range
                            ? range : null;
                        return client.securityEvents(applied.page(), applied.schema().pageSize(),
                            SpamserviceRemoteStore.textFilter(applied, "client_id"),
                            SpamserviceRemoteStore.textFilter(applied, "type"),
                            SpamserviceRemoteStore.textFilter(applied, "ip"),
                            days == null ? null : Texts.trimmedOrNull(days.from()),
                            days == null ? null : Texts.trimmedOrNull(days.to()));
                    }), HohenheimRecordSources.SPAMSERVICE_SYSTEM_USER_SOURCE.liveFeed())
                .chrome(ListChrome.MINIMAL)
                .unavailable(SpamserviceRemoteStore.NOT_ANSWERING, SpamserviceRemoteStore.unavailable(ID, clients))
                .build())
            .form(ResourceForm.<SecurityEventEntry>of(FormSpec.builder()
                .add(CLIENT_ID).add(TYPE).add(IP).add(DAY).add(COUNT).add(FIRST_AT).add(LAST_AT).add(DETAIL)
                .build()).build())
            .build();
    }

    private static @NonNull Map<String, Object> values(@NonNull SecurityEventEntry row) {
        return Map.of("client_id", UUID.fromString(row.clientId()), "type", row.type(), "ip", row.ip(),
            "day", Objects.requireNonNullElse(row.day(), ""), "count", row.count(),
            "first_at", Objects.requireNonNullElse(row.firstAt(), ""),
            "last_at", Objects.requireNonNullElse(row.lastAt(), ""),
            "last_detail", Objects.requireNonNullElse(row.lastDetail(), ""));
    }
}
