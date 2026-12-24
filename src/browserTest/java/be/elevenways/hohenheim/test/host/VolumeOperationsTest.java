package be.elevenways.hohenheim.test.host;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.QuotaCount;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.host.XfsVolumeOperations;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * What each volume backend DOES, over a fake host shell: the btrfs member's real commands,
 * and every other member's refusal by name.
 *
 * AIDEV-NOTE: the assertions are on the COMMANDS, not on a filesystem. That is the whole
 * point of the {@link HostShell} seam -- a btrfs kernel is not available on every machine
 * that runs this suite, and the defects this tier can ship (a quota that was never applied,
 * a snapshot taken inside the volume it copies, a destroy that rm -rf's a subvolume) are all
 * visible in the command text. {@code BtrfsVolumeLiveTest} is the half that proves the
 * commands are the RIGHT commands on a real filesystem; neither half replaces the other.
 */
class VolumeOperationsTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** A shell that records what it was asked and answers whatever the test decides. */
    private static final class FakeShell implements HostShell {

        /** Written by the background count after a delete as well as by the test's own thread. */
        private final List<String> scripts = Collections.synchronizedList(new ArrayList<>());
        /** The cap each script was run under, by the same index. */
        private final List<Long> caps = Collections.synchronizedList(new ArrayList<>());
        private final Function<String, Result> answer;
        /** Whether the fake pretends to be root; the default every older step assumes. */
        private boolean elevated = true;

        FakeShell(@NonNull Function<String, Result> answer) {
            this.answer = answer;
        }

        static FakeShell succeeding() {
            return new FakeShell(script -> new Result(0, ""));
        }

        FakeShell unprivileged() {
            this.elevated = false;
            return this;
        }

        @Override
        public boolean elevated() {
            return this.elevated;
        }

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            this.scripts.add(script);
            this.caps.add(timeoutSeconds);
            return this.answer.apply(script);
        }

        @Override
        public @NonNull Result runFeeding(@NonNull String script, @NonNull InputStream source, long timeoutSeconds) {
            return this.run(script, timeoutSeconds);
        }

        String last() {
            synchronized (this.scripts) {
                return this.scripts.get(this.scripts.size() - 1);
            }
        }

        /**
         * @return the operation's own acting script: the last that is no part of a count (the kernel's flag, the
         *         helper's state, rescan or sync), which a limit and a delete run beside their command
         */
        String acted() {
            synchronized (this.scripts) {
                for (int at = this.scripts.size() - 1; at >= 0; at--) {
                    if (!counting(this.scripts.get(at))) {
                        return this.scripts.get(at);
                    }
                }
            }
            throw new AssertionError("no acting script: " + this.scripts);
        }

        String all() {
            synchronized (this.scripts) {
                return String.join("\n", this.scripts);
            }
        }

        /** @return whether the script is part of a count: a read of the flag, or one of the helper's quota actions */
        static boolean counting(String script) {
            return script.contains("qgroups/inconsistent") || script.contains("action=")
                || script.contains("incus-quota");
        }
    }

    /**
     * The btrfs lane end to end: a subvolume per volume, a qgroup limit that is enabled
     * first, a snapshot that lands OUTSIDE the volume, and a destroy that deletes the
     * subvolume rather than walking it.
     */
    @Test
    void theBtrfsMemberSpeaksSubvolumesQuotasAndSnapshots() {

        FakeShell shell = FakeShell.succeeding();
        VolumeOperations btrfs = VolumeOperations.forBackend(HostFixtures.btrfs(), shell);
        String volume = "/srv/data/volumes/42/home";

        // 1. CREATE is idempotent by construction: it makes the parent, then creates the subvolume only when the path
        //    is not one already (its inode is 256), a test that needs no root where `subvolume show` does.
        btrfs.create(volume);
        assertThat(shell.acted())
            .as("step 1: create makes the parent, probes, and creates a SUBVOLUME")
            .contains("mkdir -p '/srv/data/volumes/42'")
            .contains("[ \"$(stat -c %i '" + volume + "' 2>/dev/null)\" = 256 ] ||")
            .contains("btrfs subvolume create '" + volume + "'");
        assertThat(shell.acted())
            .as("step 1: and never falls back to a plain directory, which would take no"
                + " quota and no snapshot while looking identical")
            .doesNotContain("mkdir -p '" + volume + "'");

        // 2. QUOTA: enabled on the filesystem first (a no-op where it already is), then
        //    limited on the subvolume's quota group, named by its id on the volume root. Without the enable the FIRST
        //    volume on a fresh host silently has no cap.
        btrfs.setQuota(volume, 5L * 1024 * 1024 * 1024);
        assertThat(shell.acted())
            .as("step 2: quota enable precedes the limit, and the limit is in bytes")
            .contains("btrfs quota enable '/srv/data/volumes'")
            .contains("btrfs inspect-internal rootid '" + volume + "'")
            .contains("btrfs qgroup limit 5368709120 \"0/$qgroup\" '/srv/data/volumes'");

        // 3. A cleared cap is the word btrfs uses, not a zero.
        btrfs.setQuota(volume, null);
        assertThat(shell.acted())
            .as("step 3: a null cap clears the limit")
            .contains("btrfs qgroup limit none \"0/$qgroup\" '/srv/data/volumes'");

        // 3b. (R10 N2) A folder over its limit, on a shell answering as btrfs does: a limit change naming the
        //     subvolume's PATH is refused ("Disk quota exceeded", the transaction is charged to the full subvolume),
        //     one naming its quota group on the volume root works. Raising and removing its limit both work. Red on
        //     e78d9259: the limit named the path, and only root could free the folder by hand.
        FakeShell overLimit = new FakeShell(script -> script.contains("qgroup limit")
                && script.matches("(?s).*qgroup limit \\S+ '" + volume + "'.*")
            ? new HostShell.Result(1, "ERROR: unable to limit requested quota group: Disk quota exceeded")
            : new HostShell.Result(0, script.contains("rootid") ? "3324\n" : ""));
        VolumeOperations full = VolumeOperations.forBackend(HostFixtures.btrfs(), overLimit);
        full.setQuota(volume, 20L * 1024 * 1024 * 1024);
        full.setQuota(volume, null);
        assertThat(overLimit.all()).as("step 3b: THE ASSERTION, a higher limit and then none were taken by its group")
            .contains("btrfs qgroup limit 21474836480 \"0/$qgroup\" '/srv/data/volumes'")
            .contains("btrfs qgroup limit none \"0/$qgroup\" '/srv/data/volumes'");

        // 4. SNAPSHOT lands in a sibling .snapshots tree, read-only. A snapshot inside the
        //    volume would be copied by the next snapshot, forever.
        String snapshot = btrfs.snapshot(volume, "predeploy");
        assertThat(snapshot)
            .as("step 4: the snapshot path is outside the volume it copies")
            .startsWith("/srv/data/volumes/" + VolumeOperations.SNAPSHOT_DIRECTORY
                + "/42/home@predeploy-")
            .doesNotContain(volume + "/");
        assertThat(shell.acted())
            .as("step 4: taken read-only")
            .contains("btrfs subvolume snapshot -r '" + volume + "'");

        // 4b. DELETING the snapshot also takes its instance's folder of the snapshot tree once it is empty: a backup's
        //     snapshot left an empty .snapshots/<id> on starfleet. The live instance folder holds the volume, so the
        //     same prune's rmdir leaves it alone.
        btrfs.deleteSnapshot(snapshot);
        assertThat(shell.scripts.get(shell.scripts.size() - 2))
            .as("step 4b: the snapshot subvolume goes first")
            .contains("btrfs subvolume delete '" + snapshot + "'");
        assertThat(shell.acted())
            .as("step 4b: then the emptied snapshot-tree folder of instance 42, through the prune")
            .contains("rmdir --ignore-fail-on-non-empty '/srv/data/volumes/"
                + VolumeOperations.SNAPSHOT_DIRECTORY + "/42'")
            .doesNotContain("rm -rf");

        // 5. DESTROY deletes the subvolume; only a path that is NOT a subvolume falls back
        //    to rm -rf, so a stray directory is still reclaimed.
        btrfs.destroy(volume);
        assertThat(shell.acted())
            .as("step 5: destroy deletes the subvolume, with rm -rf only as the fallback")
            .contains("btrfs subvolume delete '" + volume + "'")
            .contains("rm -rf '" + volume + "'");

        // 5b. PRUNE takes the instance's folder and its snapshot mirror only when they hold nothing: Delete with data
        //     left an empty /volumes/<id> behind on the host.
        btrfs.pruneOwner("/srv/data/volumes/42");
        assertThat(shell.acted())
            .as("step 5b: prune removes the empty instance folder and its snapshot mirror, nothing that holds data")
            .contains("rmdir --ignore-fail-on-non-empty '/srv/data/volumes/42'")
            .contains("rmdir --ignore-fail-on-non-empty '/srv/data/volumes/"
                + VolumeOperations.SNAPSHOT_DIRECTORY + "/42'")
            .doesNotContain("rm -rf");

        // 5c. (daystrom 2026-12-08) No size limit holds while the filesystem calls its count inconsistent, and the
        //     kernel says so seconds after a delete, once its cleaner dropped what went. A limit is written only once
        //     the kernel's flag (read without root) says counted. Where it does not, Hohenheim counts the filesystem
        //     again in the background (one job per filesystem, started at most twice) and the limit WAITS for that
        //     count, bounded: one that ended counted is written in the same call, as a deploy needs; one that did not
        //     is refused in words saying so, never a command (its job ends after its second start, well inside the
        //     bound). Accounting that is off is switched on
        //     first; a filesystem whose state can be read neither way gets its limit as before; one the kernel calls
        //     inconsistent whose helper is missing is refused in the helper's words, nothing started. A delete answers
        //     once the subvolume is gone; the wait for the cleaning and the count again run after it, in the
        //     background.
        record Row(String step, boolean flagReadable, String state, boolean counted, boolean counts, int rescans,
                   List<String> causes, List<String> written) {}
        for (Row row : List.of(
                new Row("counted: the flag read alone", true, "answers", true, true, 0, List.of(), List.of("1024")),
                new Row("inconsistent: counted again once and written in the same call", true, "answers", false, true,
                    1, List.of(), List.of("1024")),
                new Row("inconsistent and staying so: two counts, then refused as unfinished", true, "answers", false,
                    false, 2, List.of("unfinished"), List.of()),
                new Row("not known either way: written as before", false, "refused", false, true, 0, List.of(),
                    List.of("1024")),
                new Row("accounting off: switched on, counted by it, then written", false, "off", false, true, 0,
                    List.of(), List.of("none", "1024")),
                new Row("inconsistent, no helper: refused in its words, nothing started", true, "missing", false,
                    true, 0, List.of("helper_missing"), List.of()))) {
            boolean[] counted = {row.counted()};
            boolean[] on = {!"off".equals(row.state())};
            FakeShell counting = new FakeShell(script -> {
                if (script.contains("qgroups/inconsistent")) {
                    return new HostShell.Result(0, !row.flagReadable() ? "unread\n" : counted[0] ? "0\n" : "1\n");
                }
                if (script.contains("action=state")) {
                    return switch (row.state()) {
                        case "refused" -> new HostShell.Result(1, "hohenheim-helper: refused: no such pool");
                        case "missing" -> new HostShell.Result(1, PrivilegedHelper.MISSING);
                        default -> new HostShell.Result(0, "running no\nconsistent "
                            + (!on[0] ? "off" : counted[0] ? "yes" : "no") + "\n");
                    };
                }
                if (script.contains("qgroup limit") && !on[0]) {
                    // Switching accounting on counts what the filesystem holds.
                    on[0] = true;
                    counted[0] = true;
                }
                return new HostShell.Result(0, script.contains("action=rescan") ? rescanned(counted, row.counts())
                    : "");
            });
            VolumeOperations limited = VolumeOperations.forBackend(HostFixtures.btrfs(), counting);
            List<String> causes = new ArrayList<>();
            Throwable said = catchThrowable(() -> limited.setQuota(volume, 1024L));
            assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 5c: %s: its count ended", row.step())
                .isTrue();
            if (said != null) {
                assertThat(said).as("step 5c: %s: refused in words", row.step()).isInstanceOf(Violations.class);
                causes.add(String.valueOf(((Violations) said).all().getFirst().message().args().asMap().get("cause")));
            }
            List<String> written = new ArrayList<>();
            Matcher limit = Pattern.compile("qgroup limit (\\S+) ").matcher(counting.all());
            while (limit.find()) {
                written.add(limit.group(1));
            }
            assertThat(List.of(counting.all().split("action=rescan", -1).length - 1, causes, written))
                .as("step 5c: THE ASSERTION, %s", row.step()).containsExactly(row.rescans(), row.causes(),
                    row.written());
        }
        for (String language : List.of("en", "nl")) {
            List<String> sentences = new ArrayList<>();
            for (String cause : List.of("counting", "unfinished", "helper_missing", "helper_older", "unread")) {
                sentences.add(HohenheimMicrocopy.VIOLATIONS.of("volume_quota_uncounted").withArg("path", volume)
                    .withArg("backend", "Btrfs").withArg("said", "s").withArg("cause", cause).withArg("minutes", 2)
                    .resolve(LocaleChain.ofTags(language), MessageResolvers.getDefault()));
            }
            assertThat(sentences).as("step 5c: each cause its own words in %s, none a command", language)
                .doesNotHaveDuplicates().noneMatch(sentence -> sentence.contains("btrfs "));
        }
        FakeShell idle = new FakeShell(script -> new HostShell.Result(0, script.contains("qgroups/inconsistent")
            ? "0\n" : ""));
        VolumeOperations.forBackend(HostFixtures.btrfs(), idle).countAgain("/srv/data/volumes");
        assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 5c: the counted area's ask ended").isTrue();
        assertThat(idle.scripts).as("step 5c: a counted area is asked as a sweep asks it, and nothing is started")
            .anyMatch(script -> script.contains("qgroups/inconsistent"))
            .noneMatch(script -> script.contains("action=state") || script.contains("action=rescan"));
        boolean[] afterDelete = {false};
        CountDownLatch recounted = new CountDownLatch(1);
        FakeShell deleting = new FakeShell(script -> {
            if (script.contains("action=rescan")) {
                recounted.countDown();
            }
            return new HostShell.Result(0,
                script.contains("qgroups/inconsistent") ? (afterDelete[0] ? "0\n" : "1\n")
                    : script.contains("action=rescan") ? rescanned(afterDelete, true)
                    : script.contains("action=state") ? "running no\nconsistent " + (afterDelete[0] ? "yes" : "no") + "\n"
                    : script.contains("action=sync") ? "synced\n" : "");
        });
        VolumeOperations.forBackend(HostFixtures.btrfs(), deleting).destroy(volume);
        assertThat(deleting.acted()).as("step 5c: the delete answered with its own command")
            .contains("btrfs subvolume delete '" + volume + "'");
        ThreadWaits.await(recounted, Duration.ofSeconds(10), "the count after the delete");
        assertThat(deleting.scripts.stream().map(script -> script.contains("subvolume delete") ? "delete"
                : script.contains("action=sync") ? "sync" : script.contains("qgroups/inconsistent") ? "flag"
                : script.contains("action=rescan") ? "rescan" : script.contains("action=state") ? "state" : "other")
                .distinct().toList())
            .as("step 5c: THE ASSERTION, a delete, then in the background the read of its filesystem (which job counts"
                + " it), the wait for its cleaning, the flag, and the count again")
            .startsWith("delete", "flag", "sync", "state", "rescan");

        // 5d. (review of 2026-12-08) One count per FILESYSTEM: a storage area and an Incus pool on one filesystem
        //     (daystrom's /dev/sda2) are one job, keyed by its UUID, so the pool's count waits for the area's round
        //     and runs after it, never beside it.
        CountDownLatch bothRead = new CountDownLatch(2);
        CountDownLatch areaRuns = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch bothRan = new CountDownLatch(2);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        FakeShell sharing = new FakeShell(script -> {
            if (script.contains("qgroups/inconsistent")) {
                bothRead.countDown();
            }
            return new HostShell.Result(0, "0\nfilesystem d642d88d-15c3-49b5-875f-74bce8ba5241\n");
        });
        Runnable round = () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            areaRuns.countDown();
            ThreadWaits.hold(release);
            running.decrementAndGet();
            bothRan.countDown();
        };
        QuotaCount.afterDelete("", sharing, "/srv/data/volumes", () -> true, round);
        ThreadWaits.await(areaRuns, Duration.ofSeconds(10), "the area's round");
        QuotaCount.afterDelete("", sharing, PrivilegedHelper.INCUS_POOLS + "/default", () -> true, () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            running.decrementAndGet();
            bothRan.countDown();
        });
        ThreadWaits.await(bothRead, Duration.ofSeconds(10), "both filesystems read");
        release.countDown();
        ThreadWaits.await(bothRan, Duration.ofSeconds(10), "both rounds");
        assertThat(most.get()).as("step 5d: THE ASSERTION, never two counts of one filesystem at once").isEqualTo(1);

        // 6. A refusing host is a NAMED violation carrying the command's own words, never
        //    a silent success -- a create nobody checked is a deploy onto no storage.
        FakeShell failing = new FakeShell(script ->
            new HostShell.Result(1, "ERROR: cannot create subvolume: Read-only file system"));
        VolumeOperations broken = VolumeOperations.forBackend(HostFixtures.btrfs(), failing);
        assertThatThrownBy(() -> broken.create(volume))
            .as("step 6: a failed create refuses by name and quotes the host")
            .isInstanceOf(Violations.class)
            .hasMessageContaining("volume_create_failed");
    }

    /**
     * The btrfs lane is root work: on a shell that is NOT root with no helper installed, every privileged binary runs
     * through {@code hohenheim_elevate}, which runs it with {@code sudo -n} where sudo grants that program without a
     * password and as the shell's own user otherwise (never a password prompt), and on a root shell nothing is
     * prefixed. This is the starfleet {@code volume_own_failed}: the unprivileged controller chowning a workspace
     * volume to a foreign uid; and archdev's: a developer's machine without sudo making its own data folder.
     */
    @Test
    void anUnprivilegedShellElevatesEveryPrivilegedBtrfsCommandWithSudo() {

        FakeShell shell = FakeShell.succeeding().unprivileged();
        VolumeOperations btrfs = VolumeOperations.forBackend(HostFixtures.btrfs(), shell);
        String volume = "/srv/data/volumes/42/home";

        // 1. own: chown to the foreign uid and the chmod both need root; the elevation asks sudo first.
        btrfs.own(volume, 100042);
        assertThat(shell.acted())
            .as("step 1: chown and chmod are elevated")
            .contains("hohenheim_elevate() { { hohenheim_e=$(LC_ALL=C sudo -n \"$@\" 2>&1 >&3); } 3>&1;")
            .contains("'sudo: a password is required'*|")
            .contains("hohenheim_elevate chown 100042:100042 '" + volume + "'")
            .contains("hohenheim_elevate chmod 0700 '" + volume + "'");

        // 2. create, quota, snapshot, destroy: every btrfs verb, mkdir and rm alike; a read-only copy is made
        //    writable before its delete, which is all its owner may delete without root, and read-only again when
        //    the delete fails, so a failure leaves it as it was.
        btrfs.create(volume);
        assertThat(shell.acted()).as("step 2: create")
            .contains("hohenheim_elevate mkdir -p").contains("hohenheim_elevate btrfs subvolume create");
        btrfs.setQuota(volume, 1024L);
        assertThat(shell.acted()).as("step 2: quota")
            .contains("hohenheim_elevate btrfs quota enable").contains("hohenheim_elevate btrfs qgroup limit");
        btrfs.snapshot(volume, "pre");
        assertThat(shell.acted()).as("step 2: snapshot")
            .contains("hohenheim_elevate btrfs subvolume snapshot -r");
        btrfs.destroy(volume);
        assertThat(shell.acted()).as("step 2: destroy")
            .contains("= ro=true ]; then hohenheim_elevate btrfs property set -ts '" + volume + "' ro false && {"
                + " hohenheim_elevate btrfs subvolume delete '" + volume + "' || { hohenheim_d=$?; hohenheim_elevate"
                + " btrfs property set -ts '" + volume + "' ro true; (exit $hohenheim_d); }; }")
            .contains("hohenheim_elevate rm -rf");
        assertThat(shell.all())
            .as("step 2: no privileged binary is ever spelled without the prefix")
            .doesNotContainPattern("(^|[^e] )(btrfs|chown|chmod|mkdir|rm) ");

        // 3. A root shell keeps the bare commands: sudo is never assumed where it is
        //    not needed (a root ssh target may not even have it installed).
        FakeShell root = FakeShell.succeeding();
        VolumeOperations asRoot = VolumeOperations.forBackend(HostFixtures.btrfs(), root);
        asRoot.own(volume, 100042);
        assertThat(root.last()).as("step 3: root runs chown bare").doesNotContain("sudo");
    }

    /**
     * An unprivileged shell goes through the privileged helper wherever the host has one,
     * and falls back to the legacy per-binary sudo only where it does not.
     *
     * AIDEV-NOTE: the helper replaced an unrestricted chown/chmod/rm/mkdir/btrfs grant, which
     * was root for anyone running as the service user. The fallback is what keeps a host
     * whose installer has not been re-run working after the controller upgrade; the installer
     * installs the helper and removes the old grant in the same run.
     */
    @Test
    void anUnprivilegedShellPrefersThePrivilegedHelper() {

        FakeShell shell = FakeShell.succeeding().unprivileged();
        VolumeOperations btrfs = VolumeOperations.forBackend(HostFixtures.btrfs(), shell);
        String volume = "/srv/data/volumes/42/home";
        String helper = HostShell.quote(PrivilegedHelper.PATH);
        Function<String, String> probe = verb -> "if [ -x " + helper + " ]; then if grep -qxF '    " + verb + ")' "
            + helper + "; then sudo -n " + helper + " ";

        // 1. own: the helper verb with the path and uid as separate quoted arguments when the
        //    installed helper answers that verb, the legacy chown only in the else branch.
        btrfs.own(volume, 100042);
        assertThat(shell.acted())
            .as("step 1: own calls the helper's volume-own verb when the helper answers it")
            .startsWith(probe.apply("volume-own") + "volume-own '" + volume + "' '100042'; else ")
            .contains("hohenheim_elevate chown 100042:100042 '" + volume + "'")
            .as("step 1: an installed helper that lacks the verb refuses it in words, never the legacy commands")
            .contains("; else { printf '%s\\n' " + HostShell.quote(PrivilegedHelper.TOO_OLD) + " >&2; false; }; fi;"
                + " else hohenheim_elevate() {");

        // 2. Every other operation names its own verb the same way; a create first asks whether the folder is there,
        //    in the same shell call, and a folder that was not reads as made by it.
        assertThat(btrfs.create(volume)).as("step 2: a silent probe means the create made the folder").isTrue();
        assertThat(shell.acted()).as("step 2: create")
            .startsWith("if [ -e '" + volume + "' ]; then echo hohenheim-volume-kept; fi; "
                + probe.apply("volume-create") + "volume-create '" + volume + "'; else ");
        btrfs.setQuota(volume, 1024L);
        assertThat(shell.acted())
            .as("step 2: quota carries the limit, and asks the helper's version that does it now")
            .startsWith("if [ -x " + helper + " ]; then if grep -qxF '    volume-quota)' " + helper
                + " && [ \"$(sed -n 's/^HELPER_VERSION=\\([0-9]*\\)$/\\1/p' " + helper + ")\" -ge 2 ] 2>/dev/null;"
                + " then sudo -n " + helper + " volume-quota '" + volume + "' '1024'; else ");
        String snapshot = btrfs.snapshot(volume, "pre");
        assertThat(shell.acted()).as("step 2: snapshot carries its target")
            .startsWith(probe.apply("volume-snapshot") + "volume-snapshot '" + volume + "' '" + snapshot
                + "'; else ");
        btrfs.destroy(volume);
        assertThat(shell.acted()).as("step 2: destroy")
            .startsWith(probe.apply("volume-destroy") + "volume-destroy '" + volume + "'; else ");
        btrfs.usage(volume);
        assertThat(shell.acted()).as("step 2: usage")
            .startsWith(probe.apply("volume-usage") + "volume-usage '" + volume + "'; else ");

        // 3. A root shell needs neither: no helper, no sudo.
        FakeShell root = FakeShell.succeeding();
        VolumeOperations.forBackend(HostFixtures.btrfs(), root).own(volume, 100042);
        assertThat(root.last()).as("step 3: root runs the bare commands")
            .doesNotContain(PrivilegedHelper.PATH).doesNotContain("sudo");

        // 4. (second review of 2026-12-08) A declared volume's content is put back as it was archived, through the
        //    helper's volume-write as before; a shared folder's, its tenant's writing, confined: through the helper
        //    alone, asked at the version that confines it, refused in words where it is older or missing, a root
        //    shell too, never a root shell's own commands.
        btrfs.restore(volume, InputStream.nullInputStream(), null, false);
        assertThat(shell.acted()).as("step 4: a volume's, as archived")
            .startsWith(probe.apply("volume-write") + "volume-write '" + volume + "' 'keep'; else ")
            .contains("hohenheim_elevate tar --numeric-owner --acls -C '" + volume + "' -xf -")
            .doesNotContain("setpriv").doesNotContain(PrivilegedHelper.CONFINED);
        String folder = "/srv/data/shared/notes";
        String confined = "if [ -x " + helper + " ]; then if grep -qxF '    volume-write)' " + helper
            + " && [ \"$(sed -n 's/^HELPER_VERSION=\\([0-9]*\\)$/\\1/p' " + helper + ")\" -ge "
            + PrivilegedHelper.CONFINED_WRITE_SINCE + " ] 2>/dev/null; then ";
        String refusals = " volume-write '" + folder + "' 'keep' 'confined'; else { printf '%s\\n' "
            + HostShell.quote(PrivilegedHelper.TOO_OLD) + " >&2; false; }; fi; else { printf '%s\\n' "
            + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }; fi";
        btrfs.restore(folder, InputStream.nullInputStream(), null, true);
        assertThat(shell.acted()).as("step 4: THE ASSERTION, a folder's confined, of helper 29 or later alone")
            .isEqualTo(confined + "sudo -n " + helper + refusals);
        VolumeOperations.forBackend(HostFixtures.btrfs(), root).restore(folder, InputStream.nullInputStream(), null,
            true);
        assertThat(root.last()).as("step 4: a root shell's through the helper as well")
            .isEqualTo(confined + helper + refusals);

        // 5. (I1a) The owner a folder's declaration names (an app image's user and group, below the uid floor): through
        //    the helper alone, asked at the version that judges those numbers, refused in words where it is older or
        //    missing; a root shell gives it with its own commands.
        btrfs.ownAs(volume, 911, 8002);
        assertThat(shell.acted()).as("step 5: THE ASSERTION, through helper 39 or later alone")
            .isEqualTo("if [ -x " + helper + " ]; then if grep -qxF '    volume-own)' " + helper
                + " && [ \"$(sed -n 's/^HELPER_VERSION=\\([0-9]*\\)$/\\1/p' " + helper + ")\" -ge "
                + PrivilegedHelper.DECLARED_OWNER_SINCE + " ] 2>/dev/null; then sudo -n " + helper
                + " volume-own '" + volume + "' '911' '8002'; else { printf '%s\\n' "
                + HostShell.quote(PrivilegedHelper.TOO_OLD) + " >&2; false; }; fi; else { printf '%s\\n' "
                + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }; fi");
        VolumeOperations.forBackend(HostFixtures.btrfs(), root).ownAs(volume, 911, 8002);
        assertThat(root.last()).as("step 5: a root shell gives the folder itself, never what it holds")
            .isEqualTo("chown 911:8002 '" + volume + "' && chmod 0770 '" + volume + "'");

        // 6. What an app's own user owned in a folder put back into another app: through the helper alone, a root
        //    shell too, given the time a payload is.
        VolumeOperations.forBackend(HostFixtures.btrfs(), root).renumber(volume, 200095);
        assertThat(root.last()).as("step 6: THE ASSERTION, helper 77 or later alone")
            .contains("-ge 77 ]").contains("then " + helper + " volume-renumber '" + volume + "' '200095'; else { ")
            .contains(HostShell.quote(PrivilegedHelper.MISSING));
    }

    /** Usage is parsed off the qgroup report, and an unreadable answer is -1, never 0. */
    @Test
    void usageIsParsedFromTheQgroupReport() {

        FakeShell shell = new FakeShell(script -> new HostShell.Result(0,
            "qgroupid         rfer         excl \n"
                + "--------         ----         ---- \n"
                + "0/258        73400320     73400320 "));
        VolumeOperations btrfs = VolumeOperations.forBackend(HostFixtures.btrfs(), shell);

        assertThat(btrfs.usage("/srv/data/volumes/42/home"))
            .as("step 1: the referenced column is the answer, header lines and all")
            .isEqualTo(73400320L);

        FakeShell unreadable = new FakeShell(script ->
            new HostShell.Result(1, "ERROR: quotas not enabled"));
        assertThat(VolumeOperations.forBackend(HostFixtures.btrfs(), unreadable)
                .usage("/srv/data/volumes/42/home"))
            .as("step 2: an unreadable usage is -1 -- reporting 0 would read as an empty"
                + " volume, which is the number an operator acts on")
            .isEqualTo(-1L);

        // 3. (R12 B2) A count btrfs itself doubts is no count: during the rescan switching accounting on starts, it
        //    prints numbers short of what the folder holds. Measuring a folder that has no count switches accounting
        //    on through the limit verb, keeping the folder's limit, and counts again.
        FakeShell rescanning = new FakeShell(script -> new HostShell.Result(0,
            "WARNING: rescan is running, qgroup data may be incorrect\nqgroupid rfer excl\n0/258 16384 16384"));
        assertThat(VolumeOperations.forBackend(HostFixtures.btrfs(), rescanning).usage("/srv/data/volumes/42/home"))
            .as("step 3: a count during a rescan is unknown").isEqualTo(-1L);
        assertThat(VolumeOperations.forBackend(HostFixtures.btrfs(), rescanning)
                .measure("/srv/data/volumes/42/home", 1024L))
            .as("step 3: and stays unknown when switching it on did not end the rescan").isEqualTo(-1L);
        assertThat(rescanning.last()).as("step 3: the last thing asked is the count again").contains("qgroup show");
        assertThat(rescanning.all()).as("step 3: switched on keeping its limit")
            .contains("quota enable").contains("qgroup limit 1024");
    }

    /**
     * The XFS project-quota kind end to end: a plain folder given a project id of its own under a lock and walked only
     * while the record that its walk finished does not stand, a hard block limit on that project, its use read off the
     * quota report (no walk), a consistent copy in the area's snapshot tree, a put-back walked again, no in-place mark
     * to set, and every verb asking the helper that carries the kind.
     */
    @Test
    void theXfsMemberSpeaksProjectQuotas() {

        FakeShell shell = FakeShell.succeeding();
        VolumeOperations xfs = VolumeOperations.forBackend(HostFixtures.xfs(), shell);
        String volume = "/srv/fast/42/db";
        String record = "'/srv/fast/42/.db" + XfsVolumeOperations.WALKED_RECORD + "'";
        assertThat(XfsVolumeOperations.walkedRecordOf(volume)).as("step 1: the walk record lies beside the folder")
            .isEqualTo("/srv/fast/42/.db.xfs-walked");

        // 1. A FIRST create makes the folder and reads its project id and its walk record in a probe's time; none
        //    stands, so the walk follows, under the payload cap: its project id, else the next free one above every id
        //    the root's report or folders hold, under a lock on the root, the record removed before the walk and
        //    written after it, naming the project id and the folder's inode.
        assertThat(xfs.create(volume)).as("step 1: made").isTrue();
        assertThat(List.of(shell.scripts.size(), shell.caps.get(0), shell.caps.get(1)))
            .as("step 1: a read, then the walk under the payload cap")
            .containsExactly(2, HostShell.TIMEOUT_SECONDS, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        assertThat(shell.scripts.get(0)).as("step 1: the read makes the folder and reads its id and record")
            .contains("mkdir -p '" + volume + "'").contains("xfs_io -c lsproj '" + volume + "'")
            .contains("cat " + record).contains("stat -c %i '" + volume + "'").doesNotContain("project -s");
        String walk = shell.last();
        assertThat(walk).as("step 1: a folder with a project id of its own")
            .contains("flock 9").contains("report -p -n -N' '/srv/fast'").contains("project -s -p");
        assertThat(List.of(walk.indexOf("flock 9") < walk.indexOf("rm -f " + record),
                walk.indexOf("rm -f " + record) < walk.indexOf("project -s -p"),
                walk.indexOf("project -s -p") < walk.indexOf("> " + record)))
            .as("step 1: THE ASSERTION, the record goes before the walk and is written only after it")
            .containsExactly(true, true, true);

        // 1b. A REPEATED create of a folder whose walk record stands issues no walk: what is made in it gets its
        //     project by itself.
        FakeShell established = new FakeShell(script -> new HostShell.Result(0, script.contains("mkdir -p")
            ? "hohenheim-volume-kept\n" + XfsVolumeOperations.WALKED + "\n" : ""));
        assertThat(VolumeOperations.forBackend(HostFixtures.xfs(), established).create(volume))
            .as("step 1b: kept").isFalse();
        assertThat(List.of(established.scripts.size(), established.all().contains("project -s")))
            .as("step 1b: THE ASSERTION, one read and no walk").containsExactly(1, false);

        // 1c. A folder that stands WITHOUT the record (made before records were kept, adopted with content, or a walk
        //     cut off) is walked once, never trusted on its id.
        FakeShell unrecorded = new FakeShell(script -> new HostShell.Result(0, script.contains("mkdir -p")
            ? "hohenheim-volume-kept\n" : ""));
        assertThat(VolumeOperations.forBackend(HostFixtures.xfs(), unrecorded).create(volume))
            .as("step 1c: kept").isFalse();
        assertThat(unrecorded.scripts.stream().filter(script -> script.contains("project -s -p")).count())
            .as("step 1c: THE ASSERTION, walked once").isEqualTo(1L);

        // 1d. A walk that did not finish (a busy drive) is refused in words naming the folder that stands and that no
        //     file in it was removed or written, never "could not be created".
        FakeShell busy = new FakeShell(script -> script.contains("project -s")
            ? new HostShell.Result(1, "the host command timed out")
            : new HostShell.Result(0, "hohenheim-volume-kept\n"));
        assertThatThrownBy(() -> VolumeOperations.forBackend(HostFixtures.xfs(), busy).create(volume))
            .as("step 1d: THE ASSERTION, the walk's own words").isInstanceOf(Violations.class)
            .hasMessageContaining("volume_project_failed");
        // 2. The limit is a hard block limit on the folder's project, on the area's root; none clears it.
        xfs.setQuota(volume, 5L * 1024 * 1024 * 1024);
        assertThat(shell.last()).as("step 2: the limit in bytes on the folder's project")
            .contains("limit -p bhard=5368709120 $id").contains("'/srv/fast'");
        xfs.setQuota(volume, null);
        assertThat(shell.last()).as("step 2: no limit is a zero hard limit").contains("limit -p bhard=0 $id");

        // 3. Its use is the quota report's line for its project, in 1 KiB blocks; no project id is no reading.
        FakeShell reporting = new FakeShell(script -> new HostShell.Result(0,
            "projid=100004\n#100003    10     0       0  00 [------]\n#100004  2048     0 5242880  00 [------]\n"));
        assertThat(VolumeOperations.forBackend(HostFixtures.xfs(), reporting).usage(volume))
            .as("step 3: the report's line of its own project").isEqualTo(2048L * 1024);
        FakeShell projectless = new FakeShell(script -> new HostShell.Result(0, "projid=\n#100003 10 0 0 00\n"));
        assertThat(VolumeOperations.forBackend(HostFixtures.xfs(), projectless).usage(volume))
            .as("step 3: a folder without a project is unmeasured, never 0").isEqualTo(-1L);

        // 4. Held still by a consistent copy in the area's snapshot tree, never inside the folder.
        String copy = xfs.snapshot(volume, "backup");
        assertThat(copy).as("step 4: the copy lands in the area's snapshot tree")
            .startsWith("/srv/fast/" + VolumeOperations.SNAPSHOT_DIRECTORY + "/42/db@backup-");
        assertThat(shell.last()).as("step 4: a copy keeping owners, a reflink where the filesystem has them")
            .contains("cp -a --reflink=auto '" + volume + "'");

        // 4b. A PUT-BACK brings in content that carries no project: its walk record goes before the copy does, and the
        //     folder is walked again and recorded anew, all under the payload cap.
        xfs.revert(volume, copy);
        String back = shell.last();
        assertThat(List.of(back.indexOf("rm -f " + record) < back.indexOf("cp -a --reflink=auto"),
                back.indexOf("cp -a --reflink=auto") < back.indexOf("project -s -p"),
                back.indexOf("project -s -p") < back.indexOf("> " + record),
                shell.caps.get(shell.caps.size() - 1)))
            .as("step 4b: THE ASSERTION, record gone before the copy, walked after it, recorded again")
            .containsExactly(true, true, true, HostShell.PAYLOAD_TIMEOUT_SECONDS);

        // 5. XFS never copies on write: an in-place mark is nothing to set.
        int asked = shell.all().split("\n").length;
        xfs.overwriteInPlace(volume);
        assertThat(shell.all().split("\n").length).as("step 5: no command for the mark").isEqualTo(asked);

        // 6. On a non-root controller every verb asks the helper that carries the kind: an installed one that is older
        //    refuses saying so, and a server with no helper at all refuses saying none is there, never running sudo
        //    by hand.
        FakeShell plain = FakeShell.succeeding().unprivileged();
        VolumeOperations.forBackend(HostFixtures.xfs(), plain).create(volume);
        assertThat(plain.last()).as("step 6: helper " + PrivilegedHelper.XFS_SINCE + " is asked")
            .contains("-ge " + PrivilegedHelper.XFS_SINCE + " ]")
            .contains("volume-create")
            .contains("else { printf '%s\\n' " + HostShell.quote(PrivilegedHelper.TOO_OLD) + " >&2; false; }; fi;"
                + " else { printf '%s\\n' " + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }; fi")
            .doesNotContain("hohenheim_elevate");
        assertThat(List.of(plain.scripts.size(), plain.caps.get(0)))
            .as("step 6: the helper reads the record and walks in its one call, under the payload cap")
            .containsExactly(1, HostShell.PAYLOAD_TIMEOUT_SECONDS);

        // 6b. A helper call that failed while the folder stands says so in the walk's words.
        FakeShell stalled = new FakeShell(script -> script.contains("volume-create")
            ? new HostShell.Result(1, "the host command timed out")
            : new HostShell.Result(0, "hohenheim-volume-present\n")).unprivileged();
        assertThatThrownBy(() -> VolumeOperations.forBackend(HostFixtures.xfs(), stalled).create(volume))
            .as("step 6b: the folder stands, its walk did not finish").isInstanceOf(Violations.class)
            .hasMessageContaining("volume_project_failed");

        // 7. A btrfs folder on an area beside the first asks the same helper version, which confines it there.
        FakeShell area = FakeShell.succeeding().unprivileged();
        VolumeOperations.forBackend(HostFixtures.btrfs(), area, PrivilegedHelper.AREAS_SINCE).create(volume);
        assertThat(area.last()).as("step 7: an area's btrfs folder asks the area helper")
            .contains("-ge " + PrivilegedHelper.AREAS_SINCE + " ]");
    }

    /**
     * How full a host's disk is reads the same on every backend: a df of the deepest existing ancestor of the path, so
     * a host without volume storage (backend None) and a fresh host whose volume root was never created still answer.
     */
    @Test
    void everyBackendMeasuresTheFilesystemHoldingAPath() {

        String path = "/srv/data/volumes";
        for (VolumeBackend backend : VolumeBackendRegistry.REGISTRY) {
            FakeShell shell = new FakeShell(script -> new HostShell.Result(0,
                "     1B-blocks        Avail\n 85899345920 64424509440"));

            // 1. Measuring is no volume operation: it reads the filesystem, so it never refuses by backend.
            DiskSpace space = VolumeOperations.forBackend(backend, shell).space(path);
            assertThat(space).as("step 1: %s answers with the filesystem's size and free bytes", backend)
                .isEqualTo(new DiskSpace(85899345920L, 64424509440L));

            // 2. It asks df about the deepest ancestor that exists, so a volume root created on first use still reads.
            assertThat(shell.last()).as("step 2: %s walks up to an existing ancestor first", backend)
                .contains("while [ ! -e").contains("df -B1 --output=size,avail");
        }

        // 3. A host that cannot answer is unmeasured, never 0.
        FakeShell failing = new FakeShell(script -> new HostShell.Result(1, "df: cannot read"));
        assertThat(VolumeOperations.forBackend(VolumeBackend.NONE, failing).space(path))
            .as("step 3: an unanswered df is no reading").isNull();
    }

    /**
     * THE drift guard: what {@link VolumeBackend#isImplemented} declares is what this
     * factory actually does, member by member, in BOTH directions.
     *
     * AIDEV-NOTE: this is deliberately not a comparison against a list of member names
     * beside the enum -- such a test is circular and catches nothing. It walks
     * {@code values()} and DRIVES each member through the factory: a member that declares
     * itself implemented must perform a real command, and one that does not must refuse by
     * name having touched no host. Declaring ZFS implemented without writing
     * ZfsVolumeOperations fails here; writing them and forgetting the flag fails here too.
     *
     * AIDEV-NOTE: this is also the falsification of the fail-closed claim. A degrading stub
     * (create a plain directory for ZFS, skip the quota for XFS) would pass every other
     * test in this suite and hand a workspace a cap nothing enforces.
     */
    @Test
    void theImplementedFlagIsWhatTheOperationsActuallyDo() {

        String path = "/srv/data/volumes/1/data";
        List<VolumeBackend> implemented = new ArrayList<>();
        List<VolumeBackend> refusing = new ArrayList<>();

        for (VolumeBackend backend : VolumeBackendRegistry.REGISTRY) {
            FakeShell shell = FakeShell.succeeding();
            VolumeOperations operations = VolumeOperations.forBackend(backend, shell);

            if (backend.isImplemented()) {
                // 1. A member that DECLARES itself implemented must actually act: create
                //    runs a command on the host and does not answer with the refusal.
                implemented.add(backend);
                assertThatCode(() -> operations.create(path))
                    .as("step 1: %s declares itself implemented, so create must not answer"
                        + " with the unimplemented refusal", backend)
                    .doesNotThrowAnyException();
                assertThat(shell.all())
                    .as("step 1: %s declares itself implemented, so create must run a"
                        + " command on the host", backend)
                    .isNotEmpty();
                continue;
            }

            // 2. A member that does NOT is refused by name on every single operation --
            //    never a create that quietly makes a plain directory, which is a volume
            //    with no cap that looks exactly like one with a cap.
            refusing.add(backend);
            assertThatThrownBy(() -> operations.create(path))
                .as("step 2: %s: create refuses", backend)
                .isInstanceOf(Violations.class)
                .hasMessageContaining("volume_backend_unimplemented");
            assertThatThrownBy(() -> operations.setQuota(path, 1L))
                .as("step 2: %s: setQuota refuses", backend).isInstanceOf(Violations.class);
            assertThatThrownBy(() -> operations.usage(path))
                .as("step 2: %s: usage refuses", backend).isInstanceOf(Violations.class);
            assertThatThrownBy(() -> operations.snapshot(path, "x"))
                .as("step 2: %s: snapshot refuses", backend).isInstanceOf(Violations.class);
            assertThatThrownBy(() -> operations.deleteSnapshot(path))
                .as("step 2: %s: deleteSnapshot refuses", backend).isInstanceOf(Violations.class);
            assertThatThrownBy(() -> operations.destroy(path))
                .as("step 2: %s: destroy refuses", backend).isInstanceOf(Violations.class);
            assertThatThrownBy(() -> operations.own(path, 200001))
                .as("step 2: %s: own refuses", backend).isInstanceOf(Violations.class);

            assertThat(shell.all())
                .as("step 2: %s: and it never ran a command on the host to find out", backend)
                .isEmpty();
        }

        // 3. Both halves are non-empty, so neither branch above can pass by never running:
        //    an all-refusing enum would make step 1 vacuous, and an all-implemented one
        //    would make step 2 vacuous.
        assertThat(implemented)
            .as("step 3: at least one backend is actually implemented")
            .isNotEmpty();
        assertThat(refusing)
            .as("step 3: and the refusing half is exercised too")
            .isNotEmpty();

        // 4. The capability facts placement narrows on FOLD implementedness in, so the
        //    picker can never offer a host whose first deploy would refuse. This is the
        //    exact lie this test was written for: ZFS declared a quota, placement believed
        //    it, and VolumeOperations refused the deploy.
        for (VolumeBackend backend : refusing) {
            assertThat(backend.supportsQuota())
                .as("step 4: %s is not implemented, so it enforces no quota for us", backend)
                .isFalse();
            assertThat(backend.supportsSnapshot())
                .as("step 4: nor can it snapshot for us", backend)
                .isFalse();
            assertThat(VolumeBackend.quotaCapableTokens())
                .as("step 4: and a picker narrowing on the tokens never offers it", backend)
                .doesNotContain(backend.token());
        }
    }

    /**
     * An archive streams a real shell's tar into its sink: a sink that refuses, and a payload past its cap, are said
     * with their own reason after Subprocess's own line (2026-12-18: a folder backup on Gobelijn said "writing the
     * stdout of sh failed" alone, its cause dropped).
     */
    @Test
    void anArchiveWhoseSinkRefusesSaysTheSinksOwnReason(@TempDir Path folder) throws IOException {
        Files.write(folder.resolve("payload.bin"), new byte[3 * 1024 * 1024]);
        HostShell local = HostShell.local();
        HostShell root = new HostShell() {
            @Override
            public boolean elevated() {
                return true;
            }

            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return local.run(script, timeoutSeconds);
            }

            @Override
            public @NonNull Result runReading(@NonNull String script, @NonNull OutputStream sink, long maxBytes,
                                              long timeoutSeconds) {
                return local.runReading(script, sink, maxBytes, timeoutSeconds);
            }
        };
        VolumeOperations btrfs = VolumeOperations.forBackend(HostFixtures.btrfs(), root);
        AccessContext operator = TenantConduits.operator();

        // 1. A sink that refuses past its first MiB (a storage out of room): the volume, Subprocess's line, then the
        //    sink's own reason.
        OutputStream refusing = new OutputStream() {
            private long written;

            @Override
            public void write(int value) throws IOException {
                this.write(new byte[] {(byte) value}, 0, 1);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                this.written += length;
                if (this.written > 1024 * 1024) {
                    throw new IOException("No space left on device");
                }
            }
        };
        Throwable refused = catchThrowable(() -> btrfs.archive(folder.toString(), refusing, Long.MAX_VALUE));
        assertThat(refused).as("step 1: refused in the volume's words").isInstanceOf(Violations.class)
            .hasMessageContaining("volume_archive_failed");
        assertThat(operator.text(((Violations) refused).all().getFirst().message()))
            .as("step 1: the sink's own reason is said")
            .isEqualTo("The contents of volume '" + folder + "' could not be captured on the "
                + operator.text(HostFixtures.btrfs().label())
                + " backend: writing the stdout of sh failed: No space left on device");

        // 2. A payload past the cap it was given: the cap is said, with its bytes.
        Throwable capped = catchThrowable(() -> btrfs.archive(folder.toString(), OutputStream.nullOutputStream(),
            1024 * 1024));
        assertThat(operator.text(((Violations) capped).all().getFirst().message()))
            .as("step 2: the cap is said")
            .endsWith(": writing the stdout of sh failed: the payload passed its cap of 1048576 bytes");

        // 3. Uncapped into a sink that takes it all, the archive is the whole tar.
        assertThat(btrfs.archive(folder.toString(), OutputStream.nullOutputStream(), Long.MAX_VALUE))
            .as("step 3: the whole tar").isGreaterThan(3L * 1024 * 1024);
    }

    /**
     * The copies of a folder are read where its kind puts them, by a real shell's built-ins: a tree an area never made
     * is none, and a place that could not be read is said with why (2026-12-20: Gobelijn's XFS area, which never held
     * a copy, read "not read" every night and said no more).
     */
    @Test
    void theCopiesOfAFolderAreReadWhereItsKindPutsThem(@TempDir Path area) throws IOException {
        VolumeOperations xfs = VolumeOperations.forBackend(HostFixtures.xfs(), HostShell.local());
        AccessContext operator = TenantConduits.operator();
        String folder = area + "/7/data";
        Files.createDirectories(Path.of(folder));

        // 1. An area that never held a copy has no copy tree at all: established none. Red before: "not read".
        assertThat(xfs.copies(folder)).as("step 1: no tree, no copies").isEmpty();

        // 2. The tree holds the copy tree of another app only: none of this folder.
        Files.createDirectories(area.resolve(".snapshots/8/data@predeploy-2026-12-01T04-40-00Z"));
        assertThat(xfs.copies(folder)).as("step 2: another app's tree, none of this folder").isEmpty();

        // 3. Its own tree: each entry named after the folder, a folder being what its copy makes, a file not; another
        //    folder's entry is not its.
        Path tree = Files.createDirectories(area.resolve(".snapshots/7"));
        Files.createDirectories(tree.resolve("data@predeploy-2026-12-02T04-40-00Z"));
        Files.writeString(tree.resolve("data@predeploy-2026-12-03T04-40-00Z"), "not a copy");
        Files.createDirectories(tree.resolve("logs@predeploy-2026-12-02T04-40-00Z"));
        assertThat(xfs.copies(folder).stream().sorted(Comparator.comparing(VolumeOperations.FoundCopy::path))
                .toList())
            .as("step 3: its two entries, the folder made by a copy")
            .containsExactly(
                new VolumeOperations.FoundCopy(tree + "/data@predeploy-2026-12-02T04-40-00Z",
                    "predeploy-2026-12-02T04-40-00Z", true),
                new VolumeOperations.FoundCopy(tree + "/data@predeploy-2026-12-03T04-40-00Z",
                    "predeploy-2026-12-03T04-40-00Z", false));

        // 4. A place this controller may not look into, and a shell that failed: refused, each with why.
        String label = operator.text(HostFixtures.xfs().label());
        Throwable closed = catchThrowable(() -> VolumeOperations.forBackend(HostFixtures.xfs(),
            new FakeShell(script -> new HostShell.Result(0, ""))).copies(folder));
        Throwable failed = catchThrowable(() -> VolumeOperations.forBackend(HostFixtures.xfs(),
            new FakeShell(script -> new HostShell.Result(1, "the host command timed out"))).copies(folder));
        assertThat(List.of(operator.text(((Violations) closed).all().getFirst().message()),
                operator.text(((Violations) failed).all().getFirst().message())))
            .as("step 4: THE ASSERTION, not read, and why")
            .containsExactly("The copies at " + area + "/.snapshots/7 on its " + label + " storage could not be read:"
                    + " this controller may not look into that place, nor into the folder above it",
                "The copies at " + area + "/.snapshots/7 on its " + label + " storage could not be read:"
                    + " the host command timed out");
    }

    /** @return what a fake rescan prints, the filesystem counted after it where {@code counts} says it ends so */
    private static String rescanned(boolean[] counted, boolean counts) {
        if (counts) {
            counted[0] = true;
        }
        return "started\n";
    }
}
