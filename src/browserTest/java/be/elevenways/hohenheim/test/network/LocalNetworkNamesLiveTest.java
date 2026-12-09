package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.GuestNameServerChoice;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.cms.LocalNetworkParts;
import be.elevenways.hohenheim.server.cms.PutOnline;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.GuestNameServerSupport;
import be.elevenways.hohenheim.server.runtime.GuestResolver;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A local network on the REAL machine this runs on: its range, address and router read from the kernel through its
 * {@code lan_parent}, names switched on, and a second machine of that network (the live host) asking the listener
 * for an added name and for a name of the world, which the real router answers through it.
 *
 * AIDEV-NOTE: the listener holds an unprivileged port (53 needs privilege this JVM lacks), and the asking machine runs
 * a few lines of its own python3 over the live host's ssh lane, as it has no dig: nothing on it is written or kept.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: the real network of this machine and a second machine on it; runs only when asked for by class
class LocalNetworkNamesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Asks one question over UDP and prints the rcode and every A answer. */
    private static final String ASK = String.join("\n",
        "import socket, struct, sys",
        "server, port, name = sys.argv[1], int(sys.argv[2]), sys.argv[3]",
        "q = struct.pack('>HHHHHH', 0x4e31, 0x0100, 1, 0, 0, 0)",
        "q += b''.join(bytes([len(p)]) + p.encode() for p in name.split('.')) + b'\\0' + struct.pack('>HH', 1, 1)",
        "s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(5)",
        "s.sendto(q, (server, port)); r = s.recv(4096)",
        "def skip(i):",
        "    while r[i] != 0 and r[i] & 0xc0 != 0xc0: i += r[i] + 1",
        "    return i + 1 if r[i] == 0 else i + 2",
        "rcode = r[3] & 15; count = struct.unpack('>H', r[6:8])[0]; i = len(q); out = []",
        "for _ in range(count):",
        "    i = skip(i); t, c, ttl, l = struct.unpack('>HHIH', r[i:i + 10]); i += 10",
        "    out += ['.'.join(str(b) for b in r[i:i + 4])] if t == 1 else []; i += l",
        "print(rcode, ' '.join(out))",
        "");

    @Test
    void aSecondMachineOfTheNetworkAsksItsNamesHere() throws Exception {
        LiveIncusHost daystrom = LiveIncusHost.requireSshLane();
        Integer savedPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
        int[] serverId = {0};
        try {
            int port;
            try (DatagramSocket probe = new DatagramSocket(new InetSocketAddress("0.0.0.0", 0))) {
                port = probe.getLocalPort();
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, port);
            String uplink = HostShell.local().run("ip -4 route show default").text().split("\\s+dev\\s+")[1]
                .split("\\s+")[0];
            Row[] network = new Row[1];
            Db.run(APP.database(), () -> {
                serverId[0] = HostFixtures.admittedIncusHost("live-n1-lan");
                Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId[0]));
                server.set(HostModel.LAN_PARENT, uplink);
                Models.get(HostModel.class).save(server);
                LocalNetworks.keep();
                // Names off, the task reads nothing: the page's read on demand is what reads it.
                network[0] = LocalNetworks.readOnDemand(Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                    .findOfServer(serverId[0])), LocalNetworks.READ_STANDS);
            });

            // 1. Read from the kernel through the lan_parent: the range, this machine's address and the router.
            Row read = Objects.requireNonNull(network[0], "step 1: the record appears");
            String address = read.get(LocalNetworkModel.ADDRESS);
            String gateway = read.get(LocalNetworkModel.GATEWAY);
            System.out.println("=== step 1: " + uplink + " " + read.get(LocalNetworkModel.RANGE) + " at " + address
                + " way out " + gateway);
            assertThat(address).as("step 1: this machine's address on it").isNotNull();
            assertThat(gateway).as("step 1: the router").isNotNull();
            assertThat((Boolean) read.get(LocalNetworkModel.NAMES_ON)).as("step 1: off").isFalse();
            assertThat(LocalNetworkListener.boundPort(read.get(LocalNetworkModel.ID))).as("step 1: silent")
                .isEqualTo(-1);

            // 2. Switched on, asking the router for every other name; a name added by hand.
            Db.run(APP.database(), () -> {
                OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ANSWER,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                        .findById(read.get(LocalNetworkModel.ID))))).form(Map.of("resolvers", gateway)));
                OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ADD_NAME,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjects(List.of(Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                        .findById(read.get(LocalNetworkModel.ID))))).form(Map.of("name", "n1-nas",
                        "address", "192.0.2.77")));
            });
            assertThat(LocalNetworkListener.boundPort(read.get(LocalNetworkModel.ID))).as("step 2: it listens")
                .isEqualTo(port);

            // 3. The second machine asks: the added name answered here, a name of the world through the router.
            String added = "n1-nas.local." + PrivateNames.ending();
            HostShell.Result own = daystrom.hostCommandGiving(ASK, 30, "python3", "-", address,
                String.valueOf(port), added);
            System.out.println("=== step 3: " + added + " -> " + own.text().trim());
            assertThat(own.text().trim()).as("step 3: the added name, asked from the second machine")
                .isEqualTo("0 192.0.2.77");
            HostShell.Result world = daystrom.hostCommandGiving(ASK, 30, "python3", "-", address,
                String.valueOf(port), "example.com");
            System.out.println("=== step 3: example.com -> " + world.text().trim());
            assertThat(world.text().trim()).as("step 3: the world's name, forwarded to the router")
                .matches("0 [0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+.*");

            // 4. Switched off: nothing listens any more.
            Db.run(APP.database(), () -> {
                Row off = Objects.requireNonNull(Models.get(LocalNetworkModel.class)
                    .findById(read.get(LocalNetworkModel.ID)));
                off.set(LocalNetworkModel.NAMES_ON, false);
                Models.get(LocalNetworkModel.class).save(off);
            });
            assertThat(LocalNetworkListener.boundPort(read.get(LocalNetworkModel.ID))).as("step 4: unbound")
                .isEqualTo(-1);
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, savedPort);
            if (serverId[0] > 0) {
                Db.run(APP.database(), () -> HostFixtures.remove(serverId[0]));
            }
            LocalNetworkListener.follow();
        }
    }

    /**
     * Where a real guest asks for names (board FO162 screen 1, "Asks for names at"), read from inside it and written
     * there, for each resolver Hohenheim knows: systemd-resolved (a catalog Debian 13), a plain resolv.conf (the same
     * image with resolved switched off, as an imported Proxmox container holds it) and Alpine's DHCP client, which is
     * its operator's to change. The guests never restart: their first process keeps its start time throughout.
     *
     * AIDEV-NOTE: every guest this makes on the host carries the prefix n2- (the shared test server's rule for this
     * lane) and goes in the finally, as does the trust entry its enrolment made.
     */
    @Test
    void whereAGuestAsksForNamesIsReadAndSetInsideIt() throws Exception {
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        String host = "live-n2-names";
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String resolved = "n2-res-" + suffix;
        String file = "n2-file-" + suffix;
        String dhcp = "n2-dhcp-" + suffix;
        String[] trust = {null};
        try {
            Db.run(APP.database(), () -> trust[0] = remote.enrollThroughProduct(host, "hohenheim-live-n2"));
            IncusClient incus = new HostService().incusClientFor(host);
            IncusInstanceRuntime runtime = new IncusInstanceRuntime(incus, Egress.OPEN, IncusWorkloadType.CONTAINER);
            String[][] guests = {{resolved, "debian/13"}, {file, "debian/13"}, {dhcp, "alpine/3.22"}};
            for (String[] guest : guests) {
                incus.createInstance(Map.of("name", guest[0], "type", "container",
                    "source", Map.of("type", "image", "alias", guest[1], "protocol", "simplestreams",
                        "server", IncusInstanceRuntime.IMAGE_SERVER),
                    "config", Map.of("limits.memory", "256MiB")));
                incus.changeState(guest[0], "start", -1, false);
                Poll.until("the guest " + guest[0] + " has its address", Duration.ofSeconds(60),
                    Duration.ofMillis(250), () -> !inside(remote, guest[0], "ip -4 route show default").isBlank());
            }
            // The plain resolv.conf of an imported container: resolved switched off, a dead name server left behind.
            inside(remote, file, "systemctl disable --now systemd-resolved >/dev/null 2>&1; rm -f /etc/resolv.conf;"
                + " printf 'nameserver 10.47.0.9\\nsearch lan\\n' > /etc/resolv.conf");
            String bridge = inside(remote, resolved, "ip -4 route show default").split("\\s+")[2];
            Map<String, String> started = new LinkedHashMap<>();
            for (String guest : List.of(resolved, file, dhcp)) {
                started.put(guest, firstProcessStart(remote, guest));
            }

            // 1. Read from inside each guest: what sets its name server, and where it asks.
            GuestNameServerSupport.NameServer readResolved = runtime.nameServer(resolved);
            GuestNameServerSupport.NameServer readFile = runtime.nameServer(file);
            GuestNameServerSupport.NameServer readDhcp = runtime.nameServer(dhcp);
            System.out.println("=== step 1: " + readResolved + " / " + readFile + " / " + readDhcp);
            assertThat(readResolved.resolver()).as("step 1: Debian 13 asks through systemd-resolved")
                .isEqualTo(GuestResolver.RESOLVED);
            assertThat(readResolved.asks()).as("step 1: first the bridge its DHCP hands out (its IPv6 one after)")
                .first().isEqualTo(bridge);
            assertThat(readFile).as("step 1: the plain file and its dead name server")
                .isEqualTo(new GuestNameServerSupport.NameServer(GuestResolver.FILE, List.of("10.47.0.9")));
            assertThat(readDhcp.resolver()).as("step 1: Alpine's DHCP client sets its own")
                .isEqualTo(GuestResolver.DHCP_CLIENT);

            // 2. The one question at the read: nothing answers names at the dead address.
            assertThat(GuestNameServers.answers("10.47.0.9")).as("step 2: 10.47.0.9 does not answer").isFalse();

            // 3. Set: the plain file is given the bridge, its other lines kept; resolved is given 1.1.1.1 for every
            //    domain; the DHCP client's guest is left as it is. Each read again from inside.
            String dhcpBefore = inside(remote, dhcp, "cat /etc/resolv.conf");
            assertThat(runtime.setNameServer(file, bridge)).as("step 3: the file names the bridge")
                .isEqualTo(new GuestNameServerSupport.NameServer(GuestResolver.FILE, List.of(bridge)));
            String plain = inside(remote, file, "cat /etc/resolv.conf");
            System.out.println("=== step 3: " + file + " resolv.conf:\n" + plain);
            assertThat(plain).as("step 3: one name server, the search line kept").contains("nameserver " + bridge)
                .contains("search lan").doesNotContain("10.47.0.9");
            assertThat(inside(remote, file, "getent hosts " + resolved + ".incus || echo none"))
                .as("step 3: it now asks the bridge, which names the other guest").contains(resolved);
            assertThat(runtime.setNameServer(resolved, "1.1.1.1").asks()).as("step 3: resolved names 1.1.1.1")
                .containsExactly("1.1.1.1");
            String global = inside(remote, resolved, "resolvectl dns | head -1");
            System.out.println("=== step 3: " + resolved + " resolvectl: " + global);
            assertThat(global).as("step 3: resolved took it as its global server").contains("1.1.1.1");
            assertThat(inside(remote, resolved, "getent hosts example.com || echo none"))
                .as("step 3: and resolves through it").doesNotContain("none");
            assertThat(runtime.setNameServer(dhcp, bridge).resolver()).as("step 3: the DHCP client's guest")
                .isEqualTo(GuestResolver.DHCP_CLIENT);
            assertThat(inside(remote, dhcp, "cat /etc/resolv.conf")).as("step 3: is left as it was")
                .isEqualTo(dhcpBefore);

            // 4. A stopped container is read through the same file lane.
            incus.changeState(file, "stop", 30, true);
            assertThat(runtime.nameServer(file)).as("step 4: read while stopped")
                .isEqualTo(new GuestNameServerSupport.NameServer(GuestResolver.FILE, List.of(bridge)));
            incus.changeState(file, "start", -1, false);
            started.put(file, firstProcessStart(remote, file));

            // 5. No guest was restarted by any read or write.
            for (String guest : List.of(resolved, dhcp)) {
                assertThat(firstProcessStart(remote, guest)).as("step 5: %s kept its first process", guest)
                    .isEqualTo(started.get(guest));
            }
        } finally {
            for (String guest : List.of(resolved, file, dhcp)) {
                remote.forceDelete(guest);
            }
            System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
            if (trust[0] != null) {
                remote.removeTrustEntry(trust[0]);
            }
        }
    }

    /**
     * An imported Proxmox container given a name server of its operator's choice (board FO162 screen 5): the machine
     * wizard's name server step is drawn from a real backup on the live host, read through the create's own judge,
     * and its router card is the choice the import takes; the choice is written into the guest's plain resolv.conf by
     * the import while it is made and not yet started, its other lines kept, and it boots asking there.
     *
     * AIDEV-NOTE: the backup is packed on the host from a throwaway w2- Alpine container whose network file brings up
     * no DHCP client (a DHCP client's guest is its operator's to change, step 3 above); the folder, the made guest
     * and the trust entry go in the finally.
     */
    @Test
    void anImportedGuestIsGivenItsNameServerBeforeItsFirstStart() throws Exception {
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        String host = "live-w2-import";
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String source = "w2-imp-src-" + suffix;
        String handle = "w2-imp-" + suffix;
        String folder = "/root/w2-import-" + suffix;
        String[] trust = {null};
        try {
            Db.run(APP.database(), () -> trust[0] = remote.enrollThroughProduct(host, "hohenheim-live-w2-import"));
            String script = "set -e\n"
                + "mkdir -p " + folder + "\n"
                + "before=$(incus image list -c f --format csv | sort)\n"
                + "incus launch images:alpine/3.22 " + source + " -c limits.memory=256MiB >/dev/null\n"
                + "for i in $(seq 60); do incus exec " + source + " -- true 2>/dev/null && break; sleep 1; done\n"
                + "incus exec " + source + " -- sh -c 'mkdir -p /etc/vzdump"
                + " && printf \"arch: amd64\\nhostname: w2imp\\nnameserver: 192.0.2.53\\n\" > /etc/vzdump/pct.conf"
                + " && printf \"auto lo\\niface lo inet loopback\\n\" > /etc/network/interfaces"
                + " && rm -f /etc/resolv.conf && printf \"nameserver 192.0.2.53\\nsearch lan\\n\" > /etc/resolv.conf'\n"
                + "incus stop " + source + "\n"
                + "root=$(ls -d /var/lib/incus/storage-pools/*/containers/" + source + "/rootfs)\n"
                + "tar -C \"$root\" --numeric-owner -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o " + folder
                + "/guest.tar.zst\n"
                + "incus delete -f " + source + "\n"
                + "for f in $(incus image list -c f --format csv | sort | comm -13 <(echo \"$before\") -); do"
                + " incus image delete $f || true; done\n"
                + "ls -l " + folder + "\n";
            System.out.println("=== input:\n" + remote.hostCommand(600, "bash", "-c", "'" + script.replace("'",
                "'\\''") + "'"));
            Db.run(APP.database(), () -> HostFixtures.plantArea(Objects.requireNonNull(Models.get(HostModel.class)
                .findByName(host)).get(HostModel.ID), "w2-imports", folder, HostFixtures.btrfs()));
            IncusClient incus = new HostService().incusClientFor(host);
            IncusInstanceRuntime runtime = new IncusInstanceRuntime(incus, Egress.OPEN, IncusWorkloadType.CONTAINER,
                host);

            // 0. The machine wizard draws its name server step from that backup, read on the live host: the lead names
            //    what the guest asks, the cards are the router at its address and
            //    Leave it; the router chosen there is the address the import writes.
            String[] chosen = {null};
            Db.run(APP.database(), () -> {
                Row server = Objects.requireNonNull(Models.get(HostModel.class).findByName(host));
                Row lan = Models.get(LocalNetworkModel.class).createEmptyRow();
                lan.set(LocalNetworkModel.SERVER_ID, server.get(HostModel.ID));
                lan.set(LocalNetworkModel.GATEWAY, "192.0.2.1");
                lan.set(LocalNetworkModel.RANGE, "192.0.2.0/24");
                Models.get(LocalNetworkModel.class).save(lan);
                Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", folder + "/guest.tar.zst",
                    ImageOrigin.SETTING, ImageOrigin.IMPORTED.key()));
                Map<String, Object> form = new LinkedHashMap<>(Map.of(InstanceModel.NAME.getName(), handle, "hostId",
                    String.valueOf((Object) server.get(HostModel.ID)), InstanceModel.KIND.getName(),
                    SystemContainerKind.ID.toString(), InstanceModel.SETTINGS.getName(), settings));
                FormSpec drawn = OperationPipeline.drawnInputForm(OperationRequest.of(PutOnline.PUT_MACHINE_ONLINE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).formInBody(form));
                FormStep step = drawn.declaredSteps().stream()
                    .filter(declared -> declared.id().equals(GuestNameServerChoice.SETTING)).findFirst().orElseThrow();
                System.out.println("=== step 0: lead " + step.description().key() + " " + step.description().args());
                // A server elsewhere is not asked from here whether anything answers at that address, so the lead says
                // only what the guest asks (GuestNameServers.noneAnswers).
                assertThat(step.description().key()).as("step 0: THE ASSERTION, drawn from the live backup")
                    .isEqualTo("name_server_step_lead");
                assertThat(String.valueOf(step.description().args().get("servers"))).as("step 0: what it asks")
                    .isEqualTo("192.0.2.53");
                List<? extends FieldOption<?>> cards = ((Select<?>) Objects.requireNonNull(drawn.findEntry(
                    GuestNameServerChoice.SETTING))).options().resolve(null);
                assertThat(cards.stream().map(card -> String.valueOf(card.value())).toList())
                    .as("step 0: the router and Leave it")
                    .containsExactly(GuestNameServerChoice.ROUTER.token(), GuestNameServerChoice.LEAVE.token());
                Map<String, Object> answered = new LinkedHashMap<>(settings);
                answered.put(GuestNameServerChoice.SETTING, GuestNameServerChoice.ROUTER.token());
                chosen[0] = GuestNameServers.chosenFor(server, answered);
            });
            assertThat(chosen[0]).as("step 0: the router's address is what the import writes").isEqualTo("192.0.2.1");
            InstanceSpec spec = InstanceSpec.builder(handle, folder + "/guest.tar.zst",
                    ResourceLimits.of(256, 1.0), SystemContainerKind.UNPRIVILEGED,
                    OwnerLabels.of(InstanceModel.MODEL_ID, 9_900_001))
                .imageOrigin(ImageOrigin.IMPORTED).importedNameServer(chosen[0]).build();

            // 1. The import makes the guest and writes the chosen name server into it before it ever started; the
            //    deploy says so on its run.
            List<String> told = new ArrayList<>();
            Db.run(APP.database(), () -> {
                OperationTold.Told<String> made = OperationTold.around(() -> {
                    try {
                        return runtime.create(spec);
                    } catch (IOException failed) {
                        throw new UncheckedIOException(failed);
                    }
                });
                made.told().forEach(line -> told.add(TenantConduits.operator().text(line)));
            });
            System.out.println("=== step 1: told " + told);
            assertThat(told).as("step 1: said on the run")
                .contains("Name server: 192.0.2.1 was written into the guest before its first start.");
            assertThat(runtime.status(handle).state()).as("step 1: not started").isEqualTo(ContainerState.STOPPED);

            // 2. Read through the same file lane while still stopped: the plain file names the choice alone.
            assertThat(runtime.nameServer(handle)).as("step 2: read while stopped")
                .isEqualTo(new GuestNameServerSupport.NameServer(GuestResolver.FILE, List.of("192.0.2.1")));

            // 3. Started, it asks there, the backup's other lines kept.
            incus.changeState(handle, "start", -1, false);
            String plain = Poll.value("step 3: the guest answers", Duration.ofSeconds(60), Duration.ofMillis(250),
                () -> {
                    String read = inside(remote, handle, "cat /etc/resolv.conf");
                    return read.isEmpty() ? null : read;
                });
            System.out.println("=== step 3: resolv.conf:\n" + plain);
            assertThat(plain).as("step 3: one name server, the search line kept").contains("nameserver 192.0.2.1")
                .contains("search lan").doesNotContain("192.0.2.53");
        } finally {
            remote.forceDelete(source);
            remote.forceDelete(handle);
            try {
                remote.hostCommand("rm", "-rf", "--", folder);
            } catch (IOException failed) {
                System.out.println("=== cleanup: " + folder + " NOT removed: " + failed.getMessage());
            }
            System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
            if (trust[0] != null) {
                remote.removeTrustEntry(trust[0]);
            }
        }
    }

    /** @return what a command printed inside a guest, trimmed; empty while it does not answer */
    private static String inside(LiveIncusHost remote, String handle, String command) {
        try {
            return remote.exec(handle, command).strip();
        } catch (IOException notYet) {
            return "";
        }
    }

    /** @return when the guest's first process started, in clock ticks since the host booted */
    private static String firstProcessStart(LiveIncusHost remote, String handle) {
        return inside(remote, handle, "cut -d' ' -f22 /proc/1/stat");
    }
}
