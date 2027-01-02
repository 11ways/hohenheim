package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NfsOpeningModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.host.FolderServing;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.ApiKeyModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server serving its shared folders to computers on real kernel code: one throwaway Incus virtual machine on the test
 * server as the server, the REAL helper installed into it by install-host.sh and Samba brought by its programs-install
 * arm, a second virtual machine on the same network as a computer that mounts over SMB 3, and a container on that
 * network outside the door's range; the states are written through the production seam (FolderServing over the
 * machine's shell) and the door through the production applier, its nft run in the machine. By NFS (steps N1 to N5, a
 * walk of its own on machines of its own, as the two together take longer than one call may) what a computer makes is
 * the folder's group's to change whoever it works as, and an opening closed ends what it holds.
 *
 * AIDEV-NOTE: the machines, their network and the test server's forward rules for that network are named
 * {@code s3c-<random>} (with the server's two drives) and removed at the end, also when a step fails. The door's
 * range is the lower half of the network (10.231.0.0/25): the computer at .10 is inside it, the container at .200
 * outside, on the same bridge, so the door alone decides (the test server's own forwarding has no say). Steps 1 to 6
 * build the states by hand; from step 7 Hohenheim computes them from its records (a grant, a minted file password, a
 * pool of drives as they are made by Hohenheim) through the machine's records, shaped as Gobelijn's: the pool and the
 * folder on its Docker record, its local network on its Incus record; both records' shells are the machine's.
 * Walked by hand first (2026-12-15):
 * an import with the time of the last change 0 is refused as a password to change first, so the helper writes now.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and two virtual machines; runs only when asked for by class
class FolderServingLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String ROOT = "/srv/hoh-volumes";

    /** The server machine's two drives of step 10's pool, by their device name in it. */
    private static final List<String> DRIVES = List.of("p1", "p2");

    private static LiveIncusHost daystrom;
    private static String prefix;
    private static String server;
    private static final List<String> SECONDS = new ArrayList<>();

    /** Samba's own smb.conf as the helper writes it: the include of its settings and nothing else. */
    private static final String SMB_CONF = "# Written whole by hohenheim-helper files-serve, Samba's settings all in"
        + " /etc/samba/hohenheim.conf; do not edit.\ninclude = /etc/samba/hohenheim.conf";

    /** The names of the sections testparm reads in force, one a line. */
    private static final String SECTIONS = "testparm -s 2>/dev/null | sed -n 's/^\\[\\(.*\\)\\]$/\\1/p'";

    /** Every TCP and UDP port listened on for SMB or NetBIOS, by its address. */
    private static final String LISTENING = "ss -ltunH | awk '{ print $5 }' | grep -E ':(137|138|139|445)$' || true";

    /** Asks the NFS server of a name never asked before: a computer remembers for a while that a name is not there. */
    private static final String ASKED = "{ timeout -k 2 8 ls /mnt/n/music/absent-$(date +%N); echo ended $?; } 2>&1"
        + " | sed 's/absent-[0-9]*/absent/'";

    /** Debian's packaged smb.conf, kept beside Samba's own at the first write: its count of [homes] and its hash. */
    private static String packaged;

    @Test
    void aServerServesItsFoldersOverSmbBehindItsDoorOnRealKernelCode() throws Exception {
        long started = System.nanoTime();
        try {
            raise();

            // 0b. Installed, Samba serves nothing until Hohenheim's first write: smbd is stopped and kept from starting,
            //     nothing listens on 445 or 139 (Debian's own smb.conf shares every home on every address), and the
            //     same after the machine restarts.
            String idle = "systemctl is-active smbd; systemctl is-enabled smbd; ss -ltnH | awk '{ print $4 }'"
                + " | grep -cE ':(445|139)$' || true";
            assertThat(in(server, idle, 30).trim()).as("step 0b: installed, nothing listens")
                .isEqualTo("inactive\nmasked\n0");
            daystrom.hostCommand(120, "incus", "restart", server);
            daystrom.hostCommand(330, "timeout", "300", "incus", "wait", server, "agent", "--interval", "2");
            assertThat(in(server, idle, 30).trim()).as("step 0b: restarted, still nothing listens")
                .isEqualTo("inactive\nmasked\n0");
            // 0c. Two shared folders made as the volume-group and volume-share arms make them; the app's image for step 3.
            String helper = PrivilegedHelper.PATH;
            in(server, "for f in Films Music; do mkdir -p " + ROOT + "/shared/$f && g=$(" + helper
                + " volume-group " + ROOT + "/shared/$f claim) && " + helper + " volume-share " + ROOT
                + "/shared/$f $g || exit 1; done; docker pull -q alpine:3.21 >/dev/null", 300);
            int films = Integer.parseInt(in(server, "stat -c %g " + ROOT + "/shared/Films", 30).trim());
            int music = Integer.parseInt(in(server, "stat -c %g " + ROOT + "/shared/Music", 30).trim());
            lap("samba");

            String alice = FilePasswords.ntHash(Secret.of("alice-secret-1"));
            String bob = FilePasswords.ntHash(Secret.of("bob-secret-2"));
            assertThat(alice).as("MD4 of the UTF-16LE password, as openssl's legacy md4 says it")
                .isEqualTo("dde255a5448f99ea534e703c7256ee06");
            int port = RemoteFolderKinds.SMB.servedPort();
            List<String> ranges = List.of("10.231.0.0/25");
            ServedState.Share filmsShare = new ServedState.Share("Films", ROOT + "/shared/Films", films, Set.of(),
                Set.of());
            ServedState both = new ServedState(port, List.of("10.231.0.2"), ranges, List.of(filmsShare,
                new ServedState.Share("Music", ROOT + "/shared/Music", music, Set.of("kbob"), Set.of("kalice"))),
                List.of(new ServedState.Account("kalice", null, alice, List.of(music)),
                    new ServedState.Account("kbob", null, bob, List.of())));
            FolderServing serving = new FolderServing.Shell(SHELL);
            WorkloadNetworkPolicy door = new WorkloadNetworkPolicy(NFT, () -> true);
            List<String> rules = WorkloadNetworkPolicy.serverDoorRules(port, ranges);

            // 1. The door, then the state: the door read back holds exactly its rules; what the helper reads in force
            //    is the state, the accounts numbered from its window; Samba listens on the server's address alone.
            door.applyServerDoor(rules);
            assertThat(door.isEnforcedServerDoor(rules)).as("step 1: the door").isTrue();
            assertThat(serving.write(both).closed()).as("step 1: nothing closed").isEmpty();
            ServedState read = serving.read();
            assertThat(both.inForce(read)).as("step 1: in force: " + read).isTrue();
            assertThat(read.accounts().stream().map(account -> account.name() + " " + account.uid()).toList())
                .as("step 1: numbered from the helper's window").containsExactly("kalice 9001", "kbob 9002");
            assertThat(in(server, "ss -ltnH | awk '{ print $4 }' | grep -E ':(445|139)$'", 30).trim())
                .as("step 1: 445 on the served address alone").isEqualTo("10.231.0.2:445");

            // 1b. (LE2) Samba runs Hohenheim's settings alone: its own smb.conf is the include and nothing else, and
            //     Debian's packaged file, with its [homes], is kept beside it; testparm reads the global part and the
            //     two shares, no [homes], [printers] or [print$]; a computer lists exactly the served folders it may
            //     open (Films, which nobody may open yet, is off and not listed); nothing listens for NetBIOS, nmbd
            //     included.
            assertThat(in(server, "cat /etc/samba/smb.conf; " + SECTIONS + "; systemctl is-active nmbd || true; "
                + LISTENING, 30).trim()).as("step 1b: Hohenheim's settings alone in force, 445 alone")
                .isEqualTo(SMB_CONF + "\nglobal\nFilms\nMusic\ninactive\n10.231.0.2:445");
            packaged = in(server, "grep -c '^\\[homes\\]$' /etc/samba/smb.conf.packaged;"
                + " sha256sum < /etc/samba/smb.conf.packaged", 30).trim();
            assertThat(packaged).as("step 1b: Debian's file kept beside it").startsWith("1\n");
            assertThat(in(prefix + "-cli", "smbclient -L //10.231.0.2 -U kalice%alice-secret-1 -m SMB3 -g"
                + " 2>/dev/null | awk -F'|' '$1 == \"Disk\" { print $2 }' | sort", 60).trim())
                .as("step 1b: a computer lists exactly the served folders it may open").isEqualTo("Music");
            lap("written");

            // 2. The computer signs in over SMB 3 as each account (the reader too); the writer's new file lands
            //    rw-rw-r-- in the folder's group, its new folder rwxrwsr-x; the reader's write is refused.
            in(prefix + "-cli", "mkdir -p /mnt/a /mnt/b && printf 'username=kalice\\npassword=alice-secret-1\\n'"
                + " > /root/a && printf 'username=kbob\\npassword=bob-secret-2\\n' > /root/b && chmod 600 /root/a"
                + " /root/b && mount -t cifs //10.231.0.2/Music /mnt/a -o vers=3.1.1,credentials=/root/a,noperm"
                + " && mount -t cifs //10.231.0.2/Music /mnt/b -o vers=3.1.1,credentials=/root/b,noperm"
                + " && echo hello > /mnt/a/song.txt && mkdir /mnt/a/album", 60);
            assertThat(in(server, "stat -c '%A %g' " + ROOT + "/shared/Music/song.txt " + ROOT
                + "/shared/Music/album", 30).trim()).as("step 2: a file and a folder, as the folder's group")
                .isEqualTo("-rw-rw-r-- " + music + "\ndrwxrwsr-x " + music);
            assertThat(said(prefix + "-cli", "echo nope > /mnt/b/bob.txt")).as("step 2: the reader may not write")
                .contains("Permission denied");
            assertThat(in(prefix + "-cli", "cat /mnt/b/song.txt", 30).trim()).as("step 2: but reads")
                .isEqualTo("hello");
            lap("signed in");

            // 3. A container holding the folder rewrites the file while the computer holds it open: the computer
            //    reads the new bytes at once (no lease on it: EXPERIMENTS-d2 E4).
            daystrom.hostCommand(30, "sh", "-c", HostShell.quote("(incus exec " + prefix + "-cli -- sh -c 'exec 3<"
                + " /mnt/a/song.txt; head -c 6 <&3 >/dev/null; sleep 20' >/dev/null 2>&1 &)"));
            in(server, "sleep 2; docker run --rm --group-add " + music + " -v " + ROOT + "/shared/Music:/music"
                + " alpine:3.21 sh -c 'printf \"rewritten by the app, longer\\n\" > /music/song.txt'", 120);
            assertThat(in(prefix + "-cli", "cat /mnt/a/song.txt", 30).trim()).as("step 3: the new bytes at once")
                .isEqualTo("rewritten by the app, longer");
            lap("rewritten");

            // 4. The reader dropped from the state: Music, whose accounts shrank, is closed; the reader's open
            //    session ends and its next sign-in fails; the writer's mount carries on once it reconnected.
            ServedState alone = new ServedState(port, List.of("10.231.0.2"), ranges, List.of(filmsShare,
                new ServedState.Share("Music", ROOT + "/shared/Music", music, Set.of(), Set.of("kalice"))),
                List.of(new ServedState.Account("kalice", null, alice, List.of(music))));
            assertThat(serving.write(alone).closed()).as("step 4: Music closed").containsExactly("Music");
            assertThat(alone.inForce(serving.read())).as("step 4: in force").isTrue();
            assertThat(said(prefix + "-cli", "cat /mnt/b/song.txt; sleep 2; ls /mnt/b"))
                .as("step 4: the reader's session ended")
                .contains("Permission denied");
            assertThat(said(prefix + "-cli", "smbclient //10.231.0.2/Music -U kbob%bob-secret-2 -m SMB3 -c ls"))
                .as("step 4: its sign-in fails").contains("NT_STATUS_LOGON_FAILURE");
            assertThat(in(prefix + "-cli", "for i in 1 2 3 4 5 6; do cat /mnt/a/song.txt && break; sleep 2; done",
                60).trim()).as("step 4: the writer reads on").endsWith("rewritten by the app, longer");
            in(server, "getent passwd kbob >/dev/null && exit 1; ! pdbedit -L | grep -q '^kbob:'", 30);
            lap("dropped");

            // 4b. The writer may only read Music now: Music is closed, as its open session would keep writing; once
            //     reconnected it reads and may not write, and its account leaves the folder's group.
            ServedState reading = new ServedState(port, List.of("10.231.0.2"), ranges, List.of(filmsShare,
                new ServedState.Share("Music", ROOT + "/shared/Music", music, Set.of("kalice"), Set.of())),
                List.of(new ServedState.Account("kalice", null, alice, List.of())));
            assertThat(serving.write(reading).closed()).as("step 4b: Music closed").containsExactly("Music");
            assertThat(reading.inForce(serving.read())).as("step 4b: in force").isTrue();
            assertThat(said(prefix + "-cli", "for i in 1 2 3 4 5 6; do ls /mnt/a >/dev/null 2>&1 && break; sleep 2;"
                + " done; echo again > /mnt/a/again.txt")).as("step 4b: its write refused").contains("Permission denied");
            assertThat(in(prefix + "-cli", "cat /mnt/a/song.txt", 30).trim()).as("step 4b: it reads")
                .isEqualTo("rewritten by the app, longer");
            lap("demoted");

            // 5. A computer outside the door's range gets no answer; the one inside does.
            assertThat(said(prefix + "-out", "timeout 20 smbclient //10.231.0.2/Music -U kalice%alice-secret-1 -m"
                + " SMB3 -c ls")).as("step 5: outside the door, no answer").contains("NT_STATUS_IO_TIMEOUT");
            assertThat(in(prefix + "-cli", "smbclient //10.231.0.2/Music -U kalice%alice-secret-1 -m SMB3 -c ls",
                60)).as("step 5: inside it, the share").contains("song.txt");
            lap("door");

            // 6. Nothing served: every share closed, Samba stopped, the accounts and the groups' names gone, the door
            //    removed.
            in(prefix + "-cli", "umount -l /mnt/a /mnt/b", 30);
            assertThat(serving.write(ServedState.NOTHING).closed()).as("step 6: both closed")
                .containsExactlyInAnyOrder("Films", "Music");
            door.removeServerDoor();
            assertThat(serving.read()).as("step 6: nothing in force").isEqualTo(ServedState.NOTHING);
            assertThat(in(server, "systemctl is-active smbd || true; getent passwd kalice || true;"
                + " getent group hohenheim-" + music + " || true; nft list chain inet " + WorkloadNetworkPolicy.table()
                + " " + WorkloadNetworkPolicy.SERVER_DOOR + " >/dev/null 2>&1 && echo door || true", 30).trim())
                .as("step 6: nothing left").isEqualTo("inactive");
            lap("withdrawn");

            throughHohenheim(door, FolderServingLiveTest::fromRecords);
        } finally {
            SECONDS.add("whole " + (System.nanoTime() - started) / 1_000_000_000L + " s");
        }
    }

    /**
     * The NFS of the same machine shape, through Hohenheim alone: the pool's folder opened to a computer, changed from
     * both sides by rights alone, away while its pool is closed, and closed.
     */
    @Test
    void aComputerNamedByAddressOpensAPoolsFolderByNfsOnRealKernelCode() throws Exception {
        long started = System.nanoTime();
        try {
            raise();
            in(server, "docker pull -q alpine:3.21 >/dev/null", 300);
            throughHohenheim(new WorkloadNetworkPolicy(NFT, () -> true), host -> {
                Served served = served(host);
                Row writes = openedByNfs(served);
                poolAwayAndBack(served);
                closedByNfs(served, writes);
            });
        } finally {
            SECONDS.add("whole " + (System.nanoTime() - started) / 1_000_000_000L + " s");
        }
    }

    /**
     * Steps of either walk before its own: the machines on a network of their own, the real helper installed into the
     * server, and Samba and the join brought through it, as Install what is missing runs it.
     */
    private static void raise() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        prefix = "s3c-" + UUID.randomUUID().toString().substring(0, 6);
        server = prefix + "-srv";
        String network = prefix + "n";
        daystrom.hostCommand(120, "incus", "network", "create", network, "ipv4.address=10.231.0.1/24",
            "ipv4.nat=true", "ipv6.address=none");
        // The test server's Docker drops forwarded packets of every bridge it does not know: this one's are let
        // through, as its incusbr0's are, so the machines fetch their packages.
        daystrom.hostCommand(30, "iptables", "-I", "DOCKER-USER", "-i", network, "-j", "ACCEPT");
        daystrom.hostCommand(30, "iptables", "-I", "DOCKER-USER", "-o", network, "-j", "ACCEPT");
        for (String drive : DRIVES) {
            daystrom.hostCommand(120, "incus", "storage", "volume", "create", "default", prefix + "-" + drive,
                "--type=block", "size=20GiB");
        }
        for (String machine : List.of("srv", "cli")) {
            daystrom.hostCommand(900, "incus", "init", "images:debian/13", prefix + "-" + machine, "--vm", "-c",
                "limits.cpu=2", "-c", "limits.memory=1GiB", "-c", "security.secureboot=false", "-n", network);
        }
        for (String drive : DRIVES) {
            daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", prefix + "-" + drive,
                server, drive);
        }
        daystrom.hostCommand(300, "incus", "init", "images:debian/13", prefix + "-out", "-n", network);
        daystrom.hostCommand(30, "incus", "config", "device", "set", server, "eth0", "ipv4.address=10.231.0.2");
        daystrom.hostCommand(30, "incus", "config", "device", "set", prefix + "-cli", "eth0",
            "ipv4.address=10.231.0.10");
        daystrom.hostCommand(30, "incus", "config", "device", "set", prefix + "-out", "eth0",
            "ipv4.address=10.231.0.200");
        daystrom.hostCommand(120, "incus", "start", server, prefix + "-cli", prefix + "-out");
        for (String machine : List.of("srv", "cli")) {
            daystrom.hostCommand(330, "timeout", "300", "incus", "wait", prefix + "-" + machine, "agent",
                "--interval", "2");
        }
        // The three machines' packages fetched at once, each install's status checked.
        String apt = "apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq"
            + " --no-install-recommends ";
        daystrom.hostCommand(900, "sh", "-c", HostShell.quote("incus exec " + server + " -- sh -c "
            + HostShell.quote(apt + "sudo acl nftables docker.io docker-cli ca-certificates btrfs-progs attr curl"
                + " >/dev/null")
            + " & a=$!; incus exec " + prefix + "-cli -- sh -c " + HostShell.quote(apt
            + "cifs-utils smbclient nfs-common >/dev/null") + " & b=$!; incus exec " + prefix + "-out -- sh -c "
            + HostShell.quote(apt + "smbclient >/dev/null") + " & c=$!; wait $a && wait $b && wait $c"));
        HostShell.Result pushed = daystrom.hostCommandGiving(Files.readString(HostFixtures.INSTALLER), 120, "incus",
            "exec", server, "-T", "--", "sh", "-c", HostShell.quote("cat > /root/install-host.sh"));
        assertThat(pushed.exitCode()).as("the installer pushed into the machine: " + pushed.text()).isZero();
        // Two drives as they are for step 10's pool: Btrfs, a top folder music in the group 8602.
        in(server, "set -e; for n in p1 p2; do d=$(lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$n '$2 == s"
            + " { print $1 }'); mkfs.btrfs -q -f -L $n /dev/$d; mkdir -p /mnt/$n; mount /dev/$d /mnt/$n;"
            + " mkdir /mnt/$n/music; chown 0:8602 /mnt/$n/music; chmod 2775 /mnt/$n/music;"
            + " echo $n > /mnt/$n/music/on-$n.txt; umount /mnt/$n; done", 120);
        in(server, "mkdir -p " + ROOT + " && useradd --system --user-group --shell /usr/sbin/nologin hohenheim"
            + " && bash /root/install-host.sh --helper-only --volume-root " + ROOT + " --pool-drive incus_p1"
            + " --pool-drive incus_p2 >/dev/null", 300);
        lap("machines");
        assertThat(in(server, PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.Verb.PROGRAMS_INSTALL,
            "smbd", "smbcontrol", "pdbedit", "testparm", "mergerfs", "rsync", "setfattr", "getfattr",
            "fusermount3"), 600)).as("step 0: Samba and the join installed").contains("installed smbd")
            .contains("installed mergerfs");
        lap("installed");
    }

    /**
     * Runs {@code work} on the server machine's Docker record in the app's database: that record reaches the machine
     * wherever Hohenheim opens its shell itself, and {@code door} is its firewall.
     */
    private static void throughHohenheim(@NonNull WorkloadNetworkPolicy door, @NonNull Consumer<Row> work) {
        // The machine's record reaches the machine wherever Hohenheim opens its shell itself, every other record
        // its real one; its firewall is the machine's own nft.
        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> row != null && String.valueOf((Object) row.get(HostModel.NAME))
            .startsWith(server) ? SHELL : real.of(row));
        WorkloadNetworkPolicy.overrideForTest(door);
        try {
            Db.run(APP.database(), () -> {
                Row host = Models.get(HostModel.class).createEmptyRow();
                host.set(HostModel.NAME, server);
                host.set(HostModel.MODE, HostModel.MODE_SSH);
                Models.get(HostModel.class).save(host);
                work.accept(Models.get(HostModel.class).findByName(server));
            });
        } finally {
            WorkloadNetworkPolicy.overrideForTest(null);
            HostShell.SHELLS.restoreInstalled(before);
        }
    }

    /** A server switched on through its records (step 7), serving the one folder of its pool. */
    private record Served(@NonNull Row host, @NonNull Row serving, @NonNull Row folder, @NonNull String place,
                          @NonNull FolderServing helper) {
    }

    /**
     * Steps 7 to 10, wave S3b: the state computed from records alone, a person's grant and the file password he made,
     * applied by the helper and signed in to with that very token; then the folder of a pool of drives as they are.
     */
    private static void fromRecords(@NonNull Row host) {
        Served served = served(host);
        Row serving = served.serving();
        Row folder = served.folder();
        String place = served.place();
        FolderServing helper = served.helper();

        // 8. Roel is given tardis to read and write and makes a file password: at once the helper holds its account,
        //    named by the rule, writing tardis. The second guest signs in over SMB 3 with that very token and that
        //    name; its new file lands rw-rw-r-- in the folder's group.
        UUID roel = ApiSupport.user("s3b-roel-" + prefix + "@example.org", "Roel");
        RecordGrants.grant(GrantSubjectType.USER, roel, SharedFolderModel.MODEL_ID, folder.get(SharedFolderModel.ID),
            HohenheimCapabilities.FILES_WRITE, true);
        AccessContext roelHolds = AccessContext.detached(new UserPrincipal(roel, "Roel"));
        ApiKeyService.CreatedKey laptop = ApiKeyService.create(roelHolds, roel, "laptop",
            InstanceSftpRealm.passwordScopes(roelHolds, true), null);
        String name = FilePasswords.accountName(laptop.row().get(ApiKeyModel.PREFIX));
        assertThat(helper.read().accounts().stream().map(account -> account.name() + " " + account.groups()).toList())
            .as("step 8: one account, in the folder's group").containsExactly(name + " [8602]");
        credentials("t", name, laptop.plaintext());
        in(prefix + "-cli", "umount -l /mnt/a /mnt/b 2>/dev/null; mkdir -p /mnt/t && mount -t cifs"
            + " //10.231.0.2/tardis /mnt/t -o vers=3.1.1,credentials=/root/t,noperm"
            + " && echo from-laptop > /mnt/t/music/laptop.txt", 60);
        assertThat(in(server, "stat -c '%A %g' " + place + "/music/laptop.txt", 30).trim())
            .as("step 8: rw-rw-r-- in the folder's group").isEqualTo("-rw-rw-r-- 8602");
        assertThat(said(prefix + "-out", "timeout 20 smbclient -N //10.231.0.2/tardis -m SMB3 -c ls"))
            .as("step 8: outside the Incus record's range, no answer").contains("NT_STATUS_IO_TIMEOUT");
        lap("signed in with the token");

        // 8b. (LE2) A server that served on a helper before 46, as Gobelijn did: Debian's file with the include
        //     appended, as that helper wrote it, and no packaged file beside it, in force by a reload while the
        //     computer holds tardis open. The minute's look after the helper's level reads it as foreign and writes
        //     the state again: smb.conf is the include alone, testparm reads Hohenheim's settings alone, 445 alone
        //     listens, smbd was reloaded and not restarted, the open session carries on, and the file kept beside it
        //     is Debian's own, byte for byte the one step 1b kept.
        String pid = "systemctl show -p MainPID --value smbd";
        in(server, "{ cat /etc/samba/smb.conf.packaged; echo \"# Hohenheim's served shared folders (hohenheim-helper"
            + " files-serve)\"; echo 'include = /etc/samba/hohenheim.conf'; } > /etc/samba/smb.conf"
            + " && rm /etc/samba/smb.conf.packaged && smbcontrol smbd reload-config", 30);
        String running = in(server, pid, 30).trim();
        assertThat(helper.read().foreign()).as("step 8b: Debian's file and its sections read as foreign")
            .containsExactly("/etc/samba/smb.conf", "[homes]", "[printers]", "[print$]");
        ServedFolders.settleAll();
        assertThat(ServedFolders.unsettled()).as("step 8b: settled").isEmpty();
        assertThat(in(server, "cat /etc/samba/smb.conf; " + SECTIONS + "; " + LISTENING + "; " + pid
            + "; grep -c '^\\[homes\\]$' /etc/samba/smb.conf.packaged; sha256sum < /etc/samba/smb.conf.packaged", 30)
            .trim()).as("step 8b: Hohenheim's settings alone, by a reload, the packaged file as it was")
            .isEqualTo(SMB_CONF + "\nglobal\ntardis\n10.231.0.2:445\n" + running + "\n" + packaged);
        assertThat(in(prefix + "-cli", "ls /mnt/t/music", 30)).as("step 8b: the open session carries on")
            .contains("laptop.txt");
        lap("levelled");

        // 9. The file password revoked: its account is gone and tardis closed, so the open session ends; its next
        //    sign-in fails.
        assertThat(ApiKeyService.revoke(roel, laptop.row().get(ApiKeyModel.ID))).as("step 9: revoked").isTrue();
        assertThat(helper.read().accounts()).as("step 9: no account").isEmpty();
        assertThat(said(prefix + "-cli", "ls /mnt/t/music; sleep 2; ls /mnt/t/music"))
            .as("step 9: the open session ended").doesNotContain("laptop.txt");
        assertThat(said(prefix + "-cli", "smbclient //10.231.0.2/tardis -A /root/t.smb -m SMB3 -c ls"))
            .as("step 9: its sign-in fails").contains("NT_STATUS_LOGON_FAILURE");
        in(prefix + "-cli", "umount -l /mnt/t", 30);
        lap("revoked");

        // 10. A drive of the pool goes while it is served: the pool closes and before its place is unmounted the
        //     share is withdrawn, so a client's request fails and nothing stale answers; the drive back, the pool
        //     opens and the same account signs in again.
        ApiKeyService.CreatedKey desktop = ApiKeyService.create(roelHolds, roel, "desktop",
            InstanceSftpRealm.passwordScopes(roelHolds, true), null);
        String desktopName = FilePasswords.accountName(desktop.row().get(ApiKeyModel.PREFIX));
        credentials("d", desktopName, desktop.plaintext());
        String list = "smbclient //10.231.0.2/tardis -A /root/d.smb -m SMB3 -c 'ls music/*'";
        assertThat(in(prefix + "-cli", list, 60)).as("step 10: the second password signs in").contains("laptop.txt");
        // AIDEV-NOTE: the drives' writes reach the disk first. Without it the drive left within Btrfs's commit
        // interval after the pool was made, its transaction aborted, and back it held its top folder at its root again,
        // outside shared/tardis, while the pool read healthy (run 9, 2026-12-16): the adoption's moves are not synced
        // before the pool is called made, a defect of the pool's making reported beside this wave.
        in(server, "sync", 60);
        detachDrive("p2");
        DiskPools.observe(serving);
        Row pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(host.get(HostModel.ID), "tardis"));
        assertThat(pool.get(DiskPoolModel.STATE)).as("step 10: closed").isEqualTo("not_mounted");
        assertThat(helper.read().shares()).as("step 10: withdrawn").isEmpty();
        assertThat(said(prefix + "-cli", list)).as("step 10: the request fails, nothing stale answers")
            .contains("NT_STATUS_").doesNotContain("laptop.txt");
        attachDrive("p2");
        DiskPools.observe(serving);
        pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(host.get(HostModel.ID), "tardis"));
        assertThat(pool.get(DiskPoolModel.STATE)).as("step 10: open again").isEqualTo("ready");
        assertThat(in(prefix + "-cli", list, 60)).as("step 10: the same account signs in again")
            .contains("on-p1.txt");
        // p2 joins the open pool as its drive answers again (P2: joined last at runtime); its files then show too.
        String joined = in(server, "for i in $(seq 1 60); do [ -e " + place + "/music/on-p2.txt ] && break; sleep 1;"
            + " done; ls " + place + "/music | sort | tr '\\n' ' '", 90);
        DiskPools.observe(serving);
        pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(host.get(HostModel.ID), "tardis"));
        String seen = said(server, "findmnt -rn -o TARGET,SOURCE,FSTYPE | grep -E 'pool|p1|p2'; getfattr --only-values"
            + " -n user.mergerfs.branches /srv/pool/tardis/.mergerfs; echo;"
            + " lsblk -nr -o NAME,SERIAL,FSTYPE,MOUNTPOINTS;"
            + " for m in /srv/pool/.tardis/*; do echo \"== $m\"; ls -la $m $m/shared $m/shared/tardis 2>&1; done;"
            + " dmesg | tail -n 25");
        assertThat(List.of(pool.get(DiskPoolModel.HEALTH), joined,
                in(prefix + "-cli", list, 60).contains("laptop.txt")))
            .as("step 10: the pool's health, its folder in the join, and the file written over SMB served again;"
                + " the machine: " + seen)
            .isEqualTo(List.of("healthy", "laptop.txt on-p1.txt on-p2.txt", true));
        lap("pool");
        ApiKeyService.revoke(roel, desktop.row().get(ApiKeyModel.ID));
    }

    /** Step 7. */
    private static @NonNull Served served(@NonNull Row host) {
        // 7. Gobelijn's shape (S3f): the pool of the two drives as they are, made by Hohenheim, on the machine's Docker
        //    record, its one shared folder tardis in the group 8602; the machine's local network (the lower half of
        //    the network) on its Incus record alone. The Docker record switched on asks its helper for Samba (there
        //    already) in the background, then serves tardis to the Incus record's range, nobody signing in yet; the
        //    folder is offered by the address read back in force, and only then.
        DiskPools pools = new DiskPools();
        DiskPools.Made made = pools.make(host, new DiskPools.Request("tardis", List.of("incus_p1", "incus_p2"),
            List.of(), JoinedPoolType.ID.getPath()), SHELL, DiskPools.Progress.NONE);
        assertThat(made.pool().get(DiskPoolModel.STATE) + " " + made.pool().get(DiskPoolModel.HEALTH))
            .as("step 7: the pool, ready").isEqualTo("ready healthy");
        Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(host.get(HostModel.ID),
            "tardis"), "step 7: its shared folder");
        int group = folder.get(SharedFolderModel.GROUP_ID);
        assertThat(group).as("step 7: the folder's group, from its drives").isEqualTo(8602);
        String place = SharedFolders.hostPathOf(folder);
        Row incus = Models.get(HostModel.class).createEmptyRow();
        incus.set(HostModel.NAME, server + "-incus");
        incus.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        incus.set(HostModel.MODE, HostModel.MODE_LOCAL);
        incus.set(HostModel.INCUS_URL, "unix://");
        incus.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        incus.set(HostModel.LAN_PARENT, "enp5s0");
        Models.get(HostModel.class).save(incus);
        assertThat(List.of(HostModel.runsDocker(host), ServerMachines.sameMachine(host, incus),
                Models.get(LocalNetworkModel.class).findOfServer(host.get(HostModel.ID)) == null))
            .as("step 7: one machine, a Docker record without a network of its own beside the Incus record")
            .containsExactly(true, true, true);
        Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.SERVER_ID.eq(incus.get(HostModel.ID)))
            .assign(LocalNetworkModel.RANGE, "10.231.0.0/25").assign(LocalNetworkModel.ADDRESS, "10.231.0.2")
            .assign(LocalNetworkModel.READ_AT, Now.instant()).updateAll();
        Row serving = Objects.requireNonNull(Models.get(HostModel.class).findById(host.get(HostModel.ID)));
        serving.set(HostModel.SERVES_FOLDERS, true);
        Models.get(HostModel.class).save(serving);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(120)))
            .as("step 7: Samba asked for and the server settled").isTrue();
        FolderServing helper = FolderServing.forHost(serving);
        ServedState inForce = helper.read();
        assertThat(inForce.shares().stream().map(share -> share.name() + " " + share.path() + " " + share.group()
            + " " + share.accounts()).toList()).as("step 7: tardis served, nobody signs in")
            .containsExactly("tardis " + place + " 8602 []");
        boolean door;
        try {
            door = WorkloadNetworkPolicy.forMachineOf(serving).isEnforcedServerDoor(WorkloadNetworkPolicy
                .serverDoorRules(RemoteFolderKinds.SMB.servedPort(), List.of("10.231.0.0/25")));
        } catch (IOException unread) {
            throw new IllegalStateException(unread);
        }
        assertThat(List.of(inForce.addresses(), door, String.valueOf(ServedFolders.folderServed(serving, "tardis")
                .address())))
            .as("step 7: bound to the machine's address, the door the Incus record's range, the folder offered there")
            .isEqualTo(List.of(List.of("10.231.0.2"), true, "10.231.0.2"));
        lap("from records");
        return new Served(host, serving, folder, place, helper);
    }

    /**
     * Steps N1 to N3: tardis opened by NFS to a computer named by address, through the kernel's own NFS server and
     * client.
     *
     * @return the opening the computer writes by
     */
    private static @NonNull Row openedByNfs(@NonNull Served served) {
        Row folder = served.folder();
        String place = served.place();
        FolderServing helper = served.helper();
        // N1. Opened to another computer first: the NFS server is installed, NFS 4.2 alone on the served address alone
        //     (no port 111, no mountd), exactly that export in force; the computer at .10 gets no answer.
        nfs(folder, "10.231.0.77", true);
        String fsid = ServedNfs.fsidOf(place);
        assertThat(helper.read().nfs()).as("step N1: that export alone").isEqualTo(new ServedNfs(2049,
            List.of("10.231.0.2"), List.of(new ServedNfs.Export("tardis", place, 8602, fsid, new TreeSet<>(),
                new TreeSet<>(Set.of("10.231.0.77"))))));
        assertThat(ServedFolders.unsettled()).as("step N1: settled").isEmpty();
        assertThat(in(server, "ss -ltunH | awk '{ print $5 }' | grep -vE '^127[.]|:(445|53|5355|68)$' | sort | tr '\\n' ' ';"
            + " cat /proc/fs/nfsd/versions", 30).trim()).as("step N1: what listens for it, and its versions")
            .isEqualTo("10.231.0.2:2049 -3 +4 -4.0 -4.1 +4.2");
        String mount = "mkdir -p /mnt/n && timeout 8 mount -t nfs -o vers=4.2 10.231.0.2:" + place + " /mnt/n";
        assertThat(said(prefix + "-cli", mount + "; echo ended $?")).as("step N1: an address not named")
            .contains("ended 124");
        lap("nfs installed");

        // N2. Opened to it too: an ordinary user there whose umask keeps others out makes a file and a folder, which
        //     land as the served files' account in the folder's group, writable by it; an app in that group changes and
        //     renames the file and makes one, which the computer changes and removes, as root there too. What the
        //     server says of it: the computer, by its address, in tardis. Its music was on the drives before the pool
        //     was: opened to be written, the folder owes a whole walk, which gives music the folder's access first (no
        //     app uses it, so nothing else asks for that walk).
        AccessRepairs.Kept kept = AccessRepairs.keep(folder);
        assertThat(kept.said()).as("step N2: walked").isNull();
        assertThat(in(server, "getfacl -c -p " + place + "/music | grep '^default:group:8602:'", 30).trim())
            .as("step N2: kept").isEqualTo("default:group:8602:rwx");
        Row writes = nfs(folder, "10.231.0.10", true);
        in(prefix + "-cli", mount + " && { id kid >/dev/null 2>&1 || useradd -u 1234 kid; } && su kid -c 'umask 077;"
            + " echo from-nfs > /mnt/n/music/nfs.txt && mkdir /mnt/n/music/album'", 60);
        assertThat(in(server, "stat -c '%A %U %g' " + place + "/music/nfs.txt " + place + "/music/album", 30).trim())
            .as("step N2: the folder's group writes both").isEqualTo("-rw-rw-r-- hohenheim-files 8602\n"
                + "drwxrwsr-x hohenheim-files 8602");
        in(server, "docker run --rm --user 1000:1000 --group-add 8602 -v " + place + ":/data alpine:3.21 sh -c 'cd"
            + " /data/music && echo app >> nfs.txt && mv nfs.txt nfs-1.txt && echo app > app.txt && rmdir album'", 120);
        assertThat(in(prefix + "-cli", "cat /mnt/n/music/nfs-1.txt && su kid -c 'echo kid >> /mnt/n/music/app.txt' &&"
            + " cat /mnt/n/music/app.txt && rm /mnt/n/music/app.txt && ls /mnt/n/music | sort | tr '\\n' ' '", 60)
            .trim()).as("step N2: each changes the other's").isEqualTo("from-nfs\napp\napp\nkid\nnfs-1.txt on-p1.txt"
                + " on-p2.txt");
        assertThat(helper.read().nfs().clients()).as("step N2: the computer connected").singleElement().satisfies(
            client -> assertThat(client.address() + " " + client.name() + " " + client.folders())
                .isEqualTo("10.231.0.10 " + prefix + "-cli [tardis]"));
        assertThat(helper.read().nfs().forgets()).as("step N2: its join keeps what computers hold").isEmpty();

        // N3. Hohenheim starts again while the computer writes: its first look writes the same state, and no write of
        //     the computer fails or waits.
        in(prefix + "-cli", "nohup sh -c 'for i in $(seq 1 60); do echo $i >> /mnt/n/music/beat.txt || echo failed $i;"
            + " sleep 0.1; done; echo done' > /root/beat.log 2>&1 & sleep 1", 30);
        ServedState same;
        try {
            same = ServedFolders.compute(served.serving(), null, Set.of(), record -> null);
        } catch (Exception uncomputed) {
            throw new IllegalStateException(uncomputed);
        }
        assertThat(helper.write(same)).as("step N3: written again, nothing closed").isEqualTo(new FolderServing.Written(
            List.of(), null));
        assertThat(in(prefix + "-cli", "for i in $(seq 1 20); do grep -q done /root/beat.log && break; sleep 1; done;"
            + " cat /root/beat.log; wc -l < /mnt/n/music/beat.txt; rm /mnt/n/music/beat.txt", 60).trim())
            .as("step N3: every write landed").isEqualTo("done\n60");
        lap("nfs");
        return writes;
    }

    /** Step N4: the pool closes under the computer's mount and opens again. */
    private static void poolAwayAndBack(@NonNull Served served) {
        // N4. A drive goes, so the pool closes: nothing of it is opened while the NFS server goes on answering, and the
        //     computer hears that the folder is away, at once; the drive back, the pool opens and the computer's mount
        //     works as it stands. The drives' writes reach the disk first (see step 10).
        in(server, "sync", 60);
        detachDrive("p2");
        DiskPools.observe(served.serving());
        ServedNfs away = served.helper().read().nfs();
        assertThat(List.of(poolState(served), Objects.requireNonNull(away.port()), away.exports())).as("step N4: closed,"
            + " nothing of it opened").isEqualTo(List.of("not_mounted", 2049, List.of()));
        // Which of the two words the kernel says depends on whether another folder is opened to that computer.
        String refused = "ls: cannot access '/mnt/n/music/absent': %s\nended 2";
        assertThat(said(prefix + "-cli", ASKED)).as("step N4: the computer hears it")
            .isIn(refused.formatted("Stale file handle"), refused.formatted("Permission denied"));
        attachDrive("p2");
        DiskPools.observe(served.serving());
        assertThat(poolState(served)).as("step N4: open again").isEqualTo("ready");
        in(server, "for i in $(seq 1 60); do [ -e " + served.place() + "/music/on-p2.txt ] && break; sleep 1; done", 90);
        assertThat(in(prefix + "-cli", "cat /mnt/n/music/nfs-1.txt && ls /mnt/n/music | sort | tr '\\n' ' '", 60).trim())
            .as("step N4: the same mount").isEqualTo("from-nfs\napp\nnfs-1.txt on-p1.txt on-p2.txt");
        lap("nfs pool");
    }

    private static @NonNull String poolState(@NonNull Served served) {
        return Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(served.host().get(HostModel.ID),
            "tardis")).get(DiskPoolModel.STATE);
    }

    /** Step N5: the openings by NFS closed one after another, until nothing of NFS answers. */
    private static void closedByNfs(@NonNull Served served, @NonNull Row writes) {
        Row folder = served.folder();
        FolderServing helper = served.helper();
        // N5. Opened to its whole part of the network to read beside its own opening: the narrower counts, so it goes
        //     on writing; its own closed, it reads and writes no longer; every one closed, what it has open ends at
        //     once, and the NFS server is stopped and kept from starting.
        NfsOpeningModel openings = Models.get(NfsOpeningModel.class);
        Row reads = nfs(folder, "10.231.0.0/28", false);
        in(prefix + "-cli", "echo more >> /mnt/n/music/nfs-1.txt", 30);
        openings.delete(writes);
        assertThat(said(prefix + "-cli", "cat /mnt/n/music/nfs-1.txt; echo no >> /mnt/n/music/nfs-1.txt"))
            .as("step N5: it reads alone").contains("from-nfs").containsPattern("Read-only|Permission|Stale");
        assertThat(in(server, "tail -n 1 /srv/pool/tardis/shared/tardis/music/nfs-1.txt", 30).trim())
            .as("step N5: nothing written").isEqualTo("more");
        assertThat(said(prefix + "-cli", ASKED)).as("step N5: it is answered").isEqualTo(
            "ls: cannot access '/mnt/n/music/absent': No such file or directory\nended 2");
        openings.delete(reads);
        assertThat(said(prefix + "-cli", ASKED)).as("step N5: and gets no answer once its opening is closed")
            .isIn("ended 124", "ended 137");
        openings.findOf(List.of((Integer) folder.get(SharedFolderModel.ID))).forEach(openings::delete);
        assertThat(helper.read().nfs()).as("step N5: nothing by NFS").isEqualTo(ServedNfs.NONE);
        assertThat(in(server, "systemctl is-active nfs-server; systemctl is-enabled nfs-server; ss -ltnH | grep -c"
            + " ':2049' || true", 30).trim()).as("step N5: and nothing answers").isEqualTo("inactive\nmasked\n0");
        assertThat(ServedFolders.unsettled()).as("step N5: settled").isEmpty();
        lap("nfs closed");
    }

    /** Opens the folder by NFS to those addresses and waits until its server was set. */
    private static @NonNull Row nfs(@NonNull Row folder, @NonNull String to, boolean writes) {
        NfsOpeningModel openings = Models.get(NfsOpeningModel.class);
        Row opening = openings.createEmptyRow();
        opening.set(NfsOpeningModel.FOLDER_ID, folder.get(SharedFolderModel.ID));
        opening.set(NfsOpeningModel.OPEN_TO, to);
        opening.set(NfsOpeningModel.WRITES, writes);
        openings.save(opening);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(180))).as("opened by NFS to " + to).isTrue();
        return opening;
    }

    /**
     * Writes a file password's sign-in into the computer as /root/{@code file} (mount.cifs's credentials) and
     * /root/{@code file}.smb (smbclient's authentication file), through stdin alone.
     *
     * AIDEV-NOTE: never in a script: {@link #in} names its script in a failure, and the token is a password.
     */
    private static void credentials(@NonNull String file, @NonNull String name, @NonNull String token) {
        HostShell.Result written = shellOf(prefix + "-cli").runGiving("umask 077; read -r u; read -r p;"
            + " printf 'username=%s\\npassword=%s\\n' \"$u\" \"$p\" > /root/" + file + "; printf 'username = %s\\n"
            + "password = %s\\n' \"$u\" \"$p\" > /root/" + file + ".smb", name + "\n" + token + "\n", 30);
        assertThat(written.exitCode()).as("the sign-in of " + name + " written into the computer").isZero();
    }

    /** Detaches the server machine's drive {@code drive} on the test server while it runs. */
    private static void detachDrive(@NonNull String drive) {
        try {
            daystrom.hostCommand(120, "incus", "storage", "volume", "detach", "default", prefix + "-" + drive, server);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** Attaches the server machine's drive {@code drive} again while it runs and waits until udev settled. */
    private static void attachDrive(@NonNull String drive) {
        try {
            daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", prefix + "-" + drive, server,
                drive);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        in(server, "sleep 3; udevadm settle", 60);
    }

    @AfterEach
    void tearDown() {
        if (prefix == null) {
            return;
        }
        System.out.println("S3 SECONDS " + prefix + ": " + String.join(", ", SECONDS));
        for (String machine : List.of("srv", "cli", "out")) {
            quietly("incus", "delete", "--force", prefix + "-" + machine);
        }
        for (String drive : DRIVES) {
            quietly("incus", "storage", "volume", "delete", "default", prefix + "-" + drive);
        }
        quietly("iptables", "-D", "DOCKER-USER", "-i", prefix + "n", "-j", "ACCEPT");
        quietly("iptables", "-D", "DOCKER-USER", "-o", prefix + "n", "-j", "ACCEPT");
        quietly("incus", "network", "delete", prefix + "n");
        try {
            String left = daystrom.hostCommand("incus", "list", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("incus", "network", "list", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("incus", "storage", "volume", "list", "default", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("iptables", "-S", "DOCKER-USER");
            System.out.println("S3 LEFT " + prefix + ": " + (left.contains(prefix) ? "SOMETHING: " + left : "nothing"));
        } catch (IOException unread) {
            System.out.println("S3 LEFT " + prefix + ": not read - " + unread.getMessage());
        }
    }

    private static void lap(@NonNull String what) {
        SECONDS.add(what + " " + System.nanoTime() / 1_000_000_000L);
    }

    /** @return what a command printed as root in a machine of the test; the test fails naming it when it fails */
    private static @NonNull String in(@NonNull String machine, @NonNull String script, long timeoutSeconds) {
        HostShell.Result result = shellOf(machine).run(script, timeoutSeconds);
        assertThat(result.exitCode()).as("in " + machine + ": " + script.substring(0, Math.min(160, script.length()))
            + " -> " + result.text()).isZero();
        return result.text();
    }

    /** @return what a command printed as root in a machine of the test, whatever it ended in */
    private static @NonNull String said(@NonNull String machine, @NonNull String script) {
        return shellOf(machine).run(script, 60).text();
    }

    private static void quietly(@NonNull String... command) {
        try {
            daystrom.hostCommand(300, command);
        } catch (IOException ignored) {
            System.out.println("S3 cleanup: " + String.join(" ", command) + " - " + ignored.getMessage());
        }
    }

    /** A machine's root shell through {@code incus exec} on the test server, stdin given where a caller gives one. */
    private static @NonNull HostShell shellOf(@NonNull String machine) {
        return new HostShell() {
            private static final String END = "@@s3-exit ";

            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                try {
                    return ended(daystrom.hostCommand(timeoutSeconds + 30, "incus", "exec", machine, "-T", "--", "sh",
                        "-c", HostShell.quote("{ " + script + "\n} </dev/null 2>&1; echo \"" + END + "$?\"")));
                } catch (IOException | RuntimeException unreached) {
                    return new Result(255, String.valueOf(unreached.getMessage()));
                }
            }

            @Override
            public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                try {
                    return ended(daystrom.hostCommandGiving(input, timeoutSeconds + 30, "incus", "exec", machine,
                        "-T", "--", "sh", "-c", HostShell.quote("{ " + script + "\n} 2>&1; echo \"" + END + "$?\""))
                        .text());
                } catch (IOException | RuntimeException unreached) {
                    return new Result(255, String.valueOf(unreached.getMessage()));
                }
            }

            private @NonNull Result ended(@NonNull String out) {
                int at = out.lastIndexOf(END);
                return at < 0 ? new Result(255, out) : new Result(Integer.parseInt(out.substring(at + END.length())
                    .trim()), out.substring(0, at).trim());
            }
        };
    }

    /** The server's root shell: Hohenheim's HostShell seam. */
    private static final HostShell SHELL = new HostShell() {
        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            return shellOf(server).run(script, timeoutSeconds);
        }

        @Override
        public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
            return shellOf(server).runGiving(script, input, timeoutSeconds);
        }
    };

    /** nft in the server machine, as root: the door's applier programs the machine's own kernel. */
    private static final NftRunner NFT = (args, stdin) -> {
        String script = "nft " + args.stream().map(HostShell::quote).collect(Collectors.joining(" "));
        HostShell.Result result = stdin == null ? SHELL.run(script, 60) : SHELL.runGiving(script, stdin, 60);
        return result.ok() ? new NftRunner.Result(0, result.text(), "")
            : new NftRunner.Result(result.exitCode(), "", result.text());
    };
}
