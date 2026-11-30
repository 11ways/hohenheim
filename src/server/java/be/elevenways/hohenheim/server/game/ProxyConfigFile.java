package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.instance.EnvironmentWhen;
import be.elevenways.hohenheim.server.instance.FileFormat;
import be.elevenways.hohenheim.server.instance.OwnedFilePart;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.TomlTables;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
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
 * in the try list when it names one. A forced host is Hohenheim's only while an address of its declares it, or in the
 * write that withdraws it; one the operator wrote stays his even when it routes only to Hohenheim's backends, unless
 * the backend it routes to goes, when it goes too and the answer names it (coordinator's ruling 2026-11-30). A write
 * and its staging are one path ({@link #merged}): a write splices the file as the proxy holds it, and only the
 * staging that carries that write withdraws what it withdrew; a deploy's staging withdraws only a forced host naming
 * an address of this install that no address of the proxy declares ({@link #unstagedWithdrawals}: a write the file
 * never took), so a forced host he wrote into the file after the write stays his. A renamed backend keeps its line,
 * and the try list and his forced
 * hosts follow the new name. The operator's entries keep their lines, comments and places; his try names keep their
 * order, Hohenheim's tried backends standing as one run where its first one stood (after his, the first time). Found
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
     * @return the part of the file Hohenheim owns: the entries of its two tables that are Hohenheim's, carried into
     *         the file at every staging by {@link #carry}
     */
    public @NonNull OwnedFilePart part() {
        return new OwnedFilePart(this.volume, this.file, new FileFormat() {
            @Override
            public @NonNull Identifier id() {
                return HohenheimIds.id("proxy_backends");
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
                boolean own = true;
                try {
                    // Hohenheim's own copy is read alone first, so a refusal says whose file cannot be read.
                    ProxyConfigFile.this.carry(from, from, withdrawing);
                    own = false;
                    return ProxyConfigFile.this.carry(from, into, withdrawing);
                } catch (TomlTables.FormatException unreadable) {
                    throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(),
                        own, unreadable);
                }
            }
        }, List.of(this.serversTable, this.forcedHostsTable), EnvironmentWhen.ALWAYS);
    }

    /** @return whether {@code name} may name a backend: the grammar holds and it is not the try key */
    public boolean admitsName(@NonNull String name) {
        return this.names.matcher(name).matches() && !this.tryKey.equals(name);
    }

    /**
     * What one write of Hohenheim's entries made of the document.
     *
     * @param document     the document with those entries written
     * @param droppedHosts the operator's forced hosts that routed only to Hohenheim's backends, one of which this write
     *                     removed, and went with it, never left dangling; the write's answer names each one
     */
    public record Written(@NonNull String document, @NonNull List<String> droppedHosts) {

        public Written {
            droppedHosts = List.copyOf(droppedHosts);
        }
    }

    /**
     * @param withdrawn the hostnames whose forced host Hohenheim declared until this write (an address deleted,
     *                  disabled or moved), each removed when it routes only to Hohenheim's backends
     * @return the document with Hohenheim's entries written from the backends and forced hosts, every other byte kept
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     * @throws FileFormat.Taken           when a backend's name or a forced host is the operator's entry already
     */
    public @NonNull Written withBackends(@NonNull String document, @NonNull List<Backend> backends,
                                         @NonNull List<ForcedHost> forcedHosts, @NonNull Set<String> withdrawn) {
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
        return new Written(this.merged(document, servers, tried, hosts, withdrawn, dropped), dropped);
    }

    /**
     * Carry Hohenheim's entries from its own copy of the file into the one the proxy holds. The copy holds every
     * forced host that routes only to Hohenheim's backends as {@link #withBackends} left it, the operator's among
     * them.
     *
     * @param withdrawing whether the carry stages the write that made {@code from} from {@code into}: a forced host
     *                    routing only to Hohenheim's backends that {@code from} lacks was withdrawn by it and leaves;
     *                    false keeps every such host the operator's ({@link #unstagedWithdrawals}: one naming an
     *                    address of this install is Hohenheim's, withdrawn by a write no staging carried, and leaves)
     * @return {@code into} with Hohenheim's entries as {@code from} holds them, every entry of the operator's kept
     * @throws TomlTables.FormatException when either document cannot be read without guessing
     * @throws FileFormat.Taken           when one of Hohenheim's names is the operator's entry in {@code into}
     */
    public @NonNull String carry(@NonNull String from, @NonNull String into, boolean withdrawing) {
        Map<String, String> servers = new LinkedHashMap<>();
        List<String> tryList = List.of();
        for (TomlTables.Entry entry : TomlTables.entries(from, this.serversTable)) {
            if (entry.key().equals(this.tryKey)) {
                tryList = entry.strings() == null ? List.of() : entry.strings();
            } else if (isHohenheims(entry)) {
                servers.put(entry.key(), entry.string());
            }
        }
        List<String> tried = tryList.stream().filter(servers::containsKey).toList();
        Map<String, List<String>> hosts = new LinkedHashMap<>();
        for (TomlTables.Entry entry : TomlTables.entries(from, this.forcedHostsTable)) {
            if (routesOnlyTo(entry, servers.keySet())) {
                hosts.put(entry.key(), entry.strings());
            }
        }
        return this.merged(into, servers, tried, hosts,
            withdrawing ? null : this.unstagedWithdrawals(into, servers.keySet(), hosts.keySet()), new ArrayList<>());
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
     * Hohenheim's copy with the forced hosts the proxy's own file holds that route only to Hohenheim's backends and
     * the copy lacks: the operator's, written into the file after the last write. A write splices this copy, so the
     * staging carrying it withdraws only what the write withdrew ({@link #carry} withdrawing).
     *
     * @return the copy with those hosts added as the file writes them, the same copy when there are none
     * @throws TomlTables.FormatException when either document cannot be read without guessing
     */
    public @NonNull String withHostsOf(@NonNull String copy, @NonNull String held) {
        Set<String> ours = new LinkedHashSet<>();
        for (TomlTables.Entry entry : TomlTables.entries(held, this.serversTable)) {
            if (!entry.key().equals(this.tryKey) && isHohenheims(entry)) {
                ours.add(entry.key());
            }
        }
        Set<String> known = new LinkedHashSet<>();
        for (TomlTables.Entry entry : TomlTables.entries(copy, this.forcedHostsTable)) {
            known.add(entry.key());
        }
        Set<String> recorded = this.unstagedWithdrawals(held, ours, known);
        Map<String, @Nullable String> his = new LinkedHashMap<>();
        for (TomlTables.Entry entry : TomlTables.entries(held, this.forcedHostsTable)) {
            if (!known.contains(entry.key()) && !recorded.contains(entry.key()) && routesOnlyTo(entry, ours)) {
                his.put(entry.key(), TomlTables.stringArray(entry.strings()));
            }
        }
        return his.isEmpty() ? copy : TomlTables.withEntries(copy, this.forcedHostsTable, his, null);
    }

    /**
     * The forced hosts Hohenheim withdrew while the proxy's file could not take it (no container, an unreachable
     * daemon): routing only to Hohenheim's backends (the container address rule), absent from Hohenheim's copy (what
     * its addresses declared at the last write, and his it took in), and naming an address this install records.
     * The operator's own hostnames are no address here, so his forced hosts, written after a write, stay his whatever
     * they route to.
     *
     * AIDEV-NOTE: chosen 2026-11-30 (brief F8 item 5) over a new table: the records already say which hostnames are
     * Hohenheim's. A hostname whose address was itself deleted or renamed is recorded nowhere any more, so its forced
     * host stays until a write that reaches the file withdraws it.
     *
     * @param ours     the names of Hohenheim's backends
     * @param declared the forced hosts Hohenheim's copy holds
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
     * @param hosts     Hohenheim's forced hosts, each the names it routes to
     * @param withdrawn the hostnames Hohenheim stops declaring; null when {@code hosts} is every forced host that
     *                  routes only to Hohenheim's backends (a carry from its own copy), so any other such one goes
     * @param dropped   gathers the operator's forced hosts removed with the backend they routed to
     */
    private @NonNull String merged(@NonNull String document, @NonNull Map<String, String> servers,
                                   @NonNull List<String> tried, @NonNull Map<String, List<String>> hosts,
                                   @Nullable Set<String> withdrawn, @NonNull List<String> dropped) {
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
        List<String> his = new ArrayList<>();
        int at = -1;
        for (String name : held) {
            if (!ours.contains(name)) {
                his.add(name);
            } else if (at < 0) {
                at = his.size();
            }
        }
        List<String> order = new ArrayList<>(his);
        order.addAll(at < 0 ? his.size() : at, tried);
        if (tryEntry != null ? !order.equals(held) : !order.isEmpty()) {
            serverValues.put(this.tryKey, TomlTables.stringArray(order));
        }
        String written = TomlTables.withEntries(document, this.serversTable, serverValues, this.tryKey);

        Set<String> removed = new LinkedHashSet<>(ours);
        removed.removeAll(servers.keySet());
        Map<String, @Nullable String> hostValues = new LinkedHashMap<>();
        for (TomlTables.Entry entry : heldHosts) {
            if (hosts.containsKey(entry.key()) || !routesOnlyTo(entry, ours)) {
                continue;
            }
            if (withdrawn == null || withdrawn.contains(entry.key())) {
                hostValues.put(entry.key(), null);
            } else if (entry.strings().stream().anyMatch(removed::contains)) {
                // His, but it would route to a backend that is gone: it goes with it, and the answer says so.
                hostValues.put(entry.key(), null);
                dropped.add(entry.key());
            }
        }
        hosts.forEach((host, names) -> hostValues.put(host, TomlTables.stringArray(names)));
        return TomlTables.withEntries(written, this.forcedHostsTable, hostValues, null);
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
