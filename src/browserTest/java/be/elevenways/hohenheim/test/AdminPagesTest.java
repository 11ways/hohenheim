package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceQuotaModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.cms.HohenheimSettingsSections;
import be.elevenways.hohenheim.server.cms.InstanceQuotaParts;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.Timezones;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.server.cms.HostAttention;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.server.cms.ProxyAttention;
import be.elevenways.hohenheim.server.cms.AdminActivityResource;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.history.HistorySettings;
import be.elevenways.zenit.cms.common.ZenitCmsActivityAction;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.history.ChangeOp;
import be.elevenways.zenit.common.orm.history.HistorySubjects;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.test.support.HistoryFixtureRows;
import be.elevenways.zenit.test.support.HistoryTestSupport;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.cms.server.page.SettingsBackend;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.test.support.TestAccessContexts;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Settings persistence, audit log, and certificate pages through the
 * zenit-cms admin.
 */
class AdminPagesTest extends HohenheimTestBase {

    /**
     * A moment ahead in words, as a moment reads when nothing names its style (protoblast 9da86c7e): "Fri 27 Nov
     * 12:55 pm", the year exactly when the moment falls outside the viewer's current year ("Fri, 8 Jan 2027 12:55
     * pm"), its zone when not the viewer's, then how far ahead; the gaps are any horizontal space, since a locale may
     * set its day period apart with a narrow no-break space.
     *
     * @param viewer the zone the page reads in: the viewer's stamped one, the office zone without it
     */
    private static String wordedMomentAhead(Instant moment, ZoneId viewer) {
        int year = moment.atZone(viewer).getYear();
        String yearPart = year == Now.instant().atZone(viewer).getYear() ? "" : "\\h" + year;
        return "\\p{L}+,?\\h\\d{1,2}\\h\\p{L}+" + yearPart
            + "\\h\\d{1,2}:\\d{2}(\\h?\\p{L}+)?(\\h\\([^)]+\\))?\\h\\(in .+\\)";
    }

    /** @return the zone the open page reads moments in: the viewer's stamped zone cookie, else the office zone */
    private ZoneId viewerZone() {
        String stamped = page.context().cookies().stream()
            .filter(cookie -> Timezones.COOKIE_NAME.equals(cookie.name))
            .map(cookie -> URLDecoder.decode(cookie.value, StandardCharsets.UTF_8))
            .findFirst().orElse(null);
        return OfficeZone.viewer(stamped);
    }

    @BeforeAll
    static void seed() throws Exception {
        // Collector cardinality and the dashboard must read this class's fleet, not earlier fixtures.
        freshSeededDatabase();
    }

    // -----------------------------------------------------------------------
    // Settings
    // -----------------------------------------------------------------------

    /** One settings page load: render, host-only rows, save, reset and rejected raw POSTs. */
    @Test
    void settingsPageRendersSavesResetsAndRefusesInvalidValues() throws Exception {
        // Sections are LAZY since zenit-cms 380f48f: a bare load renders only the first
        // group's rows, so every group this journey touches is named in ?section=
        // (the JS-free expansion lane; the save's PRG redirect re-expands the same set).
        // This assertion set went red unnoticed when that landed -- nobody re-ran it.
        navigateToApp("/admin/settings?section=setting-general,setting-blocking,"
            + "setting-https,setting-installation-storage,setting-signin-auth_proteus,"
            + "setting-framework-network,setting-framework-compression");
        waitForHydration();

        String content = page.content();
        // Every hohenheim group renders, under the operator section that holds it: a section of one group is headed
        // by the section's own name, a section of several groups lists each group under it.
        assertThat(content).contains("General");
        assertThat(content).contains("Sign-in");
        assertThat(content).contains("Logging");
        assertThat(content).contains("Blocking and firewall");
        assertThat(content).contains("HTTPS and certificates");
        assertThat(content).contains("Storage");
        assertThat(content).contains("Proteus SSO");
        // Secret settings never render their value: a STORED secret renders plumage's
        // masked "secret" register, never the password control (which would opt the whole
        // settings form into the browser's password manager).
        assertThat(page.locator(
            "[data-path='signin.auth_proteus.access_key'] pl-input[type='secret']").count())
            .as("a stored secret renders the masked register").isEqualTo(1);
        assertThat(page.locator(
            "[data-path='signin.auth_proteus.access_key'] input[type='password']").count())
            .as("and never the credential control").isEqualTo(0);
        // A numeric setting edits through plumage's typed number control; its unit rides
        // the control's suffix slot rather than an input-group addon.
        assertThat(page.locator(
            "[data-path='https.dns_propagation_seconds'] pl-number-input [slot='suffix']").innerText().trim())
            .isEqualTo("s");
        // The data directory is host power: its row shows the value and says the host changes it, never an input.
        String dataPath = "[data-cms-setting]:has([data-path='installation.storage.data_path'])";
        assertThat(page.locator(dataPath + "[data-host-only][data-read-only]").count())
            .as("the data directory is host-only").isEqualTo(1);
        assertThat(page.locator(dataPath + " zf-path-input").count()).as("with no path input").isZero();
        assertThat(page.locator(dataPath + " [data-cms-setting-host-only]").count())
            .as("and a note naming who changes it").isEqualTo(1);
        for (String path : new String[] {
            "framework.network.request_body_size_limit",
            "framework.network.request_individual_file_size_limit",
            "framework.network.request_total_file_size_limit",
            "framework.network.request_body_inflight_limit",
            "framework.compression.min_size_bytes"
        }) {
            assertThat(page.locator("[data-path='" + path + "'] pl-number-input [slot='suffix']").innerText().trim())
                .isEqualTo("B");
        }
        // A restart-required setting says so only once a saved value waits for the restart (board FO122 frame 4).
        assertThat(page.locator(
            ".cms-setting:has([data-path='signin.auth_proteus.enabled']) .cms-setting-note-restart").count())
            .isZero();
        assertThat(page.locator(
            ".cms-setting:has([data-path='signin.auth_proteus.authenticator']) .cms-setting-note-restart").count())
            .isZero();

        // AIDEV-NOTE: a non-secret string-list setting edits as CHIPS (pl-select's tags mode)
        // since zenit 8487f7f5 (SettingsForms.chips), never the zf-array rows editor: there is
        // no add button and no move controls, so the rows editor's directives are proven by
        // zenit-cms's ArrayAndKeyValueEditorBrowserTest, not here.
        String neverBan = "pl-field[data-path='blocking.never_ban']";
        assertThat(page.locator(neverBan + " pl-select").count())
            .as("the never-ban list is a chip input").isEqualTo(1);
        assertThat(page.locator(neverBan + " zf-array").count())
            .as("and never the rows editor").isZero();
        // 1. Judge the label/help the operator actually reads, in BOTH languages: English alone can pass on a
        //    humanized/code fallback. SettingsGroupCoverageTest pins the source tokens before render translation.
        //    The caption's private microcopy-wrapper shape is not the association or localization contract.
        ShippedCatalogs catalogs = new ShippedCatalogs();
        try {
            for (String language : new String[] {"en", "nl"}) {
                page.setExtraHTTPHeaders(Map.of("Accept-Language", language));
                navigateToApp("/admin/settings?section=setting-blocking");
                waitForHydration();
                var field = page.locator(neverBan);
                String fieldMarkup = (String) field.evaluate("el => el.outerHTML");
                assertThat(field.locator("pl-label").count())
                    .as("step 1: the never-ban field has its associated label in %s: %s", language, fieldMarkup)
                    .isEqualTo(1);
                assertThat(field.locator("pl-label").innerText().trim())
                    .as("step 1: the never-ban label resolves from the %s catalog", language)
                    .isEqualTo(Microcopy.of("settings.hohenheim.security.never_ban.label")
                        .resolve(LocaleChain.ofTags(language), catalogs));
                assertThat(field.locator("pl-field-description").innerText().trim())
                    .as("step 1: the never-ban help resolves from the %s catalog", language)
                    .isEqualTo(Microcopy.of("settings.hohenheim.security.never_ban.help")
                        .resolve(LocaleChain.ofTags(language), catalogs));
                assertThat(page.locator("#setting-blocking .cms-settings-section-description").innerText().trim())
                    .as("step 1: the declared security-group description renders in %s", language)
                    .isEqualTo(HohenheimSettings.Security.GROUP.displayDescription()
                        .resolve(LocaleChain.ofTags(language), catalogs));
                assertThat(field.locator("[data-unresolved]").count())
                    .as("step 1: no unresolved never-ban copy in %s", language).isZero();
            }
        } finally {
            page.setExtraHTTPHeaders(Map.of());
        }
        navigateToApp("/admin/settings?section=setting-general,setting-blocking,"
            + "setting-https,setting-installation-storage,setting-signin-auth_proteus,"
            + "setting-framework-network,setting-framework-compression");
        waitForHydration();
        var prologue = page.locator("[data-path='general.connection_prologue_timeout_seconds'] input");
        prologue.fill("9");
        var threshold = page.locator("[data-path='blocking.domain_miss_threshold'] input");
        threshold.fill("7");
        // A free-entry chip input offers nothing to pick, so each Enter takes its chip and closes the popup: the
        // operator opens it again per entry, from the keyboard, since a press on the field's middle can land on a
        // chip's remove button once it holds chips.
        String field = neverBan + " .pl-select-field";
        String chipInput = "he-bottom .pl-select-popup[data-open] .pl-select-search input";
        for (String entry : new String[] {"203.0.113.7", "198.51.100.0/24", "remove.example"}) {
            page.locator(field).press("ArrowDown");
            page.locator(chipInput).pressSequentially(entry);
            page.locator(chipInput).press("Enter");
            waitForReactiveIdle();
        }
        String chips = neverBan + " pl-select-chip .chip";
        assertThat(page.locator(chips).count()).as("each Enter took one chip").isEqualTo(3);
        page.click(neverBan + " pl-select-chip .chip[data-value='remove.example'] button");
        waitForReactiveIdle();
        assertThat(page.locator(chips).count()).as("the removed chip is gone").isEqualTo(2);

        page.click("[data-cms-settings-save]");
        // The save's own outcome, never any toast: a toast an earlier write of the shared session left pending could
        // already show and pass a bare toast count before this save landed.
        page.waitForCondition(() -> Integer.valueOf(7).equals(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.DOMAIN_MISS_THRESHOLD)) && page.locator("pl-toast").count() > 0);

        // The DIFF-based write-back landed in the framework's settings/local.dry (the lane's
        // settings root, never the checkout's) under the hohenheim group.
        Path settingsDry = ServerZenitRuntime.localSettingsFile();
        assertThat(Files.isRegularFile(settingsDry)).isTrue();
        Map<?, ?> parsed = (Map<?, ?>) ((Map<?, ?>) Zenit.DRY.parse(Files.readString(settingsDry))).get("hohenheim");
        Map<?, ?> proxy = (Map<?, ?>) parsed.get("proxy");
        assertThat(((Number) proxy.get("connection_prologue_timeout_seconds")).intValue()).isEqualTo(9);
        Map<?, ?> security = (Map<?, ?>) parsed.get("security");
        assertThat(((Number) security.get("domain_miss_threshold")).intValue()).isEqualTo(7);
        assertThat(security.get("never_ban"))
            .isEqualTo(List.of("203.0.113.7", "198.51.100.0/24"));

        // The live context applied the change without a restart.
        assertThat(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.DOMAIN_MISS_THRESHOLD)).isEqualTo(7);
        assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN))
            .isEqualTo(List.of("203.0.113.7", "198.51.100.0/24"));

        // Settings edits are accountable: the touched keys land in the settings' history.
        List<RecordedChanges.Recorded> settingsHistory = RecordedChanges.about(
            Models.get(SiteModel.class).getResolvedDatasource(), HistorySubjects.SETTINGS);
        assertThat(settingsHistory).isNotEmpty();
        Map<String, Object> saved = settingsHistory.get(settingsHistory.size() - 1)
            .fact(ZenitCmsActivityAction.SETTINGS_CHANGED);
        assertThat(saved).as("the settings save carries its paths").isNotNull();
        assertThat(String.valueOf(saved.get("paths"))).contains("security.domain_miss_threshold");

        // Reset ARMS a clear that applies on save; it no longer empties the editor
        // client-side (the settings page's inline script, which clicked every remove
        // button, is gone). The write-back below is what proves the clear applied.
        String resetControl =
            ".cms-setting:has([data-path='blocking.never_ban']) [data-cms-setting-reset]";
        page.click(resetControl + " pl-checkbox button");
        waitForReactiveIdle();
        assertThat(page.locator(resetControl + " pl-checkbox button").getAttribute("aria-checked"))
            .as("the reset control is armed").isEqualTo("true");
        assertThat(page.locator(chips).count())
            .as("an armed reset leaves the editor untouched until save").isEqualTo(2);
        page.click("[data-cms-settings-save]");
        page.waitForCondition(() -> Zenit.SETTINGS_VALUES
            .getValue(HohenheimSettings.Security.NEVER_BAN).isEmpty());
        parsed = (Map<?, ?>) ((Map<?, ?>) Zenit.DRY.parse(Files.readString(settingsDry))).get("hohenheim");
        security = (Map<?, ?>) parsed.get("security");
        assertThat(security.containsKey("never_ban")).isFalse();

        // A number input sanitizes garbage client-side, so exercise the server
        // rejection with a raw POST: an uncoercible threshold must rerender with a
        // violation instead of persisting anything.
        Integer before = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.DOMAIN_MISS_THRESHOLD);
        var response = adminPostForm("/admin/settings",
            "blocking.domain_miss_threshold=not-a-number&blocking.domain_miss_threshold__base=" + before);

        // Validation failure rerenders the page at 422 (no PRG redirect).
        assertThat(response.statusCode()).isEqualTo(422);

        String raw = Files.exists(settingsDry) ? Files.readString(settingsDry) : "";
        assertThat(raw).doesNotContain("not-a-number");
        assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.DOMAIN_MISS_THRESHOLD))
            .isEqualTo(before);

        // A crafted POST of a host-only key changes nothing: the page never collects a key it renders read-only.
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT);
        adminPostForm("/admin/settings", "general.http_port=65001&general.http_port__base=" + port);
        assertThat(Files.exists(settingsDry) ? Files.readString(settingsDry) : "").doesNotContain("65001");
        assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT)).isEqualTo(port);

        // Reclaiming untracked images may delete another application's images on a shared Docker host, which only the
        // host knows about: a crafted POST and a patch straight to the backend, even the top administrator's, change
        // nothing.
        Boolean untracked = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Stacks.RECLAIM_UNTRACKED);
        adminPostForm("/admin/settings", "apps.stacks.reclaim_untracked=" + !untracked
            + "&apps.stacks.reclaim_untracked__base=" + untracked);
        SettingsBackend.ApplyResult patched = ExecutionIdentity.supply(
            ExecutionIdentity.actingFor(TestAccessContexts.allAllowed()),
            () -> HohenheimSettingsSections.APPS.mount().backend().apply(new SettingsBackend.Patch("",
                List.of(SettingsBackend.Change.set("stacks.reclaim_untracked", !untracked)))));
        assertThat(patched.refusals()).extracting(SettingsBackend.Refusal::kind)
            .as("the backend refuses the patch as host-only").containsExactly(SettingsBackend.RefusalKind.HOST_ONLY);
        assertThat(Files.exists(settingsDry) ? Files.readString(settingsDry) : "").doesNotContain("reclaim_untracked");
        assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Stacks.RECLAIM_UNTRACKED)).isEqualTo(untracked);
    }

    /** Whether the path browser's filter input is the document's active element. */
    private boolean filterHasFocus() {
        return Boolean.TRUE.equals(page.evaluate(
            "() => !!document.activeElement && !!document.activeElement.closest('[data-zf-path-browser]')"
                + " && document.activeElement.tagName === 'INPUT'"));
    }

    /** The directory the open path browser is standing in, or null before it has loaded. */
    private static String currentDirectory(Locator dialog) {
        String text = dialog.locator(".zf-path-current").textContent();
        return text == null ? null : text.trim();
    }

    // -----------------------------------------------------------------------
    // Activity log
    // -----------------------------------------------------------------------

    /** Creating a record shows up in the activity list, the dashboard feed and the activity detail. */
    @Test
    void activityLogDashboardFeedAndActivityDetailReflectACreation() throws Exception {
        var createResponse = adminPostForm("/admin/sites/new",
            "name=Audit+Test+Site&upstream_kind=hohenheim%3Astatic&" + siteCreateEnvelope());
        assertThat(createResponse.statusCode()).isIn(200, 302, 303);

        Row site = Models.get(SiteModel.class).find()
            .where(SiteModel.NAME.eq("Audit Test Site")).first();
        assertThat(site).isNotNull();

        // AIDEV-NOTE: read over HTTP, not through a hydrated page load. The activity LIST is
        // server-rendered and nothing here asserts a client re-render, so the browser round
        // trip bought only latency (~1.6s). What the list proves for hohenheim is that the
        // zenit-cms activity log (ActivityAdmin) is MOUNTED here; the row's content is asserted straight
        // off the model, which is stronger than a substring of the whole body.
        // AIDEV-NOTE: the list is asserted to carry the logged ACTION's own detail link. It used to assert the raw
        // "hohenheim:site" token, which the model column stopped rendering when it was humanized ("Site"); that
        // substring only kept passing when some unrelated row elsewhere in the shared browser-test database happened
        // to carry it. The list is read unfiltered, newest first, where the action just written leads: a plain form
        // create names no action subject (only an operation stamps one), so the subject_id filter cannot reach it.
        Integer siteId = site.get(SiteModel.ID);
        List<RecordedChanges.Recorded> created = RecordedChanges.of(Models.get(SiteModel.class), siteId,
            ChangeOp.CREATE);
        assertThat(created).as("the site creation was recorded").hasSize(1);
        String createAction = created.get(0).actionId();
        assertThat(adminGet("/admin/activity").body())
            .as("the activity resource is mounted in the hohenheim panel and lists the creation")
            .contains("/admin/activity/" + createAction);

        navigateToApp("/admin/dashboard");
        waitForHydration();
        assertThat(page.locator(".hh-dashboard-band").count()).isGreaterThanOrEqualTo(3);
        assertThat(page.locator(".widget-stat-link a.stat-link[href='/admin/apps']").count()).isEqualTo(1);
        assertThat(page.locator("a.widget-record-entry[href^='/admin/activity/']").count())
            .isGreaterThanOrEqualTo(1);
        assertThat(page.locator(".widget-records dl.widget-record").count()).isZero();

        var firstEntry = page.locator("a.widget-record-entry[href^='/admin/activity/']").first();
        // Verb icon leads the row in plumage's tinted circle, a relative timestamp trails it.
        assertThat(firstEntry.locator("pl-icon-mark pl-icon").count()).isEqualTo(1);
        assertThat(firstEntry.locator("pl-relative-time.widget-record-time").count()).isEqualTo(1);
        assertThat(firstEntry.locator("pl-relative-time.widget-record-time").innerText().trim())
            .isNotEmpty();

        // The title is the row's sentence: who did what to the captured record title ("<actor> created <name>"),
        // the verb in its own past tense, never the raw token; the model token is humanized in the subtitle.
        String titles = page.locator(".widget-record-title").allInnerTexts().toString();
        assertThat(titles).contains("created Audit Test Site");
        assertThat(titles).doesNotContain("hohenheim:site");
        String subtitles = page.locator(".widget-record-subtitle").allInnerTexts().toString();
        assertThat(subtitles).doesNotContain("hohenheim:site");

        // The ANCHOR carries the row padding, so the whole item is clickable.
        var padding = firstEntry.evaluate("el => getComputedStyle(el).paddingLeft");
        assertThat(String.valueOf(padding)).isNotEqualTo("0px");

        navigateToApp("/admin/activity/" + createAction);
        waitForHydration();

        var heading = page.locator(".cms-activity-detail-heading");
        assertThat(heading.locator(":scope > h1").count()).isEqualTo(1);
        assertThat(heading.locator(":scope > h1 + pl-badge[data-activity-verb]").count()).isEqualTo(1);
        assertThat(heading.locator("pl-badge[data-activity-verb] > pl-icon.leading").count())
            .isEqualTo(1);
        assertThat(heading.locator(":scope > pl-icon").count()).isZero();
    }

    // -----------------------------------------------------------------------
    // Certificates
    // -----------------------------------------------------------------------

    /** The request and upload forms render their fields and refuse impossible input. */
    @Test
    void certificateRequestAndUploadFormsRenderAndValidate() throws Exception {
        // The certificate list offers the request as its own header action: the placed operation, no hand-built page.
        assertThat(adminGet("/admin/certificates").body())
            .contains("data-action-id=\"" + CertificateOperations.REQUEST.id() + "\"");

        // A wildcard with HTTP validation is refused before the CA is contacted, the input redrawn.
        String wildcardRefusal = ApiSupport.shippedText(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR
            .of("wildcard_requires_dns"));
        var response = adminPostForm(ApiSupport.requestCertificateTarget(),
            "name=wildcard&hostnames=*.example.test&challenge=http&dns_publisher=manual&"
                + ApiSupport.invokeTransport());
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains(wildcardRefusal);

        // Every repeated domain value is kept, so the wildcard is still seen.
        response = adminPostForm(ApiSupport.requestCertificateTarget(),
            "name=wildcard&hostnames=&hostnames=example.test&hostnames=*.example.test"
                + "&challenge=http&dns_publisher=manual&" + ApiSupport.invokeTransport());
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains(wildcardRefusal);

        adminPostForm("/admin/certificates/new",
            "nice_name=my-bad-cert&certificate_pem=NOT-A-PEM-BODY&private_key_pem=NOT-A-KEY");
        Row cert = Models.get(CertificateModel.class).find()
            .where(CertificateModel.NICE_NAME.eq("my-bad-cert")).first();
        assertThat(cert)
            .as("an invalid PEM must not be stored")
            .isNull();

        // PEM blobs are multi-line: both fields must render as textareas, the
        // private key as a masked secret one.
        navigateToApp("/admin/certificates/new");
        waitForHydration();

        assertThat(page.locator("pl-textarea[name='certificate_pem']").count()).isEqualTo(1);
        assertThat(page.locator("pl-textarea[name='private_key_pem']").count()).isEqualTo(1);

        String content = page.content();
        assertThat(content).contains("Certificate (PEM)");
        assertThat(content).contains("Private key (PEM)");
        assertThat(content).contains("intermediate chain");
        // What a person sees: the raw HTML also carries the page's copy seed (the form spec's renewal group label
        // ships in it for the browser), which is no sign that the group is drawn.
        assertThat(page.locator("body").innerText()).as("the upload page shows no renewal status")
            .doesNotContain("Renewal status");
        assertThat(page.locator("[data-path='challenge_type'], [data-path='dns_publisher']").count()).isZero();
        assertThat(page.locator("[data-path='auto_renew'], [data-group='renewal']").count()).isZero();
    }

    /** The rendered text of one read-only form entry, by its form path. */
    private String readonlyEntry(String path) {
        return page.locator("pl-field[data-path='" + path + "'] .zf-field-readonly")
            .first().innerText().trim();
    }

    /** A failed renewal is diagnosable from the list, the detail page and the dashboard. */
    @Test
    void certificateListDetailAndDashboardSurfaceRenewalFailures() throws Exception {
        // A cert whose last renewal failed: the diagnosis must be readable.
        var certModel = Models.get(CertificateModel.class);
        Row cert = certModel.createEmptyRow();
        cert.set(CertificateModel.NICE_NAME, "failing-renewal-cert");
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ERROR);
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, "broken.example.test");
        cert.set(CertificateModel.RENEWAL_ERROR, "DNS problem: NXDOMAIN looking up A for broken.example.test");
        cert.set(CertificateModel.ERROR_COUNT, 3);
        certModel.save(cert);

        try {
            // AIDEV-NOTE: the LIST is read over HTTP -- both assertions are on server-rendered
            // markup (a header-action anchor and a list column), so a hydrated load only added
            // latency. The DETAIL page below stays hydrated on purpose: it is the one place
            // this method proves the client render does not turn the diagnostic into an input.
            String list = adminGet("/admin/certificates").body();
            assertThat(list).contains("data-action-id=\"" + CertificateOperations.REQUEST.id() + "\"");
            assertThat(list)
                .as("the renewal failure reads in plain words in the list")
                .contains("The last renewal failed.");

            // 1. The detail page states what the certificate covers, when it expires and why
            //    the last renewal failed -- all three used to live on the LIST only, and the
            //    renewal panel rendered three labels above empty boxes.
            navigateToApp("/admin/certificates/" + cert.get(CertificateModel.ID));
            waitForHydration();
            String detail = page.content();
            assertThat(detail).as("the renewal group still has its heading").contains("Renewal status");
            assertThat(detail).as("the coverage group is on the detail page").contains("Coverage");
            assertThat(detail).as("the covered host names are on the detail page")
                .contains("broken.example.test");
            assertThat(detail).as("the renewal panel says why in plain words; the raw problem is the overview band's")
                .contains("The last renewal failed.");
            // 2. Every absent renewal value SAYS it is absent instead of rendering a labelled
            //    empty box; the DNS publisher label is no longer an orphan.
            assertThat(readonlyEntry("expiry_display"))
                .as("an unissued certificate says so where its expiry goes")
                .isEqualTo("None - not issued yet");
            // "Not scheduled" beside an enabled auto-renew read like a fault: the absence
            // sentence now says what the schedule will do for THIS certificate.
            assertThat(readonlyEntry("next_attempt_display"))
                .as("no scheduled retry on an auto-renewing certificate says renewal is automatic")
                .isEqualTo("None due yet; renewal is scheduled automatically before expiry");
            assertThat(readonlyEntry("dns_publisher_display"))
                .as("the DNS publisher label is no longer an orphan").isEqualTo("None");
            assertThat(readonlyEntry("covered_names_display"))
                .as("the covered names are the certificate's own SAN list")
                .isEqualTo("broken.example.test");
            // 3. Diagnostics are read-only: no editable input carries the field.
            assertThat(page.locator("input[name='renewal_error'], textarea[name='renewal_error']").count())
                .isZero();
            assertThat(page.locator("input[name='expiry_display'], input[name='covered_names_display']")
                .count())
                .as("the display entries are never inputs")
                .isZero();
            // 3b. Coverage and renewal are STATUS: both groups sit in the side column beside
            //     the name and key material the operator edits.
            assertThat(page.locator("[data-region='sidebar'] pl-field[data-path='renewal_error_display']")
                .count()).as("the renewal status renders in the side column").isEqualTo(1);
            assertThat(page.locator("[data-region='sidebar'] pl-field[data-path='covered_names_display']")
                .count()).as("and so does the coverage").isEqualTo(1);
            assertThat(page.locator("[data-region='main'] pl-field[data-path='nice_name']").count())
                .as("the name stays in the main column").isEqualTo(1);
            // 3c. The certificate's front door is its read-first overview: the same entries,
            //     read-only, with the edit form as the "Edit" tab beside it.
            navigateToApp("/admin/certificates/" + cert.get(CertificateModel.ID) + "/page/overview");
            waitForHydration();
            assertThat(page.locator("[data-cms-record-view]").count())
                .as("the overview renders the read view").isEqualTo(1);
            assertThat(page.locator("form.cms-form-layout").count())
                .as("without an edit form").isZero();
            assertThat(readonlyEntry("covered_names_display"))
                .as("the overview shows the status the detail page shows")
                .isEqualTo("broken.example.test");
            assertThat(page.locator("[data-cms-record-tabs] a[href='/admin/certificates/"
                + cert.get(CertificateModel.ID) + "']").count())
                .as("the edit form is a tab of the overview").isEqualTo(1);

            // 4. Give it an expiry and a publisher: the same entries now read as an absolute
            //    stamp plus the relative wording, and the enum reads as its LABEL.
            Instant expiry = Now.instant().plus(Duration.ofDays(40));
            cert.set(CertificateModel.EXPIRES_ON, expiry);
            cert.set(CertificateModel.CHALLENGE_TYPE, CertificateModel.CHALLENGE_DNS);
            cert.set(CertificateModel.DNS_PUBLISHER, CertificateModel.DNS_PUBLISHER_INTERNAL);
            Instant nextAttempt = Now.instant().plus(Duration.ofHours(6));
            cert.set(CertificateModel.NEXT_ATTEMPT_AT, nextAttempt);
            certModel.save(cert);

            navigateToApp("/admin/certificates/" + cert.get(CertificateModel.ID));
            waitForHydration();
            String dated = page.content();
            // The stamp is rendered in the VIEWER's zone, so the assertion is on the SHAPE (the moment in words, its
            // zone named when it is not the viewer's, plus the relative wording), never on a zone-dependent day; the
            // year is judged in that zone too.
            ZoneId viewer = this.viewerZone();
            assertThat(readonlyEntry("expiry_display"))
                .as("the expiry reads as an absolute moment plus the relative wording")
                .matches(wordedMomentAhead(expiry, viewer));
            assertThat(readonlyEntry("next_attempt_display"))
                .as("a scheduled retry replaces the absence sentence")
                .matches(wordedMomentAhead(nextAttempt, viewer));
            assertThat(dated).as("the next attempt is no longer the absence sentence")
                .doesNotContain("None due yet");
            assertThat(readonlyEntry("dns_publisher_display"))
                .as("the DNS publisher reads as its declared label").isEqualTo("Internal DNS");

            // The dashboard attention panel lists the failing cert with a link.
            navigateToApp("/admin/dashboard");
            waitForHydration();
            var item = page.locator(".hh-attention-item[data-severity='error']");
            assertThat(item.count()).isGreaterThanOrEqualTo(1);
            assertThat(page.locator(".hh-attention-item > a.hh-attention-target[href='/admin/certificates/"
                + cert.get(CertificateModel.ID) + "']").count()).isEqualTo(1);
        } finally {
            certModel.delete(cert);
        }

        // With the failure gone, its attention item disappears even if another subsystem still
        // needs attention. Asserted on the PROJECTION rather than through a second dashboard
        // load: the render half is already proven above, and the collectors document this
        // as the way to test a collector's negative case (see InstanceAttention's note on
        // the instance collectors, and InstanceAttentionTest, which does exactly this).
        List<AttentionItem> afterDelete = new ArrayList<>();
        ProxyAttention.errorCertificates(afterDelete);
        String goneUrl = "/admin/certificates/" + cert.get(CertificateModel.ID);
        assertThat(afterDelete.stream()
            .map(raised -> raised.target() == null ? "" : raised.target().toUrl()).toList())
            .as("the deleted certificate raises no attention item")
            .doesNotContain(goneUrl);
    }

    /** A Let's Encrypt certificate is re-ordered through its own row, and a row with no order to repeat is refused. */
    @Test
    void aLetsEncryptCertificateIsReorderedThroughItsOwnRow() throws Exception {
        var certModel = Models.get(CertificateModel.class);
        Row cert = certModel.createEmptyRow();
        cert.set(CertificateModel.NICE_NAME, "reissue-me-cert");
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, "alpha.example.test,beta.example.test");
        cert.set(CertificateModel.CHALLENGE_TYPE, CertificateModel.CHALLENGE_DNS);
        cert.set(CertificateModel.DNS_PUBLISHER, CertificateModel.DNS_PUBLISHER_INTERNAL);
        certModel.save(cert);

        Row uploaded = certModel.createEmptyRow();
        uploaded.set(CertificateModel.NICE_NAME, "uploaded-cert");
        uploaded.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_CUSTOM);
        uploaded.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        certModel.save(uploaded);

        try {
            // 1. The list offers the re-order for the ACME row and never for the manual upload.
            String list = adminGet("/admin/certificates").body();
            assertThat(list)
                .as("step 1: the re-order is offered for the ACME certificate")
                .contains(reissueTarget(cert));
            assertThat(list)
                .as("step 1: and never for the manual upload")
                .doesNotContain(reissueTarget(uploaded));

            // 2. Its submit writes back into that row through the same order lane: a manual DNS-01 re-order has no
            //    record to wait on, so it is refused with the row untouched.
            var manual = adminPostForm(reissueTarget(cert), "hostnames=alpha.example.test&hostnames=beta.example.test"
                + "&name=reissue-me-cert&challenge=dns&dns_publisher=manual&" + ApiSupport.invokeTransport());
            assertThat(manual.statusCode()).as("step 2: refused as input, redrawn").isEqualTo(422);
            assertThat(manual.body()).as("step 2: naming why")
                .contains(ApiSupport.shippedText(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR
                    .of("reissue_manual_unsupported")));

            // 3. A row with no ACME order to repeat is refused outright, and nothing is written back to it.
            var refused = adminPostForm(reissueTarget(uploaded), "hostnames=uploaded.example.test&challenge=http&"
                + ApiSupport.invokeTransport());
            assertThat(refused.statusCode()).as("step 3: the manual upload cannot be re-ordered")
                .isGreaterThanOrEqualTo(400);
            assertThat((String) certModel.findById(uploaded.get(CertificateModel.ID)).get(CertificateModel.PROVIDER))
                .as("step 3: and stays the upload it was").isEqualTo(CertificateModel.PROVIDER_CUSTOM);
        } finally {
            certModel.delete(cert);
            certModel.delete(uploaded);
        }
    }

    /** @return the certificate row's re-order invoke path */
    private static String reissueTarget(Row cert) {
        return CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.CERTIFICATES, CertificateOperations.REISSUE.id())
            .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf((Object) cert.get(CertificateModel.ID))).toUrl();
    }

    // -----------------------------------------------------------------------
    // Site record pages
    // -----------------------------------------------------------------------

    /** Site detail fields, the path browser, the toggle action label, the retired processes tab and the domains tab. */
    @Test
    void siteRecordPagesRenderFieldsActionsTabsAndDomains() throws Exception {
        var siteModel = Models.get(SiteModel.class);
        Row suffixSite = siteModel.createEmptyRow();
        suffixSite.set(SiteModel.NAME, "Suffix Site");
        suffixSite.set(SiteModel.SLUG, "suffix-site");
        suffixSite.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        suffixSite.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        suffixSite.set(SiteModel.STATUS, "active");
        suffixSite.set(SiteModel.ENABLED, true);
        siteModel.save(suffixSite);

        Row toggleSite = siteModel.createEmptyRow();
        toggleSite.set(SiteModel.NAME, "Toggle Label Site");
        toggleSite.set(SiteModel.SLUG, "toggle-label-site");
        toggleSite.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        toggleSite.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        toggleSite.set(SiteModel.STATUS, "active");
        toggleSite.set(SiteModel.ENABLED, true);
        siteModel.save(toggleSite);

        try {
            navigateToApp("/admin/sites/" + suffixSite.get(SiteModel.ID));
            waitForHydration();

            var field = page.locator("pl-field[data-path='settings.delay_ms']");
            // Never a native number input (its decimal separator follows the browser's UI
            // locale): the typed control on a text substrate, with the unit in its suffix slot.
            assertThat(field.locator("input[type='number']").count()).isZero();
            assertThat(field.locator("pl-number-input input").count()).isEqualTo(1);
            assertThat(field.locator("pl-number-input [slot='suffix']").innerText().trim())
                .isEqualTo("ms");
            assertThat(page.locator(
                "pl-field[data-path='settings.root_path'] zf-path-input [data-zf-path-browse]").count()).isEqualTo(1);

            // The filesystem-path browser picks a server directory; the pick is
            // deliberately left unsaved (it must never reach the record).
            //
            // AIDEV-NOTE: this source declares ONE root, "/", and a single-root browser opens
            // INSIDE it -- there is no root-list step to click through any more (zenit-forms
            // 7da018e replaced it with the listing's own multi-root switcher). So the first
            // option is a CHILD of "/", and what this pins is that the option navigated into
            // is the directory the footer then chooses: a picker that chose something other
            // than where the operator is standing is the defect worth catching. It lives on a
            // static site's root because every path SETTING is host-only and renders no browser.
            var pathField = page.locator("pl-field[data-path='settings.root_path']");
            pathField.locator("[data-zf-path-browse]").click();
            var dialog = page.locator("he-bottom .pl-dialog-modal[data-open]");
            dialog.waitFor();
            page.waitForCondition(() -> "/".equals(currentDirectory(dialog)));
            // The FILTER owns focus once the listing is in: the modal focused its close
            // button at open time (the only focusable thing while loading), so typed text
            // went nowhere until the field was clicked.
            page.waitForCondition(() -> filterHasFocus());
            assertThat(currentDirectory(dialog))
                .as("a single-root browser opens inside its declared root")
                .isEqualTo("/");
            var firstEntry = dialog.locator("pl-command-item").first();
            // Directories sort first, so the first row is a child DIRECTORY of "/". Its path
            // is read from the rendered name rather than the element's value, which
            // pl-command-item carries as a property and never reflects as an attribute.
            String entryName = firstEntry.locator(".zf-path-entry-name").textContent().trim();
            assertThat(entryName)
                .as("the root listing offers a real child to descend into")
                .isNotEmpty().doesNotContain("/");
            String entryPath = "/" + entryName;
            firstEntry.locator("div[role='option']").click();
            page.waitForCondition(() -> entryPath.equals(currentDirectory(dialog)));
            // Descending re-renders the list and used to drop focus on the body.
            page.waitForCondition(() -> filterHasFocus());
            dialog.locator("[data-zf-path-choose-directory]").click();
            assertThat(pathField.locator("input").inputValue())
                .as("the chosen path is the directory the browser was standing in")
                .isEqualTo(entryPath);

            // Enabled record: the action reads "Disable", never "Enable/disable". Disabling
            // carries a DESTRUCTIVE confirmation (hostnames stop answering), and the record
            // band never renders such an action inline: it sits in the band's overflow tail.
            Object toggleId = toggleSite.get(SiteModel.ID);
            navigateToApp("/admin/sites/" + toggleId);
            waitForHydration();
            var toggleAction = page.locator("[data-action-id='hohenheim:disable_site']");
            assertThat(toggleAction.count()).isEqualTo(1);
            assertThat(toggleAction.first().locator("[data-cms-action-label]").textContent().trim())
                .isEqualTo("Disable");
            assertThat(page.locator(".cms-record-toolbar pl-button[data-action-id='hohenheim:disable_site']").count())
                .as("a destructive-confirmed action is never an inline record button").isZero();

            toggleSite.set(SiteModel.ENABLED, false);
            siteModel.save(toggleSite);

            navigateToApp("/admin/sites/" + toggleId);
            waitForHydration();
            assertThat(page.locator(
                ".cms-record-toolbar pl-button[data-action-id='hohenheim:enable_site']").innerText().trim())
                .isEqualTo("Enable");
        } finally {
            HardDeletes.row(siteModel, suffixSite);
            HardDeletes.row(siteModel, toggleSite);
        }

        // A site of this test's own, created through the form like an operator's.
        assertThat(adminPostForm("/admin/sites/new",
            "name=Record+Tabs+Site&upstream_kind=hohenheim%3Astatic&" + siteCreateEnvelope()).statusCode())
            .as("the tab fixture site is created").isIn(200, 302, 303);
        Row site = Models.get(SiteModel.class).find()
            .where(SiteModel.NAME.eq("Record Tabs Site")).first();
        assertThat(site).as("the tab fixture site is stored").isNotNull();
        Integer siteId = site.get(SiteModel.ID);

        // The processes tab is GONE: it was deleted with the host-user process lane,
        // so no site has one and the route 404s for every one.
        assertThat(adminGet("/admin/sites/" + siteId).body())
            .doesNotContain("/admin/sites/" + siteId + "/page/processes");
        assertThat(adminGet("/admin/sites/" + siteId + "/page/processes").statusCode()).isEqualTo(404);

        // The domains tab renders its empty state before any domain exists. Read over HTTP:
        // the empty state is server-rendered and RoutedLinkTargetsTest already reads this same
        // page that way. The POPULATED tab below stays a hydrated load -- that is where the
        // client render actually has something to get wrong.
        assertThat(adminGet("/admin/sites/" + siteId + "/page/domains").body())
            .contains("Add a hostname so traffic routes to this site");

        var domainModel = Models.get(SiteDomainModel.class);
        Row covered = domainModel.createEmptyRow();
        covered.set(SiteDomainModel.SITE_ID, siteId);
        covered.set(SiteDomainModel.HOSTNAME, "weave.example.test");
        covered.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domainModel.save(covered);
        Row bare = domainModel.createEmptyRow();
        bare.set(SiteDomainModel.SITE_ID, siteId);
        bare.set(SiteDomainModel.HOSTNAME, "bare.example.test");
        bare.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domainModel.save(bare);

        var certModel = Models.get(CertificateModel.class);
        Row cert = certModel.createEmptyRow();
        cert.set(CertificateModel.NICE_NAME, "weave-cert");
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, "weave.example.test,www.weave.example.test");
        certModel.save(cert);

        try {
            // Coverage column: the covered hostname works, saying the word alone (the certificate's name and link are
            // the Apps list's and the address's own page's, board FO147 screen 1); the bare one shows None.
            navigateToApp("/admin/sites/" + siteId + "/page/domains");
            waitForHydration();
            assertThat(page.locator(".hh-state-line[data-state='active']").count()).as("the covered hostname works")
                .isEqualTo(1);
            assertThat(page.locator("a[href='/admin/certificates/" + cert.get(CertificateModel.ID) + "']").count())
                .as("and the tab links no certificate").isZero();
            assertThat(page.locator(".hh-state-line[data-state='none']").count()).isEqualTo(1);

            // The section's add link creates under this site, which the CREATE form preselects.
            assertThat(page.locator("[data-cms-child-create='domains']").getAttribute("href"))
                .startsWith("/admin/domains/new?parent=" + siteId)
                .contains("_return=");
            navigateToApp("/admin/domains/new?parent=" + siteId);
            waitForHydration();
            // The pick's value is a Java-side property; the SSR-resolved display
            // title in the field is the observable prefill.
            assertThat(page.locator("pl-select[name='site_id'] .pl-select-value").textContent().trim())
                .isEqualTo("Record Tabs Site");

            // Each exact hostname's row offers "Get a certificate" for itself, unless a working certificate already
            // covers it: on weave.example.test that offer only repeated an order that had succeeded. Read per row
            // through the action's invoke target on this site's own Addresses tab (one short list, no paging).
            String domains = adminGet("/admin/sites/" + siteId + "/page/domains").body();
            String requestFor = CertificateOperations.REQUEST_FOR_DOMAIN.id().toString().replace(':', '.') + "?ids=";
            assertThat(domains).as("a name without a working certificate is offered one")
                .contains(requestFor + bare.get(SiteDomainModel.ID) + "&amp;");
            assertThat(domains).as("a name a working certificate covers is not offered another")
                .doesNotContain(requestFor + covered.get(SiteDomainModel.ID) + "&amp;");
        } finally {
            certModel.delete(cert);
            domainModel.delete(covered);
            domainModel.delete(bare);
        }

        // The declared download policy (30/min) is in force: a hammer is answered 429.
        boolean limited = false;
        for (int i = 0; i < 40 && !limited; i++) {
            limited = adminGet("/certificates/999999/download").statusCode() == 429;
        }
        assertThat(limited)
            .as("the declared download policy (30/min) must answer 429 under a hammer")
            .isTrue();
    }

    /**
     * The dashboard must not contradict itself: a host that cannot take workloads is an
     * attention item, the checklist step that is BLOCKED does not wear a checkmark, and the
     * stat tiles form ONE grid whatever the role mix.
     */
    @Test
    void dashboardAttentionOnboardingAndStatsAgreeWithEachOther() throws Exception {
        var serverModel = Models.get(HostModel.class);
        Row local = serverModel.findById(HostModel.localHostId());
        HostFixtures.LocalHostState captured = HostFixtures.captureLocal();
        // The stat grid belongs to an install with something online; a fresh one leads with "Put something online",
        // and which rows other classes of the shared world left behind is no ground for this journey.
        int site = FixtureRows.site("dashboard-stats-site");
        try {
            // 1. A host that is not admitted: the amber onboarding card and the attention
            //    list must agree, so "All clear" is impossible while the card is up.
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
            serverModel.save(local);

            List<AttentionItem> blocked = new ArrayList<>();
            HostAttention.hostsTakingNoApps(blocked);
            assertThat(blocked)
                .as("step 1: a blocked host raises exactly one attention item")
                .hasSize(1);
            assertThat(blocked.get(0).severity()).as("step 1: as a warning").isEqualTo(AttentionSeverity.WARNING);

            navigateToApp("/admin/dashboard");
            waitForHydration();
            assertThat(page.locator(".hh-attention-clear").count())
                .as("step 1: the dashboard never says 'All clear' while a host is blocked")
                .isZero();
            // Drawn ONCE: by the open admission step that presents the item, or by the band when no step is
            // open, never by both.
            // The host's front door (its Overview, where Check and admit reads), never its Configuration form.
            String host = "[href='/admin/hosts/" + local.get(HostModel.ID) + "/open']";
            var hostLinks = page.locator(".hh-attention-item > a.hh-attention-target" + host
                + ", .hh-onboarding-step a.hh-onboarding-action" + host);
            assertThat(hostLinks.count())
                .as("step 1: the host that has to be admitted is linked exactly once")
                .isEqualTo(1);
            assertThat(blocked.get(0).action()).as("step 1: the item names its fix")
                .isNotNull().extracting(Microcopy::key).isEqualTo("act_check_admit");
            assertThat(hostLinks.first().innerText())
                .as("step 1: in words, beside the problem").contains("Check and admit");

            // 2. The blocked checklist step wears a warning marker, never a checkmark.
            var blockedStep = page.locator(".hh-onboarding-step[data-state='blocked']");
            assertThat(blockedStep.count()).as("step 2: the admit step is blocked")
                .isGreaterThanOrEqualTo(1);
            assertThat(blockedStep.first()
                .locator(".hh-onboarding-marker pl-icon[name='circle-check']").count())
                .as("step 2: a blocking step must not look completed")
                .isZero();
            assertThat(blockedStep.first()
                .locator(".hh-onboarding-marker pl-icon[name='triangle-exclamation']").count())
                .as("step 2: it wears the warning marker instead")
                .isEqualTo(1);

            // 3. Every stat tile sits in ONE grid: proxy and firewall no longer contribute
            //    a region each, which used to split four tiles across two grids.
            assertThat(page.locator(".hh-dashboard-band .widget-columns:has(pl-stat-card)").count())
                .as("step 3: exactly one stat grid on the dashboard")
                .isEqualTo(1);
            var grid = page.locator(".hh-dashboard-band .widget-columns:has(pl-stat-card)").first();
            assertThat(grid.locator(".widget-stat-link a.stat-link[href='/admin/apps']").count())
                .as("step 3: the apps tile is in it").isEqualTo(1);
            assertThat(grid.locator(".widget-stat-link a.stat-link[href='/admin/instance-backups']").count())
                .as("step 3: and so is the backups tile, the fourth").isEqualTo(1);

            // 4. Admitting a host the gate can place on retracts the item; the collector answers negatively too.
            HostFixtures.makeLocalPlaceable(16L * 1024);
            List<AttentionItem> admitted = new ArrayList<>();
            HostAttention.hostsTakingNoApps(admitted);
            assertThat(admitted).as("step 4: an admitted host the gate places on raises nothing").isEmpty();

            // 5. A CORDONED host is a deliberate operator state, never a warning.
            local = serverModel.findById(HostModel.localHostId());
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_CORDONED);
            serverModel.save(local);
            List<AttentionItem> cordoned = new ArrayList<>();
            HostAttention.hostsTakingNoApps(cordoned);
            assertThat(cordoned).as("step 5: a cordoned host raises nothing either").isEmpty();
        } finally {
            captured.restore();
            HardDeletes.byId(Models.get(SiteModel.class), site);
        }
    }

    /**
     * The dashboard's recent-activity band says WHY it is empty while recording is off.
     *
     * AIDEV-NOTE: it used to show the generic "no records found", which an operator reads
     * as "the fleet was quiet" -- the one reading that is never true when nothing is being
     * written down. The sentence is the activity browser's OWN
     * ({@code AdminActivityResource.recordingNotice()}), so the two surfaces cannot drift.
     */
    @Test
    void theDashboardActivityBandSaysWhenRecordingIsSwitchedOff() throws Exception {

        Boolean before = Zenit.SETTINGS_VALUES.getValue(HistorySettings.ENABLED);
        // The band belongs to the dashboard of an install with apps; a fresh one leads with "Put something online".
        var siteModel = Models.get(SiteModel.class);
        Row site = siteModel.createEmptyRow();
        site.set(SiteModel.NAME, "Activity Band Site");
        site.set(SiteModel.SLUG, "activity-band-site");
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        siteModel.save(site);

        try {
            // 1. Recording off: the notice exists at all, and it is the framework
            //    resource's own -- hohenheim never reads activity.enabled a second time.
            Zenit.SETTINGS_VALUES.setValue(HistorySettings.ENABLED, false);
            Microcopy notice = AdminActivityResource.recordingNotice();
            assertThat(notice)
                .as("step 1: the activity resource declares a recording-off notice")
                .isNotNull();
            String sentence = notice.resolve(LocaleChain.ofTags("en"), new ShippedCatalogs());

            // 2. The dashboard band carries it, above the list it explains.
            navigateToApp("/admin/dashboard");
            waitForHydration();
            var alert = page.locator(".hh-dashboard-band .widget-alert");
            assertThat(alert.count())
                .as("step 2: the recent-activity band renders the notice")
                .isEqualTo(1);
            assertThat(alert.first().innerText())
                .as("step 2: in the activity browser's own words")
                .contains(sentence);
            assertThat(page.locator(".hh-dashboard-band .widget-records").count())
                .as("step 2: the list itself stays -- rows written before the switch still count")
                .isEqualTo(1);

            // 3. And it is the SAME sentence /admin/activity shows, which is what makes
            //    this one declaring home rather than two settings reads that agree today.
            assertThat(adminGet("/admin/activity").body())
                .as("step 3: both surfaces say the same thing")
                .contains(sentence);

            // 4. FALSIFIED: with recording on the band is just the list -- an always-on
            //    notice would train operators to ignore the one that matters.
            Zenit.SETTINGS_VALUES.setValue(HistorySettings.ENABLED, true);
            assertThat(AdminActivityResource.recordingNotice())
                .as("step 4: nothing to say while recording is on")
                .isNull();
            navigateToApp("/admin/dashboard");
            waitForHydration();
            assertThat(page.locator(".hh-dashboard-band .widget-alert").count())
                .as("step 4: and the dashboard shows no notice")
                .isZero();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HistorySettings.ENABLED, before);
            siteModel.delete(site);
        }
    }

    /**
     * A quota override names the PEOPLE it caps, never the packed grant-subject key.
     *
     * AIDEV-NOTE: the assertion is against {@code HohenheimAccess.labelSubjects} rather
     * than a literal display name, which is what makes it a binding to the one declaring
     * home instead of a second copy of the same lookup written in a test.
     */
    @Test
    void theQuotaListNamesItsOwnerInsteadOfThePackedSubjectKey() throws Exception {

        UUID ownerId = ApiSupport.user("quota-owner@label.test", "Quota Label Owner");
        String packed = new SubjectTag(GrantSubjectType.USER, ownerId).token();
        Row quota = quotaFor(packed);
        // A subject nobody can resolve, so step 3 can tell a real lookup from a surface
        // that simply prints something friendlier than what it stored.
        String unknown = new SubjectTag(GrantSubjectType.USER, Uuids.v7()).token();
        Row dangling = quotaFor(unknown);

        try {
            // 1. POSITIVE ANCHOR: the shared home resolves the packed key to a person.
            assertThat(HohenheimAccess.labelSubjects(packed))
                .as("step 1: the declaring home labels the packed subject")
                .isEqualTo("Quota Label Owner");

            // 2. And that is exactly what the list renders.
            String body = adminGet("/admin/instance-quotas").body();
            assertThat(body).as("step 2: the quota list names the owner")
                .contains("Quota Label Owner");

            // 3. FALSIFIED: an unresolvable subject keeps its raw token -- the home's
            //    deliberate answer for a deleted user, and proof this is a lookup.
            assertThat(body).as("step 3: an unresolvable subject renders as itself")
                .contains(unknown);

            // 4. The record's own TITLE is the same name, so the delete confirmation asks
            //    about a person rather than about a storage key.
            assertThat(PartsReads.recordTitle(InstanceQuotaParts.admin(), quota))
                .as("step 4: the record title names the owner too")
                .isEqualTo(Microcopy.literal("Quota Label Owner"));
        } finally {
            Models.get(InstanceQuotaModel.class).delete(quota.get(InstanceQuotaModel.ID));
            Models.get(InstanceQuotaModel.class).delete(dangling.get(InstanceQuotaModel.ID));
            Models.get(UserModel.class).delete(ownerId);
        }
    }

    private static Row quotaFor(String packedSubjects) {
        Row quota = Models.get(InstanceQuotaModel.class).createEmptyRow();
        quota.set(InstanceQuotaModel.SUBJECTS, packedSubjects);
        quota.set(InstanceQuotaModel.MAX_INSTANCES, 3);
        Models.get(InstanceQuotaModel.class).save(quota);
        return quota;
    }

    /**
     * An action stores no actor label, yet the list names the person who acted.
     */
    @Test
    void theActivityListNamesAnActorThatStoredNoLabel() throws Exception {

        UUID actorId = ApiSupport.user("activity-actor@label.test", "Activity Label Actor");
        HistoryFixtureRows.Action action = HistoryFixtureRows.action(Models.get(HostModel.class)
                .getResolvedDatasource()).by(PrincipalRef.account(actorId)).origin(AccountabilityOrigin.WEB.token())
            .change(HostModel.MODEL_ID, "label-probe-1", ChangeOp.UPDATE).done();
        action.write();

        try {
            // 1. The action genuinely carries no label -- otherwise step 2 proves nothing.
            Row stored = HistoryTestSupport.actionOf(Models.get(HostModel.class).getResolvedDatasource(),
                action.id());
            assertThat(stored).as("step 1: the action is stored").isNotNull();
            assertThat((String) stored.get(ActionModel.LEGACY_LABEL))
                .as("step 1: the action stored no actor label").isNull();

            // 2. The list resolves it through the one home that knows the subject
            //    vocabulary, so the operator reads a name and not a bare id.
            assertThat(adminGet("/admin/activity").body())
                .as("step 2: the activity list names the actor")
                .contains(HohenheimAccess.subjectLabel(new SubjectTag(GrantSubjectType.USER, actorId).token()))
                .contains("Activity Label Actor");
        } finally {
            RecordedChanges.forget(Models.get(HostModel.class).getResolvedDatasource(), action.id());
            Models.get(UserModel.class).delete(actorId);
        }
    }
}
