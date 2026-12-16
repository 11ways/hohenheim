package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.vpn.NetbirdApi;
import be.elevenways.hohenheim.server.vpn.NetbirdField;
import be.elevenways.hohenheim.server.vpn.NetbirdShape;
import be.elevenways.hohenheim.server.vpn.NetbirdSubject;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.server.vpn.VpnSiteNames;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.JsonValue;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.PlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The VPN as operations: the one stored connection (its save, its test, its read) and, per subject of
 * {@link NetbirdSubject}, its read, its change and its delete through NetBird's API. The Settings tab and the
 * assistant's vpn tools are placements of these, nothing beside them.
 *
 * AIDEV-NOTE: every write is an operator's command run outside a transaction (it reaches NetBird, which no rollback
 * undoes), so the activity log names who changed what in the VPN as for every other write. The token goes in as a
 * {@link Secret} and comes out nowhere. A change sends NetBird's whole request body: the object as it stands, read
 * first, with the given members replaced ({@link NetbirdSubject#changeBody}), as its PUT replaces the whole object.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class VpnOperations {

    /** The argument naming one object by NetBird's id. */
    public static final String ID = "id";

    /** The argument naming the network a resource or router lives in. */
    public static final String IN_NETWORK = "in_network";

    static final StringField REVISION = StringField.builder("connection_revision")
        .label(HohenheimMicrocopy.VPN.of("vpn_connection_revision"))
        .help(HohenheimMicrocopy.VPN.of("vpn_connection_revision_help")).build();

    /** The management server's address. */
    public static final StringField ADDRESS = StringField.builder("address")
        .label(HohenheimMicrocopy.VPN.of("vpn_address"))
        .help(HohenheimMicrocopy.VPN.of("vpn_address_help")).build();

    /** The access token: written, never shown; left out, the stored one stays for the same address. */
    public static final StringField TOKEN = StringField.builder("token").secret()
        .label(HohenheimMicrocopy.VPN.of("vpn_token"))
        .help(HohenheimMicrocopy.VPN.of("vpn_token_help")).build();

    /** The switch sending the devices to Hohenheim for the private names; left out, it keeps its value. */
    public static final BooleanField SEND_PRIVATE_NAMES = BooleanField.builder("send_private_names")
        .label(HohenheimMicrocopy.VPN.of("vpn_send_private_names"))
        .help(HohenheimMicrocopy.VPN.of("vpn_send_private_names_help")).build();

    /** The switch opening ticked networks to the VPN; left out, it keeps its value. */
    public static final BooleanField OPEN_NETWORKS = BooleanField.builder("open_networks")
        .label(HohenheimMicrocopy.VPN.of("vpn_open_networks"))
        .help(HohenheimMicrocopy.VPN.of("vpn_open_networks_help")).build();

    /** The switch sending the devices to Hohenheim for the sites' names; left out, it keeps its value. */
    public static final BooleanField SEND_SITE_NAMES = BooleanField.builder("send_site_names")
        .label(HohenheimMicrocopy.VPN.of("vpn_send_site_names"))
        .help(HohenheimMicrocopy.VPN.of("vpn_send_site_names_help")).build();

    /** The switch routing a server's local network into the VPN; left out, it keeps its value. */
    public static final BooleanField LAN_ROUTE = BooleanField.builder("lan_route")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_route"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_route_help")).build();

    /** The server routing its local network into the VPN, by name; left out, it stays as it is. */
    public static final StringField LAN_SERVER = StringField.builder("lan_server")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_server"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_server_help")).build();

    /** The ranges it routes; empty with a server given, its own local network. */
    public static final StringField LAN_RANGES = StringField.builder("lan_ranges")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_ranges"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_ranges_help")).build();

    /** The VPN's groups that may reach them, by name; empty with a server given, none yet. */
    public static final StringField LAN_GROUPS = StringField.builder("lan_groups")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_groups"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_groups_help")).build();

    /** The name of the network Hohenheim keeps in the VPN for it; left out, it stays, empty, one made of the server's. */
    public static final StringField LAN_NAME = StringField.builder("lan_name")
        .label(HohenheimMicrocopy.VPN.of("vpn_lan_name"))
        .help(HohenheimMicrocopy.VPN.of("vpn_lan_name_help")).build();

    /**
     * The connection as the pipeline coerced it.
     *
     * @param address          the address given
     * @param token            the token given, null to keep the stored one
     * @param sendPrivateNames the switch given, null to keep it
     * @param openNetworks     the switch opening networks given, null to keep it
     * @param lanRoute         whether a server routes its local network into the VPN, null to keep it
     * @param lanServer        the server routing its local network into the VPN by name, or null to keep it
     * @param lanRanges        the ranges it routes, null to keep them (or, with a server given, its own network)
     * @param lanGroups        the VPN's groups that may reach them, null to keep them (or, with a server given, none)
     * @param lanName          the name of its network in the VPN, null to keep it (empty: one made of the server's)
     * @param sendSiteNames    the switch sending the sites' names given, null to keep it
     * @param revision         the settings the panel drew beside those choices
     */
    public record ConnectionInput(@Nullable String address, @Nullable Secret token,
                                  @Nullable Boolean sendPrivateNames, @Nullable Boolean openNetworks,
                                  @Nullable Boolean lanRoute, @Nullable String lanServer, @Nullable String lanRanges,
                                  @Nullable String lanGroups, @Nullable Boolean sendSiteNames, @Nullable String revision,
                                  @Nullable String lanName) {

        /** @return the routing server's choice, null when none of its five was given */
        public VpnLanRoute.@Nullable Choice lan() {
            return this.lanRoute == null && this.lanServer == null && this.lanRanges == null && this.lanGroups == null
                && this.lanName == null ? null
                : new VpnLanRoute.Choice(this.lanRoute, this.lanServer, this.lanRanges, this.lanGroups, this.lanName);
        }
    }

    /**
     * What a read found: its heading, what Hohenheim says about it, and NetBird's facts as NetBird names them.
     *
     * @param heading what was read, in words
     * @param notes   further sentences, the stored connection's state
     * @param lines   one fact or one object per line
     */
    public record VpnRead(@NonNull Microcopy heading, @NonNull List<Microcopy> notes, @NonNull List<String> lines) {

        public VpnRead(@NonNull Microcopy heading, @NonNull List<String> lines) {
            this(heading, List.of(), lines);
        }
    }

    /** Saves the one connection after the VPN answered and accepted the token. */
    public static final Operation<Void, ConnectionInput, Microcopy> CONNECTION_SET =
        Operation.declare(HohenheimIds.id("vpn_connection_set"))
            .happened(OperationSentences.of("vpn_connection_set"))
            .label(HohenheimMicrocopy.VPN.of("vpn_save"))
            .description(HohenheimMicrocopy.VPN.of("vpn_save_description"))
            .icon(Icon.of("network-wired"))
            .noSubject()
            .noun(VpnConnectionModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(Plain.of(ADDRESS)).add(Plain.of(TOKEN))
                    .add(Plain.of(REVISION))
                    .add(Plain.of(SEND_PRIVATE_NAMES)).add(Plain.of(OPEN_NETWORKS)).add(Plain.of(SEND_SITE_NAMES))
                    .add(Plain.of(LAN_ROUTE))
                    .add(Select.of(LAN_SERVER).options(OptionSource.supplied(VpnLanRoute::serverOptions))
                        .clearable(false).build())
                    .add(Plain.of(LAN_RANGES)).add(Plain.of(LAN_GROUPS)).add(Plain.of(LAN_NAME)).build(),
                    ConnectionInput.class,
                    values -> new ConnectionInput(
                        values.get(ADDRESS.getName()) instanceof String text && !text.isBlank() ? text.strip() : null,
                        values.get(TOKEN.getName()) instanceof Secret given && !given.reveal().isBlank() ? given
                            : null,
                        values.get(SEND_PRIVATE_NAMES.getName()) instanceof Boolean sends ? sends : null,
                        values.get(OPEN_NETWORKS.getName()) instanceof Boolean opens ? opens : null,
                        values.get(LAN_ROUTE.getName()) instanceof Boolean routes ? routes : null,
                        values.get(LAN_SERVER.getName()) instanceof String server && !server.isBlank() ? server
                            : null,
                        values.get(LAN_RANGES.getName()) instanceof String ranges ? ranges : null,
                        values.get(LAN_GROUPS.getName()) instanceof String groups ? groups : null,
                        values.get(SEND_SITE_NAMES.getName()) instanceof Boolean sites ? sites : null,
                        values.get(REVISION.getName()) instanceof String revision ? revision : null,
                        values.get(LAN_NAME.getName()) instanceof String name ? name : null))
                .component(ADDRESS.getName(), "address")
                .component(TOKEN.getName(), "token")
                .component(SEND_PRIVATE_NAMES.getName(), "sendPrivateNames")
                .component(OPEN_NETWORKS.getName(), "openNetworks")
                .component(LAN_ROUTE.getName(), "lanRoute")
                .component(LAN_SERVER.getName(), "lanServer")
                .component(LAN_RANGES.getName(), "lanRanges")
                .component(LAN_GROUPS.getName(), "lanGroups")
                .component(LAN_NAME.getName(), "lanName")
                .component(SEND_SITE_NAMES.getName(), "sendSiteNames")
                .component(REVISION.getName(), "revision"))
            .result(Microcopy.class)
            .facts(OperationFact.REACHES_OUTSIDE)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** Asks the stored VPN how many devices it knows. */
    public static final Operation<Void, Void, Microcopy> CONNECTION_TEST =
        Operation.declare(HohenheimIds.id("vpn_connection_test"))
            .happened(OperationSentences.of("vpn_connection_test"))
            .label(HohenheimMicrocopy.VPN.of("vpn_test"))
            .description(HohenheimMicrocopy.VPN.of("vpn_test_description"))
            .icon(Icon.of("stethoscope"))
            .noSubject()
            .verb(HohenheimVerbs.TEST)
            .noun(VpnConnectionModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .result(Microcopy.class)
            .facts(OperationFact.REACHES_OUTSIDE)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** Reads the stored connection, never its token. */
    public static final Operation<Void, Void, VpnRead> CONNECTION_READ =
        Operation.declare(HohenheimIds.id("vpn_connection_read"))
            .happened(OperationSentences.of("vpn_connection_read"))
            .label(HohenheimMicrocopy.VPN.of("vpn_connection_read_label"))
            .description(HohenheimMicrocopy.VPN.of("vpn_connection_read_description"))
            .icon(Icon.of("network-wired"))
            .noSubject()
            .noun(VpnConnectionModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .result(VpnRead.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    private static final Map<NetbirdSubject, Operation<Void, OperationInput.Values, VpnRead>> READS =
        new LinkedHashMap<>();
    private static final Map<NetbirdSubject, Operation<Void, OperationInput.Values, Microcopy>> SETS =
        new LinkedHashMap<>();
    private static final Map<NetbirdSubject, Operation<Void, OperationInput.Values, Microcopy>> DELETES =
        new LinkedHashMap<>();

    static {
        for (NetbirdSubject subject : NetbirdSubject.all()) {
            READS.put(subject, read(subject));
            SETS.put(subject, set(subject));
            if (subject.deletes()) DELETES.put(subject, delete(subject));
        }
        OperationHandlers.attach(CONNECTION_SET)
            .preflightInput(VpnOperations::connectionSave)
            // Applying the save can remove several groups and routes. A later refusal cannot settle earlier writes.
            .handle(call -> command(() -> connectionSave(call.surface(), call.input())).get());
        OperationHandlers.attach(CONNECTION_TEST).handle(call -> command(VpnConnections::test));
        OperationHandlers.attach(CONNECTION_READ).handle(call -> connection());
        READS.forEach((subject, operation) -> OperationHandlers.attach(operation)
            .handle(call -> read(subject, values(call.input()))));
        SETS.forEach((subject, operation) -> OperationHandlers.attach(operation)
            .handle(call -> command(() -> set(subject, values(call.input())))));
        DELETES.forEach((subject, operation) -> OperationHandlers.attach(operation)
            .handle(call -> command(() -> delete(subject, values(call.input())))));
    }

    private VpnOperations() {
    }

    /** Only a single NetBird write or its prerequisites can be settled by one confirmed refusal. */
    private static <T> @NonNull T command(@NonNull Supplier<T> work) {
        try {
            return work.get();
        } catch (Violations failure) {
            if (!(failure.getCause() instanceof NetbirdApi.Refused refused)) throw failure;
            var problem = failure.all().getFirst();
            throw switch (refused.failure()) {
                case WRITE_UNKNOWN -> DomainRefusal.caused(ZenitRefusalReason.OUTCOME_UNKNOWN,
                    "Unconfirmed NetBird change", null, problem.message(), failure);
                // NetbirdApi classifies lost or malformed write replies as WRITE_UNKNOWN, never as read failures.
                case TOKEN_REFUSED, NOT_FOUND, REFUSED, NO_ANSWER, INCOMPLETE_POLICY, PRIVATE_NETWORK, NOT_NETBIRD ->
                    DomainRefusal.caused(ZenitRefusalReason.INVALID, "VPN operation refused",
                        problem.path().isEmpty() ? null : problem.path(), problem.message(), failure).asFinalReport();
            };
        }
    }

    /** Loads the class, declaring the operations and attaching their handlers; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    /** @return the read of each subject, in the vocabulary's order */
    public static @NonNull Map<NetbirdSubject, Operation<Void, OperationInput.Values, VpnRead>> reads() {
        return Collections.unmodifiableMap(READS);
    }

    /** @return the change (and create, where NetBird allows one) of each subject */
    public static @NonNull Map<NetbirdSubject, Operation<Void, OperationInput.Values, Microcopy>> sets() {
        return Collections.unmodifiableMap(SETS);
    }

    /** @return the delete of each subject NetBird deletes */
    public static @NonNull Map<NetbirdSubject, Operation<Void, OperationInput.Values, Microcopy>> deletes() {
        return Collections.unmodifiableMap(DELETES);
    }

    /** @return the lines saying where the stored connection stands, the Settings tab's and the read's alike */
    public static @NonNull List<Microcopy> stateLines(@Nullable Row row) {
        List<Microcopy> lines = new ArrayList<>();
        if (row == null || row.get(VpnConnectionModel.ADDRESS) == null) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_not_set"));
            return lines;
        }
        Instant tokenSet = row.get(VpnConnectionModel.TOKEN_SET_AT);
        if (tokenSet != null) lines.add(HohenheimMicrocopy.VPN.of("vpn_token_set_line").withArg("at", tokenSet));
        Instant answered = row.get(VpnConnectionModel.ANSWERED_AT);
        Integer devices = row.get(VpnConnectionModel.DEVICES);
        if (answered != null) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_answered_line").withArg("at", answered)
                .withArg("devices", devices == null ? 0 : devices));
        }
        Instant silent = row.get(VpnConnectionModel.UNANSWERED_SINCE);
        if (silent != null) lines.add(HohenheimMicrocopy.VPN.of("vpn_unanswered_line").withArg("since", silent));
        lines.addAll(VpnDeviceNames.lines());
        lines.addAll(VpnSiteNames.lines());
        lines.addAll(VpnWayIns.pageLines());
        lines.addAll(VpnLanRoute.pageLines());
        return lines;
    }

    /** @return the refusal the Settings tab leads with while the VPN refuses the token, null while it does not */
    public static @Nullable Microcopy refusal(@Nullable Row row) {
        Instant since = row == null ? null : row.get(VpnConnectionModel.REFUSED_SINCE);
        return since == null ? null : HohenheimMicrocopy.VPN.of("vpn_refused_line").withArg("since", since);
    }

    /** @return what stays and what waits while the VPN refuses the token, naming the networks still reachable */
    public static @NonNull Microcopy refusalText() {
        List<Microcopy> open = VpnWayIns.openNetworks().stream()
            .map(network -> Microcopy.literal(String.valueOf((Object) network.get(NetworkModel.NAME)))).toList();
        return HohenheimMicrocopy.VPN.of("vpn_refused_text").withArg("count", open.size())
            .withArg("networks", Microcopy.list(open, ListStyle.CONJUNCTION));
    }

    private static @NonNull VpnRead connection() {
        Row row = VpnConnections.stored();
        if (row == null || row.get(VpnConnectionModel.ADDRESS) == null) {
            return new VpnRead(HohenheimMicrocopy.VPN.of("vpn_not_set"), List.of());
        }
        List<Microcopy> notes = new ArrayList<>();
        Microcopy refused = refusal(row);
        if (refused != null) {
            notes.add(refused);
            notes.add(refusalText());
        }
        notes.addAll(stateLines(row));
        return new VpnRead(HohenheimMicrocopy.VPN.of("vpn_connection_heading")
            .withArg("address", String.valueOf((Object) row.get(VpnConnectionModel.ADDRESS))), notes, List.of());
    }

    /** @return the read of one subject: its list without an id, one object with one */
    private static @NonNull Operation<Void, OperationInput.Values, VpnRead> read(@NonNull NetbirdSubject subject) {
        String id = "vpn_" + subject.token() + "_read";
        FormSpec.Builder form = FormSpec.builder();
        if (!subject.single()) form.add(text(ID, false));
        if (subject.nested()) form.add(text(IN_NETWORK, false));
        return Operation.declare(HohenheimIds.id(id))
            .happened(OperationSentences.of(id))
            .label(HohenheimMicrocopy.VPN.of("vpn_op_read").withArg("subject", subject.noun()))
            .description(HohenheimMicrocopy.VPN.of("vpn_op_read_description").withArg("subject", subject.noun()))
            .icon(Icon.of("network-wired"))
            .noSubject()
            .noun(VpnConnectionModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.derived(form.build()))
            .result(VpnRead.class)
            .facts(OperationFact.READ_ONLY, OperationFact.REACHES_OUTSIDE)
            .register();
    }

    /** @return the change of one subject, which makes one when given no id where NetBird allows it */
    private static @NonNull Operation<Void, OperationInput.Values, Microcopy> set(@NonNull NetbirdSubject subject) {
        String id = "vpn_" + subject.token() + "_set";
        FormSpec.Builder form = FormSpec.builder();
        if (!subject.single()) form.add(text(ID, false));
        if (subject.nested()) form.add(text(IN_NETWORK, true));
        for (NetbirdField field : subject.fields()) form.add(entry(field));
        return Operation.declare(HohenheimIds.id(id))
            .happened(OperationSentences.of(id))
            .label(HohenheimMicrocopy.VPN.of("vpn_op_set").withArg("subject", subject.noun()))
            .description(HohenheimMicrocopy.VPN.of("vpn_op_set_description").withArg("subject", subject.noun()))
            .icon(Icon.of("network-wired"))
            .noSubject()
            .noun(VpnConnectionModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.derived(form.build()))
            .result(Microcopy.class)
            .facts(OperationFact.REACHES_OUTSIDE)
            .command(CmsCommands.EXTERNAL)
            .register();
    }

    /** @return the delete of one subject */
    private static @NonNull Operation<Void, OperationInput.Values, Microcopy> delete(@NonNull NetbirdSubject subject) {
        String id = "vpn_" + subject.token() + "_delete";
        FormSpec.Builder form = FormSpec.builder();
        form.add(text(ID, true));
        if (subject.nested()) form.add(text(IN_NETWORK, true));
        return Operation.declare(HohenheimIds.id(id))
            .happened(OperationSentences.of(id))
            .label(HohenheimMicrocopy.VPN.of("vpn_op_delete").withArg("subject", subject.noun()))
            .description(HohenheimMicrocopy.VPN.of("vpn_op_delete_description").withArg("subject", subject.noun()))
            .icon(Icon.of("trash"))
            .noSubject()
            .noun(VpnConnectionModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.derived(form.build()))
            .result(Microcopy.class)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE)
            .command(CmsCommands.EXTERNAL)
            .register();
    }

    /** @return a text argument with its one help */
    private static @NonNull FormEntry text(@NonNull String name, boolean required) {
        StringField.Builder field = StringField.builder(name).help(NetbirdField.help(name));
        if (required) field.required();
        return Plain.of(field.build());
    }

    /** @return the argument setting one member, its shape NetBird's */
    private static @NonNull FormEntry entry(@NonNull NetbirdField field) {
        NetbirdShape shape = field.shape();
        Microcopy help = field.help();
        return switch (shape.kind()) {
            case TEXT -> Plain.of(StringField.builder(field.argument()).help(help).build());
            case FLAG -> Plain.of(BooleanField.builder(field.argument()).help(help).build());
            case WHOLE -> Plain.of(LongField.builder(field.argument()).help(help).build());
            case TEXTS, IDS -> {
                StringField item = StringField.builder("text").build();
                yield Array.of(ListField.builder(item).name(field.argument()).help(help).build(), item).build();
            }
            case CHOICE, OBJECT, OBJECTS, USERS_BY_GROUP -> JsonValue.of(field.argument()).schema(shape.schema())
                .help(help).build();
        };
    }

    private static @NonNull Map<String, Object> values(OperationInput.@Nullable Values input) {
        return input == null ? Map.of() : input.coerced();
    }

    /** @return the text given for {@code name}, null for none; an id NetBird could not have made is refused */
    private static @Nullable String id(@NonNull Map<String, Object> values, @NonNull String name) {
        Object given = values.get(name);
        if (!(given instanceof String text) || text.isBlank()) return null;
        String id = text.strip();
        if (!NetbirdApi.isId(id)) {
            throw Violations.ofField(name, id, HohenheimMicrocopy.VPN.of("vpn_id_invalid").withArg("id", id));
        }
        return id;
    }

    /** @return the network a nested subject's call names, refused by name where it needs one and names none */
    private static @Nullable String network(@NonNull NetbirdSubject subject, @NonNull Map<String, Object> values,
                                            boolean needed) {
        if (!subject.nested()) return null;
        String network = id(values, IN_NETWORK);
        if (network == null && needed) {
            throw Violations.ofField(IN_NETWORK, null, HohenheimMicrocopy.VPN.of("vpn_network_required")
                .withArg("subject", subject.noun()));
        }
        return network;
    }

    /** @return the members of the subject's request a call gave, by name */
    private static @NonNull Map<String, Object> given(@NonNull NetbirdSubject subject,
                                                      @NonNull Map<String, Object> values) {
        Map<String, Object> given = new LinkedHashMap<>();
        for (NetbirdField field : subject.fields()) {
            Object value = values.get(field.argument());
            if (value != null) given.put(field.name(), field.shape().requestOfGiven(value));
        }
        return given;
    }

    /** @return the arguments that gave these members, as a change's answer names them */
    private static @NonNull String arguments(@NonNull NetbirdSubject subject, @NonNull Map<String, Object> given) {
        List<String> names = new ArrayList<>();
        for (NetbirdField field : subject.fields()) {
            if (given.containsKey(field.name())) names.add(field.argument());
        }
        return String.join(", ", names);
    }

    /** A missing revision is no stale-tab check, never a refusal: only a revision given is compared. */
    private static @NonNull Supplier<Microcopy> connectionSave(@NonNull PlacementSurface surface,
                                                               @Nullable ConnectionInput input) {
        if (input == null) {
            return VpnConnections.prepare(null, null, null, null, null, null, null);
        }
        return VpnConnections.prepare(input.address(), input.token(), input.sendPrivateNames(),
            input.openNetworks(), input.lan(), input.sendSiteNames(), input.revision());
    }

    private static @NonNull VpnRead read(@NonNull NetbirdSubject subject, @NonNull Map<String, Object> values) {
        if (subject.single()) {
            Map<?, ?> answered = VpnConnections.call(api -> api.getObject(subject.path(null, null)));
            return new VpnRead(HohenheimMicrocopy.VPN.of("vpn_read_single").withArg("subject", subject.noun()),
                subject.readLines(answered));
        }
        String id = id(values, ID);
        String network = network(subject, values, id != null || !subject.listsAcrossNetworks());
        if (id == null) {
            List<String> lines = VpnConnections.call(api -> subject.listLines(subject == NetbirdSubject.NETWORK_RESOURCE
                ? api.getNetworkResources(network) : api.getList(subject.path(network, null))));
            return new VpnRead(HohenheimMicrocopy.VPN.of("vpn_listed").withArg("subject", subject.noun())
                .withArg("count", lines.size()), lines);
        }
        Map<?, ?> answered = VpnConnections.call(api -> api.getObject(subject.path(network, id)));
        return new VpnRead(HohenheimMicrocopy.VPN.of("vpn_read_one").withArg("subject", subject.noun())
            .withArg("id", id), subject.readLines(answered));
    }

    private static @NonNull Microcopy set(@NonNull NetbirdSubject subject, @NonNull Map<String, Object> values) {
        Map<String, Object> given = given(subject, values);
        if (subject.single()) {
            if (given.isEmpty()) throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_nothing_given"));
            String path = subject.path(null, null);
            VpnConnections.call(api -> api.put(path, subject.changeBody(api.getObject(path), given)));
            return HohenheimMicrocopy.VPN.of("vpn_changed_single").withArg("subject", subject.noun())
                .withArg("names", arguments(subject, given));
        }
        String id = id(values, ID);
        String network = network(subject, values, true);
        if (id == null) {
            if (!subject.creates()) {
                throw Violations.ofField(ID, null, HohenheimMicrocopy.VPN.of(subject == NetbirdSubject.SETUP_KEY
                    ? "vpn_setup_key_not_made" : "vpn_not_made").withArg("subject", subject.noun()));
            }
            Map<String, Object> body;
            try {
                body = subject.createBody(given);
            } catch (IllegalArgumentException missing) {
                throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_create_needs").withArg("subject", subject.noun())
                    .withArg("names", missing.getMessage()));
            }
            String made = VpnConnections.call(api -> NetbirdApi.madeId(api.post(subject.path(network, null), body)));
            return HohenheimMicrocopy.VPN.of("vpn_made").withArg("subject", subject.noun()).withArg("id", made);
        }
        if (given.isEmpty()) throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_nothing_given"));
        String path = subject.path(network, id);
        VpnConnections.call(api -> api.put(path, subject.changeBody(api.getObject(path), given)));
        return HohenheimMicrocopy.VPN.of("vpn_changed").withArg("subject", subject.noun()).withArg("id", id)
            .withArg("names", arguments(subject, given));
    }

    private static @NonNull Microcopy delete(@NonNull NetbirdSubject subject, @NonNull Map<String, Object> values) {
        String id = id(values, ID);
        if (id == null) {
            throw Violations.ofField(ID, null, HohenheimMicrocopy.VPN.of("vpn_id_required"));
        }
        String path = subject.path(network(subject, values, true), id);
        VpnConnections.call(api -> {
            api.delete(path);
            return null;
        });
        return HohenheimMicrocopy.VPN.of("vpn_deleted").withArg("subject", subject.noun()).withArg("id", id);
    }
}
