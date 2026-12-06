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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper's shared-folder arms: volume-share gives a group only to a shared folder of a storage area,
 * only a group of the shared window and only the one the machine's ledger lets that folder hold, and volume-group
 * hands each folder one number of the machine's (never one a folder on its storage holds), lets unprivileged guests
 * map it and takes that back with the number, every other path or argument refused before anything changes.
 *
 * AIDEV-NOTE: run for real as NftHelperConfinementTest runs the nft arms (bash, the helper body the installer writes,
 * an unprivileged user namespace whose root maps no group of the window): a call volume-share accepts goes on to
 * chgrp, which then fails for want of that group, so its proof is "refused" (exit 77) versus "handed on", and a share
 * that failed so is the one that must enter nothing. The ledger and the subordinate groups live in each test's own
 * folder (the two lines of the helper the test rewrites), as /etc is not the namespace's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class VolumeShareConfinementTest {

    private static final int REFUSED = 77;

    private static final int USAGE = 64;

    @TempDir
    static Path root;

    @TempDir
    Path ledgerDirectory;

    private Path helper;

    private Path ledger;

    private Path subgid;

    private String body;

    @BeforeEach
    void writeHelper() throws IOException {
        Files.createDirectories(root.resolve("shared/films"));
        Files.createDirectories(root.resolve("42/home"));
        Files.createDirectories(root.resolve("outside"));
        Path link = root.resolve("shared/linked");
        if (!Files.isSymbolicLink(link)) {
            Files.createSymbolicLink(link, root.resolve("outside"));
        }
        this.ledger = this.ledgerDirectory.resolve("hohenheim/shared-groups");
        this.subgid = this.ledgerDirectory.resolve("etc/subgid");
        // shadow's usermod finds root in the prefix's own account files, as it does in the machine's.
        Files.createDirectories(this.subgid.getParent());
        Files.writeString(this.ledgerDirectory.resolve("etc/passwd"), "root:x:0:0::/root:/bin/sh\n");
        Files.writeString(this.ledgerDirectory.resolve("etc/group"), "root:x:0:\n");
        String installed = "\nSHARED_GROUPS=/etc/hohenheim/shared-groups\n";
        String installedShadow = "\nSHADOW_PREFIX=\n";
        String text = HostFixtures.helperFor(root.toString());
        assertThat(text).as("the helper keeps its ledger and shadow's files where the test moves them from")
            .contains(installed, installedShadow);
        this.body = text.replace(installed, "\nSHARED_GROUPS=" + this.ledger + "\n")
            .replace(installedShadow, "\nSHADOW_PREFIX=" + this.ledgerDirectory + "\n");
        this.helper = this.ledgerDirectory.resolve("hohenheim-helper");
        Files.writeString(this.helper, this.body);
    }

    /** A shared folder of the area and a group of the window are handed on to chgrp. */
    @Test
    void aSharedFolderAndAWindowGroupAreHandedOn() {
        Result result = run("volume-share", root + "/shared/films",
            String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1));
        assertThat(result.stderr()).as("the folder and group reach chgrp").doesNotContain("hohenheim-helper: refused");
        assertThat(result.exitCode()).as("and are not refused").isNotIn(REFUSED, USAGE);
    }

    /** @return per refused path: what it is, and its path below the root (or a whole path) */
    static Stream<Arguments> refusedPaths() {
        return Stream.of(
            Arguments.of("an app's own folder", "/42/home"),
            Arguments.of("the shared directory itself", "/shared"),
            Arguments.of("a folder inside a shared folder", "/shared/films/inner"),
            Arguments.of("a step up out of the area", "/shared/../outside"),
            Arguments.of("a path outside every area", "!/etc"));
    }

    /** @return per refused call: what it is, its path below the root (or a whole path), and its group */
    static Stream<Arguments> refusedCalls() {
        String group = String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1);
        return Stream.concat(refusedPaths().map(path -> Arguments.of(path.get()[0], path.get()[1], group)), Stream.of(
            Arguments.of("a symlinked shared folder", "/shared/linked", group),
            Arguments.of("a group below the window", "/shared/films",
                String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST - 1)),
            Arguments.of("a group above the window", "/shared/films",
                String.valueOf(PrivilegedHelper.SHARED_GROUP_LAST + 1)),
            Arguments.of("root's group", "/shared/films", "0"),
            Arguments.of("a group that is no number", "/shared/films", group + "x"),
            Arguments.of("a negative group", "/shared/films", "-" + group),
            Arguments.of("a group padded past five digits", "/shared/films", "00" + group),
            Arguments.of("a group with a leading zero", "/shared/films", "0" + group)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedCalls")
    void everyOtherPathOrGroupIsRefused(String shape, String path, String group) {
        Result result = run("volume-share", whole(path), group);
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains("hohenheim-helper: refused:");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedPaths")
    void noOtherPathIsHandedANumber(String shape, String path) {
        Result result = run("volume-group", whole(path), "claim");
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stdout()).as(shape + " is handed no number").isBlank();
    }

    /** A call with a third argument (the old "all" walk) is the usage, never a recursive chgrp. */
    @Test
    void aThirdArgumentIsTheUsage() {
        Result result = run("volume-share", root + "/shared/films",
            String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1), "all");
        assertThat(result.exitCode()).as("the usage exit").isEqualTo(USAGE);
    }

    @Test
    void theLedgerHandsEachFolderOneNumberOfItsMachine() throws IOException {
        int first = PrivilegedHelper.SHARED_GROUP_FIRST;
        Files.createDirectories(root.resolve("shared/old"));
        Files.createDirectories(root.resolve("shared/series"));
        Files.createDirectories(root.resolve("shared/music"));

        // 1. A folder that is not there is handed no number; one that is gets the lowest of the window, and the same
        //    number asked again.
        assertRefused(run("volume-group", root + "/shared/unmade", "claim"), "step 1: not there", "is not there");
        assertThat(claim("series")).as("step 1: the lowest number").isEqualTo(String.valueOf(first));
        assertThat(claim("series")).as("step 1: the same again").isEqualTo(String.valueOf(first));

        // 2. Another folder is handed the next.
        assertThat(claim("music")).as("step 2: the next number").isEqualTo(String.valueOf(first + 1));

        // 3. A share that fails half way (chgrp, for want of the group here) enters nothing in the ledger, and the
        //    ledger, rewritten whole by each change, leaves no part file beside it; its lock is a file of its own.
        Result failed = run("volume-share", root + "/shared/old", String.valueOf(first + 2));
        assertThat(failed.exitCode()).as("step 3: handed on and failed (" + failed.stderr().trim() + ")")
            .isNotIn(0, REFUSED, USAGE);
        assertThat(Files.readAllLines(this.ledger)).as("step 3: THE ASSERTION, only the two claims")
            .containsExactly(first + " " + root + "/shared/series", (first + 1) + " " + root + "/shared/music");
        try (Stream<Path> beside = Files.list(this.ledger.getParent())) {
            assertThat(beside.map(path -> path.getFileName().toString()))
                .as("step 3: the ledger and its lock, no part file").containsExactlyInAnyOrder("shared-groups",
                    "shared-groups.lock");
        }

        // 4. A group another folder holds is refused, and so is another group than the one a folder holds.
        assertRefused(run("volume-share", root + "/shared/old", String.valueOf(first)), "step 4: series' group",
            "is held by another shared folder of this machine");
        assertRefused(run("volume-share", root + "/shared/music", String.valueOf(first + 5)), "step 4: another group",
            "holds group " + (first + 1));

        // 4b. A claim naming the folder's own number (a row's, entered again) enters exactly that one; it is refused
        //     where another folder holds that number or where the ledger names another for the folder.
        Files.createDirectories(root.resolve("shared/named"));
        assertRefused(run("volume-group", root + "/shared/named", "claim", String.valueOf(first + 1)),
            "step 4b: music's number", "is held by another shared folder of this machine");
        assertRefused(run("volume-group", root + "/shared/named", "claim", "0" + (first + 7)),
            "step 4b: a number with a leading zero", "is not a plain numeric group");
        Result named = run("volume-group", root + "/shared/named", "claim", String.valueOf(first + 7));
        assertThat(named.stdout().trim()).as("step 4b: THE ASSERTION, exactly its own number (" + named.stderr().trim()
            + ")").isEqualTo(String.valueOf(first + 7));
        assertRefused(run("volume-group", root + "/shared/named", "claim", String.valueOf(first + 8)),
            "step 4b: another than its own", "holds group " + (first + 7));

        // 5. A folder that is there keeps its number; one that is gone gives it back, the lowest handed out next.
        assertRefused(run("volume-group", root + "/shared/old", "release"), "step 5: old is there", "is still there");
        Files.delete(root.resolve("shared/series"));
        // 5a. (SF2f) Its storage area not mounted, a folder that seems gone is no folder known gone: refused, its
        //     line kept.
        assertRefused(runUnmounted("volume-group", root + "/shared/series", "release"), "step 5a: not mounted",
            "is not mounted, so whether");
        assertThat(Files.readAllLines(this.ledger)).as("step 5a: THE ASSERTION, its line kept")
            .contains(first + " " + root + "/shared/series");
        Result released = run("volume-group", root + "/shared/series", "release");
        assertThat(released.exitCode()).as("step 5: series is not there (" + released.stderr().trim() + ")")
            .isZero();
        assertThat(claim("films")).as("step 5: its number handed out again").isEqualTo(String.valueOf(first));

        // 5b. list prints the ledger's lines of folders on the helper's own storage, what an installation settles.
        Result listed = run("volume-group", "list");
        assertThat(listed.stdout().lines().toList()).as("step 5b: THE ASSERTION, every line (" + listed.stderr().trim()
                + ")")
            .containsExactlyInAnyOrder((first + 1) + " " + root + "/shared/music",
                (first + 7) + " " + root + "/shared/named", first + " " + root + "/shared/films");

        // 6. Map: refused for a folder the ledger does not name and for one that is not there; nothing written where
        //    root delegates no range to guests; else root's line for the group through shadow's usermod, once however
        //    often it is asked, and a file whose last line is not closed is refused by it in words, as it was.
        assertRefused(run("volume-group", root + "/shared/old", "map"), "step 6: no number", "holds no group");
        Files.delete(root.resolve("shared/music"));
        assertRefused(run("volume-group", root + "/shared/music", "map"), "step 6: not there", "is not there");
        Files.createDirectories(root.resolve("shared/music"));
        Files.writeString(this.subgid, "someone:100000:65536\n");
        assertThat(run("volume-group", root + "/shared/films", "map").exitCode()).as("step 6: no range").isZero();
        assertThat(Files.readString(this.subgid)).as("step 6: nothing written without root's range")
            .isEqualTo("someone:100000:65536\n");
        Files.writeString(this.subgid, "root:1000000:1000000000");
        assertRefused(run("volume-group", root + "/shared/films", "map"), "step 6: an unclosed last line",
            "could not be added to root's subordinate groups");
        assertThat(Files.readString(this.subgid)).as("step 6: left as it was").isEqualTo("root:1000000:1000000000");
        Files.writeString(this.subgid, "root:1000000:1000000000\n");
        for (int ask = 0; ask < 2; ask++) {
            Result mapped = run("volume-group", root + "/shared/films", "map");
            assertThat(mapped.exitCode()).as("step 6: mapped (" + mapped.stderr().trim() + ")").isZero();
        }
        assertThat(Files.readString(this.subgid)).as("step 6: THE ASSERTION, its line once, on a line of its own")
            .isEqualTo("root:1000000:1000000000\nroot:" + first + ":1\n");

        // 7. Released once its folder went, the number takes its mapping with it, every other line kept.
        Files.createDirectories(root.resolve("shared/news"));
        String news = claim("news");
        assertThat(run("volume-group", root + "/shared/news", "map").exitCode()).as("step 7: news mapped").isZero();
        Files.delete(root.resolve("shared/news"));
        assertThat(run("volume-group", root + "/shared/news", "release").exitCode()).as("step 7: released").isZero();
        assertThat(List.of(Files.readString(this.subgid), Files.readString(this.ledger).contains("/shared/news")))
            .as("step 7: THE ASSERTION, its mapping gone with its line, films' kept")
            .containsExactly("root:1000000:1000000000\nroot:" + first + ":1\n", false);
        assertThat(news).as("step 7: news had a number of its own").isNotEqualTo(String.valueOf(first));

        // 8. Another word than claim, map, release or list is the usage.
        assertThat(run("volume-group", root + "/shared/films", "steal").exitCode()).as("step 8: the usage")
            .isEqualTo(USAGE);
    }

    /**
     * A folder on the machine's storage that the ledger does not name (a helper older than 23 made it) holds its
     * number all the same: no claim hands that number out, and its own claim enters it with the group it carries.
     *
     * AIDEV-NOTE: a group of the window can only be seen here as the group the namespace shows for a folder of a
     * group it does not map (its overflow group), so this run's window is moved to start there and to end at the
     * second number above it that is no group of this machine, the one other line of the helper it rewrites.
     */
    @Test
    void aFolderMadeBeforeTheLedgerHoldsItsNumber() throws IOException {
        String[] groups = NftRunner.Result.of(List.of("id", "-G"), null, 20).stdout().trim().split("\\s+");
        assertThat(groups).as("this user has a group beside its own, which the namespace does not map")
            .hasSizeGreaterThan(1);
        Path legacy = Files.createDirectories(root.resolve("shared/legacy"));
        assertThat(NftRunner.Result.of(List.of("chgrp", groups[1], legacy.toString()), null, 20).exitCode())
            .as("the legacy folder given that group").isZero();
        Result shown = inNamespace("stat", "-c", "%g", legacy.toString());
        assertThat(shown.exitCode()).as("its group as the namespace shows it (" + shown.stderr().trim() + ")")
            .isZero();
        int seen = Integer.parseInt(shown.stdout().trim());
        List<Integer> free = new ArrayList<>();
        for (int group = seen + 1; free.size() < 2 && group < seen + 1000; group++) {
            if (inNamespace("getent", "group", String.valueOf(group)).exitCode() != 0) {
                free.add(group);
            }
        }
        assertThat(free).as("two numbers above it that are no group of this machine").hasSize(2);
        String window = "\nSHARED_GROUP_FIRST=" + PrivilegedHelper.SHARED_GROUP_FIRST + "\nSHARED_GROUP_LAST="
            + PrivilegedHelper.SHARED_GROUP_LAST + "\n";
        assertThat(this.body).as("the helper's window, which this run moves").contains(window);
        Files.writeString(this.helper, this.body.replace(window, "\nSHARED_GROUP_FIRST=" + seen
            + "\nSHARED_GROUP_LAST=" + free.get(1) + "\n"));

        // 1. A new folder passes the legacy folder's number by, though no ledger line names it.
        assertThat(claim("fresh")).as("step 1: THE ASSERTION, the first free number past it")
            .isEqualTo(String.valueOf(free.get(0)));
        assertThat(claim("later")).as("step 1: and the next").isEqualTo(String.valueOf(free.get(1)));

        // 2. The legacy folder's own claim enters it with the group it carries.
        assertThat(claim("legacy")).as("step 2: its own number").isEqualTo(String.valueOf(seen));
        assertThat(Files.readAllLines(this.ledger)).as("step 2: THE ASSERTION, entered")
            .contains(seen + " " + root + "/shared/legacy");

        // 3. The window is full: refused in words.
        Files.createDirectories(root.resolve("shared/more"));
        assertRefused(run("volume-group", root + "/shared/more", "claim"), "step 3: full", "every group of");
    }

    /** @return the number the helper hands the folder of that name, which it makes first: a claim asks one that is there */
    private String claim(String name) {
        try {
            Files.createDirectories(root.resolve("shared/" + name));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Result result = run("volume-group", root + "/shared/" + name, "claim");
        assertThat(result.exitCode()).as("the claim of " + name + " (" + result.stderr().trim() + ")").isZero();
        return result.stdout().trim();
    }

    private static void assertRefused(Result result, String step, String words) {
        assertThat(result.exitCode()).as(step + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(step + " says so").contains(words);
    }

    private static String whole(String path) {
        return path.startsWith("!") ? path.substring(1) : root + path;
    }

    private record Result(int exitCode, String stdout, String stderr) {
    }

    /** Runs the helper with its storage area (the test's root) a mount point, as a server's area is. */
    private Result run(String... args) {
        return runOn(true, args);
    }

    /** Runs the helper with its storage area a plain folder: an area whose filesystem is not mounted. */
    private Result runUnmounted(String... args) {
        return runOn(false, args);
    }

    private Result runOn(boolean mounted, String... args) {
        List<String> argv = new ArrayList<>(List.of("sh", "-c",
            (mounted ? "mount --bind \"$1\" \"$1\" && " : "") + "shift && exec bash \"$@\"", "sh", root.toString(),
            this.helper.toString()));
        argv.addAll(List.of(args));
        return inNamespace(argv.toArray(String[]::new));
    }

    /** Runs a command as root of an unprivileged user namespace that maps this user alone, as the helper runs here. */
    private static Result inNamespace(String... command) {
        List<String> argv = new ArrayList<>(List.of("unshare", "--user", "--map-root-user", "--pid", "--fork",
            "--mount", "--mount-proc"));
        argv.addAll(List.of(command));
        NftRunner.Result result = NftRunner.Result.of(argv, null, 20);
        return new Result(result.exitCode(), result.stdout(), result.stderr());
    }
}
