package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.HohenheimRetiredNames;
import be.elevenways.hohenheim.server.cms.HohenheimSettingsSections;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.setting.SettingGroup;
import be.elevenways.zenit.delivery.DeliverySettings;
import be.elevenways.zenit.delivery.server.cms.DeliverySettingsLabels;
import be.elevenways.zenit.delivery.server.cms.MailWayResource;
import be.elevenways.zenit.delivery.server.ways.MailWayModel;
import be.elevenways.zenit.server.setting.RetiredConfiguration;
import be.elevenways.zenit.test.support.SettingGroupIcons;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin settings page reads as an operator's: Hohenheim's own sections first, in the boards' order, opening on
 * General (what this server answers for names it does not serve and the proxies in front of it), and zenit's own
 * settings behind one "Framework (advanced)" disclosure.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class AdminSettingsMountsTest extends HohenheimTestBase {

    private static final String NAV = ".cms-settings-nav";
    private static final String MAIL_WAYS = "[data-cms-settings-records='" + MailWayResource.SLUG + "']";
    private static final String DSN = "hub://zcm_test_token_never_shown@127.0.0.1:1?insecure=true";

    @Test
    void operatorSectionsComeFirstAndTheFrameworkWaitsBehindItsDisclosure() throws Exception {
        // 1. Every group of Hohenheim's settings belongs to exactly one section: the framework mount leaves the whole
        //    Hohenheim group out, so a group no section names would vanish from the page.
        List<SettingGroup> offered = new ArrayList<>();
        for (HohenheimSettingsSections section : HohenheimSettingsSections.values()) {
            offered.addAll(section.groups());
        }
        assertThat(offered).as("step 1: each Hohenheim group is offered by exactly one section")
            .doesNotHaveDuplicates()
            .containsExactlyInAnyOrderElementsOf(HohenheimSettings.HOHENHEIM.getChildGroups().values());

        // 2. The peer is the standard page in the System group, its operator sections first and the framework mount
        //    last and advanced.
        Panel admin = PanelRegistry.getBySlug(HohenheimSlugs.ADMIN);
        assertThat(admin).as("step 2: the admin panel is registered").isNotNull();
        PanelEntry peer = admin.entryBySlug(SettingsPage.DEFAULT_SLUG);
        assertThat(peer).as("step 2: the standard page, never a subclass").isExactlyInstanceOf(SettingsPage.class);
        assertThat(peer.navGroup()).as("step 2: the settings entry sits in the System group")
            .isSameAs(NavGroup.SYSTEM);
        List<SettingsPage.Mount> mounts = ((SettingsPage) peer).mounts();
        assertThat(mounts).extracting(SettingsPage.Mount::key).as("step 2: the sections in their order")
            .containsExactly("general", "https", "backups", "notifications", "dns", "blocking", "apps", "hosts",
                "signin", "spamservice", "brand", "installation", SettingsPage.FRAMEWORK_MOUNT_KEY);
        assertThat(mounts).filteredOn(SettingsPage.Mount::advanced).extracting(SettingsPage.Mount::key)
            .as("step 2: only the framework mount is advanced").containsExactly(SettingsPage.FRAMEWORK_MOUNT_KEY);

        // 2b. Each operator section heads with its icon, Backups and Notifications hold their own records lists, the
        //     Settings cluster's other pages are listed right after Notifications, and every group names its icon.
        assertThat(mounts).filteredOn(mount -> !mount.advanced()).extracting(mount -> mount.icon().name())
            .as("step 2b: each section's icon").containsExactly("sliders", "lock", "box-archive", "bell", "sitemap",
                "shield-halved", "cubes", "server", "id-badge", "robot", "palette", "hard-drive");
        assertThat(mounts.get(2).records()).as("step 2b: Backups lists the storages")
            .containsExactly(HohenheimSlugs.STORAGES);
        assertThat(mounts.get(3).records()).as("step 2b: Notifications lists the channels and how their mail leaves")
            .containsExactly(HohenheimSlugs.NOTIFICATIONS, MailWayResource.SLUG);
        for (String slug : List.of(HohenheimSlugs.STORAGES, HohenheimSlugs.NOTIFICATIONS, MailWayResource.SLUG)) {
            assertThat(admin.entryBySlug(slug).standsUnder()).as("step 2b: " + slug + " stands under Settings")
                .isEqualTo(SettingsPage.DEFAULT_SLUG);
        }
        assertThat(((SettingsPage) peer).listsClusterMembers()).as("step 2b: the page lists its cluster").isTrue();
        assertThat(((SettingsPage) peer).membersAt()).as("step 2b: right after Notifications").isEqualTo(4);
        assertThat(SettingGroupIcons.unmarked(HohenheimSettings.HOHENHEIM)).as("step 2b: no group without its icon")
            .isEmpty();

        // 3. The page lists the operator sections and folds the framework's groups into one disclosure.
        navigateToApp("/admin/settings");
        waitForHydration();
        List<String> sections = page.locator(NAV + " a.cms-settings-nav-item[data-depth='0']:not([hidden])")
            .allInnerTexts().stream().map(String::trim).toList();
        assertThat(sections).as("step 3: the operator sections, in order")
            .startsWith("General", "HTTPS and certificates", "Backups", "Notifications");
        assertThat(sections).as("step 3: the sections the boards do not draw follow Blocking, the installation last")
            .containsSubsequence("DNS server", "Blocking and firewall", "Apps and deploys", "Hosts", "Sign-in",
                "Abuse protection", "Name and look", "Installation");
        assertThat(page.locator("[data-path='general.force_https']").count())
            .as("step 3: the page opens on General, what this server answers for names it does not serve")
            .isEqualTo(1);
        assertThat(page.locator("[data-path='installation.process.pids_limit']").count())
            .as("step 3: never on the installation's process limit").isZero();
        String toggle = NAV + " [data-cms-settings-nav-mount='" + SettingsPage.FRAMEWORK_MOUNT_KEY + "']";
        assertThat(page.locator(toggle).innerText().trim()).as("step 3: one disclosure names the framework")
            .isEqualTo("Framework (advanced)");
        assertThat(page.locator(toggle).getAttribute("aria-expanded")).as("step 3: folded").isEqualTo("false");
        String frameworkRows = NAV + " a[data-cms-settings-nav^='setting-framework-']";
        assertThat(page.locator(frameworkRows + ":not([hidden])").count())
            .as("step 3: no framework group is listed while folded").isZero();

        // 3b. The list draws one row per section, never a row per group, and the column draws a section's groups in
        //     the order the section names them (Installation: storage before logging, unlike their source order).
        assertThat(page.locator(NAV + " a.cms-settings-nav-item[data-depth='1']:not([hidden])").count())
            .as("step 3b: no group row of its own").isZero();
        String column = String.valueOf(page.locator("[data-cms-settings-section]").evaluateAll(
            "sections => sections.map(section => section.id).join(',')"));
        assertThat(column.indexOf("setting-installation-storage")).as("step 3b: the declared order")
            .isNotNegative().isLessThan(column.indexOf("setting-installation-logging"));

        // 4. Opening the disclosure lists the framework as one section row.
        page.click(toggle);
        waitForAttribute(toggle, "aria-expanded", "true");
        assertThat(page.locator(frameworkRows + ":not([hidden])").count())
            .as("step 4: still no row per framework group").isZero();
        assertThat(page.locator(NAV + " a[data-cms-settings-nav='setting-framework']:not([hidden])").count())
            .as("step 4: the framework's one section row is listed once opened").isEqualTo(1);

        // 5. A deep link reaches a group of each kind of section, a framework group included while folded. The
        //    notifications group is the framework's own settings under its own mount: the host's old comms file and
        //    prefix are declared retired for every boot to judge, and a stored transport DSN (it carries
        //    credentials) never renders in clear.
        assertThat(RetiredConfiguration.declared()).as("step 5: the retired names are declared")
            .containsAll(HohenheimRetiredNames.RETIRED);
        String backups = HohenheimSettingsSections.BACKUPS.anchorOf(HohenheimSettings.Database.GROUP);
        assertThat(backups).as("step 5: the backups section anchors its database group")
            .isEqualTo("setting-backups-database");
        Zenit.SETTINGS_VALUES.setValue(DeliverySettings.Channels.MAIL_TRANSPORTS, DSN);
        try {
            navigateToApp("/admin/settings?section=setting-https," + backups
                + ",setting-framework-network,setting-notifications-channels");
            waitForHydration();
            assertThat(page.locator("[data-path='https.letsencrypt_enabled']").count())
                .as("step 5: a one-group section offers its rows under the section key").isEqualTo(1);
            assertThat(page.locator("[data-path='backups.database.control_plane_backup_target']").count())
                .as("step 5: a section of several groups keeps each group's path").isEqualTo(1);
            assertThat(page.locator("[data-path='notifications.channels.mail_transports']").count())
                .as("step 5: the notifications section is zenit-notifications' own mount").isEqualTo(1);
            assertThat(page.locator("[data-path='framework.notifications.channels.mail_transports']").count())
                .as("step 5: and the framework mount does not repeat it").isZero();
            assertThat(page.content())
                .as("step 5: a stored transport DSN carries credentials and never renders in clear")
                .doesNotContain("zcm_test_token_never_shown");
            assertThat(page.locator(MAIL_WAYS).textContent()).as("step 5: what the server's own files set is said, and"
                + " wins").contains("which wins over ways added here").doesNotContain("warnings reach the panel only");
            assertThat(page.locator("#setting-framework-network").isVisible())
                .as("step 5: a requested framework group shows although the disclosure is folded").isTrue();
            assertThat(page.locator("[data-path='framework.network.request_body_size_limit']").count())
                .as("step 5: the framework keeps its shared key").isEqualTo(1);
        } finally {
            Zenit.SETTINGS_VALUES.setValue(DeliverySettings.Channels.MAIL_TRANSPORTS, null);
        }

        // 6. Every group Hohenheim's sections offer is listed with its icon, a one-group section's
        //    own row included.
        List<String> bare = new ArrayList<>();
        for (HohenheimSettingsSections section : HohenheimSettingsSections.values()) {
            for (SettingGroup group : section.groups()) {
                String row = NAV + " [data-cms-settings-nav='" + section.anchorOf(group) + "'] pl-icon";
                if (group.getIcon() == null || page.locator(row).count() != 1) {
                    bare.add(section.anchorOf(group));
                }
            }
        }
        assertThat(bare).as("step 6: no Hohenheim settings row is listed without its icon").isEmpty();

        // 7. The Settings cluster names its record sections in plain words: App templates and Git connections.
        for (String[] expected : List.of(
                new String[]{HohenheimSlugs.INSTANCE_TEMPLATES, "en", "App templates"},
                new String[]{HohenheimSlugs.INSTANCE_TEMPLATES, "nl", "App-sjablonen"},
                new String[]{HohenheimSlugs.GIT_PROVIDERS, "en", "Git connections"},
                new String[]{HohenheimSlugs.GIT_PROVIDERS, "nl", "Git-koppelingen"})) {
            assertThat(admin.entryBySlug(expected[0]).label()
                    .tryResolve(LocaleChain.ofTags(expected[1]), MessageResolvers.getDefault()))
                .as("step 7: the '" + expected[0] + "' tab reads as named (" + expected[1] + ")")
                .isEqualTo(expected[2]);
        }

        // 8. The notifications section lists the ways in the order they are tried, and a way's form shows its own
        //    kind's fields alone, never its token.
        List<Row> ways = List.of(way("Herald", "hub", "herald.example.test"),
            way("Own server", "server", "mail.example.test"));
        try {
            navigateToApp("/admin/settings?section="
                + SettingsPage.recordsAnchor(DeliverySettingsLabels.MOUNT_KEY, MailWayResource.SLUG));
            waitForHydration();
            // Step 8: in their order, by kind.
            InOrder.assertThat(page.locator(MAIL_WAYS).innerText())
                .contains("Herald", "Notification hub", "Own server", "Mail server");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/settings-mail-ways.png"))
                .setFullPage(true));
            navigateToApp("/admin/" + MailWayResource.SLUG + "/" + ways.getFirst().get(MailWayModel.ID));
            waitForHydration();
            assertThat(page.locator("[name='token']").count()).as("step 8: a hub asks a token").isPositive();
            assertThat(page.locator("[name='encryption']:visible").count()).as("step 8: and no encryption").isZero();
            assertThat(page.content()).as("step 8: its token is never shown").doesNotContain("kept_secret");
            assertThat(page.getByText("Show value").count()).as("step 8: nor offered to be read back").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/mail-way-form.png"))
                .setFullPage(true));
        } finally {
            for (Row way : ways) Models.get(MailWayModel.class).delete(way);
        }
    }

    /** @return a way stored as it is, its server never asked */
    private static Row way(String name, String kind, String address) {
        MailWayModel ways = Models.get(MailWayModel.class);
        Row way = ways.createEmptyRow();
        way.set(MailWayModel.NAME, name);
        way.set(MailWayModel.KIND, kind);
        way.set(MailWayModel.ADDRESS, address);
        way.set(MailWayModel.TOKEN, "kept_secret");
        ways.save(way);
        return way;
    }
}
