package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The archive format's honesty, file-level and daemon-free: an encrypted round trip
 * (settings, control-plane profile and payload), the VERSION contract in both
 * directions (an older manifest reads, a newer one is refused), then every refusal
 * lane -- a flipped ciphertext byte (GCM), a flipped payload checksum (manifest pin),
 * and a foreign keyring. Every refusal must happen inside openVerified, which is what
 * runs BEFORE any live state changes. {@link BackupCipher}'s byte format is pinned here
 * against the JDK AES/GCM it was written with until 2026-11-23.
 */
class BackupArchiveTest {

    @TempDir
    Path tmp;

    /** @return a manifest naming no payload of its own, for an archive whose payloads its test adds */
    static BackupManifest withoutVolumes() {
        BackupManifest base = new BackupArchiveTest().manifest("0".repeat(64), 0);
        return new BackupManifest(base.version(), base.created(), base.controllerVersion(), "sent", base.kind(),
            base.payload(), Map.of(), base.imageReference(), base.imageId(), base.installMedia(), base.extraNics(),
            base.ownership(), base.containerPort(), base.portProtocol(), List.of(), List.of(), List.of(),
            base.profile(), null);
    }

    private BackupManifest manifest(String sha, long size) {
        return new BackupManifest(BackupManifest.FORMAT_VERSION, "2026-08-03T00:00:00Z",
            "test", "fixture", "hohenheim:docker_container",
            BackupManifest.PAYLOAD_VOLUME_TARS,
            Map.of("image", "alpine", "environment_variables", Map.of("SECRET", "s3cret")),
            "alpine:latest", "sha256:abc", List.of(), List.of(), "", 8080, "tcp",
            List.of(new BackupManifest.VolumeEntry("data", "/data", "data.tar", sha, size)), List.of(), List.of(),
            new BackupManifest.InstanceProfile(
                new BackupManifest.TemplateRef(7, "velocity", 3),
                "restart", "staging", "offsite",
                List.of(new BackupManifest.VariableEntry("FORWARDING_SECRET", "secret", "f0rward"),
                    new BackupManifest.VariableEntry("MOTD", "plain", "hello")),
                List.of(new BackupManifest.FileEntry("/config/velocity.toml",
                        "secret = \"{{FORWARDING_SECRET}}\"", "0640", null),
                    new BackupManifest.FileEntry("/config/forced-hosts.toml",
                        "generated", "0644", "game_domain")),
                Map.of("name", "debian-13", "docker_image", "hohenheim/debian-13:1"), "tadoma-cloud"), null);
    }

    private Path buildArchive(EncryptionKeyring keyring, byte[] payload) throws IOException {
        Path tar = tmp.resolve("data.tar");
        Files.write(tar, payload);
        Path archive = tmp.resolve("archive.hib");
        BackupArchive.create(manifest(BackupArchive.sha256Of(tar), payload.length),
            Map.of("data.tar", tar), archive, keyring);
        return archive;
    }

    @Test
    void encryptedRoundTripCarriesManifestAndPayloadIntact() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys"));
        byte[] payload = "volume-bytes".getBytes(StandardCharsets.UTF_8);

        // 1. Create and re-open.
        Path archive = buildArchive(keyring, payload);
        assertThat(Files.readAllBytes(archive))
            .as("step 1: the archive on disk is NOT the plaintext zip (no PK zip magic)")
            .satisfies(bytes -> assertThat(bytes[0]).isNotEqualTo((byte) 'P'));
        BackupArchive.Opened opened = BackupArchive.openVerified(archive, tmp, keyring);

        // 2. Manifest round-trips, secrets included (they are inside the encryption).
        assertThat(opened.manifest().instanceName())
            .as("step 2: manifest name survives").isEqualTo("fixture");
        assertThat(opened.manifest().settings().get("environment_variables"))
            .as("step 2: secret variables ride the encrypted manifest")
            .isInstanceOfSatisfying(Map.class,
                env -> assertThat(env.get("SECRET")).isEqualTo("s3cret"));

        // 3. The control-plane PROFILE round-trips too: the template binding, the crash
        //    policy and -- the part the settings map never carried -- the variable rows
        //    (secret value included) and the config-file rows with their attribution.
        BackupManifest.InstanceProfile profile = opened.manifest().profile();
        assertThat(profile).as("step 3: a version-2 manifest carries a profile").isNotNull();
        assertThat(profile.template())
            .as("step 3: the template binding survives with its name AND catalog version")
            .isEqualTo(new BackupManifest.TemplateRef(7, "velocity", 3));
        assertThat(profile.crashPolicy())
            .as("step 3: the crash policy survives instead of defaulting back to none")
            .isEqualTo("restart");
        assertThat(profile.variables())
            .as("step 3: the variable inventory survives, secret value included")
            .containsExactly(
                new BackupManifest.VariableEntry("FORWARDING_SECRET", "secret", "f0rward"),
                new BackupManifest.VariableEntry("MOTD", "plain", "hello"));
        assertThat(profile.files())
            .as("step 3: the config-file inventory survives, generated attribution included")
            .containsExactly(
                new BackupManifest.FileEntry("/config/velocity.toml",
                    "secret = \"{{FORWARDING_SECRET}}\"", "0640", null),
                new BackupManifest.FileEntry("/config/forced-hosts.toml",
                    "generated", "0644", "game_domain"));
        assertThat(profile.runtimeImage())
            .as("step 3: the runtime image the record names survives as its identity")
            .isEqualTo(Map.of("name", "debian-13", "docker_image", "hohenheim/debian-13:1"));
        assertThat(profile.imageAppName())
            .as("step 3: the app a container took its image from survives by name, what a restore to new refuses on")
            .isEqualTo("tadoma-cloud");

        // 4. Payload extracts byte-identical.
        Map<String, Path> tars = BackupArchive.extractVolumes(opened, tmp.resolve("out"));
        assertThat(Files.readAllBytes(tars.get("data")))
            .as("step 4: the extracted payload is byte-identical").isEqualTo(payload);
        Files.deleteIfExists(opened.zip());
    }

    /**
     * The v1 read path: hohenheim has live installations, so archives written before the
     * profile existed are on real backup targets right now. Reading one must neither
     * crash nor invent -- it parses into a manifest whose profile is null, which SAYS
     * "this archive declares nothing about templates, variables or config files" rather
     * than "the source had none". A version this build cannot read is still refused
     * whole, which is the half of the old strictness worth keeping.
     */
    @Test
    void aVersionOneManifestReadsWithoutItsProfileAndAFutureVersionIsRefused()
            throws IOException {
        // 1. A v1 manifest map, exactly as the pre-profile build wrote it.
        Map<String, Object> v1 = new LinkedHashMap<>(manifest("0".repeat(64), 0).toMap());
        v1.put("version", BackupManifest.VERSION_WITHOUT_PROFILE);
        v1.remove("variables");
        v1.remove("files");
        BackupManifest parsed = BackupManifest.fromMap(v1);
        assertThat(parsed.version())
            .as("step 1: the older format is READ, not refused")
            .isEqualTo(BackupManifest.VERSION_WITHOUT_PROFILE);
        assertThat(parsed.settings().get("image"))
            .as("step 1: and everything v1 DID carry still arrives").isEqualTo("alpine");
        assertThat(parsed.profile())
            .as("step 1: THE POINT -- a v1 manifest declares nothing rather than"
                + " declaring zero variables, so a restore can tell the two apart")
            .isNull();

        // 2. A manifest from a FUTURE build stays a whole-archive refusal: fields this
        //    build recognises may not mean here what they meant there.
        Map<String, Object> future = new LinkedHashMap<>(manifest("0".repeat(64), 0).toMap());
        future.put("version", BackupManifest.FORMAT_VERSION + 1);
        assertThat(catchThrowable(() -> BackupManifest.fromMap(future)))
            .as("step 2: a newer manifest version is refused, naming what is readable")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("reads versions 1 to " + BackupManifest.FORMAT_VERSION);

        // 3. A manifest of an app owning no folder is the version-4 shape but for its version: no folders key at all,
        //    and the same map at version 4, what every live installation's archives hold, still reads.
        Map<String, Object> current = new LinkedHashMap<>(manifest("0".repeat(64), 0).toMap());
        assertThat(current).as("step 3: no folders key").doesNotContainKey("folders");
        Map<String, Object> older = new LinkedHashMap<>(current);
        older.put("version", BackupManifest.VERSION_FOLDERS - 1);
        assertThat(BackupManifest.fromMap(older).folders()).as("step 3: a version 4 manifest reads, carrying none")
            .isEmpty();
    }

    /**
     * The folders an app owns ride its archive as their own verified payloads: name, size limit, group, uses and the
     * bytes they held in the manifest, each extracted by its name, the row's summary naming them; only a manifest
     * carrying folders is version 5, and a version-4 manifest naming folders or a folder with a size limit that is
     * not positive is refused whole.
     */
    @Test
    void anAppsOwnFoldersRideTheArchiveWithTheirUses() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("folders.keys"));
        Path data = Files.write(tmp.resolve("data.tar"), new byte[] {1, 2, 3});
        Path notes = Files.writeString(tmp.resolve("folder-1.tar"), "notes-content");
        BackupManifest.FolderEntry entry = new BackupManifest.FolderEntry("notes", 16L << 20, 2_000_100,
            List.of(new BackupManifest.FolderUse("cc-computer", "/srv/notes", true)),
            new BackupManifest.PayloadEntry("folder-1.tar", BackupArchive.sha256Of(notes), Files.size(notes)), 13L);
        BackupManifest withFolder = manifest(BackupArchive.sha256Of(data), 3).withFolders(List.of(entry));

        // 1. Archived, verified and extracted by its name, byte-identical; the manifest keeps all it said.
        Path archive = tmp.resolve("folders.hib");
        BackupArchive.create(withFolder, Map.of("data.tar", data, BackupArchive.FOLDER_PREFIX + "folder-1.tar",
            notes), archive, keyring);
        BackupArchive.Opened opened = BackupArchive.openVerified(archive, tmp, keyring);
        assertThat(opened.manifest().folders()).as("step 1: name, limit, group, uses and payload kept")
            .containsExactly(entry);
        assertThat(Files.readString(BackupArchive.extractFolders(opened, tmp.resolve("folders-out")).get("notes")))
            .as("step 1: extracted by its name").isEqualTo("notes-content");
        Files.deleteIfExists(opened.zip());
        assertThat(withFolder.toSummary().get(InstanceBackupModel.SUMMARY_FOLDERS)).as("step 1: the summary names it")
            .isEqualTo(List.of("notes"));

        // 2. A folder payload that disagrees with its checksum refuses the whole archive by its entry.
        Path corrupt = tmp.resolve("bad-folders.hib");
        BackupArchive.create(withFolder, Map.of("data.tar", data, BackupArchive.FOLDER_PREFIX + "folder-1.tar",
            Files.writeString(tmp.resolve("other.tar"), "other")), corrupt, keyring);
        assertThat(catchThrowable(() -> BackupArchive.openVerified(corrupt, tmp, keyring)))
            .as("step 2: refused by the entry's name").isInstanceOf(IOException.class)
            .hasMessageContaining("folders/folder-1.tar");

        // 3. Folders under a version older than the one that writes them: refused whole, never read without them.
        Map<String, Object> older = new LinkedHashMap<>(withFolder.toMap());
        older.put("version", BackupManifest.VERSION_FOLDERS - 1);
        assertThat(catchThrowable(() -> BackupManifest.fromMap(older))).as("step 3: refused")
            .isInstanceOf(IOException.class).hasMessageContaining("folders");

        // 4. (review of 2026-12-08) A backup is written as version 4, exactly as before folders, unless it carries
        //    one: then 5, which a build reading 1..4 refuses.
        BackupManifest written = withSource(BackupManifest.VERSION_WITHOUT_FOLDERS, "hohenheim:application", Map.of());
        assertThat(List.of(written.withFolders(List.of()).version(), written.withFolders(List.of(entry)).version(),
                written.withFolders(List.of()).toMap().containsKey("folders")))
            .as("step 4: THE ASSERTION, a folder-less backup is version 4 with no folders key, one with a folder 5")
            .isEqualTo(List.of(BackupManifest.VERSION_WITHOUT_FOLDERS, BackupManifest.VERSION_FOLDERS, false));

        // 5. A folder whose size limit is zero or negative (no limit, to a make) is refused whole, never made so.
        for (long quota : new long[] {0, -1}) {
            Map<String, Object> unlimited = new LinkedHashMap<>(withFolder.toMap());
            Map<String, Object> folder = new LinkedHashMap<>();
            ((Map<?, ?>) ((List<?>) unlimited.get("folders")).getFirst())
                .forEach((key, value) -> folder.put(String.valueOf(key), value));
            folder.put("quota_bytes", quota);
            unlimited.put("folders", List.of(folder));
            assertThat(catchThrowable(() -> BackupManifest.fromMap(unlimited)))
                .as("step 5: THE ASSERTION, a size limit of %d is refused", quota).isInstanceOf(IOException.class)
                .hasMessageContaining("not positive");
        }
    }

    /** A git source restored from a manifest older than version 4 keeps the off its missing auto_deploy meant then. */
    @Test
    void anOlderManifestsGitSourceWithoutAutoDeployRestoresOff() throws IOException {
        // 1. A version 3 application manifest whose source never stored the flag: it meant off, so it restores off.
        BackupManifest legacy = withSource(BackupManifest.VERSION_AUTO_DEPLOY_ON - 1, "hohenheim:application",
            Map.of(GitSourceSchema.REPOSITORY_URL, "https://git.example/app.git"));
        Map<String, Object> restored = legacy.restoredSettings(ApplicationKind.SETTINGS_SCHEMA);
        assertThat(restored.get(GitSourceSchema.AUTO_DEPLOY))
            .as("step 1: an older manifest's absent auto_deploy restores as a stored false").isEqualTo(false);
        assertThat(GitSourceSchema.autoDeploys(restored))
            .as("step 1: so the restored source does not deploy on push").isFalse();
        assertThat(restored.get(GitSourceSchema.REPOSITORY_URL))
            .as("step 1: every other setting arrives unchanged").isEqualTo("https://git.example/app.git");

        // 2. The same older manifest with a stored true keeps it: only silence is reinterpreted.
        BackupManifest optedIn = withSource(BackupManifest.VERSION_AUTO_DEPLOY_ON - 1, "hohenheim:workspace",
            Map.of(GitSourceSchema.AUTO_DEPLOY, true));
        assertThat(optedIn.restoredSettings(WorkspaceKind.SETTINGS_SCHEMA).get(GitSourceSchema.AUTO_DEPLOY))
            .as("step 2: a stored boolean is restored as it was").isEqualTo(true);

        // 3. A current manifest's absent flag means today's default, so the restore leaves it absent (on).
        BackupManifest current = withSource(BackupManifest.FORMAT_VERSION, "hohenheim:application", Map.of());
        Map<String, Object> currentSettings = current.restoredSettings(ApplicationKind.SETTINGS_SCHEMA);
        assertThat(currentSettings)
            .as("step 3: a current manifest's source gains no flag").doesNotContainKey(GitSourceSchema.AUTO_DEPLOY);
        assertThat(GitSourceSchema.autoDeploys(currentSettings))
            .as("step 3: and deploys on push, as a new source does").isTrue();

        // 4. A kind without a git source never gains the flag, whatever the manifest's age.
        BackupManifest container = withSource(BackupManifest.VERSION_WITHOUT_PROFILE, "hohenheim:docker_container",
            Map.of("image", "alpine"));
        assertThat(container.restoredSettings(DockerContainerKind.SETTINGS_SCHEMA))
            .as("step 4: a container's settings restore untouched").doesNotContainKey(GitSourceSchema.AUTO_DEPLOY);
    }

    /**
     * A virtual machine installed from install media has no image: its manifest carries no reference, an older one's
     * blank reference still reads, and the install media in its drives travel to the backup row's summary.
     */
    @Test
    void anImagelessMachinesManifestReadsAndNamesItsInstallMedia() throws IOException {
        // 1. An install-media VM as this build writes it: no image reference, the ISO in its drive named.
        Map<String, Object> map = new LinkedHashMap<>(manifest("0".repeat(64), 0).toMap());
        @SuppressWarnings("unchecked")
        Map<String, Object> instance = new LinkedHashMap<>((Map<String, Object>) map.get("instance"));
        instance.put("kind", "hohenheim:vm");
        instance.put("settings", Map.of("image_origin", "install_media"));
        instance.put("image_reference", null);
        instance.put("install_media", List.of("alpine.iso"));
        map.put("instance", instance);
        BackupManifest imageless = BackupManifest.fromMap(map);
        assertThat(imageless.imageReference()).as("step 1: no image, no reference").isNull();
        assertThat(imageless.toSummary().get("install_media"))
            .as("step 1: the row's summary names the media a restore destination must hold")
            .isEqualTo(List.of("alpine.iso"));
        assertThat(BackupManifest.fromMap(imageless.toMap()).toSummary().get("install_media"))
            .as("step 1: and the media survive the archive's own round trip").isEqualTo(List.of("alpine.iso"));

        // 2. The manifest an older build wrote for the same machine: a blank reference and no media list. It reads.
        instance.put("image_reference", "");
        instance.remove("install_media");
        BackupManifest legacy = BackupManifest.fromMap(map);
        assertThat(legacy.imageReference()).as("step 2: a blank reference reads as none").isNull();
        assertThat(legacy.toSummary().get("install_media")).as("step 2: and it names no media").isEqualTo(List.of());

        // 3. An origin that carries an image still requires its reference: the field is optional only where the
        //    captured settings say there is no image.
        instance.put("settings", Map.of("image_origin", "catalog"));
        assertThat(catchThrowable(() -> BackupManifest.fromMap(map)))
            .as("step 3: a catalog VM without its reference is refused by the field's name")
            .isInstanceOf(IOException.class).hasMessageContaining("instance.image_reference");
    }

    /**
     * A machine's data disks ride the archive as their own payloads: the manifest names each device and its size,
     * the archive verifies and extracts them by device apart from the instance's volumes, the capacity input counts
     * them at their declared size, and a manifest written before disks were captured reads as carrying none.
     */
    @Test
    void dataDisksRideTheArchiveAsTheirOwnVerifiedPayloads() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("disks.keys"));
        Path instance = Files.writeString(tmp.resolve("instance.tar"), "instance-export");
        Path disk = Files.writeString(tmp.resolve("disk-1.tar"), "disk-volume-export");
        BackupManifest base = manifest("0".repeat(64), 0);
        BackupManifest withDisk = new BackupManifest(BackupManifest.FORMAT_VERSION, base.created(),
            base.controllerVersion(), "machine", "hohenheim:vm", BackupManifest.PAYLOAD_INSTANCE_EXPORT,
            Map.of("image", "alpine"), base.imageReference(), base.imageId(), List.of(), List.of("eth1"),
            base.ownership(), null, "tcp",
            List.of(new BackupManifest.VolumeEntry("instance", "/", "instance.tar",
                BackupArchive.sha256Of(instance), Files.size(instance))),
            List.of(new BackupManifest.DiskEntry("data1", 3, new BackupManifest.PayloadEntry("disk-1.tar",
                BackupArchive.sha256Of(disk), Files.size(disk)))),
            List.of(), base.profile(), null);

        // 1. The archive carries the disk beside the instance export; both verify, and each extracts in its lane.
        Path archive = tmp.resolve("disks.hib");
        BackupArchive.create(withDisk, Map.of("instance.tar", instance,
            BackupArchive.DISK_PREFIX + "disk-1.tar", disk), archive, keyring);
        BackupArchive.Opened opened = BackupArchive.openVerified(archive, tmp, keyring);
        assertThat(opened.manifest().disks()).as("step 1: the manifest names the disk, its size and its payload")
            .containsExactlyElementsOf(withDisk.disks());
        assertThat(Files.readString(BackupArchive.extractDisks(opened, tmp.resolve("disks-out")).get("data1")))
            .as("step 1: the disk extracts by device, byte-identical").isEqualTo("disk-volume-export");
        assertThat(opened.manifest().extraNics()).as("step 1: the manifest names the extra interface the import "
            + "needs this controller's bridge for").containsExactly("eth1");
        assertThat(BackupArchive.extractVolumes(opened, tmp.resolve("volumes-out")).keySet())
            .as("step 1: and it is no volume of the instance").containsExactly("instance");
        Files.deleteIfExists(opened.zip());

        // 2. The capacity input counts the disk at its declared size, and the row summary names it.
        assertThat(withDisk.totalDiskBytes()).as("step 2: 3 GB declared, 3 GiB claimed")
            .isEqualTo(3L * 1024 * 1024 * 1024);
        assertThat(withDisk.toSummary().get("disks")).as("step 2: the summary names the disk")
            .isEqualTo(List.of("data1"));

        // 3. A disk payload that disagrees with its checksum refuses the whole archive.
        Path wrong = Files.writeString(tmp.resolve("wrong-disk.tar"), "another-disk");
        Path corrupt = tmp.resolve("bad-disks.hib");
        BackupArchive.create(withDisk, Map.of("instance.tar", instance,
            BackupArchive.DISK_PREFIX + "disk-1.tar", wrong), corrupt, keyring);
        assertThat(catchThrowable(() -> BackupArchive.openVerified(corrupt, tmp, keyring)))
            .as("step 3: a mismatching disk refuses the archive by the entry's name")
            .isInstanceOf(IOException.class).hasMessageContaining("disks/disk-1.tar");

        // 4. A manifest written before disks were captured has no disk list: it reads as carrying none.
        Map<String, Object> legacy = new LinkedHashMap<>(withDisk.toMap());
        legacy.remove("disks");
        assertThat(BackupManifest.fromMap(legacy).disks()).as("step 4: an older manifest carries no disks").isEmpty();
        @SuppressWarnings("unchecked")
        Map<String, Object> legacyInstance = new LinkedHashMap<>((Map<String, Object>) legacy.get("instance"));
        legacyInstance.remove("extra_nics");
        legacy.put("instance", legacyInstance);
        assertThat(BackupManifest.fromMap(legacy).extraNics())
            .as("step 4: and says nothing about extra interfaces, which is not the same as none").isNull();

        // 5. Disks beside a volume-tar payload are refused: only an instance export names devices to point them at.
        Map<String, Object> volumeTars = new LinkedHashMap<>(withDisk.toMap());
        @SuppressWarnings("unchecked")
        Map<String, Object> section = new LinkedHashMap<>((Map<String, Object>) volumeTars.get("instance"));
        section.put("payload", BackupManifest.PAYLOAD_VOLUME_TARS);
        volumeTars.put("instance", section);
        assertThat(catchThrowable(() -> BackupManifest.fromMap(volumeTars)))
            .as("step 5: disks on a volume-tar payload are refused").isInstanceOf(IOException.class)
            .hasMessageContaining("data disks");
    }

    private BackupManifest withSource(int version, String kind, Map<String, Object> settings) throws IOException {
        Map<String, Object> map = new LinkedHashMap<>(manifest("0".repeat(64), 0).toMap());
        map.put("version", version);
        @SuppressWarnings("unchecked")
        Map<String, Object> instance = new LinkedHashMap<>((Map<String, Object>) map.get("instance"));
        instance.put("kind", kind);
        instance.put("settings", settings);
        map.put("instance", instance);
        return BackupManifest.fromMap(map);
    }

    @Test
    void aFlippedCiphertextByteIsRefusedByAuthentication() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys"));
        Path archive = buildArchive(keyring, "payload".getBytes(StandardCharsets.UTF_8));

        // Flip one byte in the ciphertext body (past the header).
        byte[] bytes = Files.readAllBytes(archive);
        bytes[bytes.length - 20] ^= 0x01;
        Files.write(archive, bytes);

        Throwable refusal = catchThrowable(() -> BackupArchive.openVerified(archive, tmp, keyring));
        assertThat(refusal)
            .as("a flipped byte is an authentication refusal naming the corruption")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("refused whole");
    }

    /**
     * The decryption STREAMS (BouncyCastle GCM releases plaintext before the final tag
     * check; the JDK cipher buffered the whole ciphertext, so an archive larger than the heap
     * could be written and never restored) -- and streaming must not weaken the refusal.
     */
    @Test
    void aMultiChunkArchiveStreamsThroughDecryptionAndABadTagLeavesNoPlaintext() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys"));
        byte[] payload = new byte[3 * 1024 * 1024 + 123];
        new Random(20260923L).nextBytes(payload);

        // 1. A payload spanning dozens of 64 KiB cipher chunks opens and extracts byte-for-byte
        //    through the streaming decryptor (the format every production archive already has is
        //    pinned by theCipherFormatIsTheJdkGcmFormatBothWaysAndAHeaderSwapOrBadTagFails).
        Path archive = buildArchive(keyring, payload);
        Path work = tmp.resolve("work");
        BackupArchive.Opened opened = BackupArchive.openVerified(archive, work, keyring);
        Map<String, Path> tars = BackupArchive.extractVolumes(opened, tmp.resolve("out"));
        assertThat(Files.readAllBytes(tars.get("data")))
            .as("step 1: a multi-chunk payload round-trips exactly")
            .isEqualTo(payload);
        Files.delete(opened.zip());

        // 2. A flipped TAG byte (the last byte of the file) is an authentication refusal, and
        //    the plaintext the stream already wrote is deleted with it.
        byte[] bytes = Files.readAllBytes(archive);
        byte[] badTag = bytes.clone();
        badTag[badTag.length - 1] ^= 0x01;
        Path tampered = tmp.resolve("tampered.hib");
        Files.write(tampered, badTag);
        Path tamperedWork = tmp.resolve("tampered-work");
        assertThat(catchThrowable(() -> BackupArchive.openVerified(tampered, tamperedWork, keyring)))
            .as("step 2: a bad GCM tag refuses the archive whole")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("refused whole");
        try (Stream<Path> left = Files.list(tamperedWork)) {
            assertThat(left.toList())
                .as("step 2: no decrypted plaintext survives a failed tag check")
                .isEmpty();
        }

        // 3. A truncated archive (tag cut off) is refused too, never read as a short zip.
        Path truncated = tmp.resolve("truncated.hib");
        Files.write(truncated, Arrays.copyOf(bytes, bytes.length - 16));
        assertThat(catchThrowable(() -> BackupArchive.openVerified(truncated, tmp.resolve("t"), keyring)))
            .as("step 3: a truncated archive fails authentication")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("refused whole");
    }
    /**
     * BackupCipher streams through BouncyCastle in both directions since the JDK encryptor refused every dump over
     * 2 GiB; the bytes must stay those of the JDK AES/GCM that wrote every earlier artifact. A repeatable encryption
     * (an address's move, measured before it is sent) writes that artifact under its one IV each time, and leaves
     * once.
     */
    @Test
    void theCipherFormatIsTheJdkGcmFormatBothWaysAndAHeaderSwapOrBadTagFails() throws Exception {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys"));
        byte[] magic = BackupArchive.MAGIC;
        byte[] payload = new byte[3 * 1024 * 1024 + 123];
        new Random(20261123L).nextBytes(payload);

        // 1. What BackupCipher writes is the header and the JDK AES/GCM under the IV it chose, byte for byte.
        Path written = tmp.resolve("written.hib");
        BackupCipher.encryptWriting(magic, written, keyring, plain -> plain.write(payload));
        byte[] bytes = Files.readAllBytes(written);
        int ivEnd = magic.length + 2 + keyring.activeKeyId().getBytes(StandardCharsets.UTF_8).length + 12;
        assertThat(bytes)
            .as("step 1: the new encryptor writes exactly what the JDK encryptor wrote under the same IV")
            .isEqualTo(jdkArtifact(magic, keyring, Arrays.copyOfRange(bytes, ivEnd - 12, ivEnd), payload));

        // 2. An artifact the JDK encryptor wrote decrypts to its plaintext.
        byte[] iv = new byte[12];
        new Random(7L).nextBytes(iv);
        Path old = tmp.resolve("old.hib");
        Files.write(old, jdkArtifact(magic, keyring, iv, payload));
        Path back = tmp.resolve("back.bin");
        BackupCipher.decrypt(magic, old, back, keyring);
        assertThat(Files.readAllBytes(back))
            .as("step 2: an artifact of the previous encryptor still opens")
            .isEqualTo(payload);

        // 3. The header rewritten to another kind's magic fails authentication: the magic is GCM additional data.
        byte[] otherMagic = {'H', 'X', 'B', '1'};
        byte[] swapped = bytes.clone();
        System.arraycopy(otherMagic, 0, swapped, 0, otherMagic.length);
        Path swappedFile = tmp.resolve("swapped.hib");
        Files.write(swappedFile, swapped);
        Path swappedOut = tmp.resolve("swapped.bin");
        assertThat(catchThrowable(() -> BackupCipher.decrypt(otherMagic, swappedFile, swappedOut, keyring)))
            .as("step 3: a swapped header is an authentication refusal")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("refused whole");
        assertThat(swappedOut).as("step 3: no plaintext survives it").doesNotExist();

        // 4. A wrong tag fails the same way.
        byte[] badTag = bytes.clone();
        badTag[badTag.length - 1] ^= 0x01;
        Path badTagFile = tmp.resolve("bad-tag.hib");
        Files.write(badTagFile, badTag);
        Path badTagOut = tmp.resolve("bad-tag.bin");
        assertThat(catchThrowable(() -> BackupCipher.decrypt(magic, badTagFile, badTagOut, keyring)))
            .as("step 4: a wrong tag is an authentication refusal")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("refused whole");
        assertThat(badTagOut).as("step 4: no plaintext survives it").doesNotExist();

        // 5. A repeatable encryption writes the JDK artifact under its one IV into every measure and as it leaves;
        //    a second leave under that IV is refused before a byte is written.
        BackupCipher.Repeatable repeatable = BackupCipher.repeatable(magic, BackupKeys.of(keyring));
        ByteArrayOutputStream measured = new ByteArrayOutputStream();
        repeatable.measure(measured, plain -> plain.write(payload));
        ByteArrayOutputStream measuredAgain = new ByteArrayOutputStream();
        repeatable.measure(measuredAgain, plain -> plain.write(payload));
        ByteArrayOutputStream left = new ByteArrayOutputStream();
        repeatable.leave(left, "payload", plain -> plain.write(payload));
        byte[] repeated = measured.toByteArray();
        assertThat(repeated).as("step 5: the JDK artifact under its IV")
            .isEqualTo(jdkArtifact(magic, keyring, Arrays.copyOfRange(repeated, ivEnd - 12, ivEnd), payload));
        assertThat(measuredAgain.toByteArray()).as("step 5: measured again, the same bytes").isEqualTo(repeated);
        assertThat(left.toByteArray()).as("step 5: as it leaves, the same bytes").isEqualTo(repeated);
        ByteArrayOutputStream again = new ByteArrayOutputStream();
        assertThat(catchThrowable(() -> repeatable.leave(again, "payload", plain -> plain.write(payload))))
            .as("step 5: a second leave").isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already left once");
        assertThat(again.size()).as("step 5: nothing written by it").isZero();
    }

    /**
     * One AES-GCM key and IV cover about 64 GiB: an archive past that goes on in continuations sealed whole, where it
     * was refused at 68.7 GB after 35 minutes until 2026-12-18 (Gobelijn's 85.7 GB Jellyfin folder). The cut is
     * injected small, so the zip and the cipher between a streamed folder and its storage are proven past it with a
     * few MiB; the production cut is the same code at {@link BackupCipher.Segments#STANDARD}.
     */
    @Test
    void anArchivePastOneGcmMessageGoesOnInContinuationsAndACutOrSwapIsRefused() throws Exception {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys"));
        BackupKeys keys = BackupKeys.of(keyring);
        byte[] magic = BackupArchive.MAGIC;
        int first = 200_000;
        int next = 64 * 1024 + 7;
        BackupCipher.Segments segments = new BackupCipher.Segments(first, next);
        int header = magic.length + 2 + keyring.activeKeyId().getBytes(StandardCharsets.UTF_8).length + 12;

        // 1. A folder's tar in its zip entry (a random 64 KiB block repeated, which deflate cannot shrink) and the
        //    manifest after it, through the cipher cut at `first`: the production reader verifies the payload's
        //    sha256 and size as recorded, past the first message and across several continuations.
        byte[] block = new byte[64 * 1024];
        new Random(20261218L).nextBytes(block);
        byte[] payload = new byte[3 * 1024 * 1024 + 5];
        for (int at = 0; at < payload.length; at += block.length) {
            System.arraycopy(block, 0, payload, at, Math.min(block.length, payload.length - at));
        }
        Path tar = tmp.resolve("data.tar");
        Files.write(tar, payload);
        BackupManifest manifest = manifest(BackupArchive.sha256Of(tar), payload.length);
        Path archive = tmp.resolve("large.hib");
        sealedArchive(archive, keys, segments, payload, manifest.toMap());
        byte[] bytes = Files.readAllBytes(archive);
        int firstEnd = header + first + 16;
        int sealed = next + 16;
        assertThat((bytes.length - firstEnd) / sealed).as("step 1: past the first message, in many continuations")
            .isGreaterThan(40);
        try (InputStream in = Files.newInputStream(archive)) {
            assertThat(BackupArchive.verifyStream(BackupCipher.decrypting(magic, in, "large.hib", keys, segments))
                .volumes().getFirst().size())
                .as("step 1: the payload reads back whole, verified against its manifest").isEqualTo(payload.length);
        }

        // 2. Every cut or swap of whole messages, and a flipped byte, is refused: each continuation's IV and
        //    additional data carry its index and whether it is the last.
        int lastStart = firstEnd + (bytes.length - firstEnd - 1) / sealed * sealed;
        Map<String, byte[]> damaged = new LinkedHashMap<>();
        damaged.put("cut after the first message", Arrays.copyOf(bytes, firstEnd));
        damaged.put("cut before the last continuation", Arrays.copyOf(bytes, lastStart));
        byte[] dropped = new byte[bytes.length - sealed];
        System.arraycopy(bytes, 0, dropped, 0, firstEnd);
        System.arraycopy(bytes, firstEnd + sealed, dropped, firstEnd, bytes.length - firstEnd - sealed);
        damaged.put("the first continuation dropped", dropped);
        byte[] swapped = bytes.clone();
        System.arraycopy(bytes, firstEnd + sealed, swapped, firstEnd, sealed);
        System.arraycopy(bytes, firstEnd, swapped, firstEnd + sealed, sealed);
        damaged.put("two continuations swapped", swapped);
        byte[] flipped = bytes.clone();
        flipped[firstEnd + sealed + 3] ^= 0x01;
        damaged.put("a continuation's byte flipped", flipped);
        for (Map.Entry<String, byte[]> damage : damaged.entrySet()) {
            assertThat(catchThrowable(() -> drained(magic, damage.getValue(), keys, segments)))
                .as("step 2: %s", damage.getKey()).isInstanceOf(IOException.class)
                .hasMessageContaining("refused whole");
        }
        assertThat(catchThrowable(() -> drained(magic, Arrays.copyOf(bytes, firstEnd), keys, segments)))
            .as("step 2: a cut after the first message is said to be one").hasMessageContaining("cut short");

        // 3. A plaintext one byte under the cut is the one GCM message every earlier artifact is; one exactly at it
        //    ends in an empty last continuation, so no cut after a whole first message reads as an ending.
        byte[] under = Arrays.copyOf(payload, first - 1);
        Path one = tmp.resolve("one.hib");
        BackupCipher.encryptWriting(magic, one, keys, segments, plain -> plain.write(under));
        byte[] oneBytes = Files.readAllBytes(one);
        assertThat(oneBytes).as("step 3: under the cut, the JDK artifact")
            .isEqualTo(jdkArtifact(magic, keyring, Arrays.copyOfRange(oneBytes, header - 12, header), under));
        byte[] at = Arrays.copyOf(payload, first);
        Path whole = tmp.resolve("whole.hib");
        BackupCipher.encryptWriting(magic, whole, keys, segments, plain -> plain.write(at));
        byte[] wholeBytes = Files.readAllBytes(whole);
        assertThat(wholeBytes.length).as("step 3: at the cut, the first message and an empty last one")
            .isEqualTo(firstEnd + 16);
        assertThat(drained(magic, wholeBytes, keys, segments)).as("step 3: it reads back").isEqualTo(at);

        // 4. (2026-12-18) A restore's two reads of it: pinned, the stored bytes copied as they are read and checked
        //    whole on the way, then a cursor handing the tar to its sink as it streams and judging the whole read.
        //    While the sink reads, staging holds the encrypted copy alone: no plaintext archive, no tar.
        Path staging = Files.createDirectories(tmp.resolve("staging"));
        BackupArchive.Pinned pinned;
        try (InputStream stored = Files.newInputStream(archive)) {
            pinned = BackupArchive.pin(stored, "large.hib", keys, segments, staging.resolve("archive.hib"), null);
        }
        String entry = BackupArchive.VOLUME_PREFIX + "data.tar";
        assertThat(List.of(pinned.checked().order(), pinned.sha256()))
            .as("step 4: the entries in the archive's order, the stored bytes' sha256")
            .isEqualTo(List.of(List.of(entry, BackupArchive.MANIFEST_ENTRY), BackupArchive.sha256Of(archive)));
        List<Object> during = new ArrayList<>();
        try (BackupArchive.Cursor cursor = pinned.cursor(keys)) {
            cursor.fill(entry, tarStream -> {
                // The sink reads a part: the cursor reads the rest past, hashing it.
                during.add(Arrays.equals(tarStream.readNBytes(1024), Arrays.copyOf(payload, 1024)));
                try (Stream<Path> files = Files.list(staging)) {
                    for (Path file : files.toList()) {
                        during.add(file.getFileName() + "=" + Files.size(file));
                    }
                }
            });
            cursor.judge();
        }
        assertThat(during).as("step 4: THE ASSERTION, the tar streams while staging holds the encrypted copy alone")
            .isEqualTo(List.of(true, "archive.hib=" + bytes.length));

        // 5. Each damage refused, saying what: cut in the middle or a byte flipped there while it is pinned; a
        //    manifest naming one payload more than the archive holds, on the check; and on the second read, an
        //    entry the manifest does not record (before any byte reaches the sink) and a copy rewritten since its
        //    check (the payload not the one recorded).
        Map<String, Object> tooMany = new LinkedHashMap<>(manifest.toMap());
        List<Object> volumes = new ArrayList<>((List<?>) tooMany.get("volumes"));
        Map<Object, Object> extra = new LinkedHashMap<>((Map<?, ?>) volumes.getFirst());
        extra.put("name", "extra");
        extra.put("file", "extra.tar");
        volumes.add(extra);
        tooMany.put("volumes", volumes);
        Path tooManyArchive = tmp.resolve("too-many.hib");
        sealedArchive(tooManyArchive, keys, segments, payload, tooMany);
        byte[] middleFlipped = bytes.clone();
        middleFlipped[bytes.length / 2] ^= 0x01;
        Map<String, Object[]> pinRows = new LinkedHashMap<>();
        pinRows.put("cut in the middle", new Object[] {Arrays.copyOf(bytes, bytes.length / 2), "refused whole"});
        pinRows.put("a byte flipped in the middle", new Object[] {middleFlipped, "refused whole"});
        pinRows.put("a manifest naming one payload too many", new Object[] {Files.readAllBytes(tooManyArchive),
            "missing payload " + BackupArchive.VOLUME_PREFIX + "extra.tar"});
        int row = 0;
        for (Map.Entry<String, Object[]> damage : pinRows.entrySet()) {
            Path copy = staging.resolve("damaged-" + row++ + ".hib");
            assertThat(catchThrowable(() -> BackupArchive.pin(new ByteArrayInputStream((byte[]) damage.getValue()[0]),
                    "damaged.hib", keys, segments, copy, null)))
                .as("step 5: %s", damage.getKey()).isInstanceOf(IOException.class)
                .hasMessageContaining((String) damage.getValue()[1]);
        }
        assertThat(catchThrowable(() -> BackupArchive.pin(new ByteArrayInputStream(bytes), "large.hib", keys, segments,
                tmp.resolve("no-such-folder").resolve("archive.hib"), null)))
            .as("step 5: a copy this server cannot write is said as such, never as a damaged backup")
            .isInstanceOf(BackupArchive.NotWritten.class).hasMessageContaining("no-such-folder");
        byte[] rewritten = payload.clone();
        rewritten[payload.length / 2] ^= 0x01;
        Path other = tmp.resolve("rewritten.hib");
        sealedArchive(other, keys, segments, rewritten, manifest.toMap());
        Files.copy(other, staging.resolve("archive.hib"), StandardCopyOption.REPLACE_EXISTING);
        try (BackupArchive.Cursor cursor = pinned.cursor(keys)) {
            List<String> reached = new ArrayList<>();
            assertThat(catchThrowable(() -> cursor.fill(BackupArchive.VOLUME_PREFIX + "other.tar",
                    tarStream -> reached.add("other"))))
                .as("step 5: an entry its manifest does not record").hasMessageContaining("is not one its manifest"
                    + " records");
            assertThat(catchThrowable(() -> cursor.fill(entry, tarStream -> reached.add("data"))))
                .as("step 5: THE ASSERTION, the copy rewritten since its check").isInstanceOf(IOException.class)
                .hasMessageContaining("read again does not match its recorded checksum");
            assertThat(reached).as("step 5: only a recorded entry reached its sink").containsExactly("data");
        }

        // 6. (2026-12-18) An archive that is already a file of this server is pinned where it lies: no copy, both
        //    reads through one handle held open, so a storage renaming another file over it between the reads (as
        //    its writes do) never reaches the second read. Its volume's tar is taken whole as a file from that read.
        Path elsewhere = Files.createDirectories(tmp.resolve("in-place-staging"));
        Path lying = Files.copy(archive, tmp.resolve("lying.hib"));
        List<Object> inPlace = new ArrayList<>();
        try (BackupArchive.Pinned held = BackupArchive.pinInPlace(lying, "lying.hib", keys, segments, null)) {
            inPlace.add(held.sha256().equals(BackupArchive.sha256Of(archive)));
            Files.move(other, lying, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            try (BackupArchive.Cursor cursor = held.cursor(keys)) {
                Map<String, Path> taken = cursor.volumes(elsewhere.resolve("volumes"));
                cursor.judge();
                inPlace.add(Arrays.equals(Files.readAllBytes(taken.get("data")), payload));
            }
        }
        try (Stream<Path> files = Files.walk(elsewhere)) {
            inPlace.add(files.filter(Files::isRegularFile).map(file -> elsewhere.relativize(file).toString())
                .toList());
        }
        assertThat(inPlace).as("step 6: THE ASSERTION, the bytes its check read, read again after a file was renamed"
                + " over it, and only the tar taken beside it")
            .isEqualTo(List.of(true, true, List.of("volumes/data.tar")));
    }

    /** @return the whole plaintext of {@code artifact}, read through the production reader cut at {@code segments} */
    private static byte[] drained(byte[] magic, byte[] artifact, BackupKeys keys, BackupCipher.Segments segments)
            throws IOException {
        try (InputStream plain = BackupCipher.decrypting(magic, new ByteArrayInputStream(artifact), "artifact", keys,
                segments)) {
            return plain.readAllBytes();
        }
    }

    /** Writes an archive of one volume payload and the manifest after it, cut at {@code segments}. */
    private static void sealedArchive(Path archive, BackupKeys keys, BackupCipher.Segments segments, byte[] payload,
                                      Map<?, ?> manifest) throws IOException {
        BackupCipher.encryptWriting(BackupArchive.MAGIC, archive, keys, segments, plain -> {
            try (ZipOutputStream zip = new ZipOutputStream(plain)) {
                zip.putNextEntry(new ZipEntry(BackupArchive.VOLUME_PREFIX + "data.tar"));
                zip.write(payload);
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry(BackupArchive.MANIFEST_ENTRY));
                zip.write(Zenit.DRY.stringify(manifest).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        });
    }

    /** The previous implementation's artifact: the header, then the JDK AES/GCM ciphertext and tag. */
    private static byte[] jdkArtifact(byte[] magic, EncryptionKeyring keyring, byte[] iv, byte[] payload)
            throws GeneralSecurityException {
        byte[] keyId = keyring.activeKeyId().getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, keyring.activeKey(), new GCMParameterSpec(128, iv));
        cipher.updateAAD(magic);
        cipher.updateAAD(keyId);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(magic);
        out.write(keyId.length >> 8);
        out.write(keyId.length & 0xFF);
        out.writeBytes(keyId);
        out.writeBytes(iv);
        out.writeBytes(cipher.doFinal(payload));
        return out.toByteArray();
    }

    @Test
    void aForeignKeyringIsRefusedByName() throws IOException {
        EncryptionKeyring writer = EncryptionKeyring.loadOrCreate(tmp.resolve("writer.keys"));
        EncryptionKeyring stranger = EncryptionKeyring.loadOrCreate(tmp.resolve("stranger.keys"));
        Path archive = buildArchive(writer, "payload".getBytes(StandardCharsets.UTF_8));

        Throwable refusal = catchThrowable(() -> BackupArchive.openVerified(archive, tmp, stranger));
        assertThat(refusal)
            .as("a keyring without the writing key refuses, naming the key")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("keyring does not contain");
    }

    @Test
    void aPayloadWhoseChecksumDisagreesWithTheManifestIsRefused() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys"));
        // Manifest LIES about the payload checksum: the archive encrypts fine, but
        // verification must catch the disagreement.
        Path tar = tmp.resolve("data.tar");
        Files.write(tar, "actual-bytes".getBytes(StandardCharsets.UTF_8));
        Path archive = tmp.resolve("archive.hib");
        BackupArchive.create(manifest("0".repeat(64), 12), Map.of("data.tar", tar),
            archive, keyring);

        Throwable refusal = catchThrowable(() -> BackupArchive.openVerified(archive, tmp, keyring));
        assertThat(refusal)
            .as("a manifest/payload checksum disagreement is a whole-archive refusal")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("does not match its recorded checksum");
    }

    @Test
    void applicationDataSourceImageAndSecretsShareOneVerifiedEncryptedArchive() throws IOException {
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(tmp.resolve("application.keys"));
        Path data = Files.writeString(tmp.resolve("data.tar"), "sqlite-data-with-wal");
        Path source = Files.writeString(tmp.resolve("app.jar"), "immutable-uploaded-application");
        Path image = Files.writeString(tmp.resolve("image.tar"), "runtime-image-layers");
        BackupManifest base = manifest(BackupArchive.sha256Of(data), Files.size(data));
        BackupManifest.ApplicationEntry application = new BackupManifest.ApplicationEntry(
            Map.of("name", "java-25", "docker_image", "hohenheim/java-25"),
            new BackupManifest.PayloadEntry("app.jar", BackupArchive.sha256Of(source), Files.size(source)),
            new BackupManifest.PayloadEntry("data.tar", BackupArchive.sha256Of(image), Files.size(image)),
            List.of(new BackupManifest.VolumeDeclaration("data", "/data", 1048576L, true),
                new BackupManifest.VolumeDeclaration("keys", "/keys", null, false, false, true)), null,
            "digest of the runtime image's recipe");
        BackupManifest manifest = new BackupManifest(BackupManifest.FORMAT_VERSION,
            base.created(), base.controllerVersion(), "uploaded-app", "hohenheim:application",
            base.payload(), Map.of(), base.imageReference(), "sha256:" + "a".repeat(64), base.installMedia(),
            base.extraNics(),
            base.ownership(), base.containerPort(), base.portProtocol(), base.volumes(), base.disks(), List.of(),
            base.profile(), application);
        Path archive = tmp.resolve("application.hib");
        BackupArchive.create(manifest, Map.of("data.tar", data,
            "application/app.jar", source, "application/data.tar", image),
            archive, keyring);
        Files.delete(data);
        Files.delete(source);
        Files.delete(image);

        BackupArchive.Opened opened = BackupArchive.openVerified(archive, tmp, keyring);
        Map<String, Path> restored = BackupArchive.extractApplication(opened, tmp.resolve("app-out"));
        assertThat(Files.readString(restored.get("app.jar"))).isEqualTo("immutable-uploaded-application");
        assertThat(Files.readString(restored.get("data.tar"))).isEqualTo("runtime-image-layers");
        assertThat(Files.readString(BackupArchive.extractVolumes(opened,
            tmp.resolve("data-out")).get("data"))).isEqualTo("sqlite-data-with-wal");
        assertThat(opened.manifest().application().declarations()).containsExactly(
            new BackupManifest.VolumeDeclaration("data", "/data", 1048576L, true),
            new BackupManifest.VolumeDeclaration("keys", "/keys", null, false, false, true));
        assertThat(opened.manifest().application().recipe()).as("the recipe of the runtime image under it")
            .isEqualTo("digest of the runtime image's recipe");
        // A manifest written before a folder could be Hohenheim's alone reads every folder as anyone's; one of before
        // 2026-12-24 tells no recipe, and none is made up for it.
        Map<String, Object> older = opened.manifest().toMap();
        ((Map<?, ?>) older.get("application")).remove("recipe");
        for (Object declared : (List<?>) ((Map<?, ?>) older.get("application")).get("declarations")) {
            ((Map<?, ?>) declared).remove("managed");
        }
        assertThat(BackupManifest.fromMap(older).application().declarations())
            .extracting(BackupManifest.VolumeDeclaration::managed).containsExactly(false, false);
        assertThat(BackupManifest.fromMap(older).application().recipe()).as("not known").isNull();
        assertThat(opened.manifest().profile().variables()).contains(
            new BackupManifest.VariableEntry("FORWARDING_SECRET", "secret", "f0rward"));
        assertThat(opened.manifest().toSummary().toString()).doesNotContain("f0rward");

        // A source or image mismatch invalidates EVERYTHING, including the valid data tar.
        Path wrongImage = Files.writeString(tmp.resolve("wrong-image.tar"), "different-image");
        Path corrupt = tmp.resolve("bad-application.hib");
        BackupArchive.create(opened.manifest(), Map.of(
            "data.tar", tmp.resolve("data-out/data.tar"),
            "application/app.jar", restored.get("app.jar"),
            "application/data.tar", wrongImage), corrupt, keyring);
        assertThat(catchThrowable(() -> BackupArchive.openVerified(corrupt, tmp, keyring)))
            .isInstanceOf(IOException.class);
        Files.delete(opened.zip());
    }
}
