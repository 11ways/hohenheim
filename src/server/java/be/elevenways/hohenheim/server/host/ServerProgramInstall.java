package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Installs the programs a server lacks, the ones its page lists ({@link ServerProgramCheck#installable}), through its
 * privileged helper's {@code programs-install} arm, then asks the server's heartbeat for a fresh reading.
 *
 * AIDEV-NOTE: the helper is sent program NAMES only, each a declared program of a step the installer installs; it
 * maps them to packages through the installer's own table written into it ({@code PROGRAM_PACKAGES}), so no package
 * name ever travels from here, and it refuses a name outside that table too. Hohenheim never installs by itself: only
 * an operator's act calls this, his Install what is missing, or work he started that runs the programs (a server's
 * Kerberos set, a folder's mount on another machine, a route into the VPN).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerProgramInstall {

    /** The longest one package's install may take on the server, beside the index update before the first. */
    private static final long SECONDS_PER_PROGRAM = 660;

    private ServerProgramInstall() {
    }

    /** What the helper said of one program it was asked to install; its tokens are the arm's own words. */
    public enum Said {

        /** Its package was installed now, and the program answers. */
        INSTALLED("installed"),

        /** It was there already: nothing was installed for it. */
        PRESENT("present"),

        /** Its package could not be installed, or the program still does not answer: the line says why. */
        FAILED("failed");

        private final String token;

        Said(@NonNull String token) {
            this.token = token;
        }

        /** @return the word the arm prints first on the program's line */
        public @NonNull String token() {
            return this.token;
        }

        /** @return the member printed as {@code token}, null for a word the arm does not print */
        static @Nullable Said ofToken(@NonNull String token) {
            for (Said said : values()) {
                if (said.token.equals(token)) {
                    return said;
                }
            }
            return null;
        }
    }

    /**
     * One program's outcome.
     *
     * @param line the package manager's last line for a failed one, else empty
     */
    public record Outcome(@NonNull ServerProgram program, @NonNull Said said, @NonNull String line) {
    }

    /**
     * What one install did on a server.
     *
     * @param outcomes     per program asked, in the order asked; none when nothing installable was missing
     * @param refused      the helper's own words when it installed nothing (none installed, older, refused), else null
     * @param readingAgain whether the server's heartbeat is reading it again now
     */
    public record Done(@NonNull List<Outcome> outcomes, @Nullable String refused, boolean readingAgain) {

        /** @return whether every program asked is there now: none failed and the helper refused nothing */
        public boolean complete() {
            return this.refused == null && this.outcomes.stream().noneMatch(outcome -> outcome.said() == Said.FAILED);
        }
    }

    /**
     * Ends an install's run FAILED in its own words: one in which a program could not be installed, a part of what
     * was asked or all of it, or the helper installed nothing (its run said "succeeded" before, RUN399 and RUN400).
     *
     * AIDEV-NOTE: a run ends FAILED in the words of a refusal its failure carries as its cause (OperationRuns), and
     * REFUSED when the handler throws the refusal itself: the work was tried, so it failed. The words are the run's own,
     * per program, so a run that installed one program and not another says both.
     */
    public static final class NotInstalled extends RuntimeException {

        public NotInstalled(@NonNull Microcopy words) {
            super("a program could not be installed", new DomainRefusal(HohenheimRefusalReason.HOST_PROGRAM_MISSING,
                "a program could not be installed", words), false, false);
        }
    }

    /**
     * Installs what the server's page says it lacks and the helper installs, then asks its heartbeat for a fresh
     * reading when anything was installed.
     *
     * @param askHeartbeat asks the heartbeat of a server to run now; whether a run of it is under way
     */
    public static @NonNull Done install(@NonNull Row server, @NonNull HostShell shell,
                                        @NonNull Predicate<Row> askHeartbeat) {
        List<ServerProgram> missing = ServerProgramCheck.installable(server);
        if (missing.isEmpty()) {
            return new Done(List.of(), null, false);
        }
        List<String> commands = new ArrayList<>();
        for (ServerProgram program : missing) {
            commands.add(program.command());
        }
        Done done = run(shell, commands);
        boolean installed = done.outcomes().stream().anyMatch(outcome -> outcome.said() != Said.FAILED);
        return installed ? new Done(done.outcomes(), done.refused(), askHeartbeat.test(server)) : done;
    }

    /**
     * Judges an install run before work that runs its programs (a server's Kerberos, a folder's mount on another
     * machine), asking the server's heartbeat for a fresh reading once it installed one.
     *
     * AIDEV-NOTE: the work asks the helper for ALL its programs every time, a present one answered without an install,
     * because a fresh server's stored check may not be read yet: the realm that makes the page ask for them is stored
     * only after the work succeeded (2026-12-07, a fresh Debian 13 install refusing "kinit is missing").
     *
     * @param askHeartbeat asks the heartbeat of a server to run now; whether a run of it is under way
     * @return the words of the programs installed now; null when every one was there already
     * @throws Violations {@code host_programs_not_installed} in the run's own words, per program, when the helper
     *                    refused or one could not be installed
     */
    public static @Nullable Microcopy before(@NonNull Row server, @NonNull Done done,
                                             @NonNull Predicate<Row> askHeartbeat) {
        List<Outcome> installed = done.outcomes().stream().filter(outcome -> outcome.said() == Said.INSTALLED)
            .toList();
        boolean readingAgain = !installed.isEmpty() && askHeartbeat.test(server);
        String name = ServerPrograms.nameOf(server);
        if (!done.complete()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_programs_not_installed")
                .withArg("said", words(new Done(done.outcomes(), done.refused(), readingAgain), name)));
        }
        return installed.isEmpty() ? null : words(new Done(installed, null, readingAgain), name);
    }

    /**
     * Runs the helper's arm for exactly these programs.
     *
     * @throws IllegalArgumentException for a name that is no declared program of a step the installer installs,
     *                                  before the shell is asked anything
     */
    public static @NonNull Done run(@NonNull HostShell shell, @NonNull List<String> commands) {
        Map<String, ServerProgram> asked = new LinkedHashMap<>();
        for (String command : commands) {
            ServerProgram program = ServerPrograms.byCommand(command);
            if (program == null || !program.installedBy().installs()) {
                throw new IllegalArgumentException("'" + command + "' is no program the installer installs");
            }
            asked.put(command, program);
        }
        if (asked.isEmpty()) {
            return new Done(List.of(), null, false);
        }
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell,
            PrivilegedHelper.Verb.PROGRAMS_INSTALL, asked.keySet().toArray(String[]::new)),
            SECONDS_PER_PROGRAM * (asked.size() + 1));
        Map<String, Outcome> said = new LinkedHashMap<>();
        // The last line that is no program's: the helper's refusal, a time that ran out, or the shell's own complaint.
        String unsaid = "";
        for (String line : result.text().split("\n")) {
            String[] parts = line.trim().split(" ", 3);
            Said word = parts.length >= 2 ? Said.ofToken(parts[0]) : null;
            ServerProgram program = word == null ? null : asked.get(parts[1]);
            if (program != null) {
                said.put(program.command(), new Outcome(program, word, parts.length == 3 ? parts[2].trim() : ""));
            } else if (!line.isBlank()) {
                unsaid = line.trim();
            }
        }
        if (unsaid.isEmpty()) {
            unsaid = "exit status " + result.exitCode();
        }
        if (said.isEmpty()) {
            return new Done(List.of(), unsaid, false);
        }
        List<Outcome> outcomes = new ArrayList<>();
        for (ServerProgram program : asked.values()) {
            Outcome outcome = said.get(program.command());
            // A program the arm never reached (its time ran out on one before it) failed without a line of its own.
            outcomes.add(outcome != null ? outcome : new Outcome(program, Said.FAILED, unsaid));
        }
        return new Done(outcomes, null, false);
    }

    /** @return the run's words: a sentence per program, or why nothing was installed, then whether it is read again */
    public static @NonNull Microcopy words(@NonNull Done done, @NonNull String server) {
        if (done.refused() != null) {
            return HohenheimMicrocopy.HOST_PROGRAM.of("install_refused").withArg("server", server)
                .withArg("said", done.refused());
        }
        if (done.outcomes().isEmpty()) {
            return HohenheimMicrocopy.HOST_PROGRAM.of("install_none").withArg("server", server);
        }
        Microcopy joined = null;
        for (Outcome outcome : done.outcomes()) {
            Microcopy one = HohenheimMicrocopy.HOST_PROGRAM.of("program_install_" + outcome.said().token())
                .withArg("program", outcome.program().command()).withArg("server", server)
                .withArg("package", outcome.program().debianPackage()).withArg("line", outcome.line());
            joined = joined == null ? one
                : HohenheimMicrocopy.HOST_PROGRAM.of("joined").withArg("first", joined).withArg("then", one);
        }
        return done.readingAgain()
            ? HohenheimMicrocopy.HOST_PROGRAM.of("install_reading_again").withArg("said", joined)
                .withArg("server", server)
            : HohenheimMicrocopy.HOST_PROGRAM.of("install_said").withArg("said", joined);
    }
}
