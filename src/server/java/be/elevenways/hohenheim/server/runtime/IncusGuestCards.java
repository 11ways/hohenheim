package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.incus.IncusSftp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A system container's MANAGED extra cards on networks of one's own made usable from inside it: each card's address
 * written for the network manager the guest runs, the networks' names told to the resolver it uses, and on a running
 * guest the cards brought up; judged whole before anything changes ({@link #judge}), then written ({@link #apply}).
 *
 * AIDEV-NOTE: measured on daystrom (Incus 7.3, 2026-12-07): a card hot-plugged into a container stays DOWN, and a
 * catalog Debian 13 (systemd-networkd, resolv.conf linked to systemd-resolved's stub) configures only its eth0, so a
 * card nothing in the guest names is never usable. The manager and the resolver are READ from the guest's own files,
 * never guessed, and a guest Hohenheim cannot tell is refused in words before its card is attached. The address is
 * static (the member row's): no DHCP client on the card, so it never takes a default route or a name server.
 *
 * AIDEV-NOTE: the guest's resolver is never rewritten (DBN2b). systemd-networkd beside systemd-resolved's stub hands
 * the card's domain to the network's name server, scoped to the card; every other guest is told the networks' names
 * as a marked block of its /etc/hosts, rewritten whenever a member joins, leaves or is renamed. Only files Hohenheim
 * wrote (named {@code hohenheim-} and starting with its marker line) are ever removed, and every write is a new file
 * renamed over the old one, never a truncate in place.
 *
 * AIDEV-NOTE: a virtual machine's card is set up through the same judge and apply while its agent answers and it runs
 * Linux ({@link #linuxInside}). Measured on daystrom (Incus 7.3, catalog Debian 13 VM, 2026-12-07): the device's
 * {@code name} key is not applied inside a VM (a hot-plugged card came up as enp6s0, DOWN, and stayed so after a
 * restart), so the card is named by its hardware address ({@code volatile.<device>.hwaddr}, stable across restarts):
 * a udev {@code .link} file sorting before 99-default.link names it at every boot and at a hot-plug, and a running
 * guest's card is renamed at once before it is brought up. With both, the card was hnw2 at 10.99.42.11 and reached
 * its gateway, also after a restart. The address is known only once the device exists, so a VM's link files are
 * written after the attach, judged before it like every other file.
 *
 * AIDEV-NOTE: a link file matching the hardware address ALONE renames every netdev carrying it, and a bridge or bond
 * inside the guest that enslaves the card carries it too. Measured on daystrom (W2b, 2026-12-07, Debian 13 VM, a
 * networkd bridge br0 given the card's address and the card as its port): with MACAddress alone udev tried to rename
 * br0 to the card's name at boot ("Failed to rename network interface 4 from 'br0' to 'hnw2b': File exists", lost
 * only because the card was named first); with Type=ether, Driver=virtio_net or PermanentMACAddress beside it, br0
 * was left alone and the card still named at boot and at a hot-plug. The file matches all three of address, type and
 * the Incus NIC's driver. The live rename matches only a physical device (one with a {@code device} link) that no
 * bridge or bond enslaves, judged for every card before any card is taken down.
 *
 * AIDEV-NOTE: an Alpine guest (OpenRC, ifupdown-ng 0.12.1) runs ifupdown too, read off its programs
 * ({@link Ifupdown}). Measured on daystrom (images:alpine/3.22, 2026-12-09): ifupdown-ng cannot parse a glob
 * ({@code source /etc/network/interfaces.d/hohenheim-*}), so the WHOLE file fails and after a restart the guest has no
 * network at all; {@code source} of one missing file fails the same way; a relative path is read against its working
 * folder, not /etc/network, so {@code source-directory interfaces.d} reads nothing; {@code source-directory
 * /etc/network/interfaces.d} parses with the folder empty or absent, and with it the card came up, went down with
 * {@code ifdown --force}, and came back after a restart with eth0 still on DHCP. Debian's own ifupdown reads every one
 * of those forms (relative ones against /etc/network), so a Debian guest keeps its glob line; a guest whose systemd
 * wants networking.service is judged as before, whatever its ifup, and busybox's ifup is refused only under OpenRC.
 * On a running guest the written files are proven to parse and to name every card ({@code ifquery -L}) before any
 * card is brought down or up, and put back when they do not, its live network untouched; a stopped guest cannot be
 * asked, so it gets only the measured line and stanzas.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class IncusGuestCards {

    /** How long bringing the cards up or down inside a running guest may take. */
    private static final long APPLY_TIMEOUT_MS = 60_000;

    /** The most a guest file Hohenheim reads to change it may hold. */
    private static final int MAX_FILE_BYTES = 256 * 1024;

    private static final String RESOLV_CONF = "/etc/resolv.conf";
    private static final String RESOLVED_STUB = "/run/systemd/resolve/stub-resolv.conf";
    private static final String HOSTS = "/etc/hosts";
    private static final String NSSWITCH = "/etc/nsswitch.conf";
    private static final String INTERFACES = "/etc/network/interfaces";
    private static final String BEGIN = "# --- BEGIN HOHENHEIM ---";
    private static final String END = "# --- END HOHENHEIM ---";
    private static final String OWN_PREFIX = "hohenheim-";
    private static final String MARKER = "# Written by Hohenheim";
    private static final String WANTS = "/etc/systemd/system/multi-user.target.wants/";
    private static final String MISSING = "MISSING:";
    /** What a VM's link file, which names a card by its hardware address at boot, starts with. */
    private static final String LINK_PREFIX = "00-" + OWN_PREFIX;
    private static final String LINK_FOLDER = "/etc/systemd/network";
    private static final String OS_RELEASE = "/etc/os-release";
    /** The udev rule that applies link files' names, where a Debian, Ubuntu or Fedora guest keeps it. */
    private static final List<String> NET_SETUP_LINK = List.of("/usr/lib/udev/rules.d/80-net-setup-link.rules",
        "/lib/udev/rules.d/80-net-setup-link.rules");
    /** A hardware address as the daemon writes it. */
    private static final Pattern HWADDR = Pattern.compile("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}$");
    /** A name read off a guest's own file names that may be given to a shell, quoted. */
    private static final Pattern SHELL_NAME = Pattern.compile("[A-Za-z0-9.-]+");
    /** How long the probe of a virtual machine's agent may take before the guest is judged out of reach. */
    private static final long AGENT_PROBE_MS = 5_000;

    /** {@link #AGENT_PROBE_MS} as the bound of one probe. */
    private static final Duration AGENT_PROBE = Duration.ofMillis(AGENT_PROBE_MS);
    /** What the live rename prints, and exits 3 with, when it refuses before taking any card down. */
    private static final String RENAME_REFUSED = "REFUSED:";
    /** systemd-resolved's own list of the servers it asks, which a resolv.conf may link to instead of its stub. */
    private static final String RESOLVED_LIST = "/run/systemd/resolve/resolv.conf";
    /** systemd-resolved's own settings, and the folder of their drop-ins. */
    private static final String RESOLVED_CONF = "/etc/systemd/resolved.conf";
    private static final String RESOLVED_DROP_INS = "/etc/systemd/resolved.conf.d";
    /** The drop-in naming the guest's name server Hohenheim sets for every domain. */
    private static final String RESOLVED_OWN = RESOLVED_DROP_INS + "/" + OWN_PREFIX + "names.conf";
    /** How long a running guest's systemd-resolved may take to take its new name server. */
    private static final long RESOLVER_RESTART_MS = 30_000;
    /** Where OpenRC starts its networking service, which brings ifupdown's cards up at boot. */
    private static final List<String> OPENRC_NETWORKING = List.of("/etc/runlevels/boot/networking",
        "/etc/runlevels/default/networking");
    /** ifupdown-ng's one program (its ifup, ifdown and ifquery link to it), where a guest keeps it. */
    private static final List<String> IFUPDOWN_NG = List.of("/sbin/ifupdown", "/usr/sbin/ifupdown");
    /** Debian's or busybox's ifup, where a guest keeps it. */
    private static final List<String> IFUP = List.of("/sbin/ifup", "/usr/sbin/ifup");
    /** The folder ifupdown's card files lie in. */
    private static final String IFUPDOWN_FOLDER = "/etc/network/interfaces.d";

    /**
     * What the guest's {@code /etc/resolv.conf} is: THE one reading of it, which both the cards' names
     * ({@link #perCard}) and the guest's name server ({@link #nameServer}) decide from.
     */
    private enum ResolvConf {
        /** A link to systemd-resolved's stub. */
        STUB_LINK,
        /** A link to systemd-resolved's own list of servers. */
        RESOLVED_LINK,
        /** A link anywhere else (resolvconf, NetworkManager). */
        OTHER_LINK,
        /** A plain file. */
        FILE,
        /** None at all. */
        ABSENT,
        /** Anything else: a folder, a device. */
        ODD
    }

    /** Which ifupdown a guest runs, read off its programs: each is told to read the card files its own way. */
    private enum Ifupdown {
        /** Debian's own: reads a glob, and a relative path against /etc/network. */
        DEBIAN,
        /** ifupdown-ng (Alpine): no glob, and a relative path against its working folder. */
        NG;

        /** @return the line added to the interfaces file so it reads the card files */
        @NonNull String line() {
            return switch (this) {
                case DEBIAN -> "source " + IFUPDOWN_FOLDER + "/" + OWN_PREFIX + "*";
                case NG -> "source-directory " + IFUPDOWN_FOLDER;
            };
        }

        /** @return whether a line of the interfaces file, as its words, already has it read the card files */
        boolean reads(@NonNull String[] words) {
            if (words.length != 2) {
                return false;
            }
            return switch (this) {
                case DEBIAN -> words[0].equals("source") && (words[1].equals(IFUPDOWN_FOLDER + "/" + OWN_PREFIX + "*")
                    || words[1].equals(IFUPDOWN_FOLDER + "/*") || words[1].equals("interfaces.d/*"))
                    || words[0].equals("source-directory") && (words[1].equals(IFUPDOWN_FOLDER)
                    || words[1].equals("interfaces.d"));
                case NG -> words[0].equals("source-directory") && words[1].equals(IFUPDOWN_FOLDER);
            };
        }

        /**
         * @return shell lines that print what the guest reads and exit non-zero unless its files parse and name every
         *         card; empty when nothing is asked
         */
        @NonNull String proof(@NonNull List<NetworkCard> cards) {
            return switch (this) {
                case DEBIAN -> "";
                case NG -> "listed=$(ifquery -L 2>&1) || { echo \"$listed\"; exit 1; }\nfor n in "
                    + String.join(" ", cards.stream().map(NetworkCard::guestName).toList()) + "; do\n"
                    + "  printf '%s\\n' \"$listed\" | grep -qx \"$n\" || { echo \"$listed\"; exit 1; }\ndone\n";
            };
        }

        /** @return ifupdown-ng where its program lies, else Debian's */
        static @NonNull Ifupdown of(@NonNull GuestFiles guest) throws IOException {
            return anyOf(guest, IFUPDOWN_NG, false) ? NG : DEBIAN;
        }

        /**
         * @return whether an OpenRC guest holds an ifup Hohenheim writes for: ifupdown-ng's, or a Debian one; false for
         *         busybox's (its link's target names busybox, busybox.static too) or none
         */
        static boolean underOpenRc(@NonNull GuestFiles guest) throws IOException {
            if (of(guest) == NG) {
                return true;
            }
            for (String path : IFUP) {
                FilesystemNodeKind kind = guest.kindOf(path);
                if (kind == FilesystemNodeKind.FILE) {
                    return true;
                }
                if (kind == FilesystemNodeKind.SYMLINK) {
                    String target = guest.sftp().readLink(path);
                    return !target.substring(target.lastIndexOf('/') + 1).contains("busybox");
                }
            }
            return false;
        }
    }


    /** One way a guest configures its network cards, read off its files. */
    private interface Manager {

        /** @return whether the guest's files say it runs this manager */
        boolean runs(@NonNull GuestFiles guest) throws IOException;

        /** @return the folder its card files lie in, each named {@code hohenheim-} and a card's guest name */
        @NonNull String folder();

        /** @return the file a card is written to */
        @NonNull String fileOf(@NonNull NetworkCard card);

        /** @return the card's file; {@code perCard} gives the card's name server and domain to its resolver too */
        @NonNull String contentOf(@NonNull NetworkCard card, boolean perCard);

        /** @return whether it hands a card's name server and domain to systemd-resolved itself */
        boolean namesPerCard();

        /** @return the guest's own file and its next content so it reads the card files, null when it already does */
        Map.@Nullable Entry<String, String> sourced(@NonNull GuestFiles guest) throws IOException;

        /** @return the shell lines bringing the cards leaving down while their files still name them; empty for none */
        @NonNull String down(@NonNull List<String> leaving);

        /**
         * @return the shell lines bringing up the cards the shell variable {@code $up} names and the routes the cards
         *         carry, exiting non-zero when either fails
         */
        @NonNull String up(@NonNull List<NetworkCard> cards);

        /**
         * @return shell lines run in the running guest once the files are written, exiting non-zero (printing why)
         *         unless the guest still reads its own files with the cards in them; empty for none
         */
        @NonNull String proof(@NonNull GuestFiles guest, @NonNull List<NetworkCard> cards) throws IOException;
    }

    /** systemd-networkd: one {@code .network} file per card, matched by its name. */
    private static final Manager NETWORKD = new Manager() {

        @Override
        public boolean runs(@NonNull GuestFiles guest) throws IOException {
            return guest.exists(WANTS + "systemd-networkd.service");
        }

        @Override
        public @NonNull String folder() {
            return "/etc/systemd/network";
        }

        @Override
        public @NonNull String fileOf(@NonNull NetworkCard card) {
            return this.folder() + "/" + OWN_PREFIX + card.guestName() + ".network";
        }

        @Override
        public @NonNull String contentOf(@NonNull NetworkCard card, boolean perCard) {
            StringBuilder text = new StringBuilder(written(card))
                .append("[Match]\nName=").append(card.guestName()).append("\n\n")
                .append("[Link]\nRequiredForOnline=no\n\n")
                .append("[Network]\nAddress=").append(card.address()).append('/').append(card.prefixLength())
                .append("\nLinkLocalAddressing=no\nIPv6AcceptRA=no\n");
            if (perCard) {
                text.append("DNS=").append(card.gateway()).append("\nDomains=~").append(card.domain()).append('\n');
            }
            // Measured on Daystrom 2026-12-22 (Debian 13, container and VM): a reload writes and removes a route live.
            for (NetworkCard.Route route : card.routes()) {
                text.append("\n[Route]\nDestination=").append(route.range()).append("\nGateway=").append(route.via())
                    .append('\n');
            }
            return text.toString();
        }

        @Override
        public boolean namesPerCard() {
            return true;
        }

        @Override
        public Map.@Nullable Entry<String, String> sourced(@NonNull GuestFiles guest) {
            return null;
        }

        @Override
        public @NonNull String proof(@NonNull GuestFiles guest, @NonNull List<NetworkCard> cards) {
            return "";
        }

        @Override
        public @NonNull String down(@NonNull List<String> leaving) {
            return "";
        }

        @Override
        public @NonNull String up(@NonNull List<NetworkCard> cards) {
            return "networkctl reload || exit $?";
        }
    };

    /**
     * ifupdown under systemd (a Debian Proxmox container) or OpenRC (Alpine, ifupdown-ng): one stanza per card in
     * interfaces.d, sourced in the way the guest's ifupdown reads ({@link Ifupdown}).
     */
    private static final Manager IFUPDOWN = new Manager() {

        @Override
        public boolean runs(@NonNull GuestFiles guest) throws IOException {
            return guest.isFile(INTERFACES) && (guest.exists(WANTS + "networking.service")
                || anyOf(guest, OPENRC_NETWORKING, false) && Ifupdown.underOpenRc(guest));
        }

        @Override
        public @NonNull String folder() {
            return IFUPDOWN_FOLDER;
        }

        @Override
        public @NonNull String fileOf(@NonNull NetworkCard card) {
            return this.folder() + "/" + OWN_PREFIX + card.guestName();
        }

        @Override
        public @NonNull String contentOf(@NonNull NetworkCard card, boolean perCard) {
            StringBuilder text = new StringBuilder(written(card)).append("auto ").append(card.guestName())
                .append("\niface ").append(card.guestName()).append(" inet static\n    address ")
                .append(card.address()).append('/').append(card.prefixLength()).append('\n');
            // A route that cannot be written never keeps the card itself from coming up at a boot.
            for (NetworkCard.Route route : card.routes()) {
                text.append("    up ").append(CardRoutes.replace(card, route, true)).append(" || true\n");
            }
            return text.toString();
        }

        @Override
        public boolean namesPerCard() {
            return false;
        }

        /** The line sourcing the card files appended, unless a line already has the guest's ifupdown read them. */
        @Override
        public Map.@Nullable Entry<String, String> sourced(@NonNull GuestFiles guest) throws IOException {
            Ifupdown ifupdown = Ifupdown.of(guest);
            String interfaces = guest.read(INTERFACES);
            for (String line : interfaces.split("\n")) {
                if (ifupdown.reads(line.trim().split("\\s+"))) {
                    return null;
                }
            }
            return Map.entry(INTERFACES, interfaces + (interfaces.isEmpty() || interfaces.endsWith("\n") ? "" : "\n")
                + "\n# Added by Hohenheim: the cards it sets up on its networks.\n" + ifupdown.line() + "\n");
        }

        @Override
        public @NonNull String proof(@NonNull GuestFiles guest, @NonNull List<NetworkCard> cards)
                throws IOException {
            return Ifupdown.of(guest).proof(cards);
        }

        @Override
        public @NonNull String down(@NonNull List<String> leaving) {
            StringBuilder lines = new StringBuilder();
            for (String name : leaving) {
                lines.append("ifdown --force ").append(HostShell.quote(name)).append(" >/dev/null 2>&1 || true\n");
            }
            return lines.toString();
        }

        /** ifup leaves a card that is up as it is, so the routes of a running guest are written beside it. */
        @Override
        public @NonNull String up(@NonNull List<NetworkCard> cards) {
            return "[ -z \"$up\" ] || ifup $up || exit $?\n" + CardRoutes.script(cards, true);
        }
    };

    /** Every manager Hohenheim sets a card up for, in the order a guest is read. */
    private static final List<Manager> MANAGERS = List.of(NETWORKD, IFUPDOWN);

    /** The folders whose every file the guest reads, so a file being written never sits in one before its rename. */
    private static final List<String> READ_WHOLE = Stream.concat(MANAGERS.stream().map(Manager::folder),
        Stream.of(LINK_FOLDER, RESOLVED_DROP_INS)).distinct().toList();

    /**
     * What one settle of a guest's cards writes, judged from its files before anything changes.
     *
     * @param cards    the managed extra cards the guest holds once it is applied
     * @param manager  the manager they are written for, null when the guest keeps none
     * @param writes   each file's next content, in the order written
     * @param removes  the files Hohenheim wrote for cards the guest no longer holds
     * @param changed  the guest's own file given a line so it reads the card files, null for none
     * @param links    a virtual machine's link files naming its cards by hardware address, each with its card;
     *                 written by the apply, whose caller reads the addresses once the devices exist
     * @param proof    shell lines proving, once written in a running guest, that it still reads its own files
     */
    record Plan(@NonNull String handle, @NonNull List<NetworkCard> cards, @Nullable Manager manager,
                @NonNull Map<String, String> writes, @NonNull List<String> removes,
                @NonNull Map<String, String> before, @NonNull Map<Manager, List<String>> leaving,
                @Nullable String changed, @NonNull Map<String, NetworkCard> links, @NonNull String proof) {

        /** @return whether applying it changes nothing in the guest and brings nothing up */
        boolean idle() {
            return this.writes.isEmpty() && this.removes.isEmpty() && this.cards.isEmpty();
        }
    }

    private final @NonNull IncusClient incus;

    IncusGuestCards(@NonNull IncusClient incus) {
        this.incus = incus;
    }

    /**
     * Reads the guest and judges what setting its managed cards up writes, changing nothing.
     *
     * @param cards   every card the guest holds once the change is made; only managed extra ones are set up
     * @param machine whether the guest is a virtual machine, whose cards are named by link files
     * @throws IOException a {@link GuestCardRefused} when its manager, resolver or a file of its own is one Hohenheim
     *                     cannot tell or change, or the guest cannot be read
     */
    @NonNull Plan judge(@NonNull String handle, @NonNull List<NetworkCard> cards, boolean machine)
            throws IOException {
        List<NetworkCard> managed = cards.stream().filter(NetworkCard::setUpInside).toList();
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle))) {
            GuestFiles guest = new GuestFiles(sftp);
            Manager manager = managed.isEmpty() ? null : managerOf(guest, managed.getFirst());
            boolean perCard = manager != null && perCard(guest, manager);
            Map<String, String> writes = new LinkedHashMap<>();
            Map<String, String> before = new LinkedHashMap<>();
            Set<String> kept = new LinkedHashSet<>();
            if (manager != null) {
                managed.forEach(card -> kept.add(manager.fileOf(card)));
            }
            List<String> removes = new ArrayList<>();
            Map<Manager, List<String>> leaving = new LinkedHashMap<>();
            for (Manager each : MANAGERS) {
                for (Map.Entry<String, String> own : guest.ownIn(each.folder()).entrySet()) {
                    String path = each.folder() + "/" + own.getKey();
                    if (!kept.contains(path)) {
                        removes.add(path);
                        before.put(path, own.getValue());
                        String name = own.getKey().substring(OWN_PREFIX.length()).replaceFirst("\\.network$", "");
                        if (SHELL_NAME.matcher(name).matches()) {
                            leaving.computeIfAbsent(each, key -> new ArrayList<>()).add(name);
                        } else {
                            Blast.log("GUEST CARDS:", handle, "removes", path, "without bringing down a card named",
                                "by it: its name is not one a shell is given");
                        }
                    }
                }
            }
            String changed = null;
            if (manager != null) {
                Map.Entry<String, String> sourced = manager.sourced(guest);
                if (sourced != null) {
                    changed = sourced.getKey();
                    before.put(changed, guest.read(changed));
                    writes.put(changed, sourced.getValue());
                }
                for (NetworkCard card : NetworkCard.routedOnce(managed)) {
                    String path = manager.fileOf(card);
                    String held = guest.isFile(path) ? guest.read(path) : null;
                    if (held != null && !held.startsWith(MARKER) || held == null && guest.exists(path)) {
                        throw refused("guest_card_file_not_ours", path, "file", path);
                    }
                    String next = manager.contentOf(card, perCard);
                    if (!next.equals(held)) {
                        writes.put(path, next);
                        before.put(path, held);
                    }
                }
            }
            Map<String, NetworkCard> links = new LinkedHashMap<>();
            if (machine) {
                if (!managed.isEmpty() && !anyOf(guest, NET_SETUP_LINK, true)) {
                    throw refused("guest_card_no_udev", managed.getFirst().guestName(), "card",
                        managed.getFirst().guestName());
                }
                for (NetworkCard card : managed) {
                    String path = linkOf(card);
                    String held = guest.isFile(path) ? guest.read(path) : null;
                    if (held != null && !held.startsWith(MARKER) || held == null && guest.exists(path)) {
                        throw refused("guest_card_file_not_ours", path, "file", path);
                    }
                    links.put(path, card);
                    before.put(path, held);
                }
                for (Map.Entry<String, String> own : guest.ownIn(LINK_FOLDER, LINK_PREFIX).entrySet()) {
                    String path = LINK_FOLDER + "/" + own.getKey();
                    if (!links.containsKey(path)) {
                        removes.add(path);
                        before.put(path, own.getValue());
                    }
                }
            }
            List<String> names = perCard ? List.of() : hostLines(managed);
            if (guest.isFile(HOSTS)) {
                String held = guest.read(HOSTS);
                String next = block(held, names);
                if (!next.equals(held)) {
                    writes.put(HOSTS, next);
                    before.put(HOSTS, held);
                }
            } else if (!names.isEmpty()) {
                throw refused("guest_card_no_hosts", HOSTS, "file", HOSTS);
            }
            return new Plan(handle, managed, manager, writes, removes, before, leaving, changed, links,
                manager == null ? "" : manager.proof(guest, managed));
        }
    }

    /**
     * Writes what {@code plan} judged and, on a running guest, proves the written files, then brings the cards leaving
     * down and the managed ones up; a failure puts back every file it changed before it is thrown.
     *
     * @param macs per device key, the hardware address the daemon gave it: a virtual machine's cards, whose link files
     *             name them, and its main card ({@link IncusNetworkPolicy#NIC}); empty for a container
     * @throws IOException a {@link GuestCardRefused} naming the file or the card that failed
     */
    @NonNull GuestCardOutcome apply(@NonNull Plan plan, boolean running, @NonNull Map<String, String> macs)
            throws IOException {
        if (plan.idle()) {
            return GuestCardOutcome.NONE;
        }
        String main = macs.get(IncusNetworkPolicy.NIC);
        for (NetworkCard card : plan.links().values()) {
            String mac = macs.get(card.bridge());
            if (mac == null || !HWADDR.matcher(mac).matches()) {
                throw new IOException("the daemon names no hardware address for card " + card.guestName());
            }
            if (mac.equalsIgnoreCase(String.valueOf(main))) {
                throw refused("guest_card_mac_main", card.guestName(), "card", card.guestName());
            }
        }
        String handle = plan.handle();
        List<String> done = new ArrayList<>();
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle))) {
            GuestFiles guest = new GuestFiles(sftp);
            try {
                if (plan.manager() != null) {
                    guest.folder(plan.manager().folder());
                }
                for (Map.Entry<String, String> write : plan.writes().entrySet()) {
                    guest.replace(write.getKey(), write.getValue());
                    done.add(write.getKey());
                }
                // Nothing live changes before the written files are proven: a failed proof leaves the network as it was.
                if (running && !plan.writes().isEmpty() && !plan.proof().isEmpty()) {
                    this.prove(handle, plan);
                }
                if (running) {
                    for (Map.Entry<Manager, List<String>> leaving : plan.leaving().entrySet()) {
                        this.run(handle, leaving.getKey().down(leaving.getValue()), leaving.getValue().getFirst());
                    }
                }
                for (String path : plan.removes()) {
                    sftp.remove(path);
                    done.add(path);
                }
                if (!plan.links().isEmpty()) {
                    guest.folder(LINK_FOLDER);
                }
                List<String> renames = new ArrayList<>();
                for (Map.Entry<String, NetworkCard> link : plan.links().entrySet()) {
                    NetworkCard card = link.getValue();
                    String mac = macs.get(card.bridge()).toLowerCase(Locale.ROOT);
                    String next = written(card) + "[Match]\nMACAddress=" + mac + "\nType=ether\nDriver=virtio_net\n"
                        + "\n[Link]\nName=" + card.guestName() + "\n";
                    if (!next.equals(plan.before().get(link.getKey()))) {
                        guest.replace(link.getKey(), next);
                        done.add(link.getKey());
                    }
                    renames.add(mac + "=" + card.guestName());
                }
                if (running && !renames.isEmpty()) {
                    this.rename(handle, renames);
                }
                List<String> missing = List.of();
                if (running && plan.manager() != null && !plan.cards().isEmpty()) {
                    missing = this.bringUp(handle, plan.manager(), plan.cards());
                }
                return new GuestCardOutcome(plan.changed(), missing);
            } catch (IOException | RuntimeException failed) {
                Map<String, String> left = undo(guest, plan, done);
                if (!left.isEmpty()) {
                    throw new GuestCardRefused(GuestCardRefused.key("guest_card_not_put_back")
                        .withArg("file", String.join(", ", left.keySet()))
                        .withArg("error", String.join("; ", left.values())),
                        "The cards inside '" + handle + "' failed (" + failed.getMessage() + ") and " + left.keySet()
                        + " could not be put back: " + left.values(), failed);
                }
                if (failed instanceof GuestCardRefused || failed instanceof GuestUnreachable) {
                    throw failed;
                }
                throw new GuestCardRefused(GuestCardRefused.key("guest_card_file_failed")
                    .withArg("file", done.isEmpty() ? handle : done.getLast())
                    .withArg("error", String.valueOf(failed.getMessage())),
                    "The cards inside '" + handle + "' could not be written: " + failed.getMessage(), failed);
            }
        }
    }

    /**
     * Puts back what an apply changed, newest first, and removes a file it left half written.
     *
     * @return per file that could not be put back or removed, why; empty when every one was
     */
    private static @NonNull Map<String, String> undo(@NonNull GuestFiles guest, @NonNull Plan plan,
                                                     @NonNull List<String> done) {
        Map<String, String> left = new LinkedHashMap<>();
        for (int index = done.size() - 1; index >= 0; index--) {
            String path = done.get(index);
            String held = plan.before().get(path);
            try {
                if (held == null) {
                    guest.sftp().remove(path);
                } else {
                    guest.replace(path, held);
                }
            } catch (IOException | RuntimeException failed) {
                Blast.log("GUEST CARDS:", plan.handle(), "could not put back", path, "-", failed.getMessage());
                left.put(path, String.valueOf(failed.getMessage()));
            }
        }
        Set<String> written = new LinkedHashSet<>(plan.writes().keySet());
        written.addAll(plan.links().keySet());
        for (String path : written) {
            String temporary = GuestFiles.temporaryOf(path);
            try {
                if (guest.exists(temporary)) {
                    guest.sftp().remove(temporary);
                }
            } catch (IOException | RuntimeException failed) {
                Blast.log("GUEST CARDS:", plan.handle(), "could not remove", temporary, "-", failed.getMessage());
                left.put(temporary, String.valueOf(failed.getMessage()));
            }
        }
        return left;
    }

    /**
     * @return whether a virtual machine's agent answers within {@link #AGENT_PROBE_MS} and it runs Linux, which holds
     *         {@code /etc/os-release}: the only guest Hohenheim sets a card up in; false for one it cannot read in that
     *         time, said to its operator to set by hand, so a slow agent never stalls a join
     */
    boolean linuxInside(@NonNull String handle) {
        return linuxInside(handle, Now.deadline(AGENT_PROBE));
    }

    /** {@link #linuxInside(String)} ending by {@code within}, never later than {@link #AGENT_PROBE_MS} from now. */
    boolean linuxInside(@NonNull String handle, Now.@NonNull Deadline within) {
        Now.Deadline probe = within.remaining().compareTo(AGENT_PROBE) < 0 ? within : Now.deadline(AGENT_PROBE);
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle, probe))) {
            // Debian's is a link into /usr/lib, so its presence is asked, never its kind.
            return new GuestFiles(sftp).exists(OS_RELEASE);
        } catch (IOException | RuntimeException unread) {
            Blast.log("GUEST CARDS:", handle, "could not be read inside -", unread.getMessage());
            return false;
        }
    }

    /**
     * @return {@code cards}, each managed one whose link file Hohenheim did not write in the virtual machine made
     *         unmanaged: a card it never set up there (one joined before a VM's cards were set up inside, W2) is left
     *         as its operator configured it
     */
    @NonNull List<NetworkCard> setUpBefore(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle))) {
            Map<String, String> own = new GuestFiles(sftp).ownIn(LINK_FOLDER, LINK_PREFIX);
            List<NetworkCard> judged = new ArrayList<>();
            for (NetworkCard card : cards) {
                boolean named = own.containsKey(linkOf(card).substring(LINK_FOLDER.length() + 1));
                judged.add(card.setUpInside() && !named ? card.withManaged(false) : card);
            }
            return judged;
        }
    }

    /**
     * Renames each running card carrying a hardware address to its name: only a physical device no bridge or bond
     * enslaves, the card already named left as it is; every card is judged before any is taken down, and a failure
     * brings back up what it took down.
     *
     * @param renames {@code mac=name} per card
     * @throws GuestCardRefused when a name is another device's, several devices carry the address, or the one that
     *                          carries it is enslaved inside the guest, nothing taken down; or when a step fails
     */
    private void rename(@NonNull String handle, @NonNull List<String> renames) throws IOException {
        String script = "set -u\nplan=\n"
            + "for pair in " + String.join(" ", renames) + "; do\n"
            + "  mac=${pair%%=*}; name=${pair#*=}\n"
            + "  if [ -e \"/sys/class/net/$name\" ]; then\n"
            + "    if [ -e \"/sys/class/net/$name/device\" ] && [ \"$(cat \"/sys/class/net/$name/address\")\" = \"$mac\" ];"
            + " then continue; fi\n"
            + "    echo \"" + RENAME_REFUSED + "guest_card_name_taken:$name:\"; exit 3\n"
            + "  fi\n"
            + "  found=; count=0; master=\n"
            + "  for d in /sys/class/net/*; do\n"
            + "    [ -e \"$d/device\" ] || continue\n"
            + "    [ \"$(cat \"$d/address\" 2>/dev/null)\" = \"$mac\" ] || continue\n"
            + "    if [ -e \"$d/master\" ]; then master=$(basename \"$(readlink \"$d/master\")\"); continue; fi\n"
            + "    found=${d##*/}; count=$((count + 1))\n"
            + "  done\n"
            + "  if [ \"$count\" -gt 1 ]; then echo \"" + RENAME_REFUSED + "guest_card_many_devices:$name:\"; exit 3; fi\n"
            + "  if [ \"$count\" -eq 0 ] && [ -n \"$master\" ]; then\n"
            + "    echo \"" + RENAME_REFUSED + "guest_card_enslaved:$name:$master\"; exit 3\n"
            + "  fi\n"
            + "  [ \"$count\" -eq 1 ] && plan=\"$plan $found=$name\"\n"
            + "done\n"
            + "taken=\n"
            + "restore() {\n"
            + "  for t in $taken; do k=${t%%=*}; n=${t#*=}\n"
            + "    if [ -e \"/sys/class/net/$n\" ]; then ip link set \"$n\" up; else ip link set \"$k\" up; fi\n"
            + "  done\n"
            + "}\n"
            + "for p in $plan; do\n"
            + "  k=${p%%=*}; name=${p#*=}\n"
            + "  if [ $(( $(cat \"/sys/class/net/$k/flags\") & 1 )) -eq 1 ]; then\n"
            + "    ip link set \"$k\" down || { restore; exit 4; }\n"
            + "    taken=\"$taken $k=$name\"\n"
            + "  fi\n"
            + "  ip link set \"$k\" name \"$name\" || { restore; exit 4; }\n"
            + "done\n";
        IncusClient.ExecResult result = GuestUnreachable.asking(handle, () -> this.incus.exec(handle,
            List.of("sh", "-c", script), Map.of(), APPLY_TIMEOUT_MS));
        String output = result.output().trim();
        if (result.exitCode() == 3 && output.startsWith(RENAME_REFUSED)) {
            String[] said = output.substring(RENAME_REFUSED.length()).split(":", 3);
            if (said.length == 3 && List.of("guest_card_name_taken", "guest_card_many_devices", "guest_card_enslaved")
                    .contains(said[0])) {
                throw GuestCardRefused.of(GuestCardRefused.key(said[0]).withArg("card", said[1])
                    .withArg("master", said[2]), "REFUSED (" + said[0] + ") for " + said[1] + " in '" + handle + "'");
            }
        }
        if (result.exitCode() != 0) {
            throw new GuestCardRefused(GuestCardRefused.key("guest_card_up_failed")
                .withArg("card", renames.getFirst().substring(renames.getFirst().indexOf('=') + 1))
                .withArg("output", output), "The cards inside '" + handle + "' could not be renamed: " + output, null);
        }
    }

    /** @return the link file naming a virtual machine's card at boot */
    private static @NonNull String linkOf(@NonNull NetworkCard card) {
        return LINK_FOLDER + "/" + LINK_PREFIX + card.guestName() + ".link";
    }

    /** @return whether the guest holds any of the paths: a file, or anything at all unless {@code fileOnly} */
    private static boolean anyOf(@NonNull GuestFiles guest, @NonNull List<String> paths, boolean fileOnly)
            throws IOException {
        for (String path : paths) {
            if (fileOnly ? guest.isFile(path) : guest.exists(path)) {
                return true;
            }
        }
        return false;
    }

    /** @return the manager the guest runs, judged by its files; refused when it is NetworkManager, none or two */
    private static @NonNull Manager managerOf(@NonNull GuestFiles guest, @NonNull NetworkCard card)
            throws IOException {
        if (guest.exists(WANTS + "NetworkManager.service")) {
            throw refused("guest_card_network_manager", card.guestName(), "card", card.guestName());
        }
        List<Manager> running = new ArrayList<>();
        for (Manager manager : MANAGERS) {
            if (manager.runs(guest)) {
                running.add(manager);
            }
        }
        if (running.size() == 1) {
            return running.getFirst();
        }
        throw refused(running.isEmpty() ? "guest_card_no_manager" : "guest_card_two_managers", card.guestName(),
            "card", card.guestName());
    }

    /**
     * @return whether the card's names go to systemd-resolved per card (networkd beside resolved's stub), else the
     *         guest's hosts file names them
     */
    private static boolean perCard(@NonNull GuestFiles guest, @NonNull Manager manager) throws IOException {
        ResolvConf conf = resolvConfOf(guest);
        switch (conf) {
            case STUB_LINK:
                return manager.namesPerCard();
            case RESOLVED_LINK, OTHER_LINK:
                return false;
            case ODD:
                throw refused("guest_card_resolver_odd", RESOLV_CONF, "file", RESOLV_CONF);
            case FILE, ABSENT:
                break;
        }
        // A plain resolv.conf, or none: names come from the hosts file, which must be one the guest reads.
        if (guest.isFile(NSSWITCH)) {
            for (String line : guest.read(NSSWITCH).split("\n")) {
                String[] words = line.trim().split("\\s+");
                if (words.length > 0 && words[0].equals("hosts:") && !List.of(words).contains("files")) {
                    throw refused("guest_card_hosts_unread", NSSWITCH, "file", NSSWITCH);
                }
            }
        }
        return false;
    }

    /** @return what the guest's {@code /etc/resolv.conf} is, read off its own files */
    private static @NonNull ResolvConf resolvConfOf(@NonNull GuestFiles guest) throws IOException {
        FilesystemNodeKind kind = guest.kindOf(RESOLV_CONF);
        if (kind == null) {
            return ResolvConf.ABSENT;
        }
        if (kind == FilesystemNodeKind.FILE) {
            return ResolvConf.FILE;
        }
        if (kind != FilesystemNodeKind.SYMLINK) {
            return ResolvConf.ODD;
        }
        String target = guest.sftp().readLink(RESOLV_CONF);
        return target.endsWith(RESOLVED_STUB) ? ResolvConf.STUB_LINK
            : target.endsWith(RESOLVED_LIST) ? ResolvConf.RESOLVED_LINK : ResolvConf.OTHER_LINK;
    }

    /**
     * @return what sets the guest's name server: systemd-resolved where resolv.conf links to it, a plain file unless a
     *         DHCP client rewrites it, anything else (NetworkManager, a link elsewhere) its operator's
     */
    private static @NonNull GuestResolver resolverOf(@NonNull GuestFiles guest) throws IOException {
        if (guest.exists(WANTS + "NetworkManager.service")) {
            return GuestResolver.OTHER;
        }
        return switch (resolvConfOf(guest)) {
            case STUB_LINK, RESOLVED_LINK -> GuestResolver.RESOLVED;
            case OTHER_LINK, ODD -> GuestResolver.OTHER;
            case FILE, ABSENT -> guest.isFile(INTERFACES) && dhcpInInterfaces(guest.read(INTERFACES))
                ? GuestResolver.DHCP_CLIENT : GuestResolver.FILE;
        };
    }

    /** @return whether an interfaces file takes an address by DHCP, whose client rewrites resolv.conf */
    private static boolean dhcpInInterfaces(@NonNull String interfaces) {
        for (String line : interfaces.split("\n")) {
            String[] words = line.trim().split("\\s+");
            if (words.length >= 4 && words[0].equals("iface") && words[3].equals("dhcp")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads where the guest asks for names, through the same files {@link #judge} reads, ending by {@code within}.
     *
     * AIDEV-NOTE: the session's switch, its INIT and its every request each wait at most what is left of
     * {@code within} when they start (IncusSftp#open with a deadline), so a read of several files ends by the bound
     * its caller holds.
     *
     * @param running whether it runs, so systemd-resolved's live list of servers can be read
     */
    GuestNameServerSupport.@NonNull NameServer nameServer(@NonNull String handle, boolean running,
                                                         Now.@NonNull Deadline within) throws IOException {
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle, within))) {
            return readNameServer(new GuestFiles(sftp), running);
        }
    }

    /**
     * Writes {@code address} as the guest's one name server: for systemd-resolved a drop-in of Hohenheim's naming it
     * for every domain ({@code Domains=~.}, ahead of what DHCP hands out; a running guest's resolved is restarted,
     * the guest never), for a plain resolv.conf its nameserver lines, every other line kept. A resolver Hohenheim does
     * not write is left as it is.
     *
     * AIDEV-NOTE: Hohenheim's own cards keep their names: a card's {@code Domains=~<its network>} is a longer route
     * than {@code ~.}, so systemd-resolved still asks the network's own server for them.
     *
     * @return the read after it
     * @throws GuestCardRefused naming what printed, when the running resolver did not restart; the file is then put
     *                          back as it was, as it is when the restart cannot be asked at all
     * @throws GuestNameServerSupport.WrittenUnread when the write took and only the read after it failed
     */
    GuestNameServerSupport.@NonNull NameServer setNameServer(@NonNull String handle, @NonNull String address,
                                                             boolean running) throws IOException {
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle))) {
            GuestFiles guest = new GuestFiles(sftp);
            GuestResolver resolver = resolverOf(guest);
            switch (resolver) {
                case RESOLVED -> {
                    String held = guest.isFile(RESOLVED_OWN) ? guest.read(RESOLVED_OWN) : null;
                    if (held != null && !held.startsWith(MARKER)) {
                        throw refused("guest_card_file_not_ours", RESOLVED_OWN, "file", RESOLVED_OWN);
                    }
                    guest.folder(RESOLVED_DROP_INS);
                    guest.replace(RESOLVED_OWN, MARKER + ": the name server set from its local network's page.\n"
                        + "[Resolve]\nDNS=" + address + "\nDomains=~.\n");
                    if (running) {
                        IncusClient.ExecResult result;
                        try {
                            result = GuestUnreachable.asking(handle, () -> this.incus.exec(handle,
                                List.of("systemctl", "try-restart", "systemd-resolved.service"), Map.of(),
                                RESOLVER_RESTART_MS));
                        } catch (IOException | RuntimeException unasked) {
                            putBack(guest, held);
                            throw unasked;
                        }
                        if (result.exitCode() != 0) {
                            putBack(guest, held);
                            throw new GuestCardRefused(GuestCardRefused.key("guest_name_server_not_taken")
                                .withArg("output", result.output().trim()), "The name server inside '" + handle
                                + "' was not taken: " + result.output().trim(), null);
                        }
                    }
                }
                case FILE -> guest.replace(RESOLV_CONF, withNameServer(guest.isFile(RESOLV_CONF)
                    ? guest.read(RESOLV_CONF) : "", address));
                case DHCP_CLIENT, OTHER, UNREAD -> {
                    // Its operator's to change: nothing is written.
                }
            }
            try {
                return readNameServer(guest, running);
            } catch (IOException | RuntimeException unread) {
                if (!resolver.written()) {
                    throw unread;
                }
                throw new GuestNameServerSupport.WrittenUnread(unread);
            }
        }
    }

    /** Puts Hohenheim's resolved drop-in back as it was before a name server was written: removed when it had none. */
    private static void putBack(@NonNull GuestFiles guest, @Nullable String held) throws IOException {
        if (held == null) {
            guest.sftp().remove(RESOLVED_OWN);
        } else {
            guest.replace(RESOLVED_OWN, held);
        }
    }

    /** @return where the guest asks for names, read off its files */
    private static GuestNameServerSupport.@NonNull NameServer readNameServer(@NonNull GuestFiles guest,
                                                                             boolean running) throws IOException {
        GuestResolver resolver = resolverOf(guest);
        List<String> asks = switch (resolver) {
            case RESOLVED -> {
                if (guest.isFile(RESOLVED_OWN)) {
                    yield settingOf(guest.read(RESOLVED_OWN), "DNS");
                }
                if (running && guest.isFile(RESOLVED_LIST)) {
                    yield nameServersOf(guest.read(RESOLVED_LIST));
                }
                yield guest.isFile(RESOLVED_CONF) ? settingOf(guest.read(RESOLVED_CONF), "DNS") : List.of();
            }
            case FILE, DHCP_CLIENT -> guest.isFile(RESOLV_CONF) ? nameServersOf(guest.read(RESOLV_CONF)) : List.of();
            case OTHER -> {
                try {
                    yield nameServersOf(guest.read(RESOLV_CONF));
                } catch (IOException unread) {
                    yield List.of();
                }
            }
            case UNREAD -> List.of();
        };
        return new GuestNameServerSupport.NameServer(resolver, asks);
    }

    /** @return the addresses of a resolv.conf's nameserver lines, in order */
    static @NonNull List<String> nameServersOf(@NonNull String resolvConf) {
        List<String> servers = new ArrayList<>();
        for (String line : resolvConf.split("\n")) {
            String[] words = line.trim().split("\\s+");
            if (words.length >= 2 && words[0].equals("nameserver")) {
                servers.add(words[1]);
            }
        }
        return servers;
    }

    /** @return the addresses an ini file's {@code key=} lines name, in order, a port or interface after them dropped */
    private static @NonNull List<String> settingOf(@NonNull String ini, @NonNull String key) {
        List<String> values = new ArrayList<>();
        for (String line : ini.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(key + "=")) {
                for (String value : trimmed.substring(key.length() + 1).trim().split("\\s+")) {
                    String bare = value.replaceFirst("[#%].*$", "");
                    if (!bare.isEmpty()) {
                        values.add(bare);
                    }
                }
            }
        }
        return values;
    }

    /** @return a resolv.conf naming {@code address} as its one name server, every other line kept */
    static @NonNull String withNameServer(@NonNull String resolvConf, @NonNull String address) {
        List<String> kept = new ArrayList<>();
        for (String line : resolvConf.split("\n", -1)) {
            String[] words = line.trim().split("\\s+");
            if (!(words.length >= 1 && words[0].equals("nameserver")) && !line.startsWith(MARKER)) {
                kept.add(line);
            }
        }
        String rest = String.join("\n", kept).strip();
        return MARKER + ": the name server set from its local network's page.\nnameserver " + address + "\n"
            + (rest.isEmpty() ? "" : rest + "\n");
    }

    /** @return the hosts lines naming every network the cards are on, each name once */
    private static @NonNull List<String> hostLines(@NonNull List<NetworkCard> cards) {
        Map<String, String> names = new LinkedHashMap<>();
        for (NetworkCard card : cards) {
            card.names().forEach(names::putIfAbsent);
        }
        List<String> lines = new ArrayList<>();
        names.forEach((name, address) -> lines.add(address + "\t" + name));
        return lines;
    }

    /**
     * @return {@code held} with Hohenheim's marked block holding {@code lines} at its end, or without it for none;
     *         every other byte as it was
     * @throws GuestCardRefused when the file holds the block unbalanced or twice
     */
    static @NonNull String block(@NonNull String held, @NonNull List<String> lines) throws GuestCardRefused {
        List<String> kept = new ArrayList<>();
        boolean inside = false;
        boolean seen = false;
        for (String line : held.split("\n", -1)) {
            if (line.equals(BEGIN)) {
                if (inside || seen) {
                    throw refused("guest_card_marker_broken", HOSTS, "file", HOSTS);
                }
                inside = true;
                seen = true;
            } else if (line.equals(END)) {
                if (!inside) {
                    throw refused("guest_card_marker_broken", HOSTS, "file", HOSTS);
                }
                inside = false;
            } else if (!inside) {
                kept.add(line);
            }
        }
        if (inside) {
            throw refused("guest_card_marker_broken", HOSTS, "file", HOSTS);
        }
        String rest = String.join("\n", kept);
        if (lines.isEmpty()) {
            return rest;
        }
        return rest + (rest.isEmpty() || rest.endsWith("\n") ? "" : "\n") + BEGIN + "\n" + String.join("\n", lines)
            + "\n" + END + "\n";
    }

    /** @return the names of the cards not there to bring up yet, the others brought up */
    private @NonNull List<String> bringUp(@NonNull String handle, @NonNull Manager manager,
                                          @NonNull List<NetworkCard> cards) throws IOException {
        List<String> names = cards.stream().map(NetworkCard::guestName).toList();
        String script = "up=; missing=\nfor n in " + String.join(" ", names) + "; do\n"
            + "  if [ -e /sys/class/net/$n ]; then up=\"$up $n\"; else missing=\"$missing $n\"; fi\ndone\n"
            + manager.up(NetworkCard.routedOnce(cards)) + "\necho \"" + MISSING + "$missing\"\n";
        String output = this.run(handle, script, names.getFirst());
        for (String line : output.split("\n")) {
            if (line.startsWith(MISSING)) {
                String rest = line.substring(MISSING.length()).trim();
                return rest.isEmpty() ? List.of() : List.of(rest.split("\\s+"));
            }
        }
        return List.of();
    }

    /** Runs shell lines inside the running guest; a failure is refused naming the card and what they printed. */
    private @NonNull String run(@NonNull String handle, @NonNull String lines, @NonNull String card)
            throws IOException {
        if (lines.isBlank()) {
            return "";
        }
        IncusClient.ExecResult result = this.inside(handle, lines);
        if (result.exitCode() != 0) {
            throw new GuestCardRefused(GuestCardRefused.key("guest_card_up_failed").withArg("card", card)
                .withArg("output", result.output().trim()), "The cards inside '" + handle + "' could not be brought"
                + " up or down (" + lines.trim().replace('\n', ';') + "): " + result.output().trim(), null);
        }
        return result.output();
    }

    /** Proves the written files still parse with every card in them; refused, naming what the guest read, if not. */
    private void prove(@NonNull String handle, @NonNull Plan plan) throws IOException {
        IncusClient.ExecResult result = this.inside(handle, plan.proof());
        if (result.exitCode() != 0) {
            String card = plan.cards().getFirst().guestName();
            throw new GuestCardRefused(GuestCardRefused.key("guest_card_interfaces_unparsed")
                .withArg("file", INTERFACES).withArg("card", card).withArg("output", result.output().trim()),
                "REFUSED (guest_card_interfaces_unparsed) for '" + handle + "': " + result.output().trim(), null);
        }
    }

    /** @return what shell lines did inside the running guest, within {@link #APPLY_TIMEOUT_MS} */
    private IncusClient.@NonNull ExecResult inside(@NonNull String handle, @NonNull String lines) throws IOException {
        return GuestUnreachable.asking(handle, () -> this.incus.exec(handle, List.of("sh", "-c", lines), Map.of(),
            APPLY_TIMEOUT_MS));
    }

    /** @return a refusal in the words of {@code key}, its one argument given */
    private static @NonNull GuestCardRefused refused(@NonNull String key, @NonNull String about, @NonNull String arg,
                                                     @NonNull String value) {
        return GuestCardRefused.of(GuestCardRefused.key(key).withArg(arg, value), "REFUSED (" + key + ") for "
            + about);
    }

    /** @return the first line of a card's file, saying who wrote it */
    private static @NonNull String written(@NonNull NetworkCard card) {
        return MARKER + ": the card on network " + card.domain() + ", rewritten at every change.\n";
    }

    /** The guest's files as the card set-up reads and writes them, through one sftp session. */
    private record GuestFiles(@NonNull IncusSftp sftp) {

        @Nullable FilesystemNodeKind kindOf(@NonNull String path) throws IOException {
            try {
                return this.sftp.lstat(path).kind();
            } catch (FileNotFoundException absent) {
                return null;
            }
        }

        boolean exists(@NonNull String path) throws IOException {
            return this.kindOf(path) != null;
        }

        boolean isFile(@NonNull String path) throws IOException {
            return this.kindOf(path) == FilesystemNodeKind.FILE;
        }

        @NonNull String read(@NonNull String path) throws IOException {
            try (InputStream in = this.sftp.openRead(path)) {
                byte[] bytes = in.readNBytes(MAX_FILE_BYTES + 1);
                if (bytes.length > MAX_FILE_BYTES) {
                    throw refused("guest_card_file_large", path, "file", path);
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }

        /** @return the files Hohenheim wrote in a folder (its name and its marker line) with their content */
        @NonNull Map<String, String> ownIn(@NonNull String folder) throws IOException {
            return this.ownIn(folder, OWN_PREFIX);
        }

        /** @return the files Hohenheim wrote in a folder, named starting {@code prefix}, with their content */
        @NonNull Map<String, String> ownIn(@NonNull String folder, @NonNull String prefix) throws IOException {
            Map<String, String> own = new LinkedHashMap<>();
            if (this.kindOf(folder) != FilesystemNodeKind.DIRECTORY) {
                return own;
            }
            for (IncusSftp.Named child : this.sftp.list(folder, 4096)) {
                if (child.name().startsWith(prefix) && child.attributes().kind() == FilesystemNodeKind.FILE) {
                    String content = this.read(folder + "/" + child.name());
                    if (content.startsWith(MARKER)) {
                        own.put(child.name(), content);
                    }
                }
            }
            return own;
        }

        /** Makes a folder owned as its parent, when it is absent. */
        void folder(@NonNull String folder) throws IOException {
            if (this.exists(folder)) {
                return;
            }
            IncusSftp.Attributes parent = this.sftp.lstat(folder.substring(0, folder.lastIndexOf('/')));
            this.sftp.makeDirectory(folder, new IncusSftp.Change(parent.uid(), parent.gid(), 0755, null));
        }

        /**
         * Writes a file whole as a new file renamed over it ({@link #temporaryOf}): its owner and mode kept, a new one
         * owned as its folder and readable by all.
         */
        void replace(@NonNull String path, @NonNull String content) throws IOException {
            String folder = path.substring(0, path.lastIndexOf('/'));
            String temporary = temporaryOf(path);
            IncusSftp.Attributes held = this.isFile(path) ? this.sftp.lstat(path) : null;
            IncusSftp.Attributes owner = held != null ? held : this.sftp.lstat(folder);
            int mode = held != null ? held.mode() & 07777 : 0644;
            if (this.exists(temporary)) {
                this.sftp.remove(temporary);
            }
            this.sftp.write(temporary, new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                new IncusSftp.Change(owner.uid(), owner.gid(), mode, null));
            try {
                this.sftp.rename(temporary, path);
            } catch (IOException failed) {
                this.sftp.remove(temporary);
                throw failed;
            }
        }

        /**
         * @return where a file is written before its rename: beside it, or beside its folder when the guest reads that
         *         folder whole ({@link #READ_WHOLE}), so a half-written file is never read
         */
        static @NonNull String temporaryOf(@NonNull String path) {
            int slash = path.lastIndexOf('/');
            String folder = path.substring(0, slash);
            String beside = READ_WHOLE.contains(folder) ? folder.substring(0, folder.lastIndexOf('/')) : folder;
            return beside + "/.hohenheim-new-" + path.substring(slash + 1);
        }
    }
}
