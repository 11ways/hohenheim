package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Debian's package manager: what apt and dpkg print, read.
 *
 * AIDEV-NOTE: an update is a security update when ANY version newer than the installed one stands in a security
 * archive (label Debian-Security, or an archive or codename ending in -security), read from the version table: a point
 * release can carry the same version or a later one, and then apt names Debian's own archive as its source. Never by
 * the package's name, and never by the address: Hetzner's mirror of Debian-Security keeps the label.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AptPackages implements PackageManager {

    private static final Pattern UPGRADABLE =
        Pattern.compile("^([^/ ]+)/\\S+ (\\S+) (\\S+) \\[upgradable from: (\\S+)]$");
    private static final Pattern RELEASE = Pattern.compile("(?:^|,)([aln])=([^,]*)");
    private static final Pattern INST = Pattern.compile("^Inst (\\S+)(?: \\[([^]]+)])? \\((\\S+) .*");

    /** What an install of Hohenheim's own carries on its command line, as the machine's log keeps it. */
    private static final String OURS = "/var/lib/hohenheim-updates/";

    /** The most changes read from the log. */
    private static final int CHANGES = 30;

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("apt");
    }

    @Override
    public boolean speaksFor(@NonNull Map<String, List<String>> sections) {
        return sections.containsKey("upgradable");
    }

    @Override
    public @NonNull SystemState read(@NonNull Map<String, List<String>> sections) {
        List<String> broken = new ArrayList<>(words(sections, "audit"));
        broken.addAll(words(sections, "check"));
        List<String> auto = words(sections, "auto");
        boolean taken = auto.contains("taken");
        // Its own timer installs only while both switches are on and the program is there.
        boolean own = auto.contains("installed") && on(auto, "Unattended-Upgrade", false) && on(auto, "Enable", true);
        List<String> copied = words(sections, "copy");
        SystemState.Copy copy = copied.size() < 2 || epoch(copied.getFirst()) == null ? null
            : new SystemState.Copy(epoch(copied.getFirst()), number(copied.get(1)),
                List.copyOf(copied.subList(2, copied.size())));
        return SystemState.of(sections, new SystemState.Packages(
            words(sections, "lists").isEmpty() ? null : epoch(words(sections, "lists").getFirst()),
            words(sections, "sources"), List.copyOf(broken), updates(sections),
            words(sections, "installed").isEmpty() ? 0 : number(words(sections, "installed").getFirst()),
            stale(words(sections, "stale")), words(sections, "restart").stream().distinct().toList(), own, taken,
            words(sections, "kept"), copy, words(sections, "holders"), changes(sections)));
    }

    private static @NonNull List<SystemState.Update> updates(@NonNull Map<String, List<String>> sections) {
        Map<String, String> labels = new HashMap<>();
        Set<String> secure = new HashSet<>();
        String archive = null;
        for (String line : sections.getOrDefault("releases", List.of())) {
            String text = line.strip();
            if (text.startsWith("release ") && archive != null) {
                Matcher parts = RELEASE.matcher(text.substring("release ".length()));
                while (parts.find()) {
                    String value = parts.group(2);
                    if (parts.group(1).equals("l")) {
                        labels.put(archive, value);
                    }
                    if (value.endsWith("-security") || value.equals("Debian-Security")) {
                        secure.add(archive);
                    }
                }
            } else if (text.matches("^-?\\d+ .*")) {
                archive = text.substring(text.indexOf(' ') + 1);
            }
        }
        // Per package: the archives of every version above the installed one, and of the one apt would take.
        Map<String, Boolean> security = new HashMap<>();
        Map<String, String> source = new HashMap<>();
        String name = null;
        String candidate = null;
        String version = null;
        boolean newer = false;
        for (String line : sections.getOrDefault("policy", List.of())) {
            if (!line.startsWith(" ") && line.endsWith(":")) {
                name = line.substring(0, line.length() - 1);
                newer = false;
                version = null;
            } else if (name == null) {
                continue;
            } else if (line.startsWith("  Candidate: ")) {
                candidate = line.substring("  Candidate: ".length()).strip();
            } else if (line.startsWith("  Version table:")) {
                newer = true;
            } else if (line.startsWith(" *** ")) {
                newer = false;
            } else if (newer && line.startsWith("        ")) {
                String from = line.strip().substring(line.strip().indexOf(' ') + 1);
                if (secure.contains(from)) {
                    security.put(name, true);
                }
                if (version != null && version.equals(candidate)) {
                    source.putIfAbsent(name, labels.getOrDefault(from, from));
                }
            } else if (newer) {
                version = line.strip().split(" ")[0];
            }
        }
        Map<String, String> what = new HashMap<>();
        for (String line : words(sections, "words")) {
            String[] parts = line.split("\t", 2);
            what.put(parts[0], parts.length < 2 ? null : parts[1]);
        }
        Set<String> holds = new HashSet<>(words(sections, "holds"));
        Set<String> seen = new HashSet<>();
        List<SystemState.Update> updates = new ArrayList<>();
        for (String line : words(sections, "upgradable")) {
            Matcher each = UPGRADABLE.matcher(line);
            if (each.matches()) {
                String bare = each.group(1);
                // The second architecture of one package is named with it, as an install must.
                String called = seen.add(bare) ? bare : bare + ":" + each.group(3);
                updates.add(new SystemState.Update(called, what.get(bare), each.group(4), each.group(2),
                    source.get(bare), security.containsKey(bare), holds.contains(called) || holds.contains(bare)));
            }
        }
        return List.copyOf(updates);
    }

    /** @return what the machine's own log says of the last weeks, newest first, without Hohenheim's own installs */
    private static @NonNull List<SystemState.Change> changes(@NonNull Map<String, List<String>> sections) {
        ZoneId zone = null;
        try {
            List<String> said = words(sections, "zone");
            zone = said.isEmpty() ? null : ZoneId.of(said.getFirst());
        } catch (DateTimeException unknown) {
            // Its times are then not known, rather than off by hours.
        }
        List<SystemState.Change> changes = new ArrayList<>();
        Map<String, String> entry = new HashMap<>();
        for (String line : sections.getOrDefault("history", List.of())) {
            int colon = line.indexOf(": ");
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon);
            if (key.equals("Start-Date")) {
                entry.clear();
            }
            entry.put(key, line.substring(colon + 2).strip());
            String command = entry.getOrDefault("Commandline", "");
            if (!key.equals("End-Date") || !entry.containsKey("Start-Date") || command.contains(OURS)) {
                continue;
            }
            String by = entry.get("Requested-By");
            changes.addFirst(new SystemState.Change(logged(entry.get("Start-Date"), zone),
                by == null ? null : by.replaceFirst(" \\(\\d+\\)$", ""), command.contains("unattended-upgrade"),
                names(entry.get("Upgrade"), entry.get("Reinstall")),
                names(entry.get("Install")), names(entry.get("Remove"), entry.get("Purge")),
                names(entry.get("Downgrade")), entry.get("Error")));
        }
        return List.copyOf(changes.subList(0, Math.min(CHANGES, changes.size())));
    }

    private static @Nullable Instant logged(@NonNull String at, @Nullable ZoneId zone) {
        try {
            return zone == null ? null : LocalDateTime.parse(at.replaceAll(" +", "T")).atZone(zone).toInstant();
        } catch (DateTimeException unreadable) {
            return null;
        }
    }

    /** @return the packages of these lines of the log, each "name:amd64 (1, 2), other:all (3, 4)" */
    private static @NonNull List<String> names(@Nullable String @NonNull ... lines) {
        List<String> names = new ArrayList<>();
        for (String line : lines) {
            if (line != null) {
                for (String each : line.split("\\), ")) {
                    names.add(each.split("[: ]", 2)[0]);
                }
            }
        }
        return List.copyOf(names);
    }

    @Override
    public @NonNull List<SystemState.Installed> installed(@NonNull String said) {
        List<SystemState.Installed> installed = new ArrayList<>();
        for (String line : said.split("\n")) {
            String[] parts = line.split("\t", 5);
            if (parts.length == 5 && parts[0].startsWith("ii")) {
                installed.add(new SystemState.Installed(parts[1], parts[2], parts[3], parts[4]));
            }
        }
        return installed;
    }

    @Override
    public @NonNull SystemRehearsal rehearsal(@NonNull String said) {
        List<SystemRehearsal.Taken> takes = new ArrayList<>();
        List<SystemRehearsal.Left> left = new ArrayList<>();
        List<SystemRehearsal.Room> rooms = new ArrayList<>();
        List<String> again = new ArrayList<>();
        List<String> waits = new ArrayList<>();
        Long fetch = null;
        for (String line : said.split("\n")) {
            String[] parts = line.split(" ", 4);
            Matcher inst = INST.matcher(line);
            if (inst.matches()) {
                takes.add(new SystemRehearsal.Taken(inst.group(1), inst.group(2), inst.group(3)));
            } else if (parts[0].equals("left") && parts.length > 2) {
                left.add(new SystemRehearsal.Left(parts[1], parts[2], parts.length > 3 ? parts[3].strip() : ""));
            } else if (parts[0].equals("fetch") && parts.length == 2) {
                fetch = RawValues.parsedLong(parts[1]);
            } else if (parts[0].equals("room") && parts.length == 4) {
                rooms.add(room(parts));
            } else if (parts[0].equals("again") && parts.length == 2) {
                again.add(parts[1]);
            } else if (parts[0].equals("waits") && parts.length > 2) {
                waits.add(line.substring("waits ".length()));
            }
        }
        return new SystemRehearsal(List.copyOf(takes), List.copyOf(left), fetch, List.copyOf(again), stale(waits),
            List.copyOf(rooms));
    }

    private static SystemRehearsal.@NonNull Room room(@NonNull String @NonNull [] parts) {
        Long needed = RawValues.parsedLong(parts[2]);
        Long free = RawValues.parsedLong(parts[3]);
        return new SystemRehearsal.Room(parts[1], needed == null ? 0 : needed, free == null ? 0 : free);
    }

    private static @NonNull List<SystemState.Stale> stale(@NonNull List<String> lines) {
        List<SystemState.Stale> stale = new ArrayList<>();
        for (String line : lines) {
            String[] parts = line.split(" ", 2);
            stale.add(new SystemState.Stale(parts[0], parts.length < 2 ? "" : parts[1]));
        }
        return List.copyOf(stale);
    }

    /** @return the section's lines that say something */
    private static @NonNull List<String> words(@NonNull Map<String, List<String>> sections, @NonNull String name) {
        return sections.getOrDefault(name, List.of()).stream().filter(line -> !line.isBlank()).toList();
    }

    private static boolean on(@NonNull List<String> auto, @NonNull String name, boolean unsaid) {
        for (String line : auto) {
            if (line.startsWith("APT::Periodic::" + name + " ")) {
                return !line.contains("\"0\"");
            }
        }
        return unsaid;
    }

    private static @Nullable Instant epoch(@NonNull String seconds) {
        Long at = RawValues.parsedLong(seconds.strip());
        return at == null ? null : Instant.ofEpochSecond(at);
    }

    private static int number(@NonNull String text) {
        Integer number = RawValues.parsedInt(text.strip());
        return number == null ? 0 : number;
    }
}
