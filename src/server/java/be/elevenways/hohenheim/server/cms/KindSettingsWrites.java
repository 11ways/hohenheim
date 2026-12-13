package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimOperations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.protoblast.common.dry.MapEntryFields;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.submit.InactiveEntries;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.SchemaField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.history.ChangeOp;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationHandlers.Attachment;
import be.elevenways.zenit.server.operation.PatchBase;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A family of records that keep their kind's own settings in a settings map (app kinds, site kinds): each kind's
 * settings declaration becomes one create and one change operation, the change refusing a record of another kind
 * unless the call says {@link #CHANGE_KIND}, and landing what it sends on the record's stored settings.
 *
 * AIDEV-NOTE: the one home of the kind-tool mechanism (later database, stack and host kinds declare a family too).
 * A family says only what differs: its common fields, its extra entries, its gate and command, and its own create and
 * change writers, which run through the panel resource so its gates and hooks decide as they do for the form.
 *
 * AIDEV-NOTE: a family whose records are made from templates declares those ({@link Family#templates}): each kind then
 * has a third operation writing the same declared settings, through the same entries, onto a template of the kind, so
 * a template takes its kind's settings by the kind's own tool and no second schema or parser exists for it.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class KindSettingsWrites {

    /** The argument turning a record of another kind into this kind. */
    public static final String CHANGE_KIND = "change_kind";

    private KindSettingsWrites() {
    }

    /** Attaches the family's input checks before either write claims its request. */
    @FunctionalInterface
    interface Admission {
        void attach(@NonNull Kind kind, @NonNull Attachment<Void, OperationInput.Values, Integer> create,
                    @NonNull Attachment<Row, OperationInput.Values, String> change);
    }

    /** A family's create: the record made of one kind from the call's input, answering its key. */
    @FunctionalInterface
    public interface Creates {
        @NonNull Integer create(@NonNull Kind kind, OperationInput.@NonNull Values input,
                                @NonNull AccessContext caller);
    }

    /** A family's change of a record the call may change, answering the names of what it wrote. */
    @FunctionalInterface
    public interface Changes {

        /**
         * @param sent   the entries the call sent, {@link #CHANGE_KIND} left out
         * @param turned whether the record is of another kind and the call turns it into this one
         */
        @NonNull String change(@NonNull Kind kind, @NonNull Row record, OperationInput.@NonNull Values input,
                               @NonNull Set<String> sent, boolean turned, @NonNull AccessContext caller);
    }

    /**
     * A family's change of a template's settings, answering the names of what it wrote.
     *
     * @param sent the entries the call sent
     */
    @FunctionalInterface
    public interface TemplateChanges {
        @NonNull String change(@NonNull Kind kind, @NonNull Row template, OperationInput.@NonNull Values input,
                               @NonNull Set<String> sent, @NonNull AccessContext caller);
    }

    /**
     * The templates a family's records are made from: their subject, the fields their kind and settings are stored
     * in, who reaches their change, the command it runs as and its writer.
     */
    public record Templates(@NonNull Identifier model, @NonNull SubjectType<Row> subject,
                            @NonNull Field<?, ?> idField, @NonNull Field<?, ?> kindField,
                            @NonNull Field<?, ?> settingsField, @NonNull OperationGate gate,
                            @NonNull OperationCommand command, @NonNull TemplateChanges writer) {
    }

    /**
     * One kind's create and change.
     *
     * @param id       the kind's id, as a record stores it
     * @param settings the kind's settings an assistant gives by name
     * @param tool     the tool that creates and changes a record of the kind
     * @param described the tool's description, under a key that stays when the tool's name follows a new word
     * @param thing    what a create makes, as a refusal names it
     * @param needs    the arguments a create cannot do without
     * @param template the change of a template's settings of this kind, null for a family without templates
     */
    public record Kind(@NonNull Family family, @NonNull Identifier id, @NonNull Schema schema,
                       @NonNull List<Field<?, ?>> settings, @NonNull String tool, @NonNull Microcopy described,
                       @NonNull Microcopy thing, @NonNull List<String> needs,
                       @NonNull Operation<Void, OperationInput.Values, Integer> create,
                       @NonNull Operation<Row, OperationInput.Values, String> change,
                       @Nullable Operation<Row, OperationInput.Values, String> template) {

        /** @return whether the record is of this kind */
        public boolean holds(@NonNull Row record) {
            return this.id.toString().equals(String.valueOf(record.get(this.family.kindField.getName())));
        }

        /** @return whether the template makes records of this kind; false for a family without templates */
        public boolean makes(@NonNull Row template) {
            Templates templates = this.family.templates;
            return templates != null
                && this.id.toString().equals(String.valueOf(template.get(templates.kindField().getName())));
        }
    }

    /** @return a family of the model's records, their kind and settings stored in the given fields */
    public static @NonNull Family family(@NonNull String noun, @NonNull Identifier model,
                                         @NonNull SubjectType<Row> subject, @NonNull Field<?, ?> idField,
                                         @NonNull Field<?, ?> kindField, @NonNull Field<?, ?> settingsField) {
        return new Family(noun, model, subject, idField, kindField, settingsField);
    }

    /**
     * What a family's kinds share. Configure it fully before its first {@link #kind}: each kind is registered with
     * the family as it stands.
     */
    public static final class Family {

        private final String noun;
        private final Identifier model;
        private final SubjectType<Row> subject;
        private final Field<?, ?> idField;
        private final Field<?, ?> kindField;
        private final Field<?, ?> settingsField;
        private final List<Kind> kinds = new ArrayList<>();
        private List<Field<?, ?>> common = List.of();
        private Function<Schema, List<Field<?, ?>>> settings = schema -> List.copyOf(schema.getFields().values());
        private Function<Identifier, List<FormEntry>> createEntries = kind -> List.of();
        private Function<Identifier, List<FormEntry>> changeEntries = kind -> List.of();
        private OperationGate changeGate = OperationGate.open();
        private OperationCommand creates;
        private OperationCommand changes;
        private Creates creator;
        private Changes changer;
        private @Nullable Admission admission;
        private @Nullable Templates templates;

        private Family(@NonNull String noun, @NonNull Identifier model, @NonNull SubjectType<Row> subject,
                       @NonNull Field<?, ?> idField, @NonNull Field<?, ?> kindField,
                       @NonNull Field<?, ?> settingsField) {
            this.noun = noun;
            this.model = model;
            this.subject = subject;
            this.idField = idField;
            this.kindField = kindField;
            this.settingsField = settingsField;
        }

        /** Declares the record's own settings beside its kind's, entries of both the create and the change. */
        public @NonNull Family common(@NonNull List<Field<?, ?>> fields) {
            this.common = List.copyOf(fields);
            return this;
        }

        /** Declares which of a kind's declared settings an assistant gives by name: all of them unless said. */
        public @NonNull Family settings(@NonNull Function<Schema, List<Field<?, ?>>> settings) {
            this.settings = settings;
            return this;
        }

        /** Declares the entries a create of a kind takes beside the common ones and the kind's settings. */
        public @NonNull Family createEntries(@NonNull Function<Identifier, List<FormEntry>> entries) {
            this.createEntries = entries;
            return this;
        }

        /** Declares the entries a change of a kind takes beside the common ones and the kind's settings. */
        public @NonNull Family changeEntries(@NonNull Function<Identifier, List<FormEntry>> entries) {
            this.changeEntries = entries;
            return this;
        }

        /** Declares who reaches a change: open unless said, the writer then judging the caller. */
        public @NonNull Family changeGate(@NonNull OperationGate gate) {
            this.changeGate = gate;
            return this;
        }

        /** Declares the commands creates and changes run as, so the same request id answers the first result. */
        public @NonNull Family commands(@NonNull OperationCommand creates, @NonNull OperationCommand changes) {
            this.creates = creates;
            this.changes = changes;
            return this;
        }

        @NonNull Family admission(@NonNull Admission admission) {
            this.admission = admission;
            return this;
        }

        /** Declares the family's writers. */
        public @NonNull Family writers(@NonNull Creates creator, @NonNull Changes changer) {
            this.creator = creator;
            this.changer = changer;
            return this;
        }

        /** Declares the templates the family's records are made from, so each kind writes a template's settings too. */
        public @NonNull Family templates(@NonNull Templates templates) {
            this.templates = templates;
            return this;
        }

        /** @return every kind declared, in the order their tools are offered */
        public @NonNull List<Kind> kinds() {
            return List.copyOf(this.kinds);
        }

        /** @return the common fields */
        public @NonNull List<Field<?, ?>> commonFields() {
            return this.common;
        }

        /**
         * Declares one kind: its create and change operations, ids {@code create_<word>} and {@code change_<word>},
         * labelled and described by the Hohenheim microcopy of those ids, and its tool {@code <noun>_<stem>_set} named
         * by the model's assistant noun, described by the catalog key {@code mcp_tool_<family>_<stem>_set}.
         *
         * @param word  the stored operation word, never renamed
         * @param stem  the kind's part of its tool name
         * @param needs the arguments a create cannot do without besides the name
         */
        public @NonNull Kind kind(@NonNull Identifier id, @NonNull Schema schema, @NonNull String word,
                                  @NonNull String stem, @NonNull Microcopy thing, @NonNull String @NonNull ... needs) {
            Objects.requireNonNull(this.creator, "a family declares its writers before its kinds");
            Objects.requireNonNull(this.creates, "a family declares its commands before its kinds");
            String tool = AssistantNoun.of(this.model) + "_" + stem + "_set";
            Microcopy described = HohenheimMicrocopy.HOHENHEIM.of("mcp_tool_" + this.noun + "_" + stem + "_set");
            List<Field<?, ?>> declared = List.copyOf(this.settings.apply(schema));
            FormSpec.Builder created = FormSpec.builder();
            FormSpec.Builder changed = FormSpec.builder();
            for (Field<?, ?> field : this.common) {
                created.add(field);
                changed.add(field);
            }
            for (FormEntry entry : this.createEntries.apply(id)) created.add(entry);
            for (FormEntry entry : this.changeEntries.apply(id)) changed.add(entry);
            changed.add(Plain.of(BooleanField.builder(CHANGE_KIND).defaultValue(false)
                .help(HohenheimMicrocopy.HELP.of(this.noun + "_change_kind")).build()));
            for (Field<?, ?> field : declared) {
                created.add(entryOf(field));
                changed.add(entryOf(field));
            }
            Operation<Void, OperationInput.Values, Integer> create = Operation.declare(HohenheimIds.id("create_" + word))
                .label(HohenheimMicrocopy.HOHENHEIM.of("create_" + word))
                .description(HohenheimMicrocopy.HOHENHEIM.of("create_" + word + "_description"))
                .happened(ChangeOp.CREATE.happened())
                .noSubject()
                // Any account reaches the create: its writer judges the caller as the panel's create does.
                .gate(OperationGate.open())
                .input(OperationInput.derived(created.build()))
                .result(Integer.class)
                .createdRecord(this.model, key -> key)
                .facts(OperationFact.IDEMPOTENT)
                .command(this.creates)
                .register();
            Operation<Row, OperationInput.Values, String> change = Operation.declare(HohenheimIds.id("change_" + word))
                .label(HohenheimMicrocopy.HOHENHEIM.of("change_" + word))
                .description(HohenheimMicrocopy.HOHENHEIM.of("change_" + word + "_description"))
                .happened(ChangeOp.UPDATE.happened())
                .one(this.subject)
                .gate(this.changeGate)
                .input(OperationInput.derived(changed.build()))
                .result(String.class)
                .patchable()
                .facts(OperationFact.IDEMPOTENT)
                .command(this.changes)
                .register();
            List<String> needed = new ArrayList<>(List.of("name"));
            needed.addAll(List.of(needs));
            Operation<Row, OperationInput.Values, String> template = this.templates == null ? null
                : this.templateChange(word, declared);
            Kind kind = new Kind(this, id, schema, declared, tool, described, thing, List.copyOf(needed), create,
                change, template);
            var creation = OperationHandlers.attach(create);
            // A record of another kind is a subject too: its change refuses it in words naming its kind's tool, unless
            // the call turns it into this kind.
            var changing = OperationHandlers.attach(change)
                .patchBase(PatchBase.ofValues(change, (record, access) -> this.stored(kind,
                    Objects.requireNonNull(record))))
                .preflight((record, input) -> checkKind(kind, record, input));
            if (this.admission != null) this.admission.attach(kind, creation, changing);
            creation.handle(call -> this.creator.create(kind, Objects.requireNonNull(call.input()),
                Objects.requireNonNull(call.access(), "a create has its caller")));
            changing.handle(call -> this.changed(kind, call.subject(), Objects.requireNonNull(call.input()),
                call.patched(), Objects.requireNonNull(call.access(), "a change has its caller")));
            if (template != null) {
                OperationHandlers.attach(template)
                    .patchBase(PatchBase.ofValues(template, (record, access) -> this.storedSettings(kind,
                        Objects.requireNonNull(record), Objects.requireNonNull(this.templates).settingsField())))
                    .handle(call -> this.templated(kind, call.subject(), Objects.requireNonNull(call.input()),
                        call.patched(), Objects.requireNonNull(call.access(), "a change has its caller")));
            }
            this.kinds.add(kind);
            return kind;
        }

        /**
         * @return what a create of the kind writes from the call: the kind, the common fields and the kind's settings
         *     the call gives, the settings as one map under the family's settings field
         */
        public @NonNull Map<String, Object> created(@NonNull Kind kind, OperationInput.@NonNull Values input) {
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put(this.kindField.getInputName(), kind.id().toString());
            for (Field<?, ?> field : this.common) {
                Object given = input.get(field.getInputName());
                if (given != null) raw.put(field.getInputName(), given);
            }
            raw.put(this.settingsField.getInputName(), createSettings(kind, input));
            return raw;
        }

        @NonNull Map<String, Object> createSettings(@NonNull Kind kind, OperationInput.@NonNull Values input) {
            Map<String, Object> settings = new LinkedHashMap<>();
            for (Field<?, ?> field : kind.settings()) {
                Object given = input.get(field.getInputName());
                if (given != null) settings.put(field.getInputName(), given);
            }
            return settings;
        }

        private boolean checkKind(@NonNull Kind kind, @NonNull Row record, OperationInput.@NonNull Values input) {
            boolean turned = !kind.holds(record);
            if (turned && !Boolean.TRUE.equals(input.get(CHANGE_KIND))) throw this.otherKind(record);
            return turned;
        }

        private @NonNull String changed(@NonNull Kind kind, @NonNull Row record, OperationInput.@NonNull Values input,
                                        @Nullable Set<String> patched, @NonNull AccessContext caller) {
            Set<String> sent = new LinkedHashSet<>(patched != null ? patched : input.coerced().keySet());
            sent.remove(CHANGE_KIND);
            boolean turned = checkKind(kind, record, input);
            String written = this.changer.change(kind, record, input, sent, turned, caller);
            return changedLine(RecordCodes.codeUnjudged(this.model, String.valueOf(record.get(this.idField
                .getName()))), written);
        }

        /**
         * Declares a kind's template change, id {@code template_<word>}: the kind's declared settings, each by the same
         * entry its create and change take, onto a template of the kind.
         */
        private @NonNull Operation<Row, OperationInput.Values, String> templateChange(
                @NonNull String word, @NonNull List<Field<?, ?>> declared) {
            Templates templates = Objects.requireNonNull(this.templates);
            FormSpec.Builder form = FormSpec.builder();
            for (Field<?, ?> field : declared) form.add(entryOf(field));
            return HohenheimOperations.worded("template_" + word)
                .happened(ChangeOp.UPDATE.happened())
                .one(templates.subject())
                .gate(templates.gate())
                .input(OperationInput.derived(form.build()))
                .result(String.class)
                .patchable()
                .facts(OperationFact.IDEMPOTENT)
                .command(templates.command())
                .register();
        }

        /** Writes a template's settings of this kind, refusing a template of another kind by its own kind's tool. */
        private @NonNull String templated(@NonNull Kind kind, @NonNull Row template,
                                          OperationInput.@NonNull Values input, @Nullable Set<String> patched,
                                          @NonNull AccessContext caller) {
            Templates templates = Objects.requireNonNull(this.templates);
            String code = RecordCodes.codeUnjudged(templates.model(), String.valueOf(template.get(templates.idField()
                .getName())));
            if (!kind.makes(template)) {
                Kind own = this.kinds.stream().filter(each -> each.makes(template)).findFirst().orElse(null);
                throw otherKind("template_kind_other", code, String.valueOf(template.get(templates.kindField()
                    .getName())), own);
            }
            Set<String> sent = new LinkedHashSet<>(patched != null ? patched : input.coerced().keySet());
            return changedLine(code, templates.writer().change(kind, template, input, sent, caller));
        }

        /** @return the refusal of a record of another kind, naming the tool of its own kind where one exists */
        private @NonNull Violations otherKind(@NonNull Row record) {
            String stored = String.valueOf(record.get(this.kindField.getName()));
            return otherKind(this.noun + "_kind_other", RecordCodes.codeUnjudged(this.model,
                    String.valueOf(record.get(this.idField.getName()))), stored,
                this.kinds.stream().filter(each -> each.id().toString().equals(stored)).findFirst().orElse(null));
        }

        /**
         * @param key the refusal's words naming the kind's own tool; {@code key + "_untooled"} where it has none
         * @return the refusal of a record (an app, a template) of the stored kind, naming that kind's tool
         */
        private static @NonNull Violations otherKind(@NonNull String key, @Nullable String code,
                                                     @NonNull String stored, @Nullable Kind own) {
            Identifier parsed = Identifier.tryParse(stored);
            Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(own == null ? key + "_untooled" : key)
                .withArg("code", String.valueOf(code)).withArg("kind", parsed == null ? stored : parsed.getPath());
            return Violations.ofForm(own == null ? words : words.withArg("tool", own.tool()));
        }

        /**
         * @return the record's stored values in its kind's change input: its common fields and the settings this
         *     kind declares, which a record of another kind keeps only where this kind declares them too
         */
        private @NonNull Map<String, Object> stored(@NonNull Kind kind, @NonNull Row record) {
            Map<String, Object> values = new LinkedHashMap<>();
            for (Field<?, ?> field : this.common) values.put(field.getInputName(), record.get(field.getName()));
            values.putAll(this.storedSettings(kind, record, this.settingsField));
            return values;
        }

        /** @return the settings this kind declares as the record (an app, a template) stores them, by input name */
        private @NonNull Map<String, Object> storedSettings(@NonNull Kind kind, @NonNull Row record,
                                                            @NonNull Field<?, ?> settingsField) {
            Map<String, Object> values = new LinkedHashMap<>();
            Map<String, Object> settings = RawValues.map(record.get(settingsField.getName()));
            for (Field<?, ?> field : kind.settings()) {
                values.put(field.getInputName(), settings.get(field.getName()));
            }
            return values;
        }
    }

    /**
     * One argument naming a linked record by its code, written into the record's own column, so a read and a refusal
     * of that column name it back by the argument.
     *
     * @param kinds      whether a record of a kind takes it; every kind's record does when null
     * @param createOnly whether only a create takes it (an app's host), never a change
     */
    record Link(@NonNull String argument, @NonNull Microcopy help, @NonNull Identifier model,
                @NonNull Field<?, ?> column, @Nullable Predicate<Identifier> kinds, boolean createOnly) {

        /** @return the same link, taken only by the records of the kinds the test accepts */
        @NonNull Link onlyFor(@NonNull Predicate<Identifier> test) {
            return new Link(this.argument, this.help, this.model, this.column, test, this.createOnly);
        }

        /** @return the same link, taken by a create alone */
        @NonNull Link onCreateOnly() {
            return new Link(this.argument, this.help, this.model, this.column, this.kinds, true);
        }

        /** @return whether a record of the kind takes this link */
        boolean takenBy(@NonNull Identifier kind) {
            return this.kinds == null || this.kinds.test(kind);
        }
    }

    /** @return a link every kind's record takes, on a create and a change alike */
    static @NonNull Link link(@NonNull String argument, @NonNull Microcopy help, @NonNull Identifier model,
                              @NonNull Field<?, ?> column) {
        return new Link(argument, help, model, column, null, false);
    }

    /** The links a family's records take, declared once: their tool entries per kind and the columns they write. */
    static final class Links {

        private final List<Link> links;

        private Links(@NonNull List<Link> links) {
            this.links = List.copyOf(links);
        }

        /** @return the entries a create (or a change) of a record of the kind takes, in declaration order */
        @NonNull List<FormEntry> entries(@NonNull Identifier kind, boolean creating) {
            List<FormEntry> entries = new ArrayList<>();
            for (Link link : this.links) {
                if (link.takenBy(kind) && (creating || !link.createOnly())) {
                    entries.add(OperationForms.recordId(link.argument(), link.help(), link.model(), link.column()));
                }
            }
            return entries;
        }

        /** @return the links a change sets or clears, in declaration order */
        @NonNull List<Link> changeable() {
            return this.links.stream().filter(link -> !link.createOnly()).toList();
        }

        /** @return the links a record of the kind takes, in declaration order */
        @NonNull List<Link> takenBy(@NonNull Identifier kind) {
            return this.links.stream().filter(link -> link.takenBy(kind)).toList();
        }

        /** @return each link's argument to the column it writes, for {@link #speaking} */
        @NonNull Map<String, Field<?, ?>> columns() {
            Map<String, Field<?, ?>> columns = new LinkedHashMap<>();
            for (Link link : this.links) columns.put(link.argument(), link.column());
            return columns;
        }

        /** @return whether a record of the kind takes the link of this argument */
        boolean takes(@NonNull String argument, @NonNull Identifier kind) {
            return this.links.stream().anyMatch(link -> link.argument().equals(argument) && link.takenBy(kind));
        }
    }

    /** @return the links, declared once per family */
    static @NonNull Links links(@NonNull Link @NonNull ... links) {
        return new Links(List.of(links));
    }

    /**
     * @return the setting's entry as the panel derives it, or the field itself where the panel draws an editor of its
     *     own over the field's text (a repository picked from its provider): the tool takes that text. A key naming a
     *     record of a coded kind ({@code FieldAttributes.NAMES_RECORD_OF}) is taken as that record's code, read back
     *     under the same name.
     */
    static @NonNull FormEntry entryOf(@NonNull Field<?, ?> field) {
        RecordModels named = field.getAttribute(FieldAttributes.NAMES_RECORD_OF);
        Microcopy help = field.getAttribute(FieldAttributes.HELP);
        if (named != null && !(field instanceof StringField) && named.models().size() == 1 && help != null) {
            return OperationForms.recordId(field.getInputName(), help, named.models().get(0), field);
        }
        FormEntry derived = FieldFormEntryRegistry.INSTANCE.deriveEntry(field);
        return derived instanceof FormEntry.Embedded embedded && embedded.jsonSchema() == null
            ? Plain.of(field) : derived;
    }

    /** @return whether a record of the kind keeps the field inside its kind-shaped map (a rule's data, a config) */
    static boolean takes(@NonNull SchemaField container, @NonNull String kind, @NonNull String field) {
        Schema schema = container.resolveSchemaForSiblingValue(kind);
        return schema != null && schema.getField(field) != null;
    }

    /**
     * Refuses an argument a record of its kind does not take, in the core's words (InactiveEntries), naming the kinds
     * that take it by their words; the value is never echoed.
     *
     * @param kindArgument the argument the caller names the kind by
     * @param kind         the kind the record is of, as stored
     * @throws Violations naming the argument and the kinds that take it, while a record of {@code kind} does not
     * @throws IllegalStateException for a container with no kind sibling or a field no kind takes: a declaration
     *     defect, never a silent pass
     */
    static void requireTaken(@NonNull String argument, @NonNull String kindArgument, @NonNull String kind,
                             @NonNull SchemaField container, @NonNull Field<?, ?> field) {
        EnumField kindField = container.resolveSiblingEnumField();
        List<String> kinds = new ArrayList<>();
        if (kindField != null) {
            for (String member : kindField.getValues().keySet()) {
                if (takes(container, member, field.getName())) kinds.add(member);
            }
        }
        if (kindField == null || kinds.isEmpty()) {
            throw new IllegalStateException(argument + " is taken by no kind of " + container.getName());
        }
        FormSpec spec = FormSpec.builder().add(Plain.of(kindField)).add(Plain.of(field))
            .showWhen(field.getInputName(), kindField.getInputName(), kinds.toArray(String[]::new)).build();
        InactiveEntries.requireActive(spec, field.getInputName(), Map.of(kindField.getInputName(), kind),
            new InactiveEntries.Naming() {
                @Override
                public @NonNull String entry(@NonNull String name) {
                    return name.equals(kindField.getInputName()) ? kindArgument : argument;
                }

                @Override
                public @NonNull String token(@NonNull String selector, @NonNull Object token) {
                    return PanelRecordWrites.wordOf(String.valueOf(token));
                }
            });
    }

    /** @return what a change answers: the record's code and the names of the settings it wrote */
    static @NonNull String changedLine(@Nullable String code, @NonNull String written) {
        return code + " changed: " + (written.isBlank() ? "nothing" : written);
    }

    /**
     * Puts back the stored settings keys the kind does not declare, which its closed-world sub-form cannot post and so
     * drops: a save writes only what it was sent. The caller asks this only when the save keeps the kind; a kind change
     * leaves behind what the new kind lacks.
     *
     * @param declared the kind's settings schema, keyed by stored names
     * @param stored   the settings as stored before the save
     * @param written  the settings the save writes, null for none
     * @return the written settings with the undeclared stored keys beside them, or {@code written} when there are none
     */
    static @Nullable Map<String, Object> keptUndeclared(@NonNull Schema declared, @NonNull Map<String, Object> stored,
                                                       @Nullable Map<String, Object> written) {
        Map<String, Object> settings = written == null ? new LinkedHashMap<>() : new LinkedHashMap<>(written);
        boolean kept = false;
        for (Map.Entry<String, Object> entry : stored.entrySet()) {
            if (declared.getField(entry.getKey()) != null || settings.containsKey(entry.getKey())) continue;
            settings.put(entry.getKey(), entry.getValue());
            kept = true;
        }
        return kept ? settings : written;
    }

    /** Runs a write that answers nothing, its refusals naming each linked column by the argument that set it. */
    static void speaking(@NonNull Map<String, ? extends Field<?, ?>> columns, @NonNull Runnable write) {
        speaking(columns, () -> {
            write.run();
            return null;
        });
    }

    /**
     * Runs a write, its refusals naming each linked record's column by the argument that set it; the kind's own
     * fields already go by their input names in the form.
     *
     * @param columns argument name to the record's own column the argument writes (a host's code into server_id)
     */
    static <T> T speaking(@NonNull Map<String, ? extends Field<?, ?>> columns, @NonNull Supplier<T> write) {
        Map<String, String> named = new LinkedHashMap<>();
        columns.forEach((argument, column) -> named.put(column.getInputName(), argument));
        return speaking(write, named);
    }

    /**
     * Runs a write, its refusals naming each posted path by the argument that set it.
     *
     * @param named posted path (a record's entry, or {@code settings.path} inside a map) to the argument's name
     */
    static <T> T speaking(@NonNull Supplier<T> write, @NonNull Map<String, String> named) {
        try {
            return write.get();
        } catch (Violations refused) {
            throw refused.renamed(named);
        }
    }

    /**
     * @return the values, keyed by input name, as the panel's form posts them: a map field as its key/value editor's
     *     numbered rows of {key, value}, the shape that editor's coercion reads (zenit-forms KeyValueField), a secret
     *     as its text
     *
     * AIDEV-NOTE: zenit-forms declares no writer of its editor's rows, only the reader; until it does, this spells
     * them with the one shared key names (MapEntryFields), as the editor's own render state does.
     */
    static @NonNull Map<String, Object> posted(@NonNull Collection<? extends Field<?, ?>> fields,
                                               @NonNull Map<String, Object> settings) {
        Map<String, Object> posted = new LinkedHashMap<>(settings);
        for (Field<?, ?> field : fields) {
            // A secret setting goes as its text, as the panel's form posts it; the form lane seals it again.
            if (settings.get(field.getInputName()) instanceof Secret sealed) {
                posted.put(field.getInputName(), sealed.reveal());
                continue;
            }
            if (!(field instanceof StringMapField) || !(settings.get(field.getInputName()) instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> rows = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object value = entry.getValue() instanceof Secret sealed ? sealed.reveal() : entry.getValue();
                rows.put(String.valueOf(rows.size()), Map.of(MapEntryFields.KEY, String.valueOf(entry.getKey()),
                    MapEntryFields.VALUE, value == null ? "" : String.valueOf(value)));
            }
            posted.put(field.getInputName(), rows);
        }
        return posted;
    }
}
