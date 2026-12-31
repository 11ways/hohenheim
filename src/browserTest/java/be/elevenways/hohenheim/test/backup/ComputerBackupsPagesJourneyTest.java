package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The pages of a computer that backs up here, as somebody meets them (board FO304): a server that starts taking them,
 * the form, connecting the computer, its page, and its key ended. {@link ComputerBackupsLiveTest} drives the backups
 * themselves. Photographs for a look beside the board land in build/computer-backups-screenshots.
 */
class ComputerBackupsPagesJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "computer-backups-screenshots");
    private static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";

    @Test
    void aServerTakesBackupsAPlaceIsMadeAndItsComputerConnected() throws Exception {
        Integer portBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.PORT);
        String bindBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.BIND_ADDRESS);
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, probe.getLocalPort());
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, "127.0.0.1");
        HostFixtures.admitLocal();
        FakeHostVolumes.install();
        try {
            // 1. No server takes them: the form says so. The server's card is off, and one choice turns it on.
            this.open(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.PUT_ONLINE).toUrl()
                + "?workload=" + ComputerBackupsKind.ID);
            assertThat(page.content()).as("step 1: why there is nothing to choose")
                .contains("No server takes backups of computers yet");
            String serverPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, HostModel.localHostId(),
                RecordOverview.SLUG).toUrl();
            this.open(serverPage);
            Locator card = page.locator("[data-server-backups='off']");
            assertThat(card.textContent()).as("step 1: off until someone turns it on").contains("Off on every server");
            card.getByRole(AriaRole.RADIO).first().click();
            page.locator("[data-server-backups='on']").waitFor();
            assertThat(HohenheimSftp.enabledPort()).as("step 1: the port is open").isNotNull();
            this.shoot("server", page.locator("[data-server-backups]"));

            // 2. The form: the computer, how often it is on, how much, where it is kept, who sees it, the passphrase.
            this.open(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.PUT_ONLINE).toUrl()
                + "?workload=" + ComputerBackupsKind.ID);
            assertThat(page.locator("[data-hh-put-online]").textContent()).as("step 2: what the form asks and says")
                .contains("Often off, like a laptop", "Usually on, like a server", "Kept on", "free.", "Seen by",
                    "never a file", "with a passphrase", "Connect the computer");
            this.shoot("form", null);
            page.getByLabel(Pattern.compile("^Name of the computer")).fill("Jelle's ThinkPad");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Continue")).click();

            // 3. Its own page, with the card that connects it and no dialog.
            page.getByText("Open Jelle's ThinkPad").click(new Locator.ClickOptions().setTimeout(20_000));
            page.locator("[data-computer-connect]").waitFor();
            Row place = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("Jelle's ThinkPad")).first();
            assertThat(InstanceModel.settingsOf(place)).as("step 3: a laptop, 250 GB")
                .containsEntry("presence", "often_off").containsEntry("size_limit_gb", 250);
            this.shoot("connect", null);
            page.locator("[data-computer-connect] textarea").fill(KEY + " jelle@thinkpad");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add the key")).click();
            page.locator("[data-computer-key]").waitFor();
            assertThat(page.locator("[data-computer-connect]").count()).as("step 3: connected, so not asked").isZero();

            // 4. What arrived; nine days without another, and the page says so.
            int placeId = place.get(InstanceModel.ID);
            Row arrived = Models.get(BackupConnectionModel.class).createEmptyRow();
            arrived.set(BackupConnectionModel.INSTANCE_ID, placeId);
            arrived.set(BackupConnectionModel.OUTCOME, BackupConnectionModel.Outcome.SERVED.token());
            arrived.set(BackupConnectionModel.ADDRESS, "81.82.10.44");
            arrived.set(BackupConnectionModel.BEGAN_AT, Now.instant().minus(Duration.ofDays(9).plusMinutes(26)));
            arrived.set(BackupConnectionModel.ENDED_AT, Now.instant().minus(Duration.ofDays(9)));
            arrived.set(BackupConnectionModel.EXIT_CODE, 0);
            arrived.set(BackupConnectionModel.HELD_BYTES, 61_300_000_000L);
            arrived.set(BackupConnectionModel.ADDED_BYTES, 61_300_000_000L);
            Models.get(BackupConnectionModel.class).save(arrived);
            String placePage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, placeId,
                RecordOverview.SLUG).toUrl();
            this.open(placePage);
            assertThat(page.locator("[data-computer-backups-silent]").textContent()).as("step 4: silent for too long")
                .contains("No backup for 9 days");
            this.shoot("page", null);

            // 5. Lost or stolen, from the card of its key: asked once, then a computer can be connected again.
            page.locator("[data-computer-backups] pl-card-footer").getByRole(AriaRole.BUTTON,
                new Locator.GetByRoleOptions().setName("Lost or stolen")).click();
            page.getByRole(AriaRole.ALERTDIALOG).or(page.getByRole(AriaRole.DIALOG)).getByRole(AriaRole.BUTTON,
                new Locator.GetByRoleOptions().setName("Lost or stolen")).click();
            page.locator("[data-computer-connect]").waitFor();
            assertThat(ComputerBackups.keyOf(placeId)).as("step 5: no key opens it").isNull();
        } finally {
            FakeHostVolumes.uninstall();
            Row server = HohenheimSftp.localServer();
            server.set(HostModel.TAKES_BACKUPS, false);
            Models.get(HostModel.class).save(server);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, portBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, bindBefore);
        }
    }

    private void open(@NonNull String url) {
        navigateToApp(url);
        waitForHydration();
    }

    /** Nothing stands past the page's edge, wide or on a phone. */
    private void shoot(@NonNull String name, Locator part) {
        for (int width : new int[] {390, 1440}) {
            page.setViewportSize(width, 900);
            assertThat(((Number) page.evaluate("() => document.documentElement.scrollWidth - innerWidth")).intValue())
                .as("%s at %s px: nothing past the edge", name, width).isLessThanOrEqualTo(0);
            Path file = SHOTS.resolve(name + "-" + width + ".png");
            if (part != null) {
                part.screenshot(new Locator.ScreenshotOptions().setPath(file));
            } else {
                page.screenshot(new Page.ScreenshotOptions().setPath(file).setFullPage(true));
            }
        }
    }
}
