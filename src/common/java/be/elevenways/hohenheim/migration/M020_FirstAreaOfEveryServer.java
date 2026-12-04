package be.elevenways.hohenheim.migration;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/**
 * The schema and data changes after M019_SharedSnapshots, which is published, so every later need goes into this one
 * file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable, and down() undoes the blocks in the reverse order. First areas (2026-12-04): a server's first storage
 * area is made in the save that creates the server, by a hook that lived in a boot module (HohenheimWriteHooks) until
 * this day. The installer's offline --check-local-host (since 2026-11-30) stores the local server before any boot, so
 * a fresh install held a server without an area and refused every app (Merlina, 2026-12-03). The hook now lives in the
 * server's model; this block gives every server stored without a first area the row that hook writes: no root and
 * the unchecked kind until its first probe, under the planted default name. It writes nothing where every server has
 * one, so its down is declared a no-op: a rollback leaves the areas, which the servers need, and the replay adds
 * none. A lane adding a block whose down has steps takes that declaration away and leaves this block undone as it is.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M020_FirstAreaOfEveryServer extends HohenheimMigration {

    /** The storage areas' shared kind, as its model id stands when this migration was written. */
    private static final String STORAGE_AREA = "hohenheim:storage_area";

    /** The kind of an area no probe has read yet, as its id stands when this migration was written. */
    private static final String UNCHECKED = "hohenheim:unchecked";

    /** The planting key of a first area's default name, as it stands when this migration was written. */
    private static final String FIRST_AREA_KEY = "first";

    public M020_FirstAreaOfEveryServer() {
        super("2026_12_04_000001", "first_area_of_every_server");
        noOpDown("the block only gives a server without a first storage area one; the areas stay, and a replay finds"
            + " every server with its own and writes nothing");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // First areas (2026-12-04).
        builder.data("every server stored without a first storage area gets one", "1",
            M020_FirstAreaOfEveryServer::firstAreas);
    }

    /** A first area, unprobed, for each server that holds none; the areas' generation moves when one was made. */
    private static void firstAreas(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField serverId = IntegerField.builder().name("id").build();
            IntegerField areaId = IntegerField.builder().name("id").build();
            IntegerField hostId = IntegerField.builder().name("host_id").build();
            StringField kind = StringField.builder().name("kind").build();
            BooleanField volumeRoot = BooleanField.builder("volume_root").build();
            StringField plantingKey = StringField.builder().name("planting_key").build();
            DateTimeField createdAt = DateTimeField.builder().name("created_at").build();
            DateTimeField updatedAt = DateTimeField.builder().name("updated_at").build();
            FrozenModel servers = new FrozenModel("servers", serverId);
            FrozenModel areas = new FrozenModel("storage_areas", areaId, hostId, kind, volumeRoot, plantingKey,
                createdAt, updatedAt);
            Set<Integer> held = new HashSet<>();
            for (Row area : areas.find().where(volumeRoot.eq(true)).all()) {
                held.add(area.get(hostId));
            }
            Instant now = Now.instant();
            boolean made = false;
            for (Row server : servers.find().all()) {
                if (held.contains(server.get(serverId))) {
                    continue;
                }
                Row area = areas.createEmptyRow();
                area.set(hostId, server.get(serverId));
                area.set(kind, UNCHECKED);
                area.set(volumeRoot, true);
                area.set(plantingKey, FIRST_AREA_KEY);
                area.set(createdAt, now);
                area.set(updatedAt, now);
                areas.insert(area);
                made = true;
            }
            if (made) {
                // A raw write of a tracked kind: a linked master reads the new areas at this generation.
                datasource.trackGeneration(STORAGE_AREA);
            }
        });
    }

    /** Runs no step: the declared no-op (see the constructor). */
    @Override
    public void down(@NonNull MigrationBuilder builder) {
    }
}
