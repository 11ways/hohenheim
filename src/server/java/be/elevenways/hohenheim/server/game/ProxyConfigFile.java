package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.instance.EnvironmentWhen;
import be.elevenways.hohenheim.server.instance.FileFormat;
import be.elevenways.hohenheim.server.instance.OwnedFilePart;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.TomlTables;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The part of a proxy's TOML config file that Hohenheim writes from the proxy's backends and game addresses, as the
 * proxy's game package declares it ({@code "proxy"}): where the file is (a file in one of the app's volumes), the table
 * naming the backends (which also holds the try order), the try key, the forced-hosts table, the grammar of a
 * backend's name, the root key naming the file its forwarding secret is in, and the console line that makes a running
 * proxy read the file again. Everything else in the file is the operator's, the entries of those tables Hohenheim did
 * not make among it.
 *
 * AIDEV-NOTE: no proxy product is named here; the starter Velocity package is the one declared value. Hohenheim makes
 * no file: a proxy without one is refused (GameDomains), never given a default beside its real one. The secret never
 * rides this part: the file only names the file it lives in.
 *
 * AIDEV-NOTE: which backends are Hohenheim's is read from the file itself, so nothing is stored beside it and a
 * rename or removal that reaches the file only at a later deploy still finds its old line: a backend is Hohenheim's
 * when its address is one of THIS install's app containers (a name only Hohenheim mints, ControllerScope), and a name
 * in the try list when it names one. A forced host is Hohenheim's ONLY while a game address of the proxy declares it
 * (the {@code declared} hostnames every carry is handed), or in the write that withdraws it; every other one is the
 * operator's whatever it routes to, Hohenheim's backends alone included, so he changes and removes it by any lane
 * that writes his file (rehearsal R5's L1, 2026-12-01: one he wrote naming only a Hohenheim backend was carried back
 * as Hohenheim's into every write of his that left it out, and refused as his own when he changed it). A
 * backend that leaves takes its name out of his forced hosts; one left naming nothing goes with it, named in the
 * answer, and only when the removal asked for that (GameProxyBackends refuses it otherwise; coordinator's ruling
 * 2026-11-30, replacing "it goes with the backend"). A write and its staging are one path ({@link #merged}): a write
 * splices the file as the proxy holds it, and only the staging that carries that write withdraws what it withdrew; a
 * deploy's staging withdraws only a forced host naming an address of this install that Hohenheim's copy no longer
 * holds ({@link #unstagedWithdrawals}: a write the file never took), so a forced host he wrote into the file after
 * the write stays his. A renamed backend keeps its line, and the try list and his forced hosts follow the new name.
 * The operator's entries keep their lines, comments and places. The try line is one line of his names and Hohenheim's
 * tried backends: his keep their order, Hohenheim's take the places its names hold in it, in the proxy's order, one
 * more standing after the last of them (after his names, the first time), and a backend placed at a position of the
 * WHOLE line stands there ({@link Placed}; coordinator's ruling 2026-11-30, replacing one run after his). Found
 * 2026-11-30 on Daystrom: the whole-table write dropped an imported proxy's 20 backends, its try list and 13 forced
 * hosts.
 *
 * @param volume           the name of the app volume the file is in
 * @param file             the file's path inside that volume, relative and never leaving it
 * @param serversTable     the table of {@code name = "address"} entries, holding the try key too
 * @param tryKey           the key listing the backends players are tried on, in order; never a backend's name
 * @param forcedHostsTable the table of {@code "hostname" = [names]} entries
 * @param names            what a backend's name may be
 * @param secretKey        the root key naming the forwarding secret's file, relative to the config file's folder;
 *                         null for a proxy that hands its backends no secret
 * @param reload           the console line a running proxy reads the file again on, null for none (it reads it at
 *                         its next start)
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ProxyConfigFile(@NonNull String volume, @NonNull String file, @NonNull String serversTable,
                              @NonNull String tryKey, @NonNull String forcedHostsTable, @NonNull Pattern names,
                              @Nullable String secretKey, @Nullable String reload) {

    /**
     * One backend of the proxy, in the proxy's order.
     *
     * @param name   its name on the proxy
     * @param handle its container name, resolvable on the link network
     * @param port   its game port INSIDE its container
     * @param tried  whether it is in the try list
     */
    public record Backend(@NonNull String name, @NonNull String handle, int port, boolean tried) {
    }

    /**
     * One game address: a forced host naming the backends a player connecting to it is sent to, in order.
     *
     * @param hostname canonical exact hostname (the forced-hosts key)
     * @param names    its own backend's name, then its fallbacks
     */
    public record ForcedHost(@NonNull String hostname, @NonNull List<String> names) {
    }

    /** @return the file's container path when its volume is mounted at {@code volumeRoot} */
    public @NonNull String pathUnder(@NonNull String volumeRoot) {
        return this.part().pathUnder(volumeRoot);
    }

    /**
     * @return the part of the file Hohenheim owns, as its package declares it: the entries of its two tables that are
     *         Hohenheim's, carried into the file at every staging by {@link #carry}; its format carries only once
     *         bound to the proxy app ({@link FileFormat#forApp}), whose game addresses say which forced hosts are
     *         Hohenheim's
     */
    public @NonNull OwnedFilePart part() {
        return new OwnedFilePart(this.volume, this.file, this.format(null),
            List.of(this.serversTable, this.forcedHostsTable), EnvironmentWhen.ALWAYS);
    }

    /**
     * @param proxyId the proxy app the format is bound to, null for the package's declaration alone, which carries
     *                nothing (an unbound carry is a programming error: it cannot tell his forced hosts from
     *                Hohenheim's)
     */
    private @NonNull FileFormat format(@Nullable Integer proxyId) {
        return new FileFormat() {
            /** The hostnames the proxy's game addresses declare, read once per bound format. */
            private @Nullable Set<String> declared;

            @Override
            public @NonNull Identifier id() {
                return HohenheimIds.id("proxy_backends");
            }

            @Override
            public @NonNull FileFormat forApp(int appId) {
                return ProxyConfigFile.this.format(appId);
            }

            @Override
            public boolean names(@NonNull String key) {
                return true;
            }

            @Override
            public @NonNull List<String> placeless(@NonNull String document, @NonNull List<String> owned) {
                // Its tables are written where they are missing: a proxy's own file needs neither beforehand.
                return List.of();
            }

            @Override
            public @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned,
                                         boolean withdrawing) {
                Set<String> hosts = this.declared();
                boolean own = true;
                try {
                    // Hohenheim's own copy is read alone first, so a refusal says whose file cannot be read.
                    ProxyConfigFile.this.carry(from, from, withdrawing, hosts);
                    own = false;
                    return ProxyConfigFile.this.carry(from, into, withdrawing, hosts);
                } catch (TomlTables.FormatException unreadable) {
                    throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(),
                        own, unreadable);
                }
            }

            @Override
            public @NonNull List<String> overridden(@NonNull String from, @NonNull String written,
                                                    @NonNull List<String> owned) {
                Set<String> hosts = this.declared();
                boolean own = true;
                try {
                    ProxyConfigFile.this.carry(from, from, false, hosts);
                    own = false;
                    return ProxyConfigFile.this.overridden(from, written, hosts);
                } catch (TomlTables.FormatException unreadable) {
                    throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(),
                        own, unreadable);
                }
            }

            @Override
            public @NonNull Microcopy ownedKeyRefusal() {
                return HohenheimMicrocopy.VIOLATIONS.of("config_file_part_owned_proxy");
            }

            @Override
            public @NonNull Microcopy takenRefusal(int appId, @NonNull String key) {
                // The proxy's own words for its owner's entry under a name of Hohenheim's: which backend holds it too
                // and the tool that renames it, as a write through the proxy's backends says.
                Microcopy words = GameDomains.takenWords(appId, key);
                return words != null ? words : FileFormat.super.takenRefusal(appId, key);
            }

            private @NonNull Set<String> declared() {
                if (proxyId == null) {
                    throw new IllegalStateException("The proxy file's part carries only once bound to its proxy app");
                }
                if (this.declared == null) {
                    this.declared = GameDomains.declaredHostnames(proxyId);
                }
                return this.declared;
            }
        };
    }

    /** @return whether {@code name} may name a backend: the grammar holds and it is not the try key */
    public boolean admitsName(@NonNull String name) {
        return this.names.matcher(name).matches() && !this.tryKey.equals(name);
    }

    /**
     * What one write of Hohenheim's entries made of the document.
     *
     * @param document     the document with those entries written
     * @param droppedHosts the operator's forced hosts that named nothing but a backend this write removed, and went
     *                     with it, never left dangling; the write's answer names each one
     * @param trimmedHosts the operator's forced hosts that named a backend this write removed beside others, and lost
     *                     that one name; the write's answer names each one
     */
    public record Written(@NonNull String document, @NonNull List<String> droppedHosts,
                          @NonNull List<String> trimmedHosts) {

        public Written {
            droppedHosts = List.copyOf(droppedHosts);
            trimmedHosts = List.copyOf(trimmedHosts);
        }
    }

    /**
     * One tried backend asked to stand at a position of the WHOLE try line, the operator's names counted.
     *
     * @param name  the backend's name on the proxy
     * @param index its position from 0; past the end it stands last
     */
    public record Placed(@NonNull String name, int index) {
    }

    /** {@link #withBackends(String, List, List, Set, Placed)} without a backend placed. */
    public @NonNull Written withBackends(@NonNull String document, @NonNull List<Backend> backends,
                                         @NonNull List<ForcedHost> forcedHosts, @NonNull Set<String> withdrawn) {
        return this.withBackends(document, backends, forcedHosts, withdrawn, null);
    }

    /**
     * @param withdrawn the hostnames whose forced host Hohenheim declared until this write (an address deleted,
     *                  disabled or moved), each removed when it routes only to Hohenheim's backends
     * @param placed    the backend this write places at a position of the whole try line, null for none
     * @return the document with Hohenheim's entries written from the backends and forced hosts, every other byte kept
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     * @throws FileFormat.Taken           when a backend's name or a forced host is the operator's entry already
     */
    public @NonNull Written withBackends(@NonNull String document, @NonNull List<Backend> backends,
                                         @NonNull List<ForcedHost> forcedHosts, @NonNull Set<String> withdrawn,
                                         @Nullable Placed placed) {
        Map<String, String> servers = new LinkedHashMap<>();
        List<String> tried = new ArrayList<>();
        for (Backend backend : backends) {
            servers.put(backend.name(), backend.handle() + ":" + backend.port());
            if (backend.tried()) {
                tried.add(backend.name());
            }
        }
        Map<String, List<String>> hosts = new LinkedHashMap<>();
        for (ForcedHost host : forcedHosts) {
            hosts.put(host.hostname(), host.names());
        }
        List<String> dropped = new ArrayList<>();
        List<String> trimmed = new ArrayList<>();
        return new Written(this.merged(document, servers, tried, placed, null, hosts, withdrawn, dropped, trimmed),
            dropped, trimmed);
    }

    /**
     * Carry Hohenheim's entries from its own copy of the file into the one the proxy holds: its backends, the try
     * line and its forced hosts. While both files hold the operator's try names alike, the copy's try line is the
     * line, its places kept; otherwise Hohenheim's names take the places they hold in the proxy's file. Every other
     * forced host is the operator's and stays as {@code into} holds it, or absent.
     *
     * @param withdrawing whether the carry stages the write that made {@code from} from {@code into}: the copy's
     *                    forced hosts routing only to Hohenheim's backends are that write's, carried as written, and
     *                    one {@code into} holds that the copy lacks was withdrawn by it and leaves; false carries only
     *                    the forced hosts {@code declared} names and keeps every other one as its operator wrote it
     *                    ({@link #unstagedWithdrawals}: one naming an address of this install that neither the copy
     *                    nor an address holds is Hohenheim's, withdrawn by a write no staging carried, and leaves)
     * @param declared    the hostnames the proxy's game addresses declare a forced host for: Hohenheim's, and only
     *                    those
     * @return {@code into} with Hohenheim's entries as {@code from} holds them, every entry of the operator's kept
     * @throws TomlTables.FormatException when either document cannot be read without guessing
     * @throws FileFormat.Taken           when one of Hohenheim's names is the operator's entry in {@code into}
     */
    public @NonNull String carry(@NonNull String from, @NonNull String into, boolean withdrawing,
                                 @NonNull Set<String> declared) {
        Ours ours = this.oursIn(from, withdrawing ? null : declared);
        List<String> tried = ours.line().stream().filter(ours.servers()::containsKey).toList();
        List<String> line = this.theirs(ours.line(), ours.servers().keySet())
            .equals(this.theirs(this.tryLine(into), this.oursIn(into, declared).servers().keySet())) ? ours.line()
            : null;
        Set<String> copied = this.hostnames(from);
        Set<String> withdrawn;
        if (withdrawing) {
            withdrawn = new LinkedHashSet<>(this.hostnames(into));
            withdrawn.removeAll(copied);
        } else {
            copied.addAll(declared);
            withdrawn = this.unstagedWithdrawals(into, ours.servers().keySet(), copied);
        }
        return this.merged(into, ours.servers(), tried, null, line, ours.hosts(), withdrawn, new ArrayList<>(),
            new ArrayList<>());
    }

    /** @return the hostnames of the document's forced hosts, in its order */
    private @NonNull Set<String> hostnames(@NonNull String document) {
        Set<String> hostnames = new LinkedHashSet<>();
        for (TomlTables.Entry entry : TomlTables.entries(document, this.forcedHostsTable)) {
            hostnames.add(entry.key());
        }
        return hostnames;
    }

    /** What Hohenheim's own copy holds of its part: its backends, the try line and its forced hosts. */
    private record Ours(@NonNull Map<String, String> servers, @NonNull List<String> line,
                        @NonNull Map<String, List<String>> hosts) {
    }

    /**
     * @param declared the hostnames whose forced hosts are Hohenheim's; null for every one routing only to its
     *                 backends, as the write a staging carries wrote them
     * @return Hohenheim's part of the document, each backend by its address
     */
    private @NonNull Ours oursIn(@NonNull String document, @Nullable Set<String> declared) {
        Map<String, String> servers = new LinkedHashMap<>();
        for (TomlTables.Entry entry : TomlTables.entries(document, this.serversTable)) {
            if (!entry.key().equals(this.tryKey) && isHohenheims(entry)) {
                servers.put(entry.key(), entry.string());
            }
        }
        Map<String, List<String>> hosts = new LinkedHashMap<>();
        for (TomlTables.Entry entry : TomlTables.entries(document, this.forcedHostsTable)) {
            if ((declared == null || declared.contains(entry.key())) && routesOnlyTo(entry, servers.keySet())) {
                hosts.put(entry.key(), entry.strings());
            }
        }
        return new Ours(servers, this.tryLine(document), hosts);
    }

    /** @return the try line of the document, empty when it holds none or no array of strings */
    private @NonNull List<String> tryLine(@NonNull String document) {
        for (TomlTables.Entry entry : TomlTables.entries(document, this.serversTable)) {
            if (entry.key().equals(this.tryKey)) {
                return entry.strings() == null ? List.of() : entry.strings();
            }
        }
        return List.of();
    }

    /** @return the names of a try line that are no backend of Hohenheim's, in their order */
    private @NonNull List<String> theirs(@NonNull List<String> line, @NonNull Set<String> ours) {
        return line.stream().filter(name -> !ours.contains(name)).toList();
    }

    /**
     * The entries of Hohenheim's part an owner's own document holds with other values than Hohenheim's copy: a
     * backend's address, a declared forced host's names, or the order of Hohenheim's tried backends in the try line.
     * An entry the document lacks is no change: the carry writes it. A forced host no address declares is his.
     *
     * @param declared the hostnames the proxy's game addresses declare a forced host for
     * @return the changed keys: a backend's name, the try key, a forced host's hostname
     * @throws TomlTables.FormatException when either document cannot be read without guessing
     */
    public @NonNull List<String> overridden(@NonNull String from, @NonNull String written,
                                            @NonNull Set<String> declared) {
        Ours ours = this.oursIn(from, declared);
        List<String> changed = new ArrayList<>();
        Map<String, String> held = new LinkedHashMap<>();
        for (TomlTables.Entry entry : TomlTables.entries(written, this.serversTable)) {
            if (!entry.key().equals(this.tryKey)) {
                held.put(entry.key(), entry.string());
            }
        }
        ours.servers().forEach((name, address) -> {
            if (held.containsKey(name) && !address.equals(held.get(name))) {
                changed.add(name);
            }
        });
        List<String> tried = ours.line().stream().filter(ours.servers()::containsKey).toList();
        List<String> kept = this.tryLine(written).stream().filter(tried::contains).toList();
        if (kept.size() == tried.size() && !kept.equals(tried)) {
            changed.add(this.tryKey);
        }
        for (TomlTables.Entry entry : TomlTables.entries(written, this.forcedHostsTable)) {
            List<String> names = ours.hosts().get(entry.key());
            if (names != null && !names.equals(entry.strings())) {
                changed.add(entry.key());
            }
        }
        return changed;
    }

    /**
     * The operator's forced hosts that name nothing but one backend: what that backend's removal would leave naming
     * nothing.
     *
     * @param declared the hostnames Hohenheim's own addresses declare, which are no operator's
     * @return those hostnames, in the document's order
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     */
    public @NonNull List<String> hostsOnlyTo(@NonNull String document, @NonNull String name,
                                             @NonNull Set<String> declared) {
        List<String> only = new ArrayList<>();
        for (TomlTables.Entry entry : TomlTables.entries(document, this.forcedHostsTable)) {
            if (!declared.contains(entry.key()) && routesOnlyTo(entry, Set.of(name))) {
                only.add(entry.key());
            }
        }
        return only;
    }

    /**
     * A file an earlier version wrote wholly: every entry of its two tables was Hohenheim's, whatever its address
     * says now, so none is kept as the operator's when the file is handed to him.
     *
     * @return the document with every key of the servers and forced-hosts tables removed, every other byte kept
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     */
    public @NonNull String withoutEntries(@NonNull String document) {
        String written = document;
        for (String table : List.of(this.serversTable, this.forcedHostsTable)) {
            Map<String, @Nullable String> gone = new LinkedHashMap<>();
            for (TomlTables.Entry entry : TomlTables.entries(written, table)) {
                gone.put(entry.key(), null);
            }
            written = gone.isEmpty() ? written : TomlTables.withEntries(written, table, gone, null);
        }
        return written;
    }

    /**
     * The forced hosts of the proxy's own file a write that splices it withdraws beside its own: those Hohenheim
     * withdrew while the file could not take them ({@link #unstagedWithdrawals}).
     *
     * @param declared the forced hosts Hohenheim's addresses declare now
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     */
    public @NonNull Set<String> unstagedIn(@NonNull String held, @NonNull Set<String> declared) {
        return this.unstagedWithdrawals(held, Set.of(), declared);
    }

    /**
     * The forced hosts Hohenheim withdrew while the proxy's file could not take it (no container, an unreachable
     * daemon): routing only to Hohenheim's backends (the container address rule), absent from Hohenheim's copy and
     * from what its addresses declare now, and naming an address this install records. The operator's own hostnames
     * are no address here, so his forced hosts, written after a write, stay his whatever they route to.
     *
     * AIDEV-NOTE: chosen 2026-11-30 (brief F8 item 5) over a new table: the records already say which hostnames are
     * Hohenheim's. A hostname whose address was itself deleted or renamed is recorded nowhere any more, so its forced
     * host stays until a write that reaches the file withdraws it.
     *
     * @param ours     the names of Hohenheim's backends
     * @param declared the forced hosts that stay: those Hohenheim's copy holds and its addresses declare
     * @return those hostnames; empty without a query when the file holds no candidate
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     */
    private @NonNull Set<String> unstagedWithdrawals(@NonNull String held, @NonNull Collection<String> ours,
                                                     @NonNull Set<String> declared) {
        Set<String> hohenheims = new LinkedHashSet<>(ours);
        for (TomlTables.Entry entry : TomlTables.entries(held, this.serversTable)) {
            if (!entry.key().equals(this.tryKey) && isHohenheims(entry)) {
                hohenheims.add(entry.key());
            }
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (TomlTables.Entry entry : TomlTables.entries(held, this.forcedHostsTable)) {
            if (!declared.contains(entry.key()) && routesOnlyTo(entry, hohenheims)) {
                candidates.add(entry.key());
            }
        }
        return candidates.isEmpty() ? Set.of() : GameDomains.recordedHostnames(candidates);
    }

    /**
     * @param servers   Hohenheim's backends by name, each its address, in its order
     * @param tried     the names of those players are tried on, in order
     * @param placed    the backend placed at a position of the whole try line, null for none
     * @param line      the try line to write as it is (a carry whose copy names the operator's try names alike),
     *                  null to place Hohenheim's names in the document's line
     * @param hosts     Hohenheim's forced hosts, each the names it routes to
     * @param withdrawn the hostnames Hohenheim stops declaring, each removed while it routes only to Hohenheim's
     *                  backends
     * @param dropped   gathers the operator's forced hosts removed with the only backend they named
     * @param trimmed   gathers the operator's forced hosts that lost a removed backend's name beside others
     */
    private @NonNull String merged(@NonNull String document, @NonNull Map<String, String> servers,
                                   @NonNull List<String> tried, @Nullable Placed placed, @Nullable List<String> line,
                                   @NonNull Map<String, List<String>> hosts, @NonNull Set<String> withdrawn,
                                   @NonNull List<String> dropped, @NonNull List<String> trimmed) {
        document = this.renamed(document, servers);
        Set<String> ours = new LinkedHashSet<>(servers.keySet());
        TomlTables.Entry tryEntry = null;
        for (TomlTables.Entry entry : TomlTables.entries(document, this.serversTable)) {
            if (entry.key().equals(this.tryKey)) {
                tryEntry = entry;
            } else if (isHohenheims(entry)) {
                ours.add(entry.key());
            } else if (servers.containsKey(entry.key())) {
                throw new FileFormat.Taken(entry.key());
            }
        }
        if (tryEntry != null && tryEntry.strings() == null) {
            throw new TomlTables.FormatException("The try list is no array of strings: " + this.tryKey,
                tryEntry.line(), 1);
        }
        List<TomlTables.Entry> heldHosts = TomlTables.entries(document, this.forcedHostsTable);
        for (TomlTables.Entry entry : heldHosts) {
            if (hosts.containsKey(entry.key()) && !routesOnlyTo(entry, ours)) {
                throw new FileFormat.Taken(entry.key());
            }
        }

        Map<String, @Nullable String> serverValues = new LinkedHashMap<>();
        for (String name : ours) {
            serverValues.put(name, servers.containsKey(name) ? TomlTables.string(servers.get(name)) : null);
        }
        List<String> held = tryEntry == null ? List.of() : tryEntry.strings();
        List<String> order = line != null ? line : placedLine(held, ours, tried, placed);
        if (tryEntry != null ? !order.equals(held) : !order.isEmpty()) {
            serverValues.put(this.tryKey, TomlTables.stringArray(order));
        }
        String written = TomlTables.withEntries(document, this.serversTable, serverValues, this.tryKey);

        Set<String> removed = new LinkedHashSet<>(ours);
        removed.removeAll(servers.keySet());
        Map<String, @Nullable String> hostValues = new LinkedHashMap<>();
        for (TomlTables.Entry entry : heldHosts) {
            if (hosts.containsKey(entry.key()) || entry.strings() == null) {
                continue;
            }
            if (routesOnlyTo(entry, ours) && withdrawn.contains(entry.key())) {
                hostValues.put(entry.key(), null);
                continue;
            }
            List<String> left = entry.strings().stream().filter(name -> !removed.contains(name)).toList();
            if (left.size() == entry.strings().size()) {
                continue;
            }
            // His, naming a backend that is gone: the name goes with it, and the host with its last name.
            hostValues.put(entry.key(), left.isEmpty() ? null : TomlTables.stringArray(left));
            (left.isEmpty() ? dropped : trimmed).add(entry.key());
        }
        hosts.forEach((host, names) -> hostValues.put(host, TomlTables.stringArray(names)));
        return TomlTables.withEntries(written, this.forcedHostsTable, hostValues, null);
    }

    /**
     * The try line with Hohenheim's tried backends in it: the operator's names keep their order, Hohenheim's take the
     * places its names hold in the held line, in its order, one more standing after the last of them (after his
     * names when none holds a place), and the placed one stands at its position of the whole line.
     *
     * @param held  the line the document holds
     * @param ours  the names of Hohenheim's backends, those leaving included
     * @param tried Hohenheim's tried backends, in the proxy's order
     */
    private static @NonNull List<String> placedLine(@NonNull List<String> held, @NonNull Set<String> ours,
                                                    @NonNull List<String> tried, @Nullable Placed placed) {
        String moved = placed != null && tried.contains(placed.name()) ? placed.name() : null;
        Iterator<String> next = tried.stream().filter(name -> !name.equals(moved)).iterator();
        List<String> order = new ArrayList<>();
        int after = -1;
        // The placed one leaves its own place first: the others keep theirs, and it stands where it was asked.
        for (String name : held) {
            if (name.equals(moved)) {
                continue;
            }
            if (!ours.contains(name)) {
                order.add(name);
            } else if (next.hasNext()) {
                order.add(next.next());
                after = order.size();
            }
        }
        int at = after < 0 ? order.size() : after;
        while (next.hasNext()) {
            order.add(at++, next.next());
        }
        if (moved != null && placed != null) {
            order.add(Math.min(Math.max(placed.index(), 0), order.size()), moved);
        }
        return order;
    }

    /**
     * A backend of Hohenheim's leaving under one name while a new name of Hohenheim's takes its address keeps its
     * line: the key is renamed where it stands, and the try list and every forced host routing only to Hohenheim's
     * backends name it by its new name.
     *
     * @return the document with those names changed; the same document when no backend was renamed (a new name that
     *     is the operator's entry already is no rename: {@link #merged} refuses it)
     */
    private @NonNull String renamed(@NonNull String document, @NonNull Map<String, String> servers) {
        Map<String, String> leaving = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        List<String> tryList = null;
        for (TomlTables.Entry entry : TomlTables.entries(document, this.serversTable)) {
            keys.add(entry.key());
            if (entry.key().equals(this.tryKey)) {
                tryList = entry.strings();
            } else if (isHohenheims(entry) && !servers.containsKey(entry.key())) {
                leaving.put(entry.key(), entry.string());
            }
        }
        Map<String, String> renames = new LinkedHashMap<>();
        for (Map.Entry<String, String> server : servers.entrySet()) {
            if (keys.contains(server.getKey())) {
                continue;
            }
            for (Map.Entry<String, String> old : leaving.entrySet()) {
                if (!renames.containsKey(old.getKey()) && server.getValue().equals(old.getValue())) {
                    renames.put(old.getKey(), server.getKey());
                    break;
                }
            }
        }
        if (renames.isEmpty()) {
            return document;
        }
        String written = TomlTables.withKeysRenamed(document, this.serversTable, renames);
        if (tryList != null && tryList.stream().anyMatch(renames::containsKey)) {
            written = TomlTables.withEntries(written, this.serversTable, Map.of(this.tryKey,
                TomlTables.stringArray(tryList.stream().map(name -> renames.getOrDefault(name, name)).toList())), null);
        }
        Set<String> ours = new LinkedHashSet<>(leaving.keySet());
        ours.addAll(servers.keySet());
        Map<String, @Nullable String> hosts = new LinkedHashMap<>();
        for (TomlTables.Entry entry : TomlTables.entries(written, this.forcedHostsTable)) {
            if (routesOnlyTo(entry, ours) && entry.strings().stream().anyMatch(renames::containsKey)) {
                hosts.put(entry.key(), TomlTables.stringArray(entry.strings().stream()
                    .map(name -> renames.getOrDefault(name, name)).toList()));
            }
        }
        return hosts.isEmpty() ? written : TomlTables.withEntries(written, this.forcedHostsTable, hosts, null);
    }

    /**
     * @return whether the document's servers table holds {@code name} as its operator's own entry: one whose address
     *     is no container of this install's, which no write of Hohenheim's may take
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     */
    public boolean holdsOwnersEntry(@NonNull String document, @NonNull String name) {
        for (TomlTables.Entry entry : TomlTables.entries(document, this.serversTable)) {
            if (entry.key().equals(name) && !entry.key().equals(this.tryKey) && !isHohenheims(entry)) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the entry is a backend Hohenheim wrote: its address is one of this install's app containers */
    private static boolean isHohenheims(TomlTables.@NonNull Entry entry) {
        String address = entry.string();
        int colon = address == null ? -1 : address.lastIndexOf(':');
        if (colon <= 0 || !address.substring(colon + 1).matches("[0-9]{1,5}")) {
            return false;
        }
        ControllerScope.Scoped scoped = ControllerScope.parse(address.substring(0, colon));
        return scoped != null && scoped.isOurs() && ControllerScope.KIND_INSTANCE.equals(scoped.kind());
    }

    /** @return whether the forced host routes to names, every one of them among {@code names} */
    private static boolean routesOnlyTo(TomlTables.@NonNull Entry entry, @NonNull Collection<String> names) {
        return entry.strings() != null && !entry.strings().isEmpty() && names.containsAll(entry.strings());
    }

    /**
     * The container path of the file the document names as its forwarding secret's, a relative name taken from the
     * config file's own folder, as the proxy reads it.
     *
     * @param configPath the config file's container path
     * @return the secret file's container path, null when the package names no key or the document no such key
     * @throws TomlTables.FormatException when the key is there in a spelling {@link TomlTables#rootString} does not
     *                                    take
     */
    public @Nullable String secretPathIn(@NonNull String document, @NonNull String configPath) {
        if (this.secretKey == null) {
            return null;
        }
        String named = TomlTables.rootString(document, this.secretKey);
        if (named == null || named.isBlank()) {
            return null;
        }
        if (named.startsWith("/")) {
            return named;
        }
        int folder = configPath.lastIndexOf('/');
        return (folder <= 0 ? "" : configPath.substring(0, folder)) + "/" + named;
    }
}
