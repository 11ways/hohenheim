package be.elevenways.hohenheim.server.cms;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.server.HohenheimRecordSources;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.spamservice.client.SampleDetail;
import be.elevenways.spamservice.client.SampleSummary;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Read-only remote samples, a store entry over the management API whose rows open their Analysis tab, with the
 * verdict and rescore calls as row operations.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class SpamserviceSamplesResource {
    private static final OperationCommand COMMAND = OperationCommand.perSubject().onDatasource("default")
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    static final Identifier ID = HohenheimIds.id("spamservice_sample");

    /**
     * A sample, keyed by its id in the panel; a tool names it by the code the spam service gave it (SPS381), which the
     * service resolves ({@link SpamserviceRemoteStore#found}).
     */
    static final SubjectType<SampleSummary> SAMPLE = SubjectType.of(ID, SampleSummary.class, SampleSummary::id)
        .namedByAnyCode();

    private static final UuidField CLIENT_ID = UuidField.builder("client_id")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("client")).build();
    private static final StringField IP = StringField.builder("ip")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("ip")).build();
    private static final BooleanField SPAM = BooleanField.builder("spam")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("spam")).build();
    private static final IntegerField SCORE = IntegerField.builder("score")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("score")).build();
    private static final BooleanField CONFIRMED = BooleanField.builder("confirmed")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("confirmed")).build();
    private static final StringField FLAGS = StringField.builder("flags")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("flags")).build();
    private static final StringField LANGUAGES = StringField.builder("languages")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("languages")).build();
    private static final DateTimeField CREATED_AT = DateTimeField.builder("created_at")
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("created_at"))
        .build();

    /** The fields the management API answers for one sample summary. */
    private static final List<Field<?, ?>> FIELDS = List.of(CLIENT_ID, IP, SPAM, SCORE, CONFIRMED, FLAGS,
        LANGUAGES, CREATED_AT);

    public static final Operation<SampleSummary, Void, Void> MARK_SPAM = Operation.declare(
            HohenheimIds.id("spamservice_mark_spam"))
        .happened(OperationSentences.of("spamservice_mark_spam"))
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("mark_spam"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("spamservice_mark_spam_description"))
        .icon(Icon.of("triangle-exclamation"))
        .one(SAMPLE)
        .gate(HohenheimSources.OPERATOR)
        .command(COMMAND)
        .register();

    public static final Operation<SampleSummary, Void, Void> MARK_HAM = Operation.declare(
            HohenheimIds.id("spamservice_mark_ham"))
        .happened(OperationSentences.of("spamservice_mark_ham"))
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("mark_ham"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("spamservice_mark_ham_description"))
        .icon(Icon.of("check"))
        .one(SAMPLE)
        .gate(HohenheimSources.OPERATOR)
        .command(COMMAND)
        .register();

    /** Answers the new score as its text. */
    public static final Operation<SampleSummary, Void, String> RESCORE = Operation.declare(
            HohenheimIds.id("spamservice_rescore"))
        .happened(OperationSentences.of("spamservice_rescore"))
        .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("rescore"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("spamservice_rescore_description"))
        .icon(Icon.of("rotate"))
        .one(SAMPLE)
        .gate(HohenheimSources.OPERATOR)
        .result(String.class)
        .command(COMMAND)
        .register();

    static {
        OperationHandlers.loader(SAMPLE, key -> load(SpamserviceRemoteStore.MANAGED, key));
        OperationHandlers.attach(MARK_SPAM).handle(call -> markSpam(() -> SpamserviceRemoteStore.clientOf(call),
            call.subject()));
        OperationHandlers.attach(MARK_HAM).handle(call -> {
            SpamserviceClient client = SpamserviceRemoteStore.clientOf(call);
            SpamserviceRemoteStore.answered(() -> client.markHam(call.subject().id()));
            return null;
        });
        // A confirmed sample, or one that keeps no words, is refused by the service in its own words.
        OperationHandlers.attach(RESCORE).handle(call -> {
            SpamserviceClient client = SpamserviceRemoteStore.clientOf(call);
            return String.valueOf(SpamserviceRemoteStore.answered(() -> client.rescore(call.subject().id()))
                .summary().score());
        });
    }

    private SpamserviceSamplesResource() {
    }

    /** @return the entry over the managed runtime's client */
    public static @NonNull PanelResource<SampleSummary> create() {
        return create(SpamserviceRemoteStore.MANAGED);
    }

    static @NonNull PanelResource<SampleSummary> create(@NonNull Supplier<SpamserviceClient> clients) {
        SpamserviceRemoteStore.requireNonNull(clients);
        TableSpec<SampleSummary> table = TableSpec.<SampleSummary>builder()
            .column(ColumnSpec.fromField(CREATED_AT).build())
            .column(ColumnSpec.fromField(CLIENT_ID).filterable().build())
            .column(ColumnSpec.fromField(SPAM).filterable().build()).column(ColumnSpec.fromField(SCORE).build())
            .column(ColumnSpec.fromField(IP).filterable().copyable().build())
            .column(ColumnSpec.fromField(CONFIRMED).filterable().build())
            .filter(FilterSpec.leaf(CLIENT_ID, CoreTypes.EQUALS).build())
            .filter(FilterSpec.leaf(SPAM, CoreTypes.IS_TRUE, CoreTypes.IS_FALSE).build())
            .filter(FilterSpec.leaf(CONFIRMED, CoreTypes.IS_TRUE, CoreTypes.IS_FALSE).build())
            .filter(FilterSpec.leaf(IP, CoreTypes.CONTAINS).build())
            .defaultSort(SortSpec.desc("created_at")).build();
        return PanelResource.builder(ID, HohenheimSlugs.SPAMSERVICE_SAMPLES, SAMPLE)
            .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("plural"))
            .recordLabel(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("singular"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .navOrder(20)
            .showInNav(false)
            .standsUnder(HohenheimSlugs.SPAMSERVICE)
            .opensInstead(SpamserviceRemoteStore::opensInstead)
            .icon(Icon.of("file-lines"))
            .reads(ResourceReads.<SampleSummary>typed(SampleSummary::id)
                .load((key, access) -> load(clients, key))
                .values(SpamserviceSamplesResource::values)
                .build()
                // Without this the analysis tab is headed by the sample's UUID.
                .title(sample -> Microcopy.literalOrNull(sample.ip())))
            .list(ResourceList.store(table, SpamserviceRemoteStore.pages(ID, clients, FIELDS, List.of(),
                    (client, applied, access) -> client.samples(applied.page(), applied.schema().pageSize(),
                        SpamserviceRemoteStore.textFilter(applied, "client_id"),
                        SpamserviceRemoteStore.booleanFilter(applied, "spam"),
                        SpamserviceRemoteStore.booleanFilter(applied, "confirmed"),
                        SpamserviceRemoteStore.textFilter(applied, "ip"))),
                HohenheimRecordSources.SPAMSERVICE_SYSTEM_USER_SOURCE.liveFeed())
                .chrome(ListChrome.MINIMAL)
                .unavailable(SpamserviceRemoteStore.NOT_ANSWERING, SpamserviceRemoteStore.unavailable(ID, clients))
                .rowLinkToTab(HohenheimSlugs.Tab.ANALYSIS)
                .build())
            .form(ResourceForm.<SampleSummary>of(FormSpec.builder()
                .add(CLIENT_ID).add(IP).add(SPAM).add(SCORE).add(CONFIRMED).add(FLAGS).add(LANGUAGES).add(CREATED_AT)
                .build()).build())
            .tabs(ResourceTabs.of(List.of(new SpamserviceSampleAnalysisPage(clients))))
            .actions(List.of(
                PanelAction.<SampleSummary, Void>places(MARK_SPAM, ActionPlacement.ROW,
                        (request, result) -> CmsActionResult.refreshWithToast(
                            HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("marked_spam")))
                    .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("mark_spam"))
                    .icon(Icon.of("triangle-exclamation"))
                    .build(),
                PanelAction.<SampleSummary, Void>places(MARK_HAM, ActionPlacement.ROW,
                        (request, result) -> CmsActionResult.refreshWithToast(
                            HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("marked_ham")))
                    .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("mark_ham"))
                    .icon(Icon.of("check"))
                    .build(),
                PanelAction.<SampleSummary, String>places(RESCORE, ActionPlacement.ROW,
                        (request, score) -> CmsActionResult.refreshWithToast(
                            HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("rescored")
                                .withArg("score", score)))
                    .label(HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("rescore"))
                    .icon(Icon.of("rotate"))
                    .hiddenWhen(SampleSummary::confirmed)
                    .build()))
            .build();
    }

    /** The mark-spam operation's remote call: the management API's strict verdict endpoint. */
    static @Nullable Void markSpam(@NonNull Supplier<SpamserviceClient> clients, @NonNull SampleSummary sample) {
        SpamserviceClient client = SpamserviceRemoteStore.require(clients);
        SpamserviceRemoteStore.answered(() -> client.markSpam(sample.id()));
        return null;
    }

    /** @return the sample a panel id or a tool's code or id names, by one read of it; null for none */
    private static @Nullable SampleSummary load(@NonNull Supplier<SpamserviceClient> clients, @NonNull String key) {
        String named = key.trim();
        SampleDetail detail = named.isEmpty() ? null
            : SpamserviceRemoteStore.found(clients, client -> client.sample(named));
        return detail == null ? null : detail.summary();
    }

    static @NonNull Map<String, Object> values(@NonNull SampleSummary row) {
        return Map.of("client_id", SpamserviceRemoteStore.uuidOrBlank(row.clientId()),
            "ip", Objects.requireNonNullElse(row.ip(), ""), "spam", row.spam(), "score", row.score(),
            "confirmed", row.confirmed(), "flags", Objects.requireNonNullElse(row.flags(), ""),
            "languages", Objects.requireNonNullElse(row.languages(), ""),
            "created_at", Objects.requireNonNullElse(row.createdAt(), ""));
    }
}
