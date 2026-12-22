package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.DataSourceException;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BanService lifecycle against a real database: create/lift/expiry sweep,
 * cache behavior, permanent bans, private-IP refusal, and the nft calls a
 * mutation produces (recorded through the executor seam, no real nft).
 */
class BanServiceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static boolean initialized = false;

    private final List<String> nftCommands = new ArrayList<>();

    @BeforeAll
    static void initDb() throws Exception {
        if (initialized) return;
        initialized = true;
    }

    @AfterEach
    void resetSettings() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 50);
    }

    private final List<String> notifications = new ArrayList<>();

    private BanService newService(boolean nftEnabled) {
        return newService(nftEnabled, Now::millis);
    }

    private BanService newService(boolean nftEnabled, java.util.function.LongSupplier clock) {
        nftCommands.clear();
        notifications.clear();
        NftService nft = new NftService((args, stdin) -> {
            nftCommands.add(String.join(" ", args));
            return new NftRunner.Result(0, "", "");
        }, () -> nftEnabled);
        return new BanService(nft, clock,
            (event, subject, message) -> notifications.add(event.token()));
    }

    @Test
    void createBanActivatesCacheAndNftElement() {
        BanService service = newService(true);
        Row ban = service.createBan("198.51.100.10", "test", BanModel.SOURCE_MANUAL,
            null, Duration.ofHours(1));

        assertThat(ban.get(BanModel.ACTIVE)).isTrue();
        assertThat(ban.get(BanModel.EXPIRES_AT)).isAfter(Now.instant());
        assertThat(service.isBanned("198.51.100.10")).isTrue();
        assertThat(service.isBanned("198.51.100.11")).isFalse();
        assertThat(nftCommands).contains(
            "add element inet " + NftService.table() + " banned_v4 { 198.51.100.10 timeout 3600s }");
    }

    @Test
    void creatingAnAlreadyBannedIpReturnsTheExistingRow() {
        BanService service = newService(false);
        Row first = service.createBan("198.51.100.20", "one", BanModel.SOURCE_MANUAL, null, null);
        Row second = service.createBan("198.51.100.20", "two", BanModel.SOURCE_MANUAL, null, null);
        assertThat(second.get(BanModel.ID)).isEqualTo(first.get(BanModel.ID));
        assertThat(second.get(BanModel.REASON)).isEqualTo("one");
    }

    @Test
    void permanentBanHasNoExpiry() {
        BanService service = newService(true);
        Row ban = service.createBan("198.51.100.30", null, BanModel.SOURCE_MANUAL, null, null);
        assertThat(ban.get(BanModel.EXPIRES_AT)).isNull();
        assertThat(nftCommands).contains(
            "add element inet " + NftService.table() + " banned_v4 { 198.51.100.30 }");
    }

    @Test
    void liftDeactivatesAuditsAndRemovesTheElement() {
        BanService service = newService(true);
        Row ban = service.createBan("198.51.100.40", "lift me", BanModel.SOURCE_MANUAL,
            null, Duration.ofHours(1));
        assertThat(service.isBanned("198.51.100.40")).isTrue();

        service.lift(ban, "Test Admin");

        assertThat(service.isBanned("198.51.100.40")).isFalse();
        Row reloaded = Models.get(BanModel.class).findById(ban.get(BanModel.ID));
        assertThat(reloaded.get(BanModel.ACTIVE)).isFalse();
        assertThat(reloaded.get(BanModel.LIFTED_AT)).isNotNull();
        assertThat(reloaded.get(BanModel.LIFTED_BY)).isEqualTo("Test Admin");
        assertThat(nftCommands).contains(
            "delete element inet " + NftService.table() + " banned_v4 { 198.51.100.40 }");
    }

    @Test
    void banningAgainNeverLeavesTheAddressUnbannedWhenTheFirewallFails() {
        AtomicBoolean refuseAdds = new AtomicBoolean();
        nftCommands.clear();
        NftService nft = new NftService((args, stdin) -> {
            String command = String.join(" ", args);
            nftCommands.add(command);
            return refuseAdds.get() && command.startsWith("add element")
                ? new NftRunner.Result(1, "", "injected failure") : new NftRunner.Result(0, "", "");
        }, () -> true);
        BanService service = new BanService(nft, Now::millis, (event, subject, message) -> { });
        String ip = "198.51.100.45";
        String element = NftService.table() + " banned_v4 { " + ip;

        // 1. Banned for an hour: the kernel holds the address.
        Row first = service.createBan(ip, "first", BanModel.SOURCE_MANUAL, null, Duration.ofHours(1));
        assertThat(nftCommands).as("step 1: in the kernel")
            .contains("add element inet " + element + " timeout 3600s }");

        // 2. Banned again for good while the firewall refuses the new element, its old one already deleted.
        refuseAdds.set(true);
        nftCommands.clear();
        Row again = service.banAgain(ip, "again", BanModel.SOURCE_MANUAL, BanScope.WEB, null, "Test Admin");
        assertThat(nftCommands).as("step 2: the old element deleted, the new one refused")
            .containsExactly("delete element inet " + element + " }", "add element inet " + element + " }");
        List<Row> blocking = service.blockingNow(ip);
        assertThat(blocking).as("step 2: one stored ban blocks it").hasSize(1);
        assertThat(blocking.getFirst().get(BanModel.ID)).as("step 2: the new one").isEqualTo(again.get(BanModel.ID));
        assertThat(again.get(BanModel.EXPIRES_AT)).as("step 2: no end").isNull();
        Row lifted = Models.get(BanModel.class).findById(first.get(BanModel.ID));
        assertThat(lifted.get(BanModel.ACTIVE)).as("step 2: the first one lifted").isFalse();
        assertThat(lifted.get(BanModel.LIFTED_BY)).as("step 2: by who banned again").isEqualTo("Test Admin");
        assertThat(service.isBanned(ip)).as("step 2: the proxy refuses it meanwhile").isTrue();

        // 3. The security sweep's reconcile puts it back in the kernel once the firewall answers.
        refuseAdds.set(false);
        nftCommands.clear();
        assertThat(service.reconcileKernel()).as("step 3: the kernel was behind").isTrue();
        assertThat(nftCommands).as("step 3: resynced").contains("flush set inet " + NftService.table()
            + " banned_v4", "add element inet " + element + " }");

        // 4. A kernel in step is left alone.
        nftCommands.clear();
        assertThat(service.reconcileKernel()).as("step 4: nothing behind").isFalse();
        assertThat(nftCommands).as("step 4: no firewall call").isEmpty();
        service.lift(again, "Test Admin");

        // 5. A confirmed rollback of the enclosing transaction must not publish the replacement.
        SqlDatasource source = (SqlDatasource) Models.get(BanModel.class).getResolvedDatasource();
        nftCommands.clear();
        assertThatThrownBy(() -> source.withTransaction(tx -> {
            service.banAgain(ip, "aborted", BanModel.SOURCE_MANUAL, BanScope.WEB, null, "Test Admin");
            throw new IllegalStateException("abort");
        })).hasMessage("abort");
        assertThat(service.isBanned(ip)).isFalse();
        assertThat(service.reconcileKernel()).isFalse();
        assertThat(nftCommands).isEmpty();

        // 6. The database commits but the writer never receives its reply.
        try (DatasourceProbe.Armed lost = DatasourceProbe.on(source).failAfterNextCommit(false)) {
            assertThatThrownBy(() -> service.banAgain(ip, "durable", BanModel.SOURCE_MANUAL,
                BanScope.WEB, null, "Test Admin")).isInstanceOf(DataSourceException.class);
            assertThat(lost.fired()).isTrue();
        }
        assertThat(service.isBanned(ip)).as("step 6: the proxy sees the durable ban").isTrue();
        assertThat(nftCommands).as("step 6: no speculative kernel mutation").isEmpty();
        assertThat(service.reconcileKernel()).isTrue();
        assertThat(nftCommands).contains("add element inet " + element + " }");
        assertThat(service.reconcileKernel()).isFalse();
        service.lift(service.blockingNow(ip).getFirst(), "Test Admin");
    }

    @Test
    void expiredBansAreDeactivatedBySweepAndIgnoredByTheCache() {
        BanService service = newService(false);
        service.createBan("198.51.100.50", "short", BanModel.SOURCE_AUTO,
            "proxy.domain_miss", Duration.ofHours(1));

        // 1. Inside its TTL the ban refuses.
        assertThat(service.isBanned("198.51.100.50"))
            .as("step 1: a ban inside its ttl refuses").isTrue();

        // 2. Move the clock past the TTL through the one clock seam, never a sleep.
        Duration previous = Now.offset();
        Now.setOffset(previous.plus(Duration.ofHours(2)));
        try {
            // Expired: the cache must not consider it banned even before the sweep.
            service.refreshCache();
            assertThat(service.isBanned("198.51.100.50"))
                .as("step 2: an expired ban no longer refuses, sweep or not").isFalse();

            // 3. The sweep deactivates the row.
            int deactivated = service.deactivateExpired();
            assertThat(deactivated).as("step 3: the sweep found the row").isGreaterThanOrEqualTo(1);
            Row row = Models.get(BanModel.class).find()
                .where(BanModel.IP.eq("198.51.100.50")).first();
            assertThat(row.get(BanModel.ACTIVE)).as("step 3: and deactivated it").isFalse();
        } finally {
            Now.setOffset(previous);
        }
    }

    @Test
    void privateLoopbackAndOwnIpsAreRefused() {
        BanService service = newService(false);
        for (String ip : List.of("127.0.0.1", "::1", "10.1.2.3", "192.168.1.4",
                "172.16.0.9", "169.254.1.1", "fe80::1", "fc00::1", "0.0.0.0", "not-an-ip", "")) {
            assertThatThrownBy(() -> service.createBan(ip, null, BanModel.SOURCE_MANUAL, null, null))
                .as("ip %s", ip)
                .isInstanceOf(IllegalArgumentException.class);
        }

        // The server's own discovered addresses are protected too.
        UpdateSystemIpAddresses.discover();
        for (String own : UpdateSystemIpAddresses.getLocalAddresses()) {
            assertThat(BanService.protectionProblem(own)).as("own ip %s", own).isNotNull();
        }
    }

    @Test
    void autoBanUsesTheConfiguredTtlAndDedupes() {
        BanService service = newService(false);
        service.autoBan("198.51.100.60", "auth.lockout", "score 30 over threshold");

        Row ban = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.60"))
            .where(BanModel.ACTIVE.eq(true))
            .first();
        assertThat(ban).isNotNull();
        assertThat(ban.get(BanModel.SOURCE)).isEqualTo(BanModel.SOURCE_AUTO);
        assertThat(ban.get(BanModel.EVENT_TYPE)).isEqualTo("auth.lockout");
        assertThat(ban.get(BanModel.EXPIRES_AT)).isNotNull();

        // Repeat triggers while banned are no-ops, and protected IPs never throw.
        service.autoBan("198.51.100.60", "auth.lockout", "score 40 over threshold");
        long count = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.60")).count();
        assertThat(count).isEqualTo(1);
        service.autoBan("127.0.0.1", "auth.lockout", "score 99 over threshold");
        assertThat(BanService.protectionProblem("127.0.0.1")).isNotNull();
    }

    @Test
    void disabledEnforcementTurnsOffChecksAndAutoBans() {
        BanService service = newService(false);
        service.createBan("198.51.100.70", null, BanModel.SOURCE_MANUAL, null, null);
        assertThat(service.isBanned("198.51.100.70")).isTrue();

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, false);
        assertThat(service.isBanned("198.51.100.70")).isFalse();
        service.autoBan("198.51.100.71", "auth.lockout", "score 30 over threshold");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.71")).count()).isZero();
    }

    @Test
    void neverBanAllowlistRefusesExactAndCidrMatches() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("203.0.113.7", "198.51.100.192/26", "2001:db8::/32"));
        BanService service = newService(false);

        // Exact v4, CIDR v4, CIDR v6: manual creates all refuse.
        for (String ip : List.of("203.0.113.7", "198.51.100.200", "198.51.100.255", "2001:db8::5")) {
            assertThatThrownBy(() -> service.createBan(ip, null, BanModel.SOURCE_MANUAL, null, null))
                .as("ip %s", ip)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("never_ban");
        }

        // Auto-bans on allowlisted IPs are refused too: no row, no enforcement.
        service.autoBan("198.51.100.200", "auth.lockout", "score 40 over threshold");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.200")).count()).isZero();

        // Just outside the /26 (192-255) stays bannable.
        Row allowed = service.createBan("198.51.100.100", null, BanModel.SOURCE_MANUAL, null, null);
        assertThat(allowed.get(BanModel.ACTIVE)).isTrue();
    }

    @Test
    void nonLiteralValuesAreRefusedWithoutDnsResolution() {
        BanService service = newService(false);
        // Hostnames must refuse via the literal pre-check, never resolve.
        for (String value : List.of("localhost", "example.com", "1.2.3", "1.2.3.4.5",
                "256.1.1.1", "fe80::1%eth0", "::g", "1.2.3.4/24")) {
            assertThat(BanService.protectionProblem(value)).as("value %s", value).isNotNull();
            assertThatThrownBy(() -> service.createBan(value, null, BanModel.SOURCE_MANUAL, null, null))
                .as("value %s", value)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void realAutoBanReachesTheKernelWhenNftablesIsEnabled() {
        // Live BanService -> NftService wiring: a real autoBan must produce the
        // add-element argv through the runner seam (not just a DB row).
        BanService service = newService(true);
        service.autoBan("198.51.100.90", "auth.lockout", "reputation test reason");

        Row ban = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.90"))
            .where(BanModel.ACTIVE.eq(true))
            .first();
        assertThat(ban).isNotNull();
        assertThat(ban.get(BanModel.REASON)).isEqualTo("reputation test reason");
        assertThat(nftCommands).anySatisfy(cmd ->
            assertThat(cmd).startsWith("add element inet " + NftService.table()
                    + " banned_v4 { 198.51.100.90 timeout "));
    }

    @Test
    void exhaustedAutoBanBudgetSuppressesFurtherAutoBans() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);

        service.autoBan("192.0.2.10", "auth.lockout", "budget test 1");
        service.autoBan("192.0.2.11", "auth.lockout", "budget test 2");
        service.autoBan("192.0.2.12", "auth.lockout", "budget test 3");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.10")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.11")).count()).isEqualTo(1);
        // The third auto-ban is over budget: no row, no enforcement.
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.12")).count()).isZero();
        assertThat(service.isBanned("192.0.2.12")).isFalse();
    }

    @Test
    void protectedTargetsDoNotConsumeTheAutoBanBudget() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 1);
        BanService service = newService(false);

        service.autoBan("127.0.0.1", "auth.lockout", "protected");
        service.autoBan("192.0.2.60", "auth.lockout", "first completed ban");
        service.autoBan("192.0.2.61", "auth.lockout", "over budget");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.60")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.61")).count()).isZero();
    }

    @Test
    void duplicateTargetsDoNotConsumeAnotherAutoBanSlot() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);

        service.autoBan("192.0.2.62", "auth.lockout", "first");
        service.autoBan("192.0.2.62", "auth.lockout", "duplicate");
        service.autoBan("192.0.2.63", "auth.lockout", "second unique");
        service.autoBan("192.0.2.64", "auth.lockout", "over budget");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.62")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.63")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.64")).count()).isZero();
    }

    @Test
    void ipv6RotationsInOneSlash64ConsumeOneAutoBanSlot() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);

        service.autoBan("2001:db8:55:66::1", "reputation", "first address");
        service.autoBan("2001:db8:55:66::ffff", "reputation", "same actor");
        service.autoBan("192.0.2.65", "reputation", "second unique");
        service.autoBan("192.0.2.66", "reputation", "over budget");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("2001:db8:55:66::/64")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.65")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.66")).count()).isZero();
    }

    @Test
    void concurrentIpv6RotationsSerializeIntoOneCompletedSlot() throws Exception {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);
        int workers = 12;
        // Racers.values() fails with a rotation's own failure: every rotation completed.
        Racers.race("twelve concurrent IPv6 rotations", Duration.ofSeconds(30), workers, slot -> {
            service.autoBan("2001:db8:77:88::" + Integer.toHexString(slot + 1), "reputation", "concurrent rotation");
            return null;
        }).values();

        service.autoBan("192.0.2.71", "reputation", "second unique");
        service.autoBan("192.0.2.72", "reputation", "over budget");
        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("2001:db8:77:88::/64")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.71")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.72")).count()).isZero();
    }

    @Test
    void nftFailureRollsBackTheRowAndDoesNotConsumeABudgetSlot() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 1);
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        NftService nft = new NftService((args, stdin) -> fail.get()
            ? new NftRunner.Result(1, "", "injected failure")
            : new NftRunner.Result(0, "", ""), () -> true);
        BanService service = new BanService(nft, Now::millis,
            (event, subject, message) -> notifications.add(event.token()));

        service.autoBan("192.0.2.67", "reputation", "nft fails");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.67")).count()).isZero();

        fail.set(false);
        service.autoBan("192.0.2.68", "reputation", "completed");
        service.autoBan("192.0.2.69", "reputation", "over budget");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.68")).count()).isEqualTo(1);
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.69")).count()).isZero();
    }

    @Test
    void manualBansAreNeverBudgetLimited() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 1);
        BanService service = newService(false);

        service.autoBan("192.0.2.20", "auth.lockout", "budget consumed");
        service.autoBan("192.0.2.21", "auth.lockout", "suppressed");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.21")).count()).isZero();

        // Admin (SOURCE_MANUAL via createBan) still works with the budget spent.
        Row manual = service.createBan("192.0.2.22", "manual while exhausted",
            BanModel.SOURCE_MANUAL, null, null);
        assertThat(manual.get(BanModel.ACTIVE)).isTrue();
        assertThat(service.isBanned("192.0.2.22")).isTrue();
    }

    @Test
    void autoBanBudgetIsATrueSlidingHourAtTheBoundary() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 2);
        java.util.concurrent.atomic.AtomicLong now =
            new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        BanService service = newService(false, now::get);

        service.autoBan("192.0.2.30", "auth.lockout", "first window");
        now.addAndGet(3_599_999L);
        service.autoBan("192.0.2.31", "auth.lockout", "second near boundary");
        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.30")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.31")).count()).isEqualTo(1);

        // Only the oldest slot expires at the hour boundary. A fixed window
        // would incorrectly allow both following bans in this millisecond.
        now.incrementAndGet();
        service.autoBan("192.0.2.32", "auth.lockout", "oldest slot expired");
        service.autoBan("192.0.2.33", "auth.lockout", "still over sliding budget");
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.32")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.33")).count()).isZero();
    }

    @Test
    void budgetExhaustionNotifiesExactlyOncePerWindow() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 1);
        java.util.concurrent.atomic.AtomicLong now =
            new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        BanService service = newService(false, now::get);

        // Within budget: silent.
        service.autoBan("192.0.2.40", "auth.lockout", "budget notify 1");
        assertThat(notifications).isEmpty();

        // First exhaustion notifies once; repeats in the same window stay silent.
        service.autoBan("192.0.2.41", "auth.lockout", "suppressed");
        service.autoBan("192.0.2.42", "auth.lockout", "suppressed");
        service.autoBan("192.0.2.43", "auth.lockout", "suppressed");
        assertThat(notifications).containsExactly("auto_ban_budget_exhausted");

        // A new window re-arms the notification.
        now.addAndGet(3_600_001L);
        service.autoBan("192.0.2.44", "auth.lockout", "second window");
        assertThat(notifications).containsExactly("auto_ban_budget_exhausted");
        service.autoBan("192.0.2.45", "auth.lockout", "suppressed again");
        assertThat(notifications).containsExactly(
            "auto_ban_budget_exhausted", "auto_ban_budget_exhausted");
    }

    @Test
    void manualBansIgnoreReputationHamSignals() {
        // The ham exemption lives ONLY in the reputation policy: nothing about
        // a positive signal can make a manual createBan refuse.
        BanService service = newService(false);
        Row manual = service.createBan("192.0.2.50", "manual regardless of ham",
            BanModel.SOURCE_MANUAL, null, null);
        assertThat(manual.get(BanModel.ACTIVE)).isTrue();
        assertThat(service.isBanned("192.0.2.50")).isTrue();
        service.lift(manual, "test");
    }

    @Test
    void aPersonsLiftHoldsUntilAnAutomaticBanWouldHaveEndedOrAPersonBansAgain() {
        BanService service = newService(false);
        String ip = "192.0.2.70";

        // 1. After a person lifts the automatic ban, neither the scorer nor the reputation bans that address again.
        service.autoBan(ip, "proxy.probe", "first");
        service.lift(service.blockingNow(ip).getFirst(), "Test Admin");
        service.autoBan(ip, "proxy.probe", "scorer");
        service.autoBan(ip, "reputation", "reputation");
        assertThat(service.blockingNow(ip)).as("step 1").isEmpty();

        // 2. A person's new ban works, and its own lift holds the same way.
        Row manual = service.createBan(ip, "again", BanModel.SOURCE_MANUAL, null, null);
        assertThat(service.isBanned(ip)).as("step 2: banned").isTrue();
        service.lift(manual, "Test Admin");
        service.autoBan(ip, "reputation", "reputation");
        assertThat(service.blockingNow(ip)).as("step 2: lifted holds").isEmpty();

        // 3. A ban a person made and that ran out ends the hold: the next automatic ban is made.
        Row brief = service.createBan(ip, "brief", BanModel.SOURCE_MANUAL, null, Duration.ofHours(1));
        Models.get(BanModel.class).find().where(BanModel.ID.eq(brief.get(BanModel.ID)))
            .assign(BanModel.EXPIRES_AT, Now.instant().minusSeconds(1)).updateAll();
        service.deactivateExpired();
        service.autoBan(ip, "reputation", "after");
        assertThat(service.blockingNow(ip)).as("step 3").singleElement()
            .satisfies(ban -> assertThat(ban.get(BanModel.REASON)).isEqualTo("after"));

        // 4. A lift older than an automatic ban lasts (24 h) holds nothing.
        Row late = service.blockingNow(ip).getFirst();
        service.lift(late, "Test Admin");
        Models.get(BanModel.class).find().where(BanModel.ID.eq(late.get(BanModel.ID)))
            .assign(BanModel.LIFTED_AT, Now.instant().minus(Duration.ofHours(25))).updateAll();
        service.autoBan(ip, "proxy.probe", "a day later");
        assertThat(service.blockingNow(ip)).as("step 4").hasSize(1);
    }

    @Test
    void bootPopulatesTheOwnAddressGuard() {
        HohenheimSecurity.boot();
        assertThat(UpdateSystemIpAddresses.getLocalAddresses()).isNotEmpty();
    }

    @Test
    void bootResyncsActiveBansIntoTheKernel() throws Exception {
        BanService service = newService(true);
        service.createBan("198.51.100.80", null, BanModel.SOURCE_MANUAL, null, Duration.ofHours(2));
        service.createBan("198.51.100.81", null, BanModel.SOURCE_MANUAL, null, null);
        nftCommands.clear();

        service.boot();
        service.awaitNftBootForTests();

        assertThat(nftCommands).anySatisfy(cmd ->
            assertThat(cmd).startsWith("add table inet " + NftService.table()));
        assertThat(nftCommands).contains(
            "flush set inet " + NftService.table() + " banned_v4",
            "flush set inet " + NftService.table() + " banned_v6",
            "add element inet " + NftService.table() + " banned_v4 { 198.51.100.81 }");
        assertThat(nftCommands).anySatisfy(cmd ->
            assertThat(cmd).startsWith("add element inet " + NftService.table()
                    + " banned_v4 { 198.51.100.80 timeout "));
    }

    @Test
    void slowKernelResyncNeverBlocksServerBoot() throws Exception {
        CountDownLatch runnerEntered = new CountDownLatch(1);
        CountDownLatch releaseRunner = new CountDownLatch(1);
        NftService slowNft = new NftService((args, stdin) -> {
            runnerEntered.countDown();
            try {
                releaseRunner.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new NftRunner.Result(0, "", "");
        }, () -> true);
        BanService service = new BanService(slowNft);

        JobRunner boots = JobRunner.create("ban-boot-caller");
        CompletableFuture<Void> bootCaller = boots.runAsync(service::boot);
        try {
            assertThat(runnerEntered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(bootCaller).as("boot returned while the kernel resync still runs")
                .succeedsWithin(Duration.ofMillis(500));
        } finally {
            releaseRunner.countDown();
            boots.shutdown();
            boots.awaitTermination(5_000);
            service.awaitNftBootForTests();
        }
    }

    /**
     * The two scopes are two enforcement decisions: an existing ban in one never suppresses
     * an automatic ban in the other, and lifting one leaves the other's kernel element alone.
     */
    @Test
    void aBanInOneScopeNeverSuppressesTheOther() {
        BanService service = newService(true);

        // 1. The actor is web-banned for scanning hostnames.
        Row web = service.createBan("198.51.100.120", "scanning", BanModel.SOURCE_MANUAL, null,
            Duration.ofHours(1));

        // 2. Then it brute-forces SSH: the ssh-scoped auto-ban is created all the same.
        service.autoBan("198.51.100.120", SecurityEventTypes.SSH_PASSWORD_FAILED,
            "score 30 over threshold");
        List<Row> rows = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.120"))
            .where(BanModel.ACTIVE.eq(true)).all();
        assertThat(rows).as("step 2: one active row per scope").hasSize(2);
        assertThat(rows).extracting(row -> (String) row.get(BanModel.SCOPE))
            .as("step 2: a web row and an ssh row")
            .containsExactlyInAnyOrder(BanScope.WEB.token(), BanScope.SSH.token());
        assertThat(nftCommands)
            .as("step 2: the port-22 set got the element")
            .anySatisfy(command -> assertThat(command).startsWith("add element inet "
                + NftService.table() + " banned_ssh_v4 { 198.51.100.120 timeout "));

        // 3. A repeat trigger in the SAME scope is still a no-op.
        service.autoBan("198.51.100.120", SecurityEventTypes.SSH_INVALID_USER, "again");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.120"))
            .where(BanModel.ACTIVE.eq(true)).count())
            .as("step 3: no third row").isEqualTo(2);

        // 4. Lifting the web ban removes the web element only; the ssh one stays enforced.
        nftCommands.clear();
        service.lift(web, "test");
        assertThat(nftCommands)
            .as("step 4: the web element is deleted")
            .contains("delete element inet " + NftService.table() + " banned_v4 { 198.51.100.120 }")
            .noneMatch(command -> command.contains("banned_ssh_v4"));
        assertThat(service.isBanned("198.51.100.120"))
            .as("step 4: the proxy no longer refuses it").isFalse();
    }

    /**
     * The proxy calls autoBan and isBanned on Undertow I/O threads: neither may wait for the
     * database, nftables or the service monitor, even while the writer is stuck in sudo nft.
     */
    @Test
    void theHotPathNeverWaitsForTheBanWriter() throws Exception {
        String slowTarget = "198.51.100.131";
        CountDownLatch nftEntered = new CountDownLatch(1);
        CountDownLatch releaseNft = new CountDownLatch(1);
        NftService slowNft = new NftService((args, stdin) -> {
            if (String.join(" ", args).contains(slowTarget)) {
                nftEntered.countDown();
                try {
                    releaseNft.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new NftRunner.Result(0, "", "");
        }, () -> true);
        JobRunner lane = JobRunner.createDaemonSerial("ban-writer-hot-path-test");
        JobRunner callers = JobRunner.create("ban-hot-path-callers");
        BanService service = new BanService(slowNft, Now::millis,
            (event, subject, message) -> notifications.add(event.token()), BanService.backgroundWriter(lane));
        try {
            service.createBan("198.51.100.130", "warm", BanModel.SOURCE_MANUAL, null, null);

            // 1. autoBan hands the work to the writer and returns; the writer then sits in
            //    nft, holding the service monitor.
            assertThat(callers.runAsync(() ->
                    service.autoBan(slowTarget, "auth.lockout", "score 30 over threshold")))
                .as("step 1: autoBan returned without waiting for the write")
                .succeedsWithin(Duration.ofSeconds(2));
            assertThat(nftEntered.await(5, TimeUnit.SECONDS))
                .as("step 1: the writer is inside nft").isTrue();

            // 2. The ban check still answers at once: it is a snapshot read, never the monitor.
            CountDownLatch answered = new CountDownLatch(1);
            CompletableFuture<Void> checker = callers.runAsync(() -> {
                if (service.isBanned("198.51.100.130")) {
                    answered.countDown();
                }
            });
            assertThat(answered.await(2, TimeUnit.SECONDS))
                .as("step 2: isBanned answered true while the writer holds the monitor").isTrue();
            checker.get(1, TimeUnit.SECONDS);

            // 3. Once nft answers, the queued ban is there.
            releaseNft.countDown();
            service.awaitPendingWrites();
            assertThat(Models.get(BanModel.class).find()
                .where(BanModel.IP.eq(slowTarget))
                .where(BanModel.ACTIVE.eq(true)).count())
                .as("step 3: the automatic ban was written by the writer").isEqualTo(1);
        } finally {
            releaseNft.countDown();
            callers.shutdownNow();
            lane.shutdownNow();
        }
    }

    /**
     * The protected-address classification is zenit's AddressScope: the shared 100.64/10
     * space (tailnets, carrier NAT) is protected like RFC 1918, documentation space stays
     * bannable, and an IPv4-mapped client is keyed as the IPv4 actor it is.
     */
    @Test
    void protectionFollowsTheAddressScopeVocabulary() {
        // 1. This host and every local network refuse.
        assertThat(BanService.protectionProblem("100.64.3.4"))
            .as("step 1: CGNAT / tailnet space is a local network").isEqualTo("private address");
        assertThat(BanService.protectionProblem("127.0.0.2"))
            .as("step 1: loopback").isEqualTo("loopback address");
        assertThat(BanService.protectionProblem("fec0::1"))
            .as("step 1: deprecated site-local v6").isEqualTo("private address");

        // 2. Public and special-purpose (non-local) space stays bannable.
        assertThat(BanService.protectionProblem("198.51.100.140"))
            .as("step 2: documentation space is not protected").isNull();

        // 3. An IPv4-mapped spelling bans the IPv4 actor, not the IPv6 network ::/64.
        assertThat(BanService.normalizeBanTarget("::ffff:198.51.100.141"))
            .as("step 3: mapped folds to IPv4").isEqualTo("198.51.100.141");
        assertThat(BanService.protectionProblem("::ffff:10.0.0.1"))
            .as("step 3: and a mapped private address is still protected")
            .isEqualTo("private address");

        // 4. A zone id is never a ban target.
        assertThat(BanService.normalizeBanTarget("2001:db8::1%eth0"))
            .as("step 4: zone ids are refused, not stripped").isNull();
    }

    /**
     * The set the bans refuse, as ranges, is THE list a server's sshd exempts from its penalties (SshPenalties): every
     * range it lists is refused by the ban guard, each never_ban entry as wide as the ban it vetoes.
     */
    @Test
    void theProtectedRangesAreWhatTheBansRefuse() {
        try {
            // 1. Literal entries, a CIDR with host bits, a v6 address and a v6 range, and a hostname this process
            //    never resolved: the list resolves it (here or the setting's own refresh, whichever runs first) and
            //    carries its addresses, a v6 one as its /64.
            List<String> asked = new CopyOnWriteArrayList<>();
            NeverBanHostnames.INSTANCE.setResolver(hostname -> {
                asked.add(hostname);
                return List.of("203.0.113.77", "2001:db8:9:9::abcd");
            });
            NeverBanHostnames.INSTANCE.resetForTests();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.7",
                "198.51.100.200/26", "2001:db8:1:2::5", "2001:db8:aa::/48", "home.example.net"));
            List<String> ranges = ProtectedVisitors.ranges();
            assertThat(asked).as("step 1: resolved").contains("home.example.net");
            assertThat(ranges).as("step 1: the entries, each as wide as the ban it vetoes")
                .contains("203.0.113.7/32", "198.51.100.192/26", "2001:db8:1:2::/64", "2001:db8:aa::/48",
                    "203.0.113.77/32", "2001:db8:9:9::/64")
                .as("step 1: this host and every local network")
                .contains("127.0.0.0/8", "::/64", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
                    "100.64.0.0/10", "169.254.0.0/16", "fe80::/10", "fc00::/7")
                .doesNotHaveDuplicates();

            // 2. Every range listed, the own addresses' among them, is refused by the ban guard at its network
            //    address; just outside an entry is not.
            UpdateSystemIpAddresses.discover();
            for (String range : ProtectedVisitors.ranges()) {
                assertThat(BanService.protectionProblem(range.substring(0, range.indexOf('/'))))
                    .as("step 2: %s is refused", range).isNotNull();
            }
            assertThat(BanService.protectionProblem("198.51.100.191")).as("step 2: outside the /26").isNull();
            assertThat(BanService.protectionProblem("203.0.113.8")).as("step 2: beside an address").isNull();
            assertThat(ProtectedVisitors.ranges()).as("step 2: no special-purpose range")
                .doesNotContain("198.51.100.0/24", "224.0.0.0/4");
        } finally {
            NeverBanHostnames.INSTANCE.setResolver(null);
            NeverBanHostnames.INSTANCE.resetForTests();
        }
    }
}
