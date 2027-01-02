package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.FoundBackups;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.cms.SiteBackupParts;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.task.BackUpSiteFiles;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.zenit.storage.s3.server.S3StorageKind;
import be.elevenways.zenit.storage.s3.test.support.GarageServer;
import be.elevenways.zenit.storage.s3.test.support.S3TestServer;
import be.elevenways.zenit.test.support.OutboundFixture;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A static address's own files backed up night after night: only what is new is sent, a file stays restorable as long
 * as a kept backup names it, a restore brings all or one path back after a backup of what stood there, and nothing is
 * removed while a list cannot be read.
 */
class SiteFileBackupJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "site-backup-screenshots");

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
        folderStorage("film-vault", vault);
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

        // 8b. One damaged there with its size kept is found as it is read: the refusal names the backup of what stood.
        Path film = lost;
        byte[] good = Files.readAllBytes(film);
        byte[] bad = good.clone();
        bad[bad.length - 1] ^= 1;
        Files.write(film, bad);
        for (String each : first.keySet()) Files.deleteIfExists(own.resolve(each));
        assertThat(keyOf(catchThrowable(() -> SiteFileBackups.restoreInPlace(one, null, ProgressSink.SILENT))))
            .as("step 8b: said, with the way back").isEqualTo("site_backup_restore_unfinished");
        Files.write(film, good);
        SiteFileBackups.restoreInPlace(one, null, ProgressSink.SILENT);
        assertThat(contentsOf(own)).as("step 8b: once repaired it comes back").isEqualTo(first);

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

        // 10b. The records are lost, as by a restore of an older Hohenheim: a look through the storage gives every list
        //     its record again, of this address and at the moment it was made, and the files come back from one.
        SiteFileBackupModel ledger = Models.get(SiteFileBackupModel.class);
        List<String> recorded = ledger.find().where(SiteFileBackupModel.STATUS.eq(BackupStatus.COMPLETE.key())).all().stream()
            .map(row -> row.get(SiteFileBackupModel.REMOTE_KEY) + " " + row.get(SiteFileBackupModel.FILES)).sorted().toList();
        ledger.find().where(SiteFileBackupModel.SITE_ID.eq(siteId)).delete();
        FoundBackups.Looked looked = Objects.requireNonNull(FoundBackups.look(Models.get(BackupTargetModel.class)
            .find().where(BackupTargetModel.NAME.eq("film-vault")).first(), part -> { }, () -> false));
        assertThat(List.of(looked.backups(), looked.unopened())).as("step 10b: what it says")
            .containsExactly(recorded.size(), List.of());
        assertThat(ledger.find().where(SiteFileBackupModel.SITE_ID.eq(siteId)).all().stream().map(row ->
                row.get(SiteFileBackupModel.REMOTE_KEY) + " " + row.get(SiteFileBackupModel.FILES)).sorted().toList())
            .as("step 10b: THE ASSERTION, every one is this address's again, its files counted").isEqualTo(recorded);
        Files.delete(own.resolve("films/new.mp4"));
        SiteFileBackups.restoreInPlace(Objects.requireNonNull(SiteFileBackups.newest(siteId, null)), null,
            ProgressSink.SILENT);
        assertThat(contentsOf(own)).as("step 10b: and it restores").containsEntry("films/new.mp4", "NEW");

        // 11. A storage that is gone fails the backup in words, and the row says so.
        Files.move(vault, vault.resolveSibling(vault.getFileName() + "-away"));
        Files.writeString(vault, "no folder");
        assertThat(catchThrowable(() -> SiteFileBackups.backUp(siteId, ProgressSink.SILENT))).as("step 11")
            .isInstanceOf(Violations.class);
        assertThat(Models.get(SiteFileBackupModel.class).find().where(SiteFileBackupModel.SITE_ID.eq(siteId))
            .where(SiteFileBackupModel.STATUS.eq(BackupStatus.FAILED.key())).count()).as("step 11: told").isEqualTo(1);
    }

    /**
     * The same backups in an S3 storage (where the live servers' go), from files that stand in S3 themselves: a night
     * cut off is taken up where it was, and a file that never stands still leaves no backup that says it is whole.
     */
    @Test
    @Timeout(60)
    void anS3StorageTakesUpANightThatWasCutOff() throws Exception {
        Path files = Files.createTempDirectory("hh-site-files-s3");
        Storages.replace(SiteFiles.STORAGE, new LocalDiskStorageAdapter(files));
        String tag = McpCalls.letters();
        GarageServer garage = GarageServer.shared();
        OutboundFixture[] routes = garage.route();
        try {
            s3Storage("s3 vault " + tag, garage, "vault-" + tag);
            s3Storage("s3 home " + tag, garage, "home-" + tag);
            int siteId = site("S3 films " + tag, "s3 vault " + tag, false);
            Path own = files.resolve("sites/" + siteId);
            byte[] film = new byte[12 << 20];
            new Random(7).nextBytes(film);
            Files.createDirectories(own);
            Files.write(own.resolve("a-film.mp4"), film);
            write(own, "b.txt", "BB");
            write(own, "c.txt", "CCC");
            write(own, "d.txt", "DDDD");

            // 1. The night is stopped before its third file: no backup, and what was sent stays noted.
            AtomicInteger asked = new AtomicInteger();
            assertThat(keyOf(catchThrowable(() -> SiteFileBackups.backUp(siteId, ProgressSink.SILENT, () -> {
                if (asked.incrementAndGet() > 2) {
                    throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("site_backup_stopped"));
                }
            })))).as("step 1: cut off").isEqualTo("site_backup_stopped");
            assertThat(SiteFileBackups.newest(siteId, null)).as("step 1: nothing says it is whole").isNull();

            // 2. The next one sends the two files that were left, never the film again, and holds all four.
            AtomicInteger sent = new AtomicInteger();
            Row whole = SiteFileBackups.backUp(siteId, ProgressSink.SILENT, sent::incrementAndGet);
            assertThat(sent.get()).as("step 2: what was left").isEqualTo(2);
            assertThat(whole.get(SiteFileBackupModel.FILES)).as("step 2: whole").isEqualTo(4);
            assertThat(whole.get(SiteFileBackupModel.SIZE_BYTES)).as("step 2").isEqualTo(film.length + 9L);

            // 3. Into an address whose own files stand in S3, and from there again a backup that sends nothing twice.
            int s3Site = site("S3 returned " + tag, "s3 vault " + tag, false, Map.of("storage", "s3 home " + tag));
            assertThat(SiteFileBackups.restoreInto(whole, s3Site, null, ProgressSink.SILENT).written())
                .as("step 3: all of them").isEqualTo(4);
            Row fromS3 = SiteFileBackups.backUp(s3Site, ProgressSink.SILENT);
            assertThat(fromS3.get(SiteFileBackupModel.SENT_BYTES)).as("step 3: an owner's objects are its own")
                .isEqualTo(film.length + 9L);
            assertThat(SiteFileBackups.backUp(s3Site, ProgressSink.SILENT).get(SiteFileBackupModel.SENT_BYTES))
                .as("step 3: nothing new").isZero();
            StorageAdapter home = SiteFiles.treeOf(s3Site).storage();
            home.deleteIfExists(SiteFiles.keysOf(s3Site) + "a-film.mp4");
            assertThat(SiteFileBackups.restoreInPlace(fromS3, "a-film.mp4", ProgressSink.SILENT).written())
                .as("step 3: the film back").isEqualTo(1);
            assertThat(home.stat(SiteFiles.keysOf(s3Site) + "a-film.mp4").size()).as("step 3").isEqualTo(film.length);

            // 4. A file that grows whenever it is read is named, and the backup is not called whole.
            write(own, "log.txt", "first");
            assertThat(keyOf(catchThrowable(() -> SiteFileBackups.backUp(siteId, ProgressSink.SILENT,
                () -> Files.writeString(own.resolve("log.txt"), "more", StandardOpenOption.APPEND)))))
                .as("step 4: THE ASSERTION, never a backup of a file half read").isEqualTo("file_set_changing");
        } finally {
            for (int at = routes.length - 1; at >= 0; at--) routes[at].close();
        }
    }

    /**
     * What tells a person of these backups: an address older than the nightly task is late from the task's first
     * night, never at once; then the alert's mark, the dashboard's line, the tab in both languages on a desktop and
     * a phone, and the assistant's tools from backup to restore.
     */
    @Test
    @Timeout(90)
    void aLateBackupIsToldAndTheTabAndToolsMakeAndRestoreOne() throws Exception {
        Path files = Files.createTempDirectory("hh-site-files-told");
        Path vault = Files.createTempDirectory("hh-vault-told");
        Files.createDirectories(SHOTS);
        Storages.replace(SiteFiles.STORAGE, new LocalDiskStorageAdapter(files));
        String tag = McpCalls.letters();
        String storage = "Films vault " + tag;
        int targetId = folderStorage(storage, vault);
        int siteId = site("Dead Man " + tag, storage, false);
        int otherId = site("Dead Man copy " + tag, storage, true);
        Path own = files.resolve("sites/" + siteId);
        write(own, "downloads/dead-man/film.mp4", "FILM");
        write(own, "index.html", "<h1>Dead Man</h1>");
        Instant now = Now.instant();
        Row older = sites(siteId).first();
        older.set(SiteModel.CREATED_AT, now.minus(Duration.ofDays(400)));
        Models.get(SiteModel.class).save(older);
        Models.get(SystemTaskModel.class).find().where(SystemTaskModel.TYPE.eq(BackUpSiteFiles.ID.toString()))
            .delete();
        Row schedule = Models.get(SystemTaskModel.class).createEmptyRow();
        schedule.set(SystemTaskModel.TYPE, BackUpSiteFiles.ID.toString());
        schedule.set(SystemTaskModel.FREQUENCY, "0 1 * * *");
        schedule.set(SystemTaskModel.SCHEDULE_TYPE, "fallback");
        schedule.set(SystemTaskModel.ENABLED, true);
        schedule.set(SystemTaskModel.CREATED_AT, now);
        Models.get(SystemTaskModel.class).save(schedule);

        // 1. The evening the task arrives nothing is late; after its first night and six hours the address is.
        CheckBackupsDue.sweep(now);
        assertThat(late(siteId)).as("step 1: THE ASSERTION, no alert before the first night").isNull();
        CheckBackupsDue.sweep(now.plus(Duration.ofHours(31)));
        assertThat(late(siteId)).as("step 1: late").isNotNull();
        assertThat(late(otherId)).as("step 1: said to need none").isNull();
        assertThat(attention()).as("step 1: the dashboard says so").contains(tab(siteId))
            .doesNotContain(tab(otherId));

        // 2. The tab before any backup: where they go and that this shares the files' drives is said when known.
        page.setViewportSize(1440, 900);
        navigateToApp(tab(siteId));
        waitForHydration();
        assertThat(page.content()).as("step 2").contains("Nightly backup", "Last: none yet", storage, "Back up now");
        shoot("tab-empty");

        // 3. The assistant makes one, by the address's code; its run names the backup, the read says when and where.
        AccessContext operator = TenantConduits.operator();
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, URI.create(baseUrl() + "/zn/mcp/"
            + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String siteCode = McpCalls.code(SiteModel.MODEL_ID, siteId, operator);
        String otherCode = McpCalls.code(SiteModel.MODEL_ID, otherId, operator);
        assertThat(ran(admin, "back_up", Map.of("code", siteCode), "step 3")).as("step 3: what it made")
            .contains("2 files");
        Row made = Objects.requireNonNull(SiteFileBackups.newest(siteId, null));
        String madeCode = McpCalls.code(SiteFileBackupModel.MODEL_ID, made.get(SiteFileBackupModel.ID), operator);
        assertThat(admin.call("read", Map.of("codes", List.of(siteCode))).text()).as("step 3: the read")
            .contains(SiteBackupParts.NIGHTLY_LINE).contains(storage);
        assertThat(admin.call("list", Map.of("kind", "site_file_backup", "of", siteCode)).text())
            .as("step 3: the list").contains(madeCode);
        sites(siteId).assign(SiteModel.FILES_BACKUP_OVERDUE_AT, now.minus(Duration.ofHours(1))).updateAll();
        CheckBackupsDue.sweep(Now.instant());
        assertThat(late(siteId)).as("step 3: in time again").isNull();

        // 4. One path comes back in place, and all of it goes into another address.
        Files.delete(own.resolve("downloads/dead-man/film.mp4"));
        assertThat(ran(admin, "backup_restore", Map.of("code", madeCode, "in_place", true, "path",
            "/downloads/dead-man"), "step 4")).as("step 4: one path").contains("1 files written");
        assertThat(Files.readString(own.resolve("downloads/dead-man/film.mp4"))).as("step 4").isEqualTo("FILM");
        assertThat(ran(admin, "backup_restore", Map.of("code", madeCode, "address", otherCode), "step 4"))
            .as("step 4: into another").contains("2 files written");
        assertThat(contentsOf(files.resolve("sites/" + otherId))).as("step 4").isEqualTo(contentsOf(own));

        // 5. The tab with backups, a restore's dialog, both languages, a desktop and a phone: nothing past the page.
        for (String language : List.of("en", "nl")) {
            page.setExtraHTTPHeaders(Map.of("Accept-Language", language));
            for (int width : List.of(1440, 390)) {
                String shot = language + "-" + width;
                page.setViewportSize(width, 900);
                navigateToApp(tab(siteId));
                waitForHydration();
                assertThat(page.content()).as("step 5: " + shot)
                    .contains("nl".equals(language) ? "Nachtelijke back-up" : "Nightly backup");
                assertThat((Integer) page.evaluate("document.documentElement.scrollWidth")).as("step 5: " + shot)
                    .isLessThanOrEqualTo(width);
                shoot("tab-" + shot);
                page.locator("pl-table-row[data-row-key] .cms-row-action-more pl-dropdown-menu-trigger").first()
                    .click();
                Locator inPlace = page.locator(".pl-dropdown-menu-content__popup .cms-menu-action:visible").filter(new Locator.FilterOptions()
                    .setHasText("nl".equals(language) ? "Ter plaatse herstellen" : "Restore in place"));
                inPlace.waitFor();
                shoot("menu-" + shot);
                inPlace.click();
                page.locator("pl-input[name='path']").waitFor();
                shoot("restore-in-place-" + shot);
            }
        }
        page.setExtraHTTPHeaders(Map.of());
        page.setViewportSize(1440, 900);

        // 6. The storage's page names the address, and an address with no files of its own has no such tab.
        navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS, targetId,
            RecordOverview.SLUG).toUrl());
        assertThat(page.content()).as("step 6").contains("Backups of its files", "Dead Man " + tag);
        shoot("storage-page");
        Row plain = ProxyTestSupport.setupSite("hohenheim:static", "Plain " + tag, "plain-" + tag,
            new LinkedHashMap<>(Map.of("root_path", vault.toString())));
        navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, plain.get(SiteModel.ID),
            RecordOverview.SLUG).toUrl());
        assertThat(page.locator("a[href$='/" + HohenheimSlugs.Tab.BACKUPS + "']").count()).as("step 6").isZero();
    }

    private static String ran(McpHttpSession admin, String tool, Map<String, Object> arguments, String step) {
        McpHttpSession.Answer started = admin.call(tool, arguments);
        assertThat(started.error()).as(step + ": " + started.text()).isFalse();
        String ended = McpCalls.followed(admin, McpCalls.codeIn(started.text(), "RUN"), step).text();
        assertThat(ended).as(step).contains("status: " + OperationRunStatus.SUCCEEDED.storageKey());
        return ended;
    }

    /** @return the pages the dashboard's lines about backups lead to */
    private static List<String> attention() {
        return AttentionCollector.collect().stream().filter(item -> "box-archive".equals(item.icon())
            && item.target() != null).map(item -> item.target().toUrl()).toList();
    }

    private static String tab(int siteId) {
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, siteId, HohenheimSlugs.Tab.BACKUPS)
            .toUrl();
    }

    private static QueryBuilder<Row> sites(int siteId) {
        return Models.get(SiteModel.class).find().bypassBehaviours().where(SiteModel.ID.eq(siteId));
    }

    private static Instant late(int siteId) {
        return sites(siteId).noCache().first().get(SiteModel.FILES_BACKUP_OVERDUE_AT);
    }

    private void shoot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")).setFullPage(true));
    }

    private static int folderStorage(String name, Path folder) {
        return storage(name, LocalFolderStorageKind.ID, Map.of(LocalFolderStorageKind.FOLDER.getName(),
            folder.toString()));
    }

    private static void s3Storage(String name, GarageServer garage, String prefix) {
        storage(name, S3StorageKind.ID, Map.of("address", "http://" + garage.host() + ":3900", "region",
            garage.region(), "bucket", garage.bucket(), "prefix", prefix, "access_key", S3TestServer.ACCESS_KEY,
            "secret_key", S3TestServer.SECRET_KEY, "path_style", true));
    }

    private static int storage(String name, Identifier kind, Map<String, Object> settings) {
        Row target = Models.get(BackupTargetModel.class).createEmptyRow();
        target.set(BackupTargetModel.NAME, name);
        target.set(BackupTargetModel.KIND, kind.toString());
        target.set(BackupTargetModel.SETTINGS, settings);
        Models.get(BackupTargetModel.class).save(target);
        return target.get(BackupTargetModel.ID);
    }

    private static int site(String name, String storage, boolean notNeeded) {
        return site(name, storage, notNeeded, Map.of());
    }

    private static int site(String name, String storage, boolean notNeeded, Map<String, Object> more) {
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("own_files", true, "backup_storage", storage,
            "backup_not_needed", notNeeded));
        settings.putAll(more);
        Row site = ProxyTestSupport.setupSite("hohenheim:static", name, name.toLowerCase().replace(' ', '-'), settings);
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
