package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.SystemCard;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerRestart;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.hohenheim.server.host.system.SystemHeld;
import be.elevenways.hohenheim.server.host.system.SystemKept;
import be.elevenways.hohenheim.server.host.system.SystemOutcome;
import be.elevenways.hohenheim.server.host.system.SystemRehearsal;
import be.elevenways.hohenheim.server.host.system.SystemState;
import be.elevenways.hohenheim.server.host.system.SystemStory;
import be.elevenways.hohenheim.server.host.system.SystemSummary;
import be.elevenways.hohenheim.server.host.system.SystemUpdates;
import be.elevenways.hohenheim.server.host.system.SystemWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.RecordTabPart;
import be.elevenways.zenit.common.live.Live;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.live.LiveRead;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.live.LiveReads;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.plumage.component.StateProgress;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A server's System tab (board FO282): what of its own operating system waits, what installing it does to the apps
 * before anybody presses, the install going on, and what happened lately, all from what is stored.
 *
 * AIDEV-NOTE: only {@link #EFFECTS} asks the machine, after the page stands. A server never read, one whose packages
 * cannot be read and one whose last ask came to nothing are never "up to date". Localized content: none, a package's
 * line about itself is the machine's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemTab implements RecordTab.Rendered<Row> {

    /** The operations an install or a repair is the run of. */
    private static final Set<Identifier> STARTS = Set.of(SystemOperations.INSTALL.id(), SystemOperations.REPAIR.id(),
        SystemOperations.RESTORE_DATABASE.id());
    /** How many updates of a kind show before "Show the others". */
    private static final int FIRST = 5;
    /** How many installs and changes the tab lists. */
    private static final int LISTED = 9;

    private static final RecordTabPart TAB_PART = new RecordTabPart(HohenheimSlugs.HOSTS, HohenheimSlugs.Tab.SYSTEM);

    /** The tab's content, heard on its own machine and its own record; a managed server's on what that server tells. */
    public static final LiveRead<String, SystemCard> PART =
        LiveRead.of(HohenheimIds.id("server_system"), String.class, SystemCard.class).heard(part ->
            SystemTab.TAB_PART.heard(part, at -> {
                Row server = serverOf(at.key());
                return server == null ? List.of() : List.of(LiveFeed.keyed(AccessContext::actsAsPerson,
                    ServerMachines.keyOf(server), SystemUpdateRunModel.MODEL_ID, ServerSystemModel.MODEL_ID),
                    LiveFeed.keyed(AccessContext::actsAsPerson, at.key(), HostModel.MODEL_ID));
            }));

    /** What an install would do, rehearsed by the server now; its parameter {@code server,choice}. */
    public static final LiveRead<String, SystemCard.InstallEffects> EFFECTS =
        LiveRead.of(HohenheimIds.id("server_system_effects"), String.class, SystemCard.InstallEffects.class)
            .heard(asked -> List.of(LiveFeed.keyed(AccessContext::actsAsPerson, asked,
                HohenheimIds.id("server_system_effects"))));

    private static final PanelAction<Row> CHECK = PanelAction.<Row, Microcopy>placesRun(SystemOperations.CHECK,
            ActionPlacement.ROW)
        .startedRunOpens(Row.class, SystemTab::tabOf).finishedRunOpens(Row.class, SystemTab::tabOf)
        .label(words("look_for_updates")).style(ActionStyle.DEFAULT).build();

    private static final PanelAction<Row> INSTALL = PanelAction.<Row, Microcopy>placesRun(SystemOperations.INSTALL,
            ActionPlacement.ROW)
        .startedRunOpens(Row.class, SystemTab::tabOf).finishedRunOpens(Row.class, SystemTab::tabOf)
        // Each button is its own choice and names no package, and what it does stands above it: the tab posts it with
        // no dialog between (cms/system-press). Never a preset: a typed input does not travel to a managed server.
        .perItem(SystemOperations.CHOICE.getInputName())
        .fixed((server, request) -> Collections.singletonMap(SystemOperations.PACKAGE.getInputName(), null))
        .label(words("step_install")).style(ActionStyle.PRIMARY)
        .confirmation(ConfirmationSpec.builder().title(words("step_install")).confirmLabel(words("step_install"))
            .build())
        .build();

    private static final PanelAction<Row> REPAIR = PanelAction.<Row, Microcopy>placesRun(SystemOperations.REPAIR,
            ActionPlacement.ROW)
        .startedRunOpens(Row.class, SystemTab::tabOf).finishedRunOpens(Row.class, SystemTab::tabOf)
        .label(words("repair_now")).style(ActionStyle.PRIMARY).build();

    private static final PanelAction<Row> RESTORE = PanelAction.<Row, Microcopy>placesRun(
            SystemOperations.RESTORE_DATABASE, ActionPlacement.ROW)
        .startedRunOpens(Row.class, SystemTab::tabOf).finishedRunOpens(Row.class, SystemTab::tabOf)
        .label(words("put_copy_back")).style(ActionStyle.DESTRUCTIVE_OUTLINE)
        .confirmation(ConfirmationSpec.verb(words("put_copy_back"), words("choice_database"), ActionStyle.DESTRUCTIVE))
        .dynamicConfirmation(SystemTab::restoreDialog)
        .build();

    private static final PanelAction<Row> NIGHTLY = PanelAction.<Row, Microcopy>placesToasting(
            SystemOperations.SET_NIGHTLY, ActionPlacement.ROW, said -> said)
        .label(words("nightly"))
        .confirmation(ConfirmationSpec.builder().title(words("nightly")).body(words("nightly_help"))
            .confirmLabel(words("nightly")).build())
        .style(ActionStyle.OUTLINE)
        .build();

    private static final PanelAction<Row> RESTART = ServerRestartActions.placed();

    /**
     * What the card is drawn from, wherever its server lives.
     *
     * @param apps how many of its apps come back after a restart, null for a managed server's, which is not told
     * @param kept the operation runs of its installs this install still keeps
     */
    private record Seen(@NonNull PanelRequest request, @NonNull Row server, @NonNull String name,
                        SystemHeld.@NonNull View view, @Nullable Integer apps, @NonNull Set<Long> kept) {

        @NonNull String text(@NonNull Microcopy words) {
            return this.request.access().text(words);
        }

        @NonNull Microcopy named(@NonNull String key) {
            return words(key).withArg("server", this.name);
        }
    }

    /** Serves the tab's reads; called once by HohenheimHandlers. */
    public static void registerParts() {
        LiveReads.serve(PART, TAB_PART::page, (access, part) -> {
            RecordTabPart.Opened opened = TAB_PART.open(access, part);
            if (!(opened.record() instanceof Row server)) {
                throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "No such system tab");
            }
            return read(opened.request(), server);
        });
        LiveReads.serve(EFFECTS, SystemTab::effectsRead);
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("server_system"); }
    @Override public @NonNull Microcopy label() { return words("system_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SYSTEM; }
    @Override public @NonNull Icon icon() { return Icon.of("cubes"); }
    @Override public boolean servesHeld() { return true; }
    @Override public boolean servesSilentHeld() { return true; }
    @Override public @NonNull List<PanelAction<Row>> actions() {
        return List.of(CHECK, INSTALL, REPAIR, RESTORE, NIGHTLY, RESTART);
    }

    static @NonNull String tabOf(@NonNull Row server) {
        return HohenheimSlugs.Tab.SYSTEM;
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SYSTEM_UPDATES.of(key);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.SYSTEM_UPDATES, nameOf(server)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("part", LiveReads.at(PART, TAB_PART.parameter(request.panelSlug(), keyOf(server), 1),
            () -> read(request, server)));
        return new RenderTemplateResult(HohenheimTemplateIds.SERVER_SYSTEM, vars);
    }

    static @NonNull String keyOf(@NonNull Row server) {
        return server instanceof HeldRow held ? held.listKey() : String.valueOf((Object) server.get(HostModel.ID));
    }

    /** @return the server a key names, this install's or one it manages; null for none */
    private static @Nullable Row serverOf(@NonNull String key) {
        Integer id = RawValues.parsedInt(key);
        return id != null ? Models.get(HostModel.class).findById(id)
            : ClusterLists.byKey(Models.get(HostModel.class), HostModel.MODEL_ID).get(key);
    }

    /** @return its name; a managed server's own machine by the name of that server */
    static @NonNull String nameOf(@NonNull Row server) {
        return nameOf(server, HostModel.localHostId());
    }

    /** {@link #nameOf(Row)} for a caller naming many servers, which reads this server's own record once. */
    static @NonNull String nameOf(@NonNull Row server, int controllerId) {
        if (!(server instanceof KeptRow held)) {
            return ServerPrograms.nameOf(server, controllerId);
        }
        HeldRecords.Holder holder = ClusterLists.holderOf(held);
        return holder != null && ServerMachines.LOCAL.equals(ServerMachines.keyOf(held)) ? holder.name()
            : held.title();
    }

    static @NonNull SystemCard read(@NonNull PanelRequest request, @NonNull Row server) {
        String name = nameOf(server);
        if (!(server instanceof KeptRow held)) {
            SystemHeld.View view = SystemHeld.of(server);
            return card(new Seen(request, server, name, view, ServerRestart.returning(server).count(), kept(view)));
        }
        try {
            return card(new Seen(request, server, name, SystemHeld.of(held, request.access()), null, Set.of()));
        } catch (DomainRefusal | Violations silent) {
            return silent(request, held, name);
        }
    }

    /** @return the operation runs of these installs that are kept here still, read at once */
    private static @NonNull Set<Long> kept(SystemHeld.@NonNull View view) {
        List<Long> pressed = view.runs().stream().map(SystemHeld.Run::operationRun).filter(Objects::nonNull).toList();
        return pressed.isEmpty() ? Set.of() : Models.get(OperationRunModel.class).find().noCache()
            .where(OperationRunModel.ID.in(pressed)).all().stream().map(run -> run.get(OperationRunModel.ID))
            .collect(Collectors.toSet());
    }

    /**
     * @return the tab of a managed server that cannot be asked: when it last answered, and what its record last told
     *         as that and no more
     */
    private static @NonNull SystemCard silent(@NonNull PanelRequest request, @NonNull KeptRow held,
                                              @NonNull String name) {
        SystemSummary told = held.readable() ? SystemSummary.of(held) : null;
        if (told != null && told.restarting() != null) {
            return onlySaying(null, new SystemCard.Verdict("restarting", "rotate", BadgeVariant.INFO,
                request.access().text(words("verdict_restarting").withArg("server", name)), request.access().text(
                    words("verdict_restarting_under").withArg("at", told.restarting())), null, null,
                SystemCard.Proof.PLAIN, null));
        }
        List<Microcopy> last = new ArrayList<>();
        if (told != null && told.restart()) {
            last.add(words("list_restart"));
        }
        if (told != null && told.security() > 0) {
            last.add(words("list_security").withArg("count", told.security()));
        }
        HeldRecords.Holder holder = ClusterLists.holderOf(held);
        List<String> under = new ArrayList<>();
        if (holder != null && holder.lastSeen() != null) {
            under.add(request.access().text(words("silent_since").withArg("at", holder.lastSeen())));
        }
        if (!last.isEmpty()) {
            under.add(request.access().text(words("silent_told").withArg("what", String.join(", ",
                last.stream().map(request.access()::text).toList()))));
        }
        return onlySaying(holder == null ? null : LinkedServerParts.checkButton(request, holder.key(),
            words("look_again"), CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, keyOf(held),
                HohenheimSlugs.Tab.SYSTEM).toUrl()),
            new SystemCard.Verdict("silent", "circle-question", BadgeVariant.WARNING,
                request.access().text(words("verdict_silent").withArg("server", name)), String.join(" ", under), null,
                null, SystemCard.Proof.PLAIN, null));
    }

    /** @return the tab of a server of which nothing more is said than this */
    private static @NonNull SystemCard onlySaying(@Nullable InvokeActionState check,
                                                  SystemCard.@NonNull Verdict verdict) {
        return onlySaying(check, verdict, List.of());
    }

    private static @NonNull SystemCard onlySaying(@Nullable InvokeActionState check,
                                                  SystemCard.@NonNull Verdict verdict,
                                                  @NonNull List<SystemCard.Note> notes) {
        return new SystemCard(check, verdict, null, notes, null, List.of(), null, "", List.of());
    }

    /** @return what of the machine's own services failed at its start, and what stays away at the next */
    private static @NonNull List<SystemCard.Note> services(@NonNull Seen seen) {
        List<SystemCard.Note> notes = new ArrayList<>();
        List<String> failed = seen.view().failed();
        if (!failed.isEmpty()) {
            notes.add(new SystemCard.Note("failed", seen.text(seen.named("note_failed").withArg("count", failed.size())),
                seen.text(words("note_failed_detail").withArg("services", String.join(", ", failed)))));
        }
        List<MachineServices.Stays> stays = seen.view().stays();
        if (stays != null && !stays.isEmpty()) {
            notes.add(new SystemCard.Note("stays", seen.text(words("note_stays")),
                seen.text(Objects.requireNonNull(MachineServices.sentence(seen.name(), stays)))));
        }
        return notes;
    }

    private static @NonNull SystemCard card(@NonNull Seen seen) {
        Instant restarting = seen.view().restarting();
        if (restarting != null) {
            return onlySaying(null, plain(seen, "restarting", "rotate", BadgeVariant.INFO,
                seen.named("verdict_restarting"), seen.text(words("verdict_restarting_under")
                    .withArg("at", restarting)), null, null, null));
        }
        SystemState state = seen.view().state();
        SystemState.Packages packages = state == null ? null : state.packages();
        SystemHeld.Run going = seen.view().runs().stream().filter(run -> run.outcome() == SystemOutcome.RUNNING)
            .findFirst().orElse(null);
        SystemHeld.Run ended = going != null ? null : endedSince(seen.view());
        if (ended != null && !tried(seen.view(), ended)) {
            // Its server is being read again: what the reading before it says waits may just have gone in.
            going = ended;
        } else if (ended != null && packages != null) {
            packages = packages.without(wentIn(ended));
        }
        if (going == null && seen.view().rereading()) {
            return onlySaying(action(seen, CHECK, null, null), rereading(seen), services(seen));
        }
        SystemCard.Verdict verdict = going != null ? null : verdict(seen, state, packages);
        // A system no package manager here speaks for has no updates to look for; the day's own reading goes on.
        boolean unreadable = state != null && packages == null && state.os() != null;
        return new SystemCard(unreadable ? null : action(seen, CHECK, null, null), verdict,
            going == null ? null : running(seen, going),
            going != null ? List.of() : notes(seen, state, packages, Objects.requireNonNull(verdict)),
            // Nothing goes in at night where the packages cannot be read, so no switch claims it.
            (state == null ? SystemWords.notOurs(seen.view().trouble()) : packages == null) ? null : nightly(seen),
            going != null || packages == null ? List.of() : groups(seen, packages, verdict),
            going != null || packages == null ? null : CmsRoutes.subpage(seen.request().panelSlug(),
                HohenheimSlugs.HOSTS, keyOf(seen.server()), ServerPackagesPage.SLUG).toUrl(),
            packages == null ? "" : seen.text(words("all_installed").withArg("count", packages.installed())),
            going != null ? List.of() : lately(seen, packages));
    }

    /** @return the newest install when its server was not read since it ended, null otherwise */
    private static SystemHeld.@Nullable Run endedSince(SystemHeld.@NonNull View view) {
        SystemHeld.Run newest = view.runs().stream().filter(run -> run.outcome() != SystemOutcome.SKIPPED)
            .findFirst().orElse(null);
        return newest == null || newest.endedAt() == null || newest.outcome() == SystemOutcome.NOT_STARTED
            || view.readAt() != null && !view.readAt().isBefore(newest.endedAt()) ? null : newest;
    }

    /** @return whether its server was asked since, which then came to nothing */
    private static boolean tried(SystemHeld.@NonNull View view, SystemHeld.@NonNull Run ended) {
        return view.triedAt() != null && !view.triedAt().isBefore(Objects.requireNonNull(ended.endedAt()));
    }

    /** @return the packages known to have gone in; none of an install whose end leaves that open */
    private static @NonNull Set<String> wentIn(SystemHeld.@NonNull Run ended) {
        if (ended.outcome() != SystemOutcome.OK && ended.outcome() != SystemOutcome.PART) {
            return Set.of();
        }
        Set<String> names = new HashSet<>(ended.packages());
        ended.story().failed().forEach(left -> names.remove(left.name()));
        ended.story().left().forEach(left -> names.remove(left.name()));
        return names;
    }

    /** @return what stands of a server that started after its last reading, which is said of no present state */
    private static SystemCard.@NonNull Verdict rereading(@NonNull Seen seen) {
        SystemHeld.View view = seen.view();
        String under = seen.text(words("verdict_rereading_under").withArg("at", Objects.requireNonNull(view.readAt())));
        return plain(seen, "rereading", "rotate", BadgeVariant.INFO, seen.named("verdict_rereading"),
            view.trouble() == null || view.triedAt() == null ? under : under + " " + seen.text(words("unread_silent")
                .withArg("at", view.triedAt()).withArg("cause", SystemWords.reason(view.trouble()))), null, null, null);
    }

    private static SystemCard.@NonNull Verdict verdict(@NonNull Seen seen, @Nullable SystemState state,
                                                       SystemState.@Nullable Packages packages) {
        SystemHeld.View view = seen.view();
        if (state == null && SystemWords.notOurs(view.trouble())) {
            return plain(seen, "not-ours", "circle-question", BadgeVariant.SECONDARY, seen.named("verdict_not_ours"),
                seen.text(words("verdict_not_ours_under")), null, null, null);
        }
        if (state == null) {
            return plain(seen, "unread", "circle-question", BadgeVariant.WARNING, seen.named("verdict_unread"),
                seen.text(view.trouble() == null || view.triedAt() == null ? words("verdict_unread_under")
                    : words("unread_silent").withArg("at", view.triedAt())
                        .withArg("cause", SystemWords.reason(view.trouble()))), null, null, null);
        }
        String under = under(seen, state);
        if (packages == null) {
            return plain(seen, "unreadable", "circle-question", BadgeVariant.SECONDARY,
                state.os() == null ? seen.named("verdict_unreadable")
                    : seen.named("verdict_unreadable_system").withArg("system", systemOf(state)), under, null, null,
                null);
        }
        if (!packages.broken().isEmpty()) {
            return plain(seen, "broken", "triangle-exclamation", BadgeVariant.DESTRUCTIVE, seen.named(
                SystemWords.interrupted(packages.broken()) ? "verdict_interrupted" : "verdict_broken"),
                seen.text(SystemWords.broken(packages.broken())), action(seen, REPAIR, null, null),
                packages.copy() == null ? null : action(seen, RESTORE, null, null), null);
        }
        int security = packages.security().size();
        if (security > 0) {
            return plain(seen, "waiting", "shield-halved", BadgeVariant.WARNING, words("verdict_waiting")
                .withArg("count", security), under, action(seen, INSTALL, SystemUpdates.Choice.SECURITY,
                    words("install_security").withArg("count", security)), null,
                effects(seen, SystemUpdates.Choice.SECURITY));
        }
        if (state.restartNeeded()) {
            return plain(seen, "restart", "power-off", BadgeVariant.WARNING, seen.named("verdict_restart"),
                seen.text(restart(state)) + (seen.apps() == null || seen.apps() == 0 ? ""
                    : " " + seen.text(words("restart_apps").withArg("count", seen.apps()))),
                action(seen.request(), seen.server(), RESTART, null, null, ActionStyle.PRIMARY), null, null);
        }
        if (view.trouble() != null || !packages.sources().isEmpty()) {
            return plain(seen, "partly", "circle-question", BadgeVariant.WARNING, seen.named("verdict_partly"), under,
                null, null, null);
        }
        return plain(seen, packages.updates().isEmpty() ? "fine" : "others", "circle-check", BadgeVariant.SUCCESS,
            packages.updates().isEmpty() ? seen.named("verdict_fine") : words("verdict_no_security"), under, null,
            null, null);
    }

    private static SystemCard.@NonNull Verdict plain(@NonNull Seen seen, @NonNull String key, @NonNull String icon,
                                                     @NonNull BadgeVariant variant, @NonNull Microcopy title,
                                                     @NonNull String under, @Nullable InvokeActionState action,
                                                     @Nullable InvokeActionState second,
                                                     @Nullable Live<SystemCard.InstallEffects> effects) {
        return new SystemCard.Verdict(key, icon, variant, seen.text(title), under, action, second,
            SystemCard.Proof.PLAIN, effects);
    }

    /** @return the action as this viewer is offered it on the tab, null when not; its label the given one */
    private static @Nullable InvokeActionState action(@NonNull Seen seen, @NonNull PanelAction<Row> action,
                                                      SystemUpdates.@Nullable Choice choice,
                                                      @Nullable Microcopy label) {
        return action(seen.request(), seen.server(), action, choice, label, null);
    }

    private static @Nullable InvokeActionState action(@NonNull PanelRequest request, @NonNull Row server,
                                                      @NonNull PanelAction<Row> action,
                                                      SystemUpdates.@Nullable Choice choice, @Nullable Microcopy label,
                                                      @Nullable ActionStyle style) {
        InvokeActionState offered = CmsSupport.tabAction(request, action, HohenheimSlugs.HOSTS, server,
            HohenheimSlugs.Tab.SYSTEM, choice == null ? null : choice.key(), CmsRoutes.subpage(request.panelSlug(),
                HohenheimSlugs.HOSTS, keyOf(server), HohenheimSlugs.Tab.SYSTEM).toUrl());
        return offered == null ? null : new InvokeActionState(offered.id(), Objects.requireNonNullElse(label,
            offered.label()), Icon.NONE, Objects.requireNonNullElse(style, offered.style()), offered.target(),
            action == INSTALL ? null : offered.confirmation(), offered.description(), offered.disabledReason(),
            offered.menuGroup(), offered.repeats());
    }

    private static @NonNull Microcopy restart(@NonNull SystemState state) {
        if (!state.kernelWaits()) {
            return words("verdict_restart_asked");
        }
        String newest = String.valueOf(state.newest());
        String kernel = String.valueOf(state.kernel());
        boolean told = !SystemWords.kernel(newest).equals(SystemWords.kernel(kernel));
        return words("verdict_restart_kernel").withArg("newest", told ? SystemWords.kernel(newest) : newest)
            .withArg("kernel", told ? SystemWords.kernel(kernel) : kernel);
    }

    /** @return the server's system by its name and number: "Debian 13" of "Debian GNU/Linux 13 (trixie)" */
    private static @NonNull String systemOf(@NonNull SystemState state) {
        return state.os() == null ? "Linux" : state.os().replace(" GNU/Linux", "").replaceAll(" \\([^)]*\\)$", "");
    }

    /** @return "Debian 13, kernel 6.12.94. Looked for updates 2026-12-28 20:04." */
    private static @NonNull String under(@NonNull Seen seen, @NonNull SystemState state) {
        Instant read = Objects.requireNonNull(seen.view().readAt());
        return seen.text((state.kernel() == null ? words("under_plain") : words("under").withArg("kernel",
            SystemWords.kernel(state.kernel()))).withArg("system", systemOf(state)).withArg("at", read));
    }

    private static @NonNull List<SystemCard.Note> notes(@NonNull Seen seen, @Nullable SystemState state,
                                                        SystemState.@Nullable Packages packages,
                                                        SystemCard.@NonNull Verdict verdict) {
        List<SystemCard.Note> notes = new ArrayList<>(services(seen));
        SystemHeld.View view = seen.view();
        if (state != null && view.trouble() != null && view.triedAt() != null) {
            notes.add(new SystemCard.Note("silent", seen.text(words("note_silent")), seen.text(
                words("note_silent_detail").withArg("at", view.triedAt())
                    .withArg("cause", SystemWords.reason(view.trouble())))));
        }
        SystemHeld.Run last = view.runs().stream().findFirst().orElse(null);
        if (last != null && last.startedAt() != null && last.outcome().trouble() && !verdict.key().equals("broken")
                && (last.outcome() == SystemOutcome.PART || !verdict.key().equals("fine"))) {
            String key = switch (last.outcome()) {
                case FULL, PART, INTERRUPTED, UNKNOWN -> "last_" + last.outcome().key();
                default -> "last_wrong";
            };
            notes.add(new SystemCard.Note("last", seen.text(words(key).withArg("at", last.startedAt())),
                String.join(" ", outcomeOf(seen, last))));
        }
        if (packages != null && !packages.sources().isEmpty()) {
            notes.add(new SystemCard.Note("source", seen.text(words("note_source")),
                String.join(" ", packages.sources()).strip()));
        }
        if (state != null && state.restartNeeded() && !verdict.key().equals("restart")) {
            notes.add(new SystemCard.Note("restart", seen.text(words("note_restart")), seen.text(restart(state))));
        }
        return notes;
    }

    private static SystemCard.@NonNull Nightly nightly(@NonNull Seen seen) {
        InvokeActionState press = action(seen, NIGHTLY, null, null);
        return new SystemCard.Nightly(seen.view().nightly(), press == null || press.disabledReason() != null ? ""
            : press.target().toString(), seen.view().nightlyAt().toString(), seen.text(seen.named("nightly_note")),
            SystemCard.Proof.PLAIN);
    }

    private static @NonNull ConfirmationSpec restoreDialog(@NonNull Row server) {
        SystemState state = server instanceof HeldRow ? null : SystemHeld.of(server).state();
        SystemState.Copy copy = state == null || state.packages() == null ? null : state.packages().copy();
        return ConfirmationSpec.verb(words("put_copy_back"), copy == null ? words("choice_database")
            : words("put_copy_back_ask").withArg("at", copy.at()).withArg("count", copy.changed().size()),
            ActionStyle.DESTRUCTIVE);
    }

    private static @NonNull List<SystemCard.WaitingGroup> groups(@NonNull Seen seen,
                                                                 SystemState.@NonNull Packages packages,
                                                                 SystemCard.@Nullable Verdict verdict) {
        List<SystemCard.WaitingGroup> groups = new ArrayList<>();
        List<SystemState.Update> security = packages.security();
        // What the sentence above them names stands first, never behind "Show the others".
        List<SystemState.Update> others = packages.others().stream().sorted(Comparator.comparing(
            update -> !SystemKept.runsApps(update.name()))).toList();
        if (!security.isEmpty()) {
            groups.add(group(seen, "security", words("group_security"), security, "", null, null));
        }
        if (!others.isEmpty()) {
            List<String> away = others.stream().map(SystemState.Update::name).filter(SystemKept::runsApps).toList();
            groups.add(group(seen, "others", words("group_others"), others, away.isEmpty() ? ""
                    : seen.text((seen.apps() == null || seen.apps() == 0 ? seen.named("group_away")
                        : seen.named(others.size() == 1 ? "group_away_it" : "group_away_count")
                            .withArg("count", seen.apps()))
                        .withArg("among", words("among").withArg("count", away.size())
                        .withArg("packages", String.join(", ", away)))),
                verdict != null && verdict.key().equals("broken") ? null : action(seen.request(), seen.server(),
                    INSTALL, SystemUpdates.Choice.ALL, words(security.isEmpty() ? "install_these" : "install_all")
                        .withArg("count", packages.updates().size()), ActionStyle.OUTLINE),
                away.isEmpty() ? effects(seen, SystemUpdates.Choice.ALL) : null));
        }
        return groups;
    }

    private static SystemCard.@NonNull WaitingGroup group(@NonNull Seen seen, @NonNull String key,
                                                   @NonNull Microcopy title,
                                                   @NonNull List<SystemState.Update> waiting, @NonNull String lead,
                                                   @Nullable InvokeActionState action,
                                                   @Nullable Live<SystemCard.InstallEffects> effects) {
        List<SystemCard.WaitingUpdate> updates = waiting.stream().map(update -> new SystemCard.WaitingUpdate(
            update.name(), Objects.requireNonNullElse(update.what(), ""), update.now(), update.next(),
            update.name().startsWith("linux-image-"), update.held())).toList();
        int first = Math.min(FIRST, updates.size());
        return new SystemCard.WaitingGroup(key, seen.text(title), updates.size(), lead, action,
            SystemCard.Proof.PLAIN, effects,
            updates.subList(0, first), first == updates.size() ? List.of() : updates,
            first == updates.size() ? "" : seen.text(words("show_others").withArg("count", updates.size() - first)));
    }

    /** @return the part that asks the server what an install does, holding nothing yet */
    private static @NonNull Live<SystemCard.InstallEffects> effects(@NonNull Seen seen,
                                                                    SystemUpdates.@NonNull Choice choice) {
        return LiveReads.at(EFFECTS, keyOf(seen.server()) + "," + choice.key(), () -> null);
    }

    private static SystemCard.@NonNull InstallEffects effectsRead(@NonNull AccessContext access,
                                                                  @NonNull String asked) {
        int comma = asked.lastIndexOf(',');
        Row server = comma < 0 || !access.hasPermission(HohenheimSources.ADMIN_ACCESS) ? null
            : serverOf(asked.substring(0, comma));
        if (server == null) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "No such server");
        }
        SystemUpdates.Choice choice = SystemUpdates.Choice.ofKey(asked.substring(comma + 1));
        try {
            boolean held = server instanceof KeptRow;
            return effects(access, nameOf(server), server instanceof KeptRow kept
                ? SystemHeld.rehearsal(kept, choice, null, access) : SystemUpdates.rehearse(server, choice, null),
                held ? null : ServerRestart.returning(server).count());
        } catch (SystemUpdates.NotAnswered silent) {
            return new SystemCard.InstallEffects(List.of(), access.text(words("effects_silent").withArg("cause",
                SystemWords.reason(String.valueOf(silent.getMessage())))));
        } catch (DomainRefusal | Violations silent) {
            return new SystemCard.InstallEffects(List.of(), access.text(words("effects_silent").withArg("cause",
                words("why_no_answer"))));
        }
    }

    private static SystemCard.@NonNull InstallEffects effects(@NonNull AccessContext access, @NonNull String name,
                                                       @NonNull SystemRehearsal rehearsal, @Nullable Integer apps) {
        List<SystemCard.Effect> lines = new ArrayList<>();
        if (rehearsal.takes().isEmpty()) {
            lines.add(new SystemCard.Effect("circle-info", access.text(words("effects_nothing"))));
        } else if (apps == null || apps > 0) {
            String key = rehearsal.appsAway().isEmpty() ? "effects_apps_stay" : "effects_apps_away";
            lines.add(new SystemCard.Effect("cubes", access.text((apps == null ? words(key + "_any")
                : words(key).withArg("count", apps)).withArg("server", name))));
        }
        if (!rehearsal.again().isEmpty()) {
            lines.add(new SystemCard.Effect("rotate", access.text(words("effects_again").withArg("server", name)
                .withArg("count", rehearsal.again().size()))));
        }
        if (rehearsal.restartAfter()) {
            lines.add(new SystemCard.Effect("power-off", access.text(words("effects_restart_kernel")
                .withArg("server", name).withArg("kernel", SystemWords.kernel(String.valueOf(rehearsal.kernel()))))));
        }
        rehearsal.rooms().forEach(room -> lines.add(new SystemCard.Effect("hard-drive",
            access.text(SystemWords.room(room)))));
        rehearsal.left().forEach(left -> lines.add(new SystemCard.Effect("circle-info",
            access.text(words("effects_left").withArg("cause", SystemWords.left(left))))));
        return new SystemCard.InstallEffects(lines, null);
    }

    private static SystemCard.@NonNull Running running(@NonNull Seen seen, SystemHeld.@NonNull Run run) {
        SystemStory story = run.story();
        boolean mends = run.packages().isEmpty();
        List<String> order = mends ? List.of("mend", "read") : List.of("mend", "fetch", "install", "again", "read");
        int at = run.outcome() != SystemOutcome.RUNNING ? order.size() - 1
            : story.step() == null ? 0 : Math.max(0, order.indexOf(story.step()));
        List<SystemCard.Step> steps = new ArrayList<>();
        for (int i = 0; i < order.size(); i++) {
            String key = order.get(i);
            String meta = switch (key) {
                case "fetch" -> i > at || story.total() == 0 ? "" : seen.text((story.bytes() == null
                    ? words("done_fetched_unsized") : words("done_fetched").withArg("bytes", story.bytes()))
                    .withArg("count", story.total()));
                case "install" -> i != at || story.at() == 0 ? "" : seen.text(words("installing")
                    .withArg("at", story.at()).withArg("total", story.total())
                    .withArg("packages", String.join(", ", story.now())));
                default -> "";
            };
            steps.add(new SystemCard.Step(key, seen.text(words("step_" + key)), meta,
                i < at ? "circle-check" : i == at ? "rotate" : "hourglass-half",
                i < at ? BadgeVariant.SUCCESS : i == at ? BadgeVariant.INFO : BadgeVariant.OUTLINE,
                i < at ? StateProgress.DONE : i == at ? StateProgress.IN_PROGRESS : StateProgress.NOT_STARTED,
                seen.text(words(i < at ? "state_done" : i == at ? "state_going" : "state_waits"))));
        }
        String title = mends ? "running_mend" : SystemUpdates.Choice.SECURITY.key().equals(run.choice())
            ? "running_security" : "running_all";
        String lead = "";
        if (!mends && (seen.apps() == null || seen.apps() > 0)) {
            String key = run.packages().stream().anyMatch(SystemKept::runsApps) ? "effects_apps_away"
                : "effects_apps_stay";
            lead = seen.text((seen.apps() == null ? words(key + "_any") : words(key).withArg("count", seen.apps()))
                .withArg("server", seen.name()));
        }
        return new SystemCard.Running(seen.text(seen.named(title).withArg("count", run.packages().size())), lead,
            seen.server() instanceof HeldRow ? seen.text(words("as_it_stood").withArg("at", Now.instant())) : "",
            runningUrl(seen, run), steps);
    }

    /**
     * @return the page of the run here of an install going on: for a managed server's, whose own number means nothing
     *         here, the run that carries this reader's press there; null for none
     */
    private static @Nullable String runningUrl(@NonNull Seen seen, SystemHeld.@NonNull Run run) {
        if (!(seen.server() instanceof HeldRow held)) {
            return runUrl(seen, run);
        }
        OperationRun open = OperationRuns.openFor(SystemOperations.INSTALL.subjectType(), held.listKey(),
            seen.request().access());
        return open == null || open.operation() == null || !STARTS.contains(open.operation().id()) ? null
            : CmsRoutes.operationRun(seen.request().panelSlug(), HohenheimSlugs.HOSTS, open.id()).toUrl();
    }

    /** @return the page of the press an install came from, null for a night's and one no longer kept here */
    private static @Nullable String runUrl(@NonNull Seen seen, SystemHeld.@NonNull Run run) {
        return run.operationRun() == null || !seen.kept().contains(run.operationRun()) ? null
            : CmsRoutes.operationRun(seen.request().panelSlug(), HohenheimSlugs.HOSTS, run.operationRun()).toUrl();
    }

    /** @return the newest installs of Hohenheim's and changes by other hands, in one list by time */
    private static @NonNull List<SystemCard.Past> lately(@NonNull Seen seen, SystemState.@Nullable Packages packages) {
        List<Map.Entry<SystemCard.Past, Instant>> past = new ArrayList<>();
        for (SystemHeld.Run run : seen.view().runs()) {
            if (run.startedAt() == null || run.outcome() == SystemOutcome.RUNNING) {
                continue;
            }
            List<String> said = new ArrayList<>();
            said.add((run.askedBy() != null ? run.askedBy() : seen.text(words(
                SystemUpdates.Trigger.NIGHTLY.key().equals(run.trigger()) ? "past_night" : "past_pressed"))) + ".");
            said.addAll(outcomeOf(seen, run));
            run.story().left().forEach(left -> said.add(seen.text(SystemWords.left(left)) + "."));
            int in = run.story().total() - run.story().failed().size();
            Microcopy title = run.outcome() == SystemOutcome.OK && in > 0 ? words("past_title").withArg("count", in)
                : words("past_named").withArg("choice", words("choice_" + run.choice()));
            past.add(Map.entry(new SystemCard.Past(seen.text(title.withArg("at", run.startedAt())),
                run.outcome() == SystemOutcome.UNKNOWN ? seen.text(words("past_unknown"))
                    : run.outcome().trouble() ? seen.text(words("past_wrong")) : "",
                run.outcome() == SystemOutcome.UNKNOWN ? BadgeVariant.WARNING : BadgeVariant.DESTRUCTIVE,
                String.join(" ", said),
                runUrl(seen, run)), run.startedAt()));
        }
        for (SystemState.Change change : packages == null ? List.<SystemState.Change>of() : packages.changes()) {
            if (change.at() == null) {
                continue;
            }
            int older = change.older().size();
            boolean back = older > 0 && older == change.count();
            String by = seen.text(seen.named(change.itself() ? "past_itself" : "past_hand"))
                + (older == 0 || back ? "" : ". " + seen.text(words("past_older_some").withArg("count", older)));
            past.add(Map.entry(new SystemCard.Past(seen.text(words(back ? "past_older" : "past_title")
                .withArg("at", change.at()).withArg("count", change.count())),
                change.error() == null ? "" : seen.text(words("past_wrong")), BadgeVariant.DESTRUCTIVE,
                change.error() == null ? by : change.error().strip() + ". " + by, null), change.at()));
        }
        return past.stream().sorted(Map.Entry.<SystemCard.Past, Instant>comparingByValue(
            Comparator.reverseOrder())).limit(LISTED).map(Map.Entry::getKey).toList();
    }

    /** @return what came of an install in sentences: how it ended, what lacked room, went wrong or stays down */
    private static @NonNull List<String> outcomeOf(@NonNull Seen seen, SystemHeld.@NonNull Run run) {
        List<String> said = new ArrayList<>();
        if (run.outcome() != SystemOutcome.OK) {
            said.add(sentence(seen.text(SystemWords.ended(run.outcome(), run.reason()))));
        }
        run.story().rooms().forEach(room -> said.add(sentence(seen.text(SystemWords.room(room)))));
        run.story().failed().forEach(left -> said.add(seen.text(SystemWords.left(left)) + "."));
        run.story().down().forEach(service -> said.add(seen.text(words("stays_down").withArg("service", service))));
        return said;
    }

    /** @return the words as a sentence of their own; one that starts with a package's name stays as it is spelled */
    private static @NonNull String sentence(@NonNull String words) {
        return words.isEmpty() ? "" : Character.toUpperCase(words.charAt(0)) + words.substring(1)
            + (words.endsWith(".") ? "" : ".");
    }
}
