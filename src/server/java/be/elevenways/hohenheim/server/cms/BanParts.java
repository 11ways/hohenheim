package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.security.BanState;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.security.ThreatScorer;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.resource.ListScope;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.FactListWidget;
import be.elevenways.zenit.widget.common.builtin.TextBlockWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.RowWriteCall;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.FilterState;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.rules.RuleVocabulary;
import be.elevenways.zenit.common.orm.query.rules.SchemaVocabulary;
import be.elevenways.zenit.common.security.KnownSecurityEvents;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The IP bans' parts: the list is the audit trail (rows are never edited or deleted), the create form is the manual
 * "Ban an IP" flow (validated against private and own addresses, a duration choice including permanent), and lifting
 * is a confirmed operation.
 *
 * AIDEV-NOTE: there is deliberately no update or delete writer, and no inline cell. Ban rows are an audit trail, and
 * BanService programs nftables at create and at lift, so a row edited underneath it would leave the kernel enforcing
 * something the record no longer says.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class BanParts {

    /** The list's state column: enforced, lifted or expired, derived from the stored facts. */
    static final String STATE_COLUMN = "state";

    /** The list's length of a ban, with where it holds when that is not everywhere: the line under its address. */
    static final String LENGTH_COLUMN = "length";

    /** The form-only duration entry's name; it backs no column. */
    private static final String DURATION_NAME = "duration";

    private static final ParameterDefinition<String> IP_PREFILL = prefill(BanModel.IP.getName());
    private static final ParameterDefinition<String> REASON_PREFILL = prefill(BanModel.REASON.getName());

    private static final SubjectType<Row> SUBJECT = SubjectType.record(BanModel.REF);

    /** Duration choices for a manual ban; "permanent" maps to a null TTL. */
    static final EnumField DURATION = EnumField.builder(DURATION_NAME)
        .value("1h", v -> v.displayName("1 hour")
            .label(HohenheimMicrocopy.BAN.of("duration_1h")))
        .value("24h", v -> v.displayName("24 hours")
            .label(HohenheimMicrocopy.BAN.of("duration_24h")))
        .value("7d", v -> v.displayName("7 days")
            .label(HohenheimMicrocopy.BAN.of("duration_7d")))
        .value("30d", v -> v.displayName("30 days")
            .label(HohenheimMicrocopy.BAN.of("duration_30d")))
        .value("permanent", v -> v.displayName("Permanent")
            .label(HohenheimMicrocopy.BAN.of("duration_permanent")))
        .defaultValue("24h")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ban_duration"))
        .build();

    /** What a ban by hand refuses, the stored field's own vocabulary; everything unless asked narrower. */
    static final EnumField REFUSES = BanModel.scopeField(BanScope.EVERYTHING);

    /** The entries a RECORD shows (read-only) and the create form does not. */
    private static final List<String> STORED_STATE = List.of(
        BanModel.EXPIRES_AT.getName(), BanModel.ACTIVE.getName(),
        BanModel.LIFTED_AT.getName(), BanModel.LIFTED_BY.getName());

    /** Lifts an enforced ban: the kernel set drops the address and the row records who lifted it and when. */
    public static final Operation<Row, Void, Void> LIFT = Operation.declare(HohenheimIds.id("lift_ban"))
        .happened(OperationSentences.of("lift_ban"))
        .label(HohenheimMicrocopy.BAN.of("lift"))
        .icon(Icon.of("unlock"))
        .one(SUBJECT)
        .notForAssistants(KeptFromAssistants.BAN)
        .gate(OperationGate.open())
        // Placed as a row action: a resubmitted click answers from the receipt instead of lifting twice.
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .register();

    static {
        OperationHandlers.attach(LIFT)
            // Offered on what blocks its address now, the list's own "Blocked now": an expired ban has nothing to lift.
            .applies(ban -> BanModel.blockedNow(ban, Now.instant()))
            .handle(call -> {
                BanService.INSTANCE.lift(call.subject(),
                    Objects.requireNonNull(call.access(), "an operator lifts a ban").principal().displayName());
                return null;
            });
    }

    private BanParts() {
    }

    private static @NonNull ParameterDefinition<String> prefill(@NonNull String name) {
        return ParameterDefinition.builder(String.class).name(name).stringResolver(value -> value).build();
    }

    /** @return the page that blocks an address by hand, with the address and the reason filled in */
    public static @NonNull String blockUrl(@NonNull String ip, @NonNull String reason) {
        return blockTarget(ip, reason).toUrl();
    }

    /** @return {@link #blockUrl} as a place to go to */
    static @NonNull BoundEndpoint blockTarget(@NonNull String ip, @NonNull String reason) {
        return CmsRoutes.create(HohenheimSlugs.ADMIN, HohenheimSlugs.BANS).with(IP_PREFILL, ip)
            .with(REASON_PREFILL, reason);
    }

    /** @return the admin ban resource */
    public static @NonNull PanelResource<Row> admin() {
        // AIDEV-NOTE: the classification columns are filters too: "which active auto-bans came from the login probe"
        // was a question only answerable by paging.
        TableSpec<Row> table = TableSpec.<Row>builder()
            // The list reads a ban as the address and how long it was banned for, why, who blocked it, and until when;
            // the event that tripped it and when it began stay in the picker and the filters.
            .column(ColumnSpec.fromField(BanModel.IP).label(HohenheimMicrocopy.BAN.of("address_column"))
                .filterable().subtext(LENGTH_COLUMN).subtextCounts().copyable().build())
            // Why has the room the other columns leave and a second line: under the address it was cut after a few
            // words, and an hour's pause read as a month's ban does.
            .column(ColumnSpec.fromField(BanModel.REASON).fills().wraps().build())
            .column(ColumnSpec.virtual(LENGTH_COLUMN, HohenheimMicrocopy.BAN.of("length_column")).hidden().build())
            .column(ColumnSpec.fromField(BanModel.SOURCE).label(HohenheimMicrocopy.BAN.of("by_column")).filterable()
                .build())
            // WHICH traffic the ban refuses: nearly every row says "Everything", so it stands in the picker, the
            // filters and the record, and beside the length where it is less, never as a badge on each line.
            .column(ColumnSpec.fromField(BanModel.SCOPE).filterable().hidden().build())
            // ONE state badge (active / lifted / expired); the `active` filter keeps answering "still enforced?".
            .column(ColumnSpec.virtual(STATE_COLUMN, HohenheimMicrocopy.BAN.of("state"))
                .renderer(HohenheimTemplateIds.CELL_STATE_LINE).build())
            .column(ColumnSpec.fromField(BanModel.ACTIVE).hidden().build())
            // A block without an expiry holds until someone lifts it: the empty cell says so, not "None". A lifted
            // block reads when it was lifted (BanState.until), never the expiry it no longer has.
            .column(ColumnSpec.fromField(BanModel.EXPIRES_AT).label(HohenheimMicrocopy.BAN.of("until_column"))
                .absent(HohenheimMicrocopy.BAN.of("until_lifted")).build())
            .column(ColumnSpec.fromField(BanModel.EVENT_TYPE).filterable().hidden().build())
            .column(ColumnSpec.fromField(BanModel.CREATED_AT).hidden().build())
            .filter(FilterSpec.leaf(BanModel.IP, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(BanModel.IP)).build())
            .filter(FilterSpec.leaf(BanModel.SOURCE, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(BanModel.SOURCE)).build())
            .filter(FilterSpec.leaf(BanModel.SCOPE, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(BanModel.SCOPE)).build())
            // "Blocked now" is BanModel.blockedNow (enforced, unlifted, unexpired), never the stored flag the expiry
            // sweep clears late.
            .filter(FilterSpec.globalLeaf(BanModel.BLOCKED_NOW, HohenheimMicrocopy.BAN.of("blocked_now"),
                BanModel.BLOCKED_NOW,
                CoreTypes.IS_TRUE, CoreTypes.IS_FALSE).build())
            .filter(FilterSpec.leaf(BanModel.EVENT_TYPE, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(BanModel.EVENT_TYPE)).build())
            .defaultSort(SortSpec.desc("created_at"))
            .build();
        FormSpec form = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.BAN.of("create_title"))
            .add(BanModel.IP)
            .add(BanModel.REASON)
            // The DERIVED entry, never a bare Plain: an EnumField in Plain renders as free text and is outside the
            // compact subset, so the quick-add bar could not offer it and every ban there took the 24h default.
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(DURATION))
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(REFUSES))
            // The STORED facts a ban record shows instead of the create-time choice.
            .add(BanModel.EXPIRES_AT)
            .add(BanModel.ACTIVE)
            .add(BanModel.LIFTED_AT)
            .add(BanModel.LIFTED_BY)
            .build();
        return PanelResource.builder(HohenheimIds.id("ban"), HohenheimSlugs.BANS, SUBJECT)
            .label(HohenheimMicrocopy.BAN.of("plural"))
            .recordLabel(HohenheimMicrocopy.BAN.of("singular"))
            .description(HohenheimMicrocopy.BAN.of("nav_hint"))
            .icon(Icon.of("ban"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .navOrder(40)
            // The cause of an automatic ban in the reader's own words, off the ONE description registry the event
            // vocabulary declares into; an undescribed type keeps its dotted spelling.
            .reads(ResourceReads.rows().mapCells(BanParts::cell)
                .source(source -> source.vocabularyFrom(BanParts::filterVocabulary)))
            .list(ResourceList.rows(table).chrome(CmsSupport.FILTERABLE_LIST).facets().ruleFilters()
                .search(BanModel.IP, BanModel.REASON)
                // No spam service set: nobody is blocked for reputation, and the list says so first, with the way to
                // set one under its sentence (board FO138 2a).
                .lead(access -> SpamserviceConnection.get().snapshot().set() ? null
                    : HohenheimMicrocopy.SPAMSERVICE.of("no_reputation_lead"))
                .leadSettings(SpamserviceChoicePage.SETTINGS_MOUNT, access -> SpamserviceConnection.get().snapshot()
                    .set() ? null : HohenheimMicrocopy.SPAMSERVICE.of("no_reputation_link"))
                // Opens on what is blocked NOW: a default the reader removes to see lifted and expired bans.
                .defaultFilter(FilterState.empty().with(BanModel.BLOCKED_NOW, Boolean.TRUE.toString()),
                    filter -> BanModel.BLOCKED_NOW.equals(filter) ? HohenheimMicrocopy.BAN.of("blocked_now") : null)
                .computed(Objects.requireNonNull(table.column(STATE_COLUMN)), (ban, request) ->
                    StateLineCell.of(BanState.of(ban, Now.instant()), null))
                .computed(Objects.requireNonNull(table.column(LENGTH_COLUMN)), (ban, request) -> {
                    Microcopy length = lengthOf(ban);
                    return length == null ? "" : CmsSupport.resolvedTextOrDefault(length);
                })
                // Under the list: who is close to being blocked, and who never is.
                .widgetsBelow(BanParts::belowList)
                .build())
            // Blocking an address is the header's one action and its form; the list carries no
            // quick-add bar beside it.
            .form(ResourceForm.<Row>of(form)
                .bindings(bindings())
                .createDefaultsFromQuery(IP_PREFILL, REASON_PREFILL)
                .build())
            .writes(ResourceMutations.rows().create(BanParts::create).build())
            .actions(List.of(PanelAction.<Row, Void>places(LIFT, ActionPlacement.ROW, (request, result) ->
                    CmsActionResult.refreshWithToast(HohenheimMicrocopy.BAN.of("lifted")))
                .label(HohenheimMicrocopy.BAN.of("lift"))
                .description(HohenheimMicrocopy.BAN.of("lift_hint"))
                .icon(Icon.of("unlock"))
                .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.BAN.of("lift_title"),
                    HohenheimMicrocopy.BAN.of("lift_confirm"), ActionStyle.DEFAULT))
                .build()))
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }

    /** How far back "Recent misses" reaches, and how many addresses it names. */
    static final Duration RECENT_MISSES = Duration.ofHours(1);
    private static final int RECENT_MISSES_SHOWN = 10;

    /** The names one recent-miss line spells out before "and N more". */
    private static final int MISSED_NAMES_SHOWN = 2;

    /** The Recent misses, Never block and listed networks cards under the list. */
    private static @NonNull WidgetTree belowList(@NonNull ListScope scope) {
        Conduit conduit = scope.accessContext().conduit();
        if (conduit == null) {
            return WidgetTree.empty();
        }
        List<WidgetInstance> sections = new ArrayList<>(List.of(AdminDashboard.section(recentMissesCard(conduit)),
            AdminDashboard.section(neverBlockCard(conduit))));
        WidgetInstance listed = ListedWords.card(conduit, scope.searchTerm());
        if (listed != null) {
            // First when the list is searched for an address that lies in one: it has no ban to find.
            sections.add(ListedWords.of(scope.searchTerm()) == null ? sections.size() : 0, AdminDashboard.section(listed));
        }
        return new WidgetTree(sections);
    }

    /**
     * Requests for names this server does not serve, per address, from the threat scorer that blocks for them
     * ({@link ThreatScorer#recentMisses}): what the address asked for and when it last did.
     *
     * AIDEV-NOTE: read from the scorer's memory, never a stored event table: it is the state the automatic block
     * acts on, and it holds the names a stored event (threshold-gated, Spamservice's) never had.
     */
    private static @NonNull WidgetInstance recentMissesCard(@NonNull Conduit conduit) {
        ThreatScorer scorer = HohenheimSecurity.scorer();
        List<ThreatScorer.Misses> misses = scorer.recentMisses(Now.millis() - RECENT_MISSES.toMillis(),
            RECENT_MISSES_SHOWN);
        List<WidgetFact> facts = new ArrayList<>();
        for (ThreatScorer.Misses missed : misses) {
            List<String> names = missed.names();
            int shown = Math.min(MISSED_NAMES_SHOWN, names.size());
            // The names not shown are the list's last item ("a, b and 3 more"), joined in the reader's grammar.
            List<Microcopy> asked = new ArrayList<>(names.subList(0, shown).stream().map(Microcopy::literal).toList());
            if (names.size() > shown) {
                asked.add(HohenheimMicrocopy.BAN.of("missed_more").withArg("more", names.size() - shown));
            }
            facts.add(WidgetFact.of(missed.actor(), HohenheimMicrocopy.BAN.of("missed_names")
                .withArg("names", asked)
                .withArg("ago", Wording.relative(conduit.getReader(), Instant.ofEpochMilli(missed.lastMs()),
                    conduit.getMessageResolver()))
                .asString(conduit)));
        }
        // The empty state is a sentence, never a fact without a value: that renders the widgets' "Unknown" beside it.
        WidgetTree body = facts.isEmpty()
            ? new WidgetTree(List.of(new WidgetInstance(TextBlockWidget.ID, Map.of("body",
                HohenheimMicrocopy.BAN.of("no_misses").asString(conduit)))))
            : new WidgetTree(List.of(FactListWidget.of(facts)));
        return new WidgetInstance(CardWidget.ID, Map.of("title", HohenheimMicrocopy.BAN.of("recent_misses_title"),
            "lead", HohenheimMicrocopy.BAN.of("recent_misses_lead").withArg("threshold", scorer.banThreshold())
                .withArg("minutes", Math.max(1, scorer.windowSeconds() / 60))), body);
    }

    /**
     * The addresses never blocked: the {@code security.never_ban} setting as it stands, changed where every setting
     * is (the Blocking section's security group).
     */
    private static @NonNull WidgetInstance neverBlockCard(@NonNull Conduit conduit) {
        List<String> entries = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        List<WidgetFact> facts = new ArrayList<>();
        for (String entry : entries == null ? List.<String>of() : entries) {
            if (entry != null && !entry.isBlank()) {
                String trimmed = entry.trim();
                int slash = trimmed.indexOf('/');
                String key = IpLiterals.isLiteral(trimmed) ? "never_block_address"
                    : slash > 0 && IpLiterals.isLiteral(trimmed.substring(0, slash)) ? "never_block_network"
                    : "never_block_name";
                facts.add(WidgetFact.of(entry.trim(), HohenheimMicrocopy.BAN.of(key).asString(conduit)));
            }
        }
        facts.add(WidgetFact.of(HohenheimMicrocopy.BAN.of("never_block_server").asString(conduit),
            HohenheimMicrocopy.BAN.of("never_block_own").asString(conduit)));
        WidgetInstance card = new WidgetInstance(CardWidget.ID,
            Map.of("title", HohenheimMicrocopy.BAN.of("never_block_title"),
            "lead", HohenheimMicrocopy.BAN.of(facts.size() > 1 ? "never_block_lead" : "never_block_empty")),
            new WidgetTree(List.of(FactListWidget.of(facts))));
        return CardWidget.withLink(card, HohenheimMicrocopy.BAN.of("never_block_change"),
            AttentionCollector.securitySettingsTarget().toUrl(), "gear");
    }

    /**
     * Create asks for a duration; a record shows its expiry and lift state. The stored facts are HIDDEN on the create
     * form (outcomes, not inputs) and the duration choice is hidden on the record (its answer is the expiry).
     */
    private static @NonNull List<ResourceFieldBinding> bindings() {
        List<ResourceFieldBinding> bindings = new ArrayList<>();
        bindings.add(ResourceFieldBinding.of(DURATION_NAME,
            FieldAccess.customRecordAware((ctx, record) -> record == null
                ? FieldAccess.Decision.EDITABLE : FieldAccess.Decision.HIDDEN)));
        for (String stored : STORED_STATE) {
            // Hidden only on the CREATE form, never on a record: the list still filters and sorts by these facts.
            bindings.add(ResourceFieldBinding.storedState(stored));
        }
        return bindings;
    }

    /** The ban columns' rule variables plus {@link BanModel#BLOCKED_NOW}, which no column backs. */
    static @NonNull RuleVocabulary filterVocabulary() {
        return SchemaVocabulary.of(Models.get(BanModel.class)).extend(List.of(BanModel.blockedNowVariable()));
    }

    /**
     * A ban's cells in words: the event that tripped it by its description, an automatic ban's reason stored as the
     * old score line read as that event instead ({@link HohenheimSecurity#legacyCause}), and "Until" as
     * {@link BanState#until}.
     */
    private static @Nullable Object cell(@NonNull Row ban, @NonNull ColumnSpec column) {
        if (BanModel.EVENT_TYPE.getName().equals(column.name())) {
            return eventLabel(ban);
        }
        if (BanModel.EXPIRES_AT.getName().equals(column.name())) {
            return BanState.until(ban);
        }
        if (BanModel.REASON.getName().equals(column.name())
                && BanModel.SOURCE_AUTO.equals(ban.get(BanModel.SOURCE))) {
            Microcopy cause = HohenheimSecurity.legacyCause(ban.get(BanModel.REASON), ban.get(BanModel.EVENT_TYPE));
            return cause == null ? null : CmsSupport.resolvedText(cause);
        }
        return null;
    }

    /**
     * How long the ban was made for, a lifted one too, and what alone it refuses where that is not everything:
     * "30 days", "1 hour, SSH". One Hohenheim itself ended or judged again reads as long as it then held.
     *
     * @return null for a ban whose making was not stored
     */
    static @Nullable Microcopy lengthOf(@NonNull Row ban) {
        Instant made = ban.get(BanModel.CREATED_AT);
        Instant ends = ban.get(BanModel.EXPIRES_AT);
        if (made == null) {
            return null;
        }
        // The end is counted from a moment before the row is stamped: to the nearest minute, an hour is an hour.
        Microcopy length = ends == null ? HohenheimMicrocopy.BAN.of("duration_permanent")
            : wordsOf(Duration.between(made, ends).plusSeconds(30).toMinutes());
        BanScope scope = BanScope.fromToken(ban.get(BanModel.SCOPE));
        return scope == null || scope == BanScope.EVERYTHING ? length
            : HohenheimMicrocopy.BAN.of("length_narrow").withArg("length", length).withArg("scope", scope.label());
    }

    /** @return a length in whole days or whole hours where it is that, never rounded to them */
    private static @NonNull Microcopy wordsOf(long minutes) {
        if (minutes > 0 && minutes % Duration.ofDays(1).toMinutes() == 0) {
            return HohenheimMicrocopy.BAN.of("length_days").withArg("count", Duration.ofMinutes(minutes).toDays());
        }
        if (minutes > 0 && minutes % Duration.ofHours(1).toMinutes() == 0) {
            return HohenheimMicrocopy.BAN.of("length_hours").withArg("count", Duration.ofMinutes(minutes).toHours());
        }
        return HohenheimMicrocopy.BAN.of("length").withArg("length", Duration.ofMinutes(minutes));
    }

    private static @Nullable String eventLabel(@NonNull Row ban) {
        String type = ban.get(BanModel.EVENT_TYPE);
        Microcopy described = KnownSecurityEvents.descriptionOf(type);
        String label = described == null ? null : CmsSupport.resolvedText(described);
        return label != null ? label : type;
    }

    /** The manual "Ban an IP" flow: validate, then create through BanService, which programs the firewall. */
    private static @NonNull Object create(@NonNull RowWriteCall call) {
        Map<String, Object> values = call.values();
        String ip = values.get(BanModel.IP.getName()) instanceof String text ? text.trim() : "";
        requireBannable(ip, values.get(REFUSES.getName()));
        Row ban = banManually(ip, values.get(BanModel.REASON.getName()), values.get(DURATION_NAME),
            values.get(REFUSES.getName()));
        return Objects.requireNonNull(ban.get(BanModel.ID), "Ban save did not populate the id");
    }

    /**
     * Refuses an address no manual ban may block (this installation's own, a private one, one on the never-ban list),
     * and a delivery network's server from everything, naming the ip, as the panel's form does.
     *
     * @param refuses the scope's token as the form or the tool has it, null for its default
     * @throws Violations on the ip, saying why
     */
    static void requireBannable(@NonNull String ip, @Nullable Object refuses) {
        Microcopy problem = BanService.INSTANCE.refusalOf(ip, scopeOf(refuses));
        if (problem != null) {
            throw Violations.ofField(BanModel.IP.getName(), ip,
                HohenheimMicrocopy.VIOLATIONS.of("ban_ip_refused").withArg("reason", problem));
        }
    }

    /**
     * Bans an address by hand for one of {@link #DURATION}'s choices, as the panel's form does;
     * {@link #requireBannable} asked first.
     *
     * @param duration a choice's key, the 24h default for null
     * @param refuses  a {@link BanScope}'s token, everything for null
     * @return the ban, or the one already blocking the address (BanService keeps it unchanged)
     */
    static @NonNull Row banManually(@NonNull String ip, @Nullable Object reason, @Nullable Object duration,
                                    @Nullable Object refuses) {
        return BanService.INSTANCE.createBan(ip, reasonOf(reason), BanModel.SOURCE_MANUAL, null, scopeOf(refuses),
            ttlOf(duration));
    }

    /**
     * Bans an address by hand anew, as ban_set does: the bans of it in force that refuse any of the same traffic lifted
     * and the new one written in one step that never leaves it unbanned; {@link #requireBannable} asked first.
     *
     * @param duration a choice's key, the 24h default for null
     * @param refuses  a {@link BanScope}'s token, everything for null
     * @param by       who the replaced bans are lifted by
     */
    static @NonNull Row banAgain(@NonNull String ip, @Nullable Object reason, @Nullable Object duration,
                                 @Nullable Object refuses, @Nullable String by) {
        return BanService.INSTANCE.banAgain(ip, reasonOf(reason), BanModel.SOURCE_MANUAL, scopeOf(refuses),
            ttlOf(duration), by);
    }

    /** @throws IllegalArgumentException for a token that is no scope, which the form's vocabulary refused already */
    private static @NonNull BanScope scopeOf(@Nullable Object refuses) {
        BanScope scope = refuses instanceof String token && !token.isBlank() ? BanScope.fromToken(token)
            : BanScope.EVERYTHING;
        if (scope == null) {
            throw new IllegalArgumentException("'" + refuses + "' is no ban scope");
        }
        return scope;
    }

    private static @Nullable String reasonOf(@Nullable Object reason) {
        return reason instanceof String text && !text.isBlank() ? text.trim() : null;
    }

    private static @Nullable Duration ttlOf(@Nullable Object duration) {
        return switch (duration instanceof String text ? text : "24h") {
            case "1h" -> Duration.ofHours(1);
            case "7d" -> Duration.ofDays(7);
            case "30d" -> Duration.ofDays(30);
            case "permanent" -> null;
            default -> Duration.ofHours(24);
        };
    }
}
