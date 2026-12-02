package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.hohenheim.server.instance.ServerListPing;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.net.RconPackets;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.security.Secret;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The registry of the protocols a game package may ask a server by ({@link GameAsk}), and the ones Hohenheim itself
 * speaks: the Minecraft server-list ping, RCON, a line typed into the console and read back from its output, a
 * GET of the server's own web interface answering JSON, and a file of the app's own folder. Another module registers
 * its own the same way.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class GameAsks {

    public static final Registry<GameAsk> REGISTRY = Registry.autoLoaded(HohenheimIds.id("game_ask"));

    /** The server-list ping: one structured status answer (players, version, description). */
    public static final GameAsk SERVER_LIST_PING = register(new PingAsk());

    /** RCON: a sign-in with the password the app's variable holds, then each line, one text answer each. */
    public static final GameAsk RCON = register(new RconAsk());

    /** The console: each line typed into it, the answer read from what it says next by the facts' patterns. */
    public static final GameAsk CONSOLE = register(new ConsoleAsk());

    /** The server's own web interface: one GET of a path on one of its ports, answered with JSON. */
    public static final GameAsk HTTP_JSON = register(new HttpJsonAsk());

    /** A file of the app's own folder: each line a path inside it, its text read by the facts' patterns. */
    public static final GameAsk FILE = register(new FileAsk());

    /** The RCON setting naming the app variable that holds its password. */
    public static final String PASSWORD = "password";

    /** The web interface's setting holding the path it is asked on. */
    public static final String PATH = "path";

    /** The web interface's setting naming the app variable that holds its token, sent as a bearer token. */
    public static final String TOKEN = "token";

    /** The file ask's setting naming the app's folder (one of its volumes) its paths are inside. */
    public static final String VOLUME = "volume";

    /** The most of one file a file ask reads; a longer file is no answer. */
    static final int MAX_FILE = 256 * 1024;

    /** The most a web interface's answer may be; a longer one is no answer. */
    static final int MAX_JSON = 256 * 1024;

    /** The most of a console's output one asking holds. */
    static final int MAX_CONSOLE = 64 * 1024;

    /** A path a web interface is asked on: from its root, printable, no query fragment or spaces. */
    private static final Pattern WEB_PATH = Pattern.compile("/[A-Za-z0-9._~!$&'()*+,;=:@%/?-]{0,255}");

    private GameAsks() {
    }

    private static @NonNull GameAsk register(@NonNull GameAsk ask) {
        REGISTRY.add(ask.id(), GameAsks.class, ask);
        return ask;
    }

    /**
     * THE listening to an app's console around a send: what the console says from the moment before {@code send}
     * runs, then what the send itself read back (an RCON reply), until every pattern finds its answer in it or the
     * wait ends.
     *
     * AIDEV-NOTE: the console is THE app's console (InstanceConsoles); its output is read only from after the follow
     * attached (the ring a follow replays first is skipped) and redacted as every viewer's is. An app whose console
     * cannot be followed (none on its runtime) is heard by what the send read back alone: the send is never skipped
     * for it, since a caller may need its lines sent (a snapshot's pause) more than it needs to hear them.
     *
     * @param send sends the lines and answers what it read back itself, empty for nothing; what it throws is thrown
     * @return what was heard; null when the wait ran out before anything was sent, so nothing was
     */
    public static @Nullable String heard(int instanceId, @NonNull List<Pattern> patterns, @NonNull Duration within,
                                         @NonNull Supplier<String> send) throws InterruptedException {
        // The wait counts the attach and the send too, as a port's connect counts in an asking.
        long deadline = Now.millis() + within.toMillis();
        StringBuilder heard = new StringBuilder();
        boolean[] listening = {false};
        CompletableFuture<Void> answered = new CompletableFuture<>();
        InstanceConsoles.Viewer console;
        try {
            console = InstanceConsoles.attach(instanceId);
        } catch (RuntimeException unfollowed) {
            console = null;
        }
        try {
            if (console != null) {
                console.follow(chunk -> {
                    String text;
                    synchronized (heard) {
                        if (!listening[0]) {
                            return;
                        }
                        text = append(heard, chunk);
                    }
                    if (allFound(patterns, text)) {
                        answered.complete(null);
                    }
                });
            }
            synchronized (heard) {
                // What the follow replayed above came before the lines: only what follows them is their answer.
                listening[0] = true;
            }
            if (Now.millis() >= deadline) {
                // The wait went on reaching the console: no line is sent that nobody would wait for.
                return null;
            }
            String replied = send.get();
            String text;
            synchronized (heard) {
                text = replied.isEmpty() ? heard.toString() : append(heard, replied);
            }
            long left = deadline - Now.millis();
            if (console != null && !allFound(patterns, text) && left > 0) {
                try {
                    Pace.await(answered, Duration.ofMillis(left));
                } catch (TimeoutException | ExecutionException partly) {
                    // What arrived within the wait is the answer, however much of it the patterns find.
                }
            }
        } finally {
            if (console != null) {
                console.close();
            }
        }
        synchronized (heard) {
            return heard.toString();
        }
    }

    /** @return the text heard so far, {@code more} appended within {@link #MAX_CONSOLE} */
    private static @NonNull String append(@NonNull StringBuilder heard, @NonNull String more) {
        if (heard.length() < MAX_CONSOLE) {
            heard.append(more, 0, Math.min(more.length(), MAX_CONSOLE - heard.length()));
        }
        return heard.toString();
    }

    private static boolean allFound(@NonNull List<Pattern> patterns, @NonNull String text) {
        return patterns.stream().allMatch(pattern -> GamePatterns.finds(pattern, text));
    }

    private static final class PingAsk implements GameAsk {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("server_list_ping"); }
        @Override public @NonNull Microcopy label() {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_ask_server_list_ping");
        }
        @Override public boolean asksLines() { return false; }
        @Override public @NonNull Set<String> settings() { return Set.of(); }
        @Override public @NonNull Set<String> variableSettings() { return Set.of(); }

        @Override
        public @Nullable Answer ask(@NonNull Asking asking) {
            int port = Objects.requireNonNull(asking.port(), "a ping asks on a port");
            Map<String, Object> status = ServerListPing.read(asking.lane().exchange(port, ServerListPing.request(port),
                ServerListPing::complete, ServerListPing.MAX_ANSWER, asking.within()));
            return status == null ? null : new Answer(status, List.of());
        }
    }

    private static final class RconAsk implements GameAsk {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("rcon"); }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_ask_rcon"); }
        @Override public boolean asksLines() { return true; }
        @Override public @NonNull Set<String> settings() { return Set.of(PASSWORD); }
        @Override public @NonNull Set<String> variableSettings() { return Set.of(PASSWORD); }

        @Override
        public boolean canAsk(@NonNull Asking asking) {
            Secret password = asking.secrets().get(PASSWORD);
            return password != null && !password.reveal().isEmpty() && !asking.lines().isEmpty()
                && asking.port() != null;
        }

        @Override
        public @Nullable Answer ask(@NonNull Asking asking) {
            if (!this.canAsk(asking)) {
                return null;
            }
            Secret password = Objects.requireNonNull(asking.secrets().get(PASSWORD), "canAsk holds a password");
            int port = Objects.requireNonNull(asking.port(), "canAsk holds a port");
            List<String> lines = asking.lines();
            String signIn = password.reveal();
            List<@Nullable String> answers = asking.lane().converse(port, asking.within(),
                turns -> RconPackets.ask(signIn, lines, turns, asking.within()));
            // A sign-in that answered no line whole is no answer; a line that got none is said as such by its fact.
            return answers == null || answers.stream().allMatch(Objects::isNull) ? null : new Answer(null, answers);
        }
    }

    /**
     * AIDEV-NOTE: each line asked shows in the app's console like a typed one, its answer heard through
     * {@link #heard}. A server that answers in the same breath as other output is read by the facts' patterns, so
     * every fact of this protocol declares one; the wait ends once each pattern found its answer, or with the asking's
     * wait.
     */
    private static final class ConsoleAsk implements GameAsk {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("console"); }
        @Override public @NonNull Microcopy label() {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_ask_console");
        }
        @Override public boolean asksLines() { return true; }
        @Override public boolean onPort() { return false; }
        @Override public boolean needsPattern() { return true; }

        @Override
        public @NonNull Microcopy says(GamePackage.@NonNull Ask ask) {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_ask_console").withArg("every", ask.every());
        }
        @Override public @NonNull Set<String> settings() { return Set.of(); }
        @Override public @NonNull Set<String> variableSettings() { return Set.of(); }

        @Override
        public @Nullable Answer ask(@NonNull Asking asking) {
            if (asking.lines().isEmpty()) {
                return null;
            }
            List<Pattern> patterns = asking.patterns().stream().filter(Objects::nonNull).toList();
            String text;
            try {
                text = heard(asking.instanceId(), patterns, asking.within(), () -> {
                    for (String line : asking.lines()) {
                        InstanceConsoles.sendCommand(asking.instanceId(), line);
                    }
                    return "";
                });
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return null;
            } catch (RuntimeException unreachable) {
                // Not running, no console on its runtime, or the send refused: no answer.
                return null;
            }
            return text == null || text.isBlank() ? null
                : new Answer(null, Collections.nCopies(asking.lines().size(), text));
        }
    }

    /**
     * AIDEV-NOTE: the web interface is reached as every health check reaches an app: through
     * {@link PublishedPortProbe} on the workload host's loopback, at one of the app's own published ports, never a
     * host or URL of the package's choosing. Its token is a variable's value, sent as a header the lane never puts in
     * a process's argv.
     */
    private static final class HttpJsonAsk implements GameAsk {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("http_json"); }
        @Override public @NonNull Microcopy label() {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_ask_http_json");
        }
        @Override public boolean asksLines() { return false; }
        @Override public @NonNull Set<String> settings() { return Set.of(PATH, TOKEN); }
        @Override public @NonNull Set<String> variableSettings() { return Set.of(TOKEN); }

        @Override
        public @NonNull Microcopy says(GamePackage.@NonNull Ask ask) {
            String variable = ask.settings().get(TOKEN);
            return (variable == null ? HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_ask_http")
                : HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_ask_http_token").withArg("variable", variable))
                .withArg("port", String.valueOf(ask.port())).withArg("path", String.valueOf(ask.settings().get(PATH)))
                .withArg("every", ask.every());
        }

        @Override
        public boolean admits(@NonNull String setting, @NonNull String value) {
            if (!PATH.equals(setting)) {
                return true;
            }
            if (!WEB_PATH.matcher(value).matches() || value.startsWith("//")) {
                return false;
            }
            try {
                // A path the lane's URL could not carry (a broken %-escape) is refused here, never at every asking.
                return PublishedPortProbe.targetOf(1, value).getPath() != null;
            } catch (IllegalArgumentException malformed) {
                return false;
            }
        }

        @Override
        public @Nullable Answer ask(@NonNull Asking asking) {
            String path = asking.settings().get(PATH);
            if (asking.port() == null || path == null) {
                return null;
            }
            PublishedPortProbe.HttpAnswer answer = asking.lane().get(asking.port(), path,
                asking.secrets().get(TOKEN), MAX_JSON, asking.within());
            if (answer == null || answer.status() < 200 || answer.status() >= 300) {
                return null;
            }
            try {
                // Strict JSON with the parser's own depth bound: the text comes from whatever answers the port.
                Map<String, Object> structure = RawValues.mapOrNull(new Dry().parseJsonTree(
                    new String(answer.body(), StandardCharsets.UTF_8)));
                return structure == null ? null : new Answer(structure, List.of());
            } catch (RuntimeException | StackOverflowError malformed) {
                return null;
            }
        }
    }

    /**
     * AIDEV-NOTE: a file of the app's OWN folder (one of its volumes, by name), read through the file manager's one
     * read lane ({@link InstanceFiles}) on the round's system thread: each line is a path inside that folder, never
     * absolute or leaving it (refused when the package is saved, {@link GamePackages#insideFolder}), and a file past
     * {@link #MAX_FILE}, a link or nothing at all is no answer for its line. Reading sends the server nothing.
     */
    private static final class FileAsk implements GameAsk {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("file"); }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_ask_file"); }
        @Override public boolean asksLines() { return true; }
        @Override public boolean onPort() { return false; }
        @Override public boolean needsPattern() { return true; }
        @Override public @NonNull Set<String> settings() { return Set.of(VOLUME); }
        @Override public @NonNull Set<String> variableSettings() { return Set.of(); }
        @Override public InstanceFigures.@NonNull Why silence() { return InstanceFigures.Why.NO_FILE; }

        @Override
        public boolean admits(@NonNull String setting, @NonNull String value) {
            return !VOLUME.equals(setting) || GamePackages.VOLUME_NAME.matcher(value).matches();
        }

        @Override
        public boolean admitsLine(@NonNull String line) {
            return GamePackages.insideFolder(line);
        }

        @Override
        public @NonNull Microcopy says(GamePackage.@NonNull Ask ask) {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_ask_file")
                .withArg("volume", String.valueOf(ask.settings().get(VOLUME))).withArg("every", ask.every());
        }

        @Override
        public @NonNull Microcopy saysLine(@NonNull String line) {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_asked_file").withArg("ask", this.label())
                .withArg("line", line);
        }

        @Override
        public boolean canAsk(@NonNull Asking asking) {
            return asking.settings().get(VOLUME) != null && !asking.lines().isEmpty();
        }

        @Override
        public @Nullable Answer ask(@NonNull Asking asking) {
            if (!this.canAsk(asking)) {
                return null;
            }
            String root;
            try {
                root = OwnedFileParts.volumeRoot(InstanceVolumes.declaredPaths(asking.instanceId()),
                    Objects.requireNonNull(asking.settings().get(VOLUME), "canAsk holds a volume"));
            } catch (RuntimeException unreadable) {
                // Its folders cannot be named now: no answer for this ask, as a file that cannot be read is none, and
                // never the end of the round's other asks (a port's ping still reads).
                return null;
            }
            if (root == null) {
                return null;
            }
            List<@Nullable String> answers = new ArrayList<>();
            for (String line : asking.lines()) {
                answers.add(textOf(asking.instanceId(), root.replaceAll("/+$", "") + "/" + line));
            }
            return answers.stream().allMatch(Objects::isNull) ? null : new Answer(null, answers);
        }

        /** @return the file's text, null when no regular file within the bound is there or it cannot be read now */
        private static @Nullable String textOf(int instanceId, @NonNull String path) {
            try {
                InstanceFiles files = new InstanceFiles();
                FileRoot root = FileRoot.app(instanceId);
                InstanceFiles.Entry found = files.stat(root, path);
                if (found == null || !"FILE".equals(found.kind()) || found.size() > MAX_FILE) {
                    return null;
                }
                return files.readText(root, path);
            } catch (RuntimeException unreadable) {
                // Stopped, no files on its runtime, or the path refused: no answer.
                return null;
            }
        }
    }
}
