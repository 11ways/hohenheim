package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstallMediaFetchState;
import be.elevenways.hohenheim.instance.InstallMediaFetchView;
import be.elevenways.hohenheim.instance.InstallMediaView;
import be.elevenways.hohenheim.instance.InstallMediumView;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstallMediaFetchModel;
import be.elevenways.hohenheim.server.instance.InstallMedia;
import be.elevenways.hohenheim.server.instance.InstallMediaFetches;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.server.page.RecordTabPart;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.live.LiveRead;
import be.elevenways.zenit.common.orm.model.ModelChanges;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.live.LiveReads;
import be.elevenways.zenit.server.live.LiveServer;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;

/**
 * Install media tab on an Incus host: the ISO volumes of its managed pool (LIVE
 * daemon truth, the store the cdrom device rows reference by name), the stored state of
 * the background fetches (InstallMediaFetches), a fetch-from-URL form and per-medium delete. Hidden and 404d on Docker
 * hosts -- their daemon has no ISO volume to hold (the devices-tab hide-AND-enforce shape).
 */
public final class HostMediaTab implements RecordTab.Rendered<Row> {

    /**
     * An upload into or a delete from a host's pool ended: the daemon holds the media, so no model write announces
     * it. Announced keyed by the host ({@link #poolChanged}).
     */
    private static final @NonNull Identifier POOL = HohenheimIds.id("install_media_pool");

    /**
     * The tab's media and fetches as one live part, its parameter {@code panel,serverId,page}: heard on its own host's
     * fetch rows and pool changes, never another host's, a piece of the host's Install media subpage, read again
     * through the panel's gate and this tab's own for the reader, so a fetch's progress, its end and an upload redraw
     * the part alone and never the fetch and upload forms beside it.
     */
    public static final LiveRead<String, InstallMediaView> PART =
        LiveRead.of(HohenheimIds.id("install_media"), String.class, InstallMediaView.class)
            .heard(part -> {
                RecordTabPart.At at = HostMediaTab.TAB_PART.at(part);
                return at == null ? List.of() : List.of(LiveFeed.keyed(
                    access -> access.hasPermission(HohenheimSources.MEDIA_MANAGE), at.key(),
                    InstallMediaFetchModel.MODEL_ID, POOL));
            });

    /** Where {@link #PART} lives: the Install media tab of a server record. */
    private static final RecordTabPart TAB_PART = new RecordTabPart(HohenheimSlugs.HOSTS,
        HohenheimSlugs.Tab.INSTALL_MEDIA);

    /** Serve {@link #PART}; called once by HohenheimHandlers. */
    public static void registerPart() {
        LiveReads.serve(PART, TAB_PART::page, HostMediaTab::partRead);
    }

    /** Tell the readers of one host's part that its pool changed. */
    public static void poolChanged(int serverId) {
        LiveServer.INVALIDATIONS.changed(POOL, ModelChanges.Keys.of(serverId));
    }

    /** The part's read: the panel's gate admits the reader to the servers, then this tab's gate to the host. */
    private static @NonNull InstallMediaView partRead(@NonNull AccessContext access, @NonNull String part) {
        if (!(TAB_PART.open(access, part).record() instanceof Row server)) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "No such install media tab");
        }
        return view(server);
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("server_media"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_MEDIA.of("tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.INSTALL_MEDIA; }
    @Override public @NonNull Icon icon() { return Icon.of("compact-disc"); }

    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext access) {
        return HostModel.isIncus(record);
    }

    /**
     * Managing install media is its own authority, not a use of the admin permission:
     * this gate hides the tab AND 404s the route for an admin without it, and the same
     * permission is what the three media endpoints declare.
     */
    @Override
    public @Nullable Permission requiredPermission() {
        return HohenheimSources.MEDIA_MANAGE;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        Conduit conduit = request.conduit();
        Integer serverId = server.get(HostModel.ID);
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.SERVER_MEDIA,
            server.get(HostModel.NAME)));
        vars.put("serverName", server.get(HostModel.NAME));
        // The live part's first paint; the same view is what its re-read answers.
        vars.put("part", LiveReads.at(PART, TAB_PART.parameter(request.panelSlug(), serverId, 1),
            () -> view(server)));
        vars.put("fetchTarget", HohenheimEndpoints.HOST_MEDIA_FETCH
            .with(HohenheimEndpoints.HOST_ID, serverId));
        vars.put("deleteTarget", HohenheimEndpoints.HOST_MEDIA_DELETE
            .with(HohenheimEndpoints.HOST_ID, serverId));
        // The uploader is a fetch() call, not a form post, so the template needs the URL
        // itself rather than a RouteTarget to render into an action attribute.
        vars.put("uploadUrl", HohenheimEndpoints.HOST_MEDIA_UPLOAD
            .with(HohenheimEndpoints.HOST_ID, serverId).toUrl());
        vars.put("maxIsoBytes", InstallMedia.MAX_ISO_BYTES);
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.HOST_MEDIA, vars);
    }

    /**
     * THE install-media view of one Incus host, rendered by the tab and answered by its part's re-read
     * ({@link #PART}).
     *
     * AIDEV-NOTE: the fetch lane runs in the background, so its stored rows are the only place a running
     * download, its progress or its failure reason can be read. They render here, and the tab's part
     * re-reads this view whenever one of its host's fetch rows changes instead of reloading the whole tab on a timer.
     */
    public static @NonNull InstallMediaView view(@NonNull Row server) {
        List<InstallMediumView> media = new ArrayList<>();
        String loadError = null;
        try {
            for (InstallMedia.Medium medium : new InstallMedia().listFor(server)) {
                media.add(new InstallMediumView(medium.name(),
                    medium.description() == null ? "" : medium.description(), medium.bytes()));
            }
        } catch (IOException unreachable) {
            // An unreachable daemon renders the tab with a named error instead of a 500:
            // the operator came here to manage media, and "the host did not answer" is
            // an answer about the host, not a page failure.
            Blast.log("MEDIA: listing install media of", server.get(HostModel.NAME),
                "failed -", unreachable.getMessage());
            loadError = unreachable.getMessage();
        }

        List<InstallMediaFetchView> fetches = new ArrayList<>();
        Integer serverId = server.get(HostModel.ID);
        Set<String> listed = new HashSet<>();
        for (InstallMediumView medium : media) {
            listed.add(medium.name());
        }
        for (Row fetch : InstallMediaFetches.shownFor(serverId)) {
            InstallMediaFetchState state = InstallMediaFetches.stateOf(fetch);
            // A READY ending is about its volume: once the host no longer lists it (deleted outside this tab, or
            // before the delete forgot it), "Available" would be false, so it follows the listing. An unreadable
            // listing proves nothing either way.
            if (state == InstallMediaFetchState.READY && loadError == null
                    && !listed.contains(fetch.get(InstallMediaFetchModel.NAME))) {
                continue;
            }
            Double progress = fetch.get(InstallMediaFetchModel.PROGRESS);
            fetches.add(new InstallMediaFetchView(
                fetch.get(InstallMediaFetchModel.NAME),
                state.label(),
                state.variant(),
                state.active(),
                state.active() && progress != null ? Integer.valueOf((int) Math.floor(progress * 100)) : null,
                fetch.get(InstallMediaFetchModel.ERROR)));
        }
        return new InstallMediaView(media, fetches, loadError);
    }

    /** What a medium's line in a server's read is named after its name. */
    public static final String READ_LINE = "media ";

    /**
     * The install media of these servers as their read says them, from {@link #view} (what the Install media tab
     * draws), to whoever may manage install media: each fetch shown there in flight with how far, or ended with why,
     * then each medium the pool holds ready with its size; a pool that cannot be read says so.
     *
     * @return per server key, its lines; none for a server that is not Incus
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (!access.hasPermission(HohenheimSources.MEDIA_MANAGE)) {
            return lines;
        }
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            if (!HostModel.isIncus(server)) {
                continue;
            }
            InstallMediaView view = view(server);
            List<RecordReadLines.Line> said = new ArrayList<>();
            Set<String> fetching = new HashSet<>();
            for (InstallMediaFetchView fetch : view.fetches()) {
                // A ready ending is its medium's own line below, with its size.
                if (InstallMediaFetchState.READY.label().equals(fetch.state())) {
                    continue;
                }
                Microcopy words = fetch.reason() != null
                    ? HohenheimMicrocopy.SERVER_MEDIA.of("media_line_ended").withArg("state", fetch.state())
                        .withArg("reason", fetch.reason())
                    : fetch.percent() != null
                    ? HohenheimMicrocopy.SERVER_MEDIA.of("media_line_running").withArg("state", fetch.state())
                        .withArg("percent", Percent.of(fetch.percent()))
                    : fetch.state();
                fetching.add(fetch.name());
                said.add(new RecordReadLines.Line(READ_LINE + fetch.name(), access.text(words)));
            }
            for (InstallMediumView medium : view.media()) {
                if (fetching.contains(medium.name())) {
                    continue;
                }
                Microcopy ready = medium.bytes() == null
                    ? HohenheimMicrocopy.SERVER_MEDIA.of("media_line_ready_unsized")
                    : HohenheimMicrocopy.SERVER_MEDIA.of("media_line_ready").withArg("size", medium.bytes());
                said.add(new RecordReadLines.Line(READ_LINE + medium.name(), access.text(ready)));
            }
            if (view.loadError() != null) {
                said.add(new RecordReadLines.Line("media", access.text(HohenheimMicrocopy.SERVER_MEDIA
                    .of("media_line_unreadable").withArg("reason", view.loadError()))));
            }
            if (!said.isEmpty()) {
                lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
            }
        }
        return lines;
    }
}
