package be.elevenways.hohenheim.server.game;

import be.elevenways.protoblast.common.text.TomlTables;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of a proxy's TOML config file that Hohenheim writes from the proxy's backends and game addresses, as the
 * proxy's game package declares it ({@code "proxy"}): where the file is (a file in one of the app's volumes), the table
 * naming the backends (which also holds the try order), the try key, the forced-hosts table, the grammar of a
 * backend's name, the root key naming the file its forwarding secret is in, and the console line that makes a running
 * proxy read the file again. Everything else in the file is the operator's.
 *
 * AIDEV-NOTE: no proxy product is named here; the starter Velocity package is the one declared value. Hohenheim makes
 * no file: a proxy without one is refused (GameDomains), never given a default beside its real one. The secret never
 * rides this part: the file only names the file it lives in.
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
        return (volumeRoot.endsWith("/") ? volumeRoot : volumeRoot + "/") + this.file;
    }

    /** @return whether {@code name} may name a backend: the grammar holds and it is not the try key */
    public boolean admitsName(@NonNull String name) {
        return this.names.matcher(name).matches() && !this.tryKey.equals(name);
    }

    /**
     * @return the document with Hohenheim's tables written from the backends and forced hosts, every other byte kept
     * @throws TomlTables.FormatException when the document cannot be read without guessing
     */
    public @NonNull String withBackends(@NonNull String document, @NonNull List<Backend> backends,
                                        @NonNull List<ForcedHost> forcedHosts) {
        StringBuilder serverLines = new StringBuilder();
        List<String> tried = new ArrayList<>();
        for (Backend backend : backends) {
            serverLines.append(TomlTables.key(backend.name())).append(" = ")
                .append(TomlTables.string(backend.handle() + ":" + backend.port())).append('\n');
            if (backend.tried()) tried.add(backend.name());
        }
        serverLines.append(TomlTables.key(this.tryKey)).append(" = ").append(TomlTables.stringArray(tried))
            .append('\n');
        StringBuilder hostLines = new StringBuilder();
        for (ForcedHost host : forcedHosts) {
            hostLines.append(TomlTables.key(host.hostname())).append(" = ")
                .append(TomlTables.stringArray(host.names())).append('\n');
        }
        Map<String, String> bodies = new LinkedHashMap<>();
        bodies.put(this.serversTable, serverLines.toString());
        bodies.put(this.forcedHostsTable, hostLines.toString());
        return TomlTables.replace(document, bodies);
    }

    /**
     * The container path of the file the document names as its forwarding secret's, a relative name taken from the
     * config file's own folder, as the proxy reads it.
     *
     * AIDEV-NOTE: a narrow read of ONE root key whose value is a one-line basic or literal string, looked for only
     * above the first table header; TomlTables builds no value tree, so this is no TOML parser. A key spelled any
     * other way is refused (fail closed), never guessed. A protoblast TomlTables read of a root string is the home
     * this belongs in once it exists (AIDEV-TODO: move it there).
     *
     * @param configPath the config file's container path
     * @return the secret file's container path, null when the package names no key or the document no such key
     * @throws TomlTables.FormatException when the key is there in a spelling this read does not take
     */
    public @Nullable String secretPathIn(@NonNull String document, @NonNull String configPath) {
        if (this.secretKey == null) {
            return null;
        }
        String[] lines = document.split("\n", -1);
        Pattern keyed = Pattern.compile("^\\s*(?:" + Pattern.quote(this.secretKey) + "|\""
            + Pattern.quote(this.secretKey) + "\")\\s*=(.*)$");
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (line.strip().startsWith("[")) {
                return null;
            }
            Matcher key = keyed.matcher(line);
            if (!key.matches()) {
                continue;
            }
            Matcher value = ROOT_STRING.matcher(key.group(1));
            if (!value.matches()) {
                throw new TomlTables.FormatException("the value of " + this.secretKey + " is no one-line string",
                    index + 1, key.start(1) + 1);
            }
            String named = value.group(1) != null ? value.group(1) : value.group(2);
            if (named.isBlank()) {
                return null;
            }
            if (named.startsWith("/")) {
                return named;
            }
            int folder = configPath.lastIndexOf('/');
            return (folder <= 0 ? "" : configPath.substring(0, folder)) + "/" + named;
        }
        return null;
    }

    /** A one-line basic string without escapes or a literal string, then an optional comment. */
    private static final Pattern ROOT_STRING = Pattern.compile("^\\s*(?:\"([^\"\\\\]*)\"|'([^']*)')\\s*(?:#.*)?$");
}
