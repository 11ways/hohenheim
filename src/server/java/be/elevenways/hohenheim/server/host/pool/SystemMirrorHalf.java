package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.SystemMirror;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A second half given to the server's own system mirror (SystemMirror): a drive added where the mirror has one half
 * only, or put in the place of a half that failed. The drive is judged for erasing by the rule a pool of one drive
 * erases by ({@link SingleDrivePoolType#erasure}); the act is the helper's system-mirror arm; the rebuild is followed
 * until both halves are in step.
 *
 * AIDEV-NOTE: the helper's arm checks everything again before it writes and says each step before it writes it, so a
 * refusal names the step it stopped in: before "erase" nothing was touched; after it the server still runs on its
 * healthy half, whose arrays the arm never writes but to add a member. The rebuild is the kernel's: a run stopped
 * while it rebuilds leaves it rebuilding, and the server's read follows it on every sweep.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemMirrorHalf {

    /** server_pool_set's action that gives the system mirror its second half. */
    public static final String ACTION = "mirror";

    /** The run's stage of the helper's act: erased, cut, added, its boot entry made. */
    public static final String HALF_STAGE = "mirror_half";

    /** The run's stage of the rebuild, followed until both halves are in step. */
    public static final String REBUILD_STAGE = "mirror_rebuild";

    /** What the helper's arm prints before each step that writes. */
    public static final String STEP = "step ";

    /** How often the rebuild is read while it is followed. */
    static final Duration READ_EVERY = Duration.ofSeconds(30);

    /**
     * A second half asked for.
     *
     * @param with      the new half's drive, by serial
     * @param confirmed the drives named to be erased, by serial
     * @param reading   the reading of the drive its preview named, null for none
     * @param failing   the drives SMART says are failing, named to be taken all the same
     */
    public record Request(@NonNull String with, @NonNull List<String> confirmed, @Nullable String reading,
                          @NonNull List<String> failing) {
    }

    /**
     * A request judged against what the server runs from now.
     *
     * @param refusals every reason it is refused, in words
     * @param layout   what the server runs from, as read now; null when it could not be read
     * @param erasure  the new drive judged for erasing; null when the layout refused before it was asked
     */
    record Judged(@NonNull List<Microcopy> refusals, SystemMirror.@Nullable Layout layout,
                  SingleDrivePoolType.@Nullable Erasure erasure) {
    }

    private final Duration every;

    /** The act as the server's tool runs it, the rebuild read every {@link #READ_EVERY}. */
    public SystemMirrorHalf() {
        this(READ_EVERY);
    }

    /** @param every how often the rebuild is read while it is followed */
    public SystemMirrorHalf(@NonNull Duration every) {
        this.every = every;
    }

    /** @return what the server's system mirror is read as through {@code shell} now, null when it could not be */
    static SystemMirror.@Nullable Layout readNow(@NonNull Row server, @NonNull HostShell shell, boolean keep) {
        HostShell.Result read = shell.run(SystemMirror.lines(), 30);
        SystemMirror.Layout layout = read.ok() ? SystemMirror.parse(read.text()) : null;
        if (layout != null && keep) {
            Row fresh = Objects.requireNonNull(Models.get(HostModel.class).findById(server.get(HostModel.ID)));
            SystemMirror.record(fresh, read.text(), Now.instant());
            Models.get(HostModel.class).save(fresh);
        }
        return layout;
    }

    /** @return the request judged: the mirror's shape and state, the helper, and the new drive's erasing */
    @NonNull Judged judge(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell, boolean making) {
        List<Microcopy> refusals = new ArrayList<>();
        SystemMirror.Layout layout = readNow(server, shell, true);
        String name = DiskPools.nameOf(server);
        if (layout == null) {
            refusals.add(DiskPools.words("mirror_refused_unread").withArg("server", name));
            return new Judged(refusals, null, null);
        }
        switch (layout.shape()) {
            case PLAIN -> refusals.add(DiskPools.words("mirror_refused_plain").withArg("server", name));
            case UNKNOWN -> refusals.add(DiskPools.words("mirror_refused_unknown").withArg("server", name)
                .withArg("why", Objects.requireNonNull(layout.why())));
            case MIRROR -> {
                switch (layout.state()) {
                    case IN_STEP -> refusals.add(DiskPools.words("mirror_refused_whole").withArg("server", name));
                    case REBUILDING -> refusals.add(DiskPools.words("mirror_refused_rebuilding")
                        .withArg("server", name));
                    case ONE_HALF, HALF_FAILED -> {
                    }
                }
            }
        }
        SystemMirror.Disk healthy = layout.healthy();
        if (layout.shape() == SystemMirror.Shape.MIRROR && (healthy == null || healthy.serial() == null)) {
            refusals.add(DiskPools.words("mirror_refused_no_healthy").withArg("server", name));
        }
        if (!refusals.isEmpty()) {
            return new Judged(refusals, layout, null);
        }
        Microcopy older = PrivilegedHelperCheck.verbRefusal(server, PrivilegedHelper.Verb.SYSTEM_MIRROR);
        if (older != null) {
            refusals.add(older);
        }
        String serial = request.with();
        SingleDrivePoolType.Erasure erasure = SingleDrivePoolType.erasure(server, serial, DiskPools.PROBE,
            request.confirmed().contains(serial), request.reading(), making, request.failing().contains(serial),
            shell);
        refusals.addAll(erasure.refusals());
        SingleDrivePoolType.Reading reading = erasure.reading();
        long needed = Objects.requireNonNull(healthy).neededBytes();
        if (reading != null && reading.bytes() < needed) {
            refusals.add(DiskPools.words("mirror_refused_small").withArg("serial", serial)
                .withArg("size", reading.bytes()).withArg("needed", needed)
                .withArg("healthy", Objects.toString(healthy.serial(), healthy.name())));
        }
        return new Judged(refusals, layout, erasure);
    }

    /** @return what giving the mirror its half would do, or every reason it is refused; nothing is touched */
    public @NonNull Microcopy preview(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell) {
        DiskPools.refreshDrives(server, shell);
        List<ServerProgram> lacking = DiskPools.missingPrograms(ProgramUses.SYSTEM_MIRROR, shell);
        ServerProgram missing = SingleDrivePoolType.uninstallable(lacking);
        Judged judged = missing != null ? null : this.judge(server, request, shell, false);
        if (judged == null || !judged.refusals().isEmpty()) {
            return DiskPools.words("mirror_preview_refused").withArg("server", DiskPools.nameOf(server))
                .withArg("refusals", judged == null ? DiskPools.programWords(server, Objects.requireNonNull(missing))
                    : DiskPools.sentences(judged.refusals()));
        }
        SystemMirror.Layout layout = Objects.requireNonNull(judged.layout());
        SingleDrivePoolType.Reading reading = Objects.requireNonNull(Objects.requireNonNull(judged.erasure())
            .reading());
        SystemMirror.Disk failed = layout.failed();
        Microcopy words = failed != null ? DiskPools.words("mirror_preview_replace")
            .withArg("failed", Objects.toString(failed.serial(), failed.name()))
            : DiskPools.words("mirror_preview_add");
        return words.withArg("server", DiskPools.nameOf(server)).withArg("serial", reading.serial())
            .withArg("size", reading.bytes()).withArg("holds", SingleDrivePoolType.holdsWords(reading))
            .withArg("healthy", Objects.toString(Objects.requireNonNull(layout.healthy()).serial(), "-"))
            .withArg("bytes", layout.arrays().stream().mapToLong(SystemMirror.Array::sectors).sum() * 512)
            .withArg("more", SingleDrivePoolType.erasingNotes(server, lacking, null, reading,
                request.failing().contains(reading.serial()), "mirror_erases"));
    }

    /**
     * Gives the server's mirror its second half: judged again, the helper's arm run, the rebuild followed until both
     * halves are in step (or the run is stopped, which leaves the kernel rebuilding).
     *
     * @return what was done, in words
     * @throws Violations every reason it is refused, nothing touched; or the step the helper stopped in, the server
     *                    still running on its healthy half
     */
    public @NonNull Microcopy give(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell,
                                   DiskPools.@NonNull Progress progress) {
        DiskPools.programsFirst(server, ProgramUses.SYSTEM_MIRROR, shell);
        DiskPools.refreshDrives(server, shell);
        Judged judged = this.judge(server, request, shell, true);
        if (!judged.refusals().isEmpty()) {
            throw Violations.ofForm(DiskPools.sentences(judged.refusals()));
        }
        String name = DiskPools.nameOf(server);
        SystemMirror.Disk healthy = Objects.requireNonNull(Objects.requireNonNull(judged.layout()).healthy());
        String healthySerial = Objects.requireNonNull(healthy.serial(), "the healthy half has no serial");
        HostShell.Result said = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.SYSTEM_MIRROR,
            request.with(), healthySerial), 600);
        DiskPools.refreshDrives(server, shell);
        readNow(server, shell, true);
        if (!said.ok()) {
            String step = null;
            for (String line : said.text().split("\n")) {
                if (line.startsWith(STEP)) {
                    step = line.substring(STEP.length()).trim();
                }
            }
            throw Violations.ofForm(step == null ? DiskPools.words("mirror_failed_checks").withArg("server", name)
                .withArg("detail", Microcopy.literal(PrivilegedHelper.saidBy(said.text())))
                : DiskPools.words("mirror_failed_step").withArg("server", name).withArg("step", step)
                    .withArg("healthy", healthySerial)
                    .withArg("detail", Microcopy.literal(PrivilegedHelper.saidBy(said.text()))));
        }
        progress.stepDone(HALF_STAGE, DiskPools.words("mirror_half_done").withArg("serial", request.with())
            .withArg("healthy", healthySerial));
        while (true) {
            SystemMirror.Layout now = readNow(server, shell, true);
            if (now != null && now.shape() == SystemMirror.Shape.MIRROR) {
                switch (now.state()) {
                    case IN_STEP -> {
                        Microcopy done = DiskPools.words("mirror_done").withArg("server", name)
                            .withArg("healthy", healthySerial).withArg("serial", request.with());
                        progress.stepDone(REBUILD_STAGE, done);
                        return done;
                    }
                    case HALF_FAILED -> throw Violations.ofForm(DiskPools.words("mirror_rebuild_lost")
                        .withArg("server", name).withArg("serial", request.with()));
                    // Right after the add md may not have started the recovery yet: one half only is lost only
                    // where an array no longer lists the new half.
                    case ONE_HALF -> {
                        if (!holds(now, request.with())) {
                            throw Violations.ofForm(DiskPools.words("mirror_rebuild_lost").withArg("server", name)
                                .withArg("serial", request.with()));
                        }
                    }
                    case REBUILDING -> {
                    }
                }
            }
            if (progress.stopRequested()) {
                return DiskPools.words("mirror_left_rebuilding").withArg("server", name)
                    .withArg("serial", request.with());
            }
            try {
                Pace.sleep(this.every, progress::stopRequested);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return DiskPools.words("mirror_left_rebuilding").withArg("server", name)
                    .withArg("serial", request.with());
            }
        }
    }

    /** @return whether every array of the mirror lists a member on the drive with that serial */
    static boolean holds(SystemMirror.@NonNull Layout layout, @NonNull String serial) {
        for (SystemMirror.Array array : layout.arrays()) {
            if (array.members().stream().noneMatch(member -> {
                SystemMirror.Disk disk = layout.disks().get(member.disk());
                return disk != null && serial.equals(disk.serial());
            })) {
                return false;
            }
        }
        return !layout.arrays().isEmpty();
    }
}
