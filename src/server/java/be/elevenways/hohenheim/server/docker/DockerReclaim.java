package be.elevenways.hohenheim.server.docker;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Reclaims disk on one Docker daemon by removing images nothing can reach any more:
 * every pull that supersedes a tag or a digest leaves the previous image behind
 * forever, which is how a long-lived host fills up.
 *
 * Reclaim is ATTRIBUTION-based, because Hohenheim shares its daemon. The input is
 * the set of image references the managed stacks DECLARE. An image is removed only
 * when every reference it carries -- tags and repo digests both -- names one of
 * those repositories, while the image itself is not what any declared reference
 * resolves to. That is precisely the previous pin of a re-pinned image. One
 * reference into a repository we do not manage makes the image someone else's, and
 * it stays.
 *
 * An image with NO reference left (a locally built layer, or on some daemon
 * versions a re-pulled tag's predecessor) cannot be attributed to anyone, so it
 * is only reclaimed when the operator opts in: it may just as well be an external
 * build's. That opt-in is what {@code docker image prune} does unconditionally.
 *
 * All reference comparison happens on the HUB-NORMALIZED form
 * ({@link DockerClient#normalizeRepo}): the daemon reports "nginx" where a stack
 * may declare "docker.io/library/nginx", and comparing raw strings would make
 * every hub-prefixed declaration invisible to attribution.
 *
 * Three guards on top: an image referenced by ANY container (running or stopped)
 * is never removed, nothing is removed while a deploy is in flight on this daemon
 * (checked immediately before every removal -- a deploy claims its status before
 * it pulls, so the pull window is covered), and a failure to remove one image
 * never aborts the sweep -- a layer held by something the daemon knows about and
 * we do not is a skip, not an incident. The age guard is defense in depth for
 * locally BUILT images only: a pulled image's Created stamp is its upstream
 * build time, which says nothing about when it arrived here.
 *
 * Volumes are deliberately NOT reclaimed here. An unreferenced volume is the one
 * Docker resource whose removal destroys data that cannot be re-fetched, so it
 * stays an explicit per-stack operator action (StackRuntime.purgeVolumes).
 */
public final class DockerReclaim {

    /** What one sweep removed. */
    public record Outcome(int removed, long bytes, int skipped) {

        public static final Outcome EMPTY = new Outcome(0, 0, 0);

        public @NonNull Outcome plus(@NonNull Outcome other) {
            return new Outcome(this.removed + other.removed,
                this.bytes + other.bytes,
                this.skipped + other.skipped);
        }

        /** @return the reclaimed size in whole mebibytes, for operator-facing copy */
        public long megabytes() {
            return this.bytes / ByteUnit.MEGABYTE.factor();
        }
    }

    private final DockerClient docker;
    private final Duration minimumAge;
    private final boolean includeUnattributed;
    private final @Nullable BooleanSupplier deployInFlight;

    /**
     * @param minimumAge images whose Created stamp is more recent than this are
     *        never removed -- only meaningful for locally built images, since a
     *        pulled image's stamp is its upstream build time
     * @param includeUnattributed also remove images carrying no reference at all,
     *        which cannot be proven to be ours
     * @param deployInFlight consulted immediately before every removal; while it
     *        reports true the sweep stops removing (a deploy may be mid-pull)
     */
    public DockerReclaim(@NonNull DockerClient docker, @NonNull Duration minimumAge,
                         boolean includeUnattributed,
                         @Nullable BooleanSupplier deployInFlight) {
        this.docker = docker;
        this.minimumAge = minimumAge;
        this.includeUnattributed = includeUnattributed;
        this.deployInFlight = deployInFlight;
    }

    /**
     * Remove reclaimable images.
     *
     * @param declaredReferences every image reference managed stacks declare on this
     *        daemon ({@code repo:tag} or {@code repo@sha256:...}); their repositories
     *        are what reclaim may touch, and the images they resolve to are kept
     * @param now the clock reading the age guard compares against
     * @throws IOException when the daemon cannot be listed at all -- a sweep that
     *         cannot see the truth removes nothing rather than guessing
     */
    public @NonNull Outcome reclaimImages(@NonNull Set<String> declaredReferences,
                                          @NonNull Instant now) throws IOException {
        List<Map<String, Object>> images = imageSummaries();
        return this.sweep(images, repositoriesOf(declaredReferences), declaredImageIds(images, declaredReferences),
            this.includeUnattributed, true, now);
    }

    /**
     * Remove the images of the repositories under one prefix that nothing keeps: the same rules as
     * {@link #reclaimImages}, its managed repositories every one under {@code prefix} the daemon holds, never an
     * image carrying no reference, and no age guard.
     *
     * AIDEV-NOTE: no age guard, because these images are BUILT with kaniko's {@code --reproducible}, which stamps
     * them made at the epoch, and the guard reads that as made just now (never removed); an image being built now is
     * its recipe's current one, which {@code declaredReferences} keeps.
     *
     * @param prefix             the repositories this sweep owns ({@code hohenheim-runtime/})
     * @param declaredReferences the references whose images are kept
     * @param keptIds            the image ids kept whatever references they carry
     * @throws IOException when the daemon cannot be listed at all
     */
    public @NonNull Outcome reclaimRepositories(@NonNull String prefix, @NonNull Set<String> declaredReferences,
                                                @NonNull Set<String> keptIds, @NonNull Instant now)
            throws IOException {
        List<Map<String, Object>> images = imageSummaries();
        Set<String> managed = new LinkedHashSet<>();
        for (Map<String, Object> image : images) {
            for (String reference : references(image)) {
                if (reference.startsWith(prefix)) {
                    managed.add(DockerClient.normalizeRepo(repositoryOf(reference)));
                }
            }
        }
        Set<String> current = new HashSet<>(declaredImageIds(images, declaredReferences));
        current.addAll(keptIds);
        return this.sweep(images, managed, current, false, false, now);
    }

    /** Removes every image the rules let go, the in-use, age (when {@code guardAge}) and in-flight guards first. */
    private @NonNull Outcome sweep(@NonNull List<Map<String, Object>> images, @NonNull Set<String> managedRepositories,
                                   @NonNull Set<String> current, boolean includeUnattributed, boolean guardAge,
                                   @NonNull Instant now) throws IOException {
        Set<String> inUse = imageIdsInUse();

        int removed = 0;
        int skipped = 0;
        long bytes = 0;

        for (Map<String, Object> image : images) {
            String id = Texts.trimmedOrNull(image.get("Id"));
            if (id == null || inUse.contains(id)) {
                continue;
            }
            if (!isReclaimable(image, id, managedRepositories, current, includeUnattributed)) {
                continue;
            }
            if (guardAge && isTooYoung(image, now)) {
                Blast.log("DOCKER RECLAIM: keeping", shortId(id), "- younger than the age guard");
                skipped++;
                continue;
            }
            if (this.deployInFlight != null && this.deployInFlight.getAsBoolean()) {
                Blast.log("DOCKER RECLAIM: deploy in flight, stopping the sweep early");
                skipped++;
                break;
            }

            // Size sums shared layers too, so the reported total is an upper bound.
            long size = longOf(image.get("Size"));
            try {
                removeByEveryReference(image, id);
                removed++;
                bytes += size;
                Blast.log("DOCKER RECLAIM: removed image", shortId(id), "(" + size / ByteUnit.MEGABYTE.factor() + " MiB)");
            } catch (IOException e) {
                // A layer still shared with something the daemon knows about, or a
                // race with a pull: skip it and keep sweeping.
                Blast.log("DOCKER RECLAIM: could not remove image", shortId(id), "-", e.getMessage());
                skipped++;
            }
        }

        return new Outcome(removed, bytes, skipped);
    }

    /**
     * Deleting a multi-referenced image by id 409s without force; untagging every
     * reference removes the image with the last one. Unattributed images have no
     * reference to untag and go by id.
     */
    private void removeByEveryReference(@NonNull Map<String, Object> image,
                                        @NonNull String id) throws IOException {
        List<String> references = references(image);
        if (references.isEmpty()) {
            docker.removeImage(id, false);
            return;
        }
        for (String reference : references) {
            try {
                docker.removeImage(reference, false);
            } catch (IOException e) {
                // Untagging the last tag deletes the image, so a later reference
                // 404s: that IS the wanted end state, not a failure.
                String message = e.getMessage();
                if (message != null && message.contains("No such image")) {
                    continue;
                }
                throw e;
            }
        }
    }

    /**
     * The decision, pure so the whole matrix is unit-testable: reclaim an image
     * whose every reference names a managed repository while no DECLARED reference
     * resolves to it, or an unreferenced image when the caller opted into those.
     *
     * @param references every tag and repo digest the image carries
     * @param isDeclared whether a declared reference resolves to this image
     * @param managedRepositories hub-normalized, as {@link #repositoriesOf} builds them
     */
    public static boolean isReclaimable(@NonNull List<String> references,
                                        boolean isDeclared,
                                        @NonNull Set<String> managedRepositories,
                                        boolean includeUnattributed) {
        if (references.isEmpty()) {
            return includeUnattributed;
        }
        if (isDeclared) {
            return false;
        }
        // Every reference must sit inside a repository we manage: one pointing into
        // someone else's repository makes this image theirs as well as ours. The
        // managed set holds normalized repositories, so normalize before comparing.
        for (String reference : references) {
            if (!managedRepositories.contains(DockerClient.normalizeRepo(repositoryOf(reference)))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isReclaimable(@NonNull Map<String, Object> image,
                                         @NonNull String id,
                                         @NonNull Set<String> managedRepositories,
                                         @NonNull Set<String> current,
                                         boolean includeUnattributed) {
        return isReclaimable(references(image), current.contains(id),
            managedRepositories, includeUnattributed);
    }

    /**
     * The image ids the DECLARED references resolve to locally -- the images the
     * stacks are actually running or about to run, whatever else sits in their
     * repositories.
     */
    private static @NonNull Set<String> declaredImageIds(@NonNull List<Map<String, Object>> images,
                                                         @NonNull Set<String> declaredReferences) {
        Set<String> canonicalDeclared = new HashSet<>();
        for (String reference : declaredReferences) {
            canonicalDeclared.add(canonicalReference(reference));
        }

        Set<String> declared = new HashSet<>();
        for (Map<String, Object> image : images) {
            String id = Texts.trimmedOrNull(image.get("Id"));
            if (id == null) {
                continue;
            }
            for (String reference : references(image)) {
                if (canonicalDeclared.contains(canonicalReference(reference))) {
                    declared.add(id);
                    break;
                }
            }
        }
        return declared;
    }

    /** The hub-normalized repositories the declared references live in. */
    public static @NonNull Set<String> repositoriesOf(@NonNull Set<String> references) {
        Set<String> repositories = new LinkedHashSet<>();
        for (String reference : references) {
            repositories.add(DockerClient.normalizeRepo(repositoryOf(reference)));
        }
        return repositories;
    }

    /**
     * One comparable spelling per reference: hub-normalized repository plus the tag
     * (implied {@code latest} made explicit) or the digest. A compose-style pin
     * ({@code repo:tag@sha256:...}) canonicalizes to its digest form, because that
     * is how the daemon stores it in RepoDigests.
     */
    public static @NonNull String canonicalReference(@NonNull String reference) {
        int at = reference.indexOf('@');
        if (at >= 0) {
            return DockerClient.normalizeRepo(repositoryOf(reference))
                + "@" + reference.substring(at + 1);
        }
        String repository = repositoryOf(reference);
        String tag = reference.length() > repository.length()
            ? reference.substring(repository.length() + 1)
            : "latest";
        return DockerClient.normalizeRepo(repository) + ":" + tag;
    }

    /** Every image id a container references, running or stopped. */
    private @NonNull Set<String> imageIdsInUse() throws IOException {
        Set<String> inUse = new LinkedHashSet<>();
        for (Object entry : this.docker.listContainers(true)) {
            if (!(entry instanceof Map<?, ?> summary)) {
                continue;
            }
            String imageId = Texts.trimmedOrNull(summary.get("ImageID"));
            if (imageId != null) {
                inUse.add(imageId);
            }
        }
        return inUse;
    }

    @SuppressWarnings("unchecked")
    private @NonNull List<Map<String, Object>> imageSummaries() throws IOException {
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (Object entry : this.docker.listImages()) {
            if (entry instanceof Map<?, ?> image) {
                summaries.add((Map<String, Object>) image);
            }
        }
        return summaries;
    }

    private boolean isTooYoung(@NonNull Map<String, Object> image, @NonNull Instant now) {
        long created = longOf(image.get("Created"));
        if (created <= 0) {
            // No creation stamp: treat as young, because the guard exists to protect
            // an image a concurrent deploy just pulled.
            return true;
        }
        return Instant.ofEpochSecond(created).isAfter(now.minus(this.minimumAge));
    }

    /**
     * The repository half of a {@code repo:tag} reference, stripping a tag but not a
     * registry port ({@code registry:5000/app} has no tag).
     */
    public static @NonNull String repositoryOf(@NonNull String reference) {
        int digest = reference.indexOf('@');
        String withoutDigest = digest >= 0 ? reference.substring(0, digest) : reference;
        int colon = withoutDigest.lastIndexOf(':');
        if (colon < 0 || withoutDigest.indexOf('/', colon) >= 0) {
            return withoutDigest;
        }
        return withoutDigest.substring(0, colon);
    }

    /** Every tag and repo digest the image carries, placeholders dropped. */
    private static @NonNull List<String> references(@NonNull Map<String, Object> image) {
        List<String> references = new ArrayList<>();
        collectReferences(image.get("RepoTags"), references);
        collectReferences(image.get("RepoDigests"), references);
        return references;
    }

    private static void collectReferences(@Nullable Object raw, @NonNull List<String> into) {
        if (!(raw instanceof List<?> entries)) {
            return;
        }
        for (Object entry : entries) {
            String reference = Texts.trimmedOrNull(entry);
            // The daemon reports an untagged image's list as ["<none>:<none>"] on
            // some versions and as null/[] on others.
            if (reference != null && !reference.startsWith("<none>")) {
                into.add(reference);
            }
        }
    }

    private static long longOf(@Nullable Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static @NonNull String shortId(@NonNull String id) {
        String bare = ImageIds.bare(id);
        return bare.length() > 12 ? bare.substring(0, 12) : bare;
    }
}
