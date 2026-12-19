package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.borg.BorgBackupTree;
import be.elevenways.hohenheim.server.backup.borg.BorgLists;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.PermissionBits;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.server.io.BoundedZip;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * THE per-instance file manager: browse, read, write, upload, download, rename, delete
 * and mkdir inside an instance's OWN declared volumes, and nowhere else.
 *
 * Authorization lives HERE, on the service, behind
 * {@link HohenheimAccess#requireOperationCapability} -- exactly where power, snapshots and
 * backups put theirs. The CMS page, the automation API and any later caller reach this
 * class; a check in a resource would be a second policy, and a second policy is how an API
 * becomes a wider door than the UI it claims to mirror. {@code files.read} and
 * {@code files.write} are asked for SEPARATELY: no read path ever asks for write, and
 * every mutating path asks only for write, so a read-capable tenant is structurally unable
 * to modify anything.
 *
 * The containment argument
 *
 * A tenant path reaches a real file through the daemon's archive/exec API, and that route
 * confines NOTHING on its own -- measured against Docker 29.6, not assumed:
 * {@code GET /archive?path=/data/../etc/passwd} serves the container's {@code /etc/passwd},
 * and {@code /data/link/passwd} for a symlink {@code /data/link -> /etc} serves the same
 * file while reporting it as an ORDINARY FILE with no symlink bit anywhere. A containment
 * check that stats only the submitted leaf is therefore a check that cannot catch what it
 * exists for. Three layers, and each one is load-bearing:
 *
 * 1. CROSS-TENANT and HOST containment is structural and needs nothing from us. The
 *    archive API is scoped to ONE container's rootfs -- {@code /../../etc/hostname} clamps
 *    to the container's own file, verified -- and {@code ContainerHardening} refuses host
 *    bind mounts, so the rootfs holds nothing of the host. An instance mounts only its own
 *    named volumes ({@code handle + "-vol-" + name}), so no path, symlinked or not, can
 *    name another tenant's data. This layer holds even if everything below it were wrong.
 * 2. LEXICAL containment ({@link InstanceFilePath}): the submitted path must already BE
 *    the one canonical spelling of a path under a declared volume root. Nothing is
 *    normalized, so no rewrite can turn an escape into an accepted path.
 * 3. RESOLVED containment (this class, {@link #requireContainedParents}): every ancestor
 *    from the volume root down to the leaf's parent is LSTAT-ed and must be a real
 *    DIRECTORY. Since no component is a symlink, the daemon's own path resolution of the
 *    string we send is the identity -- the path we ask for is the path that is touched --
 *    and combined with (2) that path is provably inside the volume root.
 *
 * AIDEV-NOTE: layer 3 has an inherent TOCTOU against code running INSIDE the container
 * (swap a directory for a symlink between the walk and the operation). It is NOT harmless
 * in general, and an earlier version of this note claimed it was. The archive API and the
 * file scripts act with the DAEMON's (or the container's configured user's) authority,
 * which for most images is container root; a workload whose processes run as a NON-ROOT
 * uid can therefore win the race to make the file manager read or write a path that uid
 * itself could not (/etc/shadow of its own container, a root-owned binary) -- a privilege
 * escalation INSIDE the container. What bounds it is layer 1: the race can never reach the
 * host or another tenant, and every host-side read of what comes back is a strict tar parse
 * that refuses links ({@code util.Tar}). The file scripts narrow it further ({@code mv --}/{@code rm --} on quoted
 * variables), and a written file's owner is set by the extraction itself, never by a chown after it. Do not "fix" it
 * by weakening layer 3 into a single leaf stat; closing it for real needs the operations to run as the
 * workload's own uid, which the archive API cannot do.
 */
public final class InstanceFiles {

    /** Read a file, list a directory, download. An ordinary tenant capability. */
    public static final String READ = HohenheimCapabilities.FILES_READ;

    /** Write, upload, rename, delete, mkdir. Elevated: it changes what runs. */
    public static final String WRITE = HohenheimCapabilities.FILES_WRITE;

    /** What {@link #setMode} accepts: permission bits only, never setuid, setgid or sticky. */

    private final @NonNull InstanceService instances;

    public InstanceFiles() {
        this(new InstanceService());
    }

    public InstanceFiles(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /** One entry of a listing, as the surfaces render it. */
    public record Listing(@NonNull String path, @NonNull List<Entry> entries,
                          @NonNull List<String> volumeRoots) {}

    /**
     * @param managed  whether a declared config-file row owns this path, which makes it
     *                 read-only here (deploy re-stages it, so a hand edit would silently
     *                 revert)
     * @param owner    its numeric owner as the driver read it, null when it could not tell
     * @param contains the bytes of the files below a directory when the tree knows them without reading (a backup,
     *                 ruling B6), null otherwise
     */
    public record Entry(@NonNull String name, @NonNull String path, @NonNull String kind,
                        long size, long modified, @NonNull String mode, boolean managed, @Nullable FileOwner owner,
                        @Nullable Long contains) {}

    /**
     * The instance whose files a caller OUTSIDE the panel (the automation API, SFTP) may
     * reach: live, authored, and its files readable to {@code ctx}.
     *
     * AIDEV-NOTE: absent, trashed, product-tier generated and not permitted are ONE answer,
     * so probing another tenant's id reads exactly like probing a missing one. The
     * {@link InstanceModel#liveAuthored} clause is the scope InstanceApi and
     * TenantScopes.INSTANCES apply: docs/paas-api.md says the automation API never drives a
     * generated instance, and visibility rides files.read because an id whose files the
     * caller may not even list must read as nonexistent.
     *
     * @return the instance row, or null for every refusal alike
     */
    public static @Nullable Row reachableInstance(@NonNull AccessContext ctx, int instanceId) {
        Row row = Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId))
            .where(InstanceModel.liveAuthored())
            .first();
        return row == null || !HohenheimAccess.hasInstanceCapability(ctx, instanceId, READ) ? null : row;
    }

    // -- read lane ------------------------------------------------------------

    /** The browse roots of a tree, the only places this service will look: an app's volumes, a site's "/". */
    public @NonNull List<String> volumeRoots(@NonNull FileRoot root) {
        return open(root, READ).roots();
    }

    /**
     * The immediate children of one directory inside a declared volume.
     *
     * @throws Violations naming the refusal; never a partial or empty-on-failure listing
     */
    public @NonNull Listing list(@NonNull FileRoot root, @Nullable String requestedPath) {
        Opened opened = open(root, READ);
        if (opened.roots().isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_no_volumes"));
        }
        String path = requestedPath == null || requestedPath.isEmpty()
            ? opened.roots().get(0) : requestedPath;
        InstanceFilePath target = opened.parse(path);
        InstanceFileSupport.Entry leaf = opened.walk(target);
        if (leaf == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        if (leaf.kind() != FilesystemNodeKind.DIRECTORY) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_a_directory"));
        }

        Set<String> managed = managedPaths(root);
        List<Entry> entries = new ArrayList<>();
        try {
            for (InstanceFileSupport.Entry entry : opened.files().listDirectory(opened.handle(),
                    target.absolute(), maxEntries())) {
                String childPath = target.absolute().equals("/")
                    ? "/" + entry.name() : target.absolute() + "/" + entry.name();
                entries.add(new Entry(entry.name(), childPath, entry.kind().name(), entry.size(),
                    entry.modified(), entry.mode(), managed.contains(childPath), entry.owner(),
                    entry.kind() == FilesystemNodeKind.DIRECTORY
                        ? opened.files().contentBytes(opened.handle(), childPath) : null));
            }
        } catch (IOException e) {
            throw failure(e);
        }
        entries.sort(Comparator
            .comparing((Entry entry) -> "DIRECTORY".equals(entry.kind()) ? 0 : 1)
            .thenComparing(Entry::name));
        return new Listing(target.absolute(), entries, opened.roots());
    }

    /**
     * Read one file whole.
     *
     * @throws Violations {@code files_too_large} when it exceeds the cap -- the transfer
     *         aborts mid-read and NOTHING is returned, so a truncated read can never be
     *         mistaken for the file
     */
    public byte @NonNull [] read(@NonNull FileRoot root, @NonNull String requestedPath) {
        Opened opened = open(root, READ);
        InstanceFilePath target = opened.parse(requestedPath);
        long cap = maxFileBytes();
        requireReadableFile(opened.walk(target), cap);
        try {
            return opened.files().readFile(opened.handle(), target.absolute(), cap);
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /**
     * A read's leaf must be a regular file within the cap.
     *
     * AIDEV-NOTE: a symlink LEAF is refused for reading too: following it is the daemon's
     * resolution, not ours, and it lands wherever the link points.
     */
    private static void requireReadableFile(InstanceFileSupport.@Nullable Entry leaf, long cap) {
        if (leaf == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        if (leaf.kind() != FilesystemNodeKind.FILE) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_a_file"));
        }
        if (leaf.size() > cap) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_too_large").withArg("bytes", cap));
        }
    }

    /**
     * What one path is, without following a symlink.
     *
     * @return the entry, or null when nothing is there (an absent ancestor included)
     * @throws Violations {@code files_path_refused} for a path outside the volumes or
     *         through a symlinked or non-directory ancestor
     */
    public @Nullable Entry stat(@NonNull FileRoot root, @NonNull String requestedPath) {
        Opened opened = open(root, READ);
        InstanceFilePath target = opened.parse(requestedPath);
        InstanceFileSupport.Entry leaf = opened.lookup(target);
        if (leaf == null) {
            return null;
        }
        return new Entry(target.name(), target.absolute(), leaf.kind().name(), leaf.size(),
            leaf.modified(), leaf.mode(), managedPaths(root).contains(target.absolute()), leaf.owner(),
            leaf.kind() == FilesystemNodeKind.DIRECTORY
                ? opened.files().contentBytes(opened.handle(), target.absolute()) : null);
    }

    /**
     * {@link #read} streamed to a host file, for a transport that spools to disk.
     *
     * @param maxBytes the caller's cap, enforced before and DURING the transfer
     * @return the bytes written to {@code out}
     * @throws Violations {@code files_too_large} with nothing usable left in {@code out}
     */
    public long readTo(@NonNull FileRoot root, @NonNull String requestedPath, @NonNull Path out, long maxBytes) {
        Opened opened = open(root, READ);
        InstanceFilePath target = opened.parse(requestedPath);
        requireReadableFile(opened.walk(target), maxBytes);
        try {
            return opened.files().readFileTo(opened.handle(), target.absolute(), out, maxBytes);
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /**
     * {@link #readTo} of the whole file, whatever its size: SFTP's lane, whose own spool asked its disk for the room.
     *
     * @return the bytes written to {@code out}
     */
    public long readTo(@NonNull FileRoot root, @NonNull String requestedPath, @NonNull Path out) {
        return readTo(root, requestedPath, out, Long.MAX_VALUE);
    }

    /**
     * One path as a streamed download ({@link FileDownloads}): a regular file of any size with its size known, or a
     * directory of a tree that streams one as a plain tar ({@code <name>-<dd-mm-yyyy-HHmm>.tar} for a backup, the
     * backup's time), nothing staged and no cap.
     *
     * @throws Violations {@code files_not_found}, {@code files_not_a_file} for a link, or a directory of a tree that
     *                    streams none, as the read lane refuses
     */
    public FileDownloads.@NonNull Download download(@NonNull FileRoot root, @NonNull String requestedPath) {
        Opened opened = open(root, READ);
        InstanceFilePath target = opened.parse(requestedPath);
        InstanceFileSupport.Entry leaf = opened.walk(target);
        InstanceFileSupport files = opened.files();
        String handle = opened.handle();
        if (leaf != null && leaf.kind() == FilesystemNodeKind.DIRECTORY && files.downloadsDirectories()) {
            return new FileDownloads.Download(target.name() + tarStamp(root) + ".tar", null,
                out -> files.writeTar(handle, target.absolute(), out));
        }
        requireReadableFile(leaf, Long.MAX_VALUE);
        return new FileDownloads.Download(target.name(), Objects.requireNonNull(leaf).size(),
            out -> files.readFileInto(handle, target.absolute(), Long.MAX_VALUE, out));
    }

    /** @return what a directory's tar is named after beside its name: a backup's time, nothing for a live tree */
    private static @NonNull String tarStamp(@NonNull FileRoot root) {
        return switch (root) {
            case FileRoot.App app -> "";
            case FileRoot.Site site -> "";
            case FileRoot.Folder folder -> "";
            case FileRoot.Backup backup -> {
                Row row = Models.get(InstanceBackupModel.class).findById(backup.backupId());
                Instant taken = row == null ? null : row.get(InstanceBackupModel.CREATED_AT);
                yield taken == null ? "" : "-" + UtcStamp.beside(taken, OfficeZone.office());
            }
        };
    }

    // -- write lane -----------------------------------------------------------

    /**
     * Create or replace one file.
     *
     * @return false when the file is one Hohenheim owns a part of and already held exactly what was written, so
     *         nothing was written ({@link OwnedFileParts#landing}); true when it was written
     */
    public boolean write(@NonNull FileRoot root, @NonNull String requestedPath, byte @NonNull [] content) {
        return this.write(root, requestedPath, content, null);
    }

    /**
     * {@link #write(FileRoot, String, byte[])} landing with the permission bits {@code mode}, in the same write: a file
     * is never there with other bits first.
     *
     * @param mode octal permission bits ({@link #requireMode}, refused before anything is written); null gives a new
     *             file its root's and leaves a replaced one its own
     * @return as {@link #write(FileRoot, String, byte[])}: an owned file that held exactly the content keeps its bits
     */
    public boolean write(@NonNull FileRoot root, @NonNull String requestedPath, byte @NonNull [] content,
                         @Nullable String mode) {
        if (mode != null) {
            requireMode(mode);
        }
        root.require(WRITE);
        return landed(root, requestedPath, content, mode);
    }

    /**
     * {@link #write} of an app's config file as Hohenheim's own write of a set of its config-file row
     * ({@link OwnedFileParts}): the set was judged by its own right, so the caller's file write right is not asked.
     *
     * AIDEV-NOTE: a caller who may set configuration but not write files was refused his config_file_set once the
     * set compared with the file on disk through {@link #write} (brief F26); the one landing judgement stays shared.
     *
     * @return as {@link #write}
     */
    public boolean writeConfigSet(int appId, @NonNull String path, byte @NonNull [] content) {
        return landed(FileRoot.app(appId), path, content, null);
    }

    /** The write lane after its gate: bounded, contained, an owned file's part judged, then written. */
    private boolean landed(@NonNull FileRoot root, @NonNull String requestedPath, byte @NonNull [] content,
                           @Nullable String mode) {
        long cap = maxFileBytes();
        if (content.length > cap) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_too_large").withArg("bytes", cap));
        }
        FileTarget target = fileTarget(resolveOpened(root), root, requestedPath, true);
        Row owner = target.owner();
        byte[] written = owner == null ? content
            : OwnedFileParts.landing(owner, target.path().absolute(), content, () -> presentOf(target));
        if (written == null) {
            return false;
        }
        try {
            String bits = mode == null ? target.mode() : PermissionBits.octal(Integer.parseInt(mode, 8));
            target.put(root, written.length, () -> target.opened().files().writeFile(target.opened().handle(),
                target.path().absolute(), written, bits, target.opened().ownerLabels()));
            if (owner != null) {
                OwnedFileParts.ownersWritten(owner, target.path().absolute());
            }
            return true;
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /** @return the bytes of the file the target replaces, null when none is there or it is past the file bound */
    private static byte @Nullable [] presentOf(@NonNull FileTarget target) {
        InstanceFileSupport.Entry leaf = target.leaf();
        long cap = maxFileBytes();
        if (leaf == null || leaf.size() > cap) {
            return null;
        }
        try {
            return target.opened().files().readFile(target.opened().handle(), target.path().absolute(), cap);
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /**
     * {@link #write} from a host file, streamed, for a transport that spools to disk: a file of any size, bounded
     * only by where it lands (a site's room; an app's volume by its host's own quota).
     *
     * @param replace false when only a new file may be created: an existing one refuses
     */
    public void writeFrom(@NonNull FileRoot root, @NonNull String requestedPath, @NonNull Path source,
                          boolean replace) {
        root.require(WRITE);
        writeFrom(resolveOpened(root), root, requestedPath, source, replace);
    }

    /**
     * {@link #write} from a stream of exactly {@code size} bytes ({@link InstanceFileSupport#writeFileStreamed}): a file
     * of any size, never held whole, landing whole or not at all, bounded only by where it lands as {@link #writeFrom}
     * is. A file Hohenheim owns a part of is no stream: it lands as {@link #write}, within the file bound.
     *
     * @param mode octal permission bits as {@link #write(FileRoot, String, byte[], String)} takes them
     * @return as {@link #write}
     */
    public boolean writeStreamed(@NonNull FileRoot root, @NonNull String requestedPath, @NonNull InputStream body,
                                 long size, @Nullable String mode) {
        if (mode != null) {
            requireMode(mode);
        }
        root.require(WRITE);
        FileTarget target = fileTarget(resolveOpened(root), root, requestedPath, true);
        try {
            if (target.owner() != null) {
                long cap = maxFileBytes();
                if (size > cap) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_too_large").withArg("bytes", cap));
                }
                return landed(root, requestedPath, body.readNBytes((int) size), mode);
            }
            String bits = mode == null ? target.mode() : PermissionBits.octal(Integer.parseInt(mode, 8));
            target.put(root, size, () -> target.opened().files().writeFileStreamed(target.opened().handle(),
                target.path().absolute(), body, size, bits, target.opened().ownerLabels()));
            return true;
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /**
     * {@link #writeFrom} into one declared volume, over the file there: through the serving release, or through a
     * {@link VolumeHelper} binding the application's volumes while nothing serves it.
     *
     * AIDEV-NOTE: the helper is THE way a file reaches a volume before the first deploy, so only this verb opens
     * one: a listing or an SFTP session of an application nothing serves still refuses {@code app_not_serving}
     * rather than starting a container per request.
     *
     * @param volumeRoot   the container path the volume mounts at
     * @param relativePath the file's path below it; a path landing in another volume nested inside refuses
     */
    public void putFrom(int instanceId, @NonNull String volumeRoot, @NonNull String relativePath,
                        @NonNull Path source, long maxBytes) {
        HohenheimAccess.requireOperationCapability(instanceId, WRITE);
        requireWithin(source, maxBytes);
        InstanceFilePath target = putPath(instanceId, volumeRoot, relativePath);
        if (ApplicationReleases.workloadIdOf(instanceId) != null) {
            putInto(resolveOpened(FileRoot.app(instanceId)), instanceId, target, source);
            return;
        }
        try (VolumeHelper helper = VolumeHelper.open(instanceId)) {
            putInto(new Opened(helper.files(), Handle.of(helper.handle()), helper.ownerLabels(),
                sortedRoots(helper.mountedPaths())), instanceId, target, source);
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /**
     * Where a put of {@code relativePath} into the volume mounted at {@code volumeRoot} writes, checked against the
     * application's declared volumes: what a transport asks before it reads a body or starts a helper.
     *
     * @throws Violations {@code files_path_refused} for a path that is no canonical relative one or lands in another
     *                    volume nested inside
     */
    public static @NonNull InstanceFilePath putPath(int instanceId, @NonNull String volumeRoot,
                                                    @NonNull String relativePath) {
        // The root as a browse root is spelled (no trailing slash); a volume mounted at "/" is none.
        Set<String> own = InstanceFilePath.rootsOf(List.of(volumeRoot));
        List<String> roots = sortedRoots(new ArrayList<>(InstanceVolumes.declaredMounts(instanceId).values()));
        if (own.isEmpty()) {
            throw InstanceFilePath.refused(roots);
        }
        String root = own.iterator().next();
        return requireUnder(roots, root, root + "/" + relativePath);
    }

    private void putInto(@NonNull Opened opened, int instanceId, @NonNull InstanceFilePath target,
                         @NonNull Path source) {
        requireUnder(opened.roots(), target.volumeRoot(), target.absolute());
        writeFrom(opened, FileRoot.app(instanceId), target.absolute(), source, true);
    }

    /**
     * @return the parsed path
     * @throws Violations {@code files_path_refused} unless the path parses under exactly {@code volumeRoot}
     */
    private static @NonNull InstanceFilePath requireUnder(@NonNull List<String> roots, @NonNull String volumeRoot,
                                                          @NonNull String requestedPath) {
        InstanceFilePath parsed = InstanceFilePath.parse(roots, requestedPath);
        if (!parsed.volumeRoot().equals(volumeRoot)) {
            throw InstanceFilePath.refused(roots);
        }
        return parsed;
    }

    private void writeFrom(@NonNull Opened opened, @NonNull FileRoot root, @NonNull String requestedPath,
                           @NonNull Path source, boolean replace) {
        FileTarget target = fileTarget(opened, root, requestedPath, replace);
        try {
            Row owner = target.owner();
            if (owner != null) {
                // A file Hohenheim owns a part of is the owner's text with Hohenheim's keys carried in: one file
                // manager write of it, as small as a config file is, and none when the file already reads so.
                requireWithin(source, maxFileBytes());
                byte[] written = OwnedFileParts.landing(owner, target.path().absolute(), Files.readAllBytes(source),
                    () -> presentOf(target));
                if (written == null) {
                    return;
                }
                opened.files().writeFile(opened.handle(), target.path().absolute(), written, target.mode(),
                    opened.ownerLabels());
                OwnedFileParts.ownersWritten(owner, target.path().absolute());
                return;
            }
            target.put(root, Files.size(source), () -> opened.files().writeFileFrom(opened.handle(),
                target.path().absolute(), source, target.mode(), opened.ownerLabels()));
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /** @throws Violations {@code files_too_large} for a spooled file over {@code maxBytes} */
    private static void requireWithin(@NonNull Path source, long maxBytes) {
        try {
            if (Files.size(source) > maxBytes) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_too_large").withArg("bytes", maxBytes));
            }
        } catch (IOException e) {
            throw failure(e);
        }
    }

    /**
     * Set one file's or directory's permission bits.
     *
     * @param mode permission bits only, as octal ({@code 0644}); setuid, setgid and sticky
     *             refuse, so no transport can mint a setuid binary in a workload
     */
    public void setMode(@NonNull FileRoot root, @NonNull String requestedPath, @NonNull String mode) {
        requireMode(mode);
        changing(root, opened -> {
            ExistingTarget target = attributeTarget(opened, root, requestedPath);
            opened.files().setMode(opened.handle(), target.path().absolute(), mode, opened.ownerLabels());
        });
    }

    /**
     * @throws Violations {@code files_mode_refused} for anything but octal permission bits
     *                    ({@link PermissionBits#TEXT}): a setuid, setgid or sticky bit included
     */
    public static void requireMode(@NonNull String mode) {
        if (!PermissionBits.TEXT.matcher(mode).matches()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_mode_refused"));
        }
    }

    /** Set one file's or directory's modification time. */
    public void setModified(@NonNull FileRoot root, @NonNull String requestedPath, long epochSeconds) {
        changing(root, opened -> {
            ExistingTarget target = attributeTarget(opened, root, requestedPath);
            opened.files().setModified(opened.handle(), target.path().absolute(), epochSeconds,
                opened.ownerLabels());
        });
    }

    /** Create one directory; an existing path is a refusal, never a silent success. */
    public void makeDirectory(@NonNull FileRoot root, @NonNull String requestedPath) {
        changing(root, opened -> {
            InstanceFilePath target = opened.parse(requestedPath);
            // A directory where a declared config file is staged would make the next deploy's
            // staging fail (or land INSIDE it): the managed boundary covers mkdir too.
            requireNotManaged(root, target);
            if (opened.walk(target) != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_exists"));
            }
            opened.files().makeDirectory(opened.handle(), target.absolute(), opened.ownerLabels());
        });
    }

    /** Rename inside the instance's volumes; both ends are contained independently. */
    public void rename(@NonNull FileRoot root, @NonNull String fromPath, @NonNull String toPath) {
        changing(root, opened -> {
            InstanceFilePath from = opened.parse(fromPath);
            InstanceFilePath to = opened.parse(toPath);
            requireNotManaged(root, from);
            requireNotManaged(root, to);
            if (from.isVolumeRoot() || to.isVolumeRoot()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_volume_root"));
            }
            if (opened.walk(from) == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
            }
            if (opened.walk(to) != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_exists"));
            }
            try {
                opened.files().rename(opened.handle(), from.absolute(), to.absolute(), opened.ownerLabels());
            } finally {
                changed(root);
            }
        });
    }

    /**
     * Refuses a change at a path before any work toward it begins (a restore's fetch): outside the tree's folders, a
     * folder's own root, through a link or a non-directory, or a managed path, each in the words a change itself
     * would be refused with.
     */
    public void requireChangeable(@NonNull FileRoot root, @NonNull String requestedPath) {
        Opened opened = open(root, WRITE);
        InstanceFilePath target = opened.parse(requestedPath);
        requireNotManaged(root, target);
        if (target.isVolumeRoot()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_volume_root"));
        }
        if (!containedParents(opened.files(), opened.handle(), target, opened.roots())) {
            throw InstanceFilePath.refusedUnder(opened.roots());
        }
    }

    /** Delete a file, a symlink, or a directory tree; never the volume root itself. */
    public void delete(@NonNull FileRoot root, @NonNull String requestedPath) {
        changing(root, opened -> {
            ExistingTarget target = existingTarget(opened, root, requestedPath);
            try {
                opened.files().delete(opened.handle(), target.path().absolute(),
                    target.leaf().kind() == FilesystemNodeKind.DIRECTORY, opened.ownerLabels());
            } finally {
                changed(root);
            }
        });
    }

    /** One change of a tree that adds no bytes, given the tree opened for it. */
    @FunctionalInterface
    private interface Change {
        void apply(@NonNull Opened opened) throws IOException;
    }

    /**
     * Runs a change of the tree that adds no bytes (a mode, a time, a folder, a rename, a delete), WRITE asked: a
     * site's files pass THE gate first (SiteFiles.admitChange), before any look at the target, so a site in a move
     * refuses in the move's words, and are held as changing until it ended.
     */
    private void changing(@NonNull FileRoot root, @NonNull Change change) {
        Opened opened = open(root, WRITE);
        try (SiteFiles.Admitted admitted = opened.change(root)) {
            try {
                change.apply(opened);
            } finally {
                admitted.changed();
            }
        } catch (IOException e) {
            throw failure(e);
        }
    }

    // -- archives -------------------------------------------------------------

    /**
     * What an unpack wrote or a pack kept, for its run's words.
     *
     * @param managed the archive's entries an unpack left out because a managed configuration file is at their path
     */
    public record Archived(int files, int folders, int links, int leftOut, long bytes, @NonNull List<String> managed) {}

    /**
     * Unpacks an archive of the tree into one of its folders, the archive judged whole before a byte is written
     * ({@link ArchiveUnpack}), every entry landing owned as the folder's owner.
     *
     * AIDEV-NOTE: a tar or a gzipped tar is read twice as it streams from where it lies (the app's volume, a site's
     * storage), once to judge it and once to write it, so no second full copy of it exists anywhere: a game world of
     * many gigabytes never passes through the controller's temporary folder, which may be a small RAM disk. A zip is
     * named by its central directory at its end, so it alone is spooled to that folder first, and refused before a
     * byte is spooled when the folder has no room for it (the room it needs and has named). Its format is told by its
     * first bytes either way.
     * The second pass reads while the unpack writes into the same tree, through the driver's while-writing read
     * ({@link InstanceFileSupport#readFileWhileWriting}): Docker holds a container's lock while its archive API
     * streams, which the unpack's own writes wait for.
     *
     * @param progress told the fraction of the archive's bytes written
     * @throws Violations a refusal before anything was written, or {@code files_archive_partial} naming what was
     */
    public @NonNull Archived extract(@NonNull FileRoot root, @NonNull String archivePath, @NonNull String folderPath,
                                     @NonNull ProgressSink progress) {
        Opened opened = open(root, WRITE);
        InstanceFilePath archive = opened.parse(archivePath);
        InstanceFilePath folder = opened.parse(folderPath);
        // The folder rule here, every entry's below (ArchiveUnpack): an unpack into a folder above one Hohenheim alone
        // writes never reaches into it.
        requireNotInManagedFolder(root, folder);
        long cap = maxArchiveBytes();
        InstanceFileSupport.Entry leaf = opened.walk(archive);
        requireReadableFile(leaf, cap);
        InstanceFileSupport.Entry into = opened.walk(folder);
        if (into == null) {
            // Said of the folder: "nothing at that path" read as if the archive were missing.
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_no_folder")
                .withArg("folder", folder.absolute()));
        }
        requireFolder(into);
        InstanceFileSupport files = opened.files();
        // Filled for a zip alone: a tar never passes through the controller's temporary folder.
        Path[] spool = {null};
        long[] written = {0};
        try {
            ArchiveUnpack.Probe probe = absolute -> {
                InstanceFileSupport.Entry there = statOrNull(files, opened.handle(), absolute);
                return there == null ? null : there.kind();
            };
            // The first pass: the format told by the first bytes, then a tar judged as it streams, a zip spooled.
            Judged judged = files.readFileThrough(opened.handle(), archive.absolute(), cap, body -> {
                BufferedInputStream in = new BufferedInputStream(body, 64 * 1024);
                in.mark(ArchiveFormat.HEAD_BYTES);
                ArchiveFormat told = ArchiveFormat.of(in.readNBytes(ArchiveFormat.HEAD_BYTES));
                in.reset();
                if (told == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_unknown"));
                }
                ArchiveUnpack unpack = new ArchiveUnpack(told, archiveLimits(), folder.absolute(),
                    files.keepsLinks(), files::takesName, managedPaths(root), managedFolders(root));
                if (!told.readsFromFileOnly()) {
                    return new Judged(unpack, told, unpack.check(limits -> told.read(kept(in), limits), probe));
                }
                requireSpoolRoom(Path.of(System.getProperty("java.io.tmpdir")), Objects.requireNonNull(leaf).size());
                spool[0] = Files.createTempFile("hohenheim-archive", ".part");
                try (OutputStream out = Files.newOutputStream(spool[0])) {
                    in.transferTo(out);
                }
                return new Judged(unpack, told, null);
            });
            ArchiveFormat format = judged.format();
            ArchiveUnpack unpack = judged.unpack();
            ArchiveUnpack.Pass pass = format.readsFromFileOnly()
                ? limits -> format.read(Objects.requireNonNull(spool[0]), limits) : null;
            ArchiveUnpack.Plan plan = judged.plan() != null ? judged.plan() : unpack.check(Objects.requireNonNull(pass),
                probe);
            // The room is reserved while the entries land, never under the site's lock: the files are counted again
            // and only then is the reservation given back, whether the unpack ended whole or part way.
            try {
                SiteFiles.Admitted admitted = opened.admit(root, plan.bytes(), 0);
                try {
                    if (pass != null) {
                        this.unpackInto(opened, folder, unpack.entries(plan, pass), plan, written, progress);
                    } else {
                        files.readFileWhileWriting(opened.handle(), archive.absolute(), cap, body -> {
                            this.unpackInto(opened, folder,
                                unpack.entries(plan, limits -> format.read(kept(body), limits)), plan, written,
                                progress);
                            return null;
                        });
                    }
                } finally {
                    admitted.changed();
                }
            } catch (IOException | RuntimeException partWay) {
                if (partWay instanceof Violations refused) {
                    throw refused;
                }
                Blast.log("FILES: an unpack into", folder.absolute(), "stopped part way:",
                    HohenheimViolations.reasonOf(partWay));
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_partial")
                    .withArg("bytes", written[0]).withArg("reason", FileFailure.of(partWay).words()));
            }
            return new Archived(plan.files(), plan.folders(), plan.links(), plan.leftOut(), plan.bytes(),
                plan.managed());
        } catch (IOException e) {
            throw failure(e);
        } finally {
            FileTrees.deleteQuietly(spool[0]);
            changed(root);
        }
    }

    /** The second pass of {@link #extract}: the admitted entries written, {@code written} told as they land. */
    private void unpackInto(@NonNull Opened opened, @NonNull InstanceFilePath folder,
                            ArchiveTree.@NonNull Reader entries, ArchiveUnpack.@NonNull Plan plan,
                            long @NonNull [] written, @NonNull ProgressSink progress) throws IOException {
        try (entries) {
            opened.files().unpack(opened.handle(), folder.absolute(), entries, opened.ownerLabels(), bytes -> {
                written[0] = bytes;
                progress.reportProgress(plan.bytes() == 0 ? 1 : (double) bytes / plan.bytes());
            });
        }
    }

    /** What the first pass of {@link #extract} found: the judge, the format, a streamed archive's plan. */
    private record Judged(@NonNull ArchiveUnpack unpack, @NonNull ArchiveFormat format,
                          ArchiveUnpack.@Nullable Plan plan) {}

    /**
     * A streamed file's body that a reader closing early leaves open: the envelope it comes in is proved to hold
     * nothing more after it.
     */
    private static @NonNull InputStream kept(@NonNull InputStream body) {
        return new FilterInputStream(body) {
            @Override
            public void close() {
                // The envelope's reader owns the stream.
            }
        };
    }

    /**
     * Refuses a spool of {@code bytes} into the controller's temporary folder that has no room for it, before a byte
     * of it is written.
     *
     * @throws Violations {@code files_spool_no_room} naming the room it needs and has, and where the folder is
     */
    private static void requireSpoolRoom(@NonNull Path folder, long bytes) throws IOException {
        long free = Files.getFileStore(folder).getUsableSpace();
        if (free < bytes) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_spool_no_room")
                .withArg("needed", bytes).withArg("free", free)
                .withArg("folder", folder.toAbsolutePath().toString()));
        }
    }

    /**
     * Packs one folder of the tree into a new archive beside its files, of the format its name ends in; what the
     * format cannot hold (a link in a zip, a device node anywhere) is left out and counted.
     *
     * @throws Violations {@code files_archive_name_unknown} for a name of no format, {@code files_exists} for a name
     *                    something holds already
     */
    public @NonNull Archived pack(@NonNull FileRoot root, @NonNull String folderPath, @NonNull String archivePath,
                                  @NonNull ProgressSink progress) {
        root.require(WRITE);
        Opened opened = resolveOpened(root);
        InstanceFilePath folder = opened.parse(folderPath);
        requireFolder(opened.walk(folder));
        ArchiveFormat format = ArchiveFormat.named(PosixPaths.nameOf(archivePath));
        if (format == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_name_unknown"));
        }
        // The target's own refusals before anything is read: contained, not managed, nothing there.
        fileTarget(opened, root, archivePath, false);
        long cap = maxArchiveBytes();
        Path packed = null;
        try {
            // The tree streams off the driver into the packed archive: the archive is the one copy spooled here, since
            // the write into the tree needs its size before its first byte.
            Path spooled = Files.createTempFile("hohenheim-packed", ".part");
            packed = spooled;
            Archived counted = opened.files().readTree(opened.handle(), folder.absolute(), cap, tree -> {
                int files = 0;
                int folders = 0;
                int links = 0;
                int leftOut = 0;
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(spooled))) {
                    ArchiveFormat.Writer writer = format.writer(out);
                    ArchiveTree.Entry entry;
                    while ((entry = tree.next()) != null) {
                        ArchiveTree.Entry kept = new ArchiveTree.Entry(entry.path(), entry.kind(), entry.size(),
                            entry.mode() & 0777, entry.modified(), entry.linkTarget());
                        if (!writer.add(kept, entry.kind() == Tar.Kind.FILE ? tree.body() : null)) {
                            leftOut++;
                            continue;
                        }
                        switch (entry.kind()) {
                            case FILE -> files++;
                            case DIRECTORY -> folders++;
                            case SYMLINK -> links++;
                            case HARDLINK, OTHER -> leftOut++;
                        }
                    }
                    writer.finish();
                }
                return new Archived(files, folders, links, leftOut, 0, List.of());
            });
            requireWithin(spooled, cap);
            long size = Files.size(spooled);
            writeFrom(opened, root, archivePath, spooled, false);
            progress.reportProgress(1);
            return new Archived(counted.files(), counted.folders(), counted.links(), counted.leftOut(), size,
                List.of());
        } catch (IOException e) {
            if (AsyncFailures.first(e, Http11.BodyCapExceededException.class) != null) {
                // The folder holds more than one archive may: said as the cap it outgrew, never an unnamed failure.
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_too_large").withArg("bytes", cap));
            }
            throw failure(e);
        } finally {
            FileTrees.deleteQuietly(packed);
        }
    }

    /** @throws Violations {@code files_not_found} or {@code files_not_a_directory} unless a real folder is there */
    private static void requireFolder(InstanceFileSupport.@Nullable Entry leaf) {
        if (leaf == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        if (leaf.kind() != FilesystemNodeKind.DIRECTORY) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_a_directory"));
        }
    }

    /**
     * The largest archive unpacked or packed, and one entry of it: what one archive may unpack in all. SFTP, the bulk
     * lane an archive comes in and goes out by, moves a file of any size (F45).
     */
    private static long maxArchiveBytes() {
        return ByteUnit.GIGABYTE.bytes(HohenheimSettings.positiveOrDefault(HohenheimSettings.Files.MAX_UNPACKED_GB));
    }

    /** What one archive may hold: its entries, one entry's bytes, all of them. */
    private static BoundedZip.@NonNull Limits archiveLimits() {
        return new BoundedZip.Limits(HohenheimSettings.positiveOrDefault(HohenheimSettings.Files.MAX_ARCHIVE_ENTRIES),
            maxArchiveBytes(), maxArchiveBytes());
    }

    // -- the shared preamble --------------------------------------------------

    /**
     * One verb's resolved instance: the capability already asked, the roots computed. The
     * driver lane and the containment walk are reached through it, so no verb can take the
     * one without the other.
     */
    private record Opened(@Nullable InstanceFileSupport support, @NonNull Handle source,
                          @NonNull Map<String, String> ownerLabels, @NonNull List<String> roots) {

        /** @return the handle the driver's verbs reach the files through, asked of the driver at its first use */
        @NonNull String handle() {
            return this.source.get();
        }

        @NonNull InstanceFilePath parse(@NonNull String path) {
            return InstanceFilePath.parseUnder(this.roots, path);
        }

        /** @throws Violations {@code files_unsupported} when the driver cannot browse */
        @NonNull InstanceFileSupport files() {
            if (this.support == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_unsupported"));
            }
            return this.support;
        }

        /**
         * Layer 3 of the containment argument for {@code target}, then lstat its leaf.
         *
         * @return the leaf, or null when nothing is there
         */
        InstanceFileSupport.@Nullable Entry walk(@NonNull InstanceFilePath target) {
            InstanceFileSupport files = files();
            if (!containedParents(files, handle(), target, this.roots)) {
                throw InstanceFilePath.refusedUnder(this.roots);
            }
            return statOrNull(files, handle(), target.absolute());
        }

        /**
         * {@link #walk}, except an ABSENT ancestor means nothing is there instead of a
         * refusal: a question about existence answers it, while a symlinked or
         * non-directory ancestor is still the one refusal.
         *
         * @return the leaf, or null when it or an ancestor is not there
         */
        InstanceFileSupport.@Nullable Entry lookup(@NonNull InstanceFilePath target) {
            InstanceFileSupport files = files();
            if (!containedParents(files, handle(), target, this.roots)) {
                return null;
            }
            return statOrNull(files, handle(), target.absolute());
        }

        /**
         * Refuses a write of {@code bytes} at the target that would take a site's files past their limit, else reserves
         * its room; an app's volumes are bounded by their host's own quota.
         *
         * @param replaced the size of the file the write replaces, 0 for none
         */
        SiteFiles.@NonNull Admitted admit(@NonNull FileRoot root, long bytes, long replaced) throws IOException {
            return switch (root) {
                case FileRoot.App app -> SiteFiles.Admitted.NONE;
                case FileRoot.Site site -> SiteFiles.requireRoom((StoredFileTree) files(), site.siteId(), bytes,
                    replaced);
                // A folder's room is its area's and its size limit's, which the filesystem enforces itself.
                case FileRoot.Folder folder -> SiteFiles.Admitted.NONE;
                case FileRoot.Backup backup -> throw new IOException("A backup is read only");
            };
        }

        /**
         * Admits a change at the target that adds no bytes (a rename, a delete, a folder, a mode or a time): a site's
         * files pass THE gate (SiteFiles.admitChange) and are held as changing until it ends; an app's need none.
         */
        SiteFiles.@NonNull Admitted change(@NonNull FileRoot root) {
            return switch (root) {
                case FileRoot.App app -> SiteFiles.Admitted.NONE;
                case FileRoot.Site site -> SiteFiles.admitChange(site.siteId());
                case FileRoot.Folder folder -> SiteFiles.Admitted.NONE;
                case FileRoot.Backup backup -> throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS
                    .of("borg_browse_read_only"));
            };
        }
    }

    @FunctionalInterface
    private interface Put {
        void write() throws IOException;
    }

    /**
     * Where a whole-file write lands: the contained target and the mode it keeps.
     *
     * @param owner the app whose file Hohenheim owns a part of at the path, null for any other file: the owner's write
     *              of it carries Hohenheim's keys ({@link OwnedFileParts#ownersWrite})
     * @param leaf  the regular file already there, null for none
     */
    private record FileTarget(@NonNull Opened opened, @NonNull InstanceFilePath path, @NonNull String mode,
                              @Nullable Row owner, InstanceFileSupport.@Nullable Entry leaf) {

        /**
         * Writes the file through {@code put} on room admitted for it; a failed write has the files counted again
         * before its room is given back.
         */
        void put(FileRoot root, long bytes, Put put) throws IOException {
            // A refusal of the room is no write: only a write that may have landed counts the files again.
            SiteFiles.Admitted admitted = opened.admit(root, bytes, leaf == null ? 0 : leaf.size());
            try {
                put.write();
            } catch (IOException | RuntimeException | Error failure) {
                admitted.changed();
                throw failure;
            }
            admitted.landed();
        }
    }

    /**
     * The shared preamble of both write lanes, the capability already asked: contained, not managed (a file
     * Hohenheim owns only a part of is written, its keys carried), and a regular file when something is there (whose
     * mode it keeps).
     *
     * @param replace false when an existing file refuses
     */
    private @NonNull FileTarget fileTarget(@NonNull Opened opened, @NonNull FileRoot root,
                                           @NonNull String requestedPath, boolean replace) {
        InstanceFilePath target = opened.parse(requestedPath);
        // A folder Hohenheim alone writes takes no write, a file it owns a part of included.
        requireNotInManagedFolder(root, target);
        Row owner = ownerOfPart(root, target);
        if (owner == null) {
            requireNotManaged(root, target);
        }
        InstanceFileSupport.Entry leaf = opened.walk(target);
        if (leaf == null) {
            return new FileTarget(opened, target, root.newFileMode(), owner, null);
        }
        if (leaf.kind() != FilesystemNodeKind.FILE) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_a_file"));
        }
        if (!replace) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_exists"));
        }
        return new FileTarget(opened, target, leaf.mode(), owner, leaf);
    }

    /** @return the app whose file at the path Hohenheim owns a part of, null for any other path */
    private static @Nullable Row ownerOfPart(@NonNull FileRoot root, @NonNull InstanceFilePath target) {
        if (!(root instanceof FileRoot.App app)) {
            return null;
        }
        Row instance = Models.get(InstanceModel.class).findById(app.instanceId());
        return instance != null && OwnedFileParts.partAt(instance, target.absolute()) != null ? instance : null;
    }

    /** An existing entry a write changes: WRITE asked, contained, not managed, never a volume root. */
    private record ExistingTarget(@NonNull Opened opened, @NonNull InstanceFilePath path,
                                  InstanceFileSupport.@NonNull Entry leaf) {}

    /** @return the existing entry at the path of a tree already opened for WRITE */
    private @NonNull ExistingTarget existingTarget(@NonNull Opened opened, @NonNull FileRoot root,
                                                   @NonNull String requestedPath) {
        InstanceFilePath target = opened.parse(requestedPath);
        requireNotManaged(root, target);
        if (target.isVolumeRoot()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_volume_root"));
        }
        InstanceFileSupport.Entry leaf = opened.walk(target);
        if (leaf == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        return new ExistingTarget(opened, target, leaf);
    }

    /** {@link #existingTarget}, never a link: the entry whose attributes change. */
    private @NonNull ExistingTarget attributeTarget(@NonNull Opened opened, @NonNull FileRoot root,
                                                    @NonNull String requestedPath) {
        ExistingTarget target = existingTarget(opened, root, requestedPath);
        FilesystemNodeKind kind = target.leaf().kind();
        if (kind != FilesystemNodeKind.FILE && kind != FilesystemNodeKind.DIRECTORY) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_link_refused"));
        }
        return target;
    }

    /** Ask {@code capability} on the SERVICE, then resolve the tree and its browse roots. */
    private @NonNull Opened open(@NonNull FileRoot root, @NonNull String capability) {
        root.require(capability);
        return resolveOpened(root);
    }

    /**
     * The resolve half of {@link #open}, for a verb that asked its capability itself.
     *
     * AIDEV-NOTE: an application runs nothing itself, so its files are its serving release's mounts (the release
     * binds the application's volumes); the capability, the managed paths and the activity stay on the application.
     *
     * AIDEV-NOTE: BOTH mount maps, because a spec has two and they are not alternatives:
     * {@code volumes()} is the driver-managed named volume (docker_container, database,
     * stack service) and {@code binds()} is the Hohenheim-owned host directory under the
     * volume root (workspace, application -- see {@code InstanceVolumes}). Reading only
     * the first left every WORKSPACE with an empty root set, which is the one kind whose
     * whole point is browsing its own files.
     *
     * AIDEV-NOTE: the handle is the driver's {@code browsableHandle}: the workload itself while it runs with every
     * folder its spec mounts (a folder declared since its create is none of its mounts), else its files sibling on
     * the same volumes as the same user, so a stopped app, or one made but never started, is
     * browsed and filled (an import before the first start) with files owned as the workload owns them. An
     * application nothing serves has no workload to stand beside and still refuses {@code app_not_serving}.
     *
     * AIDEV-NOTE: a site's files are its stored tree ({@link SiteFiles}), one root "/" with no owner labels: no
     * container holds them, so nothing but this service writes there.
     *
     * AIDEV-NOTE: a driver that {@code browsesWholeTree} (an Incus guest, a whole system) is ONE root "/" on the
     * workload itself, stopped or running: its daemon reaches a stopped guest's files with no sibling.
     *
     * AIDEV-NOTE: a shared folder's files are ONE root "/" reached through its area's operations
     * ({@link SharedFolders#filesOf}), its place on the server the handle; no container holds them.
     *
     * @throws Violations {@code app_not_serving} for an application nothing serves, {@code site_files_off} for a site
     *                    that serves no files of its own
     */
    private @NonNull Opened resolveOpened(@NonNull FileRoot root) {
        return switch (root) {
            case FileRoot.App app -> {
                InstanceService.Resolved resolved = this.instances.resolve(
                    ApplicationReleases.requireWorkloadIdOf(app.instanceId()));
                List<String> mounted = new ArrayList<>(resolved.spec().volumes().values());
                mounted.addAll(resolved.spec().binds().values());
                InstanceFileSupport files = resolved.runtime() instanceof InstanceFileSupport support ? support : null;
                InstanceSpec spec = resolved.spec();
                // Asked at the first verb that touches the files, so knowing the roots never opens a sibling.
                Handle handle = files == null || files.browsesWholeTree() || mounted.isEmpty()
                    ? Handle.of(spec.handle()) : new Handle(() -> {
                    try {
                        return files.browsableHandle(spec);
                    } catch (IOException e) {
                        throw failure(e);
                    }
                });
                // A whole system (an Incus guest) is browsed from its own root, whatever volumes it declares.
                List<String> roots = files != null && files.browsesWholeTree() ? List.of(InstanceFilePath.TREE_ROOT)
                    : sortedRoots(mounted);
                yield new Opened(files, handle, spec.ownerLabels(), roots);
            }
            case FileRoot.Site site -> new Opened(SiteFiles.treeOf(site.siteId()),
                Handle.of(SiteFiles.prefixOf(site.siteId())),
                Map.of(), List.of(InstanceFilePath.TREE_ROOT));
            case FileRoot.Folder folder -> {
                SharedFolders.Files files = SharedFolders.filesOf(folder.folderId());
                yield new Opened(files.tree(), Handle.of(files.place()), Map.of(), List.of(InstanceFilePath.TREE_ROOT));
            }
            case FileRoot.Backup backup -> {
                Row row = Models.get(InstanceBackupModel.class).findById(backup.backupId());
                if (row == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
                }
                BorgBackupTree tree;
                List<String> roots;
                try {
                    tree = BorgBackupTree.of(row);
                    roots = tree.roots();
                } catch (IOException unread) {
                    throw failure(unread);
                }
                yield new Opened(tree, Handle.of(tree.handle()), Map.of(), roots);
            }
        };
    }

    /** A handle asked of the driver once, at its first use, for one verb. */
    private static final class Handle {

        private final @NonNull Supplier<String> ask;
        private @Nullable String asked;

        Handle(@NonNull Supplier<String> ask) {
            this.ask = ask;
        }

        static @NonNull Handle of(@NonNull String handle) {
            Handle known = new Handle(() -> handle);
            known.asked = handle;
            return known;
        }

        @NonNull String get() {
            if (this.asked == null) {
                this.asked = this.ask.get();
            }
            return this.asked;
        }
    }

    /** Forgets what a site's files were counted at, after a change to them. */
    private static void changed(@NonNull FileRoot root) {
        if (root instanceof FileRoot.Site site) {
            SiteFiles.forget(site.siteId());
        }
    }

    // -- containment ----------------------------------------------------------

    /**
     * Layer 3 of the containment argument: LSTAT every ancestor from the volume root down
     * to the leaf's parent and require a real DIRECTORY. One symlink anywhere in that
     * chain and the daemon would resolve our string to a path we never named.
     *
     * @return false when an ancestor is simply absent, which {@link Opened#walk} refuses
     *         like any other failed walk and {@link Opened#lookup} answers as "not there"
     * @param roots the app's volume roots, which the refusal names
     * @throws Violations {@code files_path_refused} -- the SAME refusal a lexically bad
     *         path gets, so the walk reveals nothing about what is where
     */
    private static boolean containedParents(@NonNull InstanceFileSupport files,
                                            @NonNull String handle,
                                            @NonNull InstanceFilePath target,
                                            @NonNull List<String> roots) {
        List<InstanceFilePath> chain = target.chainFromRoot();
        for (int i = 0; i < chain.size() - 1; i++) {
            InstanceFileSupport.Entry entry = statOrNull(files, handle, chain.get(i).absolute());
            if (entry == null) {
                return false;
            }
            if (entry.kind() != FilesystemNodeKind.DIRECTORY) {
                throw InstanceFilePath.refusedUnder(roots);
            }
        }
        return true;
    }

    /** @return the lstat, or null when the path is simply not there */
    private static InstanceFileSupport.Entry statOrNull(@NonNull InstanceFileSupport files,
                                                        @NonNull String handle,
                                                        @NonNull String path) {
        try {
            return files.stat(handle, path);
        } catch (FileNotFoundException absent) {
            return null;
        } catch (IOException e) {
            throw failure(e);
        }
    }

    // -- the managed-config-file boundary -------------------------------------

    /**
     * Container paths a declared {@link InstanceFileModel} row in force owns ({@link OwnedFileParts#inForce}: a Paper
     * file of a Fabric server is none). Deploy re-stages every one of them from the database, so a hand edit here
     * would be silently reverted at the next start -- the exact "a step does less than it claims" shape. They are
     * surfaced read-only and edited through the Provisioning tab instead; a file Hohenheim owns only a part of is
     * the owner's to write ({@link #fileTarget}).
     */
    private static @NonNull Set<String> managedPaths(@NonNull FileRoot root) {
        Set<String> paths = new LinkedHashSet<>();
        if (!(root instanceof FileRoot.App app)) {
            // A site's stored files carry no declared configuration file.
            return paths;
        }
        List<Row> rows = Models.get(InstanceFileModel.class).findByInstanceId(app.instanceId());
        Row instance = rows.isEmpty() ? null : Models.get(InstanceModel.class).findById(app.instanceId());
        for (Row file : instance == null ? rows : OwnedFileParts.inForce(instance, rows)) {
            String path = file.get(InstanceFileModel.CONTAINER_PATH);
            if (path != null && !path.isEmpty()) {
                paths.add(path);
            }
        }
        return paths;
    }

    /** Refuse a change at or below a folder Hohenheim alone writes ({@link #managedFolders}). */
    private static void requireNotInManagedFolder(@NonNull FileRoot root, @NonNull InstanceFilePath target) {
        for (String folder : managedFolders(root)) {
            if (target.absolute().equals(folder) || target.absolute().startsWith(folder + "/")) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_managed_volume")
                    .withArg("folder", folder));
            }
        }
    }

    /**
     * @return where the app mounts the folders Hohenheim alone writes ({@code InstanceVolumeModel.MANAGED}): read in
     *         the file manager and over SFTP, never changed there
     */
    private static @NonNull List<String> managedFolders(@NonNull FileRoot root) {
        List<String> folders = new ArrayList<>();
        if (root instanceof FileRoot.App app) {
            for (Row volume : Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(app.instanceId()))
                    .where(InstanceVolumeModel.MANAGED.eq(true)).all()) {
                String path = volume.get(InstanceVolumeModel.CONTAINER_PATH);
                if (path != null && !path.isBlank()) {
                    folders.add(path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1)
                        : path);
                }
            }
        }
        return folders;
    }

    /**
     * Refuse a mutation that would touch a managed path: the path itself, or a DIRECTORY
     * above one (renaming or deleting {@code /data} takes {@code /data/app.conf} with it).
     *
     * AIDEV-NOTE: the ancestor half is its own key ({@code files_managed_ancestor}) because
     * "that file is managed" would be untrue about a directory. Comparing on a trailing
     * {@code /} keeps {@code /data/app} from claiming {@code /data/app.conf}.
     */
    private static void requireNotManaged(@NonNull FileRoot root, @NonNull InstanceFilePath target) {
        requireNotInManagedFolder(root, target);
        // The trailing "/" keeps /data/app from claiming /data/app.conf.
        String prefix = target.absolute().endsWith("/") ? target.absolute() : target.absolute() + "/";
        for (String folder : managedFolders(root)) {
            if (folder.startsWith(prefix)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_managed_volume_inside")
                    .withArg("folder", folder));
            }
        }
        Set<String> managed = managedPaths(root);
        if (managed.contains(target.absolute())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_managed_config"));
        }
        for (String path : managed) {
            if (path.startsWith(prefix)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_managed_ancestor"));
            }
        }
    }

    // -- plumbing -------------------------------------------------------------

    /** Deepest root first, so a nested volume claims its own paths before its parent does. */
    private static @NonNull List<String> sortedRoots(@NonNull List<String> mounted) {
        List<String> roots = new ArrayList<>(InstanceFilePath.rootsOf(mounted));
        roots.sort(Comparator.comparingInt(String::length).reversed().thenComparing(root -> root));
        return roots;
    }

    /** UTF-8 text convenience for the editor surfaces. */
    public @NonNull String readText(@NonNull FileRoot root, @NonNull String path) {
        return new String(this.read(root, path), StandardCharsets.UTF_8);
    }

    /**
     * The UTF-8 text of the regular file at a path, for a reader that takes nothing else.
     *
     * @return the text, null when nothing, no regular file (a link, a folder) or one past {@code maxBytes} is there
     * @throws Violations as {@link #stat} and {@link #read} refuse
     */
    public @Nullable String fileText(@NonNull FileRoot root, @NonNull String path, long maxBytes) {
        Entry found = this.stat(root, path);
        return found == null || !"FILE".equals(found.kind()) || found.size() > maxBytes ? null
            : this.readText(root, path);
    }

    private static int maxEntries() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Files.MAX_ENTRIES);
    }

    /** The cap on ONE file, in both directions. */
    public static long maxFileBytes() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Files.MAX_FILE_KB) * 1024L;
    }

    /**
     * Map a driver failure onto a named refusal. A workload that cannot be reached by exec
     * right now gets its OWN key, because "your server is stopped" and "something broke"
     * are different things an operator must be able to tell apart.
     *
     * AIDEV-NOTE: the driver's own text names the container and quotes a shell's error, so it goes to the log and
     * never into the answer a person or an assistant reads.
     */
    private static @NonNull Violations failure(@NonNull IOException error) {
        if (error instanceof DockerInstanceRuntime.WorkloadLacksToolsException) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_workload_lacks_tools"));
        }
        if (error instanceof DockerInstanceRuntime.WorkloadNotBrowsableException) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_workload_not_browsable"));
        }
        if (error instanceof BorgLists.BeingRead reading) {
            return Violations.ofForm(reading.words());
        }
        if (error instanceof BorgLists.NotRead failed) {
            return Violations.ofForm(failed.body());
        }
        Violations unreachable = GuestUnreachable.refusalOf(error);
        if (unreachable != null) {
            return unreachable;
        }
        if (error instanceof InstanceFileSupport.CutShort cut) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_write_cut_short")
                .withArg("landed", cut.landed()).withArg("bytes", cut.size()));
        }
        if (error instanceof InstanceFileSupport.NoRoom full) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_write_no_room")
                .withArg("free", full.free()).withArg("bytes", full.size()));
        }
        if (error instanceof DockerInstanceRuntime.NewFileCutShort cut) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_write_cut_short_new")
                .withArg("landed", cut.landed()).withArg("bytes", cut.size()));
        }
        if (error instanceof DockerInstanceRuntime.StoppedReplaceRefused) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_write_stopped_replace"));
        }
        if (error instanceof DockerInstanceRuntime.FolderAtTarget) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_a_file"));
        }
        if (error instanceof StoredFileTree.InvalidName) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_tree_path_refused"));
        }
        if (error instanceof FileNotFoundException) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        Blast.log("FILES: the operation failed:", HohenheimViolations.reasonOf(error));
        return Violations.ofForm(FileFailure.of(error).words());
    }
}
