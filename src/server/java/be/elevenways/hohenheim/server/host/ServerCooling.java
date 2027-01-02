package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * A machine's temperatures and fans (board FO187): what is how hot against its own limit, the fans of the one fan chip
 * Hohenheim may drive, what each cools, and each minute the speed of every fan an operator gave to the drives or the
 * processor, set through the privileged helper.
 *
 * AIDEV-NOTE: one state per MACHINE, on the record it is read and driven through (ServerMachines#shellRecord): the
 * minute reading of that record settles it, every other record of the machine reads it there. Ships OFF: a fan nobody
 * chose for is the mainboard's, and Hohenheim writes nothing to the machine for it.
 *
 * AIDEV-NOTE: THE RULE (board FO187, approved 2026-12-16; the processor's part a line since LE4). A fan that cools the
 * drives follows the drive CLOSEST TO ITS OWN LIMIT, not the hottest; one that cools the processor follows the
 * processor. It turns at full from {@link DriveTemperature#NEAR} degrees under the followed limit, at
 * {@link #SLOWEST_PERCENT} from {@link #SLOWEST_UNDER} degrees under it, on a straight line between. Every fan Hohenheim
 * drives turns at the HIGHER of that and the same line drawn for the processor against its own limit, and at full
 * whenever a temperature it follows is not known: a processor without a known limit, a machine whose drives were not
 * read within {@link #DRIVE_FOLLOW_AGE}. The processor is followed at the highest it read since the fans were last set
 * ({@link #PEAK_FILE}), never at one instant a minute: under load it swings by twenty degrees within seconds. A drive
 * asleep or reporting no temperature is not followed (it makes no heat); a machine none of whose drives reports one
 * has no drive to follow. A drive out of use (DrivesOutOfUse) is never followed and its last temperature is no
 * temperature not known: it is said as out of use beside the temperatures. The drive the page and the read name as
 * followed is the rule's answer at the moment they are read ({@link #followedDrive}), never the one the last minute
 * set the fans by: a drive taken out of use between two minutes is no longer named as followed.
 *
 * AIDEV-NOTE: SAFE WHEN IN DOUBT is the helper's part: each successful {@code fan-control set} is Hohenheim's last word,
 * and a unit of the machine sets every connector Hohenheim drives to full at its start and whenever that word is older
 * than {@link #LAST_WORD_SECONDS} (install-host.sh). So Hohenheim sets its fans every minute, also when nothing
 * changed. A connector given back to the mainboard is released into the mode the chip had when Hohenheim took it.
 *
 * AIDEV-NOTE: drive temperatures are the storage reading's (SMART, HostStorage), read at the heartbeat: hourly for a
 * Docker server, every 15 minutes for an Incus one. The freshest reading of the machine's records is followed.
 *
 * AIDEV-NOTE: a thing that is a device (ThermalSources.Thing#device: a graphics card) is one row per device, at its
 * input closest to its own limit (an amdgpu card's edge, junction or memory). Every fan Hohenheim drives also turns at
 * the HIGHER of its rule and the same line drawn for the card closest to its limit, by the highest it read since the
 * fans were last set, as the processor is: a card moves forty degrees in five seconds. A card stating no limit is not
 * followed, as a fan never followed one before. The warning (UsageTrouble.Rule#DRIVE_HEAT) and the row's mark judge
 * the card by its HELD figure ({@link ThingHeat#held}): of this minute's reading and the one before it, the farther
 * under its limit, so a card is close to its limit only where it stayed there across a minute, never by one sample.
 * The row's degrees are the reading now.
 *
 * AIDEV-NOTE: a card that sleeps is not woken to be read (HostReadings): its row says so, with no degrees and never the
 * last it read. It makes no heat, so no fan follows it and a warning of its heat is over, as with a drive asleep; only
 * an input that is there and not read is a temperature not known.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerCooling {

    /** The capabilities key of a machine's state, on the record it is driven through. */
    static final String KEY = "cooling";

    /** The capabilities key of what each fan cools, on the same record. */
    static final String CHOSEN_KEY = "cooling_chosen";

    /** server_set's argument: what each fan cools, {@code <connector>=<what>}, comma separated. */
    public static final String FANS = "fans";

    /** server_set's entry for {@link #FANS}. */
    public static final FormEntry FANS_ENTRY = Plain.of(StringField.builder(FANS)
        .help(HohenheimMicrocopy.HELP.of("server_fans")).build());

    /** Degrees under the followed limit from which a fan turns at its slowest. */
    public static final int SLOWEST_UNDER = 20;

    /** The slowest a fan Hohenheim drives turns, in percent of full: slower, some fans stop. */
    public static final int SLOWEST_PERCENT = 40;

    /** The pwm value of full speed. */
    public static final int FULL_PWM = 255;

    /** How old Hohenheim's last word may grow before the machine sets its driven fans to full: the helper's. */
    public static final int LAST_WORD_SECONDS = 180;

    /** How old a drive reading may be for a fan to follow it; an older one is no temperature known. */
    public static final Duration DRIVE_FOLLOW_AGE = Duration.ofMinutes(75);

    /**
     * Where the helper's guard keeps the machine's highest temperatures since the fans were last set (its
     * {@code FAN_PEAK}), read by the minute's reading (HostReadings.Reading#peaks); absent where no fan is driven.
     */
    public static final String PEAK_FILE = "/run/hohenheim-fans.peak";

    /** The read lines this says. */
    public static final String READ_TEMPERATURES = "temperatures";
    public static final String READ_FANS = "fans";
    public static final String READ_FANS_EMPTY = "fans_empty";
    public static final String READ_FANS_FOLLOW = "fans_follow";
    public static final String READ_FANS_SAFE = "fans_safe";

    /**
     * What a fan cools: one choice per fan.
     *
     * @param token   its stored token, as server_set takes it
     * @param follows what it follows in the machine's heat, null for a fan Hohenheim leaves to the mainboard
     */
    public record FanCools(@NonNull String token, @Nullable Function<Heat, Followed> follows) {

        /** @return whether Hohenheim sets the fan's speed */
        public boolean driven() {
            return this.follows != null;
        }

        /** @return what it cools, as the choice offers it */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_cools_" + this.token);
        }
    }

    /** The default: Hohenheim touches nothing on the connector. */
    public static final FanCools MAINBOARD = new FanCools("mainboard", null);

    /** The drives: the drive closest to its own limit. */
    public static final FanCools DRIVES = new FanCools("drives", Heat::closestDrive);

    /** The processor. */
    public static final FanCools PROCESSOR = new FanCools("processor", Heat::processor);

    /** Every choice, in the order offered. */
    public static final List<FanCools> COOLS = List.of(MAINBOARD, DRIVES, PROCESSOR);

    /**
     * A temperature a fan follows.
     *
     * @param drive the drive's identity (its serial) or the card's device, null for the processor
     */
    public record Followed(@Nullable String drive, int celsius, int limit) {

        /** @return degrees under its limit, negative over it */
        public int under() {
            return this.limit - this.celsius;
        }

        /** @return the one of {@code followed} closest to its own limit, the hotter of two as close; null for none */
        static @Nullable Followed closest(@NonNull List<Followed> followed) {
            return followed.stream().min(Comparator.comparingInt(Followed::under)
                .thenComparing(Comparator.comparingInt(Followed::celsius).reversed())).orElse(null);
        }
    }

    /**
     * The temperatures fans follow.
     *
     * @param processor the processor against its limit, null where either is not known
     * @param drives    each drive against its limit, null where the drives were not read recently
     * @param cards     each card that states a limit, against it
     */
    public record Heat(@Nullable Followed processor, @Nullable List<Followed> drives, @NonNull List<Followed> cards) {

        /** @return the drive closest to its own limit, the hotter of two as close; null for none known */
        public @Nullable Followed closestDrive() {
            return this.drives == null ? null : Followed.closest(this.drives);
        }

        /** @return the card closest to its own limit, null for none that states one */
        public @Nullable Followed closestCard() {
            return Followed.closest(this.cards);
        }
    }

    /**
     * One fan connector of the machine's fan chip.
     *
     * @param turnedRpm its speed when it was last seen turning, null where nothing ever turned there
     * @param turnedAt  when that was
     * @param topRpm    the fastest it was ever seen turning
     */
    public record Connector(int number, @Nullable Integer rpm, @Nullable Integer pwm, @Nullable Integer mode,
                            @Nullable Integer turnedRpm, @Nullable Instant turnedAt, @Nullable Integer topRpm) {

        /** @return whether a fan was ever seen turning there */
        public boolean hasFan() {
            return this.turnedAt != null;
        }

        /** @return whether a fan that turned there stands still now */
        public boolean still() {
            return hasFan() && this.rpm != null && this.rpm == 0;
        }

        /** @return whether it turns at full now, as the chip holds it */
        public boolean full() {
            return Objects.equals(this.mode, 0) || Objects.equals(this.pwm, FULL_PWM);
        }

        /** @return whether the chip's own mode decides its speed, not a speed set on it */
        public boolean chipDecides() {
            return this.mode != null && this.mode >= ThermalSources.CHIP_MODES_FROM;
        }
    }

    /**
     * One input of a device's sensors (an amdgpu card's edge, junction or memory), against its own limit.
     *
     * @param label the input's {@code temp*_label}, null without one
     * @param limit its own limit, null where it states none
     */
    public record Input(@Nullable String label, int celsius, @Nullable Integer limit) {

        /** @return its name as a person says it: a known label's words, else the kernel's own label */
        public @NonNull Microcopy words() {
            if (this.label != null && INPUT_LABELS.contains(this.label)) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_input_" + this.label);
            }
            return this.label == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_input_unnamed")
                : Microcopy.literal(this.label);
        }
    }

    /** The inputs of a device's sensors a person reads by a name of their own: amdgpu's (ThermalSources). */
    private static final List<String> INPUT_LABELS = List.of("edge", "junction", "mem");

    /**
     * A thing's temperature as last read, against its own limit where it states one.
     *
     * @param device the device it is one of, null for a thing that is no device ({@link ThermalSources.Thing#device})
     * @param held   for a device, the farther under its limit of this minute's reading and the one before, null
     * @param celsius its degrees, null for a device that sleeps ({@link #asleep}): nothing of it was read
     *               where it states no limit or the minute before was not read
     * @param inputs for a device, each input of its sensors in the order read; empty for any other thing
     */
    public record ThingHeat(ThermalSources.@NonNull Thing thing, @Nullable String device, @Nullable Integer celsius,
                            @Nullable Integer limit, @Nullable Followed held, @NonNull List<Input> inputs) {

        public ThingHeat {
            inputs = List.copyOf(inputs);
        }

        /** A device that sleeps. */
        static @NonNull ThingHeat sleeping(ThermalSources.@NonNull Thing thing, @Nullable String device) {
            return new ThingHeat(thing, device, null, null, null, List.of());
        }

        /** @return whether it is a device that sleeps, which is never woken to be read */
        public boolean asleep() {
            return this.celsius == null;
        }

        /** @return whether it is close to its limit: a device by its held figure, any other by its reading */
        public boolean near() {
            return this.thing.device() ? this.held != null && ServerCooling.near(this.held.celsius(),
                this.held.limit()) : this.celsius != null && ServerCooling.near(this.celsius, this.limit);
        }

        /** @return its reading against its limit, null where it states none or sleeps */
        @Nullable Followed followed() {
            return this.limit == null || this.celsius == null ? null
                : new Followed(this.device, this.celsius, this.limit);
        }

        /**
         * @return whether it is closer to its own limit than {@code other}: one stating no limit first, as how far it
         *         is under one is not known (a processor's input without one sends the fans to full), then the less
         *         far under it, then the hotter
         */
        boolean closerThan(@NonNull ThingHeat other) {
            if ((this.limit == null) != (other.limit == null)) {
                return this.limit == null;
            }
            if (this.limit != null && this.limit - this.celsius != other.limit - other.celsius) {
                return this.limit - this.celsius < other.limit - other.celsius;
            }
            return this.celsius > other.celsius;
        }
    }

    /**
     * Why Hohenheim could not set the fans it was told to set.
     *
     * @param words      the helper's words, null where the fan chip was not read at all
     * @param since      since when
     * @param connectors the connectors it could not set
     */
    public record Refusal(@Nullable String words, @NonNull Instant since, @NonNull List<Integer> connectors) {
    }

    /**
     * A machine's state as its last minute left it.
     *
     * @param chip       the fan chip Hohenheim may drive, null for none (or two it cannot tell apart)
     * @param connectors its connectors, by number
     * @param things     the things of the machine with a temperature, hottest reading each
     * @param taken      the connectors Hohenheim drives on the machine, given back to the chip when released
     * @param refusal    why the fans were not set at the last minute, null when they were
     */
    public record State(@Nullable String chip, @NonNull List<Connector> connectors, @NonNull List<ThingHeat> things,
                        @NonNull Set<Integer> taken, @Nullable Refusal refusal, @NonNull Instant at) {

        public State {
            connectors = List.copyOf(connectors);
            things = List.copyOf(things);
            // By connector: Set.copyOf's order changes from one run to the next, and the helper is asked in this order.
            taken = Collections.unmodifiableSortedSet(new TreeSet<>(taken));
        }

        /** @return the connector of that number, null for none */
        public @Nullable Connector connector(int number) {
            for (Connector connector : this.connectors) {
                if (connector.number() == number) {
                    return connector;
                }
            }
            return null;
        }

        /** @return the connectors a fan turned on */
        public @NonNull List<Connector> fans() {
            return this.connectors.stream().filter(Connector::hasFan).toList();
        }

        /** @return the thing of that device as this minute read it, null for none */
        public @Nullable ThingHeat thing(ThermalSources.@NonNull Thing thing, @Nullable String device) {
            for (ThingHeat heat : this.things) {
                if (heat.thing() == thing && Objects.equals(heat.device(), device)) {
                    return heat;
                }
            }
            return null;
        }
    }

    private ServerCooling() {
    }

    // -- the rule ------------------------------------------------------------------------------------------------------

    /** @return the percent of full a fan following {@code followed} turns at; full for a temperature not known */
    public static int percentFor(@Nullable Followed followed) {
        if (followed == null || followed.under() <= DriveTemperature.NEAR) {
            return 100;
        }
        if (followed.under() >= SLOWEST_UNDER) {
            return SLOWEST_PERCENT;
        }
        return (int) Math.round(SLOWEST_PERCENT + (double) (SLOWEST_UNDER - followed.under())
            * (100 - SLOWEST_PERCENT) / (SLOWEST_UNDER - DriveTemperature.NEAR));
    }

    /**
     * @return the pwm a fan that cools {@code cools} gets: the higher of its own rule, the processor's line and the
     *         line of the card closest to its limit, so full while the processor is near its limit or its limit is
     *         not known; a machine without a card that states a limit adds nothing
     */
    public static int pwmFor(@NonNull FanCools cools, @NonNull Heat heat) {
        Function<Heat, Followed> follows = Objects.requireNonNull(cools.follows(), "the mainboard's fan is not set");
        Followed card = heat.closestCard();
        int percent = Math.max(Math.max(percentFor(heat.processor()), percentFor(follows.apply(heat))),
            card == null ? SLOWEST_PERCENT : percentFor(card));
        return (int) Math.round(percent * FULL_PWM / 100.0);
    }

    // -- the minute ----------------------------------------------------------------------------------------------------

    /**
     * Settles a machine's minute: its connectors and temperatures recorded, each fan an operator gave to the drives
     * or the processor set by the rule (every minute: Hohenheim's last word), each given back to the mainboard
     * released; on the record given (not saved) only where it is the one the machine is driven through.
     */
    public static void settle(@NonNull Row server, HostReadings.@NonNull Reading reading, @NonNull Instant at) {
        List<Row> records = ServerMachines.recordsOf(server);
        Row through = ServerMachines.shellRecord(records);
        if (through == null || !Objects.equals(through.get(HostModel.ID), server.get(HostModel.ID))) {
            return;
        }
        State before = stateOf(server);
        String chip = chipOf(reading);
        Map<Integer, Connector> connectors = new TreeMap<>();
        for (HostReadings.Fan fan : reading.fans()) {
            if (chip == null || !fan.chip().equals(chip)) {
                continue;
            }
            Connector was = before == null || !chip.equals(before.chip()) ? null : before.connector(fan.connector());
            boolean turns = fan.rpm() != null && fan.rpm() > 0;
            Integer top = was == null ? null : was.topRpm();
            connectors.put(fan.connector(), new Connector(fan.connector(), fan.rpm(), fan.pwm(), fan.mode(),
                turns ? fan.rpm() : was == null ? null : was.turnedRpm(),
                turns ? at : was == null ? null : was.turnedAt(),
                turns ? (Integer) Math.max(fan.rpm(), top == null ? 0 : top) : top));
        }
        Heat heat = heatOf(reading, records);
        Map<Integer, FanCools> chosen = chosenOf(server);
        Set<Integer> taken = new LinkedHashSet<>(before == null ? Set.of() : before.taken());
        Refusal refusal = null;
        List<String> sets = new ArrayList<>();
        List<Integer> setting = new ArrayList<>();
        for (Map.Entry<Integer, FanCools> each : chosen.entrySet()) {
            if (each.getValue().driven()) {
                sets.add(each.getKey() + ":" + pwmFor(each.getValue(), heat));
                setting.add(each.getKey());
            }
        }
        List<String> releases = new ArrayList<>();
        for (Integer number : taken) {
            if (!chosen.getOrDefault(number, MAINBOARD).driven()) {
                releases.add(String.valueOf(number));
            }
        }
        Instant refusedSince = before != null && before.refusal() != null ? before.refusal().since() : at;
        if (chip == null) {
            if (!setting.isEmpty() || !releases.isEmpty()) {
                List<Integer> asked = new ArrayList<>(setting);
                releases.forEach(number -> asked.add(Integer.parseInt(number)));
                refusal = new Refusal(null, refusedSince, asked);
            }
        } else {
            HostShell shell = HostShell.forHost(server);
            if (!setting.isEmpty()) {
                // Taken whatever the helper answers, but where no helper that could take them ran: a set refused half
                // way may have taken some, which a release must then give back; one never taken answers untouched.
                List<String> args = new ArrayList<>(List.of("set", chip));
                args.addAll(sets);
                String said = helper(shell, args);
                if (said == null || !said.equals(PrivilegedHelper.TOO_OLD) && !said.equals(PrivilegedHelper.MISSING)) {
                    taken.addAll(setting);
                }
                if (said != null) {
                    refusal = new Refusal(said, refusedSince, setting);
                }
            }
            if (!releases.isEmpty()) {
                List<String> args = new ArrayList<>(List.of("release", chip));
                args.addAll(releases);
                String said = helper(shell, args);
                if (said == null) {
                    releases.forEach(number -> taken.remove(Integer.parseInt(number)));
                } else if (refusal == null) {
                    refusal = new Refusal(said, refusedSince, releases.stream().map(Integer::parseInt).toList());
                }
            }
        }
        State state = new State(chip, List.copyOf(connectors.values()), heldOf(thingsOf(reading), before, at), taken,
            refusal, at);
        HostPreflight.recordKeyed(server, Map.of(KEY, toMap(state)), at);
    }

    /** @return the helper's words where it refused, null where it set what it was asked */
    private static @Nullable String helper(@NonNull HostShell shell, @NonNull List<String> args) {
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.FAN_CONTROL,
            args.toArray(String[]::new)), 30);
        if (result.ok()) {
            return null;
        }
        String said = PrivilegedHelper.saidBy(result.text());
        Blast.log("COOLING: the helper did not", args.getFirst(), "the fans -", said);
        return said.isBlank() ? "-" : said;
    }

    /** @return the one fan chip of the reading Hohenheim may drive, null for none or two of one name */
    static @Nullable String chipOf(HostReadings.@NonNull Reading reading) {
        Set<String> chips = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        boolean twice = false;
        for (HostReadings.Fan fan : reading.fans()) {
            if (ThermalSources.fanChip(fan.chip()) != null) {
                chips.add(fan.chip());
                twice |= !seen.add(fan.chip() + ":" + fan.connector());
            }
        }
        return chips.size() == 1 && !twice ? chips.iterator().next() : null;
    }

    /**
     * @return each thing's reading closest to its own limit, one per device of a device, a device that sleeps without
     *         one; in the things' order
     */
    static @NonNull List<ThingHeat> thingsOf(HostReadings.@NonNull Reading reading) {
        List<ThingHeat> things = new ArrayList<>(thingsOf(reading.sensors()));
        for (HostReadings.Asleep chip : reading.asleep()) {
            ThermalSources.Thing thing = ThermalSources.deviceOf(chip.chip());
            if (thing != null && things.stream().noneMatch(read -> read.thing() == thing
                    && Objects.equals(read.device(), chip.device()))) {
                things.add(ThingHeat.sleeping(thing, chip.device()));
            }
        }
        things.sort(LISTED);
        return things;
    }

    /** The order temperatures are listed in: the things', then their devices'. */
    private static final Comparator<ThingHeat> LISTED = Comparator
        .comparingInt((ThingHeat heat) -> heat.thing().order())
        .thenComparing(ThingHeat::device, Comparator.nullsFirst(Comparator.naturalOrder()));

    /**
     * @return each thing's reading among {@code sensors} closest to its own limit ({@link ThingHeat#closerThan}); one
     *         per device of a device, with each input of its sensors; in the things' order and then the devices'
     */
    private static @NonNull List<ThingHeat> thingsOf(@NonNull List<HostReadings.Sensor> sensors) {
        Map<String, ThingHeat> closest = new HashMap<>();
        Map<String, List<Input>> inputs = new HashMap<>();
        for (HostReadings.Sensor sensor : sensors) {
            ThermalSources.Source source = ThermalSources.sourceOf(sensor);
            // A chip that reads 0 for an input it has (nct6799's PCH temperatures) says nothing.
            if (source == null || sensor.celsius() <= 0) {
                continue;
            }
            String device = source.thing().device() ? sensor.device() : null;
            String key = source.thing().token() + " " + device;
            Integer limit = ThermalSources.limitOf(source, sensor);
            ThingHeat heat = new ThingHeat(source.thing(), device, (int) Math.round(sensor.celsius()), limit, null,
                List.of());
            closest.merge(key, heat, (was, now) -> now.closerThan(was) ? now : was);
            if (source.thing().device()) {
                inputs.computeIfAbsent(key, unused -> new ArrayList<>())
                    .add(new Input(sensor.label(), heat.celsius(), limit));
            }
        }
        return closest.entrySet().stream().map(each -> new ThingHeat(each.getValue().thing(),
                each.getValue().device(), each.getValue().celsius(), each.getValue().limit(), null,
                inputs.getOrDefault(each.getKey(), List.of())))
            .sorted(LISTED).toList();
    }

    /**
     * @return {@code things} with each device's held figure: of its reading and the one of the minute before, the
     *         farther under its limit; none where the minute before was not read
     */
    private static @NonNull List<ThingHeat> heldOf(@NonNull List<ThingHeat> things, @Nullable State before,
                                                   @NonNull Instant at) {
        boolean continuing = before != null && before.at().isBefore(at) && !before.at().truncatedTo(ChronoUnit.MINUTES)
            .isBefore(at.truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofMinutes(1)));
        List<ThingHeat> held = new ArrayList<>();
        for (ThingHeat thing : things) {
            Followed now = thing.thing().device() ? thing.followed() : null;
            ThingHeat was = continuing && now != null ? before.thing(thing.thing(), thing.device()) : null;
            Followed then = was == null ? null : was.followed();
            held.add(new ThingHeat(thing.thing(), thing.device(), thing.celsius(), thing.limit(),
                then == null ? null : then.under() > now.under() ? then : now, thing.inputs()));
        }
        return held;
    }

    /**
     * @return what the machine's fans follow now: its processor and its cards at the highest each read since the fans
     *         were last set (the reading's peaks beside its own instant), its drives by the freshest reading
     */
    static @NonNull Heat heatOf(HostReadings.@NonNull Reading reading, @NonNull List<Row> records) {
        Followed processor = null;
        List<Followed> cards = new ArrayList<>();
        List<HostReadings.Sensor> read = new ArrayList<>(reading.sensors());
        read.addAll(reading.peaks());
        for (ThingHeat thing : thingsOf(read)) {
            if (thing.thing() == ThermalSources.PROCESSOR && thing.limit() != null) {
                processor = thing.followed();
            } else if (thing.thing().device() && thing.limit() != null) {
                cards.add(thing.followed());
            }
        }
        return new Heat(processor, drivesOf(freshestStorage(records), driveNames(records).outOfUse().keySet()),
            cards);
    }

    /**
     * @return each drive of a storage reading against its limit, those out of use left out; null where the reading
     *         is older than {@link #DRIVE_FOLLOW_AGE} or there is none
     */
    private static @Nullable List<Followed> drivesOf(HostStorage.@Nullable Reading storage,
                                                     @NonNull Set<String> outOfUse) {
        if (storage == null || storage.measuredAt() == null
                || !storage.measuredAt().isAfter(Now.instant().minus(DRIVE_FOLLOW_AGE))) {
            return null;
        }
        List<Followed> drives = new ArrayList<>();
        for (StorageDevice device : storage.devices()) {
            DriveTemperature heat = device.temperature();
            if (!device.source().equals(StorageHealthSources.SMART.id()) || device.name() == null
                    || heat == null || outOfUse.contains(device.name())) {
                continue;
            }
            if (heat.limit() != null) {
                drives.add(new Followed(device.name(), heat.celsius(), heat.limit()));
            } else if (heat.warned()) {
                // An NVMe drive that warned of its heat without saying its threshold is at its limit.
                drives.add(new Followed(device.name(), heat.celsius(), heat.celsius()));
            }
        }
        return drives;
    }

    /** @return the drive the drives' fans follow by the rule now, null where no fan cools them or none is known */
    private static @Nullable Followed followedDrive(@NonNull Map<Integer, FanCools> chosen,
                                                    HostStorage.@Nullable Reading storage,
                                                    @NonNull Set<String> outOfUse) {
        return chosen.containsValue(DRIVES) ? new Heat(null, drivesOf(storage, outOfUse), List.of()).closestDrive()
            : null;
    }

    /** @return the newest storage reading of a machine's records, null where none was read */
    private static HostStorage.@Nullable Reading freshestStorage(@NonNull List<Row> records) {
        HostStorage.Reading freshest = null;
        for (Row record : records) {
            HostStorage.Reading reading = HostStorage.storedOf(record);
            if (reading != null && reading.measuredAt() != null && (freshest == null
                    || reading.measuredAt().isAfter(Objects.requireNonNull(freshest.measuredAt())))) {
                freshest = reading;
            }
        }
        return freshest;
    }

    // -- the choice ----------------------------------------------------------------------------------------------------

    /** @return what each fan of the record's machine was given to cool, by connector; none for a record it is not on */
    public static @NonNull Map<Integer, FanCools> chosenOf(@NonNull Row record) {
        Map<Integer, FanCools> chosen = new TreeMap<>();
        if (record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
                && capabilities.get(CHOSEN_KEY) instanceof Map<?, ?> stored) {
            stored.forEach((connector, token) -> {
                Integer number = RawValues.parsedInt(String.valueOf(connector));
                FanCools cools = coolsOf(token);
                // A choice this build does not know drives nothing: the mainboard keeps the fan (fail closed).
                if (number != null && cools != null && cools.driven()) {
                    chosen.put(number, cools);
                }
            });
        }
        return chosen;
    }

    /** @return the choice a token names, null for one this build does not know */
    public static @Nullable FanCools coolsOf(@Nullable Object token) {
        for (FanCools cools : COOLS) {
            if (cools.token().equals(token)) {
                return cools;
            }
        }
        return null;
    }

    /**
     * server_set's {@code fans}: what each named fan cools, judged before anything is written and stored after the
     * call's other settings, on the record the machine is driven through. Fans not named keep their choice.
     *
     * @throws Violations naming {@link #FANS} for a fan the machine does not have, a choice that is none, a machine
     *                    whose fans cannot be set or a helper that cannot set them
     */
    public static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        State state = through == null ? null : stateOf(through);
        if (through == null || state == null || state.chip() == null) {
            throw Violations.ofField(FANS, text, HohenheimMicrocopy.VIOLATIONS.of("fans_not_drivable")
                .withArg("server", machineName(server)));
        }
        Map<Integer, FanCools> asked = new TreeMap<>();
        for (String part : String.valueOf(text).split(",")) {
            String[] pair = part.trim().split("\\s*=\\s*", 2);
            Integer number = pair.length == 2 ? RawValues.parsedInt(pair[0].trim()) : null;
            FanCools cools = pair.length == 2 ? coolsOf(pair[1].trim()) : null;
            if (number == null || cools == null) {
                throw Violations.ofField(FANS, text, HohenheimMicrocopy.VIOLATIONS.of("fans_unreadable")
                    .withArg("part", part.trim()));
            }
            Connector connector = state.connector(number);
            if (connector == null || !connector.hasFan()) {
                throw Violations.ofField(FANS, text, HohenheimMicrocopy.VIOLATIONS.of("fans_no_fan")
                    .withArg("connector", number));
            }
            asked.put(number, cools);
        }
        if (asked.values().stream().anyMatch(FanCools::driven)) {
            Microcopy older = refusedDriving(through);
            if (older != null) {
                throw Violations.ofField(FANS, text, older);
            }
        }
        Object id = through.get(HostModel.ID);
        return () -> ServerRecords.change(id, fresh -> {
            Map<String, Object> stored = new TreeMap<>();
            chosenOf(fresh).forEach((number, cools) -> stored.put(String.valueOf(number), cools.token()));
            asked.forEach((number, cools) -> {
                if (cools.driven()) {
                    stored.put(String.valueOf(number), cools.token());
                } else {
                    stored.remove(String.valueOf(number));
                }
            });
            HostPreflight.recordKeyed(fresh, Map.of(CHOSEN_KEY, stored), Now.instant());
        });
    }

    // -- what is stored ------------------------------------------------------------------------------------------------

    /** @return the machine state kept on a record, null where none is (another record of the machine keeps it) */
    public static @Nullable State stateOf(@NonNull Row record) {
        if (!(record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> stored)) {
            return null;
        }
        Instant at = instant(stored.get("at"));
        if (at == null) {
            return null;
        }
        List<Connector> connectors = new ArrayList<>();
        if (stored.get("connectors") instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> one && whole(one.get("n")) != null) {
                    connectors.add(new Connector(Objects.requireNonNull(whole(one.get("n"))), whole(one.get("rpm")),
                        whole(one.get("pwm")), whole(one.get("mode")), whole(one.get("turned_rpm")),
                        instant(one.get("turned_at")), whole(one.get("top_rpm"))));
                }
            }
        }
        List<ThingHeat> things = new ArrayList<>();
        if (stored.get("things") instanceof List<?> list) {
            for (Object entry : list) {
                ThermalSources.Thing thing = entry instanceof Map<?, ?> one ? ThermalSources.thing(one.get("thing"))
                    : null;
                Map<?, ?> one = thing == null ? Map.of() : (Map<?, ?>) entry;
                boolean asleep = Boolean.TRUE.equals(one.get("asleep"));
                if (thing != null && (asleep || whole(one.get("celsius")) != null)) {
                    String device = one.get("device") instanceof String named ? named : null;
                    Followed held = one.get("held") instanceof Map<?, ?> kept && whole(kept.get("celsius")) != null
                        && whole(kept.get("limit")) != null ? new Followed(device,
                            Objects.requireNonNull(whole(kept.get("celsius"))),
                            Objects.requireNonNull(whole(kept.get("limit")))) : null;
                    List<Input> inputs = new ArrayList<>();
                    if (one.get("inputs") instanceof List<?> kept) {
                        for (Object each : kept) {
                            if (each instanceof Map<?, ?> input && whole(input.get("celsius")) != null) {
                                inputs.add(new Input(input.get("label") instanceof String label ? label : null,
                                    Objects.requireNonNull(whole(input.get("celsius"))), whole(input.get("limit"))));
                            }
                        }
                    }
                    things.add(new ThingHeat(thing, device, asleep ? null : whole(one.get("celsius")),
                        whole(one.get("limit")), held, inputs));
                }
            }
        }
        Set<Integer> taken = new LinkedHashSet<>();
        if (stored.get("taken") instanceof List<?> list) {
            list.forEach(number -> {
                Integer value = whole(number);
                if (value != null) {
                    taken.add(value);
                }
            });
        }
        Refusal refusal = null;
        if (stored.get("refusal") instanceof Map<?, ?> one && instant(one.get("since")) != null) {
            List<Integer> refused = new ArrayList<>();
            if (one.get("connectors") instanceof List<?> list) {
                list.forEach(number -> {
                    Integer value = whole(number);
                    if (value != null) {
                        refused.add(value);
                    }
                });
            }
            refusal = new Refusal(one.get("words") instanceof String words ? words : null,
                Objects.requireNonNull(instant(one.get("since"))), refused);
        }
        return new State(stored.get("chip") instanceof String chip ? chip : null, connectors, things, taken, refusal,
            at);
    }

    private static @NonNull Map<String, Object> toMap(@NonNull State state) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("chip", state.chip());
        List<Map<String, Object>> connectors = new ArrayList<>();
        for (Connector connector : state.connectors()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("n", connector.number());
            one.put("rpm", connector.rpm());
            one.put("pwm", connector.pwm());
            one.put("mode", connector.mode());
            one.put("turned_rpm", connector.turnedRpm());
            one.put("turned_at", connector.turnedAt() == null ? null : connector.turnedAt().toString());
            one.put("top_rpm", connector.topRpm());
            connectors.add(one);
        }
        map.put("connectors", connectors);
        List<Map<String, Object>> things = new ArrayList<>();
        for (ThingHeat thing : state.things()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("thing", thing.thing().token());
            one.put("celsius", thing.celsius());
            one.put("asleep", thing.asleep());
            one.put("limit", thing.limit());
            one.put("device", thing.device());
            one.put("held", thing.held() == null ? null
                : Map.of("celsius", thing.held().celsius(), "limit", thing.held().limit()));
            List<Map<String, Object>> inputs = new ArrayList<>();
            for (Input input : thing.inputs()) {
                Map<String, Object> kept = new LinkedHashMap<>();
                kept.put("label", input.label());
                kept.put("celsius", input.celsius());
                kept.put("limit", input.limit());
                inputs.add(kept);
            }
            one.put("inputs", inputs);
            things.add(one);
        }
        map.put("things", things);
        map.put("taken", List.copyOf(state.taken()));
        if (state.refusal() != null) {
            Map<String, Object> refusal = new LinkedHashMap<>();
            refusal.put("words", state.refusal().words());
            refusal.put("since", state.refusal().since().toString());
            refusal.put("connectors", state.refusal().connectors());
            map.put("refusal", refusal);
        }
        map.put("at", state.at().toString());
        return map;
    }

    // -- what a person reads -------------------------------------------------------------------------------------------

    /**
     * One temperature of the part's list.
     *
     * @param thing   the thing it is the temperature of, null for a drive
     * @param drive   the drive's identity (its serial), null for a thing
     * @param celsius its degrees; for a drive out of use the last it read, null where none was kept; null for a card
     *                that sleeps
     * @param near    whether it is within {@link DriveTemperature#NEAR} of its limit or over it, a device by its held
     *                figure ({@link ThingHeat#near}): the only row marked; never a drive out of use
     * @param out     the drive out of use it is the last reading of, null for a reading of now
     * @param heat    the thing as the minute read it (a card's device and inputs), null for a drive
     */
    public record Temperature(@NonNull Microcopy name, ThermalSources.@Nullable Thing thing,
                              @Nullable String drive, @Nullable Integer celsius, @Nullable Integer limit,
                              boolean near, @Nullable OutOfUse out, @Nullable ThingHeat heat) {

        /** @return whether it is a card that sleeps, which is never woken to be read */
        public boolean asleep() {
            return this.heat != null && this.heat.asleep();
        }
    }

    /**
     * One fan of the part's list: a connector a fan turned on.
     *
     * @param cools what it was given to cool
     * @param fixed whether its speed is set by hand outside Hohenheim (the chip holds a speed nobody here set)
     */
    public record FanRow(@NonNull Connector connector, @NonNull FanCools cools, boolean fixed) {

        /** @return the words of its "What it cools" cell */
        public @NonNull Microcopy coolsWords() {
            return this.fixed ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_cools_fixed") : this.cools.words();
        }

    }

    /**
     * A drive of the machine out of use: said beside the temperatures, never followed.
     *
     * @param drive    its identity (its serial)
     * @param since    when it was taken out of use
     * @param lastRead when the temperature its row keeps was read, null where none is kept
     */
    public record OutOfUse(@NonNull Microcopy name, @NonNull String drive, @NonNull Instant since,
                           @Nullable Instant lastRead) {
    }

    /**
     * Each drive of a machine as a person knows it, and those out of use.
     *
     * @param names    each drive's name, by identity
     * @param outOfUse since when each drive out of use is so, by identity
     */
    public record DriveNames(@NonNull Map<String, Microcopy> names, @NonNull Map<String, Instant> outOfUse) {
    }

    /**
     * A machine's temperatures and fans as its page and its read say them (board FO187).
     *
     * @param machine  the machine's name
     * @param drivable whether it has a fan chip Hohenheim may drive; without one its fans run themselves
     * @param fans     each connector a fan turned on, by number
     * @param empty    the connectors where nothing ever turned
     * @param follows  the drive the drives' fans follow now, with its name; null for none
     * @param refusal  why the fans were not set at the last minute, null when they were
     * @param at       when the machine was last read, null for never
     * @param drivingRefused why server_set refuses giving a fan to the drives or the processor now, in its own words;
     *                 null where it would not
     * @param outOfUse the drives out of use, which no fan follows
     */
    public record Cooling(@NonNull String machine, @NonNull List<Temperature> temperatures, boolean drivable,
                          @NonNull List<FanRow> fans, @NonNull List<Integer> empty, @Nullable Temperature follows,
                          @Nullable Refusal refusal, @Nullable Instant at, @Nullable Microcopy drivingRefused,
                          @NonNull List<OutOfUse> outOfUse) {

        /** @return the quiet line beside the part's heading: what is close to its limit, and whether the fans turn */
        public @NonNull Microcopy summary() {
            long near = this.temperatures.stream().filter(Temperature::near).count();
            boolean drives = near > 0 && this.temperatures.stream().filter(Temperature::near)
                .allMatch(temperature -> temperature.drive() != null);
            Microcopy heat = HohenheimMicrocopy.SERVER_OVERVIEW.of(drives ? "cooling_summary_drives"
                : "cooling_summary_things").withArg("count", near);
            if (!this.drivable) {
                return heat;
            }
            long still = this.fans.stream().filter(fan -> fan.connector().still()).count();
            Microcopy turning = still > 0
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_summary_still").withArg("count", still)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_summary_turn").withArg("count", this.fans.size());
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_summary").withArg("heat", heat)
                .withArg("fans", turning);
        }

        /** @return the closing line of the fans' list, null where every connector had a fan */
        public @Nullable Microcopy emptyWords() {
            return this.empty.isEmpty() ? null : HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_empty")
                .withArg("count", this.empty.size())
                .withArg("connectors", Microcopy.list(this.empty.stream().map(number -> Microcopy.literal(
                    String.valueOf(number))).toList()));
        }

        /**
         * @return what the drives' fans follow now and why: the drive closest to its limit, or a card that asks them
         *         more; null where no fan cools the drives
         */
        public @Nullable Microcopy followWords() {
            if (this.follows == null) {
                return null;
            }
            return HohenheimMicrocopy.SERVER_OVERVIEW.of(this.follows.thing() != null ? "cooling_follows_card"
                    : "cooling_follows").withArg("drive", this.follows.name())
                .withArg("celsius", this.follows.celsius())
                .withArg("limit", Objects.requireNonNull(this.follows.limit()));
        }

        /** @return the one sentence of point 5, said on every machine whose fans can be set */
        public @Nullable Microcopy safeWords() {
            return this.drivable ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_safe").withArg("server",
                this.machine) : null;
        }

        /** @return the one line of a machine whose fans cannot be set from here, null for one whose can */
        public @Nullable Microcopy ownFansWords() {
            return this.drivable ? null : HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_own_fans")
                .withArg("server", this.machine);
        }

        /**
         * @return what a fan does when it cools {@code cools}, in the one sentence the choice shows before it is
         *         saved, ending with what it means now
         */
        public @NonNull Microcopy sentence(@NonNull FanCools cools) {
            if (!cools.driven()) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_sentence_mainboard");
            }
            if (cools == PROCESSOR) {
                Temperature processor = this.temperatures.stream().filter(temperature -> temperature.thing()
                    == ThermalSources.PROCESSOR).findFirst().orElse(null);
                return processor == null || processor.limit() == null
                    ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_sentence_processor_unknown")
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_sentence_processor")
                        .withArg("limit", processor.limit()).withArg("near", DriveTemperature.NEAR);
            }
            Temperature near = this.temperatures.stream().filter(temperature -> temperature.drive() != null
                && temperature.near()).findFirst().orElse(null);
            return near == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_sentence_drives")
                    .withArg("near", DriveTemperature.NEAR)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_sentence_drives_now").withArg("drive", near.name())
                    .withArg("near", DriveTemperature.NEAR);
        }
    }

    /** @return the machine of a record as its page says it; three queries */
    public static @NonNull Cooling of(@NonNull Row server) {
        return of(server, Models.get(HostModel.class).find().all());
    }

    /** @return {@link #of(Row)}, every server record read once by the caller; two queries */
    public static @NonNull Cooling of(@NonNull Row server, @NonNull Collection<Row> all) {
        return of(server, all, driveNames(ServerMachines.recordsOf(server, all)), HostModel.localHostId());
    }

    /**
     * {@link #of(Row, Collection)} with the drives' names ({@link #driveNames}) and the controller's own record's id
     * (HostModel.localHostId) read once by the caller for many servers; no query.
     */
    public static @NonNull Cooling of(@NonNull Row server, @NonNull Collection<Row> all,
                                      @NonNull DriveNames names, int controllerId) {
        List<Row> records = ServerMachines.recordsOf(server, all);
        String name = ServerMachines.nameOf(records, controllerId);
        Row through = ServerMachines.shellRecord(records);
        State state = through == null ? null : stateOf(through);
        List<Temperature> temperatures = new ArrayList<>();
        List<ThingHeat> things = state == null ? List.of() : state.things();
        for (ThingHeat thing : things) {
            temperatures.add(new Temperature(thingWords(thing, things, records), thing.thing(), null, thing.celsius(),
                thing.limit(), thing.near(), null, thing));
        }
        HostStorage.Reading storage = freshestStorage(records);
        Map<String, OutOfUse> outOfUse = new LinkedHashMap<>();
        Set<String> listed = new LinkedHashSet<>();
        if (storage != null) {
            for (StorageDevice device : storage.devices()) {
                DriveTemperature heat = device.temperature();
                if (!device.source().equals(StorageHealthSources.SMART.id()) || device.name() == null
                        || !listed.add(device.name())) {
                    continue;
                }
                Microcopy drive = names.names().getOrDefault(device.name(), Microcopy.literal(device.name()));
                Instant since = names.outOfUse().get(device.name());
                if (since != null) {
                    // Out of use: its row stays in place, its last reading kept with when it was read, never near.
                    Instant read = heat == null ? null : device.heldFrom() != null ? device.heldFrom()
                        : storage.measuredAt();
                    OutOfUse out = new OutOfUse(drive, device.name(), since, read);
                    outOfUse.put(device.name(), out);
                    temperatures.add(new Temperature(drive, null, device.name(), heat == null ? null : heat.celsius(),
                        heat == null ? null : heat.limit(), false, out, null));
                } else if (heat != null) {
                    temperatures.add(new Temperature(drive, null, device.name(), heat.celsius(), heat.limit(),
                        heat.near(DriveTemperature.NEAR), null, null));
                }
            }
        }
        names.outOfUse().forEach((drive, since) -> outOfUse.putIfAbsent(drive, new OutOfUse(
            names.names().getOrDefault(drive, Microcopy.literal(drive)), drive, since, null)));
        boolean drivable = state != null && state.chip() != null;
        Map<Integer, FanCools> chosen = through == null ? Map.of() : chosenOf(through);
        List<FanRow> fans = new ArrayList<>();
        List<Integer> empty = new ArrayList<>();
        if (drivable) {
            for (Connector connector : state.connectors()) {
                if (!connector.hasFan()) {
                    empty.add(connector.number());
                    continue;
                }
                FanCools cools = chosen.getOrDefault(connector.number(), MAINBOARD);
                fans.add(new FanRow(connector, cools, !cools.driven() && !connector.chipDecides()
                    && !state.taken().contains(connector.number())));
            }
        }
        Followed followed = state == null ? null : followedDrive(chosen, storage, names.outOfUse().keySet());
        Temperature follows = null;
        if (followed != null && followed.drive() != null) {
            String drive = followed.drive();
            follows = new Temperature(names.names().getOrDefault(drive, Microcopy.literal(drive)), null, drive,
                followed.celsius(), followed.limit(), near(followed.celsius(), followed.limit()), null, null);
            // A card that asks the fans more than that drive is what they follow (pwmFor): said by its reading now.
            ThingHeat card = null;
            for (ThingHeat thing : things) {
                if (thing.thing().device() && thing.limit() != null && (card == null || thing.closerThan(card))) {
                    card = thing;
                }
            }
            if (card != null && percentFor(card.followed()) > percentFor(followed)) {
                follows = new Temperature(thingWords(card, things, records), card.thing(), null, card.celsius(),
                    card.limit(), card.near(), null, card);
            }
        }
        return new Cooling(name, List.copyOf(temperatures), drivable, List.copyOf(fans), List.copyOf(empty), follows,
            state == null ? null : state.refusal(), state == null ? null : state.at(),
            drivable ? refusedDriving(Objects.requireNonNull(through)) : null, List.copyOf(outOfUse.values()));
    }

    /** @return why server_set refuses giving a fan of the machine to the drives or the processor, null where not */
    private static @Nullable Microcopy refusedDriving(@NonNull Row through) {
        return PrivilegedHelperCheck.verbRefusal(through, PrivilegedHelper.Verb.FAN_CONTROL);
    }

    private static boolean near(int celsius, @Nullable Integer limit) {
        return limit != null && celsius >= limit - DriveTemperature.NEAR;
    }

    /**
     * @return a thing's name in the temperatures: a device the machine has several of by the short name the server's
     *         devices read gives it ({@link HostDevices.Listed#shortWords}), else by its device; every other by the
     *         thing's own
     */
    static @NonNull Microcopy thingWords(@NonNull ThingHeat thing, @NonNull List<ThingHeat> things,
                                         @NonNull List<Row> records) {
        long several = things.stream().filter(other -> other.thing() == thing.thing()).count();
        String device = thing.device();
        if (!thing.thing().device() || several < 2 || device == null) {
            return thing.thing().words();
        }
        for (Row record : records) {
            HostDevices.Reading devices = HostDevices.storedOf(record);
            for (HostDevices.Listed listed : devices == null ? List.<HostDevices.Listed>of() : devices.devices()) {
                if (listed.addresses().contains(device)) {
                    return listed.shortWords();
                }
            }
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_thing_" + thing.thing().token() + "_at")
            .withArg("device", device);
    }

    /**
     * @return the name of the thing of that device on the server's machine as its temperatures say it now; the
     *         thing's own for one the machine no longer reads
     */
    public static @NonNull Microcopy thingWords(@NonNull Row server, ThermalSources.@NonNull Thing thing,
                                                @Nullable String device) {
        List<Row> records = ServerMachines.recordsOf(server);
        Row through = ServerMachines.shellRecord(records);
        State state = through == null ? null : stateOf(through);
        ThingHeat heat = state == null ? null : state.thing(thing, device);
        return heat == null ? thing.words() : thingWords(heat, state.things(), records);
    }

    /** @return each drive of the server's machine named as a person knows it, by identity ({@link #driveNames(List)}) */
    public static @NonNull Map<String, Microcopy> driveNames(@NonNull Row server) {
        return driveNames(ServerMachines.recordsOf(server)).names();
    }

    /**
     * @return each drive of the machine named as a person knows it, by identity: the system drive as such, a drive
     *         holding one filesystem by its label, any other by its bay; and the drives out of use; one query
     */
    static @NonNull DriveNames driveNames(@NonNull List<Row> records) {
        List<Integer> ids = records.stream().map(record -> (Integer) record.get(HostModel.ID)).toList();
        Map<String, Microcopy> names = new HashMap<>();
        Map<String, Instant> outOfUse = new TreeMap<>();
        if (ids.isEmpty()) {
            return new DriveNames(names, outOfUse);
        }
        for (Row drive : Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.in(ids)).all()) {
            String identity = drive.get(HostDriveModel.IDENTITY);
            String stored = drive.get(HostDriveModel.HOLDS);
            List<HostDrives.Holding> holds = stored == null ? List.of() : HostDrives.holdsOf(stored);
            Microcopy name;
            if (holds.stream().anyMatch(holding -> holding.kind() == HostDrives.Holds.SYSTEM)) {
                name = HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_system_drive");
            } else if (holds.size() == 1 && holds.getFirst().kind() == HostDrives.Holds.FILESYSTEM
                    && holds.getFirst().name() != null && !holds.getFirst().name().isBlank()) {
                name = Microcopy.literal(holds.getFirst().name());
            } else {
                name = HostDrives.bay(drive);
            }
            names.putIfAbsent(identity, name);
            Instant since = drive.get(HostDriveModel.OUT_OF_USE_SINCE);
            if (since != null) {
                outOfUse.putIfAbsent(identity, since);
            }
        }
        return new DriveNames(names, outOfUse);
    }

    /**
     * @return how many fans the server's machine has while none of them cools the drives and they could; null where
     *         a fan cools them, or the machine's fans cannot be set
     */
    public static @Nullable Integer unfollowedFans(@NonNull Row server) {
        List<Row> records = ServerMachines.recordsOf(server);
        Row through = ServerMachines.shellRecord(records);
        State state = through == null ? null : stateOf(through);
        if (state == null || state.chip() == null || state.fans().isEmpty()
                || chosenOf(through).containsValue(DRIVES)) {
            return null;
        }
        return state.fans().size();
    }

    /** @return the machine's name of a record */
    public static @NonNull String machineName(@NonNull Row server) {
        return ServerMachines.nameOf(ServerMachines.recordsOf(server));
    }

    /**
     * The read lines of servers' temperatures and fans: the temperatures in one line, then the fans with what each
     * cools as server_set names it, the empty connectors, the drive followed and the sentence of point 5, or the one
     * line of a machine whose fans run themselves; three queries however many servers.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return lines;
        }
        List<Row> all = Models.get(HostModel.class).find().all();
        // Every drive's name in one query, however many servers are read.
        DriveNames names = driveNames(List.copyOf(all));
        int controllerId = HostModel.localHostId();
        for (Row server : all) {
            if (!ids.contains((Integer) server.get(HostModel.ID))) {
                continue;
            }
            Cooling cooling = of(server, all, names, controllerId);
            if (cooling.at() == null) {
                continue;
            }
            List<Microcopy> heat = new ArrayList<>();
            for (Temperature temperature : cooling.temperatures()) {
                if (temperature.asleep()) {
                    heat.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_read_heat_asleep")
                        .withArg("name", temperature.name()));
                    continue;
                }
                if (temperature.out() != null || temperature.celsius() == null) {
                    continue;
                }
                heat.add(HohenheimMicrocopy.SERVER_OVERVIEW.of(temperature.limit() == null ? "cooling_read_heat"
                    : temperature.near() ? "cooling_read_heat_near" : "cooling_read_heat_limit")
                    .withArg("name", temperature.name()).withArg("celsius", temperature.celsius())
                    .withArg("limit", temperature.limit() == null ? 0 : temperature.limit()));
            }
            for (OutOfUse drive : cooling.outOfUse()) {
                heat.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_read_heat_out_of_use")
                    .withArg("name", drive.name()).withArg("since", drive.since()));
            }
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(new RecordReadLines.Line(READ_TEMPERATURES, access.text(HohenheimMicrocopy.SERVER_OVERVIEW
                .of("cooling_read_temperatures").withArg("summary", cooling.summary())
                .withArg("list", Microcopy.list(heat)))));
            if (cooling.drivable()) {
                List<Microcopy> fans = new ArrayList<>();
                for (FanRow fan : cooling.fans()) {
                    Connector connector = fan.connector();
                    fans.add(HohenheimMicrocopy.SERVER_OVERVIEW.of(connector.still() ? "cooling_read_fan_still"
                        : "cooling_read_fan").withArg("connector", connector.number())
                        .withArg("rpm", connector.rpm() == null ? 0 : connector.rpm())
                        .withArg("cools", fan.coolsWords()).withArg("token", fan.cools().token()));
                }
                said.add(new RecordReadLines.Line(READ_FANS, access.text(Microcopy.list(fans))));
                Microcopy empty = cooling.emptyWords();
                if (empty != null) {
                    said.add(new RecordReadLines.Line(READ_FANS_EMPTY, access.text(empty)));
                }
                Microcopy follow = cooling.followWords();
                if (follow != null) {
                    said.add(new RecordReadLines.Line(READ_FANS_FOLLOW, access.text(follow)));
                }
                said.add(new RecordReadLines.Line(READ_FANS_SAFE, access.text(Objects.requireNonNull(
                    cooling.safeWords()))));
            } else {
                said.add(new RecordReadLines.Line(READ_FANS, access.text(Objects.requireNonNull(
                    cooling.ownFansWords()))));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }

    private static @Nullable Integer whole(@Nullable Object value) {
        return value instanceof Number number ? number.intValue() : null;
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
