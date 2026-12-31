package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.backup.borg.BorgAhead;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.instance.ServerBackupsView;
import be.elevenways.protoblast.common.i18n.wording.ByteShare;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HostTrustLane;
import be.elevenways.hohenheim.WorkloadTier;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.host.CoolingView;
import be.elevenways.hohenheim.host.DevicesView;
import be.elevenways.hohenheim.host.DriveView;
import be.elevenways.hohenheim.host.DrivesView;
import be.elevenways.hohenheim.host.HostCapacityView;
import be.elevenways.hohenheim.host.HostFactView;
import be.elevenways.hohenheim.host.HostPreflightReportView;
import be.elevenways.hohenheim.host.KernelIsolationView;
import be.elevenways.hohenheim.host.PostureAcknowledgementView;
import be.elevenways.hohenheim.host.PreflightCheckView;
import be.elevenways.hohenheim.host.TrustLaneView;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.host.HostAppsView;
import be.elevenways.hohenheim.host.WorkloadView;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.network.ServerNetworksView;
import be.elevenways.hohenheim.shared.ServerSharedFoldersView;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.HostFact;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostPins;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.IncusPreflight;
import be.elevenways.hohenheim.server.host.LoopDirectIo;
import be.elevenways.hohenheim.server.host.MemoryGuard;
import be.elevenways.hohenheim.server.host.PreflightFinding;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusTrust;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.traffic.UsageApps;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.render.table.EnumBadgeState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.AlertVariant;
import be.elevenways.zenit.widget.common.builtin.AlertWidget;
import be.elevenways.zenit.widget.common.builtin.FactListWidget;
import be.elevenways.zenit.widget.common.builtin.ItemListWidget;
import be.elevenways.zenit.widget.common.builtin.SectionWidget;
import be.elevenways.zenit.widget.common.builtin.StatusWidget;
import be.elevenways.zenit.widget.common.data.NoticeData;
import be.elevenways.zenit.widget.common.data.WidgetBadge;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Overview tab on a host record, and the record's own front door: the STORED evidence
 * the machinery already keeps -- admission and quarantine, per-lane trust state, the
 * full preflight report with per-check timestamps, capacity bookings and the workloads
 * that hold the host -- rendered structured instead of flattened into form-field
 * sentences.
 *
 * The RecordOverview mounts this widget tree and stays read-only: every
 * mutation on it is one of the resource's own placed operations, projected through
 * {@code zenit:record_actions} so confirmations, permissions and per-row visibility
 * stay single-sourced.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class HostOverviewState {

    private HostOverviewState() {}

    private static @NonNull ServerBackupsView backupsView(@NonNull Row server, @NonNull String panelSlug,
                                                          @NonNull AccessContext access) {
        int serverId = server.get(HostModel.ID);
        boolean on = ComputerBackups.taken(server);
        Microcopy where = null;
        if (on) {
            ComputerBackups.Spot spot = ComputerBackups.spotOn(server);
            where = HohenheimMicrocopy.COMPUTER_BACKUPS.of(spot.free() == null ? "server_area_unknown"
                : spot.area().drive() == null ? "server_area" : "server_drive")
                .withArg("area", spot.area().name()).withArg("free", spot.free() == null ? 0L : spot.free());
        }
        return new ServerBackupsView(on, HohenheimMicrocopy.COMPUTER_BACKUPS.of("server_yes")
            .withArg("server", HostModel.labelOf(server)),
            ServedFolderScreens.pressOf(server, panelSlug, HostModel.TAKES_BACKUPS), where,
            CmsRoutes.detail(panelSlug, HohenheimSlugs.HOSTS, serverId).toUrl(),
            on ? HohenheimMicrocopy.COMPUTER_BACKUPS.of("server_reach").withArg("address",
                HohenheimSftp.doorAddress()) : null,
            on ? BorgAhead.words(server) : null, on ? ComputerBackups.heldOn(server) : null,
            AppParts.madeFromOn(panelSlug, ComputerBackupsKind.ID, serverId, access).toUrl());
    }

    public static @NonNull WidgetTree widgets(@NonNull Row server, @NonNull AccessContext accessContext) {
        Conduit conduit = accessContext.conduit();
        Integer serverId = server.get(HostModel.ID);
        String panelSlug = CmsSupport.panelSlug(conduit);
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();

        List<WidgetInstance> bands = new ArrayList<>();

        // Quarantine is LOUD and leads: the repin ceremony that clears it renders in the
        // action band below, as the resource's own confirmed row action.
        Instant quarantinedAt = server.get(HostModel.QUARANTINED_AT);
        if (quarantinedAt != null) {
            String reason = Objects.toString(server.get(HostModel.QUARANTINE_REASON), "");
            String body = reason.isBlank()
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("quarantine_clears_by_repin").resolve(locales, resolver)
                : reason + " " + HohenheimMicrocopy.SERVER_OVERVIEW.of("quarantine_clears_by_repin")
                    .resolve(locales, resolver);
            bands.add(band(new WidgetTree(List.of(
                alert(AlertVariant.DESTRUCTIVE,
                    NoticeData.of(HohenheimMicrocopy.SERVER_OVERVIEW.of("quarantined_title")
                        .resolve(locales, resolver), body))))));
        }

        HostVerdict verdict = HostVerdict.of(server);
        // What is wrong leads, above the part (board FO158 screen 4); the quiet facts follow the apps.
        List<WidgetInstance> trouble = new ArrayList<>();
        List<WidgetInstance> state = new ArrayList<>();
        state.add(new WidgetInstance(StatusWidget.ID,
            Map.of("label", HohenheimWidgetCopy.localized(HohenheimMicrocopy.SERVER_OVERVIEW.of("state"))))
            .withData(stateBadges(server, verdict, locales, resolver)));
        state.add(new WidgetInstance(HohenheimWidgets.HOST_STATE.id(), Map.of())
            .withData(HostParts.statusCellOf(server)));
        // Why a host takes no new apps, in the words the Hosts list and the attention band use (one verdict).
        boolean verdictSaid = verdict.standing().severity() != null && verdict.reason() != null;
        if (verdictSaid) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(verdict.standing().label().resolve(locales, resolver),
                verdict.reason().resolve(locales, resolver))));
        }

        // The last failure in words (its kind's label, "Docker not found"), the transport's own text after it as the
        // technical line: a host once read "Last error" over raw ssh English.
        String lastError = Objects.toString(server.get(HostModel.LAST_ERROR), "");
        if (!lastError.isBlank()) {
            String kind = Objects.toString(server.get(HostModel.LAST_ERROR_KIND), "");
            String title = kind.isBlank() ? HohenheimMicrocopy.SERVER_OVERVIEW.of("last_error")
                .resolve(locales, resolver)
                : HostProbe.FailureKind.labelOf(kind).resolve(locales, resolver);
            trouble.add(alert(AlertVariant.DESTRUCTIVE,
                NoticeData.of(title, WorkloadErrors.technically(lastError).resolve(locales, resolver))));
        }

        // The volume-backend FINDING and its consequence, beside admission and posture:
        // what the preflight probe measured on the data root, and -- when it measured
        // nothing usable -- what that refuses and how to fix it, in the operator's words.
        VolumeBackend volumeBackend = HostModel.volumeBackendOf(server);
        state.add(FactListWidget.of(List.of(WidgetFact.badge(
            HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend").resolve(locales, resolver),
            WidgetBadge.of(volumeBackend.label().resolve(locales, resolver),
                volumeBackend.color(), volumeBackend.icon())))));
        if (volumeBackend == VolumeBackend.UNCHECKED && StorageAreas.first(server).probedAt() == null) {
            // Never checked at all (a new host's stored default): there is no finding and no reason yet. A host whose
            // verdict already reads "Never checked yet" gets the badge alone: one problem said once.
            if (!verdictSaid || server.get(HostModel.PROBED_AT) != null) {
                trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_never_checked_title")
                        .resolve(locales, resolver),
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_never_checked_body")
                        .resolve(locales, resolver))));
            }
        } else if (volumeBackend == VolumeBackend.UNCHECKED) {
            // The probe could not read the host: say so and why, never advise a filesystem it may already have.
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_unchecked_title").resolve(locales, resolver),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_unchecked_body")
                    .withArg("reason", StorageAreas.first(server).detail())
                    .resolve(locales, resolver))));
        } else if (!volumeBackend.supportsQuota() && volumeBackend.filesystemEnforcesQuota()) {
            // The filesystem COULD enforce a quota; this build has no operations for it.
            // Telling the operator to mount something else here would be a lie in the
            // other direction -- they already mounted a quota-capable filesystem.
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_unsupported_title").resolve(locales, resolver),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_unsupported_body")
                    .withArg("backend", volumeBackend.label())
                    .resolve(locales, resolver))));
        } else if (!volumeBackend.supportsQuota()) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_none_title").resolve(locales, resolver),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_none_body").resolve(locales, resolver))));
        } else if (!volumeBackend.supportsSnapshot()) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_no_snapshot_title").resolve(locales, resolver),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("volume_backend_no_snapshot_body").resolve(locales, resolver))));
        }
        // What removals left here that no app's page names: the old volumes of containers no app's row names and the
        // folders of deleted sites (each removed by the server's own action), and the directories of removed shared
        // folders, until each is gone.
        Microcopy oldVolumes = ServerLeftovers.oldVolumes(server);
        if (oldVolumes != null) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("server_old_volumes_title").resolve(locales, resolver),
                oldVolumes.resolve(locales, resolver))));
        }
        Microcopy foldersLeft = ServerLeftovers.foldersLeft(server);
        if (foldersLeft != null) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("shared_folders_left_title").resolve(locales, resolver),
                foldersLeft.resolve(locales, resolver))));
        }
        Microcopy siteFilesLeft = ServerLeftovers.siteFilesLeft(server);
        if (siteFilesLeft != null) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("left_site_files_title").resolve(locales, resolver),
                siteFilesLeft.resolve(locales, resolver))));
        }
        Microcopy loopCached = LoopDirectIo.words(server);
        if (loopCached != null) {
            trouble.add(alert(AlertVariant.WARNING, NoticeData.of(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("loop_cached_title").resolve(locales, resolver),
                loopCached.resolve(locales, resolver))));
        }
        // The four rules of trouble its last minute reading was judged by (UsageTrouble), in the words its attention
        // line and alert use; drives near their limit that no fan follows end on the link that opens a fan's row.
        Instant judgedAt = Now.instant();
        CoolingParts.declareOn(conduit);
        List<UsageTrouble.Finding> findings = UsageTrouble.of(server);
        Map<String, Microcopy> diskNames = UsageTrouble.diskNamesFor(server, findings);
        for (UsageTrouble.Finding finding : findings) {
            String title = UsageTrouble.titleOnItsPage(finding, server, diskNames, judgedAt).resolve(locales, resolver);
            String detail = UsageTrouble.detailOnItsPage(finding, server, judgedAt).resolve(locales, resolver);
            String letAFanCool = UsageTrouble.noFanFollows(finding) && HohenheimAccess.isAdmin(accessContext)
                ? CoolingParts.letAFanCool(server, panelSlug) : null;
            trouble.add(alert(finding.severity() == AttentionSeverity.ERROR ? AlertVariant.DESTRUCTIVE
                : AlertVariant.WARNING, letAFanCool == null ? NoticeData.of(title, detail)
                : NoticeData.link(title, detail, letAFanCool, HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_let_fan")
                    .resolve(locales, resolver))));
        }

        PostureAcknowledgementView acknowledgement = acknowledgementViewOf(server);
        if (acknowledgement.needed()) {
            state.add(FactListWidget.of(List.of(WidgetFact.badge(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("acknowledgement").resolve(locales, resolver),
                acknowledgementBadge(acknowledgement, locales, resolver)))));
        }

        // The programs its last check did not find, as a quiet fact: only one something there needs raises an
        // attention item (HostAttention.programsMissing), which the page leads with like every other.
        List<WidgetFact> programs = programFacts(server, locales, resolver);
        if (!programs.isEmpty()) {
            state.add(FactListWidget.of(programs));
        }
        // Why no guard ends a process when it stands still for memory, where that is no trouble the band says.
        Microcopy noGuard = MemoryGuard.absence(server, judgedAt);
        if (noGuard != null) {
            state.add(FactListWidget.of(List.of(WidgetFact.of(HohenheimMicrocopy.SERVER_OVERVIEW
                .of("memory_guard_switch").resolve(locales, resolver), noGuard.resolve(locales, resolver)))));
        }

        if (!trouble.isEmpty()) {
            bands.add(band(new WidgetTree(trouble)));
        }

        // What it is doing now and over the chosen span leads the page (board FO158 screen 1): one period for the whole
        // part, held by the address as the Traffic screens hold theirs.
        TrafficScreens.declareOn(conduit);
        bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.SERVER_USAGE.id(), Map.of())
            .withData(UsageScreens.server(server, accessContext,
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.HOSTS, serverId, RecordOverview.SLUG),
                TrafficScreens.Asked.of(conduit)))))));

        // What runs on it, what each uses now beside what it reserved, and what they reserved together beside the
        // heading: the reserved bar of before, said once (board FO158 screen 1).
        HostCapacityView capacity = capacityOf(server, serverId);
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        List<WorkloadView> workloads = workloadsOf(panelSlug, serverId, usage != null ? usage.cores() : 0);
        MachineMemory memory = MachineMemory.of(server);
        bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.HOST_WORKLOADS.id(), Map.of())
            .withData(new HostAppsView(reservedLine(capacity, workloads, locales, resolver),
                memory.words(UsageApps.namesOf(memory.farthest())), workloads))))));

        // The host's actions are its record heading's (zenitcms:record-head), never a second row here. The health of
        // its pools, arrays and drives reads with its quiet facts, one row each; a tool the host lacks says so on its
        // row, never a silent "healthy". A server whose drives the sweep listed says a drive's health once, on its line
        // in the drives band below.
        List<Row> drives = Models.get(HostDriveModel.class).findByServerId(serverId);
        List<WidgetFact> storage = storageFacts(HostStorage.storedOf(server), drives.isEmpty(), locales, resolver);
        if (!storage.isEmpty()) {
            state.add(FactListWidget.of(storage));
        }

        // Its drives, each known by what it is: health said once beside the heading, a mark only where one is not fine
        // (board FO146 screen 1); "Make a pool" beside the heading while a drive may be taken into one.
        if (!drives.isEmpty()) {
            String makePool = HohenheimAccess.isAdmin(accessContext)
                && drives.stream().anyMatch(JoinedPoolType::mayTake)
                ? CmsRoutes.subpage(panelSlug, HohenheimSlugs.HOSTS, serverId, MakePoolPage.SLUG).toUrl() : null;
            bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.HOST_DRIVES.id(), Map.of())
                .withData(drivesView(server, drives, locales, resolver,
                        HohenheimAccess.isAdmin(accessContext) ? panelSlug : null)
                    .withPools(DiskPoolParts.links(server, panelSlug), makePool))))));
        }
        // Its temperatures and fans under its drives (board FO187): each against its own limit, what each fan cools.
        CoolingView cooling = CoolingParts.view(server, panelSlug, accessContext);
        if (cooling != null) {
            bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.HOST_COOLING.id(), Map.of())
                .withData(cooling)))));
        }
        // What waits for its restart, right above its devices (board FO157 screen 4): a fact its devices' read derives,
        // shown while it holds and gone with the read after the restart; the restart itself is the record's own action.
        HostDevices.Restart restart = HostDevices.restartOf(server);
        if (restart != null) {
            String name = String.valueOf((Object) server.get(HostModel.NAME));
            bands.add(band(new WidgetTree(List.of(alert(AlertVariant.INFO, NoticeData.of(
                restart.title(name).resolve(locales, resolver), restart.body(name).resolve(locales, resolver)))))));
        }
        // Its devices under its drives, each with its one holder (board FO157 screen 1); one never read draws none.
        DevicesView devices = HostDevices.view(server, locales, resolver);
        if (devices != null) {
            bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.HOST_DEVICES.id(), Map.of())
                .withData(devices)))));
        }
        // Whether other computers may back up to it (board FO304): a server that runs containers can, an administrator
        // says so.
        if (HohenheimAccess.isAdmin(accessContext)
                && HostModel.RUNTIME_DOCKER.equals(server.get(HostModel.RUNTIME))) {
            bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.SERVER_BACKUPS.id(), Map.of())
                .withData(backupsView(server, panelSlug, accessContext))))));
        }
        // Its networks of its own under its devices (board FO154 screen 1): only a server that can hold one lists them.
        ServerNetworksView networks = NetworkParts.serverView(server, panelSlug, accessContext);
        if (networks != null) {
            bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.HOST_NETWORKS.id(), Map.of())
                .withData(networks)))));
        }
        // Its shared folders under its networks (board FO153 screen 1).
        ServerSharedFoldersView shared = SharedFolderParts.serverView(server, panelSlug, accessContext);
        if (shared != null) {
            bands.add(band(new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.HOST_SHARED_FOLDERS.id(),
                Map.of()).withData(shared)))));
        }
        // Its quiet facts after its drives, devices and networks: the board (FO158 screen 1) has the Drives follow the
        // Apps.
        bands.add(band(new WidgetTree(state)));

        List<TrustLaneView> lanes = trustLanes(server);
        if (!lanes.isEmpty()) {
            bands.add(band(new WidgetTree(List.of(
                new WidgetInstance(HohenheimWidgets.HOST_TRUST.id(), Map.of()).withData(lanes)))));
        }

        bands.add(band(new WidgetTree(List.of(
            new WidgetInstance(HohenheimWidgets.HOST_PREFLIGHT.id(), Map.of()).withData(preflightReport(server))))));

        // AIDEV-NOTE: the per-record RECENT ACTIVITY band -- what an operator did to THIS
        // host, in the order it happened. Unconditional here, unlike the instance page's
        // copy: no delegated resource registers this page (ManagePanel projects no host
        // inventory at all), so there is no tenant audience to censor for. If one ever
        // appears it must take the instance page's !delegated branch, because the shared
        // `zenit.activity` source is gated on ADMIN_ACCESS and would render empty.
        bands.add(band(new WidgetTree(List.of(
            new WidgetInstance(ItemListWidget.ID, Map.of(
                "label", HohenheimWidgetCopy.localized(HohenheimMicrocopy.SERVER_OVERVIEW.of("recent_activity"))))
                .withData(AdminActivityResource.recentFor(Models.get(HostModel.class), serverId,
                    AdminActivityResource.peopleOnly(), accessContext, 10))))));

        return new WidgetTree(List.of(new WidgetInstance(SectionWidget.ID,
            Map.of("css_class", "hh-server-overview"), new WidgetTree(bands))));
    }

    // -- state ---------------------------------------------------------------------

    /** The runtime, what the host takes (its verdict, never the stored admission token alone) and who may run here. */
    private static @NonNull List<WidgetBadge> stateBadges(@NonNull Row server, @NonNull HostVerdict verdict,
                                                          @NonNull LocaleChain locales,
                                                          @Nullable MessageResolver resolver) {
        List<WidgetBadge> badges = new ArrayList<>();
        badges.add(WidgetBadge.of(HostModel.RUNTIME, HostModel.runtimeOf(server),
            locales, resolver));
        badges.add(WidgetBadge.of(verdict.standing().label().resolve(locales, resolver), verdict.standing().variant(),
            verdict.standing().icon()));
        addBadge(badges, HostModel.POSTURE, server.get(HostModel.POSTURE), locales, resolver);
        return badges;
    }

    private static void addBadge(@NonNull List<WidgetBadge> badges, @NonNull EnumField field,
                                 @Nullable Object raw, @NonNull LocaleChain locales,
                                 @Nullable MessageResolver resolver) {
        if (raw != null) {
            badges.add(WidgetBadge.of(field, raw, locales, resolver));
        }
    }

    /** The acknowledgement state as ONE pill: current, out of date, or never given. */
    private static @NonNull WidgetBadge acknowledgementBadge(
            @NonNull PostureAcknowledgementView acknowledgement,
            @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        if (acknowledgement.current()) {
            // Who accepted it; the warning's version is the record's bookkeeping, never words.
            return WidgetBadge.of(HohenheimMicrocopy.SERVER_OVERVIEW.of("ack_current")
                .withArg("actor", acknowledgement.actorLabel())
                .resolve(locales, resolver), BadgeVariant.SUCCESS, null);
        }
        if (acknowledgement.stale()) {
            return WidgetBadge.of(HohenheimMicrocopy.SERVER_OVERVIEW.of("ack_stale")
                .resolve(locales, resolver), BadgeVariant.DESTRUCTIVE, null);
        }
        return WidgetBadge.of(HohenheimMicrocopy.SERVER_OVERVIEW.of("ack_missing")
            .resolve(locales, resolver), BadgeVariant.DESTRUCTIVE, null);
    }

    // -- trust ---------------------------------------------------------------------

    /** The lanes this record declares, in transport-first order. */
    private static @NonNull List<TrustLaneView> trustLanes(@NonNull Row server) {
        List<TrustLaneView> lanes = new ArrayList<>();
        if (HostModel.isIncusHttps(server)) {
            lanes.add(laneView(server, HostTrustLane.INCUS, HostTrustSlot.INCUS_TLS,
                IncusTrust::fingerprintOf));
        }
        if (HostModel.hasSshLane(server)) {
            lanes.add(laneView(server, HostTrustLane.SSH, HostTrustSlot.SSH,
                HostKeys::fingerprintOf));
        }
        return lanes;
    }

    private static @NonNull TrustLaneView laneView(@NonNull Row server, @NonNull HostTrustLane lane,
                                                   @NonNull HostTrustSlot slot,
                                                   @NonNull UnaryOperator<String> digest) {
        String fingerprint = server.get(slot.fingerprint());
        String offered = slot.offeredOf(server);
        String client = server.get(slot.clientPublic());
        Instant pinnedAt = server.get(slot.pinnedAt());
        return new TrustLaneView(
            lane,
            slot.isPinned(server),
            fingerprint != null ? fingerprint : "",
            Boolean.TRUE.equals(server.get(slot.verified())),
            pinnedAt != null ? pinnedAt.toString() : null,
            offered.isBlank() ? "" : digest.apply(offered),
            HostPins.isQuarantined(server, slot),
            client != null ? client : "");
    }

    /**
     * The posture acknowledgement as data: what is stored, and whether it still answers.
     * Rendered for every host, including ones whose posture needs none -- "not required"
     * is a state an operator has to be able to read too.
     */
    public static @NonNull PostureAcknowledgementView acknowledgementViewOf(@NonNull Row server) {
        Instant at = server.get(HostModel.ACKNOWLEDGED_AT);
        String label = server.get(HostModel.ACKNOWLEDGED_BY_LABEL);
        return new PostureAcknowledgementView(
            HostModel.postureNeedsAcknowledgement(server),
            HostModel.postureAcknowledged(server),
            server.get(HostModel.ACKNOWLEDGED_POSTURE),
            server.get(HostModel.ACKNOWLEDGED_WARNING_VERSION),
            HostModel.POSTURE_WARNING_VERSION,
            at != null ? at.toString() : null,
            label != null ? label : "");
    }

    /**
     * Kernel-truth isolation as data, or null for a non-Incus host. Names the ENDPOINT
     * the verdict is about: a blank {@code incus_url} means the controller's own socket,
     * so a record named after a remote machine cannot silently green-light the wrong host.
     */
    public static @Nullable KernelIsolationView kernelIsolationViewOf(@NonNull Row server) {
        if (!HostModel.isIncus(server)) {
            return null;
        }
        Instant checkedAt = HostPreflight.storedCheckAt(server, IncusPreflight.KERNEL_LANE_CHECK);
        return new KernelIsolationView(
            HostModel.acceptsTenantWorkloads(server),
            IncusKernelIsolation.laneAvailable(server),
            HostPreflight.storedCheckStatus(server, IncusPreflight.KERNEL_LANE_CHECK),
            checkedAt != null ? checkedAt.toString() : null,
            HostModel.isIncusHttps(server) ? "" : IncusEndpoint.of(server).describe());
    }

    // -- preflight -----------------------------------------------------------------

    /** The whole stored report as one payload: kernel verdict, checks, facts and stamp. */
    static @NonNull HostPreflightReportView preflightReport(@NonNull Row server) {
        Instant probedAt = server.get(HostModel.PROBED_AT);
        List<PreflightCheckView> mustPass = new ArrayList<>();
        List<PreflightCheckView> advice = new ArrayList<>();
        for (PreflightCheckView check : preflightChecks(server)) {
            (check.required() ? mustPass : advice).add(check.withLabel(HostPreflight.checkLabel(check.name()))
                    .withFix(fixFor(check)));
        }
        // What blocks comes first; within each half the stored order stays.
        Comparator<PreflightCheckView> failingFirst = Comparator.comparing(check -> !check.notPassing());
        mustPass.sort(failingFirst);
        advice.sort(failingFirst);
        return new HostPreflightReportView(
            kernelIsolationViewOf(server),
            mustPass,
            advice,
            preflightFacts(server),
            probedAt != null ? probedAt.toString() : null,
            Boolean.TRUE.equals(server.get(HostModel.PREFLIGHT_OK)));
    }

    /**
     * What an operator does about a check that did not pass, or null.
     *
     * AIDEV-NOTE: the check names are the batteries' own declarations (HostPreflight.DOCKER_BATTERY,
     * IncusPreflight.BATTERY); HostCheckAndAdmitJourneyTest asserts every one of them has this copy and its
     * {@link HostPreflight#checkLabel} in both shipped catalogs, so a new check fails the build until it is named and
     * says how to fix it.
     */
    static @Nullable Microcopy fixFor(@NonNull PreflightCheckView check) {
        if (!check.notPassing() || !HostPreflight.declaredCheck(check.name())) {
            return null;
        }
        return fixCopy(check.name());
    }

    /** @return the how-to-fix sentence of one declared check */
    static @NonNull Microcopy fixCopy(@NonNull String checkName) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("fix_" + checkName);
    }

    /** Every stored check with its own status/required/timestamp and what it found in words. */
    private static @NonNull List<PreflightCheckView> preflightChecks(@NonNull Row server) {
        List<PreflightCheckView> checks = new ArrayList<>();
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(HostPreflight.CHECKS_KEY) instanceof Map<?, ?> stored)) {
            return checks;
        }
        for (Map.Entry<?, ?> entry : stored.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> check)) {
                continue;
            }
            String detail = check.get("detail") != null ? String.valueOf(check.get("detail")) : "";
            checks.add(PreflightCheckView.of(
                String.valueOf(entry.getKey()),
                String.valueOf(check.get("status")),
                Boolean.TRUE.equals(check.get("required")),
                detail,
                check.get("at") != null ? String.valueOf(check.get("at")) : null)
                .withDetail(PreflightFinding.wordsOf(check.get(PreflightFinding.TOKEN_KEY),
                    check.get(PreflightFinding.ARGS_KEY), detail)));
        }
        return checks;
    }

    /** Every stored fact in words with its unit and its own measurement stamp; an undeclared one as stored. */
    private static @NonNull List<HostFactView> preflightFacts(@NonNull Row server) {
        List<HostFactView> facts = new ArrayList<>();
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)) {
            return facts;
        }
        for (Map.Entry<?, ?> entry : capabilities.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (HostPreflight.CHECKS_KEY.equals(key) || HostPreflight.FACTS_AT_KEY.equals(key)
                    || HostStorage.KEY.equals(key) || HostReadings.USAGE_KEY.equals(key)) {
                continue;
            }
            HostFact fact = HostFact.ofToken(key);
            // What the part above says now (cores, memory, swap, a disk) leaves the folded table: said once.
            if (fact != null && saidByUsage(fact)) {
                continue;
            }
            Instant measuredAt = HostPreflight.factMeasuredAt(server, key);
            facts.add(new HostFactView(key,
                fact != null ? fact.label() : Microcopy.literal(key),
                fact != null ? fact.valueWords(entry.getValue())
                    : Microcopy.literal(String.valueOf(entry.getValue())),
                measuredAt != null ? measuredAt.toString() : null));
        }
        return facts;
    }

    /** @return whether a measured fact is one the part at the top of the page says now, so the table leaves it out */
    private static boolean saidByUsage(@NonNull HostFact fact) {
        return switch (fact) {
            case NCPU, MEM_TOTAL, MEM_AVAILABLE, SWAP_TOTAL, SWAP_FREE, DISK_TOTAL, DISK_FREE -> true;
            case DOCKER_VERSION, INCUS_VERSION, API_VERSION, KERNEL_VERSION, OS, OS_TYPE, ARCHITECTURE, CGROUP_VERSION,
                 CGROUP_DRIVER, CONTAINERS, CONTAINERS_RUNNING, IMAGES, NETWORKS, NETWORKS_FREE, SERVER_NAME, PROJECT,
                 DRIVER, AUTH, STORAGE_POOLS, MANAGED_BRIDGE, PROBE_IMAGE_FINGERPRINT -> false;
        };
    }

    // -- capacity ------------------------------------------------------------------

    /** The ledger itself lives with the booking; this page and the hosts API read the same one. */
    private static @NonNull HostCapacityView capacityOf(@NonNull Row server, int serverId) {
        return InstanceCapacity.viewOf(server, serverId);
    }

    /** @return the one quiet row naming the programs the server's last check did not find; none when none is */
    static @NonNull List<WidgetFact> programFacts(@NonNull Row server, @NonNull LocaleChain locales,
                                                  @Nullable MessageResolver resolver) {
        Microcopy missing = ServerProgramCheck.missingFact(server);
        return missing == null ? List.of() : List.of(WidgetFact.of(HohenheimMicrocopy.HOST_PROGRAM.of("fact_label")
            .resolve(locales, resolver), missing.resolve(locales, resolver)));
    }

    /** @return one row per stored device as it may be shown ({@link HostStorage.Reading#shown}), its state in words */
    static @NonNull List<WidgetFact> storageFacts(HostStorage.@Nullable Reading reading, @NonNull LocaleChain locales,
                                                  @Nullable MessageResolver resolver) {
        return storageFacts(reading, true, locales, resolver);
    }

    /** @param withDrives whether the drives' own rows are among them: not where the drives band says them */
    static @NonNull List<WidgetFact> storageFacts(HostStorage.@Nullable Reading reading, boolean withDrives,
                                                  @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        if (reading == null) {
            return facts;
        }
        for (StorageDevice device : reading.shown()) {
            if (!withDrives && device.source().equals(StorageHealthSources.SMART.id())) {
                continue;
            }
            facts.add(WidgetFact.of(device.label().resolve(locales, resolver),
                device.words().resolve(locales, resolver)));
        }
        return facts;
    }

    /**
     * A server's drives as its page draws them: present ones first, a mark and its reason only on one that is not
     * fine, which stands under its row as the line of a drive out of use does; four queries however many drives (the
     * server's reading is on its row).
     *
     * @param managedFrom the panel whoever reads the page manages the server from, whose opened rows then take a
     *                    drive out of use or put it back; null for a reader who does not manage it
     */
    static @NonNull DrivesView drivesView(@NonNull Row server, @NonNull List<Row> rows, @NonNull LocaleChain locales,
                                          @Nullable MessageResolver resolver, @Nullable String managedFrom) {
        List<StorageAreas.Area> areas = StorageAreas.of(server);
        Reader reader = Reader.of(locales, resolver);
        // A drive given whole to an app says so in its Holds: the given rows read once for every drive.
        Map<String, String> given = HostDevices.givenDrives(server);
        Map<String, Microcopy> names = managedFrom == null ? Map.of() : ServerCooling.driveNames(server);
        Microcopy helper = managedFrom == null ? null : DriveUseParts.helperRefusal(server);
        List<DriveView> views = new ArrayList<>();
        int marked = 0;
        int unknown = 0;
        int out = 0;
        for (HostDrives.Shown drive : HostDrives.shown(server, HostStorage.storedOf(server), rows)) {
            Row row = drive.row();
            boolean missing = row.get(HostDriveModel.MISSING_SINCE) != null;
            boolean outOfUse = row.get(HostDriveModel.OUT_OF_USE_SINCE) != null;
            StorageHealth state = missing || drive.health() == null ? null : drive.health().state();
            marked += drive.marked() ? 1 : 0;
            out += outOfUse ? 1 : 0;
            unknown += !outOfUse && !missing && (state == null || state == StorageHealth.NOT_KNOWN) ? 1 : 0;
            Long size = row.get(HostDriveModel.SIZE_BYTES);
            String bay = HostDrives.bay(row).resolve(locales, resolver);
            String sized = size == null ? "" : Wording.bytes(reader, size, resolver);
            String serial = Objects.toString(row.get(HostDriveModel.SERIAL), "");
            String identity = String.valueOf((Object) row.get(HostDriveModel.IDENTITY));
            views.add(new DriveView(bay, sized, Objects.toString(row.get(HostDriveModel.DRIVE_MODEL), ""), serial,
                HostDrives.holds(server, row, areas, given.get(identity)).resolve(locales, resolver),
                !drive.marked() ? null : missing ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_missing_mark")
                    .resolve(locales, resolver) : Objects.requireNonNull(state).label().resolve(locales, resolver),
                !drive.marked() ? null : missing || state == StorageHealth.FAILING || state == StorageHealth.FAULTED
                    ? BadgeVariant.DESTRUCTIVE : BadgeVariant.WARNING,
                drive.marked() || outOfUse ? HostDrives.health(drive).resolve(locales, resolver) : null,
                HostDrives.tests(drive).resolve(locales, resolver),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_tests_of").withArg("drive",
                    serial.isEmpty() ? identity : serial).resolve(locales, resolver),
                outOfUse || HostDrives.recedes(row, areas), drive.marked() || outOfUse,
                managedFrom == null ? null : DriveUseParts.of(server, row, names.getOrDefault(identity,
                    HostDrives.bay(row)).resolve(locales, resolver), bay, sized, helper, managedFrom, locales,
                    resolver)));
        }
        Microcopy summary = marked == 0 ? HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_all_healthy")
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_all_but").withArg("count", marked);
        if (unknown > 0) {
            // A drive whose health is not known is no healthy one: said once, beside what is known of the rest.
            summary = marked == 0 && unknown == views.size() - out
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_none_known")
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_not_known").withArg("words", summary)
                    .withArg("count", unknown);
        }
        if (out > 0) {
            // A drive out of use is no healthy one either: counted apart (board FO187 screen 8).
            summary = HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_out_of_use").withArg("words", summary)
                .withArg("count", out);
        }
        return new DrivesView(summary.resolve(locales, resolver), views);
    }

    // -- workloads -----------------------------------------------------------------

    /**
     * What runs on this host, once each: its instances, stacks, managed databases and database engines, the records
     * {@link HostModel#refuseRemovalWhileOwned} counts, with what each uses now (its app's last kept minute) beside the
     * memory it books in the capacity ledger.
     *
     * AIDEV-NOTE: a database engine, and a dedicated database, runs as an instance it owns (generated_for); the ledger
     * books that instance once. The owner row is the one an operator recognises and the one that blocks removal, so it
     * stands for the booking and its owned instance is not listed again (once: dbengine-mongo-local and mongo-local,
     * 512 MB each, one engine). An owned instance whose owner is not on this host (a move in flight) stays listed, so
     * nothing booked here goes missing. What each uses now is one read of the apps' kept minutes for every row
     * (UsageReads.lastMinute), never a read of a runtime: the list asks no server anything while it draws.
     *
     * @param cores the server's cores as last read, what a processor share is of; 0 when not read
     */
    static @NonNull List<WorkloadView> workloadsOf(@NonNull String panel, int serverId, int cores) {
        Placed placed = Placed.on(serverId);
        List<Row> databases = placed.databases();
        List<Row> engines = placed.engines();
        Set<Integer> appIds = new LinkedHashSet<>();
        for (Row instance : placed.all()) {
            appIds.add(ApplicationReleases.linkOwnerOf(instance));
        }
        Map<Integer, UsageReads.AppNow> used = UsageReads.lastMinute(appIds);
        Map<String, Row> owned = placed.owned();
        List<WorkloadView> workloads = new ArrayList<>();
        // An application's badge is its serving release's status: its own record never runs.
        Function<Row, Row> runtimes = AppRuntimes.among(placed.instances());
        for (Row instance : placed.instances()) {
            UsageReads.AppNow last = used.get(ApplicationReleases.linkOwnerOf(instance));
            workloads.add(new WorkloadView(
                String.valueOf((Object) instance.get(InstanceModel.NAME)),
                WorkloadTier.INSTANCE, AppDirectory.kindOf(instance),
                EnumBadgeState.ofNullable(InstanceModel.STATUS, runtimes.apply(instance).get(InstanceModel.STATUS)),
                bookedBytes(instance.get(InstanceModel.CAPACITY_MB)),
                // A release row is not served by the instance list; the route sends it to
                // its application's Deploys tab instead of a 404.
                InstanceParts.recordRoute(panel, instance, null), processorOf(last, cores), memoryOf(last)));
        }
        for (Row stack : Models.get(StackModel.class).find()
                .where(StackModel.HOST_ID.eq(serverId)).all()) {
            workloads.add(new WorkloadView(
                String.valueOf((Object) stack.get(StackModel.NAME)),
                WorkloadTier.STACK, WorkloadTier.STACK.label(),
                EnumBadgeState.ofNullable(StackModel.STATUS, stack.get(StackModel.STATUS)),
                null,
                CmsRoutes.detail(panel, HohenheimSlugs.STACKS, stack.get(StackModel.ID)), null, null));
        }
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
        Function<Row, @Nullable String> names = TenantDatabases.shownNamesOf(databases);
        for (Row database : databases) {
            Row instance = owned.get(ownerKey(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID)));
            UsageReads.AppNow last = instance == null ? null : used.get(ApplicationReleases.linkOwnerOf(instance));
            workloads.add(new WorkloadView(
                String.valueOf(names.apply(database)),
                WorkloadTier.DATABASE, WorkloadTier.DATABASE.label(),
                // What it does, never the stored "active" (DatabaseVerdict, the page's databases judged together):
                // the list and the attention band agree.
                verdicts.apply(database).badge(),
                // A shared database books nothing of its own: its engine does.
                instance == null ? null : bookedBytes(instance.get(InstanceModel.CAPACITY_MB)),
                CmsRoutes.detail(panel, HohenheimSlugs.DATABASES, database.get(DatabaseModel.ID)),
                processorOf(last, cores), memoryOf(last)));
        }
        Function<Row, DatabaseVerdict> engineVerdicts = DatabaseVerdict.ofEngines(engines);
        for (Row engine : engines) {
            Row instance = owned.get(ownerKey(DatabaseEngineModel.MODEL_ID, engine.get(DatabaseEngineModel.ID)));
            UsageReads.AppNow last = instance == null ? null : used.get(ApplicationReleases.linkOwnerOf(instance));
            workloads.add(new WorkloadView(
                String.valueOf((Object) engine.get(DatabaseEngineModel.NAME)),
                WorkloadTier.DATABASE_ENGINE, WorkloadTier.DATABASE_ENGINE.label(),
                engineVerdicts.apply(engine).badge(),
                instance == null ? null : bookedBytes(instance.get(InstanceModel.CAPACITY_MB)),
                CmsRoutes.detail(panel, HohenheimSlugs.DATABASE_ENGINES,
                    engine.get(DatabaseEngineModel.ID)), processorOf(last, cores), memoryOf(last)));
        }
        return workloads;
    }

    /**
     * What is placed on one host, read once: its databases and engines, every instance on it, the instances its page
     * lists as apps (all but those a database or engine on it owns, which stand for them) and those owned ones by their
     * owner's key.
     */
    record Placed(@NonNull List<Row> databases, @NonNull List<Row> engines, @NonNull List<Row> all,
                  @NonNull List<Row> instances, @NonNull Map<String, Row> owned) {

        /** @return what is placed on the host, in four queries */
        static @NonNull Placed on(int serverId) {
            List<Row> databases = Models.get(DatabaseModel.class).find()
                .where(DatabaseModel.HOST_ID.eq(serverId)).all();
            List<Row> engines = Models.get(DatabaseEngineModel.class).find()
                .where(DatabaseEngineModel.HOST_ID.eq(serverId)).all();
            Set<String> owners = new HashSet<>();
            for (Row database : databases) {
                owners.add(ownerKey(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID)));
            }
            for (Row engine : engines) {
                owners.add(ownerKey(DatabaseEngineModel.MODEL_ID, engine.get(DatabaseEngineModel.ID)));
            }
            List<Row> all = Models.get(InstanceModel.class).find()
                .where(InstanceModel.HOST_ID.eq(serverId))
                .all();
            List<Row> listed = new ArrayList<>();
            Map<String, Row> owned = new HashMap<>();
            for (Row instance : all) {
                String owner = ownerKey(instance.get(InstanceModel.GENERATED_FOR_MODEL),
                    instance.get(InstanceModel.GENERATED_FOR_ID));
                if (owners.contains(owner)) {
                    owned.put(owner, instance);
                } else {
                    listed.add(instance);
                }
            }
            return new Placed(databases, engines, all, listed, owned);
        }
    }

    /** @return an app's processor in its last kept minute as a share of the server's cores, null without one */
    private static @Nullable Microcopy processorOf(UsageReads.@Nullable AppNow last, int cores) {
        Long share = cores > 0 && last != null ? HostReadings.shareOf(last.cores(), cores) : null;
        return share == null ? null : HohenheimMicrocopy.USAGE.of("percent").withArg("share", Percent.of(share));
    }

    /** @return an app's memory in use in its last kept minute, null without one */
    private static @Nullable Long memoryOf(UsageReads.@Nullable AppNow last) {
        return last == null ? null : last.memoryBytes();
    }

    /**
     * AIDEV-NOTE: the stale reason carries its age as words resolved here, as the memory bar it replaced did; a
     * relative-time placeholder in the catalog would let the reader's locale word it instead.
     *
     * @return what the apps reserved together of the ceiling bookings are judged against, and may grow to, beside the
     *     Apps heading; why not while the server's memory is not measured, with when it last was; that it runs no
     *     apps yet while it runs and books none, which is then the card's one sentence
     */
    static @NonNull Microcopy reservedLine(@NonNull HostCapacityView capacity, @NonNull List<WorkloadView> workloads,
                                           @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        if (!capacity.measured()) {
            return capacity.stale() && capacity.measuredAtIso() != null
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("evidence_stale")
                    .withArg("ago", Wording.relative(Reader.of(locales, resolver),
                        Instant.parse(capacity.measuredAtIso()), resolver))
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("unmeasured_body");
        }
        if (workloads.isEmpty() && capacity.bookedMb() == 0) {
            return HohenheimMicrocopy.USAGE.of("no_apps_yet");
        }
        int booking = 0;
        for (WorkloadView workload : workloads) {
            if (workload.bookedBytes() != null) {
                booking++;
            }
        }
        return HohenheimMicrocopy.USAGE.of("apps_reserved").withArg("count", booking)
            .withArg("booked", new ByteShare(ByteUnit.MEGABYTE.bytes(capacity.bookedMb()),
                ByteUnit.MEGABYTE.bytes(capacity.bookableMb())))
            .withArg("maximums", ByteUnit.MEGABYTE.bytes(capacity.maximumsMb()));
    }

    /** @return a ledger's booked megabytes in bytes, the unit a size is worded from; null books nothing */
    private static @Nullable Long bookedBytes(@Nullable Integer bookedMb) {
        return bookedMb == null ? null : ByteUnit.MEGABYTE.bytes(bookedMb);
    }

    /** @return the owning record of a generated instance as one key; never matches for an instance nothing owns */
    private static @NonNull String ownerKey(@Nullable Object model, @Nullable Object id) {
        return model == null || id == null ? "" : model + "#" + id;
    }

    // -- helpers -------------------------------------------------------------------

    private static @NonNull WidgetInstance alert(@NonNull AlertVariant variant,
                                                 @NonNull NoticeData notice) {
        return new WidgetInstance(AlertWidget.ID, Map.of("variant", variant.token()))
            .withData(notice);
    }

    private static @NonNull WidgetInstance band(@NonNull WidgetTree children) {
        return new WidgetInstance(SectionWidget.ID,
            Map.of("css_class", "hh-overview-band"), children);
    }
}
