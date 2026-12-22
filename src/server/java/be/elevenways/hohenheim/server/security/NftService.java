package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.http.DefaultPorts;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Kernel-level ban enforcement via nftables: Hohenheim owns the
 * {@code inet hohenheim} table with per-protocol timeout sets and ONE drop
 * rule per family scoped to the configured TCP ports (never every port --
 * the unscoped-fail2ban-jail incident is the reason this scoping exists).
 * Auto-bans get per-element timeouts so the KERNEL expires them; the bans
 * table stays the source of truth via {@link #resync}.
 *
 * All nft failures are logged loudly but NEVER thrown: dev machines without
 * sudo/nft must run fine, which is also why everything is gated on the
 * {@code security.bans.nftables_enabled}-style setting
 * ({@code security.nftables_enabled}, default false).
 *
 * AIDEV-NOTE: this class's NEVER-THROW contract is a BAN-enforcement decision and
 * must not be reused for anything a workload's isolation depends on -- a policy
 * materialized through here returns normally on a host where nothing was applied.
 * {@link WorkloadNetworkPolicy} is the throwing, read-back-verifying applier; it shares
 * the {@link NftRunner} seam and nothing else.
 *
 * AIDEV-NOTE: commands run as ROOT through {@link NftRunner.Sudo} (the privileged helper's
 * nft verbs, confined to {@code inet hohenheim_*} tables), deliberately NOT through
 * SystemUsers.execution (which exists to DROP privilege and refuses uid 0). nft only works
 * as root. On nft 0.9.x (Debian 11) {@code add table/chain/set}
 * are idempotent for identical definitions, but {@code add rule} APPENDS, so
 * setup flushes the owned chain before re-adding the rules.
 */
public class NftService {

    /** Base name of the ban table; the live name is namespaced per controller. */
    static final String TABLE_BASE = "hohenheim";

    /**
     * The ban table's real name, {@code hohenheim_<controller token>}.
     *
     * AIDEV-NOTE: namespaced because this table is FLUSHED wholesale. Two controllers
     * sharing one kernel would have each other's ban sets wiped by the other's setup().
     */
    static String table() {
        return ControllerScope.nftName(TABLE_BASE);
    }
    static final String CHAIN = "banned";
    static final String SET_V4 = "banned_v4";
    static final String SET_V6 = "banned_v6";

    /**
     * The SSH-scoped sets, programmed by the port-22 rule pair.
     *
     * AIDEV-NOTE: a SECOND set rather than more ports on the first, and that is the
     * design, not an implementation detail. {@code security.nftables_ports} exists to keep
     * the web drop rule off ports other services depend on, so an SSH brute-forcer cannot
     * be added to it without locking every one of ITS members out of port 22 as well.
     * Which set a ban lands in is the {@code bans.scope} column, decided once at creation
     * and switched on exhaustively here -- see {@link BanScope}.
     */
    static final String SET_SSH_V4 = "banned_ssh_v4";
    static final String SET_SSH_V6 = "banned_ssh_v6";

    private final NftRunner runner;
    private final BooleanSupplier enabled;

    public NftService() {
        this(new NftRunner.Sudo(),
            () -> HohenheimSettings.isOn(HohenheimSettings.Security.NFTABLES_ENABLED));
    }

    /** Test constructor: inject the executor and the enable gate. */
    public NftService(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled) {
        this.runner = runner;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled.getAsBoolean();
    }

    /**
     * Idempotent boot setup: create the owned table, chain and timeout sets,
     * then flush the chain and re-add the two port-scoped drop rules.
     */
    public synchronized void setup(@NonNull List<Integer> ports, @NonNull List<Integer> sshPorts) {
        if (!isEnabled()) {
            return;
        }
        String portSet = portSetLiteral(ports);
        String sshPortSet = portSetLiteral(sshPorts, List.of(SSH_PORT));
        run(List.of("add", "table", "inet", table()));
        run(List.of("add", "chain", "inet", table(), CHAIN,
            "{ type filter hook input priority -10 ; policy accept ; }"));
        run(List.of("add", "set", "inet", table(), SET_V4,
            "{ type ipv4_addr ; flags timeout ; }"));
        // interval: v6 bans are /64 prefixes, and prefix elements need it.
        run(List.of("add", "set", "inet", table(), SET_V6,
            "{ type ipv6_addr ; flags interval, timeout ; }"));
        run(List.of("add", "set", "inet", table(), SET_SSH_V4,
            "{ type ipv4_addr ; flags timeout ; }"));
        run(List.of("add", "set", "inet", table(), SET_SSH_V6,
            "{ type ipv6_addr ; flags interval, timeout ; }"));
        run(List.of("flush", "chain", "inet", table(), CHAIN));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", portSet, "ip", "saddr", "@" + SET_V4, "drop"));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", portSet, "ip6", "saddr", "@" + SET_V6, "drop"));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", sshPortSet, "ip", "saddr", "@" + SET_SSH_V4, "drop"));
        run(List.of("add", "rule", "inet", table(), CHAIN,
            "tcp", "dport", sshPortSet, "ip6", "saddr", "@" + SET_SSH_V6, "drop"));
    }

    /** Add a banned IP element; a null ttl means permanent (no kernel timeout).
     * @return true when disabled or the kernel accepted the element
     */
    public synchronized boolean addBan(@NonNull BanScope scope, @NonNull String ip,
                                       @Nullable Long ttlSeconds) {
        if (!isEnabled()) {
            return true;
        }
        return run(List.of("add", "element", "inet", table(), setFor(scope, ip),
            elementLiteral(ip, ttlSeconds)));
    }

    /** Remove a banned IP element.
     * @return true when disabled or the kernel dropped the element; false for a missing one too
     */
    public synchronized boolean removeBan(@NonNull BanScope scope, @NonNull String ip) {
        if (!isEnabled()) {
            return true;
        }
        return run(List.of("delete", "element", "inet", table(), setFor(scope, ip), "{ " + ip + " }"));
    }

    /** One active ban for {@link #resync}: scope, ip and remaining ttl (null = permanent). */
    public record ActiveBan(@NonNull BanScope scope, @NonNull String ip, @Nullable Long ttlSeconds) {}

    /**
     * How many bans one element line and one nft call of {@link #resync} carry.
     *
     * AIDEV-NOTE: short lines on purpose: the privileged helper judges a ruleset character by character, and bash finds
     * a character of a long line slower the further it stands. One call must end well inside the runner's 10 seconds.
     */
    private static final int BANS_PER_LINE = 50;
    private static final int BANS_PER_CALL = 1_000;

    /** How many refused calls a resync takes before it stops: past them it is nft that fails, not one ban. */
    private static final int REFUSALS_PER_RESYNC = 64;

    /**
     * Full resync (used at boot): flush all four sets and re-add every active DB
     * ban into the set its scope names, so the database stays the source of truth
     * over kernel state. The bans go in by the thousand; a call the kernel refuses is halved until the ban it refuses
     * stands alone, so one bad ban never keeps the others out.
     *
     * @return true when disabled or the kernel took every ban
     */
    public synchronized boolean resync(@NonNull List<ActiveBan> active) {
        if (!isEnabled()) {
            return true;
        }
        boolean applied = true;
        for (String set : List.of(SET_V4, SET_V6, SET_SSH_V4, SET_SSH_V6)) {
            applied &= run(List.of("flush", "set", "inet", table(), set));
        }
        if (!applied) {
            return false;   // the next sweep tries again; the proxy's own refusal reads the table meanwhile
        }
        AtomicInteger refusals = new AtomicInteger();
        for (int from = 0; from < active.size(); from += BANS_PER_CALL) {
            applied &= load(active.subList(from, Math.min(active.size(), from + BANS_PER_CALL)), refusals);
        }
        if (refusals.get() >= REFUSALS_PER_RESYNC) {
            Blast.log("NFT: resync stopped after", refusals.get(), "refused calls; the bans it had not reached yet are"
                + " in no kernel set until a later sweep");
        }
        return applied;
    }

    /** Adds these bans in one call, or in halves where the kernel refuses them together. */
    private boolean load(@NonNull List<ActiveBan> bans, @NonNull AtomicInteger refusals) {
        if (refusals.get() >= REFUSALS_PER_RESYNC) {
            return false;
        }
        if (this.run(List.of("-f", "-"), elementLines(bans))) {
            return true;
        }
        refusals.incrementAndGet();
        int half = bans.size() / 2;
        return half > 0 && this.load(bans.subList(0, half), refusals)
            & this.load(bans.subList(half, bans.size()), refusals);
    }

    /** @return the {@code add element} lines of these bans, a set's own on lines of their own */
    static @NonNull String elementLines(@NonNull List<ActiveBan> bans) {
        Map<String, List<String>> elements = new LinkedHashMap<>();
        for (ActiveBan ban : bans) {
            elements.computeIfAbsent(setFor(ban.scope(), ban.ip()), set -> new ArrayList<>())
                .add(element(ban.ip(), ban.ttlSeconds()));
        }
        StringBuilder lines = new StringBuilder();
        elements.forEach((set, members) -> {
            for (int from = 0; from < members.size(); from += BANS_PER_LINE) {
                lines.append("add element inet ").append(table()).append(' ').append(set).append(" { ")
                    .append(String.join(", ", members.subList(from, Math.min(members.size(), from + BANS_PER_LINE))))
                    .append(" }\n");
            }
        });
        return lines.toString();
    }

    /** The set a ban belongs in: its scope picks the rule pair, its family the address type. */
    static @NonNull String setFor(@NonNull BanScope scope, @NonNull String ip) {
        boolean v6 = ip.indexOf(':') >= 0;
        return switch (scope) {
            case WEB -> v6 ? SET_V6 : SET_V4;
            case SSH -> v6 ? SET_SSH_V6 : SET_SSH_V4;
        };
    }

    static @NonNull String elementLiteral(@NonNull String ip, @Nullable Long ttlSeconds) {
        return "{ " + element(ip, ttlSeconds) + " }";
    }

    private static @NonNull String element(@NonNull String ip, @Nullable Long ttlSeconds) {
        return ttlSeconds == null ? ip : ip + " timeout " + Math.max(1, ttlSeconds) + "s";
    }

    /** The web ports a ban is scoped to by default: HTTP's and HTTPS's, as the default-port table names them. */
    static final List<Integer> WEB_PORTS = List.of(DefaultPorts.of("http"), DefaultPorts.of("https"));

    static @NonNull String portSetLiteral(@NonNull List<Integer> ports) {
        return portSetLiteral(ports, WEB_PORTS);
    }

    static @NonNull String portSetLiteral(@NonNull List<Integer> ports,
                                          @NonNull List<Integer> fallback) {
        List<Integer> effective = ports.isEmpty() ? fallback : ports;
        StringBuilder literal = new StringBuilder("{ ");
        for (int i = 0; i < effective.size(); i++) {
            if (i > 0) {
                literal.append(", ");
            }
            literal.append(effective.get(i));
        }
        return literal.append(" }").toString();
    }

    /** The default SSH port, and the fallback when the ssh port setting parses to nothing. */
    static final int SSH_PORT = 22;

    /** Parse the security.nftables_ports setting; blank or garbage falls back to 80,443. */
    public static @NonNull List<Integer> configuredPorts() {
        return parsePorts(
            Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_PORTS),
            WEB_PORTS);
    }

    /**
     * Parse the security.nftables_ssh_ports setting (blank or garbage falls back to 22), plus
     * the SFTP server's port while SFTP is on.
     *
     * AIDEV-NOTE: the SFTP port is DERIVED from hohenheim.sftp.port, never a second hand-kept
     * list: its failed logins are the same SSH event types (BanScope.SSH), so an address
     * banned for hammering either one is dropped at both.
     */
    public static @NonNull List<Integer> configuredSshPorts() {
        List<Integer> ports = new ArrayList<>(parsePorts(
            Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_SSH_PORTS),
            List.of(SSH_PORT)));
        Integer sftp = HohenheimSftp.enabledPort();
        if (sftp != null && !ports.contains(sftp)) {
            ports.add(sftp);
        }
        return List.copyOf(ports);
    }

    private static @NonNull List<Integer> parsePorts(@Nullable String raw,
                                                     @NonNull List<Integer> fallback) {
        List<Integer> ports = new ArrayList<>();
        if (raw != null) {
            for (String part : raw.split("[,\\s]+")) {
                if (part.isBlank()) {
                    continue;
                }
                try {
                    int port = Integer.parseInt(part.trim());
                    if (port > 0 && port <= 65535) {
                        ports.add(port);
                    }
                } catch (NumberFormatException ignored) {
                    // Garbage entries are skipped; the fallback below covers an all-garbage value.
                }
            }
        }
        return ports.isEmpty() ? fallback : List.copyOf(ports);
    }

    private boolean run(@NonNull List<String> nftArgs) {
        return this.run(nftArgs, null);
    }

    /** @param stdin the ruleset {@code nft -f -} reads, null for a command that is all in its arguments */
    private boolean run(@NonNull List<String> nftArgs, @Nullable String stdin) {
        try {
            NftRunner.Result result = runner.run(nftArgs, stdin);
            if (!result.ok()) {
                String said = result.stderr().trim();
                Blast.log("NFT: command failed (exit", result.exitCode() + "):",
                    String.join(" ", nftArgs), "-", said.substring(0, Math.min(said.length(), 500)));
            }
            return result.ok();
        } catch (Exception e) {
            Blast.log("NFT: command error:", String.join(" ", nftArgs), "-", e.getMessage());
            return false;
        }
    }
}
