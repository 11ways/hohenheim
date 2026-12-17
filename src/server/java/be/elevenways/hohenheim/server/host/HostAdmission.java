package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.HostTrustSlot;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * The placement gate the host record exists for: NEW tenant-authored workloads
 * (the instance tier) land only on a host an operator ADMITTED after a passing
 * preflight, whose posture can satisfy THIS workload's isolation, whose
 * shared-kernel risk an operator has accepted by name, and whose dedication no
 * other owner holds. Stop/destroy are never gated -- cleanup must always be possible.
 */
public final class HostAdmission {

    /** The words a tenant reads for any refusal of this gate: they name no host, which is operator inventory. */
    public static final Microcopy TENANT_WORDS = HohenheimMicrocopy.VIOLATIONS.of("instance_placement_blocked");

    private HostAdmission() {
    }

    /**
     * Refuse instance placement on a host that is not admitted, whose posture does not
     * accept this workload, or whose dedication another owner already holds.
     *
     * AIDEV-NOTE: the 1-arg form was DELETED rather than defaulted when the isolation and
     * owner arguments landed. A default would be a second, quieter API over the same gate
     * -- and the value it would have to default to (shared kernel, unknown owner) is
     * exactly the pair a caller most needs the compiler to make them think about.
     *
     * @param isolation the boundary the workload's kind provides
     *        ({@code InstanceKindHandler.isolation()})
     * @param ownerBucket the quota bucket the workload is (or will be) charged to; null
     *        means the caller cannot name an owner, which a dedicated host refuses and a
     *        trusted-only host refuses too (only the operator's own bucket passes there)
     * @throws Violations {@code host_not_admitted}, {@code host_posture_refuses},
     *         {@code host_posture_requires_vm}, {@code host_posture_unacknowledged},
     *         {@code host_dedicated_to_other}, {@code host_contact_lapsed},
     *         {@code host_preflight_check_now_required}, or one of
     *         {@link #requireKernelTruth}'s refusals
     */
    public static void requireInstancePlacement(int serverId,
                                                @NonNull WorkloadIsolation isolation,
                                                @Nullable String ownerBucket) {
        refusedInTenantWords(() -> placementChecks(serverId, isolation, ownerBucket));
    }

    /**
     * Runs the gate's checks, a refusal a tenant caused said without the host's name.
     *
     * @throws Violations the checks' refusal, worded for its caller
     */
    private static void refusedInTenantWords(@NonNull Runnable checks) {
        try {
            checks.run();
        } catch (Violations refused) {
            // AIDEV-NOTE: EVERY refusal below interpolates the host's NAME, and a tenant
            // reaches this gate by clicking Deploy on their own instance -- the /manage
            // surface blanks the host everywhere else precisely because it is operator
            // inventory. The substitution sits at the ONE gate rather than at each caller
            // so a future caller cannot forget it, and instancePlacementRefusal inherits it.
            // The question is about the PRINCIPAL (isTenantOriginated), not about the panel:
            // an admin reading /manage is not a tenant, and the PAGE makes that projection
            // separately by surface. Same withholding as InstanceBackups.backupNow.
            if (TenantWrites.isTenantOriginated()) {
                throw Violations.ofForm(TENANT_WORDS);
            }
            throw refused;
        }
    }

    /**
     * The gate's refusal in the words an operator reads, for a caller that records a refusal for both its readers:
     * whoever may not see the host reads {@link #TENANT_WORDS} instead (a release's admission stores both).
     *
     * AIDEV-NOTE: the one way past the tenant substitution of {@link #refusedInTenantWords}, so its caller says which
     * words a tenant is told; it runs the same checks as {@link #requireInstancePlacement}, never a copy of them.
     *
     * @return the refusal naming the host, null when placement is allowed
     */
    public static @Nullable Violations placementRefusalAsOperatorReadsIt(int serverId,
                                                                         @NonNull WorkloadIsolation isolation,
                                                                         @Nullable String ownerBucket) {
        try {
            placementChecks(serverId, isolation, ownerBucket);
            return null;
        } catch (Violations refused) {
            return refused;
        }
    }

    private static void placementChecks(int serverId,
                                        @NonNull WorkloadIsolation isolation,
                                        @Nullable String ownerBucket) {
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            throw Violations.ofForm(PlacementRefusal.NOT_ADMITTED.text()
                .withArg("name", String.valueOf(serverId)));
        }
        placementChecks(server, serverId, isolation, ownerBucket, () -> residentsOn(serverId));
    }

    /** @param residents every workload on the host, read only when its dedication asks */
    private static void placementChecks(@NonNull Row server, int serverId,
                                        @NonNull WorkloadIsolation isolation,
                                        @Nullable String ownerBucket,
                                        @NonNull Supplier<List<Row>> residents) {
        String admission = server.get(HostModel.ADMISSION);
        if (!HostModel.ADMISSION_ADMITTED.equals(admission)) {
            throw Violations.ofForm(PlacementRefusal.NOT_ADMITTED.text()
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
        }
        requireVerifiedIdentity(server);
        // AIDEV-NOTE: "Trusted only" is "operator-owned workloads only" (HostModel.POSTURE_TRUSTED_ONLY), so the
        // operator's own workload passes and every tenant's is refused. Whose it is is ONE fact, the bucket it is
        // charged to (RecordOwners.creationOwnerSubjects: the empty set is the operator; a project's app is the
        // project group's), the same fact dedication judges by below. A fresh install's local host is trusted only,
        // and refusing its own administrator's first app was the fresh-install rehearsal's stumble.
        if (!HostModel.acceptsTenantWorkloads(server) && !OwnerBudget.INSTANCES.operatorBucket().equals(ownerBucket)) {
            throw Violations.ofForm(PlacementRefusal.POSTURE_REFUSES.text()
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
        }
        requirePostureSatisfies(server, isolation);
        requireDedicationRespected(server, ownerBucket, residents);
        requireKernelTruth(server);
        requirePreflightVerdictForPosture(server);
        requireRecentContact(server);
    }

    /**
     * Refuse placement on a host whose STORED preflight no longer passes under the
     * posture the host declares TODAY.
     *
     * AIDEV-NOTE: the posture-escalation half of the same live-gate stance
     * {@link #requireKernelTruth} takes, and it exists because that one only covered a
     * THIRD of the exposure. All three posture-sensitive Incus checks freeze their
     * required flag at probe time; {@code kernel_isolation_lane} is re-gated above
     * because a gate happened to read its stored status directly, while
     * {@code container_userns} and {@code container_seccomp} were re-read by nobody. A
     * host preflighted as {@code trusted_only} therefore stored two advisory FAILs, kept
     * {@code preflight_ok = true}, and after a flip to {@code shared_container} passed
     * every gate with its kernel isolation known-broken and unread.
     * {@link HostPreflight#failedRequirementNow} re-derives the verdict from the flags
     * already stored -- no probe, no ssh, no daemon call.
     *
     * The refusal names the check and what it found in words (the host page's own check and finding copy), never a
     * check token: the stored required flag is not always a posture's (a Docker check is required by its battery), so
     * the sentence claims no history the record cannot prove.
     *
     * @throws Violations {@code host_preflight_check_now_required}, naming the check and its finding
     */
    public static void requirePreflightVerdictForPosture(@NonNull Row server) {
        String failed = HostPreflight.failedRequirementNow(server);
        if (failed != null) {
            Microcopy finding = HostPreflight.storedFinding(server, failed);
            throw Violations.ofForm(PlacementRefusal.CHECK_NOW_REQUIRED.text()
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME)))
                .withArg("check", HostPreflight.checkLabel(failed))
                .withArg("finding", finding != null ? finding : Microcopy.literal("")));
        }
    }

    /**
     * The posture/workload PAIRING: a host that promises VM isolation refuses a
     * shared-kernel workload, and a host whose posture is shared-container refuses
     * hostile-tenant containers until an operator has accepted that risk by name.
     *
     * AIDEV-NOTE: the VM refusal is checked FIRST because a vm_isolated host is
     * deliberately not acknowledgeable -- offering "acknowledge this" for a host whose
     * posture cannot be satisfied at all would point the operator at the wrong lever.
     * Declaring shared_container and acknowledging it is the honest escape, and it is ONE
     * mechanism rather than two.
     *
     * AIDEV-NOTE: the acknowledgement gate binds SHARED-KERNEL workloads only. A VM on a
     * shared_container host does not incur the shared-kernel risk the warning is about, so
     * refusing it would be a gate asking for consent to something that is not happening.
     * The refusal fires on the FIRST such container, not the second: the acknowledgement
     * is about the POSTURE, not about a count, and refusing only the second would assert
     * that the first is safe.
     *
     * @throws Violations {@code host_posture_requires_vm} or
     *         {@code host_posture_unacknowledged}
     */
    public static void requirePostureSatisfies(@NonNull Row server,
                                               @NonNull WorkloadIsolation isolation) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        if (HostModel.postureRequiresVirtualMachine(server, isolation)) {
            throw Violations.ofForm(PlacementRefusal.POSTURE_REQUIRES_VM.text().withArg("name", name));
        }
        if (isolation == WorkloadIsolation.SHARED_KERNEL
                && !HostModel.postureAcknowledged(server)) {
            throw Violations.ofForm(
                PlacementRefusal.POSTURE_UNACKNOWLEDGED.text().withArg("name", name));
        }
    }

    /**
     * A {@code dedicated} host belongs to ONE owner: a live workload charged to any other
     * bucket (the operator's empty-set bucket included) closes it to everybody else.
     *
     * AIDEV-NOTE: this MOVED here from InstancePlacement, superseding the
     * recorded decision that exclusivity was "placement's own, because it is not a deploy
     * refusal". That premise was broken by placement's own admin lane:
     * {@code InstancePlacement.forActor} honours a caller-supplied {@code server_id} for an
     * admin and returns it WITHOUT walking chooseForOwner, so the exclusivity check never
     * ran for the one actor who can name a host. The clause says dedication is "enforced by
     * the allocator, not operator memory", and a rule only the non-admin path runs is
     * operator memory wearing an allocator's clothes. In the gate it binds every lane.
     *
     * A workload already ON the host is counted like any other, and that is correct: its
     * own bucket matches, so it never refuses itself, while a host that somehow holds two
     * owners refuses the NEXT deploy of either instead of pretending the promise still
     * holds. Stop and destroy are never gated, so unpicking it is always possible.
     *
     * @throws Violations {@code host_dedicated_to_other}
     */
    public static void requireDedicationRespected(@NonNull Row server, int serverId,
                                                  @Nullable String ownerBucket) {
        requireDedicationRespected(server, ownerBucket, () -> residentsOn(serverId));
    }

    /** @param residents every workload on the host, read only for a dedicated one */
    private static void requireDedicationRespected(@NonNull Row server, @Nullable String ownerBucket,
                                                   @NonNull Supplier<List<Row>> residents) {
        if (!HostModel.POSTURE_DEDICATED.equals(server.get(HostModel.POSTURE))) {
            return;
        }
        for (Row instance : residents.get()) {
            String charged = instance.get(InstanceModel.QUOTA_BUCKET);
            if (charged == null || !charged.equals(ownerBucket)) {
                throw Violations.ofForm(PlacementRefusal.DEDICATED_TO_OTHER.text()
                    .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
            }
        }
    }

    /** @return every workload on this host, as the dedication check reads them */
    public static @NonNull List<Row> residentsOn(int serverId) {
        return Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(serverId)).all();
    }

    /**
     * A host that has not ANSWERED inside the declared bound takes no new workload.
     *
     * AIDEV-NOTE: the heartbeat had no reader with an age bound at all. Every sweep that
     * reaches a daemon stamps {@code last_seen_at} ({@code ReapIncusControllers} every 15
     * minutes, {@code DockerReconciler} hourly, plus preflight and the explicit probe action) and
     * nothing anywhere compared it to a clock -- so a host that stopped answering stayed
     * {@code admitted} and kept receiving placements, with a status string no code read as
     * its only trace.
     *
     * REFUSE rather than deprioritise, and the reason it is not the outage it looks like:
     * this refuses ONE host, and {@link be.elevenways.hohenheim.server.instance.InstancePlacement}
     * walks every host, so a lapsed host moves the placement instead of failing it. The
     * deploy onto a silent daemon was going to fail anyway -- after a record existed and
     * capacity was booked -- and a named refusal at the chooser is strictly better than a
     * broken deploy. Deprioritising cannot deliver that: a soft score still lands the
     * workload there when it is the only host of its runtime, which is exactly the case
     * this exists for. The remaining risk -- a stopped sweeper lapsing every host at once
     * -- is bounded by a default three times the slowest write cadence and by 0 meaning
     * "no bound".
     *
     * A host that has NEVER been contacted is not lapsed: {@code last_seen_at} is null
     * there, and admission answers for it already ({@code admit_needs_preflight} cannot
     * pass without a preflight, and a passing preflight stamps the column).
     *
     * @throws Violations {@code host_contact_lapsed}
     */
    public static void requireRecentContact(@NonNull Row server) {
        Integer minutes = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Hosts.CONTACT_MAX_AGE_MINUTES);
        if (minutes == null || minutes <= 0) {
            return;
        }
        Instant lastSeen = server.get(HostModel.LAST_SEEN_AT);
        if (lastSeen == null
                || lastSeen.isAfter(Now.instant().minus(Duration.ofMinutes(minutes)))) {
            return;
        }
        throw Violations.ofForm(PlacementRefusal.CONTACT_LAPSED.text()
            .withArg("name", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("minutes", Duration.between(lastSeen, Now.instant()).toMinutes()));
    }

    /**
     * A host that accepts tenant workloads must be able to PROVE its workload isolation in
     * the kernel it runs them on.
     *
     * AIDEV-NOTE: kernel-truth verification is mandatory for Incus hosts.
     * It used to be optional, so an Incus host could accept hostile
     * tenants while nothing ever read the daemon host's nftables -- and upstream's
     * failed-detach race means a workload's declared isolation and its actual isolation
     * genuinely disagree at a measured 2-in-34. Optional verification of a boundary that
     * demonstrably breaks is not a diagnostic gap, it is an unwatched boundary.
     *
     * AIDEV-NOTE: the gate is on ADMISSION (may tenant workloads land here), never on
     * trust. A storage-only or operator-only host still enrols, confirms and serves as a
     * backup destination with no lane at all -- that is the recorded backup-target
     * decision, and {@link #requireBackupDestination} deliberately does not call this.
     *
     * AIDEV-NOTE: it is checked LIVE at every placement rather than backfilled onto the
     * admission column. Silently cordoning an already-admitted production host at deploy
     * time is an availability decision no migration may take on an operator's behalf; a
     * live gate stops NEW tenant workloads by name while running ones and every cleanup
     * path stay untouched, the operator sees the reason on the host form
     * ({@code kernel_isolation_state}) and the next preflight turns the check REQUIRED and
     * flips the stored verdict. Nothing is silent and nothing is destroyed.
     *
     * AIDEV-NOTE: DOCKER hosts pass through. Their nft lane is proven by the preflight's
     * own required {@code nftables} check, which has always failed a host it cannot
     * transact on -- adding a second gate over the same evidence would be theater.
     *
     * @throws Violations {@code host_kernel_lane_missing} or {@code host_kernel_lane_unproven}
     */
    public static void requireKernelTruth(@NonNull Row server) {
        if (!HostModel.isIncus(server) || !HostModel.acceptsTenantWorkloads(server)) {
            return;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        if (!IncusKernelIsolation.laneAvailable(server)) {
            throw Violations.ofForm(PlacementRefusal.KERNEL_LANE_MISSING.text().withArg("name", name));
        }
        if (!HostPreflight.STATUS_PASS.equals(
                HostPreflight.storedCheckStatus(server, IncusPreflight.KERNEL_LANE_CHECK))) {
            throw Violations.ofForm(PlacementRefusal.KERNEL_LANE_UNPROVEN.text().withArg("name", name)
                .withArg("check", HostPreflight.checkLabel(IncusPreflight.KERNEL_LANE_CHECK)));
        }
    }

    /**
     * A remote host must have a pinned host key an operator CONFIRMED out of band.
     * Checked at placement as well as at admit: the admission column is a stored
     * decision, the pin is the thing that decides whether the machine we would be
     * talking to is the machine that decision was about.
     *
     * @throws Violations {@code host_key_unverified} or {@code host_quarantined}
     */
    public static void requireVerifiedIdentity(@NonNull Row server) {
        // Remote transports only: docker-over-ssh AND incus-over-https both pin; the two
        // local-socket shapes have no wire identity to verify.
        if (!HostModel.requiresPinnedIdentity(server)) {
            return;
        }
        requireTrustedSlot(server, HostTrustSlot.transportOf(server));
    }

    /**
     * The gate one named trust relationship passes: pinned, operator-CONFIRMED and not
     * quarantined. An Incus host carries two of these -- the TLS transport it is driven
     * over and, optionally, the ssh admin lane kernel-truth verification reads through --
     * and each answers for itself.
     *
     * @throws Violations {@code host_key_unverified} or {@code host_quarantined}
     */
    public static void requireTrustedSlot(@NonNull Row server, @NonNull HostTrustSlot slot) {
        if (!slot.isConfirmed(server)) {
            throw Violations.ofForm(PlacementRefusal.KEY_UNVERIFIED.text()
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
        }
        // A confirmed pin the machine has since CONTRADICTED is not a verified identity.
        // The ssh client would refuse the connection anyway; refusing here means the
        // refusal is ours, named, and arrives before any work is spent on it.
        if (HostPins.isQuarantined(server, slot)) {
            throw Violations.ofForm(PlacementRefusal.QUARANTINED.text()
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
        }
    }

    /**
     * The gate a BACKUP DESTINATION passes: a host whose identity is pinned, confirmed
     * out of band and not quarantined -- and nothing else.
     *
     * AIDEV-NOTE: THE storage-host-versus-compute-host decision, and it needs no new
     * vocabulary because the host record already carries two INDEPENDENT axes. TRUST
     * (pin + operator confirmation + quarantine) answers "is this the machine we think
     * it is"; ADMISSION (preflight verdict + admit/cordon + posture) answers "may
     * tenant workloads land here". A backup destination is a question of trust only, so
     * a storage-only host never needs a container runtime, a passing compute preflight
     * or an admit -- it stays {@code blocked} forever and placement keeps skipping it
     * for exactly that reason. Adding a third {@code purpose}/role column would create a
     * SECOND authority over "may workloads land here" next to admission, which is the
     * very duplication this whole seam was rewritten to remove.
     *
     * AIDEV-NOTE: an SSH-LANE host specifically, and it is the ssh SLOT that is checked,
     * never the host's primary transport. Until M074 that read {@code MODE_SSH &&
     * !isIncus}, because {@code host_key} was overloaded by runtime and handing an Incus
     * certificate PEM to the known_hosts writer would materialise a line ssh can never
     * match -- a pin that silently verifies nothing. The columns are split now, so the
     * question is simply whether this host declares a shell we have pinned trust on; an
     * Incus host that also carries an admin lane is a legitimate destination.
     *
     * @throws Violations {@code host_not_ssh}, {@code host_key_unverified} or
     *         {@code host_quarantined}
     */
    public static void requireBackupDestination(@NonNull Row server) {
        if (!HostModel.hasSshLane(server)) {
            // The local daemon has no wire identity to pin at all: a directory on the
            // controller is the FILESYSTEM kind, which says out loud that it shares the
            // controller's failure domain instead of pretending to be off-host.
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_not_ssh")
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
        }
        requireTrustedSlot(server, HostTrustSlot.SSH);
    }

    /**
     * The admit transition's own gate: only a host whose LAST preflight passed -- and
     * whose identity an operator confirmed -- may be admitted, so admission can never
     * outrun verification.
     *
     * @throws Violations {@code host_key_unverified}, {@code host_kernel_lane_missing},
     *         {@code host_kernel_lane_unproven}, {@code host_preflight_check_now_required}
     *         or {@code admit_needs_preflight}
     */
    public static void requireAdmittable(@NonNull Row server) {
        requireVerifiedIdentity(server);
        // BEFORE the stored verdict: a failing kernel-lane check already sinks
        // preflight_ok, and "run preflight first" is the wrong thing to tell an operator
        // whose preflight ran and named this exact reason.
        requireKernelTruth(server);
        // Same reasoning one step further: the stored preflight_ok column answers the
        // posture that was in force when the probe ran, so it is re-derived against the
        // CURRENT one before it is trusted. Naming the check beats "run preflight first"
        // for an operator whose preflight ran and passed under the old posture.
        requirePreflightVerdictForPosture(server);
        if (!Boolean.TRUE.equals(server.get(HostModel.PREFLIGHT_OK))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("admit_needs_preflight")
                .withArg("name", String.valueOf((Object) server.get(HostModel.NAME))));
        }
    }

    /**
     * Preflight, then, on a host waiting for admission whose required checks all pass, admission: one operator
     * verb where there used to be two buttons offered in the wrong order. An admitted or cordoned host is only
     * re-checked; uncordoning stays its own decision.
     *
     * AIDEV-NOTE: the panel's Check and admit and the installer's offline --check-local-host both run THIS, so a
     * fresh install's local host is admitted by the same verdict an operator's click gives. The caller runs it
     * outside a transaction (CmsCommands.EXTERNAL; the offline lane has none), so the refusal below keeps the
     * report preflight stored: the host page's Must pass section shows exactly what failed.
     *
     * @return what was done, in words
     * @throws Violations {@code host_check_failed} naming the failed required checks, or admission's own refusal
     */
    public static @NonNull Microcopy checkAndAdmit(@NonNull Row row) {
        String name = row.get(HostModel.NAME);
        HostPreflight.Report report = HostPreflight.runAndStore(name);
        List<Microcopy> failed = report.checks().stream()
            .filter(check -> check.required() && check.failed())
            .map(check -> HostPreflight.checkLabel(check.name()))
            .toList();
        if (!awaitsAdmission(row)) {
            return failed.isEmpty() ? HohenheimMicrocopy.SERVER.of("host_checked").withArg("name", name)
                : HohenheimMicrocopy.SERVER.of("host_checked_failing").withArg("name", name).withArg("checks", failed);
        }
        if (!failed.isEmpty() || !report.passed()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_check_failed").withArg("name", name)
                .withArg("checks", failed.isEmpty() ? List.of(Microcopy.literal("-")) : failed));
        }
        // Admission reads what preflight just stored, never the subject loaded before it ran.
        return admit(Models.get(HostModel.class).findById(row.get(HostModel.ID)));
    }

    /**
     * The admit step of {@link #checkAndAdmit}, on the record its passing preflight stored: admission, then the
     * storage areas its helper keeps folders on registered ({@link StorageAreas#adoptAtAdmission}), the one moment a
     * server adopts them.
     *
     * @return what was done, in words
     * @throws Violations admission's own refusal ({@link #requireAdmittable})
     */
    public static @NonNull Microcopy admit(@NonNull Row stored) {
        requireAdmittable(stored);
        setAdmission(stored, HostModel.ADMISSION_ADMITTED, HohenheimActivityAction.ADMISSION_ADMITTED);
        StorageAreas.adoptAtAdmission(stored);
        return HohenheimMicrocopy.SERVER.of("host_checked_admitted").withArg("name", stored.get(HostModel.NAME));
    }

    /** @return whether the host is neither admitted nor cordoned: checking it may admit it */
    public static boolean awaitsAdmission(@NonNull Row row) {
        return !HostModel.ADMISSION_ADMITTED.equals(row.get(HostModel.ADMISSION))
            && !HostModel.ADMISSION_CORDONED.equals(row.get(HostModel.ADMISSION));
    }

    /** Writes the admission with the typed act that changed it: a security audit fact the column alone lacks. */
    public static void setAdmission(@NonNull Row row, @NonNull String admission,
                                    @NonNull HohenheimActivityAction act) {
        row.set(HostModel.ADMISSION, admission);
        Models.get(HostModel.class).save(row, Change.fact(act));
    }

    /**
     * The AFFORDANCE twin of {@link #requireInstancePlacement}: the same question, asked
     * without throwing, so a page can STATE why a deploy will be refused instead of leaving
     * the operator to discover it by clicking.
     *
     * AIDEV-NOTE: this CALLS the gate, it is not a copy of it -- a refusal added to
     * requireInstancePlacement therefore reaches every explaining surface for free, and this
     * method must never grow a branch of its own. Same rule as
     * InstancePlacement.acceptsTenantWorkload, which is now one of its callers.
     *
     * @return the first refusal's message, or null when placement is allowed
     */
    public static @Nullable Microcopy instancePlacementRefusal(int serverId,
                                                               @NonNull WorkloadIsolation isolation,
                                                               @Nullable String ownerBucket) {
        return refusalOf(() -> requireInstancePlacement(serverId, isolation, ownerBucket), serverId);
    }

    /**
     * {@link #instancePlacementRefusal(int, WorkloadIsolation, String)} of a host whose row is already read: what a
     * list of hosts asks of each one without reading it again.
     *
     * @param residents every workload on the host, as {@link #residentsOn} reads them; asked only of a dedicated host
     */
    public static @Nullable Microcopy instancePlacementRefusal(@NonNull Row server,
                                                               @NonNull WorkloadIsolation isolation,
                                                               @Nullable String ownerBucket,
                                                               @NonNull Supplier<List<Row>> residents) {
        int serverId = server.get(HostModel.ID);
        return refusalOf(() -> refusedInTenantWords(() -> placementChecks(server, serverId, isolation, ownerBucket,
            residents)), serverId);
    }

    /** @return the first refusal's message of the gate {@code gate} runs, or null when it passes */
    private static @Nullable Microcopy refusalOf(@NonNull Runnable gate, int serverId) {
        try {
            gate.run();
            return null;
        } catch (Violations refused) {
            List<Violation> all = refused.all();
            return all.isEmpty()
                ? PlacementRefusal.NOT_ADMITTED.text().withArg("name", String.valueOf(serverId))
                : all.get(0).message();
        }
    }

}
