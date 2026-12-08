package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.protoblast.common.registry.KeyedRegistry;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * THE registry of the tiers of a sandbox, by token: a task keeps nothing between makes, a computer keeps its disk.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxTiers {

    private static final KeyedRegistry<String, SandboxTier> TIERS =
        KeyedRegistry.create(HohenheimIds.id("sandbox_tier"));

    /** A short-lived confined Docker container with a working folder in memory: destroyed when idle. */
    public static final SandboxTier TASK = register(new SandboxTier() {

        @Override
        public @NonNull String token() {
            return "task";
        }

        @Override
        public boolean allowedBy(@NonNull SandboxBudget budget) {
            return budget.count() > 0 && budget.memoryMb() > 0 && !budget.images().isEmpty();
        }

        @Override
        public @NonNull List<SandboxNetwork> networks() {
            return List.of(SandboxNetworks.NONE);
        }

        @Override
        public boolean grants(@NonNull SandboxBudget budget, @NonNull SandboxNetwork network) {
            return network == SandboxNetworks.NONE;
        }

        @Override
        public @Nullable SandboxNetwork defaultNetwork(@NonNull SandboxBudget budget) {
            return SandboxNetworks.NONE;
        }

        @Override
        public @NonNull Row make(@NonNull Row app, @NonNull Map<?, ?> sent, @NonNull SandboxNetwork network) {
            return Sandboxes.makeTask(app, sent);
        }

        @Override
        public @NonNull Row start(@NonNull Row sandbox) {
            throw keepsNothing();
        }

        @Override
        public @NonNull Row stop(@NonNull Row sandbox) {
            throw keepsNothing();
        }

        @Override
        public @NonNull SandboxRun begin(@NonNull Row sandbox, Sandboxes.@NonNull Command command,
                                        boolean mayStart) {
            return Sandboxes.begin(sandbox, command);
        }

        @Override
        public @NonNull String fileNameOf(@Nullable String path) {
            return Sandboxes.pathOf(path)[1];
        }

        @Override
        public @NonNull Moved put(@NonNull Row sandbox, @Nullable String path, @NonNull Supplier<byte[]> body,
                                  boolean mayStart) {
            return new Moved(Sandboxes.put(sandbox, path, body), false);
        }

        @Override
        public @NonNull Moved get(@NonNull Row sandbox, @Nullable String path, @NonNull Path into,
                                  boolean mayStart) {
            return new Moved(Sandboxes.get(sandbox, path, into), false);
        }

        @Override
        public boolean destroy(@NonNull Row sandbox) {
            return Sandboxes.destroyTask(sandbox);
        }

        @Override
        public boolean withdrawn(@NonNull Row sandbox) {
            return Sandboxes.destroyTask(sandbox);
        }

        @Override
        public @NonNull Row observed(@NonNull Row sandbox) {
            return sandbox;
        }

        @Override
        public int sweep(@NonNull List<Row> sandboxes) {
            return Sandboxes.sweepTasks(sandboxes);
        }

        @Override
        public int chargedMb(@NonNull Row sandbox) {
            Integer memory = sandbox.get(SandboxModel.MEMORY_MB);
            Integer work = sandbox.get(SandboxModel.WORK_MB);
            return (memory == null ? 0 : memory) + (work == null ? 0 : work);
        }

        @Override
        public @NonNull String workPath() {
            return Sandboxes.WORK_PATH;
        }

        @Override
        public void describe(@NonNull Row sandbox, @NonNull Map<String, Object> body) {
            body.put("disk_gb", null);
            body.put("folders", List.of());
        }

        /**
         * AIDEV-NOTE: a task's container is made from its own confined spec (Sandboxes), never through an app
         * record and its mount driver, and a use names an app record: mounting a folder into it would be a second
         * mount mechanism, so it takes none.
         */
        @Override
        public boolean takesFolders() {
            return false;
        }

        private @NonNull RuntimeException keepsNothing() {
            return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_TIER_KEEPS_NOTHING, "sandbox_tier_keeps_nothing",
                null);
        }
    });

    /** A system container of its own, owned by the app: stopped when idle, its disk kept until it is removed. */
    public static final SandboxTier COMPUTER = register(new SandboxTier() {

        @Override
        public @NonNull String token() {
            return "computer";
        }

        @Override
        public boolean allowedBy(@NonNull SandboxBudget budget) {
            return budget.computers() > 0 && budget.runningMemoryMb() > 0 && budget.diskGb() > 0
                && !budget.computerImages().isEmpty();
        }

        @Override
        public @NonNull List<SandboxNetwork> networks() {
            // The networks a system container can be put on: an Incus guest's mode behind the isolation ACL.
            return SandboxNetworks.all().stream().filter(network -> network.guestMode() != null).toList();
        }

        @Override
        public boolean grants(@NonNull SandboxBudget budget, @NonNull SandboxNetwork network) {
            return budget.networks().contains(network.token());
        }

        @Override
        public @Nullable SandboxNetwork defaultNetwork(@NonNull SandboxBudget budget) {
            return this.grants(budget, SandboxNetworks.INTERNET) ? SandboxNetworks.INTERNET : null;
        }

        @Override
        public @NonNull Row make(@NonNull Row app, @NonNull Map<?, ?> sent, @NonNull SandboxNetwork network) {
            return Computers.make(app, sent, network);
        }

        @Override
        public @NonNull Row start(@NonNull Row sandbox) {
            return Computers.start(sandbox);
        }

        @Override
        public @NonNull Row stop(@NonNull Row sandbox) {
            return Computers.stop(sandbox);
        }

        @Override
        public @NonNull SandboxRun begin(@NonNull Row sandbox, Sandboxes.@NonNull Command command,
                                        boolean mayStart) {
            return Computers.begin(sandbox, command, mayStart);
        }

        @Override
        public @NonNull String fileNameOf(@Nullable String path) {
            String absolute = Computers.pathOf(path);
            return absolute.substring(absolute.lastIndexOf('/') + 1);
        }

        @Override
        public @NonNull Moved put(@NonNull Row sandbox, @Nullable String path, @NonNull Supplier<byte[]> body,
                                  boolean mayStart) {
            return Computers.put(sandbox, path, body, mayStart);
        }

        @Override
        public @NonNull Moved get(@NonNull Row sandbox, @Nullable String path, @NonNull Path into,
                                  boolean mayStart) {
            return Computers.get(sandbox, path, into, mayStart);
        }

        @Override
        public boolean destroy(@NonNull Row sandbox) {
            return Computers.remove(sandbox);
        }

        @Override
        public boolean withdrawn(@NonNull Row sandbox) {
            return Computers.stopUnlessInUse(sandbox);
        }

        @Override
        public @NonNull Row observed(@NonNull Row sandbox) {
            return Computers.observed(sandbox);
        }

        @Override
        public int sweep(@NonNull List<Row> sandboxes) {
            return Computers.sweep(sandboxes);
        }

        @Override
        public int chargedMb(@NonNull Row sandbox) {
            // Its system container books its own memory on its server (InstanceCapacity), and its memory is held of
            // the app's running-memory allowance, never of the task budget.
            return 0;
        }

        @Override
        public @NonNull String workPath() {
            return Computers.HOME;
        }

        @Override
        public void describe(@NonNull Row sandbox, @NonNull Map<String, Object> body) {
            body.put("disk_gb", sandbox.get(SandboxModel.DISK_GB));
            body.put("folders", SandboxFolders.attachedTo(sandbox));
        }

        @Override
        public boolean takesFolders() {
            return true;
        }
    });

    /** A virtual machine of its own: declared by the contract, built by no wave yet, so allowed to no app. */
    public static final SandboxTier VM = register(new Unbuilt("vm"));

    private SandboxTiers() {
    }

    private static @NonNull SandboxTier register(@NonNull SandboxTier tier) {
        TIERS.add(tier.token(), tier);
        return tier;
    }

    /** @return the tier of a token, null for none */
    public static @Nullable SandboxTier get(@Nullable String token) {
        return token == null ? null : TIERS.get(token);
    }

    /** @return a sandbox's tier; a row storing none (every one made before tiers) is a task, an unknown one null */
    public static @Nullable SandboxTier of(@NonNull Row sandbox) {
        String stored = sandbox.get(SandboxModel.TIER);
        return stored == null ? TASK : get(stored);
    }

    /**
     * A sandbox's tier, for a route about to serve it.
     *
     * @throws IllegalStateException for a tier this build does not know: such a sandbox is never served
     */
    public static @NonNull SandboxTier require(@NonNull Row sandbox) {
        SandboxTier tier = of(sandbox);
        if (tier == null) {
            throw new IllegalStateException("sandbox " + sandbox.get(SandboxModel.ID) + " names the tier '"
                + sandbox.get(SandboxModel.TIER) + "', which this build does not know");
        }
        return tier;
    }

    /** @return every tier this build registers, in registration order */
    public static @NonNull List<SandboxTier> all() {
        return TIERS.registryEntries().stream().map(KeyedRegistry.Entry::value).toList();
    }

    /** @return the tokens of the tiers the budget allows, in registration order */
    public static @NonNull List<String> allowedBy(@NonNull SandboxBudget budget) {
        return all().stream().filter(tier -> tier.allowedBy(budget)).map(SandboxTier::token).toList();
    }

    /** A tier the contract names that no wave built: no budget allows it, so nothing past the allowance is reached. */
    private record Unbuilt(@NonNull String token) implements SandboxTier {

        @Override
        public boolean allowedBy(@NonNull SandboxBudget budget) {
            return false;
        }

        @Override
        public @NonNull List<SandboxNetwork> networks() {
            return List.of();
        }

        @Override
        public boolean grants(@NonNull SandboxBudget budget, @NonNull SandboxNetwork network) {
            return false;
        }

        @Override
        public @Nullable SandboxNetwork defaultNetwork(@NonNull SandboxBudget budget) {
            return null;
        }

        @Override
        public @NonNull Row make(@NonNull Row app, @NonNull Map<?, ?> sent, @NonNull SandboxNetwork network) {
            throw unbuilt();
        }

        @Override
        public @NonNull Row start(@NonNull Row sandbox) {
            throw unbuilt();
        }

        @Override
        public @NonNull Row stop(@NonNull Row sandbox) {
            throw unbuilt();
        }

        @Override
        public @NonNull SandboxRun begin(@NonNull Row sandbox, Sandboxes.@NonNull Command command,
                                        boolean mayStart) {
            throw unbuilt();
        }

        @Override
        public @NonNull String fileNameOf(@Nullable String path) {
            throw unbuilt();
        }

        @Override
        public @NonNull Moved put(@NonNull Row sandbox, @Nullable String path, @NonNull Supplier<byte[]> body,
                                  boolean mayStart) {
            throw unbuilt();
        }

        @Override
        public @NonNull Moved get(@NonNull Row sandbox, @Nullable String path, @NonNull Path into,
                                  boolean mayStart) {
            throw unbuilt();
        }

        @Override
        public boolean destroy(@NonNull Row sandbox) {
            throw unbuilt();
        }

        @Override
        public boolean withdrawn(@NonNull Row sandbox) {
            throw unbuilt();
        }

        @Override
        public @NonNull Row observed(@NonNull Row sandbox) {
            return sandbox;
        }

        @Override
        public int sweep(@NonNull List<Row> sandboxes) {
            // Never made, so never swept; a row naming it is left as an unknown tier's would be.
            return 0;
        }

        @Override
        public int chargedMb(@NonNull Row sandbox) {
            return 0;
        }

        @Override
        public @NonNull String workPath() {
            throw unbuilt();
        }

        @Override
        public void describe(@NonNull Row sandbox, @NonNull Map<String, Object> body) {
            throw unbuilt();
        }

        @Override
        public boolean takesFolders() {
            return false;
        }

        private @NonNull IllegalStateException unbuilt() {
            return new IllegalStateException("the sandbox tier '" + this.token + "' is built by no wave yet");
        }
    }
}
