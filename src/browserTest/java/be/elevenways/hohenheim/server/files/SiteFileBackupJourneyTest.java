package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.task.BackUpSiteFiles;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A static address's own files backed up night after night: only what is new is sent, a file stays restorable as long
 * as a kept backup names it, a restore brings all or one path back after a backup of what stood there, and nothing is
 * removed while a list cannot be read.
 */
class SiteFileBackupJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @AfterAll
    static void stop() {
        Storages.unregister(SiteFiles.STORAGE);
    }

    @Test
    @Timeout(60)
    void filesAreSentOnceKeptWhileABackupNamesThemAndComeBackWholeOrOneByOne() throws Exception {
        Path files = Files.createTempDirectory("hh-site-files");
        Path vault = Files.createTempDirectory("hh-vault");
        Storages.replace(SiteFiles.STORAGE, new LocalDiskStorageAdapter(files));
        Row target = Models.get(BackupTargetModel.class).createEmptyRow();
        target.set(BackupTargetModel.NAME, "film-vault");
        target.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        target.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(), vault.toString()));
        Models.get(BackupTargetModel.class).save(target);
        int siteId = site("Films", "film-vault", false);
        int otherId = site("Returned films", "film-vault", true);
        Path own = files.resolve("sites/" + siteId);
        write(own, "films/één dag.mp4", "FILM-ONE-0123456789");
        write(own, "films/two.mp4", "FILM-TWO");
        write(own, "index.html", "<h1>Films</h1>");
        Map<String, String> first = contentsOf(own);

        // 1. The first backup sends every file, sealed: neither a name nor a byte of one is readable in the storage.
        Row one = SiteFileBackups.backUp(siteId, ProgressSink.SILENT);
        assertThat(one.get(SiteFileBackupModel.STATUS)).as("step 1").isEqualTo(BackupStatus.COMPLETE.key());
        assertThat(one.get(SiteFileBackupModel.FILES)).as("step 1: files").isEqualTo(3);
        assertThat(one.get(SiteFileBackupModel.SENT_BYTES)).as("step 1: all of it new")
            .isEqualTo(one.get(SiteFileBackupModel.SIZE_BYTES));
        assertThat(objects(vault)).as("step 1: an object per file").hasSize(3);
        for (Path stored : allFiles(vault)) {
            assertThat(new String(Files.readAllBytes(stored), StandardCharsets.ISO_8859_1))
                .as("step 1: sealed").doesNotContain("FILM-ONE").doesNotContain("two.mp4");
            assertThat(stored.toString()).as("step 1: its name says nothing").doesNotContain("mp4");
        }

        // 2. Nothing changed: the next backup is whole and sends nothing. A renamed file is not sent again either.
        Files.move(own.resolve("films/two.mp4"), own.resolve("films/second.mp4"));
        Row two = SiteFileBackups.backUp(siteId, ProgressSink.SILENT);
        assertThat(two.get(SiteFileBackupModel.FILES)).as("step 2: whole").isEqualTo(3);
        assertThat(two.get(SiteFileBackupModel.SENT_BYTES)).as("step 2: nothing sent").isZero();
        assertThat(objects(vault)).as("step 2: no object more").hasSize(3);

        // 3. One file changed and one deleted: one is sent, and the deleted one stays held for the older backups.
        write(own, "index.html", "<h1>Films of 2026</h1>");
        Files.delete(own.resolve("films/second.mp4"));
        Row three = SiteFileBackups.backUp(siteId, ProgressSink.SILENT);
        assertThat(three.get(SiteFileBackupModel.FILES)).as("step 3").isEqualTo(2);
        assertThat(three.get(SiteFileBackupModel.SENT_BYTES)).as("step 3: the changed file alone").isEqualTo(22L);
        assertThat(objects(vault)).as("step 3: what older backups name stays").hasSize(4);

        // 4. An object that vanished from the storage is never presumed there: its file is sent again.
        Files.delete(objects(vault).stream().max(Comparator.comparing(Path::getFileName)).orElseThrow());
        Row four = SiteFileBackups.backUp(siteId, ProgressSink.SILENT);
        assertThat(four.get(SiteFileBackupModel.SENT_BYTES)).as("step 4: sent anew").isEqualTo(22L);

        // 5. One path of the first backup comes back; everything else stays, and what stood there is a backup first.
        SiteFileBackups.Restored path = SiteFileBackups.restoreInPlace(one, "/films/two.mp4", ProgressSink.SILENT);
        assertThat(path.written()).as("step 5: one file").isEqualTo(1);
        assertThat(path.removed()).as("step 5: nothing removed").isZero();
        assertThat(contentsOf(own)).as("step 5").containsEntry("films/two.mp4", "FILM-TWO")
            .containsEntry("index.html", "<h1>Films of 2026</h1>");
        assertThat(path.before()).as("step 5: a backup first").isNotNull();

        // 6. All of the first backup: the folder is as it was, a file made since removed, and that one is in the
        //    backup taken first. A path no backup holds changes nothing.
        write(own, "films/later.mp4", "LATER");
        SiteFileBackups.Restored whole = SiteFileBackups.restoreInPlace(one, null, ProgressSink.SILENT);
        assertThat(contentsOf(own)).as("step 6: as it was").isEqualTo(first);
        assertThat(whole.removed()).as("step 6: the later file").isEqualTo(1);
        assertThat(keyOf(catchThrowable(() -> SiteFileBackups.restoreInPlace(one, "/nothing", ProgressSink.SILENT))))
            .as("step 6: no such file").isEqualTo("site_backup_no_such_file");

        // 7. Into another address nothing that stands there is removed.
        write(files.resolve("sites/" + otherId), "own.txt", "OWN");
        SiteFileBackups.restoreInto(whole.before(), otherId, "films/later.mp4", ProgressSink.SILENT);
        assertThat(contentsOf(files.resolve("sites/" + otherId))).as("step 7")
            .isEqualTo(Map.of("own.txt", "OWN", "films/later.mp4", "LATER"));

        // 8. A backup one of whose files the storage lost is refused before anything changes.
        Path lost = objects(vault).getFirst();
        byte[] kept = Files.readAllBytes(lost);
        Files.delete(lost);
        Map<String, String> before = contentsOf(own);
        assertThat(keyOf(catchThrowable(() -> SiteFileBackups.restoreInPlace(one, null, ProgressSink.SILENT))))
            .as("step 8: refused").isEqualTo("file_set_object_missing");
        assertThat(contentsOf(own)).as("step 8: nothing changed").isEqualTo(before);
        Files.write(lost, kept);

        // 9. Keeping one: the older backups go with what only they named; with a list that cannot be read nothing does.
        Integer kept3 = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, 1);
        try {
            Path foreign = objects(vault).getFirst().getParent().resolveSibling("lists").resolve("unreadable");
            Files.writeString(foreign, "no list");
            int held = objects(vault).size();
            SiteFileBackups.backUp(siteId, ProgressSink.SILENT);
            assertThat(objects(vault).size()).as("step 9: nothing removed beside an unread list")
                .isGreaterThanOrEqualTo(held);
            Files.delete(foreign);
            Row last = SiteFileBackups.backUp(siteId, ProgressSink.SILENT);
            assertThat(objects(vault)).as("step 9: what the one backup names").hasSize(3);
            assertThat(Models.get(SiteFileBackupModel.class).find().where(SiteFileBackupModel.SITE_ID.eq(siteId))
                .where(SiteFileBackupModel.STATUS.eq(BackupStatus.COMPLETE.key())).all()).as("step 9: one kept")
                .extracting(row -> (Object) row.get(SiteFileBackupModel.ID))
                .containsExactly((Object) last.get(SiteFileBackupModel.ID));
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, kept3);
        }

        // 10. The night backs up every address with files but the one a person said needs none.
        write(own, "films/new.mp4", "NEW");
        BackUpSiteFiles night = new BackUpSiteFiles();
        night.executor(new DefaultTaskContext(night));
        assertThat(SiteFileBackups.newest(siteId, null).get(SiteFileBackupModel.SENT_BYTES)).as("step 10: the new film")
            .isEqualTo(3L);
        assertThat(SiteFileBackups.newest(otherId, null)).as("step 10: said to need none").isNull();

        // 11. A storage that is gone fails the backup in words, and the row says so.
        Files.move(vault, vault.resolveSibling(vault.getFileName() + "-away"));
        Files.writeString(vault, "no folder");
        assertThat(catchThrowable(() -> SiteFileBackups.backUp(siteId, ProgressSink.SILENT))).as("step 11")
            .isInstanceOf(Violations.class);
        assertThat(Models.get(SiteFileBackupModel.class).find().where(SiteFileBackupModel.SITE_ID.eq(siteId))
            .where(SiteFileBackupModel.STATUS.eq(BackupStatus.FAILED.key())).count()).as("step 11: told").isEqualTo(1);
    }

    private static int site(String name, String storage, boolean notNeeded) {
        Row site = ProxyTestSupport.setupSite("hohenheim:static", name, name.toLowerCase().replace(' ', '-'),
            new LinkedHashMap<>(Map.of("own_files", true, "backup_storage", storage, "backup_not_needed", notNeeded)));
        return site.get(SiteModel.ID);
    }

    private static void write(Path root, String path, String content) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static Map<String, String> contentsOf(Path root) throws IOException {
        Map<String, String> contents = new TreeMap<>();
        for (Path file : allFiles(root)) contents.put(root.relativize(file).toString(), Files.readString(file));
        return contents;
    }

    private static List<Path> objects(Path vault) throws IOException {
        return allFiles(vault).stream().filter(file -> file.getParent().endsWith("objects")).toList();
    }

    private static List<Path> allFiles(Path root) throws IOException {
        try (Stream<Path> walked = Files.walk(root)) {
            return walked.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static String keyOf(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        return ((Violations) thrown).all().getFirst().message().key();
    }
}
