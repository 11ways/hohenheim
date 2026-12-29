package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.test.host.LiveIncusHost;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The memory guard on a real kernel: one throwaway Incus virtual machine of 2 GB with its own swap, which fills only
 * itself. An app at its own limit ends nothing; the machine standing still ends one process, of the app farthest above
 * its reservation, while sshd answers.
 *
 * AIDEV-NOTE: it fills a machine's memory. The virtual machine cannot take more than its 2 GB from its host, but its
 * swap is written to that host's disk for some minutes: only on a host its owner chose, at a moment he chose. The apps
 * are cgroups made by hand under the names Incus gives (lxc.payload.<handle>), as the guard reads nothing else of them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class MemoryGuardLiveTest {

    /** Holds $1 MB and keeps every page of it in use, so that what is put out comes back at once. */
    private static final String HOG = "my $n = shift; my $x = \"x\" x ($n * 1048576);"
        + " while (1) { for (my $i = 0; $i < length($x); $i += 4096) { substr($x, $i, 1) = \"y\" } }";

    private static LiveIncusHost host;
    private static String guest;
    private static HostShell root;

    @Test
    void aMachineStandingStillForMemoryEndsOneProcessAndStaysUsable() throws Exception {
        host = LiveIncusHost.requirePrimary();
        guest = "mg-" + UUID.randomUUID().toString().substring(0, 8);
        host.hostCommand(600, "incus", "launch", "images:debian/13", guest, "--vm", "-c", "limits.memory=2GiB", "-c",
            "limits.cpu=2", "-c", "security.secureboot=false");
        root = host.guestShell(guest);
        host.hostCommand(330, "timeout", "300", "incus", "wait", guest, "agent", "--interval", "2");
        host.guestRun(guest, "for i in $(seq 30); do ip -4 route | grep -q default && break; sleep 1; done;"
            + " apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends"
            + " openssh-server openssh-client sudo iproute2 >/dev/null && mkdir -p /srv/hoh-volumes"
            + " && fallocate -l 3G /swap && chmod 600 /swap && mkswap -q /swap && swapon /swap"
            + " && ssh-keygen -q -t ed25519 -N '' -f /root/key && mkdir -p /root/.ssh"
            + " && cp /root/key.pub /root/.ssh/authorized_keys", 600);
        host.installHelper(guest, "--volume-root /srv/hoh-volumes");
        host.guestRun(guest, "cat > /root/hog.pl <<'HOG'\n" + HOG + "\nHOG", 30);

        // 1. The guard runs, and the kernel says sshd and the slice above it keep their part.
        String kept = arm("app\t1\tincus\tcapped\t" + mb(100) + "\napp\t2\tincus\tquiet\t" + mb(100)
            + "\napp\t3\tincus\tgreedy\t" + mb(200) + "\n");
        assertThat(kept).as("step 1").contains(MemoryGuard.RUNS_LINE).containsPattern("kept ssh\\.service [1-9]\\d*\\n")
            .containsPattern("kept system\\.slice [1-9]\\d*\\n").containsPattern("kept user\\.slice [1-9]\\d*\\n")
            .containsPattern("kept init\\.scope [1-9]\\d*\\n");

        // 2. An app that thrashes at its own limit, with the machine's memory free: a minute long nothing is ended,
        //    as the machine itself never had to stall (allocstall_*).
        start("capped", "echo " + mb(200) + " > $g/memory.max", "perl /root/hog.pl 500");
        String waited = host.guestRun(guest, "sleep 60; cat /proc/pressure/memory; grep allocstall /proc/vmstat", 90);
        assertThat(state()).as("step 2: nothing ended; " + waited).doesNotContain(MemoryGuard.EVENT + "\t");
        host.guestRun(guest, "echo 1 > /sys/fs/cgroup/lxc.payload.capped/cgroup.kill", 30);

        // 3. One app a little above its reservation, one that takes more than the machine has: the machine stands
        //    still, and within a minute the greedy one's child is ended, its first process and the other app live on.
        start("quiet", "true", "perl /root/hog.pl 150");
        start("greedy", "true", "perl /root/hog.pl 2600");
        String ended = host.guestRun(guest, "for i in $(seq 90); do grep -q . /var/lib/hohenheim-memory-guard/events"
            + " 2>/dev/null && break; sleep 1; done; cat /var/lib/hohenheim-memory-guard/events; cat /proc/pressure/memory",
            300);
        assertThat(ended).as("step 3: the greedy app's process, seen gone")
            .containsPattern("event\\t\\d+\\tended\\t3\\t\\d+\\tperl\\t");
        assertThat(ended.lines().filter(line -> line.startsWith("event\t"))).as("step 3: one process").hasSize(1);
        assertThat(alive("greedy")).as("step 3: its first process lives").isEqualTo("1");
        assertThat(alive("quiet")).as("step 3: the other app is whole").isEqualTo("2");

        // 4. While it stood still sshd let somebody in: the logins of start() below, each timed.
        String logins = host.guestRun(guest, "cat /root/logins", 30);
        assertThat(logins.lines()).as("step 4: every login within 20 s: " + logins).isNotEmpty()
            .allSatisfy(took -> assertThat(Integer.parseInt(took)).isLessThan(20));
    }

    /**
     * Starts an app: a shell as its first process, {@code hog} as its child, in the cgroup Incus would give it; and a
     * login over SSH every two seconds beside it, its seconds kept (99 for one refused).
     */
    private static void start(@NonNull String handle, @NonNull String limit, @NonNull String hog) {
        host.guestRun(guest, "g=/sys/fs/cgroup/lxc.payload." + handle + "; mkdir -p $g; " + limit + "; cat > /root/"
            + handle + ".sh <<'APP'\necho $$ > /sys/fs/cgroup/lxc.payload." + handle + "/cgroup.procs\n" + hog
            + " &\nwhile :; do sleep 5; done\nAPP\n"
            + "systemd-run -q --unit app-" + handle + " unshare --pid --fork sh /root/" + handle + ".sh;"
            + " systemctl is-active -q logins || systemd-run -q --unit logins sh -c 'while :; do s=$(date +%s);"
            + " if timeout 60 ssh -i /root/key -o StrictHostKeyChecking=no -o BatchMode=yes root@127.0.0.1 true;"
            + " then echo $(($(date +%s) - s)); else echo 99; fi >> /root/logins; sleep 2; done'", 60);
    }

    /** @return how many of an app's shell and hog run */
    private static @NonNull String alive(@NonNull String handle) {
        return host.guestRun(guest, "for p in $(cat /sys/fs/cgroup/lxc.payload." + handle + "/cgroup.procs); do"
            + " cat /proc/$p/comm; done | grep -c -e '^sh$' -e '^perl$' || true", 30);
    }

    private static @NonNull String arm(@NonNull String apps) {
        HostShell.Result told = root.run("printf '%s' " + HostShell.quote(apps) + " | " + PrivilegedHelper.throughHelper(
            root, PrivilegedHelper.Verb.MEMORY_GUARD, "write", MemoryGuard.ON, "0"), 120);
        assertThat(told.ok()).as(told.text()).isTrue();
        return told.text() + "\n";
    }

    private static @NonNull String state() {
        HostShell.Result told = root.run(PrivilegedHelper.throughHelper(root, PrivilegedHelper.Verb.MEMORY_GUARD,
            "state", "0"), 60);
        assertThat(told.ok()).as(told.text()).isTrue();
        return told.text();
    }

    private static long mb(long megabytes) {
        return megabytes * 1024 * 1024;
    }

    @AfterAll
    static void tearDown() {
        if (guest != null) {
            host.forceDelete(guest);
        }
    }
}
