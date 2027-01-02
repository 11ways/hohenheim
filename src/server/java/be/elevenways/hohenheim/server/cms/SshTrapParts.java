package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.SshTrapLineModel;
import be.elevenways.hohenheim.model.SshTrapModel;
import be.elevenways.hohenheim.model.SshTrapTryModel;
import be.elevenways.hohenheim.model.SshTrapVisitModel;
import be.elevenways.hohenheim.server.security.SshTrap;
import be.elevenways.hohenheim.server.security.SshTrapBook;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.server.host.SshRecording.Standing;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.ListScope;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Who got into the SSH trap, what they typed and sent there, and which names they tried. Read only.
 *
 * AIDEV-NOTE: every name, line and answer is a stranger's text, stored fit to show (server StrangerText). It is put in
 * cells as plain text, never in a link, a label or a message's own words; an assistant gets it marked as untrusted.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshTrapParts {

    private static final String BLOCKED = "blocked_line";
    private static final String NTH = "nth_line";
    private static final String STAYED = "stayed";
    private static final String DID = "did";
    private static final String HAND = "hand";
    private static final String AT = "at_second";
    private static final String DONE = "done";
    private static final String TRIED = "tried";
    private static final String TRIED_MORE = "tried_more";
    private static final int VISITS_READ = 30;
    /** The most lines one answer to an assistant holds, the newest ones. */
    public static final int LINES_READ = 200;
    private static final String KEY = "key";

    private static final StringField ADDRESS = StringField.builder().name("address").nullable(true)
        .label(words("from")).help(words("read_address")).build();

    /** What an assistant is told of the trap: how it stands, and its visits, or all one address did there. */
    public record Told(@NonNull Microcopy standing, @NonNull List<Row> visits, @NonNull Map<UUID, List<Row>> lines,
                       @NonNull List<Row> tries) {
    }

    public static final Operation<Void, OperationInput.Values, Told> READ = Operation.declare(HohenheimIds.id("read_ssh_trap"))
        .happened(OperationSentences.of("read_ssh_trap"))
        .label(words("read"))
        .description(words("read_hint"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(FormSpec.builder().add(Plain.of(ADDRESS)).build()))
        .result(Told.class)
        .facts(OperationFact.READ_ONLY)
        .register();

    static {
        OperationHandlers.attach(READ).handle(call -> told(Objects.requireNonNull(call.input()).get(ADDRESS.getName())));
    }

    private SshTrapParts() {
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SSH_TRAP.of(key);
    }

    private static @NonNull Told told(@Nullable Object asked) {
        String address = asked == null ? "" : asked.toString().trim();
        var visits = Models.get(SshTrapVisitModel.class).find();
        if (!address.isEmpty()) {
            visits.where(SshTrapVisitModel.ADDRESS.eq(address));
        }
        List<Row> read = visits.orderBy(SshTrapVisitModel.LAST_AT, SortOrder.DESC).limit(VISITS_READ).all();
        Map<UUID, List<Row>> lines = Map.of();
        List<Row> tries = List.of();
        if (!address.isEmpty()) {
            List<UUID> ids = read.stream().map(row -> row.get(SshTrapVisitModel.ID)).toList();
            lines = ids.isEmpty() ? Map.of() : Models.get(SshTrapLineModel.class).find().where(SshTrapLineModel.VISIT_ID.in(ids))
                .orderBy(SshTrapLineModel.AT, SortOrder.DESC).limit(LINES_READ).all().stream()
                .sorted(Comparator.comparing(row -> row.get(SshTrapLineModel.SEQ)))
                .collect(Collectors.groupingBy(row -> row.get(SshTrapLineModel.VISIT_ID)));
            tries = Models.get(SshTrapTryModel.class).find().where(SshTrapTryModel.ADDRESS.eq(address))
                .orderBy(SshTrapTryModel.LAST_AT, SortOrder.DESC).limit(VISITS_READ).all();
        }
        return new Told(standingWords(), read, lines, tries);
    }

    /** @return the list of who got in */
    public static @NonNull PanelResource<Row> admin() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SshTrapVisitModel.BEGAN_AT).dateStyle(ColumnSpec.DateStyle.ABSOLUTE).build())
            .column(ColumnSpec.fromField(SshTrapVisitModel.ADDRESS).filterable().subtext(BLOCKED).subtextCounts().build())
            .column(ColumnSpec.virtual(BLOCKED, words("blocked_since")).hidden().build())
            .column(ColumnSpec.fromField(SshTrapVisitModel.NAME).filterable().subtext(NTH).subtextCounts().build())
            .column(ColumnSpec.virtual(NTH, words("tries_before")).hidden().build())
            .column(ColumnSpec.virtual(STAYED, words("stayed")).build())
            .column(ColumnSpec.fromField(SshTrapVisitModel.TYPED).subtext(HAND).subtextCounts().build())
            .column(ColumnSpec.virtual(HAND, words("by_hand")).hidden().build())
            .column(ColumnSpec.virtual(DID, words("did")).build())
            .defaultSort(SortSpec.desc(SshTrapVisitModel.BEGAN_AT.getName()))
            .build();
        return PanelResource.builder(HohenheimIds.id("ssh_trap_visit"), HohenheimSlugs.SSH_TRAP,
                SubjectType.record(SshTrapVisitModel.REF))
            .label(words("trap_plural"))
            .recordLabel(words("trap_singular"))
            .description(words("trap_nav_hint"))
            .icon(Icon.of("bug"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .navOrder(42)
            .reads(ResourceReads.rows().mapCells(SshTrapParts::visitCell).title(visit -> words("trap_title")
                .withArg("address", visit.get(SshTrapVisitModel.ADDRESS)).withArg("at", visit.get(SshTrapVisitModel.BEGAN_AT))))
            .list(ResourceList.rows(table).chrome(CmsSupport.FILTERABLE_LIST).facets()
                .search(SshTrapVisitModel.ADDRESS, SshTrapVisitModel.NAME)
                .rowLinkToTab(HohenheimSlugs.SSH_TRAP_LINES)
                .emptyDescription(words("nobody_yet"))
                .widgetsBelow(SshTrapParts::standing).build())
            .tabs(ResourceTabs.<Row>of(List.of(ChildList.<Row>of(lines()).icon(Icon.of("terminal")).widgets(SshTrapParts::facts))))
            .build();
    }

    /** @return what one visitor did, in its order */
    public static @NonNull PanelResource<Row> lines() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.virtual(AT, words("at")).build())
            .column(ColumnSpec.fromField(SshTrapLineModel.SEQ).hidden().build())
            .column(ColumnSpec.fromField(SshTrapLineModel.TEXT).wraps().build())
            .column(ColumnSpec.virtual(DONE, words("what_it_did")).wraps().build())
            .defaultSort(SortSpec.asc(SshTrapLineModel.SEQ.getName()))
            .build();
        return PanelResource.builder(HohenheimIds.id("ssh_trap_line"), HohenheimSlugs.SSH_TRAP_LINES,
                SubjectType.record(SshTrapLineModel.REF))
            .label(words("typed"))
            .recordLabel(words("line"))
            .icon(Icon.of("terminal"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.SSH_TRAP, SshTrapLineModel.VISIT_ID).tab(HohenheimSlugs.SSH_TRAP_LINES))
            .reads(ResourceReads.rows().mapCells(SshTrapParts::lineCell)
                .title(line -> words("line_title").withArg("at", line.get(SshTrapLineModel.AT))))
            .form(ResourceForm.<Row>of(FormSpec.builder().add(SshTrapLineModel.TEXT).add(SshTrapLineModel.ANSWER)
                .add(SshTrapLineModel.AT).build()).build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(SshTrapLineModel.TEXT)
                .emptyDescription(words("typed_nothing")).build())
            .tabs(ResourceTabs.<Row>none())
            .build();
    }

    /** @return the names and passwords tried */
    public static @NonNull PanelResource<Row> tries() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SshTrapTryModel.LAST_AT).dateStyle(ColumnSpec.DateStyle.ABSOLUTE).build())
            .column(ColumnSpec.fromField(SshTrapTryModel.ADDRESS).filterable().build())
            .column(ColumnSpec.fromField(SshTrapTryModel.NAME).filterable().build())
            .column(ColumnSpec.virtual(TRIED, words("trap_password")).subtext(TRIED_MORE).build())
            .column(ColumnSpec.virtual(TRIED_MORE, words("trap_password")).hidden().build())
            .column(ColumnSpec.fromField(SshTrapTryModel.TIMES).build())
            .defaultSort(SortSpec.desc(SshTrapTryModel.LAST_AT.getName()))
            .build();
        return PanelResource.builder(HohenheimIds.id("ssh_trap_try"), HohenheimSlugs.SSH_TRAP_TRIES,
                SubjectType.record(SshTrapTryModel.REF))
            .label(words("tries_plural"))
            .recordLabel(words("tries_singular"))
            .description(words("tries_hint"))
            .icon(Icon.of("key"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .showInNav(false)
            .reads(ResourceReads.rows().mapCells(SshTrapParts::tryCell).title(tried -> words("tries_title")
                .withArg("name", tried.get(SshTrapTryModel.NAME)).withArg("address", tried.get(SshTrapTryModel.ADDRESS))))
            .form(ResourceForm.<Row>of(FormSpec.builder().add(SshTrapTryModel.ADDRESS).add(SshTrapTryModel.NAME)
                .add(SshTrapTryModel.TIMES).add(SshTrapTryModel.FIRST_AT).add(SshTrapTryModel.LAST_AT).build()).build())
            .list(ResourceList.rows(table).chrome(CmsSupport.FILTERABLE_LIST).facets()
                .search(SshTrapTryModel.ADDRESS, SshTrapTryModel.NAME).emptyDescription(words("nobody_yet")).build())
            .tabs(ResourceTabs.<Row>none())
            .build();
    }

    private static @Nullable Object visitCell(@NonNull Row visit, @NonNull ColumnSpec column) {
        return switch (column.name()) {
            case BLOCKED -> visit.get(SshTrapVisitModel.BANNED_SINCE) == null ? "" : CmsSupport.resolvedText(
                words("blocked_since_at").withArg("at", visit.get(SshTrapVisitModel.BANNED_SINCE)));
            case NTH -> CmsSupport.resolvedText(words("nth").withArg("count", visit.get(SshTrapVisitModel.TRIES)));
            case STAYED -> CmsSupport.resolvedText(stayed(visit));
            case HAND -> visit.get(SshTrapVisitModel.BY_HAND) ? CmsSupport.resolvedText(words("by_hand")) : "";
            case DID -> CmsSupport.resolvedText(did(visit));
            default -> null;
        };
    }

    private static @NonNull Microcopy stayed(@NonNull Row visit) {
        Duration stayed = Duration.between(visit.get(SshTrapVisitModel.BEGAN_AT), visit.get(SshTrapVisitModel.LAST_AT));
        return stayed.toMinutes() > 0 ? words("minutes").withArg("count", stayed.toMinutes())
            : words("seconds").withArg("count", Math.max(0, stayed.toSeconds()));
    }

    /** @return what a visit came to, counted, without a word of the visitor's own */
    static @NonNull Microcopy did(@NonNull Row visit) {
        List<Microcopy> said = new ArrayList<>();
        for (var counted : Map.of("did_fetched", SshTrapVisitModel.FETCHED, "did_sent", SshTrapVisitModel.UPLOADS,
                "did_planted", SshTrapVisitModel.PLANTED, "did_passed", SshTrapVisitModel.PASSED).entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList()) {
            int count = visit.get(counted.getValue());
            if (count > 0) {
                said.add(words(counted.getKey()).withArg("count", count));
            }
        }
        return said.isEmpty() ? words(visit.get(SshTrapVisitModel.TYPED) > 0 ? "did_looked" : "did_nothing")
            : Microcopy.sentences(said);
    }

    private static @Nullable Object lineCell(@NonNull Row line, @NonNull ColumnSpec column) {
        if (column.name().equals(AT)) {
            return CmsSupport.resolvedText(words("second").withArg("at", line.get(SshTrapLineModel.AT)));
        }
        return column.name().equals(DONE) ? trapDid(line) : null;
    }

    private static @NonNull Object trapDid(@NonNull Row line) {
        String answer = Objects.requireNonNullElse(line.get(SshTrapLineModel.ANSWER), "");
        return switch (line.get(SshTrapLineModel.KIND)) {
            case "wanted" -> CmsSupport.resolvedText(words("fetch".equals(line.get(SshTrapLineModel.DETAIL))
                ? "line_fetched" : "line_passed"));
            case "planted" -> CmsSupport.resolvedText(words("line_planted").withArg("place", answer));
            case "upload" -> CmsSupport.resolvedText(words("line_upload").withArg("bytes", line.get(SshTrapLineModel.BYTES))
                .withArg("digest", answer));
            default -> answer.isEmpty() ? CmsSupport.resolvedText(words("line_no_answer")) : answer;
        };
    }

    private static @Nullable Object tryCell(@NonNull Row tried, @NonNull ColumnSpec column) {
        String kept = tried.get(SshTrapTryModel.PASSWORD);
        return switch (column.name()) {
            case TRIED -> kept != null ? kept : CmsSupport.resolvedText(words(
                tried.get(SshTrapTryModel.OURS) != null ? "password_ours" : "password_not_kept"));
            case TRIED_MORE -> tried.get(SshTrapTryModel.OURS) != null
                ? CmsSupport.resolvedText(words("ours_kind").withArg("kind", SshTrapBook.kindOf(tried.get(SshTrapTryModel.OURS))))
                : KEY.equals(tried.get(SshTrapTryModel.WAY)) ? CmsSupport.resolvedText(words("a_key"))
                : tried.get(SshTrapTryModel.LET_IN) ? CmsSupport.resolvedText(words("let_in")) : "";
            default -> null;
        };
    }

    private static @NonNull WidgetTree facts(@NonNull Row visit, @NonNull AccessContext access) {
        List<WidgetFact> facts = new ArrayList<>();
        facts.add(WidgetFact.of(access.text(words("from")), visit.get(SshTrapVisitModel.ADDRESS)));
        if (visit.get(SshTrapVisitModel.BANNED_SINCE) != null) {
            facts.add(fact(access, "blocked_since", words("moment").withArg("at", visit.get(SshTrapVisitModel.BANNED_SINCE))));
        }
        facts.add(WidgetFact.of(access.text(words("as")), visit.get(SshTrapVisitModel.NAME)));
        facts.add(WidgetFact.of(access.text(words("tries_before")), String.valueOf(visit.get(SshTrapVisitModel.TRIES))));
        facts.add(WidgetFact.of(access.text(words("trap_client")), visit.get(SshTrapVisitModel.CLIENT)));
        facts.add(fact(access, "stayed", stayed(visit)));
        facts.add(fact(access, "did", did(visit)));
        if (visit.get(SshTrapVisitModel.BY_HAND)) {
            facts.add(fact(access, "typing", words("by_hand")));
        }
        return new WidgetTree(List.of(CardWidget.ofFacts(words("who"), facts)));
    }

    private static @NonNull WidgetFact fact(@NonNull AccessContext access, @NonNull String label, @NonNull Microcopy said) {
        return WidgetFact.of(access.text(words(label)), access.text(said));
    }

    /** Under the list: how the trap stands, what it was made of, and the way to what was tried and to its switch. */
    private static @NonNull WidgetTree standing(@NonNull ListScope scope) {
        AccessContext access = scope.accessContext();
        List<WidgetFact> facts = new ArrayList<>();
        facts.add(fact(access, "standing", standingWords()));
        Instant made = SshTrap.madeAt();
        if (made != null) {
            facts.add(fact(access, "made", words("moment").withArg("at", made)));
        }
        facts.add(fact(access, "passwords", words(HohenheimSettings.isOn(HohenheimSettings.SshTrap.KEEP_PASSWORDS)
            ? "passwords_kept" : "passwords_not_kept")));
        List<Microcopy> tried = new ArrayList<>();
        long names = Models.get(SshTrapTryModel.class).find().count();
        tried.add(words("names_tried").withArg("count", names));
        long ours = Models.get(SshTrapTryModel.class).find().where(SshTrapTryModel.OURS.isNotNull()).count();
        if (ours > 0) {
            tried.add(words("names_ours").withArg("count", ours));
        }
        return new WidgetTree(List.of(
            AdminDashboard.section(CardWidget.withLink(CardWidget.ofFacts(words("card"), facts), words("change"),
                CmsRoutes.settingsAnchor(HohenheimSlugs.ADMIN, SettingsPage.DEFAULT_SLUG,
                    HohenheimSettingsSections.BLOCKING.anchorOf(HohenheimSettings.SshTrap.GROUP)).toUrl(), "gear")),
            AdminDashboard.section(CardWidget.withLink(CardWidget.ofFacts(words("tries_plural"),
                List.of(fact(access, "tried_until_now", Microcopy.sentences(tried)))), words("tries_open"),
                CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_TRAP_TRIES).toUrl(), "key"))));
    }

    static @NonNull Microcopy standingWords() {
        String why = SshTrap.INSTANCE.why();
        SshTrap.Standing standing = SshTrap.standing();
        Microcopy said = words("stands_" + standing.token());
        Instant since = SshTrap.standingSince();
        said = since == null ? said : said.withArg("at", since);
        return why == null || standing == SshTrap.Standing.ON ? said : Microcopy.sentences(List.of(said, words(why)));
    }

    /** A trap that is switched on and does not stand, and passwords of ours tried there. */
    static void attention(@NonNull List<AttentionItem> items) {
        SshTrap.Standing standing = SshTrap.standing();
        if (standing == SshTrap.Standing.FAILED || standing == SshTrap.Standing.REFUSED) {
            items.add(AttentionItems.item(AttentionSeverity.WARNING, "bug",
                HohenheimMicrocopy.ATTENTION_TITLE.of("ssh_trap_not_standing"), standingWords(),
                CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_TRAP),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_ssh_trap")));
        }
        long ours = Models.get(SshTrapTryModel.class).find().where(SshTrapTryModel.OURS.isNotNull()).count();
        if (ours > 0) {
            items.add(AttentionItems.item(AttentionSeverity.ERROR, "key",
                HohenheimMicrocopy.ATTENTION_TITLE.of("ssh_trap_ours"),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("ssh_trap_ours").withArg("count", ours),
                CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_TRAP_TRIES),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_ssh_trap")));
        }
    }
}
