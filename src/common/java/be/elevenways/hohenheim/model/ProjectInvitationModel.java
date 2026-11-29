package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A person a project's Manager added, invited until he accepts: the role and rights he is to hold, held by no grant.
 *
 * AIDEV-NOTE: ProjectPeople alone reads and writes these rows. The person is the account the typed address names
 * (an unknown address's account is made, as an invitation, when it is added), and the People list shows the typed
 * address only, so the list says nothing of whether the address had an account. One row per person and project: a
 * second add replaces the first.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class ProjectInvitationModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("project_invitation");
    /** The invitation model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<ProjectInvitationModel> REF = ModelRef.of(ProjectInvitationModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder("id").build());

    public static final IntegerField PROJECT_ID = SCHEMA.addField(IntegerField.builder().name("project_id")
        .nullable(false).build());

    /** The account the typed address names. */
    public static final UuidField USER_ID = SCHEMA.addField(UuidField.builder("user_id").nullable(false).build());

    /** The address as the Manager typed it, normalized: all the People list says of the person. */
    public static final StringField EMAIL = SCHEMA.addField(StringField.builder().name("email").nullable(false)
        .build());

    /** The key of the role he is to hold. */
    public static final StringField ROLE = SCHEMA.addField(StringField.builder().name("role").nullable(false)
        .build());

    /** The keys of the rights picked for a role whose rights are picked, comma-separated; null for none. */
    public static final StringField RIGHTS = SCHEMA.addField(StringField.builder().name("rights")
        .build());

    /** The account of the Manager who invited him, whose authority his acceptance is judged by. */
    public static final UuidField INVITED_BY = SCHEMA.addField(UuidField.builder("invited_by").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** The operations that write these rows are recorded; the rows are their bookkeeping. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("project invitation", "project invitations", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("projectuitnodiging", "projectuitnodigingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public UuidField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "ProjectInvitation"; }
    @Override public String getTableName() { return "project_invitations"; }
    @Override public Schema getSchema() { return SCHEMA; }
}
