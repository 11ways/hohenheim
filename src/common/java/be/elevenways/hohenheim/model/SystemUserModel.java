package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * A uid/gid on this host, discovered from /etc/passwd by the UpdateSystemUsers reconciler
 * or provisioned by Hohenheim itself, kept with obsolete=true rather than deleted when the
 * user disappears so nothing still pointing at it breaks silently.
 */
public class SystemUserModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("system_user");
    /** The system user model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SystemUserModel> REF = ModelRef.of(SystemUserModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a system user is named by in an assistant's tools: "SU12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SU"));

    static {
        AssistantNoun.declare(MODEL_ID, SystemUserModel.class, "server_account", "host_account");
    }

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").build());
    public static final IntegerField UID = SCHEMA.addField(IntegerField.builder().name("uid").build());
    public static final IntegerField GID = SCHEMA.addField(IntegerField.builder().name("gid").build());
    public static final StringField HOME = SCHEMA.addField(StringField.builder().name("home").build());
    public static final StringField GECOS = SCHEMA.addField(StringField.builder().name("gecos").build());
    public static final BooleanField OBSOLETE = SCHEMA.addField(BooleanField.builder("obsolete")
            .defaultValue(false).build());
    // Workload-identity claim: the ONE site whose child processes run as this uid
    // (unique index; null = unclaimed). Written only through WorkloadIdentity. An assistant names the site by its
    // code ({@code list kind=host_account of=S12}).
    public static final IntegerField SITE_ID = SCHEMA.addField(IntegerField.builder().name("site_id")
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(SiteModel.MODEL_ID)))
        .build());
    // True for rows Hohenheim provisioned itself; the /etc/passwd reconciler never
    // marks a managed row obsolete, whatever the discovery scan says.
    public static final BooleanField MANAGED = SCHEMA.addField(BooleanField.builder("managed")
            .defaultValue(false).build());
    public static final DateTimeField LAST_SEEN_AT = SCHEMA.addField(DateTimeField.builder()
            .name("last_seen_at").build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());


    /**
     * All non-obsolete users, alphabetically by name — used to populate the
     * admin-UI dropdown on the Node site edit form.
     */
    public List<Row> findActive() {
        return find()
            .where(OBSOLETE.eq(false))
            .orderBy(NAME, SortOrder.ASC)
            .all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("system user", "system users", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("systeemgebruiker", "systeemgebruikers", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SystemUser"; }

    @Override
    public String getTableName() { return "system_users"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /**
     * A mirror of each host's /etc/passwd, recorded under its scan's purpose and kept out of people's feeds; the
     * scan's own stamp is not captured.
     */
    public static final HistoryBehaviour HISTORY =
        SCHEMA.addBehaviour(HistoryBehaviour.optional().changes().except(LAST_SEEN_AT).internal());
}
