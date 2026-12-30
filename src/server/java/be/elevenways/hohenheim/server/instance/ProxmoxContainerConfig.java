package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * The configuration a Proxmox container backup carries first ({@code ./etc/vzdump/pct.conf}), read through the one
 * key table ({@link #KEYS}) that says per key what an imported system container takes over into which setting, what
 * it says it does not carry over, and what it ignores and why.
 *
 * AIDEV-NOTE: THE home of the Proxmox key table: adding a key is one row of {@link #KEYS}. A key no row names, a value
 * no row can read and a line that is no {@code key: value} are said as not carried over, verbatim (fail closed),
 * never dropped. The rows follow pct.conf(5) of Proxmox VE 9; the description is its comment lines.
 *
 * AIDEV-NOTE: only the configuration's own section counts; a {@code [snapshot]} section after it repeats the volumes
 * and settings of an older state.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ProxmoxContainerConfig {

    /** A setting the configuration gives a value, with that value as the setting stores it and in words. */
    record Taken(@NonNull Field<?, ?> field, @NonNull Object value, @NonNull Microcopy words, boolean operatorOnly) {
    }

    /** One {@code key: value} line of the configuration's own section. */
    private record Entry(@NonNull String key, @NonNull String value, @NonNull String line) {
    }

    /** What a row of the table does with the line of its key. */
    @FunctionalInterface
    private interface Treatment {
        void read(@NonNull Entry entry, @NonNull Reading reading);
    }

    /** A row of the key table: the keys it names and what it does with them. */
    private record Rule(@NonNull Predicate<String> key, @NonNull Treatment treatment) {
    }

    /**
     * THE key table.
     *
     * AIDEV-NOTE: an ignored row states its reason here, the only place a key leaves no line; every other row takes a
     * value over or says the line. {@code features: fuse=1} needs no setting on Incus (measured 2026-12-05, see
     * SystemContainerKind.NESTING), {@code unprivileged} absent means privileged (Proxmox's default 0), and
     * {@code cpulimit} is read beside {@code cores} at the end ({@link Reading#finish}).
     */
    private static final List<Rule> KEYS = List.of(
        key("memory", (entry, reading) -> reading.megabytes(SystemContainerKind.MEMORY_LIMIT_MB, entry)),
        // Proxmox's swap is memory.swap.max beyond the memory, as the swap setting is (IncusDefinitions.SWAP_LIMIT_KEY).
        key("swap", (entry, reading) -> reading.megabytes(SystemContainerKind.SWAP_LIMIT_MB, entry)),
        key("cores", (entry, reading) -> reading.cores(entry)),
        key("cpulimit", (entry, reading) -> reading.cpuTime = entry),
        key("unprivileged", (entry, reading) -> reading.unprivileged(entry)),
        key("features", (entry, reading) -> reading.features(entry)),
        numbered("net", (entry, reading) -> reading.network(entry)),
        key("startup", (entry, reading) -> reading.startup(entry)),
        key("onboot", (entry, reading) -> reading.onboot(entry)),
        key("rootfs", (entry, reading) -> reading.rootfs(entry)),
        numbered("mp", (entry, reading) -> reading.mountPoint(entry)),
        prefixed("lxc.", (entry, reading) -> reading.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_lxc")
            .withArg("line", entry.line()))),
        ignored("arch", "the archive's files are the guest's own binaries; the server runs them as they are"),
        ignored("ostype", "selects Proxmox's own setup scripts; Hohenheim changes no file inside the guest"),
        ignored("hostname", "the guest keeps the hostname of its own files (measured, wave C); the app's name is the"
            + " one its create gives, which the form and the tool require"),
        ignored("digest", "a checksum of the configuration file itself"),
        ignored("debug", "Proxmox's own start logging"),
        ignored("cmode", "the console of a Proxmox container; Hohenheim's console of a guest is its own"),
        ignored("console", "the console of a Proxmox container; Hohenheim's console of a guest is its own"),
        ignored("tty", "the consoles of a Proxmox container; Hohenheim's console of a guest is its own"),
        ignored("parent", "the name of a Proxmox snapshot; a backup holds no snapshot"),
        // Proxmox writes its name servers into the guest's resolv.conf, where they stay after the import.
        key("nameserver", (entry, reading) -> reading.nameServers(entry)),
        said("cpuunits"), said("searchdomain"), said("timezone"), said("protection"),
        said("lock"), said("tags"), said("template"), said("hookscript"), said("entrypoint"), said("env"),
        numbered("dev", ProxmoxContainerConfig::sayLine), numbered("unused", ProxmoxContainerConfig::sayLine));

    private final @NonNull String text;
    private final @NonNull List<Taken> taken;
    private final @NonNull List<Microcopy> said;
    private final @Nullable Long statedRoom;
    private final @Nullable OwnAddress ownAddress;
    private final @NonNull List<String> nameServers;

    private ProxmoxContainerConfig(@NonNull String text, @NonNull Reading reading) {
        this.text = text;
        this.taken = List.copyOf(reading.taken);
        this.said = List.copyOf(reading.said);
        this.statedRoom = reading.root == null ? null : reading.root + reading.mounts;
        this.ownAddress = reading.ownAddress == null ? null : new OwnAddress(reading.ownAddress, reading.ownGateway);
        this.nameServers = List.copyOf(reading.nameServers);
    }

    /** @return the configuration a backup's first entry holds, read through the key table */
    public static @NonNull ProxmoxContainerConfig parse(@NonNull String config) {
        Reading reading = new Reading();
        List<String> kept = new ArrayList<>();
        List<String> description = new ArrayList<>();
        for (String raw : config.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("[")) {
                break;
            }
            kept.add(line);
            if (line.startsWith("#")) {
                description.add(line.substring(1).strip());
                continue;
            }
            int colon = line.indexOf(':');
            if (colon < 1) {
                sayLine(line, reading);
                continue;
            }
            Entry entry = new Entry(line.substring(0, colon).strip(), line.substring(colon + 1).strip(), line);
            Rule rule = KEYS.stream().filter(each -> each.key().test(entry.key())).findFirst().orElse(null);
            if (rule == null) {
                sayLine(entry, reading);
            } else {
                rule.treatment().read(entry, reading);
            }
        }
        reading.finish();
        if (!description.isEmpty()) {
            reading.said.addFirst(HohenheimMicrocopy.INSTANCE.of("imported_said_description")
                .withArg("text", String.join(" ", description)));
        }
        return new ProxmoxContainerConfig(String.join("\n", kept), reading);
    }

    /** @return the configuration's own section, as a record keeps it to say its lines again */
    public @NonNull String text() {
        return this.text;
    }

    /**
     * @return the bytes the root filesystem and every mount point the backup holds ({@code backup=1}) state by their
     *         {@code size=}; null when the root filesystem states none
     */
    public @Nullable Long statedRoom() {
        return this.statedRoom;
    }

    /**
     * The static IPv4 setting of the guest's first card ({@code net0}), which lives in the guest's own files and goes
     * on there after the import: a network of one's own that becomes its connection must give it that address
     * (OwnNetworks), as the daemon holds the card to the member's address and drops what it sends from another.
     *
     * @return null for a card on DHCP or with no IPv4 address
     */
    public @Nullable OwnAddress ownAddress() {
        return this.ownAddress;
    }

    /**
     * A guest's own static IPv4 setting, as its Proxmox configuration states it.
     *
     * @param address its address with its prefix, {@code 192.168.1.50/24}
     * @param gateway its gateway, null for none
     */
    public record OwnAddress(@NonNull String address, @Nullable String gateway) {
    }

    /** @return the name servers its {@code nameserver} line set inside the guest, in order; empty for none */
    public @NonNull List<String> nameServers() {
        return this.nameServers;
    }

    /**
     * Takes over every value the configuration gives into the settings that leave it at their default; a setting
     * the caller set wins over the backup's.
     *
     * AIDEV-NOTE: a form posts a switch it shows as off, so "left at its default" cannot be told from "set to its
     * default": the backup's value is then taken, and the lines say so, so nothing changes unseen.
     *
     * @throws Violations naming each setting only an administrator sets that the backup gives and the caller may not
     *         set, before anything is made
     */
    public @NonNull ImportedSettings takeOver(@NonNull Map<String, Object> settings, @NonNull AccessContext caller) {
        Map<String, Object> result = new LinkedHashMap<>(settings);
        Violations refused = new Violations();
        boolean admin = HohenheimAccess.isAdmin(caller);
        for (Taken one : this.taken) {
            if (!atDefault(one.field(), settings)) {
                continue;
            }
            if (one.operatorOnly() && !admin && !one.value().equals(one.field().getDefaultValue())) {
                refused.addAll(Violations.ofField("settings." + one.field().getName(), one.value(),
                    HohenheimMicrocopy.VIOLATIONS.of("import_setting_operator").withArg("setting", labelOf(one))
                        .withArg("value", one.words())));
                continue;
            }
            result.put(one.field().getName(), one.value());
        }
        if (!refused.isEmpty()) {
            throw refused;
        }
        return new ImportedSettings(result, this.text, this.lines(result));
    }

    /**
     * @return one sentence per setting: those the settings hold as the backup gave them taken over, those they hold
     *         otherwise not carried over, then every line the table says
     */
    public @NonNull List<Microcopy> lines(@NonNull Map<String, ?> settings) {
        List<Microcopy> lines = new ArrayList<>();
        List<Microcopy> kept = new ArrayList<>();
        for (Taken one : this.taken) {
            boolean same = holds(one, settings);
            (same ? lines : kept).add(HohenheimMicrocopy.INSTANCE.of(same ? "imported_taken" : "imported_kept")
                .withArg("setting", labelOf(one)).withArg("value", one.words()));
        }
        lines.addAll(kept);
        lines.addAll(this.said);
        return lines;
    }

    /** @return whether the settings leave the field at its declared default: empty, or a switch at its default */
    private static boolean atDefault(@NonNull Field<?, ?> field, @NonNull Map<String, ?> settings) {
        if (field instanceof BooleanField flag) {
            return RawValues.isOn(settings, flag) == Boolean.TRUE.equals(flag.getDefaultValue());
        }
        Object value = settings.get(field.getName());
        return value == null || value instanceof String text && text.isBlank();
    }

    /** @return whether the settings hold the value the backup gave */
    private static boolean holds(@NonNull Taken one, @NonNull Map<String, ?> settings) {
        Object current = settings.get(one.field().getName());
        if (one.field() instanceof BooleanField flag) {
            return one.value().equals(RawValues.isOn(settings, flag));
        }
        if (one.value() instanceof Number number) {
            Double held = RawValues.parsedDouble(current);
            return held != null && held == number.doubleValue();
        }
        return current instanceof String text && Objects.equals(GuestMacAddress.normalized(text), one.value());
    }

    private static @NonNull Microcopy labelOf(@NonNull Taken one) {
        return Objects.requireNonNull(one.field().getAttribute(FieldAttributes.LABEL_MICROCOPY),
            "a setting the key table takes over is labelled");
    }

    /** Says a line no row reads, verbatim: Hohenheim has no setting for it. */
    private static void sayLine(@NonNull Entry entry, @NonNull Reading reading) {
        sayLine(entry.line(), reading);
    }

    private static void sayLine(@NonNull String line, @NonNull Reading reading) {
        reading.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_no_setting").withArg("line", line));
    }

    private static @NonNull Rule key(@NonNull String name, @NonNull Treatment treatment) {
        return new Rule(name::equals, treatment);
    }

    /** @return the row of the keys {@code stem} followed by a number ({@code net0}, {@code mp3}) */
    private static @NonNull Rule numbered(@NonNull String stem, @NonNull Treatment treatment) {
        return new Rule(key -> key.startsWith(stem) && key.length() > stem.length()
            && key.substring(stem.length()).chars().allMatch(Character::isDigit), treatment);
    }

    private static @NonNull Rule prefixed(@NonNull String prefix, @NonNull Treatment treatment) {
        return new Rule(key -> key.startsWith(prefix), treatment);
    }

    /** @param why the reason the key leaves no line, stated where the row is declared */
    private static @NonNull Rule ignored(@NonNull String name, @NonNull String why) {
        Objects.requireNonNull(why);
        return key(name, (entry, reading) -> {
        });
    }

    /** @return the row of a key Hohenheim has no setting for, said verbatim */
    private static @NonNull Rule said(@NonNull String name) {
        return key(name, ProxmoxContainerConfig::sayLine);
    }

    /** @return {@code value}'s options ({@code a=1,b=2}), a first one without a name under {@code bare} */
    private static @NonNull Map<String, String> options(@NonNull String value, @NonNull String bare) {
        Map<String, String> options = new LinkedHashMap<>();
        for (String option : value.split(",")) {
            String trimmed = option.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            int equals = trimmed.indexOf('=');
            options.put(equals < 0 ? (options.isEmpty() ? bare : trimmed) : trimmed.substring(0, equals).strip(),
                equals < 0 ? trimmed : trimmed.substring(equals + 1).strip());
        }
        return options;
    }

    /** @return the bytes a volume's {@code size=} option states (Proxmox's binary K, M, G, T), null for none */
    private static @Nullable Long sizeOf(@Nullable String text) {
        if (text == null || !text.matches("\\d+(\\.\\d+)?[KMGT]?")) {
            return null;
        }
        char unit = Character.isLetter(text.charAt(text.length() - 1)) ? text.charAt(text.length() - 1) : 'B';
        double number = Double.parseDouble(unit == 'B' ? text : text.substring(0, text.length() - 1));
        int shift = switch (unit) {
            case 'K' -> 10;
            case 'M' -> 20;
            case 'G' -> 30;
            case 'T' -> 40;
            default -> 0;
        };
        return (long) (number * (1L << shift));
    }

    private static @NonNull Microcopy number(@NonNull Number value) {
        return HohenheimMicrocopy.INSTANCE.of("imported_value_number").withArg("number", value);
    }

    private static @NonNull Microcopy onOff(boolean on) {
        return HohenheimMicrocopy.INSTANCE.of(on ? "imported_value_on" : "imported_value_off");
    }

    /** What the table read so far. */
    private static final class Reading {

        private final List<Taken> taken = new ArrayList<>();
        private final List<Microcopy> said = new ArrayList<>();
        private boolean unprivilegedRead;
        private @Nullable Integer cores;
        private @Nullable Entry cpuTime;
        private @Nullable Long root;
        private long mounts;
        /** The first card's static IPv4 address as Proxmox writes it ({@code 192.168.1.50/24}), set inside the guest. */
        private @Nullable String ownAddress;
        /** The first card's static IPv4 gateway, set inside the guest. */
        private @Nullable String ownGateway;
        /** The name servers Proxmox wrote into the guest's resolv.conf, as its {@code nameserver} line names them. */
        private final List<String> nameServers = new ArrayList<>();

        private void take(@NonNull Field<?, ?> field, @NonNull Object value, @NonNull Microcopy words,
                          boolean operatorOnly) {
            this.taken.add(new Taken(field, value, words, operatorOnly));
        }

        /** Its name servers, said as what the guest asks; a line naming no address is said verbatim. */
        private void nameServers(@NonNull Entry entry) {
            for (String address : entry.value().split("[\\s,;]+")) {
                if (IpRanges.parseLiteral(address) != null) {
                    this.nameServers.add(address);
                }
            }
            if (this.nameServers.isEmpty()) {
                sayLine(entry, this);
                return;
            }
            this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_name_server")
                .withArg("servers", String.join(", ", this.nameServers)));
        }

        /** An amount in MB: memory, or swap beyond it (none at 0). */
        private void megabytes(@NonNull Field<?, ?> field, @NonNull Entry entry) {
            Integer megabytes = RawValues.parsedInt(entry.value());
            if (megabytes == null || megabytes < 0) {
                sayLine(entry, this);
                return;
            }
            this.take(field, megabytes, megabytes == 0 ? HohenheimMicrocopy.INSTANCE.of("imported_value_none")
                : HohenheimMicrocopy.INSTANCE.of("imported_value_bytes").withArg("bytes",
                    ByteUnit.MEGABYTE.bytes(megabytes)), false);
        }

        /** Its cores, which the CPU limit's whole number pins as many of (IncusDefinitions limits.cpu). */
        private void cores(@NonNull Entry entry) {
            Integer count = RawValues.positiveInt(entry.value());
            if (count == null) {
                sayLine(entry, this);
                return;
            }
            this.cores = count;
            this.take(SystemContainerKind.CPU_LIMIT, count.doubleValue(), number(count), false);
        }

        private void unprivileged(@NonNull Entry entry) {
            this.unprivilegedRead = true;
            boolean privileged = !"1".equals(entry.value());
            this.take(SystemContainerKind.PRIVILEGED_FLAG, privileged, onOff(privileged), true);
        }

        /** nesting is the nesting setting, fuse needs none (see the table); any other feature turned on is said. */
        private void features(@NonNull Entry entry) {
            for (Map.Entry<String, String> feature : options(entry.value(), "").entrySet()) {
                boolean on = "1".equals(feature.getValue());
                switch (feature.getKey()) {
                    case "nesting" -> this.take(SystemContainerKind.NESTING, on, onOff(on), true);
                    case "fuse" -> {
                        // Every system container mounts FUSE with no setting (SystemContainerKind.NESTING).
                    }
                    default -> {
                        if (!"0".equals(feature.getValue())) {
                            sayLine(entry.key() + ": " + feature.getKey() + "=" + feature.getValue(), this);
                        }
                    }
                }
            }
        }

        /**
         * The first network card: its address (hwaddr) and rate limit taken over, its name, bridge, VLAN, firewall,
         * static addresses and gateways said; every further card said whole.
         *
         * AIDEV-NOTE: a rate is in megabytes per second (Proxmox's "Rate limit (MB/s)"), the network limit in Mbit/s.
         */
        private void network(@NonNull Entry entry) {
            if (!entry.key().equals("net0")) {
                this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_card").withArg("line", entry.line()));
                return;
            }
            for (Map.Entry<String, String> option : options(entry.value(), "name").entrySet()) {
                String value = option.getValue();
                switch (option.getKey()) {
                    case "name" -> {
                        if (!value.equals("eth0")) {
                            this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_card_name")
                                .withArg("name", value));
                        }
                    }
                    case "hwaddr" -> {
                        String address = GuestMacAddress.normalized(value);
                        if (address == null) {
                            sayLine(entry.key() + ": hwaddr=" + value, this);
                        } else {
                            this.take(SystemContainerKind.MAC_ADDRESS, address,
                                HohenheimMicrocopy.INSTANCE.of("imported_value_text").withArg("text", address), true);
                        }
                    }
                    case "bridge" -> this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_bridge")
                        .withArg("bridge", value).withArg("network", Objects.requireNonNull(
                            SystemContainerKind.NETWORK_MODE.getAttribute(FieldAttributes.LABEL_MICROCOPY)))
                        .withArg("mode", GuestNetworkMode.LOCAL_NETWORK.label()));
                    case "firewall" -> {
                        if ("1".equals(value)) {
                            this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_firewall"));
                        }
                    }
                    case "ip", "ip6" -> {
                        if (!List.of("dhcp", "manual", "auto").contains(value)) {
                            this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_address")
                                .withArg("address", value));
                            if (option.getKey().equals("ip")) {
                                this.ownAddress = value;
                            }
                        }
                    }
                    case "gw", "gw6" -> {
                        this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_gateway")
                            .withArg("gateway", value));
                        if (option.getKey().equals("gw")) {
                            this.ownGateway = value;
                        }
                    }
                    case "tag" -> this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_vlan")
                        .withArg("tag", value));
                    case "rate" -> {
                        Double megabytes = RawValues.parsedDouble(value);
                        if (megabytes == null || megabytes <= 0) {
                            sayLine(entry.key() + ": rate=" + value, this);
                        } else {
                            int mbit = (int) Math.max(1, Math.round(megabytes * 8));
                            this.take(SystemContainerKind.NETWORK_LIMIT_MBIT, mbit,
                                HohenheimMicrocopy.INSTANCE.of("imported_value_mbit").withArg("mbit", mbit), false);
                        }
                    }
                    case "type" -> {
                        // veth, the one kind a Proxmox container's card is; an Incus container's card is one too.
                    }
                    default -> sayLine(entry.key() + ": " + option.getKey() + "=" + value, this);
                }
            }
        }

        /** Its start order and the wait after it came up taken over; the wait before the next stopped said. */
        private void startup(@NonNull Entry entry) {
            for (Map.Entry<String, String> option : options(entry.value(), "order").entrySet()) {
                Integer number = RawValues.parsedInt(option.getValue());
                switch (option.getKey()) {
                    case "order" -> {
                        if (number == null || number < 0) {
                            sayLine(entry.key() + ": order=" + option.getValue(), this);
                        } else {
                            this.take(SystemContainerKind.START_ORDER, number, number(number), false);
                        }
                    }
                    case "up" -> {
                        if (number == null || number < 0) {
                            sayLine(entry.key() + ": up=" + option.getValue(), this);
                        } else {
                            this.take(SystemContainerKind.START_WAIT, number, HohenheimMicrocopy.INSTANCE
                                .of("imported_value_wait").withArg("wait", Duration.ofSeconds(number)), false);
                        }
                    }
                    default -> sayLine(entry.key() + ": " + option.getKey() + "=" + option.getValue(), this);
                }
            }
        }

        /** Hohenheim starts again what ran when its server stopped: only a guest Proxmox did not start is said. */
        private void onboot(@NonNull Entry entry) {
            if (!"1".equals(entry.value())) {
                this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_onboot"));
            }
        }

        /**
         * Its root filesystem's size is said, never a root disk limit: the backup's sizes are measured on Proxmox's
         * file system, and the unpacked files can take more here; its storage name is Proxmox's.
         */
        private void rootfs(@NonNull Entry entry) {
            this.root = sizeOf(options(entry.value(), "volume").get("size"));
            if (this.root != null) {
                this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_root_disk").withArg("setting",
                    Objects.requireNonNull(SystemContainerKind.ROOT_DISK_GB.getAttribute(
                        FieldAttributes.LABEL_MICROCOPY))).withArg("size", this.root));
            }
        }

        /**
         * A mount point the backup holds ({@code backup=1} on a volume) is in the archive and lands inside the guest
         * at its path; any other (a host folder bound in, a volume left out of backups) is said.
         */
        private void mountPoint(@NonNull Entry entry) {
            Map<String, String> options = options(entry.value(), "volume");
            boolean held = "1".equals(options.get("backup"));
            if (held) {
                Long size = sizeOf(options.get("size"));
                this.mounts += size == null ? 0 : size;
            }
            if (!held || String.valueOf(options.get("volume")).startsWith("/")) {
                this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_mount").withArg("line", entry.line()));
            }
        }

        /**
         * What only the whole configuration says: no {@code unprivileged} line is a privileged container, and a CPU
         * time limit is the CPU limit only where no cores are given; one below the cores is said.
         */
        private void finish() {
            if (!this.unprivilegedRead) {
                this.take(SystemContainerKind.PRIVILEGED_FLAG, true, onOff(true), true);
            }
            if (this.cpuTime == null) {
                return;
            }
            Double cpus = RawValues.parsedDouble(this.cpuTime.value());
            if (cpus == null || cpus < 0) {
                sayLine(this.cpuTime, this);
            } else if (cpus > 0 && this.cores == null) {
                this.take(SystemContainerKind.CPU_LIMIT, cpus, number(cpus), false);
            } else if (cpus > 0 && cpus < this.cores) {
                this.said.add(HohenheimMicrocopy.INSTANCE.of("imported_said_cpu_time").withArg("cpus", cpus)
                    .withArg("cores", this.cores));
            }
        }
    }
}
