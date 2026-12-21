package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.proxy.RouteClaims;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * A name moves whole. A visitor reaches one server by a name's DNS, so every address here that serves a name of what
 * moves goes along with it: the addresses of their own serving a name of one that moves (one at another path), in its
 * one carry, archive, landing and retire; what cannot go along refuses the move in its first step.
 *
 * AIDEV-NOTE: judged by the live addresses alone (RouteClaims.isLive): a disabled draft of a name and what the trash
 * holds serve nothing, so they are neither taken along nor in the way. One that moves itself counts whatever its state:
 * its names' DNS goes with it, so a live address serving one of them would be left without visitors. A name is its
 * hostname as stored, a wildcard another name than those it covers: each has a DNS record of its own.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedSharers {

    private MovedSharers() {
    }

    /**
     * @param start   keys of the sites that move
     * @param sites   every site of the server they are on
     * @param domains every address of that server
     * @return those keys, then each live site that serves a name one of them serves, however many names lead to it
     */
    static @NonNull Set<Integer> with(@NonNull Set<Integer> start, @NonNull Iterable<? extends Row> sites,
                                      @NonNull Iterable<? extends Row> domains) {
        Set<Integer> live = new HashSet<>(start);
        for (Row site : sites) {
            if (RouteClaims.isLive(site)) {
                live.add(site.get(SiteModel.ID));
            }
        }
        Set<Integer> moving = new LinkedHashSet<>(start);
        Set<String> names = new HashSet<>();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Row domain : domains) {
                Integer siteId = domain.get(SiteDomainModel.SITE_ID);
                String name = nameOf(domain);
                if (name == null || !live.contains(siteId)) {
                    continue;
                }
                grew |= moving.contains(siteId) ? names.add(name) : names.contains(name) && moving.add(siteId);
            }
        }
        return moving;
    }

    private static @Nullable String nameOf(@NonNull Row domain) {
        String hostname = domain.get(SiteDomainModel.HOSTNAME);
        return hostname == null ? null : hostname.toLowerCase(Locale.ROOT);
    }

    /** @return the live sites here, less {@code start}, that serve a name of those, however many names lead to them */
    private static @NonNull List<Row> sharing(@NonNull Set<Integer> start) {
        List<Row> sites = Models.get(SiteModel.class).find().noCache().all();
        Set<Integer> moving = with(start, sites, Models.get(SiteDomainModel.class).find().noCache().all());
        return sites.stream().filter(site -> moving.contains((Integer) site.get(SiteModel.ID))
            && !start.contains((Integer) site.get(SiteModel.ID))).toList();
    }

    /** @return the sites here that go along with the address of its own {@code site}, as they stand now */
    static @NonNull List<Row> along(@NonNull Row site) {
        return sharing(Set.of(site.get(SiteModel.ID)));
    }

    /** @return the address the move was asked for, then those that go along with it: a carry's order */
    static @NonNull List<Row> group(@NonNull Row site, @NonNull List<Row> along) {
        List<Row> group = new ArrayList<>(List.of(site));
        group.addAll(along);
        return group;
    }

    /** @return the code of an address of its own here */
    static @NonNull String codeOf(@NonNull Row site) {
        return Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID,
            String.valueOf((Object) site.get(SiteModel.ID))), "an address's code");
    }

    /**
     * The addresses that go along with one of its own, each judged as if its own move was asked: nothing is held
     * before this.
     *
     * @return the addresses that go along
     * @throws Violations naming the first that cannot move, the name it shares, why and what to do
     */
    static @NonNull List<Row> refuseBeforeStart(@NonNull Row site) {
        List<Row> along = along(site);
        String name = String.valueOf((Object) site.get(SiteModel.NAME));
        for (Row sharer : along) {
            Integer appId = sharer.get(SiteModel.INSTANCE_ID);
            if (appId != null) {
                // Its app would be refused as this one is, so its own refusal's "move the app" is no way out.
                throw Violations.ofForm(shares("move_address_sharer_serves_app", name, sharer, group(site, along))
                    .withArg("app", String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceModel.class)
                        .findById(appId), "the app a live site serves").get(InstanceModel.NAME))));
            }
            Microcopy why = new MoveSubject.Address(sharer.get(SiteModel.ID)).inMove(sharer);
            if (why == null) {
                why = MovedAddress.unmovable(sharer);
            }
            if (why != null) {
                throw Violations.ofForm(shares("move_address_sharer_refused", name, sharer, group(site, along))
                    .withArg("reason", why));
            }
        }
        return along;
    }

    /**
     * Refuses the move of an app one of whose names, or of the containers that go along with it, is served here by an
     * address that does not go along: nothing stops before this.
     *
     * @throws Violations naming the address, the name and what to do
     */
    static void refuseBeforeStop(@NonNull Row app, @NonNull List<MovedFollowers.Outgoing> followers) {
        Set<Object> moving = new HashSet<>();
        moving.add(app.get(InstanceModel.ID));
        followers.forEach(follower -> moving.add(follower.id));
        List<Row> group = new ArrayList<>(Models.get(SiteModel.class).find().noCache().all().stream()
            .filter(site -> moving.contains(site.get(SiteModel.INSTANCE_ID))).toList());
        Set<Integer> start = new LinkedHashSet<>();
        group.forEach(site -> start.add(site.get(SiteModel.ID)));
        List<Row> sharing = sharing(start);
        if (!sharing.isEmpty()) {
            group.addAll(sharing);
            throw Violations.ofForm(shares("move_server_name_shared", String.valueOf((Object) app.get(
                InstanceModel.NAME)), sharing.getFirst(), group));
        }
    }

    /** @return the words {@code key} says of {@code sharer} and the name it shares with another site of the group */
    private static @NonNull Microcopy shares(@NonNull String key, @NonNull String moved, @NonNull Row sharer,
                                             @NonNull List<Row> group) {
        Integer sharerId = sharer.get(SiteModel.ID);
        Set<String> own = new LinkedHashSet<>();
        Set<String> others = new HashSet<>();
        for (Row domain : Models.get(SiteDomainModel.class).find().noCache().where(SiteDomainModel.SITE_ID.in(
                group.stream().map(site -> (Integer) site.get(SiteModel.ID)).toList())).all()) {
            (sharerId.equals(domain.get(SiteDomainModel.SITE_ID)) ? own : others).add(nameOf(domain));
        }
        own.retainAll(others);
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of(key).withArg("name", moved)
            .withArg("sharer", String.valueOf((Object) sharer.get(SiteModel.NAME)))
            .withArg("address", own.isEmpty() ? "" : own.iterator().next());
    }

    /** @return what step 1 says of the addresses that go along, null for none */
    static @Nullable Microcopy goingAlong(@NonNull List<Row> along) {
        return along.isEmpty() ? null : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_sharers_along")
            .withArg("addresses", String.join(", ", along.stream().map(site -> codeOf(site) + " "
                + site.get(SiteModel.NAME)).toList()));
    }

    /** @return the addresses here that the move of the address {@code siteId} takes along, stored as leaving with it */
    static @NonNull List<Row> leaving(int siteId) {
        String with = String.valueOf(siteId);
        return Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.INSTANCE_ID.isNull()).all()
            .stream().filter(site -> with.equals(SiteMoveFacts.of(site, SiteMoveFacts.MOVE_WITH))
                && SiteMoveFacts.of(site, SiteMoveFacts.MOVE_TO) != null).toList();
    }

    /** @return whether the address {@code id} leaves with another one here still stored as leaving, which settles it */
    static boolean followsLeaving(int id) {
        Row site = new MoveSubject.Address(id).row();
        String with = site == null ? null : SiteMoveFacts.of(site, SiteMoveFacts.MOVE_WITH);
        return with != null && new MoveSubject.Address(Integer.parseInt(with)).leaving() != null;
    }
}
