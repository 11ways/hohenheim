package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.cms.DatabaseDumpParts;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DumpOverCap;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.RestoreRunWords;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.SingleDrivePoolType;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MicrocopyScope;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.RegistryMemberField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.storedid.StoredIdReconciler;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.RefusalReports;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.validation.Proposal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageFact;
import be.elevenways.zenit.server.storage.StorageKind;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageOwner;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.zenit.storage.sftp.server.SftpStorageKind;
import be.elevenways.zenit.storage.sftp.test.support.SftpTestServer;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.DeflaterInputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A managed-database dump goes through THE backup target: refused while none is set, stored compressed and encrypted
 * and verified there, recorded and listed, refused before a byte is written when the target has no room for it, pruned
 * to the retention, and refused for a restore when its artifact was tampered with or is gone, or when it is of another
 * kind than its database; a dump stored uncompressed before stays restorable. The dump itself is scripted, so no
 * engine is needed; the live restore journey is {@code DatabaseDumpRestoreLiveTest}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DatabaseDumpTargetTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @BeforeAll
    static void boot() throws Exception {
        HohenheimEndpoints.init();
    }

    @Test
    void aDumpLandsEncryptedOnTheTargetIsListedPrunedAndRefusedOnceTampered() throws Exception {
        AtomicInteger counter = new AtomicInteger();
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(counter);
        Row shop = DumpTargetFixture.databaseRow("dumpshop", DatabaseModel.ENGINE_POSTGRES);
        Row broken = DumpTargetFixture.databaseRow("brokendump", DatabaseModel.ENGINE_POSTGRES);
        Row bulky = DumpTargetFixture.databaseRow("bulkyshop", DatabaseModel.ENGINE_POSTGRES);
        Row ended = DumpTargetFixture.databaseRow("endeddump", DatabaseModel.ENGINE_POSTGRES);
        Integer shopId = shop.get(DatabaseModel.ID);
        Integer previousRetention = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION);
        try {
            // 1. No target set: the dump is refused naming the setting, nothing is recorded, and Back up now says why.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, "");
            assertThatThrownBy(() -> DatabaseBackups.backUp(service, "dumpshop"))
                .as("step 1: no target, no dump").isInstanceOf(IOException.class)
                .hasMessageContaining(HohenheimSettings.Database.BACKUP_TARGET.getPath());
            assertThat(DatabaseBackups.targetRefusal(shop)).as("step 1: the offer is dead with a reason").isNotNull();
            assertThat(Models.get(DatabaseDumpModel.class).find().count()).as("step 1: no row").isZero();

            try (DumpTargetFixture target = DumpTargetFixture.install("dump-target-test")) {
                assertThat(DatabaseBackups.targetRefusal(shop)).as("step 2: a set target takes dumps").isNull();

                // 2. The dump lands on the target compressed and encrypted, verified by the target's own hash, nothing
                // left staged.
                Row dump = DatabaseBackups.backUp(service, "dumpshop");
                assertThat((String) dump.get(DatabaseDumpModel.STATUS)).as("step 2: complete")
                    .isEqualTo(BackupStatus.COMPLETE.key());
                Path artifact = target.artifactOf(dump);
                byte[] stored = Files.readAllBytes(artifact);
                assertThat(new String(stored, 0, 4, StandardCharsets.US_ASCII))
                    .as("step 2: the compressed dump format's magic").isEqualTo("HDB2");
                assertThat(new String(stored, StandardCharsets.ISO_8859_1)).as("step 2: no plaintext on the target")
                    .doesNotContain("CREATE TABLE");
                assertThat(SecureTokens.sha256Hex(artifact)).as("step 2: the row holds the target's hash")
                    .isEqualTo(dump.get(DatabaseDumpModel.SHA256));
                assertThat((Long) dump.get(DatabaseDumpModel.SIZE_BYTES)).isEqualTo((long) stored.length);
                assertThat((String) dump.get(DatabaseDumpModel.ENGINE)).isEqualTo(DatabaseModel.ENGINE_POSTGRES);
                assertThat((String) dump.get(DatabaseDumpModel.DB_NAME)).isEqualTo("appdb");
                int dumpId = dump.get(DatabaseDumpModel.ID);

                // 2a. ONE pass into ONE file (Feeny 2026-12-06: a plain dump staged beside its compressed copy never
                //     fit): the engine's bytes were written compressed and encrypted, the only file in their staging
                //     directory, and that directory is gone once the dump is stored.
                DumpTargetFixture.Staged written = service.staged().getLast();
                assertThat(written.files()).as("step 2a: THE ASSERTION, one sealed file, no plain dump beside it")
                    .singleElement().asString().endsWith(".sql.hdb");
                assertThat(new String(Files.readAllBytes(artifact), 0, 4, StandardCharsets.US_ASCII))
                    .as("step 2a: in the format a restore reads").isEqualTo("HDB2");
                assertThat(Files.exists(written.directory())).as("step 2a: its staging directory is gone").isFalse();

                // 3. It is listed for a restore, and a restore reads the very dump from it.
                assertThat(DatabaseBackups.stored(shopId)).extracting(DatabaseBackups.Stored::id)
                    .as("step 3: listed").containsExactly((Integer) dump.get(DatabaseDumpModel.ID));
                assertThat(DumpTargetFixture.restoredText(dump)).as("step 3: the round trip is exact")
                    .isEqualTo(DumpTargetFixture.DUMP_SQL + "1);\n");

                // 3a. The boot's stored-id reconciler rewrites the target's kind (stored as hohenheim:filesystem) to
                //     the folder kind's spelling; its stored path still translates, so the dump still downloads. A
                //     storage kind's former spelling is the storage kind registry's alone: hohenheim:ssh still names
                //     the git connection kind, never the SFTP storage kind.
                StoredIdReconciler.run(Models.get(BackupTargetModel.class).getResolvedDatasource());
                Row reconciled = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                    .where(BackupTargetModel.NAME.eq(target.name())).first(), "step 3a: the target");
                assertThat((String) reconciled.get(BackupTargetModel.KIND)).as("step 3a: the kind's spelling today")
                    .isEqualTo(LocalFolderStorageKind.ID.toString());
                assertThat(DumpTargetFixture.restoredText(dump)).as("step 3a: THE ASSERTION,"
                    + " the dump still downloads").isEqualTo(DumpTargetFixture.DUMP_SQL + "1);\n");
                assertThat(((RegistryMemberField) GitProviderModel.KIND).memberFor("hohenheim:ssh"))
                    .as("step 3a: hohenheim:ssh is still the git connection kind").isNotNull();

                // 3b. A dump the size of a real one is stored a fraction of its size, and the two forms stored before
                // still restore the very dump: uncompressed (HDB1, as every dump was until 2026-12-03) and
                // compressed from a plain file staged first (HDB2, as every dump was until 2026-12-06), each into a
                // new database, streamed from its artifact.
                Row bulkyDump = DatabaseBackups.backUp(service, "bulkyshop");
                String bulkyText = DumpTargetFixture.restoredText(bulkyDump);
                assertThat(bulkyText).as("step 3b: the round trip is exact").startsWith(DumpTargetFixture.DUMP_SQL)
                    .endsWith(DumpTargetFixture.BULKY_LAST_LINE);
                byte[] bulkyBytes = bulkyText.getBytes(StandardCharsets.UTF_8);
                long compressedBytes = bulkyDump.get(DatabaseDumpModel.SIZE_BYTES);
                Path bulkyArtifact = target.artifactOf(bulkyDump);
                BackupCipher.encryptWriting(new byte[] {'H', 'D', 'B', '1'}, bulkyArtifact,
                    FieldEncryption.requireKeyring(), cipher -> cipher.write(bulkyBytes));
                long uncompressedBytes = Files.size(bulkyArtifact);
                System.out.println("DUMP SIZE: a " + bulkyBytes.length + "-byte test dump is stored as "
                    + uncompressedBytes + " bytes uncompressed (HDB1) and " + compressedBytes
                    + " bytes compressed (HDB2)");
                assertThat(compressedBytes * 4).as("step 3b: compressed to under a quarter")
                    .isLessThan(uncompressedBytes);
                Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.ID.eq(bulkyDump.get(DatabaseDumpModel.ID)))
                    .assign(DatabaseDumpModel.SHA256, SecureTokens.sha256Hex(bulkyArtifact))
                    .assign(DatabaseDumpModel.SIZE_BYTES, uncompressedBytes).updateAll();
                DatabaseRestores.restoreToNew(service, bulkyDump.get(DatabaseDumpModel.ID), "bulkyhdbone");
                assertThat(service.loaded().getLast()).as("step 3b: THE ASSERTION, an uncompressed dump restores")
                    .isEqualTo("bulkyhdbone: " + bulkyText);
                BackupCipher.encryptWriting(new byte[] {'H', 'D', 'B', '2'}, bulkyArtifact,
                    FieldEncryption.requireKeyring(), cipher -> {
                        try (InputStream deflated = new DeflaterInputStream(new ByteArrayInputStream(bulkyBytes))) {
                            deflated.transferTo(cipher);
                        }
                    });
                Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.ID.eq(bulkyDump.get(DatabaseDumpModel.ID)))
                    .assign(DatabaseDumpModel.SHA256, SecureTokens.sha256Hex(bulkyArtifact))
                    .assign(DatabaseDumpModel.SIZE_BYTES, Files.size(bulkyArtifact)).updateAll();
                DatabaseRestores.restoreToNew(service, bulkyDump.get(DatabaseDumpModel.ID), "bulkyhdbtwo");
                assertThat(service.loaded().getLast())
                    .as("step 3b: THE ASSERTION, a dump compressed from a staged plain file restores")
                    .isEqualTo("bulkyhdbtwo: " + bulkyText);
                assertThat(service.loadStaging().subList(service.loadStaging().size() - 2,
                        service.loadStaging().size()))
                    .as("step 3b: each load streamed from the artifact alone, no plain dump staged beside it")
                    .containsOnly(List.of("dump.hdb rw-------"));

                // 3c. A dump the target has no room for (estimated from the previous one) is refused before the
                // engine dumps a byte, in the operator's words, and its FAILED row is what the attention item reads.
                long targetFree = Files.getFileStore(target.root()).getUsableSpace();
                Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.ID.eq(bulkyDump.get(DatabaseDumpModel.ID)))
                    .assign(DatabaseDumpModel.SIZE_BYTES, targetFree).updateAll();
                int dumpsBefore = counter.get();
                long artifactsBefore;
                try (Stream<Path> files = Files.walk(target.root())) {
                    artifactsBefore = files.filter(Files::isRegularFile).count();
                }
                Throwable noRoom = catchThrowable(() -> DatabaseBackups.backUp(service, "bulkyshop"));
                assertThat(noRoom).as("step 3c: refused for the target's room").isInstanceOf(DumpOverCap.class)
                    .hasMessageContaining("backup target has too little free space");
                assertThat(DumpOverCap.wordsOf(noRoom)).as("step 3c: the alert has the operator's words").isNotNull();
                assertThat(counter.get()).as("step 3c: the engine dumped nothing").isEqualTo(dumpsBefore);
                try (Stream<Path> files = Files.walk(target.root())) {
                    assertThat(files.filter(Files::isRegularFile).count()).as("step 3c: nothing was stored")
                        .isEqualTo(artifactsBefore);
                }
                Row refused = DatabaseBackups.latestAttemptOf(List.of((Integer) bulky.get(DatabaseModel.ID)))
                    .get((Integer) bulky.get(DatabaseModel.ID));
                assertThat((String) refused.get(DatabaseDumpModel.STATUS)).as("step 3c: the attempt is FAILED")
                    .isEqualTo(BackupStatus.FAILED.key());
                assertThat((String) refused.get(DatabaseDumpModel.ERROR))
                    .contains("backup target has too little free space");
                assertThat(DatabaseBackups.failureOf(refused).key()).as("step 3c: a tenant reads the safe words")
                    .isEqualTo("database_backup_check");

                // 4. A failed dump leaves a FAILED row with its reason and no artifact, and lists nothing.
                assertThat(DatabaseBackups.attempt(service, "brokendump", InstanceOperationLock.Contention.QUEUE)
                        .told())
                    .as("step 4: the failure is named")
                    .contains("pg_dump exited 1");
                Row failed = Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.DATABASE_ID.eq(broken.get(DatabaseModel.ID))).first();
                assertThat((String) failed.get(DatabaseDumpModel.STATUS)).isEqualTo(BackupStatus.FAILED.key());
                assertThat((String) failed.get(DatabaseDumpModel.ERROR)).as("step 4: stored as plain text, as before")
                    .contains("pg_dump exited 1");
                assertThat(DatabaseBackups.causeOf(failed).key()).as("step 4: the administrator reads the cause")
                    .contains("pg_dump exited 1");
                assertThat(DatabaseBackups.failureOf(failed).key()).as("step 4: a tenant the safe words")
                    .isEqualTo("database_backup_check");
                assertThat(DatabaseBackups.stored(broken.get(DatabaseModel.ID))).as("step 4: never listed").isEmpty();

                // 4b. (R10 Q5) A dump its engine ended under it, saying nothing (it was recreated while the dump ran):
                //     answered and recorded in a sentence naming the database and the server that runs it, never
                //     "failed (exit 128): ". Red on eb5e8894.
                Throwable cutOff = catchThrowable(() -> DatabaseBackups.backUp(service, "endeddump",
                    InstanceOperationLock.Contention.QUEUE));
                String endedCode = RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID,
                    String.valueOf((Object) ended.get(DatabaseModel.ID)));
                assertThat(cutOff instanceof Violations words ? MicrocopyText.say(words.all().getFirst().message())
                        : String.valueOf(cutOff))
                    .as("step 4b: THE ASSERTION, the database and the server that runs it, in a sentence")
                    .contains("The dump of endeddump stopped before it finished")
                    .contains("endeddump (" + endedCode + ")").doesNotContain("exit").doesNotContain("hohenheim-");
                Row endedRow = Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.DATABASE_ID.eq(ended.get(DatabaseModel.ID))).first();
                assertThat(List.of(String.valueOf((Object) endedRow.get(DatabaseDumpModel.STATUS)),
                        HohenheimViolations.storedText(String.valueOf((Object) endedRow.get(DatabaseDumpModel.ERROR)))))
                    .as("step 4b: its row failed, its reason the same sentence")
                    .satisfies(row -> assertThat(row.get(0)).isEqualTo(BackupStatus.FAILED.key()))
                    .satisfies(row -> assertThat(row.get(1)).contains("stopped before it finished")
                        .doesNotContain("exit"));

                // 5. A dump of another kind is refused before anything is dumped or overwritten.
                setEngine(dumpId, DatabaseModel.ENGINE_REDIS);
                long rowsBefore = Models.get(DatabaseDumpModel.class).find().count();
                Throwable mismatch = catchThrowable(() -> DatabaseRestores.restoreInPlace(service, dumpId));
                assertThat(mismatch).as("step 5: refused by the kind reason")
                    .isInstanceOfSatisfying(DomainRefusal.class, refusal ->
                        assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_KIND_MISMATCH)).isTrue());
                assertThat(Models.get(DatabaseDumpModel.class).find().count()).as("step 5: no pre-restore dump either")
                    .isEqualTo(rowsBefore);
                setEngine(dumpId, DatabaseModel.ENGINE_POSTGRES);

                // 6. A tampered artifact is refused whole, before the pre-restore dump.
                List<String> loadedBefore = service.loaded();
                byte[] tampered = Arrays.copyOf(stored, stored.length);
                tampered[tampered.length - 1] ^= 0x01;
                Files.write(artifact, tampered);
                assertThatThrownBy(() -> DumpTargetFixture.restoredText(dump))
                    .as("step 6: the checksum refuses it").hasMessageContaining("checksum");
                assertThat(catchThrowable(() -> DatabaseRestores.restoreInPlace(service,
                        dump.get(DatabaseDumpModel.ID))))
                    .as("step 6: the restore refuses it as unusable").isInstanceOfSatisfying(DomainRefusal.class,
                        refusal -> assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE)).isTrue());
                assertThat(Models.get(DatabaseDumpModel.class).find().count()).isEqualTo(rowsBefore);

                // 6a. The same artifact under a row whose checksum matches it (a row written for a bad artifact): the
                //     verifying pass reads it to its GCM tag and refuses it there, before a byte of it reaches the
                //     engine and before the pre-restore dump.
                Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(dumpId))
                    .assign(DatabaseDumpModel.SHA256, SecureTokens.sha256Hex(artifact)).updateAll();
                assertThatThrownBy(() -> DumpTargetFixture.restoredText(Models.get(DatabaseDumpModel.class)
                    .findById(dumpId))).hasMessageContaining("fails authentication");
                assertThat(catchThrowable(() -> DatabaseRestores.restoreInPlace(service, dumpId)))
                    .as("step 6a: THE ASSERTION, refused by its tag").isInstanceOfSatisfying(DomainRefusal.class,
                        refusal -> {
                            assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE)).isTrue();
                            assertThat(((Microcopy) refusal.words().args().get("reason")).key())
                                .isEqualTo("database_dump_failed_check");
                            assertThat(refusal.isFinalReport()).isTrue();
                            assertThat(refusal.getCause()).as("only the sanitized refusal backs the final report")
                                .isInstanceOfSatisfying(DomainRefusal.class, original -> {
                                    assertThat(original.reason()).isEqualTo(refusal.reason());
                                    assertThat(original.words()).isEqualTo(refusal.words());
                                    assertThat(original.getCause()).isNull();
                                });
                        });
                assertThat(service.loaded()).as("step 6a: nothing reached the engine").isEqualTo(loadedBefore);
                assertThat(Models.get(DatabaseDumpModel.class).find().count()).as("step 6a: no pre-restore dump")
                    .isEqualTo(rowsBefore);

                // 7. A missing artifact is refused the same way, naming that it is missing.
                Files.delete(artifact);
                Throwable missing = catchThrowable(() -> DatabaseRestores.restoreToNew(service,
                    dump.get(DatabaseDumpModel.ID), "dumpshop-copy"));
                assertThat(missing).as("step 7: refused as unusable").isInstanceOfSatisfying(DomainRefusal.class,
                    refusal -> {
                        assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE)).isTrue();
                        assertThat(MicrocopyText.say(refusal.words())).contains("missing from its backup target");
                    });
                assertThat(Models.get(DatabaseModel.class).findByName("dumpshop-copy"))
                    .as("step 7: no database was created for it").isNull();

                // 8. Retention keeps the newest two complete dumps; an older one leaves the target with its row.
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, 2);
                Row second = DatabaseBackups.backUp(service, "dumpshop");
                Row third = DatabaseBackups.backUp(service, "dumpshop");
                assertThat(DatabaseBackups.stored(shopId)).extracting(DatabaseBackups.Stored::id)
                    .as("step 8: the newest two, newest first")
                    .containsExactly((Integer) third.get(DatabaseDumpModel.ID),
                        (Integer) second.get(DatabaseDumpModel.ID));
                assertThat(Models.get(DatabaseDumpModel.class).findById(dump.get(DatabaseDumpModel.ID)))
                    .as("step 8: the oldest row is gone").isNull();
                assertThat(DatabaseBackups.newest(shopId)).extracting(DatabaseBackups.Stored::id)
                    .isEqualTo(third.get(DatabaseDumpModel.ID));

                // 8b. A database with a storage and a number kept of its own (board FO128 screen 5b): its dump goes
                //     there, never to the server's default; it keeps its own three where the server keeps two; the
                //     restore's fetch reads the dump from that storage; the storage it chose cannot be deleted.
                try (DumpTargetFixture own = DumpTargetFixture.install("dump-own-target")) {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, target.name());
                    Integer ownId = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
                        .where(BackupTargetModel.NAME.eq(own.name())).first()).get(BackupTargetModel.ID);
                    Row chosen = Objects.requireNonNull(Models.get(DatabaseModel.class).findById(shopId));
                    chosen.set(DatabaseModel.BACKUP_TARGET_ID, ownId);
                    chosen.set(DatabaseModel.DUMPS_KEPT, 3);
                    Models.get(DatabaseModel.class).save(chosen);
                    assertThat(DatabaseBackups.targetNameFor(chosen)).as("step 8b: its own storage")
                        .isEqualTo(own.name());
                    Row fourth = DatabaseBackups.backUp(service, "dumpshop");
                    assertThat((Integer) fourth.get(DatabaseDumpModel.TARGET_ID)).as("step 8b: stored on its own")
                        .isEqualTo(ownId);
                    assertThat(Files.exists(own.artifactOf(fourth))).as("step 8b: the artifact is there").isTrue();
                    assertThat(Files.exists(target.artifactOf(fourth))).as("step 8b: and not on the default")
                        .isFalse();
                    assertThat(DatabaseBackups.stored(shopId)).extracting(DatabaseBackups.Stored::id)
                        .as("step 8b: its own three kept, where the server keeps two")
                        .containsExactly((Integer) fourth.get(DatabaseDumpModel.ID),
                            (Integer) third.get(DatabaseDumpModel.ID), (Integer) second.get(DatabaseDumpModel.ID));
                    assertThat(DumpTargetFixture.restoredText(fourth))
                        .as("step 8b: the restore reads it from its own storage").startsWith(DumpTargetFixture.DUMP_SQL);
                    Row ownRow = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(ownId));
                    Models.get(DatabaseDumpModel.class).find()
                        .where(DatabaseDumpModel.ID.eq((Integer) fourth.get(DatabaseDumpModel.ID))).delete();
                    assertThat(catchThrowable(() -> Models.get(BackupTargetModel.class).delete(ownRow)))
                        .as("step 8b: chosen by a database, the storage refuses its deletion, counting a database")
                        .isInstanceOfSatisfying(Violations.class, chosenBy -> {
                            assertThat(chosenBy.all().get(0).message().key()).isEqualTo("backup_target_database_own");
                            assertThat(((Microcopy) chosenBy.all().get(0).message().args().get("databases")).key())
                                .as("step 8b: as databases, not apps")
                                .isEqualTo(HohenheimCounts.of("databases", 1).key());
                        });
                    chosen.set(DatabaseModel.BACKUP_TARGET_ID, null);
                    chosen.set(DatabaseModel.DUMPS_KEPT, null);
                    Models.get(DatabaseModel.class).save(chosen);
                }

                // 9. The database deleted: its dumps stay listed, and an in-place restore says the source is gone.
                HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.ID.eq(shopId));
                assertThat(DatabaseBackups.stored(shopId)).as("step 9: a dump outlives its database").hasSize(2);
                assertThat(catchThrowable(() -> DatabaseRestores.restoreInPlace(service,
                        third.get(DatabaseDumpModel.ID))))
                    .isInstanceOfSatisfying(DomainRefusal.class, refusal ->
                        assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_SOURCE_GONE)).isTrue());
            }
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, previousRetention);
            Models.get(DatabaseDumpModel.class).find().delete();
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.in(List.of("dumpshop",
                "bulkyhdbone", "bulkyhdbtwo")));
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("brokendump"));
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("endeddump"));
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("bulkyshop"));
        }
    }

    /**
     * A storage is a record a person adds, of any kind the storage layer offers: a kind registered by this test alone
     * is offered on the storage form with no other change; a dump goes to an SFTP server and back; a stored row keeps
     * the kind it was written with; a name a settings mount holds, a tenant's storage aimed at a private address and
     * a server whose key is not pinned yet are refused before anything is saved.
     */
    @Test
    void aDumpGoesToTheStorageAPersonDeclaredOfAnyKindOnOffer() throws Exception {
        DatabaseService service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        DumpTargetFixture.databaseRow("sftpshop", DatabaseModel.ENGINE_POSTGRES);
        SftpTestServer server = SftpTestServer.shared();
        String previous = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_TARGET);
        CrateKind crate = new CrateKind();
        try {
            // 1. A fourth kind registered here alone is offered by the storage's kind field, its form its own.
            assertThat(BackupTargetModel.KIND.getValues()).as("step 1: not offered yet")
                .doesNotContainKey(CrateKind.ID.toString());
            StorageKinds.register(crate);
            assertThat(BackupTargetModel.KIND.getValues()).as("step 1: offered with no change in Hohenheim")
                .containsKey(CrateKind.ID.toString())
                .containsKey(SftpStorageKind.ID.toString())
                .containsKey(LocalFolderStorageKind.ID.toString());

            try (OutboundFixture ignored = server.route()) {
                // 2. An SFTP storage whose server key is not pinned yet is not saved: the refusal proposes the key the
                //    server presented for the settings entry the kind names.
                Row unpinned = sftpRow("sftp-unpinned", server, server.freshFolder("dumps"), null);
                assertThat(catchThrowable(() -> BackupTargetParts.judgeBeforeSave(unpinned, StorageOwner.OPERATOR)))
                    .as("step 2: asked to confirm the key").isInstanceOfSatisfying(Violations.class, refused ->
                        assertThat(Objects.requireNonNull(refused.all().get(0).proposal(), "a proposal"))
                            .extracting(Proposal::path, Proposal::value)
                            .containsExactly("settings.host_key", server.hostKey()));

                // 3. Pinned, it passes, and a dump lands on the SFTP server, verified there, and comes back whole.
                String folder = server.freshFolder("dumps");
                Row storage = sftpRow("sftp-dumps", server, folder, server.hostKey());
                BackupTargetParts.judgeBeforeSave(storage, StorageOwner.OPERATOR);
                Models.get(BackupTargetModel.class).save(storage);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, "sftp-dumps");
                Row dump = DatabaseBackups.backUp(service, "sftpshop");
                assertThat((String) dump.get(DatabaseDumpModel.STATUS)).as("step 3: complete")
                    .isEqualTo(BackupStatus.COMPLETE.key());
                Path artifact = server.root().resolve(folder.substring(1))
                    .resolve(String.valueOf((Object) dump.get(DatabaseDumpModel.REMOTE_KEY)));
                assertThat(SecureTokens.sha256Hex(artifact)).as("step 3: the server holds what the row recorded")
                    .isEqualTo(dump.get(DatabaseDumpModel.SHA256));
                assertThat(DumpTargetFixture.restoredText(dump))
                    .as("step 3: the round trip is exact").isEqualTo(DumpTargetFixture.DUMP_SQL + "1);\n");
            }

            // 4. The same settings declared by a tenant, its server at a private address: refused, nothing saved.
            try (PrivateNetworkBootFixture ignored = new PrivateNetworkBootFixture();
                 OutboundFixture lan = OutboundFixture.routeResolved(SftpTestServer.HOST,
                     InetAddress.getByName("10.0.0.5"), server.port())) {
                PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
                Row tenants = sftpRow("tenant-box", server, server.freshFolder("dumps"), server.hostKey());
                assertThat(catchThrowable(() -> BackupTargetParts.judgeBeforeSave(tenants,
                        new StorageOwner.Tenant(PrincipalRef.account(UUID.randomUUID())))))
                    .as("step 4: refused for its address").isInstanceOfSatisfying(Violations.class, refused ->
                        assertThat(refused.all().get(0).message().key()).isEqualTo("backup_target_unusable"));
                assertThat(Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq("tenant-box"))
                    .count()).as("step 4: nothing saved").isZero();
            }

            // 5. A name a mount of the server's settings holds is refused, so a record never shadows that mount.
            Storages.register("settings-mount", new LocalDiskStorageAdapter(Files.createTempDirectory("mount")));
            try {
                Row shadow = Models.get(BackupTargetModel.class).createEmptyRow();
                shadow.set(BackupTargetModel.NAME, "settings-mount");
                shadow.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
                shadow.set(BackupTargetModel.SETTINGS, Map.of("folder", Files.createTempDirectory("shadow")
                    .toString()));
                assertThat(catchThrowable(() -> BackupTargetParts.judgeBeforeSave(shadow, StorageOwner.OPERATOR)))
                    .as("step 5: the name is taken").isInstanceOfSatisfying(Violations.class, refused ->
                        assertThat(refused.all().get(0).message().key()).isEqualTo("backup_target_name_taken"));
            } finally {
                Storages.unregister("settings-mount");
            }

            // 6. A row stored before storages keeps its stored kind: it is read as the folder kind, never rewritten.
            try (DumpTargetFixture legacy = DumpTargetFixture.install("legacy-folder")) {
                Row row = Models.get(BackupTargetModel.class).find()
                    .where(BackupTargetModel.NAME.eq(legacy.name())).first();
                assertThat(HohenheimStorages.kindOf(row)).as("step 6: read as the folder kind")
                    .isEqualTo(LocalFolderStorageKind.ID);
                assertThat((String) DatabaseBackups.backUp(service, "sftpshop").get(DatabaseDumpModel.STATUS))
                    .as("step 6: and a dump to it completes").isEqualTo(BackupStatus.COMPLETE.key());
            }
        } finally {
            StorageKindRegistry.REGISTRY.remove(CrateKind.ID);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, previous == null ? "" : previous);
            Models.get(DatabaseDumpModel.class).find().delete();
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq("sftp-dumps")).delete();
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("sftpshop"));
        }
    }

    /** @return an unsaved SFTP storage row on the test server's folder, its key pinned or not */
    private static Row sftpRow(String name, SftpTestServer server, String folder, String hostKey) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("host", SftpTestServer.HOST);
        settings.put("folder", folder);
        settings.put("user", SftpTestServer.USER);
        settings.put("sign_in", SftpStorageKind.SIGN_IN_PASSWORD);
        settings.put("password", SftpTestServer.PASSWORD);
        settings.put("host_key", hostKey);
        Row row = Models.get(BackupTargetModel.class).createEmptyRow();
        row.set(BackupTargetModel.NAME, name);
        row.set(BackupTargetModel.KIND, SftpStorageKind.ID.toString());
        row.set(BackupTargetModel.SETTINGS, settings);
        return row;
    }

    /** A fourth kind, known to this test alone: a folder, offered beside the storage layer's own kinds. */
    private static final class CrateKind implements StorageKind<LocalDiskStorageAdapter> {

        static final Identifier ID = HohenheimIds.id("storage_test_crate");

        private final Schema schema = new Schema();
        private Runnable onOpen = () -> {};

        CrateKind() {
            this.schema.addField(StringField.builder().name("folder").label(Microcopy.literal("Folder")).required()
                .build());
        }

        @Override
        public @NonNull Identifier typeId() {
            return ID;
        }

        @Override
        public @NonNull MicrocopyScope labelScope() {
            return StorageKinds.COPY;
        }

        @Override
        public @NonNull String getDisplayName() {
            return "Crate";
        }

        @Override
        public @NonNull Microcopy getDescription() {
            return Microcopy.literal("A folder in a crate.");
        }

        @Override
        public int position() {
            return 50;
        }

        @Override
        public @NonNull Schema getSchema() {
            return this.schema;
        }

        @Override
        public @NonNull List<URI> addresses(@NonNull Map<String, Object> settings) {
            return List.of();
        }

        @Override
        public @NonNull LocalDiskStorageAdapter open(@NonNull String name, @NonNull Map<String, Object> settings,
                                                     @NonNull OutboundUrlGuard guard) {
            onOpen.run();
            return new LocalDiskStorageAdapter(Path.of((String) settings.get("folder")));
        }

        @Override
        public @NonNull List<StorageFact> facts(@NonNull Map<String, Object> settings) {
            return List.of(new StorageFact(Microcopy.literal("Folder"), (String) settings.get("folder")));
        }
    }

    @Test
    void aReusedNameDoesNotRedirectEitherInPlaceRestore() throws Exception {
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        String name = "reusedshop";
        Row original = DumpTargetFixture.databaseRow(name, DatabaseModel.ENGINE_POSTGRES);
        CrateKind crate = new CrateKind();
        StorageKinds.register(crate);
        try (DumpTargetFixture target = DumpTargetFixture.install("staging-race")) {
            // 1. The source still exists at selection. Opening storage to fetch its dump replaces it under us.
            int dumpId = DatabaseBackups.backUp(service, name).get(DatabaseDumpModel.ID);
            Row storage = Models.get(BackupTargetModel.class).findById(target.targetId());
            storage.set(BackupTargetModel.KIND, CrateKind.ID.toString());
            storage.set(BackupTargetModel.SETTINGS, Map.of("folder", target.root().toString()));
            Models.get(BackupTargetModel.class).save(storage);
            crate.onOpen = () -> {
                assertThat(HardDeletes.row(Models.get(DatabaseModel.class), original)).isTrue();
                Row replacement = DumpTargetFixture.databaseRow(name, DatabaseModel.ENGINE_POSTGRES);
                assertThat((Integer) replacement.get(DatabaseModel.ID)).isNotEqualTo(original.get(DatabaseModel.ID));
            };
            assertChanged(catchThrowable(() -> DatabaseRestores.restoreInPlace(service, dumpId)));

            // 2. A file staged for the same original selection must not even announce the start of replacement.
            Path file = DatabaseBackups.stagingDirectory("upload-").resolve("upload.sql");
            Files.writeString(file, "CREATE TABLE incoming (id integer);\n");
            AtomicInteger announced = new AtomicInteger();
            assertChanged(catchThrowable(() -> DatabaseRestores.restoreOutsideInPlace(service, original,
                new DatabaseRestores.OutsideDump.Staged(file), announced::incrementAndGet)));
            assertThat(announced.get()).isZero();
            assertThat(Files.exists(file)).isFalse();
            assertThat(service.staged()).as("only the original backup, no safety dumps").hasSize(1);
            assertThat(service.loaded()).isEmpty();
        } finally {
            StorageKindRegistry.REGISTRY.remove(CrateKind.ID);
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq(name));
        }
    }

    private static void assertChanged(Throwable failure) {
        assertThat(failure).isInstanceOfSatisfying(Violations.class, refused ->
            assertThat(refused.all().getFirst().message().key()).isEqualTo("database_target_changed"));
    }

    @Test
    void aMongoClientReportingLostDocumentsCannotCompleteARestore() throws Exception {
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        String name = "partialmongo";
        Row database = DumpTargetFixture.databaseRow(name, DatabaseModel.ENGINE_MONGO);
        byte[] archive = Files.readAllBytes(DumpTargetFixture.MONGO_ARCHIVES.resolve("one-database.archive"));
        ScriptedDumpDocker client = new ScriptedDumpDocker(archive);
        service.restoreClient = client;
        try (DumpTargetFixture target = DumpTargetFixture.install("mongo-result")) {
            // 1. Only the recognised document counts survive a successful load.
            String success = "3 document(s) restored successfully. 0 document(s) failed to restore.";
            client.restoreResult = new DockerClient.ExecResult(0, "", "fixture-secret " + success);
            assertThat(restoreUpload(service, name, archive).clientSaid()).isEqualTo(success);
            assertThat(client.commands.getLast().get(2)).contains("mongorestore", "--stopOnError", "--drop",
                "--nsInclude", "--nsFrom", "--nsTo");
            int first = DatabaseBackups.newest(database.get(DatabaseModel.ID)).id();

            // 2. A partial load followed by another line and exit zero still names the fresh recovery dump.
            client.restoreResult = new DockerClient.ExecResult(0, "",
                "2 document(s) restored successfully. 1 document(s) failed to restore.\nfinished\n");
            Throwable partial = catchThrowable(() -> DatabaseRestores.restoreInPlace(service, first));
            int before = DatabaseBackups.newest(database.get(DatabaseModel.ID)).id();
            assertThat(before).isGreaterThan(first);
            assertThat(target.artifactOf(Models.get(DatabaseDumpModel.class).findById(before))).isRegularFile();
            assertThat(partial).isInstanceOfSatisfying(DomainRefusal.class, refused -> {
                assertThat(refused.is(HohenheimRefusalReason.DATABASE_RESTORE_FAILED)).isTrue();
                assertThat(refused.isFinalReport()).as("the client confirmed failed documents").isTrue();
                assertThat(refused.words().key()).isEqualTo("database_restore_failed_dropped_detail");
                assertThat(refused.words().args().get("dump")).isEqualTo(String.valueOf(before));
                assertThat(MicrocopyText.say(refused.words())).contains("some documents could not be restored");
            });

            // 3. Even a failed command quoting data names only the recovery dump and safe next steps.
            client.restoreResult = new DockerClient.ExecResult(1, "", "fixture-secret");
            assertThat(catchThrowable(() -> DatabaseRestores.restoreInPlace(service, first)))
                .isInstanceOfSatisfying(DomainRefusal.class, refused -> {
                    assertThat(refused.getMessage() + MicrocopyText.say(refused.words()))
                        .contains("Check the dump format").doesNotContain("fixture-secret");
                    assertThat(refused.words().args().get("dump")).isEqualTo(String.valueOf(
                        DatabaseBackups.newest(database.get(DatabaseModel.ID)).id()));
                });
        } finally {
            HardDeletes.row(Models.get(DatabaseModel.class), database);
        }
    }

    @Test
    void anInPlaceRestoreDumpsFirstUnderTheContentLockAndAFailedLoadSaysWhatItLeft() throws Exception {
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        Row lockshop = DumpTargetFixture.databaseRow("lockshop", DatabaseModel.ENGINE_POSTGRES);
        DumpTargetFixture.databaseRow("halfwaypg", DatabaseModel.ENGINE_POSTGRES);
        Row mysql = DumpTargetFixture.databaseRow("halfwaymy", DatabaseModel.ENGINE_MYSQL);
        Integer previousRetention = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, 10);
        try (DumpTargetFixture target = DumpTargetFixture.install("dump-restore-test")) {
            // 1. A dump runs inside the database's content lock (the scripted engine refuses to run outside it), in a
            //    staging area only its owner can enter.
            Row dump = DatabaseBackups.backUp(service, "lockshop");
            assertThat((String) dump.get(DatabaseDumpModel.STATUS)).as("step 1: dumped under the lock")
                .isEqualTo(BackupStatus.COMPLETE.key());
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(DatabaseBackups.stagingRoot())))
                .as("step 1: the staging area is its owner's alone").isEqualTo("rwx------");
            int dumpId = dump.get(DatabaseDumpModel.ID);

            // 2. In place: a fresh dump first, then the load, under the lock, streamed from the stored artifact: its
            //    staging held that owner-only artifact alone while the engine loaded it, never a plain dump.
            DatabaseRestores.Restored restored = DatabaseRestores.restoreInPlace(service, dumpId);
            Row before = restored.record();
            Microcopy done = HohenheimMicrocopy.DATABASE_DUMP.of("dump_restored_in_place");
            assertThat(restored.line(done)).as("step 2: a client that said nothing adds nothing to the run's line")
                .isSameAs(done);
            assertThat((Integer) before.get(DatabaseDumpModel.ID)).as("step 2: the pre-restore dump is newer")
                .isGreaterThan(dumpId);
            assertThat((String) before.get(DatabaseDumpModel.STATUS)).isEqualTo(BackupStatus.COMPLETE.key());
            assertThat(service.loaded()).as("step 2: the stored dump was loaded")
                .containsExactly("lockshop: " + DumpTargetFixture.DUMP_SQL + "1);\n");
            assertThat(service.loadStaging()).as("step 2: THE ASSERTION, no plaintext staged during the load")
                .containsExactly(List.of("dump.hdb rw-------"));

            // 3. The Restore tab's upload, as restore_database_from_file runs it, is the same in-place restore: its own
            //    fresh dump first, then the load.
            Row beforeUpload = restoreUpload(service, "lockshop", "CREATE TABLE uploaded (x integer);\n").record();
            assertThat((Integer) beforeUpload.get(DatabaseDumpModel.ID)).as("step 3: the upload dumped first")
                .isGreaterThan((Integer) before.get(DatabaseDumpModel.ID));
            assertThat(service.loaded()).as("step 3: then loaded the upload")
                .endsWith("lockshop: CREATE TABLE uploaded (x integer);\n");

            // 3a. A client notice quoting input is not part of a successful run.
            DumpTargetFixture.databaseRow("talkingshop", DatabaseModel.ENGINE_POSTGRES);
            Microcopy told = restoreUpload(service, "talkingshop", "CREATE TABLE said (x integer);\n").line(done);
            assertThat(told).as("step 3a: no raw client output").isEqualTo(done);

            // 3b. An upload that creates or connects to a database of its own (pg_dump --create, pg_dumpall) is
            //     refused by name before the pre-restore dump, and nothing is loaded.
            List<String> loadedBefore = service.loaded();
            int dumpsBefore = DatabaseBackups.stored(lockshop.get(DatabaseModel.ID)).size();
            for (String header : List.of("CREATE DATABASE appdb WITH TEMPLATE = template0 ENCODING = 'UTF8';\n",
                    "SET default_transaction_read_only = off;\n\\connect template1\n")) {
                String whole = "--\n-- PostgreSQL database dump\n--\n" + header + "CREATE TABLE whole (x integer);\n";
                assertThat(catchThrowable(() -> restoreUpload(service, "lockshop", whole)))
                    .as("step 3b: refused as a whole-server dump").isInstanceOfSatisfying(DomainRefusal.class,
                        refusal -> {
                            assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_WHOLE_SERVER)).isTrue();
                            assertThat(refusal.words().key()).isEqualTo("database_dump_whole_server_detail");
                            assertThat(String.valueOf(refusal.words().args().get("statement")))
                                .as("step 3b: quoting the uploader's own statement").isNotBlank()
                                .isNotEqualTo("null");
                        });
            }
            assertThat(DatabaseBackups.stored(lockshop.get(DatabaseModel.ID))).as("step 3b: no pre-restore dump")
                .hasSize(dumpsBefore);
            assertThat(service.loaded()).as("step 3b: nothing loaded").isEqualTo(loadedBefore);

            // 3b2. A Mongo database takes a mongodump archive of ONE database: a file that is no archive, and an
            //      archive of a whole server (real mongodump 100.20.1 output), are refused by name before the
            //      pre-restore dump, and nothing is loaded.
            Row mongoshop = DumpTargetFixture.databaseRow("mongoshop", DatabaseModel.ENGINE_MONGO);
            assertThat(catchThrowable(() -> restoreUpload(service, "mongoshop", "CREATE TABLE x (y integer);\n")))
                .as("step 3b2: an SQL text is no mongodump archive").isInstanceOfSatisfying(DomainRefusal.class,
                    refusal -> {
                        assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE)).isTrue();
                        assertThat(((Microcopy) refusal.words().args().get("reason")).key())
                            .isEqualTo("database_dump_not_mongodump");
                    });
            byte[] wholeServer = Files.readAllBytes(DumpTargetFixture.MONGO_ARCHIVES.resolve("whole-server.archive"));
            assertThat(catchThrowable(() -> restoreUpload(service, "mongoshop", wholeServer)))
                .as("step 3b2: an archive of four databases is a whole server").isInstanceOfSatisfying(
                    DomainRefusal.class, refusal -> {
                        assertThat(refusal.is(HohenheimRefusalReason.DATABASE_DUMP_WHOLE_SERVER)).isTrue();
                        assertThat(refusal.words().key()).isEqualTo("database_dump_several_databases_detail");
                        assertThat(String.valueOf(refusal.words().args().get("count"))).isEqualTo("4");
                        assertThat(refusal.getMessage()).isEqualTo("the dump for mongoshop holds 4 databases");
                        assertThat(MicrocopyText.say(refusal.words())).contains("--db").doesNotContain("srcdb");
                    });
            assertThat(DatabaseBackups.stored(mongoshop.get(DatabaseModel.ID))).as("step 3b2: no pre-restore dump")
                .isEmpty();
            assertThat(service.loaded()).as("step 3b2: nothing loaded").isEqualTo(loadedBefore);

            // 3c. An ephemeral database whose engine restores by restart is refused before its pre-restore dump.
            Row ephemeral = DumpTargetFixture.databaseRow("ephemeralredis", DatabaseModel.ENGINE_REDIS);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(ephemeral.get(DatabaseModel.ID)))
                .assign(DatabaseModel.EPHEMERAL, true).updateAll();
            assertThat(catchThrowable(() -> restoreUpload(service, "ephemeralredis",
                    "CREATE TABLE uploaded (x integer);\n")))
                .as("step 3c: refused as unsupported").isInstanceOf(UnsupportedOperationException.class);
            assertThat(DatabaseBackups.stored(ephemeral.get(DatabaseModel.ID))).as("step 3c: and nothing was dumped")
                .isEmpty();

            // 4. A PostgreSQL load runs as one transaction its stdin commits only after the dump's last byte, so its
            //    failure says the database is as it was (a load cut short rolls back too: LargeDumpStagingLiveTest).
            assertThat(ManagedDatabase.Engine.POSTGRES.restoreFromStdinCommand("appuser", "appdb", 1, null, null)
                    .get(2))
                .as("step 4: the transaction opened before the dump").startsWith("{ printf 'BEGIN;\\n';")
                .doesNotContain("--single-transaction");
            assertThat(new String(ManagedDatabase.Engine.POSTGRES.restoreTrailer(), StandardCharsets.US_ASCII))
                .as("step 4: and committed after it").isEqualTo("\nCOMMIT;\n");
            int pgDump = DatabaseBackups.backUp(service, "halfwaypg").get(DatabaseDumpModel.ID);
            assertThat(catchThrowable(() -> DatabaseRestores.restoreInPlace(service, pgDump)))
                .as("step 4: refused as rolled back").isInstanceOfSatisfying(DomainRefusal.class, refusal -> {
                    assertThat(refusal.is(HohenheimRefusalReason.DATABASE_RESTORE_FAILED)).isTrue();
                    assertThat(refusal.isFinalReport()).as("step 4: psql confirmed a script error").isTrue();
                    assertThat(refusal.words().key()).isEqualTo("database_restore_failed_unchanged_detail");
                });

            // 4b. A lost connection can follow COMMIT: keep the way back instead of claiming rollback.
            Row lost = DumpTargetFixture.databaseRow("halfwaypglost", DatabaseModel.ENGINE_POSTGRES);
            int lostDump = DatabaseBackups.backUp(service, "halfwaypglost").get(DatabaseDumpModel.ID);
            assertThat(catchThrowable(() -> DatabaseRestores.restoreInPlace(service, lostDump)))
                .isInstanceOfSatisfying(DomainRefusal.class, refusal -> {
                    assertThat(refusal.isFinalReport()).isFalse();
                    assertThat(refusal.words().args().get("dump")).isEqualTo(String.valueOf(
                        DatabaseBackups.newest(lost.get(DatabaseModel.ID)).id()));
                    assertThat(assertInterruptedHistory(refusal)).as("step 4b: COMMIT may have succeeded")
                        .startsWith("Check the contents of halfwaypglost after the restore.")
                        .contains("restore the backup taken just before it", "(#" + refusal.words().args().get("dump") + ")")
                        .doesNotContain("failed", "rolled back", "as it was");
                });

            // 5. A MySQL load drops each table before it loads it and commits as it goes: its failure says so, and
            //    names the pre-restore dump to recover from.
            int myDump = DatabaseBackups.backUp(service, "halfwaymy").get(DatabaseDumpModel.ID);
            Throwable mixed = catchThrowable(() -> DatabaseRestores.restoreInPlace(service, myDump));
            int preRestore = DatabaseBackups.newest(mysql.get(DatabaseModel.ID)).id();
            assertThat(preRestore).as("step 5: the pre-restore dump was stored").isGreaterThan(myDump);
            assertThat(mixed).as("step 5: refused as dropped table by table").isInstanceOfSatisfying(DomainRefusal.class,
                refusal -> {
                    assertThat(refusal.is(HohenheimRefusalReason.DATABASE_RESTORE_FAILED)).isTrue();
                    assertThat(refusal.isFinalReport()).as("step 5: no reply confirms the write").isFalse();
                    assertThat(refusal.words().key()).isEqualTo("database_restore_failed_dropped_detail");
                    assertThat(MicrocopyText.say(refusal.words())).as("step 5: in words that say it drops first")
                        .contains("drops each table or collection before it loads it again");
                    assertThat(refusal.words().args().get("dump")).as("step 5: naming the dump to recover from")
                        .isEqualTo(String.valueOf(preRestore));
                });

            // 6. A MongoDB whose engine runs at the old 512 MB default is refused a restore of a dump past 128 MiB
            //    before its pre-restore dump, in words naming its limit, what the dump needs and where to set it
            //    (Kumulus rehearsal, 2026-12-06: mongod OOM-killed part way); raised to what it needs, it restores.
            Row small = DumpTargetFixture.databaseRow("smallmongo", DatabaseModel.ENGINE_MONGO);
            int engine = engineContainer(small.get(DatabaseModel.ID), 512);
            Path sizable = DatabaseBackups.stagingDirectory("upload-").resolve("upload.archive");
            Files.copy(DumpTargetFixture.MONGO_ARCHIVES.resolve("one-database.archive"), sizable);
            try (RandomAccessFile grown = new RandomAccessFile(sizable.toFile(), "rw")) {
                grown.setLength(129L << 20);
            }
            List<String> loadedBeforeMemory = service.loaded();
            assertThat(catchThrowable(() -> DatabaseRestores.restoreOutsideInPlace(service, small,
                    new DatabaseRestores.OutsideDump.Staged(sizable), () -> { })))
                .as("step 6: refused for its engine's memory").isInstanceOfSatisfying(DomainRefusal.class, refusal -> {
                    assertThat(refusal.is(HohenheimRefusalReason.DATABASE_RESTORE_MEMORY_SHORT)).isTrue();
                    assertThat(refusal.isFinalReport()).as("step 6: refused before loading").isTrue();
                    assertThat(refusal.words().key()).isEqualTo("database_restore_memory_short_detail");
                    assertThat(List.of(refusal.words().args().get("cap"), refusal.words().args().get("need"),
                            refusal.words().args().get("size"), ((Microcopy) refusal.words().args().get("setting"))
                                .key()))
                        .as("step 6: THE ASSERTION, its limit, the need, the dump's size and the setting to raise")
                        .containsExactly(512L << 20, 1536L << 20, 129L << 20, "database_memory_setting_own");
                });
            assertThat(DatabaseBackups.stored(small.get(DatabaseModel.ID))).as("step 6: no pre-restore dump").isEmpty();
            assertThat(service.loaded()).as("step 6: nothing loaded").isEqualTo(loadedBeforeMemory);
            setMemory(engine, 1536);
            Path again = DatabaseBackups.stagingDirectory("upload-").resolve("upload.archive");
            Files.copy(DumpTargetFixture.MONGO_ARCHIVES.resolve("one-database.archive"), again);
            try (RandomAccessFile grown = new RandomAccessFile(again.toFile(), "rw")) {
                grown.setLength(129L << 20);
            }
            DatabaseRestores.restoreOutsideInPlace(service, small, new DatabaseRestores.OutsideDump.Staged(again),
                () -> { });
            assertThat(service.loaded()).as("step 6: at 1536 MB it is loaded").last()
                .isEqualTo("smallmongo: " + (129L << 20) + " bytes");

            // 7. A load whose engine the kernel killed for memory (exit 137, the container OOMKilled) is named as
            //    such, with the limit it was killed at and the setting to raise, never as a load that may be mixed.
            DumpTargetFixture.databaseRow("starvedmongo", DatabaseModel.ENGINE_MONGO);
            byte[] archive = Files.readAllBytes(DumpTargetFixture.MONGO_ARCHIVES.resolve("one-database.archive"));
            Throwable starved = catchThrowable(() -> restoreUpload(service, "starvedmongo", archive));
            Row starvedDatabase = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName("starvedmongo"));
            int beforeStarved = DatabaseBackups.newest(starvedDatabase.get(DatabaseModel.ID)).id();
            assertThat(starved).as("step 7: refused as killed for memory").isInstanceOfSatisfying(DomainRefusal.class,
                refusal -> {
                    assertThat(refusal.is(HohenheimRefusalReason.DATABASE_RESTORE_FAILED)).isTrue();
                    assertThat(refusal.isFinalReport()).as("step 7: confirmed OOM kill").isTrue();
                    assertThat(refusal.words().key()).as("step 7: THE ASSERTION, named as out of memory")
                        .isEqualTo("database_restore_out_of_memory_detail");
                    assertThat(List.of(refusal.words().args().get("cap"), refusal.words().args().get("dump")))
                        .as("step 7: the limit it was killed at and the pre-restore dump to go back to")
                        .containsExactly(DumpTargetFixture.Scripted.STARVED_CAP_BYTES, String.valueOf(beforeStarved));
                    assertThat(refusal.getMessage()).contains("for want of memory").contains("OOMKilled");
                });
            for (Throwable failure : List.of(mixed, starved)) {
                Row history = Models.get(OperationRunModel.class).createEmptyRow();
                history.set(OperationRunModel.OUTCOME, StoredRefusalWords.store(failure));
                history.set(OperationRunModel.ERROR, "fixture-secret");
                RestoreRunWords.read(history);
                Microcopy recorded = StoredRefusalWords.read(history.get(OperationRunModel.OUTCOME));
                Microcopy original = ((DomainRefusal) failure).words();
                assertThat(recorded.key()).as("step 7: history names how the load ended").isEqualTo(original.key());
                assertThat(recorded.args().asMap()).as("step 7: recovery point survives history")
                    .containsEntry("dump", original.args().get("dump"))
                    .containsEntry("before", original.args().get("before"));
                assertThat((String) history.get(OperationRunModel.ERROR)).isNull();
                if (failure == mixed) {
                    assertThat(assertInterruptedHistory((DomainRefusal) failure))
                        .contains("Check the contents of halfwaymy").doesNotContain("failed part way");
                }
            }

            // 8. The cap on an outside dump counts what a .gz unpacks to (Kumulus rehearsal: a 231 MB .gz refused as
            //    "grew past the 2 GB"): the refusal says so, naming the file's own size and the unpacked limit.
            Integer previousCap = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.MAX_DUMP_MB);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.MAX_DUMP_MB, 1);
            try {
                Path packed = DatabaseBackups.stagingDirectory("upload-").resolve("upload.sql.gz");
                try (OutputStream gzip = new GZIPOutputStream(Files.newOutputStream(packed))) {
                    byte[] line = "INSERT INTO things VALUES (1);\n".getBytes(StandardCharsets.UTF_8);
                    for (int at = 0; at < (2 << 20) / line.length; at++) gzip.write(line);
                }
                long packedBytes = Files.size(packed);
                assertThat(catchThrowable(() -> DatabaseRestores.restoreOutsideInPlace(service, lockshop,
                        new DatabaseRestores.OutsideDump.Staged(packed), () -> { })))
                    .as("step 8: refused for its unpacked size").isInstanceOfSatisfying(DomainRefusal.class,
                        refusal -> {
                            Microcopy reason = (Microcopy) refusal.words().args().get("reason");
                            assertThat(reason.key()).as("step 8: THE ASSERTION, in the unpacked size's words")
                                .isEqualTo("dump_unpacked_over_cap");
                            assertThat(List.of(reason.args().get("packed"), reason.args().get("cap")))
                                .as("step 8: the .gz file's own size and the unpacked limit")
                                .containsExactly(packedBytes, 1L << 20);
                        });
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.MAX_DUMP_MB, previousCap);
            }
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, previousRetention);
            Models.get(DatabaseDumpModel.class).find().delete();
            for (Row engineRow : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq("smallmongo-engine")).all()) {
                OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
                    engineRow.get(InstanceModel.GENERATED_FOR_ID),
                    () -> HardDeletes.row(Models.get(InstanceModel.class), engineRow));
            }
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.in(List.of("lockshop", "talkingshop",
                "halfwaypg", "halfwaypglost", "halfwaymy", "ephemeralredis", "mongoshop", "smallmongo", "starvedmongo")));
        }
    }

    private static String assertInterruptedHistory(DomainRefusal failure) {
        DomainRefusal unknown = RefusalReports.interrupted("restore", failure);
        DomainRefusal replay = RefusalReports.replayInterruption(RefusalReports.storeInterruption(unknown), "restore");
        Row history = Models.get(OperationRunModel.class).createEmptyRow();
        history.set(OperationRunModel.STATUS, OperationRunStatus.ABANDONED.storageKey());
        history.set(OperationRunModel.OUTCOME, StoredRefusalWords.line(Microcopy.concat(
            replay.shown(), Microcopy.literal("fixture-secret"))));
        RestoreRunWords.read(history);
        Microcopy recorded = StoredRefusalWords.read(history.get(OperationRunModel.OUTCOME));
        // The tenant's projection keeps the safe instructions; a raw cause an operator read beside them is left out.
        Microcopy kept = recorded.parts().getFirst();
        assertThat(List.of(kept.key(), String.valueOf(kept.args().get("name"))))
            .as("safe recovery instructions survive replay")
            .containsExactly(failure.words().key(), String.valueOf(failure.words().args().get("name")));
        assertThat(recorded.parts()).hasSize(3);
        assertThat(recorded.parts().getLast()).isEqualTo(ZenitRefusalReason.OUTCOME_UNKNOWN.message());
        return MicrocopyText.say(recorded);
    }

    @Test
    void aFailedRestoreIntoANewDatabaseRemovesWhatItCreatedOrSaysItCouldNot() throws Exception {
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        Row source = DumpTargetFixture.databaseRow("newsource", DatabaseModel.ENGINE_POSTGRES);
        try (DumpTargetFixture target = DumpTargetFixture.install("dump-new-test")) {
            int dumpId = DatabaseBackups.backUp(service, "newsource").get(DatabaseDumpModel.ID);

            // 1. A provision that fails after its record exists leaves no record holding the name.
            assertThat(catchThrowable(() -> DatabaseRestores.restoreToNew(service, dumpId, "unprovisionable-copy")))
                .as("step 1: the provision's failure is the answer").hasMessageContaining("restore into new database failed")
                .isInstanceOfSatisfying(DomainRefusal.class, refusal -> assertThat(refusal.isFinalReport()).isTrue());
            assertThat(Models.get(DatabaseModel.class).findByName("unprovisionable-copy"))
                .as("step 1: nothing blocks the name").isNull();

            // 2. A failed load whose cleanup fails too is refused naming both.
            Throwable stuck = catchThrowable(() -> DatabaseRestores.restoreToNew(service, dumpId, "stuck-copy"));
            assertThat(stuck).as("step 2: the cleanup's failure is surfaced").isInstanceOfSatisfying(
                DomainRefusal.class, refusal -> {
                    assertThat(refusal.is(HohenheimRefusalReason.DATABASE_RESTORE_FAILED)).isTrue();
                    assertThat(refusal.isFinalReport()).as("step 2: teardown was not confirmed").isFalse();
                    assertThat(assertInterruptedHistory(refusal)).contains("Check whether stuck-copy still exists");
                    assertThat(refusal.words().key()).isEqualTo("database_restore_new_cleanup_failed_detail");
                    assertThat(MicrocopyText.say(refusal.words())).contains("removal was not confirmed")
                        .contains("the daemon did not answer").contains("psql exited 3");
                    assertThat(refusal.getSuppressed()).isEmpty();
                });

            // 3. A name another record holds is refused by the create itself, and that record survives with what it
            //    holds: the cleanup acts on the record this restore created, never on the name.
            Row copy = DatabaseRestores.restoreToNew(service, dumpId, "fresh-copy").record();
            assertThat(service.loaded()).as("step 3 anchor: the first copy was loaded")
                .containsExactly("fresh-copy: " + DumpTargetFixture.DUMP_SQL + "1);\n");
            for (String taken : List.of("fresh-copy", "newsource")) {
                Throwable clash = catchThrowable(() -> DatabaseRestores.restoreToNew(service, dumpId, taken));
                assertThat(clash).as("step 3: a second restore into %s is refused by name", taken)
                    .isInstanceOfSatisfying(Violations.class, refused ->
                        assertThat(refused.all().get(0).message().key()).isEqualTo("database_name_taken"));
            }
            assertThat((Integer) Models.get(DatabaseModel.class).findByName("fresh-copy").get(DatabaseModel.ID))
                .as("step 3: the existing copy survives").isEqualTo(copy.get(DatabaseModel.ID));
            assertThat(service.loaded()).as("step 3: and keeps the rows it was given, nothing loaded over them")
                .hasSize(1);
            assertThat(Models.get(DatabaseModel.class).findByName("newsource")).as("step 3: the source survives")
                .isNotNull();
            assertThat(DatabaseBackups.stored(source.get(DatabaseModel.ID))).as("step 3: with its dump").hasSize(1);
        } finally {
            Models.get(DatabaseDumpModel.class).find().delete();
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.in(List.of("newsource",
                "unprovisionable-copy", "stuck-copy", "fresh-copy")));
        }
    }

    @Test
    void aRunningDumpRefusesEveryOtherDumpAndRestoreOfItsDatabaseAtOnce() throws Exception {
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        Row busy = DumpTargetFixture.databaseRow("busyshop", DatabaseModel.ENGINE_POSTGRES);
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (DumpTargetFixture target = DumpTargetFixture.install("dump-busy-test")) {
            Row stored = DatabaseBackups.backUp(service, "busyshop");
            int dumpId = stored.get(DatabaseDumpModel.ID);
            // Its artifact gone: a restore that fetched before taking the lock would answer "unusable", not "busy".
            Files.delete(target.artifactOf(stored));
            try (Racers racers = Racers.named("a running nightly dump, then every other caller")) {
                // 1. The nightly dump runs, parked inside the database's content lock; it alone may queue.
                service.parkDumps(reached, release);
                Racers.Running<Object> nightly = racers.start("the nightly dump",
                    () -> DatabaseBackups.backUp(service, "busyshop", InstanceOperationLock.Contention.QUEUE));
                assertThat(reached.await(30, TimeUnit.SECONDS)).as("step 1 anchor: the dump holds the lock").isTrue();

                // 2. The upload, Back up now (before its dump starts), a stored dump's restore (before its fetch),
                //    another dump and a Delete are each refused at once by name; nothing is loaded or torn down.
                long asked = Now.millis();
                List<ThrowingCallable> callers = List.of(
                    () -> restoreUpload(service, "busyshop", "CREATE TABLE uploaded (x integer);\n"),
                    () -> DatabaseBackups.backUpNow(busy),
                    () -> DatabaseRestores.restoreInPlace(service, dumpId),
                    () -> DatabaseBackups.backUp(service, "busyshop"),
                    () -> service.destroy("busyshop", true));
                for (ThrowingCallable caller : callers) {
                    assertThat(catchThrowable(caller)).as("step 2: refused as busy")
                        .isInstanceOfSatisfying(DomainRefusal.class, refusal ->
                            assertThat(refusal.is(HohenheimRefusalReason.DATABASE_BUSY)).isTrue());
                }
                assertThat(Now.millis() - asked).as("step 2: at once, never after a wait").isLessThan(10_000L);
                assertThat(service.loaded()).as("step 2: nothing was loaded").isEmpty();
                assertThat(Models.get(DatabaseModel.class).findByName("busyshop"))
                    .as("step 2: and the refused Delete kept the record").isNotNull();

                // 3. The running dump finishes as if nobody had asked.
                release.countDown();
                assertThat(nightly.await(Duration.ofSeconds(30)).failure()).as("step 3: the nightly dump stored")
                    .isNull();
            }
            assertThat(DatabaseBackups.stored(busy.get(DatabaseModel.ID))).as("step 3: only the two real dumps")
                .hasSize(2);
        } finally {
            release.countDown();
            Models.get(DatabaseDumpModel.class).find().delete();
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("busyshop"));
        }
    }

    @Test
    void noPlaintextOutlivesAKilledDumpAndAnUnsettledOrFailedRowKeepsWhatItsArtifactNeeds() throws Exception {
        DumpTargetFixture.Scripted service = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        Row shop = DumpTargetFixture.databaseRow("settleshop", DatabaseModel.ENGINE_POSTGRES);
        String previousPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_PATH);
        Path scratch = Files.createTempDirectory("dump-staging-test");
        try (DumpTargetFixture target = DumpTargetFixture.install("dump-settle-test")) {
            // 1. The boot sweeps what a killed controller left staged, plaintext included, never what this one stages.
            Path stale = Files.createDirectories(DatabaseBackups.stagingRoot().resolve("dump-killed"));
            Files.writeString(stale.resolve("20260101T030000Z.sql"), DumpTargetFixture.DUMP_SQL + "0);\n");
            Files.setLastModifiedTime(stale, FileTime.from(Instant.EPOCH));
            Path live = Files.createDirectories(DatabaseBackups.stagingRoot().resolve("dump-live"));
            DatabaseBackups.recoverInterrupted();
            assertThat(stale).as("step 1: the dead dump's plaintext is gone").doesNotExist();
            assertThat(live).as("step 1: this process's staging stays").exists();
            Files.delete(live);

            // 1a. A storage area given up takes its staging with it: what an earlier process left in its staging root,
            //     which no boot sweep reaches once the area is gone, is swept then; this process's own stays.
            Path areaStaging = Files.createDirectories(scratch.resolve("area").resolve(PrivilegedHelper.STAGING_FOLDER)
                .resolve(DatabaseBackups.STAGING_SUBDIRECTORY));
            Path areaStale = Files.createDirectories(areaStaging.resolve("dump-killed"));
            Files.setLastModifiedTime(areaStale, FileTime.from(Instant.EPOCH));
            Path areaLive = Files.createDirectories(areaStaging.resolve("dump-live"));
            DatabaseBackups.areaGivenUp(scratch.resolve("area"));
            assertThat(areaStale).as("step 1a: the given-up area's leftover is gone").doesNotExist();
            assertThat(areaLive).as("step 1a: this process's staging stays").exists();

            // 1b. A storage area is staged on only while its drive is established there, though it has the most room:
            //     its empty mount point (its drive away, neither its storage's nor its staging folder beneath it) is
            //     passed over and NOTHING is made there; its staging folder there (made while it was mounted), the dump
            //     stages on it; its pool closed, or its drive taken away again, it is passed over again.
            Path mount = Files.createDirectories(scratch.resolve("b1b-mount"));
            int area = HostFixtures.plantArea(HostModel.localHostId(), "b1bdumps", mount.toString(),
                HostFixtures.xfs());
            Row pool = Models.get(DiskPoolModel.class).createEmptyRow();
            try {
                Path configured = DatabaseBackups.stagingRoot();
                List<DatabaseBackups.StagingDisk> roomiest = List.of(
                    new DatabaseBackups.StagingDisk(DatabaseBackups.areaStagingRoot(mount), mount, Long.MAX_VALUE),
                    new DatabaseBackups.StagingDisk(configured, null, 0));
                Path away = DatabaseBackups.stagingDirectoryOn(roomiest, "dump-");
                FileTrees.deleteQuietly(away);
                assertThat(away.getParent()).as("step 1b: its drive away, staged in the configured root")
                    .isEqualTo(configured);
                assertThat(mount).as("step 1b: NOTHING beneath the empty mount point").isEmptyDirectory();

                Path folder = Files.createDirectory(mount.resolve(PrivilegedHelper.STAGING_FOLDER));
                Path there = DatabaseBackups.stagingDirectoryOn(roomiest, "dump-");
                FileTrees.deleteQuietly(there);
                assertThat(there.getParent()).as("step 1b: its drive there, staged on the area")
                    .isEqualTo(DatabaseBackups.areaStagingRoot(mount));

                pool.set(DiskPoolModel.SERVER_ID, HostModel.localHostId());
                pool.set(DiskPoolModel.NAME, "b1bdumps");
                pool.set(DiskPoolModel.MOUNT_POINT, mount.toString());
                pool.set(DiskPoolModel.TYPE, SingleDrivePoolType.ID.getPath());
                pool.set(DiskPoolModel.STATE, DiskPools.State.NOT_MOUNTED.token());
                pool.set(DiskPoolModel.PART_MIB, 256L);
                pool.set(DiskPoolModel.JOURNAL_MIB, 64L);
                Models.get(DiskPoolModel.class).save(pool);
                Path closed = DatabaseBackups.stagingDirectoryOn(roomiest, "dump-");
                FileTrees.deleteQuietly(closed);
                assertThat(closed.getParent()).as("step 1b: its pool closed, staged in the configured root")
                    .isEqualTo(configured);
                HardDeletes.row(Models.get(DiskPoolModel.class), pool);

                Files.move(folder, scratch.resolve("b1b-aside"));
                Path again = DatabaseBackups.stagingDirectoryOn(roomiest, "dump-");
                FileTrees.deleteQuietly(again);
                assertThat(again.getParent()).as("step 1b: its drive taken away again, staged in the configured root")
                    .isEqualTo(configured);
                assertThat(mount).as("step 1b: and NOTHING made beneath the empty mount point").isEmptyDirectory();
            } finally {
                if (pool.get(DiskPoolModel.ID) != null
                        && Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID)) != null) {
                    HardDeletes.row(Models.get(DiskPoolModel.class), pool);
                }
                DatabaseBackups.areaGivenUp(mount);
                Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area)).delete();
            }

            // 2. A staging area that cannot be made fails the dump with its row FAILED, never left uploading.
            Path blocker = Files.writeString(scratch.resolve("not-a-directory"), "x");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, blocker.resolve("backups").toString());
            assertThatThrownBy(() -> DatabaseBackups.backUp(service, "settleshop")).as("step 2: the dump fails")
                .isInstanceOf(IOException.class);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, previousPath);
            Row failed = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(shop.get(DatabaseModel.ID))).first();
            assertThat((String) failed.get(DatabaseDumpModel.STATUS)).as("step 2: the row is settled FAILED")
                .isEqualTo(BackupStatus.FAILED.key());

            // 2b. A staging root its owner cannot keep to itself (here a symbolic link) refuses the dump naming the
            //     directory and why, with the row FAILED saying so; nothing follows the link.
            Path linkedRoot = Files.createDirectories(scratch.resolve("linked"));
            Path elsewhere = Files.createDirectories(scratch.resolve("elsewhere"));
            Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.createSymbolicLink(linkedRoot.resolve(DatabaseBackups.STAGING_SUBDIRECTORY), elsewhere);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, linkedRoot.toString());
            Throwable unsafe = catchThrowable(() -> DatabaseBackups.backUp(service, "settleshop"));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, previousPath);
            String stagingPath = linkedRoot.resolve(DatabaseBackups.STAGING_SUBDIRECTORY).toString();
            assertThat(unsafe).as("step 2b: refused by name").isInstanceOfSatisfying(DomainRefusal.class, refusal -> {
                assertThat(refusal.is(HohenheimRefusalReason.DATABASE_STAGING_UNSAFE)).isTrue();
                assertThat(refusal.words().key()).isEqualTo("database_staging_unsafe_detail");
                assertThat(String.valueOf(refusal.words().args().get("path"))).as("step 2b: naming the directory")
                    .isEqualTo(stagingPath);
                assertThat(String.valueOf(refusal.words().args().get("reason"))).as("step 2b: and why")
                    .contains("symbolic link");
            });
            Row unsafeRow = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(shop.get(DatabaseModel.ID)))
                .where(DatabaseDumpModel.ID.ne(failed.get(DatabaseDumpModel.ID))).first();
            assertThat((String) unsafeRow.get(DatabaseDumpModel.STATUS)).isEqualTo(BackupStatus.FAILED.key());
            assertThat((String) unsafeRow.get(DatabaseDumpModel.ERROR)).as("step 2b: the row names it too")
                .contains(stagingPath);
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(elsewhere)))
                .as("step 2b: the link's target was never narrowed").isEqualTo("rwxr-xr-x");
            try (Stream<Path> listed = Files.list(elsewhere)) {
                assertThat(listed.toList()).as("step 2b: and nothing was staged through it").isEmpty();
            }
            Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.ID.eq(unsafeRow.get(DatabaseDumpModel.ID))).delete();

            // 3. A row still uploading offers no delete, which would orphan the artifact its upload commits.
            Row uploading = Models.get(DatabaseDumpModel.class).createEmptyRow();
            uploading.set(DatabaseDumpModel.DATABASE_ID, shop.get(DatabaseModel.ID));
            uploading.set(DatabaseDumpModel.DATABASE_NAME, "settleshop");
            uploading.set(DatabaseDumpModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
            uploading.set(DatabaseDumpModel.TARGET_ID, failed.get(DatabaseDumpModel.TARGET_ID));
            uploading.set(DatabaseDumpModel.STATUS, BackupStatus.UPLOADING.key());
            uploading.set(DatabaseDumpModel.REMOTE_KEY, "in-flight/dump.sql.hdb");
            Models.get(DatabaseDumpModel.class).save(uploading);
            assertThat(OperationPipeline.offer(DatabaseDumpParts.DELETE, TenantConduits.operator(), uploading))
                .as("step 3: no delete while uploading").isInstanceOf(OperationPipeline.Offer.Hidden.class);
            assertThat(OperationPipeline.offer(DatabaseDumpParts.DELETE, TenantConduits.operator(), failed))
                .as("step 3: a failed row's delete is offered").isNotInstanceOf(OperationPipeline.Offer.Hidden.class);
            Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.ID.eq(uploading.get(DatabaseDumpModel.ID))).delete();

            // 4. A FAILED dump holds its target, so its own delete can still reach whatever artifact survived.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, "");
            int targetId = failed.get(DatabaseDumpModel.TARGET_ID);
            Throwable held = catchThrowable(() -> Models.get(BackupTargetModel.class).delete((Object) targetId));
            assertThat(held).as("step 4: the target is refused while the failed dump names it")
                .isInstanceOfSatisfying(Violations.class, refused ->
                    assertThat(refused.all().get(0).message().key()).isEqualTo("backup_target_in_use"));
            assertThat((Integer) Models.get(DatabaseDumpModel.class).findById(failed.get(DatabaseDumpModel.ID))
                .get(DatabaseDumpModel.TARGET_ID)).as("step 4: the failed row keeps its target").isEqualTo(targetId);
            DatabaseBackups.delete(failed);
            Models.get(BackupTargetModel.class).delete((Object) targetId);
            assertThat(Models.get(BackupTargetModel.class).findById(targetId)).as("step 4: then the target goes")
                .isNull();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, previousPath);
            FileTrees.deleteQuietly(scratch);
            Models.get(DatabaseDumpModel.class).find().delete();
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("settleshop"));
        }
    }

    private static void setEngine(int dumpId, String engine) {
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.eq(dumpId))
            .assign(DatabaseDumpModel.ENGINE, engine).updateAll();
    }

    /** @return the id of the engine container a database owns, running with this memory limit (MB) */
    private static int engineContainer(int databaseId, int memoryMb) {
        int[] made = new int[1];
        OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, databaseId, () -> {
            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "smallmongo-engine");
            row.set(InstanceModel.KIND, DatabaseContainerKind.ID.toString());
            row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("engine", "mongo", "ephemeral", false,
                InstanceKindFields.MEMORY_LIMIT_MB, memoryMb)));
            Models.get(InstanceModel.class).save(row);
            made[0] = row.get(InstanceModel.ID);
        });
        return made[0];
    }

    /** Sets the memory limit (MB) the engine container runs with, as its database's change writes it. */
    private static void setMemory(int instanceId, int memoryMb) {
        Row engine = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(engine));
        settings.put(InstanceKindFields.MEMORY_LIMIT_MB, memoryMb);
        OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
            engine.get(InstanceModel.GENERATED_FOR_ID), () -> {
                engine.set(InstanceModel.SETTINGS, settings);
                Models.get(InstanceModel.class).save(engine);
            });
    }

    /**
     * The Restore tab's upload as {@code restore_database_from_file}'s handler restores it: staged in a directory of
     * its own, which the restore removes with it.
     */
    private static DatabaseRestores.Restored restoreUpload(DatabaseService service, String name, String sql)
            throws IOException {
        return restoreUpload(service, name, sql.getBytes(StandardCharsets.UTF_8));
    }

    private static DatabaseRestores.Restored restoreUpload(DatabaseService service, String name, byte[] content)
            throws IOException {
        Path staged = DatabaseBackups.stagingDirectory("upload-").resolve("upload.sql");
        Files.write(staged, content);
        Row database = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(name), name);
        DatabaseRestores.OutsideDump dump = new DatabaseRestores.OutsideDump.Staged(staged);
        return DatabaseRestores.restoreOutsideInPlace(service, database, dump, () -> { });
    }
}
