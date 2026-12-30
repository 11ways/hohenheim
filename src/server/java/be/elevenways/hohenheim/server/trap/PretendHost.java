package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.time.Instant;

/**
 * The made-up machine the trap shows: a small file server on an older Debian.
 *
 * AIDEV-NOTE: every name, address, version and path in here is invented. Nothing is ever read from the machine the
 * trap runs on, and nothing here may name one of ours or the versions ours run.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendHost {

    static final String NAME = "files01";
    static final String KERNEL = "6.1.0-28-amd64";
    static final String BUILD = "#1 SMP PREEMPT_DYNAMIC Debian 6.1.119-1 (2024-11-22)";
    static final String ADDRESS = "10.0.2.15";
    static final String GATEWAY = "10.0.2.2";
    static final int PROCESSORS = 2;
    static final int MEMORY_KB = 4_018_212;
    static final int MEMORY_FREE_KB = 1_204_876;

    static final String GREETING = "Linux " + NAME + " " + KERNEL + " " + BUILD + " x86_64\n\n"
        + "The programs included with the Debian GNU/Linux system are free software;\n"
        + "the exact distribution terms for each program are described in the\n"
        + "individual files in /usr/share/doc/*/copyright.\n\n"
        + "Debian GNU/Linux comes with ABSOLUTELY NO WARRANTY, to the extent\n"
        + "permitted by applicable law.\n";

    /** Up since a while before the trap started. */
    private static final Instant STARTED = Now.instant().minus(Duration.ofDays(41).plusHours(7).plusMinutes(13));

    private PretendHost() {
    }

    static @NonNull Duration up() {
        return Duration.between(STARTED, Now.instant());
    }

    static @NonNull String cpuinfo() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < PROCESSORS; i++) {
            text.append("processor\t: ").append(i).append("\nvendor_id\t: GenuineIntel\ncpu family\t: 6\n")
                .append("model\t\t: 85\nmodel name\t: Intel(R) Xeon(R) CPU E5-2670 v3 @ 2.30GHz\nstepping\t: 7\n")
                .append("cpu MHz\t\t: 2194.843\ncache size\t: 14080 KB\ncpu cores\t: ").append(PROCESSORS)
                .append("\nflags\t\t: fpu vme de pse tsc msr pae mce cx8 apic sep mtrr pge mca cmov pat clflush mmx")
                .append(" fxsr sse sse2 ht syscall nx rdtscp lm\nbogomips\t: 4389.68\n\n");
        }
        return text.toString();
    }

    static @NonNull String meminfo() {
        return "MemTotal:        " + MEMORY_KB + " kB\nMemFree:         " + MEMORY_FREE_KB
            + " kB\nMemAvailable:    2790144 kB\nBuffers:          112640 kB\nCached:          1482752 kB\n"
            + "SwapTotal:        998396 kB\nSwapFree:         998396 kB\n";
    }
}
