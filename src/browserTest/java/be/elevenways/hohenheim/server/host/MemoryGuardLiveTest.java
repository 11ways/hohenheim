package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.test.host.LiveIncusHost;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The memory guard on a real kernel, in the state Kumulus froze in on 2026-12-29: one throwaway Incus virtual machine
 * of 2 GB whose small swap is full, whose memory is nearly all anonymous and whose programs need more file pages than
 * the rest holds, so that the kernel goes on reclaiming and ends nothing. An app at its own limit ends nothing either;
 * the frozen machine ends processes of the app farthest above its reservation, one at a time, while sshd answers.
 *
 * AIDEV-NOTE: it fills a machine's memory. The virtual machine cannot take more than its 2 GB from its host, and what
 * it reads and writes there is limited on its root device: only on a host its owner chose, at a moment he chose. It
 * asks for the SECOND enrolled host, never the first: that one lives on a machine people work on. The apps
 * are cgroups made by hand under the names Incus gives (lxc.payload.<handle>), as the guard reads nothing else of them.
 *
 * AIDEV-NOTE: the guard is held still (SIGSTOP) for 80 seconds, by which the swap is full. While it still fills,
 * allocations stall too, and a guard that went by that alone passed here and would have watched Kumulus stand still.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class MemoryGuardLiveTest {

    /**
     * "anon MB" holds that much and keeps every page of it in use, so that what is put out comes back at once; "files
     * N" is N processes that map every file of /srv/files and read them at random, as programs do their own pages.
     */
    private static final String LOAD = """
        import mmap, os, random, sys, time
        if sys.argv[1] == "anon":
            size = int(sys.argv[2]) << 20
            held, block = mmap.mmap(-1, size, flags=mmap.MAP_PRIVATE | mmap.MAP_ANONYMOUS), os.urandom(4096)
            for at in range(0, size, 4096):
                held[at:at + 4096] = block
            while True:
                for at in range(0, size, 4096):
                    held[at] = 121
                time.sleep(0.5)
        for _ in range(int(sys.argv[2]) - 1):
            if os.fork() == 0:
                break
        random.seed(os.getpid())
        maps = [mmap.mmap(os.open(f.path, os.O_RDONLY), 0, prot=mmap.PROT_READ) for f in os.scandir("/srv/files")]
        while True:
            one = random.choice(maps)
            at = random.randrange(0, len(one) - 65536)
            for page in range(at, at + 65536, 4096):
                one[page]
        """;

    /**
     * Holds the guard still for $1 seconds, its own memory locked, and lets it go on; says in /root/frozen how the last
     * twenty of them were: the share all work stood still, the stalled allocations, the kernel's kills, the free swap.
     */
    private static final String WAKE = """
        use strict; use warnings;
        sub slurp { open(my $in, '<', $_[0]) or return ''; local $/; my $text = <$in>; close $in; return $text // ''; }
        sub now {
            my %now = slurp('/proc/vmstat') =~ /^(\\w+) (\\d+)$/mg;
            ($now{full}) = slurp('/proc/pressure/memory') =~ /^full .*total=(\\d+)/m;
            ($now{swap}) = slurp('/proc/meminfo') =~ /^SwapFree:\\s+(\\d+)/m;
            ($now{at}) = split / /, slurp('/proc/uptime');
            $now{stalls} = 0;
            $now{stalls} += $now{$_} for grep { /^allocstall_/ } keys %now;
            return \\%now;
        }
        my ($pid) = `systemctl show -p MainPID --value hohenheim-memory-guard` =~ /^([1-9]\\d*)$/ or die;
        now();
        syscall(151, 3) == 0 && kill('STOP', $pid) or die;
        my $end = time + shift;
        sleep 1 while time < $end - 20;
        my $first = now();
        sleep 1 while time < $end;
        my $last = now();
        kill('CONT', $pid);
        open(my $out, '>', '/root/frozen') or die;
        printf {$out} "full %.2f stalls %d kills %d swapfree %d\\n", ($last->{full} - $first->{full}) / 1e6
            / ($last->{at} - $first->{at}), $last->{stalls} - $first->{stalls}, $last->{oom_kill}, $last->{swap} >> 10;
        """;

    private static LiveIncusHost host;
    private static String guest;
    private static HostShell root;

    @Test
    void aMachineStandingStillForMemoryEndsOneProcessAndStaysUsable() throws Exception {
        host = LiveIncusHost.requireSecondary();
        guest = "mg-" + UUID.randomUUID().toString().substring(0, 8);
        host.hostCommand(600, "incus", "launch", "images:debian/13", guest, "--vm", "-c", "limits.memory=2GiB", "-c",
            "limits.cpu=2", "-c", "security.secureboot=false", "-d", "root,limits.read=60MB", "-d",
            "root,limits.write=40MB");
        root = host.guestShell(guest);
        host.hostCommand(330, "timeout", "300", "incus", "wait", guest, "agent", "--interval", "2");
        host.guestRun(guest, "for i in $(seq 30); do ip -4 route | grep -q default && break; sleep 1; done;"
            + " apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends"
            + " openssh-server openssh-client sudo iproute2 python3 >/dev/null && mkdir -p /srv/hoh-volumes /srv/files"
            + " && for i in $(seq 24); do head -c 32M /dev/urandom > /srv/files/$i || exit 1; done"
            + " && fallocate -l 512M /swap && chmod 600 /swap && mkswap -q /swap && swapon /swap"
            + " && ssh-keygen -q -t ed25519 -N '' -f /root/key && mkdir -p /root/.ssh"
            + " && cp /root/key.pub /root/.ssh/authorized_keys", 600);
        host.installHelper(guest, "--volume-root /srv/hoh-volumes");
        host.guestRun(guest, "cat > /root/load.py <<'LOAD'\n" + LOAD + "LOAD\ncat > /root/wake.pl <<'WAKE'\n" + WAKE
            + "WAKE\n", 30);

        // 1. The guard runs, and the kernel says sshd and the slice above it keep their part.
        String kept = arm("app\t1\tincus\tcapped\t" + mb(100) + "\napp\t2\tincus\tquiet\t" + mb(100)
            + "\napp\t3\tincus\tgreedy\t" + mb(200) + "\n");
        assertThat(kept).as("step 1").contains(MemoryGuard.RUNS_LINE).containsPattern("kept ssh\\.service [1-9]\\d*\\n")
            .containsPattern("kept system\\.slice [1-9]\\d*\\n").containsPattern("kept user\\.slice [1-9]\\d*\\n")
            .containsPattern("kept init\\.scope [1-9]\\d*\\n");

        // 2. An app that thrashes at its own limit, with the machine's memory free: a minute long nothing is ended,
        //    as it is the app and not the machine that looks for memory (pgscan_kswapd and pgscan_direct).
        start("capped", "echo " + mb(200) + " > $g/memory.max", "python3 /root/load.py anon 400");
        String waited = host.guestRun(guest, "sleep 60; cat /proc/pressure/memory; grep pgscan /proc/vmstat", 90);
        assertThat(state()).as("step 2: nothing ended; " + waited).doesNotContain(MemoryGuard.EVENT + "\t");
        assertThat(alive("capped", "python3")).as("step 2: nor is an end still untold").isEqualTo("1");
        host.guestRun(guest, "echo 1 > /sys/fs/cgroup/lxc.payload.capped/cgroup.kill; rm -f /root/logins", 30);

        // 3. The state Kumulus froze in, the guard held still: all work stands still, the swap is full, the kernel ends
        //    nothing. One app reads files and holds next to nothing, the other holds nearly all of the memory.
        // AIDEV-NOTE: the cache is dropped first, so that the app itself reads its files: this shell wrote them, inside
        // system.slice, whose part is kept, and as long as they stand there the wait counts as the disk's (full 0.2).
        host.guestRun(guest, "sync; echo 3 > /proc/sys/vm/drop_caches; systemd-run -q --unit wake"
            + " -p LimitMEMLOCK=infinity -p CPUSchedulingPolicy=rr"
            + " -p CPUSchedulingPriority=20 -p OOMScoreAdjust=-1000 perl /root/wake.pl 80", 30);
        start("quiet", "true", "python3 /root/load.py files 32");
        start("greedy", "true", "for i in 1 2 3 4 5; do python3 /root/load.py anon 375 & done; true");
        String ended = host.guestRun(guest, "for i in $(seq 120); do [ -s /var/lib/hohenheim-memory-guard/events ]"
            + " && break; sleep 2; done; cat /root/frozen /var/lib/hohenheim-memory-guard/events; dmesg"
            + " | grep -c 'Out of memory' || true", 300);
        assertThat(ended).as("step 3: it stood still")
            .containsPattern("full (?:0\\.[4-9]|1\\.)\\d+ stalls \\d+ kills 0 swapfree 1?\\d\\n");

        // 4. Let go on, the guard ends processes of the greedy app alone, and as few as let the machine move again; the
        //    first process of that app and all of the other live on, and the kernel still ended nothing.
        List<String> events = ended.lines().filter(line -> line.startsWith("event\t")).toList();
        assertThat(events).as("step 4: the greedy app's processes, each seen gone: " + ended).hasSizeBetween(1, 3)
            .allSatisfy(event -> assertThat(event).matches("event\\t\\d+\\tended\\t3\\t\\d+\\tpython3\\t.*"));
        assertThat(ended.lines().toList().getLast()).as("step 4: the kernel ended nothing").isEqualTo("0");
        assertThat(alive("greedy", "sh")).as("step 4: its first process lives").isEqualTo("1");
        assertThat(alive("greedy", "python3")).as("step 4: and what was not ended").isEqualTo("" + (5 - events.size()));
        assertThat(alive("quiet", "python3")).as("step 4: the other app is whole").isEqualTo("32");

        // 5. While it stood still sshd let everybody in: the logins of start() above, each timed.
        String logins = host.guestRun(guest, "cat /root/logins", 30);
        assertThat(logins.lines()).as("step 5: every login within 30 s: " + logins).hasSizeGreaterThan(20)
            .allSatisfy(took -> assertThat(Integer.parseInt(took)).isLessThan(30));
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

    /** @return how many processes of that name an app runs */
    private static @NonNull String alive(@NonNull String handle, @NonNull String name) {
        return host.guestRun(guest, "for p in $(cat /sys/fs/cgroup/lxc.payload." + handle + "/cgroup.procs); do"
            + " cat /proc/$p/comm; done | grep -cx " + name + " || true", 30);
    }

    private static @NonNull String arm(@NonNull String apps) {
        HostShell.Result told = root.run("printf '%s' " + HostShell.quote(apps) + " | " + PrivilegedHelper.throughHelper(
            root, PrivilegedHelper.Verb.MEMORY_GUARD, "write", MachineSwitch.ON, "0"), 120);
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
