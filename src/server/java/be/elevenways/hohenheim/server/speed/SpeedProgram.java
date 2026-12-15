package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.constateur.Download;
import be.elevenways.constateur.Launcher;
import be.elevenways.constateur.ResultFile;
import be.elevenways.constateur.Scratch;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The measuring program (Constateur) on a machine: the Linux x64 download this build carries, checked against the
 * checksum its build pinned, unpacked on the machine the first time a measurement is asked there, the command a run
 * starts, and how the machine is asked whether a run's program still lives there.
 *
 * AIDEV-NOTE: the download rides the server resources (build.gradle, benchDistribution) and is never fetched from
 * anywhere at run time. It is copied out of the jar into a temporary file of its own only when a machine lacks it
 * (so two machines unpacking at once never share one), streamed to the machine and removed again. Hohenheim has no
 * home for unpacked tools outside the data folder (the nixpacks cache lives there too), so the machine keeps exactly
 * one copy, {@code <tested folder>/.constateur/<first 16 of its checksum>} (about 60 MB, which a backup of the data
 * folder carries), by and as the user the machine's shell runs as. Any other name of exactly that shape is an earlier
 * or later build's and is removed once no process runs from it, so a rollback unpacks its own again from its own jar;
 * nothing of another shape is ever touched. An unpack goes into a temporary folder of its own and is moved into place
 * by a move that fails rather than nests; the loser of two unpacks at once keeps the winner's copy, which is the same
 * build by its name, and a temporary folder is removed only once it is older than any unpack may take
 * ({@link #unpack}). A process is this run's program only when its command line holds the run's own result path as
 * one argument ({@link #ask}): a process id alone is no identity. The program's folder of before its rename to
 * Constateur ({@link #FORMER_HOME}) is taken away by the same means ({@link #clearFormerHome}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedProgram {

    /** Where the download rides the jar's resources. */
    static final String RESOURCE = "/" + Launcher.FOLDER + "/" + Download.LINUX_X64.archive();

    /** The folder, inside the tested folder, the program is unpacked and its result files are written in. */
    static final String HOME = "." + Launcher.NAME;

    /**
     * The program's folder of before its rename to Constateur, which servers measured before still hold.
     *
     * AIDEV-NOTE: the former name is kept only to take that folder away ({@link #clearFormerHome}); a run started
     * from it before the rename is found by its stored result path, which names it, as every run is.
     */
    static final String FORMER_HOME = ".zenit-bench";

    /** The launcher inside a build's folder: the one folder its download unpacks to, then the command. */
    private static final String LAUNCHER = "/" + Launcher.FOLDER + "/" + Launcher.UNIX_NAME;

    /**
     * The lock file beside the program that a launch holds for its program's life (flock on a descriptor the program
     * inherits): never two measurements in one tested folder, whichever process or install starts them.
     */
    static final String LOCK = "measure.lock";

    /** The first line of a launch the machine's lock refused: a measurement is already running there. */
    static final String BUSY = "busy";

    /** What the asking snippet says when it could not see itself among the processes: the list was not read. */
    private static final String UNREAD = "unread";

    /** What the disk part writes to the tested folder and removes again: the program's own scratch size. */
    public static final long SCRATCH_BYTES = Scratch.SIZE;

    /** How long unpacking the download on a machine may take; a temporary folder older than this is no unpack's. */
    private static final long UNPACK_SECONDS = 300;

    /** How long asking a machine about a run's program may take. */
    private static final long ASK_SECONDS = 30;

    /** Where a download comes from: this build's resource, or a test's stand-in program. */
    public interface Source {

        /**
         * @return the SHA-256 its build pinned, which names its folder on a machine
         * @throws IOException when this build carries none
         */
        @NonNull String sha256() throws IOException;

        /**
         * @return a new temporary file holding exactly the pinned bytes, which the caller removes
         * @throws IOException when this build carries none, or its bytes are not the pinned ones
         */
        @NonNull Path copy() throws IOException;
    }

    /** The source of the download: the resource this build carries, unless a test installs a stand-in. */
    public static final PlatformSeam<Source> SOURCE = PlatformSeam.withDefault(Source.class, new Shipped());

    /**
     * Why a machine was not measured: a SPEED key and its text arguments, kept with the run as they are so its words
     * are said in each reader's language ({@link #words}).
     */
    public static final class Refused extends Exception {

        private final String key;
        private final Map<String, String> args;
        private final boolean machineFact;

        Refused(@NonNull String key, @NonNull Map<String, String> args, boolean machineFact) {
            super(key);
            this.key = key;
            this.args = Map.copyOf(args);
            this.machineFact = machineFact;
        }

        public @NonNull String key() {
            return this.key;
        }

        public @NonNull Map<String, String> args() {
            return this.args;
        }

        /**
         * @return whether it is a fact about the machine (another system, no shell), so it "cannot be measured
         *         here"; otherwise it refused this attempt only (no answer, a folder it could not write)
         */
        public boolean machineFact() {
            return this.machineFact;
        }

        public @NonNull Microcopy words() {
            return wordsOf(this.key, this.args);
        }
    }

    /** What a machine said of a run's program when asked ({@link #ask}). */
    public enum Seen {
        /** A process holding the run's result path lives there. */
        ALIVE,
        /** It lived and was sent SIGTERM. */
        STOPPED,
        /** No process holds the path, and the asking shell saw itself among the processes it read. */
        GONE,
        /** The machine did not answer: nothing is known. */
        NOT_ANSWERED
    }

    /** @return the words of a refusal kept as its key and arguments */
    public static @NonNull Microcopy wordsOf(@NonNull String key, @NonNull Map<String, String> args) {
        Microcopy words = HohenheimMicrocopy.SPEED.of(key);
        for (Map.Entry<String, String> arg : args.entrySet()) {
            words = words.withArg(arg.getKey(), arg.getValue());
        }
        return words;
    }

    /**
     * Where a machine runs the program and what it tests.
     *
     * @param shell   the shell that reaches the machine
     * @param tested  the tested folder as the machine resolves it
     * @param program the unpacked program's launcher
     * @param sha256  the download it is
     */
    public record Installed(@NonNull HostShell shell, @NonNull String tested, @NonNull String program,
                            @NonNull String sha256) {

        /** @return the result file of one run, inside the program's own folder, carrying its follower's token */
        @NonNull String resultFile(long runId, @NonNull String token) {
            return this.tested + "/" + HOME + "/run-" + runId + "-" + token + ".json";
        }

        /**
         * @return the snippet that starts one run: it takes the machine's lock or says {@link #BUSY} (any other failure
         *         of the lock says nothing and starts nothing), says its process id, then is the program, whose command
         *         line holds the run's result path and which holds the lock until it ends
         */
        @NonNull String command(@NonNull String resultFile, boolean disk) {
            return "cd " + HostShell.quote(this.tested) + " && exec 9>>" + HostShell.quote(this.tested + "/" + HOME
                + "/" + LOCK) + " && { " + ServerPrograms.FLOCK.command() + " -n 9; f=$?; [ $f -eq 0 ] || {"
                + " [ $f -eq 1 ] && echo " + BUSY + "; exit 75; }; } && echo \"pid $$\" && exec "
                + HostShell.quote(this.program) + " --machine --result " + HostShell.quote(resultFile) + " --folder "
                + HostShell.quote(this.tested) + (disk ? "" : " --no-disk");
        }
    }

    /**
     * Has the program of a run's build remove what a cut-off run left in its tested folder (its own leftover sweep,
     * which takes nothing still locked); nothing else ever deletes there. A build no longer unpacked removes nothing.
     *
     * AIDEV-NOTE: the build is looked up beside the run's own result file, which a run started before the rename to
     * Constateur wrote under FORMER_HOME, and its launcher in the one folder its download unpacked to, whatever that
     * build named it; so a run cut off by the deploy that renamed the program is swept by its own build.
     *
     * @return what the program said, for the log
     */
    static @NonNull String clearLeftovers(@NonNull HostShell shell, @NonNull String folder, @NonNull String sha256,
                                          @NonNull String resultFile) {
        String build = resultFile.substring(0, Math.max(0, resultFile.lastIndexOf('/'))) + "/"
            + sha256.substring(0, Math.min(16, sha256.length()));
        HostShell.Result said = shell.run("l=; for c in " + HostShell.quote(build) + "/*/" + Launcher.UNIX_NAME
            + "; do [ -x \"$c\" ] && l=$c; done; [ -n \"$l\" ] || { echo 'no program'; exit 0; }; exec \"$l\""
            + " --clear-leftovers --machine --folder " + HostShell.quote(folder) + " --result "
            + HostShell.quote(resultFile), ASK_SECONDS);
        return said.text();
    }

    /**
     * @return the result file a run's program wrote, checked against its format; null when there is none or it does
     *         not read as one
     */
    static @Nullable String fetch(@NonNull HostShell shell, @NonNull String resultFile) {
        HostShell.Result read = shell.run("cat -- " + HostShell.quote(resultFile), 60);
        if (!read.ok()) {
            return null;
        }
        try {
            ResultFile.fromJson(read.text());
            return read.text();
        } catch (RuntimeException unreadable) {
            Blast.log("SPEED: a result file did not read as one -", unreadable.getMessage());
            return null;
        }
    }

    private SpeedProgram() {
    }

    /**
     * The tested folder of a machine as configured: the controller's data folder on its own machine, the hosts' volume
     * root on a machine reached by ssh, where its apps' data lives. It may be relative; {@link #install} resolves it
     * on the machine.
     */
    public static @NonNull String testedFolder(@NonNull Row shellRecord) {
        return ServerMachines.LOCAL.equals(ServerMachines.keyOf(shellRecord))
            ? DataDirectory.path().toAbsolutePath().normalize().toString() : VolumeBackends.volumeRoot();
    }

    /**
     * Asks the machine whether a run's program lives there, by the result path its command line holds, and stops it
     * when asked to; "stopped" is said only when the signal was delivered, "gone" only when the asking shell found
     * itself among the processes it read, so a process list it could not read is no answer.
     *
     * AIDEV-NOTE: each process's arguments are compared with the shell's own test, never by a program that carries the
     * path in its own arguments (grep would find itself).
     *
     * @param stop   whether a living one is sent SIGTERM
     * @param remove whether the run's result file goes when none lives: false while its follower may still read it
     */
    static @NonNull Seen ask(@NonNull HostShell shell, @NonNull String resultFile, boolean stop, boolean remove) {
        String path = HostShell.quote(resultFile);
        HostShell.Result said;
        try {
            said = shell.run("r=" + path + "; p=; me=; for d in /proc/[0-9]*; do [ \"$d\" = \"/proc/$$\" ] && me=1;"
                + " tr '\\0' '\\n' < \"$d/cmdline\" 2>/dev/null | { while IFS= read -r a; do"
                + " [ \"$a\" = \"$r\" ] && exit 0;"
                + " done; exit 1; } && p=\"$p ${d#/proc/}\"; done; if [ -z \"$me\" ]; then echo " + UNREAD
                + "; elif [ -n \"$p\" ]; then "
                + (stop ? "kill -TERM $p 2>/dev/null && echo stopped || echo alive" : "echo alive")
                + "; else " + (remove ? "rm -f -- \"$r\" && " : "") + "echo gone; fi", ASK_SECONDS);
        } catch (RuntimeException unreached) {
            // A shell that could not even be opened is a machine that did not answer.
            return Seen.NOT_ANSWERED;
        }
        if (!said.ok()) {
            return Seen.NOT_ANSWERED;
        }
        List<String> lines = said.text().trim().lines().toList();
        String last = lines.isEmpty() ? "" : lines.getLast().trim();
        return switch (last) {
            case "stopped" -> Seen.STOPPED;
            case "alive" -> Seen.ALIVE;
            case "gone" -> Seen.GONE;
            // "unread", or anything else: the machine did not establish an answer.
            default -> Seen.NOT_ANSWERED;
        };
    }

    /**
     * Checks the machine can run the program, unpacks it there unless it is already, and answers where it is.
     *
     * @param shellRecord the record the machine is reached through (ServerMachines.shellRecord)
     * @throws Refused when the machine cannot be measured (another system or architecture, no flock) or this attempt
     *                 could not start (no answer, a damaged download, a folder it could not write)
     */
    static @NonNull Installed install(@NonNull Row shellRecord) throws Refused {
        HostShell shell = HostShell.forHost(shellRecord);
        String configured = testedFolder(shellRecord);
        // The system first: another one is refused before anything is written there.
        HostShell.Result system = shell.run("s=$(uname -sm) || exit 1; echo \"$s\"; [ \"$s\" = 'Linux x86_64' ]"
            + " || exit 0; mkdir -p " + HostShell.quote(configured + "/" + HOME) + " && cd "
            + HostShell.quote(configured) + " && pwd -P");
        if (!system.ok()) {
            throw new Refused("speed_refused_unanswered", Map.of("reason", system.text().trim()), false);
        }
        List<String> said = system.text().trim().lines().toList();
        if (said.isEmpty() || !said.getFirst().equals("Linux x86_64")) {
            throw new Refused("speed_refused_system", Map.of("system", said.isEmpty() ? "" : said.getFirst()), true);
        }
        if (ServerPrograms.missing(shell, ServerPrograms.FLOCK)) {
            // The machine's lock is what keeps two measurements apart there: without it, it cannot be measured.
            throw new Refused("speed_refused_no_flock", Map.of(), true);
        }
        if (said.size() < 2) {
            throw new Refused("speed_refused_unpack", Map.of("folder", configured, "reason", system.text().trim()),
                false);
        }
        Source source = SOURCE.require();
        String sha256;
        try {
            sha256 = source.sha256();
        } catch (IOException missing) {
            throw new Refused("speed_refused_no_program", Map.of("reason", String.valueOf(missing.getMessage())),
                false);
        }
        String tested = said.get(1);
        String own = sha256.substring(0, 16);
        String folder = tested + "/" + HOME + "/" + own;
        String launcher = folder + LAUNCHER;
        HostShell.Result present = shell.run("[ -x " + HostShell.quote(launcher) + " ] && echo present || echo absent");
        if (!present.ok()) {
            throw new Refused("speed_refused_unanswered", Map.of("reason", present.text().trim()), false);
        }
        if (!present.text().trim().equals("present")) {
            Path copy;
            try {
                copy = source.copy();
            } catch (IOException missing) {
                throw new Refused("speed_refused_no_program", Map.of("reason", String.valueOf(missing.getMessage())),
                    false);
            }
            try {
                unpack(shell, tested, own, copy);
            } finally {
                deleteQuietly(copy);
            }
        }
        // Another build's copy goes once no process runs from it; a copy in use stays until a later measurement.
        shell.run(otherBuildsGo(tested + "/" + HOME, own));
        String former = clearFormerHome(shell, tested);
        if (!former.isEmpty()) {
            Blast.log("SPEED: the measuring program's folder of before its rename to Constateur, in", tested, "-",
                former);
        }
        return new Installed(shell, tested, launcher, sha256);
    }

    /** @return the snippet removing every build's copy in {@code home} but {@code keep} no process runs from */
    private static @NonNull String otherBuildsGo(@NonNull String home, @NonNull String keep) {
        return "for old in " + HostShell.quote(home) + "/*; do name=${old##*/}; [ \"$name\" = "
            + HostShell.quote(keep)
            + " ] && continue; printf '%s\\n' \"$name\" | grep -Eqx '[0-9a-f]{16}' || continue;"
            + " busy=; for e in /proc/[0-9]*/exe; do x=$(readlink \"$e\" 2>/dev/null) || continue; case \"$x\" in"
            + " \"$old\"/*) busy=1;; esac; done; [ -n \"$busy\" ] || rm -rf -- \"$old\"; done";
    }

    /**
     * Takes away the program's folder of before its rename to Constateur ({@link #FORMER_HOME}) by the means another
     * build's copy goes, and only while its lock is free (no measurement runs there): each build's copy no process
     * runs from, an unpack's temporary folder older than any unpack takes, the lock, then the folder itself once
     * nothing else is left in it. Anything of another shape stays, and so does the folder, said by name.
     *
     * @return "gone", "busy" (its lock is held), "kept: " and what stays, or "" when the machine has no such folder
     */
    static @NonNull String clearFormerHome(@NonNull HostShell shell, @NonNull String tested) {
        String former = tested + "/" + FORMER_HOME;
        HostShell.Result said = shell.run("f=" + HostShell.quote(former)
            + "; [ -d \"$f\" ] && [ ! -L \"$f\" ] || exit 0;"
            + " exec 8>>\"$f/" + LOCK + "\" && " + ServerPrograms.FLOCK.command() + " -n 8 || { echo busy; exit 0; }; "
            + otherBuildsGo(former, "") + "; find \"$f\" -maxdepth 1 -name '*.part*' -mmin +"
            + Math.ceilDiv(UNPACK_SECONDS, 60) + " -exec rm -rf -- {} + 2>/dev/null; rm -f -- \"$f/" + LOCK + "\";"
            + " if rmdir -- \"$f\" 2>/dev/null; then echo gone; else echo \"kept: $(ls -A \"$f\" | tr '\\n' ' ')\"; fi",
            ASK_SECONDS);
        return said.ok() ? said.text().trim() : "not answered: " + said.text().trim();
    }

    /**
     * Unpacks a download into {@code <tested>/.constateur/<name>}: into a temporary folder of its own, moved into
     * place by a move that fails rather than nests; when another unpack moved its copy there first, that copy is the
     * same build (its name is the build's checksum) and is kept. A temporary folder is removed only once it is older
     * than {@link #UNPACK_SECONDS}, so another unpack's that may still be in use is never touched.
     *
     * @param name    the folder's name, the first 16 of the download's checksum
     * @param archive the download, streamed to the machine
     * @throws Refused when it could not be unpacked there
     */
    static void unpack(@NonNull HostShell shell, @NonNull String tested, @NonNull String name,
                       @NonNull Path archive) throws Refused {
        String home = HostShell.quote(tested + "/" + HOME);
        String folder = HostShell.quote(tested + "/" + HOME + "/" + name);
        HostShell.Result unpacked = shell.runFeeding("set -e; find " + home + " -maxdepth 1 -name '*.part*' -mmin +"
            + Math.ceilDiv(UNPACK_SECONDS, 60) + " -exec rm -rf -- {} + 2>/dev/null || true;"
            + " t=$(mktemp -d " + folder + ".part.XXXXXX);"
            + " tar -xzf - -C \"$t\"; if mv -T -- \"$t\" " + folder + " 2>/dev/null; then exit 0; fi; rm -rf -- \"$t\";"
            + " [ -x " + folder + LAUNCHER + " ] || { echo 'the unpacked program could not be moved into place';"
            + " exit 1; }", archive, UNPACK_SECONDS);
        if (!unpacked.ok()) {
            throw new Refused("speed_refused_unpack", Map.of("folder", tested, "reason", unpacked.text().trim()),
                false);
        }
    }

    /** @return how the server's machine is named to a person (ServerMachines.nameOf): the runs are the machine's */
    public static @NonNull String nameOf(@NonNull Row server) {
        return ServerMachines.nameOf(ServerMachines.recordsOf(server));
    }

    /** @return the SHA-256 of a file, in lower-case hex */
    public static @NonNull String sha256(@NonNull Path file) throws IOException {
        return DigestAlgorithm.SHA_256.hex(file);
    }

    private static void deleteQuietly(@NonNull Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException kept) {
            // A temporary file the system's own clean-up takes; never the reason a measurement fails.
        }
    }

    /** The download this build carries: its pinned checksum, and a fresh verified copy of its bytes each time. */
    private static final class Shipped implements Source {

        @Override
        public @NonNull String sha256() throws IOException {
            try (InputStream in = SpeedProgram.class.getResourceAsStream(RESOURCE + ".sha256")) {
                if (in == null) {
                    throw new IOException("this build carries no measuring program");
                }
                return new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
            }
        }

        @Override
        public @NonNull Path copy() throws IOException {
            String pinned = this.sha256();
            Path file = Files.createTempFile(Launcher.NAME + "-", ".tar.gz");
            MessageDigest digest = DigestAlgorithm.SHA_256.digest();
            try (InputStream in = SpeedProgram.class.getResourceAsStream(RESOURCE);
                 OutputStream out = new DigestOutputStream(Files.newOutputStream(file), digest)) {
                if (in == null) {
                    throw new IOException("this build carries no measuring program");
                }
                in.transferTo(out);
            } catch (IOException failed) {
                deleteQuietly(file);
                throw failed;
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(pinned)) {
                deleteQuietly(file);
                throw new IOException("the measuring program this build carries is not the one its build pinned");
            }
            return file;
        }
    }

    /** @return the program's process id said on its first line, or null for another line */
    static @Nullable Long pidOf(@NonNull String line) {
        if (!line.startsWith("pid ")) {
            return null;
        }
        try {
            return Long.parseLong(line.substring(4).trim());
        } catch (NumberFormatException unreadable) {
            return null;
        }
    }
}
