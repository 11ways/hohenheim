package be.elevenways.hohenheim.server.cms;

import be.elevenways.domino.common.DominoFile;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.host.SpeedMachineCell;
import be.elevenways.hohenheim.host.SpeedPair;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.speed.SpeedComputers;
import be.elevenways.hohenheim.server.speed.SpeedMachines;
import be.elevenways.hohenheim.server.speed.SpeedResults;
import be.elevenways.hohenheim.server.speed.SpeedSummary;
import be.elevenways.hohenheim.server.speed.SpeedWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.bench.Comparison;
import be.elevenways.zenit.bench.Fact;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.ResultFile;
import be.elevenways.zenit.bench.RunResult;
import be.elevenways.zenit.bench.Scoring;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.ListCompanion;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.Upload;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * How fast every machine is, side by side (board FO178 screen 2, decision sCompare): a view beside the Servers list,
 * one row per machine with its five numbers, "Add a result file" for a computer without Hohenheim, and two machines
 * beside each other under the list.
 *
 * AIDEV-NOTE: the Servers list offers no views of its own (its table is fixed and its header views are periods), so
 * this is the smallest thing that fits its home: one more member of the Servers cluster, the same tabs strip, its rows
 * every machine of SpeedMachines (this server's, those of the servers it manages as they last told them, and the
 * computers added by hand), read once per request for the list and its pair panel alike. On a server another manages
 * it shows its own machines alone and says where the full view is (Jelle's ruling): computers added by hand are the
 * master's data. A number is the newest one not established disturbed; an uneven one shows its slowest and fastest
 * pass. Localized content: machine and computer names are content; every sentence is SPEED copy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedParts {

    /** The machine's column, when it was measured, and what is known of it in words (that column's second line). */
    private static final String MACHINE = "machine";
    private static final String MEASURED = "measured";
    private static final String KNOWN = "known";

    /** The address parameters of the pair panel. */
    static final String FIRST = "first";
    static final String SECOND = "second";

    private static final IdentifierKey<List<SpeedMachines.Machine>> READ = IdentifierKey.of("hohenheim",
        "speed_machines");

    /**
     * One row of the view.
     *
     * @param key        its machine's key among the rows
     * @param name       the machine's or computer's name
     * @param cell       its name, hardware line and marks as the list draws them
     * @param measuredAt when its newest shown run was measured, or null
     * @param measured   what is known of it in words when its numbers are not simply its own ("Never measured",
     *                   "Does not answer since ..."), or null
     * @param numbers    per family key, its number (with its own date when older than the row's), a range, or nothing
     * @param host       the key of the server record its Speed tab opens on here, null for none
     */
    public record SpeedRow(@NonNull String key, @NonNull String name, @NonNull SpeedMachineCell cell,
                           @Nullable Instant measuredAt, @Nullable Microcopy measured,
                           @NonNull Map<String, Microcopy> numbers, @Nullable String host) {

        /** @return its hardware line and marks in words, as a read says them; empty for none */
        public @NonNull Microcopy note() {
            List<Microcopy> note = new ArrayList<>();
            if (this.cell.line() != null) {
                note.add(this.cell.line());
            }
            for (SpeedMachineCell.Mark mark : this.cell.marks()) {
                note.add(mark.label());
            }
            return Microcopy.list(note, ListStyle.UNITS);
        }
    }

    static final SubjectType<SpeedRow> SUBJECT = SubjectType.of(HohenheimIds.id("speed_machine_row"),
        SpeedRow.class, SpeedRow::key);

    /** @param name the computer's name; @param file its result file */
    public record AddInput(@Nullable String name, @Nullable DominoFile file) {
    }

    /** @param name the computer whose results go */
    public record RemoveInput(@Nullable String name) {
    }

    /** @param first a machine's name, or null; @param second another's, or null */
    public record ReadInput(@Nullable String first, @Nullable String second) {
    }

    private static final FormSpec ADD_FORM = FormSpec.builder()
        .add(Plain.of(StringField.builder(SpeedComputers.NAME).required()
            .label(HohenheimMicrocopy.SPEED.of("speed_add_name"))
            .help(HohenheimMicrocopy.SPEED.of("speed_add_name_help")).build()))
        .add(Upload.of(StringField.builder(SpeedComputers.FILE).required()
                .label(HohenheimMicrocopy.SPEED.of("speed_add_file"))
                .help(HohenheimMicrocopy.SPEED.of("speed_add_file_help")).build())
            .clearable(false).maxSizeBytes(SpeedComputers.FILE_BYTES).build())
        .build();

    /** Adds a computer's result file, or that computer's next run. */
    public static final Operation<Void, AddInput, Microcopy> ADD = Operation.declare(
            HohenheimIds.id("add_speed_result"))
        .happened(OperationSentences.of("add_speed_result"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("add_speed_result"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("add_speed_result_description"))
        .icon(Icon.of("file-arrow-up"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(ADD_FORM, AddInput.class, values -> new AddInput(
            values.coerced().get(SpeedComputers.NAME) instanceof String name ? name : null,
            values.coerced().get(SpeedComputers.FILE) instanceof DominoFile file ? file : null)))
        .result(Microcopy.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /**
     * Removes a computer added by hand with every run of it, named.
     *
     * AIDEV-NOTE: not a row action on the computer's own row, as an operator would expect: a ROW placement takes an
     * operation over one row, an assistant's tool routes only a coded record or none, the rows of this view have no
     * code, and an operation kept from assistants is refused (HohenheimMcpTest.theExcusesOnlyShrink). So the header's
     * Remove asks the computer by name, as the assistant's server_speed_set remove_computer does.
     */
    public static final Operation<Void, RemoveInput, Microcopy> REMOVE = Operation.declare(
            HohenheimIds.id("remove_speed_computer"))
        .happened(OperationSentences.of("remove_speed_computer"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("remove_speed_computer"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("remove_speed_computer_description"))
        .icon(Icon.of("trash"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(FormSpec.builder()
                .add(Select.of(StringField.builder(SpeedComputers.NAME).required()
                    .label(HohenheimMicrocopy.SPEED.of("speed_remove_name"))
                    .help(HohenheimMicrocopy.SPEED.of("speed_remove_name_help")).build())
                    .options(OptionSource.supplied(SpeedParts::computerOptions)).clearable(false).build())
                .build(), RemoveInput.class,
            values -> new RemoveInput(values.coerced().get(SpeedComputers.NAME) instanceof String name ? name : null)))
        .result(Microcopy.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Reads every machine side by side, and two of them beside each other when asked by name. */
    public static final Operation<Void, ReadInput, String> READ_ALL = Operation.declare(
            HohenheimIds.id("read_speed_side_by_side"))
        .happened(OperationSentences.of("read_speed_side_by_side"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("read_speed_side_by_side"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("read_speed_side_by_side_description"))
        .icon(Icon.of("gauge-high"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(FormSpec.builder()
                .add(Plain.of(StringField.builder(FIRST).label(HohenheimMicrocopy.SPEED.of("speed_pair_first"))
                    .help(HohenheimMicrocopy.SPEED.of("speed_pair_first_help")).build()))
                .add(Plain.of(StringField.builder(SECOND).label(HohenheimMicrocopy.SPEED.of("speed_pair_second"))
                    .help(HohenheimMicrocopy.SPEED.of("speed_pair_second_help")).build()))
                .build(), ReadInput.class,
            values -> new ReadInput(values.coerced().get(FIRST) instanceof String first ? first : null,
                values.coerced().get(SECOND) instanceof String second ? second : null)))
        .result(String.class)
        .facts(OperationFact.READ_ONLY)
        .register();

    static {
        OperationHandlers.attach(ADD)
            .availability((none, access) -> LinkedServers.hasMaster() ? managedHere() : null)
            .handle(call -> {
                AddInput input = Objects.requireNonNull(call.input(), "the add form is the input");
                if (input.file() == null) {
                    throw Violations.ofField(SpeedComputers.FILE, null,
                        HohenheimMicrocopy.SPEED.of("speed_add_file_missing"));
                }
                // The form's own bound does not hold on a tool's road: the size is judged before the file is read.
                SpeedComputers.refuseTooLarge(input.file().getSize());
                String name = input.name() == null ? "" : input.name().strip();
                boolean next = SpeedComputers.add(name, input.file().getText("UTF-8"),
                    SpeedOperations.askedBy(call.access()));
                return HohenheimMicrocopy.SPEED.of(next ? "speed_added_next" : "speed_added").withArg("computer",
                    name);
            });
        OperationHandlers.attach(REMOVE)
            .availability((none, access) -> LinkedServers.hasMaster() ? managedHere() : null)
            .handle(call -> removed(Objects.requireNonNull(call.input(), "the remove form is the input").name()));
        OperationHandlers.attach(READ_ALL).handle(call -> read(Objects.requireNonNull(call.input()),
            Objects.requireNonNull(call.access())));
    }

    private SpeedParts() {
    }

    /**
     * @return the words of a computer removed with its runs
     * @throws Violations when no computer added by hand carries that name
     */
    private static @NonNull Microcopy removed(@Nullable String name) {
        if (name == null || SpeedComputers.remove(name) == 0) {
            throw Violations.ofField(SpeedComputers.NAME, name, HohenheimMicrocopy.SPEED.of("speed_remove_none"));
        }
        return HohenheimMicrocopy.SPEED.of("speed_removed").withArg("computer", name.strip());
    }

    /** @return the view, a member of the Servers cluster */
    public static @NonNull PanelResource<SpeedRow> admin() {
        // Board FO178 screen 2: an empty cell stands empty (never "None"), and the machine's words wrap between words.
        TableSpec.Builder<SpeedRow> table = TableSpec.<SpeedRow>builder().blankWhenEmpty()
            .column(ColumnSpec.virtual(MACHINE, HohenheimMicrocopy.SPEED.of("speed_side_machine"))
                .renderer(HohenheimTemplateIds.CELL_SPEED_MACHINE).fills().wraps().build())
            .column(ColumnSpec.virtual(MEASURED, HohenheimMicrocopy.SPEED.of("speed_side_measured")).dateTime()
                .dateStyle(ColumnSpec.DateStyle.RECENT).subtext(KNOWN).build())
            .column(ColumnSpec.virtual(KNOWN, HohenheimMicrocopy.SPEED.of("speed_side_known"))
                .renderer(HohenheimTemplateIds.CELL_SPEED_KNOWN).hidden().build());
        for (Family family : Family.values()) {
            table.column(ColumnSpec.virtual(family.key(), SpeedWords.family(family))
                .alignment(ColumnSpec.Alignment.RIGHT).build());
        }
        TableSpec<SpeedRow> spec = table.build();
        return PanelResource.builder(HohenheimIds.id("speed"), HohenheimSlugs.SPEED, SUBJECT)
            .label(HohenheimMicrocopy.SPEED.of("speed_side_tab"))
            .recordLabel(HohenheimMicrocopy.SPEED.of("speed_side_record"))
            .description(HohenheimMicrocopy.SPEED.of("speed_side_hint"))
            .icon(Icon.of("gauge-high"))
            .navGroup(NavGroup.DEFAULT)
            .navOrder(42)
            .list(ResourceList.store(spec, StorePages.inMemory(spec, SpeedParts::rows,
                    (row, column) -> values(row).get(column.name())),
                    LiveFeed.of(AccessContext::actsAsPerson, SpeedRunModel.MODEL_ID))
                .chrome(ListChrome.MINIMAL.withVerbInHeader(true).withVerbInClusterHeading(true))
                .rowLink((row, request) -> row.host() == null ? null : CmsRoutes.subpage(request.panelSlug(),
                    HohenheimSlugs.HOSTS, row.host(), HohenheimSlugs.Tab.SPEED))
                .notice(SpeedParts::notice)
                .footnote(HohenheimMicrocopy.SPEED.of("speed_side_footnote")
                    .withArg("uneven", Percent.of(Math.round(Scoring.UNEVEN * 100))))
                .belowCompanion(ListCompanion.of(HohenheimTemplateIds.SPEED_PAIR)
                    .params((scope, request) -> Map.of("pair", pair(request))))
                .build())
            .reads(ResourceReads.<SpeedRow>typed(SpeedRow::key)
                .load((key, access) -> load(key))
                .values(SpeedParts::values)
                .build()
                .title(row -> Microcopy.literalOrNull(row.name())))
            .actions(List.of(addAction(), removeAction()))
            .build();
    }

    private static @NonNull PanelAction<SpeedRow> addAction() {
        return PanelAction.<SpeedRow, Microcopy>places(ADD, ActionPlacement.HEADER,
                (request, said) -> CmsActionResult.refreshWithToast(said))
            .label(HohenheimMicrocopy.SPEED.of("speed_add"))
            .icon(Icon.of("file-arrow-up"))
            .style(ActionStyle.OUTLINE)
            .inlineInHeader(true)
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SPEED.of("speed_add"))
                .body(HohenheimMicrocopy.SPEED.of("speed_add_lead"))
                .confirmLabel(HohenheimMicrocopy.SPEED.of("speed_add_confirm")).build())
            .build();
    }

    private static @NonNull PanelAction<SpeedRow> removeAction() {
        return PanelAction.<SpeedRow, Microcopy>places(REMOVE, ActionPlacement.HEADER,
                (request, said) -> CmsActionResult.refreshWithToast(said))
            .label(HohenheimMicrocopy.SPEED.of("speed_remove"))
            .icon(Icon.of("trash"))
            .style(ActionStyle.OUTLINE)
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SPEED.of("speed_remove"))
                .body(HohenheimMicrocopy.SPEED.of("speed_remove_lead"))
                .confirmLabel(HohenheimMicrocopy.SPEED.of("speed_remove")).style(ActionStyle.DESTRUCTIVE)
                .build())
            .build();
    }

    /** @return why a server another manages adds no computer: they are its master's */
    private static @NonNull Microcopy managedHere() {
        Row master = LinkedServers.master();
        return HohenheimMicrocopy.SPEED.of("speed_side_managed").withArg("master", master == null ? ""
            : String.valueOf((Object) master.get(LinkedServerModel.NAME)));
    }

    /** @return on a server another manages, where the full view is */
    private static @Nullable Microcopy notice(@NonNull AccessContext access) {
        return LinkedServers.hasMaster() ? managedHere() : null;
    }

    /** @return the machines of this request, read once for the list and its pair panel */
    private static @NonNull List<SpeedMachines.Machine> machines() {
        Conduit conduit = RouteScope.currentConduit();
        return conduit == null ? SpeedMachines.all() : conduit.memo(READ, SpeedMachines::all);
    }

    /** @return the rows an operator sees; none for anyone else (they name who measured and where) */
    static @NonNull List<SpeedRow> rows(@NonNull AccessContext access) {
        List<SpeedRow> rows = new ArrayList<>();
        if (!access.hasPermission(HohenheimSources.ADMIN_ACCESS)) {
            return rows;
        }
        for (SpeedMachines.Machine machine : machines()) {
            rows.add(rowOf(machine));
        }
        return rows;
    }

    private static @Nullable SpeedRow load(@NonNull String key) {
        SpeedMachines.Machine machine = SpeedMachines.of(key);
        return machine == null ? null : rowOf(machine);
    }

    private static @NonNull Map<String, Object> values(@NonNull SpeedRow row) {
        Map<String, Object> values = new HashMap<>(row.numbers());
        values.put(MACHINE, row.cell());
        values.put(MEASURED, row.measuredAt());
        values.put(KNOWN, row.measured());
        return values;
    }

    /**
     * @return a machine's row: its hardware line and marks, when it was measured, what is known of it, and its five
     *         numbers, each from the newest run not established disturbed in it, dated when that run is older
     */
    public static @NonNull SpeedRow rowOf(SpeedMachines.@NonNull Machine machine) {
        Map<String, Microcopy> numbers = new HashMap<>();
        boolean uneven = false;
        SpeedResults.Speed speed = machine.speed();
        if (machine.known().known().showsNumbers()) {
            for (Family family : Family.values()) {
                SpeedResults.Shown shown = speed.clean(family);
                if (shown == null) {
                    continue;
                }
                SpeedSummary.FamilySummary measured = shown.run().measured(family);
                SpeedSummary.Scored scored = shown.scored();
                Microcopy number = null;
                if (measured != null && measured.uneven() && scored.slowest() != null && scored.fastest() != null) {
                    uneven = true;
                    number = HohenheimMicrocopy.SPEED.of("speed_side_range")
                        .withArg("low", Math.round(scored.slowest())).withArg("high", Math.round(scored.fastest()));
                } else if (scored.score() != null) {
                    number = HohenheimMicrocopy.SPEED.of("speed_score").withArg("score", Math.round(scored.score()));
                }
                if (number != null) {
                    Instant own = speed.ownDate(shown);
                    numbers.put(family.key(), own == null ? number : HohenheimMicrocopy.SPEED.of("speed_side_number_on")
                        .withArg("number", number).withArg("at", own));
                }
            }
        }
        List<SpeedMachineCell.Mark> marks = new ArrayList<>();
        if (uneven) {
            marks.add(new SpeedMachineCell.Mark(HohenheimMicrocopy.SPEED.of("speed_side_uneven"),
                BadgeVariant.WARNING));
        }
        if ("battery".equals(machine.facts().get(Fact.POWER_SOURCE.key()))) {
            marks.add(new SpeedMachineCell.Mark(HohenheimMicrocopy.SPEED.of("speed_side_on_battery"),
                BadgeVariant.OUTLINE));
        }
        // Which Hohenheim holds a machine is its own piece after the name, never part of its hardware line; a computer
        // added by hand says so in its line, as the board has it.
        List<Microcopy> line = new ArrayList<>(hardware(machine.facts()));
        Microcopy where = null;
        switch (machine.origin()) {
            case OWN -> { }
            case MANAGED -> where = HohenheimMicrocopy.SPEED.of("speed_side_on_server")
                .withArg("server", Objects.requireNonNull(machine.server()));
            case ADDED -> line.add(HohenheimMicrocopy.SPEED.of("speed_side_added"));
        }
        SpeedMachineCell cell = new SpeedMachineCell(machine.name(), where,
            line.isEmpty() ? null : Microcopy.list(line, ListStyle.UNITS), marks);
        return new SpeedRow(machine.key(), machine.name(), cell, machine.known().known().showsNumbers()
            ? machine.measuredAt() : null, measuredOf(machine), numbers, machine.host());
    }

    /**
     * @return what is known of a machine in words: SpeedKnown's words for a managed server's ("Does not answer since
     *         ...; shown as it last told it, taken at ..."), "Never measured" or "Not measured in the last six months"
     *         for one without a run in reach, null for numbers simply its own
     */
    private static @Nullable Microcopy measuredOf(SpeedMachines.@NonNull Machine machine) {
        Microcopy known = machine.known().words();
        if (known != null) {
            return known;
        }
        return machine.measuredAt() == null ? machine.speed().unmeasured() : null;
    }

    /**
     * @return "AMD Ryzen 9 5950X", "16 cores", "a real machine": the parts of its hardware line it said about itself,
     *         each left out when not said (never "0 cores", never "not known" in the line); the cores worded as its
     *         Speed tab words them (SpeedWords.cores)
     */
    private static @NonNull List<Microcopy> hardware(@NonNull Map<String, Object> facts) {
        List<Microcopy> parts = new ArrayList<>();
        for (Fact fact : List.of(Fact.PROCESSOR_MODEL, Fact.MACHINE_KIND)) {
            Object value = fact.known(facts.get(fact.key()));
            if (value != null) {
                parts.add(SpeedWords.factValue(fact, value));
            }
            if (fact == Fact.PROCESSOR_MODEL) {
                Microcopy cores = SpeedWords.cores(facts);
                if (cores != null) {
                    parts.add(cores);
                }
            }
        }
        return parts;
    }

    private static @NonNull List<FieldOption<String>> computerOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (String name : SpeedResults.computerNames().keySet()) {
            options.add(FieldOption.of(name, Microcopy.literal(name)));
        }
        return options;
    }

    /** @return the pair panel for the address's two picks */
    private static @NonNull SpeedPair pair(@NonNull PanelRequest request) {
        AccessContext reader = request.access();
        List<SpeedMachines.Machine> machines = reader.hasPermission(HohenheimSources.ADMIN_ACCESS) ? machines()
            : List.of();
        List<SpeedPair.Option> options = new ArrayList<>();
        for (SpeedMachines.Machine machine : machines) {
            options.add(new SpeedPair.Option(machine.key(), machine.name()));
        }
        String first = request.address().queryParam(FIRST);
        String second = request.address().queryParam(SECOND);
        SpeedMachines.Machine one = find(machines, first);
        SpeedMachines.Machine two = find(machines, second);
        Microcopy heading = null;
        Microcopy lead = null;
        List<SpeedPair.Line> lines = new ArrayList<>();
        if (one != null && two != null) {
            heading = HohenheimMicrocopy.SPEED.of("speed_pair_heading").withArg("first", one.name())
                .withArg("second", two.name());
            lead = beside(one, two, lines, reader);
        }
        return new SpeedPair(reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_title")),
            reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_first")),
            reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_second")),
            reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_compare")), options,
            one == null ? null : one.key(), two == null ? null : two.key(),
            heading == null ? null : reader.text(heading), lead == null ? null : reader.text(lead), lines);
    }

    private static SpeedMachines.@Nullable Machine find(@NonNull List<SpeedMachines.Machine> machines,
                                                        @Nullable String key) {
        if (key == null) {
            return null;
        }
        for (SpeedMachines.Machine machine : machines) {
            if (machine.key().equals(key) || machine.name().equalsIgnoreCase(key)) {
                return machine;
            }
        }
        return null;
    }

    /**
     * Puts two machines beside each other by the program's own comparison (Comparison.beside): what differs, what is
     * the same in one line, and what is not compared and why.
     *
     * @return the panel's lead: "What differs, besides the numbers", or why there is nothing to compare
     */
    private static @NonNull Microcopy beside(SpeedMachines.@NonNull Machine one, SpeedMachines.@NonNull Machine two,
                                             @NonNull List<SpeedPair.Line> lines, @NonNull AccessContext reader) {
        Comparison.Kept first = one.kept();
        Comparison.Kept second = two.kept();
        if (first == null || second == null) {
            return HohenheimMicrocopy.SPEED.of("speed_pair_none").withArg("machine",
                first == null ? one.name() : two.name());
        }
        Comparison.Beside beside = Comparison.beside(first, second);
        String against = reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_against"));
        for (Comparison.FactChange change : beside.differ()) {
            // A fact of texts by name (the kernel's protections) says which of its names differ; the tab's facts
            // hold the whole values one step away. Every other fact stands as its two compared values.
            Microcopy names = SpeedWords.namesDiffer(change.fact(), change.from(), change.to());
            lines.add(names != null ? new SpeedPair.Line("differs", reader.text(SpeedWords.fact(change.fact())),
                reader.text(names), null, null)
                : new SpeedPair.Line("differs", reader.text(SpeedWords.fact(change.fact())),
                    reader.text(SpeedWords.comparedValue(change.fact(), change.from())),
                    reader.text(SpeedWords.comparedValue(change.fact(), change.to())), against));
        }
        List<Microcopy> otherOptions = new ArrayList<>();
        for (String option : Comparison.otherOptions(first.facts(), second.facts())) {
            otherOptions.add(Microcopy.literal(option));
        }
        boolean promiseSaid = false;
        for (Comparison.FamilyBeside family : beside.families()) {
            if (family.notBeside() != null) {
                lines.add(new SpeedPair.Line("apart", reader.text(SpeedWords.family(family.family())),
                    reader.text(SpeedWords.beside(family.notBeside()).withArg("first", one.name())
                        .withArg("second", two.name()).withArg("options", Microcopy.list(otherOptions))), null,
                    null));
            } else if (family.family().onDisk() && beside.promiseNotKnown()) {
                // Jelle's ruling: an unknown promise is said beside the numbers it stands next to, never refused.
                lines.add(new SpeedPair.Line("apart", reader.text(SpeedWords.family(family.family())),
                    reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_promise_not_known")), null, null));
                promiseSaid = true;
            }
        }
        for (Fact fact : beside.notKnown()) {
            if (promiseSaid && fact == Fact.FOLDER_SYNC_PROMISE) {
                continue;
            }
            boolean firstKnows = Comparison.comparable(fact, first.facts()) != null;
            lines.add(new SpeedPair.Line("apart", reader.text(SpeedWords.fact(fact)),
                reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_not_known").withArg("machine",
                    firstKnows ? two.name() : one.name())), null, null));
        }
        if (!beside.same().isEmpty()) {
            // Board FO178 screen 2: what is the same stands last, in one line, each fact worded as the tab's facts
            // say it ("Linux", "4 threads", "70% full"), never as a label and a raw value.
            List<Microcopy> same = new ArrayList<>();
            for (Fact fact : beside.same()) {
                same.add(SpeedWords.said(fact, first.facts()));
            }
            lines.add(new SpeedPair.Line("same", reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_same")),
                reader.text(Microcopy.list(same)), null, null));
        }
        return HohenheimMicrocopy.SPEED.of("speed_pair_lead");
    }

    /** @return the side-by-side list as an assistant reads it, and the two asked beside each other */
    private static @NonNull String read(@NonNull ReadInput input, @NonNull AccessContext reader) {
        List<String> said = new ArrayList<>();
        List<SpeedMachines.Machine> machines = machines();
        for (SpeedMachines.Machine machine : machines) {
            SpeedRow row = rowOf(machine);
            List<Microcopy> numbers = new ArrayList<>();
            for (Family family : Family.values()) {
                Microcopy number = row.numbers().get(family.key());
                if (number != null) {
                    numbers.add(HohenheimMicrocopy.SPEED.of("speed_read_run_number")
                        .withArg("family", SpeedWords.family(family)).withArg("score", reader.text(number)));
                }
            }
            // The same date and words the list's Measured cell shows, from the same row; a line is built from the
            // parts that exist, each its own sentence (never "Never measured. . ").
            List<Microcopy> when = new ArrayList<>();
            if (row.measuredAt() != null) {
                when.add(HohenheimMicrocopy.SPEED.of("speed_side_at").withArg("at", row.measuredAt()));
            }
            if (row.measured() != null) {
                when.add(row.measured());
            }
            List<Microcopy> sentences = new ArrayList<>();
            if (!when.isEmpty()) {
                sentences.add(HohenheimMicrocopy.SPEED.of("speed_side_read_sentence")
                    .withArg("words", Microcopy.list(when)));
            }
            if (row.cell().line() != null || !row.cell().marks().isEmpty()) {
                sentences.add(HohenheimMicrocopy.SPEED.of("speed_side_read_sentence").withArg("words", row.note()));
            }
            if (!numbers.isEmpty()) {
                sentences.add(HohenheimMicrocopy.SPEED.of("speed_side_read_sentence").withArg("words", numbers));
            }
            Microcopy named = row.cell().where() == null ? Microcopy.literal(row.name())
                : HohenheimMicrocopy.SPEED.of("speed_side_read_machine_where").withArg("machine", row.name())
                    .withArg("where", row.cell().where());
            said.add(reader.text(HohenheimMicrocopy.SPEED.of("speed_side_read_line").withArg("machine", named)
                .withArg("sentences", SpeedTab.sentences(reader, sentences))));
        }
        if (said.isEmpty()) {
            said.add(reader.text(HohenheimMicrocopy.SPEED.of("speed_side_read_none")));
        }
        SpeedMachines.Machine one = find(machines, input.first());
        SpeedMachines.Machine two = find(machines, input.second());
        if (input.first() != null || input.second() != null) {
            if (one == null || two == null) {
                said.add(reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_unknown")));
            } else {
                List<SpeedPair.Line> lines = new ArrayList<>();
                said.add(reader.text(HohenheimMicrocopy.SPEED.of("speed_pair_heading").withArg("first", one.name())
                    .withArg("second", two.name())) + ": " + reader.text(beside(one, two, lines, reader)));
                for (SpeedPair.Line line : lines) {
                    said.add(line.label() + ": " + line.said());
                }
            }
        }
        return String.join("\n", said);
    }
}
