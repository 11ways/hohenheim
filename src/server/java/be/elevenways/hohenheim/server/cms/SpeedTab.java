package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.host.SpeedCard;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.speed.SpeedHeld;
import be.elevenways.hohenheim.server.speed.SpeedKnown;
import be.elevenways.hohenheim.server.speed.SpeedMachines;
import be.elevenways.hohenheim.server.speed.SpeedProgram;
import be.elevenways.hohenheim.server.speed.SpeedResults;
import be.elevenways.hohenheim.server.speed.SpeedRuns;
import be.elevenways.hohenheim.server.speed.SpeedSummary;
import be.elevenways.hohenheim.server.speed.SpeedWeekly;
import be.elevenways.hohenheim.server.speed.SpeedWords;
import be.elevenways.plumage.chart.ChartMarker;
import be.elevenways.plumage.chart.ChartPoint;
import be.elevenways.plumage.chart.ChartSeries;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.bench.Disturbance;
import be.elevenways.zenit.bench.DriveMark;
import be.elevenways.zenit.bench.Fact;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.bench.ProgressListener;
import be.elevenways.zenit.bench.ReferenceTable;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.RecordTabPart;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.live.LiveRead;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.live.LiveReads;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * A server's Speed tab (board FO178 screens 1 and 3): how fast its machine is, as one live part re-read whenever a run
 * of that machine or its weekly time changes, with Measure now, Stop measuring and Change when as the operations of
 * SpeedOperations placed on it.
 *
 * AIDEV-NOTE: everything the tab says comes from the runs' stored summaries (SpeedResults, one query however many
 * servers a read names) and the program's own words and numbers; a number the program did not measure stays empty, a
 * fact it could not read says "not known", and a run's outcome is what Hohenheim saw. It names what changed between
 * two runs and never says "because", and nothing says how busy a machine is before a run: the run itself says it.
 * It reads nothing at all for a server nobody opens it for.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedTab implements RecordTab.Rendered<Row> {

    /** How many runs the list shows, newest first. */
    static final int LISTED = 20;
    /** How many of the newest runs a server's read lists. */
    static final int READ_RUNS = 5;
    /** How many runs a figure's little line holds. */
    static final int LINE = 8;

    /** The address parameter that picks the charted number. */
    public static final ParameterDefinition<String> NUMBER = HohenheimParams.SPEED_NUMBER;

    /** The tab's content as one live part, its parameter {@code panel,serverId,page}, heard on its own server only. */
    public static final LiveRead<String, SpeedCard> PART =
        LiveRead.of(HohenheimIds.id("server_speed"), String.class, SpeedCard.class)
            .heard(part -> {
                RecordTabPart.At at = SpeedTab.TAB_PART.at(part);
                return at == null ? List.of() : List.of(LiveFeed.keyed(AccessContext::actsAsPerson, at.key(),
                    SpeedRuns.CHANGED));
            });

    /** Where {@link #PART} lives: the Speed tab of a server record. */
    private static final RecordTabPart TAB_PART = new RecordTabPart(HohenheimSlugs.HOSTS, HohenheimSlugs.Tab.SPEED);

    /**
     * Measure now (screen 3): a button on the tab's heading line opening its dialog, which says the cost in the
     * program's numbers with the folder it measures in and holds the "without the disk part" choice, whose help is the
     * disk part's cost; it lands back on this tab.
     *
     * AIDEV-NOTE: a ROW action drawn on the tab (CmsSupport.tabAction), as Change when is: its dialog is the
     * confirmation, worded per record (dynamicConfirmation), over the operation's input. A carried operation's input
     * travels as posted values and takes no Computed entry, so the disk cost is the choice's static help, never a
     * sentence that comes and goes with it.
     */
    private static final PanelAction<Row> MEASURE = PanelAction.<Row, Microcopy>placesRun(SpeedOperations.MEASURE,
            ActionPlacement.ROW)
        .startedRunOpens(Row.class, SpeedTab::tabOf)
        .finishedRunOpens(Row.class, SpeedTab::tabOf)
        .label(HohenheimMicrocopy.SPEED.of("speed_measure_now"))
        .style(ActionStyle.PRIMARY)
        .confirmation(measureDialog(HohenheimMicrocopy.SPEED.of("speed_this_server"), null, null))
        .dynamicConfirmation(SpeedTab::measureDialog)
        .build();

    private static final PanelAction<Row> STOP = PanelAction.<Row, Microcopy>placesToasting(SpeedOperations.STOP,
            ActionPlacement.ROW, said -> said)
        .label(HohenheimMicrocopy.SPEED.of("speed_stop"))
        .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SPEED.of("speed_stop"),
            HohenheimMicrocopy.SPEED.of("speed_stop_note"), ActionStyle.DESTRUCTIVE))
        .build();

    private static final PanelAction<Row> CHANGE_WHEN = PanelAction.<Row, Microcopy>placesToasting(
            SpeedOperations.SET_WEEKLY, ActionPlacement.ROW, said -> said)
        .label(HohenheimMicrocopy.SPEED.of("speed_change_when"))
        .style(ActionStyle.OUTLINE)
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SPEED.of("speed_change_when"))
            .body(HohenheimMicrocopy.SPEED.of("speed_change_when_lead"))
            .confirmLabel(HohenheimMicrocopy.SPEED.of("speed_change_when_confirm")).build())
        .inputValues((server, request) -> weeklyValues(server))
        .build();

    private static final PanelAction<Row> CLEAR_WHEN = PanelAction.<Row, Microcopy>placesToasting(
            SpeedOperations.CLEAR_WEEKLY, ActionPlacement.ROW, said -> said)
        .label(HohenheimMicrocopy.SPEED.of("speed_weekly_off"))
        .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SPEED.of("speed_weekly_off"),
            HohenheimMicrocopy.SPEED.of("speed_weekly_off_lead"), ActionStyle.DEFAULT))
        .build();

    /**
     * What a figure's or the run list's reader needs of the machine, beside its runs.
     *
     * @param weeklyKnown whether its weekly time is known: false for what a managed server told, which holds none,
     *                    and for one it answered that this build cannot read
     */
    private record Seen(@NonNull AccessContext reader, @NonNull Microcopy named, SpeedResults.@NonNull Speed speed,
                        @Nullable Row weekly, boolean weeklyKnown,
                        @NonNull Function<SpeedResults.Run, Map<String, Object>> facts) {
    }

    /** Serve {@link #PART}; called once by HohenheimHandlers. */
    public static void registerPart() {
        LiveReads.serve(PART, TAB_PART::page, SpeedTab::partRead);
    }

    /** The part's read: the panel's gate admits the reader to the servers, then this tab's gate to the server. */
    private static @NonNull SpeedCard partRead(@NonNull AccessContext access, @NonNull String part) {
        RecordTabPart.Opened opened = TAB_PART.open(access, part);
        if (!(opened.record() instanceof Row server)) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "No such speed tab");
        }
        return read(opened.request(), server);
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("server_speed"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SPEED.of("speed_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SPEED; }
    @Override public @NonNull Icon icon() { return Icon.of("gauge-high"); }

    /**
     * A managed server's record opens it on its master: read where its machine lives (SpeedHeld), its buttons carried
     * there, as what that server last told when it does not answer now (SpeedMachines).
     */
    @Override
    public boolean servesHeld() {
        return true;
    }

    /** A managed server that does not answer keeps its tab: drawn from what it last told, with when that was. */
    @Override
    public boolean servesSilentHeld() {
        return true;
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(MEASURE, STOP, CHANGE_WHEN, CLEAR_WHEN);
    }

    /** @return the slug of this tab, which a started measurement lands on and its finished run opens */
    static @NonNull String tabOf(@NonNull Row server) {
        return HohenheimSlugs.Tab.SPEED;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.SPEED,
            server instanceof KeptRow held ? held.title() : SpeedProgram.nameOf(server)));
        vars.put("head", recordHead(request.conduit()));
        // A held record's key names no record here: its part is never re-read, so it never reads this server's.
        vars.put("part", LiveReads.at(PART, TAB_PART.parameter(request.panelSlug(), keyOf(server), 1),
            () -> read(request, server)));
        // A record tab's route declares no query of its own: the address is read as written.
        String asked = request.address().queryParam(NUMBER.getName());
        Family picked = asked == null ? null : SpeedWords.member(Family.class, asked, null);
        vars.put("chosen", picked == null ? null : picked.key());
        return new RenderTemplateResult(HohenheimTemplateIds.SERVER_SPEED, vars);
    }

    /** @return the key the panel names a server record by: its id here, a held record's list key */
    private static @NonNull Object keyOf(@NonNull Row server) {
        return server instanceof HeldRow held ? held.listKey() : Objects.requireNonNull(server.get(HostModel.ID));
    }

    /** The tab for the request's reader: one read of the machine's runs, its weekly row, and the offered actions. */
    static @NonNull SpeedCard read(@NonNull PanelRequest request, @NonNull Row server) {
        AccessContext reader = request.access();
        if (server instanceof KeptRow held) {
            return heldRead(request, held);
        }
        String machine = SpeedRuns.machineOf(server);
        return card(request, server, new Seen(reader, Microcopy.literal(SpeedProgram.nameOf(server)),
            SpeedResults.of(machine), SpeedWeekly.of(server), true, SpeedResults::factsOf), null);
    }

    /**
     * A managed server's tab on its master: what that server answers now while its link is reachable, read where its
     * machine lives; otherwise, or when it does not answer, answers that its build does not know the read, or answers
     * what this build cannot read, what it last told, worded by SpeedKnown with when that was taken.
     */
    private static @NonNull SpeedCard heldRead(@NonNull PanelRequest request, @NonNull KeptRow server) {
        AccessContext reader = request.access();
        HeldRecords.Holder holder = ClusterLists.holderOf(server);
        String serverName = holder == null ? server.peer() : holder.name();
        SpeedMachines.Held held = SpeedMachines.heldFor(server.listKey());
        SpeedKnown.Knowledge known = held == null
            ? new SpeedKnown.Knowledge(SpeedKnown.DID_NOT_ANSWER, serverName, null, null, null) : held.known();
        SpeedMachines.Machine told = held == null ? null : held.machine();
        if (known.link() == LinkState.REACHABLE) {
            SpeedHeld.Answered answered = SpeedHeld.of(server, reader);
            if (answered.known() == SpeedKnown.LIVE) {
                Map<String, Object> facts = answered.facts();
                return card(request, server, new Seen(reader, Microcopy.literal(answered.name() == null
                    ? server.title() : answered.name()), answered.speed(), answered.weekly(), answered.weeklyKnown(),
                    run -> facts), null);
            }
            known = new SpeedKnown.Knowledge(answered.known(), serverName, known.link(), known.since(),
                known.toldAt());
        }
        SpeedMachines.Machine shown = known.known().showsNumbers() ? told : null;
        Microcopy remedy = known.remedy();
        SpeedCard.Alert said = new SpeedCard.Alert(reader.text(Objects.requireNonNull(known.words(),
            "a managed server's tab drawn without its answer says why")), remedy == null ? "" : reader.text(remedy),
            null);
        Map<String, Object> facts = shown == null ? Map.of() : shown.facts();
        return card(request, server, new Seen(reader, Microcopy.literal(shown == null ? server.title() : shown.name()),
            shown == null ? SpeedResults.speedOf(List.of(), false) : shown.speed(), null, false, run -> facts), said);
    }

    private static @NonNull SpeedCard card(@NonNull PanelRequest request, @NonNull Row server, @NonNull Seen seen,
                                           SpeedCard.@Nullable Alert told) {
        AccessContext reader = request.access();
        SpeedResults.Speed speed = seen.speed();
        BoundEndpoint<?> page = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, keyOf(server),
            HohenheimSlugs.Tab.SPEED);
        String pageUrl = page.toUrl();
        SpeedResults.Run running = speed.running();
        List<SpeedCard.Figure> figures = new ArrayList<>();
        for (Family family : Family.values()) {
            figures.add(figure(seen, family));
        }
        List<String> columns = new ArrayList<>();
        for (Family family : Family.values()) {
            columns.add(reader.text(SpeedWords.family(family)));
        }
        SpeedResults.Run dropped = droppedRun(speed);
        return new SpeedCard(
            reader.text(HohenheimMicrocopy.SPEED.of("speed_title").withArg("server", seen.named())),
            sentences(reader, lead(seen)),
            running != null || told != null ? null : CmsSupport.tabAction(request, MEASURE, HohenheimSlugs.HOSTS,
                server, HohenheimSlugs.Tab.SPEED, pageUrl),
            told != null ? null : CmsSupport.tabAction(request, CHANGE_WHEN, HohenheimSlugs.HOSTS, server,
                HohenheimSlugs.Tab.SPEED, pageUrl),
            seen.weekly() == null || told != null ? null : CmsSupport.tabAction(request, CLEAR_WHEN,
                HohenheimSlugs.HOSTS, server, HohenheimSlugs.Tab.SPEED, pageUrl),
            running == null ? null : running(request, server, seen.named(), running, pageUrl),
            running != null ? null : refusal(seen),
            figures,
            reader.text(scale(speed.reference())),
            leftOut(seen),
            dropped == null ? null : changed(seen, dropped),
            reader.text(HohenheimMicrocopy.SPEED.of("speed_pick")),
            charts(seen, page),
            chosen(dropped),
            runs(seen, LISTED),
            columns,
            reader.text(HohenheimMicrocopy.SPEED.of("speed_facts_title").withArg("server", seen.named())),
            facts(seen),
            told);
    }

    /**
     * @return the Measure now dialog: how long the last run took when one is in reach, what it costs, and the folder
     *         it measures in; on a master, a managed server's as that server last told its newest run
     */
    private static @NonNull ConfirmationSpec measureDialog(@NonNull Row server) {
        if (server instanceof KeptRow held) {
            SpeedMachines.Held known = SpeedMachines.heldFor(held.listKey());
            SpeedMachines.Machine told = known == null ? null : known.machine();
            List<SpeedResults.Run> measured = told == null ? List.of() : told.speed().measured();
            SpeedResults.Run last = measured.isEmpty() ? null : measured.getFirst();
            return measureDialog(Microcopy.literal(told == null ? held.title() : told.name()), last,
                last == null ? null : last.folder());
        }
        SpeedResults.Run last = SpeedResults.lastMeasured(SpeedRuns.machineOf(server));
        String folder = last != null && last.folder() != null ? last.folder() : null;
        if (folder == null) {
            Row shellRecord = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
            folder = shellRecord == null ? null : SpeedProgram.testedFolder(shellRecord);
        }
        return measureDialog(Microcopy.literal(SpeedProgram.nameOf(server)), last, folder);
    }

    private static @NonNull ConfirmationSpec measureDialog(@NonNull Microcopy server,
                                                           SpeedResults.@Nullable Run last, @Nullable String folder) {
        SpeedSummary summary = last == null ? null : last.summary();
        Double seconds = summary == null ? null : summary.durationSeconds();
        // The disk part's cost is the form's own notice, shown only while the disk part is chosen (SpeedOperations).
        Microcopy body = (seconds == null ? HohenheimMicrocopy.SPEED.of("speed_measure_cost")
            : HohenheimMicrocopy.SPEED.of("speed_measure_cost_took")
                .withArg("took", Duration.ofSeconds(Math.round(seconds))))
            .withArg("folder", folder == null ? HohenheimMicrocopy.SPEED.of("speed_data_folder")
                : Microcopy.literal(folder));
        return ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.SPEED.of("speed_measure_title").withArg("server", server))
            .body(body)
            .confirmLabel(HohenheimMicrocopy.SPEED.of("speed_measure_now"))
            .build();
    }

    private static @NonNull Map<String, Object> weeklyValues(@NonNull Row server) {
        Row weekly = server instanceof HeldRow ? null : SpeedWeekly.of(server);
        Map<String, Object> values = new LinkedHashMap<>();
        if (weekly != null) {
            values.put(SpeedOperations.WEEKDAY, String.valueOf((Object) weekly.get(SpeedWeeklyModel.WEEKDAY)));
            values.put(SpeedOperations.TIME, SpeedWeekly.timeOf(weekly));
        }
        return values;
    }

    /** @return "Measured 13 December, 03:00, a clean run of 2 minutes 10 seconds. Measured every Sunday at ..." */
    private static @NonNull List<Microcopy> lead(@NonNull Seen seen) {
        List<Microcopy> said = new ArrayList<>();
        SpeedResults.Speed speed = seen.speed();
        List<SpeedResults.Run> measured = speed.measured();
        if (measured.isEmpty()) {
            // The one word the side-by-side list says it with: never measured, or not in the last six months.
            said.add(HohenheimMicrocopy.SPEED.of("speed_lead_unmeasured").withArg("unmeasured", speed.unmeasured()));
        } else {
            SpeedResults.Run last = measured.getFirst();
            SpeedSummary summary = Objects.requireNonNull(last.summary());
            Double seconds = summary.durationSeconds();
            Microcopy lead = leadOf(summary.verdictState());
            said.add(seconds == null ? HohenheimMicrocopy.SPEED.of(lead.key() + "_untimed")
                .withArg("at", last.startedAt()) : lead.withArg("at", last.startedAt())
                .withArg("took", Duration.ofSeconds(Math.round(seconds))));
        }
        Row weekly = seen.weekly();
        if (!seen.weeklyKnown()) {
            said.add(HohenheimMicrocopy.SPEED.of("speed_lead_weekly_not_known"));
        } else if (weekly == null) {
            said.add(HohenheimMicrocopy.SPEED.of("speed_lead_asked"));
        } else {
            said.add(HohenheimMicrocopy.SPEED.of("speed_lead_weekly").withArg("when", SpeedWeekly.words(weekly))
                .withArg("next", SpeedWeekly.nextOf(weekly)));
        }
        return said;
    }

    /** @return "Measured ..., a clean run of ...": the lead's words for a run's verdict */
    static @NonNull Microcopy leadOf(Disturbance.Judgement.@NonNull State verdict) {
        return HohenheimMicrocopy.SPEED.of("speed_lead_last_" + switch (verdict) {
            case CLEAN -> "clean";
            case DISTURBED -> "disturbed";
            case NOT_KNOWN -> "not_known";
        });
    }

    /** @return the run going now as its progress lines said it (screen 3) */
    private static SpeedCard.@NonNull Running running(@NonNull PanelRequest request, @NonNull Row server,
                                                      @NonNull Microcopy named, SpeedResults.@NonNull Run run,
                                                      @NonNull String pageUrl) {
        AccessContext reader = request.access();
        Map<?, ?> progress = run.progress();
        Map<?, ?> states = progress != null && progress.get("families") instanceof Map<?, ?> kept ? kept : Map.of();
        Double left = progress != null && progress.get("secondsLeft") instanceof Number number
            ? number.doubleValue() : null;
        List<Microcopy> lead = new ArrayList<>();
        lead.add(run.askedBy() != null
            ? HohenheimMicrocopy.SPEED.of("speed_started_by").withArg("at", run.startedAt())
                .withArg("who", run.askedBy())
            : HohenheimMicrocopy.SPEED.of(SpeedRuns.Trigger.WEEKLY.key().equals(run.trigger())
                ? "speed_started_weekly" : "speed_started_unnamed").withArg("at", run.startedAt()));
        if (left != null) {
            lead.add(HohenheimMicrocopy.SPEED.of("speed_left").withArg("left",
                Duration.ofSeconds(Math.max(1, Math.round(left)))));
        }
        List<SpeedCard.Step> steps = new ArrayList<>();
        for (Family family : Family.values()) {
            Map<?, ?> state = states.get(family.key()) instanceof Map<?, ?> kept ? kept : Map.of();
            SpeedRuns.FamilyState kind = SpeedRuns.FamilyState.ofKey(state.get("state"));
            Microcopy value = switch (kind) {
                case MEASURED -> state.get("score") instanceof Number score ? score(score.doubleValue())
                    : HohenheimMicrocopy.SPEED.of("speed_no_score");
                case LEFT_OUT -> {
                    LeftOutReason why = SpeedWords.member(LeftOutReason.class, String.valueOf(state.get("reason")),
                        null);
                    yield why == null ? SpeedWords.notKnown() : SpeedWords.leftOut(why);
                }
                case RUNNING -> {
                    ProgressListener.Stage stage = SpeedWords.member(ProgressListener.Stage.class,
                        String.valueOf(state.get("stage")), null);
                    int step = state.get("step") instanceof Number number ? number.intValue() : 0;
                    int stepsOf = state.get("steps") instanceof Number number ? number.intValue() : 0;
                    yield stage == null ? HohenheimMicrocopy.SPEED.of("speed_measuring")
                        : SpeedWords.stage(stage, step, stepsOf);
                }
                case WAITING -> HohenheimMicrocopy.SPEED.of("speed_waiting");
            };
            steps.add(new SpeedCard.Step(reader.text(SpeedWords.family(family)), reader.text(value), kind.key()));
        }
        return new SpeedCard.Running(
            reader.text(HohenheimMicrocopy.SPEED.of("speed_measuring_title").withArg("server", named)),
            sentences(reader, lead), percentOf(progress), steps,
            CmsSupport.tabAction(request, STOP, HohenheimSlugs.HOSTS, server, HohenheimSlugs.Tab.SPEED, pageUrl),
            reader.text(HohenheimMicrocopy.SPEED.of("speed_stop_note")));
    }

    /** @return how far a run is by what its program said, or null while it has not said how long it takes */
    static @Nullable Integer percentOf(@Nullable Map<?, ?> progress) {
        if (progress != null && progress.get("secondsLeft") instanceof Number left
                && progress.get("estimatedSeconds") instanceof Number all && all.doubleValue() > 0) {
            return (int) Math.max(0, Math.min(100, Math.round(100 * (1 - left.doubleValue() / all.doubleValue()))));
        }
        return null;
    }

    /**
     * @return why the newest run did not measure: "cannot be measured here" only for a fact about the machine, this
     *         attempt's own words otherwise; null when it measured or ended otherwise
     */
    private static SpeedCard.@Nullable Alert refusal(@NonNull Seen seen) {
        SpeedResults.Run last = seen.speed().lastEnded();
        if (last == null || last.refusal() == null || !(last.refusal().get("words") instanceof String key)) {
            return null;
        }
        Map<String, String> args = new LinkedHashMap<>();
        if (last.refusal().get("args") instanceof Map<?, ?> kept) {
            kept.forEach((arg, value) -> args.put(String.valueOf(arg), String.valueOf(value)));
        }
        String title = switch (last.outcome()) {
            case CANNOT_MEASURE -> "speed_cannot_measure";
            case NOT_STARTED -> "speed_not_started";
            case RUNNING, MEASURED, MEASURED_IN_PART, STOPPED, COULD_NOT_RUN, OUTCOME_UNKNOWN, SKIPPED -> null;
        };
        return title == null ? null : new SpeedCard.Alert(
            seen.reader().text(HohenheimMicrocopy.SPEED.of(title).withArg("server", seen.named())),
            seen.reader().text(SpeedProgram.wordsOf(key, args)), null);
    }

    /**
     * @return the disk part of the newest run that measured, left out other than on purpose: the program's reason,
     *         and for room its own numbers (board screen 3, Jelle's ruling: the rest is measured)
     */
    private static SpeedCard.@Nullable Alert leftOut(@NonNull Seen seen) {
        List<SpeedResults.Run> measured = seen.speed().measured();
        if (measured.isEmpty()) {
            return null;
        }
        SpeedResults.Run last = measured.getFirst();
        SpeedSummary summary = Objects.requireNonNull(last.summary());
        for (Family family : Family.values()) {
            if (!family.onDisk()) {
                continue;
            }
            LeftOutReason why = summary.leftOut(family);
            if (why == null || why == LeftOutReason.ASKED) {
                continue;
            }
            SpeedSummary.FamilySummary left = Objects.requireNonNull(summary.family(family));
            Map<String, Object> numbers = left.numbers();
            Microcopy description = why == LeftOutReason.TOO_LITTLE_ROOM
                ? HohenheimMicrocopy.SPEED.of("speed_left_out_room").withArg("server", seen.named())
                    .withArg("folder", last.folder() == null ? HohenheimMicrocopy.SPEED.of("speed_data_folder")
                        : Microcopy.literal(last.folder()))
                    .withArg("scratch", number(numbers.get("scratchBytes")))
                    .withArg("minimum", number(numbers.get("minimumLeftBytes")))
                    .withArg("free", number(numbers.get("freeBytes")))
                    .withArg("left", number(numbers.get("leftBytes")))
                : HohenheimMicrocopy.SPEED.of("speed_left_out_why").withArg("why", SpeedWords.leftOut(why));
            return new SpeedCard.Alert(
                seen.reader().text(HohenheimMicrocopy.SPEED.of("speed_disk_not_measured")
                    .withArg("server", seen.named())),
                seen.reader().text(description), null);
        }
        return null;
    }

    private static @Nullable Long number(@Nullable Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    /**
     * @return a family's figure: its newest value not established disturbed, dated when older than the newest run,
     *         with its sentence, its earlier level, and its line of the last runs
     */
    private static SpeedCard.@NonNull Figure figure(@NonNull Seen seen, @NonNull Family family) {
        AccessContext reader = seen.reader();
        SpeedResults.Speed speed = seen.speed();
        String label = reader.text(SpeedWords.family(family));
        SpeedResults.Shown shown = speed.shown(family);
        if (shown == null) {
            return new SpeedCard.Figure(family.key(), label, "", reader.text(unmeasured(speed, family)), List.of(),
                false);
        }
        SpeedResults.Run run = shown.run();
        SpeedSummary.FamilySummary result = Objects.requireNonNull(run.measured(family));
        Double score = shown.scored().score();
        List<Microcopy> said = new ArrayList<>();
        Microcopy first = switch (SpeedWords.sentenceOf(family)) {
            case AGAINST_REFERENCE -> score == null ? null : againstReference(score);
            case CORES -> result.threads() == null || result.threads() <= 0 ? null
                : HohenheimMicrocopy.SPEED.of("speed_cores").withArg("cores", result.threads());
            case ABOUT -> SpeedWords.about(family);
        };
        if (first != null) {
            said.add(first);
        }
        if (result.uneven() && shown.scored().slowest() != null && shown.scored().fastest() != null) {
            said.add(HohenheimMicrocopy.SPEED.of("speed_uneven")
                .withArg("slowest", Math.round(Objects.requireNonNull(shown.scored().slowest())))
                .withArg("fastest", Math.round(Objects.requireNonNull(shown.scored().fastest()))));
        } else if (result.spread() != null) {
            said.add(HohenheimMicrocopy.SPEED.of(family.ordinal() == 0 ? "speed_varies" : "speed_varies_short")
                .withArg("spread", Percent.of(Math.round(result.spread() * 100))));
        }
        Disturbance.Judgement.State state = Objects.requireNonNull(run.summary()).state(family);
        switch (state) {
            // A family measured once has no other value to miss: its first run says only that it was disturbed.
            case DISTURBED -> said.add(HohenheimMicrocopy.SPEED.of(measuredOnce(speed, family)
                ? "speed_figure_disturbed_only" : "speed_figure_disturbed"));
            case NOT_KNOWN -> said.add(HohenheimMicrocopy.SPEED.of("speed_figure_not_known"));
            case CLEAN -> {
            }
        }
        for (String key : result.marks()) {
            DriveMark mark = SpeedWords.member(DriveMark.class, key, null);
            said.add(mark == null ? SpeedWords.notKnown() : SpeedWords.mark(mark));
        }
        Instant own = speed.ownDate(shown);
        if (own != null) {
            // An older value, the disk numbers after a run without them, says when it was measured (as its list cell).
            said.add(HohenheimMicrocopy.SPEED.of("speed_measured_on").withArg("at", own));
        }
        boolean low = false;
        SpeedResults.Run moved = speed.lastMove(family);
        if (moved != null && !run.startedAt().isBefore(moved.startedAt())) {
            SpeedResults.Run before = speed.before(moved);
            SpeedSummary.Move move = Objects.requireNonNull(Objects.requireNonNull(moved.summary()).moved(family));
            Double then = before == null ? null : speed.scored(before, family).score();
            if (before != null && then != null) {
                said.add(HohenheimMicrocopy.SPEED.of("speed_was").withArg("score", Math.round(then))
                    .withArg("at", before.startedAt()));
            }
            low = move.high() != null && move.high() < 0;
        }
        List<Double> line = speed.line(family, LINE);
        return new SpeedCard.Figure(family.key(), label, score == null ? "" : reader.text(score(score)),
            sentences(reader, said), line.size() < 2 ? List.of() : line, low);
    }

    /** @return whether the family was measured in one run alone within reach */
    private static boolean measuredOnce(SpeedResults.@NonNull Speed speed, @NonNull Family family) {
        int runs = 0;
        for (SpeedResults.Run run : speed.measured()) {
            if (run.measured(family) != null && ++runs > 1) {
                return false;
            }
        }
        return runs == 1;
    }

    /** @return "1.4 times the reference", "Just under the reference", "71% of the reference" */
    static @NonNull Microcopy againstReference(double score) {
        if (score >= 110) {
            return HohenheimMicrocopy.SPEED.of("speed_against_times").withArg("times",
                Math.round(score / 10) / 10.0);
        }
        if (score >= 100) {
            return HohenheimMicrocopy.SPEED.of("speed_against_over");
        }
        if (score >= 90) {
            return HohenheimMicrocopy.SPEED.of("speed_against_under");
        }
        return HohenheimMicrocopy.SPEED.of("speed_against_share").withArg("share", Percent.of(Math.round(score)));
    }

    private static @NonNull Microcopy score(double score) {
        return HohenheimMicrocopy.SPEED.of("speed_score").withArg("score", Math.round(score));
    }

    /** @return what 100 means, or that the scale is provisional, or that there is none */
    private static @NonNull Microcopy scale(ReferenceTable.@NonNull Lookup reference) {
        ReferenceTable table = reference.table();
        if (table == null) {
            return HohenheimMicrocopy.SPEED.of("speed_scale_none");
        }
        return HohenheimMicrocopy.SPEED.of(table.identity().provisional() ? "speed_scale_provisional"
            : "speed_scale");
    }

    /** @return the newest run in which a number dropped by more than its usual variation, or null */
    private static SpeedResults.@Nullable Run droppedRun(SpeedResults.@NonNull Speed speed) {
        for (SpeedResults.Run run : speed.measured()) {
            SpeedSummary summary = Objects.requireNonNull(run.summary());
            for (Family family : Family.values()) {
                SpeedSummary.Move move = summary.moved(family);
                if (move != null && move.moved() && move.high() != null && move.high() < 0) {
                    return run;
                }
            }
        }
        return null;
    }

    /**
     * @return the drop alert (board screen 1): the numbers that dropped in that run against the one before, and what
     *         the machine said changed between the two; never a cause
     */
    private static SpeedCard.@NonNull Alert changed(@NonNull Seen seen, SpeedResults.@NonNull Run run) {
        SpeedSummary summary = Objects.requireNonNull(run.summary());
        List<Microcopy> moves = new ArrayList<>();
        for (Family family : Family.values()) {
            SpeedSummary.Move move = summary.moved(family);
            if (move == null || !move.moved() || move.low() == null || move.high() == null || move.high() >= 0) {
                continue;
            }
            double least = Math.min(Math.abs(move.low()), Math.abs(move.high()));
            double most = Math.max(Math.abs(move.low()), Math.abs(move.high()));
            moves.add(HohenheimMicrocopy.SPEED.of(move.ranged() ? "speed_moved_down_range" : "speed_moved_down")
                .withArg("family", SpeedWords.family(family))
                .withArg("least", Percent.of(Math.round(least * 100)))
                .withArg("most", Percent.of(Math.round(most * 100))));
        }
        SpeedResults.Run before = seen.speed().before(run);
        Microcopy title = before == null
            ? HohenheimMicrocopy.SPEED.of("speed_moved_at").withArg("moves", moves).withArg("now", run.startedAt())
            : HohenheimMicrocopy.SPEED.of("speed_moved").withArg("moves", moves)
                .withArg("then", before.startedAt()).withArg("now", run.startedAt());
        List<Microcopy> facts = factChanges(summary);
        List<Microcopy> description = new ArrayList<>();
        description.add(facts.isEmpty()
            ? HohenheimMicrocopy.SPEED.of("speed_nothing_changed").withArg("server", seen.named())
            : HohenheimMicrocopy.SPEED.of("speed_facts_changed").withArg("server", seen.named())
                .withArg("facts", facts));
        List<Microcopy> unknown = new ArrayList<>();
        for (String key : summary.notKnown()) {
            Fact fact = SpeedWords.member(Fact.class, key, null);
            unknown.add(fact == null ? SpeedWords.notKnown() : SpeedWords.fact(fact));
        }
        if (!unknown.isEmpty()) {
            description.add(HohenheimMicrocopy.SPEED.of("speed_facts_not_known").withArg("facts", unknown));
        }
        return new SpeedCard.Alert(seen.reader().text(title), sentences(seen.reader(), description), null);
    }

    /** @return each fact that changed: "the kernel from 6.12.48 to 6.12.57", "the disk from 61% to 78% full" */
    private static @NonNull List<Microcopy> factChanges(@NonNull SpeedSummary summary) {
        List<Microcopy> facts = new ArrayList<>();
        summary.changedFacts().forEach((fact, change) ->
            facts.add(SpeedWords.factChange(fact, change.from(), change.to())));
        return facts;
    }

    /** @return the family charted when the address picks none: the first that dropped in the alert's run */
    private static @NonNull String chosen(SpeedResults.@Nullable Run dropped) {
        if (dropped != null) {
            SpeedSummary summary = Objects.requireNonNull(dropped.summary());
            for (Family family : Family.values()) {
                SpeedSummary.Move move = summary.moved(family);
                if (move != null && move.moved() && move.high() != null && move.high() < 0) {
                    return family.key();
                }
            }
        }
        return Family.values()[0].key();
    }

    /**
     * @return per number its last six months, the picker's link to it: disturbed runs set aside beside their line, a
     *         marker where the facts changed; the tab draws one
     */
    private static @NonNull List<SpeedCard.Chart> charts(@NonNull Seen seen, @NonNull BoundEndpoint<?> page) {
        AccessContext reader = seen.reader();
        List<SpeedResults.Run> measured = new ArrayList<>(seen.speed().measured());
        if (measured.isEmpty()) {
            return List.of();
        }
        measured = measured.reversed();
        Map<Integer, String> xs = new HashMap<>();
        List<ChartMarker> markers = new ArrayList<>();
        Set<String> taken = new LinkedHashSet<>();
        for (SpeedResults.Run run : measured) {
            String x = reader.text(HohenheimMicrocopy.SPEED.of("speed_chart_x").withArg("at", run.startedAt()));
            if (!taken.add(x)) {
                x = reader.text(HohenheimMicrocopy.SPEED.of("speed_chart_x_time").withArg("at", run.startedAt()));
            }
            xs.put(run.id(), x);
            List<Microcopy> facts = factChanges(Objects.requireNonNull(run.summary()));
            if (!facts.isEmpty() && seen.speed().before(run) != null) {
                markers.add(new ChartMarker(x, HohenheimMicrocopy.SPEED.of("speed_marker").withArg("facts", facts)));
            }
        }
        List<SpeedCard.Chart> charts = new ArrayList<>();
        for (Family family : Family.values()) {
            List<ChartPoint> points = new ArrayList<>();
            for (SpeedResults.Run run : measured) {
                if (run.measured(family) == null) {
                    continue;
                }
                Double score = seen.speed().scored(run, family).score();
                if (score == null) {
                    continue;
                }
                ChartPoint point = new ChartPoint(xs.get(run.id()), score);
                if (run.disturbed(family)) {
                    point.setLabel(HohenheimMicrocopy.SPEED.of("speed_point_aside"));
                    point.aside();
                }
                points.add(point);
            }
            Microcopy label = SpeedWords.family(family);
            charts.add(new SpeedCard.Chart(family.key(), reader.text(label),
                page.with(NUMBER, family.key()).toUrl(),
                reader.text(HohenheimMicrocopy.SPEED.of("speed_chart_title").withArg("family", label)),
                List.of(new ChartSeries(family.key(), label, points)), markers,
                Math.max(1, (int) Math.ceil(points.size() / (double) LABELS))));
        }
        return charts;
    }

    /** @return the newest runs, at most {@code limit}, each with its state, who or what asked, and its numbers */
    private static @NonNull List<SpeedCard.RunLine> runs(@NonNull Seen seen, int limit) {
        AccessContext reader = seen.reader();
        List<SpeedCard.RunLine> lines = new ArrayList<>();
        for (SpeedResults.Run run : seen.speed().runs()) {
            if (lines.size() == limit) {
                break;
            }
            SpeedSummary summary = run.summary();
            List<Microcopy> note = new ArrayList<>();
            note.add(run.askedBy() != null
                ? HohenheimMicrocopy.SPEED.of("speed_asked_by").withArg("who", run.askedBy())
                : HohenheimMicrocopy.SPEED.of(SpeedRuns.Trigger.WEEKLY.key().equals(run.trigger())
                    ? "speed_asked_weekly" : "speed_asked_unnamed"));
            if (run.withoutDisk()) {
                note.add(HohenheimMicrocopy.SPEED.of("speed_without_disk_note"));
            }
            Microcopy state;
            BadgeVariant variant;
            if (summary != null) {
                Disturbance.Judgement.State verdict = summary.verdictState();
                state = SpeedWords.state(verdict);
                variant = switch (verdict) {
                    case CLEAN -> BadgeVariant.SUCCESS;
                    case DISTURBED -> BadgeVariant.WARNING;
                    case NOT_KNOWN -> BadgeVariant.OUTLINE;
                };
                // A clean run's verdict stands: the few passes that were disturbed are too few to set its numbers,
                // and naming what disturbed them would contradict it (one wording for the list, the tab and the read).
                if (verdict != Disturbance.Judgement.State.CLEAN) {
                    for (String key : summary.reasons()) {
                        Disturbance.Reason reason = SpeedWords.member(Disturbance.Reason.class, key, null);
                        note.add(reason == null ? SpeedWords.notKnown() : SpeedWords.reason(reason));
                    }
                }
                LeftOutReason diskOut = summary.leftOut(Family.DISK);
                if (diskOut != null && diskOut != LeftOutReason.ASKED) {
                    note.add(HohenheimMicrocopy.SPEED.of("speed_disk_left_out").withArg("why",
                        SpeedWords.leftOut(diskOut)));
                }
                Map<Fact, SpeedSummary.FactChange> changed = summary.changedFacts();
                if (!changed.isEmpty()) {
                    List<Microcopy> facts = new ArrayList<>();
                    for (Fact fact : changed.keySet()) {
                        facts.add(SpeedWords.fact(fact));
                    }
                    note.add(HohenheimMicrocopy.SPEED.of("speed_changed_since").withArg("facts", facts));
                }
            } else {
                state = run.outcome().words();
                variant = run.outcome().variant();
                Microcopy why = switch (run.outcome()) {
                    case SKIPPED -> {
                        SpeedRuns.Skip skip = SpeedRuns.Skip.ofKey(run.reason());
                        yield skip == null ? SpeedWords.notKnown() : skip.words();
                    }
                    case CANNOT_MEASURE, NOT_STARTED -> run.refusal() != null
                        && run.refusal().get("words") instanceof String key
                        ? SpeedProgram.wordsOf(key, stringArgs(run.refusal())) : null;
                    // A running run's reason is a stop of Hohenheim's on its way, said once the run ended.
                    case RUNNING -> null;
                    case MEASURED, MEASURED_IN_PART, STOPPED, COULD_NOT_RUN, OUTCOME_UNKNOWN ->
                        SpeedWords.failureOf(run.reason());
                };
                if (why != null) {
                    note.add(why);
                }
            }
            List<SpeedCard.Cell> numbers = new ArrayList<>();
            for (Family family : Family.values()) {
                Double score = run.measured(family) == null ? null : seen.speed().scored(run, family).score();
                numbers.add(score == null ? new SpeedCard.Cell("", false)
                    : new SpeedCard.Cell(reader.text(score(score)), run.disturbed(family)));
            }
            lines.add(new SpeedCard.RunLine(
                reader.text(HohenheimMicrocopy.SPEED.of("speed_run_when").withArg("at", run.startedAt())),
                reader.text(state), variant, sentences(reader, note), numbers));
        }
        return lines;
    }

    private static @NonNull Map<String, String> stringArgs(@NonNull Map<?, ?> refusal) {
        Map<String, String> args = new LinkedHashMap<>();
        if (refusal.get("args") instanceof Map<?, ?> kept) {
            kept.forEach((arg, value) -> args.put(String.valueOf(arg), String.valueOf(value)));
        }
        return args;
    }

    /** @return sentences said one after the other, each in the reader's language; one that says nothing is left out */
    static @NonNull String sentences(@NonNull AccessContext reader, @NonNull List<Microcopy> said) {
        List<String> words = new ArrayList<>();
        for (Microcopy sentence : said) {
            String text = reader.text(sentence).strip();
            if (!text.isEmpty()) {
                words.add(text);
            }
        }
        return String.join(" ", words);
    }

    /**
     * @return a number no run of the six months measured: "Never measured." or "Not measured in the last six
     *         months." (the machine's one word, as its lead and its row say it), with why the newest run left it out
     *         when that run says so
     */
    private static @NonNull Microcopy unmeasured(SpeedResults.@NonNull Speed speed, @NonNull Family family) {
        List<SpeedResults.Run> measured = speed.measured();
        SpeedSummary summary = measured.isEmpty() ? null : measured.getFirst().summary();
        LeftOutReason why = summary == null ? null : summary.leftOut(family);
        return why == null
            ? HohenheimMicrocopy.SPEED.of("speed_figure_unmeasured").withArg("unmeasured", speed.unmeasured())
            : HohenheimMicrocopy.SPEED.of("speed_figure_unmeasured_why").withArg("unmeasured", speed.unmeasured())
                .withArg("why", SpeedWords.leftOut(why));
    }

    /**
     * @return what the machine said about itself at its newest result, in the board's seven lines; the one read of a
     *         whole result file the tab makes
     */
    private static @NonNull List<SpeedCard.FactLine> facts(@NonNull Seen seen) {
        List<SpeedResults.Run> measured = seen.speed().measured();
        if (measured.isEmpty()) {
            return List.of();
        }
        SpeedResults.Run last = measured.getFirst();
        Map<String, Object> facts = seen.facts().apply(last);
        List<SpeedCard.FactLine> lines = new ArrayList<>();
        for (SpeedWords.FactLine line : SpeedWords.FactLine.values()) {
            Microcopy said = SpeedWords.line(line, facts);
            Microcopy value = switch (line) {
                case TESTED_FOLDER -> HohenheimMicrocopy.SPEED.of("speed_line_folder_value")
                    .withArg("folder", last.folder() == null ? SpeedWords.notKnown() : Microcopy.literal(last.folder()))
                    .withArg("facts", said);
                case BENCHMARK -> {
                    Integer version = Objects.requireNonNull(last.summary()).workloadSet();
                    yield version == null
                        ? HohenheimMicrocopy.SPEED.of("speed_line_benchmark_not_known").withArg("facts", said)
                        : HohenheimMicrocopy.SPEED.of("speed_line_benchmark_value").withArg("version", version)
                            .withArg("facts", said);
                }
                case PROCESSOR, MEMORY, SYSTEM, SPEED_POLICY, PROTECTIONS -> said;
            };
            List<String> details = new ArrayList<>();
            for (Microcopy detail : SpeedWords.details(line, facts)) {
                details.add(seen.reader().text(detail));
            }
            lines.add(new SpeedCard.FactLine(seen.reader().text(line.words()), seen.reader().text(value), details));
        }
        return lines;
    }

    /** About how many bottom labels the chart prints: one per month of the six it reaches back (board screen 1). */
    private static final int LABELS = 6;

    /** What a speed line in a server's read is named after. */
    public static final String READ_LINE = "speed";

    /**
     * The speed of these servers' machines as their read says it, from what the Speed tab draws: each number with
     * its sentence, the weekly time or that it is off, a drop, a disk part left out, a run going now, and the newest
     * runs. One read of the servers, one of their runs and one of their weekly rows, however many servers it names.
     * Only an operator reads them (the servers' own gate): they carry who asked and the machine's folders.
     *
     * @return per server key, its lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (!access.hasPermission(HohenheimSources.ADMIN_ACCESS)) {
            return lines;
        }
        Set<Integer> ids = new LinkedHashSet<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return lines;
        }
        List<Row> all = Models.get(HostModel.class).find().all();
        List<Row> servers = new ArrayList<>();
        Set<String> machines = new LinkedHashSet<>();
        List<Object> serverIds = new ArrayList<>();
        for (Row server : all) {
            Object id = server.get(HostModel.ID);
            if (id instanceof Number number && ids.contains(number.intValue())) {
                servers.add(server);
                machines.add(SpeedRuns.machineOf(server));
                serverIds.add(number.intValue());
            }
        }
        Map<String, SpeedResults.Speed> speeds = SpeedResults.of(machines);
        Map<Object, Row> weeklies = SpeedWeekly.of(serverIds);
        int controllerId = HostModel.localHostId();
        for (Row server : servers) {
            int id = ((Number) Objects.requireNonNull(server.get(HostModel.ID))).intValue();
            Seen seen = new Seen(access, Microcopy.literal(ServerMachines.nameOf(ServerMachines.recordsOf(server, all),
                    controllerId)),
                Objects.requireNonNull(speeds.get(SpeedRuns.machineOf(server))), weeklies.get(id), true,
                SpeedResults::factsOf);
            List<RecordReadLines.Line> said = new ArrayList<>();
            for (Family family : Family.values()) {
                SpeedCard.Figure figure = figure(seen, family);
                said.add(new RecordReadLines.Line(READ_LINE + " " + family.key(), access.text(HohenheimMicrocopy.SPEED
                    .of(figure.number().isEmpty() ? "speed_read_number_none" : "speed_read_number")
                    .withArg("score", figure.number())
                    .withArg("sentence", figure.sentence()))));
            }
            said.add(new RecordReadLines.Line(READ_LINE + " when", sentences(access, lead(seen))));
            SpeedResults.Run dropped = droppedRun(seen.speed());
            if (dropped != null) {
                SpeedCard.Alert moved = changed(seen, dropped);
                said.add(new RecordReadLines.Line(READ_LINE + " changed", moved.title() + ". " + moved.description()));
            }
            SpeedCard.Alert left = leftOut(seen);
            if (left != null) {
                said.add(new RecordReadLines.Line(READ_LINE + " left-out", left.title() + ". " + left.description()));
            }
            SpeedResults.Run running = seen.speed().running();
            if (running != null) {
                Integer percent = percentOf(running.progress());
                said.add(new RecordReadLines.Line(READ_LINE + " running", access.text(percent == null
                    ? HohenheimMicrocopy.SPEED.of("speed_read_running_started").withArg("at", running.startedAt())
                    : HohenheimMicrocopy.SPEED.of("speed_read_running").withArg("at", running.startedAt())
                        .withArg("percent", Percent.of(percent)))));
            }
            int listed = 0;
            for (SpeedCard.RunLine run : runs(seen, READ_RUNS)) {
                listed++;
                List<Microcopy> numbers = new ArrayList<>();
                for (int at = 0; at < run.numbers().size(); at++) {
                    if (!run.numbers().get(at).text().isEmpty()) {
                        numbers.add(HohenheimMicrocopy.SPEED.of("speed_read_run_number")
                            .withArg("family", SpeedWords.family(Family.values()[at]))
                            .withArg("score", run.numbers().get(at).text()));
                    }
                }
                // A run's line is built from the parts that exist: no stray space or dot for a part it has not.
                List<Microcopy> sentences = new ArrayList<>();
                sentences.add(HohenheimMicrocopy.SPEED.of("speed_read_run").withArg("when", run.when())
                    .withArg("state", run.state()));
                sentences.add(Microcopy.literal(run.note()));
                if (!numbers.isEmpty()) {
                    sentences.add(HohenheimMicrocopy.SPEED.of("speed_read_numbers").withArg("numbers", numbers));
                }
                said.add(new RecordReadLines.Line(READ_LINE + " run " + listed, sentences(access, sentences)));
            }
            lines.put(String.valueOf(id), said);
        }
        return lines;
    }
}
