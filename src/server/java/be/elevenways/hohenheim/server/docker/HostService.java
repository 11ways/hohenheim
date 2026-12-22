package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.util.DatasourceScoped;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The multi-server inventory: persists Docker hosts ({@link HostModel}) and builds a
 * {@link DockerClient} for each. The implicit {@code local} host is ensured to exist; remote hosts
 * are reached over SSH.
 *
 * AIDEV-NOTE: the admin LIST reads STORED host state -- it renders the host ROWS through
 * {@code ServerResource.statusCellOf} and never probes a daemon, because the old
 * per-render serial probe (8s ceiling PER
 * host) hung the page on one down remote and its exception-to-null swallowing made
 * host-down, bad-key, host-key-changed, docker-absent and DNS failure one
 * indistinguishable state with ZEROED capacity -- worse than unknown, because an
 * allocator reading cpus=0 treats an unreachable host as an empty one. Live probes
 * are explicit ({@link #probeAndStore}) and always PERSIST their typed outcome.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public class HostService extends DatasourceScoped {

    /**
     * The NAME of the implicit local host row -- a host name, never a mode.
     *
     * AIDEV-NOTE: {@link HostModel#LOCAL_HOST_NAME} is its one home; it is spelled like
     * {@link HostMode#LOCAL}'s token because production rows carry it that way, but the
     * two answer different questions: compare a host NAME against this, and read a MODE
     * through {@link HostMode#of}.
     */
    public static final String LOCAL_HOST_NAME = HostModel.LOCAL_HOST_NAME;

    // Short deadline for an explicit reachability probe so a down remote can't hang long.
    private static final long PING_TIMEOUT_MS = 8000;

    public HostService() {
        super(null);
    }

    public HostService(Datasource datasource) {
        super(datasource);
    }

    private static HostModel model() {
        return Models.get(HostModel.class);
    }

    /** Ensure the implicit local host has a record (idempotent; delegates to THE derivation). */
    public void ensureLocal() {
        exec(HostModel::localHostId);
    }

    /** A server with its LIVE reachability and host resource snapshot (explicit probes only). */
    public record Summary(String name, String mode, String sshTarget, boolean reachable,
                          int cpus, long memoryBytes, int containersRunning, int containersTotal,
                          int images, String daemonVersion, String operatingSystem,
                          String osType, String architecture,
                          @Nullable String errorKind, @Nullable String errorDetail) {}

    /**
     * LIVE-probe one named server and PERSIST the typed outcome on its record
     * (last_seen_at on success, last_error_kind/last_error on failure), so even an
     * on-demand probe leaves durable evidence. Null when the server is unknown.
     */
    public @Nullable Summary probeAndStore(String name) {
        if (LOCAL_HOST_NAME.equals(name)) {
            ensureLocal();
        }
        Row row = query(() -> model().findByName(name));
        if (row == null) {
            return null;
        }
        HostProbe.Outcome outcome = HostModel.isIncus(row) ? probeIncus(row) : probe(row);
        if (outcome.reachable()) {
            DiskSpace disk = HostDisk.measure(name);
            HostStorage.Read storage = HostStorage.read(name);
            exec(() -> HostProbe.recordSuccess(name, outcome.info(), disk, null, storage));
        } else {
            exec(() -> HostProbe.recordFailure(name, outcome));
        }
        return summaryOf(row, outcome);
    }

    /** Just the server names (no reachability probe), for form dropdowns. */
    public List<String> names() {
        List<String> names = new ArrayList<>();
        for (Row row : query(() -> model().find().all())) {
            names.add(row.get(HostModel.NAME));
        }
        return names;
    }

    /**
     * Just the names of the hosts that actually run a Docker daemon.
     *
     * AIDEV-NOTE: a Docker-tier sweep must iterate THIS, never {@link #names()}. An Incus
     * host has no Docker daemon at all ({@code transportFor} refuses it by name), so a
     * sweep over every row turns that refusal into a probe FAILURE and stamps the host
     * UNREACHABLE, overwriting the host's real last_error. It no longer takes the
     * QUARANTINE verdict with it -- that moved to its own column (M078), which no probe
     * path writes -- but a structural non-answer recorded as a probe verdict is still a
     * lie about a host nobody swept.
     */
    public List<String> dockerNames() {
        List<String> names = new ArrayList<>();
        for (Row row : query(() -> model().find().all())) {
            if (!HostModel.isIncus(row)) {
                names.add(row.get(HostModel.NAME));
            }
        }
        return names;
    }

    /**
     * A DockerClient for a server id, through the same row and refusals as {@link #clientFor(String)}: the local host
     * included, so a local row declaring the incus runtime is refused rather than aimed at this machine's daemon.
     */
    public DockerClient clientFor(int serverId) {
        return clientFor(query(() -> HostModel.nameOf(serverId)));
    }

    /** A DockerClient for the named server (local socket or remote over SSH). */
    public DockerClient clientFor(String name) {
        return new DockerClient(transportFor(name));
    }

    /**
     * The raw daemon transport for a named server -- the streaming lane an interactive
     * shell rides.
     *
     * AIDEV-NOTE: it exists because a PTY exec is a STREAM, not a round trip, and
     * {@link DockerClient} keeps its own transport private. Same row lookup and same
     * refusals as {@link #clientFor}, so the two can never address different daemons.
     *
     * @throws IllegalArgumentException for an unknown host, or one declaring the incus
     *         runtime (which addresses no Docker daemon at all)
     */
    public DockerTransport transportFor(String name) {
        Row row = query(() -> model().findByName(name));
        if (row == null && LOCAL_HOST_NAME.equals(name)) {
            // The local daemon always exists; its row is bookkeeping that used
            // to appear only once an admin FORM rendered (ensureLocal), so a
            // restore/backup on a fresh install 500ed with "No server named
            // 'local'" before anyone opened the databases form.
            ensureLocal();
            row = query(() -> model().findByName(name));
        }
        if (row == null) {
            throw new IllegalArgumentException("No server named '" + name + "'");
        }
        return transportFor(row);
    }

    /** @return the stored SSH target for a named remote server, or null for unknown/local */
    public String sshTarget(String name) {
        Row row = query(() -> model().findByName(name));
        return row != null ? row.get(HostModel.SSH_TARGET) : null;
    }

    /** Register (or update) a remote SSH server. */
    public void add(String name, String sshTarget) {
        exec(() -> {
            HostModel model = model();
            Row row = model.findByName(name);
            boolean made = row == null;
            if (made) {
                row = model.createEmptyRow();
                row.set(HostModel.NAME, name);
            }
            row.set(HostModel.MODE, HostMode.SSH.token());
            row.set(HostModel.SSH_TARGET, sshTarget);
            if (made) {
                model.save(row);
            } else {
                ServerRecords.saveSet(row);
            }
        });
    }

    /**
     * Remove a server; the implicit local host (the machine itself) cannot be removed.
     * HostModel's beforeRemove hook REFUSES the delete while live stacks, databases
     * or instances still reference the host -- on every delete path, not just this one.
     */
    public void remove(String name) {
        if (LOCAL_HOST_NAME.equals(name)) {
            return;
        }
        exec(() -> model().find().where(HostModel.NAME.eq(name)).delete());
    }

    private static DockerTransport transportFor(Row row) {
        // A host that declares the incus runtime addresses NO Docker daemon: falling
        // through to the local unix socket here would aim every "docker" call for that
        // host at THIS machine's daemon -- a wrong-host operation, not an error.
        if (HostModel.isIncus(row)) {
            throw new IllegalArgumentException("Host '" + row.get(HostModel.NAME)
                + "' declares the incus runtime; it has no Docker daemon to address");
        }
        // An unknown or missing mode is REFUSED by HostMode.of: it used to fall through
        // to the local socket, which aimed a remote host's operations at this machine.
        return switch (HostMode.of(row)) {
            // Fails closed (HostKeys.HostTrustException) on an unpinned host or one with
            // no client identity, rather than falling back to ambient ssh trust. Every ordinary
            // call shares the host's one ssh connection (SshMasters); a stream or a long call
            // opens its own.
            case SSH -> new ProcessDockerTransport(
                HostKeys.sharedSshArgv(row, ProcessDockerTransport.DIAL_STDIO),
                HostKeys.sshArgv(row, ProcessDockerTransport.DIAL_STDIO));
            case LOCAL -> DockerClient.localTransport();
        };
    }

    /** One live daemon probe with a TYPED outcome; never a silent null. */
    private static HostProbe.Outcome probe(Row row) {
        try {
            return HostProbe.Outcome.success(
                new DockerClient(transportFor(row), PING_TIMEOUT_MS).info());
        } catch (Exception e) {
            return HostProbe.classify(e);
        }
    }

    /**
     * The Incus probe: {@code GET /1.0} over the pinned+identified lane, refusing an
     * UNTRUSTED answer (any TLS client gets a partial /1.0, so "it answered" alone
     * would be the reports-success shape). The facts are bridged onto the docker-info
     * key spelling {@link #summaryOf} reads -- an in-memory translation, never stored.
     */
    private static HostProbe.Outcome probeIncus(Row row) {
        try {
            IncusClient client = IncusClients.forHost(row);
            Map<String, Object> server = client.server();
            if (!"trusted".equals(server.get("auth"))) {
                return HostProbe.Outcome.failure(HostProbe.FailureKind.UNTRUSTED,
                    "the Incus daemon answers but reports this client '"
                        + server.get("auth") + "'; enroll the client certificate");
            }
            Map<String, Object> environment =
                RawValues.map(server.get("environment"));
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("ServerVersion", environment.get("server_version"));
            info.put("OperatingSystem", environment.get("os_name"));
            info.put("OSType", environment.get("kernel") != null
                ? BlastString.lower(String.valueOf(environment.get("kernel"))) : "");
            info.put("Architecture", environment.get("kernel_architecture"));
            info.putAll(client.resourceTotals().asInfo());
            int running = 0;
            List<Map<String, Object>> instances = client.instances();
            for (Map<String, Object> instance : instances) {
                if ("Running".equalsIgnoreCase(String.valueOf(instance.get("status")))) {
                    running++;
                }
            }
            info.put("Containers", instances.size());
            info.put("ContainersRunning", running);
            return HostProbe.Outcome.success(info);
        } catch (Exception e) {
            return HostProbe.classify(e);
        }
    }

    /**
     * An {@link IncusClient} for the named server; fails closed (HostTrustException)
     * on an unpinned https endpoint or a missing client identity, and refuses a host
     * whose declared runtime is not incus.
     */
    public IncusClient incusClientFor(String name) {
        Row row = query(() -> model().findByName(name));
        if (row == null) {
            throw new IllegalArgumentException("No server named '" + name + "'");
        }
        return IncusClients.forHost(row);
    }

    private static Summary summaryOf(Row row, HostProbe.Outcome outcome) {
        String target = row.get(HostModel.SSH_TARGET);
        Map<String, Object> info = Objects.requireNonNullElse(outcome.info(), Map.of());
        return new Summary(
            row.get(HostModel.NAME),
            row.get(HostModel.MODE),
            target != null ? target : "",
            outcome.reachable(),
            RawValues.intOr(info.get("NCPU"), 0),
            info.get("MemTotal") instanceof Number memory ? memory.longValue() : 0L,
            RawValues.intOr(info.get("ContainersRunning"), 0),
            RawValues.intOr(info.get("Containers"), 0),
            RawValues.intOr(info.get("Images"), 0),
            Objects.toString(info.get("ServerVersion"), ""),
            Objects.toString(info.get("OperatingSystem"), ""),
            Objects.toString(info.get("OSType"), ""),
            Objects.toString(info.get("Architecture"), ""),
            outcome.kind() != null ? outcome.kind().token : null,
            outcome.detail());
    }
}
