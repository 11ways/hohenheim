package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The addresses of the servers this one cannot do without: its name servers and the spam service it shares bans with.
 *
 * AIDEV-NOTE: a ban over everything drops the answers to what this server asks too. Without a name server it resolves
 * nothing any more, the never-ban names included, and without the spam service it hears of no lift.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NeededServers extends ResolvedHostnames {

    /** This host's resolver configuration, and the servers behind systemd-resolved's own stub where that is used. */
    private static final List<Path> RESOLVER_FILES = List.of(Path.of("/etc/resolv.conf"),
        Path.of("/run/systemd/resolve/resolv.conf"));

    // After the files: it reads them as it is made.
    public static final NeededServers INSTANCE = new NeededServers();

    private volatile List<Path> resolverFiles = RESOLVER_FILES;

    private NeededServers() {
    }

    /** Test seam: read other resolver files (null restores the host's own). */
    void readFrom(@Nullable List<Path> files) {
        this.resolverFiles = Objects.requireNonNullElse(files, RESOLVER_FILES);
    }

    @Override
    @NonNull Set<String> hostnames() {
        Set<String> needed = new LinkedHashSet<>();
        for (Path file : this.resolverFiles) {
            nameServersIn(file).stream().filter(IpLiterals::isLiteral).forEach(needed::add);
        }
        String spamService = SpamserviceConnection.get().snapshot().address();
        String host = spamService == null ? null : URI.create(spamService).getHost();
        if (host != null) {
            needed.add(IpRanges.stripBrackets(host));
        }
        return needed;
    }

    @Override
    @NonNull String kind() {
        return "needed server";
    }

    /** @return what the {@code nameserver} lines of a resolver configuration name, none for one that cannot be read */
    static @NonNull List<String> nameServersIn(@NonNull Path file) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file);
        } catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
        List<String> servers = new ArrayList<>();
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2 && parts[0].equals("nameserver")) {
                servers.add(parts[1]);
            }
        }
        return servers;
    }
}
