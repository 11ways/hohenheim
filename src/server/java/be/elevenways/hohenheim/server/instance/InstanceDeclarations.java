package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.runtime.SpecFeature;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.source.GitRepository;
import be.elevenways.hohenheim.server.source.SourceOwnership;
import be.elevenways.hohenheim.source.GitRefNames;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The instance declarations that must be refused AT THE WRITE, on the form the operator
 * submitted them on, rather than hours later on a deploy nobody is watching.
 *
 * AIDEV-NOTE: both rules here already existed further down the road -- {@code
 * RuntimeImages.requireFor} refuses an imageless workload at deploy, and
 * {@code GitRepository} refuses a credentialed clone URL when it runs git. Neither is
 * removed: this hook is the EARLY half, and it deliberately throws the SAME named
 * refusal so the operator reads one sentence whichever moment catches it. A record that
 * got past this hook before it existed still meets the late half.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceDeclarations {

    private static boolean installed;

    private InstanceDeclarations() {
    }

    /** Install the declaration refusals on the instance write funnel (MODULES stage). */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;

        InstanceModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceModel.class), row);
            // Only a write that leaves the record LIVE has a declaration to judge: a soft
            // delete of a record that never named an image must not be refused for the
            // very thing it is undoing.
            if (row.afterWrite(InstanceModel.DELETED_AT, stored) != null) {
                return;
            }
            Violations refused = judge(row, stored);
            if (!refused.isEmpty()) {
                throw refused;
            }
        });
    }

    /**
     * Every declaration refusal the row would meet at the write, COLLECTED rather than
     * thrown at the first one, so a form shows all of them in one pass.
     *
     * AIDEV-NOTE: this is the one judgment; the write hook throws it and the CMS create
     * lane ({@code InstanceParts.place}) merges it with the placement refusal
     * BEFORE the save, because the hook can only run inside the save and a refusal thrown
     * ahead of it (placement) used to hide every refusal behind it. The save re-judges an
     * already-passing row, which is cheap and keeps the hook the authority.
     *
     * @param stored the row as it is on disk, or null on a create
     */
    public static @NonNull Violations judge(@NonNull Row row, @Nullable Row stored) {
        Violations refused = new Violations();
        collect(refused, () -> requireRuntimeImage(row, stored));
        collect(refused, () -> requireUsableRepository(row, stored));
        collect(refused, () -> requirePortsTheModePublishes(
            RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored))));
        collect(refused, () -> requireOwnMacAddress(row, stored));
        collect(refused, () -> requirePoolOnIncus(row, stored));
        collect(refused, () -> requireProgramsOnItsServer(row, stored));
        collect(refused, () -> requireSwapBesideMemory(RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored))));
        collect(refused, () -> requireShmWithinMemory(row, stored));
        collect(refused, () -> requireShmOnDocker(row, stored));
        collect(refused, () -> requirePortsApart(row, stored));
        collect(refused, () -> requireConnectionToPublishOn(row, stored));
        collect(refused, () -> BackupWhileRunning.requireInstant(row, stored));
        collect(refused, () -> requireConfinement(row.get(InstanceModel.ID),
            RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored))));
        collect(refused, () -> Computers.requireConfined(row, stored));
        if (stored != null) {
            // The form offers exactly InstanceKinds.kindChangesOf; this is the write's half of the same answer.
            collect(refused, () -> InstanceKinds.requireKindChange(stored,
                row.afterWrite(InstanceModel.KIND, stored)));
            collect(refused, () -> requireStoragePoolKept(row, stored));
        }
        return refused;
    }

    private static void collect(@NonNull Violations into, @NonNull Runnable rule) {
        try {
            rule.run();
        } catch (Violations refused) {
            into.addAll(refused);
        }
    }

    /**
     * A write that gives a placed record a setting whose program its server lacks (a VM's TPM without swtpm) is
     * refused in the words of the missing program, before the deploy that would fail on it; a record not placed yet is
     * judged by its placement (InstanceKindHandler.requirePlaceableOn), a need it already had is not asked again.
     */
    static void requireProgramsOnItsServer(@NonNull Row row, @Nullable Row stored) {
        InstanceKindHandler kind = InstanceKinds.getHandler(String.valueOf((Object) row.afterWrite(InstanceModel.KIND,
            stored)));
        Integer hostId = RawValues.parsedInt((Object) row.afterWrite(InstanceModel.HOST_ID, stored));
        if (kind == null || hostId == null) {
            return;
        }
        List<InstanceKindHandler.ProgramNeed> needs = new ArrayList<>(
            kind.programsNeeded(RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored))));
        if (stored != null && Objects.equals(stored.get(InstanceModel.HOST_ID), hostId)) {
            needs.removeAll(kind.programsNeeded(InstanceModel.settingsOf(stored)));
        }
        InstanceKindHandler.requireProgramsOn(HostModel.nameOf(hostId), needs);
    }

    /**
     * A swap is declared beside a maximum memory or not at all, and never below 0: refused in words before anything
     * is stored, on both runtimes.
     *
     * AIDEV-NOTE: neither runtime can keep a swap without a memory cap. Docker's MemorySwap is memory plus swap and is
     * only written inside the cap (ResourceLimits), so "0 allows none" would write nothing and leave the container
     * free to swap; Incus writes limits.memory.swap but the kernel ignores it without a limit (measured on daystrom
     * 2026-12-05: memory.swap.max stays "max"). An empty value is no declaration and is never judged.
     */
    static void requireSwapBesideMemory(@NonNull Map<String, Object> settings) {
        Integer swap = RawValues.parsedInt(settings.get(InstanceKindFields.SWAP_LIMIT_MB));
        if (swap == null) {
            return;
        }
        String field = InstanceModel.SETTINGS.getName() + "." + InstanceKindFields.SWAP_LIMIT_MB;
        if (swap < 0) {
            throw Violations.ofField(field, swap, HohenheimMicrocopy.VIOLATIONS.of("swap_below_zero"));
        }
        if (RawValues.positiveInt(settings.get(InstanceKindFields.MEMORY_LIMIT_MB)) == null) {
            throw Violations.ofField(field, swap, HohenheimMicrocopy.VIOLATIONS.of("swap_without_memory_limit"));
        }
    }

    /**
     * A shared memory size is at least 1 MB and at most the app's maximum memory (its kind's footprint where it sets
     * none): refused in words before anything is stored, since Docker charges what /dev/shm holds to the container's
     * memory and a larger one could never be filled. An empty value is no declaration and is never judged.
     */
    static void requireShmWithinMemory(@NonNull Row row, @Nullable Row stored) {
        Map<String, Object> settings = RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored));
        Integer shm = RawValues.parsedInt(settings.get(InstanceKindFields.SHM_SIZE_MB));
        if (shm == null) {
            return;
        }
        String field = InstanceModel.SETTINGS.getName() + "." + InstanceKindFields.SHM_SIZE_MB;
        if (shm < 1) {
            throw Violations.ofField(field, shm, HohenheimMicrocopy.VIOLATIONS.of("shm_size_below_one"));
        }
        InstanceKindHandler kind = InstanceKinds.getHandler(String.valueOf((Object) row.afterWrite(InstanceModel.KIND,
            stored)));
        Integer memory = RawValues.positiveInt(settings.get(InstanceKindFields.MEMORY_LIMIT_MB));
        int cap = memory != null ? memory : kind == null ? 0 : kind.defaultFootprintMb(settings);
        if (cap > 0 && shm > cap) {
            throw Violations.ofField(field, shm, HohenheimMicrocopy.VIOLATIONS.of("shm_size_above_memory")
                .withArg("shm", shm).withArg("memory", cap));
        }
    }

    /**
     * A shared memory size is a mount Docker makes, so a record on an Incus server (a workspace's other runtime) is
     * refused it at the write, never at the deploy its driver would refuse. A record not placed yet is judged by its
     * placement.
     */
    static void requireShmOnDocker(@NonNull Row row, @Nullable Row stored) {
        Map<String, Object> settings = RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored));
        Integer hostId = RawValues.parsedInt((Object) row.afterWrite(InstanceModel.HOST_ID, stored));
        if (RawValues.parsedInt(settings.get(InstanceKindFields.SHM_SIZE_MB)) == null || hostId == null) {
            return;
        }
        Row server = Models.get(HostModel.class).findById(hostId);
        if (server != null && HostModel.isIncus(server)) {
            requireNoShmOnIncus(String.valueOf((Object) server.get(HostModel.NAME)), settings);
        }
    }

    /** @throws Violations {@code shm_size_not_docker} for settings that size the shared memory on this Incus server */
    static void requireNoShmOnIncus(@NonNull String serverName, @NonNull Map<String, Object> settings) {
        Integer shm = RawValues.parsedInt(settings.get(InstanceKindFields.SHM_SIZE_MB));
        if (shm != null) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + InstanceKindFields.SHM_SIZE_MB, shm,
                HohenheimMicrocopy.VIOLATIONS.of("shm_size_not_docker").withArg("server", serverName));
        }
    }

    /**
     * A process limit is a whole number of at least {@link InstanceKindFields#PROCESS_LIMIT_FLOOR} and at most
     * {@link InstanceKindFields#PROCESS_LIMIT_CEILING}, and a guest's own
     * range of user numbers is refused beside privileged (which uses the server's numbers as they are), beside nesting
     * and beside folders of its own: each in words before anything is stored. An empty value is no declaration.
     *
     * AIDEV-NOTE: a settings write that skips the form is not coerced by the field (InstanceKindFields.typedNumbers),
     * so text or a number past an int would read as absent and pass silently: refused here instead.
     *
     * @param instanceId the record's id, null on a create (which declares no folder of its own yet)
     */
    static void requireConfinement(@Nullable Integer instanceId, @NonNull Map<String, Object> settings) {
        Object rawProcesses = settings.get(InstanceKindFields.PROCESS_LIMIT);
        Integer processes = RawValues.parsedInt(rawProcesses);
        String processField = InstanceModel.SETTINGS.getName() + "." + InstanceKindFields.PROCESS_LIMIT;
        if (processes == null && !RawValues.trimmed(rawProcesses).isEmpty()) {
            throw Violations.ofField(processField, String.valueOf(rawProcesses),
                HohenheimMicrocopy.VIOLATIONS.of("process_limit_not_a_number"));
        }
        if (processes != null && processes < InstanceKindFields.PROCESS_LIMIT_FLOOR) {
            throw Violations.ofField(processField, processes, HohenheimMicrocopy.VIOLATIONS.of("process_limit_too_low")
                .withArg("least", InstanceKindFields.PROCESS_LIMIT_FLOOR));
        }
        if (processes != null && processes > InstanceKindFields.PROCESS_LIMIT_CEILING) {
            throw Violations.ofField(processField, processes, HohenheimMicrocopy.VIOLATIONS.of("process_limit_too_high")
                .withArg("most", InstanceKindFields.PROCESS_LIMIT_CEILING));
        }
        if (!RawValues.isOn(settings, SystemContainerKind.ISOLATED_IDS)) {
            return;
        }
        String field = InstanceModel.SETTINGS.getName() + "." + SystemContainerKind.ISOLATED_IDS.getName();
        if (RawValues.isOn(settings, SystemContainerKind.PRIVILEGED_FLAG)) {
            throw Violations.ofField(field, true, HohenheimMicrocopy.VIOLATIONS.of("isolated_ids_privileged"));
        }
        if (RawValues.isOn(settings, SystemContainerKind.NESTING)) {
            throw Violations.ofField(field, true, HohenheimMicrocopy.VIOLATIONS.of("isolated_ids_nesting"));
        }
        SystemContainerKind.requireIsolatedWithoutOwnFolders(instanceId, settings);
    }

    /**
     * The storage pool a record's disks are made on is chosen at create and kept: moving a guest between pools is not
     * offered, so a write that changes the declared pool of an existing record is refused rather than ignored.
     */
    static void requireStoragePoolKept(@NonNull Row row, @NonNull Row stored) {
        String before = GuestStoragePool.declaredIn(RawValues.map(stored.get(InstanceModel.SETTINGS)));
        String after = GuestStoragePool.declaredIn(RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored)));
        if (!Objects.equals(before, after)) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + GuestStoragePool.SETTING, after,
                HohenheimMicrocopy.VIOLATIONS.of("storage_pool_kept")
                    .withArg("name", String.valueOf((Object) stored.get(InstanceModel.NAME))));
        }
    }

    /**
     * A storage pool is a fact of an Incus server: a record of a kind no runtime it runs on gives pools to (the Docker
     * kinds), or on a server of another runtime, is refused at the write, never kept as a setting nothing reads. An
     * unknown kind delivers nothing, so it is refused too. A record not placed yet is judged by its placement.
     */
    static void requirePoolOnIncus(@NonNull Row row, @Nullable Row stored) {
        String declared = GuestStoragePool.declaredIn(RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored)));
        if (declared == null) {
            return;
        }
        String field = InstanceModel.SETTINGS.getName() + "." + GuestStoragePool.SETTING;
        String kindName = String.valueOf((Object) row.afterWrite(InstanceModel.KIND, stored));
        InstanceKindHandler kind = InstanceKinds.getHandler(kindName);
        if (kind == null || !kind.deliversAnywhere(SpecFeature.STORAGE_POOL)) {
            throw Violations.ofField(field, declared, HohenheimMicrocopy.VIOLATIONS.of("storage_pool_kind")
                .withArg("kind", kindName));
        }
        Integer hostId = RawValues.parsedInt((Object) row.afterWrite(InstanceModel.HOST_ID, stored));
        Row server = hostId == null ? null : Models.get(HostModel.class).findById(hostId);
        if (server != null && !HostModel.isIncus(server)) {
            throw Violations.ofField(field, declared, HohenheimMicrocopy.VIOLATIONS.of("storage_pool_not_incus")
                .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
        }
    }

    /**
     * A kind that cannot deploy without a runtime image must name one.
     *
     * AIDEV-NOTE: {@code requiresRuntimeImage()} and NOT {@code usesRuntimeImage()}. The
     * second only says the picker resolves: an application MAY name a runtime image as
     * its build base and deploys perfectly well without one, so requiring it there would
     * refuse every application create. The kind carries the fact, so a kind that starts
     * requiring an image inherits this refusal with nothing wired here.
     */
    private static void requireRuntimeImage(@NonNull Row row, @Nullable Row stored) {

        InstanceKindHandler handler = InstanceKinds.getHandler(row.afterWrite(InstanceModel.KIND, stored));

        if (handler == null || !handler.requiresRuntimeImage()) {
            return;
        }

        if (row.afterWrite(InstanceModel.RUNTIME_IMAGE_ID, stored) == null) {
            throw Violations.ofField(InstanceModel.RUNTIME_IMAGE_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("runtime_image_required"));
        }
    }

    /**
     * A guest whose network mode publishes no ports (one on the local network, reached on its own address) declares
     * none; VmKind.publicationsOf asks the same rule at deploy.
     */
    static void requirePortsTheModePublishes(@NonNull Map<String, Object> settings) {
        if (!GuestNetworkMode.of(settings).publishesPorts() && PublishedPort.declaredIn(settings)) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + PublishedPort.FIELD,
                settings.get(PublishedPort.FIELD), HohenheimMicrocopy.VIOLATIONS.of("vm_lan_ports"));
        }
    }

    /**
     * Two published ports of one app reach different ports inside it ({@link PublishedPort#requireApart}); judged when
     * the write sets the map, so a stored overlap from before this rule never locks an unrelated edit.
     */
    private static void requirePortsApart(@NonNull Row row, @Nullable Row stored) {
        Map<String, Object> settings = RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored));
        Object declared = settings.get(PublishedPort.FIELD);
        if (declared == null || stored != null
                && Objects.equals(declared, InstanceModel.settingsOf(stored).get(PublishedPort.FIELD))) {
            return;
        }
        PublishedPort.requireApart(PublishedPort.of(settings));
    }

    /**
     * An app whose connection is a network of one's own has none to publish a port on, so a write that gives it one is
     * refused here, where OwnNetworks refuses the network to an app that publishes one: its next start would refuse it.
     * Judged when the write changes what it publishes, so an app stored so before this rule can still be mended.
     */
    private static void requireConnectionToPublishOn(@NonNull Row row, @Nullable Row stored) {
        InstanceKindHandler kind = stored == null ? null : InstanceKinds.handlerOf(stored);
        if (kind == null || !row.changes(InstanceModel.SETTINGS, stored)) {
            return;
        }
        List<PortPublication> publications = kind.publishedOutsideItsNetwork(
            RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored)));
        if (publications.isEmpty()
                || publications.equals(kind.publishedOutsideItsNetwork(InstanceModel.settingsOf(stored)))) {
            return;
        }
        OwnNetworks.Connection connection = OwnNetworks.connectionOf(stored.get(InstanceModel.ID));
        if (connection != null) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + PublishedPort.FIELD, null,
                HohenheimMicrocopy.VIOLATIONS.of("network_connection_publishes")
                    .withArg("app", InstanceModel.nameOf(stored)).withArg("network", connection.network())
                    .withArg("ports", OwnNetworks.portsText(publications)).withArg("count", publications.size()));
        }
    }

    /**
     * A fixed MAC address a write moves must be one a network card can carry, and no other live machine of this
     * controller may hold it: two guests with one address take each other's reservation on the LAN.
     *
     * AIDEV-NOTE: judged across every host of this controller, not one: a guest moves between hosts with its address,
     * and the LAN that reserves it by MAC is usually one network for all of them. Only a write that moves the address
     * or brings the guest back from the trash is judged, so a stored duplicate (from before this rule) never locks an
     * unrelated edit. A trashed guest holds no address: its workload is destroyed and nothing purges trashed rows, so
     * counting them would lock a destroyed guest's address forever; the restore is judged instead.
     */
    private static void requireOwnMacAddress(@NonNull Row row, @Nullable Row stored) {
        Map<String, Object> settings = RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored));
        String declared = GuestMacAddress.declaredIn(settings);
        String before = stored == null ? null : GuestMacAddress.declaredIn(InstanceModel.settingsOf(stored));
        boolean restored = stored != null && InstanceModel.SOFT_DELETE.isTrashed(stored)
            && row.afterWrite(InstanceModel.DELETED_AT, stored) == null;
        if (declared == null || declared.equals(before) && !restored) {
            return;
        }
        String field = InstanceModel.SETTINGS.getName() + "." + GuestMacAddress.SETTING;
        String address = GuestMacAddress.normalized(declared);
        if (address == null) {
            throw Violations.ofField(field, declared, HohenheimMicrocopy.VIOLATIONS.of("mac_address_invalid")
                .withArg("value", declared));
        }
        Row holder = macHolder(address, stored == null ? null : stored.get(InstanceModel.ID));
        if (holder != null) {
            throw Violations.ofField(field, declared, HohenheimMicrocopy.VIOLATIONS.of("mac_address_taken")
                .withArg("value", declared)
                .withArg("name", String.valueOf((Object) holder.get(InstanceModel.NAME))));
        }
    }

    /**
     * @param address a normalized address ({@link GuestMacAddress#normalized})
     * @return the live machine of this controller other than {@code except} that holds {@code address}, or null
     */
    static @Nullable Row macHolder(@NonNull String address, @Nullable Integer except) {
        for (Row other : Models.get(InstanceModel.class).find().all()) {
            if (!Objects.equals(other.get(InstanceModel.ID), except)
                    && address.equals(GuestMacAddress.of(InstanceModel.settingsOf(other)))) {
                return other;
            }
        }
        return null;
    }

    /**
     * A raw repository URL must be something git can clone, and may not carry a credential;
     * the source's branch and build directory must be what git and the build lane accept.
     *
     * AIDEV-NOTE: the provider lane hands its token to git through the exec ENVIRONMENT
     * and nothing else, so nothing is written down; a hand-typed
     * {@code https://user:token@host/repo.git} is the one spelling that ends up in
     * {@code .git/config} inside the workspace volume and STAYS there. What counts as a
     * credential is {@link GitRepository#embeddedCredential}, and what counts as a clone
     * URL is {@link GitRepository#isSupportedCloneUrl} -- both live beside the runner that
     * actually spawns git, including the credential rule's deliberate carve-out for a bare
     * {@code ssh://user@host} username. The credential half is asked FIRST: a credentialed
     * URL is perfectly well-formed, and the operator must read the refusal that is about
     * the secret rather than one about the shape.
     */
    private static void requireUsableRepository(@NonNull Row row, @Nullable Row stored) {

        // Judged when the write moves the settings, never because the row carries them (a narrow save hands its
        // hooks the whole stored record): the checkout re-asks at use time, so a stored repository never locks an
        // unrelated edit.
        if (!row.isWritten(InstanceModel.SETTINGS) && !row.changes(InstanceModel.SETTINGS, stored)) {
            return;
        }

        // The branch reaches git's argv whichever lane names the repository (a raw URL or a
        // provider binding); one git would read as an option, or that is no ref at all, is
        // refused where it is typed rather than at the next checkout.
        Object branch = InstanceModel.settingsOf(row).get(GitSourceSchema.BRANCH);
        String named = trimmed(branch);
        if (!named.isEmpty() && !GitRefNames.isValid(named)) {
            throw Violations.ofField(GitSourceSchema.BRANCH, named,
                HohenheimMicrocopy.VIOLATIONS.of("source_branch_invalid"));
        }

        // The build command runs in this directory under the checkout; one that climbs out
        // is refused where it is typed, and again where the build runs.
        SourceBuildDetail.requireContainedDirectory(InstanceModel.settingsOf(row));

        Object declared = InstanceModel.settingsOf(row).get(GitSourceSchema.REPOSITORY_URL);
        String url = trimmed(declared);

        if (url.isEmpty()) {
            return;
        }

        // A credentialed value is never echoed back: it is the secret this refusal is about.
        if (GitRepository.embeddedCredential(url) != null) {
            throw Violations.ofField(GitSourceSchema.REPOSITORY_URL, null,
                HohenheimMicrocopy.VIOLATIONS.of("repository_url_credential"));
        }

        // A malformed one is only a typo, and the operator corrects it in place.
        if (!GitRepository.isSupportedCloneUrl(url)) {
            throw Violations.ofField(GitSourceSchema.REPOSITORY_URL, url,
                HohenheimMicrocopy.VIOLATIONS.of("repository_url_invalid"));
        }

        // AIDEV-NOTE: a LOCAL source (a path or file:// URL on the controller) is an operator
        // facility: a tenant naming one would clone ANOTHER tenant's checkout directory. The
        // write gate refuses it for a tenant write and for a record a tenant holds manage on;
        // the checkout re-asks at use time (GitCheckout via SourceOwnership), because a record
        // granted to a tenant later must lose the reach then, not at its next edit.
        if (!GitRepository.isRemoteCloneUrl(url)) {
            Integer id = row.get(InstanceModel.ID);
            // Ownership only: the mark this write leaves is OperatorTrustedWrites' to stamp, before this hook runs.
            boolean operatorOwned = !TenantWrites.isTenantOriginated()
                && (id == null || SourceOwnership.isOperatorOwned(InstanceModel.MODEL_ID, id));
            if (!operatorOwned) {
                throw Violations.ofField(GitSourceSchema.REPOSITORY_URL, url,
                    HohenheimMicrocopy.VIOLATIONS.of("repository_url_local_refused"));
            }
        }
    }
}
