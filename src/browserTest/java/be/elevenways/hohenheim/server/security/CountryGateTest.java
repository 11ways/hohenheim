package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.security.CountryRules.Rule;
import be.elevenways.hohenheim.server.cluster.SiblingWire;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.CountryNetworks;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Countries over a season: read from a spam service that answers well, badly or not at all, closed in a kernel that
 * keeps what it is told, and never closed to whoever signed in lately.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class CountryGateTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String BELGIAN = "81.82.3.4";
    private static final String CHINESE = "36.0.4.9";
    private static final String TRAVELLER = "9.8.7.6";

    /** The chains and sets a kernel would hold; each rule that counts has counted {@link #counted} packets. */
    private static final class Kernel implements NftRunner {
        final Map<String, List<String>> chains = new TreeMap<>();
        final Map<String, Set<String>> sets = new TreeMap<>();
        int calls;
        long counted;
        boolean refusing;

        @Override
        public Result run(List<String> args, String stdin) {
            if (args.getFirst().equals("list")) {
                List<String> rules = this.chains.get(args.getLast());
                return rules == null ? new Result(1, "", "No such file or directory") : new Result(0, "table inet t {\n"
                    + "chain " + args.getLast() + " {\ntype filter hook input priority -10; policy accept;\n"
                    + String.join("\n", rules).replace("counter", "counter packets " + this.counted + " bytes 1")
                    + "\n}\n}\n", "");
            }
            if (this.refusing) {
                return new Result(1, "", "Message too long");
            }
            this.calls++;
            for (String line : stdin.split("\n")) {
                String[] words = line.split(" ", 6);
                switch (words[0] + " " + words[1]) {
                    case "add chain" -> this.chains.putIfAbsent(words[4], new ArrayList<>());
                    case "flush chain" -> this.chains.get(words[4]).clear();
                    case "add rule" -> this.chains.get(words[4]).add(words[5]);
                    case "add set" -> this.sets.putIfAbsent(words[4], new TreeSet<>());
                    case "flush set" -> this.sets.get(words[4]).clear();
                    case "add element" -> this.sets.get(words[4]).addAll(List.of(
                        words[5].substring(2, words[5].length() - 2).split(", ")));
                    default -> assertThat(line).isEqualTo("add table inet " + words[3]);
                }
            }
            return new Result(0, "", "");
        }

        /** The elements of the sets a chain's rules read now. */
        Set<String> readBy(String chain, String of) {
            Set<String> elements = new TreeSet<>();
            this.sets.forEach((name, held) -> {
                if (name.contains(of) && this.chains.get(chain).stream().anyMatch(rule -> rule.contains("@" + name))) {
                    elements.addAll(held);
                }
            });
            return elements;
        }
    }

    private final Kernel kernel = new Kernel();
    private final NftService nft = new NftService(this.kernel, () -> true);
    private Instant made;
    private int chinese = 9_000;
    private int asked;

    private CountryNetworks answer(String code) throws IOException {
        this.asked++;
        if (this.made == null) {
            throw new IOException("no answer");
        }
        return new CountryNetworks(this.made, Map.of(code, IpRangeSet.ofTexts(switch (code) {
            case "BE" -> List.of("81.82.0.0-81.83.255.255", "2a02:1800::-2a02:180f:ffff:ffff:ffff:ffff:ffff:ffff");
            case "CN" -> IntStream.range(0, this.chinese).mapToObj(i -> "36." + i / 128 + "." + i % 128 * 2 + ".0-36."
                + i / 128 + "." + i % 128 * 2 + ".255").toList();
            default -> List.<String>of();
        })));
    }

    private static void set(List<String> ssh, List<String> refused) {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_COUNTRIES, ssh);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.REFUSED_COUNTRIES, refused);
    }

    private Set<String> admitted() {
        Set<String> both = this.kernel.readBy(CountryChains.CHAIN_SSH, "_admitted_");
        assertThat(this.kernel.readBy(CountryChains.CHAIN_REFUSED, "_admitted_")).containsAll(both);
        return both;
    }

    private Row link(String name, String address, LinkRole role) {
        Row row = Models.get(LinkedServerModel.class).createEmptyRow();
        row.set(LinkedServerModel.NAME, name);
        row.set(LinkedServerModel.BASE_URL, address);
        row.set(LinkedServerModel.ROLE, role.token());
        Models.get(LinkedServerModel.class).save(row);
        return row;
    }

    private static void pass(Duration time) {
        Now.setOffset(Now.offset().plus(time));
    }

    @Test
    void aCountryIsClosedByAWholeListAloneAndNeverToWhoSignedInLately(@TempDir Path folder) throws Exception {
        Duration start = Now.offset();
        CountryGate gate = new CountryGate(() -> folder, this::answer, this.nft);
        KnownPeople.INSTANCE.onNewAddress(gate::admittedChanged);
        try {
            // 1. Nothing set, nothing asked, nothing in the kernel. Belgium alone for SSH, while its networks cannot be
            //    read: SSH stays open and that is said, before it is saved too.
            gate.refresh();
            assertThat(gate.state().rules().get(Rule.SSH).problem()).as("step 1").isNull();
            assertThat(gate.shutsOut(Rule.SSH, List.of("BE"), BELGIAN).key()).as("step 1").isEqualTo("countries_ssh_unknown");
            assertThat(this.asked).as("step 1").isEqualTo(1);
            set(List.of("BE"), List.of());
            gate.refresh();
            assertThat(gate.state().rules().get(Rule.SSH)).as("step 1").satisfies(standing -> {
                assertThat(standing.countries()).isEqualTo(1);
                assertThat(standing.problem()).isEqualTo(CountryGate.Problem.NO_NETWORKS);
            });
            assertThat(this.kernel.chains).as("step 1: nobody is dropped").isEmpty();

            // 2. The networks are there: whoever is no Belgian is told before it is saved, a Belgian is not; SSH is closed
            //    to the rest on its port, IPv6 too.
            this.made = Now.instant().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(3));
            assertThat(gate.shutsOut(Rule.SSH, List.of("BE"), BELGIAN)).as("step 2").isNull();
            assertThat(gate.shutsOut(Rule.SSH, List.of("BE"), TRAVELLER).key()).as("step 2")
                .isEqualTo("countries_ssh_shuts_you");
            assertThat(gate.shutsOut(Rule.SSH, List.of("BE"), "192.168.1.4")).as("step 2: a local address").isNull();
            assertThat(gate.shutsOut(Rule.SSH, List.of(), TRAVELLER)).as("step 2: everywhere").isNull();
            gate.refresh();
            assertThat(gate.state().rules().get(Rule.SSH).problem()).as("step 2").isNull();
            assertThat(gate.state().madeAt()).as("step 2").isEqualTo(this.made);
            assertThat(this.kernel.readBy(CountryChains.CHAIN_SSH, "_ssh_")).as("step 2")
                .containsExactly("2a02:1800::-2a02:180f:ffff:ffff:ffff:ffff:ffff:ffff", "81.82.0.0-81.83.255.255");
            assertThat(this.kernel.chains.get(CountryChains.CHAIN_SSH)).as("step 2").last()
                .isEqualTo("tcp dport { 22 } tcp flags syn counter drop");
            assertThat(this.kernel.chains.get(CountryChains.CHAIN_REFUSED)).as("step 2: nobody is refused").isEmpty();
            assertThat(this.kernel.readBy(CountryChains.CHAIN_SSH, "_admitted_")).as("step 2: let in whatever")
                .contains("192.168.0.0-192.168.255.255").noneMatch(network -> network.startsWith(TRAVELLER));

            // 3. Somebody abroad signs in at a website, where anybody may make an account: SSH stays closed for him, and he
            //    is nobody the list shuts out. Over SFTP the house gave the account: SSH is open for that address
            //    once that is remembered, also after a restart, and he is counted among those a list shuts out.
            KnownPeople.INSTANCE.signedInAtSite(TRAVELLER);
            KnownPeople.INSTANCE.awaitPendingWrites();
            gate.refresh();
            assertThat(this.kernel.readBy(CountryChains.CHAIN_SSH, "_admitted_")).as("step 3: a website")
                .doesNotContain(TRAVELLER);
            assertThat(gate.shutsOut(Rule.SSH, List.of("BE"), BELGIAN)).as("step 3: a website").isNull();
            KnownPeople.INSTANCE.signedInOverSftp(TRAVELLER);
            KnownPeople.INSTANCE.awaitPendingWrites();
            KnownPeople.INSTANCE.forget();
            assertThat(this.kernel.readBy(CountryChains.CHAIN_SSH, "_admitted_")).as("step 3").contains(TRAVELLER);
            assertThat(gate.shutsOut(Rule.SSH, List.of("BE"), BELGIAN)).as("step 3").satisfies(said -> {
                assertThat(said.key()).isEqualTo("countries_ssh_shuts_others");
                assertThat(said.args().get("count")).isEqualTo(1);
            });

            // 4. China refused entirely: loaded by parts, at the websites too, but not for whoever signed in from there.
            set(List.of("BE"), List.of("CN"));
            this.kernel.counted = 7;
            gate.refresh();
            assertThat(this.kernel.readBy(CountryChains.CHAIN_REFUSED, "_refused_")).as("step 4").hasSize(9_000);
            assertThat(this.kernel.readBy(CountryChains.CHAIN_SSH, "_ssh_")).as("step 4").hasSize(2);
            assertThat(this.kernel.sets.entrySet().stream().filter(set -> set.getKey().contains("_refused_"))
                .mapToInt(set -> set.getValue().size()).sum()).as("step 4: once").isEqualTo(9_000);
            assertThat(gate.refuses(CHINESE)).as("step 4").isTrue();
            assertThat(gate.refuses(BELGIAN)).as("step 4").isFalse();
            assertThat(gate.refusesAt(BELGIAN, Set.of("BE"))).as("step 4: at one website").isTrue();
            assertThat(gate.refusesAt(TRAVELLER, Set.of("BE"))).as("step 4: at one website").isFalse();
            KnownPeople.INSTANCE.signedInAtSite("36.0.8.9");
            KnownPeople.INSTANCE.awaitPendingWrites();
            assertThat(gate.refuses("36.0.8.9")).as("step 4: signed in").isFalse();
            assertThat(this.kernel.readBy(CountryChains.CHAIN_REFUSED, "_admitted_")).as("step 4").contains("36.0.8.9");
            assertThat(gate.shutsOut(Rule.REFUSED, List.of("CN"), CHINESE).args().get("count")).as("step 4").isEqualTo(1);

            // 4b. A server that answers DNS keeps port 53 open to a refused country, before anything is dropped.
            assertThat(this.kernel.chains.get(CountryChains.CHAIN_REFUSED)).as("step 4b: no DNS here")
                .noneMatch(rule -> rule.contains("dport"));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, true);
            try {
                gate.refresh();
                List<String> rules = this.kernel.chains.get(CountryChains.CHAIN_REFUSED);
                assertThat(rules).as("step 4b").contains("udp dport { 53 } accept", "tcp dport { 53 } accept");
                assertThat(rules.indexOf("tcp dport { 53 } accept")).as("step 4b")
                    .isLessThan(rules.indexOf(rules.stream().filter(rule -> rule.endsWith("drop")).findFirst().orElseThrow()));
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.ENABLED, false);
            }

            // 4c. A master's two servers stand in the refused country and outside those SSH is for: both are let in here.
            Row kuifje = this.link("Kuifje", "https://36.0.20.1", LinkRole.MANAGES);
            Row feeny = this.link("Feeny", "https://36.0.22.1", LinkRole.MANAGES);
            assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(10))).as("step 4c").isTrue();
            gate.refresh();
            assertThat(this.admitted()).as("step 4c: at the master").contains("36.0.20.1", "36.0.22.1");
            assertThat(gate.refuses("36.0.20.1")).as("step 4c").isFalse();

            // 4d. Seen from Kuifje: the master told it of Feeny alone. Its firewall lets in the master and Feeny, though it
            //     is linked to the master only, and nobody else; once the link is gone both are strangers again.
            Object told = SiblingWire.toldTo(kuifje);
            assertThat(told).as("step 4d").isEqualTo(List.of("https://36.0.22.1"));
            assertThat(SiblingWire.toldTo(null)).as("step 4d: nobody it manages").isEqualTo(List.of());
            Models.get(LinkedServerModel.class).find().delete();
            this.link("Robbedoes", "https://36.0.24.1", LinkRole.MANAGED_BY);
            SiblingWire.heard(told);
            assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(10))).as("step 4d").isTrue();
            gate.refresh();
            assertThat(this.admitted()).as("step 4d: at a linked server").contains("36.0.22.1", "36.0.24.1")
                .doesNotContain("36.0.20.1");
            SiblingWire.heard(null);
            LinkedServerHostnames.INSTANCE.refresh();
            gate.admittedChanged();
            assertThat(this.admitted()).as("step 4d: an older master says nothing").contains("36.0.22.1");
            Models.get(LinkedServerModel.class).find().delete();
            LinkedServerHostnames.INSTANCE.refresh();
            gate.admittedChanged();
            assertThat(this.admitted()).as("step 4d: unlinked").doesNotContain("36.0.22.1", "36.0.24.1");

            // 4e. A firewall that refuses the next list keeps the one before, and that is said; the count is not doubled.
            long before4e = gate.state().rules().get(Rule.REFUSED).stopped().packets();
            this.kernel.refusing = true;
            set(List.of("BE"), List.of("BE", "CN"));
            gate.refresh();
            gate.refresh();
            assertThat(gate.state().rules().get(Rule.SSH).problem()).as("step 4e").isEqualTo(CountryGate.Problem.NOT_TAKEN);
            assertThat(this.kernel.readBy(CountryChains.CHAIN_REFUSED, "_refused_")).as("step 4e").hasSize(9_000);
            assertThat(gate.state().rules().get(Rule.REFUSED).stopped().packets()).as("step 4e").isEqualTo(before4e);
            this.kernel.refusing = false;
            set(List.of("BE"), List.of("CN"));
            gate.refresh();
            assertThat(gate.state().rules().get(Rule.SSH).problem()).as("step 4e: taken").isNull();

            // 5. A day later no answer, half of a country, or an older list replaces nothing; the kernel hears nothing.
            Instant good = this.made;
            this.kernel.counted = 12;
            for (int bad = 0; bad < 3; bad++) {
                pass(Duration.ofHours(25));
                this.made = bad == 0 ? null : bad == 1 ? good.plusSeconds(60) : good.minusSeconds(60);
                this.chinese = bad == 1 ? 4_000 : 9_000;
                int before = this.asked;
                int calls = this.kernel.calls;
                gate.refresh();
                assertThat(this.asked).as("step 5: asked").isGreaterThan(before);
                assertThat(gate.state().madeAt()).as("step 5: " + bad).isEqualTo(good);
                assertThat(this.kernel.calls).as("step 5: " + bad).isEqualTo(calls);
            }
            assertThat(gate.state().rules().get(Rule.REFUSED).stopped().packets()).as("step 5: counted")
                .isGreaterThanOrEqualTo(10);

            // 6. Started again without an answer, what is kept is in force, and the count goes on.
            this.made = null;
            long stopped = gate.state().rules().get(Rule.REFUSED).stopped().packets();
            gate = new CountryGate(() -> folder, this::answer, this.nft);
            gate.enforce();
            assertThat(gate.refuses(CHINESE)).as("step 6").isTrue();
            assertThat(gate.state().rules().get(Rule.REFUSED).stopped().packets()).as("step 6").isEqualTo(stopped);
            assertThat(this.kernel.readBy(CountryChains.CHAIN_REFUSED, "_refused_")).as("step 6").hasSize(9_000);

            // 7. Two months without a newer list: SSH is open again and nobody is refused, which is said.
            pass(CountryGate.LET_GO);
            gate.refresh();
            assertThat(gate.state().rules().get(Rule.SSH).problem()).as("step 7").isEqualTo(CountryGate.Problem.TOO_OLD);
            assertThat(this.kernel.chains.get(CountryChains.CHAIN_SSH)).as("step 7").isEmpty();
            assertThat(this.kernel.chains.get(CountryChains.CHAIN_REFUSED)).as("step 7").isEmpty();
            assertThat(gate.refuses(CHINESE)).as("step 7").isFalse();

            // 8. Without the firewall SSH cannot be closed at all.
            assertThat(new CountryGate(() -> folder, this::answer, new NftService(this.kernel, () -> false)).state()
                .rules().get(Rule.SSH).problem()).as("step 8").isEqualTo(CountryGate.Problem.NO_FIREWALL);
        } finally {
            set(List.of(), List.of());
            Models.get(LinkedServerModel.class).find().delete();
            LinkedServerHostnames.INSTANCE.refresh();
            Now.setOffset(start);
        }
    }
}
