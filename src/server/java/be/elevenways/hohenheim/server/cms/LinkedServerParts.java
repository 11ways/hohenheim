package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.server.cluster.ServerPeople;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.SeenByCell;
import be.elevenways.hohenheim.SystemWordCell;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.cluster.JoinCodeShown;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.cluster.ServerPeopleCard;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LinkedServerCodeModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.ClusterCodes;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.system.SystemSummary;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.common.routing.ReturnPath;
import be.elevenways.zenit.cms.server.panel.PanelActionOffers;
import be.elevenways.zenit.cms.server.render.action.RowOffer;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.ListScope;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.ResourceHealth;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SecretResult;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.security.SecretDisclosures;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * The Servers list: this server first, then every Hohenheim it is linked to, with Let another Hohenheim manage this
 * server and Add a Hohenheim server as buttons, Check now and Remove on each row, and the card saying who manages
 * this server; a row opens the server's own page (LinkedServerPage).
 *
 * AIDEV-NOTE: a typed store, never a row list: its first row is this server, which no table holds (precedent
 * AppParts). Its columns are the model's own fields (labels, empty-cell words), the name's headed by the record's
 * noun as the board heads it; only the line under the name and the state are the list's own. Apps and Sites are each
 * server's own counts as it last told them (InstallationCounts), this server's read now, never counted from what this
 * server keeps of another. Every action is a placed operation over LinkedServers; the join code is answered once, as
 * a SecretResult the placement parks for the next render of this list alone (core's SecretDisclosures), whose card
 * shows it through plumage's one-time reveal; it is never stored. Administrators only (HohenheimSources.OPERATOR).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LinkedServerParts {

    /** The key of this server's own row; no linked server's id spells it. */
    static final String OWN_KEY = "this";

    /** What the join code just issued is parked under, for the one next render of this list by the same session. */
    private static final String JOIN_CODE_SCOPE = "hohenheim.linked_servers|join_code";

    /** Why the link operations are kept from assistants. */
    private static final String NOT_FOR_ASSISTANTS = "linking servers is an administrator's act on the panel; an"
        + " assistant reads linked servers only once the master's record exists";

    /** The record's noun: the list's label for one server, and the head of the name's column. */
    private static final Microcopy SERVER = HohenheimMicrocopy.LINKED_SERVER.of("linked_server_singular");

    /** The hidden column whose words stand as muted text under a row's name: what that server is to this one. */
    private static final String NOTE_COLUMN = "note";

    /** The hidden column whose word stands beside a row's state: what that server's own system waits for. */
    private static final String SYSTEM_COLUMN = "system";

    /** The column saying to whom alone a kept server is shown; there only while such a row is. */
    private static final String SEEN_COLUMN = "seen_by";

    /**
     * One row of the Servers list.
     *
     * @param key        the linked server's id, or {@link #OWN_KEY} for this server
     * @param name       what the row is called
     * @param state      where it stands: the state in words and why the calls fail, read by the list's state and why
     *                   columns and beside the title on its page
     * @param version    the version it runs, null when it never answered
     * @param lastAnswer when it last answered, null for this server and one never answering
     * @param apps       how many apps that server counts, as it last said; null before it said
     * @param sites      how many sites that server holds, as it last said; null before it said
     * @param link       where its link stands, this server's own row reachable
     * @param system     what its own machine's updates wait for, as it last said; null before it said
     * @param seenBy     to whom alone it is shown, null for a server that is not kept
     * @param machine    the key its own machine's page stands under in Hosts, null while its record is not kept here
     */
    public record ServerRow(@NonNull String key, @NonNull String name, @Nullable Microcopy note,
                            @NonNull RecordHealth state, @Nullable String version, @Nullable Instant lastAnswer,
                            @Nullable Integer apps, @Nullable Integer sites, @NonNull LinkState link,
                            @Nullable SystemSummary system, @Nullable Microcopy seenBy,
                            @Nullable String machine) {

        /** @return whether this is this server's own row */
        public boolean own() {
            return OWN_KEY.equals(this.key);
        }
    }

    static final SubjectType<ServerRow> SUBJECT = SubjectType.of(ServerSight.ROW,
        ServerRow.class, ServerRow::key);

    /** The add form's entry for who the new server is shown to. */
    static final String WHO_SEES = "who_sees";
    static final String ONLY_YOU = "only_you";
    static final String EVERYONE = ServerPeopleCard.EVERYONE;

    private static final FormSpec ADD_FORM = FormSpec.builder()
        .add(StringField.builder("name").required()
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_name")).build())
        .add(StringField.builder("address").required().placeholder("https://")
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_address"))
            .help(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_address_help")).build())
        .add(StringField.builder("join_code").required()
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_join_code"))
            .help(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_join_code_help")).build())
        .add(Select.of(StringField.builder(WHO_SEES).defaultValue(ONLY_YOU)
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_who_sees")).build())
            .options(OptionSource.supplied(() -> List.of(
                FieldOption.of(ONLY_YOU, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_only_you")),
                FieldOption.of(EVERYONE, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_everyone")))))
            .presentation(Select.Presentation.ROWS).clearable(false).build())
        .build();

    /** The add form, one component per form entry as the operation boot check requires. */
    public record AddInput(@Nullable String name, @Nullable String address, @Nullable String join_code,
                           @Nullable String who_sees) {

        /** @return whether the server is opened to everyone whose rights reach it: said, never assumed */
        boolean open() {
            return EVERYONE.equals(this.who_sees);
        }
    }

    /** Links another Hohenheim as one this server manages, with the join code that server issued. */
    public static final Operation<Void, AddInput, String> ADD = Operation.declare(
            HohenheimIds.id("linked_server_add"))
        .happened(OperationSentences.of("linked_server_add"))
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_add"))
        .icon(Icon.of("plus"))
        .noSubject()
        .notForAssistants(NOT_FOR_ASSISTANTS)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(ADD_FORM, AddInput.class, values -> new AddInput(
            values.get("name") instanceof String name ? name : null,
            values.get("address") instanceof String address ? address : null,
            values.get("join_code") instanceof String code ? code : null,
            values.get(WHO_SEES) instanceof String sees ? sees : null)))
        .result(String.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Issues a join code another Hohenheim adds this server with, answered once. */
    public static final Operation<Void, Void, SecretResult<UUID>> OFFER_JOIN = Operation.declare(
            HohenheimIds.id("linked_server_offer_join"))
        .happened(OperationSentences.of("linked_server_offer_join"))
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_offer_join"))
        .icon(Icon.of("key"))
        .noSubject()
        .notForAssistants("it answers a join code once, and an assistant is never sent a secret")
        .gate(HohenheimSources.OPERATOR)
        .result(SecretResult.<UUID>type())
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Asks a linked server who answers at its address now. */
    public static final Operation<ServerRow, Void, String> CHECK = Operation.declare(
            HohenheimIds.id("linked_server_check"))
        .happened(OperationSentences.of("linked_server_check"))
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_check"))
        .icon(Icon.of("rotate"))
        .one(SUBJECT)
        .notForAssistants(NOT_FOR_ASSISTANTS)
        .gate(HohenheimSources.OPERATOR)
        .result(String.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Ends a link: the other server is asked to forget it, and this one forgets it whatever it answers. */
    public static final Operation<ServerRow, Void, String> REMOVE = Operation.declare(
            HohenheimIds.id("linked_server_remove"))
        .happened(OperationSentences.of("linked_server_remove"))
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_remove"))
        .icon(Icon.of("link-slash"))
        .one(SUBJECT)
        .notForAssistants(NOT_FOR_ASSISTANTS)
        .gate(HohenheimSources.OPERATOR)
        .result(String.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** The entries of a change of who sees a server beside {@link #WHO_SEES}: people added, people taken off. */
    static final String ADD_PEOPLE = "add_people";
    static final String REMOVE_PEOPLE = "remove_people";
    static final String CHOSEN = ServerPeopleCard.CHOSEN;

    private static final FormSpec PEOPLE_FORM = withPeople(FormSpec.builder(), false).build();

    /** @param told whether each entry says what it takes: the assistant reads that, a person reads it on the card */
    private static FormSpec.@NonNull Builder withPeople(FormSpec.@NonNull Builder form, boolean told) {
        StringField.Builder whoSees = StringField.builder(WHO_SEES)
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_who_sees"));
        if (told) {
            whoSees.help(HohenheimMicrocopy.HELP.of("linked_people_who_sees"));
        }
        return form.add(Select.of(whoSees.build())
            .options(OptionSource.supplied(() -> List.of(
                FieldOption.of(CHOSEN, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_chosen")),
                FieldOption.of(EVERYONE, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_everyone")))))
            .presentation(Select.Presentation.ROWS).build())
        .add(people(ADD_PEOPLE, told))
        .add(people(REMOVE_PEOPLE, told));
    }

    private static @NonNull ListField<String> people(@NonNull String name, boolean told) {
        ListField.Builder<String> people = ListField.builder(StringField.builder("person").build()).name(name)
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_" + name))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.of(UserModel.MODEL_ID));
        if (told) {
            people.help(HohenheimMicrocopy.HELP.of("linked_people_" + name));
        }
        return people.build();
    }

    /** The input of {@link #PEOPLE}; what is left out stays as it is. */
    public record PeopleInput(@Nullable String who_sees, @NonNull List<String> add_people,
                              @NonNull List<String> remove_people) {
    }

    /** Changes who sees a linked server: the one way, whatever asks it ({@link ServerPeople#change}). */
    public static final Operation<ServerRow, PeopleInput, Boolean> PEOPLE = Operation.declare(
            HohenheimIds.id("linked_server_people"))
        .happened(HohenheimActivityAction.LINKED_SERVER_PERSON_CHANGED.happened())
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_people"))
        .icon(Icon.of("users"))
        .one(SUBJECT)
        .notForAssistants("a linked server has no code: linked_server_people_set names it by its name")
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(PEOPLE_FORM, PeopleInput.class, values -> new PeopleInput(
            values.get(WHO_SEES) instanceof String sees ? sees : null,
            typed(values.get(ADD_PEOPLE)), typed(values.get(REMOVE_PEOPLE)))))
        .result(Boolean.class)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** The entry a linked server is named in where no row of it is pressed: its name, as the Servers list says it. */
    static final String SERVER_NAME = "hohenheim";

    private static final FormSpec NAMED_PEOPLE_FORM = withPeople(FormSpec.builder()
        .add(StringField.builder(SERVER_NAME).required()
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_name"))
            .help(HohenheimMicrocopy.HELP.of("linked_people_name")).build()), true).build();

    /** The input of {@link #SET_PEOPLE}: a linked server by its name, and what {@link #PEOPLE} takes. */
    public record NamedPeopleInput(@Nullable String hohenheim, @Nullable String who_sees,
                                   @NonNull List<String> add_people, @NonNull List<String> remove_people) {
    }

    /** {@link #PEOPLE} for whoever names the server: the assistant's {@code linked_server_people_set}. */
    public static final Operation<Void, NamedPeopleInput, Microcopy> SET_PEOPLE = Operation.declare(
            HohenheimIds.id("linked_server_people_set"))
        .happened(HohenheimActivityAction.LINKED_SERVER_PERSON_CHANGED.happened())
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_people"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("mcp_tool_linked_server_people_set"))
        .icon(Icon.of("users"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(NAMED_PEOPLE_FORM, NamedPeopleInput.class, values -> new NamedPeopleInput(
            values.get(SERVER_NAME) instanceof String name ? name : null,
            values.get(WHO_SEES) instanceof String sees ? sees : null,
            typed(values.get(ADD_PEOPLE)), typed(values.get(REMOVE_PEOPLE)))))
        .result(Microcopy.class)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** What going on with a restored server takes: the mark of the difference its page showed. */
    static final String SEEN = "seen";

    private static final FormSpec GO_ON_FORM = FormSpec.builder()
        .add(StringField.builder(SEEN).required()
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_go_on_seen")).build())
        .build();

    /** The input of {@link #GO_ON}, one component per form entry as the operation boot check requires. */
    public record GoOnInput(@Nullable String seen) {
    }

    /** Goes on with what a server whose database was put back has now: this server's record of it becomes that. */
    public static final Operation<ServerRow, GoOnInput, String> GO_ON = Operation.declare(
            HohenheimIds.id("linked_server_go_on"))
        .happened(OperationSentences.of("linked_server_go_on"))
        .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_go_on"))
        .icon(Icon.of("clock-rotate-left"))
        .one(SUBJECT)
        .notForAssistants(NOT_FOR_ASSISTANTS)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(GO_ON_FORM, GoOnInput.class, values -> new GoOnInput(
            values.get(SEEN) instanceof String seen ? seen : null)))
        .result(String.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.loader(SUBJECT, key -> load(key, ServerSight::byId));
        OperationHandlers.attach(ADD)
            .availability((none, access) -> LinkedServers.whyCannotManage())
            .preflightInput((surface, input) -> LinkedServers.checkAdd(input.name(), input.address()))
            .handle(call -> {
                AddInput input = Objects.requireNonNull(call.input(), "the add form is the input");
                AccessContext adder = call.access();
                if (!input.open() && !ServerSight.mayKeep(adder)) {
                    throw new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "a server is kept to an account itself",
                        HohenheimMicrocopy.VIOLATIONS.of("linked_server_kept_by_person"));
                }
                Row added = LinkedServers.add(input.name(), input.address(), input.join_code(),
                    input.open() ? null : adder);
                return String.valueOf((Object) added.get(LinkedServerModel.NAME));
            });
        OperationHandlers.attach(OFFER_JOIN)
            .availability((none, access) -> LinkedServers.whyCannotOffer())
            .handle(call -> {
                AccessContext access = call.access();
                UUID owner = access == null ? null : access.accountId();
                if (owner == null) {
                    throw new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "a join code is issued to an account");
                }
                LinkedServers.IssuedCode issued = LinkedServers.offerJoin(owner);
                return new SecretResult<>(issued.id(), Secret.of(issued.shown()));
            });
        OperationHandlers.attach(CHECK)
            .applies(row -> !row.own())
            .handle(call -> {
                Row checked = LinkedServers.check(linked(call.subject()));
                return LinkState.of(checked).token();
            });
        OperationHandlers.attach(REMOVE)
            .applies(row -> !row.own())
            .handle(call -> LinkedServers.remove(linked(call.subject())).token());
        OperationHandlers.attach(PEOPLE)
            .applies(row -> !row.own())
            .handle(call -> {
                PeopleInput input = Objects.requireNonNull(call.input(), "the form is the input");
                return changePeople(linked(call.subject()).get(LinkedServerModel.ID),
                    Objects.requireNonNull(call.access(), "the gate asks for somebody"), input);
            });
        OperationHandlers.attach(SET_PEOPLE)
            .handle(call -> {
                NamedPeopleInput input = Objects.requireNonNull(call.input(), "the form is the input");
                AccessContext access = Objects.requireNonNull(call.access(), "the gate asks for somebody");
                UUID server = ServerSight.shown(access).stream()
                    .filter(row -> row.get(LinkedServerModel.NAME).equalsIgnoreCase(String.valueOf(input.hohenheim())
                        .strip()))
                    .map(row -> row.get(LinkedServerModel.ID)).findFirst()
                    .orElseThrow(() -> Violations.ofField(SERVER_NAME, input.hohenheim(),
                        HohenheimMicrocopy.VIOLATIONS.of("linked_server_none_of_name")));
                changePeople(server, access,
                    new PeopleInput(input.who_sees(), input.add_people(), input.remove_people()));
                // Whoever took themselves off is told that much and nothing more of it.
                return ServerSight.byId(server, access) == null
                    ? HohenheimMicrocopy.LINKED_SERVER.of("linked_server_yours_no_more") : ServerPeople.now(server, access);
            });
        // AIDEV-NOTE: never applies(link() == RESTORED): that state is also lost to one unanswered check and to a press
        // that already went on, and what does not apply is answered 404 without a word. goOn asks that server itself.
        OperationHandlers.attach(GO_ON)
            .applies(row -> !row.own())
            .availability((row, access) -> ClusterRecords.whyNotGoOn(linked(row)))
            .handle(call -> {
                Row server = linked(call.subject());
                ClusterRecords.goOn(server.get(LinkedServerModel.ID),
                    Objects.requireNonNullElse(call.input().seen(), ""));
                return String.valueOf((Object) server.get(LinkedServerModel.NAME));
            });
    }

    private LinkedServerParts() {
    }

    private static boolean changePeople(@NonNull UUID server, @NonNull AccessContext actor, @NonNull PeopleInput input) {
        return ServerPeople.change(server, actor,
            input.who_sees() == null ? null : !EVERYONE.equals(input.who_sees()),
            accounts(ADD_PEOPLE, input.add_people()), accounts(REMOVE_PEOPLE, input.remove_people()));
    }

    /** @return the people an entry names, blank ones left out */
    private static @NonNull List<String> typed(@Nullable Object value) {
        return value instanceof List<?> list
            ? list.stream().filter(Objects::nonNull).map(String::valueOf).filter(each -> !each.isBlank()).toList()
            : List.of();
    }

    private static @NonNull List<UUID> accounts(@NonNull String entry, @NonNull List<String> typed) {
        List<UUID> accounts = new ArrayList<>();
        for (String each : typed) {
            UUID account = Uuids.canonicalIgnoringCase(each.strip());
            if (account == null) {
                throw Violations.ofField(entry, each, HohenheimMicrocopy.VIOLATIONS.of("linked_server_no_such_person"));
            }
            accounts.add(account);
        }
        return accounts;
    }

    /** @return the Servers list of the operator panel */
    public static @NonNull PanelResource<ServerRow> admin() {
        TableSpec<ServerRow> table = TableSpec.<ServerRow>builder()
            .column(ColumnSpec.fromField(LinkedServerModel.NAME).label(SERVER).subtext(NOTE_COLUMN).build())
            .column(ColumnSpec.virtual(NOTE_COLUMN, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_note"))
                .hidden().build())
            .column(ResourceHealth.stateColumn(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_state")).toBuilder()
                .subtext(SYSTEM_COLUMN).build())
            .column(ColumnSpec.virtual(SYSTEM_COLUMN, SystemTab.words("system_tab"))
                .renderer(HohenheimTemplateIds.CELL_SYSTEM_WORD).hidden().build())
            .column(ColumnSpec.fromField(LinkedServerModel.BUILD).build())
            .column(ColumnSpec.fromField(LinkedServerModel.LAST_SEEN_AT).build())
            .column(ColumnSpec.fromField(LinkedServerModel.APPS).build())
            .column(ColumnSpec.fromField(LinkedServerModel.SITES).build())
            .column(ColumnSpec.virtual(SEEN_COLUMN, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_seen_by"))
                .renderer(HohenheimTemplateIds.CELL_SEEN_BY).shownWhen(ServerSight::showsKept).build())
            // Check now and Remove side by side in a linked server's row, as on its page.
            .inlineRowActions(2)
            .build();
        return PanelResource.builder(HohenheimIds.id("linked_server"), HohenheimSlugs.SERVERS, SUBJECT)
            // The cluster's own name: a record's trail then names the cluster and its landing once (Servers / Kuifje).
            .label(HohenheimMicrocopy.NAV_CLUSTER.of("servers"))
            .recordLabel(SERVER)
            .icon(Icon.of("server"))
            .navGroup(NavGroup.DEFAULT)
            .navOrder(41)
            .list(ResourceList.store(table, StorePages.inMemory(table, access -> rows(),
                    (row, column) -> values(row).get(column.name())),
                    LiveFeed.of(AccessContext::actsAsPerson, LinkedServerModel.MODEL_ID))
                // Add a Hohenheim server and the join code's button stand beside the cluster's name, before its tabs
                // (board FO119 screen 10), the card's tool line left to what works on the rows; a row keeps Check now
                // and Remove as buttons.
                .chrome(ListChrome.MINIMAL.withVerbInHeader(true).withVerbInClusterHeading(true)
                    .withRowActionKept(true))
                // One place per server: this one has its full page under Hosts; a linked one its page here, whose tabs
                // lead on to what is known of its machine.
                .rowLink((row, request) -> row.own() && row.machine() != null
                    ? CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, row.machine(), RecordOverview.SLUG)
                    : CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.SERVERS, row.key(), RecordOverview.SLUG))
                .widgetsBelow(LinkedServerParts::joinCard)
                .build())
            .reads(ResourceReads.<ServerRow>typed(ServerRow::key)
                .load((key, access) -> load(key, id -> ServerSight.byId(id, access)))
                .values(LinkedServerParts::values)
                .build()
                .title(row -> Microcopy.literalOrNull(row.name())))
            // One verdict for the list's state and why columns and the pill beside a server's name on its page.
            .health(ResourceHealth.<ServerRow>of((row, access) -> row.state()).besideTitle())
            .tabs(ResourceTabs.of(LinkedServerPage.tabs()))
            .actions(List.of(offerJoinAction(), addAction(), checkAction(), removeAction()))
            .build();
    }

    private static @NonNull PanelAction<ServerRow> addAction() {
        return PanelAction.<ServerRow, String>places(ADD, ActionPlacement.HEADER,
                (request, name) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.LINKED_SERVER.of("linked_server_added").withArg("name", name)))
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_add"))
            .icon(Icon.of("plus"))
            .style(ActionStyle.PRIMARY)
            .inlineInHeader(true)
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_add"))
                .confirmLabel(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_add_confirm"))
                .style(ActionStyle.PRIMARY).build())
            .build();
    }

    /**
     * A button beside Add a Hohenheim server, unavailable with its reason on a server that has a master or manages
     * others. The code is parked for the list's next render, which shows it once in the card under the list; without a
     * session to park it with, the one-shot toast carrier stays the fallback, so the administrator still learns it.
     */
    private static @NonNull PanelAction<ServerRow> offerJoinAction() {
        return PanelAction.<ServerRow, SecretResult<UUID>>places(OFFER_JOIN, ActionPlacement.HEADER,
                (request, issued) -> {
                    Conduit conduit = request.request().conduit();
                    if (conduit != null && SecretDisclosures.park(conduit, JOIN_CODE_SCOPE, issued.secret())) {
                        return CmsActionResult.refresh();
                    }
                    Instant until = LinkedServers.codeExpiry(issued.key());
                    return CmsActionResult.refreshWithToast(HohenheimMicrocopy.LINKED_SERVER
                            .of("linked_server_code_issued").withArg("until", until == null ? Instant.EPOCH : until))
                        .withSecretArg("code", issued.secret().reveal());
                })
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_offer_join"))
            .icon(Icon.of("key"))
            .inlineInHeader(true)
            .description(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_offer_join_help"))
            .build();
    }

    private static @NonNull PanelAction<ServerRow> checkAction() {
        return PanelAction.<ServerRow, String>places(CHECK, ActionPlacement.ROW,
                (request, state) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.LINKED_SERVER.of("linked_server_checked")))
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_check"))
            // A server that does not answer is asked again: "Try again", as its things' pages say it (board FO119).
            .dynamicLabel(row -> row.link() == LinkState.NOT_ANSWERING
                ? HohenheimMicrocopy.LINKED_SERVER.of("linked_server_try_again") : null)
            .style(ActionStyle.OUTLINE)
            .icon(Icon.of("rotate"))
            .hiddenWhen(ServerRow::own)
            .build();
    }

    /**
     * The check of one linked server as a page of one of its things offers it: the Servers list's own action, in the
     * page's words.
     *
     * @param key     the linked server's key
     * @param pageUrl the page it returns to
     * @return null when the viewer is offered none
     */
    @SuppressWarnings("unchecked")
    static @Nullable InvokeActionState checkButton(@NonNull PanelRequest request, @NonNull String key,
                                                   @NonNull Microcopy label, @NonNull String pageUrl) {
        List<ServerRow> server = rows().stream().filter(row -> row.key().equals(key)).toList();
        if (server.isEmpty() || !(request.panel().entryBySlug(HohenheimSlugs.SERVERS) instanceof PanelResource<?> list)) {
            return null;
        }
        for (RowOffer offer : PanelActionOffers.rowsForRender(request, (PanelResource<ServerRow>) list, null, server,
                request.access(), ReturnPath.of(pageUrl)).apply(server.getFirst())) {
            InvokeActionState check = offer.invoke();
            if (check != null && CHECK.id().equals(check.id())) {
                return new InvokeActionState(check.id(), label, Icon.NONE, ActionStyle.DEFAULT, check.target(),
                    check.confirmation(), check.description(), check.disabledReason(), check.menuGroup(),
                    check.repeats());
            }
        }
        return null;
    }

    /**
     * Stands beside Check now, in the row and on the server's page, as a routine verb: ending a link deletes no app,
     * site or other record on either server, and its confirmation still warns of what it ends.
     */
    private static @NonNull PanelAction<ServerRow> removeAction() {
        return PanelAction.<ServerRow, String>places(REMOVE, ActionPlacement.ROW,
                (request, outcome) -> {
                    // A token this build does not declare is said as the cautious outcome: the link may stand there.
                    LinkedServers.Removal removal = Objects.requireNonNullElse(
                        LinkedServers.Removal.byToken(outcome), LinkedServers.Removal.KEPT_THERE);
                    return CmsActionResult.refreshWithToast(removal.message(request.subject().name()));
                })
            .label(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_remove"))
            .icon(Icon.of("link-slash"))
            .style(ActionStyle.OUTLINE)
            .inDestructiveTail(false)
            .hiddenWhen(ServerRow::own)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_remove"),
                HohenheimMicrocopy.LINKED_SERVER.of("linked_server_remove_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** @return this server's row, then every linked server's */
    static @NonNull List<ServerRow> rows() {
        List<ServerRow> rows = new ArrayList<>();
        rows.add(ownRow());
        Map<String, Machine> told = machinesTold();
        List<Row> shown = ServerSight.shown();
        Map<UUID, Microcopy> seenBy = ServerPeople.seenBy(shown, ExecutionIdentity.currentCaller());
        for (Row linked : shown) {
            rows.add(rowOf(linked, told, seenBy));
        }
        return rows;
    }

    /** @return this server's own row, its counts read as it tells them to the servers it is linked to */
    private static @NonNull ServerRow ownRow() {
        InstallationCounts counts = InstallationCounts.read();
        Row own = Models.get(HostModel.class).findById(HostModel.localHostId());
        return new ServerRow(OWN_KEY, LinkedServers.ownName(),
            HohenheimMicrocopy.LINKED_SERVER.of("linked_server_this_server"), LinkState.ownVerdict(),
            LinkedServers.ownVersion(), null,
            counts.apps(), counts.sites(), LinkState.REACHABLE, own == null ? null : SystemSummary.of(own),
            null, own == null ? null : String.valueOf((Object) own.get(HostModel.ID)));
    }

    /** A linked server's own machine: its key under Hosts, and what it last told of its updates. */
    private record Machine(@NonNull String key, @Nullable SystemSummary system) {
    }

    /** @return each linked server's own machine as it last told it, by that server's key, read at once for all */
    private static @NonNull Map<String, Machine> machinesTold() {
        Map<String, Machine> told = new HashMap<>();
        for (KeptRow kept : ClusterLists.rows(Models.get(HostModel.class), HostModel.MODEL_ID)) {
            if (ServerMachines.LOCAL.equals(ServerMachines.keyOf(kept))) {
                told.put(kept.peer(), new Machine(kept.listKey(), kept.readable() ? SystemSummary.of(kept) : null));
            }
        }
        return told;
    }

    private static @NonNull ServerRow rowOf(@NonNull Row linked, @NonNull Map<String, Machine> told,
                                            @NonNull Map<UUID, Microcopy> seenBy) {
        Machine machine = told.get(ClusterRecords.peerKey(linked));
        return new ServerRow(String.valueOf((Object) linked.get(LinkedServerModel.ID)),
            String.valueOf((Object) linked.get(LinkedServerModel.NAME)),
            LinkedServers.roleOf(linked) == LinkRole.MANAGED_BY
                ? HohenheimMicrocopy.LINKED_SERVER.of("linked_server_manages_this") : null,
            LinkState.verdict(linked), linked.get(LinkedServerModel.BUILD),
            linked.get(LinkedServerModel.LAST_SEEN_AT), linked.get(LinkedServerModel.APPS),
            linked.get(LinkedServerModel.SITES), LinkState.of(linked),
            machine == null ? null : machine.system(), seenBy.get(linked.get(LinkedServerModel.ID)),
            machine == null ? null : machine.key());
    }

    /**
     * @param sight reads a linked server as its reader is shown it ({@link ServerSight#byId})
     * @return the row of this key, null for no such server and, the same, for one the reader is not shown
     */
    private static @Nullable ServerRow load(@NonNull String key, @NonNull Function<UUID, @Nullable Row> sight) {
        if (OWN_KEY.equals(key)) {
            return ownRow();
        }
        UUID id = Uuids.canonical(key);
        Row linked = id == null ? null : sight.apply(id);
        return linked == null ? null : rowOf(linked, machinesTold(),
            ServerPeople.seenBy(List.of(linked), ExecutionIdentity.currentCaller()));
    }

    /** @return the linked server a row names, read again */
    private static @NonNull Row linked(@NonNull ServerRow row) {
        Row linked = row.own() ? null : ServerSight.byId(UUID.fromString(row.key()));
        if (linked == null) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no such linked server");
        }
        return linked;
    }

    private static @NonNull Map<String, Object> values(@NonNull ServerRow row) {
        Map<String, Object> values = new HashMap<>();
        values.put(LinkedServerModel.NAME.getName(), row.name());
        values.put(NOTE_COLUMN, row.note());
        values.put(SYSTEM_COLUMN, systemWord(row));
        values.put(SEEN_COLUMN, row.seenBy() == null ? null : new SeenByCell(row.seenBy()));
        values.put(LinkedServerModel.BUILD.getName(), row.version());
        values.put(LinkedServerModel.LAST_SEEN_AT.getName(), row.lastAnswer());
        values.put(LinkedServerModel.APPS.getName(), row.apps());
        values.put(LinkedServerModel.SITES.getName(), row.sites());
        return values;
    }

    /**
     * @return the one word for a server that waits: a restart under way or a reading after one first, then a restart
     *         that is needed, else its security updates; null for no other
     */
    private static @Nullable SystemWordCell systemWord(@NonNull ServerRow row) {
        SystemSummary system = row.system();
        String url = row.machine() == null ? null : CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS,
            row.machine(), HohenheimSlugs.Tab.SYSTEM).toUrl();
        if (system != null && (system.restarting() != null || system.rereading())) {
            return new SystemWordCell("rotate", SystemTab.words(system.restarting() != null ? "list_restarting"
                : "list_rereading"), url);
        }
        if (system != null && system.restart()) {
            return new SystemWordCell("power-off", SystemTab.words("list_restart"), url);
        }
        return system == null || system.security() == 0 ? null : new SystemWordCell("shield-halved",
            SystemTab.words("list_security").withArg("count", system.security()), url);
    }

    /**
     * The card under the list, on a server that can get a master or has one: who manages it since when, the join code
     * just issued (shown this once, with how many things here get a new code when it joins), or the one the viewer has
     * waiting.
     */
    private static @NonNull WidgetTree joinCard(@NonNull ListScope scope) {
        Microcopy title = HohenheimMicrocopy.LINKED_SERVER.of("linked_server_offer_join");
        Row master = LinkedServers.master();
        if (master != null) {
            String name = String.valueOf((Object) master.get(LinkedServerModel.NAME));
            if (master.get(LinkedServerModel.CONFIRMED_AT) == null) {
                return card(title, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_joining_from")
                    .withArg("name", name));
            }
            Instant since = Objects.requireNonNullElse(master.get(LinkedServerModel.CREATED_AT), Instant.EPOCH);
            return card(title, HohenheimMicrocopy.LINKED_SERVER.of("linked_server_managed_from")
                .withArg("name", name).withArg("since", since));
        }
        if (LinkedServers.whyCannotOffer() != null) {
            return WidgetTree.empty();
        }
        AccessContext access = scope.accessContext();
        UUID viewer = access.accountId();
        Row waiting = viewer == null ? null : LinkedServers.waitingCode(viewer);
        Conduit conduit = access.conduit();
        Secret issued = conduit == null ? null : SecretDisclosures.claim(conduit, JOIN_CODE_SCOPE);
        if (issued != null && waiting != null) {
            WidgetInstance shown = new WidgetInstance(HohenheimWidgets.JOIN_CODE.id(), Map.of())
                .withData(new JoinCodeShown(issued.reveal(), waiting.get(LinkedServerCodeModel.EXPIRES_AT),
                    ClusterCodes.renumberedAtJoin()));
            WidgetInstance card = CardWidget.of(title, new WidgetTree(List.of(shown)));
            return new WidgetTree(List.of(AdminDashboard.section(card)));
        }
        return card(title, waiting == null ? HohenheimMicrocopy.LINKED_SERVER.of("linked_server_not_managed")
            : HohenheimMicrocopy.LINKED_SERVER.of("linked_server_code_waiting")
                .withArg("until", waiting.get(LinkedServerCodeModel.EXPIRES_AT)));
    }

    private static @NonNull WidgetTree card(@NonNull Microcopy title, @NonNull Microcopy lead) {
        WidgetInstance card = new WidgetInstance(CardWidget.ID, Map.of("title", title, "lead", lead),
            new WidgetTree(List.of()));
        return new WidgetTree(List.of(AdminDashboard.section(card)));
    }
}
