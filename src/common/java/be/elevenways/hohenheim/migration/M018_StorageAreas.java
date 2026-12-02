package be.elevenways.hohenheim.migration;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The schema and data changes after M017_AppLinks, which is published, so every later need goes into this one file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable, and down() undoes the blocks in the reverse order. Storage areas (lane hh-f41, S1-S3): every area of a
 * server is a row of {@code storage_areas}, its first one ({@code volume_root}) made here for every server, from the
 * volume root and kind the probe stored on the server row where it ran, under its planted default name
 * ({@code planting_key} {@code first}: every reader reads it in their own language until an operator renames it), and
 * every folder names its area ({@code instance_volumes.area_id}); a folder's move between areas in flight keeps a
 * journal ({@code folder_moves}). An area's name is unique per server. The server row's four volume columns were this
 * block's source and are dropped after it: a linked master's kept copy of a server record holds a field this build
 * does not know as told, never as a value (PeerRecords), so nothing it keeps breaks, and the areas are a shared kind of
 * their own (their generation born here). The stored kind tokens ({@code btrfs}) need no rewrite: the kind registry
 * reads them as today's ids and the boot's stored-id reconciler rewrites them. Down gives the server row its columns
 * back from the first areas and drops both; a folder on an area beside the first is then lost to its row, said here.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M018_StorageAreas extends HohenheimMigration {

    /** The storage areas' shared kind, as its model id stands when this migration was written. */
    private static final String STORAGE_AREA = "hohenheim:storage_area";

    public M018_StorageAreas() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2026_12_02_000004", "storage_areas", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Storage areas (lane hh-f41).
        builder.createTable("storage_areas", table -> {
            table.id();
            table.addColumn("host_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("root", ColumnType.STRING, column -> column.nullable(true).maxLength(512));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("planting_key", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("kind", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("kind_detail", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("size_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("free_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("probed_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("volume_root", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(false));
            table.timestamps();
            table.unique("storage_areas_root", List.of("host_id", "root"));
            table.unique("storage_areas_name", List.of("host_id", "name"));
        });
        // A folder whose area goes (its server deleted) names none, which reads as its server's first area.
        builder.alterTable("instance_volumes", table -> table.addColumn("area_id", ColumnType.INTEGER,
            column -> column.nullable(true).references("storage_areas", "id").onDelete(ForeignKeyAction.SET_NULL)));
        // A folder's move between areas in flight, journalled so a restart undoes or finishes it (FolderAreaMoves).
        builder.createTable("folder_moves", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false)
                .references("instances", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("volume_id", ColumnType.INTEGER, column -> column.nullable(false)
                .references("instance_volumes", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("from_area_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("from_path", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("to_area_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("to_path", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("settled_status", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("restart", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.timestamps();
            table.unique("folder_moves_volume", List.of("volume_id"));
        });
        builder.data("every server's volume root is its first storage area", "1",
            M018_StorageAreas::volumeRootAreas);
        builder.data("every folder names the storage area it lives on", "1", M018_StorageAreas::foldersOnTheirArea);
        builder.alterTable("servers", table -> {
            table.dropColumn("volume_backend");
            table.dropColumn("volume_root");
            table.dropColumn("volume_backend_detail");
            table.dropColumn("volume_probed_at");
        });
        StoredGenerations.birthStep(builder, STORAGE_AREA);
    }

    /** The server row's volume columns again, from each server's first area: what down() gives back. */
    private static void volumeRootsBack(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Servers servers = new Servers();
            Areas areas = new Areas();
            FrozenModel serverRows = new FrozenModel("servers", servers.id, servers.root, servers.kind, servers.detail,
                servers.probedAt);
            FrozenModel areaRows = new FrozenModel("storage_areas", areas.id, areas.hostId, areas.root, areas.kind,
                areas.detail, areas.probedAt, areas.volumeRoot);
            for (Row area : areaRows.find().where(areas.volumeRoot.eq(true)).all()) {
                Row server = serverRows.find().where(servers.id.eq(area.get(areas.hostId))).first();
                if (server == null) {
                    continue;
                }
                server.set(servers.root, area.get(areas.root));
                server.set(servers.kind, area.get(areas.kind));
                server.set(servers.detail, area.get(areas.detail));
                server.set(servers.probedAt, area.get(areas.probedAt));
                serverRows.updateExisting(server);
            }
        });
    }

    /**
     * Every server's first area under its planted default name: the volume root and kind the probe stored on its row,
     * or, for one never probed, no root and the kind that row held (unchecked) until its first probe.
     */
    private static void volumeRootAreas(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Servers servers = new Servers();
            Areas areas = new Areas();
            FrozenModel serverRows = new FrozenModel("servers", servers.id, servers.root, servers.kind, servers.detail,
                servers.probedAt);
            FrozenModel areaRows = new FrozenModel("storage_areas", areas.id, areas.hostId, areas.root, areas.kind,
                areas.detail, areas.probedAt, areas.volumeRoot, areas.plantingKey, areas.createdAt, areas.updatedAt);
            Instant now = Now.instant();
            for (Row server : serverRows.find().all()) {
                String root = server.get(servers.root);
                Row area = areaRows.createEmptyRow();
                area.set(areas.hostId, server.get(servers.id));
                area.set(areas.root, root == null || root.isBlank() ? null : root);
                area.set(areas.kind, server.get(servers.kind));
                area.set(areas.detail, server.get(servers.detail));
                area.set(areas.probedAt, server.get(servers.probedAt));
                area.set(areas.volumeRoot, true);
                area.set(areas.plantingKey, FIRST_AREA_KEY);
                area.set(areas.createdAt, now);
                area.set(areas.updatedAt, now);
                areaRows.insert(area);
            }
        });
    }

    /** Each folder on the first area of its owner's server; an owner on no server is on the local one. */
    private static void foldersOnTheirArea(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField folderId = IntegerField.builder().name("id").build();
            IntegerField instanceId = IntegerField.builder().name("instance_id").build();
            IntegerField areaId = IntegerField.builder().name("area_id").build();
            IntegerField ownerId = IntegerField.builder().name("id").build();
            IntegerField ownerHost = IntegerField.builder().name("server_id").build();
            IntegerField serverId = IntegerField.builder().name("id").build();
            StringField name = StringField.builder().name("name").build();
            IntegerField firstId = IntegerField.builder().name("id").build();
            IntegerField firstHost = IntegerField.builder().name("host_id").build();
            BooleanField volumeRoot = BooleanField.builder("volume_root").build();
            FrozenModel folders = new FrozenModel("instance_volumes", folderId, instanceId, areaId);
            FrozenModel owners = new FrozenModel("instances", ownerId, ownerHost);
            FrozenModel servers = new FrozenModel("servers", serverId, name);
            FrozenModel areas = new FrozenModel("storage_areas", firstId, firstHost, volumeRoot);
            Row local = servers.find().where(name.eq(LOCAL_SERVER)).first();
            Map<Integer, Integer> firstAreas = new HashMap<>();
            for (Row area : areas.find().where(volumeRoot.eq(true)).all()) {
                firstAreas.put(area.get(firstHost), area.get(firstId));
            }
            Map<Integer, Integer> hostOf = new HashMap<>();
            for (Row owner : owners.find().all()) {
                Integer host = owner.get(ownerHost);
                hostOf.put(owner.get(ownerId), host != null ? host : local == null ? null : local.get(serverId));
            }
            for (Row folder : folders.find().all()) {
                Integer host = hostOf.get(folder.get(instanceId));
                Integer area = host == null ? null : firstAreas.get(host);
                if (area != null) {
                    folder.set(areaId, area);
                    folders.updateExisting(folder);
                }
            }
        });
    }

    /** The name the controller's own server row carries, as it stands when this migration was written. */
    private static final String LOCAL_SERVER = "local";

    /** The planting key of a first area's default name, as StorageAreaModel declares it when this was written. */
    private static final String FIRST_AREA_KEY = "first";

    /** The server row's volume columns this migration reads, at this schema point. */
    private static final class Servers {
        final IntegerField id = IntegerField.builder().name("id").build();
        final StringField root = StringField.builder().name("volume_root").build();
        final StringField kind = StringField.builder().name("volume_backend").build();
        final StringField detail = StringField.builder().name("volume_backend_detail").build();
        final DateTimeField probedAt = DateTimeField.builder().name("volume_probed_at").build();
    }

    /** The storage area columns this migration writes, at this schema point. */
    private static final class Areas {
        final IntegerField id = IntegerField.builder().name("id").build();
        final IntegerField hostId = IntegerField.builder().name("host_id").build();
        final StringField root = StringField.builder().name("root").build();
        final StringField kind = StringField.builder().name("kind").build();
        final StringField detail = StringField.builder().name("kind_detail").build();
        final DateTimeField probedAt = DateTimeField.builder().name("probed_at").build();
        final BooleanField volumeRoot = BooleanField.builder("volume_root").build();
        final StringField plantingKey = StringField.builder().name("planting_key").build();
        final DateTimeField createdAt = DateTimeField.builder().name("created_at").build();
        final DateTimeField updatedAt = DateTimeField.builder().name("updated_at").build();
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Storage areas (lane hh-f41).
        StoredGenerations.unbirthStep(builder, STORAGE_AREA);
        builder.alterTable("servers", table -> {
            table.addColumn("volume_backend", ColumnType.STRING,
                column -> column.nullable(true).maxLength(32).defaultValue("unchecked"));
            table.addColumn("volume_root", ColumnType.STRING, column -> column.nullable(true).maxLength(512));
            table.addColumn("volume_backend_detail", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("volume_probed_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        builder.data("give every server its volume root and kind back from its first storage area", "1",
            M018_StorageAreas::volumeRootsBack);
        builder.dropTable("folder_moves");
        builder.alterTable("instance_volumes", table -> table.dropColumn("area_id"));
        builder.dropTable("storage_areas");
    }
}
