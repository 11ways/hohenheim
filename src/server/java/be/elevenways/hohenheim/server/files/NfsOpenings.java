package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NfsOpeningModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PortFrom;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.net.AddressScope;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * THE rules of a shared folder opened by NFS (NfsOpeningModel): which folder may be opened so and to which computers,
 * what each opening asks of its server, and that the server is set (ServedFolders) once one is made or closed.
 *
 * AIDEV-NOTE: nobody signs in over NFS, so an opening is a statement of trust in whoever works at an address. It is
 * therefore never to the internet: every address of it lies whole in a range of local networks, and its server's local
 * network counts only while it is such a range itself.
 *
 * AIDEV-NOTE: where two openings of a folder hold one computer, the narrower one counts (a television may read where
 * one desk writes); the same addresses twice are refused, and where the server's local network turns out to be a range
 * another opening names, that range gets the lesser of the two.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NfsOpenings {

    private static final String CLOSED_ON = "hohenheim.nfs-opening.closed-on";

    private static volatile boolean installed;

    private NfsOpenings() {
    }

    /** Installs the rules on the write pipeline; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        NfsOpeningModel.SCHEMA.addBeforeValidateHook(NfsOpenings::beforeWrite);
        NfsOpeningModel.SCHEMA.addAfterSaveHook(context -> {
            Row opening = context.getRow();
            Row folder = opening == null ? null : folderOf(opening);
            if (folder != null) {
                ServedFolders.openedByNfs(folder.get(SharedFolderModel.SERVER_ID));
                if (Boolean.TRUE.equals(opening.get(NfsOpeningModel.WRITES))) {
                    AccessRepairs.writerCame(folder.get(SharedFolderModel.ID));
                }
            }
        });
        NfsOpeningModel.SCHEMA.addBeforeRemoveHook(context -> {
            List<Integer> servers = new ArrayList<>();
            context.eachDoomedRow(opening -> {
                Row folder = folderOf(opening);
                if (folder != null) {
                    servers.add(folder.get(SharedFolderModel.SERVER_ID));
                }
            });
            context.setAttribute(CLOSED_ON, List.copyOf(servers));
        });
        NfsOpeningModel.SCHEMA.addAfterRemoveHook(context -> {
            if (context.getAttribute(CLOSED_ON) instanceof List<?> servers) {
                servers.stream().distinct().forEach(server -> ServedFolders.closedByNfs((Integer) server));
            }
        });
    }

    private static @Nullable Row folderOf(@NonNull Row opening) {
        Integer folderId = opening.get(NfsOpeningModel.FOLDER_ID);
        return folderId == null ? null : Models.get(SharedFolderModel.class).findById(folderId);
    }

    /** Refuses an opening its server cannot keep or that reaches past local networks, and spells its addresses. */
    private static void beforeWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row stored = StoredRows.of(Models.get(NfsOpeningModel.class), row);
        if (stored != null) {
            if (row.changes(NfsOpeningModel.FOLDER_ID, stored) || row.changes(NfsOpeningModel.OPEN_TO, stored)
                    || row.changes(NfsOpeningModel.WRITES, stored)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("nfs_opening_fixed"));
            }
            return;
        }
        Row folder = folderOf(row);
        Row server = folder == null ? null : SharedFolders.serverOf(folder);
        if (folder == null || server == null) {
            throw Violations.ofField(NfsOpeningModel.FOLDER_ID.getName(), row.get(NfsOpeningModel.FOLDER_ID),
                HohenheimMicrocopy.VIOLATIONS.of("nfs_opening_no_folder"));
        }
        Microcopy never = refusalOf(folder, server);
        if (never != null) {
            throw Violations.ofForm(never);
        }
        String field = NfsOpeningModel.OPEN_TO.getName();
        String folderName = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        String said = row.get(NfsOpeningModel.OPEN_TO);
        PortFrom from = PortFrom.parse(field, folderName, said == null ? "" : said);
        for (String address : from.addresses()) {
            if (!local(address)) {
                throw Violations.ofField(field, address, HohenheimMicrocopy.VIOLATIONS.of(address.indexOf(':') >= 0
                    ? "nfs_opening_ipv6" : "nfs_opening_not_local").withArg("address", address));
            }
        }
        String range = localRangeOf(server);
        if (from.localNetwork() && range != null && !local(range)) {
            throw Violations.ofField(field, range, HohenheimMicrocopy.VIOLATIONS.of("nfs_opening_local_public")
                .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))).withArg("range", range));
        }
        for (Row other : Models.get(NfsOpeningModel.class).findOf(List.of((Integer) folder.get(
                SharedFolderModel.ID)))) {
            PortFrom open = fromOf(other);
            String twice = from.localNetwork() && open.localNetwork() ? PortFrom.LOCAL : from.addresses().stream()
                .filter(open.addresses()::contains).findFirst().orElse(null);
            if (twice != null) {
                throw Violations.ofField(field, twice, HohenheimMicrocopy.VIOLATIONS.of("nfs_opening_twice")
                    .withArg("folder", folderName).withArg("who", PortFrom.LOCAL.equals(twice)
                        ? HohenheimMicrocopy.SHARED_FOLDER.of("nfs_who_local") : Microcopy.literal(twice)));
            }
        }
        row.set(NfsOpeningModel.OPEN_TO, from.spec());
    }

    /**
     * @return why a folder can be opened by NFS to nobody: it is another machine's, or its server does not serve its
     *         folders to computers; null where it can
     */
    public static @Nullable Microcopy refusalOf(@NonNull Row folder, @NonNull Row server) {
        if (RemoteFolders.isRemote(folder) || folder.get(SharedFolderModel.GROUP_ID) == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("nfs_opening_remote")
                .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME)));
        }
        return Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS)) ? null
            : HohenheimMicrocopy.VIOLATIONS.of("nfs_opening_not_served")
                .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
    }

    /** @return the range of the local network the server's machine is on, as last read; null while none was */
    private static @Nullable String localRangeOf(@NonNull Row server) {
        Row network = LocalNetworks.ofMachine(ServerMachines.recordsOf(server));
        return network == null ? null : network.get(LocalNetworkModel.RANGE);
    }

    /** @return whether an address or block is IPv4 and lies whole in one range of local networks */
    static boolean local(@NonNull String spelled) {
        IpRanges.Range range = AccessRuleModel.parseNetwork(spelled);
        if (range == null || range.network().length != 4) {
            return false;
        }
        AddressScope scope = AddressScope.of(range.first());
        return scope.reach() == AddressScope.Reach.LOCAL_NETWORK && AddressScope.of(range.last()) == scope;
    }

    /** @return who an opening lets in, as stored */
    public static @NonNull PortFrom fromOf(@NonNull Row opening) {
        return PortFrom.parse(NfsOpeningModel.OPEN_TO.getName(), "", opening.get(NfsOpeningModel.OPEN_TO));
    }

    /**
     * @param localNetwork the ranges of its server's local network, what {@code local} means
     * @return the addresses and blocks an opening lets in; the local network's only where it is a range of such networks
     */
    static @NonNull List<String> rangesOf(@NonNull Row opening, @NonNull List<String> localNetwork) {
        PortFrom from = fromOf(opening);
        List<String> ranges = new ArrayList<>(from.addresses());
        if (from.localNetwork()) {
            localNetwork.stream().filter(NfsOpenings::local).forEach(ranges::add);
        }
        return ranges;
    }

    /**
     * @return whether a computer may write the folder by NFS: as with an app that writes in it, every folder in it must
     *         then give its access to what is made there (AccessRepairs), for NFS, unlike SMB, leaves a new file what
     *         the folder round it and the computer's umask make of it
     */
    public static boolean writtenBy(int folderId) {
        return Models.get(NfsOpeningModel.class).findOf(List.of(folderId)).stream()
            .anyMatch(opening -> Boolean.TRUE.equals(opening.get(NfsOpeningModel.WRITES)));
    }

    /** @return whether any shared folder of the server is opened by NFS while it serves its folders */
    public static boolean opensAny(@NonNull Row server) {
        if (!Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS))) {
            return false;
        }
        List<Integer> folders = Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID)).stream()
            .map(folder -> (Integer) folder.get(SharedFolderModel.ID)).toList();
        return !Models.get(NfsOpeningModel.class).findOf(folders).isEmpty();
    }

    /**
     * What a machine opens by NFS as set.
     *
     * @param folders the folders it may open, by id: those of every record of it that serves, a closed pool's included
     * @param shares  the shares of those it serves now, by folder id
     * @param address its own address on the local network, where nfsd listens
     * @param range   that network's range, what an opening's {@code local} means
     */
    static @NonNull ServedNfs computed(@NonNull Collection<Integer> folders,
                                       @NonNull Map<Integer, ServedState.Share> shares, @NonNull String address,
                                       @NonNull String range) {
        Map<Integer, Map<String, Boolean>> given = new LinkedHashMap<>();
        for (Row opening : Models.get(NfsOpeningModel.class).findOf(folders)) {
            List<String> ranges = rangesOf(opening, List.of(range));
            Map<String, Boolean> of = given.computeIfAbsent(opening.get(NfsOpeningModel.FOLDER_ID),
                ignored -> new TreeMap<>());
            boolean writes = Boolean.TRUE.equals(opening.get(NfsOpeningModel.WRITES));
            ranges.forEach(one -> of.merge(one, writes, Boolean::logicalAnd));
        }
        if (given.isEmpty()) {
            return ServedNfs.NONE;
        }
        List<ServedNfs.Export> exports = new ArrayList<>();
        Set<String> away = new TreeSet<>();
        given.forEach((folderId, ranges) -> {
            ServedState.Share share = shares.get(folderId);
            if (share == null) {
                away.addAll(ranges.keySet());
                return;
            }
            if (ranges.isEmpty()) {
                return;
            }
            TreeSet<String> reads = new TreeSet<>();
            TreeSet<String> writes = new TreeSet<>();
            ranges.forEach((one, may) -> (may ? writes : reads).add(one));
            exports.add(new ServedNfs.Export(share.name(), share.path(), share.group(), ServedNfs.fsidOf(share.path()),
                reads, writes));
        });
        return new ServedNfs(RemoteFolderKinds.NFS.servedPort(), List.of(address), exports).withAway(away);
    }
}
