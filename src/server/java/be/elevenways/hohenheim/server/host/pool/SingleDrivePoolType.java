package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pool of one whole drive (D1, 2026-12-16): the drive erased and given one XFS filesystem with project quotas, the
 * fast area kind, mounted at the pool's place by its own unit and registered as a storage area of the server under
 * the pool's name, so app folders with size limits, volume moves and database servers work on it as on any fast area.
 * It protects against nothing.
 *
 * AIDEV-NOTE: erasing is irreversible, so a drive that holds anything is taken only when its serial is named under
 * confirm AND the reading its preview showed (a token of what the helper read on it) still holds; a drive whose
 * content no read can name (not blank, no signature, no partition) is refused, never erased, and so is one SMART says
 * is failing unless its serial is named under failing too. A drive root did not allow a pool at install is allowed by
 * the same confirm (pool-admit, the operator's act per drive); the helper itself refuses the system's drive and one a
 * mount, an array or a volume holds, whoever asks.
 *
 * AIDEV-NOTE: away and back as a pool of drives as they are (JoinedPoolWatch waits on it through pool-one watch): the
 * drive gone closes the place (its mount let go of, the mount point empty and immutable), the apps whose folders or
 * shared folders lie there are stopped and refused a start; back, it opens by itself and they start again. XFS keeps
 * no checksums of file content, so there is no check of its files: the read says so, never a check that passed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SingleDrivePoolType implements DiskPoolType {

    public static final Identifier ID = HohenheimIds.id("single");

    /** The mount points that make a drive the server's own: its root, boot and swap. */
    private static final Set<String> SYSTEM_MOUNTS = Set.of("/", "/boot", "/boot/efi", "[SWAP]");

    /** What the helper's make prints once the filesystem is there: made now or found made. */
    private static final Pattern MADE = Pattern.compile("(?m)^(made|already) ([0-9a-f-]{36})$");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public int leastDrives() {
        return 1;
    }

    @Override
    public int mayFail() {
        return 0;
    }

    @Override
    public boolean erasesDrives() {
        return true;
    }

    @Override
    public int helperNeeded() {
        return PrivilegedHelper.Verb.POOL_ONE.since();
    }

    @Override
    public boolean hasPage() {
        return true;
    }

    /** Board FO184 was approved with two cards; the card of this kind waits for a board of its own. */
    @Override
    public boolean onKindChoice() {
        return false;
    }

    @Override
    public PrivilegedHelper.@NonNull Verb watchedThrough() {
        return PrivilegedHelper.Verb.POOL_ONE;
    }

    @Override
    public @NonNull ProgramUse programs() {
        return ProgramUses.SINGLE_DRIVE_POOLS;
    }

    @Override
    public @NonNull List<DiskPoolVerbs.Verb> verbs() {
        return List.of(DiskPoolVerbs.MAKE, DiskPoolVerbs.TAKE_APART);
    }

    @Override
    public @NonNull List<DiskPoolSteps.Work> works() {
        return List.of(DiskPoolWorks.FORMAT, DiskPoolWorks.TAKE_APART);
    }

    @Override
    public DiskPoolSteps.@NonNull Work making() {
        return DiskPoolWorks.FORMAT;
    }

    // -- what the helper reads ------------------------------------------------------------------------------------

    /**
     * One partition of a drive.
     *
     * @param label its partition label, null for none
     * @param type  its partition type in words as lsblk names it, null for none
     */
    record Part(int number, long bytes, @Nullable String label, @Nullable String type) {
    }

    /**
     * One signature libblkid finds on a drive.
     *
     * @param on    the partition it lies on, 0 for the whole drive
     * @param label its label (a filesystem's, a ZFS pool's name, a RAID set's), null for none
     */
    record Signature(int on, @NonNull String type, @Nullable String label) {
    }

    /**
     * A drive as pool-one's read saw it, nothing touched.
     *
     * @param table  the type of its partition table, null for none
     * @param mounts where anything on it is mounted
     * @param held   what holds it or one of its partitions open
     * @param blank  for a drive with no partition and no signature, whether its first and last MiB read as zeros;
     *               null for any other
     * @param text   the read's own lines, whose digest is the token a making is confirmed against
     */
    public record Reading(@NonNull String serial, long bytes, boolean rotational, @Nullable String table,
                   @NonNull List<Part> parts, @NonNull List<Signature> signatures, @NonNull List<String> mounts,
                   @NonNull List<String> held, @Nullable Boolean blank, @NonNull String text) {

        /** @return whether it holds anything at all a read names */
        public boolean holdsAnything() {
            return !this.parts.isEmpty() || !this.signatures.isEmpty();
        }

        /** @return whether it holds what no read can name: no partition, no signature, and not blank */
        boolean unknown() {
            return !this.holdsAnything() && !Boolean.TRUE.equals(this.blank);
        }

        /** @return whether the server's own system lies on it */
        boolean system() {
            return this.mounts.stream().anyMatch(SYSTEM_MOUNTS::contains);
        }

        /** @return whether the signature is its partition table itself (or GPT's protective MBR) */
        boolean isTable(@NonNull Signature signature) {
            return signature.on() == 0 && !this.parts.isEmpty() && (signature.type().equals(this.table)
                || "gpt".equals(this.table) && "PMBR".equals(signature.type()));
        }

        /**
         * @return what it holds in the read's own terms, no words: its table with its count of partitions in brackets
         *         and each other signature with its label and its partition in brackets; "-" for nothing
         */
        @NonNull String terms() {
            List<String> held = new ArrayList<>();
            if (this.table != null) {
                held.add(this.table + "[" + this.parts.size() + "]");
            }
            for (Signature signature : this.signatures) {
                if (!this.isTable(signature)) {
                    held.add(signature.type() + (signature.label() == null ? "" : " " + signature.label())
                        + (signature.on() == 0 ? "" : "[" + signature.on() + "]"));
                }
            }
            return held.isEmpty() ? "-" : String.join(", ", held);
        }

        /** @return the token of this reading: the first 12 hexadecimal digits of the SHA-256 of its lines */
        public @NonNull String token() {
            return DigestAlgorithm.SHA_256.hex(this.text.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
        }
    }

    /** @return what pool-one's read printed of one drive, null for a drive it did not name */
    static @Nullable Reading parseReading(@NonNull String text, @NonNull String serial) {
        long bytes = -1;
        boolean rotational = false;
        String table = null;
        List<Part> parts = new ArrayList<>();
        List<Signature> signatures = new ArrayList<>();
        List<String> mounts = new ArrayList<>();
        List<String> held = new ArrayList<>();
        Boolean blank = null;
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            String[] word = trimmed.split(" ", 5);
            if (!trimmed.startsWith("@@")) {
                continue;
            }
            lines.add(trimmed);
            switch (word[0]) {
                case "@@disk" -> {
                    if (word.length >= 4 && word[1].equals(serial)) {
                        bytes = Long.parseLong(word[2]);
                        rotational = "1".equals(word[3]);
                    }
                }
                case "@@table" -> table = rest(word, 1);
                case "@@part" -> parts.add(new Part(Integer.parseInt(word[1]), Long.parseLong(word[2]),
                    "-".equals(word[3]) ? null : word[3], rest(word, 4)));
                case "@@sig" -> {
                    // wipefs prints a signature once per place it found it (ZFS keeps four labels, FAT a backup boot
                    // sector): what a drive holds is each signature once.
                    Signature signature = new Signature(Integer.parseInt(word[1]), word[2], rest(word, 3));
                    if (!signatures.contains(signature)) {
                        signatures.add(signature);
                    }
                }
                case "@@mount" -> mounts.add(Objects.requireNonNull(rest(word, 1)));
                case "@@held" -> held.add(Objects.requireNonNull(rest(word, 1)));
                case "@@blank" -> blank = "yes".equals(word[1]);
                default -> {
                }
            }
        }
        return bytes < 0 ? null : new Reading(serial, bytes, rotational, table, List.copyOf(parts),
            List.copyOf(signatures), List.copyOf(mounts), List.copyOf(held), blank, String.join("\n", lines));
    }

    /** @return the words of a split line from {@code from} on, joined again; null for none */
    private static @Nullable String rest(String @NonNull [] words, int from) {
        if (words.length <= from || words[from].isBlank()) {
            return null;
        }
        return String.join(" ", List.of(words).subList(from, words.length)).trim();
    }

    /**
     * @return what a drive holds in words, each thing once: its partition table, each filesystem, pool member, RAID
     *         member or physical volume with its name, each partition no filesystem was found on; empty for nothing
     */
    public static @NonNull List<Microcopy> holdings(@NonNull Reading reading) {
        List<Microcopy> holds = new ArrayList<>();
        if (!reading.parts().isEmpty()) {
            holds.add(DiskPools.words("pool_one_holds_table").withArg("count", reading.parts().size()));
        }
        for (Signature signature : reading.signatures()) {
            // The table itself (and GPT's protective MBR) is said by the line above.
            if (reading.isTable(signature)) {
                continue;
            }
            Microcopy what = switch (signature.type()) {
                case "zfs_member" -> signature.label() == null ? DiskPools.words("pool_one_holds_zfs_unnamed")
                    : DiskPools.words("pool_one_holds_zfs").withArg("name", signature.label());
                case "linux_raid_member" -> DiskPools.words("pool_one_holds_md")
                    .withArg("name", Objects.requireNonNullElse(signature.label(), "-"));
                case "LVM2_member" -> DiskPools.words("pool_one_holds_lvm");
                default -> signature.label() == null ? DiskPools.words("pool_one_holds_fs_unnamed")
                    .withArg("type", signature.type()) : DiskPools.words("pool_one_holds_fs")
                    .withArg("type", signature.type()).withArg("name", signature.label());
            };
            holds.add(signature.on() == 0 ? what : DiskPools.words("pool_one_holds_on").withArg("what", what)
                .withArg("number", signature.on()));
        }
        for (Part part : reading.parts()) {
            if (reading.signatures().stream().noneMatch(signature -> signature.on() == part.number())) {
                holds.add(DiskPools.words("pool_one_holds_part_empty").withArg("number", part.number())
                    .withArg("type", Objects.requireNonNullElse(part.type(), "-")).withArg("bytes", part.bytes()));
            }
        }
        return holds;
    }

    // -- making -----------------------------------------------------------------------------------------------------

    /**
     * A making judged.
     *
     * @param refusals every reason it may not be made, in words
     * @param drive    the drive's row, null when the server has none of that serial
     * @param reading  what the helper read on it now, null when it could not be read
     * @param admits   whether the making allows the drive a pool first (root did not at install)
     */
    record Judged(@NonNull List<Microcopy> refusals, @Nullable Row drive, @Nullable Reading reading,
                  boolean admits) {
    }

    /**
     * One whole drive judged for erasing, the rule a pool of one drive and the system mirror's new half share: what
     * pool-one's read finds on it now, nothing touched.
     *
     * @param refusals every reason it may not be erased, in words
     * @param drive    the drive's row, null when the server has none of that serial
     * @param reading  what the helper read on it now, null when it could not be read
     */
    public record Erasure(@NonNull List<Microcopy> refusals, @Nullable Row drive, @Nullable Reading reading) {
    }

    /**
     * AIDEV-NOTE: THE erase rule of a whole drive: a drive that holds anything is erased only when its serial is
     * named under confirm AND, for the act itself, the reading its preview showed still holds; a drive holding what no
     * read can name is refused; the system's drive, one of a pool, a mounted or held one too; one SMART says is failing
     * only when its serial is named under failing.
     *
     * @param probe        the pool name pool-one's read is asked under (it touches nothing of that pool)
     * @param named        whether the serial is named under confirm
     * @param token        the reading the caller's preview named, null for none
     * @param making       whether the act is judged, which takes a drive that holds anything only against the token
     * @param failingNamed whether the serial is named under failing
     * @return the drive judged for erasing
     */
    public static @NonNull Erasure erasure(@NonNull Row server, @NonNull String serial, @NonNull String probe,
                                           boolean named, @Nullable String token, boolean making,
                                           boolean failingNamed, @NonNull HostShell shell) {
        List<Microcopy> refusals = new ArrayList<>();
        Row drive = DiskPools.driveRows(server.get(HostModel.ID)).get(serial);
        if (drive == null || drive.get(HostDriveModel.MISSING_SINCE) != null) {
            refusals.add(DiskPools.words("pool_drive_unknown").withArg("serial", serial)
                .withArg("server", DiskPools.nameOf(server)));
            return new Erasure(refusals, drive, null);
        }
        if (drive.get(HostDriveModel.POOL_ID) != null) {
            refusals.add(DiskPools.words("pool_one_in_pool").withArg("serial", serial));
        }
        HostShell.Result read = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_ONE, probe, "read",
            serial));
        Reading reading = read.ok() ? parseReading(read.text(), serial) : null;
        if (reading == null) {
            refusals.add(JoinedPoolType.helperWords(PrivilegedHelper.Verb.POOL_ONE, read.text()));
            return new Erasure(refusals, drive, null);
        }
        if (reading.system()) {
            refusals.add(DiskPools.words("pool_drive_in_use").withArg("serial", serial)
                .withArg("holds", HostDrives.holds(server, drive, List.of())));
        } else if (!reading.mounts().isEmpty()) {
            refusals.add(DiskPools.words("pool_one_mounted").withArg("serial", serial)
                .withArg("mounts", String.join(", ", reading.mounts())));
        }
        if (!reading.held().isEmpty()) {
            refusals.add(DiskPools.words("pool_one_held").withArg("serial", serial)
                .withArg("held", String.join(" ", reading.held()).trim()));
        }
        if (reading.parts().stream().anyMatch(part -> part.label() != null
                && part.label().startsWith(DiskPools.PREFIX))) {
            refusals.add(DiskPools.words("pool_one_pool_part").withArg("serial", serial));
        }
        if (reading.unknown()) {
            refusals.add(DiskPools.words("pool_one_unknown").withArg("serial", serial));
        } else if (reading.holdsAnything() && !named) {
            refusals.add(DiskPools.words("pool_one_confirm").withArg("serial", serial)
                .withArg("holds", Microcopy.list(holdings(reading))));
        } else if (making && reading.holdsAnything() && !reading.token().equals(token)) {
            refusals.add(DiskPools.words(token == null ? "pool_one_reading_missing" : "pool_one_reading_changed")
                .withArg("serial", serial).withArg("token", reading.token()));
        }
        if (failing(server, serial) && !failingNamed) {
            refusals.add(DiskPools.words("pool_one_failing").withArg("serial", serial));
        }
        return new Erasure(refusals, drive, reading);
    }

    /**
     * @param making whether a making is judged, which takes a drive that holds anything only against the reading of
     *               its preview; a preview judges without one
     * @return the request judged against the server's rows and what pool-one reads of the drive now, nothing touched
     */
    @NonNull Judged judge(@NonNull Row server, DiskPools.@NonNull Request request, @NonNull HostShell shell,
                          boolean making) {
        List<Microcopy> refusals = new ArrayList<>(DiskPools.nameRefusals(server, request.name()));
        if (request.drives().size() != 1) {
            refusals.add(DiskPools.words("pool_one_one_drive").withArg("count", request.drives().size()));
            return new Judged(refusals, null, null, false);
        }
        String serial = request.drives().getFirst();
        boolean named = request.confirmed().contains(serial);
        Erasure erasure = erasure(server, serial, DiskPools.NAME.matcher(request.name()).matches() ? request.name()
            : DiskPools.PROBE, named, request.reading(), making, request.failing().contains(serial), shell);
        Row drive = erasure.drive();
        refusals.addAll(erasure.refusals());
        Reading reading = erasure.reading();
        if (reading == null) {
            return new Judged(refusals, drive, null, false);
        }
        boolean allowed = Boolean.TRUE.equals(Objects.requireNonNull(drive).get(HostDriveModel.POOL_ALLOWED));
        if (!allowed && !named && !reading.holdsAnything()) {
            refusals.add(DiskPools.words("pool_one_admit").withArg("serial", serial));
        }
        return new Judged(refusals, drive, reading, !allowed);
    }

    /** @return whether the drive's SMART says it is failing, as the server's storage was last read */
    private static boolean failing(@NonNull Row server, @NonNull String serial) {
        HostStorage.Reading stored = HostStorage.storedOf(server);
        if (stored == null) {
            return false;
        }
        for (StorageDevice device : stored.devices()) {
            if (device.source().equals(StorageHealthSources.SMART.id()) && serial.equals(device.name())
                    && device.state() == StorageHealth.FAILING) {
                return true;
            }
        }
        return false;
    }

    @Override
    public @NonNull Microcopy preview(@NonNull DiskPools pools, @NonNull Row server,
                                      DiskPools.@NonNull Request request, @NonNull HostShell shell) {
        DiskPools.refreshDrives(server, shell);
        List<ServerProgram> lacking = DiskPools.missingPrograms(this.programs(), shell);
        ServerProgram missing = uninstallable(lacking);
        if (missing != null) {
            return DiskPools.refusedWords(DiskPoolVerbs.MAKE, request.name(), DiskPools.programWords(server, missing));
        }
        Judged judged = this.judge(server, request, shell, false);
        if (!judged.refusals().isEmpty()) {
            return DiskPools.words("pool_preview_refused").withArg("name", request.name())
                .withArg("refusals", DiskPools.sentences(judged.refusals()));
        }
        Reading reading = Objects.requireNonNull(judged.reading());
        Row drive = Objects.requireNonNull(judged.drive());
        Microcopy notes = erasingNotes(server, lacking, judged.admits() ? DiskPools.words("pool_one_admits")
            .withArg("serial", reading.serial()) : null, reading, request.failing().contains(reading.serial()),
            "pool_one_erases");
        return DiskPools.words("pool_one_preview").withArg("name", request.name())
            .withArg("drive", drive.get(HostDriveModel.BAY_SLOT) == null && drive.get(HostDriveModel.BAY_PATH) == null
                ? DiskPools.words("pool_one_drive") : DiskPools.words("pool_one_drive_at")
                    .withArg("bay", HostDrives.bay(drive)))
            .withArg("model", Objects.toString(drive.get(HostDriveModel.DRIVE_MODEL), "-"))
            .withArg("serial", reading.serial()).withArg("size", reading.bytes())
            .withArg("holds", holdsWords(reading))
            .withArg("mount", DiskPools.mountOf(request.name()))
            .withArg("more", notes);
    }

    /** @return the first program the server lacks that its helper does not install, null when it installs each */
    static @Nullable ServerProgram uninstallable(@NonNull List<ServerProgram> lacking) {
        for (ServerProgram program : lacking) {
            if (!program.installedBy().installs()) {
                return program;
            }
        }
        return null;
    }

    /** @return what a drive holds as an erasing preview says it: each thing once, or that it is empty */
    static @NonNull Microcopy holdsWords(@NonNull Reading reading) {
        return reading.holdsAnything() ? Microcopy.list(holdings(reading)) : DiskPools.words("pool_one_holds_nothing");
    }

    /**
     * @param adds   what the act does first beside erasing, null for nothing
     * @param erases the key of the sentence saying the drive is erased only against this reading
     * @return the sentences an erasing preview ends with: the programs installed first, what the act adds, the failing
     *         drive taken as named, and what erasing it asks
     */
    static @NonNull Microcopy erasingNotes(@NonNull Row server, @NonNull List<ServerProgram> lacking,
                                           @Nullable Microcopy adds, @NonNull Reading reading, boolean failingNamed,
                                           @NonNull String erases) {
        List<Microcopy> more = new ArrayList<>();
        if (!lacking.isEmpty()) {
            more.add(DiskPools.words("pool_join_installs_first")
                .withArg("programs", String.join(", ", lacking.stream().map(ServerProgram::command).toList()))
                .withArg("server", ServerPrograms.nameOf(server)));
        }
        if (adds != null) {
            more.add(adds);
        }
        if (failingNamed) {
            more.add(DiskPools.words("pool_one_failing_named").withArg("serial", reading.serial()));
        }
        more.add(reading.holdsAnything() ? DiskPools.words(erases).withArg("serial", reading.serial())
            .withArg("token", reading.token()) : DiskPools.words("pool_one_empty"));
        return DiskPools.sentences(more);
    }

    @Override
    public DiskPools.@NonNull Made make(@NonNull DiskPools pools, @NonNull Row server,
                                        DiskPools.@NonNull Request request, @NonNull HostShell shell,
                                        DiskPools.@NonNull Progress progress) {
        DiskPools.programsFirst(server, this.programs(), shell);
        DiskPools.refreshDrives(server, shell);
        Judged judged = this.judge(server, request, shell, true);
        if (!judged.refusals().isEmpty()) {
            throw Violations.ofForm(DiskPools.sentences(judged.refusals()));
        }
        Reading reading = Objects.requireNonNull(judged.reading());
        String serial = reading.serial();
        if (judged.admits()) {
            // The operator's act per drive, named under confirm: root's helper refuses it for whatever holds the
            // drive, and keeps it for every pool from now on.
            HostShell.Result admitted = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_ADMIT,
                serial));
            if (!admitted.ok()) {
                throw Violations.ofForm(admitted.text().contains(PrivilegedHelper.TOO_OLD)
                    || admitted.text().contains(PrivilegedHelper.MISSING)
                    ? JoinedPoolType.helperWords(PrivilegedHelper.Verb.POOL_ADMIT, admitted.text())
                    : DiskPools.words("pool_one_admit_refused").withArg("serial", serial)
                        .withArg("detail", Microcopy.literal(admitted.text().trim())));
            }
            DiskPools.refreshDrives(server, shell);
            History.event(Models.get(HostModel.class), server.get(HostModel.ID), Change.fact(
                HohenheimActivityAction.DRIVE_ADMITTED, Map.of(HohenheimActivityAction.NAME_KEY, serial,
                    HohenheimActivityAction.HELD_KEY, reading.terms())));
            Blast.log("POOLS: the drive", serial, "of", DiskPools.nameOf(server), "is allowed a pool, as named");
        }
        Row[] written = Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
            Row pool = DiskPools.newPool(server, request.name(), this);
            pool.set(DiskPoolModel.PLANNED_BYTES, reading.bytes());
            pool.set(DiskPoolModel.PART_MIB, 0L);
            pool.set(DiskPoolModel.JOURNAL_MIB, 0L);
            Models.get(DiskPoolModel.class).save(pool);
            int poolId = pool.get(DiskPoolModel.ID);
            Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(server.get(HostModel.ID)))
                .where(HostDriveModel.SERIAL.eq(serial)).assign(HostDriveModel.POOL_ID, poolId)
                .assign(HostDriveModel.POOL_ROLE, DiskPools.Role.MEMBER.token()).updateAll();
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("drives", List.of(serial));
            plan.put("confirmed", request.confirmed());
            plan.put("reading", reading.token());
            Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            journal.set(DiskPoolJournalModel.POOL_ID, poolId);
            journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.FORMAT.token());
            journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
            journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.FORMAT.token());
            journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
            journal.set(DiskPoolJournalModel.BEFORE, DiskPools.before(null, List.of(serial)));
            Models.get(DiskPoolJournalModel.class).save(journal);
            return new Row[] {pool, journal};
        });
        DiskPoolRun run = new DiskPoolRun(pools, server, written[0], written[1], shell, progress, true);
        Microcopy words = pools.forward(run, DiskPoolWorks.FORMAT);
        return new DiskPools.Made(Objects.requireNonNull(Models.get(DiskPoolModel.class)
            .findById(written[0].get(DiskPoolModel.ID))), words);
    }

    /**
     * The drive erased, its filesystem made and mounted at the pool's place (or found so: the helper answers
     * "already"), and its one member row written with the filesystem's UUID.
     */
    static @NonNull Microcopy format(@NonNull DiskPoolRun run, int unused) {
        String serial = run.plannedList("drives").getFirst();
        String said = run.arm(PrivilegedHelper.Verb.POOL_ONE, run.name(), "make", serial);
        Matcher made = MADE.matcher(said);
        if (!made.find()) {
            throw new IllegalStateException("pool-one make of " + serial + " named no filesystem: " + said);
        }
        List<Row> members = DiskPools.poolMembers(run.pool());
        Row member = members.isEmpty() ? Models.get(DiskPoolMemberModel.class).createEmptyRow() : members.getFirst();
        member.set(DiskPoolMemberModel.POOL_ID, run.pool().get(DiskPoolModel.ID));
        member.set(DiskPoolMemberModel.NUMBER, 1);
        member.set(DiskPoolMemberModel.SERIAL, serial);
        member.set(DiskPoolMemberModel.PARTITION, 1);
        member.set(DiskPoolMemberModel.FS_UUID, made.group(2));
        member.set(DiskPoolMemberModel.STATE, DiskPoolMemberModel.STATE_IN);
        Models.get(DiskPoolMemberModel.class).save(member);
        return DiskPools.words("pool_one_step_made").withArg("serial", serial).withArg("mount", run.mount());
    }

    // -- taking apart -----------------------------------------------------------------------------------------------

    /**
     * Unmounts the place, takes its units and its mount point away and gives the drive back empty, what serves the
     * place let go of first; a drive away is left as it is and said so by the helper.
     */
    @Override
    public void takeApart(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @Nullable Row journal,
                          @NonNull HostShell shell, DiskPoolSteps.@NonNull Work work) {
        String name = pool.get(DiskPoolModel.NAME);
        String mount = pool.get(DiskPoolModel.MOUNT_POINT);
        Row undo = journal;
        if (undo == null) {
            undo = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            undo.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            undo.set(DiskPoolJournalModel.OPERATION, work.token());
            undo.set(DiskPoolJournalModel.STEP, DiskPoolKinds.FORMAT.token());
            undo.set(DiskPoolJournalModel.PLAN, "{}");
        }
        String serial = serialOf(pool, undo);
        List<Row> members = DiskPools.poolMembers(pool);
        String uuid = members.isEmpty() ? "-" : members.getFirst().get(DiskPoolMemberModel.FS_UUID);
        undo.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.UNDO.token());
        undo.set(DiskPoolJournalModel.ABOUT, "release " + mount + " and erase " + serial);
        Models.get(DiskPoolJournalModel.class).save(undo);
        pool.set(DiskPoolModel.STATE, DiskPools.State.TAKING_APART.token());
        Models.get(DiskPoolModel.class).save(pool);
        DiskPoolUnmountHook.runBefore(server, pool, mount);
        DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_ONE, name, "release", serial, uuid);
        DiskPools.giveUpArea(server, mount);
    }

    /** @return the pool's drive: its member's, else its journal's plan's, else the drive row that names the pool */
    private static @NonNull String serialOf(@NonNull Row pool, @NonNull Row journal) {
        List<Row> members = DiskPools.poolMembers(pool);
        if (!members.isEmpty()) {
            return members.getFirst().get(DiskPoolMemberModel.SERIAL);
        }
        List<String> planned = DiskPoolKinds.stringsOf(DiskPools.planOf(journal).get("drives"));
        if (!planned.isEmpty()) {
            return planned.getFirst();
        }
        Row drive = Models.get(HostDriveModel.class).find().where(HostDriveModel.POOL_ID.eq(pool.get(
            DiskPoolModel.ID))).first();
        if (drive == null || drive.get(HostDriveModel.SERIAL) == null) {
            throw new IllegalStateException("pool " + pool.get(DiskPoolModel.NAME) + " names no drive");
        }
        return drive.get(HostDriveModel.SERIAL);
    }

    // -- the machine ----------------------------------------------------------------------------------------------

    /**
     * Reads the pool back and keeps its place closed or open as its drive is: the drive away closes it (what serves
     * the place let go of first) and no app keeps running on it; the drive there opens it and its apps start, those
     * that ran across the closing restarted on the place opened now. The change of health is alerted once.
     *
     * AIDEV-NOTE: nothing here claims a drive was lost while in use: no mark says when it left, so a look cannot tell a
     * loss in use from a start without it. A drive gone can leave its mount behind, answering every stat with an I/O
     * error (seen live on Daystrom): the helper's close finds it in the mount table and lets go of it lazily.
     */
    @Override
    public @NonNull Row observe(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                @NonNull HostShell shell) {
        List<Row> members = DiskPools.poolMembers(pool);
        if (members.size() != 1) {
            // Not made yet (its journal makes it) or not this type's shape: nothing is decided.
            return pool;
        }
        String name = pool.get(DiskPoolModel.NAME);
        Row member = members.getFirst();
        String uuid = member.get(DiskPoolMemberModel.FS_UUID);
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_ONE, name,
            "state", uuid));
        JoinedPoolType.State state = result.ok() ? JoinedPoolType.parseState(result.text()) : null;
        JoinedPoolType.Member read = state == null ? null : state.members().get(uuid);
        if (read == null) {
            // The drive the read did not answer for is not known, neither there nor away: nothing is decided.
            return pool;
        }
        Instant now = Now.instant();
        boolean wasOpen = DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) == DiskPools.State.READY;
        Instant since = member.get(DiskPoolMemberModel.AWAY_SINCE);
        member.set(DiskPoolMemberModel.AWAY_SINCE, read.present() ? null : Objects.requireNonNullElse(since, now));
        if (read.mounted() && read.size() != null) {
            member.set(DiskPoolMemberModel.SIZE_BYTES, read.size());
            member.set(DiskPoolMemberModel.USED_BYTES, read.used());
        }
        Models.get(DiskPoolMemberModel.class).save(member);
        boolean open = state.joined();
        boolean opened = false;
        if (!read.present()) {
            DiskPools.stopUsers(server, pool);
            if (open || wasOpen) {
                DiskPoolUnmountHook.runBefore(server, pool, pool.get(DiskPoolModel.MOUNT_POINT));
                DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_ONE, name, "close");
                open = false;
                Blast.log("POOLS: the drive of", name, "on", DiskPools.nameOf(server), "went away; it is closed");
            }
        } else if (!open) {
            DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_ONE, name, "open", uuid);
            open = true;
            opened = true;
        }
        StorageHealth health = open ? StorageHealth.HEALTHY : StorageHealth.FAULTED;
        pool.set(DiskPoolModel.STATE, (open ? DiskPools.State.READY : DiskPools.State.NOT_MOUNTED).token());
        pool.set(DiskPoolModel.HEALTH, health.token());
        pool.set(DiskPoolModel.BUILT_BYTES, read.present() ? Objects.requireNonNullElse(
            member.get(DiskPoolMemberModel.SIZE_BYTES), 0L) : 0L);
        pool.set(DiskPoolModel.READ_AT, now);
        Models.get(DiskPoolModel.class).save(pool);
        Map<String, Row> drives = DiskPools.driveRows(server.get(HostModel.ID));
        List<Microcopy> said = new ArrayList<>(List.of(this.health(health, pool, new DiskPools.Recorded(List.of(),
            List.of(member), List.of(), null, drives))));
        if (opened && since != null) {
            said.add(DiskPools.words("pool_one_back").withArg("drive", JoinedPoolType.driveWords(member, drives))
                .withArg("name", name).withArg("at", now));
        }
        DiskPools.alert(server, name, health, DiskPools.sentences(said));
        if (opened) {
            // An app that ran across the closing holds the place let go of, never the one opened now.
            DiskPools.stopUsers(server, pool);
            DiskPools.startWaiting(server, pool, since != null ? since : now);
            DiskPoolUnmountHook.runAfterMount(server, pool, pool.get(DiskPoolModel.MOUNT_POINT));
        }
        JoinedPoolWatch.ensure(server, pool);
        return pool;
    }

    @Override
    public void tend(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        // Nothing of its own: its drive's SMART self-tests are every drive's, and XFS has no check of file content.
    }

    @Override
    public @Nullable Collection<String> present(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        return DiskPools.presentSerials(shell);
    }

    /** XFS keeps no checksums of file content: no check of its files is ever due. */
    @Override
    public @NonNull List<String> startDue(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                          @NonNull HostShell shell, @NonNull Instant now) {
        return List.of();
    }

    // -- words ------------------------------------------------------------------------------------------------------

    @Override
    public @NonNull Microcopy read(@NonNull Row pool, DiskPools.@NonNull Recorded recorded) {
        DiskPoolState state = DiskPoolState.of(pool, recorded);
        DiskPools.State made = DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE));
        String health = pool.get(DiskPoolModel.HEALTH);
        DiskPoolState.Drive drive = state.drives().isEmpty() ? null : state.drives().getFirst();
        Row row = drive == null ? null : recorded.drives().get(drive.serial());
        return DiskPools.words("pool_one_read").withArg("mount", state.mount())
            .withArg("state", DiskPools.words("pool_state_" + (made == null ? "unknown" : made.token())))
            .withArg("health", health == null ? DiskPools.words("pool_health_unread")
                : this.health(StorageHealth.ofToken(health), state))
            .withArg("type", this.words()).withArg("used", state.usedBytes(false))
            .withArg("free", state.freeBytes(false)).withArg("size", state.sizeBytes(false))
            .withArg("drive", drive == null ? DiskPools.words("pool_one_no_drive")
                : JoinedPoolType.driveWords(drive))
            .withArg("serial", drive == null ? "-" : drive.serial())
            .withArg("model", row == null ? "-" : Objects.toString(row.get(HostDriveModel.DRIVE_MODEL), "-"));
    }

    @Override
    public @NonNull Microcopy health(@NonNull StorageHealth health, @NonNull Row pool,
                                     DiskPools.@NonNull Recorded recorded) {
        return this.health(health, DiskPoolState.of(pool, recorded));
    }

    /** @return the pool's recorded health in words, as its attention item and its read say it */
    private @NonNull Microcopy health(@NonNull StorageHealth health, @NonNull DiskPoolState state) {
        DiskPoolState.Drive drive = state.drives().isEmpty() ? null : state.drives().getFirst();
        return switch (health) {
            case FAULTED -> drive == null || drive.awaySince() == null
                ? DiskPools.words("pool_one_closed_unread").withArg("name", state.name())
                : DiskPools.words("pool_one_closed").withArg("drive", JoinedPoolType.driveWords(drive))
                    .withArg("since", drive.awaySince()).withArg("serial", drive.serial())
                    .withArg("name", state.name());
            case HEALTHY -> DiskPools.words("pool_one_healthy");
            case NOT_KNOWN, WATCH, FAILING, REPLACE_SOON, DEGRADED, UNPROTECTED -> DiskPools.words("pool_one_there");
        };
    }

    @Override
    public @NonNull Set<String> speaksFor(@NonNull Row pool) {
        return Set.of();
    }
}
