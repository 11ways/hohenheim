package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.server.host.FolderServing;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.test.support.ServedApp;
import org.bouncycastle.crypto.digests.MD4Digest;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server serving its shared folders to computers on real kernel code: one throwaway Incus virtual machine on the test
 * server as the server, the REAL helper installed into it by install-host.sh and Samba brought by its programs-install
 * arm, a second virtual machine on the same network as a computer that mounts over SMB 3, and a container on that
 * network outside the door's range; the states are written through the production seam (FolderServing over the
 * machine's shell) and the door through the production applier, its nft run in the machine.
 *
 * AIDEV-NOTE: the machines, their network and the test server's forward rules for that network are named
 * {@code s3-<random>} and removed at the end, also when a step fails. The door's range is the lower half of the
 * network (10.231.0.0/25): the computer at .10 is inside it, the container at .200 outside, on the same bridge, so
 * the door alone decides (the test server's own forwarding has no say). The states here are built by the test; that
 * ServedFolders computes them from the records is SharedFoldersJourneyTest's. Walked by hand first (2026-12-15):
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

    private static LiveIncusHost daystrom;
    private static String prefix;
    private static String server;
    private static final List<String> SECONDS = new ArrayList<>();

    @Test
    void aServerServesItsFoldersOverSmbBehindItsDoorOnRealKernelCode() throws Exception {
        long started = System.nanoTime();
        daystrom = LiveIncusHost.requirePrimary();
        prefix = "s3-" + UUID.randomUUID().toString().substring(0, 6);
        server = prefix + "-srv";
        String network = prefix + "n";
        try {
            daystrom.hostCommand(120, "incus", "network", "create", network, "ipv4.address=10.231.0.1/24",
                "ipv4.nat=true", "ipv6.address=none");
            // The test server's Docker drops forwarded packets of every bridge it does not know: this one's are let
            // through, as its incusbr0's are, so the machines fetch their packages.
            daystrom.hostCommand(30, "iptables", "-I", "DOCKER-USER", "-i", network, "-j", "ACCEPT");
            daystrom.hostCommand(30, "iptables", "-I", "DOCKER-USER", "-o", network, "-j", "ACCEPT");
            for (String machine : List.of("srv", "cli")) {
                daystrom.hostCommand(900, "incus", "init", "images:debian/13", prefix + "-" + machine, "--vm", "-c",
                    "limits.cpu=2", "-c", "limits.memory=1GiB", "-c", "security.secureboot=false", "-n", network);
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
                + HostShell.quote(apt + "sudo acl nftables docker.io docker-cli ca-certificates >/dev/null")
                + " & a=$!; incus exec " + prefix + "-cli -- sh -c " + HostShell.quote(apt
                + "cifs-utils smbclient >/dev/null") + " & b=$!; incus exec " + prefix + "-out -- sh -c "
                + HostShell.quote(apt + "smbclient >/dev/null") + " & c=$!; wait $a && wait $b && wait $c"));
            HostShell.Result pushed = daystrom.hostCommandGiving(Files.readString(HostFixtures.INSTALLER), 120, "incus",
                "exec", server, "-T", "--", "sh", "-c", HostShell.quote("cat > /root/install-host.sh"));
            assertThat(pushed.exitCode()).as("the installer pushed into the machine: " + pushed.text()).isZero();
            in(server, "mkdir -p " + ROOT + " && useradd --system --user-group --shell /usr/sbin/nologin hohenheim"
                + " && bash /root/install-host.sh --helper-only --volume-root " + ROOT + " >/dev/null", 300);
            lap("machines");

            // 0. Samba through the helper, as Install what is missing runs it; two shared folders made as the
            //    volume-group and volume-share arms make them; the app's image fetched for step 3.
            assertThat(in(server, PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.Verb.PROGRAMS_INSTALL,
                "smbd", "smbcontrol", "pdbedit", "testparm"), 600)).as("step 0: Samba installed")
                .contains("installed smbd");
            String helper = PrivilegedHelper.PATH;
            in(server, "for f in Films Music; do mkdir -p " + ROOT + "/shared/$f && g=$(" + helper
                + " volume-group " + ROOT + "/shared/$f claim) && " + helper + " volume-share " + ROOT
                + "/shared/$f $g || exit 1; done; docker pull -q alpine:3.21 >/dev/null", 300);
            int films = Integer.parseInt(in(server, "stat -c %g " + ROOT + "/shared/Films", 30).trim());
            int music = Integer.parseInt(in(server, "stat -c %g " + ROOT + "/shared/Music", 30).trim());
            lap("samba");

            String alice = ntHash("alice-secret-1");
            String bob = ntHash("bob-secret-2");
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
            assertThat(serving.write(both)).as("step 1: nothing closed").isEmpty();
            ServedState read = serving.read();
            assertThat(both.inForce(read)).as("step 1: in force: " + read).isTrue();
            assertThat(read.accounts().stream().map(account -> account.name() + " " + account.uid()).toList())
                .as("step 1: numbered from the helper's window").containsExactly("kalice 9001", "kbob 9002");
            assertThat(in(server, "ss -ltnH | awk '{ print $4 }' | grep -E ':(445|139)$'", 30).trim())
                .as("step 1: 445 on the served address alone").isEqualTo("10.231.0.2:445");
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
            assertThat(serving.write(alone)).as("step 4: Music closed").containsExactly("Music");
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
            assertThat(serving.write(reading)).as("step 4b: Music closed").containsExactly("Music");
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
            assertThat(serving.write(ServedState.NOTHING)).as("step 6: both closed")
                .containsExactlyInAnyOrder("Films", "Music");
            door.removeServerDoor();
            assertThat(serving.read()).as("step 6: nothing in force").isEqualTo(ServedState.NOTHING);
            assertThat(in(server, "systemctl is-active smbd || true; getent passwd kalice || true;"
                + " getent group hohenheim-" + music + " || true; nft list chain inet " + WorkloadNetworkPolicy.table()
                + " " + WorkloadNetworkPolicy.SERVER_DOOR + " >/dev/null 2>&1 && echo door || true", 30).trim())
                .as("step 6: nothing left").isEqualTo("inactive");
            lap("withdrawn");
        } finally {
            SECONDS.add("whole " + (System.nanoTime() - started) / 1_000_000_000L + " s");
        }
    }

    @AfterAll
    static void tearDown() {
        if (prefix == null) {
            return;
        }
        System.out.println("S3 SECONDS " + prefix + ": " + String.join(", ", SECONDS));
        for (String machine : List.of("srv", "cli", "out")) {
            quietly("incus", "delete", "--force", prefix + "-" + machine);
        }
        quietly("iptables", "-D", "DOCKER-USER", "-i", prefix + "n", "-j", "ACCEPT");
        quietly("iptables", "-D", "DOCKER-USER", "-o", prefix + "n", "-j", "ACCEPT");
        quietly("incus", "network", "delete", prefix + "n");
        try {
            String left = daystrom.hostCommand("incus", "list", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("incus", "network", "list", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("iptables", "-S", "DOCKER-USER");
            System.out.println("S3 LEFT " + prefix + ": " + (left.contains(prefix) ? "SOMETHING: " + left : "nothing"));
        } catch (IOException unread) {
            System.out.println("S3 LEFT " + prefix + ": not read - " + unread.getMessage());
        }
    }

    /** @return the NT hash of a password: MD4 of its UTF-16LE bytes, as Samba checks it */
    private static @NonNull String ntHash(@NonNull String password) {
        byte[] bytes = password.getBytes(StandardCharsets.UTF_16LE);
        MD4Digest md4 = new MD4Digest();
        md4.update(bytes, 0, bytes.length);
        byte[] hash = new byte[md4.getDigestSize()];
        md4.doFinal(hash, 0);
        return HexFormat.of().formatHex(hash);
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
