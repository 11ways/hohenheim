package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import be.elevenways.zenit.sftp.server.SftpEntry;
import be.elevenways.zenit.sftp.server.SftpMount;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * One tree's files as an SFTP tree, for one request (an app's volumes, a site's stored files): every verb is the file
 * manager's own ({@link InstanceFiles} reads, {@link FileVerbs} changes), so the same checks, path containment and
 * activity verbs apply as on the Files tab.
 *
 * AIDEV-NOTE: an SFTP path IS the container path (/data/world/level.dat), so the activity rows and refusals name the
 * same paths the browser does. The directories ABOVE the volume roots ("/", "/var" for a root at /var/lib/mysql) are
 * virtual: they list the next step towards each root and nothing else, and every change there is refused by
 * {@link InstanceFilePath}'s one refusal, because they lie outside every volume.
 *
 * AIDEV-NOTE: the service's capability refusals ({@code instance_not_permitted}, {@code site_files_not_permitted})
 * reach the client as PERMISSION_DENIED in their own words; every other refusal is a worded failure, in the words a
 * tool's caller reads ({@link McpToolSurface#forTool}): a file-transfer client has no screen, so a refusal pointing at
 * a tab ("the proxy's Backends tab") names the tool that does it instead. A site's tree has the one root "/", so no
 * directory of it is virtual.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
final class InstanceSftpMount implements SftpMount {

    /** The modes the virtual directories above the volume roots report. */
    private static final String VIRTUAL_MODE = "0755";

    private final @NonNull FileRoot root;
    private final InstanceFiles files;
    private final FileVerbs verbs;
    private final long maxFileBytes;

    InstanceSftpMount(@NonNull FileRoot root, @NonNull InstanceFiles files, @NonNull FileVerbs verbs,
                      long maxFileBytes) {
        this.root = root;
        this.files = files;
        this.verbs = verbs;
        this.maxFileBytes = maxFileBytes;
    }

    @Override
    public @NonNull List<SftpEntry> list(@NonNull String path) {
        return refusing(() -> {
            List<String> virtual = this.virtualChildren(path);
            if (virtual != null) {
                List<SftpEntry> entries = new ArrayList<>(virtual.size());
                for (String name : virtual) {
                    entries.add(virtualEntry(name));
                }
                return entries;
            }
            List<SftpEntry> entries = new ArrayList<>();
            for (InstanceFiles.Entry entry : this.files.list(this.root, path).entries()) {
                entries.add(entryOf(entry));
            }
            return entries;
        });
    }

    @Override
    public @Nullable SftpEntry stat(@NonNull String path) {
        return refusing(() -> {
            if (this.virtualChildren(path) != null) {
                return virtualEntry(PosixPaths.nameOf(path));
            }
            InstanceFiles.Entry entry = this.files.stat(this.root, path);
            return entry == null ? null : entryOf(entry);
        });
    }

    @Override
    public long readTo(@NonNull String path, @NonNull Path spool, long maxBytes) {
        return refusing(() -> this.files.readTo(this.root, path, spool, maxBytes));
    }

    @Override
    public void writeFrom(@NonNull String path, @NonNull Path spool, boolean replace) {
        refusing(() -> {
            this.verbs.uploadFrom(this.root, path, spool, replace, this.maxFileBytes);
            return null;
        });
    }

    @Override
    public void makeDirectory(@NonNull String path) {
        refusing(() -> {
            this.verbs.makeDirectory(this.root, path);
            return null;
        });
    }

    @Override
    public void rename(@NonNull String from, @NonNull String to) {
        refusing(() -> {
            this.verbs.rename(this.root, from, to);
            return null;
        });
    }

    @Override
    public void delete(@NonNull String path) {
        refusing(() -> {
            this.verbs.delete(this.root, path);
            return null;
        });
    }

    @Override
    public void setMode(@NonNull String path, @NonNull String octal) {
        refusing(() -> {
            this.files.setMode(this.root, path, octal);
            return null;
        });
    }

    @Override
    public void setModified(@NonNull String path, long epochSeconds) {
        refusing(() -> {
            this.files.setModified(this.root, path, epochSeconds);
            return null;
        });
    }

    /**
     * The names one step below a virtual directory towards the volume roots.
     *
     * @return null when {@code path} is no virtual directory (inside a volume, or outside every root's way)
     */
    private @Nullable List<String> virtualChildren(@NonNull String path) {
        List<String> roots = this.files.volumeRoots(this.root);
        String prefix = "/".equals(path) ? "/" : path + "/";
        Set<String> children = new LinkedHashSet<>();
        for (String root : roots) {
            if (root.equals(path) || path.startsWith(root + "/")) {
                return null;
            }
            if (root.startsWith(prefix)) {
                String rest = root.substring(prefix.length());
                int slash = rest.indexOf('/');
                children.add(slash < 0 ? rest : rest.substring(0, slash));
            }
        }
        if (children.isEmpty() && !"/".equals(path)) {
            return null;
        }
        return children.stream().sorted().toList();
    }

    private static @NonNull SftpEntry virtualEntry(@NonNull String name) {
        return new SftpEntry(name, FilesystemNodeKind.DIRECTORY, 0, 0, VIRTUAL_MODE);
    }

    private static @NonNull SftpEntry entryOf(InstanceFiles.@NonNull Entry entry) {
        return new SftpEntry(entry.name(), FilesystemNodeKind.valueOf(entry.kind()), entry.size(), entry.modified(),
            entry.mode(), entry.owner());
    }


    /**
     * Runs one file-manager call, turning the capability refusal into the permission refusal SFTP reports and every
     * other refusal into the words a tool's caller reads.
     *
     * AIDEV-NOTE: the violation's key is compared with {@link HohenheimRefusalReason#code()}, which IS the key the
     * service gates throw ({@code OperationGates}), so the mapping reads the refusal's home instead of a literal.
     */
    private static <T> T refusing(@NonNull Supplier<T> call) {
        try {
            return call.get();
        } catch (Violations refused) {
            List<Violation> worded = new ArrayList<>();
            for (Violation violation : refused) {
                String key = violation.message().key();
                if (HohenheimRefusalReason.INSTANCE_NOT_PERMITTED.code().equals(key)
                        || HohenheimRefusalReason.SITE_FILES_NOT_PERMITTED.code().equals(key)) {
                    throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED,
                        "The file manager refused the capability this SFTP request needs", violation.message());
                }
                worded.add(new Violation(violation.fieldName(), violation.path(), violation.value(),
                    McpToolSurface.forTool(violation.message()), violation.subject(), violation.proposal()));
            }
            throw new Violations(worded);
        }
    }
}
