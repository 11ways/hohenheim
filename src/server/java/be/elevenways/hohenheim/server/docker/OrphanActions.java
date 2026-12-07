package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ReconcileFindingModel;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.Map;

/**
 * THE explicit authority over what a dead record (or a stale controller) left on a
 * daemon -- the operator action the reconciler deliberately refuses to take as a
 * classification side effect. Every removal RE-VERIFIES live truth at the daemon
 * first: the stored finding is a report, and acting on a stale report would be the
 * reports-success defect with a delete button.
 *
 * Every removal is recorded as an event on the HOST record (the ReapIncusControllers
 * precedent): the daemon-side delete is what an operator must be able to answer for, and
 * the authority that performs it is the only place that can guarantee the record exists.
 *
 * AIDEV-NOTE: the recording used to live in ReconcileFindingResource as a wrapper renaming
 * the deletion of the reconcile_finding CACHE row, which recorded NOTHING about the
 * container or network. It now holds for every caller instead of only the one that
 * remembered the wrapper.
 *
 * AIDEV-NOTE: volumes are REFUSED here permanently (the one unrecoverable resource,
 * the DockerReclaim rule), and a container goes keeping every volume it mounts, its anonymous ones noted on its
 * server's own list (KeptOldVolumes); label ADOPTION is still not implemented because Docker
 * cannot relabel a container or volume in place -- adoption means recreate-under-
 * labels, which only the owning tier can do correctly.
 */
public final class OrphanActions {

    private OrphanActions() {
    }

    /**
     * Stop-and-remove one ORPHANED container or network, re-verified against the
     * daemon at call time.
     *
     * @throws Violations when the finding is not an orphan, is a volume, names a host
     *         with no record, or live re-classification no longer agrees it is
     *         ours-with-no-record
     */
    public static void removeOrphan(@NonNull Row finding) {
        String serverName = finding.get(ReconcileFindingModel.SERVER_NAME);
        String kind = finding.get(ReconcileFindingModel.KIND);
        String name = finding.get(ReconcileFindingModel.RESOURCE_NAME);
        if (!ReconcileFindingModel.BUCKET_ORPHANED.equals(finding.get(ReconcileFindingModel.BUCKET))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_not_orphaned").withArg("name", name));
        }
        if (DockerReconciler.KIND_VOLUME.equals(kind)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_volume_refused").withArg("name", name));
        }
        // Resolved BEFORE the daemon is touched: an unattributable removal must be
        // refused while it is still a refusal, not discovered after the container is gone.
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_server_unknown")
                .withArg("name", String.valueOf(serverName)));
        }

        DockerClient docker = new HostService().clientFor(serverName);
        DockerReconciler.Finding live = reclassify(docker, kind, name);
        if (live == null) {
            // Already gone at the daemon: the finding is stale; drop it.
            deleteFinding(finding);
            return;
        }
        if (live.bucket() != DockerReconciler.Bucket.ORPHANED) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_reclassified").withArg("name", name));
        }

        try {
            if (DockerReconciler.KIND_CONTAINER.equals(kind)) {
                // Its volumes stay, its anonymous ones noted on the server's own list: a container whose record is
                // gone may still hold what an app wrote where its image declared a volume.
                DockerInstanceRuntime.removeKeepingVolumes(docker, name, serverName);
            } else if (DockerReconciler.KIND_NETWORK.equals(kind)) {
                docker.removeNetwork(name);
            } else {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_kind_unknown").withArg("name", name));
            }
        } catch (DockerClient.ApiException e) {
            if (!e.isNotFound()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_remove_failed")
                    .withArg("name", name + ": " + e.getMessage()));
            }
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_remove_failed")
                .withArg("name", name + ": " + e.getMessage()));
        }
        deleteFinding(finding);
        History.event(Models.get(HostModel.class), server.get(HostModel.ID),
            Change.fact(HohenheimActivityAction.REMOVED_ORPHAN, Map.of(HohenheimActivityAction.KIND_KEY, kind,
                HohenheimActivityAction.NAME_KEY, name)));
        Blast.log("DOCKER RECONCILE: operator removed orphaned", kind, name,
            "on", serverName);
    }

    /** Live re-classification of one resource, or null when the daemon no longer has it. */
    private static DockerReconciler.@Nullable Finding reclassify(DockerClient docker,
                                                                 String kind, String name) {
        try {
            Map<String, Object> inspected;
            Object labels;
            if (DockerReconciler.KIND_CONTAINER.equals(kind)) {
                inspected = docker.inspectContainer(name);
                labels = inspected.get("Config") instanceof Map<?, ?> config
                    ? config.get("Labels") : null;
            } else if (DockerReconciler.KIND_NETWORK.equals(kind)) {
                inspected = docker.inspectNetwork(name);
                labels = inspected.get("Labels");
            } else {
                return null;
            }
            return DockerReconciler.classify(kind, name,
                labels instanceof Map<?, ?> map ? map : null,
                new DockerReconciler.ModelRecords());
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return null;
            }
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_remove_failed")
                .withArg("name", name + ": " + e.getMessage()));
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("orphan_remove_failed")
                .withArg("name", name + ": " + e.getMessage()));
        }
    }

    private static void deleteFinding(Row finding) {
        Models.get(ReconcileFindingModel.class)
            .delete(finding.get(ReconcileFindingModel.ID));
    }
}
