package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.files.FilePasswords;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.hohenheim.server.instance.FolderOpeners;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.shared.ServerSharedFoldersView;
import be.elevenways.hohenheim.shared.SharedFolderPageView;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.ApiKeyShownOnce;
import be.elevenways.zenit.auth.model.ApiKeyModel;
import be.elevenways.zenit.auth.server.ApiKeyForms;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.CredentialDisclosures;
import be.elevenways.zenit.auth.server.GrantMatrixOperations;
import be.elevenways.zenit.auth.server.SharingOperations;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.http.ReturnTarget;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.sftp.server.SftpServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The screens of a server serving its shared folders to computers (board FO183 v4): the server's "Serve shared
 * folders to computers" switch with what it installs and what is wrong, a folder's "From your computers", Make a file
 * password with the one moment its password is shown, and Share with who may open the folder.
 *
 * AIDEV-NOTE: each screen runs what the assistant runs: the switch is the server's own change (server_set) turning
 * serving the other way; a file password is file_password_make, minted by zenit-auth's interactive mint
 * (ApiKeyService.create) with the scopes an SFTP password of what the maker holds carries
 * (InstanceSftpRealm.passwordScopes) and parked for his account as zenit-auth parks a key a tool made
 * (CredentialDisclosures), so the folder's page or his API keys page shows it once, never an answer; Share is
 * zenit-auth's share_set (SharingOperations.SHARE) over the folder, its Take away a row posting share_set's remove
 * (SharingOperations.UNSHARE) through the same dialog (PanelAction.alsoPosts).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServedFolderScreens {

    /** The "It may" choice of a file password that only reads. */
    static final String READ = "read";

    /** The "It may" choice of a file password that reads and writes. */
    static final String WRITE = "write";

    /**
     * The name of the computer a file password is for: its label among the account's keys. Its help is the tool's
     * description of the argument; the dialog words it under its own label ({@link #MAKE_PASSWORD_PLACED}).
     */
    static final StringField COMPUTER = StringField.builder("computer")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("fp_computer")).help(HohenheimMicrocopy.SHARED_FOLDER.of(
            "fp_computer_help")).placeholder("laptop").required().build();

    /**
     * What a file password may do: read, or read and write; Read when not said, the weaker. Its help, like
     * {@link #COMPUTER}'s, is for assistants; the dialog opens on what the maker holds.
     */
    static final StringField MAY = StringField.builder("may")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("fp_may")).help(HohenheimMicrocopy.SHARED_FOLDER.of("fp_may_help"))
        .build();

    /** What Make a file password asks. */
    public record MakeInput(@Nullable String computer, @Nullable String may) {
    }

    /**
     * Makes a file password for one computer of the maker's own (FO183 screen 3): an API key of his account carrying
     * what an SFTP password of what he holds carries, read or read and write, its token parked for his account and
     * never answered.
     */
    public static final Operation<Row, MakeInput, ApiKeyShownOnce> MAKE_PASSWORD = Operation
        .declare(HohenheimIds.id("make_file_password"))
        .happened(OperationSentences.of("make_file_password"))
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("fp_make"))
        .description(HohenheimMicrocopy.SHARED_FOLDER.of("fp_make_hint"))
        .icon(Icon.of("key"))
        .one(SharedFolderParts.FOLDER)
        .gate(OperationGate.open())
        .input(OperationInput.of(FormSpec.builder()
                .add(Plain.of(COMPUTER))
                .add(Select.of(MAY).options(OptionSource.dynamic(context -> mays("fp_may_read_means",
                        "fp_may_write_means")))
                    .presentation(Select.Presentation.CARDS).clearable(false).build())
                .build(),
            MakeInput.class, values -> new MakeInput(values.get(COMPUTER), values.get(MAY))))
        .result(ApiKeyShownOnce.class)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(MAKE_PASSWORD)
            .authorize((folder, input, access) -> {
                var folderId = folder.get(SharedFolderModel.ID);
                // zenit-auth mints a key for an account of this installation alone (ApiKeyService.create): a person
                // signed in elsewhere and acting here holds no account id here and is refused here, once, in words.
                if (access.accountId() == null) {
                    return access.actsAsPerson()
                        ? new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "a person signed in elsewhere asked a "
                            + "file password on folder " + folderId,
                            HohenheimMicrocopy.SHARED_FOLDER.of("fp_make_here_only"))
                        : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "a file password is made by a person, "
                            + "asked on folder " + folderId);
                }
                if (!HohenheimAccess.hasFolderCapability(access, folderId, HohenheimCapabilities.FILES_READ)) {
                    return new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "a file password is made by someone who "
                        + "may open folder " + folderId);
                }
                // AIDEV-NOTE: zenit-auth's rule stands: a key never makes a key carrying access to records, and a
                // file password carries the maker's folder capabilities. So a key is told where its person makes one.
                if (!access.principal().isInteractive()) {
                    return new DomainRefusal(ZenitRefusalReason.INTERACTIVE_LOGIN_REQUIRED, "a key asked a file "
                        + "password on folder " + folderId, whereMade(folder, access));
                }
                // A choice it does not offer chooses nothing: refused, never read as Read.
                if (input != null && input.may() != null && !READ.equals(input.may()) && !WRITE.equals(input.may())) {
                    return new DomainRefusal(ZenitRefusalReason.INVALID, "file password may " + input.may(),
                        MAY.getName(), HohenheimMicrocopy.SHARED_FOLDER.of("fp_may_help"));
                }
                // Never a weaker password than asked: one made to write is made by someone who writes the folder.
                return input != null && WRITE.equals(input.may())
                    && !HohenheimAccess.hasFolderCapability(access, folderId, HohenheimCapabilities.FILES_WRITE)
                    ? new DomainRefusal(ZenitRefusalReason.INVALID, "a reader of folder " + folderId
                        + " asked a password that writes", MAY.getName(),
                        HohenheimMicrocopy.SHARED_FOLDER.of("fp_may_write_refused"))
                    : null;
            })
            .handle(call -> {
                MakeInput input = Objects.requireNonNull(call.input(), "the dialog's input");
                AccessContext maker = Objects.requireNonNull(call.access(), "a file password has its maker");
                UUID account = Objects.requireNonNull(maker.accountId(), "a file password is a person's");
                String shownTo = Objects.requireNonNull(CredentialDisclosures.shownTo(maker),
                    "a file password is shown to its maker's account");
                ApiKeyService.CreatedKey made = ApiKeyService.create(maker, account,
                    Objects.requireNonNullElse(input.computer(), "").strip(),
                    InstanceSftpRealm.passwordScopes(maker, WRITE.equals(input.may())), null);
                UUID key = Objects.requireNonNull(made.row().get(ApiKeyModel.ID), "a made key has its id");
                Instant until = Objects.requireNonNull(CredentialDisclosures.parkApiKey(maker, key,
                    Secret.of(made.plaintext())), "an account stands behind the maker");
                return new ApiKeyShownOnce(key, Objects.requireNonNull(made.row().get(ApiKeyModel.PREFIX)), shownTo,
                    until);
            });
        SharingOperations.holdersShownBy(SharedFolderModel.MODEL_ID, ServedFolderScreens.class,
            new SharingOperations.HoldersShown() {
                @Override
                public @NonNull Microcopy heading(@NonNull Object recordId) {
                    return HohenheimMicrocopy.SHARED_FOLDER.of("sh_who_named").withArg("folder",
                        String.valueOf((Object) folderOf(recordId).get(SharedFolderModel.NAME)));
                }

                @Override
                public @NonNull List<SharingOperations.StandingHolder> standing(@NonNull Object recordId) {
                    return List.of(new SharingOperations.StandingHolder(HohenheimMicrocopy.SHARED_FOLDER
                        .of("sh_manager").withArg("server", SharedFolderParts.serverNameOf(folderOf(recordId))),
                        HohenheimCapabilities.FILES_WRITE));
                }

                @Override
                public @NonNull Microcopy sharedOnlyBy(@NonNull Object recordId) {
                    return HohenheimMicrocopy.SHARED_FOLDER.of("sh_only_manager_shares").withArg("server",
                        SharedFolderParts.serverNameOf(folderOf(recordId)));
                }
            });
    }

    /** @return where its person makes a file password on {@code folder}: its page, by its code and address */
    private static @NonNull Microcopy whereMade(@NonNull Row folder, @NonNull AccessContext access) {
        Integer folderId = folder.get(SharedFolderModel.ID);
        String page = CmsRoutes.subpage(HohenheimAccess.isAdmin(access) ? HohenheimSlugs.ADMIN : HohenheimSlugs.MANAGE,
            HohenheimSlugs.SHARED_FOLDERS, folderId, HohenheimSlugs.Tab.SUMMARY).toUrl();
        String absolute = ExternalUrls.absoluteOrNull(page);
        Object code = RecordCodes.code(SharedFolderModel.MODEL_ID, String.valueOf(folderId), access);
        // A folder without a code its reader may read is named without one, never by an empty pair of brackets.
        return HohenheimMicrocopy.SHARED_FOLDER.of(code == null ? "fp_make_by_person_uncoded" : "fp_make_by_person")
            .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME)))
            .withArg("code", Objects.toString(code, ""))
            .withArg("page", absolute != null ? absolute : page);
    }

    /**
     * Make a file password on a folder's page (FO183 screen 3), drawn by its own view: for the signed-in person, on
     * one computer; its form opens on what the reader may do there, and the button says nothing beyond its words.
     */
    static final PanelAction<Row> MAKE_PASSWORD_PLACED = PanelAction.<Row, ApiKeyShownOnce>places(MAKE_PASSWORD,
            ActionPlacement.ROW, (request, made) -> CmsActionResult.refresh())
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("fp_make"))
        .undescribed()
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SHARED_FOLDER.of("fp_make"))
            .confirmLabel(HohenheimMicrocopy.SHARED_FOLDER.of("fp_make_confirm")).build())
        .inputView(HohenheimTemplateIds.FILE_PASSWORD_INPUT)
        // The board's footer: "Make the password", then the quiet Cancel, at its start.
        .closedQuietly()
        // For whom, under the title as the board's header pairs them: the reader making it.
        .inputLead((folder, access) -> HohenheimMicrocopy.SHARED_FOLDER.of("fp_for_whom")
            .withArg("who", access.principal().displayName()))
        .inputValues((folder, request) -> Map.of(MAY.getName(), HohenheimAccess.hasFolderCapability(
            request.access(), folder.get(SharedFolderModel.ID), HohenheimCapabilities.FILES_WRITE) ? WRITE : READ))
        // The board draws no help under either entry: the fields' help says them to assistants only.
        .entryLabel(COMPUTER.getName(), (folder, request) -> HohenheimMicrocopy.SHARED_FOLDER.of("fp_computer"))
        .entryLabel(MAY.getName(), (folder, request) -> HohenheimMicrocopy.SHARED_FOLDER.of("fp_may"))
        .build();

    /** Which of the server's switches a press turns: the name of its field ({@link #SWITCHED}). */
    static final ParameterDefinition<String> SWITCH = ParameterDefinition.builder(String.class)
        .name("switch")
        .stringResolver(value -> value)
        .build();

    /** The switches of a server's page, each its own field of the server, which server_set changes too. */
    private static final List<BooleanField> SWITCHED = List.of(HostModel.SERVES_FOLDERS, HostModel.SERVES_SFTP,
        HostModel.TAKES_BACKUPS);

    /**
     * The presses of a server's page on its own change (server_set): its switches, "Serve shared folders to computers"
     * and SFTP, turning the one its press names ({@link #SWITCH}) the other way, a fan's choice of what it cools, the
     * processor's boost or a graphics card's speed ({@link CoolingParts#pressed}), and a drive taken out of use or put
     * back ({@link DriveUseParts#pressed}), which name a fan, the boost, a card or a drive instead.
     */
    static final PanelAction<Row> SERVE_SWITCH = PanelAction.<Row, String>places(HostingRecordWrites.HOSTS.change(),
            ActionPlacement.ROW, (request, code) -> CmsActionResult.refresh())
        .query(SWITCH, HohenheimParams.FAN, HohenheimParams.FAN_COOLS, HohenheimParams.BOOST, HohenheimParams.DRIVE,
            HohenheimParams.DRIVE_USE, HohenheimParams.CARD, HohenheimParams.SPEED)
        .preset((server, request) -> {
            OperationInput.Values cooling = CoolingParts.pressed(request.conduit());
            if (cooling != null) {
                return cooling;
            }
            OperationInput.Values drive = DriveUseParts.pressed(request.conduit());
            if (drive != null) {
                return drive;
            }
            BooleanField field = switched(request.conduit().getParameter(SWITCH));
            return new OperationInput.Values(Map.of(field.getName(), !on(server, field)));
        })
        .drawnNowhere()
        .build();

    /**
     * Take away in the Share dialog (FO183 screen 4): zenit-auth's unshare (share_set with remove) over the folder, its
     * one entry the folder's holders, posted by a row of the dialog and never drawn on its own.
     */
    static final PanelAction<Row> UNSHARE_PLACED = PanelAction.<Row, Boolean>places(SharingOperations.UNSHARE,
            ActionPlacement.PAGE, (request, changed) -> CmsActionResult.refreshWithToast(
                SharingOperations.changed(changed)))
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_take_away"))
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SHARED_FOLDER.of("sf_take_away"))
            .confirmLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sf_take_away")).build())
        // The tab's folder names the shared record; the operation's own read loads it, never trusting the row.
        .selectedByRoute(folder -> GrantMatrixOperations.SharedRecord.of(SharedFolderModel.MODEL_ID,
            String.valueOf((Object) folder.get(SharedFolderModel.ID))).key())
        .build();

    /**
     * Share on a folder's page (FO183 screen 4), in the dialog that stays open: zenit-auth's share_set over the folder,
     * each Share, and each row's Take away ({@link #UNSHARE_PLACED}), applied at once and the dialog opened again on
     * who may open the folder now, until Close.
     */
    static final PanelAction<Row> SHARE_PLACED = PanelAction.<Row, Boolean>places(SharingOperations.SHARE,
            ActionPlacement.PAGE, (request, changed) -> CmsActionResult.refreshWithToast(
                SharingOperations.changed(changed)))
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sh_share"))
        .undescribed()
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SHARED_FOLDER.of("sh_share"))
            .confirmLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sh_close")).build())
        .dynamicConfirmation(folder -> ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.SHARED_FOLDER.of("sh_title")
                .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME))))
            .body(HohenheimMicrocopy.SHARED_FOLDER.of("sf_on_server")
                .withArg("server", SharedFolderParts.serverNameOf(folder)))
            .confirmLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sh_close")).build())
        // The tab's folder names the shared record; the operation's own read loads it, never trusting the row.
        .selectedByRoute(folder -> GrantMatrixOperations.SharedRecord.of(SharedFolderModel.MODEL_ID,
            String.valueOf((Object) folder.get(SharedFolderModel.ID))).key())
        .inputValues((folder, request) -> Map.of(SharingOperations.ACCESS, HohenheimCapabilities.FILES_READ))
        // The board's words for zenit-auth's entries, resolved with the dialog's answer, and none of their generic help.
        .entryLabel(SharingOperations.TO, (folder, request) -> HohenheimMicrocopy.SHARED_FOLDER.of("sh_person"))
        .entryLabel(SharingOperations.ACCESS, (folder, request) -> HohenheimMicrocopy.SHARED_FOLDER.of("sh_may"))
        .inputView(HohenheimTemplateIds.SHARE_FOLDER_INPUT)
        .inputNote((folder, access) -> HohenheimMicrocopy.SHARED_FOLDER.of("sh_after")
            .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME))))
        .staysOpen()
        .closedQuietly()
        .alsoPosts(UNSHARE_PLACED)
        .build();

    private ServedFolderScreens() {
    }

    /** @return whether the server is switched to serve its shared folders to computers */
    private static boolean serves(@NonNull Row server) {
        return Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS));
    }

    /**
     * @return the switch a press names
     * @throws DomainRefusal INVALID for a name that is none of the server's switches: an unknown one turns nothing
     */
    private static @NonNull BooleanField switched(@Nullable String name) {
        for (BooleanField field : SWITCHED) {
            if (field.getName().equals(name)) {
                return field;
            }
        }
        throw new DomainRefusal(ZenitRefusalReason.INVALID, "No switch of a server is named " + name,
            (Microcopy) null);
    }

    /** @return whether the switch is on now: SFTP as in force ({@link HohenheimSftp#switchedOn}), else as stored */
    private static boolean on(@NonNull Row server, @NonNull BooleanField field) {
        return HostModel.SERVES_SFTP.equals(field) ? HohenheimSftp.switchedOn()
            : Boolean.TRUE.equals(server.get(field));
    }

    /** @return where a press of one of the server's switches posts, landing on its page again */
    static @NonNull String pressOf(@NonNull Row server, @NonNull String panelSlug,
                                           @NonNull BooleanField field) {
        int serverId = server.get(HostModel.ID);
        return CmsRoutes.invoke(panelSlug, HohenheimSlugs.HOSTS, HostingRecordWrites.HOSTS.change().id())
            .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(serverId))
            .with(SWITCH, field.getName())
            .with(ReturnTarget.PARAM_DEF, CmsRoutes.subpage(panelSlug, HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl())
            .toUrl();
    }

    /**
     * @param readMeans  the key of what Read means where it is chosen
     * @param writeMeans the key of what Read and write means there
     * @return the two choices of what may be done with a folder's files, Read or Read and write
     */
    static @NonNull List<FieldOption<String>> mays(@NonNull String readMeans, @NonNull String writeMeans) {
        return List.of(
            FieldOption.of(READ, HohenheimMicrocopy.SHARED_FOLDER.of("fp_may_read"))
                .withDescription(HohenheimMicrocopy.SHARED_FOLDER.of(readMeans)),
            FieldOption.of(WRITE, HohenheimMicrocopy.SHARED_FOLDER.of("fp_may_write"))
                .withDescription(HohenheimMicrocopy.SHARED_FOLDER.of(writeMeans)));
    }

    /** @return the shared folder of a record id as a grant names it */
    private static @NonNull Row folderOf(@NonNull Object recordId) {
        return Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(
            Integer.valueOf(String.valueOf(recordId))), "a shared folder of a grant");
    }

    /**
     * The server's switch with its state (FO183 screens 1 and 8): off with what switching it on installs, refused while
     * its firewall rules are off, installing Samba, on, or not serving as set since when.
     *
     * @return null for a reader who does not manage the server
     */
    static ServerSharedFoldersView.@Nullable Serving serving(@NonNull Row server, @NonNull String panelSlug,
                                                             @NonNull AccessContext access) {
        if (!HohenheimAccess.isAdmin(access)) {
            return null;
        }
        int serverId = server.get(HostModel.ID);
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        boolean on = serves(server);
        Microcopy refused = !on && !WorkloadNetworkPolicy.forMachineOf(server).isEnabled()
            ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_refused").withArg("server", name) : null;
        String press = refused != null ? "" : pressOf(server, panelSlug, HostModel.SERVES_FOLDERS);
        boolean installing = on && ServedFolders.installing(serverId);
        ServedFolders.Unsettled unsettled = installing ? null : ServedFolders.unsettled().get(serverId);
        return new ServerSharedFoldersView.Serving(on, press,
            HohenheimMicrocopy.SHARED_FOLDER.of(ServedFolders.overVpn(server) ? "sf_serve_where_vpn" : "sf_serve_where")
                .withArg("server", name),
            on ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_installs").withArg("server", name),
            installing ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_installing").withArg("server", name) : null,
            refused, refused == null ? "" : AttentionCollector.securitySettingsTarget().toUrl(),
            unsettled == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_not_as_set")
                .withArg("server", name).withArg("since", unsettled.since()),
            unsettled == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_not_as_set_means"),
            unsettled == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_not_as_set_why")
                .withArg("why", unsettled.why()));
    }

    /**
     * The SFTP switch of the server Hohenheim itself runs on, beside serving folders to computers and of the same
     * shape (no board draws it yet): off with what switching it on does, on with where it answers, or on and not
     * running with why.
     *
     * @return null for a reader who does not manage the server, or a server Hohenheim does not run on
     */
    static ServerSharedFoldersView.@Nullable Sftp sftp(@NonNull Row server, @NonNull String panelSlug,
                                                       @NonNull AccessContext access) {
        if (!HohenheimAccess.isAdmin(access) || !HostParts.local(server)) {
            return null;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        boolean on = HohenheimSftp.switchedOn();
        String address = HohenheimSftp.address();
        SftpServer running = HohenheimSftp.server();
        String port = String.valueOf(running != null ? running.port() : HohenheimSftp.configured().port());
        Microcopy where = !on ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_sftp_off").withArg("server", name)
                .withArg("port", port)
            : address != null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_sftp_where").withArg("address", address)
            : HohenheimMicrocopy.SHARED_FOLDER.of("sf_sftp_where_here").withArg("server", name).withArg("port", port);
        String failure = on && running == null ? HohenheimSftp.failure() : null;
        return new ServerSharedFoldersView.Sftp(on, pressOf(server, panelSlug, HostModel.SERVES_SFTP), where,
            failure == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_sftp_failed").withArg("reason", failure));
    }

    /**
     * A folder of its server's own storage as the reader opens it from his computers (FO183 screen 2): on the local
     * network while its server serves its folders (else that it does not yet, and where that is switched on), from
     * anywhere over SFTP with his own sign-in (else, while SFTP is off, where that is switched on), how he signs in,
     * and who may open it.
     *
     * @param makePassword the reader's Make a file password on this page, null when he is offered none
     * @param share        the folder's Share, null for a reader offered none
     * @param nfs          what the page says of NFS (NfsOpeningParts), null for a reader it says nothing of it
     */
    static SharedFolderPageView.@NonNull FromComputers fromComputers(@NonNull PanelRequest request,
                                                                    @NonNull Row folder,
                                                                    @Nullable InvokeActionState makePassword,
                                                                    @Nullable InvokeActionState share,
                                                                    SharedFolderPageView.@Nullable Nfs nfs) {
        AccessContext access = request.access();
        int folderId = folder.get(SharedFolderModel.ID);
        String key = String.valueOf(folderId);
        String folderName = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        Row server = SharedFolders.serverOf(folder);
        String serverName = server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
        List<SharedFolderPageView.Way> ways = new ArrayList<>();
        Microcopy notServed = null;
        if (server != null && serves(server)) {
            // An address only once the machine serves the folder, read back in force; else why not, as said there.
            ServedFolders.FolderServed served = ServedFolders.folderServed(server, folderName);
            SharedFolderParts.SmbHost host = SharedFolderParts.smbHost(server, served.address());
            String reached = served.why() != null ? null : host.name() != null ? host.name() : host.address();
            ways.add(reached == null
                ? new SharedFolderPageView.Way("local", HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_local"), "",
                    null, null, served.why() != null ? served.why()
                        : HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_unknown"), null)
                : new SharedFolderPageView.Way("local", HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_local"),
                    "smb://" + reached + "/" + folderName, HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_or"),
                    "\\\\" + reached + "\\" + folderName, HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_in_windows"),
                    host.name() != null && host.address() != null ? "smb://" + host.address() + "/" + folderName
                        : null));
            Microcopy overVpn = reached == null ? null : SharedFolderParts.overVpn(served);
            if (overVpn != null) {
                ways.add(new SharedFolderPageView.Way("vpn", HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_vpn"), "",
                    null, null, overVpn, null));
            }
        } else {
            notServed = HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_not_served").withArg("server", serverName);
        }
        HohenheimSftp.FolderAddress anywhere = HohenheimSftp.folderAddresses(List.of(key), access).get(key);
        Microcopy notBySftp = null;
        if (anywhere != null) {
            ways.add(new SharedFolderPageView.Way("anywhere", HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_anywhere"),
                anywhere.address(), HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_as"), anywhere.user(), null, null));
        } else if (!HohenheimSftp.switchedOn()) {
            notBySftp = HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_sftp_off");
        } else {
            // SFTP failed, or runs with no address set: the folder's read says which, in its own words.
            Microcopy said = HohenheimSftp.folderWaysIn(List.of(key), access,
                HohenheimAccess.hasFolderCapability(access, folderId, HohenheimCapabilities.FILES_WRITE)).get(key);
            if (said != null) {
                ways.add(new SharedFolderPageView.Way("anywhere",
                    HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_anywhere"), "", null, null, said, null));
            }
        }
        boolean manages = HohenheimAccess.isAdmin(access);
        String serverHref = server == null || !manages ? ""
            : CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, server.get(HostModel.ID),
                RecordOverview.SLUG).toUrl();
        Row local = notBySftp == null || !manages ? null : HohenheimSftp.localServer();
        String sftpHref = local == null ? "" : CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS,
            local.get(HostModel.ID), RecordOverview.SLUG).toUrl();
        List<ApiKeyForms.Applying> own = FilePasswords.ofReader(access);
        Set<String> reaching = own.stream().noneMatch(ApiKeyForms.Applying::holds) ? Set.of()
            : FilePasswords.namesByFolder(List.of(folderId)).getOrDefault(folderId, Set.of());
        return new SharedFolderPageView.FromComputers(ways, notServed, serverHref,
            HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_server_page").withArg("server", serverName), notBySftp,
            sftpHref, HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_server_page")
                .withArg("server", HostModel.LOCAL_HOST_NAME),
            HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_sign_in"), makePassword,
            SharedFolderParts.ownPasswords(own, reaching), mayOpen(folderId, serverName), share, nfs);
    }

    /** @return who may open the folder: whoever manages its server alone, or with the people it is shared with */
    private static @NonNull Microcopy mayOpen(int folderId, @NonNull String serverName) {
        List<FolderOpeners.Opener> openers = FolderOpeners.of(List.of(folderId)).getOrDefault(folderId, List.of());
        if (openers.isEmpty()) {
            return HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_may_manager").withArg("server", serverName);
        }
        Microcopy people = null;
        for (FolderOpeners.Opener opener : openers) {
            Microcopy one = HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_may_person").withArg("who", opener.who())
                .withArg("access", HohenheimMicrocopy.SHARED_FOLDER.of(opener.writes() ? "sf_read_write"
                    : "sf_read_only"));
            people = people == null ? one : HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_may_and")
                .withArg("first", people).withArg("then", one);
        }
        return HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_may_people").withArg("server", serverName)
            .withArg("people", Objects.requireNonNull(people));
    }

    /**
     * The file password the reader made, claimed once: the one moment it is shown (FO183 screen 3), whether he made it
     * on this page or an assistant made it for him.
     *
     * @return null on every render but the first after it was made
     */
    static SharedFolderPageView.@Nullable MadePassword madePassword(@NonNull PanelRequest request) {
        UUID account = request.access().accountId();
        if (account == null) {
            return null;
        }
        Instant since = Now.instant().minus(CredentialDisclosures.WINDOW);
        for (Row key : ApiKeyService.keysOf(account)) {
            Instant made = key.get(ApiKeyModel.CREATED_AT);
            if (made == null || made.isBefore(since)) {
                break;
            }
            if (!FilePasswords.opensFolders(key.get(ApiKeyModel.SCOPES))) {
                continue;
            }
            Secret token = CredentialDisclosures.claimApiKeyNamed(request.access(),
                Objects.requireNonNull(key.get(ApiKeyModel.ID)));
            if (token == null) {
                continue;
            }
            String computer = String.valueOf((Object) key.get(ApiKeyModel.LABEL));
            boolean writes = FilePasswords.writesFolders(key.get(ApiKeyModel.SCOPES));
            return new SharedFolderPageView.MadePassword(
                HohenheimMicrocopy.SHARED_FOLDER.of("fp_made_title").withArg("computer", computer),
                HohenheimMicrocopy.SHARED_FOLDER.of(writes ? "sf_read_write" : "sf_read_only"),
                HohenheimMicrocopy.SHARED_FOLDER.of("fp_made_type").withArg("computer", computer),
                FilePasswords.accountName(String.valueOf((Object) key.get(ApiKeyModel.PREFIX))), token.reveal(),
                HohenheimMicrocopy.SHARED_FOLDER.of("fp_made_warning").withArg("computer", computer),
                HohenheimMicrocopy.SHARED_FOLDER.of("fp_made_after"));
        }
        return null;
    }
}
