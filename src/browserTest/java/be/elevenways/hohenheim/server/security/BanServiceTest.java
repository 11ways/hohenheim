package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.ManyBans;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventSink;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.DataSourceException;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.util.HashMap;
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

    private static final BanLadder.Suspect PROGRAM = BanLadder.Suspect.PROGRAM;
    private static final BanLadder.Suspect PERSON = BanLadder.Suspect.PERHAPS_A_PERSON;

    /** Over how long the shared database counts reports in these tests, as its answer says. */
    private static final BanService.Reports REPORTS_COUNT = new BanService.Reports(Duration.ofDays(7), null);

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
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 3000);
    }

    private final List<String> notifications = new ArrayList<>();

    private BanService newService(boolean nftEnabled) {
        return newService(nftEnabled, Now::millis);
    }

    private BanService newService(boolean nftEnabled, java.util.function.LongSupplier clock) {
        nftCommands.clear();
        notifications.clear();
        NftService nft = new NftService((args, stdin) -> {
            nftCommands.addAll(NftCommands.of(args, stdin));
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
            List<String> commands = NftCommands.of(args, stdin);
            nftCommands.addAll(commands);
            return refuseAdds.get() && commands.getFirst().startsWith("add element")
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
            // Expired: the loaded cache itself no longer considers it banned, before any sweep or reload.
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
        service.autoBan("198.51.100.60", "auth.lockout", PERSON, "score 30 over threshold");

        Row ban = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.60"))
            .where(BanModel.ACTIVE.eq(true))
            .first();
        assertThat(ban).isNotNull();
        assertThat(ban.get(BanModel.SOURCE)).isEqualTo(BanModel.SOURCE_AUTO);
        assertThat(ban.get(BanModel.EVENT_TYPE)).isEqualTo("auth.lockout");
        assertThat(ban.get(BanModel.EXPIRES_AT)).isNotNull();

        // Repeat triggers while banned are no-ops, and protected IPs never throw.
        service.autoBan("198.51.100.60", "auth.lockout", PERSON, "score 40 over threshold");
        long count = Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("198.51.100.60")).count();
        assertThat(count).isEqualTo(1);
        service.autoBan("127.0.0.1", "auth.lockout", PERSON, "score 99 over threshold");
        assertThat(BanService.protectionProblem("127.0.0.1")).isNotNull();
    }

    @Test
    void disabledEnforcementTurnsOffChecksAndAutoBans() {
        BanService service = newService(false);
        service.createBan("198.51.100.70", null, BanModel.SOURCE_MANUAL, null, null);
        assertThat(service.isBanned("198.51.100.70")).isTrue();

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, false);
        assertThat(service.isBanned("198.51.100.70")).isFalse();
        service.autoBan("198.51.100.71", "auth.lockout", PERSON, "score 30 over threshold");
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
        service.autoBan("198.51.100.200", "auth.lockout", PERSON, "score 40 over threshold");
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
        service.autoBan("198.51.100.90", "auth.lockout", PERSON, "reputation test reason");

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

        service.autoBan("192.0.2.10", "auth.lockout", PERSON, "budget test 1");
        service.autoBan("192.0.2.11", "auth.lockout", PERSON, "budget test 2");
        service.autoBan("192.0.2.12", "auth.lockout", PERSON, "budget test 3");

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

        service.autoBan("127.0.0.1", "auth.lockout", PERSON, "protected");
        service.autoBan("192.0.2.60", "auth.lockout", PERSON, "first completed ban");
        service.autoBan("192.0.2.61", "auth.lockout", PERSON, "over budget");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.60")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.61")).count()).isZero();
    }

    @Test
    void duplicateTargetsDoNotConsumeAnotherAutoBanSlot() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);

        service.autoBan("192.0.2.62", "auth.lockout", PERSON, "first");
        service.autoBan("192.0.2.62", "auth.lockout", PERSON, "duplicate");
        service.autoBan("192.0.2.63", "auth.lockout", PERSON, "second unique");
        service.autoBan("192.0.2.64", "auth.lockout", PERSON, "over budget");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.62")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.63")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.64")).count()).isZero();
    }

    @Test
    void ipv6RotationsInOneSlash64ConsumeOneAutoBanSlot() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);

        service.reputationBan("2001:db8:55:66::1", BanScope.WEB, PROGRAM, REPORTS_COUNT, "first address");
        service.reputationBan("2001:db8:55:66::ffff", BanScope.WEB, PROGRAM, REPORTS_COUNT, "same actor");
        service.reputationBan("192.0.2.65", BanScope.WEB, PROGRAM, REPORTS_COUNT, "second unique");
        service.reputationBan("192.0.2.66", BanScope.WEB, PROGRAM, REPORTS_COUNT, "over budget");

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("2001:db8:55:66::/64")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.65")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.66")).count()).isZero();
    }

    @Test
    void concurrentIpv6RotationsSerializeIntoOneCompletedSlot() throws Exception {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 2);
        BanService service = newService(false);
        int workers = 12;
        // Racers.values() fails with a rotation's own failure: every rotation completed.
        Racers.race("twelve concurrent IPv6 rotations", Duration.ofSeconds(30), workers, slot -> {
            service.reputationBan("2001:db8:77:88::" + Integer.toHexString(slot + 1), BanScope.WEB, PROGRAM,
                REPORTS_COUNT, "concurrent rotation");
            return null;
        }).values();

        service.reputationBan("192.0.2.71", BanScope.WEB, PROGRAM, REPORTS_COUNT, "second unique");
        service.reputationBan("192.0.2.72", BanScope.WEB, PROGRAM, REPORTS_COUNT, "over budget");
        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("2001:db8:77:88::/64")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.71")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.72")).count()).isZero();
    }

    @Test
    void nftFailureRollsBackTheRowAndDoesNotConsumeABudgetSlot() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 1);
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        NftService nft = new NftService((args, stdin) -> fail.get()
            ? new NftRunner.Result(1, "", "injected failure")
            : new NftRunner.Result(0, "", ""), () -> true);
        BanService service = new BanService(nft, Now::millis,
            (event, subject, message) -> notifications.add(event.token()));

        service.reputationBan("192.0.2.67", BanScope.WEB, PROGRAM, REPORTS_COUNT, "nft fails");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.67")).count()).isZero();

        fail.set(false);
        service.reputationBan("192.0.2.68", BanScope.WEB, PROGRAM, REPORTS_COUNT, "completed");
        service.reputationBan("192.0.2.69", BanScope.WEB, PROGRAM, REPORTS_COUNT, "over budget");
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.68")).count()).isEqualTo(1);
        assertThat(Models.get(BanModel.class).find()
            .where(BanModel.IP.eq("192.0.2.69")).count()).isZero();
    }

    @Test
    void manualBansAreNeverBudgetLimited() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 1);
        BanService service = newService(false);

        service.autoBan("192.0.2.20", "auth.lockout", PERSON, "budget consumed");
        service.autoBan("192.0.2.21", "auth.lockout", PERSON, "suppressed");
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

        service.autoBan("192.0.2.30", "auth.lockout", PERSON, "first window");
        now.addAndGet(3_599_999L);
        service.autoBan("192.0.2.31", "auth.lockout", PERSON, "second near boundary");
        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.30")).count()).isEqualTo(1);
        assertThat(bans.find().where(BanModel.IP.eq("192.0.2.31")).count()).isEqualTo(1);

        // Only the oldest slot expires at the hour boundary. A fixed window
        // would incorrectly allow both following bans in this millisecond.
        now.incrementAndGet();
        service.autoBan("192.0.2.32", "auth.lockout", PERSON, "oldest slot expired");
        service.autoBan("192.0.2.33", "auth.lockout", PERSON, "still over sliding budget");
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
        service.autoBan("192.0.2.40", "auth.lockout", PERSON, "budget notify 1");
        assertThat(notifications).isEmpty();

        // First exhaustion notifies once; repeats in the same window stay silent.
        service.autoBan("192.0.2.41", "auth.lockout", PERSON, "suppressed");
        service.autoBan("192.0.2.42", "auth.lockout", PERSON, "suppressed");
        service.autoBan("192.0.2.43", "auth.lockout", PERSON, "suppressed");
        assertThat(notifications).containsExactly("auto_ban_budget_exhausted");

        // A new window re-arms the notification.
        now.addAndGet(3_600_001L);
        service.autoBan("192.0.2.44", "auth.lockout", PERSON, "second window");
        assertThat(notifications).containsExactly("auto_ban_budget_exhausted");
        service.autoBan("192.0.2.45", "auth.lockout", PERSON, "suppressed again");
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
    void aPersonsLiftHoldsForADayAndForTheReputationAsLongAsReportsCount() {
        BanService service = newService(false);
        String ip = "192.0.2.70";

        // 1. After a person lifts the automatic ban, neither the scorer nor the reputation bans that address again.
        service.autoBan(ip, "proxy.probe", PROGRAM, "first");
        service.lift(service.blockingNow(ip).getFirst(), "Test Admin");
        service.autoBan(ip, "proxy.probe", PROGRAM, "scorer");
        service.reputationBan(ip, BanScope.WEB, PROGRAM, REPORTS_COUNT, "reputation");
        assertThat(service.blockingNow(ip)).as("step 1").isEmpty();

        // 2. A person's new ban works, and its own lift holds the same way.
        Row manual = service.createBan(ip, "again", BanModel.SOURCE_MANUAL, null, null);
        assertThat(service.isBanned(ip)).as("step 2: banned").isTrue();
        service.lift(manual, "Test Admin");
        service.reputationBan(ip, BanScope.WEB, PROGRAM, REPORTS_COUNT, "reputation");
        assertThat(service.blockingNow(ip)).as("step 2: lifted holds").isEmpty();

        // 3. A ban a person made and that ran out ends the hold: the next automatic ban is made.
        Row brief = service.createBan(ip, "brief", BanModel.SOURCE_MANUAL, null, Duration.ofHours(1));
        Models.get(BanModel.class).find().where(BanModel.ID.eq(brief.get(BanModel.ID)))
            .assign(BanModel.EXPIRES_AT, Now.instant().minusSeconds(1)).updateAll();
        service.deactivateExpired();
        service.reputationBan(ip, BanScope.WEB, PROGRAM, REPORTS_COUNT, "after");
        assertThat(service.blockingNow(ip)).as("step 3").singleElement()
            .satisfies(ban -> assertThat(ban.get(BanModel.REASON)).isEqualTo("after"));

        // 4. A lift over a day old holds off nothing this server sees anew, but still what the shared database counts.
        Row late = service.blockingNow(ip).getFirst();
        liftAgo(service, late, Duration.ofHours(25));
        service.reputationBan(ip, BanScope.WEB, PROGRAM, REPORTS_COUNT, "still counted");
        assertThat(service.blockingNow(ip)).as("step 4: the reports of before the lift").isEmpty();
        service.autoBan(ip, "proxy.probe", PROGRAM, "a day later");
        assertThat(service.blockingNow(ip)).as("step 4: new evidence").singleElement()
            .satisfies(ban -> assertThat(ban.get(BanModel.REASON)).startsWith("a day later"));

        // 5. It holds the reputation off for the 7 days its answer counts, and never less than a day.
        Row last = service.blockingNow(ip).getFirst();
        liftAgo(service, last, Duration.ofDays(7).minusHours(1));
        service.reputationBan(ip, BanScope.WEB, PROGRAM, REPORTS_COUNT, "still counted");
        assertThat(service.blockingNow(ip)).as("step 5: the seventh day").isEmpty();
        liftAgo(service, last, Duration.ofHours(23));
        service.reputationBan(ip, BanScope.WEB, PROGRAM, new BanService.Reports(Duration.ZERO, null), "no window told");
        assertThat(service.blockingNow(ip)).as("step 5: an answer without its window").isEmpty();
        liftAgo(service, last, Duration.ofDays(7).plusHours(1));
        service.reputationBan(ip, BanScope.WEB, PROGRAM, REPORTS_COUNT, "reported since");
        assertThat(service.blockingNow(ip)).as("step 5: past the window").singleElement()
            .satisfies(ban -> assertThat(ban.get(BanModel.REASON)).startsWith("reported since"));
    }

    /** Lifts a ban as a person who did so {@code ago}. */
    private static void liftAgo(BanService service, Row ban, Duration ago) {
        service.lift(ban, "Test Admin");
        Models.get(BanModel.class).find().where(BanModel.ID.eq(ban.get(BanModel.ID)))
            .assign(BanModel.LIFTED_AT, Now.instant().minus(ago)).updateAll();
    }

    /** How long an automatic ban lasts, by who may be behind it, and what a return within a year does to it. */
    @Test
    void anAutomaticBanLastsByWhoMayBeBehindItAndClimbsOnEveryReturn() {
        BanService service = newService(false);
        Duration start = Now.offset();
        try {
            // 1. What a person could have done: an hour, then a day, 30 days and a year.
            requireBanned(service, "192.0.2.80", PERSON, Duration.ofHours(1), "seen");
            pass(Duration.ofHours(1));
            assertThat(service.isBanned("192.0.2.80")).as("step 1: free after its hour, no sweep ran").isFalse();
            requireBanned(service, "192.0.2.80", PERSON, Duration.ofDays(1),
                "seen; the second ban of this address in a year");
            pass(Duration.ofDays(1));
            requireBanned(service, "192.0.2.80", PERSON, Duration.ofDays(30),
                "seen; the third ban of this address in a year");
            pass(Duration.ofDays(30));
            requireBanned(service, "192.0.2.80", PERSON, Duration.ofDays(365),
                "seen; ban number 4 of this address in a year");

            // 2. A program: 30 days, a year when it is back, and a year stays the top.
            requireBanned(service, "192.0.2.81", PROGRAM, Duration.ofDays(30), "seen");
            pass(Duration.ofDays(30));
            requireBanned(service, "192.0.2.81", PROGRAM, Duration.ofDays(365),
                "seen; the second ban of this address in a year");
            pass(Duration.ofDays(365));
            requireBanned(service, "192.0.2.81", PROGRAM, Duration.ofDays(365),
                "seen; the second ban of this address in a year");

            // 3. A ban that ended over a year ago is forgotten: the first length again.
            requireBanned(service, "192.0.2.82", PROGRAM, Duration.ofDays(30), "seen");
            pass(Duration.ofDays(30 + 365));
            requireBanned(service, "192.0.2.82", PROGRAM, Duration.ofDays(30), "seen");

            // 4. A ban a person lifted counts for nothing, and holds automatic ones off a day, not its own 30.
            requireBanned(service, "192.0.2.83", PROGRAM, Duration.ofDays(30), "seen");
            service.lift(service.blockingNow("192.0.2.83").getFirst(), "Test Admin");
            pass(Duration.ofHours(23));
            service.autoBan("192.0.2.83", "proxy.probe", PROGRAM, "too early");
            assertThat(service.blockingNow("192.0.2.83")).as("step 4: held off").isEmpty();
            pass(Duration.ofHours(2));
            requireBanned(service, "192.0.2.83", PROGRAM, Duration.ofDays(30), "seen");

            // 5. Another server's evidence never climbs: 30 days for a program's, a day for the rest, every time.
            for (int time = 0; time < 3; time++) {
                service.reputationBan("192.0.2.84", BanScope.WEB, PROGRAM, REPORTS_COUNT, "reported");
                requireLength(service, "192.0.2.84", Duration.ofDays(30));
                service.reputationBan("192.0.2.85", BanScope.WEB, PERSON, REPORTS_COUNT, "reported");
                requireLength(service, "192.0.2.85", Duration.ofDays(1));
                pass(Duration.ofDays(30));
            }
            // Nor is it an earlier ban of the address here: its own first one lasts as long as anybody's.
            requireBanned(service, "192.0.2.84", PERSON, Duration.ofHours(1), "seen");

            // 6. Bans from before the ladder stored no step: their number says how high the address stands, two of them
            //    a person's third length and fifteen the top; lifted ones, other servers' and those over SSH count for
            //    nothing at the sites.
            earlierWithoutAStep("192.0.2.88", 2, "auth.lockout", false);
            requireBanned(service, "192.0.2.88", PERSON, Duration.ofDays(30),
                "seen; the third ban of this address in a year");
            earlierWithoutAStep("192.0.2.89", 15, "ssh.password_failed", false);
            earlierWithoutAStep("192.0.2.89", 15, "proxy.probe", false);
            requireBanned(service, "192.0.2.89", PERSON, Duration.ofDays(365),
                "seen; ban number 16 of this address in a year");
            earlierWithoutAStep("192.0.2.79", 15, "proxy.probe", true);
            earlierWithoutAStep("192.0.2.79", 15, "reputation", false);
            requireBanned(service, "192.0.2.79", PERSON, Duration.ofHours(1), "seen");

            // 7. The lengths are settings, and one set shorter than the step before it never shortens a return.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_PERSON_HOURS, 2);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_TTL_HOURS, 12);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_REPEAT_DAYS, 90);
            requireBanned(service, "192.0.2.86", PROGRAM, Duration.ofHours(12), "seen");
            pass(Duration.ofHours(12));
            requireBanned(service, "192.0.2.86", PROGRAM, Duration.ofDays(90),
                "seen; the second ban of this address in a year");
            requireBanned(service, "192.0.2.87", PERSON, Duration.ofHours(2), "seen");
            pass(Duration.ofHours(2));
            requireLengthOfNext(service, "192.0.2.87", Duration.ofDays(1));
            requireLengthOfNext(service, "192.0.2.87", Duration.ofDays(1));
        } finally {
            Now.setOffset(start);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_PERSON_HOURS, 1);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_TTL_HOURS, 720);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_REPEAT_DAYS, 365);
        }
    }

    /** Automatic bans that ended yesterday and stored no step, as every one from before the ladder. */
    private static void earlierWithoutAStep(String ip, int times, String eventType, boolean lifted) {
        BanModel bans = Models.get(BanModel.class);
        for (int i = 0; i < times; i++) {
            Row row = bans.createEmptyRow();
            row.set(BanModel.IP, ip);
            row.set(BanModel.SOURCE, BanModel.SOURCE_AUTO);
            row.set(BanModel.EVENT_TYPE, eventType);
            row.set(BanModel.SCOPE, BanScope.WEB.token());
            row.set(BanModel.EXPIRES_AT, Now.instant().minus(Duration.ofDays(2)));
            row.set(BanModel.LIFTED_AT, lifted ? Now.instant().minus(Duration.ofDays(3)) : null);
            row.set(BanModel.ACTIVE, false);
            bans.save(row);
        }
    }

    private static void pass(Duration time) {
        Now.setOffset(Now.offset().plus(time).plusSeconds(1));
    }

    private static void requireBanned(BanService service, String ip, BanLadder.Suspect suspect, Duration length,
                                      String reason) {
        service.autoBan(ip, "proxy.probe", suspect, "seen");
        requireLength(service, ip, length);
        assertThat(service.blockingNow(ip).getFirst().get(BanModel.REASON)).as("why %s is banned", ip)
            .isEqualTo(reason);
        assertThat(service.isBanned(ip)).as("%s is refused", ip).isTrue();
    }

    private static void requireLengthOfNext(BanService service, String ip, Duration length) {
        service.autoBan(ip, "auth.site_login_failed", PERSON, "seen");
        requireLength(service, ip, length);
        pass(length);
    }

    private static void requireLength(BanService service, String ip, Duration length) {
        assertThat(service.blockingNow(ip)).as("the ban of %s", ip).singleElement().satisfies(ban ->
            assertThat(Duration.between(Now.instant(), ban.get(BanModel.EXPIRES_AT)))
                .as("how long %s is banned", ip).isBetween(length.minusSeconds(20), length));
    }

    /** Whom an automatic ban spares, and what it never spares: a sign-in is no way out for a guesser. */
    @Test
    void peopleWhoSignedInAreSparedWhatAPersonCouldHaveDone() throws Exception {
        List<String> asked = new ArrayList<>();
        BanService service = new BanService(new NftService((args, stdin) -> new NftRunner.Result(0, "", ""),
            () -> false), Now::millis, (event, subject, message) -> { }, Runnable::run, (address, house) -> {
                asked.add(address);
                return address.equals("192.0.2.92") || address.equals("2001:db8:92:1::");
            }, (banId, address, scope, alone, at) -> { });
        List<SecurityEvent> reported = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = reported::add;
        SecurityEvents.addSink(sink);
        Duration start = Now.offset();
        try {
            // 1. Somebody got into a site from here: forgetting a password bans nobody, over any address of the /64.
            KnownPeople.INSTANCE.signedInAtSite("192.0.2.90");
            KnownPeople.INSTANCE.signedInAtSite("2001:db8:90:1::5");
            KnownPeople.INSTANCE.awaitPendingWrites();
            service.autoBan("192.0.2.90", "auth.site_login_failed", PERSON, "forgot");
            service.autoBan("2001:db8:90:1::77", "auth.site_login_failed", PERSON, "forgot");
            assertThat(service.blockingNow("192.0.2.90")).as("step 1").isEmpty();
            assertThat(service.blockingNow("2001:db8:90:1::77")).as("step 1: its /64").isEmpty();
            assertThat(asked).as("step 1: nobody else was asked").isEmpty();
            assertThat(HohenheimViolations.textOf(ProtectedVisitors.knownRefusal("192.0.2.90", PERSON)))
                .as("step 1: said in words").startsWith("somebody signed in to a site or over SFTP from here, last on 20");

            // 2. What only a program does bans it all the same, and a person may ban it by hand.
            service.autoBan("192.0.2.90", "proxy.probe", PROGRAM, "scanned");
            requireLength(service, "192.0.2.90", Duration.ofDays(30));
            assertThat(service.createBan("2001:db8:90:1::77", "by hand", BanModel.SOURCE_MANUAL, null, null)
                .get(BanModel.ACTIVE)).as("step 2: by hand").isTrue();

            // 3. It is no address of this installation: limited, counted and told to no sshd as anybody else's.
            assertThat(ProtectedVisitors.protects("192.0.2.90")).as("step 3").isFalse();
            assertThat(ProtectedVisitors.ranges()).as("step 3").noneMatch(range -> range.startsWith("192.0.2.90"));

            // 4. A sign-in another server saw spares it the same, asked only where the answer can matter.
            service.autoBan("192.0.2.92", "auth.login_failed", PERSON, "forgot");
            service.autoBan("2001:db8:92:1::8", "auth.login_failed", PERSON, "forgot");
            assertThat(service.blockingNow("192.0.2.92")).as("step 4").isEmpty();
            assertThat(service.blockingNow("2001:db8:92:1::8")).as("step 4: asked by an address").isEmpty();
            service.autoBan("192.0.2.92", "proxy.probe", PROGRAM, "scanned");
            requireLength(service, "192.0.2.92", Duration.ofDays(30));
            assertThat(asked).as("step 4: never for a program").containsExactly("192.0.2.92", "2001:db8:92:1::");
            service.autoBan("192.0.2.93", "auth.login_failed", PERSON, "nobody knows it");
            requireLength(service, "192.0.2.93", Duration.ofHours(1));

            // 5. A ban over what only a program does is told to the other servers once, an IPv6 one by an address, one
            //    from SSH as such; what a person could have done and a ban over their own reports are not.
            service.autoBan("2001:db8:94:1::8", "proxy.probe", PROGRAM, "scanned");
            service.autoBan("2001:db8:94:1::9", "proxy.probe", PROGRAM, "scanned");
            service.reputationBan("192.0.2.95", BanScope.WEB, PROGRAM, REPORTS_COUNT, "reported");
            service.autoBan("192.0.2.96", SecurityEventTypes.SSH_INVALID_USER, PROGRAM, "tried names");
            requireLength(service, "192.0.2.96", Duration.ofDays(30));
            assertThat(reported).as("step 5").extracting(event -> event.type() + " " + event.remoteIp())
                .containsExactly("proxy.attacker_banned 192.0.2.90", "proxy.attacker_banned 192.0.2.92",
                    "proxy.attacker_banned 2001:db8:94:1::", "ssh.attacker_banned 192.0.2.96");

            // 6. A restart still knows them; 31 days later nobody does, and the row is gone.
            pass(Duration.ofDays(30));
            assertThat(KnownPeople.INSTANCE.daysOf("2001:db8:90:1::/64").site()).as("step 6: the 30th day").isNotNull();
            pass(Duration.ofDays(1));
            assertThat(KnownPeople.INSTANCE.daysOf("2001:db8:90:1::/64")).as("step 6").isEqualTo(KnownPeople.Days.NONE);
            KnownPeople.INSTANCE.forget();
            assertThat(Models.get(KnownAddressModel.class).find().where(KnownAddressModel.ADDRESS.in(
                List.of("192.0.2.90", "2001:db8:90:1::/64"))).count()).as("step 6: no row").isZero();
        } finally {
            Now.setOffset(start);
            SecurityEvents.removeSink(sink);
        }
    }

    /** Tens of thousands of bans: one more costs what the first did, and the kernel gets them by the thousand. */
    @Test
    void fiftyThousandBansCostOneMoreNothing() throws Exception {
        List<Integer> calls = new ArrayList<>();
        List<Integer> taken = new ArrayList<>();
        NftService nft = new NftService((args, stdin) -> {
            boolean refused = stdin != null && stdin.contains("100.0.7.7 ");
            if (stdin != null) {
                int bans = NftCommands.of(args, stdin).size();
                calls.add(bans);
                taken.add(refused ? 0 : bans);
            }
            return new NftRunner.Result(refused ? 1 : 0, "", "refused");
        }, () -> true);
        BanService service = new BanService(nft, Now::millis, (event, subject, message) -> { });
        SqlDatasource source = (SqlDatasource) Models.get(BanModel.class).getResolvedDatasource();
        try (ManyBans many = ManyBans.inForce()) {
            // 1. Start-up reads them once.
            service.refreshCache();
            assertThat(service.isBanned(ManyBans.LAST)).as("step 1: the last one").isTrue();

            // 2. One more ban and its lift read a handful of rows.
            DatasourceProbe.Statements one = DatasourceProbe.on(source).statementsOf(() -> {
                service.autoBan("192.0.2.98", "proxy.probe", PROGRAM, "seen");
                service.lift(service.blockingNow("192.0.2.98").getFirst(), "Test Admin");
            });
            assertThat(one.rowsRead()).as("step 2: rows read").isLessThan(20);

            // 3. The kernel gets them a thousand a call, and the one it refuses keeps no other out.
            calls.clear();
            taken.clear();
            assertThat(service.reconcileKernel()).as("step 3: in step so far").isFalse();
            service.resyncNftables();
            assertThat(calls.stream().filter(bans -> bans == 1_000).count()).as("step 3: whole calls")
                .isEqualTo(ManyBans.COUNT / 1_000);
            assertThat(calls).as("step 3: the refused one found by halving").hasSizeLessThan(80);
            assertThat(taken.stream().mapToInt(Integer::intValue).sum()).as("step 3: every other ban is in the kernel")
                .isEqualTo(service.listActive().size() - 1);
            assertThat(service.reconcileKernel()).as("step 3: the kernel lacks one, tried again").isTrue();
        }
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
     * What a person may have done is refused where it was seen, what only a program does everywhere: a ban in one place
     * never stands in for the other, one over everything stands in for both, and lifting that one frees the address.
     */
    @Test
    void aPersonsMistakeStaysWhereItWasMadeAndAProgramIsRefusedEverything() {
        BanService service = newService(true);
        String ip = "198.51.100.120";
        String table = NftService.table();

        // 1. Passwords forgotten at a site and at SSH are two bans, each in its own kernel set; no UDP is closed.
        service.autoBan(ip, "auth.site_login_failed", PERSON, "forgot");
        service.autoBan(ip, SecurityEventTypes.SSH_PASSWORD_FAILED, PERSON, "forgot");
        assertThat(scopes(service, ip)).as("step 1").containsExactlyInAnyOrder(BanScope.WEB, BanScope.SSH);
        assertThat(String.join("\n", nftCommands)).as("step 1: the kernel").contains(" banned_v4 { " + ip)
            .contains(" banned_ssh_v4 { " + ip).doesNotContain("banned_all_v4 {");
        assertThat(service.isBannedFromEverything(ip)).as("step 1").isFalse();

        // 2. Then it does what only a program does, at SSH: everything is refused, once whatever it does next.
        service.autoBan(ip, SecurityEventTypes.SSH_INVALID_USER, PROGRAM, "tried names");
        service.autoBan(ip, "proxy.probe", PROGRAM, "scanned");
        service.autoBan(ip, "auth.site_login_failed", PERSON, "again");
        assertThat(scopes(service, ip)).as("step 2")
            .containsExactlyInAnyOrder(BanScope.WEB, BanScope.SSH, BanScope.EVERYTHING);
        assertThat(nftCommands).as("step 2: the kernel").anyMatch(command ->
            command.startsWith("add element inet " + table + " banned_all_v4 { " + ip + " timeout "));
        assertThat(service.isBannedFromEverything(ip)).as("step 2").isTrue();

        // 3. A narrower ban lifted changes nothing; the one over everything lifted ends every ban of the address.
        service.lift(inScope(service, ip, BanScope.WEB), "test");
        assertThat(service.isBanned(ip)).as("step 3: still refused").isTrue();
        nftCommands.clear();
        service.lift(inScope(service, ip, BanScope.EVERYTHING), "test");
        assertThat(service.blockingNow(ip)).as("step 3").isEmpty();
        assertThat(nftCommands).as("step 3: the kernel").containsExactlyInAnyOrder(
            "delete element inet " + table + " banned_all_v4 { " + ip + " }",
            "delete element inet " + table + " banned_ssh_v4 { " + ip + " }");

        // 4. The lift holds off both places; one about the sites alone leaves an attack on SSH to be banned.
        service.autoBan(ip, "proxy.probe", PROGRAM, "scanned");
        service.autoBan(ip, SecurityEventTypes.SSH_INVALID_USER, PROGRAM, "tried names");
        assertThat(service.blockingNow(ip)).as("step 4: held off").isEmpty();
        String other = "198.51.100.121";
        service.autoBan(other, "auth.site_login_failed", PERSON, "forgot");
        service.lift(inScope(service, other, BanScope.WEB), "test");
        service.autoBan(other, "proxy.probe", PROGRAM, "scanned");
        assertThat(service.blockingNow(other)).as("step 4: a lift about the sites").isEmpty();
        service.autoBan(other, SecurityEventTypes.SSH_INVALID_USER, PROGRAM, "tried names");
        assertThat(scopes(service, other)).as("step 4: over SSH").containsExactly(BanScope.EVERYTHING);

        // 5. A person narrows it: one ban is left, and the wider kernel element goes after the new one stands.
        nftCommands.clear();
        service.banAgain(other, "sites only", BanModel.SOURCE_MANUAL, BanScope.WEB, null, "test");
        assertThat(scopes(service, other)).as("step 5").containsExactly(BanScope.WEB);
        assertThat(nftCommands).as("step 5: the kernel").containsExactly(
            "add element inet " + table + " banned_v4 { " + other + " }",
            "delete element inet " + table + " banned_all_v4 { " + other + " }");
    }

    /**
     * A ban stores what it was decided from, so it is decided again through the same place once more is known: one a
     * program earned becomes a person's, its kernel element with it, and one whose shorter length is over runs out.
     */
    @Test
    void aBanInForceIsJudgedAgainOverWhatIsLearnedLater() {
        BanService service = newService(true);
        String ip = "198.51.100.140";
        String table = NftService.table();
        Duration start = Now.offset();
        try {
            // 1. Banned over another server's verdict, for everything and thirty days.
            service.verdictBan(ip, BanScope.SSH, REPORTS_COUNT, "a verdict");
            Row ban = service.blockingNow(ip).getFirst();
            assertThat(List.of(ban.get(BanModel.SCOPE), ban.get(BanModel.SUSPECT), ban.get(BanModel.SEEN_AT)))
                .as("step 1").containsExactly("everything", "program", "ssh");

            // 2. Judged as perhaps a person's at the sites: those alone, for the day such a ban lasts from its making.
            nftCommands.clear();
            service.judgeAgain(ban, PERSON, BanScope.WEB);
            Row narrowed = service.blockingNow(ip).getFirst();
            assertThat(List.of(narrowed.get(BanModel.SCOPE), narrowed.get(BanModel.SUSPECT),
                narrowed.get(BanModel.SEEN_AT))).as("step 2").containsExactly("web", "person", "web");
            assertThat(Duration.between(narrowed.get(BanModel.CREATED_AT), narrowed.get(BanModel.EXPIRES_AT)))
                .as("step 2").isEqualTo(Duration.ofDays(1));
            assertThat(nftCommands).as("step 2: the kernel").hasSize(2)
                .anyMatch(command -> command.startsWith("add element inet " + table + " banned_v4 { " + ip))
                .contains("delete element inet " + table + " banned_all_v4 { " + ip + " }");
            assertThat(service.isBanned(ip)).as("step 2").isTrue();
            assertThat(service.isBannedFromEverything(ip)).as("step 2").isFalse();

            // 3. Judged the other way it is over everything again; three days on, a person's day is over.
            service.judgeAgain(narrowed, PROGRAM, BanScope.SSH);
            assertThat(scopes(service, ip)).as("step 3").containsExactly(BanScope.EVERYTHING);
            pass(Duration.ofDays(3));
            service.judgeAgain(ban, PERSON, BanScope.WEB);
            assertThat(service.blockingNow(ip)).as("step 3: run out").isEmpty();
            assertThat(service.isBanned(ip)).as("step 3").isFalse();

            // 4. A ban by hand stands as the person made it.
            Row byHand = service.createBan("198.51.100.141", "by hand", BanModel.SOURCE_MANUAL, null,
                BanScope.EVERYTHING, null);
            service.judgeAgain(byHand, PERSON, BanScope.WEB);
            assertThat(scopes(service, "198.51.100.141")).as("step 4").containsExactly(BanScope.EVERYTHING);
        } finally {
            Now.setOffset(start);
        }
    }

    /** While nobody has said yet who comes through an address, a ban closes one place; the sweep settles the rest. */
    @Test
    void anAddressNobodyToldOfYetIsRefusedOnePlaceUntilItIsTold() {
        Map<String, AddressUse> uses = new HashMap<>();
        AddressUses told = new AddressUses() {
            @Override
            public AddressUse known(String address) {
                return null;
            }

            @Override
            public AddressUse ask(String address) {
                // Null ends a sweep's asking, so it is said of the named ones alone.
                return uses.getOrDefault(address, AddressUse.ONE_VISITOR);
            }

            @Override
            public boolean isConnected() {
                return true;
            }
        };
        BanService service = new BanService(new NftService((args, stdin) -> new NftRunner.Result(0, "", ""),
            () -> true), Now::millis, (event, subject, message) -> { }, Runnable::run, (address, house) -> false,
            (banId, address, scope, alone, at) -> { }, told);
        String exit = "198.51.100.170";
        String one = "198.51.100.171";

        uses.put(exit, null);
        uses.put(one, null);
        // 1. Right after a start: the websites alone, never everything.
        service.autoBan(exit, "proxy.probe", PROGRAM, "probed");
        service.autoBan(one, "proxy.probe", PROGRAM, "probed");
        assertThat(scopes(service, exit)).as("step 1: the exit").containsExactly(BanScope.WEB);
        assertThat(scopes(service, one)).as("step 1: the visitor").containsExactly(BanScope.WEB);

        // 2. Told: the exit stays at the websites, the one visitor's ban becomes what a program earns.
        uses.put(exit, AddressUse.SHARED_EXIT);
        uses.put(one, AddressUse.ONE_VISITOR);
        service.learnUses();
        assertThat(scopes(service, exit)).as("step 2: the exit").containsExactly(BanScope.WEB);
        assertThat(scopes(service, one)).as("step 2: the visitor").containsExactly(BanScope.EVERYTHING);
    }

    /**
     * An address many people come through is refused one place alone, for an hour and a day when it comes back, whoever
     * banned it; what was reported before its last ban ended bans nobody again.
     */
    @Test
    void anAddressManyPeopleShareIsBannedBrieflyAndFromOnePlace() {
        Map<String, AddressUse> uses = new HashMap<>();
        AddressUses told = new AddressUses() {
            @Override
            public AddressUse known(String address) {
                return uses.get(address) == AddressUse.DELIVERY_NETWORK ? AddressUse.DELIVERY_NETWORK : null;
            }

            @Override
            public AddressUse ask(String address) {
                // Null is "nobody can say yet", which ends a sweep's asking, so it is said of the named ones alone.
                return uses.getOrDefault(address, AddressUse.ONE_VISITOR);
            }
        };
        BanService service = new BanService(new NftService((args, stdin) -> {
            nftCommands.addAll(NftCommands.of(args, stdin));
            return new NftRunner.Result(0, "", "");
        }, () -> true), Now::millis, (event, subject, message) -> { }, Runnable::run, (address, house) -> false,
            (banId, address, scope, alone, at) -> { }, told);
        String table = NftService.table();
        String exit = "198.51.100.150";
        String late = "198.51.100.151";
        String edge = "198.51.100.152";
        uses.put(exit, AddressUse.SHARED_EXIT);
        uses.put(edge, AddressUse.DELIVERY_NETWORK);
        uses.put(late, null);
        Duration start = Now.offset();
        try {
            // 1. Over what only a program does: an hour, the sites alone, and the ban says why.
            service.autoBan(exit, "proxy.probe", PROGRAM, "probed");
            Row first = service.blockingNow(exit).getFirst();
            assertThat(scopes(service, exit)).as("step 1").containsExactly(BanScope.WEB);
            assertThat(lengthOf(first)).as("step 1").isEqualTo(Duration.ofHours(1));
            assertThat(first.get(BanModel.REASON)).as("step 1").startsWith("probed. ").contains("Many people share");

            // 2. Two hours on, what was reported before that ban ended bans nobody; something newer does, for a day from
            // the moment it was seen.
            pass(Duration.ofHours(2));
            Instant answered = Now.instant().minus(Duration.ofMinutes(90));
            service.reputationBan(exit, BanScope.WEB, PROGRAM, new BanService.Reports(Duration.ofDays(7), answered), "old");
            assertThat(service.blockingNow(exit)).as("step 2: answered already").isEmpty();
            Instant newer = Now.instant().minus(Duration.ofMinutes(30));
            service.verdictBan(exit, BanScope.WEB, new BanService.Reports(Duration.ofDays(7), newer), "a verdict");
            assertThat(scopes(service, exit)).as("step 2").containsExactly(BanScope.WEB);
            assertThat(lengthOf(service.blockingNow(exit).getFirst())).as("step 2: a day from when it was seen")
                .isBetween(Duration.ofMinutes(23 * 60 + 29), Duration.ofMinutes(23 * 60 + 30));

            // 3. A login guessed from there closes SSH alone.
            service.autoBan(exit, "ssh.invalid_user", PROGRAM, "guessed");
            assertThat(scopes(service, exit)).as("step 3").containsExactlyInAnyOrder(BanScope.WEB, BanScope.SSH);

            // 4. Learned after the ban: over everything first, then the sites alone, in the kernel too.
            service.autoBan(late, "proxy.probe", PROGRAM, "probed");
            assertThat(scopes(service, late)).as("step 4").containsExactly(BanScope.EVERYTHING);
            service.learnUses();
            assertThat(scopes(service, late)).as("step 4: nobody can say yet").containsExactly(BanScope.EVERYTHING);
            uses.put(late, AddressUse.SHARED_EXIT);
            nftCommands.clear();
            service.learnUses();
            Row narrowed = service.blockingNow(late).getFirst();
            assertThat(scopes(service, late)).as("step 4").containsExactly(BanScope.WEB);
            assertThat(lengthOf(narrowed)).as("step 4").isEqualTo(Duration.ofHours(1));
            assertThat(narrowed.get(BanModel.REASON)).as("step 4").contains("Many people share");
            assertThat(nftCommands).as("step 4: the kernel")
                .anyMatch(command -> command.startsWith("add element inet " + table + " banned_v4 { " + late))
                .contains("delete element inet " + table + " banned_all_v4 { " + late + " }");

            // 5. A delivery network's server is never refused everything, by hand neither.
            service.autoBan(edge, "proxy.probe", PROGRAM, "probed");
            assertThat(scopes(service, edge)).as("step 5").containsExactly(BanScope.WEB);
            assertThatThrownBy(() -> service.banAgain(edge, "by hand", BanModel.SOURCE_MANUAL, BanScope.EVERYTHING, null,
                "test")).as("step 5: by hand").isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("delivery network");

            // 6. Banned from everything by a version that did not know them: at the start the kernel never gets such a
            // ban, that of whoever else is one stays, and the program's own list knows them before any download.
            String old = "198.51.100.153";
            String plain = "198.51.100.154";
            uses.put(old, null);
            service.autoBan(old, "proxy.probe", PROGRAM, "probed");
            service.autoBan(plain, "proxy.probe", PROGRAM, "probed");
            assertThat(scopes(service, old)).as("step 6: before").containsExactly(BanScope.EVERYTHING);
            uses.put(old, AddressUse.DELIVERY_NETWORK);
            nftCommands.clear();
            service.enforcementChanged();
            assertThat(scopes(service, old)).as("step 6").containsExactly(BanScope.WEB);
            assertThat(nftCommands).as("step 6: the kernel")
                .anyMatch(command -> command.contains(" banned_v4 { " + old))
                .noneMatch(command -> command.contains(" banned_all_v4 { " + old))
                .anyMatch(command -> command.contains(" banned_all_v4 { " + plain));
            assertThat(AddressUses.PUBLISHED.known("104.16.1.1")).as("step 6: Cloudflare")
                .isEqualTo(AddressUse.DELIVERY_NETWORK);
            assertThat(AddressUses.PUBLISHED.known(plain)).as("step 6: a stranger").isNull();
        } finally {
            Now.setOffset(start);
        }
    }

    /** @return how long a ban lasts, to the second: its end is reckoned a moment before the row is stamped */
    static Duration lengthOf(Row ban) {
        return Duration.ofSeconds(Math.round(Duration.between(ban.get(BanModel.CREATED_AT),
            ban.get(BanModel.EXPIRES_AT)).toMillis() / 1000.0));
    }

    private static List<BanScope> scopes(BanService service, String ip) {
        return service.blockingNow(ip).stream().map(ban -> BanScope.fromToken(ban.get(BanModel.SCOPE))).toList();
    }

    private static Row inScope(BanService service, String ip, BanScope scope) {
        return service.blockingNow(ip).stream()
            .filter(ban -> scope.token().equals(ban.get(BanModel.SCOPE))).findFirst().orElseThrow();
    }

    /**
     * Every rail holds for a ban over everything, by hand and automatic, and an address that became protected after its
     * ban leaves the kernel and the proxy at once and stays out of a resync until it is no longer protected.
     */
    @Test
    void nobodyThisServerNeedsIsRefusedEverythingAlsoWhenProtectedAfterwards() throws Exception {
        BanService service = newService(true);
        String ip = "198.51.100.133";
        Path resolver = Files.writeString(Files.createTempFile("resolv", ".conf"),
            "# nameserver 198.51.100.132\nnameserver 198.51.100.131\nnameserver 2001:db8:131:1::53\n");
        NeededServers.INSTANCE.readFrom(List.of(resolver));
        try {
            // 1. This host, local networks, link-local ones and a carrier's own, IPv4 and IPv6.
            for (String local : List.of("127.0.0.1", "10.0.0.1", "172.17.0.1", "192.168.1.1", "169.254.1.1",
                    "100.64.0.1", "::1", "fe80::1", "fd00::1")) {
                assertThatThrownBy(() -> service.createBan(local, "by hand", BanModel.SOURCE_MANUAL, null,
                    BanScope.EVERYTHING, null)).as("step 1: " + local).isInstanceOf(IllegalArgumentException.class);
                service.autoBan(local, "proxy.probe", PROGRAM, "scanned");
                assertThat(service.blockingNow(local)).as("step 1: " + local).isEmpty();
            }

            //    And the name servers this host asks, which nobody named.
            ProtectedVisitors.resolveNames();
            for (String needed : List.of("198.51.100.131", "2001:db8:131:1::53")) {
                service.autoBan(needed, "proxy.probe", PROGRAM, "scanned");
                assertThat(service.blockingNow(needed)).as("step 1: " + needed).isEmpty();
            }
            assertThat(ProtectedVisitors.protects("198.51.100.132")).as("step 1: a comment").isFalse();
            assertThat(ProtectedVisitors.protects("2001:db8:131:1::9")).as("step 1: beside a name server").isFalse();

            // 2. Banned from everything first and named as one's own later: free at the proxy and out of the kernel.
            service.autoBan(ip, "proxy.probe", PROGRAM, "scanned");
            service.resyncNftables();
            assertThat(nftCommands).as("step 2").anyMatch(command -> command.contains("banned_all_v4 { " + ip));
            assertThat(service.reconcileKernel()).as("step 2: nothing changed").isFalse();
            nftCommands.clear();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of(ip));
            assertThat(service.isBanned(ip)).as("step 2: at once").isFalse();
            assertThat(service.reconcileKernel()).as("step 2: the kernel follows").isTrue();
            assertThat(nftCommands).as("step 2: emptied").contains("flush set inet " + NftService.table()
                + " banned_all_v4").noneMatch(command -> command.contains(ip));
            assertThat(service.reconcileKernel()).as("step 2: once").isFalse();

            // 3. Off the list again, its stored ban is in force again.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
            assertThat(service.reconcileKernel()).as("step 3").isTrue();
            assertThat(nftCommands).as("step 3").anyMatch(command -> command.contains("banned_all_v4 { " + ip));
            assertThat(service.isBanned(ip)).as("step 3").isTrue();
        } finally {
            NeededServers.INSTANCE.readFrom(null);
            NeverBanHostnames.INSTANCE.resetForTests();
            NeededServers.INSTANCE.refresh();
            Files.delete(resolver);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        }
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
                    service.autoBan(slowTarget, "auth.lockout", PERSON, "score 30 over threshold")))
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
     * The protected-address classification is protoblast's AddressScope: the shared 100.64/10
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
