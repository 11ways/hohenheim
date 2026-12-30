package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.storage.sftp.test.support.SftpTestServer;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.storage.sftp.server.SftpStorageKind;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The three presses after a server's disk was replaced, as whoever recovers it finds them in the panel, in English and
 * in Dutch: a server whose data is there offers none of them, "The data is on this disk" starts what it holds, "This
 * disk is new and empty" starts nothing and holds each app for its backup, "Make this folder again" makes a lost shared
 * folder, empty. Each asks first, for the area its server misses, and goes once it is settled.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ReplacedDiskBrowserTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "replaced-disk");
    private static final String SERVER = "replaced-disk-server";
    private static final String TOOLBAR = ".cms-record-toolbar";
    private static final String MENU_BUTTON = TOOLBAR + " pl-dropdown-menu-trigger pl-button";
    private static final String MENU = "he-bottom .pl-dropdown-menu-content__popup:visible";
    private static final String DIALOG = ".pl-alertdialog-modal[data-open]";

    @Test
    void whoeverRecoversAServerIsLedThroughItByItsPresses() throws Exception {
        FakeHostVolumes volumes = FakeHostVolumes.install();
        SftpTestServer elsewhere = SftpTestServer.shared();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource());
             OutboundFixture way = OutboundFixture.route(SftpTestServer.HOST, elsewhere.port())) {
            apps.daemon().installContainerKind();
            int serverId = HostFixtures.admittedDockerHost(SERVER, 16384);
            HostFixtures.giveVolumeQuota(serverId);
            Row server = Models.get(HostModel.class).findById(serverId);
            String root = StorageAreas.first(server).root();
            int app = app("replaced-disk-notes", serverId);
            InstanceVolumes.declareOnHost(app, "data", "/data", null, false, null);
            int films = app("replaced-disk-films", serverId);
            Row folder = Models.get(SharedFolderModel.class).createEmptyRow();
            folder.set(SharedFolderModel.NAME, "replaced-films");
            folder.set(SharedFolderModel.SERVER_ID, serverId);
            Models.get(SharedFolderModel.class).save(folder);
            Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
            use.set(SharedFolderUseModel.FOLDER_ID, folder.get(SharedFolderModel.ID));
            use.set(SharedFolderUseModel.INSTANCE_ID, films);
            use.set(SharedFolderUseModel.CONTAINER_PATH, "/films");
            use.set(SharedFolderUseModel.WRITES, true);
            Models.get(SharedFolderUseModel.class).save(use);
            InstanceService service = new InstanceService();
            service.deploy(app, DeployTrigger.MANUAL);
            service.deploy(films, DeployTrigger.MANUAL);
            AreaData.watch();
            Path data = volumes.directoryOf(SERVER, InstanceVolumes.hostPathFor(app, "data"));
            Path shared = volumes.directoryOf(SERVER, SharedFolders.hostPathOf(folder));
            String serverPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl();
            String folderPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS,
                folder.get(SharedFolderModel.ID), HohenheimSlugs.Tab.SUMMARY).toUrl();

            // 1. A server whose data is there offers neither press, and its folder is not offered to be made again.
            assertThat(this.offered(serverPage)).as("step 1: neither on a healthy server")
                .doesNotContain("The data is on this disk", "This disk is new and empty");
            assertThat(this.offered(folderPage)).as("step 1: nor on its folder").doesNotContain("Make this folder again");

            // 2. The person moved the data to another disk: once an app was refused for it, both presses are there. The
            //    first says what starts, asks for no path, and the app runs again.
            service.stop(app);
            service.stop(films);
            FakeHostVolumes.FILE_SYSTEMS.put(root, "moved-to");
            assertThat(catchThrowable(() -> service.start(app, DeployTrigger.MANUAL))).as("step 2: refused")
                .hasMessageContaining("instance_place_away");
            assertThat(this.offered(serverPage)).as("step 2: THE ASSERTION, both offered")
                .contains("The data is on this disk", "This disk is new and empty");
            Locator dialog = this.asked("The data is on this disk");
            BoundedAssertions.assertThat(dialog).containsText("For a disk you moved or copied the data to.");
            BoundedAssertions.assertThat(dialog).containsText("Is the old disk only disconnected?");
            this.shoot("data-on-this-disk-en");
            this.confirm("The data is on this disk");
            page.waitForCondition(() -> identityOf(serverId).contains("moved-to"));
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 2: settled").isTrue();
            assertThat(List.of(service.liveStatus(app).running(), RestoreWaits.waiting().isEmpty()))
                .as("step 2: THE ASSERTION, it runs again and nothing waits").containsExactly(true, true);
            assertThat(this.offered(serverPage)).as("step 2: settled, both gone")
                .doesNotContain("The data is on this disk", "This disk is new and empty");

            // 2a. That night its backup goes to a storage elsewhere, sent there as it is written.
            Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
            storage.set(BackupTargetModel.NAME, "replaced-disk-elsewhere");
            storage.set(BackupTargetModel.KIND, SftpStorageKind.ID.toString());
            storage.set(BackupTargetModel.SETTINGS, Map.of("host", SftpTestServer.HOST, "folder",
                elsewhere.freshFolder("replaced-disk"), "user", SftpTestServer.USER, "sign_in",
                SftpStorageKind.SIGN_IN_PASSWORD, "password", SftpTestServer.PASSWORD, "host_key",
                elsewhere.hostKey()));
            Models.get(BackupTargetModel.class).save(storage);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.BACKUP_TARGET_ID, storage.get(BackupTargetModel.ID)).updateAll();
            byte[] kept = new byte[6 << 20];
            new Random(3).nextBytes(kept);
            Files.write(data.resolve("notes.db"), kept);
            new InstanceBackups().backupNow(app);

            // 3. The disk is replaced by an empty one, and whoever recovers it reads Dutch.
            service.stop(app);
            Path aside = Files.createTempDirectory("replaced-disk");
            Files.move(data, aside.resolve("data"));
            Files.move(shared, aside.resolve("films"));
            FakeHostVolumes.FILE_SYSTEMS.put(root, "new-disk");
            assertThat(catchThrowable(() -> service.start(app, DeployTrigger.MANUAL))).as("step 3: refused")
                .hasMessageContaining("instance_place_away");
            page.context().setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
            assertThat(this.offered(serverPage)).as("step 3: both in Dutch")
                .contains("De gegevens staan op deze schijf", "Deze schijf is nieuw en leeg");
            dialog = this.asked("De gegevens staan op deze schijf");
            BoundedAssertions.assertThat(dialog).containsText("Voor een schijf waarnaar u de gegevens hebt verplaatst");
            this.shoot("data-on-this-disk-nl");
            dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Annuleren")).click();
            BoundedAssertions.assertThat(page.locator(DIALOG)).hasCount(0);
            dialog = this.asked("Deze schijf is nieuw en leeg");
            BoundedAssertions.assertThat(dialog).containsText("Voor een vervangen schijf");
            BoundedAssertions.assertThat(dialog).containsText("elk blijft gestopt tot u haar back-up herstelt");
            this.shoot("new-disk-nl");
            this.confirm("Deze schijf is nieuw en leeg");
            page.waitForCondition(() -> identityOf(serverId).contains("new-disk"));
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 3: settled").isTrue();
            assertThat(List.of(service.liveStatus(app).running(), service.liveStatus(films).running(),
                    Files.exists(data), Files.exists(shared)))
                .as("step 3: THE ASSERTION, nothing started and no empty folder").containsOnly(false);
            assertThat(this.offered(serverPage)).as("step 3: settled, both gone")
                .doesNotContain("De gegevens staan op deze schijf", "Deze schijf is nieuw en leeg");

            // 3a. The app's backup restored as the guide says, from its Backups: a new app that runs on that night's data.
            page.context().setExtraHTTPHeaders(Map.of());
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, app,
                "backups").toUrl());
            waitForHydration();
            page.locator("[data-cms-row-menu-button] pl-button").first().click();
            page.locator("pl-dropdown-menu-item:visible:has-text('Restore into a new app')").first().click();
            BoundedAssertions.assertThat(page.locator(DIALOG)).containsText("Restore into a new app");
            this.confirm("Restore into a new app");
            Poll.until("step 3a: the new app is made and runs", Duration.ofSeconds(30), Duration.ofMillis(100),
                () -> restoredBeside(app, serverId) instanceof Integer made && service.liveStatus(made).running());
            int back = restoredBeside(app, serverId);
            assertThat(Files.readAllBytes(volumes.directoryOf(SERVER, InstanceVolumes.hostPathFor(back, "data"))
                .resolve("notes.db"))).as("step 3a: THE ASSERTION, that night's data, byte for byte").isEqualTo(kept);
            assertThat(List.of(Files.exists(data), service.liveStatus(app).running()))
                .as("step 3a: the first app stays held").containsOnly(false);
            page.context().setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));

            // 4. The shared folder is made again from its own page, empty, and that starts nothing.
            assertThat(this.offered(folderPage)).as("step 4: THE ASSERTION, offered in Dutch")
                .contains("Deze map opnieuw maken");
            dialog = this.asked("Deze map opnieuw maken");
            BoundedAssertions.assertThat(dialog).containsText("Het start niets: kopieer eerst de bestanden terug");
            this.shoot("make-folder-nl");
            dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Annuleren")).click();
            page.context().setExtraHTTPHeaders(Map.of());
            assertThat(this.offered(folderPage)).as("step 4: and in English").contains("Make this folder again");
            dialog = this.asked("Make this folder again");
            BoundedAssertions.assertThat(dialog).containsText("It starts nothing: copy the files back first");
            this.shoot("make-folder-en");
            this.confirm("Make this folder again");
            page.waitForCondition(() -> Files.isDirectory(shared));
            assertThat(service.liveStatus(films).running()).as("step 4: THE ASSERTION, nothing started").isFalse();
            service.start(films, DeployTrigger.MANUAL);
            assertThat(this.offered(folderPage)).as("step 4: once its app runs, not offered any more")
                .doesNotContain("Make this folder again");

            // 5. The new disk's press in English too, asked and not pressed.
            FakeHostVolumes.FILE_SYSTEMS.put(root, "another");
            assertThat(catchThrowable(() -> service.deploy(films, DeployTrigger.MANUAL))).as("step 5: refused")
                .hasMessageContaining("instance_place_away");
            this.offered(serverPage);
            dialog = this.asked("This disk is new and empty");
            BoundedAssertions.assertThat(dialog).containsText("For a replaced disk or a reinstalled server.");
            BoundedAssertions.assertThat(dialog).containsText("each stays stopped until you restore its backup");
            this.shoot("new-disk-en");
        } finally {
            page.context().setExtraHTTPHeaders(Map.of());
            FakeHostVolumes.uninstall();
        }
    }

    /** @return the app beside the two of this journey on its server, null while there is none */
    private static Integer restoredBeside(int app, int serverId) {
        Row made = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.HOST_ID.eq(serverId))
            .where(InstanceModel.ID.gt(app + 1)).first();
        return made == null ? null : made.get(InstanceModel.ID);
    }

    private static int app(String name, int serverId) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        app.set(InstanceModel.HOST_ID, serverId);
        app.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        Models.get(InstanceModel.class).save(app);
        return app.get(InstanceModel.ID);
    }

    private static String identityOf(int serverId) {
        return String.valueOf((Object) Models.get(StorageAreaModel.class).firstOf(serverId)
            .get(StorageAreaModel.DATA_IDENTITY));
    }

    /** @return what a record's page offers in its heading, the items of its menu among them, that menu left open */
    private List<String> offered(String recordPage) {
        navigateToApp(recordPage);
        waitForHydration();
        List<String> offered = new ArrayList<>(page.locator(TOOLBAR + " pl-button:visible").allInnerTexts());
        if (page.locator(MENU_BUTTON).count() > 0) {
            page.locator(MENU_BUTTON).click();
            page.locator(MENU).first().waitFor();
            offered.addAll(page.locator(MENU + " .cms-menu-action").allInnerTexts());
        }
        return offered.stream().map(String::strip).toList();
    }

    /** @return the dialog of a press on the page, in its heading or in its menu */
    private Locator asked(String press) {
        Locator.GetByTextOptions exact = new Locator.GetByTextOptions().setExact(true);
        Locator inline = page.locator(TOOLBAR + " pl-button:visible").getByText(press, exact);
        if (inline.count() > 0) {
            inline.first().click();
        } else {
            if (page.locator(MENU).count() == 0) {
                page.locator(MENU_BUTTON).click();
            }
            page.locator(MENU).getByText(press, exact).click();
        }
        Locator dialog = page.locator(DIALOG);
        BoundedAssertions.assertThat(dialog).containsText(press);
        return dialog;
    }

    private void confirm(String press) {
        page.locator(DIALOG).getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName(press).setExact(true))
            .click();
        BoundedAssertions.assertThat(page.locator(DIALOG)).hasCount(0);
    }

    private void shoot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")));
    }
}
