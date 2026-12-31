package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.HostPlaces;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.ServerZenitRuntime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import be.elevenways.hohenheim.HohenheimEndpoints;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static be.elevenways.hohenheim.test.ProxyTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Static site type through the real dispatcher: the autoindex-on default and the
 * empty-200 unconfigured-root response (both Node-ecstatic parity).
 */
class StaticSiteTypeTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static boolean initialized = false;
    private ProxyServer proxy;

    @BeforeAll
    static void initRuntime() throws Exception {
        if (initialized) return;
        initialized = true;
        HohenheimEndpoints.init();
    }

    @AfterEach
    void stopProxy() {
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
    }

    @Test
    void unconfiguredRootRespondsEmpty200() throws Exception {
        APP.renewDatabase();
        setupSiteWithDomain("hohenheim:static", "emptystatic.test", "exact", Map.of());

        proxy = startProxy();
        String response = rawRequest(httpPort(proxy), "emptystatic.test", "/");

        assertThat(response).contains("200");
        assertThat(response).doesNotContain("No root path configured");
        assertThat(response).doesNotContain("502");
    }

    @Test
    void autoindexIsOnByDefault() throws Exception {
        APP.renewDatabase();

        Path root = Files.createTempDirectory("hh-static-test");
        Files.writeString(root.resolve("hello.txt"), "hi");

        // No autoindex key at all: the default must show the listing.
        setupSiteWithDomain("hohenheim:static", "listing.test", "exact", Map.of(
            "root_path", root.toString()));

        proxy = startProxy();
        String response = rawRequest(httpPort(proxy), "listing.test", "/");

        assertThat(response).contains("200");
        assertThat(response).contains("hello.txt");
    }

    @Test
    void autoindexCanStillBeDisabled() throws Exception {
        APP.renewDatabase();

        Path root = Files.createTempDirectory("hh-static-test");
        Files.writeString(root.resolve("hello.txt"), "hi");

        setupSiteWithDomain("hohenheim:static", "nolisting.test", "exact", Map.of(
            "root_path", root.toString(),
            "autoindex", false));

        proxy = startProxy();
        String response = rawRequest(httpPort(proxy), "nolisting.test", "/");

        assertThat(response).doesNotContain("hello.txt");
    }

    @Test
    void indexFileStillWinsOverTheListing() throws Exception {
        APP.renewDatabase();

        Path root = Files.createTempDirectory("hh-static-test");
        Files.writeString(root.resolve("index.html"), "<h1>welcome</h1>");
        Files.writeString(root.resolve("secret.txt"), "x");

        setupSiteWithDomain("hohenheim:static", "indexed.test", "exact", Map.of(
            "root_path", root.toString()));

        proxy = startProxy();
        String response = rawRequest(httpPort(proxy), "indexed.test", "/");

        assertThat(response).contains("welcome");
        assertThat(response).doesNotContain("secret.txt");
    }

    /** A storage area that also holds Hohenheim's own folder: an app's folder is served, Hohenheim's never. */
    @Test
    void anAddressReachesNothingOfHohenheimItself() throws Exception {
        APP.renewDatabase();
        Path area = Files.createTempDirectory("hh-area").toRealPath();
        Path own = Files.createDirectories(area.resolve("hohenheim/settings"));
        Files.writeString(own.resolve("local.dry"), "the-master-keys");
        Path app = Files.createDirectories(area.resolve("app/public"));
        Files.writeString(app.resolve("local.dry"), "a file of the app");
        Path link = Files.createSymbolicLink(area.resolve("app/link"), own);

        // 1. The site was made before the rule, on Hohenheim's settings: what is stored is judged where it is served.
        setupSiteWithDomain("hohenheim:static", "own.test", "exact", Map.of("root_path", own.toString()));
        setupSiteWithDomain("hohenheim:static", "app.test", "exact", Map.of("root_path", app.toString()));
        HostPlaces.Machine scratch = HostPlaces.MACHINE.require();
        HostPlaces.MACHINE.install(new HostPlaces.Machine() {
            @Override
            public List<String> areas() {
                return List.of(area.toString());
            }

            @Override
            public List<Path> own() {
                return List.of(area.resolve("hohenheim"));
            }
        });
        try {
            proxy = startProxy();
            assertThat(rawRequest(httpPort(proxy), "own.test", "/local.dry")).as("step 1: Hohenheim's settings")
                .doesNotContain("the-master-keys").doesNotContain("200 OK");
            assertThat(rawRequest(httpPort(proxy), "app.test", "/local.dry")).as("step 1: a folder of the area")
                .contains("a file of the app");

            // A recovery archive holds the keyring too, wherever a storage left it.
            Files.writeString(app.resolve("control-plane-20261231-020000.zrec"), "the-master-keys");
            assertThat(rawRequest(httpPort(proxy), "app.test", "/control-plane-20261231-020000.zrec"))
                .as("step 1: an archive").contains("403").doesNotContain("the-master-keys");

            // 2. The served folder is swapped for a link into Hohenheim's: nothing is served through it.
            Files.move(app, area.resolve("app/before"));
            Files.createSymbolicLink(app, own);
            assertThat(rawRequest(httpPort(proxy), "app.test", "/local.dry")).as("step 2: a link made later")
                .contains("403").doesNotContain("the-master-keys");

            // 3. A new choice is refused on the setting: Hohenheim's folder, one holding it, a link to it, one outside
            //    every area. A site with an old choice can still be renamed.
            for (Path closed : List.of(own, area.resolve("hohenheim"), area, link, Path.of("/etc"))) {
                assertThatThrownBy(() -> setupSiteWithDomain("hohenheim:static", "new.test", "exact",
                    Map.of("root_path", closed.toString()))).as("step 3: %s", closed).isInstanceOf(Violations.class);
            }
            SiteModel sites = Models.get(SiteModel.class);
            Row old = sites.find().where(SiteModel.UPSTREAM_KIND.eq("hohenheim:static")).first();
            old.set(SiteModel.DESCRIPTION, "still changed");
            sites.save(old);

            // 4. A socket only Hohenheim's own rights open is no upstream; the engine's never is.
            Path socket = Files.createFile(own.resolveSibling("engine.sock"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-rw----")));
            assertThat(HostPlaces.socketRefusal(socket.toString())).as("step 4: group only").isNotNull();
            assertThat(HostPlaces.socketRefusal(DockerClient.DEFAULT_SOCKET)).as("step 4: the engine").isNotNull();
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-rw-rw-"));
            assertThat(HostPlaces.socketRefusal(socket.toString())).as("step 4: in a folder not everybody enters")
                .isNotNull();
            Files.setPosixFilePermissions(area, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.setPosixFilePermissions(socket.getParent(), PosixFilePermissions.fromString("rwxr-xr-x"));
            assertThat(HostPlaces.socketRefusal(socket.toString())).as("step 4: open to everybody").isNull();

            // 5. As this process really lies: its settings, keyring and data are closed, its web folder is not.
            HostPlaces.MACHINE.uninstall();
            for (Path closed : List.of(ServerZenitRuntime.SETTINGS_ROOT, Path.of("src"), Path.of("."))) {
                assertThat(HostPlaces.folderRefusal(closed.toString())).as("step 5: %s", closed).isNotNull();
            }
            assertThat(HostPlaces.folderRefusal("public/earl")).as("step 5: the web folder").isNull();

            assertThat(HostPlaces.MACHINE.require().own()).as("step 5: where a recovery archive is built")
                .contains(ControlPlaneBackups.stagingDirectory().toAbsolutePath().normalize());
        } finally {
            HostPlaces.MACHINE.install(scratch);
        }

        // 6. Nor does a device file an app is given show the whole machine.
        for (String whole : List.of("/dev/sda", "/dev/sda1", "/dev/nvme0n1p2", "/dev/mem", "/dev/dm-0", "/dev/vg0/root",
                "/dev/mapper/vg0-root", "/dev/cdrom", "/dev/disk/by-id/x", "/dev/bus/../sda")) {
            assertThat(InstanceDevices.invalidFile(whole)).as("step 6: %s", whole).isNotNull();
        }
        for (String one : List.of("/dev/ttyUSB0", "/dev/net/tun", "/dev/dri/renderD128", "/dev/kfd",
                "/dev/serial/by-id/x", "/dev/video0", "/dev/kvm")) {
            assertThat(InstanceDevices.invalidFile(one)).as("step 6: %s", one).isNull();
        }
    }
}
