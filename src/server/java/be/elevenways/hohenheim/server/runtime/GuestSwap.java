package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How the swap of an in-place restore writes a filled stand-in's images into its STOPPED machine
 * ({@link NativeSnapshotSupport#replaceFromStandIn}), decided once before anything stops; the room the restore needs
 * and the swap itself both read it.
 *
 * AIDEV-NOTE: measured on Daystrom 2026-12-19 (Incus 7.3, btrfs, kernel 7.1): {@code cp --reflink=always} of a
 * 10 GiB root.img from one stopped VM's folder into another's took 0.11 s and left the pool's free bytes as they
 * were; the target booted with the copied disk, kept its MAC, uuid and snapshots, and a snapshot taken before the
 * clone restored its old disk. Every VM folder and its files carry the NOCOW flag ({@code C}); btrfs refuses to clone
 * between files whose flag differs (EINVAL), so the helper gives each part the flag of the file it clones.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class GuestSwap {

    /** The way a swap takes; each says how many more copies of the restore it writes beside the stand-in's. */
    public enum Way {

        /** Each image the backup carries cloned from the stand-in into the guest's folder: no data written again. */
        REFLINK("reflink", 0),

        /** Incus refreshes the guest from the stand-in: every image written once more beside the way back's. */
        REFRESH("refresh", 1);

        private final @NonNull String word;
        private final int copies;

        Way(@NonNull String word, int copies) {
            this.word = word;
            this.copies = copies;
        }

        /** @return the word the helper's probe says it in */
        public @NonNull String word() {
            return this.word;
        }

        /** @return the copies of what the restore writes that the swap writes once more */
        public int copies() {
            return this.copies;
        }
    }

    /** What the helper's arm prints before its answer. */
    public static final String SAID = "swap ";

    /** What a file cloned beside its destination adds to its name until it is renamed over it. */
    public static final String PART = ".hohenheim-part";

    /** The helper's exit when a reflink swap failed before its first rename: every part removed, the guest as it was. */
    public static final int UNTOUCHED_EXIT = 5;

    /** How long the helper may take: a few clones, which write no data, and two daemon reads. */
    private static final long HELPER_SECONDS = 120;

    private GuestSwap() {
    }

    /**
     * Asks the server's helper whether every pool the swap writes into clones a file without writing its data. An
     * older helper, or one that does not answer, leaves the swap a refresh: never an unknown taken as a clone.
     *
     * @param diskPools each data disk's pool by device, beside the guest's root pool
     */
    static @NonNull Way probe(@Nullable String serverName, @NonNull String guest, @NonNull String pool,
                              @NonNull Map<String, String> diskPools) {
        List<String> arguments = arguments("probe", guest, pool, diskPools);
        try {
            HostShell.Result result = helper(serverName, arguments);
            String said = PrivilegedHelper.saidBy(result.text());
            if (result.ok() && said.equals(SAID + Way.REFLINK.word())) {
                return Way.REFLINK;
            }
            Blast.log("GUEST SWAP: guest", guest, "swaps by refresh -", said);
        } catch (IOException | RuntimeException unasked) {
            Blast.log("GUEST SWAP: guest", guest, "swaps by refresh, its helper was not asked -", unasked.getMessage());
        }
        return Way.REFRESH;
    }

    /**
     * Clones the stopped stand-in's image, each data disk's and each state file named into the stopped guest by the
     * server's helper: each beside its destination first, its length checked, then all renamed over theirs.
     *
     * @param stateFiles the state files the machine's archive names (NativeSnapshotSupport.GuestFacts#stateFiles)
     * @throws IOException naming what the helper said; {@link #UNTOUCHED_EXIT} says the guest is as it was
     */
    static void reflink(@Nullable String serverName, @NonNull String guest, @NonNull String pool,
                        @NonNull Map<String, String> diskPools, @NonNull Collection<String> stateFiles)
            throws IOException {
        List<String> arguments = arguments("reflink", guest, pool, diskPools);
        Set<String> states = new LinkedHashSet<>(stateFiles);
        arguments.addAll(states);
        HostShell.Result result = helper(serverName, arguments);
        if (!result.ok()) {
            throw new IOException("The swap of " + guest + " by reflink failed (exit " + result.exitCode()
                + (result.exitCode() == UNTOUCHED_EXIT ? ", nothing of it replaced" : "") + "): "
                + PrivilegedHelper.saidBy(result.text()));
        }
        Blast.log("GUEST SWAP: guest", guest, "-", PrivilegedHelper.saidBy(result.text()));
    }

    private static @NonNull List<String> arguments(@NonNull String mode, @NonNull String guest, @NonNull String pool,
                                                   @NonNull Map<String, String> diskPools) {
        List<String> arguments = new ArrayList<>(List.of(mode, guest, pool));
        diskPools.forEach((device, diskPool) -> arguments.add(device + "@" + diskPool));
        return arguments;
    }

    private static HostShell.@NonNull Result helper(@Nullable String serverName, @NonNull List<String> arguments)
            throws IOException {
        Row server = serverName == null ? null : Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "' holds the daemon");
        }
        HostShell shell = HostShell.forHost(server);
        return shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.GUEST_SWAP,
            arguments.toArray(String[]::new)), HELPER_SECONDS);
    }
}
