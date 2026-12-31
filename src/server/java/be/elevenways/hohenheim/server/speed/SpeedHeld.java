package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.CarriedReads;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A server's speed read where its machine lives (CarriedReads): its Speed tab on this server and on a master
 * managing it reads the same runs, the managed server measuring itself and keeping its own runs.
 *
 * AIDEV-NOTE: the first row of the first page is the machine's ({@link #MACHINE}: its name, its weekly time, whether it
 * was measured before the six months, and what it said about itself at its newest measured run), every other row one
 * run as SpeedResults.wireOf spells it, newest first, paged by how many runs were answered; the asking install scores
 * the runs against ITS reference, so every machine it shows stands on one scale. The same gate as the tab's read
 * lines: an operator only, since a run names who asked and the machine's folders. Localized content: none, the rows
 * are numbers, facts and keys.
 * AIDEV-NOTE: the asking side holds the bounds, never the answering server ({@link #of}): at most {@link #PAGES} pages
 * of at most CarriedReads.MOST rows, each page's cursor a count past the last one, at most SpeedResults.RUNS runs and
 * {@link #TIME} in all. A server that breaks one answered something this build cannot read (SpeedKnown.UNREADABLE):
 * never a hang, never an error page. Every value it answers is taken by its kind and range (SpeedResults.runOfWire,
 * factsOfWire, a weekly time's weekday, hour and minute); one that fails is "not known".
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedHeld {

    /** The read: a server's machine and its runs of the last six months. */
    public static final Identifier READ = HohenheimIds.id("server_speed");

    /** The most pages one read of another install asks: its runs and its machine's row, one page spare. */
    static final int PAGES = SpeedResults.RUNS / CarriedReads.MOST + 2;

    /** The longest one read of another install takes, every page's wait included. */
    static final Duration TIME = Duration.ofSeconds(30);

    /** What a row is: {@link #MACHINE} or {@link #RUN}. */
    static final String KIND = "kind";
    static final String MACHINE = "machine";
    static final String RUN = "run";
    static final String NAME = "name";
    static final String WEEKLY = "weekly";
    static final String BEFORE = "measuredBefore";
    static final String FACTS = "facts";

    /**
     * What another install answered of a server's machine.
     *
     * @param known       what came of asking: LIVE when it answered, else why there is nothing
     * @param name        the machine's name there, null when it said none
     * @param speed       its runs, scored against this build's reference
     * @param weekly      its weekly time as a row of this build's model (never stored), or null when off or not known
     * @param weeklyKnown whether its weekly time is known: false for one this build cannot read
     * @param facts       what it said about itself at its newest measured run, empty when none
     */
    public record Answered(@NonNull SpeedKnown known, @Nullable String name, SpeedResults.@NonNull Speed speed,
                           @Nullable Row weekly, boolean weeklyKnown, @NonNull Map<String, Object> facts) {

        static @NonNull Answered without(@NonNull SpeedKnown known) {
            return new Answered(known, null, SpeedResults.speedOf(List.of(), false), null, false, Map.of());
        }
    }

    private SpeedHeld() {
    }

    /** Declares the read; called at the MODULES boot stage. */
    public static void init() {
        CarriedReads.declare(READ, HostModel.class, SpeedHeld::read);
    }

    /**
     * Reads a managed server's machine where it lives, within this server's bounds.
     *
     * @return what it answered; NOT_KNOWN_ON_BUILD when its build does not know the read (a read it does not serve,
     *         or a build without carried reads: 404 unknown call), DID_NOT_ANSWER when it did not answer, UNREADABLE
     *         when its answer broke a bound
     * @throws DomainRefusal any other refusal of the call (the caller may not ask it, the link is gone), in its words
     */
    public static @NonNull Answered of(@NonNull KeptRow server, @NonNull AccessContext caller) {
        List<SpeedResults.Run> runs = new ArrayList<>();
        String name = null;
        Row weekly = null;
        boolean weeklyKnown = false;
        boolean before = false;
        Map<String, Object> facts = Map.of();
        Now.Deadline deadline = Now.deadline(TIME);
        String after = null;
        int answered = -1;
        for (int pages = 0; ; pages++) {
            if (pages == PAGES || deadline.passed()) {
                return Answered.without(SpeedKnown.UNREADABLE);
            }
            CarriedReads.Page page;
            try {
                page = CarriedReads.page(READ, server, Map.of(), after, CarriedReads.MOST, caller);
            } catch (DomainRefusal refused) {
                SpeedKnown known = knownOf(refused);
                if (known == null) {
                    throw refused;
                }
                return Answered.without(known);
            }
            if (page.rows().size() > CarriedReads.MOST) {
                return Answered.without(SpeedKnown.UNREADABLE);
            }
            for (Map<String, Object> row : page.rows()) {
                if (MACHINE.equals(row.get(KIND)) && pages == 0) {
                    name = SpeedResults.wireText(row.get(NAME), SpeedResults.WIRE_TEXT);
                    weeklyKnown = row.get(WEEKLY) == null || weeklyOf(row.get(WEEKLY)) != null;
                    weekly = weeklyOf(row.get(WEEKLY));
                    before = Boolean.TRUE.equals(row.get(BEFORE));
                    facts = SpeedResults.factsOfWire(row.get(FACTS));
                } else if (RUN.equals(row.get(KIND)) && runs.size() < SpeedResults.RUNS) {
                    SpeedResults.Run run = SpeedResults.runOfWire(row);
                    if (run != null) {
                        runs.add(run);
                    }
                }
            }
            if (page.after() == null || runs.size() >= SpeedResults.RUNS) {
                break;
            }
            // The cursor is how many runs were answered: one that does not move on is a read that never ends.
            Integer next = RawValues.parsedInt(page.after());
            if (next == null || next <= answered) {
                return Answered.without(SpeedKnown.UNREADABLE);
            }
            answered = next;
            after = page.after();
        }
        return new Answered(SpeedKnown.LIVE, name, SpeedResults.speedOf(runs, before), weekly, weeklyKnown, facts);
    }

    /**
     * @return what a refused read says of the managed server: its build does not know the read (a read not served
     *         there answers NOT_FOUND; a build without carried reads answers 404, said as a call it does not know), or
     *         it did not answer; null for a refusal that says neither
     */
    private static @Nullable SpeedKnown knownOf(@NonNull DomainRefusal refused) {
        if (refused.is(ZenitRefusalReason.NOT_FOUND)) {
            return SpeedKnown.NOT_KNOWN_ON_BUILD;
        }
        CarriedCallRefusal carrier = CarriedCallRefusal.ofWords(refused.words());
        if (carrier == null) {
            return null;
        }
        return switch (carrier) {
            case NOT_KNOWN -> SpeedKnown.NOT_KNOWN_ON_BUILD;
            case NOT_ANSWERING, READ_NOT_ANSWERING, MAY_HAVE_ARRIVED -> SpeedKnown.DID_NOT_ANSWER;
            case REFUSED, OLDER_PROTOCOL, NEWER_PROTOCOL, GONE, NOT_ADMINISTRATOR, ONLY_LOOK -> null;
        };
    }

    /** @return a weekly time as it crosses the link: weekday, hour and minute, or null when off */
    static @Nullable Map<String, Object> weeklyWire(@Nullable Row weekly) {
        if (weekly == null) {
            return null;
        }
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("weekday", weekly.get(SpeedWeeklyModel.WEEKDAY));
        wire.put("hour", weekly.get(SpeedWeeklyModel.HOUR));
        wire.put("minute", weekly.get(SpeedWeeklyModel.MINUTE));
        return wire;
    }

    /**
     * @return a weekly time another install answered, as an unsaved row of this build's model; null when off, or when
     *         its weekday (1 to 7), hour (0 to 23) or minute (0 to 59) is no whole number in range
     */
    private static @Nullable Row weeklyOf(@Nullable Object wire) {
        if (!(wire instanceof Map<?, ?> map)) {
            return null;
        }
        Integer weekday = within(map.get("weekday"), 1, 7);
        Integer hour = within(map.get("hour"), 0, 23);
        Integer minute = map.get("minute") == null ? Integer.valueOf(0) : within(map.get("minute"), 0, 59);
        if (weekday == null || hour == null || minute == null) {
            return null;
        }
        Row row = Models.get(SpeedWeeklyModel.class).createEmptyRow();
        row.set(SpeedWeeklyModel.WEEKDAY, weekday);
        row.set(SpeedWeeklyModel.HOUR, hour);
        row.set(SpeedWeeklyModel.MINUTE, minute);
        return row;
    }

    private static @Nullable Integer within(@Nullable Object value, int least, int most) {
        if (!(value instanceof Number number) || number.doubleValue() != Math.rint(number.doubleValue())
                || number.doubleValue() < least || number.doubleValue() > most) {
            return null;
        }
        return number.intValue();
    }

    /** @return the shapes of this read's rows as they cross the link, for the link protocol's pin */
    public static @NonNull List<String> shapes() {
        return List.of("carried read " + READ + " " + KIND + "=" + MACHINE + " " + String.join(" ",
                List.of(BEFORE, FACTS, KIND, NAME, WEEKLY).stream().sorted().toList()),
            "carried read " + READ + " " + KIND + "=" + RUN + " " + String.join(" ",
                SpeedResults.wireOf(new SpeedResults.Run(0, "", Instant.EPOCH, SpeedOutcome.RUNNING, "", null,
                    false, null, null, null, null, null)).keySet().stream().sorted().toList()),
            "carried read " + READ + " weekly " + String.join(" ", Objects.requireNonNull(weeklyWire(
                Models.get(SpeedWeeklyModel.class).createEmptyRow())).keySet().stream().sorted().toList()));
    }

    /** @throws DomainRefusal {@code PERMISSION_DENIED} for anyone but an operator */
    private static CarriedReads.@NonNull Page read(@NonNull Row server, @NonNull Map<String, String> asked,
                                                   @Nullable String after, int limit, @NonNull AccessContext person) {
        if (!person.hasPermission(HohenheimSources.ADMIN_ACCESS)) {
            throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
        }
        Integer answered = after == null ? Integer.valueOf(0) : RawValues.parsedInt(after);
        int from = answered == null || answered < 0 ? 0 : answered;
        SpeedResults.Speed speed = SpeedResults.of(SpeedRuns.machineOf(server));
        List<Map<String, Object>> rows = new ArrayList<>();
        int room = limit;
        if (from == 0) {
            Map<String, Object> machine = new LinkedHashMap<>();
            machine.put(KIND, MACHINE);
            machine.put(NAME, SpeedProgram.nameOf(server));
            machine.put(WEEKLY, weeklyWire(SpeedWeekly.of(server)));
            machine.put(BEFORE, speed.measuredBefore());
            List<SpeedResults.Run> measured = speed.measured();
            machine.put(FACTS, measured.isEmpty() ? Map.of() : SpeedResults.factsOf(measured.getFirst()));
            rows.add(machine);
            room--;
        }
        List<SpeedResults.Run> runs = speed.runs();
        int to = Math.min(runs.size(), from + Math.max(1, room));
        for (int at = from; at < to; at++) {
            Map<String, Object> run = SpeedResults.wireOf(runs.get(at));
            run.put(KIND, RUN);
            rows.add(run);
        }
        return new CarriedReads.Page(rows, to < runs.size() ? String.valueOf(to) : null);
    }
}
