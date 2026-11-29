package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.PinnedImages;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;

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
            return buildAndLoad(docker, work, layerRoot, tag, "[\"/bin/true\"]", marker, null);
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
        Path work = Files.createTempDirectory("hohenheim-test-image");
        try {
            Path layerRoot = borrowBusybox(docker, work);
            writeResponderScript(layerRoot.resolve(RESPONDER_SCRIPT.substring(1)), statusLine, body);

            return buildAndLoad(docker, work, layerRoot, tag,
                "[\"/bin/busybox\",\"nc\",\"-lk\",\"-p\",\"8080\",\"-e\",\"" + RESPONDER_SCRIPT + "\"]",
                statusLine + " " + body, null);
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
                "non-root " + uid + " " + command, uid);
        } finally {
            deleteRecursively(work);
        }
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

    /** @param user the uid the image runs as and owns its layer's entries, or null for root and the files' own */
    private static String buildAndLoad(DockerClient docker, Path work, Path layerRoot,
                                       String tag, String cmdJson, String marker, Integer user)
            throws IOException {
        Path layer = work.resolve("layer.tar");
        List<String> tar = new ArrayList<>(List.of("tar", "-cf", layer.toString()));
        if (user != null) {
            tar.addAll(List.of("--owner=+" + user, "--group=+" + user));
        }
        tar.addAll(List.of("-C", layerRoot.toString(), "."));
        run(work, tar);
        String layerDigest = sha256(Files.readAllBytes(layer));

        String created = Now.instant().toString().replaceAll("\\.\\d+Z$", "Z");
        String config = "{\"architecture\":\"amd64\",\"os\":\"linux\",\"created\":\"" + created
            + "\",\"config\":{\"Cmd\":" + cmdJson + (user == null ? "" : ",\"User\":\"" + user + "\"")
            + "},\"rootfs\":{\"type\":\"layers\","
            + "\"diff_ids\":[\"sha256:" + layerDigest + "\"]},"
            + "\"history\":[{\"created\":\"" + created + "\",\"created_by\":\""
            + marker.replace("\"", "'").replace("\n", " ") + "\"}]}";
        byte[] configBytes = config.getBytes(StandardCharsets.UTF_8);
        String configName = sha256(configBytes) + ".json";
        Files.write(work.resolve(configName), configBytes);
        Files.writeString(work.resolve("manifest.json"),
            "[{\"Config\":\"" + configName + "\",\"RepoTags\":[\"" + tag
                + "\"],\"Layers\":[\"layer.tar\"]}]");

        Path imageTar = work.resolve("image.tar");
        run(work, List.of("tar", "-cf", imageTar.toString(), "-C", work.toString(),
            configName, "layer.tar", "manifest.json"));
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
