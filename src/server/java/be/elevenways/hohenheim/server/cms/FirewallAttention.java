package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.ListedNetworks;
import be.elevenways.hohenheim.server.security.SshAuthWatcher;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.spamservice.client.RefusedFeed;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;
import static be.elevenways.hohenheim.server.cms.AttentionItems.literal;
import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;

/**
 * The FIREWALL role's attention items: the spam service it uses and the SSH watcher, each judged
 * on its own in-memory snapshot.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class FirewallAttention {

    private FirewallAttention() {
    }

    /**
     * Bans of possible visitors are paused: the last hour made as many as its budget allows, so more are skipped until the
     * oldest is an hour old. AUTO_BAN_BUDGET_EXHAUSTED's condition, in the alert's own words, for as long as it lasts.
     */
    static @Nullable AttentionItem autoBanBudget(BanService.@NonNull AutoBanBudget budget) {
        return budgetSpent(budget, "auto_ban");
    }

    /** {@link #autoBanBudget} of the bans taken over from the other servers. */
    static @Nullable AttentionItem sharedBanBudget(BanService.@NonNull AutoBanBudget budget) {
        return budgetSpent(budget, "shared_ban");
    }

    private static @Nullable AttentionItem budgetSpent(BanService.@NonNull AutoBanBudget budget, @NonNull String name) {
        if (!budget.exhausted()) {
            return null;
        }
        return item(AttentionSeverity.WARNING, "shield",
            HohenheimMicrocopy.ALERT.of(name + "_budget_subject"),
            HohenheimMicrocopy.ALERT.of(name + "_budget_body").withArg("budget", budget.budget()),
            CmsRoutes.list(ADMIN, HohenheimSlugs.BANS),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_bans"));
    }

    /** The list of networks run by criminals was not renewed for a week; it is in force until a month went by. */
    static @Nullable AttentionItem listedNetworksOld(ListedNetworks.@Nullable State state) {
        return state == null || !state.old() ? null : item(AttentionSeverity.WARNING, "shield",
            HohenheimMicrocopy.ATTENTION_TITLE.of("listed_networks_old"),
            HohenheimMicrocopy.ATTENTION_DETAIL.of("listed_networks_old").withArg("taken", state.takenAt())
                .withArg("until", state.takenAt().plus(ListedNetworks.LET_GO)),
            CmsRoutes.list(ADMIN, HohenheimSlugs.BANS), HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_bans"));
    }

    /** A rule about countries that is set and closes nothing now, SSH's before the other; null while each does. */
    static @Nullable AttentionItem countriesOpen(CountryGate.@NonNull State state) {
        for (CountryRules.Rule rule : CountryRules.Rule.values()) {
            Microcopy why = CountryWords.notInForce(state, rule);
            if (why != null) {
                return item(AttentionSeverity.WARNING, "shield", HohenheimMicrocopy.ATTENTION_TITLE.of(switch (rule) {
                    case SSH -> "ssh_countries_open";
                    case REFUSED -> "refused_countries_open";
                }), why, AttentionCollector.securitySettingsTarget(),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"));
            }
        }
        return null;
    }

    /** Surfaces a spam service that is set and does not answer, and each database the sources of its own one refuse. */
    static void spamserviceIssue(List<AttentionItem> items) {
        AttentionItem issue = spamserviceIssue(SpamserviceConnection.get().snapshot());
        if (issue != null) {
            items.add(issue);
        }
        for (RefusedFeed feed : SpamserviceConnection.get().refusedFeeds()) {
            items.add(item(AttentionSeverity.WARNING, "shield",
                HohenheimMicrocopy.SPAMSERVICE.of("feed_refused_title").withArg("name", feed.name()),
                HohenheimMicrocopy.SPAMSERVICE.of("feed_refused_detail").withArg("status", feed.status())
                    .withArg("since", feed.since()),
                CmsRoutes.list(ADMIN, SettingsPage.DEFAULT_SLUG),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings")));
        }
    }

    /**
     * The decision behind the spam service item, on a snapshot so it is testable. None set is a CHOICE, never a
     * warning; only one that is set and does not answer gets an item, saying the one statement every spam page says.
     */
    static @Nullable AttentionItem spamserviceIssue(SpamserviceConnection.Snapshot snapshot) {
        if (!snapshot.notAnswering()) {
            return null;
        }
        Microcopy detail = SpamservicePartWords.unavailable(snapshot);
        return item(AttentionSeverity.WARNING, "shield",
            HohenheimMicrocopy.SPAMSERVICE.of("not_answering_title"),
            detail == null ? HohenheimMicrocopy.SPAMSERVICE.of("not_answering_title") : detail,
            CmsRoutes.list(ADMIN, SettingsPage.DEFAULT_SLUG),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"));
    }

    /**
     * The SSH watcher's own health, on a snapshot so it is testable.
     *
     * AIDEV-NOTE: a watcher that cannot read the journal bans NOBODY while every surface
     * still says SSH watching is on -- the silent-success shape. It reports itself here
     * (and once in the log) instead. An install that never asked for it is a CHOICE and
     * gets no row, exactly like the spamservice item beside it.
     */
    public static @Nullable AttentionItem sshWatchIssue(SshAuthWatcher.Snapshot snapshot) {
        if (!snapshot.configured()) {
            return null;
        }
        if (snapshot.running() && snapshot.lastError() == null) {
            // It scores and still bans nobody over a few failed logins: whom that would spare is not known.
            return snapshot.pastError() == null ? null : item(AttentionSeverity.WARNING, "shield",
                HohenheimMicrocopy.ATTENTION_TITLE.of("ssh_past"),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("ssh_past").withArg("error", snapshot.pastError()),
                CmsRoutes.list(ADMIN, HohenheimSlugs.BANS), HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_bans"));
        }
        Microcopy detail = snapshot.lastError() != null
            ? literal(snapshot.lastError())
            : HohenheimMicrocopy.ATTENTION_DETAIL.of("ssh_watch");
        return item(AttentionSeverity.WARNING, "shield",
            HohenheimMicrocopy.ATTENTION_TITLE.of("ssh_watch"), detail,
            CmsRoutes.list(ADMIN, SettingsPage.DEFAULT_SLUG),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"));
    }
}
