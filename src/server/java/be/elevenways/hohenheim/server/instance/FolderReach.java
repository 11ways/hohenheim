package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.runtime.HostProcesses;
import be.elevenways.hohenheim.server.runtime.ProgramIdentitySupport;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Whether each app given a shared folder with writes changes all of it through the folder's groups, read from its
 * RUNNING program (brief G1): what the folder's read says per app, and what holds a Repair access that closes to
 * everyone else while an app would lose write by it.
 *
 * AIDEV-NOTE: an app is given the folder's groups as extra groups of its workload's first process (Docker GroupAdd,
 * SharedFolders.writerGroupsOf), and an image that starts as root and switches to its own user drops them (every
 * linuxserver.io image: s6's setuidgid; measured on Gobelijn 2026-12-16: Sonarr 8004:8003 with 1000 8003, Jellyfin
 * 8001:100 with 44 100 990). So the program itself is read (HostProcesses), and the folder is made to need only ONE
 * of its groups: a repair has every entry of a folder of several groups name them all (the helper's access_walk,
 * helper 57), which a pool's join hands on only when mounted with posix_acl (VolumeOperations#takesGroupsByName).
 * No image list and nothing an operator sets on the app: a program in none of the groups has every entry name its user
 * (FolderNames), and an app that does not run, or whose program cannot be read, holds a closing repair.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FolderReach {

    private FolderReach() {
    }

    /** How far an app's running program reaches a folder through its groups, worst first. */
    public enum Verdict {
        /** A program of it holds none of the folder's groups. */
        NONE("sf_reach_none", true),
        /** Who its programs run as could not be read. */
        UNREAD("sf_reach_unread", true),
        /** It does not run, so its programs cannot be read. */
        STOPPED("sf_reach_stopped", true),
        /** Its programs hold some of the folder's groups, and its entries or the join do not name the rest yet. */
        PART("sf_reach_part", true),
        /** Its programs hold some of the folder's groups, and every entry names them all. */
        NAMED("sf_reach_named", false),
        /** Its programs hold every group of the folder. */
        ALL("sf_reach_all", false);

        private final String key;
        private final boolean holdsClosing;

        Verdict(@NonNull String key, boolean holdsClosing) {
            this.key = key;
            this.holdsClosing = holdsClosing;
        }

        /** @return whether a repair closing to everyone else is held while an app stands so */
        public boolean holdsClosing() {
            return this.holdsClosing;
        }
    }

    /**
     * One app's reach of the folder.
     *
     * @param appId    the app's number
     * @param app      the app's code
     * @param nameless whether its own program holds none of the folder's groups, so an entry must name its user; never
     *                 for a program of root's, whose rights are its capabilities'
     * @param verdict  the worst of its programs'
     * @param program  its own program ({@link #reach}), null when none was read
     * @param held     the folder's groups the program that verdict is of holds
     * @param reason   why its programs could not be read, null when they were
     * @param other    another of its processes that stands worse than its own program, that verdict's; null for none
     * @param started  whether {@code other} is a process its own program started (that program is its first process)
     */
    public record Reach(int appId, @NonNull String app, boolean nameless, @NonNull Verdict verdict,
                        HostProcesses.@Nullable Program program, @NonNull Set<Integer> held,
                        @Nullable Microcopy reason,
                        HostProcesses.@Nullable Program other, boolean started) {

        /** The reach of an app none of whose programs was read. */
        private Reach(int appId, @NonNull String app, @NonNull Verdict verdict, @Nullable Microcopy reason) {
            this(appId, app, false, verdict, null, Set.of(), reason, null, false);
        }
    }

    /** @return the folder's groups: its own and a pool's inner groups, empty for a folder whose files take none */
    public static @NonNull Set<Integer> groupsOf(@NonNull Row folder) {
        Set<Integer> groups = new TreeSet<>();
        Integer own = folder.get(SharedFolderModel.GROUP_ID);
        if (own == null || RemoteFolders.isRemote(folder)) {
            return groups;
        }
        groups.add(own);
        groups.addAll(JoinedPoolType.innerGroupsOf(folder));
        return groups;
    }

    /**
     * @return whether a group an entry names reaches a program through the folder's area now: always on a plain
     *         filesystem, on a pool's join only once it was mounted with posix_acl; null where not read
     */
    public static @Nullable Boolean takesGroupsByName(@NonNull Row folder) {
        Row server = SharedFolders.serverOf(folder);
        if (server == null || RemoteFolders.isRemote(folder)) {
            return null;
        }
        try {
            return takesGroupsByName(server, SharedFolders.areaOf(folder, server));
        } catch (RuntimeException unread) {
            return null;
        }
    }

    /** @return {@link #takesGroupsByName(Row)} of a folder on this server's area, read with no record */
    public static @Nullable Boolean takesGroupsByName(@NonNull Row server, StorageAreas.@NonNull Area area) {
        try {
            return StorageAreas.operations(server, area).takesGroupsByName(area.root());
        } catch (RuntimeException unread) {
            return null;
        }
    }

    /**
     * Reads the program of every app given the folder with writes, in the order the uses were made.
     *
     * @param names whom every entry names, where the area hands those names on: a program among them reaches all of it
     */
    public static @NonNull List<Reach> of(@NonNull Row folder, @NonNull FolderNames names) {
        return of(List.of(folder), each -> names).getOrDefault((Integer) folder.get(SharedFolderModel.ID), List.of());
    }

    /**
     * {@link #of(Row, FolderNames)} of several folders in the same few statements however many there are; only an app
     * whose workload runs is resolved and read on its server, and {@code named} is asked of a folder only where a
     * program holds not all of its groups.
     *
     * @return per folder id with a writer, its writers' reaches
     */
    public static @NonNull Map<Integer, List<Reach>> of(@NonNull Collection<Row> folders,
                                                        @NonNull Function<Row, FolderNames> named) {
        Map<Integer, Row> byId = new LinkedHashMap<>();
        for (Row folder : folders) {
            if (!groupsOf(folder).isEmpty()) {
                byId.put(folder.get(SharedFolderModel.ID), folder);
            }
        }
        if (byId.isEmpty()) {
            return Map.of();
        }
        List<Row> uses = new ArrayList<>();
        Set<Integer> appIds = new LinkedHashSet<>();
        for (Row use : Models.get(SharedFolderUseModel.class).find()
                .where(SharedFolderUseModel.FOLDER_ID.in(List.copyOf(byId.keySet()))).all()) {
            if (Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))
                    && use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                uses.add(use);
                appIds.add(use.get(SharedFolderUseModel.INSTANCE_ID));
            }
        }
        if (uses.isEmpty()) {
            return Map.of();
        }
        uses.sort(Comparator.comparingInt(use -> use.get(SharedFolderUseModel.ID)));
        List<Row> apps = Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(appIds))).all();
        List<String> codes = OwnedInstances.codesOf(OwnedInstances.knownAsAll(apps));
        Map<Integer, Row> runtimes = ApplicationReleases.runtimeRows(apps);
        Map<Integer, String> codeOf = new LinkedHashMap<>();
        Map<Integer, Row> appOf = new LinkedHashMap<>();
        for (int index = 0; index < apps.size(); index++) {
            Row app = apps.get(index);
            appOf.put(app.get(InstanceModel.ID), app);
            codeOf.put(app.get(InstanceModel.ID), codes.get(index) != null ? codes.get(index)
                : InstanceModel.nameOf(app));
        }
        Map<Integer, FolderNames> namedOf = new LinkedHashMap<>();
        Map<Integer, List<Reach>> reaches = new LinkedHashMap<>();
        for (Row use : uses) {
            Row folder = byId.get((Integer) use.get(SharedFolderUseModel.FOLDER_ID));
            Integer appId = use.get(SharedFolderUseModel.INSTANCE_ID);
            Row app = appOf.get(appId);
            if (folder == null || app == null) {
                continue;
            }
            Row runtime = runtimes.getOrDefault(appId, app);
            InstanceStatus status = InstanceStatus.forToken(runtime.get(InstanceModel.STATUS));
            // An application with nothing serving, or a workload its record holds stopped, has no program to read.
            Reach reach = status == null || !status.stoppable()
                ? new Reach(appId, codeOf.get(appId), Verdict.STOPPED, null)
                : reach(appId, codeOf.get(appId), runtime.get(InstanceModel.ID), groupsOf(folder), () -> namedOf
                    .computeIfAbsent((Integer) folder.get(SharedFolderModel.ID), id -> named.apply(folder)));
            reaches.computeIfAbsent(folder.get(SharedFolderModel.ID), id -> new ArrayList<>()).add(reach);
        }
        return reaches;
    }

    /** @return the reaches that hold a repair closing to everyone else, less the apps named to close despite */
    public static @NonNull List<Reach> holding(@NonNull List<Reach> reaches, @NonNull Collection<String> despite) {
        Set<String> named = despite.stream().map(code -> code.trim().toUpperCase(Locale.ROOT))
            .collect(Collectors.toSet());
        return reaches.stream().filter(reach -> reach.verdict().holdsClosing()
            && !named.contains(reach.app().toUpperCase(Locale.ROOT))).toList();
    }

    /** @return what the read says of one app's reach */
    public static @NonNull Microcopy words(@NonNull Reach reach, @NonNull Set<Integer> groups,
                                           @Nullable Boolean takesGroupsByName) {
        Microcopy said = HohenheimMicrocopy.SHARED_FOLDER.of(reach.verdict() == Verdict.NAMED && reach.held().isEmpty()
            ? "sf_reach_named_user" : reach.verdict().key).withArg("app", reach.app())
            .withArg("groups", list(groups)).withArg("held", list(reach.held()));
        HostProcesses.Program program = reach.program();
        if (program != null) {
            Microcopy who = who(program);
            HostProcesses.Program other = reach.other();
            said = said.withArg("who", other == null ? who : HohenheimMicrocopy.SHARED_FOLDER
                .of(reach.started() ? "sf_reach_who_started" : "sf_reach_who_other").withArg("own", who)
                .withArg("other", who(other)));
        }
        if (reach.verdict() == Verdict.UNREAD) {
            said = said.withArg("reason", Objects.requireNonNull(reach.reason()));
        }
        if (reach.verdict() == Verdict.PART) {
            said = said.withArg("why", HohenheimMicrocopy.SHARED_FOLDER.of(Boolean.FALSE.equals(takesGroupsByName)
                ? "sf_reach_why_join" : takesGroupsByName == null ? "sf_reach_why_unknown" : "sf_reach_why_walk"));
        }
        return said;
    }

    /** @return who one program runs as: its name, user, group and other groups */
    private static @NonNull Microcopy who(HostProcesses.@NonNull Program program) {
        return HohenheimMicrocopy.SHARED_FOLDER.of("sf_reach_who").withArg("name", program.name())
            .withArg("uid", String.valueOf(program.uid())).withArg("gid", String.valueOf(program.gid()))
            .withArg("also", program.groups().isEmpty() ? "-" : list(program.groups()));
    }

    /** @return the words of a closing repair held by these apps: why, then each one's reach */
    public static @NonNull Microcopy heldWords(@NonNull String key, @NonNull List<Reach> holding,
                                               @NonNull Set<Integer> groups, @Nullable Boolean takesGroupsByName) {
        List<Microcopy> said = new ArrayList<>();
        said.add(HohenheimMicrocopy.SHARED_FOLDER.of(key).withArg("apps",
            holding.stream().map(Reach::app).collect(Collectors.joining(", "))));
        holding.forEach(reach -> said.add(words(reach, groups, takesGroupsByName)));
        return Microcopy.sentences(said);
    }

    /**
     * The reach of one app whose workload is the runtime row {@code runtimeId}: the worst verdict of its processes,
     * said of its own program, and of another process only where that one stands worse.
     *
     * AIDEV-NOTE: its own program is the first process of the tree not run as root, else its first process: an image
     * that starts as root hands the app to its own user (s6, gosu), and a program the app starts itself (Ampcove's
     * ffmpeg, 2026-12-16) is no more the app than its first process is. The tree is read breadth first, so the first
     * of them is the shallowest; until 2026-12-17 the LAST of a verdict was said, which named the helper. A starter at
     * the top (an init started only to start the app, Ampcove's tini as its own user) is no process of it at all
     * (HostProcesses.beyondStarters): until LE6 it was named as Ampcove's program.
     */
    private static @NonNull Reach reach(int appId, @NonNull String app, int runtimeId, @NonNull Set<Integer> groups,
                                        @NonNull Supplier<FolderNames> named) {
        List<HostProcesses.Program> programs;
        try {
            InstanceService.Resolved resolved = new InstanceService().resolve(runtimeId);
            if (!(resolved.runtime() instanceof ProgramIdentitySupport support)) {
                return new Reach(appId, app, Verdict.UNREAD, HohenheimMicrocopy.SHARED_FOLDER
                    .of("sf_reach_unread_computer"));
            }
            programs = support.programs(resolved.spec());
        } catch (IOException | RuntimeException unread) {
            return new Reach(appId, app, Verdict.UNREAD, Microcopy.literal(Objects.toString(
                unread.getMessage(), unread.getClass().getSimpleName())));
        }
        if (programs == null || programs.isEmpty()) {
            return new Reach(appId, app, Verdict.STOPPED, null);
        }
        programs = HostProcesses.beyondStarters(programs);
        HostProcesses.Program own = programs.stream().filter(program -> program.uid() != 0).findFirst()
            .orElse(programs.getFirst());
        Set<Integer> ownHeld = held(own, groups);
        Verdict ownVerdict = verdict(own, ownHeld, groups, named);
        HostProcesses.Program worst = null;
        Set<Integer> worstHeld = Set.of();
        Verdict worstVerdict = ownVerdict;
        for (HostProcesses.Program program : programs) {
            Set<Integer> held = held(program, groups);
            Verdict verdict = verdict(program, held, groups, named);
            if (verdict.ordinal() < worstVerdict.ordinal()) {
                worst = program;
                worstHeld = held;
                worstVerdict = verdict;
            }
        }
        boolean nameless = ownHeld.isEmpty() && own.uid() != 0;
        return worst == null ? new Reach(appId, app, nameless, ownVerdict, own, ownHeld, null, null, false)
            : new Reach(appId, app, nameless, worstVerdict, own, worstHeld, null, worst, own == programs.getFirst());
    }

    /** @return the folder's groups one program holds */
    private static @NonNull Set<Integer> held(HostProcesses.@NonNull Program program, @NonNull Set<Integer> groups) {
        Set<Integer> held = new TreeSet<>();
        for (long group : program.allGroups()) {
            if (group <= Integer.MAX_VALUE && groups.contains((int) group)) {
                held.add((int) group);
            }
        }
        return held;
    }

    /** @return how far a program holding {@code held} of the folder's groups reaches it */
    private static @NonNull Verdict verdict(HostProcesses.@NonNull Program program, @NonNull Set<Integer> held,
                                            @NonNull Set<Integer> groups, @NonNull Supplier<FolderNames> named) {
        if (held.size() == groups.size()) {
            return Verdict.ALL;
        }
        FolderNames names = named.get();
        return names.users().contains(program.uid()) || !held.isEmpty() && names.groups().containsAll(groups)
            ? Verdict.NAMED : held.isEmpty() ? Verdict.NONE : Verdict.PART;
    }

    /** @return numbers as the words list them, "8002, 8003" */
    private static @NonNull String list(@NonNull Collection<? extends Number> numbers) {
        return numbers.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }
}
