package be.elevenways.hohenheim.server.game;

import be.elevenways.protoblast.common.text.TomlTables;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The part of a proxy's TOML config file that Hohenheim writes from the proxy's backends and game addresses, declared
 * as data: the file's path, the table naming the backends (which also holds the try order), the try key, the
 * forced-hosts table, the grammar of a backend's name and the document a proxy without a file starts from. Everything
 * else in the file is the operator's.
 *
 * AIDEV-NOTE: no proxy product is named here; {@link VelocityConfigs#FILE} is the one declared value. When the game
 * package lane is merged, that value is a field of the proxy's game package and VelocityConfigs goes. The secret
 * never rides this part: the starting document only names the file it lives in.
 *
 * @param path             the file's container path
 * @param serversTable     the table of {@code name = "address"} entries, holding the try key too
 * @param tryKey           the key listing the backends players are tried on, in order; never a backend's name
 * @param forcedHostsTable the table of {@code "hostname" = [names]} entries
 * @param names            what a backend's name may be
 * @param startingDocument what a proxy without a file starts from; {@code {{BIND_PORT}}} becomes its listen port
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ProxyConfigFile(@NonNull String path, @NonNull String serversTable, @NonNull String tryKey,
                              @NonNull String forcedHostsTable, @NonNull Pattern names,
                              @NonNull String startingDocument) {

    /** The token the starting document's listen port is written in for. */
    private static final String BIND_PORT = "{{BIND_PORT}}";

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

    /** @return the document a proxy without a file starts from, listening on {@code bindPort} */
    public @NonNull String starting(int bindPort) {
        return this.startingDocument.replace(BIND_PORT, String.valueOf(bindPort));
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
}
