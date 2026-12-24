package be.elevenways.hohenheim.server.docker;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.runtime.ConsoleStream;
import be.elevenways.hohenheim.server.runtime.ExecFrames;
import be.elevenways.hohenheim.server.runtime.FramedExec;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.util.PermissionBits;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.server.util.Watchdog;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Minimal Docker Engine API client speaking HTTP/1.1 over a pluggable {@link DockerTransport}
 * -- a local unix socket by default, or a remote daemon over SSH, whose argv comes from
 * {@code HostKeys.sshArgv} so the pin is always enforced. The
 * foundation for the container, app and database layer.
 *
 * Each call opens a fresh connection with {@code Connection: close} (no keep-alive) and reads to
 * EOF, then decodes a chunked body if present. A per-request watchdog (in the transport) aborts
 * the connection if the daemon stalls, so an unresponsive daemon can't pin the calling thread
 * forever. Unversioned API paths are used, so the daemon serves them at its current API version.
 *
 * Request bodies are encoded as plain JSON ({@link #toJson}) rather than via DRY,
 * whose {@code stringify} emits DRY's extended (non-JSON) syntax the daemon rejects.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public class DockerClient {

    /** Default Docker daemon socket on Linux. */
    public static final String DEFAULT_SOCKET = "/var/run/docker.sock";

    /**
     * A non-2xx answer from a REACHED daemon, carrying the HTTP status so callers can
     * tell "the resource is absent" (404, an OBSERVED fact) from "the daemon could not
     * be asked" (a plain IOException) -- the distinction every verified-teardown path
     * in C6 hinges on.
     */
    public static class ApiException extends IOException {

        private final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return this.status;
        }

        /** The daemon answered and the resource does not exist. */
        public boolean isNotFound() {
            return this.status == 404;
        }
    }

    /**
     * The daemon answered that it cannot give this image: no such repository or tag, no access to it, a pull whose
     * progress stream failed, or a content-addressed image it does not hold. Its message is diagnostics.
     */
    public static final class ImageUnavailableException extends IOException {

        private final @NonNull String reference;

        ImageUnavailableException(@NonNull String reference, @NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
            this.reference = reference;
        }

        /** @return the image reference the daemon could not give */
        public @NonNull String reference() {
            return this.reference;
        }
    }

    /**
     * The container a wait was for stopped running before it was ready: it exited, or the daemon is restarting it after
     * it did. Its exit code and its last log lines are why; its message is diagnostics.
     */
    public static final class ContainerExitedException extends IOException {

        private final int exitCode;
        private final @NonNull String lastLines;
        private final boolean killedForMemory;

        ContainerExitedException(@NonNull String container, int exitCode, @NonNull String lastLines,
                                 boolean killedForMemory) {
            super("Container '" + container + "' exited with code " + exitCode
                + (killedForMemory ? ", killed for lack of memory" : "")
                + (lastLines.isEmpty() ? "" : ": " + lastLines));
            this.exitCode = exitCode;
            this.lastLines = lastLines;
            this.killedForMemory = killedForMemory;
        }

        /** @return the exit code the daemon recorded, -1 when it names none */
        public int exitCode() {
            return this.exitCode;
        }

        /** @return the container's last log lines, trimmed; empty when it printed none */
        public @NonNull String lastLines() {
            return this.lastLines;
        }

        /**
         * @return whether the daemon says the kernel killed it for lack of memory ({@code State.OOMKilled}): its exit
         *     code then is whatever its entrypoint made of the kill (rehearsal R17B N4 read "exit code 1")
         */
        public boolean killedForMemory() {
            return this.killedForMemory;
        }
    }

    /**
     * Asks whether a started container stopped running, for a wait that must not sit out its deadline on one that is
     * gone. A container still created (never started) or running is no exit.
     *
     * @param tail how many of its last log lines the exit carries
     * @return the exit, its code and last lines read from the daemon; null while the container runs
     * @throws IOException when the daemon cannot be asked
     */
    public @Nullable ContainerExitedException exitOf(String id, int tail) throws IOException {
        if (!(inspectContainer(id).get("State") instanceof Map<?, ?> state)) {
            return null;
        }
        boolean restarting = Boolean.TRUE.equals(state.get("Restarting"));
        Object status = state.get("Status");
        if (!restarting && !"exited".equals(status) && !"dead".equals(status)) {
            return null;
        }
        return new ContainerExitedException(id, RawValues.intOr(state.get("ExitCode"), -1),
            containerLogs(id, true, true, tail).strip(), Boolean.TRUE.equals(state.get("OOMKilled")));
    }

    /** Default per-request deadline (connect + full read); generous enough for a
     *  container stop grace period, short enough to catch a truly-hung daemon. */
    public static final long DEFAULT_TIMEOUT_MS = 60_000;

    /** Deadline for long streaming operations (image pull / build) that legitimately
     *  run for minutes; still bounded so a wedged stream eventually fails. */
    public static final long LONG_OP_TIMEOUT_MS = 600_000;

    private final DockerTransport transport;
    private final long timeoutMillis;

    /**
     * AIDEV-NOTE: TEST SEAM and the only one, the {@code WorkloadNetworkPolicy
     * .overrideForTest} precedent exactly. Production code never calls
     * {@link #overrideLocalTransportForTest}; it exists because the local daemon is
     * reached through a CONSTANT path from a dozen call sites ({@code new DockerClient()}
     * inside the release engine, the artifact prune, the volume resolver), so without one
     * seam here every test of those paths must skip on a machine without a Docker socket
     * -- and a skipped test is a green test. One seam, so a hermetic harness stands in for
     * the whole local daemon rather than each caller growing an injection point.
     */
    private static volatile @Nullable Supplier<DockerTransport> localTransportOverride;

    /** The transport addressing the LOCAL daemon; the test override when one is installed. */
    public static DockerTransport localTransport() {
        Supplier<DockerTransport> installed = localTransportOverride;
        return installed != null ? installed.get()
            : new UnixSocketDockerTransport(DEFAULT_SOCKET);
    }

    /** @param supplier the transport {@link #localTransport()} answers with, null to restore */
    public static void overrideLocalTransportForTest(
            @Nullable Supplier<DockerTransport> supplier) {
        localTransportOverride = supplier;
    }

    /** Talk to the local daemon over its default unix socket. */
    public DockerClient() {
        this(localTransport(), DEFAULT_TIMEOUT_MS);
    }

    public DockerClient(DockerTransport transport) {
        this(transport, DEFAULT_TIMEOUT_MS);
    }

    // AIDEV-NOTE: honest instrumentation for the roles contract, not bookkeeping.
    // "roles.stacks/databases off" promises NO DockerClient is ever constructed,
    // and a promise nothing can observe is security theater; the role tests
    // assert this counter stays at zero on a docker-less boot.
    private static final java.util.concurrent.atomic.AtomicLong CONSTRUCTED =
        new java.util.concurrent.atomic.AtomicLong();

    /** Feeds an exec's stdin while the caller drains its output; a pipe or file read, so a platform thread. */
    private static final JobRunner STDIN_FEEDERS = JobRunner.createProcessGlobal("docker-exec-stdin");

    public DockerClient(DockerTransport transport, long timeoutMillis) {
        this.transport = transport;
        this.timeoutMillis = timeoutMillis;
        CONSTRUCTED.incrementAndGet();
    }

    /** @return how many DockerClient instances this JVM has ever constructed */
    public static long constructionCount() {
        return CONSTRUCTED.get();
    }

    // -----------------------------------------------------------------------
    // Daemon
    // -----------------------------------------------------------------------

    /**
     * @return true if the daemon answers {@code /_ping} with "OK"; false on any error
     */
    public boolean ping() {
        try {
            return "OK".equals(get("/_ping").body().trim());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * @return the daemon's {@code /version} payload (Version, ApiVersion, Os, Arch, ...)
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> version() throws IOException {
        return (Map<String, Object>) parseJson(get("/version").body());
    }

    /**
     * @return the daemon's {@code /info} payload (NCPU, MemTotal, Containers, ContainersRunning,
     *         Images, ...) -- a cheap host-level resource snapshot
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> info() throws IOException {
        return (Map<String, Object>) parseJson(get("/info").body());
    }

    // -----------------------------------------------------------------------
    // Images
    // -----------------------------------------------------------------------

    /**
     * @return one map per local image as returned by {@code /images/json}
     */
    @SuppressWarnings("unchecked")
    public List<Object> listImages() throws IOException {
        return (List<Object>) parseJson(get("/images/json").body());
    }

    /**
     * Pull an image, blocking until the pull completes. The daemon streams progress
     * (and returns HTTP 200 even on failure), so this scans the stream for an error
     * object and throws if present.
     *
     * @param image repository, e.g. {@code "library/alpine"} or {@code "alpine"}
     * @param tag   tag, e.g. {@code "latest"} (defaults to {@code latest} when null/blank)
     */
    public void pullImage(String image, String tag) throws IOException {
        pullImage(image, tag, null);
    }

    /**
     * Pull an image, optionally authenticating against a private registry via the
     * {@code X-Registry-Auth} header.
     */
    public void pullImage(String image, String tag, RegistryAuth auth) throws IOException {
        String resolvedTag = (tag == null || tag.isBlank()) ? "latest" : tag;
        pull(image, resolvedTag, image + ":" + resolvedTag, auth);
    }

    /**
     * THE pull of both reference shapes ({@code fromImage} and its tag or digest).
     *
     * @throws ImageUnavailableException when the daemon refuses the pull, in its status line or its progress stream
     * @throws IOException               when the daemon cannot be asked
     */
    private void pull(String fromImage, String tagOrDigest, String reference, RegistryAuth auth) throws IOException {
        String path = "/images/create?fromImage=" + enc(fromImage) + "&tag=" + enc(tagOrDigest);
        Map<String, String> headers = auth == null ? null : Map.of("X-Registry-Auth", auth.encode());
        String body;
        try {
            body = new String(exchange("POST", path, null, null, headers, LONG_OP_TIMEOUT_MS).body(),
                StandardCharsets.UTF_8);
        } catch (ApiException refused) {
            throw new ImageUnavailableException(reference, refused.getMessage(), refused);
        }
        try {
            throwIfStreamError(body, "Docker image pull for " + reference);
        } catch (IOException streamed) {
            throw new ImageUnavailableException(reference, streamed.getMessage(), streamed);
        }
    }

    /**
     * Registry credentials for {@code X-Registry-Auth}: sent base64-encoded per the Engine
     * API. {@code serverAddress} is the registry host (e.g. {@code "ghcr.io"}); null/blank
     * targets Docker Hub.
     */
    public record RegistryAuth(String username, String password, String serverAddress) {

        /** @return the base64-encoded JSON auth config the Engine API expects */
        public String encode() {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("username", username);
            config.put("password", password);
            if (serverAddress != null && !serverAddress.isBlank()) {
                config.put("serveraddress", serverAddress);
            }
            return Base64.getUrlEncoder().encodeToString(
                toJson(config).getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Load a docker-format image tar into the daemon ({@code POST /images/load}) -- the
     * ONE way a built artifact enters this daemon.
     *
     * AIDEV-NOTE: there is deliberately no {@code buildImage} here any more. The daemon's
     * own {@code /build} endpoint executes the tenant's Dockerfile INSIDE the daemon, as
     * root on the host, with the daemon's network and no quota of any kind -- it is the
     * control-plane trust domain by definition, which is precisely what the sandboxed
     * builders exist to leave. Builds run in a hardened, quota-bound, daemonless
     * container ({@code server.build.BuildSandbox}) and their artifact arrives here as a
     * tar. Do not reintroduce /build: it has no sandbox to add.
     *
     * @return the daemon's NDJSON progress stream (the loaded reference is in it)
     * @throws IOException when the stream carries an error object
     */
    public String loadImage(Path imageTar) throws IOException {
        // STREAMED from the file: an image tar is routinely larger than the heap should
        // ever hold (this lane used to Files.readAllBytes it).
        String body = DockerWire.upload(streamTransport(), timeoutMillis, LONG_OP_TIMEOUT_MS,
            "POST", "/images/load?quiet=false", "application/x-tar",
            out -> Files.copy(imageTar, out), MAX_PROGRESS_BYTES);
        throwIfStreamError(body, "Docker image load from " + imageTar.getFileName());
        return body;
    }

    /** Cap on a progress stream answered to an upload (image load); it is text, not payload. */
    private static final long MAX_PROGRESS_BYTES = ByteUnit.MEGABYTE.bytes(64);

    /** Export an immutable image, with the existing archive lane's wire cap and cleanup. */
    public long saveImage(String imageId, Path outFile, long maxBytes) throws IOException {
        return streamResponseToFile(DockerPaths.image(imageId) + "/get", outFile, maxBytes);
    }

    /**
     * @return the full {@code /images/{name}/json} inspection (Id, RepoTags, Config, ...)
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> inspectImage(String name) throws IOException {
        return (Map<String, Object>) parseJson(get(DockerPaths.image(name) + "/json").body());
    }

    /**
     * The size of a container's WRITABLE LAYER, as the daemon accounts it.
     *
     * AIDEV-NOTE: {@code ?size=1} is not free -- the daemon walks the layer -- so this is
     * a watchdog poll, never a status-path call. It is the only disk accounting available
     * on an ordinary overlay2 host: the {@code --storage-opt size=} cgroup equivalent
     * needs xfs prjquota, which hohenheim does not own.
     *
     * @return SizeRw in bytes, or -1 when the daemon did not report it
     */
    @SuppressWarnings("unchecked")
    public long containerWritableBytes(String id) throws IOException {
        Map<String, Object> inspect = (Map<String, Object>) parseJson(
            get(DockerPaths.container(id) + "/json?size=1").body());
        Object size = inspect.get("SizeRw");
        return size instanceof Number number ? number.longValue() : -1;
    }

    /**
     * Remove an image by name/tag or id. {@code name} may contain {@code /} and {@code :}
     * (kept as path separators/literals per the Engine API; every other byte is encoded).
     */
    public void removeImage(String name, boolean force) throws IOException {
        request("DELETE", DockerPaths.image(name) + (force ? "?force=true" : ""), null, null,
            timeoutMillis);
    }

    /** Add {@code repo:tag} as an additional reference to an existing image. */
    public void tagImage(String name, String repo, String tag) throws IOException {
        request("POST", DockerPaths.image(name) + "/tag?repo=" + enc(repo) + "&tag=" + enc(tag),
            null, null, timeoutMillis);
    }

    /**
     * Commit a container's filesystem as a new image tagged {@code repo:tag} ({@code POST /commit}), its config the
     * one given rather than the container's own: what lays a file over an image without a build, a package manager
     * or a network.
     *
     * @param config the image config the new image carries (Cmd, Entrypoint, Env, WorkingDir, Labels, ...)
     * @return the new image's content-addressed id
     */
    @SuppressWarnings("unchecked")
    public String commitContainer(String containerId, String repo, String tag, Map<String, Object> config)
            throws IOException {
        Map<String, Object> result = (Map<String, Object>) parseJson(request("POST", "/commit?container="
            + enc(containerId) + "&repo=" + enc(repo) + "&tag=" + enc(tag) + "&pause=false", toJson(config)).body());
        return (String) result.get("Id");
    }

    /**
     * Pull {@code image:tag} only if it is not already present locally. {@code image} may
     * embed the tag (e.g. {@code "postgres:17-alpine"}); a colon that is part of a
     * registry host:port (followed by {@code /}) is not treated as a tag separator.
     */
    public void ensureImage(String image, String tag) throws IOException {
        ensureImage(image, tag, null);
    }

    /** Conditional pull with optional private-registry credentials. */
    public void ensureImage(String image, String tag, RegistryAuth auth) throws IOException {
        // A bare content-addressed id ("sha256:...") is a LOCAL artifact -- the shape a
        // sandboxed build's output is pinned by. It is verified present and NEVER pulled:
        // treating it as repo "sha256" with a tag would send the digest to a registry as
        // a tag name and fail with an unreadable 404 on every deploy of a built site.
        if (ImageIds.isContentAddressed(image)) {
            for (Object entry : listImages()) {
                if (entry instanceof Map<?, ?> local && image.equals(local.get("Id"))) {
                    return;
                }
            }
            throw new ImageUnavailableException(image, "Image '" + image + "' is a content-addressed reference that"
                + " this daemon does not have. A digest-pinned release cannot be satisfied by"
                + " pulling (nothing publishes it); rebuild it.", null);
        }
        // Digest-pinned reference (repo@sha256:...): present iff the digest is in
        // RepoDigests; pulls pass the digest via the tag parameter per the Engine API.
        int at = image.indexOf('@');
        if (at > 0) {
            String repo = image.substring(0, at);
            String digest = image.substring(at + 1);
            if (digest.isBlank()) {
                throw new IOException("Malformed digest-pinned image reference: " + image);
            }
            // Compose-style pins carry a tag before the digest (repo:tag@sha256:...);
            // the engine pulls by digest, so the tag must be stripped from fromImage.
            int colon = repo.lastIndexOf(':');
            if (colon > repo.lastIndexOf('/')) {
                repo = repo.substring(0, colon);
            }
            // Presence needs digest AND repository: createContainer uses the user's
            // spelling, so a same-digest image known only under ANOTHER repo (hub vs a
            // private mirror) would pass this check and then fail create with "No such
            // image" -- identically on every retry. Repos compare hub-normalized
            // ("nginx" == "docker.io/library/nginx"), never by raw string, because
            // RepoDigests entries are registry-normalized while the spec is not.
            for (Object entry : listImages()) {
                Object repoDigests = ((Map<?, ?>) entry).get("RepoDigests");
                if (!(repoDigests instanceof List<?> digests)) {
                    continue;
                }
                for (Object stored : digests) {
                    if (digestRefMatches(String.valueOf(stored), repo, digest)) {
                        return;
                    }
                }
            }
            pull(repo, digest, repo + "@" + digest, auth);
            return;
        }

        String repo = image;
        String resolvedTag = tag;
        int colon = image.lastIndexOf(':');
        if (colon > 0 && !image.substring(colon + 1).contains("/")) {
            repo = image.substring(0, colon);
            resolvedTag = image.substring(colon + 1);
        }
        if (resolvedTag == null || resolvedTag.isBlank()) {
            resolvedTag = "latest";
        }
        String ref = repo + ":" + resolvedTag;
        for (Object entry : listImages()) {
            Object repoTags = ((Map<?, ?>) entry).get("RepoTags");
            if (repoTags instanceof List<?> tags && tags.contains(ref)) {
                return;
            }
        }
        pullImage(repo, resolvedTag, auth);
    }

    /** Whether a RepoDigests entry names the same (hub-normalized) repo and digest. */
    public static boolean digestRefMatches(String stored, String wantedRepo, String digest) {
        int storedAt = stored.indexOf('@');
        if (storedAt <= 0 || !stored.substring(storedAt + 1).equals(digest)) {
            return false;
        }
        return normalizeRepo(stored.substring(0, storedAt)).equals(normalizeRepo(wantedRepo));
    }

    /** Canonical hub form: "nginx" == "docker.io/library/nginx" == "library/nginx". */
    public static String normalizeRepo(String repo) {
        String normalized = repo;
        if (normalized.startsWith("docker.io/")) {
            normalized = normalized.substring("docker.io/".length());
        }
        if (!normalized.contains("/")) {
            normalized = "library/" + normalized;
        }
        return normalized;
    }

    // -----------------------------------------------------------------------
    // Volumes
    // -----------------------------------------------------------------------

    /**
     * Create (or return, when it already exists with the same driver) a named volume.
     * Docker's {@code /volumes/create} is idempotent per name.
     *
     * @param labels optional volume labels (null for none); hohenheim ownership labels
     *               are how the stack tier marks volumes it may touch
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> createVolume(String name, Map<String, String> labels) throws IOException {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Name", name);
        if (labels != null && !labels.isEmpty()) {
            spec.put("Labels", labels);
        }
        return (Map<String, Object>) parseJson(request("POST", "/volumes/create", toJson(spec)).body());
    }

    /**
     * @return the volume's inspection payload (Name, Driver, Mountpoint, Labels, ...)
     * @throws IOException when the volume does not exist (404)
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> inspectVolume(String name) throws IOException {
        return (Map<String, Object>) parseJson(get(DockerPaths.volume(name)).body());
    }

    /**
     * @return one map per volume ({@code /volumes} returns {Volumes: [...], Warnings: [...]})
     */
    public List<Object> listVolumes() throws IOException {
        Object parsed = parseJson(get("/volumes").body());
        Object volumes = parsed instanceof Map<?, ?> map ? map.get("Volumes") : null;
        return volumes instanceof List<?> list ? new ArrayList<>(list) : List.of();
    }

    /**
     * What each local volume holds, as the daemon counts it ({@code /system/df?type=volume}, its UsageData).
     *
     * AIDEV-NOTE: the daemon walks every volume to answer, so this is asked once per backup, never per render.
     *
     * @return each volume's size in bytes by name; a volume the daemon does not count (another driver) is absent
     */
    public Map<String, Long> volumeSizes() throws IOException {
        Object parsed = parseJson(get("/system/df?type=volume").body());
        Object volumes = parsed instanceof Map<?, ?> map ? map.get("Volumes") : null;
        Map<String, Long> sizes = new HashMap<>();
        if (volumes instanceof List<?> list) {
            for (Object volume : list) {
                if (volume instanceof Map<?, ?> entry && entry.get("Name") instanceof String name
                        && entry.get("UsageData") instanceof Map<?, ?> usage
                        && usage.get("Size") instanceof Number size && size.longValue() >= 0) {
                    sizes.put(name, size.longValue());
                }
            }
        }
        return sizes;
    }

    /** Remove a named volume; {@code force} removes it even if in use by stopped containers. */
    public void removeVolume(String name, boolean force) throws IOException {
        request("DELETE", DockerPaths.volume(name) + (force ? "?force=true" : ""), null, null,
            timeoutMillis);
    }

    /**
     * Create a named volume held in memory and capped at {@code sizeBytes}, owned by {@code uid} alone: a task
     * sandbox's working folder.
     *
     * AIDEV-NOTE: the driver options are a FIXED shape (the local driver's tmpfs with size, uid, gid, mode 0700,
     * nosuid and nodev), never free-form: a caller choosing the options of the local driver chooses a bind of any host
     * path ({@code o=bind}), which is root on the host. The size is the kernel's, enforced on every write. nosuid and
     * nodev take away what a file the folder holds could claim beyond its owner (measured in /proc/mounts on
     * darkshire's Docker 29.8.1, 2026-12-07); noexec is deliberately NOT set, because running a script or a binary
     * the app put there is what a sandbox is for, and the container's own confinement bounds what it runs.
     *
     * @param uid the owner of the folder's root, never 0
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> createTmpfsVolume(String name, Map<String, String> labels, long sizeBytes, long uid)
            throws IOException {
        if (sizeBytes <= 0 || uid <= 0) {
            throw new IllegalArgumentException("A tmpfs volume needs a positive size and a non-root owner, got "
                + sizeBytes + " bytes for uid " + uid);
        }
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Name", name);
        spec.put("Driver", "local");
        spec.put("DriverOpts", Map.of("type", "tmpfs", "device", "tmpfs",
            "o", "size=" + sizeBytes + ",uid=" + uid + ",gid=" + uid + ",mode=0700,nosuid,nodev"));
        spec.put("Labels", labels);
        return (Map<String, Object>) parseJson(request("POST", "/volumes/create", toJson(spec)).body());
    }

    // -----------------------------------------------------------------------
    // Networks
    // -----------------------------------------------------------------------

    /**
     * Create a bridge network. Unlike volumes, network creation is NOT idempotent per
     * name (Docker allows duplicate names); callers wanting ensure-semantics use
     * {@link #findNetworkByName} first.
     *
     * AIDEV-NOTE: {@code EnableIPv6} is sent EXPLICITLY rather than omitted. A daemon can
     * default it on (daemon-level default network options), and a v6-enabled network under
     * a v4-only host policy is a bypass -- see WorkloadNetworkPolicy. Saying false out loud
     * is what makes the intent survive a daemon-side default change; the applier still
     * reads the answer back rather than trusting this.
     *
     * @param labels optional network labels (null for none)
     * @param subnet optional IPAM subnet in CIDR form (null lets Docker pick)
     * @param gateway optional IPAM gateway (null lets Docker pick; requires subnet)
     * @param enableIpv6 whether the network gets IPv6 addressing
     * @return the new network's id
     */
    public String createNetwork(String name, Map<String, String> labels,
                                String subnet, String gateway, boolean enableIpv6)
            throws IOException {
        return createNetwork(name, labels, subnet, gateway, enableIpv6, false);
    }

    /**
     * {@link #createNetwork(String, Map, String, String, boolean)} with Docker's
     * {@code Internal} flag: an internal network has no gateway to the outside and no
     * masquerade, and -- the part that matters for a container on several networks --
     * Docker never picks it as the container's DEFAULT ROUTE.
     */
    @SuppressWarnings("unchecked")
    public String createNetwork(String name, Map<String, String> labels,
                                String subnet, String gateway, boolean enableIpv6,
                                boolean internal)
            throws IOException {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Name", name);
        spec.put("Driver", "bridge");
        spec.put("EnableIPv6", enableIpv6);
        if (internal) {
            spec.put("Internal", true);
        }
        if (labels != null && !labels.isEmpty()) {
            spec.put("Labels", labels);
        }
        if (subnet != null && !subnet.isBlank()) {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("Subnet", subnet);
            if (gateway != null && !gateway.isBlank()) {
                config.put("Gateway", gateway);
            }
            spec.put("IPAM", Map.of("Driver", "default", "Config", List.of(config)));
        }
        Map<String, Object> result = (Map<String, Object>) parseJson(
            request("POST", "/networks/create", toJson(spec)).body());
        return (String) result.get("Id");
    }

    /**
     * @return the network's inspection payload (Id, Name, Driver, IPAM, Containers, Labels, ...)
     * @throws IOException when the network does not exist (404)
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> inspectNetwork(String idOrName) throws IOException {
        return (Map<String, Object>) parseJson(get(DockerPaths.network(idOrName)).body());
    }

    /**
     * @return one map per network as returned by {@code /networks}
     */
    @SuppressWarnings("unchecked")
    public List<Object> listNetworks() throws IOException {
        return (List<Object>) parseJson(get("/networks").body());
    }

    /**
     * @return the network with that exact name, or null when none exists (name lookup by
     *         list-and-filter because {@code /networks/{name}} also matches id prefixes)
     */
    public Map<String, Object> findNetworkByName(String name) throws IOException {
        for (Object entry : listNetworks()) {
            if (entry instanceof Map<?, ?> network && name.equals(network.get("Name"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) network;
                return typed;
            }
        }
        return null;
    }

    /** Remove a network by id or name; fails while containers are still connected. */
    public void removeNetwork(String idOrName) throws IOException {
        request("DELETE", DockerPaths.network(idOrName), null);
    }

    /**
     * Connect a container to a network, optionally with DNS aliases other containers on
     * that network can resolve (the compose service-name convention).
     */
    public void connectContainerToNetwork(String network, String containerId,
                                          List<String> aliases) throws IOException {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Container", containerId);
        if (aliases != null && !aliases.isEmpty()) {
            spec.put("EndpointConfig", Map.of("Aliases", aliases));
        }
        request("POST", DockerPaths.network(network) + "/connect", toJson(spec));
    }

    /** Disconnect a container from a network; {@code force} disconnects even a running one. */
    public void disconnectContainerFromNetwork(String network, String containerId,
                                               boolean force) throws IOException {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Container", containerId);
        if (force) {
            spec.put("Force", true);
        }
        request("POST", DockerPaths.network(network) + "/disconnect", toJson(spec));
    }

    /**
     * Create a bridge network laid over a Linux bridge of that name (one an Incus network may own), with its own
     * IPv4 block, gateway and the corner Docker hands out itself; masquerade off, so the bridge's way out is never
     * Docker's to decide, and no IPv6.
     *
     * @param bridge  the Linux bridge's name ({@code com.docker.network.bridge.name})
     * @param ipRange the block Docker itself hands addresses from, apart from every fixed one
     * @return the new network's id
     */
    @SuppressWarnings("unchecked")
    public String createNetworkOverBridge(String name, Map<String, String> labels, String bridge, String subnet,
                                          String gateway, String ipRange) throws IOException {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Name", name);
        spec.put("Driver", "bridge");
        spec.put("EnableIPv6", false);
        if (labels != null && !labels.isEmpty()) {
            spec.put("Labels", labels);
        }
        spec.put("Options", Map.of("com.docker.network.bridge.name", bridge,
            "com.docker.network.bridge.enable_ip_masquerade", "false"));
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("Subnet", subnet);
        config.put("Gateway", gateway);
        config.put("IPRange", ipRange);
        spec.put("IPAM", Map.of("Driver", "default", "Config", List.of(config)));
        Map<String, Object> result = (Map<String, Object>) parseJson(
            request("POST", "/networks/create", toJson(spec)).body());
        return (String) result.get("Id");
    }

    /**
     * Connect a container to a network at a fixed IPv4 address under its names there, never becoming its default
     * route.
     *
     * AIDEV-NOTE: {@code GwPriority} below every other endpoint's (API 1.48+, Docker 28): a container that keeps its
     * own way out keeps its first network's gateway whatever order the daemon sorts its networks in.
     *
     * AIDEV-NOTE: the daemon numbers a container's cards eth0, eth1 in an order that changes between starts (both
     * orders seen on Gobelijn, Docker 29.1, 2026-12-16), so a card named by the endpoint option
     * {@code com.docker.network.endpoint.ifname} (Docker 28+) keeps that name at every start and the connection stays
     * eth0; a daemon before 28 ignores the option and numbers the cards as it always did.
     *
     * @param aliases the names Docker's own resolver answers with this address to the other containers on the network
     * @param ifname  the card's name inside the container, null to leave it to the daemon
     */
    public void connectContainerAt(String network, String containerId, String ipv4Address, List<String> aliases,
                                   @Nullable String ifname) throws IOException {
        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("IPAMConfig", Map.of("IPv4Address", ipv4Address));
        if (!aliases.isEmpty()) {
            endpoint.put("Aliases", List.copyOf(aliases));
        }
        endpoint.put("GwPriority", -1000);
        if (ifname != null) {
            endpoint.put("DriverOpts", Map.of(ENDPOINT_IFNAME, ifname));
        }
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Container", containerId);
        spec.put("EndpointConfig", endpoint);
        request("POST", DockerPaths.network(network) + "/connect", toJson(spec));
    }

    /** The endpoint option a card's name inside the container is given by (Docker 28+). */
    public static final String ENDPOINT_IFNAME = "com.docker.network.endpoint.ifname";

    // -----------------------------------------------------------------------
    // Containers
    // -----------------------------------------------------------------------

    /**
     * @param includeStopped also list non-running containers (Docker's {@code all=true})
     * @return one map per container as returned by {@code /containers/json}
     */
    @SuppressWarnings("unchecked")
    public List<Object> listContainers(boolean includeStopped) throws IOException {
        String path = "/containers/json" + (includeStopped ? "?all=true" : "");
        return (List<Object>) parseJson(get(path).body());
    }

    /**
     * Create a HARDENED container from a spec (e.g. {@code Image}, {@code Cmd},
     * {@code Env}, {@code ExposedPorts}, {@code HostConfig}). The image must already be
     * present locally (call {@link #pullImage} first if unsure).
     *
     * AIDEV-NOTE: THE single /containers/create call in the codebase, and the profile is
     * a required parameter on purpose -- this is the one funnel that makes container
     * hardening unskippable. There is deliberately no overload without it: a caller that
     * would rather not think about isolation still has to name a profile, and STRICT is
     * the answer when it does not know. Do not add a two-argument convenience.
     *
     * @param name    optional container name (null/blank for a daemon-assigned name)
     * @param profile the workload kind's declared capability needs
     * @return the new container's id
     * @throws IllegalArgumentException when the spec carries a privilege escape
     *                                  (see {@link ContainerHardening#PERMITTED_KEYS})
     */
    public String createContainer(String name, Map<String, Object> spec,
                                  ContainerHardening.Profile profile) throws IOException {
        return createContainer(name, spec, profile, null);
    }

    /**
     * Create a hardened container with a process cap other than the server's default.
     *
     * @param cap the caller's own process cap, null for the server's default (see
     *            {@link ContainerHardening.ProcessCap}, which says whose may be above it)
     */
    @SuppressWarnings("unchecked")
    public String createContainer(String name, Map<String, Object> spec,
                                  ContainerHardening.Profile profile,
                                  ContainerHardening.@Nullable ProcessCap cap) throws IOException {
        Map<String, Object> hardened = new LinkedHashMap<>(spec);
        ContainerHardening.applyTo(hardened, profile, cap);
        this.capCpusAtHost(hardened);
        String path = "/containers/create" + (name != null && !name.isBlank() ? "?name=" + enc(name) : "");
        Map<String, Object> result = (Map<String, Object>) parseJson(
            request("POST", path, toJson(hardened)).body());
        return (String) result.get("Id");
    }

    /** The daemon's CPU count, read once: a host does not grow CPUs under a running controller. */
    private volatile int hostCpus;

    /** Lowers a CPU cap above the host's CPU count to that count ({@link #cpusAtHost}). */
    @SuppressWarnings("unchecked")
    private void capCpusAtHost(@NonNull Map<String, Object> spec) {
        if (spec.get("HostConfig") instanceof Map<?, ?> hostConfig
                && hostConfig.get("NanoCpus") instanceof Number nanoCpus) {
            ((Map<String, Object>) hostConfig).put("NanoCpus", this.cpusAtHost(nanoCpus.longValue()));
        }
    }

    /**
     * The CPU cap a container asking for {@code nanoCpus} is made with: at most the host's CPU count.
     *
     * AIDEV-NOTE: Docker refuses NanoCpus above the host's CPUs ("Range of CPUs is from 0.01 to 1.00"), and such a
     * cap throttles nothing anyway: a build quota of 2 CPUs on a one-CPU host must run, not fail every build. A daemon
     * that does not answer /info keeps the cap as asked, and the create call says what it refuses.
     */
    public long cpusAtHost(long nanoCpus) {
        if (nanoCpus <= 0) {
            return nanoCpus;
        }
        int cpus = this.hostCpus;
        if (cpus <= 0) {
            try {
                cpus = RawValues.intOr(this.info().get("NCPU"), 0);
            } catch (IOException unanswered) {
                return nanoCpus;
            }
            this.hostCpus = cpus;
        }
        return cpus > 0 ? Math.min(nanoCpus, cpus * 1_000_000_000L) : nanoCpus;
    }

    /** Start a created container (idempotent: an already-running container is a no-op). */
    public void startContainer(String id) throws IOException {
        request("POST", DockerPaths.container(id) + "/start", null);
    }

    /** Stop a running container with Docker's default grace period. */
    public void stopContainer(String id) throws IOException {
        stopContainer(id, 10);
    }

    /**
     * Stop a running container, giving it {@code graceSeconds} to exit on its stop signal before SIGKILL.
     * Idempotent (the daemon returns 304 if already stopped). The request waits the grace on top of the client's own
     * timeout, since the daemon answers only once the container exited or was killed.
     */
    public void stopContainer(String id, int graceSeconds) throws IOException {
        request("POST", DockerPaths.container(id) + "/stop?t=" + graceSeconds, null, null,
            this.timeoutMillis + graceSeconds * 1000L);
    }

    /** Restart a container, giving it {@code graceSeconds} to stop before SIGKILL. */
    public void restartContainer(String id, int graceSeconds) throws IOException {
        request("POST", DockerPaths.container(id) + "/restart?t=" + graceSeconds, null);
    }

    /** Send {@code signal} ({@code HUP}) to a running container's first process. */
    public void signalContainer(String id, String signal) throws IOException {
        request("POST", DockerPaths.container(id) + "/kill?signal=" + signal, null);
    }

    /**
     * Remove a container and the anonymous volumes it created; {@code force} kills it first if running.
     *
     * AIDEV-NOTE: only for a SCRATCH container that never holds an app's data (a build, a preflight probe, a test's
     * own): an anonymous volume of an app's, a database engine's or a stack service's container holds what it wrote
     * where its image declared a VOLUME, so those go through DockerInstanceRuntime's removals (remake, removeWorkload,
     * retireOwned, removeKeepingVolumes), which keep them, and a helper through {@link #removeHelperContainer}. The
     * daemon's {@code v} never removes a NAMED volume.
     */
    public void removeContainer(String id, boolean force) throws IOException {
        request("DELETE", DockerPaths.container(id) + "?v=true" + (force ? "&force=true" : ""), null);
    }

    /**
     * Remove a container and keep every volume it mounts, its anonymous ones included: what a remake does with the
     * container it replaces, whose anonymous volumes may hold what the app wrote (DockerInstanceRuntime.remake).
     */
    public void removeContainerKeepingVolumes(String id, boolean force) throws IOException {
        request("DELETE", DockerPaths.container(id) + (force ? "?force=true" : ""), null);
    }

    /** The daemon's name of an anonymous volume: 64 hex. */
    private static final Pattern ANONYMOUS_VOLUME = Pattern.compile("^[0-9a-f]{64}$");

    /** @return whether a volume name is of the daemon's anonymous shape */
    public static boolean isAnonymousVolume(@NonNull String name) {
        return ANONYMOUS_VOLUME.matcher(name).matches();
    }

    /**
     * Removes a helper container (a carrier, a reader, a files sibling, a one-shot) keeping every volume it was given
     * by name, the app's own anonymous ones included; only the anonymous volumes the daemon made for it alone (a path
     * its image declares that none of its mounts covers) go with it.
     *
     * AIDEV-NOTE: never {@code rm -v} on a container mounting another's volume (review of 2026-12-06): a helper mounts
     * an app's old anonymous volume by its name, and the volumes it made are told apart by that: a mounted volume no
     * requested mount names as its source is one the daemon made for this container.
     *
     * @return true when a container was removed, false when none existed
     */
    public boolean removeHelperContainer(@NonNull String id) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = inspectContainer(id);
        } catch (ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
        Set<String> given = new HashSet<>();
        Object hostConfig = inspect.get("HostConfig");
        if (hostConfig instanceof Map<?, ?> host) {
            if (host.get("Mounts") instanceof List<?> mounts) {
                for (Object mount : mounts) {
                    if (mount instanceof Map<?, ?> each && each.get("Source") != null) {
                        given.add(String.valueOf(each.get("Source")));
                    }
                }
            }
            if (host.get("Binds") instanceof List<?> binds) {
                for (Object bind : binds) {
                    given.add(String.valueOf(bind).split(":", 2)[0]);
                }
            }
        }
        List<String> own = new ArrayList<>();
        if (inspect.get("Mounts") instanceof List<?> mounts) {
            for (Object mount : mounts) {
                if (mount instanceof Map<?, ?> each && "volume".equals(each.get("Type"))
                        && each.get("Name") instanceof String name && isAnonymousVolume(name) && !given.contains(name)) {
                    own.add(name);
                }
            }
        }
        try {
            removeContainerKeepingVolumes(id, true);
        } catch (ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
        for (String volume : own) {
            try {
                removeVolume(volume, false);
            } catch (ApiException e) {
                if (!e.isNotFound()) {
                    throw e;
                }
            }
        }
        return true;
    }

    /**
     * @return the container's full {@code /json} inspection (State, NetworkSettings, ...)
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> inspectContainer(String id) throws IOException {
        return (Map<String, Object>) parseJson(get(DockerPaths.container(id) + "/json").body());
    }

    /**
     * Waits until a started container is no longer running ({@code POST /containers/{id}/wait}).
     *
     * @param timeoutMillis how long to wait at most
     * @return the exit code the daemon answers
     * @throws IOException when the daemon cannot be asked, or the container still runs past the deadline (the read
     *                     times out; the container is left as it is)
     */
    @SuppressWarnings("unchecked")
    public int waitContainer(String id, long timeoutMillis) throws IOException {
        Map<String, Object> answer = (Map<String, Object>) parseJson(request("POST",
            DockerPaths.container(id) + "/wait?condition=not-running", null, null, timeoutMillis).body());
        return RawValues.intOr(answer.get("StatusCode"), -1);
    }

    /**
     * Fetch a container's logs as a single text snapshot (stdout and stderr interleaved in
     * arrival order, like {@code docker logs}). Demultiplexes Docker's framed stream for
     * non-TTY containers -- all hohenheim-managed containers run without a TTY.
     *
     * @param tail max number of trailing lines, or {@code <= 0} for the full log
     */
    public String containerLogs(String id, boolean stdout, boolean stderr, int tail) throws IOException {
        return containerLogs(id, stdout, stderr, tail, false);
    }

    /**
     * {@link #containerLogs(String, boolean, boolean, int)} with the container's TTY-ness
     * DECLARED: the daemon keeps a TTY container's log raw (no 8-byte frames), so
     * demultiplexing it would eat the first bytes of every chunk as a frame header.
     */
    public String containerLogs(String id, boolean stdout, boolean stderr, int tail,
                                boolean tty) throws IOException {
        String path = DockerPaths.container(id) + "/logs?stdout=" + (stdout ? 1 : 0)
            + "&stderr=" + (stderr ? 1 : 0);
        if (tail > 0) {
            path += "&tail=" + tail;
        }
        return logsAt(path, tty);
    }

    /**
     * What a container printed on stdout and stderr in a stretch of time, by its daemon's clock.
     *
     * @param since null for from its first line
     * @param tty   as {@link #containerLogs(String, boolean, boolean, int, boolean)} takes it
     */
    public String containerLogsBetween(String id, @Nullable Instant since, Instant until, boolean tty)
            throws IOException {
        return logsAt(DockerPaths.container(id) + "/logs?stdout=1&stderr=1"
            + (since == null ? "" : "&since=" + logTime(since)) + "&until=" + logTime(until), tty);
    }

    /** @return the moment as the logs endpoint takes it: unix seconds, a point and nine digits of nanoseconds */
    private static String logTime(Instant at) {
        return at.getEpochSecond() + "." + String.format(Locale.ROOT, "%09d", at.getNano());
    }

    private String logsAt(String path, boolean tty) throws IOException {
        byte[] body = exchange("GET", path, null, null, timeoutMillis).body();
        return tty ? new String(body, StandardCharsets.UTF_8) : demuxStream(body);
    }

    /** Result of an in-container {@link #exec}: exit code plus stdout and stderr, kept separate
     *  so callers (e.g. backups) get clean stdout without diagnostic noise from stderr. */
    public record ExecResult(int exitCode, String stdout, String stderr) {
        /** stdout with stderr appended -- for simple logging when separation doesn't matter. */
        public String output() {
            return stderr.isEmpty() ? stdout : stdout + stderr;
        }
    }

    /** Run a command inside a running container within this client's request deadline. */
    public ExecResult exec(String containerId, List<String> command) throws IOException {
        return exec(containerId, command, List.of());
    }

    /**
     * {@link #exec(String, List, List, long)} within this client's own request deadline, the bound for a short
     * probe (a readiness ping, a stat, a mkdir); anything that legitimately runs longer passes its own.
     *
     * @param env {@code "KEY=value"} entries set for the command (e.g. a dump password, which
     *            stays out of the captured stdout)
     */
    public ExecResult exec(String containerId, List<String> command, List<String> env) throws IOException {
        return exec(containerId, command, env, timeoutMillis);
    }

    /**
     * Run a command inside a running container and block until it exits or {@code timeoutMs} passes, capturing
     * stdout and stderr separately plus the exit code.
     *
     * @param env       {@code "KEY=value"} entries set for the command
     * @param timeoutMs wall-clock bound on the whole output read
     * @throws SocketTimeoutException naming the container and command when the deadline ends the read
     */
    public ExecResult exec(String containerId, List<String> command, List<String> env, long timeoutMs)
            throws IOException {
        return exec(containerId, command, env, null, null, timeoutMs);
    }

    /**
     * {@link #exec(String, List, List, long)} run as an explicit user and/or in a directory.
     *
     * AIDEV-NOTE: the deadline is the transport's own (the unix lane closes the channel, the ssh lane stops the
     * bridge process), so a wedged command or a daemon that never answers the start ends at {@code timeoutMs}
     * instead of pinning the caller; the old fixed LONG_OP bound let one readiness probe outlast its whole
     * readiness wait. The Engine API has no exec kill, so a timed-out command may keep running in the container.
     *
     * @param user      the numeric uid (or user name) the command runs as, or null for the
     *                  container's own configured user
     * @param workdir   the working directory, or null for the image's
     * @param timeoutMs wall-clock bound on the whole output read
     * @throws SocketTimeoutException naming the container and command when the deadline ends the read
     */
    public ExecResult exec(String containerId, List<String> command, List<String> env,
                           @Nullable String user, @Nullable String workdir, long timeoutMs) throws IOException {
        String execId = this.createExec(containerId, command, env, false, user, workdir);

        // Detach=false streams the (multiplexed, non-TTY) output until the process exits and
        // the daemon closes the connection.
        Http11.Raw stream;
        try {
            stream = exchange("POST", DockerPaths.exec(execId) + "/start", execStartBody(),
                "application/json", timeoutMs);
        } catch (SocketTimeoutException timedOut) {
            SocketTimeoutException named = new SocketTimeoutException("Docker exec of '" + describeCommand(command)
                + "' in '" + containerId + "' did not finish within " + timeoutMs + "ms");
            named.initCause(timedOut);
            throw named;
        }

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        walkFrames(stream.body(), (type, buffer, offset, length) ->
            (type == 2 ? stderr : stdout).write(buffer, offset, length));

        int exitCode = this.execExitCode(execId);
        return new ExecResult(exitCode,
            new String(stdout.toByteArray(), StandardCharsets.UTF_8),
            new String(stderr.toByteArray(), StandardCharsets.UTF_8));
    }

    /** @return the argv joined for an error message, cut at 120 characters (a {@code sh -c} script is long) */
    private static String describeCommand(List<String> command) {
        String joined = String.join(" ", command);
        return joined.length() <= 120 ? joined : joined.substring(0, 117) + "...";
    }

    /** @return the start of a non-TTY exec that streams its multiplexed output until the process exits */
    private static byte[] execStartBody() {
        return toJson(Map.of("Detach", false, "Tty", false)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Creates a non-TTY exec of {@code command}, stdout and stderr attached.
     *
     * @param user    the uid or user name it runs as, null or blank for the container's own
     * @param workdir its working directory, null or blank for the image's
     * @return the exec's id
     */
    @SuppressWarnings("unchecked")
    private String createExec(String containerId, List<String> command, List<String> env, boolean attachStdin,
                              @Nullable String user, @Nullable String workdir) throws IOException {
        Map<String, Object> createSpec = new LinkedHashMap<>();
        if (attachStdin) {
            createSpec.put("AttachStdin", true);
        }
        createSpec.put("AttachStdout", true);
        createSpec.put("AttachStderr", true);
        createSpec.put("Cmd", command);
        if (!env.isEmpty()) {
            createSpec.put("Env", env);
        }
        if (user != null && !user.isBlank()) {
            createSpec.put("User", user);
        }
        if (workdir != null && !workdir.isBlank()) {
            createSpec.put("WorkingDir", workdir);
        }
        Map<String, Object> created = (Map<String, Object>) parseJson(request("POST",
            DockerPaths.container(containerId) + "/exec", toJson(createSpec)).body());
        return (String) created.get("Id");
    }

    /** @return the raw request that starts an exec on a stream connection */
    private static byte[] execStartRequest(String execId) {
        return buildRequest("POST", DockerPaths.exec(execId) + "/start", execStartBody(), "application/json", null);
    }

    /** @return the exit code a finished exec recorded, -1 when the daemon names none */
    private int execExitCode(String execId) throws IOException {
        return RawValues.intOr(this.execInfo(execId).get("ExitCode"), -1);
    }

    /** @return the daemon's reading of an exec: whether it still runs, and its exit code once it ended */
    @SuppressWarnings("unchecked")
    private Map<String, Object> execInfo(String execId) throws IOException {
        return (Map<String, Object>) parseJson(get(DockerPaths.exec(execId) + "/json").body());
    }

    /**
     * How the daemon reads one exec now: whether it still runs, its exit code once it ended, and its process id on the
     * daemon's host while it runs.
     *
     * @param exitCode the exit code once it ended, null while it runs or where the daemon names none
     * @param pid      its process id in the host's own process namespace, 0 where the daemon names none
     */
    public record ExecState(boolean running, @Nullable Integer exitCode, long pid) {
    }

    /**
     * @return the exec's state, or null when the daemon no longer knows it (a daemon restart, its container removed or
     *         made anew)
     */
    public @Nullable ExecState execState(String execId) throws IOException {
        Map<String, Object> info;
        try {
            info = this.execInfo(execId);
        } catch (ApiException e) {
            if (e.isNotFound()) {
                return null;
            }
            throw e;
        }
        boolean running = Boolean.TRUE.equals(info.get("Running"));
        Integer exitCode = running || info.get("ExitCode") == null ? null : RawValues.intOr(info.get("ExitCode"), -1);
        long pid = info.get("Pid") instanceof Number number ? number.longValue() : 0L;
        return new ExecState(running, exitCode, pid);
    }

    /** Result of a {@link #execStreamed} run: stdout went to the caller's stream, not the heap. */
    public record ExecStreamResult(int exitCode, String stderr, long stdoutBytes) {}

    /**
     * {@link #exec(String, List, List)} with stdout STREAMED to {@code out} instead of held
     * in memory -- the database-dump lane, where stdout is the whole dump. Stderr is kept
     * (bounded) for the error report; the stdout byte cap is enforced on the wire.
     *
     * AIDEV-NOTE: bounded by a STALL, never a total: {@link #LONG_OP_TIMEOUT_MS} without a byte from the exec ends it,
     * however long a dump that keeps moving takes (a ledger of 16 GB streams for far longer than ten minutes). Every
     * frame counts as movement, stderr's too (a client reporting progress there is moving), and a stall is judged on
     * both ends of the read: a watchdog close the body read takes as its end is a stall, never a short success.
     *
     * AIDEV-NOTE: a stall closes {@code out} too: a write blocked in a reader that stopped reading (a download's pipe
     * to a client that reads nothing) never sees the connection's close, and would hold its caller, and a Borg
     * repository's reading turn with it, for ever. A stalled call fails, so what {@code out} holds is discarded anyway.
     *
     * @param maxStdoutBytes breaching it throws {@link Http11.BodyCapExceededException};
     *                       {@code out} then holds a partial write the CALLER must discard
     */
    @SuppressWarnings("unchecked")
    public ExecStreamResult execStreamed(String containerId, List<String> command,
                                         List<String> env, OutputStream out,
                                         long maxStdoutBytes) throws IOException {
        String execId = this.createExec(containerId, command, env, false, null, null);
        byte[] request = execStartRequest(execId);
        DockerStreamConnection connection = streamTransport().openStream(request, timeoutMillis);
        Watchdog.Deadline watchdog = Watchdog.idle(() -> {
            // The output closes whatever the connection's close does: a writer left blocked on it holds its caller.
            try {
                connection.close();
            } finally {
                try {
                    out.close();
                } catch (IOException unclosed) {
                    Blast.log("DOCKER: a stalled exec's output could not be closed -", unclosed.getMessage());
                }
            }
        }, LONG_OP_TIMEOUT_MS);
        DockerWire.FrameDemuxStream demux = new DockerWire.FrameDemuxStream(out, maxStdoutBytes);
        OutputStream touching = watchdog.touching(demux);
        try (InputStream in = new DockerWire.ConnectionInputStream(connection)) {
            Http11.Head head = Http11.readHead(in, DockerWire.PEER);
            if (head.status() < 200 || head.status() >= 300) {
                throw DockerWire.apiError(head.status(), DockerWire.errorBody(in, head));
            }
            Http11.copyBody(in, head, touching, Long.MAX_VALUE, DockerWire.PEER);
            demux.finish();
        } catch (IOException e) {
            throw watchdog.expired() ? stalled(e) : e;
        } finally {
            watchdog.cancel();
            connection.close();
        }
        if (watchdog.expired()) {
            throw stalled(null);
        }

        int exitCode = this.execExitCode(execId);
        return new ExecStreamResult(exitCode, demux.stderrText(), demux.stdoutBytes());
    }

    /**
     * Run a command inside a running container, handing its output to {@code frames} as it arrives, ended by an
     * ABSOLUTE deadline: the task sandbox's exec, where neither the output nor the run time is the caller's to choose.
     *
     * AIDEV-NOTE: the deadline closes the stream; the Engine API has no exec kill, so the command may still run in the
     * container afterwards and ending it is the caller's (a sandbox kills every process of its user). Nothing is kept
     * here: what the frames hold is the sink's, and it decides what it keeps.
     *
     * @param user       the numeric uid the command runs as, null for the container's own
     * @param workdir    its working directory, null for the container's own
     * @param deadlineMs how long the command may run in all
     */
    public FramedExec execFramed(String containerId, List<String> command, @Nullable String user,
                                 @Nullable String workdir, long deadlineMs, ExecFrames frames) throws IOException {
        return this.execFramed(containerId, command, List.of(), user, workdir, deadlineMs, frames, (id, closer) -> { });
    }

    /**
     * {@link #execFramed(String, List, String, String, long, ExecFrames)} with {@code env} set for the command, and
     * the exec's id and a closer handed to {@code started} once the stream is open: the id finds the command again
     * ({@link #execState}), and running the closer ends the read early from any thread, as its deadline does.
     *
     * @param env     {@code "KEY=value"} entries set for the command
     * @param started takes the exec's id and the closer once the stream is open; the closer ends the read, the command
     *                may run on
     * @return the exit code, or {@link FramedExec#timedOut} when the deadline or the closer ended the read first
     */
    public FramedExec execFramed(String containerId, List<String> command, List<String> env, @Nullable String user,
                                 @Nullable String workdir, long deadlineMs, ExecFrames frames,
                                 BiConsumer<String, Runnable> started) throws IOException {
        String execId = this.createExec(containerId, command, env, false, user, workdir);
        byte[] request = execStartRequest(execId);
        boolean letGo;
        try (ContainerStream stream = ContainerStream.open(streamTransport(), request, timeoutMillis, false, false)) {
            Watchdog.Deadline deadline = Watchdog.schedule(stream::close, deadlineMs);
            AtomicBoolean stopped = new AtomicBoolean();
            started.accept(execId, () -> {
                stopped.set(true);
                stream.close();
            });
            try {
                ConsoleStream.Chunk chunk;
                while ((chunk = stream.next()) != null) {
                    frames.accept(chunk.stderr(), chunk.data());
                }
            } catch (IOException closed) {
                // The deadline's or the closer's close surfaces as a failed read: that is letting go of the command,
                // not a failure; a sink's own failure, or a read failing before either, is one.
                if (!deadline.expired() && !stopped.get()) {
                    throw closed;
                }
            } finally {
                deadline.cancel();
            }
            letGo = deadline.expired() || stopped.get();
        }
        if (!letGo) {
            return new FramedExec(this.execExitCode(execId), false);
        }
        // A close that came as the command ended lets go of nothing: the daemon's own reading says which it was.
        Map<String, Object> info = this.execInfo(execId);
        return Boolean.TRUE.equals(info.get("Running")) ? new FramedExec(-1, true)
            : new FramedExec(RawValues.intOr(info.get("ExitCode"), -1), false);
    }

    /**
     * {@link #exec(String, List, List)} with the process's STDIN fed from {@code in},
     * STREAMED -- the database-restore lane, where stdin is the whole dump and the heap
     * must never hold it (the 5.3 GB mongo archive that OOM-killed a move on 2026-09-02
     * went through {@code Files.readAllBytes} here before).
     *
     * AIDEV-NOTE: the exec pipe has NO half-close, so the command must consume EXACTLY
     * the bytes it is handed and exit on its own ({@code ManagedDatabase.Engine
     * .restoreFromStdinCommand} spells that as {@code head -c <size> | client}); a
     * command that keeps reading after the input ends hangs until the long-op watchdog
     * cuts the connection. Stdin is fed from a helper thread while this thread drains
     * the output frames, because a client that fills its stderr while we are still
     * writing would otherwise deadlock on the daemon's socket buffer.
     *
     * AIDEV-NOTE: the watchdog ends a STALL ({@link #LONG_OP_TIMEOUT_MS} with neither a chunk taken on stdin nor a
     * frame of output on either stream), never a load that keeps moving: a 16 GB dump loads for far longer than ten
     * minutes. An input that cannot be READ to its end (a source failing part way) closes the stream at once, so the
     * command sees its input end there rather than wait out the watchdog. The call returns only once the feeder ended
     * ({@link StdinFeed#awaitEnd}, no deadline: the closed stream ends a feeder blocked on a write) and THROWS unless
     * the feeder handed every byte of {@code in} on: the input's failure, else the command's exit and error output
     * when it stopped taking its input first. Only a command fed to its end answers with its exit code.
     *
     * @return the exit code of a command fed to its end, with stdout and stderr each kept to 64 KiB of text
     * @throws IOException naming the input's failure when it failed while it was read, or the command's exit when it
     *                     stopped taking its input before the end
     */
    public ExecResult execWithStdin(String containerId, List<String> command, List<String> env,
                                    InputStream in) throws IOException {
        String execId = this.createExec(containerId, command, env, true, null, null);
        byte[] request = execStartRequest(execId);
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        StdinFeed feed = new StdinFeed();
        try (ContainerStream stream = ContainerStream.open(streamTransport(), request,
                timeoutMillis, true, false)) {
            Watchdog.Deadline watchdog = Watchdog.idle(stream::close, LONG_OP_TIMEOUT_MS);
            Thread feeder = STDIN_FEEDERS.startBlockingThread(() -> feed.run(in, stream, watchdog));
            try {
                ContainerStream.Chunk chunk;
                while ((chunk = stream.next()) != null) {
                    watchdog.touch();
                    appendBounded(chunk.stderr() ? stderr : stdout, chunk.data(), 64 * 1024);
                }
            } finally {
                watchdog.cancel();
                stream.close();
                feed.awaitEnd(feeder);
            }
            if (watchdog.expired() && feed.inputFailure == null) {
                throw stalled(null);
            }
        }
        if (feed.failure instanceof Error error) {
            throw error;
        }
        if (feed.inputFailure != null) {
            throw new IOException("Docker exec input failed while the command was reading it, so the command was"
                + " stopped before the end of its input: " + feed.inputFailure.getMessage(), feed.inputFailure);
        }
        int exitCode = this.execExitCode(execId);
        String out = new String(stdout.toByteArray(), StandardCharsets.UTF_8);
        String err = new String(stderr.toByteArray(), StandardCharsets.UTF_8);
        if (!feed.fedToEnd) {
            // A command that stopped reading, whatever it exits with, did not take the whole input.
            throw new IOException("Docker exec stopped taking its input before its end (exit " + exitCode + "): "
                + err.trim(), feed.failure);
        }
        return new ExecResult(exitCode, out, err);
    }

    /**
     * One {@link #execWithStdin} feeder: what it handed on, and why it stopped.
     *
     * AIDEV-NOTE: the fields are read only after {@link #awaitEnd} joined the feeder, which orders them.
     */
    private static final class StdinFeed {

        /** Set only once the input's every byte was written. */
        private boolean fedToEnd;

        /** The input's own failure while it was read, which no exit code may answer. */
        private @Nullable IOException inputFailure;

        /** Whatever ended the feed early: the input's failure, a write the command refused, anything thrown. */
        private @Nullable Throwable failure;

        void run(InputStream in, ContainerStream stream, Watchdog.Deadline watchdog) {
            byte[] chunk = new byte[64 * 1024];
            try {
                while (true) {
                    int read;
                    try {
                        read = in.read(chunk);
                    } catch (IOException | RuntimeException failed) {
                        this.inputFailure = failed instanceof IOException io ? io
                            : new IOException(failed.getMessage(), failed);
                        throw failed;
                    }
                    if (read == -1) {
                        break;
                    }
                    if (read == chunk.length) {
                        stream.writeStdin(chunk);
                    } else if (read > 0) {
                        stream.writeStdin(java.util.Arrays.copyOf(chunk, read));
                    }
                    watchdog.touch();
                }
                this.fedToEnd = true;
            } catch (Throwable stopped) {
                this.failure = stopped;
                // The command sees its input end here rather than wait out the watchdog.
                stream.close();
            }
        }

        /** Waits for the feeder to end, however long; an interrupt meanwhile is kept for the caller. */
        void awaitEnd(Thread feeder) {
            boolean interrupted = false;
            while (feeder.isAlive()) {
                try {
                    feeder.join();
                } catch (InterruptedException again) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** @return the refusal of an exec stream nothing moved on for {@link #LONG_OP_TIMEOUT_MS} */
    private static @NonNull IOException stalled(@Nullable IOException cause) {
        return new IOException("Docker exec stream stalled: nothing moved for " + LONG_OP_TIMEOUT_MS + "ms", cause);
    }

    private static void appendBounded(ByteArrayOutputStream target, byte[] data, int cap) {
        int room = cap - target.size();
        if (room > 0) {
            target.write(data, 0, Math.min(room, data.length));
        }
    }

    // -----------------------------------------------------------------------
    // Streaming (the SECOND transport contract; see DockerStreamTransport)
    // -----------------------------------------------------------------------

    /**
     * Attach to a container's console: live stdout/stderr frames plus stdin writes.
     * The daemon HIJACKS this connection (raw stream after the header block), and it
     * ends when the container exits -- which is exactly the observation the console
     * hub's crash detection rides. Works on a CREATED container too (`docker run`'s own
     * create-attach-start order), which is how output between create and attach is
     * never missed.
     *
     * Stdin only reaches the workload when the container was created with
     * {@code OpenStdin: true}; the daemon silently discards writes otherwise, so
     * callers that promise delivery must check the inspect payload first.
     *
     * @throws IOException also when this client's transport has no streaming lane
     */
    public ContainerStream attach(String id) throws IOException {
        return attach(id, false);
    }

    /**
     * {@link #attach(String)} with the container's TTY-ness DECLARED by the caller (read
     * off the inspect payload's {@code Config.Tty}): a TTY container's attach stream is
     * raw, never frame-multiplexed, and declaring it removes the first-byte guess that
     * {@link ContainerStream}'s docblock explains for a stream whose bytes the workload
     * chooses.
     */
    public ContainerStream attach(String id, boolean tty) throws IOException {
        String path = DockerPaths.container(id) + "/attach?stream=1&stdout=1&stderr=1&stdin=1";
        byte[] request = buildStreamRequest("POST", path);
        return ContainerStream.open(streamTransport(), request, timeoutMillis, true, tty);
    }

    /**
     * Tell a TTY container's pseudo-terminal its new geometry (the daemon delivers
     * SIGWINCH to the primary process). Refused by the daemon for a container that is
     * not running or was created without {@code Tty}.
     */
    public void resizeTty(String id, int cols, int rows) throws IOException {
        request("POST", DockerPaths.container(id) + "/resize?h=" + rows + "&w=" + cols, null);
    }

    /**
     * Follow a container's logs from {@code tail} lines back: history plus live frames,
     * chunked by the daemon, ending when the container stops (or the consumer closes).
     *
     * @param tail max trailing history lines, or {@code <= 0} for the full log
     */
    public ContainerStream followLogs(String id, int tail) throws IOException {
        String path = DockerPaths.container(id) + "/logs?follow=1&stdout=1&stderr=1"
            + (tail > 0 ? "&tail=" + tail : "");
        byte[] request = buildStreamRequest("GET", path);
        return ContainerStream.open(streamTransport(), request, timeoutMillis, false);
    }

    /**
     * The streaming lane of this client's transport -- a NAMED refusal when the
     * transport cannot stream, never a silent no-op (the capability-interface doctrine).
     */
    private DockerStreamTransport streamTransport() throws IOException {
        if (this.transport instanceof DockerStreamTransport streaming) {
            return streaming;
        }
        throw new IOException("Docker transport " + this.transport.getClass().getSimpleName()
            + " has no streaming lane; console/follow/archive endpoints are unavailable on it");
    }

    /**
     * A streaming request head: no {@code Connection: close} (the stream's lifetime is
     * the consumer's, and attach needs the write half alive), explicit
     * {@code Upgrade: tcp} so the daemon treats attach as the bidirectional stream it is.
     */
    private static byte[] buildStreamRequest(String method, String path) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Connection", "Upgrade");
        headers.put("Upgrade", "tcp");
        return Http11.head(method, path, "docker", headers);
    }

    /**
     * @return the host port Docker published for {@code containerPort}/tcp on the container
     * @throws IOException if the container did not publish that port
     */
    public int publishedPort(String containerId, int containerPort) throws IOException {
        Object networkSettings = inspectContainer(containerId).get("NetworkSettings");
        Object ports = networkSettings instanceof Map<?, ?> ns ? ns.get("Ports") : null;
        Object bindings = ports instanceof Map<?, ?> p ? p.get(containerPort + "/tcp") : null;
        if (bindings instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> binding) {
            Object hostPort = binding.get("HostPort");
            if (hostPort != null && !hostPort.toString().isBlank()) {
                try {
                    return Integer.parseInt(hostPort.toString());
                } catch (NumberFormatException e) {
                    throw new IOException("Bad published port '" + hostPort + "'");
                }
            }
        }
        throw new IOException("Container did not publish port " + containerPort);
    }

    // -----------------------------------------------------------------------
    // Archive lane (tars built and read IN JAVA; see util.Tar for why)
    // -----------------------------------------------------------------------

    /** Writes the entries of one pushed archive; the lane adds the end marker. */
    public interface ArchiveContent {
        void writeTo(Tar.@NonNull Writer writer) throws IOException;
    }

    /**
     * Tar {@code hostDir} and extract it into {@code targetDir} inside the container
     * ({@code PUT /containers/{id}/archive}); {@code targetDir} must already exist. Used to
     * push a file (e.g. a dump to restore) into a running container.
     *
     * AIDEV-NOTE: the archive keeps the {@code ./} root entry {@code tar -C dir -cf - .}
     * always produced, and the daemon applies its mode and owner to {@code targetDir}. That
     * is the shape this lane has always had; a caller that must not re-own an existing
     * directory uses {@link #putArchiveFiles} instead.
     *
     * @param ownerships how each entry's owner and mode are written: as on disk, or as a source tree
     */
    public void putArchiveFromDirectory(String containerId, String targetDir, Path hostDir,
                                        Tar.Ownerships ownerships) throws IOException {
        putArchive(containerId, targetDir, ownerships, writer -> {
            writer.addDirectoryHeader(hostDir, "./");
            for (Path child : childrenOf(hostDir)) {
                writer.add(child, "./" + child.getFileName());
            }
        });
    }

    /**
     * Like {@link #putArchiveFromDirectory}, but the tar names ONLY the given files: no
     * directory entries, so extraction never re-owns or re-modes an EXISTING container
     * directory (chowning a non-root image's writable volume root to root:root is how a
     * staged config file used to brick the workload). Missing parents are still created
     * by the daemon (root-owned 0755).
     *
     * @param relativeFiles names relative to {@code hostDir}; each is DATA in a tar header,
     *                      never an argument, and one that is absolute or climbs out of
     *                      {@code hostDir} is refused
     */
    public void putArchiveFiles(String containerId, String targetDir, Path hostDir,
                                List<String> relativeFiles) throws IOException {
        putArchiveFiles(containerId, targetDir, hostDir, relativeFiles, null);
    }

    /**
     * {@link #putArchiveFiles(String, String, Path, List)} with every entry owned by {@code owner}, which the daemon
     * applies as it extracts them.
     *
     * @param owner the owner the files land with, null for their host files' own
     */
    public void putArchiveFiles(String containerId, String targetDir, Path hostDir,
                                List<String> relativeFiles, Tar.@Nullable Owner owner) throws IOException {
        List<String> names = new ArrayList<>();
        for (String relative : relativeFiles) {
            names.add(entryNameOf(relative));
        }
        putArchive(containerId, targetDir, Tar.Ownerships.AS_ON_DISK, owner, writer -> {
            for (String name : names) {
                writer.add(hostDir.resolve(name), name);
            }
        });
    }

    /**
     * {@link #putArchiveFiles} for ONE host file stored under another name: the tar entry is
     * {@code name}, its bytes stream from {@code source} wherever that file lives, so a
     * spooled upload lands without being copied to a staging directory first.
     *
     * @param name  a plain relative entry name, refused like any {@link #putArchiveFiles} name
     * @param owner the owner the file lands with, null for its host file's own
     */
    public void putArchiveFile(String containerId, String targetDir, Path source, String name,
                               Tar.@Nullable Owner owner) throws IOException {
        String entry = entryNameOf(name);
        putArchive(containerId, targetDir, Tar.Ownerships.AS_ON_DISK, owner, writer -> writer.add(source, entry));
    }

    /**
     * {@link #putArchiveFile} from a stream of exactly {@code size} bytes with the permission bits {@code mode}, its
     * entry produced straight onto the wire.
     *
     * @throws IOException when {@code body} holds fewer than {@code size} bytes
     */
    public void putArchiveStream(String containerId, String targetDir, InputStream body, long size, int mode,
                                 String name, Tar.@Nullable Owner owner) throws IOException {
        String entry = entryNameOf(name);
        putArchive(containerId, targetDir, Tar.Ownerships.AS_ON_DISK, owner,
            writer -> writer.addFile(entry, size, mode, Now.instant().getEpochSecond(), body));
    }

    /**
     * Extracts the entries {@code content} writes at {@code targetDir}, every one owned by {@code owner}, the tar
     * produced straight onto the wire: an archive being unpacked, whose entries the caller judged already.
     *
     * AIDEV-NOTE: {@code noOverwriteDirNonDir}: an entry that would replace an existing folder with a file or a link
     * (or a file with a folder) fails the extraction instead of deleting what was there, as tar would.
     *
     * @param owner the owner the entries land with, null for root
     */
    public void putArchiveEntries(String containerId, String targetDir, Tar.@Nullable Owner owner,
                                  ArchiveContent content) throws IOException {
        putArchiveAt(archivePath(containerId, targetDir) + "&noOverwriteDirNonDir=true", Tar.Ownerships.AS_ON_DISK,
            owner, content);
    }

    /**
     * {@link #putArchiveEntries} with every entry owned by the user the container runs as, which the daemon resolves
     * from the container's own user database ({@code copyUIDGID}), a user given by name included; a folder the
     * entries need that is not there the daemon makes as root's 0755.
     *
     * AIDEV-NOTE: measured on Daystrom (Docker 29.7.1, 2026-12-07): a file of a root-owned header lands as 1000:1000 in
     * a container made with user 1000:1000, as 65534:65534 under user nobody, as 0:0 with no user, created or running.
     */
    public void putArchiveEntriesAsRunUser(String containerId, String targetDir, ArchiveContent content)
            throws IOException {
        putArchiveAt(archivePath(containerId, targetDir) + "&noOverwriteDirNonDir=true&copyUIDGID=1",
            Tar.Ownerships.AS_ON_DISK, null, content);
    }

    /**
     * Like {@link #putArchiveFromDirectory}/{@link #putArchiveFiles}, but for a
     * {@code targetDir} that need NOT exist in the image: the tar is extracted at
     * {@code /} with every entry prefixed by the target path, so the daemon creates the
     * directory itself. Symlink targets are deliberately NOT rewritten (a relative link
     * inside the pushed tree must keep resolving inside it).
     *
     * @param files the entries to include relative to {@code hostDir}, or null for the
     *              whole directory
     * @param leftOut names of {@code hostDir}'s own children the whole directory is sent without (unread with
     *                {@code files})
     * @param ownerships how each entry's owner and mode are written: as on disk, or as a source tree
     */
    public void putArchiveCreating(String containerId, String targetDir, Path hostDir,
                                   List<String> files, Set<String> leftOut, Tar.Ownerships ownerships)
            throws IOException {
        String prefix = entryPrefixOf(targetDir);
        List<String> names = new ArrayList<>();
        if (files != null) {
            for (String relative : files) {
                names.add(entryNameOf(relative));
            }
        }
        putArchive(containerId, "/", ownerships, writer -> {
            if (files == null) {
                writer.addDirectoryHeader(hostDir, prefix.isEmpty() ? "./" : prefix + "/");
                for (Path child : childrenOf(hostDir)) {
                    if (leftOut.contains(child.getFileName().toString())) {
                        continue;
                    }
                    writer.add(child, (prefix.isEmpty() ? "./" : prefix + "/") + child.getFileName());
                }
                return;
            }
            for (String name : names) {
                writer.add(hostDir.resolve(name), prefix.isEmpty() ? name : prefix + "/" + name);
            }
        });
    }

    /** One archive PUT whose tar is produced straight onto the wire. */
    private void putArchive(String containerId, String targetDir, Tar.Ownerships ownerships,
                            ArchiveContent content) throws IOException {
        putArchive(containerId, targetDir, ownerships, null, content);
    }

    /** {@link #putArchive(String, String, Tar.Ownerships, ArchiveContent)} with every entry owned by {@code owner}. */
    private void putArchive(String containerId, String targetDir, Tar.Ownerships ownerships,
                            Tar.@Nullable Owner owner, ArchiveContent content) throws IOException {
        putArchiveAt(archivePath(containerId, targetDir), ownerships, owner, content);
    }

    /**
     * One archive PUT to the daemon's archive URL, its tar produced straight onto the wire.
     *
     * AIDEV-NOTE: bounded by a STALL of the client's own timeout, never LONG_OP: the daemon extracts as it reads, so
     * an archive of any size keeps bytes moving, and one that stops answering is a stuck daemon to refuse in time.
     */
    private void putArchiveAt(String archiveUrl, Tar.Ownerships ownerships, Tar.@Nullable Owner owner,
                              ArchiveContent content) throws IOException {
        DockerWire.upload(streamTransport(), timeoutMillis, timeoutMillis, "PUT", archiveUrl,
            "application/x-tar", out -> {
                Tar.Writer writer = new Tar.Writer(out, ownerships, owner);
                content.writeTo(writer);
                writer.finish();
            }, DockerWire.MAX_ERROR_BODY);
    }

    private static String archivePath(String containerId, String path) {
        return DockerPaths.container(containerId) + "/archive?path=" + enc(path);
    }

    /** A validated relative entry name: no absolute path, no {@code .}/{@code ..}/empty segment. */
    private static String entryNameOf(String relative) throws IOException {
        if (relative.isEmpty() || relative.startsWith("/")) {
            throw new IOException("Refusing archive entry '" + relative + "': not a relative path");
        }
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IOException("Refusing archive entry '" + relative
                    + "': it is not a plain relative path");
            }
        }
        return relative;
    }

    /** {@code /a/b/} -> {@code a/b}; the root itself is the empty prefix. */
    private static String entryPrefixOf(String targetDir) throws IOException {
        String trimmed = targetDir;
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? "" : entryNameOf(trimmed);
    }

    private static List<Path> childrenOf(Path directory) throws IOException {
        try (Stream<Path> listing = Files.list(directory)) {
            return listing.sorted().toList();
        }
    }

    /**
     * Download a directory from a container ({@code GET /containers/{id}/archive}) as a raw
     * tar, STREAMED to {@code outFile} (never buffered through the heap). Works on stopped
     * containers -- the volume-snapshot mechanism's read primitive. The tar's entries are
     * rooted at the directory's basename (Docker's envelope), which {@link #putArchiveTar}
     * relies on for the restore side.
     *
     * @param maxBytes cap enforced DURING the read; breaching it throws
     *                 {@link Http11.BodyCapExceededException} and deletes the partial file
     * @return the number of bytes written to {@code outFile}
     */
    public long getArchiveTar(String containerId, String path, Path outFile, long maxBytes)
            throws IOException {
        return streamResponseToFile(archivePath(containerId, path), outFile, maxBytes);
    }

    /**
     * {@link #getArchiveTar} handed to {@code reading} as it streams off the wire: no spool, no heap copy, its pace the
     * reader's, so only a stall of {@link #LONG_OP_TIMEOUT_MS} ends it however large the tree.
     *
     * @param maxBytes cap enforced DURING the read; breaching it throws {@link Http11.BodyCapExceededException}
     */
    public <T> T readArchiveTar(String containerId, String path, long maxBytes, @NonNull StreamRead<T> reading)
            throws IOException {
        return DockerWire.read(streamTransport(), timeoutMillis, LONG_OP_TIMEOUT_MS, archivePath(containerId, path),
            maxBytes, reading);
    }

    /**
     * Upload a raw tar into a container ({@code PUT /containers/{id}/archive}), extracting
     * it at {@code targetDir} (which must exist). Works on stopped containers -- the
     * volume-snapshot mechanism's write primitive. Extraction MERGES into the target; a
     * faithful restore must therefore write into freshly recreated volumes, never over
     * live contents. The tar STREAMS from disk.
     */
    public void putArchiveTar(String containerId, String targetDir, Path tarFile) throws IOException {
        DockerWire.upload(streamTransport(), timeoutMillis, timeoutMillis, "PUT",
            archivePath(containerId, targetDir), "application/x-tar",
            out -> Files.copy(tarFile, out), DockerWire.MAX_ERROR_BODY);
    }

    /** {@link #putArchiveTar} of a tar read off {@code tar} as it arrives (another container's archive), never spooled. */
    public void putArchiveStream(String containerId, String targetDir, InputStream tar) throws IOException {
        DockerWire.upload(streamTransport(), timeoutMillis, timeoutMillis, "PUT",
            archivePath(containerId, targetDir), "application/x-tar",
            tar::transferTo, DockerWire.MAX_ERROR_BODY);
    }

    /**
     * Download a single file from a container ({@code GET /containers/{id}/archive}) and return
     * its raw bytes, unwrapping Docker's tar envelope. Binary-safe. {@code path} must point at
     * a single REGULAR file. Small-payload convenience over {@link #getArchiveFileTo};
     * anything dump-sized goes to a file, never through here.
     *
     * @param maxBytes cap on the FILE, enforced during the read (the transfer is allowed the
     *                 tar envelope on top, {@link Tar#transferCapForSingleFile}): over-size
     *                 throws and yields nothing, so a truncated read can never pass for the file. The
     *                 parameter is required deliberately -- an unbounded archive read against
     *                 a data-dependent endpoint is an OOM waiting for the right file.
     * @throws IOException when the archive's one entry is a symlink, hard link, directory
     *         or device: see {@link Tar} for why that is a refusal and never a read
     */
    public byte[] getArchiveFile(String containerId, String path, long maxBytes) throws IOException {
        return readArchiveFile(containerId, path, maxBytes, InputStream::readAllBytes);
    }

    /**
     * {@link #getArchiveFile} STREAMED to {@code outFile}: the tar body goes socket-to-disk
     * and the single file is read out of it as it arrives, so neither controller heap nor a
     * second spool copy ever holds the payload -- the lane database dumps ride
     * ({@code ManagedDatabase.backupToFile}).
     *
     * AIDEV-NOTE: the tar is PARSED here, never unpacked with a system tool: its one entry
     * must be a REGULAR file. A container that planted a symlink where the dump or build
     * output was expected used to make this lane read whatever host file the link named
     * (the controller's database, its TLS keys) into {@code outFile}.
     *
     * @param maxBytes cap on the FILE, enforced DURING the read (the transfer is allowed the
     *                 tar envelope on top); breaching it throws
     *                 {@link Http11.BodyCapExceededException} and leaves no partial
     *                 {@code outFile}
     * @return the extracted file's size in bytes
     */
    public long getArchiveFileTo(String containerId, String path, Path outFile, long maxBytes)
            throws IOException {
        return DockerWire.read(streamTransport(), timeoutMillis, LONG_OP_TIMEOUT_MS, archivePath(containerId, path),
            Tar.transferCapForSingleFile(maxBytes), body -> Tar.readSingleFile(body, outFile, maxBytes));
    }

    /**
     * One regular file of a container ({@code GET /containers/{id}/archive}) handed to {@code reading} as it streams
     * off the wire: no spool, no heap copy, its pace the reader's, so only a stall of {@link #LONG_OP_TIMEOUT_MS} ends
     * it however large the file.
     *
     * @param maxBytes cap on the FILE, enforced during the read
     * @throws IOException as {@link #getArchiveFile} refuses a link, a directory or anything else
     */
    public <T> T readArchiveFile(String containerId, String path, long maxBytes, @NonNull StreamRead<T> reading)
            throws IOException {
        return DockerWire.read(streamTransport(), timeoutMillis, LONG_OP_TIMEOUT_MS, archivePath(containerId, path),
            Tar.transferCapForSingleFile(maxBytes), body -> Tar.readSingleFile(body, maxBytes, reading));
    }

    /**
     * Stream one GET response's body straight to {@code outFile} over the transport's
     * streaming lane, with the cap enforced on the wire; see
     * {@link DockerWire#downloadToFile}. Only a stall of {@link #LONG_OP_TIMEOUT_MS} ends it, however long the body
     * keeps moving.
     */
    private long streamResponseToFile(String path, Path outFile, long maxBytes)
            throws IOException {
        return DockerWire.downloadToFile(streamTransport(), timeoutMillis, LONG_OP_TIMEOUT_MS,
            path, outFile, maxBytes);
    }

    /**
     * lstat one container path ({@code HEAD /containers/{id}/archive}), decoded from the
     * daemon's {@code X-Docker-Container-Path-Stat} header. LSTAT, not stat: a symlink is
     * reported AS a symlink with its target, which is what the file manager's containment
     * walk needs to see BEFORE the daemon resolves through it.
     *
     * AIDEV-NOTE: the daemon resolves the path inside the CONTAINER's rootfs scope, so an
     * absolute link target names a container path, never a host one -- but it does NOT
     * confine to any volume, and it reports the RESULT of resolving an intermediate
     * symlink as an ordinary file. Containment above this call is not optional.
     *
     * @throws FileNotFoundException when the path does not exist
     */
    public PathStat statArchivePath(String containerId, String path) throws IOException {
        Http11.Raw response;
        try {
            // A HEAD answer's Content-Length describes the GET it mirrors, never a body.
            response = parseHttpRaw(transport.roundTrip(buildRequest("HEAD",
                archivePath(containerId, path), null, null, null), timeoutMillis), true);
        } catch (ApiException e) {
            if (e.status() == 404) {
                throw new FileNotFoundException(
                    "No such path in container " + containerId + ": " + path);
            }
            throw e;
        }
        String encoded = response.header("X-Docker-Container-Path-Stat");
        if (encoded == null || encoded.isEmpty()) {
            throw new IOException("Docker returned no path stat for " + path);
        }
        Object parsed = parseJson(new String(
            Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8));
        if (!(parsed instanceof Map<?, ?> stat)) {
            throw new IOException("Docker returned an unreadable path stat for " + path);
        }
        long mode = stat.get("mode") instanceof Number number ? number.longValue() : 0;
        long size = stat.get("size") instanceof Number number ? number.longValue() : 0;
        String linkTarget = stat.get("linkTarget") instanceof String target ? target : "";
        return new PathStat(String.valueOf(stat.get("name")), mode, size, linkTarget,
            String.valueOf(stat.get("mtime")));
    }

    /**
     * One lstat as Docker reports it. {@code mode} carries GO's {@code os.FileMode} bits,
     * not POSIX ones: the type lives in the HIGH bits (bit 31 directory, bit 27 symlink)
     * and only the low 9 bits are permissions.
     */
    public record PathStat(String name, long mode, long size, String linkTarget, String mtime) {

        private static final long GO_MODE_DIR = 1L << 31;
        private static final long GO_MODE_SYMLINK = 1L << 27;
        /** Every non-permission bit Go sets; anything left is "some other kind of node". */
        private static final long GO_MODE_TYPE_MASK = 0xFFFFFE00L;

        public boolean isDirectory() {
            return (this.mode & GO_MODE_DIR) != 0;
        }

        public boolean isSymlink() {
            return (this.mode & GO_MODE_SYMLINK) != 0;
        }

        /** A plain file: no type bit at all is set. */
        public boolean isRegularFile() {
            return (this.mode & GO_MODE_TYPE_MASK) == 0;
        }

        /** The permission bits as a 4-digit octal string, e.g. {@code 0644}. */
        public String permissions() {
            return PermissionBits.octal(this.mode);
        }

        /**
         * @return the modification time in epoch seconds, 0 when the daemon sent none it spells as RFC 3339 (Go's
         *         {@code time.Time}, nanoseconds and an offset or Z)
         */
        public long modifiedEpochSeconds() {
            try {
                return this.mtime == null ? 0 : Math.max(0, OffsetDateTime.parse(this.mtime).toEpochSecond());
            } catch (DateTimeParseException unreadable) {
                return 0;
            }
        }
    }

    /**
     * Follow a container's resource stats: one JSON sample per interval, chunked by the
     * daemon, ending when the container stops (or the consumer closes). The
     * {@link #followLogs} sibling on the streaming transport.
     */
    public ContainerStream followStats(String id) throws IOException {
        byte[] request = buildStreamRequest("GET", DockerPaths.container(id) + "/stats?stream=1");
        return ContainerStream.open(streamTransport(), request, timeoutMillis, false);
    }

    // -----------------------------------------------------------------------
    // HTTP/1.1 over the transport (unix socket or process stdio)
    // -----------------------------------------------------------------------

    private record Response(int status, String body) {}

    private Response get(String path) throws IOException {
        return request("GET", path, null, null, timeoutMillis);
    }

    private Response request(String method, String path, String jsonBody) throws IOException {
        byte[] body = jsonBody == null ? null : jsonBody.getBytes(StandardCharsets.UTF_8);
        return request(method, path, body, jsonBody == null ? null : "application/json", timeoutMillis);
    }

    private Response request(String method, String path, byte[] body, String contentType, long timeoutMs)
            throws IOException {
        Http11.Raw response = exchange(method, path, body, contentType, timeoutMs);
        return new Response(response.status(), new String(response.body(), StandardCharsets.UTF_8));
    }

    // Performs the HTTP exchange via the transport and returns the byte-accurate body, so binary
    // endpoints (multiplexed log/exec streams, archive downloads) aren't corrupted by a UTF-8 decode.
    private Http11.Raw exchange(String method, String path, byte[] body, String contentType, long timeoutMs)
            throws IOException {
        return exchange(method, path, body, contentType, null, timeoutMs);
    }

    private Http11.Raw exchange(String method, String path, byte[] body, String contentType,
                                 Map<String, String> extraHeaders, long timeoutMs) throws IOException {
        return parseHttpRaw(transport.roundTrip(
            buildRequest(method, path, body, contentType, extraHeaders), timeoutMs));
    }

    // The wire framing lives in the shared Http11 codec; only the Docker-specific
    // status POLICY (304-is-success, ApiException) stays here.
    private static byte[] buildRequest(String method, String path, byte[] body, String contentType,
                                       Map<String, String> extraHeaders) {
        return Http11.request(method, path, "docker", body, contentType, extraHeaders);
    }

    // Framing is the shared Http11 codec; this applies Docker's status policy: 2xx is
    // success, and 304 ("not modified") is the daemon's idempotent answer for
    // start/stop when the container is already in the requested state.
    private static Http11.Raw parseHttpRaw(byte[] raw) throws IOException {
        return parseHttpRaw(raw, false);
    }

    /** @param bodilessRequest the request was a HEAD, whose Content-Length describes no body */
    private static Http11.Raw parseHttpRaw(byte[] raw, boolean bodilessRequest) throws IOException {
        Http11.Raw parsed = Http11.parse(raw, DockerWire.PEER, bodilessRequest);
        int status = parsed.status();
        if ((status < 200 || status >= 300) && status != 304) {
            throw new ApiException(status, "Docker API returned HTTP " + status + ": "
                + new String(parsed.body(), StandardCharsets.UTF_8).trim());
        }
        return parsed;
    }

    private interface FrameConsumer {
        void accept(int streamType, byte[] buffer, int offset, int length);
    }

    // AIDEV-NOTE: Docker multiplexes stdout/stderr over one stream for non-TTY containers:
    // each frame is an 8-byte header [streamType, 0,0,0, size(4, big-endian)] then `size`
    // payload bytes (streamType 1=stdout, 2=stderr). TTY containers send a raw unframed
    // stream; unframed or truncated data is delivered as a single stdout slice.
    private static void walkFrames(byte[] data, FrameConsumer consumer) {
        int pos = 0;
        while (pos + 8 <= data.length) {
            int streamType = data[pos] & 0xFF;
            if (streamType > 2 || data[pos + 1] != 0 || data[pos + 2] != 0 || data[pos + 3] != 0) {
                consumer.accept(1, data, pos, data.length - pos);   // unframed (TTY) -> stdout
                return;
            }
            int size = ((data[pos + 4] & 0xFF) << 24) | ((data[pos + 5] & 0xFF) << 16)
                     | ((data[pos + 6] & 0xFF) << 8) | (data[pos + 7] & 0xFF);
            pos += 8;
            if (size < 0 || pos + size > data.length) {
                consumer.accept(1, data, pos, data.length - pos);   // truncated -> stdout
                return;
            }
            consumer.accept(streamType, data, pos, size);
            pos += size;
        }
    }

    // stdout and stderr concatenated in arrival order, like `docker logs`.
    private static String demuxStream(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        walkFrames(data, (type, buffer, offset, length) -> out.write(buffer, offset, length));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Object parseJson(String json) {
        return new Dry().parse(json);
    }

    /**
     * The pull/build endpoints stream NDJSON progress and return HTTP 200 even on failure. Parse the
     * stream line-by-line and throw if any status object carries an {@code error} field. A substring
     * scan for {@code "error":} is fragile -- a benign progress line can contain that text.
     */
    private static void throwIfStreamError(String body, String what) throws IOException {
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.charAt(0) != '{') {
                continue;
            }
            Object parsed;
            try {
                parsed = parseJson(trimmed);
            } catch (RuntimeException notJson) {
                // A line we can't parse as a single JSON object (e.g. concatenated objects). Don't
                // silently skip it -- if it structurally carries an error field, surface it rather
                // than risk a silent partial pull/build.
                if (trimmed.matches(".*\"error\"\\s*:.*")) {
                    throw new IOException(what + " failed -- " + trimmed);
                }
                continue;
            }
            if (parsed instanceof Map<?, ?> obj && obj.get("error") != null) {
                throw new IOException(what + " failed -- " + obj.get("error"));
            }
        }
    }

    private static String enc(String value) {
        return DockerPaths.query(value);
    }

    /** Encode a Map/List/String/Number/Boolean/null tree as plain JSON for request bodies. */
    public static String toJson(Object value) {
        return Json.stringify(value);
    }
}
