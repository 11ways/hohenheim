package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.security.FlowAccounting;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.traffic.AppDestinations;

import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.elevenways.hohenheim.server.security.FlowAccounting.Counter.CONNECTIONS;
import static be.elevenways.hohenheim.server.security.FlowAccounting.Counter.RECEIVED;
import static be.elevenways.hohenheim.server.security.FlowAccounting.Counter.SENT;
import static be.elevenways.hohenheim.server.security.FlowAccounting.Via.HOST;
import static be.elevenways.hohenheim.server.security.FlowAccounting.Via.THROUGH;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A fake of one host's kernel as the destination reader sees it: the policy table's listing as nft renders it, built
 * from accounting sets and their counted elements, and every ruleset the applier hands it, applied to that state.
 *
 * AIDEV-NOTE: the listing is rendered in the shape nft 1.1 prints (measured: tabs, one element per line after the
 * first, "counter packets N bytes M expires T"); AppDestinationsTest also reads the older counter-after-expiry order.
 * A ruleset applies its add, flush and delete of sets, chains and rules, so a sweep that does not converge shows. A
 * chain listing answers absent, so a teardown's isolation chain removal is an observed no-op, unless the kernel was
 * made {@link #listingChains}: then a chain is listed with the hook it was added with, as a read-back reads it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DestinationKernel implements NftRunner {

    /** Another app's container on the same server, as {@link #counted} counts it. */
    public static final String NEIGHBOUR_ADDRESS = "172.31.2.2";

    /** The database the app's link joins in {@link #counted}; no record of it, so it reads as the app's database. */
    public static final int DATABASE = 990_001;

    private final Map<String, Map<String, String>> sets = new LinkedHashMap<>();
    private final Map<String, List<String>> chains = new LinkedHashMap<>();
    private final List<String> applied = new ArrayList<>();
    private int listings;
    private String failure;
    private boolean table = true;
    private boolean listsChains;
    private final Map<String, String> hooks = new LinkedHashMap<>();

    /** @return the production applier over this fake kernel, enforcement on */
    public WorkloadNetworkPolicy policy() {
        return new WorkloadNetworkPolicy(this, () -> true);
    }

    /**
     * Counts the app's destinations through the real reader into the store: a fake kernel, a plan the sweep would
     * publish, one baseline reading and one that grew.
     *
     * @return the fake kernel, whose counters a caller may grow for a next reading
     */
    public static DestinationKernel counted(Deque<Runnable> cleanUp, int app, int neighbour) {
        WorkloadNetwork own = new WorkloadNetwork("hohenheim-journey-" + app + "-net", "172.31.1.0/24", "172.31.1.1",
            "fd00:31:1::/64");
        WorkloadNetwork link = new WorkloadNetwork("hohenheim-journey-" + app + "-link-net", "172.31.9.0/24",
            "172.31.9.1", null);
        String ownKey = WorkloadNetworkPolicy.chainKey(own.name());
        String linkKey = WorkloadNetworkPolicy.chainKey(link.name());
        DestinationKernel kernel = new DestinationKernel().accounting(own).accounting(link);
        WorkloadNetworkPolicy policy = kernel.policy();
        WorkloadNetworkPolicy.overrideForTest(policy);
        cleanUp.push(() -> {
            WorkloadNetworkPolicy.overrideForTest(null);
            AppDestinations.retain(Set.of());
        });
        AppDestinations.Plan plan = new AppDestinations.Plan(99_000 + app, "journey-host",
            Map.of(ownKey, new AppDestinations.Accounted(own, app, null),
                linkKey, new AppDestinations.Accounted(link, app, DATABASE)),
            Map.of("172.31.1.2", new AppDestinations.Party(app, null),
                "172.31.9.2", new AppDestinations.Party(app, null),
                "172.31.9.3", new AppDestinations.Party(null, DATABASE),
                NEIGHBOUR_ADDRESS, new AppDestinations.Party(neighbour, null)),
            Set.of("tcp/443"), Map.of());
        AppDestinations.reconcile(policy, plan);
        AppDestinations.readAll();
        kernel.element(THROUGH, SENT, ownKey, "172.31.1.2", "93.184.216.34", "tcp", 443, 20, 1_500)
            .element(THROUGH, RECEIVED, ownKey, "172.31.1.2", "93.184.216.34", "tcp", 443, 30, 9_000)
            .element(THROUGH, CONNECTIONS, ownKey, "172.31.1.2", "93.184.216.34", "tcp", 443, 2, 120)
            .element(THROUGH, SENT, ownKey, "172.31.1.2", NEIGHBOUR_ADDRESS, "tcp", 8080, 3, 600)
            .element(HOST, SENT, ownKey, "172.31.1.2", "203.0.113.10", "tcp", 443, 2, 200)
            .element(THROUGH, SENT, linkKey, "172.31.9.2", "172.31.9.3", "tcp", 5432, 4, 400)
            .element(THROUGH, RECEIVED, linkKey, "172.31.9.2", "172.31.9.3", "tcp", 5432, 4, 800);
        assertThat(AppDestinations.readAll()).as("the reading that grew counts four destinations").isEqualTo(4);
        assertThat(FlowAccounting.parse(kernel.render()).counted()).hasSize(7);
        return kernel;
    }

    /** Adds a network's accounting, its sets empty and its chains with exactly the rules the applier writes. */
    public DestinationKernel accounting(WorkloadNetwork network) {
        String key = WorkloadNetworkPolicy.chainKey(network.name());
        for (FlowAccounting.Family family : FlowAccounting.families(network)) {
            for (FlowAccounting.Via via : FlowAccounting.Via.values()) {
                for (FlowAccounting.Counter counter : FlowAccounting.Counter.values()) {
                    this.sets.putIfAbsent(FlowAccounting.setName(via, counter, family, key), new LinkedHashMap<>());
                }
            }
        }
        FlowAccounting.rules(network).forEach((chain, rules) -> this.chains.put(chain, new ArrayList<>(rules)));
        this.table = true;
        return this;
    }

    /** Removes every set and chain of the kernel: a reboot, or a table flushed by another tool. */
    public DestinationKernel clear() {
        this.sets.clear();
        this.chains.clear();
        return this;
    }

    /** Makes a chain listing answer the chain as nft renders it, with the hook it was added with, or absent. */
    public DestinationKernel listingChains() {
        this.listsChains = true;
        return this;
    }

    /** @return the rules of one chain as applied, null for a chain the kernel does not hold */
    public List<String> chain(String name) {
        return this.chains.get(name);
    }

    /**
     * Sets one element's counter, creating its set when the network's accounting did not.
     *
     * @param key the network's chain key
     */
    public DestinationKernel element(FlowAccounting.Via via, FlowAccounting.Counter counter, String key,
                                     String source, String destination, String protocol, int port, long packets,
                                     long bytes) {
        FlowAccounting.Family family = source.indexOf(':') >= 0 ? FlowAccounting.Family.V6
            : FlowAccounting.Family.V4;
        String prefix = source + " . " + destination + " . " + protocol + " . " + port;
        this.sets.computeIfAbsent(FlowAccounting.setName(via, counter, family, key), ignored -> new LinkedHashMap<>())
            .put(prefix, prefix + " counter packets " + packets + " bytes " + bytes + " expires 14m58s310ms");
        return this;
    }

    /** Removes one element, as its expiry does. */
    public DestinationKernel expire(FlowAccounting.Via via, FlowAccounting.Counter counter, String key,
                                    String source, String destination, String protocol, int port) {
        FlowAccounting.Family family = source.indexOf(':') >= 0 ? FlowAccounting.Family.V6
            : FlowAccounting.Family.V4;
        Map<String, String> elements = this.sets.get(FlowAccounting.setName(via, counter, family, key));
        if (elements != null) {
            elements.remove(source + " . " + destination + " . " + protocol + " . " + port);
        }
        return this;
    }

    /** Makes every listing fail with this text, null to answer again. */
    public DestinationKernel failing(String text) {
        this.failure = text;
        return this;
    }

    /** @return every ruleset handed to {@code nft -f -}, in order */
    public List<String> applied() {
        return this.applied;
    }

    /** @return how many table listings were asked */
    public int listings() {
        return this.listings;
    }

    /** @return the table as nft lists it */
    public String render() {
        StringBuilder out = new StringBuilder("table inet ").append(WorkloadNetworkPolicy.table()).append(" {\n");
        this.sets.forEach((set, elements) -> {
            out.append("\tset ").append(set).append(" {\n")
                .append("\t\ttype ipv4_addr . ipv4_addr . inet_proto . inet_service\n")
                .append("\t\tsize 16384\t# count ").append(elements.size()).append('\n')
                .append("\t\tflags dynamic,timeout\n\t\tcounter\n\t\ttimeout 15m\n");
            if (!elements.isEmpty()) {
                out.append("\t\telements = { ").append(String.join(",\n\t\t\t     ", elements.values()))
                    .append(" }\n");
            }
            out.append("\t}\n\n");
        });
        this.chains.forEach((chain, rules) -> {
            out.append("\tchain ").append(chain).append(" {\n")
                .append("\t\ttype filter hook forward priority filter + 10; policy accept;\n");
            for (String rule : rules) {
                out.append("\t\t").append(rule).append('\n');
            }
            out.append("\t}\n\n");
        });
        return out.append("}\n").toString();
    }

    @Override
    public Result run(List<String> nftArgs, String stdin) {
        if (nftArgs.equals(List.of("-f", "-"))) {
            this.applied.add(stdin);
            for (String line : stdin.split("\n")) {
                apply(line.split(" ", 6));
            }
            return new Result(0, "", "");
        }
        if (nftArgs.size() >= 2 && nftArgs.get(0).equals("list") && nftArgs.get(1).equals("table")) {
            this.listings++;
            if (this.failure != null) {
                return new Result(1, "", this.failure);
            }
            return this.table ? new Result(0, render(), "") : new Result(1, "", "Error: No such file or directory");
        }
        if (this.listsChains && nftArgs.size() == 5 && nftArgs.get(0).equals("list") && nftArgs.get(1).equals("chain")) {
            List<String> rules = this.chains.get(nftArgs.get(4));
            if (rules == null) {
                return new Result(1, "", "Error: No such file or directory");
            }
            StringBuilder out = new StringBuilder("table ").append(nftArgs.get(2)).append(' ').append(nftArgs.get(3))
                .append(" {\n\tchain ").append(nftArgs.get(4)).append(" {\n\t\ttype filter hook ")
                .append(this.hooks.getOrDefault(nftArgs.get(4), "forward"))
                .append(" priority filter - 10; policy accept;\n");
            for (String rule : rules) {
                out.append("\t\t").append(rule).append('\n');
            }
            return new Result(0, out.append("\t}\n}\n").toString(), "");
        }
        return new Result(1, "", "Error: No such file or directory");
    }

    /** Applies one ruleset line, its words up to the rule: command, object, family, table, name, rest. */
    private void apply(String[] words) {
        if (words.length >= 2 && (words[0] + " " + words[1]).equals("add table")) {
            this.table = true;
        }
        if (words.length >= 2 && (words[0] + " " + words[1]).equals("delete table")) {
            this.table = false;
            clear();
        }
        if (words.length < 5) {
            return;
        }
        String name = words[4];
        switch (words[0] + " " + words[1]) {
            case "add set" -> this.sets.putIfAbsent(name, new LinkedHashMap<>());
            case "add chain" -> {
                this.chains.putIfAbsent(name, new ArrayList<>());
                if (words.length == 6 && words[5].contains("hook ")) {
                    this.hooks.put(name, words[5].replaceFirst("^.*hook (\\S+).*$", "$1"));
                }
            }
            case "flush chain" -> this.chains.computeIfPresent(name, (chain, rules) -> new ArrayList<>());
            // nft takes an interface name bare (the ruleset is written without quotes) and lists it quoted, and lists
            // the word "ne" as "!=".
            case "add rule" -> this.chains.computeIfAbsent(name, chain -> new ArrayList<>())
                .add(words[5].replaceAll("\\b([io]ifname) (ne )?([^\\s\"{]+)", "$1 $2\"$3\"")
                    .replace(" ne ", " != "));
            case "delete chain" -> {
                this.chains.remove(name);
                this.hooks.remove(name);
            }
            case "delete set" -> this.sets.remove(name);
            default -> { }
        }
    }
}
