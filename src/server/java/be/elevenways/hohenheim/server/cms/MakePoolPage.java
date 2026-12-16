package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.host.MakePoolView;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.pool.DiskPoolType;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolPreview;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolReadings;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.render.panel.BreadcrumbState;
import be.elevenways.zenit.cms.common.render.panel.RecordHeadState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.http.RedirectResult;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Making a pool on a server (board FO184 screen 1): the choice of its kind, every kind this build knows with what it
 * protects against and what it does with its drives, each its type's own fact. A kind with pages of its own
 * ({@link DiskPoolType#hasPage}) is chosen here and continues on its own page; the others are listed, not chosen.
 *
 * AIDEV-NOTE: kept out of the server's tab strip, reached by "Make a pool" over its drives (HostOverviewState), and a
 * step page drawing no strip itself (stepHead). The choice is a plain form asking this page again with the kind, which
 * then opens that kind's own page: a pool of drives as they are is {@link Drives}, board FO184 screen 2.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MakePoolPage implements RecordTab.Rendered<Row> {

    /** This page's slug under its server. */
    public static final String SLUG = "make-pool";

    /** The query naming the kind chosen. */
    static final String KIND = "kind";

    @Override public @NonNull Identifier id() { return HohenheimIds.id("make_pool"); }
    @Override public @NonNull Microcopy label() { return words("pool_make_tab"); }
    @Override public @NonNull String slug() { return SLUG; }
    @Override public @NonNull Icon icon() { return Icon.of("hard-drive"); }
    @Override public boolean inTabs() { return false; }
    @Override public @Nullable String standsUnder() { return RecordOverview.SLUG; }
    @Override public @Nullable Microcopy lead() { return words("pool_make_lead"); }

    @Override
    public @Nullable Microcopy heading(@NonNull String recordTitle) {
        return words("pool_make_tab");
    }

    /** Whoever manages the server, as every pool operation asks. */
    @Override
    public boolean visibleFor(@NonNull Row server, @NonNull AccessContext access) {
        return HohenheimAccess.isAdmin(access);
    }

    /** @return the page of a kind made here, by its type: this page's slug and its token */
    static @NonNull String slugOf(@NonNull String token) {
        return SLUG + "-" + token;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        String serverId = String.valueOf((Object) server.get(HostModel.ID));
        DiskPoolType chosen = DiskPoolTypes.ofToken(request.address().queryParam(KIND));
        if (chosen != null && chosen.hasPage() && chosen.onKindChoice()) {
            return new RedirectResult(CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, serverId,
                slugOf(chosen.token())).toUrl());
        }
        List<MakePoolView.Kind> kinds = new ArrayList<>();
        String first = null;
        for (DiskPoolType type : DiskPoolTypes.byProtection()) {
            if (!type.onKindChoice()) {
                continue;
            }
            kinds.add(new MakePoolView.Kind(type.token(), said(request, type.words()), said(request, type.protects()),
                type.takes(), type.hasPage() ? null : said(request, words("pool_make_not_here"))));
            if (first == null && type.hasPage()) {
                first = type.token();
            }
        }
        String cancel = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, serverId, RecordOverview.SLUG)
            .toUrl();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.DISK_POOL,
            server.get(HostModel.NAME)));
        vars.put("head", stepHead(this.recordHead(request.conduit()), cancel, null));
        vars.put("view", new MakePoolView(new MakePoolView.Kinds(kinds, Objects.requireNonNullElse(first, ""),
            CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, serverId, SLUG).toUrl(), cancel), null));
        return new RenderTemplateResult(HohenheimTemplateIds.MAKE_POOL, vars);
    }

    /**
     * @return the record's heading as a step of making a pool draws it (board FO184 screens 1 and 2): no actions and
     *         no tab strip, the trail back to the server, then "Make a pool"; null outside a framework dispatch
     * @param serverUrl the server's own page
     * @param makeUrl   this choice's page, linked from the kind's own page; null on the choice itself
     */
    static @Nullable RecordHeadState stepHead(@Nullable RecordHeadState head, @NonNull String serverUrl,
                                              @Nullable String makeUrl) {
        return head == null ? null : head.asStep(serverUrl, BreadcrumbState.of(words("pool_make_tab"), makeUrl));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.DISK_POOL.of(key);
    }

    /** @return the type of a pool of drives as they are, as the registry holds it */
    private static @NonNull DiskPoolType joined() {
        return Objects.requireNonNull(DiskPoolTypes.REGISTRY.get(JoinedPoolType.ID));
    }

    /** @return words in the reader's language, for a property that takes text */
    private static @NonNull String said(@NonNull PanelRequest request, @NonNull Microcopy words) {
        return words.resolve(request.conduit().getLocales(), request.conduit().getMessageResolver());
    }

    /**
     * A pool of drives as they are before it is made (board FO184 screen 2): the server's drives a pool may take as
     * their last reading says them, ticked or refused in words; the pool of the drives ticked, its folders with what
     * each holds and who writes it, what else is true of its files; its name and Make. Every fact is the reading's
     * judgement ({@link JoinedPoolPreview}); this page only words it.
     *
     * AIDEV-NOTE: reading the drives walks every file (7 min 50 s for Gobelijn's five drives), so it is never done by
     * a page load: Read the drives starts it as a background run (DiskPoolActions.READ), and the reading is kept
     * (JoinedPoolReadings). A change of the ticks asks this page again with them
     * (no walk: the reading says which drives each path on two lies on); Make posts the drives ticked and names the
     * reading, against which the making is confirmed (a drive changed since is refused in words).
     */
    public static final class Drives implements RecordTab.Rendered<Row> {

        /** The query naming a drive ticked; {@link #TICKED} says the ticks were sent, none ticked too. */
        static final String DRIVE = "drive";

        /** The query that marks the ticks sent. */
        static final String TICKED = "ticked";

        /**
         * Reads every drive a pool may take.
         *
         * AIDEV-NOTE: its finished run opens this page with the drives as read: zenit-cms's run page reads a tab's own
         * placements beside the resource's (ResourceActionFamilies.placedActions), since PS1c.
         */
        static final PanelAction<Row> READ = PanelAction.<Row, Microcopy>placesRun(DiskPoolActions.READ,
                ActionPlacement.ROW)
            .label(words("pool_make_read"))
            .confirmation(ConfirmationSpec.verb(words("pool_make_read"), words("pool_make_read_body"),
                ActionStyle.DEFAULT))
            .finishedRunOpens(Row.class, server -> slugOf(JoinedPoolType.ID.getPath()))
            .build();

        /**
         * Makes the pool of the drives ticked, by the name typed: the operation's own form, the reading named; its
         * submit names the pool as it is typed ("Make tardis") and leads the footer, Cancel quiet after it.
         */
        static final PanelAction<Row> MAKE = PanelAction.<Row, Microcopy>placesRun(DiskPoolActions.MAKE,
                ActionPlacement.PAGE)
            .confirmation(ConfirmationSpec.builder().title(words("pool_make_submit"))
                .confirmLabel(words("pool_make_submit")).style(ActionStyle.PRIMARY).build())
            .fixed((server, request) -> {
                Map<String, @Nullable Object> fixed = new HashMap<>();
                fixed.put("type", JoinedPoolType.ID.getPath());
                fixed.put("confirm", null);
                fixed.put("failing", null);
                return fixed;
            })
            .transport("drives", "reading")
            .entryLabel("name", (server, request) -> words("pool_make_name"), words("pool_make_name_help"))
            .finishNames("name", words("pool_make_named"))
            .closedQuietly()
            .selectedByRoute(server -> String.valueOf((Object) server.get(HostModel.ID)))
            .build();

        @Override public @NonNull Identifier id() { return HohenheimIds.id("make_pool_joined"); }
        @Override public @NonNull Microcopy label() { return words("pool_make_joined_tab"); }
        @Override public @NonNull String slug() { return slugOf(JoinedPoolType.ID.getPath()); }
        @Override public @NonNull Icon icon() { return Icon.of("hard-drive"); }
        @Override public boolean inTabs() { return false; }
        @Override public @Nullable String standsUnder() { return RecordOverview.SLUG; }
        @Override public @Nullable Microcopy lead() { return words("pool_make_joined_lead"); }

        @Override
        public @Nullable Microcopy heading(@NonNull String recordTitle) {
            return words("pool_make_joined_tab");
        }

        @Override
        public boolean visibleFor(@NonNull Row server, @NonNull AccessContext access) {
            return HohenheimAccess.isAdmin(access);
        }

        @Override
        public @NonNull List<PanelAction<Row>> actions() {
            return List.of(READ, MAKE);
        }

        @Override
        public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
            String serverId = String.valueOf((Object) server.get(HostModel.ID));
            String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, serverId, this.slug())
                .toUrl();
            String cancel = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl();
            Set<String> ticked = request.address().queryParam(TICKED) == null ? null
                : new LinkedHashSet<>(request.address().queryParams(DRIVE));
            JoinedPoolReadings.Kept kept = JoinedPoolReadings.of(server);
            JoinedPoolPreview preview = JoinedPoolType.previewKept(server, ticked);
            InvokeActionState read = CmsSupport.tabAction(request, READ, HohenheimSlugs.HOSTS, server, this.slug(),
                pageUrl);
            MakePoolView.Drives drives;
            if (kept == null || preview == null) {
                drives = new MakePoolView.Drives(read, words("pool_make_unread"), pageUrl, List.of(), 0, "none",
                    null, List.of(), null, null, null, null, cancel);
            } else {
                drives = this.drives(request, server, preview, kept, read, pageUrl, cancel);
            }
            Map<String, Object> vars = new HashMap<>();
            vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.DISK_POOL,
                server.get(HostModel.NAME)));
            vars.put("head", stepHead(this.recordHead(request.conduit()), cancel,
                CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, serverId, SLUG).toUrl()));
            vars.put("view", new MakePoolView(null, drives));
            return new RenderTemplateResult(HohenheimTemplateIds.MAKE_POOL, vars);
        }

        /** @return this page with these drives ticked, in the order the page lists them */
        private static @NonNull String ticked(@NonNull String pageUrl, @NonNull List<String> order,
                                              @NonNull List<String> ticked) {
            StringBuilder url = new StringBuilder(pageUrl).append('?').append(TICKED).append("=1");
            for (String serial : order) {
                if (ticked.contains(serial)) {
                    url.append('&').append(DRIVE).append('=')
                        .append(URLEncoder.encode(serial, StandardCharsets.UTF_8));
                }
            }
            return url.toString();
        }

        private MakePoolView.@NonNull Drives drives(@NonNull PanelRequest request, @NonNull Row server,
                                                     @NonNull JoinedPoolPreview preview,
                                                     JoinedPoolReadings.@NonNull Kept kept,
                                                     @Nullable InvokeActionState read,
                                                     @NonNull String pageUrl, @NonNull String cancel) {
            List<String> taken = new ArrayList<>();
            List<String> free = new ArrayList<>();
            for (JoinedPoolPreview.Candidate candidate : preview.candidates()) {
                if (candidate.taken()) {
                    taken.add(candidate.serial());
                }
                if (!candidate.refused()) {
                    free.add(candidate.serial());
                }
            }
            List<MakePoolView.Drive> drives = new ArrayList<>();
            for (JoinedPoolPreview.Candidate candidate : preview.candidates()) {
                List<String> toggled = new ArrayList<>(taken);
                if (!toggled.remove(candidate.serial())) {
                    toggled.add(candidate.serial());
                }
                drives.add(new MakePoolView.Drive(candidate.serial(), HostDrives.orUnknown(candidate.bay()),
                    candidate.diskBytes() == null ? null : words("pool_page_bytes")
                        .withArg("bytes", candidate.diskBytes()),
                    candidate.label(), candidate.usedBytes() == null ? null : words("pool_page_bytes")
                        .withArg("bytes", candidate.usedBytes()),
                    candidate.taken(), candidate.refused() ? null : ticked(pageUrl, free, toggled),
                    candidate.refused() ? Microcopy.list(candidate.refusals()) : null));
            }
            List<MakePoolView.Folder> folders = new ArrayList<>();
            for (JoinedPoolPreview.Folder folder : preview.folders()) {
                folders.add(new MakePoolView.Folder(folder.name(), words("pool_page_bytes")
                    .withArg("bytes", folder.bytes()), folder.byAlone()));
            }
            MakePoolView.Pool pool = new MakePoolView.Pool(
                words("pool_make_count").withArg("count", preview.count()),
                words("pool_page_bytes").withArg("bytes", preview.sizeBytes()),
                words("pool_make_as_one").withArg("used", preview.usedBytes()).withArg("free", preview.freeBytes()),
                words("pool_make_keeps"), joined().protects());
            Microcopy becomes = preview.group() == null ? words("pool_make_becomes_new")
                : preview.inner().isEmpty() ? words("pool_make_becomes").withArg("group",
                    String.valueOf(preview.group()))
                : words("pool_make_becomes_inner").withArg("group", String.valueOf(preview.group()))
                    .withArg("inner", String.join(", ", preview.inner().stream().map(String::valueOf).toList()));
            Map<String, Object> presets = new HashMap<>();
            presets.put("drives", String.join(" ", taken));
            presets.put("reading", kept.token());
            PageFormState make = PageActions.open(request, this, server, MAKE.id(), presets)
                instanceof PageActions.Form form ? form.state() : null;
            boolean all = !taken.isEmpty() && taken.size() == free.size();
            return new MakePoolView.Drives(read, words("pool_make_read_at").withArg("at", kept.readAt()),
                ticked(pageUrl, free, all ? List.of() : free), drives, taken.size(),
                taken.isEmpty() ? "none" : all ? "all" : "some", pool, folders,
                becomes,
                preview.conflicts() > 0 ? words("pool_page_on_two_drives_line").withArg("count", preview.conflicts())
                    : null,
                preview.loose() > 0 ? words("pool_page_in_no_folder_line").withArg("count", preview.loose()) : null,
                make, cancel);
        }
    }
}
