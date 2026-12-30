package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.server.docker.DockerStreamConnection;
import be.elevenways.hohenheim.server.docker.DockerStreamTransport;
import be.elevenways.hohenheim.server.docker.DockerTransport;
import be.elevenways.hohenheim.server.docker.PinnedImages;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.dry.Dry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * A hermetic container FILESYSTEM behind the Docker Engine API: container inspect, the
 * archive endpoints (HEAD lstat, GET single-file tar, PUT tar extraction) and the exec lane
 * the file manager's constant scripts ride -- over BOTH transport faces, so the real
 * {@code DockerClient} and {@code DockerInstanceRuntime} run unmodified against it.
 *
 * AIDEV-NOTE: a separate fake from {@link FakeDockerDaemon} on purpose: that one models the
 * release tier's container lifecycle and streams no more than an exec's output; this one
 * models only what the file lane touches. Like the daemon it resolves an INTERMEDIATE
 * symlink component and reports the result as an ordinary file (the behaviour the
 * containment walk exists for), and it can be told to answer a read with a tar the
 * container authored ({@link #answerArchive}), which is how the host-read races are staged.
 * Every mutating act lands in {@link #calls()}, so a refusal can be proven to have written
 * nothing.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public final class FakeContainerFiles implements DockerTransport, DockerStreamTransport {

    /** What one node of the fake filesystem is. */
    public enum Kind { FILE, DIRECTORY, SYMLINK }

    /** One node; content for files, target for links. */
    public static final class Node {
        final @NonNull Kind kind;
        byte @NonNull [] content;
        final @NonNull String target;
        int mode;
        @NonNull String owner = "0:0";

        Node(@NonNull Kind kind, byte @NonNull [] content, @NonNull String target, int mode) {
            this.kind = kind;
            this.content = content;
            this.target = target;
            this.mode = mode;
        }
    }

    private @NonNull String handle;
    private @NonNull Map<String, String> labels;
    /** Whether the code under test creates the one container, naming it ({@link #createdByCaller}). */
    private boolean createdByCaller;
    private @Nullable Map<String, Object> createBody;
    private boolean removed;
    private final TreeMap<String, Node> nodes = new TreeMap<>();
    private final List<String> calls = new ArrayList<>();
    private final List<String> targets = new ArrayList<>();
    private final Map<String, byte[]> answers = new LinkedHashMap<>();
    private final Map<String, List<String>> execs = new LinkedHashMap<>();
    private final List<String> lastPutEntries = new ArrayList<>();
    /** Exited containers the daemon lists beside the one container, by name, with their labels. */
    private final Map<String, Map<String, String>> exited = new LinkedHashMap<>();
    private int execCounter;
    /** Whether the next archive upload lands with its first file that holds anything altered ({@link #alterNextPut}). */
    private boolean alterNextPut;
    /** The user ("uid:gid") the container runs as, as the daemon resolves it for an archive put with copyUIDGID. */
    private @NonNull Supplier<String> runUser = () -> "0:0";
    /** The paths the container's folders and volumes are mounted at ({@link #mounting}). */
    private @NonNull List<String> mounts = List.of();
    /** The bytes the next upload's first file keeps, -1 for all ({@link #shortenNextPut}). */
    private long shortenNextPut = -1;
    /** What df prints as free where any path is, in bytes ({@link #roomIs}); plenty unless a journey says otherwise. */
    private long room = Long.MAX_VALUE / 4096;
    /** Whether the container runs no command: every exec is answered 409, as the daemon answers a stopped one's. */
    private boolean stopped;
    /** A folder the next rename finds made at its target just before it runs ({@link #folderAtNextMove}). */
    private boolean folderAtNextMove;

    public FakeContainerFiles(@NonNull String handle, @NonNull Map<String, String> labels) {
        this.handle = handle;
        this.labels = Map.copyOf(labels);
        this.nodes.put("/", new Node(Kind.DIRECTORY, new byte[0], "", 0755));
    }

    /**
     * A daemon whose ONE container the code under test creates, starts and removes itself (a short-lived helper):
     * the create names it and carries its labels, and the filesystem is what that container's binds hold, kept
     * from one such container to the next as a bound host directory is.
     */
    public static @NonNull FakeContainerFiles createdByCaller() {
        FakeContainerFiles daemon = new FakeContainerFiles("", Map.of());
        daemon.createdByCaller = true;
        return daemon;
    }

    /** The body of the last container create, or null when none was asked. */
    public synchronized @Nullable Map<String, Object> lastCreate() {
        return this.createBody;
    }

    /** The container runs as the user ("uid:gid") this gives, as the daemon resolves it from its image or create. */
    public synchronized @NonNull FakeContainerFiles runsAs(@NonNull Supplier<String> user) {
        this.runUser = user;
        return this;
    }

    /**
     * The container was made with folders or volumes at these paths, as the daemon's inspect lists them; a workload
     * lacking one its record mounts is browsed through its files sibling instead (DockerInstanceRuntime.browsableHandle).
     */
    public synchronized @NonNull FakeContainerFiles mounting(@NonNull String... targets) {
        this.mounts = List.of(targets);
        return this;
    }

    // -- scripting ------------------------------------------------------------

    public synchronized @NonNull FakeContainerFiles directory(@NonNull String path) {
        this.nodes.put(path, new Node(Kind.DIRECTORY, new byte[0], "", 0755));
        return this;
    }

    /** Scripts a directory owned by {@code owner} ("uid:gid"), as stat prints it. */
    public synchronized @NonNull FakeContainerFiles directory(@NonNull String path, @NonNull String owner) {
        directory(path);
        this.nodes.get(path).owner = owner;
        return this;
    }

    public synchronized @NonNull FakeContainerFiles file(@NonNull String path, @NonNull String text) {
        return file(path, text.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized @NonNull FakeContainerFiles file(@NonNull String path, byte @NonNull [] content) {
        this.nodes.put(path, new Node(Kind.FILE, content, "", 0644));
        return this;
    }

    /** Scripts the owner ("uid:gid") and mode of what is at the path, as stat prints them. */
    public synchronized @NonNull FakeContainerFiles owned(@NonNull String path, @NonNull String owner, int mode) {
        Node node = this.nodes.get(path);
        node.owner = owner;
        node.mode = mode;
        return this;
    }

    /** @return the permission bits of what is at the path, -1 for nothing */
    public synchronized int modeOf(@NonNull String path) {
        Node node = this.nodes.get(path);
        return node == null ? -1 : node.mode;
    }

    public synchronized @NonNull FakeContainerFiles symlink(@NonNull String path, @NonNull String target) {
        this.nodes.put(path, new Node(Kind.SYMLINK, new byte[0], target, 0777));
        return this;
    }

    /** Answer the next archive READ of {@code path} with this raw tar instead of the file. */
    public synchronized void answerArchive(@NonNull String path, byte @NonNull [] tar) {
        this.answers.put(path, tar);
    }

    /** Re-label the container (a same-named FOREIGN container). */
    public synchronized void relabel(@NonNull Map<String, String> labels) {
        this.labels = Map.copyOf(labels);
    }

    /** An exited container beside the one container, as a helper whose removal failed leaves one behind. */
    public synchronized @NonNull FakeContainerFiles exited(@NonNull String name, @NonNull Map<String, String> labels) {
        this.exited.put(name, Map.copyOf(labels));
        return this;
    }

    /** @return the names of the exited containers still on the daemon */
    public synchronized @NonNull List<String> exitedNames() {
        return List.copyOf(this.exited.keySet());
    }

    /** The node's content as text, or null when absent or not a file. */
    public synchronized @Nullable String text(@NonNull String path) {
        Node node = this.nodes.get(path);
        return node == null || node.kind != Kind.FILE
            ? null : new String(node.content, StandardCharsets.UTF_8);
    }

    public synchronized boolean exists(@NonNull String path) {
        return this.nodes.containsKey(path);
    }

    /** @return what kind of node is at the path, null for nothing */
    public synchronized @Nullable Kind kindOf(@NonNull String path) {
        Node node = this.nodes.get(path);
        return node == null ? null : node.kind;
    }

    /** @return the bytes of the file at the path, null when absent or not a file */
    public synchronized byte @Nullable [] bytesOf(@NonNull String path) {
        Node node = this.nodes.get(path);
        return node == null || node.kind != Kind.FILE ? null : node.content.clone();
    }

    /** @return what the link at the path names, as it was written; null when no link is there */
    public synchronized @Nullable String linkOf(@NonNull String path) {
        Node node = this.nodes.get(path);
        return node == null || node.kind != Kind.SYMLINK ? null : node.target;
    }

    /** @return whether anything is below the folder at the path */
    public synchronized boolean holdsAnythingUnder(@NonNull String path) {
        String below = path + "/";
        String next = this.nodes.ceilingKey(below);
        return next != null && next.startsWith(below);
    }

    /**
     * Takes the folder at the path and everything under it out of this filesystem: what a volume mounted there
     * holds, which goes with the volume and not with the container.
     *
     * @return the nodes by their path below the folder, the folder itself under {@code ""}
     */
    public synchronized @NonNull Map<String, Node> takeUnder(@NonNull String path) {
        Map<String, Node> taken = new TreeMap<>();
        Node root = this.nodes.remove(path);
        if (root != null) {
            taken.put("", root);
        }
        String below = path + "/";
        this.nodes.tailMap(below, true).entrySet().removeIf(entry -> {
            if (!entry.getKey().startsWith(below)) {
                return false;
            }
            taken.put(entry.getKey().substring(path.length()), entry.getValue());
            return true;
        });
        return taken;
    }

    /** @return what {@link #takeUnder} would take, the folder kept as it is: a second mount's view of one volume */
    public synchronized @NonNull Map<String, Node> copyUnder(@NonNull String path) {
        Map<String, Node> copied = new TreeMap<>();
        Node root = this.nodes.get(path);
        if (root != null) {
            copied.put("", root);
        }
        String below = path + "/";
        this.nodes.tailMap(below, true).forEach((name, node) -> {
            if (name.startsWith(below)) {
                copied.put(name.substring(path.length()), node);
            }
        });
        return copied;
    }

    /**
     * Mounts what a volume holds ({@link #takeUnder}) at the path, in place of whatever was there; a volume that holds
     * nothing yet shows a fresh root folder.
     */
    public synchronized @NonNull FakeContainerFiles putUnder(@NonNull String path, @NonNull Map<String, Node> held) {
        this.takeUnder(path);
        ensureParents(path);
        this.nodes.put(path, held.getOrDefault("", new Node(Kind.DIRECTORY, new byte[0], "", 0755)));
        held.forEach((below, node) -> {
            if (!below.isEmpty()) {
                this.nodes.put(path + below, node);
            }
        });
        return this;
    }

    public synchronized @Nullable String ownerOf(@NonNull String path) {
        Node node = this.nodes.get(path);
        return node == null ? null : node.owner;
    }

    /** Every mutating act, in order: {@code put:<path>}, {@code exec:<verb> <path>}. */
    public synchronized @NonNull List<String> calls() {
        return List.copyOf(this.calls);
    }

    /** Every request target seen, in order (the raw request-line target). */
    public synchronized @NonNull List<String> targets() {
        return List.copyOf(this.targets);
    }

    /** The entry names the last archive PUT carried. */
    public synchronized @NonNull List<String> lastPutEntries() {
        return List.copyOf(this.lastPutEntries);
    }

    /**
     * The next archive upload lands with the first file that holds anything altered in its first byte, its size, owner
     * and mode as sent, as a disk that wrote other bytes leaves it.
     */
    public synchronized void alterNextPut() {
        this.alterNextPut = true;
    }

    /**
     * The next archive upload lands with its first file holding only its first {@code bytes} bytes and is answered as
     * a success, as a daemon leaves what arrived of a stream cut short.
     */
    public synchronized void shortenNextPut(long bytes) {
        this.shortenNextPut = bytes;
    }

    /** The filesystem under every path has this many bytes free from now on, as df reads it inside the container. */
    public synchronized void roomIs(long bytes) {
        this.room = bytes;
    }

    /** The container runs no command from now on (stopped), or runs them again; its archive face still answers. */
    public synchronized void stopped(boolean stopped) {
        this.stopped = stopped;
    }

    /**
     * The next rename finds a folder made at its target just before it moves, as another writer leaves one between a
     * caller's check of the target and the move.
     */
    public synchronized void folderAtNextMove() {
        this.folderAtNextMove = true;
    }

    // -- the buffered face ----------------------------------------------------

    @Override
    public byte[] roundTrip(byte[] request, long timeoutMs) throws IOException {
        return roundTrip(request, timeoutMs, Long.MAX_VALUE);
    }

    @Override
    public synchronized byte[] roundTrip(byte[] request, long timeoutMs, long maxResponseBytes)
            throws IOException {
        String text = new String(request, StandardCharsets.ISO_8859_1);
        int headEnd = text.indexOf("\r\n\r\n");
        String[] line = text.substring(0, text.indexOf("\r\n")).split(" ");
        String method = line[0];
        String target = line[1];
        this.targets.add(target);
        String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
        String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
        String body = headEnd < 0 ? "" : text.substring(headEnd + 4);
        String container = "/containers/" + this.handle;
        if ("GET".equals(method) && "/images/json".equals(path)) {
            // The pinned helper image, present by its digest as a pull by digest leaves it.
            String pinned = PinnedImages.ALPINE;
            String digested = pinned.substring(0, pinned.indexOf(':')) + pinned.substring(pinned.indexOf('@'));
            return json(200, List.of(Map.of("Id", "sha256:helper", "RepoDigests", List.of(digested))));
        }
        if ("GET".equals(method) && "/containers/json".equals(path)) {
            List<Map<String, Object>> listed = new ArrayList<>();
            if (!this.handle.isEmpty() && !this.removed) {
                listed.add(Map.of("Names", List.of("/" + this.handle), "State", "running", "Labels", this.labels));
            }
            this.exited.forEach((name, labels) -> listed.add(Map.of("Names", List.of("/" + name), "State",
                "exited", "Labels", labels)));
            return json(200, listed);
        }
        // An exited container answers its inspect as the daemon does: a helper's removal reads its mounts first
        // (DockerClient.removeHelperContainer), and these were given none.
        if ("GET".equals(method) && path.startsWith("/containers/") && path.endsWith("/json")
                && this.exited.containsKey(path.substring("/containers/".length(), path.length() - "/json".length()))) {
            String name = path.substring("/containers/".length(), path.length() - "/json".length());
            return json(200, Map.of("Id", name, "Name", "/" + name, "State", Map.of("Status", "exited"),
                "Config", Map.of("Labels", this.exited.get(name)), "HostConfig", Map.of("Mounts", List.of()),
                "Mounts", List.of()));
        }
        if ("DELETE".equals(method) && path.startsWith("/containers/")
                && this.exited.remove(path.substring("/containers/".length())) != null) {
            this.calls.add("remove:" + path.substring("/containers/".length()));
            return raw(204, Map.of(), new byte[0]);
        }
        if (this.createdByCaller && "POST".equals(method) && "/containers/create".equals(path)) {
            this.handle = param(query, "name");
            this.createBody = parse(body);
            Map<String, String> created = new LinkedHashMap<>();
            if (this.createBody.get("Labels") instanceof Map<?, ?> given) {
                given.forEach((key, value) -> created.put(String.valueOf(key), String.valueOf(value)));
            }
            this.labels = Map.copyOf(created);
            this.removed = false;
            this.calls.add("create:" + this.handle);
            return json(201, Map.of("Id", this.handle));
        }
        if (this.removed && (path.equals(container) || path.startsWith(container + "/"))) {
            return json(404, Map.of("message", "No such container"));
        }
        if ("POST".equals(method) && path.equals(container + "/start")) {
            this.calls.add("start:" + this.handle);
            return raw(204, Map.of(), new byte[0]);
        }
        if ("DELETE".equals(method) && path.equals(container)) {
            this.calls.add("remove:" + this.handle);
            this.removed = true;
            return raw(204, Map.of(), new byte[0]);
        }

        if ("GET".equals(method) && path.equals(container + "/json")) {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("Labels", this.labels);
            config.put("Tty", false);
            config.put("OpenStdin", true);
            return json(200, Map.of("Id", this.handle, "Config", config,
                "HostConfig", Map.of("Mounts", this.mounts.stream().map(at -> Map.of("Target", at)).toList()),
                "State", Map.of("Running", true)));
        }
        if ("HEAD".equals(method) && path.equals(container + "/archive")) {
            Node node = lstat(param(query, "path"));
            if (node == null) {
                return raw(404, Map.of(), new byte[0]);
            }
            return raw(200, Map.of("X-Docker-Container-Path-Stat", statHeader(
                param(query, "path"), node), "Content-Length", String.valueOf(
                    node.content.length)), new byte[0]);
        }
        if ("POST".equals(method) && path.equals(container + "/exec")) {
            if (this.stopped) {
                return json(409, Map.of("message", "container " + this.handle + " is not running"));
            }
            Map<String, Object> spec = parse(body);
            List<String> command = new ArrayList<>();
            for (Object part : (List<?>) spec.get("Cmd")) {
                command.add(String.valueOf(part));
            }
            if (spec.get("Env") instanceof List<?> env) {
                for (Object entry : env) {
                    command.add("ENV:" + entry);
                }
            }
            String id = "exec-" + (++this.execCounter);
            this.execs.put(id, command);
            return json(201, Map.of("Id", id));
        }
        if ("POST".equals(method) && path.startsWith("/exec/") && path.endsWith("/start")) {
            String id = path.substring("/exec/".length(), path.length() - "/start".length());
            ExecOutcome outcome = runScript(this.execs.get(id));
            this.execs.put(id, List.of("EXIT:" + outcome.exit()));
            return raw(200, Map.of("Content-Type", "application/vnd.docker.raw-stream"),
                frame(1, outcome.stdout()));
        }
        if ("GET".equals(method) && path.startsWith("/exec/") && path.endsWith("/json")) {
            String id = path.substring("/exec/".length(), path.length() - "/json".length());
            String exit = this.execs.get(id).get(0).substring("EXIT:".length());
            return json(200, Map.of("ExitCode", Integer.parseInt(exit)));
        }
        if (path.startsWith("/containers/")) {
            return json(404, Map.of("message", "No such container"));
        }
        throw new IOException("FakeContainerFiles: unhandled " + method + " " + path);
    }

    // -- the streamed face ----------------------------------------------------

    @Override
    public synchronized @NonNull DockerStreamConnection openStream(byte @NonNull [] request,
                                                                   long connectTimeoutMs)
            throws IOException {
        String text = new String(request, StandardCharsets.ISO_8859_1);
        String[] line = text.substring(0, text.indexOf("\r\n")).split(" ");
        String method = line[0];
        String target = line[1];
        this.targets.add(target);
        String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
        String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
        if (path.startsWith("/exec/") && path.endsWith("/start")) {
            // A streamed exec is a while-writing read's cat: the file's bytes as one stdout frame.
            String id = path.substring("/exec/".length(), path.length() - "/start".length());
            byte[] content = catOf(this.execs.get(id));
            this.execs.put(id, List.of("EXIT:" + (content == null ? 1 : 0)));
            return new Connection(raw(200, Map.of("Content-Type", "application/vnd.docker.raw-stream"),
                frame(1, content == null ? new byte[0] : content)), null, null);
        }
        if (!path.equals("/containers/" + this.handle + "/archive")) {
            throw new IOException("FakeContainerFiles: unhandled stream " + method + " " + path);
        }
        String archivePath = param(query, "path");
        if ("GET".equals(method)) {
            return new Connection(readArchive(archivePath), null, null);
        }
        if ("PUT".equals(method)) {
            // copyUIDGID: the daemon owns every entry by the user the container runs as, whatever its header says.
            return new Connection(null, archivePath,
                "1".equals(param(query, "copyUIDGID")) ? this.runUser.get() : null);
        }
        throw new IOException("FakeContainerFiles: unhandled stream " + method + " " + path);
    }

    private byte[] readArchive(String path) throws IOException {
        byte[] scripted = this.answers.remove(path);
        if (scripted != null) {
            return raw(200, Map.of("Content-Type", "application/x-tar",
                "Content-Length", String.valueOf(scripted.length)), scripted);
        }
        Node node = resolve(path, true);
        if (node == null) {
            return json(404, Map.of("message", "Could not find the file " + path));
        }
        String[] owner = node.owner.split(":");
        long uid = Long.parseLong(owner[0]);
        long gid = Long.parseLong(owner[1]);
        // A folder's archive is the daemon's: the folder's own header, then every entry under it, owners and modes
        // kept, named from the folder's own name down.
        byte[] tar = switch (node.kind) {
            case FILE -> new TestTars().file(baseName(path), node.content, node.mode, uid, gid).build();
            case DIRECTORY -> this.treeOf(path, node, uid, gid).build();
            case SYMLINK -> throw new IOException("FakeContainerFiles: a link read is not modelled");
        };
        return raw(200, Map.of("Content-Type", "application/x-tar",
            "Content-Length", String.valueOf(tar.length)), tar);
    }

    /** The tar of a folder and everything under it, entries in path order. */
    private @NonNull TestTars treeOf(@NonNull String path, @NonNull Node folder, long uid, long gid) {
        String name = baseName(path);
        TestTars tar = new TestTars().directory(name, folder.mode, uid, gid);
        String prefix = "/".equals(path) ? "/" : path + "/";
        for (Map.Entry<String, Node> entry : this.nodes.tailMap(prefix, false).entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                break;
            }
            String entryName = name + "/" + entry.getKey().substring(prefix.length());
            Node node = entry.getValue();
            String[] owner = node.owner.split(":");
            long entryUid = Long.parseLong(owner[0]);
            long entryGid = Long.parseLong(owner[1]);
            switch (node.kind) {
                case FILE -> tar.file(entryName, node.content, node.mode, entryUid, entryGid);
                case DIRECTORY -> tar.directory(entryName, node.mode, entryUid, entryGid);
                case SYMLINK -> tar.symlink(entryName, node.target);
            }
        }
        return tar;
    }

    /**
     * The folder at the path holds nothing any more and is a fresh folder's root ({@code 0:0}, {@code 0755}): what a
     * new Hohenheim folder bound over the path shows, or what its owner left after emptying it.
     */
    public synchronized @NonNull FakeContainerFiles emptied(@NonNull String path) {
        this.nodes.keySet().removeIf(held -> held.startsWith(path + "/"));
        return this.directory(path);
    }

    /**
     * Apply a complete chunked tar upload at {@code directory}; the daemon's answer.
     *
     * @param ownedBy the owner ("uid:gid") of every entry in place of its header's, null for the header's
     */
    private synchronized byte[] extract(String directory, byte[] body, @Nullable String ownedBy) throws IOException {
        Node target = resolve(directory, true);
        if (target == null || target.kind != Kind.DIRECTORY) {
            return json(404, Map.of("message", "Could not find the file " + directory));
        }
        this.lastPutEntries.clear();
        Tar.Reader reader = new Tar.Reader(new ByteArrayInputStream(body));
        Tar.Entry entry;
        String base = "/".equals(directory) ? "" : directory;
        while ((entry = reader.next()) != null) {
            this.lastPutEntries.add(entry.name());
            String name = entry.name().startsWith("./") ? entry.name().substring(2) : entry.name();
            if (name.endsWith("/")) {
                name = name.substring(0, name.length() - 1);
            }
            if (name.isEmpty()) {
                continue;
            }
            String full = base + "/" + name;
            if (entry.kind() == Tar.Kind.DIRECTORY) {
                // The daemon gives an existing folder the header's owner and mode, as it does a new one.
                Node folder = this.nodes.get(full);
                if (folder == null || folder.kind != Kind.DIRECTORY) {
                    folder = new Node(Kind.DIRECTORY, new byte[0], "", entry.mode());
                    this.nodes.put(full, folder);
                }
                folder.mode = entry.mode();
                folder.owner = ownedBy != null ? ownedBy : entry.owner().uid() + ":" + entry.owner().gid();
            } else if (entry.kind() == Tar.Kind.FILE) {
                byte[] content = reader.body().readAllBytes();
                if (this.alterNextPut && content.length > 0) {
                    this.alterNextPut = false;
                    content[0] ^= 1;
                }
                if (this.shortenNextPut >= 0) {
                    content = Arrays.copyOf(content, (int) Math.min(content.length, this.shortenNextPut));
                    this.shortenNextPut = -1;
                }
                ensureParents(full);
                Node file = new Node(Kind.FILE, content, "", entry.mode());
                // The daemon applies the header's numeric owner at extraction, as it does the mode.
                file.owner = ownedBy != null ? ownedBy : entry.owner().uid() + ":" + entry.owner().gid();
                this.nodes.put(full, file);
            } else if (entry.kind() == Tar.Kind.SYMLINK) {
                // The daemon writes a link as the header names it, its target unread.
                ensureParents(full);
                this.nodes.put(full, new Node(Kind.SYMLINK, new byte[0], entry.linkName(), 0777));
            } else {
                throw new IOException("FakeContainerFiles: unexpected pushed entry " + entry);
            }
            this.calls.add("put:" + full);
        }
        return json(200, Map.of());
    }

    private void ensureParents(String full) {
        int slash = full.lastIndexOf('/');
        while (slash > 0) {
            String parent = full.substring(0, slash);
            this.nodes.putIfAbsent(parent, new Node(Kind.DIRECTORY, new byte[0], "", 0755));
            slash = parent.lastIndexOf('/');
        }
    }

    /** One streamed exchange: a ready answer, or an upload collected until its body ends. */
    private final class Connection implements DockerStreamConnection {

        private final @Nullable String uploadDirectory;
        private final @Nullable String ownedBy;
        private final ByteArrayOutputStream written = new ByteArrayOutputStream();
        private @Nullable ByteArrayInputStream answer;
        private boolean closed;

        /** @param ownedBy the owner every uploaded entry lands with, null for each header's own */
        Connection(byte @Nullable [] answer, @Nullable String uploadDirectory, @Nullable String ownedBy) {
            this.answer = answer == null ? null : new ByteArrayInputStream(answer);
            this.uploadDirectory = uploadDirectory;
            this.ownedBy = ownedBy;
        }

        @Override
        public synchronized int read(byte @NonNull [] buffer, int offset, int length)
                throws IOException {
            while (this.answer == null && !this.closed) {
                try {
                    wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            if (this.answer == null) {
                throw new IOException("connection closed");
            }
            return this.answer.read(buffer, offset, length);
        }

        @Override
        public synchronized void write(byte @NonNull [] data) throws IOException {
            if (this.uploadDirectory == null || this.closed) {
                throw new IOException("connection does not accept a body");
            }
            this.written.writeBytes(data);
            byte[] body = dechunked(this.written.toByteArray());
            if (body != null) {
                this.answer = new ByteArrayInputStream(extract(this.uploadDirectory, body, this.ownedBy));
                notifyAll();
            }
        }

        @Override
        public synchronized void close() {
            this.closed = true;
            notifyAll();
        }

        @Override
        public synchronized boolean isReleased() {
            return this.closed;
        }

        @Override
        public @NonNull String diagnostics() {
            return "";
        }
    }

    // -- the filesystem -------------------------------------------------------

    /** lstat: intermediate symlinks are FOLLOWED (as the daemon does), the leaf is not. */
    private @Nullable Node lstat(String path) {
        return resolve(path, false);
    }

    private @Nullable Node resolve(String path, boolean followLeaf) {
        return resolve(path, followLeaf, 0);
    }

    private @Nullable Node resolve(String path, boolean followLeaf, int depth) {
        if (depth > 16) {
            return null;
        }
        if ("/".equals(path)) {
            return this.nodes.get("/");
        }
        String current = "";
        String[] parts = path.substring(1).split("/");
        for (int i = 0; i < parts.length; i++) {
            current = current + "/" + parts[i];
            Node node = this.nodes.get(current);
            if (node == null) {
                return null;
            }
            boolean leaf = i == parts.length - 1;
            if (node.kind == Kind.SYMLINK && (!leaf || followLeaf)) {
                String linked = node.target.startsWith("/") ? node.target
                    : current.substring(0, current.lastIndexOf('/')) + "/" + node.target;
                StringBuilder rest = new StringBuilder(linked);
                for (int j = i + 1; j < parts.length; j++) {
                    rest.append('/').append(parts[j]);
                }
                return resolve(rest.toString(), followLeaf, depth + 1);
            }
        }
        return this.nodes.get(current);
    }

    /** @return the exec's environment, as its command carries it */
    private static Map<String, String> envOf(List<String> command) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String part : command) {
            if (part.startsWith("ENV:")) {
                String assignment = part.substring(4);
                int eq = assignment.indexOf('=');
                env.put(assignment.substring(0, eq), assignment.substring(eq + 1));
            }
        }
        return env;
    }

    /** @return the bytes the read script's cat prints: a regular file's, null for anything else */
    private synchronized byte @Nullable [] catOf(List<String> command) {
        String script = command.size() > 2 ? command.get(2) : "";
        if (!script.startsWith("test -f ")) {
            return null;
        }
        Node node = this.lstat(envOf(command).getOrDefault("HH_FM_PATH", ""));
        return node == null || node.kind != Kind.FILE ? null : node.content;
    }

    private record ExecOutcome(int exit, @NonNull String stdout) {}

    /** @return the path's line as the runtime's stat prints it: mode, size, time, owner's ids, path */
    private static @NonNull String lineOf(@NonNull String name, @NonNull Node node) {
        int type = switch (node.kind) {
            case DIRECTORY -> 0040000;
            case SYMLINK -> 0120000;
            case FILE -> 0100000;
        };
        return Integer.toHexString(type | node.mode) + ' ' + (node.kind == Kind.FILE ? node.content.length : 0)
            + ' ' + 0 + ' ' + node.owner.replace(':', ' ') + ' ' + name + '\n';
    }

    /** The file manager's constant scripts, interpreted; anything else is exit 127. */
    private ExecOutcome runScript(List<String> command) {
        String script = command.size() > 2 ? command.get(2) : "";
        Map<String, String> env = envOf(command);
        String path = env.getOrDefault("HH_FM_PATH", "");
        if (script.startsWith("find ")) {
            StringBuilder out = new StringBuilder();
            String prefix = path.endsWith("/") ? path : path + "/";
            for (Map.Entry<String, Node> entry : this.nodes.entrySet()) {
                String name = entry.getKey();
                if (name.startsWith(prefix) && name.indexOf('/', prefix.length()) < 0
                        && name.length() > prefix.length()) {
                    out.append(lineOf(name, entry.getValue()));
                }
            }
            return new ExecOutcome(0, out.toString());
        }
        if (script.startsWith("mkdir ")) {
            if (this.nodes.containsKey(path)) {
                return new ExecOutcome(1, "");
            }
            Node made = new Node(Kind.DIRECTORY, new byte[0], "", 0755);
            Node parent = this.nodes.get(env.get("HH_FM_PARENT"));
            made.owner = parent == null ? made.owner : parent.owner;
            this.nodes.put(path, made);
            this.calls.add("exec:mkdir " + path);
            return new ExecOutcome(0, "");
        }
        if (script.startsWith("if [ -d \"$HH_FM_TARGET\" ]; then exit 3; fi;") || script.startsWith("mv -- ")) {
            String to = env.get("HH_FM_TARGET");
            if (this.folderAtNextMove) {
                this.folderAtNextMove = false;
                this.nodes.put(to, new Node(Kind.DIRECTORY, new byte[0], "", 0755));
                this.calls.add("exec:mkdir " + to);
            }
            Node standing = this.nodes.get(to);
            if (standing != null && standing.kind == Kind.DIRECTORY) {
                if (script.startsWith("if ")) {
                    // The test before the move: a folder at the target is refused, nothing moved.
                    return new ExecOutcome(3, "");
                }
                // A plain mv descends into a folder at its target.
                to = to + "/" + path.substring(path.lastIndexOf('/') + 1);
            }
            Map<String, Node> moved = new TreeMap<>(this.nodes.subMap(path, true, path + "/￿", true));
            for (Map.Entry<String, Node> entry : moved.entrySet()) {
                if (entry.getKey().equals(path) || entry.getKey().startsWith(path + "/")) {
                    this.nodes.remove(entry.getKey());
                    this.nodes.put(to + entry.getKey().substring(path.length()), entry.getValue());
                }
            }
            this.calls.add("exec:mv " + path + " " + to);
            return new ExecOutcome(0, "");
        }
        if (script.startsWith("rm -f -- ") || script.startsWith("rm -rf -- ")) {
            this.nodes.keySet().removeIf(key -> key.equals(path) || key.startsWith(path + "/"));
            this.calls.add("exec:rm " + path);
            return new ExecOutcome(0, "");
        }
        if (script.startsWith("stat -c \"%f")) {
            Node node = this.lstat(path);
            return new ExecOutcome(node == null ? 1 : 0, node == null ? "" : lineOf(path, node));
        }
        if (script.startsWith("stat -c '%u:%g'")) {
            Node node = this.nodes.get(path);
            return new ExecOutcome(node == null ? 1 : 0, node == null ? "" : node.owner + "\n");
        }
        if (script.startsWith("chown -h ")) {
            Node node = this.nodes.get(path);
            if (node != null) {
                node.owner = env.get("HH_FM_OWNER");
            }
            this.calls.add("exec:chown-h " + path);
            return new ExecOutcome(0, "");
        }
        if (script.startsWith("df -P -k ")) {
            // POSIX df's line: filesystem, KiB total, used, free, capacity, mount.
            return new ExecOutcome(0, "fake 1 1 " + (this.room / 1024) + " 1% /\n");
        }
        this.calls.add("exec:unknown " + script);
        return new ExecOutcome(127, "");
    }

    private static String statHeader(String path, Node node) {
        long mode = switch (node.kind) {
            case DIRECTORY -> (1L << 31) | node.mode;
            case SYMLINK -> (1L << 27) | 0777;
            case FILE -> node.mode;
        };
        Map<String, Object> stat = new LinkedHashMap<>();
        stat.put("name", baseName(path));
        stat.put("size", node.kind == Kind.FILE ? node.content.length : 0);
        stat.put("mode", mode);
        stat.put("mtime", "2026-09-01T00:00:00Z");
        stat.put("linkTarget", node.target);
        return Base64.getEncoder().encodeToString(
            Json.stringify(stat).getBytes(StandardCharsets.UTF_8));
    }

    // -- wire plumbing --------------------------------------------------------

    private static String baseName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String param(String query, String name) {
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) throws IOException {
        try {
            return (Map<String, Object>) new Dry().parse(json);
        } catch (RuntimeException malformed) {
            throw new IOException("FakeContainerFiles: bad JSON body: " + json, malformed);
        }
    }

    /**
     * One frame of Docker's multiplexed exec stream: [stream,0,0,0,size(4be)] + payload.
     *
     * @param stream 1 for stdout, 2 for stderr
     */
    static byte[] frame(int stream, String text) {
        return frame(stream, text.getBytes(StandardCharsets.UTF_8));
    }

    /** {@link #frame(int, String)} of raw bytes. */
    static byte[] frame(int stream, byte[] payload) {
        byte[] framed = new byte[8 + payload.length];
        framed[0] = (byte) stream;
        framed[4] = (byte) (payload.length >>> 24);
        framed[5] = (byte) (payload.length >>> 16);
        framed[6] = (byte) (payload.length >>> 8);
        framed[7] = (byte) payload.length;
        System.arraycopy(payload, 0, framed, 8, payload.length);
        return framed;
    }

    private static byte[] json(int status, Object payload) {
        byte[] body = Json.stringify(payload).getBytes(StandardCharsets.UTF_8);
        return raw(status, Map.of("Content-Type", "application/json"), body);
    }

    static byte[] raw(int status, Map<String, String> headers, byte[] body) {
        StringBuilder head = new StringBuilder("HTTP/1.1 " + status + " "
            + (status < 400 ? "OK" : "Error") + "\r\n");
        headers.forEach((name, value) -> head.append(name).append(": ").append(value)
            .append("\r\n"));
        if (!headers.containsKey("Content-Length")) {
            head.append("Content-Length: ").append(body.length).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");
        byte[] headBytes = head.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] response = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, response, 0, headBytes.length);
        System.arraycopy(body, 0, response, headBytes.length, body.length);
        return response;
    }

    /** The body of a COMPLETE chunked stream, or null while the zero chunk is missing. */
    static byte @Nullable [] dechunked(byte[] raw) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int position = 0;
        while (true) {
            int lineEnd = -1;
            for (int i = position; i + 1 < raw.length; i++) {
                if (raw[i] == '\r' && raw[i + 1] == '\n') {
                    lineEnd = i;
                    break;
                }
            }
            if (lineEnd < 0) {
                return null;
            }
            int size = Integer.parseInt(new String(raw, position, lineEnd - position,
                StandardCharsets.ISO_8859_1).trim(), 16);
            int start = lineEnd + 2;
            if (size == 0) {
                return raw.length >= start + 2 ? body.toByteArray() : null;
            }
            if (raw.length < start + size + 2) {
                return null;
            }
            body.write(raw, start, size);
            position = start + size + 2;
        }
    }
}
