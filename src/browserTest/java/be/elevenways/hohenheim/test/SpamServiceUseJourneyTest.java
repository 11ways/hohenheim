package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.MachineName;
import be.elevenways.hohenheim.server.cms.SpamserviceChoicePage;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.KnownCountries;
import be.elevenways.hohenheim.server.security.KnownPeople;
import be.elevenways.hohenheim.server.security.SharedReports;
import be.elevenways.hohenheim.server.security.ThreatScorer;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.spamservice.SpamserviceJarHook;
import be.elevenways.hohenheim.server.spamservice.SpamserviceTemplateSeeder;
import be.elevenways.hohenheim.server.task.SecuritySweep;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelCluster;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelNav;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.seed.Seeds;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.server.setting.ServerSettings;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.BoundingBox;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The spam service a Hohenheim uses (board FO138), walked by an administrator through the screens and the tools: none
 * set, one at an address refused for a bad key and then accepted, the one that stopped answering, its own app put
 * online and used, each switch and stop with its line, the takeover of the data the child process left, and what its
 * own app keeps when its container is replaced; the key in no answer, read or page.
 *
 * AIDEV-NOTE: the own app runs on the hermetic FakeDockerDaemon with its folders on FakeHostVolumes; the spam service
 * itself is FakeSpamservice, which answers at its address and, standing in for the own app, at the app's loopback
 * address with the app's own key. The child's data folder is read through {@link SpamserviceJarHook#CHILD_FILES}, the
 * host's part, so a folder Hohenheim may not read is a refusal the test plays.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class SpamServiceUseJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Paths.get("build", "spam-service-screens");

    private static FakeDockerDaemon daemon;
    private static HostFixtures.LocalHostState localBefore;
    private static final List<Integer> APPS = new ArrayList<>();
    private static SpamserviceJarHook.ChildFiles childFilesBefore;

    @BeforeAll
    static void putTheHostInPlace() throws Exception {
        daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installContainerKind();
        FakeHostVolumes.install();
        childFilesBefore = SpamserviceJarHook.CHILD_FILES.installed();
        localBefore = HostFixtures.captureLocal();
        HostFixtures.admitLocal();
        HostFixtures.giveVolumeQuota(HostModel.localHostId());
        Seeds.run(Datasources.getDefault(), new SpamserviceTemplateSeeder());
        FakeSpamservice.forget();
    }

    @AfterAll
    static void cleanUp() throws Exception {
        try {
            FakeSpamservice.forget();
            for (int id : APPS) {
                PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
                InstanceRowCleanup.delete(id);
            }
            // Only the file step 8 wrote goes: the folders may hold what another run of this host left.
            Files.deleteIfExists(childData().resolve("spamservice.db"));
        } finally {
            APPS.clear();
            SpamserviceJarHook.CHILD_FILES.restoreInstalled(childFilesBefore);
            localBefore.restore();
            FakeDockerDaemon.restore();
            FakeHostVolumes.uninstall();
            daemon.close();
        }
    }

    @Test
    void anAdministratorChoosesTheSpamServiceThisHohenheimUses(TestReporter reporter) throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        AccessContext operator = TenantConduits.operator();
        page.setViewportSize(1440, 900);
        // Without its fragment: a navigation to the address the page already shows, fragment and all, would only
        // scroll, never draw the page again.
        String settings = SpamserviceChoicePage.settingsAddress("admin").replaceFirst("#.*$", "");

        // 1. None set: Access has no Abuse protection tab and its address, like an old link to a spam list or to the
        //    reputation page, opens Settings, Abuse protection; Blocked addresses says nobody is blocked for reputation
        //    and links to the choice; the spam service's own settings draw nothing; its test is refused, and a read of
        //    the section says none is set.
        assertThat(accessTabs(operator)).as("step 1: no Abuse protection tab").doesNotContain(HohenheimSlugs.SPAMSERVICE);
        HttpResponse<String> door = adminGet("/admin/" + HohenheimSlugs.SPAMSERVICE);
        assertThat(door.statusCode()).as("step 1: its address leads elsewhere").isEqualTo(302);
        assertThat(door.headers().firstValue("Location").orElse("")).as("step 1: to the choice in Settings")
            .contains("/admin/settings").contains("setting-spamservice---part");
        assertThat(adminGet("/admin/bans").body()).as("step 1: Blocked addresses says why and where")
            .contains("No spam service is set, so nobody is blocked for reputation.")
            .contains("Set one in Settings, Abuse protection.").contains("setting-spamservice---part");
        for (String old : List.of(HohenheimSlugs.SPAMSERVICE_WORDS, HohenheimSlugs.SPAMSERVICE_REPUTATION)) {
            HttpResponse<String> opened = adminGet("/admin/" + old);
            assertThat(opened.statusCode()).as("step 1: an old link to /admin/" + old + " leads elsewhere")
                .isEqualTo(302);
            assertThat(opened.headers().firstValue("Location").orElse(""))
                .as("step 1: /admin/" + old + " opens Settings, Abuse protection")
                .contains("/admin/settings").contains("setting-spamservice---part");
        }
        navigateToApp(settings);
        waitForHydration();
        assertThat(page.locator("[data-hh-spam-choice] pl-choice-card").count()).as("step 1: the one choice of two")
            .isEqualTo(2);
        assertThat(page.content()).as("step 1: the spam service's own settings draw nothing, not even why")
            .doesNotContain("No spam service is set");
        shoot(reporter, "01-settings-none-set-1440", PART);
        McpHttpSession.Answer untested = admin.call("spam_service_test", Map.of());
        assertThat(untested.error()).as("step 1: " + untested.text()).isTrue();
        assertThat(untested.text()).as("step 1: refused in the screen's words").contains("No spam service is set");
        assertThat(admin.call("settings_read", Map.of("section", "spam")).text())
            .as("step 1: the read opens with the state").contains("No spam service is set");

        KnownCountries.nothing();
        try (FakeSpamservice remote = FakeSpamservice.serving(Map.of("/v1/countries", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        }))) {
            String host = URI.create(remote.address()).getHost();

            // 2. At an address with a key it refuses: Save is refused in its words and nothing is stored, by the
            //    tool and on the screen, which says it once and keeps the choice and the typed address, never the key.
            McpHttpSession.Answer refused = admin.call("spam_service_set", Map.of("use", "address",
                "address", remote.address(), "key", "wrong-spam-key"));
            assertThat(refused.error()).as("step 2: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 2: the refusal's words").contains("answers but refuses this key")
                .doesNotContain("wrong-spam-key");
            assertThat(SpamserviceInstallationModel.useOf(installation())).as("step 2: nothing stored").isNull();
            navigateToApp(settings);
            waitForHydration();
            page.locator("[data-hh-spam-choice] pl-choice-card[data-value='address'] button").click();
            waitForReactiveIdle();
            page.locator("[data-hh-spam-address] input").fill(remote.address());
            assertThat(page.locator("[data-hh-spam-key] input").getAttribute("type"))
                .as("step 1: no password control, which a browser fills with Hohenheim's own").isNotEqualTo("password");
            page.locator("[data-hh-spam-key] input").fill("wrong-spam-key");
            page.locator("[data-hh-spam-save]").click();
            page.locator("[data-hh-spam-refusal]").waitFor();
            assertThat(page.locator("[data-hh-spam-refusal]").innerText()).as("step 2: the screen says why")
                .contains("answers but refuses this key");
            assertThat(page.locator("[data-hh-spam-refusal]").count()).as("step 2: once").isEqualTo(1);
            assertThat(page.locator("[data-hh-spam-answer]").count()).as("step 2: no second answer beside it")
                .isZero();
            assertThat(page.locator("[data-hh-spam-address] input").inputValue())
                .as("step 2: the choice and the typed address kept").isEqualTo(remote.address());
            assertThat(page.locator("[data-hh-spam-key] input").inputValue()).as("step 2: the key never")
                .isEmpty();
            shoot(reporter, "02-settings-refused-save-1440", PART);
            assertThat(SpamserviceInstallationModel.useOf(installation())).as("step 2: still nothing stored").isNull();

            // 3. With the key it accepts: set, tested and connected; the key is in no answer, read, page or activity
            //    line; Abuse protection is a tab again and its front door links every spam page; the settings page
            //    draws the spam service's own settings under their heading, read from it; a read of the section
            //    opens with the state, before the build line; a key it refuses later is said with when it last
            //    accepted it. The countries of visitors, which no round could read before, are asked for at once.
            McpHttpSession.Answer set = admin.call("spam_service_set", Map.of("use", "address",
                "address", remote.address(), "key", FakeSpamservice.KEY));
            assertThat(set.error()).as("step 3: " + set.text()).isFalse();
            assertThat(set.text()).as("step 3: the answer")
                .contains("Set: this Hohenheim uses the spam service at " + host + ". It answers and accepts the key.")
                .doesNotContain(FakeSpamservice.KEY);
            Row stored = installation();
            assertThat(SpamserviceInstallationModel.useOf(stored)).as("step 3: stored").isEqualTo(SpamserviceUse.ADDRESS);
            assertThat((Object) stored.get(SpamserviceInstallationModel.KEY_SET_AT)).as("step 3: when its key was set")
                .isNotNull();
            SpamserviceConnection.get().reconnect().join();
            assertThat(SpamserviceConnection.get().client()).as("step 3: connected").isNotNull();
            Poll.until("the countries are asked for", Duration.ofSeconds(5), Duration.ofMillis(10),
                () -> remote.received().stream().anyMatch(sent -> sent.contains("/v1/countries")));
            assertThat(admin.call("spam_service_test", Map.of()).text()).as("step 3: the test's answer")
                .contains(host + " answers and accepts the key.");
            String read = admin.call("settings_read", Map.of("section", "spam")).text();
            assertThat(read).as("step 3: the read opens with the state")
                .contains("Spam service: the one at " + host).contains("last answered:").contains("Build: ")
                .doesNotContain(FakeSpamservice.KEY);
            assertThat(read.indexOf("Spam service: the one at")).as("step 3: the state before the build line")
                .isLessThan(read.indexOf("Build: "));
            assertThat(adminGet("/admin/activity").body()).as("step 3: no activity line names the key")
                .doesNotContain(FakeSpamservice.KEY);
            assertThat(accessTabs(operator)).as("step 3: the tab is back").contains(HohenheimSlugs.SPAMSERVICE);
            String front = adminGet("/admin/" + HohenheimSlugs.SPAMSERVICE).body();
            for (String slug : List.of(HohenheimSlugs.SPAMSERVICE_CLIENTS, HohenheimSlugs.SPAMSERVICE_SAMPLES,
                    HohenheimSlugs.SPAMSERVICE_SECURITY_EVENTS, HohenheimSlugs.SPAMSERVICE_WORDS,
                    HohenheimSlugs.SPAMSERVICE_REPUTATION)) {
                assertThat(front).as("step 3: the front door links /admin/" + slug).contains("/admin/" + slug);
            }
            navigateToApp(settings);
            waitForHydration();
            assertThat(page.locator("[data-hh-spam-state]").count()).as("step 3: the state and its uses").isEqualTo(1);
            assertThat(page.content()).as("step 3: the key on no page").doesNotContain(FakeSpamservice.KEY);
            assertThat(page.locator("#" + SettingsPage.partSettingsAnchor("spamservice")).innerText())
                .as("step 3: its own settings under their heading, read from it")
                .contains("The spam service's own settings").contains("Read from " + host + " on ");
            shoot(reporter, "03-settings-at-an-address-1440", PART);
            remote.refusesEveryKey();
            McpHttpSession.Answer refusedKey = admin.call("spam_service_test", Map.of());
            assertThat(refusedKey.error()).as("step 3: " + refusedKey.text()).isTrue();
            assertThat(refusedKey.text()).as("step 3: a refused key, said with when it was last accepted")
                .contains(host + " answers but refuses this key.").contains("It last accepted it on ");

            // 4. It stops answering: Abuse protection says the one statement, naming it, how long ago it last
            //    answered and why in words, with Test and the way to its settings on one line; a spam list draws it
            //    alone under the tab's title, no table and no create.
            remote.stopAnswering();
            SpamserviceConnection.get().reconnect().join();
            assertThat(SpamserviceConnection.get().snapshot().notAnswering()).as("step 4: not answering").isTrue();
            navigateToApp("/admin/" + HohenheimSlugs.SPAMSERVICE);
            waitForHydration();
            assertThat(page.locator("[data-hh-spam-not-answering]").innerText()).as("step 4: the statement")
                .contains("The spam service does not answer").contains(host + " last answered")
                .contains(": connection refused.").contains("Until it answers nobody is blocked for reputation")
                .doesNotContain("/v1/").doesNotContain("0:00").doesNotContain("Request failed");
            BoundingBox test = page.locator("[data-hh-spam-not-answering-actions] [data-hh-spam-test]").boundingBox();
            BoundingBox open = page.locator("[data-hh-spam-not-answering-actions] [data-hh-spam-open]").boundingBox();
            assertThat(Math.abs(test.y - open.y)).as("step 4: Test and Open its settings on one line")
                .isLessThan(2.0);
            assertThat(open.x).as("step 4: Test first").isGreaterThan(test.x);
            shoot(reporter, "04-abuse-protection-not-answering-1440", null);
            navigateToApp("/admin/" + HohenheimSlugs.SPAMSERVICE_WORDS);
            waitForHydration();
            assertThat(page.locator("[data-cms-list-unavailable]").innerText()).as("step 4: the list says why")
                .contains("The spam service does not answer")
                .contains("Until it answers nobody is blocked for reputation");
            assertThat(page.locator("pl-table").count()).as("step 4: and draws no table").isZero();
            assertThat(page.content()).as("step 4: and offers no create").doesNotContain("New spam word");
            shoot(reporter, "05-spam-words-not-answering-1440", null);

            try (FakeSpamservice own = FakeSpamservice.serving(Map.of())) {
                // 5. Switch to its own, asked twice at once: ONE app is made from the Spam service template on this
                //    server, published on loopback, its jar laid in at its start; the line says the address and key
                //    went.
                McpHttpSession second = McpCalls.presetSession(server, endpoint,
                    TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
                Integer templateId = SpamserviceApp.template().get(InstanceTemplateModel.ID);
                long appsBefore = Models.get(InstanceModel.class).find().withTrashed()
                    .where(InstanceModel.TEMPLATE_ID.eq(templateId)).count();
                CompletableFuture<McpHttpSession.Answer> first = CompletableFuture.supplyAsync(
                    () -> admin.call("spam_service_set", Map.of("use", "own")));
                CompletableFuture<McpHttpSession.Answer> again = CompletableFuture.supplyAsync(
                    () -> second.call("spam_service_set", Map.of("use", "own")));
                McpHttpSession.Answer ownSet = first.join();
                McpHttpSession.Answer twice = again.join();
                assertThat(Models.get(InstanceModel.class).find().withTrashed()
                    .where(InstanceModel.TEMPLATE_ID.eq(templateId)).count() - appsBefore)
                    .as("step 5: two choices at once make one app").isEqualTo(1);
                if (ownSet.error()) {
                    // The one that waited behind the other may be the one refused; the other made the app.
                    McpHttpSession.Answer swapped = ownSet;
                    ownSet = twice;
                    twice = swapped;
                }
                assertThat(ownSet.error()).as("step 5: " + ownSet.text()).isFalse();
                assertThat(ownSet.text()).as("step 5: the answer")
                    .contains("Set: this Hohenheim runs its own spam service, the app")
                    .contains(SpamserviceApp.APP_NAME);
                assertThat(ownSet.text() + twice.text()).as("step 5: the address and key went")
                    .contains("The address and key of " + host + " are forgotten.");
                Row chosen = installation();
                int appId = Objects.requireNonNull(chosen.get(SpamserviceInstallationModel.INSTANCE_ID));
                APPS.add(appId);
                assertThat((String) chosen.get(SpamserviceInstallationModel.ADDRESS)).as("step 5: no address").isNull();
                Row app = Models.get(InstanceModel.class).findById(appId);
                assertThat((Integer) app.get(InstanceModel.TEMPLATE_ID)).as("step 5: made from the Spam service")
                    .isEqualTo(SpamserviceApp.template().get(InstanceTemplateModel.ID));
                assertThat((Integer) app.get(InstanceModel.HOST_ID)).as("step 5: on this server")
                    .isEqualTo(HostModel.localHostId());
                SpamserviceApp.startsSettled().join();
                String handle = FakeDockerDaemon.handleOf(appId);
                assertThat(daemon.filesOf(handle).exists("/opt/spamservice-server.jar"))
                    .as("step 5: its jar laid in before its start").isTrue();
                SpamserviceConnection.Target target = Objects.requireNonNull(SpamserviceConnection.get().target(),
                    "step 5: its own app's address and key");
                assertThat(target.address()).as("step 5: on this server's loopback").startsWith("http://127.0.0.1:");
                own.standsInFor(target.address(), target.key());
                SpamserviceConnection.get().reconnect().join();
                assertThat(SpamserviceConnection.get().client()).as("step 5: connected to its own").isNotNull();
                assertThat(FakeSpamservice.GUARDS).as("step 5: its own and the one at an address ride other guards")
                    .anyMatch(line -> line.startsWith(target.address()))
                    .anyMatch(line -> line.startsWith(remote.address()));
                assertThat(admin.call("spam_service_test", Map.of()).text()).as("step 5: the app named, no address")
                    .contains(app.get(InstanceModel.NAME) + " answers and accepts the key.");
                assertThat(admin.call("settings_read", Map.of("section", "spam")).text())
                    .as("step 5: the read names its own app").contains("Spam service: its own, the app")
                    .doesNotContain(target.key());
                assertThat(adminGet("/admin/" + HohenheimSlugs.APPS).body()).as("step 5: its row in the Apps list")
                    .contains("Used by this Hohenheim for abuse protection").contains("Spam service");
                navigateToApp(settings);
                waitForHydration();
                assertThat(page.locator("[data-hh-spam-app]").count()).as("step 5: the app as a link").isEqualTo(1);
                assertThat(page.content()).as("step 5: its key on no page").doesNotContain(target.key());
                assertThat(page.locator("#" + SettingsPage.partSettingsAnchor("spamservice")).innerText())
                    .as("step 5: its own settings read from its app")
                    .contains("Read from the app " + app.get(InstanceModel.NAME) + " on ");
                shoot(reporter, "06-settings-own-app-1440", PART);
                navigateToApp("/admin/" + HohenheimSlugs.APPS);
                waitForHydration();
                shoot(reporter, "07-apps-list-1440", null);

                // 5a. A database its source no longer gives needs attention, until it is given again.
                own.isRefused("ip2proxy", 404);
                SpamserviceConnection.get().askFeeds();
                assertThat(adminGet("/admin/dashboard").body()).as("step 5a: on the dashboard")
                    .contains("The spam service gets no new ip2proxy database").contains("Its source answers 404");

                // 6. Switch back to one at an address: the app keeps running, and the line says so.
                McpHttpSession.Answer back = admin.call("spam_service_set", Map.of("use", "address",
                    "address", own.address(), "key", FakeSpamservice.KEY));
                assertThat(back.error()).as("step 6: " + back.text()).isFalse();
                assertThat(back.text()).as("step 6: what happens to the app")
                    .contains("keeps running until you stop it");
                assertThat((Integer) installation().get(SpamserviceInstallationModel.INSTANCE_ID))
                    .as("step 6: the app is kept").isEqualTo(appId);
                assertThat(Models.get(InstanceModel.class).findById(appId)).as("step 6: never deleted").isNotNull();

                // 7. Stop using it: none is set again, the address and key forgotten.
                McpHttpSession.Answer none = admin.call("spam_service_set", Map.of("use", "none"));
                assertThat(none.error()).as("step 7: " + none.text()).isFalse();
                assertThat(none.text()).as("step 7: the answer").contains("this Hohenheim uses no spam service")
                    .contains("are forgotten.");
                assertThat(SpamserviceInstallationModel.useOf(installation())).as("step 7: none").isNull();
                assertThat((String) installation().get(SpamserviceInstallationModel.KEY)).as("step 7: no key")
                    .isNull();
            }
        }

        // 8. An install that ran the spam service as Hohenheim's child: its boot puts the app online with the
        //    child's key; while the child's folder cannot be read the start is refused in words and the app never
        //    runs empty; once it can, the app takes the child's database over.
        SpamserviceConnection.get().reconnect().join();
        Row former = installation();
        former.set(SpamserviceInstallationModel.USE, SpamserviceUse.OWN.token());
        former.set(SpamserviceInstallationModel.INSTANCE_ID, null);
        former.set(SpamserviceInstallationModel.KEY, "child-spam-key");
        Models.get(SpamserviceInstallationModel.class).save(former);
        Path child = childData();
        Files.createDirectories(child);
        Files.writeString(child.resolve("spamservice.db"), "the child's database", StandardCharsets.UTF_8);
        SpamserviceJarHook.CHILD_FILES.install((file, into) -> {
            throw new IOException("Permission denied");
        });
        SpamserviceApp.boot();
        SpamserviceApp.startsSettled().join();
        Row taken = installation();
        int takeoverId = Objects.requireNonNull(taken.get(SpamserviceInstallationModel.INSTANCE_ID),
            "step 8: the boot put its app online");
        APPS.add(takeoverId);
        assertThat((String) taken.get(SpamserviceInstallationModel.KEY)).as("step 8: the key moved to the app")
            .isNull();
        assertThat(Objects.requireNonNull(SpamserviceConnection.get().target()).key())
            .as("step 8: the child's key is the app's").isEqualTo("child-spam-key");
        String takeoverHandle = FakeDockerDaemon.handleOf(takeoverId);
        Throwable unread = catchThrowable(() -> new InstanceService().deploy(takeoverId));
        assertThat(said(unread)).as("step 8: refused in words")
            .contains("cannot be read").contains("Permission denied").contains("The app is not started");
        assertThat(daemon.isRunning(takeoverHandle)).as("step 8: never started empty").isFalse();
        assertThat(daemon.filesOf(takeoverHandle).exists("/data/spamservice.db")).as("step 8: nothing laid in")
            .isFalse();
        // Its data folder stands in its created container, as a mounted volume does on a real daemon.
        daemon.filesOf(takeoverHandle).directory("/data", "0:0");
        SpamserviceJarHook.CHILD_FILES.install((file, into) -> {
            if (!Files.isRegularFile(file)) {
                return false;
            }
            Files.copy(file, into, StandardCopyOption.REPLACE_EXISTING);
            return true;
        });
        new InstanceService().deploy(takeoverId);
        assertThat(daemon.filesOf(takeoverHandle).text("/data/spamservice.db")).as("step 8: the child's database")
            .isEqualTo("the child's database");
        assertThat(Files.readString(child.resolve("spamservice.db"))).as("step 8: the child's folder left as it was")
            .isEqualTo("the child's database");
        FakeSpamservice.forget();
    }

    /** A person's lift is told to the servers sharing the spam service, and theirs ends a ban made here over them. */
    @Test
    void aLiftReachesTheServersSharingTheSpamService() throws Exception {
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        Duration start = Now.offset();
        try (FakeSpamservice shared = FakeSpamservice.start(Map.of())) {
            // 1. A lift is told at once, up to its moment and of its own scope alone; an IPv6 /64 is named by its first
            //    address.
            ban("203.0.113.80", BanScope.WEB, "proxy.probe");
            ban("203.0.113.80", BanScope.SSH, "ssh.password_failed");
            ban("2001:db8:80:80::1", BanScope.WEB, "proxy.probe");
            long before = Now.millis();
            BanService.INSTANCE.lift(banIn("203.0.113.80", BanScope.WEB), "Test Admin");
            for (String ip : List.of("203.0.113.80", "2001:db8:80:80::1")) {
                McpHttpSession.Answer lifted = admin.call("ban_set", Map.of("ip", ip, "remove", true));
                assertThat(lifted.error()).as("step 1: " + lifted.text()).isFalse();
            }
            untilTold(shared, 3);
            assertThat(shared.takenBack()).as("step 1").extracting(told -> told.ip() + " " + told.verdict())
                .containsExactly("203.0.113.80 proxy.attacker_banned", "203.0.113.80 ssh.attacker_banned",
                    "2001:db8:80:80:: proxy.attacker_banned");
            assertThat(shared.takenBack()).as("step 1: up to its lift").allMatch(told -> told.at() >= before
                && told.at() <= Now.millis());

            // 2. What the spam service did not confirm is said again by the hourly sweep, once; the lift of a ban a
            //    person made anew is not said, one before a new automatic ban is. One that takes back everything or
            //    nothing is told so of a lift of the sites' ban, where nothing else held the address, never of SSH's.
            shared.takenBack().clear();
            shared.knowsVerdicts(false);
            ban("203.0.113.88", BanScope.SSH, "ssh.invalid_user");
            BanService.INSTANCE.lift(banIn("203.0.113.88", BanScope.SSH), "Test Admin");
            Poll.until("the SSH lift was refused", Duration.ofSeconds(5), Duration.ofMillis(10),
                () -> shared.verdictsRefused() == 1);
            shared.knowsWithdrawals(false);
            ban("203.0.113.81", BanScope.WEB, "proxy.probe");
            ban("203.0.113.82", BanScope.WEB, "proxy.probe");
            ban("203.0.113.87", BanScope.WEB, "proxy.probe");
            BanService.INSTANCE.lift(BanService.INSTANCE.blockingNow("203.0.113.87").getFirst(), "Test Admin");
            ban("203.0.113.87", BanScope.WEB, "proxy.probe");
            BanService.INSTANCE.lift(BanService.INSTANCE.blockingNow("203.0.113.81").getFirst(), "Test Admin");
            BanService.INSTANCE.lift(BanService.INSTANCE.blockingNow("203.0.113.82").getFirst(), "Test Admin");
            BanService.INSTANCE.createBan("203.0.113.82", "after all", BanModel.SOURCE_MANUAL, null,
                Duration.ofHours(1));
            Poll.until("the spam service was asked at once", Duration.ofSeconds(5), Duration.ofMillis(10),
                () -> shared.withdrawalsUnknown() == 3);
            SecuritySweep.sweep();
            assertThat(shared.takenBack()).as("step 2: an older spam service takes none").isEmpty();
            shared.knowsWithdrawals(true);
            SecuritySweep.sweep();
            assertThat(shared.takenBack()).as("step 2: not the SSH lift, which would take back everything")
                .extracting(FakeSpamservice.TakenBack::ip).contains("203.0.113.81", "203.0.113.87")
                .doesNotContain("203.0.113.88");
            shared.knowsVerdicts(true);
            SecuritySweep.sweep();
            assertThat(shared.takenBack()).as("step 2: said again")
                .extracting(told -> told.ip() + " " + told.verdict())
                .contains("203.0.113.81 null", "203.0.113.87 null", "203.0.113.88 ssh.attacker_banned")
                .noneMatch(told -> told.startsWith("203.0.113.82"));
            shared.takenBack().clear();
            SecuritySweep.sweep();
            assertThat(shared.takenBack()).as("step 2: confirmed is not said again").isEmpty();

            // 3. Others took back what they reported: a ban made here over it ends when what is left earns none, stays
            //    when other evidence does or no answer comes, and is no lift. A ban over what this server saw stays.
            for (String ip : List.of("203.0.113.83", "203.0.113.84", "203.0.113.85")) {
                ban(ip, BanScope.WEB, "reputation");
            }
            ban("203.0.113.86", BanScope.WEB, "proxy.probe");
            // The unanswered one was said first: it holds up none of the others.
            shared.takenBackElsewhere("203.0.113.85", -1);
            shared.takenBackElsewhere("203.0.113.83", 0);
            shared.takenBackElsewhere("203.0.113.84", 3);
            shared.takenBackElsewhere("203.0.113.86", 0);
            SecuritySweep.sweep();
            assertThat(BanService.INSTANCE.isBanned("203.0.113.83")).as("step 3: nothing is left of it").isFalse();
            assertThat(Models.get(BanModel.class).find().where(BanModel.IP.eq("203.0.113.83")).first()
                .get(BanModel.LIFTED_AT)).as("step 3: nobody lifted it").isNull();
            for (String ip : List.of("203.0.113.84", "203.0.113.85", "203.0.113.86")) {
                assertThat(BanService.INSTANCE.isBanned(ip)).as("step 3: %s", ip).isTrue();
            }

            // 3b. One verdict taken back elsewhere ends the ban of its own scope alone.
            ban("203.0.113.89", BanScope.WEB, "reputation");
            ban("203.0.113.89", BanScope.SSH, "reputation");
            shared.reports("203.0.113.89", 0);
            shared.takenBackElsewhere("203.0.113.89", BanScope.SSH_ATTACKER_BANNED);
            SecuritySweep.sweep();
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.89")).as("step 3b").singleElement()
                .satisfies(left -> assertThat(left.get(BanModel.SCOPE)).isEqualTo(BanScope.WEB.token()));

            // 3c. A ban over everything is lifted: both verdicts are taken back, and its narrower ban goes with it.
            shared.takenBack().clear();
            ban("203.0.113.70", BanScope.SSH, "ssh.password_failed");
            ban("203.0.113.70", BanScope.EVERYTHING, "ssh.invalid_user");
            BanService.INSTANCE.lift(banIn("203.0.113.70", BanScope.EVERYTHING), "Test Admin");
            untilTold(shared, 2);
            assertThat(shared.takenBack()).as("step 3c").extracting(told -> told.ip() + " " + told.verdict())
                .containsExactly("203.0.113.70 proxy.attacker_banned", "203.0.113.70 ssh.attacker_banned");
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.70")).as("step 3c").isEmpty();

            // 3d. One over everything ends when an older server's lift of one verdict leaves nothing that earns it.
            ban("203.0.113.71", BanScope.EVERYTHING, "reputation");
            shared.reports("203.0.113.71", 0);
            shared.takenBackElsewhere("203.0.113.71", BanScope.SSH_ATTACKER_BANNED);
            SecuritySweep.sweep();
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.71")).as("step 3d: not half banned").isEmpty();

            // 3e. Where what is left is only what a person could have done, it is narrowed to the sites instead.
            ban("203.0.113.72", BanScope.EVERYTHING, "reputation");
            shared.reports("203.0.113.72", "auth.login_failed", 30);
            shared.takenBackElsewhere("203.0.113.72", BanScope.SSH_ATTACKER_BANNED);
            SecuritySweep.sweep();
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.72")).as("step 3e").singleElement()
                .satisfies(left -> assertThat(left.get(BanModel.SCOPE)).isEqualTo(BanScope.WEB.token()));

            // 4. The unanswered one is asked about again by a later sweep, however long ago it was said.
            shared.reports("203.0.113.85", 0);
            Now.setOffset(start.plusHours(5));
            SecuritySweep.sweep();
            assertThat(BanService.INSTANCE.isBanned("203.0.113.85")).as("step 4: answered now").isFalse();
        } finally {
            Now.setOffset(start);
            for (Row left : BanService.INSTANCE.listActive()) {
                if (left.get(BanModel.IP).startsWith("203.0.113.8")) Models.get(BanModel.class).delete(left);
            }
            BanService.INSTANCE.refreshCache();
        }
    }

    /**
     * A server that reports without names: nothing the spam service is sent, the reports, the lifts, the lookups and
     * the client's own name alike, says which server or site it comes from or who its people are.
     */
    @Test
    void reportsNameThisServerAndItsSitesOnlyWhileTheyMay() throws Exception {
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String nameBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        List<String> neverBanBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        Integer flushBefore = ServerSettings.VALUES.getValue(ServerSettings.SecurityEvents.REPORT_FLUSH_SECONDS);
        ServerSettings.VALUES.setValue(ServerSettings.SecurityEvents.REPORT_FLUSH_SECONDS, 1);
        AtomicBoolean away = new AtomicBoolean();
        try (FakeSpamservice shared = FakeSpamservice.start(Map.of("/v1/events", exchange -> {
            exchange.sendResponseHeaders(away.get() ? 503 : 200, -1);
            exchange.close();
        }))) {
            // 1. As installed, a report names the site and the path, and the client is called after the server, by its
            //    id: a new name of the server renames it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Zolderkamer");
            untilNamed(shared, "Zolderkamer");
            probe("203.0.113.90");
            untilReceived(shared, "203.0.113.90");
            assertThat(shared.received()).as("step 1").anySatisfy(sent -> assertThat(sent)
                .contains("/v1/events", "203.0.113.90", "fotos.thuis.example", "/wp-login.php",
                    "hohenheim:wordpress_login"));

            // 2. Switched off by the tool, the same client loses the name; the spam service takes no reports just then,
            //    so a probe and two bans from before the switch still wait to be sent.
            away.set(true);
            probe("203.0.113.96");
            ban("203.0.113.92", BanScope.WEB, "proxy.probe");
            ban("203.0.113.93", BanScope.WEB, "proxy.probe");
            McpHttpSession.Answer off = admin.call("settings_blocking_set",
                Map.of("reports_name_this_server", false));
            assertThat(off.error()).as("step 2: " + off.text()).isFalse();
            untilNamed(shared, "Hohenheim installation");
            assertThat(shared.names()).as("step 2: one client, renamed")
                .containsOnlyKeys(SpamserviceConnection.INSTALLATION_EXTERNAL_ID);
            shared.received().clear();

            // 3. A stranger's probe leaves with its type, address and signal; a sign-in, and whatever an address of the
            //    house or of somebody who signed in sets off, does not leave at all.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.92"));
            away.set(false);
            SecurityEvents.report(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED, "203.0.113.91",
                Map.of(ThreatScorer.SITE_DETAIL, "fotos.thuis.example", "user", "grootmoeder"));
            KnownPeople.INSTANCE.awaitPendingWrites();
            for (String ip : List.of("203.0.113.91", "203.0.113.92", "fotos.thuis.example", "203.0.113.94")) {
                probe(ip);
            }

            // 4. A lift is told for a stranger's address, by the lift and by the sweep alike never for the house's.
            for (String ip : List.of("203.0.113.92", "203.0.113.93")) {
                BanService.INSTANCE.lift(BanService.INSTANCE.blockingNow(ip).getFirst(), "Test Admin");
            }
            untilTold(shared, 1);
            SecuritySweep.sweep();

            // 5. Who fails to sign in at SSH is looked up as a web visitor is, one of the house never.
            HohenheimSecurity.failedAtSsh(SecurityEventTypes.SSH_INVALID_USER, "203.0.113.92");
            HohenheimSecurity.failedAtSsh(SecurityEventTypes.SSH_INVALID_USER, "203.0.113.95");
            Poll.until("step 5: the SSH visitor is looked up", Duration.ofSeconds(5), Duration.ofMillis(10),
                () -> shared.asked().contains("203.0.113.95"));

            untilReceived(shared, "203.0.113.94");
            String all = String.join("\n", shared.received());
            assertThat(all).as("steps 3 to 5: THE ASSERTION, nothing sent names the server, a site, a path or a person")
                .doesNotContainIgnoringCase("Zolderkamer").doesNotContain("thuis.example", "wp-login", "grootmoeder",
                    "203.0.113.91", "203.0.113.92", SecurityEventTypes.AUTH_LOGIN_SUCCEEDED)
                .doesNotContainIgnoringCase(MachineName.firstLabel());
            assertThat(all).as("step 2: the probe that waited leaves too").contains("203.0.113.96");
            assertThat(all).as("step 3: what does leave").contains("\"type\":\"proxy.probe\"",
                "\"detail\":{\"signal\":\"hohenheim:wordpress_login\"}");
            // Said until the spam service confirmed it, so once or twice; the sweep also tells the lifts another journey
            // of this world left untold, which are not this one's.
            assertThat(shared.takenBack()).as("step 4").extracting(FakeSpamservice.TakenBack::ip)
                .filteredOn(ip -> ip.startsWith("203.0.113.9")).containsOnly("203.0.113.93");

            // 6. Switched on again it is as before.
            admin.call("settings_blocking_set", Map.of("reports_name_this_server", true));
            untilNamed(shared, "Zolderkamer");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.REPORTS_NAME_THIS_SERVER, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, neverBanBefore);
            ServerSettings.VALUES.setValue(ServerSettings.SecurityEvents.REPORT_FLUSH_SECONDS, flushBefore);
            for (String ip : List.of("203.0.113.92", "203.0.113.93")) {
                Models.get(BanModel.class).find().where(BanModel.IP.eq(ip)).delete();
            }
            Models.get(KnownAddressModel.class).find().where(KnownAddressModel.ADDRESS.eq("203.0.113.91")).delete();
            KnownPeople.INSTANCE.forget();
            BanService.INSTANCE.refreshCache();
        }
    }

    /** A probe at a site as the dispatcher reports it, with a detail nobody has listed yet. */
    private static void probe(String ip) {
        SecurityEvents.report(SecurityEventTypes.PROBE, ip, Map.of(ThreatScorer.SITE_DETAIL, "fotos.thuis.example",
            "path", "/wp-login.php", "status", "403", SharedReports.SIGNAL_DETAIL, "hohenheim:wordpress_login",
            "added_later", "https://fotos.thuis.example/"));
    }

    private static void untilNamed(FakeSpamservice shared, String name) {
        Poll.until("this server's client is called " + name, Duration.ofSeconds(5), Duration.ofMillis(10),
            () -> name.equals(shared.names().get(SpamserviceConnection.INSTALLATION_EXTERNAL_ID)));
    }

    private static void untilReceived(FakeSpamservice shared, String ip) {
        Poll.until("the spam service is told of " + ip, Duration.ofSeconds(10), Duration.ofMillis(20),
            () -> shared.received().stream().anyMatch(sent -> sent.contains("/v1/events") && sent.contains(ip)));
    }

    /**
     * What its own app keeps, whatever replaces its container: a deploy, an update of Hohenheim, and an app made
     * before its key lay with its data.
     */
    @Test
    void itsOwnAppKeepsItsKeyAndItsData(@TempDir Path scratch) throws Exception {
        FakeSpamservice.forget();
        // No child process ran here: the file the takeover's journey left would be taken over by this app too.
        Files.deleteIfExists(childData().resolve("spamservice.db"));
        McpHttpSession admin = McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        Integer probeBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS, 1);
        try (FakeSpamservice own = FakeSpamservice.serving(Map.of())) {
            // 1. Made: its container is told to keep its keyring and its settings in its data folder, which stands in
            //    no variable or setting an operator reads or can take away.
            McpHttpSession.Answer set = admin.call("spam_service_set", Map.of("use", "own"));
            assertThat(set.error()).as("step 1: " + set.text()).isFalse();
            SpamserviceApp.startsSettled().join();
            int appId = Objects.requireNonNull(installation().get(SpamserviceInstallationModel.INSTANCE_ID));
            APPS.add(appId);
            String handle = FakeDockerDaemon.handleOf(appId);
            assertThat(daemon.isRunning(handle)).as("step 1: it runs").isTrue();
            assertThat(daemon.envOf(handle)).as("step 1: its key and settings lie with its data")
                .containsEntry("ZENIT__DATABASE__ENCRYPTION__KEY_FILE", "/data/field-encryption.keys")
                .containsEntry("JDK_JAVA_OPTIONS", "-Dzenit.settings.root=/data");
            assertThat(String.valueOf(new InstanceVariables().ownValuesFor(appId).keySet())
                + InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(appId)))
                .as("step 1: by no variable or setting of the app").doesNotContain("KEY_FILE")
                .doesNotContain("JDK_JAVA_OPTIONS");
            SpamserviceConnection.Target target = Objects.requireNonNull(SpamserviceConnection.get().target());
            own.standsInFor(target.address(), target.key());

            // 2. Hohenheim was updated: its boot deploys the app again with the spam service it carries now, once.
            FakeContainerFiles files = daemon.filesOf(handle).directory("/data", "0:0");
            int carried = files.bytesOf("/opt/spamservice-server.jar").length;
            files.file("/opt/spamservice-server.jar", "the spam service of an earlier Hohenheim");
            int made = daemon.callCount("create:" + handle);
            SpamserviceApp.boot();
            SpamserviceApp.startsSettled().join();
            assertThat(daemon.callCount("create:" + handle) - made).as("step 2: deployed again").isEqualTo(1);
            assertThat(files.bytesOf("/opt/spamservice-server.jar").length).as("step 2: with this Hohenheim's")
                .isEqualTo(carried);
            SpamserviceApp.boot();
            SpamserviceApp.startsSettled().join();
            assertThat(daemon.callCount("create:" + handle) - made).as("step 2: and left alone after that")
                .isEqualTo(1);

            // 3. Its container was made before, its key and settings in its own layer, and is the second one: its key
            //    is not the one the database was written with, so a deploy says what is lost and what to do, moves
            //    nothing and leaves that container running.
            EncryptionKeyring right = EncryptionKeyring.loadOrCreate(scratch.resolve("right.keys"));
            EncryptionKeyring.loadOrCreate(scratch.resolve("later.keys"));
            files.file("/data/spamservice.db", databaseWrittenWith(right.activeKeyId(), scratch.resolve("own.db")));
            files.directory("/settings").file("/settings/field-encryption.keys",
                Files.readString(scratch.resolve("later.keys")));
            files.file("/settings/local.dry", "{\"spamservice\":{\"scoring\":{\"bayes_enabled\":false}}}");
            assertThat(said(catchThrowable(() -> new InstanceService().deploy(appId)))).as("step 3: said in words")
                .contains("encryption key " + right.activeKeyId()).contains("a new one starts empty");
            assertThat(files.exists("/data/field-encryption.keys")).as("step 3: no key moved").isFalse();
            assertThat(files.exists("/data/settings/local.dry")).as("step 3: nor its settings").isFalse();
            assertThat(daemon.callCount("create:" + handle) - made).as("step 3: never replaced").isEqualTo(1);
            assertThat(daemon.isRunning(handle)).as("step 3: its container left as it was").isTrue();

            // 4. With the right key in it, a copy that lands otherwise than it was sent stops the deploy with the
            //    reason, its container running on; the next deploy takes key and settings along whole, for their owner
            //    alone, and one after that, whose container holds neither, still has them. It answers with the key
            //    Hohenheim holds for it.
            files.file("/settings/field-encryption.keys", Files.readString(scratch.resolve("right.keys")));
            files.alterNextPut();
            assertThat(said(catchThrowable(() -> new InstanceService().deploy(appId)))).as("step 4: the reason")
                .contains("could not be copied to its data folder");
            assertThat(daemon.isRunning(handle)).as("step 4: its container left as it was").isTrue();
            assertThat(daemon.callCount("create:" + handle) - made).as("step 4: never replaced").isEqualTo(1);
            new InstanceService().deploy(appId);
            files.emptied("/settings");
            new InstanceService().deploy(appId);
            assertThat(files.text("/data/field-encryption.keys")).as("step 4: its key kept")
                .isEqualTo(Files.readString(scratch.resolve("right.keys")));
            assertThat(files.text("/data/settings/local.dry")).as("step 4: its settings kept")
                .contains("bayes_enabled");
            assertThat(files.modeOf("/data/field-encryption.keys")).as("step 4: its owner's alone").isEqualTo(0600);
            SpamserviceConnection.get().reconnect().join();
            assertThat(SpamserviceConnection.get().client()).as("step 4: it answers Hohenheim").isNotNull();
            assertThat(Objects.requireNonNull(SpamserviceConnection.get().target()).key())
                .as("step 4: under the same key").isEqualTo(target.key());

            // 5. A deploy whose spam service never answers is no success, though its port is open.
            daemon.answerWithForNextWorkload(503);
            assertThat(said(catchThrowable(() -> new InstanceService().deploy(appId)))).as("step 5: it must answer")
                .contains("HTTP 503");
            daemon.answerWithForNextWorkload(200);
            new InstanceService().deploy(appId);

            // 6. The container is gone, and the key with it: the start is refused in words, never on a new key.
            files.takeUnder("/data/field-encryption.keys");
            daemon.removeOutside(handle);
            assertThat(said(catchThrowable(() -> new InstanceService().deploy(appId)))).as("step 6: said in words")
                .contains("encryption key " + right.activeKeyId()).contains("a new one starts empty");
            assertThat(daemon.isRunning(handle)).as("step 6: never started").isFalse();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS, probeBefore);
            FakeSpamservice.forget();
        }
    }

    /** @return a database whose own marker says it was written with {@code key}, as a spam service leaves it */
    private static byte[] databaseWrittenWith(String key, Path file) throws Exception {
        try (Connection database = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement statement = database.createStatement()) {
            statement.execute("CREATE TABLE zenit_encryption_keyring (scope TEXT PRIMARY KEY, key_id TEXT)");
            statement.execute("INSERT INTO zenit_encryption_keyring VALUES ('default', '" + key + "')");
        }
        return Files.readAllBytes(file);
    }

    private static void ban(String ip, BanScope scope, String eventType) {
        BanService.INSTANCE.createBan(ip, "seen", BanModel.SOURCE_AUTO, eventType, scope, Duration.ofDays(30));
    }

    private static Row banIn(String ip, BanScope scope) {
        return BanService.INSTANCE.blockingNow(ip).stream()
            .filter(ban -> scope.token().equals(ban.get(BanModel.SCOPE))).findFirst().orElseThrow();
    }

    private static void untilTold(FakeSpamservice shared, int times) {
        Poll.until("the spam service is told", Duration.ofSeconds(5), Duration.ofMillis(10),
            () -> shared.takenBack().size() >= times);
    }

    /** @return the Access cluster's tabs as the operator sees them */
    private static List<String> accessTabs(AccessContext operator) {
        Panel admin = PanelRegistry.getBySlug("admin");
        PanelCluster access = (PanelCluster) admin.entryBySlug(HohenheimSlugs.Cluster.ACCESS);
        return PanelNav.clusterMembers(admin, access, operator).stream().map(PanelEntry::slug).toList();
    }

    private static Row installation() {
        return Models.get(SpamserviceInstallationModel.class).installation();
    }

    /** @return the folder the child process kept its database in */
    private static Path childData() {
        return DataDirectory.path().toAbsolutePath().normalize().resolve("managed-services").resolve("spamservice")
            .resolve("instance").resolve("data");
    }

    /** @return every message a refusal carries, its causes' and its violations' words included */
    private static String said(Throwable refused) {
        StringBuilder text = new StringBuilder();
        for (Throwable at = refused; at != null; at = at.getCause()) {
            text.append(at.getMessage()).append('\n');
            if (at instanceof Violations violations) {
                violations.all().forEach(violation -> text.append(MicrocopyText.say(violation.message())).append('\n'));
            }
        }
        return text.toString();
    }

    /** The part Settings, Abuse protection draws, which a screenshot of the settings page opens at. */
    private static final String PART = "#" + SettingsPage.partAnchor("spamservice");

    /** A screenshot of the viewport, scrolled to {@code at} first when it names an element. */
    private void shoot(TestReporter reporter, String name, String at) {
        if (at != null) {
            page.locator(at).evaluate("element => element.scrollIntoView({block: 'start'})");
        }
        Path out = SHOTS.resolve(name + ".png");
        page.screenshot(new Page.ScreenshotOptions().setPath(out));
        reporter.publishEntry(name, out.toAbsolutePath().toString());
    }
}
