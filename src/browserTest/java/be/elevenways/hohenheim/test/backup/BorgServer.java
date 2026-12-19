package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A Borg repository's server for a test: a container of the Borg image with OpenSSH added, whose root may only run
 * {@code borg serve --restrict-to-path /repos/allowed} and whose {@code noborg} login runs no Borg at all, its port
 * published on its Docker host.
 *
 * AIDEV-NOTE: its image is built FROM Hohenheim's own Borg image through Hohenheim's builder, so the Borg answering is
 * the one pinned; sshd needs SYS_CHROOT for its privilege separation (ContainerHardening.DECLARABLE). Its sshd keeps
 * OpenSSH's own PerSourcePenalties, as a real repository's server does: a Hohenheim making connections that end
 * without signing in is refused here as it would be there.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BorgServer implements AutoCloseable {


    /** The folder the root key may use. */
    static final String ALLOWED = "/repos/allowed";

    /** A folder it may not. */
    static final String OTHER = "/repos/other";

    private final DockerClient docker;
    private final String container;
    private final int port;
    private final String address;

    private BorgServer(DockerClient docker, String container, int port, String address) {
        this.docker = docker;
        this.container = container;
        this.port = port;
        this.address = address;
    }

    /** What a server's container installs over the Borg image before its sshd starts: OpenSSH and getfacl. */
    private static final String PROGRAMS = "apt-get -o Acquire::Retries=3 update >/dev/null"
        + "; DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 install -y --no-install-recommends"
        + " openssh-server acl >/dev/null";

    /**
     * @return the Borg image with {@link #PROGRAMS} installed as {@link #prepare} commits it, named by the Borg
     *         image's own tag and what is installed over it
     */
    static @NonNull String preparedImage() {
        return "hohenheim-borg-sshd:" + BorgImage.reference().substring(BorgImage.reference().indexOf(':') + 1)
            + "-" + Integer.toHexString(PROGRAMS.hashCode());
    }

    /**
     * Builds Hohenheim's Borg image on a server by Hohenheim's builder and commits it with {@link #PROGRAMS} installed
     * as {@link #preparedImage}, so a server started there later installs nothing.
     */
    static void prepare(@NonNull DockerClient docker, @NonNull String serverName) throws IOException {
        String image = BorgImage.ensure(docker, serverName);
        String name = "bg2c-prepare";
        docker.createContainer(name, spec(image, PROGRAMS), ContainerHardening.declaring(
            ContainerHardening.SERVICE, name, CAPABILITIES));
        try {
            docker.startContainer(name);
            int exit = docker.waitContainer(name, Duration.ofMinutes(5).toMillis());
            if (exit != 0) {
                throw new IOException("the server's programs were not installed (exit " + exit + "): "
                    + docker.containerLogs(name, true, true, 20));
            }
            String prepared = preparedImage();
            docker.commitContainer(name, prepared.substring(0, prepared.indexOf(':')),
                prepared.substring(prepared.indexOf(':') + 1), Map.of());
        } finally {
            docker.removeContainer(name, true);
        }
    }

    /**
     * Starts one on Hohenheim's own Borg image (built on that server by Hohenheim's builder when absent), OpenSSH and
     * getfacl (a plain client's extract is compared ACLs included) installed into the container as it starts, unless
     * {@link #prepare} committed the image with them: a build cannot start FROM an image only a daemon holds.
     *
     * @param name    the container's name, the test's throwaway prefix in it
     * @param address the Docker host's own address a helper and this machine dial, null for its default bridge's
     *                gateway (a helper of the same Docker host only)
     */
    static @NonNull BorgServer start(@NonNull DockerClient docker, @NonNull String serverName, @NonNull String name,
                                     @Nullable String address) throws IOException {
        String image = preparedImage();
        boolean prepared = present(docker, image);
        if (!prepared) {
            image = BorgImage.ensure(docker, serverName);
        }
        try {
            docker.removeContainer(name, true);
        } catch (IOException absent) {
            // none was left behind
        }
        Map<String, Object> spec = spec(image, (prepared ? "" : PROGRAMS + "; ")
            + "mkdir -p /run/sshd /root/.ssh " + ALLOWED + " " + OTHER
            + "; chmod 0700 /root/.ssh"
            + "; useradd -m -s /bin/sh noborg; mkdir -p /home/noborg/.ssh"
            + "; chown noborg:noborg /home/noborg/.ssh; chmod 0700 /home/noborg/.ssh"
            + "; ssh-keygen -A >/dev/null"
            + "; touch /run/bg1-ready"
            + "; exec /usr/sbin/sshd -D -e");
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        hostConfig.put("PortBindings", Map.of("22/tcp", List.of(Map.of("HostIp", "0.0.0.0", "HostPort", ""))));
        spec.put("ExposedPorts", Map.of("22/tcp", Map.of()));
        spec.put("HostConfig", hostConfig);
        docker.createContainer(name, spec, ContainerHardening.declaring(ContainerHardening.SERVICE, name,
            CAPABILITIES));
        docker.startContainer(name);

        int port = docker.publishedPort(name, 22);
        // The bridge's gateway is the Docker host as a container on another network reaches it: the published port
        // is forwarded there to this container, the way a repository's server elsewhere answers on its own address.
        Map<String, Object> bridge = docker.inspectNetwork("bridge");
        String gateway = null;
        if (bridge.get("IPAM") instanceof Map<?, ?> ipam && ipam.get("Config") instanceof List<?> configs) {
            for (Object config : configs) {
                if (config instanceof Map<?, ?> each && each.get("Gateway") instanceof String text
                        && text.indexOf(':') < 0) {
                    gateway = text;
                }
            }
        }
        if (gateway == null) {
            throw new IOException("The default bridge names no IPv4 gateway");
        }
        BorgServer started = new BorgServer(docker, name, port, address != null ? address : gateway);
        BorgServer server = started;
        Retry.of(Backoff.fixed(Duration.ofMillis(500)), 360).run(() -> server.exec("test", "-e", "/run/bg1-ready"));
        return started;
    }

    /**
     * @param name    the container an earlier run started and left running, its repositories inside
     * @param address the address that run's helpers dialled
     * @return that server again
     */
    static @NonNull BorgServer attach(@NonNull DockerClient docker, @NonNull String name, @NonNull String address)
            throws IOException {
        return new BorgServer(docker, name, docker.publishedPort(name, 22), address);
    }

    /** What sshd needs beyond a service's capabilities: SYS_CHROOT for its privilege separation, and its audit. */
    private static final List<String> CAPABILITIES = List.of("SYS_CHROOT", "AUDIT_WRITE");

    /** @return a container of the image running the script with {@code set -e}, labelled a test's */
    private static @NonNull Map<String, Object> spec(@NonNull String image, @NonNull String script) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", image);
        spec.put("Entrypoint", List.of("/bin/sh", "-c", "set -e; " + script));
        spec.put("Labels", OwnerLabels.of(HostModel.MODEL_ID, "test"));
        return spec;
    }

    private static boolean present(@NonNull DockerClient docker, @NonNull String image) {
        try {
            docker.inspectImage(image);
            return true;
        } catch (IOException absent) {
            return false;
        }
    }

    /** @return the server's key line, once its sshd answers */
    @NonNull String hostKey() throws IOException {
        return Retry.of(Backoff.fixed(Duration.ofMillis(200)), 50).run(() -> {
            HostKeys.Offer offer = HostKeys.scanAddress(this.address, this.port).offer();
            if (offer == null) {
                throw new IOException("the test's Borg server does not answer its key scan yet");
            }
            return offer.keyLine();
        });
    }

    /** @return the address a helper dials: the Docker host's own bridge address */
    @NonNull String host() {
        return this.address;
    }

    /** @return its container's name */
    @NonNull String container() {
        return this.container;
    }

    int port() {
        return this.port;
    }

    /** @return {@code ssh://user@host:port<path>} */
    @NonNull String address(@NonNull String user, @NonNull String path) {
        return "ssh://" + user + "@" + this.address + ":" + this.port + path;
    }

    /** Lets a public key sign in as root, running only Borg's server for {@link #ALLOWED}. */
    void authorize(@NonNull String publicKeyLine) throws IOException {
        append("/root/.ssh/authorized_keys", "command=\"/usr/local/bin/borg serve --restrict-to-path " + ALLOWED
            + "\",restrict " + publicKeyLine, "root");
    }

    /**
     * Lets a public key sign in as root running Borg's server for {@link #ALLOWED}, until a repository exists at
     * {@code path}: from then on every sign-in of it is ended at once, until {@link #release} names the same tag.
     */
    void authorizeUntilMade(@NonNull String publicKeyLine, @NonNull String path, @NonNull String tag)
            throws IOException {
        append("/root/.ssh/authorized_keys", "command=\"sh -c 'if [ -e " + path + "/config ] && [ ! -e /run/bg1-"
            + tag + " ]; then echo bg1: refused once the repository exists >&2; exit 1; fi; exec /usr/local/bin/borg"
            + " serve --restrict-to-path " + ALLOWED + "'\",restrict " + publicKeyLine, "root");
    }

    /** Ends what {@link #authorizeUntilMade} refuses for that tag. */
    void release(@NonNull String tag) throws IOException {
        exec("touch", "/run/bg1-" + tag);
    }

    /**
     * Lets a public key sign in as root running Borg's server for {@link #ALLOWED}; once a repository exists at
     * {@code path} each sign-in first marks {@code /run/bg1-held-<tag>} and waits (two minutes at most) until
     * {@link #release} names the same tag: a Save held between its {@code borg init} and its key's export.
     */
    void authorizeHeldOnceMade(@NonNull String publicKeyLine, @NonNull String path, @NonNull String tag)
            throws IOException {
        append("/root/.ssh/authorized_keys", "command=\"sh -c 'if [ -e " + path + "/config ]; then touch /run/bg1-held-"
            + tag + "; i=0; while [ ! -e /run/bg1-" + tag + " ] && [ $i -lt 240 ]; do sleep 0.5; i=$((i+1)); done;"
            + " fi; exec /usr/local/bin/borg serve --restrict-to-path " + ALLOWED + "'\",restrict " + publicKeyLine,
            "root");
    }

    /** @return the penalties its sshd keeps for sources that end connections without signing in, as it runs */
    @NonNull String penalties() throws IOException {
        for (String line : exec("sshd", "-T").split("\n")) {
            if (line.startsWith("persourcepenalties ")) {
                return line.strip();
            }
        }
        return "";
    }

    /** Lets a public key sign in as noborg, which runs no Borg. */
    void authorizeWithoutBorg(@NonNull String publicKeyLine) throws IOException {
        append("/home/noborg/.ssh/authorized_keys", "command=\"echo no borg here\",restrict " + publicKeyLine,
            "noborg");
    }

    private void append(@NonNull String file, @NonNull String line, @NonNull String owner) throws IOException {
        exec("sh", "-c", "printf '%s\\n' \"$1\" >> " + file + " && chown " + owner + " " + file + " && chmod 0600 "
            + file, "authorize", line);
    }

    /** @return what the command printed; it must exit 0 */
    @NonNull String exec(@NonNull String... command) throws IOException {
        DockerClient.ExecResult result = this.docker.exec(this.container, List.of(command));
        if (result.exitCode() != 0) {
            throw new IOException(String.join(" ", command) + " exited " + result.exitCode() + ": "
                + result.output());
        }
        return result.stdout();
    }

    /** @return every file under the folder with its size, time and SHA-256: what "unchanged" compares */
    @NonNull String snapshot(@NonNull String folder) throws IOException {
        return exec("sh", "-c", "cd " + folder + " && find . -type f -printf '%p %s %T@\\n' | sort"
            + " && find . -type f -print0 | sort -z | xargs -0 sha256sum");
    }

    @Override
    public void close() throws IOException {
        this.docker.removeContainer(this.container, true);
    }
}
