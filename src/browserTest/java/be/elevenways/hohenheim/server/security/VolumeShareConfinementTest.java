package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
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
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper's shared-folder arms: volume-share gives a group only to a shared folder of a storage area,
 * only a group of the shared window and only the one the machine's ledger lets that folder hold, volume-group hands
 * each folder one number of the machine's (never one a folder on its storage holds), lets unprivileged guests map it
 * and takes that back with the number, every other path or argument refused before anything changes, and
 * volume-write puts a folder's archived content back confined to it, and volume-repair walks no other folder.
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

    /** @return per refused repair: what it is, its path below the root (or a whole path), its top folder and cursor */
    static Stream<Arguments> refusedRepairs() {
        return Stream.concat(refusedPaths().map(path -> Arguments.of(path.get()[0], path.get()[1], "-", "-")),
            Stream.of(Arguments.of("a symlinked shared folder", "/shared/linked", "-", "-"),
                Arguments.of("a top folder a step up", "/shared/films", "..", "-"),
                Arguments.of("a top folder that is a path", "/shared/films", "videos/../../42", "-"),
                Arguments.of("a cursor that is no walk's", "/shared/films", "-", "../etc")));
    }

    /** (RA1) Repair access walks only a shared folder of an area, by its own top folder's name and its own cursor. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedRepairs")
    void noOtherFolderIsRepaired(String shape, String path, String top, String cursor) {
        Result result = run("volume-repair", whole(path), "repair", top, cursor, "100", "5");
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains("hohenheim-helper: refused:");
        if ("-".equals(top) && "-".equals(cursor)) {
            Result asked = run("volume-reach", whole(path), "-", "8004:8003:1000,8003");
            assertThat(asked.exitCode()).as(shape + " is not asked about either").isEqualTo(REFUSED);
        }
    }

    /** Users a walk names are numbers of programs, never root's; a program asked about is one user, group and groups. */
    @Test
    void noOtherUserIsNamedOrAskedAs() {
        String films = root + "/shared/films";
        for (String user : List.of("0", "8001,0", "abc", "8001;id", "-1")) {
            assertThat(run("volume-repair", films, "repair", "-", "-", "100", "5", "-", user, "-").exitCode())
                .as("named: " + user).isEqualTo(USAGE);
            assertThat(run("volume-reach", films, "-", user + ":8003:").exitCode()).as("asked: " + user)
                .isEqualTo(USAGE);
        }
    }

    /** A call with a third argument (the old "all" walk) is the usage, never a recursive chgrp. */
    @Test
    void aThirdArgumentIsTheUsage() {
        Result result = run("volume-share", root + "/shared/films",
            String.valueOf(PrivilegedHelper.SHARED_GROUP_FIRST + 1), "all");
        assertThat(result.exitCode()).as("the usage exit").isEqualTo(USAGE);
    }

    @Test
    void theLedgerHandsEachFolderOneNumberOfItsMachine() throws IOException, InterruptedException {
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

        // 7b. (helper 28) The mapping is taken out under shadow's own lock on the file, never by usermod, which refuses
        //     while root runs anything: a lock a live process holds refuses the release with the number still held
        //     and its line kept; one a process that no longer runs left is taken over as shadow's own tools take it
        //     over, and once held, what earlier runs left beside the file goes (the file of a process that no longer
        //     runs, a new file older than a minute), nothing else; a line an older helper left behind (the map then
        //     adds nothing) goes with the release, no lock left.
        Files.createDirectories(root.resolve("shared/radio"));
        String radio = claim("radio");
        String older = "root:1000000:1000000000\nroot:" + first + ":1\nroot:" + radio + ":1\n";
        Files.writeString(this.subgid, older);
        assertThat(run("volume-group", root + "/shared/radio", "map").exitCode()).as("step 7b: mapped").isZero();
        Files.delete(root.resolve("shared/radio"));
        Path lock = Path.of(this.subgid + ".lock");
        // The helper runs in a pid namespace of its own (inNamespace): the one live process its kill -0 sees is the
        // namespace's first, pid 1, and a number past every pid_max a kernel ships is a process that does not run.
        Files.writeString(lock, "1");
        assertRefused(run("volume-group", root + "/shared/radio", "release"), "step 7b: a live lock",
            "is locked by process 1;");
        assertThat(List.of(Files.readString(this.subgid), Files.readString(this.ledger).contains("/shared/radio")))
            .as("step 7b: THE ASSERTION, refused with its line and its number kept").containsExactly(older, true);
        Files.writeString(lock, "4999999");
        Path etc = this.subgid.getParent();
        Path deadOwn = etc.resolve("subgid.4999998");
        Path oldFresh = etc.resolve("subgid.hohenheim-Ab3xYz");
        Path newFresh = etc.resolve("subgid.hohenheim-Zz9zzz");
        Path other = etc.resolve("subgid.Ab3xYz");
        for (Path left : List.of(deadOwn, oldFresh, newFresh, other)) {
            Files.writeString(left, "left\n");
        }
        Files.setLastModifiedTime(oldFresh, FileTime.from(Now.instant().minus(Duration.ofMinutes(3))));
        Files.setLastModifiedTime(other, FileTime.from(Now.instant().minus(Duration.ofMinutes(3))));
        Result freed = run("volume-group", root + "/shared/radio", "release");
        assertThat(freed.exitCode()).as("step 7b: a dead lock taken over (" + freed.stderr().trim() + ")").isZero();
        assertThat(List.of(Files.readString(this.subgid), Files.readString(this.ledger).contains("/shared/radio"),
                Files.exists(lock)))
            .as("step 7b: THE ASSERTION, the line gone, every other kept, no lock left")
            .containsExactly("root:1000000:1000000000\nroot:" + first + ":1\n", false, false);
        assertThat(List.of(Files.exists(deadOwn), Files.exists(oldFresh), Files.exists(newFresh), Files.exists(other)))
            .as("step 7b: THE ASSERTION, a dead process's file and an old new file gone, a fresh one and others kept")
            .containsExactly(false, false, true, true);
        Files.delete(newFresh);
        Files.delete(other);

        // 7c. A number whose line the file does not hold is released with the file left byte for byte as it was.
        String kept = "root:1000000:1000000000\nroot:" + first + ":1\n";
        claim("tv");
        Files.delete(root.resolve("shared/tv"));
        assertThat(run("volume-group", root + "/shared/tv", "release").exitCode()).as("step 7c: released").isZero();
        assertThat(Files.readString(this.subgid)).as("step 7c: THE ASSERTION, the file as it was").isEqualTo(kept);

        // 7d. A file whose last line is the dropped one and is not closed loses that line alone; root's own range and
        //     the other mapping stay, the file closed.
        String jazz = claim("jazz");
        Files.writeString(this.subgid, kept + "root:" + jazz + ":1");
        Files.delete(root.resolve("shared/jazz"));
        Result unclosed = run("volume-group", root + "/shared/jazz", "release");
        assertThat(unclosed.exitCode()).as("step 7d: released (" + unclosed.stderr().trim() + ")").isZero();
        assertThat(Files.readString(this.subgid)).as("step 7d: THE ASSERTION, only its line gone").isEqualTo(kept);

        // 7e. A file that cannot be read refuses the release with nothing changed: the ledger keeps its line, so the
        //     next release tries again. /proc/sys/vm/drop_caches is a regular file no one may read, root included.
        String blues = claim("blues");
        Files.delete(root.resolve("shared/blues"));
        String installedSubgid = "\nSUBGID=\"$SHADOW_PREFIX/etc/subgid\"\n";
        assertThat(this.body).as("the helper's subordinate group file, which this step moves").contains(installedSubgid);
        Files.writeString(this.helper, this.body.replace(installedSubgid, "\nSUBGID=/proc/sys/vm/drop_caches\n"));
        assertRefused(run("volume-group", root + "/shared/blues", "release"), "step 7e: an unreadable file",
            "'/proc/sys/vm/drop_caches' could not be read; group " + blues + " is still mapped and nothing was changed");
        Files.writeString(this.helper, this.body);
        assertThat(Files.readString(this.ledger)).as("step 7e: THE ASSERTION, its line kept")
            .contains(blues + " " + root + "/shared/blues");

        // 7f. (review of 2026-12-08) The drop never says done for what it did not do: a file that is a symlink is
        //     refused, its target and the ledger's line kept; a line with trailing blanks and a carriage return goes,
        //     and a line of another number that starts alike (root:<n>0:1) or carries a leading zero stays.
        String soul = claim("soul");
        Files.delete(root.resolve("shared/soul"));
        Path target = this.ledgerDirectory.resolve("subgid-target");
        String linked = kept + "root:" + soul + ":1\n";
        Files.writeString(target, linked);
        Files.delete(this.subgid);
        Files.createSymbolicLink(this.subgid, target);
        assertRefused(run("volume-group", root + "/shared/soul", "release"), "step 7f: a symlinked file",
            "is not a plain file; group " + soul + " is still mapped");
        assertThat(List.of(Files.readString(target), Files.readString(this.ledger).contains("/shared/soul")))
            .as("step 7f: THE ASSERTION, the target and the ledger's line as they were").containsExactly(linked, true);
        Files.delete(this.subgid);
        Files.writeString(this.subgid, kept + "root:" + soul + ":1 \t\r\nroot:" + soul + "0:1\nroot:0" + soul
            + ":1\n");
        Result blank = run("volume-group", root + "/shared/soul", "release");
        assertThat(blank.exitCode()).as("step 7f: released (" + blank.stderr().trim() + ")").isZero();
        assertThat(List.of(Files.readString(this.subgid), Files.readString(this.ledger).contains("/shared/soul")))
            .as("step 7f: THE ASSERTION, exactly its own line gone, blanks and all")
            .containsExactly(kept + "root:" + soul + "0:1\nroot:0" + soul + ":1\n", false);
        Files.writeString(this.subgid, kept);

        // 7g. A ledger line edited by hand to a number outside the window is judged as a claim judges one: the
        //     release is refused before the subordinate groups are touched.
        Files.writeString(this.ledger, Files.readString(this.ledger) + "70 " + root + "/shared/hand\n");
        Files.writeString(this.subgid, kept + "root:70:1\n");
        assertRefused(run("volume-group", root + "/shared/hand", "release"), "step 7g: a hand-edited number",
            "group 70 is outside");
        assertThat(List.of(Files.readString(this.subgid), Files.readString(this.ledger).contains("/shared/hand")))
            .as("step 7g: THE ASSERTION, nothing changed").containsExactly(kept + "root:70:1\n", true);
        Files.writeString(this.ledger, Files.readString(this.ledger).replace("70 " + root + "/shared/hand\n", ""));
        Files.writeString(this.subgid, kept);

        // 7h. (review of 2026-12-08) A mapping of the window no folder holds (an older helper's release dropped the
        //     ledger's line and kept it) goes before a claim hands a number out; a line outside the window and root's
        //     own range stay. One that cannot be dropped (its file locked by a live process) is passed by.
        String next = claim("probe");
        Files.delete(root.resolve("shared/probe"));
        assertThat(run("volume-group", root + "/shared/probe", "release").exitCode()).as("step 7h: freed").isZero();
        String orphaned = kept + "root:" + next + ":1\nroot:7000:1\n";
        Files.writeString(this.subgid, orphaned);
        assertThat(claim("orchid")).as("step 7h: the orphan's number, its mapping gone first").isEqualTo(next);
        assertThat(Files.readString(this.subgid)).as("step 7h: THE ASSERTION, the orphan healed, every other line kept")
            .isEqualTo(kept + "root:7000:1\n");
        Files.delete(root.resolve("shared/orchid"));
        assertThat(run("volume-group", root + "/shared/orchid", "release").exitCode()).as("step 7h: freed").isZero();
        Files.writeString(this.subgid, orphaned);
        Files.writeString(lock, "1");
        String passed = claim("lotus");
        Files.delete(lock);
        assertThat(List.of(passed.equals(next), Files.readString(this.subgid)))
            .as("step 7h: THE ASSERTION, a mapping that stays is never handed out, the file as it was")
            .containsExactly(false, orphaned);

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
        String outsider = outsideGroup();
        Path legacy = Files.createDirectories(root.resolve("shared/legacy"));
        assertThat(NftRunner.Result.of(List.of("chgrp", outsider, legacy.toString()), null, 20).exitCode())
            .as("the legacy folder given that group").isZero();
        int[] window = windowFromOverflow(legacy);
        int seen = window[0];

        // 1. A new folder passes the legacy folder's number by, though no ledger line names it.
        assertThat(claim("fresh")).as("step 1: THE ASSERTION, the first free number past it")
            .isEqualTo(String.valueOf(window[1]));
        assertThat(claim("later")).as("step 1: and the next").isEqualTo(String.valueOf(window[2]));

        // 2. The legacy folder's own claim enters it with the group it carries.
        assertThat(claim("legacy")).as("step 2: its own number").isEqualTo(String.valueOf(seen));
        assertThat(Files.readAllLines(this.ledger)).as("step 2: THE ASSERTION, entered")
            .contains(seen + " " + root + "/shared/legacy");

        // 3. The window is full: refused in words.
        Files.createDirectories(root.resolve("shared/more"));
        assertRefused(run("volume-group", root + "/shared/more", "claim"), "step 3: full", "every group of");
    }

    /**
     * (I1a, 2026-12-16) A number already owning a folder directly inside a shared folder of the place a folder is made
     * on is never handed out: the trial pool's folder on Gobelijn took 8001, the user owning its drives' top folders.
     */
    @Test
    void aNumberOwningFilesOnThePlaceIsNeverHandedOut() throws IOException {
        String outsider = outsideGroup();
        // No folder of the place carries that number itself (the legacy folder of the test beside, which shares this
        // root, is given back this user's own group), so only the top folder inside tardis can be why it is passed by.
        Path legacy = root.resolve("shared/legacy");
        if (Files.isDirectory(legacy)) {
            String own = NftRunner.Result.of(List.of("id", "-g"), null, 20).stdout().trim();
            assertThat(NftRunner.Result.of(List.of("chgrp", own, legacy.toString()), null, 20).exitCode())
                .as("the legacy folder given back this user's group").isZero();
        }
        // The pool's folder as an adoption leaves it: its drives' top folders moved into it, carrying their numbers.
        Path videos = Files.createDirectories(root.resolve("shared/tardis/videos"));
        assertThat(NftRunner.Result.of(List.of("chgrp", outsider, videos.toString()), null, 20).exitCode())
            .as("its top folder given that group").isZero();
        int[] window = windowFromOverflow(videos);

        // 1. THE ASSERTION: the folder holding it is handed the next number, never the one its top folder carries.
        assertThat(claim("tardis")).as("step 1: past the number owning its top folder")
            .isEqualTo(String.valueOf(window[1]));

        // 2. A folder made later on the same place passes it by too; the window then holds nothing more.
        assertThat(claim("films")).as("step 2: a later folder on the place").isEqualTo(String.valueOf(window[2]));
        Files.createDirectories(root.resolve("shared/more"));
        assertRefused(run("volume-group", root + "/shared/more", "claim"), "step 2: then full", "every group of");
    }

    /** @return a group of this user beside its own, which the test's namespace does not map */
    private static String outsideGroup() {
        String[] groups = NftRunner.Result.of(List.of("id", "-G"), null, 20).stdout().trim().split("\\s+");
        assertThat(groups).as("this user has a group beside its own, which the namespace does not map")
            .hasSizeGreaterThan(1);
        return groups[1];
    }

    /**
     * Moves this run's window to start at the group the namespace shows for {@code carrier} (its overflow group) and
     * to end at the second number above it that is no group of this machine, the one other line of the helper it
     * rewrites.
     *
     * AIDEV-NOTE: a group of the window can only be seen here as the group the namespace shows for a folder of a
     * group it does not map (its overflow group).
     *
     * @return the overflow group, then the two free numbers above it
     */
    private int[] windowFromOverflow(Path carrier) throws IOException {
        Result shown = inNamespace("stat", "-c", "%g", carrier.toString());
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
        return new int[] {seen, free.get(0), free.get(1)};
    }

    /**
     * (review of 2026-12-08) A folder's archive, its tenant's writing, is put back confined: only into an empty folder,
     * never steering a write out of it, no file it holds keeping a set-user or set-group bit, a directory keeping its
     * set-group bit; a declared volume's archive is put back as it was archived.
     */
    @Test
    void aFoldersArchiveIsPutBackConfinedToIt() throws IOException {
        Path work = Files.createDirectories(this.ledgerDirectory.resolve("archives"));
        Path archive = HostFixtures.untrustedArchive(work, root + "/outside", "../../outside");
        Path folder = Files.createDirectories(root.resolve("shared/restored"));

        // 1. A folder that holds anything is refused before tar reads a byte: a link a tenant left standing there
        //    would carry the archive's members out of it.
        Files.createSymbolicLink(folder.resolve("x"), root.resolve("outside"));
        Result standing = write("", folder, archive, true);
        assertRefused(standing, "step 1: a folder holding a link", "is not empty");
        assertThat(Files.exists(root.resolve("outside/through"))).as("step 1: THE ASSERTION, nothing written outside")
            .isFalse();
        Files.delete(folder.resolve("x"));

        // 2. (second review of 2026-12-08) A listing that fails is no empty folder, and a machine without setpriv is
        //    refused in the missing program's words, both before tar reads a byte.
        assertRefused(write("mount --bind /bin/false \"$(command -v ls)\" && ", folder, archive, true),
            "step 2: a listing that fails", "could not be listed; nothing was changed");
        assertRefused(write("mount --bind /dev/null \"$(command -v setpriv)\" && ", folder, archive, true),
            "step 2: no setpriv", "setpriv is missing (package util-linux); nothing was changed");
        assertThat(List.of(Files.exists(root.resolve("outside/through")), Files.exists(folder.resolve("suid"))))
            .as("step 2: THE ASSERTION, nothing written by either").isEqualTo(List.of(false, false));

        // 3. Into the empty folder: the archive's own links lead nowhere while its members unpack, so the members
        //    through them fail the write and nothing lands outside; what did land keeps no set-user or set-group bit
        //    on a file, the directory its set-group bit.
        Result written = write("", folder, archive, true);
        assertThat(List.of(written.exitCode() != 0 && written.exitCode() != REFUSED,
                written.stderr().contains("through")))
            .as("step 3: the write fails on the members through the links (" + written.stderr().trim() + ")")
            .isEqualTo(List.of(true, true));
        assertThat(List.of(Files.exists(root.resolve("outside/through")), modeOf(folder.resolve("suid")),
                modeOf(folder.resolve("sgid")), modeOf(folder.resolve("sgdir"))))
            .as("step 3: THE ASSERTION, nothing outside, no file's bit kept, the directory's set-group bit kept")
            .isEqualTo(List.of(false, "755", "755", "2775"));

        // 4. (second review of 2026-12-08) A declared volume's archive, not asked confined, comes back as archived:
        //    its files keep their set-id bits, as the volume it was read from held them; only into an empty folder.
        Path volume = Files.createDirectories(root.resolve("42/restored"));
        Result asArchived = write("", volume, archive, false);
        assertThat(List.of(asArchived.exitCode() != REFUSED, Files.exists(root.resolve("outside/through")),
                modeOf(volume.resolve("suid")), modeOf(volume.resolve("sgid"))))
            .as("step 4: THE ASSERTION, unpacked as archived (" + asArchived.stderr().trim() + "), nothing outside")
            .isEqualTo(List.of(true, false, "4755", "2755"));
        assertRefused(write("", volume, archive, false), "step 4: a volume holding anything", "is not empty");
    }

    /**
     * @return the helper's volume-write of the archive into the folder, confined or as archived, as root of the test's
     *         namespace once the shell lines given ran
     */
    private Result write(String before, Path folder, Path archive, boolean confined) {
        return inNamespace("sh", "-c", "mount --bind \"$1\" \"$1\" && " + before + "exec bash \"$2\" volume-write \"$3\""
                + " keep" + (confined ? " " + PrivilegedHelper.CONFINED : "") + " < \"$4\"",
            "sh", root.toString(), this.helper.toString(), folder.toString(), archive.toString());
    }

    /** @return the permission bits of a path, special ones included, as stat prints them in octal */
    private static String modeOf(Path path) {
        return NftRunner.Result.of(List.of("stat", "-c", "%a", path.toString()), null, 20).stdout().trim();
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
