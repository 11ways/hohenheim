package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.OnboardingStage;
import be.elevenways.hohenheim.OnboardingState;
import be.elevenways.hohenheim.OnboardingStep;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cluster.ClusterNudge;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.IsolationUnenforceable;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.IsolationFindings;
import be.elevenways.hohenheim.server.task.VerifyWorkloadIsolation;
import be.elevenways.hohenheim.server.task.BackupControlPlane;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.BackupLaneFixture;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.HealthTone;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.TaskCatalog;
import be.elevenways.zenit.common.task.TaskDescriptor;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.task.TaskRunErrors;
import be.elevenways.zenit.test.support.DatasourceProbe;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static be.elevenways.hohenheim.test.ProxyTestSupport.addDomain;
import static be.elevenways.hohenheim.test.ProxyTestSupport.setupInstanceSite;
import static be.elevenways.hohenheim.test.ProxyTestSupport.setupSite;
import static be.elevenways.hohenheim.test.ProxyTestSupport.startProxy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The admin dashboard shows each problem once, at its root, with its one action: an open checklist step presents the
 * attention item stating its stage instead of the band repeating it, and an app its host holds back folds under that
 * host, which says how many apps wait for it, while the app's own verdict stays its own. Once the first app is online
 * the checklist retires and what its open steps stood for is the band's, beside the count tiles.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
class DashboardAttentionJourneyTest extends HohenheimTestBase {

    private static final String PREFIX = "attn-fold-";

    /** Its own database: whether anything is online retires the checklist, and other classes leave live sites. */
    @BeforeAll
    static void seed() throws Exception {
        freshSeededDatabase();
    }

    @Test
    @Timeout(90)
    void eachProblemIsShownOnceAtItsRoot() throws Exception {
        HostFixtures.LocalHostState captured = HostFixtures.captureLocal();
        ProxyServer previous = ServerMain.getProxyServer();
        ProxyServer proxy = null;
        List<Row> instances = new ArrayList<>();
        List<Row> sites = new ArrayList<>();
        List<Integer> hosts = new ArrayList<>();
        List<Runnable> stacks = new ArrayList<>();
        int local = HostModel.localHostId();
        AttentionSubject localHost = AttentionSubject.host(local);
        try {
            // 1. A fresh install: the local host is enrolled but not admitted. Enrolment is done and names the host;
            //    admission is the one open host step, presenting the host's own item (its words and Check and admit),
            //    and the band does not repeat it, nor the backup destination the checklist asks for.
            HostFixtures.blockLocal();
            int baseline = heldBack(local);
            DashboardAttention.Reading fresh = DashboardAttention.read();
            OnboardingStep enrol = step(fresh, OnboardingStage.HOST);
            assertThat(enrol.state()).as("step 1: an enrolled host completes the enrolment step")
                .isEqualTo(OnboardingState.DONE);
            assertThat(say(enrol.detail())).as("step 1: naming the host, never repeating the admission step")
                .startsWith(HostModel.nameOf(local) + ", ")
                .doesNotContain("admitted");
            OnboardingStep admit = step(fresh, OnboardingStage.ADMISSION);
            AttentionItem hostItem = rootOf(AttentionCollector.collect(), localHost);
            assertThat(hostItem).as("step 1: the unfolded collector still names the host").isNotNull();
            assertThat(hostItem.stage()).as("step 1: as the admission stage's condition")
                .isEqualTo(OnboardingStage.ADMISSION);
            assertThat(say(hostItem.title())).as("step 1: a host never admitted cannot run apps yet")
                .isEqualTo(HostModel.nameOf(local) + " cannot run apps yet");
            assertThat(admit.state()).as("step 1: admission is open").isEqualTo(OnboardingState.BLOCKED);
            assertThat(say(admit.detail())).as("step 1: in the host item's words").isEqualTo(say(hostItem.detail()));
            assertThat(say(admit.action())).as("step 1: with its one action").isEqualTo("Check and admit");
            assertThat(admit.target().toUrl()).as("step 1: leading to the host")
                .isEqualTo(hostItem.target().toUrl());
            assertThat(rootOf(fresh.attention(), localHost)).as("step 1: the band does not repeat the host").isNull();
            assertThat(fresh.attention()).as("step 1: nor any item a step presents")
                .noneMatch(item -> item.stage() == OnboardingStage.ADMISSION)
                .noneMatch(item -> item.stage() == OnboardingStage.BACKUPS
                    && ControlPlaneBackups.configuredDestinationName() == null);
            if (ControlPlaneBackups.configuredDestinationName() == null) {
                assertThat(say(step(fresh, OnboardingStage.BACKUPS).action()))
                    .as("step 1: the backups step offers the band item's action").isEqualTo("Choose a backup target");
            }

            // 2. Two tenant apps on the waiting host, each with a site the proxy routes: neither can start, so both
            //    sites answer an error page. Each app keeps its own verdict, whose cause half names the host.
            for (int i = 1; i <= 2; i++) {
                Row instance = tenantInstance(PREFIX + "app-" + i, local);
                instances.add(instance);
                Row site = setupInstanceSite(PREFIX + "site-" + i, PREFIX + "site-" + i,
                        instance.get(InstanceModel.ID));
                sites.add(site);
                addDomain(site, "app-" + i + ".d8.test", "exact", null, false);
            }
            proxy = startProxy();
            ServerMain.adoptProxyServer(proxy);
            for (int i = 0; i < 2; i++) {
                Row site = Models.get(SiteModel.class).findById(sites.get(i).get(SiteModel.ID));
                AppHealth.Verdict verdict = AppHealth.siteReading(site);
                assertThat(verdict.health().tone()).as("step 2: the site keeps its verdict: an error page")
                    .isEqualTo(HealthTone.BROKEN);
                assertThat(verdict.cause()).as("step 2: caused by its host").isEqualTo(localHost);
                Row instance = Models.get(InstanceModel.class).findById(instances.get(i).get(InstanceModel.ID));
                assertThat(say(AppHealth.instances(false).read(instance, TenantConduits.operator()).headline()))
                    .as("step 2: the app's own page still says it cannot start")
                    .isEqualTo("Cannot start yet");
            }
            assertThat(heldBack(local)).as("step 2: the host holds both apps back").isEqualTo(baseline + 2);
            List<AttentionItem> unfolded = AttentionCollector.collect();
            assertThat(mine(unfolded)).as("step 2: unfolded, each site has its own item, caused by the host")
                .hasSize(2).allMatch(item -> localHost.equals(item.causedBy()));

            // 3. Folded: the sites' items leave the band, and the host's step says how many apps wait for it.
            DashboardAttention.Reading waiting = DashboardAttention.read();
            assertThat(mine(waiting.attention())).as("step 3: the band draws no app the host holds back").isEmpty();
            assertThat(say(step(waiting, OnboardingStage.ADMISSION).heldBack()))
                .as("step 3: the admission step names what the host holds back")
                .isEqualTo((baseline + 2) + " apps wait for it");
            assertThat(say(rootOf(unfolded, localHost).heldBack())).as("step 3: the host item says the same")
                .isEqualTo((baseline + 2) + " apps wait for it");

            // 4. Admitted, but its posture still refuses these apps (trusted only takes the operator's own apps, never
            //    a tenant's): the host is still their root, now in the gate's own words with a way to the host, and
            //    their items still fold under it.
            Row admittedOnly = Models.get(HostModel.class).findById(local);
            admittedOnly.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
            admittedOnly.set(HostModel.POSTURE, HostModel.POSTURE_TRUSTED_ONLY);
            Models.get(HostModel.class).save(admittedOnly);
            AttentionItem refusing = rootOf(AttentionCollector.collect(), localHost);
            assertThat(refusing).as("step 4: an admitted host that still holds apps back is their root").isNotNull();
            assertThat(say(refusing.detail())).as("step 4: saying why in the apps' own verdict words")
                .isEqualTo(say(AppHealth.siteHealth(Models.get(SiteModel.class)
                        .findById(sites.get(0).get(SiteModel.ID)))
                    .detail()));
            assertThat(say(refusing.action())).as("step 4: leading to the host")
                    .isEqualTo("Open " + HostModel.nameOf(local));
            DashboardAttention.Reading refused = DashboardAttention.read();
            assertThat(mine(refused.attention())).as("step 4: the apps' items fold under it").isEmpty();
            assertThat(say(step(refused, OnboardingStage.ADMISSION).heldBack()))
                .as("step 4: the open admission step presents it, with what it holds back")
                .isEqualTo((baseline + 2) + " apps wait for it");

            // 5. Placeable: admission is done in its own words, no item names the host, and the sites' items come
            //    back as their own problem (their apps are stopped, nothing holds them back any more).
            HostFixtures.makeLocalPlaceable(16L * 1024);
            DashboardAttention.Reading admitted = DashboardAttention.read();
            OnboardingStep done = step(admitted, OnboardingStage.ADMISSION);
            assertThat(done.state()).as("step 5: admission is done").isEqualTo(OnboardingState.DONE);
            assertThat(done.detail().key()).as("step 5: in its own done words").isEqualTo("checklist_admit_done");
            assertThat(done.heldBack()).as("step 5: holding nothing back").isNull();
            assertThat(rootOf(AttentionCollector.collect(), localHost)).as("step 5: no item names the host").isNull();
            assertThat(mine(admitted.attention())).as("step 5: each site is its own app's problem again, caused by its "
                    + "stopped workload, which raises no item of its own, so nothing folds it").hasSize(2)
                .allMatch(item -> item.causedBy() != null && InstanceModel.MODEL_ID.equals(item.causedBy().model()));

            // 6. Its memory reading goes stale (measured 40 days ago): the chooser refuses it,
            //    so admission is open again and its step presents the host's item, with the fresh check that clears it
            //    and the way to the host's Overview; the band does not repeat it.
            HostPreflight.store(HostModel.MODE_LOCAL, new HostPreflight.Report(List.of(),
                Map.of(HostPreflight.MEM_TOTAL_FACT, 16L * 1024 * 1024 * 1024), true,
                Now.instant().minus(Duration.ofDays(40)), null));
            DashboardAttention.Reading stale = DashboardAttention.read();
            OnboardingStep reopened = step(stale, OnboardingStage.ADMISSION);
            assertThat(reopened.state()).as("step 6: a host the gate refuses does not complete admission")
                .isEqualTo(OnboardingState.BLOCKED);
            AttentionItem staleRoot = rootOf(AttentionCollector.collect(), localHost);
            assertThat(staleRoot).as("step 6: the host is raised").isNotNull();
            assertThat(staleRoot.detail().key()).as("step 6: for its stale reading, in the gate's words")
                .isEqualTo("host_capacity_unproven");
            assertThat(say(staleRoot.title())).as("step 6: an admitted host the gate refuses takes no new apps")
                .isEqualTo(HostModel.nameOf(local) + " takes no new apps");
            assertThat(say(reopened.detail())).as("step 6: the step presents it").isEqualTo(say(staleRoot.detail()));
            assertThat(say(reopened.action())).as("step 6: with a fresh check").isEqualTo("Check again");
            assertThat(reopened.target().toUrl()).as("step 6: leading to the host's Overview")
                .isEqualTo("/admin/hosts/" + local + "/open");
            assertThat(rootOf(stale.attention(), localHost)).as("step 6: the band does not repeat it").isNull();

            // 7. The first app goes online (a website serving its visitors): the checklist retires, and
            //    what its open steps stood for is the band's from then on, each once: the host that takes no new apps
            //    and, while no off-host destination is chosen, the backups that stay on this machine.
            Row online = setupSite("hohenheim:static", PREFIX + "live", PREFIX + "live", Map.of("root_path", "/tmp"));
            sites.add(online);
            addDomain(online, "live.d8.test", "exact", null, false);
            assertThat(AppHealth.anyOnline()).as("step 7: a serving website is something online").isTrue();
            DashboardAttention.Reading retired = DashboardAttention.read();
            assertThat(retired.checklist()).as("step 7: the checklist retires once the first app is online").isEmpty();
            List<AttentionItem> hostItems = retired.attention().stream()
                .filter(item -> localHost.equals(item.about())).toList();
            assertThat(hostItems).as("step 7: the host the step presented is the band's item, once").hasSize(1);
            assertThat(say(hostItems.get(0).title())).as("step 7: still saying it takes no new apps")
                .isEqualTo(HostModel.nameOf(local) + " takes no new apps");
            if (ControlPlaneBackups.configuredDestinationName() == null) {
                assertThat(retired.attention().stream().map(item -> say(item.title())).toList())
                    .as("step 7: the backups the step asked for are the band's item")
                    .containsOnlyOnce("Backups stay on this machine");
            }
            String dashboard = adminGet("/admin/dashboard").body();
            assertThat(dashboard).as("step 7: the rendered dashboard draws no checklist")
                .doesNotContain("data-onboarding-steps")
                .as("step 7: and the host in the band").contains(HostModel.nameOf(local) + " takes no new apps");

            // 8. The count tiles as board FO137 draws them, above what needs attention: Apps, Addresses, Databases,
            //    Servers and Backups, each with the line saying what its count holds, only where a fact backs it;
            //    the Certificates tile is gone. The website is an address, no app: the two stopped workloads are the
            //    apps, switched off, which is no problem.
            assertThat(tile(dashboard, "apps")).as("step 8: the apps, by their verdicts and whether stopped")
                .contains("href=\"/admin/apps\"").contains(">2<").contains("2 switched off")
                .doesNotContain("running").doesNotContain("with a problem");
            assertThat(tile(dashboard, "addresses")).as("step 8: the addresses, counted as their list holds them")
                .contains("href=\"/admin/domains\"").contains("Addresses");
            assertThat(tile(dashboard, "databases")).as("step 8: the databases")
                .contains("href=\"/admin/databases\"").contains("Databases");
            assertThat(tile(dashboard, "servers")).as("step 8: the one server, saying only what takes no new apps,"
                    + " opens that server")
                .contains("href=\"/admin/hosts/" + local + "/open\"").contains(">1<").contains("Servers")
                .contains("1 takes no new apps");
            assertThat(dashboard).as("step 8: the Certificates tile is gone")
                .doesNotContain("data-hh-stat=\"certificates\"").doesNotContain("data-hh-stat=\"hosts\"");
            assertThat(dashboard.indexOf("data-hh-stat=\"apps\""))
                .as("step 8: the tiles stand above what needs attention, as the board draws them")
                .isLessThan(dashboard.indexOf(HostModel.nameOf(local) + " takes no new apps"));
            assertThat(tile(dashboard, "backups")).as("step 8: nothing backed up says so")
                .contains("href=\"/admin/instance-backups\"").contains("No app or database is backed up yet");
            // The one count the sidebar carries: the apps with a problem, as the Apps tile says them;
            // the inbox's unread alerts no longer badge Activity.
            Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
            AccessContext operator = TenantConduits.operator();
            assertThat(admin.entryBySlug(HohenheimSlugs.APPS).navBadge(operator))
                .as("step 8: the sidebar badges no problem, the tile's own count: stopped apps are none").isNull();
            assertThat(admin.entryBySlug("inbox").navBadge(operator))
                .as("step 8: the inbox's unread alerts no longer badge Activity").isNull();
            assertThat(dashboard).as("step 8: the access-list and bans tiles are gone")
                .doesNotContain("href=\"/admin/access-lists\"").doesNotContain("Active bans");

            // 9. A root the band draws (a second host waiting while one is admitted) folds what it holds
            //    back too; a consequence whose root nobody shows stays, so a fold never hides a problem.
            AttentionSubject other = AttentionSubject.host(local + 1000);
            AttentionItem root = new AttentionItem(AttentionSeverity.WARNING, "server", Microcopy.literal("root"),
                null, null, null).about(other, Microcopy.literal("1 app waits for it"));
            AttentionItem held = new AttentionItem(AttentionSeverity.ERROR, "globe", Microcopy.literal("held"),
                null, null, null).causedBy(other);
            AttentionItem orphan = new AttentionItem(AttentionSeverity.ERROR, "globe", Microcopy.literal("orphan"),
                null, null, null).causedBy(AttentionSubject.host(local + 2000));
            assertThat(DashboardAttention.fold(admitted.checklist(), List.of(root, held, orphan)).attention())
                .as("step 9: the root stays, its consequence folds, a rootless consequence stays")
                .containsExactly(root, orphan);

            // 10. The tiles and the apps they count read as many statements for few apps on one host as for many
            //     apps on many hosts and many stacks: every app's host is named, every host's verdict asked, every
            //     stack's service and its stack read, once for all of them (the Apps tile once read the servers three
            //     times per app). Counted with no proxy running: a routed site's live health reads its workload
            //     through the model cache, whose hits and misses vary from one read to the next by timing alone, and
            //     no site is added here. A stack's services are apps of their own, made from their stack.
            ServerMain.adoptProxyServer(previous);
            proxy.stop();
            proxy = null;
            Runnable tiles = () -> {
                AccessContext viewer = TenantConduits.operator();
                DashboardStats.read(admin, AppDirectory.read(admin, viewer), viewer);
            };
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource());
            stackService(stacks, stack(stacks, PREFIX + "stack-0", StackModel.STATUS_ACTIVE, local), "web", local);
            DatasourceProbe.Statements few = warmStatements(probe, tiles);
            for (int i = 1; i <= 2; i++) {
                instances.add(instance(PREFIX + "more-" + i, local));
            }
            few.requireFlat(warmStatements(probe, tiles), "step 10: THE ASSERTION, the tiles read flat as apps grow");
            for (int i = 1; i <= 2; i++) {
                hosts.add(HostFixtures.admittedDockerHost(PREFIX + "host-" + i, 16L * 1024));
                instances.add(instance(PREFIX + "on-host-" + i, hosts.getLast()));
            }
            few.requireFlat(warmStatements(probe, tiles), "step 10: THE ASSERTION, and as hosts grow");
            for (int i = 1; i <= 2; i++) {
                Row grownStack = stack(stacks, PREFIX + "stack-" + i, StackModel.STATUS_ACTIVE, local);
                stackService(stacks, grownStack, "web", local);
                stackService(stacks, grownStack, "worker", local);
            }
            few.requireFlat(warmStatements(probe, tiles), "step 10: THE ASSERTION, and as stacks grow");
            String grown = adminGet("/admin/dashboard").body();
            assertThat(tile(grown, "servers")).as("step 10: each server counted by its own verdict")
                .contains(">3<").contains("1 takes no new apps").doesNotContain("take new apps");
            assertThat(tile(grown, "apps")).as("step 10: every app counted, each stack's service one")
                .contains(">11<");
            assertThat(AppDirectory.read(admin, TenantConduits.operator()).stream()
                    .filter(app -> app.cells().name().startsWith(PREFIX + "stack-1-"))
                    .map(app -> app.cells().name() + "@" + app.cells().madeFrom()).toList())
                .as("step 10: a stack's services are apps, made from their stack")
                .containsExactlyInAnyOrder(PREFIX + "stack-1-web@Stack " + PREFIX + "stack-1",
                    PREFIX + "stack-1-worker@Stack " + PREFIX + "stack-1");
            assertThat(AppDirectory.read(admin, TenantConduits.operator()).stream()
                    .filter(app -> app.cells().name().startsWith(PREFIX + "on-host-"))
                    .map(app -> app.cells().name() + "@" + app.cells().host()).toList())
                .as("step 10: each app names the host it runs on")
                .containsExactlyInAnyOrder(PREFIX + "on-host-1@" + PREFIX + "host-1",
                    PREFIX + "on-host-2@" + PREFIX + "host-2");
        } finally {
            ServerMain.adoptProxyServer(previous);
            if (proxy != null) {
                proxy.stop();
            }
            for (Row site : sites) {
                HardDeletes.row(Models.get(SiteModel.class), Models.get(SiteModel.class)
                        .findById(site.get(SiteModel.ID)));
            }
            for (int i = stacks.size() - 1; i >= 0; i--) {
                stacks.get(i).run();
            }
            for (Row instance : instances) {
                HardDeletes.row(Models.get(InstanceModel.class), instance);
            }
            for (int host : hosts) {
                HardDeletes.row(Models.get(HostModel.class), Models.get(HostModel.class).findById(host));
            }
            captured.restore();
        }
    }

    @Test
    @Timeout(120)
    void oneCauseIsOneItemCarryingItsRootsAction() throws Exception {
        HostFixtures.LocalHostState captured = HostFixtures.captureLocal();
        ProxyServer previous = ServerMain.getProxyServer();
        Boolean forceHttps = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.FORCE_HTTPS);
        Boolean letsEncrypt = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED);
        ProxyServer proxy = null;
        List<Row> instances = new ArrayList<>();
        List<Row> sites = new ArrayList<>();
        List<Row> hosts = new ArrayList<>();
        SystemTaskHistoryModel registeredHistory = null;
        try {
            // Nothing holds an app back here: the local host takes new apps, so every root below is the app's own.
            HostFixtures.makeLocalPlaceable(16L * 1024);
            int local = HostModel.localHostId();
            Row crashed = instance(PREFIX + "crashed", local);
            crashed.set(InstanceModel.STATUS, InstanceModel.STATUS_ERROR);
            Models.get(InstanceModel.class).save(crashed);
            instances.add(crashed);
            Row shop = setupInstanceSite(PREFIX + "shop", PREFIX + "shop", crashed.get(InstanceModel.ID));
            sites.add(shop);
            addDomain(shop, "shop.d11.test", "exact", null, false);
            Row application = application(PREFIX + "api", local);
            instances.add(application);
            Row api = setupInstanceSite(PREFIX + "api-site", PREFIX + "api-site", application.get(InstanceModel.ID));
            sites.add(api);
            addDomain(api, "api.d11.test", "exact", null, false);
            failedRelease(application.get(InstanceModel.ID), "the health probe never answered on port 3000");
            proxy = startProxy();
            ServerMain.adoptProxyServer(proxy);
            AttentionSubject workload = AttentionSubject.instance(crashed.get(InstanceModel.ID));

            // 1. A crashed workload behind a website: the site's verdict names the workload as its
            //    cause, so unfolded there are two items, the workload's (the root, saying what it keeps from its
            //    site's visitors) and the site's (caused by it)...
            assertThat(AppHealth.siteReading(fresh(shop)).cause())
                .as("step 1: the site's verdict names its workload as the cause").isEqualTo(workload);
            List<AttentionItem> unfolded = AttentionCollector.collect();
            AttentionItem root = rootOf(unfolded, workload);
            assertThat(root).as("step 1: the crashed workload is a root").isNotNull();
            assertThat(say(root.title())).as("step 1: titled by what happened, in the verdict's words")
                .isEqualTo(PREFIX + "crashed stopped after an error");
            assertThat(root.title().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 1: in Dutch too").isEqualTo(PREFIX + "crashed is gestopt na een fout");
            assertThat(say(root.action())).as("step 1: with the workload's action").isEqualTo("Open the console");
            assertThat(say(root.heldBack())).as("step 1: saying what it keeps from its site's visitors")
                .isEqualTo("Visitors of its site get an error page");
            assertThat(causedBy(unfolded, workload)).as("step 1: unfolded, the site's item is caused by it")
                .singleElement().satisfies(item -> assertThat(say(item.title()))
                    .as("step 1: naming the app as the Apps list does, its workload's name")
                    .isEqualTo("Visitors of " + PREFIX + "crashed get an error page"));

            // 2. ...and folded, the band draws the cause once: the workload's item with its action, never the site's.
            List<AttentionItem> band = DashboardAttention.read(unfolded, true).attention();
            assertThat(rootOf(band, workload)).as("step 2: the band keeps the workload's item").isNotNull();
            assertThat(causedBy(band, workload)).as("step 2: and folds the site's error page under it").isEmpty();
            String dashboard = adminGet("/admin/dashboard").body();
            assertThat(dashboard).as("step 2: the rendered dashboard says it once, at its root")
                .contains("Visitors of its site get an error page")
                .doesNotContain("Visitors of " + PREFIX + "crashed get an error page");

            // 3. A failed deploy of an application that does not run is the same shape: the deploy's item is the
            //    root, with its way to the deploy, and the application's site folds under it.
            AttentionSubject deployed = AttentionSubject.instance(application.get(InstanceModel.ID));
            AttentionItem deploy = rootOf(unfolded, deployed);
            assertThat(deploy).as("step 3: the failed deploy is a root").isNotNull();
            assertThat(say(deploy.title())).as("step 3: titled by what happened")
                .isEqualTo(PREFIX + "api's last deploy failed");
            assertThat(say(deploy.action())).as("step 3: with the deploy's action").isEqualTo("See the deploy");
            assertThat(say(deploy.detail())).as("step 3: saying why it failed")
                .isEqualTo("the health probe never answered on port 3000");
            assertThat(causedBy(unfolded, deployed)).as("step 3: unfolded, its site's item names it").hasSize(1);
            assertThat(causedBy(band, deployed)).as("step 3: folded, it does not").isEmpty();

            // 4. A stopped workload raises no item of its own, so its site's error page is the only item, never
            //    hidden: a fold needs a shown root.
            crashed.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            Models.get(InstanceModel.class).save(crashed);
            List<AttentionItem> stopped = DashboardAttention.read(AttentionCollector.collect(), true).attention();
            assertThat(rootOf(stopped, workload)).as("step 4: a stopped workload is no item of its own").isNull();
            assertThat(causedBy(stopped, workload)).as("step 4: so its site's error page stays, once").hasSize(1);

            // 5. An address forced to HTTPS without a certificate is the root of its site's error page wherever HTTPS
            //    is served (here: no proxy in this process, so the stored rows decide): the site's verdict names that
            //    address, and the address's own item is about it.
            Row docs = setupSite("hohenheim:static", PREFIX + "docs", PREFIX + "docs", Map.of("root_path", "/tmp"));
            sites.add(docs);
            Row forced = forcedDomain(docs, "docs.d11.test");
            AttentionSubject address = AttentionSubject.address(forced.get(SiteDomainModel.ID));
            ServerMain.adoptProxyServer(null);
            assertThat(AppHealth.siteReading(fresh(docs)).cause())
                .as("step 5: the site's verdict names the forced address as its cause").isEqualTo(address);
            List<AttentionItem> forcedItems = new ArrayList<>();
            ProxyAttention.forcedWithoutCertificate(forcedItems);
            ServerMain.adoptProxyServer(proxy);
            assertThat(rootOf(forcedItems, address)).as("step 5: the address's own item is that root").isNotNull();

            // 6. HTTPS cannot be served at all (no certificate is stored): one item says why in words, and names
            //    each site sent to HTTPS by what sends it there, never claiming a site forces what the setting
            //    forces (a catch-all and a certified name were once listed as sites "that force SSL").
            Row catchAll = setupSite("hohenheim:static", PREFIX + "catch-all", PREFIX + "catch-all",
                Map.of("root_path", "/tmp"));
            sites.add(catchAll);
            addDomain(catchAll, "**.d11.test", "wildcard", null, false);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.FORCE_HTTPS, true);
            proxy.reload();
            List<AttentionItem> https = new ArrayList<>();
            ProxyAttention.httpsUnavailableWithForceSsl(https);
            assertThat(https).as("step 6: HTTPS that cannot be served raises one item").hasSize(1);
            assertThat(say(https.get(0).detail())).as("step 6: saying why in words")
                .isEqualTo("No certificate is stored yet, so nothing can be answered over HTTPS.");
            assertThat(say(https.get(0).heldBack())).as("step 6: naming each site by what sends it to HTTPS")
                .isEqualTo("Visitors of " + PREFIX + "docs get an error page: their addresses force HTTPS. So do "
                    + "visitors of " + PREFIX + "catch-all: the Force HTTPS setting sends them there.");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.FORCE_HTTPS, false);
            List<AttentionItem> ownOnly = new ArrayList<>();
            ProxyAttention.httpsUnavailableWithForceSsl(ownOnly);
            assertThat(say(ownOnly.get(0).heldBack())).as("step 6: without the setting only the forcing site is named")
                .isEqualTo("Visitors of " + PREFIX + "docs get an error page: their addresses force HTTPS.");

            // 6b. That one cause is shown once, at its root (the dashboard once said it twice): the item is about the
            //     installation's HTTPS, the site's verdict names it as the cause instead of its address, the address
            //     raises no item of its own, and folded, the site's error page leaves the band.
            AttentionSubject httpsRoot = AttentionSubject.httpsTermination();
            assertThat(ownOnly.get(0).about()).as("step 6b: HTTPS is unavailable is about the installation's HTTPS")
                .isEqualTo(httpsRoot);
            assertThat(AppHealth.siteReading(fresh(docs)).cause())
                .as("step 6b: while no HTTPS is served, the forced site's cause is that, not its address")
                .isEqualTo(httpsRoot);
            List<AttentionItem> silent = new ArrayList<>();
            ProxyAttention.forcedWithoutCertificate(silent);
            assertThat(silent).as("step 6b: the address raises no item of its own meanwhile").isEmpty();
            AttentionItem siteItem = new AttentionItem(AttentionSeverity.ERROR, "globe",
                Microcopy.literal("Visitors of " + PREFIX + "docs get an error page"), null, null, null)
                .causedBy(AppHealth.siteReading(fresh(docs)).cause());
            assertThat(DashboardAttention.fold(List.of(), List.of(ownOnly.get(0), siteItem)).attention())
                .as("step 6b: folded, the site's error page leaves the band and its root stays")
                .containsExactly(ownOnly.get(0));
            List<AttentionItem> httpsBand = DashboardAttention.read(AttentionCollector.collect(), true).attention();
            assertThat(rootOf(httpsBand, httpsRoot)).as("step 6b: the dashboard's band keeps the root").isNotNull();
            assertThat(causedBy(httpsBand, httpsRoot)).as("step 6b: and no site it keeps from visitors").isEmpty();

            // 6c. Let's Encrypt switched off (a fresh install without an admin e-mail leaves it so): one quiet line
            //     about this server, on its page, naming the setting and the tool that switch it on; nothing on.
            List<AttentionItem> acme = new ArrayList<>();
            ProxyAttention.letsEncryptOff(acme);
            assertThat(acme).as("step 6c: nothing while it is on").isEmpty();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, false);
            ProxyAttention.letsEncryptOff(acme);
            AttentionItem off = rootOf(acme, AttentionSubject.host(local));
            assertThat(off).as("step 6c: one item about this server").isNotNull();
            assertThat(acme).as("step 6c: and only that one").hasSize(1);
            assertThat(off.severity()).as("step 6c: a quiet line").isEqualTo(AttentionSeverity.INFO);
            assertThat(say(off.detail())).as("step 6c: naming the setting and the tool")
                .contains("lets_encrypt_enabled").contains("lets_encrypt_email").contains("settings_https_set");
            assertThat(off.detail().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 6c: in Dutch too").contains("lets_encrypt_enabled").contains("settings_https_set");
            assertThat(off.target().toUrl()).as("step 6c: opening the HTTPS settings").contains("#");
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED))
                .as("step 6c: the item changes nothing").isFalse();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);

            // 7. A failing task reads by its worded name, with why its last run failed (never a class name or a
            //    stack trace) and the way to that run, whose page offers Run now.
            if (Models.get(SystemTaskHistoryModel.MODEL_ID) == null) {
                registeredHistory = new SystemTaskHistoryModel(Datasources.getDefault());
                Models.registerInstance(registeredHistory);
            }
            // The run's error is what the scheduler stores of a real sweep failure: its class, message and trace.
            IsolationFindings.IsolationUnresolved unresolved = catchThrowableOfType(
                IsolationFindings.IsolationUnresolved.class,
                () -> VerifyWorkloadIsolation.report(List.of(new VerifyWorkloadIsolation.HostOutcome("local", false,
                    List.of(), List.of(), List.of(), List.of("per-workload enforcement is off "
                        + "(security.nftables_enabled); 1 workload network can be neither verified nor repaired"),
                    IsolationFindings.enforcementOff(1)))).publish());
            IsolationFindings.forgetTransitionStateForTest(VerifyWorkloadIsolation.SWEEP);
            Row run = failedRun(VerifyWorkloadIsolation.ID.toString(), unresolved.getClass().getName() + ": "
                + unresolved.getMessage() + "\n    at be.elevenways.Example.run(Example.java:1)");
            List<AttentionItem> tasks = new ArrayList<>();
            AttentionCollector.failedTasks(tasks);
            AttentionItem task = tasks.stream().filter(item -> item.target() != null && item.target().toUrl()
                .equals("/admin/task-runs/" + run.get(SystemTaskHistoryModel.ID) + "/open")).findFirst().orElse(null);
            assertThat(task).as("step 7: the failed run raises an item leading to that run").isNotNull();
            assertThat(say(task.title())).as("step 7: titled by the task's worded name")
                    .isEqualTo("Check app isolation failed");
            assertThat(task.title().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 7: in Dutch too").isEqualTo("Isolatie van apps controleren is mislukt");
            assertThat(say(task.detail())).as("step 7: with the finding in words, never the sweep's tokens")
                .isEqualTo("Could not confirm that what runs on local is kept apart: per-app firewall rules are "
                    + "switched off there, so its 1 app network can be neither checked nor repaired")
                .doesNotContain("UNCONFIRMED").doesNotContain("security.nftables_enabled");
            assertThat(unresolved.findings()).as("step 7: the token alerts and tests key on stays in the raw reading")
                .singleElement().asString().contains("isolation UNCONFIRMED");
            assertThat(say(task.action())).as("step 7: and the way to the run").isEqualTo("Show the run");

            // 8. A host whose key nobody confirmed takes no new apps: the refusal is worded (no quotes, no
            //    jargon), in en and nl, and its remedy is the item's action, the host page's key confirmation.
            Row phoenix = sshHost(PREFIX + "phoenix");
            hosts.add(phoenix);
            AttentionSubject phoenixHost = AttentionSubject.host(phoenix.get(HostModel.ID));
            List<AttentionItem> hostItems = new ArrayList<>();
            HostAttention.hostsTakingNoApps(hostItems);
            AttentionItem keyItem = rootOf(hostItems, phoenixHost);
            assertThat(keyItem).as("step 8: the host is raised").isNotNull();
            assertThat(keyItem.detail().key()).as("step 8: for its unconfirmed key").isEqualTo("host_key_unverified");
            assertThat(say(keyItem.detail())).as("step 8: in words")
                .isEqualTo("Nobody has confirmed the host key of " + PREFIX + "phoenix yet, so Hohenheim cannot be "
                    + "sure it is talking to that machine; compare the key and confirm it first")
                .doesNotContain("'");
            assertThat(keyItem.detail().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 8: and in Dutch").contains("hostsleutel van " + PREFIX + "phoenix");
            assertThat(say(keyItem.action())).as("step 8: its remedy is the action").isEqualTo("Confirm its host key");
            assertThat(keyItem.target().toUrl()).as("step 8: on the host's page")
                .isEqualTo("/admin/hosts/" + phoenix.get(HostModel.ID) + "/open");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.FORCE_HTTPS, forceHttps);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED,
                letsEncrypt == null || letsEncrypt);
            ServerMain.adoptProxyServer(previous);
            if (proxy != null) {
                proxy.stop();
            }
            if (registeredHistory != null) {
                Models.unregisterInstance(registeredHistory);
            }
            for (Row site : sites) {
                HardDeletes.row(Models.get(SiteModel.class), Models.get(SiteModel.class)
                        .findById(site.get(SiteModel.ID)));
            }
            for (Row instance : instances) {
                HardDeletes.row(Models.get(InstanceModel.class), instance);
            }
            for (Row host : hosts) {
                HardDeletes.row(Models.get(HostModel.class), host);
            }
            captured.restore();
        }
    }

    @Test
    @Timeout(90)
    void whatAnAlertSaidOnceStaysOnTheDashboardAtItsRoot() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. A certificate expiring within the alert's window (CERT_EXPIRING) is an item for as long as it does:
            //    an upload that never renews, and a Let's Encrypt one whose renewal failed, each saying so; one that
            //    expires later raises nothing.
            Row upload = certificate(cleanup, PREFIX + "upload", CertificateModel.PROVIDER_CUSTOM, false, 5, null);
            certificate(cleanup, PREFIX + "stuck", CertificateModel.PROVIDER_LETSENCRYPT, true, 10,
                "too many requests");
            certificate(cleanup, PREFIX + "later", CertificateModel.PROVIDER_CUSTOM, false, 40, null);
            List<AttentionItem> certificates = new ArrayList<>();
            ProxyAttention.expiringCertificates(certificates);
            assertThat(mine(certificates)).as("step 1: the two expiring certificates, not the later one").hasSize(2);
            AttentionItem uploaded = titled(certificates, "The certificate " + PREFIX + "upload expires in 5 days");
            assertThat(uploaded.title().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 1: in Dutch too").isEqualTo("Het certificaat " + PREFIX + "upload verloopt over 5 dagen");
            assertThat(say(uploaded.detail())).as("step 1: an upload never renews itself")
                .isEqualTo("It does not renew itself: upload a new one, or get one from Let's Encrypt.");
            assertThat(say(uploaded.action())).as("step 1: with the way to it").isEqualTo("Check the certificate");
            assertThat(uploaded.target().toUrl()).as("step 1: its own page")
                .isEqualTo(CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.CERTIFICATES,
                    upload.get(CertificateModel.ID)).toUrl());
            assertThat(say(titled(certificates, "The certificate " + PREFIX + "stuck expires in 10 days").detail()))
                .as("step 1: a renewal that failed says why").isEqualTo("Renewing it failed: too many requests");

            // 2. A stack whose services all stopped after a good deploy (STACK_HEALTH) stopped after an error, never
            //    "its last deploy failed"; one running in part says so. Both lead to the stack's services, and the
            //    stack's own verdict (its Apps row) says the same.
            int local = HostModel.localHostId();
            Row failed = stack(cleanup, PREFIX + "stack-failed", StackModel.STATUS_FAILED, local);
            Row degraded = stack(cleanup, PREFIX + "stack-degraded", StackModel.STATUS_DEGRADED, local);
            List<AttentionItem> stacks = new ArrayList<>();
            StackAttention.unhealthyStacks(stacks);
            AttentionItem stopped = titled(stacks, PREFIX + "stack-failed stopped after an error");
            assertThat(stopped.severity()).as("step 2: a stopped stack is an error").isEqualTo(AttentionSeverity.ERROR);
            assertThat(say(stopped.detail())).as("step 2: saying none of its services runs")
                .isEqualTo("None of its services is running.");
            assertThat(say(stopped.action())).as("step 2: with the way to it")
                .isEqualTo("Open " + PREFIX + "stack-failed");
            assertThat(stopped.target().toUrl()).as("step 2: its services")
                .isEqualTo("/admin/stacks/" + failed.get(StackModel.ID) + "/page/services");
            assertThat(say(AppHealth.stackHealth(failed).headline())).as("step 2: its verdict says the same")
                .isEqualTo("Stopped after an error");
            AttentionItem part = titled(stacks, "Part of " + PREFIX + "stack-degraded is not running");
            assertThat(part.severity()).as("step 2: a stack running in part is a warning")
                .isEqualTo(AttentionSeverity.WARNING);
            assertThat(say(part.detail())).as("step 2: in its verdict's words")
                .isEqualTo(say(AppHealth.stackHealth(degraded).detail()));

            // 3. Automatic bans paused (AUTO_BAN_BUDGET_EXHAUSTED): an item while the last hour spent the budget, in
            //    the alert's words, leading to the blocked addresses; nothing while there is room.
            AttentionItem paused = FirewallAttention.autoBanBudget(new BanService.AutoBanBudget(50, 50, 3));
            assertThat(paused).as("step 3: a spent budget raises an item").isNotNull();
            assertThat(say(paused.title())).as("step 3: titled as the alert").isEqualTo("Bans of possible visitors are paused");
            assertThat(say(paused.detail())).as("step 3: saying how many the hour allows")
                .startsWith("50 addresses that may be ordinary visitors were banned in the last hour");
            assertThat(say(paused.action())).as("step 3: with the way to them").isEqualTo("Open blocked addresses");
            assertThat(paused.target().toUrl()).as("step 3: the blocked addresses").isEqualTo("/admin/bans");
            assertThat(FirewallAttention.autoBanBudget(new BanService.AutoBanBudget(50, 49, 0)))
                .as("step 3: a budget with room raises nothing").isNull();
            assertThat(BanService.INSTANCE.autoBanBudget().exhausted()).as("step 3: the live budget has room here")
                .isFalse();
            AttentionItem waiting = FirewallAttention.sharedBanBudget(new BanService.AutoBanBudget(50, 50, 1));
            assertThat(waiting).as("step 3: the bans of the other servers have a budget of their own").isNotNull();
            assertThat(say(waiting.title())).as("step 3").isEqualTo("Bans from the other servers are waiting");
            assertThat(say(waiting.detail())).as("step 3").startsWith("50 bans were made in the last hour over what"
                + " your other servers reported");

            // 4. A database moved to a shared engine whose old engine could not be removed (DATABASE_MOVE_LEFTOVER):
            //    an item naming the leftover and its host for as long as it lives, leading to the database; none while
            //    the database still uses it.
            Row moved = database(cleanup, PREFIX + "moved");
            int movedId = moved.get(DatabaseModel.ID);
            EngineHandles.plant(movedId, PREFIX + "moved", "mysql", InstanceModel.STATUS_RUNNING);
            Row leftover = OwnedInstances.soleOwnedBy(DatabaseModel.MODEL_ID, movedId);
            assertThat(leftover).as("step 4: the dedicated engine is planted").isNotNull();
            cleanup.add(() -> OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
                movedId, () -> HardDeletes.row(Models.get(InstanceModel.class), leftover)));
            List<AttentionItem> before = new ArrayList<>();
            DatabaseAttention.moveLeftovers(before);
            assertThat(mine(before)).as("step 4: a database using its own engine leaves nothing over").isEmpty();
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(movedId))
                .assign(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED).bypassBehaviours().updateAll();
            List<AttentionItem> after = new ArrayList<>();
            DatabaseAttention.moveLeftovers(after);
            assertThat(mine(after)).as("step 4: a moved database with no engine to run on is one item, its own")
                .isEmpty();
            List<AttentionItem> databases = new ArrayList<>();
            DatabaseAttention.failedDatabases(databases);
            AttentionItem left = titled(databases, "Database " + PREFIX + "moved is not running");
            assertThat(left.about()).as("step 4: the database is the root")
                    .isEqualTo(AttentionSubject.database(movedId));
            assertThat(say(left.detail())).as("step 4: saying why it does not run")
                .isEqualTo("It has no database server to run on");
            assertThat(say(left.note())).as("step 4: and, under it, the leftover and its host")
                .isEqualTo("Its old database server " + leftover.get(InstanceModel.NAME) + " on "
                    + HostModel.nameOf(local)
                    + " could not be removed and still holds its port, memory and a copy of the data.");
            assertThat(say(left.action())).as("step 4: with the way to the database").isEqualTo("Open the database");

            // 4b. The leftover's own refused start is the database's too: removing it is the fix, so its item
            //     names the database as its root and Needs attention draws the database alone.
            int leftoverId = leftover.get(InstanceModel.ID);
            OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, movedId, () ->
                stopped(leftoverId, HohenheimActivityAction.WORKLOAD_ISOLATION_REFUSED, null));
            List<AttentionItem> crashed = new ArrayList<>();
            InstanceAttention.crashedInstances(crashed);
            AttentionItem leftoverStop = titled(crashed, leftover.get(InstanceModel.NAME) + " could not be started");
            assertThat(leftoverStop.causedBy()).as("step 4b: the leftover's stop is caused by its database")
                .isEqualTo(AttentionSubject.database(movedId));
            List<String> band = DashboardAttention.band(AttentionCollector.collect()).stream()
                .map(item -> say(item.title())).toList();
            assertThat(band).as("step 4b: the band draws the database, not the leftover's stop")
                .contains(say(left.title()))
                .doesNotContain(say(leftoverStop.title()));

            // 4c. A certificate handed to an app whose renewal did not reach it (CERT_RENEWAL_FAILED): an item naming
            //     the name and the app, the failure in its own words, leading to the app's Network tab; none while the
            //     last renewal reached it.
            Row handed = certificate(cleanup, PREFIX + "handed", CertificateModel.PROVIDER_CUSTOM, false, 40, null);
            Row handedApp = instance(PREFIX + "handed-app", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), handedApp));
            Row handOver = Models.get(CertificateHandOverModel.class).createEmptyRow();
            handOver.set(CertificateHandOverModel.INSTANCE_ID, handedApp.get(InstanceModel.ID));
            handOver.set(CertificateHandOverModel.CERTIFICATE_ID, handed.get(CertificateModel.ID));
            handOver.set(CertificateHandOverModel.NAME, "handed.d13b.test");
            handOver.set(CertificateHandOverModel.FOLDER, "/certs");
            handOver.set(CertificateHandOverModel.ON_RENEWAL, "restart");
            Models.get(CertificateHandOverModel.class).save(handOver);
            cleanup.add(() -> HardDeletes.row(Models.get(CertificateHandOverModel.class), handOver));
            String notReachedTitle = "The certificate for handed.d13b.test did not reach app " + PREFIX + "handed-app";
            List<AttentionItem> reached = new ArrayList<>();
            InstanceAttention.failedCertificateHandOvers(reached);
            assertThat(reached.stream().map(item -> say(item.title())).toList())
                .as("step 4c: a hand-over whose renewal reached its app raises nothing")
                .doesNotContain(notReachedTitle);
            String why = "The server of app " + PREFIX + "handed-app did not answer, so whether the app holds the"
                + " certificate's files is not known.";
            handOver.set(CertificateHandOverModel.RENEWAL_ERROR, why);
            handOver.set(CertificateHandOverModel.RENEWAL_FAILED_AT, Now.instant());
            Models.get(CertificateHandOverModel.class).save(handOver);
            List<AttentionItem> handOvers = new ArrayList<>();
            InstanceAttention.failedCertificateHandOvers(handOvers);
            AttentionItem notReached = titled(handOvers, notReachedTitle);
            assertThat(List.of(notReached.severity().name(), say(notReached.detail()), say(notReached.action()),
                    notReached.target().toUrl()))
                .as("step 4c: THE ASSERTION, an error saying why, leading to the app's Network tab")
                .containsExactly(AttentionSeverity.ERROR.name(), why, "Open the app's Network tab",
                    CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, handedApp.get(InstanceModel.ID),
                        HohenheimSlugs.Tab.NETWORK).toUrl());
            assertThat(notReached.title().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 4c: in Dutch too")
                .isEqualTo("Het certificaat voor handed.d13b.test bereikte app " + PREFIX + "handed-app niet");

            // 5. The dashboard's collector gathers each of them.
            List<String> collected = AttentionCollector.collect().stream().map(item -> say(item.title())).toList();
            assertThat(collected).as("step 5: every one of them reaches Needs attention")
                .contains(say(uploaded.title()), say(stopped.title()), say(part.title()), say(left.title()),
                    notReachedTitle);
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    @Test
    @Timeout(90)
    void aHostWithoutPerAppFirewallRulesIsTheOneRootOfWhatItRefused() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        int local = HostModel.localHostId();
        AttentionSubject localHost = AttentionSubject.host(local);
        String host = HostModel.nameOf(local);
        boolean[] enforced = {false};
        WorkloadNetworkPolicy.overrideForTest(new WorkloadNetworkPolicy((args, stdin) -> {
            throw new AssertionError("the dashboard never runs nft");
        }, () -> enforced[0]));
        cleanup.add(() -> WorkloadNetworkPolicy.overrideForTest(null));
        HostFixtures.LocalHostState captured = HostFixtures.captureLocal();
        cleanup.add(captured::restore);
        try {
            // Local takes new apps, so nothing but its firewall rules holds the app back.
            HostFixtures.makeLocalPlaceable(16L * 1024);

            // 1. The deploy lane's refusal for switched-off enforcement is typed, also when another failure wraps it,
            // so
            //    a start it refused records that host fact (WORKLOAD_ISOLATION_REFUSED) instead of the English.
            assertThat(IsolationUnenforceable.in(new IOException("create failed",
                new IsolationUnenforceable("REFUSED to deploy 'x-net'")))).as("step 1: the refusal is typed").isTrue();
            assertThat(IsolationUnenforceable.in(new IOException("pull failed")))
                .as("step 1: any other failure is not it").isFalse();
            IOException first = new IOException("first");
            IOException second = new IOException("second", first);
            first.initCause(second);
            assertThat(IsolationUnenforceable.in(first)).as("step 1: a two-link cause cycle is read once, not forever")
                .isFalse();

            // 2. An app whose start local refused for it reads "could not be started", says why in words (never the
            //    refusal's setting keys), and names local as its root; its own verdict reads the same.
            Row app = instance(PREFIX + "unisolated", local);
            int appId = app.get(InstanceModel.ID);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), app));
            stopped(appId, HohenheimActivityAction.WORKLOAD_ISOLATION_REFUSED, null);
            List<AttentionItem> crashed = new ArrayList<>();
            InstanceAttention.crashedInstances(crashed);
            AttentionItem refused = titled(crashed, PREFIX + "unisolated could not be started");
            assertThat(say(refused.detail())).as("step 2: why, in words")
                .isEqualTo("Per-app firewall rules are switched off on " + host + ", so it may not start there.");
            assertThat(refused.causedBy()).as("step 2: its root is local").isEqualTo(localHost);
            RecordHealth verdict = AppHealth.instances(false)
                .read(Models.get(InstanceModel.class).findById(appId), TenantConduits.operator());
            assertThat(say(verdict.headline())).as("step 2: its verdict reads a failed start")
                    .isEqualTo("Could not start");
            assertThat(say(verdict.detail())).as("step 2: for the same reason").isEqualTo(say(refused.detail()));

            // 3. local is ONE item, the root: the condition in words, the setting and the sudo need as its technical
            //    note, what it held back, and the way to the setting.
            AttentionItem root = AttentionCollector.hosts().stream()
                .filter(item -> localHost.equals(item.about()) && say(item.title()).startsWith("Per-app firewall"))
                .findFirst().orElse(null);
            assertThat(root).as("step 3: local raises the item").isNotNull();
            assertThat(say(root.title())).as("step 3: titled by the condition")
                .isEqualTo("Per-app firewall rules are switched off on " + host);
            assertThat(root.title().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 3: in Dutch too").isEqualTo("Firewallregels per app staan uit op " + host);
            assertThat(say(root.detail())).as("step 3: saying what it means")
                .isEqualTo("An app that needs its own network may not start there, and the isolation of the apps "
                    + "that run there cannot be checked.");
            assertThat(say(root.note())).as("step 3: with the technical words under it")
                .isEqualTo("Technically: the setting security.nftables_enabled is off; switching it on needs "
                    + "passwordless sudo for nft on " + host + ".");
            assertThat(say(root.heldBack())).as("step 3: and the start it refused").isEqualTo("1 app could not start");
            assertThat(root.severity()).as("step 3: an app that cannot start is an error")
                .isEqualTo(AttentionSeverity.ERROR);
            assertThat(say(root.action())).as("step 3: leading to the setting").isEqualTo("Open settings");
            assertThat(root.target().toUrl()).as("step 3: on the settings page").startsWith("/admin/settings");

            // 4. The isolation sweep that cannot check local failed for the same cause: its run names local as root.
            Row run = failedRun(VerifyWorkloadIsolation.ID.toString(), "per-app firewall rules are switched off");
            cleanup.add(() -> HardDeletes.row(Models.get(SystemTaskHistoryModel.class), run));
            List<AttentionItem> tasks = new ArrayList<>();
            AttentionCollector.failedTasks(tasks);
            AttentionItem sweep = tasks.stream().filter(item -> item.target() != null && item.target().toUrl()
                .equals("/admin/task-runs/" + run.get(SystemTaskHistoryModel.ID) + "/open")).findFirst().orElseThrow();
            assertThat(sweep.causedBy()).as("step 4: the sweep's failure is caused by local").isEqualTo(localHost);

            // 5. Needs attention draws local's item once and none of what it holds back.
            List<String> band = DashboardAttention.band(AttentionCollector.collect()).stream()
                .map(item -> say(item.title())).toList();
            assertThat(band).as("step 5: the root once").containsOnlyOnce(say(root.title()));
            assertThat(band).as("step 5: neither the refused app nor the sweep beside it")
                .doesNotContain(say(refused.title()), say(sweep.title()));

            // 6. With enforcement on, local raises nothing and the app is its own root again.
            enforced[0] = true;
            assertThat(AttentionCollector.hosts()).as("step 6: no item for local")
                .noneMatch(item -> say(item.title()).startsWith("Per-app firewall"));
            List<AttentionItem> later = new ArrayList<>();
            InstanceAttention.crashedInstances(later);
            assertThat(titled(later, PREFIX + "unisolated could not be started").causedBy())
                .as("step 6: the app stands on its own").isNull();
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /**
     * The nightly control-panel backup with no destination is not set up, never a failure: the dashboard says where
     * to choose one and the run folds under that. A real failure reads as a sentence in en and nl; the exception's
     * own text (setting paths, target lists, class names) stays in the log.
     */
    @Test
    void aControlPanelBackupWithNowhereToGoIsNotSetUpWhileARealFailureIsASentence() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        String original = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        cleanup.add(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
            original == null ? "" : original));
        try {
            if (Models.get(SystemTaskHistoryModel.MODEL_ID) == null) {
                SystemTaskHistoryModel history = new SystemTaskHistoryModel(Datasources.getDefault());
                Models.registerInstance(history);
                cleanup.add(() -> Models.unregisterInstance(history));
            }
            String nightly = BackupControlPlane.ID.toString();

            // 1. No destination chosen: its due times pass without a run, and one a person starts says nothing was
            //    backed up because no target is chosen, in en and nl.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
            assertThat(new BackupControlPlane().notSetUp()).as("step 1: THE ASSERTION, its nights pass without a run")
                .isNotNull().satisfies(missing -> assertThat(missing.key()).isEqualTo("control_plane_backup_not_set_up"));
            Row unset = failedRun(nightly, TaskRunErrors.format(nightlyOutcome()));
            cleanup.add(() -> HardDeletes.row(Models.get(SystemTaskHistoryModel.class), unset));
            AttentionItem notSetUp = runItem(unset);
            assertThat(say(notSetUp.detail())).as("step 1: the run reads as not set up, in words")
                .isEqualTo("Nothing was backed up: no backup target is chosen for the control panel yet. Choose one"
                    + " in the settings.");
            assertThat(notSetUp.detail().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 1: in Dutch too").isEqualTo("Er is niets geback-upt: er is nog geen back-updoel gekozen"
                    + " voor het controlepaneel. Kies er een in de instellingen.");

            // 2. On the dashboard it is no failure: the item saying where to choose a target is shown, and the run
            //    folds under it.
            List<AttentionItem> items = new ArrayList<>();
            AttentionCollector.controlPlaneBackupDestination(items);
            AttentionCollector.failedTasks(items);
            List<String> band = DashboardAttention.fold(List.of(), items).attention().stream()
                .map(item -> say(item.title())).toList();
            assertThat(band).as("step 2: the destination item says it").contains("Backups stay on this machine")
                .as("step 2: and no failure is drawn beside it").doesNotContain(say(notSetUp.title()));

            // 3. A destination naming no target is a real failure: a sentence naming the target, never the
            //    exception's text, in en and nl.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, PREFIX + "gone");
            assertThat(new BackupControlPlane().notSetUp()).as("step 3: a target chosen, it runs each night").isNull();
            Row failed = failedRun(nightly, TaskRunErrors.format(nightlyOutcome()));
            cleanup.add(() -> HardDeletes.row(Models.get(SystemTaskHistoryModel.class), failed));
            AttentionItem failure = runItem(failed);
            assertThat(say(failure.title())).as("step 3: titled as the task's failure")
                .isEqualTo("Back up the control panel failed");
            assertThat(say(failure.detail())).as("step 3: saying what failed in a sentence")
                .isEqualTo("The control panel could not be backed up to " + PREFIX + "gone; the server log names the"
                    + " cause.")
                .doesNotContain(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET.getPath())
                .doesNotContain("Configured targets").doesNotContain("Exception");
            assertThat(failure.detail().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 3: in Dutch too").isEqualTo("Het controlepaneel kon niet naar " + PREFIX + "gone"
                    + " geback-upt worden; het serverlogboek noemt de oorzaak.");
            List<AttentionItem> later = new ArrayList<>();
            AttentionCollector.controlPlaneBackupDestination(later);
            AttentionCollector.failedTasks(later);
            assertThat(DashboardAttention.fold(List.of(), later).attention().stream().map(item -> say(item.title())))
                .as("step 3: and the dashboard draws it").contains("Back up the control panel failed");
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /** @return what the nightly control-panel backup threw, as the scheduler catches it */
    private static Throwable nightlyOutcome() {
        Throwable thrown = catchThrowableOfType(RuntimeException.class, () -> new BackupControlPlane().executor(null));
        assertThat(thrown).as("the nightly backup cannot succeed here").isNotNull();
        return thrown;
    }

    /** @return the failed-task item leading to this run */
    private static AttentionItem runItem(Row run) {
        List<AttentionItem> tasks = new ArrayList<>();
        AttentionCollector.failedTasks(tasks);
        return tasks.stream().filter(item -> item.target() != null && item.target().toUrl()
            .equals("/admin/task-runs/" + run.get(SystemTaskHistoryModel.ID) + "/open")).findFirst().orElseThrow();
    }

    @Test
    void everyTaskAndEveryCountReadsInWords() throws Exception {
        ShippedCatalogs catalogs = new ShippedCatalogs();

        // 1. Every task the catalog holds, the framework's included, declares its worded name (core's task label),
        //    shipped in en and nl: a task without one fails here, never on the dashboard as a raw id.
        assertThat(TaskCatalog.get(VerifyWorkloadIsolation.ID)).as("step 1: the catalog is discovered").isNotNull();
        Set<String> paths = new HashSet<>();
        for (TaskDescriptor descriptor : TaskCatalog.all()) {
            Microcopy label = descriptor.declaredLabel();
            assertThat(label).as("step 1: task %s declares its label", descriptor.typePath()).isNotNull();
            for (String language : List.of("en", "nl")) {
                assertThat(catalogs.resolveSource(label.key(), LocaleChain.ofTags(language), label.filters()))
                    .as("step 1: task %s is named in %s", descriptor.typePath(), language).isNotNull();
            }
            assertThat(paths.add(descriptor.id().getPath()))
                .as("step 1: task %s's name key is its own", descriptor.typePath()).isTrue();
        }

        // 2. A sentence counting things says real plurals, in en and nl, never "(s)".
        Microcopy inUse = new HostModel.References(1, 0, 0, 2, 1)
            .describe(HohenheimMicrocopy.VIOLATIONS.of("server_in_use").withArg("name", "local"));
        assertThat(say(inUse)).as("step 2: each count in its own plural")
            .isEqualTo("Host local is still used by 1 stack, 0 databases, 0 shared database servers, 2 apps "
                + "and 1 port claim; remove or move them (release the claims) first");
        assertThat(inUse.resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
            .as("step 2: in Dutch too").contains("1 stack, 0 databases, 0 gedeelde databaseservers, 2 apps "
                + "en 1 poortclaim");
        Microcopy template = HohenheimMicrocopy.VIOLATIONS.of("template_in_use").withArg("name", "Blog");
        assertThat(say(template.withArg("count", 1))).as("step 2: one")
                .isEqualTo("Template Blog is still used by 1 app");
        assertThat(template.withArg("count", 3).resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
            .as("step 2: several, in Dutch").isEqualTo("Sjabloon Blog wordt nog gebruikt door 3 apps");

        // 3. No shipped sentence spells a pseudo-plural any more ("(s)", "(en)"); "http(s)" is a scheme, not a count.
        Pattern pseudo = Pattern.compile("[A-Za-z]\\((s|en|e|n)\\)");
        for (String language : List.of("en", "nl")) {
            try (InputStream input = DashboardAttentionJourneyTest.class
                    .getResourceAsStream("/META-INF/microcopy/" + language + ".json")) {
                assertThat(input).as("step 3: the %s catalog ships", language).isNotNull();
                String catalog = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("http(s)", "");
                Matcher found = pseudo.matcher(catalog);
                assertThat(found.find() ? catalog.substring(Math.max(0, found.start() - 60), found.end()) : null)
                    .as("step 3: the %s catalog counts in real plurals", language).isNull();
            }
        }
    }

    @Test
    @Timeout(120)
    void aProblemLeadsWithItsWordsAndItsRootWhileTheTechnicalTextFollows() throws Exception {
        HostFixtures.LocalHostState captured = HostFixtures.captureLocal();
        ProxyServer previous = ServerMain.getProxyServer();
        List<Runnable> cleanup = new ArrayList<>();
        try {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            int local = HostModel.localHostId();
            ProxyServer proxy = startProxy();
            cleanup.add(proxy::stop);
            ServerMain.adoptProxyServer(proxy);
            cleanup.add(() -> ServerMain.adoptProxyServer(previous));

            // 1. A workload whose start the daemon refused, behind an address without a certificate:
            //    its dashboard row's badge is its root, "Could not start", never the address's "No certificate".
            Row refused = instance(PREFIX + "refused", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), refused));
            int refusedId = refused.get(InstanceModel.ID);
            Row refusedSite = setupInstanceSite(PREFIX + "refused-site", PREFIX + "refused-site", refusedId);
            cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), fresh(refusedSite)));
            addDomain(refusedSite, "refused.conflict.test", "exact", null, false);
            stopped(refusedId, HohenheimActivityAction.WORKLOAD_START_FAILED,
                "Conflict. The container name /conflict is already in use");
            String dashboard = adminGet("/admin/dashboard").body();
            assertThat(appRow(dashboard, PREFIX + "refused"))
                .as("step 1: the row's badge reads the app's verdict, not its address's certificate")
                .contains("data-hh-app-verdict=\"broken\"").contains("Could not start")
                .doesNotContain("data-cert-status");

            // 2. Its item and its page say in words what that meant, the daemon's own English as the technical line
            //    after them, never the sentence the reader is given first (it once read "What refused it: ...").
            AttentionItem refusedItem = rootOf(AttentionCollector.collect(), AttentionSubject.instance(refusedId));
            assertThat(refusedItem).as("step 2: the failed start is a root").isNotNull();
            assertThat(say(refusedItem.title())).as("step 2: titled by what happened")
                .isEqualTo(PREFIX + "refused could not be started");
            assertThat(say(refusedItem.detail())).as("step 2: its detail is the worded meaning")
                .isEqualTo("It never got to run.");
            assertThat(say(refusedItem.note())).as("step 2: the daemon's text is the technical line")
                .isEqualTo("Technically: Conflict. The container name /conflict is already in use");
            assertThat(refusedItem.note().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 2: in Dutch, the stored text kept as it is")
                .isEqualTo("Technisch: Conflict. The container name /conflict is already in use");
            String refusedOverview = adminGet("/admin/instances/" + refusedId + "/page/overview").body();
            assertThat(refusedOverview).as("step 2: the page's band reads the words")
                .contains("Could not start")
                .doesNotContain("What refused it");
            InOrder.assertThat(refusedOverview).as("step 2: the page's band reads the words, then the technical text")
                .contains("It never got to run.",
                    "Technically: Conflict. The container name /conflict is already in use");

            // 3. A crash whose automatic restart the start gates refused is recorded as that, so the app does not
            //    read "Not running" with no reason: stopped after an error, the refusal as its technical line.
            Row restart = instance(PREFIX + "restart", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), restart));
            int restartId = restart.get(InstanceModel.ID);
            stopped(restartId, HohenheimActivityAction.WORKLOAD_RESTART_REFUSED, "App quota reached");
            AttentionItem restartItem = rootOf(AttentionCollector.collect(), AttentionSubject.instance(restartId));
            assertThat(restartItem).as("step 3: the refused restart is a root").isNotNull();
            assertThat(List.of(say(restartItem.title()), say(restartItem.detail()), say(restartItem.note())))
                .as("step 3: what happened, why in words, and the gate's own words after them")
                .containsExactly(PREFIX + "restart stopped after an error",
                    PREFIX + "restart stopped and its automatic restart was refused",
                    "Technically: App quota reached");
            // 3b. One that waits for its database server says that, there and in its page's Recent.
            Row waiting = instance(PREFIX + "waiting", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), waiting));
            int waitingId = waiting.get(InstanceModel.ID);
            stopped(waitingId, HohenheimActivityAction.WORKLOAD_DATABASE_AWAITED, "Its database server is away");
            String waited = PREFIX + "waiting stopped and had to wait for its database server";
            assertThat(say(rootOf(AttentionCollector.collect(), AttentionSubject.instance(waitingId)).detail()))
                .as("step 3b: the wait, not a refusal").isEqualTo(waited);
            navigateToApp("/admin/instances/" + waitingId + "/page/overview");
            waitForHydration();
            assertThat(page.locator("main").first().innerText()).as("step 3b: Recent says it").contains(waited)
                .doesNotContain("its automatic restart was refused");
            for (int width : new int[] {390, 1440}) {
                page.setViewportSize(width, 900);
                page.screenshot(new Page.ScreenshotOptions().setFullPage(true)
                    .setPath(Path.of("build", "attention-screenshots", "waited-" + width + ".png")));
            }

            // 4. An app whose forced address has no certificate keeps the HTTPS badge: there the address IS the cause.
            Row forcedApp = instance(PREFIX + "forced", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), forcedApp));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(forcedApp.get(InstanceModel.ID)))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).bypassBehaviours().updateAll();
            Row forcedSite = setupInstanceSite(PREFIX + "forced-site", PREFIX + "forced-site",
                forcedApp.get(InstanceModel.ID));
            cleanup.add(() -> HardDeletes.row(Models.get(SiteModel.class), fresh(forcedSite)));
            forcedDomain(forcedSite, "forced.conflict.test");
            assertThat(appRow(adminGet("/admin/dashboard").body(), PREFIX + "forced"))
                .as("step 4: an app HTTPS breaks keeps the HTTPS badge, which names its cause")
                .contains("data-cert-status=\"" + CertCoverage.ERROR.token() + "\"")
                .doesNotContain("data-hh-app-verdict");

            // 5. A persistent database nobody backed up yet: the Backups tile says so under its count.
            Row database = database(cleanup, PREFIX + "unbacked");
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(database.get(DatabaseModel.ID)))
                .assign(DatabaseModel.EPHEMERAL, false).bypassBehaviours().updateAll();
            assertThat(tile(adminGet("/admin/dashboard").body(), "backups"))
                .as("step 5: a count with nothing behind it says why").contains("0 of ").contains("No copy made yet");

            // 6. A host whose last check failed reads the failure's kind in words, the transport's text after it.
            Row lost = sshHost(PREFIX + "lost");
            cleanup.add(() -> HardDeletes.row(Models.get(HostModel.class), lost));
            Models.get(HostModel.class).find().where(HostModel.ID.eq(lost.get(HostModel.ID)))
                .assign(HostModel.LAST_ERROR_KIND, "docker_absent")
                .assign(HostModel.LAST_ERROR, "bash: line 1: docker: command not found")
                .bypassBehaviours().updateAll();
            assertThat(adminGet("/admin/hosts/" + lost.get(HostModel.ID) + "/page/overview").body())
                .as("step 6: the host's last error leads with its kind, the raw text as the technical line")
                .contains("Docker not found")
                .contains("Technically: bash: line 1: docker: command not found")
                .doesNotContain(">Last error<");

            // 7. Every problem headline names its app where many apps are listed (the /manage landing's band), in en
            //    and nl: a new headline without its attention_title variant fails here, never there as a raw key.
            ShippedCatalogs catalogs = new ShippedCatalogs();
            List<String> untitled = new ArrayList<>();
            for (AppHealth.Headline headline : AppHealth.Headline.values()) {
                Microcopy title = AppHealth.titleOf(RecordHealth.broken(headline.copy().withArg("path", "/x")),
                    "probe-app");
                for (String tag : List.of("en", "nl")) {
                    String resolved = title.resolve(LocaleChain.ofTags(tag), catalogs);
                    if (!resolved.contains("probe-app")) {
                        untitled.add(tag + " " + headline + " -> '" + resolved + "'");
                    }
                }
            }
            assertThat(untitled).as("step 7: every problem headline has its naming title in en and nl").isEmpty();

            // 8. The line of apps keeping data that no schedule backs up leads to exactly those apps: the list it
            //    opens holds the two that keep a folder unscheduled, never the one a schedule backs up.
            int kept = keepingApp(cleanup, PREFIX + "kept");
            int other = keepingApp(cleanup, PREFIX + "other");
            int scheduled = keepingApp(cleanup, PREFIX + "scheduled");
            BackupLaneFixture.schedule(scheduled, PREFIX + "nightly", StepFailurePolicy.ABORT, false);
            List<AttentionItem> unscheduled = new ArrayList<>();
            InstanceAttention.unscheduledApps(unscheduled);
            String link = Objects.requireNonNull(unscheduled.getFirst().target()).toUrl();
            assertThat(link).as("step 8: the line leads to the apps list, narrowed")
                .startsWith("/admin/" + HohenheimSlugs.INSTANCES + "?");
            assertThat(adminGet(link).body())
                .as("step 8: THE ASSERTION, the list holds the apps it counts, never one a schedule backs up")
                .contains("data-row-key=\"" + kept + "\"").contains("data-row-key=\"" + other + "\"")
                .doesNotContain("data-row-key=\"" + scheduled + "\"");
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
            captured.restore();
        }
    }

    /** @return an app keeping a folder of its own, trashed by {@code cleanup} */
    private static int keepingApp(List<Runnable> cleanup, String name) {
        int id = ApiSupport.instance(name);
        BackupLaneFixture.folder(id);
        cleanup.add(() -> Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.DELETED_AT, Now.instant()).updateAll());
        return id;
    }

    @Test
    @Timeout(120)
    void anAppHeldByItsHostTellsTheHostsStoryEverywhereWhileItsOldFailureStaysInRecent() throws Exception {
        HostFixtures.LocalHostState captured = HostFixtures.captureLocal();
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. A host that is not admitted, an app on it whose earlier start failed (a container name
            //    conflict, recorded with the ERROR status it stamped) and a second app on the same host.
            HostFixtures.blockLocal();
            int local = HostModel.localHostId();
            AttentionSubject localHost = AttentionSubject.host(local);
            Row held = instance(PREFIX + "held", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), held));
            int heldId = held.get(InstanceModel.ID);
            stopped(heldId, HohenheimActivityAction.WORKLOAD_START_FAILED,
                "Conflict. The container name /hohenheim-held is already in use");
            Row second = instance(PREFIX + "held-2", local);
            cleanup.add(() -> HardDeletes.row(Models.get(InstanceModel.class), second));
            String refusal = HostModel.nameOf(local) + " is not admitted to run apps yet. Check and admit it first.";

            // 2. The verdict is the root's: it cannot start, because of the host, in a sentence that names no app.
            RecordHealth verdict = AppHealth.instances(false)
                .read(Models.get(InstanceModel.class).findById(heldId), TenantConduits.operator());
            assertThat(List.of(verdict.tone(), say(verdict.headline()), say(verdict.detail())))
                .as("step 2: the host's refusal leads, never the older failed start")
                .containsExactly(HealthTone.ATTENTION, "Cannot start yet", refusal);

            // 3. The app's page: its band reads that one verdict, which Details never says again (the state is the
            //    verdict's headline, said once, AppOverview.identity); Recent keeps the old failure.
            String page = adminGet("/admin/instances/" + heldId + "/page/overview").body();
            assertThat(page).as("step 3: the band reads the verdict in proper sentences")
                .contains("data-cms-record-health=\"attention\"").contains("Cannot start yet").contains(refusal)
                .doesNotContain("yet; Check").doesNotContain("Could not start");
            Matcher status = Pattern.compile("class=\"label\"[^>]*>(?:<!--[^>]*-->)*Status(?:<!--[^>]*-->)*</span>")
                .matcher(page);
            assertThat(status.find()).as("step 3: Details says no Status of its own").isFalse();
            assertThat(page).as("step 3: Recent still lists the old failed start")
                .contains(PREFIX + "held could not be started");

            // 4. The disabled Deploy carries the same reason through the framework's disabled-reason hint.
            int deploy = page.indexOf("data-action-id=\"hohenheim:deploy_instance\"");
            assertThat(deploy).as("step 4: the heading offers Deploy").isNotNegative();
            String trigger = page.substring(deploy, page.indexOf("</pl-tooltip>", deploy));
            Matcher hint = Pattern.compile("<pl-tooltip-content id=\"([^\"]+)\"").matcher(trigger);
            assertThat(hint.find()).as("step 4: dead, with a disabled-reason hint").isTrue();
            assertThat(trigger).as("step 4: dead").contains("disabled");
            // The hint's words are drawn in its popup panel at the end of the body, keyed by the hint's id.
            int panel = page.indexOf("id=\"" + hint.group(1) + "--panel\"");
            assertThat(panel).as("step 4: the hint has its panel").isNotNegative();
            assertThat(page.substring(panel, page.indexOf("</pb-microcopy>", panel)))
                .as("step 4: saying why in the verdict's words").contains(refusal);

            // 5. The dashboard: the failed start's item folds under the host, the one root naming both apps.
            AttentionItem heldItem = rootOf(AttentionCollector.collect(), AttentionSubject.instance(heldId));
            assertThat(heldItem).as("step 5: unfolded, the old failure still has an item").isNotNull();
            assertThat(heldItem.causedBy()).as("step 5: caused by the host").isEqualTo(localHost);
            assertThat(mine(DashboardAttention.read().attention())).as("step 5: folded, no app item of mine is drawn")
                .isEmpty();
            assertThat(heldBack(local)).as("step 5: the host holds both apps back").isGreaterThanOrEqualTo(2);

            // 6. Each app's row badge is the verdict's short words; the row's own title already names the app.
            String dashboard = adminGet("/admin/dashboard").body();
            for (String name : List.of(PREFIX + "held", PREFIX + "held-2")) {
                assertThat(appRow(dashboard, name)).as("step 6: " + name + "'s badge reads the verdict")
                    .contains("data-hh-app-verdict=\"attention\"").contains("Cannot start yet")
                    .doesNotContain(name + " cannot start yet");
            }

            // 7. Once the host takes apps again, the recorded failure is what is left: the verdict says it then.
            HostFixtures.makeLocalPlaceable(16L * 1024);
            RecordHealth after = AppHealth.instances(false)
                .read(Models.get(InstanceModel.class).findById(heldId), TenantConduits.operator());
            assertThat(say(after.headline())).as("step 7: the old failure leads once its root is gone")
                .isEqualTo("Could not start");
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
            captured.restore();
        }
    }

    /** @return one app's row of the dashboard's Apps band, up to its end */
    private static String appRow(String dashboard, String name) {
        int start = dashboard.indexOf("data-hh-dashboard-app=\"" + name + "\"");
        assertThat(start).as("the Apps band lists " + name).isNotNegative();
        return dashboard.substring(start, dashboard.indexOf("</pl-list-item>", start));
    }

    /** Stamps ERROR with its cause's stoppage as the operation guard's ERROR stamps do: on the row, then in activity. */
    private static void stopped(int instanceId, HohenheimActivityAction cause, String detail) {
        InstanceModel.withStoppage(Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR), cause, detail).bypassBehaviours().updateAll();
        History.event(Models.get(InstanceModel.class), instanceId, InstanceModel.stoppageFact(cause, detail));
    }

    private static AttentionItem titled(List<AttentionItem> items, String title) {
        return items.stream().filter(item -> say(item.title()).equals(title)).findFirst()
            .orElseThrow(() -> new AssertionError("an item is titled '" + title + "', among "
                + items.stream().map(item -> say(item.title())).toList()));
    }

    /**
     * One service of a stack and the instance it owns, generated inside its owner's scope as StackInstances writes it
     * (outside that scope the row is read-only), named as a deployed service's instance is: the stack's name, then
     * the service's.
     */
    private static void stackService(List<Runnable> cleanup, Row stack, String name, int serverId) {
        StackServiceModel services = Models.get(StackServiceModel.class);
        Row service = services.createEmptyRow();
        service.set(StackServiceModel.STACK_ID, stack.get(StackModel.ID));
        service.set(StackServiceModel.NAME, name);
        service.set(StackServiceModel.IMAGE, "nginx");
        service.set(StackServiceModel.ENABLED, false);
        services.save(service);
        cleanup.add(() -> HardDeletes.row(services, service));
        cleanup.add(ApiSupport.ownedInstance(StackInstances.SOURCE, StackServiceModel.MODEL_ID,
            service.get(StackServiceModel.ID), "hohenheim:stack_service", stack.get(StackModel.NAME) + "-" + name,
            serverId));
    }

    private static Row certificate(List<Runnable> cleanup, String name, String provider, boolean autoRenew, int days,
                                   String renewalError) {
        CertificateModel certificates = Models.get(CertificateModel.class);
        Row row = certificates.createEmptyRow();
        row.set(CertificateModel.NICE_NAME, name);
        row.set(CertificateModel.PROVIDER, provider);
        row.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        row.set(CertificateModel.DOMAIN_NAMES_TEXT, name + ".d13b.test");
        row.set(CertificateModel.AUTO_RENEW, autoRenew);
        row.set(CertificateModel.RENEWAL_ERROR, renewalError);
        row.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(days)).plus(Duration.ofHours(1)));
        certificates.save(row);
        cleanup.add(() -> HardDeletes.row(certificates, row));
        return row;
    }

    private static Row stack(List<Runnable> cleanup, String name, String status, int serverId) {
        StackModel stacks = Models.get(StackModel.class);
        Row row = stacks.createEmptyRow();
        row.set(StackModel.NAME, name);
        row.set(StackModel.HOST_ID, serverId);
        row.set(StackModel.STATUS, status);
        row.set(StackModel.ENABLED, false);
        stacks.save(row);
        cleanup.add(() -> HardDeletes.row(stacks, row));
        return row;
    }

    /** A dedicated managed database record, as DatabasesPageJourneyTest writes one. */
    private static Row database(List<Runnable> cleanup, String name) {
        DatabaseModel databases = Models.get(DatabaseModel.class);
        Row row = databases.createEmptyRow();
        Map.of(DatabaseModel.NAME.getName(), (Object) name, DatabaseModel.ENGINE.getName(), "mysql",
            DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED,
            DatabaseModel.DB_NAME.getName(), "moveddb", DatabaseModel.DB_USER.getName(), "moveduser",
            DatabaseModel.DB_PASSWORD.getName(), "moved-secret-password", DatabaseModel.EPHEMERAL.getName(), true,
            DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE).forEach(row::set);
        databases.save(row);
        cleanup.add(() -> HardDeletes.row(databases, row));
        return row;
    }

    private static List<AttentionItem> causedBy(List<AttentionItem> items, AttentionSubject root) {
        return items.stream().filter(item -> root.equals(item.causedBy())).toList();
    }

    private static Row fresh(Row row) {
        return Models.get(SiteModel.class).findById(row.get(SiteModel.ID));
    }

    private static Row application(String name, int serverId) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, "hohenheim:application");
        app.set(InstanceModel.HOST_ID, serverId);
        app.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of()));
        InstanceKindHandler handler = InstanceKinds.getHandler("hohenheim:application");
        if (handler != null && handler.requiresRuntimeImage()) {
            Row image = Models.get(RuntimeImageModel.class).find()
                .where(RuntimeImageModel.NAME.eq("node-22")).first();
            app.set(InstanceModel.RUNTIME_IMAGE_ID, image == null ? null : image.get(RuntimeImageModel.ID));
        }
        Models.get(InstanceModel.class).save(app);
        return app;
    }

    private static void failedRelease(int applicationId, String reason) {
        Row row = Models.get(ReleaseOperationModel.class).createEmptyRow();
        row.set(ReleaseOperationModel.KIND, ReleaseOperationModel.KIND_RELEASE);
        row.set(ReleaseOperationModel.FOR_MODEL, InstanceModel.MODEL_ID.toString());
        row.set(ReleaseOperationModel.FOR_ID, applicationId);
        row.set(ReleaseOperationModel.STATUS, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));
        row.set(ReleaseOperationModel.IMAGE_ID, "release-failed");
        row.set(ReleaseOperationModel.FAILURE_REASON, reason);
        row.set(ReleaseOperationModel.STARTED_AT, Now.instant().minusSeconds(60));
        row.set(ReleaseOperationModel.FINISHED_AT, Now.instant());
        Models.get(ReleaseOperationModel.class).save(row);
    }

    private static Row forcedDomain(Row site, String hostname) {
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domain.set(SiteDomainModel.FORCE_SSL, true);
        Models.get(SiteDomainModel.class).save(domain);
        return domain;
    }

    private static Row failedRun(String typePath, String error) {
        SystemTaskHistoryModel history = Models.get(SystemTaskHistoryModel.class);
        Row run = history.createEmptyRow();
        run.set(SystemTaskHistoryModel.TASK_TYPE, typePath);
        run.set(SystemTaskHistoryModel.STATUS, TaskStatus.FAILED.name());
        run.set(SystemTaskHistoryModel.STARTED_AT, Now.instant());
        run.set(SystemTaskHistoryModel.ENDED_AT, Now.instant());
        run.set(SystemTaskHistoryModel.ERROR, error);
        history.save(run);
        return run;
    }

    /** A remote Docker host admitted with an accepted posture whose host key nobody confirmed. */
    private static Row sshHost(String name) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, name);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.SSH_TARGET, "operator@" + name + ".invalid");
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(row);
        Row saved = Models.get(HostModel.class).findById(row.get(HostModel.ID));
        HostFixtures.acknowledgePosture(saved);
        return Models.get(HostModel.class).findById(row.get(HostModel.ID));
    }

    /** @return the rendered count tile counting this, up to its end */
    private static String tile(String dashboard, String key) {
        int start = dashboard.indexOf("data-hh-stat=\"" + key + "\"");
        assertThat(start).as("the dashboard draws the " + key + " tile").isNotNegative();
        return dashboard.substring(dashboard.lastIndexOf("<pl-stat-card", start),
            dashboard.indexOf("</pl-stat-card>", start));
    }

    private static int heldBack(int host) {
        AppHealth.HeldBack held = AppHealth.heldBackByHost().get(host);
        return held == null ? 0 : held.apps();
    }

    private static OnboardingStep step(DashboardAttention.Reading reading, OnboardingStage stage) {
        return reading.checklist().stream().filter(step -> step.stage() == stage).findFirst()
            .orElseThrow(() -> new AssertionError("the checklist has a " + stage + " step"));
    }

    private static AttentionItem rootOf(List<AttentionItem> items, AttentionSubject subject) {
        return items.stream().filter(item -> subject.equals(item.about())).findFirst().orElse(null);
    }

    private static List<AttentionItem> mine(List<AttentionItem> items) {
        return items.stream().filter(item -> say(item.title()).contains(PREFIX)).toList();
    }

    private static Row instance(String name, int serverId) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        Map.of(InstanceModel.NAME.getName(), (Object) name,
            InstanceModel.KIND.getName(), "hohenheim:docker_container",
            InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "alpine", "command", "sleep 60")),
            InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
            InstanceModel.HOST_ID.getName(), serverId).forEach(app::set);
        Models.get(InstanceModel.class).save(app);
        return app;
    }

    /**
     * What the work reads once warm, counted on this thread alone, the master nudges the writes asked for settled first
     * (DatabasesPageJourneyTest's measure).
     *
     * AIDEV-NOTE: a model cache's freshness check (one primary-key read of {@code zenit_model_generations} per cached
     * answer it validates) is left out of the count: the translations' and the models' caches validate on their own
     * clock, and in the runs of 2026-12-01 the counts before and after rows were added differed by these checks alone
     * (88 to 92 statements, fewer after as often as more), never in step with the rows. Every statement that reads a
     * row is counted.
     *
     * @return the statements the work prepared and executed, cache freshness checks left out
     */
    private static DatasourceProbe.Statements warmStatements(DatasourceProbe probe, Runnable work) {
        assertThat(ClusterNudge.awaitIdle(Duration.ofSeconds(20))).as("nudges settled before a count").isTrue();
        work.run();
        DatasourceProbe.Statements all;
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            all = probe.statementsOf(work);
        }
        return new DatasourceProbe.Statements(readsOfRows(all.prepared()), readsOfRows(all.executed()));
    }

    /** @return the statements that are no model cache's freshness check */
    private static List<String> readsOfRows(List<String> statements) {
        return statements.stream().filter(sql -> !sql.contains("\"zenit_model_generations\"")).toList();
    }

    /**
     * A stopped container charged to a tenant, as a trusted-only host refuses it.
     *
     * AIDEV-NOTE: the bucket is written by a set-based update after the save: InstanceQuota's hooks stamp the acting
     * principal's bucket (the operator's) on every save, which a trusted-only host would accept.
     */
    private static Row tenantInstance(String name, int serverId) {
        Row app = instance(name, serverId);
        String bucket = OwnerBudget.INSTANCES.bucketOf("user:" + PREFIX + "tenant");
        int id = app.get(InstanceModel.ID);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.QUOTA_BUCKET, bucket).updateAll();
        Row stored = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(id)).first();
        assertThat((String) stored.get(InstanceModel.QUOTA_BUCKET)).as("fixture: %s is charged to a tenant", name)
            .isEqualTo(bucket);
        return stored;
    }
}
