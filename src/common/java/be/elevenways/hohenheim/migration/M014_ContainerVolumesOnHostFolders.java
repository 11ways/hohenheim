package be.elevenways.hohenheim.migration;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.SchemaField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The schema and data changes of the round after M013, which is published, so every later need of the round goes into
 * this one file.
 *
 * AIDEV-NOTE: PUBLISHED: daystrom applied it on 2026-12-01 (pinned in migration-pins.txt), so it is frozen; a schema
 * change goes into the open M015. down() undoes its blocks in the reverse order. Personal dev namespaces (lane
 * bundle-split): a person's dev
 * handle and the dev-namespace site it names (dev_handles, one row per account, each handle taken once); down drops
 * it, and the namespace sites it made stay as ordinary dev-namespace sites. Container volumes on Hohenheim folders
 * (lane hh-k, 2026-12-01): a plain container template declares its volumes as instance_template_volumes rows, as a
 * workspace's and an application's templates do, so every container template's {@code settings.volumes}
 * (NamedVolumeSettings) becomes one row per volume (no size limit, not exclusive) and leaves the settings. An app keeps
 * its own key until its move carries the named volumes' files (ContainerVolumeMoves): its data is on the daemon, which
 * no migration reaches. Down writes every container template's rows back into its settings and drops them; a size
 * limit or an exclusive mark set on one since is lost.
 * Folders overwritten in place (lane hh-k, 2026-12-01): a volume and a template's volume say whether their files are
 * overwritten in place, no copy-on-write ({@code in_place}, false for every existing row: their folders were made
 * copy-on-write). Down drops the column; a mark set since is lost, its folders keep the attribute.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M014_ContainerVolumesOnHostFolders extends HohenheimMigration {

    /** The plain container kind's identifier, as it stands when this migration was written. */
    private static final String CONTAINER_KIND = "hohenheim:docker_container";

    public M014_ContainerVolumesOnHostFolders() {
        super("2026_12_01_000001", "container_volumes_on_host_folders");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Personal dev namespaces (lane bundle-split): each person's handle and his namespace site.
        builder.createTable("dev_handles", table -> {
            table.id();
            table.addColumn("account_id", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("handle", ColumnType.STRING, column -> column.nullable(false).maxLength(63));
            table.addColumn("site_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.timestamps();
            table.unique("dev_handles_account_id_unique", List.of("account_id"));
            table.unique("dev_handles_handle_unique", List.of("handle"));
        });
        // Container volumes on Hohenheim folders: a container template's named volumes become its volume rows.
        builder.data("give every container template its named volumes as volume rows", "1",
            M014_ContainerVolumesOnHostFolders::toRows);
        // Folders overwritten in place: a volume's and a template volume's mark.
        builder.alterTable("instance_volumes", table -> table.addColumn("in_place", ColumnType.BOOLEAN,
            column -> column.nullable(true).defaultValue(false)));
        builder.alterTable("instance_template_volumes", table -> table.addColumn("in_place", ColumnType.BOOLEAN,
            column -> column.nullable(true).defaultValue(false)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Folders overwritten in place: the marks go.
        builder.alterTable("instance_template_volumes", table -> table.dropColumn("in_place"));
        builder.alterTable("instance_volumes", table -> table.dropColumn("in_place"));
        // Container volumes on Hohenheim folders: a container template's volume rows go back into its settings.
        builder.data("give every container template its volume rows back as named volumes", "1",
            M014_ContainerVolumesOnHostFolders::toSettings);
        // Personal dev namespaces (lane bundle-split).
        builder.dropTable("dev_handles");
    }

    private static void toRows(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Tables tables = new Tables();
            for (Row template : tables.containerTemplates()) {
                Map<String, Object> settings = RawValues.storedMapCopy(template.get(tables.settings));
                Map<String, String> declared = NamedVolumeSettings.of(settings);
                if (settings == null || !settings.containsKey(NamedVolumeSettings.KEY)) {
                    continue;
                }
                int templateId = template.get(tables.templateId);
                Set<String> held = new HashSet<>();
                for (Row volume : tables.volumesOf(templateId)) {
                    held.add(volume.get(tables.name));
                }
                for (Map.Entry<String, String> volume : declared.entrySet()) {
                    if (held.contains(volume.getKey())) {
                        continue;
                    }
                    Row row = tables.volumes.createEmptyRow();
                    row.set(tables.ofTemplate, templateId);
                    row.set(tables.name, volume.getKey());
                    row.set(tables.containerPath, volume.getValue());
                    row.set(tables.exclusive, false);
                    tables.volumes.insert(row);
                }
                tables.write(templateId, NamedVolumeSettings.without(settings));
            }
        });
    }

    private static void toSettings(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Tables tables = new Tables();
            for (Row template : tables.containerTemplates()) {
                int templateId = template.get(tables.templateId);
                List<Row> rows = tables.volumesOf(templateId);
                if (rows.isEmpty()) {
                    continue;
                }
                Map<String, Object> volumes = new LinkedHashMap<>();
                for (Row volume : rows) {
                    volumes.put(volume.get(tables.name), volume.get(tables.containerPath));
                }
                Map<String, Object> settings = NamedVolumeSettings.without(
                    RawValues.storedMapCopy(template.get(tables.settings)));
                settings.put(NamedVolumeSettings.KEY, volumes);
                tables.write(templateId, settings);
                tables.volumes.find().where(tables.ofTemplate.eq(templateId)).delete();
            }
        });
    }

    /** The template tables at this schema point. */
    private static final class Tables {
        final IntegerField templateId = IntegerField.builder().name("id").build();
        final StringField kind = StringField.builder().name("kind").build();
        final SchemaField settings = SchemaField.builder("settings").nullable(true).build();
        final FrozenModel templates = new FrozenModel("instance_templates", this.templateId, this.kind,
            this.settings);

        final IntegerField volumeId = IntegerField.builder().name("id").build();
        final IntegerField ofTemplate = IntegerField.builder().name("template_id").build();
        final StringField name = StringField.builder().name("name").build();
        final StringField containerPath = StringField.builder().name("container_path").build();
        final BooleanField exclusive = BooleanField.builder("exclusive").build();
        final FrozenModel volumes = new FrozenModel("instance_template_volumes", this.volumeId, this.ofTemplate,
            this.name, this.containerPath, this.exclusive);

        @NonNull List<Row> containerTemplates() {
            return this.templates.find().where(this.kind.eq(CONTAINER_KIND)).orderBy(this.templateId, SortOrder.ASC)
                .all();
        }

        @NonNull List<Row> volumesOf(int template) {
            return this.volumes.find().where(this.ofTemplate.eq(template)).orderBy(this.volumeId, SortOrder.ASC)
                .all();
        }

        void write(int template, @NonNull Map<String, Object> written) {
            Row row = this.templates.createEmptyRow();
            row.set(this.templateId, template);
            row.set(this.settings, written);
            this.templates.updateExisting(row);
        }
    }
}
