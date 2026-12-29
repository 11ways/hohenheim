package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceAuthority;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * Runtime catalog parts. Built-ins remain code-owned; names and descriptions are unlocalized user data.
 *
 * AIDEV-NOTE: InstanceCatalogGuards owns write enforcement for every caller, including the plain row form lane.
 * Delete availability is attached to the operation, so offers and direct invocations read the same reason.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class RuntimeImageParts {

    public static final Operation<Row, Void, Integer> DELETE =
            Operation.declare(HohenheimIds.id("delete_runtime_image"))
        .happened(OperationSentences.of("delete_runtime_image"))
        .label(CmsMicrocopy.of("delete"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_runtime_image_description"))
        .one(SubjectType.record(RuntimeImageModel.REF))
        .verb(OperationVerb.DELETE)
        .gate(HohenheimSources.OPERATOR)
        .result(Integer.class).facts(OperationFact.DESTRUCTIVE).command(CmsCommands.TRANSACTIONAL).register();

    /** The server a runtime image is built on, by its code or by its name as the servers list shows it. */
    public static final StringField SERVER = StringField.builder("server")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("runtime_image_build_server"))
        .help(HohenheimMicrocopy.HELP.of("runtime_image_build_server"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.of(HostModel.MODEL_ID))
        .attribute(FieldAttributes.NAMES_RECORD_BY, HostModel.NAME).required().build();

    /** @param server the name of the server to build on */
    public record BuildAsked(@Nullable String server) {
    }

    /**
     * Builds a runtime image from its recipe on one server, as a run of its own that is followed like any: its first
     * build there, or a refresh that takes the packages' current versions (security updates). A release that finds it
     * built adds only its file; a release that does not builds it first.
     */
    public static final Operation<Row, BuildAsked, Microcopy> BUILD =
            Operation.declare(HohenheimIds.id("build_runtime_image"))
        .happened(OperationSentences.of("build_runtime_image"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("build_runtime_image"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("build_runtime_image_description"))
        .icon(Icon.of("hammer"))
        .one(SubjectType.record(RuntimeImageModel.REF))
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(FormSpec.builder().add(SERVER).build(), BuildAsked.class,
            values -> new BuildAsked(values.get(SERVER))))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("build",
            HohenheimMicrocopy.RUNTIME_IMAGE.of("runtime_image_build_step"))))
        .register();

    static {
        OperationHandlers.attach(DELETE).applies(RuntimeImageParts::custom)
            .availability(Availability.batch((images, access) -> DeleteImpact.runtimeImagesInUse(images)))
            .handle(call -> {
                Models.get(RuntimeImageModel.class).delete(call.subject());
                return 1;
            });
        OperationHandlers.attach(BUILD)
            .applies(image -> !trimmed(image.get(RuntimeImageModel.BUILD_CONTEXT)).isEmpty())
            // An image of the operator's own names an image the servers already hold: there is nothing to build.
            .notApplicable(image -> new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "runtime image "
                + image.get(RuntimeImageModel.ID) + " has no recipe", HohenheimMicrocopy.RUNTIME_IMAGE
                .of("runtime_image_no_recipe")
                .withArg("name", String.valueOf((Object) image.get(RuntimeImageModel.NAME)))))
            .handle(call -> build(call.subject(), trimmed(Objects.requireNonNull(call.input()).server()), call));
    }

    /**
     * Builds the image on the named server and says so, or why it was not built.
     *
     * @throws RuntimeException {@link OperationRuns#failed} naming why, the server unknown or running no Docker
     *                          included
     */
    private static @NonNull Microcopy build(@NonNull Row image, @NonNull String serverName,
                                            @NonNull OperationCall<Row, BuildAsked> call) {
        String name = String.valueOf((Object) image.get(RuntimeImageModel.NAME));
        Row server = Models.get(HostModel.class).findByName(serverName);
        Microcopy words;
        if (server == null || !HostModel.runsDocker(server)) {
            words = HohenheimMicrocopy.RUNTIME_IMAGE.of("runtime_image_build_server_unknown")
                .withArg("server", serverName)
                .withArg("servers", String.join(", ", dockerServers()));
            call.reportStepUndone(words);
            throw OperationRuns.failed(words);
        }
        try {
            RuntimeImageBuilds.Built built = RuntimeImageBuilds.build(image, serverName,
                new HostService().clientFor(serverName));
            words = HohenheimMicrocopy.RUNTIME_IMAGE.of("runtime_image_built").withArg("name", name)
                .withArg("server", serverName)
                .withArg("reference", built.reference()).withArg("build", Objects.toString(RecordCodes.codeUnjudged(
                    BuildOperationModel.MODEL_ID, String.valueOf(built.buildId())), ""));
        } catch (Violations failed) {
            words = HohenheimMicrocopy.RUNTIME_IMAGE.of("runtime_image_not_built").withArg("name", name)
                .withArg("server", serverName).withArg("reason", HohenheimViolations.reasonOf(failed));
            call.reportStepUndone(words);
            throw OperationRuns.failed(words);
        }
        call.reportStepDone(words);
        call.reportOutcome(words);
        return words;
    }

    /** @return the names of the servers a runtime image can be built on: every one that runs Docker */
    private static @NonNull List<String> dockerServers() {
        List<String> names = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (HostModel.runsDocker(server)) {
                names.add(String.valueOf((Object) server.get(HostModel.NAME)));
            }
        }
        return names;
    }

    private RuntimeImageParts() {}

    public static @NonNull PanelResource<Row> admin() {
        return PanelResource.builder(HohenheimIds.id("runtime_image"), HohenheimSlugs.RUNTIME_IMAGES,
                SubjectType.record(RuntimeImageModel.REF))
            .label(HohenheimMicrocopy.RUNTIME_IMAGE.of("plural"))
            .recordLabel(HohenheimMicrocopy.RUNTIME_IMAGE.of("singular"))
            .description(CmsSupport.navHint(HohenheimMicrocopy.RUNTIME_IMAGE))
            .navGroup(HohenheimPanel.DEPLOY_GROUP).navOrder(35).icon(Icon.of("layer-group"))
            .form(ResourceForm.<Row>of(formSpec()).build())
            .list(ResourceList.rows(tableSpec()).chrome(ListChrome.MINIMAL)
                .search(RuntimeImageModel.NAME, RuntimeImageModel.DESCRIPTION).build())
            .writes(ResourceMutations.rows().create().update().delete(DELETE).build())
            .reads(ResourceReads.rows())
            .authority(ResourceAuthority.<Row>builder().write(null, (row, access) -> custom(row)).build())
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }

    static @NonNull FormSpec formSpec() {
        return FormSpec.builder().add(RuntimeImageModel.NAME).add(RuntimeImageModel.DESCRIPTION)
            .add(RuntimeImageModel.DOCKER_IMAGE).add(RuntimeImageModel.INCUS_IMAGE)
            .add(RuntimeImageModel.DEFAULT_COMMAND).add(RuntimeImageModel.DEFAULT_PORT)
            .add(RuntimeImageModel.DEFAULT_BUILD_COMMAND).add(RuntimeImageModel.WORKDIR)
            .add(RuntimeImageModel.SHELL).add(RuntimeImageModel.ENABLED)
            .section(FormSection.advanced(RuntimeImageModel.DEFAULT_COMMAND.getName(),
                RuntimeImageModel.DEFAULT_PORT.getName(), RuntimeImageModel.DEFAULT_BUILD_COMMAND.getName(),
                RuntimeImageModel.WORKDIR.getName(), RuntimeImageModel.SHELL.getName()))
            .build();
    }

    static @NonNull TableSpec<Row> tableSpec() {
        return TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(RuntimeImageModel.NAME).filterable().subtext("description").build())
            .column(ColumnSpec.fromField(RuntimeImageModel.DESCRIPTION).hidden().build())
            .column(ColumnSpec.fromField(RuntimeImageModel.DOCKER_IMAGE).copyable().build())
            .column(ColumnSpec.fromField(RuntimeImageModel.INCUS_IMAGE).build())
            .column(ColumnSpec.fromField(RuntimeImageModel.DEFAULT_PORT).build())
            .column(ColumnSpec.fromField(RuntimeImageModel.BUILTIN).build())
            .column(ColumnSpec.fromField(RuntimeImageModel.ENABLED).filterable().build())
            .filter(FilterSpec.leaf(RuntimeImageModel.NAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(RuntimeImageModel.NAME)).build()).build();
    }

    static boolean custom(@NonNull Row row) {
        return !Boolean.TRUE.equals(row.get(RuntimeImageModel.BUILTIN));
    }
}
