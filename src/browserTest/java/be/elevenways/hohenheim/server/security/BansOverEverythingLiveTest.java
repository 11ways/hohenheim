package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A ban over everything on a real kernel, through the real privileged helper: one throwaway Debian 13 container on the
 * test server, with a port published by its own Docker and a guest on a bridge of its network card, asked by two
 * addresses of a network namespace that stands for the world outside.
 *
 * AIDEV-NOTE: every address is inside that container's own network, never one of the test server's. The namespace's end
 * of the wire is {@code up0}, a port of the bridge {@code lan0} the server's own address is on, as an office's server
 * with guests on its network is wired.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a container; runs only when asked for by class
class BansOverEverythingLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String BANNED = "45.155.205.1";
    private static final String OTHER = "45.155.205.2";
    private static final String SERVER = "45.155.205.6";
    private static final String GUEST = "45.155.205.5";
    private static final String BANNED_V6 = "2a0e:97c0:45:1::1";
    private static final String SERVER_V6 = "2a0e:97c0:45:2::6";

    private static final String NOTHING = "tcp- udp- icmp- docker- ";
    private static final String ALL = "tcp+ udp+ icmp+ docker+ ";

    private static LiveIncusHost daystrom;
    private static String guest;

    @Test
    void everyPacketOfABannedAddressIsDroppedAndNobodyElses() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        guest = "hhb-" + UUID.randomUUID().toString().substring(0, 8);
        daystrom.hostCommand(300, "incus", "launch", "images:debian/13", guest, "-c", "security.nesting=true");
        daystrom.guestRun(guest, """
            for i in $(seq 30); do ip -4 route | grep -q default && break; sleep 1; done
            apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
              nftables sudo iproute2 iputils-ping socat busybox-static docker.io docker-cli iptables >/dev/null
            mkdir -p /srv/hoh-volumes
            ip netns add out && ip netns add lan
            ip link add lan0 type bridge && ip link set lan0 up
            ip link add up0 type veth peer name eth0 netns out && ip link set up0 master lan0 up
            ip link add gst0 type veth peer name eth0 netns lan && ip link set gst0 master lan0 up
            ip addr add 45.155.205.6/29 dev lan0 && ip addr add 2a0e:97c0:45:2::6/48 dev lan0 nodad
            ip -n lan addr add 45.155.205.5/29 dev eth0 && ip -n lan link set eth0 up
            ip -n out link set lo up && ip -n out link set eth0 up
            for a in 45.155.205.1/29 45.155.205.2/29; do ip -n out addr add $a dev eth0; done
            ip -n out addr add 2a0e:97c0:45:1::1/48 dev eth0 nodad
            mkdir -p /tmp/image/bin && cp /bin/busybox /tmp/image/bin/busybox
            tar -C /tmp/image -c . | docker import - hhb:1 >/dev/null
            sysctl -qw net.bridge.bridge-nf-call-iptables=0 net.bridge.bridge-nf-call-ip6tables=0 2>/dev/null || true
            docker run -d --name hhb -p 8080:8080 hhb:1 /bin/busybox nc -ll -p 8080 -e /bin/busybox echo ok >/dev/null
            serve() { systemd-run -q "$@"; }
            serve socat TCP6-LISTEN:7000,fork,reuseaddr,ipv6only=0 SYSTEM:'echo ok; cat'
            serve socat UDP6-RECVFROM:7001,fork,reuseaddr,ipv6only=0 SYSTEM:'echo ok'
            serve ip netns exec lan socat TCP-LISTEN:7000,fork,reuseaddr SYSTEM:'echo ok'
            cat > /usr/local/bin/ask <<'ASK'
            #!/bin/bash
            # What an address of the outside reaches: ask FROM SERVER GUEST, where GUEST may be empty.
            q() { local name=$1; shift; if [ "$("$@" 2>/dev/null </dev/null | head -c 2)" = ok ]; then echo -n "$name+ "; else echo -n "$name- "; fi; }
            v() { case $1 in *:*) echo "[$1]" ;; *) echo "$1" ;; esac; }
            from=$(v $1) to=$(v $2); out="timeout 2 ip netns exec out"
            q tcp $out socat -u TCP:$to:7000,bind=$from,connect-timeout=1 -
            q udp $out bash -c "echo hi | socat -T1 - UDP:$to:7001,bind=$from"
            if $out ping -c1 -W1 -I $1 $2 >/dev/null 2>&1; then echo -n "icmp+ "; else echo -n "icmp- "; fi
            [ -z "$3" ] || { q docker $out socat -u TCP:$to:8080,bind=$from,connect-timeout=1 -
              q guest $out socat -u TCP:$3:7000,bind=$from,connect-timeout=1 -; }
            ASK
            chmod +x /usr/local/bin/ask
            """, 900);
        daystrom.installHelper(guest, "--volume-root /srv/hoh-volumes");
        NftRunner kernel = BansOverEverythingLiveTest::throughTheHelper;

        // 1. Before any ban both addresses reach the server, its published port and the guest beside it.
        BanService service = new BanService(new NftService(kernel, () -> true, List::of), Now::millis);
        service.nft().setup(List.of(80), List.of(22));
        assertThat(ask(BANNED)).as("step 1").isEqualTo(ALL + "guest+");
        assertThat(ask(OTHER)).as("step 1").isEqualTo(ALL + "guest+");
        assertThat(askV6()).as("step 1: IPv6").isEqualTo("tcp+ udp+ icmp+");

        // 2. A connection opened now is alive; the ban over a probe at a website stops it and drops every packet to
        //    the server and to the port Docker publishes. Without the card's own hook the bridged guest is still
        //    reached, which is why that hook exists.
        daystrom.guestRun(guest, "systemd-run -q --unit=open ip netns exec out bash -c"
            + " 'exec 3<>/dev/tcp/45.155.205.6/7000; while sleep 0.2; do echo tick >&3; timeout 0.2 cat <&3; done"
            + " > /tmp/open'; sleep 2; grep -c tick /tmp/open", 60);
        service.autoBan(BANNED, "proxy.probe", BanLadder.Suspect.PROGRAM, "scanned");
        assertThat(ask(BANNED)).as("step 2: before routing").isEqualTo(NOTHING + "guest+");
        service = new BanService(new NftService(kernel, () -> true, () -> List.of("up0")), Now::millis);
        service.nft().setup(List.of(80), List.of(22));
        service.nft().setup(List.of(80), List.of(22));
        assertThat(ask(BANNED)).as("step 2: at the card too").isEqualTo(NOTHING + "guest-");
        assertThat(ask(OTHER)).as("step 2: a second address").isEqualTo(ALL + "guest+");
        assertThat(daystrom.guestRun(guest, "a=$(grep -c tick /tmp/open); sleep 2; b=$(grep -c tick /tmp/open);"
            + " [ $a -gt 0 ] && [ $a = $b ] && echo stopped; systemctl stop open", 30).trim())
            .as("step 2: the open connection").isEqualTo("stopped");

        // 3. An IPv6 address is dropped with its whole /64.
        service.autoBan("2a0e:97c0:45:1::99", "ssh.invalid_user", BanLadder.Suspect.PROGRAM, "tried names");
        assertThat(askV6()).as("step 3").isEqualTo("tcp- udp- icmp-");

        // 4. A person's mistake at a site closes nothing but the sites' ports.
        service.autoBan(OTHER, "auth.site_login_failed", BanLadder.Suspect.PERHAPS_A_PERSON, "forgot");
        assertThat(ask(OTHER)).as("step 4").isEqualTo(ALL + "guest+");

        // 5. Lifted, both are let through again.
        for (String ip : List.of(BANNED, BANNED_V6)) {
            Row ban = service.blockingNow(ip).getFirst();
            assertThat(ban.get(BanModel.SCOPE)).as("step 5: " + ip).isEqualTo(BanScope.EVERYTHING.token());
            service.lift(ban, "test");
        }
        assertThat(ask(BANNED)).as("step 5").isEqualTo(ALL + "guest+");
        assertThat(askV6()).as("step 5: IPv6").isEqualTo("tcp+ udp+ icmp+");

        // 6. Banned again and then named as one's own, it is let through too.
        service.createBan(BANNED, "again", BanModel.SOURCE_MANUAL, null, BanScope.EVERYTHING, Duration.ofHours(1));
        service.resyncNftables();
        assertThat(ask(BANNED)).as("step 6: banned").isEqualTo(NOTHING + "guest-");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of(BANNED));
        assertThat(service.reconcileKernel()).as("step 6").isTrue();
        assertThat(ask(BANNED)).as("step 6: protected").isEqualTo(ALL + "guest+");

        // 7. Switched off, nothing of it is left in the kernel.
        service.nft().takeDown();
        assertThat(daystrom.guestRun(guest, "nft list tables | grep -c hohenheim_ || true", 30).trim())
            .as("step 7").isEqualTo("0");
    }

    /** One firewall call as the service makes it: its own account, sudo and the installed helper. */
    private static NftRunner.Result throughTheHelper(List<String> args, String stdin) {
        NftRunner.HelperCall call = NftRunner.HelperCall.of(args, stdin);
        HostShell.Result result = daystrom.guestShell(guest).run("printf %s " + HostShell.quote(
            Objects.requireNonNullElse(call.stdin(), "")) + " | runuser -u hohenheim -- sudo -n "
            + PrivilegedHelper.PATH + " " + call.verb().token() + " " + String.join(" ", call.args()), 60);
        return new NftRunner.Result(result.exitCode(), result.ok() ? result.text() : "", result.ok() ? "" : result.text());
    }

    private static String ask(String from) throws Exception {
        return daystrom.guestRun(guest, "ask " + from + " " + SERVER + " " + GUEST, 60).trim();
    }

    private static String askV6() throws Exception {
        return daystrom.guestRun(guest, "ask " + BANNED_V6 + " " + SERVER_V6, 60).trim();
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        if (guest != null) {
            assertThat(daystrom.removeGuest(guest)).as("the container is gone").isEqualTo("nothing");
        }
    }
}
