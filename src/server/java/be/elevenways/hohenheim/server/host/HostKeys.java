package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.HostTrustSlot;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.DurableFiles;
import be.elevenways.zenit.server.security.SshKeyType;
import be.elevenways.zenit.server.security.SshPublicKey;
import java.time.Duration;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE ssh trust and credential seam: every {@code ssh} argv the product ever builds
 * comes from here, verified against a known_hosts file Hohenheim MATERIALISES from
 * stored configuration on each use. {@link #sshArgv} is THE lane every caller takes --
 * host record, pin, per-host client identity, {@code IdentitiesOnly=yes} -- including
 * the backup lane, whose destination is a host record like any other. {@link
 * #pinnedArgv} is the trust half alone, and nothing in production calls it directly.
 *
 * AIDEV-NOTE: the trust store is the DATABASE, the file is a rendering of it. It is
 * rewritten before every connection precisely so an out-of-band edit of the file
 * cannot change what Hohenheim enforces -- the previous shape leaned on the OS
 * user's ambient {@code ~/.ssh/known_hosts}, which nothing in the product could read,
 * display or defend.
 *
 * AIDEV-NOTE: every read and write here goes through {@link HostTrustSlot#SSH} and
 * nothing else. The Incus TLS ceremony is the same STATE MACHINE ({@link HostPins}) over
 * a different slot, so a certificate PEM cannot reach the known_hosts writer at all --
 * before M074 both ceremonies wrote the same columns and only a runtime check stood
 * between a PEM and a materialised pin ssh could never match.
 *
 * AIDEV-NOTE: {@code HostKeyAlias} makes both lookup and verification key on a
 * constant we own ({@code hohenheim-host-<id>}) instead of the target spelling, so
 * re-addressing a host (new DNS name, new port) never silently drops the pin, and no
 * {@code [host]:port} known_hosts formatting subtlety can turn a mismatch into a miss.
 */
public final class HostKeys {

    private static final long SSH_KEYGEN_TIMEOUT_MILLIS = 20_000;
    private static final long SSH_KEYSCAN_TIMEOUT_MILLIS = 20_000;
    private static final int TOOL_OUTPUT_CAP_CHARS = 64 * 1024;

    /** What a rescan concluded about the key the host currently offers. */
    public enum ScanOutcome {
        /** The host had no pin; this scan established one (UNVERIFIED). */
        PINNED,
        /** The host offered exactly the pinned key. */
        UNCHANGED,
        /** The host offered a DIFFERENT key; nothing was re-pinned and the host is quarantined. */
        MISMATCH
    }

    /** One scanned host key in {@code known_hosts} spelling plus its operator-facing digest. */
    public record Offer(@NonNull String keyLine, @NonNull String fingerprint) {
    }

    /** The outcome of {@link #scanAndPin}; {@code previous} is set only on a mismatch. */
    public record ScanResult(@NonNull ScanOutcome outcome, @NonNull String fingerprint,
                             @Nullable String previous) {
    }

    /** An ssh target split into what the ssh client actually takes. */
    public record Target(@NonNull String destination, @NonNull String host, int port) {
    }

    /**
     * Refusal to connect at all, because the host has no pin or no client identity.
     * Fail-closed: there is no "just this once" path back to ambient trust.
     */
    public static final class HostTrustException extends IllegalStateException {

        /** {@link HostProbe.FailureKind} this refusal classifies as. */
        public final transient HostProbe.FailureKind kind;

        public HostTrustException(HostProbe.FailureKind kind, String message) {
            super(message);
            this.kind = kind;
        }
    }

    private HostKeys() {
    }

    // -- connecting -----------------------------------------------------------

    /**
     * THE ssh argv for a remote host. The {@code --} terminator stops ssh from parsing
     * the target as an option; the target validator refuses a leading dash for the same
     * reason and both must stay.
     *
     * @throws HostTrustException when the host is unpinned or has no client identity
     */
    public static @NonNull List<String> sshArgv(@NonNull Row server,
                                                @NonNull List<String> remoteCommand) {
        return sshArgv(server, remoteCommand, false);
    }

    /**
     * {@link #sshArgv} over the one connection every call with the host's pin, identity and target shares
     * ({@link SshMasters}): the lane of calls made by the hundred, such as the Docker API's.
     *
     * @throws HostTrustException when the host is unpinned or has no client identity
     */
    public static @NonNull List<String> sharedSshArgv(@NonNull Row server,
                                                      @NonNull List<String> remoteCommand) {
        return sshArgv(server, remoteCommand, true);
    }

    /**
     * {@link #sshArgv} for one call allowed {@code cap} that hands its remote command {@code stdinBytes}: one that
     * shares by {@link SshMasters#shares} takes the host's connection like {@link #sharedSshArgv}, any other, which may
     * hold its session for minutes, opens its own.
     *
     * @throws HostTrustException when the host is unpinned or has no client identity
     */
    public static @NonNull List<String> sshArgv(@NonNull Row server, @NonNull List<String> remoteCommand,
                                                @NonNull Duration cap, long stdinBytes) {
        return sshArgv(server, remoteCommand, SshMasters.shares(cap, stdinBytes));
    }

    private static @NonNull List<String> sshArgv(@NonNull Row server, @NonNull List<String> remoteCommand,
                                                 boolean shared) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        String pinned = server.get(HostTrustSlot.SSH.material());
        if (pinned == null || pinned.isBlank()) {
            throw new HostTrustException(HostProbe.FailureKind.NOT_PINNED,
                "Host '" + name + "' has no pinned SSH host key; scan and confirm it first");
        }
        String privateKey = server.get(HostTrustSlot.SSH.clientPrivate());
        if (privateKey == null || privateKey.isBlank()) {
            throw new HostTrustException(HostProbe.FailureKind.NO_IDENTITY,
                "Host '" + name + "' has no Hohenheim client key; rotate the SSH key and"
                    + " install the public half on the host");
        }
        Path identity = writeIdentity(server, privateKey);
        String target = server.get(HostModel.SSH_TARGET);
        List<String> options = new ArrayList<>(List.of(
            "-o", "IdentitiesOnly=yes",
            "-i", identity.toString(),
            "-o", "ConnectTimeout=10"));
        if (shared) {
            options.addAll(SshMasters.options(Objects.requireNonNull(sharedCredentials(server))));
        }
        List<String> argv = pinnedArgv(alias(server), pinned, target, options);
        argv.addAll(remoteCommand);
        return argv;
    }

    /**
     * What decides which ssh master a call with this host's credentials shares ({@link SshMasters}): the alias, the
     * normalised pin, the target and the client identity.
     *
     * @return the credentials, null for a host with no pin or no client identity, which reaches no master
     */
    static @Nullable List<String> sharedCredentials(@NonNull Row server) {
        String pinned = server.get(HostTrustSlot.SSH.material());
        String privateKey = server.get(HostTrustSlot.SSH.clientPrivate());
        if (pinned == null || pinned.isBlank() || privateKey == null || privateKey.isBlank()) {
            return null;
        }
        String pin;
        try {
            pin = keyLineOf(pinned);
        } catch (IllegalArgumentException notAKey) {
            pin = pinned.trim();
        }
        return List.of(alias(server), pin, String.valueOf((Object) server.get(HostModel.SSH_TARGET)), privateKey);
    }

    /**
     * The pinned-verification half of {@link #sshArgv}, ending in the {@code --}
     * terminator and the destination so a caller appends its remote command and nothing
     * else. It carries NO client identity, which is why {@link #sshArgv} is the lane
     * every production caller takes; the only direct callers are live tests that need
     * an ssh exchange independent of the code under test.
     *
     * AIDEV-NOTE: the pin is a REQUIRED parameter and there is no unpinned overload, on
     * purpose. The backup lane once hand-rolled its own argv and fell back to the OS
     * user's ambient {@code known_hosts} -- silent trust-on-first-use in a lane that was
     * supposed to be closed. Keeping the pin in the signature is what makes that
     * shape unexpressible rather than merely discouraged.
     *
     * @param alias the {@code HostKeyAlias} both lookup and verification key on
     * @param pinnedKeyLine a known_hosts key line ({@code <type> <base64>})
     * @param rawTarget {@code [user@]host[:port]}
     * @param extraOptions caller options (identity, timeouts) placed before the terminator
     */
    public static @NonNull List<String> pinnedArgv(@NonNull String alias,
                                                   @NonNull String pinnedKeyLine,
                                                   @Nullable String rawTarget,
                                                   @NonNull List<String> extraOptions) {
        Target target = parseTarget(rawTarget);
        Path knownHosts = writeKnownHosts(alias, pinnedKeyLine);
        List<String> argv = new ArrayList<>(List.of(ServerPrograms.SSH.command(),
            "-o", "BatchMode=yes",
            "-o", "StrictHostKeyChecking=yes",
            "-o", "UserKnownHostsFile=" + knownHosts,
            "-o", "GlobalKnownHostsFile=/dev/null",
            "-o", "HostKeyAlias=" + alias));
        argv.addAll(extraOptions);
        if (target.port() > 0) {
            argv.add("-p");
            argv.add(String.valueOf(target.port()));
        }
        argv.add("--");
        argv.add(target.destination());
        return argv;
    }

    /**
     * Split {@code [user@]host[:port]} into an ssh destination plus a real {@code -p}
     * port. A bracketless IPv6 literal keeps every colon (no port), which is why the
     * single-colon test exists.
     */
    public static @NonNull Target parseTarget(@Nullable String raw) {
        String value = trimmed(raw);
        String user = "";
        int at = value.lastIndexOf('@');
        if (at >= 0) {
            user = value.substring(0, at + 1);
            value = value.substring(at + 1);
        }
        int port = 0;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close > 0) {
                String rest = value.substring(close + 1);
                value = value.substring(1, close);
                if (rest.startsWith(":")) {
                    port = parsePort(rest.substring(1));
                }
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                port = parsePort(value.substring(colon + 1));
                value = value.substring(0, colon);
            }
        }
        return new Target(user + value, value, port);
    }

    private static int parsePort(String text) {
        try {
            int port = Integer.parseInt(text);
            return port > 0 && port < 65536 ? port : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // -- the trust ceremony ---------------------------------------------------

    /**
     * Scan the key the host currently offers and decide what it means: a first pin
     * (UNVERIFIED -- an operator still has to confirm the fingerprint out of band), an
     * unchanged pin, or a MISMATCH, which re-pins NOTHING and quarantines the host.
     *
     * @throws Violations when no acceptable key could be scanned
     */
    public static @NonNull ScanResult scanAndPin(@NonNull Row server) {
        Offer offer = scan(server);
        // The pin state machine is SHARED with the Incus certificate ceremony (HostPins);
        // only the scan itself, and the SLOT it lands in, are ssh-specific.
        return HostPins.apply(server, HostTrustSlot.SSH, offer.keyLine(), offer.fingerprint());
    }

    /**
     * Record the operator's out-of-band confirmation of the pinned fingerprint. Nothing
     * else in the product may set this flag: an unverified pin becoming verified without
     * a human comparing digests would make the whole ceremony decorative.
     */
    public static void confirm(@NonNull Row server) {
        HostPins.confirm(server, HostTrustSlot.SSH);
    }

    /**
     * Replace the pin with the key the host was last seen OFFERING -- the explicit
     * operator act a mismatch demands. The new pin is UNVERIFIED and the preflight
     * verdict is dropped, so the host walks the whole ceremony again before it can be
     * admitted; recovery is never a side effect of reconnecting.
     */
    public static void repin(@NonNull Row server) {
        HostPins.repin(server, HostTrustSlot.SSH, HostKeys::fingerprintOf);
    }

    /** The digest {@code ssh-keygen -lf} prints for a public key line. */
    public static @NonNull String fingerprintOf(@NonNull String keyLine) {
        return SshPublicKey.fingerprint(Base64.getDecoder().decode(keyLineOf(keyLine).split(" ")[1]));
    }

    /**
     * Ask the host which keys it offers, WITHOUT trusting any of them: ssh-keyscan
     * performs no authentication and this result is only ever compared or shown.
     *
     * @throws Violations {@code host_key_scan_failed} when nothing usable came back
     */
    public static @NonNull Offer scan(@NonNull Row server) {
        Target target = parseTarget(server.get(HostModel.SSH_TARGET));
        Scan scanned = scanAddress(target.host(), target.port());
        if (scanned.offer() == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_key_scan_failed")
                .withArg("target", String.valueOf((Object) server.get(HostModel.SSH_TARGET)))
                .withArg("detail", scanned.failure().isEmpty() ? "no host keys offered" : scanned.failure()));
        }
        return scanned.offer();
    }

    /**
     * What one scan of an address found: the key it offers that Hohenheim would pin, or why there is none.
     *
     * @param offer   the best pinnable key, null when none came back
     * @param failure ssh-keyscan's own words when none came back, empty when it said nothing
     */
    public record Scan(@Nullable Offer offer, @NonNull String failure) {
    }

    /**
     * Asks a host and port which keys it offers, as {@link #scan(Row)} does for a server record: no authentication,
     * waiting 10 seconds for an answer, the result only ever compared or shown.
     *
     * @param port the port, 0 for ssh's own
     */
    public static @NonNull Scan scanAddress(@NonNull String host, int port) {
        ServerPrograms.requireOnController(ServerPrograms.SSH_KEYSCAN,
            HohenheimMicrocopy.HOST_PROGRAM.of("so_key_scan"));
        // Only the pinnable families (SshKeyType.hostKeyScanTypes): every other family is one more unauthenticated
        // connection OpenSSH 9.8+ penalizes, and the scan's own next login was refused for it (daystrom, run 1958).
        List<String> argv = new ArrayList<>(List.of(ServerPrograms.SSH_KEYSCAN.command(), "-T", "10", "-t",
            SshKeyType.hostKeyScanTypes()));
        if (port > 0) {
            argv.add("-p");
            argv.add(String.valueOf(port));
        }
        argv.add("--");
        argv.add(host);
        String scanned;
        String failure;
        try {
            ProcessOutcome result = Subprocess.of(argv)
                .collectStdout(TOOL_OUTPUT_CAP_CHARS)
                .stderrLimit(TOOL_OUTPUT_CAP_CHARS)
                .timeout(Duration.ofMillis(SSH_KEYSCAN_TIMEOUT_MILLIS))
                .stopGrace(Duration.ZERO)
                .runChecked();
            scanned = result.stdout().text();
            failure = result.failureText();
        } catch (IOException notRun) {
            scanned = "";
            failure = String.valueOf(notRun.getMessage());
        }

        Offer best = null;
        int bestRank = Integer.MAX_VALUE;
        for (String line : scanned.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            // ssh-keyscan prints "<host> <type> <base64>"; tolerate a bare "<type> <base64>".
            String type = parts.length >= 3 ? parts[1] : parts.length == 2 ? parts[0] : null;
            String blob = parts.length >= 3 ? parts[2] : parts.length == 2 ? parts[1] : null;
            if (type == null || blob == null || !blob.startsWith("AAAA")) {
                continue;
            }
            // The pinnable types and their order are SshKeyType's facts; a type without a rank is never pinned.
            SshKeyType known = SshKeyType.ofWireName(type);
            Integer rank = known == null ? null : known.hostKeyPreference();
            if (rank != null && rank < bestRank) {
                bestRank = rank;
                String keyLine = type + " " + blob;
                best = new Offer(keyLine, fingerprintOf(keyLine));
            }
        }
        return new Scan(best, best == null ? failure.strip() : "");
    }

    // -- the per-host client identity -----------------------------------------

    /** Generate the host's client keypair if it has none; returns true when one was made. */
    public static boolean ensureIdentity(@NonNull Row server) {
        return HostIdentities.ensure(server, HostTrustSlot.SSH, () -> rotateIdentity(server));
    }

    /**
     * Mint a FRESH client keypair for this host. From the moment this returns no new ssh
     * channel uses the old key: the shared connection it authenticated is ended in the same
     * save, its calls in flight with it ({@link SshMasters#install}); the operator installs the
     * new public half on the remote's authorized_keys.
     */
    public static void rotateIdentity(@NonNull Row server) {
        ServerPrograms.requireOnController(ServerPrograms.SSH_KEYGEN,
            HohenheimMicrocopy.HOST_PROGRAM.of("so_ssh_key"));
        // ssh-keygen writes the public half beside the private one, as <file>.pub.
        HostIdentities.rotate(server, HostTrustSlot.SSH, "hohenheim-hostkey", "id_ed25519", "id_ed25519.pub", true,
            (privateHalf, publicHalf, name) -> Subprocess.of(ServerPrograms.SSH_KEYGEN.command(),
                    "-q", "-t", "ed25519", "-N", "", "-C", "hohenheim-" + name, "-f", privateHalf.toString())
                .collectStdout(TOOL_OUTPUT_CAP_CHARS)
                .stderrLimit(TOOL_OUTPUT_CAP_CHARS)
                .timeout(Duration.ofMillis(SSH_KEYGEN_TIMEOUT_MILLIS))
                .stopGrace(Duration.ZERO));
    }

    // -- the materialised trust store -----------------------------------------

    /** The known_hosts key we control, independent of how the host is addressed. */
    static @NonNull String alias(@NonNull Row server) {
        return "hohenheim-host-" + server.get(HostModel.ID);
    }

    /**
     * Hohenheim's OWN ssh store, never the OS user's ~/.ssh, and namespaced per
     * CONTROLLER exactly like every daemon resource name.
     *
     * AIDEV-NOTE: the namespace is not decoration. Both file names below are keyed on the
     * host record's ID, and a record id is only unique WITHIN one control-plane database
     * -- so two controllers sharing a data directory materialise different machines' host
     * keys and private identities onto the same two paths, and {@code writeFile} rewrites
     * whichever was there. Observed 2026-08-07 with four parallel test forks, each with
     * its own database and therefore its own {@code servers.id = 1}: ssh presented the
     * other fork's private key and daystrom answered "Permission denied (publickey)" --
     * a credential mix-up that reads as an unrelated auth failure. Same reasoning, same
     * token, as the per-controller daemon resource names.
     */
    static @NonNull Path storeDirectory() {
        Path directory = DataDirectory.resolve("host-ssh", ControllerIdentity.token());
        try {
            Files.createDirectories(directory);
            // Owner-only where the filesystem allows it; DurableFiles logs a mount that does not.
            DurableFiles.restrictDirectoryToOwner(directory);
        } catch (IOException | UncheckedIOException e) {
            throw new IllegalStateException("Cannot create the host ssh store at "
                + directory + ": " + e.getMessage(), e);
        }
        return directory;
    }

    /**
     * Reduce any public-key spelling to the {@code <type> <base64>} pair a known_hosts
     * line takes after its host field. Operators paste whole {@code ssh-keyscan} lines
     * (which carry a hostname) and whole {@code .pub} files (which carry a comment);
     * both must land on the same two tokens, or the alias we prepend would produce a
     * three-field line ssh silently never matches.
     *
     * @throws IllegalArgumentException when the text holds no key blob
     */
    public static @NonNull String keyLineOf(@NonNull String text) {
        String[] tokens = text.trim().split("\\s+");
        for (int index = 1; index < tokens.length; index++) {
            if (tokens[index].length() > 32 && tokens[index].startsWith("AAAA")) {
                return tokens[index - 1] + " " + tokens[index];
            }
        }
        throw new IllegalArgumentException("Not a public key line: " + text);
    }

    private static Path writeKnownHosts(String alias, String pinnedKey) {
        Path file = storeDirectory().resolve("known_hosts-" + alias);
        return writeFile(file, alias + " " + keyLineOf(pinnedKey) + "\n");
    }

    private static Path writeIdentity(Row server, String privateKey) {
        Path file = storeDirectory().resolve("id-" + server.get(HostModel.ID));
        String body = privateKey.endsWith("\n") ? privateKey : privateKey + "\n";
        return writePrivateKey(file, body);
    }

    /**
     * Writes a private key readable by its owner only from its first byte: staged empty, narrowed, then filled and
     * moved into place atomically, as zenit writes its keyring. A key already there with exactly this content is
     * narrowed in place.
     *
     * @throws Violations {@code host_identity_not_private} naming the file when it cannot be kept to its owner (its
     *                    filesystem refuses the mode, or a symbolic link stands in its place); nothing is written
     */
    static Path writePrivateKey(Path file, String body) {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && body.equals(Files.readString(file, StandardCharsets.UTF_8))) {
                requireOwnerOnly(file, file);
                return file;
            }
            try (AtomicFiles.Staged staged = AtomicFiles.stage(file)) {
                requireOwnerOnly(staged.path(), file);
                Files.writeString(staged.path(), body, StandardCharsets.UTF_8);
                staged.commit();
            }
            return file;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot write " + file + ": " + e.getMessage(), e);
        }
    }

    /** @throws Violations {@code host_identity_not_private} when {@code path} cannot be narrowed to its owner */
    private static void requireOwnerOnly(Path path, Path named) {
        boolean ownerOnly;
        try {
            ownerOnly = DurableFiles.restrictToOwner(path);
        } catch (UncheckedIOException notItsOwn) {
            ownerOnly = false;
        }
        if (!ownerOnly) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_identity_not_private")
                .withArg("path", named.toString()));
        }
    }

    /**
     * Rewrite a public file (known hosts) from the database unless it already says exactly this, then narrow it to its
     * owner where the filesystem allows it (DurableFiles logs a mount that does not): it holds nothing secret.
     */
    private static Path writeFile(Path file, String content) {
        try {
            if (!Files.exists(file) || !content.equals(Files.readString(file, StandardCharsets.UTF_8))) {
                Files.writeString(file, content, StandardCharsets.UTF_8);
            }
            DurableFiles.restrictToOwner(file);
            return file;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot write " + file + ": " + e.getMessage(), e);
        }
    }
}
