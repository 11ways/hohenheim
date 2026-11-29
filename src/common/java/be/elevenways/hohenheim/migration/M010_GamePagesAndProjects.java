package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.migration.TreeColumns;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The schema changes of the game-pages and projects round after M009 (Jelle 2026-11-29: every schema change of the
 * round in this one file).
 *
 * AIDEV-NOTE: OPEN until a deploy applies it. Each lane of the round adds its own block to up() and down(), kept
 * separable, and the coordinator joins them at the merge. Game proxies (lane game-tools): a proxy's backends are
 * records of their own (game_proxy_backends: the proxy, the backend app, its name on the proxy, its port, whether it
 * is tried and its place in the proxy's order), the port moves there from game_domains.backend_port, and a game
 * address gains its fallback list (game_domains.fallbacks, names of the proxy's backends). Every proxy/backend pair
 * an enabled address with a hostname routes today becomes a backend named backend-<backend id>, the name the proxy's
 * file already carries, so a live proxy's plugins see no rename; its port is the one the file carries (the pair's
 * last such address, as the file was written), it is tried, and the pairs keep the file's order (first address
 * first). A pair only disabled addresses name was in no file and gets no backend; its address gets one when it is
 * next saved. A proxy backend is a shared kind (docs/cluster.md), so its generation is born here; that birth asks the
 * migration to run outside one transaction and after core's baseline, which the joined file keeps. Down puts each
 * backend's port back on its pair's addresses (25565 where none is left) and drops the table and the fallbacks: a
 * backend no address routes to and every fallback are lost, which a rollback cannot keep. Certificates (lane
 * game-tools): certificates.acme_order_url keeps a waiting manual DNS-01 order's address so a restart asks the CA for
 * the same order (its TXT values unchanged); down drops it, and a waiting order is then lost on the next restart.
 * Projects (lane project-door): the memory one app of an owner may take (instance_quotas.max_app_memory_mb, a
 * project's "one server may take up to"), null on every row, so nothing running or being made is refused by it until
 * an operator sets it. Game pages (lane game-1): a template's questions get an order of their own
 * (instance_template_variables.position), null on every existing question: a question nobody placed is asked after
 * the placed ones, by its key, as before, and null is how a seeding step tells "nobody placed these" from an
 * operator's order that happens to be the key order. An app gets its own description (instances.description), null
 * on every row, so each app keeps reading its template's until someone writes one, and a column holding how a manager
 * arranged its Play tab's cards (instances.card_layout), null: the package's layout. A template's question may say
 * its answer is the server's memory (instance_template_variables.role, null on every row): no template's memory
 * changes until an operator marks one. A person a project's Manager adds is invited first (project_invitations: the
 * project, the account the typed address names, that address, the role and rights picked, who invited): he holds
 * nothing of the project until he accepts; a new table, so nothing stored changes, and down drops it with every
 * invitation still open. Database servers (lane hh-db): whether a database server is for everyone
 * (database_engines.for_everyone, true on every existing server, so each stays the general one it was) and whether a
 * project's databases may get a server of their own (projects.own_database_servers, false on every project, so no
 * project is offered one until the operator allows it); down drops both, and a server that belonged to one project
 * is then for everyone again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M010_GamePagesAndProjects extends HohenheimMigration {

    /** The game-proxy block's shared kind, as its model id stands when this migration was written. */
    private static final String GAME_PROXY_BACKEND = "hohenheim:game_proxy_backend";

    public M010_GamePagesAndProjects() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2026_11_29_000001", "game_pages_and_projects", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Game proxies: a proxy's backends, their order and the addresses' fallbacks.
        builder.createTable("game_proxy_backends", table -> {
            table.id();
            table.addColumn("proxy_instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id"));
            table.addColumn("backend_instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id"));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("port", ColumnType.INTEGER, column -> column.nullable(true).defaultValue(25565));
            table.addColumn("tried", ColumnType.BOOLEAN, column -> column.nullable(true).defaultValue(true));
            table.tree(TreeColumns.parent("parent_id", ColumnType.INTEGER).position("position")
                .scopedBy("proxy_instance_id"));
            table.timestamps();
            table.unique("game_proxy_backends_name", List.of("proxy_instance_id", "name"));
            table.unique("game_proxy_backends_pair", List.of("proxy_instance_id", "backend_instance_id"));
            table.addIndex("game_proxy_backends_backend", List.of("backend_instance_id"));
        });
        builder.alterTable("game_domains", table -> table.addColumn("fallbacks", ColumnType.JSON,
            column -> column.nullable(true)));
        builder.data("give every proxy the backends its file names, under the names it gives them", "1",
            M010_GamePagesAndProjects::backendsFromAddresses);
        builder.alterTable("game_domains", table -> table.dropColumn("backend_port"));
        StoredGenerations.birthStep(builder, GAME_PROXY_BACKEND);
        // Certificates (lane game-tools): a waiting manual DNS-01 order keeps its address across a restart.
        builder.alterTable("certificates", table -> table.addColumn("acme_order_url", ColumnType.STRING,
            column -> column.nullable(true)));
        // Projects (lane project-door): one app's memory ceiling per owner.
        builder.alterTable("instance_quotas", table -> table.addColumn("max_app_memory_mb", ColumnType.INTEGER,
            column -> column.nullable(true)));
        // Game pages (lane game-1): a template's questions in an order of their own, and an app's own description.
        builder.alterTable("instance_template_variables", table -> table.addColumn("position", ColumnType.INTEGER,
            column -> column.nullable(true)));
        builder.alterTable("instances", table -> table.addColumn("description", ColumnType.TEXT,
            column -> column.nullable(true)));
        builder.alterTable("instances", table -> table.addColumn("card_layout", ColumnType.TEXT,
            column -> column.nullable(true)));
        // Projects (lane hh-round): what a template question's answer means, the server's memory among them.
        builder.alterTable("instance_template_variables", table -> table.addColumn("role", ColumnType.STRING,
            column -> column.nullable(true).maxLength(32)));
        // Projects (lane hh-all): an invitation into a project, held until the person accepts it.
        builder.createTable("project_invitations", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("project_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("projects", "id"));
            table.addColumn("user_id", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("email", ColumnType.STRING, column -> column.nullable(false).maxLength(191));
            table.addColumn("role", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("rights", ColumnType.STRING, column -> column.nullable(true).maxLength(191));
            table.addColumn("invited_by", ColumnType.UUID, column -> column.nullable(true));
            table.timestamps();
            table.unique("project_invitations_person", List.of("project_id", "user_id"));
            table.addIndex("project_invitations_user", List.of("user_id"));
        });
        // Database servers (lane hh-db): a server's audience and a project's own servers.
        builder.alterTable("database_engines", table -> table.addColumn("for_everyone", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(true)));
        builder.alterTable("projects", table -> table.addColumn("own_database_servers", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Database servers (lane hh-db).
        builder.alterTable("projects", table -> table.dropColumn("own_database_servers"));
        builder.alterTable("database_engines", table -> table.dropColumn("for_everyone"));
        // Projects (lane hh-all).
        builder.dropTable("project_invitations");
        // Game pages.
        builder.alterTable("instances", table -> table.dropColumn("card_layout"));
        builder.alterTable("instances", table -> table.dropColumn("description"));
        builder.alterTable("instance_template_variables", table -> table.dropColumn("position"));
        // Projects.
        builder.alterTable("instance_template_variables", table -> table.dropColumn("role"));
        builder.alterTable("instance_quotas", table -> table.dropColumn("max_app_memory_mb"));
        // Certificates.
        builder.alterTable("certificates", table -> table.dropColumn("acme_order_url"));
        // Game proxies.
        builder.alterTable("game_domains", table -> table.addColumn("backend_port", ColumnType.INTEGER,
            column -> column.nullable(true).defaultValue(25565)));
        builder.data("give every game address its backend's port back", "1",
            M010_GamePagesAndProjects::portsToAddresses);
        builder.alterTable("game_domains", table -> table.dropColumn("fallbacks"));
        StoredGenerations.unbirthStep(builder, GAME_PROXY_BACKEND);
        builder.dropTable("game_proxy_backends");
    }

    /** The tables the game-proxy steps read and write, as they stand between the two alterations. */
    private static final class Tables {
        final IntegerField mappingId = IntegerField.builder().name("id").build();
        final IntegerField domainOf = IntegerField.builder().name("site_domain_id").build();
        final IntegerField backendOf = IntegerField.builder().name("backend_instance_id").build();
        final IntegerField proxyOf = IntegerField.builder().name("proxy_instance_id").build();
        final IntegerField mappingPort = IntegerField.builder().name("backend_port").build();
        final BooleanField enabled = BooleanField.builder("enabled").build();
        final FrozenModel mappings = new FrozenModel("game_domains", mappingId, domainOf, backendOf, proxyOf,
            mappingPort, enabled);

        final IntegerField domainId = IntegerField.builder().name("id").build();
        final StringField hostname = StringField.builder().name("hostname").build();
        final FrozenModel domains = new FrozenModel("site_domains", domainId, hostname);

        final IntegerField backendId = IntegerField.builder().name("id").build();
        final IntegerField proxy = IntegerField.builder().name("proxy_instance_id").build();
        final IntegerField backend = IntegerField.builder().name("backend_instance_id").build();
        final StringField name = StringField.builder().name("name").build();
        final IntegerField port = IntegerField.builder().name("port").build();
        final BooleanField tried = BooleanField.builder("tried").build();
        final IntegerField position = IntegerField.builder().name("position").build();
        final FrozenModel backends = new FrozenModel("game_proxy_backends", backendId, proxy, backend, name, port,
            tried, position);
    }

    /** One proxy/backend pair a file routes: where it stands in its proxy's file and the port it carries there. */
    private record Pair(int proxy, int backend, int position, int port) {
    }

    /** Writes the backends of every routed pair; they are few (one per backend app at most). */
    private static void backendsFromAddresses(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Tables tables = new Tables();
            Map<Integer, String> hostnames = new HashMap<>();
            for (Row domain : tables.domains.find().all()) {
                hostnames.put(domain.get(tables.domainId), domain.get(tables.hostname));
            }
            Map<List<Integer>, Pair> pairs = new LinkedHashMap<>();
            Map<Integer, Integer> placed = new HashMap<>();
            for (Row mapping : tables.mappings.find().orderBy(tables.mappingId, SortOrder.ASC).all()) {
                String hostname = hostnames.get(mapping.get(tables.domainOf));
                Integer proxy = mapping.get(tables.proxyOf);
                Integer backend = mapping.get(tables.backendOf);
                if (!Boolean.TRUE.equals(mapping.get(tables.enabled)) || hostname == null || hostname.isBlank()
                        || proxy == null || backend == null) {
                    continue;   // in no file: VelocityConfigs wrote enabled addresses with a hostname only
                }
                Integer stored = mapping.get(tables.mappingPort);
                int port = stored != null ? stored : 25565;
                List<Integer> key = List.of(proxy, backend);
                Pair known = pairs.get(key);
                // The file kept the pair's first place and its last port (a map put over the same name).
                pairs.put(key, known != null ? new Pair(proxy, backend, known.position(), port)
                    : new Pair(proxy, backend, placed.merge(proxy, 1, Integer::sum) - 1, port));
            }
            for (Pair pair : pairs.values()) {
                Row row = tables.backends.createEmptyRow();
                row.set(tables.proxy, pair.proxy());
                row.set(tables.backend, pair.backend());
                row.set(tables.name, "backend-" + pair.backend());
                row.set(tables.port, pair.port());
                row.set(tables.tried, true);
                row.set(tables.position, pair.position());
                tables.backends.insert(row);
            }
        });
    }

    /** Writes each backend's port onto the addresses of its pair. */
    private static void portsToAddresses(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Tables tables = new Tables();
            Map<List<Integer>, Integer> ports = new HashMap<>();
            for (Row backend : tables.backends.find().all()) {
                ports.put(List.of(backend.get(tables.proxy), backend.get(tables.backend)), backend.get(tables.port));
            }
            for (Row mapping : tables.mappings.find().all()) {
                Integer port = ports.get(List.of(mapping.get(tables.proxyOf), mapping.get(tables.backendOf)));
                if (port == null) {
                    continue;
                }
                Row written = tables.mappings.createEmptyRow();
                written.set(tables.mappingId, mapping.get(tables.mappingId));
                written.set(tables.mappingPort, port);
                tables.mappings.updateExisting(written);
            }
        });
    }
}
