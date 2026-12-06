package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.SystemUsers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Whether a server has the programs it is asked for ({@link ServerPrograms#checkedOn}): one {@code command -v} loop in
 * the heartbeat's one round trip ({@link HostStorage#read}), stored on the server's record under {@link #KEY} beside
 * its other observed facts, with what needs each missing one judged at that moment.
 *
 * AIDEV-NOTE: what needs a missing program is stored with the finding so a master reads it off the server's kept
 * record (docs/cluster.md: a master keeps its servers' records and never judges their rows itself); the server's own
 * attention item and read judge it again from its rows now, so an app made since the last heartbeat counts at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerProgramCheck {

    /** The capabilities key the finding is stored under; its stamp is the facts' own ({@code facts_at}). */
    public static final String KEY = "server_programs";

    /** The id of its part in the heartbeat's read ({@link HostStorage#MARK}). */
    public static final String PART = "programs";

    /** The name of a server read's line about one missing program, before the program's name. */
    public static final String READ_LINE = "program ";

    private static final String MISSING = "missing";

    private static final String NEEDED = "needed";

    private ServerProgramCheck() {
    }

    /**
     * What a server's stored check found.
     *
     * @param missing    the commands it did not find, in the order asked
     * @param needed     per missing command, the ids of the uses that needed it when it was checked
     * @param measuredAt when it was checked
     */
    public record Stored(@NonNull List<String> missing, @NonNull Map<String, List<String>> needed,
                         @Nullable Instant measuredAt) {
    }

    /** @return the shell lines that print {@code present <command>} or {@code missing <command>} for each program */
    public static @NonNull String lines(@NonNull List<ServerProgram> programs) {
        List<String> commands = new ArrayList<>();
        for (ServerProgram program : programs) {
            commands.add(program.command());
        }
        String quoted = HostShell.quoteEach(commands);
        // The PATH every child of the controller runs with, before the shell's own: sbin is not on every login's.
        return "PATH=" + SystemUsers.SAFE_PATH + ":$PATH; for c in" + quoted + "; do if command -v \"$c\""
            + " >/dev/null 2>&1; then echo \"present $c\"; else echo \"missing $c\"; fi; done";
    }

    /** @return per command whether its line said present, for every line that said either */
    public static @NonNull Map<String, Boolean> parse(@NonNull String output) {
        Map<String, Boolean> answered = new LinkedHashMap<>();
        for (String line : output.split("\n")) {
            String[] parts = line.trim().split(" ", 2);
            if (parts.length == 2 && ("present".equals(parts[0]) || MISSING.equals(parts[0]))) {
                answered.put(parts[1].trim(), "present".equals(parts[0]));
            }
        }
        return answered;
    }

    /** @return per command whether the shell has it now; empty when the shell did not answer */
    public static @NonNull Map<String, Boolean> ask(@NonNull HostShell shell, @NonNull List<ServerProgram> programs) {
        HostShell.Result result = shell.run(lines(programs));
        return result.ok() ? parse(result.text()) : Map.of();
    }

    /** Records what a read found on the row, stamped {@code at}, with what needs each missing program now. */
    public static void record(@NonNull Row server, @NonNull Map<String, Boolean> answered, @NonNull Instant at) {
        List<String> missing = new ArrayList<>();
        answered.forEach((command, present) -> {
            if (!present) {
                missing.add(command);
            }
        });
        Map<String, List<String>> needed = new LinkedHashMap<>();
        neededNow(server, missing).forEach((program, uses) -> {
            List<String> ids = new ArrayList<>();
            for (ProgramUse use : uses) {
                ids.add(use.id().toString());
            }
            needed.put(program.command(), ids);
        });
        HostPreflight.recordKeyed(server, Map.of(KEY, Map.of(MISSING, missing, NEEDED, needed)), at);
    }

    /** @return the row's stored finding, null when it was never checked (a kept record of a server included) */
    public static @Nullable Stored storedOf(@NonNull Row server) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> stored)) {
            return null;
        }
        List<String> missing = new ArrayList<>();
        if (stored.get(MISSING) instanceof List<?> commands) {
            for (Object command : commands) {
                missing.add(String.valueOf(command));
            }
        }
        Map<String, List<String>> needed = new LinkedHashMap<>();
        if (stored.get(NEEDED) instanceof Map<?, ?> uses) {
            uses.forEach((command, ids) -> {
                List<String> named = new ArrayList<>();
                if (ids instanceof List<?> list) {
                    for (Object id : list) {
                        named.add(String.valueOf(id));
                    }
                }
                needed.put(String.valueOf(command), named);
            });
        }
        return new Stored(missing, needed, HostPreflight.factMeasuredAt(server, KEY));
    }

    /**
     * Judges, from the server's rows now, what needs each missing program: each use naming one is judged once.
     *
     * @return per missing program that something configured there needs, those uses; a missing command this build
     *         does not declare is left out
     */
    public static @NonNull Map<ServerProgram, List<ProgramUse>> neededNow(@NonNull Row server,
                                                                          @NonNull Collection<String> missing) {
        Map<ServerProgram, List<ProgramUse>> needed = new LinkedHashMap<>();
        if (missing.isEmpty()) {
            return needed;
        }
        for (ProgramUse use : ProgramUses.REGISTRY) {
            boolean names = false;
            for (ServerProgram program : use.programs()) {
                names |= missing.contains(program.command());
            }
            if (!names) {
                continue;
            }
            for (ServerProgram program : use.neededOn(server)) {
                if (missing.contains(program.command())) {
                    needed.computeIfAbsent(program, unused -> new ArrayList<>()).add(use);
                }
            }
        }
        return needed;
    }

    /**
     * @return per missing program the uses that needed it as the server last told it (a kept record on a master); a
     *         use this build does not know is left out, a program none of whose uses it knows keeps none
     */
    public static @NonNull Map<ServerProgram, List<ProgramUse>> neededAsTold(@NonNull Stored stored) {
        Map<ServerProgram, List<ProgramUse>> needed = new LinkedHashMap<>();
        stored.needed().forEach((command, ids) -> {
            ServerProgram program = ServerPrograms.byCommand(command);
            if (program == null || !stored.missing().contains(command)) {
                return;
            }
            List<ProgramUse> uses = new ArrayList<>();
            for (String id : ids) {
                Identifier parsed = Identifier.tryParse(id);
                ProgramUse use = parsed == null ? null : ProgramUses.REGISTRY.get(parsed);
                if (use != null) {
                    uses.add(use);
                }
            }
            needed.put(program, uses);
        });
        return needed;
    }

    /** @return the uses' refusals as one sentence: "builds from a Git repository are refused; ..." */
    public static @NonNull Microcopy refusedBy(@NonNull List<ProgramUse> uses) {
        if (uses.isEmpty()) {
            return HohenheimMicrocopy.HOST_PROGRAM.of("refused_unknown");
        }
        Microcopy joined = uses.getFirst().refused();
        for (ProgramUse use : uses.subList(1, uses.size())) {
            joined = HohenheimMicrocopy.HOST_PROGRAM.of("joined").withArg("first", joined)
                .withArg("then", use.refused());
        }
        return joined;
    }

    /** @return what needs a program, as one phrase: "building from a Git repository, ..."; uses is never empty */
    private static @NonNull Microcopy labelledBy(@NonNull List<ProgramUse> uses) {
        Microcopy joined = uses.getFirst().label();
        for (ProgramUse use : uses.subList(1, uses.size())) {
            joined = HohenheimMicrocopy.HOST_PROGRAM.of("listed").withArg("first", joined).withArg("then", use.label());
        }
        return joined;
    }

    /**
     * @return the missing commands a server says it lacks: each the installer brings on every run, and each something
     *         configured there needs; one a step the installer was not asked for brings (ZFS, Docker, Incus, a pool),
     *         that nothing there needs, is no news
     */
    private static @NonNull List<String> worthSaying(@NonNull Stored stored,
                                                     @NonNull Map<ServerProgram, List<ProgramUse>> needed) {
        List<String> said = new ArrayList<>();
        for (String command : stored.missing()) {
            ServerProgram program = ServerPrograms.byCommand(command);
            if (program == null || program.installedBy() == ServerProgram.InstallerStep.BASE
                    || needed.containsKey(program)) {
                said.add(command);
            }
        }
        return said;
    }

    /** @return the quiet fact a server's page says of its missing programs, null when none is worth saying */
    public static @Nullable Microcopy missingFact(@NonNull Row server) {
        Stored stored = storedOf(server);
        if (stored == null || stored.missing().isEmpty()) {
            return null;
        }
        List<String> said = worthSaying(stored, neededNow(server, stored.missing()));
        return said.isEmpty() ? null
            : HohenheimMicrocopy.HOST_PROGRAM.of("missing_fact").withArg("programs", String.join(", ", said));
    }

    /**
     * @return the programs the server's page says it lacks ({@link #missingFact}) that the privileged helper installs,
     *         in the order its check asked them; none for a server never checked
     */
    public static @NonNull List<ServerProgram> installable(@NonNull Row server) {
        Stored stored = storedOf(server);
        List<ServerProgram> installable = new ArrayList<>();
        if (stored == null || stored.missing().isEmpty()) {
            return installable;
        }
        for (String command : worthSaying(stored, neededNow(server, stored.missing()))) {
            ServerProgram program = ServerPrograms.byCommand(command);
            if (program != null && program.installedBy().installs()) {
                installable.add(program);
            }
        }
        return installable;
    }

    /**
     * What a server's read says of its programs: one line per missing one worth saying, its package and what needs
     * it there now, or one line that none is missing; nothing for a server never checked.
     *
     * @return per server key its lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            Stored stored = storedOf(server);
            if (stored == null) {
                continue;
            }
            Map<ServerProgram, List<ProgramUse>> needed = neededNow(server, stored.missing());
            List<String> missing = worthSaying(stored, needed);
            List<RecordReadLines.Line> said = new ArrayList<>();
            if (missing.isEmpty()) {
                said.add(new RecordReadLines.Line("programs",
                    access.text(HohenheimMicrocopy.HOST_PROGRAM.of("read_all_present"))));
            }
            for (String command : missing) {
                ServerProgram program = ServerPrograms.byCommand(command);
                List<ProgramUse> uses = program == null ? List.of() : needed.getOrDefault(program, List.of());
                String debianPackage = program == null ? command : program.debianPackage();
                said.add(new RecordReadLines.Line(READ_LINE + command, access.text(uses.isEmpty()
                    ? HohenheimMicrocopy.HOST_PROGRAM.of("read_missing_unneeded").withArg("package", debianPackage)
                    : HohenheimMicrocopy.HOST_PROGRAM.of("read_missing").withArg("package", debianPackage)
                        .withArg("needed", labelledBy(uses)))));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }
}
