package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.zenit.common.orm.activity.ZenitActivityAction;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.HistoryFacts;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.secret.RevealableSecret;
import be.elevenways.zenit.common.secret.SecretDisclosure;
import be.elevenways.zenit.common.secret.SecretGate;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The stored secrets Hohenheim's pages reveal on request, through core's {@link RevealableSecret}: a page renders the
 * reference ({@code pl-secret-reveal}), never the value.
 *
 * AIDEV-NOTE: the database password's gate is the operator OR the {@code credentials} capability on that database,
 * the one delegated door ({@link ManageDatabaseCredentialsPage}); never {@link DatabaseConnectionCard#passwordReadableBy},
 * which judges the admin Restore tab's record gate alone and opens for any reader of the record: a reveal request
 * passes no panel admission, so that gate would admit a view-only tenant. The webhook secret is the operator's alone,
 * as the Deploys tab that offers it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class HohenheimSecrets {

    /** A managed database's password. */
    public static final RevealableSecret DATABASE_PASSWORD = RevealableSecret.onModel(
            HohenheimIds.id("database_password"), DatabaseModel.MODEL_ID, DatabaseModel.DB_PASSWORD.getName())
        .gate(SecretGate.permission(HohenheimPanel.ACCESS)
            .or(SecretGate.capability(HohenheimCapabilities.CREDENTIALS)))
        .declare();

    /** The push webhook secret of an instance carrying a git source, a key of its settings map. */
    public static final RevealableSecret WEBHOOK_SECRET = RevealableSecret.onModel(
            HohenheimIds.id("webhook_secret"), InstanceModel.MODEL_ID, "settings." + GitSourceSchema.WEBHOOK_SECRET)
        .gate(SecretGate.permission(HohenheimPanel.ACCESS))
        .value(instance -> ApplicationReleases.storedSettings(instance).get(GitSourceSchema.WEBHOOK_SECRET))
        .declare();

    /**
     * A Borg storage's passphrase (board FO144 3b), the operator's alone; a reveal marks it shown (BorgSheet), which
     * ends the storage's attention item. No tool reveals it.
     *
     * AIDEV-NOTE: a source of its own rather than {@code onModel}: the storages' record source is registered only
     * where the instances role draws their panel entry (AdminSources), and a model declaration without it refuses the
     * boot of every other role shape. The gate is the operator's panel permission, as the database password's.
     */
    public static final RevealableSecret BORG_PASSPHRASE = RevealableSecret.source(
        HohenheimIds.id("borg_passphrase"), (access, record, field) -> borgDisclosure(access, record, field,
            BorgStorageKind.PASSPHRASE.getName()));

    /** A Borg storage's repository key, exported at its Save, the operator's alone; no tool reveals it. */
    public static final RevealableSecret BORG_REPOSITORY_KEY = RevealableSecret.source(
        HohenheimIds.id("borg_repository_key"), (access, record, field) -> borgDisclosure(access, record, field,
            BorgStorageKind.REPOSITORY_KEY.getName()));

    static {
        HistoryFacts.permit(BackupTargetModel.MODEL_ID, ZenitActivityAction.SECRET_REVEALED);
    }

    private HohenheimSecrets() {
    }

    /**
     * @param setting the Borg kind's setting the declaration reveals, named {@code settings.<setting>} in a request
     * @return the setting of the storage {@code record} names, for an operator; null for any other reader, field or
     *         storage alike
     */
    private static @Nullable SecretDisclosure borgDisclosure(@NonNull AccessContext access, @NonNull String record,
                                                             @NonNull String field, @NonNull String setting) {
        Integer id;
        try {
            id = Integer.valueOf(record);
        } catch (NumberFormatException notAnId) {
            return null;
        }
        BackupTargetModel storages = Models.get(BackupTargetModel.class);
        Row storage = storages.findById(id);
        if (!("settings." + setting).equals(field) || storage == null
                || !BorgStorageKind.ID.equals(HohenheimStorages.kindOf(storage))
                || !SecretGate.permission(HohenheimPanel.ACCESS).admits(access, storages, id, storage)) {
            return null;
        }
        return SecretDisclosure.onRecord(storages, id, field, BorgSheet.revealed(storage, setting, access));
    }
}
