package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.host.DiskPoolPageView;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.pool.DiskPoolState;
import be.elevenways.hohenheim.server.host.pool.DiskPoolType;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolChecks;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.plumage.component.CodeWords;
import be.elevenways.protoblast.common.i18n.DrawnSentence;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.StressedWords;
import be.elevenways.protoblast.common.i18n.wording.ByteShare;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A pool's own page (board FO184 screens 3, 4, 5 and 10): open, closed by a drive that is not there with "Open
 * without it", or open without that drive, and the drive back; what a drive's check found damaged with "Check this
 * drive again"; a pool of a kind this build does not know says so in one line. Every fact is DiskPoolState's; this
 * page only words it.
 *
 * AIDEV-NOTE: "Open without it" and "Check this drive again" are the server_pool_set tool's own operations
 * (DiskPoolActions.OPEN_WITHOUT, DiskPoolActions.CHECK) over the pool's server, placed here by route with the pool and
 * the drive fixed: the typed label is its own input, refused by the operation in its words. Regions the board draws
 * with no mechanism yet are absent, never stubbed: the list of what was on a drive, the count of its files written
 * again while it was away, a drive's row opening to its self-tests, add, take out. "Check this drive again" is
 * offered for the drive whose damage is drawn first (the newest check's); a second damaged drive is checked again
 * through the tool.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolPage implements RecordTab.Rendered<Row> {

    /** The most apps the waiting line names before it counts the rest. */
    private static final int NAMED = 5;

    /**
     * Opens the closed pool without the drive that is away, its label typed in the operation's own input, asked in
     * the board's words ("Type argon to open without it").
     */
    static final PanelAction<Row> OPEN_WITHOUT = PanelAction.<Row, Microcopy>places(DiskPoolActions.OPEN_WITHOUT,
            ActionPlacement.PAGE, (request, opened) -> CmsActionResult.refreshWithToast(opened))
        .confirmation(dialog(words("pool_page_open_without")))
        .dynamicConfirmation(pool -> {
            DiskPoolState.Drive away = awayOf(pool);
            return away == null ? dialog(words("pool_page_open_without")) : dialog(openTitle(pool, away));
        })
        .fixed((pool, request) -> {
            DiskPoolState.Drive away = awayOf(pool);
            Map<String, @Nullable Object> fixed = new HashMap<>();
            fixed.put("name", pool.get(DiskPoolModel.NAME));
            fixed.put("drive", away == null ? null : away.serial());
            return fixed;
        })
        .entryLabel("label", (pool, request) -> {
            DiskPoolState.Drive away = awayOf(pool);
            return away == null ? HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_typed_drive")
                : words("pool_page_type_to_open").withArg("typed", Objects.requireNonNullElse(away.label(),
                    away.serial()));
        })
        .selectedByRoute(pool -> String.valueOf((Object) pool.get(DiskPoolModel.SERVER_ID)))
        .build();

    /**
     * Checks the drive whose last check found damage again, now, in the board's words ("Check this drive again").
     */
    static final PanelAction<Row> CHECK_AGAIN = PanelAction.<Row, Microcopy>places(DiskPoolActions.CHECK,
            ActionPlacement.PAGE, (request, started) -> CmsActionResult.refreshWithToast(started))
        .label(words("pool_page_check_again"))
        .confirmation(ConfirmationSpec.builder().title(words("pool_page_check_again"))
            .confirmLabel(words("pool_page_check_again")).style(ActionStyle.DEFAULT).build())
        .fixed((pool, request) -> {
            DiskPoolState.Drive damaged = damagedOf(pool);
            Map<String, @Nullable Object> fixed = new HashMap<>();
            fixed.put("name", pool.get(DiskPoolModel.NAME));
            fixed.put("drive", damaged == null ? null : damaged.serial());
            return fixed;
        })
        .selectedByRoute(pool -> String.valueOf((Object) pool.get(DiskPoolModel.SERVER_ID)))
        .build();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("disk_pool_page"); }
    @Override public @NonNull Microcopy label() { return words("pool_page_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SUMMARY; }
    @Override public @NonNull Icon icon() { return Icon.of("hard-drive"); }

    /** A pool of a type with a page, or of one this build does not know; a RAID 6 pool has none yet. */
    @Override
    public boolean visibleFor(@NonNull Row pool, @NonNull AccessContext access) {
        DiskPoolType type = DiskPoolTypes.of(pool);
        return HohenheimAccess.isAdmin(access) && (type == null || type.hasPage());
    }

    /** The pool's page reads the whole pool its own way: its read-only form is no tab of its own. */
    @Override
    public boolean readView() {
        return true;
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(OPEN_WITHOUT, CHECK_AGAIN);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row pool) {
        // A pool whose server row is gone reads as its rows hold it, as awayOf does: no folders, nothing offered.
        Row server = Models.get(HostModel.class).findById(pool.get(DiskPoolModel.SERVER_ID));
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.DISK_POOLS,
            pool.get(DiskPoolModel.ID), this.slug()).toUrl();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", String.valueOf((Object) pool.get(DiskPoolModel.NAME)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("view", DiskPoolTypes.of(pool) == null ? unknown()
            : this.view(request, pool, server, DiskPoolState.read(server, pool), pageUrl));
        return new RenderTemplateResult(HohenheimTemplateIds.DISK_POOL_PAGE, vars);
    }

    /**
     * @return the page's lead: its kind and its server, or only its server for a kind without words here; null for a
     *         pool whose server row is gone
     */
    static @Nullable Microcopy lead(@NonNull Row pool) {
        Row server = Models.get(HostModel.class).findById(pool.get(DiskPoolModel.SERVER_ID));
        if (server == null) {
            return null;
        }
        DiskPoolType type = DiskPoolTypes.of(pool);
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        return type != null && type.hasPage() ? words("pool_page_lead_" + type.token()).withArg("server", name)
            : words("pool_page_lead_other").withArg("server", name);
    }

    /** @return the page of a pool whose kind this build does not know: its one calm line, nothing offered */
    private static @NonNull DiskPoolPageView unknown() {
        return new DiskPoolPageView(words("pool_page_unknown"), null, null, null, null, null, null, null, List.of(),
            null, List.of(), null);
    }

    private @NonNull DiskPoolPageView view(@NonNull PanelRequest request, @NonNull Row pool, @Nullable Row server,
                                           @NonNull DiskPoolState state, @NonNull String pageUrl) {
        String name = state.name();
        List<DiskPoolPageView.PoolDrive> drives = new ArrayList<>();
        for (DiskPoolState.Drive drive : state.drives()) {
            drives.add(new DiskPoolPageView.PoolDrive(drive.serial(), HostDrives.orUnknown(drive.bay()),
                words("pool_page_bytes").withArg("bytes", drive.sizeBytes()), drive.label(),
                words("pool_page_bytes").withArg("bytes", drive.usedBytes()),
                drive.checkedAt() == null ? null : words("pool_page_checked").withArg("at", drive.checkedAt()),
                drive.presence() == DiskPoolState.Presence.THERE ? null : words("pool_page_not_there")));
        }
        List<DiskPoolPageView.PoolDamage> damage = this.damage(request, pool, state);
        DiskPoolState.Openness openness = state.openness();
        if (openness == DiskPoolState.Openness.CLOSED && !state.drives(DiskPoolState.Presence.AWAY).isEmpty()) {
            List<DiskPoolState.Drive> away = state.drives(DiskPoolState.Presence.AWAY);
            DiskPoolState.Drive first = away.getFirst();
            List<String> apps = state.apps();
            List<DrawnSentence> lines = new ArrayList<>(List.of(DrawnSentence.of(words("pool_page_closed_wait")
                .withArg("count", apps.size()).withArg("name", name))));
            for (DiskPoolState.Drive drive : away) {
                if (drive.lostInUse()) {
                    lines.add(DrawnSentence.of(words("pool_sentence").withArg("words",
                        words("pool_join_lost_in_use").withArg("name", name))));
                }
            }
            for (DiskPoolState.Drive drive : away) {
                lines.add(putBack(drive).withArg("then", words("pool_page_closed_ways")));
            }
            DiskPoolPageView.PoolOpenWithout open = null;
            if (away.size() == 1 && server != null
                    && PageActions.open(request, this, pool, OPEN_WITHOUT.id()) instanceof PageActions.Form form) {
                open = new DiskPoolPageView.PoolOpenWithout(openTitle(pool, first), openDrive(first),
                    words("pool_page_open_gone").withArg("used", first.usedBytes()), words("pool_page_open_back"),
                    form.state(), pageUrl);
            }
            return new DiskPoolPageView(null, new DiskPoolPageView.PoolAlert(false, words("pool_join_closed")
                .withArg("drive", JoinedPoolType.driveWords(first))
                .withArg("since", Objects.requireNonNull(first.awaySince())), lines), null, null,
                waiting(apps), null, null, null, drives, open, List.of(), null);
        }
        DiskPoolPageView.PoolFacts facts = this.facts(request, state);
        if (openness == DiskPoolState.Openness.OPEN_WITHOUT) {
            List<DrawnSentence> lines = new ArrayList<>(List.of(DrawnSentence.of(words("pool_page_without_missing")
                .withArg("name", name))));
            DiskPoolState.Drive first = state.drives(DiskPoolState.Presence.LEFT_OUT).getFirst();
            for (DiskPoolState.Drive drive : state.drives(DiskPoolState.Presence.LEFT_OUT)) {
                lines.add(putBack(drive).withArg("then", words("pool_page_without_rejoins")));
            }
            // A drive left out before its time was recorded says no date rather than an invented one.
            Microcopy title = first.leftOutAt() == null ? words("pool_page_without_title_undated")
                : words("pool_page_without_title").withArg("since", first.leftOutAt());
            return new DiskPoolPageView(null, new DiskPoolPageView.PoolAlert(false,
                title.withArg("drive", JoinedPoolType.driveWords(first)), lines), null, null,
                null, facts, null, null, drives, null, damage, null);
        }
        List<DrawnSentence> back = new ArrayList<>();
        for (DiskPoolState.Drive drive : state.back()) {
            back.add(DrawnSentence.of((drive.label() == null && drive.bay() != null
                ? words("pool_page_back_bay").withArg("bay", drive.bay())
                : words("pool_page_back_named").withArg("drive", Objects.requireNonNullElse(drive.label(),
                    drive.serial()))).withArg("name", name)
                .withArg("at", Objects.requireNonNull(drive.backAt()))));
        }
        // The honest sentence stands on the quiet page; the board's page of a drive just back draws it not, nor that of
        // a check that found damage, whose alert says it.
        boolean quiet = back.isEmpty() && damage.isEmpty();
        return new DiskPoolPageView(null, back.isEmpty() ? null : new DiskPoolPageView.PoolAlert(true, null, back),
            openness == DiskPoolState.Openness.OPEN && damage.isEmpty()
                ? words("pool_join_healthy").withArg("count", state.drives().size()) : null,
            quiet ? words("pool_page_protects_nothing") : null, null, facts,
            state.conflicts() > 0 ? words("pool_page_on_two_drives_line").withArg("count", state.conflicts()) : null,
            state.loose() > 0 ? words("pool_page_in_no_folder_line").withArg("count", state.loose()) : null, drives,
            null, damage, damage.isEmpty() ? words("pool_page_checks_note") : null);
    }

    /** @return the pool's room, its folders each opening its page, and how many apps use them */
    private DiskPoolPageView.@NonNull PoolFacts facts(@NonNull PanelRequest request, @NonNull DiskPoolState state) {
        long size = state.sizeBytes(true);
        long used = state.usedBytes(true);
        List<DiskPoolPageView.PoolLink> folders = new ArrayList<>();
        for (Row folder : state.folders()) {
            folders.add(new DiskPoolPageView.PoolLink(String.valueOf((Object) folder.get(SharedFolderModel.NAME)),
                CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.SHARED_FOLDERS, folder.get(SharedFolderModel.ID),
                    HohenheimSlugs.Tab.SUMMARY).toUrl()));
        }
        return new DiskPoolPageView.PoolFacts(size <= 0 ? 0 : (int) Math.min(100, Math.round(100.0 * used / size)),
            words("pool_page_used_of").withArg("share", new ByteShare(used, size)),
            folders,
            words("pool_page_used_by").withArg("count", state.apps().size()),
            state.checked() ? JoinedPoolType.lastChecks(state, "pool_page_checks_") : null);
    }

    /**
     * @return what each drive's last check found damaged, the newest check first (board 10): its alert, its files and,
     *         for the first, "Check this drive again" while the operation may be offered
     */
    private @NonNull List<DiskPoolPageView.PoolDamage> damage(@NonNull PanelRequest request, @NonNull Row pool,
                                                              @NonNull DiskPoolState state) {
        List<DiskPoolPageView.PoolDamage> damage = new ArrayList<>();
        String poolName = state.name();
        for (DiskPoolState.Drive drive : damagedInOrder(state)) {
            JoinedPoolChecks.Found found = Objects.requireNonNull(drive.found());
            Instant at = Objects.requireNonNullElse(drive.checkedAt(), Instant.EPOCH);
            List<DiskPoolPageView.PoolFile> files = new ArrayList<>();
            for (List<String> names : found.files()) {
                List<String> others = names.subList(1, names.size()).stream()
                    .map(name -> JoinedPoolChecks.shown(name, poolName)).toList();
                files.add(new DiskPoolPageView.PoolFile(JoinedPoolChecks.shown(names.getFirst(), poolName),
                    others.isEmpty() ? null : words("pool_page_damage_also").withArg("names",
                        Microcopy.literal(String.join(", ", others))), words("pool_page_checked").withArg("at", at),
                    words("pool_page_damaged")));
            }
            long count = found.files().size();
            List<Microcopy> lines = new ArrayList<>(List.of(
                words("pool_page_damage_no_copy").withArg("count", Math.max(1, count)),
                words("pool_page_damage_then").withArg("count", Math.max(1, count))));
            if (found.unnamed() > 0 || count == 0) {
                lines.add(words("pool_page_damage_unnamed").withArg("count", count == 0 ? found.blocks()
                    : found.unnamed()));
            }
            PageFormState again = damage.isEmpty() && PageActions.open(request, this, pool, CHECK_AGAIN.id())
                instanceof PageActions.Form form ? form.state() : null;
            damage.add(new DiskPoolPageView.PoolDamage(words(count == 0 ? "pool_page_damage_title_blocks"
                    : "pool_page_damage_title").withArg("count", count == 0 ? found.blocks() : count)
                .withArg("at", at).withArg("drive", JoinedPoolType.driveWords(drive)), lines, files, again));
        }
        return damage;
    }

    /** @return the drives whose last check found damage, the newest check first */
    private static @NonNull List<DiskPoolState.Drive> damagedInOrder(@NonNull DiskPoolState state) {
        return state.damaged().stream().sorted(Comparator.comparing((DiskPoolState.Drive drive) ->
            Objects.requireNonNullElse(drive.checkedAt(), Instant.EPOCH)).reversed()).toList();
    }

    /** @return the drive whose damage the page draws first, null for none */
    private static DiskPoolState.@Nullable Drive damagedOf(@NonNull Row pool) {
        Row server = Models.get(HostModel.class).findById(pool.get(DiskPoolModel.SERVER_ID));
        if (server == null) {
            return null;
        }
        List<DiskPoolState.Drive> damaged = damagedInOrder(DiskPoolState.read(server, pool));
        return damaged.isEmpty() ? null : damaged.getFirst();
    }

    /** @return the waiting apps: how many, the first few by name and how many more */
    private static @NonNull Microcopy waiting(@NonNull List<String> apps) {
        List<Microcopy> named = new ArrayList<>();
        apps.stream().limit(NAMED).forEach(app -> named.add(Microcopy.literal(app)));
        if (apps.size() > NAMED) {
            named.add(words("pool_page_waiting_more").withArg("count", apps.size() - NAMED));
        }
        return words("pool_page_waiting_apps").withArg("count", apps.size()).withArg("names", Microcopy.list(named));
    }

    /**
     * @return where to put a drive back: its bay where one is known, its serial (in the fixed face) and its label where
     *         it has one, each stressed
     */
    private static @NonNull DrawnSentence putBack(DiskPoolState.@NonNull Drive drive) {
        String key = drive.bay() == null ? "pool_page_put_back" : "pool_page_put_back_bay";
        DrawnSentence line = DrawnSentence.of(words(drive.label() == null ? key : key + "_label"))
            .withArg("serial", CodeWords.stressed(Microcopy.literal(drive.serial())));
        if (drive.bay() != null) {
            line = line.withArg("bay", StressedWords.of(words("pool_page_in_bay").withArg("bay", drive.bay())));
        }
        return drive.label() == null ? line
            : line.withArg("label", StressedWords.of(Microcopy.literal(drive.label())));
    }

    /** @return the dialog's title and its confirm button: the pool and the drive it opens without */
    private static @NonNull Microcopy openTitle(@NonNull Row pool, DiskPoolState.@NonNull Drive drive) {
        return words("pool_page_open_title").withArg("name", pool.get(DiskPoolModel.NAME))
            .withArg("drive", JoinedPoolType.shortDriveWords(drive));
    }

    /** @return the drive under the dialog's title: its bay unless the title names it, its size and its serial */
    private static @NonNull DrawnSentence openDrive(DiskPoolState.@NonNull Drive drive) {
        String key = drive.label() == null ? "pool_page_open_drive_unlabelled"
            : drive.bay() == null ? "pool_page_open_drive" : "pool_page_open_drive_bay";
        return DrawnSentence.of(words(key).withArg("bay", drive.bay())
            .withArg("size", drive.sizeBytes())).withArg("serial", CodeWords.of(Microcopy.literal(drive.serial())));
    }

    /** @return the one drive away from a closed pool, null for none or several */
    private static DiskPoolState.@Nullable Drive awayOf(@NonNull Row pool) {
        Row server = Models.get(HostModel.class).findById(pool.get(DiskPoolModel.SERVER_ID));
        if (server == null) {
            return null;
        }
        List<DiskPoolState.Drive> away = DiskPoolState.read(server, pool).drives(DiskPoolState.Presence.AWAY);
        return away.size() == 1 ? away.getFirst() : null;
    }

    private static @NonNull ConfirmationSpec dialog(@NonNull Microcopy title) {
        return ConfirmationSpec.builder().title(title).confirmLabel(title).style(ActionStyle.DESTRUCTIVE_OUTLINE)
            .build();
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.DISK_POOL.of(key);
    }
}
