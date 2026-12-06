package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.test.host.HostFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper's volume-share arm gives a group only to a shared folder of a storage area, and only a group
 * of the shared window: every other path or group is refused before chgrp runs.
 *
 * AIDEV-NOTE: run for real as NftHelperConfinementTest runs the nft arms (bash, the helper body the installer writes,
 * an unprivileged user namespace whose root maps no group of the window): a call it accepts goes on to chgrp, which
 * then fails for want of that group, so the proof is "refused" (exit 77) versus "handed on".
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class VolumeShareConfinementTest {

    private static final int REFUSED = 77;

    @TempDir
    static Path root;

    private Path helper;

    @BeforeEach
    void writeHelper() throws IOException {
        Files.createDirectories(root.resolve("shared/films"));
        Files.createDirectories(root.resolve("42/home"));
        Files.createDirectories(root.resolve("outside"));
        Path link = root.resolve("shared/linked");
        if (!Files.isSymbolicLink(link)) {
            Files.createSymbolicLink(link, root.resolve("outside"));
        }
        this.helper = root.resolve("hohenheim-helper");
        Files.writeString(this.helper, HostFixtures.helperFor(root.toString()));
    }

    /** A shared folder of the area and a group of the window are handed on to chgrp. */
    @Test
    void aSharedFolderAndAWindowGroupAreHandedOn() {
        Result result = run(root + "/shared/films", String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1));
        assertThat(result.stderr()).as("the folder and group reach chgrp").doesNotContain("hohenheim-helper: refused");
        assertThat(result.exitCode()).as("and are not refused").isNotIn(REFUSED, 64);
    }

    /** @return per refused call: what it is, its path below the root (or a whole path), and its group */
    static Stream<Arguments> refusedCalls() {
        String group = String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1);
        return Stream.of(
            Arguments.of("an app's own folder", "/42/home", group),
            Arguments.of("the shared directory itself", "/shared", group),
            Arguments.of("a folder inside a shared folder", "/shared/films/inner", group),
            Arguments.of("a step up out of the area", "/shared/../outside", group),
            Arguments.of("a path outside every area", "!/etc", group),
            Arguments.of("a symlinked shared folder", "/shared/linked", group),
            Arguments.of("a group below the window", "/shared/films",
                String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST - 1)),
            Arguments.of("a group above the window", "/shared/films",
                String.valueOf(PrivilegedHelper.SHARED_GROUP_LAST + 1)),
            Arguments.of("root's group", "/shared/films", "0"),
            Arguments.of("a group that is no number", "/shared/films", group + "x"),
            Arguments.of("a negative group", "/shared/films", "-" + group),
            Arguments.of("a group padded past five digits", "/shared/films", "00" + group));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedCalls")
    void everyOtherPathOrGroupIsRefused(String shape, String path, String group) {
        String whole = path.startsWith("!") ? path.substring(1) : root + path;
        Result result = run(whole, group);
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains("hohenheim-helper: refused:");
    }

    /** A call with a third argument (the old "all" walk) is the usage, never a recursive chgrp. */
    @Test
    void aThirdArgumentIsTheUsage() {
        Result result = run(root + "/shared/films", String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1), "all");
        assertThat(result.exitCode()).as("the usage exit").isEqualTo(64);
    }

    private record Result(int exitCode, String stderr) {
    }

    private Result run(String... args) {
        List<String> argv = new ArrayList<>(List.of("unshare", "--user", "--map-root-user", "--pid", "--fork",
            "--mount", "--mount-proc", "bash", this.helper.toString(), "volume-share"));
        argv.addAll(List.of(args));
        NftRunner.Result result = NftRunner.Result.of(argv, null, 20);
        return new Result(result.exitCode(), result.stderr());
    }
}
