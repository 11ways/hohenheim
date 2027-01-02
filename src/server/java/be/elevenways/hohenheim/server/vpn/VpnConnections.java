package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * THE one home of the stored VPN connection: its save (tested first), its test, the client over it, and what a call
 * learns about whether the VPN still answers and accepts the token.
 *
 * AIDEV-NOTE: a save stores nothing unless NetBird at that address answered and accepted that token, as the spam
 * service's save does, so a stored row is always a VPN that once answered. The stored token goes only to the address
 * it was saved for: a new address takes its own token. A call's outcome is written only when it changes the state
 * (refused, not answering, answering again), so the shared row's generation does not move with every read.
 *
 * AIDEV-NOTE: what an exchange observed (answered_at, devices, refused_since, unanswered_since) is written as a column
 * update of the row as it is now, never a save of the row loaded before an exchange of up to 20 s, and only while the
 * row still holds the address and token that were asked: a save meanwhile is never undone. Those observed columns
 * get no activity line, as no person changed anything; never add a write a person causes to that path, which keeps
 * its operation and its line (save, and every change in the VPN).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class VpnConnections {

    private VpnConnections() {
    }

    private static @NonNull VpnConnectionModel model() {
        return Models.get(VpnConnectionModel.class);
    }

    /** @return the stored connection, null while none is set */
    public static @Nullable Row stored() {
        return model().findById(VpnConnectionModel.SINGLETON_ID);
    }

    /** @return the host of an address, the way the answers name the VPN */
    public static @NonNull String hostOf(@NonNull String address) {
        String host = URI.create(address).getHost();
        return host == null ? address : host;
    }

    /**
     * Saves the connection after the VPN at {@code address} answered and accepted the token.
     *
     * AIDEV-NOTE: an explicit off with a nameserver group of Hohenheim's stored for this VPN deletes that group, by its
     * stored id only, before anything is stored: a VPN refusing the delete refuses the save, so the switch never
     * says off while Hohenheim's rule stands. Left out (null), the switch keeps its value and nothing is deleted. The
     * delete and the store hold the group's lock, so a poll in between never makes the group again. The switch that
     * opens networks works alike: off, everything Hohenheim made for networks is deleted first (VpnWayIns.closeAll);
     * on, a round opens the ticked networks once the save has landed.
     * A replacement address takes no switches or route choice from that save, including any panel presets.
     *
     * @param token             the token given, null to keep the stored one (for the same address only)
     * @param sendPrivateNames  whether the devices are sent to Hohenheim for the private names, null to keep it
     * @param openNetworks      whether ticked networks are opened to the VPN, null to keep it
     * @return what the save did
     * @throws Violations naming the address or the token, or the VPN's own refusal; nothing is stored then
     */
    public static @NonNull Microcopy save(@Nullable String address, @Nullable Secret token,
                                          @Nullable Boolean sendPrivateNames, @Nullable Boolean openNetworks) {
        return save(address, token, sendPrivateNames, openNetworks, null);
    }

    /**
     * Saves the connection as {@link #save(String, Secret, Boolean, Boolean)} does, with the routing server's choice.
     *
     * @param lan the routing server's choice as given ({@link VpnLanRoute.Choice}), null to keep it whole
     */
    public static @NonNull Microcopy save(@Nullable String address, @Nullable Secret token,
                                          @Nullable Boolean sendPrivateNames, @Nullable Boolean openNetworks,
                                          VpnLanRoute.@Nullable Choice lan) {
        return save(address, token, sendPrivateNames, openNetworks, lan, null);
    }

    /**
     * Saves the connection as {@link #save(String, Secret, Boolean, Boolean, VpnLanRoute.Choice)} does, with the
     * switch sending the sites' names to Hohenheim.
     *
     * AIDEV-NOTE: off with a group of Hohenheim's stored for the sites, that group is deleted by its stored id before
     * anything is stored, as the private names' switch does, and the devices' listener stops answering the sites; on,
     * the next poll writes the group ({@link VpnSiteNames#tellVpn}). Only the master deletes either group, as only it
     * polls them: on a linked server the switch is stored and nothing is asked of the VPN for it.
     *
     * @param sendSiteNames whether the devices are sent to Hohenheim for the sites' names, null to keep it
     */
    public static @NonNull Microcopy save(@Nullable String address, @Nullable Secret token,
                                          @Nullable Boolean sendPrivateNames, @Nullable Boolean openNetworks,
                                          VpnLanRoute.@Nullable Choice lan, @Nullable Boolean sendSiteNames) {
        return save(address, token, sendPrivateNames, openNetworks, lan, sendSiteNames, null);
    }

    /** The reviewed settings and credential generation, never the token or volatile poll results. */
    public static @NonNull String revision(@Nullable Row row) {
        if (row == null) return "unset";
        String settings = Json.stringify(Arrays.asList(row.get(VpnConnectionModel.ADDRESS),
            Objects.toString(row.get(VpnConnectionModel.TOKEN_SET_AT), ""),
            row.get(VpnConnectionModel.SEND_PRIVATE_NAMES), row.get(VpnConnectionModel.OPEN_NETWORKS),
            row.get(VpnConnectionModel.SEND_SITE_NAMES), row.get(VpnConnectionModel.LAN_SERVER),
            row.get(VpnConnectionModel.LAN_RANGES), row.get(VpnConnectionModel.LAN_GROUPS),
            row.get(VpnConnectionModel.LAN_NAME)));
        return DigestAlgorithm.SHA_256.hex(settings.getBytes(StandardCharsets.UTF_8));
    }

    /** A panel save carries the revision drawn beside its switches; a direct command has no presets. */
    public static @NonNull Microcopy save(@Nullable String address, @Nullable Secret token,
                                          @Nullable Boolean sendPrivateNames, @Nullable Boolean openNetworks,
                                          VpnLanRoute.@Nullable Choice lan, @Nullable Boolean sendSiteNames,
                                          @Nullable String reviewed) {
        return prepare(address, token, sendPrivateNames, openNetworks, lan, sendSiteNames, reviewed).get();
    }

    /** Checks the proposed VPN by reads alone; only invoking the returned save may change either side. */
    public static @NonNull Supplier<Microcopy> prepare(@Nullable String address, @Nullable Secret token,
            @Nullable Boolean privateNames, @Nullable Boolean networks, VpnLanRoute.@Nullable Choice choice,
            @Nullable Boolean siteNames, @Nullable String reviewed) {
        if (address == null || address.isBlank()) {
            throw Violations.ofField("address", address, HohenheimMicrocopy.VPN.of("vpn_address_required"));
        }
        String normalized;
        try {
            normalized = NetbirdApi.normalized(address);
        } catch (NetbirdApi.InsecureAddress clear) {
            throw Violations.ofField("address", address, HohenheimMicrocopy.VPN.of("vpn_address_not_https"));
        } catch (IllegalArgumentException wrong) {
            throw Violations.ofField("address", address, HohenheimMicrocopy.VPN.of("vpn_address_invalid"));
        }
        Row row = stored();
        if (reviewed != null && !reviewed.equals(revision(row))) {
            throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_connection_changed"));
        }
        String previous = row == null ? null : row.get(VpnConnectionModel.ADDRESS);
        boolean sameAddress = normalized.equals(previous);
        String stored = sameAddress ? row.get(VpnConnectionModel.ACCESS_TOKEN) : null;
        String key = token != null ? token.reveal().strip() : stored;
        if (key == null || key.isBlank()) {
            throw Violations.ofField("token", null, HohenheimMicrocopy.VPN.of("vpn_token_required"));
        }
        // AIDEV-NOTE: the same address is the same provider, whatever token reaches it: a renewed token (an expired
        // one replaced, with a LAN route standing too) keeps the switches, the groups Hohenheim made and the route.
        // Only another ADDRESS is a replacement, refused while the route holds anything there.
        boolean replacing = row != null && !sameAddress;
        if (replacing) requireReleased(row, normalized);
        boolean newToken = token != null || stored == null;
        // The form's presets belong to the previous VPN. Only a separate save may opt the new one in.
        Boolean sendPrivateNames = replacing ? Boolean.FALSE : privateNames;
        Boolean sendSiteNames = replacing ? Boolean.FALSE : siteNames;
        Boolean openNetworks = replacing ? Boolean.FALSE : networks;
        VpnLanRoute.Choice lan = replacing ? null : choice;
        int devices;
        NetbirdApi api = new NetbirdApi(normalized, key);
        try {
            devices = api.devices();
        } catch (NetbirdApi.Refused refused) {
            if (lan != null && lan.off() && sameAddress && token == null && sendPrivateNames == null
                    && sendSiteNames == null && openNetworks == null) {
                return () -> saveOffUnanswered(row, lan);
            }
            throw violation(refused);
        }
        VpnLanRoute.@Nullable Chosen chosen;
        try {
            chosen = lan == null ? null : VpnLanRoute.judge(lan, row == null ? null
                : row.get(VpnConnectionModel.LAN_SERVER), api);
        } catch (NetbirdApi.Refused refused) {
            throw violation(refused);
        }
        return () -> apply(row, normalized, key, replacing, newToken, api, devices, chosen, sendPrivateNames,
            sendSiteNames, openNetworks);
    }

    private static @NonNull Microcopy apply(@Nullable Row asked, @NonNull String normalized, @NonNull String key,
            boolean replacing, boolean newToken, @NonNull NetbirdApi api, int devices,
            VpnLanRoute.@Nullable Chosen chosen, @Nullable Boolean sendPrivateNames, @Nullable Boolean sendSiteNames,
            @Nullable Boolean openNetworks) {
        synchronized (VpnNameserverGroup.WRITES) {
            Row row = current(asked);
            String previous = row == null ? null : row.get(VpnConnectionModel.ADDRESS);
            if (replacing) requireReleased(row, normalized);
            if (row == null) {
                row = model().createEmptyRow();
                row.set(VpnConnectionModel.ID, VpnConnectionModel.SINGLETON_ID);
            }
            Instant now = Now.instant();
            boolean left = false;
            boolean newConnection = previous == null || replacing;
            if (newConnection) {
                // Another VPN: the nameserver groups and the networks' objects Hohenheim made live in the one it leaves
                // (the route's cannot: such a change is refused while it holds any).
                for (VpnNameserverGroup.Kept kept : VpnNameserverGroup.KEPT) {
                    left |= row.get(kept.column()) != null;
                    row.set(kept.column(), null);
                }
                left |= VpnWayIns.forgetAll();
                row.set(VpnConnectionModel.LAN_GROUPS, null);
                row.set(VpnConnectionModel.LAN_RANGES, null);
            }
            // Where a master does it, only the master writes the VPN's groups, as only it polls them: such a linked
            // server never deletes one.
            boolean writesGroups = !MasterReach.masterDoes();
            String made = row.get(VpnConnectionModel.NAMESERVER_GROUP);
            boolean removed = false;
            if (Boolean.FALSE.equals(sendPrivateNames) && made != null && writesGroups) {
                try {
                    removed = VpnNameserverGroup.remove(api, made);
                } catch (NetbirdApi.Refused refused) {
                    throw violation(refused);
                }
                row.set(VpnConnectionModel.NAMESERVER_GROUP, null);
            }
            String sitesMade = row.get(VpnConnectionModel.SITE_NAMESERVER_GROUP);
            boolean sitesRemoved = false;
            if (Boolean.FALSE.equals(sendSiteNames) && sitesMade != null && writesGroups) {
                try {
                    sitesRemoved = VpnNameserverGroup.remove(api, sitesMade);
                } catch (NetbirdApi.Refused refused) {
                    throw violation(refused);
                }
                row.set(VpnConnectionModel.SITE_NAMESERVER_GROUP, null);
            }
            int closed = 0;
            if (!newConnection && Boolean.FALSE.equals(openNetworks) && opensNetworks(row)) {
                try {
                    closed = VpnWayIns.closeAll(api);
                } catch (NetbirdApi.Refused refused) {
                    throw violation(refused);
                }
            }
            if (openNetworks != null) {
                row.set(VpnConnectionModel.OPEN_NETWORKS, openNetworks);
            }
            if (sendPrivateNames != null) {
                row.set(VpnConnectionModel.SEND_PRIVATE_NAMES, sendPrivateNames);
            }
            if (sendSiteNames != null) {
                row.set(VpnConnectionModel.SEND_SITE_NAMES, sendSiteNames);
            }
            row.set(VpnConnectionModel.ADDRESS, normalized);
            boolean routeChanged = chosen != null && chosen.applyTo(row);
            // An operator's name for the network reaches the VPN at once where the network stands: the round only
            // ever adopts the VPN's name, so one left for it would be taken back.
            Integer routing = row.get(VpnConnectionModel.LAN_SERVER);
            Row router = routing == null ? null : Models.get(HostModel.class).findById(routing);
            if (chosen != null && chosen.namesNetwork() && writesGroups && router != null) {
                try {
                    VpnLanRoute.rename(api, row, router);
                } catch (NetbirdApi.Refused refused) {
                    throw violation(refused);
                }
            }
            if (newToken) {
                row.set(VpnConnectionModel.ACCESS_TOKEN, key);
                row.set(VpnConnectionModel.TOKEN_SET_AT, now);
            }
            row.set(VpnConnectionModel.ANSWERED_AT, now);
            row.set(VpnConnectionModel.DEVICES, devices);
            row.set(VpnConnectionModel.REFUSED_SINCE, null);
            row.set(VpnConnectionModel.UNANSWERED_SINCE, null);
            model().save(row);
            if (replacing) {
                VpnDeviceNames.forget();
            }
            if (!Boolean.TRUE.equals(row.get(VpnConnectionModel.SEND_SITE_NAMES))) {
                VpnSiteNames.forget();
            }
            if (Boolean.TRUE.equals(row.get(VpnConnectionModel.OPEN_NETWORKS)) || routeChanged) {
                VpnWayIns.requestAfterCommit();
            }
            if (replacing) {
                return left ? HohenheimMicrocopy.VPN.of("vpn_replaced_left")
                    .withArg("address", normalized).withArg("previous", Objects.requireNonNull(previous))
                    : HohenheimMicrocopy.VPN.of("vpn_replaced").withArg("address", normalized);
            }
            String said = closed > 0 ? "vpn_saved_networks_closed" : removed ? "vpn_saved_rule_removed"
                : sitesRemoved ? "vpn_saved_sites_rule_removed" : "vpn_saved";
            return HohenheimMicrocopy.VPN.of(said).withArg("host", hostOf(normalized)).withArg("devices", devices)
                .withArg("closed", closed);
        }
    }

    /**
     * Switches the route off while the VPN does not accept the token: the choice alone is stored, the server's own
     * side is taken down at the next round (it needs no token), and what was made in the VPN is deleted once the
     * stored token is accepted again; the page says so.
     */
    private static @NonNull Microcopy saveOffUnanswered(@NonNull Row asked, VpnLanRoute.@NonNull Choice lan) {
        synchronized (VpnNameserverGroup.WRITES) {
            Row row = Objects.requireNonNull(current(asked));
            if (VpnLanRoute.judge(lan, row.get(VpnConnectionModel.LAN_SERVER), null).applyTo(row)) {
                model().save(row);
                VpnWayIns.requestAfterCommit();
            }
            return HohenheimMicrocopy.VPN.of("vpn_lan_off_saved_unanswered");
        }
    }

    /** Refuses another address while the route stands there, so no object or enrolled client is left behind. */
    private static void requireReleased(@NonNull Row row, @NonNull String address) {
        if (routes(row)) {
            throw Violations.ofField("address", address, HohenheimMicrocopy.VPN.of("vpn_lan_address_locked"));
        }
    }

    /** Rejects a save tested against a connection that changed during the exchange. */
    private static @Nullable Row current(@Nullable Row asked) {
        Row now = stored();
        if (!sameConnection(asked, now) || !revision(asked).equals(revision(now))) {
            throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_connection_changed"));
        }
        return now;
    }

    static boolean sameConnection(@Nullable Row asked, @Nullable Row now) {
        return asked == null || now == null ? asked == now
            : Objects.equals(now.get(VpnConnectionModel.ADDRESS), asked.get(VpnConnectionModel.ADDRESS))
                && Objects.equals(now.get(VpnConnectionModel.ACCESS_TOKEN), asked.get(VpnConnectionModel.ACCESS_TOKEN))
                && Objects.equals(now.get(VpnConnectionModel.TOKEN_SET_AT), asked.get(VpnConnectionModel.TOKEN_SET_AT));
    }

    /** @return whether the route stands on a connection row, or anything of it is still made or owed */
    private static boolean routes(@NonNull Row row) {
        if (row.get(VpnConnectionModel.LAN_SERVER) != null || row.get(VpnConnectionModel.LAN_HOST) != null
                || row.get(VpnConnectionModel.LAN_LEFT) != null) {
            return true;
        }
        for (StringField made : VpnConnectionModel.lanMade()) {
            if (row.get(made) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Asks the stored VPN how many devices it knows, and keeps what it answered.
     *
     * @throws Violations while none is set, or saying why it did not answer
     */
    public static @NonNull Microcopy test() {
        Row asked = requireStored(stored());
        int devices = call(asked, NetbirdApi::devices);
        observed(asked, columns -> columns.assign(VpnConnectionModel.ANSWERED_AT, Now.instant())
            .assign(VpnConnectionModel.DEVICES, devices));
        return HohenheimMicrocopy.VPN.of("vpn_answered")
            .withArg("host", hostOf(asked.get(VpnConnectionModel.ADDRESS))).withArg("devices", devices);
    }

    /** @return the id NetBird gave the nameserver group Hohenheim made for the ending, null while it made none */
    public static @Nullable String nameserverGroup() {
        return storedGroup(VpnConnectionModel.NAMESERVER_GROUP);
    }

    /** @return the id NetBird gave the nameserver group Hohenheim made for the sites, null while it made none */
    public static @Nullable String siteNameserverGroup() {
        return storedGroup(VpnConnectionModel.SITE_NAMESERVER_GROUP);
    }

    /** @return the id a column of the stored connection holds of a nameserver group Hohenheim made, null for none */
    private static @Nullable String storedGroup(@NonNull StringField column) {
        Row row = stored();
        return row == null ? null : row.get(column);
    }

    /** @return whether the stored connection sends the devices to Hohenheim for the private names; false while none */
    public static boolean sendsPrivateNames() {
        Row row = stored();
        return row != null && Boolean.TRUE.equals(row.get(VpnConnectionModel.SEND_PRIVATE_NAMES));
    }

    /** @return whether the stored connection sends the devices to Hohenheim for the sites' names; false while none */
    public static boolean sendsSiteNames() {
        Row row = stored();
        return row != null && Boolean.TRUE.equals(row.get(VpnConnectionModel.SEND_SITE_NAMES));
    }

    /** @return whether a connection row opens ticked networks to the VPN */
    private static boolean opensNetworks(@NonNull Row row) {
        return Boolean.TRUE.equals(row.get(VpnConnectionModel.OPEN_NETWORKS));
    }

    /**
     * Remembers a nameserver group Hohenheim made in that column (null: it is gone), while the connection asked is
     * still stored.
     */
    static void ownGroup(@NonNull StringField column, @Nullable String id) {
        Row asked = stored();
        if (asked != null && !Objects.equals(asked.get(column), id)) {
            observed(asked, columns -> columns.assign(column, id));
        }
    }

    /** Writes one column of what the routing server's round made or met, while the connection asked is still stored. */
    static <T> void keepColumn(@NonNull Row asked, @NonNull Field<T, ?> field, @Nullable T value) {
        if (Objects.equals(asked.get(field), value)) {
            return;
        }
        observed(asked, columns -> columns.assign(field, value));
        asked.set(field, value);
    }

    /**
     * Writes one column of what was done on a server for the route, whatever token or address is stored meanwhile:
     * a server touched or left must never be forgotten.
     */
    static <T> void keepAlways(@NonNull Row asked, @NonNull Field<T, ?> field, @Nullable T value) {
        if (Objects.equals(asked.get(field), value)) {
            return;
        }
        model().find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID)).assign(field, value)
            .updateAll();
        asked.set(field, value);
    }

    /**
     * Runs one exchange with the stored VPN, writing what it learned when that changes the state.
     *
     * @throws Violations while none is set, or saying why the VPN did not answer what was asked
     */
    public static <R> R call(@NonNull Function<NetbirdApi, R> exchange) {
        return call(stored(), exchange);
    }

    /** Use the exact credential snapshot whose observations the caller will publish. */
    static <R> R call(@Nullable Row snapshot, @NonNull Function<NetbirdApi, R> exchange) {
        Row asked = requireStored(snapshot);
        NetbirdApi api = new NetbirdApi(asked.get(VpnConnectionModel.ADDRESS),
            asked.get(VpnConnectionModel.ACCESS_TOKEN));
        try {
            R answered = exchange.apply(api);
            if (asked.get(VpnConnectionModel.REFUSED_SINCE) != null
                    || asked.get(VpnConnectionModel.UNANSWERED_SINCE) != null) {
                observed(asked, columns -> columns.assign(VpnConnectionModel.REFUSED_SINCE, null)
                    .assign(VpnConnectionModel.UNANSWERED_SINCE, null));
            }
            return answered;
        } catch (NetbirdApi.Refused refused) {
            learned(asked, refused.failure());
            throw violation(refused);
        }
    }

    private static @NonNull Violations violation(NetbirdApi.@NonNull Refused refused) {
        Violations failure = Violations.ofForm(refused.words());
        failure.initCause(refused);
        return failure;
    }

    /** Writes a refused token or a VPN that stopped answering, once, from when it began. */
    private static void learned(@NonNull Row asked, NetbirdApi.@NonNull Failure failure) {
        Instant now = Now.instant();
        if (failure == NetbirdApi.Failure.TOKEN_REFUSED) {
            observed(asked, columns -> columns.where(VpnConnectionModel.REFUSED_SINCE.isNull())
                .assign(VpnConnectionModel.REFUSED_SINCE, now).assign(VpnConnectionModel.UNANSWERED_SINCE, null));
        } else if (failure == NetbirdApi.Failure.NO_ANSWER) {
            observed(asked, columns -> columns.where(VpnConnectionModel.UNANSWERED_SINCE.isNull())
                .assign(VpnConnectionModel.UNANSWERED_SINCE, now));
        }
    }

    /** Updates these observed columns of the row as it is now, while it still holds the connection that was asked. */
    private static void observed(@NonNull Row asked, @NonNull UnaryOperator<QueryBuilder<Row>> columns) {
        synchronized (VpnNameserverGroup.WRITES) {
            if (sameConnection(asked, stored())) {
                columns.apply(model().find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID)))
                    .updateAll();
            }
        }
    }

    private static @NonNull Row requireStored(@Nullable Row row) {
        if (row == null || row.get(VpnConnectionModel.ADDRESS) == null
                || row.get(VpnConnectionModel.ACCESS_TOKEN) == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_not_set"));
        }
        return row;
    }
}
