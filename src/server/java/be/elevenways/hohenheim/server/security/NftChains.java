package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * THE kernel-truth half of every isolation policy: read one base chain back out of
 * nftables, decide whether it carries what we applied, and delete it when the workload
 * goes away.
 *
 * AIDEV-NOTE: extracted 2026-08-06 so the network-keyed applier
 * ({@link WorkloadNetworkPolicy}) and the uid-keyed one ({@link ProcessNetworkPolicy})
 * cannot drift on the three distinctions that make this verification worth anything:
 * ABSENT is not UNREADABLE ("No such file or directory" is an observation, every other
 * nft failure is a refusal to answer and throws), EXISTS is not HOOKED (a chain without
 * its hook filters nothing), and "nft exited 0" is not "the rule is in the kernel". Both
 * owners keep their own refusal WORDING -- the subject differs ("deploy 'net'" vs
 * "start site 'x'") and operators grep for it -- so the prefix travels in, the semantics
 * do not.
 *
 * AIDEV-NOTE: listing takes NO numeric flag, and that is a decision, not an omission.
 * Any {@code -n} level makes nft render symbolic values numerically -- measured: {@code ct
 * state established,related} comes back as {@code ct state 0x2,0x4} -- so a flag added to
 * force numeric uids would break the comparison for every chain that has a conntrack rule,
 * which is all of them. What the flag would have protected against is documented where it
 * matters, on {@link ProcessNetworkPolicy}.
 */
final class NftChains {

    /**
     * One lock per (kernel, table), shared by EVERY NftChains instance.
     *
     * AIDEV-NOTE: this is what makes {@link #removeTableIfEmpty} safe against a concurrent
     * deploy. It lists the table, finds it empty and deletes it -- and a {@code delete table}
     * takes whatever is in the table at that moment with it, so an apply that landed between
     * the list and the delete lost its freshly verified chains and the workload ran
     * unisolated until the next verifier sweep. nft has no conditional delete, so every
     * mutation of one table (apply, chain removal, table removal) runs under this lock.
     * Static and keyed by {@link NftRunner#kernel()}, because appliers are built per call
     * ({@code WorkloadNetworkPolicy.forHost}) and two instances aimed at one host must still
     * exclude each other. It serializes this JVM only; two controllers never share a table.
     */
    private static final ConcurrentHashMap<String, ReentrantLock> TABLE_LOCKS =
        new ConcurrentHashMap<>();

    /** One mutation of the table, run under its lock. */
    interface TableMutation<T> {
        T run() throws IOException;
    }

    private final @NonNull NftRunner runner;
    private final @NonNull String family;
    private final @NonNull Supplier<String> table;

    /**
     * AIDEV-NOTE: the table is a SUPPLIER, never a captured string. Table names carry the
     * controller identity token, which resolves through the CURRENT datasource -- so
     * capturing it at construction let a policy object built under one datasource read
     * back from a different controller's table than the one it had just written to, and
     * report "the chain does not exist in the kernel" for a chain that did. It also made
     * the appliers' static PRODUCTION instances resolve an identity at class-load, before
     * any database existed. Resolve at every use, never once.
     */
    NftChains(@NonNull NftRunner runner, @NonNull Supplier<String> table) {
        this(runner, "inet", table);
    }

    /** @param family the table's nft family: {@code inet}, or {@code bridge} for frames a host bridge passes on */
    NftChains(@NonNull NftRunner runner, @NonNull String family, @NonNull Supplier<String> table) {
        this.runner = runner;
        this.family = family;
        this.table = table;
    }

    /** @return the table's nft family */
    @NonNull String family() {
        return this.family;
    }

    /**
     * Run one mutation of this table while no other mutation of the same table on the same
     * kernel can interleave with it; reentrant, so a mutation may nest the ones below.
     */
    <T> T exclusively(@NonNull TableMutation<T> mutation) throws IOException {
        ReentrantLock lock = TABLE_LOCKS.computeIfAbsent(
            this.runner.kernel() + ' ' + this.family + ' ' + this.table.get(), ignored -> new ReentrantLock());
        lock.lock();
        try {
            return mutation.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return whether a failed listing observed the chain or table absent: nft says so, or a helper older than the
     *         bridge tables refuses the bridge family, which its nft-apply refuses too, so it never wrote one
     */
    private boolean absent(NftRunner.@NonNull Result listed) {
        return listed.failureText().contains("No such file or directory")
            || ("bridge".equals(this.family) && listed.failureText().contains(PrivilegedHelper.TOO_OLD));
    }

    /**
     * The kernel's own rendering of one chain as normalized lines, or null when the chain
     * (or the whole table) does not exist.
     *
     * @throws IOException when nft fails for any reason other than absence
     */
    @Nullable List<String> read(@NonNull String chain) throws IOException {
        NftRunner.Result listed = this.runner.run(
            List.of("list", "chain", this.family, this.table.get(), chain), null);
        if (!listed.ok()) {
            if (absent(listed)) {
                return null;   // observed absent (the whole point of a kernel-truth check)
            }
            throw new IOException("Could not read back the network policy chain '" + chain
                + "' (exit " + listed.exitCode() + "): " + listed.failureText());
        }
        List<String> present = new ArrayList<>();
        for (String line : listed.stdout().split("\n")) {
            present.add(normalized(line));
        }
        return present;
    }

    /** @return one line of nft's listing as the policy owners compare it: trimmed, its runs of whitespace one space */
    static @NonNull String normalized(@NonNull String line) {
        return line.trim().replaceAll("\\s+", " ");
    }

    boolean exists(@NonNull String chain) throws IOException {
        return read(chain) != null;
    }

    /** Whether the chain exists, hooks the given hook, and carries every expected rule. */
    boolean satisfies(@NonNull String chain, @NonNull String hook,
                      @NonNull List<String> expected) throws IOException {
        List<String> present = read(chain);
        return present != null && hooked(present, hook) && present.containsAll(expected);
    }

    /** Whether the chain exists, hooks the given hook, and carries the expected rules and nothing else, in order. */
    boolean carriesExactly(@NonNull String chain, @NonNull String hook,
                           @NonNull List<String> expected) throws IOException {
        return expected.equals(rules(chain, hook));
    }

    /**
     * The rules one chain carries as the kernel lists them.
     *
     * @return the rule lines in the kernel's order, null when the chain (or its table) is absent or not hooked into
     *         {@code hook}
     * @throws IOException when nft fails for any reason other than absence
     */
    @Nullable List<String> rules(@NonNull String chain, @NonNull String hook) throws IOException {
        List<String> present = read(chain);
        return present == null || !hooked(present, hook) ? null : rulesOf(present, hook);
    }

    /**
     * Re-list one chain and require every rule we applied to be present in the kernel's own
     * rendering of it.
     *
     * @param refusal the caller's refusal prefix, e.g. {@code REFUSED to deploy 'x'}
     * @return the chain's rules as the kernel lists them, in its order: every expected rule, perhaps not only them
     * @throws UnverifiedChain when the chain is absent, unhooked, unreadable, or incomplete
     */
    @NonNull List<String> verify(@NonNull String refusal, @NonNull String chain, @NonNull String hook,
                                 @NonNull List<String> expected) throws UnverifiedChain {
        List<String> present;
        try {
            present = read(chain);
        } catch (IOException unreadable) {
            throw new UnverifiedChain(refusal + ": nft accepted the policy but the " + hook
                + " chain '" + chain + "' cannot be read back: " + unreadable.getMessage());
        }
        if (present == null) {
            throw new UnverifiedChain(refusal + ": nft accepted the policy but the " + hook
                + " chain '" + chain + "' does not exist in the kernel. Something on this"
                + " host is flushing our table.");
        }
        if (!hooked(present, hook)) {
            throw new UnverifiedChain(refusal + ": chain '" + chain + "' exists but is not hooked"
                + " into " + hook + "; it would filter nothing. Kernel state: "
                + String.join(" | ", present));
        }
        for (String rule : expected) {
            if (!present.contains(rule)) {
                throw new UnverifiedChain(refusal + ": nft reported success but the kernel does not"
                    + " carry the rule '" + rule + "' in chain '" + chain + "'. Something on"
                    + " this host is flushing our table. Kernel state: "
                    + String.join(" | ", present));
            }
        }
        return rulesOf(present, hook);
    }

    /**
     * Flush and delete one chain, VERIFIED absent afterwards; a chain that was never
     * applied is an observed no-op.
     *
     * @throws IOException when nft refuses, or the chain survives the delete
     */
    void remove(@NonNull String chain) throws IOException {
        exclusively(() -> {
            removeLocked(chain);
            return null;
        });
    }

    private void removeLocked(@NonNull String chain) throws IOException {
        if (!exists(chain)) {
            return;
        }
        NftRunner.Result removed = this.runner.run(List.of("-f", "-"),
            "flush chain " + this.family + " " + this.table.get() + ' ' + chain + '\n'
                + "delete chain " + this.family + " " + this.table.get() + ' ' + chain + '\n');
        if (!removed.ok()) {
            throw new IOException("Could not remove the network policy chain '" + chain
                + "' (exit " + removed.exitCode() + "): " + removed.failureText());
        }
        if (exists(chain)) {
            throw new IOException("The network policy chain '" + chain + "' still exists"
                + " after nft reported a successful delete; the kernel state of this host"
                + " is not what nft says it is.");
        }
    }

    /**
     * Delete the table itself once it holds nothing at all -- the other half of
     * {@link #remove}, without which a host accumulates one empty table per namespace
     * forever.
     *
     * AIDEV-NOTE: OBSERVED, not theoretical: two empty {@code hohenheim_net_<namespace>}
     * tables were found and removed by hand on daystrom 2026-08-23, one per namespace that
     * had ever run a workload. {@link #remove} deletes chains by name and stops there, so
     * the table survives every workload it ever held.
     *
     * AIDEV-NOTE: the emptiness test is what makes this SAFE rather than a sweep, and it
     * is not paranoia -- this table is shared by TWO owners
     * ({@link WorkloadNetworkPolicy} keyed on networks, {@link ProcessNetworkPolicy} keyed
     * on uids, same {@code table()}), so a host running a container workload and a host
     * process at once has both families in it. Anything the kernel still renders inside
     * the table body -- another owner's chain, a set, a map, a live rule -- aborts the
     * delete, so the table can only ever go when the LAST thing in it went. It is also why
     * this is never "delete the table when I removed my chains": that is exactly the
     * blanket sweep that would strip a live namespace of its policy.
     *
     * @throws IOException when nft refuses the delete, or the table survives it
     */
    void removeTableIfEmpty() throws IOException {
        exclusively(() -> {
            removeTableIfEmptyLocked();
            return null;
        });
    }

    private void removeTableIfEmptyLocked() throws IOException {

        String table = this.table.get();
        NftRunner.Result listed = this.runner.run(
            List.of("list", "table", this.family, table), null);

        if (!listed.ok()) {
            if (absent(listed)) {
                return;   // observed absent: the outcome this method exists for
            }
            throw new IOException("Could not read back the policy table '" + table
                + "' (exit " + listed.exitCode() + "): " + listed.failureText());
        }

        for (String line : listed.stdout().split("\n")) {
            String rendered = line.trim();
            // The kernel renders the table as `table <family> <name> {` ... `}`; ANY other
            // declaration line means something still lives in it. Unrecognised content
            // keeps the table, which is the fail-closed direction here.
            if (rendered.isEmpty() || rendered.equals("}")
                    || rendered.startsWith("table " + this.family + " " + table)) {
                continue;
            }
            return;
        }

        NftRunner.Result removed = this.runner.run(List.of("-f", "-"),
            "delete table " + this.family + " " + table + '\n');

        if (!removed.ok()) {
            throw new IOException("Could not remove the empty policy table '" + table
                + "' (exit " + removed.exitCode() + "): " + removed.failureText());
        }

        NftRunner.Result after = this.runner.run(List.of("list", "table", this.family, table), null);

        if (after.ok()) {
            throw new IOException("The policy table '" + table + "' still exists after nft"
                + " reported a successful delete; the kernel state of this host is not what"
                + " nft says it is.");
        }
    }

    private static boolean hooked(@NonNull List<String> present, @NonNull String hook) {
        return present.stream().anyMatch(line -> line.startsWith("type filter hook " + hook + " ")
            && line.contains("policy accept"));
    }

    /**
     * The rule lines of one listed chain: everything after its hook line up to the brace that closes the chain, each
     * {@link #uncounted}.
     *
     * AIDEV-NOTE: the kernel renders the table line, the chain line, the hook line, the rules, then the two closing
     * braces; a rule line is never a lone brace, so the first one ends the rules.
     */
    private static @NonNull List<String> rulesOf(@NonNull List<String> present, @NonNull String hook) {
        List<String> rules = new ArrayList<>();
        boolean inRules = false;
        for (String line : present) {
            if (!inRules) {
                inRules = line.startsWith("type filter hook " + hook + " ");
                continue;
            }
            if (line.equals("}")) {
                break;
            }
            if (!line.isEmpty()) {
                rules.add(uncounted(line));
            }
        }
        return rules;
    }

    /**
     * @return one normalized rule line with what the kernel counted left out ({@code counter packets 3 bytes 180} reads
     *         {@code counter}): a policy check judges the rules, never what the kernel counts by itself
     */
    static @NonNull String uncounted(@NonNull String line) {
        return COUNTED.matcher(line).replaceAll("counter");
    }

    private static final Pattern COUNTED = Pattern.compile("\\bcounter packets \\d+ bytes \\d+");
}
