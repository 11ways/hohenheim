package be.elevenways.hohenheim.server.auth;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.StackFileModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.hohenheim.server.cms.HohenheimPanel;
import be.elevenways.hohenheim.server.cms.ManagePanel;
import be.elevenways.hohenheim.server.cms.PersonReachFacts;
import be.elevenways.hohenheim.server.cms.SiteGuards;
import be.elevenways.hohenheim.server.cms.TrafficTvLinkLevel;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.zenit.auth.server.GrantableModel;
import be.elevenways.zenit.auth.server.GroupRights;
import be.elevenways.zenit.auth.server.RecordCompanion;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.auth.server.SharingOperations;
import be.elevenways.zenit.auth.server.cms.PersonReachLines;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.KnownCapabilities;
import be.elevenways.zenit.common.security.KnownCapability;
import be.elevenways.zenit.common.security.RecordCapabilityRules;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static be.elevenways.hohenheim.HohenheimCapabilities.BACKUPS;
import static be.elevenways.hohenheim.HohenheimCapabilities.CONFIG;
import static be.elevenways.hohenheim.HohenheimCapabilities.CONSOLE;
import static be.elevenways.hohenheim.HohenheimCapabilities.CREDENTIALS;
import static be.elevenways.hohenheim.HohenheimCapabilities.DESTROY;
import static be.elevenways.hohenheim.HohenheimCapabilities.DYNDNS;
import static be.elevenways.hohenheim.HohenheimCapabilities.EDIT;
import static be.elevenways.hohenheim.HohenheimCapabilities.EXEC;
import static be.elevenways.hohenheim.HohenheimCapabilities.FILES_READ;
import static be.elevenways.hohenheim.HohenheimCapabilities.FILES_WRITE;
import static be.elevenways.hohenheim.HohenheimCapabilities.IMAGE_ANY;
import static be.elevenways.hohenheim.HohenheimCapabilities.MADE;
import static be.elevenways.hohenheim.HohenheimCapabilities.MANAGE;
import static be.elevenways.hohenheim.HohenheimCapabilities.POWER;
import static be.elevenways.hohenheim.HohenheimCapabilities.SHARE;
import static be.elevenways.hohenheim.HohenheimCapabilities.SHELL;
import static be.elevenways.hohenheim.server.auth.HohenheimAccess.SITES_MANAGE_ALL;
import static be.elevenways.hohenheim.HohenheimCapabilities.SNAPSHOTS;
import static be.elevenways.hohenheim.HohenheimCapabilities.VIEW;
import static be.elevenways.hohenheim.HohenheimCapabilities.USE;

/**
 * The boot-time declaration of which models hold record grants, their capability vocabularies and
 * the walk's composition rules; reached through {@link HohenheimAccess#declareGrantableModels}.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
final class HohenheimGrantPolicy {

    /** The declarations are registry adds, which refuse a second add of a held id: one process declares once. */
    private static final AtomicBoolean DECLARED = new AtomicBoolean();

    private HohenheimGrantPolicy() {
    }

    /**
     * The boot-time half of this policy: every model here that holds record grants (sites,
     * DNS records, instances, managed databases, git providers, access lists and
     * certificates) is declared grantable, because zenit-auth refuses a grant on an
     * undeclared model and the declaration is also what keeps the grant-cleanup hooks off
     * every other model's deletes. Each model's capability VOCABULARY (e.g. site manage is
     * delegable, so a holder may mint the {@code cap:hohenheim:site#manage} API-key scope)
     * and the walk's composition RULES land here too, so the enforcement path and the
     * delegation path can never see different policies. A repeat (a second host main in one JVM) is a no-op.
     */
    static void declareGrantableModels() {
        if (!DECLARED.compareAndSet(false, true)) {
            return;
        }
        // AIDEV-NOTE: a trashed site must NOT count as alive, or its grants survive the
        // orphan sweep and come straight back the moment the site is restored, handing an
        // operator authority the delete had already withdrawn (and a new grant could be
        // planted on a trashed site). Sites used to soft-delete by hand, which needed a
        // liveWhen(deleted_at == null) predicate here; they now carry SoftDeleteBehaviour,
        // whose find hook hides a trashed row from the presence-only default both the
        // grant path and the sweep read -- so the default IS the liveness rule. Instances
        // (below) follow the same reasoning.
        // A person given a site usually needs the access lists guarding it too: the invite offers them, each its own
        // grant of manage on its own list (never site manage, decision 2026-10-15).
        RecordGrants.declareGrantable(GrantableModel.of(SiteModel.MODEL_ID).accompaniedBy(
            HohenheimMicrocopy.ACCESS_LIST.of("companions_site"),
            id -> guardingLists(SiteGuards.accessListsOfSite((Integer) id))));
        KnownCapabilities.register(SiteModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_site_description"))
                .elevated()
                .asDelegable(),
            // Reading the site's addresses: implied by manage, and carried from the app the site serves below.
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_site_description"))
                .impliedBy(MANAGE));
        // AIDEV-NOTE: the site row IS the link row tying it to the one app it serves (sites.instance_id), so the
        // many-parent hop is declared over the site model itself: whoever may VIEW the app may VIEW the site, and
        // nothing else flows. A single-parent derivedFrom would carry the instance's WHOLE vocabulary, handing site
        // manage to every app manager (decision 2026-10-15: reading an app's addresses, never editing them).
        RecordCapabilityRules.declare(SiteModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                // Every-site authority without the admin permission; see SITES_MANAGE_ALL for
                // why this line belongs on THIS model and on no other one here.
                .typeLevel(SITES_MANAGE_ALL)
                .derivedFromAny(SiteModel.MODEL_ID, SiteModel.ID, SiteModel.INSTANCE_ID, InstanceModel.MODEL_ID,
                    VIEW));

        // Addresses: still NO grant surface of their own (never declared grantable), so their one capability is
        // VIEW, held through the parent site and nothing else. It is the model's VISIBILITY capability: the /manage
        // Addresses list (TenantScopes.DOMAINS), an operation's concealment and the activity feed read it, while
        // every write still asks manage on the site (SiteParts.childAuthority, TenantWrites).
        KnownCapabilities.register(SiteDomainModel.MODEL_ID,
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description")));
        RecordCapabilityRules.declare(SiteDomainModel.MODEL_ID,
            RecordCapabilityRules.create().visibility(VIEW)
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .derivedFrom(SiteModel.MODEL_ID, SiteDomainModel.SITE_ID));

        // An app's variables: no grant surface of their own either, so their one capability is VIEW, held through the
        // app they belong to, exactly as an address holds it through its site. It is the model's VISIBILITY: whoever
        // may view the app reads its variables (secrets only as set), as the app's Provisioning tab and its variable
        // list (TenantScopes.INSTANCE_VARIABLES) always showed them; every write still asks config on the app.
        KnownCapabilities.register(InstanceVariableModel.MODEL_ID,
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description")));
        RecordCapabilityRules.declare(InstanceVariableModel.MODEL_ID,
            RecordCapabilityRules.create().visibility(VIEW)
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .derivedFrom(InstanceModel.MODEL_ID, InstanceVariableModel.INSTANCE_ID));

        // An app's config files, likewise: whoever may view the app reads which files it is given (their path and
        // mode; the content is encrypted and never projected); every write asks the file resource's own gates.
        KnownCapabilities.register(InstanceFileModel.MODEL_ID,
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description")));
        RecordCapabilityRules.declare(InstanceFileModel.MODEL_ID,
            RecordCapabilityRules.create().visibility(VIEW)
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .derivedFrom(InstanceModel.MODEL_ID, InstanceFileModel.INSTANCE_ID));

        // A template's and a stack service's config files: read by the administrator alone, as their tabs are; the
        // declared read lets an assistant list them by their owner's code (list kind=template_config_file of=TP3).
        for (Identifier files : List.of(InstanceTemplateFileModel.MODEL_ID, StackFileModel.MODEL_ID)) {
            KnownCapabilities.register(files,
                KnownCapability.of(VIEW)
                    .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                    .describe(HohenheimMicrocopy.CAPABILITY.of("view_description")));
            RecordCapabilityRules.declare(files, RecordCapabilityRules.create().visibility(VIEW)
                .admin(HohenheimPanel.ACCESS));
        }

        // The past outages of a watched thing or an address: read by the administrator alone, as the checks are; the
        // declared read lets an assistant list them by what they are about (list kind=outage of=W12, OutsideReads).
        KnownCapabilities.register(SiteOutageModel.MODEL_ID,
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description")));
        RecordCapabilityRules.declare(SiteOutageModel.MODEL_ID, RecordCapabilityRules.create().visibility(VIEW)
            .admin(HohenheimPanel.ACCESS));

        // AIDEV-NOTE: DnsPeerModel and DnsZonePeerModel declare NO vocabulary and are NOT grantable, by decision; a
        // zone holds one right alone, "Manage subdomains" (Jelle, 2026-12-30), which is about the names under it and
        // opens nothing of the row itself: that is the DNSSEC/TSIG trust root (dnssec_private_key, tsig_secret,
        // api_key) and SOA policy whose blast radius is the whole zone going dark, and creating one ASSERTS a
        // delegation from the parent that hohenheim cannot verify. The tenant-facing DNS surface is
        // ManageDnsRecordParts, scoped by hostname authority, per-record grants and SubdomainAuthority.
        // AIDEV-NOTE: asOwnerImplied() on these two is DECLARED but INERT today -- the walk's
        // owner row only runs when the model's rules name an ownerField, and dns_records has
        // no owning-principal column. It is written down anyway because the decision is that
        // ownership WOULD imply them; the day a column lands, ownedBy() is the only edit.
        // CertificateModel's owner row is live (requested_by_user_id with requested_by_kind).
        RecordGrants.declareGrantable(GrantableModel.of(DnsRecordModel.MODEL_ID));
        KnownCapabilities.register(DnsRecordModel.MODEL_ID,
            // A holder who may EDIT a record may READ it: every VIEW-asking scope (pickers, the /manage list, the
            // delete offer's subject read) then includes edit-grant holders, never a per-scope union.
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description"))
                .impliedBy(EDIT)
                .asDelegable()
                .asOwnerImplied(),
            KnownCapability.of(EDIT)
                .label(HohenheimMicrocopy.CAPABILITY.of("edit"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("edit_record_description"))
                .elevated()
                .asDelegable()
                .asOwnerImplied(),
            // NOT delegable: the minted token is a bearer credential that SURVIVES grant
            // revocation, so re-delegation would launder a permanent capability out of a
            // revocable one. NS/CAA/MX/DS/DNSKEY authoring, managed_by mutation and zone_id
            // reassignment are deliberately not capabilities AT ALL -- each is a
            // zone-compromise primitive, refused in the write pipeline (TenantWrites) for
            // every writer rather than offered as something an operator could grant.
            KnownCapability.of(DYNDNS)
                .label(HohenheimMicrocopy.CAPABILITY.of("dyndns"))
                .elevated(),
            KnownCapability.of(MADE)
                .label(HohenheimMicrocopy.CAPABILITY.of("made_record"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("made_record_description"))
                .elevated()
                .asDelegable());
        RecordCapabilityRules.declare(DnsRecordModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS));
        // A domain (a hosted zone): "Manage subdomains" is all a person who is no administrator is ever given on one,
        // and what it gives is SubdomainAuthority's to say. A project that holds a domain holds this right on it.
        // SHARE is declared so nobody below the administrator hands a domain on.
        RecordGrants.declareGrantable(GrantableModel.of(DnsZoneModel.MODEL_ID));
        KnownCapabilities.register(DnsZoneModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage_subdomains"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_subdomains_description"))
                .elevated()
                .asDelegable(),
            KnownCapability.of(SHARE)
                .label(HohenheimMicrocopy.CAPABILITY.of("share_domain"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("share_domain_description"))
                .admin());
        RecordCapabilityRules.declare(DnsZoneModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .sharedBy(SHARE));

        // Instances: registering the vocabulary in the SAME commit as the model is
        // load-bearing -- without one, sameOwner on instances compares two EMPTY subject
        // sets and answers "same owner" for every pair: a tenancy check that cannot fail.
        //
        // AIDEV-NOTE: the UMBRELLA DECISION. "manage"
        // is KEPT and stays THE ownership marker (manageSubjectsOf/sameOwner, the quota
        // bucket, the released-claim ledger, project adoption all read it), and the narrow
        // verbs are declared as capabilities manage IMPLIES -- the framework's new
        // KnownCapability.impliedBy row in the precedence walk. The alternative, replacing
        // manage with a set of narrow rows, was rejected: ownership identity would have had
        // to move to a second spelling, and the local dev database already holds applied
        // grant rows that a rewrite would have to migrate.
        //
        // Because implication is exactly the set of verbs that rode manage BEFORE this
        // change, no grant row's effective authority moves and there is therefore NO
        // migration: an existing manage holder keeps precisely view/console/power/config/
        // destroy and, as before, does NOT get files.*/snapshots/backups/image_any/exec.
        // Widening manage to imply those would be a silent privilege grant to every
        // already-stored row, which is why the umbrella deliberately stops where it does.
        //
        // exec is listed as implied by nothing: "manage does not imply exec" (InstanceCapabilitySplitTest).
        RecordGrants.declareGrantable(GrantableModel.of(InstanceModel.MODEL_ID).accompaniedBy(
            HohenheimMicrocopy.ACCESS_LIST.of("companions_app"),
            id -> guardingLists(SiteGuards.accessListsOfApp((Integer) id))));
        KnownCapabilities.register(InstanceModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_instance_description"))
                .elevated()
                .asDelegable(),
            // Seeing the record is implied by every verb that operates on it: an operator
            // handing out "console" must not have to remember to hand out "view" too, or
            // the delegate gets a 404 on the page carrying the console.
            //
            // AIDEV-NOTE: files.read, snapshots and backups were MISSING from this list
            // until 2026-08-11, and the docblock above states exactly why that was wrong:
            // each of the three is surfaced by ONE tab on the instance record page, so a
            // delegate granted only that capability was 403'd off the record and could
            // never reach the tab the grant exists for. The grant did strictly less than
            // it claimed and nothing reported it -- InstanceFilesTabGateTest caught it
            // while proving the files tab's own gate.
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description"))
                .asDelegable()
                .impliedBy(MANAGE, CONSOLE, POWER, CONFIG, DESTROY,
                    FILES_READ, SNAPSHOTS, BACKUPS, SHELL, EXEC),
            KnownCapability.of(CONSOLE)
                .label(HohenheimMicrocopy.CAPABILITY.of("console"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("console_instance_description"))
                .asDelegable()
                .impliedBy(MANAGE),
            KnownCapability.of(POWER)
                .label(HohenheimMicrocopy.CAPABILITY.of("power"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("power_instance_description"))
                .asDelegable()
                .impliedBy(MANAGE),
            KnownCapability.of(CONFIG)
                .label(HohenheimMicrocopy.CAPABILITY.of("config"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("config_instance_description"))
                .elevated()
                .asDelegable()
                .impliedBy(MANAGE),
            KnownCapability.of(DESTROY)
                .label(HohenheimMicrocopy.CAPABILITY.of("destroy"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("destroy_instance_description"))
                .elevated()
                .asDelegable()
                .impliedBy(MANAGE),
            // AIDEV-NOTE: given on its own, off by default, by the administrator or by who holds it AND manages the app
            // (Jelle, 2026-12-31): who only holds it runs commands and passes it to nobody. It reads every secret the
            // app holds, so MANAGE never implies it (a stored manage grant would have gained it). It was ADMIN until
            // 2026-12-31, which no project and no assistant's key could carry, so running one command took the
            // administrator's role over every server.
            KnownCapability.of(EXEC)
                .label(HohenheimMicrocopy.CAPABILITY.of("exec"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("exec_instance_description"))
                .elevated()
                .asDelegable()
                .handedOnBy(MANAGE),
            // The snapshot/backup actions now exist (InstanceSnapshots /
            // InstanceBackups behind the admin resources), so their capabilities
            // register now that an action wires them. Elevated -- a snapshot
            // restore destroys data and a backup export carries secret variables.
            KnownCapability.of(SNAPSHOTS)
                .label(HohenheimMicrocopy.CAPABILITY.of("snapshots"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("snapshots_instance_description"))
                .elevated()
                .asDelegable(),
            KnownCapability.of(BACKUPS)
                .label(HohenheimMicrocopy.CAPABILITY.of("backups"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("backups_instance_description"))
                .elevated()
                .asDelegable(),
            // The image gate exists (InstanceImagePolicy on the write funnel),
            // so the capability registers WITH its enforcement per the no-unwired rule.
            // The grant matrix this declaration attaches is the instances access page
            // that manage/snapshots/backups already surface.
            KnownCapability.of(IMAGE_ANY)
                .label(HohenheimMicrocopy.CAPABILITY.of("image_any"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("image_any_instance_description"))
                .elevated(),
            // The file manager exists (InstanceFiles behind the Files tab and the
            // /api/v1 file lane), so its two capabilities register WITH their enforcement
            // per the no-unwired rule. They ride the SAME grant matrix manage/snapshots/
            // backups already surface, so declaring them adds two columns to a page that is
            // already reachable and designed -- not a new unreachable surface.
            //
            // AIDEV-NOTE: files.read is ORDINARY, alongside view/console/power (four of
            // them; KnownCapability defaults to ORDINARY, so an absent .elevated()/.admin()
            // IS the declaration -- corrected 2026-08-08, this note used to claim read was
            // the only one). What is specific to read: it is NOT owner-implied and NOT
            // implied by write. InstanceFiles asks for exactly one of the two on every
            // call, so an operator can hand out a read-only file browser.
            KnownCapability.of(FILES_READ)
                .label(HohenheimMicrocopy.CAPABILITY.of("files_read"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("files_read_instance_description"))
                .asDelegable(),
            KnownCapability.of(FILES_WRITE)
                .label(HohenheimMicrocopy.CAPABILITY.of("files_write"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("files_write_instance_description"))
                .elevated()
                .asDelegable(),
            // The interactive shell lands WITH its enforcing surface (InstanceShell behind
            // the Shell tab and the instance-shell WebSocket), per the no-unwired rule. It
            // rides the same subjects x capabilities matrix the verbs above already
            // surface, and it implies VIEW so a shell delegate is not 404'd off the record
            // carrying the tab -- the defect files.read/snapshots/backups shipped with.
            KnownCapability.of(SHELL)
                .label(HohenheimMicrocopy.CAPABILITY.of("shell"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("shell_instance_description"))
                .elevated()
                .asDelegable());
        // An operator's SFTP credential reaches every app's files through FILES_ALL, narrowed to the two file verbs, or
        // through FILES_READ_ALL, narrowed to reading, for a credential minted to read.
        RecordCapabilityRules.declare(InstanceModel.MODEL_ID,
            RecordCapabilityRules.create().visibility(VIEW)
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .typeLevelFor(HohenheimAccess.FILES_ALL, FILES_READ, FILES_WRITE)
                .typeLevelFor(HohenheimAccess.FILES_READ_ALL, FILES_READ));
        // A share of manage makes its holder an owner of the app, and on a server taking no apps of others refuses
        // the app's next deploy there: its giver is told so beside the choice, in the answer and in share_read.
        SharingOperations.giftToldBy(InstanceModel.MODEL_ID, HohenheimGrantPolicy.class, RecordOwners::giftsOfApp);

        // Preview deployments: no vocabulary and not grantable. A preview is a projection of its application, so
        // its authority is the application's (TenantScopes.PREVIEWS lists exactly these): manage on the preview is
        // manage on the instance it previews, the one hop the expire_preview operation's gate asks.
        RecordCapabilityRules.declare(PreviewDeploymentModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .derivedFrom(InstanceModel.MODEL_ID, PreviewDeploymentModel.APPLICATION_ID));

        // Managed databases: the tenant-allocation tier. MANAGE stays THE
        // ownership identity for exactly the reason it does on instances -- there is no
        // owner column on managed_databases, and manageSubjectsOf/sameOwner, the instance
        // quota bucket the engine is charged to (InstanceQuota.creationOwnerPackOf reads the
        // OWNING DATABASE's manage grants) and creationOwnerSubjects all read it. The
        // narrow verbs are what manage IMPLIES, exactly the instance-tier template.
        //
        // AIDEV-NOTE: this vocabulary is deliberately SHORTER than the operations the
        // tier has, because a verb lands WITH its enforcing surface and never ahead of
        // it -- declaring one attaches a subjects x capabilities grant matrix, so a
        // declared-but-unenforced verb ships an operator-editable delegation surface over
        // something nothing checks. The refusals, each with its reason:
        //
        // - restore: DatabaseService.restoreFromFile runs an UPLOADED dump as the engine
        //   superuser, and the only page that offers it (DatabaseRestorePage) also renders
        //   the plaintext credentials. Neither the arbitrary-SQL lane nor a credential-free
        //   variant of that page is built here, so there is nothing to enforce a `restore`
        //   grant ON. It stays operator-only and is the first candidate when a delegated
        //   restore surface is actually designed.
        // - config: the /manage twin (DatabaseParts#manage) offers no update -- the record
        //   describes a provisioned container and only the OPERATOR resizes it, so no
        //   delegated edit operation exists for the verb to gate.
        // - power: the engine is a generatedOnly() DatabaseContainerKind instance, and
        //   InstanceParts.manage() excludes generated rows, so no tenant path reaches a
        //   start/stop of it at all. A database is allocated and destroyed, not powered.
        // - exec: NEVER. Backup and restore are IMPLEMENTED by exec'ing into the engine
        //   container; offering the verb would be offering a superuser shell on the host.
        RecordGrants.declareGrantable(GrantableModel.of(DatabaseModel.MODEL_ID));
        KnownCapabilities.register(DatabaseModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_database_description"))
                .elevated()
                .asDelegable(),
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_description"))
                .asDelegable()
                .impliedBy(MANAGE, CREDENTIALS, BACKUPS, DESTROY),
            KnownCapability.of(CREDENTIALS)
                .label(HohenheimMicrocopy.CAPABILITY.of("credentials"))
                .elevated()
                .asDelegable()
                .impliedBy(MANAGE),
            // AIDEV-NOTE: backups IS implied by manage here while it is NOT on instances,
            // and the difference is deliberate rather than an oversight. On instances the
            // umbrella had to stop where it did because widening it would have silently
            // handed the capability to every ALREADY-STORED manage grant. This model has
            // no stored grants to widen -- the vocabulary ships with the surface -- so the
            // umbrella is chosen on the merits: a database's owner backing up their own
            // database is the ordinary case, not a delegation.
            KnownCapability.of(BACKUPS)
                .label(HohenheimMicrocopy.CAPABILITY.of("backups"))
                .elevated()
                .asDelegable()
                .impliedBy(MANAGE),
            KnownCapability.of(DESTROY)
                .label(HohenheimMicrocopy.CAPABILITY.of("destroy"))
                .elevated()
                .asDelegable()
                .impliedBy(MANAGE));
        RecordCapabilityRules.declare(DatabaseModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS));

        // Git providers: MANAGE is the WHOLE vocabulary, and that is a decision. The row
        // is a credential store, so there is no read-only half worth granting -- either a
        // subject owns the installation (edit it, test it, delete it) or it merely USES
        // one, and using is not a grant question: a provider is offered to a picker when
        // it is SHARED or when the principal manages it (see gitProviderScope). The
        // narrow verbs instances have (console/power/...) have no analogue here.
        RecordGrants.declareGrantable(GrantableModel.of(GitProviderModel.MODEL_ID));
        KnownCapabilities.register(GitProviderModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_git_provider_description"))
                .elevated()
                .asDelegable());
        RecordCapabilityRules.declare(GitProviderModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS));

        // Access lists: MANAGE is the whole vocabulary, the git-provider decision one row
        // up applied verbatim -- either a subject owns the policy (edit its rules, delete
        // it) or it merely ATTACHES it, and attaching is not a grant question: a list is
        // offered when it is SHARED or when the principal manages it (accessListScope).
        // The rule ROWS deliberately have no grant surface of their own; they answer to
        // their parent list, exactly like site domains answer to their site.
        RecordGrants.declareGrantable(GrantableModel.of(AccessListModel.MODEL_ID));
        KnownCapabilities.register(AccessListModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_access_list_description"))
                .elevated()
                .asDelegable());
        RecordCapabilityRules.declare(AccessListModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS));

        // Storages: MANAGE is the whole vocabulary, the git-provider decision verbatim. Who holds it OWNS the storage
        // (HohenheimStorages.ownerOf reads that grant): a tenant's storage reaches public addresses only, an unheld one
        // is the operator's. Using one is no grant question either: a picker offers the ones the principal manages.
        RecordGrants.declareGrantable(GrantableModel.of(BackupTargetModel.MODEL_ID));
        KnownCapabilities.register(BackupTargetModel.MODEL_ID,
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_storage_description"))
                .elevated()
                .asDelegable());
        RecordCapabilityRules.declare(BackupTargetModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS));

        // A project's people: a member through rights (GroupMembershipToken.throughRights) holds of the project's
        // things what its rights on the project group's own row carry, as ProjectRoles reads them (GroupRights).
        // The row's vocabulary is every right a role stores; manage, its sharing capability, is managing the
        // project's people too, so GrantAdministration lets only a Manager (or the operator) hand rights on, never
        // beyond what that Manager holds, and never to himself. ProjectPeople alone writes them (its role rules and
        // its last-Manager guard): the sharing page, share and unshare refuse the row.
        RecordGrants.declareGrantable(ProjectPeople.grantable());
        List<KnownCapability> rights = new ArrayList<>();
        for (String right : ProjectRoles.vocabulary()) {
            KnownCapability capability = KnownCapability.of(right)
                .label(HohenheimMicrocopy.CAPABILITY.of(right.replace('.', '_')))
                .asDelegable();
            rights.add(MANAGE.equals(right) ? capability.elevated()
                : List.of(CONSOLE, POWER, CONFIG, DESTROY).contains(right) ? capability.impliedBy(MANAGE) : capability);
        }
        KnownCapabilities.register(PermissionGroupModel.MODEL_ID, rights.toArray(new KnownCapability[0]));
        RecordCapabilityRules.declare(PermissionGroupModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .sharedBy(MANAGE));
        GroupRights.SEAM.install(ProjectRoles.READING);
        PersonReachLines.SEAM.install(new PersonReachFacts());
        // A project named as whom something is shared with is its group; who may read the project may name it.
        SharingOperations.namedBy(ProjectModel.MODEL_ID, HohenheimGrantPolicy.class, (key, access) ->
            new SharingOperations.Subject(GrantSubjectType.GROUP, Objects.requireNonNull(Objects.requireNonNull(
                Models.get(ProjectModel.class).findById(Integer.valueOf(key)), "the project just named")
                .get(ProjectModel.GROUP_ID), "a project has its group")));

        // What a project may use: a use grant its group holds on a template's, a host's or a database server's row
        // (and on a database server the default of its kind), written by ProjectAllowances alone and asked by it
        // alone; it grants nothing on the record, and only the operator (the models' admin) writes one.
        for (GrantableModel used : ProjectAllowances.grantables()) {
            RecordGrants.declareGrantable(used);
            List<KnownCapability> capabilities = new ArrayList<>();
            for (String capability : ProjectAllowances.capabilitiesOf(used.model())) {
                capabilities.add(KnownCapability.of(capability)
                    .label(HohenheimMicrocopy.CAPABILITY.of(capability))
                    .describe(HohenheimMicrocopy.CAPABILITY.of(capability + "_description"))
                    .admin());
            }
            KnownCapabilities.register(used.model(), capabilities.toArray(new KnownCapability[0]));
            RecordCapabilityRules.declare(used.model(), RecordCapabilityRules.create().admin(HohenheimPanel.ACCESS));
        }

        // Who sees a linked server that is kept to people: written and read by ServerSight alone.
        // AIDEV-NOTE: no admin row and no type-level permission on purpose: an administrator who is not among a
        // server's people must not reach it through "*" or "cap:*".
        RecordGrants.declareGrantable(ServerSight.grantable());
        ServerSight.keepHistory();
        KnownCapabilities.register(LinkedServerModel.MODEL_ID, KnownCapability.of(ServerSight.SEE)
            .label(HohenheimMicrocopy.CAPABILITY.of("see_server"))
            .describe(HohenheimMicrocopy.CAPABILITY.of("see_server_description")));

        RecordGrants.declareGrantable(GrantableModel.of(CertificateModel.MODEL_ID));
        // AIDEV-NOTE: VIEW is the WHOLE certificate vocabulary, and that is a decision.
        // Key EXPORT and certificate UPLOAD are not capabilities at all -- hohenheim
        // terminates TLS itself so a tenant never needs the key, and an uploaded
        // certificate is unverified authority over a name. ORDERING is not one either:
        // see the note beside HohenheimCapabilities.DYNDNS for why the struck `request` capability
        // could never have been the authority CertificateAuthority already decides by name
        // coverage.
        KnownCapabilities.register(CertificateModel.MODEL_ID,
            KnownCapability.of(VIEW)
                .label(HohenheimMicrocopy.CAPABILITY.of("view"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("view_certificate_description"))
                .asDelegable()
                .asOwnerImplied());
        RecordCapabilityRules.declare(CertificateModel.MODEL_ID,
            RecordCapabilityRules.create()
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                // The requester IS the owner: the (id, kind) pair renewal re-decides authority
                // against every sweep.
                .ownedBy(CertificateModel.REQUESTER));
        // Shared folders (FO183 screen 4): the file manager's own two capabilities, shared one level each, "Read" and
        // "Read and write": write implies read here, unlike on an app, where a read-only and a write-only file browser
        // are both offered. Whoever manages the folder's server holds both: the administrator, and an operator's SFTP
        // credential through FILES_ALL narrowed to the two, as on apps. Both are delegable because a holder mints his
        // own file password from what he holds (ApiKeyService's mint asks it), and they bound what a sharer hands on.
        // AIDEV-NOTE: who shares a folder on is MANAGE, an operator's capability no grant hands to anyone below the
        // administrator: a person holding Read or Read and write does not share it on (FO183: Share is offered to
        // whoever manages the server alone), where the boundary would otherwise be "holds a delegable capability".
        RecordGrants.declareGrantable(GrantableModel.of(SharedFolderModel.MODEL_ID).sharedAsLevels());
        KnownCapabilities.register(SharedFolderModel.MODEL_ID,
            KnownCapability.of(FILES_READ)
                .label(HohenheimMicrocopy.CAPABILITY.of("files_read_folder"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("files_read_folder_description"))
                .asDelegable()
                .impliedBy(FILES_WRITE),
            KnownCapability.of(FILES_WRITE)
                .label(HohenheimMicrocopy.CAPABILITY.of("files_write_folder"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("files_write_folder_description"))
                .elevated()
                .asDelegable(),
            KnownCapability.of(MANAGE)
                .label(HohenheimMicrocopy.CAPABILITY.of("manage"))
                .describe(HohenheimMicrocopy.CAPABILITY.of("manage_shared_folder_description"))
                .admin());
        RecordCapabilityRules.declare(SharedFolderModel.MODEL_ID,
            RecordCapabilityRules.create().visibility(FILES_READ)
                .gate(ManagePanel.ACCESS)
                .admin(HohenheimPanel.ACCESS)
                .typeLevelFor(HohenheimAccess.FILES_ALL, FILES_READ, FILES_WRITE)
                .typeLevelFor(HohenheimAccess.FILES_READ_ALL, FILES_READ)
                .sharedBy(MANAGE));
        TrafficTvLinkLevel.declare();
    }

    /**
     * The access lists guarding a record as its invite offers them: each with manage, named by the list's name; a
     * list whose row is gone is left out.
     */
    private static @NonNull List<RecordCompanion> guardingLists(@NonNull List<Integer> listIds) {
        List<RecordCompanion> companions = new ArrayList<>(listIds.size());
        if (listIds.isEmpty()) {
            return companions;
        }
        Map<Integer, String> names = new HashMap<>();
        for (Row list : Models.get(AccessListModel.class).find().where(AccessListModel.ID.in(listIds)).all()) {
            names.put(list.get(AccessListModel.ID), list.get(AccessListModel.NAME));
        }
        for (Integer listId : listIds) {
            if (names.containsKey(listId)) {
                String name = Objects.requireNonNullElse(names.get(listId), String.valueOf(listId));
                companions.add(new RecordCompanion(AccessListModel.MODEL_ID, listId, MANAGE,
                    HohenheimMicrocopy.ACCESS_LIST.of("companion").withArg("name", name)));
            }
        }
        return companions;
    }
}
