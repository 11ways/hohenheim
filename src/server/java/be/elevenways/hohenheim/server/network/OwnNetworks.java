package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.model.UniqueKey;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.GatewayRole;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.ProxmoxContainerConfig;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.GuestCardRefused;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.hohenheim.server.vpn.VpnReaches;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/**
 * The rules of networks of one's own ({@link NetworkModel}) and the apps on them ({@link NetworkMemberModel}),
 * installed on both schemas so the panel, the tools and the teardown of an app all answer to them, and what follows a
 * change: the names the inside zone holds, and the network on its machine written from its ONE computed state
 * ({@link OwnNetworkState}).
 *
 * AIDEV-NOTE: a network lives on an Incus server, which makes its bridge; every app on the same machine may join it,
 * a Docker app through the Docker network laid over that bridge. A member's card is given at once when it joins
 * beside its own connection (one that waited for a restart read as joined, nothing pending), and with every start
 * (a deploy reads {@link #cardsFor}); a card that is the app's connection comes by a restart once the join commits.
 * The network itself is written to its machine whenever it changes while it has apps, and at every start of one of
 * them, so a stopped or rebooted machine is brought level by the next start.
 *
 * AIDEV-NOTE: the names live in ONE inside-only zone per ending ({@code inside_only}), never answered on the public
 * listener: the inside listener (DnsServer.inside) answers it to the networks' forwarders.
 * AIDEV-NOTE: a managed database joins through the engine instance that serves it (DatabaseInstances.owned), as any
 * Docker app does, beside its own connection only (its kind declares Egress.NONE, {@link #opensNothing}); a shared
 * engine joins with every database on it, and only once its operator confirmed that (CONFIRMED_SHARED), whichever
 * surface adds it. It is named by its database or database server (OwnedInstances.knownAs), sends to the members
 * alone and is reached over the way in only when its row says so (OwnNetworkState.forwardRules).
 *
 * AIDEV-NOTE: an Incus guest's card is set up INSIDE it only for a membership whose row says Hohenheim manages it
 * (MANAGES_CARD, set by every join since DBN2b, or by its operator for an older one): an older card keeps its device
 * and its guest's files as they are, at every deploy and change. A name on a network changing (a join, a leave, a
 * rename) sets the managed members' guests up again after the commit (their hosts block); an edit that changes no
 * name or role touches no guest.
 *
 * AIDEV-NOTE: a member row names the APP; the container that holds its card is the app's WORKLOAD, an application's
 * serving release ({@link ApplicationReleases#consumerInstanceOf}). An address is fixed and Docker gives it to one
 * running container at a time, while a deploy runs two releases side by side: so a release is made with the cards when
 * it serves, or when the one that serves is stopped, and the card moves to the new release at the switch
 * ({@link #handOver}), the network's rules, which are by address, untouched. An application never takes a network's way
 * out: the release engine judges a release on the port it publishes, which an app whose connection is a network has
 * none of ({@link #beforeMemberWrite}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OwnNetworks {

    /**
     * What a network's state is written to: its machine's daemons and kernel, and its apps' cards there.
     *
     * AIDEV-NOTE: a call that writes a workload's cards is handed them, read from its app's member rows by its caller,
     * which keeps on those rows what it handed over and no more: a workload's resolved spec carries no cards (only a
     * create's does, {@link #cardsFor}), so nothing here may look for them there.
     */
    public interface Applier {

        /** Writes the network to its machine, idempotently, and reads its rules back. */
        void apply(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) throws IOException;

        /** Takes the network off its machine; a part already gone is no failure. */
        void remove(int networkId, @NonNull OwnNetworkMachine machine) throws IOException;

        /** @return every block the machine uses already, with what uses it */
        @NonNull List<NetworkSubnets.Used> used(@NonNull OwnNetworkMachine machine) throws IOException;

        /**
         * Changes one card on a workload at once: {@code was} null gives it the card its app joins with, null
         * {@code now} takes it off; see InstanceRuntime.changeCard.
         *
         * @param workloadId the instance whose container or guest it is: an application's release, never its record
         * @param was   the card as the member rows gave it, null for a card the app joins with
         * @param after every card the app has once the change is made ({@link OwnNetworks#changeCard})
         * @return what setting the card up inside its guest did that its operator is told
         */
        @NonNull GuestCardOutcome changeCard(int workloadId, @Nullable NetworkCard was, @Nullable NetworkCard now,
                                             @NonNull List<NetworkCard> after) throws IOException;

        /**
         * Sets one workload's managed cards up inside its guest again as its app's rows declare them, after a name on one
         * of its networks changed; see InstanceRuntime.settleCards.
         *
         * @param cards every card the app has, as its member rows declare them
         * @return what setting them up inside its guest did, which its member rows keep
         */
        default @NonNull GuestCardOutcome settleCards(int workloadId, @NonNull List<NetworkCard> cards)
                throws IOException {
            return GuestCardOutcome.NONE;
        }

        /**
         * Brings the ranges one running workload sends over its cards level with its app's rows, without a restart, after
         * what one of its networks reaches over the VPN changed; see InstanceRuntime.settleRoutes.
         *
         * @param cards every card the app has, as its member rows declare them, each with its routes
         */
        default @NonNull GuestCardOutcome settleRoutes(int workloadId, @NonNull List<NetworkCard> cards)
                throws IOException {
            return this.settleCards(workloadId, cards);
        }

        /**
         * Asks the network's resolvers through its way out the way its members' names leave (WayOutWatch).
         *
         * @return what the probe established; unknown where the machine cannot be asked
         */
        default WayOutWatch.@NonNull Probe probeWayOut(@NonNull OwnNetworkState state,
                                                      @NonNull OwnNetworkMachine machine) {
            return WayOutWatch.Probe.UNKNOWN;
        }
    }

    private static final String DOOMED = "hohenheim.network.doomed";
    private static final String MEMBERS_DOOMED = "hohenheim.network.members-doomed";
    private static final String RELABELLED = "hohenheim.network.relabelled";
    private static final String GATEWAY_WAS = "hohenheim.network.gateway-was";
    private static final String VPN_REACH_CHANGED = "hohenheim.network.vpn-reach-changed";
    private static final String JOINED = "hohenheim.network.joined";
    private static final String CONNECTION_CHANGED = "hohenheim.network.connection-changed";
    private static final String MANAGED_NOW = "hohenheim.network.managed-now";
    private static final String NAMES_CHANGED = "hohenheim.network.names-changed";

    private static final Pattern LABEL = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$");

    /** The longest label a network or an app on it is given. */
    private static final int LABEL_LENGTH = 40;

    /** Set while an app's teardown removes its member rows: its gateway place goes with it instead of refusing. */
    private static final ThreadLocal<Boolean> SWEEPING = ThreadLocal.withInitial(() -> false);

    private static final Applier MACHINE = new MachineApplier();

    private static volatile @Nullable Applier override;

    private static volatile boolean installed;

    private OwnNetworks() {
    }

    /** @param applier the applier networks are written through, or null for their machines */
    public static void overrideForTest(@Nullable Applier applier) {
        override = applier;
    }

    /** @return the applier of real machines, for a test's own that plays the networks alone and leaves cards to it */
    public static @NonNull Applier machineForTest() {
        return MACHINE;
    }

    static @NonNull Applier applier() {
        Applier installedOne = override;
        return installedOne != null ? installedOne : MACHINE;
    }

    /** @return what a probe of the network's way out through an app established ({@link Applier#probeWayOut}) */
    static WayOutWatch.@NonNull Probe probeWayOut(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) {
        return applier().probeWayOut(state, machine);
    }

    /** Installs the rules on both schemas; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        NetworkModel.SCHEMA.addBeforeValidateHook(OwnNetworks::beforeNetworkWrite);
        NetworkModel.SCHEMA.addAfterSaveHook(OwnNetworks::afterNetworkSave);
        NetworkModel.SCHEMA.addBeforeRemoveHook(OwnNetworks::beforeNetworkRemove);
        NetworkModel.SCHEMA.addAfterRemoveHook(OwnNetworks::afterNetworkRemove);
        NetworkMemberModel.SCHEMA.addBeforeValidateHook(OwnNetworks::beforeMemberWrite);
        NetworkMemberModel.SCHEMA.addAfterSaveHook(OwnNetworks::afterMemberSave);
        NetworkMemberModel.SCHEMA.addBeforeRemoveHook(OwnNetworks::beforeMemberRemove);
        NetworkMemberModel.SCHEMA.addAfterRemoveHook(OwnNetworks::afterMemberRemove);
        VpnWayIns.install();
        RecordReadLines.register(NetworkModel.MODEL_ID, OwnNetworks.class, OwnNetworks::readLines);
        OwnNetworkNames.install();
    }

    /**
     * A read of networks: each one's apps by name and address, each a database's engine by its database's code and
     * whether the VPN reaches it, and how it is left; the same few statements however many networks and apps it reads.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        // A key that is no network's number reads nothing, as a key no network has: a read is asked by any caller's
        // keys, and one such key must not fail the whole read of the others.
        List<Integer> ids = keys.stream().map(OwnNetworks::idOf).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Row> networks = Models.get(NetworkModel.class).find().where(NetworkModel.ID.in(ids)).all();
        Map<Integer, List<Row>> memberRows = membersOf(ids);
        Map<Integer, Row> servers = serversOf(networks);
        Map<Integer, OwnNetworkState> states = statesOf(networks, memberRows, servers);
        List<Integer> memberIds = states.values().stream().flatMap(state -> state.members().stream())
            .map(OwnNetworkState.Member::instanceId).toList();
        List<Row> apps = memberIds.isEmpty() ? List.of()
            : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(memberIds)).all();
        List<OwnedInstances.Known> known = OwnedInstances.knownAsAll(apps);
        List<String> knownCodes = OwnedInstances.codesOf(known);
        Map<Integer, String> codes = new HashMap<>();
        Map<Integer, Row> appsById = new HashMap<>();
        Map<Integer, String> names = new HashMap<>();
        for (int i = 0; i < apps.size(); i++) {
            Integer id = apps.get(i).get(InstanceModel.ID);
            appsById.put(id, apps.get(i));
            names.put(id, shownNameOf(apps.get(i), known.get(i)));
            if (knownCodes.get(i) != null) {
                codes.put(id, knownCodes.get(i));
            }
        }
        Map<String, List<RecordReadLines.Line>> read = new LinkedHashMap<>();
        Map<Integer, Row> networksById = new HashMap<>();
        networks.forEach(network -> networksById.put(network.get(NetworkModel.ID), network));
        // Asked once however many networks are read, and only for one that asks something of the VPN.
        boolean unopened = networks.stream().anyMatch(VpnWayIns::wantsApp) && !VpnWayIns.opensNetworks();
        for (OwnNetworkState state : states.values()) {
            Map<Integer, String> changedFiles = new HashMap<>();
            Set<Integer> byHand = new HashSet<>();
            for (Row row : memberRows.getOrDefault(state.networkId(), List.of())) {
                String file = row.get(NetworkMemberModel.GUEST_FILE_CHANGED);
                if (file != null) {
                    changedFiles.put(row.get(NetworkMemberModel.INSTANCE_ID), file);
                }
                if (Boolean.TRUE.equals(row.get(NetworkMemberModel.CARD_BY_HAND))) {
                    byHand.add(row.get(NetworkMemberModel.INSTANCE_ID));
                }
            }
            List<RecordReadLines.Line> lines = new ArrayList<>();
            lines.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_way_out")),
                access.text(state.wayOut().description())));
            lines.addAll(wayOutLines(state, networksById.get(state.networkId()), appsById, names, access));
            OwnNetworkState.Member gatewayMember = state.gatewayMember();
            Row server = servers.get((Integer) networksById.get(state.networkId()).get(NetworkModel.SERVER_ID));
            lines.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK.of(
                "net_read_other_names")), access.text(otherNamesWords(state.wayOut(), state.name(),
                server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME)),
                gatewayMember == null ? null : names.get(gatewayMember.instanceId()), state.resolvers()))));
            lines.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_names_under")),
                state.domain()));
            Row network = networksById.get(state.networkId());
            Microcopy reaches = VpnReaches.reachedWords(network);
            if (reaches != null) {
                StringBuilder said = new StringBuilder(access.text(reaches));
                VpnReaches.troubleWords(network).forEach(trouble -> said.append(". ").append(access.text(trouble)));
                lines.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK.of(
                    "net_read_vpn_reaches")), said.toString()));
            }
            if (unopened && VpnWayIns.wantsApp(network)) {
                lines.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK.of(
                    "net_read_over_the_vpn")), access.text(VpnWayIns.notOpenedWords(network))));
            }
            Map<Integer, Microcopy> unrouted = VpnRoutes.troublesOf(state.networkId());
            for (OwnNetworkState.Member member : state.members()) {
                String code = codes.get(member.instanceId());
                lines.add(new RecordReadLines.Line(code == null
                    ? access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_app")) : code,
                    access.text(nameLine(state, member)) + (member.takesWayOut() ? "" : " " + access.text(
                        HohenheimMicrocopy.OWN_NETWORK.of("net_keeps_own_way_out")))
                    + (member.opensNothing() ? " " + access.text(HohenheimMicrocopy.OWN_NETWORK.of(
                        member.reachedOverVpn() ? "net_read_over_vpn" : "net_read_not_over_vpn")) : "")
                    + (changedFiles.containsKey(member.instanceId()) ? " " + access.text(guestFileWords(
                        changedFiles.get(member.instanceId()))) : "")
                    + (byHand.contains(member.instanceId()) ? " " + access.text(byHandWords(state, member)) : "")
                    + cardWords(state.cardOf(member), state.name(), access)
                    + (unrouted.containsKey(member.instanceId())
                        ? " " + access.text(unrouted.get(member.instanceId())) : "")));
            }
            read.put(String.valueOf(state.networkId()), lines);
        }
        return read;
    }

    /** @return the network number a read's key names, null for a key that is none */
    private static @Nullable Integer idOf(@NonNull String key) {
        try {
            return Integer.valueOf(key);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /** @return the words saying Hohenheim gave one of the guest's own files a line, for a join's answer and a read */
    public static @NonNull Microcopy guestFileWords(@NonNull String file) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_card_guest_file").withArg("file", file);
    }

    /**
     * @return what a join's answer says beyond its line: what its operator sets up inside a guest Hohenheim cannot set
     *         the card up in, else a file of the guest's own Hohenheim changed and that its card comes up only at the
     *         app's next start; null for none
     */
    public static @Nullable Microcopy joinWords(@NonNull Row member) {
        Row network = Models.get(NetworkModel.class).findById(member.get(NetworkMemberModel.NETWORK_ID));
        if (network != null && Boolean.TRUE.equals(member.get(NetworkMemberModel.CARD_BY_HAND))) {
            OwnNetworkState state = stateOf(network);
            OwnNetworkState.Member own = state.memberOf(member.get(NetworkMemberModel.INSTANCE_ID));
            if (own != null) {
                Microcopy byHand = byHandWords(state, own);
                NetworkCard card = state.cardOf(own);
                return card.routes().isEmpty() ? byHand : HohenheimMicrocopy.OWN_NETWORK.of("net_app_added_and")
                    .withArg("added", byHand).withArg("then", routesByHandWords(card));
            }
        }
        String file = member.get(NetworkMemberModel.GUEST_FILE_CHANGED);
        Microcopy fileWords = file == null ? null : guestFileWords(file);
        if (member.get(NetworkMemberModel.CARD_WAITS_SINCE) == null) {
            return fileWords;
        }
        Microcopy waits = nextStartWords(network == null ? "" : network.get(NetworkModel.NAME));
        return fileWords == null ? waits : HohenheimMicrocopy.OWN_NETWORK.of("net_app_added_and")
            .withArg("added", fileWords).withArg("then", waits);
    }

    /** @return the words saying an app's card on that network comes up only at its next start */
    public static @NonNull Microcopy nextStartWords(@NonNull String network) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_card_next_start").withArg("network", network);
    }

    /**
     * An app's read lines naming each card on a network of its own Hohenheim sets up inside it by its name there
     * ({@link NetworkCard#nameInside}), and saying each such card its running guest could not bring up when it joined,
     * which comes up at its next start, until it started since (every start stamps the row that runs, an application's
     * serving release); a bounded number of queries however many apps are read.
     *
     * @return per app key, its cards' lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> appLines(@NonNull List<Row> apps,
                                                                           @NonNull AccessContext access) {
        if (apps.isEmpty()) return Map.of();
        List<Row> members = Models.get(NetworkMemberModel.class).findOfApps(apps.stream()
            .map(app -> (Integer) app.get(InstanceModel.ID)).toList());
        if (members.isEmpty()) return Map.of();
        List<Row> marked = members.stream().filter(member -> member.get(NetworkMemberModel.CARD_WAITS_SINCE) != null)
            .toList();
        Map<Integer, Row> runtimes = marked.isEmpty() ? Map.of() : ApplicationReleases.runtimeRows(apps);
        Map<Integer, Row> networks = new HashMap<>();
        for (Row network : Models.get(NetworkModel.class).find().where(NetworkModel.ID.in(members.stream()
                .map(member -> (Integer) member.get(NetworkMemberModel.NETWORK_ID)).distinct().toList())).all()) {
            networks.put(network.get(NetworkModel.ID), network);
        }
        String cardLabel = access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_card"));
        String waitsLabel = access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_card_waits"));
        String wayOutLabel = access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_way_out"));
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        for (Row member : members) {
            Row networkRow = networks.get((Integer) member.get(NetworkMemberModel.NETWORK_ID));
            String network = networkRow == null ? "" : networkRow.get(NetworkModel.NAME);
            List<RecordReadLines.Line> own = lines.computeIfAbsent(String.valueOf((Object) member.get(
                NetworkMemberModel.INSTANCE_ID)), key -> new ArrayList<>());
            String inside = NetworkCard.nameInsideOf(member.get(NetworkMemberModel.NETWORK_ID),
                Boolean.TRUE.equals(member.get(NetworkMemberModel.MANAGES_CARD)),
                Boolean.TRUE.equals(member.get(NetworkMemberModel.TAKES_WAY_OUT)));
            if (inside != null) {
                own.add(new RecordReadLines.Line(cardLabel, access.text(cardNameWords(network, inside))));
            }
            Instant since = member.get(NetworkMemberModel.CARD_WAITS_SINCE);
            if (since != null && stillWaits(since, runtimes.get((Integer) member.get(
                    NetworkMemberModel.INSTANCE_ID)))) {
                own.add(new RecordReadLines.Line(waitsLabel, access.text(nextStartWords(network))));
            }
            Microcopy shut = networkRow == null ? null : shutWords(networkRow, member);
            if (shut != null) {
                own.add(new RecordReadLines.Line(wayOutLabel, access.text(shut)));
            }
        }
        lines.values().removeIf(List::isEmpty);
        return lines;
    }

    /**
     * @return an app's read words that nothing has left through its network's way out since then: the way out's own,
     *         or a member's taking it; null while Hohenheim does not hold that, or for a member keeping its own way out
     */
    private static @Nullable Microcopy shutWords(@NonNull Row network, @NonNull Row member) {
        Instant since = NetworkModel.wayOutOf(network) == NetworkWayOut.APP ? WayOutWatch.passesNothingSince(network)
            : null;
        if (since == null) {
            return null;
        }
        Object app = member.get(NetworkMemberModel.INSTANCE_ID);
        if (app.equals(network.get(NetworkModel.GATEWAY_INSTANCE_ID))) {
            return HohenheimMicrocopy.OWN_NETWORK.of("net_app_passes_nothing").withArg("network",
                String.valueOf((Object) network.get(NetworkModel.NAME))).withArg("since", since);
        }
        return Boolean.TRUE.equals(member.get(NetworkMemberModel.TAKES_WAY_OUT))
            ? HohenheimMicrocopy.OWN_NETWORK.of("net_member_shut").withArg("network",
                String.valueOf((Object) network.get(NetworkModel.NAME))).withArg("since", since)
            : null;
    }

    /**
     * @param runtime the row every start of the app stamps (ApplicationReleases.runtimeRows), null for none
     * @return whether a card waiting since then still waits: the app has not started since
     */
    private static boolean stillWaits(@NonNull Instant since, @Nullable Row runtime) {
        Instant started = runtime == null ? null : runtime.get(InstanceModel.STARTED_AT);
        return started == null || started.isBefore(since);
    }

    /**
     * THE record on the member rows of what setting an app's cards up inside its guest did, for every path that sets
     * one up (a join, a manage, a settle after a name or a range changed, a deploy or start): the guest's own file it
     * changed, whether its operator sets the card up by hand, since when a card its running guest could not bring up
     * waits for the app's next start, which a card brought up now no longer does, and the ranges it was given.
     *
     * AIDEV-NOTE: a card its operator sets up by hand is no longer MANAGED: no settle, converge or rename touches it
     * inside its guest again, and it becomes managed only when its operator turns {@code manages_card} on (the manage
     * path), which the by-hand words say. Written past the member hook, which refuses an operator's turning it off.
     *
     * @param cards the cards the set-up was asked of, never one its workload was not handed; a card the outcome says
     *              nothing was written for ({@link GuestCardOutcome#leftAsFound}) keeps the ranges its row says
     */
    public static void cardsSetUp(int instanceId, @NonNull Collection<NetworkCard> cards,
                                  @NonNull GuestCardOutcome outcome) {
        for (NetworkCard card : cards) {
            if (outcome.guestFileChanged() != null) {
                memberRows(card.networkId(), instanceId)
                    .assign(NetworkMemberModel.GUEST_FILE_CHANGED, outcome.guestFileChanged()).updateAll();
            }
            if (outcome.byHand()) {
                memberRows(card.networkId(), instanceId).assign(NetworkMemberModel.CARD_BY_HAND, true)
                    .assign(NetworkMemberModel.MANAGES_CARD, false).updateAll();
            } else {
                memberRows(card.networkId(), instanceId).where(NetworkMemberModel.CARD_BY_HAND.eq(true))
                    .assign(NetworkMemberModel.CARD_BY_HAND, false).updateAll();
            }
            cardWaits(card.networkId(), instanceId, outcome.upAtNextStart().contains(card.guestName()));
        }
        routesGiven(instanceId, outcome.byHand() ? List.of() : cards.stream()
            .filter(card -> !outcome.leftAsFound().contains(card.guestName())).toList());
    }

    /**
     * Keeps on the member rows which ranges each card's workload now holds a route to, or gets with its next start;
     * what a round compares with what its network reaches (VpnRoutes), so a route is never written twice nor missed.
     */
    public static void routesGiven(int instanceId, @NonNull Collection<NetworkCard> cards) {
        for (NetworkCard card : cards) {
            String given = rangesOf(card);
            Row member = memberRows(card.networkId(), instanceId).first();
            if (member != null && !Objects.equals(member.get(NetworkMemberModel.VPN_ROUTES), given)) {
                memberRows(card.networkId(), instanceId).assign(NetworkMemberModel.VPN_ROUTES, given).updateAll();
            }
        }
    }

    /** @return a card's ranges as {@link NetworkMemberModel#VPN_ROUTES} keeps them, null for none */
    static @Nullable String rangesOf(@NonNull NetworkCard card) {
        return card.routes().isEmpty() ? null : String.join(",", card.ranges());
    }

    /**
     * @return the cards an app's member rows give it now, the networks themselves left as they are; empty with no
     *         datasource to ask
     */
    public static @NonNull List<NetworkCard> cardsHeldBy(int instanceId) {
        return Models.get(NetworkMemberModel.class).resolvesDatasource() ? cardsOf(instanceId) : List.of();
    }

    /** @return the app's card on every network of its own it is on, as its member rows declare them */
    static @NonNull List<NetworkCard> cardsOf(int instanceId) {
        List<NetworkCard> cards = new ArrayList<>();
        for (Row row : Models.get(NetworkMemberModel.class).findOfApps(List.of(instanceId))) {
            Row network = Models.get(NetworkModel.class).findById(row.get(NetworkMemberModel.NETWORK_ID));
            OwnNetworkState state = network == null ? null : stateOf(network);
            OwnNetworkState.Member member = state == null ? null : state.memberOf(instanceId);
            if (member != null) {
                cards.add(state.cardOf(member));
            }
        }
        return cards;
    }

    /**
     * Says on the member's row whether its card waits for the app's next start: a waiting card keeps the first moment
     * it waited since the app last started, and a card that came up waits no more.
     */
    private static void cardWaits(int networkId, int instanceId, boolean waits) {
        if (!waits) {
            memberRows(networkId, instanceId).where(NetworkMemberModel.CARD_WAITS_SINCE.isNotNull())
                .assign(NetworkMemberModel.CARD_WAITS_SINCE, null).updateAll();
            return;
        }
        Row member = memberRows(networkId, instanceId).first();
        Instant since = member == null ? null : member.get(NetworkMemberModel.CARD_WAITS_SINCE);
        if (since != null) {
            Row app = Models.get(InstanceModel.class).findById(instanceId);
            if (app != null && stillWaits(since, ApplicationReleases.runtimeRows(List.of(app)).get(instanceId))) {
                return;
            }
        }
        memberRows(networkId, instanceId).assign(NetworkMemberModel.CARD_WAITS_SINCE, Now.instant()).updateAll();
    }

    /** @return the query of the app's member row on that network */
    private static @NonNull QueryBuilder<Row> memberRows(int networkId, int instanceId) {
        return Models.get(NetworkMemberModel.class).find().where(NetworkMemberModel.NETWORK_ID.eq(networkId))
            .where(NetworkMemberModel.INSTANCE_ID.eq(instanceId));
    }

    /** @return what its operator sets up inside a guest Hohenheim cannot set the member's card up in */
    static @NonNull Microcopy byHandWords(@NonNull OwnNetworkState state, OwnNetworkState.@NonNull Member member) {
        NetworkCard card = state.cardOf(member);
        return HohenheimMicrocopy.OWN_NETWORK.of("net_card_by_hand").withArg("address", card.address())
            .withArg("prefix", card.prefixLength()).withArg("gateway", card.gateway()).withArg("domain", card.domain())
            .withArg("setting", HohenheimMicrocopy.OWN_NETWORK.of("net_manages_card"));
    }

    /** @return the routes its operator sets by hand in a guest Hohenheim leaves alone: each range and where it goes */
    static @NonNull Microcopy routesByHandWords(@NonNull NetworkCard card) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_routes_by_hand").withArg("ranges",
            String.join(", ", card.ranges())).withArg("via", card.routes().getFirst().via());
    }

    // -- what a deploy reads ------------------------------------------------------

    /**
     * The cards a workload is made with on networks of one's own, each network written to its machine first, so a
     * started app finds its network as its rows declare it; a network's way in gets its card at the way-in address.
     *
     * @return its app's cards; none for a release while another one of its application holds them, which hands them
     *         over at the switch ({@link #handOver})
     * @throws DeployFailure.Named when a network cannot be written, naming it: the app does not start on a network
     *                             that is not there
     */
    public static @NonNull List<NetworkCard> cardsFor(int workloadId) throws IOException {
        List<NetworkCard> cards = new ArrayList<>();
        Row workload = Models.get(InstanceModel.class).findById(workloadId);
        int app = workload == null ? workloadId : ApplicationReleases.linkOwnerOf(workload);
        boolean release = app != workloadId;
        List<Row> members = Models.get(NetworkMemberModel.class).findOfApps(List.of(app));
        if (release && (members.isEmpty() || heldBeside(app, workloadId))) {
            return List.of();
        }
        for (Row member : members) {
            Row network = Models.get(NetworkModel.class).findById(member.get(NetworkMemberModel.NETWORK_ID));
            if (network == null) {
                continue;
            }
            OwnNetworkState state = stateOf(network);
            applyForStart(state, network);
            OwnNetworkState.Member own = state.memberOf(app);
            if (own != null && !(release && own.takesWayOut())) {
                cards.add(state.cardOf(own));
            }
        }
        if (release) {
            clearForStart(app, workload, cards);
            return List.copyOf(cards);
        }
        Integer wayInOf = VpnWayIns.networkOfWayIn(workload);
        Row network = wayInOf == null ? null : Models.get(NetworkModel.class).findById(wayInOf);
        if (network != null) {
            OwnNetworkState state = stateOf(network);
            applyForStart(state, network);
            cards.add(state.wayInCard());
        }
        return List.copyOf(cards);
    }

    // -- the release that holds an application's cards ----------------------------

    /** One change at a time of which release of an application holds its cards, by application id. */
    private static final KeyedLocks<Integer> PLACES = new KeyedLocks<>();

    /**
     * The release each application's cards were last handed to, by application id.
     *
     * AIDEV-NOTE: kept in memory as VpnRoutes keeps what it wrote: after a boot nothing is known, so the first round
     * asks the daemon once per application on a network, and a controller that ended between a switch and its hand-over
     * finishes it there.
     */
    private static final Map<Integer, Integer> HOLDERS = new ConcurrentHashMap<>();

    /**
     * What handing an application's cards to the release that serves it now came to.
     *
     * @param networks the networks it is on beside its own connection, by name; empty for an app on none
     * @param troubles per network id, why the serving release has no card there yet
     */
    public record HandOver(@NonNull List<String> networks, @NonNull Map<Integer, Microcopy> troubles) {

        private static final HandOver NOTHING = new HandOver(List.of(), Map.of());
    }

    /** @return the app whose member rows give a workload its cards: a release's application, any other app itself */
    public static int appOf(int workloadId) {
        if (!Models.get(InstanceModel.class).resolvesDatasource()) {
            return workloadId;
        }
        Row workload = Models.get(InstanceModel.class).findById(workloadId);
        return workload == null ? workloadId : ApplicationReleases.linkOwnerOf(workload);
    }

    /**
     * @return whether another release of the application holds its cards: the one that serves, unless it was stopped (by
     *         a person, or before a deploy whose folder takes one writer) and so gives its address to the next one made
     */
    private static boolean heldBeside(int app, int releaseId) {
        Row serving = ApplicationReleases.ownedServing(app);
        return serving != null && !Objects.equals(serving.get(InstanceModel.ID), releaseId)
            && !InstanceModel.STATUS_STOPPED.equals(serving.get(InstanceModel.STATUS));
    }

    /** @return the networks a release starts without while another one of its application holds their cards, by name */
    public static @NonNull List<String> startsWithout(int app, int releaseId) {
        List<Row> members = Models.get(NetworkMemberModel.class).findOfApps(List.of(app));
        if (members.isEmpty() || !heldBeside(app, releaseId)) {
            return List.of();
        }
        return Models.get(NetworkModel.class).find().where(NetworkModel.ID.in(members.stream()
            .map(member -> (Integer) member.get(NetworkMemberModel.NETWORK_ID)).toList())).all().stream()
            .map(network -> (String) network.get(NetworkModel.NAME)).toList();
    }

    /**
     * Takes the cards a release is about to start with off every other release of its application but the one that
     * serves (which runs no more, {@link #heldBeside}), so its address is free: one a hand-over could not reach may
     * hold it still. What cannot be taken is left to the daemon's own refusal of the start.
     */
    private static void clearForStart(int app, @NonNull Row release, @NonNull List<NetworkCard> cards) {
        if (cards.isEmpty()) {
            return;
        }
        Row serving = ApplicationReleases.ownedServing(app);
        try (KeyedLocks.Held held = PLACES.hold(app)) {
            for (Row other : ApplicationReleases.ownedInstances(app)) {
                if (serving != null && Objects.equals(other.get(InstanceModel.ID), serving.get(InstanceModel.ID))) {
                    continue;
                }
                for (NetworkCard card : cards) {
                    takeOff(other, release, card);
                }
            }
        } catch (IOException | RuntimeException unasked) {
            Blast.log("OWN NETWORK: an earlier release of application", app, "may still hold its card -",
                unasked.getMessage());
        }
    }

    /** Takes a card off a release for the one that gets it; one on another server holds none of this machine's. */
    private static void takeOff(@NonNull Row from, @NonNull Row forRelease, @NonNull NetworkCard card)
            throws IOException {
        if (!Objects.equals(from.get(InstanceModel.ID), forRelease.get(InstanceModel.ID))
                && HostModel.canonicalHostId(from.get(InstanceModel.HOST_ID))
                    == HostModel.canonicalHostId(forRelease.get(InstanceModel.HOST_ID))) {
            applier().changeCard(from.get(InstanceModel.ID), card, null, List.of());
        }
    }

    /**
     * Hands an application's cards, with their routes, to the release that serves it now: off every other release of
     * it, then on that one, live; one that holds them already is left as it is. A card that could not be moved is said
     * in the network's read, and every round of the minute (VpnRoutes) tries it again.
     *
     * AIDEV-NOTE: a machine's refusal is answered, never thrown: it is asked after the switch, when traffic goes to the
     * new release, and a network that does not answer is no reason to undo that. The rows are written after the lock is
     * let go: a join holds its write transaction while it waits for this lock.
     */
    public static @NonNull HandOver handOver(int app) {
        List<NetworkCard> given = new ArrayList<>();
        List<String> networks = new ArrayList<>();
        Map<Integer, Microcopy> troubles = new LinkedHashMap<>();
        boolean moved = true;
        try (KeyedLocks.Held held = PLACES.hold(app)) {
            List<Row> members = Models.get(NetworkMemberModel.class).findOfApps(List.of(app));
            Row serving = members.isEmpty() ? null : ApplicationReleases.ownedServing(app);
            if (serving == null) {
                HOLDERS.remove(app);
                VpnRoutes.handedOver(app, Map.of());
                return HandOver.NOTHING;
            }
            int servingId = serving.get(InstanceModel.ID);
            boolean holds = Objects.equals(HOLDERS.get(app), servingId);
            List<NetworkCard> all = cardsHeldBeside(app);
            List<Row> releases = holds ? List.of() : ApplicationReleases.ownedInstances(app);
            for (Row row : members) {
                Row network = Models.get(NetworkModel.class).findById(row.get(NetworkMemberModel.NETWORK_ID));
                OwnNetworkState state = network == null ? null : stateOf(network);
                OwnNetworkState.Member member = state == null ? null : state.memberOf(app);
                if (member == null) {
                    continue;
                }
                if (member.takesWayOut()) {
                    // Added while an application was let take a network's way out, which no release of it ever had.
                    troubles.put(state.networkId(), HohenheimMicrocopy.VIOLATIONS.of("network_member_releases_way_out")
                        .withArg("app", appName(app)));
                    continue;
                }
                networks.add(state.name());
                if (holds) {
                    continue;
                }
                NetworkCard card = state.cardOf(member);
                try {
                    for (Row release : releases) {
                        takeOff(release, serving, card);
                    }
                    applier().changeCard(servingId, null, card, all);
                    given.add(card);
                } catch (IOException | RuntimeException failed) {
                    moved = false;
                    troubles.put(state.networkId(), HohenheimMicrocopy.OWN_NETWORK.of("net_release_not_on")
                        .withArg("network", state.name())
                        .withArg("reason", GuestCardRefused.reasonOf(failed)));
                }
            }
            if (moved) {
                HOLDERS.put(app, servingId);
            } else {
                HOLDERS.remove(app);
            }
        }
        cardsSetUp(app, given, GuestCardOutcome.NONE);
        VpnRoutes.handedOver(app, troubles);
        return new HandOver(List.copyOf(networks), Collections.unmodifiableMap(troubles));
    }

    /** @return an application's cards beside its own connection, the only ones a release is given */
    private static @NonNull List<NetworkCard> cardsHeldBeside(int app) {
        return cardsOf(app).stream().filter(card -> !card.takesWayOut()).toList();
    }

    /** @return whether the application's cards are known to be held by that release, so a round has nothing to move */
    static boolean heldBy(int app, int servingId) {
        return Objects.equals(HOLDERS.get(app), servingId);
    }

    /**
     * Once a join or a leave of an application commits, brings the releases level with it when a switch passed it by: a
     * hand-over reads the rows as committed, so one that ran beside the write neither saw the card that came nor missed
     * the one that went.
     *
     * @param given the release the write changed the card of, null for none
     * @param left  the card the application left with, null for a join
     */
    private static void levelAfterCommit(int app, @Nullable Integer given, @Nullable NetworkCard left) {
        Models.get(NetworkMemberModel.class).getResolvedDatasource().afterCommit(() -> {
            Integer serving = ApplicationReleases.consumerInstanceOf(app);
            if (Objects.equals(serving, given)) {
                return;
            }
            if (left == null) {
                HOLDERS.remove(app);
                handOver(app);
                return;
            }
            try {
                changeCard(app, left, null);
            } catch (IOException | RuntimeException failed) {
                Blast.log("OWN NETWORK: application", app, "left", left.dockerNetwork(), "while a deploy handed its card"
                    + " over, and its serving release still holds it -", failed.getMessage());
            }
        });
    }

    /** Writes a network to its machine for an app that starts on it, a failure said with the network's name. */
    private static void applyForStart(@NonNull OwnNetworkState state, @NonNull Row network) throws IOException {
        try {
            applyTo(state, network);
        } catch (IOException failed) {
            Microcopy reason = DeployFailure.of(failed) == DeployFailure.UNKNOWN
                ? Microcopy.literal(ConsoleRedaction.withoutUrlCredentials(failed.getMessage()))
                : DeployFailure.reasonOf(failed);
            throw new DeployFailure.Named(DeployFailure.NETWORK_UNWRITTEN, "The network " + state.name()
                + " could not be written to its machine: " + failed.getMessage(),
                Map.of("network", state.name(), "reason", reason), failed);
        }
    }

    /** Removes every member row of an app, as its teardown does; its place as a gateway goes with it. */
    public static void deleteForInstance(int instanceId) {
        NetworkMemberModel model = Models.get(NetworkMemberModel.class);
        SWEEPING.set(true);
        try {
            for (Row member : model.findOfApps(List.of(instanceId))) {
                model.delete(member);
            }
        } finally {
            SWEEPING.remove();
        }
    }

    /**
     * Takes an app going to the trash with its record (a database's engine kept there) off every network it is on: its
     * rows go as a teardown's do, and once the trash commits its stopped container's card is taken off, so the address
     * it held is free for the next member and a restore brings nothing back onto the network.
     *
     * AIDEV-NOTE: the card goes after the commit, never inside it, because the trash runs in its record's transaction
     * and a daemon cannot roll back; a card that cannot be taken off is logged, as a deleted app's leftovers are.
     *
     * @return the networks it left, by name
     */
    public static @NonNull List<String> leaveForTrash(int instanceId) {
        List<String> left = new ArrayList<>();
        List<Map.Entry<String, NetworkCard>> cards = new ArrayList<>();
        for (Row member : Models.get(NetworkMemberModel.class).findOfApps(List.of(instanceId))) {
            Row network = Models.get(NetworkModel.class).findById(member.get(NetworkMemberModel.NETWORK_ID));
            if (network == null) {
                continue;
            }
            OwnNetworkState state = stateOf(network);
            OwnNetworkState.Member own = state.memberOf(instanceId);
            left.add(state.name());
            if (own != null) {
                cards.add(Map.entry(state.name(), state.cardOf(own)));
            }
        }
        deleteForInstance(instanceId);
        if (!cards.isEmpty()) {
            Models.get(NetworkMemberModel.class).getResolvedDatasource().afterCommit(() -> {
                for (Map.Entry<String, NetworkCard> card : cards) {
                    try {
                        changeCard(instanceId, card.getValue(), null);
                    } catch (IOException | RuntimeException failed) {
                        Blast.log("OWN NETWORK: the trashed app", instanceId, "kept its card on network", card.getKey(),
                            "-", failed.getMessage());
                    }
                }
            });
        }
        return left;
    }

    /** @return the name of a network an app is on, null when it is on none */
    public static @Nullable String networkOf(int instanceId) {
        for (Row member : Models.get(NetworkMemberModel.class).findOfApps(List.of(instanceId))) {
            Row network = Models.get(NetworkModel.class).findById(member.get(NetworkMemberModel.NETWORK_ID));
            if (network != null) {
                return network.get(NetworkModel.NAME);
            }
        }
        return null;
    }

    /** @return whether an app is the way out of a network it is on, its way out Through an app */
    public static boolean isWayOut(int instanceId) {
        for (Row network : Models.get(NetworkModel.class).find()
                .where(NetworkModel.GATEWAY_INSTANCE_ID.eq(instanceId)).all()) {
            if (NetworkModel.wayOutOf(network).needsGateway() && Models.get(NetworkMemberModel.class)
                    .findPair(network.get(NetworkModel.ID), instanceId) != null) {
                return true;
            }
        }
        return false;
    }

    /** @return the network's computed state from its rows, its way in and the installation's ending */
    public static @NonNull OwnNetworkState stateOf(@NonNull Row network) {
        int id = network.get(NetworkModel.ID);
        return Objects.requireNonNull(statesOf(List.of(network), membersOf(List.of(id)), serversOf(List.of(network)))
            .get(id));
    }

    /**
     * {@link #stateOf} for many networks: their members' apps and their ways in each read once.
     *
     * @param memberRows each network's member rows, oldest first ({@link #membersOf})
     * @param servers    their servers by id ({@link #serversOf})
     * @return network id to its state, in the order of {@code networks}
     */
    private static @NonNull Map<Integer, OwnNetworkState> statesOf(@NonNull List<Row> networks,
                                                                  @NonNull Map<Integer, List<Row>> memberRows,
                                                                  @NonNull Map<Integer, Row> servers) {
        List<Integer> ids = new ArrayList<>();
        for (Row network : networks) {
            ids.add(network.get(NetworkModel.ID));
        }
        Set<Integer> closed = closedAmong(memberRows.values().stream().flatMap(List::stream).toList());
        Map<Integer, Integer> wayIns = VpnWayIns.wayInsOf(ids);
        String ending = ending();
        Map<Integer, OwnNetworkState> states = new LinkedHashMap<>();
        for (Row network : networks) {
            int id = network.get(NetworkModel.ID);
            Row server = servers.get((Integer) network.get(NetworkModel.SERVER_ID));
            states.put(id, OwnNetworkState.of(network, memberRows.getOrDefault(id, List.of()), closed, ending,
                server == null ? null : forwarderFor(OwnNetworkMachine.keyOf(server)), wayIns.get(id)));
        }
        return states;
    }

    /** @return the servers of these networks by id, read in one statement */
    private static @NonNull Map<Integer, Row> serversOf(@NonNull List<Row> networks) {
        Set<Integer> serverIds = new LinkedHashSet<>();
        for (Row network : networks) {
            serverIds.add(network.get(NetworkModel.SERVER_ID));
        }
        serverIds.remove(null);
        Map<Integer, Row> servers = new HashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(serverIds)).all()) {
                servers.put(server.get(HostModel.ID), server);
            }
        }
        return servers;
    }

    /**
     * @return what a read says of a card's name inside its guest or container ({@link NetworkCard#nameInside}), with
     *         a leading space; empty for a card the daemon names
     */
    private static @NonNull String cardWords(@NonNull NetworkCard card, @NonNull String network,
                                             @NonNull AccessContext access) {
        String inside = card.nameInside();
        return inside == null ? "" : " " + access.text(cardNameWords(network, inside));
    }

    /** @return the words naming an app's card on a network inside it, for a network's and an app's read */
    public static @NonNull Microcopy cardNameWords(@NonNull String network, @NonNull String inside) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_card_named").withArg("network", network).withArg("card", inside);
    }

    /** @return each network's member rows, oldest first, read in one statement */
    private static @NonNull Map<Integer, List<Row>> membersOf(@NonNull Collection<Integer> networkIds) {
        Map<Integer, List<Row>> members = new HashMap<>();
        for (Row row : Models.get(NetworkMemberModel.class).findOfNetworks(networkIds)) {
            members.computeIfAbsent(row.get(NetworkMemberModel.NETWORK_ID), id -> new ArrayList<>()).add(row);
        }
        return members;
    }

    /** @return which of these members' apps open no connection of their own, read in one statement */
    private static @NonNull Set<Integer> closedAmong(@NonNull List<Row> members) {
        Set<Integer> closed = new HashSet<>();
        for (Row app : appsOf(members)) {
            if (opensNothing(app)) {
                closed.add(app.get(InstanceModel.ID));
            }
        }
        return closed;
    }

    /** @return the live apps of these member rows, read in one statement */
    private static @NonNull List<Row> appsOf(@NonNull List<Row> members) {
        Set<Integer> ids = new LinkedHashSet<>();
        members.forEach(member -> ids.add(member.get(NetworkMemberModel.INSTANCE_ID)));
        return ids.isEmpty() ? List.of()
            : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(ids)).all();
    }

    /**
     * What a read of a network says of its way out through an app beyond its name: what a Docker app is given as it, a
     * way out of a kind that cannot pass packets on, and one that is not live, through which nothing leaves.
     *
     * @param apps  the network's member apps by id, read with the read's members
     * @param names their names as a network's screens say them ({@link #shownNameOf}), by id
     */
    private static @NonNull List<RecordReadLines.Line> wayOutLines(@NonNull OwnNetworkState state,
                                                                   @NonNull Row network,
                                                                   @NonNull Map<Integer, Row> apps,
                                                                   @NonNull Map<Integer, String> names,
                                                                   @NonNull AccessContext access) {
        OwnNetworkState.Member member = state.gatewayMember();
        Row app = member == null ? null : apps.get(member.instanceId());
        if (app == null) {
            return List.of();
        }
        String label = access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_gateway"));
        String name = names.get(member.instanceId());
        List<RecordReadLines.Line> lines = new ArrayList<>();
        if (GatewayRole.givenTo(app)) {
            lines.add(new RecordReadLines.Line(label, access.text(GatewayRole.words(name))));
        } else if (!GatewayRole.canForward(app)) {
            lines.add(new RecordReadLines.Line(label, access.text(HohenheimMicrocopy.OWN_NETWORK.of(
                "net_gateway_cannot_forward").withArg("app", name))));
        }
        if (!InstanceResize.isLive(app.get(InstanceModel.STATUS))) {
            lines.add(new RecordReadLines.Line(label, access.text(HohenheimMicrocopy.OWN_NETWORK.of(
                "net_gateway_not_running").withArg("app", name))));
        } else {
            Instant since = WayOutWatch.passesNothingSince(network);
            if (since != null) {
                lines.add(new RecordReadLines.Line(label, access.text(WayOutWatch.networkWords(network, name, since))));
            }
        }
        return lines;
    }

    /** @return the installation's ending, {@code internal} by default; see {@link PrivateNames#ending} */
    public static @NonNull String ending() {
        return PrivateNames.ending();
    }

    /** @return a block's addresses as the screens write them, "10.10.10.1 to 10.10.10.254"; null for no block */
    public static @Nullable Microcopy spanOf(@Nullable String subnet) {
        IpRanges.Range block = OwnNetworkState.blockOf(subnet);
        if (block == null) {
            return null;
        }
        int size = 1 << (32 - block.prefixLength());
        return HohenheimMicrocopy.OWN_NETWORK.of("net_block_span")
            .withArg("first", NetworkSubnets.addressAt(block, 1))
            .withArg("last", NetworkSubnets.addressAt(block, size - 2));
    }

    /**
     * @param gatewayName the app everything leaves through, for {@link NetworkWayOut#APP}
     * @return a network's way out as its screens say it: "None", "Through Kumulus", "Through the app Gateway"
     */
    public static @NonNull Microcopy wayOutWords(@NonNull NetworkWayOut way, @NonNull String serverName,
                                                @Nullable String gatewayName) {
        return switch (way) {
            case NONE, SERVER -> way.labelOn(serverName);
            case APP -> HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_through_app")
                .withArg("app", gatewayName == null ? "" : gatewayName);
        };
    }

    /**
     * @param gatewayName the app everything leaves through, for {@link NetworkWayOut#APP}
     * @param resolvers   the name servers its way out through an app asks ({@link OwnNetworkState#resolvers})
     * @return where a network's other names are asked, under its "More names" and in its read: nowhere without a way
     *         out, and through the app never by the server's own route, so not while the app is stopped
     */
    public static @NonNull Microcopy otherNamesWords(@NonNull NetworkWayOut way, @NonNull String networkName,
                                                     @NonNull String serverName, @Nullable String gatewayName,
                                                     @NonNull List<String> resolvers) {
        Microcopy nowhere = HohenheimMicrocopy.OWN_NETWORK.of("net_names_other_none").withArg("network", networkName);
        if (way == NetworkWayOut.APP && gatewayName == null) {
            // Through an app that is not chosen yet: nothing leaves, so no other name is asked anywhere.
            return nowhere;
        }
        return switch (way) {
            case NONE -> nowhere;
            case SERVER -> HohenheimMicrocopy.OWN_NETWORK.of("net_names_other_server").withArg("server", serverName);
            case APP -> HohenheimMicrocopy.OWN_NETWORK.of("net_names_other_app")
                .withArg("app", gatewayName).withArg("server", serverName)
                .withArg("resolvers", String.join(", ", resolvers));
        };
    }

    /** @return the address the next app added to the network takes, null when it is full */
    public static @Nullable String nextAddress(@NonNull Row network) {
        IpRanges.Range block = OwnNetworkState.blockOf(network.get(NetworkModel.SUBNET));
        if (block == null) {
            return null;
        }
        try {
            return addressFor(block, null, Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID)));
        } catch (Violations full) {
            return null;
        }
    }

    /**
     * @return the name an app takes on the network when it is added without one: the name it is known by (a database's
     *         engine by its database), folded, numbered when taken
     */
    public static @NonNull String nextLabel(@NonNull Row network, @NonNull Row app) {
        return memberLabelFor(null, OwnedInstances.knownAs(app).name(),
            Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID)),
            OwnNetworkNames.labelsOf(network.get(NetworkModel.ID)));
    }

    /** @return an app's name as a network's screens say it: a database's engine by its database or database server */
    public static @NonNull String shownNameOf(@NonNull Row app) {
        return shownNamesOf(List.of(app)).get(0);
    }

    /** @return {@link #shownNameOf} of many apps, in the order given, the records they serve read once for them all */
    public static @NonNull List<String> shownNamesOf(@NonNull List<Row> apps) {
        List<OwnedInstances.Known> known = OwnedInstances.knownAsAll(apps);
        List<String> names = new ArrayList<>(apps.size());
        for (int i = 0; i < apps.size(); i++) {
            names.add(shownNameOf(apps.get(i), known.get(i)));
        }
        return names;
    }

    /** @return an app's name as a network's screens say it, from what it is known as ({@link OwnedInstances}) */
    private static @NonNull String shownNameOf(@NonNull Row app, OwnedInstances.@NonNull Known known) {
        return InstanceModel.MODEL_ID.equals(known.model()) ? InstanceModel.nameOf(app) : known.name();
    }

    /**
     * The apps that may be offered as members of a network, wherever one is picked: the authored ones and the engines
     * serving managed databases (a release, a way in or another generated row is its owner's, never offered).
     */
    public static @NonNull Criteria candidates() {
        return Criteria.or(InstanceModel.authored(), InstanceModel.GENERATED_FOR_MODEL.in(
            List.of(DatabaseModel.MODEL_ID.toString(), DatabaseEngineModel.MODEL_ID.toString())));
    }

    /**
     * What a network's screens say beside an app that opens nothing (a database's engine): the databases it serves and
     * whether the VPN reaches it; null for any other app.
     */
    public static @Nullable Microcopy servedWords(OwnNetworkState.@NonNull Member member, @NonNull List<Row> served) {
        if (!member.opensNothing()) {
            return null;
        }
        return HohenheimMicrocopy.OWN_NETWORK.of(member.reachedOverVpn() ? "net_engine_serves_vpn"
                : "net_engine_serves").withArg("count", served.size())
            .withArg("databases", namesOf(served));
    }

    /**
     * Whether an app's kind declares that it opens no connection of its own (a managed database's engine): it joins a
     * network beside its own connection only, so neither the network's way out nor a gateway's place widens that.
     */
    static boolean opensNothing(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        return kind != null && kind.egress() == Egress.NONE;
    }

    /**
     * One place an app has on a network of one's own.
     *
     * @param name its whole name there, {@code shop.lab.internal}
     */
    public record Place(int networkId, @NonNull String network, @NonNull String name, @NonNull String address) {
    }

    /** @return per app, each network it is on with its name and address there, read in two statements for them all */
    public static @NonNull Map<Integer, List<Place>> placesOf(@NonNull Collection<Integer> instanceIds) {
        List<Row> members = Models.get(NetworkMemberModel.class).findOfApps(instanceIds);
        if (members.isEmpty()) {
            return Map.of();
        }
        Set<Integer> networkIds = new LinkedHashSet<>();
        members.forEach(member -> networkIds.add(member.get(NetworkMemberModel.NETWORK_ID)));
        Map<Integer, Row> networks = new LinkedHashMap<>();
        for (Row network : Models.get(NetworkModel.class).find().where(NetworkModel.ID.in(networkIds)).all()) {
            networks.put(network.get(NetworkModel.ID), network);
        }
        String ending = ending();
        Map<Integer, List<Place>> places = new LinkedHashMap<>();
        for (Row member : members) {
            Row network = networks.get((Integer) member.get(NetworkMemberModel.NETWORK_ID));
            if (network == null) {
                continue;
            }
            places.computeIfAbsent(member.get(NetworkMemberModel.INSTANCE_ID), id -> new ArrayList<>())
                .add(new Place(network.get(NetworkModel.ID), network.get(NetworkModel.NAME),
                    member.get(NetworkMemberModel.LABEL) + "." + network.get(NetworkModel.LABEL) + "." + ending,
                    member.get(NetworkMemberModel.ADDRESS)));
        }
        return places;
    }

    /**
     * Where a network's forwarder on that machine sends its names: the inside listener on the loopback for the
     * controller's own machine; for another machine its bind address, when that is one a machine can reach.
     *
     * @return {@code address#port}, or null when the machine cannot reach the inside listener
     */
    static @Nullable String forwarderFor(@NonNull String machineKey) {
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        String bind = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_BIND);
        if (port == null || port <= 0 || bind == null || bind.isBlank()) {
            return null;
        }
        bind = bind.trim();
        byte[] address = IpRanges.parseLiteral(bind);
        boolean anywhere = address != null && IpRanges.matchesAny(IpRanges.UNSPECIFIED, address);
        boolean loopback = address != null && IpRanges.matchesAny(IpRanges.LOOPBACK, address);
        if (OwnNetworkMachine.LOCAL.equals(machineKey)) {
            return (anywhere || loopback ? "127.0.0.1" : bind) + "#" + port;
        }
        return anywhere || loopback || address == null ? null : bind + "#" + port;
    }

    // -- the network's rules ------------------------------------------------------

    private static void beforeNetworkWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        NetworkModel model = Models.get(NetworkModel.class);
        Row stored = StoredRows.of(model, row);
        Integer serverId = row.afterWrite(NetworkModel.SERVER_ID, stored);
        if (stored != null && (row.changes(NetworkModel.SERVER_ID, stored) || row.changes(NetworkModel.SUBNET, stored))) {
            throw Violations.ofField(row.changes(NetworkModel.SERVER_ID, stored) ? NetworkModel.SERVER_ID.getName()
                : NetworkModel.SUBNET.getName(), null, HohenheimMicrocopy.VIOLATIONS.of("network_fixed"));
        }
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null || !HostModel.isIncus(server)) {
            throw Violations.ofField(NetworkModel.SERVER_ID.getName(), serverId,
                HohenheimMicrocopy.VIOLATIONS.of("network_needs_incus"));
        }
        Object id = row.get(NetworkModel.ID);
        String name = row.afterWrite(NetworkModel.NAME, stored);
        String label = labelOf(name);
        if (label == null) {
            throw Violations.ofField(NetworkModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("network_name_invalid"));
        }
        for (Row other : model.find().where(NetworkModel.LABEL.eq(label)).all()) {
            if (!Objects.equals(other.get(NetworkModel.ID), id)) {
                throw Violations.ofField(NetworkModel.NAME.getName(), name,
                    HohenheimMicrocopy.VIOLATIONS.of("network_name_taken").withArg("name", label));
            }
        }
        if (PrivateNames.WAY_IN.equals(label) || VpnDeviceNames.isDevice(label)) {
            throw Violations.ofField(NetworkModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("network_named_like_device").withArg("name", label));
        }
        // The local networks' apps are named under this label (LocalNetworkNames): no network may take it. One that
        // held it before the rule keeps it and stays writable; switching names on beside it is refused instead.
        if (PrivateNames.LOCAL.equals(label) && (stored == null || !label.equals(stored.get(NetworkModel.LABEL)))) {
            throw Violations.ofField(NetworkModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("network_named_local").withArg("name", label));
        }
        row.set(NetworkModel.NAME, name.trim());
        if (stored != null && !label.equals(stored.get(NetworkModel.LABEL))) {
            context.setAttribute(RELABELLED, true);
        }
        row.set(NetworkModel.LABEL, label);
        if (stored == null) {
            row.set(NetworkModel.SUBNET, blockFor(server, row.get(NetworkModel.SUBNET)));
        } else if (stored.get(NetworkModel.GATEWAY_INSTANCE_ID) instanceof Integer was) {
            context.setAttribute(GATEWAY_WAS, was);
        }
        NetworkWayOut wayOut = NetworkWayOut.fromToken(row.afterWrite(NetworkModel.WAY_OUT, stored));
        Integer gateway = row.afterWrite(NetworkModel.GATEWAY_INSTANCE_ID, stored);
        if (!wayOut.needsGateway()) {
            row.set(NetworkModel.GATEWAY_INSTANCE_ID, null);
        } else if (gateway != null) {
            Row member = id == null ? null
                : Models.get(NetworkMemberModel.class).findPair((Integer) id, gateway);
            if (member == null || Boolean.TRUE.equals(member.get(NetworkMemberModel.TAKES_WAY_OUT))) {
                throw Violations.ofField(NetworkModel.GATEWAY_INSTANCE_ID.getName(), gateway,
                    HohenheimMicrocopy.VIOLATIONS.of("network_gateway_not_member"));
            }
            Row gatewayApp = Models.get(InstanceModel.class).findById(gateway);
            if (gatewayApp != null && opensNothing(gatewayApp)) {
                throw Violations.ofField(NetworkModel.GATEWAY_INSTANCE_ID.getName(), gateway,
                    HohenheimMicrocopy.VIOLATIONS.of("network_gateway_opens_nothing")
                        .withArg("app", shownNameOf(gatewayApp)));
            }
        }
        row.set(NetworkModel.RESOLVERS, judgedResolvers(row.afterWrite(NetworkModel.RESOLVERS, stored),
            row.get(NetworkModel.SUBNET) instanceof String block ? block : stored == null ? null
                : stored.get(NetworkModel.SUBNET)));
    }

    /**
     * The resolvers a network's way out through an app asks, judged: IPv4 addresses, as the forwarder asks from the
     * bridge's IPv4 address, and never one that would ask itself (the loopback, an unspecified or a multicast address,
     * or the network's own address).
     *
     * @param block the network's block
     * @return the list as stored, {@code 1.1.1.1, 9.9.9.9}; null for none, which asks the default
     */
    private static @Nullable String judgedResolvers(@Nullable String resolvers, @Nullable String block) {
        List<String> listed = LocalNetworkModel.listOf(resolvers);
        IpRanges.Range range = OwnNetworkState.blockOf(block);
        String own = range == null ? null : NetworkSubnets.addressAt(range, OwnNetworkState.GATEWAY_OFFSET);
        for (String resolver : listed) {
            byte[] parsed = LocalNetworks.resolverAddress(NetworkModel.RESOLVERS.getName(), resolvers, resolver);
            if (parsed.length != 4 || LocalNetworks.asksItself(parsed) || (parsed[0] & 0xF0) == 0xE0
                    || IpRanges.format(parsed).equals(own)) {
                throw Violations.ofField(NetworkModel.RESOLVERS.getName(), resolvers,
                    HohenheimMicrocopy.VIOLATIONS.of("network_resolver_refused").withArg("resolver", resolver));
            }
        }
        return listed.isEmpty() ? null : String.join(", ", listed.stream().map(each -> IpRanges.format(
            Objects.requireNonNull(IpRanges.parseLiteral(each)))).toList());
    }

    /**
     * The block a new network on a server takes: the one given, judged, or the first free one of the installation's
     * range; never one overlapping another network of one's own or anything the server's machine uses (its Docker and
     * Incus networks, its routes, the local network's among them).
     *
     * @return the block as {@code address/prefix}
     * @throws Violations on the addresses field, naming what a given block overlaps
     */
    public static @NonNull String blockFor(@NonNull Row server, @Nullable String given) {
        List<NetworkSubnets.Used> used;
        try {
            used = usedOn(server);
        } catch (IOException | RuntimeException unread) {
            throw Violations.ofField(NetworkModel.SUBNET.getName(), given,
                HohenheimMicrocopy.VIOLATIONS.of("network_machine_unread")
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
                    .withArg("reason", String.valueOf(unread.getMessage())));
        }
        // What a network reaches over the VPN is routed inside its members, so no new block may lie across it.
        for (Row other : Models.get(NetworkModel.class).find().all()) {
            for (String reached : NetworkModel.vpnReachRangesOf(other)) {
                used.add(new NetworkSubnets.Used(Objects.requireNonNull(AccessRuleModel.parseNetwork(reached)),
                    HohenheimMicrocopy.VIOLATIONS.of("block_used_by_reach")
                        .withArg("name", String.valueOf((Object) other.get(NetworkModel.NAME)))));
            }
        }
        if (given != null && !given.isBlank()) {
            IpRanges.Range block = OwnNetworkState.blockOf(given.trim());
            if (block == null || block.prefixLength() > OwnNetworkState.SMALLEST_PREFIX || block.prefixLength() < 16
                    || !IpLiterals.cidr(block).equals(given.trim())) {
                throw Violations.ofField(NetworkModel.SUBNET.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("network_subnet_invalid"));
            }
            for (NetworkSubnets.Used other : used) {
                if (overlaps(block, other.range())) {
                    throw Violations.ofField(NetworkModel.SUBNET.getName(), given,
                        HohenheimMicrocopy.VIOLATIONS.of("network_subnet_taken").withArg("subnet", IpLiterals.cidr(block))
                            .withArg("what", other.what()).withArg("used", IpLiterals.cidr(other.range())));
                }
            }
            return IpLiterals.cidr(block);
        }
        IpRanges.Range range = AccessRuleModel.parseNetwork(
            Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.OWN_RANGE));
        Integer prefix = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.OWN_PREFIX_LENGTH);
        int size = prefix == null ? 24 : Math.min(OwnNetworkState.SMALLEST_PREFIX, Math.max(16, prefix));
        if (range == null || range.network().length != 4 || range.prefixLength() > size) {
            throw Violations.ofField(NetworkModel.SUBNET.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("network_range_unset"));
        }
        NetworkSubnets.Room room = NetworkSubnets.roomIn(range, size, used.stream().map(NetworkSubnets.Used::range)
            .toList());
        if (room.first() == null) {
            throw Violations.ofField(NetworkModel.SUBNET.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("network_range_full").withArg("range", IpLiterals.cidr(range)));
        }
        return IpLiterals.cidr(room.first());
    }

    /** @return the blocks of every network of one's own and what the server's machine uses, each with what uses it */
    private static @NonNull List<NetworkSubnets.Used> usedOn(@NonNull Row server) throws IOException {
        List<NetworkSubnets.Used> used = new ArrayList<>();
        for (Row other : Models.get(NetworkModel.class).find().all()) {
            IpRanges.Range block = OwnNetworkState.blockOf(other.get(NetworkModel.SUBNET));
            if (block != null) {
                used.add(new NetworkSubnets.Used(block, HohenheimMicrocopy.VIOLATIONS.of("block_used_by_network")
                    .withArg("name", String.valueOf((Object) other.get(NetworkModel.NAME)))));
            }
        }
        used.addAll(applier().used(OwnNetworkMachine.of(server)));
        return used;
    }

    /**
     * What a range the VPN leads to would hide from the apps of a network on that server (VpnReaches): a network of
     * one's own, or anything the server's machine is on itself.
     *
     * @param block the network's own block, which a network not stored yet has too
     * @return the first block the range overlaps, null when it overlaps none
     * @throws IOException when what the machine uses could not be read
     */
    public static NetworkSubnets.@Nullable Used usedWithin(@NonNull Row server, @Nullable String block,
                                                           IpRanges.@NonNull Range range) throws IOException {
        IpRanges.Range own = OwnNetworkState.blockOf(block);
        if (own != null && overlaps(own, range)) {
            return new NetworkSubnets.Used(own, HohenheimMicrocopy.OWN_NETWORK.of("net_own_block"));
        }
        for (NetworkSubnets.Used used : usedOn(server)) {
            if (overlaps(used.range(), range)) {
                return used;
            }
        }
        return null;
    }

    private static boolean overlaps(IpRanges.@NonNull Range one, IpRanges.@NonNull Range other) {
        return one.matches(other.network()) || other.matches(one.network());
    }

    private static void afterNetworkSave(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Integer id = row.get(NetworkModel.ID);
        Row network = Models.get(NetworkModel.class).findById(id);
        if (network == null) {
            return;
        }
        if (Boolean.TRUE.equals(context.getAttribute(RELABELLED))) {
            publishNames(network);
            settleNamesAfterCommit(id, null);
        }
        if (!Models.get(NetworkMemberModel.class).findOf(id).isEmpty()) {
            // What is no longer chosen goes before the write, so a range the machine refuses can be taken off.
            VpnReaches.dropUnchosen(network);
            applyRefusing(network);
            followGateway(network, context.getAttribute(GATEWAY_WAS) instanceof Integer was ? was : null);
        }
    }

    /**
     * Rewrites the cards of the app that stopped being the network's way out and of the one that became it, so only
     * the way out passes others' packets, at once and not at their next start; a running Docker app among them is
     * made again once the change commits, so it holds what the way out is given (GatewayRole) only while it is it.
     */
    private static void followGateway(@NonNull Row network, @Nullable Integer was) {
        Integer now = network.get(NetworkModel.GATEWAY_INSTANCE_ID);
        if (Objects.equals(was, now)) {
            return;
        }
        OwnNetworkState state = stateOf(network);
        for (OwnNetworkState.Member member : state.members()) {
            if (!Objects.equals(member.instanceId(), was) && !Objects.equals(member.instanceId(), now)) {
                continue;
            }
            NetworkCard card = state.cardOf(member);
            try {
                changeCard(member.instanceId(), card, card);
            } catch (IOException | RuntimeException failed) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_card_change_failed")
                    .withArg("app", appName(member.instanceId())).withArg("network", state.name())
                    .withArg("reason", GuestCardRefused.reasonOf(failed)));
            }
            Row app = Models.get(InstanceModel.class).findById(member.instanceId());
            if (app != null && GatewayRole.givenTo(app)) {
                InstanceResize.restartAfterCommit(member.instanceId());
            }
        }
    }

    /** @return an app's name, its id when it is gone */
    static @NonNull String appName(int instanceId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        return app == null ? String.valueOf(instanceId) : InstanceModel.nameOf(app);
    }

    /**
     * Takes a removed member's card off its workload at once, so it reaches nothing on the network from the moment it
     * leaves; a card that cannot be taken off refuses the removal, so the rows never say less than the machine holds.
     */
    private static void detach(@NonNull Row network, @Nullable Integer instanceId) {
        OwnNetworkState state = stateOf(network);
        OwnNetworkState.Member member = instanceId == null ? null : state.memberOf(instanceId);
        if (member == null) {
            return;
        }
        NetworkCard card = state.cardOf(member);
        Integer workload = ApplicationReleases.consumerInstanceOf(instanceId);
        try {
            changeCard(instanceId, card, null);
        } catch (IOException | RuntimeException failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_member_detach_failed")
                .withArg("app", appName(instanceId)).withArg("network", state.name())
                .withArg("reason", GuestCardRefused.reasonOf(failed)));
        }
        if (!Objects.equals(workload, instanceId)) {
            levelAfterCommit(instanceId, workload, card);
        }
    }

    /**
     * Gives a joining member's card to its workload at once, so a running app reaches the network and is reached on
     * it without a restart; a card that is (or stops being) the app's connection is its workload made anew, which a
     * live app gets by a restart once the write commits (InstanceResize). A card that cannot be given refuses the
     * join, so the rows never say more than the machine holds. An application nothing serves gets it at its next start.
     */
    private static void follow(@NonNull Row network, int instanceId, boolean joined) {
        OwnNetworkState state = stateOf(network);
        OwnNetworkState.Member member = state.memberOf(instanceId);
        if (member == null) {
            return;
        }
        NetworkCard card = state.cardOf(member);
        Integer workload = ApplicationReleases.consumerInstanceOf(instanceId);
        boolean released = !Objects.equals(workload, instanceId);
        if (card.takesWayOut() || !joined && !released) {
            InstanceResize.restartAfterCommit(instanceId);
            return;
        }
        try {
            remember(member, card, changeCard(instanceId, null, card));
        } catch (IOException | RuntimeException failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_member_attach_failed")
                .withArg("app", appName(instanceId)).withArg("network", state.name())
                .withArg("reason", GuestCardRefused.reasonOf(failed)));
        }
        if (released) {
            VpnRoutes.placed(instanceId, state.networkId());
            levelAfterCommit(instanceId, workload, null);
        }
    }

    /**
     * Sets an older member's card up inside its guest now its operator says Hohenheim manages it (one joined before
     * DBN2b, or one its operator set up by hand): the card is named there and its files written, or nothing changes and
     * the write is refused, a virtual machine Hohenheim cannot reach inside now included.
     */
    private static void manage(@NonNull Row network, int instanceId) {
        OwnNetworkState state = stateOf(network);
        OwnNetworkState.Member member = state.memberOf(instanceId);
        if (member == null) {
            return;
        }
        NetworkCard card = state.cardOf(member);
        try {
            remember(member, card, changeCard(instanceId, card.withManaged(false), card));
        } catch (IOException | RuntimeException failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_member_manage_failed")
                .withArg("app", appName(instanceId)).withArg("network", state.name())
                .withArg("reason", GuestCardRefused.reasonOf(failed)));
        }
    }

    /**
     * Changes one card on an app's workload at once ({@link Applier#changeCard}), handing over every card the app has
     * after it: its member rows' (a joining row is written already, a leaving one still there) with this one changed.
     * An application's workload is its serving release, a leaving card taken off every other release of it too; with
     * none it has nothing to change, and its next start brings the card.
     */
    private static @NonNull GuestCardOutcome changeCard(int instanceId, @Nullable NetworkCard was,
                                                        @Nullable NetworkCard now) throws IOException {
        String bridge = (was != null ? was : Objects.requireNonNull(now)).bridge();
        List<NetworkCard> after = cardsOf(instanceId);
        after.removeIf(card -> card.bridge().equals(bridge));
        if (now != null) {
            after.add(now);
        }
        Integer workload = ApplicationReleases.consumerInstanceOf(instanceId);
        if (workload != null && workload == instanceId) {
            return applier().changeCard(workload, was, now, List.copyOf(after));
        }
        try (KeyedLocks.Held held = PLACES.hold(instanceId)) {
            // Read again under the lock: the switch of a deploy may have passed while this waited for its hand-over.
            workload = ApplicationReleases.consumerInstanceOf(instanceId);
            if (now == null) {
                for (Row release : ApplicationReleases.ownedInstances(instanceId)) {
                    if (!Objects.equals(release.get(InstanceModel.ID), workload)) {
                        applier().changeCard(release.get(InstanceModel.ID), was, null, List.of());
                    }
                }
            }
            return workload == null ? GuestCardOutcome.NONE
                : applier().changeCard(workload, was, now, List.copyOf(after));
        }
    }

    /**
     * {@link Applier#settleCards} of an app's workload; an application nothing serves has none, so its rows stay as
     * they are.
     */
    private static @NonNull GuestCardOutcome settleCards(int app, @NonNull List<NetworkCard> cards) throws IOException {
        Integer workload = ApplicationReleases.consumerInstanceOf(app);
        return workload == null ? GuestCardOutcome.untouched(cards) : applier().settleCards(workload, cards);
    }

    /**
     * {@link Applier#settleRoutes} of an app's workload; an application nothing serves gets its routes with its next
     * start, which is what its rows then say.
     */
    static @NonNull GuestCardOutcome settleRoutes(int app, @NonNull List<NetworkCard> cards) throws IOException {
        Integer workload = ApplicationReleases.consumerInstanceOf(app);
        return workload == null ? GuestCardOutcome.NONE : applier().settleRoutes(workload, cards);
    }

    /** {@link #cardsSetUp} of one member's card. */
    private static void remember(OwnNetworkState.@NonNull Member member, @NonNull NetworkCard card,
                                 @NonNull GuestCardOutcome outcome) {
        cardsSetUp(member.instanceId(), List.of(card), outcome);
    }

    /**
     * Sets the managed cards of a network's apps up inside their guests again once the write commits, as a name on it
     * changed; {@code except} was set up by the write itself. What each set-up did reaches its member rows
     * ({@link #cardsSetUp}); a guest that cannot be set up is logged, and a container's next deploy converges its cards.
     */
    private static void settleNamesAfterCommit(int networkId, @Nullable Integer except) {
        List<Integer> apps = new ArrayList<>();
        for (Row row : Models.get(NetworkMemberModel.class).findOf(networkId)) {
            Integer app = row.get(NetworkMemberModel.INSTANCE_ID);
            if (Boolean.TRUE.equals(row.get(NetworkMemberModel.MANAGES_CARD))
                    && !Boolean.TRUE.equals(row.get(NetworkMemberModel.TAKES_WAY_OUT))
                    && !Objects.equals(app, except)) {
                apps.add(app);
            }
        }
        if (apps.isEmpty()) {
            return;
        }
        Models.get(NetworkMemberModel.class).getResolvedDatasource().afterCommit(() -> {
            for (int app : apps) {
                try {
                    List<NetworkCard> cards = List.copyOf(cardsOf(app));
                    GuestCardOutcome outcome = settleCards(app, cards);
                    cardsSetUp(app, cards.stream().filter(NetworkCard::setUpInside).toList(), outcome);
                } catch (IOException | RuntimeException failed) {
                    Blast.log("OWN NETWORK: the names of network", networkId, "were not written inside app", app,
                        "-", failed.getMessage());
                }
            }
        });
    }

    /**
     * An app's place on the network of one's own that is its connection: the network's name and the card it has there.
     */
    public record Connection(@NonNull String network, @NonNull NetworkCard card) {
    }

    /**
     * @return the network an app takes the way out of, which is its connection, with its card there, read from its
     *         member rows; null when it keeps its own connection, or when there is no datasource to ask
     */
    public static @Nullable Connection connectionOf(int instanceId) {
        if (!Models.get(NetworkMemberModel.class).resolvesDatasource()) {
            return null;
        }
        for (Row row : Models.get(NetworkMemberModel.class).findOfApps(List.of(instanceId))) {
            if (!Boolean.TRUE.equals(row.get(NetworkMemberModel.TAKES_WAY_OUT))) {
                continue;
            }
            Row network = Models.get(NetworkModel.class).findById(row.get(NetworkMemberModel.NETWORK_ID));
            OwnNetworkState state = network == null ? null : stateOf(network);
            OwnNetworkState.Member member = state == null ? null : state.memberOf(instanceId);
            if (member != null && member.takesWayOut()) {
                return new Connection(state.name(), state.cardOf(member));
            }
        }
        return null;
    }

    /**
     * @return the card an app has as its connection on the network a Docker network of this controller is laid over,
     *         read from its member row; null when it is no member there taking that network's way out
     */
    public static @Nullable NetworkCard connectionOn(@Nullable Integer instanceId, @Nullable String dockerNetwork) {
        Connection connection = instanceId == null || dockerNetwork == null ? null : connectionOf(instanceId);
        return connection != null && connection.card().dockerNetwork().equals(dockerNetwork) ? connection.card()
            : null;
    }

    private static void beforeNetworkRemove(@NonNull RemoveFromDatasource context) {
        List<Gone> doomed = new ArrayList<>();
        context.eachDoomedRow(row -> {
            Integer id = row.get(NetworkModel.ID);
            if (id == null) {
                return;
            }
            int apps = Models.get(NetworkMemberModel.class).findOf(id).size();
            if (apps > 0) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_has_apps")
                    .withArg("name", String.valueOf((Object) row.get(NetworkModel.NAME))).withArg("count", apps));
            }
            doomed.add(new Gone(id, row.get(NetworkModel.SERVER_ID)));
        });
        context.setAttribute(DOOMED, List.copyOf(doomed));
    }

    /** One network a removal takes, kept from before its statement to after it. */
    private record Gone(int networkId, @Nullable Integer serverId) {
    }

    private static void afterNetworkRemove(@NonNull RemoveFromDatasource context) {
        if (!(context.getAttribute(DOOMED) instanceof List<?> doomed)) {
            return;
        }
        for (Object each : doomed) {
            if (!(each instanceof Gone gone)) {
                continue;
            }
            removeNames(gone.networkId());
            Row server = gone.serverId() == null ? null : Models.get(HostModel.class).findById(gone.serverId());
            if (server == null) {
                continue;
            }
            try {
                applier().remove(gone.networkId(), OwnNetworkMachine.of(server));
            } catch (IOException | RuntimeException failed) {
                // A removal never waits on its machine: what is left there is named in the log, as a deleted app's is.
                Blast.log("OWN NETWORK: network", gone.networkId(), "left parts on", server.get(HostModel.NAME), "-",
                    failed.getMessage());
            }
        }
    }

    // -- the members' rules -------------------------------------------------------

    private static void beforeMemberWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        NetworkMemberModel model = Models.get(NetworkMemberModel.class);
        Row stored = StoredRows.of(model, row);
        if (stored != null && (row.changes(NetworkMemberModel.NETWORK_ID, stored)
                || row.changes(NetworkMemberModel.INSTANCE_ID, stored))) {
            throw Violations.ofField(NetworkMemberModel.INSTANCE_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_fixed"));
        }
        Integer networkId = row.afterWrite(NetworkMemberModel.NETWORK_ID, stored);
        Integer instanceId = row.afterWrite(NetworkMemberModel.INSTANCE_ID, stored);
        Row network = networkId == null ? null : Models.get(NetworkModel.class).findById(networkId);
        Row app = instanceId == null ? null : Models.get(InstanceModel.class).findById(instanceId);
        if (network == null || app == null) {
            throw Violations.ofField(network == null ? NetworkMemberModel.NETWORK_ID.getName()
                : NetworkMemberModel.INSTANCE_ID.getName(), network == null ? networkId : instanceId,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_missing"));
        }
        Object id = row.get(NetworkMemberModel.ID);
        if (stored == null) {
            if (model.findPair(networkId, instanceId) != null) {
                throw Violations.ofField(NetworkMemberModel.INSTANCE_ID.getName(), instanceId,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_taken")
                        .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME)))
                        .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME))));
            }
            Row server = Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID));
            Row appServer = Models.get(HostModel.class).findById(
                HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
            if (server == null || appServer == null || !OwnNetworkMachine.sameMachine(server, appServer)) {
                throw Violations.ofField(NetworkMemberModel.INSTANCE_ID.getName(), instanceId,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_other_machine")
                        .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME)))
                        .withArg("server", server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME))));
            }
        }
        boolean closed = opensNothing(app);
        if (Boolean.TRUE.equals(row.afterWrite(NetworkMemberModel.REACHED_OVER_VPN, stored)) && !closed) {
            throw Violations.ofField(NetworkMemberModel.REACHED_OVER_VPN.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_vpn_app").withArg("app", shownNameOf(app)));
        }
        if (stored == null && closed) {
            requireServing(row, app, network);
        }
        if (stored != null && row.changes(NetworkMemberModel.REACHED_OVER_VPN, stored)) {
            context.setAttribute(VPN_REACH_CHANGED, true);
        }
        if (stored == null) {
            context.setAttribute(JOINED, true);
            // A join under this build: Hohenheim names its card inside its guest and sets it up there (DBN2b).
            row.set(NetworkMemberModel.MANAGES_CARD, true);
        } else if (row.changes(NetworkMemberModel.TAKES_WAY_OUT, stored)) {
            context.setAttribute(CONNECTION_CHANGED, true);
        }
        if (stored != null && row.changes(NetworkMemberModel.MANAGES_CARD, stored)) {
            if (!Boolean.TRUE.equals(row.afterWrite(NetworkMemberModel.MANAGES_CARD, stored))) {
                throw Violations.ofField(NetworkMemberModel.MANAGES_CARD.getName(), false,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_card_stays_managed"));
            }
            context.setAttribute(MANAGED_NOW, true);
        }
        List<Row> others = new ArrayList<>();
        for (Row other : model.findOf(networkId)) {
            if (!Objects.equals(other.get(NetworkMemberModel.ID), id)) {
                others.add(other);
            }
        }
        IpRanges.Range block = Objects.requireNonNull(OwnNetworkState.blockOf(network.get(NetworkModel.SUBNET)));
        String address = row.afterWrite(NetworkMemberModel.ADDRESS, stored);
        boolean becomesConnection = Boolean.TRUE.equals(row.afterWrite(NetworkMemberModel.TAKES_WAY_OUT, stored))
            && (stored == null || row.changes(NetworkMemberModel.TAKES_WAY_OUT, stored));
        if (becomesConnection && InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
            throw Violations.ofField(NetworkMemberModel.TAKES_WAY_OUT.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_releases_way_out").withArg("app", shownNameOf(app)));
        }
        if (becomesConnection) {
            requireNothingPublished(app);
        }
        boolean addressGiven = stored == null ? address != null && !address.isBlank()
            : row.changes(NetworkMemberModel.ADDRESS, stored);
        if (becomesConnection && !addressGiven) {
            String own = ownAddressOf(app, network, block, others);
            address = own != null ? own : address;
        }
        row.set(NetworkMemberModel.ADDRESS, addressFor(block, address, others));
        row.set(NetworkMemberModel.LABEL, memberLabelFor(row.afterWrite(NetworkMemberModel.LABEL, stored),
            OwnedInstances.knownAs(app).name(), others, OwnNetworkNames.labelsOf(networkId)));
        if (stored == null || row.changes(NetworkMemberModel.LABEL, stored)) {
            context.setAttribute(NAMES_CHANGED, true);
        }
        if (Boolean.TRUE.equals(row.afterWrite(NetworkMemberModel.TAKES_WAY_OUT, stored))) {
            if (opensNothing(app)) {
                throw Violations.ofField(NetworkMemberModel.TAKES_WAY_OUT.getName(), true,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_opens_nothing")
                        .withArg("app", shownNameOf(app)));
            }
            if (Objects.equals(network.get(NetworkModel.GATEWAY_INSTANCE_ID), instanceId)) {
                throw Violations.ofField(NetworkMemberModel.TAKES_WAY_OUT.getName(), true,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_gateway_way_out"));
            }
            for (Row elsewhere : model.findOfApps(List.of(instanceId))) {
                if (!Objects.equals(elsewhere.get(NetworkMemberModel.ID), id)
                        && Boolean.TRUE.equals(elsewhere.get(NetworkMemberModel.TAKES_WAY_OUT))) {
                    Row there = Models.get(NetworkModel.class).findById(elsewhere.get(NetworkMemberModel.NETWORK_ID));
                    throw Violations.ofField(NetworkMemberModel.TAKES_WAY_OUT.getName(), true,
                        HohenheimMicrocopy.VIOLATIONS.of("network_member_one_way_out").withArg("network",
                            there == null ? "" : String.valueOf((Object) there.get(NetworkModel.NAME))));
                }
            }
        }
    }

    /**
     * Refuses the network's way out to an app that publishes a port on its server: that way out becomes its one
     * connection, which has nothing to publish it on, so its next start would refuse it and leave the app stopped.
     */
    private static void requireNothingPublished(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        List<PortPublication> publications = kind == null ? List.of()
            : kind.publishedOutsideItsNetwork(InstanceModel.settingsOf(app));
        if (!publications.isEmpty()) {
            throw Violations.ofField(NetworkMemberModel.TAKES_WAY_OUT.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_publishes_way_out").withArg("app", shownNameOf(app))
                    .withArg("ports", portsText(publications)).withArg("count", publications.size()));
        }
    }

    /** @return the ports as a person knows them: each on its server where it chose one, else the app's own */
    public static @NonNull String portsText(@NonNull List<PortPublication> publications) {
        List<String> ports = new ArrayList<>();
        for (PortPublication published : publications) {
            ports.add((published.declaredHostPort() != null ? published.declaredHostPort() : published.containerPort())
                + (published.lastPort() == null ? "" : "-" + published.lastPort())
                + (PortPublication.UDP.equals(published.protocol()) ? "/udp" : ""));
        }
        return String.join(", ", ports);
    }

    /** The unique index of a network's members' addresses (M023_KeptDatabases). */
    private static final UniqueKey MEMBER_ADDRESS = UniqueKey.of(NetworkMemberModel.class, "network_members_address",
        "network_id", "address");

    /** The unique index of a network's members' names (M023_KeptDatabases). */
    private static final UniqueKey MEMBER_LABEL = UniqueKey.of(NetworkMemberModel.class, "network_members_label",
        "network_id", "label");

    /**
     * The refusal of a join that lost a race: another join committed the same address or name on the network between
     * this one's judging ({@link #addressFor}, {@link #memberLabelFor}) and its insert, which the network's unique
     * index then refused; said in the words a judged one gets.
     *
     * @param member the row whose insert was refused, its address and name as the member hook gave them
     * @return the "taken" refusal, null for a duplicate of another index
     */
    public static @Nullable Violations takenRefusal(@NonNull DuplicateKeyException lost, @NonNull Row member) {
        if (MEMBER_ADDRESS.refused(lost)) {
            String address = member.get(NetworkMemberModel.ADDRESS);
            return Violations.ofField(NetworkMemberModel.ADDRESS.getName(), address,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_address_taken").withArg("address", address));
        }
        if (MEMBER_LABEL.refused(lost)) {
            String label = member.get(NetworkMemberModel.LABEL);
            return Violations.ofField(NetworkMemberModel.LABEL.getName(), label,
                HohenheimMicrocopy.VIOLATIONS.of("network_member_label_taken").withArg("name", label));
        }
        return null;
    }

    /** @return the member's address: the one given, judged, or the lowest free one of the members' part */
    private static @NonNull String addressFor(IpRanges.@NonNull Range block, @Nullable String given,
                                              @NonNull List<Row> others) {
        Set<Integer> taken = new HashSet<>();
        for (Row other : others) {
            taken.add(NetworkSubnets.offsetIn(block, other.get(NetworkMemberModel.ADDRESS)));
        }
        int last = OwnNetworkState.lastMemberOffset(block.prefixLength());
        if (given != null && !given.isBlank()) {
            int offset = NetworkSubnets.offsetIn(block, given.trim());
            if (offset < OwnNetworkState.FIRST_MEMBER_OFFSET || offset > last) {
                throw Violations.ofField(NetworkMemberModel.ADDRESS.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_address_invalid")
                        .withArg("first", NetworkSubnets.addressAt(block, OwnNetworkState.FIRST_MEMBER_OFFSET))
                        .withArg("last", NetworkSubnets.addressAt(block, last)));
            }
            if (taken.contains(offset)) {
                throw Violations.ofField(NetworkMemberModel.ADDRESS.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_address_taken").withArg("address", given.trim()));
            }
            return NetworkSubnets.addressAt(block, offset);
        }
        for (int offset = OwnNetworkState.FIRST_MEMBER_OFFSET; offset <= last; offset++) {
            if (!taken.contains(offset)) {
                return NetworkSubnets.addressAt(block, offset);
            }
        }
        throw Violations.ofField(NetworkMemberModel.ADDRESS.getName(), null,
            HohenheimMicrocopy.VIOLATIONS.of("network_full"));
    }

    /**
     * The address a guest keeps on its own connection: the static IPv4 address its Proxmox configuration sets inside
     * it ({@link ProxmoxContainerConfig#ownAddress}), which stays in its own files after the import.
     *
     * AIDEV-NOTE: measured on Daystrom (Incus 7.3, 2026-12-07): a container whose card is held to 10.99.42.20
     * ({@code security.ipv4_filtering}) and that sets 10.99.42.7 inside reached nothing (ping of its gateway: 100%
     * loss), and 0% once it set 10.99.42.20. So a network that becomes such a guest's connection gives it that
     * address, or refuses in words before anything changes; the guest's own files are never rewritten (DBN2b).
     *
     * @return the address, null for a guest that sets none (DHCP, or no Proxmox configuration)
     * @throws Violations {@code network_member_own_address}, with why the network cannot give it that address
     */
    private static @Nullable String ownAddressOf(@NonNull Row app, @NonNull Row network,
                                                 IpRanges.@NonNull Range block, @NonNull List<Row> others) {
        String config = app.get(InstanceModel.IMPORTED_CONFIG);
        ProxmoxContainerConfig.OwnAddress own = config == null ? null
            : ProxmoxContainerConfig.parse(config).ownAddress();
        if (own == null) {
            return null;
        }
        int slash = own.address().indexOf('/');
        String address = slash < 0 ? own.address() : own.address().substring(0, slash);
        Integer prefix = slash < 0 ? null : RawValues.parsedInt(own.address().substring(slash + 1));
        int offset = NetworkSubnets.offsetIn(block, address);
        int last = OwnNetworkState.lastMemberOffset(block.prefixLength());
        String gateway = NetworkSubnets.addressAt(block, OwnNetworkState.GATEWAY_OFFSET);
        Microcopy reason = null;
        if (offset < 0 || prefix == null || prefix != block.prefixLength()) {
            reason = HohenheimMicrocopy.VIOLATIONS.of("network_own_address_outside")
                .withArg("block", String.valueOf((Object) network.get(NetworkModel.SUBNET)));
        } else if (offset < OwnNetworkState.FIRST_MEMBER_OFFSET || offset > last) {
            reason = HohenheimMicrocopy.VIOLATIONS.of("network_own_address_not_member")
                .withArg("first", NetworkSubnets.addressAt(block, OwnNetworkState.FIRST_MEMBER_OFFSET))
                .withArg("last", NetworkSubnets.addressAt(block, last));
        } else if (others.stream().anyMatch(other -> NetworkSubnets.offsetIn(block,
                other.get(NetworkMemberModel.ADDRESS)) == offset)) {
            reason = HohenheimMicrocopy.VIOLATIONS.of("network_own_address_taken");
        } else if (own.gateway() != null && !own.gateway().equals(gateway)) {
            reason = HohenheimMicrocopy.VIOLATIONS.of("network_own_address_gateway").withArg("gateway", own.gateway())
                .withArg("own", gateway);
        }
        if (reason != null) {
            throw Violations.ofField(NetworkMemberModel.ADDRESS.getName(), own.address(),
                HohenheimMicrocopy.VIOLATIONS.of("network_member_own_address").withArg("app", shownNameOf(app))
                    .withArg("address", own.address()).withArg("network",
                        String.valueOf((Object) network.get(NetworkModel.NAME))).withArg("reason", reason));
        }
        return address;
    }

    /** @return the member's name on the network: the one given, judged, or the app's own, numbered when taken */
    private static @NonNull String memberLabelFor(@Nullable String given, @Nullable String appName,
                                                  @NonNull List<Row> others, @NonNull Set<String> added) {
        Set<String> taken = new HashSet<>();
        for (Row other : others) {
            taken.add(other.get(NetworkMemberModel.LABEL));
        }
        // A name added by hand to the network keeps its label from its apps (OwnNetworkNames).
        taken.addAll(added);
        if (given != null && !given.isBlank()) {
            String label = given.trim();
            if (!LABEL.matcher(label).matches()) {
                throw Violations.ofField(NetworkMemberModel.LABEL.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_label_invalid"));
            }
            if (added.contains(label)) {
                throw Violations.ofField(NetworkMemberModel.LABEL.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_label_added").withArg("name", label));
            }
            if (taken.contains(label)) {
                throw Violations.ofField(NetworkMemberModel.LABEL.getName(), given,
                    HohenheimMicrocopy.VIOLATIONS.of("network_member_label_taken").withArg("name", label));
            }
            return label;
        }
        String base = labelOf(appName);
        if (base == null) {
            base = "app";
        }
        String candidate = base;
        for (int number = 2; taken.contains(candidate); number++) {
            String suffix = "-" + number;
            candidate = base.substring(0, Math.min(base.length(), LABEL_LENGTH - suffix.length())) + suffix;
        }
        return candidate;
    }

    /** @return a name folded to one DNS label of at most 40 characters, or null when nothing of it is left */
    public static @Nullable String labelOf(@Nullable String name) {
        if (name == null) {
            return null;
        }
        String label = SlugText.slugify(name.trim()).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "");
        label = label.replaceAll("^-+", "");
        if (label.length() > LABEL_LENGTH) {
            label = label.substring(0, LABEL_LENGTH);
        }
        label = label.replaceAll("-+$", "");
        return LABEL.matcher(label).matches() ? label : null;
    }

    /**
     * The checks a database's engine joins by, on every surface that adds one (the tool's database, the form's and the
     * dialog's pick): it serves a database that is not being moved, and a database server joins only once its
     * operator confirmed every database on it joins with it, each named.
     */
    private static void requireServing(@NonNull Row row, @NonNull Row engine, @NonNull Row network) {
        List<Row> served = OwnedInstances.databasesServedBy(List.of(engine))
            .getOrDefault((Integer) engine.get(InstanceModel.ID), List.of());
        if (served.isEmpty()) {
            throw Violations.ofField(NetworkMemberModel.INSTANCE_ID.getName(), engine.get(InstanceModel.ID),
                HohenheimMicrocopy.VIOLATIONS.of("network_engine_serves_nothing").withArg("app", shownNameOf(engine)));
        }
        for (Row database : served) {
            if (database.get(DatabaseModel.MOVE_SERVER_ID) != null) {
                throw Violations.ofField(NetworkMemberModel.INSTANCE_ID.getName(), engine.get(InstanceModel.ID),
                    HohenheimMicrocopy.VIOLATIONS.of("network_database_moving")
                        .withArg("database", String.valueOf((Object) database.get(DatabaseModel.NAME))));
            }
        }
        if (DatabaseEngineModel.MODEL_ID.equals(OwnedInstances.knownAs(engine).model())
                && !Boolean.TRUE.equals(row.get(NetworkMemberModel.CONFIRMED_SHARED))) {
            throw Violations.ofField(NetworkMemberModel.CONFIRMED_SHARED.getName(), false,
                HohenheimMicrocopy.VIOLATIONS.of("network_shared_unconfirmed")
                    .withArg("server", shownNameOf(engine))
                    .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME)))
                    .withArg("count", served.size())
                    .withArg("databases", namesOf(served)));
        }
    }

    /** @return databases' names as one list in words: "a, b and c" */
    public static @NonNull Microcopy namesOf(@NonNull List<Row> databases) {
        return Microcopy.list(databases.stream()
            .map(database -> Microcopy.literal(String.valueOf((Object) database.get(DatabaseModel.NAME)))).toList(),
            ListStyle.CONJUNCTION);
    }

    private static void afterMemberSave(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row network = Models.get(NetworkModel.class).findById(row.get(NetworkMemberModel.NETWORK_ID));
        if (network == null) {
            return;
        }
        publishNames(network);
        boolean joined = Boolean.TRUE.equals(context.getAttribute(JOINED));
        // Who reaches a database over the way in is the network's chains: written at once, never at a next start. So
        // is a network an app joins, before its card is given.
        if (joined || Objects.equals(network.get(NetworkModel.GATEWAY_INSTANCE_ID),
                row.get(NetworkMemberModel.INSTANCE_ID))
                || Boolean.TRUE.equals(context.getAttribute(VPN_REACH_CHANGED))) {
            applyRefusing(network);
        }
        int instanceId = row.get(NetworkMemberModel.INSTANCE_ID);
        boolean managedNow = Boolean.TRUE.equals(context.getAttribute(MANAGED_NOW));
        if (joined || Boolean.TRUE.equals(context.getAttribute(CONNECTION_CHANGED))) {
            follow(network, instanceId, joined);
        } else if (managedNow) {
            manage(network, instanceId);
        }
        if (Boolean.TRUE.equals(context.getAttribute(NAMES_CHANGED))) {
            settleNamesAfterCommit(network.get(NetworkModel.ID), joined || managedNow ? instanceId : null);
        }
        // A database that joins a network again is told no more that it left one when it went to the trash.
        Row app = Models.get(InstanceModel.class).findById(row.get(NetworkMemberModel.INSTANCE_ID));
        Integer database = app != null && DatabaseModel.MODEL_ID.toString().equals(
            app.get(InstanceModel.GENERATED_FOR_MODEL)) ? app.get(InstanceModel.GENERATED_FOR_ID) : null;
        if (database != null) {
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(database))
                .where(DatabaseModel.LEFT_NETWORKS.isNotNull()).assign(DatabaseModel.LEFT_NETWORKS, null).updateAll();
        }
    }

    private static void beforeMemberRemove(@NonNull RemoveFromDatasource context) {
        Set<Integer> networks = new LinkedHashSet<>();
        context.eachDoomedRow(row -> {
            Integer networkId = row.get(NetworkMemberModel.NETWORK_ID);
            Row network = networkId == null ? null : Models.get(NetworkModel.class).findById(networkId);
            if (network == null) {
                return;
            }
            if (Objects.equals(network.get(NetworkModel.GATEWAY_INSTANCE_ID), row.get(NetworkMemberModel.INSTANCE_ID))
                    && !SWEEPING.get()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_member_is_gateway")
                    .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME))));
            }
            if (!SWEEPING.get()) {
                detach(network, row.get(NetworkMemberModel.INSTANCE_ID));
            }
            networks.add(networkId);
        });
        context.setAttribute(MEMBERS_DOOMED, List.copyOf(networks));
    }

    private static void afterMemberRemove(@NonNull RemoveFromDatasource context) {
        if (!(context.getAttribute(MEMBERS_DOOMED) instanceof List<?> networks)) {
            return;
        }
        NetworkModel model = Models.get(NetworkModel.class);
        for (Object each : networks) {
            Row network = each instanceof Integer id ? model.findById(id) : null;
            if (network == null) {
                continue;
            }
            Integer gateway = network.get(NetworkModel.GATEWAY_INSTANCE_ID);
            if (gateway != null && Models.get(NetworkMemberModel.class).findPair(network.get(NetworkModel.ID),
                    gateway) == null) {
                // A removed app was the way out: nothing leaves now, and the record says so.
                network.set(NetworkModel.GATEWAY_INSTANCE_ID, null);
                model.save(network);
            }
            publishNames(network);
            settleNamesAfterCommit(network.get(NetworkModel.ID), null);
        }
    }

    // -- the machine ------------------------------------------------------------

    /** Writes a network to its machine, refusing the write that asked for it when the machine refuses. */
    private static void applyRefusing(@NonNull Row network) {
        try {
            applyTo(stateOf(network), network);
        } catch (IOException failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_apply_failed")
                .withArg("name", String.valueOf((Object) network.get(NetworkModel.NAME)))
                .withArg("reason", String.valueOf(failed.getMessage())));
        }
    }

    /**
     * The network stands on its machine, its ranges over the VPN alone could not be routed there: the machine's helper
     * is older than the one that writes them. No reason to refuse a start or a change, nor to stop an app: what is
     * missing is a way, never a rule, and VpnRoutes says it for the apps that lack it.
     */
    static final class RangesUnrouted extends IOException {

        private RangesUnrouted(@NonNull String message) {
            super(message);
        }
    }

    /** Writes a network to its machine; ranges its machine cannot route are left to VpnRoutes to say. */
    private static void applyTo(@NonNull OwnNetworkState state, @NonNull Row network) throws IOException {
        try {
            applyWhole(state, network);
        } catch (RangesUnrouted older) {
            Blast.log("OWN NETWORK:", state.name(), "stands without its ranges over the VPN -", older.getMessage());
        }
    }

    /** @throws RangesUnrouted when everything stands but the ranges it reaches over the VPN */
    static void applyWhole(@NonNull OwnNetworkState state, @NonNull Row network) throws IOException {
        Row server = Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID));
        if (server == null) {
            throw new IOException("network " + state.name() + " has no server");
        }
        applier().apply(state, OwnNetworkMachine.of(server));
    }

    /** The network on its machine: the Incus network, the Docker network over it, the kernel's rules and route. */
    private static final class MachineApplier implements Applier {

        @Override
        public void apply(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) throws IOException {
            Row incusRow = machine.incus();
            if (incusRow == null) {
                throw new IOException("no Incus server on " + machine.key() + " makes the bridge of " + state.name());
            }
            IncusClient incus = IncusClients.forHost(incusRow);
            Map<String, Object> config = new LinkedHashMap<>(state.incusConfig());
            String description = "Hohenheim network " + state.name();
            boolean exists = incus.network(state.bridge()) != null;
            if (!exists) {
                // A bridge made for a way out through an app is made asking no other name, so its forwarder asks
                // nothing before the route below exists; the update after it asks through the gateway app.
                Map<String, Object> made = new LinkedHashMap<>(config);
                if (state.routeGateway() != null) {
                    made.put("raw.dnsmasq", "no-resolv");
                }
                Map<String, Object> definition = new LinkedHashMap<>();
                definition.put("name", state.bridge());
                definition.put("type", "bridge");
                definition.put("description", description);
                definition.put("config", made);
                incus.createNetwork(definition);
            }
            if (exists || state.routeGateway() != null) {
                // The rules first where it leaves through an app: the forwarder the update restarts asks through the
                // gateway app from its first question, never by the server's own route before the route below is
                // written. Taken away only after it, once the forwarder asks there no more.
                if (state.routeGateway() != null) {
                    try {
                        route(machine.shell(), state);
                    } catch (RangesUnrouted older) {
                        // Its way out is written; the last write below says the ranges are not.
                    }
                }
                incus.updateNetwork(state.bridge(), Map.of("description", description, "config", config));
            }
            Row dockerRow = machine.docker();
            if (dockerRow != null) {
                DockerClient docker = new HostService().clientFor((String) dockerRow.get(HostModel.NAME));
                if (docker.findNetworkByName(state.dockerNetwork()) == null) {
                    docker.createNetworkOverBridge(state.dockerNetwork(),
                        OwnerLabels.of(NetworkModel.MODEL_ID, state.networkId()), state.bridge(), state.subnet(),
                        state.gateway(), state.dockerRange());
                }
            }
            machine.policy().applyOwn(state.bridge(), state.forwardRules(), state.inputRules());
            route(machine.shell(), state);
        }

        @Override
        public void remove(int networkId, @NonNull OwnNetworkMachine machine) throws IOException {
            String bridge = OwnNetworkState.bridgeOf(networkId);
            List<String> failures = new ArrayList<>();
            try {
                route(machine.shell(), bridge, OwnNetworkState.ROUTE_TABLE_BASE + networkId, null, "", "", "", List.of());
            } catch (IOException failed) {
                failures.add(failed.getMessage());
            }
            try {
                machine.policy().remove(bridge);
            } catch (IOException failed) {
                failures.add(failed.getMessage());
            }
            Row dockerRow = machine.docker();
            if (dockerRow != null) {
                try {
                    DockerClient docker = new HostService().clientFor((String) dockerRow.get(HostModel.NAME));
                    String name = OwnNetworkState.dockerNetworkOf(networkId);
                    if (docker.findNetworkByName(name) != null) {
                        docker.removeNetwork(name);
                    }
                } catch (IOException failed) {
                    failures.add(failed.getMessage());
                }
            }
            Row incusRow = machine.incus();
            if (incusRow != null) {
                try {
                    IncusClient incus = IncusClients.forHost(incusRow);
                    if (incus.network(bridge) != null) {
                        incus.deleteNetwork(bridge);
                    }
                } catch (IOException failed) {
                    failures.add(failed.getMessage());
                }
            }
            if (!failures.isEmpty()) {
                throw new IOException(String.join("; ", failures));
            }
        }

        /** Writes the network's route table, or takes it away where it keeps none ({@link #route}). */
        private static void route(@NonNull HostShell shell, @NonNull OwnNetworkState state) throws IOException {
            route(shell, state.bridge(), state.routeTable(), state.routeGateway(), state.gateway(), state.subnet(),
                state.wayInAddress(), state.reaches());
        }

        /**
         * Writes the route table of a way out through an app and of the ranges reached over the VPN, or takes it away
         * where there is neither: as root where the machine's shell is root, through the helper's {@code
         * network-route} arm otherwise; a helper too old to have written one has none to take away, and one too old
         * for the ranges is refused only where there are any.
         */
        private static void route(@NonNull HostShell shell, @NonNull String bridge, int table,
                                  @Nullable String gateway, @NonNull String own, @NonNull String block,
                                  @NonNull String wayIn, @NonNull List<String> ranges) throws IOException {
            boolean routed = gateway != null || !ranges.isEmpty();
            List<String> args = new ArrayList<>(List.of(bridge, String.valueOf(table)));
            if (routed) {
                args.addAll(List.of(gateway == null ? "direct" : gateway, own, block));
                if (!ranges.isEmpty()) {
                    args.add(wayIn);
                    args.addAll(ranges);
                }
            } else {
                args.add("none");
            }
            int since = !ranges.isEmpty() ? PrivilegedHelper.NETWORK_ROUTE_REACHES_SINCE
                : routed ? PrivilegedHelper.Verb.NETWORK_ROUTE.since() : PrivilegedHelper.NETWORK_ROUTE_AWAY_SINCE;
            HostShell.Result result = shell.run(shell.elevated()
                ? OwnNetworkState.routeScript(bridge, table, gateway, own, block, wayIn, ranges)
                : PrivilegedHelper.throughHelper(shell, since, PrivilegedHelper.Verb.NETWORK_ROUTE,
                    args.toArray(String[]::new)));
            if (result.ok()) {
                return;
            }
            if (!ranges.isEmpty() && result.text().contains(PrivilegedHelper.TOO_OLD)) {
                // Its way out is written as this helper knows it, so the network is never left without that.
                route(shell, bridge, table, gateway, own, block, wayIn, List.of());
                throw new RangesUnrouted(result.text().trim());
            }
            if (!routed && (result.text().contains(PrivilegedHelper.TOO_OLD)
                    || result.text().contains(PrivilegedHelper.MISSING))) {
                return;
            }
            throw new IOException("the route of " + bridge + " could not be written: " + result.text().trim());
        }

        @Override
        public @NonNull List<NetworkSubnets.Used> used(@NonNull OwnNetworkMachine machine) throws IOException {
            Row dockerRow = machine.docker();
            Row incusRow = machine.incus();
            return NetworkSubnets.usedOn(
                dockerRow == null ? null : new HostService().clientFor((String) dockerRow.get(HostModel.NAME)),
                incusRow == null ? null : IncusClients.forHost(incusRow), machine.shell());
        }

        /**
         * AIDEV-NOTE: run as the machine's shell's own user, never through the helper: binding the bridge's own
         * address and sending to port 53 needs no root, and the route table's rule for that source does the rest.
         */
        @Override
        public WayOutWatch.@NonNull Probe probeWayOut(@NonNull OwnNetworkState state,
                                                     @NonNull OwnNetworkMachine machine) {
            String script = WayOutWatch.probeScript(state);
            if (script == null || state.routeGateway() == null || !machine.kernelReachable()) {
                return WayOutWatch.Probe.UNKNOWN;
            }
            try {
                return WayOutWatch.probeOf(machine.shell().run(script, WayOutWatch.probeSeconds(state)).exitCode());
            } catch (IOException away) {
                return WayOutWatch.Probe.UNKNOWN;
            }
        }

        /**
         * AIDEV-NOTE: an app in the trash (a database's kept engine, {@link #leaveForTrash}) resolves through its
         * stored row, which {@link InstanceService#resolve} refuses: its card is taken off its stopped container all
         * the same, by its kind's runtime and its stored settings' handle.
         */
        @Override
        public @NonNull GuestCardOutcome changeCard(int instanceId, @Nullable NetworkCard was,
                                                    @Nullable NetworkCard now, @NonNull List<NetworkCard> after)
                throws IOException {
            if (Models.get(InstanceModel.class).findById(instanceId) != null) {
                InstanceService.Resolved resolved = new InstanceService().resolve(instanceId);
                return resolved.runtime().changeCard(resolved.spec().handle(), was, now, after);
            }
            Row stored = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
            InstanceKindHandler kind = stored == null ? null : InstanceKinds.handlerOf(stored);
            if (kind == null) {
                return GuestCardOutcome.NONE;
            }
            return kind.runtimeFor(HostModel.canonicalNameOf(stored.get(InstanceModel.HOST_ID))).changeCard(
                kind.storedSpecFor(instanceId, InstanceModel.settingsOf(stored)).handle(), was, now, after);
        }

        @Override
        public @NonNull GuestCardOutcome settleCards(int instanceId, @NonNull List<NetworkCard> cards)
                throws IOException {
            if (Models.get(InstanceModel.class).findById(instanceId) == null) {
                return GuestCardOutcome.untouched(cards);
            }
            InstanceService.Resolved resolved = new InstanceService().resolve(instanceId);
            return resolved.runtime().settleCards(resolved.spec().handle(), cards);
        }

        @Override
        public @NonNull GuestCardOutcome settleRoutes(int instanceId, @NonNull List<NetworkCard> cards)
                throws IOException {
            if (Models.get(InstanceModel.class).findById(instanceId) == null) {
                return GuestCardOutcome.untouched(cards);
            }
            InstanceService.Resolved resolved = new InstanceService().resolve(instanceId);
            return resolved.runtime().settleRoutes(resolved.spec().handle(), cards);
        }
    }

    // -- what an app's Network tab says -------------------------------------------

    /**
     * Each network an app is on: the name and address it has there with its Leave, and the other apps on it, by name,
     * reaching it on every port at that name.
     */
    static @NonNull List<WorkloadLinks.Seen> seenFrom(int appId) {
        Map<OwnNetworkState, Row> states = new LinkedHashMap<>();
        for (Row member : Models.get(NetworkMemberModel.class).findOfApps(List.of(appId))) {
            Row network = Models.get(NetworkModel.class).findById(member.get(NetworkMemberModel.NETWORK_ID));
            if (network != null) {
                states.put(stateOf(network), member);
            }
        }
        List<WorkloadLinks.Seen> seen = new ArrayList<>();
        states.forEach((state, memberRow) -> {
            int id = state.networkId();
            OwnNetworkState.Member own = state.members().stream().filter(each -> each.instanceId() == appId)
                .findFirst().orElse(null);
            if (own == null) {
                return;
            }
            Microcopy name = Microcopy.literal(state.nameOf(own));
            seen.add(new WorkloadLinks.Seen(WorkloadLinks.Direction.CONNECTED_TO, "network:" + id,
                HohenheimMicrocopy.OWN_NETWORK.of("net_connected_as").withArg("network", state.name())
                    .withArg("name", state.nameOf(own)).withArg("address", own.address()),
                NetworkModel.MODEL_ID, id, null, null,
                new WorkloadLinks.Removal(HohenheimSlugs.NETWORK_MEMBERS, memberRow,
                    HohenheimMicrocopy.OWN_NETWORK.of("net_leave"))));
            seen.add(new WorkloadLinks.Seen(WorkloadLinks.Direction.REACHES_IT, "network:" + id,
                HohenheimMicrocopy.OWN_NETWORK.of(state.members().size() > 1 ? "net_reached_on"
                        : "net_reached_on_alone")
                    .withArg("network", state.name()), NetworkModel.MODEL_ID, id,
                HohenheimMicrocopy.OWN_NETWORK.of("net_every_port"), name, null));
        });
        return seen;
    }

    /**
     * @return how an app leaves: the way out of the network it takes, its own through its server, or the local
     *         network's
     */
    public static @NonNull Microcopy wayOutOf(@NonNull Row app) {
        Integer appId = app.get(InstanceModel.ID);
        for (Row member : Models.get(NetworkMemberModel.class).findOfApps(List.of(appId))) {
            if (!Boolean.TRUE.equals(member.get(NetworkMemberModel.TAKES_WAY_OUT))) {
                continue;
            }
            Row network = Models.get(NetworkModel.class).findById(member.get(NetworkMemberModel.NETWORK_ID));
            if (network != null) {
                return HohenheimMicrocopy.OWN_NETWORK.of("net_app_way_out_network")
                    .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME)))
                    .withArg("way", NetworkModel.wayOutOf(network).description());
            }
        }
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        String serverName = server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
        boolean local = GuestNetworkMode.of(InstanceModel.settingsOf(app)) == GuestNetworkMode.LOCAL_NETWORK;
        return HohenheimMicrocopy.OWN_NETWORK.of(local ? "net_app_way_out_local" : "net_app_way_out_own")
            .withArg("server", serverName);
    }


    // -- the sweep --------------------------------------------------------------

    /**
     * One network's sweep: its rules read from its machine's kernel, written again when they diverge, and its apps
     * stopped when they cannot be.
     *
     * @param verifiable whether its machine's kernel could be read at all
     */
    public record Swept(@NonNull String network, boolean verifiable, @NonNull List<String> enforced,
                        @NonNull List<String> repaired, @NonNull List<String> stopped, @NonNull List<String> errors) {
    }

    /**
     * Sweeps every network with apps on it, as the Incus isolation sweep sweeps its guests: a machine restarted
     * forgets the kernel's rules while its Incus network and its guests come back, so a network is never trusted to
     * still carry them.
     *
     * AIDEV-NOTE: a network counts as enforced only when its chains AND its route's rules hold (one of each kind, none
     * of a table with no way out through an app) AND its table sends the ranges it reaches over the VPN to its way in:
     * copies an earlier apply left are taken away at the next sweep, not at the next change. Rules that cannot be read
     * are no answer: the network is said unverifiable and nothing runs.
     *
     * @param stop stops one app that cannot be isolated, by its id
     */
    public static @NonNull List<Swept> sweep(@NonNull IntConsumer stop) {
        List<Swept> swept = new ArrayList<>();
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            List<Row> members = Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID));
            Row server = Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID));
            if (server == null || (members.isEmpty() && VpnWayIns.wayInOf(network.get(NetworkModel.ID)) == null)) {
                continue;
            }
            OwnNetworkState state = stateOf(network);
            String named = state.name() + " (" + state.bridge() + ")";
            OwnNetworkMachine machine = OwnNetworkMachine.of(server);
            boolean enforcedNow;
            try {
                enforcedNow = machine.policy().isEnforcedOwn(state.bridge(), state.forwardRules(), state.inputRules())
                    && state.routeHolds(machine.shell().read("ip rule show", "the rules of " + state.bridge()))
                    && (state.reaches().isEmpty() || state.rangesHold(machine.shell().read("ip route show table "
                        + state.routeTable(), "the routes of " + state.bridge())));
            } catch (IOException unreadable) {
                swept.add(new Swept(named, false, List.of(), List.of(), List.of(),
                    List.of(named + ": " + unreadable.getMessage())));
                continue;
            }
            if (enforcedNow) {
                swept.add(new Swept(named, true, List.of(named), List.of(), List.of(), List.of()));
                continue;
            }
            try {
                applier().apply(state, machine);
                swept.add(new Swept(named, true, List.of(), List.of(named), List.of(), List.of()));
            } catch (RangesUnrouted older) {
                // Its chains and its way out stand as written now: no app is stopped for a way it lacks.
                swept.add(new Swept(named, true, List.of(named), List.of(), List.of(), List.of()));
            } catch (IOException | RuntimeException unrepairable) {
                List<String> errors = new ArrayList<>(List.of(named + ": " + unrepairable.getMessage()));
                if (standsWithoutRanges(state, machine)) {
                    swept.add(new Swept(named, true, List.of(named), List.of(), List.of(), List.copyOf(errors)));
                    continue;
                }
                List<String> stopped = new ArrayList<>();
                for (OwnNetworkState.Member member : state.members()) {
                    try {
                        stop.accept(member.instanceId());
                        stopped.add(member.label() + " (" + member.instanceId() + ")");
                    } catch (RuntimeException stopFailed) {
                        errors.add(member.label() + ": could not stop an unisolated app: " + stopFailed.getMessage());
                    }
                }
                swept.add(new Swept(named, true, List.of(), List.of(), List.copyOf(stopped), List.copyOf(errors)));
            }
        }
        return List.copyOf(swept);
    }

    /**
     * @return whether the machine keeps the network apart as it did before it reached anything over the VPN: a range
     *         that could not be written opens nothing, so its apps run on without it. False when that cannot be read
     */
    private static boolean standsWithoutRanges(@NonNull OwnNetworkState state, @NonNull OwnNetworkMachine machine) {
        if (state.reaches().isEmpty()) {
            return false;
        }
        OwnNetworkState apart = state.withoutRanges();
        try {
            return machine.policy().isEnforcedOwn(apart.bridge(), apart.forwardRules(), apart.inputRules())
                && apart.routeHolds(machine.shell().read("ip rule show", "the rules of " + apart.bridge()));
        } catch (IOException | RuntimeException unread) {
            return false;
        }
    }

    // -- the names --------------------------------------------------------------

    /**
     * Writes the network's names into the inside zone: one address row per app and its way in, and one per name added
     * to it (OwnNetworkNames), nothing else.
     */
    public static void publishNames(@NonNull Row network) {
        OwnNetworkState state = stateOf(network);
        int zoneId = insideZone(state.ending()).get(DnsZoneModel.ID);
        GeneratedDnsRecords.keepAddresses(attributionOf(state.networkId()), zoneId, state.zoneRecords(),
            ownedRows(state.networkId()), "the names of network " + state.name());
        OwnNetworkNames.publish(state, zoneId);
    }

    /** Takes a removed network's names out of the inside zone, its added ones too. */
    private static void removeNames(int networkId) {
        GeneratedDnsRecords.removeAll(ownedRows(networkId));
        OwnNetworkNames.remove(networkId);
    }

    private static @NonNull List<Row> ownedRows(int networkId) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_OWN_NETWORK))
            .where(DnsRecordModel.GENERATED_FOR_MODEL.eq(NetworkModel.MODEL_ID.toString()))
            .where(DnsRecordModel.GENERATED_FOR_ID.eq(networkId))
            .all();
    }

    private static GeneratedDnsRecords.@NonNull Attribution attributionOf(int networkId) {
        return new GeneratedDnsRecords.Attribution(GeneratedDnsRecords.SOURCE_OWN_NETWORK,
            NetworkModel.MODEL_ID.toString(), networkId);
    }

    /**
     * Writes every network's names into the zone of the ending now in force, and its forwarder to its machine where it
     * has apps: what a changed ending renames (PrivateNames).
     */
    static void renameAll() {
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            publishNames(network);
            settleNamesAfterCommit(network.get(NetworkModel.ID), null);
            if (!Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID)).isEmpty()) {
                applyRefusing(network);
            }
        }
    }

    /**
     * @return the inside-only zone of the ending, made at the first name it holds
     * @throws Violations {@code network_ending_public} when a public zone already holds the ending
     */
    public static synchronized @NonNull Row insideZone(@NonNull String ending) {
        DnsZoneModel zones = Models.get(DnsZoneModel.class);
        Row zone = zones.findByOrigin(ending);
        if (zone != null) {
            if (!Boolean.TRUE.equals(zone.get(DnsZoneModel.INSIDE_ONLY))) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("network_ending_public")
                    .withArg("ending", ending));
            }
            return zone;
        }
        zone = zones.createEmptyRow();
        zone.set(DnsZoneModel.ORIGIN, ending);
        zone.set(DnsZoneModel.SOA_PRIMARY_NS, "ns");
        zone.set(DnsZoneModel.SOA_CONTACT, "hostmaster");
        zone.set(DnsZoneModel.DEFAULT_TTL, 60);
        zone.set(DnsZoneModel.NEGATIVE_TTL, 30);
        zone.set(DnsZoneModel.INSIDE_ONLY, true);
        zone.set(DnsZoneModel.ENABLED, true);
        zones.save(zone);
        return Objects.requireNonNull(zones.findByOrigin(ending));
    }

    /** @return a line saying where an app's name answers, for the words a tool or page gives */
    public static @NonNull Microcopy nameLine(@NonNull OwnNetworkState state, OwnNetworkState.@NonNull Member member) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_member_name").withArg("name", state.nameOf(member))
            .withArg("address", member.address());
    }
}
