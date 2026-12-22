package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * Minimal Incus REST client over an {@link IncusTransport}. Incus wraps every answer
 * in an envelope ({@code sync} / {@code async} / {@code error}); long operations are
 * ASYNC -- the POST returns an operation and {@link #waitOperation} collects its real
 * outcome -- and the streaming endpoints are WEBSOCKETS reached through
 * {@link #operationWebSocket}. Driver #2's wire shape, deliberately nothing like
 * DockerClient's.
 */
public class IncusClient {

    /** Default per-request deadline. */
    public static final long DEFAULT_TIMEOUT_MS = 30_000;

    /** Deadline for operations that legitimately download images. */
    public static final long LONG_OP_TIMEOUT_MS = 600_000;

    /**
     * A refusal from a REACHED Incus daemon, carrying the HTTP-shaped error code so
     * callers can tell "absent" (404, an observed fact) from "could not ask" (a plain
     * IOException) -- the same distinction DockerClient.ApiException carries.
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

        /**
         * The daemon refused a CREATE because the resource is already there -- the
         * lost half of a create/create race, not a failure of intent.
         *
         * AIDEV-NOTE: the status differs per object, measured on Incus 7.3 (Daystrom, 2026-12-04): an instance create
         * or copy onto a taken name answers error_code 500 "Instance "X" already exists", a custom volume copy 409
         * "Volume by that name already exists", the ACL and profile creates this was first written for 400; a failed
         * operation reads as 500 too. The words are what all of them share.
         */
        public boolean isAlreadyExists() {
            return (this.status == 400 || this.status == 409 || this.status == 500)
                && String.valueOf(getMessage()).contains("already exists");
        }

        /**
         * The daemon refused a conditional write: the object changed since the ETag the
         * write carried was read. Re-read and re-apply; never retry the same body blindly.
         */
        public boolean isPreconditionFailed() {
            return this.status == 412;
        }

        /**
         * The daemon refused a call on an instance because an operation of its own holds that instance.
         *
         * AIDEV-NOTE: only the words tell it, measured on Incus 7.3 (daystrom 2026-12-04): the refusal arrives as a
         * FAILED operation (status_code 400, read here as 500 like every failed operation) whose {@code err} alone
         * says "Failed to create instance restore operation: Instance is busy running a "start" operation" (or
         * "stop"), once "In use"; meanwhile {@code /1.0/instances/<name>/state} already reads Stopped (102) and no
         * list of {@code /1.0/operations} names the lock, so neither a state poll nor an operation wait can tell it.
         */
        public boolean isBusy() {
            String said = String.valueOf(getMessage());
            return this.status == 500 && !(this instanceof StillRunning)
                && (said.contains("Instance is busy running") || said.endsWith(": In use"));
        }

        /**
         * The daemon took a definition write up and failed starting one of the devices it writes, after it had
         * stopped the devices the write drops or changes: those stay down, though the definition is kept.
         *
         * AIDEV-NOTE: only the words tell it, measured on Incus 7.3 (daystrom 2026-12-06): a PUT dropping one NAT
         * proxy and adding one whose connect address is not the instance's fails its operation (400, read here as
         * 500) with "Failed to start device ...", and the dropped proxy's dnat rules are gone; a PUT whose new device
         * does not validate fails its operation the same way with "Invalid devices: ...", and every proxy still
         * forwards. Any failure this does not name leaves nothing known down.
         */
        public boolean isDeviceStartFailure() {
            return this.status == 500 && !(this instanceof StillRunning)
                && String.valueOf(getMessage()).contains("Failed to start device");
        }
    }

    /**
     * The wait on an operation ran out while the daemon still runs it: no verdict yet, never a failure.
     *
     * AIDEV-NOTE: an {@link ApiException} with status 500 so every caller that read a timed-out wait as a refusal
     * keeps doing so; only a caller for whom "not answered yet" differs from "failed" (an import's create) tells them
     * apart.
     */
    public static final class StillRunning extends ApiException {

        StillRunning(String message) {
            super(500, message);
        }
    }

    /**
     * An object as read together with the {@code ETag} the daemon answered it with, the
     * token a conditional write sends back as {@code If-Match}.
     *
     * @param etag null when the daemon sent none (then the write is unconditional)
     */
    public record Versioned(@NonNull Map<String, Object> body, @Nullable String etag) {}

    private final @NonNull IncusTransport transport;

    public IncusClient(@NonNull IncusTransport transport) {
        this.transport = transport;
    }

    public @NonNull IncusTransport transport() {
        return this.transport;
    }

    /**
     * A client of the same daemon whose every request waits at most {@code timeoutMs}: for a read that must not hold
     * up a page when its daemon does not answer.
     *
     * AIDEV-NOTE: it only reads. An upload, a download or a websocket refuses by name, since a short deadline would
     * cut a stream off midway and leave the daemon holding half of it.
     */
    public @NonNull IncusClient capped(long timeoutMs) {
        return bounded(() -> timeoutMs);
    }

    /**
     * A client of the same daemon whose every request waits at most what is LEFT of {@code deadline} when it is sent,
     * so a run of calls (a read, a conditional write and its retries, the wait for its operation) ends within one
     * deadline instead of each taking a cap of its own; a stream refuses by name, as {@link #capped}'s does.
     */
    public @NonNull IncusClient until(Now.@NonNull Deadline deadline) {
        return bounded(() -> deadline.callBudget().toMillis());
    }

    /** @return a client of the same daemon whose every request waits at most what {@code cap} says as it is sent */
    private @NonNull IncusClient bounded(@NonNull LongSupplier cap) {
        IncusTransport inner = this.transport;
        return new IncusClient(new IncusTransport() {
            @Override
            public Http11.@NonNull Raw exchange(@NonNull String method, @NonNull String pathAndQuery,
                                                @Nullable String jsonBody, long requested) throws IOException {
                return inner.exchange(method, pathAndQuery, jsonBody, Math.min(requested, cap.getAsLong()));
            }

            @Override
            public Http11.@NonNull Raw exchange(@NonNull String method, @NonNull String pathAndQuery,
                                                @Nullable String jsonBody, @NonNull Map<String, String> headers,
                                                long requested) throws IOException {
                return inner.exchange(method, pathAndQuery, jsonBody, headers, Math.min(requested, cap.getAsLong()));
            }

            @Override
            public Http11.@NonNull Raw exchangeUpload(@NonNull String method, @NonNull String pathAndQuery,
                                                      @NonNull Path bodyFile, @NonNull String contentType,
                                                      @Nullable Map<String, String> extraHeaders, long requested)
                    throws IOException {
                throw new IOException("a capped Incus client of " + inner.describe() + " only reads");
            }

            @Override
            public Http11.@NonNull Raw exchangeDownload(@NonNull String method, @NonNull String pathAndQuery,
                                                        @NonNull Path destination, long maxBytes, long requested)
                    throws IOException {
                throw new IOException("a capped Incus client of " + inner.describe() + " only reads");
            }

            @Override
            public @NonNull IncusWebSocket openWebSocket(@NonNull String pathAndQuery, long connectTimeoutMs)
                    throws IOException {
                throw new IOException("a capped Incus client of " + inner.describe() + " only reads");
            }

            @Override
            public @NonNull String describe() {
                return inner.describe();
            }
        });
    }

    // -- daemon ---------------------------------------------------------------

    /** The {@code GET /1.0} payload: api_version, auth, environment (when trusted). */
    public @NonNull Map<String, Object> server() throws IOException {
        return syncMetadata("GET", "/1.0", null, DEFAULT_TIMEOUT_MS);
    }

    /** Whether the daemon trusts THIS client's identity ({@code auth: trusted}). */
    public boolean trusted() throws IOException {
        return "trusted".equals(server().get("auth"));
    }

    /**
     * Enroll this connection's client certificate using an operator-minted trust token
     * ({@code incus config trust add}); afterwards {@link #trusted()} must flip to true
     * -- the caller asserts that, never assumes it.
     */
    public void enrollWithToken(@NonNull String token) throws IOException {
        syncMetadata("POST", "/1.0/certificates",
            Json.stringify(Map.of("type", "client", "trust_token", token)),
            DEFAULT_TIMEOUT_MS);
    }

    /** Remove one trust store entry by its full fingerprint; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteCertificate(@NonNull String fingerprint) throws IOException {
        syncPayload("DELETE", "/1.0/certificates/" + fingerprint, null, DEFAULT_TIMEOUT_MS);
    }

    /** All storage pools (recursed). */
    public @NonNull List<Map<String, Object>> storagePools() throws IOException {
        return recursed("/1.0/storage-pools");
    }

    /** The host's resource inventory ({@code GET /1.0/resources}; trusted clients only). */
    public @NonNull Map<String, Object> resources() throws IOException {
        return syncMetadata("GET", "/1.0/resources", null, DEFAULT_TIMEOUT_MS);
    }

    /**
     * The host's CPU count and total memory as {@code GET /1.0/resources} reports them.
     *
     * @param cpus        null when the daemon reports no CPU total
     * @param memoryBytes null when the daemon reports no memory total
     */
    public record ResourceTotals(@Nullable Integer cpus, @Nullable Long memoryBytes) {

        /**
         * @return these totals under the Docker {@code /info} key spelling the host facts read ({@code NCPU},
         *         {@code MemTotal}), absent keys for absent totals
         */
        public @NonNull Map<String, Object> asInfo() {
            Map<String, Object> info = new LinkedHashMap<>();
            if (this.cpus != null) {
                info.put("NCPU", this.cpus);
            }
            if (this.memoryBytes != null) {
                info.put("MemTotal", this.memoryBytes);
            }
            return info;
        }
    }

    /** @return the host's CPU count and total memory, read from {@link #resources()} */
    public @NonNull ResourceTotals resourceTotals() throws IOException {
        Map<String, Object> resources = resources();
        Integer cpus = resources.get("cpu") instanceof Map<?, ?> cpu && cpu.get("total") instanceof Number total
            ? total.intValue() : null;
        Long memory = resources.get("memory") instanceof Map<?, ?> memoryMap
            && memoryMap.get("total") instanceof Number total ? total.longValue() : null;
        return new ResourceTotals(cpus, memory);
    }

    /**
     * Writes keys of the daemon's own configuration ({@code PATCH /1.0}); an empty value unsets its key.
     *
     * AIDEV-NOTE: a change of {@code storage.images_volume} or {@code storage.backups_volume} moves the store's files
     * inside this one synchronous call (measured on Incus 7.3, daystrom 2026-12-06: 4.9 GB in 20 s), hence the
     * caller's deadline.
     */
    public void updateServerConfig(@NonNull Map<String, Object> config, long timeoutMs) throws IOException {
        syncPayload("PATCH", "/1.0", Json.stringify(Map.of("config", config)), timeoutMs);
    }

    /** All instances of the default project, recursed to full objects. */
    public @NonNull List<Map<String, Object>> instances() throws IOException {
        return recursed("/1.0/instances");
    }

    /** All networks (recursed). */
    public @NonNull List<Map<String, Object>> networks() throws IOException {
        return recursed("/1.0/networks");
    }

    // -- images -----------------------------------------------------------------

    /**
     * The resolved fingerprint of one alias in the daemon's OWN image store, or null
     * when the alias does not exist there. Never resolves against a remote server --
     * the prepared-template lane is the one consumer, and a prepared image is by
     * definition already local.
     */
    public @Nullable String imageFingerprintForAlias(@NonNull String alias) throws IOException {
        Map<String, Object> metadata = metadataOrNull("/1.0/images/aliases/" + alias);
        Object target = metadata != null ? metadata.get("target") : null;
        return Texts.stringOrNull(target);
    }

    /** Whether the daemon's OWN image store holds the image of this fingerprint; never asks a remote server. */
    public boolean holdsImage(@NonNull String fingerprint) throws IOException {
        return metadataOrNull("/1.0/images/" + fingerprint) != null;
    }

    /**
     * Publish one STOPPED instance's current state as an image under {@code alias}
     * (the {@code incus publish} lane) and return the published fingerprint.
     *
     * The alias rides the create body, so a crash between image and alias cannot leave
     * an unaddressable image; an existing same-named alias is the daemon's own refusal,
     * verbatim -- never silently repointed.
     */
    public @NonNull String publishImage(@NonNull String instance, @NonNull String alias,
                                        @Nullable String description) throws IOException {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("type", "instance");
        source.put("name", instance);
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("source", source);
        definition.put("aliases", List.of(Map.of("name", alias,
            "description", description == null ? "" : description)));
        definition.put("compression_algorithm", "zstd");
        if (description != null && !description.isBlank()) {
            definition.put("properties", Map.of("description", description));
        }
        // Publishing squashes and compresses a whole rootfs; it takes minutes, not the
        // default deadline.
        waitOperation(asyncOperation("POST", "/1.0/images", Json.stringify(definition),
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
        String fingerprint = imageFingerprintForAlias(alias);
        if (fingerprint == null) {
            throw new IOException("Incus publish of '" + instance + "' completed but"
                + " alias '" + alias + "' does not resolve in the daemon's image store");
        }
        return fingerprint;
    }

    /**
     * Import one image from a composed upload ({@code POST /1.0/images}, a split image as multipart form data) and wait
     * for it; the image carries no alias and is named by the fingerprint returned.
     *
     * @param contentType the body's multipart type with its boundary
     * @throws IOException when the daemon refused the upload or the operation named no fingerprint
     */
    public @NonNull String importImage(IncusTransport.@NonNull UploadBody body, @NonNull String contentType,
                                       long timeoutMs) throws IOException {
        Map<String, Object> envelope = envelopeOf(this.transport.exchangeUpload("POST", "/1.0/images", body,
            contentType, Map.of(), timeoutMs));
        if (!(envelope.get("operation") instanceof String operation) || operation.isEmpty()) {
            throw new IOException("Incus image import answered no operation to wait on");
        }
        Map<String, Object> finished = waitOperation(operation, timeoutMs);
        String fingerprint = finished.get("metadata") instanceof Map<?, ?> metadata
            ? Texts.stringOrNull(metadata.get("fingerprint")) : null;
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IOException("Incus image import completed without naming the image's fingerprint");
        }
        return fingerprint;
    }

    /** Delete one image of the daemon's own store; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteImage(@NonNull String fingerprint) throws IOException {
        settleMaybeAsync("DELETE", "/1.0/images/" + fingerprint, null);
    }

    /** All images of the daemon's own store, recursed to full objects (their {@code properties} included). */
    public @NonNull List<Map<String, Object>> images() throws IOException {
        return recursed("/1.0/images");
    }

    /**
     * The descriptions of the operations still running on one instance, as the daemon lists them.
     *
     * AIDEV-NOTE: measured on Incus 7.3 (daystrom 2026-12-04): while a create unpacks, the instance already reads
     * as an ordinary stopped one ({@code status} Stopped, code 102), and only {@code /1.0/operations} tells it is
     * not made yet, as a running "Creating instance" whose {@code resources.instances} names it; a delete then is
     * refused with "Instance is busy running a "create" operation".
     */
    public @NonNull List<String> runningOperationsOn(@NonNull String instance) throws IOException {
        Map<String, Object> byStatus = syncMetadata("GET", "/1.0/operations?recursion=1", null, DEFAULT_TIMEOUT_MS);
        List<String> running = new ArrayList<>();
        String named = "/1.0/instances/" + instance;
        for (Object group : byStatus.values()) {
            if (!(group instanceof List<?> operations)) {
                continue;
            }
            for (Object entry : operations) {
                if (entry instanceof Map<?, ?> operation && "Running".equals(operation.get("status"))
                        && operation.get("resources") instanceof Map<?, ?> resources
                        && resources.get("instances") instanceof List<?> instances
                        && instances.stream().anyMatch(each -> named.equals(String.valueOf(each))
                            || String.valueOf(each).startsWith(named + "?"))) {
                    running.add(String.valueOf(operation.get("description")));
                }
            }
        }
        return running;
    }

    /**
     * Runs {@code call}, again while the daemon refuses it because the instance is busy with an operation of its own
     * ({@link ApiException#isBusy}).
     *
     * AIDEV-NOTE: measured on Incus 7.3 (daystrom 2026-12-04): a start whose init cannot run fails at once and the
     * daemon holds its own lock on the instance for about half a second; a snapshot restore asked in that moment is
     * refused, and only the refusal itself tells it.
     *
     * @throws IOException the call's own failure, or its busy refusal once {@code budget} has passed
     */
    public void whenIdle(@NonNull Duration budget, @NonNull Call call) throws IOException {
        Now.Deadline deadline = Now.deadline(budget);
        while (true) {
            try {
                call.run();
                return;
            } catch (ApiException refused) {
                if (!refused.isBusy() || deadline.passed()) {
                    throw refused;
                }
            }
            try {
                Pace.sleep(Duration.ofMillis(250));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for the server to finish its own operation",
                    interrupted);
            }
        }
    }

    /** One call to the daemon {@link #whenIdle} may run again. */
    @FunctionalInterface
    public interface Call {
        void run() throws IOException;
    }

    /**
     * Runs a read of one daemon object.
     *
     * @return false when the daemon answers that the object does not exist (404), true when the read succeeds
     * @throws IOException when the daemon cannot be asked or refuses otherwise: never folded into "absent"
     */
    public static boolean found(@NonNull Call read) throws IOException {
        try {
            read.run();
            return true;
        } catch (ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Runs a removal of one daemon object; an object the daemon answers is absent (404) is removed.
     *
     * @throws IOException when the daemon cannot be asked or refuses otherwise: the object is NOT gone
     */
    public static void removed(@NonNull Call removal) throws IOException {
        try {
            removal.run();
        } catch (ApiException e) {
            if (!e.isNotFound()) {
                throw e;
            }
        }
    }

    // -- instances ------------------------------------------------------------

    /** The instance's definition ({@code GET /1.0/instances/{name}}). */
    public @NonNull Map<String, Object> instance(@NonNull String name) throws IOException {
        return instance(name, DEFAULT_TIMEOUT_MS);
    }

    /** {@link #instance(String)} within {@code timeoutMs}, for a page that must not wait on an unreachable host. */
    public @NonNull Map<String, Object> instance(@NonNull String name, long timeoutMs) throws IOException {
        return syncMetadata("GET", "/1.0/instances/" + name, null, timeoutMs);
    }

    /** {@link #instance} together with its ETag, for a read-modify-write. */
    public @NonNull Versioned instanceVersioned(@NonNull String name) throws IOException {
        Http11.Raw raw = this.transport.exchange("GET", "/1.0/instances/" + name, null,
            DEFAULT_TIMEOUT_MS);
        Object metadata = envelopeOf(raw).get("metadata");
        if (!(metadata instanceof Map<?, ?> map)) {
            throw new IOException("Incus GET /1.0/instances/" + name
                + " answered non-object metadata: " + metadata);
        }
        return new Versioned(RawValues.map(map), raw.header("etag"));
    }

    /** The instance's live state ({@code GET /1.0/instances/{name}/state}). */
    public @NonNull Map<String, Object> instanceState(@NonNull String name) throws IOException {
        return instanceState(name, DEFAULT_TIMEOUT_MS);
    }

    /** {@link #instanceState(String)} within {@code timeoutMs}. */
    public @NonNull Map<String, Object> instanceState(@NonNull String name, long timeoutMs) throws IOException {
        return syncMetadata("GET", "/1.0/instances/" + name + "/state", null, timeoutMs);
    }

    /** The daemon's metrics in the Prometheus text format ({@code /1.0/metrics}), every instance of the project. */
    public @NonNull String metricsText() throws IOException {
        return rawText("/1.0/metrics");
    }

    /**
     * Create one instance and WAIT for the operation (image download included, hence
     * the long deadline).
     */
    public void createInstance(@NonNull Map<String, Object> definition) throws IOException {
        waitOperation(asyncOperation("POST", "/1.0/instances", Json.stringify(definition),
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /** {@link #createInstance(Map)} waiting up to {@code timeoutMs}: a create that unpacks a whole machine. */
    public void createInstance(@NonNull Map<String, Object> definition, long timeoutMs) throws IOException {
        waitOperation(asyncOperation("POST", "/1.0/instances", Json.stringify(definition),
            DEFAULT_TIMEOUT_MS), timeoutMs);
    }

    /**
     * Drive the instance's power state and wait for the outcome.
     *
     * @param action  {@code start} / {@code stop} / {@code restart}
     * @param timeout seconds the daemon gives a graceful transition; -1 = its default
     * @param force   kill after the timeout instead of failing the operation
     */
    public void changeState(@NonNull String name, @NonNull String action, int timeout,
                            boolean force) throws IOException {
        String operation = asyncOperation("PUT", "/1.0/instances/" + name + "/state",
            Json.stringify(Map.of("action", action, "timeout", timeout, "force", force)),
            DEFAULT_TIMEOUT_MS);
        // The wait outlives the daemon-side timeout so the OPERATION reports the verdict.
        waitOperation(operation, (Math.max(timeout, 0) + 60) * 1000L);
    }

    /** Delete one instance and wait; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteInstance(@NonNull String name) throws IOException {
        waitOperation(asyncOperation("DELETE", "/1.0/instances/" + name, null,
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /**
     * Copy one instance at the daemon and wait ({@code POST /1.0/instances}, source type copy, instance only).
     *
     * AIDEV-NOTE: measured on Incus 7.3: {@code config} is MERGED over the source's and each named device REPLACES the
     * source's device of that name wholesale; volatile keys (MAC, uuid) are minted fresh, and a running source keeps
     * running. A refresh onto an existing target replaces its root and its whole definition (volatile MAC included)
     * but keeps the target's own snapshots.
     *
     * @param refresh true copies onto the existing {@code target} instead of making it
     */
    public void copyInstance(@NonNull String source, @NonNull String target, boolean refresh,
                             @NonNull Map<String, Object> config, @NonNull Map<String, Object> devices)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", target);
        body.put("source", Map.of("type", "copy", "source", source, "instance_only", true, "refresh", refresh));
        if (!config.isEmpty()) {
            body.put("config", config);
        }
        if (!devices.isEmpty()) {
            body.put("devices", devices);
        }
        waitOperation(asyncOperation("POST", "/1.0/instances", Json.stringify(body), DEFAULT_TIMEOUT_MS),
            LONG_OP_TIMEOUT_MS);
    }

    /**
     * Start a console operation WITHOUT waiting (the operation runs for the console's
     * lifetime); the returned map is the operation object whose {@code metadata.fds}
     * carries the websocket secrets.
     */
    public @NonNull Map<String, Object> startConsole(@NonNull String name) throws IOException {
        Http11.Raw raw = this.transport.exchange("POST", "/1.0/instances/" + name + "/console",
            Json.stringify(Map.of("width", 120, "height", 30, "type", "console")),
            DEFAULT_TIMEOUT_MS);
        Map<String, Object> envelope = envelopeOf(raw);
        Object metadata = envelope.get("metadata");
        if (!(metadata instanceof Map<?, ?> operation)) {
            throw new IOException("console operation of '" + name + "' carried no metadata");
        }
        return RawValues.map(operation);
    }

    /**
     * Start a VGA (SPICE) console operation WITHOUT waiting; the returned operation's
     * {@code metadata.fds["0"]} secret is the ticket every SPICE channel websocket
     * links with. {@code force} preempts an existing session (a stale operation would
     * otherwise refuse a second attach).
     */
    public @NonNull Map<String, Object> startVgaConsole(@NonNull String name, boolean force)
            throws IOException {
        Http11.Raw raw = this.transport.exchange("POST", "/1.0/instances/" + name + "/console",
            Json.stringify(Map.of("width", 0, "height", 0, "type", "vga", "force", force)),
            DEFAULT_TIMEOUT_MS);
        Map<String, Object> envelope = envelopeOf(raw);
        Object metadata = envelope.get("metadata");
        if (!(metadata instanceof Map<?, ?> operation)) {
            throw new IOException("vga console operation of '" + name + "' carried no metadata");
        }
        return RawValues.map(operation);
    }

    /** The instance's console log ring buffer (plain text, NOT an envelope). */
    public @NonNull String consoleLog(@NonNull String name) throws IOException {
        Http11.Raw raw = this.transport.exchange("GET", "/1.0/instances/" + name + "/console",
            null, DEFAULT_TIMEOUT_MS);
        if (raw.status() >= 200 && raw.status() < 300) {
            String body = new String(raw.body(), StandardCharsets.UTF_8);
            // An envelope here means the daemon refused with JSON instead of the log.
            if (body.startsWith("{") && body.contains("\"type\"")) {
                envelopeOf(raw);
            }
            return body;
        }
        envelopeOf(raw);   // throws the typed refusal
        throw new IOException("unreachable");
    }

    /**
     * The last {@code maxBytes} of one of the instance's own log files ({@code GET /1.0/instances/<name>/logs/<file>}),
     * such as a virtual machine's {@code qemu.log}; its first line may be cut.
     *
     * AIDEV-NOTE: measured on Incus 7.3 (Daystrom, 2026-12-06): a VM whose emulator exits at start is refused only as
     * "Failed to run: forkqemu ... exit status 1"; the emulator's own reason is in {@code qemu.log}, which the next
     * start rewrites. The daemon answers a suffix {@code Range} with 206 (measured there too); a whole answer is cut to
     * its tail here as well.
     */
    public @NonNull String instanceLogTail(@NonNull String name, @NonNull String file, int maxBytes)
            throws IOException {
        return rawTail("/1.0/instances/" + name + "/logs/" + file, maxBytes);
    }

    /**
     * THE bounded read of a daemon log file: the last {@code maxBytes} of the file at {@code path}, asked with a suffix
     * {@code Range} and cut to that tail where the daemon answers whole; its first line may be cut.
     */
    private @NonNull String rawTail(@NonNull String path, int maxBytes) throws IOException {
        Http11.Raw raw = this.transport.exchange("GET", path, null, Map.of("Range", "bytes=-" + maxBytes),
            DEFAULT_TIMEOUT_MS);
        if (raw.status() < 200 || raw.status() >= 300) {
            envelopeOf(raw);   // throws the typed refusal
            throw new IOException("unreachable");
        }
        byte[] body = raw.body();
        int from = Math.max(0, body.length - maxBytes);
        return new String(body, from, body.length - from, StandardCharsets.UTF_8);
    }

    // -- exec -----------------------------------------------------------------

    /** One finished exec run: the process's exit code and its captured output. */
    public record ExecResult(int exitCode, @NonNull String output) {}

    /**
     * Run one command inside a RUNNING instance, wait for it, and collect the recorded
     * output (record-output mode: no websockets; the daemon writes stdout/stderr to
     * instance log files, which are read and then deleted here -- leaving them behind
     * would slowly fill the daemon's log directory).
     *
     * @param timeoutMs hard wall-clock cap on the wait; expiry throws while the daemon
     *                  side keeps running (the caller owns the container's fate)
     */
    public @NonNull ExecResult exec(@NonNull String name, @NonNull List<String> command,
                                    @NonNull Map<String, String> environment, long timeoutMs)
            throws IOException {
        return exec(name, command, environment, null, null, timeoutMs);
    }

    /**
     * {@link #exec(String, List, Map, long)} run as an explicit uid and/or in a directory.
     *
     * @param uid the numeric identity inside the instance, or null for root
     * @param cwd the working directory, or null for the instance's default
     */
    public @NonNull ExecResult exec(@NonNull String name, @NonNull List<String> command,
                                    @NonNull Map<String, String> environment,
                                    @Nullable Integer uid, @Nullable String cwd,
                                    long timeoutMs) throws IOException {
        return exec(name, command, environment, uid, cwd, timeoutMs, 0);
    }

    /**
     * {@link #exec(String, List, Map, long)} as root, keeping only the last {@code maxBytes} of each of its output and
     * error ({@link #rawTail}): a command whose output the caller only judges, so a guest cannot make it read a flood.
     */
    public @NonNull ExecResult execTail(@NonNull String name, @NonNull List<String> command,
                                        @NonNull Map<String, String> environment, long timeoutMs, int maxBytes)
            throws IOException {
        return exec(name, command, environment, null, null, timeoutMs, maxBytes);
    }

    /** @param maxBytes the tail of each output stream kept, 0 for all of it */
    private @NonNull ExecResult exec(@NonNull String name, @NonNull List<String> command,
                                     @NonNull Map<String, String> environment, @Nullable Integer uid,
                                     @Nullable String cwd, long timeoutMs, int maxBytes) throws IOException {
        Map<String, Object> request = execRequest(command, environment, uid, cwd);
        request.put("record-output", true);
        request.put("interactive", false);
        request.put("wait-for-websocket", false);
        String operation = asyncOperation("POST", "/1.0/instances/" + name + "/exec",
            Json.stringify(request), DEFAULT_TIMEOUT_MS);
        Map<String, Object> finished = execEnded(operation, timeoutMs);
        int exitCode = -1;
        StringBuilder output = new StringBuilder();
        if (finished.get("metadata") instanceof Map<?, ?> meta) {
            if (meta.get("return") instanceof Number code) {
                exitCode = code.intValue();
            }
            if (meta.get("output") instanceof Map<?, ?> files) {
                // Key "1" = stdout, "2" = stderr; TreeMap keeps that order stable. The
                // metadata's values are FULL API paths (logs/exec-output/... on current
                // daemons) and are used verbatim -- reconstructing them broke once.
                for (Object logPath : new TreeMap<>(RawValues.map(files)).values()) {
                    String path = String.valueOf(logPath);
                    try {
                        output.append(maxBytes > 0 ? rawTail(path, maxBytes) : rawText(path));
                    } finally {
                        try {
                            syncMetadata("DELETE", path, null, DEFAULT_TIMEOUT_MS);
                        } catch (IOException cleanupFailed) {
                            // the read succeeded or threw already; a leftover log file
                            // is a daemon-side crumb, not a run outcome
                        }
                    }
                }
            }
        }
        return new ExecResult(exitCode, output.toString());
    }

    /**
     * The body of an exec: its words and environment, run as {@code uid} in its own group, in {@code cwd}.
     *
     * AIDEV-NOTE: the group is always written beside the user: measured on daystrom 2026-12-07 (Incus 7.3), an exec
     * given {@code user} alone runs in group 0, root's. The daemon gives the process no supplementary groups (an
     * account in an extra group runs without it), and a {@code cwd} that does not exist runs the command in / without
     * a word.
     */
    private static @NonNull Map<String, Object> execRequest(@NonNull List<String> command,
                                                            @NonNull Map<String, String> environment,
                                                            @Nullable Integer uid, @Nullable String cwd) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("command", command);
        request.put("environment", environment);
        if (uid != null) {
            request.put("user", uid);
            request.put("group", uid);
        }
        if (cwd != null && !cwd.isBlank()) {
            request.put("cwd", cwd);
        }
        return request;
    }

    /**
     * Waits for an exec's operation to end and answers its final object, which carries the process's exit code as
     * {@code metadata.return}.
     *
     * AIDEV-NOTE: NOT waitOperation: the daemon marks an exec whose process exits 127 as a FAILED operation ("Command
     * not found", status 400) while metadata.return and the output files are all present; for exec, a carried return
     * code IS a completed run, whatever the operation's own verdict says.
     *
     * @throws ApiException when the operation ended without a return code and did not succeed
     */
    private @NonNull Map<String, Object> execEnded(@NonNull String operation, long timeoutMs) throws IOException {
        long seconds = Math.max(1, timeoutMs / 1000);
        Map<String, Object> finished = syncMetadata("GET",
            operation + "/wait?timeout=" + seconds, null, timeoutMs + 5000);
        boolean carriedReturn = finished.get("metadata") instanceof Map<?, ?> meta
            && meta.get("return") instanceof Number;
        Object statusCode = finished.get("status_code");
        if (!carriedReturn
                && (!(statusCode instanceof Number number) || number.intValue() != 200)) {
            Object err = finished.get("err");
            throw new ApiException(500, "Incus operation " + finished.get("description")
                + " " + finished.get("status")
                + (err != null && !String.valueOf(err).isEmpty() ? ": " + err : ""));
        }
        return finished;
    }

    /**
     * The exit code of an exec whose process ended: what {@link #startStreamedExec} started, once its output sockets
     * closed.
     *
     * @param operationPath {@code /1.0/operations/<id>}
     * @throws ApiException when the operation ended without a return code and did not succeed
     */
    public int execReturn(@NonNull String operationPath, long timeoutMs) throws IOException {
        Map<String, Object> finished = execEnded(operationPath, timeoutMs);
        return finished.get("metadata") instanceof Map<?, ?> meta && meta.get("return") instanceof Number code
            ? code.intValue() : -1;
    }

    /**
     * Start one NON-interactive exec WITHOUT waiting, its standard input, output and error each a websocket of its own
     * the daemon awaits before the program starts. The returned map is the operation object whose
     * {@code metadata.fds} carries the secrets of {@code "0"}, {@code "1"}, {@code "2"} and {@code "control"}.
     *
     * @param uid the numeric identity inside the instance, run in its own group; null for root
     * @param cwd the working directory, or null for the instance's default
     */
    public @NonNull Map<String, Object> startStreamedExec(@NonNull String name, @NonNull List<String> command,
                                                          @NonNull Map<String, String> environment,
                                                          @Nullable Integer uid, @Nullable String cwd)
            throws IOException {
        Map<String, Object> request = execRequest(command, environment, uid, cwd);
        request.put("interactive", false);
        request.put("wait-for-websocket", true);
        Http11.Raw raw = this.transport.exchange("POST", "/1.0/instances/" + name + "/exec",
            Json.stringify(request), DEFAULT_TIMEOUT_MS);
        Object metadata = envelopeOf(raw).get("metadata");
        if (!(metadata instanceof Map<?, ?> operation)) {
            throw new IOException("exec operation of '" + name + "' carried no metadata");
        }
        return RawValues.map(operation);
    }

    /** One raw-text API path's content (log files; plain text, NOT an envelope). */
    private @NonNull String rawText(@NonNull String path) throws IOException {
        Http11.Raw raw = this.transport.exchange("GET", path, null, DEFAULT_TIMEOUT_MS);
        if (raw.status() >= 200 && raw.status() < 300) {
            return new String(raw.body(), StandardCharsets.UTF_8);
        }
        envelopeOf(raw);   // throws the typed refusal
        throw new IOException("unreachable");
    }

    /**
     * Start one INTERACTIVE exec WITHOUT waiting: a command behind a pseudo-terminal of {@code cols} by {@code rows},
     * its data and control websockets awaited by the daemon before the program starts. The returned map is the
     * operation object whose {@code metadata.fds} carries the secrets of {@code "0"} (the terminal) and
     * {@code "control"} (resize and signals).
     *
     * @param uid the numeric identity inside the instance, or null for root
     * @param cwd the working directory, or null for the identity's default
     */
    public @NonNull Map<String, Object> startInteractiveExec(@NonNull String name, @NonNull List<String> command,
                                                             @NonNull Map<String, String> environment,
                                                             @Nullable Integer uid, @Nullable String cwd,
                                                             int cols, int rows) throws IOException {
        Map<String, Object> request = execRequest(command, environment, uid, cwd);
        request.put("interactive", true);
        request.put("wait-for-websocket", true);
        request.put("width", cols);
        request.put("height", rows);
        Http11.Raw raw = this.transport.exchange("POST", "/1.0/instances/" + name + "/exec",
            Json.stringify(request), DEFAULT_TIMEOUT_MS);
        Object metadata = envelopeOf(raw).get("metadata");
        if (!(metadata instanceof Map<?, ?> operation)) {
            throw new IOException("exec operation of '" + name + "' carried no metadata");
        }
        return RawValues.map(operation);
    }

    // -- files ----------------------------------------------------------------

    /**
     * One SFTP session onto the instance's own filesystem ({@code GET /1.0/instances/<name>/sftp}, switched to
     * {@code sftp}): a container's whether it runs or not, a virtual machine's through its agent.
     *
     * @throws ApiException carrying the daemon's refusal (a stopped virtual machine, an agent that does not answer)
     */
    public IncusTransport.@NonNull RawStream openSftp(@NonNull String name) throws IOException {
        return openSftp(name, DEFAULT_TIMEOUT_MS);
    }

    /** {@link #openSftp(String)} whose switch ends at {@code timeoutMs}. */
    public IncusTransport.@NonNull RawStream openSftp(@NonNull String name, long timeoutMs) throws IOException {
        IncusTransport.Upgrade upgrade = this.transport.openUpgraded("/1.0/instances/" + name + "/sftp", "sftp",
            timeoutMs);
        if (upgrade.stream() != null) {
            return upgrade.stream();
        }
        Http11.Raw refusal = upgrade.refusal();
        if (refusal != null) {
            envelopeOf(refusal);
            throw new ApiException(refusal.status(), "Incus refused the sftp switch of '" + name + "' with HTTP "
                + refusal.status());
        }
        throw new IOException("Incus answered the sftp switch of '" + name + "' with neither a stream nor a refusal");
    }

    /**
     * Delete one path inside the instance and, for a directory, everything below it, without following a link
     * ({@code DELETE .../files} with {@code X-Incus-Force}).
     */
    public void deleteFileTree(@NonNull String name, @NonNull String path) throws IOException {
        envelopeOf(this.transport.exchange("DELETE", "/1.0/instances/" + name + "/files?path="
            + URLEncoder.encode(path, StandardCharsets.UTF_8), null, Map.of("X-Incus-Force", "true"),
            DEFAULT_TIMEOUT_MS));
    }

    // -- snapshots (daemon-side, pool-resident: NOT backups) ------------------

    /** Create one named snapshot (running or stopped instance; crash-consistent). */
    public void createSnapshot(@NonNull String name, @NonNull String snapshot)
            throws IOException {
        waitOperation(asyncOperation("POST", "/1.0/instances/" + name + "/snapshots",
            Json.stringify(Map.of("name", snapshot, "stateful", false)),
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /** The snapshot object; 404 surfaces as {@link ApiException#isNotFound}. */
    public @NonNull Map<String, Object> snapshot(@NonNull String name,
                                                 @NonNull String snapshot) throws IOException {
        return syncMetadata("GET", "/1.0/instances/" + name + "/snapshots/" + snapshot,
            null, DEFAULT_TIMEOUT_MS);
    }

    /** @return the names of the instance's snapshots */
    public @NonNull List<String> snapshotNames(@NonNull String name) throws IOException {
        List<String> names = new ArrayList<>();
        for (Object entry : listOf(syncPayload("GET", "/1.0/instances/" + name + "/snapshots", null,
                DEFAULT_TIMEOUT_MS))) {
            String url = String.valueOf(entry);
            names.add(URLDecoder.decode(url.substring(url.lastIndexOf('/') + 1), StandardCharsets.UTF_8));
        }
        return names;
    }

    /** Roll the instance back to the named snapshot (same PUT endpoint as update). */
    public void restoreSnapshot(@NonNull String name, @NonNull String snapshot)
            throws IOException {
        waitOperation(asyncOperation("PUT", "/1.0/instances/" + name,
            Json.stringify(Map.of("restore", snapshot)), DEFAULT_TIMEOUT_MS),
            LONG_OP_TIMEOUT_MS);
    }

    /** Delete one snapshot; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteSnapshot(@NonNull String name, @NonNull String snapshot)
            throws IOException {
        waitOperation(asyncOperation("DELETE",
            "/1.0/instances/" + name + "/snapshots/" + snapshot, null,
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /** Whether {@code path} exists inside the instance ({@code HEAD .../files}); a stopped container answers too. */
    public boolean fileExists(@NonNull String name, @NonNull String path) throws IOException {
        Http11.Raw raw = this.transport.exchange("HEAD", filePath(name, path), null, DEFAULT_TIMEOUT_MS);
        if (raw.status() == 404) {
            return false;
        }
        if (raw.status() < 200 || raw.status() >= 300) {
            throw new ApiException(raw.status(), "Incus HEAD files of '" + name + "' answered HTTP " + raw.status());
        }
        return true;
    }

    /** Write one root-owned file inside the instance, replacing what is there ({@code POST .../files}). */
    public void writeFile(@NonNull String name, @NonNull String path, @NonNull String content, @NonNull String mode)
            throws IOException {
        envelopeOf(this.transport.exchange("POST", filePath(name, path), content, Map.of("X-Incus-type", "file",
            "X-Incus-mode", mode, "X-Incus-uid", "0", "X-Incus-gid", "0", "X-Incus-write", "overwrite"),
            DEFAULT_TIMEOUT_MS));
    }

    private static @NonNull String filePath(@NonNull String name, @NonNull String path) {
        return "/1.0/instances/" + name + "/files?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8);
    }

    // -- backups (portable whole-instance exports) ----------------------------

    /**
     * Create one daemon-side backup object. {@code optimized_storage=false} on
     * purpose: the export must restore onto ANY pool driver, not only the one that
     * wrote it.
     */
    public void createBackup(@NonNull String name, @NonNull String backup)
            throws IOException {
        createBackup(name, backup, true);
    }

    /**
     * @param instanceOnly false ALSO packs the instance's snapshots into the export
     *        (the cold-migration lane, so pool-resident snapshots survive the move);
     *        true is the backup lane's instance-only shape
     */
    public void createBackup(@NonNull String name, @NonNull String backup,
                             boolean instanceOnly) throws IOException {
        waitOperation(asyncOperation("POST", "/1.0/instances/" + name + "/backups",
            Json.stringify(Map.of("name", backup, "instance_only", instanceOnly,
                "optimized_storage", false)), DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /**
     * Stream one backup's export tarball to {@code destination}.
     *
     * @param maxBytes hard cap enforced during the download
     * @return the exported size in bytes
     */
    public long exportBackup(@NonNull String name, @NonNull String backup,
                             @NonNull Path destination, long maxBytes)
            throws IOException {
        Http11.Raw raw = this.transport.exchangeDownload("GET",
            "/1.0/instances/" + name + "/backups/" + backup + "/export", destination,
            maxBytes, LONG_OP_TIMEOUT_MS);
        if (raw.body().length > 0 || raw.status() < 200 || raw.status() >= 300) {
            envelopeOf(raw);   // an error envelope throws the typed refusal
            throw new IOException("Incus backup export of '" + name
                + "' answered HTTP " + raw.status() + " without a payload");
        }
        return Files.size(destination);
    }

    /** Delete one backup object; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteBackup(@NonNull String name, @NonNull String backup)
            throws IOException {
        waitOperation(asyncOperation("DELETE",
            "/1.0/instances/" + name + "/backups/" + backup, null,
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /**
     * Import an exported tarball as a NEW instance named {@code newName}, overriding device keys of the exported
     * definition first (the {@code incus import --device} lane): the daemon validates the overridden devices, so a
     * disk re-pointed at a volume of this host imports where the source's volume does not exist.
     *
     * AIDEV-NOTE: the override MERGES per key into the exported device (measured on Incus 7.3: pool and type stay),
     * and the header is the CLI's own spelling, space-separated {@code device,key=value} entries; names and values
     * here are daemon object names, which carry neither spaces nor commas.
     *
     * @param deviceOverrides device name to the keys to set on it
     * @param pool            the storage pool the instance lands on, null for the default profile's
     */
    public void importInstance(@NonNull Path archive, @NonNull String newName,
                               @NonNull Map<String, Map<String, String>> deviceOverrides,
                               @Nullable String pool) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Incus-Name", newName);
        if (pool != null) {
            headers.put("X-Incus-pool", pool);
        }
        List<String> entries = new ArrayList<>();
        deviceOverrides.forEach((device, keys) ->
            keys.forEach((key, value) -> entries.add(device + "," + key + "=" + value)));
        if (!entries.isEmpty()) {
            headers.put("X-Incus-devices", String.join(" ", entries));
        }
        settleUpload(this.transport.exchangeUpload("POST", "/1.0/instances", archive,
            "application/octet-stream", headers, LONG_OP_TIMEOUT_MS), "Incus backup import");
    }

    /** Wait out the operation an upload answered with; an upload that answers none is a failure. */
    private void settleUpload(Http11.@NonNull Raw raw, @NonNull String what) throws IOException {
        Map<String, Object> envelope = envelopeOf(raw);
        Object operation = envelope.get("operation");
        if (!(operation instanceof String operationPath) || operationPath.isEmpty()) {
            throw new IOException(what + " answered no operation to wait on");
        }
        waitOperation(operationPath, LONG_OP_TIMEOUT_MS);
    }

    // -- instance definition updates ------------------------------------------

    /** Replace the instance's mutable definition (full PUT; async), unconditionally. */
    public void updateInstance(@NonNull String name, @NonNull Map<String, Object> definition)
            throws IOException {
        updateInstance(name, definition, null);
    }

    /**
     * Replace the instance's mutable definition ONLY if it is still the version
     * {@code etag} names ({@code If-Match}); a concurrent writer surfaces as
     * {@link ApiException#isPreconditionFailed} instead of being silently overwritten.
     *
     * @param etag the ETag of the read the definition was built from; null writes unconditionally
     */
    public void updateInstance(@NonNull String name, @NonNull Map<String, Object> definition,
                               @Nullable String etag) throws IOException {
        waitOperation(putInstance(name, definition, etag), LONG_OP_TIMEOUT_MS);
    }

    /** @return the operation the daemon took the conditional PUT of the definition up as, not waited on */
    private @NonNull String putInstance(@NonNull String name, @NonNull Map<String, Object> definition,
                                        @Nullable String etag) throws IOException {
        Map<String, String> headers = etag == null || etag.isBlank()
            ? Map.of() : Map.of("If-Match", etag);
        Map<String, Object> envelope = envelopeOf(this.transport.exchange("PUT",
            "/1.0/instances/" + name, Json.stringify(definition), headers, DEFAULT_TIMEOUT_MS));
        Object operation = envelope.get("operation");
        if (!(operation instanceof String operationPath) || operationPath.isEmpty()) {
            throw new IOException("Incus PUT /1.0/instances/" + name
                + " answered no operation to wait on");
        }
        return operationPath;
    }

    /** Edits copies of an instance's config and devices; the ONE mutation shape of a definition write. */
    public interface DefinitionEdit {
        void apply(@NonNull Map<String, Object> config, @NonNull Map<String, Object> devices)
            throws IOException;
    }

    /** Told of a definition write the daemon took up and then failed, which may have left devices down. */
    public interface FailedWrite {
        /**
         * @param held    the devices as read before the edit
         * @param written the devices the failed write carried
         */
        void failed(@NonNull Map<String, Object> held, @NonNull Map<String, Object> written);
    }

    /** How many times a definition write is re-read and re-applied after losing a race. */
    private static final int DEFINITION_WRITE_ATTEMPTS = 5;

    /**
     * THE read-modify-write of an instance definition: read it WITH its ETag, apply the
     * edit to copies of its config and devices, PUT the whole mutable definition back under
     * {@code If-Match}, and on 412 start over from a fresh read.
     *
     * AIDEV-NOTE: an Incus PUT replaces the WHOLE mutable definition, so a blind write built
     * from a stale read silently reverts whatever another writer (an operator's
     * {@code incus config device add}, a parallel converge, the isolation sweep) changed in
     * between. The ETag makes that a refusal the daemon enforces, and the edit is re-applied
     * to the fresh read rather than the stale body being retried. Before this the body was
     * assembled in four places (the driver's converge, removeDevice and putDevice, and the
     * kernel-isolation re-apply), none of them conditional. A daemon that sends no ETag gets
     * an unconditional write, which is exactly the old behaviour and no worse.
     */
    public void editInstance(@NonNull String name, @NonNull DefinitionEdit edit)
            throws IOException {
        editInstance(name, edit, null);
    }

    /**
     * {@link #editInstance(String, DefinitionEdit)}, telling {@code failedWrite} of a write the daemon took up and
     * failed: never of one refused before it was taken up (412, a malformed body), one whose wait ran out
     * ({@link StillRunning}), or one that never reached the daemon or lost its answer.
     */
    public void editInstance(@NonNull String name, @NonNull DefinitionEdit edit, @Nullable FailedWrite failedWrite)
            throws IOException {
        for (int attempt = 1; ; attempt++) {
            Versioned current = instanceVersioned(name);
            Map<String, Object> instance = current.body();
            Map<String, Object> config = copyOf(instance.get("config"));
            Map<String, Object> devices = copyOf(instance.get("devices"));
            Map<String, Object> held = copyOf(instance.get("devices"));
            edit.apply(config, devices);
            Map<String, Object> definition = mutableDefinition(instance, config, devices);
            String operation;
            try {
                operation = putInstance(name, definition, current.etag());
            } catch (ApiException refused) {
                if (!refused.isPreconditionFailed() || attempt >= DEFINITION_WRITE_ATTEMPTS) {
                    throw refused;
                }
                continue;
            }
            try {
                waitOperation(operation, LONG_OP_TIMEOUT_MS);
            } catch (ApiException failed) {
                if (failedWrite != null && !(failed instanceof StillRunning)) {
                    failedWrite.failed(held, devices);
                }
                throw failed;
            }
            return;
        }
    }

    /**
     * Put back a definition read earlier ({@link #instance}) as it was, volatile keys included, unconditionally: the
     * way back of a write that replaced the whole definition.
     */
    public void putDefinition(@NonNull String name, @NonNull Map<String, Object> instance) throws IOException {
        updateInstance(name, mutableDefinition(instance, copyOf(instance.get("config")),
            copyOf(instance.get("devices"))));
    }

    /** The mutable half of an instance object, with {@code config} and {@code devices} in place of its own. */
    private static @NonNull Map<String, Object> mutableDefinition(@NonNull Map<String, Object> instance,
                                                                  @NonNull Map<String, Object> config,
                                                                  @NonNull Map<String, Object> devices) {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("architecture", instance.get("architecture"));
        definition.put("config", config);
        definition.put("devices", devices);
        definition.put("ephemeral", Boolean.TRUE.equals(instance.get("ephemeral")));
        definition.put("profiles", instance.get("profiles") instanceof List<?> profiles
            ? profiles : List.of("default"));
        definition.put("description", instance.get("description") instanceof String text
            ? text : "");
        return definition;
    }

    private static @NonNull Map<String, Object> copyOf(@Nullable Object map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (map instanceof Map<?, ?> current) {
            current.forEach((key, value) -> copy.put(String.valueOf(key), value));
        }
        return copy;
    }

    // -- network ACLs ---------------------------------------------------------

    /**
     * One network ACL's definition, or null when it does not exist.
     *
     * @throws IOException on any daemon error other than 404
     */
    public @Nullable Map<String, Object> networkAcl(@NonNull String name) throws IOException {
        return metadataOrNull("/1.0/network-acls/" + name);
    }

    /** All network ACLs (recursed), for callers that SCAN the daemon rather than name one. */
    public @NonNull List<Map<String, Object>> networkAcls() throws IOException {
        return recursed("/1.0/network-acls");
    }

    /** Create a network ACL (sync; {@code POST /1.0/network-acls}). */
    public void createNetworkAcl(@NonNull Map<String, Object> definition) throws IOException {
        syncPayload("POST", "/1.0/network-acls", Json.stringify(definition), DEFAULT_TIMEOUT_MS);
    }

    /** Replace a network ACL's rules and config (sync PUT). */
    public void updateNetworkAcl(@NonNull String name, @NonNull Map<String, Object> definition)
            throws IOException {
        syncPayload("PUT", "/1.0/network-acls/" + name, Json.stringify(definition),
            DEFAULT_TIMEOUT_MS);
    }

    /** Delete a network ACL; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteNetworkAcl(@NonNull String name) throws IOException {
        syncPayload("DELETE", "/1.0/network-acls/" + name, null, DEFAULT_TIMEOUT_MS);
    }

    // -- networks (managed) ---------------------------------------------------

    /**
     * One managed network's definition, or null when it does not exist.
     *
     * @throws IOException on any daemon error other than 404
     */
    public @Nullable Map<String, Object> network(@NonNull String name) throws IOException {
        return metadataOrNull("/1.0/networks/" + name);
    }

    /**
     * One host interface's live state ({@code state} up or down, its addresses), managed or not; null when the daemon
     * knows no such interface.
     *
     * @throws IOException on any daemon error other than 404
     */
    public @Nullable Map<String, Object> networkState(@NonNull String name) throws IOException {
        return metadataOrNull("/1.0/networks/" + name + "/state");
    }

    /**
     * Every address one managed network hands out: dnsmasq's dynamic leases, the static NIC addresses of every instance
     * on it (stopped ones included, measured on Incus 7.3) and its gateway, each with its {@code type}.
     */
    public @NonNull List<Map<String, Object>> networkLeases(@NonNull String name) throws IOException {
        return recursed("/1.0/networks/" + name + "/leases");
    }

    /** Create a managed network ({@code POST /1.0/networks}; empty config = auto subnets). */
    public void createNetwork(@NonNull Map<String, Object> definition) throws IOException {
        syncPayload("POST", "/1.0/networks", Json.stringify(definition), DEFAULT_TIMEOUT_MS);
    }

    /** Delete a managed network; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteNetwork(@NonNull String name) throws IOException {
        syncPayload("DELETE", "/1.0/networks/" + name, null, DEFAULT_TIMEOUT_MS);
    }

    /** Replace a managed network's description and config (sync PUT); the daemon applies a changed one at once. */
    public void updateNetwork(@NonNull String name, @NonNull Map<String, Object> definition) throws IOException {
        syncPayload("PUT", "/1.0/networks/" + name, Json.stringify(definition), DEFAULT_TIMEOUT_MS);
    }

    // -- custom storage volumes -----------------------------------------------

    /**
     * One custom volume's definition, or null when it does not exist.
     *
     * @throws IOException on any daemon error other than 404
     */
    public @Nullable Map<String, Object> customVolume(@NonNull String pool,
                                                      @NonNull String name)
            throws IOException {
        return metadataOrNull("/1.0/storage-pools/" + pool + "/volumes/custom/" + name);
    }

    /** All custom volumes of one pool, recursed to full objects. */
    public @NonNull List<Map<String, Object>> customVolumes(@NonNull String pool)
            throws IOException {
        return recursed("/1.0/storage-pools/" + pool + "/volumes/custom");
    }

    /**
     * Import a local ISO file as a custom ISO volume named {@code name} (the
     * {@code incus storage volume import --type=iso} lane): the file STREAMS from disk,
     * never through controller memory, and the operation is waited to completion.
     */
    public void importIsoVolume(@NonNull String pool, @NonNull String name,
                                @NonNull Path isoFile) throws IOException {
        importCustomVolume(pool, name, isoFile, "iso");
    }

    /**
     * Import a custom volume export ({@link #exportVolumeBackup}) as a NEW custom volume named {@code name}; the
     * volume keeps the exported config, the source's {@code user.*} labels included.
     */
    public void importVolumeBackup(@NonNull String pool, @NonNull String name,
                                   @NonNull Path archive) throws IOException {
        importCustomVolume(pool, name, archive, "backup");
    }

    private void importCustomVolume(@NonNull String pool, @NonNull String name, @NonNull Path file,
                                    @NonNull String type) throws IOException {
        Http11.Raw raw = this.transport.exchangeUpload("POST",
            "/1.0/storage-pools/" + pool + "/volumes/custom", file,
            "application/octet-stream",
            Map.of("X-Incus-Name", name, "X-Incus-Type", type),
            LONG_OP_TIMEOUT_MS);
        Map<String, Object> envelope = envelopeOf(raw);
        if ("async".equals(envelope.get("type"))
                && envelope.get("operation") instanceof String operation
                && !operation.isEmpty()) {
            waitOperation(operation, LONG_OP_TIMEOUT_MS);
        }
    }

    /**
     * Create one daemon-side backup object of a custom volume: volume only (no snapshots) and never the pool
     * driver's optimized format, so the export restores onto any pool (the instance lane's choice).
     */
    public void createVolumeBackup(@NonNull String pool, @NonNull String volume, @NonNull String backup)
            throws IOException {
        waitOperation(asyncOperation("POST", volumeBackupsPath(pool, volume),
            Json.stringify(Map.of("name", backup, "volume_only", true, "optimized_storage", false)),
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    /**
     * Stream one custom volume backup's export tarball to {@code destination}.
     *
     * @param maxBytes hard cap enforced during the download
     * @return the exported size in bytes
     */
    public long exportVolumeBackup(@NonNull String pool, @NonNull String volume, @NonNull String backup,
                                   @NonNull Path destination, long maxBytes) throws IOException {
        Http11.Raw raw = this.transport.exchangeDownload("GET",
            volumeBackupsPath(pool, volume) + "/" + backup + "/export", destination, maxBytes, LONG_OP_TIMEOUT_MS);
        if (raw.body().length > 0 || raw.status() < 200 || raw.status() >= 300) {
            envelopeOf(raw);   // an error envelope throws the typed refusal
            throw new IOException("Incus volume export of '" + volume
                + "' answered HTTP " + raw.status() + " without a payload");
        }
        return Files.size(destination);
    }

    /** Delete one custom volume backup object; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteVolumeBackup(@NonNull String pool, @NonNull String volume, @NonNull String backup)
            throws IOException {
        waitOperation(asyncOperation("DELETE", volumeBackupsPath(pool, volume) + "/" + backup, null,
            DEFAULT_TIMEOUT_MS), LONG_OP_TIMEOUT_MS);
    }

    private static @NonNull String volumeBackupsPath(@NonNull String pool, @NonNull String volume) {
        return "/1.0/storage-pools/" + pool + "/volumes/custom/" + volume + "/backups";
    }

    /** Create a custom volume (block or filesystem; possibly async per pool driver). */
    public void createCustomVolume(@NonNull String pool,
                                   @NonNull Map<String, Object> definition)
            throws IOException {
        settleMaybeAsync("POST", "/1.0/storage-pools/" + pool + "/volumes/custom",
            Json.stringify(definition));
    }

    /** Replace a custom volume's config (the resize lane; PUT, possibly async). */
    public void updateCustomVolume(@NonNull String pool, @NonNull String name,
                                   @NonNull Map<String, Object> definition)
            throws IOException {
        settleMaybeAsync("PUT", "/1.0/storage-pools/" + pool + "/volumes/custom/" + name,
            Json.stringify(definition));
    }

    /** Delete a custom volume; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteCustomVolume(@NonNull String pool, @NonNull String name)
            throws IOException {
        settleMaybeAsync("DELETE", "/1.0/storage-pools/" + pool + "/volumes/custom/" + name,
            null);
    }

    /**
     * Copy a custom volume at the daemon ({@code POST .../volumes/custom}, source type copy, volume only).
     *
     * @param refresh true copies onto the existing {@code target} and keeps its own snapshots; false refuses an
     *                existing one ("Volume by that name already exists")
     */
    public void copyCustomVolume(@NonNull String pool, @NonNull String sourcePool, @NonNull String source,
                                 @NonNull String target, boolean refresh) throws IOException {
        Map<String, Object> from = new LinkedHashMap<>();
        from.put("type", "copy");
        from.put("name", source);
        from.put("pool", sourcePool);
        from.put("volume_only", true);
        from.put("refresh", refresh);
        settleMaybeAsync("POST", "/1.0/storage-pools/" + pool + "/volumes/custom",
            Json.stringify(Map.of("name", target, "type", "custom", "source", from)));
    }

    /** Take one named snapshot of a custom volume. */
    public void createVolumeSnapshot(@NonNull String pool, @NonNull String volume, @NonNull String snapshot)
            throws IOException {
        settleMaybeAsync("POST", "/1.0/storage-pools/" + pool + "/volumes/custom/" + volume + "/snapshots",
            Json.stringify(Map.of("name", snapshot)));
    }

    /** Roll a custom volume back to one of its snapshots (a replace of its contents). */
    public void restoreVolumeSnapshot(@NonNull String pool, @NonNull String volume, @NonNull String snapshot)
            throws IOException {
        settleMaybeAsync("PUT", "/1.0/storage-pools/" + pool + "/volumes/custom/" + volume,
            Json.stringify(Map.of("restore", snapshot)));
    }

    /** Delete one snapshot of a custom volume; 404 surfaces as {@link ApiException#isNotFound}. */
    public void deleteVolumeSnapshot(@NonNull String pool, @NonNull String volume, @NonNull String snapshot)
            throws IOException {
        settleMaybeAsync("DELETE", "/1.0/storage-pools/" + pool + "/volumes/custom/" + volume + "/snapshots/"
            + snapshot, null);
    }

    /** Whether a custom volume holds the named snapshot. */
    public boolean volumeSnapshotExists(@NonNull String pool, @NonNull String volume, @NonNull String snapshot)
            throws IOException {
        return found(() -> syncMetadata("GET", "/1.0/storage-pools/" + pool + "/volumes/custom/" + volume
            + "/snapshots/" + snapshot, null, DEFAULT_TIMEOUT_MS));
    }

    /**
     * What one custom volume holds now ({@code GET .../state}): its {@code usage.used} in bytes.
     *
     * AIDEV-NOTE: measured on Incus 7.3 over btrfs (daystrom 2026-12-06): {@code usage.total} is 0 for a volume with
     * a size, and {@code used} is the quota group's count, which lagged the files by 2 GB until the next quota write;
     * its size is the volume's {@code config.size}.
     *
     * @return null when the daemon reports no usage
     */
    public @Nullable Long customVolumeUsedBytes(@NonNull String pool, @NonNull String volume) throws IOException {
        return volumeUsedBytes(pool, "custom", volume);
    }

    /**
     * What one volume of a pool holds now ({@code GET .../volumes/<type>/<name>/state}), an instance's own root
     * volume (type {@code container} or {@code virtual-machine}) as well as a custom one.
     *
     * AIDEV-NOTE: on btrfs this is the quota group's count, so it reads 0 for a root whose quota group was made after
     * its data and not counted since (Kumulus 2026-12-07, IncusRootDiskCount).
     *
     * @return null when the daemon reports no usage
     */
    public @Nullable Long volumeUsedBytes(@NonNull String pool, @NonNull String type, @NonNull String volume)
            throws IOException {
        Map<String, Object> state = syncMetadata("GET", "/1.0/storage-pools/" + pool + "/volumes/" + type + "/"
            + volume + "/state", null, DEFAULT_TIMEOUT_MS);
        return state.get("usage") instanceof Map<?, ?> usage && usage.get("used") instanceof Number used
            ? used.longValue() : null;
    }

    /**
     * The size of a block volume of a pool ({@code usage.total} of {@code GET .../volumes/<type>/<name>/state}): a
     * virtual machine's root disk.
     *
     * AIDEV-NOTE: measured on Incus 7.3 over btrfs (Daystrom 2026-12-19): a VM's root reads its block size (10 GiB for
     * one whose definition declares none), while a custom block volume reads 0; its size is its {@code config.size}.
     *
     * @return null when the daemon reports none
     */
    public @Nullable Long volumeTotalBytes(@NonNull String pool, @NonNull String type, @NonNull String volume)
            throws IOException {
        Map<String, Object> state = syncMetadata("GET", "/1.0/storage-pools/" + pool + "/volumes/" + type + "/"
            + volume + "/state", null, DEFAULT_TIMEOUT_MS);
        return state.get("usage") instanceof Map<?, ?> usage && usage.get("total") instanceof Number total
            && total.longValue() > 0 ? total.longValue() : null;
    }

    /**
     * One call whose envelope may be sync (settled) or async (an operation to wait on)
     * -- pool drivers differ on volume operations, so both shapes are legal.
     */
    private void settleMaybeAsync(@NonNull String method, @NonNull String path,
                                  @Nullable String body) throws IOException {
        Map<String, Object> envelope = envelopeOf(
            this.transport.exchange(method, path, body, DEFAULT_TIMEOUT_MS));
        if ("async".equals(envelope.get("type"))
                && envelope.get("operation") instanceof String operation
                && !operation.isEmpty()) {
            waitOperation(operation, LONG_OP_TIMEOUT_MS);
        }
    }

    // -- storage --------------------------------------------------------------

    /** One profile's definition ({@code GET /1.0/profiles/{name}}). */
    public @NonNull Map<String, Object> profile(@NonNull String name) throws IOException {
        return syncMetadata("GET", "/1.0/profiles/" + name, null, DEFAULT_TIMEOUT_MS);
    }

    /** One pool's usage ({@code GET /1.0/storage-pools/{pool}/resources}). */
    public @NonNull Map<String, Object> storagePoolResources(@NonNull String pool)
            throws IOException {
        return syncMetadata("GET", "/1.0/storage-pools/" + pool + "/resources", null,
            DEFAULT_TIMEOUT_MS);
    }

    // -- operations -----------------------------------------------------------

    /**
     * Wait for one operation and return its final object.
     *
     * @param operation the operation PATH the async envelope named
     * @throws ApiException carrying the operation's failure when it did not succeed
     */
    public @NonNull Map<String, Object> waitOperation(@NonNull String operation, long timeoutMs)
            throws IOException {
        long seconds = Math.max(1, timeoutMs / 1000);
        Map<String, Object> finished = syncMetadata("GET",
            operation + "/wait?timeout=" + seconds, null, timeoutMs + 5000);
        Object statusCode = finished.get("status_code");
        int code = RawValues.intOr(statusCode, -1);
        if (code != 200) {
            Object err = finished.get("err");
            String said = "Incus operation " + finished.get("description") + " " + finished.get("status")
                + (err != null && !String.valueOf(err).isEmpty() ? ": " + err : "");
            // Below 200 is an operation still under way (Created, Running, Pending ...): the wait ran out, the
            // operation did not fail.
            throw code >= 100 && code < 200 ? new StillRunning(said) : new ApiException(code == 404 ? 404 : 500, said);
        }
        return finished;
    }

    /** Open the websocket of one operation stream; every call is a fresh connection to that stream. */
    public @NonNull IncusWebSocket operationWebSocket(@NonNull OperationSocket socket) throws IOException {
        return this.transport.openWebSocket(socket.operationPath() + "/websocket?secret=" + socket.secret(),
            DEFAULT_TIMEOUT_MS);
    }

    /**
     * Cancel a running operation; the daemon refuses one that already ended.
     *
     * @param operationPath {@code /1.0/operations/<id>}
     * @throws ApiException carrying the daemon's refusal, 404 once it forgot the operation
     */
    public void cancelOperation(@NonNull String operationPath) throws IOException {
        syncPayload("DELETE", operationPath, null, DEFAULT_TIMEOUT_MS);
    }

    /** The current object of one operation, running or finished; never waits. */
    public @NonNull Map<String, Object> operation(@NonNull String operationPath) throws IOException {
        return syncMetadata("GET", operationPath, null, DEFAULT_TIMEOUT_MS);
    }

    /**
     * One stream an operation opened: the operation's path and the secret of one of its {@code fds}.
     *
     * @param operationPath {@code /1.0/operations/<id>}
     * @param secret        the secret its websocket links with
     */
    public record OperationSocket(@NonNull String operationPath, @NonNull String secret) {

        /** The {@code fds} key of an operation's first data stream. */
        public static final String DATA = "0";

        /** The {@code fds} key of an operation's control stream. */
        public static final String CONTROL = "control";

        /** The {@code fds} key of a non-interactive exec's standard output; its standard input is {@link #DATA}. */
        public static final String STDOUT = "1";

        /** The {@code fds} key of a non-interactive exec's standard error. */
        public static final String STDERR = "2";

        /**
         * @param operation an operation as the daemon returned it
         * @param stream    the {@code fds} key of the stream, one of the keys above
         * @param what      what the operation is, for the refusal
         * @throws IOException when it carries no id or no secret for that stream
         */
        public static @NonNull OperationSocket of(@NonNull Map<String, Object> operation, @NonNull String stream,
                                                  @NonNull String what) throws IOException {
            Object id = operation.get("id");
            String secret = operation.get("metadata") instanceof Map<?, ?> meta
                && meta.get("fds") instanceof Map<?, ?> fds
                && fds.get(stream) instanceof String value ? value : null;
            if (id == null || secret == null) {
                throw new IOException(what + " carried no '" + stream + "' websocket secret");
            }
            return new OperationSocket("/1.0/operations/" + id, secret);
        }
    }

    /**
     * The descriptions of the daemon's running background tasks: every running operation but an interactive stream
     * ({@code class} websocket: a console, an exec); one that names no class counts as a task.
     */
    public @NonNull List<String> runningTasks() throws IOException {
        Map<String, Object> byStatus = syncMetadata("GET", "/1.0/operations?recursion=1", null, DEFAULT_TIMEOUT_MS);
        List<String> running = new ArrayList<>();
        for (Object group : byStatus.values()) {
            if (!(group instanceof List<?> operations)) {
                continue;
            }
            for (Object entry : operations) {
                if (entry instanceof Map<?, ?> operation && "Running".equals(operation.get("status"))
                        && !"websocket".equals(operation.get("class"))) {
                    running.add(String.valueOf(operation.get("description")));
                }
            }
        }
        return running;
    }

    /**
     * The backups the daemon keeps in its backups store now, each as {@code instance/backup} or
     * {@code pool/volume/backup}: every instance's, then every custom volume's.
     */
    public @NonNull List<String> storedBackups() throws IOException {
        List<String> named = new ArrayList<>();
        for (Object entry : listOf(syncPayload("GET", "/1.0/instances?recursion=2", null, DEFAULT_TIMEOUT_MS))) {
            if (entry instanceof Map<?, ?> instance) {
                for (Object backup : RawValues.list(instance.get("backups"))) {
                    if (backup instanceof Map<?, ?> kept) {
                        named.add(instance.get("name") + "/" + kept.get("name"));
                    }
                }
            }
        }
        for (Map<String, Object> pool : storagePools()) {
            String poolName = String.valueOf(pool.get("name"));
            for (Map<String, Object> volume : customVolumes(poolName)) {
                String volumeName = String.valueOf(volume.get("name"));
                for (Map<String, Object> backup : recursed(volumeBackupsPath(poolName, volumeName))) {
                    named.add(poolName + "/" + volumeName + "/" + backup.get("name"));
                }
            }
        }
        return named;
    }

    // -- envelope plumbing ----------------------------------------------------

    /** One sync call, returning the envelope's {@code metadata} MAP. */
    private @NonNull Map<String, Object> syncMetadata(@NonNull String method,
                                                      @NonNull String path,
                                                      @Nullable String body,
                                                      long timeoutMs) throws IOException {
        Object metadata = syncPayload(method, path, body, timeoutMs);
        if (metadata == null) {
            return Map.of();
        }
        if (!(metadata instanceof Map<?, ?> map)) {
            throw new IOException("Incus " + method + " " + path
                + " answered non-object metadata: " + metadata);
        }
        return RawValues.map(map);
    }

    /** One sync call, returning the envelope's {@code metadata} of whatever shape. */
    private @Nullable Object syncPayload(@NonNull String method, @NonNull String path,
                                         @Nullable String body, long timeoutMs)
            throws IOException {
        Map<String, Object> envelope = envelopeOf(
            this.transport.exchange(method, path, body, timeoutMs));
        return envelope.get("metadata");
    }

    /** One async call, returning the operation PATH to wait on. */
    private @NonNull String asyncOperation(@NonNull String method, @NonNull String path,
                                           @Nullable String body, long timeoutMs)
            throws IOException {
        Map<String, Object> envelope = envelopeOf(
            this.transport.exchange(method, path, body, timeoutMs));
        Object operation = envelope.get("operation");
        if (!(operation instanceof String operationPath) || operationPath.isEmpty()) {
            throw new IOException("Incus " + method + " " + path
                + " answered no operation to wait on");
        }
        return operationPath;
    }

    /**
     * Parse and POLICE the envelope: an {@code error} type (or bare HTTP error) becomes
     * a typed {@link ApiException} carrying the daemon's own words.
     */
    private @NonNull Map<String, Object> envelopeOf(Http11.@NonNull Raw raw) throws IOException {
        String text = new String(raw.body(), StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = new Dry().parse(text);
        } catch (Exception notJson) {
            throw new IOException("Incus answered HTTP " + raw.status()
                + " with a non-JSON body: " + text.trim());
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IOException("Incus answered HTTP " + raw.status()
                + " with a non-envelope body: " + text.trim());
        }
        Map<String, Object> envelope = RawValues.map(map);
        if ("error".equals(envelope.get("type"))) {
            Object code = envelope.get("error_code");
            int status = RawValues.intOr(code, raw.status());
            throw new ApiException(status, "Incus API error " + status + ": "
                + envelope.get("error"));
        }
        if (raw.status() < 200 || raw.status() >= 300) {
            throw new ApiException(raw.status(), "Incus API returned HTTP " + raw.status()
                + ": " + text.trim());
        }
        return envelope;
    }

    /** A recursed collection ({@code GET <collection>?recursion=1}) as its member objects. */
    @SuppressWarnings("unchecked")
    private @NonNull List<Map<String, Object>> recursed(@NonNull String collection) throws IOException {
        return (List<Map<String, Object>>) (List<?>) listOf(
            syncPayload("GET", collection + "?recursion=1", null, DEFAULT_TIMEOUT_MS));
    }

    /** @return the metadata of {@code GET path}, or null when the daemon answers 404 */
    private @Nullable Map<String, Object> metadataOrNull(@NonNull String path) throws IOException {
        try {
            return syncMetadata("GET", path, null, DEFAULT_TIMEOUT_MS);
        } catch (ApiException e) {
            if (e.isNotFound()) {
                return null;
            }
            throw e;
        }
    }

    private static @NonNull List<Object> listOf(@Nullable Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        throw new IllegalStateException("expected a JSON array, got: " + value);
    }
}
