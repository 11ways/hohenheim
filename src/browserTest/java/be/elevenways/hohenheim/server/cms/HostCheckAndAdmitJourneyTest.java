package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.HostPreflightReportView;
import be.elevenways.hohenheim.host.PreflightCheckView;
import be.elevenways.hohenheim.host.PreflightStatus;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.instance.FakeIncusSocket;
import be.elevenways.hohenheim.test.instance.FakeIncusTransport;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.server.cli.HelperLevelCommand;
import be.elevenways.hohenheim.server.cli.HostInstallerCommand;
import be.elevenways.hohenheim.server.host.HostFact;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusPreflight;
import be.elevenways.hohenheim.server.host.JoinedVolumeKind;
import be.elevenways.hohenheim.server.host.PreflightFinding;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.history.HistoryDetailPlace;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.narration.FieldValueText;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.test.support.TestAccessContexts;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A host waiting for admission has ONE verb, Check and admit: it runs every check, admits only when the required ones
 * pass, and otherwise says which must pass; the host page puts those first, each with how to fix it.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
class HostCheckAndAdmitJourneyTest extends HohenheimTestBase {

    private static final LocaleChain EN = LocaleChain.ofTags("en");
    private static final LocaleChain NL = LocaleChain.ofTags("nl");

    @Test
    void aWaitingHostIsCheckedAndAdmittedThroughOneVerb() throws Exception {
        Row host = sshHost("check-journey");
        PanelAction<Row> check = action("check_host");

        // 1. The two old buttons are gone; the one verb is offered as "Check and admit" to a host waiting for it.
        assertThat(HostLifecycleActions.placed()).as("step 1: Preflight and Admit no longer exist")
            .noneMatch(action -> action.id().equals(HohenheimIds.id("admit_server"))
                || action.id().equals(HohenheimIds.id("preflight_server")));
        assertThat(check.labelFor(host).key()).as("step 1: offered as check-and-admit").isEqualTo("check_and_admit");

        // 1b. Never checked, its volume storage reads as not checked yet: no "None" finding and no advice to mount a
        //     filesystem nobody has looked for.
        assertThat(HostModel.volumeBackendOf(Models.get(HostModel.class).findById(host.get(HostModel.ID))))
            .as("step 1b: a new host's volume storage reads not checked").isSameAs(VolumeBackend.UNCHECKED);
        String newHostPage = httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS,
            host.get(HostModel.ID), RecordOverview.SLUG).toUrl(), sessionToken).body();
        assertThat(newHostPage).as("step 1b: the host page says once that it was not checked yet, in its verdict")
            .contains("Never checked yet")
            .doesNotContain("Volume storage not checked yet")
            .doesNotContain("Mount a btrfs filesystem");

        // 2. Checking a host it cannot reach (an unpinned SSH host) is refused naming the check that must pass; the
        //    report is stored anyway, and the host stays waiting.
        @SuppressWarnings("unchecked")
        Operation<Row, Void, ?> operation = (Operation<Row, Void, ?>) check.operation();
        assertThat(catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(operation,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjects(List.of(host)))))
            .as("step 2: a failing required check refuses admission and names it")
            .isInstanceOfSatisfying(Violations.class, violations -> assertThat(violations.all())
                .anySatisfy(violation -> {
                    assertThat(violation.message().key()).isEqualTo("host_check_failed");
                    assertThat((List<?>) violation.message().args().asMap().get("checks"))
                        .as("step 2: the failed check by its words, never its code")
                        .anySatisfy(named -> assertThat(((Microcopy) named).key()).isEqualTo("check_daemon"));
                }));
        Row stored = Models.get(HostModel.class).findById(host.get(HostModel.ID));
        assertThat((String) stored.get(HostModel.ADMISSION)).as("step 2: still waiting")
            .isEqualTo(HostModel.ADMISSION_BLOCKED);
        assertThat(stored.get(HostModel.PROBED_AT)).as("step 2: the report was stored").isNotNull();

        // 3. The host page lists the failed required check first under Must pass, with how to fix it.
        HostPreflightReportView report = HostOverviewState.preflightReport(stored);
        assertThat(report.mustPass()).as("step 3: the failed check leads Must pass").isNotEmpty();
        PreflightCheckView first = report.mustPass().get(0);
        assertThat(first.name()).as("step 3: the unreachable daemon leads").isEqualTo("daemon");
        assertThat(first.label().key()).as("step 3: named in words").isEqualTo("check_daemon");
        assertThat(first.fix()).as("step 3: it says how to fix it").isNotNull();
        assertThat(first.fix().key()).isEqualTo("fix_daemon");
        assertThat(first.detail().key()).as("step 3: what it found is a worded finding, never a probe token")
            .isEqualTo(PreflightFinding.DAEMON_UNREACHABLE.copy().key());
        Microcopy failure = HostProbe.FailureKind.labelOf(stored.get(HostModel.LAST_ERROR_KIND));
        assertThat(failure.isLiteral()).as("step 3: the probe failure is one this build words").isFalse();
        assertThat(say(first.detail(), EN)).as("step 3: led by the probe failure in words")
            .startsWith(say(failure, EN) + ": ");
        assertThat(say(first.detail(), NL)).as("step 3: and in Dutch from the Dutch catalog")
            .startsWith(say(failure, NL) + ": ")
            .isNotEqualTo(say(first.detail(), EN));
        assertThat(say(PreflightFinding.wordsOf("a_later_finding", null, "stored words"), EN))
            .as("step 3: a finding this build does not know reads as its stored text").isEqualTo("stored words");
        assertThat(report.advice()).as("step 3: advice never holds a required check")
            .noneMatch(PreflightCheckView::required);

        // 3b. The volume probe could not read the host either: its finding says it could not check and why, never a
        //     "None" with advice to mount a filesystem the host may well have.
        assertThat(HostModel.volumeBackendOf(stored)).as("step 3b: the probe could not check")
            .isSameAs(VolumeBackend.UNCHECKED);
        assertThat(StorageAreas.first(stored).detail()).as("step 3b: and its first storage area keeps why")
            .isNotBlank();
        String hostPage = httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS,
            stored.get(HostModel.ID), RecordOverview.SLUG).toUrl(), sessionToken).body();
        assertThat(hostPage).as("step 3b: the host page says the volume storage could not be checked")
            .contains("Volume storage not checked")
            .doesNotContain("Mount a btrfs filesystem");

        // 4. An admitted host is only checked again: its verb says so, and checking never changes admission there.
        stored.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        assertThat(check.labelFor(stored).key()).as("step 4: an admitted host is checked again")
            .isEqualTo("check_again");

        // 5. (R10 N0) Its privileged helper: one older than this Hohenheim is a warning on its page and in the
        //    attention list, naming the one command that brings it level from the deployed jar, which carries the
        //    installer; a level one passes, and a root controller's server says nothing of a helper. Red on e78d9259:
        //    nothing asked the helper, and nothing said it was older.
        Row server = Models.get(HostModel.class).findById(host.get(HostModel.ID));
        String command = PrivilegedHelperCheck.levelCommand(server);
        assertThat(command).as("step 5: the installer printed from the jar into a private file, then its helper-only"
                + " mode run over ssh from a copy there")
            .startsWith("f=$(mktemp) && java -jar ")
            .contains(" " + HostInstallerCommand.FLAG + " > \"$f\" && ssh 'operator@check-journey.invalid' ")
            .contains("--helper-only --volume-root");
        assertThat(HostInstallerCommand.installer()).as("step 5: the jar carries the installer of this helper version")
            .contains("\nHELPER_VERSION=" + PrivilegedHelper.VERSION + "\n").contains("--helper-only)");
        HostPreflight.storeCheck(server, PrivilegedHelperCheck.NAME,
            PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(1), command));
        Row behind = Models.get(HostModel.class).findById(host.get(HostModel.ID));
        assertThat(say(HostPreflight.storedFinding(behind, PrivilegedHelperCheck.NAME), EN))
            .as("step 5: THE ASSERTION, the page's finding says it is older, the version this build brings and how to"
                + " bring it level (S1: it named only the oldest version that would do, never this build's)")
            .contains("version 1, older than version " + PrivilegedHelper.needed())
            .contains("the installer of this build brings version " + PrivilegedHelper.VERSION).contains(command);
        String title = "The privileged helper on check-journey does not do what this Hohenheim asks of it";
        assertThat(AttentionCollector.hosts()).as("step 5: and the attention list says so")
            .anySatisfy(item -> assertThat(say(item.title(), EN)).isEqualTo(title));
        HostPreflight.storeCheck(behind, PrivilegedHelperCheck.NAME,
            PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.VERSION), command));
        assertThat(AttentionCollector.hosts()).as("step 5: a level helper raises nothing")
            .noneSatisfy(item -> assertThat(say(item.title(), EN)).isEqualTo(title));
        assertThat(PrivilegedHelperCheck.of(null, command)).as("step 5: a root controller says nothing of a helper")
            .isNull();

        // 5a. (R13) A helper older than the newest text but lacking nothing this Hohenheim calls is no finding to act
        //     on: it passes, with a quiet line that a newer one exists and the command, and the attention list says
        //     nothing. Red on fee07841a: version 2 read "older than the version 3" and stood in the attention list,
        //     though version 3 only removed a verb.
        assertThat(PrivilegedHelper.needed()).as("step 5a: every verb this Hohenheim calls is done by an older one")
            .isLessThan(PrivilegedHelper.VERSION);
        HostPreflight.Check sufficient = PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(
            PrivilegedHelper.needed()), command);
        assertThat(sufficient.status()).as("step 5a: THE ASSERTION, it passes").isEqualTo(HostPreflight.STATUS_PASS);
        assertThat(say(Objects.requireNonNull(sufficient.found()).words(), EN))
            .as("step 5a: the quiet line says a newer one exists, and how to update")
            .contains("version " + PrivilegedHelper.needed() + ", which does all this Hohenheim asks of it")
            .contains("Version " + PrivilegedHelper.VERSION + " exists").contains(command).doesNotContain("older");
        HostPreflight.storeCheck(Models.get(HostModel.class).findById(host.get(HostModel.ID)),
            PrivilegedHelperCheck.NAME, sufficient);
        assertThat(AttentionCollector.hosts()).as("step 5a: and the attention list says nothing")
            .noneSatisfy(item -> assertThat(say(item.title(), EN)).isEqualTo(title));
        assertThat(say(PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.needed() - 1),
                command).found().words(), EN))
            .as("step 5a: one a verb needs more of is older than what that verb needs")
            .contains("older than version " + PrivilegedHelper.needed());
        assertThat(say(PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.needed()), command,
                PrivilegedHelper.AREAS_SINCE).found().words(), EN))
            .as("step 5a: a server keeping folders on further areas needs the areas' helper, and says so")
            .contains("older than version " + PrivilegedHelper.AREAS_SINCE);
        //     A helper as new as that which was installed again without an area (an installer run by hand without its
        //     --area) is no level helper: said in words with the roots it lost and the command naming them, and the
        //     attention list says it too.
        HostPreflight.Check withoutArea = PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(
            PrivilegedHelper.VERSION), command, PrivilegedHelper.AREAS_SINCE, List.of("/mnt/fast"));
        assertThat(List.of(withoutArea.status(), say(Objects.requireNonNull(withoutArea.found()).words(), EN)))
            .as("step 5a: THE ASSERTION, a helper that lost an area warns, naming it and the command")
            .satisfiesExactly(
                status -> assertThat(status).isEqualTo(HostPreflight.STATUS_WARN),
                words -> assertThat(String.valueOf(words)).contains("installed without the storage areas at /mnt/fast")
                    .contains(command));
        HostPreflight.storeCheck(Models.get(HostModel.class).findById(host.get(HostModel.ID)),
            PrivilegedHelperCheck.NAME, withoutArea);
        assertThat(AttentionCollector.hosts()).as("step 5a: and the attention list says it")
            .anySatisfy(item -> assertThat(say(item.title(), EN)).isEqualTo(title));
        HostPreflight.storeCheck(Models.get(HostModel.class).findById(host.get(HostModel.ID)),
            PrivilegedHelperCheck.NAME, sufficient);

        // 5b. (F37) A helper sudo refuses to run is said as its missing grant, with the command that grants it, never
        //     as "older". Red on eb5e8894: a helper sudo refused read as version 1.
        HostPreflight.Check ungranted = PrivilegedHelperCheck.of(
            new PrivilegedHelper.Standing(PrivilegedHelper.VERSION, false), command);
        assertThat(say(ungranted.found().words(), EN)).as("step 5b: THE ASSERTION, its grant is missing")
            .contains("sudoers grant is missing").contains(command).doesNotContain("older");

        // 5c. (F37) A server's read says what its helper does, asked again through Check again's own ask when the
        //     stored answer is older than the host facts' freshness, never the stale answer of the last start. Red on
        //     eb5e8894: a server's read said nothing of its helper.
        int localId = HostModel.localHostId();
        HostPreflight.storeCheck(Models.get(HostModel.class).findById(localId), PrivilegedHelperCheck.NAME,
            PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.VERSION), command));
        Map<String, Object> capabilities = new LinkedHashMap<>(RawValues.map(
            (Object) Models.get(HostModel.class).findById(localId).get(HostModel.CAPABILITIES)));
        Map<String, Object> checks = new LinkedHashMap<>(RawValues.map(capabilities.get(HostPreflight.CHECKS_KEY)));
        Map<String, Object> stale = new LinkedHashMap<>(RawValues.map(checks.get(PrivilegedHelperCheck.NAME)));
        stale.put("at", "2020-01-01T00:00:00Z");
        checks.put(PrivilegedHelperCheck.NAME, stale);
        capabilities.put(HostPreflight.CHECKS_KEY, checks);
        Models.get(HostModel.class).find().where(HostModel.ID.eq(localId))
            .assign(HostModel.CAPABILITIES, capabilities).updateAll();
        Row local = Models.get(HostModel.class).findById(localId);
        HostPreflight.Check live = PrivilegedHelperCheck.of(PrivilegedHelper.standing(HostShell.forHost(local)),
            PrivilegedHelperCheck.levelCommand(local));
        String read = McpCalls.readLines(HostModel.MODEL_ID, localId, TenantConduits.operator())
            .get(PrivilegedHelperCheck.READ_LINE);
        assertThat(String.valueOf(read)).as("step 5c: THE ASSERTION, its read is what its helper says now")
            .isEqualTo(live == null ? "null" : say(Objects.requireNonNull(live.found()).words(), EN));
        // The shared world's own server keeps no answer of this journey's.
        HostPreflight.storeCheck(Models.get(HostModel.class).findById(localId), PrivilegedHelperCheck.NAME, null);

        // 5d. (H2) A deploy levels this install's own helper with the words the page gives, without a running server:
        //     the jar's --helper-level prints the shipped and installed versions and the installer's arguments from
        //     the same builder the page's command takes them from, for a server with two further areas and for one
        //     with none. Red before H2: no command told a deploy which arguments level the helper. A pool of drives as
        //     they are beside them is never an --area: the installer refuses its filesystem, and the helper reaches it
        //     through the pool's own mounts (Gobelijn 2026-12-16: the printed arguments named /srv/pool/tardis and
        //     the installer changed nothing).
        String root = VolumeBackends.volumeRoot();
        int fast = HostFixtures.plantArea(localId, "Fast", "/mnt/h2-fast", HostFixtures.xfs());
        int slow = HostFixtures.plantArea(localId, "Slow", "/mnt/h2-slow", HostFixtures.btrfs());
        int joined = HostFixtures.plantArea(localId, "Tardis", "/srv/pool/tardis",
            VolumeBackendRegistry.require(JoinedVolumeKind.ID));
        List<String> withAreas;
        String pageWithAreas;
        try {
            withAreas = helperLevel();
            pageWithAreas = PrivilegedHelperCheck.levelCommand(Models.get(HostModel.class).findById(localId));
        } finally {
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.in(List.of(fast, slow, joined)))
                .delete();
        }
        assertThat(withAreas).as("step 5d: THE ASSERTION, the versions, each argument and the page's own command")
            .containsExactly("shipped " + PrivilegedHelper.VERSION, "installed " + PrivilegedHelper.installedHere(),
                "argument --helper-only", "argument --volume-root", "argument " + root, "argument --area",
                "argument /mnt/h2-fast", "argument --area", "argument /mnt/h2-slow", "command " + pageWithAreas);
        assertThat(pageWithAreas).as("step 5d: the page's command names the same arguments")
            .endsWith(" sudo bash \"$f\" --helper-only --volume-root \"" + root
                + "\" --area \"/mnt/h2-fast\" --area \"/mnt/h2-slow\"");
        String pageWithout = PrivilegedHelperCheck.levelCommand(Models.get(HostModel.class).findById(localId));
        assertThat(helperLevel()).as("step 5d: a server with no further area: the volume root alone, in both")
            .containsExactly("shipped " + PrivilegedHelper.VERSION, "installed " + PrivilegedHelper.installedHere(),
                "argument --helper-only", "argument --volume-root", "argument " + root, "command " + pageWithout);
        assertThat(pageWithout).endsWith(" sudo bash \"$f\" --helper-only --volume-root \"" + root + "\"");

        // 5e. (found 2026-12-07; KC1b R1) As a server is ADMITTED, the areas its helper was installed to keep folders
        //     on (install-host.sh --area) are registered, as server_area_set registers one: named after the mount
        //     point's last folder, said in its activity in en and nl with whether new database servers go there.
        //     Never taken: the helper's first root (the server's first area), a disk pool's mount, and a root that
        //     is, holds or lies in an Incus pool's mount or source. Red before: a fresh server's areas waited for an
        //     operator to name each one by hand.
        List<String> helperRoots = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.SHELLS.install(row -> (script, timeout) -> {
            asked.add(script);
            if (script.contains(PrivilegedHelper.Verb.HELPER_ROOTS.token())) {
                return new HostShell.Result(0, String.join("\n", helperRoots) + "\n");
            }
            return script.contains("df -B1") ? new HostShell.Result(0, "Size Avail\n107374182400 53687091200\n")
                : script.contains("findmnt -no FSTYPE") ? new HostShell.Result(0, "/mnt/kc1-fast\nxfs\nrw,prjquota\n"
                    + "target=/mnt/kc1-fast\n") : new HostShell.Result(0, "");
        });
        FakeIncusSocket incus = FakeIncusSocket.start();
        incus.daemon.poolSources.put("default-pool", "/data/kc1-src");
        incus.daemon.poolSources.put(FakeIncusTransport.SECOND_POOL, "/opt/kc1-incus/pool");
        int serverId = waitingIncusHost("kc1b-admit", incus);
        try {
            Row waiting = Models.get(HostModel.class).findById(serverId);
            String firstRoot = StorageAreas.first(waiting).root();
            helperRoots.addAll(List.of(firstRoot, "/mnt/kc1-fast", "/srv/pool/tank", PrivilegedHelper.INCUS_POOLS
                + "/default-pool", "/data/kc1-src/inner", "/opt/kc1-incus"));
            assertThat(say(HostAdmission.admit(waiting), EN)).as("step 5e: the admit step admits it")
                .isEqualTo("Host kc1b-admit passed every required check and is admitted");
            Row admitted = Models.get(HostModel.class).findById(serverId);
            assertThat(StorageAreas.of(admitted).stream().map(area -> say(area.name(), EN) + " " + area.root())
                    .toList())
                .as("step 5e: THE ASSERTION, the first area and the helper's further area under its mount point's"
                    + " name; no disk pool's mount, no Incus pool's mount, nothing in or over a pool's source")
                .containsExactly(say(StorageAreas.first(admitted).name(), EN) + " " + firstRoot,
                    "kc1-fast /mnt/kc1-fast");
            assertThat(adoptedSaid(serverId, EN)).as("step 5e: said in the server's activity, with the databases")
                .isEqualTo("Registered the storage area kc1-fast at /mnt/kc1-fast, which its helper keeps folders on;"
                    + " it offers fast synchronous writes, so new database servers go there");
            assertThat(adoptedSaid(serverId, NL)).as("step 5e: in Dutch too")
                .isEqualTo("Het opslaggebied kc1-fast op /mnt/kc1-fast geregistreerd, waarop zijn helper mappen"
                    + " bijhoudt; het biedt snelle synchrone schrijfacties, dus nieuwe databaseservers komen daar");

            // 5f. (KC1b R1) An ALREADY ADMITTED server adopts nothing after this: its helper keeping folders on an
            //     unregistered root, it is checked again, its helper asked as a deploy and a stale read ask it
            //     (askAndStore), and read: no area appears, and the helper is never even asked its roots. Red before:
            //     every check registered what the helper named, so an area an operator gave up came back.
            helperRoots.add("/mnt/kc1-late");
            asked.clear();
            HostAdmission.checkAndAdmit(admitted);
            PrivilegedHelperCheck.askAndStore(Models.get(HostModel.class).findById(serverId));
            McpCalls.readLines(HostModel.MODEL_ID, serverId, TenantConduits.operator());
            assertThat(StorageAreas.of(Models.get(HostModel.class).findById(serverId)).stream()
                    .map(StorageAreas.Area::root).toList())
                .as("step 5f: THE ASSERTION, no area appears on an admitted server").containsExactly(firstRoot,
                    "/mnt/kc1-fast");
            assertThat(asked).as("step 5f: nor is its helper asked which roots it keeps")
                .noneMatch(script -> script.contains(PrivilegedHelper.Verb.HELPER_ROOTS.token()));
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ROOT.eq("/mnt/kc1-fast")).delete();
            HardDeletes.byId(Models.get(HostModel.class), serverId);
            incus.close();
        }
    }

    /** @return a new Incus server on {@code incus} waiting for admission, its last preflight passing */
    private static int waitingIncusHost(String name, FakeIncusSocket incus) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, name);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        row.set(HostModel.MODE, HostModel.MODE_LOCAL);
        row.set(HostModel.INCUS_URL, incus.url());
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(row);
        HostFixtures.acknowledgePosture(row);
        HostPreflight.store(name, new HostPreflight.Report(List.of(
            new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "fake daemon"),
            new HostPreflight.Check(IncusPreflight.KERNEL_LANE_CHECK, HostPreflight.STATUS_PASS, true,
                "fake kernel-truth lane")),
            Map.of(HostPreflight.MEM_TOTAL_FACT, 16L * 1024 * 1024 * 1024), true, Now.instant(), null));
        return Models.get(HostModel.class).findByName(name).get(HostModel.ID);
    }

    /** @return the server's newest activity line, as its page writes it */
    private static String adoptedSaid(int serverId, LocaleChain locales) {
        AccessContext reader = TestAccessContexts.allAllowedReading(locales, ShippedCatalogs.shared());
        return HistoryText.detail(History.ofRecord(Models.get(HostModel.class), serverId, reader, null, 1).entries()
            .get(0), reader, null, FieldValueText.standard(), HistoryDetailPlace.ENTRY_PAGE);
    }

    /** @return the lines {@code --helper-level} prints against the shared world's database */
    private static List<String> helperLevel() {
        List<String> printed = new ArrayList<>();
        new HelperLevelCommand().run(OfflineCommandContext.parse(new String[] {HelperLevelCommand.FLAG},
            printed::add));
        return printed;
    }

    @Test
    void eachHostIsOfferedTheTrustVerbsOfItsOwnLanesOnly() {
        Row docker = sshHost("lanes-docker");
        Row incus = sshHost("lanes-incus");
        incus.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        incus.set(HostModel.INCUS_URL, "https://lanes-incus.invalid:8443");
        Models.get(HostModel.class).save(incus);
        incus = Models.get(HostModel.class).findById(incus.get(HostModel.ID));
        Row local = Models.get(HostModel.class).findById(HostModel.localHostId());

        // 1. An SSH host is offered the host-key scan, and none of the Incus verbs.
        assertThat(offer("scan_host_key", docker)).as("step 1: an SSH host scans its host key")
            .isInstanceOf(OperationPipeline.Offer.Available.class);
        assertThat(offer("scan_incus_cert", docker)).as("step 1: a Docker host has no Incus certificate")
            .isInstanceOf(OperationPipeline.Offer.Hidden.class);
        assertThat(offer("reap_controller_objects", docker)).as("step 1: nor Incus controller objects to reap")
            .isInstanceOf(OperationPipeline.Offer.Hidden.class);

        // 2. An Incus host over HTTPS is offered its certificate scan and the reaper.
        assertThat(offer("scan_incus_cert", incus)).as("step 2: an Incus host scans its certificate")
            .isInstanceOf(OperationPipeline.Offer.Available.class);
        assertThat(offer("reap_controller_objects", incus)).as("step 2: and may reap its controller objects")
            .isInstanceOf(OperationPipeline.Offer.Available.class);

        // 3. The local host has no SSH lane, so no host-key verb.
        assertThat(offer("scan_host_key", local)).as("step 3: the local host scans no SSH key")
            .isInstanceOf(OperationPipeline.Offer.Hidden.class);
    }

    @SuppressWarnings("unchecked")
    private static OperationPipeline.Offer offer(String id, Row host) {
        PanelAction<Row> placed = Stream.concat(HostLifecycleActions.placed().stream(),
                HostTrustActions.placed().stream())
            .filter(action -> action.id().equals(HohenheimIds.id(id))).findFirst().orElseThrow();
        return OperationPipeline.offer((Operation<Row, ?, ?>) placed.operation(), TenantConduits.operator(), host);
    }

    @Test
    void everyDeclaredCheckIsNamedAndSaysHowToFixItInBothCatalogs() throws IOException {
        Set<String> checks = new TreeSet<>(HostPreflight.DOCKER_BATTERY);
        checks.addAll(IncusPreflight.BATTERY);
        for (String language : List.of("en", "nl")) {
            String catalog = catalog(language);
            // 1. One name and one how-to-fix sentence per check the batteries can store, in every shipped language.
            for (String name : checks) {
                assertThat(catalog).as("step 1: " + language + " says how to fix " + name)
                    .contains("\"fix_" + name + "\"");
                assertThat(catalog).as("step 1: " + language + " names " + name)
                    .contains("\"" + HostPreflight.checkLabel(name).key() + "\"");
            }
            // 2. Every verdict a check can carry, and every way a probe can fail, reads as words.
            for (PreflightStatus status : PreflightStatus.values()) {
                assertThat(catalog).as("step 2: " + language + " words the verdict " + status)
                    .contains("\"" + status.label().key() + "\"");
            }
            for (HostProbe.FailureKind kind : HostProbe.FailureKind.values()) {
                assertThat(catalog).as("step 2: " + language + " words the probe failure " + kind)
                    .contains("\"" + kind.label().key() + "\"");
            }
            // 3. Every finding a check can store and every fact a battery measures reads as words.
            for (PreflightFinding finding : PreflightFinding.values()) {
                assertThat(catalog).as("step 3: " + language + " words the finding " + finding)
                    .contains("\"" + finding.copy().key() + "\"");
            }
            for (HostFact fact : HostFact.values()) {
                assertThat(catalog).as("step 3: " + language + " names the fact " + fact)
                    .contains("\"" + fact.label().key() + "\"");
            }
        }
    }

    private static PanelAction<Row> action(String id) {
        return HostLifecycleActions.placed().stream()
            .filter(action -> action.id().equals(HohenheimIds.id(id)))
            .findFirst().orElseThrow();
    }

    private static Row sshHost(String name) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, name);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.SSH_TARGET, "operator@" + name + ".invalid");
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
        Models.get(HostModel.class).save(row);
        return Models.get(HostModel.class).findById(row.get(HostModel.ID));
    }

    private static String catalog(String language) throws IOException {
        try (InputStream input = HostCheckAndAdmitJourneyTest.class
                .getResourceAsStream("/META-INF/microcopy/" + language + ".json")) {
            assertThat(input).as("the " + language + " catalog ships").isNotNull();
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
