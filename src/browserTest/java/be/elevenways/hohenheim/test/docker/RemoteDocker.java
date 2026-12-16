package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkPosture;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.protoblast.common.util.Cleanups;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Docker daemon of the enrolled live remote host (Daystrom) as a live class drives it: under a server row of the
 * class's own name, enrolled and pinned in the served app's database, through the shared-bridge runtime of that row.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RemoteDocker {

    private RemoteDocker() {
    }

    /** A live body: it runs against the served app's database, the class's server row enrolled and pinned. */
    @FunctionalInterface
    public interface Body {
        void run() throws IOException;
    }

    /** Runs {@code body} with {@code server} enrolled as the remote host, its key pinned and confirmed. */
    public static void live(@NonNull ServedApp app, @NonNull LiveRemoteHost remote, @NonNull String server,
                            @NonNull Body body) {
        Db.run(app.database(), () -> {
            try {
                Row host = remote.enrol(server);
                assertThat(HostKeys.scanAndPin(host).fingerprint()).as("setup: the operator's key")
                    .isEqualTo(remote.fingerprint());
                HostKeys.confirm(Models.get(HostModel.class).findByName(server));
                body.run();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        });
    }

    /** @return the runtime of a shared-bridge Docker app of {@code server} on that daemon, which asks no nft */
    public static @NonNull DockerInstanceRuntime runtime(@NonNull DockerClient docker, @NonNull String server) {
        return new DockerInstanceRuntime(docker, new WorkloadNetworkPolicy((args, stdin) -> {
            throw new AssertionError("a shared-bridge workload asks no nft");
        }, () -> true), NetworkPosture.SHARED_BRIDGE, Egress.OPEN, null, server);
    }

    /**
     * Removes each app's container and its image's kept volumes, every removal tried whatever another threw.
     *
     * AIDEV-NOTE: a removal stopping at the first that threw is how a class leaves volumes on a shared host; the
     * {@code mb2-} PostgreSQL volumes left on 2026-12-16 came from a version that removed no volume at all.
     *
     * @throws UncheckedIOException the first removal that failed, the later ones suppressed on it
     */
    public static void removeApps(@NonNull DockerInstanceRuntime runtime, @NonNull InstanceSpec... apps) {
        Cleanups removals = new Cleanups();
        for (InstanceSpec app : apps) {
            removals.add(removal(() -> runtime.removeImageVolumes(app)));
            removals.add(removal(() -> runtime.destroy(app.handle())));
        }
        removals.runReversed();
    }

    /**
     * The images among {@code refs} the daemon lacks now, as the removal of each once the class is done: what its run
     * pulls goes with it, an image that was there before it stays.
     *
     * AIDEV-NOTE: {@code postgres:18-alpine} (449 MB) stayed on Daystrom after every run of DockerAppRuntimeLiveTest
     * until 2026-12-17. A removal is never forced: an image a container still uses is refused, and that refusal fails
     * the class rather than taking the image from under it.
     *
     * @return the removals, every one tried whatever another threw
     * @throws UncheckedIOException when the daemon could not say whether an image is there
     */
    public static @NonNull Runnable imagesPulledBy(@NonNull DockerClient docker, @NonNull String... refs) {
        List<String> absent = new ArrayList<>();
        for (String ref : refs) {
            try {
                docker.inspectImage(ref);
            } catch (DockerClient.ApiException missing) {
                if (!missing.isNotFound()) {
                    throw new UncheckedIOException(missing);
                }
                absent.add(ref);
            } catch (IOException unread) {
                throw new UncheckedIOException(unread);
            }
        }
        return () -> {
            Cleanups removals = new Cleanups();
            for (String ref : absent) {
                removals.add(removal(() -> docker.removeImage(ref, false)));
            }
            removals.runReversed();
        };
    }

    /** @return {@code removal} as a cleanup, its IOException unchecked */
    public static @NonNull Runnable removal(@NonNull Body removal) {
        return () -> {
            try {
                removal.run();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        };
    }
}
