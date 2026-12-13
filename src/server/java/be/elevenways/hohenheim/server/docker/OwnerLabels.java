package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.Map;

/**
 * THE producer and parser of the record-ownership labels every Docker resource
 * hohenheim creates must carry: scope ({@code owner.model}) plus discriminator
 * ({@code owner.id}), two labels, never one parsed string.
 *
 * AIDEV-NOTE: The values deliberately mirror how RecordGrants keys records
 * (Identifier.toString() for the model, String.valueOf for the id), because
 * ownership in this product is grant-derived: a labelled resource resolves to an
 * owner through the ONE existing authority (the record's manage-grant subject
 * set), never through a second owner column. Do not add a second spelling of the
 * OWNER; the third label below is not one -- it names the CONTROLLER, which is the
 * scope the (model, id) pair is only unique inside.
 *
 * AIDEV-NOTE: the controller label is what makes the refusal below possible at all.
 * Record ids are allocated per DATABASE, so two controllers on one daemon labelled
 * their respective record #1 identically: not merely same-named, attributably the
 * SAME RECORD, and removeIfOwnedBy could not refuse because the labels genuinely
 * matched (observed: one test fork force-removed another's RUNNING container and tore
 * down its network). ControllerScope namespaces the NAMES so the collision stops
 * happening; this label is the guard that still answers correctly if it ever does.
 */
public final class OwnerLabels {

    /** Label carrying the owning record's model identifier, e.g. {@code hohenheim:site}. */
    public static final String MODEL = "be.elevenways.hohenheim.owner.model";

    /** Label carrying the owning record's primary key, stringified. */
    public static final String ID = "be.elevenways.hohenheim.owner.id";

    /** Label carrying the id-allocating controller's identity token. */
    public static final String CONTROLLER = "be.elevenways.hohenheim.owner.controller";

    /**
     * Label carrying the workload name a transient object is made FOR, beside the owner labels: an Incus image an
     * import uploads names the instance it becomes, so a destroy that finds no instance still finds the image.
     */
    public static final String MADE_FOR = "be.elevenways.hohenheim.owner.made_for";

    /**
     * A parsed owner claim: which record of which model, of which controller, created
     * the resource.
     *
     * @param controller null on a pre-namespace resource, which is therefore attributable
     *                   to no controller and is never a replace target
     */
    public record Owner(@NonNull Identifier model, @NonNull String id,
                        @Nullable String controller) {}

    private OwnerLabels() {}

    /** The three owner labels for one record. */
    public static @NonNull Map<String, String> of(@NonNull Identifier model, @NonNull Object recordId) {
        return Map.of(MODEL, model.toString(), ID, String.valueOf(recordId),
            CONTROLLER, ControllerIdentity.token());
    }

    /**
     * The instance id an owner claim names, or null when it names anything else.
     *
     * AIDEV-NOTE: lives here rather than in either driver because BOTH transports gate a
     * bind on it (ContainerHardening for Docker, IncusInstanceRuntime for Incus disk
     * devices), and two spellings of "is this owner an instance, and which one" is exactly
     * the drift that would let one driver permit what the other refuses.
     */
    public static @Nullable Integer instanceIdOf(@Nullable Owner owner) {
        if (owner == null || !owner.model().equals(InstanceModel.MODEL_ID)) {
            return null;
        }
        try {
            return Integer.valueOf(owner.id());
        } catch (NumberFormatException notARecordId) {
            return null;
        }
    }

    /** @return whether an owner claim was made by THIS controller */
    public static boolean isOurs(@Nullable Owner owner) {
        return owner != null && ControllerIdentity.token().equals(owner.controller());
    }

    /**
     * THE ownership test every guard asks: the claim was made by THIS controller for
     * exactly this record.
     *
     * AIDEV-NOTE: the controller token is part of the answer, never optional. A model+id
     * match alone attributes another controller's record #1 to ours (the collision the
     * CONTROLLER label exists for), and before this method there were eight spellings of
     * the test, half of which left the token out.
     *
     * @param recordId the record that must own the resource; null (a record-less caller)
     *                 matches nothing
     */
    public static boolean matches(@Nullable Owner held, @NonNull Identifier model,
                                  @Nullable Object recordId) {
        return isOurs(held) && recordId != null && held.model().equals(model)
            && held.id().equals(String.valueOf(recordId));
    }

    /** {@link #matches(Owner, Identifier, Object)} for the record {@code expected} names; null matches nothing. */
    public static boolean matches(@Nullable Owner held, @Nullable Owner expected) {
        return expected != null && matches(held, expected.model(), expected.id());
    }

    /**
     * Whether the daemon's labels name ANOTHER owner than {@code expected}: the one reading that makes a same-named
     * workload foreign to a status observation.
     *
     * AIDEV-NOTE: a workload with no owner labels (made before labels existed) names nobody and is read as ours, as
     * every status read did before the 2026-12-12 audit; so is a pre-namespace one whose model and id are the record's
     * and that carries no controller label. Only a guard that destroys or writes asks {@link #matches} instead.
     */
    public static boolean namesAnother(@Nullable Owner held, @Nullable Owner expected) {
        if (held == null || expected == null || matches(held, expected)) {
            return false;
        }
        return !(held.controller() == null && held.model().equals(expected.model())
            && held.id().equals(expected.id()));
    }

    /**
     * Refuses to write into a workload the daemon does not attribute to the record {@code expectedLabels} name: a
     * same-named foreign workload is a name collision, never a write target.
     *
     * @param held what the daemon's own labels of the workload say owns it
     * @param what what would be done, for the refusal ({@code "write a file into"})
     * @throws IOException naming who holds it
     */
    public static void requireOwned(@Nullable Owner held, @NonNull Map<String, String> expectedLabels,
                                    @NonNull String handle, @NonNull String what) throws IOException {
        if (!matches(held, parse(expectedLabels))) {
            throw new IOException("REFUSED to " + what + " '" + handle + "': it is not attributably ours ("
                + heldBy(held) + ")");
        }
    }

    /** @return who a same-named object the daemon attributes to someone else is held by, for a refusal */
    public static @NonNull String heldBy(@Nullable Owner held) {
        return held != null ? "owned by " + held.model() + " #" + held.id() + " of controller " + held.controller()
            : "no hohenheim owner labels";
    }

    /**
     * Remove a same-named container ONLY when the daemon attributes it to this record
     * via its owner labels; an absent container is a verified no-op.
     *
     * AIDEV-NOTE: this is the fix for the legacy replace paths' worst habit -- a bare
     * force-remove of whatever holds the name, which let any tier destroy any other
     * tier's (or a stranger's) container on a name collision. The refusal is loud and
     * names the actual owner; the reconciler's FOREIGN_COLLIDING findings surface the
     * same hazard from the other side. StackDeployer has its own equivalent refusal
     * (stack-name label + declared adoption); this covers the record-owned tiers.
     *
     * @param recordId             the record that must own the container; null (record-less callers: tests,
     *                             previews) can attribute nothing and refuses ANY existing container
     * @param withAnonymousVolumes whether the anonymous volumes the daemon made for it go with it: true only for a
     *                             scratch container that never holds an app's data (a build); an app's, an engine's or
     *                             a stack service's container goes through DockerInstanceRuntime's removals instead,
     *                             which keep them
     * @return true when a container was removed, false when none existed
     * @throws IOException when the container exists but is not attributably ours, or the
     *                     daemon cannot be asked
     */
    public static boolean removeIfOwnedBy(@NonNull DockerClient docker, @NonNull String containerName,
                                          @NonNull Identifier model, @Nullable Object recordId,
                                          boolean withAnonymousVolumes)
            throws IOException {
        if (inspectOwned(docker, containerName, model, recordId) == null) {
            return false;
        }
        if (withAnonymousVolumes) {
            docker.removeContainer(containerName, true);
        } else {
            docker.removeContainerKeepingVolumes(containerName, true);
        }
        return true;
    }
    /**
     * {@link #removeIfOwnedBy(DockerClient, String, Identifier, Object, boolean)} of a helper container
     * ({@link DockerClient#removeHelperContainer}): every volume it was given stays, those the daemon made for it go.
     */
    public static boolean removeHelperIfOwnedBy(@NonNull DockerClient docker, @NonNull String containerName,
                                                @NonNull Identifier model, @Nullable Object recordId)
            throws IOException {
        return inspectOwned(docker, containerName, model, recordId) != null
            && docker.removeHelperContainer(containerName);
    }

    /**
     * @return the container as the daemon inspects it, null when no container holds the name
     * @throws NotOurs when one does that is not attributably the record's
     */
    public static @Nullable Map<String, Object> inspectOwned(@NonNull DockerClient docker,
                                                             @NonNull String containerName,
                                                             @NonNull Identifier model, @Nullable Object recordId)
            throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = docker.inspectContainer(containerName);
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return null;   // observed absent
            }
            throw e;
        }
        Object config = inspect.get("Config");
        Owner owner = parse(config instanceof Map<?, ?> c && c.get("Labels") instanceof Map<?, ?> l
            ? l : null);
        if (!matches(owner, model, recordId)) {
            throw new NotOurs("REFUSED to remove container '" + containerName + "': it is not"
                + " attributably ours (" + (owner != null
                    ? "owned by " + owner.model() + " #" + owner.id() + " of controller "
                        + (owner.controller() != null
                            ? "'" + owner.controller() + "', not this controller '"
                                + ControllerIdentity.token() + "'"
                            : "(none: a pre-namespace resource)")
                    : "no hohenheim owner labels")
                + (recordId == null ? "; this caller has no record identity to match" : "")
                + "). A same-named foreign container is a name collision, not a replace target;"
                + " remove it explicitly if it is debris.");
        }
        return inspect;
    }

    /**
     * A same-named container the daemon does not attribute to the record that needs its name: left as it is.
     *
     * @author Jelle De Loecker
     * @since  0.10.0
     */
    public static final class NotOurs extends IOException {

        private NotOurs(@NonNull String message) {
            super(message);
        }
    }

    /**
     * @return the owner claim carried by a Docker Labels map, or null when either of the
     *         two REQUIRED labels is absent, blank, or the model is not an explicit
     *         {@code ns:path} (Identifier.tryParse would silently invent a default
     *         namespace). A missing controller label parses to a null controller rather
     *         than to null, so a pre-namespace resource stays visible as ours-shaped and
     *         is reported instead of vanishing into the unrelated bucket.
     */
    public static @Nullable Owner parse(@Nullable Map<?, ?> labels) {
        if (labels == null) {
            return null;
        }
        Object model = labels.get(MODEL);
        Object id = labels.get(ID);
        if (!(model instanceof String modelText) || !(id instanceof String idText)
            || modelText.indexOf(Identifier.NAMESPACE_SEPARATOR) <= 0 || idText.isBlank()) {
            return null;
        }
        Identifier parsed = Identifier.tryParse(modelText);
        if (parsed == null) {
            return null;
        }
        String controller = labels.get(CONTROLLER) instanceof String text && !text.isBlank()
            ? text : null;
        return new Owner(parsed, idText, controller);
    }
}
