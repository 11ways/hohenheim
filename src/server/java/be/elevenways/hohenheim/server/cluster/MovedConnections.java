package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.source.GitProviders;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.command.CommandPayloads;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;

/**
 * What a move between servers carries of an app's Git connection: the connection with its secrets, inside the move's
 * sealed archive only, landed on the other server as the copy it holds of it, the app's settings naming that copy.
 *
 * AIDEV-NOTE: a connection is one thing of the whole cluster with one home, the server it was made on
 * (GitProviderModel.HOME_TOKEN): a copy keeps its home's code and is never served to the master
 * (SharedWithPeersBehaviour.heldWhereUsed), so the master keeps one record of it. The secrets travel only in the
 * archive the move seals for the one server it goes to (the plan the master relays carries none), and are encrypted
 * there by that server's keyring at their save, as a moved certificate's key is (MovedSites). A move back home finds
 * the connection under its code and lands nothing; a landing that fails takes back the copies it made.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedConnections {

    /** The key the move's sealed part carries the connections under. */
    static final String CONNECTIONS = "git_connections";

    /**
     * What a copy keeps of its own: its key, its stamps, where it belongs, which the wire says apart, the servers its
     * home handed it to and the landing that made it.
     */
    private static final Set<String> KEPT_HERE = Set.of("id", "created_at", "updated_at",
        GitProviderModel.HOME_TOKEN.getName(), GitProviderModel.HOME_NAME.getName(),
        GitProviderModel.HELD_BY.getName(), GitProviderModel.LANDED_WITH.getName(),
        GitProviderModel.HOME_VERSION.getName(), GitProviderModel.HOME_DELETED_AT.getName());

    /** What a home's version of a connection is a keyed digest under: its own key, which no other server holds. */
    private static final String VERSION_PURPOSE = "hohenheim git connection version";

    private static final MoveWork.Coded CODED = new MoveWork.Coded(GitProviderModel.CODE,
        Models.get(GitProviderModel.class), connection -> false, connection -> HohenheimMicrocopy.INSTANCE_MIGRATE
            .of("move_server_holder_git_connection").withArg("name", String.valueOf((Object) connection.get(
                GitProviderModel.NAME))));

    private MovedConnections() {
    }

    /** The arrival one landing lands here, whose copies a landing that fails takes back. */
    static final class Landing {
        private @Nullable Integer appId;
    }

    /**
     * The Git connections the app builds from, each with every value it stores, for the move's sealed archive alone.
     *
     * @return one wire per connection the app names (GitProviders.connectionsOf)
     * @throws Violations {@code move_server_git_connection_missing} when the app names a connection this server does
     *                    not hold: said before anything stops, never carried as a number of this server
     */
    static @NonNull List<Map<String, Object>> carry(@NonNull Row app) {
        List<Map<String, Object>> wires = new ArrayList<>();
        for (int providerId : namedBy(app)) {
            Row connection = Models.get(GitProviderModel.class).find().noCache()
                .where(GitProviderModel.ID.eq(providerId)).first();
            Map<String, Object> wire = connection == null ? null : sealable(connection);
            if (wire == null) {
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_git_connection_missing")
                    .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))));
            }
            wires.add(wire);
        }
        return wires;
    }

    /** @return the wires of {@link #carry} for a server that is not told this one's name, when {@code unnamed} */
    static @NonNull List<Map<String, Object>> told(@NonNull List<Map<String, Object>> wires, boolean unnamed) {
        return !unnamed ? wires : wires.stream().map(wire -> {
            Map<String, Object> told = new LinkedHashMap<>(wire);
            told.computeIfPresent("@home_name", (key, name) -> ControllerIdentity.token().equals(wire.get("@home"))
                ? ServerSight.UNNAMED : name);
            return told;
        }).toList();
    }

    /**
     * Every value a connection held here stores, its reach as its home gives it, its code and its home: what a move's
     * archive or a hand-over seals for the one server it goes to, and nothing else.
     *
     * @return the wire, null for a connection without a code
     */
    static @Nullable Map<String, Object> sealable(@NonNull Row connection) {
        int providerId = connection.get(GitProviderModel.ID);
        String code = RecordCodes.codeUnjudged(GitProviderModel.MODEL_ID, String.valueOf(providerId));
        if (code == null) {
            return null;
        }
        Map<String, Object> wire = MovedSites.wire(connection, GitProviderModel.SCHEMA, KEPT_HERE);
        // Its reach travels as its home gives it, never as the rank of the person moving it.
        wire.put(GitProviderModel.TARGET_TRUSTED.getName(),
            OperatorTrustedWrites.carriedMark(GitProviderModel.class, connection));
        boolean held = GitProviderModel.held(connection);
        // The home's version of what it carries, computed by the home alone; a copy passes on the version it holds.
        String version = held ? connection.get(GitProviderModel.HOME_VERSION)
            : CommandPayloads.keyedDigests(VERSION_PURPOSE, Zenit.DRY.stringify(wire)).getFirst();
        wire.put("@key", providerId);
        wire.put("@code", code);
        wire.put("@version", version);
        wire.put("@home", held ? connection.get(GitProviderModel.HOME_TOKEN) : ControllerIdentity.token());
        wire.put("@home_name", held ? connection.get(GitProviderModel.HOME_NAME) : LinkedServers.ownName());
        return wire;
    }

    /**
     * Stores the connections the archive carried for the app {@code appId} that landed here, and has the app's
     * settings name each as this server holds it: the connection its code names here (its home, or a copy held
     * already), else a new copy keeping its code.
     *
     * AIDEV-NOTE: a new copy is saved as the person the move runs for, inside the landing's scope
     * (OperatorTrustedWrites.landing): its trusted-target mark is its home's reach, carried, never that person's rank.
     *
     * @throws Violations when the carried part cannot be read
     */
    static void land(@NonNull Map<String, Object> moved, int appId, @NonNull Landing landing) {
        List<Object> carried = Tree.optionalList(moved, CONNECTIONS, "moved");
        if (carried.isEmpty()) {
            return;
        }
        landing.appId = appId;
        Model model = Models.get(GitProviderModel.class);
        Map<Object, Integer> landed = new LinkedHashMap<>();
        model.getResolvedDatasource().inTransaction(() -> {
            for (int index = 0; index < carried.size(); index++) {
                Map<String, Object> wire = Tree.map(carried.get(index), Tree.index(CONNECTIONS, index));
                landed.put(Row.canonicalKey(wire.get("@key")), hold(wire, appId));
            }
            // In the copies' own transaction: a landing cut off by a stop leaves either both or neither, so the
            // arrival's settings name every copy it made, and its take-back at boot finds them there.
            Row app = Models.get(InstanceModel.class).findById(appId);
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
            boolean renamed = false;
            for (Map.Entry<String, Integer> named : GitProviders.connectionsOf(app).entrySet()) {
                Integer landedAs = landed.get(Row.canonicalKey(named.getValue()));
                if (landedAs != null) {
                    settings.put(named.getKey(), landedAs);
                    renamed = true;
                }
            }
            if (renamed) {
                MoveWork.run(appId, () -> Models.get(InstanceModel.class).find()
                    .where(InstanceModel.ID.eq(appId)).assign(InstanceModel.SETTINGS, settings).updateAll());
            }
            return null;
        });
        // Held here again: a let-go of any of them its home did not hear yet is no longer true.
        for (Object wire : carried) {
            if (wire instanceof Map<?, ?> landedWire && landedWire.get("@code") instanceof String code) {
                ConnectionHandOvers.heldAgain(code);
            }
        }
    }

    /**
     * Takes back the copies a landing that failed made here, noted on each copy in its own transaction, so a row the
     * database rolled back, or another row that took its number since, is never touched.
     */
    static void takeBack(@NonNull Landing landing) {
        if (landing.appId != null) {
            takeBackMadeBy(landing.appId);
            landing.appId = null;
        }
    }

    /**
     * Removes the copies the arrival {@code arrivalId} made here that nothing besides it names: a landing that failed,
     * or one a stop cut off, taken back at the next boot; never a connection it found here.
     */
    static void takeBackMadeBy(int arrivalId) {
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            Model model = Models.get(GitProviderModel.class);
            List<Integer> made = new ArrayList<>();
            for (Row copy : model.find().noCache().where(GitProviderModel.LANDED_WITH.eq(arrivalId)).all()) {
                made.add(copy.get(GitProviderModel.ID));
            }
            if (made.isEmpty()) {
                return null;
            }
            Map<Integer, List<String>> using = GitProviders.appsNaming(Set.copyOf(made), arrivalId);
            remove(made.stream().filter(id -> !using.containsKey(id)).toList());
            landedHere(arrivalId);
            return null;
        });
    }

    /** Ends the note of the copies the arrival {@code appId} made: it landed, so they are this server's to keep. */
    static void landedHere(int appId) {
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () ->
            Models.get(GitProviderModel.class).find().where(GitProviderModel.LANDED_WITH.eq(appId))
                .assign(GitProviderModel.LANDED_WITH, (Object) null).updateAll());
    }

    /**
     * Holds here the connection a sealed wire carries: the connection its code names here when it is the same thing
     * (its home, or a copy of the same home's), else a new copy keeping its code, noted as made by {@code landedWith}.
     *
     * AIDEV-NOTE: a new copy is saved as whoever this runs as, inside a landing's scope
     * (OperatorTrustedWrites.landing): its trusted-target mark is its home's reach, carried, never a person's rank.
     *
     * @param landedWith the arrival whose landing makes it, null for a hand-over
     * @return the id of the connection here
     */
    static int hold(@NonNull Map<String, Object> wire, @Nullable Integer landedWith) {
        Model model = Models.get(GitProviderModel.class);
        String code = Tree.requiredString(wire, "@code", CONNECTIONS);
        String key = RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code);
        Row found = key == null ? null : model.find().noCache()
            .where(GitProviderModel.ID.eq(Integer.valueOf(key))).first();
        // A connection here keeps the code only when it is the same thing: its home, or a copy of the same home's; any
        // other holder is refused by the code's adoption below, which names it.
        Object home = wire.get("@home");
        boolean own = ControllerIdentity.token().equals(home);
        if (found != null && (own ? !GitProviderModel.held(found)
                : String.valueOf(home).equals(found.get(GitProviderModel.HOME_TOKEN)))) {
            // A copy that holds another version of its home's, or one its home had said it deleted, takes it whole.
            if (!own && (found.get(GitProviderModel.HOME_DELETED_AT) != null
                    || !Objects.equals(found.get(GitProviderModel.HOME_VERSION), wire.get("@version")))) {
                MovedSites.storedInto(found, model, GitProviderModel.SCHEMA, KEPT_HERE, wire,
                    copyKeys(wire, found.get(GitProviderModel.LANDED_WITH)));
            }
            return found.get(GitProviderModel.ID);
        }
        // A connection whose home is this server comes home as its own; any other is held as a copy.
        Map<String, Object> keys = own ? new LinkedHashMap<>() : copyKeys(wire, landedWith);
        if (own) {
            keys.put(GitProviderModel.HOME_TOKEN.getName(), null);
            keys.put(GitProviderModel.HOME_NAME.getName(), null);
            keys.put(GitProviderModel.LANDED_WITH.getName(), landedWith);
        }
        Row copy = MovedSites.stored(model, GitProviderModel.SCHEMA, KEPT_HERE, wire, keys);
        int id = copy.get(GitProviderModel.ID);
        MoveWork.adoptCode(CODED, id, code, connection -> false, LinkedServers.ownName());
        return id;
    }

    /** @return what a copy keeps of its own beside the wire's values: its home, its version and its landing */
    private static @NonNull Map<String, Object> copyKeys(@NonNull Map<String, Object> wire,
                                                         @Nullable Integer landedWith) {
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put(GitProviderModel.HOME_TOKEN.getName(), wire.get("@home"));
        keys.put(GitProviderModel.HOME_NAME.getName(), wire.get("@home_name"));
        keys.put(GitProviderModel.LANDED_WITH.getName(), landedWith);
        keys.put(GitProviderModel.HOME_VERSION.getName(), wire.get("@version"));
        keys.put(GitProviderModel.HOME_DELETED_AT.getName(), null);
        return keys;
    }

    /**
     * Marks the copy {@code id} as one its home deleted: its secrets wiped, so nothing builds from it any more, and the
     * time its home said so, which every build refuses in words (GitProviders.clientFor).
     */
    static void markDeleted(int id) {
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            var copy = Models.get(GitProviderModel.class).find().where(GitProviderModel.ID.eq(id))
                .and(GitProviderModel.HOME_TOKEN.isNotNull())
                .assign(GitProviderModel.HOME_DELETED_AT, Now.instant());
            for (Field<?, ?> field : GitProviderModel.SCHEMA.getFields().values()) {
                if (field.isSecret()) {
                    copy = copy.assign(field, (Object) null);
                }
            }
            return copy.updateAll();
        });
    }

    /**
     * THE one rule of a holder: it keeps a copy while something here names it. Removes every copy this server holds
     * that no live app and no app template names (GitProviders.appsNaming), and tells each home it lets go of it.
     *
     * AIDEV-NOTE: a copy a landing is still making (landed_with) is that landing's to keep or take back, and a copy
     * changed less than a hand-over's life ago (ConnectionHandOvers.LIFE) may belong to a write still on its way: the
     * write that brought it names it once it saves, and one refused leaves it to the next check.
     */
    static void dropUnheld() {
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            List<Integer> held = new ArrayList<>();
            for (Row copy : Models.get(GitProviderModel.class).find().noCache()
                    .where(GitProviderModel.HOME_TOKEN.isNotNull()).and(GitProviderModel.LANDED_WITH.isNull())
                    .and(GitProviderModel.UPDATED_AT.lt(Now.instant().minus(ConnectionHandOvers.LIFE))).all()) {
                held.add(copy.get(GitProviderModel.ID));
            }
            dropUnused(held, null);
            return null;
        });
    }

    /**
     * Removes each copy of another server's connection among {@code ids} that nothing here uses any more
     * (GitProviders.appsNaming): what a move away, or a landing taken back, leaves of the copy it built from.
     *
     * AIDEV-NOTE: judged as the system, whoever's move this is: a read scoped to a person would miss an app they
     * cannot see and remove a copy it still builds from.
     *
     * @param leaving the app that has just moved away, whose use no longer counts though it is not trashed yet; null
     *                for none
     */
    static void dropUnused(@NonNull List<Integer> ids, @Nullable Integer leaving) {
        if (ids.isEmpty()) {
            return;
        }
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            Map<Integer, List<String>> using = GitProviders.appsNaming(Set.copyOf(ids), leaving);
            List<Integer> unused = new ArrayList<>();
            for (Row connection : Models.get(GitProviderModel.class).find().noCache()
                    .where(GitProviderModel.ID.in(ids)).all()) {
                Integer id = connection.get(GitProviderModel.ID);
                if (GitProviderModel.held(connection) && !using.containsKey(id)) {
                    unused.add(id);
                }
            }
            remove(unused);
            return null;
        });
    }

    /** @return the ids of the connections the app builds from, each once; empty for none */
    static @NonNull List<Integer> namedBy(@NonNull Row app) {
        return List.copyOf(new LinkedHashSet<>(GitProviders.connectionsOf(app).values()));
    }

    /**
     * Tells the homes of the connections the app {@code appId} (code {@code appCode}), which landed on another server,
     * builds from that the server it went to (InstanceModel.MOVE_TO, kept on the record in the trash) holds them now,
     * so they renew it there too; told again until each home heard it (ConnectionHandOvers.passed).
     */
    static void passedOn(int appId, @NonNull String appCode) {
        Row app = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () ->
            Models.get(InstanceModel.class).find().withTrashed().noCache().where(InstanceModel.ID.eq(appId)).first());
        Object to = app == null ? null : app.get(InstanceModel.MOVE_TO);
        List<Integer> named = app == null ? List.of() : namedBy(app);
        if (to == null || named.isEmpty()) {
            return;
        }
        Model model = Models.get(GitProviderModel.class);
        List<String> codes = List.copyOf(GitProviderModel.CODE.keptFor(model, model.getResolvedDatasource(),
            named.stream().map(String::valueOf).toList()).values());
        if (!codes.isEmpty()) {
            ConnectionHandOvers.passed(codes, String.valueOf(to), appCode);
        }
    }

    /**
     * Makes every copy this server holds of a connection whose home is {@code home} (any home, for null) this server's
     * own: its link to that home ended, or its master said that home left the cluster, so its apps keep building
     * from what it holds and its operator may change it from now on.
     *
     * @param home the controller identity of the server whose link ended; null when this server's master left
     * @return how many copies became this server's own
     */
    static int adoptHeld(@Nullable String home) {
        int adopted = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            var held = Models.get(GitProviderModel.class).find().where(GitProviderModel.HOME_TOKEN.isNotNull());
            if (home != null) {
                held = held.and(GitProviderModel.HOME_TOKEN.eq(home));
            }
            return held.assign(GitProviderModel.HOME_TOKEN, (Object) null)
                .assign(GitProviderModel.HOME_NAME, (Object) null)
                .assign(GitProviderModel.HOME_VERSION, (Object) null).updateAll();
        });
        if (adopted > 0) {
            Blast.log("GIT:", adopted, "copies of connections whose home left are this server's own now");
        }
        return adopted;
    }

    private static void remove(@NonNull List<Integer> ids) {
        if (ids.isEmpty()) {
            return;
        }
        Model model = Models.get(GitProviderModel.class);
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            List<String> codes = new ArrayList<>();
            for (Row copy : model.find().noCache().where(GitProviderModel.ID.in(ids))
                    .and(GitProviderModel.HOME_TOKEN.isNotNull()).all()) {
                String code = RecordCodes.codeUnjudged(GitProviderModel.MODEL_ID,
                    String.valueOf((Object) copy.get(GitProviderModel.ID)));
                if (code != null) {
                    codes.add(code);
                }
            }
            model.find().where(GitProviderModel.ID.in(ids)).delete();
            GitProviderModel.CODE.forget(model, model.getResolvedDatasource(),
                ids.stream().map(String::valueOf).toList());
            // The homes' held_by follows, once the removal committed: a home that is silent keeps a name too many.
            if (!codes.isEmpty()) {
                model.getResolvedDatasource().afterCommit(() -> ConnectionHandOvers.letGo(codes));
            }
            return null;
        });
    }
}
