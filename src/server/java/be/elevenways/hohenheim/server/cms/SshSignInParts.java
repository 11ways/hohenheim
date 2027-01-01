package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.SshFound;
import be.elevenways.hohenheim.server.HohenheimAi;
import be.elevenways.hohenheim.server.security.SshChecks;
import be.elevenways.hohenheim.server.security.SshWorkKinds;
import be.elevenways.protoblast.common.value.Money;
import be.elevenways.zenit.ai.server.usage.AiUsage;
import java.util.Objects;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.builtin.AlertVariant;
import be.elevenways.zenit.widget.common.builtin.AlertWidget;
import be.elevenways.zenit.widget.common.data.NoticeData;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.host.SshKeys;
import be.elevenways.hohenheim.server.host.SshRecording.Standing;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.SshRecords;
import be.elevenways.hohenheim.server.security.SshSignIns;
import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.CellMapper;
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
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.ui.Regions;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Who signed in over SSH, on this server and on every linked server whose recording is kept here, and what was started
 * after it. Read only.
 *
 * AIDEV-NOTE: the rows of a server kept to chosen people are in the scope of those people alone ({@link ServerSight}),
 * and a sign-in's programs are reached through the sign-in, under the same scope.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshSignInParts {

    private static final String SERVER = "server";
    private static final String TIMES = "times_line";
    private static final String KEY = "key_line";
    private static final String KEY_SHORT = "key_short";
    private static final String PLACE = "place";
    private static final String STARTED = "started_line";
    private static final String OFTEN = "often";
    private static final String AT = "at";
    private static final String CHECK = "check_line";
    private static final String CHECK_MORE = "check_more";

    /** The sign-ins, and what was started in them, of the servers their reader is shown. */
    static final RowScope SIGN_INS = RowScope.within(HohenheimIds.id("shown_ssh_sign_ins"), SshSignInParts::shownSignIns);
    static final RowScope PROGRAMS = RowScope.within(HohenheimIds.id("shown_ssh_programs"), SshSignInParts::shownPrograms);

    private static final SubjectType<Row> SUBJECT = SubjectType.record(SshSignInModel.REF);

    /**
     * A person says that what a model found in a sign-in is fine.
     *
     * AIDEV-NOTE: a person's alone, never an assistant's: an assistant signs in with the same keys as the person it works
     * for, and would clear its own work.
     */
    public static final Operation<Row, Void, Void> FINE = Operation.declare(HohenheimIds.id("ssh_sign_in_fine"))
        .happened(OperationSentences.of("ssh_sign_in_fine"))
        .label(words("check_fine"))
        .icon(Icon.of("check"))
        .one(SUBJECT)
        .notForAssistants("an assistant signs in over SSH with the keys of the person it works for, and would say of its"
            + " own work that it was fine")
        .gate(OperationGate.open())
        .command(OperationCommand.perSubject())
        .register();

    static {
        OperationHandlers.attach(FINE)
            .applies(SshSignInParts::mayBeCalledFine)
            .handle(call -> {
                SshChecks.saidFine(call.subject().get(SshSignInModel.ID),
                    Objects.requireNonNull(call.access(), "a person says it").principal().displayName());
                return null;
            });
    }

    private SshSignInParts() {
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SSH_SIGN_IN.of(key);
    }

    /** @return the servers whose copies the reader is shown, and this one */
    public static @NonNull Criteria shownSignIns() {
        List<UUID> shown = shownServers();
        return shown.isEmpty() ? SshSignInModel.SERVER_ID.isNull()
            : Criteria.or(SshSignInModel.SERVER_ID.isNull(), SshSignInModel.SERVER_ID.in(shown));
    }

    public static @NonNull Criteria shownPrograms() {
        List<UUID> shown = shownServers();
        return shown.isEmpty() ? SshProgramModel.SERVER_ID.isNull()
            : Criteria.or(SshProgramModel.SERVER_ID.isNull(), SshProgramModel.SERVER_ID.in(shown));
    }

    private static @NonNull List<UUID> shownServers() {
        return ServerSight.shown().stream().map(server -> server.get(LinkedServerModel.ID)).toList();
    }

    /** @return the list of every sign-in */
    public static @NonNull PanelResource<Row> admin() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SshSignInModel.SIGNED_IN_AT).dateStyle(ColumnSpec.DateStyle.ABSOLUTE)
                .subtext(TIMES).build())
            .column(ColumnSpec.virtual(TIMES, words("ssh_times")).hidden().build())
            .column(ColumnSpec.virtual(SERVER, words("ssh_server")).build())
            .column(ColumnSpec.fromField(SshSignInModel.ACCOUNT).filterable().build())
            .column(ColumnSpec.virtual(KEY, words("ssh_way")).subtext(KEY_SHORT).build())
            .column(ColumnSpec.virtual(KEY_SHORT, words("ssh_way")).hidden().build())
            .column(ColumnSpec.fromField(SshSignInModel.ADDRESS).filterable().subtext(PLACE).build())
            .column(ColumnSpec.virtual(PLACE, words("ssh_from")).hidden().build())
            .column(ColumnSpec.virtual(STARTED, words("ssh_started")).build())
            .column(ColumnSpec.virtual(CHECK, words("ssh_check")).subtext(CHECK_MORE).build())
            .column(ColumnSpec.virtual(CHECK_MORE, words("ssh_check")).hidden().build())
            .column(ColumnSpec.fromField(SshSignInModel.FOUND).filterable().hidden().build())
            .defaultSort(SortSpec.desc(SshSignInModel.SIGNED_IN_AT.getName()))
            .build();
        return PanelResource.builder(HohenheimIds.id("ssh_sign_in"), HohenheimSlugs.SSH_SIGN_INS,
                SUBJECT)
            .label(words("ssh_plural"))
            .recordLabel(words("ssh_singular"))
            .description(words("ssh_nav_hint"))
            .icon(Icon.of("terminal"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .navOrder(41)
            .scope(SIGN_INS)
            .reads(ResourceReads.rows().pageBatch((rows, access) -> cells(rows)).titles(SshSignInParts::titles))
            .list(ResourceList.rows(table).chrome(CmsSupport.FILTERABLE_LIST).facets().ruleFilters()
                .search(SshSignInModel.ACCOUNT, SshSignInModel.ADDRESS, SshSignInModel.KEY_NAME, SshSignInModel.WAY)
                .rowLinkToTab(HohenheimSlugs.SSH_PROGRAMS).widgetsBelow(SshSignInParts::whereKept).build())
            .actions(List.of(PanelAction.<Row, Void>places(FINE, ActionPlacement.ROW, (request, result) ->
                    CmsActionResult.refreshWithToast(words("check_called_fine")))
                .label(words("check_fine")).description(words("check_fine_hint")).icon(Icon.of("check"))
                .confirmation(ConfirmationSpec.of(words("check_fine_title"), words("check_fine"),
                    words("check_fine_hint"), ActionStyle.DEFAULT))
                .build(),
                PanelAction.<Row>link(HohenheimIds.id("ssh_sign_in_block"), ActionPlacement.ROW)
                .label(words("ssh_block")).icon(Icon.of("ban")).style(ActionStyle.DESTRUCTIVE)
                .route((row, request) -> BanParts.blockTarget(row.get(SshSignInModel.ADDRESS), request.access().text(
                    HohenheimMicrocopy.ALERT.of("ssh_sign_in_block_reason").withArg("account", row.get(SshSignInModel.ACCOUNT)))))
                .shownWhen((row, access) -> !row.get(SshSignInModel.ADDRESS).isEmpty()
                    && BanService.INSTANCE.refusalOf(row.get(SshSignInModel.ADDRESS), BanScope.EVERYTHING) == null)
                .build()))
            .tabs(ResourceTabs.<Row>of(List.of(ChildList.<Row>of(programs()).icon(Icon.of("terminal"))
                .widgets(SshSignInParts::facts))))
            .build();
    }

    /** @return what was started, the list under a sign-in */
    public static @NonNull PanelResource<Row> programs() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            // To the second: what followed what is the point of the list.
            .column(ColumnSpec.virtual(AT, words("ssh_at")).build())
            .column(ColumnSpec.fromField(SshProgramModel.FIRST_AT).hidden().build())
            .column(ColumnSpec.fromField(SshProgramModel.RAN_AS).build())
            .column(ColumnSpec.fromField(SshProgramModel.COMMAND).fills().wraps().subtext(OFTEN).build())
            .column(ColumnSpec.virtual(OFTEN, words("ssh_times")).hidden().build())
            .defaultSort(SortSpec.asc(SshProgramModel.FIRST_AT.getName()))
            .build();
        return PanelResource.builder(HohenheimIds.id("ssh_program"), HohenheimSlugs.SSH_PROGRAMS,
                SubjectType.record(SshProgramModel.REF))
            .label(words("ssh_what_started"))
            .recordLabel(words("ssh_program"))
            .icon(Icon.of("terminal"))
            .navGroup(HohenheimPanel.SECURITY_GROUP)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.SSH_SIGN_INS, SshProgramModel.SIGN_IN_ID).tab(HohenheimSlugs.SSH_PROGRAMS))
            .scope(PROGRAMS)
            .reads(ResourceReads.rows().mapCells(SshSignInParts::programCell)
                .title(program -> words("ssh_program_title").withArg("at", program.get(SshProgramModel.FIRST_AT))))
            .form(ResourceForm.<Row>of(FormSpec.builder().add(SshProgramModel.COMMAND).add(SshProgramModel.RAN_AS)
                .add(SshProgramModel.FIRST_AT).add(SshProgramModel.LAST_AT).add(SshProgramModel.TIMES).build()).build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(SshProgramModel.COMMAND)
                .emptyDescription(words("ssh_nothing_started")).build())
            .tabs(ResourceTabs.<Row>none())
            .build();
    }

    private static @Nullable Object programCell(@NonNull Row program, @NonNull ColumnSpec column) {
        if (column.name().equals(AT)) {
            return CmsSupport.resolvedText(words("ssh_at_second").withArg("at", program.get(SshProgramModel.FIRST_AT)));
        }
        String kind = program.get(SshProgramModel.KIND);
        boolean file = SshRecords.Kind.WAY_IN.token().equals(kind) || SshRecords.Kind.STARTS.token().equals(kind);
        if (column.name().equals(SshProgramModel.COMMAND.getName())) {
            return SshRecords.Kind.SWITCHED.token().equals(kind) ? CmsSupport.resolvedText(words("ssh_switched"))
                : file ? CmsSupport.resolvedText(words("ssh_file_changed").withArg("path", program.get(SshProgramModel.COMMAND)))
                : null;
        }
        if (!column.name().equals(OFTEN)) {
            return null;
        }
        List<Microcopy> said = new ArrayList<>();
        if (file) {
            said.add(words(SshRecords.Kind.STARTS.token().equals(kind) ? "ssh_file_starts" : "ssh_file_way_in"));
        }
        if (program.get(SshProgramModel.TIMES) > 1) {
            said.add(words("ssh_often").withArg("times", program.get(SshProgramModel.TIMES))
                .withArg("last", program.get(SshProgramModel.LAST_AT)));
        }
        if (Boolean.TRUE.equals(program.get(SshProgramModel.POINTS))) {
            said.add(words("check_points"));
        }
        return said.isEmpty() ? "" : CmsSupport.resolvedText(Microcopy.sentences(said));
    }

    private static boolean mayBeCalledFine(@NonNull Row signIn) {
        SshFound found = SshFound.of(signIn.get(SshSignInModel.FOUND));
        return found != null && !found.good() && signIn.get(SshSignInModel.SAID_FINE_AT) == null;
    }

    /**
     * What the check made of a sign-in, in a few words.
     *
     * AIDEV-NOTE: "fine" is said of what was looked at whole: while something waits it is not checked yet, and what was
     * left unseen made it unknown where it was stored (SshChecks.leftUnseen).
     *
     * @return null where there is no check to speak of: nothing was recorded, or it was not on
     */
    private static @Nullable Microcopy checkWords(@NonNull Row signIn) {
        SshFound found = SshFound.of(signIn.get(SshSignInModel.FOUND));
        boolean waits = signIn.get(SshSignInModel.UNCHECKED_SINCE) != null;
        if (signIn.get(SshSignInModel.SAID_FINE_AT) != null) {
            return words("check_by_person").withArg("who", signIn.get(SshSignInModel.SAID_FINE_BY));
        }
        if (found == null || found.good()) {
            return waits ? words("check_waits") : found == null ? null : SshFound.FINE.label();
        }
        SshWorkKinds.Kind kind = SshWorkKinds.of(signIn.get(SshSignInModel.FOUND_KIND));
        return kind == null ? found.label() : words("check_with_kind").withArg("found", found.label())
            .withArg("what", kind.shortly());
    }

    private static @NonNull Microcopy sureWords(@NonNull Row signIn) {
        Integer sure = signIn.get(SshSignInModel.FOUND_SURE);
        SshFound found = SshFound.of(signIn.get(SshSignInModel.FOUND));
        return sure == null || found == null || found.good() ? Microcopy.literal("") : words("check_sure_short").withArg("sure", sure);
    }

    /** @return the band over a sign-in in which something was found, null for none */
    private static @Nullable WidgetInstance band(@NonNull Row signIn, @NonNull AccessContext access) {
        SshFound found = SshFound.of(signIn.get(SshSignInModel.FOUND));
        Microcopy reason = SshChecks.reason(signIn);
        if (found == null || reason == null || signIn.get(SshSignInModel.SAID_FINE_AT) != null) {
            return null;
        }
        List<Microcopy> said = new ArrayList<>(List.of(reason));
        if (signIn.get(SshSignInModel.FOUND_SURE) != null) {
            said.add(words("check_sure").withArg("sure", signIn.get(SshSignInModel.FOUND_SURE)));
        }
        said.add(signIn.get(SshSignInModel.FOUND_TOLD_AT) != null
            ? words("check_told").withArg("at", signIn.get(SshSignInModel.FOUND_TOLD_AT)) : words("check_not_told"));
        AlertVariant variant = found == SshFound.ALARM ? AlertVariant.DESTRUCTIVE
            : found == SshFound.LOOK ? AlertVariant.WARNING : AlertVariant.INFO;
        return new WidgetInstance(AlertWidget.ID, Map.of("variant", variant.token())).withData(NoticeData.of(
            access.text(Objects.requireNonNull(checkWords(signIn), "something was found")), access.text(Microcopy.sentences(said))));
    }

    /** AIDEV-NOTE: the names are read once for all rows, never a row's own read. */
    private static @NonNull List<@Nullable Microcopy> titles(@NonNull List<Row> signIns) {
        Map<UUID, String> names = shownNames();
        List<@Nullable Microcopy> titles = new ArrayList<>();
        for (Row signIn : signIns) {
            titles.add(words("ssh_title").withArg("account", accountOf(signIn)).withArg("server", serverOf(signIn, names))
                .withArg("at", signIn.get(SshSignInModel.SIGNED_IN_AT)));
        }
        return titles;
    }

    private static @NonNull Microcopy accountOf(@NonNull Row signIn) {
        return signIn.get(SshSignInModel.ACCOUNT).isEmpty() ? words("ssh_unknown")
            : Microcopy.literal(signIn.get(SshSignInModel.ACCOUNT));
    }

    private static @NonNull Map<UUID, String> shownNames() {
        Map<UUID, String> names = new HashMap<>();
        ServerSight.shown().forEach(server -> names.put(server.get(LinkedServerModel.ID), server.get(LinkedServerModel.NAME)));
        return names;
    }

    private static @NonNull String serverOf(@NonNull Row signIn, @NonNull Map<UUID, String> names) {
        UUID server = signIn.get(SshSignInModel.SERVER_ID);
        return server == null ? LinkedServers.ownName() : names.getOrDefault(server, "");
    }

    private static @NonNull CellMapper<Row> cells(@NonNull List<Row> rows) {
        Map<UUID, String> names = shownNames();
        return (signIn, column) -> switch (column.name()) {
            case SERVER -> serverOf(signIn, names);
            case TIMES -> signIn.get(SshSignInModel.TIMES) < 2 ? "" : CmsSupport.resolvedText(words("ssh_times_line")
                .withArg("times", signIn.get(SshSignInModel.TIMES)));
            case KEY -> CmsSupport.resolvedText(keyWords(signIn));
            case KEY_SHORT -> CmsSupport.resolvedText(keyLine(signIn));
            case PLACE -> CmsSupport.resolvedText(placeLine(signIn));
            case STARTED -> CmsSupport.resolvedText(startedWords(signIn));
            case CHECK -> checkWords(signIn) instanceof Microcopy said ? CmsSupport.resolvedText(said) : "";
            case CHECK_MORE -> CmsSupport.resolvedText(sureWords(signIn));
            default -> null;
        };
    }

    private static boolean isNew(@NonNull Row signIn, @NonNull String what) {
        return List.of(signIn.get(SshSignInModel.NEWS).split(",")).contains(what);
    }

    private static @NonNull Microcopy keyWords(@NonNull Row signIn) {
        String way = signIn.get(SshSignInModel.WAY);
        String name = signIn.get(SshSignInModel.KEY_NAME);
        return way.isEmpty() ? words("ssh_unknown") : name != null ? Microcopy.literal(name)
            : words(way.startsWith("SHA256:") ? "ssh_no_name" : "ssh_other_way");
    }

    private static @NonNull Microcopy keyLine(@NonNull Row signIn) {
        String way = signIn.get(SshSignInModel.WAY);
        return words(isNew(signIn, "key") ? "ssh_key_new" : "ssh_key_known").withArg("key", SshKeys.shortOf(way));
    }

    private static @NonNull Microcopy placeLine(@NonNull Row signIn) {
        String address = signIn.get(SshSignInModel.ADDRESS);
        String name = address.isEmpty() ? null : SshSignIns.nameAt(address);
        String country = address.isEmpty() || name != null ? null : VisitorCountries.INSTANCE.of(address);
        Microcopy place = name != null ? Microcopy.literal(name) : country != null ? Regions.name(country) : null;
        boolean fresh = isNew(signIn, "place");
        return place == null ? fresh ? words("ssh_place_new_unknown") : Microcopy.literal("")
            : words(fresh ? "ssh_place_new" : "ssh_place_known").withArg("place", place);
    }

    private static @NonNull Microcopy startedWords(@NonNull Row signIn) {
        return !Boolean.TRUE.equals(signIn.get(SshSignInModel.RECORDED)) ? words("ssh_not_recorded")
            : words("ssh_count").withArg("count", signIn.get(SshSignInModel.STARTED));
    }

    private static @NonNull WidgetTree facts(@NonNull Row signIn, @NonNull AccessContext access) {
        List<WidgetFact> facts = new ArrayList<>();
        Map<UUID, String> names = shownNames();
        facts.add(fact(access, "ssh_server", Microcopy.literal(serverOf(signIn, names))));
        facts.add(WidgetFact.of(access.text(words("ssh_account")), signIn.get(SshSignInModel.ACCOUNT).isEmpty()
            ? access.text(words("ssh_unknown")) : signIn.get(SshSignInModel.ACCOUNT)));
        facts.add(fact(access, "ssh_way", keyWords(signIn), keyLine(signIn)));
        facts.add(fact(access, "ssh_from", signIn.get(SshSignInModel.ADDRESS).isEmpty() ? words("ssh_unknown")
            : Microcopy.literal(signIn.get(SshSignInModel.ADDRESS)), placeLine(signIn)));
        Instant ended = signIn.get(SshSignInModel.ENDED_AT);
        facts.add(fact(access, "ssh_signed_in", words(ended == null ? "ssh_since" : "ssh_until")
            .withArg("at", signIn.get(SshSignInModel.SIGNED_IN_AT)).withArg("ended", ended)));
        if (signIn.get(SshSignInModel.TIMES) > 1) {
            facts.add(fact(access, "ssh_times", words("ssh_times_line").withArg("times", signIn.get(SshSignInModel.TIMES))));
        }
        boolean recorded = Boolean.TRUE.equals(signIn.get(SshSignInModel.RECORDED));
        facts.add(fact(access, "ssh_started", recorded ? words("ssh_started_facts")
            .withArg("programs", signIn.get(SshSignInModel.STARTED)).withArg("files", signIn.get(SshSignInModel.FILES))
            : words("ssh_not_recorded")));
        if (signIn.get(SshSignInModel.NOT_KEPT) > 0) {
            facts.add(fact(access, "ssh_not_kept", words("ssh_not_kept_facts").withArg("count", signIn.get(SshSignInModel.NOT_KEPT))));
        }
        if (recorded) {
            UUID server = signIn.get(SshSignInModel.SERVER_ID);
            String keeper = server == null ? SshRecords.recorder(null).get(SshRecorderModel.KEPT_ON) : LinkedServers.ownName();
            facts.add(fact(access, "ssh_recorded", words(keeper == null ? "ssh_kept_here_alone" : "ssh_kept_on")
                .withArg("server", serverOf(signIn, names)).withArg("keeper", keeper)));
        }
        if (recorded && checkWords(signIn) instanceof Microcopy said) {
            facts.add(fact(access, "ssh_check", said, sureWords(signIn)));
        }
        List<WidgetInstance> shown = new ArrayList<>();
        if (band(signIn, access) instanceof WidgetInstance band) {
            shown.add(AdminDashboard.section(band));
        }
        shown.add(CardWidget.ofFacts(words("ssh_who"), facts));
        return new WidgetTree(shown);
    }

    private static @NonNull WidgetFact fact(@NonNull AccessContext access, @NonNull String label, @NonNull Microcopy... said) {
        return WidgetFact.of(access.text(words(label)), String.join(" \u00b7 ", Stream.of(said).map(access::text)
            .filter(line -> !line.isBlank()).toList()));
    }

    /** Under the list: where each server's records are kept, how each stands and when it last said anything. */
    private static @NonNull WidgetTree whereKept(@NonNull ListScope scope) {
        AccessContext access = scope.accessContext();
        Map<UUID, String> names = shownNames();
        List<WidgetFact> facts = new ArrayList<>();
        for (Row recorder : Models.get(SshRecorderModel.class).find().all()) {
            UUID server = recorder.get(SshRecorderModel.SERVER_ID);
            if (server != null && !names.containsKey(server)) {
                continue;
            }
            Standing standing = Standing.of(recorder.get(SshRecorderModel.STATE));
            String keeper = server == null ? recorder.get(SshRecorderModel.KEPT_ON) : LinkedServers.ownName();
            List<Microcopy> said = new ArrayList<>();
            said.add(words("stands_" + (standing == null ? Standing.OFF : standing).token()));
            if (standing != null && standing != Standing.OFF && standing != Standing.NONE) {
                said.add(words(keeper == null ? "ssh_copy_nowhere" : "ssh_copy_on").withArg("keeper", keeper));
                if (server != null && recorder.get(SshRecorderModel.HEARD_AT) != null) {
                    said.add(words("ssh_last_word").withArg("at", recorder.get(SshRecorderModel.HEARD_AT)));
                }
            }
            facts.add(WidgetFact.of(server == null ? LinkedServers.ownName() : names.get(server),
                access.text(Microcopy.sentences(said))));
        }
        if (facts.isEmpty()) {
            facts.add(WidgetFact.of(LinkedServers.ownName(), access.text(words("stands_off"))));
        }
        List<WidgetInstance> cards = new ArrayList<>();
        if (looks(access) instanceof WidgetInstance looks) {
            cards.add(AdminDashboard.section(looks));
        }
        cards.add(AdminDashboard.section(CardWidget.withLink(
            CardWidget.ofFacts(words("ssh_where_kept"), facts), words("ssh_change"),
            AttentionCollector.securitySettingsTarget().toUrl(), "gear")));
        return new WidgetTree(cards);
    }

    /**
     * What the looks came to until now, for a person to judge whether they are any good.
     *
     * AIDEV-NOTE: counts over every server a model may look at, those kept to chosen people too: a number names none.
     *
     * @return null while the check is off and never looked at anything
     */
    private static @Nullable WidgetInstance looks(@NonNull AccessContext access) {
        SshChecks.Tally tally = SshChecks.tally();
        if (!SshChecks.on() && tally == null) {
            return null;
        }
        List<WidgetFact> facts = new ArrayList<>();
        SshChecks.Trouble trouble = SshChecks.INSTANCE.trouble();
        boolean tells = HohenheimSettings.isOn(HohenheimSettings.Security.SSH_CHECK_TELLS);
        facts.add(fact(access, "check_state", words(!SshChecks.on() ? "check_off" : trouble != null
            ? "check_trouble_" + trouble.token() : tells ? "check_on" : "check_silent")));
        if (tally != null) {
            facts.add(fact(access, "check_since", words("check_since_at").withArg("at", tally.since())));
            facts.add(fact(access, "check_looks", words("check_counts")
                .withArg("fine", tally.found().get(SshFound.FINE) + tally.found().get(SshFound.USUAL))
                .withArg("look", tally.found().get(SshFound.LOOK)).withArg("alarm", tally.found().get(SshFound.ALARM))
                .withArg("unknown", tally.found().get(SshFound.UNKNOWN))));
            facts.add(fact(access, "check_by_people", words("check_said_fine").withArg("count", tally.saidFine())));
        }
        Money spent = SshChecks.spentToday();
        facts.add(fact(access, "check_cost", words(spent == null ? "check_cost_unknown" : "check_cost_today")
            .withArg("spent", spent == null ? null : AiUsage.shown(spent)).withArg("most", AiUsage.shown(SshChecks.budget()))));
        return CardWidget.withLink(CardWidget.ofFacts(words("check_card"), facts), words("check_models"),
            CmsRoutes.panelIndex(HohenheimAi.SLUG).toUrl(), "wand-magic-sparkles");
    }
}
