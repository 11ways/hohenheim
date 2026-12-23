package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The instance Overview tab: the machinery already stamped disk observations and port
 * claims, and no page rendered either.
 *
 * AIDEV-NOTE: the pre-fix defects, verified 2026-08-11 -- ONE, the overview URL answered
 * 404 and the list row title opened the five-column edit form. TWO,
 * {@code DISK_USED_BYTES}/{@code DISK_LIMIT_BYTES} were written by
 * {@code ObserveInstanceDisk} and read by {@code AttentionCollector} ALONE, so an
 * operator could never see how full a disk was until it crossed the attention threshold.
 * THREE, the port ledger's published port appeared on no instance surface at all.
 */
class InstanceOverviewTest extends HohenheimTestBase {

    private static Integer instanceId;

    @BeforeAll
    static void seed() throws Exception {
        // The landing-row assertion must not depend on whether earlier classes filled the first page.
        freshSeededDatabase();
        instanceId = null;
    }

    /** The health verdict's headline for a workload its host refuses (AppHealth), which identifies the band. */
    private static final String BLOCKER_TITLE = "Cannot start yet";

    private int instance() {
        if (instanceId != null) {
            return instanceId;
        }
        var instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, "overview-instance");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "command", "sleep 60"));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instances.save(row);
        instanceId = row.get(InstanceModel.ID);
        return instanceId;
    }

    private String overviewUrl() {
        return "/admin/instances/" + instance() + "/page/overview";
    }

    /**
     * The page exists, is the list row's target, and carries the power controls as the
     * resource's OWN actions -- not a hand-rolled form beside them.
     */
    @Test
    void theOverviewIsTheRecordsLandingPageAndCarriesTheResourcesOwnActions()
            throws Exception {
        // 1. THE ABSENCE: pre-fix this URL answered 404.
        HttpResponse<String> page = adminGet(overviewUrl());
        assertThat(page.statusCode())
            .withFailMessage("step 1: the instance overview page does not exist (HTTP %s)",
                page.statusCode())
            .isEqualTo(200);

        // 2. The list row title opens it, so the operator lands on state rather than on
        //    a five-column edit form.
        HttpResponse<String> list = adminGet("/admin/instances");
        assertThat(list.body())
            .withFailMessage("step 2: the instance list row does not target the overview")
            .contains("/admin/instances/" + instanceId + "/page/overview");

        // 3. Power rides the resource's declared actions, translated through the standard
        //    invoke lane -- so their confirmations and capability gates come along.
        // The band is the FRAMEWORK's record_actions widget now, so its marker is that
        // widget's own class rather than a hand-written data attribute.
        assertThat(page.body()).as("step 3: the action block renders")
            .contains("cms-record-actions");
        assertThat(page.body())
            .withFailMessage("step 3: the deploy action is not projected onto the page")
            .contains("/invoke/hohenheim.deploy_instance");
        assertThat(page.body())
            .withFailMessage("step 3: invoke targets do not carry _return, so a refresh"
                + " result would leave the page the operator is on")
            .contains("_return");
    }

    /**
     * RESTART is one verb through the service, and the confirmation the resource declares
     * travels onto this page with it.
     */
    @Test
    void restartIsOfferedAsOneConfirmedActionThroughTheService() throws Exception {
        HttpResponse<String> page = adminGet(overviewUrl());

        // 1. The action is projected onto the page, through the standard invoke lane.
        assertThat(page.body())
            .withFailMessage("step 1: no restart action exists -- an operator would have"
                + " to press stop and then deploy by hand")
            .contains("/invoke/hohenheim.restart_instance");

        // 2. THE CONFIRMATION, asserted on the declaration the page renders rather than on
        //    a substring of step 1: a restart stops a running workload, so the affordance
        //    must ask first. (Pre-fix this step asserted contains("restart_instance"),
        //    which is a substring of step 1's own target and could never fail.)
        PanelAction<Row> restart = restartAction();
        assertThat(restart.confirmation())
            .withFailMessage("step 2: the restart action declares no confirmation, so the"
                + " rendered button stops a running workload on a single click")
            .isNotNull();
        assertThat(restart.confirmation().body().key())
            .as("step 2: and the dialog asks the restart question by name")
            .isEqualTo("restart_confirm");

        // 3. And the projection onto THIS page keeps it: the rendered control carries the
        //    declared confirmation, not just the target URL. It rides the markup as the
        //    microcopy KEY (the CmsConfirm directive resolves the copy client-side), so
        //    the key is what a server-rendered body can be asked for.
        assertThat(page.body())
            .withFailMessage("step 3: the rendered restart control does not carry the"
                + " confirmation the resource declared")
            .contains("restart_confirm");
    }

    /**
     * The Root disk gauge of a rendered overview: from its label to the next widget (the order is memory, CPU, root
     * disk, so the disk is the last usage gauge), so the memory and CPU gauges before it never answer for the disk.
     */
    private static String diskGauge(String page) {
        // The gauge's own heading, never the page's serialized render data, which may name it too.
        int start = page.indexOf(">Root disk<");
        assertThat(start).as("the overview draws the Root disk gauge's heading").isNotNegative();
        assertThat(page.indexOf("widget widget-usage", start))
            .as("the Root disk gauge is the last usage gauge").isNegative();
        int next = page.indexOf("\"widget widget-", start);
        return page.substring(start, next < 0 ? page.length() : next);
    }

    /** The placed restart operation, which the overview page projects. */
    private static PanelAction<Row> restartAction() {
        for (PanelAction<Row> action : InstanceParts.admin().actions()) {
            if ("restart_instance_now".equals(action.id().getPath())) {
                return action;
            }
        }
        throw new AssertionError("the instance entry places no restart_instance_now action");
    }

    /**
     * Disk is an EXPLICIT not-measured state on a runtime that measures nothing, and a
     * real bar the moment an observation lands. Never a zero bar reading as "empty disk".
     */
    @Test
    void diskRendersNotMeasuredForDockerAndARealBarOnceObserved() throws Exception {
        var instances = Models.get(InstanceModel.class);

        // 1. Docker stamps nothing: the honest rendering is a named state, not a bar.
        HttpResponse<String> unmeasured = adminGet(overviewUrl());
        // The not-measured posture is the usage widget's own built-in state now (the
        // page used to spell it in a bespoke template branch); the SEMANTIC assertion is
        // unchanged -- a named state, never a bar.
        assertThat(diskGauge(unmeasured.body()))
            .withFailMessage("step 1: an unmeasured disk does not render an explicit state")
            .contains("widget-usage-unmeasured");
        assertThat(diskGauge(unmeasured.body()))
            .withFailMessage("step 1: a zero usage bar rendered over a disk nobody"
                + " measured -- that reads as an empty disk")
            .doesNotContain("<pl-usage-bar");

        // 2. Stamp the observation the disk sweeper writes. THE DEFECT: pre-fix these
        //    two columns reached no page at all.
        Row row = instances.findById(instance());
        row.set(InstanceModel.DISK_USED_BYTES, 3_221_225_472L);
        row.set(InstanceModel.DISK_LIMIT_BYTES, 4_294_967_296L);
        row.set(InstanceModel.DISK_OBSERVED_AT, Instant.parse("2026-08-11T08:00:00Z"));
        instances.save(row);
        try {
            HttpResponse<String> measured = adminGet(overviewUrl());
            assertThat(diskGauge(measured.body()))
                .withFailMessage("step 2: a stored disk observation still renders nowhere")
                .doesNotContain("widget-usage-unmeasured")
                .contains("<pl-usage-bar");
            assertThat(measured.body()).as("step 2: with the stored numbers, humanized")
                .contains("3 GB").contains("4 GB");
            assertThat(measured.body()).as("step 2: and the observation's own timestamp")
                .contains("2026-08-11T08:00:00Z");

            // 3. A limit of 0 rations nothing, so it falls back to not-measured rather
            //    than dividing by it.
            Row unenforced = instances.findById(instanceId);
            unenforced.set(InstanceModel.DISK_LIMIT_BYTES, 0L);
            instances.save(unenforced);
            assertThat(diskGauge(adminGet(overviewUrl()).body()))
                .as("step 3: a zero ceiling is silence, never a full bar")
                .contains("widget-usage-unmeasured");
        } finally {
            Row cleared = instances.findById(instanceId);
            cleared.set(InstanceModel.DISK_USED_BYTES, (Long) null);
            cleared.set(InstanceModel.DISK_LIMIT_BYTES, (Long) null);
            cleared.set(InstanceModel.DISK_OBSERVED_AT, (Instant) null);
            instances.save(cleared);
        }
    }

    /**
     * The published port reaches a page, joined to the host address -- and when the host
     * declares no public address the page SAYS so instead of inventing localhost.
     */
    @Test
    void theLedgersPublishedPortRendersWithItsHostAddress() throws Exception {
        int id = instance();
        int localHost = HostModel.localHostId();
        PortLedger.claim(localHost, null, 25565, "tcp", InstanceModel.MODEL_ID, id,
            "overview test");
        // A held claim reads In use only while its workload runs (a stopped one's reads Reserved, see
        // aPreallocatedPortReadsInUseWhileItsWorkloadRuns), so this journey's workload runs.
        Row running = Models.get(InstanceModel.class).findById(id);
        running.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
        Models.get(InstanceModel.class).save(running);
        try {
            // 1. THE DEFECT: pre-fix the ledger's claim appeared on no instance surface.
            HttpResponse<String> page = adminGet(overviewUrl());
            assertThat(page.body())
                .withFailMessage("step 1: the instance's published port renders nowhere")
                .contains("data-endpoint-port=\"25565\"");
            assertThat(page.body())
                .as("step 1: the port's state is said in operator words, never the ledger's own status")
                .contains("data-endpoint-state=\"port_in_use\"").contains("In use")
                .doesNotContain(">held<").doesNotContain(">Claim<");

            // 2. The host declares no public IP in this harness, so the page says so
            //    rather than printing a reachable-looking localhost. The precondition is
            //    PINNED, never branched on: a harness host that ever gained a public IPv4
            //    would silently stop testing the no-address rendering altogether.
            Row server = Models.get(HostModel.class).findById(localHost);
            String declared = server.get(HostModel.PUBLIC_IPV4);
            assertThat(declared == null ? "" : declared.strip())
                .withFailMessage("step 2: the fixture host must declare NO public IPv4 for"
                    + " the no-address rendering to be under test (found '%s')", declared)
                .isEmpty();
            assertThat(page.body())
                .withFailMessage("step 2: a port was rendered with no address and no"
                    + " statement that the host declares none")
                .contains("data-endpoint-noaddress");

            // 3. Declare one: the address now joins the port.
            server.set(HostModel.PUBLIC_IPV4, "203.0.113.7");
            Models.get(HostModel.class).save(server);
            try {
                assertThat(adminGet(overviewUrl()).body())
                    .as("step 3: the declared host address joins the published port")
                    .contains("203.0.113.7:25565");
            } finally {
                Row restore = Models.get(HostModel.class).findById(localHost);
                restore.set(HostModel.PUBLIC_IPV4, declared);
                Models.get(HostModel.class).save(restore);
            }
        } finally {
            PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
            Row stopped = Models.get(InstanceModel.class).findById(id);
            stopped.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            Models.get(InstanceModel.class).save(stopped);
        }

        // 4. With the claim gone the page draws no Ports card at all (an app reached through its
        //    addresses alone has none), never ledger words about a claim it does not hold.
        assertThat(adminGet(overviewUrl()).body())
            .as("step 4: no claim draws no Ports card")
            .doesNotContain("data-endpoint-port")
            .doesNotContain("holds no port claim")
            .doesNotContain("No published port");
    }

    /**
     * A pre-allocated port (a game server's published port) reads Reserved only while nothing runs on it.
     *
     * AIDEV-NOTE: the round r3c defect, seen live on daystrom 2026-10-14: a running Minecraft server answered on its
     * published port 30000 and its Connect to card still said Reserved, because the state read the claim's allocation
     * mode alone. A pre-allocated claim is the owner's number for life; whether the port is in use is the RECORD's
     * question, answered by {@code InstanceStatus.servable}.
     */
    @Test
    void aPreallocatedPortReadsInUseWhileItsWorkloadRuns() throws Exception {
        int id = instance();
        var instances = Models.get(InstanceModel.class);
        PortLedger.claimPreallocated(HostModel.localHostId(), null, 25566, "tcp", InstanceModel.MODEL_ID, id,
            "overview test");
        try {
            // 1. Stopped: the number is held for it, nothing listens, so it is Reserved.
            assertThat(adminGet(overviewUrl()).body())
                .as("step 1: a stopped instance's pre-allocated port is reserved")
                .contains("data-endpoint-state=\"reserved\"").contains("Reserved");

            // 2. THE DEFECT: running, the workload holds the port, so it is In use (pre-fix: still Reserved).
            Row running = instances.findById(id);
            running.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
            instances.save(running);
            assertThat(adminGet(overviewUrl()).body())
                .as("step 2: a running instance's pre-allocated port is in use")
                .contains("data-endpoint-state=\"port_in_use\"").contains("In use")
                .doesNotContain("data-endpoint-state=\"reserved\"");

            // 3. Parked by a changed declaration, the claim is being freed whatever the workload does.
            PortLedger.parkPreallocatedClaims(InstanceModel.MODEL_ID, id);
            assertThat(adminGet(overviewUrl()).body())
                .as("step 3: a parked pre-allocated port is being freed")
                .contains("data-endpoint-state=\"port_freeing\"");
        } finally {
            Row stopped = instances.findById(id);
            stopped.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            instances.save(stopped);
            PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
        }
    }

    /**
     * A refused deploy leaves a DURABLE explanation on the record, not a one-shot toast.
     *
     * AIDEV-NOTE: step 4 is the whole point and is the assertion a flash toast can never
     * satisfy -- the session bucket is emptied by the read, so a reload, a second operator
     * or the same operator tomorrow used to get nothing at all. Before this, the overview
     * of an instance whose host was not admitted was byte-identical to one whose host was
     * fine: state "Created", Deploy offered, no reason anywhere.
     */
    @Test
    void aBlockedHostIsStatedOnTheOverviewAndNotOnlyToasted() throws Exception {
        var servers = Models.get(HostModel.class);
        int serverId = HostModel.localHostId();
        // The whole fixture-written state, not just admission: admitLocal also stamps the
        // posture, the preflight and its acknowledgement, and the local host is one row
        // every class in the fork shares.
        HostFixtures.LocalHostState localBefore = HostFixtures.captureLocal();

        try {
            // 1. THE NEGATIVE ANCHOR: a FULLY placeable host, so the page says nothing
            //    about blockers. Without this the next step cannot distinguish "explains
            //    the block" from "always shows a warning" -- and admission alone is not
            //    enough: the gate also asks for identity, posture, preflight and contact.
            HostFixtures.admitLocal();
            // The explanation is the record's health band now (the framework draws the
            // resource's verdict first), identified by the headline it carries.
            assertThat(adminGet(overviewUrl()).body())
                .as("step 1: an admitted host produces no blocker banner")
                .doesNotContain(BLOCKER_TITLE);

            // 2. Block the host and change NOTHING else.
            Row server = servers.findById(serverId);
            server.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
            servers.save(server);

            String blocked = adminGet(overviewUrl()).body();
            assertThat(blocked)
                .withFailMessage("step 2: the overview does not state the blocking condition,"
                    + " so the only explanation is the toast that follows the click")
                .contains(BLOCKER_TITLE);

            // 3. It points at the host whose Check and admit fixes it -- an explanation
            //    with no lever is only half an answer.
            assertThat(blocked)
                .as("step 3: and links to the host that must be fixed")
                .contains("/admin/hosts/" + serverId + "/page/overview");

            // 4. Deploy is STILL offered: keep-and-explain, pinned against a later
            //    well-meaning hide. The button is what proves the refusal is about the
            //    host rather than about the operator's own authority.
            assertThat(blocked)
                .as("step 4: the deploy control is still offered")
                .contains("/invoke/hohenheim.deploy_instance");

            // 5. THE DURABILITY: ask again, with no action in between. A toast is gone by
            //    now; this must not be.
            assertThat(adminGet(overviewUrl()).body())
                .withFailMessage("step 5: the explanation did not survive a second render --"
                    + " it is action-scoped after all, which is the defect being fixed")
                .contains(BLOCKER_TITLE);
        } finally {
            localBefore.restore();
        }
    }

    /**
     * The per-record activity band: what happened to THIS instance, and only this one.
     *
     * AIDEV-NOTE: the discriminator is the ACTIVITY ROW ID in the entry link, not the row's
     * rendered text. Activity titles are the localized verb plus a captured record title,
     * which is blank for both instances here -- so "Created * Instance" appears for the
     * decoy too and a text assertion would pass against a band filtered on the MODEL alone,
     * which is precisely the wrong filter this band could regress to.
     */
    @Test
    void theOverviewShowsThisRecordsActivityAndNoOtherRecords() throws Exception {
        var instances = Models.get(InstanceModel.class);
        Row decoy = instances.createEmptyRow();
        decoy.set(InstanceModel.NAME, "activity-decoy-instance");
        decoy.set(InstanceModel.KIND, "hohenheim:docker_container");
        decoy.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "command", "sleep 60"));
        decoy.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        decoy.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instances.save(decoy);

        try {
            // 1. One recorded action per instance, so a band filtered on the model alone
            //    would show both and a correctly filtered one shows exactly one.
            History.event(instances, instance(), Change.fact(HohenheimActivityAction.DEPLOYED,
                Map.of(HohenheimActivityAction.TRIGGER_KEY, "overview band fixture")));
            History.event(instances, decoy.get(InstanceModel.ID), Change.fact(HohenheimActivityAction.DEPLOYED,
                Map.of(HohenheimActivityAction.TRIGGER_KEY, "decoy fixture")));

            String mine = latestActionId(instance());
            String theirs = latestActionId(decoy.get(InstanceModel.ID));
            assertThat(mine).as("step 1: this instance has an action").isNotNull();
            assertThat(theirs).as("step 1: the decoy has one too").isNotNull();

            // 2. The page shows a Recent card, and it lists this instance's own entry.
            navigateToApp(overviewUrl());
            waitForHydration();
            Locator recent = page.locator("pl-card").filter(new Locator.FilterOptions().setHas(
                page.locator("pl-card-title").getByText("Recent", new Locator.GetByTextOptions().setExact(true))));
            assertThat(recent.count()).as("step 2: the overview shows one Recent card").isEqualTo(1);
            assertThat(recent.locator("[href*='/admin/activity/" + mine + "']").count())
                .as("step 2: it lists this instance's own activity entry").isEqualTo(1);

            // 3. And NOT the other instance's -- the read is this record's history, not the model's.
            assertThat(page.locator("[href*='/admin/activity/" + theirs + "']").count())
                .as("step 3: another instance's activity never shows on this page").isZero();
        } finally {
            HardDeletes.row(instances, decoy);
        }
    }

    /** The newest action id written about one instance, or null. */
    private static String latestActionId(Object recordId) {
        List<RecordedChanges.Recorded> history = RecordedChanges.of(Models.get(InstanceModel.class), recordId);
        return history.isEmpty() ? null : history.get(history.size() - 1).actionId();
    }
}
