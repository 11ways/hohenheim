package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.server.host.BtrfsVolumeKind;
import be.elevenways.hohenheim.server.host.XfsProjectQuotaKind;
import be.elevenways.hohenheim.server.host.ZfsVolumeKind;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.HostTrustSlot;
import be.elevenways.hohenheim.server.host.HostPins;
import be.elevenways.hohenheim.server.host.HostPostureAcknowledgement;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.IncusPreflight;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Test-side operator decisions over the host record: the admission gate refuses
 * instance placement on any host that was not preflighted, admitted AND -- since the
 * posture acknowledgement landed -- whose shared-container risk nobody accepted, so a
 * test that deploys must first do what an operator would.
 */
public final class HostFixtures {

    private HostFixtures() {
    }

    /**
     * Makes a host's bookable memory its measured total (no host reserve, no overcommit) until the returned restore
     * runs, for a journey whose subject is the budget arithmetic.
     *
     * AIDEV-NOTE: the settings are the process's: a class that pinned them and never put them back moved every later
     * class's budgets in its fork (RuntimeImageSeedTest read 1 GB where 256 MB stands under the default reserve).
     */
    public static @NonNull Runnable measuredMemoryIsBookable() {
        Integer reserve = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB);
        Double ratio = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB, 0);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO, 1.0);
        return () -> {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Capacity.HOST_MEMORY_RESERVE_MB, reserve);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Capacity.MEMORY_OVERCOMMIT_RATIO, ratio);
        };
    }

    /**
     * Removes a fixture server as an operator frees one: every app of it the trash keeps is deleted for good first
     * ({@link #purgeTrash}), then the server goes.
     *
     * AIDEV-NOTE: a server's removal is refused while its trash keeps apps there (server_keeps_trash, 81ad6a76d); a
     * hard delete of the trashed rows skips what the purge removes first and fails on the rows still naming them.
     */
    public static void remove(int serverId) {
        purgeTrash(serverId);
        Models.get(HostModel.class).delete(serverId);
    }

    /**
     * Deletes every app of the server the trash keeps for good, through the Trash's own verb as the operator: its
     * folders, snapshots and every row naming it go with it; a generated row (a database's engine a move retired) only
     * where the Trash offers it, its owner having left it.
     */
    public static void purgeTrash(int serverId) {
        List<Row> kept = Models.get(InstanceModel.class).find().onlyTrashed().noCache()
            .where(InstanceModel.HOST_ID.eq(serverId)).where(InstanceModel.GENERATED_BY.isNull()).all();
        if (!kept.isEmpty()) {
            OperationPipeline.invoke(OperationRequest.of(InstancePurges.PURGE_MANY, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjects(kept)).value();
        }
        for (Row generated : Models.get(InstanceModel.class).find().onlyTrashed().noCache()
                .where(InstanceModel.HOST_ID.eq(serverId)).where(InstanceModel.GENERATED_BY.isNotNull()).all()) {
            try {
                OperationPipeline.invoke(OperationRequest.of(InstancePurges.PURGE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TenantConduits.operator()).subjects(List.of(generated))).value();
            } catch (DomainRefusal keptByOwner) {
                // The Trash does not offer it: its owner keeps it (in the trash too, or still holding its data).
                if (keptByOwner.reason() != ZenitRefusalReason.NOT_FOUND) {
                    throw keptByOwner;
                }
            }
        }
    }

    /**
     * Make the implicit local host PLACEABLE: admitted, acknowledged AND measured.
     *
     * AIDEV-NOTE: admission alone is not placement. The chooser needs a memory budget to
     * ration against and answers {@code host_capacity_unproven} for a host nobody ever
     * measured, so a fixture that only admits leaves every create refused for a reason
     * that has nothing to do with what it is testing. Idempotent, like {@link #admitLocal},
     * and the report goes through {@link HostPreflight#store} rather than hand-writing the
     * capabilities shape.
     *
     * @param memoryMb the measured total the budget is derived from
     */
    public static void makeLocalPlaceable(long memoryMb) {
        admitLocal();
        measure(HostModel.MODE_LOCAL, memoryMb);
    }

    /**
     * Store a passing preflight reading of a host's memory, as the preflight's probe stores one, so its capacity budget
     * derives from {@code memoryMb}; a live host's real reading comes back with {@link HostPreflight#runAndStore}.
     *
     * @param serverName the host as the preflight names it ({@link HostModel#MODE_LOCAL} for the implicit local one)
     */
    public static void measure(@NonNull String serverName, long memoryMb) {
        HostPreflight.store(serverName, new HostPreflight.Report(
            List.of(new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "fixture: measured")),
            Map.of(HostPreflight.MEM_TOTAL_FACT, memoryMb * 1024L * 1024L),
            true, Now.instant(), null));
    }

    /** @return the registered btrfs storage area kind */
    public static @NonNull VolumeBackend btrfs() {
        return VolumeBackendRegistry.require(BtrfsVolumeKind.ID);
    }

    /** @return the registered ZFS storage area kind */
    public static @NonNull VolumeBackend zfs() {
        return VolumeBackendRegistry.require(ZfsVolumeKind.ID);
    }

    /** @return the registered XFS project-quota storage area kind */
    public static @NonNull VolumeBackend xfs() {
        return VolumeBackendRegistry.require(XfsProjectQuotaKind.ID);
    }

    /** Give the implicit local host a quota-capable volume root, which a workspace and an application need. */
    public static void giveLocalVolumeQuota() {
        giveVolumeQuota(HostModel.localHostId());
    }

    /** Give a host a quota-capable volume root, which an app that declares volumes needs. */
    public static void giveVolumeQuota(int serverId) {
        VolumeBackends.store(Models.get(HostModel.class).findById(serverId),
            new VolumeBackends.Detection(btrfs(), "/fixture/volumes", "fixture: btrfs"));
    }

    /** A server's first storage area as a new server has it: what its data is known by not known yet, nothing away. */
    public static void newStorage(int serverId) {
        Models.get(StorageAreaModel.class).find()
            .where(StorageAreaModel.ID.eq(Models.get(StorageAreaModel.class).firstOf(serverId).get(StorageAreaModel.ID)))
            .assign(StorageAreaModel.DATA_IDENTITY, null).assign(StorageAreaModel.AWAY_SINCE, null).updateAll();
    }

    /** Withdraw the implicit local host's admission, the state a fresh installation is in. */
    public static void blockLocal() {
        Row row = Models.get(HostModel.class).findById(HostModel.localHostId());
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
        Models.get(HostModel.class).save(row);
    }

    /**
     * Capture every column of the implicit local host this fixture family writes, so a
     * class that admits, blocks or measures it can hand the shared row back unchanged.
     *
     * AIDEV-NOTE: the local host is ONE row shared by every class in a browser-test fork,
     * and Gradle hands classes to forks by timing, so a class that admits it in a
     * {@code @BeforeAll} and never restores decides what every LATER class in that fork
     * sees. TenantInstanceSurfaceTest failed exactly that way on 2026-09-24 once
     * InstanceQuotaTest happened to run before it. {@link #CAPTURED} must name every column
     * {@link #admitLocal}, {@link #makeLocalPlaceable}, {@link #giveLocalVolumeQuota}, {@link #blockLocal} and
     * {@link #acknowledgePosture} write, including what {@link HostPreflight#store} and the
     * probe it drives stamp.
     *
     * @return the captured state; {@link LocalHostState#restore} writes it back
     */
    public static @NonNull LocalHostState captureLocal() {
        Row row = Models.get(HostModel.class).findById(HostModel.localHostId());
        Map<String, Object> values = new LinkedHashMap<>();
        for (Field<?, ?> field : CAPTURED) {
            values.put(field.getName(), row.get(field.getName()));
        }
        // Its first storage area is what giveLocalVolumeQuota and the probe write: captured beside its row (made with
        // the row, never by a read).
        Row area = Objects.requireNonNull(Models.get(StorageAreaModel.class).firstOf(HostModel.localHostId()));
        Map<String, Object> areaValues = new LinkedHashMap<>();
        for (Field<?, ?> field : List.of(StorageAreaModel.ROOT, StorageAreaModel.NAME, StorageAreaModel.KIND,
                StorageAreaModel.KIND_DETAIL, StorageAreaModel.PROBED_AT, StorageAreaModel.SIZE_BYTES,
                StorageAreaModel.FREE_BYTES)) {
            areaValues.put(field.getName(), area.get(field.getName()));
        }
        return new LocalHostState(values, areaValues);
    }

    /** Stamps a detected kind on a server's first storage area, the way the preflight's probe stores it. */
    public static void setVolumeRootKind(int serverId, @NonNull VolumeBackend kind) {
        VolumeBackends.store(Models.get(HostModel.class).findById(serverId),
            new VolumeBackends.Detection(kind, VolumeBackends.volumeRoot(), "fixture: " + kind.token()));
    }

    /** @return a storage area of the server beside its first, as a registration stores it after its probe */
    public static int plantArea(int serverId, @NonNull String name, @NonNull String root,
                                @NonNull VolumeBackend kind) {
        Row area = Models.get(StorageAreaModel.class).createEmptyRow();
        area.set(StorageAreaModel.HOST_ID, serverId);
        area.set(StorageAreaModel.NAME, name);
        area.set(StorageAreaModel.ROOT, root);
        area.set(StorageAreaModel.KIND, kind.token());
        area.set(StorageAreaModel.KIND_DETAIL, "fixture: " + kind.token());
        area.set(StorageAreaModel.VOLUME_ROOT, false);
        Models.get(StorageAreaModel.class).save(area);
        return area.get(StorageAreaModel.ID);
    }

    /** The local-host columns {@link #captureLocal} saves and {@link LocalHostState#restore} writes back. */
    private static final List<Field<?, ?>> CAPTURED = List.of(
        HostModel.ADMISSION,
        HostModel.POSTURE,
        HostModel.PREFLIGHT_OK,
        HostModel.CAPABILITIES,
        HostModel.PROBED_AT,
        HostModel.CONTROLLER_VERSION,
        HostModel.LAST_SEEN_AT,
        HostModel.LAST_ERROR_KIND,
        HostModel.LAST_ERROR,
        HostModel.UNANSWERED_SINCE,
        HostModel.ACKNOWLEDGED_POSTURE,
        HostModel.ACKNOWLEDGED_WARNING_VERSION,
        HostModel.ACKNOWLEDGED_AT,
        HostModel.ACKNOWLEDGED_BY,
        HostModel.ACKNOWLEDGED_BY_KIND,
        HostModel.ACKNOWLEDGED_BY_LABEL);

    /**
     * The implicit local host's fixture-written columns at one moment.
     *
     * @param values     the raw stored value per column name, nulls included
     * @param areaValues its first storage area's
     */
    public record LocalHostState(@NonNull Map<String, Object> values, @NonNull Map<String, Object> areaValues) {

        /**
         * Write the captured columns back onto the local host in ONE save.
         *
         * AIDEV-NOTE: posture and acknowledgement travel together on purpose. The model's
         * before-validate hook erases an acknowledgement that does not name the row's
         * posture, and the captured pair is consistent by construction.
         */
        public void restore() {
            Row row = Models.get(HostModel.class).findById(HostModel.localHostId());
            for (Map.Entry<String, Object> value : this.values.entrySet()) {
                row.set(value.getKey(), value.getValue());
            }
            Models.get(HostModel.class).save(row);
            StorageAreaModel areas = Models.get(StorageAreaModel.class);
            Row area = Objects.requireNonNull(areas.firstOf(HostModel.localHostId()));
            for (Map.Entry<String, Object> value : this.areaValues.entrySet()) {
                area.set(value.getKey(), value.getValue());
            }
            areas.save(area);
        }
    }

    /**
     * A new admitted, acknowledged and measured incus host record whose preflight passed on
     * a fake daemon and a fake kernel-truth lane.
     *
     * AIDEV-NOTE: nine classes carried this block verbatim. mem_total is what the capacity
     * budget is read from: an admitted host always carries it in production, and placement
     * skips one that does not.
     *
     * @return the new server's id
     */
    public static int admittedIncusHost(@NonNull String name) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, name);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(row);
        acknowledgePosture(row);
        HostPreflight.store(name, new HostPreflight.Report(List.of(
            new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "fake daemon"),
            new HostPreflight.Check(IncusPreflight.KERNEL_LANE_CHECK,
                HostPreflight.STATUS_PASS, true, "fake kernel-truth lane")),
            Map.of(HostPreflight.MEM_TOTAL_FACT, 16L * 1024 * 1024 * 1024), true, Now.instant(),
            null));
        return Models.get(HostModel.class).findByName(name).get(HostModel.ID);
    }

    /**
     * A new admitted, acknowledged and measured Docker host on the local socket, so no pinned identity is asked of it.
     *
     * @param memoryMb the measured total its budget is derived from
     * @return the new server's id
     */
    public static int admittedDockerHost(@NonNull String name, long memoryMb) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, name);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_LOCAL);
        Models.get(HostModel.class).save(row);
        int id = row.get(HostModel.ID);
        admitDockerHost(id, memoryMb);
        return id;
    }

    /**
     * Do for an enrolled Docker host what an operator does before it carries apps: pin and confirm its ssh identity
     * when it is remote, admit it under shared_container, acknowledge that posture and store a passing, measured
     * preflight.
     *
     * @param memoryMb the measured total its budget is derived from
     */
    public static void admitDockerHost(int serverId, long memoryMb) {
        HostModel servers = Models.get(HostModel.class);
        Row row = servers.findById(serverId);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        servers.save(row);
        if (HostModel.requiresPinnedIdentity(servers.findById(serverId))) {
            HostPins.apply(servers.findById(serverId), HostTrustSlot.SSH, FIXTURE_SSH_KEY, "sha256:fixture");
            HostPins.confirm(servers.findById(serverId), HostTrustSlot.SSH);
        }
        acknowledgePosture(servers.findById(serverId));
        measure(String.valueOf((Object) row.get(HostModel.NAME)), memoryMb);
    }

    /** The ssh host key a remote fixture host is pinned to. */
    private static final String FIXTURE_SSH_KEY =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    /** Admit the implicit local host for tenant placement (posture shared_container). */
    public static void admitLocal() {
        int id = HostModel.localHostId();
        Row row = Models.get(HostModel.class).findById(id);
        row.set(HostModel.PREFLIGHT_OK, true);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(row);
        acknowledgePosture(row);
    }

    /**
     * ENSURE a host carries a current risk acknowledgement, performing the operator act as
     * a named operator when it does not -- the same production entry point the row action
     * uses.
     *
     * AIDEV-NOTE: idempotent on purpose, because {@link #admitLocal} is. The implicit local
     * host is ONE row shared by every class in a browser-test JVM, so this runs many times
     * against the same record; the production act refuses a redundant acknowledgement by
     * name ({@code posture_already_acknowledged}), which is right for an operator clicking
     * twice and wrong for a fixture asserting a precondition. Ten slow-lane classes failed
     * on exactly that before the guard was added.
     *
     * AIDEV-NOTE: the posture must already be SAVED before this runs. The model's
     * before-validate hook erases an acknowledgement that does not name the row's posture,
     * so stamping one in the same save as the posture change would clear it again -- which
     * is the hook doing its job, not a bug to work around.
     */
    public static void acknowledgePosture(@NonNull Row server) {
        if (!HostModel.postureNeedsAcknowledgement(server)
                || HostModel.postureAcknowledged(server)) {
            return;
        }
        // AIDEV-NOTE: resolve the shared fixture's real account in the CURRENT datasource, not a fabricated actor
        // token or a cached id from another test database. Risk acceptance records an ACCOUNT principal.
        Principal operator = TenantConduits.operator().principal();
        Accountability attribution = Accountability.of(operator.reference(), operator.attributionLabel(),
            new CallerChannel(AccountabilityOrigin.OFFLINE, null, null));
        Accountability.runAs(attribution, () -> HostPostureAcknowledgement.record(server));
    }

    /** The host install procedure, which carries the privileged helper's text. */
    public static final Path INSTALLER = Path.of("tools/install-host.sh");

    /** @return the privileged helper's text as the installer holds it, its root placeholders unfilled */
    public static @NonNull String helperText() {
        String script;
        try {
            script = Files.readString(INSTALLER);
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
        String opening = "HELPER_BODY=\"$(cat <<'HELPER'\n";
        int start = script.indexOf(opening) + opening.length();
        return script.substring(start, script.indexOf("\nHELPER\n)\"", start));
    }

    /**
     * @return the helper as the installer writes it for a server whose only storage area is that root, and no pool,
     *         with the installer's table of programs
     */
    public static @NonNull String helperFor(@NonNull String volumeRoot) {
        String script;
        try {
            script = Files.readString(INSTALLER);
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
        String opening = "\nPROGRAM_PACKAGES=\"";
        int start = script.indexOf(opening) + opening.length();
        String programs = script.substring(start, script.indexOf("\"\n", start));
        return helperText().replace("@VOLUME_ROOT@", volumeRoot).replace("@AREA_ROOTS@", "")
            .replace("@POOL_DRIVES@", "").replace("@POOL_CONTROLLERS@", "").replace("@POOL_FAST@", "")
            .replace("@PROGRAM_PACKAGES@", programs) + "\n";
    }

    /**
     * Hands a ruleset to the helper's nft-apply without root, as PID 1 of namespaces of its own (its start asks for
     * PID 1's mount namespace): one it takes goes on to nft, which fails for want of privilege.
     *
     * @return the helper's answer, exit 77 for a ruleset it refuses before nft reads it
     */
    public static NftRunner.@NonNull Result helperApplies(@NonNull String ruleset) throws IOException {
        Path helper = Files.createTempFile("hohenheim-helper", ".sh");
        try {
            Files.writeString(helper, helperFor(helper.getParent().toString()));
            return NftRunner.Result.of(List.of("unshare", "--user", "--map-root-user", "--pid", "--fork", "--mount",
                "--mount-proc", "bash", helper.toString(), "nft-apply"), ruleset, 20);
        } finally {
            Files.delete(helper);
        }
    }

    /**
     * A shell on {@code target} over plain ssh, the same argv shape {@link HostShell} builds for an ssh host, for a
     * live test about what runs there rather than about enrolling it; it gives a snippet its input too, the way to
     * bring a text past the kernel's limit for one argument (128 KiB, the helper's) to the host.
     */
    public static @NonNull HostShell plainSsh(@NonNull String target) {
        return new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return overSsh(target, script, null);
            }

            @Override
            public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                return overSsh(target, script, input.getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    /** One snippet on {@code target} over plain ssh, fed {@code input} when there is one. */
    private static HostShell.@NonNull Result overSsh(@NonNull String target, @NonNull String script,
                                                     byte @Nullable [] input) {
        List<String> argv = List.of("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10",
            "-o", "StrictHostKeyChecking=accept-new", target, "sh", "-c", HostShell.quote(script));
        try {
            Subprocess call = Subprocess.of(argv).mergeStderr().timeout(Duration.ofSeconds(60));
            if (input != null) {
                call.stdin(input);
            }
            ProcessOutcome outcome = call.runChecked();
            if (outcome.termination() == Termination.TIMED_OUT) {
                return new HostShell.Result(1, "the ssh command timed out");
            }
            return new HostShell.Result(outcome.exitCode(), outcome.stdout().text().trim());
        } catch (IOException failed) {
            return new HostShell.Result(1, String.valueOf(failed.getMessage()));
        }
    }

    /**
     * An archive of a folder its tenant wrote to reach out of it, every entry root's: a file with its set-user bit, one
     * with its set-group bit, a directory with its set-group bit, then a link to a directory outside the folder and
     * one up out of it, each followed by a member written through it.
     *
     * @param work      an empty directory of the test's, where the archive and its sources are made
     * @param absolute  the absolute path the first link names
     * @param relative  the relative path the second link names, from the folder the archive is put back in
     * @return the archive, a tar as a folder's backup holds one
     */
    public static @NonNull Path untrustedArchive(@NonNull Path work, @NonNull String absolute,
                                                 @NonNull String relative) throws IOException {
        Path source = Files.createDirectories(work.resolve("untrusted"));
        Files.writeString(source.resolve("suid"), "su\n");
        Files.writeString(source.resolve("sgid"), "sg\n");
        Files.createDirectories(source.resolve("sgdir"));
        for (List<String> mode : List.of(List.of("4755", "suid"), List.of("2755", "sgid"), List.of("2775", "sgdir"))) {
            ProcessOutcome chmod = Subprocess.of(List.of("chmod", mode.get(0), source.resolve(mode.get(1)).toString()))
                .timeout(Duration.ofSeconds(20)).runChecked();
            if (!chmod.succeeded()) {
                throw new IOException("chmod " + mode + " failed: " + chmod.failureText());
            }
        }
        Path archive = work.resolve("untrusted.tar");
        try (OutputStream out = Files.newOutputStream(archive)) {
            Tar.Writer tar = new Tar.Writer(out, Tar.Ownerships.AS_ON_DISK, new Tar.Owner(0, 0));
            for (String name : List.of("suid", "sgid", "sgdir")) {
                tar.add(source.resolve(name), "./" + name);
            }
            byte[] through = "through\n".getBytes(StandardCharsets.UTF_8);
            tar.addSymlink("./x", absolute, 0);
            tar.addFile("./x/through", through.length, 0644, 0, new ByteArrayInputStream(through));
            tar.addSymlink("./y", relative, 0);
            tar.addFile("./y/through", through.length, 0644, 0, new ByteArrayInputStream(through));
            tar.finish();
        }
        return archive;
    }

    /** @return a minute's output as the reading's script prints it on a 4-core machine with ZFS (HostReadings.parse) */
    public static String minuteOutput(long user, long system, long idle, long iowait, long availableKb, long received,
                                      long sent, String uptime) {
        return minuteOutput(user, system, idle, iowait, availableKb, 512000, 3000000000L, received, sent, uptime,
            "k10temp 45250 - -\nnvme 38850 84850 89850\n",
            "100000000000 40000000000 /\n200000000000 50000000000 /srv/my data\n"
                + "200000000000 50000000000 /srv/my data\n");
    }

    /**
     * One minute's output of the kernel reading of a 4-core machine with 16384000 kB of memory and 1024000 kB of swap,
     * no work waiting for memory.
     *
     * @param arcBytes the ZFS cache's size; its least is 1000000000, so above that it counts as cache
     * @param sensors  the temp section's lines: chip, then milli-degrees now, at its limit and critical, or -
     * @param disks    the disk section's lines: bytes, bytes used, mount; the btrfs section lists one filesystem
     *                 mounted twice with zstd:1 (one mount point holding a space), one forced to lzo, one uncompressed
     */
    public static String minuteOutput(long user, long system, long idle, long iowait, long availableKb,
                                      long swapFreeKb, long arcBytes, long received, long sent, String uptime,
                                      String sensors, String disks) {
        return minuteOutput(user, system, idle, iowait, availableKb, swapFreeKb, arcBytes, received, sent, uptime,
            sensors, disks, "0.00");
    }

    /**
     * {@link #minuteOutput(long, long, long, long, long, long, long, long, long, String, String, String)} with the
     * share of the last minute work waited for memory as {@code /proc/pressure/memory} says it.
     *
     * @param memoryWaiting its some avg60, as the file writes it ("20.00"); null for a kernel without the file
     */
    public static String minuteOutput(long user, long system, long idle, long iowait, long availableKb,
                                      long swapFreeKb, long arcBytes, long received, long sent, String uptime,
                                      String sensors, String disks, @Nullable String memoryWaiting) {
        String cpu = "cpu  " + user + " 0 " + system + " " + idle + " " + iowait + " 0 0 0 0 0\n";
        return "@@hh stat\n" + cpu + "cpu0 1 0 1 1 0 0 0 0 0 0\ncpu1 1 0 1 1 0 0 0 0 0 0\n"
            + "cpu2 1 0 1 1 0 0 0 0 0 0\ncpu3 1 0 1 1 0 0 0 0 0 0\n"
            + "@@hh loadavg\n0.50 1.25 0.75 1/300 12345\n"
            + "@@hh pressure_io\nsome avg10=0.00 avg60=7.00 avg300=1.00 total=123\n"
            + "full avg10=0.00 avg60=1.00 avg300=0.50 total=100\n"
            + "@@hh pressure_memory\n" + (memoryWaiting == null ? ""
                : "some avg10=0.00 avg60=" + memoryWaiting + " avg300=0.00 total=0\n"
                    + "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n")
            + "@@hh meminfo\nMemTotal:       16384000 kB\nMemFree:         2048000 kB\n"
            + "MemAvailable:    " + availableKb + " kB\nSwapTotal:       1024000 kB\nSwapFree:         " + swapFreeKb
            + " kB\n"
            + "@@hh arc\nsize                            4    " + arcBytes + "\n"
            + "c_min                           4    1000000000\n"
            + "@@hh net\nenp1s0 " + received + " " + sent + "\n"
            + "@@hh uptime\n" + uptime + " 300000.00\n"
            + "@@hh temp\n" + sensors
            + "@@hh btrfs\n/dev/sdb rw,relatime,compress=zstd:1,space_cache=v2,subvolid=256,subvol=/@volumes "
            + "/srv/my\\040data\n/dev/sdb rw,relatime,compress=zstd:1,space_cache=v2,subvolid=257,subvol=/@incus "
            + "/srv/hohenheim-incus\n/dev/sdc rw,relatime,compress-force=lzo /srv/forced\n"
            + "/dev/loop0 rw,relatime,space_cache=v2 /srv/plain\n"
            + "@@hh disk\n   1B-blocks        Used Mounted on\n" + disks
            + "@@hh end\n";
    }

    /** @return a gzip tar in the vzdump shape whose first entry is {@code first}, holding {@code firstBody} */
    public static @NonNull Path vzdump(@NonNull Path file, @NonNull String first, @NonNull String firstBody)
            throws IOException {
        return vzdump(file, first, firstBody, new byte[0]);
    }

    /** @return {@link #vzdump(Path, String, String)} holding {@code data} in one more file */
    public static @NonNull Path vzdump(@NonNull Path file, @NonNull String first, @NonNull String firstBody,
                                       byte @NonNull [] data) throws IOException {
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            Tar.Writer tar = new Tar.Writer(out, Tar.Ownerships.AS_ON_DISK);
            for (String name : List.of(first, "./etc/hostname")) {
                byte[] body = (name.equals(first) ? firstBody : name + "\n").getBytes(StandardCharsets.UTF_8);
                tar.addFile(name, body.length, 0644, 0, new ByteArrayInputStream(body));
            }
            byte[] note = "hi\n".getBytes(StandardCharsets.UTF_8);
            tar.addFile("./home/alice/note", note.length, 0644, 0, new ByteArrayInputStream(note),
                new Tar.Owner(1000, 1000));
            if (data.length > 0) {
                tar.addFile("./var/data", data.length, 0644, 0, new ByteArrayInputStream(data));
            }
            tar.finish();
        }
        return file;
    }
}
