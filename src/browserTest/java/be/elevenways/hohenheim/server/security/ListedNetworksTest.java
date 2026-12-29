package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The networks run by criminals over a month: read from a Spamhaus that answers well, badly or not at all, refused by a
 * recording kernel and at the proxy's question, but for those that hold an address somebody needs.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ListedNetworksTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String V6 = list(20, i -> "2a0e:" + Integer.toHexString(0x1000 + i) + "::/32", 1_797_944_204L);

    /** Eleven hundred networks of 45.0.0.0/8 and those given. */
    private static String v4(Instant made, String... more) {
        List<String> all = new ArrayList<>(List.of(more));
        for (int i = 0; i < 1100; i++) {
            all.add("45." + i / 256 + "." + i % 256 + ".0/24");
        }
        return list(all.size(), all::get, made.getEpochSecond());
    }

    private static String list(int size, IntFunction<String> network, long made) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < size; i++) {
            text.append("{\"cidr\":\"").append(network.apply(i)).append("\",\"sblid\":\"SBL").append(i)
                .append("\",\"rir\":\"ripencc\"}\n");
        }
        return text + "{\"type\":\"metadata\",\"timestamp\":" + made + ",\"size\":1,\"records\":" + size
            + ",\"copyright\":\"(c) 2026 The Spamhaus Project SLU\",\"terms\":\"https://www.spamhaus.org/drop/terms/\"}\n";
    }

    /** A kernel that takes every ruleset and counts {@link #counted} packets once it has the chain. */
    private static final class Kernel implements NftRunner {
        final List<String> rulesets = new ArrayList<>();
        long counted;

        @Override
        public Result run(List<String> args, String stdin) {
            if (args.getFirst().equals("list")) {
                return this.rulesets.isEmpty() ? new Result(1, "", "No such file or directory") : new Result(0, """
                    table inet t {
                        chain listed {
                            type filter hook prerouting priority raw; policy accept;
                            ip saddr @listed_v4 counter packets %d bytes 1 drop
                            ip6 saddr @listed_v6 counter packets 2 bytes 1 drop
                        }
                    }
                    """.formatted(this.counted), "");
            }
            this.rulesets.add(stdin);
            return new Result(0, "", "");
        }
    }

    private String four = "<html>Service unavailable</html>";
    private int asked;
    private final AtomicBoolean on = new AtomicBoolean(true);

    private ListedNetworks networks(Path folder, Kernel kernel) {
        return new ListedNetworks(() -> folder, url -> {
            this.asked++;
            if (this.four == null) {
                throw new IOException("no way out");
            }
            return url.contains("v4") ? this.four : V6;
        }, new NftService(kernel, () -> true), this.on::get);
    }

    private static void pass(Duration time) {
        Now.setOffset(Now.offset().plus(time));
    }

    @Test
    void theListIsReplacedWholeSparesWhatIsNeededAndIsLetGoAfterAMonth(@TempDir Path folder) throws Exception {
        Duration start = Now.offset();
        List<String> neverBan = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        Kernel kernel = new Kernel();
        try {
            // 1. An error page is no list: nobody is refused, and Spamhaus is left alone for three hours, by a server
            //    that started again too.
            ListedNetworks listed = this.networks(folder, kernel);
            listed.refresh();
            listed.refresh();
            this.networks(folder, kernel).refresh();
            assertThat(this.asked).as("step 1: asked once for its two files").isEqualTo(2);
            assertThat(listed.state()).as("step 1").isNull();
            assertThat(listed.refuses("45.0.7.1")).as("step 1").isFalse();
            assertThat(kernel.rulesets).as("step 1").isEmpty();

            // 2. A whole list is in force at once, in one ruleset that empties the sets and fills them; a network inside
            //    another goes in once. A network around a never-banned address, one of Cloudflare's and one somebody
            //    signed in from are left out whole.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("91.90.1.77"));
            Row person = Models.get(KnownAddressModel.class).createEmptyRow();
            person.set(KnownAddressModel.ADDRESS, "91.91.1.7");
            person.set(KnownAddressModel.SITE_ON, LocalDate.ofInstant(Now.instant(), ZoneOffset.UTC));
            Models.get(KnownAddressModel.class).save(person);
            KnownPeople.INSTANCE.forget();
            Instant made = Now.instant().minus(Duration.ofDays(2));
            String[] more = {"91.90.0.0/16", "104.16.0.0/16", "91.91.1.0/24", "45.99.0.0/16", "45.99.3.0/24"};
            this.four = v4(made, more);
            pass(Duration.ofHours(4));
            listed.refresh();
            assertThat(listed.state().networks()).as("step 2: 1,100, one wide and the IPv6 ones").isEqualTo(1121);
            assertThat(listed.state().publishedAt().getEpochSecond()).as("step 2").isEqualTo(made.getEpochSecond());
            assertThat(listed.state().leftOut().keySet()).as("step 2").containsExactlyInAnyOrder("91.90.0.0/16",
                "104.16.0.0/16", "91.91.1.0/24");
            for (String ip : List.of("45.0.7.1", "45.99.3.4", "2a0e:1001::5")) {
                assertThat(listed.refuses(ip)).as("step 2: " + ip).isTrue();
            }
            for (String ip : List.of("91.90.200.1", "104.16.1.1", "91.91.1.9", "9.9.9.9", "2a0f::1", "local")) {
                assertThat(listed.refuses(ip)).as("step 2: " + ip).isFalse();
            }
            assertThat(listed.find("45.99.200.4").network()).as("step 2").isEqualTo("45.99.0.0/16");
            assertThat(listed.find("91.90.200.1").spared().key()).as("step 2").isEqualTo("listed_spared_own");
            assertThat(listed.find("9.9.9.9")).as("step 2").isNull();
            assertThat(kernel.rulesets).as("step 2: one ruleset").singleElement().satisfies(ruleset -> {
                assertThat(ruleset.lines().filter(line -> line.startsWith("flush set"))).hasSize(2);
                assertThat(ruleset).contains("45.0.7.0/24", "45.99.0.0/16", "2a0e:1001::/32",
                    "ip saddr @listed_v4 counter drop").doesNotContain("45.99.3.0/24", "104.16.0.0", "91.9");
            });

            // 3. The next day a list cut short, one with under half of the networks, an older one and no answer replace
            //    nothing, and the kernel hears nothing.
            String whole = this.four;
            for (String bad : new String[] {whole.substring(0, whole.length() / 2),
                    list(510, i -> "45." + i / 256 + "." + i % 256 + ".0/24", Now.instant().getEpochSecond()),
                    v4(made.minus(Duration.ofDays(9)), more), whole.replace("45.0.9.0/24", "0.0.0.0/0"), null}) {
                this.four = bad;
                pass(Duration.ofHours(25));
                int before = this.asked;
                listed.refresh();
                assertThat(this.asked).as("step 3: asked").isGreaterThan(before);
                assertThat(listed.state().networks()).as("step 3").isEqualTo(1121);
            }
            assertThat(kernel.rulesets).as("step 3").hasSize(1);

            // 4. A server that starts again has the kept list in force without asking anybody.
            int before = this.asked;
            ListedNetworks again = this.networks(folder, kernel);
            again.enforce();
            assertThat(again.refuses("45.0.7.1")).as("step 4").isTrue();
            assertThat(this.asked).as("step 4").isEqualTo(before);
            assertThat(kernel.rulesets).as("step 4: the rules in place keep their count").hasSize(2).last()
                .asString().doesNotContain("add rule");

            // 5. An address protected from now on is free at once, and its network leaves the kernel.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("91.90.1.77", "45.0.7.1"));
            assertThat(again.refuses("45.0.7.1")).as("step 5: at once").isFalse();
            again.reconcile();
            assertThat(again.refuses("45.0.7.2")).as("step 5: its whole network").isFalse();
            assertThat(kernel.rulesets.getLast()).as("step 5").doesNotContain("45.0.7.0/24").contains("45.0.8.0/24");

            // 6. What the kernel counted adds up over a machine that began again, and is kept.
            long begun = again.state().stopped().packets();
            kernel.counted = 40;
            again.refresh();
            kernel.counted = 5;
            again.refresh();
            assertThat(again.state().stopped().packets()).as("step 6: 40, then 5 and 2 anew").isEqualTo(begun + 47);
            ListedNetworks later = this.networks(folder, kernel);
            later.enforce();
            assertThat(later.state().stopped().packets()).as("step 6: kept").isEqualTo(begun + 47);

            // 7. Over a week without a new one the list says it is old and stays in force; after a month it is let go.
            assertThat(later.state().old()).as("step 7: five days").isFalse();
            pass(Duration.ofDays(3));
            later.refresh();
            assertThat(later.state().old()).as("step 7: over a week").isTrue();
            assertThat(later.refuses("45.0.8.1")).as("step 7: still").isTrue();
            pass(Duration.ofDays(23));
            later.refresh();
            assertThat(later.state()).as("step 7: a month").isNull();
            assertThat(later.refuses("45.0.8.1")).as("step 7: a month").isFalse();
            assertThat(kernel.rulesets.getLast().lines()).as("step 7").hasSize(2).allMatch(line ->
                line.startsWith("flush set"));

            // 8. Spamhaus answers again and the list is back, however many it names now; switched off, nobody is refused.
            this.four = whole;
            pass(Duration.ofHours(4));
            later.refresh();
            assertThat(later.refuses("45.0.8.1")).as("step 8").isTrue();
            this.on.set(false);
            assertThat(later.refuses("45.0.8.1")).as("step 8: off, at once").isFalse();
            later.refresh();
            assertThat(kernel.rulesets.getLast()).as("step 8: off").startsWith("flush set").doesNotContain("add element");
            assertThat(Files.readString(folder.resolve("list.txt"))).as("step 8: the credit stays with the data")
                .contains("(c) 2026 The Spamhaus Project SLU");
        } finally {
            Now.setOffset(start);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, neverBan);
        }
    }
}
