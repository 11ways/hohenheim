package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.system.SystemHeld;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.hohenheim.server.host.system.SystemStarts;
import be.elevenways.hohenheim.server.host.system.SystemState;
import be.elevenways.hohenheim.server.host.system.SystemUpdates;
import be.elevenways.hohenheim.test.FixtureRows;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.StandInShells;
import be.elevenways.hohenheim.test.host.StandInUpdates;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.hohenheim.server.host.system.SystemStates;
import be.elevenways.zenit.common.peer.SharedRowsReader;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.SharedRows;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.StoredDocumentValues;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.PeerWire;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRowsPage;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.test.support.DatasourceProbe;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A server's System tab and the word beside it in the Servers list, walked through every state a server's updates can
 * be in, wide and on a phone; with -Dhohenheim.photographs=true each state is photographed into
 * build/system-screenshots beside board FO282.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerSystemPageJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "system-screenshots");

    /** Whether each state is photographed: for a look beside the board, never in an ordinary run (it doubles it). */
    private static final boolean PHOTOGRAPHS = Boolean.getBoolean("hohenheim.photographs");

    /** What the server answers with 94 updates waiting, its newest kernel running, and Docker's own among the rest. */
    private static final String WAITING = StandInUpdates.recorded("read-94-waiting")
        .replace("6.12.121+deb13-amd64\n", "6.12.38+deb13-amd64\n")
        .replace("@@ releases\n", "docker-ce/trixie 5:28.5.2-1 amd64 [upgradable from: 5:28.3.3-1]\n@@ releases\n")
        .replace("@@ words\n", "@@ words\ndocker-ce\tDocker: the open-source application container engine\n")
        .replace("@@ history\n", "@@ zone\nEurope/Brussels\n@@ history\nStart-Date: 2026-12-28  10:00:00\n"
            + "Commandline: apt-get install curl=8.14.1-1\nDowngrade: curl:amd64 (8.14.1-2, 8.14.1-1),"
            + " libcurl4t64:amd64 (8.14.1-2, 8.14.1-1)\nEnd-Date: 2026-12-28  10:00:04\n\n");

    /** The same with nothing left to install. */
    private static final String FINE = WAITING.replaceAll("(?s)@@ upgradable\n.*?@@ releases",
        "@@ upgradable\n@@ releases");

    /** Only the others wait, and a newer kernel for a restart. */
    private static final String RESTART = WAITING.replaceAll("(?s)@@ upgradable\n.*?@@ releases",
        "@@ upgradable\ndocker-ce/trixie 5:28.5.2-1 amd64 [upgradable from: 5:28.3.3-1]\n@@ releases")
        .replace("@@ lists\n", "6.12.122+deb13-amd64\n@@ lists\n");

    private final StandInUpdates helper = new StandInUpdates(WAITING);

    private static @NonNull Row server() {
        return Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
    }

    /** The server says this now, and is read. */
    private void says(@NonNull String state) throws Exception {
        this.helper.state = state;
        SystemUpdates.refresh(server(), false);
    }

    private void open(@NonNull Object key) {
        navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, key, HohenheimSlugs.Tab.SYSTEM)
            .toUrl());
        waitForHydration();
    }

    /** Waits for the tab to say this of itself, without a press or a reload. */
    private void verdict(@NonNull String key, @NonNull String title) {
        // An install is asked for its story every two seconds, in which the page is quiet: a settled page is no answer.
        Locator said = page.locator("[data-hh-system-verdict='" + key + "'] [data-hh-system-title]");
        page.waitForCondition(() -> said.allTextContents().equals(List.of(title)));
    }

    private @NonNull Locator button(@NonNull String name) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name).setExact(true));
    }

    /** Nothing stands past the page's edge, wide or on a phone; photographed there when asked ({@link #PHOTOGRAPHS}). */
    private void shoot(@NonNull String name) {
        for (int width : new int[] {390, 1280}) {
            page.setViewportSize(width, width == 390 ? 844 : 900);
            assertThat(((Number) page.evaluate("() => document.documentElement.scrollWidth - innerWidth")).intValue())
                .as("%s at %s px: nothing past the edge", name, width).isLessThanOrEqualTo(0);
            if (PHOTOGRAPHS) {
                page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + "-" + width + ".png"))
                    .setFullPage(true));
            }
        }
    }

    /** @return how often one opening of the tab asks for the server's installs and their runs */
    private int tabReads() throws Exception {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(HostModel.class)
            .getResolvedDatasource());
        String tab = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, HostModel.localHostId(),
            HohenheimSlugs.Tab.SYSTEM).toUrl();
        this.adminGet(tab);
        probe.reset();
        assertThat(this.adminGet(tab).statusCode()).isEqualTo(200);
        return probe.queriesAgainst(SystemUpdateRunModel.MODEL_ID) + probe.queriesAgainst(OperationRunModel.MODEL_ID);
    }

    private static DatasourceProbe.@NonNull Statements cost(@NonNull Runnable work) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(HostModel.class)
            .getResolvedDatasource());
        work.run();
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            return probe.statementsOf(work);
        }
    }

    /** @return a linked server this one manages, which keeps this server's own record under this key */
    private static @NonNull Row managed(@NonNull String name) {
        Row linked = Models.get(LinkedServerModel.class).createEmptyRow();
        linked.set(LinkedServerModel.ID, Uuids.v7());
        linked.set(LinkedServerModel.NAME, name);
        linked.set(LinkedServerModel.ROLE, LinkRole.MANAGES.token());
        linked.set(LinkedServerModel.BASE_URL, "https://" + name.toLowerCase() + ".example.test");
        linked.set(LinkedServerModel.LINK_KEY, SecureTokens.randomToken(32));
        linked.set(LinkedServerModel.REMOTE_TOKEN, name + "-token");
        linked.set(LinkedServerModel.BUILD, LinkedServers.ownVersion());
        linked.set(LinkedServerModel.LAST_SEEN_AT, Now.instant());
        linked.set(LinkedServerModel.CONFIRMED_AT, Now.instant());
        linked.set(LinkedServerModel.IN_STEP_SINCE, Now.instant());
        Models.get(LinkedServerModel.class).insert(linked, Change.PLAIN);
        HostModel hosts = Models.get(HostModel.class);
        String document = Zenit.DRY.toJson(StoredDocumentValues.portableDocument(hosts, server(),
            hosts.getResolvedDatasource()));
        PeerRecords.sync(ClusterRecords.peerKey(linked), new PeerWire() {
            @Override
            public Map<Identifier, Long> generations() {
                return Map.of(HostModel.MODEL_ID, 1L, CarriedOperations.OFFERS, 1L);
            }

            @Override
            public SharedRowsPage rows(Identifier model, String after, int limit) {
                String key = String.valueOf(HostModel.localHostId());
                return new SharedRowsPage(1L, 1L, List.of(model.equals(HostModel.MODEL_ID)
                    ? new SharedRow(key, null, name, document)
                    : new SharedRow(CarriedOperations.offerKey(HostModel.MODEL_ID, key), null, key,
                        Zenit.DRY.toJson(Map.of(SystemOperations.CHECK.id().toString(), Map.of(),
                            SystemOperations.INSTALL.id().toString(), Map.of(),
                            SystemOperations.SET_NIGHTLY.id().toString(), Map.of(),
                            ServerRestartActions.RESTART.id().toString(), Map.of())))), null);
            }
        });
        return linked;
    }

    /** The managed server, which is this one, tells where its updates stand, as its own nudge has its master ask. */
    private static void tells(@NonNull Row linked) {
        // The reads are made as its master makes them: only a reader declared once mints that caller.
        var wired = SharedRowsReader.SEAM.installed();
        SharedRowsReader.SEAM.uninstall();
        AccessContext master = AccessContext.detached(SharedRowsReader.declare(ServerSystemPageJourneyTest.class)
            .principal(UUID.randomUUID(), "Master"));
        try {
            told(linked, master);
        } finally {
            SharedRowsReader.SEAM.restoreInstalled(wired);
        }
    }

    private static void told(@NonNull Row linked, @NonNull AccessContext master) {
        PeerRecords.sync(ClusterRecords.peerKey(linked), new PeerWire() {
            @Override
            public Map<Identifier, Long> generations() {
                return Map.of(HostModel.MODEL_ID, 1L, CarriedOperations.OFFERS, 1L, SystemStates.KIND,
                    Objects.requireNonNull(SharedRows.generations(master)
                        .get(SystemStates.KIND)));
            }

            @Override
            public SharedRowsPage rows(Identifier model, String after, int limit) {
                return SharedRows.rows(master, model, after, limit);
            }
        });
    }

    /** The link of the managed servers, which are this one: a read of them is done here, a press is only kept. */
    private record Loopback(boolean answering, @NonNull List<Map<String, Object>> pressed)
            implements PeerCalls.Carrier {

        @Override
        public boolean reachesOthers() {
            return this.answering;
        }

        @Override
        public PeerCalls.@NonNull Answer carry(@NonNull String install, PeerCalls.@NonNull Call call) {
            boolean press = call.surface().equals(CarriedOperations.SURFACE);
            if (press && this.answering && CarriedOperations.isValidation(call)) {
                return new PeerCalls.Answered(CarriedOperations.answering(Map::of));
            }
            if (press) {
                this.pressed.add(call.body());
            }
            Map<String, Object> answer = !this.answering || press ? null
                : PeerCalls.runHere(call.surface(), call.body(), call.caller());
            return answer == null ? PeerCalls.Refused.beforeDispatch(SystemTab.words("why_no_answer"))
                : new PeerCalls.Answered(answer);
        }

        @Override
        public boolean relay(@NonNull UUID invocation, @NonNull Map<String, Object> state) {
            return false;
        }
    }

    @Test
    void aServersSystemTabSaysWhatWaitsWhatAPressDoesAndWhatIsNotKnown() throws Exception {
        String machine = ServerMachines.keyOf(server());
        String nameBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Merlina");
        Models.get(SystemUpdateRunModel.class).find().delete();
        Models.get(ServerSystemModel.class).find().delete();
        StandInShells shells = StandInShells.install(server -> this.helper);
        PeerCalls.Carrier carrier = PeerCalls.SEAM.installed();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            for (String app : List.of("system-blog", "system-shop")) {
                Row row = Models.get(InstanceModel.class).findById(FixtureRows.application(cleanUp, app));
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
                Models.get(InstanceModel.class).save(row);
            }

            // 1. Never read: said as that, never as up to date; an ask that failed is said with why, and nothing of
            //    a reading that never was.
            open(HostModel.localHostId());
            verdict("unread", "Merlina was not read yet");
            shoot("unread");
            this.helper.answers = false;
            assertThatThrownBy(() -> SystemUpdates.refresh(server(), false)).as("step 1: no answer")
                .isInstanceOf(SystemUpdates.NotAnswered.class);
            BoundedAssertions.assertThat(page.locator("[data-hh-system-under]")).containsText("No route to host");
            assertThat(page.locator("[data-hh-system-note]").count()).as("step 1: no note of an earlier reading")
                .isZero();
            assertThat(button("Look for updates").isEnabled()).as("step 1: it can be asked again").isTrue();
            shoot("unread-silent");
            this.helper.answers = true;

            // 2. Read: what waits, and what the press does before anybody pressed; the page moved by itself.
            this.helper.rehearsal = StandInUpdates.recorded("rehearsal") + "again ssh.service\nagain cron.service\n";
            says(WAITING);
            SystemState.Packages waiting = Objects.requireNonNull(Objects.requireNonNull(SystemHeld.of(server())
                .state()).packages());
            int security = waiting.security().size();
            verdict("waiting", security + " security updates waiting");
            BoundedAssertions.assertThat(page.locator("[data-hh-system-verdict] [data-hh-system-effect]")).hasText(
                new String[] {"Your 2 apps keep running.", "2 programs of Merlina itself start again to use their new"
                    + " libraries, a few seconds each.", "Afterwards Merlina needs a restart for the new kernel"
                    + " 6.12.122. You choose when.", "Left out: pr-foo would remove pr-bar."});
            assertThat(this.helper.count("updates-start")).as("step 2: nothing was started").isZero();
            assertThat(page.locator("[data-hh-system-group='others'] [data-hh-system-group-lead]").textContent())
                .as("step 2: what the others take away").isEqualTo("docker-ce is among them: installing these takes both"
                    + " apps on Merlina away for about a minute.");
            assertThat(page.locator("h1").first().textContent().strip()).as("step 2: the page is headed by the name its"
                + " sentences say").isEqualTo("Merlina");
            assertThat(page.locator("[data-hh-system-update]").count()).as("step 2: five of each").isEqualTo(10);
            assertThat(page.locator("[data-hh-system-past]").allTextContents()).as("step 2: what went back is counted")
                .anySatisfy(said -> assertThat(said).contains("2026-12-28 10:00, 2 packages put back to an older"
                    + " version", "By hand on Merlina"));
            shoot("waiting");
            page.locator("[data-hh-system-more='security']").click();
            BoundedAssertions.assertThat(page.locator("[data-hh-system-update]")).hasCount(security + 5);

            // 3. Every installed package behind a search.
            this.helper.installed = "ii \topenssl\tamd64\t3.5.1-1\tSecure Sockets Layer toolkit\n"
                + "ii \tcurl\tamd64\t8.14.1-2\tcommand line tool for transferring data\n";
            page.locator("[data-hh-system-all]").click();
            BoundedAssertions.assertThat(page.locator("[data-hh-package]")).hasCount(2);
            page.locator("[data-hh-packages] input[type=search]").fill("sockets");
            button("Search").click();
            BoundedAssertions.assertThat(page.locator("[data-hh-package]")).hasCount(1);
            assertThat(page.locator("[data-hh-packages-counted]").textContent()).as("step 3").isEqualTo("1 package");
            shoot("packages");

            // 4. The switch switches, and its hour is changed beside it.
            open(HostModel.localHostId());
            page.locator("[data-hh-system-nightly] pl-switch").click();
            BoundedAssertions.assertThat(page.locator("[data-hh-system-nightly]:not([data-on])")).hasCount(1);
            assertThat(SystemUpdates.nightly(List.of(server()))).as("step 4: off").isFalse();
            assertThat(SystemUpdates.nightlyAt(List.of(server()))).as("step 4: its hour kept").hasToString("06:00");
            waitForHydration();
            page.locator("[data-hh-system-nightly] pl-date-field").getByRole(AriaRole.SPINBUTTON).first().click();
            page.keyboard().type("0430");
            button("Save the hour").click();
            page.waitForCondition(() -> "04:30".equals(SystemUpdates.nightlyAt(List.of(server())).toString()));
            assertThat(SystemUpdates.nightly(List.of(server()))).as("step 4: still off").isFalse();

            // 4b. An install asked without saying of what, or naming a package beside the wrong choice, is refused
            //     before a run exists.
            long before = Models.get(OperationRunModel.class).find().noCache().count();
            Map<Map<String, Object>, String> unclear = Map.of(Map.of(), "choice", Map.of("choice", "mend"), "choice",
                Map.of("choice", "package"), "package_name", Map.of("choice", "security", "package_name", "curl"),
                "package_name");
            unclear.forEach((asked, field) -> assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(
                    SystemOperations.INSTALL, McpToolSurface.MCP_TOOL).caller(TenantConduits.operator())
                .subjects(List.of(server())).form(asked))).as("step 4b: %s", asked)
                .isInstanceOfSatisfying(Violations.class, refused -> assertThat(refused.all().getFirst().path()
                    .toString()).contains(field)));
            assertThat(Models.get(OperationRunModel.class).find().noCache().count()).as("step 4b: no run")
                .isEqualTo(before);

            // 5. The press starts the security updates and no other; the tab is the install, which moves by itself.
            this.helper.follow = "said 1 step mend\nsaid 2 step fetch " + security + "\nrunning\n";
            open(HostModel.localHostId());
            button("Install the " + security + " security updates").click();
            BoundedAssertions.assertThat(page.locator("[data-hh-system-step='fetch']"))
                .containsText(security + " packages, their size is not known");
            assertThat(this.helper.given.strip().split("\n")).as("step 5: the security updates alone")
                .containsExactlyElementsOf(waiting.security().stream().map(SystemState.Update::name).toList());
            assertThat(page.locator("[data-hh-system-running] strong").first().textContent()).as("step 5")
                .isEqualTo("Installing " + security + " security updates on Merlina");
            this.helper.follow = "said 1 step mend\nsaid 2 step fetch " + security + "\nsaid 2 step fetch "
                + security + " 222298112\nsaid 3 step install "
                + security + "\nsaid 4 at 31 " + security + " ca-certificates\nrunning\n";
            BoundedAssertions.assertThat(page.locator("[data-hh-system-step='install']"))
                .containsText("31 of " + security + ": ca-certificates");
            assertThat(page.locator("cms-operation-run").isVisible()).as("step 5: the install is said once").isFalse();
            assertThat(page.locator("[data-hh-system-verdict]").count()).as("step 5: no verdict beside it").isZero();
            assertThat(button("Look for updates").isDisabled()).as("step 5: it stands, and waits for the install").isTrue();
            shoot("installing");

            // 6. It ends: only the restart is left of it, with the others; the run is the press's own page.
            this.helper.state = RESTART;
            this.helper.follow = this.helper.follow.replace("running\n", "")
                + "said 5 step again\nsaid 6 end ok\nend ok\n";
            verdict("restart", "Merlina needs a restart");
            assertThat(page.locator("[data-hh-system-under]").textContent()).as("step 6: which kernel, and the apps")
                .isEqualTo("Kernel 6.12.122 is installed, 6.12.38 still runs. Its 2 apps stop and come back in their"
                    + " start order.");
            // The press's run ends a moment after the install it followed; its line never stays beside the verdict.
            BoundedAssertions.assertThat(page.locator("[data-cms-record-run]:visible")).hasCount(0);
            Locator past = page.locator("[data-hh-system-past]");
            Long run = SystemHeld.of(server()).runs().getFirst().operationRun();
            assertThat(past.first().locator("a").getAttribute("href")).as("step 6: the press's run")
                .isEqualTo(CmsRoutes.operationRun(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS,
                    Objects.requireNonNull(run)).toUrl());
            assertThat(button("Install it").count()).as("step 6: the one that is left").isEqualTo(1);
            assertThat(rendered(this.adminGet(CmsRoutes.operationRun(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, run)
                .toUrl()).body())).as("step 6: its steps say what was done, never what was not wrong").contains("checked",
                    security + " packages", "none needed it").doesNotContain("failed", "did not go in");
            open(HostModel.localHostId());
            shoot("restart");
            button("Restart Merlina").first().click();
            BoundedAssertions.assertThat(page.locator(".pl-alertdialog-modal[data-open]")).containsText("system-blog");
            page.locator(".pl-alertdialog-modal[data-open]").getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions()
                .setName("Cancel")).click();

            // 7. Nothing waits: up to date, quietly; a night that did not go says why, and has no run to show.
            Row skipped = Models.get(SystemUpdateRunModel.class).createEmptyRow();
            skipped.set(SystemUpdateRunModel.MACHINE, machine);
            skipped.set(SystemUpdateRunModel.TOKEN, "0".repeat(32));
            skipped.set(SystemUpdateRunModel.TRIGGER, "nightly");
            skipped.set(SystemUpdateRunModel.CHOICE, "security");
            skipped.set(SystemUpdateRunModel.STARTED_AT, Now.instant().plus(Duration.ofSeconds(1)));
            skipped.set(SystemUpdateRunModel.OUTCOME, "skipped");
            skipped.set(SystemUpdateRunModel.REASON, "dump");
            Models.get(SystemUpdateRunModel.class).save(skipped);
            says(FINE);
            verdict("fine", "Merlina is up to date");
            BoundedAssertions.assertThat(past.first()).containsText(
                "Automatically. Skipped: a database dump ran for the whole three hours.");
            assertThat(past.first().locator("a").count()).as("step 7: no run").isZero();
            assertThat(page.locator("[data-hh-system-note], [data-hh-system-group]").count())
                .as("step 7: nothing said of what is not wrong").isZero();
            shoot("fine");
            int reads = tabReads();

            // 8. A source that did not answer, and a server that did not: neither is up to date.
            says(FINE.replace("@@ sources\n", "@@ sources\nE: Failed to fetch http://deb.debian.org/debian\n"));
            verdict("partly", "What waits on Merlina is not fully known");
            BoundedAssertions.assertThat(page.locator("[data-hh-system-note='source']")).containsText("deb.debian.org");
            shoot("source");

            // 9. A damaged package system says which package; an install that stopped halfway says that instead: Repair,
            //    and the daily copy behind a question that says its age.
            says(FINE.replace("@@ audit\n", "@@ audit\nThe following packages are in a mess due to serious problems"
                + " during\ninstallation.  They must be reinstalled:\n libssl3t64:amd64     Secure Sockets Layer"
                + " toolkit\n"));
            verdict("broken", "The package system of Merlina is damaged");
            assertThat(page.locator("[data-hh-system-under]").textContent()).as("step 9: which package")
                .isEqualTo("Something is wrong with libssl3t64. Repair tries to put it right.");
            shoot("damaged");
            says(FINE.replace("@@ audit\n", "@@ audit\nThe following packages are only half configured, probably due to"
                + " problems\nconfiguring them the first time:\n libc6:amd64          GNU C Library: Shared libraries\n"
                + " locales              GNU C Library: National Language data\n"));
            verdict("broken", "An install on Merlina was interrupted");
            assertThat(page.locator("[data-hh-system-under]").textContent()).as("step 9: which packages")
                .isEqualTo("libc6, locales went in only halfway. Repair finishes them.");
            shoot("broken");
            button("Put the daily copy back").click();
            BoundedAssertions.assertThat(page.locator(".pl-alertdialog-modal[data-open]"))
                .containsText(Pattern.compile("The copy of \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} is put back"));
            page.locator(".pl-alertdialog-modal[data-open]").getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions()
                .setName("Cancel")).click();
            this.helper.follow = "said 1 step mend\nsaid 2 end ok\nend ok\n";
            this.helper.state = FINE;
            button("Repair").click();
            verdict("fine", "Merlina is up to date");
            assertThat(SystemHeld.of(server()).runs()).as("step 9: a repair ran").extracting(SystemHeld.Run::choice)
                .contains("mend");

            // 9b. An install that did not end well stands above what still waits, each in its own words; one whose end is
            //     not known is never said to have gone wrong.
            says(WAITING);
            Locator last = page.locator("[data-hh-system-note='last']");
            for (List<String> end : List.of(
                    List.of("failed", "fetch", "1 step mend\n2 step fetch 52", "went wrong",
                        "It failed (nothing could be downloaded)."),
                    List.of("full", "", "1 step fetch 52\n2 room /var 1288490188 314572800",
                        "There was too little room", "Not enough room; nothing was installed. /var needs"),
                    List.of("part", "", "1 step fetch 52\n2 step install 52\n3 failed curl dpkg returned an error"
                        + "\n4 again-failed cron.service", "Not everything of the install",
                        "cron.service did not start again."),
                    List.of("unknown", "", "1 step fetch 52\n2 step install 52", "is not known",
                        "Its end is not known."))) {
                Row ended = Models.get(SystemUpdateRunModel.class).createEmptyRow();
                ended.set(SystemUpdateRunModel.MACHINE, machine);
                ended.set(SystemUpdateRunModel.TOKEN, UUID.randomUUID().toString().replace("-", ""));
                ended.set(SystemUpdateRunModel.TRIGGER, "nightly");
                ended.set(SystemUpdateRunModel.CHOICE, "security");
                ended.set(SystemUpdateRunModel.STARTED_AT, Now.instant().plus(Duration.ofSeconds(2)));
                ended.set(SystemUpdateRunModel.OUTCOME, end.get(0));
                ended.set(SystemUpdateRunModel.REASON, end.get(1).isEmpty() ? null : end.get(1));
                ended.set(SystemUpdateRunModel.STORY, end.get(2));
                Models.get(SystemUpdateRunModel.class).save(ended);
                BoundedAssertions.assertThat(last).containsText(end.get(3));
                BoundedAssertions.assertThat(last).containsText(end.get(4));
                assertThat(page.locator("[data-hh-system-past] pl-badge").first().textContent().strip())
                    .as("step 9b: %s", end.get(0)).isEqualTo(end.get(0).equals("unknown") ? "End not known" : "Went wrong");
                shoot("ended-" + end.get(0));
                Models.get(SystemUpdateRunModel.class).find().where(SystemUpdateRunModel.TOKEN.eq(
                    ended.get(SystemUpdateRunModel.TOKEN))).delete();
            }

            // 9c. The same tab in Dutch.
            page.context().setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
            open(HostModel.localHostId());
            verdict("waiting", security + " beveiligingsupdates wachten");
            BoundedAssertions.assertThat(page.locator("[data-hh-system-verdict] [data-hh-system-effect]")).hasCount(4);
            shoot("dutch");
            page.context().setExtraHTTPHeaders(Map.of());

            // 10. Packages this Hohenheim cannot read: said, and nothing claimed.
            open(HostModel.localHostId());
            says("@@ os\nPRETTY_NAME=\"Arch Linux\"\n@@ kernel\n6.18.1-arch1-1\n@@ end\n");
            verdict("unreadable", "Hohenheim installs updates on Debian only; Merlina runs Arch Linux");
            assertThat(page.locator("[data-hh-system-nightly]").count()).as("step 10: no night it installs in").isZero();
            assertThat(button("Look for updates").count()).as("step 10: nor updates to look for").isZero();
            assertThatThrownBy(() -> OperationPipeline.invoke(OperationRequest.of(SystemOperations.CHECK,
                    McpToolSurface.MCP_TOOL).caller(TenantConduits.operator()).subjects(List.of(server()))))
                .as("step 10: nor by a tool").hasMessageContaining("is not available");
            shoot("unreadable");
            // Its button asked whether an install runs: gone, and so is that read.
            assertThat(tabReads()).as("step 10: the tab reads flat, one install more").isEqualTo(reads - 1);

            // 11. The Servers list: a word beside the state of the ones that wait, read once for all of them.
            says(WAITING);
            managed("Feeny");
            says(RESTART);
            Row kuifje = managed("Kuifje");
            says(FINE);
            managed("Lambik");
            DatasourceProbe.Statements three = cost(LinkedServerParts::rows);
            says("@@ os\nPRETTY_NAME=\"Arch Linux\"\n@@ kernel\n6.18.1-arch1-1\n@@ end\n");
            managed("Kumulus");
            assertThat(cost(LinkedServerParts::rows).executed().size()).as("step 11: flat as servers grow")
                .isEqualTo(three.executed().size());
            says(FINE);
            navigateToApp("/admin/" + HohenheimSlugs.SERVERS);
            waitForHydration();
            assertThat(page.locator(".hh-system-word").allTextContents().stream().map(String::strip).toList())
                .as("step 11: only the two that wait").containsExactly(security + " security updates",
                    "Restart needed");
            String key = ClusterLists.rows(Models.get(HostModel.class), HostModel.MODEL_ID).stream()
                .filter(kept -> kept.peer().equals(ClusterRecords.peerKey(kuifje))).findFirst().orElseThrow().listKey();
            String tab = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, key, HohenheimSlugs.Tab.SYSTEM)
                .toUrl();
            assertThat(page.locator("a.hh-system-word").last().getAttribute("href")).as("step 11: the word leads there")
                .isEqualTo(tab);
            assertThat(page.locator("a[href='" + CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS,
                HostModel.localHostId(), "overview").toUrl() + "']").count()).as("step 11: this server has one page")
                .isPositive();
            shoot("servers");
            List<AttentionItem> items = new ArrayList<>();
            HostAttention.systemsToUpdate(items);
            assertThat(items).as("step 11: the dashboard's line of one server opens that server")
                .extracting(item -> Objects.requireNonNull(item.target()).toUrl()).containsExactly(tab);
            navigateToApp("/admin/" + HohenheimSlugs.HOSTS);
            assertThat(page.locator(".cms-row-link").allTextContents().stream().map(String::strip).toList())
                .as("step 11: the Hosts list names this server as its page does")
                .anyMatch(name -> name.startsWith("Merlina")).noneMatch(name -> name.startsWith(ServerMachines.LOCAL));
            shoot("hosts");

            // 12. A managed server's tab is read there, one strip with its page in the Servers list; a press comes back
            //     to it, its run's page leads back to it, and its restart is ordered there behind the same question.
            says(RESTART);
            List<Map<String, Object>> pressed = new CopyOnWriteArrayList<>();
            PeerCalls.SEAM.restoreInstalled(new Loopback(true, pressed));
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SERVERS,
                kuifje.get(LinkedServerModel.ID), "overview").toUrl());
            waitForHydration();
            Locator strip = page.locator("pl-nav[variant='tabs'] pl-nav-item");
            List<String> tabs = strip.allTextContents().stream().map(String::strip).toList();
            assertThat(tabs).as("step 12: its page leads to both").containsExactly("Overview", "Speed", "System");
            strip.last().click();
            verdict("restart", "Kuifje needs a restart");
            assertThat(strip.allTextContents().stream().map(String::strip).toList()).as("step 12: the same strip there")
                .isEqualTo(tabs);
            waitForHydration();
            assertThat(page.getByText("Show the run").count()).as("step 12: no run of its own is kept here").isZero();
            shoot("managed");
            assertThat(button("Look for updates").isEnabled()).as("step 12: it can be asked again").isTrue();
            button("Install it").click();
            page.waitForCondition(() -> !pressed.isEmpty());
            assertThat(String.valueOf(pressed.getFirst())).as("step 12: the press travels as the button's own choice")
                .contains(SystemOperations.INSTALL.id().toString()).contains("choice=all");
            page.waitForURL(Pattern.compile(Pattern.quote(tab) + "\\?run=\\d+$"));
            waitForHydration();
            String carried = page.url().replaceFirst(".*run=", "");
            assertThat(this.adminGet(CmsRoutes.operationRun(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS,
                Long.parseLong(carried)).toUrl()).body()).as("step 12: its run's page leads back to that server")
                .contains("href=\"" + tab + "\"").contains("Kuifje");
            button("Restart Kuifje").first().click();
            Locator asked = page.locator(".pl-alertdialog-modal[data-open]");
            BoundedAssertions.assertThat(asked).containsText("Its apps are stopped, the server restarts");
            asked.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Restart Kuifje")).click();
            page.waitForCondition(() -> pressed.size() > 1);
            assertThat(String.valueOf(pressed.getLast())).as("step 12: the restart is ordered there")
                .contains(ServerRestartActions.RESTART.id().toString());

            // 12b. An install going on there moves the tab here by itself, on what that server tells of it.
            open(key);
            assertThat(page.locator("h1").first().textContent().strip()).as("step 12b: named as the server it is")
                .isEqualTo("Kuifje");
            Row there = Models.get(SystemUpdateRunModel.class).createEmptyRow();
            there.set(SystemUpdateRunModel.MACHINE, machine);
            there.set(SystemUpdateRunModel.TOKEN, "1".repeat(32));
            there.set(SystemUpdateRunModel.TRIGGER, "nightly");
            there.set(SystemUpdateRunModel.CHOICE, "all");
            there.set(SystemUpdateRunModel.PACKAGES, "docker-ce");
            there.set(SystemUpdateRunModel.STARTED_AT, Now.instant().plus(Duration.ofSeconds(3)));
            there.set(SystemUpdateRunModel.OUTCOME, "running");
            there.set(SystemUpdateRunModel.STORY, "1 step mend\n2 step fetch 1");
            Models.get(SystemUpdateRunModel.class).save(there);
            tells(kuifje);
            BoundedAssertions.assertThat(page.locator("[data-hh-system-step='fetch']")).containsText("1 package");
            there.set(SystemUpdateRunModel.STORY, "1 step mend\n2 step fetch 1\n3 step install 1\n4 at 1 1 docker-ce");
            Models.get(SystemUpdateRunModel.class).save(there);
            tells(kuifje);
            BoundedAssertions.assertThat(page.locator("[data-hh-system-step='install']")).containsText("docker-ce");
            assertThat(page.locator("cms-operation-run:visible").count()).as("step 12b: said once").isZero();
            shoot("managed-installing");
            // It ended and that server is not read since: never offered again, neither while it is read nor when that
            // came to nothing.
            there.set(SystemUpdateRunModel.OUTCOME, "ok");
            there.set(SystemUpdateRunModel.ENDED_AT, Objects.requireNonNull(SystemHeld.of(server()).readAt())
                .plusSeconds(1));
            Models.get(SystemUpdateRunModel.class).save(there);
            tells(kuifje);
            BoundedAssertions.assertThat(page.locator("[data-hh-system-step='read'] pl-state-glyph"))
                .hasAttribute("progress", "in-progress");
            assertThat(button("Install it").count()).as("step 12b: not offered while it is read").isZero();
            this.helper.answers = false;
            assertThatThrownBy(() -> SystemUpdates.refresh(server(), false)).isInstanceOf(
                SystemUpdates.NotAnswered.class);
            this.helper.answers = true;
            tells(kuifje);
            verdict("restart", "Kuifje needs a restart");
            assertThat(button("Install it").count()).as("step 12b: what went in is not offered again").isZero();

            // 12c. It falls silent: said by the tab itself, with the way to ask again.
            PeerCalls.SEAM.restoreInstalled(new Loopback(false, pressed));
            open(key);
            verdict("silent", "Kuifje cannot be asked now");
            assertThat(button("Check again").isEnabled()).as("step 12c: it can be asked again").isTrue();
            assertThat(page.locator("[data-hh-system-under]").textContent()).as("step 12")
                .matches("It last answered \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}\\. What it last said: Restart needed\\.");
            shoot("managed-silent");

            // 12d. A restart ordered there: said here while that server is away, then that it is read again, and both
            //      by themselves.
            PeerCalls.SEAM.restoreInstalled(new Loopback(true, pressed));
            says(RESTART);
            open(key);
            verdict("restart", "Kuifje needs a restart");
            assertThat(SystemStarts.ordered(server())).as("step 12d: ordered").isTrue();
            tells(kuifje);
            verdict("restarting", "Kuifje is restarting");
            assertThat(page.locator("[data-hh-system-verdict] button").count()).as("step 12d: nothing more to press").isZero();
            shoot("managed-restarting");
            this.helper.boot = "00000000-0000-0000-0000-000000000002";
            SystemStarts.lookHere();
            tells(kuifje);
            verdict("rereading", "Kuifje is being read again");
            // What failed at that start and what the next restart takes away stand under it, told by the managed one.
            MachineServices.seen(server(), "00000000-0000-0000-0000-000000000001", new MachineServices.Found(true,
                List.of(), List.of()));
            MachineServices.seen(server(), this.helper.boot, new MachineServices.Found(true, List.of("unbound.service"),
                List.of(new MachineServices.Stays("duiventil.service", List.of(25)))));
            tells(kuifje);
            assertThat(page.locator("[data-hh-system-note=failed]").textContent()).contains("unbound.service");
            assertThat(page.locator("[data-hh-system-note=stays]").textContent()).contains("duiventil.service (port 25) runs now"
                + " and does not start by itself");
            shoot("managed-services");
            says(FINE);
            tells(kuifje);
            verdict("fine", "Kuifje is up to date");
        } finally {
            PeerCalls.SEAM.restoreInstalled(carrier);
            for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
                PeerRecords.forget(ClusterRecords.peerKey(linked));
            }
            Models.get(LinkedServerModel.class).find().delete();
            Models.get(SystemUpdateRunModel.class).find().delete();
            Models.get(ServerSystemModel.class).find().delete();
            SystemUpdates.setNightly(server(), true, SystemUpdates.USUAL);
            cleanUp.forEach(Runnable::run);
            shells.restore();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameBefore);
        }
    }
}
