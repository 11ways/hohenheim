package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusSftp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

        /** @return the shell lines bringing up the cards the shell variable {@code $up} names */
        @NonNull String up();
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
        public @NonNull String down(@NonNull List<String> leaving) {
            return "";
        }

        @Override
        public @NonNull String up() {
            return "networkctl reload";
        }
    };

    /** ifupdown under systemd (a Debian Proxmox container): one stanza per card in interfaces.d, sourced. */
    private static final Manager IFUPDOWN = new Manager() {

        private static final String SOURCE = "source /etc/network/interfaces.d/hohenheim-*";

        @Override
        public boolean runs(@NonNull GuestFiles guest) throws IOException {
            return guest.exists(WANTS + "networking.service") && guest.isFile(INTERFACES);
        }

        @Override
        public @NonNull String folder() {
            return "/etc/network/interfaces.d";
        }

        @Override
        public @NonNull String fileOf(@NonNull NetworkCard card) {
            return this.folder() + "/" + OWN_PREFIX + card.guestName();
        }

        @Override
        public @NonNull String contentOf(@NonNull NetworkCard card, boolean perCard) {
            return written(card) + "auto " + card.guestName() + "\niface " + card.guestName() + " inet static\n"
                + "    address " + card.address() + "/" + card.prefixLength() + "\n";
        }

        @Override
        public boolean namesPerCard() {
            return false;
        }

        /** The line sourcing the card files appended, unless a line sources the whole folder or them already. */
        @Override
        public Map.@Nullable Entry<String, String> sourced(@NonNull GuestFiles guest) throws IOException {
            String interfaces = guest.read(INTERFACES);
            for (String line : interfaces.split("\n")) {
                String[] words = line.trim().split("\\s+");
                if (words.length == 2 && (words[0].equals("source") && (words[1].equals(SOURCE.substring(7))
                        || words[1].equals(this.folder() + "/*") || words[1].equals("interfaces.d/*"))
                        || words[0].equals("source-directory") && (words[1].equals(this.folder())
                        || words[1].equals("interfaces.d")))) {
                    return null;
                }
            }
            return Map.entry(INTERFACES, interfaces + (interfaces.isEmpty() || interfaces.endsWith("\n") ? "" : "\n")
                + "\n# Added by Hohenheim: the cards it sets up on its networks.\n" + SOURCE + "\n");
        }

        @Override
        public @NonNull String down(@NonNull List<String> leaving) {
            StringBuilder lines = new StringBuilder();
            for (String name : leaving) {
                lines.append("ifdown --force ").append(name).append(" >/dev/null 2>&1 || true\n");
            }
            return lines.toString();
        }

        @Override
        public @NonNull String up() {
            return "[ -z \"$up\" ] || ifup $up";
        }
    };

    /** Every manager Hohenheim sets a card up for, in the order a guest is read. */
    private static final List<Manager> MANAGERS = List.of(NETWORKD, IFUPDOWN);

    /**
     * What one settle of a guest's cards writes, judged from its files before anything changes.
     *
     * @param cards    the managed extra cards the guest holds once it is applied
     * @param manager  the manager they are written for, null when the guest keeps none
     * @param writes   each file's next content, in the order written
     * @param removes  the files Hohenheim wrote for cards the guest no longer holds
     * @param before   each written or removed file's content before, null for one that did not exist
     * @param leaving  per manager, the cards' names whose files go, brought down first
     * @param changed  the guest's own file given a line so it reads the card files, null for none
     */
    record Plan(@NonNull String handle, @NonNull List<NetworkCard> cards, @Nullable Manager manager,
                @NonNull Map<String, String> writes, @NonNull List<String> removes,
                @NonNull Map<String, String> before, @NonNull Map<Manager, List<String>> leaving,
                @Nullable String changed) {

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
     * @param cards every card the guest holds once the change is made; only managed extra ones are set up
     * @throws IOException a {@link GuestCardRefused} when its manager, resolver or a file of its own is one Hohenheim
     *                     cannot tell or change, or the guest cannot be read
     */
    @NonNull Plan judge(@NonNull String handle, @NonNull List<NetworkCard> cards) throws IOException {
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
                        leaving.computeIfAbsent(each, key -> new ArrayList<>()).add(own.getKey()
                            .substring(OWN_PREFIX.length()).replaceFirst("\\.network$", ""));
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
                for (NetworkCard card : managed) {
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
            return new Plan(handle, managed, manager, writes, removes, before, leaving, changed);
        }
    }

    /**
     * Writes what {@code plan} judged and, on a running guest, brings the cards leaving down first and the managed ones
     * up after; a failure puts back every file it changed before it is thrown.
     *
     * @throws IOException a {@link GuestCardRefused} naming the file or the card that failed
     */
    @NonNull GuestCardOutcome apply(@NonNull Plan plan, boolean running) throws IOException {
        if (plan.idle()) {
            return GuestCardOutcome.NONE;
        }
        String handle = plan.handle();
        List<String> done = new ArrayList<>();
        try (IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle))) {
            GuestFiles guest = new GuestFiles(sftp);
            try {
                if (running) {
                    for (Map.Entry<Manager, List<String>> leaving : plan.leaving().entrySet()) {
                        this.run(handle, leaving.getKey().down(leaving.getValue()), leaving.getValue().getFirst());
                    }
                }
                for (String path : plan.removes()) {
                    sftp.remove(path);
                    done.add(path);
                }
                if (plan.manager() != null) {
                    guest.folder(plan.manager().folder());
                }
                for (Map.Entry<String, String> write : plan.writes().entrySet()) {
                    guest.replace(write.getKey(), write.getValue());
                    done.add(write.getKey());
                }
                List<String> missing = List.of();
                if (running && plan.manager() != null && !plan.cards().isEmpty()) {
                    missing = this.bringUp(handle, plan.manager(), plan.cards());
                }
                return new GuestCardOutcome(plan.changed(), missing);
            } catch (IOException | RuntimeException failed) {
                undo(guest, plan, done);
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

    /** Puts back what an apply changed, newest first; what cannot be put back is logged beside its cause. */
    private static void undo(@NonNull GuestFiles guest, @NonNull Plan plan, @NonNull List<String> done) {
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
            }
        }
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
        FilesystemNodeKind kind = guest.kindOf(RESOLV_CONF);
        if (kind == FilesystemNodeKind.SYMLINK) {
            return manager.namesPerCard() && guest.sftp().readLink(RESOLV_CONF).endsWith(RESOLVED_STUB);
        }
        if (kind != null && kind != FilesystemNodeKind.FILE) {
            throw refused("guest_card_resolver_odd", RESOLV_CONF, "file", RESOLV_CONF);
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
            + manager.up() + " || exit $?\necho \"" + MISSING + "$missing\"\n";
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
        IncusClient.ExecResult result = GuestUnreachable.asking(handle, () -> this.incus.exec(handle,
            List.of("sh", "-c", lines), Map.of(), APPLY_TIMEOUT_MS));
        if (result.exitCode() != 0) {
            throw new GuestCardRefused(GuestCardRefused.key("guest_card_up_failed").withArg("card", card)
                .withArg("output", result.output().trim()), "The cards inside '" + handle + "' could not be brought"
                + " up or down (" + lines.trim().replace('\n', ';') + "): " + result.output().trim(), null);
        }
        return result.output();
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
            Map<String, String> own = new LinkedHashMap<>();
            if (this.kindOf(folder) != FilesystemNodeKind.DIRECTORY) {
                return own;
            }
            for (IncusSftp.Named child : this.sftp.list(folder, 4096)) {
                if (child.name().startsWith(OWN_PREFIX) && child.attributes().kind() == FilesystemNodeKind.FILE) {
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
         * Writes a file whole as a new file beside it, renamed over it: its owner and mode kept, a new one owned as its
         * folder and readable by all.
         */
        void replace(@NonNull String path, @NonNull String content) throws IOException {
            int slash = path.lastIndexOf('/');
            String folder = path.substring(0, slash);
            String temporary = folder + "/.hohenheim-new-" + path.substring(slash + 1);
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
    }
}
