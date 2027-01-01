package be.elevenways.hohenheim.server.security;

import java.util.Map;
import java.time.temporal.ChronoUnit;
import java.nio.file.Path;
import java.nio.file.Files;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.spamservice.client.CountryNetworks;
import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A ban over everything on a real kernel, through the real privileged helper: one throwaway Debian 13 container on the
 * test server, with a port published by its own Docker and a guest on a bridge of its network card, asked by the
 * addresses of a network namespace that stands for the world outside, and pulling an image from Docker's own registry.
 *
 * AIDEV-NOTE: every address that asks is inside that container's own network, never one of the test server's. The namespace's end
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
    private static final String SHARED = "45.155.205.3";
    private static final String ATTACKER = "45.155.205.4";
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
            for a in 45.155.205.1/29 45.155.205.2/29 45.155.205.3/29 45.155.205.4/29; do ip -n out addr add $a dev eth0; done
            ip -n out addr add 2a0e:97c0:45:1::1/48 dev eth0 nodad
            mkdir -p /tmp/image/bin && cp /bin/busybox /tmp/image/bin/busybox
            tar -C /tmp/image -c . | docker import - hhb:1 >/dev/null
            sysctl -qw net.bridge.bridge-nf-call-iptables=0 net.bridge.bridge-nf-call-ip6tables=0 2>/dev/null || true
            docker run -d --name hhb -p 8080:8080 hhb:1 /bin/busybox nc -ll -p 8080 -e /bin/busybox echo ok >/dev/null
            serve() { systemd-run -q "$@"; }
            serve socat TCP6-LISTEN:7000,fork,reuseaddr,ipv6only=0 SYSTEM:'echo ok; cat'
            serve socat UDP6-RECVFROM:7001,fork,reuseaddr,ipv6only=0 SYSTEM:'echo ok'
            for p in 80 443 22; do serve socat TCP6-LISTEN:$p,fork,reuseaddr,ipv6only=0 SYSTEM:'echo ok'; done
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
            cat > /usr/local/bin/doors <<'DOORS'
            #!/bin/bash
            # Which of the server's ports an address of the outside reaches: doors FROM SERVER.
            for p in 80 443 22 7000; do
              if [ "$(timeout 2 ip netns exec out socat -u TCP:$2:$p,bind=$1,connect-timeout=1 - 2>/dev/null | head -c 2)" = ok ]
              then echo -n "$p+ "; else echo -n "$p- "; fi
            done
            DOORS
            cat > /usr/local/bin/pull <<'PULL'
            #!/bin/bash
            # Whether the server can fetch an image from Docker's registry now.
            docker rmi -f hello-world >/dev/null 2>&1
            if timeout $1 docker pull -q hello-world >/dev/null 2>&1; then echo pulled; else echo not pulled; fi
            PULL
            chmod +x /usr/local/bin/ask /usr/local/bin/doors /usr/local/bin/pull
            # One address of each of the registry's servers on Cloudflare: its sign-in, which every pull needs, and a store.
            for h in auth.docker.io production.cloudflare.docker.com; do
              echo "$(getent ahostsv4 $h | awk '{print $1; exit}') $h" >> /etc/hosts
            done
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
        BanService earlier = service;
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

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        service.blockingNow(BANNED).forEach(ban -> earlier.lift(ban, "test"));

        // 7. Docker's registry stands behind Cloudflare. A version that did not know that banned two of its servers from
        //    everything, and no image comes in any more.
        List<String> registry = daystrom.guestRun(guest, "awk '/docker/ {print $1}' /etc/hosts", 30).lines().toList();
        assertThat(registry).as("step 7").hasSize(2)
            .allMatch(ip -> AddressUses.PUBLISHED.known(ip) == AddressUse.DELIVERY_NETWORK);
        assertThat(pull(90)).as("step 7: before").isEqualTo("pulled");
        registry.forEach(ip -> earlier.autoBan(ip, "proxy.probe", BanLadder.Suspect.PROGRAM, "scanned"));
        assertThat(pull(20)).as("step 7: from everything").isEqualTo("not pulled");

        // 8. This version starts and nothing was ever downloaded: the list it carries names them, their bans become the
        //    websites' alone in the kernel too, and the image comes in while they last. A new ban there is no wider.
        new BanService(new NftService(kernel, () -> true, () -> List.of("up0"))).enforcementChanged();
        BanService now = new BanService(new NftService(kernel, () -> true, () -> List.of("up0")), Now::millis,
            (event, subject, message) -> { }, Runnable::run, (address, house) -> false,
            (banId, address, scope, alone, at) -> { }, new AddressUses() {
                @Override
                public AddressUse known(String address) {
                    return AddressUses.PUBLISHED.known(address);
                }

                @Override
                public AddressUse ask(String address) {
                    return address.equals(SHARED) ? AddressUse.SHARED_EXIT : this.known(address);
                }
            });
        for (String ip : registry) {
            assertThat(scopes(now, ip)).as("step 8: " + ip).containsExactly(BanScope.WEB);
            assertThat(kernelSet("banned_v4")).as("step 8: " + ip).contains(ip);
            assertThat(kernelSet("banned_all_v4")).as("step 8: " + ip).doesNotContain(ip);
        }
        assertThat(pull(90)).as("step 8").isEqualTo("pulled");
        registry.forEach(ip -> {
            now.blockingNow(ip).forEach(ban -> now.endReputationBan(ban));
            now.autoBan(ip, "proxy.probe", BanLadder.Suspect.PROGRAM, "scanned again");
            assertThat(scopes(now, ip)).as("step 8: again " + ip).containsExactly(BanScope.WEB);
        });
        assertThat(pull(90)).as("step 8: banned again").isEqualTo("pulled");

        // 9. The same probe from an exit many people share closes the websites' ports for an hour and SSH stays open; from
        //    any other address it closes everything; an address nobody banned reaches all.
        assertThat(doors(SHARED)).as("step 9: before").isEqualTo("80+ 443+ 22+ 7000+");
        now.autoBan(SHARED, "proxy.probe", BanLadder.Suspect.PROGRAM, "scanned");
        now.autoBan(ATTACKER, "proxy.probe", BanLadder.Suspect.PROGRAM, "scanned");
        assertThat(doors(SHARED)).as("step 9: shared").isEqualTo("80- 443- 22+ 7000+");
        assertThat(doors(ATTACKER)).as("step 9: an attacker").isEqualTo("80- 443- 22- 7000-");
        assertThat(ask(ATTACKER)).as("step 9: an attacker").isEqualTo(NOTHING + "guest-");
        assertThat(doors(BANNED)).as("step 9: nobody's ban").isEqualTo("80+ 443+ 22+ 7000+");
        Row hour = now.blockingNow(SHARED).getFirst();
        assertThat(BanServiceTest.lengthOf(hour)).as("step 9").isEqualTo(Duration.ofHours(1));

        // 10. Its hour over (the stored end moved to seconds from now), it is free by itself, and the attacker is not.
        Models.get(BanModel.class).find().where(BanModel.ID.eq(hour.get(BanModel.ID)))
            .assign(BanModel.EXPIRES_AT, Now.instant().plusSeconds(5)).updateAll();
        now.resyncNftables();
        assertThat(kernelSet("banned_v4")).as("step 10: still").contains(SHARED);
        daystrom.guestRun(guest, "sleep 6", 30);
        assertThat(now.blockingNow(SHARED)).as("step 10").isEmpty();
        assertThat(doors(SHARED)).as("step 10").isEqualTo("80+ 443+ 22+ 7000+");
        assertThat(doors(ATTACKER)).as("step 10: an attacker").isEqualTo("80- 443- 22- 7000-");

        // 11. A list of two thousand networks with an address of the world outside in it: nothing of that address reaches
        //     the server or the guest, whose bans know nothing of it, and an address outside the list reaches all.
        NftService lists = new NftService(kernel, () -> true, () -> List.of("up0"));
        List<String> networks = new ArrayList<>(List.of(OTHER + "/32", ATTACKER + "/32", "2a0e:97c0:45:1::/64"));
        for (int i = 0; i < 2000; i++) {
            networks.add("5." + i / 256 + "." + i % 256 + ".0/24");
        }
        now.blockingNow(OTHER).forEach(ban -> now.lift(ban, "test"));
        now.blockingNow(ATTACKER).forEach(ban -> now.lift(ban, "test"));
        assertThat(ask(OTHER)).as("step 11: before").isEqualTo(ALL + "guest+");
        assertThat(lists.dropListed(networks)).as("step 11").isTrue();
        assertThat(ask(OTHER)).as("step 11: listed").isEqualTo(NOTHING + "guest-");
        assertThat(askV6()).as("step 11: IPv6").isEqualTo("tcp- udp- icmp-");
        assertThat(ask(BANNED)).as("step 11: not listed").isEqualTo(ALL + "guest+");
        long stopped = packetsOf(lists);
        assertThat(stopped).as("step 11: counted").isGreaterThan(5);

        // 12. Another list takes its place six times while an address of both keeps asking two hundred times a second:
        //     not one answer. The address that left the list is let in, and the count goes on, over a restart too.
        daystrom.guestRun(guest, "systemd-run -q --unit=flood ip netns exec out bash -c"
            + " 'ping -q -i 0.005 -I " + ATTACKER + " " + SERVER + " > /tmp/flood'; sleep 1", 30);
        List<String> next = networks.subList(1, networks.size());
        for (int i = 0; i < 6; i++) {
            assertThat(lists.dropListed(i % 2 == 0 ? next : networks)).as("step 12").isTrue();
        }
        assertThat(lists.dropListed(next)).as("step 12").isTrue();
        lists.setup(List.of(80), List.of(22));
        assertThat(daystrom.guestRun(guest, "systemctl kill -s INT flood; sleep 1; grep received /tmp/flood", 30))
            .as("step 12: no moment without a list").contains(" 0 received");
        assertThat(ask(OTHER)).as("step 12: no longer listed").isEqualTo(ALL + "guest+");
        assertThat(packetsOf(lists)).as("step 12: the count goes on").isGreaterThan(stopped + 200);

        // 13. A list the kernel refuses, two of whose networks overlap, leaves the one before in force; let go, all of it
        //     is let in.
        assertThat(lists.dropListed(List.of("5.0.0.0/16", "5.0.3.0/24"))).as("step 13").isFalse();
        assertThat(ask(ATTACKER)).as("step 13").isEqualTo(NOTHING + "guest-");
        assertThat(lists.admitListed()).as("step 13").isTrue();
        assertThat(ask(ATTACKER)).as("step 13: let go").isEqualTo(ALL + "guest+");

        // 13b. A country refused entirely reaches nothing any more, the guest beside the server neither (over TCP: at the
        //      card nobody knows whose question a UDP packet answers), but a connection opened before goes on, and the
        //      server still asks it things and hears the answers. SSH is left to Belgium: the other websites stay.
        daystrom.guestRun(guest, "systemd-run -q --unit=answers ip netns exec out socat TCP-LISTEN:7100,bind=" + ATTACKER
            + ",fork,reuseaddr SYSTEM:'echo ok'; systemd-run -q --unit=goeson ip netns exec out bash -c"
            + " '(while sleep 0.2; do echo tick; done) | socat - TCP:" + SERVER + ":7000,bind=" + ATTACKER
            + " > /tmp/goeson'; sleep 1", 60);
        Map<String, List<String>> countries = Map.of("CN", List.of(ATTACKER), "BE", List.of(BANNED));
        Path folder = Files.createTempDirectory("countries");
        CountryGate gate = new CountryGate(() -> folder, code -> new CountryNetworks(Now.instant()
            .truncatedTo(ChronoUnit.DAYS), Map.of(code, IpRangeSet.ofTexts(countries.get(code)))), lists);
        KnownPeople.INSTANCE.onNewAddress(gate::admittedChanged);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.REFUSED_COUNTRIES, List.of("CN"));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_COUNTRIES, List.of("BE"));
        try {
            gate.refresh();
            assertThat(ask(ATTACKER)).as("step 13b: refused").isEqualTo(NOTHING + "guest-");
            assertThat(ask(BANNED)).as("step 13b: from elsewhere").isEqualTo(ALL + "guest+");
            assertThat(daystrom.guestRun(guest, "timeout 3 socat -u TCP:" + ATTACKER + ":7100,connect-timeout=2 -; ping -c1"
                + " -W2 " + ATTACKER + " >/dev/null && echo pinged", 30)).as("step 13b: our own questions")
                .contains("ok").contains("pinged");
            // 13c. The same country keeps the DNS of a server that answers it, over UDP and TCP, and nothing else.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, 7001);
            gate.refresh();
            assertThat(ask(ATTACKER)).as("step 13c: its DNS port alone").isEqualTo("tcp- udp+ icmp- docker- guest-");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, false);
            gate.refresh();
            assertThat(ask(ATTACKER)).as("step 13c: no DNS here").isEqualTo(NOTHING + "guest-");
            assertThat(doors(BANNED)).as("step 13b: Belgium").contains("22+");
            assertThat(doors(OTHER)).as("step 13b: SSH alone is closed").contains("22-").contains("80+").contains("7000+");
            KnownPeople.INSTANCE.signedInAtSite(OTHER);
            KnownPeople.INSTANCE.awaitPendingWrites();
            assertThat(doors(OTHER)).as("step 13b: at a website").contains("22-");
            KnownPeople.INSTANCE.signedInOverSftp(OTHER);
            KnownPeople.INSTANCE.awaitPendingWrites();
            assertThat(doors(OTHER)).as("step 13b: signed in").contains("22+");
            gate.refresh();
            assertThat(gate.state().rules().get(CountryRules.Rule.REFUSED).stopped().packets()).as("step 13b").isPositive();
            assertThat(daystrom.guestRun(guest, "a=$(grep -c tick /tmp/goeson); sleep 2; b=$(grep -c tick /tmp/goeson);"
                + " [ $b -gt $a ] && echo goes on", 30)).as("step 13b: opened before").contains("goes on");

            // 13d. The SSH trap's way, its machine a namespace on a bridge of its own. A blocked address is led there whatever
            //      country SSH is left to; one nobody blocked is dropped by that list, a country refused whole stays dropped
            //      whole, and who may sign in reaches the real SSH. The machine begins nothing, and only the led reach it.
            daystrom.guestRun(guest, """
                ip netns add trap && ip link add incusbrtrap type bridge && ip link set incusbrtrap up
                ip addr add 10.99.0.1/24 dev incusbrtrap
                ip link add trp0 type veth peer name eth0 netns trap && ip link set trp0 master incusbrtrap up
                ip -n trap link set lo up && ip -n trap addr add 10.99.0.2/24 dev eth0 && ip -n trap link set eth0 up
                ip -n trap route add default via 10.99.0.1
                iptables -I DOCKER-USER -i incusbrtrap -j ACCEPT && iptables -I DOCKER-USER -o incusbrtrap -j ACCEPT
                systemd-run -q ip netns exec trap socat TCP-LISTEN:22,fork,reuseaddr SYSTEM:'echo trap'
                sleep 1
                """, 60);
            String untouched = rules();
            assertThat(lists.ledToTrap("incusbrtrap", "10.99.0.2")).as("step 13d").isTrue();
            assertThat(ssh(SHARED)).as("step 13d: from elsewhere, not blocked").isEmpty();
            for (String ip : List.of(SHARED, BANNED, ATTACKER)) {
                now.createBan(ip, "trap", BanModel.SOURCE_MANUAL, null, BanScope.EVERYTHING, Duration.ofHours(1));
            }
            assertThat(ssh(SHARED)).as("step 13d: from elsewhere, blocked").isEqualTo("trap");
            assertThat(ssh(BANNED)).as("step 13d: Belgium, blocked").isEqualTo("trap");
            assertThat(ssh(ATTACKER)).as("step 13d: refused whole, blocked").isEmpty();
            assertThat(ssh(OTHER)).as("step 13d: may sign in").isEqualTo("ok");
            assertThat(ask(SHARED)).as("step 13d: its other ports").isEqualTo(NOTHING + "guest-");
            gate.enforce();
            assertThat(ssh(SHARED)).as("step 13d: the lists laid again").isEqualTo("trap");
            assertThat(daystrom.guestRun(guest, "for to in 10.99.0.1:7000 " + SERVER + ":7000 " + GUEST + ":7000; do timeout 2"
                + " ip netns exec trap socat -u TCP:$to,connect-timeout=1 - 2>/dev/null; done; timeout 2 socat -u"
                + " TCP:10.99.0.2:22,connect-timeout=1 - 2>/dev/null; echo end", 60).trim())
                .as("step 13d: it begins nothing, and the server does not reach it").isEqualTo("end");
            assertThat(lists.closedToTrap()).as("step 13d").isTrue();
            assertThat(ssh(SHARED)).as("step 13d: closed, blocked").isEmpty();
            assertThat(rules()).as("step 13d: as without a trap").isEqualTo(untouched);
            for (String ip : List.of(SHARED, BANNED, ATTACKER)) {
                now.blockingNow(ip).forEach(ban -> now.lift(ban, "test"));
            }
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, false);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, 53);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.REFUSED_COUNTRIES, List.of());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_COUNTRIES, List.of());
        }
        gate.refresh();
        assertThat(ask(ATTACKER)).as("step 13b: let in again").isEqualTo(ALL + "guest+");
        assertThat(doors(ATTACKER)).as("step 13b").contains("22+");

        // 14. Switched off, nothing of it is left in the kernel.
        service.nft().takeDown();
        assertThat(daystrom.guestRun(guest, "nft list tables | grep -c hohenheim_ || true", 30).trim())
            .as("step 14").isEqualTo("0");
    }

    /** One firewall call as the service makes it: its own account, sudo and the installed helper. */
    private static NftRunner.Result throughTheHelper(List<String> args, String stdin) {
        NftRunner.HelperCall call = NftRunner.HelperCall.of(args, stdin);
        HostShell.Result result = daystrom.guestShell(guest).run("printf %s " + HostShell.quote(
            Objects.requireNonNullElse(call.stdin(), "")) + " | runuser -u hohenheim -- sudo -n "
            + PrivilegedHelper.PATH + " " + call.verb().token() + " " + String.join(" ", call.args()), 60);
        return new NftRunner.Result(result.exitCode(), result.ok() ? result.text() : "", result.ok() ? "" : result.text());
    }

    private static long packetsOf(NftService lists) {
        return Objects.requireNonNull(lists.packetsOfListed()).values().stream().mapToLong(Long::longValue).sum();
    }

    private static String ask(String from) throws Exception {
        return daystrom.guestRun(guest, "ask " + from + " " + SERVER + " " + GUEST, 60).trim();
    }

    private static String doors(String from) throws Exception {
        return daystrom.guestRun(guest, "doors " + from + " " + SERVER, 60).trim();
    }

    /** @return what answers an address of the outside at the server's port 22, empty for nothing */
    private static String ssh(String from) throws Exception {
        return daystrom.guestRun(guest, "timeout 2 ip netns exec out socat -u TCP:" + SERVER + ":22,bind=" + from
            + ",connect-timeout=1 - 2>/dev/null || true", 30).trim();
    }

    /**
     * @return the table's chains without what they counted and without who stands in its sets; the two homes a list of
     *         countries takes in turn read as one
     */
    private static String rules() throws Exception {
        return daystrom.guestRun(guest, "nft -s -t list table inet " + NftService.table(), 30).replace("_b_v", "_a_v");
    }

    private static String pull(int seconds) throws Exception {
        return daystrom.guestRun(guest, "pull " + seconds, seconds + 30).trim();
    }

    private static String kernelSet(String name) throws Exception {
        return daystrom.guestRun(guest, "nft list set inet " + NftService.table() + " " + name, 30);
    }

    private static List<BanScope> scopes(BanService service, String ip) {
        return service.blockingNow(ip).stream().map(ban -> BanScope.fromToken(ban.get(BanModel.SCOPE))).toList();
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
