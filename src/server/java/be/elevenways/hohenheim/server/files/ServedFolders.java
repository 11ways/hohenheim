package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.host.FolderServing;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.pool.DiskPoolUnmountHook;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.security.VpnClientAccepts;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * THE mechanism of a server serving its shared folders to computers over SMB, and to those its NFS openings name over
 * NFS ({@link NfsOpenings}): its serving state ({@link ServedState})
 * computed whole from its switch ({@link HostModel#SERVES_FOLDERS}), its shared folders and their groups, the accounts
 * of every {@link ServedAccounts} source and its local network, then written through its helper
 * ({@link FolderServing}) with the server door in front of it, and both read back.
 *
 * AIDEV-NOTE: written when the switch, a folder or the local network's row changes (after the change committed), when
 * a source says its accounts changed ({@link #accountsChanged}), before a pool's place is unmounted and after it is
 * mounted again (a {@link DiskPoolUnmountHook}), before a folder is deleted, and by the minute's look
 * (SettleServedFolders), whose first run after a start is the write "at start". A server never switched on is never
 * touched: no read, no write. Its door goes up before Samba serves and comes down after Samba stopped.
 *
 * AIDEV-NOTE: an NT hash cannot be read back, so whether the hashes in force are the computed ones is known only for
 * what this process wrote ({@link #WRITTEN}); after a start the first look writes every server that serves once.
 * A state that cannot be computed (the local network not read yet, two sources naming one account) leaves what is in
 * force as it is and says why: refusing to write is an action too. A firewall that is off withdraws what is served:
 * the door is what keeps the folders to the local network.
 *
 * AIDEV-NOTE: NFS is judged apart from SMB: an NFS server that does not do as set (one somebody else runs there, a
 * helper that knows none) is said and alerted as not as set ({@link Unsettled#nfsOnly}), while the folders' SMB
 * addresses, read back in force, go on being offered.
 *
 * AIDEV-NOTE: serving is the MACHINE's (ServerMachines): one Samba and one door per machine, so its state is computed
 * whole from every record of the machine that is switched on, to the machine's local network
 * (LocalNetworks#ofMachine: a Docker row serves to the network its Incus row holds), and what was written is kept per
 * machine. Each switched-on record settles that one state, one machine at a time; each record keeps its own latch.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class ServedFolders {

    /** The latch subject of a server's serving ({@link HostAlerts}): settled, or not as set. */
    public static final String LATCH = "served";

    /** Its hook before a pool's place is unmounted, and after it is mounted again. */
    public static final Identifier HOOK = HohenheimIds.id("served_folders");

    private static final String TOGGLED = "hohenheim.served-folders.toggled";

    /** One machine's settles go one at a time. */
    private static final KeyedLocks<String> LOCKS = new KeyedLocks<>();

    /** Per machine (ServerMachines#keyOf), the state this process last wrote and read back in force, hashes included. */
    private static final Map<String, ServedState> WRITTEN = new ConcurrentHashMap<>();

    /**
     * The machines whose door was last read with the accept of their own VPN client leading it (VpnClientAccepts):
     * every device the VPN's own rules let reach the machine passes the door, whichever block Hohenheim let in.
     */
    private static final Set<String> VPN_PAST_DOOR = ConcurrentHashMap.newKeySet();

    /** Per server whose serving is not as set, since when and why. */
    private static final Map<Integer, Unsettled> UNSETTLED = new ConcurrentHashMap<>();

    /** The servers whose switch was just turned on, while Samba is installed there before they are settled. */
    private static final Set<Integer> INSTALLING = ConcurrentHashMap.newKeySet();

    /** The servers a folder of was just opened by NFS, while that program is installed there before they are settled. */
    private static final Set<Integer> INSTALLING_NFS = ConcurrentHashMap.newKeySet();

    /** Per machine, what its NFS server last said it opens and who is connected, and when it was asked. */
    private static final Map<String, NfsRead> NFS_READ = new ConcurrentHashMap<>();

    private static volatile boolean installed;

    static {
        DiskPoolUnmountHook.REGISTRY.add(HOOK, ServedFolders.class, new DiskPoolUnmountHook() {
            @Override
            public @NonNull Identifier id() {
                return HOOK;
            }

            @Override
            public void beforeUnmount(@NonNull Row server, @NonNull Row pool, @NonNull String mount) {
                withdraw(server, mount, Set.of());
            }

            @Override
            public void afterMount(@NonNull Row server, @NonNull Row pool, @NonNull String mount) {
                // The pool's place may hold folders of any record of its machine: each record serving them settles.
                for (Row record : machineOf(server)) {
                    settle(record);
                }
            }
        });
    }

    private ServedFolders() {
    }

    /**
     * Why a server does not serve its shared folders as set.
     *
     * @param since   when it stopped being as set
     * @param why     the reason, in words
     * @param nfsOnly whether only what it opens by NFS is not as set, its folders served over SMB as they should be
     */
    public record Unsettled(@NonNull Instant since, @NonNull Microcopy why, boolean nfsOnly) {
    }

    /** What a machine's NFS server said it opens, and when. */
    private record NfsRead(@NonNull ServedNfs said, @NonNull Instant at) {
    }

    /** A state that cannot be computed now, with why. */
    private static final class Uncomputed extends Exception {

        private final Microcopy why;

        Uncomputed(@NonNull Microcopy why) {
            super(null, null, false, false);
            this.why = why;
        }
    }

    /** A server's serving, as its latch stores it. */
    private enum Serving implements HostAlerts.Judged {

        /** In force as set, read back. */
        SETTLED,

        /** Not as set: a write or read-back failed, or it could not be computed. */
        UNSETTLED;

        @Override
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return switch (this) {
                case SETTLED -> null;
                case UNSETTLED -> AttentionSeverity.WARNING;
            };
        }

        /** @return the member a stored token names; a token this build does not know fails closed as unsettled */
        static @NonNull Serving ofToken(@NonNull String token) {
            return SETTLED.token().equals(token) ? SETTLED : UNSETTLED;
        }
    }

    /** Installs the rules on the write pipelines; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        HostModel.SCHEMA.addBeforeValidateHook(ServedFolders::beforeServerWrite);
        HostModel.SCHEMA.addAfterSaveHook(context -> {
            Row server = context.getRow();
            if (context.getAttribute(TOGGLED) != null && server != null && server.get(HostModel.ID) != null) {
                if (Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))) {
                    installThenSettle(server.get(HostModel.ID), ProgramUses.SERVED_FOLDERS, INSTALLING);
                } else {
                    afterCommit(server.get(HostModel.ID));
                }
            }
        });
        SharedFolderModel.SCHEMA.addAfterSaveHook(context -> {
            Row folder = context.getRow();
            if (folder != null && !RemoteFolders.isRemote(folder)) {
                afterCommit(folder.get(SharedFolderModel.SERVER_ID));
            }
        });
        SharedFolderModel.SCHEMA.addBeforeRemoveHook(context -> context.eachDoomedRow(folder -> {
            Row server = folder.get(SharedFolderModel.ID) == null || RemoteFolders.isRemote(folder) ? null
                : SharedFolders.serverOf(folder);
            if (server != null) {
                // Its share goes before its directory does (design D2 section 4).
                withdraw(server, null, Set.of((Integer) folder.get(SharedFolderModel.ID)));
            }
        }));
        LocalNetworkModel.SCHEMA.addAfterSaveHook(context -> {
            Row network = context.getRow();
            if (network != null && network.get(LocalNetworkModel.SERVER_ID) != null) {
                afterCommit(network.get(LocalNetworkModel.SERVER_ID));
            }
        });
    }

    /** Refuses the switch on while the server's firewall rules are off, and marks a save that moved it. */
    private static void beforeServerWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        boolean on = Boolean.TRUE.equals(row.get(HostModel.SERVES_FOLDERS));
        Row stored = row.get(HostModel.ID) == null ? null : StoredRows.of(Models.get(HostModel.class), row);
        boolean was = stored != null && Boolean.TRUE.equals(stored.get(HostModel.SERVES_FOLDERS));
        if (on == was) {
            return;
        }
        if (on && !WorkloadNetworkPolicy.forMachineOf(row).isEnabled()) {
            throw Violations.ofField(HostModel.SERVES_FOLDERS.getName(), true, firewallOff(row));
        }
        context.setAttribute(TOGGLED, Boolean.TRUE);
    }

    /** Settles every record of one server's machine once the write in progress committed, at once where none is. */
    private static void afterCommit(@Nullable Integer serverId) {
        if (serverId == null) {
            return;
        }
        afterCommit(() -> {
            Row server = Models.get(HostModel.class).findById(serverId);
            if (server != null) {
                for (Row record : ServerMachines.recordsOf(server)) {
                    settle(record);
                }
            }
        });
    }

    /** Runs {@code work} once the servers' write in progress committed, at once where none is (HohenheimSftp too). */
    static void afterCommit(@NonNull Runnable work) {
        Datasource datasource = Models.get(HostModel.class).getResolvedDatasource();
        if (datasource.hasActiveTransaction()) {
            datasource.afterCommit(work);
        } else {
            work.run();
        }
    }

    /**
     * Once the write that switched the server on, or opened a folder of it by NFS, committed, installs the programs
     * that takes where the server lacks them and then settles it, in the background: that write is the operator's act
     * that asks for them (ServerProgramInstall), and the page he made it on says so while this runs
     * ({@link #installing}, {@link #nfsOf}).
     *
     * AIDEV-NOTE: an install that did not complete is the not-as-set reason in its own words, per program; nothing is
     * written then. The minute's look installs nothing: only that write does, as only an operator's act may.
     *
     * @param use     what the programs are for
     * @param running where the server is kept while this runs
     */
    private static void installThenSettle(int serverId, @NonNull ProgramUse use, @NonNull Set<Integer> running) {
        Runnable start = () -> {
            running.add(serverId);
            HandlerSupport.inBackgroundLogged("SERVED FOLDERS: install", () -> {
                try {
                    Row server = Models.get(HostModel.class).findById(serverId);
                    if (server == null || !Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))) {
                        return;
                    }
                    List<String> commands = use.programs().stream().map(ServerProgram::command).toList();
                    boolean nfsOnly = use != ProgramUses.SERVED_FOLDERS;
                    try {
                        ServerProgramInstall.before(server, FolderServing.forHost(server).install(commands),
                            ServerHeartbeats::askNow);
                    } catch (Violations notInstalled) {
                        judge(server, notInstalled.all().getFirst().message(), nfsOnly);
                        return;
                    }
                    catch (RuntimeException failed) {
                        judge(server, HohenheimMicrocopy.VIOLATIONS.of("served_folders_failed")
                            .withArg("reason", HohenheimViolations.wordsOf(failed)), nfsOnly);
                        return;
                    }
                    settle(server);
                } finally {
                    running.remove(serverId);
                }
            });
        };
        afterCommit(start);
    }

    /** A folder of the server was opened by NFS: its NFS server is installed where it lacks one, then it is settled. */
    static void openedByNfs(int serverId) {
        installThenSettle(serverId, ProgramUses.NFS_OPENINGS, INSTALLING_NFS);
    }

    /** An opening by NFS of a folder of the server was closed: it is settled at once. */
    static void closedByNfs(int serverId) {
        afterCommit(serverId);
    }

    /** @return whether Samba is being installed on the server, its switch just turned on */
    public static boolean installing(int serverId) {
        return INSTALLING.contains(serverId);
    }

    /** Writes a source's changed accounts to the server at once. */
    public static void accountsChanged(@NonNull Row server) {
        settle(server);
    }

    /**
     * Writes a source's changed accounts, once the write in progress committed, to every server whose state as set
     * now differs from what this process wrote, or that this process has not written since it started.
     *
     * AIDEV-NOTE: a source says this on every change that MAY touch its accounts (any person's access changed), so
     * the comparison is made on the records: a server whose computed state is the one in force gets no helper call
     * (computing it may still read a local network whose stored read is older than LocalNetworks.READ_STANDS, as
     * every compute does). Drift on the machine itself is the minute's look's to find.
     */
    public static void accountsChanged() {
        afterCommit(() -> {
            for (Row server : Models.get(HostModel.class).find().all()) {
                if (touched(server) && !computedAsWritten(server)) {
                    settle(server);
                }
            }
        });
    }

    /** @return whether the state of the server's machine as set now is the one this process last wrote and read back */
    private static boolean computedAsWritten(@NonNull Row server) {
        ServedState written = WRITTEN.get(ServerMachines.keyOf(server));
        if (written == null) {
            return false;
        }
        try {
            // The VPN client's interface is the one last read: a change of it is the minute's look's to find.
            return written.equals(compute(server, null, Set.of(), record -> written.vpn()));
        } catch (Uncomputed uncomputed) {
            return false;
        }
    }

    /**
     * The minute's look: every server switched to serve, or whose serving this process wrote or found not as set,
     * computed, written where it differs and read back.
     */
    public static @NonNull TaskBatch settleAll() {
        TaskBatch batch = new TaskBatch();
        for (Row server : Models.get(HostModel.class).find().all()) {
            // A machine whose programs are being installed is settled by that install as it ends (installThenSettle):
            // looked at before, it lacks a program it is about to have.
            if (!touched(server) || beingInstalled(server)) {
                continue;
            }
            if (settle(server)) {
                batch.succeeded();
            } else {
                batch.failed(Objects.requireNonNull(UNSETTLED.get((Integer) server.get(HostModel.ID))).why());
            }
        }
        return batch;
    }

    /** @return whether Samba or the NFS server is being installed on the server's machine */
    private static boolean beingInstalled(@NonNull Row server) {
        return !(INSTALLING.isEmpty() && INSTALLING_NFS.isEmpty()) && machineOf(server).stream()
            .map(record -> (Integer) record.get(HostModel.ID))
            .anyMatch(id -> INSTALLING.contains(id) || INSTALLING_NFS.contains(id));
    }

    /** @return per server whose serving is not as set, since when and why */
    public static @NonNull Map<Integer, Unsettled> unsettled() {
        return Map.copyOf(UNSETTLED);
    }

    /**
     * Computes the server's state and makes it serve exactly that, its door in front, both read back; what came of it
     * is latched and said ({@link #unsettled}).
     *
     * @return whether its serving is as set now
     */
    public static boolean settle(@NonNull Row server) {
        return settle(server, null, Set.of(), false);
    }

    /**
     * Withdraws the shares of a place about to be unmounted, or of folders about to be deleted, before that happens,
     * through the first record of the server's machine that is looked at: the state is the machine's, whichever
     * record holds the pool or the folder.
     *
     * @throws RuntimeException when a share of them is still in force after it ({@link IllegalStateException}), or
     *                          what is in force cannot be read (the helper's refusal): the unmount or delete waits
     */
    private static void withdraw(@NonNull Row server, @Nullable String place, @NonNull Set<Integer> folders) {
        Row through = null;
        for (Row record : machineOf(server)) {
            if (touched(record)) {
                through = record;
                break;
            }
        }
        if (through == null) {
            return;
        }
        settle(through, place, folders, true);
        Set<String> withdrawn = namesOf(folders);
        ServedState after = FolderServing.forHost(through).read();
        Map<String, String> left = new LinkedHashMap<>();
        after.shares().forEach(share -> left.put(share.name(), share.path()));
        after.nfs().exports().forEach(export -> left.put(export.name(), export.path()));
        left.forEach((name, path) -> {
            if (place != null && path.startsWith(place + "/") || withdrawn.contains(name)) {
                throw new IllegalStateException("the share " + name + " of " + server.get(HostModel.NAME)
                    + " is still served; it was not withdrawn");
            }
        });
    }

    /** @return the names of those shared folders, by id; one query */
    private static @NonNull Set<String> namesOf(@NonNull Set<Integer> folders) {
        Set<String> names = new HashSet<>();
        if (!folders.isEmpty()) {
            for (Row folder : Models.get(SharedFolderModel.class).find()
                    .where(SharedFolderModel.ID.in(List.copyOf(folders))).all()) {
                names.add(folder.get(SharedFolderModel.NAME));
            }
        }
        return names;
    }

    /** @return every record of the server's machine, the server first, the others by id */
    private static @NonNull List<Row> machineOf(@NonNull Row server) {
        List<Row> records = new ArrayList<>();
        records.add(server);
        for (Row record : ServerMachines.recordsOf(server)) {
            if (!Objects.equals(record.get(HostModel.ID), server.get(HostModel.ID))) {
                records.add(record);
            }
        }
        return records;
    }

    /** @return whether the server is switched to serve its shared folders, as stored */
    private static boolean on(@NonNull Row server) {
        return Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS));
    }

    /**
     * @return whether the server is ever looked at: switched on, latched not as set, or judged before while its
     *         machine serves what this process wrote (a record switched off withdraws its folders so)
     */
    private static boolean touched(@NonNull Row server) {
        if (on(server)) {
            return true;
        }
        String latched = HostAlerts.of(server).judged(LATCH);
        return Serving.UNSETTLED.token().equals(latched)
            || latched != null && WRITTEN.containsKey(ServerMachines.keyOf(server));
    }

    private static boolean settle(@NonNull Row given, @Nullable String place, @NonNull Set<Integer> folders,
                                  boolean withdrawing) {
        int id = given.get(HostModel.ID);
        // The machine is the stored record's: a record whose lane changed since the caller read it locks its new one.
        Row stored = Objects.requireNonNullElse(Models.get(HostModel.class).findById(id), given);
        try (KeyedLocks.Held ignored = LOCKS.hold(ServerMachines.keyOf(stored))) {
            Row server = Objects.requireNonNullElse(Models.get(HostModel.class).findById(id), stored);
            if (!touched(server)) {
                return true;
            }
            String machine = ServerMachines.keyOf(server);
            WorkloadNetworkPolicy door = WorkloadNetworkPolicy.forMachineOf(server);
            Microcopy why = null;
            ServedState want;
            try {
                want = compute(server, place, folders, record -> FolderServing.forHost(record).vpnThrough());
            } catch (Uncomputed uncomputed) {
                if (!withdrawing) {
                    judge(server, uncomputed.why, false);
                    return false;
                }
                // What goes must go whatever else is unknown: what was written, less it.
                // AIDEV-NOTE: after a start nothing was written by this process, so this withdraws every share of the
                // server, not only those of the place: serving less is the safe side, and the hashes the rest needs
                // cannot be read back. The next settle that can compute the state serves the rest again.
                why = uncomputed.why;
                want = narrowed(WRITTEN.getOrDefault(machine, ServedState.NOTHING), place, folders);
            }
            if (want.answers() && !door.isEnabled()) {
                why = firewallOff(server);
                want = ServedState.NOTHING;
            }
            boolean nfsOnly = false;
            try {
                Microcopy nfs = converge(server, want, door);
                if (why == null && nfs != null) {
                    why = nfs;
                    nfsOnly = true;
                }
            } catch (IOException | RuntimeException failed) {
                why = HohenheimMicrocopy.VIOLATIONS.of("served_folders_failed")
                    .withArg("reason", HohenheimViolations.wordsOf(failed));
                Blast.log("SERVED FOLDERS:", server.get(HostModel.NAME), "does not serve its folders as set -",
                    HohenheimViolations.reasonOf(failed));
                leftOfNfs(machine, server, want.nfs());
            }
            judge(server, why, nfsOnly);
            return why == null;
        }
    }

    /**
     * What a settle that failed left of NFS, asked of the machine: its helper sets NFS before Samba in one call, so
     * what it opens may be the new state, the old one, or not to be read at all. Only the new one, read back, goes on
     * being said to be open ({@link #nfsOf}).
     */
    private static void leftOfNfs(@NonNull String machine, @NonNull Row server, @NonNull ServedNfs want) {
        ServedNfs known = ServedNfs.NONE;
        try {
            ServedNfs said = FolderServing.forHost(server).read().nfs();
            NFS_READ.put(machine, new NfsRead(said, Now.instant()));
            if (said.foreign().isEmpty() && want.inForce(said)) {
                known = want;
            }
        } catch (RuntimeException unread) {
            Blast.log("SERVED FOLDERS:", server.get(HostModel.NAME), "does not say what it opens by NFS -",
                HohenheimViolations.reasonOf(unread));
        }
        ServedNfs open = known;
        WRITTEN.computeIfPresent(machine, (key, was) -> was.with(open));
    }

    /**
     * Makes the server serve {@code want}: the door applied first while it serves, Samba and NFS written where what is
     * in force differs (or the hashes this process wrote do), the door removed once neither answers, then all read
     * back.
     *
     * AIDEV-NOTE: the first look after a start writes what is opened by NFS though it is in force: what nfsd looked up
     * of a folder whose pool was mounted after it started is stale until it is told again (measured 2027-01-02).
     *
     * AIDEV-NOTE: what is in force that the helper did not write (ServedState#foreign: Debian's own smb.conf and its
     * [homes], [printers] and [print$], as a server serving on a helper before 46 holds them) makes it differ, so the
     * write replaces it whole by a reload; one still there after it is said by name, never served around.
     *
     * @return why what it opens by NFS is not as set, null where it is; Samba's own is thrown
     */
    private static @Nullable Microcopy converge(@NonNull Row server, @NonNull ServedState want,
                                                @NonNull WorkloadNetworkPolicy door) throws IOException {
        String machine = ServerMachines.keyOf(server);
        FolderServing serving = FolderServing.forHost(server);
        ServedState inForce = serving.read();
        List<String> rules = want.doorRules();
        // The machine's own VPN client leads the door with its accept for the interface it said (VpnClientAccepts).
        WorkloadNetworkPolicy.Through through = want.vpn();
        WorkloadNetworkPolicy beside = door.besideVpnClient(() -> through == null ? null
            : new VpnClientAccepts(through.iface()));
        boolean wrote = want.answers() && !beside.isEnforcedServerDoor(rules);
        if (wrote) {
            door.applyServerDoor(rules);
        }
        ServedState written = WRITTEN.get(machine);
        // The VPN's way in is the door's alone: a change of it alone never rewrites Samba.
        String nfsRefused = null;
        if (!want.inForce(inForce) || !want.nfs().inForce(inForce.nfs())
                || written == null && !want.nfs().exports().isEmpty()
                || !want.accounts().isEmpty() && (written == null || !want.forSamba().equals(written.forSamba()))) {
            List<String> shrunk = inForce.shrunkIn(want);
            FolderServing.Written did = serving.write(want);
            nfsRefused = did.nfsRefused();
            for (String share : shrunk) {
                if (!did.closed().contains(share)) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_not_closed")
                        .withArg("share", share));
                }
            }
        }
        if (!want.answers()) {
            door.removeServerDoor();
            VPN_PAST_DOOR.remove(machine);
        }
        ServedState after = serving.read();
        NFS_READ.put(machine, new NfsRead(after.nfs(), Now.instant()));
        if (!after.foreign().isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_foreign")
                .withArg("what", String.join(", ", after.foreign())));
        }
        if (!want.inForce(after)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_not_in_force"));
        }
        if (want.answers()) {
            WorkloadNetworkPolicy.Reading read = beside.readServerDoor(rules);
            if (!read.exact()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_door_not_in_force"));
            }
            // Right after this write the VPN client has not put its accept back yet (it does within a second): the
            // machine keeps what the last read without a write said, until the next settle reads it.
            if (!wrote) {
                if (read.besideVpnClient()) {
                    VPN_PAST_DOOR.add(machine);
                } else {
                    VPN_PAST_DOOR.remove(machine);
                }
            }
        }
        Microcopy nfs = nfsRefused != null ? HohenheimMicrocopy.VIOLATIONS.of("served_nfs_refused")
                .withArg("reason", Microcopy.literal(nfsRefused))
            : !after.nfs().foreign().isEmpty() ? HohenheimMicrocopy.VIOLATIONS.of("served_nfs_foreign")
                .withArg("what", String.join(", ", after.nfs().foreign()))
            : !want.nfs().inForce(after.nfs()) ? HohenheimMicrocopy.VIOLATIONS.of("served_nfs_not_in_force") : null;
        if (want.answers() || !want.accounts().isEmpty()) {
            WRITTEN.put(machine, nfs == null ? want : want.with(ServedNfs.NONE));
        } else {
            WRITTEN.remove(machine);
        }
        return nfs;
    }

    /**
     * The state of the server's machine as set: nothing while none of its records is switched on; else one share per
     * shared folder on the own storage of a record switched on that has its group, less those on a pool of the machine
     * that is not open (or whose place is about to be unmounted) and those about to be deleted, each with the accounts
     * the sources give it, served on the machine's local network address to its range, and to the VPN's devices where
     * the machine routes that network into the VPN ({@link #overVpn}) and its client says where they arrive; and what
     * of them its openings open by NFS ({@link NfsOpenings#computed}).
     *
     * @param vpn where the VPN's devices arrive on the machine, asked of its record only while it routes its network
     * @throws Uncomputed when the machine's local network is not known, or two sources name one account
     */
    static @NonNull ServedState compute(@NonNull Row server, @Nullable String place, @NonNull Set<Integer> folders,
                                        @NonNull Function<Row, WorkloadNetworkPolicy.@Nullable Through> vpn)
            throws Uncomputed {
        List<Row> records = machineOf(server);
        List<Row> serving = records.stream().filter(ServedFolders::on).toList();
        if (serving.isEmpty()) {
            return ServedState.NOTHING;
        }
        Reach reach = reach(server, records, true);
        Map<String, ServedAccounts.Account> accounts = new LinkedHashMap<>();
        for (ServedAccounts source : ServedAccounts.REGISTRY) {
            Map<String, ServedAccounts.Account> given = new LinkedHashMap<>();
            for (Row record : serving) {
                for (ServedAccounts.Account account : source.of(record)) {
                    // One source's account reaching folders of two records of the machine is one account.
                    given.merge(account.name(), account, (one, other) -> new ServedAccounts.Account(one.name(),
                        one.ntHash(), union(one.reads(), other.reads()), union(one.writes(), other.writes())));
                }
            }
            for (ServedAccounts.Account account : given.values()) {
                if (accounts.putIfAbsent(account.name(), account) != null) {
                    throw new Uncomputed(HohenheimMicrocopy.VIOLATIONS.of("served_folders_account_twice")
                        .withArg("account", account.name()));
                }
            }
        }
        List<Row> pools = new ArrayList<>();
        for (Row record : records) {
            pools.addAll(Models.get(DiskPoolModel.class).findByServerId(record.get(HostModel.ID)));
        }
        List<ServedState.Share> shares = new ArrayList<>();
        Map<Integer, ServedState.Share> byFolder = new LinkedHashMap<>();
        Set<Integer> openable = new HashSet<>();
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (Row record : serving) {
            List<Row> own = Models.get(SharedFolderModel.class).findOnServer(record.get(HostModel.ID));
            own.forEach(folder -> openable.add(folder.get(SharedFolderModel.ID)));
            for (Row folder : served(own, record, pools, place, folders)) {
                int folderId = folder.get(SharedFolderModel.ID);
                int group = folder.get(SharedFolderModel.GROUP_ID);
                Set<String> readers = new HashSet<>();
                Set<String> writers = new HashSet<>();
                for (ServedAccounts.Account account : accounts.values()) {
                    if (account.writes().contains(folderId)) {
                        writers.add(account.name());
                        groups.computeIfAbsent(account.name(), ignored -> new ArrayList<>()).add(group);
                    } else if (account.reads().contains(folderId)) {
                        readers.add(account.name());
                        groups.computeIfAbsent(account.name(), ignored -> new ArrayList<>());
                    }
                }
                ServedState.Share share = new ServedState.Share(folder.get(SharedFolderModel.NAME),
                    SharedFolders.hostPathOf(folder), group, readers, writers);
                shares.add(share);
                byFolder.put(folderId, share);
            }
        }
        openable.removeAll(folders);
        ServedNfs nfs = NfsOpenings.computed(openable, byFolder, reach.address(), reach.range());
        if (shares.isEmpty()) {
            // No folder to serve (none made, or every one on a pool that is closed): Samba serves nothing.
            return ServedState.NOTHING.with(nfs);
        }
        List<ServedState.Account> served = new ArrayList<>();
        groups.forEach((account, written) -> served.add(new ServedState.Account(account, null,
            accounts.get(account).ntHash(), written)));
        return new ServedState(RemoteFolderKinds.SMB.servedPort(), List.of(reach.address()), List.of(reach.range()),
            shares, served, List.of(), reach.routed() ? vpn.apply(server) : null, nfs);
    }

    private static @NonNull Set<Integer> union(@NonNull Set<Integer> one, @NonNull Set<Integer> other) {
        Set<Integer> both = new HashSet<>(one);
        both.addAll(other);
        return both;
    }

    /**
     * Where a machine's folders are served: its local network's range, and its own address there.
     *
     * @param range   the block the door lets in, {@code 192.168.188.0/24}
     * @param address the address Samba binds to
     * @param routed  whether the machine routes that network into the VPN, its device enrolled (VpnLanRoute)
     */
    private record Reach(@NonNull String range, @NonNull String address, boolean routed) {
    }

    /**
     * @param records every record of the server's machine, the server first ({@link #machineOf})
     * @param read    whether a stored read older than LocalNetworks#READ_STANDS is read from the host first
     * @return the machine's local network as read
     * @throws Uncomputed when no record of the machine has a local network (naming the record that takes one, or that
     *                    the machine has none that does), or its network is not read yet
     */
    private static @NonNull Reach reach(@NonNull Row server, @NonNull List<Row> records, boolean read)
            throws Uncomputed {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        Row network = LocalNetworks.ofMachine(records);
        if (network == null) {
            Row incus = records.stream().filter(HostModel::isIncus).findFirst().orElse(null);
            throw new Uncomputed(incus == null
                ? HohenheimMicrocopy.VIOLATIONS.of("served_folders_no_incus").withArg("server", name)
                : HohenheimMicrocopy.VIOLATIONS.of("served_folders_no_local_network").withArg("server", name)
                    .withArg("incus", String.valueOf((Object) incus.get(HostModel.NAME))));
        }
        if (read) {
            network = LocalNetworks.readOnDemand(network, LocalNetworks.READ_STANDS);
        }
        String range = network.get(LocalNetworkModel.RANGE);
        String address = network.get(LocalNetworkModel.ADDRESS);
        if (range == null || address == null) {
            Object holderId = network.get(LocalNetworkModel.SERVER_ID);
            Row holder = records.stream().filter(record -> Objects.equals(record.get(HostModel.ID), holderId))
                .findFirst().orElse(server);
            throw new Uncomputed(HohenheimMicrocopy.VIOLATIONS.of("served_folders_local_network_unread")
                .withArg("server", name).withArg("holder", String.valueOf((Object) holder.get(HostModel.NAME)))
                .withArg("parent", String.valueOf((Object) holder.get(HostModel.LAN_PARENT))));
        }
        return new Reach(range, address, VpnLanRoute.reachesMachine(network, records));
    }

    /**
     * @param own   the server's shared folders
     * @param pools every pool of the server's machine
     * @return those of them on its own storage that hold their group, less those on a pool that is not
     *         open or whose place is {@code place}, and those of {@code folders}
     */
    private static @NonNull List<Row> served(@NonNull List<Row> own, @NonNull Row server, @NonNull List<Row> pools,
                                             @Nullable String place, @NonNull Set<Integer> folders) {
        List<Row> served = new ArrayList<>();
        for (Row folder : own) {
            if (RemoteFolders.isRemote(folder) || folder.get(SharedFolderModel.GROUP_ID) == null
                    || folders.contains((Integer) folder.get(SharedFolderModel.ID))) {
                continue;
            }
            StorageAreas.Area area = SharedFolders.areaOf(folder, server);
            boolean open = !area.root().equals(place);
            for (Row pool : pools) {
                if (area.root().equals(pool.get(DiskPoolModel.MOUNT_POINT))
                        && !DiskPools.State.READY.token().equals(pool.get(DiskPoolModel.STATE))) {
                    open = false;
                }
            }
            if (open) {
                served.add(folder);
            }
        }
        return served;
    }

    /** @return {@code state} without the shares under {@code place} or of {@code folders}, nor accounts left without */
    private static @NonNull ServedState narrowed(@NonNull ServedState state, @Nullable String place,
                                                 @NonNull Set<Integer> folders) {
        Set<String> gone = namesOf(folders);
        List<ServedState.Share> shares = new ArrayList<>();
        Set<String> kept = new HashSet<>();
        for (ServedState.Share share : state.shares()) {
            if (!gone.contains(share.name()) && (place == null || !share.path().startsWith(place + "/"))) {
                shares.add(share);
                kept.addAll(share.accounts());
            }
        }
        // nfsd goes on answering for what was opened, so a computer hears that its folder is away.
        ServedNfs was = state.nfs();
        Set<String> away = new HashSet<>(was.away());
        List<ServedNfs.Export> open = new ArrayList<>();
        for (ServedNfs.Export export : was.exports()) {
            if (shares.stream().anyMatch(share -> share.name().equals(export.name()))) {
                open.add(export);
            } else {
                away.addAll(export.reads());
                away.addAll(export.writes());
            }
        }
        ServedNfs nfs = new ServedNfs(was.port(), was.addresses(), open).withAway(away);
        if (shares.isEmpty()) {
            return ServedState.NOTHING.with(nfs);
        }
        List<ServedState.Account> accounts = new ArrayList<>();
        for (ServedState.Account account : state.accounts()) {
            if (kept.contains(account.name())) {
                List<Integer> groups = new ArrayList<>();
                for (ServedState.Share share : shares) {
                    if (share.writers().contains(account.name())) {
                        groups.add(share.group());
                    }
                }
                accounts.add(new ServedState.Account(account.name(), null, account.ntHash(), groups));
            }
        }
        return new ServedState(state.port(), state.addresses(), state.ranges(), shares, accounts, List.of(),
            state.vpn(), nfs);
    }

    /**
     * How one of a server's folders is opened by NFS now, as its read and its page say it.
     *
     * @param export  what its NFS server was set to open and read back in force; null while it opens nothing of it
     * @param why     why what is opened by record is not open now, null where it is
     * @param left    what the NFS server last said it still opens of it though it is not set to, null for nothing
     * @param clients the computers that used it in the last half hour, as its NFS server last said
     * @param readAt  when it last said so, null while it was not asked since Hohenheim started
     * @param forgets whether what a computer holds of it may have to be opened again: its pool was last mounted
     *                before that was kept (ServedNfs#forgets)
     */
    public record FolderNfs(ServedNfs.@Nullable Export export, @Nullable Microcopy why, ServedNfs.@Nullable Export left,
                            @NonNull List<ServedNfs.Client> clients, @Nullable Instant readAt, boolean forgets) {
    }

    /**
     * THE answer of whether a folder is open by NFS now: only once this process wrote what its server's machine opens
     * and read it back.
     *
     * @param opening the opening asked of, open only once every computer it names is let in; null for the folder whoever
     *                it is open to
     */
    public static @NonNull FolderNfs nfsOf(@NonNull Row server, @NonNull String folder, @Nullable Row opening) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        String machine = ServerMachines.keyOf(server);
        ServedState written = WRITTEN.get(machine);
        ServedNfs.Export export = written == null ? null : written.nfs().export(folder);
        if (export != null && opening != null && !export.letsIn(NfsOpenings.rangesOf(opening, written.ranges()))) {
            export = null;
        }
        NfsRead read = NFS_READ.get(machine);
        ServedNfs said = read == null ? ServedNfs.NONE : read.said();
        List<ServedNfs.Client> clients = said.clients().stream().filter(client -> client.folders().contains(folder))
            .toList();
        Instant readAt = read == null ? null : read.at();
        if (export != null) {
            return new FolderNfs(export, null, null, clients, readAt, said.forgets().contains(folder));
        }
        Microcopy why = null;
        if (beingInstalled(server)) {
            why = HohenheimMicrocopy.SHARED_FOLDER.of("nfs_opening_now").withArg("server", name);
        }
        for (Row record : why == null ? machineOf(server) : List.<Row>of()) {
            Unsettled unsettled = UNSETTLED.get((Integer) record.get(HostModel.ID));
            if (unsettled != null) {
                why = HohenheimMicrocopy.SHARED_FOLDER.of("nfs_not_open_why").withArg("why", unsettled.why());
                break;
            }
        }
        return new FolderNfs(null, why != null ? why : HohenheimMicrocopy.SHARED_FOLDER.of(on(server)
            ? "nfs_not_open" : "nfs_not_open_off").withArg("server", name), said.export(folder), clients, readAt, false);
    }

    /**
     * How one of a server's folders is served now, as its read and its page say it: the address Samba answers it on,
     * or why none is claimed; and over the VPN, while the machine routes its local network into it.
     *
     * @param address the machine's address Samba is bound to, read back in force; null when none is claimed
     * @param why     why it is not served now, null with an address
     * @param vpn     whether the VPN's devices reach it at the same addresses, the door read back with them; null
     *                where the machine routes no local network into the VPN
     * @param vpnWhy  why they do not now although it routes, null otherwise
     * @param vpnPast whether the door was last read with the machine's own VPN client's accept leading it, so every
     *                device the VPN's own rules let reach the machine passes it, whichever block Hohenheim let in
     */
    public record FolderServed(@Nullable String address, @Nullable Microcopy why, @Nullable Boolean vpn,
                               @Nullable Microcopy vpnWhy, boolean vpnPast) {

        /** A folder served or not with no word of the VPN client's accept. */
        public FolderServed(@Nullable String address, @Nullable Microcopy why, @Nullable Boolean vpn,
                            @Nullable Microcopy vpnWhy) {
            this(address, why, vpn, vpnWhy, false);
        }
    }

    /**
     * THE answer of whether a folder of a server switched on is served now: an address only once this process wrote
     * a state of the server's machine serving it and read it back, and no record of the machine is latched not as
     * set; else installing, the server list's why, or that it is not served at the moment. Over the VPN likewise:
     * only once the state read back admits the VPN's devices.
     *
     * AIDEV-NOTE: an operation claims only what it established: after a start nothing is claimed until the first
     * look wrote and read back, and a folder on a closed pool is never offered by an address.
     */
    public static @NonNull FolderServed folderServed(@NonNull Row server, @NonNull String folder) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        if (installing(server.get(HostModel.ID))) {
            return new FolderServed(null, HohenheimMicrocopy.SHARED_FOLDER.of("sf_serve_installing")
                .withArg("server", name), null, null);
        }
        for (Row record : machineOf(server)) {
            Unsettled unsettled = UNSETTLED.get((Integer) record.get(HostModel.ID));
            if (unsettled != null && !unsettled.nfsOnly()) {
                return new FolderServed(null, HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_unsettled")
                    .withArg("server", String.valueOf((Object) record.get(HostModel.NAME)))
                    .withArg("why", unsettled.why()), null, null);
            }
        }
        String machine = ServerMachines.keyOf(server);
        ServedState written = WRITTEN.get(machine);
        if (written != null && written.share(folder) != null && !written.addresses().isEmpty()) {
            boolean routed = overVpn(server);
            return new FolderServed(written.addresses().getFirst(), null,
                routed ? Boolean.valueOf(written.vpn() != null) : null, !routed || written.vpn() != null ? null
                    : HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_vpn_unread").withArg("server", name),
                routed && written.vpn() != null && VPN_PAST_DOOR.contains(machine));
        }
        return new FolderServed(null, HohenheimMicrocopy.SHARED_FOLDER.of("sf_read_smb_unserved")
            .withArg("server", name).withArg("folder", folder), null, null);
    }

    /**
     * THE fact that a machine's served folders are for the VPN's devices too: one of its records routes the machine's
     * local network into the VPN, its device enrolled (VpnLanRoute#reachesMachine). The VPN's own rules say who may
     * reach that network; Hohenheim keeps no second list of people.
     *
     * @return whether it holds for the server's machine, as stored
     */
    public static boolean overVpn(@NonNull Row server) {
        List<Row> records = machineOf(server);
        Row network = LocalNetworks.ofMachine(records);
        return network != null && VpnLanRoute.reachesMachine(network, records);
    }

    /**
     * What a change that switched the server on answers beside it: never that anything is served, since Samba is
     * installed and the state written after it in the background; why nothing can be served where that is known now
     * (the machine's local network), else what follows and where it is said.
     *
     * @return null for a server switched off
     */
    public static @Nullable Microcopy switchedOn(@NonNull Row server) {
        if (!on(server)) {
            return null;
        }
        try {
            reach(server, machineOf(server), false);
        } catch (Uncomputed uncomputed) {
            return HohenheimMicrocopy.SHARED_FOLDER.of("sf_switched_unserved").withArg("why", uncomputed.why);
        }
        return HohenheimMicrocopy.SHARED_FOLDER.of("sf_switched_pending")
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
    }

    /** Latches the server's serving settled, or not as set with why; the latch's won move sends the one alert. */
    private static void judge(@NonNull Row server, @Nullable Microcopy why, boolean nfsOnly) {
        int id = server.get(HostModel.ID);
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        if (why == null) {
            UNSETTLED.remove(id);
        } else {
            UNSETTLED.compute(id, (key, was) -> new Unsettled(was == null ? Now.instant() : was.since(), why, nfsOnly));
        }
        HostAlerts.of(server).judge(LATCH, why == null ? Serving.SETTLED : Serving.UNSETTLED, Serving::ofToken,
            Alerts.about(HostModel.MODEL_ID, id),
            () -> new HostAlerts.Alarm(NotificationEvents.SERVED_FOLDERS_UNSETTLED,
                HohenheimMicrocopy.ALERT.of("served_folders_unsettled_subject").withArg("server", name),
                HohenheimMicrocopy.ALERT.of("served_folders_unsettled_body")
                    .withArg("why", Objects.requireNonNull(why))),
            () -> new HostAlerts.Alarm(NotificationEvents.SERVED_FOLDERS_SETTLED,
                HohenheimMicrocopy.ALERT.of("served_folders_settled_subject").withArg("server", name), null));
    }

    /** @return the refusal of serving while the server's firewall rules are off, in the board's words */
    private static @NonNull Microcopy firewallOff(@NonNull Row server) {
        return HohenheimMicrocopy.VIOLATIONS.of("served_folders_firewall_off")
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
    }
}
