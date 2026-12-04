package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.DriveCounter;
import be.elevenways.hohenheim.server.host.DriveSmart;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.routing.RouteLocales;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.Principal;
import com.microsoft.playwright.Locator;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The server surface as EVIDENCE, not prose: the detail form must be side-effect-free,
 * the stored preflight report must reach a page, and the list cell must be structured.
 *
 * AIDEV-NOTE: the defects this pins, pre-fix (2026-08-11):
 * ONE, rendering the detail form ran {@code HostService.probeAndStore} as a side effect
 * of computing the {@code live_overview} pseudo-field, overwriting health columns on a
 * page VIEW. TWO, six more Computed pseudo-fields flattened structured, timestamped trust
 * and kernel evidence into localized sentences on the edit form. THREE, the per-check
 * preflight report {@code HostPreflight.store} persists was rendered NOWHERE -- the
 * overview subpage answering 404 was the literal proof. All three failed pre-fix.
 */
class HostOverviewTest extends HohenheimTestBase {

    /** The quarantine alert's own title copy, which identifies the band. */
    private static final String QUARANTINE_TITLE = "This host is quarantined";

    /**
     * Rendering the server DETAIL FORM contacts no daemon and overwrites nothing: a page
     * view is a read. Pre-fix the {@code live_overview} Computed called
     * {@code probeAndStore} at render time, which stamped {@code last_error_kind} =
     * {@code not_pinned} onto a freshly enrolled host just because somebody LOOKED at it.
     */
    @Test
    void renderingTheHostDetailFormIsSideEffectFree() throws Exception {
        // 1. Enroll a remote host that has never been probed: health columns clean.
        int hostId = enrollHost("overview-side-effect");
        Row host = Models.get(HostModel.class).findById(hostId);
        assertThat((String) host.get(HostModel.LAST_ERROR_KIND))
            .as("step 1: a never-probed host carries no error kind").isNull();

        // 2. THE DEFECT. Render the detail form and read the record back.
        long constructions = DockerClient.constructionCount();
        HttpResponse<String> detail = adminGet("/admin/hosts/" + hostId);
        assertThat(detail.statusCode()).as("step 2: the detail form renders").isEqualTo(200);

        Row after = Models.get(HostModel.class).findById(hostId);
        assertThat((String) after.get(HostModel.LAST_ERROR_KIND))
            .withFailMessage("step 2: rendering the detail form overwrote the host's"
                + " health columns (last_error_kind = '%s') -- a page view ran a live"
                + " probe as a side effect", after.get(HostModel.LAST_ERROR_KIND))
            .isNull();
        assertThat(DockerClient.constructionCount())
            .as("step 2: and no daemon client was constructed for a page view")
            .isEqualTo(constructions);

        // 3. The form carries no live-overview pseudo-field at all; probing is an
        //    explicit action now.
        assertThat(detail.body())
            .as("step 3: the live_overview pseudo-field is gone from the form")
            .doesNotContain("data-path=\"live_overview\"");
    }

    /**
     * The edit form carries ONLY genuinely editable fields: the six status pseudo-fields
     * (plus the computed client-certificate display) render on the Overview page instead
     * of masquerading as form inputs.
     */
    @Test
    void theEditFormCarriesOnlyEditableFields() throws Exception {
        int hostId = enrollHost("overview-edit-form");
        HttpResponse<String> detail = adminGet("/admin/hosts/" + hostId);
        assertThat(detail.statusCode()).isEqualTo(200);
        for (String fake : List.of("live_overview", "host_key_state", "identity_public_key",
                "kernel_isolation_state", "incus_cert_state", "incus_client_cert")) {
            assertThat(detail.body())
                .withFailMessage("the EDIT form still renders the '%s' pseudo-field", fake)
                .doesNotContain("data-path=\"" + fake + "\"");
        }
        // The write-only trust token is a REAL input and stays.
        assertThat(detail.body())
            .as("the write-only incus trust token entry survives")
            .contains("incus_trust_token");
    }

    /**
     * The trust NOTICE is enrolment consent copy, not status data: it renders exactly
     * where the target gets pasted (the CREATE form) and nowhere else. The split rides
     * the framework's own view seam ({@code FormSpec.entriesForView} filtering on
     * {@code Field.visibleIn}) -- one declared spec, per-view visibility. Pre-fix the
     * field carried no visibleIn declaration and rendered on the EDIT form too.
     */
    @Test
    void theTrustNoticeRendersOnCreateOnly() throws Exception {
        int hostId = enrollHost("overview-trust-notice");
        HttpResponse<String> detail = adminGet("/admin/hosts/" + hostId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body())
            .withFailMessage("the EDIT form still renders the 'trust_notice' pseudo-field"
                + " -- consent copy belongs on the enrolment form only")
            .doesNotContain("data-path=\"trust_notice");

        HttpResponse<String> create = adminGet("/admin/hosts/new");
        assertThat(create.statusCode()).as("the create form renders").isEqualTo(200);
        assertThat(create.body())
            .as("positive anchor: the CREATE form still states what enrolling grants,"
                + " so the edit-side absence is the view split and not a deleted notice")
            .contains("data-path=\"trust_notice");
    }

    /**
     * The notice speaks of the runtime being chosen: the Docker wording under Docker, and choosing Incus swaps in the
     * Incus wording on the page itself. It used to be computed once on the server, so an Incus host read Docker.
     */
    @Test
    void choosingIncusShowsTheIncusTrustNotice() {
        navigateToApp("/admin/hosts/new");
        waitForHydration();
        String docker = "[data-path='trust_notice_docker']";
        String incus = "[data-path='trust_notice_incus']";

        // 1. The form opens on Docker, the default runtime: its notice speaks of the Docker daemon.
        page.waitForCondition(() -> page.locator(docker).isVisible());
        assertThat(page.locator(docker).textContent()).as("step 1: the Docker wording").contains("Docker daemon");
        assertThat(page.locator(incus).isVisible()).as("step 1: no Incus wording yet").isFalse();

        // 2. Choosing Incus shows the Incus wording and hides the Docker one, without a round trip.
        chooseOptionOf("pl-select[name='runtime']", "incus");
        waitForReactiveIdle();
        page.waitForCondition(() -> page.locator(incus).isVisible());
        assertThat(page.locator(incus).textContent()).as("step 2: the Incus wording").contains("Incus daemon");
        assertThat(page.locator(docker).isVisible()).as("step 2: the Docker wording is gone").isFalse();
    }

    /**
     * The trust notice is worded in the VIEWER's language: a Dutch browser reads it in Dutch while the installation's
     * own default stays English. It used to resolve in the server default, so every viewer read English.
     */
    @Test
    void aDutchViewerReadsTheTrustNoticeInDutch() throws Exception {
        // 1. The installation's own default language is English.
        assertThat(RouteLocales.get().getDefaultLocale().language())
            .as("step 1: the server default is English, so a Dutch notice can only come from the viewer")
            .isEqualTo("en");
        String dutchNotice = noticeIn("nl");
        String englishNotice = noticeIn("en");
        assertThat(dutchNotice).as("step 1: the catalog words the notice differently per language")
            .isNotEqualTo(englishNotice);

        // 2. A Dutch browser's create form states what enrolling grants in Dutch, and never in English.
        HttpResponse<String> create = sendRequest(requestTo("/admin/hosts/new").GET()
            .header("Cookie", sessionCookieHeader(sessionToken))
            .header("Accept-Language", "nl"));
        assertThat(create.statusCode()).as("step 2: the create form renders").isEqualTo(200);
        assertThat(create.body())
            .as("step 2: the Dutch viewer reads the Dutch notice")
            .contains(dutchNotice.substring(0, 40))
            .doesNotContain(englishNotice.substring(0, 40));
    }

    private static String noticeIn(String language) {
        return HohenheimMicrocopy.SERVER.of("trust_notice_body")
            .resolve(LocaleChain.ofTags(language), Zenit.getMessageResolver());
    }

    /**
     * The stored preflight report -- per-check status, requiredness, detail text and the
     * check's OWN timestamp -- reaches a rendered page. Pre-fix this data was persisted by
     * {@code HostPreflight.store} and rendered NOWHERE: the overview URL answered 404.
     */
    @Test
    void storedPreflightEvidenceReachesTheOverviewPage() throws Exception {
        int hostId = enrollHost("overview-evidence");
        // 1. Store a realistic report the way both batteries do.
        Instant checkedAt = Instant.parse("2026-08-10T09:15:30Z");
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put(HostPreflight.MEM_TOTAL_FACT, 16L * 1024 * 1024 * 1024);
        facts.put("docker_version", "27.1.1");
        HostPreflight.store("overview-evidence", new HostPreflight.Report(List.of(
            new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true,
                "Docker 27.1.1 reachable"),
            new HostPreflight.Check("cgroup_pids_controller", HostPreflight.STATUS_FAIL, true,
                "pids controller not delegated; a PidsLimit on this host enforces NOTHING"),
            new HostPreflight.Check("userns_remap", HostPreflight.STATUS_WARN, false,
                "no user-namespace remapping: uid_map reads '0 0 4294967295'")),
            facts, false, checkedAt, null));

        // 2. THE DEFECT: pre-fix this page did not exist (404), so the evidence above
        //    was stored and readable by no operator.
        HttpResponse<String> overview = adminGet("/admin/hosts/" + hostId + "/page/overview");
        assertThat(overview.statusCode())
            .withFailMessage("step 2: the server overview page does not exist -- the"
                + " stored preflight report is rendered nowhere (HTTP %s)",
                overview.statusCode())
            .isEqualTo(200);
        String body = overview.body();

        // 3. Every stored dimension of one check reaches the page: name, status,
        //    requiredness, detail, own timestamp.
        assertThat(body).as("step 3: the check name renders")
            .contains("cgroup_pids_controller");
        assertThat(body).as("step 3: the stored detail text renders verbatim")
            .contains("a PidsLimit on this host enforces NOTHING");
        assertThat(body).as("step 3: the check's own timestamp renders")
            .contains(checkedAt.toString());
        assertThat(body).as("step 3: the advisory check renders too")
            .contains("userns_remap");

        // 4. Stored facts render with their provenance.
        assertThat(body).as("step 4: a measured fact renders").contains("docker_version");
        assertThat(body).as("step 4: with its value").contains("27.1.1");

        // 5. And the host's own history: what a PERSON did to this host. The band reads this host's history (core's
        //    per-record read), so an action about ANOTHER host never lands here (the decoy makes this a filter
        //    assertion rather than a "band exists" one), and work no person did stays in the log and off the card
        //    (hourly "System changed local Server" heartbeat rows once filled it). The fixture verb is a listed one:
        //    a reconcile's correction is internal and no feed lists it whoever made it.
        var servers = Models.get(HostModel.class);
        History.event(servers, hostId, mediaFact("system bookkeeping fixture"));
        Object bookkeeping = latestActionId(hostId);
        Principal operator = TenantConduits.operator().principal();
        Accountability person = Accountability.of(operator.reference(), operator.attributionLabel(),
            new CallerChannel(AccountabilityOrigin.OFFLINE, null, null));
        Accountability.runAs(person, () -> {
            History.event(servers, hostId, mediaFact("overview band fixture"));
            History.event(servers, hostId + 100000, mediaFact("decoy fixture"));
        });
        Object mine = latestActionId(hostId);
        Object theirs = latestActionId(hostId + 100000);
        assertThat(mine).as("step 5: this host has an action").isNotNull();
        assertThat(bookkeeping).as("step 5: and a bookkeeping action before it").isNotNull().isNotEqualTo(mine);

        String withBand = adminGet("/admin/hosts/" + hostId + "/page/overview").body();
        assertThat(withBand).as("step 5: the overview carries a recent-activity band")
            .contains("Recent activity");
        assertThat(withBand).as("step 5: it links this host's own entry")
            .contains("/admin/activity/" + mine);
        assertThat(withBand).as("step 5: and never another host's")
            .doesNotContain("/admin/activity/" + theirs);
        assertThat(withBand).as("step 5: nor the system's bookkeeping on this one")
            .doesNotContain("/admin/activity/" + bookkeeping + "\"");
    }

    /** The newest action id written about one server id, or null. */
    private static @Nullable String latestActionId(int recordId) {
        List<RecordedChanges.Recorded> history = RecordedChanges.of(Models.get(HostModel.class), recordId);
        return history.isEmpty() ? null : history.get(history.size() - 1).actionId();
    }

    private static Change mediaFact(String name) {
        return Change.fact(HohenheimActivityAction.MEDIA_UPLOADED, Map.of(HohenheimActivityAction.NAME_KEY, name));
    }

    /**
     * Capacity is explicit about UNMEASUREMENT: a host whose memory reading is missing or
     * stale shows a named "unmeasured" state, never a zero bar that reads as "empty host".
     */
    @Test
    void capacityShowsAnExplicitUnmeasuredStateNeverAZeroBar() throws Exception {
        int hostId = enrollHost("overview-capacity");
        // 1. Make the stored reading STALE by re-storing it with an old measurement
        //    stamp (the merge keeps per-fact provenance).
        HostPreflight.store("overview-capacity", new HostPreflight.Report(List.of(),
            Map.of(HostPreflight.MEM_TOTAL_FACT, 16L * 1024 * 1024 * 1024),
            true, Now.instant().minus(Duration.ofDays(365)), null));
        HttpResponse<String> stale = adminGet("/admin/hosts/" + hostId + "/page/overview");
        assertThat(stale.statusCode()).isEqualTo(200);
        // The unmeasured posture is the usage widget's own built-in state now (the page
        // used to spell it in a bespoke template branch); the SEMANTIC assertion is
        // unchanged -- a named state plus its reason, never a bar.
        assertThat(stale.body())
            .as("step 1: a stale reading is an explicit unmeasured state")
            .contains("widget-usage-unmeasured");
        assertThat(stale.body())
            .as("step 1: and no usage bar renders over a number nobody re-read")
            .doesNotContain("<pl-usage-bar");
        assertThat(stale.body())
            .as("step 1: the reason says when the memory was last measured, never a dangling \"Last measured\"")
            .contains("Memory last measured ").contains(" ago, too long ago to place new apps here.")
            .as("step 1: and no empty fact list follows it").doesNotContain("Nothing to show");

        // 2. A fresh measurement turns into a real usage bar with the booked numbers. The memory widget comes first;
        //    the disk beside it has no reading on this host and keeps saying so.
        HostPreflight.store("overview-capacity", new HostPreflight.Report(List.of(),
            Map.of(HostPreflight.MEM_TOTAL_FACT, 16L * 1024 * 1024 * 1024),
            true, Now.instant(), null));
        HttpResponse<String> fresh = adminGet("/admin/hosts/" + hostId + "/page/overview");
        String[] widgets = fresh.body().split("class=\"widget widget-usage\"", -1);
        assertThat(widgets.length - 1).as("step 2: a memory and a disk widget").isEqualTo(2);
        assertThat(widgets[1])
            .as("step 2: a fresh measurement renders a real usage bar")
            .doesNotContain("widget-usage-unmeasured")
            .contains("<pl-usage-bar");
        assertThat(widgets[2]).as("step 2: the disk without a reading still says so")
            .contains("widget-usage-unmeasured");
    }

    /**
     * The workloads table lists what {@code HostModel.refuseRemovalWhileOwned} counts,
     * so drain/cordon/delete refusals are legible BEFORE they fire.
     */
    @Test
    void theOverviewListsTheWorkloadsThatHoldTheHost() throws Exception {
        int hostId = enrollHost("overview-workloads");
        InstanceModel instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, "overview-holder");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "command", "sleep 60"));
        row.set(InstanceModel.HOST_ID, hostId);
        instances.save(row);
        Integer instanceId = instances.find()
            .where(InstanceModel.NAME.eq("overview-holder")).first().get(InstanceModel.ID);

        HttpResponse<String> overview = adminGet("/admin/hosts/" + hostId + "/page/overview");
        assertThat(overview.body())
            .as("the workload renders by name").contains("overview-holder");
        assertThat(overview.body())
            .as("and links to its record").contains("/admin/instances/" + instanceId);

        // Clean up so later classes' local-host assertions see no stray instance.
        Row cleanup = StoredRows.byId(instances, instanceId);
        cleanup.set(InstanceModel.DELETED_AT, Now.instant());
        instances.save(cleanup);
    }

    /**
     * A quarantined host shows a LOUD banner with the stored reason, the repin ceremony
     * beside it, and deliberately NO "clear quarantine" control: re-pinning after
     * out-of-band verification IS the only clearing ceremony, and the banner says so.
     */
    @Test
    void theQuarantineBannerIsLoudAndOffersOnlyTheRepinCeremony() throws Exception {
        int hostId = enrollHost("overview-quarantine");
        Row host = Models.get(HostModel.class).findById(hostId);
        host.set(HostModel.QUARANTINED_AT, Now.instant());
        host.set(HostModel.QUARANTINE_REASON, "host key contradicted the pinned identity");
        Models.get(HostModel.class).save(host);

        HttpResponse<String> overview = adminGet("/admin/hosts/" + hostId + "/page/overview");
        String body = overview.body();
        // The banner is the framework's alert widget now, so it is identified by the
        // copy it carries rather than by a hand-written data attribute.
        assertThat(body).as("the banner renders").contains(QUARANTINE_TITLE);
        assertThat(body).as("with the stored reason")
            .contains("host key contradicted the pinned identity");
        assertThat(body)
            .as("no clear-quarantine action exists anywhere -- repin IS the ceremony")
            .doesNotContainIgnoringCase("clear_quarantine");

        Row cleared = Models.get(HostModel.class).findById(hostId);
        cleared.set(HostModel.QUARANTINED_AT, (Instant) null);
        cleared.set(HostModel.QUARANTINE_REASON, (String) null);
        Models.get(HostModel.class).save(cleared);
        assertThat(adminGet("/admin/hosts/" + hostId + "/page/overview").body())
            .as("positive anchor: an unquarantined host renders no banner")
            .doesNotContain(QUARANTINE_TITLE);
    }

    /**
     * The servers LIST renders host state as a structured cell (status dot + state word),
     * not the old fully-resolved English sentence.
     */
    @Test
    void theHostsListRendersAStructuredStatusCell() throws Exception {
        HttpResponse<String> list = adminGet("/admin/hosts");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body())
            .as("the host_status cell renders the structured partial")
            .contains("data-host-state");
        assertThat(list.body())
            .as("with a status dot")
            .contains("<pl-status-dot");
    }

    /**
     * A server's drives on its page (board FO146 screen 1): their health said once beside the heading, a mark and its
     * reason only on the drive that is not fine, whose own line stands open, and the healthy drive unmarked and shut.
     */
    @Test
    void theDrivesSayTheirHealthOnceAndMarkOnlyTheOneThatIsNotFine() throws Exception {
        int hostId = enrollHost("overview-drives");
        try {
            // 1. As a sweep stored them: a healthy 8 TB drive in slot 1, and one whose waiting sectors rose from 3 to
            //    41 in slot 5, holding a filesystem.
            Row server = Models.get(HostModel.class).findById(hostId);
            Instant since = Instant.parse("2026-11-27T10:00:00Z");
            DriveSmart clean = new DriveSmart(Map.of(DriveCounter.PENDING, 0L), Map.of(DriveCounter.PENDING, 0L),
                since, new DriveSmart.SelfTest(true, 100), null, null);
            DriveSmart rose = new DriveSmart(Map.of(DriveCounter.PENDING, 41L), Map.of(DriveCounter.PENDING, 3L),
                since, null, null, null);
            HostStorage.record(server, List.of(
                StorageDevice.ofSmart(StorageHealthSources.SMART.id(), "VGH3K2PD", clean).at("sda"),
                StorageDevice.ofSmart(StorageHealthSources.SMART.id(), "ZCT1A2B7", rose).at("sdb")), Now.instant());
            Models.get(HostModel.class).save(server);
            drive(hostId, "VGH3K2PD", "1", 8001563222016L, "WDC WD80EFZZ-68BTXN0", "[]");
            drive(hostId, "ZCT1A2B7", "5", 8001563222016L, "ST8000VN004-3CP101",
                "[{\"kind\": \"filesystem\", \"name\": \"films1\", \"type\": \"ext4\", \"mount\": \"/srv/films1\"}]");

            // 2. The overview draws them under the server's storage, health said once.
            navigateToApp("/admin/hosts/" + hostId + "/page/overview");
            Locator card = page.locator(".hh-drives");
            card.waitFor();
            assertThat(card.locator("pl-card-description").textContent().trim()).as("step 2: health said once")
                .isEqualTo("All healthy but one");
            Locator lines = card.locator("pl-table-body pl-table-row:not([data-detail])");
            assertThat(lines.count()).as("step 2: one line per drive").isEqualTo(2);
            List<String> healthy = cells(lines.nth(0));
            List<String> marked = cells(lines.nth(1));
            assertThat(healthy.get(1)).as("step 2: its size in the size wording").endsWith(" TB");
            assertThat(List.of(healthy.get(0), healthy.get(2), healthy.get(3), healthy.get(4), healthy.get(5),
                healthy.get(6)))
                .as("step 2: the healthy drive: bay, model, serial, what it holds, no mark")
                .containsExactly("1", "WDC WD80EFZZ-68BTXN0", "VGH3K2PD", "Empty", "", "");
            assertThat(List.of(marked.get(0), marked.get(2), marked.get(3), marked.get(4), marked.get(5),
                marked.get(6)))
                .as("step 2: the drive that is not fine, with its mark")
                .containsExactly("5", "ST8000VN004-3CP101", "ZCT1A2B7", "A filesystem called films1",
                    "Replace soon", "");

            // 3. One mark, and only the marked drive's own line stands open, with its reason.
            assertThat(card.locator("pl-badge").allTextContents().stream().map(String::trim).toList())
                .as("step 3: one mark").containsExactly("Replace soon");
            Locator open = card.locator("pl-table-detail-cell:visible");
            assertThat(open.count()).as("step 3: one line open").isEqualTo(1);
            assertThat(open.textContent().replaceAll("\\s+", " ")).as("step 3: its reason")
                .contains("Replace soon. Sectors waiting to be reallocated rose from 3 to 41 since ");
            Path out = Paths.get("build", "drives-screenshots");
            Files.createDirectories(out);
            card.screenshot(new Locator.ScreenshotOptions().setPath(out.resolve("server-drives.png")));
        } finally {
            Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(hostId)).delete();
        }
    }

    /** @return the texts of a table row's cells, each with its white space folded */
    private static List<String> cells(Locator row) {
        return row.locator("pl-table-cell").allTextContents().stream()
            .map(text -> text.replaceAll("\\s+", " ").trim()).toList();
    }

    private static void drive(int hostId, String serial, String slot, long size, String model, String holds) {
        Row drive = Models.get(HostDriveModel.class).createEmptyRow();
        drive.set(HostDriveModel.SERVER_ID, hostId);
        drive.set(HostDriveModel.IDENTITY, serial);
        drive.set(HostDriveModel.SERIAL, serial);
        drive.set(HostDriveModel.BAY_SLOT, slot);
        drive.set(HostDriveModel.SIZE_BYTES, size);
        drive.set(HostDriveModel.DRIVE_MODEL, model);
        drive.set(HostDriveModel.HOLDS, holds);
        Models.get(HostDriveModel.class).save(drive);
    }

    /** Enroll a never-probed remote host through the create form; each test owns its own. */
    private int enrollHost(String name) throws Exception {
        var create = adminPostForm("/admin/hosts/new",
            "name=" + name + "&ssh_target=nobody%40" + name + ".hohenheim-test.invalid");
        assertThat(create.statusCode()).as("host %s enrolls", name).isIn(200, 302, 303);
        Row host = Models.get(HostModel.class).findByName(name);
        assertThat(host).as("host %s exists after enrolment", name).isNotNull();
        return host.get(HostModel.ID);
    }
}
