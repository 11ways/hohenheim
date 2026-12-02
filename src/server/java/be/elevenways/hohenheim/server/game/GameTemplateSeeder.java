package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.ports.PortPurpose;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.variable.BooleanVariableType;
import be.elevenways.hohenheim.server.instance.variable.IntegerVariableType;
import be.elevenways.hohenheim.server.instance.variable.SecretVariableType;
import be.elevenways.hohenheim.server.instance.variable.SelectVariableType;
import be.elevenways.hohenheim.server.instance.variable.StringVariableType;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Starter game templates: a Minecraft server players reach directly, and a Velocity proxy with a Paper backend, the
 * pair the game-domains mapping fronts. Ledgered {@code once} starter content -- operator edits and deletions stick
 * -- and all land UNAPPROVED: only an explicit operator act makes a template tenant-selectable.
 *
 * AIDEV-NOTE: the Velocity template ships its velocity.toml as a template file (its starting document, then the
 * operator's, GameDomains writing only its servers and forced hosts) and the forwarding.secret file riding the
 * auto-generated FORWARDING_SECRET variable; its package names the file and the key naming the secret
 * ({@link #VELOCITY_PACKAGE}'s {@code proxy}). The backend's package names the variable a backend takes the secret in
 * for each server type (Paper's VELOCITY_FORWARDING_SECRET, which its paper-global.yml file reads; Fabric's
 * FABRIC_PROXY_SECRET, which the FabricProxy-Lite mod reads), generate off: the mapping materializer fills it from the
 * proxy's file, a random mint would break the pair. A change to
 * a seeded starter is a new once-key that upgrades installed rows still carrying what was seeded
 * ({@link #upgradeStarters}), never an edit of a ledgered block alone, which would reach fresh installs only.
 */
public final class GameTemplateSeeder implements Seeder {

    private static final String KIND_DOCKER = "hohenheim:docker_container";

    /** The Minecraft image's environment the starters ask as questions (itzg/minecraft-server's own names). */
    private static final String KEY_VERSION = "VERSION";
    private static final String KEY_TYPE = "TYPE";
    private static final String KEY_MEMORY = "MEMORY";
    private static final String KEY_EULA = "EULA";
    private static final String KEY_ONLINE_MODE = "ONLINE_MODE";
    private static final String KEY_CUSTOM_SERVER = "CUSTOM_SERVER";
    private static final String KEY_SERVER_PORT = "SERVER_PORT";

    /** The server type that runs what is already in its files, whose version is its own. */
    private static final String TYPE_CUSTOM = "CUSTOM";

    /** The port a Minecraft server listens on unless its server.properties says otherwise. */
    private static final int MINECRAFT_PORT = 25565;

    /** The Velocity template's own secret variable, which its forwarding.secret file renders. */
    private static final String KEY_FORWARDING_SECRET = "FORWARDING_SECRET";

    /** The backend's variable Paper takes the proxy's secret in, rendered into its paper-global.yml. */
    private static final String KEY_BACKEND_SECRET = "VELOCITY_FORWARDING_SECRET";

    /** The starters' one volume: the server's data, mounted where the images keep it. */
    private static final String DATA_VOLUME = "data";

    private static final String DATA_PATH = "/data";

    /** The Velocity starter's config file, in its data volume. */
    private static final String VELOCITY_CONFIG_PATH = "/data/velocity.toml";

    /** The standalone server's name, shown as the chooser's "Minecraft server" family. */
    public static final String MINECRAFT_SERVER = StarterTemplate.MINECRAFT_SERVER.familyName();

    /** The behind-the-proxy backend's name: a family of its own, never the standalone server's. */
    public static final String MINECRAFT_BACKEND = StarterTemplate.MINECRAFT_BACKEND.familyName()
        + " (behind Velocity)";

    public static final String VELOCITY_PROXY = StarterTemplate.VELOCITY_PROXY.familyName();

    /** The port Velocity listens on inside its container, published as its game port. */
    private static final int VELOCITY_PORT = 25577;

    /** The settings key the retired status probe was stored under; read only to recognise unedited starters. */
    private static final String STATUS_PROBE_SETTING = "status_probe";

    /** The Minecraft image's RCON password and port (itzg/minecraft-server enables RCON on it by default). */
    private static final String KEY_RCON_PASSWORD = "RCON_PASSWORD";
    private static final int RCON_PORT = 25575;

    /** The variable an imported server's own RCON port is asked in; itzg's image reads it as its rcon.port. */
    private static final String KEY_RCON_PORT = "RCON_PORT";

    /** The backend's RCON port as {@link #declareProxyAndBackend} published it, on a fixed port inside: frozen. */
    private static final String RCON_PORT_FIXED = PublishedPort.LOOPBACK + "::" + RCON_PORT + "/" + PublishedPort.TCP;

    /**
     * The standalone Minecraft server's game package: who is online and their names, its version and MOTD, the
     * Players tab's lists (who is online with who of them is an operator, who is banned, the whitelist with its switch)
     * with what each row and list may send, and how its world is held still for a snapshot (saving paused, every chunk
     * flushed, saving resumed). Who is an operator and whether the whitelist is on are read from the server's own files
     * (ops.json, server.properties): no command of the game tells them. How long each player is online is not declared:
     * the server tells no join times, so no such column is drawn.
     */
    public static final String MINECRAFT_PACKAGE = """
        {
          "v": 1,
          "name": "Minecraft: Java Edition",
          "headline": "players",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "game"},
            "rcon": {"protocol": "hohenheim:rcon", "port": "rcon", "password": "RCON_PASSWORD"},
            "files": {"protocol": "hohenheim:file", "volume": "data"}
          },
          "facts": {
            "players": {"type": "hohenheim:count", "label": "players online", "ask": "ping",
                        "read": "players.online", "maximum": "players.max"},
            "player_names": {"type": "hohenheim:players", "label": "Players", "ask": "rcon", "send": "list",
                             "pattern": "online: ?(.*)$"},
            "banned": {"type": "hohenheim:players", "label": "Banned", "ask": "rcon", "send": "banlist players",
                       "pattern": "([A-Za-z0-9_.]{1,64}) was banned by", "each": true},
            "whitelisted": {"type": "hohenheim:players", "label": "Whitelist", "ask": "rcon", "send": "whitelist list",
                            "pattern": "whitelisted players?(?:\\\\(s\\\\))?: ?(.*)$"},
            "operators": {"type": "hohenheim:operators", "label": "Operators", "ask": "files", "send": "ops.json",
                          "pattern": "\\"name\\"\\\\s*:\\\\s*\\"([A-Za-z0-9_.]{1,64})\\"", "each": true},
            "whitelisting": {"type": "hohenheim:switch", "label": "Only players on this list may join",
                             "ask": "files", "send": "server.properties",
                             "pattern": "(?m)^white-list=(true|false)\\\\s*$"},
            "version": {"type": "hohenheim:text", "label": "Version", "ask": "ping", "read": "version.name"},
            "motd": {"type": "hohenheim:text", "label": "MOTD", "ask": "ping", "read": "description"}
          },
          "actions": {
            "kick": {"label": "Kick", "send": "kick {player}", "inputs": {"player": {"label": "Player"}}},
            "op": {"label": "Make operator", "send": "op {player}", "inputs": {"player": {"label": "Player"}}},
            "ban": {"label": "Ban", "send": "ban {player}", "inputs": {"player": {"label": "Player"}},
                    "confirm": true},
            "pardon": {"label": "Lift a ban", "send": "pardon {player}", "inputs": {"player": {"label": "Player"}}},
            "whitelist_add": {"label": "Add", "send": "whitelist add {player}",
                              "inputs": {"player": {"label": "Player name"}}},
            "whitelist_remove": {"label": "Take off the whitelist", "send": "whitelist remove {player}",
                                 "inputs": {"player": {"label": "Player"}}},
            "whitelist_on": {"label": "Turn the whitelist on", "send": "whitelist on"},
            "whitelist_off": {"label": "Turn the whitelist off", "send": "whitelist off"}
          },
          "cards": [
            {"widget": "hohenheim:game_players", "title": "Players", "facts": ["player_names", "players"],
             "actions": ["kick", "op", "ban"]},
            {"widget": "hohenheim:game_facts", "title": "World", "facts": ["version", "motd"]}
          ],
          "lists": {
            "online": {"label": "Online", "fact": "player_names", "actions": ["kick", "op", "ban"],
                       "columns": ["operators"]},
            "banned": {"label": "Banned", "fact": "banned", "actions": ["pardon"]},
            "whitelist": {"label": "Whitelist", "fact": "whitelisted", "actions": ["whitelist_remove"],
                          "add": "whitelist_add", "side": true,
                          "switch": {"fact": "whitelisting", "on": "whitelist_on", "off": "whitelist_off"}}
          },
          "snapshot": {"before": ["save-off", "save-all flush"], "wait": "Saved the game", "within": 120,
                       "after": ["save-on"]}
        }
        """;

    /**
     * The package {@link #declareSnapshotPauses} seeded, before its Players tab said who is an operator and whether
     * the whitelist is on: frozen, so the step that adds those ({@link #declarePlayerFacts}) recognises a starter
     * still carrying it.
     */
    static final String MINECRAFT_PACKAGE_SNAPSHOT = withMember(GameTemplateSeeder.MINECRAFT_PACKAGE_LISTS, """
        "snapshot": {"before": ["save-off", "save-all flush"], "wait": "Saved the game", "within": 120,
                       "after": ["save-on"]}""");

    /**
     * The package {@link #declarePlayerLists} seeded, before it said how its world is held still for a snapshot:
     * frozen, so the step that adds that ({@link #declareSnapshotPauses}) recognises a starter still carrying it.
     */
    private static final String MINECRAFT_PACKAGE_LISTS = """
        {
          "v": 1,
          "name": "Minecraft: Java Edition",
          "headline": "players",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "game"},
            "rcon": {"protocol": "hohenheim:rcon", "port": "rcon", "password": "RCON_PASSWORD"}
          },
          "facts": {
            "players": {"type": "hohenheim:count", "label": "players online", "ask": "ping",
                        "read": "players.online", "maximum": "players.max"},
            "player_names": {"type": "hohenheim:players", "label": "Players", "ask": "rcon", "send": "list",
                             "pattern": "online: ?(.*)$"},
            "banned": {"type": "hohenheim:players", "label": "Banned", "ask": "rcon", "send": "banlist players",
                       "pattern": "([A-Za-z0-9_.]{1,64}) was banned by", "each": true},
            "whitelisted": {"type": "hohenheim:players", "label": "Whitelist", "ask": "rcon", "send": "whitelist list",
                            "pattern": "whitelisted players?(?:\\\\(s\\\\))?: ?(.*)$"},
            "version": {"type": "hohenheim:text", "label": "Version", "ask": "ping", "read": "version.name"},
            "motd": {"type": "hohenheim:text", "label": "MOTD", "ask": "ping", "read": "description"}
          },
          "actions": {
            "kick": {"label": "Kick", "send": "kick {player}", "inputs": {"player": {"label": "Player"}}},
            "op": {"label": "Make operator", "send": "op {player}", "inputs": {"player": {"label": "Player"}}},
            "ban": {"label": "Ban", "send": "ban {player}", "inputs": {"player": {"label": "Player"}},
                    "confirm": true},
            "pardon": {"label": "Unban", "send": "pardon {player}", "inputs": {"player": {"label": "Player"}}},
            "whitelist_add": {"label": "Add", "send": "whitelist add {player}",
                              "inputs": {"player": {"label": "Player name"}}},
            "whitelist_remove": {"label": "Remove from whitelist", "send": "whitelist remove {player}",
                                 "inputs": {"player": {"label": "Player"}}}
          },
          "cards": [
            {"widget": "hohenheim:game_players", "title": "Players", "facts": ["player_names", "players"],
             "actions": ["kick", "op", "ban"]},
            {"widget": "hohenheim:game_facts", "title": "World", "facts": ["version", "motd"]}
          ],
          "lists": {
            "online": {"label": "Online", "fact": "player_names", "actions": ["kick", "op", "ban"]},
            "banned": {"label": "Banned", "fact": "banned", "actions": ["pardon"]},
            "whitelist": {"label": "Whitelist", "fact": "whitelisted", "actions": ["whitelist_remove"],
                          "add": "whitelist_add", "side": true}
          }
        }
        """;

    /**
     * The package {@link #declareGamePackages} first seeded, before the Players tab's lists: frozen, so the step that
     * adds them ({@link #declarePlayerLists}) recognises a starter still carrying it.
     */
    private static final String MINECRAFT_PACKAGE_FIRST = """
        {
          "v": 1,
          "name": "Minecraft: Java Edition",
          "headline": "players",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "game"},
            "rcon": {"protocol": "hohenheim:rcon", "port": "rcon", "password": "RCON_PASSWORD"}
          },
          "facts": {
            "players": {"type": "hohenheim:count", "label": "players online", "ask": "ping",
                        "read": "players.online", "maximum": "players.max"},
            "player_names": {"type": "hohenheim:players", "label": "Players", "ask": "rcon", "send": "list",
                             "pattern": "online: ?(.*)$"},
            "version": {"type": "hohenheim:text", "label": "Version", "ask": "ping", "read": "version.name"},
            "motd": {"type": "hohenheim:text", "label": "MOTD", "ask": "ping", "read": "description"}
          },
          "actions": {
            "kick": {"label": "Kick", "send": "kick {player}", "inputs": {"player": {"label": "Player"}}},
            "op": {"label": "Make operator", "send": "op {player}", "inputs": {"player": {"label": "Player"}}},
            "ban": {"label": "Ban", "send": "ban {player}", "inputs": {"player": {"label": "Player"}},
                    "confirm": true}
          },
          "cards": [
            {"widget": "hohenheim:game_players", "title": "Players", "facts": ["player_names", "players"],
             "actions": ["kick", "op", "ban"]},
            {"widget": "hohenheim:game_facts", "title": "World", "facts": ["version", "motd"]}
          ]
        }
        """;

    /**
     * The Velocity proxy's game package: the players of its whole network, its version and MOTD, the file it takes
     * its backends in (velocity.toml in its data volume, the key naming its forwarding secret's file, its reload), and
     * that a snapshot needs no pause: the proxy writes nothing a snapshot could tear, so it is never stopped for one.
     */
    public static final String VELOCITY_PACKAGE = withMember(GameTemplateSeeder.VELOCITY_PACKAGE_FILE, """
        "snapshot": {}""");

    /** The package {@link #declareProxyAndBackend} seeded on the Velocity starter, before its snapshot: frozen. */
    private static final String VELOCITY_PACKAGE_FILE = """
        {
          "v": 1,
          "name": "Velocity",
          "headline": "players",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "game"}
          },
          "facts": {
            "players": {"type": "hohenheim:count", "label": "players online", "ask": "ping",
                        "read": "players.online", "maximum": "players.max"},
            "version": {"type": "hohenheim:text", "label": "Version", "ask": "ping", "read": "version.name"},
            "motd": {"type": "hohenheim:text", "label": "MOTD", "ask": "ping", "read": "description"}
          },
          "cards": [
            {"widget": "hohenheim:game_facts", "title": "Network", "facts": ["players", "version", "motd"]}
          ],
          "proxy": {"volume": "data", "file": "velocity.toml", "servers": "servers", "try": "try",
                    "forced_hosts": "forced-hosts", "names": "[A-Za-z0-9][A-Za-z0-9_-]{0,63}",
                    "secret": "forwarding-secret-file", "reload": "velocity reload"}
        }
        """;

    /** The package {@link #declareGamePackages} seeded on the Velocity starter, before it named its file: frozen. */
    private static final String VELOCITY_PACKAGE_FIRST = """
        {
          "v": 1,
          "name": "Velocity",
          "headline": "players",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "game"}
          },
          "facts": {
            "players": {"type": "hohenheim:count", "label": "players online", "ask": "ping",
                        "read": "players.online", "maximum": "players.max"},
            "version": {"type": "hohenheim:text", "label": "Version", "ask": "ping", "read": "version.name"},
            "motd": {"type": "hohenheim:text", "label": "MOTD", "ask": "ping", "read": "description"}
          },
          "cards": [
            {"widget": "hohenheim:game_facts", "title": "Network", "facts": ["players", "version", "motd"]}
          ]
        }
        """;

    /**
     * The backend's game package: the Minecraft server's own, asked on loopback ports that are no way in for players
     * (players come through the proxy), how it takes the proxy's forwarding secret per server type, and the keys of
     * Paper's own config/paper-global.yml that are Hohenheim's (the rest is Paper's and its owner's), a file only the
     * server types that read it get.
     */
    public static final String BACKEND_PACKAGE = """
        {
          "v": 1,
          "extends": "Minecraft: Java Edition",
          "name": "Minecraft: Java Edition behind a proxy",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "status"}
          },
          "proxy_secret": [
            {"when": {"TYPE": ["PAPER", "PURPUR"]}, "variable": "VELOCITY_FORWARDING_SECRET",
             "label": "Paper reads it from config/paper-global.yml (proxies.velocity), which this template writes."},
            {"when": {"TYPE": ["FABRIC"]}, "variable": "FABRIC_PROXY_SECRET",
             "label": "The FabricProxy-Lite mod reads it from FABRIC_PROXY_SECRET. Hohenheim installs no mod: without FabricProxy-Lite in mods/ players arrive unforwarded."}
          ],
          "files": [
            {"volume": "data", "file": "config/paper-global.yml", "format": "hohenheim:yaml",
             "owns": ["proxies.velocity.enabled", "proxies.velocity.online-mode", "proxies.velocity.secret"],
             "when": {"TYPE": ["PAPER", "PURPUR"]}}
          ]
        }
        """;

    /** The package {@link #declareProxyAndBackend} seeded on the backend, before it named its own file's part: frozen. */
    private static final String BACKEND_PACKAGE_SECRET_WAYS = """
        {
          "v": 1,
          "extends": "Minecraft: Java Edition",
          "name": "Minecraft: Java Edition behind a proxy",
          "asks": {
            "ping": {"protocol": "hohenheim:server_list_ping", "port": "status"}
          },
          "proxy_secret": [
            {"when": {"TYPE": ["PAPER", "PURPUR"]}, "variable": "VELOCITY_FORWARDING_SECRET",
             "label": "Paper reads it from config/paper-global.yml (proxies.velocity), which this template writes."},
            {"when": {"TYPE": ["FABRIC"]}, "variable": "FABRIC_PROXY_SECRET",
             "label": "The FabricProxy-Lite mod reads it from FABRIC_PROXY_SECRET. Hohenheim installs no mod: without FabricProxy-Lite in mods/ players arrive unforwarded."}
          ]
        }
        """;

    /** The Velocity starter's velocity.toml as it ships: then the operator's, Hohenheim writing two tables of it. */
    public static final String VELOCITY_CONFIG = """
        # Velocity proxy configuration. Hohenheim writes [servers] (with try) and [forced-hosts] from the
        # game addresses; every other setting here is yours and is kept as written.
        config-version = "2.6"
        bind = "0.0.0.0:25577"
        motd = "A hohenheim-managed Velocity proxy"
        online-mode = true
        player-info-forwarding-mode = "modern"
        forwarding-secret-file = "forwarding.secret"

        [servers]

        [forced-hosts]

        [advanced]
        """;

    public GameTemplateSeeder() {
    }

    /**
     * @return the text of the starter package named {@code name} (its {@code "name"} member), for a package that
     *         builds on it; null for no starter of that name
     */
    public static @Nullable String starterPackage(@NonNull String name) {
        for (String starter : List.of(MINECRAFT_PACKAGE, VELOCITY_PACKAGE)) {
            if (GamePackages.parse(starter).name().equals(name)) {
                return starter;
            }
        }
        return null;
    }

    /** @return a package text with one more member after its last, the member written as it stands in the text */
    private static @NonNull String withMember(@NonNull String text, @NonNull String member) {
        int end = text.lastIndexOf("\n}");
        return text.substring(0, end) + ",\n  " + member + text.substring(end);
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {
        ctx.once("hohenheim.game-templates", () -> {
            seedVelocity();
            seedMinecraft();
        });
        ctx.once("hohenheim.game-templates.standalone", GameTemplateSeeder::seedMinecraftStandalone);
        ctx.once("hohenheim.game-templates.names-and-ports", GameTemplateSeeder::upgradeStarters);
        ctx.once("hohenheim.game-templates.status-probe", GameTemplateSeeder::declareStatusProbes);
        ctx.once("hohenheim.game-templates.startup-questions", GameTemplateSeeder::declareStartupQuestions);
        ctx.once("hohenheim.game-templates.game-package", GameTemplateSeeder::declareGamePackages);
        ctx.once("hohenheim.game-templates.question-order", GameTemplateSeeder::orderStartupQuestions);
        ctx.once("hohenheim.game-templates.player-lists", GameTemplateSeeder::declarePlayerLists);
        ctx.once("hohenheim.game-templates.proxy-and-backend", GameTemplateSeeder::declareProxyAndBackend);
        ctx.once("hohenheim.game-templates.owned-file-parts", GameTemplateSeeder::declareOwnedFileParts);
        ctx.once("hohenheim.game-templates.own-version-and-port", GameTemplateSeeder::declareOwnVersionAndPort);
        ctx.once("hohenheim.game-templates.own-rcon-port", GameTemplateSeeder::declareOwnRconPort);
        ctx.once("hohenheim.game-templates.apps-follow-own-ports", GameTemplateSeeder::appsFollowOwnPorts);
        ctx.once("hohenheim.game-templates.snapshot-pause", GameTemplateSeeder::declareSnapshotPauses);
        ctx.once("hohenheim.game-templates.current-velocity", GameTemplateSeeder::declareCurrentVelocity);
        ctx.once("hohenheim.game-templates.player-facts", GameTemplateSeeder::declarePlayerFacts);
    }

    /** The server type the Minecraft starters offered before they could run what is already in the files: frozen. */
    private static final Map<String, Object> TYPE_FIRST = Map.of(
        "options", List.of("PAPER", "PURPUR", "FABRIC", "FORGE", "VANILLA"),
        "labels", Map.of("PAPER", "Paper", "PURPUR", "Purpur", "FABRIC", "Fabric", "FORGE", "Forge",
            "VANILLA", "Vanilla"));

    /** The server types the Minecraft starters offer, the jar already in the files among them. */
    private static final Map<String, Object> TYPE_NOW = Map.of(
        "options", List.of("PAPER", "PURPUR", "FABRIC", "FORGE", "VANILLA", "CUSTOM"),
        "labels", Map.of("PAPER", "Paper", "PURPUR", "Purpur", "FABRIC", "Fabric", "FORGE", "Forge",
            "VANILLA", "Vanilla", "CUSTOM", "Run what is already in its files"));

    /** The game versions the Minecraft starters offered, closed whatever the server type: frozen. */
    private static final Map<String, Object> VERSION_FIRST = Map.of(
        "options", List.of("LATEST", "1.21.10", "1.21.8", "1.21.4", "1.21.1", "1.20.6", "1.20.4", "1.20.1", "1.19.4"),
        "labels", Map.of("LATEST", "The newest release"));

    /** The same versions, open to the server's own version while it runs what is already in its files. */
    private static final Map<String, Object> VERSION_OPEN = versionOpen();

    private static @NonNull Map<String, Object> versionOpen() {
        Map<String, Object> open = new LinkedHashMap<>(VERSION_FIRST);
        open.put(SelectVariableType.OPEN_WHEN.getName(), KEY_TYPE);
        open.put(SelectVariableType.OPEN_WHEN_VALUES.getName(), List.of(TYPE_CUSTOM));
        return open;
    }

    /** The backend's status port as {@link #declareProxyAndBackend} published it, on a fixed port inside: frozen. */
    private static final String STATUS_PORT_FIXED = PublishedPort.LOOPBACK + "::" + MINECRAFT_PORT + "/"
        + PublishedPort.TCP;

    /**
     * A server that runs what is already in its files says its own version: both Minecraft starters' version question
     * is open while the server type is {@value #TYPE_CUSTOM}. The backend is asked on the port its server listens on,
     * a question its owner answers (an imported server keeps its own server-port), which itzg's image reads as
     * SERVER_PORT for its server.properties and its health check alike. Each part only where a starter still holds
     * what was seeded; an operator's edit sticks.
     */
    public static void declareOwnVersionAndPort() {
        var questions = Models.get(InstanceTemplateVariableModel.class);
        for (String name : List.of(MINECRAFT_SERVER, MINECRAFT_BACKEND)) {
            for (Row starter : starters(name)) {
                int templateId = starter.get(InstanceTemplateModel.ID);
                List<Row> asked = questions.findByTemplateId(templateId);
                boolean runsItsOwn = asked.stream().anyMatch(question -> KEY_TYPE.equals(
                    question.get(InstanceTemplateVariableModel.KEY))
                    && sameValue(question.get(InstanceTemplateVariableModel.SETTINGS), TYPE_NOW));
                for (Row question : asked) {
                    if (runsItsOwn && KEY_VERSION.equals(question.get(InstanceTemplateVariableModel.KEY))
                            && sameValue(question.get(InstanceTemplateVariableModel.SETTINGS), VERSION_FIRST)) {
                        question.set(InstanceTemplateVariableModel.SETTINGS, VERSION_OPEN);
                        questions.save(question);
                    }
                }
            }
        }
        ownPort("status", STATUS_PORT_FIXED, KEY_SERVER_PORT, "Server port",
            "The port the server listens on inside its container, its server.properties server-port. A server"
                + " brought in from elsewhere keeps its own: give the port its server.properties names.",
            MINECRAFT_PORT);
    }

    /**
     * The backend's RCON is asked on the port its server's RCON listens on, a question its owner answers (an imported
     * server keeps its own rcon.port), which itzg's image reads as RCON_PORT, published on the host's loopback from
     * that variable, which the package's RCON ask reads. Only where the starter still holds what was seeded; an
     * operator's edit sticks.
     *
     * AIDEV-NOTE: coordinator's ruling 2026-11-30: no other way reaches an unpublished container port; the template
     * says it, exactly as the status port ({@link #declareOwnVersionAndPort}).
     */
    public static void declareOwnRconPort() {
        ownPort(PortPurpose.RCON.token(), RCON_PORT_FIXED, KEY_RCON_PORT, "RCON port",
            "The port the server's RCON listens on inside its container, its server.properties rcon.port. A server"
                + " brought in from elsewhere keeps its own: give the port its server.properties names.",
            RCON_PORT);
    }

    /**
     * Publishes one of the backend starter's ports from a question its owner answers, where the starter still
     * publishes it as seeded, on a fixed port inside: on the host's loopback, from {@code {{key}}}.
     *
     * @param seeded the published port as seeded, frozen
     */
    private static void ownPort(@NonNull String port, @NonNull String seeded, @NonNull String key,
                                @NonNull String label, @NonNull String help, int defaultPort) {
        var templates = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(MINECRAFT_BACKEND)) {
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(InstanceTemplateModel.SETTINGS)));
            Map<String, Object> ports = new LinkedHashMap<>(RawValues.map(settings.get(PublishedPort.FIELD)));
            if (!seeded.equals(ports.get(port))) {
                continue;
            }
            int templateId = row.get(InstanceTemplateModel.ID);
            ports.put(port, PublishedPort.LOOPBACK + "::{{" + key + "}}/" + PublishedPort.TCP);
            settings.put(PublishedPort.FIELD, ports);
            row.set(InstanceTemplateModel.SETTINGS, settings);
            templates.save(row);
            if (!asks(templateId, key)) {
                variable(templateId, key, label, help, IntegerVariableType.ID, true, String.valueOf(defaultPort),
                    Map.of("min", 1, "max", 65535));
            }
        }
    }

    /**
     * The apps made from the backend starter before it asked its server's own ports follow it once: a status or RCON
     * port still published on the starter's old fixed port inside becomes {@code {{SERVER_PORT}}} or
     * {@code {{RCON_PORT}}}, the app answering that question with the same old port (where it holds no answer yet),
     * so nothing it runs changes and its owner's later answer moves the published port with the server. A port the
     * owner changed, or a starter the operator edited away from the question, is left as it is.
     *
     * AIDEV-NOTE: found 2026-11-30: an imported server answering SERVER_PORT=8200 kept its status port published on
     * 25565, frozen at its create, and no tool said the two must follow each other.
     */
    public static void appsFollowOwnPorts() {
        var apps = Models.get(InstanceModel.class);
        var questions = Models.get(InstanceTemplateVariableModel.class);
        for (Row starter : starters(MINECRAFT_BACKEND)) {
            int templateId = starter.get(InstanceTemplateModel.ID);
            Map<String, Object> declared = RawValues.map(RawValues.map(starter.get(InstanceTemplateModel.SETTINGS))
                .get(PublishedPort.FIELD));
            List<Row> asked = questions.findByTemplateId(templateId);
            for (Row app : apps.find().where(InstanceModel.TEMPLATE_ID.eq(templateId)).all()) {
                followOwnPort(app, declared, asked, "status", MINECRAFT_PORT, KEY_SERVER_PORT);
                followOwnPort(app, declared, asked, PortPurpose.RCON.token(), RCON_PORT, KEY_RCON_PORT);
            }
        }
    }

    /** One app's port {@code port} on {@code {{key}}}, where it is still published on {@code fixed} inside. */
    private static void followOwnPort(@NonNull Row app, @NonNull Map<String, Object> declared,
                                      @NonNull List<Row> asked, @NonNull String port, int fixed, @NonNull String key) {
        Row question = asked.stream().filter(row -> key.equals(row.get(InstanceTemplateVariableModel.KEY)))
            .findFirst().orElse(null);
        if (question == null || !(PublishedPort.LOOPBACK + "::{{" + key + "}}/" + PublishedPort.TCP)
                .equals(declared.get(port))) {
            return;
        }
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
        Map<String, Object> ports = new LinkedHashMap<>(RawValues.map(settings.get(PublishedPort.FIELD)));
        if (!(ports.get(port) instanceof String spec)) {
            return;
        }
        PublishedPort published;
        try {
            published = PublishedPort.parse(port, spec);
        } catch (Violations unspelled) {
            return;
        }
        if (published.containerVariable() != null || published.containerPort() != fixed || !published.loopback()
                || !PublishedPort.TCP.equals(published.protocol())) {
            return;
        }
        int appId = app.get(InstanceModel.ID);
        if (!new InstanceVariables().ownValuesFor(appId).containsKey(key)) {
            new InstanceVariables().writeForInstance(appId, List.of(question), Map.of(key, fixed));
        }
        ports.put(port, new PublishedPort(port, published.hostPort(), 0, PublishedPort.TCP, true, key).spec());
        settings.put(PublishedPort.FIELD, ports);
        app.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(app);
    }

    /**
     * The Velocity starter names the file it takes backends in and ships it; the backend gets the Minecraft package
     * (asked on loopback ports, with how it takes the proxy's secret per server type), its RCON password and its
     * online mode as a question instead of a withheld environment value; both Minecraft starters offer running the
     * server jar already in the files. Each part only where a starter still holds what was seeded; an operator's edit
     * sticks.
     *
     * AIDEV-NOTE: the backend's online mode has no default: left empty, the server keeps its own server.properties
     * (an imported world's whitelist and player data are keyed by the identities it had), and the question's words
     * state the template's rule behind a proxy. An app made from the backend before keeps its environment row.
     */
    public static void declareProxyAndBackend() {
        var templates = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(VELOCITY_PROXY)) {
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(InstanceTemplateModel.SETTINGS)));
            if (VELOCITY_PACKAGE_FIRST.equals(settings.get(GamePackages.SETTING))) {
                settings.put(GamePackages.SETTING, VELOCITY_PACKAGE);
                row.set(InstanceTemplateModel.SETTINGS, settings);
                templates.save(row);
            }
            int templateId = row.get(InstanceTemplateModel.ID);
            boolean shipped = Models.get(InstanceTemplateFileModel.class).findByTemplateId(templateId).stream()
                .anyMatch(file -> VELOCITY_CONFIG_PATH.equals(file.get(InstanceTemplateFileModel.CONTAINER_PATH)));
            if (!shipped) {
                file(templateId, VELOCITY_CONFIG_PATH, VELOCITY_CONFIG, "0644");
            }
        }
        upgradeUnedited(Map.of(MINECRAFT_BACKEND, startupSettings(MINECRAFT_BACKEND, backendSettings())),
            (name, row, baseline) -> {
                int templateId = row.get(InstanceTemplateModel.ID);
                Map<String, Object> settings = new LinkedHashMap<>(baseline);
                settings.remove(InstanceKindFields.ENVIRONMENT_VARIABLES);
                settings.put(GamePackages.SETTING, BACKEND_PACKAGE_SECRET_WAYS);
                settings.put(PublishedPort.FIELD, Map.of(
                    "status", PublishedPort.LOOPBACK + "::25565/" + PublishedPort.TCP,
                    PortPurpose.RCON.token(), PublishedPort.LOOPBACK + "::" + RCON_PORT + "/" + PublishedPort.TCP));
                if (!asks(templateId, KEY_RCON_PASSWORD)) {
                    variable(templateId, KEY_RCON_PASSWORD, "RCON password",
                        "The password Hohenheim asks the server's RCON with, to list who is online and send actions.",
                        SecretVariableType.ID, false, null, Map.of("generate", true, "generate_bytes", 24));
                }
                if (!asks(templateId, KEY_ONLINE_MODE)) {
                    variable(templateId, KEY_ONLINE_MODE, "Online mode",
                        "Behind a proxy that forwards who joins, this template's rule is off: the proxy checks every"
                            + " player. Left empty, the server keeps its own server.properties, so an imported world"
                            + " keeps the player identities its whitelist is keyed by.",
                        SelectVariableType.ID, false, null,
                        Map.of("options", List.of("FALSE", "TRUE"), "labels", Map.of(
                            "FALSE", "Off: the proxy checks who joins",
                            "TRUE", "On: the server checks who joins itself")));
                }
                return settings;
            });
        var questions = Models.get(InstanceTemplateVariableModel.class);
        for (String name : List.of(MINECRAFT_SERVER, MINECRAFT_BACKEND)) {
            for (Row starter : starters(name)) {
                int templateId = starter.get(InstanceTemplateModel.ID);
                for (Row question : questions.findByTemplateId(templateId)) {
                    if (!KEY_TYPE.equals(question.get(InstanceTemplateVariableModel.KEY))
                            || !sameValue(question.get(InstanceTemplateVariableModel.SETTINGS), TYPE_FIRST)) {
                        continue;
                    }
                    question.set(InstanceTemplateVariableModel.SETTINGS, TYPE_NOW);
                    questions.save(question);
                    // The jar it runs goes with the type that runs it: a starter whose types an operator edited
                    // asks nothing new.
                    if (!asks(templateId, KEY_CUSTOM_SERVER)) {
                        variable(templateId, KEY_CUSTOM_SERVER, "Server jar in its files",
                            "With \"Run what is already in its files\" as the server type: the jar it runs, as its"
                                + " path in the server's files (/data/fabric-server-launch.jar). Left empty for every"
                                + " other type.",
                            StringVariableType.ID, false, null, Map.of());
                    }
                }
            }
        }
    }

    /**
     * The backend names the keys of its paper-global.yml that are Hohenheim's, so each deploy writes only those into
     * the file Paper and its owner keep; only a starter still carrying the package {@link #declareProxyAndBackend}
     * seeded changes, an operator's edit sticks.
     */
    public static void declareOwnedFileParts() {
        var model = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(MINECRAFT_BACKEND)) {
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(InstanceTemplateModel.SETTINGS)));
            if (!BACKEND_PACKAGE_SECRET_WAYS.equals(settings.get(GamePackages.SETTING))) {
                continue;
            }
            settings.put(GamePackages.SETTING, BACKEND_PACKAGE);
            row.set(InstanceTemplateModel.SETTINGS, settings);
            model.save(row);
        }
    }

    /** @return whether the template asks a question under {@code key} */
    private static boolean asks(int templateId, @NonNull String key) {
        return Models.get(InstanceTemplateVariableModel.class).findByTemplateId(templateId).stream()
            .anyMatch(question -> key.equals(question.get(InstanceTemplateVariableModel.KEY)));
    }

    /**
     * Bring installed starter rows to what is seeded today, each only while it still carries what an earlier seed
     * wrote (an operator's rename or edit sticks): the standalone server and the backend get names that cannot be
     * confused, and the Velocity proxy publishes its entry port as a published game port (so it is put online through
     * the Ports step and gets a game address) instead of the routing tier's single public port.
     */
    public static void upgradeStarters() {
        rename("Minecraft (Paper)", MINECRAFT_SERVER);
        rename("Minecraft server (Paper)", MINECRAFT_BACKEND);
        var model = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(VELOCITY_PROXY)) {
            Map<String, Object> settings = new LinkedHashMap<>();
            if (row.get(InstanceTemplateModel.SETTINGS) instanceof Map<?, ?> stored) {
                stored.forEach((key, value) -> settings.put(String.valueOf(key), value));
            }
            if (!(settings.get("container_port") instanceof Number port && port.intValue() == VELOCITY_PORT)
                    || !"public".equals(settings.get("port_exposure")) || PublishedPort.declaredIn(settings)) {
                continue;
            }
            settings.remove("container_port");
            settings.remove("port_exposure");
            settings.putAll(velocityPorts());
            row.set(InstanceTemplateModel.SETTINGS, settings);
            model.save(row);
        }
    }

    /**
     * The starters players connect to directly declare the Minecraft server-list ping as their status probe, so an
     * instance made from one shows its players online: the standalone server and the Velocity proxy (which answers for
     * its whole network). Only a row whose settings still equal what was seeded changes ({@link #standaloneSettings},
     * {@link #velocitySettings}); any operator edit, a deliberately cleared probe among them, sticks.
     */
    public static void declareStatusProbes() {
        upgradeUnedited(Map.of(
            MINECRAFT_SERVER, standaloneSettings(),
            VELOCITY_PROXY, velocitySettings()), (name, row, baseline) -> probed(baseline));
    }

    /**
     * The game starters open on their Play page, and the two Minecraft servers ask what their environment rows held
     * as questions with help (version, server type, memory, the EULA): the rows go from the settings and the questions
     * hold the same values as their defaults, so an app made afterwards asks them in "Put something online" and
     * answers them on its Startup tab. Only a row whose settings still equal what was seeded changes (as for
     * {@link #declareStatusProbes}); an operator's edit sticks, and so does a question an operator already declared.
     *
     * AIDEV-NOTE: an app made from a starter before this step keeps its environment rows: its Startup reads them as the
     * questions' current answers (InstanceStartup), and an answer saved there wins over its row at the next start.
     */
    public static void declareStartupQuestions() {
        upgradeUnedited(Map.of(
            MINECRAFT_SERVER, probed(standaloneSettings()),
            MINECRAFT_BACKEND, backendSettings(),
            VELOCITY_PROXY, probed(velocitySettings())), (name, row, baseline) -> {
                if (!VELOCITY_PROXY.equals(name)) {
                    askMinecraftQuestions(row.get(InstanceTemplateModel.ID));
                }
                return startupSettings(name, baseline);
            });
    }

    /** @return the settings a starter holds once {@link #declareStartupQuestions} upgraded it from {@code baseline} */
    private static @NonNull Map<String, Object> startupSettings(@NonNull String name,
                                                                @NonNull Map<String, Object> baseline) {
        Map<String, Object> settings = new LinkedHashMap<>(baseline);
        settings.put(InstanceKindFields.PLAY_PAGE, true);
        if (!VELOCITY_PROXY.equals(name)) {
            Map<String, Object> environment = new LinkedHashMap<>(
                RawValues.map(baseline.get(InstanceKindFields.ENVIRONMENT_VARIABLES)));
            environment.keySet().removeAll(List.of(KEY_VERSION, KEY_TYPE, KEY_MEMORY, KEY_EULA));
            if (environment.isEmpty()) {
                settings.remove(InstanceKindFields.ENVIRONMENT_VARIABLES);
            } else {
                settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES, environment);
            }
        }
        return settings;
    }

    /**
     * The standalone Minecraft starter's package gains the Players tab's lists ({@link #MINECRAFT_PACKAGE}): only a
     * starter still carrying the package {@link #declareGamePackages} seeded changes; an operator's edit sticks.
     */
    public static void declarePlayerLists() {
        var model = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(MINECRAFT_SERVER)) {
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(InstanceTemplateModel.SETTINGS)));
            if (!MINECRAFT_PACKAGE_FIRST.equals(settings.get(GamePackages.SETTING))) {
                continue;
            }
            settings.put(GamePackages.SETTING, MINECRAFT_PACKAGE);
            row.set(InstanceTemplateModel.SETTINGS, settings);
            model.save(row);
        }
    }

    /**
     * The starters say how their server is held still for a snapshot ({@link #MINECRAFT_PACKAGE}: saving paused;
     * {@link #VELOCITY_PACKAGE}: no pause): only a starter still carrying the package seeded before changes; an
     * operator's edit sticks. The backend builds on the Minecraft package and says it through it.
     */
    public static void declareSnapshotPauses() {
        var model = Models.get(InstanceTemplateModel.class);
        Map<String, Map.Entry<String, String>> upgrades = Map.of(
            MINECRAFT_SERVER, Map.entry(MINECRAFT_PACKAGE_LISTS, MINECRAFT_PACKAGE),
            VELOCITY_PROXY, Map.entry(VELOCITY_PACKAGE_FILE, VELOCITY_PACKAGE));
        upgrades.forEach((name, upgrade) -> {
            for (Row row : starters(name)) {
                Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(
                    InstanceTemplateModel.SETTINGS)));
                if (upgrade.getKey().equals(settings.get(GamePackages.SETTING))) {
                    settings.put(GamePackages.SETTING, upgrade.getValue());
                    row.set(InstanceTemplateModel.SETTINGS, settings);
                    model.save(row);
                }
            }
        });
    }

    /**
     * The standalone Minecraft starter's package says who is an operator and whether the whitelist is on, and turns
     * the whitelist on and off ({@link #MINECRAFT_PACKAGE}): only a starter still carrying the package seeded before
     * changes; an operator's edit sticks. The backend builds on it and gains them through it.
     */
    public static void declarePlayerFacts() {
        var model = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(MINECRAFT_SERVER)) {
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(InstanceTemplateModel.SETTINGS)));
            if (MINECRAFT_PACKAGE_SNAPSHOT.equals(settings.get(GamePackages.SETTING))) {
                settings.put(GamePackages.SETTING, MINECRAFT_PACKAGE);
                row.set(InstanceTemplateModel.SETTINGS, settings);
                model.save(row);
            }
        }
    }

    /**
     * The starters players connect to carry a game package instead of their status probe: the standalone server is
     * asked by its server-list ping and by RCON (its RCON port published on the host's loopback only, its password a
     * generated secret question the image reads), the Velocity proxy by its server-list ping, which answers for its
     * whole network. Only a row whose settings still equal what {@link #declareStartupQuestions} left changes; an
     * operator's edit sticks.
     *
     * AIDEV-NOTE: the packages are DATA ({@link #MINECRAFT_PACKAGE}, {@link #VELOCITY_PACKAGE}), read and refused by
     * GamePackages like any document an operator pastes; Hohenheim's code holds no game. An app made from a starter
     * draws from its template, so it gets the package without being touched; one made before RCON was published asks
     * only the ping (its RCON port was never published).
     */
    public static void declareGamePackages() {
        upgradeUnedited(Map.of(
            MINECRAFT_SERVER, startupSettings(MINECRAFT_SERVER, probed(standaloneSettings())),
            VELOCITY_PROXY, startupSettings(VELOCITY_PROXY, probed(velocitySettings()))), (name, row, baseline) -> {
                Map<String, Object> settings = new LinkedHashMap<>(baseline);
                settings.remove(STATUS_PROBE_SETTING);
                if (VELOCITY_PROXY.equals(name)) {
                    settings.put(GamePackages.SETTING, VELOCITY_PACKAGE_FIRST);
                    return settings;
                }
                settings.put(GamePackages.SETTING, MINECRAFT_PACKAGE_FIRST);
                Map<String, Object> ports = new LinkedHashMap<>(RawValues.map(baseline.get(PublishedPort.FIELD)));
                ports.put(PortPurpose.RCON.token(), PublishedPort.LOOPBACK + "::" + RCON_PORT + "/" + PublishedPort.TCP);
                settings.put(PublishedPort.FIELD, ports);
                int templateId = row.get(InstanceTemplateModel.ID);
                boolean asked = Models.get(InstanceTemplateVariableModel.class).findByTemplateId(templateId).stream()
                    .anyMatch(question -> KEY_RCON_PASSWORD.equals(question.get(InstanceTemplateVariableModel.KEY)));
                if (!asked) {
                    variable(templateId, KEY_RCON_PASSWORD, "RCON password",
                        "The password Hohenheim asks the server's RCON with, to list who is online and send actions.",
                        SecretVariableType.ID, false, null, Map.of("generate", true, "generate_bytes", 24));
                }
                return settings;
            });
    }

    /** The order the Minecraft starters ask their questions in: version, server type, memory, the EULA, then RCON. */
    private static final List<String> QUESTION_ORDER = List.of(KEY_VERSION, KEY_TYPE, KEY_MEMORY, KEY_EULA,
        KEY_RCON_PASSWORD);

    /**
     * The Minecraft starters ask version, server type, memory and the EULA first, in that order, then whatever else
     * they ask by key. Only a starter none of whose questions has a place yet (M010 left every existing one unplaced)
     * changes; one an operator placed sticks, whatever order they chose.
     */
    public static void orderStartupQuestions() {
        var model = Models.get(InstanceTemplateVariableModel.class);
        for (String name : List.of(MINECRAFT_SERVER, MINECRAFT_BACKEND)) {
            for (Row starter : starters(name)) {
                List<Row> byKey = model.findByTemplateId(starter.get(InstanceTemplateModel.ID));
                if (byKey.stream().anyMatch(question -> question.get(InstanceTemplateVariableModel.POSITION) != null)) {
                    continue;
                }
                List<Row> ordered = new ArrayList<>(byKey);
                ordered.sort(Comparator.comparingInt((Row question) -> {
                    int at = QUESTION_ORDER.indexOf(question.get(InstanceTemplateVariableModel.KEY));
                    return at < 0 ? QUESTION_ORDER.size() : at;
                }));
                for (int index = 0; index < ordered.size(); index++) {
                    Row question = ordered.get(index);
                    question.set(InstanceTemplateVariableModel.POSITION, index);
                    model.save(question);
                }
            }
        }
    }

    /** What a starter row still at its seeded settings becomes. */
    @FunctionalInterface
    private interface Upgrade {

        /**
         * @param name     the starter's seeded name
         * @param baseline the settings it was seeded with, which it still holds
         * @return its settings from now on
         */
        @NonNull Map<String, Object> apply(@NonNull String name, @NonNull Row row,
                                           @NonNull Map<String, Object> baseline);
    }

    /**
     * Upgrades every starter row whose settings still equal what was seeded under its name; a row an operator edited
     * is left as it is.
     *
     * @param seeded each starter's seeded name and the settings it was seeded with
     */
    private static void upgradeUnedited(@NonNull Map<String, Map<String, Object>> seeded, @NonNull Upgrade upgrade) {
        var model = Models.get(InstanceTemplateModel.class);
        seeded.forEach((name, baseline) -> {
            for (Row row : starters(name)) {
                if (!sameValue(row.get(InstanceTemplateModel.SETTINGS), baseline)) {
                    continue;
                }
                row.set(InstanceTemplateModel.SETTINGS, upgrade.apply(name, row, baseline));
                model.save(row);
            }
        });
    }

    /** The Minecraft server's environment as questions, each declared only where the template asks no such key yet. */
    private static void askMinecraftQuestions(int templateId) {
        List<String> asked = Models.get(InstanceTemplateVariableModel.class).findByTemplateId(templateId).stream()
            .map(question -> question.get(InstanceTemplateVariableModel.KEY)).toList();
        if (!asked.contains(KEY_VERSION)) {
            variable(templateId, KEY_VERSION, "Minecraft version",
                "The game version players connect with.",
                SelectVariableType.ID, false, "LATEST",
                VERSION_FIRST);
        }
        if (!asked.contains(KEY_TYPE)) {
            variable(templateId, KEY_TYPE, "Server type",
                "Paper and Purpur run plugins, Fabric and Forge run mods, Vanilla is the game as Mojang ships it.",
                SelectVariableType.ID, false, "PAPER", TYPE_FIRST);
        }
        if (!asked.contains(KEY_MEMORY)) {
            List<String> sizes = List.of("1", "2", "3", "4", "6", "8", "12", "16");
            Map<String, String> words = new LinkedHashMap<>();
            sizes.forEach(size -> words.put(size + "G", size + " GB"));
            variable(templateId, KEY_MEMORY, "Memory",
                "What the game may use. Keep it under the memory limit of the app.",
                SelectVariableType.ID, false, "1G",
                Map.of("options", List.copyOf(words.keySet()), "labels", words));
        }
        if (!asked.contains(KEY_EULA)) {
            variable(templateId, KEY_EULA, "Minecraft EULA accepted",
                "Mojang's licence terms. The server does not start without it.",
                BooleanVariableType.ID, false, "true", Map.of());
        }
    }

    /**
     * @return the settings with the Minecraft server-list ping declared as their status probe, as the probe step
     *         seeded them (frozen literals: the probe vocabulary is gone, the stored rows still say it)
     */
    private static @NonNull Map<String, Object> probed(@NonNull Map<String, Object> baseline) {
        Map<String, Object> settings = new LinkedHashMap<>(baseline);
        settings.put(STATUS_PROBE_SETTING, "minecraft_java");
        return settings;
    }

    /** @return whether two stored settings values are the same, numbers compared by value whatever their type */
    private static boolean sameValue(@Nullable Object stored, @Nullable Object seeded) {
        if (stored instanceof Map<?, ?> left && seeded instanceof Map<?, ?> right) {
            if (left.size() != right.size()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : right.entrySet()) {
                if (!left.containsKey(entry.getKey()) || !sameValue(left.get(entry.getKey()), entry.getValue())) {
                    return false;
                }
            }
            return true;
        }
        if (stored instanceof Number left && seeded instanceof Number right) {
            return new BigDecimal(left.toString()).compareTo(new BigDecimal(right.toString())) == 0;
        }
        return Objects.equals(stored, seeded);
    }

    private static void rename(@NonNull String seeded, @NonNull String name) {
        var model = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(seeded)) {
            row.set(InstanceTemplateModel.NAME, name);
            model.save(row);
        }
    }

    /** @return the starter rows still carrying this seeded name */
    private static @NonNull List<Row> starters(@NonNull String name) {
        return Models.get(InstanceTemplateModel.class).find()
            .where(InstanceTemplateModel.NAME.eq(name))
            .and(InstanceTemplateModel.SOURCE.eq(InstanceTemplateModel.SOURCE_STARTER))
            .all();
    }

    /** The Velocity proxy's entry port: a published game port with its SRV service, players' way in. */
    private static @NonNull Map<String, Object> velocityPorts() {
        return Map.of(
            PublishedPort.FIELD, Map.of(PortPurpose.GAME.token(), VELOCITY_PORT + "/" + PublishedPort.TCP),
            PublishedPort.SRV_SERVICE, "minecraft");
    }

    /**
     * A Minecraft server players connect to directly: its game port is published on its host (the template declares
     * it, putting it online picks the host port) and a game address gets an SRV record for it. Online mode stays on,
     * since nothing in front of it checks who joins.
     *
     * AIDEV-NOTE: TemplateFamily reads the family off the name ("Name (variant)" folds into "Name"), so the backend is
     * named "Minecraft backend (...)": named "Minecraft server (Paper)" it folded into this server's family and the
     * chooser's card opened the behind-Velocity backend instead of this one.
     */
    private static void seedMinecraftStandalone() {
        int templateId = template(
            MINECRAFT_SERVER,
            "A Paper server with a world volume and a console, reached on its own game port.",
            standaloneSettings(),
            ")! For help, type",
            "stop");
        volume(templateId, DATA_VOLUME, DATA_PATH);
    }

    /** @return the settings the standalone server was seeded with, before its status probe */
    static @NonNull Map<String, Object> standaloneSettings() {
        return Map.of(
            InstanceKindFields.IMAGE, "itzg/minecraft-server",
            "tag", "latest",
            InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of(
                KEY_EULA, "TRUE",
                KEY_TYPE, "PAPER",
                KEY_MEMORY, "1G"),
            PublishedPort.FIELD, Map.of(PortPurpose.GAME.token(), "25565/" + PublishedPort.TCP),
            PublishedPort.SRV_SERVICE, "minecraft",
            InstanceKindFields.MEMORY_LIMIT_MB, 1536);
    }

    /**
     * @return the settings the Velocity proxy was seeded with (or upgraded to by {@link #upgradeStarters}), before its
     *         status probe
     */
    static @NonNull Map<String, Object> velocitySettings() {
        Map<String, Object> settings = new LinkedHashMap<>(Map.of(
            InstanceKindFields.IMAGE, "dockcenter/velocity",
            "tag", "latest",
            InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("JAVA_MEMORY", "512M"),
            InstanceKindFields.MEMORY_LIMIT_MB, 768));
        // The proxy IS the public entry: players connect to its published game port (the SRV rides it). The backend
        // template stays unpublished.
        settings.putAll(velocityPorts());
        return settings;
    }

    /** @return the settings the backend behind Velocity was seeded with */
    static @NonNull Map<String, Object> backendSettings() {
        return Map.of(
            InstanceKindFields.IMAGE, "itzg/minecraft-server",
            "tag", "latest",
            InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of(
                KEY_EULA, "TRUE",
                KEY_TYPE, "PAPER",
                KEY_MEMORY, "1G",
                "ONLINE_MODE", "FALSE"),
            InstanceKindFields.MEMORY_LIMIT_MB, 1536);
    }

    private static void seedVelocity() {
        int templateId = template(
            VELOCITY_PROXY,
            "Fronts Minecraft backends: forced hosts, modern player-info forwarding"
                + " and the public entry port. Backends attach via game-domain mappings.",
            velocitySettings(),
            "Done (",
            "shutdown");
        volume(templateId, DATA_VOLUME, DATA_PATH);
        variable(templateId, KEY_FORWARDING_SECRET, "Forwarding secret",
            "Velocity's player-info forwarding secret; minted automatically and handed"
                + " to every mapped backend.",
            SecretVariableType.ID, false, null, Map.of("generate", true, "generate_bytes", 32));
        file(templateId, "/data/forwarding.secret",
            "{{" + KEY_FORWARDING_SECRET + "}}", "0644");
    }

    /** The image the Velocity starter was seeded with before it ran a maintained one: frozen. */
    private static final Map<String, Object> VELOCITY_IMAGE_FIRST = Map.of(
        InstanceKindFields.IMAGE, "dockcenter/velocity", "tag", "latest",
        InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("JAVA_MEMORY", "512M"));

    /** Where the first Velocity image kept its files, and where itzg/mc-proxy keeps them. */
    private static final String VELOCITY_HOME_FIRST = DATA_PATH;
    private static final String VELOCITY_HOME = "/server";

    /**
     * The Velocity starter runs a maintained Velocity: itzg/mc-proxy, the proxy image of the same maintainer as the
     * Minecraft starters' itzg/minecraft-server, which downloads the newest Velocity at its start (TYPE=VELOCITY,
     * VELOCITY_VERSION's default "latest") instead of the 3.2.0 of 2023 dockcenter/velocity ships, which no 1.21 client
     * can join (R12 B4). That image keeps its files in /server (its working directory, where velocity.toml and the
     * forwarding secret file are read) and, like itzg's server image, starts as root, gives /server to its own user and
     * drops to it; it prints Velocity's own "Done (" line. Each part only where the starter still holds what was
     * seeded: its image and environment, its volume's path, its files' paths; an operator's edit sticks.
     *
     * AIDEV-NOTE: no version is named anywhere: the image's tag stays "latest", as the Minecraft starters' does.
     */
    public static void declareCurrentVelocity() {
        var templates = Models.get(InstanceTemplateModel.class);
        for (Row row : starters(VELOCITY_PROXY)) {
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(row.get(InstanceTemplateModel.SETTINGS)));
            boolean seeded = VELOCITY_IMAGE_FIRST.entrySet().stream()
                .allMatch(entry -> sameValue(settings.get(entry.getKey()), entry.getValue()));
            if (!seeded) {
                continue;
            }
            settings.put(InstanceKindFields.IMAGE, "itzg/mc-proxy");
            settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("TYPE", "VELOCITY", "MEMORY", "512m"));
            row.set(InstanceTemplateModel.SETTINGS, settings);
            templates.save(row);
            int templateId = row.get(InstanceTemplateModel.ID);
            var volumes = Models.get(InstanceTemplateVolumeModel.class);
            for (Row volume : volumes.find().where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(templateId)).all()) {
                if (DATA_VOLUME.equals(volume.get(InstanceTemplateVolumeModel.NAME))
                        && VELOCITY_HOME_FIRST.equals(volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH))) {
                    volume.set(InstanceTemplateVolumeModel.CONTAINER_PATH, VELOCITY_HOME);
                    volumes.save(volume);
                }
            }
            var files = Models.get(InstanceTemplateFileModel.class);
            for (Row file : files.findByTemplateId(templateId)) {
                String path = file.get(InstanceTemplateFileModel.CONTAINER_PATH);
                if (path != null && path.startsWith(VELOCITY_HOME_FIRST + "/")) {
                    file.set(InstanceTemplateFileModel.CONTAINER_PATH,
                        VELOCITY_HOME + path.substring(VELOCITY_HOME_FIRST.length()));
                    files.save(file);
                }
            }
        }
    }

    private static void seedMinecraft() {
        int templateId = template(
            MINECRAFT_BACKEND,
            "A Paper Minecraft backend behind Velocity: no published port of its own,"
                + " reachable only through the proxy's link network.",
            backendSettings(),
            ")! For help, type",
            "stop");
        volume(templateId, DATA_VOLUME, DATA_PATH);
        variable(templateId, KEY_BACKEND_SECRET, "Velocity forwarding secret",
            "Filled from the proxy's forwarding secret by the game-domain mapping;"
                + " leave blank.",
            SecretVariableType.ID, false, null, Map.of("generate", false));
        file(templateId, "/data/config/paper-global.yml",
            "# Managed by hohenheim: Velocity player-info forwarding.\n"
                + "proxies:\n"
                + "  velocity:\n"
                + "    enabled: true\n"
                + "    online-mode: true\n"
                + "    secret: \"{{" + KEY_BACKEND_SECRET + "}}\"\n",
            "0644");
    }

    private static int template(String name, String description, Map<String, Object> settings,
                                String readinessLine, String stopCommand) {
        var model = Models.get(InstanceTemplateModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.DESCRIPTION, description);
        row.set(InstanceTemplateModel.KIND, KIND_DOCKER);
        row.set(InstanceTemplateModel.SETTINGS, settings);
        // A seeded line is CONSOLE readiness by declaration: the column default is `port`,
        // and a port probe on a game server answers long before the world has generated.
        if (readinessLine != null && !readinessLine.isBlank()) {
            row.set(InstanceTemplateModel.READINESS_KIND, ReadinessKind.CONSOLE_LINE.token());
        }
        row.set(InstanceTemplateModel.READINESS_LINE, readinessLine);
        row.set(InstanceTemplateModel.STOP_COMMAND, stopCommand);
        row.set(InstanceTemplateModel.SOURCE, InstanceTemplateModel.SOURCE_STARTER);
        model.save(row);
        return row.get(InstanceTemplateModel.ID);
    }

    /**
     * Declares one question of a starter template.
     *
     * @param type         the variable type's id
     * @param defaultValue its declared default, null for none
     */
    private static void variable(int templateId, String key, String label, String description, Identifier type,
                                 boolean required, @Nullable String defaultValue, Map<String, Object> settings) {
        var model = Models.get(InstanceTemplateVariableModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
        row.set(InstanceTemplateVariableModel.KEY, key);
        row.set(InstanceTemplateVariableModel.LABEL, label);
        row.set(InstanceTemplateVariableModel.DESCRIPTION, description);
        row.set(InstanceTemplateVariableModel.TYPE, type.toString());
        row.set(InstanceTemplateVariableModel.SETTINGS, settings);
        row.set(InstanceTemplateVariableModel.REQUIRED, required);
        row.set(InstanceTemplateVariableModel.DEFAULT_VALUE, defaultValue);
        model.save(row);
    }

    private static void file(int templateId, String path, String content, String mode) {
        var model = Models.get(InstanceTemplateFileModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceTemplateFileModel.TEMPLATE_ID, templateId);
        row.set(InstanceTemplateFileModel.CONTAINER_PATH, path);
        row.set(InstanceTemplateFileModel.CONTENT, content);
        row.set(InstanceTemplateFileModel.MODE, mode);
        model.save(row);
    }

    /** Declares the starter's volume: what its apps mount, a Hohenheim folder each, with no size limit of its own. */
    private static void volume(int templateId, String name, String containerPath) {
        InstanceTemplates.declareVolume(templateId, name, containerPath, null, false);
    }
}
