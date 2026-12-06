package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The machine a server row runs on, as a network of one's own needs it: one Linux bridge reaches the apps of every row
 * on that machine (its Incus daemon and its Docker daemon are two rows), and its kernel is reached through the first
 * row that declares a shell there.
 *
 * AIDEV-NOTE: rows are one machine when they name the same host: the host of a row's ssh lane, else of its https
 * Incus address, else the controller's own machine ("local"). Two spellings of one machine (a name and an address)
 * read as two machines, which refuses a join, never lets one through to another machine.
 *
 * @param key  the machine's key
 * @param rows every server row on it, the network's own first when it is one of them
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record OwnNetworkMachine(@NonNull String key, @NonNull List<Row> rows) {

    /** The key of the controller's own machine. */
    public static final String LOCAL = "local";

    /** @return the machine a server row runs on, with every row on it */
    public static @NonNull OwnNetworkMachine of(@NonNull Row server) {
        String key = keyOf(server);
        List<Row> rows = new ArrayList<>();
        rows.add(server);
        for (Row row : Models.get(HostModel.class).find().all()) {
            if (!row.get(HostModel.ID).equals(server.get(HostModel.ID)) && key.equals(keyOf(row))) {
                rows.add(row);
            }
        }
        return new OwnNetworkMachine(key, List.copyOf(rows));
    }

    /** @return the key of the machine one row runs on */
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

    /** @return whether two rows run on one machine */
    public static boolean sameMachine(@NonNull Row one, @NonNull Row other) {
        return keyOf(one).equals(keyOf(other));
    }

    /** @return the machine's Incus row, or null when it runs no Incus daemon Hohenheim knows */
    public @Nullable Row incus() {
        return this.rows.stream().filter(HostModel::isIncus).findFirst().orElse(null);
    }

    /** @return the machine's Docker row, or null when it runs no Docker daemon Hohenheim knows */
    public @Nullable Row docker() {
        return this.rows.stream().filter(HostModel::runsDocker).findFirst().orElse(null);
    }

    /** @return the row whose ssh lane reaches the machine's kernel, or null when none declares one */
    private @Nullable Row shellRow() {
        return this.rows.stream().filter(HostModel::hasSshLane).findFirst().orElse(null);
    }

    /**
     * @return the shell on the machine itself
     * @throws IOException when no row declares a shell on a machine that is not the controller's
     */
    public @NonNull HostShell shell() throws IOException {
        Row lane = this.shellRow();
        if (lane != null) {
            return HostShell.forHost(lane);
        }
        if (LOCAL.equals(this.key)) {
            return HostShell.local();
        }
        throw new IOException("no server on " + this.key + " declares an ssh lane, so its kernel cannot be reached");
    }

    /** @return whether Hohenheim reaches the machine's kernel: a row declares its shell, or it is the controller's */
    public boolean kernelReachable() {
        return this.shellRow() != null || LOCAL.equals(this.key);
    }

    /**
     * @return the applier for the machine's own kernel
     * @throws IOException when no row declares a shell on a machine that is not the controller's
     */
    public @NonNull WorkloadNetworkPolicy policy() throws IOException {
        Row lane = this.shellRow();
        if (!this.kernelReachable()) {
            throw new IOException("no server on " + this.key
                + " declares an ssh lane, so its kernel cannot be reached");
        }
        return WorkloadNetworkPolicy.forMachineOf(lane != null ? lane : this.rows.getFirst());
    }
}
