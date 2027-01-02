package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.activity.ZenitActivityAction;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.setting.ContentLocales;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a person keeps of a Borg storage off both machines: the sheet (board FO144 3b, "Download as a file") and the
 * reveal of its passphrase and key, each recorded on the storage, and whether either was ever shown.
 *
 * AIDEV-NOTE: with Borg's repokey mode the address and the passphrase ALONE open the repository on a machine that
 * never saw it (measured, design BG0 2d); the key is for a damaged repository. So until the passphrase was shown
 * once, by a reveal or by the sheet, the storage stands on the dashboard's Needs attention
 * ({@link #neverShown}): when this server is lost with the passphrase, every backup in it is lost too.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgSheet {

    private BorgSheet() {
    }

    /** Serves the sheet download ({@link HohenheimEndpoints#BORG_SHEET_DOWNLOAD}). */
    public static void init() {
        HohenheimEndpoints.BORG_SHEET_DOWNLOAD.setHandler(conduit -> {
            Integer id = conduit.getParameter(HohenheimEndpoints.BACKUP_TARGET_ID);
            Row storage = id == null ? null : Models.get(BackupTargetModel.class).findById(id);
            if (storage == null || !BorgStorageKind.ID.equals(HohenheimStorages.kindOf(storage))
                    || RawValues.map(storage.get(BackupTargetModel.REPOSITORY)).isEmpty()) {
                return HandlerSupport.redirect(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS));
            }
            String sheet = sheetOf(storage, AccessContext.of(conduit));
            // The sheet shows both secrets: each is recorded as revealed, under the field it is stored in.
            for (String setting : List.of(BorgStorageKind.PASSPHRASE.getName(),
                    BorgStorageKind.REPOSITORY_KEY.getName())) {
                History.event(Models.get(BackupTargetModel.class), id, Change.fact(
                    ZenitActivityAction.SECRET_REVEALED, Map.of(ZenitActivityAction.FIELD_KEY, "settings." + setting)));
            }
            shown(storage, AccessContext.of(conduit));
            HandlerSupport.download(conduit, "text/plain; charset=utf-8",
                "borg-" + fileNameOf(String.valueOf((Object) storage.get(BackupTargetModel.NAME))) + ".txt",
                sheet.getBytes(StandardCharsets.UTF_8));
            return null;
        });
    }

    /** @return the sheet's text in the reader's words: everything that opens the repository without Hohenheim */
    public static @NonNull String sheetOf(@NonNull Row storage, @NonNull AccessContext reader) {
        return reader.text(wordsOf(storage)) + "\n";
    }

    /** @return {@link #sheetOf} for an offline command, which has no reader: in this installation's own language */
    public static @NonNull String sheetOffline(@NonNull Row storage) {
        return ContentLocales.forSender(wordsOf(storage), null) + "\n";
    }

    /** @return the private key this Hohenheim signs in to the repository's server with, as its file holds it */
    public static @NonNull String signInKeyOf(@NonNull Row storage) {
        return Objects.requireNonNull(BorgStorageKind.textOf(HohenheimStorages.readableSettings(storage)
            .get(BorgStorageKind.PRIVATE_KEY.getName())), "a Borg storage is saved with its key");
    }

    private static @NonNull Microcopy wordsOf(@NonNull Row storage) {
        Map<String, Object> settings = HohenheimStorages.readableSettings(storage);
        BorgAddress address = BorgStorageKind.addressOf(settings);
        String hostKey = BorgStorageKind.textOf(settings.get(BorgStorageKind.HOST_KEY.getName()));
        Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
        return HohenheimMicrocopy.BACKUP_TARGET.of("borg_sheet")
            .withArg("name", String.valueOf((Object) storage.get(BackupTargetModel.NAME)))
            .withArg("at", Now.instant())
            .withArg("address", address.spelled())
            .withArg("host_key", hostKey == null ? "" : hostKey)
            .withArg("fingerprint", hostKey == null ? "" : BorgRepository.fingerprintOf(hostKey))
            .withArg("known_host", hostKey == null ? "" : knownHostOf(address, hostKey))
            .withArg("id", String.valueOf(repository.get(BorgRepository.ID)))
            .withArg("passphrase", String.valueOf(BorgStorageKind.textOf(
                settings.get(BorgStorageKind.PASSPHRASE.getName()))))
            .withArg("key", Objects.requireNonNullElse(BorgStorageKind.textOf(
                settings.get(BorgStorageKind.REPOSITORY_KEY.getName())), "").strip());
    }

    /**
     * The value a reveal of one of the storage's secrets answers: the reveal declaration asks it only once its gate
     * admitted the reader (HohenheimSecrets).
     *
     * AIDEV-NOTE: only the passphrase's own reveal marks it shown: the repository key alone does not open the
     * repository, so its reveal leaves the attention item and the recovery archive's refusal standing.
     *
     * @param setting the kind's setting revealed
     * @param reader  who is shown it
     */
    public static @Nullable Object revealed(@NonNull Row storage, @NonNull String setting,
                                            @NonNull AccessContext reader) {
        Object value = BorgStorageKind.textOf(HohenheimStorages.readableSettings(storage).get(setting));
        if (value != null && BorgStorageKind.PASSPHRASE.getName().equals(setting)) {
            shown(storage, reader);
        }
        return value;
    }

    /** @return whether the storage's passphrase was never shown, by a reveal or the sheet, since it was saved */
    public static boolean neverShown(@NonNull Row storage) {
        Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
        return !repository.isEmpty() && repository.get(BorgRepository.SHOWN_AT) == null;
    }

    /**
     * Marks the storage's passphrase shown to the reader: the first showing is what the attention item waits for,
     * the last is what the storage's page names.
     */
    private static void shown(@NonNull Row storage, @NonNull AccessContext reader) {
        String at = Now.instant().toString();
        String by = reader.principal().reference().key();
        BorgBackups.updateRepository(storage.get(BackupTargetModel.ID), held -> {
            held.putIfAbsent(BorgRepository.SHOWN_AT, at);
            held.put(BorgRepository.LAST_SHOWN_AT, at);
            held.put(BorgRepository.LAST_SHOWN_BY, by);
        });
    }

    /** @return the server's key as a line of OpenSSH's known_hosts, so a person's ssh trusts it without asking */
    static @NonNull String knownHostOf(@NonNull BorgAddress address, @NonNull String hostKey) {
        String host = address.port() == 22 ? address.host() : "[" + address.host() + "]:" + address.port();
        return host + " " + HostKeys.keyLineOf(hostKey);
    }

    /** @return the storage's name as a file name: letters, digits and dashes */
    private static @NonNull String fileNameOf(@NonNull String name) {
        String file = SlugText.slugify(name);
        return file.isEmpty() ? "repository" : file;
    }
}
