package be.elevenways.hohenheim.test.instance;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceShell;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The interactive shell's THREE gates, each proved as a refusal AND as an absence in the
 * UI, with a positive anchor beside every negative so none of them is vacuous.
 *
 * No daemon is needed: every refusal here fires before any driver call, which is the
 * point -- a gate that only holds once the daemon answers is not a gate; the one driver
 * call (an Incus workspace past all three gates) meets a daemon that is not there. The half
 * that genuinely needs a workload (the session itself, the uid it lands as, resize, teardown)
 * is {@code InstanceShellLiveTest} for Docker and {@code IncusGuestAccessLiveTest} for Incus.
 *
 * AIDEV-NOTE: the capability walk under test is the PRINCIPAL-only one, because that is
 * what a WebSocket handshake has. Driving it through
 * {@code HohenheimAccess.requireOperationCapability} instead would have passed for
 * everyone -- that funnel default-ALLOWS when no tenant conduit is in flight, which is
 * exactly a socket. This suite would not have caught that; the direct principal argument
 * on {@code InstanceShell.open} is what makes it catchable.
 */
class InstanceShellGateTest extends HohenheimTestBase {

    private static final String PREFIX = "shellgate-";

    /** A docker_container: a real Docker workload that runs as ROOT in its container. */
    private static int rootWorkloadId;

    /** A workspace on an Incus host: a non-root uid, on a runtime whose shell is an interactive exec. */
    private static int incusWorkspaceId;

    private static UUID shellUserId;
    private static UUID consoleUserId;
    private static UUID strangerUserId;
    private static Principal shellPrincipal;
    private static Principal strangerPrincipal;
    private static String shellSession;
    private static String consoleSession;

    @BeforeAll
    static void seed() {
        rootWorkloadId = dockerInstance(PREFIX + "root-workload");
        incusWorkspaceId = incusWorkspace(PREFIX + "incus-workspace");

        shellUserId = ApiSupport.user("shell@shellgate.test", "Shell Delegate");
        consoleUserId = ApiSupport.user("console@shellgate.test", "Console Delegate");
        strangerUserId = ApiSupport.user("stranger@shellgate.test", "Stranger");
        shellPrincipal = new UserPrincipal(shellUserId, "Shell Delegate");
        strangerPrincipal = new UserPrincipal(strangerUserId, "Stranger");

        // The delegation under test: `shell` on both records, and nothing else.
        for (int instanceId : List.of(rootWorkloadId, incusWorkspaceId)) {
            RecordGrants.grant(GrantSubjectType.USER, shellUserId, InstanceModel.MODEL_ID,
                instanceId, HohenheimCapabilities.SHELL, true);
        }
        // The counterfactual delegate: console is the OTHER terminal verb, and it must not
        // reach this one.
        RecordGrants.grant(GrantSubjectType.USER, consoleUserId, InstanceModel.MODEL_ID,
            rootWorkloadId, HohenheimCapabilities.CONSOLE, true);

        shellSession = sessionFor(shellUserId).token();
        consoleSession = sessionFor(consoleUserId).token();
    }

    @AfterAll
    static void cleanUp() {
        Model instances = Models.get(InstanceModel.class);
        for (Row row : instances.find().where(InstanceModel.NAME.startsWith(PREFIX))
                .withTrashed().all()) {
            HardDeletes.byId(instances, row.get(InstanceModel.ID));
        }
    }

    /**
     * GATE 1, the capability: the tab is offered and reachable for a {@code shell}
     * delegate and for nobody else -- console, the neighbouring terminal verb, included.
     */
    @Test
    void theShellTabAnswersToTheShellCapabilityAndNeverToConsole() throws Exception {
        String record = "/manage/instances/" + rootWorkloadId;

        // 1. The console delegate reaches the record at all -- without this the rest is
        //    vacuous, because a 403 would hide the tab for the wrong reason.
        HttpResponse<String> asConsole = httpGet(record, consoleSession);
        assertThat(asConsole.statusCode())
            .as("step 1: the console delegate sees the record")
            .isEqualTo(200);

        // 2. ...and its Console tab offers no shell mode, and the shell route cannot be reached by hand. A hidden
        //    mode is an affordance; the 404 is the gate.
        HttpResponse<String> consoleTab = httpGet(record + "/page/console", consoleSession);
        assertThat(consoleTab.statusCode())
            .as("step 2: the console delegate opens its Console tab")
            .isEqualTo(200);
        assertThat(consoleTab.body())
            .withFailMessage("step 2: a console-only delegate is offered the SHELL mode --"
                + " console is stdin to the workload's own process, never a new program")
            .doesNotContain("/page/shell");
        assertThat(httpGet(record + "/page/shell", consoleSession).statusCode())
            .withFailMessage("step 2: a console-only delegate can reach the shell route by hand")
            .isEqualTo(404);

        // 3. Positive anchor: the shell delegate is offered the Console tab, which opens on the shell (the one mode
        //    it holds), AND can open the shell route itself, so step 2 is a gate rather than a mode for nobody.
        HttpResponse<String> asShell = httpGet(record, shellSession);
        assertThat(asShell.body())
            .as("step 3: a shell delegate is offered the Console tab")
            .contains("/page/console");
        assertThat(httpGet(record + "/page/console", shellSession).body())
            .as("step 3: whose Console tab opens on the shell")
            .contains("data-shell-runs-as-root");
        assertThat(httpGet(record + "/page/shell", shellSession).statusCode())
            .as("step 3: and can open the shell route")
            .isEqualTo(200);
    }

    /**
     * GATE 2, the uid: a workload running as root in its container is refused BY NAME to a shell delegate, and the
     * tab says so instead of offering a terminal that would never open; whoever may exec there passes it.
     */
    @Test
    void aRootRunningWorkloadIsRefusedByNameAndSaysSoOnItsTab() throws Exception {
        // 1. The tab renders for the capability holder -- the refusal is content, not a 404.
        HttpResponse<String> page = httpGet(
            "/manage/instances/" + rootWorkloadId + "/page/shell", shellSession);
        assertThat(page.statusCode()).as("step 1: the tab renders for a shell delegate")
            .isEqualTo(200);

        // 2. ...and names the reason, rather than drawing a terminal or an error alert.
        assertThat(page.body())
            .withFailMessage("step 2: a root-running workload does not state that a shell"
                + " is only offered where the workload runs as its own non-root user")
            .contains("data-shell-runs-as-root");
        assertThat(page.body())
            .withFailMessage("step 2: and still draws a terminal it could never connect")
            .doesNotContain("data-shell-available");

        // 3. THE GATE: the funnel refuses the same thing, by name. A hidden affordance is
        //    not a gate -- this is what the WebSocket handshake reaches.
        markRunning(rootWorkloadId);
        Throwable refused = catchThrowable(() -> new InstanceShell().open(
            rootWorkloadId, shellPrincipal, 80, 24, text -> { }, () -> { }));
        assertThat(keyOf(refused))
            .withFailMessage("step 3: a shell was NOT refused for a workload that runs as"
                + " uid 0 inside its container -- uid 0 there is uid 0 on the host, and"
                + " that gate is the entire security argument for this feature (got: "
                + refused + ")")
            .isEqualTo("shell_requires_nonroot_workload");

        // 4. The holder of exec (the operator) passes the uid gate on the same workload: exec already runs anything as
        //    root there. A docker_container has no streaming lane, so it is the DRIVER gate that answers now.
        assertThat(httpGet("/admin/instances/" + rootWorkloadId + "/page/shell", sessionToken).body())
            .as("step 4: the exec holder's tab no longer says root closes the shell")
            .doesNotContain("data-shell-runs-as-root")
            .contains("data-shell-unsupported");
        assertThat(keyOf(catchThrowable(() -> new InstanceShell().open(rootWorkloadId,
                TenantConduits.operatorPrincipal(), 80, 24, text -> { }, () -> { }))))
            .as("step 4: and the funnel refuses it at the driver gate, by name")
            .isEqualTo("shell_unsupported_runtime");
    }

    /**
     * GATE 3, the driver: an Incus workspace has a pseudo-terminal lane (an interactive exec), so its tab offers the
     * terminal once it runs, and the funnel passes every gate to the driver, whose daemon is unreachable here
     * (IncusGuestAccessLiveTest is the session itself on a real daemon).
     */
    @Test
    void anIncusWorkspaceOffersItsShellOnceItRuns() throws Exception {
        // 1. Not running yet: the tab says so, never that the runtime has no shell.
        HttpResponse<String> page = httpGet(
            "/manage/instances/" + incusWorkspaceId + "/page/shell", shellSession);
        assertThat(page.statusCode()).as("step 1: the tab renders for a shell delegate")
            .isEqualTo(200);
        assertThat(page.body()).as("step 1: a stopped Incus workspace states it does not run")
            .contains("data-shell-not-running")
            .doesNotContain("data-shell-unsupported");

        // 2. Running: the terminal is drawn.
        markRunning(incusWorkspaceId);
        assertThat(httpGet("/manage/instances/" + incusWorkspaceId + "/page/shell", shellSession).body())
            .as("step 2: a running Incus workspace offers its terminal")
            .contains("data-shell-available");

        // 3. The funnel passes all three gates: the refusal is the driver's own failure to open (its host has no
        //    daemon to reach), never a gate's key (instance_not_permitted, shell_requires_nonroot_workload,
        //    shell_unsupported_runtime).
        Throwable refused = catchThrowable(() -> new InstanceShell().open(
            incusWorkspaceId, shellPrincipal, 80, 24, text -> { }, () -> { }));
        assertThat(keyOf(refused))
            .withFailMessage("step 3: an Incus workspace's shell was refused by a gate, not by its driver (got: "
                + refused + ")")
            .isEqualTo("shell_failed");
    }

    /**
     * The capability gate on the funnel itself: a principal holding nothing is refused
     * with the SAME text as for an instance that does not exist, and an anonymous
     * (absent) principal is refused too. A refusal that names the difference is an
     * instance-existence oracle.
     */
    @Test
    void theFunnelRefusesAStrangerIdenticallyToAMissingInstanceAndRefusesNoPrincipal() {
        int missingId = rootWorkloadId + 987_654;
        assertThat(Models.get(InstanceModel.class).findById(missingId))
            .as("step 1: the control id really is absent").isNull();

        String forReal = keyOf(catchThrowable(() -> new InstanceShell().open(
            rootWorkloadId, strangerPrincipal, 80, 24, text -> { }, () -> { })));
        String forMissing = keyOf(catchThrowable(() -> new InstanceShell().open(
            missingId, strangerPrincipal, 80, 24, text -> { }, () -> { })));

        assertThat(forReal)
            .as("step 2: a stranger's shell is refused by capability")
            .isEqualTo("instance_not_permitted");
        assertThat(forReal)
            .as("step 2: and a nonexistent id answers IDENTICALLY -- no existence oracle")
            .isEqualTo(forMissing);

        // 3. No identity at all fails CLOSED. This is the case the conduit-based gate
        //    would have ALLOWED, so it is asserted directly rather than inferred.
        assertThat(keyOf(catchThrowable(() -> new InstanceShell().open(
                rootWorkloadId, null, 80, 24, text -> { }, () -> { }))))
            .withFailMessage("step 3: a shell opened with NO principal -- the socket lane"
                + " must fail closed, never fall through to a system-work allowance")
            .isEqualTo("instance_not_permitted");
    }

    /**
     * The capability is DELEGABLE and is NOT folded into the manage umbrella: a manage
     * holder does not silently acquire an interactive terminal on every record they
     * already administer.
     */
    @Test
    void manageDoesNotImplyShell() {
        UUID managerId = ApiSupport.user("manager@shellgate.test", "Manager");
        RecordGrants.grant(GrantSubjectType.USER, managerId, InstanceModel.MODEL_ID,
            rootWorkloadId, HohenheimCapabilities.MANAGE, true);
        Principal manager = new UserPrincipal(managerId, "Manager");

        // 1. Positive anchor: manage really does imply the verbs it is documented to imply.
        assertThat(HohenheimAccess.hasInstanceCapability(
                manager, rootWorkloadId, HohenheimCapabilities.CONSOLE))
            .as("step 1: manage implies console")
            .isTrue();

        // 2. ...and does NOT reach shell. Implication is retroactive, so folding shell in
        //    would hand a terminal to every already-stored manage grant.
        assertThat(HohenheimAccess.hasInstanceCapability(
                manager, rootWorkloadId, HohenheimCapabilities.SHELL))
            .withFailMessage("step 2: manage implies SHELL -- that silently grants an"
                + " interactive terminal to every manage grant already in the database")
            .isFalse();

        // 3. And the funnel agrees with the walk.
        assertThat(keyOf(catchThrowable(() -> new InstanceShell().open(
                rootWorkloadId, manager, 80, 24, text -> { }, () -> { }))))
            .as("step 3: the funnel refuses a manage-only holder")
            .isEqualTo("instance_not_permitted");
    }

    // -- fixtures -------------------------------------------------------------

    private static void markRunning(int instanceId) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.findById(instanceId);
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
        instances.save(row);
    }

    private static int dockerInstance(String name) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    /** A workspace on an Incus host: a NON-root uid, on a host whose daemon does not answer. */
    private static int incusWorkspace(String name) {
        Model servers = Models.get(HostModel.class);
        Row host = servers.createEmptyRow();
        host.set(HostModel.NAME, PREFIX + "incus-host");
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        host.set(HostModel.SSH_TARGET, "nobody@shellgate-incus.invalid");
        servers.save(host);
        int hostId = Models.get(HostModel.class).findByName(PREFIX + "incus-host")
            .get(HostModel.ID);

        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:workspace");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("start_command", "sleep 300")));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.HOST_ID, hostId);
        // The seeded node-22 image; the workspace kind refuses to resolve without one.
        row.set(InstanceModel.RUNTIME_IMAGE_ID, 1);
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    /** The MACHINE KEY of a refusal; the class name for anything that is not one. */
    private static String keyOf(Throwable thrown) {
        if (!(thrown instanceof Violations violations)) {
            return thrown == null ? "" : thrown.getClass().getSimpleName();
        }
        List<Violation> all = violations.all();
        return all.isEmpty() ? "" : all.get(0).message().key();
    }
}
