package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.util.PortProbe;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.DataSourceException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Attributes every container, volume and network on a Docker daemon to its owning
 * record and REPORTS the result -- it never removes a Docker resource and never
 * applies a label. The classifier is pure (unit-testable without a daemon, the
 * DockerReclaim discipline); the sweeper lists one daemon, classifies, and REPLACES
 * that server's stored findings, which the dashboard attention list reads. Its ONE
 * deletion authority (C6) is over LEDGER ROWS, not Docker resources: a port claim
 * parked in {@code releasing} whose port this sweep OBSERVED free is deleted, closing
 * the reserved-until-observed loop.
 *
 * AIDEV-NOTE: Authority limits are deliberate and load-bearing. Removal: an orphan
 * VOLUME is the one unrecoverable resource (DockerReclaim refuses volumes for the
 * same reason), so removal stays an explicit operator action -- which now EXISTS as
 * OrphanActions.removeOrphan (containers/networks, re-verified live, recorded as a
 * history fact on the HOST record by OrphanActions itself, surfaced on
 * ReconcileFindingResource). Labelling: stamping a label on a
 * NAME match would convert "looks like ours" into "is ours"; label ADOPTION still
 * does not exist because Docker cannot relabel a container or volume in place --
 * adoption means recreate-under-labels, which only the owning tier can do.
 */
public final class DockerReconciler {

    /** Attribution buckets; the model owns the persisted token vocabulary. */
    public enum Bucket {
        OWNED(ReconcileFindingModel.BUCKET_OWNED),
        ORPHANED(ReconcileFindingModel.BUCKET_ORPHANED),
        FOREIGN_KNOWN(ReconcileFindingModel.BUCKET_FOREIGN_KNOWN),
        FOREIGN_COLLIDING(ReconcileFindingModel.BUCKET_FOREIGN_COLLIDING),
        FOREIGN_UNRELATED(ReconcileFindingModel.BUCKET_FOREIGN_UNRELATED);

        public final String token;

        Bucket(String token) {
            this.token = token;
        }
    }

    /** What the attribution was based on. */
    public enum Evidence { OWNER_LABEL, STACK_LABEL, NAME, FOREIGN_LABEL, NONE }

    /** One classified resource. */
    public record Finding(@NonNull String kind, @NonNull String name, @NonNull Bucket bucket,
                          @NonNull Evidence evidence, OwnerLabels.@Nullable Owner owner,
                          @Nullable String detail) {}

    /** The classifier's only window on the database, so the decision stays pure. */
    public interface Records {

        /** @return whether a live (not soft-deleted) record of this model has this primary key */
        boolean liveById(@NonNull Identifier model, @NonNull String id);

        /** @return whether a live record of this model has this natural name (stacks, databases) */
        boolean liveByName(@NonNull Identifier model, @NonNull String name);

        /**
         * @return the identity token of the controller this classification speaks for; a
         *         resource carrying any other token belongs to a DIFFERENT controller,
         *         whatever its record id says
         */
        @NonNull String controllerToken();
    }

    /**
     * Label-key prefixes of recognised third-party conventions. A match means
     * "someone else's, deliberately": it must never raise an alarm, or every dev
     * machine's attention list opens with testcontainers noise and gets ignored.
     */
    private static final List<String> KNOWN_FOREIGN_LABEL_PREFIXES = List.of(
        "org.testcontainers",
        "be.elevenways.zenit.testdatasources",
        "com.docker.compose.project",
        "com.docker.volume.anonymous");

    /** Docker's own networks: present on every daemon, never anyone's. */
    private static final Set<String> BUILTIN_NETWORKS =
        Set.of("bridge", "host", "none", "ingress", "docker_gwbridge");

    public static final String KIND_CONTAINER = "container";
    public static final String KIND_VOLUME = "volume";
    public static final String KIND_NETWORK = "network";

    private DockerReconciler() {}

    // -- classification (pure) ------------------------------------------------

    /**
     * Attribute one resource. Precedence: an explicit owner-label claim, then the
     * stack-name label (pre-owner-label stack resources), then recognised foreign
     * conventions, then our own NAMING schemes (existing volumes can never be
     * relabelled, so name-based attribution is what keeps a pre-label volume whose
     * record died visible as an orphan), then the hohenheim- prefix as a collision.
     *
     * AIDEV-NOTE: the controller check comes BEFORE the record lookup and it must stay
     * there. A record id only means something inside the database that allocated it, so
     * asking "is #1 live?" about another controller's resource is asking the wrong
     * database -- and answering yes is what let one controller treat another's running
     * workload as its own.
     */
    public static @NonNull Finding classify(@NonNull String kind, @NonNull String name,
                                            @Nullable Map<?, ?> labels, @NonNull Records records) {
        OwnerLabels.Owner owner = OwnerLabels.parse(labels);
        if (owner != null) {
            if (!records.controllerToken().equals(owner.controller())) {
                return new Finding(kind, name, Bucket.FOREIGN_COLLIDING, Evidence.OWNER_LABEL,
                    owner, owner.controller() != null
                        ? "another hohenheim controller '" + owner.controller() + "' owns this as "
                            + owner.model() + " #" + owner.id()
                        : "pre-namespace hohenheim resource (no controller label): its record id"
                            + " cannot be attributed to any controller");
            }
            boolean live = records.liveById(owner.model(), owner.id());
            return new Finding(kind, name, live ? Bucket.OWNED : Bucket.ORPHANED,
                Evidence.OWNER_LABEL, owner, owner.model() + " #" + owner.id());
        }

        if (labels != null && labels.get(StackInstances.LEGACY_LABEL_STACK) instanceof String stackName
            && !stackName.isBlank()) {
            boolean live = records.liveByName(StackModel.MODEL_ID, stackName);
            return new Finding(kind, name, live ? Bucket.OWNED : Bucket.ORPHANED,
                Evidence.STACK_LABEL, null, "stack '" + stackName + "'");
        }

        String foreign = knownForeignConvention(labels);
        if (foreign != null) {
            return new Finding(kind, name, Bucket.FOREIGN_KNOWN, Evidence.FOREIGN_LABEL, null, foreign);
        }
        if (KIND_NETWORK.equals(kind) && BUILTIN_NETWORKS.contains(name)) {
            return new Finding(kind, name, Bucket.FOREIGN_KNOWN, Evidence.NAME, null, "docker built-in");
        }

        Finding byName = classifyByNamingScheme(kind, name, records);
        if (byName != null) {
            return byName;
        }

        if (name.startsWith(ControllerScope.PREFIX + "-")) {
            ControllerScope.Scoped scoped = ControllerScope.parse(name);
            String detail;
            if (scoped == null) {
                detail = "hohenheim-prefixed but carries no controller namespace"
                    + " (a pre-namespace resource, or a stranger's)";
            } else if (!scoped.token().equals(records.controllerToken())) {
                detail = "minted by another hohenheim controller '" + scoped.token() + "'";
            } else {
                detail = "hohenheim-prefixed but matches no naming scheme";
            }
            return new Finding(kind, name, Bucket.FOREIGN_COLLIDING, Evidence.NAME, null, detail);
        }
        return new Finding(kind, name, Bucket.FOREIGN_UNRELATED, Evidence.NONE, null, null);
    }

    /**
     * Attribution by our own naming conventions, for resources created before the
     * owner labels existed. Sites key on the record id in the name; databases and
     * stacks key on their unique name column.
     *
     * AIDEV-NOTE: there is deliberately NO {@code instance} scheme here. The instance
     * tier was born AFTER the owner labels, so every genuine instance resource
     * (container AND its volumes) carries them from birth -- a label-less
     * instance-shaped name is by definition not attributably ours and correctly falls
     * through to FOREIGN_COLLIDING. Adding a name fallback would convert "looks like
     * ours" into "is ours" for a tier that never needs it.
     *
     * AIDEV-NOTE: name attribution now runs ONLY on names carrying OUR controller token.
     * A name-keyed scheme reads the record's own name column, which another controller's
     * database can hold too, so an unscoped or foreign-scoped name is never resolved
     * against our records; it falls through to the collision bucket instead.
     */
    private static @Nullable Finding classifyByNamingScheme(String kind, String name, Records records) {
        ControllerScope.Scoped scoped = ControllerScope.parse(name);
        if (scoped == null || !scoped.token().equals(records.controllerToken())) {
            return null;
        }
        String scheme = ControllerScope.PREFIX + "-" + scoped.token() + "-";

        // {scope}site-{id} containers, {scope}site-{id}-vol-{mount} volumes.
        if (name.startsWith(scheme + "site-")) {
            String rest = name.substring((scheme + "site-").length());
            int volMarker = rest.indexOf("-vol-");
            String id = volMarker >= 0 ? rest.substring(0, volMarker) : rest;
            boolean volumeShaped = volMarker >= 0 && KIND_VOLUME.equals(kind);
            boolean containerShaped = volMarker < 0 && KIND_CONTAINER.equals(kind);
            if ((volumeShaped || containerShaped) && id.chars().allMatch(Character::isDigit)
                && !id.isEmpty()) {
                return nameFinding(kind, name, records.liveById(SiteModel.MODEL_ID, id),
                    new OwnerLabels.Owner(SiteModel.MODEL_ID, id, records.controllerToken()));
            }
            return null;   // hohenheim-prefixed, wrong shape -> colliding
        }

        // {scope}db-{name} containers (PRE-LOWERING leftovers only -- a database's engine
        // is an instance since the lowering and carries owner labels from birth) and
        // {scope}db-{name}-data volumes, which are STILL the live naming: the data volume
        // stays keyed to the database record's name so it outlives any runtime row.
        if (name.startsWith(scheme + "db-")) {
            String rest = name.substring((scheme + "db-").length());
            if (KIND_VOLUME.equals(kind) && rest.endsWith("-data")) {
                String dbName = rest.substring(0, rest.length() - "-data".length());
                return nameFinding(kind, name,
                    records.liveByName(DatabaseModel.MODEL_ID, dbName), null);
            }
            if (KIND_CONTAINER.equals(kind)) {
                return nameFinding(kind, name,
                    records.liveByName(DatabaseModel.MODEL_ID, rest), null);
            }
            return null;
        }

        // {scope}dbengine-{name}-data volumes: a SHARED engine's data, keyed to the
        // engine record's name for the same outlives-the-runtime-row reason.
        if (name.startsWith(scheme + ControllerScope.KIND_DB_ENGINE + "-")) {
            String rest = name.substring((scheme + ControllerScope.KIND_DB_ENGINE + "-").length());
            if (KIND_VOLUME.equals(kind) && rest.endsWith("-data")) {
                String engineName = rest.substring(0, rest.length() - "-data".length());
                return nameFinding(kind, name,
                    records.liveByName(DatabaseEngineModel.MODEL_ID, engineName), null);
            }
            return null;
        }

        // {scope}stack-{name} networks, {scope}stack-{name}-{suffix} containers
        // and volumes. The stack name may itself contain dashes, so containers and
        // volumes probe every split point (longest candidate first).
        if (name.startsWith(scheme + "stack-")) {
            String rest = name.substring((scheme + "stack-").length());
            if (KIND_NETWORK.equals(kind)) {
                return nameFinding(kind, name, records.liveByName(StackModel.MODEL_ID, rest), null);
            }
            for (int cut = rest.length(); cut > 0; cut = rest.lastIndexOf('-', cut - 1)) {
                String candidate = rest.substring(0, cut);
                if (records.liveByName(StackModel.MODEL_ID, candidate)) {
                    return nameFinding(kind, name, true, null);
                }
            }
            // Stack-scheme-shaped with no live stack: the record is gone -- the
            // exact situation the orphan bucket exists to surface.
            return nameFinding(kind, name, false, null);
        }

        return null;
    }

    private static Finding nameFinding(String kind, String name, boolean live,
                                       OwnerLabels.@Nullable Owner owner) {
        return new Finding(kind, name, live ? Bucket.OWNED : Bucket.ORPHANED, Evidence.NAME,
            owner, live ? "unlabelled; the label lands on the next recreate" : "no live record");
    }

    private static @Nullable String knownForeignConvention(@Nullable Map<?, ?> labels) {
        if (labels == null) {
            return null;
        }
        for (Object key : labels.keySet()) {
            String text = String.valueOf(key);
            for (String prefix : KNOWN_FOREIGN_LABEL_PREFIXES) {
                if (text.equals(prefix) || text.startsWith(prefix + ".")) {
                    return prefix;
                }
            }
        }
        return null;
    }

    /**
     * Classify raw daemon listings ({@code /containers/json?all=true}, {@code /volumes},
     * {@code /networks} shapes, as {@link DockerClient} returns them).
     */
    public static @NonNull List<Finding> classifyAll(@NonNull List<Object> containers,
                                                     @NonNull List<Object> volumes,
                                                     @NonNull List<Object> networks,
                                                     @NonNull Records records) {
        List<Finding> findings = new ArrayList<>();
        for (Object entry : containers) {
            if (entry instanceof Map<?, ?> summary) {
                String name = containerSummaryName(summary);
                if (name != null) {
                    findings.add(classify(KIND_CONTAINER, name,
                        summary.get("Labels") instanceof Map<?, ?> labels ? labels : null, records));
                }
            }
        }
        for (Object entry : volumes) {
            if (entry instanceof Map<?, ?> volume && volume.get("Name") != null) {
                findings.add(classify(KIND_VOLUME, String.valueOf(volume.get("Name")),
                    volume.get("Labels") instanceof Map<?, ?> labels ? labels : null, records));
            }
        }
        for (Object entry : networks) {
            if (entry instanceof Map<?, ?> network && network.get("Name") != null) {
                findings.add(classify(KIND_NETWORK, String.valueOf(network.get("Name")),
                    network.get("Labels") instanceof Map<?, ?> labels ? labels : null, records));
            }
        }
        return findings;
    }

    /** @return the name of a container as the daemon's list shows it, without its leading slash; null when it has none */
    public static @Nullable String containerSummaryName(@NonNull Map<?, ?> summary) {
        if (summary.get("Names") instanceof List<?> names && !names.isEmpty()) {
            String name = String.valueOf(names.get(0));
            return name.startsWith("/") ? name.substring(1) : name;
        }
        return null;
    }

    // -- the live record resolver --------------------------------------------

    /** {@link Records} answered by the actual models; site liveness honours soft delete. */
    public static final class ModelRecords implements Records {

        @Override
        public @NonNull String controllerToken() {
            return ControllerIdentity.token();
        }

        @Override
        public boolean liveById(@NonNull Identifier model, @NonNull String id) {
            Integer key = RawValues.parsedInt(id);
            if (key == null) {
                return false;
            }
            if (SiteModel.MODEL_ID.equals(model)) {
                return Models.get(SiteModel.class).find()
                    .where(SiteModel.ID.eq(key))
                    .first() != null;
            }
            if (DatabaseModel.MODEL_ID.equals(model)) {
                // A database kept in the trash with a moved app still owns its stopped engine and its data.
                return Models.get(DatabaseModel.class).find().withTrashed()
                    .where(DatabaseModel.ID.eq(key)).first() != null;
            }
            if (StackModel.MODEL_ID.equals(model)) {
                return Models.get(StackModel.class).find()
                    .where(StackModel.ID.eq(key)).first() != null;
            }
            if (InstanceModel.MODEL_ID.equals(model)) {
                // The engine a database kept in the trash keeps is a trashed row whose stopped container stays.
                return Models.get(InstanceModel.class).find()
                    .where(InstanceModel.ID.eq(key))
                    .first() != null || DatabaseInstances.isKept(key);
            }
            // AIDEV-NOTE: a database link network is owned by its attachment row and an app link network by its link
            // row, and the answer is deliberate: liveness is the row's existence, NOT "the row exists and both
            // endpoints are live". The endpoints have their own branches and answer for their own resources; folding
            // them in here would bucket a live link network as an orphan the moment its instance was soft-deleted --
            // and the
            // operator action over that bucket REMOVES the network, which is the severing this branch exists to
            // prevent. Missing the database branch (until 2026-08-09) fell through to the `return false` below and did
            // precisely that to every healthy idblink network; the row's deletion is what orphans the network, so a
            // stale join a sweep missed is surfaced instead of sitting OWNED forever.
            if (InstanceDatabaseModel.MODEL_ID.equals(model)) {
                return Models.get(InstanceDatabaseModel.class).find()
                    .where(InstanceDatabaseModel.ID.eq(key)).first() != null;
            }
            if (InstanceLinkModel.MODEL_ID.equals(model)) {
                return Models.get(InstanceLinkModel.class).find().where(InstanceLinkModel.ID.eq(key)).first() != null;
            }
            if (NetworkModel.MODEL_ID.equals(model)) {
                // The Docker network laid over a network of one's own lives while its network's row does.
                return Models.get(NetworkModel.class).findById(key) != null;
            }
            if (SandboxModel.MODEL_ID.equals(model)) {
                // A sandbox's container and its working folder live while its row does (Sandboxes sweeps the rest).
                return Models.get(SandboxModel.class).findById(key) != null;
            }
            return false;   // a model we cannot resolve is an alarm, not an assumption
        }

        @Override
        public boolean liveByName(@NonNull Identifier model, @NonNull String name) {
            if (DatabaseModel.MODEL_ID.equals(model)) {
                return Models.get(DatabaseModel.class).nameHolder(name) != null;
            }
            if (DatabaseEngineModel.MODEL_ID.equals(model)) {
                return Models.get(DatabaseEngineModel.class).findFirst(DatabaseEngineModel.NAME, name) != null;
            }
            if (StackModel.MODEL_ID.equals(model)) {
                return Models.get(StackModel.class).find()
                    .where(StackModel.NAME.eq(name)).first() != null;
            }
            return false;
        }
    }

    // -- sweeping and persistence ---------------------------------------------

    /**
     * What one sweep of every Docker server did.
     *
     * @param findings   per server whose findings were stored, what was found
     * @param unrecorded per server whose sweep this Hohenheim did not finish for a reason of its own, why
     */
    public record Sweep(@NonNull Map<String, List<Finding>> findings, @NonNull Map<String, String> unrecorded) {
    }

    /**
     * Sweep every inventoried DOCKER server. A server whose daemon cannot be listed keeps
     * its PREVIOUS findings (a sweep that cannot see the truth reports nothing new,
     * the DockerReclaim rule) and the failure is logged. An Incus host is not swept and
     * is not probed: this sweep doubles as the Docker-tier heartbeat, and a host it
     * cannot address by construction is not a host it may report on.
     *
     * AIDEV-NOTE: only the daemon's own silence is told as a server that does not answer. Once it listed, a failure is
     * this Hohenheim's (its database, its code numbers): Feeny was told unreachable 36 times in a week of 2026-12
     * because storing its findings ran inside the same catch and its held numbers had run out.
     */
    public static @NonNull Sweep sweepAll(@NonNull HostService servers) {
        servers.ensureLocal();
        Sweep sweep = new Sweep(new LinkedHashMap<>(), new LinkedHashMap<>());
        for (String serverName : servers.dockerNames()) {
            DockerClient client;
            Listing listing;
            try {
                client = servers.clientFor(serverName);
                listing = Listing.of(client);
            } catch (DataSourceException unread) {
                // This Hohenheim's own database did not say how to reach it: no word about the server.
                unrecorded(sweep, serverName, unread);
                continue;
            } catch (Exception unanswered) {
                Blast.log("DOCKER RECONCILE: could not sweep server", serverName, "-", unanswered.getMessage());
                HostProbe.recordFailure(serverName, HostProbe.classify(unanswered));
                continue;
            }
            recorded(sweep, serverName, () -> sweep.findings().put(serverName, record(serverName, listing)));
            recorded(sweep, serverName, () -> sweepReleasingClaims(serverName, listing.containers(), PortProbe::isFree));
            recorded(sweep, serverName, () -> {
                // The sweep IS a successful daemon contact: the scheduled reconcile
                // doubles as the host heartbeat, so last_seen_at, the memory reading
                // placement rations against, the disk reading and the free networks the
                // dashboard warns on stay honest without a second per-host probe loop.
                HostProbe.recordSuccess(serverName, infoOf(client, serverName), HostDisk.measure(serverName),
                    freeNetworksOf(client, serverName), HostStorage.read(serverName));
                // A server without Incus lists its graphics cards, all of its devices a Docker app can hold.
                Row server = Models.get(HostModel.class).findByName(serverName);
                if (server != null) {
                    HostDevices.observe(server, null);
                    ServerScreens.observe(server);
                }
            });
        }
        return sweep;
    }

    /** Runs one part of an answering server's sweep; what fails is said, never told as a silence. */
    private static void recorded(@NonNull Sweep sweep, @NonNull String serverName, @NonNull Runnable part) {
        try {
            part.run();
        } catch (RuntimeException failed) {
            unrecorded(sweep, serverName, failed);
        }
    }

    private static void unrecorded(@NonNull Sweep sweep, @NonNull String serverName, @NonNull RuntimeException why) {
        Blast.log("DOCKER RECONCILE: the sweep of", serverName, "was not finished here -", why.getMessage());
        sweep.unrecorded().putIfAbsent(serverName, String.valueOf(why.getMessage()));
    }

    /** What one daemon listed. */
    private record Listing(@NonNull List<Object> containers, @NonNull List<Object> volumes,
                           @NonNull List<Object> networks) {

        /** @throws IOException when the daemon cannot be listed */
        static @NonNull Listing of(@NonNull DockerClient docker) throws IOException {
            return new Listing(docker.listContainers(true), docker.listVolumes(), docker.listNetworks());
        }
    }

    /**
     * The daemon's {@code /info} answer for the heartbeat's memory reading; null when only that call fails, which
     * leaves the reading as it was (the listing already proved the daemon answers).
     */
    private static @Nullable Map<String, Object> infoOf(@NonNull DockerClient client, @NonNull String serverName) {
        try {
            return client.info();
        } catch (Exception unread) {
            Blast.log("DOCKER RECONCILE: no memory reading from", serverName, "-", unread.getMessage());
            return null;
        }
    }

    /** How many more networks fit in the host's address range; null when the daemon or the host could not say. */
    private static @Nullable Integer freeNetworksOf(@NonNull DockerClient client, @NonNull String serverName) {
        try {
            return NetworkSubnets.roomOn(client, WorkloadNetworkPolicy.forHost(serverName).host()).free();
        } catch (Exception unread) {
            Blast.log("DOCKER RECONCILE: no free network count from", serverName, "-", unread.getMessage());
            return null;
        }
    }

    /**
     * List one daemon, classify everything on it, replace that server's stored
     * findings, and free the {@code releasing} port claims this sweep OBSERVED free.
     *
     * @throws IOException when the daemon cannot be listed; stored findings are kept
     */
    public static @NonNull List<Finding> sweepHost(@NonNull String serverName,
                                                     @NonNull DockerClient docker) throws IOException {
        Listing listing = Listing.of(docker);
        List<Finding> findings = record(serverName, listing);
        sweepReleasingClaims(serverName, listing.containers(), PortProbe::isFree);
        return findings;
    }

    /** Classifies and stores what a daemon listed. */
    private static @NonNull List<Finding> record(@NonNull String serverName, @NonNull Listing listing) {
        List<Finding> findings = classifyAll(listing.containers(), listing.volumes(), listing.networks(),
            new ModelRecords());
        store(serverName, findings);
        return findings;
    }

    // -- the releasing-claim observer -----------------------------------------

    /** One published (bind address, host port, protocol) binding read off a listing. */
    public record PublishedPort(@NonNull String address, int port, @NonNull String protocol) {}

    /** What a releasing sweep did: claims observed free (deleted) vs still bound (kept). */
    public record ReleasingSweep(int released, int retained) {}

    /** Local-host bind probe seam, injectable so the decision is testable without binding. */
    public interface Probe {
        boolean isFree(@NonNull String address, int port, @NonNull String protocol);
    }

    /**
     * The published host-port bindings of a {@code /containers/json?all=true} listing.
     * Stopped containers list no bindings, which is correct: a stopped container binds
     * nothing at the kernel.
     */
    public static @NonNull List<PublishedPort> publishedPorts(@NonNull List<Object> containers) {
        List<PublishedPort> published = new ArrayList<>();
        for (Object entry : containers) {
            if (!(entry instanceof Map<?, ?> summary)
                || !(summary.get("Ports") instanceof List<?> ports)) {
                continue;
            }
            for (Object binding : ports) {
                if (binding instanceof Map<?, ?> b && b.get("PublicPort") instanceof Number port) {
                    String address = b.get("IP") != null ? String.valueOf(b.get("IP")) : "";
                    if (address.equals("0.0.0.0")) {
                        address = "";   // the ledger's whole-host canonicalisation
                    }
                    String protocol = b.get("Type") != null
                        ? String.valueOf(b.get("Type")) : "tcp";
                    published.add(new PublishedPort(address, port.intValue(), protocol));
                }
            }
        }
        return published;
    }

    /** Whether a claim tuple overlaps any published binding (the kernel-exclusivity rule:
     *  a whole-host bind and a specific bind of one port exclude each other). */
    public static boolean stillPublished(@NonNull String address, int port,
                                         @NonNull String protocol,
                                         @NonNull List<PublishedPort> published) {
        for (PublishedPort binding : published) {
            if (binding.port() == port && binding.protocol().equals(protocol)
                && (address.isEmpty() || binding.address().isEmpty()
                    || binding.address().equals(address))) {
                return true;
            }
        }
        return false;
    }

    /**
     * THE observer the reserved-until-observed contract waits for: delete each of this
     * server's {@code releasing} claims whose port the sweep OBSERVED free, keep the
     * rest. Evidence per host kind: the daemon's own port bindings always count; on the
     * LOCAL host an OS bind probe must ALSO pass, because managed processes and other
     * non-docker binders are invisible to the daemon. On a REMOTE host the daemon is the
     * only honest witness we have -- and every remote claim is docker-born (managed
     * processes are local-only), so daemon evidence is authoritative there.
     */
    public static @NonNull ReleasingSweep sweepReleasingClaims(@NonNull String serverName,
                                                               @NonNull List<Object> containers,
                                                               @NonNull Probe probe) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return new ReleasingSweep(0, 0);
        }
        Integer serverId = server.get(HostModel.ID);
        HostMode mode;
        try {
            mode = HostMode.of(server);
        } catch (IllegalArgumentException unknown) {
            // Fail closed: without knowing which evidence counts, no claim is released.
            Blast.log("DOCKER RECONCILE:", serverName, "- releasing claims kept:",
                unknown.getMessage());
            return new ReleasingSweep(0, 0);
        }
        boolean local = !mode.remote();
        List<PublishedPort> published = publishedPorts(containers);
        int released = 0;
        int retained = 0;
        for (Row claim : PortLedger.releasingClaimsOf(serverId)) {
            String address = String.valueOf(claim.get(PortAllocationModel.HOST_IP));
            Integer port = claim.get(PortAllocationModel.PORT);
            String protocol = String.valueOf(claim.get(PortAllocationModel.PROTOCOL));
            if (port == null) {
                continue;
            }
            // A run of ports is released only once every port of it was seen free.
            boolean bound = false;
            for (int each = port; each <= PortLedger.lastPortOf(claim) && !bound; each++) {
                bound = stillPublished(address, each, protocol, published)
                    || (local && !probe.isFree(address, each, protocol));
            }
            if (bound) {
                retained++;
            } else {
                PortLedger.releaseObserved(claim);
                released++;
            }
        }
        if (released > 0 || retained > 0) {
            Blast.log("DOCKER RECONCILE:", serverName, "- released", released,
                "observed-free releasing port claim(s), kept", retained, "still-bound one(s)");
        }
        return new ReleasingSweep(released, retained);
    }

    /**
     * Makes one server's stored findings this sweep's result, in one transaction: a resource found again keeps its row
     * and its code, a new one gets a row, one that is gone loses it.
     *
     * AIDEV-NOTE: never delete and insert the lot. Every sweep then gave every resource a new RF number, so a linked
     * server spent its granted block of 100 within hours, and no RF code outlived the hour. A sweep that finds more
     * new resources than there are numbers held stores them uncoded (mayWaitForCode); the next block codes them.
     */
    public static void store(@NonNull String serverName, @NonNull List<Finding> findings) {
        ReconcileFindingModel model = Models.get(ReconcileFindingModel.class);
        RecordCodeBehaviour.mayWaitForCode(() -> {
            model.getResolvedDatasource().withTransaction(transaction -> {
                // A daemon may hold two networks of one name, so a name answers its rows one by one.
                Map<List<Object>, Deque<Row>> known = new HashMap<>();
                for (Row row : model.find().noCache().where(ReconcileFindingModel.SERVER_NAME.eq(serverName))
                        .orderBy(ReconcileFindingModel.ID, SortOrder.ASC).all()) {
                    known.computeIfAbsent(Arrays.asList(row.get(ReconcileFindingModel.KIND),
                        row.get(ReconcileFindingModel.RESOURCE_NAME)), any -> new ArrayDeque<>()).add(row);
                }
                for (Finding finding : findings) {
                    Deque<Row> rows = known.get(Arrays.<Object>asList(finding.kind(), finding.name()));
                    Row row = rows == null ? null : rows.poll();
                    boolean added = row == null;
                    if (added) {
                        row = model.createEmptyRow();
                        row.set(ReconcileFindingModel.SERVER_NAME, serverName);
                        row.set(ReconcileFindingModel.KIND, finding.kind());
                        row.set(ReconcileFindingModel.RESOURCE_NAME, finding.name());
                    }
                    boolean changed = put(row, ReconcileFindingModel.BUCKET, finding.bucket().token);
                    changed |= put(row, ReconcileFindingModel.EVIDENCE,
                        finding.evidence().name().toLowerCase(Locale.ROOT));
                    changed |= put(row, ReconcileFindingModel.OWNER_MODEL,
                        finding.owner() == null ? null : finding.owner().model().toString());
                    changed |= put(row, ReconcileFindingModel.OWNER_ID,
                        finding.owner() == null ? null : finding.owner().id());
                    changed |= put(row, ReconcileFindingModel.DETAIL, finding.detail());
                    if (added || changed) {
                        model.save(row);
                    }
                }
                List<Integer> gone = new ArrayList<>();
                known.values().forEach(rows -> rows.forEach(row -> gone.add(row.get(ReconcileFindingModel.ID))));
                if (!gone.isEmpty()) {
                    model.find().where(ReconcileFindingModel.ID.in(gone)).delete();
                }
            });
            return null;
        });
    }

    /** Sets a finding's value when it differs; @return whether it did */
    private static boolean put(@NonNull Row row, @NonNull Field<String, ?> field, @Nullable String value) {
        if (Objects.equals(row.get(field), value)) {
            return false;
        }
        row.set(field, value);
        return true;
    }
}
