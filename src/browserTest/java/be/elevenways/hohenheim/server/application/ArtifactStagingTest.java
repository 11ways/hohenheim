package be.elevenways.hohenheim.server.application;

import be.elevenways.protoblast.common.thread.JobRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactStagingTest {
    @Test
    void simultaneousDistinctAndDuplicateUploadsNeverMixBytes(@TempDir Path tmp) throws Exception {
        Path first = jar(tmp.resolve("one.jar"), "one");
        Path second = jar(tmp.resolve("two.jar"), "two");
        Path duplicate = Files.copy(first, tmp.resolve("duplicate.jar"));
        byte[] firstBytes = Files.readAllBytes(first);
        byte[] secondBytes = Files.readAllBytes(second);
        CountDownLatch start = new CountDownLatch(1);
        CompletableFuture<Path> one = ownAsync(first, tmp.resolve("app"), start);
        CompletableFuture<Path> two = ownAsync(second, tmp.resolve("app"), start);
        CompletableFuture<Path> same = ownAsync(duplicate, tmp.resolve("app"), start);
        start.countDown();
        assertThat(one.get()).isEqualTo(same.get()).isNotEqualTo(two.get());
        ArtifactDeploys.deleteUpload(first);
        ArtifactDeploys.deleteUpload(second);
        ArtifactDeploys.deleteUpload(duplicate);
        assertThat(Files.readAllBytes(one.get())).isEqualTo(firstBytes);
        assertThat(Files.readAllBytes(two.get())).isEqualTo(secondBytes);
    }

    @Test
    void provenanceIsOptionalRawAndBoundedByInflatedBytes(@TempDir Path tmp) throws Exception {
        String stamp = "zenit\tzenit\tabc\tmaster\tfalse\t2026-09-08\n";
        Path valid = jar(tmp.resolve("valid.jar"), stamp);
        ArtifactDeploys.validateJar(valid);
        assertThat(ArtifactDeploys.readStamp(valid)).isEqualTo(stamp);
        Path oversized = jar(tmp.resolve("oversized.jar"), "x".repeat(ArtifactDeploys.MAX_STAMP_BYTES + 1));
        assertThat(ArtifactDeploys.readStamp(oversized)).isNull();
        Path junk = Files.writeString(tmp.resolve("junk.jar"), "not a jar");
        assertThatThrownBy(() -> ArtifactDeploys.validateJar(junk)).isInstanceOf(IOException.class);
        assertThat(ArtifactDeploys.readStamp(junk)).isNull();
    }

    @Test
    void corruptCompressedMemberIsRejectedWithoutExecutingAnything(@TempDir Path tmp) throws Exception {
        Path artifact = jar(tmp.resolve("bad.jar"), "a".repeat(1024));
        byte[] bytes = Files.readAllBytes(artifact);
        // The local member starts after the 30-byte header and its UTF-8 filename.
        int payload = 30 + ArtifactDeploys.BUILD_STAMP.getBytes(StandardCharsets.UTF_8).length;
        bytes[payload] = 7; // invalid DEFLATE block type
        Files.write(artifact, bytes);
        assertThatThrownBy(() -> ArtifactDeploys.validateJar(artifact)).isInstanceOf(IOException.class);
    }

    @Test
    void aJarPastTheClassicMemberCountIsReadByItsWideEndRecordAndBoundedThere(@TempDir Path tmp) throws Exception {
        // 1. A jar of 70,000 members, as a fat server jar is, carries a ZIP64 end record and is valid.
        Path wide = tmp.resolve("wide.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(wide))) {
            zip.putNextEntry(new ZipEntry(ArtifactDeploys.BUILD_STAMP));
            zip.write("stamp".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (int member = 1; member < 70_000; member++) {
                zip.putNextEntry(new ZipEntry("m/" + member));
                zip.closeEntry();
            }
        }
        ArtifactDeploys.validateJar(wide);
        assertThat(ArtifactDeploys.readStamp(wide)).as("step 1: its stamp is read").isEqualTo("stamp");
        // 2. The same jar whose wide end record claims one member more than the bound is refused before it is opened.
        byte[] bytes = Files.readAllBytes(wide);
        int record = bytes.length - 22 - 20 - 56;
        for (int field : new int[] {record + 24, record + 32}) {
            long claimed = ArtifactDeploys.MAX_ENTRIES + 1L;
            for (int i = 0; i < 8; i++) bytes[field + i] = (byte) (claimed >>> (i * 8));
        }
        Path claiming = Files.write(tmp.resolve("claiming.jar"), bytes);
        assertThatThrownBy(() -> ArtifactDeploys.validateJar(claiming)).as("step 2: past the bound")
            .isInstanceOf(IOException.class).hasMessage("Unsupported archive bounds");
        // 3. A wide end record that does not sit where its locator says is refused.
        byte[] moved = Files.readAllBytes(wide);
        moved[record + 56 + 8] ^= 1;
        Path astray = Files.write(tmp.resolve("astray.jar"), moved);
        assertThatThrownBy(() -> ArtifactDeploys.validateJar(astray)).as("step 3: a locator pointing elsewhere")
            .isInstanceOf(IOException.class).hasMessage("Unsupported archive bounds");
    }

    private static CompletableFuture<Path> ownAsync(Path upload, Path root, CountDownLatch start) {
        CompletableFuture<Path> result = new CompletableFuture<>();
        JobRunner.startVirtualThread(() -> {
            try {
                start.await();
                result.complete(ArtifactDeploys.own(upload, root, ArtifactDeploys.digestOf(upload)));
            } catch (Exception failed) { result.completeExceptionally(failed); }
        });
        return result;
    }

    static Path jar(Path path, String stamp) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new ZipEntry(ArtifactDeploys.BUILD_STAMP));
            zip.write(stamp.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return path;
    }
}
