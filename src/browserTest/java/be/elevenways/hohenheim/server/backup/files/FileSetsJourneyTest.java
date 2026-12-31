package be.elevenways.hohenheim.server.backup.files;

import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StoredObject;
import be.elevenways.zenit.test.support.RecordingStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A folder of many small files sent to a storage several at once: no more at a time than the bound, a file the storage
 * holds otherwise than it was sent never counted, what arrived beside it never sent again, equal files sent once, all
 * of them read back in order, and old ones removed only when every list could be read.
 */
class FileSetsJourneyTest extends HohenheimTestBase {

    private static final int FILES = 300;
    private static final int LARGE = 5 << 20;

    /** A disk that is slow to answer, counts what it is asked at once, and can spoil one object it is given. */
    private static final class Slow extends RecordingStorage {

        private final AtomicInteger now = new AtomicInteger();
        private final AtomicInteger most = new AtomicInteger();
        private final AtomicInteger besideLarge = new AtomicInteger();
        private final AtomicInteger spoil = new AtomicInteger(-1);

        Slow(Path folder) {
            super(new LocalDiskStorageAdapter(folder));
        }

        @Override
        public StoredObject put(String key, InputStream data, PutOptions options) {
            int beside = this.now.incrementAndGet();
            this.most.accumulateAndGet(beside, Math::max);
            if (options.contentLength() >= LARGE) this.besideLarge.addAndGet(beside - 1);
            try {
                Thread.sleep(2);
                boolean spoiled = key.contains("/objects/") && this.spoil.getAndDecrement() == 0;
                return super.put(key, spoiled ? new FilterInputStream(data) {
                    @Override
                    public int read(byte[] buffer, int offset, int length) throws IOException {
                        int read = super.read(buffer, offset, length);
                        if (read > 0) buffer[offset] ^= 1;
                        return read;
                    }
                } : data, options);
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            } finally {
                this.now.decrementAndGet();
            }
        }
    }

    /** Files by path, read once from their stream or as often as asked. */
    private record Folder(Map<String, byte[]> files, boolean rereads) implements FileSource {

        @Override
        public List<Found> list() {
            return this.files.entrySet().stream().map(file -> new Found(file.getKey(), file.getValue().length,
                Instant.ofEpochSecond(1_700_000_000L))).toList();
        }

        @Override
        public InputStream open(String path) {
            byte[] content = this.files.get(path);
            return content == null ? null : new ByteArrayInputStream(content);
        }
    }

    private static FileSets.Watch counting(AtomicInteger asked) {
        return new FileSets.Watch() {
            @Override
            public void beforeSending() {
                asked.incrementAndGet();
            }

            @Override
            public void sent(double part) {
            }

            @Override
            public void listed(FileSets.Made made) {
            }
        };
    }

    @Test
    @Timeout(30)
    void manySmallFilesGoSeveralAtOnceAndNoGuaranteeGoesWithThemJourney() throws Exception {
        Slow storage = new Slow(Files.createTempDirectory("hh-file-sets"));
        FileSets sets = new FileSets(storage, "token/files/S1", BackupKeys.of(FieldEncryption.requireKeyring()));
        Path journal = Files.createTempDirectory("hh-file-sets-notes").resolve("S1.journal");
        Map<String, byte[]> files = new TreeMap<>();
        for (int i = 0; i < FILES; i++) files.put(String.format("photos/%04d.jpg", i), text("photo " + i));
        files.put("photos/0100-again.jpg", text("photo 100"));
        files.put("photos/0100-film.mp4", new byte[LARGE]);

        // 1. The storage holds one object otherwise than it was sent: no backup, that object gone, the rest noted.
        storage.spoil.set(120);
        AtomicInteger asked = new AtomicInteger();
        assertThat(catchThrowable(() -> sets.send(new Folder(files, false), null, journal, counting(asked))))
            .as("step 1: THE ASSERTION, never taken for held").isInstanceOf(BackupStorages.Failure.class);
        int held = storage.list("token/files/S1/objects/").size();
        assertThat(Files.readAllLines(journal).stream().map(FileSetsJourneyTest::objectOf).distinct().toList())
            .as("step 1: each object that arrived is noted, and the spoiled one is not there").hasSize(held);
        assertThat(held).as("step 1: what arrived before it").isGreaterThanOrEqualTo(120 - SeveralFiles.MOST_FILES);
        assertThat(storage.list("token/files/S1/lists/")).as("step 1: no list").isEmpty();

        // 2. A kill cut the last note off in its middle. The next run sends the rest alone, several at once up to the bound, and the two equal files once.
        Files.writeString(journal, "{\"path\":\"photos/0", StandardOpenOption.APPEND);
        FileSets.Made first = sets.send(new Folder(files, false), null, journal, counting(asked));
        assertThat(Files.readAllLines(journal).stream().filter(line -> line.endsWith("}")).map(
            FileSetsJourneyTest::objectOf).distinct().toList()).as("step 2: THE ASSERTION, every later note stands")
            .hasSize(FILES + 1);
        assertThat(first.files()).as("step 2: whole").isEqualTo(FILES + 2);
        assertThat(storage.list("token/files/S1/objects/")).as("step 2: an object for each content").hasSize(FILES + 1);
        assertThat(first.sent()).as("step 2: only what was left").isEqualTo(FILES + 1 - held);
        assertThat(storage.most.get()).as("step 2: several at once, never more than the bound")
            .isBetween(2, SeveralFiles.MOST_FILES);
        assertThat(storage.besideLarge.get()).as("step 2: a large file goes alone").isZero();

        // 3. All of them come back in the order asked, each as it was.
        List<String> order = new ArrayList<>();
        sets.openEach(sets.read(first.listKey()).values(), (entry, plain) -> {
            order.add(entry.path());
            assertThat(plain.readAllBytes()).as("step 3: " + entry.path()).isEqualTo(files.get(entry.path()));
        });
        assertThat(order).as("step 3: in order").containsExactlyElementsOf(sets.read(first.listKey()).keySet());

        // 4. Half of them went. While one list cannot be read nothing is removed; then exactly what no list names.
        files.keySet().removeIf(path -> path.compareTo("photos/0150") < 0);
        FileSets.Made second = sets.send(new Folder(files, true), first.listKey(), journal, counting(asked));
        assertThat(List.of(second.files(), second.sent(), second.gone().size())).as("step 4: nothing new")
            .containsExactly(150, 0, 152);
        BackupStorages.delete(storage, first.listKey());
        storage.put("token/files/S1/lists/unreadable", new ByteArrayInputStream(text("no list")), PutOptions.NONE);
        assertThat(sets.sweep()).as("step 4: said").isNotNull();
        assertThat(storage.list("token/files/S1/objects/")).as("step 4: THE ASSERTION, nothing went").hasSize(FILES + 1);
        BackupStorages.delete(storage, "token/files/S1/lists/unreadable");
        assertThat(sets.sweep()).as("step 4: swept").isNull();
        assertThat(storage.list("token/files/S1/objects/")).as("step 4: the kept ones").hasSize(150);
        sets.requireThere(sets.read(second.listKey()).values());

        // 5. An object damaged where it lies: the read names it by failing, and no file after it is handed on.
        List<FileSetList.Entry> kept = List.copyOf(sets.read(second.listKey()).values());
        FileSetList.Entry damaged = kept.get(20);
        String key = "token/files/S1/objects/" + damaged.object();
        byte[] whole = storage.get(key).readAllBytes();
        byte[] broken = whole.clone();
        broken[broken.length - 1] ^= 1;
        storage.put(key, new ByteArrayInputStream(broken), PutOptions.NONE);
        List<String> read = new ArrayList<>();
        assertThat(catchThrowable(() -> sets.openEach(kept, (entry, plain) -> read.add(entry.path()))))
            .as("step 5: told").isInstanceOf(IOException.class);
        assertThat(read).as("step 5: THE ASSERTION, those before it alone").containsExactlyElementsOf(
            kept.subList(0, 20).stream().map(FileSetList.Entry::path).toList());

        // 6. Two files of the same new bytes, the sending of which fails: both fail with it and nobody waits.
        storage.spoil.set(0);
        assertThat(catchThrowable(() -> sets.send(new Folder(new TreeMap<>(Map.of("a", text("twin"), "b",
            text("twin"))), true), second.listKey(), journal, counting(asked)))).as("step 6: the storage's own words")
            .isInstanceOf(BackupStorages.Failure.class);

        // 7. The last backup goes: no object and no folder of the owner is left.
        BackupStorages.delete(storage, second.listKey());
        assertThat(sets.sweep()).as("step 7").isNull();
        assertThat(storage.folderExists("token")).as("step 7: nothing left behind").isFalse();
    }

    private static String objectOf(String line) {
        try {
            return FileSetList.Entry.of(line).object();
        } catch (IOException unreadable) {
            throw new IllegalStateException(unreadable);
        }
    }

    private static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
