package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.AppLinkOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceLinkModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * THE funnel of app links: one app may reach another app of its server on named ports of it, by a stable name, over
 * a link network of the two (a {@link WorkloadLinkKind} of {@link WorkloadLinks}).
 *
 * AIDEV-NOTE: what is open is said, never pretended. The link network is Docker-internal and carries the link's
 * kernel policy (members reach each other over it and nothing else: no other app, the host, the metadata range), but
 * that policy keys on the network's subnet, so over it the two apps reach each other on EVERY port, both ways; the
 * declared ports are what the reaching app is told and what the reached app declares it listens on, not a kernel
 * rule. Narrowing to ports and direction would key on member addresses Docker assigns per connect, which the
 * isolation sweep's re-apply knows nothing of; every answer and read says so.
 *
 * AIDEV-NOTE: both sides are OWNER records (an application, never its release): the network is named after the pair
 * of owners and joined by each owner's CONSUMER container (ApplicationReleases), so it survives every deploy of either
 * side. The reached app answers to {@link #nameOf} on that network only, a name made of its code, and to a name per
 * code it had before ({@link #namesOf}): a server that joins a master gives every app another code, while the old name
 * stands in variables and settings. A container made before that answers to its former name alone until its app is
 * deployed again (Docker gives a member its names as it joins).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppLinks {

    /** The ending of every stable name an app is reached by. */
    public static final String NAME_ENDING = ".internal";

    /** The field a refusal of the app reached names. */
    private static final String TARGET = AppLinkOperations.TARGET.getName();

    /** The field a refusal of the ports names. */
    private static final String PORTS = AppLinkOperations.PORTS.getName();

    private static final Pattern PORT = Pattern.compile("(\\d{1,5})(?:/(tcp|udp))?");

    private AppLinks() {
    }

    // -- names ------------------------------------------------------------------------------------------------------

    /** @return the handle of the link network of one app reaching another, both owner records */
    public static @NonNull String linkHandle(int instanceId, int targetId) {
        return ControllerScope.handle(ControllerScope.KIND_APPLINK, instanceId + "-" + targetId);
    }

    /**
     * @return the name an app is told to be reached by over each of its links: its code, lower case, then
     *     {@link #NAME_ENDING}
     */
    public static @NonNull String nameOf(int appId) {
        return nameOfCode(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(appId)), appId);
    }
    /**
     * Every name the reached app of each link answers to on that link's network: {@link #nameOf}, then one per code it
     * had before, the last given up first. Three reads whatever the number of links, and one for each former code
     * another app has by now.
     *
     * AIDEV-NOTE: a former code another app has by now (one that moved here with it) stays this app's name on its own
     * links, for a name lives on one pair's network alone. Only where the reaching app is linked to that other app too
     * would it mean both; there it is the other's.
     *
     * @return the names by link id
     */
    private static @NonNull Map<Integer, List<String>> namesOf(@NonNull Collection<Row> links) {
        Set<String> targets = new LinkedHashSet<>();
        for (Row link : links) {
            targets.add(String.valueOf((Object) link.get(InstanceLinkModel.TARGET_INSTANCE_ID)));
        }
        Map<String, String> codes = RecordCodes.codesUnjudged(InstanceModel.MODEL_ID, targets);
        Map<String, List<String>> former = RecordCodes.formerCodesUnjudged(InstanceModel.MODEL_ID, targets);
        Set<String> spellings = new LinkedHashSet<>();
        former.values().forEach(spellings::addAll);
        Map<String, String> meant = spellings.isEmpty() ? Map.of()
            : RecordCodes.keysOfCodes(InstanceModel.MODEL_ID, spellings);
        Map<Integer, List<String>> names = new LinkedHashMap<>();
        for (Row link : links) {
            int targetId = link.get(InstanceLinkModel.TARGET_INSTANCE_ID);
            String target = String.valueOf(targetId);
            Set<String> said = new LinkedHashSet<>();
            said.add(nameOfCode(codes.get(target), targetId));
            for (String spelling : former.getOrDefault(target, List.of())) {
                String now = meant.get(spelling);
                if (now == null || now.equals(target) || Models.get(InstanceLinkModel.class).findPair(
                        link.get(InstanceLinkModel.INSTANCE_ID), Integer.parseInt(now)) == null) {
                    said.add(nameOfCode(spelling, targetId));
                }
            }
            names.put(link.get(InstanceLinkModel.ID), List.copyOf(said));
        }
        return names;
    }


    // -- ports ------------------------------------------------------------------------------------------------------

    /**
     * @return the ports the text names, each {@code 53/tcp} or {@code 53/udp}, ordered and once each
     * @throws Violations on the ports field for no port or a port that is not {@code number[/tcp|/udp]} in 1-65535
     */
    static @NonNull List<String> parsePorts(@Nullable String text) {
        Set<Port> ports = new TreeSet<>();
        for (String token : text == null ? new String[0] : text.trim().split("[,\\s]+")) {
            if (token.isEmpty()) {
                continue;
            }
            Matcher matcher = PORT.matcher(token.toLowerCase(Locale.ROOT));
            int number = matcher.matches() ? Integer.parseInt(matcher.group(1)) : 0;
            if (number < 1 || number > 65_535) {
                throw Violations.ofField(PORTS, text, HohenheimMicrocopy.VIOLATIONS.of("app_link_port_format")
                    .withArg("port", token));
            }
            ports.add(new Port(number, matcher.group(2) == null ? PublishedPort.TCP : matcher.group(2)));
        }
        if (ports.isEmpty()) {
            throw Violations.ofField(PORTS, text, HohenheimMicrocopy.VIOLATIONS.of("app_link_ports_required"));
        }
        return ports.stream().map(Port::text).toList();
    }

    /** One port of an app, ordered by number then protocol. */
    private record Port(int number, @NonNull String protocol) implements Comparable<Port> {

        @NonNull String text() {
            return this.number + "/" + this.protocol;
        }

        @Override
        public int compareTo(@NonNull Port other) {
            int byNumber = Integer.compare(this.number, other.number);
            return byNumber != 0 ? byNumber : this.protocol.compareTo(other.protocol);
        }
    }

    /**
     * The ports an app declares it listens on: its routed port (tcp) and every published port by its port inside the
     * workload.
     *
     * @return them as {@code 53/udp}, null when that is not knowable: none declared, or one named by a variable or
     *     spelled in a way the declaration refuses
     */
    static @Nullable Set<String> declaredPorts(@NonNull Row app) {
        Map<String, Object> settings = InstanceModel.settingsOf(app);
        Set<String> declared = new TreeSet<>();
        if (settings.get("container_port") instanceof Number routed && routed.intValue() > 0) {
            declared.add(routed.intValue() + "/" + PublishedPort.TCP);
        }
        try {
            for (PublishedPort port : PublishedPort.of(settings)) {
                if (port.containerVariable() != null) {
                    return null;
                }
                declared.add(port.containerPort() + "/" + port.protocol());
            }
        } catch (Violations unreadable) {
            return null;
        }
        return declared.isEmpty() ? null : declared;
    }

    // -- the funnel -------------------------------------------------------------------------------------------------

    /**
     * Whether the caller may be offered a link of this app at all: an operator, or a person of the project owning it
     * (the other app and the rest are judged at the call).
     */
    static boolean mayOffer(@NonNull Row app, @NonNull AccessContext caller) {
        return HohenheimAccess.isAdmin(caller)
            || Projects.projectOf(InstanceModel.MODEL_ID, app.get(InstanceModel.ID)) != null;
    }

    /**
     * Declare (or change the ports of) the app's link to another app, then join both apps' containers that exist to
     * the link network at once; a side not deployed joins at its deploy.
     *
     * @throws Violations every refusal, in words, before anything changes; a link network that cannot be made leaves
     *     no link behind
     */
    public static AppLinkOperations.@NonNull Linked link(@NonNull Row app, @Nullable Integer targetId,
                                                        @Nullable String given, @NonNull AccessContext caller) {
        Row target = requirePair(app, targetId, caller);
        List<String> ports = parsePorts(given);
        Set<String> declared = declaredPorts(target);
        if (declared != null) {
            for (String port : ports) {
                if (!declared.contains(port)) {
                    throw Violations.ofField(PORTS, given, HohenheimMicrocopy.VIOLATIONS
                        .of("app_link_port_not_declared").withArg("name", InstanceModel.nameOf(target))
                        .withArg("port", port).withArg("declared", String.join(" ", declared)));
                }
            }
        }
        int appId = app.get(InstanceModel.ID);
        int reachedId = target.get(InstanceModel.ID);
        InstanceLinkModel links = Models.get(InstanceLinkModel.class);
        Row link = links.findPair(appId, reachedId);
        boolean made = link == null;
        String before = made ? null : link.get(InstanceLinkModel.PORTS);
        if (made) {
            link = links.createEmptyRow();
            link.set(InstanceLinkModel.INSTANCE_ID, appId);
            link.set(InstanceLinkModel.TARGET_INSTANCE_ID, reachedId);
        }
        link.set(InstanceLinkModel.PORTS, String.join(" ", ports));
        links.save(link);
        List<String> waiting = new ArrayList<>();
        try {
            for (int side : List.of(appId, reachedId)) {
                if (!joinNow(link, side)) {
                    waiting.add(codeOf(side));
                }
            }
        } catch (IOException | RuntimeException failed) {
            // Nothing stays changed: a new link goes with its network, a changed one keeps its former ports.
            if (made) {
                links.delete(link);
                removeNetwork(app, link);
            } else {
                link.set(InstanceLinkModel.PORTS, before);
                links.save(link);
            }
            throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_failed")
                .withArg("reason", HohenheimViolations.reasonOf(failed)));
        }
        return new AppLinkOperations.Linked(nameOf(reachedId), String.join(" ", ports), waiting.isEmpty(),
            List.copyOf(waiting));
    }

    /**
     * Remove the app's link to another app: the link network goes first, every member disconnected, so the reach
     * closes at once, then the row.
     *
     * @return 1 when a link was removed
     * @throws Violations when there is no such link or the caller may not remove it, in words
     */
    public static int unlink(@NonNull Row app, @Nullable Integer targetId, @NonNull AccessContext caller) {
        requirePair(app, targetId, caller);
        Row link = Models.get(InstanceLinkModel.class).findPair(app.get(InstanceModel.ID), Objects.requireNonNull(
            targetId));
        if (link == null) {
            throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_missing"));
        }
        try {
            removeNetworkOrThrow(app, link);
        } catch (IOException failed) {
            throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_remove_failed")
                .withArg("reason", HohenheimViolations.reasonOf(failed)));
        }
        Models.get(InstanceLinkModel.class).delete(link);
        return 1;
    }

    /**
     * Every rule a link of two apps answers to, judged before anything changes.
     *
     * @return the app reached
     */
    private static @NonNull Row requirePair(@NonNull Row app, @Nullable Integer targetId,
                                            @NonNull AccessContext caller) {
        Row target = targetId == null ? null
            : Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(targetId)).first();
        if (target == null) {
            throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_target_missing"));
        }
        int appId = app.get(InstanceModel.ID);
        if (appId == targetId) {
            throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_self"));
        }
        for (Row side : List.of(app, target)) {
            if (side.get(InstanceModel.GENERATED_FOR_MODEL) != null) {
                throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_not_an_app")
                    .withArg("name", InstanceModel.nameOf(side)));
            }
        }
        if (!HohenheimAccess.isAdmin(caller)) {
            if (!HohenheimAccess.hasInstanceCapability(caller, targetId, HohenheimCapabilities.CONFIG)) {
                throw Violations.ofField(TARGET, targetId,
                    HohenheimMicrocopy.VIOLATIONS.of("app_link_target_not_permitted"));
            }
            Row project = Projects.projectOf(InstanceModel.MODEL_ID, appId);
            Row reached = Projects.projectOf(InstanceModel.MODEL_ID, targetId);
            if (project == null || reached == null
                    || !Objects.equals(project.get(ProjectModel.ID), reached.get(ProjectModel.ID))) {
                throw Violations.ofField(TARGET, targetId,
                    HohenheimMicrocopy.VIOLATIONS.of("app_link_across_projects"));
            }
        }
        int server = HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID));
        int reachedServer = HostModel.canonicalHostId(target.get(InstanceModel.HOST_ID));
        if (server != reachedServer) {
            throw Violations.ofField(TARGET, targetId, HohenheimMicrocopy.VIOLATIONS.of("app_link_server_mismatch")
                .withArg("name", InstanceModel.nameOf(target)).withArg("server", HostModel.nameOf(reachedServer))
                .withArg("app", InstanceModel.nameOf(app)).withArg("app_server", HostModel.nameOf(server)));
        }
        for (Row side : List.of(app, target)) {
            Microcopy refusal = noLinkNetworks(side);
            if (refusal != null) {
                throw Violations.ofField(TARGET, targetId, refusal);
            }
        }
        return target;
    }

    /** @return why the app's driver has no link networks, null when it has them */
    private static @Nullable Microcopy noLinkNetworks(@NonNull Row app) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(app);
        Row server = Models.get(HostModel.class).find()
            .where(HostModel.ID.eq(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)))).first();
        boolean docker = server == null || HostModel.RUNTIME_DOCKER.equals(HostModel.runtimeOf(server));
        if (handler != null && docker && handler.supportedRuntimes().contains(HostModel.RUNTIME_DOCKER)) {
            return null;
        }
        return HohenheimMicrocopy.VIOLATIONS.of("app_link_no_link_networks")
            .withArg("name", InstanceModel.nameOf(app)).withArg("kind", String.valueOf((Object) app.get(
                InstanceModel.KIND)));
    }

    /**
     * Join one side's container to the link network now, when it has one: the reached side under its name.
     *
     * @return whether the side's container is a member now; false when it has none yet (it joins at its deploy)
     * @throws IOException when the daemon cannot answer or the network cannot be enforced
     */
    private static boolean joinNow(@NonNull Row link, int ownerId) throws IOException {
        Integer consumerId = ApplicationReleases.consumerInstanceOf(ownerId);
        if (consumerId == null) {
            return false;
        }
        InstanceService.Resolved resolved = new InstanceService().resolve(consumerId);
        ContainerState state = resolved.liveStatus().state();
        if (state == ContainerState.UNREACHABLE) {
            throw new IOException("the daemon of " + HostModel.nameOf(resolved.serverId()) + " does not answer");
        }
        if (state == ContainerState.ABSENT) {
            return false;
        }
        if (!(resolved.runtime() instanceof LinkNetworkSupport support)) {
            throw new IOException("app " + InstanceModel.nameOf(resolved.row()) + " runs on a driver without link"
                + " networks");
        }
        if (WorkloadLinks.join(support, membership(link, ownerId), resolved.spec().handle(), true)) {
            WorkloadLinks.refreshPublishedPorts(resolved.runtime()::status, resolved.serverId(), consumerId,
                resolved.spec().handle());
        }
        return true;
    }

    /** The membership of one side of a link: the network of the pair, the reached side under its names. */
    private static WorkloadLinks.@NonNull Membership membership(@NonNull Row link, int ownerId) {
        int appId = link.get(InstanceLinkModel.INSTANCE_ID);
        int targetId = link.get(InstanceLinkModel.TARGET_INSTANCE_ID);
        return new WorkloadLinks.Membership(linkHandle(appId, targetId),
            OwnerLabels.of(InstanceLinkModel.MODEL_ID, link.get(InstanceLinkModel.ID)), Egress.NONE,
            ownerId == targetId ? namesOf(List.of(link)).get(link.get(InstanceLinkModel.ID)) : List.of(), null);
    }

    /**
     * The link networks a container of an app joins before it starts (AppLinkKind): one per link it is a side of,
     * named after its owner, so a release and a one-shot beside it join what the app does.
     *
     * @throws IOException by name when the other app now runs on another server
     */
    static @NonNull List<WorkloadLinks.Membership> memberships(InstanceService.@NonNull Resolved resolved)
            throws IOException {
        int ownerId = ApplicationReleases.linkOwnerOf(resolved.row());
        List<WorkloadLinks.Membership> memberships = new ArrayList<>();
        for (Row link : Models.get(InstanceLinkModel.class).findTouching(List.of(ownerId))) {
            int appId = link.get(InstanceLinkModel.INSTANCE_ID);
            int targetId = link.get(InstanceLinkModel.TARGET_INSTANCE_ID);
            Row other = Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(ownerId == appId ? targetId : appId)).first();
            if (other == null) {
                continue;
            }
            WorkloadLinks.requireOneServer(resolved, HostModel.canonicalHostId(other.get(InstanceModel.HOST_ID)),
                "linked app '" + InstanceModel.nameOf(other) + "'");
            memberships.add(membership(link, ownerId));
        }
        return memberships;
    }

    /** @return whether any link names this app, which a migration of it alone would break */
    public static boolean isLinked(int instanceId) {
        return !Models.get(InstanceLinkModel.class).findTouching(List.of(instanceId)).isEmpty();
    }

    /**
     * Remove every link of an app and their networks: called EXPLICITLY from {@code InstanceService.destroy}, which
     * soft-deletes and so fires no remove hook. Never throws: a network that cannot go is logged and left to the
     * reconciler, which reads it as an orphan once its row is gone.
     */
    public static void deleteForInstance(int instanceId) {
        InstanceLinkModel links = Models.get(InstanceLinkModel.class);
        for (Row link : links.findTouching(List.of(instanceId))) {
            // Trashed rows included: destroy sweeps the side it trashes; either side's server is the link's.
            InstanceModel instances = Models.get(InstanceModel.class);
            Row side = StoredRows.byId(instances, link.get(InstanceLinkModel.INSTANCE_ID));
            if (side == null) {
                side = StoredRows.byId(instances, link.get(InstanceLinkModel.TARGET_INSTANCE_ID));
            }
            try {
                if (side == null) {
                    Blast.log("APP-LINK: neither app of link", link.get(InstanceLinkModel.ID), "is stored; its"
                        + " network is left to the reconciler");
                } else {
                    removeNetworkOrThrow(side, link);
                }
            } catch (IOException | RuntimeException failed) {
                Blast.log("APP-LINK: could not remove the link network of link", link.get(InstanceLinkModel.ID),
                    "-", failed.getMessage());
            }
            links.delete(link);
        }
    }

    /** Remove a link's network, logging a failure: the undo of a link that could not be made. */
    private static void removeNetwork(@NonNull Row app, @NonNull Row link) {
        try {
            removeNetworkOrThrow(app, link);
        } catch (IOException | RuntimeException failed) {
            Blast.log("APP-LINK: could not remove the link network of a link not made -", failed.getMessage());
        }
    }

    /**
     * Remove a link's network, every member disconnected, verified gone: through a side's own driver while either side
     * has a container, else through its server's.
     */
    private static void removeNetworkOrThrow(@NonNull Row app, @NonNull Row link) throws IOException {
        int appId = link.get(InstanceLinkModel.INSTANCE_ID);
        int targetId = link.get(InstanceLinkModel.TARGET_INSTANCE_ID);
        List<InstanceService.Resolved> sides = new ArrayList<>();
        for (int side : List.of(appId, targetId)) {
            Integer consumerId = ApplicationReleases.consumerInstanceOf(side);
            if (consumerId != null) {
                try {
                    sides.add(new InstanceService().resolve(consumerId));
                } catch (RuntimeException gone) {
                    // a side being destroyed has no container to disconnect
                }
            }
        }
        LinkNetworkSupport support = null;
        for (InstanceService.Resolved side : sides) {
            if (side.runtime() instanceof LinkNetworkSupport own) {
                support = own;
                break;
            }
        }
        if (support == null) {
            if (noLinkNetworks(app) != null) {
                return;   // no link network was ever made for it
            }
            support = DockerInstanceRuntime.onHost(HostModel.nameOf(HostModel.canonicalHostId(
                app.get(InstanceModel.HOST_ID))), Egress.NONE);
        }
        support.removeLinkNetwork(linkHandle(appId, targetId));
        // The disconnect moved the published ports of both sides' running containers; re-observe them.
        for (InstanceService.Resolved side : sides) {
            WorkloadLinks.refreshPublishedPorts(side.runtime()::status, side.serverId(),
                side.row().get(InstanceModel.ID), side.spec().handle());
        }
    }

    // -- reads ------------------------------------------------------------------------------------------------------

    /** @return every link network the link rows say should exist, each on its app's server */
    static @NonNull List<WorkloadLinks.Live> live() {
        List<Row> links = Models.get(InstanceLinkModel.class).find().all();
        if (links.isEmpty()) {
            return List.of();
        }
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row link : links) {
            ids.add(link.get(InstanceLinkModel.INSTANCE_ID));
            ids.add(link.get(InstanceLinkModel.TARGET_INSTANCE_ID));
        }
        Map<Integer, Row> apps = new LinkedHashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(ids)).all()) {
            apps.put(app.get(InstanceModel.ID), app);
        }
        List<WorkloadLinks.Live> live = new ArrayList<>();
        for (Row link : links) {
            Row app = apps.get(link.get(InstanceLinkModel.INSTANCE_ID));
            Row target = apps.get(link.get(InstanceLinkModel.TARGET_INSTANCE_ID));
            if (app == null || target == null) {
                continue;
            }
            int serverId = HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID));
            if (serverId == HostModel.canonicalHostId(target.get(InstanceModel.HOST_ID))) {
                live.add(new WorkloadLinks.Live(serverId, linkHandle(app.get(InstanceModel.ID),
                    target.get(InstanceModel.ID)), Egress.NONE));
            }
        }
        return live;
    }

    /** The word a read names what an app reaches by. */
    static final String REACHES = "reaches";

    /** The word a read names what reaches an app by. */
    static final String REACHED_BY = "reached by";

    /**
     * What a read or a list of apps says of their links, both ways, in one read of the links and one of the other
     * apps' codes whatever the page: each app it reaches by code, names and ports, each app reaching it by code and
     * ports; an app the reader may not read is said as one.
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                      @NonNull AccessContext access) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        List<Row> links = Models.get(InstanceLinkModel.class).findTouching(ids);
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (links.isEmpty()) {
            return lines;
        }
        Set<String> others = new LinkedHashSet<>();
        for (Row link : links) {
            others.add(String.valueOf((Object) link.get(InstanceLinkModel.INSTANCE_ID)));
            others.add(String.valueOf((Object) link.get(InstanceLinkModel.TARGET_INSTANCE_ID)));
        }
        Map<String, String> codes = RecordCodes.codes(InstanceModel.MODEL_ID, others, access);
        Map<Integer, List<String>> names = namesOf(links);
        Map<Integer, List<String>> reaches = new LinkedHashMap<>();
        Map<Integer, List<String>> reachedBy = new LinkedHashMap<>();
        for (Row link : links) {
            int appId = link.get(InstanceLinkModel.INSTANCE_ID);
            int targetId = link.get(InstanceLinkModel.TARGET_INSTANCE_ID);
            String ports = link.get(InstanceLinkModel.PORTS);
            String target = codes.get(String.valueOf(targetId));
            String app = codes.get(String.valueOf(appId));
            if (ids.contains(appId)) {
                reaches.computeIfAbsent(appId, nothing -> new ArrayList<>()).add(target == null
                    ? access.text(HohenheimMicrocopy.INSTANCE.of("app_link_unreadable_app")) + " " + ports
                    : target + " as " + String.join(" or ", names.get(link.get(InstanceLinkModel.ID))) + " on "
                        + ports);
            }
            if (ids.contains(targetId)) {
                reachedBy.computeIfAbsent(targetId, nothing -> new ArrayList<>()).add((app == null
                    ? access.text(HohenheimMicrocopy.INSTANCE.of("app_link_unreadable_app")) : app) + " on " + ports);
            }
        }
        String open = access.text(HohenheimMicrocopy.INSTANCE.of("app_link_open"));
        reaches.forEach((id, said) -> lines.computeIfAbsent(String.valueOf(id), nothing -> new ArrayList<>())
            .add(new RecordReadLines.Line(REACHES, String.join("; ", said) + " (" + open + ")")));
        reachedBy.forEach((id, said) -> lines.computeIfAbsent(String.valueOf(id), nothing -> new ArrayList<>())
            .add(new RecordReadLines.Line(REACHED_BY, String.join("; ", said) + " (" + open + ")")));
        return lines;
    }

    /**
     * What an app's links say on its Network tab: each app it reaches and each app reaching it, with the ports; the
     * other apps' names and codes in one read each, whatever the number of links.
     */
    static @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        List<Row> links = Models.get(InstanceLinkModel.class).findTouching(List.of(appId));
        if (links.isEmpty()) {
            return List.of();
        }
        Set<Integer> others = new LinkedHashSet<>();
        for (Row link : links) {
            others.add(link.get(InstanceLinkModel.INSTANCE_ID));
            others.add(link.get(InstanceLinkModel.TARGET_INSTANCE_ID));
        }
        Map<Integer, String> names = new HashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(others)).all()) {
            names.put(app.get(InstanceModel.ID), InstanceModel.nameOf(app));
        }
        List<WorkloadLinks.Seen> seen = new ArrayList<>();
        Map<Integer, List<String>> namesOfLinks = namesOf(links);
        for (Row link : links) {
            int from = link.get(InstanceLinkModel.INSTANCE_ID);
            int to = link.get(InstanceLinkModel.TARGET_INSTANCE_ID);
            String ports = String.valueOf((Object) link.get(InstanceLinkModel.PORTS));
            if (from == appId) {
                seen.add(new WorkloadLinks.Seen(WorkloadLinks.Direction.CONNECTED_TO, "app_link:" + to,
                    HohenheimMicrocopy.APP_NETWORK.of("app_network_link_to")
                        .withArg("app", names.getOrDefault(to, String.valueOf(to)))
                        .withArg("name", namesOfLinks.get(link.get(InstanceLinkModel.ID)).stream()
                            .map(Microcopy::literal).toList()).withArg("ports", ports),
                    InstanceModel.MODEL_ID, to));
            }
            if (to == appId) {
                seen.add(new WorkloadLinks.Seen(WorkloadLinks.Direction.REACHES_IT, "app_link:" + from,
                    Microcopy.literal(names.getOrDefault(from, String.valueOf(from))), InstanceModel.MODEL_ID, from,
                    Microcopy.literal(ports), HohenheimMicrocopy.APP_NETWORK.of("app_network_over_link"), null));
            }
        }
        return seen;
    }

    /** @return an app's name on the links' network from one of its codes */
    private static @NonNull String nameOfCode(@Nullable String code, int appId) {
        return (code == null ? "app" + appId : code).toLowerCase(Locale.ROOT) + NAME_ENDING;
    }

    /** @return the code of an app as no reader judges it, its id when it has none */
    private static @NonNull String codeOf(int appId) {
        String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(appId));
        return code == null ? String.valueOf(appId) : code;
    }
}
