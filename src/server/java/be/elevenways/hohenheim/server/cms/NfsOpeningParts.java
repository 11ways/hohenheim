package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NfsOpeningModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.ports.PortFrom;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.files.NfsOpenings;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.hohenheim.server.files.ServedNfs;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.shared.SharedFolderPageView;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.Computed;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.history.ChangeOp;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * A shared folder opened by NFS on its page (board FO183 screens 2 and 6): Open it by NFS with its dialog, a line per
 * opening with its Close, and the computers that used it lately; the same opening and closing the
 * {@code nfs_opening_make} and {@code delete} tools run.
 *
 * AIDEV-NOTE: an operator's alone, as the server it changes is: a person the folder is shared with signs in, over SMB or
 * SFTP, and NFS asks nobody who he is. Every rule of an opening is the model's write hook (NfsOpenings).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NfsOpeningParts {

    /** The subject of an opening's own operations. */
    private static final SubjectType<Row> OPENING = SubjectType.record(NfsOpeningModel.REF);

    /** Whether every computer on the server's local network is let in. */
    static final BooleanField LOCAL = BooleanField.builder("local_network").defaultValue(false)
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_local_tool"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_local_help")).build();

    /** The addresses let in beside it. */
    static final StringField ADDRESSES = StringField.builder("addresses")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_these"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_addresses_help")).placeholder("192.168.179.13").build();

    /** What they may: read, or read and write; Read when not said, the weaker. */
    static final StringField MAY = StringField.builder("may")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_may"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_may_help")).build();

    /** What the dialog says of the folder itself: its name, and how such a computer names it. */
    private static final StringField FOLDER_NAME = StringField.builder("folder_name").build();
    private static final StringField ADDRESS = StringField.builder("address").build();

    /** The server the NFS program is installed on by this opening; nothing once one of its folders is open so. */
    private static final StringField INSTALLS_ON = StringField.builder("installs_on").build();

    /**
     * Opens a shared folder by NFS to the computers named, and has its server set so.
     *
     * AIDEV-NOTE: its input is its form's values, not a record: three of its entries only say what the dialog shows of
     * the folder, which no caller gives.
     */
    public static final Operation<Row, OperationInput.Values, Microcopy> OPEN = Operation
        .declare(HohenheimIds.id("open_folder_by_nfs"))
        .happened(OperationSentences.of("open_folder_by_nfs"))
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open"))
        .description(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_lead"))
        .icon(Icon.of("network-wired"))
        .one(SharedFolderParts.FOLDER)
        .gate(OperationGate.open())
        .input(OperationInput.derived(FormSpec.builder()
            .add(Plain.of(LOCAL))
            .add(Plain.of(ADDRESSES))
            .add(Select.of(MAY).options(OptionSource.dynamic(context -> ServedFolderScreens.mays(
                    "nfs_may_read_means", "nfs_may_write_means")))
                .presentation(Select.Presentation.CARDS).clearable(false).build())
            .add(Computed.onRecord(FOLDER_NAME, context -> nameOf(context)))
            .add(Computed.onRecord(ADDRESS, context -> addressOf(context)))
            .add(Computed.onRecord(INSTALLS_ON, context -> installsOn(context)))
            .build()))
        .result(Microcopy.class)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Closes an opening: its computers reach the folder by NFS no longer, unless another opening names them. */
    public static final Operation<Row, Void, Integer> DELETE = Operation.declare(HohenheimIds.id("close_nfs_opening"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("close_nfs_opening"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("close_nfs_opening_description"))
        .happened(ChangeOp.DELETE.happened())
        .icon(Icon.TRASH)
        .one(OPENING)
        .verb(OperationVerb.DELETE)
        .gate(OperationGate.open())
        .result(Integer.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(OperationCommand.perSubject())
        .register();

    static {
        OperationHandlers.attach(OPEN)
            .authorize((folder, input, access) -> !HohenheimAccess.isAdmin(access)
                ? new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "shared folder " + folder.get(SharedFolderModel.ID)
                    + " is not this caller's to open by NFS")
                // A choice it does not offer chooses nothing: refused, never read as Read.
                : input != null && input.get(MAY) != null && !ServedFolderScreens.READ.equals(input.get(MAY))
                    && !ServedFolderScreens.WRITE.equals(input.get(MAY))
                ? new DomainRefusal(ZenitRefusalReason.INVALID, "an opening by NFS may " + input.get(MAY), MAY.getName(),
                    HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_may_help")) : null)
            .handle(call -> open(call.subject(), Objects.requireNonNull(call.input(), "the dialog's input")));
        OperationHandlers.attach(DELETE)
            .authorize((opening, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "NFS opening " + opening.get(NfsOpeningModel.ID)
                    + " is not this caller's to close"))
            .handle(call -> {
                Models.get(NfsOpeningModel.class).delete(call.subject());
                return 1;
            });
    }

    /** Open it by NFS on a folder's page (FO183 screen 6), drawn by its own view. */
    static final PanelAction<Row> OPEN_PLACED = PanelAction.<Row, Microcopy>places(OPEN, ActionPlacement.ROW,
            (request, said) -> CmsActionResult.refresh())
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open"))
        .undescribed()
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open"))
            .confirmLabel(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open")).build())
        .dynamicConfirmation(folder -> ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_title")
                .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME))))
            .confirmLabel(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open")).build())
        .inputLead((folder, access) -> HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_lead"))
        .inputView(HohenheimTemplateIds.NFS_OPEN_INPUT)
        .closedQuietly()
        .inputValues((folder, request) -> Map.of(MAY.getName(), ServedFolderScreens.WRITE))
        // The board draws no help under the choices: the fields' help says them to assistants only.
        .entryLabel(LOCAL.getName(), (folder, request) -> HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_local")
            .withArg("server", SharedFolderParts.serverNameOf(folder)))
        .entryLabel(MAY.getName(), (folder, request) -> HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_may"))
        .build();

    private NfsOpeningParts() {
    }

    /** Saves the opening, whose hooks judge it and set the server, and says what follows. */
    private static @NonNull Microcopy open(@NonNull Row folder, OperationInput.@NonNull Values input) {
        String addresses = Objects.requireNonNullElse(input.get(ADDRESSES), "").strip();
        List<String> who = new ArrayList<>();
        if (Boolean.TRUE.equals(input.get(LOCAL))) {
            who.add(PortFrom.LOCAL);
        }
        if (!addresses.isEmpty()) {
            who.add(addresses);
        }
        if (who.isEmpty()) {
            throw Violations.ofField(ADDRESSES.getName(), addresses,
                HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_nobody"));
        }
        boolean writes = ServedFolderScreens.WRITE.equals(input.get(MAY));
        NfsOpeningModel model = Models.get(NfsOpeningModel.class);
        Row opening = model.createEmptyRow();
        opening.set(NfsOpeningModel.FOLDER_ID, folder.get(SharedFolderModel.ID));
        opening.set(NfsOpeningModel.OPEN_TO, String.join(",", who));
        opening.set(NfsOpeningModel.WRITES, writes);
        try {
            model.save(opening);
        } catch (Violations refused) {
            throw refused.renamed(Map.of(NfsOpeningModel.OPEN_TO.getName(), ADDRESSES.getName()));
        }
        return HohenheimMicrocopy.SHARED_FOLDER.of("nfs_open_said")
            .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME)))
            .withArg("who", whoOf(NfsOpenings.fromOf(opening)))
            .withArg("access", HohenheimMicrocopy.SHARED_FOLDER.of(writes ? "sf_read_write" : "sf_read_only"))
            .withArg("address", mountAddress(folder)).withArg("server", SharedFolderParts.serverNameOf(folder));
    }

    private static @Nullable String nameOf(@NonNull EditContext context) {
        Row folder = context.record() instanceof Row row ? row : null;
        return folder == null ? null : folder.get(SharedFolderModel.NAME);
    }

    private static @Nullable String addressOf(@NonNull EditContext context) {
        return context.record() instanceof Row folder ? mountAddress(folder) : null;
    }

    /** @return the folder's server while none of its folders is open by NFS, whose first opening installs it there */
    private static @Nullable String installsOn(@NonNull EditContext context) {
        Row server = context.record() instanceof Row folder ? SharedFolders.serverOf(folder) : null;
        return server == null || NfsOpenings.opensAny(server) ? null
            : String.valueOf((Object) server.get(HostModel.NAME));
    }

    /**
     * @return how a computer names the folder when it opens it by NFS: its server as a network folder's address names it
     *         (SharedFolderParts#smbHost), then its whole place there
     */
    private static @NonNull String mountAddress(@NonNull Row folder) {
        Row server = Objects.requireNonNull(SharedFolders.serverOf(folder), "a shared folder's server");
        String address = ServedFolders.folderServed(server, String.valueOf((Object) folder.get(
            SharedFolderModel.NAME))).address();
        SharedFolderParts.SmbHost host = SharedFolderParts.smbHost(server, address);
        String reached = host.name() != null ? host.name() : host.address() != null ? host.address()
            : String.valueOf((Object) server.get(HostModel.NAME));
        return reached + ":" + SharedFolders.hostPathOf(folder);
    }

    /** @return who an opening lets in, in the reader's words */
    static @NonNull Microcopy whoOf(@NonNull PortFrom from) {
        return HohenheimMicrocopy.SHARED_FOLDER.of(from.addresses().isEmpty() ? "nfs_who_local"
                : from.localNetwork() ? "nfs_who_local_and" : "nfs_who_addresses")
            .withArg("addresses", String.join(", ", from.addresses()));
    }

    /**
     * What a folder's page says of NFS to whoever manages its server.
     *
     * @param open the folder's Open it by NFS on this page, null where it is offered none
     * @return null for a folder neither opened nor openable by NFS
     */
    static SharedFolderPageView.@Nullable Nfs page(@NonNull PanelRequest request, @NonNull Row folder,
                                                   @Nullable InvokeActionState open, @NonNull String pageUrl) {
        Row server = SharedFolders.serverOf(folder);
        if (server == null || !HohenheimAccess.isAdmin(request.access())) {
            return null;
        }
        List<Row> rows = Models.get(NfsOpeningModel.class).findOf(List.of((Integer) folder.get(SharedFolderModel.ID)));
        String name = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        ServedFolders.FolderNfs now = ServedFolders.nfsOf(server, name, null);
        boolean serves = Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS));
        if (rows.isEmpty() && !serves && now.left() == null) {
            return null;
        }
        Function<Row, @Nullable InvokeActionState> closes = CmsSupport.deleteOffers(request,
            HohenheimSlugs.NFS_OPENINGS, rows, pageUrl);
        List<SharedFolderPageView.NfsOpening> openings = new ArrayList<>();
        for (Row row : rows) {
            InvokeActionState close = closes.apply(row);
            Microcopy why = ServedFolders.nfsOf(server, name, row).why();
            openings.add(new SharedFolderPageView.NfsOpening(String.valueOf((Object) row.get(NfsOpeningModel.ID)),
                HohenheimMicrocopy.SHARED_FOLDER.of("nfs_from").withArg("who", whoOf(NfsOpenings.fromOf(row))),
                why == null ? mountAddress(folder) : "", why != null ? why
                    : HohenheimMicrocopy.SHARED_FOLDER.of(Boolean.TRUE.equals(row.get(NfsOpeningModel.WRITES))
                        ? "nfs_reads_writes" : "nfs_reads"),
                close == null ? null : close.withLabel(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_close"))));
        }
        List<SharedFolderPageView.NfsComputer> computers = new ArrayList<>();
        for (ServedNfs.Client client : now.clients()) {
            computers.add(new SharedFolderPageView.NfsComputer(client.address() + "-" + client.since().getEpochSecond(),
                client.name() == null ? "" : client.name(), client.address(),
                HohenheimMicrocopy.SHARED_FOLDER.of("nfs_client_since").withArg("since", client.since())));
        }
        return new SharedFolderPageView.Nfs(serves ? open : null, openings,
            rows.isEmpty() && now.left() != null ? leftWords(server, now) : null,
            now.forgets() ? HohenheimMicrocopy.SHARED_FOLDER.of("nfs_forgets")
                .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))) : null,
            computers, now.readAt() == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("nfs_clients_lead")
                .withArg("at", now.readAt()));
    }

    /** @return that a folder with no opening left is still open there, as its server last said, and why */
    private static @NonNull Microcopy leftWords(@NonNull Row server, ServedFolders.@NonNull FolderNfs now) {
        ServedNfs.Export left = Objects.requireNonNull(now.left(), "an opening left in force");
        List<String> who = new ArrayList<>(left.writes());
        who.addAll(left.reads());
        return HohenheimMicrocopy.SHARED_FOLDER.of("nfs_left").withArg("who", String.join(", ", who))
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("why", now.why() == null ? Microcopy.literal("") : now.why());
    }

    /** @return per folder of its server's own storage, what its read says of each opening of it, oldest first */
    static @NonNull Map<Integer, List<Microcopy>> readWords(@NonNull List<Row> folders,
                                                            @NonNull Map<Integer, Row> servers) {
        Map<Integer, Row> byId = new HashMap<>();
        folders.forEach(folder -> byId.put(folder.get(SharedFolderModel.ID), folder));
        Map<Integer, List<Microcopy>> words = new HashMap<>();
        for (Row opening : Models.get(NfsOpeningModel.class).findOf(byId.keySet())) {
            Integer folderId = opening.get(NfsOpeningModel.FOLDER_ID);
            Row folder = byId.get(folderId);
            Row server = servers.get((Integer) folder.get(SharedFolderModel.SERVER_ID));
            if (server == null) {
                continue;
            }
            Microcopy why = ServedFolders.nfsOf(server, String.valueOf((Object) folder.get(SharedFolderModel.NAME)),
                opening).why();
            words.computeIfAbsent(folderId, ignored -> new ArrayList<>()).add(HohenheimMicrocopy.SHARED_FOLDER
                .of(why == null ? "nfs_read" : "nfs_read_not_now")
                .withArg("who", whoOf(NfsOpenings.fromOf(opening)))
                .withArg("access", HohenheimMicrocopy.SHARED_FOLDER.of(Boolean.TRUE.equals(opening.get(
                    NfsOpeningModel.WRITES)) ? "sf_read_write" : "sf_read_only"))
                .withArg("address", mountAddress(folder)).withArg("why", why == null ? Microcopy.literal("") : why));
        }
        return words;
    }

    /** @return who a shared folder is open to by NFS, named: its delete names them */
    static @NonNull List<Microcopy> openTo(int folderId) {
        return Models.get(NfsOpeningModel.class).findOf(List.of(folderId)).stream()
            .map(opening -> whoOf(NfsOpenings.fromOf(opening))).toList();
    }

    /** @return what closing an opening asks first, in the word its button says */
    private static @NonNull ConfirmationSpec closing(@NonNull Microcopy body) {
        return ConfirmationSpec.of(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_close_title"),
            HohenheimMicrocopy.SHARED_FOLDER.of("nfs_close"), body, ActionStyle.DESTRUCTIVE);
    }

    /** @return the operator's openings, closed from their folder's page, which is where one is made */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick folder = RelationPick.of(NfsOpeningModel.FOLDER_ID, SharedFolderModel.MODEL_ID).build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(NfsOpeningModel.FOLDER_ID).relation(folder).build())
            .column(ColumnSpec.fromField(NfsOpeningModel.OPEN_TO).copyable().build())
            .column(ColumnSpec.fromField(NfsOpeningModel.WRITES).build())
            .build();
        return PanelResource.builder(HohenheimIds.id("nfs_opening"), HohenheimSlugs.NFS_OPENINGS, OPENING)
            .label(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_openings"))
            .recordLabel(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_opening"))
            .description(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_openings_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(49)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.SHARED_FOLDERS, NfsOpeningModel.FOLDER_ID)
                .tab(HohenheimSlugs.Tab.SUMMARY).fixed())
            .reads(ResourceReads.rows())
            .form(ResourceForm.<Row>of(FormSpec.builder().add(folder).add(NfsOpeningModel.OPEN_TO)
                .add(NfsOpeningModel.WRITES).build()).build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(NfsOpeningModel.OPEN_TO)
                .emptyDescription(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_openings_hint")).build())
            .writes(ResourceMutations.rows().delete(DELETE).build())
            .deleteConfirmation(DeleteConfirmation.<Row>of(closing(
                    HohenheimMicrocopy.SHARED_FOLDER.of("nfs_close_confirm")))
                .forRow((opening, request) -> closing(HohenheimMicrocopy.SHARED_FOLDER
                    .of("nfs_close_confirm_named").withArg("who", whoOf(NfsOpenings.fromOf(opening))))))
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }
}
