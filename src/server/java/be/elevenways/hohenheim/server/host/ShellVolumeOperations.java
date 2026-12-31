package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.CountingOutputStream;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What every implemented backend does alike over a host shell: owning, archiving and restoring a volume's folder,
 * measuring its filesystem, and running a privileged step through the helper; a member supplies what its filesystem
 * does differently (create, quota, usage, snapshots, destroy).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
abstract sealed class ShellVolumeOperations implements VolumeOperations
        permits BtrfsVolumeOperations, ZfsVolumeOperations, XfsVolumeOperations, JoinedVolumeOperations {

    protected final HostShell shell;

    /**
     * {@link #ELEVATE} and a space on a shell that is not root, nothing on one that is: the prefix of every legacy
     * command, which {@link #privileged} defines.
     */
    protected final String sudo;

    /**
     * The shell function a legacy command of a shell that is not root runs through: sudo where sudo grants that
     * program without a password, else the shell's own user.
     *
     * AIDEV-NOTE: a server with no helper and no sudo grant (a developer's machine, whose data folder its own user
     * owns) refused every volume with "sudo: a password is required", though btrfs lets the owner of a folder make,
     * copy read-only and delete subvolumes in it (measured on archdev 2026-12-16, a user_subvol_rm_allowed mount): run
     * as itself, such a command does what the kernel lets that user do and fails in the kernel's words otherwise (a
     * size limit, a quota read). A grant sudo holds runs the command as before; only a command sudo itself refused
     * (its own words, read in the C locale: a password asked, not allowed, no sudo at all) runs as the user, so nothing
     * runs twice. {@code sudo -n -l} cannot tell: it answers yes for a grant that asks a password (archdev's wheel).
     */
    static final String ELEVATE = "hohenheim_elevate";

    /** {@link #ELEVATE} as the shell defines it, ahead of the legacy commands that call it. */
    private static final String ELEVATE_DEFINITION = ELEVATE + "() { { hohenheim_e=$(LC_ALL=C sudo -n \"$@\" 2>&1"
        + " >&3); } 3>&1; hohenheim_s=$?; if [ \"$hohenheim_s\" -eq 0 ]; then [ -z \"$hohenheim_e\" ]"
        + " || printf '%s\\n' \"$hohenheim_e\" >&2; return 0; fi; case \"$hohenheim_e\" in"
        + " 'sudo: a password is required'*|*'may not run sudo'*|*'is not allowed to execute'*|*'sudo: not found'*"
        + "|*'sudo: command not found'*) \"$@\" ;; *) printf '%s\\n' \"$hohenheim_e\" >&2;"
        + " return \"$hohenheim_s\" ;; esac; }; ";

    private final VolumeBackend kind;

    /** The lowest helper version every verb of these operations asks, beside the verb's own. */
    private final int helperMinimum;

    protected ShellVolumeOperations(@NonNull VolumeBackend kind, @NonNull HostShell shell, int helperMinimum) {
        this.kind = kind;
        this.shell = shell;
        this.sudo = shell.elevated() ? "" : ELEVATE + " ";
        this.helperMinimum = helperMinimum;
    }

    /** @return the kind these operations drive, named in their failures */
    protected final @NonNull VolumeBackend backend() {
        return this.kind;
    }

    @Override
    public void own(@NonNull String hostPath, int uid) {
        String quoted = HostShell.quote(hostPath);
        // The directory itself, and its mode: 0700 so the number that owns it is the only
        // identity that can read it. Nothing else on the host answers to that number.
        run(privileged(PrivilegedHelper.Verb.VOLUME_OWN,
            this.sudo + "chown " + uid + ":" + uid + " " + quoted + " && " + this.sudo + "chmod 0700 " + quoted,
            hostPath, String.valueOf(uid)),
            "volume_own_failed", hostPath);
    }

    /** A root controller runs the commands itself; any other asks the helper, which alone judges the numbers. */
    @Override
    public void ownAs(@NonNull String hostPath, int uid, int gid) {
        String quoted = HostShell.quote(hostPath);
        String script = this.shell.elevated()
            ? "chown " + uid + ":" + gid + " " + quoted + " && chmod 0770 " + quoted
            : PrivilegedHelper.throughHelper(this.shell,
                Math.max(this.helperMinimum, PrivilegedHelper.DECLARED_OWNER_SINCE), PrivilegedHelper.Verb.VOLUME_OWN,
                hostPath, String.valueOf(uid), String.valueOf(gid));
        run(script, "volume_own_failed", hostPath);
    }

    /** Through the helper alone, as {@link #share}; it walks the whole folder, so it is given a payload's time. */
    @Override
    public void renumber(@NonNull String hostPath, int uid) {
        run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_RENUMBER, hostPath,
            String.valueOf(uid)), "volume_own_failed", hostPath, HostShell.PAYLOAD_TIMEOUT_SECONDS);
    }

    /**
     * AIDEV-NOTE: through the helper alone, a root controller too, as a pool's verbs are: its arm is the one place
     * that refuses a path other than {@code <area>/shared/<name>}, a symlink, a group outside the window or one the
     * machine names, and that lets unprivileged guests map the group. A root-shell copy of its commands checked none of
     * that (review of 2026-12-06), so there is none; a server without the helper is refused in words.
     */
    @Override
    public void share(@NonNull String hostPath, int group) {
        run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_SHARE, hostPath,
            String.valueOf(group)), "shared_folder_share_failed", hostPath);
    }

    /** Through the helper alone, as {@link #share}: its ledger is the machine's, not this controller's. */
    @Override
    public int claimGroup(@NonNull String hostPath, @Nullable Integer own) {
        String script = own == null
            ? PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_GROUP, hostPath, "claim")
            : PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_GROUP, hostPath, "claim",
                String.valueOf(own));
        String answer = run(script, "shared_folder_group_failed", hostPath).text().trim();
        String last = answer.substring(answer.lastIndexOf('\n') + 1).trim();
        if (!last.matches("[1-9]\\d{0,4}")) {
            throw failure("shared_folder_group_failed", hostPath, answer);
        }
        return Integer.parseInt(last);
    }

    /** Through the helper alone, as {@link #share}: only its arm may write the machine's subordinate groups. */
    @Override
    public void mapGroup(@NonNull String hostPath) {
        run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_GROUP, hostPath, "map"),
            "shared_folder_group_failed", hostPath);
    }

    /** Through the helper alone, as {@link #mapGroup}, since {@link PrivilegedHelper#INNER_GROUPS_SINCE}. */
    @Override
    public void mapInnerGroup(@NonNull String hostPath, int group) {
        run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.INNER_GROUPS_SINCE,
            PrivilegedHelper.Verb.VOLUME_GROUP, hostPath, "map", String.valueOf(group)),
            "shared_folder_group_failed", hostPath);
    }

    /**
     * AIDEV-NOTE: asked of helper {@link PrivilegedHelper#GROUP_RELEASE_SINCE} or later only; an older one is refused
     * in its too-old words before it runs anything, so its ledger line stays for the settling to give back once the
     * helper is level (SharedFolders.settleLedgers).
     */
    @Override
    public void releaseGroup(@NonNull String hostPath) {
        run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.GROUP_RELEASE_SINCE,
            PrivilegedHelper.Verb.VOLUME_GROUP, hostPath, "release"), "shared_folder_group_failed", hostPath);
    }

    /** Through the helper alone, as {@link #share}; a line the helper prints in any other shape is no line. */
    @Override
    public @NonNull Map<String, Integer> sharedGroups() {
        Map<String, Integer> groups = new LinkedHashMap<>();
        String answer = run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_GROUP, "list"),
            "shared_folder_group_failed", "list").text();
        for (String line : answer.split("\n")) {
            int space = line.indexOf(' ');
            if (space > 0 && line.substring(0, space).matches("[1-9]\\d{0,4}") && line.startsWith("/", space + 1)) {
                groups.put(line.substring(space + 1).trim(), Integer.parseInt(line.substring(0, space)));
            }
        }
        return groups;
    }

    /** Through the helper alone, as {@link #share}: its arm is what holds a verb to the folder's groups. */
    @Override
    public @NonNull InstanceFileSupport folderFiles() {
        return new FolderFileTree(this.shell, this.helperMinimum);
    }

    /**
     * Through the helper alone, as {@link #share}: its arm decides the groups by the folder's own kind (files_groups),
     * walks a pool's drives under their own mounts and follows no link. Given the call's seconds and a minute more. A
     * walk that closes asks a helper that names every group of the folder first
     * ({@link PrivilegedHelper#NAMES_EVERY_GROUP_SINCE}): an older one would take write from a program holding one.
     */
    @Override
    public @NonNull AccessWalk walkAccess(@NonNull String hostPath, boolean repair, boolean close,
                                          @Nullable String top, @Nullable String cursor, int mostEntries,
                                          int mostSeconds, @Nullable Instant since,
                                          AccessWalk.@NonNull Users users) {
        String tail = since == null ? null : String.valueOf(since.getEpochSecond());
        String mode = (repair ? "repair" : "preview") + (close ? "-close" : "");
        Stream<String> walk = Stream.of(hostPath, mode, top == null ? "-" : top, cursor == null ? "-" : cursor,
            String.valueOf(mostEntries), String.valueOf(mostSeconds));
        String[] args = Stream.concat(walk, users.isNone() ? Stream.ofNullable(tail) : Stream.of(
            tail == null ? "-" : tail, listed(users.named()), listed(users.leaving()))).toArray(String[]::new);
        int helper = since == null ? PrivilegedHelper.Verb.VOLUME_REPAIR.since()
            : Math.max(this.helperMinimum, PrivilegedHelper.KEEP_ACCESS_SINCE);
        if (close) {
            helper = Math.max(helper, Math.max(PrivilegedHelper.CLOSE_OTHERS_SINCE,
                PrivilegedHelper.NAMES_EVERY_GROUP_SINCE));
        }
        if (!users.isNone()) {
            helper = Math.max(helper, PrivilegedHelper.NAMES_USERS_SINCE);
        }
        return AccessWalk.parse(this.shell.run(PrivilegedHelper.throughHelper(this.shell, helper,
            PrivilegedHelper.Verb.VOLUME_REPAIR, args), mostSeconds + 60L));
    }

    /** @return numbers as the helper takes them, "-" for none */
    private static @NonNull String listed(@NonNull Set<Long> numbers) {
        return numbers.isEmpty() ? "-" : numbers.stream().sorted().map(String::valueOf)
            .collect(Collectors.joining(","));
    }

    @Override
    public @NonNull AccessReach reachAccess(@NonNull String hostPath, @NonNull List<AccessReach.Who> programs,
                                            @Nullable Instant before) {
        String[] args = Stream.concat(Stream.of(hostPath, before == null ? "-"
            : String.valueOf(before.getEpochSecond())), programs.stream().map(AccessReach.Who::argument))
            .toArray(String[]::new);
        return AccessReach.parse(this.shell.run(PrivilegedHelper.throughHelper(this.shell,
            PrivilegedHelper.Verb.VOLUME_REACH.since(), PrivilegedHelper.Verb.VOLUME_REACH, args), 120L));
    }

    @Override
    public long archive(@NonNull String snapshotPath, @NonNull OutputStream sink, long maxBytes) {
        CountingOutputStream counted = new CountingOutputStream(sink);
        HostShell.Result result = this.shell.runReading(privileged(PrivilegedHelper.Verb.VOLUME_READ,
            this.sudo + "tar --numeric-owner --acls -C " + HostShell.quote(snapshotPath) + " -cf - .",
            snapshotPath),
            counted, maxBytes, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_archive_failed", snapshotPath, result.text());
        }
        return counted.count();
    }

    /** The helper's volume-fixed arm, or for a root shell its commands themselves. */
    private @NonNull String files(@NonNull String hostPath, @NonNull String legacy, @NonNull String... args) {
        List<String> all = new ArrayList<>(List.of(hostPath));
        all.addAll(List.of(args));
        return this.shell.elevated() ? "cd -P -- " + HostShell.quote(hostPath) + " && " + legacy
            : PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.VOLUME_FIXED, all.toArray(new String[0]));
    }

    @Override
    public void listFiles(@NonNull String hostPath, @Nullable String below, @NonNull OutputStream sink, long maxBytes) {
        String find = "find . -xdev -ignore_readdir_race -printf '%y\\t%s\\t%T@\\t%C@\\t%U:%G:%m\\t%p\\0'";
        HostShell.Result result = this.shell.runReading(below == null ? files(hostPath, find, "list")
            : files(hostPath, "at=\"$(pwd -P)\" && cd -P -- " + HostShell.quote("./" + below)
                + " && [ \"$(pwd -P)\" = \"$at\"/" + HostShell.quote(below) + " ] && " + find, "list", below),
            sink, maxBytes, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_files_unread", hostPath, result.text());
        }
    }

    @Override
    public boolean sharesInto(@NonNull String hostPath, @NonNull String below, @NonNull String target) {
        return "shared".equals(this.splitting(hostPath, below, target, "probe").text().strip());
    }

    @Override
    public void split(@NonNull SplitStep step, @NonNull String hostPath, @NonNull String below,
                      @NonNull String target, @Nullable String copy) {
        this.splitting(hostPath, below, target, switch (step) {
            case FILL -> new String[] {"fill", Objects.requireNonNull(copy)};
            case TAKE -> new String[] {"take"};
            case TAKE_FIRST -> new String[] {"take", "mirror"};
            case BACK -> new String[] {"back"};
            case CLEAR -> new String[] {"clear"};
        });
    }

    /** The helper's volume-split arm, on every shell: its path checks are part of the step. */
    private HostShell.@NonNull Result splitting(@NonNull String hostPath, @NonNull String below,
                                                @NonNull String target, @NonNull String... step) {
        List<String> all = new ArrayList<>(List.of(hostPath, below, target));
        all.addAll(List.of(step));
        HostShell.Result result = this.shell.run(PrivilegedHelper.throughHelper(this.shell,
            PrivilegedHelper.Verb.VOLUME_SPLIT, all.toArray(new String[0])), HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_split_failed", hostPath + "/" + below, result.text());
        }
        return result;
    }

    @Override
    public void readFiles(@NonNull String hostPath, long changedSince, @NonNull OutputStream sink) {
        HostShell.Result result = this.shell.runReading(files(hostPath, "{ tar --numeric-owner --one-file-system"
            + " --hard-dereference --newer=@" + changedSince + " -cf - . || [ $? -eq 1 ]; }", "read",
            String.valueOf(changedSince)),
            sink, Long.MAX_VALUE, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_files_unread", hostPath, result.text());
        }
    }

    @Override
    public void addFiles(@NonNull String hostPath, @NonNull InputStream tar) {
        HostShell.Result result = this.shell.runFeeding(files(hostPath, "[ \"$(stat -c %u .)\" -gt 0 ]"
            + " && [ -z \"$(find . -xdev -type l -print -quit)\" ] && setpriv --reuid=\"$(stat -c %u .)\""
            + " --regid=\"$(stat -c %g .)\" --clear-groups -- tar --no-same-owner -xpf -", "add"), tar,
            HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_restore_failed", hostPath, result.text());
        }
    }

    /**
     * AIDEV-NOTE: only into an empty folder, a root shell's commands too: GNU tar 1.35 writes through a directory link
     * standing in the target (measured on Daystrom 2026-12-08), every caller makes its target fresh, and a listing
     * that fails is no empty folder. A confined unpack (a shared folder's, its tenant's writing) runs through the
     * helper alone, as a folder's share does, so its one text is the helper's volume-write arm: tar without CAP_MKNOD
     * and no file keeping a set-user or set-group bit. A declared volume's content keeps its device nodes and set-id
     * bits, as the volume it was read from held them.
     */
    @Override
    public void restore(@NonNull String hostPath, @NonNull InputStream source, @Nullable Integer ownerUid,
                        boolean confined) {
        String owner = ownerUid != null ? String.valueOf(ownerUid) : "keep";
        String script;
        if (confined) {
            script = PrivilegedHelper.throughHelper(this.shell,
                Math.max(this.helperMinimum, PrivilegedHelper.CONFINED_WRITE_SINCE), PrivilegedHelper.Verb.VOLUME_WRITE,
                hostPath, owner, PrivilegedHelper.CONFINED);
        } else {
            String quoted = HostShell.quote(hostPath);
            String chown = ownerUid != null
                ? " && " + this.sudo + "chown -R -h " + ownerUid + ":" + ownerUid + " " + quoted : "";
            script = privileged(PrivilegedHelper.Verb.VOLUME_WRITE, "{ listed=\"$(" + this.sudo + "ls -A " + quoted
                + ")\" || { printf '%s\\n' " + HostShell.quote("hohenheim: refused: '" + hostPath + "' could not be"
                + " listed; nothing was changed") + " >&2; false; }; } && if [ -n \"$listed\" ]; then printf '%s\\n' "
                + HostShell.quote("hohenheim: refused: '" + hostPath + "' is not empty: content is put back only into"
                + " an empty folder") + " >&2; false; else " + this.sudo + "tar --numeric-owner --acls -C " + quoted
                + " -xf -" + chown + "; fi", hostPath, owner);
        }
        HostShell.Result result = this.shell.runFeeding(script, source, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_restore_failed", hostPath, result.text());
        }
    }

    @Override
    public @Nullable DiskSpace space(@NonNull String path) {
        return VolumeOperations.spaceOver(this.shell, path);
    }

    @Override
    public @Nullable RootFacts rootFacts(@NonNull String root, @NonNull Collection<String> folders) {
        return RootFacts.read(this.shell, root, folders);
    }

    /**
     * The script one operation runs: the bare commands on a root shell, and on an unprivileged one the
     * {@link PrivilegedHelper} verb, falling back on a host whose helper is not installed yet to the legacy commands
     * through {@link #ELEVATE}: sudo where it grants them, else the shell's own user.
     *
     * @param legacy the operation's commands, each prefixed with {@link #sudo}
     */
    protected final @NonNull String privileged(PrivilegedHelper.@NonNull Verb verb, @NonNull String legacy,
                                               @NonNull String... args) {
        if (this.shell.elevated()) {
            return legacy;
        }
        // No helper installed: the broad pre-helper grant where this kind may use it, else refused in words that say
        // none is there (an installed helper that is too old is refused by the snippet itself, TOO_OLD).
        return PrivilegedHelper.snippet(verb, this.helperMinimum, this.legacyGranted() ? ELEVATE_DEFINITION + legacy
            : "{ printf '%s\\n' " + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }", args);
    }

    /**
     * @return whether a server with no helper installed may run these operations through its broad pre-helper grant;
     *         a kind that came after the helper never does, and is refused in words there
     */
    protected boolean legacyGranted() {
        return true;
    }

    /** {@code rmdir} of a real directory that holds nothing; an absent one, a symlink or a full one is left alone. */
    protected final @NonNull String removedWhenEmpty(@NonNull String path) {
        String quoted = HostShell.quote(path);
        return "if [ -d " + quoted + " ] && [ ! -L " + quoted + " ]; then " + this.sudo
            + "rmdir --ignore-fail-on-non-empty " + quoted + "; fi";
    }

    /**
     * Removes an owner's folder ({@code <root>/<instance>}) and its mirror in the root's snapshot tree when nothing is
     * left in them: the layout every kind keeping its copies in {@code <root>/.snapshots} shares.
     */
    protected final void pruneTree(@NonNull String ownerPath) {
        String mirror = PosixPaths.parentOf(ownerPath) + "/" + SNAPSHOT_DIRECTORY + "/" + PosixPaths.nameOf(ownerPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_PRUNE, removedWhenEmpty(ownerPath) + " && "
                + removedWhenEmpty(mirror), ownerPath),
            "volume_destroy_failed", ownerPath);
    }

    /** After a copy in the snapshot tree went: its instance's folder of the tree, once that holds nothing. */
    protected final void pruneMirrorOf(@NonNull String snapshotPath) {
        String mirror = PosixPaths.parentOf(snapshotPath);
        String tree = PosixPaths.parentOf(mirror);
        if (SNAPSHOT_DIRECTORY.equals(PosixPaths.nameOf(tree))) {
            pruneTree(PosixPaths.parentOf(tree) + "/" + PosixPaths.nameOf(mirror));
        }
    }

    @Override
    public @NonNull String snapshot(@NonNull String hostPath, @NonNull String label) {
        return snapshotAt(hostPath, snapshotPathFor(hostPath, label));
    }

    @Override
    public @NonNull String hold(@NonNull String hostPath, @NonNull String label) {
        return snapshotAt(hostPath, holdPath(hostPath, label));
    }

    @Override
    public @NonNull String holdPath(@NonNull String hostPath, @NonNull String label) {
        return copyPathFor(hostPath, sanitize(label));
    }

    /** What {@link #listCopies} prints once the place could be looked into, and before each entry found there. */
    private static final String COPIES_READ = "@@copies-read";
    private static final String COPY_FOUND = "@@copy ";

    /**
     * The entries named {@code <folder>@...} in the folder's mirror of the snapshot tree ({@link #copyPathFor}); none
     * for a kind whose copies are never made ({@link #copyMadeTest} null).
     */
    @Override
    public @NonNull List<FoundCopy> copies(@NonNull String hostPath) {
        String made = copyMadeTest("\"$f\"");
        if (made == null) {
            return List.of();
        }
        return listCopies(PosixPaths.parentOf(copyPathFor(hostPath, "copy")), PosixPaths.nameOf(hostPath) + "@",
            made);
    }

    /**
     * The shell test that the entry in {@code quoted} is what this kind's snapshot makes; null for a kind whose
     * {@link #snapshotAt} refuses every copy, so none can lie there.
     */
    protected @Nullable String copyMadeTest(@NonNull String quoted) {
        return null;
    }

    /**
     * Lists the entries of {@code folder} whose name starts with {@code prefix}, as this controller, with shell
     * built-ins and {@code made} alone: nothing is changed and no helper is asked.
     *
     * AIDEV-NOTE: an area that never held a copy has no snapshot tree at all, so the folder AND the one above it are
     * absent (2026-12-20, Gobelijn's XFS area: "not read" every night); both absent below one this controller may
     * enter is established none. An absence is only believed below a folder that may be entered: a folder that may
     * not be entered answers every path in it as absent.
     *
     * @param made the shell test, over {@code "$f"}, that an entry is what this kind's snapshot makes
     * @return each entry, its suffix after {@code prefix}; none for a folder that is absent, or absent below an absent
     *         one, below one that could be looked into
     * @throws Violations {@code volume_copies_unread} when the folder could not be looked into, or the shell failed
     */
    protected final @NonNull List<FoundCopy> listCopies(@NonNull String folder, @NonNull String prefix,
                                                        @NonNull String made) {
        HostShell.Result result = this.shell.run("d=" + HostShell.quote(folder) + "; if [ -d \"$d\" ] && [ -r \"$d\" ]"
            + " && [ -x \"$d\" ]; then echo " + COPIES_READ + "; for f in \"$d\"/" + HostShell.quote(prefix) + "*; do"
            + " { [ -e \"$f\" ] || [ -L \"$f\" ]; } || continue; if [ ! -L \"$f\" ] && " + made + "; then m=1;"
            + " else m=0; fi; printf '" + COPY_FOUND + "%s %s\\n' \"$m\" \"${f##*/}\"; done;"
            + " elif [ ! -e \"$d\" ] && [ ! -L \"$d\" ] && { [ -x \"${d%/*}\" ] || { p=\"${d%/*}\"; [ ! -e \"$p\" ]"
            + " && [ ! -L \"$p\" ] && [ -x \"${p%/*}\" ]; }; }; then echo " + COPIES_READ + "; fi");
        if (!result.ok()) {
            throw failure("volume_copies_unread", folder, result.text());
        }
        if (!result.text().contains(COPIES_READ)) {
            throw failure("volume_copies_unread", folder,
                HohenheimMicrocopy.VIOLATIONS.of("volume_copies_place_closed"));
        }
        List<FoundCopy> found = new ArrayList<>();
        for (String line : result.text().split("\n")) {
            if (!line.startsWith(COPY_FOUND) || line.length() < COPY_FOUND.length() + 3) {
                continue;
            }
            String name = line.substring(COPY_FOUND.length() + 2);
            if (!name.startsWith(prefix) || name.contains("/")) {
                continue;
            }
            found.add(new FoundCopy(folder + "/" + name, name.substring(prefix.length()),
                line.charAt(COPY_FOUND.length()) == '1'));
        }
        return found;
    }

    /**
     * Takes the read-only copy of a folder at {@code target}, a path of {@link #snapshot} or {@link #hold}.
     *
     * @return the copy's host path
     */
    protected abstract @NonNull String snapshotAt(@NonNull String hostPath, @NonNull String target);

    /** Where a stamped copy of this folder lands: {@link #copyPathFor} with the label and the instant it was taken. */
    static @NonNull String snapshotPathFor(@NonNull String hostPath, @NonNull String label) {
        String stamp = VolumeOperations.stamp(Now.instant());
        return copyPathFor(hostPath, sanitize(label) + "-" + stamp);
    }

    /**
     * Where a copy of this folder lands: a sibling {@code .snapshots} tree that mirrors the folder's own
     * {@code <instance>/<name>} layout, so a copy is never inside the folder it copies (which would make the next one
     * recursive).
     */
    private static @NonNull String copyPathFor(@NonNull String hostPath, @NonNull String suffix) {
        String parent = PosixPaths.parentOf(hostPath);
        String name = PosixPaths.nameOf(hostPath);
        return PosixPaths.parentOf(parent) + "/" + SNAPSHOT_DIRECTORY + "/"
            + PosixPaths.nameOf(parent) + "/" + name + "@" + suffix;
    }

    /** The area root a folder lives on: {@code <root>/<instance>/<name>}. */
    protected static @NonNull String rootOf(@NonNull String hostPath) {
        return PosixPaths.parentOf(PosixPaths.parentOf(hostPath));
    }

    /** @return a label as a copy's name carries it: plain, never empty */
    protected static @NonNull String sanitize(@NonNull String label) {
        String cleaned = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "-");
        return cleaned.isBlank() ? "snapshot" : cleaned;
    }

    /** @return the shell's answer to a script that succeeded */
    protected final HostShell.@NonNull Result run(@NonNull String script, @NonNull String violation,
                                                  @NonNull String hostPath) {
        return run(script, violation, hostPath, HostShell.TIMEOUT_SECONDS);
    }

    /** @return the shell's answer to a script that succeeded within {@code timeoutSeconds} */
    protected final HostShell.@NonNull Result run(@NonNull String script, @NonNull String violation,
                                                  @NonNull String hostPath, long timeoutSeconds) {
        HostShell.Result result = this.shell.run(script, timeoutSeconds);
        if (!result.ok()) {
            throw failure(violation, hostPath, result.text());
        }
        return result;
    }

    /** What the probe before a create prints when the volume is already there. */
    private static final String KEPT = "hohenheim-volume-kept";

    /**
     * Runs a member's idempotent create after asking, in the same shell call, whether the volume is there.
     *
     * @param exists a shell condition true when the volume exists, in the member's own terms (a dataset, a subvolume)
     * @return whether it was absent, so this call made it
     */
    protected final boolean runCreate(@NonNull String exists, @NonNull String script, @NonNull String hostPath) {
        HostShell.Result result = createRun(exists, script, HostShell.TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw failure("volume_create_failed", hostPath, result.text());
        }
        return !kept(result);
    }

    /** {@link #runCreate}'s call under its own cap, answered as the shell gave it, failed or not. */
    protected final HostShell.@NonNull Result createRun(@NonNull String exists, @NonNull String script,
                                                        long timeoutSeconds) {
        return this.shell.run("if " + exists + "; then echo " + KEPT + "; fi; " + script, timeoutSeconds);
    }

    /** @return whether {@link #createRun}'s probe found the volume there before its script ran */
    protected static boolean kept(HostShell.@NonNull Result result) {
        return result.text().contains(KEPT);
    }

    /** What {@link #present} prints, by its answer. */
    private static final String PRESENT = "hohenheim-volume-present";
    private static final String ABSENT = "hohenheim-volume-absent";

    /**
     * Asks the machine with one shell test, as this controller (no helper), as every member's create probe does.
     *
     * AIDEV-NOTE: {@code [ -e ]} is false for a path whose parent this shell may not look into, too: so it reads as
     * absent only once the nearest folder above it that is there can be looked into, else as not known; a shell that
     * did not answer is not known either.
     */
    @Override
    public final @Nullable Boolean present(@NonNull String hostPath) {
        HostShell.Result result = this.shell.run("p=" + HostShell.quote(hostPath) + "; if [ -e \"$p\" ]"
            + " || [ -L \"$p\" ]; then echo " + PRESENT + "; else d=\"${p%/*}\";"
            + " while [ -n \"$d\" ] && [ ! -e \"$d\" ]; do d=\"${d%/*}\"; done; [ -n \"$d\" ] || d=/;"
            + " if [ -d \"$d\" ] && [ -x \"$d\" ]; then echo " + ABSENT
            + "; fi; fi");
        if (!result.ok()) {
            return null;
        }
        return result.text().contains(PRESENT) ? Boolean.TRUE : result.text().contains(ABSENT) ? Boolean.FALSE : null;
    }

    protected final @NonNull Violations failure(@NonNull String violation, @NonNull String hostPath,
                                                @NonNull String reason) {
        Microcopy refused = refusal(violation, hostPath);
        return Violations.ofForm(reason.isBlank()
            ? refused.withArg("reason", HohenheimMicrocopy.VIOLATIONS.of("volume_command_ended_silently"))
            : refused.withArg("reason", reason));
    }

    /** @return the refusal {@code violation} of {@code hostPath} on this kind, for the reason in words */
    protected final @NonNull Violations failure(@NonNull String violation, @NonNull String hostPath,
                                                @NonNull Microcopy reason) {
        return Violations.ofForm(refusal(violation, hostPath).withArg("reason", reason));
    }

    private @NonNull Microcopy refusal(@NonNull String violation, @NonNull String hostPath) {
        return HohenheimMicrocopy.VIOLATIONS.of(violation).withArg("path", hostPath)
            .withArg("backend", backend().label());
    }
}
