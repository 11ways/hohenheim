package be.elevenways.hohenheim.server.recovery;

import be.elevenways.hohenheim.model.ControllerIdentityModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.setting.DryFileSource;
import be.elevenways.zenit.server.setting.DrySettingsWriter;
import be.elevenways.zenit.server.setting.PrivateNetworkBoot;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * This server's settings files, kept in its database so its recovery archive holds them, and put back with it on
 * another machine: without them a server put back keeps too few backups, makes no archive and reaches no storage at a
 * private address.
 *
 * AIDEV-NOTE: a settings file is read before any database, so the restore writes it and no later start does. What names
 * the machine itself ({@link #MACHINE}) stays as its own install wrote it. On the server's own machine, at the way back
 * from an update, its files are left alone: they are newer than any archive.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class KeptSettings {

    private static final String LOCAL = ServerZenitRuntime.LOCAL_SETTINGS_FILE;

    /** The files kept: every setting, and what this host's start lets reach a private address. */
    private static final List<String> FILES = List.of(LOCAL, PrivateNetworkBoot.FILE);

    /** What is the machine's own: where its listeners stand, its database, its folders and what its install was for. */
    private static final List<String> MACHINE = List.of("network.port", "network.bind_address", "database",
        "hohenheim.roles", "hohenheim.proxy.http_socket_path", "hohenheim.dns.bind_address",
        "hohenheim.storage.data_path", "hohenheim.database.backup_path", "hohenheim.logging.access_path",
        "hohenheim.logging.domain_misses_path");

    /** The folders a person chose, which another machine may have too: kept where they are there. */
    private static final List<String> FOLDERS = List.of("hohenheim.storage.volume_root",
        "hohenheim.files.site_files_directory", "hohenheim.backup.snapshot_path", "hohenheim.backup.staging_path");

    private KeptSettings() {
    }

    /** Keeps the files as they are now: what each recovery archive does before it reads the database. */
    public static void keep() throws IOException {
        Map<String, Object> files = new LinkedHashMap<>();
        for (String name : FILES) {
            Path file = ServerZenitRuntime.settingsFile(name);
            if (Files.isRegularFile(file)) {
                files.put(name, Files.readString(file));
            }
        }
        int identity = ControllerIdentity.recordId();
        String now = Json.stringify(files);
        ControllerIdentityModel identities = Models.get(ControllerIdentityModel.class);
        Row row = identities.find().noCache().where(ControllerIdentityModel.ID.eq(identity)).first();
        if (row != null && !now.equals(row.get(ControllerIdentityModel.KEPT_SETTINGS))) {
            identities.find().where(ControllerIdentityModel.ID.eq(identity))
                .assign(ControllerIdentityModel.KEPT_SETTINGS, now).updateAll();
        }
    }

    /**
     * Writes the files the database just put back here holds, once its restore is done; a file this machine had is kept
     * beside it.
     *
     * @param keyring the keyring that came with it
     * @param told    told what was done, a line at a time
     */
    public static void putBack(@NonNull Path keyring, @NonNull Consumer<String> told) {
        Map<?, ?> files;
        try {
            files = read(keyring);
        } catch (RuntimeException unread) {
            // Never its message: a parser's quotes what it read.
            Blast.log("RECOVERY: the settings in the archive could not be read -", unread.getClass().getName());
            files = Map.of();
        }
        if (files.isEmpty()) {
            told.accept("The archive holds no settings of the old server that can be read (one made by an older version"
                + " holds none): set them again in the panel under Settings, first of all under Backups, where too low a number of backups to"
                + " keep removes the older ones in the first night.");
            return;
        }
        for (String name : FILES) {
            if (files.get(name) instanceof String text) {
                try {
                    write(name, text, told);
                } catch (IOException | RuntimeException failed) {
                    told.accept("The settings in " + name + " could not be put back: " + failed.getMessage()
                        + ". Set them again in the panel under Settings.");
                }
            }
        }
    }

    private static @NonNull Map<?, ?> read(@NonNull Path keyring) {
        EncryptionKeyring before = FieldEncryption.requireKeyring();
        SqlDatasource restored = HohenheimDatabase.resolution().create();
        try {
            FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(keyring));
            Row row = Models.get(ControllerIdentityModel.class).find().on(restored).noCache().first();
            String kept = row == null ? null : row.get(ControllerIdentityModel.KEPT_SETTINGS);
            return kept != null && new Dry().parseJsonTree(kept) instanceof Map<?, ?> files ? files : Map.of();
        } finally {
            FieldEncryption.installKeyring(before);
            restored.close();
        }
    }

    private static void write(@NonNull String name, @NonNull String text, @NonNull Consumer<String> told)
            throws IOException {
        Path file = ServerZenitRuntime.settingsFile(name);
        Files.createDirectories(file.getParent());
        boolean had = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
        Map<String, Object> here = had ? new DryFileSource(file).snapshot() : Map.of();
        Path before = file.resolveSibling(file.getFileName() + ".before-restore");
        if (had) {
            Files.copy(file, before, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        }
        List<String> left = new ArrayList<>();
        // Made whole beside it, then put in its place at once: a start never meets half a file.
        try (AtomicFiles.Staged staged = AtomicFiles.stage(file)) {
            Path whole = staged.path();
            Files.setPosixFilePermissions(whole, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(whole, text);
            if (LOCAL.equals(name)) {
                DrySettingsWriter own = new DrySettingsWriter(whole);
                for (String path : MACHINE) {
                    if (had || path.equals("database")) {
                        own.setPath(path, valueAt(here, path));
                    }
                }
                Map<String, Object> there = new DryFileSource(whole).snapshot();
                for (String path : FOLDERS) {
                    Object folder = valueAt(there, path);
                    if (folder == null || !Files.isDirectory(Path.of(String.valueOf(folder)))) {
                        own.setPath(path, valueAt(here, path));
                        if (folder != null) {
                            left.add(String.valueOf(folder));
                        }
                    }
                }
                try {
                    own.persist();
                } finally {
                    Files.deleteIfExists(DrySettingsWriter.lockFileOf(whole));
                }
            }
            staged.commit();
        }
        told.accept("Put back " + file + (LOCAL.equals(name) ? ", the old server's settings"
                : ", what on the old server might reach a private address")
            + (had ? "; what stood there is in " + before : "") + "."
            + (LOCAL.equals(name) ? " The panel's port and this machine's folders and roles stay as they were here." : "")
            + (left.isEmpty() ? "" : " Folders of the old server that are not there on this machine: "
                + String.join(", ", left) + "."));
    }

    private static @Nullable Object valueAt(@NonNull Map<String, Object> settings, @NonNull String path) {
        Object at = settings;
        for (String part : path.split("\\.")) {
            at = at instanceof Map<?, ?> level ? level.get(part) : null;
        }
        return at;
    }
}
