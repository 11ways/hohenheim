package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.server.incus.IncusTransport;
import be.elevenways.hohenheim.server.incus.IncusWebSocket;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * An in-memory ECHO of the handful of Incus endpoints {@link IncusInstanceRuntime}
 * touches: whatever is POSTed/PUT is stored verbatim and returned on the next GET,
 * so the isolation ACL and NIC read-back verifications the real driver performs
 * pass on their own merits (the fake never hardcodes an "expected" shape) rather
 * than needing separately-maintained fixture data. An unhandled path throws loudly
 * instead of silently answering success -- a gap here must fail the test, not hide
 * behind a default.
 */
public final class FakeIncusTransport implements IncusTransport {

    public final Map<String, Object> aclStore = new LinkedHashMap<>();
    public final Map<String, Object> networkStore = new LinkedHashMap<>();
    /** Each host interface's live {@code state} (up or down), as {@code GET /1.0/networks/<name>/state} reports it. */
    public final Map<String, String> networkStates = new LinkedHashMap<>();
    /** Each bridge's ports, as its {@code GET /1.0/networks/<name>/state} reports them ({@code bridge.upper_devices}). */
    public final Map<String, List<String>> bridgePorts = new LinkedHashMap<>();
    public final Map<String, String> imageAliases = new LinkedHashMap<>();
    public final Map<String, Map<String, Object>> instances = new LinkedHashMap<>();

    /** Custom volumes of the fake's one pool (default-pool), keyed by volume name. */
    public final Map<String, Map<String, Object>> customVolumes = new LinkedHashMap<>();

    /** The fake's second pool, the one a guest may name instead of the default profile's. */
    public static final String SECOND_POOL = "ssd-pool";

    /** Custom volumes of {@link #SECOND_POOL}, keyed by volume name. */
    public final Map<String, Map<String, Object>> secondPoolVolumes = new LinkedHashMap<>();

    /** The second pool's total size and what is used of it. */
    public volatile long secondPoolTotalBytes = 50L * 1024 * 1024 * 1024;
    public volatile long secondPoolUsedBytes = 0L;

    /** Whether the daemon holds the second pool at all: a server without it is one a guest naming it moves onto. */
    public volatile boolean secondPoolHeld = true;

    /** The last alias a POST /1.0/images publish carried, for assertions. */
    public String lastPublishedAlias;

    /** What GET /state answers for every instance; the resize gate reads this. */
    public String instanceStatus = "Stopped";

    /** The default pool's total size; a restore's capacity probe reads it. */
    public volatile long poolTotalBytes = 100L * 1024 * 1024 * 1024;

    /** What is used of the default pool. */
    public volatile long poolUsedBytes = 0L;

    /** The daemon's own configuration ({@code GET /1.0}'s config), written by {@code PATCH /1.0}. */
    public final Map<String, Object> serverConfig = new LinkedHashMap<>();

    /**
     * How many unsets of a store volume the daemon refuses as Incus 7.3 does once their files moved back ("Failed to
     * umount storage volume ...: In use", measured on daystrom 2026-12-06), keeping the key.
     */
    public volatile int busyStoreUnsets;

    /** What each custom volume holds, by "pool/volume", as its {@code /state} reports it. */
    public final Map<String, Long> volumeUsedBytes = new LinkedHashMap<>();

    /**
     * What each instance's root volume holds, by "pool/container/name" or "pool/virtual-machine/name", as its
     * {@code /state} reports it; an instance named nowhere here reads no {@code used} at all, as Incus 7.1 answers a
     * btrfs root whose pool counts no quota (measured on daystrom 2026-12-07).
     */
    public final Map<String, Long> rootUsedBytes = new LinkedHashMap<>();

    /** The source each pool was made on, by pool name, as its {@code config.source}; a pool named nowhere has none. */
    public final Map<String, String> poolSources = new LinkedHashMap<>();

    /** The descriptions of the background tasks the daemon runs now (class task in {@code /1.0/operations}). */
    public final List<String> runningTasks = new ArrayList<>();

    /** Makes the next composed upload fail as Incus 7.3 fails one whose store filled (recorded on daystrom). */
    public volatile boolean fillStoreOnNextUpload;

    /** Holds the next composed upload part-way, once its first bytes arrived, until its hold is released. */
    public volatile @Nullable UploadHold holdNextUpload;

    /**
     * A composed upload held part-way, as a large file streams: {@code reached} opens once its first bytes arrived,
     * and the rest streams once {@code release} opens; one never released fails the upload after {@link #LONGEST}.
     */
    public record UploadHold(@NonNull CountDownLatch reached, @NonNull CountDownLatch release) {

        /** The longest an upload is held. */
        static final Duration LONGEST = Duration.ofMinutes(1);

        /** @return a hold neither reached nor released */
        public static @NonNull UploadHold armed() {
            return new UploadHold(new CountDownLatch(1), new CountDownLatch(1));
        }

        /** @return {@code out}, holding after the first bytes written to it until the hold is released */
        @NonNull OutputStream around(@NonNull OutputStream out) {
            return new FilterOutputStream(out) {
                private boolean held;

                @Override
                public void write(int b) throws IOException {
                    this.out.write(b);
                    this.hold();
                }

                @Override
                public void write(byte @NonNull [] b, int off, int len) throws IOException {
                    this.out.write(b, off, len);
                    this.hold();
                }

                private void hold() throws IOException {
                    if (this.held) {
                        return;
                    }
                    this.held = true;
                    reached.countDown();
                    try {
                        if (!release.await(LONGEST.toNanos(), TimeUnit.NANOSECONDS)) {
                            throw new IOException("the held upload was never released");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("interrupted while the upload was held");
                    }
                }
            };
        }
    }

    /**
     * Runs, then fails, the next move of a store into a volume as Incus 7.3 fails one into a volume too small
     * (rsync's "Disk quota exceeded", measured on daystrom 2026-12-07), the key left unset; the hook leaves the store
     * as the daemon did.
     */
    public volatile Runnable failNextStoreMove;

    /** How many reads of a volume's {@code /state} still answer {@link #staleUsedBytes}, as btrfs's late quota does. */
    public volatile int staleUsedReads;

    /** What a volume's stale {@code /state} answers. */
    public volatile long staleUsedBytes;

    /** Each instance's guest interfaces by handle, the {@code network} its GET /state reports beside the status. */
    public final Map<String, Map<String, Object>> instanceNetworks = new LinkedHashMap<>();

    /** The default profile's bridge and its subnet, as `incus network show incusbr0` reports it. */
    static final String BRIDGE = "incusbr0";
    public volatile String bridgeAddress = "10.120.5.1/24";

    /** Dynamic dnsmasq leases of the bridge (address and hostname); static ones derive from the instances' NICs. */
    public final List<Map<String, Object>> dynamicLeases = new ArrayList<>();

    public Map<String, Object> lastCreateBody;
    public boolean execAttempted;

    /** The rootfs part of every image a composed upload imported, by the fingerprint it answered with. */
    public final Map<String, byte[]> importedImages = new LinkedHashMap<>();

    /** The properties each imported image's metadata.yaml gave it, by fingerprint. */
    public final Map<String, Map<String, String>> imageProperties = new LinkedHashMap<>();

    /** The builds the daemon's own image store holds by fingerprint, beside those an import or a publish made. */
    public final Set<String> imageStore = new LinkedHashSet<>();

    /** The builds the image server no longer offers: a create from one the store lacks fails as the daemon's fetch. */
    public final Set<String> unofferedBuilds = new LinkedHashSet<>();

    /** The instances a create operation still runs on, as {@code /1.0/operations} lists them. */
    public final Set<String> creating = new LinkedHashSet<>();

    /** How many composed image uploads reached this daemon. */
    public int imageUploads;

    /** The rootfs part of the last composed image upload, kept after its image is deleted. */
    public byte[] lastRootfs;

    /** The names of the parts of the last composed image upload, in order. */
    public final List<String> lastUploadParts = new ArrayList<>();

    /** Makes the next instance create fail as a damaged archive's unpack fails (measured on Incus 7.3). */
    public volatile boolean refuseNextCreate;

    /** Makes the next instance create lose its connection after the daemon took it, as a dropped transport does. */
    public volatile boolean dropNextCreate;

    /** Makes the next instance create lose its connection before the daemon took it: no instance comes of it. */
    public volatile boolean loseNextCreate;

    /** Makes the next composed upload lose its answer after the daemon stored the image. */
    public volatile boolean dropNextUploadAnswer;

    /** Makes the next definition write of an instance lose its connection before the daemon took it. */
    public volatile boolean loseNextInstanceEdit;

    /**
     * Refusals the next definition writes of an instance fail their operation with, one per write, each keeping the
     * definition, as Incus 7.3 refuses a write whose new proxy fails to start ("Failed to start device", measured on
     * daystrom).
     */
    public final Deque<String> refusedInstanceEdits = new ConcurrentLinkedDeque<>();

    /** Run as a definition write takes one of {@link #refusedInstanceEdits}, after the refusal is answered. */
    public volatile @Nullable Runnable onRefusedEdit;

    /** Makes every read of an instance's definition (never of its state) fail, as a daemon failing mid-call does. */
    public volatile boolean definitionsUnreadable;

    /** Makes every read of the bridge fail, as a daemon failing mid-call does. */
    public volatile boolean bridgeUnreadable;

    /** Makes the next instance create fail as Incus 7.3 fails an unpack that filled its pool (recorded on daystrom). */
    public volatile boolean fillPoolOnNextCreate;

    /**
     * How many snapshot restores the daemon refuses before it takes one, as Incus 7.3 refuses one while its own
     * operation holds the instance: a failed operation whose err alone says it (IncusClient.ApiException#isBusy).
     */
    public volatile int busyRestores;

    /** The snapshot restores the daemon took, as "instance@snapshot". */
    public final List<String> restoresTaken = new ArrayList<>();

    /** Makes the next custom volume copy fail after the daemon made its volume, as a copy cut off part-way leaves it. */
    public volatile boolean failNextVolumeCopy;

    /**
     * Consumed by the next instance create or copy: another takes its name just before the request lands, and the
     * daemon answers as Incus 7.3 does (measured on Daystrom 2026-12-04), at once, error_code 500, making nothing.
     */
    public volatile Map<String, Object> takesNextCreateName;

    /** Every custom volume copy asked, as "pool: source -> target". */
    public final List<String> volumeCopies = new ArrayList<>();

    /** What the wait of each failed operation answers as its err, by operation path. */
    private final Map<String, String> failedOperations = new LinkedHashMap<>();

    /** What each operation's wait answers as its metadata, by operation path. */
    private final Map<String, Map<String, Object>> operationMetadata = new LinkedHashMap<>();

    /** The daemon's trust store: fingerprint to entry name. */
    final Map<String, String> certificates = new LinkedHashMap<>();
    private int operationCounter;

    /** The longest deadline any exchange was given: what a capped client's reads are held to. */
    public volatile long longestTimeoutMs;

    /** What {@code GET /1.0/resources} answers (the machine's cards, USB devices, disks), null for no such route. */
    public volatile Map<String, Object> resources;

    /** Every state change asked of the daemon, in order, as "action timeout=N force=B". */
    public final List<String> stateChanges = new ArrayList<>();

    /** Makes the next graceful stop fail, as the daemon fails one whose guest did not power off within its timeout. */
    public volatile boolean refuseNextGracefulStop;

    /** Makes the next start fail its operation with this error, as Incus 7.3 fails a machine whose emulator exited. */
    public volatile String refuseNextStart;

    /** The instances' own log files, as {@code "<instance>/<file>"} to their text ({@code qemu.log}). */
    public final Map<String, String> instanceLogs = new LinkedHashMap<>();

    /** Every root size a create or a definition write gave an instance, as {@code "<name> <size>"}, in order. */
    public final List<String> rootSizesWritten = new ArrayList<>();

    /**
     * Makes the next definition write of an instance take this long before the daemon answers: one past the call's
     * own timeout fails it as a real socket does, the definition not taken.
     */
    public volatile long slowNextEditMs;

    /** Run on the daemon's own thread while the next slow definition write keeps its caller waiting. */
    public volatile @Nullable Runnable whileSlowEdit;

    /**
     * Makes the next wait for an operation take this long before the daemon answers: one past the call's own timeout
     * fails it as a real socket does, the operation's work already done.
     */
    public volatile long slowNextOperationWaitMs;

    /** Makes the next definition write of an instance fail as an interrupted call does, nothing taken. */
    public volatile boolean interruptNextEdit;

    /**
     * Makes the next definition write of an instance be taken and then fail as an interrupted call does, as a thread
     * interrupted while it waited for the daemon's answer leaves it.
     */
    public volatile boolean interruptAfterNextEdit;

    /**
     * The daemon's snapshots of instances, as {@code "<instance>/<snapshot>"} to the definition each holds; a restore
     * of one brings its devices back, its root size included (measured on daystrom 2026-12-08, Incus 7.3).
     */
    public final Map<String, Map<String, Object>> snapshotDefinitions = new LinkedHashMap<>();

    /** Makes the next read of a snapshot after this many more fail as a daemon error; -1 for none. */
    public volatile int failSnapshotReadAfter = -1;

    /** How many reads of an instance's definition after the next snapshot restore fail, as a daemon failing mid-call. */
    public volatile int unreadAfterNextRestore;

    /** Run as a read of a definition fails by {@link #unreadAfterNextRestore}, after the failure is answered. */
    public volatile @Nullable Runnable onUnreadDefinition;

    /** The reads of a definition still to fail since the last restore. */
    private int unreadDefinitions;

    /** How many addresses this daemon minted for a NIC whose definition made it forget its own. */
    private int mintedMacs;

    @Override
    public Http11.Raw exchange(String method, String pathAndQuery, String jsonBody,
                               long timeoutMs) throws IOException {
        this.longestTimeoutMs = Math.max(this.longestTimeoutMs, timeoutMs);
        String path = pathAndQuery.contains("?")
            ? pathAndQuery.substring(0, pathAndQuery.indexOf('?')) : pathAndQuery;

        if ("DELETE".equals(method) && path.startsWith("/1.0/certificates/")) {
            return this.certificates.remove(path.substring("/1.0/certificates/".length())) == null
                ? notFound("Certificate not found") : sync(Map.of());
        }
        if ("GET".equals(method) && path.equals("/1.0/profiles/default")) {
            Map<String, Object> eth0 = new LinkedHashMap<>();
            eth0.put("type", "nic");
            eth0.put("network", "incusbr0");
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("type", "disk");
            root.put("pool", "default-pool");
            root.put("path", "/");
            Map<String, Object> devices = new LinkedHashMap<>();
            devices.put("eth0", eth0);
            devices.put("root", root);
            return sync(Map.of("devices", devices));
        }
        // ACL routes take ANY name: the driver now writes the controller presence
        // marker beside the isolation ACL, and both ride the same echo store. used_by is
        // DERIVED from the stored instances' NICs on every read, as a real daemon reports
        // it, because ControllerPresence.usedBy reads a MISSING field as "referenced" on
        // purpose and a release decides on exactly this field.
        if ("GET".equals(method) && path.equals("/1.0/network-acls")) {
            return sync(withUsedBy(this.aclStore, true));
        }
        if ("GET".equals(method) && path.startsWith("/1.0/network-acls/")) {
            String name = path.substring("/1.0/network-acls/".length());
            Object stored = this.aclStore.get(name);
            return stored == null ? notFound("Network ACL not found") : sync(withUsedBy(name, stored, true));
        }
        if ("POST".equals(method) && path.equals("/1.0/network-acls")) {
            Map<String, Object> body = new LinkedHashMap<>(parse(jsonBody));
            this.aclStore.put(String.valueOf(body.get("name")), body);
            return sync(body);
        }
        if ("PUT".equals(method) && path.startsWith("/1.0/network-acls/")) {
            Map<String, Object> body = new LinkedHashMap<>(parse(jsonBody));
            this.aclStore.put(path.substring("/1.0/network-acls/".length()), body);
            return sync(body);
        }
        if ("DELETE".equals(method) && path.startsWith("/1.0/network-acls/")) {
            // The daemon's own guard: an ACL a NIC references is refused, never removed.
            String name = path.substring("/1.0/network-acls/".length());
            if (!this.aclStore.containsKey(name)) {
                return notFound("Network ACL not found");
            }
            if (!usedBy(name, true).isEmpty()) {
                return error(400, "Cannot delete an ACL that is in use");
            }
            this.aclStore.remove(name);
            return sync(Map.of());
        }
        // The managed EXTRA-NIC bridge. A real daemon auto-assigns subnets and NAT for
        // an empty config and reports the result as managed, which is exactly what
        // ensureExtraNetwork read-back-verifies -- so the fake answers with a plausible
        // assignment rather than echoing the empty config it was sent, which would fail
        // the verification on the FAKE instead of on anything the driver did.
        if ("GET".equals(method) && path.equals("/1.0/networks/" + BRIDGE + "/leases")) {
            return sync(leases());
        }
        if ("GET".equals(method) && path.equals("/1.0/networks/" + BRIDGE)) {
            if (this.bridgeUnreadable) {
                return error(500, "the bridge could not be read");
            }
            return sync(Map.of("name", BRIDGE, "managed", true, "type", "bridge",
                "config", Map.of("ipv4.address", this.bridgeAddress, "ipv4.nat", "true")));
        }
        if ("GET".equals(method) && path.equals("/1.0/networks")) {
            return sync(withUsedBy(this.networkStore, false));
        }
        if ("GET".equals(method) && path.startsWith("/1.0/networks/") && path.endsWith("/state")) {
            String name = path.substring("/1.0/networks/".length(), path.length() - "/state".length());
            String state = this.networkStates.get(name);
            if (state == null) {
                return notFound("Network not found");
            }
            List<String> ports = this.bridgePorts.get(name);
            return ports == null ? sync(Map.of("state", state))
                : sync(Map.of("state", state, "bridge", Map.of("upper_devices", ports)));
        }
        if ("GET".equals(method) && path.startsWith("/1.0/networks/")) {
            String name = path.substring("/1.0/networks/".length());
            Object stored = this.networkStore.get(name);
            return stored == null ? notFound("Network not found") : sync(withUsedBy(name, stored, false));
        }
        if ("DELETE".equals(method) && path.startsWith("/1.0/networks/")) {
            String name = path.substring("/1.0/networks/".length());
            if (!this.networkStore.containsKey(name)) {
                return notFound("Network not found");
            }
            if (!usedBy(name, false).isEmpty()) {
                return error(400, "The network is currently in use");
            }
            this.networkStore.remove(name);
            return sync(Map.of());
        }
        if ("POST".equals(method) && path.equals("/1.0/networks")) {
            Map<String, Object> body = new LinkedHashMap<>(parse(jsonBody));
            body.put("managed", true);
            body.put("config", Map.of("ipv4.address", "10.181.7.1/24", "ipv4.nat", "true"));
            this.networkStore.put(String.valueOf(body.get("name")), body);
            return sync(body);
        }
        if ("GET".equals(method) && path.equals("/1.0/storage-pools")) {
            List<Map<String, Object>> pools = new ArrayList<>();
            pools.add(pool("default-pool", "zfs"));
            if (this.secondPoolHeld) {
                pools.add(pool(SECOND_POOL, "btrfs"));
            }
            return sync(pools);
        }
        if (path.startsWith("/1.0/storage-pools/")) {
            String rest = path.substring("/1.0/storage-pools/".length());
            String pool = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
            String below = rest.substring(pool.length());
            Map<String, Map<String, Object>> volumes = volumesOf(pool);
            if (volumes == null) {
                return notFound("Storage pool not found");
            }
            if ("GET".equals(method) && below.equals("/resources")) {
                // A roomy default pool: a restore's capacity probe reads it before anything is created.
                return sync(SECOND_POOL.equals(pool)
                    ? Map.of("space", Map.of("total", this.secondPoolTotalBytes, "used", this.secondPoolUsedBytes))
                    : Map.of("space", Map.of("total", this.poolTotalBytes, "used", this.poolUsedBytes)));
            }
            if ("GET".equals(method) && below.equals("/volumes/custom")) {
                return sync(List.copyOf(volumes.values()));
            }
            if ("GET".equals(method) && below.startsWith("/volumes/custom/") && below.endsWith("/backups")) {
                return sync(List.of());
            }
            if ("GET".equals(method) && below.matches("/volumes/(container|virtual-machine)/[^/]+/state")) {
                String typed = below.substring("/volumes/".length(), below.length() - "/state".length());
                Long used = this.rootUsedBytes.get(pool + "/" + typed);
                return sync(Map.of("usage", used == null ? Map.of() : Map.of("used", used, "total", 0L)));
            }
            if ("GET".equals(method) && below.startsWith("/volumes/custom/") && below.endsWith("/state")) {
                String name = below.substring("/volumes/custom/".length(), below.length() - "/state".length());
                if (!volumes.containsKey(name)) {
                    return notFound("Storage volume not found");
                }
                long used = this.volumeUsedBytes.getOrDefault(pool + "/" + name, 0L);
                if (this.staleUsedReads > 0) {
                    this.staleUsedReads--;
                    used = this.staleUsedBytes;
                }
                return sync(Map.of("usage", Map.of("used", used, "total", 0L)));
            }
            if (below.startsWith("/volumes/custom/")) {
                String name = below.substring("/volumes/custom/".length());
                if ("GET".equals(method)) {
                    Map<String, Object> volume = volumes.get(name);
                    return volume == null ? notFound("Storage volume not found") : sync(volume);
                }
                if ("DELETE".equals(method)) {
                    return volumes.remove(name) == null ? notFound("Storage volume not found") : sync(Map.of());
                }
                if ("PUT".equals(method) && volumes.containsKey(name)) {
                    // A volume's writable keys replaced, as a re-attribution of a copied volume writes them.
                    Map<String, Object> volume = new LinkedHashMap<>(volumes.get(name));
                    volume.putAll(parse(jsonBody));
                    volumes.put(name, volume);
                    return sync(Map.of());
                }
            }
            if ("POST".equals(method) && below.equals("/volumes/custom")) {
                Map<String, Object> body = new LinkedHashMap<>(parse(jsonBody));
                body.putIfAbsent("content_type", "block");
                String name = String.valueOf(body.get("name"));
                if (body.get("source") instanceof Map<?, ?> source && "copy".equals(source.get("type"))) {
                    this.volumeCopies.add(pool + ": " + source.get("name") + " -> " + name);
                    body.remove("source");
                    volumes.put(name, body);
                    if (this.failNextVolumeCopy) {
                        this.failNextVolumeCopy = false;
                        return error(500, "Failed to copy custom volume: Failed to run: zfs send: broken pipe");
                    }
                    return sync(body);
                }
                volumes.put(name, body);
                return sync(body);
            }
        }
        if ("POST".equals(method) && path.equals("/1.0/images")) {
            // The publish lane: source type=instance + an alias list. The alias resolves
            // afterwards, exactly like a real daemon's post-publish store.
            Map<String, Object> body = parse(jsonBody);
            String alias = body.get("aliases") instanceof List<?> aliases && !aliases.isEmpty()
                && aliases.get(0) instanceof Map<?, ?> first
                ? String.valueOf(first.get("name")) : null;
            if (alias != null) {
                this.lastPublishedAlias = alias;
                this.imageAliases.put(alias, "fp-published-" + alias);
            }
            return async();
        }
        if ("GET".equals(method) && path.startsWith("/1.0/images/aliases/")) {
            String alias = path.substring("/1.0/images/aliases/".length());
            String fingerprint = this.imageAliases.get(alias);
            return fingerprint == null ? notFound("Image alias not found")
                : sync(Map.of("target", fingerprint));
        }
        if ("GET".equals(method) && path.startsWith("/1.0/images/")) {
            String fingerprint = path.substring("/1.0/images/".length());
            return this.imageStore.contains(fingerprint) || this.importedImages.containsKey(fingerprint)
                || this.imageAliases.containsValue(fingerprint) ? sync(Map.of("fingerprint", fingerprint))
                : notFound("Image \"" + fingerprint + "\" not found");
        }
        if ("GET".equals(method) && path.equals("/1.0/images")) {
            List<Map<String, Object>> images = new ArrayList<>();
            this.importedImages.keySet().forEach(fingerprint -> images.add(Map.of("fingerprint", fingerprint,
                "properties", this.imageProperties.getOrDefault(fingerprint, Map.of()))));
            return sync(images);
        }
        if ("GET".equals(method) && path.equals("/1.0/operations")) {
            List<Map<String, Object>> running = new ArrayList<>();
            this.creating.forEach(name -> running.add(Map.of("class", "task", "description", "Creating instance",
                "status", "Running", "resources", Map.of("instances", List.of("/1.0/instances/" + name)))));
            this.runningTasks.forEach(task -> running.add(Map.of("class", "task", "description", task,
                "status", "Running", "resources", Map.of())));
            running.add(Map.of("class", "websocket", "description", "Executing command", "status", "Running",
                "resources", Map.of()));
            return sync(Map.of("running", running));
        }
        if ("GET".equals(method) && path.equals("/1.0/instances")) {
            // The recursed listing a scan of the daemon's guests reads (IncusClient.instances).
            List<Map<String, Object>> listed = new ArrayList<>();
            this.instances.forEach((name, instance) -> {
                Map<String, Object> one = new LinkedHashMap<>(instance);
                one.putIfAbsent("name", name);
                listed.add(one);
            });
            return sync(listed);
        }
        if ("POST".equals(method) && path.equals("/1.0/instances")) {
            if (this.refuseNextCreate) {
                this.refuseNextCreate = false;
                return error(500, "Failed creating instance from image: Unpack failed: Failed to run: tar: Unexpected"
                    + " EOF in archive");
            }
            if (this.fillPoolOnNextCreate) {
                this.fillPoolOnNextCreate = false;
                return error(500, "Failed creating instance from image: Unable to unpack image, run out of disk space");
            }
            if (this.loseNextCreate) {
                this.loseNextCreate = false;
                throw new IOException("the connection to the daemon was reset");
            }
            Map<String, Object> body = parse(jsonBody);
            this.lastCreateBody = body;
            // The daemon fetches a pinned build its store lacks before it makes anything (measured on Incus 7.3).
            if (body.get("source") instanceof Map<?, ?> source && source.get("fingerprint") instanceof String build
                    && source.get("server") != null && !this.imageStore.contains(build)) {
                if (this.unofferedBuilds.contains(build)) {
                    return failedAsync("Failed getting remote image info: Failed getting image: The requested image"
                        + " couldn't be found");
                }
                this.imageStore.add(build);
            }
            Map<String, Object> raced = this.takesNextCreateName;
            if (raced != null) {
                this.takesNextCreateName = null;
                String asked = String.valueOf(body.get("name"));
                this.instances.put(asked, raced);
                return error(500, "Instance \"" + asked + "\" already exists");
            }
            Map<String, Object> stored = new LinkedHashMap<>(body);
            // A copy holds its source's devices under the body's overrides, as the daemon makes it.
            if (body.get("source") instanceof Map<?, ?> source && "copy".equals(source.get("type"))
                    && this.instances.get(String.valueOf(source.get("source"))) instanceof Map<?, ?> original
                    && original.get("devices") instanceof Map<?, ?> carried) {
                Map<String, Object> devices = new LinkedHashMap<>();
                carried.forEach((key, value) -> devices.put(String.valueOf(key), value));
                if (body.get("devices") instanceof Map<?, ?> overrides) {
                    overrides.forEach((key, value) -> devices.put(String.valueOf(key), value));
                }
                stored.put("devices", devices);
            }
            stored.put("architecture", "x86_64");
            stored.put("ephemeral", false);
            stored.put("description", "");
            this.instances.put(String.valueOf(body.get("name")), stored);
            noteRootSize(String.valueOf(body.get("name")), stored);
            if (this.dropNextCreate) {
                this.dropNextCreate = false;
                throw new IOException("the connection to the daemon was reset");
            }
            return async();
        }
        // An export's temporary backup object: made, its export streamed (exchangeDownload), and deleted again.
        if (path.matches("/1\\.0/instances/[^/]+/backups(/[^/]+)?")
                && ("POST".equals(method) || "DELETE".equals(method))) {
            return async();
        }
        if ("POST".equals(method) && path.endsWith("/exec")) {
            this.execAttempted = true;
            return async();
        }
        if ("PUT".equals(method) && path.endsWith("/state")) {
            // The daemon's start-time check of a NAT proxy (measured on Incus 7.3): its connect address must be one of
            // the instance's static IPv4 addresses, which an import never validates.
            Map<String, Object> body = parse(jsonBody);
            String name = path.substring("/1.0/instances/".length(), path.length() - "/state".length());
            this.stateChanges.add(body.get("action") + " timeout=" + ((Number) body.get("timeout")).intValue()
                + " force=" + body.get("force"));
            if ("stop".equals(body.get("action")) && !Boolean.TRUE.equals(body.get("force"))
                    && this.refuseNextGracefulStop) {
                this.refuseNextGracefulStop = false;
                return failedAsync("Failed shutting down instance, status is \"Running\": the guest did not power off"
                    + " in time");
            }
            String refused = "start".equals(body.get("action")) ? natRefusal(this.instances.get(name)) : null;
            String emulator = "start".equals(body.get("action")) ? this.refuseNextStart : null;
            if (emulator != null) {
                this.refuseNextStart = null;
                return failedAsync(emulator);
            }
            return refused == null ? async() : error(400, refused);
        }
        if ("DELETE".equals(method) && path.startsWith("/1.0/instances/")
                && path.indexOf('/', "/1.0/instances/".length()) < 0) {
            // A destroy's delete: an absent workload answers 404 like a real daemon, which the driver reads as gone.
            return this.instances.remove(path.substring("/1.0/instances/".length())) == null
                ? notFound("Instance not found") : async();
        }
        if ("PUT".equals(method) && path.startsWith("/1.0/instances/")) {
            if (this.loseNextInstanceEdit) {
                this.loseNextInstanceEdit = false;
                throw new IOException("the connection to the daemon was reset");
            }
            if (this.interruptNextEdit) {
                this.interruptNextEdit = false;
                throw new InterruptedIOException("the call to the daemon was interrupted");
            }
            long slow = this.slowNextEditMs;
            if (slow > 0) {
                this.slowNextEditMs = 0;
                Runnable meanwhile = this.whileSlowEdit;
                if (meanwhile != null) {
                    this.whileSlowEdit = null;
                    meanwhile.run();
                }
                // A socket that does not answer blocks its caller, holding whatever it holds: a latch nothing opens,
                // never a pace, which refuses inside a write transaction as a real read never does.
                ThreadWaits.opened(new CountDownLatch(1), Duration.ofMillis(Math.min(slow, timeoutMs)));
                if (slow > timeoutMs) {
                    throw new SocketTimeoutException("the daemon did not answer within " + timeoutMs + " ms");
                }
            }
            // MERGE, never replace: a real daemon's PUT rewrites the MUTABLE definition
            // (config, devices, profiles, description) and leaves the immutable identity
            // -- notably `type` -- exactly where it was. Replacing the stored map dropped
            // it, so the SECOND converge of one instance read type=null and the driver's
            // flavour guard refused a workload it had itself just written.
            Map<String, Object> body = parse(jsonBody);
            String name = path.substring("/1.0/instances/".length());
            // A snapshot restore rides the same PUT: never merged into the definition.
            if (body.get("restore") != null) {
                if (this.busyRestores > 0) {
                    this.busyRestores--;
                    return failedAsync("Failed to create instance restore operation: Instance is busy running a"
                        + " \"stop\" operation");
                }
                this.restoresTaken.add(name + "@" + body.get("restore"));
                this.unreadDefinitions = this.unreadAfterNextRestore;
                this.unreadAfterNextRestore = 0;
                Map<String, Object> snapshot = this.snapshotDefinitions.get(name + "/" + body.get("restore"));
                if (snapshot != null && this.instances.get(name) != null) {
                    Map<String, Object> restored = new LinkedHashMap<>(this.instances.get(name));
                    restored.put("devices", parse(Json.stringify(snapshot.get("devices"))));
                    this.instances.put(name, restored);
                    noteRootSize(name, restored);
                }
                return async();
            }
            String refused = this.refusedInstanceEdits.poll();
            if (refused != null) {
                Http11.Raw failed = failedAsync(refused);
                Runnable then = this.onRefusedEdit;
                if (then != null) then.run();
                return failed;
            }
            Map<String, Object> before = this.instances.getOrDefault(name, Map.of());
            Map<String, Object> stored = new LinkedHashMap<>(before);
            stored.putAll(body);
            keepNicAddress(before, stored);
            this.instances.put(name, stored);
            noteRootSize(name, body);
            noteRootCleared(name, before, body);
            if (this.interruptAfterNextEdit) {
                this.interruptAfterNextEdit = false;
                throw new InterruptedIOException("the wait for the daemon's answer was interrupted");
            }
            return async();
        }
        if ("GET".equals(method) && path.matches("/1\\.0/instances/[^/]+/logs/[^/]+")) {
            String log = this.instanceLogs.get(path.substring("/1.0/instances/".length()).replace("/logs/", "/"));
            return log == null ? notFound("Log file not found") : raw(200, log);
        }
        if ("GET".equals(method) && path.startsWith("/1.0/instances/")
                && path.endsWith("/state")) {
            String name = path.substring("/1.0/instances/".length(),
                path.length() - "/state".length());
            if (!this.instances.containsKey(name)) {
                return notFound("Instance not found");
            }
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("status", this.instanceStatus);
            if (this.instanceNetworks.containsKey(name)) {
                state.put("network", this.instanceNetworks.get(name));
            }
            return sync(state);
        }
        if ("GET".equals(method) && path.matches("/1\\.0/instances/[^/]+/snapshots/[^/]+")) {
            String key = path.substring("/1.0/instances/".length()).replace("/snapshots/", "/");
            Map<String, Object> snapshot = this.snapshotDefinitions.get(key);
            int after = this.failSnapshotReadAfter;
            if (after >= 0) {
                this.failSnapshotReadAfter = after - 1;
                if (after == 0) {
                    return error(500, "the snapshot " + key + " could not be read");
                }
            }
            return snapshot == null ? notFound("Snapshot not found") : sync(snapshot);
        }
        if ("GET".equals(method) && path.startsWith("/1.0/instances/")
                && !path.contains("/state") && !path.contains("/exec")) {
            String name = path.substring("/1.0/instances/".length());
            Map<String, Object> instance = this.instances.get(name);
            if (instance != null && this.definitionsUnreadable) {
                return error(500, "the definition of " + name + " could not be read");
            }
            if (instance != null && this.unreadDefinitions > 0) {
                this.unreadDefinitions--;
                Http11.Raw failed = error(500, "the definition of " + name + " could not be read");
                Runnable then = this.onUnreadDefinition;
                if (then != null) then.run();
                return failed;
            }
            return instance == null ? notFound("Instance not found") : sync(instance);
        }
        if ("GET".equals(method) && path.matches("/1\\.0/operations/.+/wait")) {
            String operation = path.substring(0, path.length() - "/wait".length());
            long slowWait = this.slowNextOperationWaitMs;
            if (slowWait > 0) {
                this.slowNextOperationWaitMs = 0;
                ThreadWaits.opened(new CountDownLatch(1), Duration.ofMillis(Math.min(slowWait, timeoutMs)));
                if (slowWait > timeoutMs) {
                    throw new SocketTimeoutException("the daemon did not answer within " + timeoutMs + " ms");
                }
            }
            String failed = this.failedOperations.get(operation);
            Map<String, Object> operationResult = new LinkedHashMap<>();
            operationResult.put("status_code", failed == null ? 200 : 400);
            operationResult.put("status", failed == null ? "Success" : "Failure");
            operationResult.put("description", "fake operation");
            operationResult.put("err", failed == null ? "" : failed);
            operationResult.put("metadata", this.operationMetadata.getOrDefault(operation, Map.of()));
            return sync(operationResult);
        }
        if ("GET".equals(method) && path.equals("/1.0")) {
            return sync(Map.of("api_version", "1.0", "environment", Map.of("architectures", List.of("x86_64")),
                "config", new LinkedHashMap<>(this.serverConfig)));
        }
        if ("PATCH".equals(method) && path.equals("/1.0")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) parse(jsonBody).get("config");
            for (Map.Entry<String, Object> entry : config.entrySet()) {
                String value = String.valueOf(entry.getValue());
                if (value.isEmpty() && this.busyStoreUnsets > 0 && this.serverConfig.containsKey(entry.getKey())) {
                    this.busyStoreUnsets--;
                    return error(500, "Failed to umount storage volume \"" + this.serverConfig.get(entry.getKey())
                        + "\": In use");
                }
                if (!value.isEmpty() && this.failNextStoreMove != null) {
                    Runnable half = this.failNextStoreMove;
                    this.failNextStoreMove = null;
                    half.run();
                    return error(500, "Failed to move data over to directory \"" + value + "\": Failed to run:"
                        + " rsync: [receiver] write failed: Disk quota exceeded (122)");
                }
                if (value.isEmpty()) {
                    this.serverConfig.remove(entry.getKey());
                } else {
                    this.serverConfig.put(entry.getKey(), value);
                }
            }
            return sync(Map.of());
        }
        if ("GET".equals(method) && path.equals("/1.0/resources") && this.resources != null) {
            return sync(this.resources);
        }
        if ("DELETE".equals(method) && path.startsWith("/1.0/images/")) {
            return this.importedImages.remove(path.substring("/1.0/images/".length())) == null
                ? notFound("Image not found") : async();
        }
        throw new IOException("FakeIncusTransport: unhandled " + method + " " + path);
    }

    private Http11.Raw async() {
        String opPath = "/1.0/operations/op-" + (++this.operationCounter);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", "async");
        envelope.put("operation", opPath);
        envelope.put("metadata", Map.of());
        return raw(202, Json.stringify(envelope));
    }

    /** An operation the daemon accepted and that fails with {@code err}, as its wait then answers. */
    private Http11.Raw failedAsync(String err) {
        Http11.Raw accepted = async();
        this.failedOperations.put("/1.0/operations/op-" + this.operationCounter, err);
        return accepted;
    }

    private static Http11.Raw sync(Object metadata) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", "sync");
        envelope.put("metadata", metadata);
        return raw(200, Json.stringify(envelope));
    }

    private static Http11.Raw notFound(String message) {
        return error(404, message);
    }

    private static Http11.Raw error(int status, String message) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", "error");
        envelope.put("error_code", status);
        envelope.put("error", message);
        return raw(status, Json.stringify(envelope));
    }

    /** Every stored object of one store as the recursed listing answers it, each with its derived used_by. */
    private List<Object> withUsedBy(Map<String, Object> store, boolean acl) {
        return store.entrySet().stream().map(entry -> withUsedBy(entry.getKey(), entry.getValue(), acl)).toList();
    }

    @SuppressWarnings("unchecked")
    private Object withUsedBy(String name, Object stored, boolean acl) {
        Map<String, Object> read = new LinkedHashMap<>((Map<String, Object>) stored);
        read.put("used_by", usedBy(name, acl));
        return read;
    }

    /** The instances whose NICs name this ACL (security.acls) or sit on this network, as the daemon lists them. */
    private List<String> usedBy(String name, boolean acl) {
        List<String> users = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> instance : this.instances.entrySet()) {
            if (!(instance.getValue().get("devices") instanceof Map<?, ?> devices)) {
                continue;
            }
            for (Object device : devices.values()) {
                if (!(device instanceof Map<?, ?> nic) || !"nic".equals(nic.get("type"))) {
                    continue;
                }
                boolean uses = acl
                    ? nic.get("security.acls") instanceof String acls && List.of(acls.split(",")).contains(name)
                    : name.equals(nic.get("network"));
                if (uses) {
                    users.add("/1.0/instances/" + instance.getKey());
                    break;
                }
            }
        }
        return users;
    }

    private static Http11.Raw raw(int status, String body) {
        return new Http11.Raw(status, Map.of(), body.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) throws IOException {
        try {
            return (Map<String, Object>) new Dry().parse(json);
        } catch (Exception malformed) {
            throw new IOException("FakeIncusTransport: bad JSON body: " + json, malformed);
        }
    }

    /** @return the custom volumes of one of the fake's two pools, null for a pool it does not hold */
    private @Nullable Map<String, Map<String, Object>> volumesOf(String pool) {
        return switch (pool) {
            case "default-pool" -> this.customVolumes;
            case SECOND_POOL -> this.secondPoolHeld ? this.secondPoolVolumes : null;
            default -> null;
        };
    }

    @Override
    public Http11.Raw exchangeUpload(String method, String pathAndQuery, Path bodyFile,
                                     String contentType, Map<String, String> extraHeaders,
                                     long timeoutMs) throws IOException {
        // The ISO import lane: a streamed POST onto the custom-volume collection with
        // the name/type headers, exactly the wire shape IncusClient.importIsoVolume
        // sends. Anything else stays a loud gap.
        if ("POST".equals(method)
                && pathAndQuery.equals("/1.0/storage-pools/default-pool/volumes/custom")
                && extraHeaders != null && "iso".equals(extraHeaders.get("X-Incus-Type"))) {
            String name = extraHeaders.get("X-Incus-Name");
            Map<String, Object> volume = new LinkedHashMap<>();
            volume.put("name", name);
            volume.put("content_type", "iso");
            // The daemon states an ISO volume's size in bytes (measured on daystrom 2026-12-05).
            volume.put("config", Map.of("size", String.valueOf(Files.size(bodyFile))));
            this.customVolumes.put(name, volume);
            return async();
        }
        if ("POST".equals(method) && pathAndQuery.equals("/1.0/instances") && extraHeaders != null
                && extraHeaders.get("X-Incus-Name") != null) {
            return importInstance(bodyFile, extraHeaders);
        }
        throw new UnsupportedOperationException("not exercised by this journey: "
            + method + " " + pathAndQuery);
    }

    /**
     * The image import lane: a composed multipart upload onto the image collection, its parts named as a real daemon
     * reads them; the rootfs part is kept by the fingerprint the operation answers with.
     */
    @Override
    public Http11.Raw exchangeUpload(String method, String pathAndQuery, UploadBody body, String contentType,
                                     Map<String, String> extraHeaders, long timeoutMs) throws IOException {
        if (!"POST".equals(method) || !pathAndQuery.equals("/1.0/images")
                || !contentType.startsWith("multipart/form-data; boundary=")) {
            throw new UnsupportedOperationException("not exercised by this journey: " + method + " " + pathAndQuery);
        }
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        UploadHold hold = this.holdNextUpload;
        this.holdNextUpload = null;
        body.writeTo(hold == null ? sent : hold.around(sent));
        byte[] bytes = sent.toByteArray();
        if (bytes.length != body.length()) {
            return error(400, "the upload declared " + body.length() + " bytes and sent " + bytes.length);
        }
        String boundary = "--" + contentType.substring("multipart/form-data; boundary=".length());
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        this.lastUploadParts.clear();
        byte[] rootfs = null;
        Map<String, String> properties = new LinkedHashMap<>();
        for (int at = text.indexOf(boundary); at >= 0; ) {
            int next = text.indexOf("\r\n" + boundary, at + boundary.length());
            if (next < 0) {
                break;
            }
            int headEnd = text.indexOf("\r\n\r\n", at);
            String head = text.substring(at, headEnd);
            String name = head.substring(head.indexOf("name=\"") + 6, head.indexOf('"', head.indexOf("name=\"") + 6));
            this.lastUploadParts.add(name);
            if (name.startsWith("rootfs")) {
                rootfs = Arrays.copyOfRange(bytes, headEnd + 4, next);
            } else if (name.equals("metadata")) {
                // The metadata tar is uncompressed, so its metadata.yaml's quoted property lines read straight off it.
                Matcher property = Pattern.compile("\n  ([\\w.]+): \"([^\"]*)\"\n")
                    .matcher(text.substring(headEnd + 4, next));
                for (int from = 0; property.find(from); from = property.end() - 1) {
                    properties.put(property.group(1), property.group(2));
                }
            }
            at = next + 2;
        }
        this.imageUploads++;
        String fingerprint = "fp-imported-" + this.imageUploads;
        this.lastRootfs = rootfs == null ? new byte[0] : rootfs;
        this.importedImages.put(fingerprint, this.lastRootfs);
        this.imageProperties.put(fingerprint, properties);
        if (this.dropNextUploadAnswer) {
            this.dropNextUploadAnswer = false;
            throw new IOException("the daemon's answer to the upload never came");
        }
        if (this.fillStoreOnNextUpload) {
            this.fillStoreOnNextUpload = false;
            this.importedImages.remove(fingerprint);
            return failedAsync("write /var/lib/incus/images/incus_build_1834321963/incus_tar_986844189: disk quota"
                + " exceeded");
        }
        Http11.Raw answer = async();
        this.operationMetadata.put("/1.0/operations/op-" + this.operationCounter, Map.of("fingerprint", fingerprint));
        return answer;
    }

    /**
     * The instance import lane. The fake's "export tarball" is the exported definition as JSON (what
     * {@link #instances} holds); the device overrides merge per key, and every NIC is validated against the networks
     * and ACLs this daemon holds, as a real daemon refuses an import naming one it does not have.
     */
    @SuppressWarnings("unchecked")
    private Http11.Raw importInstance(Path archive, Map<String, String> headers) throws IOException {
        Map<String, Object> definition = new LinkedHashMap<>(parse(Files.readString(archive)));
        Map<String, Object> devices = new LinkedHashMap<>();
        if (definition.get("devices") instanceof Map<?, ?> exported) {
            exported.forEach((key, value) -> devices.put(String.valueOf(key),
                new LinkedHashMap<>((Map<String, Object>) value)));
        }
        String overrides = headers.get("X-Incus-devices");
        if (overrides != null) {
            for (String entry : overrides.split(" ")) {
                String[] parts = entry.split(",", 2);
                String[] keyValue = parts[1].split("=", 2);
                // The daemon refuses an override of a device the export does not carry (measured: "Invalid device
                // type"), and an empty value unsets the key.
                Map<String, Object> device = (Map<String, Object>) devices.get(parts[0]);
                if (device == null) {
                    return error(400, "Failed importing backup: Failed creating instance record: Invalid device type \"\"");
                }
                if (keyValue[1].isEmpty()) {
                    device.remove(keyValue[0]);
                } else {
                    device.put(keyValue[0], keyValue[1]);
                }
            }
        }
        for (Map.Entry<String, Object> device : devices.entrySet()) {
            Map<String, Object> nic = (Map<String, Object>) device.getValue();
            if (!"nic".equals(nic.get("type"))) {
                continue;
            }
            Object network = nic.get("network");
            if (network != null && !"incusbr0".equals(network) && !this.networkStore.containsKey(network)) {
                return error(400, "Failed creating instance record: Failed initializing instance: Invalid devices:"
                    + " Device validation failed for \"" + device.getKey() + "\": Failed to load network \""
                    + network + "\" for project \"default\": Network not found");
            }
            if (network != null && nic.get("nictype") != null) {
                return error(400, "Failed creating instance record: Failed initializing instance: Invalid devices:"
                    + " Device validation failed for \"" + device.getKey() + "\": Cannot use \"nictype\" property in"
                    + " conjunction with \"network\" property");
            }
            if (nic.get("nictype") != null) {
                for (String key : nic.keySet()) {
                    if (key.startsWith("security.acls")) {
                        return error(400, "Failed creating instance record: Failed initializing instance: Invalid"
                            + " devices: Device validation failed for \"" + device.getKey() + "\": Invalid device"
                            + " option \"" + key + "\"");
                    }
                }
            }
            // A NIC on a host interface (nictype + parent) names one THIS host has, or the daemon refuses it.
            if (nic.get("parent") instanceof String parent && !this.networkStore.containsKey(parent)) {
                return error(400, "Failed creating instance record: Failed initializing instance: Invalid devices:"
                    + " Device validation failed for \"" + device.getKey() + "\": Parent device \"" + parent
                    + "\" doesn't exist");
            }
            if (nic.get("security.acls") instanceof String acl && !this.aclStore.containsKey(acl)) {
                return error(400, "Failed creating instance record: Network ACL \"" + acl + "\" does not exist");
            }
            if (BRIDGE.equals(network) && nic.get("ipv4.address") instanceof String address
                    && !inBridgeSubnet(address)) {
                return error(400, "Failed creating instance record: Failed initializing instance: Invalid devices:"
                    + " Device validation failed for \"" + device.getKey() + "\": Device IP address \"" + address
                    + "\" not within network \"" + BRIDGE + "\" subnet");
            }
        }
        String name = headers.get("X-Incus-Name");
        definition.put("name", name);
        definition.put("devices", devices);
        this.instances.put(name, definition);
        return async();
    }

    /** The bridge's leases as the daemon lists them: its gateway, every NIC's static address, the dynamic ones. */
    private List<Map<String, Object>> leases() {
        List<Map<String, Object>> leases = new ArrayList<>();
        leases.add(Map.of("address", this.bridgeAddress.substring(0, this.bridgeAddress.indexOf('/')),
            "hostname", BRIDGE + ".gw", "type", "gateway"));
        this.instances.forEach((name, instance) -> {
            if (instance.get("devices") instanceof Map<?, ?> devices && devices.get("eth0") instanceof Map<?, ?> nic
                    && nic.get("ipv4.address") instanceof String address) {
                leases.add(Map.of("address", address, "hostname", name, "type", "static"));
            }
        });
        leases.addAll(this.dynamicLeases);
        return leases;
    }

    /** Whether an address lies in the bridge's /24 (the only prefix this fake hands out). */
    private boolean inBridgeSubnet(String address) {
        String gateway = this.bridgeAddress.substring(0, this.bridgeAddress.indexOf('/'));
        return address.substring(0, address.lastIndexOf('.')).equals(gateway.substring(0, gateway.lastIndexOf('.')));
    }

    /** The refusal a start meets for a NAT proxy connecting anywhere but the instance's static address, or null. */
    private static String natRefusal(Map<String, Object> instance) {
        if (instance == null || !(instance.get("devices") instanceof Map<?, ?> devices)) {
            return null;
        }
        Object pinned = devices.get("eth0") instanceof Map<?, ?> nic ? nic.get("ipv4.address") : null;
        for (Map.Entry<?, ?> entry : devices.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> device && "proxy".equals(device.get("type"))
                    && "true".equals(device.get("nat"))) {
                String connect = String.valueOf(device.get("connect"));
                String host = connect.substring(connect.indexOf(':') + 1, connect.lastIndexOf(':'));
                if (!host.equals(pinned)) {
                    return "Failed to start device \"" + entry.getKey() + "\": Connect IP \"" + host
                        + "\" must be one of the instance's static IPv4 addresses";
                }
            }
        }
        return null;
    }

    /**
     * eth0's address as the daemon keeps it across a definition write (measured on daystrom 2026-12-05, Incus 7.3): a
     * pinned {@code hwaddr} empties {@code volatile.eth0.hwaddr}; a NIC whose type changed while the daemon held an
     * address for it, or whose pin was dropped, gets a freshly minted one.
     *
     * AIDEV-NOTE: the fake mints no address at create, so a step that needs one sets volatile.eth0.hwaddr itself and
     * every other journey's definitions stay as they were.
     */
    @SuppressWarnings("unchecked")
    private void keepNicAddress(Map<String, Object> before, Map<String, Object> after) {
        if (!(after.get("config") instanceof Map<?, ?> written) || !(after.get("devices") instanceof Map<?, ?> devices)) {
            return;
        }
        String key = "volatile.eth0.hwaddr";
        Map<String, Object> config = new LinkedHashMap<>((Map<String, Object>) written);
        Object was = before.get("devices") instanceof Map<?, ?> old ? old.get("eth0") : null;
        Object now = devices.get("eth0");
        if (now instanceof Map<?, ?> nic && nic.get("hwaddr") instanceof String pin && !pin.isBlank()) {
            config.remove(key);
        } else if (was instanceof Map<?, ?> old && now instanceof Map<?, ?> nic
                && ((old.get("hwaddr") instanceof String pinned && !pinned.isBlank())
                    || (config.containsKey(key) && !nicType(old).equals(nicType(nic))))) {
            config.put(key, String.format("10:66:6a:00:00:%02x", ++this.mintedMacs));
        } else {
            return;
        }
        after.put("config", config);
    }

    /** @return the NIC's type as the daemon derives it: its own nictype, bridged on a managed network */
    private static String nicType(Map<?, ?> nic) {
        return nic.get("nictype") instanceof String type ? type : nic.containsKey("network") ? "bridged" : "";
    }

    /** @return one pool as the daemon lists it, with its source where {@link #poolSources} names one */
    private Map<String, Object> pool(String name, String driver) {
        Map<String, Object> pool = new LinkedHashMap<>(Map.of("name", name, "driver", driver, "status", "Created"));
        String source = this.poolSources.get(name);
        if (source != null) {
            pool.put("config", Map.of("source", source));
        }
        return pool;
    }

    @Override
    public Http11.Raw exchangeDownload(String method, String pathAndQuery,
                                       Path destination, long maxBytes, long timeoutMs) throws IOException {
        if ("GET".equals(method) && pathAndQuery.matches("/1\\.0/instances/[^/]+/backups/[^/]+/export")) {
            Files.writeString(destination, "the exported instance\n");
            return new Http11.Raw(200, Map.of(), new byte[0]);
        }
        throw new UnsupportedOperationException("not exercised by this journey");
    }

    @Override
    public IncusWebSocket openWebSocket(String pathAndQuery, long connectTimeoutMs) {
        throw new UnsupportedOperationException("not exercised by this journey");
    }

    @Override
    public String describe() {
        return "fake-incus-transport";
    }

    /** Notes the root size a create or definition write carries, for a test that models the pool's limit. */
    private void noteRootSize(String name, Map<String, Object> written) {
        if (written.get("devices") instanceof Map<?, ?> devices && devices.get("root") instanceof Map<?, ?> root
                && root.get("size") != null) {
            synchronized (this.rootSizesWritten) {
                this.rootSizesWritten.add(name + " " + root.get("size"));
            }
        }
    }

    /** Notes a definition write that took the size off a root that had one, as {@code <name> none}. */
    private void noteRootCleared(String name, Map<String, Object> before, Map<String, Object> written) {
        if (before.get("devices") instanceof Map<?, ?> held && held.get("root") instanceof Map<?, ?> was
                && was.get("size") != null && written.get("devices") instanceof Map<?, ?> devices
                && devices.get("root") instanceof Map<?, ?> root && root.get("size") == null) {
            synchronized (this.rootSizesWritten) {
                this.rootSizesWritten.add(name + " none");
            }
        }
    }
}

