package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Throwaway Debian virtual machines of the live Incus host made in seconds from a kept machine prepared once by their
 * recipe, and the removal of every machine and drive of a fixture whose maker is gone.
 *
 * AIDEV-NOTE: the kept machine is a STOPPED INSTANCE ({@code <prefix>-img-<recipe hash>}) in the host's Btrfs pool,
 * never a published Incus image: an image is a tarball on the host's root filesystem (Daystrom's has about 4 GB free),
 * and DiskPoolLiveTest and AreaStorageLiveTest delete every image that appeared during their run. A copy of it is a
 * Btrfs snapshot (0.4 s, measured 2026-12-17), booted to its agent in about 20 s. Only a machine whose preparation
 * ended is renamed to the kept name, so a half-made one is never copied; two runs preparing the same recipe at once
 * both finish, the rename of the second fails and it removes its own.
 *
 * AIDEV-NOTE: every machine and drive made here carries its fixture, its maker (this computer, this JVM's pid and its
 * start) and when it was made, as Incus {@code user.hoh.*} keys. A class sweeps, before it makes its own, every one of
 * its fixture whose maker is gone: by the process table for a maker on this computer (a pid alive with another start
 * is gone too), only past {@link #FOREIGN} for one of another computer. A cut-off run's JVM also removes its machines
 * as it ends ({@link #removeAtExit}).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class KeptMachines {

    /** The image every kept machine is prepared from. */
    private static final String BASE = "images:debian/13";

    private static final String FIXTURE = "user.hoh.fixture";
    private static final String MAKER = "user.hoh.maker";
    private static final String MADE = "user.hoh.made";
    private static final String RECIPE = "user.hoh.recipe";
    private static final String USED = "user.hoh.used";

    /** A kept machine of another recipe not copied for this long is removed. */
    private static final Duration UNUSED = Duration.ofMinutes(30);

    /** A machine of another computer's maker, which this one cannot ask about, is left this long: past any run. */
    private static final Duration FOREIGN = Duration.ofHours(2);

    /** How long a run waits for the kept machine another living run prepares. */
    private static final Duration PREPARING = Duration.ofMinutes(10);

    private static final long GIB = 1L << 30;

    /** Room preparing needs: the base image's download on the root filesystem, the machine in the pool. */
    private static final long ROOT_TO_PREPARE = GIB;
    private static final long POOL_TO_PREPARE = 4 * GIB;

    /** Room a copy needs in the pool: what it and its drives write beside the kept machine. */
    private static final long POOL_PER_MACHINE = 2 * GIB;

    private static final String POOL = "default";
    private static final String POOL_PATH = "/var/lib/incus/storage-pools/" + POOL;

    /** This JVM as a maker: its computer, pid and start. */
    private static final String SELF = maker();

    /** Machines and drives this JVM made and has not removed, for the exit removal. */
    private static final Map<String, LiveIncusHost> HELD = new ConcurrentHashMap<>();

    static {
        // AIDEV-NOTE: a raw Thread on purpose: addShutdownHook takes an unstarted Thread, the one exception
        // protoblast's JobRunner rule names; the JVM, not a runner, starts it at exit.
        Runtime.getRuntime().addShutdownHook(new Thread(KeptMachines::removeAtExit, "kept-machines-exit-removal"));
    }

    private KeptMachines() {
    }

    /** The work done in a machine being prepared, after its packages and images, while it runs. */
    public interface Preparing {
        void prepare(@NonNull String guest) throws Exception;
    }

    /**
     * What a kept machine is made of.
     *
     * @param prefix     the fixture's own prefix, every machine and drive it makes named with it: the fixture
     * @param packages   the Debian packages installed
     * @param images     the Docker images pulled
     * @param preparedBy what {@code prepare} makes, as text: a change of it is a new recipe
     * @param prepare    the work done last
     */
    public record Recipe(@NonNull String prefix, @NonNull String packages, @NonNull List<String> images,
                         @NonNull String preparedBy, @NonNull Preparing prepare) {

        /** @return the script that installs the packages and pulls the images, then readies it for copies */
        String script() {
            StringBuilder script = new StringBuilder("set -e; apt-get update -qq; DEBIAN_FRONTEND=noninteractive"
                + " apt-get install -y -qq --no-install-recommends " + this.packages + " >/dev/null");
            for (String image : this.images) {
                script.append("; docker pull -q ").append(image).append(" >/dev/null");
            }
            return script.toString();
        }

        /** @return the recipe's content hash: the base, the script, what prepare makes and how it is left */
        String hash() {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest((BASE + "\n" + script() + "\n"
                    + this.preparedBy + "\n" + LEFT).getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest, 0, 6);
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        /** @return the kept machine's name */
        String kept() {
            return this.prefix + "-img-" + hash();
        }
    }

    /**
     * How a prepared machine is left for its copies: no package lists, and no machine id, so each copy makes its own
     * (a copy with its template's id would ask DHCP for the same address as every other copy).
     */
    private static final String LEFT = "apt-get clean; rm -rf /var/lib/apt/lists/*; : > /etc/machine-id;"
        + " rm -f /var/lib/dbus/machine-id; fstrim -a >/dev/null 2>&1 || true";

    /**
     * Removes every machine and drive of the recipe's fixture whose maker is gone, and every kept machine of another
     * recipe of it not copied for {@link #UNUSED}; a machine in use by a living run is never a candidate.
     *
     * @return what was removed, "nothing left" when nothing was
     */
    public static @NonNull String sweep(@NonNull LiveIncusHost host, @NonNull Recipe recipe) throws IOException {
        List<String> removed = new ArrayList<>();
        Instant now = Now.instant();
        for (Machine machine : machines(host, recipe.prefix())) {
            boolean kept = machine.name().startsWith(recipe.prefix() + "-img-");
            if (kept ? !machine.name().equals(recipe.kept()) && machine.used().plus(UNUSED).isBefore(now)
                    : gone(machine.maker(), machine.made(), now)) {
                host.hostCommand(300, "incus", "delete", "--force", machine.name());
                removed.add(machine.name() + (kept ? " (kept, another recipe)" : " (" + machine.maker() + ")"));
            }
        }
        for (String line : host.hostCommand("incus", "storage", "volume", "list", POOL, "-f", "csv", "-c", "tn")
                .split("\n")) {
            String[] cells = line.strip().split(",", 2);
            if (cells.length != 2 || !"custom".equals(cells[0]) || !cells[1].startsWith(recipe.prefix() + "-")) {
                continue;
            }
            String maker = host.hostCommand("incus", "storage", "volume", "get", POOL, cells[1], MAKER);
            if (!maker.isBlank() && gone(maker, instant(host.hostCommand("incus", "storage", "volume", "get", POOL,
                    cells[1], MADE)), now)) {
                host.hostCommand(120, "incus", "storage", "volume", "delete", POOL, cells[1]);
                removed.add("drive " + cells[1] + " (" + maker + ")");
            }
        }
        return removed.isEmpty() ? "nothing left" : String.join(", ", removed);
    }

    /**
     * Launches a machine copied from the recipe's kept machine, preparing that first when there is none, with a
     * block drive of that size per name (its volume {@code <guest>-<drive>}, its serial {@code incus_<drive>}), once
     * its system finished starting; removed by {@link #remove}.
     *
     * @return what it took: whether the kept machine was there, prepared or waited for, and the seconds
     * @throws IllegalStateException in words when the host has no room for it
     */
    public static @NonNull String launch(@NonNull LiveIncusHost host, @NonNull String guest, @NonNull Recipe recipe,
                                         @NonNull String memory, @NonNull String driveSize,
                                         @NonNull String... drives) throws Exception {
        long began = System.nanoTime();
        String how = ready(host, recipe);
        requireRoom(host, 0, POOL_PER_MACHINE, "a machine copied from " + recipe.kept());
        List<String> copy = new ArrayList<>(List.of("incus", "copy", recipe.kept(), guest, "--instance-only", "-c",
            "limits.memory=" + memory));
        copy.addAll(tags(recipe.prefix(), "-c"));
        HELD.put(guest, host);
        // Stamped before the copy: a sweep of another recipe's runs leaves a kept machine just used alone.
        host.hostCommand(60, "incus", "config", "set", recipe.kept(), USED + "=" + Now.instant().getEpochSecond());
        host.hostCommand(300, copy.toArray(String[]::new));
        for (String drive : drives) {
            List<String> create = new ArrayList<>(List.of("incus", "storage", "volume", "create", POOL,
                guest + "-" + drive, "--type=block", "size=" + driveSize));
            create.addAll(tags(recipe.prefix(), null));
            HELD.put(guest + "-" + drive, host);
            host.hostCommand(120, create.toArray(String[]::new));
            host.hostCommand(120, "incus", "storage", "volume", "attach", POOL, guest + "-" + drive, guest, drive);
        }
        started(host, guest);
        return how + ", up in " + (System.nanoTime() - began) / 1_000_000L + " ms";
    }

    /**
     * Deletes a machine and its drives, whatever of them is there; never throws.
     *
     * @return what of them the host still lists, "nothing" when it lists none
     */
    public static @NonNull String remove(@NonNull LiveIncusHost host, @NonNull String guest,
                                         @NonNull String... drives) {
        List<String> volumes = new ArrayList<>();
        for (String drive : drives) {
            volumes.add(guest + "-" + drive);
        }
        String left = host.removeGuest(guest, volumes.toArray(String[]::new));
        HELD.remove(guest);
        volumes.forEach(HELD::remove);
        return left;
    }

    /** @return how the kept machine of the recipe came to be there: found, waited for, or prepared here */
    private static @NonNull String ready(@NonNull LiveIncusHost host, @NonNull Recipe recipe) throws Exception {
        String kept = recipe.kept();
        if (exists(host, kept)) {
            return "kept machine " + kept + " found";
        }
        String preparing = recipe.prefix() + "-prep-" + recipe.hash() + "-";
        Instant now = Now.instant();
        boolean another = machines(host, recipe.prefix()).stream().anyMatch(machine -> machine.name()
            .startsWith(preparing) && !gone(machine.maker(), machine.made(), now));
        if (another) {
            long began = System.nanoTime();
            Poll.until("the kept machine " + kept + " another run prepares", PREPARING, Duration.ofSeconds(5),
                () -> exists(host, kept) || machines(host, recipe.prefix()).stream().noneMatch(machine ->
                    machine.name().startsWith(preparing)));
            if (exists(host, kept)) {
                return "kept machine " + kept + " waited for " + (System.nanoTime() - began) / 1_000_000L + " ms";
            }
        }
        return prepare(host, recipe, preparing + UUID.randomUUID().toString().substring(0, 6));
    }

    /** @return what preparing the kept machine took and the room it takes */
    private static @NonNull String prepare(@NonNull LiveIncusHost host, @NonNull Recipe recipe,
                                           @NonNull String machine) throws Exception {
        String kept = recipe.kept();
        requireRoom(host, ROOT_TO_PREPARE, POOL_TO_PREPARE, "preparing " + kept);
        long began = System.nanoTime();
        boolean renamed = false;
        List<String> init = new ArrayList<>(List.of("incus", "init", BASE, machine, "--vm", "-c", "limits.cpu=2",
            "-c", "limits.memory=1GiB", "-c", "security.secureboot=false", "-c", RECIPE + "=" + recipe.hash()));
        init.addAll(tags(recipe.prefix(), "-c"));
        HELD.put(machine, host);
        try {
            host.hostCommand(900, init.toArray(String[]::new));
            started(host, machine);
            host.guestRun(machine, recipe.script(), 900);
            recipe.prepare().prepare(machine);
            host.guestRun(machine, LEFT, 300);
            host.hostCommand(300, "incus", "stop", machine);
            try {
                host.hostCommand(60, "incus", "rename", machine, kept);
                renamed = true;
            } catch (IOException taken) {
                if (!exists(host, kept)) {
                    throw taken;
                }
            }
        } finally {
            if (!renamed) {
                host.removeGuest(machine);
            }
            HELD.remove(machine);
        }
        return "kept machine " + kept + (renamed ? " prepared" : " prepared by another run meanwhile") + " in "
            + (System.nanoTime() - began) / 1_000_000L + " ms, taking " + host.hostCommand("sh", "-c",
            HostShell.quote("du -sh " + POOL_PATH + "/virtual-machines/" + kept + " | cut -f1")) + " of the pool";
    }

    /** Starts a machine and waits for its agent, then for its system to finish starting (its Docker daemon too). */
    private static void started(@NonNull LiveIncusHost host, @NonNull String guest) throws IOException {
        host.hostCommand(120, "incus", "start", guest);
        host.hostCommand(330, "timeout", "300", "incus", "wait", guest, "agent", "--interval", "1");
        host.guestRun(guest, "timeout 120 systemctl is-system-running --wait >/dev/null 2>&1 || true", 150);
    }

    /** @throws IllegalStateException in words when the host's root or pool has less room than asked */
    private static void requireRoom(@NonNull LiveIncusHost host, long root, long pool, @NonNull String what)
            throws IOException {
        String[] free = host.hostCommand("df", "--output=avail", "-B1", "/", POOL_PATH).split("\n");
        long rootFree = Long.parseLong(free[free.length - 2].strip());
        long poolFree = Long.parseLong(free[free.length - 1].strip());
        if (rootFree < root || poolFree < pool) {
            throw new IllegalStateException("No room on " + host.trustTarget() + " for " + what + ": it needs "
                + root / GIB + " GiB on / and " + pool / GIB + " GiB in the Incus pool, which have "
                + rootFree / (GIB / 10) / 10.0 + " and " + poolFree / (GIB / 10) / 10.0 + " GiB free");
        }
    }

    /** One machine of a fixture as the host lists it. */
    private record Machine(@NonNull String name, @NonNull String maker, @NonNull Instant made,
                           @NonNull Instant used) {
    }

    /** @return every machine the host lists of the fixture, by its keys; one without a maker was made by no run */
    private static @NonNull List<Machine> machines(@NonNull LiveIncusHost host, @NonNull String prefix) {
        List<Machine> machines = new ArrayList<>();
        String listed;
        try {
            listed = host.hostCommand("incus", "list", "-f", "csv", "-c", "n," + FIXTURE + "," + MAKER + ","
                + MADE + "," + USED);
        } catch (IOException unread) {
            throw new IllegalStateException("the machines of " + prefix + " could not be listed", unread);
        }
        for (String line : listed.split("\n")) {
            String[] cells = line.strip().split(",", -1);
            if (cells.length == 5 && prefix.equals(cells[1]) && !cells[2].isBlank()) {
                Instant made = instant(cells[3]);
                machines.add(new Machine(cells[0], cells[2], made, cells[4].isBlank() ? made : instant(cells[4])));
            }
        }
        return machines;
    }

    private static boolean exists(@NonNull LiveIncusHost host, @NonNull String name) {
        try {
            return List.of(host.hostCommand("incus", "list", "-f", "csv", "-c", "n").split("\n")).contains(name);
        } catch (IOException unread) {
            throw new IllegalStateException("the machines could not be listed", unread);
        }
    }

    /**
     * @return whether the maker of a machine is gone: on this computer when no process runs with its pid, or one with
     *         another start; of another computer, or a maker not read, only once {@link #FOREIGN} passed since it
     *         was made; never when the process's start cannot be read
     */
    private static boolean gone(@NonNull String maker, @NonNull Instant made, @NonNull Instant now) {
        String[] parts = maker.split("/");
        if (parts.length != 3 || !parts[0].equals(SELF.split("/")[0]) || !parts[1].matches("[0-9]+")
                || !parts[2].matches("[0-9]+")) {
            return made.plus(FOREIGN).isBefore(now);
        }
        Optional<ProcessHandle> process = ProcessHandle.of(Long.parseLong(parts[1]));
        if (process.isEmpty()) {
            return true;
        }
        Optional<Instant> start = process.get().info().startInstant();
        // The start is read from the process table in clock ticks: the maker's own reading may differ by a tick.
        return start.isPresent() && Math.abs(start.get().toEpochMilli() - Long.parseLong(parts[2])) > 1000;
    }

    /** @return the keys a machine or drive is made with, each after {@code flag} when one is given */
    private static @NonNull List<String> tags(@NonNull String prefix, String flag) {
        List<String> tags = new ArrayList<>();
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put(FIXTURE, prefix);
        keys.put(MAKER, SELF);
        keys.put(MADE, String.valueOf(Now.instant().getEpochSecond()));
        keys.forEach((key, value) -> {
            if (flag != null) {
                tags.add(flag);
            }
            tags.add(key + "=" + value);
        });
        return tags;
    }

    /** What an unreadable time is taken as: far ahead, so nothing is old by it. */
    private static final Instant UNREAD = Instant.parse("9999-01-01T00:00:00Z");

    /** @return an instant written as epoch seconds; an unreadable one as far ahead, so nothing is old by it */
    private static @NonNull Instant instant(@NonNull String seconds) {
        try {
            return Instant.ofEpochSecond(Long.parseLong(seconds.strip()));
        } catch (NumberFormatException unreadable) {
            return UNREAD;
        }
    }

    /** @return this JVM as a maker: {@code <computer>/<pid>/<start in epoch milliseconds>} */
    private static @NonNull String maker() {
        String computer;
        try {
            computer = InetAddress.getLocalHost().getHostName();
        } catch (IOException unnamed) {
            computer = "unknown";
        }
        ProcessHandle self = ProcessHandle.current();
        return computer + "/" + self.pid() + "/" + self.info().startInstant().map(Instant::toEpochMilli)
            .orElse(0L);
    }

    /** As this JVM ends, removes every machine and drive it made and did not remove: a run cut off. */
    static void removeAtExit() {
        // A machine before its drives: a drive still attached is not removed.
        List<String> names = new ArrayList<>(HELD.keySet());
        names.sort(Comparator.comparingInt(String::length));
        for (String name : names) {
            LiveIncusHost host = HELD.get(name);
            if (host == null) {
                continue;
            }
            try {
                host.hostCommand(20, "sh", "-c", HostShell.quote("incus delete --force " + name
                    + " 2>/dev/null || incus storage volume delete " + POOL + " " + name + " 2>/dev/null || true"));
                System.out.println("=== exit removal of " + name);
            } catch (IOException left) {
                System.out.println("=== exit removal of " + name + " failed: " + left.getMessage());
            }
        }
    }
}
