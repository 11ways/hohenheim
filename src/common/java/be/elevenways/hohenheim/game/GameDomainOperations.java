package be.elevenways.hohenheim.game;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.GameDomainModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import java.util.ArrayList;
import java.util.List;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The game-domain mapping writes: create, update and delete, each an operation over the GameDomains funnel.
 *
 * AIDEV-NOTE: the funnel is the authority (an operator, or manage on the mapping's site or either instance) and
 * materializes the proxy's forced-hosts config and the DNS output on every change, so no mapping is ever written as a
 * plain row. The gate is the admin panel's access, the only panel placing these; the update carries the mapping's lock
 * version, which the funnel's save checks.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class GameDomainOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject();

    /** The subject of the record operations: one mapping. */
    public static final SubjectType<Row> MAPPING = SubjectType.record(GameDomainModel.REF);

    /** The mapping form, which is every write's input. */
    public static final FormSpec FORM = FormSpec.builder()
        .add(RelationPick.of(GameDomainModel.SITE_DOMAIN_ID, SiteDomainModel.MODEL_ID).build())
        .add(RelationPick.of(GameDomainModel.BACKEND_INSTANCE_ID, InstanceModel.MODEL_ID).build())
        .add(RelationPick.of(GameDomainModel.PROXY_INSTANCE_ID, InstanceModel.MODEL_ID).build())
        .add(GameDomainModel.FALLBACKS)
        .add(GameDomainModel.ENABLED)
        .build();

    /**
     * The mapping form's values, one component per form entry.
     *
     * @param site_domain_id      the hostname the mapping accelerates
     * @param backend_instance_id the game app
     * @param proxy_instance_id   the proxy routing to it
     * @param fallbacks           the proxy's backends players fall back to, by name, in order; null leaves them
     * @param enabled             whether the proxy routes it
     */
    public record MappingForm(@Nullable Object site_domain_id, @Nullable Object backend_instance_id,
                              @Nullable Object proxy_instance_id, @Nullable List<String> fallbacks,
                              @Nullable Boolean enabled) {
    }

    private static final OperationInput<MappingForm> INPUT = OperationInput.of(FORM, MappingForm.class,
        values -> new MappingForm(values.get("site_domain_id"), values.get("backend_instance_id"),
            values.get("proxy_instance_id"), names(values.get("fallbacks")),
            values.get("enabled") instanceof Boolean flag ? flag : null));

    /** @return the given names, blank entries left out, or null when none was given */
    private static @Nullable List<String> names(@Nullable Object given) {
        if (!(given instanceof List<?> list)) return null;
        List<String> names = new ArrayList<>();
        for (Object each : list) {
            if (each != null && !String.valueOf(each).isBlank()) names.add(String.valueOf(each).trim());
        }
        return names;
    }

    /** Answers the new mapping's id. */
    public static final Operation<Void, MappingForm, Integer> CREATE =
        Operation.declare(HohenheimIds.id("create_game_domain"))
            .happened(OperationSentences.of("create_game_domain"))
            .label(HohenheimMicrocopy.GAME_DOMAIN.of("create"))
            .noSubject()
            .gate(HohenheimSources.OPERATOR)
            .input(INPUT)
            .result(Integer.class)
            .notForAssistants(KeptFromAssistants.RELATION_PICK)
            .command(COMMAND.onDatasource("default"))
            .register();

    public static final Operation<Row, MappingForm, Void> UPDATE =
        Operation.declare(HohenheimIds.id("update_game_domain"))
            .happened(OperationSentences.of("update_game_domain"))
            .label(HohenheimMicrocopy.GAME_DOMAIN.of("save"))
            .one(MAPPING)
            .notForAssistants(KeptFromAssistants.RELATION_PICK)
            .gate(HohenheimSources.OPERATOR)
            .input(INPUT)
            .command(COMMAND)
            .register();

    public static final Operation<Row, Void, Void> DELETE =
        Operation.declare(HohenheimIds.id("delete_game_domain"))
            .happened(OperationSentences.of("delete_game_domain"))
            .label(HohenheimMicrocopy.GAME_DOMAIN.of("delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("delete_game_domain_description"))
            .one(MAPPING)
            .verb(OperationVerb.DELETE)
            .facts(OperationFact.DESTRUCTIVE)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND)
            .register();

    private GameDomainOperations() {
    }
}
