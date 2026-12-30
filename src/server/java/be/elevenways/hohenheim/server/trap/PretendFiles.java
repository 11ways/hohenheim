package be.elevenways.hohenheim.server.trap;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.TreeMap;

/**
 * The files one session sees: the made-up machine's and what the session wrote, in memory until it ends.
 *
 * AIDEV-NOTE: a path here is a key of a map, never a path of the machine. What a session may keep is bounded; a write
 * past that is forgotten while the session is told it worked.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendFiles {

    private static final int MOST_FILES = 400;
    private static final int MOST_KEPT = 256 * 1024;

    /**
     * A file or folder.
     *
     * @param content its bytes as characters, null for a folder
     * @param size    the size it is shown with
     */
    record Node(@Nullable String content, long size, boolean runs) {

        boolean folder() {
            return this.content == null;
        }
    }

    private static final Node FOLDER = new Node(null, 4096, true);

    private final TreeMap<String, Node> nodes = new TreeMap<>();
    private final String home;
    private int written;
    private int kept;

    PretendFiles(@NonNull String user) {
        boolean root = user.equals("root");
        this.home = root ? "/root" : "/home/" + user;
        for (String folder : new String[] {"/", "/bin", "/boot", "/dev", "/dev/shm", "/etc", "/etc/cron.d",
            "/etc/init.d", "/etc/ssh", "/home", "/lib", "/media", "/mnt", "/opt", "/proc", "/root", "/root/.ssh",
            "/run", "/sbin", "/srv", "/srv/share", "/sys", "/tmp", "/usr", "/usr/bin", "/usr/lib", "/usr/local",
            "/usr/sbin", "/var", "/var/backups", "/var/lib", "/var/log", "/var/run", "/var/tmp", this.home,
            this.home + "/.ssh"}) {
            this.nodes.put(folder, FOLDER);
        }
        this.put("/etc/passwd", "root:x:0:0:root:/root:/bin/bash\ndaemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin\n"
            + "bin:x:2:2:bin:/bin:/usr/sbin/nologin\nsys:x:3:3:sys:/dev:/usr/sbin/nologin\n"
            + "www-data:x:33:33:www-data:/var/www:/usr/sbin/nologin\n"
            + "nobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin\n"
            + "sshd:x:101:65534::/run/sshd:/usr/sbin/nologin\n"
            + (root ? "" : user + ":x:1000:1000:" + user + ",,,:" + this.home + ":/bin/bash\n"));
        this.put("/etc/shadow", "root:!:19700:0:99999:7:::\ndaemon:*:19700:0:99999:7:::\n");
        this.put("/etc/hostname", PretendHost.NAME + "\n");
        this.put("/etc/hosts", "127.0.0.1\tlocalhost\n127.0.1.1\t" + PretendHost.NAME + "\n");
        this.put("/etc/resolv.conf", "nameserver " + PretendHost.GATEWAY + "\n");
        this.put("/etc/debian_version", "12.8\n");
        this.put("/etc/issue", "Debian GNU/Linux 12 \\n \\l\n");
        this.put("/etc/os-release", "PRETTY_NAME=\"Debian GNU/Linux 12 (bookworm)\"\nNAME=\"Debian GNU/Linux\"\n"
            + "VERSION_ID=\"12\"\nVERSION=\"12 (bookworm)\"\nVERSION_CODENAME=bookworm\nID=debian\n");
        this.put("/etc/crontab", "SHELL=/bin/sh\n17 *\t* * *\troot\tcd / && run-parts --report /etc/cron.hourly\n");
        this.put("/proc/cpuinfo", PretendHost.cpuinfo());
        this.put("/proc/meminfo", PretendHost.meminfo());
        this.put("/proc/version", "Linux version " + PretendHost.KERNEL + " (debian-kernel@lists.debian.org) "
            + PretendHost.BUILD + "\n");
        this.put("/proc/uptime", PretendHost.up().toSeconds() + ".21 " + PretendHost.up().toSeconds() + ".88\n");
        this.put("/proc/mounts", "/dev/sda1 / ext4 rw,relatime,errors=remount-ro 0 0\n"
            + "tmpfs /tmp tmpfs rw,nosuid,nodev 0 0\n");
        this.put("/root/.bashrc", "# ~/.bashrc: executed by bash(1) for non-login shells.\n");
        this.put(this.home + "/.ssh/authorized_keys", "");
    }

    private void put(@NonNull String path, @NonNull String content) {
        this.nodes.put(path, new Node(content, content.length(), false));
    }

    @NonNull String home() {
        return this.home;
    }

    /** @return the absolute path without {@code .} and {@code ..} */
    @NonNull String resolve(@NonNull String folder, @NonNull String path) {
        String full = path.equals("~") || path.startsWith("~/") ? this.home + path.substring(1)
            : path.startsWith("/") ? path : folder + "/" + path;
        StringBuilder resolved = new StringBuilder();
        for (String part : full.split("/")) {
            if (part.equals("..")) {
                resolved.setLength(Math.max(0, resolved.lastIndexOf("/")));
            } else if (!part.isEmpty() && !part.equals(".")) {
                resolved.append('/').append(part);
            }
        }
        return resolved.isEmpty() ? "/" : resolved.toString();
    }

    synchronized @Nullable Node at(@NonNull String path) {
        return this.nodes.get(path);
    }

    /** @return whether the path's folder exists, so something can be made there */
    synchronized boolean canHold(@NonNull String path) {
        int slash = path.lastIndexOf('/');
        Node folder = this.nodes.get(slash <= 0 ? "/" : path.substring(0, slash));
        return folder != null && folder.folder();
    }

    /** @return the names in a folder, sorted */
    synchronized @NonNull Map<String, Node> in(@NonNull String folder) {
        String prefix = folder.equals("/") ? "/" : folder + "/";
        Map<String, Node> found = new TreeMap<>();
        for (Map.Entry<String, Node> entry : this.nodes.tailMap(prefix, false).entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                break;
            }
            String name = entry.getKey().substring(prefix.length());
            if (name.indexOf('/') < 0) {
                found.put(name, entry.getValue());
            }
        }
        return found;
    }

    /** Keeps a file of the session's, its content as far as there is room; {@code size} is what it is shown with. */
    synchronized void write(@NonNull String path, @NonNull String content, long size) {
        Node before = this.nodes.get(path);
        if (before == null && this.written >= MOST_FILES) {
            return;
        }
        String keep = this.kept + content.length() > MOST_KEPT ? "" : content;
        this.kept += keep.length();
        this.written++;
        this.nodes.put(path, new Node(keep, size, before != null && before.runs()));
    }

    synchronized void folder(@NonNull String path) {
        if (this.written < MOST_FILES && !this.nodes.containsKey(path)) {
            this.written++;
            this.nodes.put(path, FOLDER);
        }
    }

    synchronized void runnable(@NonNull String path) {
        Node node = this.nodes.get(path);
        if (node != null && !node.folder()) {
            this.nodes.put(path, new Node(node.content(), node.size(), true));
        }
    }

    synchronized void remove(@NonNull String path) {
        if (path.equals("/")) {
            return;
        }
        this.nodes.remove(path);
        this.nodes.keySet().removeIf(each -> each.startsWith(path + "/"));
    }
}
