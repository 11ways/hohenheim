package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.AccessWalk;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.FOLDER;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.said;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.uuidOf;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A shared folder's access on a pool of drives as they are, on real kernel code ({@link JoinedPoolMachine}: the pool
 * tardis made of three real Btrfs drives shaped as Gobelijn's, its writers running): Repair access walks each drive on
 * its own (preview, repair, a second repair that changes nothing, writers that then change what another made, what
 * anyone may change closed to others), what every way in makes takes the folder's access there and on a plain Btrfs
 * folder, the folder puts right by itself what no setting covers, the plain folder's repair closes to others too, and
 * what the repair wrote stays on the drives once the pool is taken apart.
 *
 * AIDEV-NOTE: steps 4b to 4e of JoinedPoolLiveTest until 2026-12-16 (it no longer fit a test call). Its subject is the
 * access of the folder on the pool's drives; the access of apps given a folder is SharedFolderReachLiveTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class JoinedPoolAccessLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static JoinedPoolMachine machine;

    @Test
    void aSharedFoldersAccessIsRepairedKeptAndTakenOnEveryDriveOfAPool() throws Exception {
        machine = JoinedPoolMachine.on("ACCESS");
        machine.build("docker.io docker-cli incus dnsmasq-base nftables samba smbclient", true);
        machine.asController(APP, JoinedPoolAccessLiveTest::journey);
    }

    private static void journey(@NonNull Row server) {
        DiskPools.Made made = machine.makeTardis(server);
        Row folder = Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis");
        String a1 = "/srv/pool/.tardis/" + uuidOf(made.pool(), "incus_a1");
        StorageAreas.Area area = JoinedPoolMachine.area(server);
        machine.startWriters(server);
        machine.lap("make and writers");

        // 1. (RA1) Repair access on real drives, shaped as Gobelijn's: a top folder of another group (backups,
        //     1000:1000), a root-owned 0755 folder in audio with a root file, a file moved by rename from downloads
        //     into videos (keeping 8003), a link pointing outside the folder, and 50,000 files on a1 to time it. An
        //     application-shaped writer (its own number, the folder's groups as extra groups, umask 022) is refused
        //     in the root-owned folder before the repair.
        String a1Folder = a1 + "/shared/tardis";
        // backups is made as Gobelijn's is (1000:1000 0755, no default ACL, no setgid bit), not as the folder's
        // default ACL and setgid bit would make it.
        in("cd " + FOLDER + " && mkdir backups && setfacl -b backups && chmod g-s backups && chmod 0755 backups"
            + " && chown 1000:1000 backups && echo b > backups/b && chmod 0644 backups/b"
            + " && chown 1000:1000 backups/b && mkdir audio/music && chmod 0755 audio/music"
            + " && echo x > audio/music/a.flac"
            + " && echo m > downloads/moved.nfo && chgrp 8003 downloads/moved.nfo && mv downloads/moved.nfo"
            + " videos/moved.nfo && ln -s /etc/shadow audio/music/link && mkdir -p " + a1Folder + "/audio/bulk && cd "
            + a1Folder + "/audio/bulk && for d in $(seq 1 100); do mkdir d$d && (cd d$d && seq 1 500 | xargs touch);"
            + " done", 300);
        String writer = "docker run --rm --user 8004:8004 --group-add 8002 --group-add 8003 -v " + FOLDER
            + ":/data alpine:3.21 sh -c ";
        assertThat(machine.shell().run(writer + "'umask 022; touch /data/audio/music/before.flac' 2>&1", 120).text())
            .as("step 1: a writer refused in the root-owned folder before the repair").contains("Permission denied");
        //     (R1) What anyone may change, as Gobelijn's old chmod 777 left it, in downloads (0777 on every drive): a
        //     file (0666), a program (0777), a file whose group lacks write and is none of the folder's, a set-id file,
        //     a link and a folder anyone may change holding such a file. A user of no group of the folder reads,
        //     changes, makes and deletes there before the repair.
        String open = "downloads/open.f downloads/open.x downloads/nogw.f downloads/setid.x downloads/open.d"
            + " downloads/open.d/in.f";
        in("cd " + FOLDER + "/downloads && echo o > open.f && chmod 0666 open.f && echo x > open.x && chmod 0777"
            + " open.x && echo g > nogw.f && chgrp 1000 nogw.f && chmod 0646 nogw.f && echo s > setid.x && chmod 4777"
            + " setid.x && ln -s open.f link.f && mkdir open.d && chmod 00777 open.d && echo i > open.d/in.f"
            + " && chmod 0666 open.d/in.f", 60);
        assertThat(tries("9302:9302", FOLDER, "downloads", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm outsider.f", "echo w >> open.d/in.f")).as("step 1: before, anyone changes, makes and deletes there")
            .isEqualTo("yes\nyes\nyes\nyes\nyes");
        String openStats = "sleep 2; cd " + FOLDER + " && stat -c '%n %u:%g %a' downloads " + open;
        assertThat(in(openStats, 30)).as("step 1: what anyone may change, before").isEqualTo(
            "downloads 8003:8003 777\ndownloads/open.f 0:0 666\ndownloads/open.x 0:0 777\ndownloads/nogw.f 0:1000"
            + " 646\ndownloads/setid.x 0:0 4777\ndownloads/open.d 0:0 777\ndownloads/open.d/in.f 0:0 666");
        String stats = "sleep 2; cd " + FOLDER + " && stat -c '%n %u:%g %a' audio audio/music audio/music/a.flac"
            + " videos/moved.nfo downloads/docker.mkv backups backups/b /etc/shadow";
        assertThat(in(stats, 30)).as("step 1: before").isEqualTo("audio 8001:8003 775\naudio/music 0:0 755\n"
            + "audio/music/a.flac 0:0 644\nvideos/moved.nfo 0:8003 644\ndownloads/docker.mkv 8004:8003 644\n"
            + "backups 1000:1000 755\nbackups/b 1000:1000 644\n/etc/shadow 0:42 640");
        // Each drive's entries by inode, link names apart: what changed is counted once per file, as the walk does.
        String snapshot = "for m in /srv/pool/.tardis/*; do (cd $m/shared/tardis && find . -path ./backups -prune -o"
            + " ! -type l -printf \"${m##*/} %i %G %m\\n\"); done | sort -u";
        in(snapshot + " > /root/ra1-before", 120);
        //     The preview (closing to others, the default) counts and changes nothing: every drive's groups and rights
        //     read back the same.
        Row tardis = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folder.get(
            SharedFolderModel.ID)));
        String previewed = said(AccessRepairs.preview(tardis, null, true, List.of()));
        assertThat(in(snapshot + " | cmp - /root/ra1-before && echo same", 120)).as("step 1: the preview changed"
            + " nothing").isEqualTo("same");
        //     The repair: per top folder its own group, backups left alone and named, owners kept, the link's target
        //     untouched, what anyone may change closed to others; its counts are exactly what changed on the drives,
        //     and they are the preview's.
        long walking = System.nanoTime();
        String repaired = said(AccessRepairs.repair(tardis, null, true, List.of(), new AccessRepairs.Progress() {
            @Override
            public void walked(AccessRepairs.@NonNull Tally tally) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        }));
        long walkMs = (System.nanoTime() - walking) / 1_000_000L;
        AccessRepairs.Tally tally = Objects.requireNonNull(AccessRepairs.lastOf(Objects.requireNonNull(
            Models.get(SharedFolderModel.class).findById(folder.get(SharedFolderModel.ID)))));
        machine.note("repair access: " + tally.walked() + " entries in " + walkMs + " ms, "
            + (tally.walked() * 1000L / Math.max(1L, walkMs)) + " entries/s, " + tally.entries() + " changed");
        assertThat(in(stats, 30)).as("step 1: THE ASSERTION, after").isEqualTo("audio 8001:8003 2775\n"
            + "audio/music 0:8003 2775\naudio/music/a.flac 0:8003 664\nvideos/moved.nfo 0:8002 664\n"
            + "downloads/docker.mkv 8004:8003 664\nbackups 1000:1000 755\nbackups/b 1000:1000 644\n"
            + "/etc/shadow 0:42 640");
        in(snapshot + " > /root/ra1-after", 120);
        assertThat(tally.groups() + " " + tally.modes() + " " + tally.closed())
            .as("step 1: THE ASSERTION, its counts are what changed").isEqualTo(changed("/root/ra1-before",
                "/root/ra1-after"));
        assertThat(tally.walked()).as("step 1: the 50,000 files walked").isGreaterThan(50_000L);
        assertThat(repaired).as("step 1: its words").contains("Access of tardis repaired, walked: ")
            .contains("backups keeps its own group 1000: no app of this folder reaches it.")
            .contains("Each of its 3 drives was walked on its own.")
            .contains("Files and folders anyone could change, now closed to everyone outside their group, who still"
                + " read them: " + tally.closed() + ".")
            .contains("Left as they are: files and folders anyone may change (1),");
        String counts = repaired.substring(repaired.indexOf("changed: ") + "changed: ".length(),
            repaired.indexOf(").") + 2);
        assertThat(previewed).as("step 1: the preview said the same counts (" + counts + ")")
            .contains("it would change " + counts).contains("Files and folders anyone may change that it would close"
                + " to everyone outside their group, who still read them: " + tally.closed() + ".")
            .contains("Nothing was changed.");
        //     (R1) Closed once the group's rights were right: the set-id file and the folder of another group left;
        //     a user of no group of the folder still reads but no longer changes, makes or deletes; a second member
        //     of the group still does all three.
        assertThat(in(openStats, 30)).as("step 1: THE ASSERTION, closed to others with the group's rights")
            .isEqualTo("downloads 8003:8003 2775\ndownloads/open.f 0:8003 664\ndownloads/open.x 0:8003 775\n"
                + "downloads/nogw.f 0:8003 664\ndownloads/setid.x 0:0 4777\ndownloads/open.d 0:8003 2775\n"
                + "downloads/open.d/in.f 0:8003 664");
        assertThat(tries("9302:9302", FOLDER, "downloads", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm open.x", "echo w >> open.d/in.f")).as("step 1: THE ASSERTION, no group of the folder: reads only")
            .isEqualTo("yes\nno\nno\nno\nno");
        assertThat(tries("8005:8005 --group-add 8003", FOLDER, "downloads", "echo m >> open.f",
            "echo m >> open.d/in.f", "touch member.f", "rm member.f open.x"))
            .as("step 1: THE ASSERTION, a second member of the group changes, makes and deletes").isEqualTo(
                "yes\nyes\nyes\nyes");
        //     A second repair changes nothing.
        String again = said(AccessRepairs.repair(Objects.requireNonNull(Models.get(SharedFolderModel.class)
            .findById(folder.get(SharedFolderModel.ID))), null, true, List.of(), new AccessRepairs.Progress() {
                @Override
                public void walked(AccessRepairs.@NonNull Tally seen) {
                }

                @Override
                public boolean stopRequested() {
                    return false;
                }
            }));
        assertThat(again).as("step 1: THE ASSERTION, a second repair changes nothing")
            .contains("changed: 0 (their group: 0, the group's rights: 0, the group's rights on what is made in a"
                + " folder: 0).");
        //     The writer creates, renames and deletes in audio and in the once root-owned folder; a second writer
        //     edits the first one's file.
        in(writer + "'umask 022; echo a > /data/audio/new.flac && mv /data/audio/new.flac /data/audio/kept.flac"
            + " && echo n > /data/audio/music/n.flac && mv /data/audio/music/n.flac /data/audio/music/m.flac"
            + " && rm /data/audio/music/a.flac'", 120);
        in("docker run --rm --user 8005:8005 --group-add 8002 --group-add 8003 -v " + FOLDER + ":/data alpine:3.21"
            + " sh -c 'umask 022; echo more >> /data/audio/kept.flac && echo more >> /data/audio/music/m.flac'", 120);
        assertThat(in("sleep 2; cd " + FOLDER + " && stat -c '%n %u:%g %a' audio/kept.flac audio/music/m.flac"
            + " && cat audio/kept.flac audio/music/m.flac && ls audio/music", 30))
            .as("step 1: THE ASSERTION, both writers changed what the other made, in the folder's group")
            .isEqualTo("audio/kept.flac 8004:8003 664\naudio/music/m.flac 8004:8003 664\na\nmore\nn\nmore\n"
                + "link\nm.flac");
        in("rm -rf " + a1Folder + "/audio/bulk /root/ra1-before /root/ra1-after && cd " + FOLDER + "/downloads"
            + " && rm -rf open.f nogw.f setid.x link.f open.d", 120);
        machine.lap("repair access");

        // 2. (NA1) What is made in a shared folder takes its access whoever makes it, on a plain Btrfs folder (the
        //     helper's volume root made a Btrfs filesystem for the step, the folder given its group 8010 by the
        //     helper's volume-share, as an area's folder is) and in audio through
        //     the join after step 1's repair: a writer with umask 077, root (umask 022), an app-shaped writer (its own
        //     number, the folder's groups as extra groups, umask 022), an SMB client (Samba with the share settings
        //     files-serve writes) and an SFTP upload (the helper's volume-files, as the file manager's tree writes)
        //     each make a file and a folder; a second writer of the groups then changes and deletes every one.
        Instant beforeStep2 = Now.instant();
        String plain = "/srv/hoh-volumes/shared/plain";
        in("! mountpoint -q /srv/hoh-volumes && truncate -s 1G /var/tmp/na1-plain.img && mkfs.btrfs -q -f"
            + " /var/tmp/na1-plain.img && mkdir -p /srv/hoh-volumes && mount -o loop /var/tmp/na1-plain.img"
            + " /srv/hoh-volumes && mkdir -p " + plain, 60);
        VolumeOperations plainOps = VolumeOperations.forBackend(HostFixtures.btrfs(), machine.shell());
        plainOps.share(plain, 8010);
        VolumeOperations poolOps = StorageAreas.operations(server, area);
        String smbShare = String.join("\n", "\tread only = no", "\tvalid users = na1smb", "\tcreate mask = 0664",
            "\tforce create mode = 0664", "\tdirectory mask = 2775", "\tforce directory mode = 2775",
            "\tinherit acls = no", "\tmap archive = no", "\toplocks = no", "\tlevel2 oplocks = no");
        in("for g in 8002 8003 8010; do getent group $g >/dev/null || groupadd -g $g hohenheim-$g; done"
            + " && useradd -M -s /usr/sbin/nologin -G hohenheim-8002,hohenheim-8003,hohenheim-8010 na1smb"
            + " && printf 'pw\\npw\\n' | smbpasswd -s -a na1smb >/dev/null && cat > /etc/samba/smb.conf <<'EOF'\n"
            + "[global]\n\tserver min protocol = SMB3_00\n[plain]\n\tpath = " + plain + "\n" + smbShare
            + "\n[tardis]\n\tpath = " + FOLDER + "\n" + smbShare + "\nEOF\nsystemctl restart smbd", 120);
        Map<String, String> places = new LinkedHashMap<>();
        places.put(plain, "8010");
        places.put(FOLDER + "/audio", "8002,8003");
        String entries = "u077.f u077.d root.f root.d app.f app.d smb.f smb.d sftp.f sftp.d";
        StringBuilder madeStep2 = new StringBuilder();
        for (Map.Entry<String, String> place : places.entrySet()) {
            String dir = place.getKey();
            String groups = place.getValue();
            String share = dir.equals(plain) ? "plain" : "tardis";
            in("setpriv --reuid=9301 --regid=9301 --groups=" + groups + " -- sh -c 'umask 077; echo a > " + dir
                + "/u077.f && mkdir " + dir + "/u077.d' && (umask 022; echo r > " + dir + "/root.f && mkdir " + dir
                + "/root.d) && docker run --rm --user 8004:8004 --group-add " + groups.replace(",", " --group-add ")
                + " -v " + dir + ":/data alpine:3.21 sh -c 'umask 022; echo d > /data/app.f && mkdir /data/app.d'"
                + " && smbclient //127.0.0.1/" + share + " -U na1smb%pw -c '" + (share.equals("plain") ? ""
                : "cd audio; ") + "put /etc/hostname smb.f; mkdir smb.d' >/dev/null", 180);
            String handle = dir.equals(plain) ? plain : FOLDER;
            String inside = dir.equals(plain) ? "" : "/audio";
            // The upload's bytes reach the arm on stdin, as FolderFileTree's payload shell hands them; this test's
            // shell streams none, so they are piped in the machine into the very call FolderFileTree makes.
            in("printf 's\\n' | { " + PrivilegedHelper.throughHelper(machine.shell(), PrivilegedHelper.Verb.VOLUME_FILES,
                handle, "write", inside + "/sftp.f", "0664") + "\n}", 60);
            InstanceFileSupport files = (dir.equals(plain) ? plainOps : poolOps).folderFiles();
            try {
                files.makeDirectory(handle, inside + "/sftp.d", Map.of());
            } catch (IOException refused) {
                throw new AssertionError("step 2: the SFTP folder in " + dir + " was refused", refused);
            }
            madeStep2.append(in("sleep 2; cd " + dir + " && stat -c '%n %G %a' " + entries
                + " | sed 's/hohenheim-//'", 30)).append('\n');
        }
        String audioGroup = "8003";
        StringBuilder expectedStep2 = new StringBuilder();
        for (String dir : places.keySet()) {
            String group = dir.equals(plain) ? "8010" : audioGroup;
            for (String name : entries.split(" ")) {
                expectedStep2.append(name).append(' ').append(group).append(' ')
                    .append(name.endsWith(".d") ? "2775" : "664").append('\n');
            }
        }
        assertThat(madeStep2.toString()).as("step 2: THE ASSERTION, every way in made its file group-writable and its"
            + " folder group-writable with the group bit, in the folder's group").isEqualTo(expectedStep2.toString());
        //     An unprivileged system container's writer (its numbers mapped, the folder's groups straight) too.
        in("incus exec p2-ct --user 1500 --group 8003 -- sh -c 'umask 077; echo c > /data/audio/ct.f && mkdir"
            + " /data/audio/ct.d'", 60);
        assertThat(in("sleep 2; cd " + FOLDER + "/audio && stat -c '%n %g %a' ct.f ct.d", 30))
            .as("step 2: THE ASSERTION, and an unprivileged system container's").isEqualTo("ct.f 8003 664\n"
                + "ct.d 8003 2775");
        for (Map.Entry<String, String> place : places.entrySet()) {
            String dir = place.getKey();
            in("docker run --rm --user 8005:8005 --group-add " + place.getValue().replace(",", " --group-add ")
                + " -v " + dir + ":/data alpine:3.21 sh -c 'umask 022; cd /data && for f in *.f; do echo more >> $f"
                + " && touch $f.seen; done && rm -f *.f && rmdir *.d'", 120);
            assertThat(in("cd " + dir + " && ls -A | grep -E '[.](f|d|seen)$' | sort | tr '\\n' ' '", 30))
                .as("step 2: THE ASSERTION, a second writer changed and deleted everything made in " + dir)
                .isEqualTo(dir.equals(plain) ? "app.f.seen root.f.seen sftp.f.seen smb.f.seen u077.f.seen"
                    : "app.f.seen ct.f.seen root.f.seen sftp.f.seen smb.f.seen u077.f.seen");
            in("rm -f " + dir + "/*.seen", 30);
        }
        machine.lap("made inherits");

        // 3. (NA1) What no setting covers: a writer that sets its own rights after writing (0600 and, R1, 0666) and a
        //     file moved by rename from downloads into videos (it keeps downloads' group 8003). Wrong at first; right
        //     after the folder keeps its own access (the hourly walk, judging only what changed since step 2 began),
        //     the pool's closing what anyone may change as its last repair (step 1) did, the plain folder's walk not.
        String wrongWriter = "docker run --rm --user 8004:8004 --group-add 8002 --group-add 8003 --group-add 8010 ";
        in(wrongWriter + "-v " + plain + ":/data alpine:3.21 sh -c 'echo x > /data/mine.f && chmod 0600"
            + " /data/mine.f && echo o > /data/open.f && chmod 0666 /data/open.f' && " + wrongWriter + "-v "
            + FOLDER + ":/data alpine:3.21 sh -c 'echo x > /data/audio/mine.f && chmod 0600 /data/audio/mine.f"
            + " && echo o > /data/audio/open.f && chmod 0666 /data/audio/open.f && echo m > /data/downloads/moved.mkv"
            + " && mv /data/downloads/moved.mkv /data/videos/moved.mkv'", 120);
        String wrong = "sleep 2; stat -c '%n %g %a' " + plain + "/mine.f " + plain + "/open.f " + FOLDER
            + "/audio/mine.f " + FOLDER + "/audio/open.f " + FOLDER + "/videos/moved.mkv";
        assertThat(in(wrong, 30)).as("step 3: wrong at first").isEqualTo(plain + "/mine.f 8010 600\n" + plain
            + "/open.f 8010 666\n" + FOLDER + "/audio/mine.f 8003 600\n" + FOLDER + "/audio/open.f 8003 666\n"
            + FOLDER + "/videos/moved.mkv 8003 664");
        //     The plain folder's walk is the helper's own (its operations, from step 2's start on); the pool's folder
        //     keeps itself through AccessRepairs.keep, as the hourly task runs it.
        long keeping = System.nanoTime();
        AccessWalk plainWalk = plainOps.walkAccess(plain, true, false, null, null, AccessWalk.CALL_ENTRIES,
            AccessWalk.CALL_SECONDS, beforeStep2);
        long plainMs = (System.nanoTime() - keeping) / 1_000_000L;
        keeping = System.nanoTime();
        AccessRepairs.Kept poolKept = AccessRepairs.keep(Objects.requireNonNull(Models.get(SharedFolderModel.class)
            .findById(folder.get(SharedFolderModel.ID))));
        long poolMs = (System.nanoTime() - keeping) / 1_000_000L;
        machine.note("keeping: plain " + plainWalk.walked() + " entries in " + plainMs + " ms, " + plainWalk.entries()
            + " put right; pool " + poolMs + " ms, " + poolKept.right() + " put right");
        assertThat(List.of(plainWalk.done(), plainWalk.entries(), plainWalk.world(), poolKept.said() == null,
                poolKept.cursor() == null))
            .as("step 3: both walks ended, the plain one putting right its one file and leaving the one anyone may"
                + " change: " + plainWalk.refusal() + " " + poolKept.said()).containsExactly(true, 1L, 1L, true, true);
        assertThat(in(wrong, 30)).as("step 3: THE ASSERTION, right after the folder's own keeping")
            .isEqualTo(plain + "/mine.f 8010 660\n" + plain + "/open.f 8010 666\n" + FOLDER + "/audio/mine.f 8003"
                + " 660\n" + FOLDER + "/audio/open.f 8003 664\n" + FOLDER + "/videos/moved.mkv 8002 664");
        assertThat(poolKept.right()).as("step 3: the pool's folder put right at least its three")
            .isGreaterThanOrEqualTo(3L);
        in("docker run --rm --user 8005:8005 --group-add 8002 --group-add 8003 -v " + FOLDER + ":/data"
            + " alpine:3.21 sh -c 'echo more >> /data/audio/mine.f && echo more >> /data/videos/moved.mkv && rm"
            + " /data/audio/mine.f /data/audio/open.f /data/videos/moved.mkv'", 120);
        machine.lap("keeps itself");

        // 4. (R1) Repair access closing to others on the plain Btrfs folder, as on the pool in step 1, through the
        //     helper's own walk: a folder anyone may change (0777) holding a file (0666), a program (0777), a file
        //     whose group lacks write and is none of the folder's, a set-id file and a link, beside step 3's file anyone
        //     may change. The preview's counts are what the repair changed; a user of no group of the folder no
        //     longer changes, makes or deletes; a member of its group still does.
        //     The folder's own setgid bit gives each file its group; the folder loses that bit last, as a chmod 777
        //     by hand does.
        in("cd " + plain + " && mkdir open.d && cd open.d && echo o > open.f && chmod 0666 open.f && echo x > open.x"
            + " && chmod 0777 open.x && echo g > nogw.f && chgrp 1000 nogw.f && chmod 0646 nogw.f && echo s > setid.x"
            + " && chmod 4777 setid.x && ln -s open.f link.f && cd .. && chmod 00777 open.d", 60);
        String plainStats = "cd " + plain + " && stat -c '%n %u:%g %a' open.f open.d open.d/open.f open.d/open.x"
            + " open.d/nogw.f open.d/setid.x";
        assertThat(in(plainStats, 30)).as("step 4: before").isEqualTo("open.f 8004:8010 666\nopen.d 0:8010 777\n"
            + "open.d/open.f 0:8010 666\nopen.d/open.x 0:8010 777\nopen.d/nogw.f 0:1000 646\nopen.d/setid.x 0:8010"
            + " 4777");
        assertThat(tries("9302:9302", plain, "open.d", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm outsider.f")).as("step 4: before, anyone changes, makes and deletes").isEqualTo("yes\nyes\nyes\nyes");
        String plainSnapshot = "cd " + plain + " && find . ! -type l -printf '- %i %G %m\\n' | sort";
        in(plainSnapshot + " > /root/r1-plain-before", 30);
        AccessWalk plainPreview = plainOps.walkAccess(plain, false, true, null, null, AccessWalk.CALL_ENTRIES,
            AccessWalk.CALL_SECONDS, null);
        assertThat(in(plainSnapshot + " | cmp - /root/r1-plain-before && echo same", 30))
            .as("step 4: the preview changed nothing").isEqualTo("same");
        AccessWalk plainRepair = plainOps.walkAccess(plain, true, true, null, null, AccessWalk.CALL_ENTRIES,
            AccessWalk.CALL_SECONDS, null);
        in(plainSnapshot + " > /root/r1-plain-after", 30);
        String plainChanged = changed("/root/r1-plain-before", "/root/r1-plain-after");
        assertThat(List.of(plainPreview.done(), plainRepair.done(), plainPreview.groups() + " " + plainPreview.modes()
                + " " + plainPreview.closed(), plainRepair.groups() + " " + plainRepair.modes() + " "
                + plainRepair.closed(), plainRepair.closed() + " " + plainRepair.world()))
            .as("step 4: THE ASSERTION, the preview counted what the repair changed: five closed, the set-id file"
                + " left: " + plainRepair.refusal()).containsExactly(true, true, plainChanged, plainChanged, "5 1");
        assertThat(in(plainStats, 30)).as("step 4: THE ASSERTION, closed to others with the group's rights")
            .isEqualTo("open.f 8004:8010 664\nopen.d 0:8010 2775\nopen.d/open.f 0:8010 664\nopen.d/open.x 0:8010"
                + " 775\nopen.d/nogw.f 0:8010 664\nopen.d/setid.x 0:8010 4777");
        assertThat(tries("9302:9302", plain, "open.d", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm open.x")).as("step 4: THE ASSERTION, no group of the folder: reads only").isEqualTo("yes\nno\nno\nno");
        assertThat(tries("8005:8005 --group-add 8010", plain, "open.d", "echo m >> open.f", "touch member.f",
            "rm member.f open.x")).as("step 4: THE ASSERTION, a member of the group changes, makes and deletes")
            .isEqualTo("yes\nyes\nyes");
        in("rm -rf " + plain + "/open.d " + plain + "/open.f " + plain + "/mine.f /root/r1-plain-before"
            + " /root/r1-plain-after && rmdir " + plain, 60);
        // Gone, the plain folder gives its group back to the machine's ledger, as a deleted folder's does; then the
        //     volume root is the machine's own directory again.
        plainOps.releaseGroup(plain);
        in("umount /srv/hoh-volumes && rm /var/tmp/na1-plain.img && rmdir /srv/hoh-volumes", 60);
        machine.lap("plain folder closed");

        // 5. Taken apart once the writers stopped: every drive keeps its folders as step 1's repair left them
        //    (downloads gained its setgid bit and lost anyone's write).
        in("docker rm -f p2-writer >/dev/null && incus stop p2-ct", 120);
        List<String> uuids = new ArrayList<>();
        for (String drive : List.of("incus_a1", "incus_a2", "incus_a3")) {
            uuids.add(uuidOf(made.pool(), drive));
        }
        assertThat(said(new DiskPools().takeApart(server, "tardis", "tardis", machine.shell())))
            .as("step 5: taken apart").contains("is taken apart");
        assertThat(machine.keptOnDrives(uuids)).as("step 5: THE ASSERTION, every drive keeps its folders as the"
            + " repair left them").isEqualTo("videos 8001:8002 2775\ndownloads 8003:8003 2775\n".repeat(3));
        machine.lap("taken apart");
    }

    /** @return "groups rights closed": the entries whose group, group's rights or anyone's write changed between two
     *          listings of "place inode group mode" lines, as the walk counts them */
    private static @NonNull String changed(@NonNull String before, @NonNull String after) {
        return in("awk 'NR == FNR { g[$1 \" \" $2] = $3; m[$1 \" \" $2] = $4; next } ($1 \" \" $2) in g {"
            + " k = $1 \" \" $2; o = m[k]; n = $4; if (g[k] != $3) G++;"
            + " if (substr(o, 1, length(o) - 1) != substr(n, 1, length(n) - 1)) M++;"
            + " if (substr(o, length(o)) ~ /[2367]/ && substr(n, length(n)) !~ /[2367]/) C++ }"
            + " END { print G + 0, M + 0, C + 0 }' " + before + " " + after, 120);
    }

    /**
     * @return per command, run in {@code dir} of {@code folder} in a container as {@code as} (its numbers and extra
     *         groups), "yes" where it worked and "no" where it did not, a line each
     */
    private static @NonNull String tries(@NonNull String as, @NonNull String folder, @NonNull String dir,
                                         @NonNull String... commands) {
        StringBuilder each = new StringBuilder();
        for (String command : commands) {
            each.append(" \"").append(command).append('"');
        }
        return in("sleep 2; docker run --rm --user " + as + " -v " + folder + ":/data alpine:3.21 sh -c 'cd /data/"
            + dir + "; for t in" + each + "; do eval \"$t\" >/dev/null 2>&1 && echo yes || echo no; done'", 120);
    }

    @AfterAll
    static void tearDown() {
        if (machine != null) {
            machine.close();
        }
    }

    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return machine.in(script, timeoutSeconds);
    }
}
