package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.upstream.kinds.AddressUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.DeclaredStorage;
import be.elevenways.zenit.server.storage.Storages;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A storage a live site keeps or still reads its own files in refuses to go, on every delete lane, and a site write
 * choosing a storage that is gone is refused "gone", as is one naming a folder or a socket of this machine that no
 * address may reach ({@link HostPlaces}).
 *
 * AIDEV-NOTE: a site names its storage by NAME inside its kind's settings, so no foreign key keeps the name pointing
 * at a record: the delete and every such choice hold the storages' references
 * ({@link BackupTargetModel#serializeReferences}) before they judge, so the two are one step and a site never names a
 * deleted storage. The storage page's delete availability (StorageUsage) refused already; a criteria delete or a tool
 * met nothing. This server's own site files and the storages the settings declare are no records and are never judged.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiteStorageGuards {

    private static volatile boolean installed;

    private SiteStorageGuards() {
    }

    /** Installs the storage and site hooks; idempotent, called at the MODULES boot stage. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        BackupTargetModel.SCHEMA.addBeforeRemoveHook(SiteStorageGuards::refuseWhileSitesKeepFiles);
        SiteModel.SCHEMA.addBeforeValidateHook(SiteStorageGuards::refuseGoneChoice);
        SiteModel.SCHEMA.addBeforeValidateHook(SiteStorageGuards::refuseClosedPlace);
    }

    /** @throws Violations {@code backup_target_sites} naming the storage and how many sites keep files in it */
    private static void refuseWhileSitesKeepFiles(@NonNull RemoveFromDatasource context) {
        BackupTargetModel.serializeReferences();
        Map<String, Long> sites = SiteFiles.sitesByStorage();
        if (sites.isEmpty()) {
            return;
        }
        context.eachDoomedRow(doomed -> {
            String name = String.valueOf((Object) doomed.get(BackupTargetModel.NAME));
            long keeping = sites.getOrDefault(name, 0L);
            if (keeping > 0) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_sites")
                    .withArg("name", name).withArg("sites", HohenheimCounts.of("sites", keeping)));
            }
        });
    }

    /** @throws Violations {@code storage_gone} on the storage setting when the write names a storage that is gone */
    private static void refuseGoneChoice(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !(row.isWritten(SiteModel.SETTINGS) || row.isWritten(SiteModel.UPSTREAM_KIND))) {
            return;
        }
        Row stored = StoredRows.of(Models.get(SiteModel.class), row);
        Set<String> chosen = recordNamesOf(row.afterWrite(SiteModel.UPSTREAM_KIND, stored),
            row.afterWrite(SiteModel.SETTINGS, stored));
        if (stored != null) {
            chosen.removeAll(recordNamesOf(stored.get(SiteModel.UPSTREAM_KIND), stored.get(SiteModel.SETTINGS)));
        }
        String backups = SiteFileBackups.chosenStorageOf(RawValues.map(row.afterWrite(SiteModel.SETTINGS, stored)));
        for (String name : chosen) {
            String field = SiteModel.SETTINGS.getName() + "." + (name.equals(backups)
                ? StaticUpstreamKind.BACKUP_STORAGE : StaticUpstreamKind.STORAGE).getName();
            BackupTargetModel.requireChosen(BackupTargetModel.NAME.eq(name),
                () -> Violations.ofField(field, name, HohenheimMicrocopy.VIOLATIONS.of("storage_gone")));
            // A storage keeping no files (a Borg repository) holds no site's files: by the kind's fact.
            Row storage = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
            StorageKindInfo kind = storage == null ? null
                : StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
            if (kind != null && !kind.keepsFiles()) {
                throw Violations.ofField(field, name, HohenheimMicrocopy.VIOLATIONS.of(
                    "storage_keeps_no_files_site_files").withArg("name", name).withArg("kind", kind.getLabel()));
            }
        }
    }

    /**
     * AIDEV-NOTE: only a NEW choice is refused here; a stored one is judged where it is served (the kinds' handlers),
     * so a site with an old closed path can still be changed. A socket with placeholders, or one that is not there yet, is
     * left to the request too.
     *
     * @throws Violations {@code static_folder_closed} or {@code upstream_socket_closed} on the setting
     */
    private static void refuseClosedPlace(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !(row.isWritten(SiteModel.SETTINGS) || row.isWritten(SiteModel.UPSTREAM_KIND))) {
            return;
        }
        Row stored = StoredRows.of(Models.get(SiteModel.class), row);
        Object kind = row.afterWrite(SiteModel.UPSTREAM_KIND, stored);
        Map<String, Object> settings = RawValues.map(row.afterWrite(SiteModel.SETTINGS, stored));
        if (StaticUpstreamKind.ID.toString().equals(kind) && !SiteFiles.servesOwnFiles(settings)) {
            String folder = newlyNamed(StaticUpstreamKind.ROOT_PATH, kind, settings, stored);
            if (folder != null) {
                refuse(StaticUpstreamKind.ROOT_PATH, folder, HostPlaces.folderRefusal(folder));
            }
        } else if (AddressUpstreamKind.ID.toString().equals(kind)) {
            String socket = newlyNamed(AddressUpstreamKind.SOCKET, kind, settings, stored);
            if (socket != null && HostPlaces.isThere(socket)) {
                refuse(AddressUpstreamKind.SOCKET, socket, HostPlaces.socketRefusal(socket));
            }
        }
    }

    /** @return the path the write gives the setting, null for none or the one the site of that kind already had */
    private static @Nullable String newlyNamed(@NonNull StringField setting, @NonNull Object kind,
                                               @NonNull Map<String, Object> settings, @Nullable Row stored) {
        String path = Texts.trimmedOrNull(settings.get(setting.getName()));
        boolean had = stored != null && kind.equals(stored.get(SiteModel.UPSTREAM_KIND))
            && Objects.equals(path, Texts.trimmedOrNull(RawValues.map(stored.get(SiteModel.SETTINGS))
                .get(setting.getName())));
        return had ? null : path;
    }

    private static void refuse(@NonNull StringField setting, @NonNull String path, @Nullable Microcopy refusal) {
        if (refusal != null) {
            throw Violations.ofField(SiteModel.SETTINGS.getName() + "." + setting.getName(), path, refusal);
        }
    }

    /**
     * @return the storage records a site of this kind and these settings keeps or reads its own files in, by name:
     *         what a storage delete counts (SiteFiles.sitesByStorage), less what no record backs
     */
    private static @NonNull Set<String> recordNamesOf(@Nullable Object kind, @Nullable Object settings) {
        Set<String> names = new LinkedHashSet<>();
        Map<String, Object> values = RawValues.map(settings);
        if (!StaticUpstreamKind.ID.toString().equals(kind) || !SiteFiles.servesOwnFiles(values)) {
            return names;
        }
        names.addAll(SiteFiles.readStorageNamesOf(values));
        String backups = SiteFileBackups.chosenStorageOf(values);
        if (backups != null) {
            names.add(backups);
        }
        names.remove(SiteFiles.STORAGE);
        for (DeclaredStorage declared : Storages.inSettings()) {
            names.remove(declared.name());
        }
        return names;
    }
}
