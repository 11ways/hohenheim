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
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.pool.DiskPoolUnmountHook;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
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

/**
 * THE mechanism of a server serving its shared folders to computers over SMB: its serving state ({@link ServedState})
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

    /** One server's settles go one at a time. */
    private static final KeyedLocks<Integer> LOCKS = new KeyedLocks<>();

    /** Per server, the state this process last wrote and read back in force, NT hashes included. */
    private static final Map<Integer, ServedState> WRITTEN = new ConcurrentHashMap<>();

    /** Per server whose serving is not as set, since when and why. */
    private static final Map<Integer, Unsettled> UNSETTLED = new ConcurrentHashMap<>();

    /** The servers whose switch was just turned on, while Samba is installed there before they are settled. */
    private static final Set<Integer> INSTALLING = ConcurrentHashMap.newKeySet();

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
                settle(server);
            }
        });
    }

    private ServedFolders() {
    }

    /**
     * Why a server does not serve its shared folders as set.
     *
     * @param since when it stopped being as set
     * @param why   the reason, in words
     */
    public record Unsettled(@NonNull Instant since, @NonNull Microcopy why) {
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
                    installThenSettle(server.get(HostModel.ID));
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

    /** Settles one server once the write in progress committed, at once where none is. */
    private static void afterCommit(@Nullable Integer serverId) {
        if (serverId == null) {
            return;
        }
        afterCommit(() -> {
            Row server = Models.get(HostModel.class).findById(serverId);
            if (server != null) {
                settle(server);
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
     * Once the write that switched the server on committed, installs Samba and its tools where the server lacks them
     * and then settles it, in the background: the switch is the operator's act that asks for them
     * (ServerProgramInstall), and the server's page says it installs while this runs ({@link #installing}).
     *
     * AIDEV-NOTE: an install that did not complete is the not-as-set reason in its own words, per program; nothing is
     * written to Samba then. The minute's look installs nothing: only the switch does, as only an operator's act may.
     */
    private static void installThenSettle(int serverId) {
        Runnable start = () -> {
            INSTALLING.add(serverId);
            HandlerSupport.inBackgroundLogged("SERVED FOLDERS: install", () -> {
                try {
                    Row server = Models.get(HostModel.class).findById(serverId);
                    if (server == null || !Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))) {
                        return;
                    }
                    List<String> commands = ProgramUses.SERVED_FOLDERS.programs().stream()
                        .map(ServerProgram::command).toList();
                    try {
                        ServerProgramInstall.before(server, FolderServing.forHost(server).install(commands),
                            ServerHeartbeats::askNow);
                    } catch (Violations notInstalled) {
                        judge(server, notInstalled.all().getFirst().message());
                        return;
                    }
                    catch (RuntimeException failed) {
                        judge(server, HohenheimMicrocopy.VIOLATIONS.of("served_folders_failed")
                            .withArg("reason", HohenheimViolations.wordsOf(failed)));
                        return;
                    }
                    settle(server);
                } finally {
                    INSTALLING.remove(serverId);
                }
            });
        };
        Datasource datasource = Models.get(HostModel.class).getResolvedDatasource();
        if (datasource.hasActiveTransaction()) {
            datasource.afterCommit(start);
        } else {
            start.run();
        }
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

    /** @return whether the server's state as set now is the one this process last wrote and read back */
    private static boolean computedAsWritten(@NonNull Row server) {
        ServedState written = WRITTEN.get((Integer) server.get(HostModel.ID));
        if (written == null) {
            return false;
        }
        try {
            return written.equals(compute(server, null, Set.of()));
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
            if (!touched(server)) {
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
     * Withdraws the shares of a place about to be unmounted, or of folders about to be deleted, before that happens.
     *
     * @throws RuntimeException when a share of them is still in force after it ({@link IllegalStateException}), or
     *                          what is in force cannot be read (the helper's refusal): the unmount or delete waits
     */
    private static void withdraw(@NonNull Row server, @Nullable String place, @NonNull Set<Integer> folders) {
        if (!touched(server)) {
            return;
        }
        settle(server, place, folders, true);
        Set<String> withdrawn = new HashSet<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID))) {
            if (folders.contains((Integer) folder.get(SharedFolderModel.ID))) {
                withdrawn.add(folder.get(SharedFolderModel.NAME));
            }
        }
        for (ServedState.Share share : FolderServing.forHost(server).read().shares()) {
            if (place != null && share.path().startsWith(place + "/") || withdrawn.contains(share.name())) {
                throw new IllegalStateException("the share " + share.name() + " of " + server.get(HostModel.NAME)
                    + " is still served; it was not withdrawn");
            }
        }
    }

    /** @return whether the server is ever looked at: switched on, written by this process, or latched not as set */
    private static boolean touched(@NonNull Row server) {
        return Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))
            || WRITTEN.containsKey((Integer) server.get(HostModel.ID))
            || Serving.UNSETTLED.token().equals(HostAlerts.of(server).judged(LATCH));
    }

    private static boolean settle(@NonNull Row given, @Nullable String place, @NonNull Set<Integer> folders,
                                  boolean withdrawing) {
        int id = given.get(HostModel.ID);
        try (KeyedLocks.Held ignored = LOCKS.hold(id)) {
            Row server = Objects.requireNonNullElse(Models.get(HostModel.class).findById(id), given);
            if (!touched(server)) {
                return true;
            }
            WorkloadNetworkPolicy door = WorkloadNetworkPolicy.forMachineOf(server);
            Microcopy why = null;
            ServedState want;
            try {
                want = compute(server, place, folders);
            } catch (Uncomputed uncomputed) {
                if (!withdrawing) {
                    judge(server, uncomputed.why);
                    return false;
                }
                // What goes must go whatever else is unknown: what was written, less it.
                // AIDEV-NOTE: after a start nothing was written by this process, so this withdraws every share of the
                // server, not only those of the place: serving less is the safe side, and the hashes the rest needs
                // cannot be read back. The next settle that can compute the state serves the rest again.
                why = uncomputed.why;
                want = narrowed(WRITTEN.getOrDefault(id, ServedState.NOTHING), server, place, folders);
            }
            if (want.serves() && !door.isEnabled()) {
                why = firewallOff(server);
                want = ServedState.NOTHING;
            }
            try {
                converge(server, want, door);
            } catch (IOException | RuntimeException failed) {
                why = HohenheimMicrocopy.VIOLATIONS.of("served_folders_failed")
                    .withArg("reason", HohenheimViolations.wordsOf(failed));
                Blast.log("SERVED FOLDERS:", server.get(HostModel.NAME), "does not serve its folders as set -",
                    HohenheimViolations.reasonOf(failed));
            }
            judge(server, why);
            return why == null;
        }
    }

    /**
     * Makes the server serve {@code want}: the door applied first while it serves, Samba written where what is in
     * force differs (or the hashes this process wrote do), the door removed once Samba serves nothing, then both read
     * back.
     */
    private static void converge(@NonNull Row server, @NonNull ServedState want, @NonNull WorkloadNetworkPolicy door)
            throws IOException {
        int id = server.get(HostModel.ID);
        FolderServing serving = FolderServing.forHost(server);
        ServedState inForce = serving.read();
        List<String> rules = want.port() == null ? List.of()
            : WorkloadNetworkPolicy.serverDoorRules(want.port(), want.ranges());
        if (want.serves() && !door.isEnforcedServerDoor(rules)) {
            door.applyServerDoor(rules);
        }
        if (!want.inForce(inForce) || !want.accounts().isEmpty() && !want.equals(WRITTEN.get(id))) {
            List<String> shrunk = inForce.shrunkIn(want);
            List<String> closed = serving.write(want);
            for (String share : shrunk) {
                if (!closed.contains(share)) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_not_closed")
                        .withArg("share", share));
                }
            }
        }
        if (!want.serves()) {
            door.removeServerDoor();
        }
        if (!want.inForce(serving.read())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_not_in_force"));
        }
        if (want.serves() && !door.isEnforcedServerDoor(rules)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_door_not_in_force"));
        }
        if (want.serves() || !want.accounts().isEmpty()) {
            WRITTEN.put(id, want);
        } else {
            WRITTEN.remove(id);
        }
    }

    /**
     * The server's state as set: nothing while it is switched off; else one share per shared folder on its own
     * storage that has its group, less those on a pool that is not open (or whose place is about to be unmounted) and
     * those about to be deleted, each with the accounts the sources give it, served on its local network address to
     * its local network range.
     *
     * @throws Uncomputed when the local network is not read yet, or two sources name one account
     */
    static @NonNull ServedState compute(@NonNull Row server, @Nullable String place, @NonNull Set<Integer> folders)
            throws Uncomputed {
        if (!Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))) {
            return ServedState.NOTHING;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        Row network = Models.get(LocalNetworkModel.class).findOfServer(server.get(HostModel.ID));
        if (network != null) {
            network = LocalNetworks.readOnDemand(network, LocalNetworks.READ_STANDS);
        }
        String range = network == null ? null : network.get(LocalNetworkModel.RANGE);
        String address = network == null ? null : network.get(LocalNetworkModel.ADDRESS);
        if (range == null || address == null) {
            throw new Uncomputed(HohenheimMicrocopy.VIOLATIONS.of("served_folders_no_local_network")
                .withArg("server", name));
        }
        Map<String, ServedAccounts.Account> accounts = new LinkedHashMap<>();
        for (ServedAccounts source : ServedAccounts.REGISTRY) {
            for (ServedAccounts.Account account : source.of(server)) {
                if (accounts.putIfAbsent(account.name(), account) != null) {
                    throw new Uncomputed(HohenheimMicrocopy.VIOLATIONS.of("served_folders_account_twice")
                        .withArg("account", account.name()));
                }
            }
        }
        List<ServedState.Share> shares = new ArrayList<>();
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (Row folder : served(server, place, folders)) {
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
            shares.add(new ServedState.Share(folder.get(SharedFolderModel.NAME), SharedFolders.hostPathOf(folder),
                group, readers, writers));
        }
        if (shares.isEmpty()) {
            // No folder to serve (none made, or every one on a pool that is closed): Samba serves nothing.
            return ServedState.NOTHING;
        }
        List<ServedState.Account> served = new ArrayList<>();
        groups.forEach((account, written) -> served.add(new ServedState.Account(account, null,
            accounts.get(account).ntHash(), written)));
        return new ServedState(RemoteFolderKinds.SMB.servedPort(), List.of(address), List.of(range), shares, served);
    }

    /**
     * @return the server's shared folders on its own storage that hold their group, less those on a pool that is not
     *         open or whose place is {@code place}, and those of {@code folders}
     */
    private static @NonNull List<Row> served(@NonNull Row server, @Nullable String place,
                                             @NonNull Set<Integer> folders) {
        List<Row> pools = Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID));
        List<Row> served = new ArrayList<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID))) {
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
    private static @NonNull ServedState narrowed(@NonNull ServedState state, @NonNull Row server,
                                                 @Nullable String place, @NonNull Set<Integer> folders) {
        Set<String> gone = new HashSet<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID))) {
            if (folders.contains((Integer) folder.get(SharedFolderModel.ID))) {
                gone.add(folder.get(SharedFolderModel.NAME));
            }
        }
        List<ServedState.Share> shares = new ArrayList<>();
        Set<String> kept = new HashSet<>();
        for (ServedState.Share share : state.shares()) {
            if (!gone.contains(share.name()) && (place == null || !share.path().startsWith(place + "/"))) {
                shares.add(share);
                kept.addAll(share.accounts());
            }
        }
        if (shares.isEmpty()) {
            return ServedState.NOTHING;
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
        return new ServedState(state.port(), state.addresses(), state.ranges(), shares, accounts);
    }

    /** Latches the server's serving settled, or not as set with why; the latch's won move sends the one alert. */
    private static void judge(@NonNull Row server, @Nullable Microcopy why) {
        int id = server.get(HostModel.ID);
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        if (why == null) {
            UNSETTLED.remove(id);
        } else {
            UNSETTLED.compute(id, (key, was) -> new Unsettled(was == null ? Now.instant() : was.since(), why));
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
