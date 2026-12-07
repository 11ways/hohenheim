package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.PinnedImages;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Synthesizes a MINIMAL docker-format image tar and loads it, which is how tests get
 * distinct, freshly-created images without running a build.
 *
 * AIDEV-NOTE: the reclaim/lifecycle tests used to call {@code DockerClient.buildImage},
 * which no longer exists -- executing a Dockerfile inside the daemon is the
 * control-plane-trust-domain problem the sandboxed builders removed. Producing the
 * image tar directly is also strictly better for those tests: it is deterministic,
 * takes milliseconds, needs no network, and costs a few hundred BYTES of disk instead of
 * a base image per case. Tests that need a REAL build go through the sandbox on purpose.
 */
public final class TestImages {

    /**
     * THE base image of every live test that runs a plain container: alpine 3.24.1, pinned
     * by the digest of its multi-arch index.
     *
     * AIDEV-NOTE: this replaced a floating {@code alpine:latest} spelled in ~20 live
     * classes, which let the image under every live test change between two runs with no
     * commit. The compose-style {@code repo:tag@digest} spelling is what
     * {@code DockerClient.ensureImage} pulls by digest and what LiveLane.requireImage checks
     * for; bump both halves together, never the tag alone. The pin itself
     * lives in production ({@link PinnedImages#ALPINE}, the Docker preflight's probe image),
     * so the tests and the preflight can never run two different alpines.
     */
    public static final String ALPINE = PinnedImages.ALPINE;

    /**
     * THE command of an {@link #ALPINE} container that idles until it is stopped and ends at the stop signal.
     *
     * AIDEV-NOTE: a bare {@code sleep} as the container's PID 1 has no default signal handlers, so it ignored the stop
     * signal and every stop, remake and destroy waited its whole grace out before the kill (10.3 s for a 10 s grace,
     * measured with docker stop on 2026-12-07; StackInstancesTest took about 250 s). The shell's trap ends it in 0.15 s.
     */
    public static final List<String> IDLE_UNTIL_STOPPED = List.of("sh", "-c", "trap 'exit 0' TERM; sleep 600 & wait");

    /** {@link #IDLE_UNTIL_STOPPED}'s script alone, for an image that runs its command under {@code /bin/sh -c}. */
    public static final String IDLE_UNTIL_STOPPED_SCRIPT = IDLE_UNTIL_STOPPED.get(2);

    /** {@link #IDLE_UNTIL_STOPPED} as an app's command setting, a line split as a shell quotes it. */
    public static final String IDLE_UNTIL_STOPPED_LINE = "sh -c \"" + IDLE_UNTIL_STOPPED_SCRIPT + "\"";

    private TestImages() {}

    /**
     * Load a one-layer image carrying {@code marker}, tagged {@code tag}.
     *
     * @return the loaded image's content-addressed id
     */
    public static String load(DockerClient docker, String tag, String marker) throws IOException {
        Path work = Files.createTempDirectory("hohenheim-test-image");
        try {
            Path layerRoot = work.resolve("layerdir");
            Files.createDirectories(layerRoot);
            Files.writeString(layerRoot.resolve("marker.txt"), marker + "\n");
            return buildAndLoad(docker, work, layerRoot, tag, "[\"/bin/true\"]", marker, null, List.of());
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Load a minimal HTTP-SERVING image, tagged {@code tag}: busybox (borrowed from the
     * local alpine image, so no registry is involved) answering every request on port
     * 8080 with a 200 carrying {@code body}. Distinct bodies produce distinct digests --
     * exactly what the release tests need to tell WHICH release answered a request.
     *
     * @return the loaded image's content-addressed id
     */
    public static String loadHttpServer(DockerClient docker, String tag, String body)
            throws IOException {
        return loadResponder(docker, tag, "HTTP/1.1 200 OK", body);
    }

    /**
     * Load an HTTP-answering image with an arbitrary status line -- e.g. a listener
     * that ANSWERS 500, which a health gate must reject even though it "responds".
     * Served by {@code busybox nc -lk -e} (a persistent forking listener, so
     * concurrent requests are safe; alpine's busybox has no httpd applet).
     *
     * @return the loaded image's content-addressed id
     */
    public static String loadResponder(DockerClient docker, String tag, String statusLine,
                                       String body) throws IOException {
        return loadResponder(docker, tag, statusLine, body, null);
    }

    /**
     * {@link #loadHttpServer} running as the NON-ROOT {@code uid} (its config's User), every entry of its layer owned
     * by that uid: an app whose image keeps its own user.
     *
     * @return the loaded image's content-addressed id
     */
    public static String loadNonRootHttpServer(DockerClient docker, String tag, int uid, String body)
            throws IOException {
        return loadResponder(docker, tag, "HTTP/1.1 200 OK", body, uid);
    }

    private static String loadResponder(DockerClient docker, String tag, String statusLine, String body,
                                        Integer uid) throws IOException {
        Path work = Files.createTempDirectory("hohenheim-test-image");
        try {
            Path layerRoot = borrowBusybox(docker, work);
            writeResponderScript(layerRoot.resolve(RESPONDER_SCRIPT.substring(1)), statusLine, body);

            return buildAndLoad(docker, work, layerRoot, tag,
                "[\"/bin/busybox\",\"nc\",\"-lk\",\"-p\",\"8080\",\"-e\",\"" + RESPONDER_SCRIPT + "\"]",
                statusLine + " " + body + (uid == null ? "" : " non-root " + uid), uid, List.of());
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Load a busybox image that runs as a NON-ROOT {@code uid} (its config's User), every entry of its one layer owned
     * by that uid, an empty {@code dataDirectory} among them, running {@code command} under {@code /bin/sh -c}: how a
     * game server image (Pterodactyl's {@code USER container}) is built, without a registry.
     *
     * @return the loaded image's content-addressed id
     */
    public static String loadNonRootShell(DockerClient docker, String tag, int uid, String dataDirectory,
                                          String command) throws IOException {
        Path work = Files.createTempDirectory("hohenheim-test-image");
        try {
            Path layerRoot = borrowBusybox(docker, work);
            Files.createDirectories(layerRoot.resolve(dataDirectory.substring(1)));
            String quoted = command.replace("\\", "\\\\").replace("\"", "\\\"");
            return buildAndLoad(docker, work, layerRoot, tag, "[\"/bin/sh\",\"-c\",\"" + quoted + "\"]",
                "non-root " + uid + " " + command, uid, List.of());
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Load a busybox image whose {@code /bin/busybox} (every applet of it, {@code sh} and {@code sleep} included) carries
     * the FILE capability {@code cap_net_bind_service+ep}, running {@code command} under {@code /bin/sh -c}: the shape
     * of {@code coturn/coturn}'s {@code /usr/bin/turnserver}, without a registry.
     *
     * AIDEV-NOTE: the capability is a {@code security.capability} xattr, which no unprivileged process can set on a
     * host file, so it rides a second layer written here as a PAX {@code SCHILY.xattr} record over the same bytes; the
     * daemon (root) sets it while it unpacks the layer.
     *
     * @return the loaded image's content-addressed id
     */
    public static String loadFileCapability(DockerClient docker, String tag, String command) throws IOException {
        Path work = Files.createTempDirectory("hohenheim-test-image");
        try {
            Path layerRoot = borrowBusybox(docker, work);
            Path capped = work.resolve("capped.tar");
            writeCappedLayer(capped, "bin/busybox", Files.readAllBytes(layerRoot.resolve("bin/busybox")));
            String quoted = command.replace("\\", "\\\\").replace("\"", "\\\"");
            return buildAndLoad(docker, work, layerRoot, tag, "[\"/bin/sh\",\"-c\",\"" + quoted + "\"]",
                "file capability " + command, null, List.of(capped));
        } finally {
            deleteRecursively(work);
        }
    }

    /** CAP_NET_BIND_SERVICE's bit in a capability set. */
    private static final int CAP_NET_BIND_SERVICE = 10;

    /**
     * Write a one-entry layer tar: {@code path} with {@code content}, mode 0755, owned by root, carrying
     * {@code cap_net_bind_service+ep} as a {@code vfs_cap_data} revision 2 xattr.
     */
    private static void writeCappedLayer(Path target, String path, byte[] content) throws IOException {
        ByteBuffer capability = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        // magic_etc: VFS_CAP_REVISION_2 with the effective flag, then permitted/inheritable of the low and high words.
        capability.putInt(0x02000001).putInt(1 << CAP_NET_BIND_SERVICE).putInt(0).putInt(0).putInt(0);
        byte[] key = " SCHILY.xattr.security.capability=".getBytes(StandardCharsets.US_ASCII);
        int base = key.length + capability.capacity() + 1;
        int length = base + 1;
        while (length != base + String.valueOf(length).length()) {
            length = base + String.valueOf(length).length();
        }
        ByteArrayOutputStream record = new ByteArrayOutputStream();
        record.write(String.valueOf(length).getBytes(StandardCharsets.US_ASCII));
        record.write(key);
        record.write(capability.array());
        record.write('\n');
        long mtime = Now.instant().getEpochSecond();
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        tar.write(tarHeader("PaxHeaders/busybox", 0644, record.size(), mtime, 'x'));
        tar.write(padded(record.toByteArray()));
        tar.write(tarHeader(path, 0755, content.length, mtime, '0'));
        tar.write(padded(content));
        tar.write(new byte[1024]);
        Files.write(target, tar.toByteArray());
    }

    /** @return a ustar header block for a root-owned entry */
    private static byte[] tarHeader(String name, int mode, long size, long mtime, char type) {
        byte[] header = new byte[512];
        put(header, 0, name);
        put(header, 100, String.format("%07o", mode));
        put(header, 108, "0000000");
        put(header, 116, "0000000");
        put(header, 124, String.format("%011o", size));
        put(header, 136, String.format("%011o", mtime));
        put(header, 148, "        ");
        header[156] = (byte) type;
        put(header, 257, "ustar");
        put(header, 263, "00");
        put(header, 265, "root");
        put(header, 297, "root");
        long sum = 0;
        for (byte b : header) {
            sum += b & 0xFF;
        }
        put(header, 148, String.format("%06o", sum));
        header[154] = 0;
        header[155] = ' ';
        return header;
    }

    private static void put(byte[] header, int offset, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, header, offset, bytes.length);
    }

    /** @return {@code data} followed by zeros up to the next 512-byte block */
    private static byte[] padded(byte[] data) {
        byte[] block = new byte[(data.length + 511) / 512 * 512];
        System.arraycopy(data, 0, block, 0, data.length);
        return block;
    }

    /**
     * @return a layer root under {@code work} holding /bin and /usr/bin (busybox and its applet links: find and id
     *         live in /usr/bin) and /lib of local alpine
     */
    private static Path borrowBusybox(DockerClient docker, Path work) throws IOException {
        Path layerRoot = work.resolve("layerdir");
        Files.createDirectories(layerRoot);
        String sourceName = "hohenheim-test-imgsrc-" + System.nanoTime();
        docker.createContainer(sourceName,
            new LinkedHashMap<>(Map.of("Image", ALPINE)),
            ContainerHardening.SERVICE);
        try {
            Path binTar = work.resolve("bin.tar");
            Path usrBinTar = work.resolve("usr-bin.tar");
            Path libTar = work.resolve("lib.tar");
            docker.getArchiveTar(sourceName, "/bin", binTar, 64L * 1024 * 1024);
            docker.getArchiveTar(sourceName, "/usr/bin", usrBinTar, 64L * 1024 * 1024);
            docker.getArchiveTar(sourceName, "/lib", libTar, 64L * 1024 * 1024);
            Path usr = Files.createDirectories(layerRoot.resolve("usr"));
            run(work, List.of("tar", "-xf", binTar.toString(), "-C", layerRoot.toString()));
            run(work, List.of("tar", "-xf", usrBinTar.toString(), "-C", usr.toString()));
            run(work, List.of("tar", "-xf", libTar.toString(), "-C", layerRoot.toString()));
        } finally {
            docker.removeContainer(sourceName, true);
        }
        return layerRoot;
    }

    /** Where {@link #writeResponderScript}'s script lives inside an image. */
    public static final String RESPONDER_SCRIPT = "/answer.sh";

    /**
     * The command that serves {@link #RESPONDER_SCRIPT} on port 8080, whitespace-separated the
     * way a workload's {@code command} setting is split.
     */
    public static final String RESPONDER_COMMAND = "/bin/busybox nc -lk -p 8080 -e " + RESPONDER_SCRIPT;

    /**
     * Write the executable one-response HTTP answer {@code busybox nc -e} runs per connection.
     *
     * AIDEV-NOTE: it reads the request headers BEFORE answering: responding and closing while
     * the client is still writing races into "connection closed" 503s upstream.
     */
    public static void writeResponderScript(Path file, String statusLine, String body)
            throws IOException {
        Files.writeString(file, "#!/bin/busybox sh\n"
            + "CR=$(printf '\\r')\n"
            + "while read -r line; do\n"
            + "  line=${line%$CR}\n"
            + "  [ -z \"$line\" ] && break\n"
            + "done\n"
            + "printf '" + statusLine
            + "\\r\\nContent-Length: " + body.getBytes(StandardCharsets.UTF_8).length
            + "\\r\\nConnection: close\\r\\n\\r\\n" + body + "'\n");
        Files.setPosixFilePermissions(file,
            java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /**
     * @param user        the uid the image runs as and owns its layer's entries, or null for root and the files' own
     * @param extraLayers layer tars applied over {@code layerRoot}'s, in order
     */
    private static String buildAndLoad(DockerClient docker, Path work, Path layerRoot,
                                       String tag, String cmdJson, String marker, Integer user,
                                       List<Path> extraLayers)
            throws IOException {
        Path layer = work.resolve("layer.tar");
        List<String> tar = new ArrayList<>(List.of("tar", "-cf", layer.toString()));
        if (user != null) {
            tar.addAll(List.of("--owner=+" + user, "--group=+" + user));
        }
        tar.addAll(List.of("-C", layerRoot.toString(), "."));
        run(work, tar);
        List<Path> layers = new ArrayList<>(List.of(layer));
        layers.addAll(extraLayers);
        List<String> diffIds = new ArrayList<>();
        List<String> layerNames = new ArrayList<>();
        for (Path each : layers) {
            diffIds.add("\"sha256:" + sha256(Files.readAllBytes(each)) + "\"");
            layerNames.add("\"" + work.relativize(each) + "\"");
        }

        String created = Now.instant().toString().replaceAll("\\.\\d+Z$", "Z");
        String config = "{\"architecture\":\"amd64\",\"os\":\"linux\",\"created\":\"" + created
            + "\",\"config\":{\"Cmd\":" + cmdJson + (user == null ? "" : ",\"User\":\"" + user + "\"")
            + "},\"rootfs\":{\"type\":\"layers\","
            + "\"diff_ids\":[" + String.join(",", diffIds) + "]},"
            + "\"history\":[{\"created\":\"" + created + "\",\"created_by\":\""
            + marker.replace("\"", "'").replace("\n", " ") + "\"}]}";
        byte[] configBytes = config.getBytes(StandardCharsets.UTF_8);
        String configName = sha256(configBytes) + ".json";
        Files.write(work.resolve(configName), configBytes);
        Files.writeString(work.resolve("manifest.json"),
            "[{\"Config\":\"" + configName + "\",\"RepoTags\":[\"" + tag
                + "\"],\"Layers\":[" + String.join(",", layerNames) + "]}]");

        Path imageTar = work.resolve("image.tar");
        List<String> image = new ArrayList<>(List.of("tar", "-cf", imageTar.toString(), "-C", work.toString(),
            configName, "manifest.json"));
        for (Path each : layers) {
            image.add(work.relativize(each).toString());
        }
        run(work, image);
        docker.loadImage(imageTar);
        String id = idOf(docker, tag);
        if (id == null) {
            throw new IOException("The daemon loaded no image tagged " + tag);
        }
        return id;
    }

    /** The content-addressed id behind a local tag, or null. */
    public static String idOf(DockerClient docker, String tag) throws IOException {
        for (Object entry : docker.listImages()) {
            if (entry instanceof Map<?, ?> image
                    && image.get("RepoTags") instanceof List<?> tags && tags.contains(tag)) {
                return String.valueOf(image.get("Id"));
            }
        }
        return null;
    }

    private static void run(Path directory, List<String> command) throws IOException {
        ProcessOutcome outcome = Subprocess.of(command).directory(directory).mergeStderr()
            .timeout(Duration.ofSeconds(60)).runChecked();
        if (outcome.termination() == Termination.TIMED_OUT) {
            throw new IOException("tar timed out");
        }
        if (outcome.exitCode() != 0) {
            throw new IOException("tar failed (exit " + outcome.exitCode() + "): " + outcome.stdout().text());
        }
    }

    private static String sha256(byte[] data) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                   .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        }
    }

    private static void deleteRecursively(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }
}
