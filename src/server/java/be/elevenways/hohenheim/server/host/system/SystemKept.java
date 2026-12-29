package be.elevenways.hohenheim.server.host.system;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.regex.Pattern;

/**
 * What Hohenheim keeps its hands off when a server updates itself: the packages no nightly install touches and the
 * services no update starts again.
 *
 * AIDEV-NOTE: the privileged helper decides by the same two patterns (UPDATES_KEPT_PACKAGES, UPDATES_KEPT_SERVICES);
 * SystemUpdatesJourneyTest reads them from its text. Pressing "everything" does take the packages.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemKept {

    /** What runs apps: an update of one takes every app of the server away for a moment. */
    static final String APPS = "docker|docker-.*|docker\\.io|containerd|containerd\\.io|runc|moby-.*|podman|incus|"
        + "incus-.*|lxc|lxcfs|liblxc.*";

    /** The packages no nightly install touches. */
    public static final String PACKAGES = "^(" + APPS + "|netbird|netbird-.*|hohenheim.*)$";

    /** The services a library's update never starts again: apps, the network, sign-ins, storage. */
    public static final String SERVICES = "^(docker|containerd|podman|incus|incus-.*|lxcfs|lxc-.*|hohenheim.*|netbird|"
        + "networking|NetworkManager|systemd-.*|wpa_supplicant|dbus|dbus-broker|user@.*|getty@.*|serial-getty@.*|"
        + "gdm.*|sddm|lightdm|display-manager|multipathd|iscsid|open-iscsi|dm-event|lvm2-.*|mdmonitor|zfs-.*|nfs-.*|"
        + "rpc-.*|rpcbind|libvirtd|virt.*|cloud-.*|apt-daily.*|unattended-upgrades)\\.service$";

    private static final Pattern APPS_PATTERN = Pattern.compile("^(" + APPS + ")$");
    private static final Pattern PACKAGES_PATTERN = Pattern.compile(PACKAGES);

    private SystemKept() {
    }

    /** @return whether an update of the package takes the server's apps away for a moment */
    public static boolean runsApps(@NonNull String name) {
        return APPS_PATTERN.matcher(bare(name)).matches();
    }

    /** @return whether a nightly install leaves the package to a person */
    public static boolean leftToAPerson(@NonNull String name) {
        return PACKAGES_PATTERN.matcher(bare(name)).matches();
    }

    private static @NonNull String bare(@NonNull String name) {
        int colon = name.indexOf(':');
        return colon < 0 ? name : name.substring(0, colon);
    }
}
