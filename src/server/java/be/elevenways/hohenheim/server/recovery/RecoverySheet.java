package be.elevenways.hohenheim.server.recovery;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.backup.RecoverySheetView;
import be.elevenways.hohenheim.backup.RecoverySheetView.Fact;
import be.elevenways.hohenheim.backup.RecoverySheetView.Secret;
import be.elevenways.hohenheim.backup.RecoverySheetView.Step;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cms.HohenheimSecrets;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.orm.activity.ZenitActivityAction;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.server.peer.KeptRecords;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageOwner;
import be.elevenways.zenit.storage.s3.server.S3StorageKind;
import be.elevenways.zenit.storage.sftp.server.SftpStorageKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * What a person keeps outside a server to bring it back once it is gone: where its storage is, its keys, its newest
 * recovery archive and each step with its commands. The page draws it ({@link #view}), the download is the same as one
 * file ({@link #text}), and until somebody says they kept it the dashboard asks for it.
 *
 * AIDEV-NOTE: a linked server's sheet at its master is drawn from what the master remembers of it, so it is there when
 * that server is not; the storage's keys are not on it, as a server tells its secrets to no other
 * (docs/cluster.md, "What the master remembers"). They are on the sheet its own page gives.
 *
 * AIDEV-NOTE: what was kept is no longer right once the storage's place or one of its keys is another, a server's record
 * it follows included, or its archives begin or cease to ask a passphrase. So what was kept is compared with what the
 * sheet says now ({@link #digestOf}), and no writer of a storage has to know of it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class RecoverySheet {

    /** Where the sheet has the archive put, which the user hohenheim can read. */
    private static final String FETCHED = "/opt/hohenheim/tmp/recovery.zrec";

    /** What ends each way of fetching it: every offline command reads it as the user hohenheim. */
    private static final String HIS = "chown hohenheim: " + FETCHED;

    /**
     * The settings that say where a storage is, by its kind. Read one by one, as a storage's own facts
     * (StorageKinds.facts) are refused without its key, which a remembered one lacks.
     */
    private static final Map<Identifier, List<Field<?, ?>>> PLACES = Map.of(
        S3StorageKind.ID, List.of(S3StorageKind.ADDRESS, S3StorageKind.REGION, S3StorageKind.BUCKET,
            S3StorageKind.PREFIX, S3StorageKind.ACCESS_KEY),
        SftpStorageKind.ID, List.of(SftpStorageKind.HOST, SftpStorageKind.PORT, SftpStorageKind.FOLDER,
            SftpStorageKind.USER, SftpStorageKind.HOST_KEY),
        LocalFolderStorageKind.ID, List.of(LocalFolderStorageKind.FOLDER),
        BorgStorageKind.ID, List.of(BorgStorageKind.ADDRESS, BorgStorageKind.HOST_KEY));

    /** What a shell takes as it stands. */
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_@%+=:,./-]+");

    private RecoverySheet() {
    }

    /** Serves the sheet as one file ({@link HohenheimEndpoints#RECOVERY_SHEET_DOWNLOAD}), each key recorded as shown. */
    public static void init() {
        HohenheimEndpoints.RECOVERY_SHEET_DOWNLOAD.setHandler(conduit -> {
            Row storage = ownStorage();
            if (storage == null) {
                return HandlerSupport.redirect(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS));
            }
            AccessContext reader = AccessContext.of(conduit);
            String sheet = text(storage, reader);
            int id = storage.get(BackupTargetModel.ID);
            for (Field<?, ?> field : keysOf(storage).keySet()) {
                History.event(Models.get(BackupTargetModel.class), id, Change.fact(ZenitActivityAction.SECRET_REVEALED,
                    Map.of(ZenitActivityAction.FIELD_KEY, "settings." + field.getName())));
                if (BorgBackups.isBorg(storage)) {
                    BorgSheet.revealed(storage, field.getName(), reader);
                }
            }
            HandlerSupport.download(conduit, "text/plain; charset=utf-8", "recovery-"
                + Objects.requireNonNullElse(blankToNull(SlugText.slugify(LinkedServers.ownName())), "server") + ".txt",
                sheet.getBytes(StandardCharsets.UTF_8));
            return null;
        });
    }

    /** @return the storage this server sends its recovery archive to, null when none is chosen */
    public static @Nullable Row ownStorage() {
        String name = ControlPlaneBackups.configuredDestinationName();
        return name == null ? null : Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq(name)).first();
    }

    /** @return whether somebody is to be asked to keep this server's sheet: it has an archive, and nobody kept it yet */
    public static boolean owed() {
        Row storage = ownStorage();
        return storage != null && storage.get(BackupTargetModel.RECOVERY_KEY) != null
            && !keptAsIs(storage);
    }

    /** @return whether somebody keeps the sheet as it is now */
    private static boolean keptAsIs(@NonNull Row storage) {
        return storage.get(BackupTargetModel.SHEET_KEPT_AT) != null
            && digestOf(storage).equals(storage.get(BackupTargetModel.SHEET_KEPT_OF));
    }

    /** @return a digest of what the sheet says but for the newest archive's name, which changes every night */
    private static @NonNull String digestOf(@NonNull Row storage) {
        return SecureTokens.sha256Hex(String.join("\n", String.valueOf(fetch(storage, "control-plane/newest")
            .commands()), String.join("\n", keysOf(storage).values()),
            String.valueOf((Object) storage.get(BackupTargetModel.RECOVERY_SEALED))));
    }

    /** Notes that the reader keeps the storage's sheet as it is now. */
    public static void kept(@NonNull Row storage, @NonNull AccessContext reader) {
        Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(storage.get(BackupTargetModel.ID)))
            .assign(BackupTargetModel.SHEET_KEPT_AT, Now.instant())
            .assign(BackupTargetModel.SHEET_KEPT_BY, reader.principal().reference().key())
            .assign(BackupTargetModel.SHEET_KEPT_OF, digestOf(storage)).updateAll();
    }

    /** The newest archive's storage among those a linked server has, as this one remembers them. */
    private static @Nullable Row rememberedStorage(@NonNull KeptRow server) {
        Row newest = null;
        for (KeptRow storage : KeptRecords.of(server).of(Models.get(BackupTargetModel.class))) {
            Instant made = storage.get(BackupTargetModel.RECOVERY_MADE_AT);
            if (made != null && (newest == null || made.isAfter(newest.get(BackupTargetModel.RECOVERY_MADE_AT)))) {
                newest = storage;
            }
        }
        return newest;
    }

    // -- the page -----------------------------------------------------------------------------------------------------

    /**
     * @param server this server's own record, or the remembered record of a linked server's own machine
     * @param name   the server as the reader knows it
     */
    public static @NonNull RecoverySheetView view(@NonNull Row server, @NonNull String name,
                                                  @NonNull AccessContext reader) {
        boolean own = !(server instanceof KeptRow);
        Row storage = server instanceof KeptRow held ? rememberedStorage(held) : ownStorage();
        List<Microcopy> warnings = new ArrayList<>();
        if (storage == null) {
            warnings.add(words(own ? "no_storage" : "no_archive_there").withArg("name", name));
            return new RecoverySheetView(warnings, List.of(), List.of(), null, List.of(), null, null);
        }
        warnings.addAll(warningsOf(storage, name));
        List<Secret> secrets = new ArrayList<>();
        if (own) {
            int id = storage.get(BackupTargetModel.ID);
            for (Field<?, ?> field : keysOf(storage).keySet()) {
                secrets.add(new Secret(FieldLabels.labelFor(field), HohenheimSecrets.storageKey(storage, field.getName())
                    .ref(id, "settings." + field.getName())));
            }
        }
        PrincipalRef by = PrincipalRef.fromKey(storage.get(BackupTargetModel.SHEET_KEPT_BY));
        Instant at = storage.get(BackupTargetModel.SHEET_KEPT_AT);
        return new RecoverySheetView(warnings, factsOf(storage), secrets,
            !own ? words("key_elsewhere").withArg("name", name) : secrets.isEmpty() ? words("key_none") : null,
            stepsOf(storage, name, own), own ? HohenheimEndpoints.RECOVERY_SHEET_DOWNLOAD.toUrl(Map.of()) : null,
            !own || at == null || !keptAsIs(storage) ? null : words("kept_by").withArg("at", at).withArg("person",
                by == null ? Microcopy.literal("?") : Microcopy.literal(reader.text(HistoryText.actorName(by, reader)))));
    }

    /** @return this server's whole sheet in the reader's words, the storage's keys in it */
    private static @NonNull String text(@NonNull Row storage, @NonNull AccessContext reader) {
        String name = LinkedServers.ownName();
        StringBuilder sheet = new StringBuilder();
        sheet.append(reader.text(words("text_head").withArg("name", name).withArg("at", Now.instant()))).append("\n\n");
        for (Microcopy warning : warningsOf(storage, name)) {
            sheet.append(reader.text(warning)).append("\n\n");
        }
        for (Fact fact : factsOf(storage)) {
            sheet.append(reader.text(fact.label())).append(": ").append(reader.text(fact.value())).append('\n');
        }
        keysOf(storage).forEach((field, value) -> sheet.append(reader.text(FieldLabels.labelFor(field)))
            .append(value.strip().contains("\n") ? ":\n" : ": ").append(value.strip()).append('\n'));
        int number = 0;
        for (Step step : stepsOf(storage, name, true)) {
            sheet.append('\n').append(++number).append(". ").append(reader.text(step.title())).append('\n')
                .append(reader.text(step.text())).append('\n');
            if (step.commands() != null) {
                // As they are typed, never indented: a line of its own ends what a cat reads.
                sheet.append('\n').append(step.commands()).append("\n\n");
            }
            if (step.after() != null) {
                sheet.append(reader.text(step.after())).append('\n');
            }
        }
        return sheet.toString();
    }

    // -- what both say ------------------------------------------------------------------------------------------------

    private static @NonNull List<Microcopy> warningsOf(@NonNull Row storage, @NonNull String name) {
        List<Microcopy> warnings = new ArrayList<>();
        if (LocalFolderStorageKind.ID.equals(HohenheimStorages.kindOf(storage))) {
            warnings.add(words("same_machine").withArg("name", name));
        }
        if (storage.get(BackupTargetModel.RECOVERY_KEY) == null) {
            warnings.add(words("no_archive_yet").withArg("name", name));
        }
        return warnings;
    }

    private static @NonNull List<Fact> factsOf(@NonNull Row storage) {
        List<Fact> facts = new ArrayList<>();
        facts.add(new Fact(words("fact_storage"), Microcopy.literal(String.valueOf((Object) storage.get(
            BackupTargetModel.NAME)))));
        StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
        if (kind != null) {
            facts.add(new Fact(words("fact_kind"), kind.getLabel()));
        }
        Map<String, Object> settings = settingsOf(storage);
        for (Field<?, ?> field : PLACES.getOrDefault(HohenheimStorages.kindOf(storage), List.of())) {
            String value = text(settings, field);
            if (!value.isEmpty()) {
                facts.add(new Fact(FieldLabels.labelFor(field), Microcopy.literal(value)));
            }
        }
        Instant made = storage.get(BackupTargetModel.RECOVERY_MADE_AT);
        String key = storage.get(BackupTargetModel.RECOVERY_KEY);
        if (key != null && made != null) {
            facts.add(new Fact(words("fact_archive"), Microcopy.literal(key)));
            facts.add(new Fact(words("fact_archive_made"), words("at").withArg("at", made)));
            facts.add(new Fact(words("fact_passphrase"), words(Boolean.TRUE.equals(storage.get(
                BackupTargetModel.RECOVERY_SEALED)) ? "passphrase_asked" : "passphrase_none")));
        }
        return facts;
    }

    /**
     * @return the storage's keys by the setting each is, in its kind's order; a Borg repository's are its passphrase and
     *         its own key, since another machine signs in with a key of its own
     */
    private static @NonNull Map<Field<?, ?>, String> keysOf(@NonNull Row storage) {
        Map<Field<?, ?>, String> keys = new LinkedHashMap<>();
        StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
        if (kind == null) {
            return keys;
        }
        Map<String, Object> settings = settingsOf(storage);
        // What the other way of signing in once asked may still be stored, and opens nothing.
        Field<?, ?> unused = BorgBackups.isBorg(storage) ? BorgStorageKind.PRIVATE_KEY
            : !SftpStorageKind.ID.equals(HohenheimStorages.kindOf(storage)) ? null
            : signsInByKey(settings) ? SftpStorageKind.PASSWORD : SftpStorageKind.PRIVATE_KEY;
        for (Field<?, ?> field : kind.getSchema().getFields().values()) {
            String value = BorgStorageKind.textOf(settings.get(field.getName()));
            if (field.isSecret() && value != null && field != unused) {
                keys.put(field, value);
            }
        }
        return keys;
    }

    private static boolean signsInByKey(@NonNull Map<String, Object> sftp) {
        return SftpStorageKind.SIGN_IN_KEY.equals(text(sftp, SftpStorageKind.SIGN_IN));
    }

    /** @return the value of one of the storage's keys, null for a setting that is none of them */
    public static @Nullable String keyOf(@NonNull Row storage, @NonNull String setting) {
        return keysOf(storage).entrySet().stream().filter(key -> key.getKey().getName().equals(setting))
            .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    /** @return the settings a storage is reached with, those it takes from a server's record among them */
    private static @NonNull Map<String, Object> settingsOf(@NonNull Row storage) {
        Map<String, Object> stored = RawValues.map(storage.get(BackupTargetModel.SETTINGS));
        if (storage instanceof KeptRow && HohenheimStorages.isHostRecordLink(HohenheimStorages.kindOf(storage), stored)) {
            // It names a server's record by that server's own numbers, which are another's here.
            return stored;
        }
        return HohenheimStorages.declarationOf(storage, StorageOwner.OPERATOR).settings();
    }

    private static @NonNull List<Step> stepsOf(@NonNull Row storage, @NonNull String name, boolean own) {
        String archive = storage.get(BackupTargetModel.RECOVERY_KEY);
        if (archive == null) {
            return List.of();
        }
        boolean sealed = Boolean.TRUE.equals(storage.get(BackupTargetModel.RECOVERY_SEALED));
        String panel = own ? blankToNull(Objects.requireNonNullElse(ServerSettings.VALUES.getValue(
            ServerSettings.Network.MAIN_URL), "")) : null;
        List<String> roles = new ArrayList<>();
        for (HohenheimRoles.Role role : HohenheimRoles.Role.values()) {
            if (own && HohenheimRoles.enabled(role)) {
                roles.add(role.token());
            }
        }
        // Whatever keeps folders needs a disk for them: the installer gives a machine without one no folders at all.
        boolean folders = !own || HohenheimRoles.enabled(HohenheimRoles.Role.INSTANCES)
            || HohenheimRoles.enabled(HohenheimRoles.Role.DATABASES);
        String volumes = own ? VolumeBackends.volumeRoot() : "/opt/hohenheim/data/volumes";
        List<String> install = new ArrayList<>(List.of("apt-get install -y unzip" + (folders ? " btrfs-progs" : "")));
        if (folders) {
            install.addAll(List.of("lsblk", "mkfs.btrfs /dev/DISK", "mkdir -p " + word(volumes),
                "echo \"UUID=$(blkid -s UUID -o value /dev/DISK) " + volumes.replace(" ", "\\\\040")
                    + " btrfs defaults,nofail 0 0\" >> /etc/fstab", "mount " + word(volumes)));
        }
        install.addAll(List.of("unzip -p hohenheim-server.jar hohenheim-host/install-host.sh > install-host.sh",
            "bash install-host.sh --jar hohenheim-server.jar --roles "
                + (roles.isEmpty() ? "ROLES" : String.join(",", roles))
                + (folders ? " --volume-root " + word(volumes) : "")));
        List<String> one = new ArrayList<>();
        if (Boolean.TRUE.equals(storage.get(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED))) {
            // A fresh machine reaches no storage at a private address; a whole restore brings that with the settings.
            one.add("echo '{\"storage\":{\"allow_private_networks\":true}}' > /opt/hohenheim/settings/host-network.dry");
        }
        one.addAll(List.of("hohenheim-offline --list-storage-backups --recovery-archive=" + FETCHED,
            "hohenheim-offline --unpack-backup=NAME --recovery-archive=" + FETCHED
                + " --into=/opt/hohenheim/tmp/unpacked"));
        return List.of(
            new Step(words("step_off"), words("step_off_text").withArg("name", name), null, null),
            new Step(words("step_install"), (own ? words("step_install_text").withArg("version",
                    LinkedServers.ownVersion()) : words("step_install_text_remembered")).withArg("name", name)
                    .withArg("disk", folders ? words("step_install_disk") : Microcopy.literal("")),
                String.join("\n", install), folders ? words("step_install_after") : null),
            fetch(storage, archive),
            new Step(words("step_restore"), words(sealed ? "step_restore_sealed" : "step_restore_text"),
                String.join("\n", "systemctl stop hohenheim",
                    "hohenheim-offline --restore-control-plane " + FETCHED, "rm " + FETCHED,
                    "systemctl start hohenheim"),
                panel == null ? null : words("step_restore_panel").withArg("address", panel)),
            new Step(words("step_apps"), words("step_apps_text").withArg("name", name), null, null),
            new Step(words("step_one"), words("step_one_text"), String.join("\n", one),
                words("step_one_after")));
    }

    /** The step that brings the archive from its storage to the new machine, by that kind of storage's own tools. */
    private static @NonNull Step fetch(@NonNull Row storage, @NonNull String archive) {
        Identifier kind = HohenheimStorages.kindOf(storage);
        Map<String, Object> settings = settingsOf(storage);
        String folder = archive.substring(0, archive.lastIndexOf('/') + 1);
        if (S3StorageKind.ID.equals(kind)) {
            String bucket = "storage:" + text(settings, S3StorageKind.BUCKET) + "/"
                + folderOf(text(settings, S3StorageKind.PREFIX));
            boolean inPath = Boolean.TRUE.equals(settings.get(S3StorageKind.PATH_STYLE.getName()));
            String config = String.join("\n", "[storage]", "type = s3", "provider = Other",
                "endpoint = " + text(settings, S3StorageKind.ADDRESS), "region = " + text(settings, S3StorageKind.REGION),
                "force_path_style = " + inPath, "access_key_id = " + text(settings, S3StorageKind.ACCESS_KEY),
                "secret_access_key = $KEY");
            return new Step(words("step_fetch"), words("fetch_s3"), String.join("\n", "apt-get install -y rclone",
                "umask 077", "read -rsp 'Secret key: ' KEY", "cat > /root/recovery.conf <<END", config, "END",
                "rclone --config /root/recovery.conf lsf " + word(bucket + folder),
                "rclone --config /root/recovery.conf copyto " + word(bucket + archive) + " " + FETCHED,
                "rm /root/recovery.conf", HIS), words("fetch_newest"));
        }
        if (SftpStorageKind.ID.equals(kind) && !text(settings, SftpStorageKind.HOST).isEmpty()) {
            boolean key = signsInByKey(settings);
            String port = text(settings, SftpStorageKind.PORT);
            String way = "sftp" + (key ? " -i /root/recovery.key" : "") + (port.isEmpty() ? "" : " -P " + port) + " ";
            String at = text(settings, SftpStorageKind.USER) + "@" + text(settings, SftpStorageKind.HOST);
            String place = folderOf(text(settings, SftpStorageKind.FOLDER));
            List<String> commands = new ArrayList<>();
            // sftp asks about the kind of key it likes best, which may be another than the one on the sheet.
            commands.add("ssh-keyscan" + (port.isEmpty() ? "" : " -p " + port) + " " + word(text(settings,
                SftpStorageKind.HOST)) + " 2>/dev/null | ssh-keygen -lf -");
            if (key) {
                commands.addAll(List.of("umask 077", "cat > /root/recovery.key"));
            }
            // Never sftp's own batch (-b): it refuses a server whose key nobody confirmed yet, and asks no password.
            // Nor "sftp host:path": that one cuts a path at its spaces, however the shell was given it.
            for (String line : List.of("ls -1 " + word(place + folder), "get " + word(place + archive) + " " + FETCHED)) {
                commands.add("echo " + HostShell.quote(line) + " | " + way + word(at));
            }
            if (key) {
                commands.add("rm /root/recovery.key");
            }
            commands.add(HIS);
            return new Step(words("step_fetch"), words(key ? "fetch_sftp_key" : "fetch_sftp_password"),
                String.join("\n", commands), words("fetch_newest"));
        }
        if (LocalFolderStorageKind.ID.equals(kind)) {
            String place = folderOf(text(settings, LocalFolderStorageKind.FOLDER));
            return new Step(words("step_fetch"), words("fetch_folder"), String.join("\n",
                "ls " + word(place + folder), "cp " + word(place + archive) + " " + FETCHED, HIS),
                words("fetch_newest"));
        }
        if (BorgStorageKind.ID.equals(kind)) {
            String address = text(settings, BorgStorageKind.ADDRESS);
            // Borg keeps the key in the repository itself but for one in keyfile mode, which the key must be given for.
            boolean keyFile = String.valueOf(RawValues.map(storage.get(BackupTargetModel.REPOSITORY))
                .get(BorgRepository.MODE)).startsWith("keyfile");
            return new Step(words("step_fetch"), words(keyFile ? "fetch_borg_key" : "fetch_borg"), String.join("\n",
                "apt-get install -y borgbackup", "ssh-keygen -q -t ed25519 -N '' -f /root/.ssh/id_ed25519",
                "cat /root/.ssh/id_ed25519.pub",
                "borg list --short --glob-archives 'hohenheim-*-recovery-*' " + word(address),
                "borg extract --stdout " + word(address + "::" + archive) + " > " + FETCHED, HIS),
                words("fetch_newest"));
        }
        return new Step(words("step_fetch"), words("fetch_other").withArg("file", FETCHED), null, words("fetch_newest"));
    }

    private static @NonNull String text(@NonNull Map<String, Object> settings, @NonNull Field<?, ?> field) {
        Object value = settings.get(field.getName());
        return value == null ? "" : String.valueOf(value).strip();
    }

    /** @return a folder as a path its files follow: with one slash at its end, empty for none */
    private static @NonNull String folderOf(@NonNull String folder) {
        String stripped = folder.replaceAll("/+$", "");
        return stripped.isEmpty() ? folder.isEmpty() ? "" : "/" : stripped + "/";
    }

    /** @return the text as one word of a shell line; a folder's name may hold anything */
    private static @NonNull String word(@NonNull String text) {
        return PLAIN.matcher(text).matches() ? text : HostShell.quote(text);
    }

    private static @Nullable String blankToNull(@NonNull String text) {
        return text.isBlank() ? null : text;
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.RECOVERY_SHEET.of(key);
    }
}
