package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolReadings;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.FolderReach;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Every app given a shared folder with writes changes all of it through the folder's groups, whatever its image does
 * (brief G1), on real kernel code: one throwaway Incus virtual machine on the test server with two sparse block volumes
 * holding Btrfs drives shaped as Gobelijn's (videos in 8002, downloads open to anyone in 8003, audio in 8003), made one
 * pool of drives as they are through the product with the REAL helper; three real Docker apps deployed by Hohenheim
 * on the machine's daemon with the folder's groups as extra groups: a linuxserver.io image (SABnzbd, PUID and PGID
 * 8003, as on Gobelijn), an image whose program is its first process, and one that switches to a user of its own.
 *
 * AIDEV-NOTE: the machine and its volumes are named {@code g1-<random>} and deleted at the end, also when a step
 * fails. The volumes are 20 GiB each and sparse, so the join's 15 GiB minimum free room on a member still takes new
 * files. Writes "as the program" are the image's own s6-setuidgid of its user inside its container, which sets the
 * very groups its program got (step 2 reads both).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class SharedFolderReachLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String FOLDER = "/srv/pool/tardis/shared/tardis";
    private static final String SAB = "lscr.io/linuxserver/sabnzbd";

    private static LiveIncusHost daystrom;
    private static String vm;
    private static HostShell shell;
    private static final List<String> SECONDS = new ArrayList<>();

    @Test
    void everyAppGivenTheFolderWritesAllOfItThroughOneOfItsGroups() throws Exception {
        long started = System.nanoTime();
        daystrom = LiveIncusHost.requirePrimary();
        vm = "g1-" + UUID.randomUUID().toString().substring(0, 8);
        shell = daystrom.guestShell(vm);
        try {
            daystrom.launchMachine(vm, "20GiB", "btrfs-progs sudo acl attr curl ca-certificates docker.io docker-cli"
                + " nftables", "j1", "j2");
            in("(docker pull -q " + SAB + ":latest >/dev/null 2>&1 &); (docker pull -q alpine:3.21 >/dev/null 2>&1 &)",
                30);
            // 1. Two Btrfs drives shaped as Gobelijn's, a folder only its owner may change in videos and a file anyone
            //    may change in downloads; the real installer's helper allows both.
            in("set -e; for n in j1 j2; do d=$(lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$n '$2 == s { print $1 }');"
                + " mkfs.btrfs -q -f /dev/$d; m=/mnt/$n; mkdir -p $m; mount /dev/$d $m; mkdir $m/videos $m/downloads"
                + " $m/audio; chown 8001:8002 $m/videos; chmod 2775 $m/videos; chown 8003:8003 $m/downloads;"
                + " chmod 0777 $m/downloads; chown 8001:8003 $m/audio; chmod 0775 $m/audio; done;"
                + " mkdir /mnt/j1/videos/series; echo ep > /mnt/j1/videos/series/ep.mkv; chown -R 8001:8002"
                + " /mnt/j1/videos/series; chmod 0755 /mnt/j1/videos/series; chmod 0644 /mnt/j1/videos/series/ep.mkv;"
                + " echo o > /mnt/j2/downloads/open.nzb; chmod 0666 /mnt/j2/downloads/open.nzb;"
                + " umount /mnt/j1 /mnt/j2", 120);
            daystrom.installHelper(vm, "--volume-root /srv/hoh-volumes --pool-drive incus_j1 --pool-drive incus_j2");
            lap("machine");
            Runnable controller = daystrom.controllerIn(vm, shell);
            try {
                Db.run(APP.database(), () -> {
                    HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                    try {
                        journey(Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId())));
                    } finally {
                        local.restore();
                    }
                });
            } finally {
                controller.run();
            }
        } finally {
            SECONDS.add("whole " + (System.nanoTime() - started) / 1_000_000_000L + " s");
        }
    }

    private static void journey(@NonNull Row server) {
        // 2. The pool made through the product: one folder, its group 8002 and its inner group 8003; its join hands an
        //    entry's ACL on to the kernel (posix_acl).
        JoinedPoolType.readCandidates(server, shell, DiskPools.Progress.NONE);
        DiskPools pools = new DiskPools();
        pools.make(server, new DiskPools.Request("tardis", List.of("incus_j1", "incus_j2"), List.of(),
            JoinedPoolType.ID.getPath(), Objects.requireNonNull(JoinedPoolReadings.of(server)).token()), shell,
            DiskPools.Progress.NONE);
        Row folder = Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis");
        Set<Integer> groups = FolderReach.groupsOf(folder);
        assertThat(List.of(groups, String.valueOf(FolderReach.takesGroupsByName(folder)),
                in("getfattr --only-values -n user.mergerfs.posix_acl /srv/pool/tardis/.mergerfs 2>/dev/null", 30)))
            .as("step 2: the folder's groups; its join hands named groups on, as the mount itself says")
            .containsExactly(Set.of(8002, 8003), "true", "true");
        lap("pool");

        //    Three apps given it with writes at /data, deployed by Hohenheim with both groups as extra groups.
        HostFixtures.makeLocalPlaceable(2048);
        int sab = app(server, folder, "g1-sab", SAB, "latest", null, 512);
        new InstanceVariables().setPlainValue(sab, "PUID", "8003");
        new InstanceVariables().setPlainValue(sab, "PGID", "8003");
        int first = app(server, folder, "g1-first", "alpine", "3.21",
            "/bin/sh -c \"trap 'exit 0' TERM; while true; do sleep 1; done\"", 64);
        int own = app(server, folder, "g1-own", "alpine", "3.21",
            "/bin/sh -c \"addgroup -g 9100 g1own && adduser -D -u 9100 -G g1own g1own && exec su g1own -c 'exec sleep"
                + " 100000'\"", 64);
        try {
            for (int app : List.of(sab, first, own)) {
                new InstanceService().deploy(app);
            }
            String sabHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, sab);
            assertThat(in("docker inspect -f '{{.HostConfig.GroupAdd}}' " + sabHandle, 30))
                .as("step 2: the workload is given both groups").isEqualTo("[8002 8003]");
            lap("apps");

            // 3. THE ASSERTION, read from each RUNNING program: SABnzbd's first process (s6, root) holds both groups,
            //    its program python3 runs as 8003:8003 with 1000 and 8003, the extra group 8002 dropped by the image;
            //    as that program it changes nothing it does not own in videos. The program that is its first process
            //    holds both; the one that switched to its own user holds none.
            Map<Integer, FolderReach.Reach> before = Poll.value("step 3: SABnzbd's program runs",
                Duration.ofSeconds(90), Duration.ofSeconds(2), () -> {
                    Map<Integer, FolderReach.Reach> read = reaches(folder, false, sab, first, own);
                    FolderReach.Reach program = read.get(sab);
                    return program.program() != null && "python3".equals(program.program().name()) ? read : null;
                });
            assertThat(said(before.get(sab), groups)).as("step 3: THE ASSERTION, the linuxserver.io image drops 8002")
                .startsWith(code(sab) + ": its program runs as python3 as user 8003, group 8003, other groups 1000,"
                    + " 8003, in 8003 of the folder's groups (8002, 8003); it changes what carries 8003, and the rest"
                    + " only where anyone may.");
            assertThat(in("docker exec " + sabHandle + " s6-setuidgid abc id -G", 30))
                .as("step 3: its user's groups inside, as its program got them").isEqualTo("8003 1000");
            assertThat(asProgram(sabHandle, "echo x >> /data/videos/series/ep.mkv", "mkdir /data/videos/series/s2",
                "echo n >> /data/downloads/open.nzb")).as("step 3: as SABnzbd's program, before the repair")
                .isEqualTo("no\nno\nyes");
            assertThat(List.of(before.get(first).verdict(), before.get(own).verdict(), said(before.get(own), groups)))
                .as("step 3: THE ASSERTION, the first process holds both; a program of its own user none")
                .containsExactly(FolderReach.Verdict.ALL, FolderReach.Verdict.NONE, code(own) + ": its program runs as"
                    + " sleep as user 9100, group 9100, other groups 9100, in none of the folder's groups (8002, 8003);"
                    + " it changes only what it owns and what anyone may.");
            lap("read");

            // 4. THE ASSERTION, the closing preview names the app that would lose write (the one in none of the
            //    groups) and no other; the closing repair is refused before it walks, nothing changed on the drives.
            String preview = MicrocopyText.say(AccessRepairs.preview(folder, null, true, List.of()));
            assertThat(preview).as("step 4: THE ASSERTION, the preview names it")
                .contains("A repair closing to everyone else would be refused: these apps would lose write by it, or it"
                    + " is not known whether they would (" + code(own) + ").")
                .doesNotContain(code(sab) + ":").doesNotContain(code(first) + ":")
                .contains("Files and folders it would have name every group of the folder (8002, 8003): ");
            String snapshot = "for m in /srv/pool/.tardis/*; do (cd $m/shared/tardis && getfacl -R -p -n . 2>/dev/null;"
                + " find . -printf '%i %G %m\\n'); done | md5sum";
            String untouched = in(snapshot, 60);
            Throwable held = catchThrowable(() -> AccessRepairs.repair(folder, null, true, List.of(), progress()));
            assertThat(held).as("step 4: refused").isInstanceOf(Violations.class);
            assertThat(List.of(MicrocopyText.say(((Violations) held).all().getFirst().message()), in(snapshot, 60)))
                .as("step 4: THE ASSERTION, held in words, nothing changed").satisfiesExactly(
                    words -> assertThat(String.valueOf(words)).startsWith("Not closed to everyone else, and nothing"
                        + " was changed: these apps would lose write by it, or it is not known whether they would ("
                        + code(own) + ")."),
                    after -> assertThat(after).isEqualTo(untouched));

            // 5. Repaired closing to everyone else, the app of its own user named to close despite: every entry names
            //    both groups, what anyone could change is closed; SABnzbd's program (8003 alone) now changes videos,
            //    makes a series folder whose files a writer of 8002 alone changes, and a stranger only reads.
            long walking = System.nanoTime();
            String repaired = MicrocopyText.say(AccessRepairs.repair(folder, null, true, List.of(code(own)),
                progress()));
            SECONDS.add("repair " + (System.nanoTime() - walking) / 1_000_000L + " ms");
            Row walked = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folder.get(
                SharedFolderModel.ID)));
            assertThat(List.of(AccessRepairs.namesEveryGroup(walked), repaired.contains("Files and folders that now"
                + " name every group of the folder (8002, 8003): ")))
                .as("step 5: THE ASSERTION, every entry named both: " + repaired).containsExactly(true, true);
            assertThat(in("cd " + FOLDER + " && stat -c '%n %a' downloads/open.nzb && getfacl -p -n videos/series"
                + " downloads/open.nzb | grep -E '^(group|default:group):800[23]:'", 30))
                .as("step 5: THE ASSERTION, closed, both groups named").isEqualTo("downloads/open.nzb 664\n"
                    + "group:8003:rwx\ndefault:group:8002:rwx\ndefault:group:8003:rwx\ngroup:8002:rw-");
            assertThat(asProgram(sabHandle, "echo x >> /data/videos/series/ep.mkv", "umask 022; mkdir /data/videos/s2"
                + " && echo e > /data/videos/s2/e1.mkv", "echo n >> /data/downloads/open.nzb"))
                .as("step 5: THE ASSERTION, as SABnzbd's program it changes all of it").isEqualTo("yes\nyes\nyes");
            assertThat(in("docker run --rm --user 8005:8002 -v " + FOLDER + ":/data alpine:3.21 sh -c 'echo r >>"
                + " /data/videos/s2/e1.mkv && mv /data/videos/s2/e1.mkv /data/videos/s2/e2.mkv && echo yes';"
                + " docker run --rm --user 9302:9302 -v " + FOLDER + ":/data alpine:3.21 sh -c 'cat"
                + " /data/videos/s2/e2.mkv >/dev/null && echo reads; { echo s >> /data/videos/s2/e2.mkv; } 2>/dev/null"
                + " || echo refused'", 120))
                .as("step 5: THE ASSERTION, a writer of 8002 alone changes what it made; a stranger only reads")
                .isEqualTo("yes\nreads\nrefused");
            assertThat(said(reaches(folder, true, sab).get(sab), groups))
                .as("step 5: THE ASSERTION, the read says it changes all of it").isEqualTo(code(sab) + ": its program"
                    + " runs as python3 as user 8003, group 8003, other groups 1000, 8003, in 8003 of the folder's"
                    + " groups (8002, 8003); every file and folder names all of them, so it changes all of it.");
            lap("repair");
        } finally {
            for (int app : List.of(sab, first, own)) {
                new InstanceService().destroy(app);
                HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(app));
            }
        }
        // 6. Taken apart: the drives keep their files.
        assertThat(MicrocopyText.say(pools.takeApart(server, "tardis", "tardis", shell))).as("step 6: taken apart")
            .contains("is taken apart");
    }

    /** @return each app's reach of the folder by its id, read from its running program now */
    private static @NonNull Map<Integer, FolderReach.Reach> reaches(@NonNull Row folder, boolean named,
                                                                    int... apps) {
        List<FolderReach.Reach> read = FolderReach.of(folder, named);
        Map<Integer, FolderReach.Reach> byApp = new LinkedHashMap<>();
        for (int app : apps) {
            byApp.put(app, read.stream().filter(reach -> reach.app().equals(code(app))).findFirst().orElseThrow());
        }
        return byApp;
    }

    /** @return a Docker app of the controller's own server writing in {@code folder} at /data, not deployed yet */
    private static int app(@NonNull Row server, @NonNull Row folder, @NonNull String name, @NonNull String image,
                           @NonNull String tag, String command, int memoryMb) {
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", image, "tag", tag, "memory_limit_mb",
            memoryMb));
        if (command != null) {
            settings.put("command", command);
        }
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, server.get(HostModel.ID));
        Models.get(InstanceModel.class).save(row);
        Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
        use.set(SharedFolderUseModel.FOLDER_ID, folder.get(SharedFolderModel.ID));
        use.set(SharedFolderUseModel.INSTANCE_ID, row.get(InstanceModel.ID));
        use.set(SharedFolderUseModel.CONTAINER_PATH, "/data");
        use.set(SharedFolderUseModel.WRITES, true);
        Models.get(SharedFolderUseModel.class).save(use);
        return row.get(InstanceModel.ID);
    }

    /** @return the app's code, as the folder's read names it */
    private static @NonNull String code(int app) {
        return Objects.requireNonNull(OwnedInstances.codesOf(OwnedInstances.knownAsAll(List.of(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(app))))).getFirst());
    }

    private static @NonNull String said(FolderReach.@NonNull Reach reach, @NonNull Set<Integer> groups) {
        return MicrocopyText.say(FolderReach.words(reach, groups, true));
    }

    /**
     * @return per command, run in the container as its image's own user through the image's s6-setuidgid (the groups
     *         its program got), "yes" where it worked and "no" where it did not, a line each
     */
    private static @NonNull String asProgram(@NonNull String handle, @NonNull String... commands) {
        StringBuilder each = new StringBuilder();
        for (String command : commands) {
            each.append(each.isEmpty() ? "" : "; ").append("s6-setuidgid abc sh -c ").append(HostShell.quote(command))
                .append(" >/dev/null 2>&1 && echo yes || echo no");
        }
        return in("sleep 2; docker exec " + handle + " sh -c " + HostShell.quote(each.toString()), 60);
    }

    private static AccessRepairs.@NonNull Progress progress() {
        return new AccessRepairs.Progress() {
            @Override
            public void walked(AccessRepairs.@NonNull Tally tally) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        };
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("G1 SECONDS " + vm + ": " + String.join(", ", SECONDS));
            System.out.println("G1 LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-j1", vm + "-j2"));
        }
    }

    private static void lap(@NonNull String what) {
        SECONDS.add(what + " at " + (System.nanoTime() / 1_000_000_000L));
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
