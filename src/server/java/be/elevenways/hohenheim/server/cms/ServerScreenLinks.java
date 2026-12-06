package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.security.StoredPrincipalResolver;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.ExternalUrls;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * THE home of a server's screen link: made only where its address goes to the server's helper at once
 * ({@link ServerScreens#apply}), as the account that chose the page, every earlier link of that screen ended first;
 * ended when a choice shows no page, and when the server goes.
 *
 * AIDEV-NOTE: the link's level is not reshown, so its address exists only in the answer of its make: made at save, a
 * choice applied later (kept while an app holds the card, or while programs are missing) would hand the helper no
 * address and it would open the one it kept, an ended link. A share link is always an account's act, so the account
 * that chose is kept with the choice ({@link ServerScreens#chosenBy}) and the minute's task makes the link as it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerScreenLinks {

    private ServerScreenLinks() {
    }

    /**
     * A link made for the server's screen, or why none could be.
     *
     * @param address the address its helper opens, null when none was made
     * @param maker   the account that made it, null when none was made
     * @param unmade  why none was made, null when it was
     */
    public record Made(@Nullable String address, @Nullable AccessContext maker,
                       ServerScreens.@Nullable Unmade unmade) {
    }

    /** @return whether a live link was made for the server's screen */
    public static boolean live(@NonNull Row server) {
        String scope = TrafficTvLinkLevel.screenScope(server.get(HostModel.ID));
        return ShareLinks.listAt(TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId()).stream()
            .anyMatch(link -> scope.equals(link.scope()) && link.isLive(Now.instant()));
    }

    /** Ends every link made for the server's screen: an open page stops at once. */
    public static void end(@NonNull Row server, @NonNull AccessContext actor) {
        String scope = TrafficTvLinkLevel.screenScope(server.get(HostModel.ID));
        // Asked first: ending needs the record's administration, which a server without a link must not ask for.
        if (ShareLinks.listAt(TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId()).stream()
                .noneMatch(link -> scope.equals(link.scope()))) {
            return;
        }
        ShareLinks.revokeAt(actor, TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId(),
            link -> scope.equals(link.scope()));
    }

    /**
     * Makes a fresh link for the server's screen as the account that chose what it shows, every earlier one ended
     * first, under the address Hohenheim is set to be reached at (or the one the request reached it at).
     *
     * @return its address, or why none could be made: no address Hohenheim is reached at, or no account that may
     */
    public static @NonNull Made make(@NonNull Row server) {
        String base = ExternalUrls.requesterBaseOrNull(RouteScope.currentConduit());
        if (base == null) {
            return new Made(null, null, ServerScreens.Unmade.NO_BASE);
        }
        AccessContext maker = chooserOf(server);
        if (maker == null) {
            return new Made(null, null, ServerScreens.Unmade.NO_ACCOUNT);
        }
        try {
            end(server, maker);
            ShareLinks.Minted minted = ShareLinks.create(maker, TrafficTvLinkLevel.SCREEN_LEVEL,
                ControllerIdentity.recordId(), null, TrafficTvLinkLevel.screenScope(server.get(HostModel.ID)));
            return new Made(TrafficTvLinkLevel.screenUrlFor(base, minted.token()), maker, null);
        } catch (Violations | DomainRefusal refused) {
            // The account that chose may no longer share the controller's record: an administrator chooses again.
            return new Made(null, null, ServerScreens.Unmade.NO_ACCOUNT);
        }
    }

    /** @return the account that chose what the server's screen shows, as it stands now; null when none or gone */
    private static @Nullable AccessContext chooserOf(@NonNull Row server) {
        UUID by = ServerScreens.chosenBy(server);
        StoredPrincipalResolver resolver = Zenit.getStoredPrincipalResolver();
        Principal principal = by == null || resolver == null ? null : resolver.resolveStoredPrincipal(by);
        return principal == null ? null : AccessContext.detached(Objects.requireNonNull(principal));
    }
}
