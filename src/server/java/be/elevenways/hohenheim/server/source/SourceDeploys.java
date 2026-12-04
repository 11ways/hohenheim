package be.elevenways.hohenheim.server.source;

import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.application.ApplicationDeploys;
import be.elevenways.hohenheim.server.instance.GitSourceLane;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.WorkspaceBuilds;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * THE deploy of a source's production branch that someone else's push asked for, learned from a webhook or from the
 * scheduled check: on the record kind's own verb, on a thread of its own, since a build takes minutes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SourceDeploys {

    /** Per record, the commit the newest deploy here was started for, so a webhook and the check never both start it. */
    private static final Map<Integer, String> DISPATCHED = new ConcurrentHashMap<>();

    private SourceDeploys() {
    }

    /** @return the commit the newest deploy started here named, null before one named a commit in this process */
    public static @Nullable String lastDispatched(int instanceId) {
        return DISPATCHED.get(instanceId);
    }

    /**
     * Deploys the branch in the background, on the verb of the record kind's {@link GitSourceLane}.
     *
     * AIDEV-NOTE: the one place both lanes pass, so the rule of an app in a move between servers is asked here: a
     * poll's deploy waits it out ({@link MoveWork#waitsOut}), any other trigger is refused in the move's words. A
     * deploy the move kept from running leaves no commit marked dispatched, so the next poll after the move deploys
     * it; any other end keeps the mark (a refused or failed release is known by its own rows, never retried per poll).
     *
     * @param pushedSha the commit the push named, which the forge hears about until a checkout lands its own
     * @throws IllegalArgumentException for a record whose kind carries no git source (fail closed)
     */
    public static void deployInBackground(@NonNull Row instance, @NonNull String branch, @Nullable String pushedSha,
                                          @NonNull DeployTrigger trigger) {
        int instanceId = instance.get(InstanceModel.ID);
        InstanceKindHandler kind = InstanceKinds.handlerOf(instance);
        GitSourceLane lane = kind == null ? GitSourceLane.NONE : kind.gitSourceLane();
        Runnable deploy = switch (lane) {
            case RELEASE -> () -> ApplicationDeploys.deploy(instanceId, branch, pushedSha, trigger);
            case IN_PLACE -> () -> new WorkspaceBuilds().deploy(instanceId, branch, pushedSha, trigger);
            case NONE -> throw new IllegalArgumentException(
                "Instance " + instanceId + " carries no git source to deploy");
        };
        if (pushedSha != null) {
            DISPATCHED.put(instanceId, pushedSha);
        }
        HandlerSupport.inBackgroundLogged(trigger.word() + ": deploy of instance " + instanceId, () -> {
            Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
            if (MoveWork.refusal(app) != null) {
                undispatch(instanceId, pushedSha);
                if (MoveWork.waitsOut(app, trigger)) {
                    return;
                }
                MoveWork.require(app);
            }
            deploy.run();
        });
    }

    /** Forgets that {@code pushedSha} was dispatched, unless a later dispatch named another commit since. */
    private static void undispatch(int instanceId, @Nullable String pushedSha) {
        if (pushedSha != null) {
            DISPATCHED.remove(instanceId, pushedSha);
        }
    }
}
