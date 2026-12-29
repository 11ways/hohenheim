package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The services of a machine's own systemd that Hohenheim did not make: which of them run now and stay away after a
 * restart, and which failed at the machine's last start and did not before it.
 *
 * AIDEV-NOTE: read with every minute's reading and stored, because a page draws the restart's question before anybody
 * presses; systemctl and ss answer this to any user, so no helper verb is needed. A machine that did not say it is not
 * known (null), which is said, never taken for "none". A static, generated or transient unit is not judged: who starts
 * those cannot be read. Localized content: none, a unit's name is the machine's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MachineServices {

    /** The minute script's part. */
    public static final String PART = "services";

    /** The state of a unit file that starts nothing by itself. */
    private static final String AWAY = "disabled|indirect|linked|linked-runtime|masked|masked-runtime";

    private static final List<String> STARTERS = List.of("TriggeredBy", "WantedBy", "RequiredBy", "RequisiteOf",
        "BoundBy", "UpheldBy");

    /** How far up the units that start another are followed: a chain this long is not read, and so not known. */
    private static final int LEVELS = 20;

    /**
     * Prints systemd's own state, the units that failed, and the running services whose own file starts nothing, with
     * every unit that may start them. One ask that fails ends it before "state=read": then nothing of it is known.
     */
    public static final String READ = "echo '" + HostReadings.MARK + PART + "'; "
        + "q() { timeout 5 systemctl --no-pager \"$@\" 2>/dev/null; }; "
        + "l() { q list-units --plain --no-legend --full \"$@\"; }; "
        + "v() { s=$(q is-system-running); case \"$s\" in starting|initializing|running|degraded) ;; *) return;; esac; "
        + "echo \"state=$s\"; f=$(l --state=failed) && a=$(l --type=service --state=active) || return; "
        + "printf '%s\\n' \"$f\" | awk 'NF { print \"failed=\" $1 }'; "
        + "n=$(printf '%s\\n' \"$a\" | awk 'NF { print $1 }'); [ -n \"$n\" ] || return; "
        + "o=$(q show -p Id,UnitFileState -- $n) || return; "
        + "n=$(printf '%s\\n' \"$o\" | awk -F= '$1 == \"Id\" { i = $2 } "
        + "$1 == \"UnitFileState\" && $2 ~ /^(" + AWAY + ")$/ { print i }'); "
        + "c=$n; k=' '; r=0; while [ -n \"$n\" ] && [ $r -lt " + LEVELS + " ]; do "
        + "o=$(q show -p Id,ActiveState,UnitFileState,TriggeredBy,WantedBy,RequiredBy,RequisiteOf,BoundBy,UpheldBy "
        + "-- $n) || return; printf '%s\\n' \"$o\"; for u in $n; do k=\"$k$u \"; done; "
        + "n=$(printf '%s\\n' \"$o\" | awk -F= '$1 ~ /(By|Of)$/ { print $2 }' | tr ' ' '\\n' | sort -u "
        + "| while read -r u; do case \"$k\" in *\" $u \"*) ;; *) echo \"$u\";; esac; done); r=$((r + 1)); done; "
        + "[ -z \"$c\" ] || timeout 5 ss -H -lntu --cgroup 2>/dev/null | awk '{ print \"listens=\" $5, $NF }'; "
        + "echo 'state=read'; }; v; ";

    /**
     * A service that runs now and that no start of the machine brings back.
     *
     * @param ports the ports it listens on, in order; empty when none was seen
     */
    public record Stays(@NonNull String unit, @NonNull List<Integer> ports) {
    }

    /**
     * What a machine said.
     *
     * @param settled whether its start is over: before that a unit that did not fail may still
     * @param failed  the units that failed
     * @param stays   the running services that stay away after a restart
     */
    public record Found(boolean settled, @NonNull List<String> failed, @NonNull List<Stays> stays) {
    }

    private MachineServices() {
    }

    /** @return what the part's lines say, null when the machine did not say all of it */
    public static @Nullable Found found(@Nullable List<String> lines) {
        if (lines == null || !lines.contains("state=read")) {
            return null;
        }
        List<String> failed = new ArrayList<>();
        Map<String, Map<String, String>> units = new LinkedHashMap<>();
        Map<String, Set<Integer>> ports = new LinkedHashMap<>();
        Map<String, String> unit = new LinkedHashMap<>();
        for (String line : lines) {
            int is = line.indexOf('=');
            String key = is < 0 ? "" : line.substring(0, is);
            String value = line.substring(is + 1).strip();
            switch (key) {
                case "failed" -> failed.add(value);
                case "listens" -> {
                    String[] said = value.split("\\s+");
                    Integer port = RawValues.parsedInt(said[0].substring(said[0].lastIndexOf(':') + 1));
                    if (port != null && said.length > 1) {
                        // "cgroup:/system.slice/duiventil.service", with more behind it for one that divides itself.
                        Arrays.stream(said[1].split("/")).filter(part -> part.endsWith(".service")).findFirst()
                            .ifPresent(name -> ports.computeIfAbsent(name, each -> new TreeSet<>()).add(port));
                    }
                }
                case "Id" -> {
                    unit = new LinkedHashMap<>();
                    units.put(value, unit);
                }
                default -> unit.put(key, value);
            }
        }
        if (units.values().stream().anyMatch(each -> !units.keySet().containsAll(startersOf(each)))) {
            return null;
        }
        List<Stays> stays = new ArrayList<>();
        units.forEach((name, said) -> {
            if (name.endsWith(".service") && "active".equals(said.get("ActiveState"))
                    && String.valueOf(said.get("UnitFileState")).matches(AWAY)
                    && !comes(units, name, new HashSet<>())) {
                stays.add(new Stays(name, List.copyOf(ports.getOrDefault(name, Set.of()))));
            }
        });
        return new Found(!lines.contains("state=starting") && !lines.contains("state=initializing"),
            List.copyOf(failed), List.copyOf(stays));
    }

    /** @return whether a start of the machine starts the unit */
    private static boolean comes(@NonNull Map<String, Map<String, String>> units, @NonNull String name,
                                 @NonNull Set<String> asked) {
        Map<String, String> unit = Objects.requireNonNull(units.get(name));
        return switch (String.valueOf(unit.get("UnitFileState"))) {
            case "enabled", "enabled-runtime", "alias" -> true;
            case "masked", "masked-runtime" -> false;
            case "disabled", "indirect", "linked", "linked-runtime" -> asked.add(name) && startersOf(unit).stream()
                .anyMatch(starter -> comes(units, starter, asked));
            // A static target, a device: it came with this start or it did not.
            default -> "active".equals(unit.get("ActiveState"));
        };
    }

    private static @NonNull List<String> startersOf(@NonNull Map<String, String> unit) {
        return STARTERS.stream().flatMap(by -> Arrays.stream(unit.getOrDefault(by, "").split("\\s+")))
            .filter(starter -> !starter.isEmpty()).toList();
    }

    /** @return what the machine says now, null when it did not */
    public static @Nullable Found ask(@NonNull HostShell shell) {
        return found(shell.run(READ).text().lines().map(String::strip).toList());
    }

    /**
     * Takes in what a machine said in a start of it: what stays away as it is now, and at the first settled reading of
     * a new start what fails that did not before it, each told once and once more when it no longer fails.
     *
     * AIDEV-NOTE: the first reading ever names no failure as new: what failed before it is not known.
     */
    public static void seen(@NonNull Row server, @Nullable String boot, @Nullable Found found) {
        if (boot == null) {
            return;
        }
        List<String> before;
        List<String> now;
        synchronized (SystemUpdates.class) {
            Row stored = SystemUpdates.storedOrNew(ServerMachines.keyOf(server));
            before = failedSince(stored);
            now = before;
            boolean moved = set(stored, ServerSystemModel.SERVICES.getName(),
                found == null ? null : wire(found.stays()));
            if (found != null && found.settled()) {
                String known = stored.get(ServerSystemModel.FAILED);
                boolean started = !boot.equals(stored.get(ServerSystemModel.FAILED_BOOT));
                List<String> baseline = lines(known);
                List<String> failing = before;
                now = found.failed().stream().filter(unit -> failing.contains(unit)
                    || started && known != null && !baseline.contains(unit)).toList();
                moved |= set(stored, ServerSystemModel.FAILED.getName(), String.join("\n", found.failed()));
                moved |= set(stored, ServerSystemModel.FAILED_BOOT.getName(), boot);
                moved |= set(stored, ServerSystemModel.FAILED_SINCE.getName(), String.join("\n", now));
            }
            if (!moved) {
                return;
            }
            Models.get(ServerSystemModel.class).save(stored);
        }
        SystemUpdates.sumUp(server);
        if (!now.equals(before)) {
            tell(server, now);
        }
    }

    private static boolean set(@NonNull Row stored, @NonNull String field, @Nullable String value) {
        if (Objects.equals(value, stored.get(field))) {
            return false;
        }
        stored.set(field, value);
        return true;
    }

    private static void tell(@NonNull Row server, @NonNull List<String> failing) {
        List<Row> records = ServerMachines.recordsOf(server);
        Row record = records.getFirst();
        String name = ServerMachines.nameOf(records);
        HostAlerts.Latches latches = HostAlerts.of(record);
        String prefix = "system:failed:";
        Set<String> units = new TreeSet<>(failing);
        latches.subjects(prefix).forEach(subject -> units.add(subject.substring(prefix.length())));
        for (String unit : units) {
            String subject = prefix + unit;
            latches.judge(subject, failing.contains(unit) ? SystemAlerts.Judged.TROUBLE : SystemAlerts.Judged.FINE,
                SystemAlerts.Judged::ofToken, Alerts.about(HostModel.MODEL_ID, record.get(HostModel.ID) + "/" + subject),
                () -> new HostAlerts.Alarm(NotificationEvents.SERVICE_FAILED, words("subject", name, unit),
                    words("body", name, unit)),
                () -> new HostAlerts.Alarm(NotificationEvents.SERVICE_WORKS, words("cleared", name, unit), null));
        }
    }

    private static @NonNull Microcopy words(@NonNull String part, @NonNull String name, @NonNull String unit) {
        return HohenheimMicrocopy.ALERT.of("system_service_" + part).withArg("host", name).withArg("service", unit);
    }

    /** @return the units that failed at the machine's present start and did not before it, and fail still */
    static @NonNull List<String> failedSince(@Nullable Row stored) {
        return lines(stored == null ? null : stored.get(ServerSystemModel.FAILED_SINCE));
    }

    static @NonNull List<String> lines(@Nullable String said) {
        return said == null || said.isBlank() ? List.of() : List.of(said.split("\n"));
    }

    /** @return the services as one text, a line each: the unit, then its ports */
    static @NonNull String wire(@NonNull List<Stays> stays) {
        return String.join("\n", stays.stream().map(each -> (each.unit() + " " + String.join(" ",
            each.ports().stream().map(String::valueOf).toList())).strip()).toList());
    }

    /** @return the services of such a text, null for none: not known */
    static @Nullable List<Stays> ofWire(@Nullable String wire) {
        return wire == null ? null : lines(wire).stream().map(line -> line.split(" ")).map(line -> new Stays(line[0],
            Arrays.stream(line).skip(1).map(RawValues::parsedInt).filter(Objects::nonNull).toList())).toList();
    }

    /**
     * @param stays null when not known
     * @return what a restart takes away for good, in words; null when nothing
     */
    public static @Nullable Microcopy sentence(@NonNull String server, @Nullable List<Stays> stays) {
        if (stays == null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_stays_unknown").withArg("server", server);
        }
        return stays.isEmpty() ? null : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_stays")
            .withArg("count", stays.size()).withArg("services", Microcopy.list(stays.stream().map(each ->
                each.ports().isEmpty() ? Microcopy.literal(each.unit())
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_stays_listens").withArg("service", each.unit())
                        .withArg("ports", String.join(", ", each.ports().stream().map(String::valueOf).toList())))
                .toList()));
    }

    /** @return {@code said} with {@link #sentence} behind it, as it is when there is nothing to add */
    public static @NonNull Microcopy added(@NonNull Microcopy said, @NonNull String server,
                                           @Nullable List<Stays> stays) {
        Microcopy more = sentence(server, stays);
        return more == null ? said : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_and_stays").withArg("said", said)
            .withArg("stays", more);
    }

    /** @return what stays away as a server's record tells it, one another Hohenheim keeps too; null when not known */
    public static @Nullable List<Stays> of(@NonNull Row server) {
        SystemSummary summary = SystemSummary.of(server);
        return summary == null ? null : summary.stays();
    }
}
