package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * THE fact of which server records are one machine (its Incus daemon and its Docker daemon are two records): what a
 * machine's own screen, its picture of itself and a network of one's own read.
 *
 * AIDEV-NOTE: records are one machine when they name the same host: the host of a record's ssh lane, else of its https
 * Incus address, else the controller's own machine ({@link #LOCAL}: the controller's record, and an Incus daemon on
 * its local socket). Two spellings of one machine (a name and an address) read as two machines, which keeps two
 * screens and refuses a join, never lets one through to another machine. This differs from
 * {@link HostShell#machineOf}, which says where a record's SHELL runs: an Incus daemon over https with no ssh lane has
 * its shell on the controller and its daemon elsewhere.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerMachines {

    /** The key of the controller's own machine. */
    public static final String LOCAL = "local";

    private ServerMachines() {
    }

    /** @return the key of the machine one record runs on */
    public static @NonNull String keyOf(@NonNull Row server) {
        if (HostModel.hasSshLane(server)) {
            return HostKeys.parseTarget(server.get(HostModel.SSH_TARGET)).host().toLowerCase(Locale.ROOT);
        }
        if (HostModel.isIncusHttps(server)) {
            try {
                return IncusEndpoint.of(server).host().toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException unreadable) {
                return "unreadable:" + server.get(HostModel.ID);
            }
        }
        return LOCAL;
    }

    /** @return whether two records run on one machine */
    public static boolean sameMachine(@NonNull Row one, @NonNull Row other) {
        return keyOf(one).equals(keyOf(other));
    }

    /** @return every record of the server's machine by id, the server among them; one query */
    public static @NonNull List<Row> recordsOf(@NonNull Row server) {
        return recordsOf(server, Models.get(HostModel.class).find().all());
    }

    /**
     * @param all every server record, as read once by the caller
     * @return every record of the server's machine by id, the server itself as given
     */
    public static @NonNull List<Row> recordsOf(@NonNull Row server, @NonNull Collection<Row> all) {
        String key = keyOf(server);
        List<Row> records = new ArrayList<>();
        records.add(server);
        for (Row row : all) {
            if (!Objects.equals(row.get(HostModel.ID), server.get(HostModel.ID)) && key.equals(keyOf(row))) {
                records.add(row);
            }
        }
        return byId(records);
    }

    private static @NonNull List<Row> byId(@NonNull List<Row> records) {
        records.sort(Comparator.comparing(row -> (Integer) row.get(HostModel.ID),
            Comparator.nullsLast(Comparator.naturalOrder())));
        return records;
    }

    /** @return every record of the machine with this key ({@link #keyOf}), by id; one query */
    public static @NonNull List<Row> recordsOfMachine(@NonNull String machine) {
        List<Row> records = new ArrayList<>();
        for (Row row : Models.get(HostModel.class).find().all()) {
            if (machine.equals(keyOf(row))) {
                records.add(row);
            }
        }
        return byId(records);
    }

    /**
     * @return whether a shell of this controller runs on the machine the record names: its ssh lane, or the
     *         controller's own machine; never an Incus daemon over https alone, whose record's shell is the controller's
     */
    public static boolean reachesItself(@NonNull Row record) {
        return HostModel.hasSshLane(record) || LOCAL.equals(keyOf(record));
    }

    /**
     * @param records every record of one machine ({@link #recordsOf}), by id
     * @return the record its machine is read and driven through: the first not quarantined whose shell runs on the
     *         machine itself ({@link #reachesItself}); null when no record's does, or every such record is quarantined
     */
    public static @Nullable Row shellRecord(@NonNull List<Row> records) {
        for (Row record : records) {
            if (record.get(HostModel.QUARANTINED_AT) == null && reachesItself(record)) {
                return record;
            }
        }
        return null;
    }

    /**
     * How a machine is named to a person: as {@link ServerPrograms#nameOf} names the controller's own record where the
     * machine is the controller's, else as it names the machine's first record (the oldest, the one it was enrolled
     * with), so a machine of one record keeps that record's name.
     *
     * AIDEV-NOTE: the ONE answer of a machine's name; the controller's own name is decided in ServerPrograms#nameOf
     * alone. A second record of the controller's machine (its Incus record) keeps its own name everywhere a RECORD is
     * named (ServerPrograms#nameOf of it, which VpnLanRoute also writes into NetBird): only screen words name the
     * machine.
     *
     * @param records every record of one machine ({@link #recordsOf}), by id
     */
    public static @NonNull String nameOf(@NonNull List<Row> records) {
        return nameOf(records, HostModel.localHostId());
    }

    /**
     * {@link #nameOf(List)} for a caller naming many machines, which reads the controller's own record once.
     *
     * @param controllerId the controller's own record's id (HostModel.localHostId)
     */
    public static @NonNull String nameOf(@NonNull List<Row> records, int controllerId) {
        for (Row record : records) {
            if (Objects.equals(record.get(HostModel.ID), controllerId)) {
                return ServerPrograms.nameOf(record, controllerId);
            }
        }
        return ServerPrograms.nameOf(records.getFirst(), controllerId);
    }

    /** What one server's read says, from every record read once by the caller. */
    @FunctionalInterface
    public interface Lines {

        /**
         * @param all          every server record
         * @param controllerId the controller's own record's id (HostModel.localHostId)
         * @return the server's lines, none for nothing to say
         */
        @NonNull List<RecordReadLines.Line> of(@NonNull Row server, @NonNull List<Row> all, int controllerId);
    }

    /**
     * THE lane of a server read's lines drawn from its records (ProcessorBoost, SshPenalties, the leftovers of
     * removals): the servers the keys name, each with the lines it has, every record read in one query however many
     * are asked, so a machine-wide state is judged across its records without another.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull Lines lines) {
        Map<String, List<RecordReadLines.Line>> read = new LinkedHashMap<>();
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return read;
        }
        List<Row> all = Models.get(HostModel.class).find().all();
        int controllerId = HostModel.localHostId();
        for (Row server : all) {
            if (!ids.contains((Integer) server.get(HostModel.ID))) {
                continue;
            }
            List<RecordReadLines.Line> said = lines.of(server, all, controllerId);
            if (!said.isEmpty()) {
                read.put(String.valueOf((Object) server.get(HostModel.ID)), said);
            }
        }
        return read;
    }

    /** @return one read line called {@code name} saying {@code words}, none for no words */
    public static @NonNull List<RecordReadLines.Line> line(@NonNull String name, @NonNull AccessContext access,
                                                           @Nullable Microcopy words) {
        return words == null ? List.of() : List.of(new RecordReadLines.Line(name, access.text(words)));
    }
}
