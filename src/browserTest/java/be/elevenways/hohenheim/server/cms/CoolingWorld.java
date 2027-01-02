package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.DrivesOutOfUse;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;

import java.time.Duration;
import java.time.Instant;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The machines of a server's temperatures and fans (board FO187): Gobelijn's own hwmon tree (FACTS-gobelijn-hwmon,
 * 2026-12-16) read minute by minute, its drives, its privileged helper's fan-control arm, and Lambik, an iMac whose
 * fans run themselves.
 *
 * AIDEV-NOTE: the minutes are stamped from a base the caller picks two days ahead, as in ServerTroubleJourneyTest: the
 * kept levels only move forward. Each server is a machine of its own (an ssh target each), driven through its record.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class CoolingWorld {

    /**
     * Gobelijn's hwmon temperatures as the minute's script prints them (chip, millidegrees, limit, critical, device,
     * label), its processor's Tccd1 and its RX 6700 XT left to each minute; its Raphael graphics states no limit.
     */
    private static final String GOBELIJN_SENSORS = String.join("\n",
        "nvme 57850 82850 84850 nvme0 Composite", "nvme 48850 82850 84850 nvme1 Composite",
        "k10temp 59625 - - 0000:00:18.3 Tctl", "spd5118 44500 55000 85000 1-0051 -",
        "spd5118 43250 55000 85000 1-0053 -",
        "amdgpu 56000 - - 0000:12:00.0 edge", "nct6799 0 - - nct6775.656 PCH_CHIP_CPU_MAX_TEMP",
        "nct6799 0 - - nct6775.656 PCH_CHIP_TEMP", "nct6799 59625 - - nct6775.656 TSI0_TEMP",
        "nct6799 42000 80000 80000 nct6775.656 SYSTIN", "nct6799 47000 80000 80000 nct6775.656 CPUTIN",
        "nct6799 25000 127000 0 nct6775.656 AUXTIN0", "nct6799 59500 80000 - nct6775.656 SMBUSMASTER 0",
        "nct6799 92000 - - nct6775.656 AUXTIN5", "");

    /**
     * Gobelijn's devices as its heartbeat's shell read finds them (HostDevices): the RX 6700 XT in a slot with its
     * sound, and the processor's own Raphael graphics in a slot with the processor's Secure Processor, USB and sound
     * (maker 1022), each named by the machine's id database.
     */
    private static final String GOBELIJN_DEVICES = String.join("\n", "@@apart", "20", "@@pci",
        "0000:03:00.0 0x030000 0 0x1002 0x73df amdgpu", "0000:03:00.1 0x040300 0 0x1002 0xab28 snd_hda_intel",
        "0000:12:00.0 0x030000 1 0x1002 0x164e amdgpu", "0000:12:00.1 0x040300 0 0x1002 0x1640 snd_hda_intel",
        "0000:12:00.2 0x108000 0 0x1022 0x1649 ccp", "0000:12:00.3 0x0c0330 0 0x1022 0x15b6 xhci_hcd",
        "0000:12:00.4 0x0c0330 0 0x1022 0x15b7 xhci_hcd", "0000:12:00.6 0x040300 0 0x1022 0x15e3 snd_hda_intel",
        "@@route", "@@drm", "renderD128 0000:03:00.0", "card0 0000:03:00.0", "renderD129 0000:12:00.0",
        "card1 0000:12:00.0", "@@names",
        "0000:03:00.0 \"VGA compatible controller\" \"Advanced Micro Devices, Inc. [AMD/ATI]\" \"Navi 22 [Radeon RX"
            + " 6700/6700 XT/6750 XT / 6800M/6850M XT]\" -rc1 \"Sapphire Technology Limited\" \"Device e445\"",
        "0000:12:00.0 \"VGA compatible controller\" \"Advanced Micro Devices, Inc. [AMD/ATI]\" \"Raphael\" -rc6"
            + " \"ASUSTeK Computer Inc.\" \"Device 8877\"",
        "@@end", "");

    /**
     * The RX 6700 XT's name as the temperatures, the read and the warning say it: the marketing name of the one
     * Gobelijn's devices read gives it, "Navi 22 [Radeon RX 6700/6700 XT/6750 XT / 6800M/6850M XT]", cut at a whole
     * model.
     */
    static final String RX_6700_XT = "Radeon RX 6700/6700 XT";

    /** Lambik, an iMac: its processor's coretemp and the Apple sensors no source claims; no fan chip it may drive. */
    private static final String LAMBIK_SENSORS = String.join("\n",
        "coretemp 47000 100000 100000 coretemp.0 Package id 0", "coretemp 45000 100000 100000 coretemp.0 Core 0",
        "applesmc 39000 - - applesmc.768 TA0P", "@@hh fan", "applesmc 1 1200 - -", "");

    private static final long GIB = 1024L * 1024 * 1024;

    private CoolingWorld() {
    }

    /** @return a new admitted server that is a machine of its own: its own ssh target */
    static int machine(String name, Deque<Runnable> cleanUp) {
        int id = HostFixtures.admittedDockerHost(name, 16_384);
        cleanUp.push(() -> HostFixtures.remove(id));
        Models.get(HostModel.class).find().where(HostModel.ID.eq(id))
            .assign(HostModel.SSH_TARGET, "root@" + name + ".test").bypassBehaviours().updateAll();
        return id;
    }

    static Row server(int id) {
        return Objects.requireNonNull(Models.get(HostModel.class).findById(id));
    }

    /**
     * Gobelijn's four drives the inventory read, by serial: botany and argon by their one filesystem, an empty one in
     * enclosure slot 2, and the system drive; removed when the journey ends. Its devices are read as its heartbeat
     * reads them, through its shell (a {@link Helper} installed for it), which names its two graphics cards.
     */
    static void gobelijnDrives(int serverId, Deque<Runnable> cleanUp) {
        drive(serverId, "ZA19CECT", "[{\"kind\":\"filesystem\",\"name\":\"botany\"}]", null);
        drive(serverId, "Z8414GCY", "[{\"kind\":\"filesystem\",\"name\":\"argon\"}]", null);
        drive(serverId, "ZVT291ZC", "[]", "Bay 2");
        drive(serverId, "MS150100TTS000023091", "[{\"kind\":\"system\"}]", null);
        cleanUp.push(() -> Models.get(HostDriveModel.class).find()
            .where(HostDriveModel.SERVER_ID.eq(serverId)).all().forEach(Models.get(HostDriveModel.class)::delete));
        HostDevices.observe(server(serverId), null);
    }

    /** Adds a drive the inventory read, by serial (its identity), with what it holds and its enclosure slot. */
    static void drive(int serverId, String identity, String holds, String slot) {
        Row drive = Models.get(HostDriveModel.class).createEmptyRow();
        drive.set(HostDriveModel.SERVER_ID, serverId);
        drive.set(HostDriveModel.IDENTITY, identity);
        drive.set(HostDriveModel.SERIAL, identity);
        drive.set(HostDriveModel.HOLDS, holds);
        drive.set(HostDriveModel.BAY_SLOT, slot);
        Models.get(HostDriveModel.class).save(drive);
    }

    /** Records the server's storage reading as SMART read it at {@code at}. */
    static void drives(int serverId, Instant at, StorageDevice... devices) {
        Row row = server(serverId);
        HostStorage.record(row, List.of(devices), at);
        Models.get(HostModel.class).save(row);
    }

    /** @return Gobelijn's four drives against their own limits: botany, argon, the empty one, the system drive */
    static StorageDevice[] gobelijnHeat(int botany, int argon, int empty) {
        return new StorageDevice[] {heat("ZA19CECT", botany, 70), heat("Z8414GCY", argon, 55),
            heat("ZVT291ZC", empty, 60), heat("MS150100TTS000023091", 58, 85)};
    }

    private static StorageDevice heat(String serial, int celsius, int limit) {
        return StorageDevice.judged(StorageHealthSources.SMART.id(), serial, StorageHealth.HEALTHY, null, null)
            .withTemperature(new DriveTemperature(celsius, limit, true, false));
    }

    static String say(Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** Stores the check of the server's privileged helper as having found that version installed. */
    static void helperVersion(int serverId, int version) {
        HostPreflight.storeCheck(server(serverId), PrivilegedHelperCheck.NAME,
            PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(version), "true"));
    }

    /** The machines' minute readings, each its processor counters running on. */
    static final class Minutes {

        private final Instant base;
        private long busy = 1_000;
        private long idle = 8_000;

        /** What Gobelijn's boost files say each minute ({@code global 1}), null for a minute that reads none. */
        volatile String boost;

        /**
         * Gobelijn's cards whose driver takes a level, as the minute reads them ({@link Helper#cards}), null for a
         * minute that reads none.
         */
        volatile Helper cards;

        /** The RX 6700 XT's junction each minute, in degrees; its edge reads 45 of 110 and its memory 42 of 105. */
        volatile int junction = 52;

        /** Whether the RX 6700 XT sleeps: its chip is said asleep and none of its inputs read. */
        volatile boolean rxAsleep;

        Minutes(Instant base) {
            this.base = base;
        }

        /** Reads Gobelijn's minute {@code k}: its sensors with its processor at {@code processor}, then its fans. */
        void read(int serverId, int k, int processor, String fans) {
            this.read(serverId, k, processor, null, fans);
        }

        /**
         * Reads Gobelijn's minute {@code k} as {@link #read(int, int, int, String)} does, the helper's guard having
         * seen the processor at {@code peak} since the fans were last set; null for no guard reading.
         */
        void read(int serverId, int k, int processor, Integer peak, String fans) {
            this.settle(serverId, k, GOBELIJN_SENSORS + (this.rxAsleep ? "amdgpu asleep - - 0000:03:00.0 -\n"
                : "amdgpu 45000 - 110000 0000:03:00.0 edge\namdgpu " + this.junction * 1000
                + " - 110000 0000:03:00.0 junction\namdgpu 42000 - 105000 0000:03:00.0 mem\n")
                + "k10temp " + processor * 1000 + " - - 0000:00:18.3 Tccd1\n"
                + (peak == null ? "" : "@@hh temp_peak\nk10temp " + peak * 1000 + " - - 0000:00:18.3 Tccd1\n")
                + "@@hh fan\namdgpu 1 0 83 2\nnct6799 1 0 185 5\nnct6799 3 0 0 5\nnct6799 4 0 255 0\n" + fans
                + (this.boost == null ? "" : "@@hh boost\n" + this.boost + "\n")
                + (this.cards == null ? "" : this.cards.cardLines()));
        }

        /** Reads Lambik's minute {@code k}: its sensors, and a processor whose kernel offers no boost file. */
        void readLambik(int serverId, int k) {
            this.settle(serverId, k, LAMBIK_SENSORS + "@@hh boost\n");
        }

        private void settle(int serverId, int k, String sensors) {
            this.busy += 100;
            this.idle += 900;
            HostReadings.Reading reading = Objects.requireNonNull(HostReadings.parse(HostFixtures.minuteOutput(
                this.busy, 0, this.idle, 0, 8_192_000, 1_024_000, 1_000_000_000L, 0, 0, "86400.55", sensors,
                100 * GIB + " " + 40 * GIB + " /\n")));
            UsageTrouble.settle(serverId, reading, this.base.plus(Duration.ofMinutes(k)).plusSeconds(10));
        }

        /** Reads a machine's minute {@code k}: Lambik's sensors, then the parts its own script printed. */
        void readWith(int serverId, int k, String parts) {
            this.settle(serverId, k, LAMBIK_SENSORS + parts);
        }
    }

    /**
     * Gobelijn's privileged helper as its arms answer: each fan-control call kept as its arguments, each other call
     * as its verb and arguments; the processor-boost arm sets and prints its global boost file, the card-speed arm
     * sets and prints the level of the card of that address and ids, the drive-stop arm answers {@link #stop} for each
     * drive, and the boost files, the cards' levels and its devices read as they stand; a refusal when one is set. What
     * a minute asks of any other arm (the sign-ins over SSH) is no part of the cooling: answered and not kept.
     */
    static final class Helper implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH)
            + "' ([a-z]+(?:-[a-z]+)+)((?: '[^']*')*)");

        private static final Set<String> COOLING = Stream.of(PrivilegedHelper.Verb.FAN_CONTROL,
            PrivilegedHelper.Verb.PROCESSOR_BOOST, PrivilegedHelper.Verb.CARD_SPEED, PrivilegedHelper.Verb.DRIVE_STOP)
            .map(PrivilegedHelper.Verb::token).collect(Collectors.toUnmodifiableSet());

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile String refusal;

        /** Whether the machine's processor boosts. */
        volatile boolean boostOn = true;

        /** What drive-stop says of a drive: stopped (found spinning) or asleep. */
        volatile String stop = DrivesOutOfUse.STOPPED;

        /** Each card whose driver takes a level, by address: its ids, driver and level, as the minute reads them. */
        final Map<String, String[]> levels = new ConcurrentHashMap<>(Map.of(
            "0000:03:00.0", new String[] {"1002:73df", "amdgpu", CardSpeed.AUTO},
            "0000:12:00.0", new String[] {"1002:164e", "amdgpu", CardSpeed.AUTO}));

        /** The addresses of the cards that sleep: the level of each is said asleep. */
        final Set<String> sleeping = ConcurrentHashMap.newKeySet();

        /** @return the minute's card part: one line a card, in the order of their addresses */
        String cardLines() {
            StringBuilder said = new StringBuilder("@@hh card_speed\n");
            new TreeMap<>(this.levels).forEach((address, card) -> said.append(address).append(' ').append(card[0])
                .append(' ').append(card[1]).append(' ').append(this.sleeping.contains(address) ? "asleep" : card[2])
                .append('\n'));
            return said.toString();
        }

        /** @return the calls since the last take, and forgets them */
        List<String> take() {
            List<String> taken = List.copyOf(this.calls);
            this.calls.clear();
            return taken;
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            if (script.equals(ProcessorBoost.READ)) {
                return new Result(0, "@@hh boost\nglobal " + (this.boostOn ? 1 : 0) + "\n");
            }
            if (script.equals(CardSpeed.READ)) {
                return new Result(0, this.cardLines());
            }
            if (script.contains("lspci -D -mm")) {
                return new Result(0, GOBELIJN_DEVICES);
            }
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            String verb = call.group(1);
            String args = call.group(2).replace("'", "").trim();
            if (!COOLING.contains(verb)) {
                return new Result(0, "");
            }
            this.calls.add(verb.equals(PrivilegedHelper.Verb.FAN_CONTROL.token()) ? args : verb + " " + args);
            if (this.refusal != null) {
                return new Result(77, "hohenheim-helper: refused: " + this.refusal);
            }
            if (verb.equals(PrivilegedHelper.Verb.PROCESSOR_BOOST.token())) {
                this.boostOn = args.endsWith(" " + ProcessorBoost.ON);
                return new Result(0, "boost global " + (this.boostOn ? ProcessorBoost.ON : ProcessorBoost.OFF));
            }
            if (verb.equals(PrivilegedHelper.Verb.CARD_SPEED.token())) {
                String[] asked = args.split(" ");
                String[] card = this.levels.get(asked[1]);
                if (card == null || !card[0].equals(asked[2])) {
                    return new Result(77, "hohenheim-helper: refused: no such card");
                }
                card[2] = asked[3];
                return new Result(0, "card " + asked[1] + " " + asked[3]);
            }
            if (verb.equals(PrivilegedHelper.Verb.DRIVE_STOP.token())) {
                StringBuilder said = new StringBuilder();
                for (String serial : args.split(" ")) {
                    said.append(this.stop).append(' ').append(serial).append('\n');
                }
                return new Result(0, said.toString());
            }
            return new Result(0, "");
        }
    }
}
