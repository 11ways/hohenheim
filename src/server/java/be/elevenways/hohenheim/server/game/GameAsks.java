package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * The registry of the protocols a game package may ask a server by ({@link GameAsk}), and the ones Hohenheim itself
 * speaks: the Minecraft server-list ping, RCON, a line typed into the console and read back from its output, and a
 * GET of the server's own web interface answering JSON. Another module registers its own the same way.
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

    /** The RCON setting naming the app variable that holds its password. */
    public static final String PASSWORD = "password";

    /** The web interface's setting holding the path it is asked on. */
    public static final String PATH = "path";

    /** The web interface's setting naming the app variable that holds its token, sent as a bearer token. */
    public static final String TOKEN = "token";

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
            int count = lines.size();
            List<@Nullable String> answers = RconPackets.answers(asking.lane().exchange(port,
                RconPackets.request(password.reveal(), lines), soFar -> RconPackets.complete(soFar, count),
                RconPackets.MAX_BODY * (count + 1), asking.within()), count);
            // A sign-in that answered no line whole is no answer; a line that got none is said as such by its fact.
            return answers == null || answers.stream().allMatch(Objects::isNull) ? null : new Answer(null, answers);
        }
    }

    /**
     * AIDEV-NOTE: the console is THE app's console (InstanceConsoles), the one every viewer and the console command
     * share, so each line asked shows in it like a typed one; its output is read only from after the lines were sent
     * (the ring a follow replays first is skipped) and redacted as every viewer's is. A server that answers in the
     * same breath as other output is read by the facts' patterns, so every fact of this protocol declares one; the
     * wait ends once each pattern found its answer, or with the asking's wait.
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
            // The asking's wait counts the attach and the send too (Asking.within, as a port's connect counts), so a
            // round's time limit cuts a console ask as it cuts every other.
            long deadline = Now.millis() + asking.within().toMillis();
            List<Pattern> patterns = asking.patterns().stream().filter(Objects::nonNull).toList();
            StringBuilder heard = new StringBuilder();
            boolean[] listening = {false};
            CompletableFuture<Void> answered = new CompletableFuture<>();
            try (InstanceConsoles.Viewer console = InstanceConsoles.attach(asking.instanceId())) {
                console.follow(chunk -> {
                    String text;
                    synchronized (heard) {
                        if (!listening[0] || heard.length() >= MAX_CONSOLE) {
                            return;
                        }
                        heard.append(chunk, 0, Math.min(chunk.length(), MAX_CONSOLE - heard.length()));
                        text = heard.toString();
                    }
                    if (patterns.stream().allMatch(pattern -> GamePatterns.finds(pattern, text))) {
                        answered.complete(null);
                    }
                });
                synchronized (heard) {
                    // What the follow replayed above came before the lines: only what follows them is their answer.
                    listening[0] = true;
                }
                if (Now.millis() >= deadline) {
                    // The wait went on reaching the console: no line is sent that nobody would wait for.
                    return null;
                }
                for (String line : asking.lines()) {
                    InstanceConsoles.sendCommand(asking.instanceId(), line);
                }
                long left = deadline - Now.millis();
                if (left > 0) {
                    try {
                        Pace.await(answered, Duration.ofMillis(left));
                    } catch (TimeoutException | ExecutionException partly) {
                        // What arrived within the wait is the answer, however much of it the patterns find.
                    }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return null;
            } catch (RuntimeException unreachable) {
                // Not running, no console on its runtime, or the send refused: no answer.
                return null;
            }
            String text;
            synchronized (heard) {
                text = heard.toString();
            }
            return text.isBlank() ? null : new Answer(null, Collections.nCopies(asking.lines().size(), text));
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
}
