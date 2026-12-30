package be.elevenways.hohenheim.server.trap;

import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Who tried what, for the one question the trap decides: whether this password lets this address in.
 *
 * AIDEV-NOTE: an address is let in at a password between its 2nd and 5th try, the number fixed per address by a
 * secret of this trap, and from then on with that name and password alone, as a real server would. Who was let in and
 * when is kept in a file of the trap's own, so a restart changes neither that nor the sign-ins of the day. An IPv6
 * address counts as its whole /64. Everything held is bounded: the address longest unseen is forgotten first.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class TrapVisitors {

    private static final int FIRST_TRY = 2;
    private static final int CHOICES = 4;
    private static final int REMEMBERED = 10_000;
    private static final int LINES_KEPT = 4 * REMEMBERED;
    private static final int SECRET_BYTES = 32;
    private static final Duration A_DAY = Duration.ofDays(1);

    /** The one login an address has here: its name, the digest of its password, and its sign-ins of the last day. */
    private record Login(@NonNull String who, @NonNull String name, @NonNull String password,
                         @NonNull Deque<Long> times) {
    }

    private final TrapLimits limits;
    private final Path file;
    private final byte[] secret;
    private final Dry dry = new Dry();
    private final Cache<String, Integer> tries = new Cache<>(REMEMBERED, 0);
    private final Cache<String, Login> logins = new Cache<>(REMEMBERED, 0);
    private final Map<String, Integer> open = new HashMap<>();
    private int allOpen;
    private int linesInFile;
    /** The length at which the file is written again: always well past what is still remembered. */
    private int rewriteAt = LINES_KEPT;

    TrapVisitors(@NonNull Path state, @NonNull TrapLimits limits) throws IOException {
        this.limits = limits;
        this.file = state.resolve("logins.jsonl");
        Path secretFile = state.resolve("secret");
        if (!Files.exists(secretFile)) {
            byte[] made = new byte[SECRET_BYTES];
            new SecureRandom().nextBytes(made);
            AtomicFiles.write(secretFile, made);
        }
        this.secret = Files.readAllBytes(secretFile);
        this.load();
    }

    /** @return the key an address is counted under */
    static @NonNull String who(@NonNull String address) {
        String key = IpLiterals.subnetKey(address);
        return key == null ? address : key;
    }

    /** @return whether the password lets the address in, this try counted */
    synchronized boolean lets(@NonNull String address, @NonNull String name, @NonNull String password) {
        String who = who(address);
        Login login = this.logins.get(who);
        if (login != null) {
            return login.name().equals(name) && login.password().equals(this.digest(who, password))
                && this.today(login) < this.limits.signInsPerDay();
        }
        Integer before = this.tries.get(who);
        int tried = before == null ? 1 : before + 1;
        this.tries.set(who, tried);
        if (tried < this.lettingIn(who) || name.isEmpty() || password.isEmpty()) {
            return false;
        }
        this.tries.remove(who);
        this.logins.set(who, new Login(who, name, this.digest(who, password), new ArrayDeque<>()));
        return true;
    }

    /** @return at which of its tries the address is let in */
    int lettingIn(@NonNull String who) {
        return FIRST_TRY + Character.digit(this.digest(who, "").charAt(0), 16) % CHOICES;
    }

    /** @return the limit the sign-in would pass, null when it has its place, held until {@link #left} */
    synchronized TrapEvent.@Nullable Limit enter(@NonNull String address) throws IOException {
        String who = who(address);
        if (this.allOpen >= this.limits.sessions()) {
            return TrapEvent.Limit.SESSIONS;
        }
        if (this.open.getOrDefault(who, 0) >= this.limits.sessionsPerAddress()) {
            return TrapEvent.Limit.SESSIONS_OF_ADDRESS;
        }
        Login login = this.logins.get(who);
        if (login == null || this.today(login) >= this.limits.signInsPerDay()) {
            return TrapEvent.Limit.SIGN_INS;
        }
        long now = Now.millis();
        this.keep(login, now);
        login.times().addLast(now);
        this.open.merge(who, 1, Integer::sum);
        this.allOpen++;
        return null;
    }

    /** Gives back the place of a session that ended. */
    synchronized void left(@NonNull String address) {
        this.allOpen--;
        this.open.computeIfPresent(who(address), (who, count) -> count > 1 ? count - 1 : null);
    }

    private int today(@NonNull Login login) {
        long dayAgo = Now.millis() - A_DAY.toMillis();
        while (!login.times().isEmpty() && login.times().peekFirst() <= dayAgo) {
            login.times().removeFirst();
        }
        return login.times().size();
    }

    private @NonNull String digest(@NonNull String who, @NonNull String text) {
        MessageDigest digest = DigestAlgorithm.SHA_256.digest();
        digest.update(this.secret);
        digest.update(who.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest.digest());
    }

    private void keep(@NonNull Login login, long at) throws IOException {
        if (this.linesInFile >= this.rewriteAt) {
            this.rewrite();
        }
        Files.writeString(this.file, this.line(login, at), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
        this.linesInFile++;
    }

    private @NonNull String line(@NonNull Login login, long at) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", at);
        line.put("who", login.who());
        line.put("name", login.name());
        line.put("password", login.password());
        return this.dry.toJson(line) + "\n";
    }

    private void load() throws IOException {
        if (!Files.exists(this.file)) {
            return;
        }
        long forgotten = Now.millis() - this.limits.kept().toMillis();
        List<String> lines = Files.readAllLines(this.file, StandardCharsets.UTF_8);
        for (String line : lines) {
            try {
                if (!(this.dry.parseJsonTree(line) instanceof Map<?, ?> fields)) {
                    continue;
                }
                long at = TrapEvent.number(fields, "at");
                if (at < forgotten) {
                    continue;
                }
                this.logins.getOrCompute(TrapEvent.text(fields, "who"), who -> new Login(who,
                    TrapEvent.text(fields, "name"), TrapEvent.text(fields, "password"), new ArrayDeque<>()))
                    .times().addLast(at);
            } catch (IllegalArgumentException | IllegalStateException unreadable) {
                // A line a stop cut short: that one sign-in is not remembered.
                continue;
            }
        }
        this.rewrite();
    }

    /** Writes the file again with what is still remembered: a sign-in of the last day each, else the last one. */
    private void rewrite() throws IOException {
        StringBuilder text = new StringBuilder();
        int lines = 0;
        List<Login> all = new ArrayList<>();
        this.logins.any(login -> {
            all.add(login);
            return false;
        });
        for (Login login : all) {
            Long last = login.times().peekLast();
            if (last == null) {
                continue;
            }
            if (this.today(login) == 0) {
                login.times().addLast(last);
            }
            for (Long at : login.times()) {
                text.append(this.line(login, at));
                lines++;
            }
        }
        AtomicFiles.writeString(this.file, text.toString());
        this.linesInFile = lines;
        this.rewriteAt = Math.max(LINES_KEPT, 2 * lines);
    }
}
