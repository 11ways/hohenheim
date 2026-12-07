package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.quota.ChargedDimension;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a task sandbox holds against its server's memory: the same host bucket an app's reservation books into.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxCapacity {

    /**
     * A sandbox's memory cap plus its working folder, booked on its server when it is made and handed back when it
     * is destroyed.
     *
     * AIDEV-NOTE: the working folder is a tmpfs, so its pages are host memory too, and a file put into it is written
     * by the daemon, outside the sandbox's own memory cap: memory plus folder is what the host can lose to one
     * sandbox (/tmp is charged to the sandbox's own cap, as its own processes write it). The stamp is what a destroy
     * hands back, whatever the settings say by then.
     */
    public static final ChargedDimension HOST_MEMORY = new ChargedDimension() {

        @Override
        public @NonNull String key() {
            return "sandbox_host_memory";
        }

        @Override
        public @NonNull String prefix() {
            return InstanceCapacity.HOST_MEMORY.prefix();
        }

        @Override
        public @Nullable Charge held(@NonNull Row stored) {
            Integer serverId = stored.get(SandboxModel.SERVER_ID);
            if (serverId == null) {
                return null;
            }
            Integer stamped = stored.get(SandboxModel.CAPACITY_MB);
            return new Charge(InstanceCapacity.bucketOf(serverId),
                stamped != null ? stamped : Sandboxes.chargedMb(stored), stamped == null);
        }

        @Override
        public @Nullable Charge claim(@NonNull Row row, @Nullable Row stored, @NonNull Transition transition) {
            Integer serverId = row.afterWrite(SandboxModel.SERVER_ID, stored);
            if (serverId == null) {
                return null;
            }
            // A sandbox never changes its size or server once made: a later save keeps the stamp it holds.
            Integer stamped = stored == null ? null : stored.get(SandboxModel.CAPACITY_MB);
            return new Charge(InstanceCapacity.bucketOf(serverId),
                stamped != null ? stamped : Sandboxes.chargedMb(row), false);
        }

        @Override
        public void reserve(@NonNull String bucket, long amount) {
            InstanceCapacity.HOST_MEMORY.reserve(bucket, amount);
        }

        @Override
        public void stamp(@NonNull Row row, @Nullable Charge charge) {
            row.set(SandboxModel.CAPACITY_MB, charge == null ? 0 : (int) charge.amount());
        }
    };

    private SandboxCapacity() {
    }
}
