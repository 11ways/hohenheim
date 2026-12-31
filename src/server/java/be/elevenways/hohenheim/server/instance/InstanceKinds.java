package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceKindInfo;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Registration hook for the compile-time-discovered instance kinds plus the
 * server-side handler lookup (the UpstreamKindHandlers shape). Concrete InstanceKindHandler
 * implementations arrive via the generated BlastAutoLoadInit; nothing is
 * registered manually.
 *
 * AIDEV-NOTE: a handler is read out of THE registry, never a private handler map beside it;
 * an entry that is not a server handler fails closed as "unknown kind".
 */
public final class InstanceKinds {

    private InstanceKinds() {}

    /** Compile-time discovery hook (BlastAutoLoadInit). */
    public static void register(InstanceKindHandler handler) {
        InstanceKindRegistry.REGISTRY.add(handler.typeId(), handler);
    }

    /** Deliberately points a kind's id at another handler (a test standing a fake in for a production kind). */
    public static void replace(InstanceKindHandler handler) {
        InstanceKindRegistry.registry().replace(handler.typeId(), handler);
    }

    public static InstanceKindHandler getHandler(String typeIdentifier) {
        if (typeIdentifier == null) {
            return null;
        }
        Identifier id = Identifier.tryParse(typeIdentifier);
        return handlerFor(id);
    }

    /**
     * @return whether an app of this kind runs nothing at all ({@link InstanceKindHandler#runsNothing}): THE question
     *         of every surface about a workload that has no driver lane of its own ({@code WorkloadLane}), its power,
     *         console, backups and moves
     */
    public static boolean runsNothing(@NonNull Row instance) {
        InstanceKindHandler kind = handlerOf(instance);
        return kind != null && kind.runsNothing();
    }

    /** @return the handler of the instance row's kind, or null for an unknown kind */
    public static @Nullable InstanceKindHandler handlerOf(@NonNull Row instance) {
        return getHandler(instance.get(InstanceModel.KIND));
    }

    /**
     * @return whether the instance is an app ({@link InstanceKindHandler#isApp}): THE rule of what an app is, the Apps
     *         list, its tile and the sidebar badge one answer; an unknown kind is none
     */
    public static boolean isApp(@NonNull Row instance) {
        InstanceKindHandler handler = handlerOf(instance);
        return handler != null && handler.isApp();
    }

    /** @return how the instance is reached from outside, by its kind and its settings; NONE for an unknown kind */
    public static @NonNull PutOnlineReach reachOf(@NonNull Row instance) {
        InstanceKindHandler handler = handlerOf(instance);
        return handler == null ? PutOnlineReach.NONE : handler.reachOf(InstanceModel.settingsOf(instance));
    }

    /** @return every kind whose apps show more of themselves in a list of their own ({@link InstanceKindHandler#listFacts}) */
    public static @NonNull List<InstanceKindHandler> withListFacts() {
        List<InstanceKindHandler> kinds = new ArrayList<>();
        for (InstanceKindInfo kind : InstanceKindRegistry.registry()) {
            if (kind instanceof InstanceKindHandler handler && !handler.listFacts().isEmpty()) {
                kinds.add(handler);
            }
        }
        return kinds;
    }

    private static @Nullable InstanceKindHandler handlerFor(@Nullable Identifier id) {
        return id != null && InstanceKindRegistry.registry().get(id) instanceof InstanceKindHandler handler
            ? handler : null;
    }

    /**
     * @return whether records of this kind deploy through the release engine rather than
     *         owning a container; an unknown kind is NOT release-managed (fail closed)
     */
    public static boolean isReleaseManaged(@Nullable String kind) {
        InstanceKindHandler handler = kind == null ? null : getHandler(kind);
        return handler != null && handler.releaseManaged();
    }

    /**
     * Whether a PERSON may power a record of this kind, or whether its lifecycle belongs
     * to the product tier that generated it.
     *
     * AIDEV-NOTE: it reads {@code generatedOnly()} rather than adding a fact: a kind only
     * its owning tier may WRITE is a kind only its owning tier may DEPLOY -- the engine
     * container of a database is started by allocating the database, never by an operator
     * pressing Deploy in the fleet list. Adding a second declaration would let the two
     * drift, which is the defect requireAuthorable's note already records.
     *
     * @return false for an UNKNOWN kind (fail closed): a kind with no handler has no
     *         driver to deploy through, so the affordance could only refuse
     */
    public static boolean isUserDeployable(@Nullable String kind) {
        InstanceKindHandler handler = getHandler(kind);
        return handler != null && !handler.generatedOnly();
    }

    /**
     * Refuse a kind only an owning tier may author, in the ONE place that decides it.
     *
     * AIDEV-NOTE: the offer ({@link #authorableOptions}) and this refusal answer to one
     * declaration -- {@code generatedOnly()} -- for the reason requirePlaceableOn records:
     * a second copy of a refusal is the drift defect this seam removes. OwnedInstances'
     * write hook is a CALLER of this, not a second spelling of it.
     *
     * @throws Violations when the kind's handler declares itself generated-only
     */
    public static void requireAuthorable(@Nullable String kind) {

        InstanceKindHandler handler = getHandler(kind);

        if (handler == null || !handler.generatedOnly()) {
            return;
        }

        // getLabel(), never getDisplayName(): the display name is an English literal and
        // this sentence is translated, so the raw name would render a half-Dutch refusal.
        // A Microcopy ARGUMENT resolves in the reader's locale (protoblast MessageEvaluator).
        throw Violations.ofField(InstanceModel.KIND.getName(), kind,
            HohenheimMicrocopy.VIOLATIONS.of("instance_kind_owner_managed")
                .withArg("kind", handler.getLabel()));
    }

    /**
     * THE kind-versus-host runtime comparison, and the one spelling of its refusal.
     *
     * AIDEV-NOTE: the host runtime is passed in rather than derived from a row, because
     * the three callers legitimately disagree about an ABSENT host -- resolve folds a
     * missing row onto the local docker daemon, a migration target names it "absent" --
     * and only the comparison and the message must exist once.
     *
     * @return the named refusal, or null when the host runs what the kind requires
     */
    public static @Nullable Microcopy runtimeMismatch(@NonNull String hostName,
                                                      @NonNull String hostRuntime,
                                                      @NonNull Set<String> supportedRuntimes) {
        if (supportedRuntimes.contains(hostRuntime)) {
            return null;
        }
        return HohenheimMicrocopy.VIOLATIONS.of("host_runtime_mismatch")
            .withArg("name", hostName)
            .withArg("runtime", HostModel.runtimeLabel(hostRuntime))
            .withArg("required", HostModel.runtimeLabels(supportedRuntimes));
    }

    /** @throws Violations naming the host when its runtime is not one the kind supports */
    public static void requireRuntimeMatch(@NonNull String hostName, @NonNull String hostRuntime,
                                           @NonNull Set<String> supportedRuntimes) {
        Microcopy refusal = runtimeMismatch(hostName, hostRuntime, supportedRuntimes);
        if (refusal != null) {
            throw Violations.ofForm(refusal);
        }
    }

    /**
     * The kinds a human may actually create, as select options.
     *
     * AIDEV-NOTE: derived by SKIPPING what requireAuthorable refuses, never by a hand-kept
     * list -- a seventh kind answers for itself. Iteration follows REGISTRY order because
     * registry order is the display order EnumBadgeState derives its badge colours from,
     * so the picker and the badges must agree. This narrows the
     * OFFER only: every label-rendering path reads EnumField.getValues() and still
     * enumerates the whole registry, so an existing generated-only row keeps its label.
     */
    public static @NonNull List<FieldOption<String>> authorableOptions() {

        List<FieldOption<String>> options = new ArrayList<>();

        for (InstanceKindInfo entry : InstanceKindRegistry.registry()) {

            Identifier id = InstanceKindRegistry.registry().idOf(entry);

            if (id == null) {
                continue;
            }

            // generatedOnly() is a SERVER declaration, so the skip asks the entry as a handler.
            InstanceKindHandler handler = handlerFor(id);

            if (handler != null && handler.generatedOnly()) {
                continue;
            }

            Icon icon = entry.getIcon();
            FieldOption<String> option = FieldOption.of(id.toString(), entry.getLabel())
                .withDescription(entry.getDescription());

            options.add(icon == null ? option : option.withIcon(icon.name()));
        }

        return options;
    }

    /**
     * The kinds a human may create, each card saying what it needs when no host of a runtime it supports exists yet:
     * an LXC or VM card on an installation without an Incus host used to read like any other choice.
     *
     * AIDEV-NOTE: the card stays CHOOSABLE. The host pick's narrowing is the gate and explains an empty result itself
     * ("No admitted host currently accepts this workload"), so a dead card would only hide kinds on a fresh install
     * whose one host is not admitted yet, and a disabled value would also refuse the edit of a record that has it.
     * Inventory, not admission, decides: an inventoried host that is not admitted yet is the host pick's story.
     */
    public static @NonNull List<FieldOption<String>> placeableOptions() {
        Set<String> inventoried = new HashSet<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            inventoried.add(HostModel.runtimeOf(server));
        }
        List<FieldOption<String>> options = new ArrayList<>();
        for (FieldOption<String> option : authorableOptions()) {
            InstanceKindHandler handler = getHandler(option.value());
            if (handler == null || handler.supportedRuntimes().stream().anyMatch(inventoried::contains)) {
                options.add(option);
                continue;
            }
            Set<String> runtimes = new TreeSet<>(handler.supportedRuntimes());
            options.add(option.withDescription(runtimes.size() == 1
                ? HohenheimMicrocopy.INSTANCE.of("kind_needs_runtime_host")
                    .withArg("runtime", HostModel.RUNTIME.getValues().get(runtimes.iterator().next()).getLabel())
                : HohenheimMicrocopy.INSTANCE.of("kind_needs_host")));
        }
        return options;
    }

    /**
     * The kind cards a form shows for {@code record}: every placeable kind on a create, only the record's own
     * {@link #kindChangesOf} on a stored one.
     *
     * @param record the edited record from the form's edit context, null (or an unsaved row) on a create
     */
    public static @NonNull List<FieldOption<String>> kindOptionsFor(@Nullable Object record) {
        List<FieldOption<String>> placeable = placeableOptions();
        if (!(record instanceof Row stored) || !stored.has(InstanceModel.ID.getName())
                || stored.get(InstanceModel.ID) == null) {
            return placeable;
        }
        Set<String> changes = kindChangesOf(stored);
        List<FieldOption<String>> options = new ArrayList<>();
        for (FieldOption<String> option : placeable) {
            if (changes.contains(option.value())) {
                options.add(option);
            }
        }
        return options;
    }

    /**
     * Whether deploying this record means deploying CODE: a release-managed kind always does, another kind when it
     * says the record builds a source of its own ({@link InstanceKindHandler#deploysSource}). The start verb and the
     * Deployments tab both read this.
     *
     * @return false for an unknown kind (fail closed)
     */
    public static boolean deploysCode(@NonNull Row instance) {
        InstanceKindHandler handler = handlerOf(instance);
        return handler != null && (handler.releaseManaged() || handler.deploysSource(instance));
    }

    /**
     * Whether the record's start verb is offered: always where it deploys code (deploying again ships it again), and
     * on every other record (a container run from an image, a machine) only while its status says a start would bring
     * something up ({@link InstanceStatus#startable}); an unknown status offers none.
     */
    public static boolean offersStart(@NonNull Row instance) {
        if (deploysCode(instance)) {
            return true;
        }
        InstanceStatus status = InstanceStatus.forToken(instance.get(InstanceModel.STATUS));
        return status != null && status.startable();
    }

    /** Stored kind values whose handler passes the predicate, registry order. */
    public static @NonNull List<String> kindsWhere(@NonNull Predicate<InstanceKindHandler> predicate) {
        List<String> kinds = new ArrayList<>();
        for (InstanceKindInfo entry : InstanceKindRegistry.registry()) {
            Identifier id = InstanceKindRegistry.registry().idOf(entry);
            InstanceKindHandler handler = handlerFor(id);
            if (handler != null && predicate.test(handler)) {
                kinds.add(id.toString());
            }
        }
        return kinds;
    }

    /**
     * {@link #kindsWhere} read at the list's first use instead of now, for a declaration a class initializer builds
     * (a static form's sibling rule): the registry fills from the class index, which a class initializer must not
     * wait on.
     */
    public static @NonNull List<String> kindsWhereOnFirstRead(@NonNull Predicate<InstanceKindHandler> predicate) {
        return new AbstractList<>() {
            private volatile List<String> kinds;

            private List<String> kinds() {
                List<String> read = this.kinds;
                if (read == null) {
                    read = List.copyOf(kindsWhere(predicate));
                    this.kinds = read;
                }
                return read;
            }

            @Override
            public String get(int index) {
                return kinds().get(index);
            }

            @Override
            public int size() {
                return kinds().size();
            }
        };
    }

    /**
     * The isolations the registered kinds that run on {@code runtime} provide: what a host of that runtime could be
     * asked to place.
     *
     * @return the isolations, SHARED_KERNEL alone for a runtime no kind declares (the weakest, the conservative answer)
     */
    public static @NonNull Set<WorkloadIsolation> isolationsOn(@NonNull String runtime) {
        Set<WorkloadIsolation> isolations = EnumSet.noneOf(WorkloadIsolation.class);
        for (Identifier id : InstanceKindRegistry.registry().ids()) {
            InstanceKindHandler handler = handlerFor(id);
            if (handler != null && handler.supportedRuntimes().contains(runtime)) {
                isolations.add(handler.isolation());
            }
        }
        return isolations.isEmpty() ? EnumSet.of(WorkloadIsolation.SHARED_KERNEL) : isolations;
    }

    /**
     * @return the runtime of the host this record names (a missing host reads as the local Docker daemon); a linked
     *         server's record names a host of that server, read from the hosts this server keeps of it (its own
     *         local host for none), never this server's host of that id
     *
     * AIDEV-NOTE: a list asks this of every row it draws (the Kind field's access, kindChangesOf), so within a request
     * the runtimes of every server are read once ({@link #requestRuntimes}); found by AppTrashJourneyTest step 5, two
     * reads of the host per listed app. A host this request's read did not see (made after it) is read on its own.
     */
    public static @NonNull String hostRuntimeOf(@NonNull Row instance) {
        Row server;
        if (instance instanceof HeldRow held) {
            Integer hostId = instance.get(InstanceModel.HOST_ID);
            server = hostId != null ? PeerRecords.heldRow(Models.get(HostModel.class), held.peer() + "-" + hostId)
                : keptLocalHost(held.peer());
        } else {
            Integer stored = instance.get(InstanceModel.HOST_ID);
            Map<Integer, String> known = requestRuntimes();
            if (known != null && known.containsKey(stored)) {
                return known.get(stored);
            }
            server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(stored));
        }
        return server == null ? HostModel.RUNTIME_DOCKER : HostModel.runtimeOf(server);
    }

    /** The runtimes of this server's hosts by stored host id, the local host's under null too. */
    private static final IdentifierKey<Map<Integer, String>> HOST_RUNTIMES =
        IdentifierKey.of("hohenheim", "host_runtimes");

    /** @return every host's runtime by its stored id, read once per request; null outside a request */
    private static @Nullable Map<Integer, String> requestRuntimes() {
        Conduit conduit = RouteScope.currentConduit();
        return conduit == null ? null : conduit.memo(HOST_RUNTIMES, () -> {
            Map<Integer, String> runtimes = new HashMap<>();
            for (Row server : Models.get(HostModel.class).find().noCache().all()) {
                String runtime = HostModel.runtimeOf(server);
                runtimes.put(server.get(HostModel.ID), runtime);
                if (HostModel.LOCAL_HOST_NAME.equals(server.get(HostModel.NAME))) {
                    runtimes.put(null, runtime);
                }
            }
            return runtimes;
        });
    }

    /** @return the local daemon's host a linked server keeps of its own, by its reserved name; null for none kept */
    private static @Nullable Row keptLocalHost(@NonNull String peer) {
        for (Row host : PeerRecords.rowsOf(peer, Models.get(HostModel.class))) {
            if (HostModel.LOCAL_HOST_NAME.equals(host.get(HostModel.NAME))) {
                return host;
            }
        }
        return null;
    }

    /**
     * Whether this record's driver offers {@code lane}: its kind's declared driver on its host's runtime.
     *
     * @return false for an unknown kind or a runtime its kind does not declare (fail closed)
     */
    public static boolean offers(@NonNull Row instance, @NonNull WorkloadLane lane) {
        InstanceKindHandler handler = handlerOf(instance);
        return handler != null && lane.offeredBy(handler.driverOn(hostRuntimeOf(instance)));
    }

    /**
     * {@link #offers} for many records at once, the hosts of this server's records read in one statement: what an
     * operation's applicability asks of every app a list or a linked server's offers to its master judge.
     *
     * AIDEV-NOTE: outside a request {@link #hostRuntimeOf} has no request memo and reads the host of each record on
     * its own (two statements per app on a linked server telling its master its offers, LinkedServersJourneyTest
     * step 11d); a record whose host this read did not see is still read on its own.
     *
     * @return per record, in order, whether its driver offers {@code lane}
     */
    public static @NonNull List<Boolean> offering(@NonNull List<? extends Row> instances, @NonNull WorkloadLane lane) {
        List<Integer> stored = new ArrayList<>();
        for (Row instance : instances) {
            if (!(instance instanceof HeldRow)) {
                stored.add(instance.get(InstanceModel.HOST_ID));
            }
        }
        Map<Integer, Row> hosts = HostModel.hostsByStoredId(stored);
        List<Boolean> offered = new ArrayList<>();
        for (Row instance : instances) {
            InstanceKindHandler handler = handlerOf(instance);
            Integer hostId = instance.get(InstanceModel.HOST_ID);
            Row host = instance instanceof HeldRow ? null : hosts.get(hostId);
            String runtime = host != null ? HostModel.runtimeOf(host) : hostRuntimeOf(instance);
            offered.add(handler != null && lane.offeredBy(handler.driverOn(runtime)));
        }
        return offered;
    }

    /**
     * The kinds a stored record may be changed to: the ones its host's runtime runs, and, once a workload exists, only
     * those its driver can converge that workload into (the same isolation: a container never becomes a virtual
     * machine or back, which the Incus driver refuses by name at deploy). Its own kind is always among them.
     *
     * AIDEV-NOTE: changing what a record runs is creating it anew, so it is offered only to the work in flight that
     * may create unbound (the operator's, the system's, a holder of the global create permission). A person whose
     * creating a project's allowance binds keeps the kind its template made, and work with no caller changes none.
     */
    public static @NonNull Set<String> kindChangesOf(@NonNull Row stored) {
        String current = stored.get(InstanceModel.KIND);
        Set<String> kinds = new HashSet<>();
        if (current != null) {
            kinds.add(current);
        }
        AccessContext writer = TenantWrites.acting();
        if (!TenantWrites.actsAsOperator() && (writer == null || ProjectAllowances.binds(writer))) {
            return kinds;
        }
        InstanceKindHandler own = getHandler(current);
        String runtime = hostRuntimeOf(stored);
        boolean deployed = InstanceStatus.forToken(stored.get(InstanceModel.STATUS)) instanceof InstanceStatus status
            && status.deployed();
        for (FieldOption<String> option : authorableOptions()) {
            InstanceKindHandler handler = getHandler(option.value());
            if (handler != null && handler.supportedRuntimes().contains(runtime)
                    && (!deployed || own == null || handler.isolation() == own.isolation())) {
                kinds.add(option.value());
            }
        }
        return kinds;
    }

    /** @throws Violations on the kind entry when {@code stored} cannot be changed to {@code kind} */
    public static void requireKindChange(@NonNull Row stored, @Nullable String kind) {
        if (kind == null || kind.equals(stored.get(InstanceModel.KIND)) || kindChangesOf(stored).contains(kind)) {
            return;
        }
        InstanceKindHandler handler = getHandler(kind);
        throw Violations.ofField(InstanceModel.KIND.getName(), kind,
            HohenheimMicrocopy.VIOLATIONS.of("instance_kind_change_refused")
                .withArg("kind", handler == null ? Microcopy.literal(kind) : handler.getLabel()));
    }
}
