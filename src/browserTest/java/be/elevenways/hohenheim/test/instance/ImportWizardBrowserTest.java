package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.GuestNameServerChoice;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The machine wizard importing a Proxmox backup in a real browser (board FO162 screen 5): its Where and Settings steps
 * as before, then the name server step the server draws from those answers once the file is read, walked only then.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ImportWizardBrowserTest extends HohenheimTestBase {

    private static final String NEXT = "pl-stepper-nav pl-button[data-stepper-next]";
    private static final String FINISH = "pl-button[data-zf-wizard-finish]";
    private static final Path OUT = Paths.get("build", "import-wizard-screens");

    @Test
    void theNameServerStepIsDrawnFromTheBackupOnceItsFileIsRead() throws Exception {
        String host = "iwb-host";
        int hostId = HostFixtures.admittedIncusHost(host);
        try (FakeIncusSocket socket = FakeIncusSocket.start()) {
            Path area = Files.createTempDirectory("iwb-area").toRealPath();
            Row server = Models.get(HostModel.class).findById(hostId);
            server.set(HostModel.MODE, HostModel.MODE_LOCAL);
            server.set(HostModel.INCUS_URL, socket.url());
            server.set(HostModel.LAN_PARENT, "br0");
            Models.get(HostModel.class).save(server);
            socket.daemon.networkStore.put("br0", Map.of("name", "br0", "type", "bridge", "managed", false));
            socket.daemon.networkStates.put("br0", "up");
            HostFixtures.plantArea(hostId, "imports", area.toString(), HostFixtures.btrfs());
            Path backup = HostFixtures.vzdump(area.resolve("web.tar.gz"), "./etc/vzdump/pct.conf",
                "arch: amd64\nmemory: 256\nnameserver: 192.0.2.53\n");
            // The server's local network, kept for it at its admission: its router known, names answered on it.
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.SERVER_ID.eq(hostId))
                .assign(LocalNetworkModel.GATEWAY, "192.0.2.1").assign(LocalNetworkModel.RANGE, "192.0.2.0/24")
                .assign(LocalNetworkModel.NAMES_ON, true).assign(LocalNetworkModel.ADDRESS, "192.0.2.10").updateAll();

            // 1. The machine wizard opens on Where; it walks Where and Settings, the name server step passed over.
            page.setViewportSize(1500, 1000);
            navigateToApp("/admin/" + HohenheimSlugs.PUT_ONLINE + "?workload=hohenheim:system_container");
            waitForHydration();
            assertThat(page.locator("pl-stepper-indicator").getAttribute("total-steps")).as("step 1: two steps")
                .isEqualTo("2");
            assertThat(page.locator("pl-field[data-path='name_server']").count()).as("step 1: the third draws nothing")
                .isZero();

            // 2. Where: the name and the server. Settings: the backup on that server, the guest on its local network.
            page.locator("pl-field[data-path='name'] input").fill("web");
            chooseOption("hostId", String.valueOf(hostId));
            shoot("1-where");
            page.locator(NEXT).click();
            page.waitForCondition(() -> shown("settings"));
            page.locator("pl-field[data-path='settings.image'] input").fill(backup.toString());
            chooseOption("settings.image_origin", "imported");
            page.click("pl-fieldset[data-path='settings'] pl-card[data-section='network'] pl-collapsible-trigger");
            waitForReactiveIdle();
            chooseOption("settings.network_mode", "local_network");
            shoot("2-settings");

            // 3. Finish on Settings: the server reads the backup and draws the name server step, which the wizard now
            //    walks as its third, named in the indicator, led by what the guest asks and offering this server, the
            //    router and Leave it (chosen), each with its address; opened for the first time, it shows no refusal.
            page.locator(FINISH).click();
            page.waitForCondition(() -> shown("name_server"));
            waitForReactiveIdle();
            shoot("3-name-server");
            assertThat(page.locator("pl-stepper-indicator").getAttribute("total-steps")).as("step 3: THE ASSERTION,"
                + " a third step").isEqualTo("3");
            assertThat(page.locator("pl-stepper-indicator li .name").allInnerTexts()).as("step 3: named in order")
                .containsExactly("What", "Where", "Options", "Name server", "Going live");
            String drawn = page.locator(step("name_server")).innerText();
            assertThat(drawn).as("step 3: its lead and its cards in words")
                .contains("web asks 192.0.2.53 for names, set in the guest itself.")
                .contains(host).contains("192.0.2.10. It answers names on the local network.")
                .contains("The router").contains("192.0.2.1. Sites on " + host)
                .contains("Leave it").contains("The guest keeps 192.0.2.53")
                .doesNotContain("Look at this step").doesNotContain("Skipped");
            assertThat(page.locator(step("name_server")).getAttribute("error")).as("step 3: not marked refused")
                .isNull();
            assertThat(page.locator("pl-field[data-path='name_server']").getAttribute("invalid"))
                .as("step 3: its control not marked refused").isNull();
            assertThat(page.locator("pl-choice-card[data-value='leave'] button").getAttribute("aria-checked"))
                .as("step 3: Leave it chosen by default").isEqualTo("true");
            assertThat(page.locator("pl-stepper-nav pl-button[data-stepper-prev] button").isEnabled())
                .as("step 3: Previous goes back to Settings").isTrue();

            // 4. The router chosen and finished: the machine is made with that choice in its settings, which the
            //    import writes into the guest before its first start.
            page.locator("pl-choice-card[data-value='router'] button").click();
            page.locator(FINISH).click();
            page.waitForURL(url -> url.contains("/run/"));
            Row made = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("web")).first();
            assertThat(made).as("step 4: made").isNotNull();
            assertThat(InstanceModel.settingsOf(made).get(GuestNameServerChoice.SETTING))
                .as("step 4: THE ASSERTION, the router written as its name server choice").isEqualTo("router");
        }
    }

    private static String step(String id) {
        return "pl-stepper-step[data-zf-step='" + id + "']";
    }

    private boolean shown(String id) {
        return page.locator(step(id) + " > [role='group']").isVisible();
    }

    private void shoot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(name + "-1500.png")).setFullPage(true));
    }
}
