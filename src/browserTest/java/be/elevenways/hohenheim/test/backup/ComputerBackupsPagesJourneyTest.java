package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.NotificationInboxOwners;
import be.elevenways.hohenheim.model.BackupConnectLinkModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.hohenheim.server.backup.computers.ComputerConnectLinks;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.SshKeyModel;
import be.elevenways.zenit.common.security.AccessContext;
import java.util.UUID;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.ComputerPresence;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupPlaceCopyModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.borg.BorgAhead;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.model.Models;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import be.elevenways.zenit.server.setting.ServerSettings;
import java.util.regex.Matcher;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpResponse;
import java.net.http.HttpRequest;
import java.net.http.HttpClient;
import java.net.URLEncoder;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    /** The key the computer that got the line makes itself. */
    private static final String COMPUTERS_KEY =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAID0ptQplJiY/Yl91KFMKxVFT078/niMzkJBoGwz9Nty7 pasted";
    private static final String OTHER_KEY =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHzlvi/wnoGhAUqCXAVwaPqIQR7bpDx1Dapg1AFCStsE replacement";

    /** The key of a computer that only gets files back. */
    private static final String FILES_KEY =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDXvXPQMPeNEUlOxybAhYTXJvtydiyLWSAjzjNoP+4v2 files";

    @Test
    void aServerTakesBackupsAPlaceIsMadeAndItsComputerConnected() throws Exception {
        Integer portBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.PORT);
        String bindBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.BIND_ADDRESS);
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, probe.getLocalPort());
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, "127.0.0.1");
        String urlBefore = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, APP.baseUrl());
        HostFixtures.admitLocal();
        FakeHostVolumes.install();
        // An image of this process alone that no server has, so the switch has something to prepare.
        try (BorgImage.Replacement absent = BorgImage.replaceReferenceForTesting("hohenheim-borg-pages:none")) {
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
            // Borg is made ready there at once, not when the first computer comes. No build is let run here, so the card
            // says that it could not be; ComputerBackupsLiveTest has a server where it is there.
            Row taking = HohenheimSftp.localServer();
            Poll.until("the first try to make Borg ready", Duration.ofSeconds(10), () -> BorgAhead.words(taking) != null
                && BorgAhead.words(taking).toString().contains("server_not_prepared"));
            this.open(serverPage);
            assertThat(page.locator("[data-server-backups-borg]").textContent()).as("step 1: what the card says of it")
                .contains("Borg could not be made ready here", "tries again in a few hours");
            this.shoot("server", page.locator("[data-server-backups]"));

            // 2. The form: the computer, how often it is on, how much, where it is kept, who sees it, the passphrase.
            this.open(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.PUT_ONLINE).toUrl()
                + "?workload=" + ComputerBackupsKind.ID);
            assertThat(page.locator("[data-hh-put-online]").textContent()).as("step 2: what the form asks and says")
                .contains("Often off, like a laptop", "Usually on, like a server", "Kept on", "free.", "Seen by",
                    "never a file", "with a passphrase", "Connect the computer", "The home folder of whoever runs the line",
                    "The whole computer", "These folders");
            this.shoot("form", null);
            page.getByLabel(Pattern.compile("^Name of the computer")).fill("Jelle's ThinkPad");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Continue")).click();

            // 3. Its own page at once, no run between: the card that connects it, and nothing else yet. What runs nothing
            //    has no console, backups of its own, move, start or stop; its settings are one button in its heading.
            page.locator("[data-computer-connect]").waitFor(new Locator.WaitForOptions().setTimeout(20_000));
            Row place = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("Jelle's ThinkPad")).first();
            assertThat(InstanceModel.settingsOf(place)).as("step 3: a laptop, 250 GB")
                .containsEntry("presence", "often_off").containsEntry("size_limit_gb", 250);
            assertThat(page.locator("[data-computer-backups]").count()).as("step 3: nothing arrived to tell of").isZero();
            assertThat(page.locator("[data-cms-record-tabs]").first().textContent()).as("step 3: its tabs")
                .contains("Overview", "History", "Access")
                .doesNotContain("Console", "Backups", "Migrate", "Configuration", "Volumes", "Stats", "databases");
            String heading = page.locator("main").textContent();
            assertThat(heading).as("step 3: what its heading says").contains("not connected yet")
                .doesNotContain("Running");
            for (String verb : new String[] {"Start", "Stop", "Restart", "Open it"}) {
                assertThat(page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(verb).setExact(true))
                    .count()).as("step 3: no %s", verb).isZero();
            }

            // 3b. The line stands there at once; what happens on the computer is told as it happens, nobody touching
            //     the page.
            String line = page.locator("[data-computer-line]").textContent();
            assertThat(line).as("step 3b: what to paste").contains("curl -fsS " + APP.baseUrl() + "/connect/", "| sh");
            assertThat(page.locator("[data-computer-steps]").textContent()).as("step 3b")
                .contains("Line made", "Waiting for the computer").doesNotContain("opened");
            this.shoot("connect", null);
            HttpClient http = HttpClient.newHttpClient();
            Matcher address = Pattern.compile("(https?://\\S+/connect)/(\\S+) ").matcher(line);
            assertThat(address.find()).as("step 3b: " + line).isTrue();
            String script = opened(http, address);
            page.locator("[data-computer-steps]").getByText("Line opened on the computer").waitFor();
            assertThat(page.locator("[data-computer-line]").count()).as("step 3b: used, so gone").isZero();
            assertThat(script).as("step 3b: a value ends no quotes").contains("NAME='Jelle'\\''s ThinkPad'");
            giveKey(http, address, script, COMPUTERS_KEY, "step 3b");
            page.locator("[data-computer-steps]").getByText("Key received").waitFor();
            this.shoot("connect-steps", null);

            // 3c. Somebody who runs Borg himself pastes the key instead.
            this.open(URI.create(page.url()).getPath() + "?connect=1");
            page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("I already use Borg")).click();
            this.shoot("connect-own", null);
            page.locator("[data-computer-connect] textarea").fill(KEY + " jelle@thinkpad");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add the key")).click();
            page.locator("[data-computer-key]").waitFor();
            assertThat(page.locator("[data-computer-connect]").count()).as("step 3: connected, so not asked").isZero();

            // 4. What arrived; nine days without another, and the page says so.
            int placeId = place.get(InstanceModel.ID);
            Row arrived = Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(placeId))
                .first();
            arrived.set(BackupPlaceModel.HELD_BYTES, 61_300_000_000L);
            arrived.set(BackupPlaceModel.LAST_BACKUP_AT, Now.instant().minus(Duration.ofDays(9)));
            Models.get(BackupPlaceModel.class).save(arrived);
            Row connection = Models.get(BackupConnectionModel.class).createEmptyRow();
            connection.set(BackupConnectionModel.INSTANCE_ID, placeId);
            connection.set(BackupConnectionModel.OUTCOME, BackupConnectionModel.Outcome.SERVED.token());
            connection.set(BackupConnectionModel.ADDRESS, "81.82.10.44");
            connection.set(BackupConnectionModel.BEGAN_AT, Now.instant().minus(Duration.ofDays(9).plusMinutes(26)));
            connection.set(BackupConnectionModel.ENDED_AT, Now.instant().minus(Duration.ofDays(9)));
            connection.set(BackupConnectionModel.EXIT_CODE, 0);
            connection.set(BackupConnectionModel.HELD_BYTES, 61_300_000_000L);
            connection.set(BackupConnectionModel.ADDED_BYTES, 61_300_000_000L);
            connection.set(BackupConnectionModel.TOLD, BackupConnectionModel.Told.FINISHED.token());
            connection.set(BackupConnectionModel.TOLD_FILES, 48_213L);
            Models.get(BackupConnectionModel.class).save(connection);
            String placePage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, placeId,
                RecordOverview.SLUG).toUrl();
            this.open(placePage);
            assertThat(page.locator("[data-computer-backups-silent]").textContent()).as("step 4: silent for too long")
                .contains("No backup for 9 days");
            assertThat(page.locator("main").textContent()).as("step 4: connected").doesNotContain("not connected yet");
            this.shoot("page", null);

            // 4a. What Hohenheim keeps watch of, and what can be done about it, in words and in the two dialogs.
            this.careOf(placeId, placePage, "en");

            // 4d. Silent for too long, its people are told once: who connected it, and who manages the project it is in.
            //     Nobody else hears of it, an administrator who has nothing to do with it neither.
            this.toldOf(placeId);

            // 4b. The server's card counts it, and "Show them" opens the computers of this server alone.
            this.open(serverPage);
            assertThat(page.locator("[data-server-backups]").textContent()).as("step 4b").contains("1 computer,");
            this.shoot("server-holds", page.locator("[data-server-backups]"));
            page.locator("[data-server-backups-list]").click();
            page.waitForURL(url -> url.contains("/apps?"));
            page.locator("main").getByText("Backups of a computer").last().waitFor();
            assertThat(page.locator("main a[href*='/admin/instances/']").allTextContents())
                .as("step 4b: the computers, no other app").isNotEmpty()
                .allSatisfy(name -> assertThat(name).contains("Jelle's ThinkPad"));
            // What the kind says of each is a column there, and nowhere else; it has no address of its own to show.
            assertThat(page.locator("main pl-table-header").textContent()).as("step 4b: its columns")
                .contains("Last backup", "Size").doesNotContain("Address");
            assertThat(page.locator("main pl-table-body").textContent()).as("step 4b: what they say")
                .contains("61.3 GB of 250 GB").contains(Now.instant().minus(Duration.ofDays(9)).toString().substring(0, 8));
            this.shoot("list", null);
            this.open(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.APPS).toUrl());
            assertThat(page.locator("main pl-table-header").textContent()).as("step 4b: every app, its own columns alone")
                .contains("Address").doesNotContain("Last backup");

            // 4c. The same pages for a Dutch reader.
            page.setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
            this.careOf(placeId, placePage, "nl");
            this.open(placePage);
            assertThat(page.locator("main").textContent()).as("step 4c").contains("Laatste back-up",
                "Verloren of gestolen");
            this.shoot("page-nl", null);
            this.open(placePage + "?connect=1");
            this.shoot("connect-nl", null);
            this.open(serverPage);
            this.shoot("server-nl", page.locator("[data-server-backups]"));
            this.open(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.PUT_ONLINE).toUrl()
                + "?workload=" + ComputerBackupsKind.ID);
            this.shoot("form-nl", null);
            page.setExtraHTTPHeaders(Map.of());
            this.open(placePage);

            // 5. Lost or stolen, from the card of its key: asked once, then a computer can be connected again.
            page.locator("[data-computer-backups] pl-card-footer").getByRole(AriaRole.BUTTON,
                new Locator.GetByRoleOptions().setName("Lost or stolen")).click();
            page.getByRole(AriaRole.ALERTDIALOG).or(page.getByRole(AriaRole.DIALOG)).getByRole(AriaRole.BUTTON,
                new Locator.GetByRoleOptions().setName("Lost or stolen")).click();
            page.locator("[data-computer-connect]").waitFor();
            assertThat(ComputerBackups.keyOf(placeId)).as("step 5: no key opens it").isNull();

            // 6. An assistant gives the computer that replaces it its key, and ends it, by one tool.
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = String.valueOf((Object) RecordCodes.code(InstanceModel.MODEL_ID, String.valueOf(placeId),
                TenantConduits.operator()));
            McpHttpSession.Answer given = admin.call("app_computer_key_set", Map.of("code", code, "public_key",
                OTHER_KEY));
            assertThat(given.error()).as("step 6: " + given.text()).isFalse();
            assertThat(ComputerBackups.keyOf(placeId)).as("step 6: it opens the place").isNotNull();
            McpHttpSession.Answer ended = admin.call("app_computer_key_set", Map.of("code", code, "remove", true));
            assertThat(ended.error()).as("step 6: " + ended.text()).isFalse();
            assertThat(ComputerBackups.keyOf(placeId)).as("step 6: ended").isNull();

            // 6b. A key that only gets files back opens it too, and the page names it instead of saying that none does.
            Matcher files = Pattern.compile("(https?://\\S+/connect)/(\\S+) ").matcher(ComputerConnectLinks.make(
                Models.get(InstanceModel.class).findById(placeId), TenantConduits.operatorUser().get(UserModel.ID), true));
            assertThat(files.find()).as("step 6b: a line for files alone").isTrue();
            giveKey(http, files, opened(http, files), FILES_KEY, "step 6b");
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 6b: which key opens it")
                .contains("No computer backs up here: connect it. A key that only gets files back opens this place until")
                .doesNotContain("No key opens this place yet");

            McpHttpSession.Answer pasted = admin.call("app_computer_line_make", Map.of("code", code));
            assertThat(pasted.text()).as("step 6: a line to paste").contains("curl -fsS " + APP.baseUrl() + "/connect/");

            // 7. The same tools make a place, open, and read it as its page shows it: nothing of an app with a workload.
            // Its pages looked at the real machine meanwhile, which neither measures memory nor has such storage here.
            HostFixtures.makeLocalPlaceable(4096);
            HostFixtures.giveLocalVolumeQuota();
            McpHttpSession.Answer made = admin.call("app_computer_backups_set", Map.of("name", "Attic server",
                "size_limit_gb", 40, "presence", ComputerPresence.USUALLY_ON.token()));
            assertThat(made.error()).as("step 7: " + made.text()).isFalse();
            Row attic = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("Attic server")).first();
            assertThat(attic.get(InstanceModel.STATUS)).as("step 7: opened with it")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            String read = admin.call("read", Map.of("codes", List.of(String.valueOf((Object) RecordCodes.code(
                InstanceModel.MODEL_ID, String.valueOf((Object) attic.get(InstanceModel.ID)),
                TenantConduits.operator()))))).text();
            assertThat(read).as("step 7: its state").contains("size: Nothing arrived yet, of 40 GB at most",
                "computer key: No key opens this place yet", "address for borg: ssh://backup@", "in GB): 40",
                "presence (This computer is): usually_on").doesNotContain("variables:", "files:", "stops by:", "backups due:");
        } finally {
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, urlBefore);
            FakeHostVolumes.uninstall();
            Row server = HohenheimSftp.localServer();
            server.set(HostModel.TAKES_BACKUPS, false);
            Models.get(HostModel.class).save(server);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, portBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, bindBefore);
        }
    }

    /** @return the script a line answers with, the line spent */
    private static String opened(HttpClient http, Matcher line) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(line.group(1) + "/" + line.group(2))).build(),
            HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Hands the key of a computer over with the claim its script holds, as the script does. */
    private static void giveKey(HttpClient http, Matcher line, String script, String key, String step) throws Exception {
        Matcher claim = Pattern.compile("(?m)^CLAIM='([^']+)'$").matcher(script);
        assertThat(claim.find()).as(step + ": the script holds a claim").isTrue();
        assertThat(http.send(HttpRequest.newBuilder(URI.create(line.group(1)))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("claim=" + claim.group(1) + "&public_key="
                + URLEncoder.encode(key, StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString())
            .statusCode()).as(step + ": the key is taken").isEqualTo(200);
    }

    /** Walks the page of a place that is nearly full, then full, of which most was removed, then put back. */
    private void careOf(int placeId, @NonNull String placePage, @NonNull String language) {
        boolean english = language.equals("en");
        BackupPlaceCopyModel copies = Models.get(BackupPlaceCopyModel.class);
        Row copy = copies.createEmptyRow();
        copy.set(BackupPlaceCopyModel.INSTANCE_ID, placeId);
        copy.set(BackupPlaceCopyModel.TAKEN_AT, Now.instant().minus(Duration.ofDays(9)));
        copy.set(BackupPlaceCopyModel.HELD_BYTES, 61_300_000_000L);
        copy.set(BackupPlaceCopyModel.FREED_BYTES, 6_200_000_000L);
        copies.save(copy);
        Row known = Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(placeId)).first();
        Long held = known.get(BackupPlaceModel.HELD_BYTES);
        String repository = known.get(BackupPlaceModel.REPOSITORY_ID);
        known.set(BackupPlaceModel.REPOSITORY_ID, "ab".repeat(32));
        known.set(BackupPlaceModel.HELD_BYTES, 249_000_000_000L);
        known.set(BackupPlaceModel.CHECKED_AT, Now.instant().minus(Duration.ofDays(3)));
        known.set(BackupPlaceModel.OPENED_AT, Now.instant().minus(Duration.ofDays(20)));
        Models.get(BackupPlaceModel.class).save(known);
        this.open(placePage);
        assertThat(page.locator("[data-computer-full]").textContent()).as("step 4a: full")
            .contains(english ? "Full: new backups are refused" : "Vol: nieuwe back-ups worden geweigerd");
        assertThat(page.locator("[data-computer-held-back]").textContent()).as("step 4a").contains("6.2 GB".replace('.', english ? '.' : ','));
        this.shoot("care-full-" + language, null);

        Locator back = page.locator("main pl-page-header").getByText(english ? "Get files back" : "Bestanden terughalen");
        back.click();
        Locator dialog = page.locator("[role=dialog]:visible").first();
        dialog.getByText("hohenheim-backup restore").first().waitFor();
        this.shoot("care-restore-itself-" + language, dialog);
        dialog.getByText(english ? "On another computer" : "Op een andere computer").first().click();
        dialog.locator("[data-computer-files-line]").waitFor();
        this.shoot("care-restore-other-" + language, dialog);
        // The press makes the line, and the dialog comes back with it.
        dialog.locator("[data-computer-files-line]").getByRole(AriaRole.BUTTON).click();
        page.locator("[data-computer-other-line] [data-computer-line]").waitFor();
        assertThat(page.locator("[data-computer-other-line] [data-computer-line]").textContent())
            .as("step 4a: the line for another computer").contains("/connect/", "| sh");
        this.shoot("care-restore-line-" + language, dialog);
        // Closed, the same press in the heading opens it again, at the computer itself.
        page.keyboard().press("Escape");
        page.waitForCondition(() -> page.locator("[role=dialog]:visible").count() == 0);
        back.click();
        page.locator("[role=dialog]:visible").getByText("hohenheim-backup list").first().waitFor();
        page.keyboard().press("Escape");
        Models.get(BackupConnectLinkModel.class).find().where(BackupConnectLinkModel.INSTANCE_ID.eq(placeId)).delete();

        known.set(BackupPlaceModel.HELD_BYTES, 25_000_000_000L);
        known.set(BackupPlaceModel.REMOVED_AT, Now.instant().minus(Duration.ofHours(2)));
        known.set(BackupPlaceModel.REMOVED_BYTES, 118_000_000_000L);
        known.set(BackupPlaceModel.REMOVED_OF, 143_000_000_000L);
        known.set(BackupPlaceModel.REMOVED_FROM, "185.220.101.4");
        Models.get(BackupPlaceModel.class).save(known);
        this.open(placePage);
        assertThat(page.locator("[data-computer-removed]").textContent()).as("step 4a: a removal")
            .contains("185.220.101.4").contains(english ? "removed 118" : "verwijderde 118")
            .contains(english ? "Nothing is gone" : "Er is niets weg");
        this.shoot("care-removed-" + language, null);
        page.locator("[data-computer-put-back]").first().click();
        page.locator("[data-computer-put-back-now]").waitFor();
        this.shoot("care-put-back-" + language, page.locator("[role=dialog]:visible").first());

        // A backup the computer made after that copy, moments before the removal, is in no copy: so something is gone.
        BackupConnectionModel connections = Models.get(BackupConnectionModel.class);
        Row moments = connections.createEmptyRow();
        moments.set(BackupConnectionModel.INSTANCE_ID, placeId);
        moments.set(BackupConnectionModel.OUTCOME, BackupConnectionModel.Outcome.SERVED.token());
        moments.set(BackupConnectionModel.ADDRESS, "81.82.10.44");
        moments.set(BackupConnectionModel.BEGAN_AT, Now.instant().minus(Duration.ofHours(2).plusMinutes(5)));
        moments.set(BackupConnectionModel.ENDED_AT, Now.instant().minus(Duration.ofHours(2).plusSeconds(40)));
        connections.save(moments);
        this.open(placePage);
        assertThat(page.locator("[data-computer-removed]").textContent()).as("step 4a: a backup no copy holds")
            .contains(english ? "what was backed up after that is not in it" : "wat daarna werd opgeslagen, zit daar niet in")
            .doesNotContain(english ? "Nothing is gone" : "Er is niets weg");
        connections.delete(moments);

        for (DateTimeField at : List.of(BackupPlaceModel.REMOVED_AT, BackupPlaceModel.CHECKED_AT,
                BackupPlaceModel.OPENED_AT)) {
            known.set(at, null);
        }
        known.set(BackupPlaceModel.REPOSITORY_ID, repository);
        known.set(BackupPlaceModel.HELD_BYTES, held);
        Models.get(BackupPlaceModel.class).save(known);
        copies.delete(copy);
        this.open(placePage);
    }

    /** Tells the people of a place in a project that its computer is silent, and shows it on both dashboards. */
    private void toldOf(int placeId) {
        UUID manager = ApiSupport.user("manager@backups.test", "Manager of the project");
        UUID stranger = ApiSupport.user("stranger@backups.test", "Manager of another project");
        UUID administrator = ApiSupport.user("admin@backups.test", "Another administrator");
        TenantConduits.grantOperator(administrator);
        Row project = Models.get(ProjectModel.class).findById(ApiSupport.project("Laptops"));
        Row other = Models.get(ProjectModel.class).findById(ApiSupport.project("Elsewhere"));
        ProjectPeople.setRole(TenantConduits.operator(), project, new SubjectTag(GrantSubjectType.USER, manager),
            ProjectRoles.MANAGER, List.of());
        ProjectPeople.setRole(TenantConduits.operator(), other, new SubjectTag(GrantSubjectType.USER, stranger),
            ProjectRoles.MANAGER, List.of());
        Projects.adoptRecord(project, InstanceModel.MODEL_ID, placeId);
        ComputerCare.tellSilence(Now.instant());
        ComputerCare.tellSilence(Now.instant());
        UUID connected = Objects.requireNonNull(ComputerBackups.keyOf(placeId)).get(SshKeyModel.USER_ID);
        String about = NotificationEvents.COMPUTER_SILENT.token() + ":" + Alerts.about(InstanceModel.MODEL_ID, placeId);
        Poll.until("its people were told", Duration.ofSeconds(10), () -> Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.REPEAT_KEY.eq(about)).count() >= 2);
        List<Row> told = Models.get(NotificationInboxModel.class).find().where(NotificationInboxModel.REPEAT_KEY.eq(about))
            .all();
        assertThat(told).as("step 4d: who heard it, once each").extracting(item -> item.get(NotificationInboxModel.RECIPIENT))
            .containsExactlyInAnyOrder(NotificationInboxOwners.userKey(connected), NotificationInboxOwners.userKey(manager));
        assertThat(ComputerCare.isTold(AccessContext.detached(new UserPrincipal(manager, "manager")), placeId))
            .as("step 4d: his dashboard says it").isTrue();
        assertThat(ComputerCare.isTold(AccessContext.detached(new UserPrincipal(stranger, "stranger")), placeId))
            .as("step 4d: nobody else's does").isFalse();

        Row known = Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(placeId)).first();
        known.set(BackupPlaceModel.FULL_TOLD, ComputerCare.Fullness.FULL.token());
        known.set(BackupPlaceModel.DAMAGED_AT, Now.instant());
        Models.get(BackupPlaceModel.class).save(known);
        for (String panel : List.of(HohenheimSlugs.ADMIN, HohenheimSlugs.MANAGE)) {
            this.open(CmsRoutes.list(panel, HohenheimSlugs.DASHBOARD).toUrl());
            assertThat(page.locator("main").textContent()).as("step 4d: needs attention on /%s", panel)
                .contains("Jelle's ThinkPad: no backup for 9 days", "Jelle's ThinkPad: its place for backups is full",
                    "Damage found in the backups of Jelle's ThinkPad").doesNotContain("no schedule backs up");
            this.shoot("attention-" + panel, null);
        }
        page.setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
        this.open(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.DASHBOARD).toUrl());
        this.shoot("attention-nl", null);
        page.setExtraHTTPHeaders(Map.of());
        for (Field<?, ?> field : List.of(BackupPlaceModel.FULL_TOLD, BackupPlaceModel.DAMAGED_AT,
                BackupPlaceModel.SILENT_TOLD_AT)) {
            known.set(field, null);
        }
        Models.get(BackupPlaceModel.class).save(known);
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
            assertThat(((Number) page.evaluate("() => [...document.querySelectorAll("
                + "'[data-computer-backups] :is(pl-table-head, pl-table-cell, pl-button)')]"
                // A stacked table keeps its head for a screen reader alone.
                + ".filter(part => !(innerWidth < 768 && part.matches('pl-table-head'))).filter(part => "
                + "part.getBoundingClientRect().right > part.closest('pl-card').getBoundingClientRect().right - 1)"
                + ".length")).intValue()).as("%s at %s px: nothing past its card", name, width).isZero();
            Path file = SHOTS.resolve(name + "-" + width + ".png");
            if (part != null) {
                part.screenshot(new Locator.ScreenshotOptions().setPath(file));
            } else {
                page.screenshot(new Page.ScreenshotOptions().setPath(file).setFullPage(true));
            }
        }
    }
}
