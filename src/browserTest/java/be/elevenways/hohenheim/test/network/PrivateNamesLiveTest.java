package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.PrivateNamesWorld;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A private name asked with a real dig from a container on a real machine: this controller's public listener says
 * no such name, its inside listener answers the app's address, and "no such record" for a type the name lacks.
 *
 * AIDEV-NOTE: the listeners bind the address the machine reaches this controller on, on ports beside 53 (the
 * machine's own resolver and Incus's dnsmasq hold 53 there); the container is v2-dig, removed after.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host; runs only when asked for by class
class PrivateNamesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String CONTAINER = "v2-dig";
    private static final String ALPINE = "images:alpine/3.21";
    private static final int PUBLIC_PORT = 15353;
    private static final int INSIDE_PORT = 15354;

    @Test
    void aPrivateNameIsAnsweredOnlyByTheInsideListener() throws Exception {
        LiveIncusHost remote = LiveIncusHost.requirePrimary();
        String machine = URI.create(remote.url()).getHost();
        String bind;
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(new InetSocketAddress(machine, 53));
            bind = probe.getLocalAddress().getHostAddress();
        }
        String origin = "v2live" + Long.toString(System.nanoTime(), 36) + ".example";
        DnsServer world = new DnsServer();
        DnsServer inside = DnsServer.inside();
        try {
            String[] member = Db.supply(APP.database(), () -> {
                PrivateNamesWorld.realZone(origin, "vpn");
                return PrivateNamesWorld.network("v2-live", "pc-1").split(" ");
            });
            DnsZoneStore.INSTANCE.reload();
            world.start(bind, PUBLIC_PORT);
            inside.start(bind, INSIDE_PORT);
            remote.hostCommand(120, "incus", "launch", ALPINE, CONTAINER);
            Poll.until("the container has dig", Duration.ofSeconds(90), Duration.ofSeconds(2), () -> {
                try {
                    return remote.exec(CONTAINER, "apk add --no-cache bind-tools >/dev/null 2>&1 && echo ok")
                        .endsWith("ok");
                } catch (IOException notYet) {
                    return false;
                }
            });

            // 1. The inside listener answers the app's name with its address.
            String insideA = dig(remote, bind, INSIDE_PORT, member[0], "A");
            System.out.println("=== live: inside A -> " + insideA);
            assertThat(insideA).as("step 1: inside").contains("status: NOERROR")
                .containsPattern("ANSWER SECTION:\\n" + member[0].replace(".", "\\.") + "\\.\\s+\\d+\\s+IN\\s+A\\s+"
                    + member[1].replace(".", "\\."));

            // 2. A type the name lacks: no such record, at once, never a timeout.
            String insideAaaa = dig(remote, bind, INSIDE_PORT, member[0], "AAAA");
            System.out.println("=== live: inside AAAA -> " + insideAaaa);
            assertThat(insideAaaa).as("step 2: no such record").contains("status: NOERROR").contains("ANSWER: 0");

            // 3. The public listener: no such name.
            String publicA = dig(remote, bind, PUBLIC_PORT, member[0], "A");
            System.out.println("=== live: public A -> " + publicA);
            assertThat(publicA).as("step 3: the world").contains("status: NXDOMAIN").contains("ANSWER: 0");
        } finally {
            remote.forceDelete(CONTAINER);
            world.stop();
            inside.stop();
            Db.run(APP.database(), () -> {
                PrivateNamesWorld.removeNetwork("v2-live");
                Row real = Models.get(DnsZoneModel.class).findByOrigin(origin);
                if (real != null) {
                    real.set(DnsZoneModel.PRIVATE_NAMES, null);
                    Models.get(DnsZoneModel.class).save(real);
                    HardDeletes.byId(Models.get(DnsZoneModel.class), real.get(DnsZoneModel.ID));
                }
            });
        }
    }

    private static String dig(LiveIncusHost remote, String server, int port, String name, String type)
            throws IOException {
        return remote.exec(CONTAINER, "dig +time=3 +tries=1 @" + server + " -p " + port + " " + name + " " + type);
    }
}
