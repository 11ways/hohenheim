package be.elevenways.hohenheim.server.auth;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalKind;
import be.elevenways.zenit.common.security.ZenitPrincipalKind;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import static be.elevenways.hohenheim.HohenheimCapabilities.DESTROY;

/**
 * The service-side operation gates of the instance and managed-database tiers, with their
 * uniform refusals; reached through {@link HohenheimAccess}.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
final class OperationGates {

    private OperationGates() {
    }

    /**
     * THE operation-funnel gate for a capability-sensitive instance act (power, snapshot,
     * backup): a TENANT-ORIGINATED call must hold the capability, while operator and
     * DECLARED system work (background tasks, schedule chains re-authorized per step, seeds)
     * passes untouched. It sits on the SERVICE, not on a resource or a handler, for the reason
     * {@link TenantWrites} spells out: the HTML row action, the automation API and any
     * future caller all reach the service, and a second copy per surface is how the API
     * ends up a wider door than the UI.
     *
     * AIDEV-NOTE: the refusal is the SAME text for every capability and never says which
     * one is missing -- naming it would turn a refusal into a capability oracle. It is
     * also the same refusal a caller gets for an instance they cannot see at all, which
     * is what the API's uniform 404 is built on.
     *
     * AIDEV-NOTE: the gate FAILS CLOSED. Only a DECLARED system identity passes untouched
     * (boot, tasks, record schedules, offline commands and whatever they schedule carry
     * zenit's {@code ExecutionIdentity} through every JobRunner hop); work with NO identity
     * reads as tenant-originated with a null {@link TenantWrites#acting()} and is refused. A
     * request's continuation runs as that request's caller, so it is judged exactly as the
     * request would be. This replaced the 2026-08-10 default-allow that read "no conduit"
     * as system work.
     *
     * @throws Violations {@code instance_not_permitted}
     */
    static void requireOperationCapability(int instanceId, @NonNull String capability) {
        if (!TenantWrites.isTenantOriginated()) {
            return;
        }
        AccessContext ctx = TenantWrites.acting();
        // A person acts (an account, or one the master speaks for: AccessContext.actsAsPerson); the walk then decides.
        if (ctx == null || !ctx.actsAsPerson()
                || !HohenheimAccess.hasInstanceCapability(ctx, instanceId, capability)) {
            throw Violations.ofForm(instanceNotPermitted());
        }
    }

    /**
     * THE destroy decision, in the shape a RENDER asks it: why this instance's delete is
     * offered yet certain to be refused, or null when it can run.
     *
     * AIDEV-NOTE: this and {@link #requireDestroyPermitted} are the two faces of ONE
     * decision -- same capability, same text -- because the panel used to answer the
     * delete affordance with {@code deletableBy} while the only real gate sat inside
     * {@code InstanceService.destroy}: a view-only delegate was shown a live Delete that
     * could only 422. The FACT is asked over the walk each lane demands (see the note on
     * {@link HohenheimAccess#hasInstanceCapability(AccessContext, int, String)}), which is
     * the one thing the two spellings differ on.
     */
    static @Nullable Microcopy destroyUnavailableReason(@NonNull AccessContext ctx, int instanceId) {
        return destroyRefusal(ctx, instanceId, true);
    }

    /**
     * THE destroy gate, in the shape a WRITE asks it: the same refusal
     * {@link #destroyUnavailableReason} renders the dead Delete with, thrown.
     *
     * @throws Violations {@code instance_not_permitted}
     */
    static void requireDestroyPermitted(int instanceId) {
        if (!TenantWrites.isTenantOriginated()) {
            return;
        }
        AccessContext ctx = TenantWrites.acting();
        if (ctx == null) {
            throw Violations.ofForm(instanceNotPermitted());
        }
        Microcopy refusal = destroyRefusal(ctx, instanceId, false);
        if (refusal != null) {
            throw Violations.ofForm(refusal);
        }
    }

    /**
     * @param memoized the render lane's request memo ({@link CapabilityScopes#reachesRecord});
     *                 false is the fresh walk every write gate keeps
     */
    private static @Nullable Microcopy destroyRefusal(@NonNull AccessContext ctx, int instanceId,
                                                      boolean memoized) {
        // System work passes, as the write gate passes it (requireDestroyPermitted): a holder judging what each thing
        // offers the master it tells. A person the master speaks for holds what the master's word says, as an account.
        PrincipalKind kind = ctx.principal().kind();
        if (kind == ZenitPrincipalKind.SYSTEM) {
            return null;
        }
        if (!ctx.actsAsPerson()) {
            return instanceNotPermitted();
        }
        boolean holds = memoized
            ? CapabilityScopes.reachesRecord(ctx, InstanceModel.MODEL_ID, instanceId, DESTROY)
            : HohenheimAccess.hasInstanceCapability(ctx, instanceId, DESTROY);
        return holds ? null : instanceNotPermitted();
    }

    /**
     * The instance tier's uniform refusal, which deliberately never names the capability
     * that is missing -- rendered as a dead affordance's reason exactly as it is answered
     * to a POST, so neither surface is a capability oracle the other is not.
     */
    private static @NonNull Microcopy instanceNotPermitted() {
        return HohenheimMicrocopy.VIOLATIONS.of("instance_not_permitted");
    }

    /**
     * THE operator gate of an instance-tier act no delegation reaches (install-media
     * attach, template capture): a tenant-originated caller must hold the ADMIN
     * permission, and the refusal is the tier's uniform one -- naming "operators only"
     * would tell a delegate the act exists specifically above them. System work (the
     * {@link #requireOperationCapability} contract) passes untouched; work with no
     * identity is refused.
     *
     * @throws Violations {@code instance_not_permitted}
     */
    static void requireOperatorOperation() {
        if (!TenantWrites.isTenantOriginated()) {
            return;
        }
        AccessContext ctx = TenantWrites.acting();
        if (ctx == null || !ctx.actsAsPerson() || !HohenheimAccess.isAdmin(ctx)) {
            throw Violations.ofForm(instanceNotPermitted());
        }
    }

    /**
     * THE service gate of a site's own files: a tenant-originated caller must manage the site, while operator and
     * declared system work passes, as {@link #requireOperationCapability} does for an app.
     *
     * @throws Violations {@code site_files_not_permitted}, the same for a site the caller cannot see
     */
    static void requireSiteManage(int siteId) {
        if (!TenantWrites.isTenantOriginated()) {
            return;
        }
        AccessContext ctx = TenantWrites.acting();
        if (ctx == null || !ctx.actsAsPerson() || !HohenheimAccess.canManageSite(ctx, siteId)) {
            throw Violations.ofForm(HohenheimRefusalReason.SITE_FILES_NOT_PERMITTED.message());
        }
    }

    /**
     * THE service gate of a shared folder's files: a tenant-originated caller must hold the capability on the folder
     * (its grant, or the server's management), while operator and declared system work passes, as
     * {@link #requireSiteManage} does for a site.
     *
     * @throws Violations {@code folder_files_not_permitted}, the same for a folder the caller cannot see
     */
    static void requireFolderCapability(int folderId, @NonNull String capability) {
        if (!TenantWrites.isTenantOriginated()) {
            return;
        }
        AccessContext ctx = TenantWrites.acting();
        if (ctx == null || !ctx.actsAsPerson() || !HohenheimAccess.hasFolderCapability(ctx, folderId, capability)) {
            throw Violations.ofForm(HohenheimRefusalReason.FOLDER_FILES_NOT_PERMITTED.message());
        }
    }

    /**
     * THE operation-funnel gate for a capability-sensitive managed-database act (backup,
     * destroy). It sits on the SERVICE for the reason {@link #requireOperationCapability}
     * spells out one tier over: the row action, the download endpoint and any later caller
     * all reach the service, and a second copy per surface is how one of them ends up a
     * wider door than the others. Operator and system work (the nightly backup task, the
     * reconciler, seeds) passes untouched.
     *
     * AIDEV-NOTE: the refusal is {@link HohenheimViolations#databaseNotPermitted}, the uniform answer that never tells
     * a denied database from one the caller cannot see; never a capability-naming refusal here.
     *
     * @throws Violations {@link HohenheimViolations#databaseNotPermitted}
     */
    static void requireDatabaseCapability(int databaseId, @NonNull String capability) {
        if (!TenantWrites.isTenantOriginated()) {
            return;
        }
        AccessContext ctx = TenantWrites.acting();
        if (ctx == null || !ctx.actsAsPerson()
                || !HohenheimAccess.hasDatabaseCapability(ctx, databaseId, capability)) {
            throw HohenheimViolations.databaseNotPermitted();
        }
    }
}
