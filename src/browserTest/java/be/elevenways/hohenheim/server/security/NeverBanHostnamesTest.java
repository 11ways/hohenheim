package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.http.OwnAddresses;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Hostname entries in {@code security.never_ban}: background-resolved (fake
 * DNS through the resolver seam, never real DNS), fail-safe on resolution
 * failure, /64-wide protection for resolved v6 addresses, and unchanged
 * behavior for literal-only lists.
 */
class NeverBanHostnamesTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static boolean initialized = false;

    @BeforeAll
    static void initDb() throws Exception {
        if (initialized) return;
        initialized = true;
    }

    @AfterEach
    void reset() {
        NeverBanHostnames.INSTANCE.setResolver(null);
        NeverBanHostnames.INSTANCE.resetForTests();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
    }

    private BanService newService() {
        NftService nft = new NftService((args, stdin) -> new NftRunner.Result(0, "", ""), () -> false);
        return new BanService(nft, Now::millis);
    }

    @Test
    void hostnameEntriesAreExtractedLiteralsAreNot() {
        assertThat(NeverBanHostnames.extractHostnames(
            List.of("203.0.113.7", "home.example.net", "198.51.100.0/24",
                "vpn.example.org", "2001:db8::5")))
            .containsExactly("home.example.net", "vpn.example.org");
        assertThat(NeverBanHostnames.extractHostnames(null)).isEmpty();
        assertThat(NeverBanHostnames.extractHostnames(List.of("  "))).isEmpty();
    }

    @Test
    void resolvedHostnameAddressesAreUnbannable() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("home.example.net"));
        NeverBanHostnames.INSTANCE.setResolver(hostname ->
            List.of("203.0.113.77", "2001:db8:9:9::abcd"));
        NeverBanHostnames.INSTANCE.refresh();

        BanService service = newService();
        assertThatThrownBy(() -> service.createBan("203.0.113.77", null,
                BanModel.SOURCE_MANUAL, null, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("never_ban");

        // The resolved v6 address protects its WHOLE /64.
        assertThatThrownBy(() -> service.createBan("2001:db8:9:9::1", null,
                BanModel.SOURCE_MANUAL, null, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("never_ban");

        // Auto-bans refuse too (no row, no enforcement).
        service.autoBan("203.0.113.77", "auth.lockout", BanLadder.Suspect.PERHAPS_A_PERSON,
            "score 40 over threshold");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("203.0.113.77")).count()).isZero();

        // Unrelated addresses stay bannable.
        Row allowed = service.createBan("203.0.113.78", null, BanModel.SOURCE_MANUAL, null, null);
        assertThat(allowed.get(BanModel.ACTIVE)).isTrue();
    }

    /** What the operator named, by address or by name, is counted by no request limit either; what merely is local is. */
    @Test
    void whatTheOperatorNamedIsTheirOwnAtEveryRequestLimit() {
        HohenheimSecurity.boot();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("home.example.net", "198.51.100.0/24"));
        NeverBanHostnames.INSTANCE.setResolver(hostname -> List.of("203.0.113.77", "2001:db8:9:9::abcd"));
        NeverBanHostnames.INSTANCE.refresh();

        for (String own : List.of("203.0.113.77", "2001:db8:9:9::1", "198.51.100.9")) {
            assertThat(OwnAddresses.holds(own)).as(own).isTrue();
        }
        for (String other : List.of("203.0.113.78", "2001:db8:9:a::1", "10.0.0.7", "127.0.0.1")) {
            assertThat(OwnAddresses.holds(other)).as(other).isFalse();
        }
    }

    @Test
    void resolutionFailureKeepsThePreviousAddressesProtected() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("home.example.net"));
        NeverBanHostnames.INSTANCE.setResolver(hostname -> List.of("203.0.113.80"));
        NeverBanHostnames.INSTANCE.refresh();
        assertThat(BanService.protectionProblem("203.0.113.80")).contains("never_ban");

        // DNS breaks: the last successful resolution stays in force.
        NeverBanHostnames.INSTANCE.setResolver(hostname -> {
            throw new IllegalStateException("dns down");
        });
        NeverBanHostnames.INSTANCE.refresh();
        assertThat(BanService.protectionProblem("203.0.113.80")).contains("never_ban");

        // DNS recovers with a NEW address: protection follows the operator.
        NeverBanHostnames.INSTANCE.setResolver(hostname -> List.of("203.0.113.81"));
        NeverBanHostnames.INSTANCE.refresh();
        assertThat(BanService.protectionProblem("203.0.113.81")).contains("never_ban");
        assertThat(BanService.protectionProblem("203.0.113.80")).isNull();

        // The operator's address changes on a node whose firewall role is off, so no sweep resolves it: what the
        // servers' sshd is told follows it once the sweep's hour has passed, and asks DNS no sooner.
        NeverBanHostnames.INSTANCE.setResolver(hostname -> List.of("203.0.113.82"));
        assertThat(ProtectedVisitors.ranges()).contains("203.0.113.81/32").doesNotContain("203.0.113.82/32");
        Duration offset = Now.offset();
        try {
            Now.setOffset(offset.plus(ResolvedHostnames.RESOLVED_FOR).plusMinutes(1));
            assertThat(ProtectedVisitors.ranges()).contains("203.0.113.82/32").doesNotContain("203.0.113.81/32");
        } finally {
            Now.setOffset(offset);
        }
    }

    @Test
    void removedHostnamesLoseTheirProtection() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("home.example.net"));
        NeverBanHostnames.INSTANCE.setResolver(hostname -> List.of("203.0.113.85"));
        NeverBanHostnames.INSTANCE.refresh();
        assertThat(BanService.protectionProblem("203.0.113.85")).contains("never_ban");

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        NeverBanHostnames.INSTANCE.refresh();
        assertThat(BanService.protectionProblem("203.0.113.85")).isNull();
    }

    @Test
    void literalOnlyListsBehaveExactlyAsBefore() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("203.0.113.7", "198.51.100.192/26"));
        NeverBanHostnames.INSTANCE.setResolver(hostname -> {
            throw new AssertionError("no hostname entries, the resolver must never run");
        });
        NeverBanHostnames.INSTANCE.refresh();

        assertThat(BanService.protectionProblem("203.0.113.7")).contains("never_ban");
        assertThat(BanService.protectionProblem("198.51.100.200")).contains("never_ban");
        assertThat(BanService.protectionProblem("203.0.113.8")).isNull();
    }

    @Test
    void hostnamesNeverResolveOnTheBanPath() {
        // A hostname in the list but NOT yet refreshed: the ban path must not
        // resolve it (the resolver seam would throw), and a hostname VALUE as
        // ban target still refuses via the literal pre-check.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("home.example.net"));
        NeverBanHostnames.INSTANCE.setResolver(hostname -> {
            throw new AssertionError("resolved on a ban path");
        });

        assertThat(BanService.protectionProblem("203.0.113.90")).isNull();
        assertThat(BanService.protectionProblem("home.example.net"))
            .isEqualTo("not a literal IP address");
    }

    @Test
    void settingChangesRefreshHostnamesAsynchronously() throws Exception {
        CountDownLatch resolved = new CountDownLatch(1);
        NeverBanHostnames.INSTANCE.setResolver(hostname -> {
            resolved.countDown();
            return List.of("203.0.113.91");
        });
        HohenheimSecurity.boot();

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("updated.example.net"));

        assertThat(resolved.await(5, TimeUnit.SECONDS)).isTrue();

        // AIDEV-NOTE: the latch releases INSIDE the resolver, but refresh() publishes
        // the snapshot only after the resolve loop finishes (ResolvedHostnames.refresh,
        // the resolvedKeys swap) on a virtual thread (HohenheimSecurity's change
        // listener). Asserting immediately raced that publish and lost under fork load
        // (2026-08-10, 43ms failure) -- so poll for the publish; the assertion itself
        // is unchanged.
        String problem = Poll.value("the refreshed never-ban snapshot protects the address",
            Duration.ofSeconds(5), Duration.ofMillis(10),
            () -> BanService.protectionProblem("203.0.113.91"));
        assertThat(problem).contains("never_ban");
    }
}
