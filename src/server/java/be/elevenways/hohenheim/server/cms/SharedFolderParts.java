package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.server.MachineName;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.host.RemoteMounts;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.files.FilePasswords;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.FolderOpeners;
import be.elevenways.hohenheim.server.instance.FolderNames;
import be.elevenways.hohenheim.server.instance.FolderReach;
import be.elevenways.hohenheim.server.instance.KerberosKdc;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.shared.RemoteFolderKind;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.hohenheim.shared.ServerSharedFoldersView;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.server.ApiKeyForms;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * A server's shared folders (board FO153): the list on its server's overview, a folder's one page with the apps using
 * it, the make and change form, and the writes the {@code shared_folder_set} and {@code delete} tools run.
 *
 * AIDEV-NOTE: an operator surface, as networks are (NetworkParts): a shared folder reaches several apps' data, so only
 * operators make one or give it to an app. Every rule is the model's write hooks (SharedFolders), so the form, the
 * tool and an app's use answer to one set.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedFolderParts {

    /** The subject of a shared folder's own operations: one folder. */
    public static final SubjectType<Row> FOLDER = SubjectType.record(SharedFolderModel.REF);

    /** Where a KDC app keeps the folder's keytab, {@code <app code>:<secret>}, instead of the text (KerberosKdc). */
    static final StringField KEYTAB_FROM = StringField.builder(SharedFolderModel.REMOTE_KEYTAB.getName() + "_from")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_keytab_from"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_keytab_from_help")).build();

    /**
     * The storage area a new folder is made on, named as volume_set names one (StorageAreas#named): its name or its
     * mount point, as the server's read lists them; the panel's picker posts the area's row itself.
     */
    static final StringField AREA = StringField.builder("area")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area"))
        .help(HohenheimMicrocopy.HELP.of("shared_folder_area")).build();

    /** A shared folder's make and change, through the form made under its server. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("shared_folder", SharedFolderModel.MODEL_ID,
            FOLDER, SharedFolderModel.ID, HohenheimSlugs.SHARED_FOLDERS)
        .parent("server", HohenheimMicrocopy.HELP.of("shared_folder_server"), SharedFolderModel.SERVER_ID,
            HostModel.MODEL_ID)
        .createOnly(List.of(SharedFolderModel.NAME, SharedFolderModel.REMOTE_KIND,
            SharedFolderModel.REMOTE_ADDRESS, SharedFolderModel.REMOTE_IP, SharedFolderModel.REMOTE_PATH,
            SharedFolderModel.REMOTE_VERSION, SharedFolderModel.REMOTE_OPTIONS, SharedFolderModel.REMOTE_ACCOUNT,
            SharedFolderModel.REMOTE_PRINCIPAL, SharedFolderModel.REMOTE_UID, SharedFolderModel.HOST_USER_TICKETS))
        .settings(List.of(SharedFolderModel.QUOTA_BYTES, SharedFolderModel.REMOTE_PASSWORD,
            SharedFolderModel.REMOTE_KEYTAB, SharedFolderModel.KEEPS_ACCESS))
        .fillsOnCreate(List.of(Plain.of(KEYTAB_FROM), Plain.of(AREA)), SharedFolderParts::filled)
        .build();

    /** A shared folder's removal, refused while an app uses it (SharedFolders). */
    public static final Operation<Row, Void, Integer> DELETE = PanelRecordWrites.deletion("shared_folder", FOLDER,
        HohenheimSlugs.SHARED_FOLDERS);

    private static final String LIVES_ON_COLUMN = "lives_on";
    private static final String APPS_COLUMN = "apps";

    /** The role whose panel holds the shared folders and the apps using them. */
    static final Role ROLE = Role.INSTANCES;

    static {
        RecordReadLines.register(SharedFolderModel.MODEL_ID, SharedFolderParts.class,
            Set.of(SharedFolderModel.AREA_ID.getName()), SharedFolderParts::readLines);
    }

    private SharedFolderParts() {
    }

    /**
     * A read of shared folders, as each one's page says them: where it lives, for another machine's folder what the
     * minute's watch last found there (never a call to its server), the apps using it by code, where each finds it
     * and whether it writes, and for a folder of its server's own storage how it is opened from anywhere (FO183 screen
     * 2: the address and the reader's sign-in in one line), by which computers by NFS, and who may open it; the same few queries however many
     * folders are read. Where it lives and its apps are said to whoever manages its server alone: a person it is
     * shared with reads it too (TenantScopes.SHARED_FOLDERS).
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = keys.stream().map(Integer::valueOf).toList();
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) return lines;
        List<Row> folders = Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.in(ids)).all();
        Map<Integer, StorageAreas.Area> areas = SharedFolders.areasOf(folders);
        Map<Integer, List<Row>> usesOf = new HashMap<>();
        Set<Integer> appIds = new LinkedHashSet<>();
        for (Row use : Models.get(SharedFolderUseModel.class).find().where(SharedFolderUseModel.FOLDER_ID.in(ids))
                .all()) {
            usesOf.computeIfAbsent(use.get(SharedFolderUseModel.FOLDER_ID), id -> new ArrayList<>()).add(use);
            appIds.add(use.get(SharedFolderUseModel.INSTANCE_ID));
        }
        List<Row> apps = appIds.isEmpty() ? List.of()
            : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(appIds))).all();
        List<String> known = OwnedInstances.codesOf(OwnedInstances.knownAsAll(apps));
        Map<Integer, String> codes = new HashMap<>();
        for (int index = 0; index < apps.size(); index++) {
            Row app = apps.get(index);
            codes.put(app.get(InstanceModel.ID), known.get(index) != null ? known.get(index)
                : InstanceModel.nameOf(app));
        }
        String livesOnLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_lives_on"));
        String anywhereLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_from_anywhere"));
        String mayOpenLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_may_open"));
        Map<String, Microcopy> ways = waysIn(folders, access);
        Map<Integer, List<FolderOpeners.Opener>> openers = FolderOpeners.of(ids);
        Map<Integer, Row> servers = servers(folders);
        Map<Integer, String> serverNames = new HashMap<>();
        servers.forEach((id, server) -> serverNames.put(id, String.valueOf((Object) server.get(HostModel.NAME))));
        List<ApiKeyForms.Applying> ownPasswords = FilePasswords.ofReader(access);
        Map<Integer, Set<String>> reaching = ownPasswords.stream().noneMatch(ApiKeyForms.Applying::holds) ? Map.of()
            : FilePasswords.namesByFolder(ids);
        String mountLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_mount"));
        String usedByLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_used_by"));
        String repairedLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_repair_label"));
        String keptLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_kept_label"));
        String reachLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_reach_label"));
        // Where a folder lives on its server and which apps use it are its server's facts: whoever manages the server
        // reads them; a person it is shared with reads how he opens it and who may (FO183 screen 2), never another
        // app's code.
        boolean manages = HohenheimAccess.isAdmin(access);
        String byNfsLabel = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("nfs_read_label"));
        Map<Integer, List<Microcopy>> byNfs = manages ? NfsOpeningParts.readWords(folders, servers) : Map.of();
        // (G1) Per app given a folder with writes, whether its RUNNING program changes all of it through the folder's
        // groups: the same few statements for every folder read, a running app's program read on its server.
        Map<Integer, Optional<Boolean>> byNameOf = new HashMap<>();
        Function<Row, Boolean> byName = folder -> byNameOf.computeIfAbsent((Integer) folder.get(SharedFolderModel.ID),
            id -> {
                Row server = servers.get((Integer) folder.get(SharedFolderModel.SERVER_ID));
                StorageAreas.Area area = areas.get(id);
                return Optional.ofNullable(server == null || area == null ? null
                    : FolderReach.takesGroupsByName(server, area));
            }).orElse(null);
        Map<Integer, List<FolderReach.Reach>> reaches = manages ? FolderReach.of(folders, folder -> Boolean.TRUE
            .equals(byName.apply(folder)) ? AccessRepairs.namesOf(folder) : FolderNames.NONE) : Map.of();
        for (Row folder : folders) {
            int folderId = folder.get(SharedFolderModel.ID);
            List<RecordReadLines.Line> said = new ArrayList<>();
            StorageAreas.Area area = areas.get(folderId);
            if (manages && RemoteFolders.isRemote(folder)) {
                said.add(new RecordReadLines.Line(livesOnLabel, access.text(livesOn(folder, areas))));
                said.add(new RecordReadLines.Line(mountLabel, access.text(mountWords(folder))));
            } else if (manages) {
                said.add(new RecordReadLines.Line(livesOnLabel, access.text(area == null
                    ? livesOn(folder, areas)
                    : HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_lives_on").withArg("area", area.words())
                        .withArg("path", SharedFolders.pathOn(area, folder.get(SharedFolderModel.NAME))))));
            }
            for (Row use : manages ? usesOf.getOrDefault(folderId, List.<Row>of()) : List.<Row>of()) {
                Integer appId = use.get(SharedFolderUseModel.INSTANCE_ID);
                said.add(new RecordReadLines.Line(usedByLabel, access.text(HohenheimMicrocopy.SHARED_FOLDER
                    .of(use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null ? "sf_read_use" : "sf_read_use_leaving")
                    .withArg("app", codes.getOrDefault(appId, String.valueOf(appId)))
                    .withArg("path", String.valueOf((Object) use.get(SharedFolderUseModel.CONTAINER_PATH)))
                    .withArg("access", HohenheimMicrocopy.SHARED_FOLDER.of(Boolean.TRUE.equals(
                        use.get(SharedFolderUseModel.WRITES)) ? "sf_read_write" : "sf_read_only")))));
            }
            for (FolderReach.Reach reach : reaches.getOrDefault(folderId, List.of())) {
                said.add(new RecordReadLines.Line(reachLabel, access.text(FolderReach.words(reach,
                    FolderReach.groupsOf(folder), reach.verdict() == FolderReach.Verdict.PART ? byName.apply(folder)
                    : null))));
            }
            if (!RemoteFolders.isRemote(folder)) {
                Microcopy way = ways.get(String.valueOf(folderId));
                if (way != null) {
                    said.add(new RecordReadLines.Line(anywhereLabel, access.text(way)));
                }
                said.addAll(smbLines(folder, servers, access));
                for (Microcopy opened : byNfs.getOrDefault(folderId, List.of())) {
                    said.add(new RecordReadLines.Line(byNfsLabel, access.text(opened)));
                }
                Set<String> opening = reaching.getOrDefault(folderId, Set.of());
                said.addAll(signInLines(access, ownPasswords, opening));
                said.add(new RecordReadLines.Line(mayOpenLabel, access.text(HohenheimMicrocopy.SHARED_FOLDER
                    .of("sf_read_may_manager").withArg("server", serverNames.getOrDefault(
                        (Integer) folder.get(SharedFolderModel.SERVER_ID), ""))
                    .withArg("access", HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_write")))));
                for (FolderOpeners.Opener opener : openers.getOrDefault(folderId, List.of())) {
                    said.add(new RecordReadLines.Line(mayOpenLabel, access.text(HohenheimMicrocopy.SHARED_FOLDER
                        .of("sf_read_may_holder").withArg("who", opener.who())
                        .withArg("access", HohenheimMicrocopy.SHARED_FOLDER.of(opener.writes() ? "sf_read_write"
                            : "sf_read_only")))));
                }
                // When its access was last repaired and what that changed: its server's fact, said to its managers.
                Microcopy repaired = manages ? AccessRepairs.lastWords(folder) : null;
                if (repaired != null) {
                    said.add(new RecordReadLines.Line(repairedLabel, access.text(repaired)));
                }
                // What is made in it takes its access, and when it last put something right by itself.
                Microcopy kept = manages ? AccessRepairs.keptWords(folder, area) : null;
                if (kept != null) {
                    said.add(new RecordReadLines.Line(keptLabel, access.text(kept)));
                }
            }
            lines.put(String.valueOf(folderId), said);
        }
        return lines;
    }

    /**
     * @return per folder key of its server's own storage, how the reader opens it from anywhere: one way for the
     *         folders it may write in and one for the rest, each read once
     */
    private static @NonNull Map<String, Microcopy> waysIn(@NonNull List<Row> folders, @NonNull AccessContext access) {
        List<String> writes = new ArrayList<>();
        List<String> reads = new ArrayList<>();
        for (Row folder : folders) {
            if (RemoteFolders.isRemote(folder)) continue;
            int folderId = folder.get(SharedFolderModel.ID);
            (HohenheimAccess.hasFolderCapability(access, folderId, HohenheimCapabilities.FILES_WRITE) ? writes : reads)
                .add(String.valueOf(folderId));
        }
        Map<String, Microcopy> ways = new HashMap<>();
        if (!writes.isEmpty()) ways.putAll(HohenheimSftp.folderWaysIn(writes, access, true));
        if (!reads.isEmpty()) ways.putAll(HohenheimSftp.folderWaysIn(reads, access, false));
        return ways;
    }

    /** @return each folder's server row, by server id, read in one query */
    private static @NonNull Map<Integer, Row> servers(@NonNull List<Row> folders) {
        Set<Integer> serverIds = new LinkedHashSet<>();
        folders.forEach(folder -> serverIds.add(folder.get(SharedFolderModel.SERVER_ID)));
        Map<Integer, Row> servers = new HashMap<>();
        if (serverIds.isEmpty()) return servers;
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(List.copyOf(serverIds))).all()) {
            servers.put(server.get(HostModel.ID), server);
        }
        return servers;
    }

    /**
     * @return how the folder is opened as a network folder (FO183 screen 2): its SMB address on the local network
     *         once its server's machine serves it, read back in force (ServedFolders#folderServed), by the machine's
     *         name and its address there, and over the VPN while the machine routes its local network into it; else
     *         why not, as its server says it; while its server is switched off, that it does not serve yet and where it
     *         is switched on
     */
    private static @NonNull List<RecordReadLines.Line> smbLines(@NonNull Row folder, @NonNull Map<Integer, Row> servers,
                                                               @NonNull AccessContext access) {
        Integer serverId = folder.get(SharedFolderModel.SERVER_ID);
        Row server = servers.get(serverId);
        String name = server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
        if (server == null || !Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))) {
            return List.of(new RecordReadLines.Line(access.text(HohenheimMicrocopy.SHARED_FOLDER.of(
                "sf_read_network_folder")), access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_not_served")
                .withArg("server", name))));
        }
        String folderName = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        ServedFolders.FolderServed served = ServedFolders.folderServed(server, folderName);
        String label = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_local_network"));
        if (served.why() != null) {
            return List.of(new RecordReadLines.Line(label, access.text(served.why())));
        }
        SmbHost host = smbHost(server, served.address());
        Microcopy said = host.name() != null && host.address() != null
            ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb").withArg("name", host.name())
                .withArg("folder", folderName).withArg("address", host.address())
            : host.name() != null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_named")
                .withArg("name", host.name()).withArg("folder", folderName)
            : host.address() != null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_address")
                .withArg("address", host.address()).withArg("folder", folderName)
            : HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_unknown");
        RecordReadLines.Line local = new RecordReadLines.Line(label, access.text(said));
        Microcopy overVpn = overVpn(served);
        return overVpn == null ? List.of(local) : List.of(local, new RecordReadLines.Line(access.text(
            HohenheimMicrocopy.SHARED_FOLDER.of("sf_from_vpn")), access.text(overVpn)));
    }

    /**
     * @return what the VPN line of a served folder says (FO183 v4 screen 2): the same addresses once the door read
     *         back lets the VPN's devices in, and that the VPN's own rules decide who once the machine's VPN client's
     *         accept was read leading the door; why not while its machine routes its network and they are not let in
     *         yet; null where the machine routes no local network into the VPN
     */
    static @Nullable Microcopy overVpn(ServedFolders.@NonNull FolderServed served) {
        return served.vpn() == null ? null : !Boolean.TRUE.equals(served.vpn()) ? served.vpnWhy()
            : HohenheimMicrocopy.SHARED_FOLDER.of(served.vpnPast() ? "sf_from_vpn_client" : "sf_from_vpn_same");
    }

    /**
     * How a computer on a server's local network reaches it in an SMB address.
     *
     * @param name    the machine's own host name in lower case, null where it is not established
     * @param address the machine's address Samba answers on, read back in force; null where none is claimed
     */
    record SmbHost(@Nullable String name, @Nullable String address) {
    }

    /**
     * THE name and address a folder's SMB address is said by, on its page and in its read alike.
     *
     * AIDEV-NOTE: never the server row's label ("local" on a controller): only the machine Hohenheim runs on names
     * itself (MachineName), whichever of its records holds the folder, so a linked machine's folders are said by
     * their address alone.
     *
     * @param address the address Samba answers on, read back in force (ServedFolders#folderServed)
     */
    static @NonNull SmbHost smbHost(@NonNull Row server, @Nullable String address) {
        String machine = ServerMachines.LOCAL.equals(ServerMachines.keyOf(server))
            ? MachineName.reportedFirstLabel() : null;
        return new SmbHost(machine == null ? null : machine.toLowerCase(Locale.ROOT), address);
    }

    /**
     * @param reaching the SMB names of the file passwords that may open the folder
     * @return how the reader signs in (FO183 screens 2 and 3): with a file password per computer, then each of the
     *         reader's own file passwords that opens this folder by its SMB name, and those made before SMB, which
     *         cannot be used for it
     */
    private static @NonNull List<RecordReadLines.Line> signInLines(@NonNull AccessContext access,
                                                                   @NonNull List<ApiKeyForms.Applying> own,
                                                                   @NonNull Set<String> reaching) {
        String label = access.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_sign_in"));
        List<RecordReadLines.Line> lines = new ArrayList<>();
        lines.add(new RecordReadLines.Line(label, access.text(HohenheimMicrocopy.SHARED_FOLDER
            .of("sf_read_sign_in_how"))));
        for (Microcopy line : ownPasswords(own, reaching)) {
            lines.add(new RecordReadLines.Line(label, access.text(line)));
        }
        return lines;
    }

    /**
     * @param reaching the SMB names of the file passwords that may open the folder
     * @return each of the reader's own file passwords that opens the folder, by its SMB name, and those made before
     *         SMB, which cannot be used for it: what the read's and the folder page's Sign in say of them
     */
    static @NonNull List<Microcopy> ownPasswords(@NonNull List<ApiKeyForms.Applying> own,
                                                 @NonNull Set<String> reaching) {
        List<Microcopy> lines = new ArrayList<>();
        for (ApiKeyForms.Applying key : own) {
            String name = FilePasswords.accountName(key.prefix());
            if (key.holds() && !reaching.contains(name)) {
                continue;
            }
            lines.add(HohenheimMicrocopy.SHARED_FOLDER
                .of(key.holds() ? "sf_read_sign_in_key" : "sf_read_sign_in_key_old")
                .withArg("label", String.valueOf(key.label()))
                .withArg("name", name));
        }
        return lines;
    }

    /**
     * @return another machine's folder's state as the minute's watch last stored it: away since, its last mount
     *         refused, not looked at yet, or mounted or not at its last look
     */
    private static @NonNull Microcopy mountWords(@NonNull Row folder) {
        String machine = String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_ADDRESS));
        Instant away = folder.get(SharedFolderModel.AWAY_SINCE);
        if (away != null) {
            return HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_away").withArg("machine", machine)
                .withArg("since", away);
        }
        String refusal = folder.get(SharedFolderModel.REMOTE_REFUSAL);
        if (refusal != null) return HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_refused").withArg("reason", refusal);
        Instant seenAt = folder.get(SharedFolderModel.REMOTE_SEEN_AT);
        if (seenAt == null) return HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_not_seen");
        RemoteMounts.Facts facts = RemoteFolders.seen(folder);
        if (!facts.known()) {
            return HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_seen_unknown").withArg("machine", machine)
                .withArg("at", seenAt);
        }
        return HohenheimMicrocopy.SHARED_FOLDER.of(facts.there() ? "sf_read_mounted" : "sf_read_not_mounted")
            .withArg("machine", machine).withArg("at", seenAt);
    }

    /** @return what a create fills from the entries of its own: the keytab ({@link #keytabFrom}) and the area */
    private static @NonNull Map<String, Object> filled(OperationInput.@NonNull Values input, @NonNull Set<String> sent,
                                                       @Nullable Object serverKey, @NonNull AccessContext caller) {
        Map<String, Object> filled = new LinkedHashMap<>(keytabFrom(input, sent, serverKey, caller));
        Object area = input.get(AREA.getName());
        Row server = serverKey == null ? null
            : Models.get(HostModel.class).findById(Integer.valueOf(String.valueOf(serverKey)));
        if (sent.contains(AREA.getName()) && area != null && !String.valueOf(area).isBlank() && server != null) {
            filled.put(SharedFolderModel.AREA_ID.getName(), StorageAreas.named(server, String.valueOf(area)).id());
        }
        return filled;
    }

    /** @return the folder's keytab taken from where a KDC app keeps it, when the create named that; else nothing */
    private static @NonNull Map<String, Object> keytabFrom(OperationInput.@NonNull Values input,
                                                           @NonNull Set<String> sent, @Nullable Object serverKey,
                                                           @NonNull AccessContext caller) {
        Object reference = input.get(KEYTAB_FROM.getName());
        if (!sent.contains(KEYTAB_FROM.getName()) || reference == null || String.valueOf(reference).isBlank()) {
            return Map.of();
        }
        Object given = input.get(SharedFolderModel.REMOTE_KEYTAB.getInputName());
        return Map.of(SharedFolderModel.REMOTE_KEYTAB.getName(), KerberosKdc.keytabFrom(KEYTAB_FROM.getName(),
            String.valueOf(reference), given != null && !String.valueOf(given).isBlank(), caller));
    }

    /** @return the name of the server a folder lives on, "" for one that went */
    static @NonNull String serverNameOf(@NonNull Row folder) {
        Row server = SharedFolders.serverOf(folder);
        return server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
    }

    /**
     * @param areas the area each folder of its page lives on ({@link SharedFolders#areasOf}), read once for the page
     * @return where a folder lives, in words: its storage area, or the other machine's folder and how it is mounted; a
     *         stored kind this version does not know is said as such, never read as a folder on a storage area; a
     *         folder whose server went or has no area says so
     */
    static @NonNull Microcopy livesOn(@NonNull Row folder, @NonNull Map<Integer, StorageAreas.Area> areas) {
        if (RemoteFolders.isRemote(folder)) {
            RemoteFolderKind kind = RemoteFolders.kindOf(folder);
            return kind == null ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_lives_on_remote_unknown")
                    .withArg("kind", String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_KIND)))
                : HohenheimMicrocopy.SHARED_FOLDER.of("sf_lives_on_remote").withArg("kind", kind.label())
                    .withArg("source", RemoteFolders.sourceOf(folder));
        }
        StorageAreas.Area area = areas.get((Integer) folder.get(SharedFolderModel.ID));
        return area == null ? HohenheimMicrocopy.SHARED_FOLDER.of(NO_AREA) : area.words();
    }

    /** The words of a folder on this server whose server went or has no storage area: one line, list and page. */
    static final String NO_AREA = "sf_lives_on_no_area";

    /** @return how many apps use each folder of a page, read in one query */
    private static @NonNull Map<Integer, Long> appCounts(@NonNull List<Row> folders) {
        return Models.get(SharedFolderUseModel.class).find().countBy(SharedFolderUseModel.FOLDER_ID,
            folders.stream().map(folder -> (Integer) folder.get(SharedFolderModel.ID)).toList());
    }

    /** The list's computed cells of a page of folders: where each lives and how many apps use it, read once a page. */
    static @NonNull CellMapper<Row> cells(@NonNull List<Row> folders) {
        Map<Integer, Long> counts = appCounts(folders);
        Map<Integer, StorageAreas.Area> areas = SharedFolders.areasOf(folders);
        return (folder, column) -> switch (column.name()) {
            case LIVES_ON_COLUMN -> livesOn(folder, areas);
            case APPS_COLUMN -> counts.getOrDefault((Integer) folder.get(SharedFolderModel.ID), 0L);
            default -> null;
        };
    }

    /**
     * A server's shared folders on its overview (board FO153 screen 1, FO183 screen 1), each linked to its page with
     * what it holds as last measured; the Make a shared folder link for an administrator.
     *
     * @return null on a server without the role
     */
    static @Nullable ServerSharedFoldersView serverView(@NonNull Row server, @NonNull String panelSlug,
                                                        @NonNull AccessContext access) {
        if (!HohenheimRoles.anyEnabled(ROLE)) {
            return null;
        }
        Integer serverId = server.get(HostModel.ID);
        List<Row> folders = Models.get(SharedFolderModel.class).findOnServer(serverId);
        Map<Integer, Long> counts = appCounts(folders);
        Map<Integer, StorageAreas.Area> areas = SharedFolders.areasOf(folders);
        List<ServerSharedFoldersView.Folder> rows = new ArrayList<>();
        for (Row folder : folders) {
            Integer folderId = folder.get(SharedFolderModel.ID);
            Long held = heldOf(folder);
            rows.add(new ServerSharedFoldersView.Folder(String.valueOf(folderId),
                String.valueOf((Object) folder.get(SharedFolderModel.NAME)),
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.SHARED_FOLDERS, folderId, HohenheimSlugs.Tab.SUMMARY)
                    .toUrl(),
                livesOn(folder, areas), counts.getOrDefault(folderId, 0L),
                held == null ? null : HohenheimMicrocopy.SHARED_FOLDER.of("sf_holds_bytes").withArg("used", held)));
        }
        String make = HohenheimAccess.isAdmin(access)
            ? CmsRoutes.createUnder(panelSlug, HohenheimSlugs.SHARED_FOLDERS, serverId).toUrl() : "";
        return new ServerSharedFoldersView(rows, make, ServedFolderScreens.serving(server, panelSlug, access),
            ServedFolderScreens.sftp(server, panelSlug, access));
    }

    /**
     * @return what a folder holds as stored, never measured here: its own storage's last measure (the disk sweep), or
     *         what the minute's watch last found on the other machine while it is there; null where neither says it
     */
    private static @Nullable Long heldOf(@NonNull Row folder) {
        if (!RemoteFolders.isRemote(folder)) {
            return folder.get(SharedFolderModel.USED_BYTES);
        }
        RemoteMounts.Facts seen = RemoteFolders.seen(folder);
        return seen.there() ? seen.usedBytes() : null;
    }

    /** @return the operator's shared folders, each page the folder's one page (SharedFolderPage) and its history */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick server = RelationPick.of(SharedFolderModel.SERVER_ID, HostModel.MODEL_ID).build();
        RelationPick owner = RelationPick.of(SharedFolderModel.OWNER_APP_ID, InstanceModel.MODEL_ID).build();
        // AIDEV-NOTE: no record source serves storage areas (they are a server's facts, StorageAreas), so where it
        // lives is a pick of the areas of the server a create is made under. Its server is a FIXED parent, which a
        // create never posts (ChildCreates), so an option offered only beside a server_id value was refused at every
        // submit, the form's and shared_folder_set's (Gobelijn 2026-12-16); away from a create, every server's areas,
        // each offered while its own server is the one chosen beside it.
        Select<Integer> area = Select.of(SharedFolderModel.AREA_ID)
            .options(OptionSource.dynamic(SharedFolderParts::areas))
            .presentation(Select.Presentation.CARDS).clearable(true).build();
        // Another machine's folder (board FO153 screen 5): how it gives it out, then where, each of its kind's
        // versions offered under it; an area and a size limit only for a folder on this server.
        Select<String> remoteKind = Select.of(SharedFolderModel.REMOTE_KIND)
            .options(OptionSource.dynamic(context -> remoteKinds())).presentation(Select.Presentation.CARDS)
            .clearable(true).build();
        Select<String> remoteVersion = Select.of(SharedFolderModel.REMOTE_VERSION)
            .options(OptionSource.dynamic(context -> remoteVersions())).clearable(true).build();
        String kindEntry = SharedFolderModel.REMOTE_KIND.getName();
        FormSpec.Builder fields = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.SHARED_FOLDER.of("sf_make"))
            .add(server)
            .add(Plain.of(SharedFolderModel.NAME))
            .add(area)
            .add(remoteKind)
            .add(SharedFolderModel.REMOTE_ADDRESS)
            .add(SharedFolderModel.REMOTE_IP)
            .add(SharedFolderModel.REMOTE_PATH)
            .add(SharedFolderModel.REMOTE_ACCOUNT)
            .add(SharedFolderModel.REMOTE_PASSWORD)
            .add(remoteVersion)
            .add(SharedFolderModel.REMOTE_OPTIONS)
            .add(SharedFolderModel.REMOTE_PRINCIPAL)
            .add(SharedFolderModel.REMOTE_UID)
            .add(SharedFolderModel.HOST_USER_TICKETS)
            .add(SharedFolderModel.REMOTE_KEYTAB)
            .add(SharedFolderModel.AWAY_SINCE)
            .add(SharedFolderModel.REMOTE_SEEN_AT)
            .add(SharedFolderModel.REMOTE_REFUSAL)
            .add(SharedFolderModel.QUOTA_BYTES)
            .add(SharedFolderModel.KEEPS_ACCESS)
            .showWhenEmpty(SharedFolderModel.AREA_ID.getName(), kindEntry)
            .showWhenEmpty(SharedFolderModel.QUOTA_BYTES.getName(), kindEntry)
            .showWhenEmpty(SharedFolderModel.KEEPS_ACCESS.getName(), kindEntry);
        List<String> kinds = new ArrayList<>();
        List<String> signing = new ArrayList<>();
        List<String> kerberos = new ArrayList<>();
        List<String> addressed = new ArrayList<>();
        for (RemoteFolderKind kind : RemoteFolderKinds.all()) {
            kinds.add(kind.token());
            if (kind.signsIn()) {
                signing.add(kind.token());
            }
            if (kind.offersKerberos()) {
                kerberos.add(kind.token());
            }
            if (kind.takesAddress()) {
                addressed.add(kind.token());
            }
        }
        fields.showWhen(SharedFolderModel.REMOTE_IP.getName(), kindEntry, addressed.toArray(String[]::new));
        for (Field<?, ?> remote : List.<Field<?, ?>>of(SharedFolderModel.REMOTE_ADDRESS, SharedFolderModel.REMOTE_PATH,
                SharedFolderModel.REMOTE_VERSION, SharedFolderModel.REMOTE_OPTIONS, SharedFolderModel.AWAY_SINCE,
                SharedFolderModel.REMOTE_SEEN_AT, SharedFolderModel.REMOTE_REFUSAL)) {
            fields.showWhen(remote.getName(), kindEntry, kinds.toArray(String[]::new));
        }
        for (Field<?, ?> account : List.<Field<?, ?>>of(SharedFolderModel.REMOTE_ACCOUNT,
                SharedFolderModel.REMOTE_PASSWORD)) {
            fields.showWhen(account.getName(), kindEntry, signing.toArray(String[]::new));
        }
        for (Field<?, ?> ticket : List.<Field<?, ?>>of(SharedFolderModel.REMOTE_PRINCIPAL, SharedFolderModel.REMOTE_UID,
                SharedFolderModel.HOST_USER_TICKETS, SharedFolderModel.REMOTE_KEYTAB)) {
            fields.showWhen(ticket.getName(), kindEntry, kerberos.toArray(String[]::new));
        }
        FormSpec form = fields.build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SharedFolderModel.NAME).build())
            .column(ColumnSpec.virtual(LIVES_ON_COLUMN, HohenheimMicrocopy.SHARED_FOLDER.of("sf_lives_on")).build())
            .column(ColumnSpec.virtual(APPS_COLUMN, HohenheimMicrocopy.SHARED_FOLDER.of("sf_used_by")).build())
            .column(ColumnSpec.fromField(SharedFolderModel.SERVER_ID).relation(server).hidden().build())
            .column(ColumnSpec.fromField(SharedFolderModel.OWNER_APP_ID).relation(owner).build())
            .build();
        ResourceList.Builder<Row> list = ResourceList.rows(table).chrome(ListChrome.MINIMAL)
            .search(SharedFolderModel.NAME).emptyDescription(HohenheimMicrocopy.SHARED_FOLDER.of("sf_empty"));
        for (String column : List.of(LIVES_ON_COLUMN, APPS_COLUMN)) {
            list.computed(Objects.requireNonNull(table.column(column)),
                (folder, request) -> cells(List.of(folder)).cell(folder, Objects.requireNonNull(
                    table.column(column))));
        }
        return PanelResource.builder(HohenheimIds.id("shared_folder"), HohenheimSlugs.SHARED_FOLDERS, FOLDER)
            .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_plural"))
            .recordLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sf_singular"))
            .description(HohenheimMicrocopy.SHARED_FOLDER.of("sf_nav_hint"))
            .icon(Icon.of("folder-tree"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(47)
            .showInNav(false)
            // A shared folder is made from its server's overview, where its folders are listed (FO153 screen 1).
            .parent(ResourceParent.of(HohenheimSlugs.HOSTS, SharedFolderModel.SERVER_ID).tab(RecordOverview.SLUG)
                .fixed())
            .reads(ResourceReads.rows().pageBatch((folders, access) -> cells(folders)))
            .form(ResourceForm.<Row>of(form).withoutQuickCreate()
                .createLead(request -> HohenheimMicrocopy.SHARED_FOLDER.of("sf_make_lead"))
                .lead((folder, access) -> folder.get(SharedFolderModel.ID) == null ? null
                    : new RecordLead(HohenheimMicrocopy.SHARED_FOLDER.of("sf_on_server")
                        .withArg("server", serverNameOf(folder)), null))
                .createLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sf_make_submit"))
                .landingTab(HohenheimSlugs.Tab.SUMMARY)
                .build())
            .list(list.build())
            .writes(ResourceMutations.rows().create().update().delete().build())
            .deleteConfirmation(DeleteConfirmation.<Row>of(deleteBody(null))
                .forRow((folder, request) -> deleteBody(folder)))
            // Repair access (FO183 screen 7 draws it on the area's line, not built yet): the folder's own record band.
            .actions(List.of(SharedFolderActions.placed(), SharedFolderActions.makeAgainPlaced()))
            .tabs(ResourceTabs.<Row>of(List.<RecordTab<Row>>of(new SharedFolderPage())).withHistory()
                .withContributions())
            .build();
    }

    /**
     * The shared folders shared with the person reading (/manage, FO183 screen 2): each its one page, where he reads how
     * he opens it from his computers and makes his file passwords, never its server's facts; in his sidebar while he
     * may open one.
     */
    public static @NonNull PanelResource<Row> manage() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SharedFolderModel.NAME).build())
            .build();
        PanelResource.Builder<Row> twin = PanelResource.builder(ManageTwin.id("shared_folder"),
                HohenheimSlugs.SHARED_FOLDERS, FOLDER)
            .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_plural"))
            .recordLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sf_singular"))
            .description(HohenheimMicrocopy.SHARED_FOLDER.of("sf_nav_hint"))
            .icon(Icon.of("folder-tree"))
            .navOrder(47);
        return ManageTwin.listed(twin, TenantScopes.SHARED_FOLDERS,
                ResourceTabs.<Row>of(List.<RecordTab<Row>>of(new SharedFolderPage())),
                access -> HohenheimAccess.reachesAny(access, SharedFolderModel.MODEL_ID,
                    HohenheimCapabilities.FILES_READ))
            .reads(ResourceReads.rows())
            .form(ResourceForm.<Row>of(FormSpec.builder().add(Plain.of(SharedFolderModel.NAME)).build())
                .bindings(List.of(ResourceFieldBinding.of(SharedFolderModel.NAME.getName(),
                    FieldAccess.alwaysReadonly())))
                .lead((folder, access) -> folder.get(SharedFolderModel.ID) == null ? null
                    : new RecordLead(HohenheimMicrocopy.SHARED_FOLDER.of("sf_on_server")
                        .withArg("server", serverNameOf(folder)), null))
                .landingTab(HohenheimSlugs.Tab.SUMMARY)
                .build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(SharedFolderModel.NAME)
                .emptyDescription(HohenheimMicrocopy.SHARED_FOLDER.of("sf_empty")).build())
            .build();
    }

    /**
     * Names the folder, that its files go with it on its server's own storage, and who it is shared with beside
     * whoever manages its server: they can no longer open it.
     *
     * @param folder the folder, null for the record-less fallback
     */
    private static @NonNull ConfirmationSpec deleteBody(@Nullable Row folder) {
        if (folder == null) {
            return DeleteConfirmation.body(HohenheimMicrocopy.SHARED_FOLDER.of("sf_delete_confirm"));
        }
        String shared = DeleteImpact.join(DeleteImpact.folderSharedWith(folder.get(SharedFolderModel.ID)));
        Microcopy body = HohenheimMicrocopy.SHARED_FOLDER
            .of(shared.isEmpty() ? "sf_delete_confirm_named" : "sf_delete_confirm_shared")
            .withArg("name", String.valueOf((Object) folder.get(SharedFolderModel.NAME)));
        Microcopy goes = shared.isEmpty() ? body : body.withArg("people", shared);
        for (Microcopy who : NfsOpeningParts.openTo(folder.get(SharedFolderModel.ID))) {
            goes = HohenheimMicrocopy.SHARED_FOLDER.of("nfs_delete_also").withArg("first", goes).withArg("who", who);
        }
        return DeleteConfirmation.body(goes);
    }

    /**
     * @return the storage areas of the server a create is made under as cards; elsewhere every server's, each offered
     *         under its own server
     */
    private static @NonNull List<FieldOption<Integer>> areas(@NonNull EditContext context) {
        Integer under = CmsSupport.requestedParentId(context.conduit(), HohenheimSlugs.HOSTS);
        List<FieldOption<Integer>> options = new ArrayList<>();
        (under == null ? StorageAreas.ofAll() : StorageAreas.ofServers(List.of(under))).forEach((serverId, areas) -> {
            for (StorageAreas.Area each : areas) {
                FieldOption<Integer> option = FieldOption.of(each.id(), each.name())
                    .withDescription(Microcopy.literal(each.root()));
                options.add(under != null ? option
                    : option.offeredWhen(SharedFolderModel.SERVER_ID.getName(), String.valueOf(serverId)));
            }
        });
        return options;
    }

    /** @return every kind of folder on another machine as a card: its name and what it means */
    private static @NonNull List<FieldOption<String>> remoteKinds() {
        return FieldOption.eachOf(RemoteFolderKinds.all(), RemoteFolderKind::token, RemoteFolderKind::label,
            RemoteFolderKind::description);
    }

    /** @return every version of every kind, each offered while its kind is the one chosen */
    private static @NonNull List<FieldOption<String>> remoteVersions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (RemoteFolderKind kind : RemoteFolderKinds.all()) {
            for (String version : kind.versions()) {
                options.add(FieldOption.of(version, version.equals(kind.versions().get(0))
                        ? HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_version_newest").withArg("version", version)
                        : Microcopy.literal(version))
                    .offeredWhen(SharedFolderModel.REMOTE_KIND.getName(), kind.token()));
            }
        }
        return options;
    }
}
