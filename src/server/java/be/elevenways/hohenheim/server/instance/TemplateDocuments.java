package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.protoblast.common.dry.BlastDrySerializers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A template as a portable document: exported for another Hohenheim and imported from one, or from the community
 * catalog shipped with this one, as operations the import page and an assistant both reach.
 *
 * AIDEV-NOTE: the export download stays the panel's own endpoint: it hands an administrator the document whatever it
 * holds, while the operation answers it with every secret value left out, since an assistant is never answered one.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class TemplateDocuments {

    /** The argument carrying an exported document. */
    public static final String DOCUMENT = "document";

    /** The argument naming where a document came from, kept on the new template. */
    public static final String SOURCE = "source";

    /** The argument naming an app of the shipped community catalog. */
    public static final String CATALOG_APP = "catalog_app";

    /** The argument naming the new template, over the document's own name. */
    public static final String NAME = "name";

    private static final TextField DOCUMENT_FIELD = TextField.builder().name(DOCUMENT)
        .help(HohenheimMicrocopy.HELP.of("template_import_document")).build();

    private static final StringField NAME_FIELD = StringField.builder(NAME)
        .help(HohenheimMicrocopy.HELP.of("template_import_name")).build();

    private static final StringField SOURCE_FIELD = StringField.builder(SOURCE)
        .help(HohenheimMicrocopy.HELP.of("template_import_source")).build();

    private static final StringField CATALOG_FIELD = StringField.builder(CATALOG_APP)
        .help(HohenheimMicrocopy.HELP.of("template_import_catalog_app")).build();

    /** An import's answer is its stored receipt: how it is written and read back. */
    private static final boolean IMPORTED_SERIALIZED = registerImported();

    /** Imports a template, never approved, answering it and every value its document left out. */
    public static final Operation<Void, OperationInput.Values, TemplatePortability.Imported> IMPORT =
            Operation.declare(HohenheimIds.id("import_template"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("import_template"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("import_template_description"))
        .happened(OperationSentences.of("import_template"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(FormSpec.builder()
            .add(Plain.of(DOCUMENT_FIELD))
            .add(Plain.of(SOURCE_FIELD))
            .add(Plain.of(NAME_FIELD))
            .add(Select.of(CATALOG_FIELD).options(OptionSource.supplied(TemplateDocuments::catalogOptions)).build())
            .build()))
        .result(TemplatePortability.Imported.class)
        .createdRecord(InstanceTemplateModel.MODEL_ID, TemplatePortability.Imported::template)
        .facts(OperationFact.IDEMPOTENT)
        .command(OperationCommand.perVerb().onDatasource("default"))
        .register();

    /** Answers a template as the document its import reads, every secret value left out and named as withheld. */
    public static final Operation<Row, Void, String> EXPORT = Operation.declare(HohenheimIds.id("export_template"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("export_template"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("export_template_description"))
        .happened(OperationSentences.of("export_template"))
        .one(InstanceTemplateOperations.TEMPLATE)
        .gate(HohenheimSources.OPERATOR)
        .result(String.class)
        .register();

    static {
        OperationHandlers.attach(IMPORT).handle(call -> {
            OperationInput.Values input = Objects.requireNonNull(call.input());
            String document = text(input.get(DOCUMENT));
            String catalogApp = text(input.get(CATALOG_APP));
            String source = text(input.get(SOURCE));
            String name = text(input.get(NAME));
            if (document.isEmpty() == catalogApp.isEmpty()) {
                throw Violations.ofField(DOCUMENT, null, HohenheimMicrocopy.VIOLATIONS.of("template_import_one"));
            }
            if (!catalogApp.isEmpty() && !source.isEmpty()) {
                throw Violations.ofField(SOURCE, source,
                    HohenheimMicrocopy.VIOLATIONS.of("template_import_source_document"));
            }
            if (!catalogApp.isEmpty() && !name.isEmpty()) {
                throw Violations.ofField(NAME, name,
                    HohenheimMicrocopy.VIOLATIONS.of("template_import_name_document"));
            }
            return imported(catalogApp, document, source.isEmpty() ? "import" : source, name);
        });
        OperationHandlers.attach(EXPORT).handle(call -> new TemplatePortability().exportAs(call.subject(),
            Objects.requireNonNull(call.access(), "an export is answered to its reader")));
    }

    private TemplateDocuments() {
    }

    /**
     * Imports a catalog app when one is named, else the document under {@code name} (blank: its own), and records
     * where the new template came from.
     *
     * @param source where the document came from, blank for a pasted one
     * @return the new template and what its document left out
     * @throws Violations for a document or catalog app the import refuses, or a name a template has
     */
    public static TemplatePortability.@NonNull Imported imported(@NonNull String catalogApp, @NonNull String document,
                                                                 @NonNull String source, @NonNull String name) {
        TemplatePortability.Imported imported;
        String from;
        if (!catalogApp.isEmpty()) {
            // The vendored community-scripts catalog: pinned content is copied into a NEW unapproved row; the
            // operator's gate is what keeps script introduction an operator act.
            imported = new TemplatePortability.Imported(CommunityScripts.importApp(catalogApp), List.of());
            from = "vendored catalog: " + catalogApp;
        } else {
            imported = new TemplatePortability().importNamed(document, source, name);
            from = source.isEmpty() ? "paste" : source;
        }
        History.event(Models.get(InstanceTemplateModel.class), imported.template(), Change.fact(
            HohenheimActivityAction.IMPORTED, Map.of(HohenheimActivityAction.SOURCE_KEY, from)));
        return imported;
    }

    /** @return the shipped catalog's apps, each its own label */
    private static @NonNull List<FieldOption<String>> catalogOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (String app : CommunityScripts.catalogApps()) options.add(FieldOption.of(app, Microcopy.literal(app)));
        return options;
    }

    private static @NonNull String text(@Nullable Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static boolean registerImported() {
        BlastDrySerializers.addCustomRegistration(registry -> {
            registry.registerSerializer(TemplatePortability.Imported.class, (imported, context) -> {
                Map<String, Object> facts = new LinkedHashMap<>();
                facts.put("template", imported.template());
                facts.put("left_out", new ArrayList<>(imported.leftOut()));
                return facts;
            });
            registry.registerReviver(TemplatePortability.Imported.class, (serialized, context) -> {
                List<String> leftOut = new ArrayList<>();
                if (serialized.getObject("left_out") instanceof Collection<?> places) {
                    places.forEach(place -> leftOut.add(String.valueOf(place)));
                }
                return new TemplatePortability.Imported(((Number) Objects.requireNonNull(
                    serialized.getObject("template"), "an import's template")).intValue(), leftOut);
            });
        });
        return true;
    }
}
