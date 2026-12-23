package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.hohenheim.test.instance.FakeMinecraftServer;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The ways a game package asks a server read what they are told and nothing more: facts read by pattern from an RCON
 * answer, an author's pattern that would never end read as no value within its bound, an answer that held nothing kept
 * until its fact is due again, and a server's own web interface asked for JSON on its port, its token sent and never
 * printed, through both lanes a published port is reached on.
 *
 * AIDEV-NOTE: the console's way of asking is proven where a scripted console runs (PlacedConsoleCommandTest).
 */
class GameAsksTest {

    /** A package asking RCON for TPS and the world's size by its own commands, and who is banned. */
    private static final String RCON_PACKAGE = """
        {
          "v": 1,
          "name": "Pattern server",
          "asks": {
            "rcon": {"protocol": "hohenheim:rcon", "port": "rcon", "password": "RCON_PASSWORD", "every": 60}
          },
          "facts": {
            "tps": {"type": "hohenheim:text", "label": "TPS", "ask": "rcon", "send": "tps",
                    "pattern": "TPS from last 1m, 5m, 15m: (?:\\u00a7.)?\\\\*?([0-9.]+)"},
            "world": {"type": "hohenheim:text", "label": "World size", "ask": "rcon", "send": "worldsize",
                      "pattern": "world is ([0-9.]+ [KMG]B)"},
            "stuck": {"type": "hohenheim:text", "label": "Stuck", "ask": "rcon", "send": "stuck",
                      "pattern": "(a+)+$"},
            "deep": {"type": "hohenheim:text", "label": "Deep", "ask": "rcon", "send": "deep",
                     "pattern": "(.|-)*never"},
            "banned": {"type": "hohenheim:players", "label": "Banned", "ask": "rcon", "send": "banlist players",
                       "pattern": "([A-Za-z0-9_]{1,16}) was banned by", "each": true}
          },
          "cards": [{"widget": "hohenheim:game_facts", "title": "World", "facts": ["tps", "world", "stuck"]}],
          "lists": {"banned": {"label": "Banned", "fact": "banned"}}
        }
        """;

    /** A package asking the server's own web interface. */
    private static final String WEB_PACKAGE = """
        {
          "v": 1,
          "name": "Web server",
          "headline": "players",
          "asks": {
            "api": {"protocol": "hohenheim:http_json", "port": "api", "path": "/v1/status", "token": "API_TOKEN"}
          },
          "facts": {
            "players": {"type": "hohenheim:count", "label": "players online", "ask": "api",
                        "read": "players.online", "maximum": "players.max"},
            "tps": {"type": "hohenheim:text", "label": "TPS", "ask": "api", "read": "tps"}
          }
        }
        """;

    /** A package listing the whitelist beside TPS and the world's size, as the Minecraft starters ask it. */
    private static final String WHITELIST_PACKAGE = """
        {
          "v": 1,
          "name": "Whitelist server",
          "asks": {
            "rcon": {"protocol": "hohenheim:rcon", "port": "rcon", "password": "RCON_PASSWORD"}
          },
          "facts": {
            "tps": {"type": "hohenheim:text", "label": "TPS", "ask": "rcon", "send": "tps",
                    "pattern": "TPS from last 1m, 5m, 15m: (?:\\u00a7.)?\\\\*?([0-9.]+)"},
            "world": {"type": "hohenheim:text", "label": "World size", "ask": "rcon", "send": "worldsize",
                      "pattern": "world is ([0-9.]+ [KMG]B)"},
            "whitelist": {"type": "hohenheim:players", "label": "Whitelist", "ask": "rcon", "send": "whitelist list",
                          "pattern": "whitelisted player\\\\(s\\\\): ?(.*)$"}
          }
        }
        """;

    @Test
    void eachWayOfAskingReadsItsAnswerWithinItsBounds() throws Exception {
        try (FakeMinecraftServer server = FakeMinecraftServer.start(0, 20).withRcon("rcon-asks-secret-77")) {
            // 1. RCON lines answer TPS and the world's size by their declared patterns, colour code and all; an empty
            //    ban list is an answer that holds nobody.
            server.answer("tps", "§6TPS from last 1m, 5m, 15m: §a19.9, §a20.0, §a20.0");
            server.answer("worldsize", "The world is 38.2 GB on disk");
            server.answer("stuck", "a".repeat(40) + "!");
            server.answer("deep", "b".repeat(20_000));
            server.answer("banlist players", "There are no bans");
            InstanceFigures.Target target = new InstanceFigures.Target(1, GamePackages.parse(RCON_PACKAGE),
                Map.of("rcon", server.rconPort()), PublishedPortProbe.local(), InstanceStatus.RUNNING,
                Map.of("RCON_PASSWORD", Secret.of("rcon-asks-secret-77")));
            long before = Now.millis();
            InstanceFigures.Figure first = InstanceFigures.read(target, null);
            assertThat(first.state()).as("step 1: the server answered").isEqualTo(LiveFigureState.ANSWERING);
            assertThat(first.facts()).as("step 1: TPS and the world's size read by their patterns")
                .containsEntry("tps", "19.9").containsEntry("world", "38.2 GB")
                .containsEntry("banned", List.of());
            assertThat(server.commands()).as("step 1: THE ASSERTION, on one connection, a line at a time, as a "
                    + "vanilla server takes them").containsExactly("tps", "worldsize", "stuck", "deep",
                    "banlist players");

            // 2. A pattern that would backtrack for ages, or recurse once per character of a long answer, reads as no
            //    value within its bound; the others still read.
            assertThat(first.facts()).as("step 2: the runaway patterns hold no value").doesNotContainKeys("stuck",
                "deep");
            assertThat(Now.millis() - before).as("step 2: and the round ended within its bound")
                .isLessThan(Duration.ofSeconds(5).toMillis());

            // 3. Asked again within its every: nothing is sent, the empty ban list and the unread fact included.
            InstanceFigures.Figure second = InstanceFigures.read(target, first);
            assertThat(server.signIns()).as("step 3: no second exchange").isEqualTo(1);
            assertThat(second.facts()).as("step 3: what the first round told is held")
                .containsEntry("banned", List.of()).containsEntry("tps", "19.9");
            assertThat(second.told()).as("step 3: the unread fact was told too").contains("stuck", "banned");

            // 4. A target never prints the secret it carries.
            assertThat(target.toString()).as("step 4: the password is not in a target's text")
                .doesNotContain("rcon-asks-secret-77");

            // 4b. A host's shell relays the same connection turn by turn: the server answers it as it did the socket.
            InstanceFigures.Figure relayed = InstanceFigures.read(new InstanceFigures.Target(5,
                GamePackages.parse(RCON_PACKAGE), Map.of("rcon", server.rconPort()),
                PublishedPortProbe.over(HostShell.local()), InstanceStatus.RUNNING,
                Map.of("RCON_PASSWORD", Secret.of("rcon-asks-secret-77"))), null);
            assertThat(relayed.facts()).as("step 4b: TPS and the world's size through the shell")
                .containsEntry("tps", "19.9").containsEntry("world", "38.2 GB");
            assertThat(server.signIns()).as("step 4b: its own sign-in").isEqualTo(2);

            // 7. A whitelist of 990 names spans several 4,096-byte packets, as Minecraft sends it: read whole, as many
            //    names as a list holds. A line the server leaves unanswered tells nothing of its own fact and hides
            //    none of the others, and the read says why each untold fact is untold.
            StringBuilder names = new StringBuilder("There are 990 whitelisted player(s): ");
            for (int index = 0; index < 990; index++) {
                names.append(index == 0 ? "" : ", ").append("member_").append(index);
            }
            server.answer("whitelist list", names.toString());
            server.silent("worldsize");
            InstanceFigures.Target listed = new InstanceFigures.Target(3, GamePackages.parse(WHITELIST_PACKAGE),
                Map.of("rcon", server.rconPort()), PublishedPortProbe.local(), InstanceStatus.RUNNING,
                Map.of("RCON_PASSWORD", Secret.of("rcon-asks-secret-77")));
            InstanceFigures.Figure whole = InstanceFigures.read(listed, null);
            assertThat(whole.state()).as("step 7: the server answers").isEqualTo(LiveFigureState.ANSWERING);
            assertThat(List.<Object>copyOf((List<?>) whole.facts().get("whitelist")))
                .as("step 7: read from every packet, up to the most a list holds")
                .hasSize(GameFactTypes.MAX_PLAYERS).contains("member_0", "member_499");
            assertThat(whole.cut()).as("step 7: THE ASSERTION, and how many there were, so a read says it was cut")
                .containsEntry("whitelist", 990);
            assertThat(whole.facts()).as("step 7: the other facts still answer").containsEntry("tps", "19.9");
            assertThat(whole.untold().get("world")).as("step 7: the unanswered line is said, not hidden")
                .extracting(InstanceFigures.Untold::why).isEqualTo(InstanceFigures.Why.LINE_UNANSWERED);
            assertThat(whole.told()).as("step 7: and is not told").doesNotContain("world");

            // 8. An ask whose port the app does not publish on a host port is never asked, and says so.
            InstanceFigures.Figure unpublished = InstanceFigures.read(new InstanceFigures.Target(4,
                GamePackages.parse(WHITELIST_PACKAGE), Map.of(), PublishedPortProbe.local(), InstanceStatus.RUNNING,
                Map.of("RCON_PASSWORD", Secret.of("rcon-asks-secret-77"))), null);
            assertThat(unpublished.state()).as("step 8: silent").isEqualTo(LiveFigureState.SILENT);
            InstanceFigures.Untold why = unpublished.untold().get("tps");
            assertThat(List.of(String.valueOf(why.why()), String.valueOf(why.port()), String.valueOf(why.hostPort()),
                String.valueOf(why.line()))).as("step 8: because rcon has no host port")
                .containsExactly("PORT_UNPUBLISHED", "rcon", "null", "tps");
        }

        // 5. The web interface answers JSON on its port, asked with the token its variable holds: through the
        //    controller's socket and through a host's shell alike.
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer web = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        web.createContext("/v1/status", exchange -> {
            asked.add(exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"players\": {\"online\": 7, \"max\": 40}, \"tps\": \"19.8\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        web.start();
        try {
            for (PublishedPortProbe lane : List.of(PublishedPortProbe.local(),
                    PublishedPortProbe.over(HostShell.local()))) {
                InstanceFigures.Target api = new InstanceFigures.Target(2, GamePackages.parse(WEB_PACKAGE),
                    Map.of("api", web.getAddress().getPort()), lane, InstanceStatus.RUNNING,
                    Map.of("API_TOKEN", Secret.of("api-token-5521")));
                InstanceFigures.Figure figure = InstanceFigures.read(api, null);
                String on = lane.getClass().getSimpleName();
                assertThat(List.of(figure.online(), figure.capacity())).as("step 5: its count on " + on)
                    .containsExactly(7, 40);
                assertThat(figure.facts()).as("step 5: and its TPS on " + on).containsEntry("tps", "19.8");
                assertThat(asked.getLast()).as("step 5: asked on its path with its token on " + on)
                    .isEqualTo("/v1/status Bearer api-token-5521");
            }
        } finally {
            web.stop(0);
        }

        // 6. A path that is no path on the server's own port, or a literal token, is refused when saved.
        assertThat(catchThrowable(() -> GamePackages.parse(WEB_PACKAGE.replace("/v1/status", "http://elsewhere/"))))
            .as("step 6: a URL for a path is refused").isInstanceOf(Violations.class);
        assertThat(catchThrowable(() -> GamePackages.parse(WEB_PACKAGE.replace("/v1/status", "/v1/%zz"))))
            .as("step 6: a path with a broken escape is refused").isInstanceOf(Violations.class);
        assertThat(catchThrowable(() -> GamePackages.parse(WEB_PACKAGE.replace("API_TOKEN", "s3cret-literal"))))
            .as("step 6: a literal token is refused").isInstanceOf(Violations.class);
    }
}
