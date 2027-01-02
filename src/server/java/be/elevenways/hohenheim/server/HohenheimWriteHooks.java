package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.StackFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.TemplateDeclarationGuards;
import be.elevenways.hohenheim.server.ports.SitePortClaims;
import be.elevenways.hohenheim.server.devtunnel.DevNamespaces;
import be.elevenways.hohenheim.server.devtunnel.SiteAccessChanges;
import be.elevenways.hohenheim.server.cms.SiteDomainRouteInvariant;
import be.elevenways.hohenheim.server.cms.SiteEnableInvariant;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.auth.SiteAuthProviderGuards;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.dns.DnsPeerCascades;
import be.elevenways.hohenheim.server.dns.DnsZoneCascades;
import be.elevenways.hohenheim.server.dns.DynamicDnsClient;
import be.elevenways.hohenheim.server.dns.DynamicDnsService;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.dns.DnsClaimReleases;
import be.elevenways.hohenheim.server.dns.DnsPeerMirrors;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.files.FilePasswords;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.NfsOpenings;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.hohenheim.server.files.SiteStorageGuards;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.notification.ScheduleAlerts;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.host.SshMasters;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.ContainerFileRules;
import be.elevenways.hohenheim.server.instance.GeneratedInstanceFiles;
import be.elevenways.hohenheim.server.instance.InstanceCatalogGuards;
import be.elevenways.hohenheim.server.stack.StackCascades;
import be.elevenways.hohenheim.server.tls.CertificateCascades;
import be.elevenways.hohenheim.server.instance.InstanceDeclarations;
import be.elevenways.hohenheim.server.instance.InstanceImagePin;
import be.elevenways.hohenheim.server.instance.InstanceImagePolicy;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.server.instance.PrivilegedContainers;
import be.elevenways.hohenheim.server.instance.RootDiskChanges;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.hohenheim.server.project.ProjectGuards;
import be.elevenways.hohenheim.server.quota.ChargedModel;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.zenit.common.ZenitModule;

/**
 * The one owner of every model-funnel write hook: secret normalization (site
 * api keys, dyndns tokens), the reserved-env refusal and the site enable
 * invariant all install here, at the MODULES boot stage.
 *
 * AIDEV-NOTE: this is a discovered {@link ZenitModule} ON PURPOSE, so the
 * ordering is STRUCTURAL, not incidental: the boot-stage weights guarantee
 * MODULES (200) completes before STARTHTTP (50) binds the server, and
 * discovery means no reordering of ServerMain.main() (which used to install
 * the dyndns hook AFTER the server was bound, leaving a window where an admin
 * write persisted a plaintext token) can regress it. Tests exercise the same
 * path via ServerZenitRuntime.init(), so they can no longer hide an ordering
 * defect by hand-installing hooks before boot.
 *
 * @author Jelle De Loecker
 */
public final class HohenheimWriteHooks implements ZenitModule {

    @Override
    public void init() {
        // No disabled site can go live on a hostname an enabled site already
        // owns (form, toggle, delegated save, revision restore).
        SiteEnableInvariant.install();
        // No git provider row can store an undeclared kind, an unusable base URL, or a
        // blank one on a kind that has no public host (form, delegated form, restore).
        be.elevenways.hohenheim.server.source.GitProviders.installKindInvariant();
        // A delegated tenant may set only the delegated domain columns, and may author only
        // the allow-listed DNS record types -- on every writer, not just the /manage forms.
        // AIDEV-NOTE: BEFORE the route invariant and every domain/record cascade below. Hooks
        // run in registration order, and the route invariant's REMOVE hook ledgers a
        // released-claim quarantine row: registered first, a tenant delete that TenantWrites
        // then refused had already written that row (and would have written the DNS release
        // and game-domain teardown after it). Authority is asked before any consequence.
        TenantWrites.install();
        // A delegated admin passes TenantWrites as the operator, yet where an operator-owned site or provider connects
        // (an any-address fetch) is the non-delegable hohenheim.admin.system's alone.
        OperatorTrustedWrites.install();
        // No domain row can take a route an enabled site already owns, and every row
        // stamps the live-route claim its unique index arbitrates (form, clone, seeder,
        // API writeback, direct model save).
        SiteDomainRouteInvariant.installRouteInvariant();
        // A protected path stores the canonical prefix the dispatcher guards, names a
        // list, and claims its (site, path) pair once (form, delegated form, restore).
        be.elevenways.hohenheim.server.cms.ProtectedPathInvariant.install();
        // A site redirect stores the canonical path the proxy matches, a target it may send a visitor to, never one
        // onto itself, and claims its (site, path) pair once.
        be.elevenways.hohenheim.server.cms.SiteRedirectInvariant.install();
        // A DNS record a system authored carries derived attribution, and no caller can
        // hand-write that attribution onto a row of its own.
        GeneratedDnsRecords.install();
        // A released hostname's authoritative records stop being served and its dyndns
        // credential and record grants die with the claim (site soft delete, domain row
        // delete or rename) -- the DNS half of the release quarantine.
        DnsClaimReleases.install();
        // A person's dev namespace takes its generated wildcard address rows with it when its site is trashed: the
        // release above leaves generated rows to their declaring tier.
        DevNamespaces.install();
        // The same derived-attribution discipline for instance config files a system
        // authored (the game-domains Velocity forced-hosts materialization).
        GeneratedInstanceFiles.install();
        // A file staged into a container lands on an absolute, non-climbing path with an octal mode, whichever lane
        // wrote it (form, inline cell, API, direct save).
        ContainerFileRules.install(InstanceFileModel.SCHEMA, InstanceFileModel.CONTAINER_PATH, InstanceFileModel.MODE);
        ContainerFileRules.install(StackFileModel.SCHEMA, StackFileModel.CONTAINER_PATH, StackFileModel.MODE);
        ContainerFileRules.install(InstanceTemplateFileModel.SCHEMA, InstanceTemplateFileModel.CONTAINER_PATH,
                InstanceTemplateFileModel.MODE);
        TemplateDeclarationGuards.init();
        // An owner's set of a config file Hohenheim owns a part of is judged as his write of the file is (a changed key
        // of Hohenheim's refused), BEFORE a proxy's splice below writes Hohenheim's tables into the row, and writes the
        // file in the app's volume at once after the save.
        OwnedFileParts.install();
        // A game-domains mapping dies with its domain row, and its generated output
        // (forced-hosts config, DNS rows) dies with it.
        GameDomains.install();
        // A network of one's own and the apps on it answer to one set of rules, and its names follow its apps.
        OwnNetworks.install();
        // A shared folder and the apps using it answer to one set of rules; its folder is made and deleted with it.
        SharedFolders.install();
        // The one label under a real zone where the private names live; a changed one renames them all.
        PrivateNames.install();
        // A server with a lan_parent keeps its local network; its switch, its name servers and its added names answer
        // to one set of rules, and the names it answers follow every change.
        LocalNetworks.install();
        // A server serving its shared folders to computers follows its switch, its folders and its local network.
        ServedFolders.install();
        // What of them is opened by NFS, and to which computers.
        NfsOpenings.install();
        // Its accounts follow the file passwords minted and every change of who may open which folder.
        FilePasswords.install();
        // SFTP follows the local server's switch at once: its listener starts or stops, and the ban rule its port.
        HohenheimSftp.install();
        // A site's upstream kind and its instance link agree, and a TLS passthrough site
        // carries no HTTP gate -- AFTER TenantWrites so a tenant writing one of those frozen
        // operator columns is refused as frozen, not by the shape rule.
        SiteModel.installUpstreamInvariants();
        // A site listening on a public port of its own (a TCP/UDP stream) claims it in the port ledger in the same
        // save, and carries no login gate -- AFTER TenantWrites for the same reason.
        SitePortClaims.install();
        // A live dev tunnel authorizes through its site's token and wildcard domain: every committed site or domain
        // write asks such tunnels again at once (its access change), instead of at their next periodic check.
        SiteAccessChanges.install();
        // A dyndns credential dies with its record, on every delete lane -- AFTER
        // TenantWrites so an unauthorized record delete refuses first.
        DynamicDnsService.installCredentialCascade();
        // A name a server keeps pointing at its own address is an operator's, on a server of this machine, and starts
        // its reports afresh when what it names changes.
        DynamicDnsClient.install();
        // An access rule dies with the list that holds it and with the group that encloses
        // it, on every delete lane. AFTER TenantWrites for the same reason as above.
        be.elevenways.hohenheim.server.proxy.AccessRuleCascades.install();
        // A deleted certificate releases every domain row that pinned it (the pin is
        // cleared, platform selection takes over) instead of leaving a dangling reference.
        CertificateCascades.install();
        // A domain armed to force HTTPS once a certificate works is forced when one starts covering it (every
        // certificate writer) or when it is written under one that already does. AFTER TenantWrites: the latch's own
        // column is derived, never a tenant's.
        be.elevenways.hohenheim.server.tls.ForceSslLatch.install();
        // A stack takes its services, their config files and its deployment history with
        // it; a service whose lowered workload is still live refuses to go. AFTER
        // TenantWrites for the same reason as above.
        StackCascades.install();
        // A template still named by a live instance, and a runtime image still named by a
        // live instance or a template, refuse to go; a template that may go takes its
        // variables, files and volume declarations with it.
        InstanceCatalogGuards.install();
        // A DNS peer a secondary zone replicates from refuses to go; a peer that may go
        // clears the stale pointer a primary zone kept and takes its zone links with it.
        DnsPeerCascades.install();
        // A hosted zone takes its records (generated ones swept, not authored) and its
        // zone-peer links with it, on every delete lane.
        DnsZoneCascades.install();
        // A peer that mirrors every zone is brought up to date when it or a zone changes (DnsPeerMirrors).
        DnsPeerMirrors.install();
        // A site auth provider still gating a live site or named by an access rule refuses
        // to go: a dangling reference fails the whole site closed at the next route load.
        SiteAuthProviderGuards.install();
        // The sites and addresses of an app in a move between servers refuse a person's change: what the move
        // carried is what lands there.
        MoveWork.install();
        // A storage a live site keeps its own files in refuses to go, and a site choosing a gone storage is refused.
        SiteStorageGuards.install();
        // A tenant-originated instance write may only run an APPROVED template's image;
        // anything else needs the image_any record capability. Installed BEFORE the
        // quota hook fires (beforeValidate vs beforeWrite), so a refused image never
        // spends a reservation.
        InstanceImagePolicy.install();
        // A system container whose root is the machine's is made only by who may see every linked server.
        PrivilegedContainers.install();
        // A workload that runs INSIDE a runtime image must name one, and a raw repository
        // URL may not carry a credential -- both refused on the form the operator typed
        // them on rather than on a deploy hours later.
        InstanceDeclarations.install();
        // A shared database engine still hosting a managed database refuses to go, and a
        // shared database row can only bind to an engine of its own kind on its own host.
        be.elevenways.hohenheim.server.database.DatabaseEngineGuards.install();
        // Concurrent instance creates cannot both spend the last quota slot, and the
        // soft-delete transition hands the slot back (the remove hooks never fire on
        // the destroy path -- it soft-deletes through save()). ONE hook books the owner's
        // slot and memory, the HOST's memory (a host change moves it between host buckets)
        // and the ROOT disk (the same owner disk-GB bucket attached devices use, and the
        // surface that refuses an unusable root-disk declaration by name) -- in that order,
        // and a refusal in any of them unwinds the others.
        ChargedModel.INSTANCES.install();
        // Disk-GB and extra-NIC reservations charge adjacent to the device-row write;
        // hard deletes (detach, destroy cleanup) release through the remove pairing.
        ChargedModel.DEVICES.install();
        // A change to the DECLARED image invalidates the pinned resolved fingerprint,
        // so a recreate after an image change resolves fresh instead of silently
        // reviving the old pin.
        InstanceImagePin.installInvalidation();
        // A project's auth group exists from its first write and dies with it; a
        // non-empty project cannot be deleted; an environment can only group records
        // its project OWNS (grouping never disagrees with the grants).
        ProjectGuards.install();
        // A container may take its image only from an app of its own owner on its own server, operators only, and an
        // app keeps its host and kind while containers take their image from it.
        AppImageFollowers.installGuards();
        // A template's and an app's game package is judged on every write that changes it, and a template's changed or
        // removed package against every package building on it.
        GamePackages.installLineage();
        // A save leaving an app not meant to run ends its held live figure as soon as it commits.
        InstanceFigures.installStopHook();
        // An OWNED instance (a Docker site's lowered running release, a managed
        // database's lowered engine) carries derived attribution, is read-only outside
        // its owning tier's system scope, and a generatedOnly() kind cannot be authored
        // standalone at all. One funnel, declared per kind -- see OwnedInstances.
        ApplicationReleases.install();
        DatabaseInstances.install();
        be.elevenways.hohenheim.server.stack.StackInstances.install();
        // A generated preview hostname row carries derived attribution: read-only outside
        // the preview system scope, swept by exact attribution, and a hand-authored row
        // with the same hostname is never adopted or deleted.
        be.elevenways.hohenheim.server.preview.PreviewDomains.install();
        // Concurrent preview creates cannot both spend an owner's last preview slot, and
        // the soft-delete transition (destroy/expiry) hands the slot back.
        ChargedModel.PREVIEWS.install();
        // A site RECORD is one owner slot whether or not it lowers a container (eight of
        // eleven site types run none), released on the deleted_at transition the site's
        // SoftDeleteBehaviour stamps -- there is no hard site delete outside tests.
        ChargedModel.SITES.install();
        // A managed database is one owner slot ON TOP of the instance slot its engine
        // container spends; one kept in the trash with a moved app releases both on its
        // trash (its engine row follows it, DatabaseInstances), every other removal is a
        // hard delete released by the remove pairing.
        ChargedModel.DATABASES.install();
        // An app's task sandbox holds its memory on its server like any reservation; its destroy is a hard delete the
        // remove pairing releases.
        ChargedModel.SANDBOXES.install();
        // An app's write that grants, changes or withdraws its sandbox allowance, or trashes it, hands it its key and
        // Hohenheim's address or takes them with its sandboxes, once that write committed.
        SandboxKeys.install();
        // A variable name Hohenheim sets itself (HOHENHEIM_*) is refused on every variable row and app environment a
        // person, a template or a landing writes.
        SystemVariables.install();
        // Detaching a database from an INSTANCE revokes the workload's reachability at
        // the daemon in the same breath as the row delete; the instance tier has no
        // release switch to defer the sweep to, so deferring it would fail open.
        InstanceDatabaseLinks.install();
        // A host whose pin, client key or target a write changes, or that is removed, has the shared ssh connection
        // those credentials authenticated ended in the same write, on every lane.
        SshMasters.install();
        // A root disk size saved on an existing system container reaches it in the same save, verified on its pool,
        // or the save is refused; a lowering is judged against what its root holds (RootDiskChanges). A save through
        // the instance resource does it before its transaction opens (InstanceParts' wrapped update); this hook
        // brings a direct model save there.
        RootDiskChanges.install();
        // A schedule the system switched off, and one whose runs start failing or work again, alert once each time,
        // whatever its steps do.
        ScheduleAlerts.install();
    }
}
