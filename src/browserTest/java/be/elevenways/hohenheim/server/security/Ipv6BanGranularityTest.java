package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.cluster.SiblingWire;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IPv6 bans work at /64 granularity: every entry point normalizes a v6 target
 * to its {@code <network>/64} key, the kernel gets ONE prefix element, and
 * enforcement matches any address inside the network without CIDR scans.
 */
class Ipv6BanGranularityTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static boolean initialized = false;

    private final List<String> nftCommands = new ArrayList<>();

    @BeforeAll
    static void initDb() throws Exception {
        if (initialized) return;
        initialized = true;
    }

    @AfterEach
    void resetSettings() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 50);
    }

    private BanService newService(boolean nftEnabled) {
        nftCommands.clear();
        NftService nft = new NftService((args, stdin) -> {
            nftCommands.add(String.join(" ", args));
            return new NftRunner.Result(0, "", "");
        }, () -> nftEnabled);
        return new BanService(nft, Now::millis);
    }

    @Test
    void subnetKeyNormalization() {
        assertThat(IpLiterals.subnetKey("2001:db8:1:2::5")).isEqualTo("2001:db8:1:2::/64");
        assertThat(IpLiterals.subnetKey("2001:DB8:1:2:ffff:eeee:dddd:cccc"))
            .isEqualTo("2001:db8:1:2::/64");
        assertThat(IpLiterals.subnetKey("198.51.100.10")).isEqualTo("198.51.100.10");
        assertThat(IpLiterals.subnetKey("not-an-ip")).isNull();
        assertThat(BanService.normalizeBanTarget("2001:db8:1:2::/64"))
            .isEqualTo("2001:db8:1:2::/64");
        assertThat(BanService.normalizeBanTarget("2001:db8:1:2::99/64"))
            .isEqualTo("2001:db8:1:2::/64");
        assertThat(BanService.normalizeBanTarget("2001:db8::/32")).isNull();
    }

    @Test
    void v6BanStoresAndEnforcesTheSlash64() {
        BanService service = newService(true);
        Row ban = service.createBan("2001:db8:aa:bb::17", "v6 test", BanModel.SOURCE_MANUAL,
            null, Duration.ofHours(1));

        // The row holds the /64 key, the kernel gets the prefix element.
        assertThat((String) ban.get(BanModel.IP)).isEqualTo("2001:db8:aa:bb::/64");
        assertThat(nftCommands).anySatisfy(cmd -> assertThat(cmd)
            .startsWith("add element inet " + NftService.table() + " banned_v6 { 2001:db8:aa:bb::/64 timeout "));

        // Any address inside the /64 is refused; a neighboring /64 is not.
        assertThat(service.isBanned("2001:db8:aa:bb::17")).isTrue();
        assertThat(service.isBanned("2001:db8:aa:bb::9999")).isTrue();
        assertThat(service.isBanned("2001:db8:aa:bb:1:2:3:4")).isTrue();
        assertThat(service.isBanned("2001:db8:aa:bc::17")).isFalse();

        // Dedup works on the normalized key: another address in the same /64
        // returns the existing row instead of a second ban.
        Row second = service.createBan("2001:db8:aa:bb::ffff", "again", BanModel.SOURCE_MANUAL,
            null, Duration.ofHours(1));
        assertThat(second.get(BanModel.ID)).isEqualTo(ban.get(BanModel.ID));

        service.lift(ban, "test");
        assertThat(service.isBanned("2001:db8:aa:bb::17")).isFalse();
        assertThat(nftCommands).contains(
            "delete element inet " + NftService.table() + " banned_v6 { 2001:db8:aa:bb::/64 }");
    }

    @Test
    void v6SetIsCreatedWithIntervalFlags() throws Exception {
        BanService service = newService(true);
        service.boot();
        service.awaitNftBootForTests();
        assertThat(nftCommands).contains(
            "add set inet " + NftService.table() + " banned_v6 { type ipv6_addr ; flags interval, timeout ; }");
        // v4 stays a plain address set.
        assertThat(nftCommands).contains(
            "add set inet " + NftService.table() + " banned_v4 { type ipv4_addr ; flags timeout ; }");
    }

    @Test
    void rotatingV6AddressesInOneSlash64ProduceOneBan() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        BanService service = newService(true);
        ThreatScorer scorer = new ThreatScorer(now::get, () -> 300, () -> 25, () -> 2, () -> 1);
        scorer.setAutoBanTrigger(crossing ->
            service.autoBan(crossing.ip(), crossing.type(), crossing.suspect(),
                "score " + crossing.score() + " over threshold"));

        // An actor rotating through addresses of one /64 crosses the shared threshold.
        for (int i = 0; i < 30; i++) {
            scorer.recordEvent("2001:db8:77:88::" + Integer.toHexString(i + 1),
                "proxy.domain_miss", 1);
        }

        BanModel bans = Models.get(BanModel.class);
        assertThat(bans.find()
            .where(BanModel.IP.eq("2001:db8:77:88::/64"))
            .where(BanModel.ACTIVE.eq(true)).count()).isEqualTo(1);
        // Only that ONE row was created for the whole flood.
        assertThat(bans.find().where(BanModel.IP.like("2001:db8:77:88%")).count()).isEqualTo(1);
        assertThat(nftCommands).anySatisfy(cmd -> assertThat(cmd)
            .startsWith("add element inet " + NftService.table() + " banned_all_v6 { 2001:db8:77:88::/64 timeout "));

        // The neighboring /64 is unaffected.
        assertThat(service.isBanned("2001:db8:77:89::1")).isFalse();
        assertThat(scorer.isOverThreshold("2001:db8:77:89::1")).isFalse();
    }

    @Test
    void protectedAddressInsideTheRangeVetoesTheWholeSlash64() {
        // One never_ban address inside the /64 protects the entire range.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("2001:db8:5:5::1337"));
        BanService service = newService(false);

        assertThatThrownBy(() -> service.createBan("2001:db8:5:5::42", null,
                BanModel.SOURCE_MANUAL, null, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("never_ban");
        assertThat(BanService.protectionProblem("2001:db8:5:5::/64")).contains("never_ban");

        // A wider never_ban range protects every /64 inside it too.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("2001:db8:6::/48"));
        assertThat(BanService.protectionProblem("2001:db8:6:77::1")).contains("never_ban");

        // The neighboring /64 stays bannable.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            List.of("2001:db8:5:5::1337"));
        Row allowed = service.createBan("2001:db8:5:6::42", null, BanModel.SOURCE_MANUAL,
            null, null);
        assertThat((String) allowed.get(BanModel.IP)).isEqualTo("2001:db8:5:6::/64");
    }

    /** Two servers of ours in one /64 of a hosting company, whose other customers are strangers. */
    @Test
    void aServerInASharedNetworkIsSparedAloneAndItsNeighboursAreBannedOneByOne() throws Exception {
        String robbedoes = "2001:db8:41d0:2100::1:4b26";
        String kuifje = "2001:db8:41d0:2100::1:77";
        String attacker = "2001:db8:41d0:2100::bad";
        String neighbour = "2001:db8:41d0:2100::900d";
        IntervalKernel kernel = new IntervalKernel();
        BanService service = new BanService(new NftService(kernel, () -> true), Now::millis);
        try {
            Row first = SiblingWire.linked("Robbedoes", "https://[" + robbedoes + "]", LinkRole.MANAGES);
            Row second = SiblingWire.linked("Kuifje", "https://[" + kuifje + "]", LinkRole.MANAGES);
            LinkedServerHostnames.INSTANCE.refresh();
            service.resyncNftables();

            // 1. Neither server can be banned, by hand or by itself, nor the /64 they are in.
            for (String ours : List.of(robbedoes, kuifje, "2001:db8:41d0:2100::/64")) {
                assertThatThrownBy(() -> service.createBan(ours, null, BanModel.SOURCE_MANUAL, null, null))
                    .as("step 1: %s", ours).hasMessageContaining("an address this server works with");
            }

            // 2. Somebody else there is no server of ours and is banned by the one address, in the kernel too.
            assertThat(ProtectedVisitors.protects(attacker)).as("step 2: a stranger").isFalse();
            Row ban = service.createBan(attacker, null, BanModel.SOURCE_MANUAL, null, Duration.ofHours(1));
            assertThat((String) ban.get(BanModel.IP)).as("step 2").isEqualTo(attacker);
            assertThat(kernel.in("banned_v6")).as("step 2: the kernel").contains(attacker);
            assertThat(service.isBanned(attacker)).as("step 2").isTrue();
            for (String other : List.of(robbedoes, kuifje, neighbour)) {
                assertThat(service.isBanned(other)).as("step 2: %s", other).isFalse();
            }

            // 3. Two strangers there are two visitors to the scorer. What the shared count says of the /64 bans nobody
            //    there, and no other way bans a server.
            ThreatScorer scorer = new ThreatScorer(Now::millis, () -> 300, () -> 25, () -> 2, () -> 1);
            scorer.recordEvent(attacker, "proxy.domain_miss", 7);
            assertThat(scorer.scoreOf(attacker)).as("step 3").isPositive();
            assertThat(scorer.scoreOf(neighbour)).as("step 3: a neighbour").isZero();
            for (String ours : List.of(robbedoes, kuifje, "2001:db8:41d0:2100::/64")) {
                service.attackerBan(ours, SecurityEventTypes.PROBE, "attacked");
                service.verdictBan(ours, BanScope.SSH, new BanService.Reports(Duration.ofDays(7), Now.instant()), "told");
            }
            service.awaitPendingWrites();
            assertThat(service.listActive()).as("step 3: the one ban").extracting(row -> (String) row.get(BanModel.IP))
                .filteredOn(ip -> ip.startsWith("2001:db8:41d0:2100:")).containsExactly(attacker);
            assertThat(ProtectedVisitors.ranges()).as("step 3: what sshd exempts")
                .contains(robbedoes + "/128", kuifje + "/128").doesNotContain("2001:db8:41d0:2100::/64");

            // 4. Robbedoes says it holds the one address, which changes nothing; their master tells Kuifje so.
            SiblingWire.holds(first, List.of(robbedoes + "/128", "10.0.0.1/8", "no address"));
            Object told = SiblingWire.siblingsHold(second);
            assertThat(told).as("step 4").isEqualTo(Map.of("https://[" + robbedoes + "]", List.of(robbedoes + "/128")));
            settle(service);
            assertThat(service.isBanned(attacker)).as("step 4").isTrue();
            assertThat(kernel.in("banned_v6")).as("step 4").contains(attacker);

            // 5. Kuifje says the network is its own: everybody there is ours and the ban leaves the kernel. A network
            //    its name is not in stays strangers', whatever it says.
            SiblingWire.holds(second, List.of(kuifje + "/64", "2001:db8:41d0:9999::1/64"));
            settle(service);
            assertThat(ProtectedVisitors.protects(neighbour)).as("step 5").isTrue();
            assertThat(service.isBanned(attacker)).as("step 5").isFalse();
            assertThat(kernel.in("banned_v6")).as("step 5").doesNotContain(attacker);
            assertThat(ProtectedVisitors.protects("2001:db8:41d0:9999::1")).as("step 5: not its own").isFalse();

            // 6. A master's word of a sibling counts the same at a server that is linked to the master alone.
            Models.get(LinkedServerModel.class).find().delete();
            Row master = SiblingWire.linked("Kuifje", "https://[" + kuifje + "]", LinkRole.MANAGED_BY);
            SiblingWire.heard(List.of("https://[" + robbedoes + "]"));
            SiblingWire.siblingsHold(master, Map.of("https://[" + robbedoes + "]", List.of(robbedoes + "/64")));
            SiblingWire.holds(master, List.of(kuifje + "/128"));
            settle(service);
            assertThat(ProtectedVisitors.protects(neighbour)).as("step 6").isTrue();
            SiblingWire.siblingsHold(master, told);
            settle(service);
            assertThat(ProtectedVisitors.protects(neighbour)).as("step 6: a single address after all").isFalse();
            assertThat(ProtectedVisitors.protects(robbedoes)).as("step 6").isTrue();
            assertThat(kernel.in("banned_v6")).as("step 6").contains(attacker);
            // 6b. So does a bare address its master wants spared, of a server it says nothing else of: never a network
            //     wider than one server's, and no longer than the master says so.
            SiblingWire.heardSpared(List.of("93.184.216.77/32", "93.184.0.0/16", "2001:db8::/32", "10.0.0.5", "a name"));
            settle(service);
            assertThatThrownBy(() -> service.createBan("93.184.216.77", null, BanModel.SOURCE_MANUAL, null, null))
                .as("step 6b").hasMessageContaining("an address this server works with");
            assertThat(ProtectedVisitors.protects("93.184.216.78")).as("step 6b: nobody beside it").isFalse();
            assertThat(ProtectedVisitors.protects(attacker)).as("step 6b: no wide network").isFalse();
            SiblingWire.heardSpared(null);
            settle(service);
            assertThat(ProtectedVisitors.protects("93.184.216.77")).as("step 6b: a master that says nothing").isTrue();
            SiblingWire.heardSpared(List.of());
            settle(service);
            assertThat(ProtectedVisitors.protects("93.184.216.77")).as("step 6b: no longer").isFalse();
            SiblingWire.heard(List.of());

            // 7. No server of ours is there any more: a ban is the whole /64 again, also over the one address still
            //    banned, which the kernel takes no second time; its end brings the other back.
            Models.get(LinkedServerModel.class).find().delete();
            LinkedServerHostnames.INSTANCE.refresh();
            service.reconcileKernel();
            assertThat(service.isBanned(attacker)).as("step 7").isTrue();
            Row wide = service.createBan(neighbour, null, BanModel.SOURCE_MANUAL, null, Duration.ofMinutes(5));
            assertThat((String) wide.get(BanModel.IP)).as("step 7").isEqualTo("2001:db8:41d0:2100::/64");
            assertThat(kernel.in("banned_v6")).as("step 7").contains("2001:db8:41d0:2100::/64").doesNotContain(attacker);
            assertThat(service.isBanned(robbedoes)).as("step 7: whoever has that address now").isTrue();
            service.lift(wide, "test");
            service.reconcileKernel();
            assertThat(kernel.in("banned_v6")).as("step 7").contains(attacker).doesNotContain("2001:db8:41d0:2100::/64");
            assertThat(service.isBanned(neighbour)).as("step 7").isFalse();
        } finally {
            Models.get(LinkedServerModel.class).find().delete();
            LinkedServerHostnames.INSTANCE.refresh();
        }
    }

    /** What this machine holds itself decides the same, and Java's own spelling of an IPv6 address hides none of it. */
    @Test
    void thisMachineIsSparedWithItsNetworkOnlyWhereItHoldsIt() {
        UpdateSystemIpAddresses.discover();
        assertThat(UpdateSystemIpAddresses.held()).as("every address, its card's name taken off")
            .allSatisfy(held -> assertThat(IpLiterals.entryRange(held)).as(held).isNotNull());
        try {
            UpdateSystemIpAddresses.holdForTests(List.of("2001:db8:77:1::5/128", "2001:db8:77:2::5/64"));
            for (String ours : List.of("2001:db8:77:1::5", "2001:db8:77:2::5", "2001:db8:77:2::6")) {
                assertThat(ProtectedVisitors.protects(ours)).as(ours).isTrue();
            }
            assertThat(ProtectedVisitors.protects("2001:db8:77:1::6")).as("a stranger beside it").isFalse();
            assertThat(BanService.protectionProblem("2001:db8:77:1::/64")).as("the network it is in")
                .isEqualTo("contains one of this installation's own addresses");
            assertThat(ProtectedVisitors.ranges()).contains("2001:db8:77:1::5/128", "2001:db8:77:2::/64");
        } finally {
            UpdateSystemIpAddresses.discover();
        }
    }

    /** Waits until what the linked servers said is taken in, and has the kernel follow it. */
    private static void settle(BanService service) throws Exception {
        assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(10))).isTrue();
        service.reconcileKernel();
    }

    /** The kernel's sets as nft keeps them: an element inside another of its set is refused, its whole call with it. */
    private static final class IntervalKernel implements NftRunner {

        private Map<String, Set<String>> sets = new HashMap<>();

        @Override
        public Result run(List<String> args, String stdin) {
            Map<String, Set<String>> next = new HashMap<>();
            this.sets.forEach((set, held) -> next.put(set, new HashSet<>(held)));
            for (String line : (stdin == null ? String.join(" ", args) : stdin).split("\n")) {
                String[] words = line.split(" ", 6);
                if (words.length < 5 || !words[1].equals("element") && !words[1].equals("set")) {
                    continue;
                }
                Set<String> held = next.computeIfAbsent(words[4], set -> new HashSet<>());
                if (words[0].equals("flush")) {
                    held.clear();
                }
                for (String member : words[1].equals("element") ? words[5].split(",") : new String[0]) {
                    String element = member.replace("{", "").trim().split(" ")[0];
                    if (words[0].equals("delete") ? !held.remove(element) : overlaps(held, element)) {
                        return new Result(1, "", "interval overlaps with an existing one");
                    }
                    if (words[0].equals("add")) {
                        held.add(element);
                    }
                }
            }
            this.sets = next;
            return new Result(0, "", "");
        }

        private static boolean overlaps(Set<String> held, String element) {
            IpRanges.Range added = IpLiterals.entryRange(element);
            return held.stream().filter(other -> !other.equals(element)).map(IpLiterals::entryRange)
                .anyMatch(other -> other.matches(added.network()) || added.matches(other.network()));
        }

        Set<String> in(String set) {
            return this.sets.getOrDefault(set, Set.of());
        }
    }

    @Test
    void protectedV6RangesAreRefusedAtTheSlash64Level() {
        BanService service = newService(false);
        // Loopback, link-local and unique-local addresses collapse into
        // protected /64s and refuse.
        for (String ip : List.of("::1", "fe80::1", "fc00::1", "fd12:3456:789a::1")) {
            assertThatThrownBy(() -> service.createBan(ip, null, BanModel.SOURCE_MANUAL,
                    null, null))
                .as("ip %s", ip)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
