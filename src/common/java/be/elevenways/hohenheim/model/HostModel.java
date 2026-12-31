package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.host.HostStanding;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.net.IpLiterals;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.security.PrincipalField;
import be.elevenways.zenit.common.security.PrincipalKinds;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.criteria.CompositeCriteria;
import be.elevenways.zenit.common.orm.query.criteria.CompositeOperator;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * A host: a machine this Hohenheim runs containers on, the implicit {@code local} daemon or a remote one reached over
 * SSH ({@code mode = "ssh"}, {@code ssh_target} like {@code user@host}) or Incus. The basis of the host inventory;
 * {@code DockerClient}s are built per host from these records.
 *
 * AIDEV-NOTE: a SERVER is a whole Hohenheim install (LinkedServerModel), a HOST is a machine one runs containers on;
 * the code and every word a person or an assistant reads say "host". The STORED names keep the old word: the model id
 * {@code hohenheim:server} (record codes, history, the cluster link's kinds, source ids), the table {@code servers}, the
 * model name {@code Server}, every {@code server_id} column, the panel slug {@code servers}, and the operation ids
 * ({@code delete_server}, {@code cordon_server}, ...). Live installs hold data under them, so renaming one is a
 * migration of its own; the assistant word comes from {@link AssistantNoun}, never from the model id.
 */
public class HostModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("server");
    /** The host model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<HostModel> REF = ModelRef.of(HostModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a host is named by in an assistant's tools: "SR12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SR"));

    static {
        // The word every assistant tool over a host is named by (server_set, list kind=server): the machine (board
        // FO137); tools and kinds named host before keep answering.
        AssistantNoun.declare(MODEL_ID, HostModel.class, "server", "host");
    }

    /** {@link #MODE} token of {@link HostMode#LOCAL}: the implicit local Docker daemon. */
    public static final String MODE_LOCAL = "local";

    /** {@link #MODE} token of {@link HostMode#SSH}: a remote daemon reached over SSH. */
    public static final String MODE_SSH = "ssh";

    /**
     * The NAME of the implicit local host row, a host-name fact rather than a mode.
     *
     * AIDEV-NOTE: spelled like {@link #MODE_LOCAL} because production rows carry it that
     * way, but it is a different fact: compare host NAMES against this and read a MODE
     * through {@link HostMode}.
     */
    public static final String LOCAL_HOST_NAME = "local";

    /** {@link #RUNTIME}: the host runs a Docker daemon (unix socket locally, ssh remotely). */
    public static final String RUNTIME_DOCKER = "docker";

    /** {@link #RUNTIME}: the host runs an Incus daemon (unix socket, or HTTPS + client cert). */
    public static final String RUNTIME_INCUS = "incus";

    /** {@link #ADMISSION}: enrolled, never (successfully) probed or never admitted -- no placement. */
    public static final String ADMISSION_BLOCKED = "blocked";

    /** {@link #ADMISSION}: preflight passed and an operator admitted the host for placement. */
    public static final String ADMISSION_ADMITTED = "admitted";

    /** {@link #ADMISSION}: admitted before, now refusing NEW placement (existing workloads stay). */
    public static final String ADMISSION_CORDONED = "cordoned";

    /** {@link #POSTURE}: operator-owned workloads only; a hostile tenant workload is refused. */
    public static final String POSTURE_TRUSTED_ONLY = "trusted_only";

    /** {@link #POSTURE}: the whole host belongs to one tenant. */
    public static final String POSTURE_DEDICATED = "dedicated";

    /** {@link #POSTURE}: shared container multi-tenancy, an explicit operator risk decision. */
    public static final String POSTURE_SHARED_CONTAINER = "shared_container";

    /** {@link #POSTURE}: VM-isolated multi-tenancy (reserved for the Incus tier). */
    public static final String POSTURE_VM_ISOLATED = "vm_isolated";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name")).help(HohenheimMicrocopy.HELP.of("host_name")).build());

    /** @return whether a host name has the {@link LowercaseNames} shape; a host name has no ceiling */
    public static boolean isValidName(@Nullable String name) {
        return LowercaseNames.isValid(name, Integer.MAX_VALUE);
    }
    public static final EnumField MODE = SCHEMA.addField(modeField());
    public static final StringField SSH_TARGET = SCHEMA.addField(StringField.builder().name("ssh_target")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ssh_target")).help(HohenheimMicrocopy.HELP.of("host_ssh_target"))
        .build());

    /** The mode field, one value per {@link HostMode} member and nothing else. */
    private static EnumField modeField() {
        EnumField.Builder builder = EnumField.builder("mode");
        for (HostMode mode : HostMode.values()) {
            builder.value(mode.token(), v -> v.displayName(mode.displayName())
                .label(mode.label()).icon(mode.icon()).color(mode.color()));
        }
        return builder.build();
    }

    /**
     * The DECLARED runtime this host runs, the discriminator every per-host dispatch
     * (client construction, preflight battery, placement) reads. Docker hosts connect
     * per {@link #MODE}/{@link #SSH_TARGET}; Incus hosts connect per {@link #INCUS_URL}.
     *
     * AIDEV-NOTE: Incus's TLS trust store IS the node-identity story earlier audits
     * wanted a bespoke agent for: enrolling this controller's client certificate on the
     * daemon (trust token or incus config trust) gives the pair a mutual, revocable,
     * per-node identity -- the client cert names this controller to the host, the pinned
     * server cert names the host to this controller. No agent needed.
     */
    public static final EnumField RUNTIME = SCHEMA.addField(EnumField.builder("runtime")
        .value(RUNTIME_DOCKER, v -> v.displayName("Docker").icon("box")
            .label(HohenheimMicrocopy.HOST_RUNTIME.of("docker")).color(ColorHue.BLUE))
        .value(RUNTIME_INCUS, v -> v.displayName("Incus").icon("cubes")
            .label(HohenheimMicrocopy.HOST_RUNTIME.of("incus")).color(ColorHue.GREEN))
        .defaultValue(RUNTIME_DOCKER)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("runtime"))
        .help(HohenheimMicrocopy.HELP.of("host_runtime"))
        .build());

    /**
     * How the Incus daemon is reached: {@code https://host:8443} (remote, TLS client
     * certificate + pinned server certificate) or {@code unix://} / blank for the local
     * socket. Meaningless for {@link #RUNTIME_DOCKER} hosts and kept null there.
     */
    public static final StringField INCUS_URL = SCHEMA.addField(
        StringField.builder().name("incus_url").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("incus_url"))
            .help(HohenheimMicrocopy.HELP.of("incus_url"))
            .build());

    /**
     * The version of the shared-container risk warning an acknowledgement answers for.
     * Bump it when the WARNING TEXT changes materially: every stored acknowledgement of
     * an older version goes stale with no write to any row, and the operator has to
     * accept the new statement before the host takes another tenant container.
     *
     * AIDEV-NOTE: forgetting to bump is closed by a GUARD, not by discipline --
     * {@code HostPostureAcknowledgementTest} pins the sha256 of the shipped en and nl
     * {@code server.acknowledge_body} messages against this number and fails with a
     * two-way instruction (bump = the meaning changed, re-pin = the wording did not).
     * Material-versus-cosmetic stays a reviewed human call; what the guard removes is the
     * possibility of neither happening.
     */
    public static final int POSTURE_WARNING_VERSION = 1;

    /**
     * The host's declared isolation posture. Data the allocator reads, never operator
     * memory.
     *
     * AIDEV-NOTE: the shared_container acknowledgement record (actor,
     * timestamp, warning version) IS built now -- see {@link #ACKNOWLEDGED_POSTURE} and
     * its four siblings, {@link #postureAcknowledged}, and
     * {@code HostPostureAcknowledgement}. Superseding the earlier note here: setting
     * shared_container through the form is still an ordinary admin edit and deliberately
     * stays one, but it no longer GRANTS anything -- the posture only starts accepting
     * hostile-tenant containers once the separate acknowledgement act names an actor.
     */
    public static final EnumField POSTURE = SCHEMA.addField(EnumField.builder("posture")
        .value(POSTURE_TRUSTED_ONLY, v -> v.displayName("Trusted only").icon("user-shield")
            .label(HohenheimMicrocopy.HOST_POSTURE.of("trusted_only")).color(ColorHue.TEAL))
        .value(POSTURE_DEDICATED, v -> v.displayName("Dedicated").icon("user-lock")
            .label(HohenheimMicrocopy.HOST_POSTURE.of("dedicated")).color(ColorHue.INDIGO))
        .value(POSTURE_SHARED_CONTAINER, v -> v.displayName("Shared containers").icon("cubes")
            .label(HohenheimMicrocopy.HOST_POSTURE.of("shared_container")).color(ColorHue.ORANGE))
        .value(POSTURE_VM_ISOLATED, v -> v.displayName("VM isolated").icon("boxes-stacked")
            .label(HohenheimMicrocopy.HOST_POSTURE.of("vm_isolated")).color(ColorHue.GREEN))
        .defaultValue(POSTURE_TRUSTED_ONLY)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("posture")).help(HohenheimMicrocopy.HELP.of("posture"))
        .build());

    /**
     * Whether this host accepts placement. Defaults to {@code blocked}: a host with no
     * successful preflight is never silently trusted, including hosts enrolled before
     * preflight existed. Transitions are operator ACTIONS (admit/cordon), never form
     * fields.
     *
     * AIDEV-NOTE: still no {@code draining} token, now DELIBERATELY (superseding the
     * "no transfer mechanism exists" reasoning -- InstanceMigrations shipped the cold
     * transfer 2026-08-06). Drain is an OPERATION over a cordoned host, not a state:
     * it runs synchronously under the operator's action and ends complete or loudly
     * partial, so a stored token would only be a second authority that could claim
     * "emptying" while nothing empties.
     */
    public static final EnumField ADMISSION = SCHEMA.addField(admissionField());

    /** The admission field: each stored token wears the badge of the {@link HostStanding} that carries it. */
    private static EnumField admissionField() {
        EnumField.Builder builder = EnumField.builder("admission");
        for (HostStanding standing : HostStanding.values()) {
            if (standing.admission() != null) {
                builder.value(standing.admission(), v -> v.label(standing.label()).icon(standing.icon())
                    .color(standing.variant()));
            }
        }
        return builder.defaultValue(ADMISSION_BLOCKED)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("admission")).help(HohenheimMicrocopy.HELP.of("admission"))
            .build();
    }

    /** The stored preflight report: one JSON map of named checks plus probed facts. */
    public static final SchemaField CAPABILITIES = SCHEMA.addField(
        SchemaField.builder("capabilities").build());

    /** When the last full preflight ran (success or failure). */
    public static final DateTimeField PROBED_AT = SCHEMA.addField(
        DateTimeField.builder().name("probed_at").build());

    /** Whether the last preflight passed every REQUIRED check; the admit gate reads this. */
    public static final BooleanField PREFLIGHT_OK = SCHEMA.addField(
        BooleanField.builder("preflight_ok").defaultValue(false).build());

    /** Last time any probe (preflight, explicit probe action, reconcile sweep) reached the daemon. */
    public static final DateTimeField LAST_SEEN_AT = SCHEMA.addField(
        DateTimeField.builder().name("last_seen_at").build());

    /** Typed failure class of the last failed probe (HostProbe.FailureKind token), null when healthy. */
    public static final StringField LAST_ERROR_KIND = SCHEMA.addField(
        StringField.builder().name("last_error_kind").nullable(true).build());

    /** Human detail of the last failed probe, null when healthy. */
    public static final TextField LAST_ERROR = SCHEMA.addField(
        TextField.builder().name("last_error").nullable(true).build());

    /** Since when Hohenheim cannot ask the daemon, for what {@link #LAST_ERROR_KIND} names; null while it can. */
    public static final DateTimeField UNANSWERED_SINCE = SCHEMA.addField(
        DateTimeField.builder().name("unanswered_since").build());

    /**
     * The generation of the port-claim lease that last claimed a port on this host: the fenced subject every claim
     * pins inside its transaction (core Commands' fence), so two claims of one host's ports exclude each other through
     * the commit on every engine, joined transactions included. Written only by that pin.
     */
    public static final LongField PORT_CLAIM_FENCE = SCHEMA.addField(
        LongField.builder("port_claim_fence").filterable(false).build());

    /**
     * When this host's identity was found to CONTRADICT a pin; null means never, and only
     * a repin clears it.
     *
     * AIDEV-NOTE: this column exists because {@link #LAST_ERROR_KIND} used to carry the
     * quarantine verdict as well as the last transient probe outcome, and one column
     * cannot be both. Every {@code HostProbe.recordSuccess} and every weaker
     * {@code recordFailure} overwrites the transient half by design, so a host quarantined
     * by a TLS-pin or host-key contradiction had a SECURITY verdict erased by the next
     * unrelated probe that happened to reach it. A trust verdict may only be cleared by a
     * trust act, so it gets a column no probe path writes.
     */
    public static final DateTimeField QUARANTINED_AT = SCHEMA.addField(
        DateTimeField.builder().name("quarantined_at").build());

    /** Why the host was quarantined, kept after {@link #LAST_ERROR} is overwritten. */
    public static final TextField QUARANTINE_REASON = SCHEMA.addField(
        TextField.builder().name("quarantine_reason").nullable(true).build());

    // -- the operator's posture acknowledgement (a trust ACT, like a pin) -------

    /**
     * The posture TOKEN an operator acknowledged the risk of, null when none. Never a
     * boolean: a flag would keep saying yes after the posture moved underneath it, and
     * the posture rule refuses "a boolean hidden in settings" for exactly that shape.
     *
     * AIDEV-NOTE: COLUMNS are the authority and the activity row is HISTORY, the same
     * split {@code HostPins} uses. The activity log cannot be the authority here:
     * zenit's activity retention prunes it (90 days by default, activity.retention_days), so a gate reading it would
     * silently reopen the host on day 91 with nothing to see. And like
     * {@link #QUARANTINED_AT}, no probe, sweep or preflight path writes these five
     * columns -- a trust verdict may only be moved by a trust act.
     *
     * PROMOTION TRIGGER: the moment a SECOND consumer needs "a human accepted version N
     * of a stated risk about record R", lift this shape to zenit core
     * {@code common/security} as an {@code Acknowledgements} mechanism. One consumer is
     * not a mechanism -- the same call {@code HostTrustSlot} was deliberately given.
     */
    public static final StringField ACKNOWLEDGED_POSTURE = SCHEMA.addField(
        StringField.builder().name("acknowledged_posture").nullable(true).build());

    /** The {@link #POSTURE_WARNING_VERSION} the acknowledged warning text carried. */
    public static final IntegerField ACKNOWLEDGED_WARNING_VERSION = SCHEMA.addField(
        IntegerField.builder().name("acknowledged_warning_version").nullable(true).build());

    /** When the acknowledgement was recorded. */
    public static final DateTimeField ACKNOWLEDGED_AT = SCHEMA.addField(
        DateTimeField.builder().name("acknowledged_at").build());

    /** The accepting operator's principal id beside {@link #ACKNOWLEDGED_BY_KIND}, never a name. */
    public static final StringField ACKNOWLEDGED_BY = SCHEMA.addField(
        StringField.builder().name("acknowledged_by").nullable(true).build());

    /** The kind of {@link #ACKNOWLEDGED_BY}'s principal: always an account for an acknowledgement. */
    public static final StringField ACKNOWLEDGED_BY_KIND = SCHEMA.addField(
        PrincipalKinds.kindField("acknowledged_by_kind"));

    /** The accepting operator pair, read and written only through this declaration. */
    public static final PrincipalField ACKNOWLEDGER = PrincipalField.of(ACKNOWLEDGED_BY_KIND, ACKNOWLEDGED_BY);

    /**
     * The actor's display label AS IT READ at acknowledgement time, so the record survives
     * a rename or a deleted account -- the accountability half is worthless if the only
     * human-readable trace is a foreign key that later resolves to nothing.
     */
    public static final StringField ACKNOWLEDGED_BY_LABEL = SCHEMA.addField(
        StringField.builder().name("acknowledged_by_label").nullable(true).build());

    /**
     * The operator-facing digest of {@link #HOST_KEY} ({@code SHA256:...}, exactly what
     * {@code ssh-keygen -lf} prints), derived at pin time and never entered by hand.
     *
     * AIDEV-NOTE: populated since host-key pinning (M057). An operator who cannot SEE a
     * fingerprint can never notice it changed, so this is displayed on the host form and
     * is the phrase the confirm/re-pin ceremonies make the operator type.
     *
     * AIDEV-NOTE: SSH ONLY since M074. This column and its four siblings used to be
     * shared with the Incus TLS ceremony, which meant one column was the authority for
     * two independent trust relationships -- it bit twice (the backup lane needed a
     * {@code MODE_SSH && !isIncus} guard so a certificate PEM could not reach the
     * known_hosts writer, and an Incus host could not hold an ssh admin lane at all
     * because its TLS material occupied the slot). The Incus side now lives in
     * {@link #INCUS_SERVER_CERT} and friends; see {@code HostTrustSlot}.
     */
    public static final StringField HOST_KEY_FINGERPRINT = SCHEMA.addField(
        StringField.builder().name("host_key_fingerprint").nullable(true).build());

    /**
     * The PINNED host public key in {@code known_hosts} spelling
     * ({@code ssh-ed25519 AAAA...}); every SSH connection verifies against exactly this
     * and fails closed on mismatch. Null means unpinned -- and an unpinned remote host
     * is not connectable at all.
     */
    public static final TextField HOST_KEY = SCHEMA.addField(
        TextField.builder().name("host_key").nullable(true).build());

    /**
     * Whether an operator confirmed {@link #HOST_KEY_FINGERPRINT} out of band. A scan
     * pins UNVERIFIED; only the explicit confirm action sets this, and nothing else may
     * -- an unverified pin silently becoming a verified one is the whole ceremony
     * defeating itself.
     */
    public static final BooleanField HOST_KEY_VERIFIED = SCHEMA.addField(
        BooleanField.builder("host_key_verified").defaultValue(false).build());

    /** When {@link #HOST_KEY} was pinned (or re-pinned). */
    public static final DateTimeField HOST_KEY_PINNED_AT = SCHEMA.addField(
        DateTimeField.builder().name("host_key_pinned_at").build());

    /**
     * The key a rescan most recently saw the host OFFER while it disagreed with
     * {@link #HOST_KEY}: evidence for the re-pin ceremony, never a value anything
     * connects against.
     */
    public static final TextField HOST_KEY_OFFERED = SCHEMA.addField(
        TextField.builder().name("host_key_offered").nullable(true).build());

    /** The per-host client public key an operator installs in the remote's authorized_keys. */
    public static final TextField IDENTITY_PUBLIC_KEY = SCHEMA.addField(
        TextField.builder().name("identity_public_key").nullable(true).build());

    /**
     * The per-host client PRIVATE key; encrypted at rest and never rendered. One key per
     * host, so a rotated or leaked credential is scoped to one machine instead of every
     * host the controller account can reach.
     *
     * AIDEV-NOTE: SSH ONLY since M074, like {@link #HOST_KEY} -- an Incus host's client
     * CERTIFICATE lives in {@link #INCUS_CLIENT_KEY}. The two cannot share a column
     * because an Incus host now legitimately holds both at once.
     */
    public static final TextField IDENTITY_PRIVATE_KEY = SCHEMA.addField(
        TextField.builder().name("identity_private_key").nullable(true)
            .secret().encrypted().build());

    // -- the Incus TLS trust relationship, INDEPENDENT of the ssh one above ----

    /**
     * The PINNED Incus server certificate (PEM) the https transport verifies against;
     * null means unpinned, and an unpinned https Incus host is not connectable at all.
     * The exact twin of {@link #HOST_KEY} for a different wire.
     */
    public static final TextField INCUS_SERVER_CERT = SCHEMA.addField(
        TextField.builder().name("incus_server_cert").nullable(true).build());

    /** The operator-facing digest of {@link #INCUS_SERVER_CERT} ({@code incus info}'s hex). */
    public static final StringField INCUS_SERVER_CERT_FINGERPRINT = SCHEMA.addField(
        StringField.builder().name("incus_server_cert_fingerprint").nullable(true).build());

    /** Whether an operator confirmed {@link #INCUS_SERVER_CERT_FINGERPRINT} out of band. */
    public static final BooleanField INCUS_SERVER_CERT_VERIFIED = SCHEMA.addField(
        BooleanField.builder("incus_server_cert_verified").defaultValue(false).build());

    /** When {@link #INCUS_SERVER_CERT} was pinned (or re-pinned). */
    public static final DateTimeField INCUS_SERVER_CERT_PINNED_AT = SCHEMA.addField(
        DateTimeField.builder().name("incus_server_cert_pinned_at").build());

    /** The certificate a rescan saw the daemon OFFER while it disagreed with the pin. */
    public static final TextField INCUS_SERVER_CERT_OFFERED = SCHEMA.addField(
        TextField.builder().name("incus_server_cert_offered").nullable(true).build());

    /** The per-host client CERTIFICATE an operator enrolls on the daemon's trust store. */
    public static final TextField INCUS_CLIENT_CERT = SCHEMA.addField(
        TextField.builder().name("incus_client_cert").nullable(true).build());

    /** The per-host client certificate's PRIVATE key; encrypted at rest, never rendered. */
    public static final TextField INCUS_CLIENT_KEY = SCHEMA.addField(
        TextField.builder().name("incus_client_key").nullable(true)
            .secret().encrypted().build());

    // -- Kerberos for the NFS folders of other machines it mounts (RemoteFolders) --------

    /** The Kerberos realm its NFS folders sign in to; null while it has no Kerberos settings. */
    public static final StringField KERBEROS_REALM = SCHEMA.addField(
        StringField.builder().name("kerberos_realm").nullable(true).build());

    /** The domain owners are mapped by name in (idmapd's Domain): user@domain on the other machine. */
    public static final StringField KERBEROS_DOMAIN = SCHEMA.addField(
        StringField.builder().name("kerberos_domain").nullable(true).build());

    /** The realm's KDCs, a comma list of names or addresses, each with an optional :port. */
    public static final StringField KERBEROS_KDCS = SCHEMA.addField(
        StringField.builder().name("kerberos_kdcs").nullable(true).build());

    /** Its host keytab, base64; encrypted at rest, never rendered, handed to its helper on stdin alone. */
    public static final TextField KERBEROS_KEYTAB = SCHEMA.addField(
        TextField.builder().name("kerberos_keytab").nullable(true).secret().encrypted().build());

    /**
     * Whether its NFS Kerberos was taken over from settings Hohenheim did not write (server_kerberos_set's take_over),
     * as its helper records it too; null or false where Hohenheim wrote them from nothing.
     */
    public static final BooleanField KERBEROS_TAKEN_OVER = SCHEMA.addField(
        BooleanField.builder("kerberos_taken_over").nullable(true).build());

    /**
     * What its helper's last Kerberos set did with rpcbind (port 111), as the helper said it: {@code closed}, or
     * {@code kept <why> [<detail>]}; null where no set said (RemoteFolders.rpcbindWords says it in words).
     */
    public static final StringField KERBEROS_RPCBIND = SCHEMA.addField(
        StringField.builder().name("kerberos_rpcbind").nullable(true).build());

    /**
     * The old anonymous volumes a removal of a container no stored app's row names kept rather than remove unread, one
     * {@code <volume>\t<path>\t<container>\t<owner>} line each; null for none (KeptOldVolumes). Removed by the server's
     * own removal of them.
     */
    public static final TextField OLD_VOLUMES = SCHEMA.addField(
        TextField.builder().name("old_volumes").nullable(true).build());

    /**
     * The folders of sites deleted for good that their storage still holds, the removal of their files having failed
     * after the delete, one {@code <storage>\t<folder>\t<site id>\t<when>\t<site name>} line each; null for none
     * (LeftSiteFiles). Kept on this installation's own server only, removed by its own removal of them.
     */
    public static final TextField LEFT_SITE_FILES = SCHEMA.addField(
        TextField.builder().name("left_site_files").nullable(true).build());

    /** The controller version that last probed this host (compatibility-window bookkeeping). */
    public static final StringField CONTROLLER_VERSION = SCHEMA.addField(
        StringField.builder().name("controller_version").nullable(true).build());

    /**
     * The host's DECLARED public IPv4 literal -- THE server-address authority DNS A
     * generation reads (game-domain mappings). Null means the host declares no public
     * IPv4 and no A record is ever generated for workloads on it. Declared, never
     * probed: only the operator knows which of a host's addresses is the public one.
     */
    public static final StringField PUBLIC_IPV4 = SCHEMA.addField(
        StringField.builder().name("public_ipv4").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("public_ipv4"))
            .help(HohenheimMicrocopy.HELP.of("public_ipv4"))
            .build());

    /** The host's declared public IPv6 literal (AAAA generation); null = none declared. */
    public static final StringField PUBLIC_IPV6 = SCHEMA.addField(
        StringField.builder().name("public_ipv6").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("public_ipv6"))
            .help(HohenheimMicrocopy.HELP.of("public_ipv6"))
            .build());

    /**
     * The host interface its virtual machines may join "on the local network" through (an existing bridge or the
     * physical uplink); null offers no such mode. Declared by the operator and admitted by the host's preflight
     * check (IncusLanParent): Hohenheim never creates or edits a host bridge.
     */
    public static final StringField LAN_PARENT = SCHEMA.addField(
        StringField.builder().name("lan_parent").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("lan_parent"))
            .help(HohenheimMicrocopy.HELP.of("lan_parent"))
            .build());

    /**
     * What the server's own screen is chosen to show, spelled by the server-side vocabulary of what a screen shows
     * ({@code ScreenShowsKinds}: a token, then a colon and its value where it takes one); null shows its console.
     * Chosen by an operator alone; what the screen shows now is the server's read of its helper, never this.
     */
    public static final TextField SCREEN = SCHEMA.addField(
        TextField.builder().name("screen").nullable(true).build());

    /**
     * Whether the server serves its shared folders to computers over SMB (ServedFolders), on its local network only and
     * never from the internet; off by default, as everything that writes to an outside system ships. Refused on while
     * the firewall rules are off: the server door they write is what keeps the folders to its own networks.
     */
    public static final BooleanField SERVES_FOLDERS = SCHEMA.addField(
        BooleanField.builder("serves_folders").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("serves_folders"))
            .help(HohenheimMicrocopy.HELP.of("serves_folders"))
            .build());

    /**
     * Whether Hohenheim's own SFTP server runs on the server where Hohenheim itself runs (HohenheimSftp): shared
     * folders and app files opened from anywhere, signed in with a file password or an SSH key. Only the local
     * server's row holds it; null there until an administrator first switches it, the install's
     * hohenheim.sftp.enabled (--sftp) deciding until then.
     */
    public static final BooleanField SERVES_SFTP = SCHEMA.addField(
        BooleanField.builder("serves_sftp").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("serves_sftp"))
            .help(HohenheimMicrocopy.HELP.of("serves_sftp"))
            .build());

    /**
     * Whether other computers may back up to this server (ComputerBackups), off on every server until an administrator
     * switches it on.
     */
    public static final BooleanField TAKES_BACKUPS = SCHEMA.addField(
        BooleanField.builder("takes_backups").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("takes_backups"))
            .help(HohenheimMicrocopy.HELP.of("takes_backups"))
            .build());

    /** The storage area, by its name or mount point, where new places for backups go; null lets Hohenheim pick. */
    public static final StringField BACKUPS_AREA = SCHEMA.addField(
        StringField.builder().name("backups_area").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("backups_area"))
            .help(HohenheimMicrocopy.HELP.of("backups_area"))
            .build());

    /**
     * Whether Hohenheim installs the security updates of this server's operating system every night (SystemUpdates);
     * null, the state of every server nobody switched, is ON (Jelle 2026-12-28).
     */
    public static final BooleanField SECURITY_UPDATES = SCHEMA.addField(
        BooleanField.builder("security_updates").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("security_updates"))
            .help(HohenheimMicrocopy.HELP.of("security_updates"))
            .build());

    /** When they go in, HH:MM by the office clock; null is 06:00, after the backups of the night. */
    public static final StringField SECURITY_UPDATES_AT = SCHEMA.addField(
        StringField.builder().name("security_updates_at").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("security_updates_at"))
            .build());

    /** When a person last set either: an hour set first comes at its next occurrence. */
    public static final DateTimeField SECURITY_UPDATES_SET_AT = SCHEMA.addField(
        DateTimeField.builder().name("security_updates_set_at").nullable(true).build());

    /** What the server's last reading of its updates found, in short (SystemSummary); null while never read. */
    public static final TextField SYSTEM = SCHEMA.addField(
        TextField.builder().name("system").nullable(true).build());

    /** A Linux interface name: at most 15 characters, none of them a slash or whitespace. */
    private static final Pattern INTERFACE_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,14}$");

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        // The name is the human title (relation pickers, refusal messages), not "Server #id".
        SCHEMA.setDisplayFields(NAME);
        // AIDEV-NOTE: refuseRemovalWhileOwned is THE rule "a host leaves the inventory only
        // once nothing references it", and since 2026-09-23 the foreign keys ENFORCE it too:
        // zenit opens SQLite with foreign_keys=on (zenit 8a86d3c2) and hohenheim keeps it on
        // (HohenheimDatabase). stacks, managed_databases, database_engines, instances and
        // port_allocations reference servers(id) with no delete action, so a DELETE with any
        // such row fails as a raw "FOREIGN KEY constraint failed". The hook turns that into
        // a refusal that names every referencing table with its count, before the statement,
        // and detaches the one reference that is history rather than ownership: a trashed
        // instance's server_id.
        //
        // AIDEV-NOTE: the old parking lane (capture the doomed servers before the delete, park
        // their claims after it) was removed: parking a claim keeps a row referencing the
        // server, which is exactly what makes the delete fail. Port claims
        // are therefore counted in the refusal like every other reference; the claims of a
        // host whose owners are gone are released by the observer or by the operator first.
        SCHEMA.addBeforeRemoveHook(HostModel::refuseRemovalWhileOwned);
        // A declared server address must be an IP LITERAL: DNS generation serves the
        // stored string verbatim as an A/AAAA value, so a hostname or garbage here would
        // materialize as a record nothing can resolve -- refused on EVERY write path.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            String v4 = normalizeAddress(row, PUBLIC_IPV4);
            if (v4 != null && !IpLiterals.isIpv4(v4)) {
                throw Violations.ofField(PUBLIC_IPV4.getName(), v4,
                    HohenheimMicrocopy.VIOLATIONS.of("server_address_invalid")
                        .withArg("address", v4));
            }
            String v6 = normalizeAddress(row, PUBLIC_IPV6);
            if (v6 != null && !IpLiterals.isIpv6(v6)) {
                throw Violations.ofField(PUBLIC_IPV6.getName(), v6,
                    HohenheimMicrocopy.VIOLATIONS.of("server_address_invalid")
                        .withArg("address", v6));
            }
            String parent = normalizeAddress(row, LAN_PARENT);
            if (parent != null && !INTERFACE_NAME.matcher(parent).matches()) {
                throw Violations.ofField(LAN_PARENT.getName(), parent,
                    HohenheimMicrocopy.VIOLATIONS.of("lan_parent_invalid").withArg("name", parent));
            }
        });
        SCHEMA.addBeforeValidateHook(HostModel::clearAcknowledgementOnPostureChange);
        // AIDEV-NOTE: a server's first storage area is made in the save that creates the server, HERE and not by a
        // boot module: the installer's offline --check-local-host creates the local row before any boot, where no
        // module's hook exists (Merlina's fresh install of 2026-12-03 kept a server without an area, and the hook
        // answers a create only, so no later save made one). A read never makes it (StorageAreas).
        SCHEMA.addAfterSaveHook(HostModel::plantFirstArea);
    }

    /** Gives a server just created its first storage area, its volume root not yet probed. */
    private static void plantFirstArea(@NonNull SaveToDatasource context) {
        Row server = context.getRow();
        Integer id = server == null ? null : server.get(ID);
        if (!context.isCreate() || id == null) {
            return;
        }
        StorageAreaModel areas = Models.get(StorageAreaModel.class);
        if (areas.firstOf(id) != null) {
            return;
        }
        Row first = areas.createEmptyRow();
        first.set(StorageAreaModel.HOST_ID, id);
        first.set(StorageAreaModel.PLANTING_KEY, StorageAreaModel.FIRST);
        first.set(StorageAreaModel.KIND, VolumeBackend.UNCHECKED.token());
        first.set(StorageAreaModel.VOLUME_ROOT, true);
        areas.save(first);
    }

    /**
     * An acknowledgement names ONE posture; the moment the row carries another, the
     * acknowledgement is not stale evidence to reason about, it is gone.
     *
     * AIDEV-NOTE: a SCHEMA HOOK, not a branch in the resource, and that is the whole
     * design. Posture reaches this row through two separate {@code ServerResource}
     * branches (the ordinary update and the local-host identity guard) plus whatever API
     * lands next -- a per-path clear is one forgotten path away from a host that quietly
     * keeps an acknowledgement it was never given for its current posture.
     *
     * It closes the AWAY-AND-BACK hole specifically. {@link #postureAcknowledged} already
     * refuses a mismatched pair on every read, so a stale row can never GRANT anything;
     * without this hook, though, flipping a host to dedicated and back to
     * shared_container would resurrect the old acknowledgement with no human involved.
     * Two layers on purpose: the predicate is the gate, this is the eraser.
     *
     * AIDEV-NOTE: both sides are read STAGED-ELSE-STORED, which is the whole point of the
     * fix on 2026-08-13. A partial update carries only the keys it changes, so a save that
     * stages posture ALONE -- the ordinary shape of "change the posture", and what every
     * CMS update produces -- arrived here with no acknowledged_posture on the row at all;
     * the hook read null, returned early, and the eraser silently did nothing on exactly
     * the write it exists for. The gate ({@link #postureAcknowledged}) still refused the
     * mismatched pair, so nothing was ever wrongly granted, but the away-and-back
     * resurrection this layer exists to prevent was fully open. Reading the stored row
     * costs one lookup on posture writes only: when POSTURE is not staged the posture
     * cannot have moved, so there is nothing to erase and nothing to load.
     */
    private static void clearAcknowledgementOnPostureChange(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !row.has(POSTURE.getName())) {
            return;
        }
        String acknowledged = row.afterWrite(ACKNOWLEDGED_POSTURE, StoredRows.of(Models.get(HostModel.class), row));
        if (acknowledged == null || acknowledged.equals(row.get(POSTURE))) {
            return;
        }
        row.set(ACKNOWLEDGED_POSTURE, null);
        row.set(ACKNOWLEDGED_WARNING_VERSION, null);
        row.set(ACKNOWLEDGED_AT, null);
        ACKNOWLEDGER.write(row, (PrincipalRef) null);
        row.set(ACKNOWLEDGED_BY_LABEL, null);
    }

    /** The persisted row behind a staged one, or null on a create (or an unreadable store). */
    /** Trim a staged address; a blank submit folds to null (the "none declared" state). */
    private static @Nullable String normalizeAddress(@NonNull Row row,
                                                     @NonNull StringField field) {
        if (!row.has(field.getName())) {
            return null;
        }
        Object staged = row.get(field.getName());
        String value = trimmed(staged);
        row.set(field, value.isEmpty() ? null : value);
        return value.isEmpty() ? null : value;
    }

    /**
     * Refuse deleting any server that a stack, managed database, shared database engine,
     * live instance or port claim still references, that the trash still keeps an app or a
     * database on ({@link #keptAmong}), or that an in-flight cold migration is moving a
     * workload ONTO, then detach the trashed instances that still name it; runs on EVERY
     * delete path (service, admin resource, criteria delete) because it is a schema hook.
     *
     * AIDEV-NOTE: a TRASHED GENERATED instance does not refuse the removal. It used to (trashed=N in
     * server_in_use), which under enforced foreign keys made every host a destroyed workload
     * ever ran on permanently unremovable: nothing purges such a row. Its server_id is
     * history, so it is cleared (InstanceModel.detachTrashed) once every live reference
     * passed. An app in the trash is no history since its Delete for good exists (InstancePurges): its folders and
     * its kept databases are still on the host, so it refuses in words naming it until that delete frees the host.
     *
     * AIDEV-NOTE: the migration target is checked FIRST and by name. A workload mid-flight
     * is still attributed to its SOURCE host ({@code InstanceModel.HOST_ID} stays the data
     * authority until the handoff), so the ownership count below never sees the
     * destination; without this branch the target could go while its daemon holds the
     * half-copied guest, and {@code InstanceMigrations.settle} would then resolve a host
     * that no longer exists.
     *
     * @throws Violations naming the server and what still owns it
     */
    static void refuseRemovalWhileOwned(@NonNull RemoveFromDatasource context) {
        context.eachDoomedRow(doomed -> {
            Integer serverId = doomed.get(ID);
            if (serverId == null) {
                return;
            }
            Row migrating = migrationsOnto(List.of(serverId)).get(serverId);
            if (migrating != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("server_migration_target")
                    .withArg("name", String.valueOf((Object) doomed.get(NAME)))
                    .withArg("instance", String.valueOf((Object) migrating.get(InstanceModel.NAME))));
            }
            // What the trash keeps is said first: a kept database's engine still holds its port claims here.
            List<String> kept = keptAmong(List.of(serverId)).get(serverId);
            if (kept != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("server_keeps_trash")
                    .withArg("name", String.valueOf((Object) doomed.get(NAME)))
                    .withArg("kept", String.join(", ", kept)));
            }
            References references = referencesOf(serverId);
            if (references.any()) {
                throw Violations.ofForm(references.describe(HohenheimMicrocopy.VIOLATIONS.of("server_in_use")
                    .withArg("name", String.valueOf((Object) doomed.get(NAME)))));
            }
            InstanceModel.detachTrashed(InstanceModel.HOST_ID,
                InstanceModel.HOST_ID.eq(serverId));
            // Its alerts' last judged states go with it: nothing else reads them.
            Models.get(HostAlertLatchModel.class).find().where(HostAlertLatchModel.SERVER_ID.eq(serverId)).delete();
        });
    }

    /**
     * Everything that still references one host and therefore holds it in the inventory.
     *
     * @param stacks    stacks placed on the host
     * @param databases managed databases placed on the host
     * @param engines   shared database engines placed on the host
     * @param instances LIVE instances on the host; a trashed one is history, detached on removal
     * @param ports     port claims recorded against the host, releasing ones included
     */
    public record References(long stacks, long databases, long engines, long instances, long ports) {

        /** Nothing references the host. */
        public static final References NONE = new References(0, 0, 0, 0, 0);

        /** @return how many rows reference the host in total */
        public long total() {
            return this.stacks + this.databases + this.engines + this.instances + this.ports;
        }

        /** @return whether anything still references the host */
        public boolean any() {
            return this.total() > 0;
        }

        /**
         * @return {@code message} carrying every count as a counted phrase ("2 stacks"), the total as the number
         *         {@code workloads}
         */
        public @NonNull Microcopy describe(@NonNull Microcopy message) {
            return message
                .withArg("stacks", HohenheimCounts.of("stacks", this.stacks))
                .withArg("databases", HohenheimCounts.of("databases", this.databases))
                .withArg("engines", HohenheimCounts.of("engines", this.engines))
                .withArg("instances", HohenheimCounts.of("instances", this.instances))
                .withArg("ports", HohenheimCounts.of("port_claims", this.ports))
                .withArg("workloads", this.total());
        }
    }

    /** @return what still references one host, {@link References#NONE} when nothing does */
    public static @NonNull References referencesOf(int serverId) {
        return referencesAmong(List.of(serverId)).getOrDefault(serverId, References.NONE);
    }

    /**
     * THE count of what still references each asked host, one grouped count per table narrowed to the asked hosts --
     * the removal refusal above (a batch of one) and the admin list's dead delete (one batch per page) both read it, so
     * the button can never look available for a host the delete then refuses.
     *
     * @return host id to its references; a host nothing references is absent
     */
    public static @NonNull Map<Integer, References> referencesAmong(@NonNull Collection<Integer> serverIds) {
        Map<Integer, Long> stacks = Models.get(StackModel.class).find().countBy(StackModel.HOST_ID, serverIds);
        Map<Integer, Long> databases = Models.get(DatabaseModel.class).find()
            .countBy(DatabaseModel.HOST_ID, serverIds);
        Map<Integer, Long> engines = Models.get(DatabaseEngineModel.class).find()
            .countBy(DatabaseEngineModel.HOST_ID, serverIds);
        Map<Integer, Long> instances = Models.get(InstanceModel.class).find()
            .countBy(InstanceModel.HOST_ID, serverIds);
        Map<Integer, Long> ports = Models.get(PortAllocationModel.class).find()
            .countBy(PortAllocationModel.HOST_ID, serverIds);
        Map<Integer, References> byServer = new HashMap<>();
        for (Integer serverId : serverIds) {
            References references = new References(stacks.getOrDefault(serverId, 0L),
                databases.getOrDefault(serverId, 0L), engines.getOrDefault(serverId, 0L),
                instances.getOrDefault(serverId, 0L), ports.getOrDefault(serverId, 0L));
            if (references.any()) {
                byServer.put(serverId, references);
            }
        }
        return byServer;
    }

    /**
     * What the trash keeps on each asked host, by name: its apps in the trash, then the managed databases kept there
     * with an app a move took away; a delete for good of each frees the host.
     *
     * AIDEV-NOTE: a trashed GENERATED instance is its owner's to answer for: a kept database's own engine is named by
     * that database, and every other one (a destroyed release or engine) is history, detached at the host's removal.
     *
     * @return host id to the names kept there; a host keeping none is absent
     * @since 0.10.0
     */
    public static @NonNull Map<Integer, List<String>> keptAmong(@NonNull Collection<Integer> serverIds) {
        Map<Integer, List<String>> kept = new HashMap<>();
        if (serverIds.isEmpty()) {
            return kept;
        }
        for (Row app : Models.get(InstanceModel.class).find().onlyTrashed().noCache()
                .where(InstanceModel.HOST_ID.in(serverIds)).where(InstanceModel.GENERATED_BY.isNull()).all()) {
            kept.computeIfAbsent(app.get(InstanceModel.HOST_ID), id -> new ArrayList<>())
                .add(String.valueOf((Object) app.get(InstanceModel.NAME)));
        }
        for (Row database : Models.get(DatabaseModel.class).find().onlyTrashed().noCache()
                .where(DatabaseModel.HOST_ID.in(serverIds)).all()) {
            kept.computeIfAbsent(database.get(DatabaseModel.HOST_ID), id -> new ArrayList<>())
                .add(String.valueOf((Object) database.get(DatabaseModel.NAME)));
        }
        return kept;
    }

    /**
     * The live instance an open cold migration is moving onto each asked host -- THE one read behind both the funnel
     * refusal above and the admin list's dead delete.
     *
     * @return destination host id to the first instance moving there; a host nothing moves onto is absent
     */
    public static @NonNull Map<Integer, Row> migrationsOnto(@NonNull Collection<Integer> serverIds) {
        Map<Integer, Row> byTarget = new HashMap<>();
        if (serverIds.isEmpty()) {
            return byTarget;
        }
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.MIGRATE_TARGET_ID.in(serverIds)).all()) {
            byTarget.putIfAbsent(instance.get(InstanceModel.MIGRATE_TARGET_ID), instance);
        }
        return byTarget;
    }

    /** The server with this unique name, or null if none. */
    public Row findByName(String name) {
        return findFirst(NAME, name);
    }

    // -- the runtime declaration ----------------------------------------------

    /** The host's declared runtime; a null column (pre-M070 row) folds to docker. */
    public static @NonNull String runtimeOf(@NonNull Row server) {
        String runtime = server.get(RUNTIME);
        return runtime == null || runtime.isBlank() ? RUNTIME_DOCKER : runtime;
    }

    /**
     * @return what this host's first storage area (its volume root) can do; {@link VolumeBackend#UNCHECKED} when never
     *         probed, {@link VolumeBackend#NONE} when unrecognised: the fail-closed answers placement needs
     */
    public static @NonNull VolumeBackend volumeBackendOf(@NonNull Row server) {
        Integer id = server.get(ID);
        Row first = id == null ? null : Models.get(StorageAreaModel.class).firstOf(id);
        return VolumeBackend.resolve(first == null ? null : first.get(StorageAreaModel.KIND));
    }

    /** Whether this host declares the Incus runtime. */
    public static boolean isIncus(@NonNull Row server) {
        return RUNTIME_INCUS.equals(runtimeOf(server));
    }

    /** Whether this host declares the Docker runtime, so a Docker daemon is there to address; any other runtime is not. */
    public static boolean runsDocker(@NonNull Row server) {
        return RUNTIME_DOCKER.equals(runtimeOf(server));
    }

    /** Whether this host's Incus daemon is reached over HTTPS (vs the local socket). */
    public static boolean isIncusHttps(@NonNull Row server) {
        String url = server.get(INCUS_URL);
        return isIncus(server) && url != null && url.trim().startsWith("https://");
    }

    /**
     * Whether this host declares an ssh ADMIN lane: a shell on the machine itself,
     * independent of what daemon it runs.
     *
     * AIDEV-NOTE: {@code ssh_target} is THE single authority for "there is a shell we can
     * reach", deliberately not {@link #MODE}. MODE is the DOCKER transport discriminator
     * ({@code local} vs {@code ssh}) and the host form stamps it from the RUNTIME, so an
     * Incus host is always {@code local} there and could never declare a shell through
     * it. For a docker host the two agree by construction: the form requires an
     * ssh_target for a docker host (mode ssh) and the reserved {@code local} row carries
     * none. This lane is what lets {@code IncusKernelIsolation} read the DAEMON HOST's
     * nftables for a host addressed over https.
     */
    public static boolean hasSshLane(@NonNull Row server) {
        String target = server.get(SSH_TARGET);
        return target != null && !target.isBlank();
    }

    /**
     * Whether this host's declared posture accepts TENANT workloads at all -- anything
     * other than {@code trusted_only}, including {@code dedicated} (one tenant owning the
     * whole machine is still a tenant).
     *
     * AIDEV-NOTE: THE single predicate behind every "does hostile code run here" gate, so
     * two gates cannot drift apart over the same question: placement on a trusted_only
     * host refuses every workload not charged to the operator, and kernel-truth isolation
     * verification is REQUIRED exactly when this answers true. A null posture folds to trusted_only, the column's
     * own default.
     */
    public static boolean acceptsTenantWorkloads(@NonNull Row server) {
        String posture = server.get(POSTURE);
        return posture != null && !POSTURE_TRUSTED_ONLY.equals(posture);
    }

    /**
     * Whether this host's posture PROMISES a boundary the given workload cannot provide:
     * a {@code vm_isolated} host declares that hostile tenants only ever meet each other
     * across a hypervisor, and a shared-kernel workload breaks that promise for every
     * workload already there, not just for itself.
     *
     * AIDEV-NOTE: this is the pairing "placement refuses a hostile workload
     * when the host posture cannot satisfy it" needs, and it lives HERE rather than in
     * the gate for the same reason {@link #acceptsTenantWorkloads} does: the posture
     * vocabulary is this model's, so what a posture permits is answered once. The other
     * three postures permit both isolations -- {@code trusted_only} refuses tenant
     * workloads outright one gate earlier (that is a TRUST decision, not a boundary one),
     * {@code dedicated} rations the host by owner, and {@code shared_container} is exactly
     * the posture whose shared kernel needs the operator acknowledgement.
     *
     * A vm_isolated host is deliberately NOT acknowledgeable: the honest way to run
     * containers on it is to declare shared_container and accept the risk, which is ONE
     * mechanism instead of two.
     */
    public static boolean postureRequiresVirtualMachine(@NonNull Row server,
                                                        @NonNull WorkloadIsolation isolation) {
        return POSTURE_VM_ISOLATED.equals(server.get(POSTURE))
            && isolation != WorkloadIsolation.VIRTUAL_MACHINE;
    }

    /**
     * Whether this host's posture is one an operator must explicitly accept the risk of
     * before hostile-tenant work lands on it -- {@code shared_container} and only that.
     */
    public static boolean postureNeedsAcknowledgement(@NonNull Row server) {
        return POSTURE_SHARED_CONTAINER.equals(server.get(POSTURE));
    }

    /**
     * Whether the stored acknowledgement answers for the posture this host declares TODAY
     * and for the CURRENT warning text. True when no acknowledgement is needed at all.
     *
     * Two independent invalidators, neither of which writes anything: a posture the
     * acknowledgement does not name (the schema hook normally erases those, so this is the
     * belt to its braces) and a {@link #POSTURE_WARNING_VERSION} bump.
     */
    public static boolean postureAcknowledged(@NonNull Row server) {
        if (!postureNeedsAcknowledgement(server)) {
            return true;
        }
        String acknowledged = server.get(ACKNOWLEDGED_POSTURE);
        Integer version = server.get(ACKNOWLEDGED_WARNING_VERSION);
        return acknowledged != null && acknowledged.equals(server.get(POSTURE))
            && version != null && version == POSTURE_WARNING_VERSION;
    }

    /**
     * Whether connecting to this host requires a pinned, operator-CONFIRMED identity:
     * every remote transport does (docker over ssh, incus over https), only the two
     * local-socket shapes do not. THE gate admission and placement key on -- never
     * re-derive from MODE alone, which says nothing about an Incus host. An unknown or
     * missing docker mode FAILS CLOSED: it requires a pin.
     */
    public static boolean requiresPinnedIdentity(@NonNull Row server) {
        if (isIncus(server)) {
            return isIncusHttps(server);
        }
        HostMode mode = HostMode.parse(server.get(MODE));
        return mode == null || mode.remote();
    }

    // -- THE canonical host-key derivation -----------------------------------

    /**
     * Fold any operator-facing host spelling to the canonical server NAME: null, blank
     * and {@code 0.0.0.0}-era empties become {@code local}, registry keys
     * ({@code hohenheim:<x>}) are unwrapped to their path, everything is trimmed.
     *
     * AIDEV-NOTE: THE one spelling normalisation. The local daemon used to be spelled
     * both {@code ""} and {@code "local"} across three separate normalisations
     * (DockerSiteRequestHandler, DatabaseService, StackParts), which would
     * have split one machine's port claims into two disjoint sets while every unique
     * constraint held. Every consumer -- runtime resolution ({@link #canonicalHostId})
     * AND the M051 legacy heal -- must route through this method; never re-derive.
     */
    public static @NonNull String canonicalSpelling(@Nullable Object raw) {
        if (raw == null) {
            return LOCAL_HOST_NAME;
        }
        String spelling = String.valueOf(raw).trim();
        if (spelling.indexOf(':') >= 0) {
            Identifier key = Identifier.tryParse(spelling);
            if (key != null) {
                spelling = key.getPath().trim();
            }
        }
        return spelling.isEmpty() ? LOCAL_HOST_NAME : spelling;
    }

    /**
     * THE batch resolution of stored host ids, where a null means the local daemon: each asked id to its server row,
     * in ONE read of the servers (the local daemon's row resolved once for a null). The single-spelling form is
     * {@link #canonicalHostId}.
     *
     * @return each asked id (null included) to its server row; an id naming no server is absent
     */
    public static @NonNull Map<@Nullable Integer, Row> hostsByStoredId(@NonNull Collection<@Nullable Integer> ids) {
        Set<Integer> stored = new HashSet<>();
        boolean local = false;
        for (Integer id : ids) {
            if (id == null) {
                local = true;
            } else {
                stored.add(id);
            }
        }
        Map<Integer, Row> servers = new HashMap<>();
        if (stored.isEmpty() && !local) {
            return servers;
        }
        // The local daemon's row is asked in the same statement as the stored ids, by its reserved name.
        Criteria asked = local && stored.isEmpty() ? NAME.eq(LOCAL_HOST_NAME)
            : local ? new CompositeCriteria(CompositeOperator.OR, ID.in(stored), NAME.eq(LOCAL_HOST_NAME))
                : ID.in(stored);
        for (Row server : Models.get(HostModel.class).find().where(asked).all()) {
            Integer id = server.get(ID);
            if (stored.contains(id)) {
                servers.put(id, server);
            }
            if (local && LOCAL_HOST_NAME.equals(server.get(NAME))) {
                servers.put(null, server);
            }
        }
        if (local && !servers.containsKey(null)) {
            // First use: the local daemon's row does not exist yet, and resolving it creates it.
            servers.put(null, localHostRow());
        }
        return servers;
    }

    /**
     * {@link #canonicalHostId} for many stored host ids at once (the records of one page), read through
     * {@link #hostsByStoredId}.
     *
     * @return each asked id (null included) to its canonical server id
     * @throws IllegalArgumentException when an id names no server, as {@link #canonicalHostId} does
     */
    public static @NonNull Map<@Nullable Integer, Integer> canonicalHostIds(
            @NonNull Collection<@Nullable Integer> ids) {
        Map<Integer, Integer> canonical = new HashMap<>();
        canonicalServers(ids).forEach((id, server) -> canonical.put(id, server.get(ID)));
        return canonical;
    }

    /**
     * {@link #canonicalNameOf} for many stored host ids at once (the apps of one list), read through
     * {@link #hostsByStoredId}.
     *
     * @return each asked id (null included) to its server's name
     * @throws IllegalArgumentException when an id names no server, as {@link #canonicalNameOf} does
     */
    public static @NonNull Map<@Nullable Integer, String> canonicalNamesOf(
            @NonNull Collection<@Nullable Integer> ids) {
        Map<Integer, String> names = new HashMap<>();
        canonicalServers(ids).forEach((id, server) -> names.put(id, String.valueOf((Object) server.get(NAME))));
        return names;
    }

    /** @throws IllegalArgumentException when an asked id names no server */
    private static @NonNull Map<@Nullable Integer, Row> canonicalServers(@NonNull Collection<@Nullable Integer> ids) {
        Map<Integer, Row> servers = hostsByStoredId(ids);
        for (Integer id : ids) {
            if (!servers.containsKey(id)) {
                throw new IllegalArgumentException("No server with id " + id);
            }
        }
        return servers;
    }

    /**
     * THE canonical host key: resolve any spelling (row id, {@code hohenheim:<id>}
     * registry key, server name, blank/"local") to the {@code servers.id} every
     * FK and port claim references.
     *
     * @throws IllegalArgumentException when the spelling names no known server
     */
    public static int canonicalHostId(@Nullable Object raw) {
        if (raw == null || raw instanceof Number) {
            // A stored host id, or none (the local daemon): THE batch resolver's rule, for one.
            Integer stored = raw == null ? null : ((Number) raw).intValue();
            return canonicalHostIds(Collections.singletonList(stored)).get(stored);
        }
        String spelling = canonicalSpelling(raw);
        if (LOCAL_HOST_NAME.equals(spelling)) {
            return localHostId();
        }
        Row byName = Models.get(HostModel.class).findByName(spelling);
        if (byName != null) {
            return byName.get(ID);
        }
        if (spelling.chars().allMatch(Character::isDigit)) {
            Integer stored = Integer.parseInt(spelling);
            return canonicalHostIds(List.of(stored)).get(stored);
        }
        throw new IllegalArgumentException("No server named '" + spelling + "'");
    }

    /**
     * The implicit local daemon's row id, creating its row when absent (idempotent, and safe
     * under concurrent first calls).
     */
    public static int localHostId() {
        return localHostRow().get(ID);
    }

    /**
     * The implicit local daemon's row, creating it when absent (idempotent, and safe under
     * concurrent first calls).
     *
     * AIDEV-NOTE: two first calls used to both miss the read and both insert; the loser hit
     * {@code servers_name_unique} and surfaced a raw duplicate-key failure from whatever
     * caller happened to resolve the local host first (a deploy, a seed, an API read). The
     * JVM lock serializes this process's callers; the unique index stays the arbiter across
     * processes, and losing that race reads the winner's row instead of failing.
     */
    public static synchronized @NonNull Row localHostRow() {
        HostModel model = Models.get(HostModel.class);
        Row row = model.findByName(LOCAL_HOST_NAME);
        if (row != null) {
            return row;
        }
        Row created = model.createEmptyRow();
        created.set(NAME, LOCAL_HOST_NAME);
        created.set(MODE, HostMode.LOCAL.token());
        try {
            model.save(created);
            return created;
        } catch (DuplicateKeyException lost) {
            Row winner = model.find().noCache().where(NAME.eq(LOCAL_HOST_NAME)).first();
            if (winner == null) {
                throw lost;
            }
            return winner;
        }
    }

    /** The display/transport name of a server id; a null id means the local daemon. */
    public static @NonNull String nameOf(@Nullable Integer serverId) {
        if (serverId == null) {
            Models.get(HostModel.class);   // fail fast on an unbooted model registry
            return LOCAL_HOST_NAME;
        }
        Row row = Models.get(HostModel.class).findById(serverId);
        if (row == null) {
            throw new IllegalArgumentException("No server with id " + serverId);
        }
        return String.valueOf(row.get(NAME));
    }

    /**
     * The name of the server any spelling resolves to through {@link #canonicalHostId}.
     *
     * @throws IllegalArgumentException when the spelling names no known server
     */
    public static @NonNull String canonicalNameOf(@Nullable Object raw) {
        return nameOf(canonicalHostId(raw));
    }

    /** The name a message shows for a server id: its name, or {@code #<id>} for a row that is gone. */
    public static @NonNull String labelOf(int serverId) {
        Row row = Models.get(HostModel.class).findById(serverId);
        return row != null ? labelOf(row) : "#" + serverId;
    }

    /** {@link #labelOf(int)} of a server row already read. */
    public static @NonNull String labelOf(@NonNull Row server) {
        Object name = server.get(NAME);
        return name != null ? String.valueOf(name) : "#" + server.get(ID);
    }

    /** The name a message shows for a {@link #RUNTIME} token: its translated label, the token itself when unknown. */
    public static @NonNull Microcopy runtimeLabel(@Nullable String runtime) {
        EnumField.EnumValue value = runtime == null ? null : RUNTIME.getValues().get(runtime);
        return value != null ? value.getLabel() : Microcopy.literal(String.valueOf(runtime));
    }

    /** The names a message shows for several {@link #RUNTIME} tokens, in token order: a list message argument. */
    public static @NonNull List<Microcopy> runtimeLabels(@NonNull Collection<String> runtimes) {
        List<Microcopy> labels = new ArrayList<>();
        for (String runtime : new TreeSet<>(runtimes)) {
            labels.add(runtimeLabel(runtime));
        }
        return labels;
    }

    /** The registry key a type-settings map stores for a host ({@code hohenheim:<id>}). */
    public static @NonNull String registryKeyOf(int serverId) {
        return HohenheimIds.id(String.valueOf(serverId)).toString();
    }

    /** What a reader calls a host row; a server is a whole Hohenheim install. */
    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("host", "hosts", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("host", "hosts", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "Server"; }

    @Override
    public String getTableName() { return "servers"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /**
     * What people do to a host is captured; the probes' stamps (heartbeat, failure, volume and memory readings) and
     * the port claim fence are bookkeeping no change captures.
     */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(LAST_SEEN_AT, LAST_ERROR_KIND, LAST_ERROR, UNANSWERED_SINCE, CAPABILITIES, PORT_CLAIM_FENCE));
}
