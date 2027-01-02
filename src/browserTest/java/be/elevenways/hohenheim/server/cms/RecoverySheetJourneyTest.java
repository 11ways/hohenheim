package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.activity.ZenitActivityAction;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.secret.SecretReveals;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.storage.s3.server.S3StorageKind;
import be.elevenways.zenit.storage.sftp.server.SftpStorageKind;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.AriaRole;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server's recovery sheet, from a server that keeps no archive to one whose sheet a person keeps, and asks for again
 * when its storage changes. What is typed of it is proven in RecoveryFromStorageJourneyTest; a linked server's sheet at
 * its master in LinkedServersJourneyTest. With -Dhohenheim.photographs=true it is photographed into
 * build/recovery-sheet-screenshots, wide and on a phone, in both languages.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class RecoverySheetJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "recovery-sheet-screenshots");
    private static final String NOT_KEPT = "Nobody keeps the recovery sheet";
    private static final String ARCHIVE = "control-plane/control-plane-20270101-033000.zrec";

    private final String tag = UUID.randomUUID().toString().substring(0, 6);
    private final BackupTargetModel storages = Models.get(BackupTargetModel.class);

    @Test
    @Timeout(120)
    void aPersonKeepsWhatBringsTheServerBackAndIsAskedAgainWhenItChanges() throws Exception {
        String before = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        Path folder = Files.createTempDirectory("hh-recovery-sheet");
        List<Object> made = new ArrayList<>();
        try {
            // 1. No storage is chosen for the archive: the sheet says that nothing brings the server back, and nobody
            //    is asked to keep a sheet that says nothing (the missing archive is its own item).
            choose("");
            assertThat(open()).as("step 1").contains("keeps no recovery archive").doesNotContain("data-hh-recovery-step");
            assertThat(asked()).as("step 1: nothing to keep").isFalse();

            // 2. A folder of the server itself: once there is an archive the sheet is asked for, and says plainly that
            //    it does not help when the machine is lost.
            Row local = storage("Own disk " + tag, LocalFolderStorageKind.ID.toString(),
                Map.of(LocalFolderStorageKind.FOLDER.getName(), folder.toString()), made);
            choose("Own disk " + tag);
            assertThat(open()).as("step 2: none made yet").contains("was made on this storage yet")
                .doesNotContain("data-hh-recovery-step");
            assertThat(asked()).as("step 2: none made yet").isFalse();
            String archive = ControlPlaneBackups.backupNow().key();
            assertThat(asked()).as("step 2: now there is one").isTrue();
            assertThat(open()).as("step 2").contains("is a folder on " + LinkedServers.ownName() + " itself",
                "its backups and this archive are lost with it", "cp " + folder + "/" + archive, "This storage asks no key");

            // 3. An SFTP server elsewhere: the page says where it is and what to type, and holds its password in no
            //    form; the press fetches it, and is recorded.
            String password = "sesame-" + this.tag;
            Row sftp = storage("Offsite " + tag, SftpStorageKind.ID.toString(), Map.of(
                SftpStorageKind.HOST.getName(), "box.example.test", SftpStorageKind.PORT.getName(), 2222,
                SftpStorageKind.FOLDER.getName(), "/home/our backups", SftpStorageKind.USER.getName(), "keeper",
                SftpStorageKind.SIGN_IN.getName(), SftpStorageKind.SIGN_IN_PASSWORD,
                SftpStorageKind.PASSWORD.getName(), password), made);
            int id = sftp.get(BackupTargetModel.ID);
            archived(id, ARCHIVE, false);
            choose("Offsite " + tag);
            assertThat(open()).as("step 3").contains("box.example.test", ARCHIVE, "None: whoever holds the archive",
                    "echo 'get '\\''/home/our backups/" + ARCHIVE + "'\\'' /opt/hohenheim/tmp/recovery.zrec'"
                        + " | sftp -P 2222 keeper@box.example.test", "mkfs.btrfs /dev/DISK",
                    " --volume-root " + VolumeBackends.volumeRoot(), "--volume-root-size 100",
                    "hohenheim-offline --restore-control-plane /opt/hohenheim/tmp/recovery.zrec")
                .doesNotContain("its backups and this archive are lost with it").doesNotContain(password);
            assertThat(page.locator("[data-hh-recovery-step]").count()).as("step 3: its steps").isEqualTo(6);
            Response answer = page.waitForResponse(response -> response.url().contains("/secrets/"),
                () -> page.locator("[data-hh-recovery-key] .pl-secret-reveal__toggle").click());
            assertThat(answer.status()).as("step 3: the reveal answered").isEqualTo(200);
            page.locator(".pl-secret-reveal__value").waitFor();
            assertThat(page.locator(".pl-secret-reveal__value").textContent()).as("step 3").isEqualTo(password);
            assertThat(shown(id)).as("step 3: recorded").containsExactly("settings.password");

            // 4. The sheet as a file holds it, each showing recorded; a person who is no administrator gets neither.
            String file = HohenheimEndpoints.RECOVERY_SHEET_DOWNLOAD.toUrl(Map.of());
            HttpResponse<String> saved = adminGet(file);
            assertThat(saved.statusCode()).as("step 4").isEqualTo(200);
            assertThat(saved.headers().firstValue("content-disposition").orElse("")).as("step 4: saved under its name")
                .contains("attachment", "recovery-");
            assertThat(saved.body()).as("step 4").contains("Password: " + password, "Newest recovery archive: " + ARCHIVE,
                "1. Be sure that the old server is off", "\nsystemctl stop hohenheim\n", "6. Only one app or one database");
            assertThat(shown(id)).as("step 4: recorded").containsExactly("settings.password", "settings.password");
            TestSession other = sessionFor(ApiSupport.user("sheet-" + UUID.randomUUID() + "@hohenheim.local", "No admin"));
            assertThat(httpGet(file, other.token()).statusCode()).as("step 4: no administrator").isNotEqualTo(200);
            assertThat(httpPostForm(SecretReveals.urlOf(HohenheimSecrets.RECOVERY_STORAGE_KEY.ref(id, "settings.password")),
                "", other.token(), other.csrf()).statusCode()).as("step 4: nor the key").isEqualTo(404);

            // 5. Somebody keeps it: the page says who, and the dashboard asks no more, a newer archive or not.
            assertThat(asked()).as("step 5: asked until then").isTrue();
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("I keep this sheet").setExact(true))
                .click();
            page.waitForCondition(() -> page.content().contains("Kept by"));
            assertThat(asked()).as("step 5: kept").isFalse();
            archived(id, "control-plane/control-plane-20270102-033000.zrec", false);
            assertThat(asked()).as("step 5: a newer archive is no other sheet").isFalse();

            // 6. Another password: what was kept opens nothing, so the sheet is asked for again.
            Row changed = Objects.requireNonNull(storages.findById(id));
            changed.set(BackupTargetModel.SETTINGS, Map.of(
                SftpStorageKind.HOST.getName(), "box.example.test", SftpStorageKind.PORT.getName(), 2222,
                SftpStorageKind.FOLDER.getName(), "/home/our backups", SftpStorageKind.USER.getName(), "keeper",
                SftpStorageKind.SIGN_IN.getName(), SftpStorageKind.SIGN_IN_PASSWORD,
                SftpStorageKind.PASSWORD.getName(), "another-" + this.tag));
            storages.save(changed);
            assertThat(asked()).as("step 6: asked again").isTrue();
            assertThat(open()).as("step 6").contains("Nobody said yet that they keep this sheet as it is now");

            // 7. An S3 bucket and an archive under a passphrase, in both languages, wide and on a phone.
            Row bucket = storage("Bucket " + tag, S3StorageKind.ID.toString(), Map.of(
                S3StorageKind.ADDRESS.getName(), "https://s3.example.test", S3StorageKind.REGION.getName(), "eu",
                S3StorageKind.BUCKET.getName(), "offsite", S3StorageKind.PREFIX.getName(), "merlina",
                S3StorageKind.ACCESS_KEY.getName(), "access-1", S3StorageKind.SECRET_KEY.getName(), "secret-" + tag), made);
            archived(bucket.get(BackupTargetModel.ID), ARCHIVE, true);
            choose("Bucket " + tag);
            assertThat(open()).as("step 7").contains("Hohenheim shows it to nobody", "access_key_id = access-1",
                    "rclone --config /root/recovery.conf copyto storage:offsite/merlina/" + ARCHIVE)
                .doesNotContain("secret-" + this.tag);
            photographed(SHOTS, "sheet-en");
            page.context().setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
            assertThat(open()).as("step 7: in Dutch").contains("Zorg dat de oude server uit staat", "Ik bewaar dit blad",
                "Hohenheim toont ze aan niemand");
            photographed(SHOTS, "sheet-nl");
            page.context().setExtraHTTPHeaders(Map.of());
        } finally {
            choose(before == null ? "" : before);
            made.forEach(id -> storages.find().where(BackupTargetModel.ID.eq((Integer) id)).delete());
        }
    }

    private static void choose(@NonNull String storage) {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, storage);
    }

    private @NonNull Row storage(@NonNull String name, @NonNull String kind, @NonNull Map<String, Object> settings,
                                 @NonNull List<Object> made) {
        Row row = this.storages.createEmptyRow();
        row.set(BackupTargetModel.NAME, name);
        row.set(BackupTargetModel.KIND, kind);
        row.set(BackupTargetModel.SETTINGS, settings);
        this.storages.save(row);
        made.add(row.get(BackupTargetModel.ID));
        return row;
    }

    /** As after an archive was sent there. */
    private void archived(int storage, @NonNull String key, boolean sealed) {
        this.storages.find().where(BackupTargetModel.ID.eq(storage))
            .assign(BackupTargetModel.RECOVERY_KEY, key)
            .assign(BackupTargetModel.RECOVERY_MADE_AT, Instant.parse("2027-01-01T03:30:00Z"))
            .assign(BackupTargetModel.RECOVERY_SEALED, sealed).updateAll();
    }

    private @NonNull String open() {
        navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, HostModel.localHostId(),
            HohenheimSlugs.Tab.RECOVERY_SHEET).toUrl());
        waitForHydration();
        return page.locator("[data-hh-recovery-sheet]").innerHTML();
    }

    private static boolean asked() {
        return AttentionCollector.collect().stream().anyMatch(item -> NOT_KEPT.equals(MicrocopyText.say(item.title())));
    }

    private @NonNull List<Object> shown(int storage) {
        return RecordedChanges.withFact(this.storages, storage, ZenitActivityAction.SECRET_REVEALED).stream()
            .map(change -> change.fact(ZenitActivityAction.SECRET_REVEALED).get(ZenitActivityAction.FIELD_KEY))
            .map(Object.class::cast).toList();
    }
}
