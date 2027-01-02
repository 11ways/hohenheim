package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.hohenheim.server.host.system.SystemStarts;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a server is doing, read from its own kernel in one shell round trip a minute: processor counters, cores,
 * load, pressure, memory, network counters of its real cards, uptime, temperatures, the filesystems that matter and
 * every mounted btrfs filesystem's compression;
 * the memory part is stored as the {@link HostFact#MEM_AVAILABLE}, {@link HostFact#SWAP_TOTAL} and
 * {@link HostFact#SWAP_FREE} facts beside its memory total, and the figures worked out of two readings
 * ({@link Usage}, by {@code UsageCounting}) as one structured value under {@link #USAGE_KEY}.
 *
 * AIDEV-NOTE: the daemon's {@code /info} gives only the total, which is the budget apps are booked against; whether
 * the host is really short of memory only its kernel says. A host whose shell does not reach that machine (an Incus
 * host reached over its API alone) is not measured: its facts stay absent, which every reader takes as no news.
 *
 * AIDEV-NOTE: counters (processor, network) say nothing on their own: a share is the growth between two readings,
 * which UsageCounting keeps. Every part but the memory is optional: a kernel without pressure files, a machine
 * without sensors or a df that timed out leaves its part empty and the rest stands. The filesystems are read through
 * {@code timeout}, so a hung network mount costs the read its bound and nothing more.
 *
 * AIDEV-NOTE: a device that sleeps is never asked ({@link #ASLEEP}). A graphics card whose power its driver manages
 * falls asleep seconds after its last work, and the kernel wakes it for nearly every file of it somebody reads: its
 * temperatures, its fan, its speed. Its chip is then said asleep ({@link Asleep}) and nothing of it is read; what may
 * be read of it is its name, its device and its ids, which the kernel remembers. A reading also puts its next sleep
 * off, so what is read every few seconds (the guard of fan-control, {@link #readLive}) leaves it a pause or leaves it
 * out.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostReadings {

    /** The capabilities key the worked-out figures are stored under; its stamp is the facts' own. */
    public static final String USAGE_KEY = "usage";

    /**
     * The span a stored reading is one of now: the sweep's minute and the one before. An older one is no reading now,
     * so nothing shows it as now.
     */
    public static final Duration LAST_READ = Duration.ofMinutes(3);

    /** What starts each part of the read's output, followed by its name. */
    public static final String MARK = "@@hh ";

    /** What the script says in the place of a figure of a device that sleeps. */
    static final String SLEEPS = "asleep";

    /**
     * The shell function {@code asleep <folder of a device>}: whether its runtime power management says it is suspended
     * or about to be, which the kernel answers from memory and wakes nothing for. A device without any says
     * {@code unsupported}.
     */
    static final String ASLEEP = SLEEPS + "() { case \"$(cat \"$1/power/runtime_status\" 2>/dev/null)\" in "
        + "suspend*) ;; *) return 1 ;; esac; }; ";

    /** The seconds df may take before the filesystems part is left empty. */
    static final int DISK_SECONDS = 5;

    /** The fan connectors a chip numbers, each read as {@code fan<n>_input} and {@code pwm<n>}: 1 to 9. */
    static final int MOST_CONNECTORS = 9;

    /** A df row of the script's column order: size, used, then the mount, which may hold spaces. */
    private static final Pattern DISK_ROW = Pattern.compile("(\\d+)\\s+(\\d+)\\s+(\\S.*)");

    /** An octal escape of the kernel's mount table: a space in a mount point is {@code \040}. */
    private static final Pattern MOUNT_ESCAPE = Pattern.compile("\\\\([0-7]{3})");

    /**
     * The memory as the kernel tells it.
     *
     * @param measuredAt when it was measured, null for a reading not stored yet
     */
    public record Memory(long totalBytes, long availableBytes, long swapTotalBytes, long swapFreeBytes,
                          @Nullable Instant measuredAt) {

        /** @return the swap in use */
        public long swapUsedBytes() {
            return Math.max(0, this.swapTotalBytes - this.swapFreeBytes);
        }
    }

    /**
     * The processor's counters since boot, in clock ticks summed over every core.
     *
     * @param busy   every tick not idle and not waiting for a disk
     * @param waited the ticks idle while a disk was awaited ({@code iowait})
     * @param total  every tick
     */
    public record Counters(long busy, long waited, long total) {
    }

    /** A real network card's counters since it came up. */
    public record Card(@NonNull String name, long receivedBytes, long sentBytes) {
    }

    /**
     * One temperature sensor.
     *
     * @param chip     the hwmon chip's name ({@code k10temp})
     * @param highest  the limit the sensor itself reports ({@code temp*_max}), null without one
     * @param critical its critical limit ({@code temp*_crit}), null without one
     * @param label    its {@code temp*_label} ({@code Tctl}, {@code SYSTIN}), null without one
     * @param device   the device its chip belongs to, as the kernel names it ({@code 0000:03:00.0} for a card), null
     *                 for a chip without one
     */
    public record Sensor(@NonNull String chip, double celsius, @Nullable Double highest, @Nullable Double critical,
                         @Nullable String label, @Nullable String device) {
    }

    /**
     * A hwmon chip whose device sleeps: nothing of it was read.
     *
     * @param device the device as the kernel names it, null for none
     */
    public record Asleep(@NonNull String chip, @Nullable String device) {
    }

    /**
     * One fan connector of a hwmon chip as the kernel reads it, whatever is plugged in.
     *
     * @param chip      the hwmon chip's name ({@code nct6799})
     * @param connector its number on the chip, {@code fan<n>_input} and {@code pwm<n>}
     * @param rpm       the speed now, null where the chip reads none for it
     * @param pwm       the duty the chip holds, 0 to 255, null without one
     * @param mode      its {@code pwm<n>_enable}: 0 full, 1 set by hand, from 2 one of the chip's own modes; null
     *                  without one
     */
    public record Fan(@NonNull String chip, int connector, @Nullable Integer rpm, @Nullable Integer pwm,
                      @Nullable Integer mode) {
    }

    /** One filesystem that matters, by where it is mounted. */
    public record Filesystem(@NonNull String mount, long sizeBytes, long usedBytes) {

        /** @return the share of its size in use, 0 for one of no known size */
        public double shareUsed() {
            return this.sizeBytes <= 0 ? 0 : (double) this.usedBytes / this.sizeBytes;
        }
    }

    /**
     * One mounted btrfs filesystem as the kernel's mount table names it, with the compression its writes get.
     *
     * AIDEV-NOTE: compression is a setting of the whole filesystem (the kernel keeps it per filesystem, so every mount
     * of it, a subvolume's included, says the same); it applies to what is written from then on, never to what the
     * filesystem holds already. Hohenheim only reads it: the installer's --btrfs-compress sets it.
     *
     * @param device      the device the mount table names it by ({@code /dev/sdb}, {@code /dev/loop0})
     * @param mounts      every place it is mounted, in the mount table's order
     * @param compression the algorithm and level of its {@code compress=} or {@code compress-force=} as the kernel
     *                    says it ({@code zstd:1}, {@code lzo}), null when it compresses nothing
     * @param forced      whether it is {@code compress-force}: every write compressed, not only what compresses well
     */
    public record BtrfsFilesystem(@NonNull String device, @NonNull List<String> mounts, @Nullable String compression,
                                  boolean forced) {

        public BtrfsFilesystem {
            mounts = List.copyOf(mounts);
        }
    }

    /**
     * One minute's reading.
     *
     * @param freeBytes      {@code MemFree}: memory holding nothing at all
     * @param zfsCacheBytes  the ZFS cache above its least size, which the kernel gives back but does not count
     *                       available; 0 without ZFS
     * @param processor      the counters, null when {@code /proc/stat} was not read
     * @param cores          the processor's cores, 0 when not read
     * @param load           the 5-minute load average, null when not read
     * @param waitingDisk    the share of the last minute work stood waiting for a disk (pressure), null without
     * @param waitingMemory  the same for memory, null without pressure files
     * @param uptimeSeconds  the seconds since boot, null when not read
     * @param fans           every fan connector of every hwmon chip, whatever is plugged in (ServerCooling judges them)
     * @param boost          the processor's boost as its files say it (ProcessorBoost), null where it was not read
     * @param peaks          the highest each sensor read since the machine's fans were last set, where the helper's
     *                       guard keeps them (ServerCooling.PEAK_FILE); empty where no fan is driven
     * @param graphics       each card whose driver takes a performance level, as its file says it (CardSpeed), null
     *                       where they were not read
     * @param loops          each mount from a loop device and whether it is read and written directly (LoopDirectIo),
     *                       null where they were not read
     * @param boot           the id of the machine's present start (SystemStarts), null when not read
     * @param helper         the version its privileged helper's file declares, null for none or one not read
     * @param asleep         each hwmon chip whose device sleeps, none of whose sensors is in {@code sensors}
     */
    public record Reading(@NonNull Memory memory, long freeBytes, long zfsCacheBytes, @Nullable Counters processor,
                          int cores, @Nullable Double load, @Nullable Double waitingDisk,
                          @Nullable Double waitingMemory, @Nullable Long uptimeSeconds, @NonNull List<Card> cards,
                          @NonNull List<Sensor> sensors, @NonNull List<Filesystem> filesystems,
                          @NonNull List<BtrfsFilesystem> btrfs, @NonNull List<Fan> fans,
                          ProcessorBoost.@Nullable Found boost, @NonNull List<Sensor> peaks,
                          @Nullable List<CardSpeed.Card> graphics, @Nullable List<LoopDirectIo.Mounted> loops,
                          @Nullable String boot,
                          MachineServices.@Nullable Found services, @Nullable Integer helper,
                          @NonNull List<Asleep> asleep) {

        public Reading {
            cards = List.copyOf(cards);
            sensors = List.copyOf(sensors);
            filesystems = List.copyOf(filesystems);
            btrfs = List.copyOf(btrfs);
            fans = List.copyOf(fans);
            peaks = List.copyOf(peaks);
            graphics = graphics == null ? null : List.copyOf(graphics);
            loops = loops == null ? null : List.copyOf(loops);
            asleep = List.copyOf(asleep);
        }

        /** @return memory in use: the total less what is available, the ZFS cache counted as cache, never below 0 */
        public long usedBytes() {
            return Math.max(0, this.memory.totalBytes() - this.memory.availableBytes() - this.zfsCacheBytes);
        }

        /** @return what is free for new work: available, the ZFS cache included */
        public long availableBytes() {
            return this.memory.availableBytes() + this.zfsCacheBytes;
        }

        /** @return the part of what is free that is disk cache the kernel gives back */
        public long cacheBytes() {
            return Math.max(0, this.memory.availableBytes() - this.freeBytes) + this.zfsCacheBytes;
        }

        /** @return the warmest sensor that is the processor's ({@link ThermalSources#PROCESSOR}), null without one */
        public @Nullable Sensor processorSensor() {
            Sensor warmest = null;
            for (Sensor sensor : this.sensors) {
                ThermalSources.Source source = ThermalSources.sourceOf(sensor);
                if (source != null && source.thing() == ThermalSources.PROCESSOR && (warmest == null
                    || sensor.celsius() > warmest.celsius())) {
                    warmest = sensor;
                }
            }
            return warmest;
        }
    }

    /**
     * What a server is doing, worked out of its two latest readings and stored on its record, so a list and a read
     * use stored data.
     *
     * @param processorCores the cores busy on average over the minute, null after a first reading
     * @param receivedPerSecond bytes its real cards received per second over the minute, null after a first reading
     * @param upSince        when it started, null when not read
     * @param temperature    the processor's temperature, null without a sensor
     * @param temperatureHighest the limit that sensor itself reports ({@code temp*_max}), null without one
     * @param temperatureCritical its critical limit ({@code temp*_crit}), null without one
     * @param btrfs          every mounted btrfs filesystem with its compression, as the kernel's mount table says it
     * @param measuredAt     when it was read
     */
    public record Usage(@Nullable Double processorCores, int cores, @Nullable Double load,
                        @Nullable Double waitingDisk, @Nullable Double waitingMemory, long totalBytes,
                        long usedBytes, long availableBytes, long cacheBytes, long swapTotalBytes, long swapUsedBytes,
                        @Nullable Long receivedPerSecond, @Nullable Long sentPerSecond, @Nullable Instant upSince,
                        @Nullable Double temperature, @Nullable Double temperatureHighest,
                        @Nullable Double temperatureCritical, @NonNull List<Filesystem> filesystems,
                        @NonNull List<BtrfsFilesystem> btrfs, @NonNull Instant measuredAt) {

        public Usage {
            filesystems = List.copyOf(filesystems);
            btrfs = List.copyOf(btrfs);
        }

        /** @return the filesystem with the largest share of its size in use, null when none was read */
        public @Nullable Filesystem fullest() {
            Filesystem fullest = null;
            for (Filesystem filesystem : this.filesystems) {
                if (fullest == null || filesystem.shareUsed() > fullest.shareUsed()) {
                    fullest = filesystem;
                }
            }
            return fullest;
        }

        @NonNull Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            put(map, "processor_cores", this.processorCores);
            map.put("cores", this.cores);
            put(map, "load", this.load);
            put(map, "waiting_disk", this.waitingDisk);
            put(map, "waiting_memory", this.waitingMemory);
            map.put("total", this.totalBytes);
            map.put("used", this.usedBytes);
            map.put("available", this.availableBytes);
            map.put("cache", this.cacheBytes);
            map.put("swap_total", this.swapTotalBytes);
            map.put("swap_used", this.swapUsedBytes);
            put(map, "received_per_second", this.receivedPerSecond);
            put(map, "sent_per_second", this.sentPerSecond);
            put(map, "up_since", this.upSince == null ? null : this.upSince.toString());
            put(map, "temperature", this.temperature);
            put(map, "temperature_highest", this.temperatureHighest);
            put(map, "temperature_critical", this.temperatureCritical);
            List<Map<String, Object>> disks = new ArrayList<>();
            for (Filesystem filesystem : this.filesystems) {
                disks.add(Map.of("mount", filesystem.mount(), "size", filesystem.sizeBytes(),
                    "used", filesystem.usedBytes()));
            }
            map.put("filesystems", disks);
            List<Map<String, Object>> compressed = new ArrayList<>();
            for (BtrfsFilesystem filesystem : this.btrfs) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("device", filesystem.device());
                one.put("mounts", filesystem.mounts());
                put(one, "compression", filesystem.compression());
                one.put("forced", filesystem.forced());
                compressed.add(one);
            }
            map.put("btrfs", compressed);
            map.put("at", this.measuredAt.toString());
            return map;
        }

        static @Nullable Usage fromMap(@NonNull Map<?, ?> map) {
            Instant at = instant(map.get("at"));
            if (at == null) {
                return null;
            }
            List<Filesystem> filesystems = new ArrayList<>();
            if (map.get("filesystems") instanceof List<?> disks) {
                for (Object disk : disks) {
                    if (disk instanceof Map<?, ?> one && one.get("mount") instanceof String mount) {
                        filesystems.add(new Filesystem(mount, whole(one.get("size")), whole(one.get("used"))));
                    }
                }
            }
            List<BtrfsFilesystem> btrfs = new ArrayList<>();
            if (map.get("btrfs") instanceof List<?> stored) {
                for (Object entry : stored) {
                    if (entry instanceof Map<?, ?> one && one.get("device") instanceof String device
                        && one.get("mounts") instanceof List<?> mounts) {
                        btrfs.add(new BtrfsFilesystem(device, mounts.stream().map(String::valueOf).toList(),
                            one.get("compression") instanceof String compression ? compression : null,
                            Boolean.TRUE.equals(one.get("forced"))));
                    }
                }
            }
            Long received = map.get("received_per_second") instanceof Number number ? number.longValue() : null;
            Long sent = map.get("sent_per_second") instanceof Number number ? number.longValue() : null;
            return new Usage(decimal(map.get("processor_cores")), (int) whole(map.get("cores")),
                decimal(map.get("load")), decimal(map.get("waiting_disk")), decimal(map.get("waiting_memory")),
                whole(map.get("total")), whole(map.get("used")), whole(map.get("available")),
                whole(map.get("cache")), whole(map.get("swap_total")), whole(map.get("swap_used")), received, sent,
                instant(map.get("up_since")), decimal(map.get("temperature")),
                decimal(map.get("temperature_highest")), decimal(map.get("temperature_critical")), filesystems, btrfs,
                at);
        }
    }

    private HostReadings() {
    }

    /**
     * Whether the host's shell runs on that host itself, so its kernel can be read: one with an ssh lane, and one in
     * local mode whose daemon is this machine's (its socket, or the controller's own row, {@link
     * HostModel#LOCAL_HOST_NAME}, whatever its Incus address).
     *
     * AIDEV-NOTE: an Incus host addressed over https stores the mode {@code local} too (the mode is the docker
     * transport), yet without an ssh lane its shell is the controller's own: that would read the controller's kernel as
     * another machine's. The controller's own row is this machine by definition (HostService routes it to the local
     * shell and socket), so its Incus over https is read locally; another row naming this machine's address over https
     * is not recognised as this machine and stays unmeasured until it gets an ssh lane.
     */
    public static boolean measurable(@NonNull Row server) {
        return HostModel.hasSshLane(server) || HostMode.LOCAL.declaredBy(server)
            && (!HostModel.isIncusHttps(server) || HostModel.LOCAL_HOST_NAME.equals(server.get(HostModel.NAME)));
    }

    /** @return the server's paths whose filesystems matter: its root, each storage area's, and Hohenheim's own data */
    public static @NonNull List<String> pathsThatMatter(@NonNull Row server) {
        Set<String> paths = new LinkedHashSet<>();
        paths.add("/");
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            paths.add(area.root());
        }
        // Hohenheim's data is on the machine it runs on: the controller's own row.
        if (HostModel.LOCAL_HOST_NAME.equals(server.get(HostModel.NAME))) {
            paths.add(DataDirectory.path().toAbsolutePath().toString());
        }
        return List.copyOf(paths);
    }

    /**
     * The one script of a minute's reading, the filesystems of {@code paths} included.
     *
     * AIDEV-NOTE: a server's real cards are its interfaces backed by a device; a machine that has none (a container
     * such as archdev, whose eth0 is a veth) counts the interfaces its default route leaves by instead, or it read
     * 0 B/s for ever.
     */
    public static @NonNull String script(@NonNull List<String> paths) {
        String quoted = HostShell.quoteEach(paths);
        return KERNEL
            + "echo '" + MARK + "uptime'; cat /proc/uptime; "
            + "echo '" + MARK + "boot'; " + SystemStarts.ASK + "; "
            + "echo '" + MARK + "helper'; " + PrivilegedHelper.DECLARED_VERSION + " 2>/dev/null; "
            + ASLEEP + "echo '" + MARK + "temp'; t() { b=${1%_input}; d=$(readlink -f \"${1%/*}/device\" 2>/dev/null); "
            + "d=${d##*/}; echo \"$(cat \"${1%/*}/name\" 2>/dev/null || echo -) $2 "
            + "$(cat \"${b}_max\" 2>/dev/null || echo -) $(cat \"${b}_crit\" 2>/dev/null || echo -) ${d:--} "
            + "$(cat \"${b}_label\" 2>/dev/null || echo -)\"; }; for h in /sys/class/hwmon/hwmon*; do "
            + "if asleep \"$h/device\"; then d=$(readlink -f \"$h/device\" 2>/dev/null); "
            + "echo \"$(cat \"$h/name\" 2>/dev/null || echo -) " + SLEEPS + " - - ${d##*/} -\"; continue; fi; "
            + "for f in \"$h\"/temp*_input; do [ -e \"$f\" ] || continue; t \"$f\" \"$(cat \"$f\")\"; done; done; "
            + "echo '" + MARK + "temp_peak'; [ -r " + ServerCooling.PEAK_FILE + " ] && while read -r f v; do "
            + "[ -e \"$f\" ] && ! asleep \"${f%/*}/device\" && t \"$f\" \"$v\"; done < " + ServerCooling.PEAK_FILE
            + "; "
            + "echo '" + MARK + "fan'; for d in /sys/class/hwmon/hwmon*; do [ -e \"$d/name\" ] || continue; "
            + "asleep \"$d/device\" && continue; "
            + "n=$(cat \"$d/name\"); i=1; while [ $i -le " + MOST_CONNECTORS + " ]; do "
            + "if [ -e \"$d/fan${i}_input\" ] || [ -e \"$d/pwm$i\" ]; then echo \"$n $i "
            + "$(cat \"$d/fan${i}_input\" 2>/dev/null || echo -) $(cat \"$d/pwm$i\" 2>/dev/null || echo -) "
            + "$(cat \"$d/pwm${i}_enable\" 2>/dev/null || echo -)\"; fi; i=$((i + 1)); done; done; "
            + "echo '" + MARK + "btrfs'; awk '$3 == \"btrfs\" { print $1, $4, $2 }' /proc/mounts 2>/dev/null; "
            + ProcessorBoost.READ + CardSpeed.READ + LoopDirectIo.READ + MachineServices.READ
            + "echo '" + MARK + "disk'; timeout " + DISK_SECONDS + " df -B1 --output=size,used,target --" + quoted
            + " 2>/dev/null; echo '" + MARK + "end'";
    }

    /** The part of the script that asks the kernel alone and no device: processor, load, pressure, memory, network. */
    private static final String KERNEL = "echo '" + MARK + "stat'; grep -E '^cpu' /proc/stat; "
        + "echo '" + MARK + "loadavg'; cat /proc/loadavg; "
        + "echo '" + MARK + "pressure_io'; cat /proc/pressure/io 2>/dev/null; "
        + "echo '" + MARK + "pressure_memory'; cat /proc/pressure/memory 2>/dev/null; "
        + "echo '" + MARK + "meminfo'; grep -E '^(MemTotal|MemAvailable|MemFree|SwapTotal|SwapFree):' /proc/meminfo; "
        + "echo '" + MARK + "arc'; grep -E '^(size|c_min) ' /proc/spl/kstat/zfs/arcstats 2>/dev/null; "
        + "echo '" + MARK + "net'; card() { echo \"${1##*/} $(cat \"$1/statistics/rx_bytes\" 2>/dev/null) "
        + "$(cat \"$1/statistics/tx_bytes\" 2>/dev/null)\"; }; real=; for d in /sys/class/net/*; do "
        + "[ -e \"$d/device\" ] && real=1 && card \"$d\"; done; [ -n \"$real\" ] || for i in $(awk "
        + "'$2 == \"00000000\" { print $1 }' /proc/net/route 2>/dev/null | sort -u); do "
        + "[ -d \"/sys/class/net/$i\" ] && card \"/sys/class/net/$i\"; done; ";

    /** @return the server's reading now over {@code shell}, null when it would not answer or its memory is missing */
    public static @Nullable Reading read(@NonNull Row server, @NonNull HostShell shell) {
        return read(server, shell, script(pathsThatMatter(server)));
    }

    /**
     * @return what the server's processor, memory and network do now and nothing else of it, as a page that is open
     *         reads it every two seconds: a graphics card asked that often would never fall asleep; null as
     *         {@link #read}
     */
    static @Nullable Reading readLive(@NonNull Row server, @NonNull HostShell shell) {
        return read(server, shell, KERNEL + "echo '" + MARK + "end'");
    }

    private static @Nullable Reading read(@NonNull Row server, @NonNull HostShell shell, @NonNull String script) {
        HostShell.Result result = shell.run(script);
        Reading reading = result.ok() || result.text().contains(MARK + "end") ? parse(result.text()) : null;
        if (reading == null) {
            Blast.log("HOST READINGS: could not read", server.get(HostModel.NAME), "-", result.text());
        }
        return reading;
    }

    /** @return the reading in a {@link #script}'s output, null when its memory part is missing */
    public static @Nullable Reading parse(@NonNull String output) {
        Map<String, List<String>> parts = new HashMap<>();
        List<String> part = null;
        for (String line : output.split("\n")) {
            if (line.startsWith(MARK)) {
                part = parts.computeIfAbsent(line.substring(MARK.length()).trim(), ignored -> new ArrayList<>());
            } else if (part != null && !line.isBlank()) {
                part.add(line.trim());
            }
        }
        Map<String, Long> kilobytes = new HashMap<>();
        for (String line : parts.getOrDefault("meminfo", List.of())) {
            String[] fields = line.split("\\s+");
            if (fields.length >= 2 && fields[0].endsWith(":")) {
                Long value = meminfoKilobytes(fields[1]);
                if (value != null) {
                    kilobytes.put(fields[0].substring(0, fields[0].length() - 1), value);
                }
            }
        }
        Long total = kilobytes.get("MemTotal");
        Long available = kilobytes.get("MemAvailable");
        Long swapTotal = kilobytes.get("SwapTotal");
        Long swapFree = kilobytes.get("SwapFree");
        if (total == null || available == null || swapTotal == null || swapFree == null || total <= 0) {
            return null;
        }
        Memory memory = new Memory(total * 1024, available * 1024, swapTotal * 1024, swapFree * 1024, null);
        long free = kilobytes.getOrDefault("MemFree", available) * 1024;

        Counters processor = null;
        int cores = 0;
        for (String line : parts.getOrDefault("stat", List.of())) {
            String[] fields = line.split("\\s+");
            if ("cpu".equals(fields[0]) && fields.length >= 5) {
                long all = 0;
                // user nice system idle iowait irq softirq steal: guest time is already inside user and nice.
                for (int at = 1; at < Math.min(fields.length, 9); at++) {
                    Long ticks = number(fields[at]);
                    all += ticks == null ? 0 : ticks;
                }
                long idle = orZero(number(fields[4]));
                long iowait = fields.length > 5 ? orZero(number(fields[5])) : 0;
                // Steal is the hypervisor running another guest: no work of this machine, so never busy.
                long steal = fields.length > 8 ? orZero(number(fields[8])) : 0;
                processor = new Counters(all - idle - iowait - steal, iowait, all);
            } else if (fields[0].matches("cpu\\d+")) {
                cores++;
            }
        }

        Double load = null;
        List<String> loadavg = parts.getOrDefault("loadavg", List.of());
        if (!loadavg.isEmpty()) {
            String[] fields = loadavg.getFirst().split("\\s+");
            load = fields.length > 1 ? decimal(fields[1]) : null;
        }

        long zfsCache = 0;
        Map<String, Long> arc = new HashMap<>();
        for (String line : parts.getOrDefault("arc", List.of())) {
            String[] fields = line.split("\\s+");
            Long value = fields.length >= 3 ? number(fields[2]) : null;
            if (value != null) {
                arc.put(fields[0], value);
            }
        }
        if (arc.containsKey("size") && arc.containsKey("c_min")) {
            zfsCache = Math.max(0, arc.get("size") - arc.get("c_min"));
        }

        List<Card> cards = new ArrayList<>();
        for (String line : parts.getOrDefault("net", List.of())) {
            String[] fields = line.split("\\s+");
            Long received = fields.length == 3 ? number(fields[1]) : null;
            Long sent = fields.length == 3 ? number(fields[2]) : null;
            if (received != null && sent != null) {
                cards.add(new Card(fields[0], received, sent));
            }
        }

        Long uptime = null;
        List<String> uptimeLines = parts.getOrDefault("uptime", List.of());
        if (!uptimeLines.isEmpty()) {
            Double seconds = decimal(uptimeLines.getFirst().split("\\s+")[0]);
            uptime = seconds == null ? null : (long) Math.floor(seconds);
        }

        List<Sensor> sensors = sensors(parts.getOrDefault("temp", List.of()));
        List<Sensor> peaks = sensors(parts.getOrDefault("temp_peak", List.of()));

        List<Fan> fans = new ArrayList<>();
        for (String line : parts.getOrDefault("fan", List.of())) {
            String[] fields = line.split("\\s+");
            Long connector = fields.length == 5 ? number(fields[1]) : null;
            if (connector != null && connector >= 1 && connector <= MOST_CONNECTORS) {
                Long rpm = number(fields[2]);
                Long pwm = number(fields[3]);
                Long mode = number(fields[4]);
                fans.add(new Fan(fields[0], connector.intValue(), rpm == null ? null : rpm.intValue(),
                    pwm == null ? null : pwm.intValue(), mode == null ? null : mode.intValue()));
            }
        }

        List<Filesystem> filesystems = new ArrayList<>();
        Set<String> mounts = new LinkedHashSet<>();
        for (String line : parts.getOrDefault("disk", List.of())) {
            // The mount is last and taken whole, so one holding a space reads too; the header has no figures and
            // two paths on one filesystem name its mount once.
            Matcher row = DISK_ROW.matcher(line);
            Long size = row.matches() ? number(row.group(1)) : null;
            Long used = size != null ? number(row.group(2)) : null;
            if (size != null && used != null && size > 0 && mounts.add(row.group(3))) {
                filesystems.add(new Filesystem(row.group(3), size, used));
            }
        }
        return new Reading(memory, free, zfsCache, processor, cores, load,
            pressure(parts.get("pressure_io"), "some"), pressure(parts.get("pressure_memory"), "some"), uptime, cards,
            sensors, filesystems, btrfs(parts.getOrDefault("btrfs", List.of())), fans,
            parts.containsKey("boost") ? ProcessorBoost.found(parts.get("boost")) : null, peaks,
            parts.containsKey(CardSpeed.PART) ? CardSpeed.found(parts.get(CardSpeed.PART)) : null,
            parts.containsKey(LoopDirectIo.PART) ? LoopDirectIo.found(parts.get(LoopDirectIo.PART)) : null,
            SystemStarts.idOf(String.join("", parts.getOrDefault("boot", List.of()))),
            MachineServices.found(parts.get(MachineServices.PART)),
            RawValues.parsedInt(String.join("", parts.getOrDefault("helper", List.of()))),
            asleep(parts.getOrDefault("temp", List.of())));
    }

    /**
     * @return the sensors of a temp part's lines: chip, millidegrees, its limit and critical or -, the device its chip
     *         belongs to or -, then its label
     */
    private static @NonNull List<Sensor> sensors(@NonNull List<String> lines) {
        List<Sensor> sensors = new ArrayList<>();
        for (String line : lines) {
            // The label is last and taken whole ("SMBUSMASTER 0"); a line of five fields has none.
            String[] fields = line.split("\\s+", 6);
            Long milli = fields.length >= 4 ? number(fields[1]) : null;
            if (milli != null) {
                Long highest = number(fields[2]);
                Long critical = number(fields[3]);
                String device = fields.length >= 5 && !"-".equals(fields[4]) ? fields[4] : null;
                String label = fields.length == 6 && !"-".equals(fields[5]) ? fields[5] : null;
                sensors.add(new Sensor(fields[0], milli / 1000.0, highest == null ? null : highest / 1000.0,
                    critical == null ? null : critical / 1000.0, label, device));
            }
        }
        return sensors;
    }

    /** @return the chips a temp part's lines say asleep */
    private static @NonNull List<Asleep> asleep(@NonNull List<String> lines) {
        List<Asleep> asleep = new ArrayList<>();
        for (String line : lines) {
            String[] fields = line.split("\\s+", 6);
            if (fields.length >= 5 && SLEEPS.equals(fields[1])) {
                asleep.add(new Asleep(fields[0], "-".equals(fields[4]) || fields[4].isEmpty() ? null : fields[4]));
            }
        }
        return asleep;
    }

    /**
     * @return each btrfs filesystem in the btrfs part's lines (device, options, mount point), once per device with
     *     every mount point of it, its compression read off the first
     */
    static @NonNull List<BtrfsFilesystem> btrfs(@NonNull List<String> lines) {
        Map<String, List<String>> mounts = new LinkedHashMap<>();
        Map<String, String> options = new HashMap<>();
        for (String line : lines) {
            // The mount point is last and taken whole: the kernel writes a space in it as \040, decoded here.
            String[] fields = line.split(" ", 3);
            if (fields.length < 3) {
                continue;
            }
            String device = unescaped(fields[0]);
            mounts.computeIfAbsent(device, ignored -> new ArrayList<>()).add(unescaped(fields[2]));
            options.putIfAbsent(device, fields[1]);
        }
        List<BtrfsFilesystem> filesystems = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : mounts.entrySet()) {
            String compression = null;
            boolean forced = false;
            for (String option : options.get(entry.getKey()).split(",")) {
                if (option.startsWith("compress=")) {
                    compression = option.substring("compress=".length());
                } else if (option.startsWith("compress-force=")) {
                    compression = option.substring("compress-force=".length());
                    forced = true;
                }
            }
            filesystems.add(new BtrfsFilesystem(entry.getKey(), entry.getValue(), compression, forced));
        }
        return filesystems;
    }

    /** @return a mount table field with its octal escapes ({@code \040} for a space) turned back into characters */
    static @NonNull String unescaped(@NonNull String field) {
        Matcher escape = MOUNT_ESCAPE.matcher(field);
        StringBuilder plain = new StringBuilder();
        while (escape.find()) {
            escape.appendReplacement(plain, Matcher.quoteReplacement(
                String.valueOf((char) Integer.parseInt(escape.group(1), 8))));
        }
        return escape.appendTail(plain).toString();
    }

    /** Records a memory reading on the row, stamped {@code at}, without saving it. */
    public static void record(@NonNull Row server, @NonNull Memory reading, @NonNull Instant at) {
        HostPreflight.recordReadings(server, Map.of(HostFact.MEM_AVAILABLE, reading.availableBytes(),
            HostFact.SWAP_TOTAL, reading.swapTotalBytes(), HostFact.SWAP_FREE, reading.swapFreeBytes()), at);
    }

    /** Records what the server is doing on the row, stamped with its reading, without saving it. */
    public static void record(@NonNull Row server, @NonNull Usage usage) {
        HostPreflight.recordKeyed(server, Map.of(USAGE_KEY, usage.toMap()), usage.measuredAt());
    }

    /** @return what the server was last read doing, null when it never was */
    public static @Nullable Usage usageOf(@NonNull Row server) {
        return server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
            && capabilities.get(USAGE_KEY) instanceof Map<?, ?> stored ? Usage.fromMap(stored) : null;
    }

    /** @return the server's stored reading while it is one of now (younger than {@link #LAST_READ}), else null */
    public static @Nullable Usage freshUsageOf(@NonNull Row server) {
        Usage usage = usageOf(server);
        return usage != null && usage.measuredAt().isAfter(Now.instant().minus(LAST_READ)) ? usage : null;
    }

    /** @return cores busy as a whole percent of the server's cores, null without a reading */
    public static @Nullable Long shareOf(@Nullable Double busyCores, int serverCores) {
        return busyCores == null ? null : Math.round(busyCores / Math.max(1, serverCores) * 100);
    }

    /** @return the host's stored reading against its stored memory total, null when it was never measured */
    public static @Nullable Memory memoryOf(@NonNull Row server) {
        long[] stored = HostPreflight.storedFigures(server, HostFact.MEM_TOTAL, HostFact.MEM_AVAILABLE,
            HostFact.SWAP_TOTAL, HostFact.SWAP_FREE);
        if (stored == null || stored[0] <= 0) {
            return null;
        }
        return new Memory(stored[0], stored[1], stored[2], stored[3],
            HostPreflight.factMeasuredAt(server, HostFact.MEM_AVAILABLE.token()));
    }

    /**
     * One of the two lines of a kernel's pressure file, a server's own or one cgroup's.
     *
     * @param who {@code some} for the time any work stood waiting, {@code full} for the time all of it did at once
     * @return its share of the last minute ({@code avg60}), null without the file or the line
     */
    public static @Nullable Double pressure(@Nullable List<String> lines, @NonNull String who) {
        if (lines == null) {
            return null;
        }
        for (String line : lines) {
            if (line.startsWith(who + " ")) {
                for (String field : line.split("\\s+")) {
                    if (field.startsWith("avg60=")) {
                        Double percent = decimal(field.substring("avg60=".length()));
                        return percent == null ? null : percent / 100;
                    }
                }
            }
        }
        return null;
    }

    private static @Nullable Long number(@NonNull String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /**
     * AIDEV-NOTE: inside an Incus container /proc/meminfo is lxcfs' own, which says SwapFree as the container's swap
     * minus what it uses, without a floor: a container using more than its limit reads 18446744073709429748 kB (archdev,
     * 2026-12-29). Such a number wrapped below zero says there is none left, never that the machine was not read.
     *
     * @return the kilobytes a line of /proc/meminfo names, null when it is no number
     */
    private static @Nullable Long meminfoKilobytes(@NonNull String text) {
        try {
            return Math.max(0, Long.parseUnsignedLong(text));
        } catch (NumberFormatException unreadable) {
            return null;
        }
    }

    private static @Nullable Double decimal(@NonNull String text) {
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private static @Nullable Double decimal(@Nullable Object stored) {
        return stored instanceof Number number ? number.doubleValue() : null;
    }

    private static long whole(@Nullable Object stored) {
        return stored instanceof Number number ? number.longValue() : 0;
    }

    private static long orZero(@Nullable Long value) {
        return value == null ? 0 : value;
    }

    private static void put(@NonNull Map<String, Object> map, @NonNull String key, @Nullable Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static @Nullable Instant instant(@Nullable Object stored) {
        if (stored == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(stored));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
