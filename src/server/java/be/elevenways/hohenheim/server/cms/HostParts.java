package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.DiskFill;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.CopiesRoom;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.protoblast.common.i18n.wording.ByteShare;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.host.HostCapacityView;
import be.elevenways.hohenheim.UsageCell;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.options.HostOptions;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.host.HostState;
import be.elevenways.hohenheim.host.HostStatusCell;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.LoopDirectIo;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.host.MemoryGuard;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.host.SshPenalties;
import be.elevenways.hohenheim.server.host.SystemMirror;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.OptionMeter;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.hohenheim.server.incus.IncusTrust;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.resource.RelatedPage;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.ResourceVerb;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.Computed;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.widget.common.data.UsageData;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BinaryOperator;

/**
 * Host inventory parts over stored evidence, explicit trust/lifecycle operations and two-phase enrollment writes.
 * Host identifiers and addresses are verbatim; state words resolve in the viewer's locale.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class HostParts {
    private static final String STATE_COLUMN = "state";
    private static final String PROCESSOR_COLUMN = "processor";
    private static final String MEMORY_COLUMN = "memory";
    private static final String DISK_COLUMN = "disk";
    private static final String RUNS_COLUMN = "runs";
    /** Request memo of every host's app and database counts: three queries per rendered list. */
    private static final IdentifierKey<Map<Integer, int[]>> RUNS_COUNTS = IdentifierKey.of("hohenheim", "host_runs");
    /** Request memo of every server's storage areas, which name its fullest disk: one query per rendered list. */
    private static final IdentifierKey<Map<Integer, List<StorageAreas.Area>>> AREAS =
        IdentifierKey.of("hohenheim", "host_areas");
    /** Form-only, never stored; secret, so it renders masked and a refused submit never echoes it back. */
    static final StringField INCUS_TRUST_TOKEN = StringField.builder("incus_trust_token").secret()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("incus_trust_token"))
        .help(HohenheimMicrocopy.HELP.of("incus_trust_token")).build();
    static final List<String> LOCAL_IMMUTABLE = List.of(HostModel.NAME.getName(), HostModel.RUNTIME.getName(),
        HostModel.SSH_TARGET.getName(), HostModel.INCUS_URL.getName());
    public static final Operation<Row, Void, Integer> DELETE = Operation.declare(HohenheimIds.id("delete_server"))
        .happened(OperationSentences.of("delete_server"))
        .label(CmsMicrocopy.of("delete"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_server_description"))
        .one(SubjectType.record(HostModel.REF)).verb(OperationVerb.DELETE)
        .gate(HohenheimSources.OPERATOR)
        .result(Integer.class).facts(OperationFact.DESTRUCTIVE).command(CmsCommands.TRANSACTIONAL).register();

    /** Measures a host now; {@code test} on a host's code. */
    public static final Operation<Row, Void, Microcopy> PROBE = HostLifecycleActions.PROBE;

    /** Preflights a host and admits one waiting for admission; an admitted or paused host is only checked again. */
    public static final Operation<Row, Void, Microcopy> CHECK = HostLifecycleActions.CHECK;

    /** Stops new apps landing on an admitted host while what runs there keeps running. */
    public static final Operation<Row, Void, Microcopy> PAUSE = HostLifecycleActions.CORDON;

    /** Pauses an admitted host, then moves every app off it. */
    public static final Operation<Row, Void, Microcopy> MOVE_APPS_OFF = HostLifecycleActions.DRAIN;

    /** Ends a host's pause. */
    public static final Operation<Row, Void, Microcopy> RESUME = HostLifecycleActions.UNCORDON;

    /** Removes the shared objects other controllers left on an Incus host. */
    public static final Operation<Row, Void, Microcopy> CLEAN_LEFTOVERS = HostLifecycleActions.REAP;

    /** Reads, confirms or adopts a host's SSH host key by the fingerprint the caller compared. */
    public static final Operation<Row, ?, Microcopy> TRUST_SSH = HostTrustActions.TRUST_SSH;

    /** Reads, confirms or adopts an Incus daemon's certificate by the fingerprint the caller compared. */
    public static final Operation<Row, ?, Microcopy> TRUST_INCUS = HostTrustActions.TRUST_INCUS;

    /** Makes a new SSH client key for one host. */
    public static final Operation<Row, Void, Microcopy> NEW_SSH_KEY = HostTrustActions.ROTATE_SSH;

    /** Makes a new Incus client certificate for one host. */
    public static final Operation<Row, Void, Microcopy> NEW_INCUS_CERT = HostTrustActions.ROTATE_INCUS;

    /** Registers an existing mount point of a host as a storage area. */
    public static final Operation<Row, ?, Microcopy> REGISTER_AREA = StorageAreaActions.REGISTER;

    /** Gives up an empty storage area of a host. */
    public static final Operation<Row, ?, Microcopy> UNREGISTER_AREA = StorageAreaActions.UNREGISTER;

    /** Takes what is at a storage area's root now as its data. */
    public static final Operation<Row, ?, Microcopy> ACCEPT_AREA_DATA = StorageAreaActions.ACCEPT;
    /** Says that the disk at a storage area is new and empty ({@link StorageAreaActions}). */
    public static final Operation<Row, ?, Microcopy> ACCEPT_NEW_STORAGE = StorageAreaActions.ACCEPT_NEW;

    /** Gives a storage area of a host another name. */
    public static final Operation<Row, ?, Microcopy> RENAME_AREA = StorageAreaActions.RENAME;

    /** Sets a server's Kerberos for the NFS folders of other machines it mounts (server_kerberos_set). */
    public static final Operation<Row, ?, Microcopy> SET_KERBEROS = ServerKerberosActions.SET;

    /** Previews a disk pool of a host's drives; nothing is touched. */
    public static final Operation<Row, ?, Microcopy> PREVIEW_POOL = DiskPoolActions.PREVIEW;

    /** Makes a disk pool of a host's drives. */
    public static final Operation<Row, ?, Microcopy> MAKE_POOL = DiskPoolActions.MAKE;

    /** Previews replacing a drive of a disk pool; nothing is touched. */
    public static final Operation<Row, ?, Microcopy> PREVIEW_REPLACE_POOL_DRIVE = DiskPoolActions.PREVIEW_REPLACE;

    /** Replaces a drive of a disk pool. */
    public static final Operation<Row, ?, Microcopy> REPLACE_POOL_DRIVE = DiskPoolActions.REPLACE;

    /** Takes a disk pool apart on request. */
    public static final Operation<Row, ?, Microcopy> TAKE_APART_POOL = DiskPoolActions.TAKE_APART;

    /** Previews adding drives to a disk pool; nothing is touched. */
    public static final Operation<Row, ?, Microcopy> PREVIEW_ADD_POOL_DRIVES = DiskPoolActions.PREVIEW_ADD;

    /** Adds drives to a disk pool and grows it over them. */
    public static final Operation<Row, ?, Microcopy> ADD_POOL_DRIVES = DiskPoolActions.ADD;

    /** Previews switching a disk pool's spare reserve; nothing is touched. */
    public static final Operation<Row, ?, Microcopy> PREVIEW_POOL_RESERVE = DiskPoolActions.PREVIEW_RESERVE;

    /** Switches a disk pool's spare reserve on or off. */
    public static final Operation<Row, ?, Microcopy> SET_POOL_RESERVE = DiskPoolActions.SET_RESERVE;

    /** Previews opening a closed disk pool without a drive that is away; nothing is touched. */
    public static final Operation<Row, ?, Microcopy> PREVIEW_OPEN_POOL_WITHOUT = DiskPoolActions.PREVIEW_OPEN_WITHOUT;

    /** Opens a closed disk pool without a drive that is away. */
    public static final Operation<Row, ?, Microcopy> OPEN_POOL_WITHOUT = DiskPoolActions.OPEN_WITHOUT;

    /** Checks one drive of a disk pool now, beside its schedule. */
    public static final Operation<Row, ?, Microcopy> CHECK_POOL_DRIVE = DiskPoolActions.CHECK;

    /** Stops the running check of one drive of a disk pool. */
    public static final Operation<Row, ?, Microcopy> STOP_POOL_CHECK = DiskPoolActions.STOP_CHECK;

    /** Previews giving the server's own system mirror its second half. */
    public static final Operation<Row, ?, Microcopy> PREVIEW_MIRROR_HALF = DiskPoolActions.PREVIEW_MIRROR;

    /** Gives the server's own system mirror its second half and follows the rebuild. */
    public static final Operation<Row, ?, Microcopy> GIVE_MIRROR_HALF = DiskPoolActions.MIRROR;

    /** Reads every drive of a host a pool of drives as they are may take, kept for its making; nothing is touched. */
    public static final Operation<Row, ?, Microcopy> READ_POOL_DRIVES = DiskPoolActions.READ;

    /** Installs the programs a server lacks, as its page lists them, through its privileged helper. */
    public static final Operation<Row, Void, Microcopy> INSTALL_MISSING_PROGRAMS = ServerProgramActions.INSTALL;

    /** Restarts a server, its apps coming back in their start order; {@code power} with the server's code. */
    public static final Operation<Row, Void, Microcopy> RESTART_SERVER = ServerRestartActions.RESTART;

    /** Removes the old volumes a server's own list keeps; {@code delete} with the server's code and old_volumes. */
    public static final Operation<Row, Void, Integer> DROP_OLD_VOLUMES = ServerLeftovers.DROP_OLD_VOLUMES;

    /** Removes the folders of deleted sites the server keeps; {@code delete} with the server's code and site_files. */
    public static final Operation<Row, Void, Integer> DROP_LEFT_SITE_FILES = ServerLeftovers.DROP_LEFT_SITE_FILES;

    static {
        OperationHandlers.attach(DELETE)
            .availability(Availability.batch((servers, access) -> DeleteImpact.hostsInUse(servers))).handle(call -> {
            IncusTrust.releaseAfterRemoval(call.subject());
            // Its task sandboxes go through their own destroy first: their rows name it (RESTRICT).
            if (!Sandboxes.destroyAllOn(call.subject().get(HostModel.ID))) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("sandboxes_not_removed"));
            }
            // The server's screen link goes with it: a page still open on it stops at once.
            ServerScreenLinks.end(call.subject(), call.subjectAccess());
            Models.get(HostModel.class).delete(call.subject());
            HostOptions.refresh();
            return 1;
        });
        // A server's read says what its privileged helper does, asked again when its answer is stale (F37), and asks
        // the server's heartbeat to read it again when that helper became level (ServerHeartbeats; the read never reads
        // it itself), its storage areas: kind, what each offers, its room (StorageAreas), and on an Incus server its
        // storage
        // pools with their driver and room, read from the daemon now (IncusPools), its drives as the storage sweep
        // last read them (HostDrives), its disk pools as the machine last told them (DiskPools) and the programs its
        // last check did not find (ServerProgramCheck). One registration per model.
        RecordReadLines.register(HostModel.MODEL_ID, HostParts.class, (keys, access) -> {
            Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>(PrivilegedHelperCheck.readLines(keys,
                access, ServerHeartbeats::askNow));
            BinaryOperator<List<RecordReadLines.Line>> both = (helper, more) -> {
                List<RecordReadLines.Line> joined = new ArrayList<>(helper);
                joined.addAll(more);
                return joined;
            };
            StorageAreas.readLines(keys, access).forEach((key, areas) -> lines.merge(key, areas, both));
            // What copies from before releases hold on each of them, and until when (CopiesRoom).
            CopiesRoom.serverLines(keys, access).forEach((key, copies) -> lines.merge(key, copies, both));
            IncusPools.readLines(keys, access).forEach((key, pools) -> lines.merge(key, pools, both));
            // Each of its btrfs pools Hohenheim is counting again, none while every one counts (IncusRootDiskCount).
            IncusRootDiskCount.readLines(keys, access).forEach((key, counting) -> lines.merge(key, counting, both));
            HostDrives.readLines(keys, access).forEach((key, drives) -> lines.merge(key, drives, both));
            // What it runs from: its system mirror, each half by drive, and its state (SystemMirror).
            SystemMirror.readLines(keys, access).forEach((key, mirror) -> lines.merge(key, mirror, both));
            HostDevices.readLines(keys, access).forEach((key, devices) -> lines.merge(key, devices, both));
            ServerScreens.readLines(keys, access).forEach((key, screen) -> lines.merge(key, screen, both));
            DiskPools.readLines(keys, access).forEach((key, pools) -> lines.merge(key, pools, both));
            ServerProgramCheck.readLines(keys, access).forEach((key, programs) -> lines.merge(key, programs, both));
            // Its install media, ready, in flight or ended, as its Install media tab draws them (HostMediaTab).
            HostMediaTab.readLines(keys, access).forEach((key, media) -> lines.merge(key, media, both));
            // Its machine's temperatures and fans (board FO187): what is how hot, each fan and what it cools.
            ServerCooling.readLines(keys, access).forEach((key, cooling) -> lines.merge(key, cooling, both));
            // Its machine's processor boost: on or off as it said, left to it or held off by Hohenheim.
            ProcessorBoost.readLines(keys, access).forEach((key, boost) -> lines.merge(key, boost, both));
            // Its machine's graphics cards' speed: each card's level as it said, left to it or kept at its lowest.
            CardSpeed.readLines(keys, access).forEach((key, speed) -> lines.merge(key, speed, both));
            // Its machine's sshd: what it exempts from its penalties as it answered, the addresses never banned.
            SshPenalties.readLines(keys, access).forEach((key, ssh) -> lines.merge(key, ssh, both));
            // Whether its sshd refuses every password it asks for, who keeps it from that, or a refusal.
            SshPasswords.readLines(keys, access).forEach((key, ssh) -> lines.merge(key, ssh, both));
            // Every key that opens an account of it over SSH: whose, since when, last used and from where.
            ServerSshKeysTab.readLines(keys, access).forEach((key, ssh) -> lines.merge(key, ssh, both));
            // Its memory guard: whether it runs, why not, and what it did last.
            MemoryGuard.readLines(keys, access).forEach((key, guard) -> lines.merge(key, guard, both));
            // A storage root in a loop file it refuses to write directly, none while there is no such root.
            LoopDirectIo.readLines(keys, access).forEach((key, loops) -> lines.merge(key, loops, both));
            // The updates of its operating system: what waits, the nightly switch, a restart, its newest installs.
            SystemOperations.readLines(keys, access).forEach((key, updates) -> lines.merge(key, updates, both));
            // What it is doing as the minute sampler last read it, its filesystems and its apps' last minute.
            UsageReads.readLines(keys, access).forEach((key, usage) -> lines.merge(key, usage, both));
            // What removals left there that no app's page names: old volumes, removed shared folders' directories,
            // deleted sites' folders.
            ServerLeftovers.readLines(keys, access).forEach((key, left) -> lines.merge(key, left, both));
            // Its Kerberos for the NFS folders of other machines it mounts: realm, domain, KDCs, a keytab held or not.
            ServerKerberosActions.readLines(keys, access).forEach((key, kerberos) -> lines.merge(key, kerberos, both));
            // How fast its machine is, as its Speed tab says it: each number, the weekly hour, a run going, the runs.
            SpeedTab.readLines(keys, access).forEach((key, speed) -> lines.merge(key, speed, both));
            // The names it keeps pointing at its own address: each one's state and where it reports.
            DynamicDnsNameParts.readLines(keys, access).forEach((key, names) -> lines.merge(key, names, both));
            return lines;
        });
    }

    /** THE glyph of a host: its panel's, and the one a host pick's option wears in its standing's tone. */
    private static final Icon HOST_ICON = Icon.of("server");

    /**
     * The server records of the servers this one manages, as it keeps them: opened on this page for their Speed and
     * System tabs, whose presses run where that machine lives, under the strip that server's page in the Servers list
     * shows too (SameServerTab); the Hosts list stays this server's own.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("server"),
            access -> List.copyOf(ClusterLists.rows(Models.get(HostModel.class), HostModel.MODEL_ID)),
            "held_band_servers", "list_server_record_count")
        .opens((row, request) -> row instanceof KeptRow kept ? CmsRoutes.subpage(request.panelSlug(),
            HohenheimSlugs.HOSTS, kept.listKey(), HohenheimSlugs.Tab.SPEED) : null)
        .build();

    private HostParts() {}

    /**
     * The delete dialog of one host: an Incus host's names the trust entry this controller holds on its daemon, which
     * the removal gives back (IncusTrust.releaseAfterRemoval), and the command that removes it by hand when the host
     * cannot be reached then.
     */
    public static @NonNull ConfirmationSpec deleteBody(@NonNull Row host) {
        String fingerprint = IncusTrust.ownEntryOf(host);
        return DeleteConfirmation.body(fingerprint == null ? HohenheimMicrocopy.SERVER.of("delete_confirm")
            : HohenheimMicrocopy.SERVER.of("delete_confirm_incus_trust").withArg("fingerprint", fingerprint));
    }

    public static @NonNull PanelResource<Row> admin() {
        List<PanelAction<Row>> actions = new ArrayList<>(HostTrustActions.placed());
        actions.addAll(HostLifecycleActions.placed());
        actions.addAll(StorageAreaActions.acceptPlaced());
        actions.add(ServerProgramActions.placed());
        actions.add(ServerRestartActions.placed());
        actions.add(SystemOperations.memoryGuardPlaced());
        actions.add(SystemOperations.sshPasswordsPlaced());
        actions.addAll(ServerLeftovers.placed());
        // The presses of its overview on its own change: its serving switches (FO183 screen 1), a fan's choice (FO187).
        actions.add(ServedFolderScreens.SERVE_SWITCH);
        List<ResourceFieldBinding> bindings = new ArrayList<>();
        for (String identity : LOCAL_IMMUTABLE) bindings.add(ResourceFieldBinding.of(identity,
            FieldAccess.customRecordAware((access, record) -> local(record)
                ? FieldAccess.Decision.READONLY : FieldAccess.Decision.EDITABLE)
                // Never hidden: every stored server reads its identity.
                .readableWhere(ctx -> null)));
        bindings.add(ResourceFieldBinding.of(INCUS_TRUST_TOKEN.getName(),
            FieldAccess.customRecordAware((access, record) -> local(record)
                ? FieldAccess.Decision.HIDDEN : FieldAccess.Decision.EDITABLE)));
        // SFTP runs where Hohenheim itself runs: its switch is the local server's alone.
        bindings.add(ResourceFieldBinding.of(HostModel.SERVES_SFTP.getName(),
            FieldAccess.customRecordAware((access, record) -> local(record)
                ? FieldAccess.Decision.EDITABLE : FieldAccess.Decision.HIDDEN)));
        return PanelResource.builder(HohenheimIds.id("server"), HohenheimSlugs.HOSTS, SubjectType
            .record(HostModel.REF))
            .label(HohenheimMicrocopy.SERVER.of("plural")).recordLabel(HohenheimMicrocopy.SERVER.of("singular"))
            .description(HohenheimMicrocopy.SERVER.of("nav_hint"))
            .navGroup(NavGroup.DEFAULT).navOrder(40).icon(HOST_ICON)
            .form(ResourceForm.<Row>of(formSpec()).bindings(bindings).landingTab(RecordOverview.SLUG)
                .tabLabel(HohenheimMicrocopy.APP_OVERVIEW.of("configuration"))
                // Running since, beside the name (board FO158 screen 1): of a server read lately, never an old reading.
                .lead((server, access) -> {
                    Microcopy since = server.get(HostModel.ID) == null ? null : UsageScreens.runningSince(server);
                    return since == null ? null : new RecordLead(since, null);
                }).build())
            .list(hostList(tableSpec()))
            .reads(ResourceReads.rows().mapCells((row, column) -> "host_status".equals(column.name())
                    ? statusCellOf(row) : HostModel.NAME.getName().equals(column.name()) && local(row)
                    ? SystemTab.nameOf(row) : null)
                // The server Hohenheim itself runs on is the row "local", a linked one's too: named as that server is.
                .titles(rows -> {
                    int controllerId = HostModel.localHostId();
                    return rows.stream().map(row -> Microcopy.literalOrNull(SystemTab.nameOf(row, controllerId)))
                        .toList();
                }))
            .writes(ResourceMutations.rows().create(call -> HostInventoryWrites.create(call.values(), call.merged()))
                .update(call -> {
                    HostInventoryWrites.update(call.record(), call.values(), call.merged());
                    return null;
                })
                .delete(DELETE).scopeVerifiedBeforeWrite().ownsWriteEnvelope(ResourceVerb.CREATE,
                        ResourceVerb.UPDATE).build())
            .deleteConfirmation(DeleteConfirmation.<Row>of(DeleteConfirmation.body(
                    HohenheimMicrocopy.SERVER.of("delete_confirm")))
                .forRow((host, request) -> deleteBody(host)))
            .actions(actions)
            .tabs(ResourceTabs.<Row>of(tabs()).withHistory().historyInStrip().withContributions())
            .relatedPages(RelatedPage.toPeer(HohenheimSlugs.RECONCILE_FINDINGS),
                RelatedPage.toPeer(HohenheimSlugs.DYNAMIC_DNS_NAMES))
            .opensHeld(HELD)
            .build();
    }

    /** @return the server's tabs; its networks of its own are a band on its overview (HostOverviewState) */
    private static @NonNull List<RecordTab<Row>> tabs() {
        return List.of(LinkedServerPage.overviewOfHeld(), RecordOverview.<Row>fields(RecordOverview.SLUG,
                HohenheimMicrocopy.SERVER.of("overview")).withoutFields().widgets(HostOverviewState::widgets),
            new HostMediaTab(), new ServerScreenActions.Tab(), new SpeedTab(), new SystemTab(),
            new ServerPackagesPage(), new ServerSshKeysTab(), new RecoverySheetTab(), new MakePoolPage(),
            new MakePoolPage.Drives());
    }

    static boolean local(@Nullable Object record) {
        return record instanceof Row row && HostService.LOCAL_HOST_NAME.equals(row.get(HostModel.NAME));
    }

    static FormSpec formSpec() {
        FormSpec.Builder form = FormSpec.builder().createTitle(HohenheimMicrocopy.SERVER.of("create_title"))
            .add(HostModel.NAME).add(FieldFormEntryRegistry.INSTANCE.deriveEntry(HostModel.RUNTIME))
            .add(HostModel.SSH_TARGET).add(HostModel.INCUS_URL).add(INCUS_TRUST_TOKEN)
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(HostModel.POSTURE))
            .add(HostModel.PUBLIC_IPV4).add(HostModel.PUBLIC_IPV6).add(HostModel.LAN_PARENT)
            .add(HostModel.SERVES_FOLDERS).add(HostModel.SERVES_SFTP)
            .add(HostModel.TAKES_BACKUPS).add(HostModel.BACKUPS_AREA);
        // What enrolling grants depends on the runtime chosen. One notice per runtime, each shown only under its own,
        // because a Computed is resolved once on the server and never again when the runtime changes in the browser.
        for (String runtime : HostModel.RUNTIME.getValues().keySet()) {
            StringField notice = StringField.builder("trust_notice_" + runtime)
                .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("trust_notice")).visibleIn(EditView.CREATE).build();
            form.add(Computed.of(notice, values -> CmsSupport.resolvedTextOrDefault(
                    HohenheimMicrocopy.SERVER.of("trust_notice_body").withFilter("runtime", runtime)))
                    .dependsOn(HostModel.RUNTIME.getName()).build())
                .showWhen(notice.getName(), HostModel.RUNTIME.getName(), runtime);
        }
        // Only an Incus host puts a machine on its local network.
        form.showWhen(HostModel.LAN_PARENT.getName(), HostModel.RUNTIME.getName(), HostModel.RUNTIME_INCUS);
        return form.section(FormSection.advanced(HostModel.PUBLIC_IPV4.getName(),
                HostModel.PUBLIC_IPV6.getName(), HostModel.LAN_PARENT.getName())).build();
    }

    /**
     * What each machine takes, what it is doing now (processor, memory in use, its fullest disk: board FO158 screen 5,
     * from the reading stored on its record) and what it runs, with the fix for one that cannot run apps yet in the
     * band above. What it reserved is said on its page and in the host pick, where placement is decided. The public
     * address, runtime, ssh target and the raw admission token stay searchable or filterable behind the picker.
     */
    static TableSpec<Row> tableSpec() {
        return TableSpec.<Row>builder()
            // When it was last seen sits under the name, as a card line does.
            .column(ColumnSpec.fromField(HostModel.NAME).filterable().subtext("host_status").build())
            .column(ColumnSpec.fromField(HostModel.PUBLIC_IPV4).hidden().build())
            // Who may run here sits under what it takes, the one verdict it bounds; the board's sixth column is Runs.
            .column(ColumnSpec.virtual(STATE_COLUMN, HohenheimMicrocopy.HOST_LIST.of("state_column"))
                .renderer(HohenheimTemplateIds.CELL_STATE_LINE).subtext(HostModel.POSTURE.getName()).build())
            .column(ColumnSpec.virtual("host_status", HohenheimMicrocopy.SERVER.of("host_status"))
                .renderer(HohenheimTemplateIds.CELL_HOST_STATUS).hidden().build())
            .column(ColumnSpec.virtual(PROCESSOR_COLUMN, HohenheimMicrocopy.HOST_LIST.of("processor_column"))
                .renderer(HohenheimTemplateIds.CELL_USAGE).build())
            .column(ColumnSpec.virtual(MEMORY_COLUMN, HohenheimMicrocopy.HOST_LIST.of("memory_column"))
                .renderer(HohenheimTemplateIds.CELL_USAGE).build())
            .column(ColumnSpec.virtual(DISK_COLUMN, HohenheimMicrocopy.HOST_LIST.of("fullest_disk_column"))
                .renderer(HohenheimTemplateIds.CELL_USAGE).build())
            .column(ColumnSpec.virtual(RUNS_COLUMN, HohenheimMicrocopy.HOST_LIST.of("runs_column")).build())
            .column(ColumnSpec.fromField(HostModel.POSTURE).filterable().hidden().build())
            .column(ColumnSpec.fromField(HostModel.RUNTIME).filterable().hidden().build())
            .column(ColumnSpec.fromField(HostModel.SSH_TARGET).filterable().copyable().hidden().build())
            .column(ColumnSpec.fromField(HostModel.ADMISSION).filterable().hidden().build())
            .filter(FilterSpec.leaf(HostModel.NAME, CoreTypes.CONTAINS)
                    .label(FieldLabels.labelFor(HostModel.NAME)).build())
            .filter(FilterSpec.leaf(HostModel.RUNTIME, CoreTypes.EQUALS)
                    .label(FieldLabels.labelFor(HostModel.RUNTIME)).build())
            .filter(FilterSpec.leaf(HostModel.ADMISSION, CoreTypes.EQUALS)
                    .label(FieldLabels.labelFor(HostModel.ADMISSION)).build())
            .filter(FilterSpec.leaf(HostModel.SSH_TARGET, CoreTypes.CONTAINS)
                    .label(FieldLabels.labelFor(HostModel.SSH_TARGET)).build())
            .build();
    }

    private static @NonNull ResourceList<Row> hostList(@NonNull TableSpec<Row> table) {
        return ResourceList.rows(table).chrome(ListChrome.MINIMAL).facets()
            .search(HostModel.NAME, HostModel.SSH_TARGET, HostModel.PUBLIC_IPV4, HostModel.PUBLIC_IPV6)
            .widgets(scope -> AttentionCollector.band(AttentionCollector.hosts()))
            .computed(Objects.requireNonNull(table.column(STATE_COLUMN)), (row, request) -> stateCellOf(row))
            .computed(Objects.requireNonNull(table.column(PROCESSOR_COLUMN)), (row, request) -> processorCellOf(row))
            .computed(Objects.requireNonNull(table.column(MEMORY_COLUMN)), (row, request) -> memoryInUseCellOf(row))
            .computed(Objects.requireNonNull(table.column(DISK_COLUMN)), (row, request) -> fullestDiskCellOf(row,
                request.conduit().memo(AREAS, StorageAreas::ofAll)))
            .computed(Objects.requireNonNull(table.column(RUNS_COLUMN)), HostParts::runsCellOf)
            .build();
    }

    /** What the host takes and why, in the words of its one verdict ({@link HostVerdict}). */
    static @NonNull StateLineCell stateCellOf(@NonNull Row server) {
        return HostVerdict.of(server).cell();
    }

    /** Booked memory against the bookable budget, from the same ledger the host's overview and placement read. */
    static @NonNull UsageCell memoryCellOf(@NonNull Row server) {
        HostCapacityView capacity = capacityOf(server);
        if (!measured(capacity)) {
            return new UsageCell(false, 0, HohenheimMicrocopy.HOST_LIST.of(capacity != null && capacity.stale()
                ? "reading_stale" : "reading_unmeasured"));
        }
        int percent = UsageData.percentOf(capacity.bookedMb(), capacity.budgetMb());
        return new UsageCell(true, percent, bookedText(capacity));
    }

    /**
     * Its processor now, as the minute reading stored it: the share of every core busy, its meter retinting where a
     * disk's does. A server not read lately says it has no reading, never an old figure as now.
     */
    static @NonNull UsageCell processorCellOf(@NonNull Row server) {
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        Long share = usage == null || usage.cores() <= 0 ? null : HostReadings.shareOf(usage.processorCores(),
            usage.cores());
        if (share == null) {
            return noReading();
        }
        return metered((int) Math.min(100, share), HohenheimMicrocopy.HOST_LIST.of("processor_share")
            .withArg("share", Percent.of(share)).withArg("cores", usage.cores()));
    }

    /** Its memory in use now against its total, as the minute reading stored it; no reading for one not read lately. */
    static @NonNull UsageCell memoryInUseCellOf(@NonNull Row server) {
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        if (usage == null || usage.totalBytes() <= 0) {
            return noReading();
        }
        return metered(UsageData.percentOf(usage.usedBytes(), usage.totalBytes()),
            HohenheimMicrocopy.HOST_LIST.of("memory_in_use")
                .withArg("share", new ByteShare(usage.usedBytes(), usage.totalBytes())));
    }

    /**
     * Its fullest filesystem that matters, named, as the minute reading stored it; a server that reading never covers
     * ({@link HostReadings#measurable}) shows its heartbeat's disk while it answers. No reading otherwise.
     */
    static @NonNull UsageCell fullestDiskCellOf(@NonNull Row server,
                                                @NonNull Map<Integer, List<StorageAreas.Area>> areas) {
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        HostReadings.Filesystem fullest = usage == null ? null : usage.fullest();
        if (fullest != null) {
            return metered(DiskFill.meterPercent(fullest.usedBytes(), fullest.sizeBytes()),
                HohenheimMicrocopy.HOST_LIST.of("fullest_disk")
                    .withArg("disk", UsageTrouble.diskName(UsageTrouble.diskNames(areas.getOrDefault(
                        (Integer) server.get(HostModel.ID), List.of())), fullest.mount()))
                    .withArg("share", new ByteShare(fullest.usedBytes(), fullest.sizeBytes())));
        }
        HostDisk.Reading reading = HostReadings.measurable(server) ? null : HostDisk.storedOf(server);
        if (reading == null || !reading.fresh() || statusCellOf(server).state().unanswering()) {
            return noReading();
        }
        DiskSpace space = reading.space();
        return metered(DiskFill.meterPercent(space.usedBytes(), space.totalBytes()),
            HohenheimMicrocopy.HOST_LIST.of("fullest_disk")
                .withArg("disk", HohenheimMicrocopy.SERVER_OVERVIEW.of("disk_capacity"))
                .withArg("share", new ByteShare(space.usedBytes(), space.totalBytes())));
    }

    /** @return the cell of a figure without a reading of now: words, no meter */
    private static @NonNull UsageCell noReading() {
        return new UsageCell(false, 0, HohenheimMicrocopy.USAGE.of("no_reading"));
    }

    /** @return a measured cell whose meter retints where a disk's fill does (DiskFill: 85 and 95) */
    private static @NonNull UsageCell metered(int percent, @NonNull Microcopy text) {
        return new UsageCell(true, percent, text, DiskFill.HIGH.fromPercent(), DiskFill.CRITICAL.fromPercent());
    }

    /** @return a disk's used bytes against its size in words, the one way the list and the host pick say it */
    private static @NonNull Microcopy diskUsedText(@NonNull DiskSpace space) {
        return HohenheimMicrocopy.HOST_LIST.of("disk_used")
            .withArg("used", space.usedBytes()).withArg("total", space.totalBytes());
    }

    /** @return the host's capacity ledger, null for a host without an id */
    private static @Nullable HostCapacityView capacityOf(@NonNull Row server) {
        Integer id = server.get(HostModel.ID);
        return id == null ? null : InstanceCapacity.viewOf(server, id);
    }

    /** @return whether the ledger carries a measured, positive budget to judge against */
    private static boolean measured(@Nullable HostCapacityView capacity) {
        return capacity != null && capacity.measured() && capacity.budgetMb() > 0;
    }

    private static @NonNull Microcopy bookedText(@NonNull HostCapacityView capacity) {
        return HohenheimMicrocopy.HOST_LIST.of("memory_booked")
            .withArg("booked", ByteUnit.MEGABYTE.bytes(capacity.bookedMb()))
            .withArg("budget", ByteUnit.MEGABYTE.bytes(capacity.budgetMb()));
    }

    /**
     * @return a linked server's host as a choice, named as that server keeps it: none of the facts
     *         {@link #hostOption} reads (state, capacity, disk) is this server's to read under another server's id
     */
    public static @NonNull FieldOption<Integer> heldHostOption(@NonNull Row host) {
        return FieldOption.of((Integer) host.get(HostModel.ID),
                Microcopy.literal(String.valueOf((Object) host.get(HostModel.NAME))))
            .withIcon(HOST_ICON.name());
    }

    /**
     * A host as a host pick offers it: its name, then the Hosts list's facts, read from the same verdict, capacity
     * ledger and disk reading the list draws: the standing's badge words as its line and, when measured, its booked
     * memory and then its disk as the option's meters (an unmeasured host says so in its line instead, a disk without a
     * fresh reading draws no meter); the host glyph wears the standing's tone, since a select option's tone shows on its
     * glyph alone.
     */
    public static @NonNull FieldOption<Integer> hostOption(@NonNull Row server) {
        StateLineCell state = stateCellOf(server);
        FieldOption<Integer> option = FieldOption.of((Integer) server.get(HostModel.ID),
                Microcopy.literal(String.valueOf((Object) server.get(HostModel.NAME))))
            .withIcon(HOST_ICON.name())
            .withTone(state.variant());
        HostCapacityView capacity = capacityOf(server);
        if (!measured(capacity)) {
            return option.withDescription(HohenheimMicrocopy.HOST_LIST.of("host_option_facts")
                .withArg("state", state.label()).withArg("memory", memoryCellOf(server).text()));
        }
        FieldOption<Integer> metered = option.withDescription(state.label()).withMeter(new OptionMeter(
            capacity.bookedMb(), capacity.budgetMb(), HohenheimMicrocopy.HOST_LIST.of("host_option_memory")
                .withArg("memory", bookedText(capacity))));
        HostDisk.Reading disk = HostDisk.storedOf(server);
        if (disk == null || !disk.fresh()) {
            return metered;
        }
        DiskSpace space = disk.space();
        return metered.withMeter(new OptionMeter(space.usedBytes(), space.totalBytes(),
            HohenheimMicrocopy.HOST_LIST.of("host_option_disk").withArg("disk", diskUsedText(space))));
    }

    /** How many apps and managed databases the host runs, a count of none left unsaid, counted once per list. */
    private static @NonNull String runsCellOf(@NonNull Row server, @NonNull PanelRequest request) {
        Conduit conduit = request.conduit();
        Map<Integer, int[]> counts = conduit.memo(RUNS_COUNTS, HostParts::runsCounts);
        int[] runs = counts.getOrDefault(server.get(HostModel.ID), new int[2]);
        Microcopy apps = HohenheimMicrocopy.HOST_LIST.of("apps_count").withArg("count", runs[0]);
        Microcopy databases = HohenheimMicrocopy.HOST_LIST.of("databases_count").withArg("count", runs[1]);
        Microcopy text = runs[0] == 0 && runs[1] == 0 ? HohenheimMicrocopy.HOST_LIST.of("runs_nothing")
            : runs[1] == 0 ? apps : runs[0] == 0 ? databases
            : HohenheimMicrocopy.HOST_LIST.of("runs_count").withArg("apps", apps).withArg("databases", databases);
        return text.asString(conduit);
    }

    /**
     * Host id to {apps, databases}: the workloads and stacks the Apps list counts as apps (never a generated database
     * container, engine or stack service) and the managed database records placed there.
     */
    private static @NonNull Map<Integer, int[]> runsCounts() {
        Map<Integer, int[]> counts = new HashMap<>();
        for (Row instance : Models.get(InstanceModel.class).find().all()) {
            if (!InstanceParts.isGenerated(instance)) {
                counts.computeIfAbsent(HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID)),
                    id -> new int[2])[0]++;
            }
        }
        for (Row stack : Models.get(StackModel.class).find().all()) {
            counts.computeIfAbsent(HostModel.canonicalHostId(stack.get(StackModel.HOST_ID)),
                    id -> new int[2])[0]++;
        }
        for (Row database : Models.get(DatabaseModel.class).find().all()) {
            counts.computeIfAbsent(HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID)),
                id -> new int[2])[1]++;
        }
        return counts;
    }

    static @NonNull HostStatusCell statusCellOf(@NonNull Row row) {
        Instant seen = row.get(HostModel.LAST_SEEN_AT);
        String iso = seen == null ? null : seen.toString();
        if (row.get(HostModel.QUARANTINED_AT) != null) return new HostStatusCell(HostState.QUARANTINED, null, iso);
        String error = row.get(HostModel.LAST_ERROR_KIND);
        if (error != null && !error.isBlank()) {
            return new HostStatusCell(HostState.ERROR, HostProbe.FailureKind.labelOf(error), iso);
        }
        if (seen == null) return new HostStatusCell(HostState.NEVER_PROBED, null, null);
        try {
            HostAdmission.requireRecentContact(row);
            return new HostStatusCell(HostState.OK, null, iso);
        } catch (Violations lapsed) {
            return new HostStatusCell(HostState.SILENT, null, iso);
        }
    }
}
